"""The pull request labeller reports an agent at work only when one is.

``ci: auto-review`` and ``ci: auto-fix`` used to follow from a submit job that
succeeded, or from a staged ``auto-resolve-request`` artifact, so a pull request
kept them after the dispatched job ended BLOCKED or FAILED with nothing pushed,
after a submission the controller refused (automated jobs off) and after a
staged request whose submit never ran. These tests cover the commit statuses
that record each of those (``remediation-submitted``, ``remediation-outcome``,
``remediation-rejected``), the companion reading on a test run, and the rule
that an unknown mergeability is never reported ``ci: ready for review``. Kept
out of ``test_pr_status_labels.py`` because that file is near the line cap; it
loads the module the same way.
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


def stamp(minutes_ago):
    """A GitHub timestamp this many minutes before NOW."""
    return (NOW - datetime.timedelta(minutes=minutes_ago)).strftime(
        "%Y-%m-%dT%H:%M:%SZ")


def run(event, conclusion="success", attempt=3, finished=5):
    """A completed run that started 20 minutes before it finished."""
    return {"id": 1, "event": event, "status": "completed",
            "conclusion": conclusion, "run_attempt": attempt,
            "created_at": stamp(finished + 30),
            "run_started_at": stamp(finished + 20),
            "updated_at": stamp(finished), "head_branch": "feature/x"}


def job(name, conclusion="success"):
    return {"name": name, "conclusion": conclusion}


def status(context, state, minutes_ago, description="why"):
    return {"context": context, "state": state, "description": description,
            "created_at": stamp(minutes_ago)}


def check(name, conclusion):
    return {"id": 10 ** 6, "name": name, "conclusion": conclusion,
            "status": "completed"}


def facts(**extra):
    base = {"pr": {"number": 7, "mergeable_state": "clean",
                   "updated_at": stamp(3)},
            "check_runs": []}
    base.update(extra)
    return base


def review(*records):
    """A finished validate run whose review submitter succeeded."""
    return facts(validate_run=run("pull_request", attempt=1),
                 validate_jobs=[job("auto-review-submit")],
                 remediation=list(records))


def fix(*records, staged=True, test_jobs=(), finished=5):
    """A failed final test run with a fix request staged."""
    return facts(test_run=run("deployment", conclusion="failure",
                              finished=finished),
                 staged=staged, test_jobs=list(test_jobs),
                 remediation=list(records))


class BlockedOrFailedJobTest(unittest.TestCase):
    """The controller's remediation-outcome status ends the in-progress reading."""

    def test_a_blocked_review_needs_attention_with_the_agents_reason(self):
        state = labels.derive(review(
            status(labels.SUBMITTED_STATUS, "success", 8),
            status(labels.OUTCOME_STATUS, "failure", 2,
                   "BLOCKED (already_done): superseded by master")), NOW)
        self.assertEqual(labels.NEEDS_ATTENTION, state[0])
        self.assertIn("superseded by master", state[2])
        self.assertEqual(stamp(2), state[1])

    def test_a_failed_fix_needs_attention(self):
        state = labels.derive(fix(
            status(labels.SUBMITTED_STATUS, "success", 4),
            status(labels.OUTCOME_STATUS, "failure", 1,
                   "FAILED: the agent process exited")), NOW)
        self.assertEqual(labels.NEEDS_ATTENTION, state[0])
        self.assertIn("the agent process exited", state[2])

    def test_a_successful_submit_with_a_job_in_flight_stays_auto_review(self):
        state = labels.derive(review(
            status(labels.SUBMITTED_STATUS, "success", 3)), NOW)
        self.assertEqual(labels.AUTO_REVIEW, state[0])

    def test_a_successful_submit_with_a_job_in_flight_stays_auto_fix(self):
        state = labels.derive(fix(
            status(labels.SUBMITTED_STATUS, "success", 3)), NOW)
        self.assertEqual(labels.AUTO_FIX, state[0])

    def test_a_newer_submission_supersedes_an_earlier_outcome(self):
        """A re-run attempt sends a new agent after the first one blocked."""
        state = labels.derive(review(
            status(labels.OUTCOME_STATUS, "failure", 6),
            status(labels.SUBMITTED_STATUS, "success", 2)), NOW)
        self.assertEqual(labels.AUTO_REVIEW, state[0])

    def test_an_outcome_from_before_the_run_does_not_count(self):
        """A blocked review on the same commit, before the test run started,
        says nothing about the fix the test run sent."""
        state = labels.derive(fix(
            status(labels.OUTCOME_STATUS, "failure", 120)), NOW)
        self.assertEqual(labels.AUTO_FIX, state[0])

    def test_the_review_limit_still_wins(self):
        records = fix(status(labels.OUTCOME_STATUS, "failure", 1))
        records["capped"] = stamp(2)
        self.assertEqual(labels.REVIEW_LIMIT, labels.derive(records, NOW)[0])


class SubmitOutcomeTest(unittest.TestCase):
    """ci: auto-fix and ci: auto-review only when a job was actually submitted."""

    def test_a_staged_but_unsubmitted_request_needs_attention(self):
        state = labels.derive(fix(
            status(labels.REJECTED_STATUS, "failure", 2,
                   "auto-resolve was staged but not submitted")), NOW)
        self.assertEqual(labels.NEEDS_ATTENTION, state[0])
        self.assertIn("not submitted", state[2])

    def test_a_staged_request_with_no_submission_record_needs_attention(self):
        """The submit never ran (a failed step before it, a lost run): past the
        grace window, a staged artifact alone is no proof an agent was sent."""
        late = labels.SUBMIT_GRACE_MINUTES + 10
        state = labels.derive(fix(finished=late), NOW)
        self.assertEqual(labels.NEEDS_ATTENTION, state[0])
        self.assertIn("no submission was recorded", state[2])

    def test_a_staged_request_awaiting_its_submit_is_auto_fix(self):
        state = labels.derive(fix(finished=5), NOW)
        self.assertEqual(labels.AUTO_FIX, state[0])

    def test_a_refusal_because_automated_jobs_are_off_needs_attention(self):
        state = labels.derive(review(
            status(labels.SUBMITTED_STATUS, "failure", 2,
                   "Automated jobs are off on the controller; no agent was sent")),
            NOW)
        self.assertEqual(labels.NEEDS_ATTENTION, state[0])
        self.assertIn("Automated jobs are off", state[2])

    def test_a_python_fix_job_refused_needs_attention(self):
        state = labels.derive(fix(
            status(labels.SUBMITTED_STATUS, "failure", 2, "No agent job was created"),
            staged=False, test_jobs=[job("auto-resolve-python-submit")]), NOW)
        self.assertEqual(labels.NEEDS_ATTENTION, state[0])

    def test_a_submitter_job_with_no_record_keeps_auto_review(self):
        """The submit job confirmed the hand-off itself; a status post that
        failed (a warning in the job) must not hide a working agent."""
        self.assertEqual(labels.AUTO_REVIEW, labels.derive(review(), NOW)[0])

    def test_no_cap_status_disables_the_readings(self):
        """A repository without the FlowTree remediation statuses keeps the
        staged-artifact reading: nothing records a submission there."""
        config = labels.Config(cap_status="")
        self.assertEqual((), config.remediation_statuses())
        late = labels.SUBMIT_GRACE_MINUTES + 10
        self.assertEqual(labels.AUTO_FIX,
                         labels.derive(fix(finished=late), NOW, config)[0])


class CompanionTest(unittest.TestCase):

    def test_a_companions_failed_test_run_waits_on_its_owner(self):
        records = fix()
        records["dependent"] = True
        state = labels.derive(records, NOW)
        self.assertEqual(labels.COMPANION, state[0])
        self.assertIn("owning repository", state[2])

    def test_a_companion_with_nothing_staged_still_waits_on_its_owner(self):
        """No request artifact and no submitter: the dependent status alone
        says the owning repository handles the fix."""
        records = fix(staged=False)
        records["dependent"] = True
        state = labels.derive(records, NOW)
        self.assertEqual(labels.COMPANION, state[0])

    def test_a_failed_run_with_nothing_staged_and_no_companion_needs_attention(self):
        state = labels.derive(fix(staged=False, finished=120), NOW)
        self.assertEqual(labels.NEEDS_ATTENTION, state[0])
        self.assertIn("no agent was sent", state[2])


class ConflictOutcomeTest(unittest.TestCase):

    def test_a_blocked_conflict_job_is_no_longer_in_flight(self):
        statuses = [status(labels.OUTCOME_STATUS, "failure", 1),
                    status(labels.CONFLICT_STATUS, "pending", 30)]
        self.assertFalse(labels.conflict_resolving(statuses))

    def test_an_outcome_older_than_the_dispatch_does_not_count(self):
        statuses = [status(labels.CONFLICT_STATUS, "pending", 5),
                    status(labels.OUTCOME_STATUS, "failure", 60)]
        self.assertTrue(labels.conflict_resolving(statuses))


class UnknownMergeabilityTest(unittest.TestCase):
    """GitHub computes mergeability lazily; unknown is never ready."""

    PASSED = [check("All Checks", "success"), check("Test Checks", "success")]

    def test_an_unknown_mergeable_state_is_not_ready(self):
        state = labels.derive(facts(
            pr={"number": 7, "mergeable": None, "mergeable_state": "unknown"},
            test_run=run("deployment"), check_runs=self.PASSED), NOW)
        self.assertNotEqual(labels.READY, state[0])
        self.assertEqual(labels.VALIDATING, state[0])

    def test_an_unknown_state_keeps_an_earlier_conflict_verdict(self):
        state = labels.derive(facts(
            pr={"number": 7, "mergeable": None, "mergeable_state": "unknown"},
            test_run=run("deployment"), check_runs=self.PASSED,
            current_labels=[labels.NEEDS_ATTENTION]), NOW)
        self.assertEqual(labels.NEEDS_ATTENTION, state[0])

    def test_unknown_is_not_ready_without_a_test_stage_either(self):
        config = labels.Config(expect_test_run=False)
        state = labels.derive(facts(
            pr={"number": 7, "mergeable_state": "unknown"},
            validate_run=run("pull_request", attempt=1),
            check_runs=self.PASSED), NOW, config)
        self.assertNotEqual(labels.READY, state[0])

    def test_a_settled_clean_state_is_ready(self):
        state = labels.derive(facts(
            pr={"number": 7, "mergeable": True, "mergeable_state": "clean"},
            test_run=run("deployment"), check_runs=self.PASSED), NOW)
        self.assertEqual(labels.READY, state[0])

    def test_gather_rereads_the_pull_request_until_mergeability_settles(self):
        answers = [{"number": 7, "mergeable": None, "mergeable_state": "unknown"},
                   {"number": 7, "mergeable": False, "mergeable_state": "dirty"}]
        client = _Client(answers)
        slept = []
        detail = labels.read_detail(client, 7, slept.append)
        self.assertEqual("dirty", detail["mergeable_state"])
        self.assertEqual([labels.MERGEABILITY_POLL_SECONDS], slept)

    def test_gather_gives_up_after_the_polls(self):
        unknown = {"number": 7, "mergeable": None, "mergeable_state": "unknown"}
        client = _Client([unknown] * (labels.MERGEABILITY_POLLS + 1))
        slept = []
        detail = labels.read_detail(client, 7, slept.append)
        self.assertTrue(labels.mergeability_unknown(detail))
        self.assertEqual(labels.MERGEABILITY_POLLS, len(slept))


class GatherOutcomeTest(unittest.TestCase):

    def test_gather_reads_the_newest_record_of_each_context(self):
        validate = dict(run("pull_request", attempt=1), id=14)
        newest_outcome = status(labels.OUTCOME_STATUS, "failure", 1, "blocked")
        client = _Client([{"number": 7}], {
            "actions/workflows/": {"workflow_runs": [validate]},
            "commits/abc/check-runs": {"check_runs": []},
            "commits/abc/statuses": [
                newest_outcome,
                status(labels.SUBMITTED_STATUS, "success", 4),
                status(labels.OUTCOME_STATUS, "success", 9)],
            "actions/runs/14/jobs": {"jobs": [job("auto-review-submit")]},
        })
        pr = {"number": 7, "labels": [{"name": labels.AUTO_REVIEW}],
              "head": {"sha": "abc", "ref": "feature/x",
                       "repo": {"full_name": "owner/repo"}}}
        gathered = labels.gather(client, pr, sleep=lambda seconds: None)
        self.assertIn(newest_outcome, gathered["remediation"])
        self.assertEqual(2, len(gathered["remediation"]))
        self.assertEqual([labels.AUTO_REVIEW], gathered["current_labels"])
        self.assertEqual(labels.NEEDS_ATTENTION, labels.derive(gathered, NOW)[0])

    def test_gather_reads_the_head_from_the_final_detail(self):
        """A push during the mergeability re-reads moves the head: the runs and
        statuses are read for the new head, not the listed one."""
        client = _Client([
            {"number": 7, "mergeable": None, "mergeable_state": "unknown",
             "head": {"sha": "old", "ref": "feature/x"}},
            {"number": 7, "mergeable": True, "mergeable_state": "clean",
             "head": {"sha": "new", "ref": "feature/x"}}], {
            "actions/workflows/": {"workflow_runs": []},
            "commits/new/check-runs": {"check_runs": []},
            "commits/new/statuses": [],
        })
        pr = {"number": 7, "labels": [],
              "head": {"sha": "old", "ref": "feature/x",
                       "repo": {"full_name": "owner/repo"}}}
        gathered = labels.gather(client, pr, sleep=lambda seconds: None)
        self.assertEqual("clean", gathered["pr"]["mergeable_state"])
        self.assertIsNone(gathered["test_run"])


class ConfigOutcomeTest(unittest.TestCase):

    def test_the_contexts_match_their_writers(self):
        with open(os.path.join(ROOT, "tools", "ci", "submit-agent-job.sh")) as handle:
            self.assertIn("context=" + labels.SUBMITTED_STATUS, handle.read())
        with open(os.path.join(ROOT, "tools", "ci", "submit-staged-request.sh")) as handle:
            self.assertIn("context=" + labels.REJECTED_STATUS, handle.read())
        reporter = os.path.join(
            ROOT, "flowtree", "runtime", "src", "main", "java", "io", "flowtree",
            "controller", "RemediationOutcomeReporter.java")
        with open(reporter) as handle:
            self.assertIn('"%s"' % labels.OUTCOME_STATUS, handle.read())

    def test_from_env_follows_the_cap_status(self):
        self.assertEqual((), labels.Config.from_env({"CAP_STATUS": ""})
                         .remediation_statuses())
        self.assertEqual(
            (labels.SUBMITTED_STATUS, labels.OUTCOME_STATUS, labels.REJECTED_STATUS,
             labels.OWNER_ACTION_STATUS),
            labels.Config.from_env({"CAP_STATUS": "remediation-cap"})
            .remediation_statuses())


class _Client:
    """Answers ``pulls/7`` from a list of successive details and every other
    GET from a path-prefix table."""

    repo = "owner/repo"

    def __init__(self, details, answers=None):
        self.details = list(details)
        self.answers = answers or {}

    def get(self, path):
        if path == "pulls/7":
            return self.details.pop(0) if len(self.details) > 1 else self.details[0]
        for prefix, answer in self.answers.items():
            if path.startswith(prefix):
                return answer
        if "/artifacts?name=" in path:
            return {"artifacts": []}
        raise AssertionError("unexpected GET " + path)

    get_all = labels.StatusClient.get_all


if __name__ == "__main__":
    unittest.main()
