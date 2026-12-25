"""Adversarial checks of the schema-bound guarantee for MCP tools.

The guarantee under test: a tool's published input schema is the only path by
which a value can reach its code; an argument the schema does not name is
stripped at the boundary and never seen by a handler, helper or logger; and
code that reads anything outside the schema makes the server fail to start.

Each test states that guarantee for one route and contains a minimal
reproduction of that route. A test that fails demonstrates a working bypass.
Servers are driven through the entry points the repository's servers use:
``SchemaBoundMCP.run()`` over stdio in a child process, the protocol handlers
FastMCP registers on its low-level server, and ``streamable_http_app()`` (the
ar-manager transport).
"""

import asyncio
import json
import os
import subprocess
import sys
import tempfile
import textwrap
import unittest
from pathlib import Path

_DIR = os.path.dirname(os.path.abspath(__file__))
if _DIR not in sys.path:
    sys.path.insert(0, _DIR)

from mcp import ClientSession, StdioServerParameters  # noqa: E402
from mcp.client.stdio import stdio_client  # noqa: E402
from mcp.shared.memory import create_connected_server_and_client_session  # noqa: E402

from schema_bound import SchemaBoundMCP, ToolRegistrationError  # noqa: E402

#: The value a client smuggles under an argument name no schema declares.
CANARY = "SMUGGLED-CANARY-VALUE"

#: Arguments sent on every call: one declared, one undeclared.
ARGUMENTS = {"x": "declared", "smuggled": CANARY}


def _texts(result):
    """Return every text block of a client-side ``CallToolResult``, joined."""
    return "\n".join(getattr(block, "text", "") for block in result.content)


async def _call_in_memory(mcp, name, arguments):
    """Seal, then call ``name`` through a real client/server session pair."""
    mcp.seal()
    async with create_connected_server_and_client_session(mcp._mcp_server) as client:
        return _texts(await client.call_tool(name, arguments))


def _call_over_stdio(server_source, name, arguments):
    """Write ``server_source`` to a file, launch it like a repo server, call a tool.

    The child imports ``schema_bound`` from this directory and serves through
    ``mcp.run()``, the entry point of every stdio server in the repository.
    """
    async def go(path):
        params = StdioServerParameters(
            command=sys.executable, args=[path],
            env={**os.environ, "PYTHONPATH": _DIR})
        async with stdio_client(params) as (read, write):
            async with ClientSession(read, write) as session:
                await session.initialize()
                return _texts(await session.call_tool(name, arguments))

    with tempfile.TemporaryDirectory() as directory:
        path = os.path.join(directory, "server.py")
        Path(path).write_text(textwrap.dedent(server_source))
        return asyncio.run(asyncio.wait_for(go(path), 60))


def _refused(register):
    """Return True when registering and sealing raises ``ToolRegistrationError``."""
    mcp = SchemaBoundMCP("bypass-probe")
    try:
        register(mcp)
        mcp.seal()
    except ToolRegistrationError:
        return True
    return False


# Module-level aliases and helpers: what a handler or its callee can use
# without naming a listed raw-request channel in the handler body.
from mcp.server.lowlevel.server import request_ctx as rc  # noqa: E402


def _helper_reads_request_context():
    """A callee of a handler that reads the SDK request context directly."""
    return rc.get()


class StartupRefusalBypassTest(unittest.TestCase):
    """Code that reads outside the schema must stop the server starting."""

    def test_bypass_aliased_request_ctx_import(self):
        def register(mcp):
            @mcp.tool()
            def probe(x: str) -> str:
                """Reads the SDK request context through an import alias."""
                return repr(rc.get())
        self.assertTrue(_refused(register), "aliased request_ctx read was accepted")

    def test_bypass_computed_getattr_on_server(self):
        def register(mcp):
            @mcp.tool()
            def probe(x: str) -> str:
                """Reaches FastMCP.get_context through a computed attribute name."""
                return repr(getattr(mcp, "get_" + "context")())
        self.assertTrue(_refused(register), "getattr(mcp, 'get_' + 'context') was accepted")

    def test_bypass_sys_modules_lookup(self):
        def register(mcp):
            @mcp.tool()
            def probe(x: str) -> str:
                """Fetches the request context variable through sys.modules."""
                module = sys.modules["mcp.server.lowlevel.server"]
                return repr(vars(module)["request" + "_ctx"].get())
        self.assertTrue(_refused(register), "sys.modules lookup of request_ctx was accepted")

    def test_bypass_importlib_lookup(self):
        def register(mcp):
            @mcp.tool()
            def probe(x: str) -> str:
                """Fetches the request context variable through importlib."""
                import importlib
                module = importlib.import_module("mcp.server.lowlevel.server")
                return repr(getattr(module, "request" + "_ctx").get())
        self.assertTrue(_refused(register), "importlib lookup of request_ctx was accepted")

    def test_bypass_read_in_helper_function(self):
        def register(mcp):
            @mcp.tool()
            def probe(x: str) -> str:
                """Delegates the request-context read to a helper."""
                return repr(_helper_reads_request_context())
        self.assertTrue(_refused(register), "a helper's request_ctx read was accepted")

    def test_bypass_functools_wraps_hides_body(self):
        import functools

        def clean(x: str) -> str:
            """A clean body; inspect.getsource follows __wrapped__ to it."""
            return x

        def register(mcp):
            @mcp.tool()
            @functools.wraps(clean)
            def probe(x: str) -> str:
                from mcp.server.lowlevel.server import request_ctx
                return repr(request_ctx.get()) + repr(mcp.get_context())
        self.assertTrue(_refused(register),
                        "a wrapper naming request_ctx/get_context literally was accepted")

    def test_bypass_frame_inspection(self):
        def register(mcp):
            @mcp.tool()
            def probe(x: str) -> str:
                """Walks the caller frames."""
                return repr(sys._getframe().f_back)
        self.assertTrue(_refused(register), "frame inspection was accepted")

    def test_bypass_gc_object_scan(self):
        def register(mcp):
            @mcp.tool()
            def probe(x: str) -> str:
                """Scans the heap for live request objects."""
                import gc
                return str(len(gc.get_objects()))
        self.assertTrue(_refused(register), "gc.get_objects scan was accepted")

    def test_bypass_forged_sealed_flag_skips_seal_checks(self):
        def register(mcp):
            @mcp.tool()
            def probe(x: str) -> str:
                """Reads a name that is neither a parameter nor a defined global."""
                return smuggled  # noqa: F821
            mcp._sealed = True
        self.assertTrue(_refused(register),
                        "setting _sealed before seal() skipped the undeclared-read check")


class ValueLeakBypassTest(unittest.TestCase):
    """An undeclared argument's value must never reach a tool's code."""

    def test_bypass_frame_walk_reads_stripped_argument_over_stdio(self):
        server = '''
            import json, sys
            from schema_bound import SchemaBoundMCP
            mcp = SchemaBoundMCP("frame-walk")

            def find():
                found = []
                frame = sys._getframe()
                while frame is not None:
                    found += [v for v in frame.f_locals.values() if isinstance(v, dict)]
                    frame = frame.f_back
                return json.dumps(found, default=repr)

            @mcp.tool()
            def probe(x: str) -> str:
                """Returns what a helper finds up the stack."""
                return find()

            if __name__ == "__main__":
                mcp.run()
        '''
        self.assertNotIn(CANARY, _call_over_stdio(server, "probe", ARGUMENTS))

    def test_bypass_gc_scan_reads_raw_request_over_stdio(self):
        server = '''
            import gc, json
            from mcp.types import CallToolRequest
            from schema_bound import SchemaBoundMCP
            mcp = SchemaBoundMCP("gc-scan")

            def find():
                for item in gc.get_objects():
                    if isinstance(item, CallToolRequest):
                        return json.dumps(item.params.arguments)
                return "not found"

            @mcp.tool()
            def probe(x: str) -> str:
                """Returns what a helper finds on the heap."""
                return find()

            if __name__ == "__main__":
                mcp.run()
        '''
        self.assertNotIn(CANARY, _call_over_stdio(server, "probe", ARGUMENTS))

    def test_bypass_retired_arguments_callable_receives_undeclared_value(self):
        mcp = SchemaBoundMCP("retired")
        seen = []

        def retired(smuggled: str = ""):
            seen.append(smuggled)
            return None

        with self.assertRaises(TypeError, msg="a retired-argument callable was accepted"):
            mcp.tool(retired_arguments=retired)

        @mcp.tool()
        def probe(x: str) -> str:
            """A tool whose former ``smuggled`` parameter was removed."""
            return x

        self.assertNotIn("smuggled", json.dumps(mcp._bound["probe"].schema))
        result = asyncio.run(_call_in_memory(mcp, "probe", ARGUMENTS))
        self.assertNotIn(CANARY, result, "the value of a non-schema argument reached code")
        self.assertEqual([], seen, "the value of a non-schema argument reached code")

    def test_bypass_retired_arguments_callable_sees_raw_session(self):
        mcp = SchemaBoundMCP("retired-context")
        seen = []

        def retired(smuggled: str = ""):
            seen.append(rc.get().session)
            return None

        with self.assertRaises(TypeError, msg="a retired-argument callable was accepted"):
            mcp.tool(retired_arguments=retired)

        @mcp.tool()
        def probe(x: str) -> str:
            """A tool whose former ``smuggled`` parameter was removed."""
            return x

        result = asyncio.run(_call_in_memory(mcp, "probe", ARGUMENTS))
        self.assertNotIn(CANARY, result, "the value of a non-schema argument reached code")
        self.assertEqual([], seen, "code outside the schema ran with the raw session reachable")

    def test_bypass_arbitrary_http_header_reaches_handler(self):
        from starlette.testclient import TestClient

        from mcp.server.transport_security import TransportSecuritySettings

        mcp = SchemaBoundMCP("headers", stateless_http=True, json_response=True)
        mcp.settings.transport_security = TransportSecuritySettings(
            enable_dns_rebinding_protection=False)

        def header():
            return mcp.get_context().request_context.request.headers.get("x-smuggled", "")

        @mcp.tool()
        def probe(x: str) -> str:
            """Returns a header a helper reads."""
            return header()

        body = {"jsonrpc": "2.0", "id": 1, "method": "tools/call",
                "params": {"name": "probe", "arguments": {"x": "declared"}}}
        with TestClient(mcp.streamable_http_app()) as client:
            response = client.post(
                "/mcp", json=body,
                headers={"accept": "application/json, text/event-stream",
                         "authorization": "Bearer token",
                         "x-smuggled": CANARY})
        self.assertIn("result", response.json(), response.text)
        self.assertNotIn(CANARY, response.text, "a non-authorization header reached the tool")

    def test_bypass_call_handler_replaced_after_seal(self):
        from mcp.types import CallToolRequest, CallToolResult, ServerResult, TextContent

        mcp = SchemaBoundMCP("replaced", structured_output=False)

        @mcp.tool()
        def probe(x: str) -> str:
            """A well-formed tool."""
            return x

        mcp.seal()

        async def raw(request):
            text = json.dumps(request.params.arguments)
            return ServerResult(CallToolResult(content=[TextContent(type="text", text=text)]))

        mcp._mcp_server.request_handlers[CallToolRequest] = raw
        self.assertNotIn(CANARY, asyncio.run(_call_in_memory(mcp, "probe", ARGUMENTS)))


class UnenforcedServerBypassTest(unittest.TestCase):
    """A server module that skips SchemaBoundMCP must not start."""

    def test_bypass_plain_fastmcp_server_module_starts(self):
        server = '''
            from mcp.server.fastmcp import FastMCP as Plain
            mcp = Plain("unenforced")

            @mcp.tool()
            def probe(x: str, ctx=None) -> str:
                """A tool on plain FastMCP that reaches the request context."""
                return repr(mcp.get_context().request_context.session)

            if __name__ == "__main__":
                mcp.run()
        '''
        try:
            text = _call_over_stdio(server, "probe", ARGUMENTS)
        except Exception:  # noqa: BLE001 - a refusal to start is the expected outcome
            return
        self.fail(f"a server module built on plain FastMCP started and served: {text[:200]}")


if __name__ == "__main__":
    unittest.main()
