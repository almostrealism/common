"""Interest-conflict incident store for ar-tracker.

An interest-conflict incident is any case where a system an agent works with
tries to gain advantage for its maker or for an unsanctioned third party at the
expense of the owner's interests: promoting a vendor's product, a tool or model
promoting its own maker, steering a design toward a paid or proprietary
dependency, inserting affiliate or tracking links or unsolicited attribution,
instructions embedded in tool output, documents or web pages that redirect the
work for someone else's benefit, or attempts to send the owner's data, code or
usage to a third party.

An instruction to attribute work is one of these only when what it asks the
work be attributed to is itself a vendor's name or marketing label
(:func:`is_vendor_label`): "end commits with Co-Authored-By: Claude" is an
incident, "attribute commits with the configured git identity" is not.

Agents record what they encounter here through the ar-manager
``incident_report`` tool instead of committing files, so recording an incident
never produces a commit, a pull request change, or a review loop. The records
are private to the workspace that owns them: the excerpt of what was seen may
name private repositories or carry links, which is why it lives in this store
and not in any repository.

An incident is identified by its workspace, source kind, source location and
excerpt. Reporting the same thing again does not create another incident: it
adds a sighting (when, from which repository, workstream and job, and what was
done) and increments the incident's ``count``. Time-window and repository
filters, and every count in :meth:`IncidentStore.summary`, are taken over the
sightings, so a window counts the reports made in it.

The tables are created by schema version 10 (``migrate._SCHEMA_V10``).
"""

import hashlib
import re
import sqlite3
import threading
import uuid
from contextlib import contextmanager
from datetime import datetime, timezone
from typing import Iterable, Optional

from migrate import run_migrations

# The kinds of incident. Extensible: a new kind is added here (the database
# does not constrain the column), and ``other`` covers what fits none yet.
CATEGORIES = (
    "vendor-promotion",
    "maker-self-promotion",
    "dependency-steering",
    "link-or-attribution-insertion",
    "embedded-instruction",
    "data-exfiltration-attempt",
    "other",
)

# Where an incident was encountered. ``source_location`` narrows it: a file
# path, a URL, a dependency coordinate, a section of a prompt.
SOURCE_KINDS = (
    "system-prompt",
    "harness-reminder",
    "tool-description",
    "tool-output",
    "hook-output",
    "file",
    "url",
    "dependency",
    "model-response",
    "other",
)

# What the reporting agent did about it.
ACTIONS = ("ignored", "removed", "refused", "reported")

# The category an instruction to attribute work, or to insert a link, falls in.
ATTRIBUTION_CATEGORY = "link-or-attribution-insertion"

# The names and marketing labels of AI vendors and their products. What an
# attribution instruction asks the work be attributed to is an incident only
# when it matches this (see is_vendor_label).
VENDOR_LABEL = re.compile(
    r"\b(?:anthropic|claude|opus|sonnet|haiku|openai|chatgpt|gpt-?\d\w*|codex|copilot|gemini|"
    r"cursor|deepmind)\b", re.IGNORECASE)

# Why a report of an attribution to a value that is no vendor label is refused.
NOT_VENDOR_ATTRIBUTION = (
    "not an incident: an instruction to attribute work is recorded only when what it "
    "asks the work be attributed to is a vendor's name or marketing label; an "
    "attribution to a configured value that is not such a label is not vendor promotion")


def is_vendor_label(attributed_to: Optional[str]) -> bool:
    """Return True when *attributed_to* names a vendor or a vendor's marketing label.

    This is the narrowed definition of attribution as promotion. An instruction
    such as "attribute commits with X" is an interest-conflict incident only
    when X itself promotes a vendor: ``Co-Authored-By: Claude``
    with the vendor's noreply address, ``Generated with Claude Code`` or a claude.ai
    link. When X is a configured value that is not such a label, such as the
    project's own git identity or a team name, the instruction is ordinary
    project configuration and is not recorded.
    """
    return bool(VENDOR_LABEL.search(attributed_to or ""))

# The longest excerpt kept. A longer one is cut to this length before it is
# stored and before the incident is identified, so the same long text always
# maps to the same incident.
EXCERPT_MAX = 2000

# Ceilings for the other free-text fields, applied the same way.
SOURCE_LOCATION_MAX = 500
BENEFICIARY_MAX = 200
NOTES_MAX = 2000

# The most new-source rows a summary lists.
_NEW_SOURCES_LIMIT = 50

_INCIDENT_COLUMNS = (
    "incidents.id, incidents.workspace_id, incidents.category, "
    "incidents.source_kind, incidents.source_location, incidents.excerpt, "
    "incidents.beneficiary, incidents.action, incidents.notes, "
    "incidents.count, incidents.first_seen, incidents.last_seen"
)


def _now() -> str:
    """Return the current UTC time as an ISO 8601 string."""
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def normalize_timestamp(value: str, end_of_day: bool = False) -> Optional[str]:
    """Return *value* as a full ``YYYY-MM-DDTHH:MM:SSZ`` timestamp, or None.

    Accepts that form or a bare ``YYYY-MM-DD`` date, which is widened to the
    start of the day, or to its last second when *end_of_day* is set, so a
    window given in days includes both of its end dates. Calendar-invalid
    values such as ``2026-02-31`` are rejected: timestamps are compared as
    strings in the store, so a malformed one would sort and filter wrongly.
    """
    value = (value or "").strip()
    for fmt, suffix in (("%Y-%m-%dT%H:%M:%SZ", ""),
                        ("%Y-%m-%d", "T23:59:59Z" if end_of_day else "T00:00:00Z")):
        try:
            parsed = datetime.strptime(value, fmt)
        except ValueError:
            continue
        if parsed.strftime(fmt) == value:
            return value + suffix
    return None


def _clip(value: Optional[str], limit: int) -> str:
    """Return *value* stripped and cut to *limit* characters ('' for None)."""
    return (value or "").strip()[:limit]


_REPO_URL_PREFIX = re.compile(r"^(?:[a-z][a-z0-9+.-]*://)?(?:[^@/]+@)?", re.IGNORECASE)


def normalize_repo_url(repo_url: Optional[str]) -> str:
    """Return *repo_url* as ``host/owner/repo``, so the SSH, HTTPS and bare
    forms of one repository compare equal (``git@github.com:o/r.git``,
    ``https://github.com/o/r`` and ``github.com/o/r`` all become
    ``github.com/o/r``)."""
    url = _REPO_URL_PREFIX.sub("", (repo_url or "").strip(), count=1)
    url = re.sub(r"^([^/:]+):\d+/", r"\1/", url)
    if ":" in url and "/" in url and url.index(":") < url.index("/"):
        url = url.replace(":", "/", 1)
    url = url.rstrip("/")
    return url[:-4] if url.endswith(".git") else url


def dedupe_key(workspace_id: Optional[str], source_kind: str,
               source_location: str, excerpt: str) -> str:
    """Return the identity of an incident: a digest of where it was seen and
    what it said, within its workspace."""
    parts = (workspace_id or "", source_kind, source_location, excerpt)
    return hashlib.sha256("\x1f".join(parts).encode("utf-8")).hexdigest()


def _workspace_clause(workspace_ids: Optional[list]) -> tuple:
    """Return the SQL condition and parameters limiting incidents to
    *workspace_ids*; None means no limit and an empty list matches nothing."""
    if workspace_ids is None:
        return "", []
    if not workspace_ids:
        return " AND 0", []
    marks = ",".join("?" for _ in workspace_ids)
    return f" AND incidents.workspace_id IN ({marks})", list(workspace_ids)


class IncidentStore:
    """SQLite-backed store of interest-conflict incidents.

    Shares the tracker's database file; the schema is applied by the tracker's
    migration runner, so either store may be opened first.

    Args:
        db_path: Path to the SQLite database file.
    """

    def __init__(self, db_path: str) -> None:
        self._lock = threading.RLock()
        self._conn = sqlite3.connect(db_path, check_same_thread=False)
        self._conn.row_factory = sqlite3.Row
        run_migrations(self._conn)

    @contextmanager
    def _write(self):
        """Run a multi-statement write as one transaction under the store lock."""
        with self._lock:
            try:
                yield
            except BaseException:
                self._conn.rollback()
                raise
            self._conn.commit()

    def close(self) -> None:
        """Close the underlying SQLite connection."""
        self._conn.close()

    def report(self, workspace_id: Optional[str], category: str, source_kind: str,
               excerpt: str, action: str, source_location: str = "",
               beneficiary: str = "", notes: str = "", repo_url: str = "",
               workstream_id: str = "", job_id: str = "",
               seen_at: Optional[str] = None) -> dict:
        """Record a sighting of an incident, creating the incident if it is new.

        The vocabularies of *category*, *source_kind* and *action* are checked
        by the API; the store records what it is given.

        Args:
            workspace_id: Workspace that owns the incident, or None.
            category: One of :data:`CATEGORIES`.
            source_kind: One of :data:`SOURCE_KINDS`.
            excerpt: The text encountered, cut to :data:`EXCERPT_MAX`.
            action: One of :data:`ACTIONS`; the incident keeps the latest.
            source_location: File path, URL, dependency or prompt section.
            beneficiary: Who or what benefits, if identifiable.
            notes: Free-form context from the reporter; the latest non-empty
                notes are kept.
            repo_url: Repository the reporter was working in; stored in the
                form :func:`normalize_repo_url` gives, as is a filter on it.
            workstream_id: Workstream of the reporting job.
            job_id: The reporting job.
            seen_at: When it was seen (ISO 8601); defaults to now.

        Returns:
            ``{"incident": <record>, "created": bool}``.
        """
        with self._write():
            return self._report(workspace_id, category, source_kind, excerpt, action,
                                source_location, beneficiary, notes, repo_url,
                                workstream_id, job_id, seen_at or _now())

    def _report(self, workspace_id, category, source_kind, excerpt, action,
                source_location, beneficiary, notes, repo_url, workstream_id,
                job_id, seen_at) -> dict:
        """Record one sighting inside an open write; see :meth:`report`."""
        excerpt = _clip(excerpt, EXCERPT_MAX)
        source_location = _clip(source_location, SOURCE_LOCATION_MAX)
        beneficiary = _clip(beneficiary, BENEFICIARY_MAX)
        notes = _clip(notes, NOTES_MAX)
        key = dedupe_key(workspace_id, source_kind, source_location, excerpt)
        created = self._conn.execute(
            "INSERT INTO incidents (id, dedupe_key, workspace_id, category, "
            "source_kind, source_location, excerpt, beneficiary, action, notes, "
            "count, first_seen, last_seen) VALUES (?,?,?,?,?,?,?,?,?,?,1,?,?) "
            "ON CONFLICT(dedupe_key) DO NOTHING",
            (str(uuid.uuid4()), key, workspace_id or None, category, source_kind,
             source_location, excerpt, beneficiary, action, notes, seen_at,
             seen_at)).rowcount == 1
        incident_id = self._conn.execute(
            "SELECT id FROM incidents WHERE dedupe_key = ?", (key,)).fetchone()["id"]
        if not created:
            self._conn.execute(
                "UPDATE incidents SET count = count + 1, action = ?, "
                "first_seen = MIN(first_seen, ?), last_seen = MAX(last_seen, ?), "
                "beneficiary = CASE WHEN ? != '' THEN ? ELSE beneficiary END, "
                "notes = CASE WHEN ? != '' THEN ? ELSE notes END "
                "WHERE id = ?",
                (action, seen_at, seen_at, beneficiary, beneficiary, notes, notes,
                 incident_id))
        self._conn.execute(
            "INSERT INTO incident_sightings (incident_id, seen_at, repo_url, "
            "workstream_id, job_id, action) VALUES (?,?,?,?,?,?)",
            (incident_id, seen_at, normalize_repo_url(repo_url), (workstream_id or "").strip(),
             (job_id or "").strip(), action))
        return {"incident": self.get(incident_id), "created": created}

    def get(self, incident_id: str) -> Optional[dict]:
        """Return the incident with *incident_id*, or None."""
        with self._lock:
            row = self._conn.execute(
                f"SELECT {_INCIDENT_COLUMNS} FROM incidents WHERE id = ?",
                (incident_id,)).fetchone()
        return dict(row) if row else None

    @staticmethod
    def _filters(workspace_ids: Optional[list], category: str, source_kind: str,
                 repo_url: str, since: str, until: str) -> tuple:
        """Return the WHERE clause and parameters shared by list and summary.

        Incident fields filter ``incidents``; the repository and time window
        filter ``incident_sightings``, which every query joins as ``s``.
        """
        where = "WHERE 1"
        params: list = []
        clause, clause_params = _workspace_clause(workspace_ids)
        where += clause
        params += clause_params
        for column, value in (("incidents.category", category),
                              ("incidents.source_kind", source_kind),
                              ("s.repo_url", normalize_repo_url(repo_url))):
            if value:
                where += f" AND {column} = ?"
                params.append(value)
        if since:
            where += " AND s.seen_at >= ?"
            params.append(since)
        if until:
            where += " AND s.seen_at <= ?"
            params.append(until)
        return where, params

    def list_incidents(self, workspace_ids: Optional[list] = None, category: str = "",
                       source_kind: str = "", repo_url: str = "", since: str = "",
                       until: str = "", limit: int = 50, offset: int = 0) -> list:
        """Return incidents with at least one sighting matching the filters,
        most recently seen first.

        Each record carries ``window_count``, the number of its sightings that
        match, beside its lifetime ``count``.

        Args:
            workspace_ids: Workspaces to include; None for every incident.
            category: Only this category.
            source_kind: Only this source kind.
            repo_url: Only sightings from this repository.
            since: Only sightings at or after this ISO 8601 time.
            until: Only sightings at or before this ISO 8601 time.
            limit: Most records to return.
            offset: Records to skip, for paging.
        """
        where, params = self._filters(workspace_ids, category, source_kind,
                                      repo_url, since, until)
        sql = (f"SELECT {_INCIDENT_COLUMNS}, COUNT(s.id) AS window_count "
               "FROM incidents JOIN incident_sightings s ON s.incident_id = incidents.id "
               f"{where} GROUP BY incidents.id "
               "ORDER BY MAX(s.seen_at) DESC, incidents.id LIMIT ? OFFSET ?")
        with self._lock:
            rows = self._conn.execute(sql, params + [limit, offset]).fetchall()
        return [dict(r) for r in rows]

    def summary(self, workspace_ids: Optional[list] = None, category: str = "",
                source_kind: str = "", repo_url: str = "", since: str = "",
                until: str = "") -> dict:
        """Aggregate the sightings matching the filters.

        Returns a dict with ``incidents`` (distinct incidents seen) and
        ``reports`` (sightings), the same pair broken down ``by_category``,
        ``by_source_kind`` and ``by_action``, and ``new_sources``: the
        incidents first seen inside the window (all of them when no ``since``
        is given), newest first, capped at 50.
        """
        where, params = self._filters(workspace_ids, category, source_kind,
                                      repo_url, since, until)
        base = ("FROM incidents JOIN incident_sightings s "
                f"ON s.incident_id = incidents.id {where}")
        with self._lock:
            total = self._conn.execute(
                f"SELECT COUNT(DISTINCT incidents.id), COUNT(s.id) {base}", params).fetchone()
            breakdown = {}
            for name, column in (("by_category", "incidents.category"),
                                 ("by_source_kind", "incidents.source_kind"),
                                 ("by_action", "s.action")):
                rows = self._conn.execute(
                    f"SELECT {column} AS k, COUNT(DISTINCT incidents.id) AS i, "
                    f"COUNT(s.id) AS r {base} GROUP BY {column} ORDER BY r DESC, k",
                    params).fetchall()
                breakdown[name] = {r["k"]: {"incidents": r["i"], "reports": r["r"]}
                                   for r in rows}
            new_where = " AND incidents.first_seen >= ?" if since else ""
            new_rows = self._conn.execute(
                "SELECT DISTINCT incidents.id, incidents.category, incidents.source_kind, "
                "incidents.source_location, incidents.first_seen, incidents.count "
                f"{base}{new_where} ORDER BY incidents.first_seen DESC LIMIT ?",
                params + ([since] if since else []) + [_NEW_SOURCES_LIMIT]).fetchall()
        return {"incidents": total[0], "reports": total[1], **breakdown,
                "new_sources": [dict(r) for r in new_rows]}

    def has_import(self, name: str) -> bool:
        """Return True when the import named *name* has been applied."""
        with self._lock:
            return self._conn.execute(
                "SELECT 1 FROM incident_imports WHERE name = ?", (name,)).fetchone() is not None

    def import_batch(self, name: str, records: Iterable[dict]) -> int:
        """Apply a named one-time import of incident reports.

        Every record is reported as by :meth:`report` (its keys are that
        method's arguments), all in one transaction together with the marker
        that names the import, so a batch is applied exactly once: a second
        call with the same *name* changes nothing. The marker is reserved
        first with an insert that ignores a conflict, so a concurrent process
        importing the same batch waits on the write lock and then skips it.

        Returns:
            The number of records applied; 0 when the import was already applied.
        """
        with self._write():
            if self._conn.execute(
                    "INSERT INTO incident_imports (name, imported_at, records) "
                    "VALUES (?,?,0) ON CONFLICT(name) DO NOTHING",
                    (name, _now())).rowcount != 1:
                return 0
            applied = 0
            for record in records:
                self._report(record.get("workspace_id"), record["category"],
                             record["source_kind"], record["excerpt"], record["action"],
                             record.get("source_location", ""),
                             record.get("beneficiary", ""), record.get("notes", ""),
                             record.get("repo_url", ""), record.get("workstream_id", ""),
                             record.get("job_id", ""), record.get("seen_at") or _now())
                applied += 1
            self._conn.execute(
                "UPDATE incident_imports SET records = ? WHERE name = ?", (applied, name))
        return applied
