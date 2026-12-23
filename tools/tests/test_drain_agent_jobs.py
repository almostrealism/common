"""Tests for tools/ci/drain-agent-jobs.sh.

The deploy drain once polled a ``GET /api/jobs`` route the controller never
had, so every probe failed, counted zero, and the deploy restarted the stack
into running jobs. These tests run the script with a stub ``curl`` on ``PATH``
that serves a fixed ``/api/jobs/in-flight`` body (and fails for any other
URL), so the script blocks only when it reads the route the controller
actually serves.
"""

import os
import shutil
import subprocess
import tempfile
import unittest

_REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
_SCRIPT = os.path.join(_REPO_ROOT, "tools", "ci", "drain-agent-jobs.sh")

_STUB_CURL = """#!/usr/bin/env bash
for arg in "$@"; do url="$arg"; done
case "$url" in
  */api/jobs/in-flight) cat "$STUB_BODY_FILE" ;;
  *) exit 22 ;;
esac
"""


class DrainAgentJobsTest(unittest.TestCase):

    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        curl = os.path.join(self.tmp, "curl")
        with open(curl, "w") as f:
            f.write(_STUB_CURL)
        os.chmod(curl, 0o755)
        self.body = os.path.join(self.tmp, "body.json")

    def tearDown(self):
        shutil.rmtree(self.tmp)

    def _drain(self, body, *args):
        if body is not None:
            with open(self.body, "w") as f:
                f.write(body)
        env = dict(os.environ,
                   PATH=self.tmp + os.pathsep + os.environ["PATH"],
                   STUB_BODY_FILE=self.body,
                   CONTROLLER_URL="http://controller.invalid",
                   DRAIN_TIMEOUT_SECONDS="0",
                   DRAIN_POLL_SECONDS="0")
        return subprocess.run(["bash", _SCRIPT, *args], env=env,
                              capture_output=True, text=True, timeout=30)

    def test_in_flight_jobs_block_the_deploy(self):
        r = self._drain('{"active":1,"pending":2,"total":3}')
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("3 agent job(s) still running", r.stdout)

    def test_pending_jobs_alone_block_the_deploy(self):
        r = self._drain('{"active":0,"pending":1,"total":1}')
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)

    def test_no_in_flight_jobs_drains(self):
        r = self._drain('{"active":0,"pending":0,"total":0}')
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertIn("No in-flight agent jobs", r.stdout)

    def test_unparseable_body_counts_as_zero(self):
        """An unreadable answer is never zero: the wait blocks and times out.

        The name predates this behaviour and is kept so the test stays tracked.
        """
        r = self._drain("<html>not json</html>")
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("still unreadable", r.stdout)

    def test_malformed_total_blocks_the_drain(self):
        r = self._drain('{"total":"0"}')
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("still unreadable", r.stdout)

    def test_unreachable_controller_ends_the_wait(self):
        # No body file: the stub curl fails. The wait keeps its conservative
        # reading of zero; the --confirm guard is what refuses to proceed.
        r = self._drain(None)
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)


_SEQUENCE_CURL = """#!/usr/bin/env bash
n=$(cat "$STUB_DIR/calls" 2>/dev/null || echo 0)
n=$((n + 1))
echo "$n" > "$STUB_DIR/calls"
body="$STUB_DIR/body.$n"
[ -f "$body" ] || body="$STUB_DIR/body.last"
cat "$body"
"""


class DrainWaitSequenceTest(unittest.TestCase):
    """The wait polls until a readable zero, then lets the deploy proceed."""

    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        curl = os.path.join(self.tmp, "curl")
        with open(curl, "w") as f:
            f.write(_SEQUENCE_CURL)
        os.chmod(curl, 0o755)

    def tearDown(self):
        shutil.rmtree(self.tmp)

    def _drain(self, bodies, last):
        for i, body in enumerate(bodies, start=1):
            with open(os.path.join(self.tmp, "body.%d" % i), "w") as f:
                f.write(body)
        with open(os.path.join(self.tmp, "body.last"), "w") as f:
            f.write(last)
        env = dict(os.environ,
                   PATH=self.tmp + os.pathsep + os.environ["PATH"],
                   STUB_DIR=self.tmp,
                   CONTROLLER_URL="http://controller.invalid",
                   DRAIN_TIMEOUT_SECONDS="60",
                   DRAIN_POLL_SECONDS="0")
        r = subprocess.run(["bash", _SCRIPT], env=env,
                           capture_output=True, text=True, timeout=30)
        with open(os.path.join(self.tmp, "calls")) as f:
            return r, int(f.read())

    def test_the_wait_blocks_until_the_count_reaches_zero(self):
        r, calls = self._drain(['{"active":2,"pending":1,"total":3}',
                                "<html>not json</html>",
                                '{"active":1,"pending":0,"total":1}'],
                               '{"active":0,"pending":0,"total":0}')
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertEqual(calls, 4)
        self.assertIn("Waiting for 3 in-flight job(s)", r.stdout)
        self.assertIn("in-flight count is unreadable; waiting", r.stdout)
        self.assertIn("No in-flight agent jobs", r.stdout)


class ConfirmTest(DrainAgentJobsTest):
    """``--confirm`` is the deploy's post-drain guard: one strict reading.

    It inherits the wait-loop cases, so both modes run against the same stub.
    """

    def test_confirm_fails_while_jobs_are_in_flight(self):
        r = self._drain('{"active":1,"pending":0,"total":1}', "--confirm")
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("1 agent job(s) still in flight", r.stdout)

    def test_confirm_sums_the_counts_when_total_is_missing(self):
        r = self._drain('{"active":0,"pending":2}', "--confirm")
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("2 agent job(s) still in flight", r.stdout)

    def test_confirm_fails_when_a_breakdown_field_is_missing(self):
        # With total missing, the breakdown stands in only when every field
        # is readable. A lone active (pending absent) is a partial answer and
        # must read as unreadable, not sum to the one field that is present.
        r = self._drain('{"active":0}', "--confirm")
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("unreadable", r.stdout)

    def test_confirm_fails_when_a_breakdown_field_is_malformed(self):
        # A non-numeric pending beside a valid active must not be dropped and
        # summed away to zero; a malformed breakdown field fails closed.
        r = self._drain('{"active":0,"pending":"x"}', "--confirm")
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("unreadable", r.stdout)

    def test_confirm_passes_when_drained(self):
        r = self._drain('{"active":0,"pending":0,"total":0}', "--confirm")
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertIn("Confirmed no in-flight agent jobs", r.stdout)

    def test_confirm_fails_on_an_unreadable_body(self):
        # Neither the wait loop nor the guard reads this as zero.
        r = self._drain("<html>not json</html>", "--confirm")
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("unreadable", r.stdout)

    def test_confirm_fails_when_the_controller_is_unreachable(self):
        # No body file: the stub curl fails, as it would for a controller
        # that went away after intake closed while host Servers still run jobs.
        r = self._drain(None, "--confirm")
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("Controller unreachable", r.stdout)

    def test_confirm_fails_on_an_invalid_total_beside_valid_counts(self):
        # Only a missing total falls back to the breakdown; a malformed one
        # stays unreadable even when active and pending read as zero.
        r = self._drain('{"total":-1,"active":0,"pending":0}', "--confirm")
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("unreadable", r.stdout)

    def test_confirm_fails_on_a_negative_total(self):
        # A negative count is as malformed as a string; the guard must not
        # clamp it to zero and read it as drained.
        r = self._drain('{"total":-1}', "--confirm")
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("unreadable", r.stdout)

    def test_confirm_fails_on_a_boolean_total(self):
        # JSON booleans pass isinstance(x, int); a boolean total is malformed
        # and must read as unreadable, never as a job count.
        r = self._drain('{"total":false}', "--confirm")
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("unreadable", r.stdout)


class DeployWorkflowWiringTest(unittest.TestCase):
    """Every drain in the deploy workflow is followed by its strict guard."""

    @staticmethod
    def _jobs():
        import yaml
        path = os.path.join(_REPO_ROOT, ".github", "workflows", "deploy.yaml")
        with open(path) as handle:
            return yaml.safe_load(handle)["jobs"]

    @staticmethod
    def _confirm_step(job):
        for step in job.get("steps", []):
            if step.get("run", "").strip() == "./tools/ci/drain-agent-jobs.sh --confirm":
                return step
        return None

    def test_each_drain_is_confirmed_before_anything_restarts(self):
        jobs = self._jobs()
        drains = 0
        for name, job in jobs.items():
            steps = job.get("steps", [])
            for i, step in enumerate(steps):
                if step.get("run", "").strip() != "./tools/ci/drain-agent-jobs.sh":
                    continue
                drains += 1
                following = steps[i + 1] if i + 1 < len(steps) else {}
                self.assertEqual(
                    following.get("run", "").strip(),
                    "./tools/ci/drain-agent-jobs.sh --confirm",
                    "job %r drains without confirming the drain" % name)
        self.assertEqual(drains, 2, "expected the deploy and deploy-agent drains")

    def test_the_controller_stack_deploy_confirms_whenever_it_drained(self):
        # The stack deploy may be repairing a controller that is down, so its
        # guard shares the drain's gate rather than blocking that repair.
        steps = self._jobs()["deploy"]["steps"]
        drain = next(s for s in steps
                     if s.get("run", "").strip() == "./tools/ci/drain-agent-jobs.sh")
        self.assertEqual(self._confirm_step(self._jobs()["deploy"]).get("if"),
                         drain.get("if"))

    def test_the_host_agent_install_confirms_even_when_intake_did_not_close(self):
        # Reinstalling the host Server kills its running jobs. A controller
        # that could not close intake proves nothing about them, so the guard
        # must not be gated on the quiesce step: only skip_drain lifts it.
        job = self._jobs()["deploy-agent"]
        confirm = self._confirm_step(job)
        self.assertIsNotNone(confirm, "deploy-agent has no --confirm step")
        gate = confirm.get("if", "")
        self.assertNotIn("reopen", gate)
        self.assertNotIn("always()", gate)
        self.assertEqual(gate.strip(), "github.event.inputs.skip_drain != 'true'")
        names = [s.get("name") for s in job["steps"]]
        self.assertLess(names.index(confirm["name"]),
                        names.index("Build, install and restart the native agent"))


class AgentHostMatrixTest(unittest.TestCase):
    """deploy-agent installs the host Server on every host a FLOWTREE_AGENT_HOST_<SERVER> variable lists.

    Hosts join the list when their deploy-agent runner is installed, so adding
    a machine never edits the workflow; each leg runs on its own host's runner
    and the legs never overlap, since each closes and reopens job intake.
    """

    def setUp(self):
        self.job = DeployWorkflowWiringTest._jobs()["deploy-agent"]

    def test_the_hosts_come_from_the_repository_variable(self):
        self.assertIn("needs.deploy.outputs.agent_hosts", self.job["strategy"]["matrix"]["host"])

    def test_each_leg_runs_on_its_own_hosts_runner(self):
        self.assertEqual(["self-hosted", "ar-deploy-agent",
                          "ar-deploy-agent-${{ matrix.host.server }}"], self.job["runs-on"])

    def test_the_legs_run_one_at_a_time_and_independently(self):
        self.assertEqual(1, self.job["strategy"]["max-parallel"])
        self.assertFalse(self.job["strategy"]["fail-fast"])

    def test_each_leg_checks_the_account_and_installs_for_its_os(self):
        env = self.job["env"]
        self.assertEqual("${{ matrix.host.account }}", env["EXPECTED_AGENT_ACCOUNT"])
        self.assertEqual("${{ matrix.host.os }}", env["AGENT_OS"])
        install = next(s for s in self.job["steps"]
                       if s.get("name") == "Build, install and restart the native agent")
        self.assertIn('"./flowtree/runtime/agent/${AGENT_OS}/install.sh"', install["run"])

    def test_each_leg_verifies_the_build_it_installed(self):
        names = [s.get("name") for s in self.job["steps"]]
        self.assertLess(names.index("Build, install and restart the native agent"),
                        names.index("Verify the deployed build is the one that was installed"))
        self.assertLess(names.index("Verify the deployed build is the one that was installed"),
                        names.index("Resume accepting agent jobs"))

    def test_the_canary_waits_for_every_host(self):
        canary = DeployWorkflowWiringTest._jobs()["verify-agent-canary"]
        self.assertEqual("deploy-agent", canary["needs"])


class ControllerUrlWiringTest(unittest.TestCase):
    """Each deploy job reaches the controller from the machine it runs on.

    The ``ar-deploy-agent`` runner may be a different machine from the
    controller's, where ``localhost`` is not the controller, so its jobs read
    ``FLOWTREE_AGENT_CONTROLLER_URL`` first. The ``ar-deploy`` runner sits
    beside the controller and must never be pointed elsewhere by that variable.
    """

    _AGENT = ("${{ vars.FLOWTREE_AGENT_CONTROLLER_URL"
              " || vars.FLOWTREE_LOCAL_CONTROLLER_URL || 'http://localhost:7780' }}")
    _LOCAL = "${{ vars.FLOWTREE_LOCAL_CONTROLLER_URL || 'http://localhost:7780' }}"

    @staticmethod
    def _controller_urls(job):
        """Every CONTROLLER_URL the job sets, at job level and in its steps."""
        urls = []
        for env in [job.get("env") or {}] + [s.get("env") or {} for s in job.get("steps", [])]:
            if "CONTROLLER_URL" in env:
                urls.append(env["CONTROLLER_URL"])
        return urls

    def _jobs_on(self, label):
        jobs = DeployWorkflowWiringTest._jobs()
        return {name: job for name, job in jobs.items()
                if label in (job.get("runs-on") or [])}

    def test_agent_host_jobs_prefer_the_agent_controller_url(self):
        jobs = self._jobs_on("ar-deploy-agent")
        self.assertEqual(sorted(jobs), ["deploy-agent", "verify-agent-canary"])
        for name, job in jobs.items():
            urls = self._controller_urls(job)
            self.assertTrue(urls, "job %r sets no CONTROLLER_URL" % name)
            for url in urls:
                self.assertEqual(url, self._AGENT, "job %r" % name)

    def test_the_controller_stack_deploy_uses_only_the_local_url(self):
        jobs = self._jobs_on("ar-deploy")
        self.assertEqual(sorted(jobs), ["deploy"])
        urls = self._controller_urls(jobs["deploy"])
        self.assertGreaterEqual(len(urls), 1)
        for url in urls:
            self.assertEqual(url, self._LOCAL)
            self.assertNotIn("FLOWTREE_AGENT_CONTROLLER_URL", url)


class HostAgentQuiesceTest(unittest.TestCase):
    """Runs deploy-agent's quiesce script against a fake ``curl``.

    With intake left open a job can start after the zero-count confirmation
    and still be killed by the host Server restart, so a failed intake close
    must fail the job unless skip_drain was chosen deliberately.
    """

    def _run(self, curl_exit, skip_drain):
        import yaml
        path = os.path.join(_REPO_ROOT, ".github", "workflows", "deploy.yaml")
        with open(path) as handle:
            job = yaml.safe_load(handle)["jobs"]["deploy-agent"]
        step = next(s for s in job["steps"] if s.get("id") == "quiesce")
        self.assertEqual(step["env"]["SKIP_DRAIN"],
                         "${{ github.event.inputs.skip_drain }}")
        with tempfile.TemporaryDirectory() as tmp:
            fake = os.path.join(tmp, "curl")
            with open(fake, "w") as handle:
                handle.write("#!/bin/sh\nexit %d\n" % curl_exit)
            os.chmod(fake, 0o755)
            output = os.path.join(tmp, "output")
            open(output, "w").close()
            env = dict(os.environ,
                       PATH=tmp + os.pathsep + os.environ.get("PATH", ""),
                       GITHUB_OUTPUT=output,
                       CONTROLLER_URL="http://controller.invalid",
                       SKIP_DRAIN=skip_drain)
            result = subprocess.run(["bash", "-e", "-c", step["run"]], env=env,
                                    capture_output=True, text=True, timeout=30)
            with open(output) as handle:
                return result, handle.read()

    def test_closed_intake_lets_the_install_proceed(self):
        result, output = self._run(0, "false")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(output.strip(), "reopen=true")

    def test_an_unreachable_controller_fails_before_the_install(self):
        result, output = self._run(7, "false")
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn("Could not close job intake", result.stdout)
        self.assertEqual(output.strip(), "reopen=false")

    def test_a_controller_answering_an_error_fails_before_the_install(self):
        # curl -f exits 22 on an HTTP 4xx/5xx from a reachable controller.
        result, output = self._run(22, "")
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn("skip_drain=true", result.stdout)
        self.assertEqual(output.strip(), "reopen=false")

    def test_skip_drain_lets_a_failed_close_proceed_deliberately(self):
        result, output = self._run(22, "true")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("skip_drain is set", result.stdout)
        self.assertEqual(output.strip(), "reopen=false")


class RetiredAgentContainerFilterTest(unittest.TestCase):
    """The post-deploy check must see Docker's slash-prefixed names too."""

    def test_the_name_filter_tolerates_a_leading_slash(self):
        import re
        import yaml
        path = os.path.join(_REPO_ROOT, ".github", "workflows", "deploy.yaml")
        with open(path) as handle:
            steps = yaml.safe_load(handle)["jobs"]["deploy"]["steps"]
        step = next(s for s in steps
                    if s.get("name") == "Verify no Server-in-a-container agent remains")
        filters = re.findall(r"--filter 'name=([^']*)'", step["run"])
        self.assertEqual(len(filters), 2, step["run"])
        for pattern in filters:
            for name in ("flowtree-agent-1", "/flowtree-agent-2"):
                self.assertTrue(re.search(pattern, name), (pattern, name))
            for name in ("flowtree-job-1", "/my-flowtree-agent-1"):
                self.assertIsNone(re.search(pattern, name), (pattern, name))


if __name__ == "__main__":
    unittest.main()
