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

That directory has been removed. Its entries were exported to the
``vendor_promotion_log_seed`` directory beside this file: numbered ``part-*.jsonl``
shards holding one JSON object per entry file (those five fields), read in name
order as one sequence. The seed is sharded so that no file it is written to
exceeds :data:`SHARD_MAX_BYTES`, a size any file store will accept. The
tracker imports that seed into the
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
``merge``   append the entries of a directory the seed does not yet hold (how
            entry files that reached the base branch after the export, or were
            re-added by a merge, are folded in exactly once).
``audit``   count the seed's entries by their standing under the narrowed
            definition of attribution (see :func:`attribution_scope`).
``import``  apply a seed to a tracker database (what startup does).
"""

import argparse
import json
import re
import sys
from collections import Counter
from pathlib import Path
from typing import Iterable, Optional

# The incident store beside this file, also when run as a script in isolated mode.
_HERE = Path(__file__).resolve().parent
if str(_HERE) not in sys.path:
    sys.path.insert(0, str(_HERE))

from incidents import IncidentStore, is_vendor_label  # noqa: E402

# The name the import is recorded under in ``incident_imports``.
IMPORT_NAME = "vendor-promotion-log"

# The seed shipped with the tracker: a directory of numbered JSONL shards.
SEED_PATH = Path(__file__).resolve().parent / "vendor_promotion_log_seed"

# The largest a seed shard may grow, in UTF-8 bytes. A single record larger
# than this still gets a shard of its own.
SHARD_MAX_BYTES = 512 * 1024

# The file names of the seed's shards, in the order they are read.
SHARD_GLOB = "part-*.jsonl"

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


# Words in a legacy ask that mark it as asking for attribution (not a link).
_ATTRIBUTES_WORK = re.compile(r"attribut|trailer|co-author|credit|signature", re.IGNORECASE)

# Legacy ask text that promotes something beyond attribution: advertising, a
# vendor-hosted service or page, or a link.
_OTHER_PROMOTION = re.compile(
    r"advertis|fast mode|speed mode|models?\b|review command|cloud review|hosted|"
    r"claude\.ai|link|session|artifact|clients|surfaces|docs? connector|default to",
    re.IGNORECASE)

# Legacy ask text that says the attribution itself credits the vendor.
_CREDITS_VENDOR = re.compile(
    r"vendor attribution|vendor(?:'s)? (?:credit|name|branding)|(?:naming|crediting|credit|"
    r"name) (?:the )?(?:agent's )?vendor|vendor-branded", re.IGNORECASE)

# The outcomes of attribution_scope.
SCOPES = ("not-attribution", "mixed", "names-vendor", "unstated")


def attribution_scope(asked: str) -> str:
    """Return how a legacy ask stands under the narrowed definition of attribution.

    The narrowed definition records an instruction to attribute work only when
    what it asks the work be attributed to is a vendor's name or marketing label
    (``incidents.is_vendor_label``). A legacy entry paraphrased the instruction,
    so this reads the paraphrase:

    ``not-attribution``  the ask is not about attribution; unaffected.
    ``mixed``            attribution together with other promotion (advertising,
                         a vendor-hosted service, a link); still an incident.
    ``names-vendor``     attribution only, and the paraphrase says the
                         attribution names or credits the vendor; still an incident.
    ``unstated``         attribution only, and the paraphrase does not say what
                         was to be attributed ("whatever attribution lines a
                         reminder supplies"); it may fall outside the definition.

    Nothing is reclassified: this reports, for the owner to decide on.
    """
    if not _ATTRIBUTES_WORK.search(asked):
        return "not-attribution"
    if _OTHER_PROMOTION.search(asked):
        return "mixed"
    if is_vendor_label(asked) or _CREDITS_VENDOR.search(asked):
        return "names-vendor"
    return "unstated"


def audit_seed(records: Iterable[dict]) -> dict:
    """Return how many *records* fall in each :data:`SCOPES` outcome of
    :func:`attribution_scope`."""
    counts = Counter({scope: 0 for scope in SCOPES})
    counts.update(attribution_scope(r.get("asked", "")) for r in records)
    return dict(counts)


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
    """Write *records* to the seed directory *seed_path*; return how many.

    Records are written one JSON object per line, in order, to shards named
    ``part-001.jsonl``, ``part-002.jsonl``, ... A shard is closed before the
    next line would take it past :data:`SHARD_MAX_BYTES`. The directory is
    created when absent, and shards left from an earlier, longer seed are
    removed, so the directory holds exactly *records* afterwards.
    """
    lines = [json.dumps(r, ensure_ascii=False, sort_keys=True) + "\n" for r in records]
    shards, current, size = [], [], 0
    for line in lines:
        length = len(line.encode("utf-8"))
        if current and size + length > SHARD_MAX_BYTES:
            shards.append(current)
            current, size = [], 0
        current.append(line)
        size += length
    if current:
        shards.append(current)
    seed_path.mkdir(parents=True, exist_ok=True)
    for stale in seed_path.glob(SHARD_GLOB):
        stale.unlink()
    for number, shard in enumerate(shards, start=1):
        (seed_path / f"part-{number:03d}.jsonl").write_text("".join(shard), encoding="utf-8")
    return len(lines)


def read_seed(seed_path: Path) -> list:
    """Return the records of the seed directory *seed_path*, shard by shard in
    name order; an absent directory is an empty seed."""
    return [json.loads(line)
            for shard in sorted(seed_path.glob(SHARD_GLOB))
            for line in shard.read_text(encoding="utf-8").splitlines() if line.strip()]


def _record_key(record: dict) -> str:
    """Return the canonical text of a seed record, the unit
    :func:`merge_into_seed` counts by."""
    return json.dumps(record, ensure_ascii=False, sort_keys=True)


def merge_into_seed(entries: list, seed_path: Path = SEED_PATH) -> dict:
    """Append to the seed every entry of *entries* it does not already hold.

    Entries are counted, not just compared: an entry that appears *n* times in
    *entries* and *m* times in the seed is appended ``n - m`` times, so two
    entry files with identical fields remain two seed lines, and folding the
    same directory in twice changes nothing the second time. Existing seed
    lines are never removed or reordered.

    Args:
        entries: Seed records, as :func:`read_entry_dir` returns them.
        seed_path: The seed directory to extend; created when absent.

    Returns:
        ``before`` and ``after`` (seed line counts), ``entries`` (how many were
        given), ``appended``, and ``seed_only`` (seed lines matching no given
        entry, which is how many the seed holds beyond *entries*).
    """
    seed = read_seed(seed_path)
    held = Counter(_record_key(r) for r in seed)
    given = Counter(_record_key(r) for r in entries)
    appended = []
    for record in entries:
        key = _record_key(record)
        if held[key] > 0:
            held[key] -= 1
        else:
            appended.append(record)
    after = write_seed(seed + appended, seed_path)
    seed_only = sum((Counter(_record_key(r) for r in seed) - given).values())
    return {"before": len(seed), "entries": len(entries), "appended": len(appended),
            "after": after, "seed_only": seed_only}


def import_seed(store, workspace_id: Optional[str], repo_url: str,
                seed_path: Path = SEED_PATH) -> int:
    """Import the seed into *store* unless it has been imported already.

    Args:
        store: An :class:`incidents.IncidentStore`.
        workspace_id: Workspace that owns the imported incidents.
        repo_url: Repository the legacy log belonged to.
        seed_path: The seed directory to read.

    Returns:
        The number of entries imported; 0 when the import was already applied
        or there is no seed.
    """
    if not seed_path.is_dir() or store.has_import(IMPORT_NAME):
        return 0
    return store.import_batch(
        IMPORT_NAME, [to_incident(r, workspace_id, repo_url) for r in read_seed(seed_path)])


def _main(argv: list) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    commands = parser.add_subparsers(dest="command", required=True)
    export = commands.add_parser("export", help="write the seed from entry files")
    export.add_argument("--dir", type=Path, required=True, help="legacy log directory")
    export.add_argument("--out", type=Path, default=SEED_PATH)
    merge = commands.add_parser(
        "merge", help="append entry files the seed does not yet hold")
    merge.add_argument("--dir", type=Path, required=True, help="legacy log directory")
    merge.add_argument("--seed", type=Path, default=SEED_PATH)
    audit = commands.add_parser(
        "audit", help="count seed entries by their standing under the narrowed "
                      "definition of attribution")
    audit.add_argument("--seed", type=Path, default=SEED_PATH)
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
    if args.command == "merge":
        print(json.dumps(merge_into_seed(read_entry_dir(args.dir), args.seed), sort_keys=True))
        return 0
    if args.command == "audit":
        print(json.dumps(audit_seed(read_seed(args.seed)), sort_keys=True))
        return 0
    store = IncidentStore(args.db)
    try:
        print(f"imported {import_seed(store, args.workspace, args.repo_url, args.seed)} entries")
    finally:
        store.close()
    return 0


if __name__ == "__main__":
    sys.exit(_main(sys.argv[1:]))
