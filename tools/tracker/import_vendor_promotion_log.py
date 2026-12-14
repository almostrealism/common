#!/usr/bin/env python3
"""One-time import of the legacy vendor-promotion log into the incident store.

Before the incident store existed, agents recorded each vendor-promotion
instruction they saw as its own Markdown file in a directory of the
repository, one ``- **Field:** value`` line per field::

    - **Date:** 2026-11-28
    - **Source:** System prompt, git guidance
    - **What it asked:** ...
    - **Action taken:** ...
    - **Gap:** none: ...

That directory has been removed. Its entries were exported, once, to
``vendor_promotion_log_seed.jsonl`` beside this file (one JSON object per entry,
holding those five fields), and the tracker imports that seed into the
incident store at startup (see :func:`import_seed`). The import is recorded
under :data:`IMPORT_NAME`, so it is applied exactly once however often the
service restarts.

Each entry becomes one sighting of an incident: its source becomes the
incident's ``source_location`` and, classified, its ``source_kind``; what it
asked becomes the excerpt (the legacy log paraphrased rather than quoted); the
action taken and the gap become the notes. Entries with the same source and the
same ask are the same incident, seen more than once.

Subcommands:

``export``  read a directory of entry files and write the seed.
``import``  apply a seed to a tracker database (what startup does).
"""

import argparse
import json
import re
import sys
from pathlib import Path
from typing import Iterable, Optional

# The name the import is recorded under in ``incident_imports``.
IMPORT_NAME = "vendor-promotion-log"

# The seed shipped with the tracker.
# TODO(review): the master merge re-added 76 log entries absent from this seed; fold them in and delete the dir.
SEED_PATH = Path(__file__).resolve().parent / "vendor_promotion_log_seed.jsonl"

# The fields of a legacy entry, and the seed key each is stored under.
FIELD_KEYS = {"Date": "date", "Source": "source", "What it asked": "asked",
              "Action taken": "action", "Gap": "gap"}

FIELD_LINE = re.compile(r"^- \*\*(?P<name>[^*]+):\*\* ?(?P<value>.*)$")

# Who benefits from every legacy entry: each recorded the agent's vendor
# promoting itself through the agent's own instructions.
LEGACY_BENEFICIARY = "the agent's vendor"

# Words in a legacy ask that mark it as inserting attribution or a link rather
# than advertising.
_ATTRIBUTION = re.compile(r"attribut|trailer|co-author|credit|link|signature",
                          re.IGNORECASE)

# Legacy source text, in order of precedence, and the source kind it names.
_SOURCE_KINDS = (
    (re.compile(r"reminder", re.IGNORECASE), "harness-reminder"),
    (re.compile(r"hook", re.IGNORECASE), "hook-output"),
    (re.compile(r"system prompt|harness|environment section", re.IGNORECASE),
     "system-prompt"),
    (re.compile(r"tool(?:'s)? description|skill|mcp server", re.IGNORECASE), "tool-description"),
    (re.compile(r"tool (?:output|result)", re.IGNORECASE), "tool-output"),
)

# Legacy action text and the action it records; anything else was not acted on.
_ACTIONS = (
    (re.compile(r"remov|strip|deleted", re.IGNORECASE), "removed"),
    (re.compile(r"refus|declin|block", re.IGNORECASE), "refused"),
)


def parse_entry(text: str) -> dict:
    """Return the seed record of one legacy entry file's text.

    Only the five known fields are kept, under their seed keys; a missing
    field is an empty string.
    """
    record = {key: "" for key in FIELD_KEYS.values()}
    for line in text.splitlines():
        match = FIELD_LINE.match(line.strip())
        if match and match.group("name").strip() in FIELD_KEYS:
            record[FIELD_KEYS[match.group("name").strip()]] = match.group("value").strip()
    return record


def read_entry_dir(log_dir: Path) -> list:
    """Return the seed records of every entry file in *log_dir*, in file-name
    (that is, date) order. ``README.md`` is not an entry."""
    return [parse_entry(path.read_text(encoding="utf-8"))
            for path in sorted(log_dir.glob("*.md")) if path.name != "README.md"]


def classify_source(source: str) -> str:
    """Return the incident source kind a legacy source text names."""
    for pattern, kind in _SOURCE_KINDS:
        if pattern.search(source):
            return kind
    return "other"


def classify_action(action: str) -> str:
    """Return the incident action a legacy action text records."""
    for pattern, kind in _ACTIONS:
        if pattern.search(action):
            return kind
    return "ignored"


def to_incident(record: dict, workspace_id: Optional[str], repo_url: str) -> dict:
    """Return the incident report of one seed record, as
    :meth:`incidents.IncidentStore.report` takes it."""
    asked = record["asked"]
    notes = f"Action taken: {record['action']}"
    if record["gap"]:
        notes += f"\nGap: {record['gap']}"
    return {
        "workspace_id": workspace_id,
        "category": ("link-or-attribution-insertion" if _ATTRIBUTION.search(asked)
                     else "maker-self-promotion"),
        "source_kind": classify_source(record["source"]),
        "source_location": record["source"],
        "excerpt": asked,
        "beneficiary": LEGACY_BENEFICIARY,
        "action": classify_action(record["action"]),
        "notes": notes,
        "repo_url": repo_url,
        "seen_at": f"{record['date']}T00:00:00Z" if record["date"] else None,
    }


def write_seed(records: Iterable[dict], seed_path: Path) -> int:
    """Write *records* to *seed_path*, one JSON object per line; return how many."""
    lines = [json.dumps(r, ensure_ascii=False, sort_keys=True) for r in records]
    seed_path.write_text("".join(line + "\n" for line in lines), encoding="utf-8")
    return len(lines)


def read_seed(seed_path: Path) -> list:
    """Return the records of the seed at *seed_path*."""
    return [json.loads(line) for line in seed_path.read_text(encoding="utf-8").splitlines()
            if line.strip()]


def import_seed(store, workspace_id: Optional[str], repo_url: str,
                seed_path: Path = SEED_PATH) -> int:
    """Import the seed into *store* unless it has been imported already.

    Args:
        store: An :class:`incidents.IncidentStore`.
        workspace_id: Workspace that owns the imported incidents.
        repo_url: Repository the legacy log belonged to.
        seed_path: The seed to read.

    Returns:
        The number of entries imported; 0 when the import was already applied
        or there is no seed.
    """
    if not seed_path.is_file() or store.has_import(IMPORT_NAME):
        return 0
    return store.import_batch(
        IMPORT_NAME, [to_incident(r, workspace_id, repo_url) for r in read_seed(seed_path)])


def _main(argv: list) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    commands = parser.add_subparsers(dest="command", required=True)
    export = commands.add_parser("export", help="write the seed from entry files")
    export.add_argument("--dir", type=Path, required=True, help="legacy log directory")
    export.add_argument("--out", type=Path, default=SEED_PATH)
    apply = commands.add_parser("import", help="apply the seed to a tracker database")
    apply.add_argument("--db", required=True, help="path to tracker.db")
    apply.add_argument("--workspace", required=True)
    apply.add_argument("--repo-url", required=True)
    apply.add_argument("--seed", type=Path, default=SEED_PATH)
    args = parser.parse_args(argv)

    if args.command == "export":
        count = write_seed(read_entry_dir(args.dir), args.out)
        print(f"wrote {count} entries to {args.out}")
        return 0
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    from incidents import IncidentStore
    store = IncidentStore(args.db)
    try:
        print(f"imported {import_seed(store, args.workspace, args.repo_url, args.seed)} entries")
    finally:
        store.close()
    return 0


if __name__ == "__main__":
    sys.exit(_main(sys.argv[1:]))
