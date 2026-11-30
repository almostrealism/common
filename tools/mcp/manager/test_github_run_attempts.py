"""Tests for reading a chosen attempt of a workflow run.

A re-run of a run's failed jobs replaces those jobs in GitHub's default
``runs/{id}/jobs`` view, so a failure the retry overwrote is reachable only
through ``runs/{id}/attempts/{n}/jobs``. ``github_workflow_run_status`` keeps
its latest-attempt default and reads an earlier attempt when asked, reporting
which attempt it read and how many the run has. Follows the patterns in
``test_github_tools.py``; shared fixtures live in ``manager_test_support``.
"""

import os
import sys
import unittest
from unittest.mock import patch

_MANAGER_DIR = os.path.dirname(os.path.abspath(__file__))
if _MANAGER_DIR not in sys.path:
    sys.path.insert(0, _MANAGER_DIR)

from manager_test_support import server, _grant_all_scopes  # noqa: E402

_RUN = {"id": 101, "name": "Build and Test", "status": "completed",
        "conclusion": "failure", "head_branch": "master", "run_attempt": 2,
        "run_started_at": "2026-11-25T01:00:00Z"}
_FIRST_ATTEMPT = dict(_RUN, run_attempt=1, run_started_at="2026-11-25T00:00:00Z")
_FIRST_ATTEMPT_JOBS = {"jobs": [
    {"id": 11, "name": "test-cuda (0)", "status": "completed",
     "conclusion": "failure", "steps": [
         {"name": "Run Tests", "number": 1, "conclusion": "failure"}]},
    {"id": 12, "name": "build", "status": "completed",
     "conclusion": "success", "steps": []},
]}
_LATEST_JOBS = {"jobs": [
    {"id": 21, "name": "test-cuda (0)", "status": "completed",
     "conclusion": "failure", "steps": [
         {"name": "Run Tests", "number": 1, "conclusion": "failure"}]},
]}


@patch.object(server, "_resolve_github_repo",
              return_value=("owner", "repo", "master", None))
@patch.object(server.github_api, "_github_request")
class TestWorkflowRunAttempts(unittest.TestCase):
    """The attempt a run is read at, and what the caller is told about it."""

    def setUp(self):
        _grant_all_scopes()

    def _paths(self, mock_gh):
        return [call[0][1] for call in mock_gh.call_args_list]

    def test_default_reads_latest_attempt_unchanged(self, mock_gh, mock_repo):
        mock_gh.side_effect = [_RUN, _LATEST_JOBS]
        result = server.github_workflow_run_status(run_id=101)
        self.assertTrue(result["ok"])
        self.assertEqual(self._paths(mock_gh), [
            "/repos/owner/repo/actions/runs/101",
            "/repos/owner/repo/actions/runs/101/jobs?per_page=100",
        ])
        self.assertEqual(result["attempt"], 2)
        self.assertEqual(result["attempts"], 2)
        self.assertEqual([j["job_id"] for j in result["jobs"]], [21])

    def test_explicit_attempt_reads_that_attempts_jobs(self, mock_gh, mock_repo):
        mock_gh.side_effect = [_RUN, _FIRST_ATTEMPT, _FIRST_ATTEMPT_JOBS]
        result = server.github_workflow_run_status(run_id=101, attempt=1)
        self.assertTrue(result["ok"], result)
        self.assertEqual(self._paths(mock_gh), [
            "/repos/owner/repo/actions/runs/101",
            "/repos/owner/repo/actions/runs/101/attempts/1",
            "/repos/owner/repo/actions/runs/101/attempts/1/jobs?per_page=100",
        ])
        self.assertEqual(result["attempt"], 1)
        self.assertEqual(result["attempts"], 2)
        self.assertEqual(result["run"]["run_attempt"], 1)
        self.assertEqual(result["run"]["run_started_at"], "2026-11-25T00:00:00Z")
        self.assertEqual(result["summary"]["total_jobs"], 2)
        self.assertEqual(result["summary"]["failed_jobs"], 1)
        failed = [j for j in result["jobs"] if j["conclusion"] == "failure"]
        self.assertEqual(failed[0]["job_id"], 11)
        self.assertEqual(failed[0]["failed_steps"][0]["name"], "Run Tests")

    def test_attempt_beyond_the_runs_attempts_is_refused(self, mock_gh, mock_repo):
        mock_gh.side_effect = [_RUN]
        result = server.github_workflow_run_status(run_id=101, attempt=3)
        self.assertFalse(result["ok"])
        self.assertIn("attempt 3 does not exist", result["error"])
        self.assertEqual(result["attempts"], 2)
        self.assertEqual(mock_gh.call_count, 1)

    def test_attempt_github_cannot_find_propagates_error(self, mock_gh, mock_repo):
        mock_gh.side_effect = [_RUN, {"ok": False, "error": "GitHub returned HTTP 404"}]
        result = server.github_workflow_run_status(run_id=101, attempt=1)
        self.assertFalse(result["ok"])
        self.assertIn("404", result["error"])

    def test_negative_attempt_is_refused(self, mock_gh, mock_repo):
        result = server.github_workflow_run_status(run_id=101, attempt=-1)
        self.assertFalse(result["ok"])
        self.assertIn("attempt", result["error"])
        mock_gh.assert_not_called()


if __name__ == "__main__":
    unittest.main()
