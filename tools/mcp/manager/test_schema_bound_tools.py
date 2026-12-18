"""ar-manager's tools are schema-bound: the published schema is the only path.

The mechanism lives in ``tools/mcp/common/schema_bound.py`` and is covered by
``tools/mcp/common/test_schema_bound.py``. These tests pin what it means for
this server: every tool seals, ``queue_behind_inflight`` is a declared,
described schema property, an undeclared argument never reaches the
controller, and startup refuses a tool the harness allowlist has not
classified.
"""

import asyncio
import json
import os
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

_MANAGER_DIR = os.path.dirname(os.path.abspath(__file__))
if _MANAGER_DIR not in sys.path:
    sys.path.insert(0, _MANAGER_DIR)

from manager_test_support import server, _grant_all_scopes  # noqa: E402
import workstream_submit_tools  # noqa: E402
from schema_bound import IGNORED_ARGUMENTS_KEY  # noqa: E402


def _dispatch(name, arguments):
    """Call a tool through ar-manager's enforced MCP entry point."""
    result = asyncio.run(server.mcp.call_tool(name, arguments))
    content = result[0] if isinstance(result, tuple) else result
    return json.loads(content[0].text)


def _schema(name):
    """Return the input schema ar-manager publishes for tool ``name``."""
    tools = asyncio.run(server.mcp.list_tools())
    return {tool.name: tool.inputSchema for tool in tools}[name]


class TestManagerSurfaceSeals(unittest.TestCase):

    def test_every_registered_tool_is_schema_bound(self):
        count = server.mcp.seal()
        self.assertEqual(len(server.mcp._tool_manager._tools), count)
        self.assertEqual(sorted(server.mcp._tool_manager._tools),
                         server.mcp.bound_tool_names())

    def test_queue_behind_inflight_is_a_declared_boolean(self):
        prop = _schema("workstream_submit_task")["properties"]["queue_behind_inflight"]
        self.assertEqual("boolean", prop["type"])
        self.assertIs(False, prop["default"])
        self.assertIn("in-flight", prop["description"])

    def test_removed_legacy_parameters_are_not_in_any_schema(self):
        for tool in ("workstream_submit_task", "workstream_register",
                     "workstream_update_config", "workspace_update_config"):
            properties = _schema(tool)["properties"]
            for name in ("model", "effort", "default_runner", "runners"):
                self.assertNotIn(name, properties, f"{tool}.{name}")


class TestUndeclaredArgumentsNeverReachTheController(unittest.TestCase):

    def setUp(self):
        _grant_all_scopes()
        self.detector = mock.patch.object(
            workstream_submit_tools, "_detect_submit_collision", return_value=None)
        self.detect = self.detector.start()
        self.addCleanup(self.detector.stop)

    @mock.patch.object(server, "_controller_post")
    def test_undeclared_argument_is_stripped_and_reported(self, post):
        post.return_value = {"ok": True, "jobId": "job-1", "workstreamId": "ws-test"}
        result = _dispatch("workstream_submit_task", {
            "prompt": "Fix the bug", "workstream_id": "ws-test",
            "skip_collision_guard": True, "priority": "high"})
        post.assert_called_once()
        payload = post.call_args[0][1]
        self.assertNotIn("skip_collision_guard", json.dumps(payload))
        self.assertNotIn("priority", payload)
        self.assertEqual(["priority", "skip_collision_guard"], result[IGNORED_ARGUMENTS_KEY])
        self.detect.assert_called_once()

    @mock.patch.object(server, "_controller_post")
    def test_declared_queue_behind_inflight_skips_the_guard(self, post):
        post.return_value = {"ok": True, "jobId": "job-2", "workstreamId": "ws-test"}
        result = _dispatch("workstream_submit_task", {
            "prompt": "Fix the bug", "workstream_id": "ws-test",
            "queue_behind_inflight": True})
        self.detect.assert_not_called()
        self.assertNotIn(IGNORED_ARGUMENTS_KEY, result)
        self.assertNotIn("queue_behind_inflight", json.dumps(post.call_args[0][1]))


    @mock.patch.object(server, "_controller_post")
    def test_retired_argument_is_refused_before_the_handler(self, post):
        result = _dispatch("workstream_submit_task", {
            "prompt": "Fix the bug", "workstream_id": "ws-test", "model": "opus",
            "smuggled": 1})
        post.assert_not_called()
        self.detect.assert_not_called()
        self.assertFalse(result["ok"])
        self.assertEqual(["model"], result["removed_parameters"])
        self.assertEqual(["smuggled"], result[IGNORED_ARGUMENTS_KEY])

    @mock.patch.object(server, "_controller_post")
    def test_empty_retired_argument_is_only_reported(self, post):
        post.return_value = {"ok": True, "jobId": "job-3", "workstreamId": "ws-test"}
        result = _dispatch("workstream_submit_task", {
            "prompt": "Fix the bug", "workstream_id": "ws-test", "model": ""})
        post.assert_called_once()
        self.assertNotIn("model", post.call_args[0][1])
        self.assertEqual(["model"], result[IGNORED_ARGUMENTS_KEY])


class TestStartupRefusesUnclassifiedTools(unittest.TestCase):

    _TOKENS = json.dumps({"tokens": [{"value": "t", "scopes": ["read"], "label": "x"}]})

    def test_tool_in_neither_classification_refuses_to_serve(self):
        with tempfile.TemporaryDirectory() as tmp:
            with open(os.path.join(tmp, "sitecustomize.py"), "w") as handle:
                handle.write(
                    "import sys, types\n"
                    "fake = types.ModuleType('uvicorn')\n"
                    "def run(app, **kw):\n"
                    "    raise AssertionError('served an unclassified tool')\n"
                    "fake.run = run\n"
                    "sys.modules['uvicorn'] = fake\n"
                    "import tool_capabilities\n"
                    "tool_capabilities.EXCLUDED_TOOLS = tuple(\n"
                    "    t for t in tool_capabilities.EXCLUDED_TOOLS\n"
                    "    if t != 'workstream_delete')\n"
                )
            env = dict(os.environ)
            env.pop("AR_MANAGER_TOKEN_FILE", None)
            env["MCP_TRANSPORT"] = "http"
            env["AR_MANAGER_TOKENS"] = self._TOKENS
            env["PYTHONPATH"] = os.pathsep.join(
                [tmp, _MANAGER_DIR, env.get("PYTHONPATH", "")]).rstrip(os.pathsep)
            proc = subprocess.run(
                [sys.executable, os.path.join(_MANAGER_DIR, "server.py")],
                cwd=_MANAGER_DIR, env=env, stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT, timeout=120)
        output = proc.stdout.decode()
        self.assertNotEqual(0, proc.returncode, output)
        self.assertIn("workstream_delete", output)
        self.assertIn("Refusing to serve an unclassified tool surface", output)


if __name__ == "__main__":
    unittest.main()
