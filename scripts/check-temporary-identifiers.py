#!/usr/bin/env python3
"""
check-temporary-identifiers.py — Fail the build when a temporary identifier
appears in a long-term file.

It applies two rules. The first concerns identifiers that plan documents
define; the second concerns the generic shapes of ephemeral handles, and
judges only the lines a change adds.

Plan-document identifiers
-------------------------

Plan documents (by default ``docs/plans/`` and ``docs/qa/retrospectives/``;
see "Plan directories" below) are disposable: a plan is carried out and
superseded, a retrospective is read once and acted on. The handles they define
— the document's own dated name
(``PLAN-<date>-<slug>``, ``RETRO-<date>``), the numbered items inside it
(``<FAMILY> P3``, ``<FAMILY>-<date> F6``) and the proposal slugs a retrospective
tracks in its ledger — mean nothing once the document is gone, so code,
workflows, prompts, tests and formal documentation must never cite them.
Describe the behavior itself instead.

The identifiers are not hard-coded. They are read from the plan documents
present in the checkout, so a new plan or retrospective is covered the moment
it lands:

- every plan document whose file name is ``<FAMILY>-<YYYYMMDD>[-<slug>]``
  contributes its full stem, and its ``<FAMILY>`` word;
- a ``<FAMILY>`` word (optionally with a date) followed by an item label such
  as ``P3`` or ``F6`` is an item reference;
- every ``ledger.tsv`` in a plan directory contributes the slugs listed in its
  ``proposal_ids`` column.

Plan directories
----------------

Which directories hold plan documents is configuration, not a fact of this
repository: a consumer whose plans live elsewhere names its own directories in
the ``AR_PLAN_DIRECTORIES`` environment variable (comma-separated), or passes
``--plan-dir`` on the command line. Either overrides the default,
``docs/plans/`` and ``docs/qa/retrospectives/``, so a caller that configures
neither sees the behaviour unchanged.

Generic identifier shapes
-------------------------

Agents also leak handles that no document defines: tracker task ids, job, run,
workstream and memory ids (as bare hexadecimal prefixes or full UUIDs), short
commit SHAs, and timestamped round branch or workstream names
(``<prefix>/<name>-YYYYMMDD-HHMMSS``). Hexadecimal strings are legitimate all
over the codebase — hashes, signatures, test vectors, colours — so this rule is
deliberately narrow:

- it judges only the lines the change adds, read from the unified diff given
  with ``--diff`` (``git diff --merge-base <base>`` compares the merge base
  with the working tree), so pre-existing code is never flagged; without
  ``--diff`` it does not run;
- a hexadecimal or UUID token is flagged only in an identifying context: a word
  such as task, job, run, workstream, memory, commit, SHA, tracker or id (in
  any spelling, ``taskId`` and ``job_id`` included) shortly before or after it,
  on its line or the few lines above, since a list of ids often sits just
  below the words that say what they are. A timestamped branch name is
  unambiguous and is flagged anywhere;
- a value plainly made up by hand — four equal digits in a row, an ascending
  run of four or hexspeak such as ``cafe`` among its first eight digits, or a
  timestamp whose time is one repeated digit or ``123456`` — is a fixture, not
  a handle;
- the plan directories are exempt, as above, and generated or vendored files
  (by path, or by an ``@generated``/``DO NOT EDIT`` header) are skipped;
- a genuine case is suppressed on its own line with
  ``temporary-identifier-ok: <reason>``; the reason, a word or more, is
  required.

Durable anchors — PR numbers, class names, module names — never take these
shapes, so they stay allowed.

Adopting the check in another repository
----------------------------------------

Two more choices are this repository's rather than the rule's, and a
repository that adopts the check can make them differently. Neither changes
anything for a caller that passes neither option:

- which lines the plan-document rule judges. By default every listed file is
  read whole, which suits a tree that has carried no plan handle since the
  rule began. ``--added-only`` (it needs ``--diff``) judges the plan-document
  identifiers, like the generic shapes, only on the lines the change adds and
  with the same exemptions (the plan directories, generated and vendored
  files), so a repository whose base branch already cites plan handles is
  held to the rule from its next change on;
- which handles count. By default they are those of the plan documents present
  in the checkout. ``--plan-family <FAMILY>`` (repeatable) names a document
  family, an upper-case word such as ``PLAN``, whose dated handles
  (``<FAMILY>-<YYYYMMDD>[-<slug>]``) and numbered items are flagged whether or
  not the document is in the checkout: a plan kept in another repository, or
  one not yet written.

A repository may also load this file as a module (with ``importlib``, since its
file name is not importable) instead of running it. These names, with their
parameters in their current order, are what such a caller may rely on:
``check``, ``plan_directories``, ``parse_file_list``, ``Violation``, and the
building blocks ``discover_identifiers``, ``Identifier``, ``scan_added``,
``parse_diff``, ``DiffLine``, ``plan_identifiers``, ``generic_identifiers``,
``is_plan_path``, ``is_generated``, ``is_placeholder`` and ``read_text``.
``ModuleContractTests`` in ``tools/tests/test_check_temporary_identifiers.py``
calls each of them the way such a caller does, so a rename or a reordered
parameter fails there before it fails another repository's build.

The files to consider are read from standard input as a NUL-separated list,
the form ``git ls-files -z`` prints, so only tracked files are scanned. The
plan documents are found in that same list; every other file in it is scanned.
The script runs no commands of its own: the caller supplies both lists.

Usage:
    git diff --merge-base origin/master -M > /tmp/change.diff
    git ls-files -z | check-temporary-identifiers.py [--root DIR] [--diff /tmp/change.diff]
                                                     [--plan-dir DIR ...] [--added-only]
                                                     [--plan-family FAMILY ...]

Exit codes:
    0 — no temporary identifier found
    1 — one or more temporary identifiers found
    2 — the scan could not run (no file list, unreadable ledger or diff, or a
        usage error such as ``--added-only`` without ``--diff``)
"""

import argparse
import csv
import os
import re
import sys
from pathlib import Path
from typing import Callable, Iterable, NamedTuple, Optional


PLAN_DIRECTORIES_VARIABLE = "AR_PLAN_DIRECTORIES"
"""The environment variable naming the plan directories, comma-separated."""

DEFAULT_PLAN_DIRECTORIES = ("docs/plans/", "docs/qa/retrospectives/")
"""The plan directories of this repository: their documents define identifiers and are not scanned.

A consumer whose plans live elsewhere names its own directories through
``PLAN_DIRECTORIES_VARIABLE`` or ``--plan-dir``; this default keeps the
behaviour unchanged for a caller that configures neither."""

DATED_DOCUMENT = re.compile(r"^(?P<family>[A-Z]+)-(?P<date>\d{8})(?:-[a-z0-9][a-z0-9-]*)?$")
"""The file-name stem of a dated plan document."""

FAMILY_WORD = re.compile(r"[A-Z]+")
"""A plan-document family: the upper-case word a dated document's name begins with."""

ITEM_SEPARATOR = r"(?:[ \t]*\n[ \t]*(?:#|//|\*|--|\"\"\")?)?[ \t]+"
"""Space between a family word and an item label, which may wrap onto a comment line."""

LEDGER_NAME = "ledger.tsv"
LEDGER_SLUG_COLUMN = "proposal_ids"

BINARY_PROBE_BYTES = 8192

HEX_TOKEN = re.compile(
    r"(?<![0-9A-Za-z#])(?<!0x)(?<!0X)"
    r"(?P<token>[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}|[0-9a-f]{7,40}"
    r"|[0-9A-F]{8}-[0-9A-F]{4}-[0-9A-F]{4}-[0-9A-F]{4}-[0-9A-F]{12}|[0-9A-F]{7,40})"
    r"(?![0-9A-Za-z])")
"""A full UUID, or a hexadecimal run of 7 to 40 digits: an id prefix or a commit SHA.

Either case is matched, but not a mix of the two: tools print an id in one
case, while a mixed-case run is a word or a name. A run preceded by ``#`` (a
colour) or ``0x`` (a numeric literal) is not one."""

TIMESTAMPED_NAME = re.compile(
    r"(?<![\w.-])(?:[A-Za-z0-9._-]+/)+[A-Za-z0-9._-]*-\d{8}-(?P<time>\d{6})(?![\w-])")
"""A round branch or workstream name: ``<prefix>/<name>-YYYYMMDD-HHMMSS``."""

HEX_DIGITS = "0123456789abcdef"

PLACEHOLDER_PREFIX = 8
"""How many leading digits of a value the placeholder test reads.

A fixture is made up from its first digits, while a long generated value holds
some placeholder-shaped run somewhere in its body far more often than in its
first eight digits."""

PLACEHOLDER_WORDS = ("dead", "beef", "cafe", "babe", "face", "fade", "feed", "f00d", "c0de", "d00d")
"""Hexspeak that marks a value as made up by hand rather than generated."""

IDENTIFYING_WORDS = frozenset({
    "task", "tasks", "job", "jobs", "run", "runs", "workstream", "workstreams",
    "memory", "memories", "commit", "commits", "committed", "sha", "shas",
    "tracker", "id", "ids", "revert", "reverts", "reverted", "cherry",
})
"""Words that make a nearby hexadecimal token an identifier rather than data."""

CONTEXT_LINES = 3
"""How many neighbouring lines on each side of a token's line are read for context."""

CONTEXT_BEFORE = 240
"""How many characters before a token an identifying word may be."""

CONTEXT_AFTER = 40
"""How many characters after a token an identifying word may be."""

SUPPRESSION = re.compile(r"temporary-identifier-ok:(?P<reason>.*)$")
"""The inline suppression marker; the text after it is the required reason."""

REASON_WORD = re.compile(r"[A-Za-z]{2,}")
"""A word in a suppression's reason; a reason needs at least one."""

GENERATED_PATH = re.compile(
    r"(?:^|/)(?:target|node_modules|vendor|vendored|third_party|generated|__pycache__)/"
    r"|\.min\.(?:js|css)$|(?:^|/)(?:package-lock\.json|yarn\.lock|poetry\.lock|Cargo\.lock)$")
"""Paths of generated or vendored files, which the generic rule skips."""

GENERATED_HEADER = re.compile(r"@generated|\bDO NOT EDIT\b|\bCode generated by\b")
"""A marker near the top of a file that says a tool wrote it."""

GENERATED_HEADER_LINES = 5
"""How many lines at the top of a file are searched for a generated-file marker."""

HUNK_HEADER = re.compile(r"^@@ -\d+(?:,\d+)? \+(?P<start>\d+)(?:,\d+)? @@")

HEX_SOURCE = ("a hexadecimal id in an identifying context (a task, job, run, workstream "
              "or memory id, or a commit SHA)")
NAME_SOURCE = "a timestamped round branch or workstream name"
UNREASONED_SOURCE = "suppressed without a reason; write 'temporary-identifier-ok: <reason>'"


class Identifier(NamedTuple):
    """A temporary identifier and the plan document that defines it."""

    pattern: "re.Pattern[str]"
    source: str


class Violation(NamedTuple):
    """One occurrence of a temporary identifier in a long-term file."""

    path: str
    line: int
    text: str
    source: str

    def describe(self) -> str:
        """Returns the human-readable report line for this violation."""
        return f"{self.path}:{self.line}: '{self.text}' is a temporary identifier: {self.source}"


def plan_directories(value: Optional[str] = None) -> tuple[str, ...]:
    """Returns the configured plan directories; ``value`` overrides the environment.

    The directories are read from ``PLAN_DIRECTORIES_VARIABLE`` (comma-separated)
    unless ``value`` is given, and each is normalised to end with a single ``/``
    so a prefix test matches whole path components. An empty configuration (the
    variable unset or blank, and no ``value``) yields ``DEFAULT_PLAN_DIRECTORIES``,
    so this repository behaves as before.
    """
    raw = os.environ.get(PLAN_DIRECTORIES_VARIABLE, "") if value is None else value
    directories = tuple(entry.strip().rstrip("/") + "/" for entry in raw.split(",") if entry.strip())
    return directories or DEFAULT_PLAN_DIRECTORIES


def is_plan_path(path: str, plan_directories: Iterable[str] = DEFAULT_PLAN_DIRECTORIES) -> bool:
    """Returns True when ``path`` lies inside one of the plan directories."""
    return path.startswith(tuple(plan_directories))


def parse_file_list(data: bytes) -> list[str]:
    """Returns the paths in a NUL-separated list such as ``git ls-files -z`` prints."""
    return [p for p in data.decode("utf-8", "replace").split("\0") if p]


def bounded(literal: str) -> "re.Pattern[str]":
    """Compiles ``literal`` so it matches only as a whole hyphenated token."""
    return re.compile(r"(?<![\w-])" + re.escape(literal) + r"(?![\w-])")


def ledger_slugs(text: str) -> list[str]:
    """Returns the proposal slugs listed in a retrospective ledger.

    Raises:
        ValueError: when the ledger has no ``proposal_ids`` column.
    """
    rows = list(csv.reader(text.splitlines(), delimiter="\t"))
    if not rows:
        return []
    header = rows[0]
    if LEDGER_SLUG_COLUMN not in header:
        raise ValueError(f"ledger has no '{LEDGER_SLUG_COLUMN}' column")
    column = header.index(LEDGER_SLUG_COLUMN)
    slugs = []
    for row in rows[1:]:
        if column < len(row):
            slugs.extend(s.strip() for s in row[column].split(",") if s.strip())
    return slugs


def discover_identifiers(root: Path, plan_paths: Iterable[str],
                         read_ledger: Optional[Callable[[str], str]] = None,
                         plan_families: Iterable[str] = ()) -> list[Identifier]:
    """Reads the temporary identifiers the given plan documents define.

    ``read_ledger`` supplies a ledger's text given its path; when it is None,
    each ledger is read from ``root`` on disk. A caller committing a staged
    snapshot passes the index's copy of the ledger, so that an unstaged edit or
    deletion of a tracked ledger neither changes which identifiers are enforced
    for the commit nor aborts the read.

    ``plan_families`` names document families, upper-case words such as
    ``PLAN``, whose dated handles and numbered items are identifiers whether or
    not a document of the family is among ``plan_paths``. A named family's
    handle pattern already covers the names of its documents that are present,
    so those are not listed a second time and a citation is reported once.

    Raises:
        ValueError: when a ledger has no ``proposal_ids`` column, or a named
            family is not an upper-case word.
    """
    named = sorted(set(plan_families))
    for family in named:
        if FAMILY_WORD.fullmatch(family) is None:
            raise ValueError(f"plan family {family!r} is not an upper-case word such as PLAN")

    identifiers: list[Identifier] = []
    families: dict[str, Optional[str]] = {}
    seen_slugs: set[str] = set()

    for path in sorted(plan_paths):
        name = Path(path).name
        stem = Path(path).stem
        dated = DATED_DOCUMENT.match(stem)
        if dated is not None and name.endswith(".md"):
            if dated.group("family") not in named:
                identifiers.append(Identifier(bounded(stem), f"defined by {path}"))
            families.setdefault(dated.group("family"), path)
        elif name == LEDGER_NAME:
            text = read_ledger(path) if read_ledger is not None else (root / path).read_text(encoding="utf-8")
            for slug in ledger_slugs(text):
                if slug not in seen_slugs:
                    seen_slugs.add(slug)
                    identifiers.append(Identifier(bounded(slug), f"defined by {path}"))

    for family in named:
        handle = re.compile(r"(?<![\w-])" + re.escape(family)
                            + r"-\d{8}(?:-[a-z0-9][a-z0-9-]*)?(?![\w-])")
        identifiers.append(Identifier(
            handle, f"names a plan document of the {family} family, whether or not it is in this checkout"))
        families.setdefault(family, None)

    for family, example in sorted(families.items()):
        item = re.compile(r"(?<![\w-])" + re.escape(family) + r"(?:-\d{8})?"
                          + ITEM_SEPARATOR + r"[A-Z]\d+\b")
        source = (f"defined by the {family}-<date> plan documents (e.g. {example})" if example is not None
                  else f"an item of a plan document of the {family} family")
        identifiers.append(Identifier(item, source))
    return identifiers


def read_text(path: Path) -> Optional[str]:
    """Returns the file's text, or None for a binary or unreadable file."""
    try:
        data = path.read_bytes()
    except OSError:
        return None
    if b"\0" in data[:BINARY_PROBE_BYTES]:
        return None
    return data.decode("utf-8", "replace")


def scan(root: Path, paths: Iterable[str], identifiers: list[Identifier]) -> list[Violation]:
    """Returns every occurrence of an identifier in the given long-term files."""
    violations = []
    for path in paths:
        text = read_text(root / path)
        if text is None:
            continue
        for identifier in identifiers:
            for match in identifier.pattern.finditer(text):
                line = text.count("\n", 0, match.start()) + 1
                found = " ".join(match.group(0).split())
                violations.append(Violation(path, line, found, identifier.source))
    return sorted(violations)


def plan_identifiers(path: str, line: int, text: str,
                     identifiers: Iterable[Identifier]) -> list[Violation]:
    """Returns every occurrence of a plan-document identifier on one added line.

    The per-line form of ``scan``, for a caller that judges plan-document
    identifiers only where a change adds them. The occurrences are listed in
    the order of ``identifiers``, each identifier's in the order they appear,
    and, as in ``scan``, no suppression marker applies: a plan handle is never
    a genuine case.
    """
    return [Violation(path, line, match.group(0), identifier.source)
            for identifier in identifiers for match in identifier.pattern.finditer(text)]


def words(text: str) -> set[str]:
    """Returns the lower-cased words of ``text``, splitting camelCase and snake_case."""
    spaced = re.sub(r"([a-z0-9])([A-Z])", r"\1 \2", text)
    return {w for w in re.split(r"[^0-9a-z]+", spaced.lower()) if w}


def is_identifier_token(token: str) -> bool:
    """Returns True when a hexadecimal token has the shape of a generated id.

    A UUID always does. A bare run needs both a digit and a letter, which
    leaves out numbers and dates (all digits) and words spelled from a-f.
    """
    if "-" in token:
        return True
    return any(c.isdigit() for c in token) and any(c.isalpha() for c in token)


def is_placeholder(value: str) -> bool:
    """Returns True when a hexadecimal value is plainly made up by hand.

    A generated id almost never begins with four equal digits in a row
    (``0000``), an ascending run of four (``1234``, ``abcd``) or hexspeak
    (``cafe``), while a fixture written to stand for one usually does. Only the
    first ``PLACEHOLDER_PREFIX`` digits are read, so a real SHA or UUID that
    happens to hold such a run further along is still judged. Writing fixtures
    this way keeps them out of the check without a suppression.
    """
    digits = value.replace("-", "").lower()[:PLACEHOLDER_PREFIX]
    for i in range(len(digits) - 3):
        window = digits[i:i + 4]
        if len(set(window)) == 1 or window in HEX_DIGITS:
            return True
    return any(word in digits for word in PLACEHOLDER_WORDS)


def is_placeholder_time(time: str) -> bool:
    """Returns True when the ``HHMMSS`` of a timestamped name is plainly made up.

    A real round starts at any time, on the hour included (``120000``), so only
    a time that is one repeated digit (``000000``) or the run ``123456`` marks a
    fixture.
    """
    return len(set(time)) == 1 or time == "123456"


def in_identifying_context(before: str, after: str) -> bool:
    """Returns True when an identifying word ends the text before a token or starts the text after it."""
    nearby = words(before[-CONTEXT_BEFORE:]) | words(after[:CONTEXT_AFTER])
    return not IDENTIFYING_WORDS.isdisjoint(nearby)


def generic_identifiers(path: str, line: int, text: str,
                        preceding: str = "", following: str = "") -> list[Violation]:
    """Returns the generic temporary identifiers on one added line.

    ``preceding`` and ``following`` are the file's neighbouring lines, which
    count as context: a list of ids often sits a line or two below the words
    that say what they are.

    A line carrying ``temporary-identifier-ok: <reason>`` is suppressed when
    the reason holds at least one word (``generated`` is enough); the marker
    without one — nothing after it, or only punctuation such as a comment's
    closing ``-->`` — is itself reported, in place of what it hides.
    """
    found = [Violation(path, line, m.group(0), NAME_SOURCE)
             for m in TIMESTAMPED_NAME.finditer(text) if not is_placeholder_time(m.group("time"))]
    for match in HEX_TOKEN.finditer(text):
        token = match.group("token")
        if is_identifier_token(token) and not is_placeholder(token) and in_identifying_context(
                preceding + "\n" + text[:match.start()], text[match.end():] + "\n" + following):
            found.append(Violation(path, line, token, HEX_SOURCE))
    if not found:
        return []
    suppression = SUPPRESSION.search(text)
    if suppression is None:
        return found
    if REASON_WORD.search(suppression.group("reason")) is not None:
        return []
    return [Violation(path, line, found[0].text, UNREASONED_SOURCE)]


def unquote_path(path: str) -> str:
    """Strips the quotes git puts around a diff path containing unusual characters."""
    if len(path) >= 2 and path[0] == path[-1] == '"':
        return path[1:-1].replace('\\"', '"').replace("\\\\", "\\")
    return path


class DiffLine(NamedTuple):
    """One line of a file's new side, as a diff shows it."""

    text: str
    added: bool


def parse_diff(diff: str) -> dict[str, dict[int, DiffLine]]:
    """Returns the new-side lines a unified diff shows, by path and line number.

    Added lines are marked; context lines are kept so that an added line's
    neighbours can be read without the file. Removed lines are not on the new
    side and are dropped.
    """
    files: dict[str, dict[int, DiffLine]] = {}
    lines: Optional[dict[int, DiffLine]] = None
    number = 0
    for row in diff.split("\n"):
        if row.startswith("diff "):
            lines = None
        elif row.startswith("+++ ") and lines is None:
            target = unquote_path(row[4:].rstrip("\t"))
            lines = files.setdefault(target[2:], {}) if target.startswith("b/") else None
        elif row.startswith("@@"):
            header = HUNK_HEADER.match(row)
            number = int(header.group("start")) if header else 0
        elif lines is not None and row[:1] in ("+", " "):
            lines[number] = DiffLine(row[1:], row[0] == "+")
            number += 1
    return files


def diff_identifiers(path: str, lines: dict[int, DiffLine],
                     identifiers: Iterable[Identifier] = ()) -> list[Violation]:
    """Returns the temporary identifiers on the added lines of one file's diff.

    Every added line is judged for the generic shapes, reading up to
    ``CONTEXT_LINES`` of its neighbours, added or context, from the diff as its
    context; and for the plan-document ``identifiers``, when a caller judges
    those on added lines too (see ``plan_identifiers``).
    """
    identifiers = tuple(identifiers)
    violations = []
    for number, line in sorted(lines.items()):
        if line.added:
            preceding = "\n".join(lines[n].text for n in range(number - CONTEXT_LINES, number)
                                  if n in lines)
            following = "\n".join(lines[n].text for n in range(number + 1, number + 1 + CONTEXT_LINES)
                                  if n in lines)
            violations.extend(generic_identifiers(path, number, line.text, preceding, following))
            violations.extend(plan_identifiers(path, number, line.text, identifiers))
    return violations


def is_generated(root: Path, path: str,
                 read_source: Optional[Callable[[str], str]] = None) -> bool:
    """Returns True when ``path`` is a generated or vendored file, by its path or its header.

    ``read_source`` supplies the file's text given its path; when it is None the
    file is read from ``root`` on disk. A caller judging a staged snapshot passes
    the index's copy, so that an unstaged edit adding or removing a generated-file
    header neither hides nor exposes the staged additions of a tracked file.
    """
    if GENERATED_PATH.search(path):
        return True
    text = read_source(path) if read_source is not None else read_text(root / path)
    head = "\n".join(text.split("\n")[:GENERATED_HEADER_LINES]) if text is not None else ""
    return GENERATED_HEADER.search(head) is not None


def scan_added(root: Path, diff: str, files: Iterable[str],
               read_source: Optional[Callable[[str], str]] = None,
               plan_directories: Iterable[str] = DEFAULT_PLAN_DIRECTORIES,
               identifiers: Iterable[Identifier] = ()) -> list[Violation]:
    """Returns the temporary identifiers on the lines ``diff`` adds to long-term files.

    The generic shapes are always judged. ``identifiers`` are plan-document
    identifiers, given by a caller that judges those only on added lines; they
    are matched on the same lines, so the same files are exempt.
    ``read_source`` is forwarded to ``is_generated`` so that the generated-file
    decision reads the same snapshot the diff describes; see ``is_generated``.
    ``plan_directories`` are the directories whose added lines are exempt.
    """
    directories = tuple(plan_directories)
    identifiers = tuple(identifiers)
    changed = parse_diff(diff)
    violations = []
    for path in files:
        if (path in changed and not is_plan_path(path, directories)
                and not is_generated(root, path, read_source)):
            violations.extend(diff_identifiers(path, changed[path], identifiers))
    return sorted(violations)


def check(root: Path, files: list[str], diff: Optional[str] = None,
          plan_directories: Iterable[str] = DEFAULT_PLAN_DIRECTORIES,
          added_only: bool = False, plan_families: Iterable[str] = ()) -> list[Violation]:
    """Discovers the plan identifiers among ``files`` and scans every other one.

    With ``diff`` — the change under review, as a unified diff — the lines it
    adds are also checked for the generic identifier shapes. ``plan_directories``
    are the directories whose documents define identifiers and are not scanned.

    ``added_only`` judges the plan identifiers, like the generic shapes, only on
    the lines ``diff`` adds instead of in every file, for a repository whose
    base branch already cites plan handles; ``plan_families`` are forwarded to
    ``discover_identifiers``. Both default to this repository's behaviour.

    Raises:
        ValueError: when ``added_only`` is given without ``diff``, a ledger has no
            ``proposal_ids`` column, or a family is not an upper-case word.
    """
    if added_only and diff is None:
        raise ValueError("judging only the added lines needs the change's diff")
    directories = tuple(plan_directories)
    plans = [p for p in files if is_plan_path(p, directories)]
    identifiers = discover_identifiers(root, plans, plan_families=plan_families)
    if added_only:
        return scan_added(root, diff, files, plan_directories=directories, identifiers=identifiers)
    violations = scan(root, [p for p in files if not is_plan_path(p, directories)], identifiers)
    if diff is not None:
        violations = sorted(violations + scan_added(root, diff, files, plan_directories=directories))
    return violations


def family_word(value: str) -> str:
    """Returns a ``--plan-family`` value unchanged, or raises the usage error argparse reports."""
    if FAMILY_WORD.fullmatch(value) is None:
        raise argparse.ArgumentTypeError(f"{value!r} is not an upper-case word such as PLAN")
    return value


def main(argv: Optional[list[str]] = None) -> int:
    """Runs the check and prints any violation; returns the exit code."""
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--root", default=".", help="repository checkout to scan")
    parser.add_argument("--diff", help="a unified diff of the change; the lines it adds are "
                        "also judged for generic identifier shapes")
    parser.add_argument("--plan-dir", action="append", metavar="DIR",
                        help="a plan directory whose documents define identifiers and are not "
                        "scanned (repeatable); overrides $" + PLAN_DIRECTORIES_VARIABLE
                        + ", which defaults to " + ", ".join(DEFAULT_PLAN_DIRECTORIES))
    parser.add_argument("--added-only", action="store_true",
                        help="judge the plan-document identifiers only on the lines --diff adds, "
                        "not in every listed file, for a repository whose base branch already "
                        "cites plan handles")
    parser.add_argument("--plan-family", action="append", metavar="FAMILY", type=family_word,
                        help="a plan-document family, an upper-case word such as PLAN, whose dated "
                        "handles and numbered items are flagged whether or not the document is in "
                        "this checkout (repeatable)")
    args = parser.parse_args(argv)
    if args.added_only and args.diff is None:
        parser.error("--added-only judges the lines a change adds, so it needs --diff")

    directories = plan_directories(",".join(args.plan_dir) if args.plan_dir else None)

    files = parse_file_list(sys.stdin.buffer.read())
    if not files:
        print("check-temporary-identifiers: no file list on standard input "
              "(pipe `git ls-files -z` into it)", file=sys.stderr)
        return 2

    try:
        diff = None
        if args.diff is not None:
            diff = Path(args.diff).read_text(encoding="utf-8", errors="replace")
        violations = check(Path(args.root), files, diff, directories,
                           args.added_only, args.plan_family or ())
    except (OSError, ValueError) as error:
        print(f"check-temporary-identifiers: could not run: {error}", file=sys.stderr)
        return 2

    if not violations:
        if args.added_only:
            print(f"No temporary identifiers on the lines {args.diff} adds.")
            return 0
        print("No plan-document identifiers found outside the plan directories.")
        if diff is not None:
            print(f"No generic temporary identifiers on the lines {args.diff} adds.")
        return 0

    for violation in violations:
        print(violation.describe())
    print()
    print(f"{len(violations)} temporary identifier(s) found. Identifiers defined by a plan "
          "document (its dated name, its numbered items, its proposal slugs) must not "
          "appear in code, workflows, tests or formal documentation: the plan is "
          "disposable and the reference goes dead with it. Describe the behavior itself.")
    print("The same holds for tracker task, job, run, workstream and memory ids, commit "
          "SHAs and timestamped round branch names: name a durable thing (a class, a "
          "module, a PR number) or look the current value up at run time. A genuine case "
          "is suppressed on its own line with 'temporary-identifier-ok: <reason>'.")
    return 1


if __name__ == "__main__":
    sys.exit(main())
