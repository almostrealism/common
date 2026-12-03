"""Guard: the ``changes`` job's ``filter_ignored`` fails closed.

``analysis.yaml``'s ``changes`` job pipes every path-based diff through a shell
function, ``filter_ignored``, which drops paths under a ``.ftignore``-marked
directory (see "The ``.ftignore`` marker" in ``tools/ci/README.md``). The
matcher it runs is extracted from the trusted base tree, not the pull request's
own checkout, so a change cannot replace it to drop reviewable paths. Two
failure modes would otherwise let a broken or hostile matcher clear a change
flag and skip the review and test pipeline, and both must fail *closed* —
treating every changed path as reviewable rather than producing an empty list:

* the trusted matcher could not be obtained (a head that predates the file, an
  unreadable base), so ``$FTIGNORE_TRUSTED`` is empty;
* the matcher exits non-zero after consuming its input (a bug in the trusted
  copy, a missing ``python3``).

These tests extract the real ``filter_ignored`` function from ``analysis.yaml``
and run it under ``bash`` against a failing, an absent and a working matcher, so
a rewrite that reintroduces the ``| filter_ignored || true`` empty-list hazard
fails here.
"""

import os
import re
import subprocess
import tempfile
import unittest

import yaml

_REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
_ANALYSIS = os.path.join(_REPO_ROOT, ".github", "workflows", "analysis.yaml")


def _filter_ignored_function():
    """The text of the ``filter_ignored`` shell function as it stands in the
    ``changes`` job, so these tests exercise the real code rather than a copy."""
    with open(_ANALYSIS) as handle:
        workflow = yaml.safe_load(handle)
    for step in workflow["jobs"]["changes"]["steps"]:
        if step.get("id") == "filter":
            match = re.search(r"^filter_ignored\(\) \{\n.*?\n\}",
                              step["run"], re.DOTALL | re.MULTILINE)
            if not match:
                raise AssertionError("filter_ignored function not found in the filter step")
            return match.group(0)
    raise AssertionError("no step with id 'filter' in the changes job")


_FILTER_IGNORED = _filter_ignored_function()


class FilterIgnoredFailClosedTest(unittest.TestCase):

    def _run(self, stdin, trusted_dir):
        script = _FILTER_IGNORED + "\nfilter_ignored\n"
        env = dict(os.environ)
        env["FTIGNORE_TRUSTED"] = trusted_dir
        env["BASE"] = "deadbeef"
        result = subprocess.run(
            ["bash", "-c", script], input=stdin, env=env,
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, check=True)
        return result.stdout.splitlines()

    def _write_matcher(self, directory, body):
        with open(os.path.join(directory, "ftignore.py"), "w") as handle:
            handle.write(body)

    def test_matcher_failure_falls_back_to_the_unfiltered_input(self):
        # A matcher that exits non-zero after consuming its input must not yield
        # an empty list: that would clear the change flag and skip review.
        with tempfile.TemporaryDirectory() as trusted:
            self._write_matcher(trusted, "import sys\nsys.exit(1)\n")
            self.assertEqual(
                self._run("a.java\ndocs/EXEMPT/x.md\n", trusted),
                ["a.java", "docs/EXEMPT/x.md"])

    def test_absent_trusted_matcher_falls_back_to_the_unfiltered_input(self):
        # No trusted matcher could be extracted from the base tree: every path
        # stays reviewable rather than being silently dropped.
        self.assertEqual(
            self._run("a.java\ndocs/EXEMPT/x.md\n", ""),
            ["a.java", "docs/EXEMPT/x.md"])

    def test_a_working_matcher_filters_its_input(self):
        # The success path still filters: only the non-exempt paths survive.
        with tempfile.TemporaryDirectory() as trusted:
            self._write_matcher(
                trusted,
                "import sys\n"
                "for line in sys.stdin:\n"
                "    if 'EXEMPT' not in line:\n"
                "        sys.stdout.write(line)\n")
            self.assertEqual(
                self._run("a.java\ndocs/EXEMPT/x.md\n", trusted),
                ["a.java"])

    def test_empty_input_yields_no_paths(self):
        with tempfile.TemporaryDirectory() as trusted:
            self._write_matcher(trusted, "import sys\nsys.exit(1)\n")
            self.assertEqual(self._run("", trusted), [])


if __name__ == "__main__":
    unittest.main()
