#!/usr/bin/env python3
"""Tests for the hook that refuses host-side Java math in main source trees.

They hold both halves of the contract: every host-math form the owner asked to
block is refused when an edit adds it under src/main, and the shapes that are
legitimate - the Producer API that shares method names with Vector, a component
read with no arithmetic, string concatenation, the pixels of a receiver declared
with an input-event type, comments, test sources and lines the edit did not add -
are not.
"""

import io
import json
import os
import re
import subprocess
import sys
import tempfile
import unittest

import host_math_check as check

HERE = os.path.dirname(os.path.abspath(__file__))
CORE_PATH = os.path.join(HERE, "host_math_check.py")
WRAPPER = os.path.join(os.path.dirname(HERE), "block-host-math.sh")
SETTINGS = os.path.join(os.path.dirname(os.path.dirname(HERE)), "settings.json")

MAIN = "domain/space/src/main/java/org/almostrealism/space/Triangle.java"
TEST = "domain/space/src/test/java/org/almostrealism/space/test/TriangleTest.java"


def write(path, content):
    """A Write payload."""
    return {"tool_name": "Write", "tool_input": {"file_path": path, "content": content}}


def edit(path, old, new):
    """An Edit payload."""
    return {"tool_name": "Edit",
            "tool_input": {"file_path": path, "old_string": old, "new_string": new}}


def body(*lines):
    """A class whose method body is ``lines``."""
    return ("class Triangle {\n\tObject f(Vector a, Vector b, Producer p, Producer q) {\n"
            + "".join("\t\t" + line + "\n" for line in lines) + "\t\treturn null;\n\t}\n}\n")


class LineTests(unittest.TestCase):
    """The per-line decision, exercised directly."""

    def blocked(self, line, names=("a", "b"), event=None):
        declared = ["Vector " + name + ";" for name in names]
        if event:
            declared.append("MouseEvent " + event + ";")
        return bool(check.violations("\n".join(declared), "\n".join(declared + [line])))

    def test_vector_only_methods_are_blocked_on_any_receiver(self):
        for line in ("color.addTo(other);", "q.subtractFrom(origin);",
                     "v.multiplyBy(2.0);", "getNormal().divideBy(len);"):
            with self.subTest(line=line):
                self.assertTrue(self.blocked(line, names=()))

    def test_dot_and_cross_product_on_a_receiver_are_blocked(self):
        self.assertTrue(self.blocked("Vector n = edge1.crossProduct(edge2);", names=()))
        self.assertTrue(self.blocked("double d = n.dotProduct(q);", names=()))
        self.assertTrue(self.blocked("double d = getNormal().dotProduct(q);", names=()))

    def test_one_argument_products_on_this_or_super_are_blocked(self):
        # A Vector subclass such as Vertex inherits the host-side one-argument forms.
        self.assertTrue(self.blocked("double d = this.dotProduct(q);", names=()))
        self.assertTrue(self.blocked("Vector n = super.crossProduct(q);", names=()))

    def test_normalize_on_a_declared_vector_is_blocked(self):
        self.assertTrue(self.blocked("n.normalize();", names=("n",)))
        self.assertTrue(self.blocked("new Vector(d).normalize();", names=()))

    def test_path_normalize_is_allowed(self):
        self.assertFalse(self.blocked(
            "Path target = destination.resolve(relative).normalize();", names=()))

    def test_two_argument_products_on_a_features_object_are_allowed(self):
        self.assertFalse(self.blocked("return Ops.o().crossProduct(direction, def);",
                                      names=()))
        self.assertFalse(self.blocked("return ops.dotProduct(vector(p), vector(q));",
                                      names=()))

    def test_shared_names_on_a_declared_vector_are_blocked(self):
        for method in ("add", "subtract", "multiply", "divide", "minus", "normalize"):
            with self.subTest(method=method):
                self.assertTrue(self.blocked("Object r = a." + method + "(b);"))

    def test_shared_names_on_a_constructed_vector_are_blocked(self):
        self.assertTrue(self.blocked("Vector r = new Vector(1, 2, 3).add(b);", names=()))
        self.assertTrue(self.blocked("Vector r = new Vector(data.get(0), 0).subtract(o);",
                                     names=()))
        self.assertTrue(self.blocked("Vector r = Vector.xAxis().multiply(2.0);", names=()))

    def test_component_arithmetic_is_blocked(self):
        for line in ("double nn = n.getX() * n.getX() + n.getY() * n.getY();",
                     "double d = a.getZ() - 1.0;",
                     "double d = 1.0 / v.getY();",
                     "sum += v.getX();",
                     "return new Vector(-v.getX(), v.getY(), v.getZ());",
                     "double d = (getLocation().getX()) * scale;"):
            with self.subTest(line=line):
                self.assertTrue(self.blocked(line, names=()))

    def test_producer_arithmetic_on_an_unknown_receiver_is_allowed(self):
        for line in ("return p.add(q).multiply(2.0);", "return p.subtract(q).divide(c(2.0));",
                     "return p.minus();", "return add(p, q);"):
            with self.subTest(line=line):
                self.assertFalse(self.blocked(line))

    def test_vector_features_forms_are_allowed(self):
        for line in ("return dotProduct(p, q);", "return crossProduct(p, q);",
                     "return normalize(p);", "return this.dotProduct(p, q);",
                     "return vector(1.0, 2.0, 3.0).add(p);", "return x(p).multiply(y(q));"):
            with self.subTest(line=line):
                self.assertFalse(self.blocked(line))

    def test_component_read_without_arithmetic_is_allowed(self):
        for line in ("double x = v.getX();", "return vector(v.getX(), v.getY(), v.getZ());",
                     "if (v.getX() > limit) return;", "list.add(v.getZ());"):
            with self.subTest(line=line):
                self.assertFalse(self.blocked(line, names=()))

    def test_string_concatenation_is_allowed(self):
        self.assertFalse(self.blocked('log("x=" + v.getX() + ", y=" + v.getY());', names=()))

    def test_coordinates_of_a_declared_input_event_are_allowed(self):
        self.assertFalse(self.blocked("int dx = e.getX() - lastX;", names=(), event="e"))
        self.assertFalse(self.blocked("int dy = press.getY() - lastY;", names=(), event="press"))

    def test_an_event_name_alone_exempts_nothing(self):
        self.assertTrue(self.blocked("int dx = e.getX() - lastX;", names=()))
        self.assertTrue(self.blocked("double d = fooEvent.getY() * 2;", names=()))

    def test_a_cast_or_a_math_call_does_not_hide_component_arithmetic(self):
        self.assertTrue(self.blocked("double d = 2 * (float) v.getX();", names=()))
        self.assertTrue(self.blocked("double d = Math.sqrt(v.getX());", names=()))

    def test_comments_and_strings_are_ignored(self):
        self.assertFalse(self.blocked("// edge1.crossProduct(edge2) is host math", names=()))
        self.assertEqual([], check.violations("", " * a.addTo(b) on a Vector"))
        self.assertFalse(self.blocked('warn("call a.addTo(b) instead");', names=()))
        self.assertFalse(self.blocked("return p; // was n.getX() * 2", names=()))


class ChangeTests(unittest.TestCase):
    """Whole edits: only added lines count, and func lambdas are tracked."""

    def test_the_triangle_blend_is_blocked(self):
        """The shapes the defect round wrote into Triangle, each refused."""
        content = (
            "class Triangle {\n"
            "\tpublic double[] barycentricWeights(Vector point) {\n"
            "\t\tVector edge1 = new Vector(data.get(0), 0);\n"
            "\t\tVector origin = new Vector(data.get(2), 0);\n"
            "\t\tVector n = edge1.crossProduct(edge2);\n"
            "\t\tVector q = point.subtract(origin);\n"
            "\t\tdouble nn = n.getX() * n.getX() + n.getY() * n.getY();\n"
            "\t\treturn new double[] {nn};\n"
            "\t}\n"
            "\tpublic Producer getValueAt(Producer point) {\n"
            "\t\treturn func(shape(3), args -> {\n"
            "\t\t\tPackedCollection dcResult = dcp.get().evaluate(args);\n"
            "\t\t\tVector triple = new Vector(local.get().evaluate(args), 0);\n"
            "\t\t\tcolor.addTo(((Vertex) p1).getColor(w));\n"
            "\t\t\treturn color;\n"
            "\t\t});\n"
            "\t}\n"
            "}\n")
        found = check.violations("", content)
        lines = {line for line, _ in found}
        self.assertIn("Vector n = edge1.crossProduct(edge2);", lines)
        self.assertIn("Vector q = point.subtract(origin);", lines)
        self.assertIn("double nn = n.getX() * n.getX() + n.getY() * n.getY();", lines)
        self.assertIn("PackedCollection dcResult = dcp.get().evaluate(args);", lines)
        self.assertIn("Vector triple = new Vector(local.get().evaluate(args), 0);", lines)
        self.assertIn("color.addTo(((Vertex) p1).getColor(w));", lines)

    def test_block_comments_are_ignored_across_lines(self):
        content = body("/*", "Vector a; a.add(b);", "n.getX() * 2", "*/",
                       "/** Unlike a.subtract(b), this", "    stays a Producer. */",
                       "return p /* not a.addTo(b) */ ;")
        self.assertEqual([], check.violations("", content))

    def test_code_after_a_closing_block_comment_is_judged(self):
        content = body("/* a note", "   ends here */ a.addTo(b);",
                       "Object r = p /* inline */ .add(q); a.subtract(b);")
        lines = {line for line, _ in check.violations("", content)}
        self.assertIn("ends here */ a.addTo(b);", lines)
        self.assertIn("Object r = p /* inline */ .add(q); a.subtract(b);", lines)
        self.assertEqual(2, len(lines))

    def test_comment_markers_inside_strings_are_not_comments(self):
        content = body('String s = "/* not a comment";', "a.addTo(b);",
                       'String t = "*/";')
        lines = {line for line, _ in check.violations("", content)}
        self.assertEqual({"a.addTo(b);"}, lines)

    def test_a_wrapped_line_starting_with_multiplication_is_judged(self):
        content = body("double d = scale", "    * b.getX();", "double e = scale",
                       "    * 2.0;")
        lines = {line for line, _ in check.violations("", content)}
        self.assertEqual({"* b.getX();"}, lines)

    def test_an_operator_added_on_the_next_line_is_judged(self):
        before = body("double x = a.getX()", "    ;")
        after = body("double x = a.getX()", "    * 2.0;")
        self.assertEqual(["double x = a.getX()"],
                         [line for line, _ in check.violations(before, after)])

    def test_a_fragment_opening_inside_a_comment_is_ignored(self):
        fragment = " * Unlike a.add(b), this\n * keeps n.getX() * 2 a Producer.\n */"
        self.assertEqual([], check.violations("", fragment))

    def test_code_after_an_unopened_comment_close_is_judged(self):
        after = "class T {\n}\n * not a.addTo(b)\n */ a.addTo(c);\n"
        lines = {line for line, _ in check.violations("class T {\n}\n", after)}
        self.assertEqual({"*/ a.addTo(c);"}, lines)

    def test_evaluate_outside_func_is_not_a_func_finding(self):
        content = body("PackedCollection out = p.get().evaluate();")
        self.assertEqual([], check.violations("", content))

    def test_func_without_evaluate_is_allowed(self):
        content = body("return func(shape(3), args -> blank(3).get());")
        self.assertEqual([], check.violations("", content))

    def test_func_closing_on_a_later_line_is_tracked(self):
        before = body("return func(shape(3), args -> {", "\treturn out;", "});")
        after = body("return func(shape(3), args -> {", "\tPackedCollection v = p.get().evaluate(args);",
                     "\treturn out;", "});")
        found = check.violations(before, after)
        self.assertEqual(1, len(found))
        self.assertIn("func", found[0][1])

    def test_evaluate_after_func_closes_on_the_same_line_is_allowed(self):
        content = body("PackedCollection out = func(shape(3), args -> p).get().evaluate();")
        self.assertEqual([], check.violations("", content))

    def test_evaluate_inside_func_on_one_line_is_refused(self):
        content = body("return func(shape(3), args -> p.get().evaluate(args));")
        found = check.violations("", content)
        self.assertEqual(1, len(found))
        self.assertIn("func", found[0][1])

    def test_unchanged_existing_host_math_is_allowed(self):
        before = body("double d = a.getX() * b.getX();")
        after = body("double d = a.getX() * b.getX();", "Producer r = p.add(q);")
        self.assertEqual([], check.violations(before, after))

    def test_vector_declared_elsewhere_in_the_file_is_recognised(self):
        before = body("Vector origin = Vector.xAxis();")
        after = body("Vector origin = Vector.xAxis();", "Object r = origin.subtract(b);")
        self.assertEqual(1, len(check.violations(before, after)))


class DecisionTests(unittest.TestCase):
    """The decision over each tool payload and path."""

    def test_write_to_a_main_source_is_blocked(self):
        decision = check.decide(write(MAIN, body("a.addTo(b);")))
        self.assertEqual("block", decision["action"])
        self.assertIn("HOST-SIDE JAVA MATH", decision["reason"])
        self.assertIn("VectorFeatures", decision["reason"])
        self.assertIn("ArithmeticFeatures", decision["reason"])
        self.assertIn("a.addTo(b);", decision["reason"])

    def test_event_receivers_are_exempt_only_when_declared_as_events(self):
        line = "int dx = e.getX() - lastX;"
        imported = "import java.awt.event.MouseEvent;\n"
        self.assertEqual("block", check.decide(write(MAIN, imported + body(line)))["action"])
        declared = body("MouseEvent e = next();", line)
        self.assertEqual("allow", check.decide(write(MAIN, declared))["action"])

    def test_every_main_tree_is_covered(self):
        for path in ("engine/render/src/main/java/org/almostrealism/render/Pinhole.java",
                     "domain/physics/src/main/java/org/almostrealism/physics/Photon.java",
                     "compute/geometry/src/main/java/org/almostrealism/geometry/Ray.java",
                     "compute/algebra/src/main/java/org/almostrealism/algebra/Vector.java",
                     "studio/music/src/main/java/org/almostrealism/music/Note.java"):
            with self.subTest(path=path):
                self.assertEqual("block", check.decide(write(path, body("a.addTo(b);")))["action"])

    def test_test_sources_and_other_files_are_allowed(self):
        for path in (TEST, "docs/notes.md", "tools/x.py"):
            with self.subTest(path=path):
                self.assertEqual("allow", check.decide(write(path, body("a.addTo(b);")))["action"])

    def test_edit_of_a_file_on_disk_judges_only_the_new_lines(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, "src", "main", "java", "Shape.java")
            os.makedirs(os.path.dirname(path))
            with open(path, "w") as handle:
                handle.write(body("double d = a.getX() * b.getX();"))
            keep = check.decide(edit(path, "return null;", "return p.add(q);"))
            self.assertEqual("allow", keep["action"])
            add = check.decide(edit(path, "return null;", "return a.subtract(b);"))
            self.assertEqual("block", add["action"])

    def test_edit_that_cannot_be_placed_is_judged_on_its_strings(self):
        decision = check.decide(edit(MAIN, "missing text", "n.subtractFrom(m);"))
        self.assertEqual("block", decision["action"])

    def test_multiedit_is_judged(self):
        payload = {"tool_name": "MultiEdit", "tool_input": {"file_path": MAIN, "edits": [
            {"old_string": "", "new_string": "Producer r = p.add(q);"},
            {"old_string": "", "new_string": "double d = v.getX() * 2;"}]}}
        self.assertEqual("block", check.decide(payload)["action"])

    def test_other_tools_and_malformed_payloads_are_allowed(self):
        self.assertEqual("allow", check.decide({"tool_name": "Bash",
                                                "tool_input": {"command": "a.addTo(b)"}})["action"])
        self.assertEqual("allow", check.decide({"tool_name": "Write", "tool_input": None})["action"])


class EntryPointTests(unittest.TestCase):
    """The --stdin contract, the wrapper and the opencode entry point."""

    def test_stdin_mode_exits_2_with_the_reason(self):
        stderr = io.StringIO()
        code = check.main(["--stdin"], io.StringIO(json.dumps(write(MAIN, body("a.addTo(b);")))),
                          stderr)
        self.assertEqual(2, code)
        self.assertIn("HOST-SIDE JAVA MATH", stderr.getvalue())

    def test_stdin_mode_allows_a_clean_edit(self):
        stderr = io.StringIO()
        code = check.main(["--stdin"], io.StringIO(json.dumps(write(MAIN, body("return p;")))),
                          stderr)
        self.assertEqual(0, code)
        self.assertEqual("", stderr.getvalue())

    def test_the_wrapper_blocks(self):
        result = subprocess.run(["bash", WRAPPER],
                                input=json.dumps(write(MAIN, body("a.addTo(b);"))),
                                capture_output=True, text=True)
        self.assertEqual(2, result.returncode)
        self.assertIn("HOST-SIDE JAVA MATH", result.stderr)

    def test_the_opencode_entry_point_prints_the_decision(self):
        for payload, action in ((write(MAIN, body("a.addTo(b);")), "block"),
                                (write(MAIN, body("return p;")), "allow")):
            result = subprocess.run([sys.executable, CORE_PATH, json.dumps(payload)],
                                    capture_output=True, text=True)
            self.assertEqual(0, result.returncode)
            self.assertEqual(action, json.loads(result.stdout)["action"])


class RegistrationTests(unittest.TestCase):
    """The hook is registered for every file-writing tool."""

    def test_registered_for_each_route(self):
        with open(SETTINGS) as handle:
            entries = json.load(handle)["hooks"]["PreToolUse"]
        matchers = [entry["matcher"] for entry in entries
                    if any(h["command"].endswith("block-host-math.sh") for h in entry["hooks"])]
        self.assertTrue(matchers)
        for tool in ("Write", "Edit", "MultiEdit"):
            self.assertTrue(any(re.fullmatch(m, tool) for m in matchers), tool)


if __name__ == "__main__":
    unittest.main()
