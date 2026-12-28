"""Tests for the pom.xml build-structure rule on the agent's own routes.

The edit hook (block-pom-write.sh) is run as Claude Code runs it, with a JSON
payload on stdin, against a pom.xml in a scratch repository checked out on the
branch under test. The shell-write route (source_write_check.py) is run over the
same repository after the file was changed on disk. The CI side of the rule is
covered by tools/tests/test_pom_structure_lock.py.
"""

import json
import os
import shutil
import subprocess
import tempfile
import unittest

import pom_structure_check
import source_write_check

HOOK = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                    "block-pom-write.sh")

POM = """<project>
  <modelVersion>4.0.0</modelVersion>
  <artifactId>example</artifactId>
  <properties>
    <lib.version>1.0</lib.version>
  </properties>
  <dependencies>
    <dependency>
      <groupId>org.example</groupId>
      <artifactId>lib</artifactId>
      <version>1.0</version>
    </dependency>
  </dependencies>
</project>
"""

NEW_DEPENDENCY = """    <dependency>
      <groupId>org.example</groupId>
      <artifactId>other</artifactId>
    </dependency>
  </dependencies>"""


def _git(root, *args):
    subprocess.run(("git",) + args, cwd=root, check=True, capture_output=True)


class _Repository(unittest.TestCase):
    """A scratch repository holding one committed pom.xml."""

    def setUp(self):
        self.root = os.path.realpath(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.root, ignore_errors=True)
        _git(self.root, "init", "-q", "-b", "master")
        _git(self.root, "config", "user.email", "test@example.com")
        _git(self.root, "config", "user.name", "Test")
        _git(self.root, "config", "commit.gpgsign", "false")
        self.pom = os.path.join(self.root, "pom.xml")
        with open(self.pom, "w") as handle:
            handle.write(POM)
        _git(self.root, "add", "pom.xml")
        _git(self.root, "commit", "-q", "-m", "base")

    def on(self, branch):
        """Check the repository out on ``branch``."""
        _git(self.root, "checkout", "-q", "-b", branch)

    def hook(self, payload):
        """Run the edit hook; return ``(exit code, stderr)``."""
        done = subprocess.run(("bash", HOOK), input=json.dumps(payload),
                              capture_output=True, text=True, timeout=30)
        return done.returncode, done.stderr

    def edit(self, old, new):
        return {"tool_name": "Edit",
                "tool_input": {"file_path": self.pom, "old_string": old, "new_string": new}}

    def add_dependency(self):
        return self.edit("  </dependencies>", NEW_DEPENDENCY)

    def bump_version(self):
        return self.edit("<lib.version>1.0</lib.version>", "<lib.version>2.0</lib.version>")


class EditHookTest(_Repository):

    def test_structural_edit_is_refused_on_project_branch(self):
        self.on("project/add-dependency")
        code, stderr = self.hook(self.add_dependency())
        self.assertEqual(2, code)
        self.assertIn("structure/", stderr)
        self.assertIn("<dependency>", stderr)

    def test_structural_edit_refusal_says_blocked(self):
        self.on("project/add-dependency")
        self.assertIn("BLOCKED: This pom.xml edit changes", self.hook(self.add_dependency())[1])

    def test_structural_edit_is_allowed_on_structure_branch(self):
        self.on("structure/add-dependency")
        self.assertEqual(0, self.hook(self.add_dependency())[0])

    def test_version_edit_is_allowed_on_project_branch(self):
        self.on("project/bump")
        self.assertEqual(0, self.hook(self.bump_version())[0])

    def test_version_edit_is_allowed_on_structure_branch(self):
        self.on("structure/bump")
        self.assertEqual(0, self.hook(self.bump_version())[0])

    def test_dependency_version_line_is_not_structural(self):
        self.on("project/bump")
        payload = self.edit("      <version>1.0</version>", "      <version>2.0</version>")
        self.assertEqual(0, self.hook(payload)[0])

    def test_module_edit_is_refused_on_project_branch(self):
        self.on("project/add-module")
        payload = self.edit("  </properties>",
                            "  </properties>\n  <modules>\n    <module>x</module>\n  </modules>")
        self.assertEqual(2, self.hook(payload)[0])

    def test_detached_head_refuses_structural_edit(self):
        _git(self.root, "checkout", "-q", "--detach")
        code, stderr = self.hook(self.add_dependency())
        self.assertEqual(2, code)
        self.assertIn("could not be determined", stderr)

    def test_detached_head_allows_version_edit(self):
        _git(self.root, "checkout", "-q", "--detach")
        self.assertEqual(0, self.hook(self.bump_version())[0])

    def test_path_outside_any_repository_refuses_structural_edit(self):
        outside = os.path.realpath(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, outside, ignore_errors=True)
        payload = {"tool_name": "Write",
                   "tool_input": {"file_path": os.path.join(outside, "pom.xml"), "content": POM}}
        self.assertEqual(2, self.hook(payload)[0])

    def test_new_pom_in_new_directory_uses_repository_branch(self):
        self.on("structure/new-module")
        payload = {"tool_name": "Write",
                   "tool_input": {"file_path": os.path.join(self.root, "newmod", "sub", "pom.xml"),
                                  "content": POM}}
        self.assertEqual(0, self.hook(payload)[0])

    def test_write_adding_dependency_is_refused_on_project_branch(self):
        self.on("project/write")
        content = POM.replace("  </dependencies>", NEW_DEPENDENCY)
        payload = {"tool_name": "Write", "tool_input": {"file_path": self.pom, "content": content}}
        self.assertEqual(2, self.hook(payload)[0])

    def test_multi_edit_is_checked(self):
        self.on("project/multi")
        payload = {"tool_name": "MultiEdit", "tool_input": {
            "file_path": self.pom,
            "edits": [{"old_string": "<lib.version>1.0</lib.version>",
                       "new_string": "<lib.version>2.0</lib.version>"},
                      {"old_string": "  </dependencies>", "new_string": NEW_DEPENDENCY}]}}
        self.assertEqual(2, self.hook(payload)[0])

    def test_branch_of_a_dependent_checkout_is_its_own(self):
        self.on("project/primary")
        other = os.path.join(self.root, "dependent")
        os.makedirs(other)
        _git(other, "init", "-q", "-b", "structure/primary")
        self.assertEqual("structure/primary",
                         pom_structure_check.repository_branch(os.path.join(other, "pom.xml")))

    def test_other_files_are_ignored(self):
        self.on("project/other")
        payload = {"tool_name": "Write", "tool_input": {
            "file_path": os.path.join(self.root, "notes.md"), "content": "<dependency>"}}
        self.assertEqual(0, self.hook(payload)[0])


class ShellWriteRouteTest(_Repository):

    def setUp(self):
        super().setUp()
        source_write_check.STATE_DIR = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, source_write_check.STATE_DIR, ignore_errors=True)

    def write_on_disk(self, text):
        with open(self.pom, "w") as handle:
            handle.write(text)

    def test_structural_shell_write_is_reported_on_project_branch(self):
        self.on("project/sed")
        self.write_on_disk(POM.replace("  </dependencies>", NEW_DEPENDENCY))
        found = source_write_check.violations(self.root)
        self.assertTrue(any("structure/" in report for report in found), found)

    def test_shell_write_report_does_not_claim_a_block(self):
        self.on("project/sed")
        self.write_on_disk(POM.replace("  </dependencies>", NEW_DEPENDENCY))
        reports = [r for r in source_write_check.violations(self.root) if "structure/" in r]
        self.assertTrue(reports)
        self.assertFalse(any(r.startswith("BLOCKED") for r in reports), reports)
        self.assertTrue(any(r.startswith("A shell command changed") for r in reports), reports)

    def test_structural_shell_write_is_quiet_on_structure_branch(self):
        self.on("structure/sed")
        self.write_on_disk(POM.replace("  </dependencies>", NEW_DEPENDENCY))
        self.assertEqual([], source_write_check.violations(self.root))

    def test_version_shell_write_is_quiet(self):
        self.on("project/sed")
        self.write_on_disk(POM.replace("<lib.version>1.0", "<lib.version>2.0"))
        self.assertEqual([], source_write_check.violations(self.root))


if __name__ == "__main__":
    unittest.main()
