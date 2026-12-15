"""The labeller never shows a review in progress when no review was dispatched.

When a validate run's gates passed and the controller dispatches no review — it
refuses the pass because automated jobs are off, or skips it because the same
pass already ran on the head commit (only a companion branch moved) — the
controller starts the test run itself and ``submit-agent-job.sh`` marks the head
commit with a successful ``settled-ci`` status. These tests pin the label of
each case: ``ci: full tests`` while the test run is starting and running,
``ci: ready for review`` or ``ci: needs attention`` once it ends (a failed test
run with automated jobs off has its fix refused, so it never reads
``ci: auto-fix``), the stop when the controller could not start the run, and
the unchanged ``ci: auto-review`` when a review agent was sent. Kept apart from
``test_pr_status_labels.py``, which is near the line cap; it loads the module
the same way.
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

NOW = datetime.datetime(2026, 12, 15, 12, 0, tzinfo=datetime.timezone.utc)


def stamp(minutes_ago):
    """A GitHub timestamp this many minutes before NOW."""
    return (NOW - datetime.timedelta(minutes=minutes_ago)).strftime(
        "%Y-%m-%dT%H:%M:%SZ")


def run(event, conclusion="success", status="completed", attempt=1, finished=5):
    """A run that started 20 minutes before it finished."""
    return {"id": 14, "event": event, "status": status,
            "conclusion": conclusion, "run_attempt": attempt,
            "created_at": stamp(finished + 30),
            "run_started_at": stamp(finished + 20),
            "updated_at": stamp(finished), "head_branch": "feature/x"}


def status(context, state, minutes_ago, description="why"):
    return {"context": context, "state": state, "description": description,
            "created_at": stamp(minutes_ago)}


def validated(settled_ci=None, remediation=(), **extra):
    """A passing validate run whose auto-review-submit step succeeded."""
    facts = {"pr": {"number": 7, "mergeable_state": "clean", "updated_at": stamp(3)},
             "check_runs": [], "validate_run": run("pull_request"),
             "validate_jobs": [{"name": "auto-review-submit", "conclusion": "success"}],
             "remediation": list(remediation), "settled_ci": settled_ci}
    facts.update(extra)
    return facts


class NoReviewComingTest(unittest.TestCase):
    """The off-switch refusal and the already-ran skip both read ci: full tests."""

    def test_an_off_switch_refusal_that_started_the_test_run_is_full_tests(self):
        state = labels.derive(validated(settled_ci=stamp(4)), NOW)
        self.assertEqual(labels.FULL_TESTS, state[0])
        self.assertEqual(stamp(4), state[1])
        self.assertIn("no review was dispatched", state[2])

    def test_a_companion_moved_skip_that_started_the_test_run_is_full_tests(self):
        """The primary head did not move, so the pass was skipped as already
        run; the companion-sync restart is older than the settle."""
        state = labels.derive(validated(settled_ci=stamp(2),
                                        companion_moved_at=stamp(40)), NOW)
        self.assertEqual(labels.FULL_TESTS, state[0])

    def test_a_settle_from_before_this_run_does_not_count(self):
        """A settle recorded for an earlier run of the same commit says nothing
        about this run, whose review agent was sent."""
        state = labels.derive(validated(
            settled_ci=stamp(90),
            remediation=[status(labels.SUBMITTED_STATUS, "success", 3)]), NOW)
        self.assertEqual(labels.AUTO_REVIEW, state[0])

    def test_a_settle_naming_this_run_is_full_tests(self):
        state = labels.derive(validated(settled_ci=stamp(4), settled_ci_run="14"), NOW)
        self.assertEqual(labels.FULL_TESTS, state[0])

    def test_an_overlapping_runs_settle_does_not_mask_this_runs_review(self):
        """An earlier run of the same head commit settled after this run
        started; its status names that run, so this run's review stands."""
        state = labels.derive(validated(
            settled_ci=stamp(2), settled_ci_run="13",
            remediation=[status(labels.SUBMITTED_STATUS, "success", 3)]), NOW)
        self.assertEqual(labels.AUTO_REVIEW, state[0])

    def test_a_review_dispatched_after_an_unnamed_settle_wins(self):
        """A settle that names no run is judged by time, and a submission of
        this run recorded after it means a review was dispatched after all."""
        state = labels.derive(validated(
            settled_ci=stamp(6),
            remediation=[status(labels.SUBMITTED_STATUS, "success", 3)]), NOW)
        self.assertEqual(labels.AUTO_REVIEW, state[0])

    def test_a_refusal_whose_test_run_did_not_start_needs_attention(self):
        state = labels.derive(validated(remediation=[status(
            labels.SUBMITTED_STATUS, "failure", 3,
            "Automated jobs are off on the controller; no agent was sent")]), NOW)
        self.assertEqual(labels.NEEDS_ATTENTION, state[0])
        self.assertIn("Automated jobs are off", state[2])

    def test_a_dispatched_review_is_still_auto_review(self):
        """Automated jobs on: the review agent was sent, behaviour unchanged."""
        state = labels.derive(validated(
            remediation=[status(labels.SUBMITTED_STATUS, "success", 3)]), NOW)
        self.assertEqual(labels.AUTO_REVIEW, state[0])


class AfterTheSettledTestRunTest(unittest.TestCase):
    """Once the started test run exists it decides the state as usual."""

    def test_a_running_test_run_is_full_tests(self):
        state = labels.derive(validated(
            settled_ci=stamp(30),
            test_run=run("deployment", status="in_progress", conclusion=None)), NOW)
        self.assertEqual(labels.FULL_TESTS, state[0])

    def test_a_passing_test_run_is_ready_for_review(self):
        state = labels.derive(validated(
            settled_ci=stamp(60), test_run=run("deployment"),
            check_runs=[{"id": 1, "name": labels.TEST_CHECKS, "conclusion": "success"},
                        {"id": 2, "name": labels.ALL_CHECKS, "conclusion": "success"}]),
            NOW)
        self.assertEqual(labels.READY, state[0])

    def test_a_failed_test_run_with_automated_jobs_off_needs_attention(self):
        """auto-resolve staged a fix and the controller refused it: no auto-fix."""
        state = labels.derive(validated(
            settled_ci=stamp(60), staged=True, test_jobs=[],
            test_run=run("deployment", conclusion="failure", attempt=3),
            remediation=[status(
                labels.SUBMITTED_STATUS, "failure", 2,
                "Automated jobs are off on the controller; no agent was sent")]), NOW)
        self.assertEqual(labels.NEEDS_ATTENTION, state[0])
        self.assertIn("Automated jobs are off", state[2])

    def test_a_failed_test_run_with_automated_jobs_on_is_auto_fix(self):
        state = labels.derive(validated(
            settled_ci=stamp(60), staged=True, test_jobs=[],
            test_run=run("deployment", conclusion="failure", attempt=3),
            remediation=[status(labels.SUBMITTED_STATUS, "success", 2)]), NOW)
        self.assertEqual(labels.AUTO_FIX, state[0])


class GatherSettledTest(unittest.TestCase):
    """gather reads the settled-ci status of the validate run being labelled
    (else the newest naming no run), and only a successful one."""

    def gather(self, statuses, config=labels.DEFAULTS):
        client = _Client({
            "actions/workflows/": {"workflow_runs": [run("pull_request")]},
            "commits/abc/check-runs": {"check_runs": []},
            "commits/abc/statuses": statuses,
            "actions/runs/14/jobs": {"jobs": [
                {"name": "auto-review-submit", "conclusion": "success"}]},
        })
        pr = {"number": 7, "labels": [],
              "head": {"sha": "abc", "ref": "feature/x",
                       "repo": {"full_name": "owner/repo"}}}
        return labels.gather(client, pr, config, sleep=lambda seconds: None)

    def test_a_successful_settle_is_read_and_labels_full_tests(self):
        gathered = self.gather([status(labels.SETTLED_STATUS, "success", 2)])
        self.assertEqual(stamp(2), gathered["settled_ci"])
        self.assertEqual(labels.FULL_TESTS, labels.derive(gathered, NOW)[0])

    def test_the_settling_run_is_read_from_the_target_url(self):
        settle = status(labels.SETTLED_STATUS, "success", 2)
        settle["target_url"] = "https://github.com/owner/repo/actions/runs/14"
        gathered = self.gather([settle])
        self.assertEqual("14", gathered["settled_ci_run"])
        self.assertEqual(labels.FULL_TESTS, labels.derive(gathered, NOW)[0])

    def test_a_settle_naming_another_run_is_not_this_runs(self):
        settle = status(labels.SETTLED_STATUS, "success", 2)
        settle["target_url"] = "https://github.com/owner/repo/actions/runs/9"
        gathered = self.gather([settle])
        self.assertIsNone(gathered["settled_ci"])
        self.assertIsNone(gathered["settled_ci_run"])
        self.assertNotEqual(labels.FULL_TESTS, labels.derive(gathered, NOW)[0])

    def test_an_overlapping_runs_later_settle_does_not_hide_this_runs(self):
        older = status(labels.SETTLED_STATUS, "success", 1)
        older["target_url"] = "https://github.com/owner/repo/actions/runs/13"
        mine = status(labels.SETTLED_STATUS, "success", 3)
        mine["target_url"] = "https://github.com/owner/repo/actions/runs/14"
        gathered = self.gather([older, mine])
        self.assertEqual(stamp(3), gathered["settled_ci"])
        self.assertEqual("14", gathered["settled_ci_run"])
        self.assertEqual(labels.FULL_TESTS, labels.derive(gathered, NOW)[0])

    def test_a_settle_naming_this_run_wins_over_a_newer_unnamed_one(self):
        unnamed = status(labels.SETTLED_STATUS, "success", 1)
        mine = status(labels.SETTLED_STATUS, "success", 3)
        mine["target_url"] = "https://github.com/owner/repo/actions/runs/14"
        gathered = self.gather([unnamed, mine])
        self.assertEqual(stamp(3), gathered["settled_ci"])
        self.assertEqual("14", gathered["settled_ci_run"])

    def test_an_unnamed_settle_is_read_beside_another_runs(self):
        other = status(labels.SETTLED_STATUS, "success", 1)
        other["target_url"] = "https://github.com/owner/repo/actions/runs/13"
        unnamed = status(labels.SETTLED_STATUS, "success", 3)
        gathered = self.gather([other, unnamed])
        self.assertEqual(stamp(3), gathered["settled_ci"])
        self.assertIsNone(gathered["settled_ci_run"])

    def test_a_newer_failed_settle_of_this_run_overrides_its_success(self):
        failed = status(labels.SETTLED_STATUS, "failure", 1)
        failed["target_url"] = "https://github.com/owner/repo/actions/runs/14"
        succeeded = status(labels.SETTLED_STATUS, "success", 3)
        succeeded["target_url"] = "https://github.com/owner/repo/actions/runs/14"
        gathered = self.gather([failed, succeeded])
        self.assertIsNone(gathered["settled_ci"])

    def test_settled_status_without_a_run_takes_only_an_unnamed_one(self):
        named = status(labels.SETTLED_STATUS, "success", 1)
        named["target_url"] = "https://github.com/owner/repo/actions/runs/14"
        self.assertIsNone(labels.settled_status([named], None))
        self.assertIsNone(labels.settled_status([], run("pull_request")))
        unnamed = status(labels.SETTLED_STATUS, "success", 2)
        self.assertIs(unnamed, labels.settled_status([named, unnamed], None))

    def test_status_run_id_reads_only_a_run_url(self):
        self.assertIsNone(labels.status_run_id(None))
        self.assertIsNone(labels.status_run_id({"target_url": None}))
        self.assertIsNone(labels.status_run_id(
            {"target_url": "https://github.com/owner/repo/pull/7"}))
        self.assertEqual("42", labels.status_run_id(
            {"target_url": "https://github.com/owner/repo/actions/runs/42/job/1"}))

    def test_a_settle_without_a_target_names_no_run(self):
        gathered = self.gather([status(labels.SETTLED_STATUS, "success", 2)])
        self.assertIsNone(gathered["settled_ci_run"])

    def test_a_non_successful_settle_is_ignored(self):
        gathered = self.gather([status(labels.SETTLED_STATUS, "failure", 2)])
        self.assertIsNone(gathered["settled_ci"])

    def test_a_repository_without_the_cap_reads_no_settle(self):
        config = labels.Config(cap_status="")
        gathered = self.gather([status(labels.SETTLED_STATUS, "success", 2)], config)
        self.assertIsNone(gathered.get("settled_ci"))

    def test_the_context_matches_its_writer(self):
        with open(os.path.join(ROOT, "tools", "ci", "submit-agent-job.sh")) as handle:
            self.assertIn("context=" + labels.SETTLED_STATUS, handle.read())


class _Client:
    """Answers ``pulls/7`` with a clean detail and every other GET from a
    path-prefix table."""

    repo = "owner/repo"

    def __init__(self, answers):
        self.answers = answers

    def get(self, path):
        if path == "pulls/7":
            return {"number": 7, "mergeable": True, "mergeable_state": "clean",
                    "head": {"sha": "abc", "ref": "feature/x"}}
        for prefix, answer in self.answers.items():
            if path.startswith(prefix):
                return answer
        if "/artifacts?name=" in path:
            return {"artifacts": []}
        raise AssertionError("unexpected GET " + path)

    get_all = labels.StatusClient.get_all


if __name__ == "__main__":
    unittest.main()
