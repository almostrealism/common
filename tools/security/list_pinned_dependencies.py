#!/usr/bin/env python3
"""List the third-party dependencies the build pins or declares.

Reads the root ``pom.xml`` of REPO_ROOT and every module ``pom.xml`` named
after it on the command line, and prints one tab-separated row per
third-party dependency::

    source  module  groupId:artifactId  version  scope  flags

``source`` is ``managed`` for an entry of the root ``dependencyManagement``,
``literal`` for a module dependency that carries its own version, and
``inherited`` for a module dependency whose version comes from the root.
Dependencies on the framework's own modules (``org.almostrealism``) are
skipped. ``${property}`` versions are expanded from the pom's properties.

Usage::

    git ls-files '*/pom.xml' | xargs python3 tools/security/list_pinned_dependencies.py .

It reads files only and needs no network access.
"""
import os
import re
import sys
import xml.etree.ElementTree as ET

NS = {"m": "http://maven.apache.org/POM/4.0.0"}
FIRST_PARTY = "org.almostrealism"


def text(element, path):
    """Return the stripped text of the child at ``path``, or None."""
    child = element.find(path, NS)
    return child.text.strip() if child is not None and child.text else None


def properties(root):
    """Return the ``<properties>`` of a pom as a dict."""
    block = root.find("m:properties", NS)
    props = {}
    if block is not None:
        for prop in block:
            props[prop.tag.split("}")[-1]] = (prop.text or "").strip()
    return props


def expand(value, props):
    """Expand ``${name}`` references in ``value`` from ``props``."""
    if value is None:
        return None
    return re.sub(r"\$\{([^}]+)\}", lambda m: props.get(m.group(1), m.group(0)), value)


def rows(block, module, source, props, managed):
    """Yield a row for each third-party ``<dependency>`` in ``block``."""
    for dep in block.findall("m:dependency", NS):
        group = text(dep, "m:groupId")
        artifact = text(dep, "m:artifactId")
        if group is None or group.startswith(FIRST_PARTY):
            continue
        version = expand(text(dep, "m:version"), props)
        kind = source
        if source == "module":
            kind = "literal" if version else "inherited"
            version = version or managed.get(group + ":" + artifact, "?")
        flags = []
        if text(dep, "m:optional") == "true":
            flags.append("optional")
        if text(dep, "m:classifier"):
            flags.append("classifier=" + text(dep, "m:classifier"))
        if dep.find("m:exclusions/m:exclusion", NS) is not None:
            flags.append("excludes")
        yield (kind, module, group + ":" + artifact, version or "?",
               text(dep, "m:scope") or "compile", ",".join(flags))


def main(argv):
    """Print the pinned and declared dependencies."""
    repo = argv[1]
    root = ET.parse(os.path.join(repo, "pom.xml")).getroot()
    props = properties(root)
    managed = {}
    block = root.find("m:dependencyManagement/m:dependencies", NS)
    if block is not None:
        for row in rows(block, "(root)", "managed", props, managed):
            managed[row[2]] = row[3]
            print("\t".join(row))
    for path in argv[2:]:
        if path == "pom.xml":
            continue
        module = os.path.dirname(path)
        tree = ET.parse(os.path.join(repo, path)).getroot()
        mod_props = dict(props)
        mod_props.update(properties(tree))
        deps = tree.find("m:dependencies", NS)
        if deps is not None:
            for row in rows(deps, module, "module", mod_props, managed):
                print("\t".join(row))


if __name__ == "__main__":
    main(sys.argv)
