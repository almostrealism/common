"""
Memory store backed by SQLite (metadata) and FAISS (vector search).

Each namespace gets its own FAISS index file and ID mapping file.
"""

import json
import logging
import math
import os
import re
import sqlite3
import sys
import uuid
from datetime import datetime, timezone
from pathlib import Path
from typing import Optional

import faiss
import numpy as np

from embedder import Embedder

# The dual-text wrapper format is owned by tools/mcp/common/memory_text.py;
# near-duplicate merging reads it to tell a reformulated entry (whose indexed
# ``content`` is a rewrite, not the author's words) from a verbatim one.
_COMMON_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "common")
if _COMMON_DIR not in sys.path:
    sys.path.insert(0, _COMMON_DIR)

from memory_text import decode_dual_source

# The memory-channel naming rule is owned in Python by
# tools/mcp/common/channel_name.py, shared with ar-manager; re-exported here
# for http_api and the store's callers.
from channel_name import (  # noqa: F401
    CHANNEL_NAME_RE, RESERVED_CHANNEL_PREFIXES, normalize_channel_name,
)

log = logging.getLogger(__name__)

# A namespace becomes a filename component ("<ns>.index", "<ns>.ids.json").
# Restrict to characters that are safe across filesystems and cannot smuggle
# path separators or control characters from a malformed tool argument. A
# single bad value (e.g. an XML literal pasted into the namespace field) used
# to brick startup by making the FAISS index path uncreatable.
_NAMESPACE_RE = re.compile(r"^[A-Za-z0-9._-]{1,64}$")

# The exact leader emitted by PassthroughBackend (tools/mcp/common/inference.py)
# when no inference model is reachable. Content that begins with this is a
# backend-down dump — raw documentation with a notice — not real knowledge.
# A census of the corpus found 36 such entries stored as memories; they lead
# recall for large queries and are pure noise. Guarding here, at the single
# chokepoint every store passes through, stops new ones from any caller
# (interactive remember and FlowTree jobs alike).
_PASSTHROUGH_BANNER = "[Consultant model not available. Returning raw context.]"


def is_passthrough_dump(content: Optional[str]) -> bool:
    """True when content is a backend-down passthrough dump.

    Anchored to the start of the content so a memory that merely *quotes*
    the banner (e.g. a QC audit note) is not mistaken for an actual dump,
    which always leads with it.
    """
    return (content or "").lstrip().startswith(_PASSTHROUGH_BANNER)


def _parse_non_semantic_namespaces() -> frozenset:
    """Namespaces stored for branch/recency retrieval only, not embedded.

    ``messages`` is inter-agent chatter — the majority of the corpus — that
    is retrieved by branch via :meth:`MemoryStore.search_by_branch`
    (``workstream_context``) and never usefully by semantic similarity.
    Embedding it wastes compute and memory and bloats the FAISS index loaded
    at startup for no retrieval benefit. Entries in these namespaces are
    still written to SQLite, so branch/recency retrieval keeps working; they
    are simply excluded from the semantic index.

    Configurable via ``AR_MEMORY_NON_SEMANTIC_NAMESPACES`` (comma-separated);
    defaults to ``messages``. An empty value disables the exclusion.
    """
    raw = os.environ.get("AR_MEMORY_NON_SEMANTIC_NAMESPACES", "messages")
    return frozenset(name.strip() for name in raw.split(",") if name.strip())


NON_SEMANTIC_NAMESPACES = _parse_non_semantic_namespaces()


# Cosine-similarity floor above which two memories on the same repo+branch are
# treated as near-identical and merged at store time (keeping the newest). A
# loop that logs "rule X failed again…" or "OOP review done … CLEAN" over and
# over produces notes whose embeddings sit at ~0.97+; genuinely distinct notes
# on a branch embed well below this. The floor is deliberately high so that
# distinct memories are never merged — the cost of a missed merge (a little
# recall clutter) is far cheaper than collapsing two notes that differ.
# Overridable via ``AR_MEMORY_NEAR_DUPLICATE_THRESHOLD`` for tuning without a
# code change.
def _parse_near_duplicate_threshold() -> float:
    raw = os.environ.get("AR_MEMORY_NEAR_DUPLICATE_THRESHOLD", "")
    if raw.strip():
        try:
            value = float(raw)
        except ValueError:
            log.warning("ignoring invalid AR_MEMORY_NEAR_DUPLICATE_THRESHOLD=%r", raw)
        else:
            # A cosine threshold only has meaning in (0, 1]: at or below 0 an
            # orthogonal (or anti-correlated) candidate would satisfy
            # ``similarity >= threshold`` and merge, violating the guarantee
            # that distinct memories are never merged; above 1 nothing can ever
            # match. Reject anything outside that range (and non-finite values)
            # rather than silently defeating the merge contract.
            if math.isfinite(value) and 0.0 < value <= 1.0:
                return value
            log.warning(
                "ignoring out-of-range AR_MEMORY_NEAR_DUPLICATE_THRESHOLD=%r "
                "(must be in (0, 1])", raw)
    return 0.97


NEAR_DUPLICATE_SIMILARITY_THRESHOLD = _parse_near_duplicate_threshold()

# How many nearest neighbours to inspect when looking for a near-duplicate.
# The run that matters (the previous loop iteration on this branch) is the
# closest neighbour, but the index is shared across every branch and repo, so a
# few unrelated notes can sit nearer; examine a small window and post-filter to
# the same repo+branch rather than trusting the single nearest hit.
_NEAR_DUPLICATE_SEARCH_K = 25


def _parse_merge_near_duplicates() -> bool:
    """Whether store-time near-duplicate merging is enabled (default on)."""
    raw = os.environ.get("AR_MEMORY_MERGE_NEAR_DUPLICATES", "1").strip().lower()
    return raw not in ("0", "false", "no", "off")


MERGE_NEAR_DUPLICATES = _parse_merge_near_duplicates()

# What kind of writer produced a memory. ``NULL`` on rows written before the
# origin columns existed.
ORIGIN_KINDS = frozenset({"agent", "message", "syndication", "import"})

# Over-fetch for a search that unions channel destinations into its filter.
# The plain ``limit * 4`` is too small once rows from several destinations
# compete for the same nearest neighbours.
_CHANNEL_OVERFETCH_FACTOR = 8
_CHANNEL_OVERFETCH_MIN = 50

# Every column a caller sees for an entry, in one place so each query returns
# the same shape.
_ENTRY_COLUMNS = (
    "id, namespace, content, tags, source, created_at, repo_url, branch, "
    "merged_count, workspace_id, channel, origin_workstream_id, origin_job_id, "
    "origin_kind"
)


class UnknownWorkspaceError(ValueError):
    """A channel operation named a workspace the controller never pushed."""


class ArchivedChannelError(ValueError):
    """A write named a channel the controller pushed as archived."""


def _entry_from_row(row) -> dict:
    """Convert an ``entries`` row to the dict every reader returns."""
    entry = dict(row)
    entry["tags"] = json.loads(entry["tags"]) if entry["tags"] else None
    return entry


def _channel_key(entry: dict) -> Optional[tuple]:
    """The ``(workspace_id, channel)`` destination of a channel row, else None."""
    if entry.get("channel") is None:
        return None
    return (entry.get("workspace_id"), entry.get("channel"))


def _cosine_similarity(a: np.ndarray, b: np.ndarray) -> float:
    """Cosine similarity between two vectors, robust to non-unit norms.

    The FAISS index stores whatever the embedder produced; computing the
    similarity directly from the reconstructed vectors keeps near-duplicate
    detection correct whether or not the embeddings happen to be normalized.
    """
    av = np.asarray(a, dtype=np.float32).ravel()
    bv = np.asarray(b, dtype=np.float32).ravel()
    na = float(np.linalg.norm(av))
    nb = float(np.linalg.norm(bv))
    if na == 0.0 or nb == 0.0:
        return 0.0
    return float(np.dot(av, bv) / (na * nb))


def _validate_namespace(namespace: str) -> str:
    if not isinstance(namespace, str) or not _NAMESPACE_RE.match(namespace):
        raise ValueError(
            f"invalid namespace: must match {_NAMESPACE_RE.pattern} "
            f"(got {namespace!r})"
        )
    return namespace


def _normalize_repo_url(url: Optional[str]) -> Optional[str]:
    """Normalize a repository URL to the canonical SSH form.

    Converts HTTPS URLs (https://github.com/org/repo) to SSH format
    (git@github.com:org/repo.git) so that exact-match comparisons
    work regardless of which format was used at storage time.
    The SSH form is canonical because all checkouts use SSH keys.
    """
    if not url:
        return url
    normalized = url.strip().rstrip("/")
    # HTTPS → SSH: https://github.com/org/repo → git@github.com:org/repo
    if normalized.startswith("https://") or normalized.startswith("http://"):
        without_scheme = normalized.split("://", 1)[1]
        slash_idx = without_scheme.find("/")
        if slash_idx > 0:
            host = without_scheme[:slash_idx]
            path = without_scheme[slash_idx + 1:]
            normalized = f"git@{host}:{path}"
    # Ensure trailing .git
    if not normalized.endswith(".git"):
        normalized += ".git"
    return normalized


class MemoryStore:
    """Persistent memory store combining SQLite for metadata and FAISS for vector search."""

    def __init__(self, embedder: Embedder, data_dir: str):
        self._embedder = embedder
        self._data_dir = Path(data_dir)
        self._data_dir.mkdir(parents=True, exist_ok=True)

        self._db_path = self._data_dir / "memory.db"
        # The HTTP handlers are coroutines on one event loop, so the
        # connection is never used concurrently; it is merely not always
        # used from the thread that opened it (an ASGI test client runs the
        # app on its own thread).
        self._conn = sqlite3.connect(str(self._db_path), check_same_thread=False)
        self._conn.row_factory = sqlite3.Row
        self._init_db()

        # namespace -> (faiss.Index, list[int])  where list[int] is SQLite rowids
        self._indices: dict[str, tuple[faiss.Index, list[int]]] = {}
        self._load_all_indices()
        # Drop any FAISS files for namespaces that were embedded before being
        # designated non-semantic (e.g. the existing ~6.7k `messages` rows).
        self._purge_non_semantic_indices()

    def _is_semantic(self, namespace: str) -> bool:
        """True when a namespace participates in the semantic FAISS index."""
        return namespace not in NON_SEMANTIC_NAMESPACES

    def _purge_non_semantic_indices(self) -> None:
        """Remove stale on-disk FAISS files for non-semantic namespaces.

        A namespace may have been embedded before it was designated
        non-semantic. Its index files are now dead weight that must not be
        loaded or searched; delete them and drop any in-memory handle. The
        SQLite rows are untouched, so ``search_by_branch`` retrieval keeps
        working.
        """
        for namespace in NON_SEMANTIC_NAMESPACES:
            self._indices.pop(namespace, None)
            for path in (self._index_path(namespace), self._ids_path(namespace)):
                try:
                    if path.exists():
                        path.unlink()
                        log.info("purged non-semantic index file: %s", path)
                except OSError as exc:
                    log.warning("could not purge %s: %s", path, exc)

    def _init_db(self):
        self._conn.execute("""
            CREATE TABLE IF NOT EXISTS entries (
                id TEXT PRIMARY KEY,
                namespace TEXT NOT NULL,
                content TEXT NOT NULL,
                tags TEXT,
                source TEXT,
                created_at TEXT NOT NULL,
                repo_url TEXT,
                branch TEXT
            )
        """)
        self._conn.execute("""
            CREATE INDEX IF NOT EXISTS idx_entries_namespace
            ON entries(namespace)
        """)
        self._conn.commit()

        # Migrate existing databases that lack the repo_url/branch columns
        # (must run BEFORE creating indexes that reference those columns)
        self._migrate_add_columns()

        self._conn.execute("""
            CREATE INDEX IF NOT EXISTS idx_entries_repo_branch
            ON entries(repo_url, branch)
        """)
        self._conn.execute("""
            CREATE INDEX IF NOT EXISTS idx_entries_workspace_channel
            ON entries(workspace_id, channel)
        """)
        self._conn.execute("""
            CREATE INDEX IF NOT EXISTS idx_entries_origin_job
            ON entries(origin_job_id)
        """)
        # The workspaces the controller has told this store about. A channel
        # operation naming any other workspace is refused.
        self._conn.execute("""
            CREATE TABLE IF NOT EXISTS workspaces (
                id TEXT PRIMARY KEY,
                name TEXT
            )
        """)
        # The channels the controller has archived, pushed with the
        # workspaces. A write into one of them is refused.
        self._conn.execute("""
            CREATE TABLE IF NOT EXISTS archived_channels (
                workspace_id TEXT NOT NULL,
                channel TEXT NOT NULL,
                PRIMARY KEY (workspace_id, channel)
            )
        """)
        self._conn.commit()

    def _migrate_add_columns(self):
        """Add repo_url and branch columns if they don't exist yet (schema migration)."""
        cursor = self._conn.execute("PRAGMA table_info(entries)")
        columns = {row[1] for row in cursor.fetchall()}
        if "repo_url" not in columns:
            self._conn.execute("ALTER TABLE entries ADD COLUMN repo_url TEXT")
        if "branch" not in columns:
            self._conn.execute("ALTER TABLE entries ADD COLUMN branch TEXT")
        # merged_count records how many near-identical source memories an entry
        # now stands for; a fresh, unmerged entry counts as 1. Existing rows
        # predate the column, so default them to 1.
        if "merged_count" not in columns:
            self._conn.execute(
                "ALTER TABLE entries ADD COLUMN merged_count INTEGER NOT NULL DEFAULT 1"
            )
        # Destination (workspace_id, channel) and origin columns. All are
        # nullable and legacy rows keep NULL: a row with channel IS NULL is a
        # branch memory exactly as before.
        for column in ("workspace_id", "channel", "origin_workstream_id",
                       "origin_job_id", "origin_kind"):
            if column not in columns:
                self._conn.execute(f"ALTER TABLE entries ADD COLUMN {column} TEXT")
        self._conn.commit()
        self._migrate_normalize_repo_urls()

    def _migrate_normalize_repo_urls(self):
        """Normalize existing repo_url values to canonical SSH form."""
        rows = self._conn.execute(
            "SELECT rowid, repo_url FROM entries WHERE repo_url IS NOT NULL"
        ).fetchall()
        updated = 0
        for row in rows:
            original = row["repo_url"]
            normalized = _normalize_repo_url(original)
            if normalized != original:
                self._conn.execute(
                    "UPDATE entries SET repo_url = ? WHERE rowid = ?",
                    (normalized, row["rowid"]),
                )
                updated += 1
        if updated:
            self._conn.commit()

    def _index_path(self, namespace: str) -> Path:
        return self._data_dir / f"{namespace}.index"

    def _ids_path(self, namespace: str) -> Path:
        return self._data_dir / f"{namespace}.ids.json"

    def _load_all_indices(self):
        """Load FAISS indices for all namespaces that have persisted index files.

        Namespaces that do not satisfy ``_NAMESPACE_RE`` are skipped with a
        warning. They cannot be written to disk as a FAISS index path, and
        previously caused startup to crash-loop. Skipping leaves the SQLite
        rows intact so an operator can repair them.
        """
        namespaces = {
            row[0]
            for row in self._conn.execute(
                "SELECT DISTINCT namespace FROM entries"
            ).fetchall()
        }
        for ns in namespaces:
            try:
                _validate_namespace(ns)
            except ValueError as exc:
                log.warning("skipping unloadable namespace: %s", exc)
                continue
            if not self._is_semantic(ns):
                continue
            self._load_index(ns)

    def _load_index(self, namespace: str):
        """Load a single namespace's FAISS index and ID map from disk."""
        idx_path = self._index_path(namespace)
        ids_path = self._ids_path(namespace)
        if idx_path.exists() and ids_path.exists():
            index = faiss.read_index(str(idx_path))
            with open(ids_path, "r") as f:
                id_map = json.load(f)
            self._indices[namespace] = (index, id_map)
        else:
            # Rebuild from SQLite if files are missing
            self._rebuild_index(namespace)

    def _save_index(self, namespace: str):
        """Persist a namespace's FAISS index and ID map to disk."""
        if namespace not in self._indices:
            return
        index, id_map = self._indices[namespace]
        faiss.write_index(index, str(self._index_path(namespace)))
        with open(self._ids_path(namespace), "w") as f:
            json.dump(id_map, f)

    def _rebuild_index(self, namespace: str):
        """Rebuild a FAISS index for a namespace from all its SQLite entries."""
        rows = self._conn.execute(
            "SELECT rowid, content FROM entries WHERE namespace = ? ORDER BY rowid",
            (namespace,),
        ).fetchall()

        dim = self._embedder.dimension
        index = faiss.IndexFlatL2(dim)
        id_map: list[int] = []

        if rows:
            contents = [row["content"] for row in rows]
            rowids = [row["rowid"] for row in rows]
            vectors = self._embedder.embed_batch(contents)
            matrix = np.stack(vectors).astype(np.float32)
            index.add(matrix)
            id_map = rowids

        self._indices[namespace] = (index, id_map)
        self._save_index(namespace)

    # ------------------------------------------------------------------
    # Workspaces
    # ------------------------------------------------------------------

    def set_workspaces(self, workspaces: list[dict]) -> int:
        """Replace the set of known workspaces with the controller's list.

        The controller is the authority on workspaces and pushes its whole
        list at startup and after every change, including every change to a
        channel's archived flag. Rows already written to a workspace that has
        left the list keep their ``workspace_id``; they are simply not
        writable until it is pushed again. The archived channels are replaced
        along with the workspaces; stored rows are never touched.

        Args:
            workspaces: ``[{"id": ..., "name": ..., "archivedChannels": [...]}]``.
                ``name`` and ``archivedChannels`` are optional.

        Returns:
            The number of workspaces now known.

        Raises:
            ValueError: If an item has no non-empty string ``id``, or its
                ``archivedChannels`` is not a list of valid channel names.
        """
        rows = []
        archived = []
        for item in workspaces:
            if not isinstance(item, dict):
                raise ValueError("each workspace must be an object with an id")
            workspace_id = item.get("id")
            if not isinstance(workspace_id, str) or not workspace_id.strip():
                raise ValueError("each workspace must have a non-empty string id")
            name = item.get("name")
            rows.append((workspace_id.strip(), name if isinstance(name, str) else None))
            names = item.get("archivedChannels") or []
            if not isinstance(names, list) or not all(isinstance(n, str) for n in names):
                raise ValueError("archivedChannels must be a list of channel names")
            archived.extend((workspace_id.strip(), normalize_channel_name(n)) for n in names)
        with self._conn:
            self._conn.execute("DELETE FROM workspaces")
            self._conn.executemany(
                "INSERT OR REPLACE INTO workspaces (id, name) VALUES (?, ?)", rows)
            self._conn.execute("DELETE FROM archived_channels")
            self._conn.executemany(
                "INSERT OR IGNORE INTO archived_channels (workspace_id, channel) "
                "VALUES (?, ?)", archived)
        return self.workspace_count()

    def is_archived_channel(self, workspace_id: Optional[str], channel: Optional[str]) -> bool:
        """True when the controller has pushed ``channel`` of ``workspace_id`` as archived."""
        if not workspace_id or not channel:
            return False
        row = self._conn.execute(
            "SELECT 1 FROM archived_channels WHERE workspace_id = ? AND channel = ?",
            (workspace_id, channel)).fetchone()
        return row is not None

    def rename_workspace(self, old_id: str, new_id: str) -> int:
        """Rename a workspace, rewriting ``workspace_id`` on every entry.

        Args:
            old_id: The workspace's current id. It must be known.
            new_id: The id it takes. It must not already be known.

        Returns:
            The number of entries rewritten.

        Raises:
            UnknownWorkspaceError: If ``old_id`` is not a known workspace.
            ValueError: If ``new_id`` is empty or already known.
        """
        new_id = (new_id or "").strip()
        if not new_id:
            raise ValueError("new workspace id is required")
        if not self.is_known_workspace(old_id):
            raise UnknownWorkspaceError(f"unknown workspace: {old_id!r}")
        if old_id == new_id:
            return 0
        if self.is_known_workspace(new_id):
            raise ValueError(f"workspace {new_id!r} already exists")
        self._conn.execute(
            "UPDATE workspaces SET id = ? WHERE id = ?", (new_id, old_id))
        self._conn.execute(
            "UPDATE archived_channels SET workspace_id = ? WHERE workspace_id = ?",
            (new_id, old_id))
        cursor = self._conn.execute(
            "UPDATE entries SET workspace_id = ? WHERE workspace_id = ?",
            (new_id, old_id))
        self._conn.commit()
        return cursor.rowcount

    def is_known_workspace(self, workspace_id: Optional[str]) -> bool:
        """True when the controller has pushed ``workspace_id``."""
        if not workspace_id:
            return False
        row = self._conn.execute(
            "SELECT 1 FROM workspaces WHERE id = ?", (workspace_id,)).fetchone()
        return row is not None

    def workspace_count(self) -> int:
        """The number of workspaces the controller has pushed."""
        return self._conn.execute("SELECT COUNT(*) FROM workspaces").fetchone()[0]

    # ------------------------------------------------------------------
    # Writes
    # ------------------------------------------------------------------

    def store(
        self,
        content: str,
        namespace: str = "default",
        tags: Optional[list[str]] = None,
        source: Optional[str] = None,
        repo_url: Optional[str] = None,
        branch: Optional[str] = None,
        merge_near_duplicates: Optional[bool] = None,
        workspace_id: Optional[str] = None,
        channel: Optional[str] = None,
        origin_workstream_id: Optional[str] = None,
        origin_job_id: Optional[str] = None,
        origin_kind: Optional[str] = None,
    ) -> dict:
        """Store a new memory entry.

        A memory has exactly one destination: a branch (``repo_url`` and
        ``branch``) or a channel (``workspace_id`` and ``channel``), never
        both. The origin columns record who wrote it, whatever the
        destination.

        Args:
            content: The text content to store and index.
            namespace: Logical grouping for the entry.
            tags: Optional list of tags for filtering.
            source: Optional source identifier.
            repo_url: Repository URL of a branch destination.
            branch: Branch name of a branch destination.
            merge_near_duplicates: Whether to collapse this arrival into an
                existing near-identical note in the same merge scope, keeping
                the newest and deleting the older. ``None`` (default) defers to
                the :data:`MERGE_NEAR_DUPLICATES` global. A caller that must
                preserve every entry it stores — a bulk import or restore, where
                merging would silently drop historical entries — passes ``False``
                to opt out regardless of the global setting.
            workspace_id: Workspace of the destination. Required with
                ``channel``; may also be recorded on a branch memory whose
                workstream resolves to a workspace.
            channel: Channel name of a channel destination.
            origin_workstream_id: Workstream of the writer.
            origin_job_id: Job of the writer.
            origin_kind: One of :data:`ORIGIN_KINDS`.

        Returns:
            Dictionary with the created entry's fields.

        Raises:
            ValueError: For a malformed namespace, channel name or origin
                kind, a passthrough dump, or a destination that names both a
                branch and a channel.
            UnknownWorkspaceError: If ``channel`` is set and ``workspace_id``
                has not been pushed by the controller.
            ArchivedChannelError: If the controller has pushed ``channel``
                as archived.
        """
        _validate_namespace(namespace)
        if is_passthrough_dump(content):
            raise ValueError(
                "refusing to store a passthrough/backend-down dump as a "
                "memory: the inference backend was unavailable when this "
                "content was generated. Retry once a model is reachable."
            )
        if origin_kind is not None and origin_kind not in ORIGIN_KINDS:
            raise ValueError(
                f"invalid origin_kind {origin_kind!r}: must be one of "
                f"{sorted(ORIGIN_KINDS)}")
        if channel is not None:
            channel = normalize_channel_name(channel)
            if repo_url or branch:
                raise ValueError(
                    "a memory has one destination: name a branch (repo_url "
                    "and branch) or a channel (workspace_id and channel), "
                    "never both")
            if not self.is_known_workspace(workspace_id):
                raise UnknownWorkspaceError(
                    f"unknown workspace: {workspace_id!r}")
            if self.is_archived_channel(workspace_id, channel):
                raise ArchivedChannelError(
                    f"channel {channel!r} of workspace {workspace_id!r} is archived "
                    "and refuses new writes")
        entry_id = str(uuid.uuid4())
        created_at = datetime.now(timezone.utc).isoformat()
        tags_json = json.dumps(tags) if tags else None
        repo_url = _normalize_repo_url(repo_url)
        destination = {
            "repo_url": repo_url,
            "branch": branch,
            "workspace_id": workspace_id,
            "channel": channel,
            "origin_workstream_id": origin_workstream_id,
            "origin_kind": origin_kind,
        }

        # Non-semantic namespaces (e.g. messages) are stored for branch /
        # recency retrieval only; they are neither embedded nor merged.
        semantic = self._is_semantic(namespace)

        merge_enabled = (
            MERGE_NEAR_DUPLICATES
            if merge_near_duplicates is None
            else merge_near_duplicates
        )
        # A dual-text entry indexes the Consultant's reformulated rewrite, not
        # the author's words, and preserves the original only in the ``source``
        # wrapper. Merging it on the reformulation embedding would let two
        # distinct notes with similar rewrites delete each other's original, so
        # an incoming reformulated entry is never auto-merged; verbatim
        # candidates that are themselves reformulated are skipped inside
        # :meth:`_find_near_duplicates` for the same reason.
        incoming_reformulated = decode_dual_source(source) is not None
        has_scope = bool(channel) or bool(repo_url and branch)
        duplicates = []
        vector = None
        if semantic:
            vector = self._embedder.embed(content)
            if merge_enabled and has_scope and not incoming_reformulated:
                duplicates = self._find_near_duplicates(
                    namespace, vector, destination)

        merged_count = 1 + sum(d["merged_count"] for d in duplicates)
        merged_ids = [d["id"] for d in duplicates]

        self._conn.execute(
            "INSERT INTO entries "
            "(id, namespace, content, tags, source, created_at, repo_url, branch, "
            "merged_count, workspace_id, channel, origin_workstream_id, "
            "origin_job_id, origin_kind) "
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            (entry_id, namespace, content, tags_json, source, created_at,
             repo_url, branch, merged_count, workspace_id, channel,
             origin_workstream_id, origin_job_id, origin_kind),
        )
        self._conn.commit()

        if semantic:
            new_rowid = self._conn.execute(
                "SELECT rowid FROM entries WHERE id = ?", (entry_id,)
            ).fetchone()["rowid"]
            if merged_ids:
                # Keep the newest (just-inserted) note and drop the older
                # near-duplicates. Reindex by reconstructing the surviving
                # vectors from the existing index rather than re-embedding the
                # whole namespace — a loop merges on every store, and
                # re-embedding thousands of notes each time would blow the
                # store request timeout.
                removed_rowids = {d["rowid"] for d in duplicates}
                placeholders = ",".join("?" for _ in merged_ids)
                self._conn.execute(
                    f"DELETE FROM entries WHERE id IN ({placeholders})",
                    merged_ids,
                )
                self._conn.commit()
                self._reindex_after_merge(
                    namespace, removed_rowids, new_rowid, vector)
            else:
                # No merge — add the new vector incrementally.
                if namespace not in self._indices:
                    dim = self._embedder.dimension
                    self._indices[namespace] = (faiss.IndexFlatL2(dim), [])
                index, id_map = self._indices[namespace]
                index.add(vector.reshape(1, -1))
                id_map.append(new_rowid)
                self._save_index(namespace)

        return {
            "id": entry_id,
            "namespace": namespace,
            "content": content,
            "tags": tags,
            "source": source,
            "repo_url": repo_url,
            "branch": branch,
            "workspace_id": workspace_id,
            "channel": channel,
            "origin_workstream_id": origin_workstream_id,
            "origin_job_id": origin_job_id,
            "origin_kind": origin_kind,
            "created_at": created_at,
            "merged_count": merged_count,
            "merged_ids": merged_ids,
        }

    @staticmethod
    def _same_merge_scope(row, destination: dict) -> bool:
        """Whether an existing row may be merged with an incoming note.

        Branch memories merge within one repository and branch. Channel
        memories merge only within the same ``(workspace_id, channel,
        origin_workstream_id)``: a merged row keeps a single origin, and
        merging two workstreams' notes would let the own-origin drop on
        recall hide one workstream's note from that workstream's peers.
        ``origin_kind = 'syndication'`` rows merge only with each other, so a
        loop's repeated summaries collapse without deleting an agent's note.
        """
        incoming_syndication = destination.get("origin_kind") == "syndication"
        if (row["origin_kind"] == "syndication") != incoming_syndication:
            return False
        if destination.get("channel"):
            return (row["channel"] == destination["channel"]
                    and row["workspace_id"] == destination.get("workspace_id")
                    and row["origin_workstream_id"]
                    == destination.get("origin_workstream_id"))
        if row["channel"] is not None:
            return False
        return (_normalize_repo_url(row["repo_url"])
                == _normalize_repo_url(destination.get("repo_url"))
                and row["branch"] == destination.get("branch"))

    def _find_near_duplicates(
        self,
        namespace: str,
        vector: np.ndarray,
        destination: dict,
    ) -> list[dict]:
        """Find already-stored entries in the incoming note's merge scope that
        are near-identical to ``vector``.

        Searches the namespace's FAISS index for the closest neighbours,
        post-filters to the merge scope (:meth:`_same_merge_scope`), and keeps
        those whose cosine similarity meets
        :data:`NEAR_DUPLICATE_SIMILARITY_THRESHOLD`. The similarity is computed
        from the reconstructed index vectors, so it is independent of whether
        the embedder normalizes its output. Reformulated (dual-text)
        candidates are excluded: their indexed vector is a rewrite, so a near
        match does not establish that the preserved original texts agree.

        Args:
            namespace: Namespace to search within.
            vector: The embedding of the incoming content.
            destination: The incoming note's ``repo_url``, ``branch``,
                ``workspace_id``, ``channel``, ``origin_workstream_id`` and
                ``origin_kind``.

        Returns:
            A list of ``{"id", "rowid", "merged_count", "similarity"}`` dicts,
            one per near-duplicate, empty when there is none.
        """
        if namespace not in self._indices:
            return []
        index, id_map = self._indices[namespace]
        if index.ntotal == 0:
            return []

        query_vec = np.asarray(vector, dtype=np.float32).reshape(1, -1)
        search_k = min(_NEAR_DUPLICATE_SEARCH_K, index.ntotal)
        _, positions = index.search(query_vec, search_k)

        duplicates = []
        for pos in positions[0]:
            if pos < 0:
                continue
            rowid = id_map[pos]
            row = self._conn.execute(
                "SELECT id, repo_url, branch, merged_count, source, workspace_id, "
                "channel, origin_workstream_id, origin_kind "
                "FROM entries WHERE rowid = ?",
                (rowid,),
            ).fetchone()
            if row is None:
                continue
            if not self._same_merge_scope(row, destination):
                continue
            # Never merge away a reformulated entry: its indexed vector is the
            # rewrite, so a match here says nothing about whether the authors'
            # original texts agree, and deleting it would lose that original.
            if decode_dual_source(row["source"]) is not None:
                continue
            candidate = index.reconstruct(int(pos))
            similarity = _cosine_similarity(vector, candidate)
            if similarity >= NEAR_DUPLICATE_SIMILARITY_THRESHOLD:
                duplicates.append({
                    "id": row["id"],
                    "rowid": rowid,
                    "merged_count": row["merged_count"] or 1,
                    "similarity": similarity,
                })
        return duplicates

    def _reindex_after_merge(
        self,
        namespace: str,
        removed_rowids: set,
        new_rowid: int,
        new_vector: np.ndarray,
    ) -> None:
        """Rebuild a namespace index dropping merged-away rows, adding the new.

        Reconstructs the surviving vectors from the existing in-memory index
        (so no content is re-embedded), drops the positions whose rowid was
        merged away, then appends the newest note's vector. This keeps the cost
        of a merge proportional to the namespace size in vector copies, not in
        model calls — important because a looping branch merges on every store.
        """
        dim = self._embedder.dimension
        new_index = faiss.IndexFlatL2(dim)
        new_id_map: list[int] = []
        kept_vectors: list[np.ndarray] = []

        if namespace in self._indices:
            index, id_map = self._indices[namespace]
            for pos, rowid in enumerate(id_map):
                if rowid in removed_rowids:
                    continue
                kept_vectors.append(index.reconstruct(pos))
                new_id_map.append(rowid)

        kept_vectors.append(np.asarray(new_vector, dtype=np.float32).ravel())
        new_id_map.append(new_rowid)
        new_index.add(np.stack(kept_vectors).astype(np.float32))

        self._indices[namespace] = (new_index, new_id_map)
        self._save_index(namespace)

    # ------------------------------------------------------------------
    # Reads
    # ------------------------------------------------------------------

    def _has_channel_rows(self) -> bool:
        """True once any channel row exists, so unfiltered reads must filter."""
        row = self._conn.execute(
            "SELECT 1 FROM entries WHERE channel IS NOT NULL LIMIT 1").fetchone()
        return row is not None

    @staticmethod
    def _channel_visible(entry: dict, workspace_scope: Optional[frozenset]) -> bool:
        """Whether a channel row's workspace is inside the caller's scope.

        ``workspace_scope`` of ``None`` is the unrestricted scope (``"*"``).
        """
        return workspace_scope is None or entry.get("workspace_id") in workspace_scope

    def search(
        self,
        query: str,
        namespace: str = "default",
        limit: int = 5,
        tag: Optional[str] = None,
        repo_url: Optional[str] = None,
        branch: Optional[str] = None,
        channels: Optional[list] = None,
        channels_only: bool = False,
        include_channels: bool = False,
        workspace_scope: Optional[frozenset] = None,
        exclude_origin_workstream_id: Optional[str] = None,
    ) -> list[dict]:
        """Search for memory entries by semantic similarity.

        Equivalent to :meth:`search_detailed` without the truncation flag.
        """
        return self.search_detailed(
            query, namespace=namespace, limit=limit, tag=tag,
            repo_url=repo_url, branch=branch, channels=channels,
            channels_only=channels_only, include_channels=include_channels,
            workspace_scope=workspace_scope,
            exclude_origin_workstream_id=exclude_origin_workstream_id,
        )["results"]

    def search_detailed(
        self,
        query: str,
        namespace: str = "default",
        limit: int = 5,
        tag: Optional[str] = None,
        repo_url: Optional[str] = None,
        branch: Optional[str] = None,
        channels: Optional[list] = None,
        channels_only: bool = False,
        include_channels: bool = False,
        workspace_scope: Optional[frozenset] = None,
        exclude_origin_workstream_id: Optional[str] = None,
    ) -> dict:
        """Search for memory entries by semantic similarity.

        Branch rows are filtered by ``repo_url``/``branch`` exactly as before.
        Channel rows are admitted only when asked for: those whose
        ``(workspace_id, channel)`` is in ``channels``, or, with
        ``include_channels`` and no ``channels`` list, every channel row the
        caller may see. A channel row outside ``workspace_scope`` is never
        returned. When channel rows are admitted the results are ranked by
        distance with ties going to branch rows, a channel row written by
        ``exclude_origin_workstream_id`` is dropped, and near-identical rows
        are collapsed (:meth:`_dedupe_near_identical`).

        Args:
            query: The search query text.
            namespace: Namespace to search within.
            limit: Maximum number of results to return.
            tag: Optional tag to filter results by (post-filter).
            repo_url: Optional repo URL to filter branch rows by (post-filter).
            branch: Optional branch name to filter branch rows by (post-filter).
            channels: ``(workspace_id, channel)`` pairs to union into the
                result.
            channels_only: Exclude branch rows entirely.
            include_channels: Admit every visible channel row when
                ``channels`` is not given.
            workspace_scope: Workspaces whose channel rows the caller may
                see; ``None`` for every workspace.
            exclude_origin_workstream_id: Drop channel rows this workstream
                wrote; it already holds them.

        Returns:
            ``{"results": [...], "truncated": bool}``. Each result has an
            added ``score`` (L2 distance). ``truncated`` is true when the
            over-fetch was exhausted before ``limit`` hits were found while
            the index held more rows.
        """
        _validate_namespace(namespace)
        empty = {"results": [], "truncated": False}
        # Non-semantic namespaces have no index; they are retrieved by branch
        # (search_by_branch), never by semantic similarity.
        if not self._is_semantic(namespace):
            return empty
        if namespace not in self._indices:
            return empty

        index, id_map = self._indices[namespace]
        if index.ntotal == 0:
            return empty

        repo_url = _normalize_repo_url(repo_url)
        channel_set = {(w, normalize_channel_name(c)) for w, c in (channels or [])}
        admits_channels = bool(channel_set) or include_channels
        query_vec = self._embedder.embed(query).reshape(1, -1)

        # Search more than needed if we'll post-filter. Once channel rows
        # exist even an unfiltered search filters (it hides them).
        has_filter = bool(tag or repo_url or branch or channel_set
                          or channels_only or self._has_channel_rows())
        if admits_channels:
            fetch = max(limit * _CHANNEL_OVERFETCH_FACTOR, _CHANNEL_OVERFETCH_MIN)
        elif has_filter:
            fetch = limit * 4
        else:
            fetch = limit
        search_k = min(fetch, index.ntotal)
        distances, indices = index.search(query_vec, search_k)

        candidates = []
        for dist, idx in zip(distances[0], indices[0]):
            if idx < 0:
                continue
            row = self._conn.execute(
                f"SELECT {_ENTRY_COLUMNS} FROM entries WHERE rowid = ?",
                (id_map[idx],),
            ).fetchone()
            if row is None:
                continue
            entry = _entry_from_row(row)
            entry["score"] = float(dist)
            if tag and not (entry["tags"] and tag in entry["tags"]):
                continue
            key = _channel_key(entry)
            if key is None:
                if channels_only:
                    continue
                # Post-filter by repo_url (normalize stored value for pre-fix entries)
                if repo_url and _normalize_repo_url(entry.get("repo_url")) != repo_url:
                    continue
                if branch and entry.get("branch") != branch:
                    continue
            else:
                if not self._channel_visible(entry, workspace_scope):
                    continue
                if channel_set:
                    if key not in channel_set:
                        continue
                elif not include_channels:
                    continue
                if (exclude_origin_workstream_id
                        and entry.get("origin_workstream_id")
                        == exclude_origin_workstream_id):
                    continue
            candidates.append((int(idx), entry))
            if not admits_channels and len(candidates) >= limit:
                break

        if admits_channels:
            candidates.sort(key=lambda c: (c[1]["score"], _channel_key(c[1]) is not None))
            candidates = self._dedupe_near_identical(index, candidates)

        results = [entry for _, entry in candidates[:limit]]
        truncated = len(results) < limit and search_k < index.ntotal
        return {"results": results, "truncated": truncated}

    def _dedupe_near_identical(self, index, candidates: list) -> list:
        """Collapse near-identical results, keeping a branch row over a
        channel row and otherwise the newer row.

        Similarity is the cosine of the reconstructed index vectors, at the
        store's merge threshold. The order of the surviving candidates is
        unchanged.

        Args:
            index: The namespace's FAISS index.
            candidates: ``(position, entry)`` pairs in rank order.

        Returns:
            The surviving ``(position, entry)`` pairs in rank order.
        """
        kept: list = []
        vectors: list = []
        for pos, entry in candidates:
            vector = index.reconstruct(pos)
            match = None
            for k, other in enumerate(vectors):
                if _cosine_similarity(vector, other) >= NEAR_DUPLICATE_SIMILARITY_THRESHOLD:
                    match = k
                    break
            if match is None:
                kept.append((pos, entry))
                vectors.append(vector)
                continue
            if self._prefer(entry, kept[match][1]):
                kept[match] = (pos, entry)
                vectors[match] = vector
        return kept

    @staticmethod
    def _prefer(candidate: dict, incumbent: dict) -> bool:
        """Whether ``candidate`` should replace ``incumbent`` of a near pair."""
        candidate_own = _channel_key(candidate) is None
        incumbent_own = _channel_key(incumbent) is None
        if candidate_own != incumbent_own:
            return candidate_own
        return (candidate.get("created_at") or "") > (incumbent.get("created_at") or "")

    def search_by_branch(
        self,
        repo_url: str,
        branch: str,
        namespace: Optional[str] = "default",
        limit: int = 20,
    ) -> list[dict]:
        """List memory entries for a specific repo and branch, newest first.

        This is a non-semantic lookup (no embedding query) that returns all
        memories associated with a given repository and branch combination,
        ordered by creation time.

        Args:
            repo_url: Repository URL to match.
            branch: Branch name to match.
            namespace: Namespace to search within. Pass ``None`` or an
                empty string to search across every namespace — useful when
                the caller wants the full branch context without knowing
                ahead of time which namespaces the memories were stored in.
            limit: Maximum number of entries to return.

        Returns:
            List of entry dicts ordered by creation time (newest first).
        """
        if namespace:
            _validate_namespace(namespace)
        repo_url = _normalize_repo_url(repo_url)
        if namespace:
            rows = self._conn.execute(
                f"SELECT {_ENTRY_COLUMNS} "
                "FROM entries WHERE namespace = ? AND repo_url = ? AND branch = ? "
                "ORDER BY created_at DESC LIMIT ?",
                (namespace, repo_url, branch, limit),
            ).fetchall()
        else:
            rows = self._conn.execute(
                f"SELECT {_ENTRY_COLUMNS} "
                "FROM entries WHERE repo_url = ? AND branch = ? "
                "ORDER BY created_at DESC LIMIT ?",
                (repo_url, branch, limit),
            ).fetchall()
        return [_entry_from_row(row) for row in rows]

    def search_by_channels(
        self,
        channels: list,
        namespace: Optional[str] = None,
        limit: int = 20,
        workspace_scope: Optional[frozenset] = None,
        exclude_origin_workstream_id: Optional[str] = None,
    ) -> list[dict]:
        """List the newest memories of one or more channels.

        The channel counterpart of :meth:`search_by_branch`, used to merge
        subscribed channels into a branch's context by recency.

        Args:
            channels: ``(workspace_id, channel)`` pairs.
            namespace: Namespace to read, or ``None``/empty for every one.
            limit: Maximum number of entries to return.
            workspace_scope: Workspaces the caller may see; ``None`` for all.
                Pairs outside it contribute nothing.
            exclude_origin_workstream_id: Drop rows this workstream wrote.

        Returns:
            Entry dicts ordered by creation time (newest first).
        """
        if namespace:
            _validate_namespace(namespace)
        pairs = [(w, normalize_channel_name(c)) for w, c in channels
                 if workspace_scope is None or w in workspace_scope]
        if not pairs:
            return []
        clauses = " OR ".join("(workspace_id = ? AND channel = ?)" for _ in pairs)
        params: list = [value for pair in pairs for value in pair]
        sql = f"SELECT {_ENTRY_COLUMNS} FROM entries WHERE ({clauses})"
        if namespace:
            sql += " AND namespace = ?"
            params.append(namespace)
        if exclude_origin_workstream_id:
            sql += " AND (origin_workstream_id IS NULL OR origin_workstream_id != ?)"
            params.append(exclude_origin_workstream_id)
        sql += " ORDER BY created_at DESC LIMIT ?"
        params.append(limit)
        return [_entry_from_row(row) for row in self._conn.execute(sql, params).fetchall()]

    def search_by_origin_job(
        self,
        origin_job_id: str,
        origin_kind: Optional[str] = None,
        exclude_origin_kind: Optional[str] = None,
        limit: int = 10,
        workspace_scope: Optional[frozenset] = None,
    ) -> list[dict]:
        """List the newest memories a job wrote, wherever they landed.

        Args:
            origin_job_id: The writing job.
            origin_kind: Only rows of this origin kind.
            exclude_origin_kind: Leave out rows of this origin kind.
            limit: Maximum number of entries to return.
            workspace_scope: Workspaces whose channel rows the caller may
                see; ``None`` for every workspace. Branch rows are always
                returned.

        Returns:
            Entry dicts ordered by creation time (newest first).
        """
        sql = f"SELECT {_ENTRY_COLUMNS} FROM entries WHERE origin_job_id = ?"
        params: list = [origin_job_id]
        if origin_kind:
            sql += " AND origin_kind = ?"
            params.append(origin_kind)
        if exclude_origin_kind:
            sql += " AND (origin_kind IS NULL OR origin_kind != ?)"
            params.append(exclude_origin_kind)
        if workspace_scope is not None:
            scoped = sorted(workspace_scope)
            marks = ",".join("?" for _ in scoped)
            sql += (f" AND (channel IS NULL OR workspace_id IN ({marks}))"
                    if scoped else " AND channel IS NULL")
            params.extend(scoped)
        sql += " ORDER BY created_at DESC LIMIT ?"
        params.append(limit)
        return [_entry_from_row(row) for row in self._conn.execute(sql, params).fetchall()]

    def get_entry(self, entry_id: str) -> Optional[dict]:
        """Return one entry by id, or ``None`` when there is no such row."""
        row = self._conn.execute(
            f"SELECT {_ENTRY_COLUMNS} FROM entries WHERE id = ?", (entry_id,)
        ).fetchone()
        return _entry_from_row(row) if row is not None else None

    def delete(
        self,
        entry_id: str,
        namespace: str = "default",
        workspace_scope: Optional[frozenset] = None,
    ) -> dict:
        """Delete a memory entry by ID.

        A channel row outside ``workspace_scope`` is answered exactly as a
        missing row, so a caller cannot learn that it exists.

        Args:
            entry_id: The UUID of the entry to delete.
            namespace: The namespace the entry belongs to.
            workspace_scope: Workspaces whose channel rows the caller may
                delete; ``None`` for every workspace.

        Returns:
            Dictionary with status information.
        """
        _validate_namespace(namespace)
        row = self._conn.execute(
            "SELECT id, workspace_id, channel FROM entries WHERE id = ? AND namespace = ?",
            (entry_id, namespace),
        ).fetchone()

        if row is None or (row["channel"] is not None
                           and not self._channel_visible(dict(row), workspace_scope)):
            return {"deleted": False, "error": f"Entry {entry_id} not found in namespace {namespace}"}

        self._conn.execute("DELETE FROM entries WHERE id = ?", (entry_id,))
        self._conn.commit()

        # Rebuild the FAISS index (semantic namespaces only; non-semantic
        # namespaces have no index to rebuild).
        if self._is_semantic(namespace):
            self._rebuild_index(namespace)

        return {"deleted": True, "id": entry_id, "namespace": namespace}

    @staticmethod
    def _destination_filter(
        workspace_id: Optional[str],
        channel: Optional[str],
        include_channels: bool,
        workspace_scope: Optional[frozenset],
    ) -> tuple:
        """SQL condition selecting the rows a listing or count may include.

        A named channel selects that channel's rows (nothing when its
        workspace is out of scope). Otherwise branch rows are selected, plus,
        with ``include_channels``, the channel rows of in-scope workspaces.

        Returns:
            ``(condition, params)``.
        """
        if channel:
            channel = normalize_channel_name(channel)
            if workspace_scope is not None and workspace_id not in workspace_scope:
                return "0", []
            return "workspace_id = ? AND channel = ?", [workspace_id, channel]
        if not include_channels:
            return "channel IS NULL", []
        if workspace_scope is None:
            return "1", []
        scoped = sorted(workspace_scope)
        if not scoped:
            return "channel IS NULL", []
        marks = ",".join("?" for _ in scoped)
        return f"(channel IS NULL OR workspace_id IN ({marks}))", scoped

    def list_entries(
        self,
        namespace: str = "default",
        tag: Optional[str] = None,
        limit: int = 20,
        offset: int = 0,
        workspace_id: Optional[str] = None,
        channel: Optional[str] = None,
        include_channels: bool = False,
        workspace_scope: Optional[frozenset] = None,
    ) -> list[dict]:
        """List memory entries with optional tag filtering.

        Branch rows only, unless a channel is named or ``include_channels``
        asks for the visible channel rows as well.

        Args:
            namespace: Namespace to list from.
            tag: Optional tag to filter by.
            limit: Maximum number of entries to return.
            offset: Number of entries to skip.
            workspace_id: Workspace of ``channel``.
            channel: List only this channel's rows.
            include_channels: Also list channel rows of in-scope workspaces.
            workspace_scope: Workspaces whose channel rows the caller may
                see; ``None`` for every workspace.

        Returns:
            List of entry dicts ordered by creation time (newest first).
        """
        _validate_namespace(namespace)
        condition, params = self._destination_filter(
            workspace_id, channel, include_channels, workspace_scope)
        rows = self._conn.execute(
            f"SELECT {_ENTRY_COLUMNS} "
            f"FROM entries WHERE namespace = ? AND {condition} "
            "ORDER BY created_at DESC LIMIT ? OFFSET ?",
            (namespace, *params, limit, offset),
        ).fetchall()

        results = []
        for row in rows:
            entry = _entry_from_row(row)
            if tag:
                if entry["tags"] and tag in entry["tags"]:
                    results.append(entry)
            else:
                results.append(entry)

        return results

    def namespace_stats(
        self,
        repo_url: Optional[str] = None,
        branch: Optional[str] = None,
        workspace_id: Optional[str] = None,
        channel: Optional[str] = None,
        include_channels: bool = False,
        workspace_scope: Optional[frozenset] = None,
    ) -> list[dict]:
        """Summarize every namespace by entry count and most-recent entry.

        Lets a caller discover which namespaces exist and, crucially, when each
        was last written — so locating "where did the latest memory land?" is a
        single call instead of guessing namespaces and issuing one search each.
        Branch rows only, unless a channel is named or ``include_channels``
        asks for the visible channel rows as well.

        Args:
            repo_url: Optional repository URL filter (normalized to canonical
                SSH form before matching). When provided, only entries for that
                repository are counted.
            branch: Optional branch name filter. When provided, only entries on
                that branch are counted.
            workspace_id: Workspace of ``channel``.
            channel: Count only this channel's rows.
            include_channels: Also count channel rows of in-scope workspaces.
            workspace_scope: Workspaces whose channel rows the caller may
                see; ``None`` for every workspace.

        Returns:
            A list of dicts, one per namespace, ordered by ``latest_created_at``
            descending (most recently written namespace first). Each dict has:
            ``namespace``, ``count``, ``latest_created_at`` (ISO-8601 string),
            and ``latest_id`` (the id of that newest entry). Returns an empty
            list when no entries match.
        """
        repo_url = _normalize_repo_url(repo_url)
        condition, condition_params = self._destination_filter(
            workspace_id, channel, include_channels, workspace_scope)
        filters = [condition]
        params: list = list(condition_params)
        if repo_url:
            filters.append("repo_url = ?")
            params.append(repo_url)
        if branch:
            filters.append("branch = ?")
            params.append(branch)
        where = " WHERE " + " AND ".join(filters)

        grouped = self._conn.execute(
            "SELECT namespace, COUNT(*) AS count, MAX(created_at) AS latest "
            f"FROM entries{where} GROUP BY namespace ORDER BY latest DESC",
            params,
        ).fetchall()

        stats = []
        for row in grouped:
            # Resolve the id of the newest entry in this namespace. created_at
            # is an ISO-8601 string, so MAX()/ORDER BY DESC are lexicographically
            # correct; a tie just returns one of the simultaneous entries.
            id_row = self._conn.execute(
                "SELECT id FROM entries WHERE namespace = ?"
                + ("".join(f" AND {f}" for f in filters))
                + " ORDER BY created_at DESC LIMIT 1",
                [row["namespace"], *params],
            ).fetchone()
            stats.append({
                "namespace": row["namespace"],
                "count": row["count"],
                "latest_created_at": row["latest"],
                "latest_id": id_row["id"] if id_row else None,
            })
        return stats

    def branch_namespace_counts(self) -> dict:
        """Per-namespace counts of branch rows (``channel IS NULL``) only.

        This is what the unauthenticated health route reports, so it never
        reveals any workspace's channel activity.
        """
        cursor = self._conn.execute(
            "SELECT namespace, COUNT(*) FROM entries WHERE channel IS NULL "
            "GROUP BY namespace")
        return {row[0]: row[1] for row in cursor.fetchall()}
