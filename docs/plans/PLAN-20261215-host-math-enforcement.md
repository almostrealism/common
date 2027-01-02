---
status: completed
created: 2026-12-15
closed: 2026-12-15
tracker: [3567f0b0-6cab-4a2b-a4a3-d748df59ee94, 0727f5b5-c38b-4f64-8ae7-66b7d5f6aa24]
---

# Host-side math enforcement: edit hook, review rule, CI detector

The owner's rule from PR #1286: **Java is orchestration only.** Numeric work is
expressed as `CollectionProducer` graphs, never as host-side Java math. The owner asked
for "a hook to block it" and "CI jobs to block it". Tracker task `3567f0b0` holds the
work; `0727f5b5` holds the detector scope; `e33c87d7` holds the migration of the
existing call sites.

The work has three parts, and each can land through a different route:

| Part | Where | Status |
|---|---|---|
| Review-prompt rule | `tools/ci/prompts/general-review.txt` | **Landed** on `ci/qa-retro-20261214-proposals`, pinned by `test_general_review_puts_branch_written_host_math_in_scope` |
| Retrospective prefix (`qa/master-fix-`) | `.github/workflows/master-agent-dispatch.yaml` | **Landed** on the same branch, pinned by `test_the_retrospective_survey_covers_the_master_fix_round` |
| Denying PreToolUse edit hook | `.claude/hooks/` and `.claude/settings.json` | **Landed** on the same branch, verbatim from the blocks below, registered and run by the `python-tests` job |
| CI detector rule and widened detector scope | `engine/utils` detectors, `analysis.yaml` | **Landed** under the owner's authorization: `HostMathDetector`, the widened `ProducerPatternDetector` with its `HOST_BUILD_BOUNDARIES` allow-list, and the shared `ViolationBaseline` ledger |
| Burn-down baseline in `BURN_DOWN_FILES` | `analysis.yaml` | **Landed** with option (b) below: the `BURN_DOWN_FILES` loop skips a ledger absent on `origin/master`, so the change that introduces it passes |

## How the hook landed

An earlier session on `ci/qa-retro-20261214-proposals` had every `Write` and `Edit` under
`.claude/` refused by the agent harness as an edit to a "sensitive file", so the hook was
first built and tested inside this document (see "Verifying the hook from this
document"). A later session on the same branch could write `.claude/` and landed it from
the blocks below verbatim. The landed state is:

1. `.claude/hooks/lib/host_math_check.py`, `.claude/hooks/block-host-math.sh` (mode 755)
   and `.claude/hooks/lib/test_host_math_check.py` exist as given below.
2. The wrapper is registered in `.claude/settings.json`, in the `PreToolUse` entry whose
   matcher is `Edit|MultiEdit|Write`, after `block-computed-ingest.py`.
3. The `python-tests` job of `.github/workflows/analysis.yaml` runs the hook's tests in
   the step "Run host math hook tests".
4. `docs/internals/agent-hooks.md` has a "Host-math hook" section describing what it
   judges, its known blind spots and the CI detector backstop.

Nothing in this section remains to be done. An opencode adapter
(`.opencode/plugins/block-host-math.ts`) was never written; the other Java-edit hooks
(`block-manual-isolation.py`, `block-interface-bypass.py`) have none either.

### What the hook judges

Only lines an edit **adds** to a `.java` file under `src/main/` are judged, so a file
that already does host math never blocks an unrelated edit. Test sources are not
scanned. `Vector.java`, which defines the deprecated methods, is exempt. An added line
is refused when it:

1. calls `addTo`, `subtractFrom`, `multiplyBy` or `divideBy` (no Producer declares
   these names; `RGB`'s host arithmetic of the same names is caught too), or calls
   `dotProduct`/`crossProduct` with one argument on a receiver. The Producer forms in
   `VectorFeatures` take both operands as arguments (`dotProduct(a, b)`), whether
   called bare, on `this`, or on a features object such as `Ops.o()`;
2. calls `add`, `subtract`, `multiply`, `divide`, `minus` or `normalize` on a receiver
   known to be a `Vector`: a name the file declares with type `Vector`, a
   `new Vector(...)`, or a static `Vector` factory such as `Vector.xAxis()`. These
   names are also the Producer API (and `java.nio.file.Path.normalize()`), so a
   receiver of unknown type is not judged;
3. does arithmetic on a `getX()`/`getY()`/`getZ()` result: a binary `+ - * / %`, its
   compound assignment, or a negation. A `+` next to a string literal is concatenation
   and is not judged. A receiver named like an input event (`e`, `evt`, `event`,
   `...Event`) is not judged either, because its coordinates are pixels;
4. calls `.evaluate(` inside the arguments of a `func(` call, which is how host
   computation was hidden inside something that looked like a Producer.

Known blind spots of the hook. Two of them `HostMathDetector` covers, because it reads
the whole file: host math wrapped over several lines (an operator on the line after
`v.getX()`, or `.subtract(b)` on the line after its receiver), and a fragment whose first
line is a wrapped continuation starting with `*` (`    * b.getX();`), which in an edit
fragment cannot be told apart from the middle of a comment. The rest need type
information that neither the hook nor the detector has, so both miss them: `add`/
`subtract`/... on a `Vector` returned by a method call (`getLocation().subtract(p)`),
arithmetic on a component copied into a local first (`double x = v.getX();` then
`x * y`), and other component accessors (`getRed()`, `getA()`). The compiler's
`[removal]` warnings on the deprecated `Vector` methods remain the authoritative list for
the first of these.

### `.claude/hooks/lib/host_math_check.py`

```python file=.claude/hooks/lib/host_math_check.py
#!/usr/bin/env python3
"""Shared core: refuse an edit that adds host-side Java math to a main source tree.

Java is the orchestration language of this project, not the execution language:
numeric work is described as ``CollectionProducer`` graphs that are compiled to
a kernel, never computed in host Java. A defect round once blended vertex
colours inside ``Triangle`` with ``Vector`` arithmetic and component
expressions, hid the blend inside a ``func(shape, args -> ...)`` lambda that
evaluated its inputs on the host, and five review passes refined it without
noticing. The owner asked for a hook that blocks it; this is that hook.

Only the lines an edit ADDS to a ``.java`` file under ``src/main/`` are judged,
so code that already does host math never blocks an unrelated edit, and test
sources are never scanned. An added line is refused when it:

  1. calls a ``Vector`` arithmetic method whose name no Producer shares -
     ``addTo``, ``subtractFrom``, ``multiplyBy``, ``divideBy`` - or calls
     ``dotProduct``/``crossProduct`` with one argument on a receiver (the
     Producer forms take both operands as arguments: ``dotProduct(a, b)``);
  2. calls ``add``, ``subtract``, ``multiply``, ``divide``, ``minus`` or
     ``normalize`` on a receiver known to be a ``Vector`` - a name the file
     declares with type ``Vector``, a ``new Vector(...)``, or a static
     ``Vector`` factory. These names are also the Producer API (and
     ``Path.normalize()``), so a receiver of unknown type is not judged;
  3. does arithmetic on a ``getX()``/``getY()``/``getZ()`` result - a binary
     ``+ - * / %`` (or its compound assignment) or a negation applied to one.
     ``+`` beside a string literal is concatenation and is not judged, nor is
     a receiver named like an input event (``e``, ``evt``, ``event``,
     ``...Event``), whose coordinates are pixels, not geometry;
  4. calls ``.evaluate(`` inside the arguments of a ``func(`` call - the shape
     that hides host computation inside something that looks like a Producer.

``Vector.java`` itself, which defines the deprecated methods, is exempt.
Detection is heuristic, by text: the block message says how to comply.

Entry points follow the repository's hook contract (docs/internals/agent-hooks.md):
``--stdin`` reads a Claude Code PreToolUse payload and exits 2 with the reason on
stderr to block; a single JSON argument prints the decision for another harness.
Any internal error allows the call.
"""

import difflib
import json
import re
import sys

#: Vector arithmetic method names no Producer type declares; any receiver.
VECTOR_ONLY = re.compile(r'\.\s*(addTo|subtractFrom|multiplyBy|divideBy)\s*\(')

#: dotProduct/crossProduct on a receiver; group 1 is the receiver's last token.
RECEIVER_PRODUCT = re.compile(r'([\w$]+|[)\]])\s*\.\s*(dotProduct|crossProduct)\s*\(')

#: Method names shared with the Producer, Expression and java.nio.file.Path APIs.
SHARED = r'(add|subtract|multiply|divide|minus|normalize)'

#: A constructed or factory-made Vector used directly as a receiver.
VECTOR_EXPRESSION_CALL = re.compile(
    r'(?:\bnew\s+Vector\s*\([^()]*(?:\([^()]*\)[^()]*)*\)|\bVector\s*\.\s*\w+\s*\([^()]*\))'
    r'\s*\.\s*' + SHARED + r'\s*\(')

#: A declaration of a name with type Vector: a field, local, parameter or loop variable.
VECTOR_DECLARATION = re.compile(r'(?<![\w$.<])Vector\s+([A-Za-z_$][\w$]*)\s*(?=[=;,):])')

#: A component accessor call; group 1 is its receiver expression.
COMPONENT = re.compile(r'([A-Za-z_$][\w$]*(?:\s*\([^()]*\))?)\s*\.\s*get[XYZ]\s*\(\s*\)')

#: An arithmetic operator that follows a component call (closing parentheses skipped).
OPERATOR_AFTER = re.compile(r'^\s*\)*\s*(?:[*/%]|\+(?!\+)|-(?![->]))')

#: An arithmetic operator (or negation) that precedes a component call.
OPERATOR_BEFORE = re.compile(r'(?:[*/%]|(?<!\+)\+|(?<!-)-)=?\s*\(*\s*$')

#: Receivers whose getX()/getY() are input-event pixel coordinates.
EVENT_RECEIVER = re.compile(r'^(?:e|evt|event|\w*Event)$')

#: The start of a func( call that is not a member of another object.
FUNC_CALL = re.compile(r'(?<![\w$.])func\s*\(')

#: An evaluate( call on a receiver.
EVALUATE_CALL = re.compile(r'\.\s*evaluate\s*\(')

#: The file that defines the deprecated Vector arithmetic.
EXEMPT_SUFFIX = "/compute/algebra/src/main/java/org/almostrealism/algebra/Vector.java"

STRING_LITERAL = re.compile(r'"(?:\\.|[^"\\\n])*"')
CHAR_LITERAL = re.compile(r"'(?:\\.|[^'\\\n])'")


def is_judged_path(path):
    """Whether ``path`` is a main-source Java file this policy covers."""
    normalized = "/" + (path or "").replace("\\", "/").lstrip("/")
    return (normalized.endswith(".java") and "/src/main/" in normalized
            and not normalized.endswith(EXEMPT_SUFFIX))


def blank(text):
    """``text`` with every character but a newline replaced by a space."""
    return re.sub(r'[^\n]', " ", text)


def code_of_text(text):
    """``text`` with comments blanked and literals emptied, its lines kept in place.

    One scan over the whole text, so a block comment is removed across every
    line it spans and an inline ``/* ... */`` is removed from the middle of a
    line. String literals (and text blocks) become ``""`` so concatenation can
    still be recognised; character literals become ``' '``.

    A fragment may also hold the middle of a comment whose opening ``/*`` the
    edit did not include. Two shapes are taken as such and blanked: the run of
    lines starting with ``*`` that opens the text, and a ``*/`` with no opening
    ``/*``, together with the run of ``*`` lines just above it. Any other line
    starting with ``*`` is Java, such as a wrapped ``a\\n    * b.getX()``.
    """
    out = []
    index = 0
    length = len(text)
    while index < length:
        if text.startswith("//", index):
            end = text.find("\n", index)
            index = length if end < 0 else end
        elif text.startswith("/*", index):
            end = text.find("*/", index + 2)
            end = length if end < 0 else end + 2
            out.append(blank(text[index:end]))
            index = end
        elif text.startswith('"""', index):
            end = text.find('"""', index + 3)
            end = length if end < 0 else end + 3
            out.append('""' + re.sub(r'[^\n]', "", text[index:end]))
            index = end
        else:
            literal = None
            if text[index] == '"':
                literal = STRING_LITERAL.match(text, index)
            elif text[index] == "'":
                literal = CHAR_LITERAL.match(text, index)
            if literal:
                out.append('""' if text[index] == '"' else "' '")
                index = literal.end()
            else:
                out.append(text[index])
                index += 1
    return "\n".join(without_unopened_comments("".join(out).split("\n")))


def starts_with_star(line):
    """Whether ``line``, leading whitespace aside, starts with ``*``."""
    return line.lstrip().startswith("*")


def without_unopened_comments(lines):
    """Scanned ``lines`` with the comment text of an unopened ``/*`` blanked.

    The scan has already removed every comment that opens in the text, so a
    ``*/`` still present closes one that opened before the fragment began.
    """
    lines = list(lines)
    comment = set()
    for index, line in enumerate(lines):
        close = line.find("*/")
        if close < 0:
            continue
        lines[index] = blank(line[:close + 2]) + line[close + 2:]
        above = index - 1
        while above >= 0 and starts_with_star(lines[above]):
            comment.add(above)
            above -= 1
    index = 0
    while index < len(lines) and starts_with_star(lines[index]):
        comment.add(index)
        index += 1
    return ["" if index in comment else line for index, line in enumerate(lines)]


def code_of(line):
    """A single ``line`` as ``code_of_text`` leaves it; a wholly comment line yields ""."""
    return code_of_text(line)


def vector_names(text):
    """The identifiers ``text`` declares with type ``Vector``."""
    return {m.group(1) for m in VECTOR_DECLARATION.finditer(code_of_text(text))}


def is_concatenation(operator, neighbour):
    """Whether ``operator`` is a ``+`` whose other operand is a string literal."""
    return operator.strip().startswith("+") and neighbour.strip().startswith('"')


def component_arithmetic(code):
    """Whether ``code`` does arithmetic on a getX()/getY()/getZ() result."""
    for match in COMPONENT.finditer(code):
        receiver = re.sub(r'\s*\(.*', "", match.group(1), flags=re.S)
        if EVENT_RECEIVER.match(receiver):
            continue
        after = code[match.end():]
        op_after = OPERATOR_AFTER.match(after)
        if op_after:
            operator = op_after.group(0).lstrip(" )")
            if not is_concatenation(operator, after[op_after.end():]):
                return True
        before = code[:match.start()]
        op_before = OPERATOR_BEFORE.search(before)
        if op_before:
            preceding = before[:op_before.start()].rstrip()[-1:]
            if not is_concatenation(op_before.group(0), preceding):
                return True
    return False


def has_one_argument(code, open_index):
    """Whether the call whose ``(`` is at ``open_index`` passes exactly one argument.

    A line that ends before the call closes counts as one argument, so a call
    wrapped over several lines is still judged.
    """
    depth = 0
    for char in code[open_index:]:
        if char in "([{":
            depth += 1
        elif char in ")]}":
            depth -= 1
            if depth == 0:
                return True
        elif char == "," and depth == 1:
            return False
    return True


def line_violations(line, names):
    """The host-math forms a single added line introduces, as messages."""
    return code_violations(code_of(line), names)


def code_violations(code, names):
    """The host-math forms in ``code``, a line ``code_of_text`` has already scanned.

    Scanning such a line again on its own would take a wrapped continuation
    starting with ``*`` for the opening of a comment fragment.
    """
    if not code.strip():
        return []
    found = []
    vector_only = VECTOR_ONLY.search(code)
    if vector_only:
        found.append("calls ." + vector_only.group(1) + "(...), host-side vector arithmetic")
    for match in RECEIVER_PRODUCT.finditer(code):
        if has_one_argument(code, match.end() - 1):
            found.append("calls ." + match.group(2) + "(...) on a Vector,"
                         " host-side vector arithmetic")
            break
    shared = None
    if names:
        shared = re.search(r'(?<![\w$.])(?:' + "|".join(map(re.escape, sorted(names)))
                           + r')\s*\.\s*' + SHARED + r'\s*\(', code)
    if shared is None:
        shared = VECTOR_EXPRESSION_CALL.search(code)
    if shared:
        found.append("calls ." + shared.group(1) + "(...) on a Vector,"
                     " host-side vector arithmetic")
    if component_arithmetic(code):
        found.append("does arithmetic on a getX()/getY()/getZ() component in host Java")
    return found


def func_argument_lines(text):
    """The 0-based line indices ``text`` spends inside the arguments of a ``func(`` call."""
    code = code_of_text("\n".join(text.splitlines()))
    inside = set()
    for match in FUNC_CALL.finditer(code):
        depth = 0
        end = len(code)
        for index in range(match.end() - 1, len(code)):
            char = code[index]
            if char == "(":
                depth += 1
            elif char == ")":
                depth -= 1
                if depth == 0:
                    end = index
                    break
        first = code.count("\n", 0, match.start())
        last = code.count("\n", 0, end)
        inside.update(range(first, last + 1))
    return inside


def added_line_indices(before, after):
    """The 0-based indices of the lines of ``after`` an edit inserted or changed."""
    matcher = difflib.SequenceMatcher(None, before.splitlines(), after.splitlines(),
                                      autojunk=False)
    out = []
    for tag, _i1, _i2, j1, j2 in matcher.get_opcodes():
        if tag in ("insert", "replace"):
            out.extend(range(j1, j2))
    return out


def read_file(path):
    """The current content of ``path``, or "" when it cannot be read."""
    try:
        with open(path, encoding="utf-8", errors="replace") as handle:
            return handle.read()
    except OSError:
        return ""


def change_texts(tool, tool_input):
    """The (before, after) texts of a file-writing call, whole files where possible.

    An edit whose ``old_string`` is not in the file on disk is judged on its own
    old and new strings, appended to the file, so an edit never escapes judgement
    because the hook could not place it.
    """
    existing = read_file(tool_input.get("file_path", "") or "")
    if tool == "Write":
        return existing, tool_input.get("content", "") or ""
    edits = [tool_input] if tool == "Edit" else list(tool_input.get("edits", []) or [])
    after = existing
    loose_old = []
    loose_new = []
    for edit in edits:
        old = edit.get("old_string", "") or ""
        new = edit.get("new_string", "") or ""
        if old and old in after:
            after = after.replace(old, new, -1 if edit.get("replace_all") else 1)
        else:
            loose_old.append(old)
            loose_new.append(new)
    before = existing
    if loose_new:
        before = existing + "\n" + "\n".join(loose_old)
        after = after + "\n" + "\n".join(loose_new)
    return before, after


def violations(before, after):
    """``(line, message)`` pairs for the host math ``after`` adds over ``before``."""
    lines = after.splitlines()
    code_lines = code_of_text("\n".join(lines)).split("\n")
    names = vector_names(after)
    func_lines = func_argument_lines(after)
    found = []
    for index in added_line_indices(before, after):
        line = lines[index]
        for message in code_violations(code_lines[index], names):
            found.append((line.strip(), message))
        if index in func_lines and EVALUATE_CALL.search(code_lines[index]):
            found.append((line.strip(), "calls .evaluate(...) inside a func(...) lambda,"
                                        " computing on the host inside a Producer"))
    return found


GUIDANCE = (
    "WHY: Java is the orchestration language here, not the execution language. Numeric "
    "work is expressed as CollectionProducer graphs that compile to one kernel; host Java "
    "math is far slower, never runs on the GPU and breaks automatic differentiation (the "
    "first rule of the root CLAUDE.md). It applies to the lines you write even when the "
    "code around them already does host math: leave that code or fix it, but do not add "
    "to it.\n\n"
    "THE FIX: build the computation from Producers.\n"
    "  - VectorFeatures: vector(x, y, z), x(v)/y(v)/z(v), dotProduct(a, b), "
    "crossProduct(a, b), length(v), lengthSq(v), normalize(v).\n"
    "  - ArithmeticFeatures / CollectionProducer: a.add(b), a.subtract(b), a.multiply(b), "
    "a.divide(b), a.minus() on Producers, never on Vector instances.\n"
    "  - Inside func(...) never evaluate another Producer: compose the Producers and "
    "return the graph; evaluate only at the top of the call stack.\n"
    "If existing host math must stay for now, do not describe it as tracked unless a "
    "tracker task exists: file one with tracker_create_task and cite its id.\n")


def decide(payload):
    """``{"action": "allow"}`` or ``{"action": "block", "reason": ...}``."""
    try:
        tool = payload.get("tool_name", "") or ""
        tool_input = payload.get("tool_input", {}) or {}
        path = tool_input.get("file_path", "") or ""
        if tool not in ("Write", "Edit", "MultiEdit") or not is_judged_path(path):
            return {"action": "allow"}
        before, after = change_texts(tool, tool_input)
        found = violations(before, after) if before != after else []
    except Exception:
        return {"action": "allow"}
    if not found:
        return {"action": "allow"}
    listing = "\n\n".join("  " + line + "\n    -> " + message for line, message in found)
    return {"action": "block", "reason": (
        "BLOCKED: HOST-SIDE JAVA MATH in " + path + "\n\n"
        "These added lines compute in host Java instead of describing a computation "
        "graph:\n\n" + listing + "\n\n" + GUIDANCE)}


def main(argv=None, stdin=None, stderr=None):
    """Run the check in ``--stdin`` hook mode or JSON-argument adapter mode."""
    argv = list(sys.argv[1:] if argv is None else argv)
    stdin = sys.stdin if stdin is None else stdin
    stderr = sys.stderr if stderr is None else stderr
    if len(argv) != 1:
        stderr.write("usage: host_math_check.py --stdin | <payload-json>\n")
        return 2
    if argv[0] != "--stdin":
        try:
            print(json.dumps(decide(json.loads(argv[0]))))
        except (ValueError, AttributeError):
            print(json.dumps({"action": "allow"}))
        return 0
    try:
        payload = json.load(stdin)
    except ValueError:
        return 0
    decision = decide(payload)
    if decision["action"] == "block":
        stderr.write(decision["reason"])
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
```

### `.claude/hooks/block-host-math.sh`

```bash file=.claude/hooks/block-host-math.sh
#!/usr/bin/env bash
# PreToolUse — Write/Edit/MultiEdit: block an edit that adds host-side Java math
# (Vector arithmetic, getX()/getY()/getZ() arithmetic, .evaluate() inside a
# func(...) lambda) to a .java file under any src/main tree.
#
# Thin wrapper; decision logic lives in .claude/hooks/lib/host_math_check.py.
set -euo pipefail
exec python3 "$(cd "$(dirname "$0")" && pwd)/lib/host_math_check.py" --stdin
```

### `.claude/hooks/lib/test_host_math_check.py`

```python file=.claude/hooks/lib/test_host_math_check.py
#!/usr/bin/env python3
"""Tests for the hook that refuses host-side Java math in main source trees.

They hold both halves of the contract: every host-math form the owner asked to
block is refused when an edit adds it under src/main, and the shapes that are
legitimate - the Producer API that shares method names with Vector, a component
read with no arithmetic, string concatenation, input-event pixels, comments,
test sources, lines the edit did not add, and Vector.java itself - are not.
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

    def blocked(self, line, names=("a", "b")):
        return bool(check.line_violations(line, set(names)))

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

    def test_input_event_coordinates_are_allowed(self):
        self.assertFalse(self.blocked("int dx = e.getX() - lastX;", names=()))
        self.assertFalse(self.blocked("int dy = mouseEvent.getY() - lastY;", names=()))

    def test_comments_and_strings_are_ignored(self):
        self.assertFalse(self.blocked("// edge1.crossProduct(edge2) is host math", names=()))
        self.assertFalse(self.blocked(" * a.add(b) on a Vector"))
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

    def test_every_main_tree_is_covered(self):
        for path in ("engine/render/src/main/java/org/almostrealism/render/Pinhole.java",
                     "domain/physics/src/main/java/org/almostrealism/physics/Photon.java",
                     "compute/geometry/src/main/java/org/almostrealism/geometry/Ray.java",
                     "studio/music/src/main/java/org/almostrealism/music/Note.java"):
            with self.subTest(path=path):
                self.assertEqual("block", check.decide(write(path, body("a.addTo(b);")))["action"])

    def test_test_sources_and_other_files_are_allowed(self):
        for path in (TEST, "docs/notes.md", "tools/x.py",
                     "compute/algebra/src/main/java/org/almostrealism/algebra/Vector.java"):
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
```

### Verifying the hook from this document

The blocks above carry a `file=` path, so they can be extracted and run before they are
installed. The session that wrote them extracted all three files into a scratch tree
and ran the whole suite there: all 32 tests passed (33 with the later `this`/`super`
product test, which a review pass confirmed passes against the core above; 36 with the
three comment-handling tests added when `code_of_text` became a single scan that removes
block comments across lines; 39 with the three tests added when a line starting with `*`
stopped being blanked unless it is the text of an unopened comment). That run included the wrapper test,
and the registration test checked against a copy of `.claude/settings.json` with the
entry from step 2 added.

The same session calibrated the core on the tree as it stands. It ran `violations("", text)`
over every tracked `src/main/java` file, which treats every existing line as newly
added. That found 220 lines in 53 files, in `domain/space`, `engine/render`,
`compute/geometry`, `domain/color`, `domain/physics`, `domain/chemistry`,
`studio/spatial`, `studio/music`, `studio/compose` and `compute/algebra`. All are host
math: `Vector`/`RGB` arithmetic, component arithmetic in the `studio/spatial` brushes and
`TransformMatrix`, and `.evaluate()` inside `func(...)` in `Triangle` and `AudioScene`.
The first calibration had two false positives, `Path.normalize()` and the two-argument
`Ops.o().crossProduct(a, b)`. Both are now excluded and pinned by tests. These 220 lines
are not blocked, because only added lines are judged, and they are the order of size the
detector's baseline will start from.

After the hook lands, its tests run in place:

```bash
python3 -m unittest discover -v -s .claude/hooks/lib -p "test_host_math_check.py"
```

## The detector step (landed under the owner's authorization)

The policy detectors under `engine/utils` are locked on every branch, `ci/...`
included. The enforcement-tampering check in `analysis.yaml` lists them in
`PROTECTED_FILES` and exempts only `.github/workflows/`, `tools/ci/` and
`.claude/hooks/` paths on a `ci/` branch. Landing this step needs a controller-signed
`Sensitive-File-Bypass` commit or an `override_integrity_checks` dispatch. A job
`BLOCKED` on `project/setmem-policy-endgame` hit exactly this. The step changes the
following, and nothing else.

1. **`ProducerPatternDetector.COMPUTATION_SOURCE_TREES`** (task `0727f5b5`). Widen the
   list from `"/ml/src/main/java/"` and `"/studio/"` to every main tree that builds
   computations: `/src/main/java/` in all of `compute/`, `domain/`, `engine/` and
   `studio/` (in practice, every `src/main/java`, with the existing
   `EVALUATE_ALLOWED_FILES`/`TODOUBLE_ALLOWED_FILES` boundaries kept). The `.evaluate()`
   and `.toDouble()` sites this newly exposes go into the baseline in step 3 rather
   than failing the build.
2. **A host-math rule.** Add it to `ProducerPatternDetector` (it is a Producer-pattern
   rule), or add a new `HostMathDetector extends PolicyViolationDetector` delegated to
   from `CodePolicyViolationDetector.scan()`/`scanFile()` like the others. It covers
   every `src/main/java` tree and reports:
   - `VECTOR_HOST_ARITHMETIC`: a call to a `Vector` method annotated
     `@Deprecated(forRemoval = true)` (`minus`, `add(Vector)`, `addTo`, `subtract`,
     `subtractFrom`, `multiply(double)`, `multiplyBy`, `divide(double)`, `divideBy`,
     `dotProduct(Vector)`, `crossProduct(Vector)`, `normalize()`). Use the same receiver
     heuristics as the hook. The authoritative list is the compiler's
     `-Dmaven.compiler.showDeprecation=true` `[removal]` warnings, which is also how
     `e33c87d7` sizes the migration (205 call sites in 32 files).
   - `COMPONENT_HOST_ARITHMETIC`: arithmetic on `getX()`/`getY()`/`getZ()` results,
     with the hook's string-concatenation and input-event exclusions.
   - `EVALUATE_IN_FUNC_LAMBDA`: `.evaluate(` inside the arguments of a `func(` call, in
     every tree (no allowed files: a `func` lambda is never a pipeline boundary).

   As landed, only `Vector.java` (which defines the deprecated methods) is exempt from
   `VECTOR_HOST_ARITHMETIC`/`COMPONENT_HOST_ARITHMETIC`, in both `HostMathDetector` and
   the edit hook. The other host-value types exempt in `SetMemLiteralsDetector` (`Pair`,
   `Ray`, `TransformMatrix`, `RGB`) are not exempt: their existing host math is carried
   as baseline entries, and a new host-math line in any of them is rejected.
3. **A grandfathered baseline beside `setmem-violation-baseline.tsv`**:
   `engine/utils/src/main/resources/org/almostrealism/util/host-math-violation-baseline.tsv`,
   in the same `rule\tpath\tcount\tsource` format, with the same exact-source matching
   (editing a grandfathered line re-triggers enforcement), and generated the same way
   (`--generate <file>`). Copy `SetMemLiteralsDetector`'s `loadBaseline`/`consumeBaseline`
   pattern, or move it to `PolicyViolationDetector` so both detectors share it.
4. **`analysis.yaml`** (needs a `ci/` branch or the same bypass):
   - add the new detector file, if one is created, to `PROTECTED_FILES`;
   - add the baseline to `BURN_DOWN_FILES`, observing "The baseline" below;
   - nothing else: the `code-policy-check` job already runs `CodePolicyViolationDetector`
     through `CodePolicyEnforcementTest`.
5. **Tests** in `engine/utils` (or `tools`, beside `CodePolicyEnforcementTest`): one per
   rule for a violation that is reported, a Producer form with the same method name that
   is not, a baselined line that is tolerated, and an edited baselined line that is
   reported again.
6. **`.claude/hooks/scan-producer-violations.sh`**: its path list (`engine/ml`,
   `engine/audio`, `studio/`, `domain/graph`, `compute/algebra`, `compute/geometry`)
   omits `domain/space`, `domain/physics`, `domain/color` and `engine/render`. Widen it to
   match step 1.

Done when a new host-side `Vector` arithmetic call in any main source tree fails both the
edit hook and CI.

As landed, step 1 widened the scope to the main sources of every `compute/` and `domain/`
module, `engine/ml` and `studio/` (the `engine/` modules other than `ml` were left out).
An earlier revision also included `base/`, which implements evaluation itself, so its sites
could never burn down; it was dropped. The `func(...)` rule of step 2 is
`ProducerPatternDetector.FUNC_RULE`, so a line is reported under one rule code, and
`HostMathDetector` judges the other two rules across line breaks. Step 6 therefore
covers the same trees plus `engine/audio`, which the warning covered before this work;
`engine/render` is not in the warning because the CI rule does not scan it.

## The baseline

`BURN_DOWN_FILES` cannot be wired ahead of the detector, for two reasons.

- **There is nothing to register yet.** The baseline's content is the detector's
  inventory, in the format the detector reads. Writing it before the detector exists
  would mean inventing both.
- **Registering a path before the file exists would block the detector step.** The
  `BURN_DOWN_FILES` loop counts every added line in the branch's diff of each listed file
  as tampering. Unlike the `PROTECTED_FILES` loop above it, it does not skip a file that
  is absent on `origin/master`. If the path were listed now, the change that first creates
  the baseline would add every one of its lines and fail as "entries added or altered".

So the detector step must do one of the following:

- (a) land the baseline, then register it in `BURN_DOWN_FILES` in a later change, once
  it exists on master; or
- (b) in the same `ci/` change, give the `BURN_DOWN_FILES` loop the same first-introduction
  rule the `PROTECTED_FILES` loop has (`git cat-file -e "origin/master:${f}"` fails, so
  skip), with a comment saying why. Under that rule the whole new file is visible as new
  content in the pull request, exactly as for a new protected file.

(a) needs no change to an enforcement script. The branch took (b), so the ledger is
registered in the change that creates it. The skip applies only while the ledger is
absent on `origin/master`; this branch changes no source the detectors scan, so every
row it introduces describes a site that already exists on master, and from the merge on
every row is held to the shrink-only rule.
