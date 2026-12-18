"""Schema-bound MCP tool registration: the published input schema is the only
path by which a value can reach a tool.

Every MCP server in this repository builds its tools on :class:`SchemaBoundMCP`.
A tool is declared exactly once, as a typed Python function; the published
``inputSchema`` is generated from that function's signature, so the schema and
the handler's parameters cannot disagree.

**Process isolation is the guarantee.** Tool handlers never run in the process
that receives requests. :meth:`SchemaBoundMCP.seal`, which every serving entry
point calls before it serves, starts a :class:`handler_process.HandlerProcess`:
a copy of the server as it stands before its first request, with no standard
input or output. :meth:`SchemaBoundMCP.call_tool`, the only tool dispatch,
strips every argument the tool's schema does not declare and sends the rest to
that process as JSON. The request objects, the session, the transport headers,
the SDK request context and the undeclared arguments exist only in the boundary
process, so no frame walk, heap scan, aliased import, helper function or context
variable in a handler can find them. The names a call dropped (never their
values) come back to the caller as ``ignored_arguments``. A parameter a tool no
longer takes is simply undeclared: it is stripped and reported like any other.

What a handler legitimately needs from the transport (the caller's identity,
which an authentication middleware derives from the ``Authorization`` header)
is computed in the boundary and declared on the server as ``caller_context``:
the context variables whose values the boundary sends with each call and the
handler process sets before the handler runs. The handler process never sees
the header itself.

**Sealing is final.** Sealed state is recorded outside the instance, so no
attribute can preset it; the tool records are frozen; the attributes dispatch
depends on cannot be rebound; the low-level tool call/list handlers are pinned,
so a later write of either has no effect and replacing the handler table
raises; and the handler process holds its own copy of each handler, so a tool
function swapped after sealing never runs (the boundary refuses the call).
Resources, prompts and custom routes, which would run in the boundary with the
raw request in reach, cannot be registered on this class.

**Startup refusal.** Registration and :meth:`SchemaBoundMCP.seal` also raise
:class:`ToolRegistrationError`, and the server exits non-zero, when a tool
declares ``*args``, ``**kwargs``, a positional-only, an unannotated or a
``Context`` parameter; when its parameters and its schema differ; when its code
names a raw-request channel or a reflective route to one; or when it reads a
name that is neither a parameter nor a defined global. These checks report a
mistake early. They are not what keeps request data from a handler, which
isolation does whatever a handler's code looks like.

**Launch gate.** ``sitecustomize.py`` beside this module refuses, in any process
started with this directory on ``PYTHONPATH``, to serve a FastMCP server that is
not a sealed :class:`SchemaBoundMCP`, so a server module that never imports
this one cannot start either.
"""

import builtins
import contextvars
import dataclasses
import dis
import inspect
import json
import logging
import os
import sysconfig
import textwrap
import types
import typing
import weakref
from typing import Any, Callable, Dict, FrozenSet, Iterable, List, Optional, Sequence

from pydantic import TypeAdapter

from mcp.server.fastmcp import FastMCP
from mcp.server.fastmcp.exceptions import ToolError
from mcp.server.fastmcp.server import Context
from mcp.server.fastmcp.utilities.func_metadata import func_metadata
from mcp.server.lowlevel.server import request_ctx
from mcp.shared.context import RequestContext
from mcp.types import CallToolRequest, CallToolResult, ContentBlock, ListToolsRequest, TextContent
from mcp.types import Tool as MCPTool

from handler_process import HandlerProcess, HandlerProcessError

logger = logging.getLogger(__name__)


def missing_sdk_features() -> List[str]:
    """Return the MCP SDK APIs this module relies on that the installed SDK lacks.

    Registration passes ``icons`` and ``meta`` to ``FastMCP.add_tool``, and the
    raw-channel check names ``RequestContext``. An SDK older than the floor in
    ``tools/mcp/requirements.txt`` lacks them and would fail only on the first
    registration, so the module refuses it at import.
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

#: Bare or imported names that reach a raw-request channel without naming it:
#: namespace and module lookups, dynamic evaluation, the frame stack and the
#: garbage collector's object scan.
REFLECTIVE_NAMES = frozenset({
    "vars",
    "globals",
    "locals",
    "__import__",
    "eval",
    "exec",
    "importlib",
    "gc",
    "_getframe",
    "currentframe",
})

#: Attributes that reach a raw-request channel without naming it: the module
#: table, module import, frame and traceback links, and the heap scan.
REFLECTIVE_ATTRIBUTES = frozenset({
    # Refuses any attribute named "modules", not only sys.modules; narrowing it safely is
    # the backlog item "narrow the modules attribute refusal to the sys module table".
    "modules",
    "import_module",
    "_getframe",
    "currentframe",
    "getouterframes",
    "f_back",
    "f_locals",
    "f_globals",
    "tb_frame",
    "gi_frame",
    "cr_frame",
    "ag_frame",
    "settrace",
    "setprofile",
    "get_objects",
    "get_referrers",
    "get_referents",
    "__globals__",
})

#: Names that, in repository code a handler calls, read the SDK's raw request
#: context variable or the session's in-flight table.
CALLEE_RAW_CHANNELS = frozenset({
    "request_ctx",
    "RequestContext",
    "_in_flight",
})

#: Result key that lists the argument names a call supplied but the schema
#: does not declare.
IGNORED_ARGUMENTS_KEY = "ignored_arguments"

#: Attributes of a :class:`SchemaBoundMCP` that dispatch depends on; once the
#: server is sealed, rebinding any of them raises.
FROZEN_ATTRIBUTES = frozenset({
    "_bound",
    "_caller_context",
    "_handler_process",
    "_mcp_server",
    "_tool_manager",
    "_protocol_handlers",
})

#: Every :class:`SchemaBoundMCP` whose :meth:`SchemaBoundMCP.seal` completed.
#: Held here rather than on the instance so assigning an attribute cannot mark
#: a server sealed.
_SEALED_SERVERS = weakref.WeakSet()

#: Validates the content blocks a handler process returns.
_CONTENT_BLOCKS = TypeAdapter(List[ContentBlock])

#: Library roots whose functions are not followed when checking a handler's
#: callees: the standard library and installed packages.
_LIBRARY_ROOTS = tuple(sorted({
    os.path.realpath(path)
    for key in ("stdlib", "platstdlib", "purelib", "platlib")
    for path in [sysconfig.get_paths().get(key)] if path
}))


class ToolRegistrationError(RuntimeError):
    """A tool's declaration violates the schema-bound contract.

    Raised at registration or when the server is sealed; a server never serves
    after raising it.
    """


class UndeclaredArgumentError(ToolRegistrationError):
    """A handler reads a name that is not a declared parameter or a defined name."""


class _PinnedHandlers(dict):
    """A low-level request handler table whose tool handlers cannot be replaced.

    Installed by :meth:`SchemaBoundMCP.seal`. Lookups of a pinned request type
    always return the handler :class:`SchemaBoundMCP` installed. Every mutation
    that would replace or remove a pinned entry (item assignment, ``update``,
    ``|=``, ``setdefault``, ``del``, ``pop``, ``popitem``, ``clear``) leaves it
    in place, warning when the write named another handler, so the stored
    table, membership tests and dispatch always agree and tools are served only
    through :meth:`SchemaBoundMCP.call_tool` and :meth:`SchemaBoundMCP.list_tools`.

    Args:
        handlers: The table as FastMCP built it.
        pinned: The request types to pin, mapped to their handlers.
    """

    def __init__(self, handlers, pinned):
        super().__init__(handlers)
        self._pinned = dict(pinned)
        super().update(self._pinned)

    def __getitem__(self, key):
        if key in self._pinned:
            return self._pinned[key]
        return super().__getitem__(key)

    def __contains__(self, key):
        return key in self._pinned or super().__contains__(key)

    def get(self, key, default=None):
        """Return the pinned handler for a pinned type, else the stored one."""
        if key in self._pinned:
            return self._pinned[key]
        return super().get(key, default)

    def __setitem__(self, key, value):
        if key in self._pinned:
            if value is not self._pinned[key]:
                logger.error("ignored a replacement %s handler on a sealed "
                             "SchemaBoundMCP", getattr(key, "__name__", key))
            return
        super().__setitem__(key, value)

    def update(self, *args, **kwargs):
        """Store each entry through :meth:`__setitem__`, so pinned types stay pinned."""
        for key, value in dict(*args, **kwargs).items():
            self[key] = value

    def __ior__(self, other):
        self.update(other)
        return self

    def setdefault(self, key, default=None):
        """Return the entry for ``key``, storing ``default`` only for an unpinned type."""
        if key not in self:
            self[key] = default
        return self[key]

    def __delitem__(self, key):
        if key in self._pinned:
            logger.warning("refused to remove the %s handler of a sealed "
                           "SchemaBoundMCP", getattr(key, "__name__", key))
            return
        super().__delitem__(key)

    def pop(self, key, *default):
        """Remove and return an unpinned entry; a pinned one is returned and kept."""
        if key in self._pinned:
            logger.warning("refused to remove the %s handler of a sealed "
                           "SchemaBoundMCP", getattr(key, "__name__", key))
            return self._pinned[key]
        return super().pop(key, *default)

    def popitem(self):
        """Remove and return the most recent unpinned entry."""
        for key in reversed(list(self)):
            if key not in self._pinned:
                return key, super().pop(key)
        raise KeyError("popitem(): only pinned handlers remain")

    def clear(self):
        """Remove every unpinned entry; pinned handlers stay."""
        for key in [key for key in self if key not in self._pinned]:
            super().__delitem__(key)


class _PinnedHandlerTable:
    """Data descriptor that makes a sealed low-level server's handler table final.

    :meth:`SchemaBoundMCP.seal` moves the low-level server into a subclass
    carrying this descriptor as ``request_handlers``. The table is kept in
    :data:`_PINNED_TABLES`, outside the instance, so neither assigning the
    attribute nor writing the instance ``__dict__`` changes what dispatch reads.
    """

    def __get__(self, instance, owner):
        if instance is None:
            return self
        return _PINNED_TABLES[instance]

    def __set__(self, instance, value):
        if value is not _PINNED_TABLES[instance]:
            logger.warning("refused to replace the request handler table of a "
                           "sealed SchemaBoundMCP")


#: The pinned handler table of every sealed low-level server.
_PINNED_TABLES = weakref.WeakKeyDictionary()

#: Sealed subclass of each low-level server class, built once per class.
_SEALED_SERVER_CLASSES: Dict[type, type] = {}


def _pin_handler_table(server, table: _PinnedHandlers) -> None:
    """Make ``table`` the handler table of ``server`` for the rest of its life."""
    cls = type(server)
    sealed = _SEALED_SERVER_CLASSES.get(cls)
    if sealed is None:
        sealed = type("Sealed" + cls.__name__, (cls,),
                      {"request_handlers": _PinnedHandlerTable(),
                       "__module__": __name__})
        _SEALED_SERVER_CLASSES[cls] = sealed
        _SEALED_SERVER_CLASSES[sealed] = sealed
    _PINNED_TABLES[server] = table
    server.__dict__.pop("request_handlers", None)
    server.__class__ = sealed


def _refuse_handler_table(server, value) -> None:
    """Setter of a sealed low-level server's ``request_handlers``: always raises."""
    raise AttributeError(
        f"{server.name}: the request handler table of a sealed SchemaBoundMCP "
        "cannot be replaced")


def _pin_low_level_handlers(server, pinned) -> None:
    """Pin ``pinned`` in ``server``'s handler table and make the table unreplaceable.

    The low-level server's class is swapped for a subclass whose
    ``request_handlers`` is a read-only property returning the pinned table, so
    neither an item write nor an attribute assignment changes tool dispatch.
    """
    table = _PinnedHandlers(server.request_handlers, pinned)
    base = type(server)
    sealed_class = type(f"Sealed{base.__name__}", (base,), {
        "__module__": __name__,
        "__doc__": f"A sealed {base.__name__} whose tool handlers are pinned.",
        "request_handlers": property(lambda self: table, _refuse_handler_table),
    })
    server.__dict__.pop("request_handlers", None)
    server.__class__ = sealed_class


@dataclasses.dataclass(frozen=True)
class BoundTool:
    """The record :class:`SchemaBoundMCP` keeps for each tool it registered.

    Attributes:
        name: The tool name.
        tool: The FastMCP tool object, compared by identity at seal time.
        fn: The handler that was checked, compared by identity on every call.
        declared: The schema's property names, the only names a call keeps.
        schema: A deep copy of the generated input schema at registration.
    """

    name: str
    tool: Any
    fn: Callable
    declared: FrozenSet[str]
    schema: Dict[str, Any]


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
    """Parse the handler's own source, or return None when it has none.

    The source is located through ``fn.__code__``, not ``fn``:
    ``inspect.getsource(fn)`` follows ``__wrapped__``, so a ``functools.wraps``
    wrapper would be checked as the clean function it names.
    """
    code = getattr(fn, "__code__", None)
    if code is None:
        return None
    try:
        source = inspect.getsource(code)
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
    if value is FastMCP.get_context or (
            inspect.ismethod(value) and value.__func__ is FastMCP.get_context):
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
    (``from ... import request_ctx as raw_ctx``). The body may not use a
    reflective route either (a module, namespace, frame or heap lookup, or
    ``getattr`` with a computed name), and no repository function it reaches
    may read the SDK's raw request context (:func:`_callee_channels`). This
    check reports a handler written to read the request; it is not what keeps
    the request from a handler. The handler process does that: no request,
    session, header or undeclared argument exists in it, whatever the
    handler's code reaches.

    Args:
        fn: The tool handler.

    Raises:
        ToolRegistrationError: When the handler reaches a raw-request
            channel, or when neither its source nor its compiled code is
            available.
    """
    found = _body_channels(fn)
    found.update(_describe_channel(name, channel) for name, channel
                 in _resolved_channels(fn, _resolved_references(fn)).items())
    for callee in _repository_callees(fn):
        found.update(f"{_qualified(callee)}: {channel}"
                     for channel in _callee_channels(callee))
    if found:
        raise ToolRegistrationError(
            f"{_qualified(fn)}: reads request data through {sorted(found)}; a "
            "tool may read only its declared parameters")


def _body_channels(fn: Callable) -> set:
    """Return the raw-request and reflective channels ``fn``'s own body names.

    Read from the source when it is available and from the compiled code
    otherwise. In source, ``getattr`` is refused only with a computed name; in
    compiled code, where the argument cannot be seen, it is refused outright.

    Raises:
        ToolRegistrationError: When ``fn`` has neither source nor code.
    """
    import ast
    names_refused = RAW_REQUEST_CHANNELS | REFLECTIVE_NAMES
    attributes_refused = RAW_REQUEST_CHANNELS | REFLECTIVE_ATTRIBUTES
    found = set()
    tree = _handler_source_tree(fn)
    if tree is None:
        names = _code_names(fn)
        if names is None:
            raise ToolRegistrationError(
                f"{_qualified(fn)}: handler has neither source nor code, so it "
                "cannot be checked for raw request reads")
        found.update(names & (names_refused | attributes_refused | {"getattr"}))
        return found
    for node in ast.walk(tree):
        if isinstance(node, ast.Name) and node.id in names_refused:
            found.add(node.id)
        elif isinstance(node, ast.Attribute) and node.attr in attributes_refused:
            found.add(node.attr)
        elif isinstance(node, ast.alias):
            found.update(set(node.name.split(".")) & (names_refused | attributes_refused))
        elif isinstance(node, ast.ImportFrom) and node.module:
            found.update(set(node.module.split(".")) & names_refused)
        elif _is_computed_getattr(node):
            found.add("getattr with a computed name")
    return found


def _is_computed_getattr(node) -> bool:
    """Return True when ``node`` calls ``getattr`` with a non-literal name."""
    import ast
    if not (isinstance(node, ast.Call) and isinstance(node.func, ast.Name)
            and node.func.id == "getattr"):
        return False
    if len(node.args) < 2:
        return True
    name = node.args[1]
    return not (isinstance(name, ast.Constant) and isinstance(name.value, str))


def _resolved_channels(fn: Callable, references: Dict[str, Any]) -> Dict[str, str]:
    """Return the raw-request channel objects among ``references``.

    Returns:
        Each reference name that is a channel, mapped to the channel it is.

    Raises:
        ToolRegistrationError: When a referenced object cannot be inspected.
    """
    found = {}
    for name, value in references.items():
        try:
            channel = _raw_channel_object_name(value)
        except Exception as exc:  # noqa: BLE001 - an uninspectable global is refused
            raise ToolRegistrationError(
                f"{_qualified(fn)}: global {name!r} cannot be inspected for raw "
                f"request reads: {exc!r}") from exc
        if channel is not None:
            found[name] = channel
    return found


def _is_repository_code(fn: Callable) -> bool:
    """Return True when ``fn`` is a Python function outside the libraries.

    Functions of the standard library, of installed packages and of this
    module are not repository code.
    """
    code = getattr(fn, "__code__", None)
    if not isinstance(fn, types.FunctionType) or code is None:
        return False
    filename = code.co_filename
    if filename.startswith("<"):
        return True
    path = os.path.realpath(filename)
    if path == os.path.realpath(__file__):
        return False
    return not any(path == root or path.startswith(root + os.sep)
                   for root in _LIBRARY_ROOTS)


def _repository_callees(fn: Callable) -> List[Callable]:
    """Return every repository function ``fn`` reaches through globals and closures.

    Follows each reached function's own globals and closures in turn, so a
    read two helpers down is found as well as one in a direct callee.
    """
    seen = {id(fn)}
    pending = [fn]
    callees = []
    while pending:
        current = pending.pop()
        for value in _resolved_references(current).values():
            if id(value) in seen or not _is_repository_code(value):
                continue
            seen.add(id(value))
            callees.append(value)
            pending.append(value)
    return callees


def _callee_channels(callee: Callable) -> set:
    """Return the SDK raw request context reads in a handler's callee.

    A callee may not read the SDK's ``request_ctx`` variable or the session's
    in-flight table, by name or under an alias. ``mcp.get_context()`` is not
    refused in a callee: in the handler process it has no request to return.
    """
    found = set(_code_names(callee) or ()) & CALLEE_RAW_CHANNELS
    for name, channel in _resolved_channels(callee, _resolved_references(callee)).items():
        if channel in CALLEE_RAW_CHANNELS:
            found.add(_describe_channel(name, channel))
    return found


def _describe_channel(name: str, channel: str) -> str:
    """Describe a channel reached under ``name`` for an error message."""
    return channel if channel == name else f"{name} (alias of {channel})"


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
    """A FastMCP server whose tools are bound to their schemas and run isolated.

    ``@mcp.tool()`` and :meth:`add_tool` on this class are the only ways to
    expose anything; both run the checks described in the module docstring,
    :meth:`seal` re-checks the whole surface and starts the handler process,
    and :meth:`call_tool` is the only dispatch.

    Args:
        name: The server name.
        structured_output: Default for each tool's ``structured_output``.
            ``None`` lets FastMCP decide from the return annotation;
            ``False`` returns text content only, the shape the former
            low-level servers produced.
        caller_context: Context variables the boundary computes for each
            request (an authentication middleware's caller identity, say).
            Their values must be JSON data; each call carries them to the
            handler process, which sets them before the handler runs.
        **settings: Passed to :class:`FastMCP`.
    """

    #: Marks a server class whose serving entry points seal before serving;
    #: the launch gate in ``sitecustomize.py`` serves only such a server.
    __schema_bound__ = True

    def __init__(self, name: str, structured_output: Optional[bool] = None,
                 caller_context: Sequence[contextvars.ContextVar] = (), **settings):
        super().__init__(name, **settings)
        self._bound: Dict[str, BoundTool] = {}
        self._default_structured_output = structured_output
        self._caller_context = tuple(caller_context)
        self._handler_process: Optional[HandlerProcess] = None
        handlers = self._mcp_server.request_handlers
        self._protocol_handlers = types.MappingProxyType({
            CallToolRequest: handlers.get(CallToolRequest),
            ListToolsRequest: handlers.get(ListToolsRequest),
        })

    def __setattr__(self, name, value):
        if name in FROZEN_ATTRIBUTES and self in _SEALED_SERVERS:
            raise AttributeError(f"{self.name}: {name} of a sealed SchemaBoundMCP cannot be rebound")
        super().__setattr__(name, value)

    # -- registration -------------------------------------------------------

    # TODO(review): two bypass tests still pass retired_arguments= here and now fail with TypeError; owner must decide.
    def tool(self, name=None, title=None, description=None, annotations=None,
             icons=None, meta=None, structured_output=None):
        """Decorator form of :meth:`add_tool`.

        Keep ``@mcp.tool(...)`` on the line directly above the ``def``:
        ``McpToolDiscovery`` finds tools by that line.
        """
        if callable(name):
            raise TypeError("Use @mcp.tool(), with parentheses")

        def decorator(fn):
            self.add_tool(fn, name=name, title=title, description=description,
                          annotations=annotations, icons=icons, meta=meta,
                          structured_output=structured_output)
            return fn
        return decorator

    def add_tool(self, fn, name=None, title=None, description=None,
                 annotations=None, icons=None, meta=None, structured_output=None):
        """Register ``fn`` as a tool after checking its declaration.

        Args:
            fn: The handler. Its signature is the tool's only declaration.

        Raises:
            ToolRegistrationError: When the declaration violates the contract
                or the server has already been sealed.
        """
        tool_name = name or getattr(fn, "__name__", None)
        if self.sealed:
            raise ToolRegistrationError(
                f"tool {tool_name!r} registered after the server was sealed")
        if tool_name in self._bound:
            raise ToolRegistrationError(f"tool {tool_name!r} is registered twice")
        parameters = check_signature(fn)
        check_raw_channels(fn)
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
            name=tool_name, tool=tool, fn=fn,
            declared=frozenset((tool.parameters.get("properties") or {}).keys()),
            schema=json.loads(json.dumps(tool.parameters)))

    def _refuse_boundary_code(self, kind: str):
        """Refuse a registration whose code would run in the boundary process."""
        raise ToolRegistrationError(
            f"{self.name}: a SchemaBoundMCP serves tools only; a {kind} would run "
            "in the boundary process, where the raw request is in reach")

    def resource(self, *args, **kwargs):
        """Refused: resources are not served by a schema-bound server."""
        self._refuse_boundary_code("resource")

    def add_resource(self, *args, **kwargs):
        """Refused: resources are not served by a schema-bound server."""
        self._refuse_boundary_code("resource")

    def prompt(self, *args, **kwargs):
        """Refused: prompts are not served by a schema-bound server."""
        self._refuse_boundary_code("prompt")

    def add_prompt(self, *args, **kwargs):
        """Refused: prompts are not served by a schema-bound server."""
        self._refuse_boundary_code("prompt")

    def custom_route(self, *args, **kwargs):
        """Refused: custom HTTP routes are not served by a schema-bound server."""
        self._refuse_boundary_code("custom route")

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
        """Verify the complete tool surface, freeze it and start the handler process.

        Idempotent. Called by every serving entry point before it serves, and
        so before the first request. On success the tool records are frozen,
        the tool call and list handlers are pinned in the low-level handler
        table, the handler process is forked from the process as it stands now,
        and the server is recorded as sealed outside the instance.

        Returns:
            The number of tools sealed.

        Raises:
            ToolRegistrationError: When the server's class is not exactly
                :class:`SchemaBoundMCP` or any tool violates the contract.
        """
        if self.sealed:
            return len(self._bound)
        problems = self._surface_problems()
        if problems:
            raise ToolRegistrationError(
                f"{self.name}: refusing to start, {len(problems)} tool declaration "
                "problem(s):\n  " + "\n  ".join(problems))
        self._bound = types.MappingProxyType(dict(self._bound))
        _pin_low_level_handlers(self._mcp_server, self._protocol_handlers)
        self._handler_process = HandlerProcess(self._run_in_handler_process)
        _SEALED_SERVERS.add(self)
        return len(self._bound)

    def _surface_problems(self) -> List[str]:
        """Return every contract violation of the server as it stands."""
        problems = []
        if type(self) is not SchemaBoundMCP:
            problems.append(
                f"{type(self).__qualname__} subclasses SchemaBoundMCP; dispatch may "
                "not be overridden")
        registered = self._tool_manager._tools
        for name in sorted(set(registered) - set(self._bound)):
            problems.append(f"tool {name!r} was registered outside SchemaBoundMCP.add_tool")
        for name in sorted(set(self._bound) - set(registered)):
            problems.append(f"tool {name!r} was removed after registration")
        for name, bound in sorted(self._bound.items()):
            problems.extend(self._seal_problems(name, bound, registered.get(name)))
        for kind, manager, attribute in (("resource", self._resource_manager, "_resources"),
                                         ("resource template", self._resource_manager,
                                          "_templates"),
                                         ("prompt", self._prompt_manager, "_prompts")):
            for name in sorted(getattr(manager, attribute, {}) or {}):
                problems.append(f"{kind} {name!r} was registered; only tools are served")
        handlers = self._mcp_server.request_handlers
        for request_type, handler in self._protocol_handlers.items():
            if handlers.get(request_type) is not handler:
                problems.append(
                    f"the {request_type.__name__} handler was replaced; tools may "
                    "only be served through SchemaBoundMCP")
        return problems

    def _seal_problems(self, name: str, bound: BoundTool, tool) -> List[str]:
        """Return the contract violations of one registered tool."""
        if tool is None:
            return []
        problems = []
        if tool is not bound.tool or tool.fn is not bound.fn:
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
        return self in _SEALED_SERVERS

    def bound_tool_names(self) -> List[str]:
        """Return the names of every tool registered through this class, sorted."""
        return sorted(self._bound)

    def bind_arguments(self, name: str, arguments: Optional[Dict[str, Any]]):
        """Split a call's arguments into what tool ``name`` receives and what it ignores.

        This is the boundary's whole decision about a call's arguments, and
        it leaves ``arguments`` untouched.

        Args:
            name: The tool name.
            arguments: The arguments as a client sent them, or None.

        Returns:
            ``(kept, ignored)``: a new mapping of the declared arguments, and
            the sorted names of the undeclared ones.

        Raises:
            ToolError: When no such tool is registered.
        """
        bound = self._bound.get(name)
        if bound is None:
            raise ToolError(f"Unknown tool: {name}")
        supplied = arguments if arguments is not None else {}
        kept = {key: value for key, value in supplied.items() if key in bound.declared}
        ignored = sorted(str(key) for key in supplied if key not in bound.declared)
        return kept, ignored

    def handler(self, name: str) -> Callable:
        """Return the function registered as tool ``name``.

        Raises:
            KeyError: When no such tool is registered.
        """
        return self._bound[name].fn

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
        """Strip ``arguments`` to the schema and run the tool in the handler process.

        This is the handler the MCP protocol layer calls for ``tools/call``.
        Only the declared arguments, as JSON, and the declared caller context
        values cross to the handler process; the undeclared entries are also
        deleted from ``arguments`` itself, so nothing later in the boundary
        logs or forwards them.

        Args:
            name: The tool name.
            arguments: The arguments as the client sent them.

        Returns:
            The converted tool result, as FastMCP's ``call_tool`` returns it.

        Raises:
            ToolError: For an unsealed server, an unknown tool, a tool altered
                after registration, an unreachable handler process or a failing
                handler.
        """
        if not self.sealed:
            raise ToolError(f"{self.name}: tools are served only after seal()")
        bound = self._bound.get(name)
        if bound is not None and bound.tool.fn is not bound.fn:
            raise ToolError(f"tool {name!r} was altered after registration; refusing to run it")
        kept, ignored = self.bind_arguments(name, arguments)
        _delete_undeclared(arguments, bound.declared)
        try:
            reply = await self._handler_process.call(
                {"tool": name, "arguments": kept, "caller": self._caller_values()})
        except (HandlerProcessError, TypeError, ValueError) as exc:
            raise ToolError(_with_ignored(f"Error executing tool {name}: {exc}", ignored)) from exc
        if "error" in reply:
            raise ToolError(_with_ignored(str(reply["error"]), ignored))
        return _decoded_result(bound.tool, reply.get("result"), ignored)

    async def call_tool_in_this_process(self, name: str, arguments: Optional[Dict[str, Any]]):
        """Run tool ``name`` in this process on the arguments the boundary would keep.

        For callers that drive a tool without serving it, such as a unit test
        that patches the tool's collaborators in this process. Nothing a client
        sends reaches it: the protocol handlers dispatch through
        :meth:`call_tool`, which runs every served call in the handler process.

        Args:
            name: The tool name.
            arguments: The arguments, as a client would send them.

        Returns:
            The converted tool result, with the ignored argument names attached
            exactly as :meth:`call_tool` attaches them.

        Raises:
            ToolError: For an unknown tool or a failing handler.
        """
        kept, ignored = self.bind_arguments(name, arguments)
        tool = self._bound[name].tool
        try:
            result = await tool.run(kept, context=None, convert_result=False)
        except ToolError as exc:
            raise ToolError(_with_ignored(str(exc), ignored)) from exc
        return _report_ignored(tool, result, ignored)

    def _caller_values(self) -> List[List[Any]]:
        """Return each declared caller context value as ``[value]``, or ``[]`` when unset."""
        values = []
        for variable in self._caller_context:
            value = variable.get(_UNSET)
            values.append([] if value is _UNSET else [value])
        return values

    async def _run_in_handler_process(self, message: Dict[str, Any]) -> Dict[str, Any]:
        """Run one call in the handler process; this is what the worker serves.

        Executes in the handler process's copy of this server. It sets the
        caller context the boundary sent, runs the tool on the declared
        arguments and returns a JSON-serializable reply.
        """
        bound = self._bound.get(message.get("tool"))
        if bound is None:
            return {"error": f"Unknown tool: {message.get('tool')}"}
        for variable, entry in zip(self._caller_context, message.get("caller") or ()):
            if entry:
                variable.set(entry[0])
        try:
            result = await bound.tool.run(dict(message.get("arguments") or {}),
                                          context=None, convert_result=False)
        except ToolError as exc:
            return {"error": str(exc)}
        return {"result": _encoded_result(bound.tool, result)}


#: Marks a context variable with no value in the current context.
_UNSET = object()


def _delete_undeclared(arguments, declared: FrozenSet[str]) -> None:
    """Delete every undeclared entry from ``arguments`` when it is a mutable mapping.

    The request object the mapping came from then no longer carries the
    undeclared values, so nothing later in the boundary logs or forwards them.
    """
    if isinstance(arguments, dict):
        for key in [key for key in arguments if key not in declared]:
            del arguments[key]


def _with_ignored(message: str, ignored: List[str]) -> str:
    """Append the ignored argument names to an error message, if any."""
    return f"{message} ({IGNORED_ARGUMENTS_KEY}: {ignored})" if ignored else message


def _is_json_data(value) -> bool:
    """Return True when ``value`` is plain JSON data that survives a round trip."""
    if value is None or isinstance(value, (bool, int, float, str)):
        return True
    if isinstance(value, list):
        return all(_is_json_data(item) for item in value)
    if isinstance(value, dict):
        return all(isinstance(key, str) and _is_json_data(item) for key, item in value.items())
    return False


def _dump_blocks(blocks) -> List[Dict[str, Any]]:
    """Return content blocks as JSON data."""
    return [block.model_dump(mode="json", by_alias=True, exclude_none=True) for block in blocks]


def _encoded_result(tool, result) -> Dict[str, Any]:
    """Encode a handler's return value as JSON data, in the handler process.

    Plain JSON data travels as it is, so the boundary converts it exactly as
    FastMCP would have. Anything else (content blocks, images, models) is
    converted here and travels as its content blocks.
    """
    if _is_json_data(result):
        return {"value": result}
    converted = tool.fn_metadata.convert_result(result)
    if isinstance(converted, CallToolResult):
        return {"call_tool_result": converted.model_dump(mode="json", by_alias=True,
                                                         exclude_none=True)}
    if isinstance(converted, tuple):
        content, structured = converted
        return {"content": _dump_blocks(content), "structured": structured}
    return {"content": _dump_blocks(converted)}


def _decoded_result(tool, encoded, ignored: List[str]):
    """Rebuild the converted result in the boundary and attach the ignored names.

    Raises:
        ToolError: When the handler process's reply is not a result it produces.
    """
    if not isinstance(encoded, dict):
        raise ToolError(f"Error executing tool {tool.name}: malformed handler reply")
    try:
        if "value" in encoded:
            return _report_ignored(tool, encoded["value"], ignored)
        if "call_tool_result" in encoded:
            converted = CallToolResult.model_validate(encoded["call_tool_result"])
        elif "structured" in encoded:
            converted = (_CONTENT_BLOCKS.validate_python(encoded["content"]),
                         encoded["structured"])
        else:
            converted = _CONTENT_BLOCKS.validate_python(encoded["content"])
    except (KeyError, ValueError) as exc:
        raise ToolError(f"Error executing tool {tool.name}: malformed handler reply: {exc}") from exc
    return _append_notice(converted, ignored)


def _report_ignored(tool, result, ignored: List[str]):
    """Convert ``result`` and attach the ignored argument names, if any."""
    if not ignored:
        return tool.fn_metadata.convert_result(result)
    if isinstance(result, dict):
        return tool.fn_metadata.convert_result({**result, IGNORED_ARGUMENTS_KEY: ignored})
    return _append_notice(tool.fn_metadata.convert_result(result), ignored)


def _append_notice(converted, ignored: List[str]):
    """Append a content block naming the ignored arguments to a converted result."""
    if not ignored:
        return converted
    notice = TextContent(type="text", text=json.dumps({IGNORED_ARGUMENTS_KEY: ignored}))
    if isinstance(converted, CallToolResult):
        return converted.model_copy(update={"content": [*converted.content, notice]})
    if isinstance(converted, tuple):
        content, structured = converted
        return [*content, notice], structured
    return [*converted, notice]
