"""Tests for the ``merge_readiness`` field of ``github_pr_labels`` and
``github_pr_check_status``.

The rule they pin: a draft plan PR whose CI passed is never
``ready_to_merge`` (it is ``plan_awaiting_launch``), and a PR that is not a
draft is ``ready_to_merge`` only with CI passed on its head commit and no
unresolved review thread on it or any companion PR.
"""

import os
import sys
import unittest
from unittest.mock import patch

_MANAGER_DIR = os.path.dirname(os.path.abspath(__file__))
if _MANAGER_DIR not in sys.path:
    sys.path.insert(0, _MANAGER_DIR)

from manager_test_support import (  # noqa: E402
    server, _grant_all_scopes, _no_review_threads, _review_threads,
)
import merge_readiness  # noqa: E402

READY = "ci: ready for review"


def pull(draft=False, labels=(), state="open", number=42, sha="abc123",
         ref="project/plan-x"):
    """A GitHub PR payload."""
    return {"number": number, "draft": draft, "state": state,
            "labels": [{"name": name} for name in labels],
            "head": {"sha": sha, "ref": ref}, "base": {"ref": "master"}}


def runs(conclusion="success", status="completed", sha="abc123"):
    """A workflow-runs answer with one run on ``sha``."""
    return {"workflow_runs": [{"id": 1, "name": "CI", "status": status,
                               "conclusion": conclusion, "head_sha": sha}]}


def checks(conclusion="success", status="completed"):
    """A check-runs answer with one check run."""
    return {"check_runs": [{"id": 1, "name": "All Checks", "status": status,
                            "conclusion": conclusion}]}


class DeriveTest(unittest.TestCase):
    """The rule itself, over facts already read."""

    def readiness(self, pr, ci="success", unresolved=0, companions=()):
        return merge_readiness.derive(pr, ci, unresolved, list(companions))

    def test_a_draft_plan_with_passing_ci_is_never_ready_to_merge(self):
        for labels in ((), (READY,), ("ci: ready to launch",),
                       ("ci: awaiting approval",)):
            result = self.readiness(pull(draft=True, labels=labels))
            self.assertEqual(result["merge_readiness"],
                             merge_readiness.PLAN_AWAITING_LAUNCH, labels)
            self.assertTrue(result["merge_blockers"])

    def test_passing_ci_and_no_threads_is_ready_to_merge(self):
        result = self.readiness(pull(labels=(READY,)))
        self.assertEqual(result, {"merge_readiness": merge_readiness.READY_TO_MERGE,
                                  "merge_blockers": []})

    def test_an_unresolved_thread_blocks_a_green_pr(self):
        result = self.readiness(pull(labels=(READY,)), unresolved=1)
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)
        self.assertIn("1 unresolved review thread(s) on this PR",
                      result["merge_blockers"])

    def test_unreadable_threads_block(self):
        result = self.readiness(pull(labels=(READY,)), unresolved=None)
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)

    def test_failing_ci_blocks_and_pending_ci_is_in_progress(self):
        self.assertEqual(self.readiness(pull(), ci="failure")["merge_readiness"],
                         merge_readiness.BLOCKED)
        self.assertEqual(self.readiness(pull(), ci="pending")["merge_readiness"],
                         merge_readiness.CI_IN_PROGRESS)

    def test_an_in_progress_stage_label_holds_a_green_head(self):
        # The validate run passed but the labeller has the review loop or the
        # full test run still to come.
        result = self.readiness(pull(labels=("ci: auto-review",)))
        self.assertEqual(result["merge_readiness"], merge_readiness.CI_IN_PROGRESS)

    def test_needs_attention_blocks(self):
        result = self.readiness(pull(labels=("ci: needs attention",)))
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)

    def test_a_draft_label_left_on_a_pr_just_marked_ready_is_not_ready(self):
        result = self.readiness(pull(labels=("ci: ready to launch",)))
        self.assertEqual(result["merge_readiness"], merge_readiness.CI_IN_PROGRESS)

    def test_implementing_is_implementation_in_progress(self):
        for draft in (False, True):
            result = self.readiness(pull(draft=draft, labels=("ci: implementing",)))
            self.assertEqual(result["merge_readiness"],
                             merge_readiness.IMPLEMENTATION_IN_PROGRESS)

    def test_a_merge_conflict_blocks(self):
        result = self.readiness(dict(pull(), mergeable_state="dirty"))
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)

    def test_stalled_beside_a_green_stage_blocks(self):
        result = self.readiness(pull(labels=(READY, "ci: stalled")))
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)
        self.assertIn("the labeller reports 'ci: stalled'",
                      result["merge_blockers"])

    def test_unknown_mergeability_is_never_ready(self):
        for unknown in ({"mergeable_state": "unknown"}, {"mergeable": None},
                        {"mergeable": None, "mergeable_state": "unknown"}):
            result = self.readiness(dict(pull(labels=(READY,)), **unknown))
            self.assertEqual(result["merge_readiness"],
                             merge_readiness.CI_IN_PROGRESS, unknown)
            self.assertEqual(len(result["merge_blockers"]), 1, unknown)

    def test_unknown_mergeability_does_not_hide_a_blocker(self):
        result = self.readiness(dict(pull(), mergeable=None), ci="failure")
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)

    def test_computed_clean_mergeability_is_ready(self):
        result = self.readiness(dict(pull(labels=(READY,)), mergeable=True,
                                     mergeable_state="clean"))
        self.assertEqual(result["merge_readiness"], merge_readiness.READY_TO_MERGE)

    def test_merged_and_closed(self):
        self.assertEqual(
            self.readiness(dict(pull(state="closed"),
                                merged_at="2026-12-01T00:00:00Z"))["merge_readiness"],
            merge_readiness.MERGED)
        self.assertEqual(self.readiness(pull(state="closed"))["merge_readiness"],
                         merge_readiness.CLOSED)

    def test_a_companion_draft_or_thread_blocks_the_pair(self):
        clean = {"repo": "o/dep", "number": 3, "draft": False,
                 "ci_status": "success", "unresolved": 0}
        self.assertEqual(self.readiness(pull(), companions=[clean])["merge_readiness"],
                         merge_readiness.READY_TO_MERGE)
        for change in ({"draft": True}, {"unresolved": 2},
                       {"ci_status": "failure"}, {"error": "HTTP 403"}):
            result = self.readiness(pull(), companions=[dict(clean, **change)])
            self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED,
                             change)

    def test_unresolved_thread_count_counts_only_unresolved(self):
        with patch.object(server, "_github_graphql_request",
                          return_value=_review_threads(True, False, False)):
            self.assertEqual(
                merge_readiness.unresolved_thread_count("o", "r", 1), 2)
        with patch.object(server, "_github_graphql_request",
                          return_value={"errors": [{"message": "nope"}]}):
            self.assertIsNone(merge_readiness.unresolved_thread_count("o", "r", 1))


@patch.object(server, "_resolve_github_repo",
              return_value=("owner", "repo", "project/plan-x", None))
class ToolReadinessTest(unittest.TestCase):
    """Both tools return the derived field."""

    def setUp(self):
        _grant_all_scopes()
        _no_review_threads(self)

    @patch.object(server, "_github_request")
    def test_a_green_draft_plan_is_awaiting_launch_in_both_tools(self, mock_gh, _):
        draft = pull(draft=True, labels=("ci: ready to launch",))
        mock_gh.side_effect = [draft]
        labels = server.github_pr_labels(pr_number=42)
        self.assertEqual(labels["merge_readiness"],
                         merge_readiness.PLAN_AWAITING_LAUNCH)
        mock_gh.side_effect = [draft, runs(), checks()]
        status = server.github_pr_check_status(pr_number=42)
        self.assertEqual(status["overall_status"], "success")
        self.assertEqual(status["merge_readiness"],
                         merge_readiness.PLAN_AWAITING_LAUNCH)

    @patch.object(server, "_github_request")
    def test_a_green_pr_with_an_unresolved_thread_is_blocked(self, mock_gh, _):
        mock_gh.side_effect = [pull(labels=(READY,)), runs(), checks()]
        with patch.object(server, "_github_graphql_request",
                          return_value=_review_threads(False)):
            result = server.github_pr_labels(pr_number=42)
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)
        self.assertEqual(result["unresolved_threads"], 1)

    @patch.object(server, "_github_request")
    def test_a_green_pr_with_no_threads_is_ready_to_merge(self, mock_gh, _):
        mock_gh.side_effect = [pull(labels=(READY,)), runs(), checks()]
        result = server.github_pr_check_status(pr_number=42)
        self.assertEqual(result["merge_readiness"], merge_readiness.READY_TO_MERGE)
        self.assertEqual(result["merge_blockers"], [])

    @patch.object(server, "_github_request")
    def test_a_companion_draft_blocks_the_primary(self, mock_gh, _):
        companion = pull(draft=True, number=5, sha="def456")
        mock_gh.side_effect = [pull(labels=(READY,)), runs(), checks(),
                               companion, runs(sha="def456"), checks()]
        found = [{"repo": "owner/dep", "found": True, "number": 5}]
        with patch.object(merge_readiness.companion_prs, "companion_repos",
                          return_value=[("owner", "dep")]), \
                patch.object(merge_readiness.companion_prs, "find_prs",
                             return_value=found):
            result = server.github_pr_check_status(pr_number=42)
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)
        self.assertIn("companion PR owner/dep#5 is a draft", result["merge_blockers"])
        self.assertEqual(result["companion_prs"][0]["draft"], True)


if __name__ == "__main__":
    unittest.main()
