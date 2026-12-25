#!/usr/bin/env python3
"""Require that named test classes, where they exist, really ran and passed.

A barrier test is one whose whole purpose is to fail a pull request: the
FlowTree platform-independence check, for one, fails when a runtime class
reaches for the controller. A green Maven run does not show that such a test
ran. Surefire skips a class that a ``@TestProperties`` flag excludes under the
``pipeline`` profile, ignores a class whose every method is skipped by an
assumption, and is silent about a class that was renamed or moved out of the
reactor's test path. Any of those turns the barrier off while the job stays
green.

For each ``--test`` class name this script therefore

- finds the class's source under ``<module>/src/test/java``. A class with no
  source is not in the tree yet: an ``::notice::`` says so and nothing else
  happens, so the check can be wired before the test is written;
- requires, in the same module, a surefire report for that class that
  recorded at least one test case and no skipped, failed or erroneous one.
  Anything else is an ``::error::`` and a non-zero exit.

Usage::

    require-tests-ran.py [--root DIR] --test ClassName [--test ClassName ...]
"""

import argparse
import glob
import os
import sys
import xml.etree.ElementTree as ET

_TEST_ROOT = os.path.join("src", "test", "java")
_SKIPPED_DIRS = {".git", "target", "node_modules"}


def find_test_sources(root_dir, class_name):
    """Returns (module, path) for every ``<class_name>.java`` under a module's src/test/java."""
    found = []
    marker = os.sep + _TEST_ROOT + os.sep
    for dirpath, dirnames, filenames in os.walk(root_dir):
        dirnames[:] = sorted(d for d in dirnames if d not in _SKIPPED_DIRS)
        if class_name + ".java" not in filenames:
            continue
        path = os.path.join(dirpath, class_name + ".java")
        rel = os.path.relpath(path, root_dir)
        index = (os.sep + rel).find(marker)
        if index < 0:
            continue
        module = rel[:index - 1] if index > 0 else "."
        found.append((module, rel))
    return found


def report_counts(report_path):
    """Returns (tests, skipped, failures, errors) read from a surefire report."""
    suite = ET.parse(report_path).getroot()
    counts = []
    for attribute in ("tests", "skipped", "failures", "errors"):
        try:
            counts.append(int(suite.get(attribute, "0")))
        except ValueError:
            counts.append(0)
    return tuple(counts)


def check_class(root_dir, class_name):
    """Returns (errors, notices) for one class name."""
    errors, notices = [], []
    sources = find_test_sources(root_dir, class_name)
    if not sources:
        notices.append("%s is not in the tree yet; nothing to require" % class_name)
        return errors, notices

    for module, source in sources:
        reports_dir = os.path.join(root_dir, module, "target", "surefire-reports")
        reports = sorted(glob.glob(os.path.join(reports_dir, "TEST-*.%s.xml" % class_name))
                         + glob.glob(os.path.join(reports_dir, "TEST-%s.xml" % class_name)))
        if not reports:
            errors.append(
                "%s exists (%s) but %s has no surefire report for it: the test did not run. "
                "A barrier test that does not run is no barrier" % (class_name, source, module))
            continue
        for report in reports:
            try:
                tests, skipped, failures, errors_count = report_counts(report)
            except (OSError, ET.ParseError) as e:
                errors.append("cannot read %s: %s" % (report, e))
                continue
            rel = os.path.relpath(report, root_dir)
            if tests == 0:
                errors.append("%s recorded no test cases for %s" % (rel, class_name))
            elif skipped or failures or errors_count:
                errors.append(
                    "%s: %s ran %d test(s) with %d skipped, %d failed and %d in error; "
                    "every case of a barrier test must run and pass"
                    % (rel, class_name, tests, skipped, failures, errors_count))
            else:
                notices.append("%s ran %d test(s) in %s, all passing" % (class_name, tests, module))
    return errors, notices


def main(argv=None):
    """Checks every named class and reports the outcome in workflow-command form."""
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--root", default=".", help="repository root")
    parser.add_argument("--test", action="append", default=[], help="test class simple name")
    args = parser.parse_args(argv)
    if not args.test:
        print("::error::no --test class named; nothing would be required", file=sys.stderr)
        return 1

    failed = False
    for class_name in args.test:
        errors, notices = check_class(args.root, class_name)
        for notice in notices:
            print("::notice::%s" % notice, file=sys.stderr)
        for error in errors:
            print("::error::%s" % error, file=sys.stderr)
        failed = failed or bool(errors)
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
