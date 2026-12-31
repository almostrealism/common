"""The pull request labeller shows an owner-action hold as its own label.

When a remediation agent stops on a gate only the owner can clear, the
controller records an owner-action hold. The labeller reads it from two
records that reach GitHub: the ``owner-action`` commit status that
``submit-agent-job.sh`` sets on each later head whose pass the hold kept from
being dispatched, and the hidden marker the controller appends to its outcome
comment (``RemediationOutcomeReporter.marker``). These tests cover the
derivation of ``ci: owner action`` from both, and that neither a marker for
another head nor one older than a later dispatch is believed.
"""
import datetime
import importlib.util
import os
import unittest

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
_spec = importlib.util.spec_from_file_location(
    "pr_status_labels", os.path.join(ROOT, "tools", "ci", "pr-status-labels.py"))
labels = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(labels)

NOW = datetime.datetime(2026, 12, 4, 12, 0, tzinfo=datetime.timezone.utc)
HEAD = "0123abcd" * 5


def stamp(minutes_ago):
    """A GitHub timestamp this many minutes before NOW."""
    return (NOW - datetime.timedelta(minutes=minutes_ago)).strftime(
        "%Y-%m-%dT%H:%M:%SZ")


def status(context, state, minutes_ago, description="why"):
    """A commit status record."""
    return {"context": context, "state": state, "description": description,
            "created_at": stamp(minutes_ago)}


def review(*records):
    """A finished validate run, started 40 minutes ago, whose review submitter
    succeeded, on the pull request whose head is ``HEAD``."""
    return {"pr": {"number": 7, "mergeable_state": "clean",
                   "updated_at": stamp(3), "head": {"sha": HEAD}},
            "check_runs": [],
            "validate_run": {"id": 1, "event": "pull_request",
                             "status": "completed", "conclusion": "failure",
                             "run_attempt": 1, "created_at": stamp(45),
                             "run_started_at": stamp(40),
                             "updated_at": stamp(20)},
            "validate_jobs": [{"name": "auto-review-submit",
                               "conclusion": "success"}],
            "remediation": list(records)}


def comment(minutes_ago, outcome, head=HEAD, gate="test-integrity",
            association="OWNER"):
    """A controller outcome comment carrying the hidden marker."""
    marker = "<!-- remediation-outcome head=%s outcome=%s%s -->" % (
        head, outcome, " gate=" + gate if gate else "")
    return {"created_at": stamp(minutes_ago),
            "author_association": association,
            "body": "The agent stopped.\n\n" + marker}


class _Client:
    """Answers the comment listing from a fixed list."""

    repo = "owner/repo"

    def __init__(self, comments):
        self.comments = comments
        self.paths = []

    def get_all(self, path, key=None):
        self.paths.append(path)
        return list(self.comments)


def state_of(facts, comments):
    """The derived state after the outcome-comment reading."""
    return labels.outcome_comment_state(
        _Client(comments), facts, labels.derive(facts, NOW))


class OwnerActionStatusTest(unittest.TestCase):
    """The owner-action status a held head carries reads ci: owner action."""

    def test_a_held_head_reads_owner_action_with_the_reason(self):
        state = labels.derive(review(status(
            labels.OWNER_ACTION_STATUS, "failure", 10,
            "Owner action required for test-integrity: needs an override")), NOW)
        self.assertEqual(labels.OWNER_ACTION, state[0])
        self.assertIn("test-integrity", state[2])
        self.assertEqual(stamp(10), state[1])

    def test_a_later_dispatch_on_the_same_head_supersedes_the_hold(self):
        state = labels.derive(review(
            status(labels.OWNER_ACTION_STATUS, "failure", 10),
            status(labels.SUBMITTED_STATUS, "success", 5)), NOW)
        self.assertEqual(labels.AUTO_REVIEW, state[0])

    def test_owner_action_is_a_settled_label_that_never_stalls(self):
        self.assertNotIn(labels.OWNER_ACTION, labels.IN_PROGRESS)
        self.assertFalse(labels.is_stalled(
            labels.OWNER_ACTION, stamp(60 * 24 * 30), NOW))
        self.assertEqual({labels.OWNER_ACTION},
                         labels.wanted_labels(labels.OWNER_ACTION, False, False))

    def test_the_ready_to_launch_marker_sits_beside_owner_action(self):
        self.assertEqual({labels.OWNER_ACTION, labels.READY_TO_LAUNCH},
                         labels.wanted_labels(labels.OWNER_ACTION, False, True))
        self.assertEqual({labels.OWNER_ACTION, labels.READY_TO_LAUNCH},
                         labels.wanted_labels(labels.OWNER_ACTION, False, True,
                                              plan=True))

    def test_the_label_description_says_what_the_owner_does(self):
        _, description, _ = labels.LABELS[labels.OWNER_ACTION]
        self.assertLessEqual(len(description), 100)
        self.assertIn("owner", description)
        self.assertIn("Next:", description)

    def test_the_status_matches_its_writer(self):
        with open(os.path.join(ROOT, "tools", "ci", "submit-agent-job.sh")) as handle:
            self.assertIn("context=" + labels.OWNER_ACTION_STATUS, handle.read())


class OutcomeCommentTest(unittest.TestCase):
    """The controller's outcome comment decides when its status never landed."""

    def test_an_owner_action_comment_on_the_head_reads_owner_action(self):
        state = state_of(review(status(labels.SUBMITTED_STATUS, "success", 30)),
                         [comment(15, "owner-action")])
        self.assertEqual(labels.OWNER_ACTION, state[0])
        self.assertIn("test-integrity", state[2])
        self.assertEqual(stamp(15), state[1])

    def test_a_stopped_comment_reads_needs_attention(self):
        state = state_of(review(), [comment(15, "stopped", gate=None)])
        self.assertEqual(labels.NEEDS_ATTENTION, state[0])

    def test_a_rerun_comment_changes_nothing(self):
        state = state_of(review(), [comment(15, "rerun", gate=None)])
        self.assertEqual(labels.AUTO_REVIEW, state[0])

    def test_a_marker_for_another_head_does_not_count(self):
        state = state_of(review(), [comment(15, "owner-action", head="f" * 40)])
        self.assertEqual(labels.AUTO_REVIEW, state[0])

    def test_a_marker_from_before_the_run_does_not_count(self):
        state = state_of(review(), [comment(50, "owner-action")])
        self.assertEqual(labels.AUTO_REVIEW, state[0])

    def test_a_dispatch_after_the_comment_wins(self):
        state = state_of(review(status(labels.SUBMITTED_STATUS, "success", 5)),
                         [comment(15, "owner-action")])
        self.assertEqual(labels.AUTO_REVIEW, state[0])

    def test_a_marker_from_an_outside_author_is_not_believed(self):
        state = state_of(review(), [comment(15, "owner-action",
                                            association="NONE")])
        self.assertEqual(labels.AUTO_REVIEW, state[0])

    def test_the_newest_marker_decides(self):
        state = state_of(review(), [comment(15, "owner-action"),
                                    comment(10, "stopped", gate=None)])
        self.assertEqual(labels.NEEDS_ATTENTION, state[0])

    def test_a_settled_state_reads_no_comments(self):
        facts = review(status(labels.OUTCOME_STATUS, "failure", 10))
        client = _Client([comment(5, "owner-action")])
        state = labels.outcome_comment_state(client, facts,
                                             labels.derive(facts, NOW))
        self.assertEqual(labels.NEEDS_ATTENTION, state[0])
        self.assertEqual([], client.paths)

    def test_no_cap_status_disables_the_reading(self):
        facts = review()
        client = _Client([comment(15, "owner-action")])
        config = labels.Config(cap_status="")
        state = labels.outcome_comment_state(
            client, facts, labels.derive(facts, NOW, config), config)
        self.assertEqual(labels.AUTO_REVIEW, state[0])
        self.assertEqual([], client.paths)

    def test_the_marker_matches_its_writer(self):
        reporter = os.path.join(
            ROOT, "flowtree", "runtime", "src", "main", "java", "io", "flowtree",
            "controller", "RemediationOutcomeReporter.java")
        with open(reporter) as handle:
            source = handle.read()
        self.assertIn('"\\n\\n<!-- " + STATUS_CONTEXT + " head="', source)
        self.assertIn('" outcome=" + outcome + gate + " -->"', source)
        self.assertIn('"owner-action"', source)


if __name__ == "__main__":
    unittest.main()
