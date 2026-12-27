#!/usr/bin/env python3
"""Merge gate for the HPC design review: every flagged class must be settled at the head.

The HPC design review runs inside FlowTree jobs. Its risk gate (``HpcRiskGate``
in ``flowtree/runtime``) flags changed classes, a brainstorm session writes
hypotheses about them, a fresh hunt session checks those hypotheses, and each
class whose verdict is ``CLEAN`` or ``FIXED`` with every hypothesis cleared is
recorded in the branch's ledger. A ledger line is
``<git blob id>\\t<verdict>\\t<repository-relative path>``: the verdict holds
for exactly that content of that file. A class left open is only reported as an
unusual job status, so without this gate nothing stops the pull request merging.

This script decides, for a pull request head, whether every class the risk gate
flags is settled:

- it recomputes "flagged" itself, from the diff between the head and its merge
  base with the target, with the risk gate's own rules. The regular expressions
  and limits are read from the ``HpcRiskGate.java`` source it is given, which the
  workflow takes from the target branch, so a branch cannot weaken the rules
  that judge it, and a class that no review covered is still found;
- a flagged class is settled only when a ledger names its path with the git
  blob id of its content at the head and a ``CLEAN`` or ``FIXED`` verdict. A
  class changed after its verdict, a ledger line whose blob is not the head's,
  and a class with no line at all are unsettled;
- it never reads a job's configuration. A job that ran with the review switched
  off wrote no ledger line, so its flagged classes are unsettled.

When the rules source names a pattern, constant or signal this port does not
know, the rules have changed under it and the script fails rather than judge
with stale logic. ``tools/ci/test_hpc_review_gate.py`` runs the same check
against the repository's ``HpcRiskGate.java`` and mirrors that class's unit
tests, so a drift between the two fails the Python tests first.

Exit status: 0 when every flagged class is settled, or when ``--enforce`` is
not given (reporting only); 1 when a flagged class is unsettled and
``--enforce`` is given; 2 when the check cannot run (a git failure, a rules
source it cannot read, a ledger file it refuses). A check that cannot run
fails in both modes.

Usage::

    hpc_review_gate.py --repo DIR --head SHA --base REF --rules HpcRiskGate.java
                       [--ledger FILE-hpc.tsv ...] [--enforce]
                       [--json OUT] [--summary OUT]
"""

import argparse
import json
import os
import re
import subprocess
import sys

SETTLED_VERDICTS = ("CLEAN", "FIXED")
"""The verdicts a ledger line may carry that settle a class (``REVIEW_VERDICTS``)."""

LEDGER_SUFFIX = "-hpc.tsv"
"""The file-name suffix of an HPC review ledger; other ledgers of a branch hold other reviews."""

MAIN_SOURCES = "src/main/java/"
TEST_SOURCES = "src/test/java/"

EXCLUDED_PREFIXES = (".flowtree/", "claude-output/", ".claude/", "target/", ".flowtree-locks/")
EXCLUDED_NAMES = ("commit.txt", ".flowtree.lock")

SIGNALS = (
    "DEVICE_CHOICE",
    "EVALUATION",
    "HOST_ELEMENT_LOOP",
    "JAVA_TENSOR_ARITHMETIC",
    "MANUAL_ISOLATION",
    "FEATURES_INSTANCE",
    "PARALLEL_TYPE",
    "PARALLEL_METHOD",
    "TEST_SKIP",
)
"""The risk gate's signals, in its declaration order."""

PATTERNS = (
    "DEVICE_CHOICE",
    "EVALUATION",
    "HOST_ACCESS",
    "LOOP",
    "HOST_READ",
    "ARITHMETIC",
    "MANUAL_ISOLATION",
    "FEATURES_INSTANCE",
    "TEST_SKIP",
    "ENVIRONMENT_GUARD",
    "RETURN",
    "METHOD_DECLARATION",
    "STRING_LITERAL",
)
"""The ``Pattern`` constants the risk gate declares and this port uses."""

INTEGERS = ("LOOP_REACH", "MIN_PREFIX_NAME", "MIN_SIMILAR_NAME", "MAX_NAME_DISTANCE")
"""The ``int`` constants the risk gate declares and this port uses."""

STRINGS = ("READ_MARK", "ALWAYS_APPLICABLE_RULE")
"""The ``String`` constants the risk gate declares and this port uses."""

GATE_FILES = (
    "tools/ci/hpc_review_gate.py",
    "tools/ci/test_hpc_review_gate.py",
    ".github/workflows/pr-target-hpc-review-gate.yaml",
    "flowtree/runtime/src/main/java/io/flowtree/jobs/HpcRiskGate.java",
    "flowtree/runtime/src/main/java/io/flowtree/jobs/HpcDesignReviewRule.java",
    "flowtree/runtime/src/main/java/io/flowtree/jobs/ChangedClassReviewRule.java",
    "flowtree/runtime/src/main/java/io/flowtree/jobs/ObjectOrientedReviewLedger.java",
)
"""The gate's own code, its rules and the review that writes its ledger. A change to one is reported."""


class GateError(Exception):
    """The check cannot run: its inputs are missing, unreadable or not what it expects."""


# ── Reading the rules from the Java source ───────────────────────────────────

_JAVA_ESCAPES = {"\\": "\\", '"': '"', "'": "'", "n": "\n", "t": "\t", "r": "\r", "b": "\b", "f": "\f"}


def _java_string(source, start):
    """Reads the Java string literal whose opening quote is at ``start``.

    Returns (value, index just past the closing quote).
    """
    value = []
    i = start + 1
    while i < len(source):
        c = source[i]
        if c == '"':
            return "".join(value), i + 1
        if c == "\\":
            if i + 1 >= len(source):
                break
            nxt = source[i + 1]
            if nxt not in _JAVA_ESCAPES:
                raise GateError("unsupported escape \\" + nxt + " in a rules string literal")
            value.append(_JAVA_ESCAPES[nxt])
            i += 2
            continue
        value.append(c)
        i += 1
    raise GateError("unterminated string literal in the rules source")


def _concatenated_literals(source, start, terminator):
    """Reads ``"a" + "b" ...`` from ``start`` up to ``terminator``; returns the joined value."""
    parts = []
    i = start
    while i < len(source):
        c = source[i]
        if c.isspace() or c == "+":
            i += 1
        elif c == '"':
            value, i = _java_string(source, i)
            parts.append(value)
        elif source.startswith(terminator, i):
            return "".join(parts)
        else:
            raise GateError("a rules constant is not built only from string literals")
    raise GateError("a rules constant is not terminated")


def _java_word_edges(expression):
    """Rewrites each ``\\b`` of a Java pattern so Python matches it as Java 17 does.

    Before JDK 19, Java's ``\\b`` takes any letter or digit, ASCII or not, as a
    word character, although its ``\\w`` is ASCII only. Under ``re.ASCII`` a
    Python ``\\b`` would see an edge beside a non-ASCII letter (``éreturn``)
    where Java sees none, so each ``\\b`` outside a character class becomes the
    scoped Unicode edge ``(?u:\\b)``. Every other escape is kept as written.
    """
    result = []
    in_class = False
    i = 0
    while i < len(expression):
        c = expression[i]
        if c == "\\" and i + 1 < len(expression):
            escape = expression[i:i + 2]
            result.append("(?u:\\b)" if escape == "\\b" and not in_class else escape)
            i += 2
            continue
        if c == "[":
            in_class = True
        elif c == "]":
            in_class = False
        result.append(c)
        i += 1
    return "".join(result)


def load_rules(java_source):
    """Reads the risk gate's patterns and constants from ``HpcRiskGate.java``'s source.

    Every pattern, integer and string constant the class declares must be one this
    port knows, and every one this port uses must be declared, so a rule added,
    removed or renamed in the Java class fails here rather than being ignored.
    Patterns compile with ``re.ASCII`` because ``\\w`` in Java matches ASCII
    only. Java before 19 does not keep ``\\b`` to ASCII, so a ``\\b`` is
    compiled with Unicode word edges (see :func:`_java_word_edges`). The Java
    rules prefer lookarounds on ``\\w``, which mean the same on both sides.
    """
    patterns = {}
    for match in re.finditer(r"static\s+final\s+Pattern\s+(\w+)\s*=\s*Pattern\.compile\(", java_source):
        name = match.group(1)
        expression = _concatenated_literals(java_source, match.end(), ")")
        try:
            patterns[name] = re.compile(_java_word_edges(expression), re.ASCII)
        except re.error as e:
            raise GateError("pattern " + name + " does not compile: " + str(e))
    integers = {m.group(1): int(m.group(2)) for m in
                re.finditer(r"static\s+final\s+int\s+(\w+)\s*=\s*(\d+)\s*;", java_source)}
    strings = {}
    for match in re.finditer(r"static\s+final\s+String\s+(\w+)\s*=\s*", java_source):
        strings[match.group(1)] = _concatenated_literals(java_source, match.end(), ";")
    signals = tuple(re.findall(r"^\s*([A-Z][A-Z_]*)\s*\(", _enum_body(java_source, "Signal"), re.M))

    _require_same("Pattern constants", set(PATTERNS), set(patterns))
    _require_same("int constants", set(INTEGERS), set(integers))
    _require_same("String constants", set(STRINGS), set(strings))
    if signals != SIGNALS:
        raise GateError("the rules source declares signals " + ", ".join(signals)
                        + "; this gate knows " + ", ".join(SIGNALS))
    return {"patterns": patterns, "integers": integers, "strings": strings}


def _enum_body(java_source, name):
    """Returns the text between an enum's braces, found by counting braces outside string literals."""
    match = re.search(r"\benum\s+" + name + r"\s*\{", java_source)
    if match is None:
        raise GateError("the rules source declares no " + name + " enum")
    depth, i = 1, match.end()
    while i < len(java_source):
        c = java_source[i]
        if c == '"':
            _, i = _java_string(java_source, i)
            continue
        if c == "{":
            depth += 1
        elif c == "}":
            depth -= 1
            if depth == 0:
                return java_source[match.end():i]
        i += 1
    raise GateError("the " + name + " enum is not closed")


def _require_same(kind, known, declared):
    """Fails unless the rules source declares exactly the constants of ``kind`` this port knows."""
    if known != declared:
        raise GateError("the rules source's " + kind + " differ from this gate's: unknown "
                        + str(sorted(declared - known)) + ", missing " + str(sorted(known - declared)))


# ── The risk gate, ported from HpcRiskGate ───────────────────────────────────

def java_trim(text):
    """Java's ``String.trim()``: removes every leading and trailing character at or below U+0020."""
    start, end = 0, len(text)
    while start < end and text[start] <= " ":
        start += 1
    while end > start and text[end - 1] <= " ":
        end -= 1
    return text[start:end]


class RiskGate:
    """A port of ``HpcRiskGate.evaluate`` over the rules read by :func:`load_rules`."""

    def __init__(self, rules):
        self.p = rules["patterns"]
        self.i = rules["integers"]
        self.s = rules["strings"]

    def evaluate(self, test_source, new_class, added_lines, content):
        """Returns the signals a changed class fires, in declaration order."""
        p = self.p
        signals = set()
        code = self._code_lines(added_lines)
        if test_source:
            for line in code:
                if p["TEST_SKIP"].search(line):
                    signals.add("TEST_SKIP")
            for index, line in enumerate(code):
                if p["RETURN"].search(line) and self._preceded_by(code, index, p["ENVIRONMENT_GUARD"]):
                    signals.add("TEST_SKIP")
            return [s for s in SIGNALS if s in signals]

        if new_class:
            signals.add("PARALLEL_TYPE")
        for index, line in enumerate(code):
            if p["DEVICE_CHOICE"].search(line):
                signals.add("DEVICE_CHOICE")
            if p["EVALUATION"].search(line):
                signals.add("EVALUATION")
            if p["HOST_ACCESS"].search(line) and self._preceded_by(code, index, p["LOOP"]):
                signals.add("HOST_ELEMENT_LOOP")
            if self._has_tensor_arithmetic(line):
                signals.add("JAVA_TENSOR_ARITHMETIC")
            if p["MANUAL_ISOLATION"].search(line):
                signals.add("MANUAL_ISOLATION")
            if p["FEATURES_INSTANCE"].search(line):
                signals.add("FEATURES_INSTANCE")
        if not new_class and self._has_parallel_method(code, content):
            signals.add("PARALLEL_METHOD")
        return [s for s in SIGNALS if s in signals]

    def _code_lines(self, added_lines):
        code = []
        for line in added_lines or []:
            trimmed = java_trim(line)
            if trimmed.startswith("*") or trimmed.startswith("/*") or trimmed.startswith("//"):
                continue
            stripped = self.p["STRING_LITERAL"].sub('""', trimmed)
            comment = stripped.find("//")
            if comment >= 0:
                stripped = stripped[:comment]
            stripped = java_trim(stripped)
            if stripped:
                code.append(stripped)
        return code

    def _preceded_by(self, code, index, opening):
        for i in range(max(0, index - self.i["LOOP_REACH"]), index + 1):
            if opening.search(code[i]):
                return True
        return False

    def _has_tensor_arithmetic(self, line):
        host_read = self.p["HOST_READ"]
        if not host_read.search(line):
            return False
        reduced = []
        start = 0
        while True:
            read = host_read.search(line, start)
            if read is None:
                break
            reduced.append(line[start:read.start()])
            reduced.append(self.s["READ_MARK"])
            start = _closing_parenthesis(line, read.end() - 1) + 1
            if start > len(line):
                break
        if start < len(line):
            reduced.append(line[start:])
        return self.p["ARITHMETIC"].search("".join(reduced)) is not None

    def _has_parallel_method(self, code, content):
        if content is None:
            return False
        declaration = self.p["METHOD_DECLARATION"]
        declared = []
        for line in content.split("\n"):
            m = declaration.search(java_trim(line))
            if m:
                declared.append(m.group(1))
        for line in code:
            m = declaration.search(line)
            if not m:
                continue
            added = m.group(1)
            same_name = 0
            for other in declared:
                if other == added:
                    same_name += 1
                    if same_name > 1:
                        return True
                elif self._is_variant(added, other):
                    return True
        return False

    def _is_variant(self, a, b):
        shorter, longer = (a, b) if len(a) <= len(b) else (b, a)
        if len(shorter) >= self.i["MIN_PREFIX_NAME"] and longer.startswith(shorter):
            return True
        return len(shorter) >= self.i["MIN_SIMILAR_NAME"] and _distance(a, b) <= self.i["MAX_NAME_DISTANCE"]


def _closing_parenthesis(line, open_index):
    depth = 0
    for i in range(open_index, len(line)):
        c = line[i]
        if c == "(":
            depth += 1
        elif c == ")":
            depth -= 1
            if depth == 0:
                return i
    return len(line) - 1


def _distance(a, b):
    previous = list(range(len(b) + 1))
    for i in range(1, len(a) + 1):
        current = [i] + [0] * len(b)
        for j in range(1, len(b) + 1):
            substitution = previous[j - 1] + (0 if a[i - 1] == b[j - 1] else 1)
            current[j] = min(substitution, min(previous[j], current[j - 1]) + 1)
        previous = current
    return previous[len(b)]


# ── Which files the review considers ─────────────────────────────────────────

def is_excluded(path):
    """``GitOperations.isExcludedPath``: harness scratch the review never sees."""
    return (not path or path.startswith(EXCLUDED_PREFIXES) or "/.flowtree/" in path
            or path in EXCLUDED_NAMES)


def _is_java_type(path, root):
    return (path.endswith(".java") and (path.startswith(root) or ("/" + root) in path)
            and not path.endswith("package-info.java") and not path.endswith("module-info.java"))


def is_production_class(path):
    """A ``.java`` type under a ``src/main/java`` source root."""
    return _is_java_type(path, MAIN_SOURCES)


def is_test_class(path):
    """A ``.java`` type under a ``src/test/java`` source root."""
    return _is_java_type(path, TEST_SOURCES)


def diff_added_lines(diff):
    """Returns the lines a unified diff adds, with the leading ``+`` removed.

    Only lines inside a hunk count. A file's header (``diff --git``, ``---``,
    ``+++`` ...) precedes its first ``@@`` and is skipped by position, not by
    prefix: an added source line that itself begins with ``++`` (``++i; x.evaluate();``)
    appears in the diff as ``+++i; ...`` and is still an added line. Inside a hunk
    every line starts with `` ``, ``+``, ``-`` or ``\\``, so ``diff `` at the start
    of a line can only open the next file's header.

    The in-job review's ``ChangedClassReviewRule.addedLines`` (flowtree/runtime)
    reads a diff the same way. Both are run over the shared cases in
    ``flowtree/runtime/src/test/resources/io/flowtree/jobs/hpc-gate-parity``
    (``JavaRuleParityTest`` here, ``HpcReviewGateParityTest`` there), so a change
    to one that the other does not make fails a test.
    """
    added = []
    in_hunk = False
    for line in diff.split("\n"):
        if line.startswith("diff "):
            in_hunk = False
        elif line.startswith("@@"):
            in_hunk = True
        elif in_hunk and line.startswith("+"):
            added.append(line[1:])
    return added


# ── Git ──────────────────────────────────────────────────────────────────────

class Repository:
    """Reads objects from a git repository. It never checks out or runs anything from them."""

    def __init__(self, path):
        self.path = path

    def git(self, *args, check=True):
        result = subprocess.run(["git", "-C", self.path, "-c", "core.quotepath=off"] + list(args),
                                capture_output=True, text=True, encoding="utf-8", errors="replace")
        if check and result.returncode != 0:
            raise GateError("git " + " ".join(args) + " failed: " + result.stderr.strip())
        return result

    def merge_base(self, base, head):
        return self.git("merge-base", base, head).stdout.strip()

    def changed_paths(self, merge_base, head):
        """Paths added or modified between the merge base and the head (deletions excluded)."""
        out = self.git("diff", "--name-only", "--no-renames", "--diff-filter=d", "-z",
                       merge_base, head).stdout
        return [p for p in out.split("\0") if p and not is_excluded(p)]

    def added_lines(self, merge_base, head, path):
        """The lines the branch added to ``path``, with the diff's ``+`` removed."""
        out = self.git("diff", "--no-renames", "--no-ext-diff", "--no-textconv", "--no-color",
                       merge_base, head, "--", path).stdout
        return diff_added_lines(out)

    def exists(self, commit, path):
        return self.git("cat-file", "-e", commit + ":" + path, check=False).returncode == 0

    def blob(self, commit, path):
        return self.git("rev-parse", commit + ":" + path).stdout.strip()

    def content(self, commit, path):
        return self.git("show", commit + ":" + path).stdout


# ── Ledger ───────────────────────────────────────────────────────────────────

def read_ledgers(paths):
    """Reads ledger files into ``{(path, blob): verdict}`` for settled verdicts only.

    A file whose name does not end in ``-hpc.tsv`` is refused: the object-oriented
    review keeps a ledger in the same format, and its verdicts say nothing about
    the HPC rules.
    """
    settled = {}
    for ledger in paths:
        if not os.path.basename(ledger).endswith(LEDGER_SUFFIX):
            raise GateError(ledger + " is not an HPC review ledger (its name does not end in " + LEDGER_SUFFIX + ")")
        try:
            with open(ledger, encoding="utf-8") as handle:
                lines = handle.read().split("\n")
        except OSError as e:
            raise GateError("cannot read ledger " + ledger + ": " + str(e))
        for line in lines:
            parts = line.split("\t", 2)
            if len(parts) == 3 and parts[1] in SETTLED_VERDICTS:
                settled[(parts[2], parts[0])] = parts[1]
    return settled


# ── The decision ─────────────────────────────────────────────────────────────

def judge(repo, head, base, rules, ledger_paths):
    """Returns the gate's report for ``head`` against ``base``."""
    gate = RiskGate(rules)
    ledger = read_ledgers(ledger_paths)
    merge_base = repo.merge_base(base, head)
    changed = repo.changed_paths(merge_base, head)
    classes = []
    outside = []
    for path in changed:
        production, test = is_production_class(path), is_test_class(path)
        if not production and not test:
            if path.endswith(".java"):
                outside.append(path)
            continue
        signals = gate.evaluate(test, not repo.exists(merge_base, path),
                                repo.added_lines(merge_base, head, path), repo.content(head, path))
        if not signals:
            continue
        blob = repo.blob(head, path)
        verdict = ledger.get((path, blob))
        other = sorted(b for (p, b) in ledger if p == path and b != blob)
        if verdict:
            state = "settled"
        elif other:
            state = "changed-after-verdict"
        else:
            state = "unreviewed"
        classes.append({"path": path, "blob": blob, "signals": signals, "state": state,
                        "verdict": verdict, "other_blobs": other})
    unsettled = [c for c in classes if c["state"] != "settled"]
    return {
        "head": head,
        "base": base,
        "merge_base": merge_base,
        "ledgers": list(ledger_paths),
        "flagged": classes,
        "unsettled": [c["path"] for c in unsettled],
        "gate_changes": [p for p in changed if p in GATE_FILES],
        "java_outside_source_roots": outside,
        "result": "PASS" if not unsettled else "BLOCK",
    }


def render(report, enforce):
    """Renders the report as Markdown for the step summary."""
    lines = ["## HPC review gate", ""]
    mode = "enforcing" if enforce else "reporting only (HPC_REVIEW_GATE_ENFORCE is not true)"
    lines.append("Result: **" + report["result"] + "** — " + mode + ".")
    lines.append("")
    lines.append("Head `" + report["head"] + "`, merge base `" + report["merge_base"] + "` with `"
                 + report["base"] + "`.")
    if not report["ledgers"]:
        lines.append("")
        lines.append("No HPC review ledger was supplied, so no flagged class can be settled.")
    lines.append("")
    if report["flagged"]:
        lines.append("| Class | Signals | State |")
        lines.append("|---|---|---|")
        for c in report["flagged"]:
            state = c["state"] + (" (" + c["verdict"] + ")" if c["verdict"] else "")
            lines.append("| `" + c["path"] + "` | " + ", ".join(c["signals"]) + " | " + state + " |")
    else:
        lines.append("The risk gate flags no changed class.")
    if report["gate_changes"]:
        lines.append("")
        lines.append("This pull request changes the gate's own code or rules. The target branch's copy "
                     "judged it; the change takes effect only after it merges:")
        lines.extend("- `" + p + "`" for p in report["gate_changes"])
    if report["java_outside_source_roots"]:
        lines.append("")
        lines.append("Java files outside `src/main/java` and `src/test/java`, which the risk gate does not read:")
        lines.extend("- `" + p + "`" for p in report["java_outside_source_roots"])
    return "\n".join(lines) + "\n"


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    parser.add_argument("--repo", default=".", help="git repository holding the head and base objects")
    parser.add_argument("--head", required=True, help="the pull request head commit")
    parser.add_argument("--base", required=True, help="the target branch's tip (a ref or commit)")
    parser.add_argument("--rules", required=True, help="HpcRiskGate.java, from the target branch")
    parser.add_argument("--ledger", action="append", default=[], help="an HPC review ledger (*-hpc.tsv)")
    parser.add_argument("--enforce", action="store_true", help="exit 1 when a flagged class is unsettled")
    parser.add_argument("--json", help="write the report as JSON here")
    parser.add_argument("--summary", help="append the Markdown report here")
    args = parser.parse_args(argv)

    try:
        try:
            with open(args.rules, encoding="utf-8") as handle:
                rules = load_rules(handle.read())
        except OSError as e:
            raise GateError("cannot read the rules source " + args.rules + ": " + str(e))
        report = judge(Repository(args.repo), args.head, args.base, rules, args.ledger)
    except GateError as e:
        print("::error::The HPC review gate could not run: " + str(e))
        return 2

    text = render(report, args.enforce)
    sys.stdout.write(text)
    if args.summary:
        with open(args.summary, "a", encoding="utf-8") as handle:
            handle.write(text)
    if args.json:
        with open(args.json, "w", encoding="utf-8") as handle:
            json.dump(report, handle, indent=2)
    for path in report["unsettled"]:
        level = "error" if args.enforce else "warning"
        print("::" + level + "::HPC design review has not settled " + path + " at this head")
    if report["unsettled"] and args.enforce:
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
