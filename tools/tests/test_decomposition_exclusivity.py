"""Never two goal-decomposition jobs at once on one workstream.

A decomposition round's workflow run only submits the agent job and ends in
seconds, while the job works for many minutes. Serialising the runs with a
concurrency group therefore does not stop a second trigger, arriving while the
first job is still working, from submitting a second job beside it: both agents
read the same plan and file the same tasks twice. Three layers close that:

* ``wait-for-idle-workstream.sh`` holds the run's concurrency slot until the
  workstream has no job pending or running (``workstream-idle.sh`` with
  ``FAIL_CLOSED=true``, so an unreadable answer counts as busy);
* ``submit-agent-job.sh`` with ``REFUSE_IF_IN_FLIGHT=true`` asks again just
  before submitting, submits nothing when a job is in flight, and sends
  ``refuseIfInFlight`` so the controller repeats the check atomically;
* the controller itself (``InFlightSubmissionGuard``, pinned by
  ``InFlightRefusalSubmitTest`` in flowtree/runtime).

The scripts run here for real against a stateful stand-in for the controller
that models that atomic refusal; the workflow's wiring is read from the YAML.
"""

import json
import os
import subprocess
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

import yaml

_REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
_CI = os.path.join(_REPO_ROOT, "tools", "ci")
_WORKFLOW = os.path.join(_REPO_ROOT, ".github", "workflows", "goal-decomposition.yaml")

_REPO_URL = "git@github.com:example/app.git"
_BRANCH = "orchestration/goal-decomposition"
_WORKSTREAM = "ws-decompose"


class _Controller:
    """A stateful stand-in for the controller's workstream and submit endpoints.

    ``jobs`` maps a job id to ``"SUBMITTED"`` or ``"STARTED"``. A submission
    that sets ``refuseIfInFlight`` is checked and recorded under one lock, as
    the real controller does, so two arriving together produce one job.
    ``registered`` controls whether the workstream appears in the listing,
    ``broken`` makes every read answer HTTP 500, and ``hide_jobs`` makes the
    job views read empty while submission still sees the jobs (another
    submission arriving between a caller's check and its own).
    """

    def __init__(self, registered=True, broken=False):
        self.jobs = {}
        self.registered = registered
        self.broken = broken
        self.hide_jobs = False
        self.posts = []
        self.lock = threading.Lock()
        stub = self

        class Handler(BaseHTTPRequestHandler):
            def _reply(self, status, payload):
                data = json.dumps(payload).encode()
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def do_GET(self):
                url = urlparse(self.path)
                if stub.broken:
                    return self._reply(500, {"ok": False})
                if url.path == "/api/workstreams":
                    query = parse_qs(url.query)
                    listed = [{"workstreamId": _WORKSTREAM, "defaultBranch": _BRANCH,
                               "repoUrl": _REPO_URL}] if stub.registered else []
                    if query.get("repoUrl") != [_REPO_URL]:
                        listed = []
                    return self._reply(200, listed)
                for view, status in (("active", "STARTED"), ("pending", "SUBMITTED")):
                    if url.path == "/api/workstreams/%s/jobs/%s" % (_WORKSTREAM, view):
                        with stub.lock:
                            rows = [] if stub.hide_jobs else [
                                {"jobId": j} for j, s in stub.jobs.items() if s == status]
                        return self._reply(200, rows)
                return self._reply(404, {"ok": False})

            def do_POST(self):
                length = int(self.headers.get("Content-Length", "0"))
                body = json.loads(self.rfile.read(length) or b"{}")
                stub.posts.append(body)
                if urlparse(self.path).path != "/api/submit":
                    return self._reply(404, {"ok": False})
                with stub.lock:
                    if body.get("refuseIfInFlight") is True and stub.jobs:
                        in_flight = sorted(stub.jobs)[0]
                        return self._reply(200, {
                            "ok": True, "skipped": True, "inFlightJobId": in_flight,
                            "reason": "A job is already in flight on this workstream (%s)" % in_flight})
                    job_id = "job-%d" % (len(stub.jobs) + 1)
                    stub.jobs[job_id] = "SUBMITTED"
                return self._reply(200, {"ok": True, "jobId": job_id, "workstreamId": _WORKSTREAM})

            def log_message(self, *args):
                pass

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.url = "http://127.0.0.1:%d" % self.server.server_address[1]
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def close(self):
        self.server.shutdown()
        self.server.server_close()


class _Case(unittest.TestCase):
    """Runs the CI scripts against a fresh controller stand-in."""

    def controller(self, **kwargs):
        stub = _Controller(**kwargs)
        self.addCleanup(stub.close)
        return stub

    def run_script(self, script, stub, *args, **env):
        tmp = tempfile.mkdtemp(prefix="decompose-")
        output = os.path.join(tmp, "github-output")
        full = {k: v for k, v in os.environ.items()
                if k not in ("WORKSTREAM_ID", "REPO_URL", "BRANCH", "FAIL_CLOSED",
                             "REFUSE_IF_IN_FLIGHT", "GITHUB_STEP_SUMMARY")}
        full.update(CONTROLLER_URL=stub.url, GITHUB_OUTPUT=output)
        full.update(env)
        result = subprocess.run(["bash", os.path.join(_CI, script)] + list(args), env=full,
                                capture_output=True, text=True, timeout=60)
        outputs = {}
        if os.path.exists(output):
            with open(output) as f:
                outputs = dict(line.split("=", 1) for line in f.read().splitlines() if "=" in line)
        return result.returncode, outputs, result.stdout + result.stderr

    def submit(self, stub, **env):
        prompt = os.path.join(tempfile.mkdtemp(prefix="decompose-prompt-"), "prompt.txt")
        with open(prompt, "w") as f:
            f.write("Reconcile release tasks.")
        base = {"BRANCH": _BRANCH, "BASE_BRANCH": "master", "REPO_URL": _REPO_URL,
                "REFUSE_IF_IN_FLIGHT": "true", "WORKSTREAM_ID": _WORKSTREAM}
        base.update(env)
        return self.run_script("submit-agent-job.sh", stub, prompt, **base)


class WorkstreamIdleFailClosedTests(_Case):
    """workstream-idle.sh: the fail-closed mode and the lookup by branch."""

    def test_an_unreadable_answer_is_busy_when_failing_closed(self):
        stub = self.controller(broken=True)
        code, out, log = self.run_script("workstream-idle.sh", stub,
                                         WORKSTREAM_ID=_WORKSTREAM, FAIL_CLOSED="true")
        self.assertEqual(0, code, log)
        self.assertEqual("true", out["inflight"])

    def test_an_unreadable_answer_stays_idle_by_default(self):
        """Existing callers (Implement Plan) keep their fail-open behaviour."""
        stub = self.controller(broken=True)
        code, out, log = self.run_script("workstream-idle.sh", stub, WORKSTREAM_ID=_WORKSTREAM)
        self.assertEqual(0, code, log)
        self.assertEqual("false", out["inflight"])

    def test_the_workstream_is_looked_up_by_repository_and_branch(self):
        stub = self.controller()
        stub.jobs["job-1"] = "STARTED"
        code, out, log = self.run_script("workstream-idle.sh", stub, REPO_URL=_REPO_URL,
                                         BRANCH=_BRANCH, FAIL_CLOSED="true")
        self.assertEqual(0, code, log)
        self.assertEqual(("true", "1"), (out["inflight"], out["inflight_count"]))

    def test_a_branch_with_no_workstream_is_idle(self):
        stub = self.controller(registered=False)
        code, out, log = self.run_script("workstream-idle.sh", stub, REPO_URL=_REPO_URL,
                                         BRANCH=_BRANCH, FAIL_CLOSED="true")
        self.assertEqual(0, code, log)
        self.assertEqual("false", out["inflight"])

    def test_an_unreadable_listing_is_busy_when_failing_closed(self):
        stub = self.controller(broken=True)
        code, out, log = self.run_script("workstream-idle.sh", stub, REPO_URL=_REPO_URL,
                                         BRANCH=_BRANCH, FAIL_CLOSED="true")
        self.assertEqual(0, code, log)
        self.assertEqual("true", out["inflight"])


class WaitForIdleTests(_Case):
    """wait-for-idle-workstream.sh holds the run until the job has finished."""

    def wait(self, stub, timeout="0"):
        return self.run_script("wait-for-idle-workstream.sh", stub, REPO_URL=_REPO_URL,
                               BRANCH=_BRANCH, WAIT_TIMEOUT_SECONDS=timeout,
                               WAIT_INTERVAL_SECONDS="1")

    def test_an_idle_workstream_does_not_wait(self):
        code, out, log = self.wait(self.controller())
        self.assertEqual((0, "true"), (code, out["idle"]), log)

    def test_a_job_still_in_flight_at_the_timeout_fails_the_run(self):
        stub = self.controller()
        stub.jobs["job-1"] = "SUBMITTED"
        code, out, log = self.wait(stub)
        self.assertEqual((1, "false"), (code, out["idle"]), log)

    def test_an_unreadable_controller_is_waited_on_not_ignored(self):
        code, out, log = self.wait(self.controller(broken=True))
        self.assertEqual((1, "false"), (code, out["idle"]), log)

    def test_the_wait_ends_when_the_job_finishes(self):
        stub = self.controller()
        stub.jobs["job-1"] = "STARTED"
        timer = threading.Timer(1.5, stub.jobs.clear)
        timer.start()
        self.addCleanup(timer.cancel)
        code, out, log = self.wait(stub, timeout="30")
        self.assertEqual((0, "true"), (code, out["idle"]), log)


class RefuseIfInFlightSubmitTests(_Case):
    """submit-agent-job.sh with REFUSE_IF_IN_FLIGHT=true."""

    def test_nothing_is_submitted_while_a_job_is_pending_or_running(self):
        for status in ("SUBMITTED", "STARTED"):
            with self.subTest(status=status):
                stub = self.controller()
                stub.jobs["job-1"] = status
                code, out, log = self.submit(stub)
                self.assertEqual(0, code, log)
                self.assertEqual("false", out["submitted"])
                self.assertEqual([], stub.posts, "no submission is sent")
                self.assertIn("already pending or running", log)

    def test_an_unreadable_controller_submits_nothing(self):
        stub = self.controller(broken=True)
        code, out, log = self.submit(stub)
        self.assertEqual((0, "false"), (code, out["submitted"]), log)
        self.assertEqual([], stub.posts)

    def test_an_idle_workstream_submits_and_asks_the_controller_to_refuse_too(self):
        stub = self.controller()
        code, out, log = self.submit(stub)
        self.assertEqual((0, "true"), (code, out["submitted"]), log)
        self.assertIs(True, stub.posts[0]["refuseIfInFlight"])

    def test_a_retried_submission_does_not_create_a_second_job(self):
        stub = self.controller()
        self.assertEqual("true", self.submit(stub)[1]["submitted"])
        code, out, log = self.submit(stub)
        self.assertEqual((0, "false"), (code, out["submitted"]), log)
        self.assertEqual(["job-1"], list(stub.jobs))

    def test_two_triggers_together_produce_exactly_one_job(self):
        stub = self.controller()
        results = [None, None]

        def trigger(i):
            results[i] = self.submit(stub)

        threads = [threading.Thread(target=trigger, args=(i,)) for i in range(2)]
        for t in threads:
            t.start()
        for t in threads:
            t.join(90)
        submitted = sorted(r[1].get("submitted") for r in results)
        self.assertEqual(["false", "true"], submitted, [r[2] for r in results])
        self.assertEqual(1, len(stub.jobs))
        for code, _, log in results:
            self.assertEqual(0, code, log)

    def test_the_controllers_refusal_is_a_clean_skip(self):
        """Another submission reached the controller between this script's
        check and its own submission: the controller's refusal is reported as
        not submitted, without failing the step."""
        stub = self.controller()
        stub.hide_jobs = True  # the pre-check reads idle; the POST is refused
        stub.jobs["job-1"] = "SUBMITTED"
        code, out, log = self.submit(stub)
        self.assertEqual((0, "false"), (code, out["submitted"]), log)
        self.assertIn("already in flight", log)
        self.assertEqual(["job-1"], list(stub.jobs))

    def test_the_refusal_needs_the_workstream(self):
        code, _, log = self.submit(self.controller(), WORKSTREAM_ID="")
        self.assertEqual(1, code, log)

    def test_the_refusal_takes_only_true_or_false(self):
        code, _, log = self.submit(self.controller(), REFUSE_IF_IN_FLIGHT="yes")
        self.assertEqual(1, code, log)


def _job():
    with open(_WORKFLOW) as f:
        return yaml.safe_load(f)["jobs"]["decompose"]


def _names():
    return [s.get("name") for s in _job()["steps"]]


def _step(name):
    return next(s for s in _job()["steps"] if s.get("name") == name)


_WAIT = "Wait for the previous decomposition job to finish"
_NEWEST = "Reconcile the newest default branch"
_SCOPE = "Resolve the release and its plan"
_MOVE = "Move the workstream branch to this commit"
_SUBMIT = "Submit the goal-decomposition job"


class DecompositionWorkflowExclusivityTests(unittest.TestCase):
    """Pins the workflow-level half: removing any of it fails this build."""

    def test_the_run_waits_for_the_previous_job_inside_its_slot(self):
        names = _names()
        self.assertLess(names.index(_WAIT), names.index(_SCOPE))
        self.assertLess(names.index(_WAIT), names.index(_MOVE))
        self.assertNotIn("if", _step(_WAIT), "the wait runs on every run")
        self.assertIn("wait-for-idle-workstream.sh", _step(_WAIT)["run"])
        env = _step(_WAIT)["env"]
        self.assertIn("inputs.workstream-branch", env["BRANCH"])
        self.assertIn("github.repository", env["REPO_URL"])
        # The job's own timeout must outlast the wait, or GitHub kills the run
        # first and reports a timeout instead of the wait's explanation.
        self.assertGreater(_job()["timeout-minutes"] * 60, int(env["WAIT_TIMEOUT_SECONDS"]))

    def test_a_run_that_waited_reconciles_the_newest_default_branch(self):
        names = _names()
        self.assertLess(names.index(_WAIT), names.index(_NEWEST))
        self.assertLess(names.index(_NEWEST), names.index(_SCOPE))
        run = _step(_NEWEST)["run"]
        self.assertIn('git fetch --no-tags --depth=1 origin "refs/heads/${DEFAULT_BRANCH}"', run)
        self.assertIn("git checkout --detach FETCH_HEAD", run)
        checkout = _job()["steps"][0]
        self.assertEqual("${{ github.event.repository.default_branch }}", checkout["with"]["ref"])
        for step in _job()["steps"]:
            self.assertNotIn("github.sha", json.dumps(step), step.get("name"))

    def test_the_submission_refuses_while_a_job_is_in_flight(self):
        env = _step(_SUBMIT)["env"]
        self.assertEqual("true", env["REFUSE_IF_IN_FLIGHT"])
        self.assertEqual("${{ steps.register.outputs.workstream_id }}", env["WORKSTREAM_ID"])
        self.assertNotIn("STARTED_AFTER", env)

    def test_changing_any_of_it_runs_these_suites(self):
        """python-tests runs on python_changed; a YAML- or shell-only edit that
        removed a guard must still run the suites that pin it."""
        with open(os.path.join(_REPO_ROOT, ".github", "workflows", "analysis.yaml")) as f:
            analysis = f.read()
        block = analysis[analysis.index("PY_FILES=$(git diff"):]
        block = block[:block.index("filter_ignored)")]
        for path in (".github/workflows/goal-decomposition.yaml", "tools/ci/submit-agent-job.sh",
                     "tools/ci/workstream-idle.sh", "tools/ci/wait-for-idle-workstream.sh"):
            with self.subTest(path=path):
                self.assertIn("'%s'" % path, block)


if __name__ == "__main__":
    unittest.main()
