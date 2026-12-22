"""Tests for the dependency audit helpers in tools/security."""
import os
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET
import zipfile

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "security"))

import list_embedded_components  # noqa: E402
import list_pinned_dependencies  # noqa: E402
import resolved_to_sbom  # noqa: E402
import summarize_osv  # noqa: E402

POM = """<project xmlns="http://maven.apache.org/POM/4.0.0">
  <properties><lib.version>2.0</lib.version></properties>
  <dependencyManagement><dependencies>
    <dependency><groupId>g</groupId><artifactId>managed</artifactId><version>1.5</version></dependency>
  </dependencies></dependencyManagement>
  <dependencies>
    <dependency><groupId>org.almostrealism</groupId><artifactId>ar-io</artifactId></dependency>
    <dependency><groupId>g</groupId><artifactId>managed</artifactId></dependency>
    <dependency><groupId>g</groupId><artifactId>lit</artifactId><version>${lib.version}</version>
      <scope>test</scope><optional>true</optional>
      <exclusions><exclusion><groupId>x</groupId><artifactId>y</artifactId></exclusion></exclusions>
    </dependency>
    <dependency><groupId>g</groupId><artifactId>missing</artifactId></dependency>
  </dependencies>
</project>"""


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

    def test_in_line_fix_clears_every_in_line_advisory(self):
        def advisory(ident, fixed):
            return {"id": ident, "affected": [{"package": {"name": "g:a"}, "ranges": [
                {"events": [{"introduced": "0"}, {"fixed": fixed}]}]}]}
        vulns = {"A": advisory("A", "9.0.10"), "B": advisory("B", "9.0.121"),
                 "C": advisory("C", "10.1.5")}
        record = {"modules": {"m2", "m1"}, "groups": {"CVE-B": 9.1, "CVE-A": 4.0},
                  "vulns": vulns}
        columns = summarize_osv.row("g:a", "9.0.4", record)
        self.assertEqual(columns[2], "m1,m2")
        self.assertEqual(columns[4], "9.1")
        self.assertEqual(columns[5], "9.0.121")
        self.assertEqual(columns[6], "10.1.5")
        self.assertEqual(columns[7], "CVE-A,CVE-B")

    def test_no_in_line_fix_is_dash(self):
        vuln = {"id": "A", "affected": [{"package": {"name": "g:a"}, "ranges": [
            {"events": [{"introduced": "0"}, {"fixed": "2.0"}]}]}]}
        record = {"modules": {"m"}, "groups": {"CVE-A": 5.0}, "vulns": {"A": vuln}}
        columns = summarize_osv.row("g:a", "1.4", record)
        self.assertEqual(columns[5], "-")
        self.assertEqual(columns[6], "2.0")

    def test_uncovered_version_is_question_mark(self):
        vuln = {"id": "A", "affected": [{"package": {"name": "other"}, "ranges": [
            {"events": [{"introduced": "0"}, {"fixed": "2.0"}]}]}]}
        record = {"modules": {"m"}, "groups": {"CVE-A": 5.0}, "vulns": {"A": vuln}}
        columns = summarize_osv.row("g:a", "1.4", record)
        self.assertEqual(columns[5], "-")
        self.assertEqual(columns[6], "?")


class RangeCoversTest(unittest.TestCase):
    """Every interval of a multi-interval OSV range is tested, not just the last."""

    TWO_LINES = {"events": [{"introduced": "0"}, {"fixed": "1.0"},
                            {"introduced": "2.0"}, {"fixed": "2.5"}]}

    def covered(self, rng, version):
        return summarize_osv.range_covers(rng, summarize_osv.version_key(version))

    def test_earlier_interval(self):
        self.assertTrue(self.covered(self.TWO_LINES, "0.5"))

    def test_later_interval(self):
        self.assertTrue(self.covered(self.TWO_LINES, "2.4.9"))

    def test_fixed_bounds_are_exclusive(self):
        self.assertFalse(self.covered(self.TWO_LINES, "1.0"))
        self.assertFalse(self.covered(self.TWO_LINES, "2.5"))
        self.assertTrue(self.covered(self.TWO_LINES, "2.0"))

    def test_gap_between_intervals(self):
        self.assertFalse(self.covered(self.TWO_LINES, "1.5"))

    def test_open_ended_interval(self):
        rng = {"events": [{"introduced": "0"}, {"fixed": "1.0"}, {"introduced": "3.0"}]}
        self.assertTrue(self.covered(rng, "7.1"))
        self.assertFalse(self.covered(rng, "2.0"))

    def test_last_affected_is_inclusive(self):
        rng = {"events": [{"introduced": "1.0"}, {"last_affected": "1.4"}]}
        self.assertTrue(self.covered(rng, "1.4"))
        self.assertFalse(self.covered(rng, "1.4.1"))
        self.assertFalse(self.covered(rng, "0.9"))

    def test_empty_range(self):
        self.assertFalse(self.covered({"events": []}, "1.0"))
        self.assertFalse(self.covered({}, "1.0"))

    def test_row_counts_advisory_in_earlier_interval(self):
        vuln = {"id": "GHSA-z", "affected": [{"package": {"name": "g:a"},
                                               "ranges": [self.TWO_LINES]}]}
        record = {"modules": {"m"}, "groups": {"CVE-3": 9.8}, "vulns": {"GHSA-z": vuln}}
        columns = summarize_osv.row("g:a", "0.5", record)
        self.assertEqual(columns[6], "1.0")


class SbomTest(unittest.TestCase):
    """The SBOM carries a purl per component."""

    def test_purl(self):
        document = resolved_to_sbom.sbom("m", [("g", "a", "1")])
        self.assertEqual(document["components"][0]["purl"], "pkg:maven/g/a@1")

    def test_components_parse_dependency_list(self):
        listing = (
            "The following files have been resolved:\n"
            "   g:a:jar:1.0:compile -- module a\n"
            "   g:c:jar:linux:2.0:runtime\n"
            "   g:a:jar:1.0:compile\n"
            "   org.almostrealism:ar-io:jar:0.1:compile\n"
            "   g:opt:jar:3.0:compile (optional)\n")
        with tempfile.NamedTemporaryFile("w", suffix=".txt", delete=False) as handle:
            handle.write(listing)
        try:
            self.assertEqual(resolved_to_sbom.components(handle.name),
                             [("g", "a", "1.0"), ("g", "c", "2.0"), ("g", "opt", "3.0")])
        finally:
            os.unlink(handle.name)


class EmbeddedComponentsTest(unittest.TestCase):
    """Natives and shaded poms are reported; the jar's own pom is not."""

    def test_is_own(self):
        self.assertTrue(list_embedded_components.is_own("lib-1.0", "lib", "1.0"))
        self.assertTrue(list_embedded_components.is_own("lib-1.0-linux", "lib", "1.0"))
        self.assertFalse(list_embedded_components.is_own("tomcat-util-scan-9.0", "util", "9.0"))
        self.assertFalse(list_embedded_components.is_own("lib-1.0", "lib", "2.0"))

    def test_rows(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, "tool-util-1.0.jar")
            with zipfile.ZipFile(path, "w") as jar:
                jar.writestr("META-INF/maven/g/tool-util/pom.properties", "version=1.0\n")
                jar.writestr("META-INF/maven/h/util/pom.properties", "#c\nversion=2.5\n")
                jar.writestr("META-INF/maven/pom.properties", "version=9\n")
                jar.writestr("lib/linux/libx.so", b"")
                jar.writestr("lib/libz.so.1", b"")
                jar.writestr("A.class", b"")
            found = list(list_embedded_components.rows(path))
        self.assertEqual(sorted(found), [
            ("native", "lib/libz.so.1"), ("native", "lib/linux/libx.so"),
            ("shaded", "h:util:2.5")])


class PinnedDependenciesTest(unittest.TestCase):
    """Pins are classified as managed, literal or inherited."""

    def test_expand(self):
        self.assertEqual(list_pinned_dependencies.expand("${a}-${b}", {"a": "1"}), "1-${b}")
        self.assertIsNone(list_pinned_dependencies.expand(None, {}))

    def test_rows(self):
        root = ET.fromstring(POM)
        props = list_pinned_dependencies.properties(root)
        ns = list_pinned_dependencies.NS
        managed = {}
        for row in list_pinned_dependencies.rows(
                root.find("m:dependencyManagement/m:dependencies", ns),
                "(root)", "managed", props, managed):
            managed[row[2]] = row[3]
        self.assertEqual(managed, {"g:managed": "1.5"})
        rows = list(list_pinned_dependencies.rows(
            root.find("m:dependencies", ns), "mod", "module", props, managed))
        self.assertEqual(rows, [
            ("inherited", "mod", "g:managed", "1.5", "compile", ""),
            ("literal", "mod", "g:lit", "2.0", "test", "optional,excludes"),
            ("inherited", "mod", "g:missing", "?", "compile", "")])


if __name__ == "__main__":
    unittest.main()
