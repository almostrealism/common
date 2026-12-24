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
import github_check_status  # noqa: E402
import merge_readiness  # noqa: E402

READY = "ci: ready for review"


def pull(draft=False, labels=(), state="open", number=42, sha="abc123",
         ref="project/plan-x", mergeable_state="clean"):
    """A GitHub PR detail payload, mergeable cleanly unless told otherwise."""
    return {"number": number, "draft": draft, "state": state,
            "labels": [{"name": name} for name in labels],
            "mergeable": True, "mergeable_state": mergeable_state,
            "head": {"sha": sha, "ref": ref}, "base": {"ref": "master"}}


def listed(pr):
    """``pr`` as a pull-request listing entry: no mergeability fields."""
    return {key: value for key, value in pr.items()
            if key not in ("mergeable", "mergeable_state")}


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

    def test_an_owner_action_hold_blocks(self):
        result = self.readiness(pull(labels=("ci: owner action",)))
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
        self.assertIn("the labeller reports 'ci: stalled' on this PR",
                      result["merge_blockers"])

    def test_an_unknown_stage_label_beside_a_green_stage_blocks(self):
        for labels in ((READY, "ci: queued"), ("ci: queued",)):
            result = self.readiness(pull(labels=labels))
            self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED,
                             labels)
            self.assertTrue(any("'ci: queued'" in reason
                                for reason in result["merge_blockers"]), labels)

    def test_a_label_outside_the_labeller_vocabulary_is_ignored(self):
        result = self.readiness(pull(labels=(READY, "enhancement")))
        self.assertEqual(result["merge_readiness"], merge_readiness.READY_TO_MERGE)

    def test_unknown_mergeability_is_never_ready(self):
        for unknown in ({"mergeable": True, "mergeable_state": "unknown"},
                        {"mergeable": None, "mergeable_state": "clean"},
                        {"mergeable": None, "mergeable_state": "unknown"}):
            result = self.readiness(dict(pull(labels=(READY,)), **unknown))
            self.assertEqual(result["merge_readiness"],
                             merge_readiness.CI_IN_PROGRESS, unknown)
            self.assertEqual(len(result["merge_blockers"]), 1, unknown)

    def test_invalid_mergeability_field_types_are_never_ready(self):
        for invalid in ({"mergeable": True, "mergeable_state": None},
                        {"mergeable": True, "mergeable_state": 5},
                        {"mergeable": "true", "mergeable_state": "clean"}):
            result = self.readiness(dict(pull(labels=(READY,)), **invalid))
            self.assertEqual(result["merge_readiness"],
                             merge_readiness.CI_IN_PROGRESS, invalid)
            self.assertEqual(result["merge_blockers"], [
                "GitHub has not reported whether this PR merges cleanly"],
                invalid)

    def test_unknown_mergeability_does_not_hide_a_blocker(self):
        result = self.readiness(dict(pull(), mergeable=None), ci="failure")
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)

    def test_computed_clean_mergeability_is_ready(self):
        result = self.readiness(dict(pull(labels=(READY,)), mergeable=True,
                                     mergeable_state="clean"))
        self.assertEqual(result["merge_readiness"], merge_readiness.READY_TO_MERGE)

    def test_a_branch_protection_block_is_never_ready(self):
        result = self.readiness(pull(labels=(READY,), mergeable_state="blocked"))
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)
        self.assertEqual(result["merge_blockers"], [
            "GitHub reports this PR blocked from merging by an unmet "
            "branch-protection requirement"])

    def test_a_draft_mergeable_state_is_never_ready(self):
        result = self.readiness(pull(labels=(READY,), mergeable_state="draft"))
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)
        self.assertEqual(result["merge_blockers"], [
            "GitHub reports this PR as a draft (mergeable_state 'draft') "
            "although its draft flag does not"])
        result = self.readiness(pull(draft=True, mergeable_state="draft"))
        self.assertEqual(result["merge_readiness"],
                         merge_readiness.PLAN_AWAITING_LAUNCH)
        companion = {"repo": "o/dep", "number": 3, "draft": True, "labels": [READY],
                     "mergeable": True, "mergeable_state": "draft",
                     "ci_status": "success", "unresolved": 0}
        result = self.readiness(pull(labels=(READY,)), companions=[companion])
        self.assertEqual(result["merge_blockers"],
                         ["companion PR o/dep#3 is a draft"])

    def test_a_listing_payload_without_mergeability_is_never_ready(self):
        result = self.readiness(listed(pull(labels=(READY,))))
        self.assertEqual(result["merge_readiness"], merge_readiness.CI_IN_PROGRESS)
        self.assertEqual(result["merge_blockers"], [
            "GitHub has not reported whether this PR merges cleanly"])

    def test_an_unreadable_state_is_never_ready(self):
        for state in (None, "", "OPEN", 1, ["open"], "merged"):
            result = self.readiness(pull(labels=(READY,), state=state))
            self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED,
                             state)
            self.assertEqual(result["merge_blockers"], [
                f"GitHub did not report whether this PR is open (state "
                f"{state!r}), so it cannot be confirmed ready to merge"], state)
        payload = pull(labels=(READY,))
        del payload["state"]
        self.assertEqual(self.readiness(payload)["merge_readiness"],
                         merge_readiness.BLOCKED)

    def test_only_closed_state_is_closed(self):
        result = self.readiness(pull(state="closed"))
        self.assertEqual(result, {"merge_readiness": merge_readiness.CLOSED,
                                  "merge_blockers": ["the pull request is closed"]})

    def test_unreadable_labels_block_a_green_pr(self):
        for labels in ("ci: needs attention", {"name": "ci: needs attention"},
                       ["ci: needs attention"], [{"name": None}], [{}],
                       [{"name": ""}], None):
            payload = dict(pull(), labels=labels)
            result = self.readiness(payload)
            self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED,
                             labels)
            self.assertEqual(result["merge_blockers"], [
                "the labels of this PR could not be read, so the labeller's "
                "stage cannot be confirmed"], labels)
        payload = pull(labels=(READY,))
        del payload["labels"]
        self.assertEqual(self.readiness(payload)["merge_readiness"],
                         merge_readiness.BLOCKED)

    def test_unreadable_labels_still_show_a_draft_plan(self):
        result = self.readiness(dict(pull(draft=True), labels="oops"))
        self.assertEqual(result["merge_readiness"],
                         merge_readiness.PLAN_AWAITING_LAUNCH)

    def test_unreadable_companion_labels_block(self):
        clean = {"repo": "o/dep", "number": 3, "draft": False,
                 "mergeable": True, "mergeable_state": "clean",
                 "ci_status": "success", "unresolved": 0}
        for labels in (None, "ci: stalled", [None], [""], [{"name": "x"}]):
            result = self.readiness(pull(labels=(READY,)),
                                    companions=[dict(clean, labels=labels)])
            self.assertEqual(result["merge_blockers"], [
                "the labels of companion PR o/dep#3 could not be read, so the "
                "labeller's stage cannot be confirmed"], labels)
        result = self.readiness(pull(labels=(READY,)),
                                companions=[dict(clean, labels=[READY])])
        self.assertEqual(result["merge_readiness"], merge_readiness.READY_TO_MERGE)

    def test_label_names_reads_only_well_formed_labels(self):
        self.assertEqual(merge_readiness.label_names(
            {"labels": [{"name": "a"}, {"name": "b", "color": "fff"}]}),
            ["a", "b"])
        self.assertEqual(merge_readiness.label_names({"labels": []}), [])
        for labels in (None, "a", {"name": "a"}, [{"name": "a"}, "b"],
                       [{"name": 1}], [{"name": ""}]):
            self.assertIsNone(merge_readiness.label_names({"labels": labels}),
                              labels)
        self.assertIsNone(merge_readiness.label_names({}))

    def test_an_unrecognised_mergeable_state_is_never_ready(self):
        for state in ("", "weird", "CLEAN", " clean"):
            result = self.readiness(pull(labels=(READY,), mergeable_state=state))
            self.assertEqual(result["merge_readiness"],
                             merge_readiness.CI_IN_PROGRESS, state)
            self.assertEqual(result["merge_blockers"], [
                "GitHub has not reported whether this PR merges cleanly"], state)
        for state in sorted(merge_readiness.MERGEABLE_STATES - {"unknown"}):
            self.assertFalse(merge_readiness.mergeability_unknown(
                pull(mergeable_state=state)), state)

    def test_a_missing_or_malformed_draft_flag_is_never_ready(self):
        clean = {"repo": "o/dep", "number": 3, "draft": False, "labels": [READY],
                 "mergeable": True, "mergeable_state": "clean",
                 "ci_status": "success", "unresolved": 0}
        for draft in (None, "false", 0):
            payload = pull(labels=(READY,))
            if draft is None:
                del payload["draft"]
            else:
                payload["draft"] = draft
            result = self.readiness(payload)
            self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED, draft)
            self.assertEqual(result["merge_blockers"], [
                "GitHub did not report whether this PR is a draft, so it cannot "
                "be confirmed ready for review"], draft)
            companion = dict(clean, draft=draft)
            paired = self.readiness(pull(labels=(READY,)), companions=[companion])
            self.assertEqual(paired["merge_readiness"], merge_readiness.BLOCKED, draft)
            self.assertEqual(paired["merge_blockers"], [
                "GitHub did not report whether companion PR o/dep#3 is a draft, "
                "so it cannot be confirmed ready for review"], draft)

    def test_a_payload_missing_one_mergeability_field_is_never_ready(self):
        for missing in ("mergeable", "mergeable_state"):
            payload = pull(labels=(READY,))
            del payload[missing]
            result = self.readiness(payload)
            self.assertEqual(result["merge_readiness"],
                             merge_readiness.CI_IN_PROGRESS, missing)
            self.assertEqual(result["merge_blockers"], [
                "GitHub has not reported whether this PR merges cleanly"], missing)

    def test_an_explicitly_unmergeable_pr_blocks(self):
        for state in ("clean", "behind", "unstable", "has_hooks"):
            result = self.readiness(pull(labels=(READY,), mergeable_state=state)
                                    | {"mergeable": False})
            self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED,
                             state)
            self.assertEqual(result["merge_blockers"], [
                f"GitHub reports this PR cannot be merged (mergeable_state "
                f"'{state}')"], state)

    def test_an_unstable_but_mergeable_pr_blocks(self):
        result = self.readiness(pull(labels=(READY,), mergeable_state="unstable"))
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)
        self.assertEqual(result["merge_blockers"], [
            "GitHub reports a failing or pending commit status on this PR "
            "(mergeable_state 'unstable')"])
        companion = {"repo": "o/dep", "number": 3, "draft": False, "labels": [READY],
                     "mergeable": True, "mergeable_state": "unstable",
                     "ci_status": "success", "unresolved": 0}
        paired = self.readiness(pull(labels=(READY,)), companions=[companion])
        self.assertEqual(paired["merge_readiness"], merge_readiness.BLOCKED)
        self.assertIn("GitHub reports a failing or pending commit status on "
                      "companion PR o/dep#3 (mergeable_state 'unstable')",
                      paired["merge_blockers"])

    def test_specific_mergeability_reasons_win_over_mergeable_false(self):
        dirty = self.readiness(pull(labels=(READY,), mergeable_state="dirty")
                               | {"mergeable": False})
        self.assertEqual(dirty["merge_blockers"], [
            "merge conflict between this PR and its base branch"])
        unknown = self.readiness(pull(labels=(READY,), mergeable_state="unknown")
                                 | {"mergeable": False})
        self.assertEqual(unknown["merge_readiness"], merge_readiness.CI_IN_PROGRESS)

    def test_an_unmergeable_companion_blocks_the_pair(self):
        companion = {"repo": "o/dep", "number": 3, "draft": False, "labels": [READY],
                     "mergeable": False, "mergeable_state": "clean",
                     "ci_status": "success", "unresolved": 0}
        result = self.readiness(pull(), companions=[companion])
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)
        self.assertIn("GitHub reports companion PR o/dep#3 cannot be merged "
                      "(mergeable_state 'clean')", result["merge_blockers"])

    def test_a_partly_read_head_fails_closed(self):
        result = self.readiness(pull(labels=(READY,)), ci=merge_readiness.INCOMPLETE)
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)
        self.assertIn("partly read", result["merge_blockers"][0])

    def test_head_ci_status_reads_partial_errors(self):
        status = merge_readiness.head_ci_status
        self.assertEqual(status({"overall_status": "success", "errors": {}}),
                         "success")
        for overall in ("success", "pending", "no_runs", "unknown"):
            self.assertEqual(status({"overall_status": overall,
                                     "errors": {"check_runs_error": {}}}),
                             merge_readiness.INCOMPLETE, overall)
        self.assertEqual(status({"overall_status": "failure",
                                 "errors": {"check_runs_error": {}}}), "failure")

    def test_merged_and_closed(self):
        self.assertEqual(
            self.readiness(dict(pull(state="closed"),
                                merged_at="2026-12-01T00:00:00Z"))["merge_readiness"],
            merge_readiness.MERGED)
        self.assertEqual(self.readiness(pull(state="closed"))["merge_readiness"],
                         merge_readiness.CLOSED)

    def test_a_companion_draft_or_thread_blocks_the_pair(self):
        clean = {"repo": "o/dep", "number": 3, "draft": False, "labels": [READY],
                 "mergeable": True, "mergeable_state": "clean",
                 "ci_status": "success", "unresolved": 0}
        ready = pull(labels=(READY,))
        self.assertEqual(self.readiness(ready, companions=[clean])["merge_readiness"],
                         merge_readiness.READY_TO_MERGE)
        for change in ({"draft": True}, {"unresolved": 2},
                       {"ci_status": "failure"}, {"error": "HTTP 403"}):
            result = self.readiness(ready, companions=[dict(clean, **change)])
            self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED,
                             change)

    def test_a_companion_stage_or_mergeability_holds_the_pair(self):
        clean = {"repo": "o/dep", "number": 3, "draft": False, "labels": [READY],
                 "mergeable": True, "mergeable_state": "clean",
                 "ci_status": "success", "unresolved": 0}
        cases = (({"labels": ["ci: stalled"]}, merge_readiness.BLOCKED),
                 ({"labels": ["ci: needs attention"]}, merge_readiness.BLOCKED),
                 ({"mergeable_state": "dirty"}, merge_readiness.BLOCKED),
                 ({"mergeable_state": "blocked"}, merge_readiness.BLOCKED),
                 ({"ci_status": merge_readiness.INCOMPLETE},
                  merge_readiness.BLOCKED),
                 ({"labels": ["ci: implementing"]},
                  merge_readiness.CI_IN_PROGRESS),
                 ({"labels": ["ci: auto-review"]},
                  merge_readiness.CI_IN_PROGRESS),
                 ({"mergeable": None, "mergeable_state": "unknown"},
                  merge_readiness.CI_IN_PROGRESS))
        for change, expected in cases:
            result = self.readiness(pull(labels=(READY,)),
                                    companions=[dict(clean, **change)])
            self.assertEqual(result["merge_readiness"], expected, change)
            self.assertTrue(any("companion PR o/dep#3" in reason
                                for reason in result["merge_blockers"]), change)

    def test_no_stage_label_is_never_ready(self):
        """The labeller gives every open PR a ``ci:`` stage, so a green PR whose
        labels carry none (empty, or only labels of other owners) has not been
        reported on yet: it waits rather than reading as ready to merge."""
        reason = ("the labeller has not reported a stage on this PR "
                  "(no 'ci: ...' label)")
        for labels in ((), ("enhancement",), ("bug", "cistern")):
            result = self.readiness(pull(labels=labels))
            self.assertEqual(result, {
                "merge_readiness": merge_readiness.CI_IN_PROGRESS,
                "merge_blockers": [reason]}, labels)
        blocked = self.readiness(pull(), unresolved=1)
        self.assertEqual(blocked["merge_readiness"], merge_readiness.BLOCKED)
        self.assertEqual(blocked["merge_blockers"][-1], reason)

    def test_a_companion_without_a_stage_label_holds_the_pair(self):
        companion = {"repo": "o/dep", "number": 3, "draft": False, "labels": [],
                     "mergeable": True, "mergeable_state": "clean",
                     "ci_status": "success", "unresolved": 0}
        result = self.readiness(pull(labels=(READY,)), companions=[companion])
        self.assertEqual(result, {
            "merge_readiness": merge_readiness.CI_IN_PROGRESS,
            "merge_blockers": ["the labeller has not reported a stage on "
                               "companion PR o/dep#3 (no 'ci: ...' label)"]})

    def test_unresolved_thread_count_counts_only_unresolved(self):
        with patch.object(server, "_github_graphql_request",
                          return_value=_review_threads(True, False, False)):
            self.assertEqual(
                merge_readiness.unresolved_thread_count("o", "r", 1), 2)
        with patch.object(server, "_github_graphql_request",
                          return_value={"errors": [{"message": "nope"}]}):
            self.assertIsNone(merge_readiness.unresolved_thread_count("o", "r", 1))

    def test_an_incomplete_review_thread_page_is_unreadable(self):
        page = {"hasNextPage": False, "endCursor": None}
        incomplete = [
            {},
            {"nodes": [{"isResolved": False}]},
            {"pageInfo": page},
            {"pageInfo": {}, "nodes": []},
            {"pageInfo": page, "nodes": [{}]},
            {"pageInfo": page, "nodes": [{"isResolved": None}]},
            {"pageInfo": {"hasNextPage": True, "endCursor": None}, "nodes": []},
            {"pageInfo": {"hasNextPage": True, "endCursor": ""}, "nodes": []},
        ]
        for threads in incomplete:
            answer = {"data": {"repository": {"pullRequest": {
                "reviewThreads": threads}}}}
            with patch.object(server, "_github_graphql_request",
                              return_value=answer):
                self.assertIsNone(
                    merge_readiness.unresolved_thread_count("o", "r", 1), threads)
        missing = {"data": {"repository": {"pullRequest": {}}}}
        with patch.object(server, "_github_graphql_request", return_value=missing):
            self.assertIsNone(merge_readiness.unresolved_thread_count("o", "r", 1))

    def test_a_malformed_repository_is_unreadable_rather_than_raising(self):
        for repository in (None, [], ["x"], "repo", 7, True):
            answer = {"data": {"repository": repository}}
            with patch.object(server, "_github_graphql_request",
                              return_value=answer):
                self.assertIsNone(
                    merge_readiness.unresolved_thread_count("o", "r", 1),
                    repository)

    def test_a_non_string_cursor_is_unreadable_rather_than_followed(self):
        for cursor in (["c1"], {"c": 1}, 5, True):
            answer = {"data": {"repository": {"pullRequest": {"reviewThreads": {
                "pageInfo": {"hasNextPage": True, "endCursor": cursor},
                "nodes": [{"isResolved": False}]}}}}}
            with patch.object(server, "_github_graphql_request",
                              return_value=answer) as gql:
                self.assertIsNone(
                    merge_readiness.unresolved_thread_count("o", "r", 1), cursor)
            self.assertEqual(gql.call_count, 1, cursor)

    def test_review_threads_are_counted_across_pages(self):
        def page(cursor, has_next, *resolved):
            return {"data": {"repository": {"pullRequest": {"reviewThreads": {
                "pageInfo": {"hasNextPage": has_next, "endCursor": cursor},
                "nodes": [{"isResolved": flag} for flag in resolved]}}}}}
        with patch.object(server, "_github_graphql_request", side_effect=[
                page("c1", True, False, True), page("c2", False, False)]) as gql:
            self.assertEqual(
                merge_readiness.unresolved_thread_count("o", "r", 1), 2)
        self.assertEqual([call.args[1]["cursor"] for call in gql.call_args_list],
                         [None, "c1"])

    def test_a_repeated_cursor_is_unreadable_rather_than_endless(self):
        same = {"data": {"repository": {"pullRequest": {"reviewThreads": {
            "pageInfo": {"hasNextPage": True, "endCursor": "c1"},
            "nodes": []}}}}}
        with patch.object(server, "_github_graphql_request",
                          side_effect=[same, same, same]) as gql:
            self.assertIsNone(merge_readiness.unresolved_thread_count("o", "r", 1))
        self.assertEqual(gql.call_count, 2)

    def test_a_cursor_cycling_back_is_unreadable_rather_than_endless(self):
        def page(cursor):
            return {"data": {"repository": {"pullRequest": {"reviewThreads": {
                "pageInfo": {"hasNextPage": True, "endCursor": cursor},
                "nodes": [{"isResolved": False}]}}}}}
        with patch.object(server, "_github_graphql_request", side_effect=[
                page("c1"), page("c2"), page("c1"), page("c2")]) as gql:
            self.assertIsNone(merge_readiness.unresolved_thread_count("o", "r", 1))
        self.assertEqual([call.args[1]["cursor"] for call in gql.call_args_list],
                         [None, "c1", "c2"])


class LatestCheckRunsTest(unittest.TestCase):
    """Superseded attempts of a check never decide the overall status."""

    @staticmethod
    def check_run(run_id, name="build", suite=7, conclusion="success"):
        return {"id": run_id, "check_suite_id": suite, "name": name,
                "status": "completed", "conclusion": conclusion}

    def test_a_passing_retry_supersedes_a_failed_attempt(self):
        failed, retried = self.check_run(5, conclusion="failure"), self.check_run(9)
        self.assertEqual(github_check_status.latest_check_runs([retried, failed]),
                         [retried])
        self.assertEqual(github_check_status.overall_status(
            [], [failed, retried], "", True, False), "success")

    def test_a_failing_retry_supersedes_a_passing_attempt(self):
        runs_ = [self.check_run(5), self.check_run(9, conclusion="failure")]
        self.assertEqual(github_check_status.overall_status(
            runs_, runs_, "", True, False), "failure")

    def test_same_named_checks_of_different_suites_both_count(self):
        runs_ = [self.check_run(5, suite=1, conclusion="failure"), self.check_run(9, suite=2)]
        self.assertEqual(github_check_status.latest_check_runs(runs_), runs_)
        self.assertEqual(github_check_status.overall_status(
            [], runs_, "", True, False), "failure")

    def test_differently_named_checks_and_unordered_runs_are_kept(self):
        unordered = dict(self.check_run(None), conclusion="failure")
        runs_ = [self.check_run(5, name="a"), self.check_run(6, name="b"), unordered,
                 dict(unordered)]
        self.assertEqual(github_check_status.latest_check_runs(runs_), runs_)
        self.assertEqual(github_check_status.latest_check_runs([]), [])

    def test_same_named_runs_without_a_suite_are_not_grouped(self):
        failed = self.check_run(5, suite=None, conclusion="failure")
        passed = self.check_run(9, suite=None)
        runs_ = [failed, passed]
        self.assertEqual(github_check_status.latest_check_runs(runs_), runs_)
        self.assertEqual(github_check_status.overall_status(
            [], runs_, "", True, False), "failure")

    def test_runs_with_malformed_names_or_suites_are_not_grouped(self):
        malformed = ({"name": ""}, {"name": None}, {"name": 5}, {"name": ["a"]},
                     {"suite": "7"}, {"suite": True}, {"suite": [7]})
        for fields in malformed:
            failed = self.check_run(5, name=fields.get("name", "build"),
                                    suite=fields.get("suite", 7),
                                    conclusion="failure")
            passed = dict(failed, id=9, conclusion="success")
            runs_ = [failed, passed]
            self.assertEqual(github_check_status.latest_check_runs(runs_), runs_,
                             fields)
            self.assertEqual(github_check_status.overall_status(
                [], runs_, "", True, False), "failure", fields)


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
        with patch.object(merge_readiness.companion_prs, "dependent_repos",
                          return_value=([("owner", "dep")], [], None)), \
                patch.object(merge_readiness.companion_prs, "find_prs",
                             return_value=found):
            result = server.github_pr_check_status(pr_number=42)
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)
        self.assertIn("companion PR owner/dep#5 is a draft", result["merge_blockers"])
        self.assertEqual(result["companion_prs"][0]["draft"], True)

    @patch.object(server, "_github_request")
    def test_a_companion_stalled_label_is_read_into_the_pair(self, mock_gh, _):
        companion = pull(number=5, sha="def456", labels=("ci: stalled",))
        mock_gh.side_effect = [pull(labels=(READY,)), runs(), checks(),
                               companion, runs(sha="def456"), checks()]
        found = [{"repo": "owner/dep", "found": True, "number": 5}]
        with patch.object(merge_readiness.companion_prs, "dependent_repos",
                          return_value=([("owner", "dep")], [], None)), \
                patch.object(merge_readiness.companion_prs, "find_prs",
                             return_value=found):
            result = server.github_pr_labels(pr_number=42)
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)
        self.assertEqual(result["companion_prs"][0]["labels"], ["ci: stalled"])
        self.assertIn("the labeller reports 'ci: stalled' on companion PR "
                      "owner/dep#5", result["merge_blockers"])

    @patch.object(server, "_github_request")
    def test_a_forbidden_check_runs_read_is_not_ready(self, mock_gh, _):
        forbidden = {"ok": False, "error": "GitHub returned HTTP 403"}
        mock_gh.side_effect = [pull(labels=(READY,)), runs(), forbidden,
                               {"total_count": 0}]
        result = server.github_pr_check_status(pr_number=42)
        self.assertEqual(result["overall_status"], "success")
        self.assertTrue(result["partial"])
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)

    @patch.object(server, "_github_request")
    def test_a_malformed_commit_status_fallback_is_no_signal(self, mock_gh, _):
        forbidden = {"ok": False, "error": "GitHub returned HTTP 403"}
        cases = (({"total_count": "1", "state": "success"}, "no valid total_count"),
                 ({"total_count": True, "state": "success"}, "no valid total_count"),
                 ({"total_count": -1, "state": "success"}, "no valid total_count"),
                 ({"state": "success"}, "no valid total_count"),
                 ({"total_count": 1, "state": "passing"}, "unknown state 'passing'"),
                 ({"total_count": 1, "state": ""}, "unknown state ''"),
                 ({"total_count": 1}, "unknown state None"),
                 ({"total_count": 1, "state": ["success"]},
                  "unknown state ['success']"),
                 ({"total_count": 1, "state": {"state": "success"}},
                  "unknown state {'state': 'success'}"))
        for status, error in cases:
            mock_gh.reset_mock()
            mock_gh.side_effect = [pull(labels=(READY,)), forbidden, forbidden, status]
            result = server.github_pr_check_status(pr_number=42)
            self.assertIn(error, result["errors"]["commit_status_error"]["error"],
                          status)
            self.assertEqual(result["overall_status"], "unknown", status)
            self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED, status)
        for status, overall in (({"total_count": 1, "state": "success"}, "success"),
                                ({"total_count": 0, "state": "pending"}, "unknown")):
            mock_gh.reset_mock()
            mock_gh.side_effect = [pull(labels=(READY,)), forbidden, forbidden, status]
            result = server.github_pr_check_status(pr_number=42)
            self.assertNotIn("commit_status_error", result["errors"], status)
            self.assertEqual(result["overall_status"], overall, status)

    @patch.object(server, "_github_request")
    def test_a_branch_lookup_reads_the_detail_mergeability(self, mock_gh, _):
        conflicted = pull(labels=(READY,), mergeable_state="dirty")
        mock_gh.side_effect = [[listed(conflicted)], conflicted, runs(), checks()]
        result = server.github_pr_check_status()
        self.assertEqual(result["pr_number"], 42)
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)
        self.assertIn("merge conflict between this PR and its base branch",
                      result["merge_blockers"])
        mock_gh.side_effect = [[listed(pull(labels=(READY,)))],
                               pull(labels=(READY,)), runs(), checks()]
        self.assertEqual(server.github_pr_labels()["merge_readiness"],
                         merge_readiness.READY_TO_MERGE)

    @patch.object(server, "_github_request")
    def test_a_failing_check_on_a_later_page_blocks(self, mock_gh, _):
        first = {"total_count": 101, "check_runs": [
            dict(checks()["check_runs"][0], id=n, name=f"shard {n}")
            for n in range(100)]}
        second = {"total_count": 101,
                  "check_runs": [dict(checks(conclusion="failure")["check_runs"][0],
                                      id=100)]}
        mock_gh.side_effect = [pull(labels=(READY,)), runs(), first, second]
        result = server.github_pr_check_status(pr_number=42)
        self.assertEqual(len(result["check_runs"]), 101)
        self.assertEqual(result["overall_status"], "failure")
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)
        paths = [call.args[1] for call in mock_gh.call_args_list]
        self.assertTrue(paths[2].endswith("check-runs?per_page=100&page=1"), paths)
        self.assertTrue(paths[3].endswith("check-runs?per_page=100&page=2"), paths)

    @patch.object(server, "_github_request")
    def test_a_rerun_that_passed_does_not_block_on_its_failed_attempt(self, mock_gh, _):
        suite = {"id": 70}
        attempts = {"check_runs": [
            dict(checks(conclusion="failure")["check_runs"][0], id=3,
                 check_suite=suite),
            dict(checks()["check_runs"][0], id=8, check_suite=suite)]}
        mock_gh.side_effect = [pull(labels=(READY,)), runs(), attempts]
        result = server.github_pr_check_status(pr_number=42)
        self.assertEqual(len(result["check_runs"]), 2)
        self.assertEqual([c["check_suite_id"] for c in result["check_runs"]],
                         [70, 70])
        self.assertEqual(result["overall_status"], "success")
        self.assertEqual(result["merge_readiness"], merge_readiness.READY_TO_MERGE)

    @patch.object(server, "_github_request")
    def test_a_check_run_listing_past_the_page_bound_is_not_ready(self, mock_gh, _):
        pages = github_check_status._MAX_PAGES
        listing = [{"total_count": 5000, "check_runs": [
            dict(checks()["check_runs"][0], id=page * 100 + n) for n in range(100)]}
            for page in range(pages)]
        mock_gh.side_effect = [pull(labels=(READY,)), runs()] + listing \
            + [{"total_count": 0}]
        result = server.github_pr_check_status(pr_number=42)
        self.assertIn("was not read in full",
                      result["errors"]["check_runs_error"]["error"])
        self.assertEqual(result["check_runs"], [])
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)

    @patch.object(server, "_github_request")
    def test_a_short_page_below_the_reported_total_is_not_ready(self, mock_gh, _):
        for short in ({"check_runs": [], "total_count": 101},
                      dict(checks(), total_count=3)):
            mock_gh.reset_mock()
            mock_gh.side_effect = [pull(labels=(READY,)), runs(), short,
                                   {"total_count": 0}]
            result = server.github_pr_check_status(pr_number=42)
            self.assertIn("check_runs_error", result["errors"], short)
            self.assertIn("ended after", result["errors"]["check_runs_error"]["error"])
            self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED, short)
            self.assertEqual(mock_gh.call_count, 4, short)

    @patch.object(server, "_github_request")
    def test_a_short_page_without_a_total_ends_the_listing(self, mock_gh, _):
        mock_gh.side_effect = [pull(labels=(READY,)), runs(), checks()]
        result = server.github_pr_check_status(pr_number=42)
        self.assertNotIn("errors", result)
        self.assertEqual(len(result["check_runs"]), 1)
        self.assertEqual(result["merge_readiness"], merge_readiness.READY_TO_MERGE)

    @patch.object(server, "_github_request")
    def test_an_unreadable_workflow_runs_answer_is_not_ready(self, mock_gh, _):
        mock_gh.side_effect = [pull(labels=(READY,)), None, checks()]
        result = server.github_pr_check_status(pr_number=42)
        self.assertEqual(result["overall_status"], "success")
        self.assertEqual(result["errors"]["workflow_runs_error"]["error"],
                         "Unexpected response listing workflow runs")
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)

    @patch.object(server, "_github_request")
    def test_a_malformed_workflow_runs_listing_is_not_ready(self, mock_gh, _):
        for malformed in ({}, {"workflow_runs": None}, {"workflow_runs": "x"},
                          {"workflow_runs": ["not a run"]}):
            mock_gh.reset_mock()
            mock_gh.side_effect = [pull(labels=(READY,)), malformed, checks()]
            result = server.github_pr_check_status(pr_number=42)
            self.assertEqual(result["workflow_runs"], [], malformed)
            self.assertEqual(result["errors"]["workflow_runs_error"]["error"],
                             "the workflow-run listing carried no workflow_runs list")
            self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED,
                             malformed)

    @patch.object(server, "_github_request")
    def test_a_failing_workflow_run_on_a_later_page_blocks(self, mock_gh, _):
        passing = runs()["workflow_runs"][0]
        first = {"total_count": 101, "workflow_runs": [
            dict(passing, id=n) for n in range(100)]}
        second = {"total_count": 101,
                  "workflow_runs": [dict(runs(conclusion="failure")["workflow_runs"][0],
                                         id=100)]}
        forbidden = {"ok": False, "error": "HTTP 403: checks"}
        mock_gh.side_effect = [pull(labels=(READY,)), first, second, forbidden,
                               {"total_count": 0}]
        result = server.github_pr_check_status(pr_number=42)
        self.assertEqual(len(result["workflow_runs"]), 101)
        self.assertEqual(result["overall_status"], "failure")
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)
        paths = [call.args[1] for call in mock_gh.call_args_list]
        self.assertTrue(paths[1].endswith(
            "actions/runs?head_sha=abc123&per_page=100&page=1"), paths)
        self.assertTrue(paths[2].endswith(
            "actions/runs?head_sha=abc123&per_page=100&page=2"), paths)

    @patch.object(server, "_github_request")
    def test_a_truncated_workflow_run_listing_is_not_ready(self, mock_gh, _):
        mock_gh.side_effect = [pull(labels=(READY,)), dict(runs(), total_count=40),
                               {"check_runs": [], "total_count": 0},
                               {"total_count": 0}]
        result = server.github_pr_check_status(pr_number=42)
        self.assertEqual(result["workflow_runs"], [])
        self.assertEqual(result["errors"]["workflow_runs_error"]["error"],
                         "the workflow-run listing ended after 1 of 40 workflow runs")
        self.assertEqual(result["overall_status"], "unknown")
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)

    def test_read_workflow_runs_reads_a_complete_listing(self, _):
        listed = [{"id": 1}, {"id": 2}]
        with patch.object(server, "_github_request",
                          return_value={"workflow_runs": listed,
                                        "total_count": 2}) as mock_gh:
            self.assertEqual(github_check_status.read_workflow_runs("o", "r", "a/b"),
                             {"workflow_runs": listed, "total_count": 2})
        mock_gh.assert_called_once_with(
            "GET", "/repos/o/r/actions/runs?head_sha=a%2Fb&per_page=100&page=1")
        failed = {"ok": False, "error": "forbidden"}
        with patch.object(server, "_github_request", return_value=failed):
            self.assertIs(github_check_status.read_workflow_runs("o", "r", "a"),
                          failed)

    @patch.object(server, "_github_request")
    def test_a_dependent_repo_the_scope_left_unread_blocks(self, mock_gh, _):
        mock_gh.side_effect = [pull(labels=(READY,)), runs(), checks()]
        with patch.object(merge_readiness.companion_prs, "dependent_repos",
                          return_value=([], [("other", "dep")], None)):
            result = server.github_pr_check_status(pr_number=42)
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)
        self.assertEqual(result["companion_prs"], [
            {"repo": "other/dep", "error": merge_readiness.UNCONFIRMED_SCOPE}])
        self.assertIn("the companion PR in other/dep could not be read: "
                      + merge_readiness.UNCONFIRMED_SCOPE, result["merge_blockers"])

    @patch.object(server, "_github_request")
    def test_an_unreadable_workstream_blocks_a_green_primary(self, mock_gh, _):
        mock_gh.side_effect = [pull(labels=(READY,)), runs(), checks()]
        with patch.object(server, "_get_token_workstream_id", return_value="ws-x"), \
                patch.object(server, "_find_workstream", return_value=None):
            result = server.github_pr_check_status(pr_number=42)
        self.assertEqual(result["overall_status"], "success")
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)
        error = ("workstream ws-x could not be read, so its dependent "
                 "repositories are unknown")
        self.assertEqual(result["companion_prs"], [
            {"repo": merge_readiness.UNREAD_DEPENDENTS, "error": error}])
        self.assertEqual(result["merge_blockers"], [
            f"the companion PR in {merge_readiness.UNREAD_DEPENDENTS} could not "
            f"be read: {error}"])

    @patch.object(server, "_github_request")
    def test_a_workstream_with_no_dependents_stays_ready(self, mock_gh, _):
        mock_gh.side_effect = [pull(labels=(READY,)), runs(), checks()]
        with patch.object(server, "_get_token_workstream_id", return_value="ws-x"), \
                patch.object(server, "_find_workstream",
                             return_value={"workstreamId": "ws-x"}):
            result = server.github_pr_check_status(pr_number=42)
        self.assertEqual(result["companion_prs"], [])
        self.assertEqual(result["merge_readiness"], merge_readiness.READY_TO_MERGE)

    @patch.object(server, "_github_request")
    def test_a_check_run_page_without_a_list_is_not_ready(self, mock_gh, _):
        for malformed in ({}, {"total_count": 1}, {"check_runs": None},
                          {"check_runs": {"id": 1}, "total_count": 1}):
            mock_gh.reset_mock()
            mock_gh.side_effect = [pull(labels=(READY,)), runs(), malformed,
                                   {"total_count": 0}]
            result = server.github_pr_check_status(pr_number=42)
            self.assertEqual(result["errors"]["check_runs_error"]["error"],
                             "the check-run listing carried no check_runs list",
                             malformed)
            self.assertEqual(result["check_runs"], [], malformed)
            self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED,
                             malformed)

    @patch.object(server, "_github_request")
    def test_a_check_run_page_holding_a_non_object_is_not_ready(self, mock_gh, _):
        for entries in (["not a run"], [checks()["check_runs"][0], None]):
            mock_gh.reset_mock()
            mock_gh.side_effect = [pull(labels=(READY,)), runs(),
                                   {"check_runs": entries, "total_count": 2},
                                   {"total_count": 0}]
            result = server.github_pr_check_status(pr_number=42)
            self.assertEqual(result["errors"]["check_runs_error"]["error"],
                             "the check-run listing carried no check_runs list",
                             entries)
            self.assertEqual(result["check_runs"], [], entries)
            self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED,
                             entries)

    @patch.object(server, "_github_request")
    def test_a_non_numeric_check_run_total_is_not_ready(self, mock_gh, _):
        for total in ("1", True, 1.0):
            mock_gh.reset_mock()
            mock_gh.side_effect = [pull(labels=(READY,)), runs(),
                                   dict(checks(), total_count=total),
                                   {"total_count": 0}]
            result = server.github_pr_check_status(pr_number=42)
            self.assertEqual(result["errors"]["check_runs_error"]["error"],
                             "the check-run listing carried no numeric total_count",
                             total)
            self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED,
                             total)

    @patch.object(server, "_github_request")
    def test_a_non_object_check_suite_is_read_as_no_suite(self, mock_gh, _):
        listing = {"check_runs": [dict(checks()["check_runs"][0],
                                       check_suite="suite")], "total_count": 1}
        mock_gh.side_effect = [pull(labels=(READY,)), runs(), listing]
        result = server.github_pr_check_status(pr_number=42)
        self.assertIsNone(result["check_runs"][0]["check_suite_id"])
        self.assertEqual(result["merge_readiness"], merge_readiness.READY_TO_MERGE)

    def test_runs_with_ids_that_cannot_be_ordered_are_not_grouped(self, _):
        failed = {"id": "7", "check_suite_id": 1, "name": "build",
                  "status": "completed", "conclusion": "failure"}
        passed = dict(failed, id=9, conclusion="success")
        flagged = dict(failed, id=True)
        self.assertEqual(github_check_status.latest_check_runs(
            [passed, failed, flagged]), [passed, failed, flagged])
        self.assertEqual(github_check_status.overall_status(
            [], [passed, failed], "", True, False), "failure")

    @patch.object(server, "_github_request")
    def test_a_negative_or_null_check_run_total_is_not_ready(self, mock_gh, _):
        first = {"total_count": 101, "check_runs": [
            dict(checks()["check_runs"][0], id=n, name=f"shard {n}")
            for n in range(100)]}
        cases = (([dict(checks(), total_count=-1)], "a negative total_count"),
                 ([first, {"total_count": None, "check_runs": []}],
                  "no numeric total_count"),
                 ([{"total_count": None, "check_runs": []}], "no numeric total_count"))
        for pages, error in cases:
            mock_gh.reset_mock()
            mock_gh.side_effect = [pull(labels=(READY,)), runs()] + pages \
                + [{"total_count": 0}]
            result = server.github_pr_check_status(pr_number=42)
            self.assertEqual(result["errors"]["check_runs_error"]["error"],
                             f"the check-run listing carried {error}", pages)
            self.assertEqual(result["check_runs"], [], pages)
            self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED, pages)

    def test_a_later_page_without_a_total_keeps_the_earlier_total(self, _):
        first = {"total_count": 101, "check_runs": [{"id": n} for n in range(100)]}
        with patch.object(server, "_github_request",
                          side_effect=[first, {"check_runs": []}]):
            self.assertEqual(github_check_status.read_check_runs("o", "r", "abc"),
                             {"ok": False, "error": "the check-run listing ended "
                                                    "after 100 of 101 check runs"})

    @patch.object(server, "_github_request")
    def test_a_check_run_without_a_readable_outcome_is_not_ready(self, mock_gh, _):
        passing = checks()["check_runs"][0]
        for malformed in ({"id": 2, "name": "b", "status": "completed"},
                          {"id": 2, "name": "b", "status": "completed",
                           "conclusion": ""},
                          {"id": 2, "name": "b", "conclusion": "success"},
                          {"id": 2, "name": "b", "status": None}):
            mock_gh.reset_mock()
            mock_gh.side_effect = [pull(labels=(READY,)), runs(),
                                   {"check_runs": [passing, malformed]},
                                   {"total_count": 0}]
            result = server.github_pr_check_status(pr_number=42)
            self.assertEqual(result["errors"]["check_runs_error"]["error"],
                             "1 check run(s) in the listing carried no readable "
                             "status or conclusion", malformed)
            self.assertEqual(result["check_runs"], [], malformed)
            self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED,
                             malformed)

    @patch.object(server, "_github_request")
    def test_a_workflow_run_without_a_readable_outcome_is_not_ready(self, mock_gh, _):
        passing = runs()["workflow_runs"][0]
        malformed = dict(passing, id=2)
        del malformed["conclusion"]
        forbidden = {"ok": False, "error": "HTTP 403: checks"}
        mock_gh.side_effect = [pull(labels=(READY,)),
                               {"workflow_runs": [passing, malformed]},
                               forbidden, {"total_count": 0}]
        result = server.github_pr_check_status(pr_number=42)
        self.assertEqual(result["workflow_runs"], [])
        self.assertEqual(result["errors"]["workflow_runs_error"]["error"],
                         "1 workflow run(s) in the listing carried no readable "
                         "status or conclusion")
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)

    def test_readable_run(self, _):
        self.assertTrue(github_check_status.readable_run(
            {"status": "completed", "conclusion": "failure"}))
        self.assertTrue(github_check_status.readable_run(
            {"status": "in_progress", "conclusion": None}))
        self.assertTrue(github_check_status.readable_run({"status": "queued"}))
        for run in ({}, {"status": ""}, {"status": 3}, {"status": "completed"},
                    {"status": "completed", "conclusion": None},
                    {"status": "completed", "conclusion": 0}):
            self.assertFalse(github_check_status.readable_run(run), run)

    def test_a_later_page_cannot_shrink_the_total(self, _):
        full = [{"id": n} for n in range(100)]
        cases = (({"total_count": 101, "check_runs": full},
                  {"total_count": 0, "check_runs": []}, 0),
                 ({"total_count": 101, "check_runs": full},
                  {"total_count": 100, "check_runs": []}, 100),
                 ({"check_runs": full}, {"total_count": 50, "check_runs": []}, 50))
        for first, second, total in cases:
            with patch.object(server, "_github_request", side_effect=[first, second]):
                self.assertEqual(
                    github_check_status.read_check_runs("o", "r", "abc"),
                    {"ok": False, "error": "the check-run listing's total_count "
                                           f"fell to {total} after 100 check runs "
                                           "were read"}, total)

    def test_a_page_listing_more_runs_than_its_total_is_not_complete(self, _):
        cases = (({"total_count": 0, "check_runs": [{"id": 1}]}, None, 0, 1),
                 ({"total_count": 1, "check_runs": [{"id": 1}, {"id": 2}]},
                  None, 1, 2),
                 ({"check_runs": [{"id": n} for n in range(100)]},
                  {"total_count": 100, "check_runs": [{"id": 100}]}, 100, 101))
        for first, second, total, read in cases:
            pages = [first] if second is None else [first, second]
            with patch.object(server, "_github_request", side_effect=pages):
                self.assertEqual(
                    github_check_status.read_check_runs("o", "r", "abc"),
                    {"ok": False, "error": "the check-run listing's total_count "
                                           f"fell to {total} after {read} check "
                                           "runs were read"}, first)

    def test_a_page_matching_its_total_is_complete(self, _):
        with patch.object(server, "_github_request",
                          return_value={"total_count": 2,
                                        "check_runs": [{"id": 1}, {"id": 2}]}):
            self.assertEqual(github_check_status.read_check_runs("o", "r", "abc"),
                             {"check_runs": [{"id": 1}, {"id": 2}],
                              "total_count": 2})

    def test_a_later_page_may_grow_the_total(self, _):
        first = {"total_count": 101, "check_runs": [{"id": n} for n in range(100)]}
        second = {"total_count": 102, "check_runs": [{"id": 100}, {"id": 101}]}
        with patch.object(server, "_github_request", side_effect=[first, second]):
            result = github_check_status.read_check_runs("o", "r", "abc")
        self.assertEqual(result["total_count"], 102)
        self.assertEqual([run["id"] for run in result["check_runs"]], list(range(102)))

    def test_a_repeated_page_cannot_fill_the_total(self, _):
        full = {"total_count": 101, "check_runs": [{"id": n} for n in range(100)]}
        one_repeat = {"total_count": 101, "check_runs": [{"id": 99}]}
        for second in (full, one_repeat):
            with patch.object(server, "_github_request",
                              side_effect=[full, second]) as mock_gh:
                self.assertEqual(
                    github_check_status.read_check_runs("o", "r", "abc"),
                    {"ok": False, "error": "page 2 of the check-run listing "
                                           "repeated check runs already read on "
                                           "an earlier page"}, second)
            self.assertEqual(mock_gh.call_count, 2)

    @patch.object(server, "_github_request")
    def test_a_repeated_check_run_page_is_not_ready(self, mock_gh, _):
        page = {"total_count": 101, "check_runs": [
            dict(checks()["check_runs"][0], id=n, name=f"shard {n}")
            for n in range(100)]}
        mock_gh.side_effect = [pull(labels=(READY,)), runs(), page, page,
                               {"total_count": 0}]
        result = server.github_pr_check_status(pr_number=42)
        self.assertEqual(result["check_runs"], [])
        self.assertIn("repeated check runs",
                      result["errors"]["check_runs_error"]["error"])
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)

    def test_a_shared_id_within_one_page_cannot_fill_the_total(self, _):
        padded = {"total_count": 101, "check_runs": [{"id": 1}] * 100}
        for first in (padded, {"total_count": 2, "check_runs": [{"id": 1}, {"id": 1}]}):
            with patch.object(server, "_github_request",
                              side_effect=[first]) as mock_gh:
                self.assertEqual(
                    github_check_status.read_check_runs("o", "r", "abc"),
                    {"ok": False, "error": "page 1 of the check-run listing "
                                           "repeated check runs within the page"})
            self.assertEqual(mock_gh.call_count, 1)

    def test_a_run_without_an_integer_id_cannot_fill_the_total(self, _):
        for bad in ({}, {"id": None}, {"id": "7"}, {"id": True}, {"id": 1.0}):
            page = {"total_count": 2, "check_runs": [{"id": 1}, bad]}
            with patch.object(server, "_github_request", side_effect=[page]):
                self.assertEqual(
                    github_check_status.read_check_runs("o", "r", "abc"),
                    {"ok": False, "error": "page 1 of the check-run listing "
                                           "carried check runs with no integer id"},
                    bad)

    def test_repeated_pages_without_ids_cannot_fill_the_total(self, _):
        no_ids = {"total_count": 200, "workflow_runs": [{} for _ in range(100)]}
        with patch.object(server, "_github_request",
                          side_effect=[no_ids, no_ids]) as mock_gh:
            result = github_check_status.read_workflow_runs("o", "r", "abc")
        self.assertEqual(result, {"ok": False,
                                  "error": "page 1 of the workflow-run listing "
                                           "carried workflow runs with no integer id"})
        self.assertEqual(mock_gh.call_count, 1)

    @patch.object(server, "_github_request")
    def test_a_padded_check_run_page_is_not_ready(self, mock_gh, _):
        shard = dict(checks()["check_runs"][0], id=7)
        mock_gh.side_effect = [pull(labels=(READY,)), runs(),
                               {"total_count": 101, "check_runs": [shard] * 100},
                               {"total_count": 0}]
        result = server.github_pr_check_status(pr_number=42)
        self.assertEqual(result["check_runs"], [])
        self.assertIn("within the page", result["errors"]["check_runs_error"]["error"])
        self.assertEqual(result["merge_readiness"], merge_readiness.BLOCKED)

    def test_an_empty_check_run_listing_is_complete(self, _):
        with patch.object(server, "_github_request",
                          return_value={"check_runs": [], "total_count": 0}):
            self.assertEqual(github_check_status.read_check_runs("o", "r", "abc"),
                             {"check_runs": [], "total_count": 0})


if __name__ == "__main__":
    unittest.main()
