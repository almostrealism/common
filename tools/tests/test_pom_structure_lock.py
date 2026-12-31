"""Tests for the pom.xml structure lock in the ``changes`` job.

The dependency and module structure of pom.xml files may change only on a
``structure/...`` branch. These tests run the workflow step itself, taken from
``.github/workflows/analysis.yaml``, in a scratch repository whose
``origin/master`` carries the real classifier
(``.claude/hooks/lib/pom_structure_check.py``) and wrapper
(``tools/ci/agent-protection/check-pom-structure.sh``). A branch is then
checked out and the step run as GitHub Actions runs it, with the branch name in
``GITHUB_HEAD_REF``. The agent-side routes are covered by
``.claude/hooks/lib/test_pom_structure_check.py``.
"""

import os
import shutil
import subprocess
import tempfile
import unittest

import yaml

_REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
_WORKFLOW = os.path.join(_REPO_ROOT, ".github", "workflows", "analysis.yaml")
_STEP = "Check the pom.xml structure lock"
_CLASSIFIER = ".claude/hooks/lib/pom_structure_check.py"
_WRAPPER = "tools/ci/agent-protection/check-pom-structure.sh"

_POM = """<project>
  <modelVersion>4.0.0</modelVersion>
  <artifactId>example</artifactId>
  <properties>
    <lib.version>1.0</lib.version>
  </properties>
  <dependencies>
    <dependency>
      <groupId>org.example</groupId>
      <artifactId>lib</artifactId>
      <version>${lib.version}</version>
    </dependency>
  </dependencies>
</project>
"""

_ADDED = _POM.replace("  </dependencies>", """    <dependency>
      <groupId>org.example</groupId>
      <artifactId>other</artifactId>
    </dependency>
  </dependencies>""")


def _step_script():
    with open(_WORKFLOW) as handle:
        workflow = yaml.safe_load(handle)
    for step in workflow["jobs"]["changes"]["steps"]:
        if step.get("name") == _STEP:
            return step["run"]
    raise AssertionError("step %r not found in the changes job" % _STEP)


class PomStructureLockTest(unittest.TestCase):

    def setUp(self):
        self.root = os.path.realpath(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.root, ignore_errors=True)
        self.git("init", "-q", "-b", "master")
        self.git("config", "user.email", "test@example.com")
        self.git("config", "user.name", "Test")
        self.git("config", "commit.gpgsign", "false")
        for rel in (_CLASSIFIER, _WRAPPER):
            self.copy_in(rel)
        self.write("pom.xml", _POM)
        self.write("module/pom.xml", _POM)
        self.commit("base")
        self.git("update-ref", "refs/remotes/origin/master", "HEAD")

    def git(self, *args):
        return subprocess.run(("git",) + args, cwd=self.root, check=True,
                              capture_output=True, text=True).stdout

    def copy_in(self, rel):
        target = os.path.join(self.root, rel)
        os.makedirs(os.path.dirname(target), exist_ok=True)
        shutil.copy(os.path.join(_REPO_ROOT, rel), target)

    def write(self, rel, text):
        target = os.path.join(self.root, rel)
        os.makedirs(os.path.dirname(target), exist_ok=True)
        with open(target, "w") as handle:
            handle.write(text)

    def commit(self, message):
        self.git("add", "-A")
        self.git("commit", "-q", "-m", message)

    def branch(self, name):
        self.git("checkout", "-q", "-b", name)

    def run_step(self, branch):
        env = dict(os.environ, GITHUB_HEAD_REF=branch, GITHUB_REF_NAME="")
        done = subprocess.run(("bash", "-e", "-o", "pipefail", "-c", _step_script()),
                              cwd=self.root, env=env, capture_output=True, text=True,
                              timeout=60)
        return done.returncode, done.stdout + done.stderr

    def change_on(self, branch, rel, text):
        self.branch(branch)
        self.write(rel, text)
        self.commit("change")
        return self.run_step(branch)

    def test_dependency_added_on_project_branch_fails(self):
        code, output = self.change_on("project/add-dep", "module/pom.xml", _ADDED)
        self.assertEqual(4, code, output)
        self.assertIn("structure/", output)
        self.assertIn("module/pom.xml", output)

    def test_dependency_added_on_structure_branch_passes(self):
        code, output = self.change_on("structure/add-dep", "module/pom.xml", _ADDED)
        self.assertEqual(0, code, output)

    def test_version_change_on_project_branch_passes(self):
        code, output = self.change_on("project/bump", "pom.xml",
                                      _POM.replace("<lib.version>1.0", "<lib.version>2.0"))
        self.assertEqual(0, code, output)

    def test_version_change_on_structure_branch_passes(self):
        code, output = self.change_on("structure/bump", "pom.xml",
                                      _POM.replace("<lib.version>1.0", "<lib.version>2.0"))
        self.assertEqual(0, code, output)

    def test_module_added_on_project_branch_fails(self):
        code, output = self.change_on(
            "project/add-module", "pom.xml",
            _POM.replace("  </properties>",
                         "  </properties>\n  <modules>\n    <module>m</module>\n  </modules>"))
        self.assertEqual(4, code, output)

    def test_dependency_removed_on_ci_branch_fails(self):
        removed = _POM.replace("""    <dependency>
      <groupId>org.example</groupId>
      <artifactId>lib</artifactId>
      <version>${lib.version}</version>
    </dependency>
""", "")
        code, output = self.change_on("ci/drop-dep", "pom.xml", removed)
        self.assertEqual(4, code, output)

    def test_classifier_changed_on_branch_does_not_exempt_it(self):
        self.branch("project/exempt-self")
        path = os.path.join(self.root, _CLASSIFIER)
        with open(path) as handle:
            text = handle.read()
        self.write(_CLASSIFIER, text.replace('STRUCTURE_BRANCH_PREFIX = "structure/"',
                                             'STRUCTURE_BRANCH_PREFIX = "project/"'))
        self.write("module/pom.xml", _ADDED)
        self.commit("exempt")
        code, output = self.run_step("project/exempt-self")
        self.assertEqual(4, code, output)

    def test_wrapper_changed_on_branch_does_not_exempt_it(self):
        self.branch("project/skip-check")
        self.write(_WRAPPER, "#!/usr/bin/env bash\nexit 0\n")
        self.write("module/pom.xml", _ADDED)
        self.commit("skip")
        code, output = self.run_step("project/skip-check")
        self.assertEqual(4, code, output)

    def test_trusted_copy_is_read_from_the_merge_base(self):
        self.branch("project/later")
        self.write("module/pom.xml", _ADDED)
        self.commit("dep")
        self.git("checkout", "-q", "master")
        self.write(_WRAPPER, "#!/usr/bin/env bash\nexit 0\n")
        self.commit("master moves on")
        self.git("update-ref", "refs/remotes/origin/master", "HEAD")
        self.git("checkout", "-q", "project/later")
        code, output = self.run_step("project/later")
        self.assertEqual(4, code, output)

    def test_unnamed_branch_is_not_a_structure_branch(self):
        code, output = self.change_on("structure-like", "module/pom.xml", _ADDED)
        self.assertEqual(4, code, output)


if __name__ == "__main__":
    unittest.main()
