#!/usr/bin/env python3
"""Summarize an OSV-Scanner JSON result over the per-module SBOMs.

Usage::

    python3 tools/security/summarize_osv.py RESULT.json

Prints one tab-separated row per vulnerable component version::

    package  version  modules  advisories  max_cvss  fixed_in_line  newest_fixed  ids

``modules`` lists the SBOMs (modules) that ship the component, ``advisories`` is
the number of distinct advisory groups, ``fixed_in_line`` is the lowest version
on the current major.minor line that clears every advisory whose fix is on that
line (or ``-`` when none is), ``newest_fixed`` is the lowest listed fixed
version that no advisory's range covers (``none`` when some advisory has no
fixed release or no listed fix clears them all, ``?`` when no advisory's range
covers the version), and ``ids`` are CVE ids where known,
otherwise the advisory id. Files only; no network access.
"""
import json
import re
import sys


PRE_RELEASE_RANKS = {"dev": 0, "alpha": 1, "a": 1, "beta": 2, "b": 2,
                     "milestone": 3, "m": 3, "rc": 4, "cr": 4, "pre": 4,
                     "preview": 4, "snapshot": 5}

RELEASE_WIDTH = 3

PRE_RELEASE = re.compile(
    r"(?i)(?:(?<=[.\-_])|(?<=\d))"
    r"(dev|alpha|beta|milestone|rc|cr|preview|pre|snapshot|[abm](?=\d))(?![a-z])"
    r"[.\-_]?(\d*)")


def version_key(version):
    """Return a sortable key for ``version``, ignoring Final/GA/jre/v-date markers.

    The key is the release's numeric parts followed by a marker: ``0`` for a
    release, or ``-1``, the qualifier's rank and its number for a pre-release
    (dev < alpha < beta < milestone < rc/cr < snapshot), so that every
    pre-release of a version sorts below the version itself:
    ``"2.0.0-rc1" < "2.0.0" < "2.0.0.1"``. Digits after the qualifier's own
    number, and unrecognised qualifiers, are ignored.

    The numeric parts are normalised to major.minor.patch: missing parts are
    padded with zeros and zeros after the patch are dropped, so ``"2.0"``,
    ``"2.0.0"`` and ``"2.0.0.0"`` share one key, every pre-release of any of
    them sorts below it, and ``key[:2]`` is always the major.minor line.
    """
    cleaned = re.sub(r"(?i)[.\-](final|ga|jre|android)$", "", version)
    cleaned = re.sub(r"\.v\d{8}$", "", cleaned)
    qualifier = PRE_RELEASE.search(cleaned)
    release = cleaned[:qualifier.start()] if qualifier else cleaned
    parts = [int(part) for part in re.findall(r"\d+", release)]
    while len(parts) > RELEASE_WIDTH and parts[-1] == 0:
        parts.pop()
    parts = tuple(parts + [0] * (RELEASE_WIDTH - len(parts)))
    if qualifier is None:
        return parts + (0,)
    rank = PRE_RELEASE_RANKS[qualifier.group(1).lower()]
    return parts + (-1, rank, int(qualifier.group(2) or 0))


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


def lowest_clearing(package, candidates, vulnerabilities):
    """Return the lowest of ``candidates`` that no advisory covers, or None.

    A fixed version listed by one advisory can still be affected by another,
    for example when the other advisory is fixed on a different maintained
    line, so each candidate is checked against every advisory's ranges.
    """
    for candidate in sorted(candidates, key=version_key):
        if not any(covers(vuln, package, candidate) for vuln in vulnerabilities):
            return candidate
    return None


def row(package, version, record):
    """Return the output columns for one component version."""
    current = version_key(version)
    covering = [v for v in record["vulns"].values() if covers(v, package, version)]
    fixes = {}
    for vuln in covering:
        fixes[vuln["id"]] = {f for f in fixed_versions(package, vuln)
                             if version_key(f) > current}
    in_line = {ident: {f for f in found if version_key(f)[:2] == current[:2]}
               for ident, found in fixes.items()}
    in_line_vulns = [v for v in covering if in_line[v["id"]]]
    fixed_in_line = lowest_clearing(
        package, set().union(*in_line.values()), in_line_vulns) if in_line_vulns else None
    if not covering:
        newest = "?"
    elif not all(fixes.values()):
        newest = "none"
    else:
        newest = lowest_clearing(package, set().union(*fixes.values()), covering) or "none"
    return [package, version, ",".join(sorted(record["modules"])),
            str(len(record["groups"])), "%.1f" % max(record["groups"].values()),
            fixed_in_line or "-", newest, ",".join(sorted(record["groups"]))]


def main(argv):
    """Print the summary, most severe first."""
    with open(argv[1]) as handle:
        results = json.load(handle)["results"]
    rows = [row(p, v, r) for (p, v), r in summarize(results).items()]
    for columns in sorted(rows, key=lambda c: -float(c[4])):
        print("\t".join(columns))


if __name__ == "__main__":
    main(sys.argv)
