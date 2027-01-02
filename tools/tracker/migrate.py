"""Schema migration runner for ar-tracker.

Applies numbered SQL migration files in sequence, tracking the current
schema version in a schema_version table.
"""

import sqlite3
from pathlib import Path


_SCHEMA_V1 = """
CREATE TABLE IF NOT EXISTS schema_version (
    version INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS projects (
    id         TEXT PRIMARY KEY,
    name       TEXT NOT NULL,
    created_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS releases (
    id         TEXT PRIMARY KEY,
    name       TEXT NOT NULL,
    project_id TEXT REFERENCES projects(id) ON DELETE SET NULL,
    created_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS tasks (
    id             TEXT PRIMARY KEY,
    title          TEXT NOT NULL,
    description    TEXT,
    status         TEXT NOT NULL DEFAULT 'open',
    project_id     TEXT REFERENCES projects(id) ON DELETE SET NULL,
    release_id     TEXT REFERENCES releases(id) ON DELETE SET NULL,
    workstream_id  TEXT,
    created_at     TEXT NOT NULL,
    updated_at     TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_tasks_project    ON tasks(project_id);
CREATE INDEX IF NOT EXISTS idx_tasks_release    ON tasks(release_id);
CREATE INDEX IF NOT EXISTS idx_tasks_workstream ON tasks(workstream_id);
CREATE INDEX IF NOT EXISTS idx_tasks_status     ON tasks(status);

CREATE VIRTUAL TABLE IF NOT EXISTS tasks_fts USING fts5(
    title,
    description,
    content=tasks,
    content_rowid=rowid
);

CREATE TRIGGER IF NOT EXISTS tasks_ai AFTER INSERT ON tasks BEGIN
    INSERT INTO tasks_fts(rowid, title, description)
    VALUES (new.rowid, new.title, new.description);
END;

CREATE TRIGGER IF NOT EXISTS tasks_ad AFTER DELETE ON tasks BEGIN
    INSERT INTO tasks_fts(tasks_fts, rowid, title, description)
    VALUES ('delete', old.rowid, old.title, old.description);
END;

CREATE TRIGGER IF NOT EXISTS tasks_au AFTER UPDATE ON tasks BEGIN
    INSERT INTO tasks_fts(tasks_fts, rowid, title, description)
    VALUES ('delete', old.rowid, old.title, old.description);
    INSERT INTO tasks_fts(rowid, title, description)
    VALUES (new.rowid, new.title, new.description);
END;
"""


# v2: add a signed integer priority column to tasks.
# Range -2..2 (Lowest..Highest), default 0 (Medium). The CHECK constraint
# is enforced at the database level so corrupt values cannot be written
# even if API validation is bypassed.
_SCHEMA_V2 = """
ALTER TABLE tasks ADD COLUMN priority INTEGER NOT NULL DEFAULT 0
    CHECK (priority BETWEEN -2 AND 2);

CREATE INDEX IF NOT EXISTS idx_tasks_priority ON tasks(priority);
"""


# v3: readiness, provenance and dependencies, for agents that pick up work.
#
# stage   - 'backlog' (default: not to be picked up), 'ready' (may be claimed
#           by a planning agent), or 'declined' (its plan was rejected; kept
#           out of the queue until a person returns it to 'ready').
# source  - who created the task: 'person' (default, and every task that
#           existed before v3), or 'goals:<document>' for a task derived from
#           goal documents by an agent. Agents may only edit 'goals:' tasks.
#           The CHECK is the data-integrity backstop the API validation mirrors,
#           so a direct TrackerStore caller cannot persist a value outside the
#           provenance model. GLOB, unlike LIKE, is case-sensitive, so
#           'GOALS:x' is refused just as the API refuses it. The API strips the
#           value and requires a non-empty document after the prefix, so a
#           whitespace-only name ('goals: ', 'goals:\t') is rejected there;
#           the pattern below mirrors that by requiring at least one
#           non-whitespace character after 'goals:', which also rejects a bare
#           'goals:'.
# task_blockers - a task is blocked while any task it names here is open. A
#           task may not block itself (it could never become claimable); the
#           CHECK mirrors the API's refusal for direct TrackerStore callers.
_SCHEMA_V3 = """
ALTER TABLE tasks ADD COLUMN stage TEXT NOT NULL DEFAULT 'backlog'
    CHECK (stage IN ('backlog', 'ready', 'declined'));

ALTER TABLE tasks ADD COLUMN source TEXT NOT NULL DEFAULT 'person'
    CHECK (source = 'person' OR source GLOB
        ('goals:*[^ ' || char(9) || char(10) || char(11) || char(12) || char(13) || ']*'));

CREATE INDEX IF NOT EXISTS idx_tasks_stage ON tasks(stage);

CREATE TABLE IF NOT EXISTS task_blockers (
    task_id    TEXT NOT NULL REFERENCES tasks(id) ON DELETE CASCADE,
    blocker_id TEXT NOT NULL REFERENCES tasks(id) ON DELETE CASCADE,
    PRIMARY KEY (task_id, blocker_id),
    CHECK (task_id != blocker_id)
);

CREATE INDEX IF NOT EXISTS idx_task_blockers_blocker ON task_blockers(blocker_id);
"""


# v4: admit a second agent provenance alongside goal decomposition.
#
# source  - gains a 'follow-up:<...>' form for a task a coding agent filed while
#           working a branch (a valid review point out of scope for the branch).
#           It is distinct from 'goals:<document>' so the two provenances can
#           never be confused, and like it requires at least one non-whitespace
#           character after the prefix (GLOB, so a bare 'follow-up:' and a
#           case variant are refused, mirroring the API). SQLite cannot alter a
#           CHECK in place, so the tasks table is rebuilt with the widened
#           constraint; every column, index and trigger is reproduced exactly
#           as the v1-v3 scripts left it, and rowids are carried across so the
#           external-content tasks_fts index stays valid without a rebuild. The
#           caller disables foreign keys around this migration (see
#           run_migrations) so dropping the old tasks table does not cascade the
#           implicit DELETE into task_blockers.
_SCHEMA_V4 = """
CREATE TABLE tasks_v4 (
    id             TEXT PRIMARY KEY,
    title          TEXT NOT NULL,
    description    TEXT,
    status         TEXT NOT NULL DEFAULT 'open',
    project_id     TEXT REFERENCES projects(id) ON DELETE SET NULL,
    release_id     TEXT REFERENCES releases(id) ON DELETE SET NULL,
    workstream_id  TEXT,
    created_at     TEXT NOT NULL,
    updated_at     TEXT NOT NULL,
    priority       INTEGER NOT NULL DEFAULT 0 CHECK (priority BETWEEN -2 AND 2),
    stage          TEXT NOT NULL DEFAULT 'backlog'
        CHECK (stage IN ('backlog', 'ready', 'declined')),
    source         TEXT NOT NULL DEFAULT 'person' CHECK (
        source = 'person'
        OR source GLOB
            ('goals:*[^ ' || char(9) || char(10) || char(11) || char(12) || char(13) || ']*')
        OR source GLOB
            ('follow-up:*[^ ' || char(9) || char(10) || char(11) || char(12) || char(13) || ']*')
    )
);

INSERT INTO tasks_v4
    (rowid, id, title, description, status, project_id, release_id,
     workstream_id, created_at, updated_at, priority, stage, source)
SELECT rowid, id, title, description, status, project_id, release_id,
       workstream_id, created_at, updated_at, priority, stage, source
FROM tasks;

DROP TABLE tasks;
ALTER TABLE tasks_v4 RENAME TO tasks;

CREATE INDEX IF NOT EXISTS idx_tasks_project    ON tasks(project_id);
CREATE INDEX IF NOT EXISTS idx_tasks_release    ON tasks(release_id);
CREATE INDEX IF NOT EXISTS idx_tasks_workstream ON tasks(workstream_id);
CREATE INDEX IF NOT EXISTS idx_tasks_status     ON tasks(status);
CREATE INDEX IF NOT EXISTS idx_tasks_priority   ON tasks(priority);
CREATE INDEX IF NOT EXISTS idx_tasks_stage      ON tasks(stage);

CREATE TRIGGER IF NOT EXISTS tasks_ai AFTER INSERT ON tasks BEGIN
    INSERT INTO tasks_fts(rowid, title, description)
    VALUES (new.rowid, new.title, new.description);
END;

CREATE TRIGGER IF NOT EXISTS tasks_ad AFTER DELETE ON tasks BEGIN
    INSERT INTO tasks_fts(tasks_fts, rowid, title, description)
    VALUES ('delete', old.rowid, old.title, old.description);
END;

CREATE TRIGGER IF NOT EXISTS tasks_au AFTER UPDATE ON tasks BEGIN
    INSERT INTO tasks_fts(tasks_fts, rowid, title, description)
    VALUES ('delete', old.rowid, old.title, old.description);
    INSERT INTO tasks_fts(rowid, title, description)
    VALUES (new.rowid, new.title, new.description);
END;
"""


# v5: give each project an owning workspace.
#
# projects.workspace_id - the workspace whose agents may read and work on the
#           project's releases and tasks. A task or release belongs to the
#           workspace of its project; nothing else in the tracker carries a
#           workspace. NULL (every project that existed before v5) means no
#           workspace owns the project yet, so it is visible only to callers
#           that are not limited to a workspace. A person assigns it.
_SCHEMA_V5 = """
ALTER TABLE projects ADD COLUMN workspace_id TEXT;

CREATE INDEX IF NOT EXISTS idx_projects_workspace ON projects(workspace_id);
"""


# v6: artifacts attached to a task.
#
# task_artifacts - an additive, immutable record attached to a task, so work on
#           a task can be annotated without editing the task itself. This is
#           what lets any caller whose workspace owns a task leave a note on it
#           (the MCP layer permits adding an artifact more widely than editing a
#           task, since an artifact does not change the task's fields).
#
# artifact_type - what the artifact is: 'comment' (free text), 'reference' (a
#           pointer to something else — another tracker task, a repo path, or a
#           URL, carried in content), or 'memory' (the id of a memory in the
#           memory database, carried in content). The CHECK is the data-integrity
#           backstop the API validation mirrors; a new type is admitted by a
#           later migration that rebuilds the constraint, as v4 widened source.
# content   - the artifact's payload: the comment body, the reference target, or
#           the memory id. Always non-empty.
# author    - who added the artifact, taken from the caller's token by the MCP
#           layer: 'person' for a person, or '<workstream>/<job>' for an agent
#           job. Free-form like a task's workstream_id, so it carries no CHECK.
# A task's artifacts are removed with it (ON DELETE CASCADE), the same way its
# blockers are.
_SCHEMA_V6 = """
CREATE TABLE IF NOT EXISTS task_artifacts (
    id            TEXT PRIMARY KEY,
    task_id       TEXT NOT NULL REFERENCES tasks(id) ON DELETE CASCADE,
    artifact_type TEXT NOT NULL
        CHECK (artifact_type IN ('comment', 'reference', 'memory')),
    content       TEXT NOT NULL,
    author        TEXT NOT NULL,
    created_at    TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_task_artifacts_task ON task_artifacts(task_id);
"""


# v7: at most one open, ready task linked to each workstream.
#
# Close-out (store._AWAITING_CLOSE_OUT) closes every open, ready task linked to a
# workstream when that workstream's pull request merges, so a second such task
# would be closed as done without being built. The store refuses every write
# that would create one (store.ReadySlotTaken); this partial unique index is the
# backstop for a race or a code path that bypasses that check. Its WHERE clause
# is the _AWAITING_CLOSE_OUT condition. Existing violations are reported by
# ready_slot_violations before the index is created, and fail the migration
# rather than being fixed automatically: which task keeps the slot is a decision
# for a person.
_SCHEMA_V7 = """
CREATE UNIQUE INDEX IF NOT EXISTS idx_tasks_one_ready_per_workstream
    ON tasks(workstream_id)
    WHERE status = 'open' AND stage = 'ready' AND workstream_id IS NOT NULL;
"""


# v8: a permanent record that a task has been closed.
#
# first_closed_at - when the task was first closed, or NULL if it never has
#           been. Every store write that can close a task sets it in the same
#           transaction (store.TrackerStore._record_first_closures): creating a
#           closed task, an update, a bulk import and close-out. It is not set
#           by a trigger, because a trigger that writes back to tasks would run
#           ahead of the tasks_fts triggers and corrupt that index. Once set it
#           cannot be changed or cleared: no task endpoint writes it, bulk
#           import only keeps an exported value in the INSERT of a task the
#           import creates, and the trigger below refuses any other update of
#           it. An update may only stamp a NULL with the closed task's own
#           updated_at, so a direct write cannot seed a fabricated closure on
#           a task that was never closed. Reopening a task
#           leaves it set, so an open task with this column set was reopened,
#           and no caller can delete that evidence the way it can edit a
#           description or delete an artifact. A closed task that existed
#           before v8 is backfilled with its updated_at, the best closure time
#           the schema kept; an open task closed and reopened before v8 left no
#           trace and stays NULL. A later migration that rebuilds the tasks
#           table (as v4 did) must recreate the trigger.
_SCHEMA_V8 = """
ALTER TABLE tasks ADD COLUMN first_closed_at TEXT;

UPDATE tasks SET first_closed_at = updated_at WHERE status = 'closed';

CREATE TRIGGER IF NOT EXISTS tasks_first_closed_immutable
BEFORE UPDATE OF first_closed_at ON tasks
WHEN new.first_closed_at IS NOT old.first_closed_at
    AND (old.first_closed_at IS NOT NULL
         OR new.status IS NOT 'closed'
         OR new.first_closed_at IS NOT new.updated_at) BEGIN
    SELECT RAISE(ABORT, 'first_closed_at is set only by closing a task, and never changed');
END;
"""


# v9: a revision number on each task, for conditional updates.
#
# revision - how many times the task has been updated, starting at 0. Every
#           store statement that updates a task row increments it in the same
#           statement (store.TrackerStore), so two reads that return the same
#           revision saw the same task, even when both writes fell in the same
#           second of updated_at. A writer that read a task passes the revision
#           it read as the precondition of its update, and the store applies
#           the update only while the row still has it. Adding the column with
#           a constant default leaves every existing row as it is; their
#           revision reads as 0.
_SCHEMA_V9 = """
ALTER TABLE tasks ADD COLUMN revision INTEGER NOT NULL DEFAULT 0;
"""


class ReadySlotViolations(RuntimeError):
    """Raised when the v7 migration finds workstreams that already hold more
    than one open, ready linked task. The schema is left at v6 until a person
    resolves each one.

    Attributes:
        violations: ``{workstream_id: [task ids]}`` for every such workstream.
    """

    def __init__(self, violations: dict) -> None:
        self.violations = violations
        lines = [f"  workstream {ws}: tasks {', '.join(ids)}"
                 for ws, ids in violations.items()]
        super().__init__(
            "Cannot add the one-ready-task-per-workstream constraint: these workstreams "
            "hold more than one open, ready linked task. For each, keep one task in "
            "'ready' and move the others to 'backlog' or unlink them, then restart "
            "the tracker.\n" + "\n".join(lines))


def ready_slot_violations(conn: sqlite3.Connection) -> dict:
    """Return ``{workstream_id: [task ids]}`` for every workstream linked to
    more than one open, ready task, ids in ascending order. Empty when the data
    satisfies the v7 constraint."""
    rows = conn.execute(
        "SELECT workstream_id, id FROM tasks "
        "WHERE status = 'open' AND stage = 'ready' AND workstream_id IS NOT NULL "
        "AND workstream_id IN (SELECT workstream_id FROM tasks "
        "  WHERE status = 'open' AND stage = 'ready' AND workstream_id IS NOT NULL "
        "  GROUP BY workstream_id HAVING COUNT(*) > 1) "
        "ORDER BY workstream_id, id"
    ).fetchall()
    violations: dict = {}
    for workstream_id, task_id in rows:
        violations.setdefault(workstream_id, []).append(task_id)
    return violations


# v10: interest-conflict incidents (see incidents.py).
#
# incidents - one row per distinct incident: a system trying to gain advantage
#           for its maker or a third party (promotion, steering, inserted links,
#           embedded instructions, exfiltration attempts). The row is identified
#           by dedupe_key, a digest of its workspace, source kind, source
#           location and excerpt, so a repeat report adds a sighting and
#           increments count instead of creating a new row. category,
#           source_kind and action carry no CHECK: their vocabularies are
#           extensible and validated by the API (incidents.CATEGORIES ...).
#           workspace_id is NULL for an incident no workspace owns, which only
#           callers not limited to a workspace may see, as with projects.
# incident_sightings - every report of an incident, with the repository,
#           workstream and job it came from and when. Time-window and
#           repository filters, and the summary counts, are taken over these.
# incident_imports - the named one-time imports already applied, so a batch
#           imported at startup (the legacy vendor-promotion log) is applied
#           exactly once and never double-counted.
_SCHEMA_V10 = """
CREATE TABLE IF NOT EXISTS incidents (
    id              TEXT PRIMARY KEY,
    dedupe_key      TEXT NOT NULL UNIQUE,
    workspace_id    TEXT,
    category        TEXT NOT NULL,
    source_kind     TEXT NOT NULL,
    source_location TEXT NOT NULL DEFAULT '',
    excerpt         TEXT NOT NULL,
    beneficiary     TEXT NOT NULL DEFAULT '',
    action          TEXT NOT NULL,
    notes           TEXT NOT NULL DEFAULT '',
    count           INTEGER NOT NULL DEFAULT 1,
    first_seen      TEXT NOT NULL,
    last_seen       TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_incidents_workspace ON incidents(workspace_id);
CREATE INDEX IF NOT EXISTS idx_incidents_category ON incidents(category);

CREATE TABLE IF NOT EXISTS incident_sightings (
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    incident_id   TEXT NOT NULL REFERENCES incidents(id) ON DELETE CASCADE,
    seen_at       TEXT NOT NULL,
    repo_url      TEXT NOT NULL DEFAULT '',
    workstream_id TEXT NOT NULL DEFAULT '',
    job_id        TEXT NOT NULL DEFAULT '',
    action        TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_incident_sightings_incident ON incident_sightings(incident_id);
CREATE INDEX IF NOT EXISTS idx_incident_sightings_seen ON incident_sightings(seen_at);

CREATE TABLE IF NOT EXISTS incident_imports (
    name        TEXT PRIMARY KEY,
    imported_at TEXT NOT NULL,
    records     INTEGER NOT NULL
);
"""


def run_migrations(conn: sqlite3.Connection) -> None:
    """Apply all pending schema migrations to the database connection.

    Args:
        conn: An open SQLite connection with autocommit disabled.
    """
    conn.execute("PRAGMA foreign_keys = ON")
    conn.execute("PRAGMA journal_mode = WAL")

    version = _get_version(conn)

    if version < 1:
        # schema_version is created empty by the v1 script, so the version is
        # recorded with an INSERT rather than the UPDATE the later steps use.
        _apply(conn, _SCHEMA_V1
               + "DELETE FROM schema_version;\nINSERT INTO schema_version VALUES (1);")
        version = 1

    if version < 2:
        _apply(conn, _SCHEMA_V2 + "UPDATE schema_version SET version = 2;")
        version = 2

    if version < 3:
        _apply(conn, _SCHEMA_V3 + "UPDATE schema_version SET version = 3;")
        version = 3

    if version < 4:
        # The rebuild drops and recreates the tasks table. Foreign keys are
        # disabled around it so the implicit DELETE a DROP performs when they
        # are on does not cascade into task_blockers and discard the blocking
        # relationships. The pragma is a no-op inside a transaction, so it is
        # toggled outside the BEGIN/COMMIT _apply wraps the script in. It is
        # restored in a finally so a failed rebuild (which rolls itself back)
        # still leaves foreign keys enabled for the next startup.
        conn.execute("PRAGMA foreign_keys = OFF")
        try:
            _apply(conn, _SCHEMA_V4 + "UPDATE schema_version SET version = 4;")
        finally:
            conn.execute("PRAGMA foreign_keys = ON")
        version = 4

    if version < 5:
        _apply(conn, _SCHEMA_V5 + "UPDATE schema_version SET version = 5;")
        version = 5

    if version < 6:
        _apply(conn, _SCHEMA_V6 + "UPDATE schema_version SET version = 6;")
        version = 6

    if version < 7:
        violations = ready_slot_violations(conn)
        if violations:
            raise ReadySlotViolations(violations)
        _apply(conn, _SCHEMA_V7 + "UPDATE schema_version SET version = 7;")
        version = 7

    if version < 8:
        _apply(conn, _SCHEMA_V8 + "UPDATE schema_version SET version = 8;")
        version = 8

    if version < 9:
        _apply(conn, _SCHEMA_V9 + "UPDATE schema_version SET version = 9;")
        version = 9

    if version < 10:
        _apply(conn, _SCHEMA_V10 + "UPDATE schema_version SET version = 10;")
        version = 10


def _apply(conn: sqlite3.Connection, script: str) -> None:
    """Apply one migration and its version bump as a single transaction.

    SQLite DDL is transactional, but :meth:`sqlite3.Connection.executescript`
    disregards ``isolation_level`` and commits any pending transaction before
    it runs, so it cannot on its own keep a multi-statement migration atomic:
    were a later statement to fail (or the process to die) partway through, an
    earlier ``ALTER TABLE`` would stay committed while ``schema_version`` stayed
    behind, and every subsequent startup would fail re-applying the migration on
    a column that already exists. Transaction control is therefore written into
    the script itself — the DDL and the version bump run inside an explicit
    ``BEGIN``/``COMMIT`` — and any failure rolls the whole migration back so it
    is retried cleanly on the next startup.

    Args:
        conn: An open SQLite connection.
        script: The migration's SQL, including its ``schema_version`` update.
    """
    try:
        conn.executescript("BEGIN;\n" + script + "\nCOMMIT;")
    except BaseException:
        conn.rollback()
        raise


def _get_version(conn: sqlite3.Connection) -> int:
    """Return the current schema version (0 if uninitialized)."""
    try:
        row = conn.execute("SELECT version FROM schema_version").fetchone()
        return row[0] if row else 0
    except sqlite3.OperationalError:
        return 0
