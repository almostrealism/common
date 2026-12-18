"""The labeller never reports a pull request ready while a review thread waits.

Agents post through the owner's account, so an owner's own review comment used
to read as answered: one sat unaddressed for two days while the pull request
showed ``ci: ready for review``. ``hold_for_review_threads`` reads the threads
of a pull request about to be reported ready, through the shared rule of
``review_thread_state.py`` (only a reply carrying the agent reply marker answers
a thread), and reports ``ci: needs attention`` naming them instead. Kept apart
from ``test_pr_status_labels.py``, which is near the line cap; it loads the
module the same way.
"""
import importlib.util
import os
import unittest

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
_spec = importlib.util.spec_from_file_location(
    "pr_status_labels", os.path.join(ROOT, "tools", "ci", "pr-status-labels.py"))
labels = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(labels)

MARKER = labels.review_threads.AGENT_REPLY_MARKER
READY_STATE = (labels.READY, "2026-12-16T00:00:00Z", "both runs passed")


def thread(*bodies, resolved=False):
    """A ``reviewThreads`` node as ``THREADS_QUERY`` reads it."""
    comments = [{"url": "https://github.test/o/r/pull/1#c%d" % i, "path": "A.java",
                 "body": body, "createdAt": "2026-12-16T0%d:00:00Z" % i}
                for i, body in enumerate(bodies)]
    return {"isResolved": resolved,
            "comments": {"totalCount": len(comments), "nodes": comments[:1]},
            "latest": {"nodes": comments[-1:]}}


class Client:
    """Answers the thread query with ``nodes`` (or ``answer`` verbatim)."""

    repo = "o/r"

    def __init__(self, nodes=(), answer=None):
        self.answer = answer if answer is not None else {"data": {"repository": {
            "pullRequest": {"reviewThreads": {
                "pageInfo": {"hasNextPage": False, "endCursor": None},
                "nodes": list(nodes)}}}}}
        self.queries = []

    def graphql(self, query, variables):
        self.queries.append(variables)
        return self.answer


class HoldForReviewThreadsTest(unittest.TestCase):

    def test_owner_comment_with_no_reply_is_not_ready(self):
        client = Client([thread("Task ids should never appear in code like this.")])
        label, _, reason = labels.hold_for_review_threads(client, {"number": 1}, READY_STATE)
        self.assertEqual(labels.NEEDS_ATTENTION, label)
        self.assertIn("1 unanswered review thread", reason)
        self.assertEqual(1, client.queries[0]["number"])

    def test_owner_follow_up_without_marker_is_not_ready(self):
        client = Client([thread("Rename this.", "And the javadoc.")])
        label, _, _ = labels.hold_for_review_threads(client, {"number": 1}, READY_STATE)
        self.assertEqual(labels.NEEDS_ATTENTION, label)

    def test_agent_reply_with_marker_keeps_ready(self):
        client = Client([thread("Rename this.", "Renamed.\n\n" + MARKER)])
        self.assertEqual(READY_STATE, labels.hold_for_review_threads(
            client, {"number": 1}, READY_STATE))

    def test_resolved_thread_keeps_ready(self):
        client = Client([thread("Rename this.", resolved=True)])
        self.assertEqual(READY_STATE, labels.hold_for_review_threads(
            client, {"number": 1}, READY_STATE))

    def test_unreadable_threads_are_not_taken_for_none(self):
        client = Client(answer={"errors": [{"message": "rate limited"}]})
        label, _, reason = labels.hold_for_review_threads(client, {"number": 1}, READY_STATE)
        self.assertEqual(labels.NEEDS_ATTENTION, label)
        self.assertIn("could not be read", reason)

    def test_other_stages_are_not_read(self):
        client = Client([thread("Rename this.")])
        state = (labels.AUTO_REVIEW, "2026-12-16T00:00:00Z", "review agent sent")
        self.assertEqual(state, labels.hold_for_review_threads(client, {"number": 1}, state))
        self.assertEqual([], client.queries)

    def test_the_check_can_be_turned_off(self):
        client = Client([thread("Rename this.")])
        config = labels.Config.from_env({"REVIEW_THREADS": "false"})
        self.assertEqual(READY_STATE, labels.hold_for_review_threads(
            client, {"number": 1}, READY_STATE, config))

    def test_reusable_workflow_passes_the_setting(self):
        path = os.path.join(ROOT, ".github", "workflows", "pr-status-labels-run.yaml")
        with open(path, encoding="utf-8") as handle:
            text = handle.read()
        self.assertIn("review-threads:", text)
        self.assertIn("REVIEW_THREADS: ${{ inputs.review-threads }}", text)


if __name__ == "__main__":
    unittest.main()
