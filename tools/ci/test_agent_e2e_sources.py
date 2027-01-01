"""Tests for the agent end-to-end scripts' lookup of test classes by name.

run-fault-catalogue.sh and check-seam.sh find the fault catalogue and the
end-to-end suite by class name (agent-e2e/test-sources.sh) rather than by a
path in flowtree/runtime, so they follow those classes when the coding-agent
jobs move to another module. These drive the shell functions on scratch trees
and run both scripts' own selftests, which cover the same lookup two-sidedly.
"""
import os
import shutil
import subprocess
import tempfile
import unittest

_CI_DIR = os.path.dirname(os.path.abspath(__file__))
_REPO_ROOT = os.path.dirname(os.path.dirname(_CI_DIR))
_E2E = os.path.join(_CI_DIR, "agent-e2e")
_LIB = os.path.join(_E2E, "test-sources.sh")


def _bash(script, *args):
    """Runs a bash snippet with test-sources.sh loaded; returns the completed process."""
    return subprocess.run(["bash", "-c", '. "$0"; ' + script, _LIB] + list(args),
                          capture_output=True, text=True, timeout=120, check=False)


class TestSourcesTest(unittest.TestCase):
    """test_source_paths and module_of_test_source, on a scratch tree."""

    def setUp(self):
        self.root = tempfile.mkdtemp(prefix="agent-e2e-sources-")
        self.addCleanup(shutil.rmtree, self.root)

    def _touch(self, rel):
        path = os.path.join(self.root, rel)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        open(path, "w", encoding="utf-8").close()

    def _paths(self, cls):
        result = _bash('test_source_paths "$1" "$2"', cls, self.root)
        self.assertEqual(0, result.returncode, result.stderr)
        return [line for line in result.stdout.splitlines() if line]

    def test_finds_a_class_by_simple_and_qualified_name(self):
        self._touch("flowtree/runtime/src/test/java/io/flowtree/jobs/AgentJobFaultCatalogue.java")
        want = ["flowtree/runtime/src/test/java/io/flowtree/jobs/AgentJobFaultCatalogue.java"]
        self.assertEqual(want, self._paths("AgentJobFaultCatalogue"))
        self.assertEqual(want, self._paths("io.flowtree.jobs.AgentJobFaultCatalogue"))

    def test_follows_a_class_to_its_new_module(self):
        self._touch("flowtree/jobs/src/test/java/io/flowtree/jobs/AgentJobFaultCatalogue.java")
        self.assertEqual(["flowtree/jobs/src/test/java/io/flowtree/jobs/AgentJobFaultCatalogue.java"],
                         self._paths("AgentJobFaultCatalogue"))

    def test_ignores_main_sources_build_output_and_longer_names(self):
        self._touch("flowtree/runtime/src/main/java/io/x/Catalogue.java")
        self._touch("flowtree/runtime/target/src/test/java/io/x/Catalogue.java")
        self._touch("flowtree/runtime/src/test/java/io/x/OtherCatalogue.java")
        self.assertEqual([], self._paths("Catalogue"))

    def test_reports_every_copy(self):
        self._touch("flowtree/agents/src/test/java/io/x/Twice.java")
        self._touch("flowtree/controller/src/test/java/io/y/Twice.java")
        self.assertEqual(2, len(self._paths("Twice")))

    def test_module_of_a_source(self):
        for path, module in (
                ("flowtree/runtime/src/test/java/io/x/A.java", "flowtree/runtime"),
                ("flowtree/controller/src/test/java/A.java", "flowtree/controller"),
                ("src/test/java/io/x/A.java", ".")):
            with self.subTest(path=path):
                result = _bash('module_of_test_source "$1"', path)
                self.assertEqual(module, result.stdout.strip())


class SelftestsTest(unittest.TestCase):
    """The scripts' own selftests pass against the repository as it is."""

    def _selftest(self, script):
        result = subprocess.run(["bash", os.path.join(_E2E, script), "selftest"],
                                capture_output=True, text=True, timeout=300, check=False,
                                cwd=_REPO_ROOT)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        return result.stdout

    def test_fault_catalogue_selftest(self):
        out = self._selftest("run-fault-catalogue.sh")
        self.assertIn("follows the class when it moves", out)
        self.assertIn("refuses a class that is in no module or in more than one", out)

    def test_seam_selftest(self):
        out = self._selftest("check-seam.sh")
        self.assertIn("flags a listed class that no module holds", out)
        self.assertIn("finds the suite in whichever module holds it", out)


if __name__ == "__main__":
    unittest.main()
