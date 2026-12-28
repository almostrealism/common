"""Tests for the pull-request-instruction linter.

The matcher lives in ``prompt_linting`` beside the commit-language linter and
is re-exported from ``server``; ``workstream_submit_task`` refuses a prompt
that tells the agent to open a pull request while ``auto_create_pr`` is off.

Split out from ``test_workstream_submit.py``, which is at the file-length cap.
Shared fixtures live in ``manager_test_support``; the controller HTTP call is
mocked so no running controller is required.
"""

import os
import sys
import unittest
from unittest import mock

_MANAGER_DIR = os.path.dirname(os.path.abspath(__file__))
if _MANAGER_DIR not in sys.path:
    sys.path.insert(0, _MANAGER_DIR)

from manager_test_support import server, _grant_all_scopes  # noqa: E402
from manager_test_support import neutralize_submit_collision_guard  # noqa: E402


class TestPrInstructionMatcher(unittest.TestCase):
    """The matcher fires on instructions to open a pull request and leaves
    references to an existing one alone.
    """

    def _matches(self, text):
        return bool(server._lint_prompt_for_pr_instructions(text))

    # -- Instructions that must be detected -----------------------------------

    def test_detects_open_the_pr(self):
        self.assertTrue(self._matches("Please open the PR when you are done."))

    def test_detects_open_a_pull_request(self):
        self.assertTrue(self._matches("Then open a pull request against master."))

    def test_detects_create_a_pr(self):
        self.assertTrue(self._matches("Finally, create a PR for review."))

    def test_detects_raise_a_pr(self):
        self.assertTrue(self._matches("When the fix lands, raise a PR."))

    def test_detects_github_create_pr_tool(self):
        self.assertTrue(self._matches("Call github_create_pr once the tests pass."))

    def test_detects_opens_the_pr_against_master(self):
        self.assertTrue(self._matches("The agent opens the PR against master."))

    def test_detects_open_a_draft_pr(self):
        self.assertTrue(self._matches("Open a draft PR so the owner can approve."))

    def test_detects_open_pr_no_article(self):
        self.assertTrue(self._matches("open PR against master with the changes"))

    def test_detects_filing_a_pr(self):
        self.assertTrue(self._matches("Wrap up by filing a PR for the branch."))

    def test_detects_submitting_a_pr(self):
        self.assertTrue(self._matches("Conclude by submitting a PR to master."))

    # -- References that must NOT be flagged ----------------------------------

    def test_ignores_update_pr_description(self):
        self.assertFalse(self._matches("Update the PR description with the summary."))

    def test_ignores_reply_on_the_pr(self):
        self.assertFalse(self._matches("Reply on the PR to the reviewer's comment."))

    def test_ignores_read_pr_review_comments(self):
        self.assertFalse(self._matches("Read the PR review comments and address them."))

    def test_ignores_clause_scoped_negation_same_clause(self):
        self.assertFalse(self._matches("Do not open a PR, the harness does it."))

    def test_ignores_existing_pr_reference_with_number(self):
        self.assertFalse(self._matches("PR #1230 fixed this already."))

    def test_ignores_empty_prompt(self):
        self.assertFalse(self._matches(""))

    def test_ignores_short_prompt(self):
        self.assertFalse(self._matches("fix the bug"))

    # -- Guard cases: share a verb but must NOT be flagged --------------------

    def test_ignores_adjectival_open_pr_description(self):
        self.assertFalse(self._matches("Update the open PR description."))

    def test_ignores_adjectival_open_pull_request(self):
        self.assertFalse(self._matches("Reply on the open pull request."))

    def test_ignores_branch_already_has_an_open_pr(self):
        self.assertFalse(self._matches("The branch already has an open PR."))

    def test_ignores_if_there_is_no_open_pr(self):
        self.assertFalse(self._matches("If there is no open PR, stop."))

    def test_ignores_existing_open_pr_branch(self):
        self.assertFalse(self._matches("Push to the existing open PR branch."))

    def test_ignores_check_any_open_pr(self):
        self.assertFalse(self._matches("Check any open PR for conflicts."))

    def test_ignores_submit_the_pr_review(self):
        self.assertFalse(self._matches("Submit the PR review when you finish."))

    # -- Clause-scoped negation -----------------------------------------------

    def test_negation_in_same_clause_is_exempt(self):
        self.assertFalse(self._matches("Do not open a PR; the harness does."))

    def test_negation_in_other_clause_still_flags(self):
        self.assertTrue(self._matches("Do not push to master; open a PR instead."))

    def test_negated_then_unexempted_same_pattern_still_flags(self):
        # The negated opening clause must not mask the real instruction that
        # follows it: scanning stops at the first NON-exempt clause, not the
        # first matching one.
        self.assertTrue(self._matches("Do not open a PR; open a PR anyway."))

    def test_unnegated_then_negated_same_clause_still_flags(self):
        # The negation binds to the match it precedes, not to the whole clause:
        # an unnegated instruction earlier in the same comma-joined clause is
        # still a hit even though a negation appears later in that clause.
        self.assertTrue(self._matches("Open a PR, but do not open a PR."))

    def test_negated_then_unnegated_same_clause_still_flags(self):
        # The reverse order in a single clause: the negation exempts only the
        # first match; the second, unnegated instruction in the same clause is
        # still flagged.
        self.assertTrue(self._matches("Do not open a PR, but open a PR anyway."))

    # -- Negation bound to the matched verb -----------------------------------

    def test_negation_of_other_action_same_clause_still_flags(self):
        # The negation governs "push", not "open": it must not exempt the
        # PR instruction that follows it in the same comma-joined clause.
        self.assertTrue(self._matches("Do not push to master, then open a PR instead."))

    def test_negated_pr_then_tool_call_same_clause_still_flags(self):
        # The tool pattern is scanned separately; the earlier negation of
        # "open a PR" must not exempt the github_create_pr invocation.
        self.assertTrue(self._matches("Do not open a PR, but call github_create_pr."))

    def test_negated_tool_call_is_exempt(self):
        self.assertFalse(self._matches("Do not call github_create_pr."))

    def test_negation_two_words_before_verb_is_exempt(self):
        self.assertFalse(self._matches("Do not try to open a PR yourself."))

    def test_never_open_pull_request_is_exempt(self):
        self.assertFalse(self._matches("You must never open a pull request."))

    def test_no_need_to_use_tool_is_exempt(self):
        self.assertFalse(self._matches("There is no need to use github_create_pr here."))

    def test_negation_three_words_before_verb_still_flags(self):
        # Beyond two intervening words the negation is no longer taken to
        # govern the verb, so the instruction is flagged.
        self.assertTrue(self._matches("Do not wait for review and open a PR."))


class TestSubmitPrInstructionLinter(unittest.TestCase):
    """``workstream_submit_task`` refuses a prompt that instructs the agent to
    open a pull request unless ``auto_create_pr`` or ``allow_pr_instruction``
    is set.
    """

    _INSTRUCTION_PROMPT = (
        "Implement the bug fix described in the ticket, then open a PR "
        "against master with the change so the owner can review it."
    )

    def setUp(self):
        neutralize_submit_collision_guard(self)
        _grant_all_scopes()

    def tearDown(self):
        server._request_workspace_scopes.set(None)
        if hasattr(server._thread_local, "workspace_scopes"):
            del server._thread_local.workspace_scopes

    def test_refuses_instruction_without_auto_create_pr(self):
        with mock.patch.object(server, "_controller_post") as posted:
            result = server.workstream_submit_task(prompt=self._INSTRUCTION_PROMPT)
        self.assertFalse(result["ok"])
        error = result["error"]
        self.assertIn("auto_create_pr=true", error)
        self.assertIn("create_pr_as_draft", error)
        self.assertIn("pull-request creation instruction", error)
        self.assertIn("open a PR", error)
        posted.assert_not_called()

    def test_allow_pr_instruction_lets_it_through(self):
        with mock.patch.object(server, "_controller_post",
                               return_value={"ok": True, "jobId": "j1"}) as posted:
            result = server.workstream_submit_task(
                prompt=self._INSTRUCTION_PROMPT, allow_pr_instruction=True)
        self.assertTrue(result["ok"])
        posted.assert_called_once()

    def test_auto_create_pr_lets_it_through_and_sets_payload(self):
        with mock.patch.object(server, "_controller_post",
                               return_value={"ok": True, "jobId": "j1"}) as posted:
            result = server.workstream_submit_task(
                prompt=self._INSTRUCTION_PROMPT, auto_create_pr=True)
        self.assertTrue(result["ok"])
        posted.assert_called_once()
        payload = posted.call_args.args[1]
        self.assertTrue(payload.get("autoCreatePr"))

    def test_existing_pr_reference_is_accepted(self):
        prompt = (
            "Update the PR description with a summary of the change and reply "
            "on the PR to the reviewer's question about the approach."
        )
        with mock.patch.object(server, "_controller_post",
                               return_value={"ok": True, "jobId": "j1"}) as posted:
            result = server.workstream_submit_task(prompt=prompt)
        self.assertTrue(result["ok"])
        posted.assert_called_once()


if __name__ == "__main__":
    unittest.main()
