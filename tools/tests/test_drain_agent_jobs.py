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
        r = self._drain("<html>not json</html>")
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)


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
        # The wait loop reads this as zero; the guard must not.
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
        self.assertEqual(drains, 2, "expected the deploy and deploy-macos-agent drains")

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
        job = self._jobs()["deploy-macos-agent"]
        confirm = self._confirm_step(job)
        self.assertIsNotNone(confirm, "deploy-macos-agent has no --confirm step")
        gate = confirm.get("if", "")
        self.assertNotIn("reopen", gate)
        self.assertNotIn("always()", gate)
        self.assertEqual(gate.strip(), "github.event.inputs.skip_drain != 'true'")
        names = [s.get("name") for s in job["steps"]]
        self.assertLess(names.index(confirm["name"]),
                        names.index("Build, install and restart the native agent"))


if __name__ == "__main__":
    unittest.main()
