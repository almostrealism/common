"""auto-resolve-python names every other gate that failed on the same commit.

A ``python-tests`` or ``python-evals`` failure skips ``auto-review``, so the
python fix job is the only submission a validate run makes for the commit.
Before this, a commit that also failed a validation gate (a code-policy
violation, a test-integrity or test-timeout finding, checkstyle) had those
findings reported to nobody: the python fix job's prompt named only the python
failure. That holds on a companion pull request as on any other, where the job
runs on the owning workstream in this repository's checkout.

These tests pin both halves: the prompt builder quotes the other failed checks
when given them (and adds nothing when there are none), and the workflow job
reads the gates and hands their findings to the builder.
"""

import os
import re
import subprocess
import tempfile
import unittest

import yaml

_REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
_BUILDER = os.path.join(_REPO_ROOT, "tools", "ci", "prompts", "build-python-failure-prompt.sh")
_WORKFLOW = os.path.join(_REPO_ROOT, ".github", "workflows", "analysis.yaml")

_GATE_JOBS = ("build", "code-policy-check", "test-timeout-check", "duplicate-code-check",
              "test-integrity-check", "deception-audit", "agent-commit-validation",
              "checkstyle")

_NEEDS_REFERENCE = re.compile(r"needs\.([A-Za-z0-9_-]+)\.")


def _job(name):
    with open(_WORKFLOW) as f:
        return yaml.safe_load(f)["jobs"][name]


def _step(job, name):
    for step in job["steps"]:
        if step.get("name") == name:
            return step
    raise AssertionError("no step named %r" % name)


class PromptTests(unittest.TestCase):
    """build-python-failure-prompt.sh quotes the other failed checks."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix="python-other-checks-")
        self.addCleanup(self.tmp.cleanup)
        self.log = os.path.join(self.tmp.name, "python.log")
        with open(self.log, "w") as f:
            f.write("FAILED test_x.py::test_y - AssertionError\n")
        self.prompt = os.path.join(self.tmp.name, "prompt.txt")

    def _build(self, other_checks=None):
        env = dict(os.environ, BRANCH="feature/companion", COMMIT_SHA="abc123")
        env.pop("OTHER_CHECKS_FILE", None)
        if other_checks is not None:
            env["OTHER_CHECKS_FILE"] = other_checks
        result = subprocess.run(["bash", _BUILDER, self.log, self.prompt, ""],
                                env=env, capture_output=True, text=True, timeout=60)
        self.assertEqual(0, result.returncode, result.stderr)
        with open(self.prompt) as f:
            return f.read()

    def test_other_failed_checks_are_quoted_with_their_findings(self):
        other = os.path.join(self.tmp.name, "other.txt")
        with open(other, "w") as f:
            f.write("- test-timeout-check: FooTest#bar has no timeout\n"
                    "- test-integrity-check: test-hiding in BarTest\n")
        text = self._build(other)
        self.assertIn("## Other checks that failed on this commit", text)
        self.assertIn("test-timeout-check: FooTest#bar has no timeout", text)
        self.assertIn("test-integrity-check: test-hiding in BarTest", text)
        self.assertIn("test_x.py::test_y", text)

    def test_no_other_failed_check_adds_no_section(self):
        empty = os.path.join(self.tmp.name, "empty.txt")
        open(empty, "w").close()
        self.assertNotIn("Other checks that failed", self._build(empty))
        self.assertNotIn("Other checks that failed", self._build())


class WiringTests(unittest.TestCase):
    """The auto-resolve-python job reads the gates and passes their findings on."""

    def test_the_job_waits_for_every_validation_gate(self):
        needs = _job("auto-resolve-python")["needs"]
        for gate in _GATE_JOBS:
            self.assertIn(gate, needs)

    def test_every_job_output_the_steps_read_is_a_need(self):
        """A ``needs.<job>`` the steps read but the job does not wait for evaluates empty."""
        job = _job("auto-resolve-python")
        referenced = set(_NEEDS_REFERENCE.findall(yaml.safe_dump(job["steps"], width=10 ** 6)))
        self.assertIn("deception-audit", referenced)
        self.assertEqual(set(), referenced - set(job["needs"]))

    def test_the_gates_are_read_as_auto_review_reads_them(self):
        job = _job("auto-resolve-python")
        mine = _step(job, "Check quality gates")
        theirs = _step(_job("auto-review"), "Check quality gates")
        self.assertEqual(theirs["env"], mine["env"])
        self.assertIn("check-quality-gates.sh", mine["run"])

    def _collect(self, code_policy_passed, build_result="success", **gates):
        """Runs the two gate steps as the job does and returns the collected list.

        The first step's condition may name only the code change: one naming the
        build or code policy would skip it, and drop its findings, when they fail.
        """
        job = _job("auto-resolve-python")
        check = _step(job, "Check quality gates")
        self.assertEqual("needs.changes.outputs.code_changed == 'true'", check["if"])
        with tempfile.TemporaryDirectory(prefix="collect-checks-") as tmp:
            env = dict(os.environ, CODE_CHANGED="true", BUILD_RESULT=build_result,
                       CODE_POLICY_PASSED=code_policy_passed,
                       GITHUB_OUTPUT=os.path.join(tmp, "output"))
            env.update({name: "" for name in check["env"]})
            env.update(gates)
            for step in (check, _step(job, "Collect the other failed checks")):
                script = step["run"].replace("${{ runner.temp }}", tmp)
                result = subprocess.run(["bash", "-e", "-c", script], cwd=_REPO_ROOT, env=env,
                                        capture_output=True, text=True, timeout=60)
                self.assertEqual(0, result.returncode, result.stderr)
            with open(os.path.join(tmp, "other-failed-checks.txt")) as f:
                return f.read()

    def test_a_code_policy_failure_does_not_hide_the_other_gates(self):
        text = self._collect("false", TEST_INTEGRITY_PASSED="false",
                             TEST_INTEGRITY_REASON="test-hiding", CHECKSTYLE_PASSED="false")
        self.assertIn("- code-policy-check:", text)
        self.assertIn("- test-integrity-check:", text)
        self.assertIn("- checkstyle:", text)

    def test_a_failed_build_does_not_accuse_gates_that_never_ran(self):
        text = self._collect("", build_result="failure", INLINE_COMMENTS_PASSED="false")
        self.assertIn("- build:", text)
        self.assertIn("- inline-comments:", text)
        self.assertEqual(2, len(text.splitlines()), text)

    def test_a_commit_failing_nothing_else_collects_nothing(self):
        self.assertEqual("", self._collect("true"))

    def test_a_failed_build_or_code_policy_check_is_named(self):
        run = _step(_job("auto-resolve-python"), "Collect the other failed checks")["run"]
        self.assertIn("BUILD_RESULT", run)
        self.assertIn("code-policy-check", run)
        self.assertIn("quality-gate-failures.txt", run)

    def test_the_prompt_builder_is_given_the_other_failed_checks(self):
        step = _step(_job("auto-resolve-python"), "Build prompt (python test failures)")
        self.assertIn("other-failed-checks.txt", step["env"]["OTHER_CHECKS_FILE"])


if __name__ == "__main__":
    unittest.main()
