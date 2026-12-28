"""submit-agent-job.sh: the `submitted` output distinguishes a job from a non-job.

A skip and a rejection both exit 0, so a GitHub Actions caller cannot tell them
from a real submission by the step's success alone. The script writes
``submitted=true`` to ``$GITHUB_OUTPUT`` only when the controller created a job,
and ``submitted=false`` on the two exit-0 paths that create none (the controller
skipping the submission, or rejecting it because automated jobs are off), so the
round's retire step can archive a workstream that never got a job.
"""
import os
import stat
import subprocess
import tempfile
import unittest

_REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
_SCRIPT = os.path.join(_REPO_ROOT, "tools", "ci", "submit-agent-job.sh")

# A curl stand-in that answers with the body in $FAKE_BODY and HTTP 200, and
# records its arguments (the payload among them) in $CURL_LOG when it is set.
_FAKE_CURL = """#!/usr/bin/env bash
if [ -n "${CURL_LOG:-}" ]; then printf '%s\\n' "$@" >> "$CURL_LOG"; fi
printf '%s' "$FAKE_BODY"
printf '\\n%s' "${FAKE_STATUS:-200}"
"""


class SubmitAgentJobOutcomeTest(unittest.TestCase):
    """Runs the script against a scripted controller response and reads the output."""

    def setUp(self):
        self.dir = tempfile.TemporaryDirectory(prefix="submit-outcome-")
        self.addCleanup(self.dir.cleanup)
        bin_curl = os.path.join(self.dir.name, "curl")
        with open(bin_curl, "w") as f:
            f.write(_FAKE_CURL)
        os.chmod(bin_curl, os.stat(bin_curl).st_mode | stat.S_IXUSR)
        self.prompt = os.path.join(self.dir.name, "prompt.txt")
        with open(self.prompt, "w") as f:
            f.write("do the work")
        self.output = os.path.join(self.dir.name, "github_output")
        self.summary = os.path.join(self.dir.name, "step_summary")

    def submit(self, body, **extra_env):
        env = {k: v for k, v in os.environ.items()}
        env.update(PATH=self.dir.name + os.pathsep + env.get("PATH", ""),
                   FAKE_BODY=body, BRANCH="qa/defect-x", BASE_BRANCH="master",
                   CONTROLLER_URL="http://controller.invalid",
                   GITHUB_OUTPUT=self.output, GITHUB_STEP_SUMMARY=self.summary)
        env.update(extra_env)
        return subprocess.run(["bash", _SCRIPT, self.prompt], env=env,
                              capture_output=True, text=True, timeout=60)

    def outputs(self):
        if not os.path.exists(self.output):
            return []
        with open(self.output) as f:
            return [line.strip() for line in f if line.strip()]

    def test_a_created_job_reports_submitted_true(self):
        result = self.submit('{"ok":true,"jobId":"j1","workstreamId":"w1"}')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("submitted=true", self.outputs())

    def test_a_skipped_submission_reports_submitted_false(self):
        result = self.submit('{"skipped":true,"reason":"a newer job exists"}')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("submitted=false", self.outputs())
        self.assertNotIn("submitted=true", self.outputs())

    def _stub_gh(self, exit_code=0):
        """A gh stand-in that records its arguments in a file and exits with
        ``exit_code``."""
        self.gh_log = os.path.join(self.dir.name, "gh.log")
        bin_gh = os.path.join(self.dir.name, "gh")
        with open(bin_gh, "w") as f:
            f.write('#!/usr/bin/env bash\necho "$*" >> "%s"\nexit %d\n'
                    % (self.gh_log, exit_code))
        os.chmod(bin_gh, os.stat(bin_gh).st_mode | stat.S_IXUSR)

    def submit_marking_the_cap(self, body, gh_exit_code=0, sha="abc123"):
        self._stub_gh(gh_exit_code)
        return self.submit(body, CAP_STATUS_SHA=sha, GH_TOKEN="t",
                           GITHUB_REPOSITORY="o/r")

    _CAP_BODY = ('{"ok":true,"skipped":true,"reason":"Per-PR remediation cap of 10 '
                 'passes reached; auto-dispatch paused pending a person"}')

    def test_a_cap_skip_without_a_head_commit_marks_nothing(self):
        """A submitter that passes no CAP_STATUS_SHA (a non-remediation job)
        gets the plain skip, with no status call."""
        result = self.submit_marking_the_cap(self._CAP_BODY, sha="")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("submitted=false", self.outputs())
        self.assertFalse(os.path.exists(self.gh_log))

    def test_a_failed_status_post_is_a_warning_not_a_failure(self):
        result = self.submit_marking_the_cap(self._CAP_BODY, gh_exit_code=1)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("submitted=false", self.outputs())
        self.assertTrue(os.path.exists(self.gh_log))
        self.assertIn("::warning::Could not set the remediation-cap status on abc123",
                      result.stdout)
        self.assertNotIn("::notice::Marked", result.stdout)

    def test_a_cap_skip_marks_the_head_commit(self):
        result = self.submit_marking_the_cap(
            '{"ok":true,"skipped":true,"reason":"Per-PR remediation cap of 10 passes '
            'reached; auto-dispatch paused pending a person"}')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("submitted=false", self.outputs())
        with open(self.gh_log) as f:
            call = f.read()
        self.assertIn("/repos/o/r/statuses/abc123", call)
        self.assertIn("state=failure", call)
        self.assertIn("context=remediation-cap", call)

    def test_a_dependent_repo_skip_marks_the_head_commit_as_a_companion(self):
        """The controller skips the review of a branch another repository's
        workstream owns; the head is marked so the labeller shows ci: companion
        rather than claiming a review agent was sent."""
        result = self.submit_marking_the_cap(
            '{"skipped":true,"matchedAsDependentRepo":true,"workstreamId":"ws-9"}')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("submitted=false", self.outputs())
        with open(self.gh_log) as f:
            call = f.read()
        self.assertIn("/repos/o/r/statuses/abc123", call)
        self.assertIn("state=success", call)
        self.assertIn("context=dependent-repo", call)
        self.assertIn("ws-9", call)
        self.assertNotIn("context=remediation-cap", call)

    def test_another_skip_does_not_mark_the_head_commit(self):
        result = self.submit_marking_the_cap('{"skipped":true,"reason":"a newer job exists"}')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertFalse(os.path.exists(self.gh_log))

    def _status_calls(self):
        with open(self.gh_log) as f:
            return f.read()

    def test_a_created_job_marks_the_head_commit_submitted(self):
        """The labeller shows ci: auto-review/ci: auto-fix only once a job is
        recorded on the head commit as submitted."""
        result = self.submit_marking_the_cap('{"ok":true,"jobId":"j1"}')
        self.assertEqual(0, result.returncode, result.stderr)
        calls = self._status_calls()
        self.assertIn("/repos/o/r/statuses/abc123", calls)
        self.assertIn("context=remediation-submitted", calls)
        self.assertIn("state=success", calls)

    def test_a_refusal_for_automated_jobs_off_marks_no_agent_sent(self):
        result = self.submit_marking_the_cap('{"automated":true,"ok":false}')
        self.assertEqual(0, result.returncode, result.stderr)
        calls = self._status_calls()
        self.assertIn("context=remediation-submitted", calls)
        self.assertIn("state=failure", calls)
        self.assertIn("Automated jobs are off", calls)

    def test_a_response_without_a_job_marks_no_agent_sent(self):
        result = self.submit_marking_the_cap('{"ok":false,"error":"No agents connected"}')
        self.assertNotEqual(0, result.returncode, result.stderr)
        calls = self._status_calls()
        self.assertIn("context=remediation-submitted", calls)
        self.assertIn("state=failure", calls)
        self.assertIn("No agents connected", calls)

    def test_a_cap_skip_records_the_cap_not_a_submission(self):
        result = self.submit_marking_the_cap(self._CAP_BODY)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertNotIn("context=remediation-submitted", self._status_calls())

    def test_an_already_reviewed_skip_marks_no_agent_sent(self):
        """The controller skips a pass that already ran on this commit; no job
        exists, so the head records that nobody was sent."""
        result = self.submit_marking_the_cap(
            '{"ok":true,"skipped":true,"reason":"The last remediation pass of this '
            'kind already ran on commit abc123 and no review thread has opened since"}')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("submitted=false", self.outputs())
        calls = self._status_calls()
        self.assertIn("/repos/o/r/statuses/abc123", calls)
        self.assertIn("context=remediation-submitted", calls)
        self.assertIn("state=failure", calls)
        self.assertIn("already ran on commit", calls)
        self.assertNotIn("context=remediation-cap", calls)

    def test_an_unavailable_state_skip_marks_no_agent_sent(self):
        result = self.submit_marking_the_cap(
            '{"ok":true,"skipped":true,"reason":"Remediation state could not be read; '
            'refusing automated submission until it can be read again"}')
        self.assertEqual(0, result.returncode, result.stderr)
        calls = self._status_calls()
        self.assertIn("context=remediation-submitted", calls)
        self.assertIn("state=failure", calls)
        self.assertIn("could not be read", calls)

    def test_the_controllers_newer_job_skip_marks_nothing(self):
        """The controller's own wording of the newer-job skip: an agent is
        working, so nothing is recorded."""
        result = self.submit_marking_the_cap(
            '{"ok":true,"skipped":true,"reason":"Newer job exists on this workstream"}')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertFalse(os.path.exists(self.gh_log))

    def test_a_dependent_repo_skip_is_not_marked_as_no_agent_sent(self):
        result = self.submit_marking_the_cap(
            '{"skipped":true,"reason":"owned elsewhere","matchedAsDependentRepo":true}')
        self.assertEqual(0, result.returncode, result.stderr)
        calls = self._status_calls()
        self.assertIn("context=dependent-repo", calls)
        self.assertNotIn("context=remediation-submitted", calls)

    def test_a_rejected_automated_submission_reports_submitted_false(self):
        result = self.submit('{"automated":true,"ok":false}')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("submitted=false", self.outputs())
        self.assertNotIn("submitted=true", self.outputs())

    def test_a_no_agents_response_reports_submitted_false(self):
        # The controller answers HTTP 200 {"ok":false,"error":"No agents
        # connected"} when no worker is connected. That is neither a skip nor an
        # automated rejection, so the script must not mistake it for a created
        # job: it reports submitted=false and fails the step so the caller
        # retires the workstream it just registered.
        result = self.submit('{"ok":false,"error":"No agents connected"}')
        self.assertNotEqual(0, result.returncode, result.stderr)
        self.assertIn("submitted=false", self.outputs())
        self.assertNotIn("submitted=true", self.outputs())

    def test_a_200_without_a_job_id_reports_submitted_false(self):
        # A 200 that carries ok:true but no jobId still created nothing; the
        # script must not emit submitted=true on the strength of the status code
        # alone.
        result = self.submit('{"ok":true}')
        self.assertNotEqual(0, result.returncode, result.stderr)
        self.assertIn("submitted=false", self.outputs())
        self.assertNotIn("submitted=true", self.outputs())

    # No review coming: when the controller dispatches no review for a pass
    # whose gates passed it starts the test run itself (settledCi). The head is
    # then marked settled-ci (ci: full tests), never as a stop or a review.

    _ALREADY_RAN = ('"reason":"The last remediation pass of this kind already ran '
                    'on commit abc123 and no review thread has opened since"')

    def test_the_settle_request_is_sent_only_when_asked(self):
        log = os.path.join(self.dir.name, "curl.log")
        self.submit('{"ok":true,"jobId":"j1"}', CURL_LOG=log, SETTLE_WITHOUT_REVIEW="true")
        with open(log) as f:
            self.assertIn('"settleWithoutReview": true', f.read())
        os.remove(log)
        self.submit('{"ok":true,"jobId":"j1"}', CURL_LOG=log)
        with open(log) as f:
            self.assertNotIn("settleWithoutReview", f.read())

    def test_the_head_is_sent_as_the_reported_commit_not_the_trigger(self):
        """A conflict-resolution pass names its head only as CAP_STATUS_SHA. The
        head goes to the controller as reportedCommit, so the pass's outcome is
        reported only on that commit, and no triggerCommit is invented from it,
        which would change how the per-PR gate counts the pass."""
        log = os.path.join(self.dir.name, "curl.log")
        self.submit('{"ok":true,"jobId":"j1"}', CURL_LOG=log, CAP_STATUS_SHA="abc123",
                    REMEDIATION_PASS="true")
        with open(log) as f:
            sent = f.read()
        self.assertIn('"reportedCommit": "abc123"', sent)
        self.assertNotIn("triggerCommit", sent)
        os.remove(log)
        self.submit('{"ok":true,"jobId":"j1"}', CURL_LOG=log)
        with open(log) as f:
            self.assertNotIn("reportedCommit", f.read())

    def test_a_bad_settle_value_is_refused(self):
        result = self.submit('{"ok":true,"jobId":"j1"}', SETTLE_WITHOUT_REVIEW="yes")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("SETTLE_WITHOUT_REVIEW must be true or false", result.stderr)

    def test_an_off_switch_rejection_that_started_the_test_run_marks_settled(self):
        result = self.submit_marking_the_cap(
            '{"ok":false,"automated":true,"settledCi":"STARTED"}')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("submitted=false", self.outputs())
        calls = self._status_calls()
        self.assertIn("context=settled-ci", calls)
        self.assertIn("state=success", calls)
        self.assertIn("automated jobs are off", calls)
        self.assertNotIn("context=remediation-submitted", calls)

    def test_a_superseded_commit_is_marked_neither_settled_nor_stopped(self):
        """The controller started nothing because a newer commit replaced the
        one this run settled; that commit's own pipeline decides, so nothing
        is recorded on this one: no settled-ci and no failing submission."""
        for body in ('{"ok":true,"skipped":true,' + self._ALREADY_RAN + ',"settledCi":"SUPERSEDED"}',
                     '{"ok":false,"automated":true,"settledCi":"SUPERSEDED"}'):
            result = self.submit_marking_the_cap(body)
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertIn("submitted=false", self.outputs())
            self.assertFalse(os.path.exists(self.gh_log), body)
            self.assertIn("head has moved past this commit", result.stdout)

    def test_the_settled_status_names_the_run_that_settled(self):
        """The labeller matches a settlement to its validate run by the run id
        in the status's target URL, so an overlapping run's settlement on the
        same head commit cannot stand in for this run's."""
        self._stub_gh()
        result = self.submit('{"ok":false,"automated":true,"settledCi":"STARTED"}',
                             CAP_STATUS_SHA="abc123", GH_TOKEN="t", GITHUB_REPOSITORY="o/r",
                             GITHUB_RUN_ID="777", GITHUB_SERVER_URL="https://github.example")
        self.assertEqual(0, result.returncode, result.stderr)
        calls = self._status_calls()
        self.assertIn("context=settled-ci", calls)
        self.assertIn("target_url=https://github.example/o/r/actions/runs/777", calls)

    def test_a_settled_status_without_a_run_id_names_no_target(self):
        self._stub_gh()
        result = self.submit('{"ok":false,"automated":true,"settledCi":"STARTED"}',
                             CAP_STATUS_SHA="abc123", GH_TOKEN="t", GITHUB_REPOSITORY="o/r",
                             GITHUB_RUN_ID="")
        self.assertEqual(0, result.returncode, result.stderr)
        calls = self._status_calls()
        self.assertIn("context=settled-ci", calls)
        self.assertNotIn("target_url", calls)

    def test_an_off_switch_rejection_whose_test_run_failed_to_start_is_a_stop(self):
        result = self.submit_marking_the_cap(
            '{"ok":false,"automated":true,"settledCi":"FAILED"}')
        self.assertEqual(0, result.returncode, result.stderr)
        calls = self._status_calls()
        self.assertNotIn("context=settled-ci", calls)
        self.assertIn("context=remediation-submitted", calls)
        self.assertIn("state=failure", calls)

    def test_an_off_switch_rejection_of_a_companion_marks_it_a_companion(self):
        result = self.submit_marking_the_cap(
            '{"ok":false,"automated":true,"matchedAsDependentRepo":true,"workstreamId":"ws-9"}')
        self.assertEqual(0, result.returncode, result.stderr)
        calls = self._status_calls()
        self.assertIn("context=dependent-repo", calls)
        self.assertNotIn("context=remediation-submitted", calls)
        self.assertNotIn("context=settled-ci", calls)

    def test_an_already_ran_skip_that_started_the_test_run_marks_settled(self):
        """Only the companion branch moved: the primary head is the one the last
        pass reviewed, so the controller settled the loop and started the pair's
        test runs."""
        result = self.submit_marking_the_cap(
            '{"ok":true,"skipped":true,%s,"settledCi":"ALREADY_STARTED"}' % self._ALREADY_RAN)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("submitted=false", self.outputs())
        calls = self._status_calls()
        self.assertIn("context=settled-ci", calls)
        self.assertIn("state=success", calls)
        self.assertIn("already ran on this commit", calls)
        self.assertNotIn("context=remediation-submitted", calls)

    def test_an_already_ran_skip_without_a_started_run_is_still_a_stop(self):
        result = self.submit_marking_the_cap(
            '{"ok":true,"skipped":true,%s,"settledCi":"NOT_ATTEMPTED"}' % self._ALREADY_RAN)
        self.assertEqual(0, result.returncode, result.stderr)
        calls = self._status_calls()
        self.assertNotIn("context=settled-ci", calls)
        self.assertIn("context=remediation-submitted", calls)
        self.assertIn("state=failure", calls)

    def test_a_created_job_is_unchanged_by_the_settle_request(self):
        """With automated jobs on and a review dispatched, nothing settles."""
        result = self.submit_marking_the_cap('{"ok":true,"jobId":"j1"}')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("submitted=true", self.outputs())
        calls = self._status_calls()
        self.assertNotIn("context=settled-ci", calls)
        self.assertIn("context=remediation-submitted", calls)


    def test_an_in_flight_skip_of_a_companion_marks_no_agent_sent(self):
        """Work in flight on the branch (here on the workstream that owns it
        from another repository) means nobody was sent for this run's findings:
        the head is not marked a companion, it is marked as no agent sent."""
        result = self.submit_marking_the_cap(
            '{"ok":true,"skipped":true,"reason":"Submission refused: branch '
            'qa/defect-x of o/r (workstream ws-owner) is taken: work is already '
            'in flight on it: job j-running on workstream ws-owner",'
            '"refusal":"collision","blockingJobs":'
            '[{"jobId":"j-running","workstreamId":"ws-owner"}]}')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("submitted=false", self.outputs())
        calls = self._status_calls()
        self.assertNotIn("context=dependent-repo", calls)
        self.assertIn("context=remediation-submitted", calls)
        self.assertIn("state=failure", calls)
        self.assertIn("j-running", calls)

    def test_a_companion_with_an_unknown_owner_fails_the_step(self):
        """The controller could not look up the owner's pull request, so it
        decided nothing and answered 503: the step fails like any other
        controller error, and the head is not marked a companion, which would
        leave it waiting on a review nobody may be running."""
        self._stub_gh()
        result = self.submit(
            '{"ok":false,"error":"Whether workstream ws-owner has an open '
            'pull request could not be determined"}',
            FAKE_STATUS="503", CAP_STATUS_SHA="abc123", GH_TOKEN="t", GITHUB_REPOSITORY="o/r")
        self.assertNotEqual(0, result.returncode, result.stderr)
        self.assertIn("HTTP 503", result.stdout)
        self.assertNotIn("submitted=true", self.outputs())
        self.assertFalse(os.path.exists(self.gh_log) and "context=dependent-repo" in self._status_calls())

    def test_a_companion_dispatch_is_a_created_job_naming_the_owner(self):
        """A companion submission the controller dispatched on the owning
        workstream is a created job like any other, and the log names the
        owner."""
        result = self.submit_marking_the_cap(
            '{"ok":true,"jobId":"j1","workstreamId":"ws-owner",'
            '"matchedAsDependentRepo":true,"companionDispatch":true}')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("submitted=true", self.outputs())
        self.assertIn("workstream ws-owner of another repository", result.stdout)
        calls = self._status_calls()
        self.assertIn("context=remediation-submitted", calls)
        self.assertNotIn("context=dependent-repo", calls)

if __name__ == "__main__":
    unittest.main()
