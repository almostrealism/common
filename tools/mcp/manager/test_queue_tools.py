"""Tests for the branch-queue options of ``workstream_submit_task`` and the
queue tools in ``queue_tools``.

The queue itself is held by the controller (``io.flowtree.api.BranchQueue``)
and its ordering is tested there. These tests cover what the ar-manager side
owns: the option combinations it refuses, the refusal when the controller
holds no queue, the request fields a queued submission carries, and the
caller checks of the withdraw and release tools.
"""

import os
import sys
import unittest
from unittest.mock import patch

_MANAGER_DIR = os.path.dirname(os.path.abspath(__file__))
if _MANAGER_DIR not in sys.path:
    sys.path.insert(0, _MANAGER_DIR)

from manager_test_support import (  # noqa: E402
    server, _grant_all_scopes,
)
import queue_tools  # noqa: E402
import submit_preflight  # noqa: E402
import workstream_submit_tools  # noqa: E402


_WS = {
    "workstreamId": "ws-x",
    "repoUrl": "git@github.com:org/repo.git",
    "defaultBranch": "feature/x",
}

_QUEUE_VIEW = {"ok": True, "entries": []}


def _getter(queue_view, active=None):
    """Build a ``_controller_get`` side effect for the queue and job reads."""
    def _get(path, *args, **kwargs):
        if path == "/api/queue":
            return queue_view
        if path.endswith("/jobs/active"):
            return [] if active is None else active
        if path.endswith("/jobs/pending"):
            return []
        return {"ok": False, "error": f"unexpected path {path}"}
    return _get


def _labelled_pr():
    """An open-PR lookup answer whose PR carries the ``ci: auto-review`` label."""
    return {"ok": True, "found": True,
            "pr": {"number": 7, "html_url": "https://github.com/org/repo/pull/7",
                   "labels": [{"name": "ci: auto-review"}]}}


class TestQueueOptionRefusal(unittest.TestCase):

    def test_valid_combinations_pass(self):
        self.assertIsNone(submit_preflight.queue_option_refusal(False, False, False, False))
        self.assertIsNone(submit_preflight.queue_option_refusal(True, False, False, False))
        self.assertIsNone(submit_preflight.queue_option_refusal(True, True, False, False))
        self.assertIsNone(submit_preflight.queue_option_refusal(False, False, True, False))

    def test_queue_and_concurrent_are_refused_together(self):
        result = submit_preflight.queue_option_refusal(True, False, True, False)
        self.assertFalse(result["ok"])
        self.assertEqual("queue-options", result["refusal"])
        self.assertIn("concurrent_on_branch", result["error"])

    def test_run_if_ahead_fails_needs_queue(self):
        result = submit_preflight.queue_option_refusal(False, True, False, False)
        self.assertEqual("queue-options", result["refusal"])
        self.assertIn("queue_on_branch", result["error"])

    def test_shell_job_is_not_queued(self):
        result = submit_preflight.queue_option_refusal(True, False, False, True)
        self.assertEqual("queue-options", result["refusal"])


class TestQueuedSubmission(unittest.TestCase):

    def setUp(self):
        _grant_all_scopes()

    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_queued_submission_sends_queue_fields_without_client_guard(
            self, mock_post, mock_find, mock_get, mock_pr):
        """The controller decides; the client guard does not refuse in-flight work."""
        mock_find.return_value = dict(_WS)
        mock_get.side_effect = _getter(
            _QUEUE_VIEW, active=[{"jobId": "job-running", "state": "STARTED"}])
        mock_pr.return_value = _labelled_pr()
        mock_post.return_value = {"ok": True, "queued": True, "queueId": "q-1",
                                  "position": 1, "behindJobId": "job-running"}
        result = server.workstream_submit_task(
            prompt="Fix the bug", workstream_id="ws-x", queue_on_branch=True)
        self.assertTrue(result["ok"])
        self.assertTrue(result["queued"])
        self.assertTrue(any("workstream_withdraw_queued_job" in step
                            for step in result["next_steps"]))
        payload = mock_post.call_args[0][1]
        self.assertTrue(payload["queueOnBranch"])
        self.assertEqual("hold", payload["onAheadFailure"])
        self.assertNotIn("concurrentOnBranch", payload)
        mock_pr.assert_called_once()

    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_label_without_job_is_refused(self, mock_post, mock_find, mock_get, mock_pr):
        """The queue cannot wait on a PR label, so a label-only collision is refused."""
        mock_find.return_value = dict(_WS)
        mock_get.side_effect = _getter(_QUEUE_VIEW)
        mock_pr.return_value = _labelled_pr()
        result = server.workstream_submit_task(
            prompt="Fix the bug", workstream_id="ws-x", queue_on_branch=True)
        self.assertFalse(result["ok"])
        self.assertEqual("collision", result["refusal"])
        self.assertIn("ci: auto-review", result["error"])
        self.assertIn("#7", result["error"])
        mock_post.assert_not_called()

    def test_label_refusal_needs_label_and_no_job(self):
        self.assertIsNone(submit_preflight.queued_label_refusal(None))
        self.assertIsNone(submit_preflight.queued_label_refusal(
            {"jobs": [{"jobId": "job-running"}], "labels": ["ci: auto-fix"], "pr": {"number": 7}}))
        self.assertIsNone(submit_preflight.queued_label_refusal(
            {"jobs": [{"jobId": "job-running"}], "labels": [], "pr": None}))
        refusal = submit_preflight.queued_label_refusal(
            {"jobs": [], "labels": ["ci: auto-fix"], "pr": {"number": 7, "url": "u"}})
        self.assertEqual("collision", refusal["refusal"])
        self.assertIn("ci: auto-fix", refusal["error"])

    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_run_anyway_is_sent(self, mock_post, mock_find, mock_get, mock_pr):
        mock_find.return_value = dict(_WS)
        mock_get.side_effect = _getter(_QUEUE_VIEW)
        mock_post.return_value = {"ok": True, "jobId": "job-new"}
        server.workstream_submit_task(prompt="Fix the bug", workstream_id="ws-x",
                                      queue_on_branch=True, run_if_ahead_fails=True)
        self.assertEqual("run", mock_post.call_args[0][1]["onAheadFailure"])

    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_controller_without_queue_refuses(self, mock_post, mock_find, mock_get, mock_pr):
        """A controller that ignores queueOnBranch would start the job beside the work."""
        mock_find.return_value = dict(_WS)
        mock_get.side_effect = _getter({"ok": False, "error": "404"})
        result = server.workstream_submit_task(
            prompt="Fix the bug", workstream_id="ws-x", queue_on_branch=True)
        self.assertFalse(result["ok"])
        self.assertEqual("queue-unavailable", result["refusal"])
        mock_post.assert_not_called()

    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_collision_refusal_offers_queue_first(self, mock_post, mock_find, mock_get, mock_pr):
        mock_find.return_value = dict(_WS)
        mock_get.side_effect = _getter(
            _QUEUE_VIEW, active=[{"jobId": "job-running", "state": "STARTED"}])
        mock_pr.return_value = {"ok": True, "found": False, "branch": "feature/x"}
        result = server.workstream_submit_task(prompt="Fix the bug", workstream_id="ws-x")
        self.assertEqual("collision", result["refusal"])
        error = result["error"]
        self.assertIn("queue_on_branch", error)
        self.assertLess(error.index("queue_on_branch"), error.index("concurrent_on_branch"))
        mock_post.assert_not_called()

    def test_collision_refusal_lists_jobs_and_labels(self):
        """The refusal names every in-flight job, its age when known, and the PR labels."""
        refusal = submit_preflight.collision_refusal({
            "jobs": [
                {"jobId": "job-a", "state": "STARTED", "ageText": "5m ago",
                 "description": "first"},
                {"jobId": "job-b", "state": "PENDING", "description": "second"},
            ],
            "labels": ["ci: auto-fix", "ci: auto-review"],
            "pr": {"number": 12, "url": "https://example.invalid/pr/12"},
        })
        self.assertFalse(refusal["ok"])
        self.assertEqual("collision", refusal["refusal"])
        error = refusal["error"]
        self.assertIn("In-flight jobs:", error)
        self.assertIn("  - job-a (STARTED, 5m ago): first", error)
        self.assertIn("  - job-b (PENDING): second", error)
        self.assertIn("Pull request #12 (https://example.invalid/pr/12)", error)
        self.assertIn("ci: auto-fix, ci: auto-review", error)
        self.assertEqual(2, len(refusal["next_steps"]))
        self.assertIn("queue_on_branch=true", refusal["next_steps"][0])
        self.assertIn("concurrent_on_branch=true", refusal["next_steps"][1])

    def test_collision_refusal_omits_absent_sections(self):
        """No jobs, or labels without a PR, leave those sections out of the refusal."""
        for descriptor in ({}, {"jobs": None, "labels": ["ci: auto-fix"], "pr": None}):
            refusal = submit_preflight.collision_refusal(descriptor)
            self.assertEqual("collision", refusal["refusal"])
            self.assertNotIn("In-flight jobs:", refusal["error"])
            self.assertNotIn("Pull request #", refusal["error"])
            self.assertIn("concurrent_on_branch=true", refusal["error"])
        self.assertIn("queue_on_branch=true", submit_preflight.collision_refusal({})["error"])

    def test_label_only_collision_does_not_recommend_queueing(self):
        """A label with no in-flight job is told to wait, since queueing it is refused."""
        descriptor = {"jobs": [], "labels": ["ci: auto-review"],
                      "pr": {"number": 7, "url": "https://example.invalid/pr/7"}}
        self.assertIsNotNone(submit_preflight.queued_label_refusal(descriptor))
        refusal = submit_preflight.collision_refusal(descriptor)
        error = refusal["error"]
        self.assertNotIn("queue_on_branch=true", error)
        self.assertIn("Wait until the label clears", error)
        self.assertIn("agent_dispatched_labels", error)
        self.assertIn("Pull request #7 (https://example.invalid/pr/7)", error)
        self.assertEqual(2, len(refusal["next_steps"]))
        self.assertNotIn("queue_on_branch", refusal["next_steps"][0])
        self.assertIn("label clears", refusal["next_steps"][0])
        self.assertIn("concurrent_on_branch=true", refusal["next_steps"][1])

    def test_jobs_with_labels_still_recommend_queueing(self):
        """Labels beside an in-flight job keep the queue offer, which the queue accepts."""
        descriptor = {"jobs": [{"jobId": "job-a", "state": "STARTED"}],
                      "labels": ["ci: auto-fix"],
                      "pr": {"number": 7, "url": "https://example.invalid/pr/7"}}
        self.assertIsNone(submit_preflight.queued_label_refusal(descriptor))
        refusal = submit_preflight.collision_refusal(descriptor)
        self.assertIn("queue_on_branch=true", refusal["error"])
        self.assertNotIn("Wait until the label clears", refusal["error"])
        self.assertIn("queue_on_branch=true", refusal["next_steps"][0])


class TestQueueTools(unittest.TestCase):

    def setUp(self):
        _grant_all_scopes()

    @patch.object(server, "_get_token_workstream_id", return_value="")
    @patch.object(server, "_get_token_label", return_value="owner-token")
    @patch.object(server, "_require_dispatch_capable")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_controller_post")
    def test_withdraw_posts_requester_and_reason(
            self, mock_post, mock_get, mock_dispatch, mock_label, mock_ws):
        mock_get.return_value = {"queueId": "q-1", "workstreamId": "ws-x"}
        mock_post.return_value = {"ok": True}
        result = queue_tools.workstream_withdraw_queued_job("q-1", "superseded")
        self.assertTrue(result["ok"])
        mock_dispatch.assert_called_once_with("workstream_withdraw_queued_job")
        path, body = mock_post.call_args[0]
        self.assertEqual("/api/queue/q-1/withdraw", path)
        self.assertEqual({"reason": "superseded", "requestedBy": "owner-token"}, body)

    @patch.object(server, "_require_dispatch_capable",
                  side_effect=PermissionError("not dispatch-capable"))
    @patch.object(server, "_controller_post")
    def test_coding_agent_cannot_release(self, mock_post, mock_dispatch):
        with self.assertRaises(PermissionError):
            queue_tools.workstream_release_held_job("q-1", "go ahead")
        mock_post.assert_not_called()

    @patch.object(server, "_require_dispatch_capable")
    @patch.object(server, "_controller_get", return_value={"ok": False})
    @patch.object(server, "_controller_post")
    def test_unknown_entry_is_refused(self, mock_post, mock_get, mock_dispatch):
        result = queue_tools.workstream_release_held_job("q-missing", "go ahead")
        self.assertFalse(result["ok"])
        mock_post.assert_not_called()

    @patch.object(server, "_require_dispatch_capable")
    @patch.object(server, "_controller_post")
    def test_reason_is_required(self, mock_post, mock_dispatch):
        result = queue_tools.workstream_withdraw_queued_job("q-1", " ")
        self.assertFalse(result["ok"])
        mock_post.assert_not_called()


class TestQueuedJobsInStatus(unittest.TestCase):

    def setUp(self):
        _grant_all_scopes()

    @patch.object(server, "_controller_get")
    def test_status_lists_waiting_entries_and_warns_on_held(self, mock_get):
        queued = [
            {"queueId": "q-1", "state": "HELD", "queued": True, "position": 1,
             "reason": "Job job-a ahead of it on feature/x ended FAILED"},
            {"queueId": "q-2", "state": "QUEUED", "queued": True, "position": 2,
             "behindQueueId": "q-1"},
            {"queueId": "q-0", "state": "STARTED", "queued": False, "startedJobId": "job-a"},
        ]

        def _get(path, *args, **kwargs):
            if path.endswith("/jobs/queued"):
                return queued
            if "/jobs/" in path or path.endswith("/rescues"):
                return []
            return {"ok": True}
        mock_get.side_effect = _get
        result = server.workstream_get_status(workstream_id="ws-x")
        self.assertEqual(["q-1", "q-2"], [j["queueId"] for j in result["queued_jobs"]])
        self.assertIn("q-1", result["queued_jobs_warning"])
        self.assertNotIn("q-2", result["queued_jobs_warning"])
        self.assertNotIn("LOST", str(result.get("pending_jobs_warning", "")))


if __name__ == "__main__":
    unittest.main()
