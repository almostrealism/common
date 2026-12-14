"""The pull request labeller's readings for a pull request pair.

A companion pull request (its branch belongs to a workstream another repository
owns) gets no review agent of its own: its head commit carries the
``dependent-repo`` status, and it reads ``ci: companion`` rather than
``ci: auto-review``. An owning pull request whose companion branch moved carries
the ``companion-sync`` status, and every run that started before it is stale.
Kept out of ``test_pr_status_labels.py`` because that file is near the line cap;
it loads the same module the same way.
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

NOW = datetime.datetime(2026, 12, 13, 12, 0, tzinfo=datetime.timezone.utc)
OWNER = labels.Config(companion_status="companion-sync", all_checks="",
                      test_checks="", max_attempts=1)


def stamp(minutes_ago):
    return (NOW - datetime.timedelta(minutes=minutes_ago)).strftime(
        "%Y-%m-%dT%H:%M:%SZ")


def run(event, started_minutes_ago, conclusion="success", status="completed"):
    return {"id": 1, "event": event, "status": status,
            "conclusion": conclusion, "run_attempt": 1,
            "created_at": stamp(started_minutes_ago + 1),
            "run_started_at": stamp(started_minutes_ago),
            "updated_at": stamp(max(started_minutes_ago - 10, 0)),
            "head_branch": "feature/x"}


def job(name, conclusion="success"):
    return {"name": name, "conclusion": conclusion}


def facts(**extra):
    base = {"pr": {"number": 7, "mergeable_state": "clean"}, "check_runs": []}
    base.update(extra)
    return base


class CompanionLabelTest(unittest.TestCase):
    """The dependent side of a pair."""

    def test_a_companion_whose_review_was_skipped_reads_companion(self):
        state = labels.derive(facts(
            validate_run=run("pull_request", 30),
            validate_jobs=[job("auto-review-submit")], dependent=True), NOW)
        self.assertEqual(labels.COMPANION, state[0])

    def test_without_the_status_it_is_still_auto_review(self):
        state = labels.derive(facts(
            validate_run=run("pull_request", 30),
            validate_jobs=[job("auto-review-submit")], dependent=False), NOW)
        self.assertEqual(labels.AUTO_REVIEW, state[0])

    def test_the_companions_own_test_run_is_read_as_usual(self):
        state = labels.derive(facts(
            validate_run=run("pull_request", 300),
            validate_jobs=[job("auto-review-submit")], dependent=True,
            test_run=run("deployment", 60, status="in_progress")), NOW)
        self.assertEqual(labels.FULL_TESTS, state[0])

    def test_companion_stalls_only_after_the_whole_pair_should_be_done(self):
        owner_budget = sum(labels.LABELS[label][2] for label in
                           (labels.VALIDATING, labels.AUTO_REVIEW,
                            labels.FULL_TESTS))
        self.assertGreater(labels.LABELS[labels.COMPANION][2], owner_budget)
        self.assertFalse(labels.is_stalled(labels.COMPANION, stamp(16 * 60), NOW))
        self.assertTrue(labels.is_stalled(labels.COMPANION, stamp(25 * 60), NOW))

    def test_the_ready_to_launch_marker_is_suppressed_beside_companion(self):
        self.assertEqual({labels.COMPANION},
                         labels.wanted_labels(labels.COMPANION, False, True))

    def test_the_status_name_matches_the_submit_script(self):
        with open(os.path.join(ROOT, "tools", "ci", "submit-agent-job.sh")) as handle:
            self.assertIn("context=%s" % labels.DEPENDENT_STATUS, handle.read())


class CompanionMovedTest(unittest.TestCase):
    """The owning side: runs older than the companion-sync status are stale."""

    def test_a_passed_test_run_older_than_the_move_is_not_ready(self):
        state = labels.derive(facts(
            validate_run=run("pull_request", 300),
            validate_jobs=[job("auto-review-submit")],
            test_run=run("deployment", 120), companion_moved_at=stamp(30)),
            NOW, OWNER)
        self.assertEqual(labels.VALIDATING, state[0])
        self.assertEqual(stamp(30), state[1])

    def test_a_restarted_validate_run_after_the_move_is_read(self):
        state = labels.derive(facts(
            validate_run=run("pull_request", 20),
            validate_jobs=[job("auto-review-submit")],
            test_run=run("deployment", 120), companion_moved_at=stamp(30)),
            NOW, OWNER)
        self.assertEqual(labels.AUTO_REVIEW, state[0])

    def test_a_test_run_started_after_the_move_makes_it_ready(self):
        state = labels.derive(facts(
            validate_run=run("pull_request", 25),
            test_run=run("deployment", 10), companion_moved_at=stamp(30)),
            NOW, OWNER)
        self.assertEqual(labels.READY, state[0])

    def test_without_a_move_a_passed_test_run_is_ready(self):
        state = labels.derive(facts(
            validate_run=run("pull_request", 300),
            test_run=run("deployment", 120), companion_moved_at=None),
            NOW, OWNER)
        self.assertEqual(labels.READY, state[0])

    def test_waiting_for_the_restart_stalls_like_validating(self):
        self.assertTrue(labels.is_stalled(labels.VALIDATING, stamp(90), NOW))


class GatherPairTest(unittest.TestCase):
    """gather reads both statuses from the head commit's one statuses read."""

    class Client:
        repo = "o/r"

        def __init__(self, statuses):
            self.statuses = statuses

        def get(self, path):
            if path.startswith("pulls/"):
                return {"number": 7}
            return {"workflow_runs": []}

        def get_all(self, path, key=None):
            return self.statuses if "statuses" in path else []

    PR = {"number": 7, "head": {"sha": "abc", "ref": "feature/x"}}

    def test_the_newest_statuses_are_read(self):
        client = self.Client([
            {"context": "companion-sync", "state": "success",
             "created_at": stamp(5)},
            {"context": "companion-sync", "state": "success",
             "created_at": stamp(50)},
            {"context": "dependent-repo", "state": "success",
             "created_at": stamp(60)}])
        config = labels.Config(companion_status="companion-sync", plans_dir="")
        found = labels.gather(client, self.PR, config)
        self.assertTrue(found["dependent"])
        self.assertEqual(stamp(5), found["companion_moved_at"])

    def test_empty_contexts_read_nothing(self):
        client = self.Client([
            {"context": "companion-sync", "state": "success",
             "created_at": stamp(5)},
            {"context": "dependent-repo", "state": "success",
             "created_at": stamp(60)}])
        config = labels.Config(dependent_status="", companion_status="",
                               plans_dir="")
        found = labels.gather(client, self.PR, config)
        self.assertFalse(found["dependent"])
        self.assertIsNone(found["companion_moved_at"])

    def test_the_reusable_workflow_passes_both_inputs(self):
        with open(os.path.join(ROOT, ".github", "workflows",
                               "pr-status-labels-run.yaml")) as handle:
            text = handle.read()
        self.assertIn("DEPENDENT_STATUS: ${{ inputs.dependent-status }}", text)
        self.assertIn("COMPANION_STATUS: ${{ inputs.companion-status }}", text)


if __name__ == "__main__":
    unittest.main()
