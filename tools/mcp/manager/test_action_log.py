"""Tests for the server-side action log (``action_log`` / ``action_log_tools``).

The log is installed on the server as its call recorder, so these tests reach
tools the way a client's call does — through ``SchemaBoundMCP.run_tool``, which
runs every call, served or not — rather than by calling the module-level
function, which the server leaves unwrapped.
"""

import asyncio
import hashlib
import inspect
import json
import os
import shutil
import sys
import tempfile
import unittest
from unittest.mock import patch

_MANAGER_DIR = os.path.dirname(os.path.abspath(__file__))
if _MANAGER_DIR not in sys.path:
    sys.path.insert(0, _MANAGER_DIR)

from mcp.server.fastmcp.exceptions import ToolError  # noqa: E402

from manager_test_support import server, _grant_all_scopes  # noqa: E402
from schema_bound import SchemaBoundMCP  # noqa: E402
import action_log  # noqa: E402
import action_log_tools  # noqa: E402
import startup  # noqa: E402


class ActionLogTestBase(unittest.TestCase):
    """Points the log at a fresh temporary file for each test."""

    def setUp(self):
        self.directory = tempfile.mkdtemp()
        self.path = os.path.join(self.directory, "log.jsonl")
        self.env = patch.dict(os.environ, {"AR_MANAGER_ACTION_LOG": self.path})
        self.env.start()
        _grant_all_scopes()
        server._set_token_context("", "")
        action_log._unwritten.update(count=0, first=None, last=None, error=None)

    def tearDown(self):
        self.env.stop()
        shutil.rmtree(self.directory, ignore_errors=True)

    def records(self):
        """Return every record written to the log file."""
        if not os.path.exists(self.path):
            return []
        with open(self.path, encoding="utf-8") as handle:
            return [json.loads(line) for line in handle]

    @staticmethod
    def registered(name):
        """Return a callable that runs tool ``name`` the way the server runs a call.

        The call goes through ``SchemaBoundMCP.run_tool`` with the call recorder;
        a handler's own exception is re-raised in place of FastMCP's wrapping.
        """
        def call(**arguments):
            try:
                return asyncio.run(server.mcp.run_tool(name, arguments))
            except ToolError as exc:
                raise (exc.__cause__ or exc) from None
        return call


class TestRegistryWrapping(ActionLogTestBase):
    """Every tool call on the server goes through the action log's recorder."""

    def test_every_registered_tool_is_logged(self):
        self.assertEqual(action_log.unlogged_tools(server.mcp), [])

    def test_wrapper_keeps_the_published_schema(self):
        tool = server.mcp._tool_manager._tools["workstream_submit_task"]
        self.assertIn("prompt", tool.parameters["properties"])
        self.assertIn("Submit a coding task", tool.description)

    def test_startup_refuses_an_unwrapped_tool(self):
        def dummy_tool() -> dict:
            """A tool on a server the action log was never installed on."""
            return {"ok": True}
        unlogged = SchemaBoundMCP("unlogged")
        unlogged.add_tool(dummy_tool, "dummy_unlogged_tool")
        self.assertEqual(action_log.unlogged_tools(unlogged), ["dummy_unlogged_tool"])
        with patch.object(startup, "mcp", unlogged):
            with self.assertRaises(SystemExit):
                startup._verify_tool_surface()
        self.assertFalse(unlogged.sealed)


class TestRecords(ActionLogTestBase):
    """What a call leaves in the log."""

    def test_successful_call_records_arguments_outcome_and_created_job(self):
        prompt = "x" * (action_log.ARGUMENT_HEAD_BYTES + 10)
        with patch.object(server, "_controller_post",
                          return_value={"ok": True, "jobId": "job-1", "workstreamId": "ws-1"}), \
                patch("workstream_submit_tools._detect_submit_collision", return_value=None), \
                patch.object(server, "_find_workstream", return_value=None):
            result = self.registered("workstream_submit_task")(
                prompt=prompt, workstream_id="ws-1")
        self.assertTrue(result["ok"])
        (record,) = self.records()
        self.assertEqual(record["tool"], "workstream_submit_task")
        self.assertEqual(record["outcome"], "ok")
        self.assertEqual(record["caller"]["label"], "test")
        self.assertEqual(record["ids_created"], {"job": "job-1"})
        self.assertEqual(record["job_ids_affected"], ["job-1"])
        self.assertEqual(record["ids_read"], {"workstream_id": "ws-1"})
        summary = record["arguments"]["prompt"]
        self.assertEqual(summary["length"], len(prompt))
        self.assertEqual(summary["head"], prompt[:len(prompt) // 2])
        self.assertEqual(len(summary["sha256"]), 64)

    def test_short_prompt_is_stored_as_a_digest_and_never_in_full(self):
        prompt = "Fix tracker task in auth.py"
        with patch.object(server, "_controller_post",
                          return_value={"ok": True, "jobId": "job-2", "workstreamId": "ws-1"}), \
                patch("workstream_submit_tools._detect_submit_collision", return_value=None), \
                patch.object(server, "_find_workstream", return_value=None):
            self.registered("workstream_submit_task")(prompt=prompt, workstream_id="ws-1")
        (record,) = self.records()
        summary = record["arguments"]["prompt"]
        self.assertEqual(summary["length"], len(prompt))
        self.assertEqual(summary["sha256"], hashlib.sha256(prompt.encode("utf-8")).hexdigest())
        self.assertEqual(summary["head"], prompt[:len(prompt) // 2])
        self.assertNotIn(prompt, json.dumps(record))
        self.assertEqual(record["arguments"]["workstream_id"], "ws-1")

    def test_prompt_digest_boundaries(self):
        for prompt in ("", "a", "ab", "x" * action_log.ARGUMENT_HEAD_BYTES,
                       "y" * (action_log.ARGUMENT_HEAD_BYTES * 2 + 1)):
            summary = action_log.recorded_arguments(
                "workstream_submit_task", {"prompt": prompt})["prompt"]
            self.assertEqual(summary["length"], len(prompt))
            self.assertEqual(len(summary["head"]),
                             min(action_log.ARGUMENT_HEAD_BYTES, len(prompt) // 2))
            if prompt:
                self.assertLess(len(summary["head"]), len(prompt))
        short = action_log.recorded_arguments("workstream_context", {"prompt": "kept"})
        self.assertEqual(short, {"prompt": "kept"})
        self.assertEqual(action_log.recorded_arguments(
            "workstream_submit_task", {"prompt": None}), {"prompt": None})

    def test_collision_refusal_is_recorded_with_its_code_and_text(self):
        collision = {"jobs": [{"jobId": "job-0", "state": "RUNNING",
                               "description": "busy", "ageText": "1m ago"}],
                     "labels": [], "pr": None}
        with patch("workstream_submit_tools._detect_submit_collision", return_value=collision), \
                patch.object(server, "_find_workstream", return_value=None), \
                patch.object(server, "_controller_post") as post:
            result = self.registered("workstream_submit_task")(
                prompt="do it", workstream_id="ws-1")
        post.assert_not_called()
        self.assertFalse(result["ok"])
        (record,) = self.records()
        self.assertEqual(record["outcome"], "refused")
        self.assertEqual(record["code"], "collision")
        self.assertIn("job-0", record["message"])

    def test_permission_error_is_a_refusal_and_still_raises(self):
        server._set_scopes([], label="nobody")
        with self.assertRaises(PermissionError):
            self.registered("tracker_get_task")(task_id="t-1")
        (record,) = self.records()
        self.assertEqual(record["outcome"], "refused")
        self.assertEqual(record["code"], "permission")
        self.assertEqual(record["caller"]["label"], "nobody")

    def test_read_ids_covers_integer_list_and_blocked_by_arguments(self):
        ids = action_log.read_ids({
            "run_id": 42, "comment_id": 0, "workstream_ids": ["ws-a", "", "ws-b"],
            "blocked_by": "t-1,t-2", "task_id": "  ", "pr_number": 7,
            "include_resolved": True, "dry_run_id": False, "job_ids": []})
        self.assertEqual(ids, {"run_id": 42, "workstream_ids": ["ws-a", "ws-b"],
                               "blocked_by": "t-1,t-2"})

    def test_read_ids_of_no_arguments_is_empty(self):
        self.assertEqual(action_log.read_ids({}), {})

    def test_job_ids_from_lists_and_strings_but_not_github_job_numbers(self):
        self.assertEqual(action_log._job_ids({"job_ids": ["j-1", " j-2 ", 3, ""]}, {}),
                         ["j-1", "j-2"])
        self.assertEqual(action_log._job_ids({"job_id": "j-1, j-2,"}, {"job": "j-3"}),
                         ["j-1", "j-2", "j-3"])
        self.assertEqual(action_log._job_ids({"job_id": 123456}, {}), [])

    def test_failure_without_refusal_code_is_an_error(self):
        self.assertEqual(action_log.classify_result({"ok": False, "error": "x"}),
                         ("error", None))
        self.assertEqual(action_log.classify_result({"ok": False, "refusal": "unknown-id"}),
                         ("refused", "unknown-id"))
        self.assertEqual(action_log.classify_result({"ok": True}), ("ok", None))

    def test_declared_secret_argument_is_redacted(self):
        recorded = action_log.recorded_arguments(
            "workspace_secret_render_file", {"template": "{{key}}", "secret_name": "deploy"})
        self.assertEqual(recorded, {"template": "<redacted>", "secret_name": "deploy"})

    def test_async_tool_is_logged(self):
        async def ping(value: str = "") -> dict:
            """Async probe."""
            return {"ok": True}
        probe = SchemaBoundMCP("probe")
        action_log.install(probe)
        probe.add_tool(ping, "ping")
        self.assertTrue(inspect.iscoroutinefunction(probe.handler("ping")))
        self.assertEqual(asyncio.run(probe.run_tool("ping", {"value": "v"})), {"ok": True})
        (record,) = self.records()
        self.assertEqual((record["tool"], record["arguments"]), ("ping", {"value": "v"}))

    def test_server_start_marks_a_restart(self):
        action_log.record_server_start()
        action_log.record_server_start()
        self.assertEqual([r["event"] for r in self.records()], ["server-start", "server-start"])


class TestQuery(ActionLogTestBase):
    """``action_log_query`` reads the log back."""

    def _write(self, **fields):
        record = {"event": "tool-call", "ts_start": "2026-12-20T10:00:00+00:00",
                  "caller": {"label": "orchestrator", "session_id": "s-1"},
                  "tool": "workstream_submit_task", "outcome": "ok",
                  "job_ids_affected": []}
        record.update(fields)
        action_log.append(record)

    def test_filters_by_tool_outcome_job_and_time(self):
        self._write(outcome="refused", code="collision")
        self._write(job_ids_affected=["job-9"], ts_start="2026-12-21T10:00:00+00:00")
        self._write(tool="tracker_get_task", caller={"label": "tmp:ws/job"})
        action_log.record_server_start()
        result = action_log_tools.action_log_query(outcome="refused")
        self.assertEqual([r["code"] for r in result["records"]], ["collision"])
        self.assertEqual(action_log_tools.action_log_query(job_id="job-9")["count"], 1)
        self.assertEqual(action_log_tools.action_log_query(
            since="2026-12-21T00:00:00Z")["count"], 1)
        self.assertEqual(action_log_tools.action_log_query(caller="tmp:")["count"], 1)
        self.assertEqual(action_log_tools.action_log_query(caller="s-1")["count"], 2)
        self.assertEqual(action_log_tools.action_log_query()["count"], 3)

    def test_rejects_a_bad_outcome(self):
        self.assertFalse(action_log_tools.action_log_query(outcome="maybe")["ok"])

    def test_refuses_an_agent_job_token(self):
        server._set_token_context("ws-1", "job-1")
        with patch("auth._decode_current_request_token", return_value=("ws-1", "job-1")):
            with self.assertRaises(PermissionError):
                action_log_tools.action_log_query()

    def test_refuses_a_workspace_scoped_token(self):
        import auth
        self._write()
        auth._set_workspace_scopes(["T-team-a"])
        self.addCleanup(auth._set_workspace_scopes, None)
        with self.assertRaises(PermissionError) as raised:
            action_log_tools.action_log_query()
        self.assertIn("unscoped", str(raised.exception))
        auth._set_workspace_scopes(None)
        self.assertEqual(1, action_log_tools.action_log_query()["count"])


class TestFilePermissions(ActionLogTestBase):
    """The log is readable by its owner only, whatever the umask."""

    def test_new_log_is_created_owner_only(self):
        previous = os.umask(0o022)
        try:
            action_log.append({"event": "tool-call"})
        finally:
            os.umask(previous)
        self.assertEqual(0o600, os.stat(self.path).st_mode & 0o777)

    def test_existing_wider_log_is_narrowed_and_kept(self):
        with open(self.path, "w", encoding="utf-8") as handle:
            handle.write(json.dumps({"event": "earlier"}) + "\n")
        os.chmod(self.path, 0o644)
        action_log.append({"event": "tool-call"})
        self.assertEqual(0o600, os.stat(self.path).st_mode & 0o777)
        self.assertEqual(["earlier", "tool-call"], [r["event"] for r in self.records()])

    def test_missing_directory_is_created_owner_only(self):
        self.path = os.path.join(self.directory, "nested", "log.jsonl")
        with patch.dict(os.environ, {"AR_MANAGER_ACTION_LOG": self.path}):
            action_log.append({"event": "tool-call"})
        self.assertEqual(0o700, os.stat(os.path.dirname(self.path)).st_mode & 0o777)
        self.assertEqual(0o600, os.stat(self.path).st_mode & 0o777)


class TestWriteFailure(ActionLogTestBase):
    """A record that cannot be written is counted and later marked, never lost
    silently."""

    def _unwritable(self):
        """Point the log below a regular file, where it cannot be created."""
        blocker = os.path.join(self.directory, "not-a-directory")
        with open(blocker, "w", encoding="utf-8") as handle:
            handle.write("x")
        return patch.dict(os.environ, {
            "AR_MANAGER_ACTION_LOG": os.path.join(blocker, "log.jsonl")})

    def test_dropped_records_are_reported_then_marked_by_a_gap(self):
        self.assertIsNone(action_log.unwritten())
        with self._unwritable():
            action_log.append({"event": "tool-call", "tool": "a"})
            action_log.append({"event": "tool-call", "tool": "b"})
            pending = action_log.unwritten()
            self.assertEqual(2, pending["count"])
            self.assertTrue(pending["error"])
            self.assertEqual(2, action_log_tools.action_log_query()["unwritten"]["count"])
        action_log.append({"event": "tool-call", "tool": "c",
                           "ts_start": "2026-12-20T10:00:00+00:00"})
        self.assertIsNone(action_log.unwritten())
        written = self.records()
        self.assertEqual(["write-gap", "tool-call"], [r["event"] for r in written])
        self.assertEqual(2, written[0]["count"])
        self.assertLessEqual(written[0]["first"], written[0]["last"])
        result = action_log_tools.action_log_query()
        self.assertNotIn("unwritten", result)
        self.assertEqual([2], [g["count"] for g in result["write_gaps"]])

    def test_gap_is_reported_only_for_windows_it_overlaps(self):
        action_log.append({"event": "write-gap", "count": 3,
                           "first": "2026-12-20T09:00:00+00:00",
                           "ts_start": "2026-12-20T11:00:00+00:00"})
        self.assertEqual(1, len(action_log.write_gaps(since="2026-12-20T10:00:00Z")))
        self.assertEqual(1, len(action_log.write_gaps(until="2026-12-20T10:00:00Z")))
        self.assertEqual([], action_log.write_gaps(since="2026-12-20T12:00:00Z"))
        self.assertEqual([], action_log.write_gaps(until="2026-12-20T08:00:00Z"))
        self.assertNotIn("write_gaps", action_log_tools.action_log_query(
            since="2026-12-21T00:00:00Z"))

    def test_normal_writes_add_no_gap(self):
        action_log.append({"event": "tool-call", "tool": "a"})
        self.assertEqual(["tool-call"], [r["event"] for r in self.records()])
        self.assertNotIn("write_gaps", action_log_tools.action_log_query())


if __name__ == "__main__":
    unittest.main()
