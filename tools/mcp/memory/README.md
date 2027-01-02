# AR Memory Server

A centralized HTTP service providing persistent semantic memory for AI agents
working on the Almost Realism codebase. Entries are stored in SQLite with FAISS
vector indices for embedding-based similarity search.

ar-memory runs as a standalone HTTP server (typically via Docker) and is
accessed by ar-manager through the shared
`MemoryHTTPClient` in `tools/mcp/common/`.

## Architecture

```
┌─────────────────────────────────────────────────┐
│              ar-memory (HTTP)                    │
│                                                 │
│  REST API:                                      │
│    POST /api/memory/store     Store an entry    │
│    POST /api/memory/search    Semantic search   │
│    POST /api/memory/branch    Branch context    │
│    DELETE /api/memory/{id}    Delete by ID      │
│    GET  /api/memory/list      List entries      │
│    POST /api/memory/import    Bulk import       │
│    GET  /api/health           Health check      │
│                                                 │
│  SQLite + FAISS (single authoritative store)    │
└──────────────────────┬──────────────────────────┘
                       │ HTTP
                       │
              ┌────────┴────────┐
              │    ar-manager   │
              │ (agents + MCP)  │
              └─────────────────┘
```

## Running

### Docker (recommended)

ar-memory is defined as a service in `flowtree/runtime/controller/docker-compose.yml`:

```bash
docker compose -f flowtree/runtime/controller/docker-compose.yml up -d ar-memory
```

Data persists at `/Users/Shared/flowtree/memory-data/` on the host.

### Standalone

```bash
pip install -r requirements.txt
python server.py --http-only
```

## REST API

### POST /api/memory/store

Store a new memory entry with semantic embedding.

| Field | Type | Required | Description |
|-------|------|----------|-------------|
| `content` | string | Yes | The text content to store |
| `repo_url` | string | One destination | Repository URL (normalized to SSH form) |
| `branch` | string | One destination | Branch name |
| `workspace_id` | string | One destination | Workspace of a channel memory |
| `channel` | string | One destination | Channel name (see [Channels](#channels)) |
| `namespace` | string | No | Logical grouping (default: `"default"`) |
| `tags` | string[] | No | Tags for categorical filtering |
| `source` | string | No | Origin identifier |
| `origin_workstream_id` | string | No | Workstream that wrote the memory |
| `origin_job_id` | string | No | Job that wrote the memory |
| `origin_kind` | string | No | `agent`, `message`, `syndication` or `import` |

A memory has exactly one destination: a branch (`repo_url` + `branch`) or a
channel (`workspace_id` + `channel`), never both; anything else answers 400.
A channel outside the caller's workspace scope answers 403.

The response is the created entry, including `merged_count` (how many
near-identical source notes it stands for) and `merged_ids` (older
near-duplicates collapsed into it). See [Near-Duplicate Merging](#near-duplicate-merging).

### POST /api/memory/search

Semantic search by natural language query.

| Field | Type | Required | Description |
|-------|------|----------|-------------|
| `query` | string | Yes | Natural language search query |
| `namespace` | string | No | Namespace to search (default: `"default"`) |
| `limit` | int | No | Max results (default: 5) |
| `tag` | string | No | Filter to entries with this tag |
| `repo_url` | string | No | Filter by repository URL |
| `branch` | string | No | Filter by branch name |
| `channels` | object[] | No | `{workspace_id, channel}` pairs whose rows are unioned into the result |
| `channels_only` | bool | No | Search only `channels`, no branch rows |
| `include_channels` | bool | No | With no filter at all, include channel rows (default: excluded) |
| `exclude_origin_workstream_id` | string | No | Drop channel rows this workstream wrote |

A search with `channels` over-fetches candidates (eight times `limit`, at least
50), keeps the branch's own row on a distance tie, drops near-identical rows
(a branch row wins, else the newer), and reports `recall_truncated: true` when
the candidates ran out before `limit` hits were found.

### POST /api/memory/branch

Non-semantic lookup, newest first. Give exactly one selector: `repo_url` +
`branch`, `channels` (as for search, with `exclude_origin_workstream_id`), or
`origin_job_id` (with optional `origin_kind` / `exclude_origin_kind`).

| Field | Type | Required | Description |
|-------|------|----------|-------------|
| `repo_url` | string | Yes | Repository URL |
| `branch` | string | Yes | Branch name |
| `namespace` | string | No | Namespace (default: `"default"`) |
| `limit` | int | No | Max results (default: 20) |

### DELETE /api/memory/{entry_id}

Delete an entry by ID. Query param: `namespace` (default: `"default"`).

### GET /api/memory/list

List entries newest-first. Query params: `namespace`, `tag`, `limit`, `offset`,
`workspace_id`, `channel`, `include_channels`.

`GET /api/memory/namespaces` takes the same destination query params.

### POST /api/memory/import

Bulk import entries. Body: `{"entries": [...], "dedup_strategy": "skip"}`.
Entries without an `origin_kind` are recorded as `import`.

### GET /api/health

Returns server status, the namespace list and entry counts of branch rows
only, `workspace_count`, and whether authentication is on. It returns no rows
and needs no token.

### PUT /api/workspaces

Replace the registry of known workspaces. Body: `{"workspaces": [{"id", "name"}]}`.
The controller pushes it on startup and whenever a workspace changes. A
channel write naming an unknown workspace is refused.

### POST /api/workspaces/{old_id}/rename

Body `{"newId": "..."}`. Moves every channel row and the registry entry to the
new id; 404 for an unknown workspace. Both workspace routes accept only a
token whose scope is `"*"`; every other token gets 403.

## Channels

A channel is a name inside a workspace: `(workspace_id, channel)`. Names match
`^[a-z0-9][a-z0-9-]{1,62}$` after trimming and lower-casing; the prefixes
`ws-` and `job-` are reserved. The controller owns the channel registry
(creation, archiving, the per-workspace cap); this service owns the rows.

- **Merging.** A channel row merges with near-identical rows only in the same
  channel *and* from the same origin workstream, so one workstream cannot
  overwrite another's note. Syndication rows merge only with syndication rows.
- **Unfiltered reads.** A search, list or namespaces call naming no
  destination leaves channel rows out unless `include_channels` is set, so
  existing callers see what they saw before channels existed.

## Authentication and workspace scope

`AR_MEMORY_TOKEN_FILE` names a JSON file in the ar-manager token format:

```json
{"tokens": [
  {"value": "...", "label": "controller", "workspaceScopes": "*", "delegating": true},
  {"value": "...", "label": "qa-census", "workspaceScopes": ["T0123"], "delegating": false}
]}
```

When the file (or the legacy `AR_MEMORY_AUTH_TOKEN`, treated as a delegating
`"*"` token) is configured, every route but `/api/health` requires
`Authorization: Bearer <value>`.

A delegating token acts for someone else and states for whom in the
`X-AR-Workspace-Scopes` header (`*` or a comma-separated list). The claim
counts only with a valid `X-AR-Workspace-Delegation` header:
`v1.<expires>.<signature>`, where the signature is the hex HMAC-SHA256, keyed
by `AR_MEMORY_DELEGATION_SECRET`, of `v1`, the exact scope header value and
the expiry in Unix seconds, joined by newlines. A delegation may live at most
five minutes (plus a minute of clock skew). The secret is shared only by
ar-memory and the delegating services (ar-manager, the controller), so
holding a delegating bearer token alone does not let a caller choose its
workspaces. The effective scope is the token's scope intersected with the
verified claim.

The server fails closed. Each of these gets the empty scope:

- a delegating token that sends no claim;
- a claim with a delegation that is missing, malformed, expired, too
  long-lived, signed with another secret or signed for another scope;
- every delegated claim while `AR_MEMORY_DELEGATION_SECRET` is unset;
- every request while no token is configured.

A non-delegating token's header is ignored: it acts with its own configured
scope. A refused claim is logged with the token's label and the reason, never
the token, the delegation or the secret.

A channel row outside the effective scope is invisible: searches, lookups and
lists filter it out, a delete answers 404 (the same answer as a missing row),
and a store or import naming it answers 403. The workspace routes need the
unrestricted scope. Branch rows are not workspace-scoped.

How each caller authenticates:

| Caller | Token entry | Proof of scope |
|--------|-------------|----------------|
| Controller (`MemoryService`) | its own token, `"*"` | Non-delegating: none needed. Delegating (or the legacy shared token): signs `*` with `AR_MEMORY_DELEGATION_SECRET`. |
| ar-manager (`MemoryHTTPClient`) | delegating, `"*"` | Signs the scope of the caller it acts for. That is a job's workspace for an agent's HMAC job token, or the static token's `workspaceScopes`. |
| Agents | none | They reach memory only through ar-manager. |
| Scoped tools (QC census, backfill) | non-delegating, their workspaces | None. |

Clients (`tools/mcp/common/memory_auth.py`) read their token from
`AR_MEMORY_TOKEN`, falling back to `AR_MEMORY_AUTH_TOKEN`, and sign with
`AR_MEMORY_DELEGATION_SECRET` when it is set.

## Archived channels

The controller pushes each workspace's archived channel names with the
workspace set (`PUT /api/workspaces`, `archivedChannels` on each item). It
pushes at startup, after every workspace change and after every change to a
channel's archived flag. A store into an archived channel answers 409, and an
import entry naming one is reported in `errors`. Rows already in the channel
stay readable.

## Repo URL Normalization

All repository URLs are normalized to canonical SSH form on storage and query:

- `https://github.com/org/repo` → `git@github.com:org/repo.git`
- `git@github.com:org/repo` → `git@github.com:org/repo.git`

This ensures consistent matching regardless of which URL format callers use.
Existing entries are migrated automatically on server startup.

## Data Model

SQLite table `entries`:

| Column | Type | Description |
|--------|------|-------------|
| `id` | TEXT PRIMARY KEY | UUID |
| `namespace` | TEXT NOT NULL | Scope identifier |
| `content` | TEXT NOT NULL | The stored text |
| `tags` | TEXT | JSON array of tags |
| `source` | TEXT | Origin label |
| `created_at` | TEXT NOT NULL | ISO-8601 timestamp |
| `repo_url` | TEXT | Repository URL (SSH form) |
| `branch` | TEXT | Branch name |
| `merged_count` | INTEGER NOT NULL | How many near-identical source notes this entry stands for (1 when unmerged) |
| `workspace_id` | TEXT | Workspace of a channel row (also recorded on branch rows written by a known workstream) |
| `channel` | TEXT | Channel name; `NULL` for a branch row |
| `origin_workstream_id` | TEXT | Workstream that wrote the row |
| `origin_job_id` | TEXT | Job that wrote the row |
| `origin_kind` | TEXT | `agent`, `message`, `syndication` or `import` |

Table `workspaces(id, name)` holds the registry the controller pushes.

FAISS: One flat L2 index per namespace. Dimension is 384 for both default backends.

## Near-Duplicate Merging

A looping branch writes the same note over and over ("rule X failed again…",
"OOP review done … CLEAN"), which crowds out useful recall. `POST
/api/memory/store` merges these **at store time**: before indexing a new entry
it searches the namespace index for the nearest existing notes, post-filters to
the **same repository and branch**, and if one has a cosine similarity at or
above `NEAR_DUPLICATE_SIMILARITY_THRESHOLD` (default `0.97`) it keeps the new
(newest) entry and drops the older near-duplicate. The survivor's `merged_count`
records how many source notes it now represents, and the store response returns
`merged_count` plus the `merged_ids` that were collapsed.

Store-time merging (rather than a periodic compaction job) keeps the index free
of duplicates with bounded per-store work — the embedding is already computed
for indexing, so merging adds one nearest-neighbour search — and leaves no
window during which duplicates pollute recall. Distinct notes, and identical
text on a different branch or repository, are never merged. Similarity is
computed from the reconstructed index vectors, so it is correct whether or not
the embedder normalizes its output.

The `source` column carries a second meaning for entries written by the
Consultant's `remember` tool: instead of a plain origin label it holds
`{"original": ..., "user_source": ...}`, preserving the text the agent wrote
while `content` holds the Consultant's rewrite of it. The store treats the
column as opaque; the format is defined by
[`tools/mcp/common/memory_text.py`](../common/memory_text.py), which is also
what unwraps it so callers of the MCP servers see plain text and the author's
original by default.

## File Structure

```
tools/mcp/memory/
  server.py          # HTTP service entrypoint (the only mode)
  store.py           # SQLite metadata + FAISS vector indices + URL normalization
  http_api.py        # Starlette REST endpoints
  access.py          # Token file, delegation and workspace-scope checks
  embedder.py        # Embedder interface + backend implementations
  migrate.py         # Database migration utilities
  Dockerfile         # Container image for docker-compose
  requirements.txt   # Python dependencies
  data/              # Created at runtime (gitignored)
    memory.db        # SQLite database
    *.index          # FAISS index files (one per namespace)
    *.ids.json       # ID mappings (FAISS position -> SQLite rowid)
```

## Environment Variables

| Variable | Default | Description |
|----------|---------|-------------|
| `AR_MEMORY_DATA_DIR` | `tools/mcp/memory/data` | Directory for SQLite DB and index files |
| `AR_MEMORY_HTTP_PORT` | `8020` | HTTP server port |
| `AR_MEMORY_TOKEN_FILE` | (none) | Token file of scoped callers (see [Authentication](#authentication-and-workspace-scope)) |
| `AR_MEMORY_AUTH_TOKEN` | (none) | Legacy single bearer token, treated as a delegating `"*"` token |
| `AR_MEMORY_BACKEND` | `fastembed` | Embedding backend: `fastembed` or `sentence-transformers` |
| `AR_MEMORY_MODEL` | *(backend default)* | Override model name |
| `AR_MEMORY_MERGE_NEAR_DUPLICATES` | `1` | Merge near-identical memories on the same repo+branch at store time (`0`/`false`/`off` to disable) |
| `AR_MEMORY_NEAR_DUPLICATE_THRESHOLD` | `0.97` | Cosine-similarity floor above which two notes are merged; must be in `(0, 1]`, otherwise the default is used |

## Embedding Backends

| Backend | Library | Install Size | Default Model | Dimensions |
|---------|---------|-------------|---------------|------------|
| `fastembed` | fastembed (ONNX Runtime) | ~200 MB | `BAAI/bge-small-en-v1.5` | 384 |
| `sentence-transformers` | sentence-transformers (PyTorch) | ~1-2 GB | `all-MiniLM-L6-v2` | 384 |

## Recommended Namespaces

| Namespace | Purpose |
|-----------|---------|
| `decisions` | Design choices and their rationale |
| `bugs` | Issues encountered and their root causes/fixes |
| `context` | Codebase knowledge not captured in ar-docs |
| `progress` | Multi-session task tracking and next steps |
| `default` | General-purpose entries |
