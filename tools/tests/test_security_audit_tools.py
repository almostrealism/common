"""Tests for the dependency audit helpers in tools/security."""
import os
import sys
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "security"))

import resolved_to_sbom  # noqa: E402
import summarize_osv  # noqa: E402


class VersionKeyTest(unittest.TestCase):
    """Version ordering ignores Final, GA and jre markers."""

    def test_markers_are_ignored(self):
        self.assertEqual(summarize_osv.version_key("4.1.19.Final"), (4, 1, 19))
        self.assertEqual(summarize_osv.version_key("31.1-jre"), (31, 1))
        self.assertEqual(summarize_osv.version_key("9.4.6.v20170531"), (9, 4, 6))

    def test_ordering(self):
        self.assertLess(summarize_osv.version_key("9.0.4"), summarize_osv.version_key("9.0.121"))


class SummaryTest(unittest.TestCase):
    """A vulnerable package yields its nearest fix."""

    def test_row_reports_fix(self):
        vuln = {"id": "GHSA-x", "affected": [{
            "package": {"name": "g:a"},
            "ranges": [{"events": [{"introduced": "0"}, {"fixed": "1.2.3"}]}]}]}
        record = {"modules": {"m"}, "groups": {"CVE-1": 7.5}, "vulns": {"GHSA-x": vuln}}
        columns = summarize_osv.row("g:a", "1.2.0", record)
        self.assertEqual(columns[5], "1.2.3")
        self.assertEqual(columns[6], "1.2.3")

    def test_unfixed_is_none(self):
        vuln = {"id": "GHSA-y", "affected": [{
            "package": {"name": "g:a"}, "versions": ["1.0"], "ranges": []}]}
        record = {"modules": {"m"}, "groups": {"CVE-2": 5.0}, "vulns": {"GHSA-y": vuln}}
        self.assertEqual(summarize_osv.row("g:a", "1.0", record)[6], "none")


class SbomTest(unittest.TestCase):
    """The SBOM carries a purl per component."""

    def test_purl(self):
        document = resolved_to_sbom.sbom("m", [("g", "a", "1")])
        self.assertEqual(document["components"][0]["purl"], "pkg:maven/g/a@1")


if __name__ == "__main__":
    unittest.main()
