"""Parity: the host-math edit hook against the table the CI detector is tested on.

``.claude/hooks/lib/host_math_check.py`` refuses host-side Java math as an edit
adds it, and ``HostMathDetector`` fails the build for what reaches the tree by
any route. They are separate programs because the hook runs before every edit,
without a compiled classpath, so only a test can keep them together. Both are
run on one table, ``host-math-cases.tsv``: ``HostMathDetectorTest`` checks the
detector and this module the hook.

A case marked ``no`` is host math the hook does not refuse. It is asserted in
that direction too, so the table stays a true account of the hook's gaps, and
a change that closes one has to say so there.
"""

import os
import sys
import unittest

_REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
_CASES = os.path.join(_REPO_ROOT, "engine", "utils", "src", "test", "resources",
                      "org", "almostrealism", "util", "host-math-cases.tsv")
_MAIN = "domain/space/src/main/java/org/almostrealism/space/Shape.java"

sys.path.insert(0, os.path.join(_REPO_ROOT, ".claude", "hooks", "lib"))

import host_math_check  # noqa: E402


def _cases():
    """The table's ``(rule, hook, source)`` rows."""
    with open(_CASES, encoding="utf-8") as handle:
        return [line.split("\t", 2) for line in handle.read().splitlines()
                if not line.startswith("#")]


def _refuses(source):
    """Whether the hook blocks writing a class whose method body is ``source``."""
    body = "".join("\t\t" + line + "\n" for line in source.split("\\n"))
    content = "class Shape {\n\tObject f(Vector a, Vector b) {\n" + body + "\t}\n}\n"
    return host_math_check.decide({"tool_name": "Write", "tool_input": {
        "file_path": _MAIN, "content": content}})["action"] == "block"


class HostMathParityTests(unittest.TestCase):
    """The hook's decision on every case of the shared table."""

    def test_the_hook_decides_each_case_as_recorded(self):
        for rule, hook, source in _cases():
            with self.subTest(source=source):
                self.assertEqual(rule != "NONE" and hook == "yes", _refuses(source))

    def test_the_hook_never_refuses_what_the_detector_allows(self):
        allowed = [(hook, source) for rule, hook, source in _cases() if rule == "NONE"]
        self.assertTrue(allowed)
        for hook, source in allowed:
            with self.subTest(source=source):
                self.assertEqual("yes", hook)
                self.assertFalse(_refuses(source))


if __name__ == "__main__":
    unittest.main()
