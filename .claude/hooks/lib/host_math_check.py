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
     ``+`` beside a string literal is concatenation and is not judged. In a
     file that imports an input-event type, neither is a receiver named like an
     input event (``e``, ``evt``, ``event``, ``...Event``), whose coordinates
     are pixels, not geometry; without such an import the name exempts nothing;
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

#: Receivers whose getX()/getY() are input-event pixel coordinates, in a file importing an event type.
EVENT_RECEIVER = re.compile(r'^(?:e|evt|event|\w*Event)$')

#: An import of an input-event type: a member of an ``event`` package, or a type named ``...Event``.
EVENT_IMPORT = re.compile(r'^\s*import\s+[\w.]*(?:\.event\.[\w.*]+|\.\w*Event)\s*;', re.M)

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


def component_arithmetic(code, input_events=False):
    """Whether ``code`` does arithmetic on a getX()/getY()/getZ() result.

    A receiver named like an input event is skipped only when ``input_events``
    says the file imports an input-event type.
    """
    for match in COMPONENT.finditer(code):
        receiver = re.sub(r'\s*\(.*', "", match.group(1), flags=re.S)
        if input_events and EVENT_RECEIVER.match(receiver):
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


def line_violations(line, names, input_events=False):
    """The host-math forms a single added line introduces, as messages."""
    return code_violations(code_of(line), names, input_events)


def code_violations(code, names, input_events=False):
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
    if component_arithmetic(code, input_events):
        found.append("does arithmetic on a getX()/getY()/getZ() component in host Java")
    return found


def func_argument_ranges(code):
    """The ``(start, end)`` offsets of ``code`` that lie inside the arguments of a ``func(`` call.

    ``start`` is the offset just after the opening parenthesis and ``end`` that of
    the matching closing one, so a call chained after the ``)`` on the same line,
    such as ``func(shape(3), args -> p).get().evaluate()``, falls outside it.
    """
    ranges = []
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
        ranges.append((match.end(), end))
    return ranges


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
    code = code_of_text("\n".join(lines))
    code_lines = code.split("\n")
    names = vector_names(after)
    input_events = EVENT_IMPORT.search(code) is not None
    func_ranges = func_argument_ranges(code)
    line_starts = [0]
    for code_line in code_lines[:-1]:
        line_starts.append(line_starts[-1] + len(code_line) + 1)
    found = []
    for index in added_line_indices(before, after):
        line = lines[index]
        for message in code_violations(code_lines[index], names, input_events):
            found.append((line.strip(), message))
        if any(start <= line_starts[index] + call.start() < end
               for call in EVALUATE_CALL.finditer(code_lines[index])
               for start, end in func_ranges):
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
