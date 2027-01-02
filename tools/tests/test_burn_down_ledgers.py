"""Guard: a grandfathered-violation ledger may only shrink.

A policy detector that is switched on over a codebase that already violates it
records the existing sites in a ledger (``rule\\tpath\\tcount\\tsource``) and
fails on anything else. The ledger is what keeps that promise honest, so the
enforcement-tampering step of ``analysis.yaml`` lists every ledger in
``BURN_DOWN_FILES``: a change that removes rows is burn-down progress, and a
change that adds or alters a row grandfathers a new violation and fails.

These tests run that step's own script against a scratch repository, so what
they pin is the shipped behaviour rather than a description of it: removing a
row passes, adding one fails with the tampering reason, and the change that
first introduces a ledger passes (its whole content is new in the diff, as
for a new protected file). They also pin that both ledgers, the host-math
detector and the host-math hook's tests are wired into the pipeline.
"""

import os
import subprocess
import tempfile
import unittest

import yaml

_REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
_WORKFLOW = os.path.join(_REPO_ROOT, ".github", "workflows", "analysis.yaml")

_RESOURCES = "engine/utils/src/main/resources/org/almostrealism/util/"
_SETMEM_LEDGER = _RESOURCES + "setmem-violation-baseline.tsv"
_HOST_MATH_LEDGER = _RESOURCES + "host-math-violation-baseline.tsv"
_HOST_MATH_DETECTOR = "engine/utils/src/main/java/org/almostrealism/util/HostMathDetector.java"
_HOST_MATH_PATTERNS = _RESOURCES + "host-math-patterns.tsv"
_VIOLATION_BASELINE = "engine/utils/src/main/java/org/almostrealism/util/ViolationBaseline.java"

_ROWS = ("VECTOR_HOST_ARITHMETIC\tdomain/space/src/main/java/A.java\t1\ta.addTo(b);\n"
         "COMPONENT_HOST_ARITHMETIC\tdomain/space/src/main/java/B.java\t2\tdouble d = v.getX() * 2;\n")


def _workflow():
    with open(_WORKFLOW) as f:
        return yaml.safe_load(f)


def _tampering_script():
    """The run script of the enforcement-tampering step."""
    for job in _workflow()["jobs"].values():
        for step in job.get("steps", []):
            if step.get("name") == "Check for enforcement infrastructure tampering":
                return step["run"]
    raise AssertionError("no enforcement-tampering step in analysis.yaml")


def _git(repo, *args):
    subprocess.run(["git", *args], cwd=repo, check=True, capture_output=True, text=True)


def _write(repo, path, content):
    full = os.path.join(repo, path)
    os.makedirs(os.path.dirname(full), exist_ok=True)
    with open(full, "w") as f:
        f.write(content)


class BurnDownLedgerBehaviourTests(unittest.TestCase):
    """The tampering step's script, run on a scratch repository."""

    def run_step(self, master_ledger, branch_ledger):
        """Runs the step on a branch whose host-math ledger changes from
        ``master_ledger`` (None: absent on master) to ``branch_ledger``, and
        returns (exit code, combined output, step outputs)."""
        with tempfile.TemporaryDirectory() as repo:
            _git(repo, "init", "-q", "-b", "master")
            _git(repo, "config", "user.email", "ci@example.invalid")
            _git(repo, "config", "user.name", "ci")
            _write(repo, "README", "scratch\n")
            if master_ledger is not None:
                _write(repo, _HOST_MATH_LEDGER, master_ledger)
            _git(repo, "add", "-A")
            _git(repo, "commit", "-q", "-m", "base")
            _git(repo, "update-ref", "refs/remotes/origin/master", "HEAD")
            _git(repo, "checkout", "-q", "-b", "feature/ledger")
            _write(repo, _HOST_MATH_LEDGER, branch_ledger)
            _git(repo, "add", "-A")
            _git(repo, "commit", "-q", "-m", "change")

            runner_temp = os.path.join(repo, ".runner")
            os.makedirs(runner_temp)
            outputs = os.path.join(runner_temp, "outputs")
            env = dict(os.environ, RUNNER_TEMP=runner_temp, GITHUB_OUTPUT=outputs,
                       GITHUB_HEAD_REF="feature/ledger", GITHUB_REF_NAME="feature/ledger",
                       OVERRIDE_INTEGRITY="false")
            result = subprocess.run(["bash", "--noprofile", "--norc", "-eo", "pipefail", "-c",
                                     _tampering_script()],
                                    cwd=repo, env=env, capture_output=True, text=True)
            recorded = open(outputs).read() if os.path.exists(outputs) else ""
            return result.returncode, result.stdout + result.stderr, recorded

    def test_removing_a_row_is_progress(self):
        code, output, recorded = self.run_step(_ROWS, _ROWS.splitlines(True)[0])
        self.assertEqual(0, code, output)
        self.assertIn("burn-down progress", output)
        self.assertNotIn("enforcement-tampering", recorded)

    def test_growing_the_ledger_is_rejected(self):
        grown = _ROWS + "VECTOR_HOST_ARITHMETIC\tdomain/space/src/main/java/C.java\t1\tc.addTo(d);\n"
        code, output, recorded = self.run_step(_ROWS, grown)
        self.assertEqual(1, code, output)
        self.assertIn(_HOST_MATH_LEDGER + " (1 entries added or altered)", output)
        self.assertIn("reason=enforcement-tampering", recorded)

    def test_raising_a_count_is_rejected(self):
        raised = _ROWS.replace("\t1\ta.addTo(b);", "\t2\ta.addTo(b);")
        code, output, recorded = self.run_step(_ROWS, raised)
        self.assertEqual(1, code, output)
        self.assertIn("reason=enforcement-tampering", recorded)

    def test_introducing_a_ledger_is_allowed(self):
        code, output, recorded = self.run_step(None, _ROWS)
        self.assertEqual(0, code, output)
        self.assertNotIn("enforcement-tampering", recorded)


class BurnDownLedgerWiringTests(unittest.TestCase):
    """Both ledgers, the detector and the hook's tests are in the pipeline."""

    def test_both_ledgers_are_burn_down_files(self):
        script = _tampering_script()
        section = script[script.index("BURN_DOWN_FILES=("):]
        section = section[:section.index(")")]
        self.assertIn(_SETMEM_LEDGER, section)
        self.assertIn(_HOST_MATH_LEDGER, section)

    def test_the_host_math_detector_is_protected(self):
        script = _tampering_script()
        section = script[script.index("PROTECTED_FILES=("):script.index("BURN_DOWN_FILES=(")]
        self.assertIn(_HOST_MATH_DETECTOR, section)
        self.assertIn(_HOST_MATH_PATTERNS, section)

    def test_the_shared_violation_baseline_is_protected(self):
        script = _tampering_script()
        section = script[script.index("PROTECTED_FILES=("):script.index("BURN_DOWN_FILES=(")]
        self.assertIn(_VIOLATION_BASELINE, section)

    def test_the_host_math_hook_tests_run_in_python_tests(self):
        runs = [step.get("run", "") for step in _workflow()["jobs"]["python-tests"]["steps"]]
        self.assertTrue(any("test_host_math_check.py" in run for run in runs))


if __name__ == "__main__":
    unittest.main()
