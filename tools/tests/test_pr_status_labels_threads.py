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
                 "body": body, "createdAt": "2026-12-16T0%d:00:00Z" % i,
                 "authorAssociation": "OWNER"}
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

    def test_marker_from_an_outside_account_is_not_ready(self):
        node = thread("Rename this.", "Looks fine.\n\n" + MARKER)
        node["latest"]["nodes"][0]["authorAssociation"] = "CONTRIBUTOR"
        label, _, _ = labels.hold_for_review_threads(Client([node]), {"number": 1}, READY_STATE)
        self.assertEqual(labels.NEEDS_ATTENTION, label)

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



class AcceptAnyReplyTest(unittest.TestCase):
    """The temporary ``REVIEW_THREADS_ACCEPT_ANY_REPLY`` switch: any reply
    answers a thread, and the reason always says the check is off."""

    def config(self, value):
        return labels.Config.from_env({"REVIEW_THREADS_ACCEPT_ANY_REPLY": value})

    def test_on_a_reply_without_the_marker_keeps_ready(self):
        client = Client([thread("Rename this.", "Renamed.")])
        self.assertEqual(READY_STATE, labels.hold_for_review_threads(
            client, {"number": 1}, READY_STATE, self.config("true")))

    def test_off_or_any_other_value_the_same_thread_waits(self):
        for config in [labels.DEFAULTS, labels.Config.from_env({})] + [
                self.config(v) for v in ("", "false", "TRUE", " true", "yes")]:
            self.assertFalse(config.review_threads_accept_any_reply)
            client = Client([thread("Rename this.", "Renamed.")])
            label, _, _ = labels.hold_for_review_threads(
                client, {"number": 1}, READY_STATE, config)
            self.assertEqual(labels.NEEDS_ATTENTION, label)

    def test_single_comment_thread_waits_either_way(self):
        for config in (self.config("true"), self.config("false")):
            client = Client([thread("Rename this.")])
            label, _, _ = labels.hold_for_review_threads(
                client, {"number": 1}, READY_STATE, config)
            self.assertEqual(labels.NEEDS_ATTENTION, label)

    def test_reason_names_the_switch_when_on(self):
        on = labels.note_accept_any_reply("both runs passed", self.config("true"))
        self.assertIn("REVIEW_THREADS_ACCEPT_ANY_REPLY", on)
        self.assertIn("review-thread marker check disabled", on)
        self.assertTrue(on.startswith("both runs passed "))
        self.assertEqual("both runs passed", labels.note_accept_any_reply(
            "both runs passed", self.config("yes")))
        self.assertEqual("both runs passed",
                         labels.note_accept_any_reply("both runs passed"))

    def test_main_reports_it_in_every_reason_and_the_summary(self):
        import contextlib
        import io
        import tempfile
        from unittest import mock
        pulls = [{"number": 7, "title": "t", "labels": [], "head": {"ref": "b"}}]
        with tempfile.NamedTemporaryFile("r", suffix=".md") as summary, \
                mock.patch.dict(os.environ, {
                    "REPO": "o/r", "GH_TOKEN": "",
                    "REVIEW_THREADS_ACCEPT_ANY_REPLY": "true",
                    "GITHUB_STEP_SUMMARY": summary.name}), \
                mock.patch.object(labels, "StatusClient"), \
                mock.patch.object(labels, "open_pulls", return_value=pulls), \
                mock.patch.object(labels, "gather", return_value={}), \
                mock.patch.object(labels, "derive", return_value=(
                    labels.VALIDATING, "2026-12-16T00:00:00Z", "validate run running")), \
                mock.patch.object(labels, "ready_to_launch", return_value=False), \
                mock.patch.object(labels, "plan_only", return_value=False), \
                mock.patch.object(labels, "implementation_launched", return_value=False):
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(0, labels.main(["--dry-run"]))
            text = summary.read()
        pr_line = [line for line in out.getvalue().splitlines() if line.startswith("#7 ")]
        self.assertEqual(1, len(pr_line))
        self.assertIn(labels.ACCEPT_ANY_REPLY_NOTE, pr_line[0])
        self.assertIn(labels.ACCEPT_ANY_REPLY_NOTE, text.split("| PR |")[0])
        self.assertIn("validate run running " + labels.ACCEPT_ANY_REPLY_NOTE, text)

    def test_workflows_read_the_variable(self):
        for name in ("pr-status-labels-run.yaml", "companion-sync-run.yaml"):
            path = os.path.join(ROOT, ".github", "workflows", name)
            with open(path, encoding="utf-8") as handle:
                self.assertIn("REVIEW_THREADS_ACCEPT_ANY_REPLY: "
                              "${{ vars.REVIEW_THREADS_ACCEPT_ANY_REPLY }}",
                              handle.read(), name)


if __name__ == "__main__":
    unittest.main()
