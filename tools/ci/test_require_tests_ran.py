"""Tests for require-tests-ran.py, the check that a barrier test really ran."""
import importlib.util
import io
import os
import shutil
import tempfile
import unittest
from contextlib import redirect_stderr

_CI_DIR = os.path.dirname(os.path.abspath(__file__))
_SCRIPT = os.path.join(_CI_DIR, "require-tests-ran.py")

_spec = importlib.util.spec_from_file_location("require_tests_ran", _SCRIPT)
require_tests_ran = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(require_tests_ran)

_SOURCE = "flowtree/runtime/src/test/java/io/flowtree/PlatformIndependenceTest.java"
_REPORT = "flowtree/runtime/target/surefire-reports/TEST-io.flowtree.PlatformIndependenceTest.xml"


class RequireTestsRanTest(unittest.TestCase):
    """Absent is a notice; present must have run every case, and passed."""

    def setUp(self):
        self.root = tempfile.mkdtemp(prefix="require-tests-ran-")
        self.addCleanup(shutil.rmtree, self.root)

    def _write(self, rel, text=""):
        path = os.path.join(self.root, rel)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "w", encoding="utf-8") as f:
            f.write(text)

    def _report(self, tests, skipped=0, failures=0, errors=0, rel=_REPORT):
        self._write(rel, '<?xml version="1.0"?><testsuite name="io.flowtree.PlatformIndependenceTest" '
                         'tests="%d" skipped="%d" failures="%d" errors="%d"/>'
                         % (tests, skipped, failures, errors))

    def _main(self, *names):
        err = io.StringIO()
        args = ["--root", self.root]
        for name in names or ("PlatformIndependenceTest",):
            args += ["--test", name]
        with redirect_stderr(err):
            code = require_tests_ran.main(args)
        return code, err.getvalue()

    def test_a_test_not_yet_written_is_a_notice_and_passes(self):
        code, err = self._main()
        self.assertEqual(0, code)
        self.assertIn("::notice::PlatformIndependenceTest is not in the tree yet", err)
        self.assertNotIn("::error::", err)

    def test_a_test_that_ran_and_passed_passes(self):
        self._write(_SOURCE)
        self._report(tests=3)
        code, err = self._main()
        self.assertEqual(0, code, err)
        self.assertIn("PlatformIndependenceTest ran 3 test(s) in flowtree/runtime", err)

    def test_a_test_with_no_report_fails(self):
        self._write(_SOURCE)
        code, err = self._main()
        self.assertEqual(1, code)
        self.assertIn("has no surefire report for it: the test did not run", err)

    def test_a_skipped_case_fails(self):
        self._write(_SOURCE)
        self._report(tests=2, skipped=1)
        code, err = self._main()
        self.assertEqual(1, code)
        self.assertIn("1 skipped", err)

    def test_a_wholly_skipped_class_fails(self):
        self._write(_SOURCE)
        self._report(tests=2, skipped=2)
        self.assertEqual(1, self._main()[0])

    def test_a_report_with_no_cases_fails(self):
        self._write(_SOURCE)
        self._report(tests=0)
        code, err = self._main()
        self.assertEqual(1, code)
        self.assertIn("recorded no test cases", err)

    def test_a_failed_or_erroneous_case_fails(self):
        self._write(_SOURCE)
        self._report(tests=2, failures=1)
        self.assertEqual(1, self._main()[0])
        self._report(tests=2, errors=1)
        self.assertEqual(1, self._main()[0])

    def test_the_report_is_read_from_the_module_that_holds_the_source(self):
        moved = "flowtree/controller/src/test/java/io/flowtree/PlatformIndependenceTest.java"
        self._write(moved)
        self._report(tests=1)
        code, err = self._main()
        self.assertEqual(1, code)
        self.assertIn("flowtree/controller has no surefire report", err)

    def test_build_output_is_not_taken_for_a_source(self):
        self._write("flowtree/runtime/target/src/test/java/io/flowtree/PlatformIndependenceTest.java")
        code, err = self._main()
        self.assertEqual(0, code)
        self.assertIn("is not in the tree yet", err)

    def test_a_similarly_named_report_does_not_count(self):
        self._write(_SOURCE)
        self._report(tests=1, rel="flowtree/runtime/target/surefire-reports/"
                                  "TEST-io.flowtree.NotPlatformIndependenceTest.xml")
        self.assertEqual(1, self._main()[0])

    def test_every_named_class_is_checked(self):
        self._write(_SOURCE)
        self._report(tests=1)
        self._write("flowtree/runtime/src/test/java/io/flowtree/NoControllerSuiteTest.java")
        code, err = self._main("PlatformIndependenceTest", "NoControllerSuiteTest")
        self.assertEqual(1, code)
        self.assertIn("NoControllerSuiteTest exists", err)

    def test_naming_no_class_fails(self):
        err = io.StringIO()
        with redirect_stderr(err):
            self.assertEqual(1, require_tests_ran.main(["--root", self.root]))


if __name__ == "__main__":
    unittest.main()
