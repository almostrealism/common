"""Schema-bound MCP tool registration: the published input schema is the only
path by which a value can reach a tool.

Every MCP server in this repository builds its tools on :class:`SchemaBoundMCP`.
A tool is declared exactly once, as a typed Python function; the published
``inputSchema`` is generated from that function's signature, so the schema and
the handler's parameters cannot disagree. The class then makes three
guarantees structurally rather than by test:

**Startup refusal.** :meth:`SchemaBoundMCP.seal` runs before the server serves
anything (every ``run``/app entry point calls it) and raises
:class:`ToolRegistrationError` when any tool:

* declares ``*args``, ``**kwargs``, a positional-only or an unannotated
  parameter, or a parameter that receives the MCP ``Context``;
* has a parameter the schema lacks, or a schema property (or required entry)
  the handler lacks, or a schema that is not the one its signature generates;
* refers, in its own body, to a channel that carries raw request data
  (:data:`RAW_REQUEST_CHANNELS`);
* reads a name that is neither a parameter, a local nor a defined global, the
  shape an "undeclared argument" read takes in a typed handler;
* was registered by any route other than this class (the tool manager written
  to directly, or the low-level call/list handlers replaced).

A server process lets the exception propagate, so it exits non-zero.

**Stripping at the boundary.** :meth:`SchemaBoundMCP.call_tool` is the first
code to see a request's arguments. It keeps exactly the schema's properties and
drops the rest before validation, the handler, any controller call or any log
can see them. The names it dropped (never their values) are returned to the
caller as ``ignored_arguments`` so nobody believes an undeclared value took
effect. A tool may name removed parameters through ``retired_arguments``; they
are not in its schema either, and supplying one gets the call refused at the
boundary with a pointer to the replacement instead of silently ignored.

**No side channels.** While a handler runs, the MCP request context it could
reach through ``mcp.get_context()`` or the SDK's ``request_ctx`` variable is a
sanitized copy: no session (whose in-flight table holds the raw request), no
``_meta`` and, in place of the transport request, an object that exposes only
the HTTP headers that authentication needs.
"""

import builtins
import dataclasses
import dis
import inspect
import json
import textwrap
import types
import typing
from contextlib import contextmanager
from typing import Any, Callable, Dict, FrozenSet, Iterable, List, Optional

from mcp.server.fastmcp import FastMCP
from mcp.server.fastmcp.exceptions import ToolError
from mcp.server.fastmcp.server import Context
from mcp.server.fastmcp.utilities.func_metadata import func_metadata
from mcp.server.lowlevel.server import request_ctx
from mcp.shared.context import RequestContext
from mcp.types import CallToolRequest, CallToolResult, ListToolsRequest, TextContent
from mcp.types import Tool as MCPTool


def missing_sdk_features() -> List[str]:
    """Return the MCP SDK APIs this module relies on that the installed SDK lacks.

    Registration passes ``icons`` and ``meta`` to ``FastMCP.add_tool`` and
    :func:`sanitized_request_context` clears the request context's
    ``experimental`` field. An SDK older than the floor in
    ``tools/mcp/requirements.txt`` lacks them and would fail only on the first
    registration or the first request, so the module refuses it at import.
    """
    missing = []
    add_tool_parameters = inspect.signature(FastMCP.add_tool).parameters
    for keyword in ("icons", "meta"):
        if keyword not in add_tool_parameters:
            missing.append(f"FastMCP.add_tool({keyword}=...)")
    if "experimental" not in {f.name for f in dataclasses.fields(RequestContext)}:
        missing.append("RequestContext.experimental")
    return missing


_MISSING_SDK_FEATURES = missing_sdk_features()
if _MISSING_SDK_FEATURES:
    raise ImportError(
        "the installed mcp SDK is older than tools/mcp/requirements.txt allows; "
        f"it lacks {_MISSING_SDK_FEATURES}. Reinstall with "
        "'pip install -r tools/mcp/requirements.txt'.")


#: Names that reach raw request data when they appear in a tool handler's body:
#: the FastMCP context accessor, the request context and its SDK context
#: variable, the session's in-flight request table, and a transport body.
RAW_REQUEST_CHANNELS = frozenset({
    "get_context",
    "request_context",
    "request_ctx",
    "RequestContext",
    "Context",
    "_in_flight",
    "_body",
})

#: Result key that lists the argument names a call supplied but the schema
#: does not declare.
IGNORED_ARGUMENTS_KEY = "ignored_arguments"


class ToolRegistrationError(RuntimeError):
    """A tool's declaration violates the schema-bound contract.

    Raised at registration or when the server is sealed; a server never serves
    after raising it.
    """


class UndeclaredArgumentError(ToolRegistrationError):
    """A handler reads a name that is not a declared parameter or a defined name."""


class _HeadersOnlyRequest:
    """The transport request as a tool handler may see it: its headers only.

    Authentication reads the bearer token from the ``Authorization`` header,
    so the headers stay reachable. The body, query string and every other
    attribute of the underlying request are not.
    """

    __slots__ = ("headers",)

    def __init__(self, headers):
        self.headers = headers


@dataclasses.dataclass(frozen=True)
class BoundTool:
    """The record :class:`SchemaBoundMCP` keeps for each tool it registered.

    Attributes:
        name: The tool name.
        tool: The FastMCP tool object, compared by identity at seal time.
        declared: The schema's property names, the only names a call keeps.
        schema: A deep copy of the generated input schema at registration.
        retired: Names of removed parameters the tool refuses by name.
        refuse_retired: Builds the refusal from the retired values supplied,
            or ``None`` when the tool retires nothing.
    """

    name: str
    tool: Any
    declared: FrozenSet[str]
    schema: Dict[str, Any]
    retired: FrozenSet[str] = frozenset()
    refuse_retired: Optional[Callable[..., Optional[Dict[str, Any]]]] = None


def _qualified(fn: Callable) -> str:
    """Return ``module.qualname`` for error messages."""
    return f"{getattr(fn, '__module__', '?')}.{getattr(fn, '__qualname__', repr(fn))}"


def _is_context_annotation(annotation) -> bool:
    """Return True when ``annotation`` is, or names, the MCP ``Context`` type."""
    if isinstance(annotation, str):
        return "Context" in annotation
    if inspect.isclass(annotation) and issubclass(annotation, Context):
        return True
    return any(_is_context_annotation(arg) for arg in typing.get_args(annotation))


def check_signature(fn: Callable) -> List[str]:
    """Return the handler's parameter names, refusing any undeclarable shape.

    The signature is read without following ``__wrapped__`` so that a wrapper
    taking ``*args``/``**kwargs`` cannot hide behind a typed inner function.

    Args:
        fn: The tool handler.

    Returns:
        The parameter names in declaration order.

    Raises:
        ToolRegistrationError: On ``*args``, ``**kwargs``, a positional-only
            parameter, a missing annotation or a ``Context`` parameter.
    """
    where = _qualified(fn)
    try:
        signature = inspect.signature(fn, follow_wrapped=False)
    except (TypeError, ValueError) as exc:
        raise ToolRegistrationError(f"{where}: signature cannot be read: {exc}") from exc
    names = []
    for param in signature.parameters.values():
        if param.kind is inspect.Parameter.VAR_KEYWORD:
            raise ToolRegistrationError(
                f"{where}: declares **{param.name}; a tool receives only the "
                "parameters its schema declares")
        if param.kind is inspect.Parameter.VAR_POSITIONAL:
            raise ToolRegistrationError(
                f"{where}: declares *{param.name}; a tool receives only the "
                "parameters its schema declares")
        if param.kind is inspect.Parameter.POSITIONAL_ONLY:
            raise ToolRegistrationError(
                f"{where}: parameter {param.name!r} is positional-only and "
                "cannot be bound from a schema property")
        if param.annotation is inspect.Parameter.empty:
            raise ToolRegistrationError(
                f"{where}: parameter {param.name!r} has no type annotation, so "
                "its schema would not describe it")
        if _is_context_annotation(param.annotation):
            raise ToolRegistrationError(
                f"{where}: parameter {param.name!r} receives the MCP Context, "
                "which carries raw request data; declare the values instead")
        names.append(param.name)
    return names


def _handler_source_tree(fn: Callable):
    """Parse the handler's own source, or return None when it has none."""
    try:
        source = inspect.getsource(fn)
    except (OSError, TypeError):
        return None
    import ast
    return ast.parse(textwrap.dedent(source))


def _code_names(fn: Callable) -> Optional[FrozenSet[str]]:
    """Return every name ``fn``'s compiled code refers to, or None without code.

    Covers globals, attributes, locals and closure variables of ``fn`` and of
    every code object nested in it, which is what a body names when its
    source text cannot be read (a handler compiled from ``python -c``).
    """
    code = getattr(fn, "__code__", None)
    if code is None:
        return None
    names = set()
    for nested in _code_objects(code):
        names.update(nested.co_names, nested.co_varnames,
                     nested.co_cellvars, nested.co_freevars)
    return frozenset(names)


def _raw_channel_object_name(value) -> Optional[str]:
    """Return the raw-request channel ``value`` is, or None when it is none.

    Identifies the channel objects themselves rather than the names they are
    reached by: the SDK's ``request_ctx`` variable, the ``Context`` and
    ``RequestContext`` types, and ``FastMCP.get_context`` (bound or unbound).
    """
    if value is request_ctx:
        return "request_ctx"
    if inspect.isclass(value):
        for channel in (Context, RequestContext):
            if issubclass(value, channel):
                return channel.__name__
        return None
    # TODO(review): a global whose __getattr__ raises a non-AttributeError escapes as a crash, not a ToolRegistrationError.
    if getattr(value, "__func__", value) is FastMCP.get_context:
        return "get_context"
    return None


def _resolved_references(fn: Callable) -> Dict[str, Any]:
    """Return the objects ``fn``'s global and closure references currently name.

    Covers every code object nested in ``fn``. A global that is not defined
    (yet) is skipped; :func:`undefined_global_reads` reports it at seal time.
    """
    code = getattr(fn, "__code__", None)
    if code is None:
        return {}
    known = getattr(fn, "__globals__", {})
    resolved = {}
    for nested in _code_objects(code):
        for instruction in dis.get_instructions(nested):
            if instruction.opname == "LOAD_GLOBAL" and instruction.argval in known:
                resolved[instruction.argval] = known[instruction.argval]
    for name, cell in zip(code.co_freevars, getattr(fn, "__closure__", None) or ()):
        try:
            resolved[name] = cell.cell_contents
        except ValueError:
            continue
    return resolved


def check_raw_channels(fn: Callable) -> None:
    """Refuse a handler whose body reaches a raw-request channel.

    A channel is refused when the body names it (an identifier, attribute or
    imported name in :data:`RAW_REQUEST_CHANNELS`, from the source when it is
    available and from the compiled code otherwise), and when a global or
    closure variable the body reads is a channel object under another name
    (``from ... import request_ctx as raw_ctx``). This check is a guard against
    reading the request directly; :func:`sanitized_request_context` is what
    keeps a channel reached any other way, such as through a callee, from
    carrying anything but headers.

    Args:
        fn: The tool handler.

    Raises:
        ToolRegistrationError: When the handler reaches a raw-request
            channel, or when neither its source nor its compiled code is
            available.
    """
    import ast
    found = set()
    tree = _handler_source_tree(fn)
    if tree is None:
        names = _code_names(fn)
        if names is None:
            raise ToolRegistrationError(
                f"{_qualified(fn)}: handler has neither source nor code, so it "
                "cannot be checked for raw request reads")
        found.update(names & RAW_REQUEST_CHANNELS)
    else:
        for node in ast.walk(tree):
            if isinstance(node, ast.Name) and node.id in RAW_REQUEST_CHANNELS:
                found.add(node.id)
            elif isinstance(node, ast.Attribute) and node.attr in RAW_REQUEST_CHANNELS:
                found.add(node.attr)
            elif isinstance(node, ast.alias):
                found.update(set(node.name.split(".")) & RAW_REQUEST_CHANNELS)
    for name, value in _resolved_references(fn).items():
        channel = _raw_channel_object_name(value)
        if channel is not None:
            found.add(channel if channel == name else f"{name} (alias of {channel})")
    if found:
        raise ToolRegistrationError(
            f"{_qualified(fn)}: reads request data through {sorted(found)}; a "
            "tool may read only its declared parameters")


def _code_objects(code: types.CodeType) -> Iterable[types.CodeType]:
    """Yield ``code`` and every code object nested in it."""
    yield code
    for const in code.co_consts:
        if isinstance(const, types.CodeType):
            yield from _code_objects(const)


def undefined_global_reads(fn: Callable) -> List[str]:
    """Return the global names ``fn`` reads that are not defined anywhere.

    In a typed handler every declared argument is a local. A read of an
    argument name the schema does not declare therefore compiles to a global
    load, and fails only when that line first runs. Checking it here moves the
    failure to startup.

    Args:
        fn: The tool handler.

    Returns:
        The undefined names, sorted.
    """
    code = getattr(fn, "__code__", None)
    if code is None:
        return []
    known = getattr(fn, "__globals__", {})
    missing = set()
    for nested in _code_objects(code):
        for instruction in dis.get_instructions(nested):
            if instruction.opname != "LOAD_GLOBAL":
                continue
            name = instruction.argval
            if name not in known and not hasattr(builtins, name):
                missing.add(name)
    return sorted(missing)


def _schema_names(schema: Dict[str, Any]):
    """Return the (properties, required) name sets of an input schema."""
    properties = frozenset((schema.get("properties") or {}).keys())
    required = frozenset(schema.get("required") or ())
    return properties, required


class SchemaBoundMCP(FastMCP):
    """A FastMCP server whose tools are bound to their generated schemas.

    ``@mcp.tool()`` and :meth:`add_tool` on this class are the only ways to
    expose a tool; both run the checks described in the module docstring, and
    :meth:`seal` re-checks the whole surface before anything is served.

    Args:
        name: The server name.
        structured_output: Default for each tool's ``structured_output``.
            ``None`` lets FastMCP decide from the return annotation;
            ``False`` returns text content only, the shape the former
            low-level servers produced.
        **settings: Passed to :class:`FastMCP`.
    """

    def __init__(self, name: str, structured_output: Optional[bool] = None, **settings):
        super().__init__(name, **settings)
        self._bound: Dict[str, BoundTool] = {}
        self._default_structured_output = structured_output
        self._sealed = False
        handlers = self._mcp_server.request_handlers
        self._protocol_handlers = {
            CallToolRequest: handlers.get(CallToolRequest),
            ListToolsRequest: handlers.get(ListToolsRequest),
        }

    # -- registration -------------------------------------------------------

    def tool(self, name=None, title=None, description=None, annotations=None,
             icons=None, meta=None, structured_output=None, retired_arguments=None):
        """Decorator form of :meth:`add_tool`.

        Keep ``@mcp.tool(...)`` on the line directly above the ``def``:
        ``McpToolDiscovery`` finds tools by that line.
        """
        if callable(name):
            raise TypeError("Use @mcp.tool(), with parentheses")

        def decorator(fn):
            self.add_tool(fn, name=name, title=title, description=description,
                          annotations=annotations, icons=icons, meta=meta,
                          structured_output=structured_output,
                          retired_arguments=retired_arguments)
            return fn
        return decorator

    def add_tool(self, fn, name=None, title=None, description=None,
                 annotations=None, icons=None, meta=None, structured_output=None,
                 retired_arguments=None):
        """Register ``fn`` as a tool after checking its declaration.

        Args:
            fn: The handler. Its signature is the tool's only declaration.
            retired_arguments: Optional callable whose keyword parameters name
                removed tool parameters. They are not in the schema and never
                reach ``fn``; when a call supplies one, the callable receives
                the supplied retired values and a non-``None`` return is the
                call's result (a refusal naming the replacement), otherwise the
                names are reported as ignored like any undeclared argument.

        Raises:
            ToolRegistrationError: When the declaration violates the contract
                or the server has already been sealed.
        """
        tool_name = name or getattr(fn, "__name__", None)
        if self._sealed:
            raise ToolRegistrationError(
                f"tool {tool_name!r} registered after the server was sealed")
        if tool_name in self._bound:
            raise ToolRegistrationError(f"tool {tool_name!r} is registered twice")
        parameters = check_signature(fn)
        check_raw_channels(fn)
        retired = frozenset(check_signature(retired_arguments)) if retired_arguments else frozenset()
        reused = sorted(retired & set(parameters))
        if reused:
            raise ToolRegistrationError(
                f"{_qualified(fn)}: retired arguments {reused} are also declared parameters")
        if structured_output is None:
            structured_output = self._default_structured_output
        super().add_tool(fn, name=tool_name, title=title, description=description,
                         annotations=annotations, icons=icons, meta=meta,
                         structured_output=structured_output)
        tool = self._tool_manager.get_tool(tool_name)
        if tool is None or tool.context_kwarg is not None:
            raise ToolRegistrationError(
                f"{_qualified(fn)}: FastMCP did not register it as a plain tool")
        self._check_schema(tool_name, fn, parameters, tool.parameters)
        self._bound[tool_name] = BoundTool(
            name=tool_name, tool=tool,
            declared=frozenset((tool.parameters.get("properties") or {}).keys()),
            schema=json.loads(json.dumps(tool.parameters)),
            retired=retired, refuse_retired=retired_arguments)

    @staticmethod
    def _check_schema(tool_name: str, fn: Callable, parameters: List[str],
                      schema: Dict[str, Any]) -> None:
        """Refuse a schema that does not describe exactly the handler's parameters."""
        properties, required = _schema_names(schema)
        signature = inspect.signature(fn, follow_wrapped=False)
        expected_required = frozenset(
            p.name for p in signature.parameters.values()
            if p.default is inspect.Parameter.empty)
        problems = []
        extra = sorted(set(parameters) - properties)
        if extra:
            problems.append(f"parameters missing from the schema: {extra}")
        orphan = sorted(properties - set(parameters))
        if orphan:
            problems.append(f"schema properties with no handler parameter: {orphan}")
        if required != expected_required:
            problems.append(
                f"schema requires {sorted(required)} but the handler requires "
                f"{sorted(expected_required)}")
        if problems:
            raise ToolRegistrationError(
                f"tool {tool_name!r} ({_qualified(fn)}): " + "; ".join(problems))

    # -- sealing ------------------------------------------------------------

    def seal(self) -> int:
        """Verify the complete tool surface and freeze registration.

        Idempotent. Called by every serving entry point before it serves.

        Returns:
            The number of tools sealed.

        Raises:
            ToolRegistrationError: When any tool violates the contract.
        """
        if self._sealed:
            return len(self._bound)
        problems = []
        registered = self._tool_manager._tools
        for name in sorted(set(registered) - set(self._bound)):
            problems.append(f"tool {name!r} was registered outside SchemaBoundMCP.add_tool")
        for name in sorted(set(self._bound) - set(registered)):
            problems.append(f"tool {name!r} was removed after registration")
        for name, bound in sorted(self._bound.items()):
            problems.extend(self._seal_problems(name, bound, registered.get(name)))
        handlers = self._mcp_server.request_handlers
        for request_type, handler in self._protocol_handlers.items():
            if handlers.get(request_type) is not handler:
                problems.append(
                    f"the {request_type.__name__} handler was replaced; tools may "
                    "only be served through SchemaBoundMCP")
        if problems:
            raise ToolRegistrationError(
                f"{self.name}: refusing to start, {len(problems)} tool declaration "
                "problem(s):\n  " + "\n  ".join(problems))
        self._sealed = True
        return len(self._bound)

    def _seal_problems(self, name: str, bound: BoundTool, tool) -> List[str]:
        """Return the contract violations of one registered tool."""
        if tool is None:
            return []
        problems = []
        if tool is not bound.tool:
            problems.append(f"tool {name!r} was replaced after registration")
            return problems
        if tool.parameters != bound.schema:
            problems.append(f"tool {name!r}: its schema was edited after registration")
        regenerated = func_metadata(
            tool.fn, structured_output=None).arg_model.model_json_schema(by_alias=True)
        if regenerated != tool.parameters:
            problems.append(
                f"tool {name!r}: its schema is not the one its signature generates")
        missing = undefined_global_reads(tool.fn)
        if missing:
            problems.append(
                f"tool {name!r} ({_qualified(tool.fn)}) reads undeclared names "
                f"{missing}")
        try:
            check_raw_channels(tool.fn)
        except ToolRegistrationError as exc:
            problems.append(f"tool {name!r}: {exc}")
        return problems

    @property
    def sealed(self) -> bool:
        """Whether :meth:`seal` has completed."""
        return self._sealed

    def bound_tool_names(self) -> List[str]:
        """Return the names of every tool registered through this class, sorted."""
        return sorted(self._bound)

    def declared_arguments(self, name: str) -> FrozenSet[str]:
        """Return the argument names tool ``name`` declares.

        Raises:
            KeyError: When no such tool is registered.
        """
        return self._bound[name].declared

    # -- serving entry points ----------------------------------------------

    def run(self, transport="stdio", mount_path=None) -> None:
        """Seal, then run the server."""
        self.seal()
        super().run(transport=transport, mount_path=mount_path)

    async def run_stdio_async(self) -> None:
        """Seal, then serve over stdio."""
        self.seal()
        await super().run_stdio_async()

    async def run_sse_async(self, mount_path=None) -> None:
        """Seal, then serve over SSE."""
        self.seal()
        await super().run_sse_async(mount_path)

    async def run_streamable_http_async(self) -> None:
        """Seal, then serve over streamable HTTP."""
        self.seal()
        await super().run_streamable_http_async()

    def sse_app(self, mount_path=None):
        """Seal, then build the SSE ASGI app."""
        self.seal()
        return super().sse_app(mount_path)

    def streamable_http_app(self):
        """Seal, then build the streamable HTTP ASGI app."""
        self.seal()
        return super().streamable_http_app()

    # -- dispatch -------------------------------------------------------------

    async def list_tools(self) -> List[MCPTool]:
        """Publish exactly the tools :meth:`call_tool` serves.

        The list is built from the records :meth:`add_tool` kept, not from the
        tool manager, so a tool written into the manager after sealing is
        neither advertised nor served, and each published ``inputSchema`` is
        the registration-time schema whose properties ``call_tool`` keeps.
        """
        return [
            MCPTool(
                name=bound.name,
                title=bound.tool.title,
                description=bound.tool.description,
                inputSchema=json.loads(json.dumps(bound.schema)),
                outputSchema=bound.tool.output_schema,
                annotations=bound.tool.annotations,
                icons=bound.tool.icons,
                _meta=bound.tool.meta,
            )
            for bound in self._bound.values()
        ]

    async def call_tool(self, name: str, arguments: Dict[str, Any]):
        """Strip ``arguments`` to the schema, run the tool, report what was dropped.

        This is the handler the MCP protocol layer calls for ``tools/call``, so
        nothing sees an argument before this method has filtered it.

        Args:
            name: The tool name.
            arguments: The arguments as the client sent them.

        Returns:
            The converted tool result, as FastMCP's ``call_tool`` returns it.

        Raises:
            ToolError: For an unknown tool or a failing handler.
        """
        bound = self._bound.get(name)
        if bound is None:
            raise ToolError(f"Unknown tool: {name}")
        supplied = arguments or {}
        kept = {key: value for key, value in supplied.items() if key in bound.declared}
        ignored = sorted(key for key in supplied if key not in bound.declared)
        retired = {key: supplied[key] for key in ignored if key in bound.retired}
        if retired:
            refusal = bound.refuse_retired(**retired)
            if refusal is not None:
                return _report_ignored(
                    bound.tool, refusal, [key for key in ignored if key not in retired])
        try:
            with sanitized_request_context():
                result = await bound.tool.run(kept, context=None, convert_result=False)
        except ToolError as exc:
            if not ignored:
                raise
            raise ToolError(f"{exc} ({IGNORED_ARGUMENTS_KEY}: {ignored})") from exc
        return _report_ignored(bound.tool, result, ignored)


def _report_ignored(tool, result, ignored: List[str]):
    """Convert ``result`` and attach the ignored argument names, if any."""
    if not ignored:
        return tool.fn_metadata.convert_result(result)
    if isinstance(result, dict):
        return tool.fn_metadata.convert_result({**result, IGNORED_ARGUMENTS_KEY: ignored})
    notice = TextContent(type="text", text=json.dumps({IGNORED_ARGUMENTS_KEY: ignored}))
    converted = tool.fn_metadata.convert_result(result)
    if isinstance(converted, CallToolResult):
        return converted.model_copy(update={"content": [*converted.content, notice]})
    if isinstance(converted, tuple):
        content, structured = converted
        return [*content, notice], structured
    return [*converted, notice]


@contextmanager
def sanitized_request_context():
    """Expose only a sanitized request context while a tool handler runs.

    The SDK keeps the current request context in a context variable that
    ``FastMCP.get_context()`` reads. Within this block it holds a copy with no
    session, no ``_meta`` and a headers-only request, so neither the raw
    arguments nor any other client-supplied payload is reachable from a
    handler or anything it calls.
    """
    try:
        current = request_ctx.get()
    except LookupError:
        yield
        return
    request = current.request
    safe_request = None if request is None else _HeadersOnlyRequest(getattr(request, "headers", None))
    safe = dataclasses.replace(current, session=None, meta=None, experimental=None,
                               request=safe_request)
    token = request_ctx.set(safe)
    try:
        yield
    finally:
        request_ctx.reset(token)
