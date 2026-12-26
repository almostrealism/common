"""Tests for flowtree-modules.py, the reactor-derived module list of test-flowtree."""
import importlib.util
import io
import os
import shutil
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout

_CI_DIR = os.path.dirname(os.path.abspath(__file__))
_REPO_ROOT = os.path.dirname(os.path.dirname(_CI_DIR))
_SCRIPT = os.path.join(_CI_DIR, "flowtree-modules.py")

_spec = importlib.util.spec_from_file_location("flowtree_modules", _SCRIPT)
flowtree_modules = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(flowtree_modules)

# Today's flowtree family, the floor the workflow passes as --require.
TODAY = ["flowtree/graphpersist", "flowtree/api", "flowtree/base",
         "flowtree/python", "flowtree/agents", "flowtree/runtime"]
PLANNED = ["flowtree/controller", "flowtree/jobs"]

_POM = """<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <modules>
{modules}
  </modules>
  <profiles>
    <profile>
      <id>extra</id>
      <modules><module>flowtree/profile-only</module></modules>
    </profile>
  </profiles>
</project>
"""


class FlowtreeModulesTest(unittest.TestCase):
    """The module list follows the reactor, and refuses to drop a module silently."""

    def setUp(self):
        self.root = tempfile.mkdtemp(prefix="flowtree-modules-")
        self.addCleanup(shutil.rmtree, self.root)

    def _tree(self, reactor, directories=None):
        """Writes a root pom listing ``reactor`` and a pom.xml in each directory."""
        lines = "\n".join("    <module>%s</module>" % m for m in ["base/meta"] + reactor + ["tools"])
        with open(os.path.join(self.root, "pom.xml"), "w", encoding="utf-8") as f:
            f.write(_POM.format(modules=lines))
        for module in ["base/meta", "tools"] + (reactor if directories is None else directories):
            os.makedirs(os.path.join(self.root, module), exist_ok=True)
            with open(os.path.join(self.root, module, "pom.xml"), "w", encoding="utf-8") as f:
                f.write("<project/>")

    def _main(self, *args):
        out, err = io.StringIO(), io.StringIO()
        with redirect_stdout(out), redirect_stderr(err):
            code = flowtree_modules.main(["--root", self.root] + list(args))
        return code, out.getvalue().strip(), err.getvalue()

    def _floor(self):
        return ["--require", ",".join(TODAY), "--planned", ",".join(PLANNED)]

    def test_today_lists_the_six_modules_and_notes_the_absent_planned_ones(self):
        self._tree(TODAY)
        code, out, err = self._main(*self._floor())
        self.assertEqual(0, code, err)
        self.assertEqual(",".join(TODAY), out)
        self.assertIn("::notice::flowtree/controller (planned) is not in the reactor yet", err)
        self.assertIn("::notice::flowtree/jobs (planned) is not in the reactor yet", err)
        self.assertNotIn("::error::", err)

    def test_a_controller_module_is_tested_once_the_reactor_lists_it(self):
        self._tree(TODAY + ["flowtree/controller"])
        code, out, err = self._main(*self._floor())
        self.assertEqual(0, code, err)
        self.assertEqual(TODAY + ["flowtree/controller"], out.split(","))
        self.assertIn("flowtree/controller (planned) is in the reactor and is tested", err)

    def test_a_jobs_module_is_tested_too_whichever_home_the_jobs_get(self):
        self._tree(TODAY + ["flowtree/jobs", "flowtree/controller"])
        code, out, _ = self._main(*self._floor())
        self.assertEqual(0, code)
        self.assertEqual(TODAY + ["flowtree/jobs", "flowtree/controller"], out.split(","))

    def test_a_module_no_list_anticipated_is_still_tested(self):
        self._tree(TODAY + ["flowtree/something-new"])
        code, out, _ = self._main(*self._floor())
        self.assertEqual(0, code)
        self.assertIn("flowtree/something-new", out.split(","))

    def test_a_required_module_that_leaves_the_reactor_fails(self):
        reactor = [m for m in TODAY if m != "flowtree/python"]
        self._tree(reactor)
        code, out, err = self._main(*self._floor())
        self.assertEqual(1, code)
        self.assertEqual("", out)
        self.assertIn("::error::flowtree/python is required but is not a reactor module", err)

    def test_a_module_directory_the_reactor_does_not_list_fails(self):
        self._tree(TODAY, directories=TODAY + ["flowtree/controller"])
        code, out, err = self._main(*self._floor())
        self.assertEqual(1, code)
        self.assertEqual("", out)
        self.assertIn("flowtree/controller/pom.xml exists but the root pom.xml does not list", err)

    def test_a_reactor_module_without_a_pom_fails(self):
        self._tree(TODAY + ["flowtree/controller"], directories=TODAY)
        code, _, err = self._main(*self._floor())
        self.assertEqual(1, code)
        self.assertIn("flowtree/controller is a reactor module but flowtree/controller/pom.xml does not exist", err)

    def test_every_problem_is_reported_not_only_the_first(self):
        self._tree(["flowtree/api"], directories=["flowtree/api", "flowtree/stray"])
        code, _, err = self._main(*self._floor())
        self.assertEqual(1, code)
        self.assertIn("flowtree/stray/pom.xml exists", err)
        self.assertIn("flowtree/runtime is required", err)
        self.assertIn("flowtree/base is required", err)

    def test_an_empty_family_fails(self):
        self._tree([])
        code, _, err = self._main()
        self.assertEqual(1, code)
        self.assertIn("lists no module under flowtree/", err)

    def test_an_unreadable_pom_fails(self):
        with open(os.path.join(self.root, "pom.xml"), "w", encoding="utf-8") as f:
            f.write("<project><modules>")
        code, _, err = self._main()
        self.assertEqual(1, code)
        self.assertIn("::error::cannot read the reactor pom.xml", err)

    def test_profile_modules_and_other_families_are_not_listed(self):
        self._tree(TODAY)
        _, out, _ = self._main()
        self.assertNotIn("flowtree/profile-only", out)
        self.assertNotIn("tools", out.split(","))
        self.assertNotIn("base/meta", out.split(","))

    def test_the_repository_reactor_yields_at_least_todays_modules(self):
        out, err = io.StringIO(), io.StringIO()
        with redirect_stdout(out), redirect_stderr(err):
            code = flowtree_modules.main(["--root", _REPO_ROOT] + self._floor())
        self.assertEqual(0, code, err.getvalue())
        for module in TODAY:
            self.assertIn(module, out.getvalue().strip().split(","))


if __name__ == "__main__":
    unittest.main()
