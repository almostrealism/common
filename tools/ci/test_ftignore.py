#!/usr/bin/env python3
"""Tests for ``tools/ci/ftignore.py``.

The fixture-driven tests share ``testdata/ftignore-cases.json`` with the Java
matcher's test (``FtignoreMatcherTest``), so the two implementations of the
``.ftignore`` rule cannot drift apart.
"""

import json
import os
import tempfile
import unittest

import ftignore

FIXTURES = os.path.join(os.path.dirname(__file__), "testdata", "ftignore-cases.json")


def _load_cases():
    with open(FIXTURES, encoding="utf-8") as handle:
        return json.load(handle)["cases"]


class FtignoreFixtureTest(unittest.TestCase):
    """Drives every shared fixture case through both forms of the rule."""

    def test_pure_form_matches_fixtures(self):
        for case in _load_cases():
            self.assertEqual(
                case["ignored"],
                ftignore.is_ignored_with_markers(set(case["markers"]), case["path"]),
                "pure form: %s" % case["name"])

    def test_disk_form_matches_fixtures(self):
        for case in _load_cases():
            with tempfile.TemporaryDirectory() as root:
                for marker in case["markers"]:
                    directory = os.path.join(root, marker) if marker else root
                    os.makedirs(directory, exist_ok=True)
                    with open(os.path.join(directory, ftignore.MARKER_FILE_NAME),
                              "w", encoding="utf-8") as handle:
                        handle.write("")
                self.assertEqual(
                    case["ignored"],
                    ftignore.is_ignored(root, case["path"]),
                    "disk form: %s" % case["name"])


class FtignoreHelperTest(unittest.TestCase):
    """Covers the aggregate helpers the CI scripts call."""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = self._tmp.name
        marked = os.path.join(self.root, "docs", "internals", "vendor-promotion-log")
        os.makedirs(marked)
        with open(os.path.join(marked, ftignore.MARKER_FILE_NAME), "w",
                  encoding="utf-8") as handle:
            handle.write("")

    def tearDown(self):
        self._tmp.cleanup()

    def test_all_ignored_true_when_every_path_is_ignored(self):
        self.assertTrue(ftignore.all_ignored(self.root, [
            "docs/internals/vendor-promotion-log/a.md",
            "docs/internals/vendor-promotion-log/sub/b.md"]))

    def test_all_ignored_false_when_any_path_is_not_ignored(self):
        self.assertFalse(ftignore.all_ignored(self.root, [
            "docs/internals/vendor-promotion-log/a.md",
            "engine/ml/src/main/java/Foo.java"]))

    def test_empty_input_is_not_all_ignored(self):
        self.assertFalse(ftignore.all_ignored(self.root, []))
        self.assertFalse(ftignore.all_ignored(self.root, [""]))


if __name__ == "__main__":
    unittest.main()
