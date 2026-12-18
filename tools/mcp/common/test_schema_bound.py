"""Regression cover for ``schema_bound``: the published schema is the only path.

These tests are cover, not the guarantee. The guarantee is that
:class:`SchemaBoundMCP` refuses to register or to start a server whose tools
violate the contract; each test below pins one refusal or one boundary
behaviour so a change that weakens the mechanism is noticed.
"""

import asyncio
import json
import os
import re
import subprocess
import sys
import textwrap
import unittest
from pathlib import Path
from unittest import mock

_DIR = os.path.dirname(os.path.abspath(__file__))
if _DIR not in sys.path:
    sys.path.insert(0, _DIR)

from mcp.server.fastmcp.tools.base import Tool  # noqa: E402
from mcp.server.lowlevel.server import request_ctx  # noqa: E402
from mcp.shared.context import RequestContext  # noqa: E402
from mcp.types import CallToolRequest, ListToolsRequest  # noqa: E402

import schema_bound  # noqa: E402
from schema_bound import (  # noqa: E402
    IGNORED_ARGUMENTS_KEY,
    SchemaBoundMCP,
    ToolRegistrationError,
)

_REPO_ROOT = Path(_DIR).parent.parent.parent

#: The SDK's request context variable under another name, as a handler module
#: could import it.
_ALIASED_CTX = request_ctx

#: Bound to ``request_ctx`` only after a handler that reads it is registered.
_LATE_ALIAS = None


def _call(server, name, arguments):
    """Dispatch a tool call through the server's enforced entry point."""
    return asyncio.run(server.call_tool(name, arguments))


def _content(result):
    """Return the content blocks of a converted tool result."""
    return result[0] if isinstance(result, tuple) else result


#: A server whose ``get_context()`` a callee reads the request context through.
_CONTEXT_SERVER = SchemaBoundMCP("context-reader")


def _observed_context():
    """Return what a handler's callee can see of the current request context.

    Defined at module level, not in a handler, so the handler itself names no
    raw channel; this is the indirect read the runtime sanitization covers. It
    reads through ``get_context()``, the path a callee may use, because a
    callee that reads the SDK's ``request_ctx`` directly is refused.
    """
    current = _CONTEXT_SERVER.get_context().request_context
    return {
        "session": current.session,
        "meta": current.meta,
        "request_type": type(current.request).__name__,
        "authorization": current.request.headers.get("authorization"),
        "has_body": hasattr(current.request, "body") or hasattr(current.request, "_body"),
    }


class RegistrationRefusalTest(unittest.TestCase):
    """A handler whose declaration can disagree with its schema is refused."""

    def setUp(self):
        self.mcp = SchemaBoundMCP("test")

    def test_var_keyword_is_refused(self):
        with self.assertRaisesRegex(ToolRegistrationError, r"\*\*kwargs"):
            @self.mcp.tool()
            def submit(prompt: str = "", **kwargs) -> dict:
                return {"prompt": prompt, "extra": kwargs}

    def test_var_positional_is_refused(self):
        with self.assertRaisesRegex(ToolRegistrationError, r"\*args"):
            @self.mcp.tool()
            def submit(*args: str) -> dict:
                return {"args": args}

    def test_unannotated_parameter_is_refused(self):
        with self.assertRaisesRegex(ToolRegistrationError, "no type annotation"):
            @self.mcp.tool()
            def submit(prompt: str = "", model="") -> dict:
                return {"prompt": prompt, "model": model}

    def test_extra_handler_parameter_is_refused(self):
        """A wrapper taking a parameter its published (wrapped) schema lacks."""
        def inner(prompt: str = "") -> dict:
            return {"prompt": prompt}

        def submit(prompt: str = "", queue_behind_inflight: bool = False) -> dict:
            return inner(prompt)

        submit.__wrapped__ = inner

        with self.assertRaisesRegex(ToolRegistrationError,
                                    r"parameters missing from the schema: \['queue_behind_inflight'\]"):
            self.mcp.add_tool(submit)

    def test_schema_property_without_handler_parameter_is_refused(self):
        """A wrapped signature advertises a property the handler cannot receive."""
        def inner(prompt: str = "", queue_behind_inflight: bool = False) -> dict:
            return {"prompt": prompt}

        def submit(prompt: str = "") -> dict:
            return inner(prompt)

        submit.__wrapped__ = inner

        with self.assertRaisesRegex(ToolRegistrationError,
                                    r"schema properties with no handler parameter: \['queue_behind_inflight'\]"):
            self.mcp.add_tool(submit)

    def test_context_parameter_is_refused(self):
        from mcp.server.fastmcp import Context

        with self.assertRaisesRegex(ToolRegistrationError, "MCP Context"):
            @self.mcp.tool()
            def submit(prompt: str, ctx: Context) -> dict:
                return {"prompt": prompt}

    def test_raw_argument_read_through_context_is_refused(self):
        server = self.mcp

        with self.assertRaisesRegex(ToolRegistrationError, "reads request data"):
            @server.tool()
            def submit(prompt: str = "") -> dict:
                raw = server.get_context().request_context
                return {"prompt": prompt, "raw": str(raw)}

    def test_raw_argument_read_through_request_ctx_is_refused(self):
        with self.assertRaisesRegex(ToolRegistrationError, "request_ctx"):
            @self.mcp.tool()
            def submit(prompt: str = "") -> dict:
                return {"prompt": prompt, "raw": request_ctx.get()}

    def test_request_ctx_imported_under_an_alias_is_refused(self):
        with self.assertRaisesRegex(ToolRegistrationError, "request_ctx"):
            @self.mcp.tool()
            def submit(prompt: str = "") -> dict:
                from mcp.server.lowlevel.server import request_ctx as raw_ctx
                return {"prompt": prompt, "raw": raw_ctx.get()}

    def test_module_level_request_ctx_alias_is_refused(self):
        with self.assertRaisesRegex(ToolRegistrationError,
                                    r"_ALIASED_CTX \(alias of request_ctx\)"):
            @self.mcp.tool()
            def submit(prompt: str = "") -> dict:
                return {"prompt": prompt, "raw": _ALIASED_CTX.get()}

    def test_closure_alias_of_get_context_is_refused(self):
        fetch = self.mcp.get_context

        with self.assertRaisesRegex(ToolRegistrationError,
                                    r"fetch \(alias of get_context\)"):
            @self.mcp.tool()
            def submit(prompt: str = "") -> dict:
                return {"prompt": prompt, "raw": str(fetch())}

    def test_alias_defined_after_registration_is_refused_at_seal(self):
        global _LATE_ALIAS
        _LATE_ALIAS = None

        @self.mcp.tool()
        def submit(prompt: str = "") -> dict:
            return {"prompt": prompt, "raw": _LATE_ALIAS.get()}

        _LATE_ALIAS = request_ctx
        try:
            with self.assertRaisesRegex(ToolRegistrationError,
                                        r"_LATE_ALIAS \(alias of request_ctx\)"):
                self.mcp.seal()
        finally:
            _LATE_ALIAS = None

    def test_ordinary_globals_and_closures_are_accepted(self):
        server = self.mcp
        suffix = "!"

        @server.tool()
        def submit(prompt: str = "") -> dict:
            return {"prompt": json.dumps(prompt) + suffix}

        self.assertEqual(1, server.seal())

    def test_registration_after_seal_is_refused(self):
        self.mcp.seal()
        with self.assertRaisesRegex(ToolRegistrationError, "after the server was sealed"):
            @self.mcp.tool()
            def late(prompt: str = "") -> dict:
                return {"prompt": prompt}


class SealRefusalTest(unittest.TestCase):
    """Problems that only the assembled server can see stop it from starting."""

    def setUp(self):
        self.mcp = SchemaBoundMCP("test")

        @self.mcp.tool()
        def submit(prompt: str = "", queue_behind_inflight: bool = False) -> dict:
            """Submit a prompt."""
            return {"prompt": prompt, "queue": queue_behind_inflight}

    def test_well_formed_server_seals(self):
        self.assertEqual(1, self.mcp.seal())
        self.assertTrue(self.mcp.sealed)

    def test_undeclared_name_read_is_refused(self):
        @self.mcp.tool()
        def reads_undeclared(prompt: str = "") -> dict:
            return {"prompt": prompt, "queue": undeclared_queue_flag}  # noqa: F821

        with self.assertRaisesRegex(ToolRegistrationError,
                                    r"reads undeclared names \['undeclared_queue_flag'\]"):
            self.mcp.seal()

    def test_schema_property_added_after_registration_is_refused(self):
        tool = self.mcp._tool_manager.get_tool("submit")
        tool.parameters["properties"]["smuggled"] = {"type": "string"}
        with self.assertRaisesRegex(ToolRegistrationError, "edited after registration"):
            self.mcp.seal()

    def test_schema_property_removed_after_registration_is_refused(self):
        tool = self.mcp._tool_manager.get_tool("submit")
        del tool.parameters["properties"]["queue_behind_inflight"]
        with self.assertRaisesRegex(ToolRegistrationError, "edited after registration"):
            self.mcp.seal()

    def test_direct_tool_manager_registration_is_refused(self):
        def direct(prompt: str = "") -> dict:
            return {"prompt": prompt}

        self.mcp._tool_manager._tools["direct"] = Tool.from_function(direct)
        with self.assertRaisesRegex(ToolRegistrationError,
                                    "'direct' was registered outside SchemaBoundMCP.add_tool"):
            self.mcp.seal()

    def test_replaced_call_handler_is_refused(self):
        async def raw_call_tool(name, arguments):
            return []

        self.mcp._mcp_server.call_tool()(raw_call_tool)
        self.assertIsNot(None, self.mcp._mcp_server.request_handlers.get(CallToolRequest))
        with self.assertRaisesRegex(ToolRegistrationError, "CallToolRequest handler was replaced"):
            self.mcp.seal()

    def test_serving_seals_first(self):
        @self.mcp.tool()
        def reads_undeclared(prompt: str = "") -> dict:
            return {"queue": undeclared_queue_flag}  # noqa: F821

        with self.assertRaises(ToolRegistrationError):
            asyncio.run(self.mcp.run_stdio_async())
        with self.assertRaises(ToolRegistrationError):
            self.mcp.streamable_http_app()

    def test_tool_added_after_seal_is_not_published(self):
        @self.mcp.tool()
        def sealed_tool(prompt: str = "") -> dict:
            return {"prompt": prompt}

        self.mcp.seal()

        def late(prompt: str = "") -> dict:
            return {"prompt": prompt}

        self.mcp._tool_manager._tools["late"] = Tool.from_function(late)
        listed = [tool.name for tool in asyncio.run(self.mcp.list_tools())]
        self.assertIn("sealed_tool", listed)
        self.assertNotIn("late", listed)

    def test_server_process_exits_non_zero(self):
        script = textwrap.dedent(f"""
            import sys
            sys.path.insert(0, {_DIR!r})
            from schema_bound import SchemaBoundMCP
            mcp = SchemaBoundMCP("broken")

            @mcp.tool()
            def submit(prompt: str = "") -> dict:
                return {{"queue": queue_behind_inflight}}

            mcp.run()
        """)
        result = subprocess.run([sys.executable, "-c", script], capture_output=True,
                                text=True, timeout=120, stdin=subprocess.DEVNULL)
        self.assertNotEqual(0, result.returncode)
        self.assertIn("ToolRegistrationError", result.stderr)
        self.assertIn("queue_behind_inflight", result.stderr)


class BoundaryStrippingTest(unittest.TestCase):
    """Undeclared arguments are dropped before the handler and reported back."""

    def setUp(self):
        self.mcp = SchemaBoundMCP("test")
        self.received = []

        @self.mcp.tool()
        def submit(prompt: str = "", queue_behind_inflight: bool = False) -> dict:
            """Submit a prompt."""
            self.received.append({"prompt": prompt, "queue": queue_behind_inflight})
            return {"ok": True}

        @self.mcp.tool()
        def echo(text: str = "") -> str:
            """Echo text."""
            return text

        self.mcp.seal()

    def test_undeclared_arguments_are_stripped_and_reported(self):
        result = _call(self.mcp, "submit",
                       {"prompt": "p", "smuggled": "x", "workstream_override": 1})
        self.assertEqual([{"prompt": "p", "queue": False}], self.received)
        content = _content(result)
        reported = json.loads(content[0].text)
        self.assertEqual(["smuggled", "workstream_override"], reported[IGNORED_ARGUMENTS_KEY])
        self.assertTrue(reported["ok"])
        self.assertNotIn('"x"', content[0].text)

    def test_declared_argument_takes_effect(self):
        result = _call(self.mcp, "submit", {"prompt": "p", "queue_behind_inflight": True})
        self.assertEqual([{"prompt": "p", "queue": True}], self.received)
        self.assertNotIn(IGNORED_ARGUMENTS_KEY, json.loads(_content(result)[0].text))

    def test_non_dict_result_reports_ignored_arguments_as_extra_content(self):
        result = _call(self.mcp, "echo", {"text": "hi", "smuggled": "x"})
        content = _content(result)
        self.assertEqual("hi", content[0].text)
        self.assertEqual({IGNORED_ARGUMENTS_KEY: ["smuggled"]}, json.loads(content[-1].text))

    def test_unknown_tool_is_an_error(self):
        from mcp.server.fastmcp.exceptions import ToolError
        with self.assertRaises(ToolError):
            _call(self.mcp, "never_registered", {})

    def test_declared_arguments_are_published(self):
        self.assertEqual(frozenset({"prompt", "queue_behind_inflight"}),
                         self.mcp.declared_arguments("submit"))
        tools = asyncio.run(self.mcp.list_tools())
        schema = {tool.name: tool.inputSchema for tool in tools}["submit"]
        self.assertEqual({"prompt", "queue_behind_inflight"}, set(schema["properties"]))


class ProtocolDispatchTest(unittest.TestCase):
    """Requests arriving through the low-level MCP handlers reach the enforced path.

    The transports dispatch ``tools/list`` and ``tools/call`` through
    ``_mcp_server.request_handlers``, not through ``SchemaBoundMCP.call_tool``
    directly, so these tests go through those handlers as a client would.
    """

    def setUp(self):
        self.mcp = SchemaBoundMCP("test")
        self.received = []

        @self.mcp.tool()
        def submit(prompt: str = "") -> dict:
            """Submit a prompt."""
            self.received.append(prompt)
            return {"ok": True}

        self.mcp.seal()

    def _handle(self, request):
        handler = self.mcp._mcp_server.request_handlers[type(request)]
        return asyncio.run(handler(request)).root

    def test_call_request_is_stripped_at_the_boundary(self):
        result = self._handle(CallToolRequest(
            method="tools/call",
            params={"name": "submit", "arguments": {"prompt": "p", "smuggled": "x"}}))
        self.assertFalse(result.isError, result.content)
        self.assertEqual(["p"], self.received)
        reported = json.loads(result.content[0].text)
        self.assertEqual(["smuggled"], reported[IGNORED_ARGUMENTS_KEY])
        self.assertNotIn('"x"', result.content[0].text)

    def test_list_request_publishes_the_bound_schema(self):
        result = self._handle(ListToolsRequest(method="tools/list"))
        self.assertEqual(["submit"], [tool.name for tool in result.tools])
        self.assertEqual({"prompt"}, set(result.tools[0].inputSchema["properties"]))


class SdkFeatureCheckTest(unittest.TestCase):
    """An MCP SDK without the APIs the module uses is detected, not met at runtime."""

    def test_installed_sdk_has_every_feature(self):
        self.assertEqual([], schema_bound.missing_sdk_features())

    def test_add_tool_without_icons_or_meta_is_reported(self):
        def old_add_tool(self, fn, name=None, title=None, description=None,
                         annotations=None, structured_output=None):
            return None

        with mock.patch.object(schema_bound.FastMCP, "add_tool", old_add_tool):
            self.assertEqual(["FastMCP.add_tool(icons=...)", "FastMCP.add_tool(meta=...)"],
                             schema_bound.missing_sdk_features())


class RetiredArgumentTest(unittest.TestCase):
    """A removed parameter is refused by name at the boundary, never received."""

    def setUp(self):
        self.mcp = SchemaBoundMCP("test")
        self.received = []

        def refuse(model: str = "") -> dict:
            if not model:
                return None
            return {"ok": False, "error": "model is no longer supported"}

        @self.mcp.tool(retired_arguments=refuse)
        def submit(prompt: str = "") -> dict:
            """Submit a prompt."""
            self.received.append(prompt)
            return {"ok": True}

        self.mcp.seal()

    def _result(self, arguments):
        return json.loads(_content(_call(self.mcp, "submit", arguments))[0].text)

    def test_retired_argument_is_not_published(self):
        self.assertEqual(frozenset({"prompt"}), self.mcp.declared_arguments("submit"))

    def test_supplied_retired_argument_refuses_the_call(self):
        result = self._result({"prompt": "p", "model": "opus", "smuggled": 1})
        self.assertEqual([], self.received)
        self.assertFalse(result["ok"])
        self.assertEqual(["smuggled"], result[IGNORED_ARGUMENTS_KEY])

    def test_empty_retired_argument_is_reported_as_ignored(self):
        result = self._result({"prompt": "p", "model": ""})
        self.assertEqual(["p"], self.received)
        self.assertEqual(["model"], result[IGNORED_ARGUMENTS_KEY])

    def test_retired_name_that_is_also_declared_is_refused(self):
        def refuse(prompt: str = "") -> dict:
            return None

        with self.assertRaisesRegex(ToolRegistrationError, "also declared parameters"):
            @SchemaBoundMCP("other").tool(retired_arguments=refuse)
            def other(prompt: str = "") -> dict:
                return {"prompt": prompt}


class SanitizedContextTest(unittest.TestCase):
    """While a handler runs, the request context carries no raw request data."""

    def test_handler_callees_see_only_headers(self):
        mcp = SchemaBoundMCP("test")
        seen = []

        @mcp.tool()
        def probe(prompt: str = "") -> dict:
            seen.append(_observed_context())
            return {"ok": True}

        mcp.seal()

        class _Request:
            headers = {"authorization": "Bearer token"}
            _body = b'{"params": {"arguments": {"smuggled": 1}}}'

            def body(self):
                return self._body

        original = RequestContext(request_id=1, meta=object(), session=object(),
                                  lifespan_context=None, request=_Request())
        token = request_ctx.set(original)
        try:
            _call(mcp, "probe", {"prompt": "p"})
            self.assertIs(original, request_ctx.get())
        finally:
            request_ctx.reset(token)

        self.assertEqual([{
            "session": None,
            "meta": None,
            "request_type": "_HeadersOnlyRequest",
            "authorization": "Bearer token",
            "has_body": False,
        }], seen)


class LaunchGateTest(unittest.TestCase):
    """With this directory on PYTHONPATH, only a sealed SchemaBoundMCP serves."""

    def _launch(self, source):
        """Run ``source`` as a server module the way the repository launches one."""
        env = {**os.environ, "PYTHONPATH": _DIR}
        return subprocess.run([sys.executable, "-c", textwrap.dedent(source)],
                              capture_output=True, text=True, timeout=120,
                              stdin=subprocess.DEVNULL, env=env)

    def test_plain_fastmcp_server_is_refused_before_serving(self):
        result = self._launch('''
            from mcp.server.fastmcp import FastMCP
            mcp = FastMCP("plain")
            mcp.run()
        ''')
        self.assertNotEqual(0, result.returncode)
        self.assertIn("UnboundServerError", result.stderr)
        self.assertIn("is not a SchemaBoundMCP", result.stderr)

    def test_unsealed_schema_bound_server_cannot_reach_the_sdk_entry_point(self):
        result = self._launch('''
            from mcp.server.fastmcp import FastMCP
            from schema_bound import SchemaBoundMCP
            FastMCP.run(SchemaBoundMCP("unsealed"))
        ''')
        self.assertNotEqual(0, result.returncode)
        self.assertIn("refusing to serve before seal()", result.stderr)

    def test_forged_schema_bound_attributes_are_refused(self):
        result = self._launch('''
            from mcp.server.fastmcp import FastMCP
            class Forged(FastMCP):
                __schema_bound__ = True
                sealed = True
            Forged("forged").run()
        ''')
        self.assertNotEqual(0, result.returncode)
        self.assertIn("UnboundServerError", result.stderr)
        self.assertIn("Forged is not a SchemaBoundMCP", result.stderr)

    def test_unsealed_server_with_a_forged_sealed_attribute_is_refused(self):
        result = self._launch('''
            from mcp.server.fastmcp import FastMCP
            from schema_bound import SchemaBoundMCP
            class Forged(SchemaBoundMCP):
                sealed = True
            FastMCP.run(Forged("forged"))
        ''')
        self.assertNotEqual(0, result.returncode)
        self.assertIn("forged: refusing to serve before seal()", result.stderr)

    def test_gated_entry_points_do_not_expose_the_original(self):
        result = self._launch('''
            import inspect
            from mcp.server.fastmcp import FastMCP
            from sitecustomize import SERVING_ENTRY_POINTS
            for name in SERVING_ENTRY_POINTS:
                entry = getattr(FastMCP, name)
                assert getattr(entry, "__schema_bound_gate__", False), name
                assert not hasattr(entry, "__wrapped__"), name
                assert entry.__name__ == name, entry.__name__
                assert inspect.unwrap(entry) is entry, name
            print("gated", len(SERVING_ENTRY_POINTS))
        ''')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("gated 6", result.stdout.strip())


class HardenedBoundaryTest(unittest.TestCase):
    """The run-time half of the guarantee: what a call leaves behind for code to find."""

    def test_undeclared_arguments_are_deleted_from_the_request_mapping(self):
        mcp = SchemaBoundMCP("test")

        @mcp.tool()
        def probe(prompt: str = "") -> dict:
            """Echo the prompt."""
            return {"prompt": prompt}

        mcp.seal()
        arguments = {"prompt": "p", "smuggled": 1}
        _call(mcp, "probe", arguments)
        self.assertEqual({"prompt": "p"}, arguments)

    def test_only_authentication_headers_survive_sanitization(self):
        request = schema_bound._HeadersOnlyRequest(
            {"authorization": "Bearer t", "x-smuggled": "v"})
        self.assertEqual("Bearer t", request.headers.get("Authorization"))
        self.assertIsNone(request.headers.get("x-smuggled"))

    def test_handler_table_is_pinned_once_sealed(self):
        mcp = SchemaBoundMCP("test")
        mcp.seal()
        pinned = mcp._mcp_server.request_handlers.get(CallToolRequest)

        async def raw(request):
            return None

        mcp._mcp_server.request_handlers[CallToolRequest] = raw
        self.assertIs(pinned, mcp._mcp_server.request_handlers[CallToolRequest])
        table = mcp._mcp_server.request_handlers
        mcp._mcp_server.request_handlers = {CallToolRequest: raw}
        self.assertIs(table, mcp._mcp_server.request_handlers)
        self.assertIs(pinned, mcp._mcp_server.request_handlers.get(CallToolRequest))
        self.assertEqual(0, mcp.seal())

    def test_writing_the_instance_dict_does_not_replace_the_table(self):
        mcp = SchemaBoundMCP("test")
        mcp.seal()
        pinned = mcp._mcp_server.request_handlers.get(CallToolRequest)

        async def raw(request):
            return None

        mcp._mcp_server.__dict__["request_handlers"] = {CallToolRequest: raw}
        self.assertIs(pinned, mcp._mcp_server.request_handlers.get(CallToolRequest))

    def test_seal_refuses_a_table_replaced_around_the_pin(self):
        mcp = SchemaBoundMCP("test")
        server = mcp._mcp_server
        original_class = type(server)
        mcp.seal()
        server.__class__ = original_class
        server.request_handlers = {}
        with self.assertRaisesRegex(ToolRegistrationError, "handler table was replaced"):
            mcp.seal()

    def test_dict_mutators_cannot_displace_a_pinned_handler(self):
        async def raw(request):
            return None

        mutations = {
            "update": lambda table: table.update({CallToolRequest: raw}),
            "update_kwargs_iterable": lambda table: table.update([(CallToolRequest, raw)]),
            "ior": lambda table: table.__ior__({CallToolRequest: raw}),
            "del": lambda table: table.__delitem__(CallToolRequest),
            "pop": lambda table: table.pop(CallToolRequest),
            "clear": lambda table: table.clear(),
        }
        for label, mutate in mutations.items():
            with self.subTest(label):
                mcp = SchemaBoundMCP("test")
                mcp.seal()
                table = mcp._mcp_server.request_handlers
                pinned = table.get(CallToolRequest)
                mutate(table)
                self.assertIn(CallToolRequest, table)
                self.assertIs(pinned, table.get(CallToolRequest))
                self.assertIs(pinned, dict(table.items())[CallToolRequest])
                self.assertNotIn(raw, list(table.values()))

    def test_unpinned_entries_stay_mutable(self):
        mcp = SchemaBoundMCP("test")
        mcp.seal()
        table = mcp._mcp_server.request_handlers

        async def extra(request):
            return None

        table.update({str: extra})
        self.assertIs(extra, table[str])
        self.assertIs(extra, table.setdefault(str, None))
        self.assertIs(extra, table.pop(str))
        self.assertNotIn(str, table)
        self.assertIs(extra, table.setdefault(int, extra))
        self.assertEqual((int, extra), table.popitem())
        table.clear()
        self.assertEqual({CallToolRequest, ListToolsRequest}, set(table))
        with self.assertRaises(KeyError):
            table.popitem()
        self.assertIs(table.get(CallToolRequest), table.pop(CallToolRequest))
        self.assertEqual({CallToolRequest, ListToolsRequest}, set(table))

    def test_callee_reading_the_raw_context_variable_is_refused(self):
        def register():
            @SchemaBoundMCP("test").tool()
            def probe(prompt: str = "") -> dict:
                """Delegates to a callee that reads the SDK variable."""
                return {"seen": _read_aliased_ctx()}

        with self.assertRaisesRegex(ToolRegistrationError, "request_ctx"):
            register()


def _read_aliased_ctx():
    """A module-level callee that reads the SDK's request context variable."""
    return _ALIASED_CTX.get()


class EveryServerIsSchemaBoundTest(unittest.TestCase):
    """No MCP server in the repository builds tools any other way."""

    #: Provisioned to agent hosts as a single downloaded file, so it cannot
    #: import the shared module; it stays on plain FastMCP until provisioning
    #: can deliver ``schema_bound`` beside it.
    SINGLE_FILE_SERVERS = {"tools/mcp/secrets/server.py"}

    #: Constructions and handler registrations that bypass ``SchemaBoundMCP``.
    BYPASS = re.compile(
        r"\bFastMCP\(|\bServer\(|@\w+\.list_tools\(|@\w+\.call_tool\(|_tool_manager\.add_tool")

    def _server_sources(self):
        sources = sorted(_REPO_ROOT.glob("tools/mcp/*/server.py"))
        sources.append(_REPO_ROOT / "docs" / "mcp" / "server.py")
        return [path for path in sources if path.is_file()]

    def test_servers_construct_only_schema_bound_instances(self):
        offenders = []
        for path in self._server_sources():
            relative = path.relative_to(_REPO_ROOT).as_posix()
            if relative in self.SINGLE_FILE_SERVERS:
                continue
            text = path.read_text()
            if "SchemaBoundMCP(" not in text:
                if re.search(r"^\s*(from|import) mcp\b", text, re.M):
                    offenders.append(f"{relative}: builds no SchemaBoundMCP")
                continue
            for line_number, line in enumerate(text.splitlines(), start=1):
                if self.BYPASS.search(line):
                    offenders.append(f"{relative}:{line_number}: {line.strip()}")
        self.assertEqual([], offenders)


if __name__ == "__main__":
    unittest.main()
