---
status: proposed
created: 2026-12-19
closed:
tracker: [48ecf6be-4594-42c0-963c-e39f4337922b]
---

# Channels for FlowTree Memory and Messages

**Tracker task:** `48ecf6be`, "Channels for FlowTree memory and messages: workspace-scoped,
subscribable, syndicated". **Related plans:** `PLAN-20261218-java-mcp-servers.md` (on
`project/java-mcp-servers`, PR #1388). **Related task:** `8cf37320`, the memory QA round.

## Summary

Today every memory and every message belongs to one workstream, which means one repository and
one branch. Some knowledge is wider than that: a CI-health finding that matters to every branch
of every repository in a workspace, a running thread between two projects, or a digest of what a
fleet of workstreams did today. This plan adds **channels**:

1. A channel is a name inside a **workspace**. It has no repository and no branch.
2. Any agent in the workspace can store memories in a channel, send messages to it, and read from
   it.
3. A workstream can **subscribe** to channels. Their messages reach its mailbox. Their memories
   show up in its `memory_recall`, `workstream_context` and `consult` results as though they were
   its own.
4. A workstream can **syndicate** to channels. After each job, the consult model answers "what
   just happened?" about that job, and the answer is stored as a memory in each syndication
   channel.

The recommendation is to build channels now, in the current services, in six stages (§9). The
work is split so that most of the new logic lands in the Java controller, which already owns
workspaces, mailboxes, Slack and job completion. The Python changes are an additive storage
schema in ar-memory and declared parameters on existing ar-manager tools, each covered by a
contract case so the Java port carries them over (§8). Workspace isolation is enforced by
ar-memory itself, not only by ar-manager's tool code (§3). A syndicated summary can never cause
another syndication (§7.6).

## 1. How the system works today

### 1.1 The memory service (`tools/mcp/memory/`)

- **Storage.** `MemoryStore` in `tools/mcp/memory/store.py` keeps one SQLite table, `entries`,
  with the columns `id, namespace, content, tags, source, created_at, repo_url, branch,
  merged_count`. Each namespace has its own FAISS index file (`<namespace>.index`,
  `<namespace>.ids.json`). New columns are added by `_migrate_add_columns`, which already ran the
  additive migrations for `repo_url`/`branch` and later `merged_count`.
  `tools/mcp/memory/SCHEMA_EVOLUTION_PROPOSAL.md` proposes more columns (`origin`, `session_id`,
  `hit_count` and others) in the same additive style. None of them has been applied.
- **Namespaces.** A namespace must match `_NAMESPACE_RE` (`^[A-Za-z0-9._-]{1,64}$`) because it
  becomes part of a file name. `messages` is in `NON_SEMANTIC_NAMESPACES` (set by
  `AR_MEMORY_NON_SEMANTIC_NAMESPACES`). Those rows are stored in SQLite only and are read by
  branch and recency, never embedded.
- **Scoping.** Every scope filter is a `repo_url` + `branch` filter. `search` runs FAISS and then
  post-filters on tag, repository and branch, over-fetching `limit * 4` when a filter is present.
  `search_by_branch` is a plain SQL lookup ordered by `created_at`. Near-duplicate merging
  (`_find_near_duplicates`, cosine ≥ `NEAR_DUPLICATE_SIMILARITY_THRESHOLD`, default 0.97) only
  merges within the same repository and branch, and never merges a reformulated (dual-text)
  entry.
- **HTTP surface.** `tools/mcp/memory/http_api.py` (`create_http_app`) serves `/api/memory/store`
  (which requires `content`, `repo_url` and `branch`), `/api/memory/search`, `/api/memory/branch`,
  `/api/memory/namespaces`, `/api/memory/list`, `DELETE /api/memory/{id}`, `/api/memory/import`
  and `/api/health`.
- **Authentication.** There is one optional shared bearer token, `AR_MEMORY_AUTH_TOKEN` (read in
  `tools/mcp/memory/server.py`). The token carries no identity and no scope: whoever holds it can
  read and write everything. The controller's only writer, `MessageEndpointHandler`, sends **no**
  `Authorization` header. So either the deployed ar-memory runs with authentication off, or the
  controller's message archival fails on every message. Stage 0 checks which (§9).
  The controller is not the only caller without a token. The memory QA census
  (`tools/mcp/manager/eval/qc/memory_census.py`) and `tools/mcp/memory/backfill_qc_metadata.py`
  call `/api/health` and `/api/memory/list` with no `Authorization` header.
  `tools/mcp/memory/migrate.py` sends `AR_MEMORY_AUTH_TOKEN` when it is set. The census reads
  its per-namespace totals from `/api/health`'s `namespace_counts`.
- **Workspaces.** ar-memory does not know they exist. No column, endpoint or filter mentions one.

### 1.2 The ar-manager memory and consult tools (`tools/mcp/manager/`)

- **Clients.** All of these tools reach ar-memory through `MemoryHTTPClient`
  (`tools/mcp/common/memory_http_client.py`), created lazily by `server._get_memory_client`.
- **`memory_store`** (`memory_tools.py`) works out where a memory goes with
  `server._resolve_branch_context`, in this order:
  1. an explicit `repo_url` + `branch`;
  2. otherwise `workstream_id`, whose `repoUrl` and `defaultBranch` fill in what is missing (an
     explicit branch still overrides);
  3. otherwise the workstream bound to the request's HMAC temporary token
     (`_get_token_workstream_id`).

  The *resolved* repository and branch must then pass `_require_repo_in_scope`
  (`workspace_map.py`). `_archived_branch_error` refuses writes to archived rounds. When
  `reformulate` (or the repository setting `reformulateOnStore`) asks for it,
  `InferenceBackend.reformulate` rewrites the note and `store_dual` keeps both texts, using the
  wrapper format owned by `tools/mcp/common/memory_text.py`. Retrieval shows the original text by
  default.
- **`memory_recall`** turns `scope` into filters with `server._resolve_scope_context`:
  - `repo` is the repository on every branch;
  - `branch` is one branch;
  - `all` is everything. A workspace-scoped token that asks for `all` without naming a repository
    or workstream is refused, because memory entries carry no workspace and so there is nothing
    to filter on (the reason given in the comment above that refusal in `_resolve_scope_context`).

  It searches one namespace and, with `include_messages`, appends recent `messages` rows for the
  branch. It then grounds an LLM summary in documentation and the retrieved notes using
  `build_consult_prompt`.
- **`memory_namespaces`** wraps `/api/memory/namespaces` with the same scope resolution.
- **`workstream_context`** (`workstream_tools.py`) calls `search_by_branch` across all namespaces,
  newest first. It optionally merges `messages`, filters by `activity:` tags, can collapse
  enforcement loops (`loop_summary.py`), and adds commits, jobs and the pull request.
- **`consult`** (`memory_tools.py` → `consult_engine.ConsultTurn`):
  - Notes come from `consult_engine.search_memories`, which searches every semantic namespace the
    repository has written (up to `MAX_NAMESPACES`) with the same repository filter and merges
    them by distance.
  - `consult_tiers.tier` (`tools/mcp/common/consult_tiers.py`) tiers each note by its branch
    state relative to the caller (`B` current, `B'` branch-local, `C` historical, `C✗` stale).
  - `select_notes` ranks by tier, then the caller's own branch, then distance.
  - Conversations are bound to the token that started them (`consult_conversations.py`).
- **Inference.** `tools/mcp/common/inference.py` picks a backend from `AR_CONSULTANT_BACKEND`:
  Ollama, llama.cpp, OpenAI-compatible or OpenRouter, each with `AR_CONSULTANT_*` settings. The
  backend reports an unreachable model as a degraded `Synthesis` instead of raising. The prompt
  text lives in `tools/mcp/common/inference_prompts.py`.
- **Size.** `server.py` is at the 1600-line Python cap (`scripts/check-python-file-lengths.sh`),
  so new tools go in a new `*_tools.py` module (see `McpToolDiscovery.locateManagerSources`).

### 1.3 Messages and mailboxes

- **Sending.** `send_message` (`messaging_tools.py`) resolves the workstream and job (explicit
  arguments, then the request token, then the context variable, then the thread-local). It checks
  `_require_workstream_in_scope`, refuses archived workstreams, and POSTs
  `{text, sender, messageId, activity}` to `/api/workstreams/{ws}[/jobs/{job}]/messages`.
- **On the controller,** `MessageEndpointHandler.handle` does four things:
  1. appends to the workstream's mailbox (`MailboxRegistry.mailboxFor(ws).appendIfNew`, which
     de-duplicates by `messageId` within 15 minutes);
  2. archives the text through `storeMessageAsMemory`, in namespace `messages` under the
     workstream's `repoUrl` and `defaultBranch`;
  3. posts to the workstream's Slack channel, in the job's thread when there is one
     (`SlackNotifier.postMessageInThread`);
  4. returns the mailbox `seq`.
- **Mailbox storage.** A mailbox is a `WorkstreamMailbox`, persisted as
  `<dataDir>/mailbox/<workstreamId>.ndjson`. It keeps 7 days of messages (`RETENTION_MILLIS`),
  waits at most 120 s per read, and allows at most `MAX_WAITERS` = 32 waiters. It is keyed by
  workstream id alone.
- **Reading.** `await_message` composes long waits out of short `GET .../mailbox?since&wait`
  long-polls served by `MailboxEndpointHandler`. `mailbox_peek` reads the tail without blocking.
- **Slack.** Each workstream has exactly one Slack channel (`Workstream.channelId` /
  `channelName`), created at registration by `WorkstreamRegistrationHandler.findOrCreate`.
  `SlackListener.handleMessage` runs only for events that
  `FlowTreeController.registerEventHandlers` dispatches to it: `app_mention` events, and message
  events whose `channel_type` is `im` (direct messages, whose channel is not a workstream
  channel, so `findWorkstream` ignores them). In a workstream channel it therefore acts only on
  a message that mentions the bot. If that text begins `/task`, `/do` or `/run` followed by a
  prompt (for example `/do <@bot> fix it`), it goes to `handleCommand`, which submits a job.
  `/status` posts status, and `/cancel` only posts a "not yet implemented" notice. Otherwise
  the mention's prompt becomes a job. A message with no bot mention, including a bare `/do ...`,
  never reaches `handleMessage`. Nothing copies inbound Slack messages into a mailbox.
- **Name collision.** The word "channel" is already taken on the configuration surface:
  `workstream_register(channel_name=...)` names the Slack channel, and `WorkspaceEntry` has
  `defaultChannel`. The new parameters must not collide with these (§4.3).

### 1.4 Where workspaces exist

- **Controller.** Workspaces are defined in the `workspaces:` list of `workstreams.yaml`, as
  `WorkspaceEntry` objects with an `id`, optional Slack settings, `githubOrgs`, `secrets` and
  phase configuration. Each `Workstream` carries a `workspaceId`. `WorkspaceConfigHandler` serves
  `GET`/`POST /api/workspaces/{id}/config` and can **rename** a workspace, rewriting `workspaceId`
  on every workstream entry.
- **Tracker.** `tools/tracker/store.py` has a `workspace_id` on each project. Tasks, releases and
  artifacts are scoped through their project.
- **ar-manager auth.** In `tools/mcp/manager/auth.py`:
  - Static tokens carry `workspaceScopes`.
  - A job's `armt_tmp_` temporary token (minted by `SecretsRequestHandler.generateTemporaryToken`)
    resolves to a workstream. `workspace_map._workspace_for_workstream` then maps that workstream
    to its workspace, using the cached `GET /api/workstreams?includeArchived=true`. That workspace
    becomes the request's scope.
  - In multi-workspace mode, a workspace that cannot be resolved is refused.
- **Memory service.** Nowhere. It learns nothing of workspaces today; workspace isolation of
  memories is entirely ar-manager's repository-ownership check.

### 1.5 The job-completion path

- **Entry point.** Every terminal job event, whether it arrives from `StatusEventHandler` or is
  synthesised by `StuckJobScanner`, goes through `FlowTreeApiEndpoint.completeJob`. That method:
  1. records it (`JobLifecycleRecorder.recordTerminal`). A late event for a job the controller
     has already cancelled is rejected there and goes no further. A `CANCELLED` event itself is
     recorded and still reaches the listeners below, so a listener that must ignore cancelled
     jobs has to check the status itself;
  2. clears pending recovery;
  3. calls the workspace's completion listener (`NotifierRegistry.Fanout`: the `SlackNotifier`,
     `JobAlertNotifier`, and anything added with `NotifierRegistry.addCompletionListener`);
  4. runs `CompletionListenerFanout`, which submits wake-up jobs to `completionListeners`.
- **Wiring.** Listeners are wired in `CompletionListenerFanoutWiring.wire`.
- **What the event carries.** A `JobCompletionEvent` / `CodingAgentJobEvent` has:
  - the job id, status, description and prompt;
  - the target branch, commit hash and staged files;
  - pull-request URLs and the error message;
  - the blocked category and detail;
  - costs, turns and tokens;
  - a *count* of review memories stored.

  It carries no diff and no ids of the memories the job wrote.
- **No LLM in the controller.** Nothing in the controller calls an LLM or ar-manager after a job.
  `AR_MANAGER_URL` is only handed on to jobs. The consult engine and the inference backends exist
  only in ar-manager.
- **The ar-manager transport.** ar-manager runs FastMCP with `stateless_http = True` (`startup.py`),
  so a single JSON-RPC `tools/call` POST is a complete call.

### 1.6 Workstream configuration

- **Tools.** `workstream_register` and `workstream_update_config`
  (`workstream_config_tools.py`) send camel-case keys to `POST /api/workstreams` and
  `POST /api/workstreams/{id}/update`.
- **Controller.** `WorkstreamRegistrationHandler` reads them into `Workstream`.
  `WorkstreamConfig.WorkstreamEntry` mirrors the fields (`toWorkstream`, `populateFrom`) and
  `WorkstreamConfig.syncAndSave` writes `workstreams.yaml`.
- **Alignment tests.** `WorkstreamConfigSchemaAlignmentTest`, `McpToolWorkstreamConfigSurfaceTest`
  and `McpToolDiscoveryTest` keep the Python and Java sides aligned.
- **A list-valued example.** `completionListeners` is the existing list-valued field (CSV or JSON
  array, with a cycle check, and `hasField` to tell "unchanged" from "cleared"). It is the
  pattern the new fields follow.
- **Who may call them.** Both tools are in `McpConfigBuilder.EXCLUDED_AR_MANAGER_TOOLS`. Only
  dispatch-capable workstreams get them back (`DISPATCH_AR_MANAGER_TOOLS`).

## 2. Data model and storage

### 2.1 Channel identity

A channel is identified by **(workspace id, channel name)**. The workspace id is the controller's
`WorkspaceEntry.id`, the identifier the tracker and ar-manager scopes already use.

**Naming rules.**
- A name matches `^[a-z0-9][a-z0-9-]{1,62}$`: lower case, digits and hyphens, 2 to 63 characters.
- Input is case-folded and trimmed before it is checked; anything else is rejected, not
  rewritten.
- Names beginning `ws-` or `job-` are reserved, so a channel can never be mistaken for a
  workstream or job handle in a mixed list.
- The rule is defined once, in a `ChannelName` value type on the controller, and repeated as a
  constant in ar-memory and ar-manager. The regex is shared with ar-memory's namespace rule only
  in spirit, since a channel name never becomes a file name.

**The registry lives on the controller.** Workspaces, subscriptions, mailboxes and Slack all live
there, and the workspace rename already happens there. Channels are recorded in a
`ChannelRegistry` stored in the controller's data directory, in the same HSQLDB style as
`WorkstreamMetadataStore`, not in `workstreams.yaml`: agents create channels at run time, and
`workstreams.yaml` is operator configuration. Each record holds:
- the workspace id and name;
- `createdAt`, plus `createdBy` (the creating workstream and job);
- an optional `description`;
- an `archived` flag.

A cap of 200 live channels per workspace bounds growth. Hitting it is reported as an error naming
the cap; the cap is not raised automatically.

**Creation is implicit on first use, but visible.** The first `memory_store` or `send_message`
naming an unknown, well-formed channel creates it, and the response carries `channel_created:
true` so a typo is noticed at once rather than silently splitting a channel in two. `channel_list`
(§4.1) shows what exists. Archiving is an operator action. An archived channel stays readable and
refuses new writes, just as an archived workstream does. Renaming a channel is not offered in the
first version (§11, Q4).

### 2.2 Memories carry an origin and a single destination

A memory has exactly one **destination**: either a branch (as today) or a channel. It also records
its **origin**: the workstream and job that wrote it, and what kind of writer it was. These
columns are added to `entries`. All are nullable, and existing rows keep `NULL`:

| Column | Meaning |
|---|---|
| `workspace_id` | Workspace of the destination. Always set for a channel memory. Set from now on for branch memories whose workstream resolves to a workspace. `NULL` on legacy rows until the optional backfill (§2.4). |
| `channel` | Channel name when the destination is a channel, else `NULL`. |
| `origin_workstream_id` | Workstream of the writer, taken from the request token or an explicit argument. |
| `origin_job_id` | Job of the writer, from the request token. This is also what lets syndication find the memories a job wrote (§7.2). |
| `origin_kind` | `agent`, `message`, `syndication` or `import`. This plays the role of the `origin` column in `SCHEMA_EVOLUTION_PROPOSAL.md`, but with different values (see below). |

**A channel memory has `repo_url` and `branch` set to `NULL`.** Its origin repository and branch
are derivable from `origin_workstream_id`, and response payloads add them as `origin_repo_url` /
`origin_branch`. Keeping the destination single is what makes the migration safe. Every query
that names a repository or branch filters on those columns, so none of them can return a channel
memory by accident, and a branch's `workstream_context` stays exactly what it is today.

**Unfiltered reads are the exception.** `MemoryStore.search` treats `repo_url` and `branch` as
optional post-filters, so a search without them (`memory_recall(scope="all")` from an unscoped
token) returns every row. `MemoryStore.list_entries` (`GET /api/memory/list`) filters only on
namespace and tag, and `GET /api/memory/namespaces` without parameters counts every row. Once
channel rows exist (Stage 1 already writes one) these return them too: §3.2 hides other
workspaces' rows from a scoped caller, but a `"*"` caller, such as the QA census reading
`/api/memory/list`, sees all of them. Each of these three reads therefore excludes
`channel IS NOT NULL` rows unless the request asks for channels, and the Stage 0 replay set
includes unfiltered calls so the Stage 1 comparison covers them.

**Writes must accept a channel destination.** Today `/api/memory/store` answers 400 without
`repo_url` and `branch`, `/api/memory/import` rejects such an entry, `MemoryHTTPClient.store` and
`store_dual` declare both as required, and `MemoryStore.store` attempts a near-duplicate merge
only when both are set. Stage 1 changes the rule to "a branch (`repo_url` and `branch`) or a
channel (`workspace_id` and `channel`), never both", and gives channel rows the merge scope
below instead of skipping the merge.

**An agent that wants a note in both places stores it twice.** The two rows are de-duplicated on
read (§5.2). The single-destination rule is kept because a multi-destination row would make
delete, merge and scoping ambiguous.

**Indexes.** `(workspace_id, channel)` and `(origin_job_id)` are added next to
`idx_entries_repo_branch`.

**Near-duplicate merging is scoped by destination and origin.** Branch memories keep the current
repository and branch scope. Channel memories merge only within the same
`(workspace_id, channel, origin_workstream_id)`. `origin_kind = 'syndication'` rows merge only
with each other, so a loop's repeated summaries collapse without deleting an agent's own note.

The origin is part of the channel merge key because a merged row keeps a single origin. If two
workstreams' near-identical notes were merged into one row, it could carry the origin of the
caller's workstream, and the own-origin drop of §5.1 would then hide the other workstream's note
from that caller. Near-identical notes from different workstreams are still shown only once,
because read-time de-duplication (§5.2) collapses them.

**Relation to `SCHEMA_EVOLUTION_PROPOSAL.md`.** That proposal's `origin` column has a different
vocabulary (`interactive-remember`, `job`, `import`, `passthrough-fallback`) and defaults to
`'unknown'`, not `NULL`. Adopting it for `origin_kind` means picking one vocabulary and one
default. This plan uses its own values and a `NULL` default. The proposal also has a
`session_id` column ("the session/job that created the memory"), which is the same fact as
`origin_job_id`. The proposal must be updated in the same change so that neither `origin` nor
`session_id` becomes a second column for a fact this plan already records (§11, Q14).

**The FAISS layout does not change.** A namespace's index holds branch and channel rows alike;
scoping stays a post-filter (§5.1).

### 2.3 Channel messages

Channel messages are archived like workstream messages: namespace `messages`, non-semantic,
destination the channel. The live conversation is a **channel mailbox** on the controller.
`WorkstreamMailbox` is generalised to a `Mailbox` keyed by a `MailboxAddress`, which is either a
workstream id or a (workspace, channel) pair, rather than copied. `MailboxRegistry` stores channel
mailboxes at `<dataDir>/mailbox/channels/<workspaceId>/<name>.ndjson`, with the same 7-day
retention, waiter cap and `messageId` de-duplication. Each message records its sender, its origin
workstream and job, and its `activity`.

### 2.4 Migration of existing memories

- **Additive and in place.** `_migrate_add_columns` adds the columns above. Nothing is rewritten
  and no FAISS index is rebuilt. Every legacy row has `channel IS NULL`, so it is a branch memory
  exactly as before.
- **Proof that nothing changed.** Before Stage 1 deploys, a fixed set of 50 recall queries and 20
  `workstream_context` calls, chosen from real recent calls, plus the unfiltered reads of §2.2
  (a `"*"` search with no repository, `/api/memory/list` and `/api/memory/namespaces` with no
  parameters), is run against the live service and their result ids are saved. The same set is
  replayed after deployment. Identical ids and order is the acceptance criterion (§9, Stage 1).
- **Optional backfill of `workspace_id`.** A one-off script, in the style of
  `backfill_qc_metadata.py`, sets `workspace_id` on legacy rows whose `repo_url` is owned by
  exactly one workspace in the controller's workstream list. Rows whose repository belongs to
  several workspaces stay `NULL`. The script reports counts and is idempotent. Nothing depends on
  it in this plan. It is what would later let ar-memory, not only ar-manager, enforce workspace
  scope on branch memories (§11, Q9).

## 3. Workspace scoping

The requirement is that a token scoped to one workspace can **never** read or write another
workspace's channels. Today the only guard is ar-manager's tool code, and ar-memory would serve
any caller everything. Channels therefore get enforcement at the store, with ar-manager's checks
kept as a second layer.

### 3.1 ar-memory learns workspaces from the controller

The controller is the authority on workspaces. It **pushes** the workspace list to ar-memory with
`PUT /api/workspaces` (a body of `[{id, name}]`) at startup and after every change made through
`WorkspaceConfigHandler`. A rename is pushed as `POST /api/workspaces/{oldId}/rename {newId}`.
ar-memory rewrites `workspace_id` on `entries`, and the controller rewrites its `ChannelRegistry`
and channel mailbox directory, in the same operation that already rewrites `workspaceId` on
workstream entries.

A push, not a pull, keeps the existing dependency direction (the controller already calls
ar-memory, and ar-memory calls nothing) and means ar-memory does not need the controller to be up
to serve reads. ar-memory refuses a channel operation naming a workspace it has not been told
about.

### 3.2 Authenticated, scoped callers

1. **Authentication on, everywhere.** `AR_MEMORY_AUTH_TOKEN` is replaced by a token file in the
   ar-manager format (`AR_MEMORY_TOKEN_FILE`). Each entry has a `label`, a `workspaceScopes` list
   (or `"*"`), and a `delegating` flag. `MessageEndpointHandler` and the new controller callers
   send their token; today they send none (§1.1). So must every other direct caller named in
   §1.1: the QA census and `backfill_qc_metadata.py` gain a token argument, and `migrate.py`
   moves from `AR_MEMORY_AUTH_TOKEN` to a token from the new file. Without that, the first
   memory QA round after Stage 1 fails on its census.
2. **Delegating service tokens.** ar-manager and the controller hold delegating tokens. On each
   request they send `X-AR-Workspace-Scopes`, the scope of the caller they are acting for: the
   request token's workspace for a job, the static token's `workspaceScopes`, or `*` for an
   unscoped operator. ar-memory computes the effective scope as the token's scope intersected
   with the asserted scope. A non-delegating token's header is ignored. A delegating token
   without the header gets an empty scope, not the token's full scope.
3. **Every data endpoint enforces it.** ar-memory serves eight routes today
   (`create_http_app` in `http_api.py`). Seven of them read or write rows:
   `POST /api/memory/store`, `POST /api/memory/search`, `POST /api/memory/branch`,
   `GET /api/memory/namespaces`, `GET /api/memory/list`, `DELETE /api/memory/{id}` and
   `POST /api/memory/import`. These are the **seven scoped endpoints**. The eighth,
   `GET /api/health`, returns no rows, only per-namespace counts. From Stage 1 those counts
   (`namespaces`, `namespace_counts`, `total_entries`) cover legacy branch rows only
   (`channel IS NULL`), so an unauthenticated caller cannot watch a workspace's channel
   activity (§11, Q15). The two new routes, `PUT /api/workspaces` and
   `POST /api/workspaces/{oldId}/rename`, accept only a token whose `workspaceScopes` is `"*"`
   (the controller's), and refuse every other token with 403. A channel row whose
   `workspace_id` is not in the effective scope is invisible:
   - `search`, `branch`, `list` and `namespaces` filter it out;
   - `DELETE /api/memory/{id}` answers 404, the same answer as for a missing row, so there is no
     existence oracle;
   - `store` and `import` naming such a channel answer 403.

   Legacy branch rows (`channel IS NULL`) are unaffected in this plan, which is the "keep working
   unchanged" requirement. Extending store-level enforcement to them is §11, Q9.
4. **ar-manager keeps its own check.** The channel's workspace is never taken from the caller. It
   is the request's own workspace: the token's resolved workspace, or, for an unscoped static
   token, a required `workspace_id` argument. A scoped caller has nothing to pass, so it cannot
   name another workspace. Its channels are simply "the channels".
5. **A contract test per endpoint.** For each of the seven scoped endpoints of item 3, there are
   cases for a W1-scoped token against a W2 channel, an unscoped token, a delegating token
   without a header, and a non-delegating token with a forged header. The two workspace routes
   get cases for a `"*"` token (accepted) and a scoped token (403). These live with the
   ar-memory tests and are shaped so the Java plan's `ContractSuite` can run them as well.

## 4. Tool surface

Every new argument is a declared parameter in the tool's signature with a type, a default and a
docstring entry (`tools/mcp/CLAUDE.md`, Requirements 1–3). No value reaches a tool any other way.
Each new parameter gets an assertion in
`McpToolDiscoveryTest.managerToolParametersAreProperlyDeclaredInSignatures`. Each new tool is
added to the expected sets in `McpToolDiscoveryTest` and `test_server.py`, and is classified in
`McpConfigBuilder` as granted or excluded. The new tools live in a new
`tools/mcp/manager/channel_tools.py`, since `server.py` is at its cap.

### 4.1 Memory, message and mailbox tools

| Tool | Change |
|---|---|
| `memory_store` | `channel: str = ""`. When set, the destination is that channel in the caller's workspace instead of a branch. `repo_url`/`branch`/`workstream_id` then only describe the origin, and a channel together with an explicit `repo_url`/`branch` is rejected as ambiguous. The response adds `channel`, `workspace_id` and `channel_created`. Reformulation still follows the origin repository's `reformulateOnStore`. |
| `memory_recall` | `channel: str = ""` searches that one channel only. `include_subscriptions: bool = True` merges the resolved workstream's subscribed channels into a `repo` or `branch` scope search (§5.1). Each returned memory carries `channel` (or `null`) and its origin. |
| `memory_namespaces` | `channel: str = ""` counts namespaces within a channel. |
| `workstream_context` | `include_subscriptions: bool = True` merges subscribed-channel memories into the `memories` stream, each marked with `channel`. |
| `consult` | `include_subscriptions: bool = True`. Channel notes enter the evidence with their own tiering (§5.3). |
| `send_message` | `channel: str = ""`. When set, the message goes to the channel, not to the workstream. `job_id`/`workstream_id` still resolve the sender and the origin thread. The response carries the channel mailbox `seq`. |
| `await_message` | `channel: str = ""` waits on a channel mailbox directly. Without it, the workstream mailbox already contains subscribed-channel messages (§6.1). |
| `mailbox_peek` | `channel: str = ""`, the same for peeking. |
| `channel_list` (new, granted to agents) | Channels in the caller's workspace: name, description, created, archived, memory count, latest write, subscriber count. No arguments for a scoped caller. `workspace_id: str = ""` only for an unscoped token. |
| `channel_update` (new, excluded from agents) | `name`, `description`, `archived` and `workspace_id`, for operators. |
| `job_syndicate` (new, excluded from agents) | Called by the controller only, and enforced server-side by a new `syndicate` scope that job tokens never carry (§7.1). `workstream_id: str`, `job_id: str`. |

### 4.2 Workstream configuration

| Tool | New parameters |
|---|---|
| `workstream_register`, `workstream_update_config` | `subscribed_channels: str = ""` and `syndication_channels: str = ""`. Each is a comma-separated list or a JSON array of channel names in the workstream's own workspace, parsed the way `server._parse_completion_listeners` parses `completion_listeners` and then validated against the §2.1 naming rule (after removing a `subscribed_channels` entry's `+slack` suffix, §6.2). `server.py` is at its line cap (§1.2), so the parser goes in `channel_tools.py` rather than beside `_parse_completion_listeners`. They follow the `completion_listeners` convention on update: an empty string means "unchanged", and any non-empty value that parses to an empty list, such as `"[]"`, clears the list. |
| `workspace_update_config` | `syndication_daily_limit: int = -1` (summaries per workspace per UTC day, `-1` for unchanged) and `syndication_enabled: str = ""` (`"true"`/`"false"`, empty for unchanged), as a workspace-wide kill switch. |

On the controller these become `Workstream.subscribedChannels` / `syndicationChannels` and
`WorkspaceEntry.syndicationDailyLimit` / `syndicationEnabled`. They are added to `WorkstreamEntry`
(`toWorkstream` and `populateFrom`) and to `WorkspaceEntry.appendPublicConfigJson`, and they are
covered by `WorkstreamConfigSchemaAlignmentTest`. Naming a channel that does not exist creates it,
under the rules of §2.1. Naming a channel in another workspace is impossible, because names are
resolved in the workstream's own workspace.

### 4.3 Names

The concept stays "channel", as the owner named it. On tools where Slack channels already appear
(`workstream_register`, `workspace_update_config`), the parameters say `subscribed_channels` and
`syndication_channels`, never a bare `channel`. Every docstring that takes one says "a FlowTree
memory channel, not a Slack channel". §11, Q1 asks whether the owner prefers a different word.

## 5. Subscription semantics: memories

### 5.1 Recall

**One query.** When a workstream is resolved (explicitly or from the token) and
`include_subscriptions` is true, `memory_recall` sends one `search` request. Its filter is the
union of:
- the existing repository/branch scope;
- `(workspace_id, channel) ∈ subscriptions`.

ar-memory's `search` gains a `channels` list so the union is evaluated in one FAISS pass, instead
of two queries that would each embed the query and over-fetch.

**Over-fetch.** The current `limit * 4` over-fetch is too small once the filter admits rows from
several destinations. Stage 3 raises it to `max(limit * 8, 50)` for subscription queries and
reports when the over-fetch was exhausted before `limit` hits were found (`recall_truncated`).

**Ranking.** "As if they were its own" is taken literally: results are ordered by distance alone,
own and channel together. Two rules apply:
- **Ties go to the workstream's own memory.**
- **A channel memory whose `origin_workstream_id` is the caller's own workstream is dropped.** It
  is a copy of what the workstream already has; this matters most for its own syndicated
  summaries.

Whether channel notes crowd out own notes is measured by the memory QA round (§10) before any
quota is added.

### 5.2 De-duplication

Results are de-duplicated before they are cut to `limit`:
- by id;
- then by near-identity, using cosine similarity at or above the store's merge threshold
  (`NEAR_DUPLICATE_SIMILARITY_THRESHOLD`). ar-memory does this on the result set. `search` keeps
  only FAISS positions and distances today, not vectors, so it fetches each hit's vector with
  `index.reconstruct` (the indexes are `IndexFlatL2`), as `_find_near_duplicates` already does.
  Of a near-identical pair, the workstream's own row is kept; otherwise the newer row is kept.

The pair an agent creates by storing the same note to its branch and to a channel therefore
appears once.

**Reformulated rows.** A reformulated (dual-text) row is indexed by its rewrite, which is why
store-time merging never merges one (§1.1). Read-time de-duplication only hides a row from one
result set, so it may compare them, but two separate rewrites of the same note need not land
within the threshold of each other. With reformulation on (`reformulateOnStore`), a note stored
to both a branch and a channel can therefore still appear twice. Stage 3 acceptance 5 is run
with the origin repository's real `reformulateOnStore` setting so this case is measured, not
assumed away.

### 5.3 `workstream_context` and `consult`

**`workstream_context`.** Subscribed-channel memories are interleaved by recency, capped at half
of `limit`, so a busy channel cannot push the branch's own narrative out of a context call.
`loops` detection runs over the branch's own memories only.

**`consult`.** `search_memories` adds the subscribed channels to each namespace search, through
the same union filter. `consult_tiers.tier` gains a channel rule, since a channel note has no
branch state. Without one, a channel note falls through to `C` ("branch state unknown") at any
age: `BranchStateResolver.resolve` returns an empty `BranchState` for an empty branch, and `tier`
ends on that case. The rule is:
- a channel note is recognised by its `channel` field, before any branch-state case;
- the stale and changed-names checks apply only when the note's origin repository is the
  repository of the consult snapshot (below);
- a channel note inside the recency window (`RECENCY_WINDOW_DAYS`, 45 days) is `B` (current);
- an older channel note is `C` (historical).

**Notes from other repositories.** A workspace spans several repositories, so a subscribed
channel holds notes written about code the consult snapshot does not contain.
`classify_mentions` already leaves another repository's slash-bearing paths unchecked, but it
checks every UpperCamel type name (other than its `PROPER_NOUNS`) and every bare
`*.java`/`*.sh`/`*.py`/`*.md`/`*.yml`/`*.yaml` file name against the snapshot. A note naming its own repository's classes, written before the snapshot was built
(`tier` judges only those notes stale on an absence), would therefore be tiered `C✗`, and
`select_notes` keeps at most one historical or stale note. So for a channel note whose
`origin_repo_url` differs from the snapshot's repository, mentions are treated as unchecked, as
`classify_mentions` does without an index. Stage 3 acceptance 6 checks this (§11, Q17).

`select_notes` needs no new key to rank channel notes after the caller's own branch within a
tier: its `own` key is 0 only when the note's `branch` equals the caller's, so a channel note
(`branch` is `NULL`) already ranks with other branches' notes, by distance. Ranking channel notes
ahead of other branches' notes would make `own` a three-level key; this plan does not propose it.

## 6. Subscription semantics: messages

### 6.1 Delivery

Sending to a channel works like this:
1. The controller (a new `ChannelMessageHandler` beside `MessageEndpointHandler`) appends the
   message to the **channel mailbox**.
2. It archives the message to ar-memory, with the channel as destination.
3. It **fans the message out**, appending a copy to the mailbox of every live (non-archived)
   subscribed workstream except the sender's own. Each copy is tagged with its `channel` and
   origin. Its `messageId` is derived from the channel message's id, so a retried send cannot
   double-deliver.

This means `await_message` and `mailbox_peek` on a workstream see channel traffic with no change
to their protocol or cursors. Each message carries `channel` so the agent can tell it from
traffic on its own workstream. The copies are not archived again; the channel archive is the
record.

**Fan-out on write** was chosen over merged reads (one cursor per mailbox in `await_message`)
because it keeps the `since`/`next_since` contract a single integer, which every agent prompt and
the Java port depend on.

**Interaction with live delivery.** `PLAN-20261127-mailbox-stream-json-delivery.md` (completed)
designed pushing mailbox messages into a running session as stream-json user turns. Only the
runner plumbing landed (`AgentRunRequest.deliverMailboxToSession`, default off); the pump that
would read the mailbox and write to the session was never built, so today every mailbox message
is pulled. If that pump is built later, fanned-out channel copies would be pushed with everything
else, and a busy channel would interrupt every subscribed running job. Whoever builds it must
decide whether channel copies (recognisable by their `channel` field) are excluded (§11, Q16).

### 6.2 Slack

**Off by default.** A channel message is not posted to any Slack channel. A subscription can opt
in: `subscribed_channels` entries may carry a `+slack` suffix (`ci-health+slack`), and then the
copy is posted to that workstream's Slack channel as a bot message. A suffix is used rather than
a second parameter so the subscription and its delivery option cannot get out of step. Stage 4
also verifies that a bot-posted message is never turned into a job by
`SlackListener.handleMessage`. In a workstream channel that method sees only `app_mention`
events. It submits a job for a mention with a prompt, and for a mention whose text begins
`/task`, `/do` or `/run` (§1.3). The copy's text is whatever an agent anywhere in the workspace
sent to the channel, so it can contain a bot mention, and begin with `/do`, by accident or on
purpose. A copy with no bot mention never produces an `app_mention` event, so a test that uses
one proves nothing.
A guard already exists one level up: the `app_mention` and DM handlers that
`FlowTreeController.registerEventHandlers` registers drop an event whose `user` equals the
connection's `botUserId`. That guard compares the `user` field only, and an event with no
`user` passes it. So Stage 4 must test the guard against a copy posted exactly the way
`SlackNotifier` will post it. It uses two texts that both mention the bot: one that begins with
the mention, and one that begins with `/do` and mentions the bot later. If such an event can
arrive without the bot's user id, Stage 4
extends the guard (for example to the event's `bot_id`). It does not add a second check inside
`SlackListener`.

### 6.3 Limits

| Limit | Value | Behaviour at the limit |
|---|---|---|
| Subscriptions per workstream | 20 | Configuration rejected with an error naming the limit. |
| Subscribers per channel | 50 | Further subscriptions rejected. |
| Channel message size | `MAX_CONTENT_LEN` (100,000 characters, ar-manager's `config.py`), as `send_message` | Rejected. |
| Channel sends per workstream per minute | 30 | `ok=false` with a retry-after. Fan-out multiplies writes, so channel sends get their own limit. |

The size limit is the one `send_message` already applies in ar-manager. The other three are new
named constants on the controller, which also enforces the size limit so a direct POST to the
channel route cannot exceed it.

## 7. Syndication

### 7.1 Trigger point

1. **The listener.** A `SyndicationListener implements JobCompletionListener` is registered with
   `NotifierRegistry.addCompletionListener` on **the endpoint's own registry**, the private
   `notifiers` field that `FlowTreeApiEndpoint` builds in its constructor and that `completeJob`
   calls. That registry has no accessor today, so Stage 5 adds one, or a
   `FlowTreeApiEndpoint.addCompletionListener` that delegates to it.
   `CompletionListenerFanoutWiring.wire` is *not* the place to register it, even though it is
   where the other post-completion wiring lives. `wire` builds a second `NotifierRegistry` of its
   own, which it hands to `CompletionListenerFanout.bind`. `completeJob` never calls that
   registry's completion listener, so a listener added there would never run. No production
   code calls `addCompletionListener` yet; the only listener added that way is the
   `JobAlertNotifier` that the `NotifierRegistry` constructor registers itself.
2. **Which events it acts on.** Its `onJobCompleted` does nothing unless:
   - the workstream has `syndicationChannels`;
   - the workspace has `syndicationEnabled`;
   - the event status (`JobCompletionEvent.Status`) is `SUCCESS`, `FAILED`, `DEGRADED` or
     `BLOCKED`. `CANCELLED` events, which do reach completion listeners (§1.5), and the
     non-terminal `SUBMITTED` and `STARTED` are skipped.
3. **It never blocks completion.** It hands the work to a bounded single-thread executor (queue of
   100; the oldest entry is dropped with a log line when full) and returns at once.
   `completeJob` is never delayed by syndication.
4. **The call to ar-manager.** The executor calls ar-manager's `job_syndicate` tool with one
   stateless JSON-RPC `tools/call` POST to `AR_MANAGER_URL`, passing `workstream_id` and
   `job_id` as arguments.
5. **Only the controller can make that call.** A job's own temporary token is not enough, and
   cannot be:
   - **Exclusion is not a gate.** "Excluded from agents" means only that the tool is left out of
     the agent's client-side allowlist (`McpConfigBuilder.EXCLUDED_AR_MANAGER_TOOLS`, mirrored by
     `EXCLUDED_TOOLS` in `tools/mcp/manager/tool_capabilities.py`). ar-manager itself does not
     refuse an excluded tool. A running agent holds an `armt_tmp_` token for its own job and
     `AR_MANAGER_URL`, so it could POST `tools/call job_syndicate` directly.
   - **A job token carries every scope but `pipeline`.** `auth._validate_temp_token` grants
     `read`, `write`, `submit`, `github`, `memory-read` and `memory-write`. If the controller
     called with a temporary token minted by `SecretsRequestHandler.generateTemporaryToken`, its
     call would be indistinguishable from an agent's on the same job. Such a direct call would
     skip the controller's idempotency table and daily limit (§7.3) and could store
     agent-written text under `origin_kind = 'syndication'`, the one kind §7.6 excludes from the
     evidence.

   So `job_syndicate` requires a new scope, `syndicate`, which `_validate_temp_token` never
   grants. It is held only by one static token in ar-manager's token file, issued to the
   controller (new configuration, e.g. `AR_MANAGER_SYNDICATION_TOKEN` on the controller).
   ar-manager then checks the arguments itself rather than trusting the caller: the job must
   exist on the named workstream and be terminal. The destination workspace comes from
   `workspace_map._workspace_for_workstream`, never from an argument. ar-memory's delegation
   (§3.2) then confines the writes to that workspace.

   As a second layer, `job_syndicate` skips every channel that already holds an
   `origin_kind = 'syndication'` row for this job with the same `prompt:<version>` tag, and makes
   no model call when every channel does. The controller's idempotency table is then an
   optimisation, not the only guard against repeats, and the §7.4 retry still fills in a channel
   whose first store failed.

6. **Why ar-manager does the work.** This keeps one consult engine and one inference
   configuration. The controller does not grow a second LLM client. When ar-manager moves to
   Java, `job_syndicate` ports with the rest of Stage 7e of the Java plan, and its contract cases
   come along.

### 7.2 What the consult model sees

`job_syndicate` assembles a bounded evidence list, about 12,000 characters at most, and runs a
`ConsultTurn` variant whose retrieval step is replaced by these job facts. Documentation
retrieval is off; the job, not the corpus, is the subject. The evidence is:

| Evidence | Source | Bound |
|---|---|---|
| Description and prompt | `GET /api/jobs/{jobId}` (`JobQueryHandler.getJob`, the record `workstream_get_job` reads), extended as below | The prompt is truncated to 3,000 characters. |
| Outcome | Status, error message, blocked category and detail, turns, cost | — |
| Change | Commit hash, staged-file list, a GitHub diff *stat* (files, insertions, deletions) from the compare API through `github_api.py`, and the commit message | At most 40 files listed; no patch text. |
| Pull request | URL, title, state | — |
| Memories written | `origin_job_id = job`, **excluding `origin_kind = 'syndication'`** | The 10 newest, 600 characters each. |
| Messages sent | The job's messages from the workstream mailbox (`jobId` match) | The 10 newest, 400 characters each. |

**The job record lacks part of this today.** `JobQueryHandler.jobEventToJson` returns the job's
status, description, timestamps, target branch, commit hash, pull request URL, error message,
blocked category and detail, and total cost. It returns no prompt, no staged-file list and no
turn count. Worse, `JobQueryHandler.getJob` prefers the event that `JobStatsStore.rowToEvent`
rebuilds from the `job_timing` row, and falls back to the in-memory event
(`NotifierRegistry.findJob`) only when there is no row. That table persists the description
and `num_turns` but neither the prompt nor the staged files. So on a controller with its stats
store open, the prompt and staged files are not reachable through this route even right after
completion. Stage 5 must add `prompt`, `stagedFiles` and `numTurns` to the route, either by
merging in the in-memory `CodingAgentJobEvent` when the controller still holds it or by
persisting the two missing facts (§11, Q18). The alternative, the controller passing these
facts as `job_syndicate` arguments, is rejected: it is exactly the caller-supplied content
§7.1, item 5 refuses to trust.

The question is fixed and versioned (`SYNDICATION_PROMPT_VERSION`) in
`tools/mcp/common/inference_prompts.py`, next to the consult and reformulation prompts:

> In at most six sentences, say what this job set out to do, what it actually did (code changed,
> pull request, decisions recorded), how it ended, and what is left open or was learned that other
> work in this workspace should know. Cite evidence items by ID. Do not speculate beyond the
> evidence. If the job did nothing of substance, answer exactly `NOTHING-TO-REPORT`.

The answer goes through the existing citation verifier (`tools/mcp/common/citation_verifier.py`).
Sentences marked `[unsupported]` are removed before storing, and an answer with no supported
sentence is not stored. `NOTHING-TO-REPORT` stores nothing.

### 7.3 Cost and rate controls

**What one call costs.** Each summary is one synthesis: input bounded as in §7.2, `max_tokens`
600, and no revision round. Consult's revision pass is skipped, because a summary that fails
verification is trimmed, not rewritten.

**Limits.**
- At most one summary per job, enforced by an idempotency key `(job_id, prompt_version)` recorded
  in a small table in the controller's data directory. A replayed completion event does not
  summarise twice.
- A per-workspace daily limit, `syndicationDailyLimit` (default 200), counted by the controller
  before it calls ar-manager. Over the limit, the job is skipped with one log line, and one
  warning per workspace per day is raised on the alert bus (`ConsoleFeatures.alert`), the bus
  that `JobAlertNotifier` delivers through. `JobAlertNotifier` itself only turns completion
  events into alerts and has no method for other warnings, so `SyndicationListener` raises its
  own.
- The same summary is stored to every syndication channel: one model call, N writes.

**Recording.** The outcome (`stored`, `nothing`, `skipped-limit`, `failed`) and the synthesis
cost are recorded against the job in `JobStatsStore`, so syndication spend shows in the existing
throughput and cost reports. `JobStatsStore` has no place for them today. Its cost side tables,
`job_runner_cost` and `job_model_cost`, hold what the job's own agent runs spent, and
`rowToEvent` loads them into the job's event. A syndication row in either table would
therefore be counted as the job's own spend. Stage 5 adds a separate table keyed by job id for
the outcome and the synthesis cost, and the reports sum it as its own line.

### 7.4 Failure handling

**A failed summary never fails the job, delays it, or changes its status.**

- **Every exception is contained.** `SyndicationListener` catches everything. The job's status
  was recorded before the listener ran (`completeJob` order, §1.5).
- **One retry.** A failed call is retried once after 60 s, then recorded as `failed` with a short
  reason.
- **Repeated failures alert once.** Three consecutive failures in a workspace raise one alert
  on the same alert bus (§7.3).
- **A degraded inference backend means no summary.** If the backend is degraded, `job_syndicate`
  returns `ok=false, degraded=true` and stores nothing. The passthrough guard
  (`MemoryStore.is_passthrough_dump`) would refuse such content anyway.
- **Channel by channel.** A store failure on one channel does not stop the others, and the result
  lists each channel's outcome.

### 7.5 Provenance

A stored summary has:
- namespace `syndication`;
- `origin_kind = 'syndication'`;
- `origin_workstream_id` and `origin_job_id` set to the summarised job;
- tags `syndicated`, `status:<status>` and `prompt:<version>`;
- `source` set to the backend and model name that wrote it.

The content ends with a fixed footer naming the workstream's branch, the job status and the pull
request URL, so a reader of the channel can follow it back without a second lookup.

### 7.6 Loop prevention

A syndicated summary must never cause another syndication. Six independent rules guarantee it:

1. **Only job completion triggers syndication.** Storing a memory or sending a message never
   does.
2. **`job_syndicate` is not a job.** It submits nothing and completes nothing, so it cannot
   produce a completion event.
3. **Syndication writes memories only.** It sends no message, writes to no mailbox, posts nothing
   to Slack, and wakes no listener.
4. **Subscriptions never submit jobs.** Channel messages reach mailboxes, and optionally Slack as
   bot posts (§6.2). Nothing wakes a workstream because a channel changed.
5. **The prompt never sees earlier summaries.** It excludes `origin_kind = 'syndication'`
   memories, so a summary cannot be built from a summary even when a workstream both subscribes
   and syndicates to the same channel. Recall also drops channel memories that originate from the
   caller's own workstream (§5.1).
6. **Repeats are bounded.** The `(job_id, prompt_version)` idempotency key and the daily limit
   bound the worst case even if a rule above were broken by a later change.

Stage 5 demonstrates this on the live system with a workstream that subscribes and syndicates to
the same channel (§9).

## 8. Language and placement

The owner has ruled that Python is unsuitable for production, and
`PLAN-20261218-java-mcp-servers.md` moves the MCP servers to Java. Three facts from that plan
decide the timing:

- **ar-memory is not ported.** It treats ar-memory and ar-tracker as plain REST services, out of
  scope, and leaves them for its own open question Q6.
- **The memory and consult tools are ported last.** They move to Java in Stage 7e, the last
  sub-stage, about four weeks long. On that plan's own estimates (Stages 0–3 about 7.5 weeks,
  then Stage 7 about 13 weeks), 7e starts about 16 weeks in and ends about 20 weeks in, before
  the Stage 8 cut-over and its soak. The Java service is not deployed for agents until 7e is
  done.
- **The port is meant to be strict-parity.** Its Q13 recommends keeping tool names and schemas
  unchanged during the port, and it verifies each tool with a `ContractSuite` that runs every
  case against both the Python and the Java implementation.

So channels cannot be built *as part of* the port without breaking the parity rule it recommends.
Building them *after* the port would hold the feature, and the memory QA round that wants to
measure it, for about half a year.

**Recommendation: build channels now, before Stage 7 of the port starts (its first sub-stage, 7a,
already ports `workstream_context` and the workstream configuration tools), placed to keep the
Python share small and portable.**

- **Java first, wherever a Java home exists.** The following go in `flowtree/runtime`, which is
  Java already and not part of the port at all:
  - the channel registry;
  - workspace push and rename;
  - channel mailboxes and fan-out;
  - Slack delivery;
  - subscription and syndication configuration;
  - `SyndicationListener` with its limits and idempotency.

  That is most of the feature.
- **ar-memory changes are schema and filters only.** These are the new columns, the `channels`
  search filter, workspace push, scoped tokens and the result-set de-duplication. They are what
  any future port of ar-memory (the Java plan's Q6) would carry. Each endpoint change gets a
  contract case runnable by `ContractSuite`.
- **ar-manager changes are declared parameters plus one module.** `channel_tools.py` holds
  `channel_list`, `channel_update` and `job_syndicate`. Every changed or new tool gets contract
  cases: success, each error branch, scope-denied, token-resolved and explicit-override. The Java
  port therefore receives channels as part of the baseline it must match, not as a divergence.
  The port has to redo three new tools and new parameters on eleven existing ones: the eight
  memory, message and mailbox tools of §4.1 and the three configuration tools of §4.2.
- **Coordination.** The port has no single contract baseline. Each of its Stage 7 sub-stages
  writes the contract tests for its own tools against the Python implementation, and channels
  touch three of them:
  - **7a**, the `workstream_*` tools: `workstream_context`, `workstream_register` and
    `workstream_update_config`;
  - **7d**, messaging and workspace tools: `send_message`, `await_message`, `mailbox_peek` and
    `workspace_update_config`;
  - **7e**, `memory_store`, `memory_recall`, `memory_namespaces` and `consult`.

  The 7a tools are the binding constraint, because 7a is the first sub-stage. Each tool's channel
  parameters should be merged before the sub-stage that ports it starts. For any tool whose
  sub-stage gets there first, channels are added to both implementations in the same change.
  Stage 0 confirms which case applies (§11, Q10). The port's Stage 3 only builds the
  `ContractSuite` tooling and records no tool baselines.

## 9. Stages

Every stage ends with a demonstration on the **live deployed system**: the production controller,
ar-memory and ar-manager, with real job tokens. Unit and contract tests are required as well, but
they do not satisfy the acceptance criteria on their own. Each demonstration is recorded as a
dated note on this workstream, with the calls made and the responses received.

### Stage 0: decisions and deployment facts

**Deliverables:**
- The owner's answers to §11.
- A check of whether the deployed ar-memory has `AR_MEMORY_AUTH_TOKEN` set, and, if it has,
  whether message archival has been failing (`MessageEndpointHandler` sends no bearer).
- The baseline replay set of 50 recall queries and 20 context calls (§2.4), captured and stored.
- Agreement with the Java-port workstream on ordering (§8).

**Acceptance:** this plan is `approved`; the auth fact is recorded with evidence (a request
against the deployed service and its response); the baseline file exists.

### Stage 1: ar-memory learns workspaces and enforces them

**Deliverables:**
- The `entries` columns and indexes (§2.2).
- ar-memory's store and import accept a channel destination in place of `repo_url`/`branch`,
  with the channel near-duplicate merge scope, and the unfiltered search, list and namespaces
  reads exclude channel rows unless asked for them (§2.2). Acceptance 2 below writes a channel
  row, so both are needed in this stage.
- `PUT /api/workspaces` and the rename endpoint.
- The token file with `workspaceScopes` and `delegating` (§3.2).
- Scope enforcement for channel rows on the seven scoped endpoints, and the `"*"`-only rule on
  the two workspace routes (§3.2, item 3).
- The controller pushes workspaces at startup and on change, and sends its bearer from
  `MessageEndpointHandler`.
- The QA census, `backfill_qc_metadata.py` and `migrate.py` authenticate with a token from the
  new file (§3.2, item 1).
- `/api/health` counts only rows with `channel IS NULL` (§3.2, item 3).
- ar-manager's `MemoryHTTPClient` sends the delegating token and `X-AR-Workspace-Scopes`.
- `origin_workstream_id`, `origin_job_id` and `origin_kind` are recorded on every new memory.
- The contract cases of §3.2.

**Acceptance on the live system:**
1. `GET /api/health` reports the number of workspaces it has been told about, matching the
   controller's count. It reports the count, not the ids, because health answers without
   authentication and an unauthenticated caller should not be able to enumerate workspaces
   (§11, Q15).
2. With a token scoped to a test workspace, a call to each of the seven scoped endpoints (store,
   search, branch lookup, namespaces, list, delete and import) against a channel row of the main
   workspace is refused (403 or 404) or, for the read endpoints, returns no channel rows. The
   same calls with the main workspace's scope succeed. Stage 1 has no channel tools yet, so the
   channel row is written directly through ar-memory with the controller's token.
3. The Stage 0 replay set returns identical ids in identical order.
4. A message sent by a live job is archived (visible in `workstream_context`) with authentication
   on.
5. A memory stored by a live job carries its `origin_job_id`.
6. The memory QA census runs to completion against the live service with authentication on.

### Stage 2: channel memories

**Deliverables:**
- The controller `ChannelRegistry` and its endpoints.
- `memory_store(channel)`, `memory_recall(channel)`, `memory_namespaces(channel)`,
  `channel_list` and `channel_update`.
- Implicit creation with `channel_created`.
- Archiving.
- The naming rules.
- The `McpConfigBuilder` classification and discovery tests.

**Acceptance on the live system:**
1. A job on workstream A stores a memory to a new channel and sees `channel_created: true`.
2. A job on workstream B, a different repository in the same workspace, recalls it with
   `memory_recall(channel=...)`, and `channel_list` shows the channel with one memory.
3. A job in another workspace gets no result for the same name and cannot store into the first
   workspace's channel.
4. An archived channel refuses a store and still serves a recall.

### Stage 3: memory subscriptions

**Deliverables:**
- `subscribed_channels` on the configuration tools and the controller.
- The union search filter and the larger over-fetch in ar-memory.
- Merging in `memory_recall`, `workstream_context` and `consult`.
- Channel tiering.
- De-duplication (§5).

**Acceptance on the live system:**
1. Workstream B subscribes to a channel holding a known memory. A plain `memory_recall` (no
   `channel`) from a job on B returns it, marked with `channel`.
2. `consult` lists it in `related_memories` with a tier.
3. `workstream_context` includes it.
4. Workstream C, which is not subscribed, sees none of these.
5. A note stored by B to both its branch and the channel appears once in B's recall.
6. A channel note written inside the recency window but before the consult snapshot was built,
   by a workstream on another repository and naming that repository's own classes, is tiered
   `B` in a `consult` from B, not `C✗`.

### Stage 4: channel messages

**Deliverables:**
- The generalised `Mailbox`/`MailboxAddress`.
- Channel mailboxes.
- `send_message(channel)`, `await_message(channel)` and `mailbox_peek(channel)`.
- Fan-out to subscribers.
- `+slack` opt-in.
- The limits of §6.3.
- The test of the existing bot-event guard in `FlowTreeController.registerEventHandlers` against
  copies posted as `SlackNotifier` posts them, and its extension if the test shows a gap (§6.2).

**Acceptance on the live system:**
1. Two concurrently running jobs on different workstreams, both subscribed to a channel, exchange
   three messages through it using only `send_message(channel=...)` and their own workstream's
   `await_message`.
2. `mailbox_peek(channel=...)` shows the whole exchange.
3. The `+slack` subscriber's Slack channel shows the copies, and the other subscriber's does not.
4. No job is submitted as a result of any of those Slack posts, including a channel message whose
   text begins with `/do` and mentions the bot later, and one that begins with a mention of the
   bot. A copy that does not mention the bot does not count toward this criterion, because it
   never reaches `SlackListener.handleMessage`.

### Stage 5: syndication

**Deliverables:**
- `syndication_channels` and the workspace switches.
- `SyndicationListener` with its executor, idempotency and limits, registered on the
  endpoint's own `NotifierRegistry` through a new accessor (§7.1, item 1).
- `job_syndicate` with its evidence assembly, prompt, verification, storage and provenance.
- The `syndicate` scope, the controller's ar-manager token, and the server-side repeat check
  (§7.1, item 5).
- `prompt`, `stagedFiles` and `numTurns` in the `GET /api/jobs/{jobId}` JSON, sourced as §11,
  Q18 decides (§7.2), with the `workstream_get_job` docstring updated to list them.
- Cost recording in `JobStatsStore`, in a new table kept apart from the job's own cost tables
  (§7.3).
- The alerting of §7.3 and §7.4.

**Acceptance on the live system:**
1. A real job on a syndicating workstream ends, and within five minutes a `syndication` memory
   appears in each syndication channel. It carries the job's id, status and pull request, and
   every sentence is supported.
2. A job submitted while the inference backend is made unavailable ends with its normal status;
   no summary is stored and the failure is recorded against the job.
3. A workstream that subscribes and syndicates to the same channel runs five jobs and produces
   exactly five summaries, none of which cites an earlier summary.
4. With the daily limit set to 1, a second job is skipped and one alert is raised.
5. The workspace kill switch stops summaries without a restart.
6. A `tools/call job_syndicate` made with a live job's own temporary token is refused, and
   stores nothing.

### Stage 6: documentation and handover to the memory QA round

**Deliverables:**
- Durable documentation:
  - `tools/mcp/memory/README.md` (schema, endpoints, scoping);
  - `tools/mcp/manager/README.md` (the tools);
  - the FlowTree runtime docs (channels, subscriptions, syndication, mailbox addresses).
- The measurements of §10 are exposed: recall and consult responses log the ids they returned and
  whether each came from a channel.
- This plan is set to `completed`.

**Acceptance on the live system:** a person new to the feature can follow the documentation to
create a channel, subscribe a workstream and see a syndicated summary. The QA round's first
channel measurement (§10) runs against the logged data.

## 10. Interaction with memory quality

The memory QA round (`8cf37320`) is told to cover channel subscriptions and syndication summaries
once they land. Channels add the following measurements to its list:

- **Channel hit rate and relevance.** Of the recalls and consults that returned a channel memory,
  the share whose channel memory the round's judge (`tools/mcp/manager/eval/qc/judge_answers.py`)
  grades relevant to the job's actual task.
- **Crowding.** The share of results where a channel memory displaced an own memory that the
  judge grades more relevant. This is the evidence for or against adding a channel quota (§5.1).
- **Never-read channels and summaries.** Channels, and `syndication` memories, that were never
  returned by any recall in the measured window. A channel nobody reads is a candidate for
  archiving; a syndication channel nobody reads is pure cost.
- **Summary fidelity.** For a sample of summaries, the judge compares the summary against the
  job's actual record (status, diff, pull request). This measures omissions and statements the
  record does not support, the share of sentences the citation verifier removed, and the
  `NOTHING-TO-REPORT` rate.
- **Duplication.** The near-duplicate rate between syndicated summaries and the summarised job's
  own memories, and between channel memories and branch memories.
- **Cost per useful summary.** Syndication spend from `JobStatsStore` divided by the number of
  summaries judged useful.

All of these need the per-response id logging delivered in Stage 6, and the `origin_*` columns of
Stage 1. The `hit_count`/`last_hit_at` columns of `SCHEMA_EVOLUTION_PROPOSAL.md` would serve the
never-read measurement directly; adopting them is left to the QA round.

## 11. Open questions for the owner

1. **The word "channel".** It already means a Slack channel on the workstream and workspace
   configuration surface (§1.3). *Recommended:* keep "channel", use `subscribed_channels` and
   `syndication_channels` on the configuration tools, and say "memory channel, not a Slack
   channel" in every docstring. The alternative is "topic".
2. **Implicit or explicit creation.** *Recommended:* implicit on first write, with strict naming,
   `channel_created` in the response, `channel_list`, and a per-workspace cap. An explicit
   `channel_create` step would stop typos at the cost of a step agents tend to skip.
3. **One destination per memory, or several.** *Recommended:* one. An agent stores twice when it
   wants both, and recall de-duplicates (§2.2, §5.2).
4. **Channel rename.** *Recommended:* not in the first version. Archive and recreate instead.
   Rename would have to rewrite ar-memory rows, mailboxes and every subscription list together.
5. **Ranking of channel memories against own memories.** *Recommended:* plain distance, ties to
   own, own-origin channel copies dropped, and no quota until the QA round shows crowding (§5.1,
   §10).
6. **Slack delivery of channel messages.** *Recommended:* off by default, with a per-subscription
   `+slack` opt-in (§6.2).
7. **How the controller reaches the consult model.** *Recommended:* the `job_syndicate` MCP tool,
   gated by a `syndicate` scope that only the controller's static token holds (§7.1, item 5), so
   the declared-schema rule holds and no agent can call it. This needs a new static ar-manager
   token issued to the controller. Today the controller holds only the shared HMAC secret it
   mints job tokens with, and never calls ar-manager itself.
   The alternative, a plain REST route on ar-manager, would be a second argument path outside
   any tool schema.
8. **Which jobs syndicate, and the defaults.** *Recommended:* SUCCESS, FAILED, DEGRADED and
   blocked jobs; never CANCELLED; `NOTHING-TO-REPORT` stores nothing; 600 output tokens; a daily
   limit of 200 per workspace; the configured consult backend, with no separate model setting.
9. **Store-level workspace enforcement for branch memories.** *Recommended:* yes, as a follow-up
   once the §2.4 backfill has run. This plan enforces it at the store only for channels, so that
   existing memories keep working unchanged.
10. **Timing relative to the Java port.** *Recommended:* build now, Java-first, with contract
    cases, each tool's channel parameters merged before the port sub-stage (7a, 7d or 7e) that
    ports that tool (§8).
    The alternative is to wait for the port's Stage 7e and add channels to the Java service only.
11. **Who may change subscriptions and syndication.** *Recommended:* the same callers as other
    workstream configuration: operators, and dispatch-capable workstreams through
    `DISPATCH_AR_MANAGER_TOOLS`. An ordinary job cannot subscribe or syndicate its own
    workstream.
12. **Cross-workspace channels.** *Recommended:* never in this design. A channel belongs to
    exactly one workspace, and §3 is built on that.
13. **Retention.** *Recommended:* channel messages are kept for 7 days in the mailbox, like
    workstream mailboxes, and their archive copies are kept indefinitely. Channel memories are
    kept like branch memories. Expiring syndication summaries is left to the QA round's findings.
14. **`origin_kind` and `SCHEMA_EVOLUTION_PROPOSAL.md`.** The proposal already defines an `origin`
    column with other values and a `'unknown'` default, and a `session_id` column that duplicates
    `origin_job_id` (§2.2). *Recommended:* use the `origin_kind` values of this plan with a `NULL`
    default, and amend the proposal in the Stage 1 change so it no longer proposes a second
    provenance column or a second job-id column. The alternative is to adopt the proposal's
    columns (`origin` with `syndication` and `message` added to its vocabulary, and `session_id`
    in place of `origin_job_id`).
15. **What unauthenticated `/api/health` may reveal.** It answers without a token today and
    already lists every namespace and its row count. Once channel rows exist, those counts would
    include every workspace's channel rows, so any caller could watch another workspace's
    channel activity grow, in aggregate. *Recommended:*
    - report only the workspace count, not the ids (Stage 1, acceptance 1);
    - compute `namespaces`, `namespace_counts` and `total_entries` over `channel IS NULL` rows
      only (§3.2, item 3), so health stops revealing exactly the data this plan scopes;
    - leave the shape of the response unchanged, because the QA census reads `namespace_counts`
      (§1.1). The census counts channel rows through the authenticated `channel_list` or
      `/api/memory/namespaces` instead.

    Legacy branch rows stay counted together across workspaces, as they are today. That is the
    same gap as Q9, and closes with it. The alternatives are to drop the per-namespace counts
    from health altogether, which breaks the census, or to require a token on health once the
    token file exists, which affects every liveness probe that calls it
    (`MemoryHTTPClient.health` and deployment checks) and is a separate decision.
16. **Channel copies and live stream-json delivery.** No live push exists today (§6.1).
    *Recommended:* record now that, if one is built, fanned-out channel copies are excluded from
    it, so they are read at the agent's next `await_message` or `mailbox_peek` rather than
    interrupting its turn.
17. **Stale-checking channel notes from other repositories.** The consult snapshot covers one
    repository, but a channel collects notes from every repository in the workspace (§5.3).
    *Recommended:* skip the absent-names and changed-names checks for a channel note whose
    origin repository is not the snapshot's, and tier it by age alone. Such a note can then never
    be marked stale, even when it is. The alternative is to keep the checks and accept that
    notes from other repositories are mostly shown as stale, if at all, which defeats a channel
    shared across repositories.
18. **Where `job_syndicate` gets the prompt and staged files.** `JobStatsStore` persists the
    description, status, cost and turn count of a finished job, but not its prompt or staged
    files. Those exist only on the in-memory `CodingAgentJobEvent`, which `GET /api/jobs/{jobId}`
    does not read while a stats row exists (§7.2). *Recommended:* have that route merge the
    in-memory event's `prompt` and `stagedFiles` into the persisted record when the controller
    still holds the event. A summary built soon after completion, as §7.1 does, then sees them;
    one attempted after a controller restart (a §7.4 retry pending at the restart) does not, and
    names each missing fact in the evidence as unavailable, so the model does not read its
    absence as "no prompt" or "no files changed". The alternative is to persist both in
    `JobStatsStore`, which stores every job's full prompt for the sake of one optional feature.
