#!/usr/bin/env python3
"""Turn ``mvn dependency:list`` output into one CycloneDX SBOM per module.

Usage::

    python3 tools/security/resolved_to_sbom.py OUT_DIR MODULE_DIR...

Each ``MODULE_DIR/target/audit-deps.txt`` (written by the ``dependency:list``
step of ``dependency-audit.sh``) becomes ``OUT_DIR/<module with / as _>.cdx.json``.
Framework modules (``org.almostrealism``) are left out, because only third-party
components are audited. Files only; no network access.
"""
import json
import os
import re
import sys

LINE = re.compile(r"^\s+([^:\s]+):([^:\s]+):([^:\s]+)(?::([^:\s]+))?:([^:\s]+):(\S+)")


def components(path):
    """Return the third-party Maven components listed in ``path``."""
    found = {}
    with open(path) as handle:
        for line in handle:
            match = LINE.match(line)
            if match is None:
                continue
            fields = line.split("--")[0].strip().split(":")
            group, artifact = fields[0], fields[1]
            version = fields[-2]
            if group.startswith("org.almostrealism"):
                continue
            found[(group, artifact, version)] = True
    return sorted(found)


def sbom(module, comps):
    """Return the CycloneDX document for ``comps``."""
    return {
        "bomFormat": "CycloneDX",
        "specVersion": "1.5",
        "metadata": {"component": {"type": "application", "name": module}},
        "components": [
            {"type": "library", "group": g, "name": a, "version": v,
             "purl": "pkg:maven/%s/%s@%s" % (g, a, v)}
            for g, a, v in comps],
    }


def main(argv):
    """Write one SBOM per module directory."""
    out = argv[1]
    os.makedirs(out, exist_ok=True)
    for module in argv[2:]:
        path = os.path.join(module, "target", "audit-deps.txt")
        if not os.path.exists(path):
            continue
        name = module.strip("/").replace("/", "_")
        with open(os.path.join(out, name + ".cdx.json"), "w") as handle:
            json.dump(sbom(module, components(path)), handle, indent=1)


if __name__ == "__main__":
    main(sys.argv)
