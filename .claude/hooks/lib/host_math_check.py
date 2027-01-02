#!/usr/bin/env python3
"""Shared core: refuse an edit that adds host-side Java math to a main source tree.

Java is the orchestration language of this project, not the execution language:
numeric work is described as ``CollectionProducer`` graphs that are compiled to
a kernel, never computed in host Java. A defect round once blended vertex
colours inside ``Triangle`` with ``Vector`` arithmetic and component
expressions, hid the blend inside a ``func(shape, args -> ...)`` lambda that
evaluated its inputs on the host, and five review passes refined it without
noticing. The owner asked for a hook that blocks it; this is that hook.

Only what an edit ADDS to a ``.java`` file under ``src/main/`` is judged: the
whole file is read, and a finding counts when a line it spans was added. So code
that already does host math never blocks an unrelated edit, host math wrapped
over several lines is judged, and test sources are never scanned.

The policy is the one CI enforces. Its expressions live in one file,
``host-math-patterns.tsv``, read here and by ``HostMathDetector`` and
``ProducerPatternDetector``, whose javadoc describes the rules:

  1. ``Vector`` and ``VectorMath`` host arithmetic;
  2. arithmetic on a ``getX()``/``getY()``/``getZ()`` result, or on another
     component accessor of a declared ``Vector`` or ``Pair``;
  3. a host read or ``.evaluate(`` inside the arguments of a ``func(`` call - the
     shape that hides host computation inside something that looks like a Producer.

This program exists beside the detectors because it runs before every edit, with
no compiled classpath, and has to read fragments. ``host-math-cases.tsv`` is the
table both are tested against. Detection is by text: the block message says how
to comply.

Entry points follow the repository's hook contract (docs/internals/agent-hooks.md):
``--stdin`` reads a Claude Code PreToolUse payload and exits 2 with the reason on
stderr to block; a single JSON argument prints the decision for another harness.
Any internal error allows the call.
"""

import difflib
import json
import os
import re
import sys

#: The policy's regular expressions, shared with the CI detectors.
PATTERNS_FILE = os.path.join(
    os.path.dirname(os.path.abspath(__file__)), "..", "..", "..", "engine", "utils", "src", "main",
    "resources", "org", "almostrealism", "util", "host-math-patterns.tsv")


def load_expressions():
    """The expressions of ``PATTERNS_FILE`` by name, references to earlier rows expanded."""
    expressions = {}
    with open(PATTERNS_FILE, encoding="utf-8") as handle:
        for line in handle.read().splitlines():
            if line.startswith("#"):
                continue
            name, expression = line.split("\t", 1)
            for earlier, value in expressions.items():
                expression = expression.replace("{{" + earlier + "}}", value)
            expressions[name] = expression
    return expressions


STRING_LITERAL = re.compile(r'"(?:\\.|[^"\\\n])*"')
CHAR_LITERAL = re.compile(r"'(?:\\.|[^'\\\n])'")


def is_judged_path(path):
    """Whether ``path`` is a main-source Java file this policy covers."""
    normalized = "/" + (path or "").replace("\\", "/").lstrip("/")
    return normalized.endswith(".java") and "/src/main/java/" in normalized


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


def is_concatenation(operator, neighbour):
    """Whether ``operator`` is a ``+`` whose other operand is a string literal."""
    return operator.strip().startswith("+") and neighbour.strip().startswith('"')


def has_one_argument(code, open_index):
    """Whether the call whose ``(`` is at ``open_index`` passes exactly one argument.

    Text that ends before the call closes counts as one argument, so an edit
    fragment holding only the start of a call is still judged.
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


class Policy:
    """The host-math rules of ``PATTERNS_FILE``, applied to scanned source."""

    def __init__(self):
        self.expressions = load_expressions()
        self.window = int(self.expressions["OPERATOR_WINDOW"])

    def finditer(self, name, code):
        """The matches in ``code`` of the expression called ``name``."""
        return re.finditer(self.expressions[name], code)

    def search(self, name, code):
        """The first match in ``code`` of the expression called ``name``, if any."""
        return re.search(self.expressions[name], code)

    def vector_receivers(self, code):
        """The expressions of the receivers ``code`` declares as a ``Vector``."""
        receivers = set()
        for match in self.finditer("VALUE_DECLARATION", code):
            if not match.group(1).startswith("Pair"):
                array = match.group(2) or match.group(4)
                receivers.add(re.escape(match.group(3)) + (self.expressions["ELEMENT"] if array else ""))
        return receivers

    def vector_findings(self, code):
        """``(anchor, start, end, message)`` for each host ``Vector`` arithmetic call."""
        calls = [(m, 2) for m in self.finditer("RECEIVER_PRODUCT", code)
                 if has_one_argument(code, m.end() - 1)]
        for name in ("VECTOR_ONLY", "VECTOR_MATH", "VECTOR_EXPRESSION_CALL"):
            calls.extend((m, 1) for m in self.finditer(name, code))
        receivers = self.vector_receivers(code)
        if receivers:
            expression = self.expressions["VECTOR_RECEIVER_CALL"].replace(
                "{{RECEIVERS}}", "|".join(sorted(receivers)))
            calls.extend((m, 1) for m in re.finditer(expression, code))
        return [(m.start(group), m.start(), m.end(),
                 "calls ." + m.group(group) + "(...), host-side vector arithmetic")
                for m, group in calls]

    def is_component(self, match, declared, events):
        """Whether an accessor call reads a component; an input event's pixels are not one."""
        name = re.sub(r'\s*[(\[].*', "", match.group(2) or "", flags=re.S)
        own = re.sub(r'\s', "", match.group(1) or "") in ("", "this.")
        if own and name in declared:
            return True
        return (self.search("COMPONENT_ANY_RECEIVER", match.group(3)) is not None
                and not (own and name in events))

    def component_findings(self, code):
        """``(anchor, start, end, message)`` for each component that is an arithmetic operand."""
        declared = {m.group(3) for m in self.finditer("VALUE_DECLARATION", code)}
        events = {m.group(1) for m in self.finditer("EVENT_DECLARATION", code)}
        found = []
        for match in self.finditer("COMPONENT", code):
            if not self.is_component(match, declared, events):
                continue
            after = code[match.end():match.end() + self.window]
            origin = max(0, match.start() - self.window)
            before = code[origin:match.start()]
            spans = []
            math = self.search("MATH_BEFORE", before)
            if math:
                spans.append((origin + math.start(), match.end()))
            operator = self.search("OPERATOR_AFTER", after)
            if operator and not is_concatenation(operator.group(0).lstrip(" )\t\n"),
                                                 after[operator.end():]):
                spans.append((match.start(), match.end() + operator.end()))
            operator = self.search("OPERATOR_BEFORE", before)
            if operator and not is_concatenation(operator.group(0),
                                                 before[:operator.start()].rstrip()[-1:]):
                spans.append((origin + operator.start(), match.end()))
            found.extend((match.start(3), start, end,
                          "does arithmetic on a Vector or Pair component in host Java")
                         for start, end in spans)
        return found

    def func_findings(self, code):
        """``(anchor, start, end, message)`` for each host call inside a ``func(`` call."""
        ranges = [(m.end(), closing_parenthesis(code, m.end()))
                  for m in self.finditer("FUNC_CALL", code)]
        return [(m.start(1), m.start(), m.end(),
                 "calls ." + m.group(1) + "(...) inside a func(...) lambda,"
                 " computing on the host inside a Producer")
                for m in self.finditer("HOST_CALL", code)
                if any(start <= m.start() < end for start, end in ranges)]

    def findings(self, code):
        """Every finding in ``code``, text ``code_of_text`` has scanned, in source order."""
        return sorted(self.vector_findings(code) + self.component_findings(code)
                      + self.func_findings(code))


def closing_parenthesis(code, start):
    """The offset of the ``)`` closing the ``(`` just before ``start``, or the end of ``code``."""
    depth = 1
    for index in range(start, len(code)):
        if code[index] == "(":
            depth += 1
        elif code[index] == ")":
            depth -= 1
            if depth == 0:
                return index
    return len(code)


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
    """``(line, message)`` pairs for the host math ``after`` adds over ``before``.

    A finding is added when any line from its first character to its last was; it
    is listed under the line of the method it names.
    """
    lines = after.splitlines()
    code = code_of_text("\n".join(lines))
    added = set(added_line_indices(before, after))
    found = []
    for anchor, start, end, message in Policy().findings(code):
        first = code.count("\n", 0, start)
        last = first + code.count("\n", start, end)
        if added.isdisjoint(range(first, last + 1)):
            continue
        finding = (code.count("\n", 0, anchor), message)
        if finding not in found:
            found.append(finding)
    return [(lines[index].strip(), message) for index, message in found]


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
    "  - Pixels of an input event are not geometry: declare the receiver with its type "
    "(MouseEvent e), not as an untyped lambda parameter.\n"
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
