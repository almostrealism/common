"""Parity: the host-math edit hook against the table the CI detectors are tested on.

``.claude/hooks/lib/host_math_check.py`` refuses host-side Java math as an edit
adds it, and ``HostMathDetector`` fails the build for what reaches the tree by
any route. They are separate programs because the hook runs before every edit,
without a compiled classpath. Both read their expressions from
``host-math-patterns.tsv``, and both are run on one table of cases,
``host-math-cases.tsv``: ``HostMathDetectorTest`` checks the detectors and this
module the hook, which has to decide every case as they do.
"""

import os
import re
import sys
import unittest

_REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
_CASES = os.path.join(_REPO_ROOT, "engine", "utils", "src", "test", "resources",
                      "org", "almostrealism", "util", "host-math-cases.tsv")
_MAIN = "domain/space/src/main/java/org/almostrealism/space/Shape.java"

sys.path.insert(0, os.path.join(_REPO_ROOT, ".claude", "hooks", "lib"))

import host_math_check  # noqa: E402


def _cases():
    """The table's ``(rule, source)`` rows."""
    with open(_CASES, encoding="utf-8") as handle:
        return [line.split("\t", 1) for line in handle.read().splitlines()
                if not line.startswith("#")]


def _refuses(source):
    """Whether the hook blocks writing a class whose method body is ``source``."""
    body = "".join("\t\t" + line + "\n" for line in source.split("\\n"))
    content = "class Shape {\n\tObject f(Vector a, Vector b) {\n" + body + "\t}\n}\n"
    return host_math_check.decide({"tool_name": "Write", "tool_input": {
        "file_path": _MAIN, "content": content}})["action"] == "block"


class HostMathParityTests(unittest.TestCase):
    """The hook's decision on every case of the shared table."""

    def test_the_hook_decides_each_case_as_the_detectors_do(self):
        rules = set()
        for rule, source in _cases():
            rules.add(rule)
            with self.subTest(source=source):
                self.assertEqual(rule != "NONE", _refuses(source))
        self.assertEqual({"NONE", "VECTOR_HOST_ARITHMETIC", "COMPONENT_HOST_ARITHMETIC",
                          "HOST_COMPUTATION_IN_FUNC_LAMBDA"}, rules)

    def test_every_expression_the_detectors_read_is_valid_for_the_hook(self):
        for name, expression in host_math_check.load_expressions().items():
            with self.subTest(name=name):
                re.compile(expression.replace("{{RECEIVERS}}", "v"))
                self.assertNotIn("{{", expression.replace("{{RECEIVERS}}", "v"))


if __name__ == "__main__":
    unittest.main()
