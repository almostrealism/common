"""Tests for the dispatch MCP tools: the read-only dispatch view and the
withdrawal of a job that has not started.

Mocks the controller HTTP layer, so what is checked is what each tool sends,
who it lets through, and what a workspace-scoped caller sees.
"""

import os
import sys
import unittest
from unittest.mock import patch

_MANAGER_DIR = os.path.dirname(os.path.abspath(__file__))
if _MANAGER_DIR not in sys.path:
    sys.path.insert(0, _MANAGER_DIR)

from manager_test_support import (  # noqa: E402
    server, _grant_all_scopes, _set_workspaces,
    _clear_workspaces, _reset_workspace_cache,
)
import dispatch_tools  # noqa: E402
import tool_capabilities  # noqa: E402


WORKSTREAMS = [
    {"workstreamId": "w-own", "slackWorkspaceId": "TAAA"},
    {"workstreamId": "w-other", "slackWorkspaceId": "TBBB"},
    {"workstreamId": "w-orch", "slackWorkspaceId": "TAAA", "dispatchCapable": True},
]

VIEW = {
    "ok": True,
    "workers": [{"address": "worker-1", "freeSlots": 0, "claimsStarts": True}],
    "controllerQueue": ["job-own", "job-other"],
    "pending": [
        {"jobId": "job-own", "workstreamId": "w-own", "place": "CONTROLLER_QUEUE"},
        {"jobId": "job-other", "workstreamId": "w-other", "place": "PEER"},
    ],
}


def _clear_token_context():
    """Make the caller an unbound (operator) token."""
    server._set_token_context(workstream_id=None, job_id=None)
    server._request_workstream_id.set(None)
    server._request_job_id.set(None)
    for name in ("workstream_id", "job_id"):
        if hasattr(server._thread_local, name):
            delattr(server._thread_local, name)


def _reset_dispatch_cache():
    """Drop the cached dispatch-capable workstream ids."""
    server._dispatch_capable_cache["ids"] = None
    server._dispatch_capable_cache["fetched"] = 0.0


def _route(path, *args, **kwargs):
    """Answer the controller reads the tools make."""
    if path.startswith("/api/workstreams"):
        return WORKSTREAMS
    if path == "/api/dispatch":
        return {**VIEW, "pending": list(VIEW["pending"]), "controllerQueue": list(VIEW["controllerQueue"])}
    if path.startswith("/api/jobs/job-own"):
        return {"jobId": "job-own", "workstreamId": "w-own", "status": "SUBMITTED"}
    if path.startswith("/api/jobs/job-other"):
        return {"jobId": "job-other", "workstreamId": "w-other", "status": "SUBMITTED"}
    return {"ok": False, "error": "Job not found"}


class TestDispatchView(unittest.TestCase):
    """``dispatch_view`` passes the controller's view through, scoped."""

    def setUp(self):
        _grant_all_scopes()
        _clear_token_context()
        _clear_workspaces()
        _reset_workspace_cache()

    def tearDown(self):
        _clear_workspaces()
        _reset_workspace_cache()

    @patch.object(server, "_controller_get")
    def test_unscoped_caller_sees_everything(self, mock_get):
        mock_get.side_effect = _route
        result = dispatch_tools.dispatch_view()
        self.assertEqual(2, len(result["pending"]))
        self.assertEqual(["job-own", "job-other"], result["controllerQueue"])
        self.assertEqual(VIEW["workers"], result["workers"])

    @patch.object(server, "_controller_get")
    def test_scoped_caller_sees_only_its_workspace(self, mock_get):
        mock_get.side_effect = _route
        _set_workspaces("TAAA")
        result = dispatch_tools.dispatch_view()
        self.assertEqual(["job-own"], [job["jobId"] for job in result["pending"]])
        self.assertEqual(["job-own"], result["controllerQueue"])

    def test_view_is_granted_to_agents_and_withdrawal_is_not(self):
        self.assertIn("dispatch_view", tool_capabilities.GRANTED_TOOLS)
        self.assertIn("workstream_withdraw_job", tool_capabilities.EXCLUDED_TOOLS)
        self.assertNotIn("workstream_withdraw_job", tool_capabilities.allowed_tools(False))


class TestWorkstreamWithdrawJob(unittest.TestCase):
    """``workstream_withdraw_job`` is for the owner or an orchestrator only."""

    def setUp(self):
        _grant_all_scopes()
        _clear_token_context()
        _clear_workspaces()
        _reset_workspace_cache()
        _reset_dispatch_cache()

    def tearDown(self):
        _clear_token_context()
        _clear_workspaces()
        _reset_workspace_cache()
        _reset_dispatch_cache()

    @patch.object(server, "_controller_post")
    @patch.object(server, "_controller_get")
    def test_owner_withdraws_and_is_named(self, mock_get, mock_post):
        mock_get.side_effect = _route
        mock_post.return_value = {"ok": True, "jobId": "job-own", "status": "CANCELLED"}
        result = dispatch_tools.workstream_withdraw_job("job-own", "superseded")
        self.assertTrue(result["ok"])
        path, payload = mock_post.call_args[0]
        self.assertEqual("/api/jobs/job-own/withdraw", path)
        self.assertEqual("superseded", payload["reason"])
        self.assertEqual("test", payload["requestedBy"])

    @patch.object(server, "_controller_post")
    @patch.object(server, "_controller_get")
    def test_coding_agent_is_refused(self, mock_get, mock_post):
        mock_get.side_effect = _route
        server._set_token_context(workstream_id="w-own", job_id="job-agent")
        with self.assertRaises(PermissionError) as ctx:
            dispatch_tools.workstream_withdraw_job("job-own", "not mine to end")
        self.assertIn("workstream_withdraw_job", str(ctx.exception))
        mock_post.assert_not_called()

    @patch.object(server, "_controller_post")
    @patch.object(server, "_controller_get")
    def test_orchestrator_withdraws(self, mock_get, mock_post):
        mock_get.side_effect = _route
        mock_post.return_value = {"ok": True}
        server._set_token_context(workstream_id="w-orch", job_id="job-orch")
        dispatch_tools.workstream_withdraw_job("job-own", "replanned")
        payload = mock_post.call_args[0][1]
        self.assertIn("w-orch", payload["requestedBy"])

    @patch.object(server, "_controller_post")
    @patch.object(server, "_controller_get")
    def test_started_job_refusal_is_returned(self, mock_get, mock_post):
        mock_get.side_effect = _route
        mock_post.return_value = {"ok": False, "status": "STARTED",
                                  "error": "only a job that has not started can be withdrawn"}
        result = dispatch_tools.workstream_withdraw_job("job-own", "too late")
        self.assertFalse(result["ok"])
        self.assertEqual("STARTED", result["status"])

    @patch.object(server, "_controller_post")
    @patch.object(server, "_controller_get")
    def test_scoped_caller_cannot_withdraw_other_workspace_job(self, mock_get, mock_post):
        mock_get.side_effect = _route
        _set_workspaces("TAAA")
        result = dispatch_tools.workstream_withdraw_job("job-other", "not ours")
        self.assertFalse(result["ok"])
        mock_post.assert_not_called()


if __name__ == "__main__":
    unittest.main()
