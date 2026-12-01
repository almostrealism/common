"""Guard: the CI job that lints the host install scripts has shellcheck.

``tools/tests/test_linux_host_install.py``'s ``ScriptHygieneTests`` runs
``shellcheck -x`` over the Linux host install scripts, but it skips itself when
``shellcheck`` is not on ``PATH`` (``shutil.which("shellcheck") is None``). That
suite is discovered by the ``python-tests`` job's ``unittest discover -s
tools/tests`` step, so unless that same job installs shellcheck the lint
silently skips and the scripts are never linted in CI.

This pins the install to the job that discovers ``tools/tests``, so removing it
(which would make the lint skip again) fails here instead.
"""

import os
import unittest

import yaml

_REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
_ANALYSIS = os.path.join(_REPO_ROOT, ".github", "workflows", "analysis.yaml")


def _jobs():
    with open(_ANALYSIS) as handle:
        return yaml.safe_load(handle)["jobs"]


def _step_runs(job):
    return [step.get("run", "") for step in job.get("steps", [])]


class ShellcheckInCiTests(unittest.TestCase):

    def _tools_tests_job(self):
        """The job whose steps discover the ``tools/tests`` suite."""
        for name, job in _jobs().items():
            for run in _step_runs(job):
                if "unittest discover" in run and "-s tools/tests" in run:
                    return name, job
        self.fail("no job discovers tools/tests")

    def test_the_tools_tests_job_installs_shellcheck(self):
        name, job = self._tools_tests_job()
        installed = any(
            "shellcheck" in run and "apt-get install" in run
            for run in _step_runs(job))
        self.assertTrue(
            installed,
            "job %r discovers tools/tests but never installs shellcheck, so "
            "ScriptHygieneTests.test_scripts_are_shellcheck_clean skips" % name)


if __name__ == "__main__":
    unittest.main()
