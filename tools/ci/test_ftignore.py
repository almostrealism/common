#!/usr/bin/env python3
"""Tests for ``tools/ci/ftignore.py``.

The fixture-driven tests share ``testdata/ftignore-cases.json`` with the Java
matcher's test (``FtignoreMatcherTest``), so the two implementations of the
``.ftignore`` rule cannot drift apart.
"""

import json
import os
import subprocess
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


class FtignoreMarkerIdentityTest(unittest.TestCase):
    """Covers marker-directory extraction and the marker-file predicate, the
    pieces the trust-aware resolution is built from."""

    def test_marker_directories_extracts_parent_dirs(self):
        self.assertEqual(
            {"", "docs/log", "src"},
            ftignore.marker_directories([
                ".ftignore", "docs/log/.ftignore", "src/.ftignore",
                "src/Main.java", "docs/log/entry.md", "weird.ftignore"]))

    def test_is_marker_file_matches_basename_only(self):
        self.assertTrue(ftignore.is_marker_file(".ftignore"))
        self.assertTrue(ftignore.is_marker_file("a/b/.ftignore"))
        self.assertTrue(ftignore.is_marker_file("a\\b\\.ftignore"))
        self.assertFalse(ftignore.is_marker_file("a/b/foo.ftignore"))
        self.assertFalse(ftignore.is_marker_file("a/b/c.md"))
        self.assertFalse(ftignore.is_marker_file(""))


class FtignoreTrustTest(unittest.TestCase):
    """A marker is honoured only when it exists in the trusted base tree, and a
    marker file is always a reviewable change. Resolution reads the real base
    tree through git, so this exercises the whole trust path."""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = self._tmp.name
        self._git("init", "-q")
        self._git("config", "user.email", "t@example.com")
        self._git("config", "user.name", "t")
        marked = os.path.join(self.root, "docs", "log")
        os.makedirs(marked)
        open(os.path.join(marked, ftignore.MARKER_FILE_NAME), "w").close()
        open(os.path.join(marked, "entry.md"), "w").close()
        self._git("add", "-A")
        self._git("commit", "-qm", "base")
        self.base = self._git("rev-parse", "HEAD").strip()

    def tearDown(self):
        self._tmp.cleanup()

    def _git(self, *args):
        return subprocess.run(
            ["git", *args], cwd=self.root, stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL, text=True, check=True).stdout

    def _exempt(self, markers, path):
        return ftignore.is_ignored_with_markers(markers, path) \
            and not ftignore.is_marker_file(path)

    def test_marker_directories_from_tree_reads_base(self):
        self.assertEqual({"docs/log"},
                         ftignore.marker_directories_from_tree(self.base, self.root))

    def test_unreadable_ref_fails_safe_to_empty(self):
        self.assertEqual(set(),
                         ftignore.marker_directories_from_tree("no-such-ref", self.root))

    def test_newly_added_marker_does_not_exempt_files_in_same_diff(self):
        markers = ftignore.marker_directories_from_tree(self.base, self.root)
        # The diff adds src/.ftignore beside src/Changed.java; the base tree has
        # no marker under src/, so neither is exempt from review.
        self.assertFalse(self._exempt(markers, "src/Changed.java"))
        self.assertFalse(self._exempt(markers, "src/.ftignore"))

    def test_established_marker_still_exempts_entries_but_not_the_marker(self):
        markers = ftignore.marker_directories_from_tree(self.base, self.root)
        self.assertTrue(self._exempt(markers, "docs/log/new-entry.md"))
        self.assertFalse(self._exempt(markers, "docs/log/.ftignore"))

    def test_cli_filter_base_keeps_new_marker_and_its_sibling(self):
        import io
        import contextlib
        buffer = io.StringIO()
        with contextlib.redirect_stdout(buffer):
            code = ftignore._main([
                "--root", self.root, "filter", "--base", "HEAD",
                "src/.ftignore", "src/Changed.java",
                "docs/log/new.md", "docs/log/.ftignore"])
        self.assertEqual(0, code)
        kept = buffer.getvalue().split()
        self.assertIn("src/.ftignore", kept)
        self.assertIn("src/Changed.java", kept)
        self.assertIn("docs/log/.ftignore", kept)
        self.assertNotIn("docs/log/new.md", kept)

    def test_cli_all_ignored_base_exit_codes(self):
        self.assertEqual(0, ftignore._main([
            "--root", self.root, "all-ignored", "--base", "HEAD", "docs/log/new.md"]))
        self.assertEqual(1, ftignore._main([
            "--root", self.root, "all-ignored", "--base", "HEAD",
            "src/.ftignore", "src/Changed.java"]))
        self.assertEqual(1, ftignore._main([
            "--root", self.root, "all-ignored", "--base", "HEAD", "docs/log/.ftignore"]))


if __name__ == "__main__":
    unittest.main()
