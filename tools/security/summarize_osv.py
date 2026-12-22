#!/usr/bin/env python3
"""Summarize an OSV-Scanner JSON result over the per-module SBOMs.

Usage::

    python3 tools/security/summarize_osv.py RESULT.json

Prints one tab-separated row per vulnerable component version::

    package  version  modules  advisories  max_cvss  fixed_in_line  newest_fixed  ids

``modules`` lists the SBOMs (modules) that ship the component, ``advisories`` is
the number of distinct advisory groups, ``fixed_in_line`` is the lowest version
on the current major.minor line that clears every advisory whose fix is on that
line (or ``-`` when none is), ``newest_fixed`` is the lowest version that fixes
every advisory (``none`` when some advisory has no fixed release, ``?`` when no
advisory's range covers the version), and ``ids`` are CVE ids where known,
otherwise the advisory id. Files only; no network access.
"""
import json
import re
import sys


def version_key(version):
    """Return a sortable key for ``version``, ignoring Final/GA/jre/v-date markers."""
    # TODO(review): pre-release qualifiers sort above the release ("2.0.0-rc1" > "2.0.0"); order them below it.
    cleaned = re.sub(r"(?i)[.\-](final|ga|jre|android)$", "", version)
    cleaned = re.sub(r"\.v\d{8}$", "", cleaned)
    return tuple(int(part) for part in re.findall(r"\d+", cleaned))


def fixed_versions(package, vulnerability):
    """Return the fixed versions the advisory lists for the package's name."""
    fixed = []
    for affected in vulnerability.get("affected", []):
        if affected.get("package", {}).get("name") != package:
            continue
        for rng in affected.get("ranges", []):
            for event in rng.get("events", []):
                if "fixed" in event:
                    fixed.append(event["fixed"])
    return fixed


def covers(vulnerability, package, version):
    """True when an affected range of ``package`` includes ``version``."""
    key = version_key(version)
    for affected in vulnerability.get("affected", []):
        if affected.get("package", {}).get("name") != package:
            continue
        if version in affected.get("versions", []):
            return True
        if any(range_covers(rng, key) for rng in affected.get("ranges", [])):
            return True
    return False


def range_covers(rng, key):
    """True when any interval of one OSV range includes the version ``key``.

    An OSV range is an ordered event list that may hold several intervals, one
    per maintained line: each ``introduced`` opens an interval, closed by the
    next ``fixed`` (exclusive) or ``last_affected`` (inclusive); an interval
    left open at the end covers every later version.
    """
    start = None
    for event in rng.get("events", []):
        if "introduced" in event:
            start = version_key(event["introduced"])
        elif start is not None and "fixed" in event:
            if start <= key < version_key(event["fixed"]):
                return True
            start = None
        elif start is not None and "last_affected" in event:
            if start <= key <= version_key(event["last_affected"]):
                return True
            start = None
    return start is not None and key >= start


def summarize(results):
    """Return {(package, version): record} aggregated over every SBOM."""
    table = {}
    for result in results:
        module = result["source"]["path"].split("/")[-1].replace(".cdx.json", "")
        for entry in result["packages"]:
            if not entry.get("vulnerabilities"):
                continue
            package = entry["package"]["name"]
            version = entry["package"]["version"]
            record = table.setdefault((package, version), {
                "modules": set(), "groups": {}, "vulns": {}})
            record["modules"].add(module)
            for group in entry["groups"]:
                ident = next((a for a in group["aliases"] if a.startswith("CVE-")),
                             group["ids"][0])
                try:
                    score = float(group.get("max_severity") or 0)
                except ValueError:
                    score = 0.0
                record["groups"][ident] = score
            for vuln in entry["vulnerabilities"]:
                record["vulns"][vuln["id"]] = vuln
    return table


def row(package, version, record):
    """Return the output columns for one component version."""
    current = version_key(version)
    fixes = []
    unfixed = False
    for vuln in record["vulns"].values():
        if not covers(vuln, package, version):
            continue
        above = sorted((f for f in fixed_versions(package, vuln)
                        if version_key(f) > current), key=version_key)
        if above:
            fixes.append(above[0])
        else:
            unfixed = True
    in_line = [f for f in fixes if version_key(f)[:2] == current[:2]]
    newest = "none" if unfixed else (max(fixes, key=version_key) if fixes else "?")
    return [package, version, ",".join(sorted(record["modules"])),
            str(len(record["groups"])), "%.1f" % max(record["groups"].values()),
            max(in_line, key=version_key) if in_line else "-", newest,
            ",".join(sorted(record["groups"]))]


def main(argv):
    """Print the summary, most severe first."""
    with open(argv[1]) as handle:
        results = json.load(handle)["results"]
    rows = [row(p, v, r) for (p, v), r in summarize(results).items()]
    for columns in sorted(rows, key=lambda c: -float(c[4])):
        print("\t".join(columns))


if __name__ == "__main__":
    main(sys.argv)
