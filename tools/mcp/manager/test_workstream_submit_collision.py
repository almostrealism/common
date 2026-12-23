"""Tests for the submit-time collision guard in ``workstream_submit_task``.

Kept separate from ``test_workstream_submit.py`` — which is already near the
1600-line Python file cap enforced by ``scripts/check-python-file-lengths.sh``
— following the precedent of ``test_workstream_context_loops.py`` beside
``test_workstream_tools.py``. The shared fixtures come from
``manager_test_support``.

Unlike the other submit tests, these leave the guard in place; they are what
exercise it. The guard reads the target workstream's active/pending jobs
(``_controller_get``) and the branch's open-PR labels
(``_find_open_pr_by_branch``), so each test patches exactly those reads.
"""

import os
import sys
import unittest
from unittest import mock
from unittest.mock import patch

_MANAGER_DIR = os.path.dirname(os.path.abspath(__file__))
if _MANAGER_DIR not in sys.path:
    sys.path.insert(0, _MANAGER_DIR)

from manager_test_support import (  # noqa: E402
    server, _grant_all_scopes,
)
import workstream_submit_tools  # noqa: E402


_WS = {
    "workstreamId": "ws-x",
    "repoUrl": "git@github.com:org/repo.git",
    "defaultBranch": "feature/x",
}


def _jobs_getter(active=None, pending=None):
    """Build a ``_controller_get`` side effect answering the two job reads.

    Any other path returns a controller-style error so an unexpected read is
    visible rather than silently answered.
    """
    def _get(path, *args, **kwargs):
        if path.endswith("/jobs/active"):
            return [] if active is None else active
        if path.endswith("/jobs/pending"):
            return [] if pending is None else pending
        return {"ok": False, "error": f"unexpected path {path}"}
    return _get


def _pr(labels, number=1215):
    """A ``_find_open_pr_by_branch`` wrapper carrying ``labels``."""
    return {
        "ok": True,
        "found": True,
        "branch": "feature/x",
        "pr": {
            "number": number,
            "html_url": f"https://github.com/org/repo/pull/{number}",
            "draft": False,
            "labels": [{"name": name} for name in labels],
        },
    }


_NO_PR = {"ok": True, "found": False, "branch": "feature/x"}


class TestSubmitCollisionGuard(unittest.TestCase):

    def setUp(self):
        _grant_all_scopes()

    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_refuses_on_pending_submitted_job(
            self, mock_post, mock_find, mock_get, mock_pr):
        mock_find.return_value = dict(_WS)
        mock_get.side_effect = _jobs_getter(
            pending=[{"jobId": "job-pending", "state": "SUBMITTED",
                      "description": "housekeeping", "ageSeconds": 360}])
        mock_pr.return_value = _NO_PR
        result = server.workstream_submit_task(
            prompt="Fix the bug", workstream_id="ws-x")
        self.assertFalse(result["ok"])
        self.assertIn("job-pending", result["error"])
        self.assertIn("housekeeping", result["error"])
        self.assertIn("SUBMITTED", result["error"])
        self.assertIn("concurrent_on_branch", result["error"])
        self.assertIn("wait until that job", result["error"])
        self.assertNotIn("queue_behind_inflight", result["error"])
        self.assertEqual("collision", result["refusal"])
        mock_post.assert_not_called()

    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_removed_queue_flag_is_refused_before_any_read(
            self, mock_post, mock_find, mock_get, mock_pr):
        """The old flag never queued anything; passing it is refused by name and
        no job is submitted, whatever is in flight."""
        result = server.workstream_submit_task(
            prompt="Fix the bug", workstream_id="ws-x", queue_behind_inflight=True)
        self.assertFalse(result["ok"])
        self.assertEqual("removed-parameter", result["refusal"])
        self.assertIn("concurrent_on_branch", result["error"])
        mock_post.assert_not_called()
        mock_get.assert_not_called()
        mock_find.assert_not_called()
        mock_pr.assert_not_called()

    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_refuses_on_running_job(
            self, mock_post, mock_find, mock_get, mock_pr):
        mock_find.return_value = dict(_WS)
        mock_get.side_effect = _jobs_getter(
            active=[{"jobId": "job-run", "state": "RUNNING",
                     "description": "the other work", "ageSeconds": 720}])
        mock_pr.return_value = _NO_PR
        result = server.workstream_submit_task(
            prompt="Fix the bug", workstream_id="ws-x")
        self.assertFalse(result["ok"])
        self.assertIn("job-run", result["error"])
        self.assertIn("RUNNING", result["error"])
        mock_post.assert_not_called()

    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_unresponsive_active_job_blocks(
            self, mock_post, mock_find, mock_get, mock_pr):
        mock_find.return_value = dict(_WS)
        mock_get.side_effect = _jobs_getter(
            active=[{"jobId": "job-silent", "state": "UNRESPONSIVE",
                     "description": "stuck", "ageSeconds": 5400}])
        mock_pr.return_value = _NO_PR
        result = server.workstream_submit_task(
            prompt="Fix the bug", workstream_id="ws-x")
        self.assertFalse(result["ok"])
        self.assertIn("job-silent", result["error"])
        mock_post.assert_not_called()

    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_refuses_on_label_only(
            self, mock_post, mock_find, mock_get, mock_pr):
        mock_find.return_value = dict(_WS)
        mock_get.side_effect = _jobs_getter()
        mock_pr.return_value = _pr(["ci: auto-review"])
        result = server.workstream_submit_task(
            prompt="Fix the bug", workstream_id="ws-x")
        self.assertFalse(result["ok"])
        self.assertIn("ci: auto-review", result["error"])
        self.assertIn("1215", result["error"])
        mock_post.assert_not_called()

    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_each_agent_label_blocks(
            self, mock_post, mock_find, mock_get, mock_pr):
        for label in ("ci: auto-review", "ci: auto-fix", "ci: implementing"):
            with self.subTest(label=label):
                mock_post.reset_mock()
                mock_find.return_value = dict(_WS)
                mock_get.side_effect = _jobs_getter()
                mock_pr.return_value = _pr([label])
                result = server.workstream_submit_task(
                    prompt="Fix the bug", workstream_id="ws-x")
                self.assertFalse(result["ok"])
                self.assertIn(label, result["error"])
                mock_post.assert_not_called()

    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_lost_pending_job_blocks(
            self, mock_post, mock_find, mock_get, mock_pr):
        """``LOST`` is a derived label, not a terminal status: the controller
        can still dispatch the job to a matching worker or re-dispatch it on
        restart, so it can still take the branch and must block."""
        mock_find.return_value = dict(_WS)
        mock_get.side_effect = _jobs_getter(
            pending=[{"jobId": "job-lost", "state": "LOST",
                      "description": "never started", "ageSeconds": 99999}])
        mock_pr.return_value = _NO_PR
        result = server.workstream_submit_task(
            prompt="Fix the bug", workstream_id="ws-x")
        self.assertFalse(result["ok"])
        self.assertIn("job-lost (LOST, 27h ago): never started",
                      result["error"])
        mock_post.assert_not_called()

    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_lost_pending_job_override_submits(
            self, mock_post, mock_find, mock_get, mock_pr):
        """A caller who decides to run beside a lost job can still submit."""
        mock_find.return_value = dict(_WS)
        mock_get.side_effect = _jobs_getter(
            pending=[{"jobId": "job-lost", "state": "LOST",
                      "description": "never started", "ageSeconds": 99999}])
        mock_post.return_value = {"ok": True, "jobId": "job-new",
                                  "workstreamId": "ws-x"}
        result = server.workstream_submit_task(
            prompt="Fix the bug", workstream_id="ws-x",
            concurrent_on_branch=True)
        self.assertTrue(result["ok"])
        mock_post.assert_called_once()
        mock_get.assert_not_called()

    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_non_blocking_label_does_not_block(
            self, mock_post, mock_find, mock_get, mock_pr):
        mock_find.return_value = dict(_WS)
        mock_get.side_effect = _jobs_getter()
        mock_pr.return_value = _pr(["ci: validating", "ci: ready for review"])
        mock_post.return_value = {"ok": True, "jobId": "job-new"}
        result = server.workstream_submit_task(
            prompt="Fix the bug", workstream_id="ws-x")
        self.assertTrue(result["ok"])
        mock_post.assert_called_once()

    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_override_submits_anyway(
            self, mock_post, mock_find, mock_get, mock_pr):
        mock_find.return_value = dict(_WS)
        # A blocking job is present, but the override must bypass the guard
        # entirely and make none of its reads.
        mock_get.side_effect = _jobs_getter(
            active=[{"jobId": "job-run", "state": "RUNNING",
                     "description": "the other work", "ageSeconds": 10}])
        mock_post.return_value = {"ok": True, "jobId": "job-new"}
        result = server.workstream_submit_task(
            prompt="Fix the bug", workstream_id="ws-x",
            concurrent_on_branch=True)
        self.assertTrue(result["ok"])
        mock_post.assert_called_once()
        mock_get.assert_not_called()
        mock_pr.assert_not_called()

    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream_by_branch")
    @patch.object(server, "_controller_post")
    def test_new_workstream_path_still_checks_labels(
            self, mock_post, mock_by_branch, mock_get, mock_pr):
        """An unregistered branch skips the job reads but is still refused when
        its open PR carries an agent-dispatched label — the label guard cannot
        be bypassed by submitting to a branch no workstream was registered for
        yet."""
        mock_by_branch.return_value = None
        mock_pr.return_value = _pr(["ci: implementing"])
        result = server.workstream_submit_task(
            prompt="Implement it",
            repo_url="git@github.com:org/repo.git",
            target_branch="feature/x",
            create_workstream_if_missing=True,
        )
        self.assertFalse(result["ok"])
        self.assertIn("ci: implementing", result["error"])
        # No workstream exists yet, so the refusal names the target branch,
        # never "this workstream".
        self.assertIn("the target branch already has work in flight",
                      result["error"])
        self.assertNotIn("this workstream", result["error"])
        mock_post.assert_not_called()
        # No resolved workstream id, so the job reads must not be attempted.
        mock_get.assert_not_called()

    @patch.object(server, "_require_org_in_scope")
    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream_by_branch")
    @patch.object(server, "_controller_post")
    def test_new_workstream_path_checks_org_scope_before_lookup(
            self, mock_post, mock_by_branch, mock_get, mock_pr, mock_org):
        """The org parsed from a caller-supplied repo_url passes the same org
        gate as the direct GitHub tools before any PR lookup is routed to it."""
        mock_by_branch.return_value = None
        mock_pr.return_value = _pr(["ci: auto-fix"])
        result = server.workstream_submit_task(
            prompt="Implement it",
            repo_url="git@github.com:org/repo.git",
            target_branch="feature/x",
            create_workstream_if_missing=True,
        )
        self.assertFalse(result["ok"])
        mock_org.assert_called_once_with("org")
        mock_pr.assert_called_once_with("org", "repo", "feature/x")
        mock_post.assert_not_called()

    @patch.object(server, "_require_org_in_scope",
                  side_effect=PermissionError("org not in scope"))
    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream_by_branch")
    @patch.object(server, "_controller_post")
    def test_new_workstream_path_out_of_scope_org_is_not_looked_up(
            self, mock_post, mock_by_branch, mock_get, mock_pr, mock_org):
        """An out-of-scope org is never read through the GitHub proxy; the
        guard contributes nothing and the controller decides the submission."""
        mock_by_branch.return_value = None
        mock_pr.return_value = _pr(["ci: auto-fix"])
        mock_post.return_value = {"ok": True, "jobId": "job-new"}
        result = server.workstream_submit_task(
            prompt="Implement it",
            repo_url="git@github.com:other-org/repo.git",
            target_branch="feature/x",
            create_workstream_if_missing=True,
        )
        self.assertTrue(result["ok"])
        mock_org.assert_called_once_with("other-org")
        mock_pr.assert_not_called()
        mock_post.assert_called_once()

    @patch.object(server, "_require_repo_in_scope",
                  side_effect=PermissionError("branch not in scope"))
    @patch.object(server, "_require_org_in_scope")
    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream_by_branch")
    @patch.object(server, "_controller_post")
    def test_out_of_scope_branch_in_in_scope_org_is_not_looked_up(
            self, mock_post, mock_by_branch, mock_get, mock_pr, mock_org,
            mock_repo):
        """A branch owned by an out-of-scope workstream resolves to no
        workstream; the org gate passes (the caller owns another workstream in
        the org) but the repository+branch gate refuses, so its PR labels are
        never read and the controller decides the submission."""
        mock_by_branch.return_value = None
        mock_pr.return_value = _pr(["ci: auto-fix"])
        mock_post.return_value = {"ok": True, "jobId": "job-new"}
        result = server.workstream_submit_task(
            prompt="Implement it",
            repo_url="git@github.com:org/repo.git",
            target_branch="feature/foreign",
            create_workstream_if_missing=True,
        )
        self.assertTrue(result["ok"])
        mock_org.assert_called_once_with("org")
        mock_repo.assert_called_once_with(
            "git@github.com:org/repo.git", "feature/foreign")
        mock_pr.assert_not_called()
        mock_get.assert_not_called()
        mock_post.assert_called_once()

    @patch.object(server, "_require_repo_in_scope")
    @patch.object(server, "_require_org_in_scope")
    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream_by_branch")
    @patch.object(server, "_controller_post")
    def test_in_scope_branch_passes_repo_gate_before_lookup(
            self, mock_post, mock_by_branch, mock_get, mock_pr, mock_org,
            mock_repo):
        """When both gates pass for a caller-supplied repository, the PR is
        looked up and a blocking label refuses the submission."""
        mock_by_branch.return_value = None
        mock_pr.return_value = _pr(["ci: implementing"])
        result = server.workstream_submit_task(
            prompt="Implement it",
            repo_url="git@github.com:org/repo.git",
            target_branch="feature/x",
            create_workstream_if_missing=True,
        )
        self.assertFalse(result["ok"])
        mock_repo.assert_called_once_with(
            "git@github.com:org/repo.git", "feature/x")
        mock_pr.assert_called_once_with("org", "repo", "feature/x")
        mock_post.assert_not_called()

    @patch.object(server, "_require_workstream_in_scope")
    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream_by_branch")
    @patch.object(server, "_controller_post")
    def test_branch_resolved_out_of_scope_workstream_is_not_described(
            self, mock_post, mock_by_branch, mock_get, mock_pr, mock_scope):
        """A workstream resolved from target_branch alone that lies outside
        the caller's scope has its jobs neither read nor listed in a refusal."""
        def _scope(workstream_id):
            if workstream_id == "ws-x":
                raise PermissionError("workstream not in scope")
        mock_scope.side_effect = _scope
        mock_by_branch.return_value = dict(_WS)
        mock_get.side_effect = _jobs_getter(
            active=[{"jobId": "job-foreign", "state": "RUNNING",
                     "description": "another workspace", "ageSeconds": 30}])
        mock_pr.return_value = _pr(["ci: auto-review"])
        mock_post.return_value = {"ok": True, "jobId": "job-new"}
        result = server.workstream_submit_task(
            prompt="Fix the bug",
            repo_url="git@github.com:org/repo.git",
            target_branch="feature/x",
        )
        self.assertTrue(result["ok"])
        self.assertNotIn("job-foreign", str(result))
        mock_get.assert_not_called()
        mock_pr.assert_not_called()
        mock_post.assert_called_once()

    @patch.object(server, "_require_workstream_in_scope")
    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream_by_branch")
    @patch.object(server, "_controller_post")
    def test_branch_resolved_in_scope_workstream_is_checked(
            self, mock_post, mock_by_branch, mock_get, mock_pr, mock_scope):
        """A branch-resolved workstream inside the caller's scope is guarded
        like one addressed by id: its running job refuses the submission."""
        mock_by_branch.return_value = dict(_WS)
        mock_get.side_effect = _jobs_getter(
            active=[{"jobId": "job-run", "state": "RUNNING",
                     "description": "the other work", "ageSeconds": 30}])
        mock_pr.return_value = _NO_PR
        result = server.workstream_submit_task(
            prompt="Fix the bug",
            repo_url="git@github.com:org/repo.git",
            target_branch="feature/x",
        )
        self.assertFalse(result["ok"])
        self.assertIn("job-run", result["error"])
        mock_scope.assert_any_call("ws-x")
        mock_post.assert_not_called()

    @patch.object(server, "_require_workstream_in_scope")
    @patch.object(server, "_require_org_in_scope",
                  side_effect=PermissionError("org not in scope"))
    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream_by_branch")
    @patch.object(server, "_controller_post")
    def test_repo_less_workstream_applies_caller_org_scope_gate(
            self, mock_post, mock_by_branch, mock_get, mock_pr, mock_org,
            mock_scope):
        """A resolved but repo-less workstream falls back to the caller's
        repo_url for the PR lookup, so the parsed org must still pass the
        org-scope gate; an out-of-scope caller org is never looked up."""
        mock_by_branch.return_value = {"workstreamId": "ws-x",
                                       "defaultBranch": "feature/x"}
        mock_get.side_effect = _jobs_getter()
        mock_pr.return_value = _pr(["ci: auto-review"])
        mock_post.return_value = {"ok": True, "jobId": "job-new"}
        result = server.workstream_submit_task(
            prompt="Fix the bug",
            repo_url="git@github.com:org/repo.git",
            target_branch="feature/x",
        )
        self.assertTrue(result["ok"])
        mock_org.assert_called_once_with("org")
        mock_pr.assert_not_called()
        mock_post.assert_called_once()

    @patch.object(server, "_require_workstream_in_scope")
    @patch.object(server, "_require_org_in_scope")
    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream_by_branch")
    @patch.object(server, "_controller_post")
    def test_repo_less_workstream_routes_lookup_at_caller_org(
            self, mock_post, mock_by_branch, mock_get, mock_pr, mock_org,
            mock_scope):
        """When the repo-less workstream's caller org is in scope, the PR
        lookup is routed at the parsed caller owner/repo and a blocking label
        there still refuses the submission."""
        mock_by_branch.return_value = {"workstreamId": "ws-x",
                                       "defaultBranch": "feature/x"}
        mock_get.side_effect = _jobs_getter()
        mock_pr.return_value = _pr(["ci: auto-review"])
        result = server.workstream_submit_task(
            prompt="Fix the bug",
            repo_url="git@github.com:org/repo.git",
            target_branch="feature/x",
        )
        self.assertFalse(result["ok"])
        self.assertIn("ci: auto-review", result["error"])
        mock_org.assert_called_once_with("org")
        mock_pr.assert_called_once_with("org", "repo", "feature/x")
        mock_post.assert_not_called()

    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream_by_branch")
    @patch.object(server, "_controller_post")
    def test_new_workstream_path_proceeds_without_pr(
            self, mock_post, mock_by_branch, mock_get, mock_pr):
        mock_by_branch.return_value = None
        mock_pr.return_value = _NO_PR
        mock_post.return_value = {"ok": True, "jobId": "job-new",
                                  "workstreamCreated": True,
                                  "workstreamId": "ws-new"}
        result = server.workstream_submit_task(
            prompt="Implement it",
            repo_url="git@github.com:org/repo.git",
            target_branch="feature/x",
            create_workstream_if_missing=True,
        )
        self.assertTrue(result["ok"])
        mock_post.assert_called_once()
        # No resolved workstream id, so the job reads must not be attempted.
        mock_get.assert_not_called()

    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_controller_read_error_does_not_block(
            self, mock_post, mock_find, mock_get, mock_pr):
        """A non-list (controller error) from the job endpoints degrades to no
        collision rather than raising or blocking."""
        mock_find.return_value = dict(_WS)
        mock_get.return_value = {"ok": False, "error": "controller down"}
        mock_pr.return_value = _NO_PR
        mock_post.return_value = {"ok": True, "jobId": "job-new"}
        result = server.workstream_submit_task(
            prompt="Fix the bug", workstream_id="ws-x")
        self.assertTrue(result["ok"])
        mock_post.assert_called_once()

    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_pr_lookup_failure_does_not_block(
            self, mock_post, mock_find, mock_get, mock_pr):
        mock_find.return_value = dict(_WS)
        mock_get.side_effect = _jobs_getter()
        mock_pr.return_value = {"ok": False, "error": "GitHub unavailable"}
        mock_post.return_value = {"ok": True, "jobId": "job-new"}
        result = server.workstream_submit_task(
            prompt="Fix the bug", workstream_id="ws-x")
        self.assertTrue(result["ok"])
        mock_post.assert_called_once()

    def test_agent_dispatched_label_constant_intent(self):
        """Pin the blocking-label set to the three agent-working labels so a
        future rename is a conscious edit, not silent drift."""
        self.assertEqual(
            ("ci: auto-review", "ci: auto-fix", "ci: implementing"),
            workstream_submit_tools.AGENT_DISPATCHED_PR_LABELS,
        )


_OWNER = {
    "workstreamId": "ws-owner",
    "repoUrl": "git@github.com:org/repo.git",
    "defaultBranch": "feature/y",
}


def _per_workstream_jobs(active_by_ws):
    """Build a ``_controller_get`` side effect with per-workstream active jobs.

    ``active_by_ws`` maps a workstream id to its active job list; every
    pending read and any unlisted workstream answers an empty list.
    """
    def _get(path, *args, **kwargs):
        for ws_id, jobs in active_by_ws.items():
            if path == f"/api/workstreams/{ws_id}/jobs/active":
                return jobs
        if path.endswith("/jobs/active") or path.endswith("/jobs/pending"):
            return []
        return {"ok": False, "error": f"unexpected path {path}"}
    return _get


def _job_reads(mock_get):
    """Count the job reads (``/jobs/active`` and ``/jobs/pending``) made
    through a patched ``_controller_get``; a workstream listing is not one."""
    return sum(1 for call in mock_get.call_args_list
               if call.args and "/jobs/" in call.args[0])


class TestSubmitCollisionBranchOwner(unittest.TestCase):
    """An explicit workstream id combined with a ``target_branch`` that another
    workstream owns: the controller keeps the id but checks the job out on the
    target branch, so that branch owner's in-flight jobs must block too."""

    def setUp(self):
        _grant_all_scopes()

    @patch.object(server, "_find_open_pr_by_branch", return_value=_NO_PR)
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream_by_branch")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_branch_owner_running_job_blocks(
            self, mock_post, mock_find, mock_by_branch, mock_get, mock_pr):
        mock_find.return_value = dict(_WS)
        mock_by_branch.return_value = dict(_OWNER)
        mock_get.side_effect = _per_workstream_jobs({"ws-owner": [
            {"jobId": "job-owner", "state": "RUNNING",
             "description": "owner work", "ageSeconds": 60}]})
        result = server.workstream_submit_task(
            prompt="Fix the bug", workstream_id="ws-x",
            target_branch="feature/y")
        self.assertFalse(result["ok"])
        self.assertIn("job-owner", result["error"])
        self.assertIn("owner work", result["error"])
        mock_get.assert_any_call("/api/workstreams/ws-x/jobs/active")
        mock_get.assert_any_call("/api/workstreams/ws-owner/jobs/active")
        mock_get.assert_any_call("/api/workstreams/ws-owner/jobs/pending")
        mock_post.assert_not_called()

    @patch.object(server, "_find_open_pr_by_branch", return_value=_NO_PR)
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream_by_branch")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_idle_branch_owner_submits(
            self, mock_post, mock_find, mock_by_branch, mock_get, mock_pr):
        """An owner with no in-flight work does not block the submission."""
        mock_find.return_value = dict(_WS)
        mock_by_branch.return_value = dict(_OWNER)
        mock_get.side_effect = _per_workstream_jobs({})
        mock_post.return_value = {"ok": True, "jobId": "job-new"}
        result = server.workstream_submit_task(
            prompt="Fix the bug", workstream_id="ws-x",
            target_branch="feature/y")
        self.assertTrue(result["ok"])
        mock_get.assert_any_call("/api/workstreams/ws-owner/jobs/active")
        mock_post.assert_called_once()

    @patch.object(server, "_find_open_pr_by_branch", return_value=_NO_PR)
    @patch.object(server, "_require_workstream_in_scope")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream_by_branch")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_out_of_scope_branch_owner_is_not_read(
            self, mock_post, mock_find, mock_by_branch, mock_get, mock_scope,
            mock_pr):
        """A branch owner outside the caller's scope is neither read nor
        named; the controller decides that submission."""
        def _scope(workstream_id):
            if workstream_id == "ws-owner":
                raise PermissionError("workstream not in scope")
        mock_scope.side_effect = _scope
        mock_find.return_value = dict(_WS)
        mock_by_branch.return_value = dict(_OWNER)
        mock_get.side_effect = _per_workstream_jobs({"ws-owner": [
            {"jobId": "job-foreign", "state": "RUNNING",
             "description": "another workspace", "ageSeconds": 60}]})
        mock_post.return_value = {"ok": True, "jobId": "job-new"}
        result = server.workstream_submit_task(
            prompt="Fix the bug", workstream_id="ws-x",
            target_branch="feature/y")
        self.assertTrue(result["ok"])
        self.assertNotIn("job-foreign", str(result))
        for call in mock_get.call_args_list:
            self.assertNotIn("ws-owner", call.args[0])
        mock_post.assert_called_once()

    @patch.object(server, "_find_open_pr_by_branch", return_value=_NO_PR)
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream_by_branch")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_own_default_branch_skips_owner_lookup(
            self, mock_post, mock_find, mock_by_branch, mock_get, mock_pr):
        """A target_branch equal to the workstream's own default branch needs
        no owner lookup: the explicit workstream already owns it."""
        mock_find.return_value = dict(_WS)
        mock_get.side_effect = _per_workstream_jobs({})
        mock_post.return_value = {"ok": True, "jobId": "job-new"}
        result = server.workstream_submit_task(
            prompt="Fix the bug", workstream_id="ws-x",
            target_branch="feature/x")
        self.assertTrue(result["ok"])
        mock_by_branch.assert_not_called()
        self.assertEqual(2, _job_reads(mock_get))

    @patch.object(server, "_find_open_pr_by_branch", return_value=_NO_PR)
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream_by_branch")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_unregistered_target_branch_reads_only_explicit_workstream(
            self, mock_post, mock_find, mock_by_branch, mock_get, mock_pr):
        """A target branch no workstream owns adds no further job reads."""
        mock_find.return_value = dict(_WS)
        mock_by_branch.return_value = None
        mock_get.side_effect = _per_workstream_jobs({})
        mock_post.return_value = {"ok": True, "jobId": "job-new"}
        result = server.workstream_submit_task(
            prompt="Fix the bug", workstream_id="ws-x",
            target_branch="feature/new")
        self.assertTrue(result["ok"])
        self.assertEqual(2, _job_reads(mock_get))
        mock_post.assert_called_once()

    @patch.object(server, "_find_open_pr_by_branch", return_value=_NO_PR)
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream_by_branch")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_default_branch_name_in_other_repo_reads_its_owner(
            self, mock_post, mock_find, mock_by_branch, mock_get, mock_pr):
        """The workstream's default branch name in a different ``repo_url``
        is another repository's branch, so its owner's jobs block."""
        mock_find.return_value = dict(_WS)
        mock_by_branch.return_value = {
            "workstreamId": "ws-other-repo",
            "repoUrl": "git@github.com:org/other.git",
            "defaultBranch": "feature/x",
        }
        mock_get.side_effect = _per_workstream_jobs({"ws-other-repo": [
            {"jobId": "job-other-repo", "state": "RUNNING",
             "description": "other repo work", "ageSeconds": 30}]})
        result = server.workstream_submit_task(
            prompt="Fix the bug", workstream_id="ws-x",
            repo_url="git@github.com:org/other.git",
            target_branch="feature/x")
        self.assertFalse(result["ok"])
        self.assertIn("job-other-repo", result["error"])
        self.assertEqual(
            [mock.call("git@github.com:org/other.git", "feature/x",
                       enforce_scope=False),
             mock.call("git@github.com:org/other.git", "feature/x")],
            mock_by_branch.call_args_list,
            "the archived-branch guard, then the branch-owner lookup")
        mock_post.assert_not_called()

    @patch.object(server, "_find_open_pr_by_branch", return_value=_NO_PR)
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream_by_branch")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_own_default_branch_other_spelling_skips_owner_lookup(
            self, mock_post, mock_find, mock_by_branch, mock_get, mock_pr):
        """The HTTPS spelling of the workstream's own repository is the same
        repository: its default branch needs no owner lookup."""
        mock_find.return_value = dict(_WS)
        mock_get.side_effect = _per_workstream_jobs({})
        mock_post.return_value = {"ok": True, "jobId": "job-new"}
        result = server.workstream_submit_task(
            prompt="Fix the bug", workstream_id="ws-x",
            repo_url="https://github.com/Org/Repo",
            target_branch="feature/x")
        self.assertTrue(result["ok"])
        mock_by_branch.assert_not_called()
        self.assertEqual(2, _job_reads(mock_get))
        mock_post.assert_called_once()

    @patch.object(server, "_find_open_pr_by_branch", return_value=_NO_PR)
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream_by_branch")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_empty_target_branch_in_other_repo_reads_default_branch_owner(
            self, mock_post, mock_find, mock_by_branch, mock_get, mock_pr):
        """With no ``target_branch`` the controller checks out the workstream's
        default branch, so in another ``repo_url`` that branch's owner blocks."""
        mock_find.return_value = dict(_WS)
        mock_by_branch.return_value = {
            "workstreamId": "ws-other-repo",
            "repoUrl": "git@github.com:org/other.git",
            "defaultBranch": "feature/x",
        }
        mock_get.side_effect = _per_workstream_jobs({"ws-other-repo": [
            {"jobId": "job-other-default", "state": "SUBMITTED",
             "description": "queued other repo work", "ageSeconds": 5}]})
        result = server.workstream_submit_task(
            prompt="Fix the bug", workstream_id="ws-x",
            repo_url="git@github.com:org/other.git")
        self.assertFalse(result["ok"])
        self.assertIn("job-other-default", result["error"])
        self.assertEqual(
            [mock.call("git@github.com:org/other.git", "feature/x",
                       enforce_scope=False),
             mock.call("git@github.com:org/other.git", "feature/x")],
            mock_by_branch.call_args_list,
            "the archived-branch guard, then the branch-owner lookup")
        mock_get.assert_any_call("/api/workstreams/ws-other-repo/jobs/pending")
        mock_post.assert_not_called()

    @patch.object(server, "_find_open_pr_by_branch", return_value=_NO_PR)
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream_by_branch")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_empty_target_branch_in_own_repo_skips_owner_lookup(
            self, mock_post, mock_find, mock_by_branch, mock_get, mock_pr):
        """No ``target_branch`` and no ``repo_url`` is the workstream's own
        default branch: only the explicit workstream's jobs are read."""
        mock_find.return_value = dict(_WS)
        mock_get.side_effect = _per_workstream_jobs({})
        mock_post.return_value = {"ok": True, "jobId": "job-new"}
        result = server.workstream_submit_task(
            prompt="Fix the bug", workstream_id="ws-x")
        self.assertTrue(result["ok"])
        mock_by_branch.assert_not_called()
        self.assertEqual(2, _job_reads(mock_get))
        mock_post.assert_called_once()


class TestSubmitCollisionRepoUrl(unittest.TestCase):
    """The PR-label read follows the repository the job will check out.

    The controller applies a request ``repoUrl`` to the job factory even when
    the workstream is named explicitly, so the submission's ``repo_url`` is
    the repository whose open PR is read, not the workstream's ``repoUrl``.
    """

    def setUp(self):
        _grant_all_scopes()

    @patch.object(server, "_require_repo_in_scope")
    @patch.object(server, "_require_org_in_scope")
    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_submission_repo_url_is_read_instead_of_workstream_repo(
            self, mock_post, mock_find, mock_get, mock_pr, mock_org,
            mock_repo):
        mock_find.return_value = dict(_WS)
        mock_get.side_effect = _jobs_getter()
        mock_pr.return_value = _pr(["ci: auto-fix"])
        result = server.workstream_submit_task(
            prompt="Fix the bug", workstream_id="ws-x",
            repo_url="git@github.com:other-org/other-repo.git")
        self.assertFalse(result["ok"])
        self.assertIn("ci: auto-fix", result["error"])
        mock_pr.assert_called_once_with("other-org", "other-repo", "feature/x")
        mock_org.assert_called_once_with("other-org")
        mock_repo.assert_called_once_with(
            "git@github.com:other-org/other-repo.git", "feature/x")
        mock_post.assert_not_called()

    @patch.object(server, "_require_org_in_scope",
                  side_effect=PermissionError("org not in scope"))
    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_out_of_scope_submission_repo_is_not_read(
            self, mock_post, mock_find, mock_get, mock_pr, mock_org):
        """A ``repo_url`` other than the workstream's must pass the caller's
        org gate; one outside it is never looked up, not even by falling back
        to the workstream's own repository."""
        mock_find.return_value = dict(_WS)
        mock_get.side_effect = _jobs_getter()
        mock_pr.return_value = _pr(["ci: auto-fix"])
        mock_post.return_value = {"ok": True, "jobId": "job-new"}
        result = server.workstream_submit_task(
            prompt="Fix the bug", workstream_id="ws-x",
            repo_url="git@github.com:foreign-org/repo.git")
        self.assertTrue(result["ok"])
        mock_org.assert_called_once_with("foreign-org")
        mock_pr.assert_not_called()
        mock_post.assert_called_once()

    @patch.object(server, "_set_github_org")
    @patch.object(server, "_require_org_in_scope")
    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_other_spelling_of_workstream_repo_routes_through_workstream(
            self, mock_post, mock_find, mock_get, mock_pr, mock_org,
            mock_set_org):
        """An HTTPS, differently-cased spelling of the workstream's own SSH
        repository is the same repository: it is routed through the
        workstream's org context and the caller-org gate is not applied."""
        mock_find.return_value = dict(_WS)
        mock_get.side_effect = _jobs_getter()
        mock_pr.return_value = _pr(["ci: implementing"])
        result = server.workstream_submit_task(
            prompt="Fix the bug", workstream_id="ws-x",
            repo_url="https://github.com/Org/Repo")
        self.assertFalse(result["ok"])
        mock_pr.assert_called_once_with("Org", "Repo", "feature/x")
        mock_set_org.assert_called_with(mock.ANY)
        self.assertEqual("ws-x",
                         mock_set_org.call_args[0][0].get("workstreamId"))
        mock_org.assert_not_called()
        mock_post.assert_not_called()

    def _submit_to_foreign_branch(self, mock_post, mock_find, mock_by_branch,
                                  mock_get, mock_pr, repo_url):
        """Submit to ``feature/foreign`` of the workstream's own repository
        while the repository+branch gate refuses that branch."""
        mock_find.return_value = dict(_WS)
        mock_by_branch.return_value = None
        mock_get.side_effect = _jobs_getter()
        mock_pr.return_value = _pr(["ci: auto-fix"], number=4242)
        mock_post.return_value = {"ok": True, "jobId": "job-new"}
        return server.workstream_submit_task(
            prompt="Fix the bug", workstream_id="ws-x", repo_url=repo_url,
            target_branch="feature/foreign")

    @patch.object(server, "_require_repo_in_scope",
                  side_effect=PermissionError("branch not in scope"))
    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream_by_branch")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_foreign_branch_of_workstream_repo_is_not_read(
            self, mock_post, mock_find, mock_by_branch, mock_get, mock_pr,
            mock_repo):
        """An in-scope workstream authorizes only its own branch: a
        ``repo_url`` naming the workstream's repository does not let the
        caller read another workspace's branch of it."""
        result = self._submit_to_foreign_branch(
            mock_post, mock_find, mock_by_branch, mock_get, mock_pr,
            "https://github.com/org/repo")
        self.assertTrue(result["ok"])
        self.assertNotIn("4242", str(result))
        mock_repo.assert_called_once_with(
            "https://github.com/org/repo", "feature/foreign")
        mock_pr.assert_not_called()
        mock_post.assert_called_once()

    @patch.object(server, "_require_repo_in_scope",
                  side_effect=PermissionError("branch not in scope"))
    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream_by_branch")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_foreign_branch_without_repo_url_is_not_read(
            self, mock_post, mock_find, mock_by_branch, mock_get, mock_pr,
            mock_repo):
        """With no ``repo_url`` the workstream's own repository is used, and
        a branch other than its default still has to pass the gate."""
        result = self._submit_to_foreign_branch(
            mock_post, mock_find, mock_by_branch, mock_get, mock_pr, "")
        self.assertTrue(result["ok"])
        mock_repo.assert_called_once_with(
            "git@github.com:org/repo.git", "feature/foreign")
        mock_pr.assert_not_called()
        mock_post.assert_called_once()

    @patch.object(server, "_set_github_org")
    @patch.object(server, "_require_org_in_scope")
    @patch.object(server, "_require_repo_in_scope")
    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream_by_branch")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_in_scope_other_branch_routes_through_workstream(
            self, mock_post, mock_find, mock_by_branch, mock_get, mock_pr,
            mock_repo, mock_org, mock_set_org):
        """A non-default branch that passes the gate is read through the
        workstream's org context, and its labels block."""
        result = self._submit_to_foreign_branch(
            mock_post, mock_find, mock_by_branch, mock_get, mock_pr,
            "https://github.com/org/repo")
        self.assertFalse(result["ok"])
        self.assertIn("ci: auto-fix", result["error"])
        mock_repo.assert_called_once_with(
            "https://github.com/org/repo", "feature/foreign")
        mock_pr.assert_called_once_with("org", "repo", "feature/foreign")
        self.assertEqual("ws-x",
                         mock_set_org.call_args[0][0].get("workstreamId"))
        mock_org.assert_not_called()
        mock_post.assert_not_called()

    @patch.object(server, "_require_repo_in_scope")
    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_own_default_branch_skips_repo_gate(
            self, mock_post, mock_find, mock_get, mock_pr, mock_repo):
        """The workstream's own default branch is authorized by the
        workstream scope check alone."""
        mock_find.return_value = dict(_WS)
        mock_get.side_effect = _jobs_getter()
        mock_pr.return_value = _pr(["ci: implementing"])
        result = server.workstream_submit_task(
            prompt="Fix the bug", workstream_id="ws-x",
            repo_url="git@github.com:org/repo.git")
        self.assertFalse(result["ok"])
        mock_pr.assert_called_once_with("org", "repo", "feature/x")
        mock_repo.assert_not_called()
        mock_post.assert_not_called()

    def test_is_workstream_repo_boundaries(self):
        """Identity compares parsed owner and name, case-insensitively, and an
        empty or unparsable workstream URL never matches."""
        same = ("org", "repo")
        self.assertTrue(workstream_submit_tools._is_workstream_repo(
            same, "git@github.com:org/repo.git"))
        self.assertTrue(workstream_submit_tools._is_workstream_repo(
            ("ORG", "Repo"), "https://github.com/org/repo/"))
        self.assertFalse(workstream_submit_tools._is_workstream_repo(
            same, "git@github.com:org/repo-two.git"))
        self.assertFalse(workstream_submit_tools._is_workstream_repo(
            same, "git@github.com:other/repo.git"))
        self.assertFalse(workstream_submit_tools._is_workstream_repo(same, ""))
        self.assertFalse(workstream_submit_tools._is_workstream_repo(
            same, "not a url"))


_DEPENDENT_OWNER = {
    "workstreamId": "ws-dependent-owner",
    "repoUrl": "git@github.com:org/downstream.git",
    "dependentRepos": ["https://github.com/org/repo"],
    "defaultBranch": "feature/x",
    "baseBranch": "master",
}


def _listing_and_jobs(listing, active_by_ws):
    """Build a ``_controller_get`` side effect answering the workstream
    listing with ``listing`` and the job reads from ``active_by_ws``."""
    jobs = _per_workstream_jobs(active_by_ws)

    def _get(path, *args, **kwargs):
        if path.startswith("/api/workstreams?"):
            return listing
        return jobs(path, *args, **kwargs)
    return _get


class TestSubmitCollisionBranchPeers(unittest.TestCase):
    """Every live workstream that commits to the job's repository branch —
    one tracking it, or one carrying it among its ``dependentRepos`` — blocks
    the submission while it has work in flight."""

    def setUp(self):
        _grant_all_scopes()

    def _submit(self, mock_find, mock_get, resolved, listing, active, **kwargs):
        mock_find.return_value = dict(resolved)
        mock_get.side_effect = _listing_and_jobs(listing, active)
        return server.workstream_submit_task(
            prompt="Review branch changes",
            workstream_id=resolved["workstreamId"], **kwargs)

    @patch.object(server, "_find_open_pr_by_branch", return_value=_NO_PR)
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_dependent_repo_owner_running_job_blocks_a_stray(
            self, mock_post, mock_find, mock_get, mock_pr):
        """The incident: a second workstream tracking the repository branch is
        refused while the workstream carrying it as a dependent has a job
        running there."""
        result = self._submit(mock_find, mock_get, _WS,
                              [dict(_WS), dict(_DEPENDENT_OWNER)],
                              {"ws-dependent-owner": [
                                  {"jobId": "job-owner-running", "state": "RUNNING",
                                   "description": "owner work", "ageSeconds": 60}]})
        self.assertFalse(result["ok"])
        self.assertIn("job-owner-running", result["error"])
        mock_get.assert_any_call("/api/workstreams/ws-dependent-owner/jobs/pending")
        mock_post.assert_not_called()

    @patch.object(server, "_find_open_pr_by_branch", return_value=_NO_PR)
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream_by_branch", return_value=None)
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_tracking_workstream_running_job_blocks_the_dependent_owner(
            self, mock_post, mock_find, mock_by_branch, mock_get, mock_pr):
        """The other direction: the dependent-repo owner submitting work for
        the repository is refused while a workstream tracking that branch has
        a job pending."""
        result = self._submit(mock_find, mock_get, _DEPENDENT_OWNER,
                              [dict(_WS), dict(_DEPENDENT_OWNER)],
                              {"ws-x": [{"jobId": "job-stray", "state": "SUBMITTED",
                                         "description": "stray review", "ageSeconds": 5}]},
                              repo_url="git@github.com:org/repo.git",
                              target_branch="feature/x")
        self.assertFalse(result["ok"])
        self.assertIn("job-stray", result["error"])
        mock_post.assert_not_called()

    @patch.object(server, "_find_open_pr_by_branch", return_value=_NO_PR)
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_archived_trunk_and_unrelated_workstreams_are_not_read(
            self, mock_post, mock_find, mock_get, mock_pr):
        """An archived workstream takes no work, a trunk is no one's branch and
        a workstream of an unrelated repository shares no checkout: none of
        them is read, and the submission proceeds."""
        archived = dict(_DEPENDENT_OWNER, workstreamId="ws-archived", archived=True)
        trunk = dict(_WS, workstreamId="ws-trunk", baseBranch="feature/x")
        unrelated = dict(_WS, workstreamId="ws-unrelated",
                         repoUrl="git@github.com:org/unrelated.git")
        mock_post.return_value = {"ok": True, "jobId": "job-new"}
        running = [{"jobId": "job-elsewhere", "state": "RUNNING",
                    "description": "elsewhere", "ageSeconds": 1}]
        result = self._submit(mock_find, mock_get, _WS,
                              [dict(_WS), archived, trunk, unrelated],
                              {"ws-archived": running, "ws-trunk": running,
                               "ws-unrelated": running})
        self.assertTrue(result["ok"], result)
        self.assertEqual(2, _job_reads(mock_get))
        mock_post.assert_called_once()

    @patch.object(server, "_find_open_pr_by_branch", return_value=_NO_PR)
    @patch.object(server, "_require_workstream_in_scope")
    @patch.object(server, "_controller_get")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_controller_post")
    def test_out_of_scope_peer_is_not_read(
            self, mock_post, mock_find, mock_get, mock_scope, mock_pr):
        """A peer outside the caller's scope is neither read nor named; the
        controller decides that submission."""
        def _scope(workstream_id):
            if workstream_id == "ws-dependent-owner":
                raise PermissionError("workstream not in scope")
        mock_scope.side_effect = _scope
        mock_post.return_value = {"ok": True, "jobId": "job-new"}
        result = self._submit(mock_find, mock_get, _WS,
                              [dict(_WS), dict(_DEPENDENT_OWNER)],
                              {"ws-dependent-owner": [
                                  {"jobId": "job-foreign", "state": "RUNNING",
                                   "description": "foreign", "ageSeconds": 1}]})
        self.assertTrue(result["ok"], result)
        self.assertNotIn("job-foreign", str(result))
        mock_post.assert_called_once()


if __name__ == "__main__":
    unittest.main()
