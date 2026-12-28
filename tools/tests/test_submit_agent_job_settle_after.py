"""submit-agent-job.sh: a settlement held back until a slower gate has passed.

auto-review-submit does not wait for ``deploy-rehearsal`` (it runs for up to
90 minutes, and waiting would hold every review that long), yet a validate run
whose rehearsal failed must never have its test run started or its head marked
``settled-ci``. ``SETTLE_AFTER_JOB`` names that job. The submission goes to the
controller without ``settleWithoutReview``; a review the controller dispatches
goes ahead at once. Only when no review is coming (a settled repeat, or a
refusal because automated jobs are off) does the script wait for the named job
of this workflow run, and ask the controller again, now with
``settleWithoutReview``, only when that job succeeded. Any other conclusion,
including one it cannot read, records the submission as stopped.
"""
import json
import os
import stat
import subprocess
import tempfile
import unittest

_REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
_SCRIPT = os.path.join(_REPO_ROOT, "tools", "ci", "submit-agent-job.sh")

# A curl stand-in that answers the Nth call with the body in $FAKE_BODY_<N>
# (or the last one given), records each payload, and answers HTTP 200.
_FAKE_CURL = """#!/usr/bin/env bash
n=$(( $(cat "$CURL_COUNT" 2>/dev/null || echo 0) + 1 ))
echo "$n" > "$CURL_COUNT"
while [ "$#" -gt 0 ]; do
    if [ "$1" = "-d" ]; then printf '%s\\n----\\n' "$2" >> "$CURL_LOG"; shift; fi
    shift
done
var="FAKE_BODY_$n"
body="${!var:-}"
if [ -z "$body" ]; then body="$FAKE_BODY_LAST"; fi
printf '%s' "$body"
printf '\\n200'
"""

# A gh stand-in: a jobs listing answers with the next line of $FAKE_JOBS_FILE
# (repeating the last), every other call is logged as a status write.
_FAKE_GH = """#!/usr/bin/env bash
case "$*" in
    *actions/runs/*/jobs*)
        echo "$*" >> "$GH_RUNS_LOG"
        n=$(( $(cat "$GH_RUNS_COUNT" 2>/dev/null || echo 0) + 1 ))
        echo "$n" > "$GH_RUNS_COUNT"
        line=$(sed -n "${n}p" "$FAKE_JOBS_FILE")
        if [ -z "$line" ]; then line=$(tail -1 "$FAKE_JOBS_FILE"); fi
        printf '%s' "$line"
        ;;
    *)
        echo "$*" >> "$GH_LOG"
        ;;
esac
"""

_REHEARSAL = "Deploy rehearsal"

_SETTLED_SKIP = json.dumps({"ok": True, "skipped": True, "settled": True,
                            "reason": "The last remediation pass of this kind already ran on commit "
                                      "abc123 without a change to review and no review thread has "
                                      "opened since"})
_STARTED_SKIP = json.dumps({"ok": True, "skipped": True, "settled": True,
                            "reason": "already ran", "settledCi": "STARTED"})
_OFF = json.dumps({"ok": False, "automated": True,
                   "error": "Automated job submissions are currently disabled"})
_OFF_STARTED = json.dumps({"ok": False, "automated": True, "settledCi": "STARTED"})


def _jobs(status, conclusion=None, name=_REHEARSAL):
    return json.dumps({"total_count": 2, "jobs": [
        {"name": "Build", "status": "completed", "conclusion": "success"},
        {"name": name, "status": status, "conclusion": conclusion}]})


class SettleAfterJobTest(unittest.TestCase):
    """Runs the script against scripted controller and GitHub answers."""

    def setUp(self):
        self.dir = tempfile.TemporaryDirectory(prefix="settle-after-")
        self.addCleanup(self.dir.cleanup)
        for name, body in (("curl", _FAKE_CURL), ("gh", _FAKE_GH)):
            path = os.path.join(self.dir.name, name)
            with open(path, "w") as f:
                f.write(body)
            os.chmod(path, os.stat(path).st_mode | stat.S_IXUSR)
        self.prompt = self._path("prompt.txt")
        with open(self.prompt, "w") as f:
            f.write("review the branch")

    def _path(self, name):
        return os.path.join(self.dir.name, name)

    def submit(self, bodies, jobs, **extra_env):
        with open(self._path("jobs.txt"), "w") as f:
            f.write("\n".join(jobs) + "\n")
        env = dict(os.environ)
        env.update(PATH=self.dir.name + os.pathsep + env.get("PATH", ""),
                   BRANCH="feature/x", BASE_BRANCH="master",
                   CONTROLLER_URL="http://controller.invalid",
                   CURL_LOG=self._path("curl.log"), CURL_COUNT=self._path("curl.count"),
                   GH_LOG=self._path("gh.log"), GH_RUNS_LOG=self._path("runs.log"),
                   GH_RUNS_COUNT=self._path("runs.count"), FAKE_JOBS_FILE=self._path("jobs.txt"),
                   FAKE_BODY_LAST=bodies[-1], GITHUB_OUTPUT=self._path("out"),
                   GITHUB_STEP_SUMMARY=self._path("summary"),
                   CAP_STATUS_SHA="abc123", GH_TOKEN="t", GITHUB_REPOSITORY="o/r",
                   GITHUB_RUN_ID="42", REMEDIATION_PASS="true", TRIGGER_COMMIT="abc123",
                   SETTLE_WITHOUT_REVIEW="true", SETTLE_AFTER_JOB=_REHEARSAL,
                   SETTLE_AFTER_POLL_SECONDS="0", CI_GH_API_RETRY_DELAY="0")
        for i, body in enumerate(bodies, start=1):
            env["FAKE_BODY_%d" % i] = body
        env.update(extra_env)
        return subprocess.run(["bash", _SCRIPT, self.prompt], env=env,
                              capture_output=True, text=True, timeout=60)

    def payloads(self):
        if not os.path.exists(self._path("curl.log")):
            return []
        with open(self._path("curl.log")) as f:
            return [json.loads(p) for p in f.read().split("\n----\n") if p.strip()]

    def statuses(self):
        if not os.path.exists(self._path("gh.log")):
            return ""
        with open(self._path("gh.log")) as f:
            return f.read()

    def outputs(self):
        with open(self._path("out")) as f:
            return [line.strip() for line in f if line.strip()]

    def test_a_dispatched_review_is_not_held(self):
        result = self.submit(['{"ok":true,"jobId":"j1","workstreamId":"w1"}'],
                             [_jobs("in_progress")])
        self.assertEqual(0, result.returncode, result.stderr)
        payloads = self.payloads()
        self.assertEqual(1, len(payloads))
        self.assertNotIn("settleWithoutReview", payloads[0])
        self.assertTrue(payloads[0]["gatesPassed"], "the pass is known for a clean review")
        self.assertFalse(os.path.exists(self._path("runs.log")), "nothing waits on the rehearsal")
        self.assertIn("submitted=true", self.outputs())

    def test_a_settled_repeat_settles_after_the_rehearsal_passed(self):
        result = self.submit([_SETTLED_SKIP, _STARTED_SKIP],
                             [_jobs("in_progress"), _jobs("completed", "success")])
        self.assertEqual(0, result.returncode, result.stderr)
        payloads = self.payloads()
        self.assertEqual(2, len(payloads))
        self.assertNotIn("settleWithoutReview", payloads[0])
        self.assertTrue(payloads[1]["settleWithoutReview"])
        self.assertIn("/repos/o/r/actions/runs/42/jobs", open(self._path("runs.log")).read())
        self.assertIn("context=settled-ci", self.statuses())
        self.assertNotIn("context=remediation-submitted", self.statuses())

    def test_a_failed_rehearsal_never_settles(self):
        result = self.submit([_SETTLED_SKIP, _STARTED_SKIP],
                             [_jobs("in_progress"), _jobs("completed", "failure")])
        self.assertEqual(0, result.returncode, result.stderr)
        payloads = self.payloads()
        self.assertEqual(1, len(payloads), "the controller is not asked to start the test run")
        self.assertNotIn("settleWithoutReview", payloads[0])
        self.assertNotIn("context=settled-ci", self.statuses())
        self.assertIn("context=remediation-submitted", self.statuses())
        self.assertIn("state=failure", self.statuses())
        self.assertIn(_REHEARSAL, self.statuses())
        self.assertIn("submitted=false", self.outputs())

    def test_an_unreadable_or_missing_job_never_settles(self):
        for jobs in ("not json", _jobs("completed", "success", name="Something else")):
            for name in ("curl.log", "curl.count", "gh.log", "runs.count"):
                if os.path.exists(self._path(name)):
                    os.remove(self._path(name))
            result = self.submit([_SETTLED_SKIP, _STARTED_SKIP], [jobs])
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual(1, len(self.payloads()), jobs)
            self.assertNotIn("context=settled-ci", self.statuses())
            self.assertIn("context=remediation-submitted", self.statuses())

    def test_a_rehearsal_that_outlasts_the_wait_never_settles(self):
        result = self.submit([_SETTLED_SKIP, _STARTED_SKIP], [_jobs("in_progress")],
                             SETTLE_AFTER_TIMEOUT_SECONDS="0")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(1, len(self.payloads()))
        self.assertNotIn("context=settled-ci", self.statuses())
        self.assertIn("context=remediation-submitted", self.statuses())

    def test_an_off_switch_refusal_settles_only_after_the_rehearsal_passed(self):
        result = self.submit([_OFF, _OFF_STARTED], [_jobs("completed", "success")])
        self.assertEqual(0, result.returncode, result.stderr)
        payloads = self.payloads()
        self.assertEqual(2, len(payloads))
        self.assertNotIn("settleWithoutReview", payloads[0])
        self.assertTrue(payloads[1]["settleWithoutReview"])
        self.assertIn("context=settled-ci", self.statuses())

        for name in ("curl.log", "curl.count", "gh.log", "runs.count"):
            os.remove(self._path(name))
        result = self.submit([_OFF, _OFF_STARTED], [_jobs("completed", "cancelled")])
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(1, len(self.payloads()))
        self.assertNotIn("context=settled-ci", self.statuses())
        self.assertIn("context=remediation-submitted", self.statuses())

    def test_a_skip_that_does_not_settle_waits_for_nothing(self):
        cap = json.dumps({"ok": True, "skipped": True, "settled": False,
                          "reason": "Per-PR remediation cap of 10 passes reached"})
        result = self.submit([cap], [_jobs("completed", "success")])
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(1, len(self.payloads()))
        self.assertFalse(os.path.exists(self._path("runs.log")))
        self.assertIn("context=remediation-cap", self.statuses())

    def test_a_companion_answer_waits_for_nothing(self):
        companion_skip = json.dumps({"ok": True, "skipped": True, "settled": True,
                                     "matchedAsDependentRepo": True, "workstreamId": "w-owner",
                                     "reason": "Branch belongs to a dependent repository"})
        companion_off = json.dumps({"ok": False, "automated": True,
                                    "matchedAsDependentRepo": True, "workstreamId": "w-owner"})
        for body in (companion_skip, companion_off):
            for name in ("curl.log", "curl.count", "gh.log", "runs.log", "runs.count"):
                if os.path.exists(self._path(name)):
                    os.remove(self._path(name))
            result = self.submit([body], [_jobs("in_progress")])
            self.assertEqual(0, result.returncode, result.stderr)
            payloads = self.payloads()
            self.assertEqual(1, len(payloads), body)
            self.assertNotIn("settleWithoutReview", payloads[0])
            self.assertFalse(os.path.exists(self._path("runs.log")),
                             "a companion never waits on the rehearsal")
            self.assertNotIn("context=settled-ci", self.statuses())
            self.assertIn("submitted=false", self.outputs())

    def test_without_settle_after_job_the_settlement_is_asked_for_at_once(self):
        result = self.submit([_STARTED_SKIP], [_jobs("in_progress")], SETTLE_AFTER_JOB="")
        self.assertEqual(0, result.returncode, result.stderr)
        payloads = self.payloads()
        self.assertEqual(1, len(payloads))
        self.assertTrue(payloads[0]["settleWithoutReview"])
        self.assertFalse(os.path.exists(self._path("runs.log")))


class AutoReviewSubmitWiringTest(unittest.TestCase):
    """auto-review-submit holds its settlement for deploy-rehearsal."""

    def setUp(self):
        import yaml
        with open(os.path.join(_REPO_ROOT, ".github", "workflows", "analysis.yaml")) as f:
            self.jobs = yaml.safe_load(f)["jobs"]

    def test_the_submission_names_the_rehearsal_job(self):
        submit = self.jobs["auto-review-submit"]
        step = [s for s in submit["steps"] if s.get("name") == "Submit agent job"][0]
        self.assertEqual(self.jobs["deploy-rehearsal"]["name"], step["env"]["SETTLE_AFTER_JOB"])
        self.assertEqual("read", submit["permissions"]["actions"])
        self.assertNotIn("deploy-rehearsal", submit["needs"])
        self.assertGreaterEqual(int(submit["timeout-minutes"]),
                                int(self.jobs["deploy-rehearsal"]["timeout-minutes"]))

    def test_a_staged_request_cannot_name_the_job(self):
        with open(os.path.join(_REPO_ROOT, "tools", "ci", "submit-staged-request.sh")) as f:
            body = f.read()
        loop = body[body.index('case "$key" in'):]
        loop = loop[:loop.index("esac")]
        self.assertNotIn("SETTLE_AFTER", loop)


if __name__ == "__main__":
    unittest.main()
