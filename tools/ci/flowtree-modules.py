#!/usr/bin/env python3
"""Print the Maven modules of a module family, read from the reactor itself.

``test-flowtree`` runs one ``mvn test -pl <list>`` over every module of the
flowtree family. The list used to be written out in the workflow, so a module
added to the family (a controller module split out of the runtime, a module
for the coding-agent jobs) would have been built by ``build`` and then never
tested, with nothing in the run to say so. This script derives the list from
the root ``pom.xml``'s ``<modules>`` instead: whatever the reactor builds under
``<family>/`` is tested, with no CI edit.

Deriving the list must not make CI any weaker than the explicit list was, so
the script refuses, with an ``::error::`` and a non-zero exit, when

- a module named by ``--require`` is not in the reactor. The explicit list
  failed Maven outright when one of its modules disappeared; the floor keeps
  that, so a module cannot drop out of the tests by leaving the reactor;
- a directory ``<family>/<name>/`` holds a ``pom.xml`` that the reactor does
  not list: a module nobody builds or tests is a defect to report, not a
  module to skip;
- a reactor module of the family has no ``pom.xml`` (Maven fails on it too,
  later and less clearly);
- the family has no modules at all.

A module named by ``--planned`` is one a pending change is expected to add.
Absent, it is reported with an ``::notice::`` and nothing else happens; once
present it is tested like every other module, because it is in the reactor.

Usage::

    flowtree-modules.py [--root DIR] [--family flowtree]
                        [--require a,b,...] [--planned c,d,...]

Prints the comma-separated module paths, in reactor order, on stdout.
Notices and errors go to stderr, where GitHub Actions reads them too.
"""

import argparse
import os
import sys
import xml.etree.ElementTree as ET


class ModuleSetError(Exception):
    """The reactor and the directory layout disagree, or a required module is missing."""


def _local(tag):
    """Returns an element tag without its XML namespace."""
    return tag.rsplit("}", 1)[-1]


def reactor_modules(root_dir):
    """Returns the ``<module>`` entries of the root pom's top-level ``<modules>``, in order."""
    tree = ET.parse(os.path.join(root_dir, "pom.xml"))
    modules = []
    for child in tree.getroot():
        if _local(child.tag) != "modules":
            continue
        for module in child:
            if _local(module.tag) == "module" and module.text:
                modules.append(module.text.strip().rstrip("/"))
    return modules


def family_directories(root_dir, family):
    """Returns ``<family>/<name>`` for every immediate subdirectory holding a pom.xml."""
    base = os.path.join(root_dir, family)
    if not os.path.isdir(base):
        return []
    found = []
    for name in sorted(os.listdir(base)):
        if os.path.isfile(os.path.join(base, name, "pom.xml")):
            found.append("%s/%s" % (family, name))
    return found


def family_modules(root_dir, family, required=(), planned=()):
    """Returns the family's reactor modules and the notices to print.

    Raises ModuleSetError listing every problem found, not only the first.
    """
    prefix = family.rstrip("/") + "/"
    in_reactor = [m for m in reactor_modules(root_dir) if m.startswith(prefix)]
    problems = []
    notices = []

    for module in in_reactor:
        if not os.path.isfile(os.path.join(root_dir, module, "pom.xml")):
            problems.append("%s is a reactor module but %s/pom.xml does not exist" % (module, module))

    for directory in family_directories(root_dir, prefix.rstrip("/")):
        if directory not in in_reactor:
            problems.append(
                "%s/pom.xml exists but the root pom.xml does not list %s as a module, "
                "so it would be neither built nor tested" % (directory, directory))

    for module in required:
        if module not in in_reactor:
            problems.append(
                "%s is required but is not a reactor module; a module that leaves the "
                "reactor must also leave this list, in a ci/ change" % module)

    for module in planned:
        if module in in_reactor:
            notices.append("%s (planned) is in the reactor and is tested" % module)
        else:
            notices.append("%s (planned) is not in the reactor yet; nothing to test there" % module)

    if not in_reactor:
        problems.append("the root pom.xml lists no module under %s" % prefix)

    if problems:
        raise ModuleSetError(problems)
    return in_reactor, notices


def _split(value):
    """Splits a comma-separated argument into its non-empty, slash-trimmed entries."""
    return [v.strip().rstrip("/") for v in (value or "").split(",") if v.strip()]


def main(argv=None):
    """Prints the family's modules, or reports why they cannot be trusted."""
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--root", default=".", help="repository root holding the reactor pom.xml")
    parser.add_argument("--family", default="flowtree", help="top-level directory of the family")
    parser.add_argument("--require", default="", help="modules that must be in the reactor")
    parser.add_argument("--planned", default="", help="modules a pending change will add")
    args = parser.parse_args(argv)

    try:
        modules, notices = family_modules(
            args.root, args.family, _split(args.require), _split(args.planned))
    except ModuleSetError as e:
        for problem in e.args[0]:
            print("::error::%s" % problem, file=sys.stderr)
        return 1
    except (OSError, ET.ParseError) as e:
        print("::error::cannot read the reactor pom.xml: %s" % e, file=sys.stderr)
        return 1

    for notice in notices:
        print("::notice::%s" % notice, file=sys.stderr)
    print("::notice::%s modules under test: %s" % (args.family, ", ".join(modules)), file=sys.stderr)
    print(",".join(modules))
    return 0


if __name__ == "__main__":
    sys.exit(main())
