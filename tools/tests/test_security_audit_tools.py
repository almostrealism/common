"""Tests for the dependency audit helpers in tools/security."""
import contextlib
import io
import json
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
        self.assertEqual(summarize_osv.version_key("4.1.19.Final"), (4, 1, 19, 0))
        self.assertEqual(summarize_osv.version_key("31.1-jre"), (31, 1, 0, 0))
        self.assertEqual(summarize_osv.version_key("9.4.6.v20170531"), (9, 4, 6, 0))

    def test_ordering(self):
        self.assertLess(summarize_osv.version_key("9.0.4"), summarize_osv.version_key("9.0.121"))

    def assertAscending(self, *versions):
        keys = [summarize_osv.version_key(v) for v in versions]
        for lower, higher, a, b in zip(keys, keys[1:], versions, versions[1:]):
            self.assertLess(lower, higher, "%s should sort below %s" % (a, b))

    def test_pre_release_sorts_below_release(self):
        self.assertAscending("1.9.9", "2.0.0-rc1", "2.0.0", "2.0.0.1", "2.0.1")
        self.assertAscending("12.0.0.beta0", "12.0.0")
        self.assertAscending("5.4.0.CR1", "5.4.0.Final")
        self.assertAscending("2.0-M1", "2.0")
        self.assertAscending("1.0a1", "1.0")
        self.assertAscending("1.0-SNAPSHOT", "1.0")

    def test_pre_release_qualifier_order(self):
        self.assertAscending("2.0.0.dev1", "2.0.0-alpha", "2.0.0-alpha.2", "2.0.0-beta1",
                             "2.0.0-M3", "2.0.0-RC1", "2.0.0-rc.2", "2.0.0-SNAPSHOT",
                             "2.0.0")

    def test_pre_release_key(self):
        self.assertEqual(summarize_osv.version_key("2.0.0-rc1"), (2, 0, 0, -1, 4, 1))
        self.assertEqual(summarize_osv.version_key("2.0.0-beta"), (2, 0, 0, -1, 2, 0))
        self.assertEqual(summarize_osv.version_key("1.0.0-alpha-3.7"), (1, 0, 0, -1, 1, 3))

    def test_words_containing_qualifiers_are_not_qualifiers(self):
        self.assertEqual(summarize_osv.version_key("2.0.0-incubating"), (2, 0, 0, 0))
        self.assertEqual(summarize_osv.version_key("1.2.3-source"), (1, 2, 3, 0))
        self.assertEqual(summarize_osv.version_key("1.0-beta"), (1, 0, 0, -1, 2, 0))
        self.assertEqual(summarize_osv.version_key("1.0-betamax"), (1, 0, 0, 0))

    def test_trailing_zeros_are_normalised(self):
        key = summarize_osv.version_key
        self.assertEqual(key("2"), (2, 0, 0, 0))
        self.assertEqual(key("2.0"), key("2.0.0"))
        self.assertEqual(key("2.0.0.0"), key("2.0.0"))
        self.assertEqual(key("2.0-rc1"), key("2.0.0-rc1"))
        self.assertEqual(key("1.2.3.0.0"), (1, 2, 3, 0))
        self.assertEqual(key("1.0.0.1"), (1, 0, 0, 1, 0))
        self.assertAscending("2.0.0-rc1", "2.0")
        self.assertAscending("2.0-rc1", "2.0.0")
        self.assertAscending("2.0", "2.0.0.1", "2.0.1", "2.1")
        self.assertAscending("1.9.9.9", "2")

    def test_no_digits(self):
        self.assertEqual(summarize_osv.version_key(""), (0, 0, 0, 0))
        self.assertEqual(summarize_osv.version_key("latest"), (0, 0, 0, 0))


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

    def test_in_line_fix_with_shorter_version(self):
        vuln = {"id": "A", "affected": [{"package": {"name": "g:a"}, "ranges": [
            {"events": [{"introduced": "0"}, {"fixed": "2.0.1"}]}]}]}
        record = {"modules": {"m"}, "groups": {"CVE-A": 5.0}, "vulns": {"A": vuln}}
        columns = summarize_osv.row("g:a", "2", record)
        self.assertEqual(columns[5], "2.0.1")
        self.assertEqual(columns[6], "2.0.1")

    def test_pre_release_fix_at_lower_precision_clears_release(self):
        vuln = {"id": "A", "affected": [{"package": {"name": "g:a"}, "ranges": [
            {"events": [{"introduced": "0"}, {"fixed": "2.0.0-rc1"}]}]}]}
        record = {"modules": {"m"}, "groups": {"CVE-A": 5.0}, "vulns": {"A": vuln}}
        self.assertFalse(summarize_osv.covers(vuln, "g:a", "2.0"))
        self.assertTrue(summarize_osv.covers(vuln, "g:a", "2.0-beta"))
        self.assertEqual(summarize_osv.row("g:a", "1.9", record)[6], "2.0.0-rc1")

    def test_newest_fixed_is_not_affected_by_another_line(self):
        a = {"id": "A", "affected": [{"package": {"name": "g:a"}, "ranges": [
            {"events": [{"introduced": "0"}, {"fixed": "9.0.50"},
                        {"introduced": "10.0.0"}, {"fixed": "10.0.5"}]}]}]}
        b = {"id": "B", "affected": [{"package": {"name": "g:a"}, "ranges": [
            {"events": [{"introduced": "0"}, {"fixed": "10.0.2"}]}]}]}
        record = {"modules": {"m"}, "groups": {"CVE-A": 5.0, "CVE-B": 7.0},
                  "vulns": {"A": a, "B": b}}
        columns = summarize_osv.row("g:a", "9.0.4", record)
        self.assertEqual(columns[5], "9.0.50")
        self.assertEqual(columns[6], "10.0.5")
        self.assertFalse(summarize_osv.covers(a, "g:a", columns[6]))
        self.assertFalse(summarize_osv.covers(b, "g:a", columns[6]))

    def test_in_line_fix_is_not_reintroduced_on_the_line(self):
        a = {"id": "A", "affected": [{"package": {"name": "g:a"}, "ranges": [
            {"events": [{"introduced": "0"}, {"fixed": "9.0.10"},
                        {"introduced": "9.0.20"}, {"fixed": "9.0.40"}]}]}]}
        b = {"id": "B", "affected": [{"package": {"name": "g:a"}, "ranges": [
            {"events": [{"introduced": "0"}, {"fixed": "9.0.30"}]}]}]}
        record = {"modules": {"m"}, "groups": {"CVE-A": 5.0, "CVE-B": 7.0},
                  "vulns": {"A": a, "B": b}}
        self.assertEqual(summarize_osv.row("g:a", "9.0.4", record)[5:7], ["9.0.40", "9.0.40"])

    def test_no_fix_clears_every_advisory_is_none(self):
        a = {"id": "A", "affected": [{"package": {"name": "g:a"}, "ranges": [
            {"events": [{"introduced": "0"}, {"fixed": "2.0"}]}]}]}
        b = {"id": "B", "affected": [{"package": {"name": "g:a"}, "ranges": [
            {"events": [{"introduced": "0"}, {"fixed": "1.5"}, {"introduced": "2.0"}]}]}]}
        record = {"modules": {"m"}, "groups": {"CVE-A": 5.0, "CVE-B": 7.0},
                  "vulns": {"A": a, "B": b}}
        self.assertEqual(summarize_osv.row("g:a", "1.0", record)[6], "none")

    def test_lowest_clearing(self):
        a = {"id": "A", "affected": [{"package": {"name": "g:a"}, "ranges": [
            {"events": [{"introduced": "0"}, {"fixed": "1.3"}]}]}]}
        self.assertEqual(summarize_osv.lowest_clearing("g:a", {"1.4", "1.2", "1.3"}, [a]), "1.3")
        self.assertEqual(summarize_osv.lowest_clearing("g:a", {"1.1"}, [a]), None)
        self.assertEqual(summarize_osv.lowest_clearing("g:a", set(), [a]), None)
        self.assertEqual(summarize_osv.lowest_clearing("g:a", {"1.1"}, []), "1.1")

    def test_uncovered_version_is_question_mark(self):
        vuln = {"id": "A", "affected": [{"package": {"name": "other"}, "ranges": [
            {"events": [{"introduced": "0"}, {"fixed": "2.0"}]}]}]}
        record = {"modules": {"m"}, "groups": {"CVE-A": 5.0}, "vulns": {"A": vuln}}
        columns = summarize_osv.row("g:a", "1.4", record)
        self.assertEqual(columns[5], "-")
        self.assertEqual(columns[6], "?")


def scan_entry(name, version, groups, vulns):
    """Return one OSV-Scanner package entry."""
    return {"package": {"name": name, "version": version},
            "groups": groups, "vulnerabilities": vulns}


def advisory(ident, fixed, package="g:a"):
    """Return an advisory on ``package`` affecting everything below ``fixed``."""
    return {"id": ident, "affected": [{"package": {"name": package}, "ranges": [
        {"events": [{"introduced": "0"}, {"fixed": fixed}]}]}]}


class AggregationTest(unittest.TestCase):
    """OSV-Scanner results are merged per component version across SBOMs."""

    RESULTS = [
        {"source": {"path": "/s/engine_ml.cdx.json"}, "packages": [
            scan_entry("g:a", "1.0", [
                {"ids": ["GHSA-1"], "aliases": ["GHSA-1", "CVE-2020-1"], "max_severity": "9.8"},
                {"ids": ["GHSA-2"], "aliases": ["GHSA-2"], "max_severity": ""}],
                [advisory("GHSA-1", "1.1"), advisory("GHSA-2", "1.2")]),
            scan_entry("g:clean", "1.0", [], [])]},
        {"source": {"path": "/s/base_io.cdx.json"}, "packages": [
            scan_entry("g:a", "1.0", [
                {"ids": ["GHSA-1"], "aliases": ["CVE-2020-1"], "max_severity": "9.8"},
                {"ids": ["GHSA-3"], "aliases": [], "max_severity": "n/a"}],
                [advisory("GHSA-3", "1.0.5")]),
            scan_entry("g:b", "2.0", [
                {"ids": ["GHSA-4"], "aliases": [], "max_severity": "4.0"}],
                [advisory("GHSA-4", "2.1", "g:b")])]}]

    def test_summarize_merges_modules_and_advisories(self):
        table = summarize_osv.summarize(self.RESULTS)
        self.assertEqual(sorted(table), [("g:a", "1.0"), ("g:b", "2.0")])
        record = table[("g:a", "1.0")]
        self.assertEqual(record["modules"], {"engine_ml", "base_io"})
        self.assertEqual(record["groups"], {"CVE-2020-1": 9.8, "GHSA-2": 0.0, "GHSA-3": 0.0})
        self.assertEqual(sorted(record["vulns"]), ["GHSA-1", "GHSA-2", "GHSA-3"])

    def test_row_over_merged_record(self):
        record = summarize_osv.summarize(self.RESULTS)[("g:a", "1.0")]
        self.assertEqual(summarize_osv.row("g:a", "1.0", record), [
            "g:a", "1.0", "base_io,engine_ml", "3", "9.8", "1.0.5", "1.2",
            "CVE-2020-1,GHSA-2,GHSA-3"])

    def test_main_prints_most_severe_first(self):
        with tempfile.TemporaryDirectory() as work:
            path = os.path.join(work, "all.json")
            with open(path, "w") as handle:
                json.dump({"results": self.RESULTS}, handle)
            output = io.StringIO()
            with contextlib.redirect_stdout(output):
                summarize_osv.main(["summarize_osv.py", path])
        lines = output.getvalue().splitlines()
        self.assertEqual([line.split("\t")[:2] for line in lines],
                         [["g:a", "1.0"], ["g:b", "2.0"]])
        self.assertEqual(lines[1].split("\t")[4:7], ["4.0", "-", "2.1"])

    def test_sbom_file_name_is_the_summary_module(self):
        with tempfile.TemporaryDirectory() as work:
            module = os.path.join(work, "engine", "ml")
            os.makedirs(os.path.join(module, "target"))
            with open(os.path.join(module, "target", "audit-deps.txt"), "w") as handle:
                handle.write("   g:a:jar:1.0:compile\n")
            os.makedirs(os.path.join(work, "empty"))
            out = os.path.join(work, "sbom")
            cwd = os.getcwd()
            os.chdir(work)
            try:
                resolved_to_sbom.main(["resolved_to_sbom.py", out, "engine/ml/", "empty"])
            finally:
                os.chdir(cwd)
            self.assertEqual(os.listdir(out), ["engine_ml.cdx.json"])
            with open(os.path.join(out, "engine_ml.cdx.json")) as handle:
                document = json.load(handle)
        self.assertEqual(document["metadata"]["component"]["name"], "engine/ml/")
        self.assertEqual(document["components"][0]["purl"], "pkg:maven/g/a@1.0")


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

    def test_pre_release_fix_clears_final_release(self):
        rng = {"events": [{"introduced": "0"}, {"fixed": "2.0.0-rc1"}]}
        self.assertFalse(self.covered(rng, "2.0.0"))
        self.assertFalse(self.covered(rng, "2.0.0-rc2"))
        self.assertTrue(self.covered(rng, "2.0.0-beta3"))
        self.assertTrue(self.covered(rng, "1.9.9"))

    def test_pre_release_introduced_covers_final_release(self):
        rng = {"events": [{"introduced": "3.0.0-M1"}, {"fixed": "3.0.2"}]}
        self.assertTrue(self.covered(rng, "3.0.0"))
        self.assertTrue(self.covered(rng, "3.0.0-M1"))
        self.assertFalse(self.covered(rng, "2.9.9"))

    def test_row_does_not_report_final_release_fixed_by_pre_release(self):
        vuln = {"id": "A", "affected": [{"package": {"name": "g:a"}, "ranges": [
            {"events": [{"introduced": "0"}, {"fixed": "2.0.0-rc1"}]}]}]}
        record = {"modules": {"m"}, "groups": {"CVE-A": 5.0}, "vulns": {"A": vuln}}
        self.assertEqual(summarize_osv.row("g:a", "2.0.0", record)[6], "?")
        self.assertEqual(summarize_osv.row("g:a", "2.0.0-beta1", record)[5:7],
                         ["2.0.0-rc1", "2.0.0-rc1"])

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
