"""Tests for the open-PR label fields the workstream read tools report.

``workstream_list`` (``include_pull_request_labels``), ``workstream_get_status``
(``pull_request``) and ``workstream_context`` (``pull_request``) each expose a
branch's PR labels and the agent-dispatched subset of them, which is the signal
a caller reads before submitting new work to a branch. Kept beside
``test_workstream_tools.py``, which is near the 1600-line Python file cap.
"""

import inspect
import os
import sys
import unittest
from unittest.mock import MagicMock, patch

_MANAGER_DIR = os.path.dirname(os.path.abspath(__file__))
if _MANAGER_DIR not in sys.path:
    sys.path.insert(0, _MANAGER_DIR)

from manager_test_support import server, _grant_all_scopes  # noqa: E402
import github_api  # noqa: E402


_WS = {
    "workstreamId": "ws-test",
    "repoUrl": "git@github.com:org/repo.git",
    "defaultBranch": "feature/x",
}


def _open_pr(labels, draft=False, number=7):
    """A ``_find_open_pr_by_branch`` result for an open PR carrying ``labels``."""
    return {"ok": True, "found": True, "pr": {
        "number": number,
        "html_url": f"https://github.com/org/repo/pull/{number}",
        "state": "open",
        "draft": draft,
        "labels": [{"name": name} for name in labels],
    }}


def _stats_get(path, *args, **kwargs):
    """A ``_controller_get`` answering the job reads empty and stats otherwise."""
    return [] if "/jobs/" in path else {"thisWeek": {}, "lastWeek": {}}


class TestWorkstreamListPullRequestLabels(unittest.TestCase):
    """Client-side open-PR label enrichment of workstream_list entries."""

    def setUp(self):
        _grant_all_scopes()

    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    def test_labels_attached_when_flag_set(self, mock_get, mock_pr):
        mock_get.return_value = [dict(_WS, workstreamId="ws-1")]
        mock_pr.return_value = _open_pr(["ci: auto-fix", "ci: validating"])
        result = server.workstream_list(include_pull_request_labels=True)
        entry = result["workstreams"][0]
        self.assertEqual(["ci: auto-fix", "ci: validating"],
                         entry["pullRequestLabels"])
        self.assertFalse(entry["pullRequestDraft"])
        self.assertEqual(["ci: auto-fix"], entry["agentDispatchedLabels"])
        mock_pr.assert_called_once_with("org", "repo", "feature/x")

    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    def test_labels_not_attached_by_default(self, mock_get, mock_pr):
        mock_get.return_value = [dict(_WS, workstreamId="ws-1")]
        result = server.workstream_list()
        entry = result["workstreams"][0]
        self.assertNotIn("pullRequestLabels", entry)
        self.assertNotIn("agentDispatchedLabels", entry)
        mock_pr.assert_not_called()

    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_controller_get")
    def test_failed_lookup_is_isolated_to_its_entry(self, mock_get, mock_pr):
        """One entry's lookup raising leaves the next entry labelled."""
        mock_get.return_value = [
            dict(_WS, workstreamId="ws-1", defaultBranch="feature/bad"),
            dict(_WS, workstreamId="ws-2"),
        ]

        def _lookup(owner, repo, branch):
            if branch == "feature/bad":
                raise RuntimeError("GitHub down")
            return _open_pr(["ci: implementing"])
        mock_pr.side_effect = _lookup
        result = server.workstream_list(include_pull_request_labels=True)
        bad, good = result["workstreams"]
        self.assertNotIn("pullRequestLabels", bad)
        self.assertEqual(["ci: implementing"], good["agentDispatchedLabels"])

    def test_labels_flag_is_appended_after_existing_parameters(self):
        """The new flag is the last parameter, so positional callers of the
        pre-existing options (include_lifecycle, idle_days, lifecycle) keep
        their meaning."""
        names = list(inspect.signature(server.workstream_list).parameters)
        self.assertEqual("include_pull_request_labels", names[-1])
        self.assertEqual(
            ["include_pull_request_state", "include_lifecycle", "idle_days",
             "lifecycle"],
            names[names.index("include_pull_request_state"):-1])


class TestWorkstreamGetStatusPullRequest(unittest.TestCase):
    """The ``pull_request`` field of workstream_get_status."""

    def setUp(self):
        _grant_all_scopes()

    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_find_workstream", return_value=dict(_WS))
    @patch.object(server, "_controller_get", side_effect=_stats_get)
    def test_pull_request_labels_included_when_open_pr(
            self, _get, _find, mock_pr):
        mock_pr.return_value = _open_pr(
            ["ci: auto-review", "ci: validating"], draft=True)
        result = server.workstream_get_status(workstream_id="ws-test")
        pr = result["pull_request"]
        self.assertEqual(7, pr["number"])
        self.assertEqual("https://github.com/org/repo/pull/7", pr["url"])
        self.assertTrue(pr["draft"])
        self.assertEqual(["ci: auto-review", "ci: validating"], pr["labels"])
        self.assertEqual(["ci: auto-review"], pr["agent_dispatched_labels"])
        mock_pr.assert_called_once_with("org", "repo", "feature/x")

    @patch.object(server, "_find_open_pr_by_branch",
                  return_value={"ok": True, "found": False})
    @patch.object(server, "_find_workstream", return_value=dict(_WS))
    @patch.object(server, "_controller_get", side_effect=_stats_get)
    def test_pull_request_omitted_when_no_open_pr(self, _get, _find, _pr):
        result = server.workstream_get_status(workstream_id="ws-test")
        self.assertNotIn("pull_request", result)

    @patch.object(server, "_find_open_pr_by_branch",
                  side_effect=RuntimeError("GitHub down"))
    @patch.object(server, "_find_workstream", return_value=dict(_WS))
    @patch.object(server, "_controller_get", side_effect=_stats_get)
    def test_pull_request_omitted_when_lookup_fails(self, _get, _find, _pr):
        result = server.workstream_get_status(workstream_id="ws-test")
        self.assertNotIn("pull_request", result)
        self.assertIn("thisWeek", result)

    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_find_workstream", return_value=dict(_WS))
    @patch.object(server, "_controller_get",
                  return_value={"thisWeek": {}, "lastWeek": {}})
    def test_pull_request_labels_skipped_without_active_jobs_flag(
            self, _get, mock_find, mock_pr):
        # The PR read is gated behind include_active_jobs, like the job reads.
        server.workstream_get_status(
            workstream_id="ws-test", include_active_jobs=False)
        mock_pr.assert_not_called()
        mock_find.assert_not_called()

    @patch.object(github_api, "_detect_local_github_repo",
                  return_value=("local-org", "local-repo", "main"))
    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_find_workstream",
                  return_value={"workstreamId": "ws-test",
                                "defaultBranch": "feature/x"})
    @patch.object(server, "_controller_get", side_effect=_stats_get)
    def test_repo_less_workstream_never_reads_local_checkout(
            self, _get, _find, mock_pr, _local):
        """A workstream naming no repository reports no PR; the server's own
        checkout is never substituted for it."""
        mock_pr.return_value = _open_pr(["ci: auto-fix"])
        result = server.workstream_get_status(workstream_id="ws-test")
        self.assertNotIn("pull_request", result)
        mock_pr.assert_not_called()

    @patch.object(server, "_find_open_pr_by_branch")
    @patch.object(server, "_find_workstream", return_value=None)
    @patch.object(server, "_controller_get", side_effect=_stats_get)
    def test_unresolvable_workstream_reports_no_pull_request(
            self, _get, _find, mock_pr):
        result = server.workstream_get_status(workstream_id="ws-test")
        self.assertNotIn("pull_request", result)
        mock_pr.assert_not_called()


class TestWorkstreamContextPullRequestLabels(unittest.TestCase):
    """Label fields of the ``pull_request`` in workstream_context."""

    def setUp(self):
        _grant_all_scopes()

    def _context(self, raw_pr):
        """Run workstream_context with ``raw_pr`` as the branch's latest PR."""
        client = MagicMock()
        client.search_by_branch.return_value = []
        with patch.object(server, "_get_memory_client", return_value=client), \
                patch.object(server, "_github_request",
                             return_value={"ok": False, "error": "off"}), \
                patch.object(server, "_find_recent_pr_by_branch",
                             return_value={"ok": True, "found": True,
                                           "pr": raw_pr}):
            return server.workstream_context(
                repo_url="https://github.com/org/repo",
                branch="feature/x",
                include_commits=False,
            )

    def test_open_pr_reports_labels_draft_and_agent_subset(self):
        result = self._context({
            "number": 42,
            "html_url": "https://github.com/org/repo/pull/42",
            "state": "open",
            "draft": True,
            "labels": [{"name": "ci: implementing"},
                       {"name": "ci: ready for review"}],
        })
        pr = result["pull_request"]
        self.assertTrue(pr["draft"])
        self.assertEqual(["ci: implementing", "ci: ready for review"],
                         pr["labels"])
        self.assertEqual(["ci: implementing"], pr["agent_dispatched_labels"])

    def test_closed_pr_keeps_labels_but_reports_no_agent_subset(self):
        """A closed or merged PR's agent labels are historical: they stay in
        ``labels`` but do not claim an agent is working the branch."""
        result = self._context({
            "number": 42,
            "html_url": "https://github.com/org/repo/pull/42",
            "state": "closed",
            "merged_at": "2026-01-09T00:00:00Z",
            "draft": False,
            "labels": [{"name": "ci: auto-review"}, {"name": "ci: auto-fix"}],
        })
        pr = result["pull_request"]
        self.assertEqual("closed", pr["state"])
        self.assertEqual(["ci: auto-review", "ci: auto-fix"], pr["labels"])
        self.assertEqual([], pr["agent_dispatched_labels"])


if __name__ == "__main__":
    unittest.main()
