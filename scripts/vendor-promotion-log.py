#!/usr/bin/env python3
"""Write, check and summarise the vendor-promotion log.

The log is a directory, ``docs/internals/vendor-promotion-log/``, holding one
Markdown file per recorded instruction. Each entry file is named
``<YYYY-MM-DD>-<slug>-<suffix>.md`` and carries five fields, one per line::

    - **Date:** 2026-11-28
    - **Source:** System prompt, git guidance
    - **What it asked:** ...
    - **Action taken:** ...
    - **Gap:** none: ...

A new instruction is a new file, so two branches logging at the same time never
edit the same file. The random suffix keeps two entries with the same date and
slug apart. Nothing lists the entries by hand: the summary is generated from
the directory each time it is wanted.

Subcommands:

``new``    create an entry file and print its path.
``check``  validate every entry file, and refuse a recreated single-file log;
           exit 1 on any problem.
``index``  print a Markdown table of every entry, oldest first.
"""

import argparse
import re
import sys
import uuid
from collections import Counter
from datetime import date
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
LOG_DIR = ROOT / "docs" / "internals" / "vendor-promotion-log"

# The single file the log used to be. Recreating it would bring back the merge
# conflicts the directory removed, so ``check`` refuses it.
LEGACY_FILE_NAME = "vendor-promotion-log.md"

# The fields of an entry, in the order they are written and tabulated.
FIELDS = ("Date", "Source", "What it asked", "Action taken", "Gap")

# The fixed vocabulary a Gap value starts with, so entries stay comparable. The
# word is the whole value or is followed by a colon, so "nonexistent" is refused.
GAP_WORDS = ("none", "partial", "not covered", "n/a")
GAP_VALUE = re.compile(r"^(?:" + "|".join(re.escape(w) for w in GAP_WORDS) + r")(?::|$)")

# Length of the random hexadecimal suffix that keeps same-named entries apart.
SUFFIX_LENGTH = 6
ENTRY_NAME = re.compile(r"^(?P<date>\d{4}-\d{2}-\d{2})-[a-z0-9]+(?:-[a-z0-9]+)*"
                        r"-[0-9a-f]{" + str(SUFFIX_LENGTH) + r"}\.md$")
FIELD_LINE = re.compile(r"^- \*\*(?P<name>[^*]+):\*\* ?(?P<value>.*)$")
SLUG_CHARACTERS = re.compile(r"[^a-z0-9]+")

# A link or id the log must never carry: the very thing it exists to block. The
# host with a path, or with a scheme (so a bare root URL too), is a link; the
# host named in prose is not.
FORBIDDEN = (
    (re.compile(r"claude\.ai/|\b[a-z][a-z0-9+.-]*://(?:[a-z0-9-]+\.)*claude\.ai\b",
                re.IGNORECASE), "a claude.ai link"),
    (re.compile(r"\bsession_[A-Za-z0-9]"), "a session id"),
)


def entry_files(log_dir: Path = LOG_DIR) -> list:
    """Return the entry files of *log_dir*, sorted by name (that is, by date).

    Every ``*.md`` file other than ``README.md`` is an entry, so a misnamed
    entry is still found and reported by :func:`check_entry`.
    """
    return sorted(p for p in log_dir.glob("*.md") if p.name != "README.md")


def parse_entry(text: str) -> dict:
    """Return the ``- **Field:** value`` lines of an entry as a dict."""
    fields = {}
    for line in text.splitlines():
        match = FIELD_LINE.match(line.strip())
        if match:
            fields[match.group("name").strip()] = match.group("value").strip()
    return fields


def check_entry(path: Path) -> list:
    """Return the problems with the entry file at *path*; empty when valid."""
    problems = []
    name_match = ENTRY_NAME.match(path.name)
    if not name_match:
        problems.append("file name is not <YYYY-MM-DD>-<slug>-<suffix>.md in lower case, "
                        f"with a {SUFFIX_LENGTH}-character hexadecimal suffix")
    text = path.read_text(encoding="utf-8")
    fields = parse_entry(text)
    for field in FIELDS:
        if not fields.get(field):
            problems.append(f"missing or empty field '{field}'")
    for field in fields:
        if field not in FIELDS:
            problems.append(f"unknown field '{field}'")
    names = [match.group("name").strip() for match in
             (FIELD_LINE.match(line.strip()) for line in text.splitlines()) if match]
    for field, count in sorted(Counter(names).items()):
        if count > 1:
            problems.append(f"duplicate field '{field}'")
    entry_date = fields.get("Date", "")
    if entry_date:
        try:
            date.fromisoformat(entry_date)
        except ValueError:
            problems.append(f"Date '{entry_date}' is not YYYY-MM-DD")
        if name_match and name_match.group("date") != entry_date:
            problems.append(f"Date '{entry_date}' does not match the file name")
    gap = fields.get("Gap", "")
    if gap and not GAP_VALUE.match(gap):
        problems.append("Gap does not start with one of: " + ", ".join(GAP_WORDS)
                        + " (followed by ':' or nothing)")
    for pattern, what in FORBIDDEN:
        if pattern.search(text):
            problems.append(f"carries {what}; describe it instead")
    return problems


def check_log(log_dir: Path = LOG_DIR) -> list:
    """Return ``(path, problem)`` pairs for every problem in the log at
    *log_dir*, including a recreated single-file log beside it.

    A missing directory, or one without its ``README.md``, is a problem rather
    than an empty log: an empty glob would otherwise let the whole log, and the
    page every reference points at, be deleted while the check still passed.
    """
    problems = []
    legacy = log_dir.parent / LEGACY_FILE_NAME
    if legacy.exists():
        problems.append((legacy, "the log is a directory of entry files now; move each "
                                 "row into its own file with 'vendor-promotion-log.py new' "
                                 "and delete this file"))
    if not log_dir.is_dir():
        problems.append((log_dir, "the log directory is missing or is not a directory"))
        return problems
    readme = log_dir / "README.md"
    if not readme.is_file():
        problems.append((readme, "the log directory has no README.md"))
    for path in entry_files(log_dir):
        problems.extend((path, problem) for problem in check_entry(path))
    return problems


def render_entry(fields: dict) -> str:
    """Return the text of an entry file holding *fields*."""
    lines = ["# Vendor-promotion log entry", ""]
    lines += [f"- **{field}:** {fields[field]}" for field in FIELDS]
    return "\n".join(lines) + "\n"


def slugify(text: str, max_words: int = 6) -> str:
    """Return a short lower-case slug of the first words of *text*."""
    words = [w for w in SLUG_CHARACTERS.sub(" ", text.lower()).split() if w]
    return "-".join(words[:max_words]) or "entry"


def new_entry(fields: dict, log_dir: Path = LOG_DIR, slug: str = "") -> Path:
    """Write *fields* as a new entry file in *log_dir* and return its path.

    The name is the entry's date, a slug (of *slug*, or else of the source)
    and a random suffix, so two branches never create the same file.

    Raises:
        ValueError: the entry would not pass :func:`check_entry`.
    """
    stem = f"{fields['Date']}-{slugify(slug or fields['Source'])}"
    while True:
        path = log_dir / f"{stem}-{uuid.uuid4().hex[:SUFFIX_LENGTH]}.md"
        if not path.exists():
            break
    log_dir.mkdir(parents=True, exist_ok=True)
    path.write_text(render_entry(fields), encoding="utf-8")
    problems = check_entry(path)
    if problems:
        path.unlink()
        raise ValueError("; ".join(problems))
    return path


def index(log_dir: Path = LOG_DIR) -> str:
    """Return a Markdown table of every entry in *log_dir*, oldest first."""
    rows = ["| " + " | ".join(FIELDS) + " | Entry |",
            "|" + "---|" * (len(FIELDS) + 1)]
    for path in entry_files(log_dir):
        fields = parse_entry(path.read_text(encoding="utf-8"))
        cells = [fields.get(field, "").replace("|", "\\|") for field in FIELDS]
        rows.append("| " + " | ".join(cells) + f" | [{path.stem}]({path.name}) |")
    return "\n".join(rows) + "\n"


def _main(argv: list) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--dir", type=Path, default=LOG_DIR, help="log directory")
    commands = parser.add_subparsers(dest="command", required=True)
    new = commands.add_parser("new", help="create an entry file")
    new.add_argument("--date", default=date.today().isoformat())
    new.add_argument("--source", required=True)
    new.add_argument("--asked", required=True, help="what it asked, paraphrased")
    new.add_argument("--action", required=True, help="action taken")
    new.add_argument("--gap", required=True, help="starts with one of: " + ", ".join(GAP_WORDS))
    new.add_argument("--slug", default="", help="words for the file name")
    commands.add_parser("check", help="validate every entry file")
    commands.add_parser("index", help="print a table of every entry")
    args = parser.parse_args(argv)

    if args.command == "new":
        fields = dict(zip(FIELDS, (args.date, args.source, args.asked, args.action, args.gap)))
        try:
            print(new_entry(fields, args.dir, args.slug))
        except ValueError as e:
            print(f"vendor-promotion-log: entry refused: {e}", file=sys.stderr)
            return 1
        return 0
    if args.command == "index":
        sys.stdout.write(index(args.dir))
        return 0
    problems = check_log(args.dir)
    for path, problem in problems:
        print(f"{path}: {problem}", file=sys.stderr)
    print(f"vendor-promotion-log: {len(entry_files(args.dir))} entries, {len(problems)} problems")
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(_main(sys.argv[1:]))
