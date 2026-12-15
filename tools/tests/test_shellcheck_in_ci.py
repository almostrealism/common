"""Guard: the CI job that lints the host install scripts has shellcheck, and a
change to those scripts triggers it.

``tools/tests/test_linux_host_install.py``'s ``ScriptHygieneTests`` runs
``shellcheck -x`` over the Linux host install scripts, but it skips itself when
``shellcheck`` is not on ``PATH`` (``shutil.which("shellcheck") is None``). That
suite is discovered by the ``python-tests`` job's ``unittest discover -s
tools/tests`` step, so unless that same job installs shellcheck the lint
silently skips and the scripts are never linted in CI.

``python-tests`` is gated on change flags, none of which fired for the host
install scripts themselves (they are shell, not ``.py``), so editing one never
ran the lint on the edit. This pins both halves: the install is on the job that
discovers ``tools/tests``, and that job runs on a ``host_install_changed`` the
``changes`` job sets from the host install script directories.
"""

import os
import re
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

    def _filter_step(self):
        """The ``changes``-job step that computes the change flags."""
        for job in _jobs().values():
            for run in _step_runs(job):
                if "host_install_changed=" in run and "git diff" in run:
                    return run
        self.fail("no changes-filter step computes host_install_changed")

    def test_the_tools_tests_job_installs_shellcheck(self):
        name, job = self._tools_tests_job()
        installed = any(
            "shellcheck" in run and "apt-get install" in run
            for run in _step_runs(job))
        self.assertTrue(
            installed,
            "job %r discovers tools/tests but never installs shellcheck, so "
            "ScriptHygieneTests.test_scripts_are_shellcheck_clean skips" % name)

    def _install_step_run(self):
        """The ``run`` of the tools/tests job's step that installs shellcheck."""
        name, job = self._tools_tests_job()
        for run in _step_runs(job):
            if "shellcheck" in run and "apt-get install" in run:
                return run
        self.fail("job %r has no shellcheck install step" % name)

    def test_the_install_step_fails_when_shellcheck_is_still_missing(self):
        # The install is conditional (the runner image may already ship it), so
        # the step must end by running shellcheck unconditionally: otherwise a
        # failed or skipped install leaves ScriptHygieneTests to skip the lint.
        lines = [line.strip() for line in self._install_step_run().splitlines()
                 if line.strip()]
        self.assertEqual(
            "shellcheck --version", lines[-1],
            "the shellcheck install step does not end by verifying shellcheck")
        self.assertEqual(
            "fi", lines[-2],
            "the shellcheck check must run after, not inside, the install block")

    def test_an_apt_update_error_does_not_stop_the_install(self):
        # A broken third-party apt source makes `apt-get update` exit non-zero
        # while the Ubuntu archive lists still refresh; that alone must not
        # abort the step before `apt-get install` is attempted.
        updates = [line.strip() for line in self._install_step_run().splitlines()
                   if "apt-get update" in line]
        self.assertTrue(updates, "the install step no longer runs apt-get update")
        for line in updates:
            self.assertIn("||", line,
                          "an apt-get update error aborts the install: %s" % line)

    def test_a_host_install_script_change_triggers_the_tools_tests_job(self):
        # The scripts ScriptHygieneTests lints are shell, not .py, so without a
        # flag of their own a change to one would leave python-tests skipped and
        # the lint would never run on the edit.
        name, job = self._tools_tests_job()
        self.assertIn(
            "host_install_changed", job["if"],
            "job %r does not run when the host install scripts change" % name)

    def test_the_changes_job_sets_host_install_changed_from_the_scripts(self):
        # The flag fires on the directories ScriptHygieneTests reads: the Linux
        # install scripts and the shared host/install-lib.sh.
        filter_step = self._filter_step()
        self.assertIn("flowtree/runtime/agent/linux/", filter_step)
        self.assertIn("flowtree/runtime/agent/host/", filter_step)
        self.assertIn("host_install_changed=true", filter_step)

    def test_host_install_changed_is_a_changes_job_output(self):
        # The python-tests `if` reads it as needs.changes.outputs, so the
        # changes job must publish it or the gate silently reads empty.
        outputs = _jobs()["changes"].get("outputs", {})
        self.assertIn("host_install_changed", outputs)

    def test_every_linted_script_sets_host_install_changed(self):
        # A script ScriptHygieneTests lints but the flag does not watch would be
        # linted only when some other change happened to trigger python-tests.
        import test_linux_host_install as hygiene
        filter_step = self._filter_step()
        pathspecs = re.findall(r"'(flowtree/[^']*)'", filter_step)
        for script in hygiene._SCRIPTS:
            path = os.path.relpath(os.path.normpath(
                os.path.join(hygiene._AGENT_DIR, script)), _REPO_ROOT)
            self.assertTrue(
                any(path == spec or (spec.endswith("/") and path.startswith(spec))
                    for spec in pathspecs),
                "%s is linted but does not set host_install_changed" % path)


if __name__ == "__main__":
    unittest.main()
