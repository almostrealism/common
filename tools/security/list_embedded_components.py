#!/usr/bin/env python3
"""List native libraries and shaded Maven components inside jar files.

Usage::

    python3 tools/security/list_embedded_components.py JAR...

For each jar prints ``jar  kind  detail`` rows, where ``kind`` is ``native``
for a shared library (``.so``, ``.dll``, ``.dylib``, ``.jnilib``) and ``shaded``
for a ``META-INF/maven/<group>/<artifact>/pom.properties`` of another project
with its version. Scanners that work from Maven coordinates cannot see either
kind, so each result is checked by hand against the advisories filed for the
upstream project. Reads the jars only; no network access.
"""
import os
import sys
import zipfile

NATIVE = (".so", ".dll", ".dylib", ".jnilib")


def own_coordinates(name):
    """Return a jar file name without directory and ``.jar`` suffix."""
    return os.path.basename(name).rsplit(".jar", 1)[0]


def is_own(own, artifact, version):
    """True when ``artifact``/``version`` is the jar's own pom.

    A Maven jar is named ``<artifact>-<version>[-<classifier>].jar``, so the
    jar's own pom is the one whose name and version form that prefix; another
    artifact whose name is merely a substring of the jar name is shaded.
    """
    prefix = artifact + "-" + version
    return own == prefix or own.startswith(prefix + "-")


def rows(path):
    """Yield (kind, detail) for the natives and shaded poms of one jar."""
    own = own_coordinates(path)
    with zipfile.ZipFile(path) as jar:
        for entry in jar.namelist():
            if entry.endswith(NATIVE) or ".so." in entry:
                yield "native", entry
            elif entry.startswith("META-INF/maven/") and entry.endswith("pom.properties"):
                parts = entry.split("/")
                if len(parts) != 5:
                    continue
                coordinate = parts[2] + ":" + parts[3]
                values = dict(
                    line.split("=", 1) for line in
                    jar.read(entry).decode("utf-8", "replace").splitlines()
                    if "=" in line)
                version = values.get("version", "?").strip()
                if not is_own(own, parts[3], version):
                    yield "shaded", coordinate + ":" + version


def main(argv):
    """Print the embedded components of every jar named on the command line."""
    for path in argv[1:]:
        try:
            for kind, detail in rows(path):
                print("\t".join((os.path.basename(path), kind, detail)))
        except zipfile.BadZipFile:
            print("\t".join((os.path.basename(path), "skipped", "not a jar")))


if __name__ == "__main__":
    main(sys.argv)
