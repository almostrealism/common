"""Guard: earlier QA round branches that never carried a commit are deleted,
and nothing else is.

Every QA round pushes a ``<prefix><UTC timestamp>`` branch before its agent
starts. A round that finds nothing — and every run of the tracker-only
backlog-triage round — commits nothing, so its branch would stay on the remote
for good. ``tools/ci/retire-empty-round-branches.sh`` deletes such branches
once the next round has pushed its own. Deleting a branch cannot be undone, so
these tests exercise it against a real git remote and pin the cases that must
survive: the round just created (it is the cadence gate's interval record), a
branch carrying a commit the default branch lacks, and a branch of another
prefix. The workflow tests pin where ``qa-round.yaml`` runs it: after the new
branch is pushed, and never on a forced run.
"""

import os
import shutil
import subprocess
import tempfile
import unittest

import yaml

_REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
_SCRIPT = os.path.join(_REPO_ROOT, "tools", "ci", "retire-empty-round-branches.sh")
_WORKFLOW = os.path.join(_REPO_ROOT, ".github", "workflows", "qa-round.yaml")

_PREFIX = "qa/backlog-triage-"
_STEP = "Delete previous rounds' empty branches"


class RetireEmptyRoundBranchesTests(unittest.TestCase):
    """The script, run against a throwaway bare remote."""

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="retire-round-branches-")
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.origin = os.path.join(self.tmp, "origin.git")
        self.work = os.path.join(self.tmp, "work")
        self._git("init", "-q", "--bare", self.origin, cwd=self.tmp)
        self._git("init", "-q", "-b", "master", self.work, cwd=self.tmp)
        self._git("config", "user.email", "t@t.t")
        self._git("config", "user.name", "t")
        self._git("commit", "-q", "--allow-empty", "-m", "init")
        self._git("remote", "add", "origin", self.origin)
        self._git("push", "-q", "origin", "master")

    def _git(self, *args, cwd=None):
        return subprocess.run(["git"] + list(args), cwd=cwd or self.work,
                              check=True, capture_output=True, text=True).stdout

    def _advance_master(self, message):
        """Adds a commit to master and publishes it."""
        self._git("checkout", "-q", "master")
        self._git("commit", "-q", "--allow-empty", "-m", message)
        self._git("push", "-q", "origin", "master")

    def _branch(self, name, commit=False):
        """Publishes a branch at master's tip, with a commit of its own when
        ``commit`` is set."""
        self._git("checkout", "-q", "-b", name, "master")
        if commit:
            self._git("commit", "-q", "--allow-empty", "-m", "work on " + name)
        self._git("push", "-q", "origin", name)
        self._git("checkout", "-q", "master")

    def _remote_branches(self):
        out = self._git("ls-remote", "--heads", "origin")
        return {line.split("\t")[1][len("refs/heads/"):] for line in out.splitlines()}

    def _run(self, keep, prefix=_PREFIX, base="master", dry_run="false", unset=()):
        env = dict(os.environ)
        env.update({"BRANCH_PREFIX": prefix, "KEEP_BRANCH": keep,
                    "BASE_BRANCH": base, "REMOTE": "origin", "DRY_RUN": dry_run})
        for name in unset:
            env.pop(name, None)
        return subprocess.run(["bash", _SCRIPT], cwd=self.work, env=env,
                              capture_output=True, text=True)

    def test_an_earlier_branch_with_no_commit_of_its_own_is_deleted(self):
        self._branch(_PREFIX + "20261201-000000")
        self._advance_master("a later merge")
        self._branch(_PREFIX + "20261202-000000")

        result = self._run(keep=_PREFIX + "20261202-000000")

        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("deleted=" + _PREFIX + "20261201-000000", result.stdout)
        self.assertNotIn(_PREFIX + "20261201-000000", self._remote_branches())

    def test_the_round_just_created_is_never_deleted(self):
        self._branch(_PREFIX + "20261202-000000")

        result = self._run(keep=_PREFIX + "20261202-000000")

        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn(_PREFIX + "20261202-000000", self._remote_branches())
        self.assertNotIn("deleted=", result.stdout)

    def test_a_branch_carrying_unmerged_work_is_kept(self):
        self._branch(_PREFIX + "20261201-000000", commit=True)
        self._branch(_PREFIX + "20261202-000000")

        result = self._run(keep=_PREFIX + "20261202-000000")

        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("kept=" + _PREFIX + "20261201-000000", result.stdout)
        self.assertIn(_PREFIX + "20261201-000000", self._remote_branches())

    def test_a_branch_whose_work_was_merged_is_deleted(self):
        self._branch(_PREFIX + "20261201-000000", commit=True)
        self._git("merge", "-q", "--ff-only", _PREFIX + "20261201-000000")
        self._git("push", "-q", "origin", "master")
        self._branch(_PREFIX + "20261202-000000")

        result = self._run(keep=_PREFIX + "20261202-000000")

        self.assertEqual(0, result.returncode, result.stderr)
        self.assertNotIn(_PREFIX + "20261201-000000", self._remote_branches())

    def test_branches_of_another_prefix_are_untouched(self):
        self._branch("qa/defect-20261201-000000")
        self._branch("other/" + _PREFIX + "20261201-000000")
        self._branch(_PREFIX + "20261202-000000")

        result = self._run(keep=_PREFIX + "20261202-000000")

        self.assertEqual(0, result.returncode, result.stderr)
        remote = self._remote_branches()
        self.assertIn("qa/defect-20261201-000000", remote)
        self.assertIn("other/" + _PREFIX + "20261201-000000", remote)
        self.assertEqual({"master", "qa/defect-20261201-000000",
                          "other/" + _PREFIX + "20261201-000000",
                          _PREFIX + "20261202-000000"}, remote)

    def test_a_dry_run_reports_but_deletes_nothing(self):
        self._branch(_PREFIX + "20261201-000000")
        self._branch(_PREFIX + "20261202-000000")

        result = self._run(keep=_PREFIX + "20261202-000000", dry_run="true")

        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("deleted=" + _PREFIX + "20261201-000000", result.stdout)
        self.assertIn(_PREFIX + "20261201-000000", self._remote_branches())

    def test_an_unknown_base_branch_deletes_nothing(self):
        self._branch(_PREFIX + "20261201-000000")
        self._branch(_PREFIX + "20261202-000000")

        result = self._run(keep=_PREFIX + "20261202-000000", base="no-such-branch")

        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("::warning::", result.stdout)
        self.assertIn(_PREFIX + "20261201-000000", self._remote_branches())

    def test_a_missing_required_variable_fails(self):
        for name in ("BRANCH_PREFIX", "KEEP_BRANCH", "BASE_BRANCH"):
            with self.subTest(name=name):
                result = self._run(keep=_PREFIX + "20261202-000000", unset=(name,))
                self.assertEqual(1, result.returncode)
                self.assertIn(name, result.stderr)


class RetireEmptyRoundBranchesWiringTests(unittest.TestCase):
    """Where qa-round.yaml runs the script."""

    @classmethod
    def setUpClass(cls):
        with open(_WORKFLOW) as f:
            job = next(iter(yaml.safe_load(f)["jobs"].values()))
        cls.steps = job["steps"]
        cls.names = [s.get("name") for s in cls.steps]

    def _step(self, name):
        return self.steps[self.names.index(name)]

    def test_it_runs_after_the_new_branch_is_pushed(self):
        self.assertLess(self.names.index("Create QA branch"), self.names.index(_STEP))

    def test_it_keeps_the_new_branch_and_runs_the_script(self):
        step = self._step(_STEP)
        self.assertEqual("${{ steps.qa_branch.outputs.branch }}", step["env"]["KEEP_BRANCH"])
        self.assertEqual("${{ inputs.branch-prefix }}", step["env"]["BRANCH_PREFIX"])
        self.assertIn("tools/ci/retire-empty-round-branches.sh", step["run"])
        self.assertIn("$FRAMEWORK/", step["run"])

    def test_it_never_runs_on_a_forced_round_or_without_a_new_branch(self):
        condition = self._step(_STEP)["if"]
        self.assertIn("steps.decide.outputs.reason != 'forced'", condition)
        self.assertIn("steps.qa_branch.outcome == 'success'", condition)


if __name__ == "__main__":
    unittest.main()
