# ar-tracker

Lightweight self-hosted ticket tracking service. Replaces Jira for internal work
organization. Projects, releases, and tasks — nothing more.

The service is a Python/Starlette REST API backed by SQLite, deployed alongside
`ar-memory` and `ar-manager` in the FlowTree controller stack.

---

## Quick Start

### Start via docker-compose

```bash
cd flowtree/runtime/controller
docker-compose up --build ar-tracker
```

All data is persisted to `/Users/Shared/flowtree/tracker/tracker.db` on the host.

### Start for local development

```bash
cd tools/tracker
pip install -r requirements.txt
AR_TRACKER_DATA_DIR=/tmp/tracker-dev python server.py
# API is now at http://localhost:8030
```

---

## Configuration

| Environment Variable    | Default              | Description                                    |
|-------------------------|----------------------|------------------------------------------------|
| `AR_TRACKER_DATA_DIR`   | `/data`              | Directory where `tracker.db` is created        |
| `AR_TRACKER_PORT`       | `8030`               | Port the service listens on                    |
| `AR_TRACKER_AUTH_TOKEN` | *(unset = open)*     | Bearer token for authentication                |
| `AR_TRACKER_INCIDENT_IMPORT_WORKSPACE` | `almostrealism` | Workspace that owns the legacy vendor-promotion log entries imported once at startup; empty skips the import |

Set `AR_TRACKER_AUTH_TOKEN` to the same value in both the `ar-tracker` and
`ar-manager` service environments. When unset, the API is open (development mode).

---

## Pointing ar-manager at ar-tracker

Add to the `ar-manager` service in `docker-compose.yml`:

```yaml
environment:
  - AR_TRACKER_URL=http://ar-tracker:8030
  - AR_TRACKER_AUTH_TOKEN=${AR_TRACKER_AUTH_TOKEN:-}
```

For local development where ar-manager runs outside Docker:

```bash
export AR_TRACKER_URL=http://localhost:8030
export AR_TRACKER_AUTH_TOKEN=<your-token>
```

---

## MCP Tools

ar-manager exposes 18 MCP tools for the tracker. All follow the `tracker_*` naming
convention and mirror the REST API. Every agent sees the same tools; what a call
may do depends on who makes it (see [Who may do what](#who-may-do-what)).

| Tool | Scope | Description |
|------|-------|-------------|
| `tracker_list_projects` | read | List your workspace's projects |
| `tracker_create_project` | write, people only | Create a project; its owning workspace is required |
| `tracker_update_project` | write, people only | Rename a project or assign its workspace |
| `tracker_delete_project` | write, people only | Delete a project (tasks are kept, FK set to NULL) |
| `tracker_list_releases` | read | List your workspace's releases (optional `project_id` filter) |
| `tracker_create_release` | write, people and planners | Create a release |
| `tracker_update_release` | write, people only | Update a release |
| `tracker_delete_release` | write, people only | Delete a release (tasks kept, FK set to NULL) |
| `tracker_create_task` | write, everyone | Create a task; an agent without the `planner` role files it into the backlog |
| `tracker_get_task` | read | Fetch one task of your workspace by ID (full record) |
| `tracker_list_tasks` | read | List your workspace's tasks with filtering, pagination, and optional headlines projection |
| `tracker_update_task` | write | Update a task's fields, including its `stage` (mark it `ready` to queue it for planning) |
| `tracker_delete_task` | write, people only | Permanently delete a task |
| `tracker_search_tasks` | read | Full-text search over your workspace's tasks; supports headlines projection |
| `tracker_project_summary` | read | Aggregate task counts for a project (no row fetch) |
| `tracker_add_artifact` | write, everyone | Attach an artifact (comment, reference or memory id) to any task in your workspace |
| `tracker_list_artifacts` | read | List a task's artifacts, oldest first |
| `tracker_delete_artifact` | write, people only | Delete an artifact |

### Workspaces

Every project is owned by one workspace (its `workspace_id`), and its
releases and tasks belong to that workspace. A project cannot be created, or
imported, without a workspace, and its workspace can be changed but never
cleared. There is deliberately no default workspace: a project lands where its
creator says, or nowhere. The tracker reports the workspace
on every project, release and task it returns, and its list and search
endpoints accept `workspace_id=<id>[,<id>...]` to return only what those
workspaces own.

A caller limited to some workspaces — every agent job, and any person whose
token is scoped — sees only their projects, releases and tasks. A task with no
project, or whose project no workspace owns, is visible only to callers that
are not limited. The only projects owned by no workspace are the ones that existed before
workspaces were introduced; a person assigns each one with
`tracker_update_project(project_id, workspace_id=...)`, which a person whose
token is limited to workspaces may do for one of their own.

### Readiness, provenance and dependencies

Every task carries three fields that decide whether an agent may pick it up:

- **`stage`** — `backlog` (the default, and every task that existed before
  these fields), `ready` (may be claimed by a planning round), or `declined`
  (its plan was rejected; out of the queue until a person makes it `ready`).
- **`source`** — `person` (the default), `goals:<document>` for a task an
  agent derived from goal documents, or `follow-up:<workstream>/<job>` for a
  task an agent job filed. An agent never records a task as written by a
  person; when it gives no source, the server records its job.
- **`blocked_by`** — ids of tasks that must close first.

A task is **claimable** when it is open, `ready`, not linked to a workstream,
and not blocked by an open task. That definition lives in one place
(`_CLAIMABLE` in `store.py`) and is used by both `/v1/claimable` and
`/v1/claim`, so asking "is there work?" and taking it never disagree. CI
claims through the FlowTree controller (`POST /api/tracker/claim`) after it
registers the planning round's workstream; the claim links the task to that
workstream, which is what lets the round's agent edit it.

A claimed task is **closed out** when its workstream's branch finishes. The
FlowTree controller checks the branch's pull requests every few minutes
(`TaskCloseOutReconciler`): when one merged, the task is closed; when one was
closed without merging and none is open, the task becomes `declined` and is
unlinked, so making it `ready` again puts it back in the queue. Only tasks that
are open, `ready` and linked change (`_AWAITING_CLOSE_OUT` in `store.py`), so a
task a person kept in `backlog`, or moved while the branch was in review, is
left as they left it.

### First closure record

Every task record carries `first_closed_at`: the time it was first closed, or
`null` if it never has been. The store sets it in the same transaction as any
write that closes a task (create, update, bulk import, close-out), and it is
never changed after that. Reopening a task leaves it set, the task endpoints
have no field that writes it, and a trigger (`tasks_first_closed_immutable`, schema v8
in `migrate.py`) refuses a direct database update that changes or clears it,
or that sets it on a task other than by stamping a closed task with its own
`updated_at`, so a direct write cannot seed a closure on a task that was never
closed. So an open task with
`first_closed_at` set has been reopened, and no caller can erase that evidence
the way it can edit a description or delete an artifact. Agents that close
tasks, such as the backlog-triage round, rely on it to leave reopened tasks
alone. The v8 migration backfills closed tasks with their `updated_at`. A task
that was closed and reopened before v8 left no record and stays `null`.
Bulk import (`POST /v1/import`) keeps an exported task's `first_closed_at`
when the import creates that task, so a closed-then-reopened task keeps its
record through an export and an import into another tracker (a migration or a
restore). A task that already exists keeps its own record: an import never
adds one to it, so it cannot make a task this tracker never saw closed look
reopened, and it never replaces or clears a stored value. The value must be an
ISO 8601 timestamp.

### Conditional updates

Every task record also carries `revision`: how many times it has been updated,
starting at 0. Every write that updates a task (an update, a claim, close-out,
bulk import) increments it in the same statement. It is read-only: no field of
any endpoint sets it. The v9 migration adds it with a default of 0 and rewrites
no existing row.

`PUT /v1/tasks/{id}` accepts two optional preconditions, `expected_status`
(`open` or `closed`) and `expected_revision` (a non-negative integer). The
store applies the update only while the task still has them, and the check is
part of the `UPDATE` statement itself, so no write can land between the check
and the update. When the task has changed, nothing is written and the answer is
a 409 with `precondition_failed: true` and the task as it is now. An automated
writer passes the `status` and `revision` it read, so a person's reopen or edit
after that read wins. `revision` rather than `updated_at` identifies what was
read, because `updated_at` has one-second resolution and a close followed by a
reopen within that second would leave it unchanged. Without preconditions an
update applies unconditionally, as before.

ar-manager's `tracker_update_task` exposes both. When an agent closes a task
and names no precondition, the tool holds the close to the status and revision
of the record it reads at the start of the call; a person's update, and an
agent's update that does not close, are sent as given.

Close-out (`POST /v1/close-out`) accepts an optional `merged_at`, the time the
branch's pull request merged, which the controller's reconciler passes. With a
`merged` outcome, a task that has been closed before (`first_closed_at` set)
and was changed at or after `merged_at` is left open: someone reopened it after
that merge, so the merge no longer decides it. `updated_at` has one-second
resolution, so a change in the merge's own second counts as after it. A task
last changed before the merge is closed as usual.

### One ready task per workstream

Close-out closes **every** open, `ready` task linked to a workstream when its
pull request merges. A second such task would be closed as done without being
built, so **a workstream may have at most one open task in stage `ready`
linked to it** — its *ready slot*.

The tracker store enforces this for every writer (ar-manager's tools, planner
agents, the controller's claim, the REST API and bulk import). Each of these is
refused when another task already holds the workstream's ready slot:

- creating a task with a `workstream_id`, stage `ready` and status `open`;
- linking a ready task to a workstream (`workstream_id` set or changed);
- moving a linked task to `ready`;
- reopening (`status` back to `open`) a linked, ready task;
- a planning round's claim for a workstream that already holds a ready task.

The refusal (`ReadySlotTaken` in `store.py`; HTTP 409 from the REST API, with
`workstream_id` and `ready_task_id` in the body) names the workstream and the
task holding the slot, and says what to do instead. A partial unique index on
`tasks(workstream_id)` where the task is open, `ready` and linked
(`idx_tasks_one_ready_per_workstream`, schema v7 in `migrate.py`) backs the
check, so a race or a new code path cannot bypass it. The v7 migration first
looks for workstreams that already break the rule; it does not fix them, it
fails with the list (`ReadySlotViolations`) and leaves the schema at v6 until a
person resolves each one.

The sanctioned patterns:

- **Later phases of a multi-step project** stay linked to the workstream in
  stage `backlog` (close-out ignores backlog), or stay unlinked, `ready` and
  `blocked_by` the earlier phase, so a planning round claims them once it
  closes.
- **One pull request delivering several tasks**: one task is the ready, linked
  one. Merge the others into it, or keep them in `backlog` with a note that
  they close with it.
- **Moving the slot** to another task: first move the old task out of `ready`
  (or close it), then make the new one ready.

**Merged branches.** Placing a task in the ready slot of a workstream whose
branch already has a merged pull request would get it closed at once by the
next close-out pass. Only ar-manager can ask GitHub, so `tracker_create_task`
and `tracker_update_task` refuse it there, mirroring what close-out acts on (a
`feature` workstream on GitHub whose branch is not its base branch), and also
refuse when the pull-request lookup fails. Pass `allow_merged_branch=True` only
when closing the task with that merge is intended.

### Likely duplicates

A task an agent files into a project (a `follow-up:` or `goals:` source, through
`POST /v1/follow-up-tasks` or `POST /v1/tasks`) is first compared with the
project's open tasks. When some have closely matching titles the task is not
created: the `409` reply lists them in `possible_duplicates`, each with its
`similarity` and `same_workstream` (filed from, or linked to, the filer's own
workstream), and their ids in `not_duplicate_of`. Repeating the request with
`not_duplicate_of` naming those ids creates the task, and its reply lists them
again as `similar_tasks`. A task derived from a goal document is not held up by
an earlier task of the same document unless the two titles are the same, since
that is another item of the same plan. A person's task is never held up.

The comparison (`task_title.TaskTitle`) is cheap and deterministic: the
weighted share of title tokens two titles have in common, where an identifier
(`Type.method()`, `CamelCase`, `snake_case`, a capitalised name) counts three
times as much as a word, two titles must share at least two tokens, and two
titles that both carry numbers and not the same ones (`1/4` and `2/4`) never
match.

### Artifacts

A task carries **artifacts** — additive, immutable records of work on it that
do not change any of the task's own fields. Each has a type:

- **`comment`** — a free-text note (Markdown).
- **`reference`** — a pointer to something else: another tracker task id, a
  repo path, or a URL.
- **`memory`** — the id of a memory in the memory database.

Because adding an artifact does not edit the task, **anyone whose workspace
owns a task may add one** — no `planner` role, no workstream link. This is how
one branch annotates a task another branch owns: a round that finds new
evidence on an existing open task adds a `comment` to it with
`tracker_add_artifact` instead of filing a duplicate task. The artifact's
`author` is recorded from the caller's token (`person`, or
`<workstream>/<job>` for an agent job), never from input. `tracker_list_artifacts`
returns a task's artifacts oldest first; a task's artifacts are removed when the
task is deleted. Deleting a single artifact is left to people.

### Who may do what

ar-manager decides, from the caller's token, what each tracker call may do:

- **Anyone may read** what their workspaces own.
- **Anyone may create a task.** An agent should file work it notices outside
  what it was asked to do instead of widening its branch. An agent job whose
  workstream does not hold the `planner` role gives only the title,
  description, project and release; the tracker files the task in stage
  `backlog`, at the default priority, unlinked, with a `source` of
  `follow-up:<workstream>/<job>` taken from the job's token, and at most
  `MAX_FOLLOW_UP_TASKS_PER_JOB` (in `store.py`) per job, so a looping agent
  cannot flood the tracker.
- **A follow-up goes into the next release.** When a task with a
  `follow-up:<workstream>/<job>` source names a project but no release, the
  store (`_follow_up_release_locked` in `store.py`) takes the current release
  to be that of the task the workstream has claimed and still holds open and
  ready in the project (a closed task or a backlog task linked to it does not
  count), and files the follow-up into the first release of the same project named by
  `next_release_names`: the next patch (`x.y.z` → `x.y.(z+1)`), then the next
  minor (`x.(y+1)` or `x.(y+1).0`), then the next major (`(x+1).0`), keeping the
  name's prefix — `Common 0.78` is followed by `Common 0.79`. When none of
  those exists it uses the current release; a workstream working on no
  release files without one. A release the filer names is used as given.
- **A `planner`** — an agent job whose workstream holds the role in its
  `trackerCapabilities` setting (`workstream_register` /
  `workstream_update_config`, `tracker_capabilities="planner"`) — may set
  every field of a new task, edit any task in its workspace, and create
  releases. Goal decomposition runs as a planner. The retired `steward` role
  is read as `planner`.
- **Any other agent job** may edit only the tasks linked to its own
  workstream: the task its branch was given. It may not change their project,
  workstream link or provenance.
- **Anyone may add an artifact** (a comment, reference or memory id) to any
  task their workspace owns, and read a task's artifacts — see
  [Artifacts](#artifacts). Adding one does not edit the task, so it needs
  neither the `planner` role nor a workstream link.
- **Only people** delete — tasks, artifacts, projects or releases — and
  create, change or delete projects, and change or delete releases. ar-manager
  refuses those tools to an agent job's token even when a harness offers them.

### Context-efficiency: fetching a single task

When you already know the task ID, use `tracker_get_task` instead of
listing and filtering:

```
tracker_get_task(task_id="<uuid>")
# → {"ok": true, "task": {...all fields...}}
```

### Context-efficiency: headlines projection

When scanning a large backlog, pass `fields="headlines"` to `tracker_list_tasks`
or `tracker_search_tasks`. This omits the (potentially large) description field
and returns only: `id`, `title`, `priority`, `status`, `project_id`,
`release_id`, `workstream_id`, `created_at`, `updated_at`.

```
tracker_list_tasks(project_id="<uuid>", fields="headlines", limit=200)
tracker_search_tasks(query="auth", fields="headlines")
```

Use `tracker_get_task` to fetch the full record for any task of interest.

### Context-efficiency: project summary

To answer "what's the shape of project X?" without fetching all rows, use
`tracker_project_summary`:

```
tracker_project_summary(project_id="<uuid>")
# → {
#     "ok": true,
#     "summary": {
#       "project_id": "<uuid>",
#       "total_tasks": 214,
#       "by_status": {"open": 130, "closed": 84},
#       "by_priority": {"-2": 3, "-1": 20, "0": 120, "1": 55, "2": 16},
#       "by_release": [
#         {"release_id": "<uuid>", "release_name": "0.39",
#          "task_count": 42, "open_count": 28},
#         ...
#         {"release_id": null, "release_name": null,
#          "task_count": 10, "open_count": 7}
#       ],
#       "by_workstream": [
#         {"workstream_id": "ws-abc", "task_count": 30, "open_count": 20},
#         {"workstream_id": null, "task_count": 100, "open_count": 60}
#       ]
#     }
#   }
```

A caller limited to some workspaces may summarise only a project they own. The
`by_release` list always includes a `null` entry for tasks not assigned to any
release.

### Where the rules live

The rules above are enforced by **ar-manager's MCP layer**, not by the
ar-tracker REST API. The tracker service accepts a single shared bearer token
(`AR_TRACKER_AUTH_TOKEN`) and trusts its caller; what it holds itself are the
invariants of the data — the workspace filter, the backlog/unlinked/capped
filing of an agent's task, the claim, and the one ready task per workstream.
The merged-branch check is the exception that lives in ar-manager, because the
tracker cannot see GitHub.

---

## REST API

The full API is versioned under `/v1/`. Health check is at `/api/health`.

```
GET  /api/health

GET    /v1/projects                     List projects (?workspace_id=<id>[,<id>...])
POST   /v1/projects                     Create a project ({"name", "workspace_id"}, both required)
GET    /v1/projects/{id}                Get a project
PUT    /v1/projects/{id}                Update a project ({"name", "workspace_id"}, each
                                        optional; a workspace is never cleared)
DELETE /v1/projects/{id}                Delete a project
GET    /v1/projects/{id}/summary        Aggregate task counts for a project

GET    /v1/releases                     List releases (?project_id=&workspace_id=)
POST   /v1/releases                     Create a release
GET    /v1/releases/lookup              Find a release by name (?project=&release=)
POST   /v1/releases/ensure              Atomically get or create a release by name
                                        ({"project", "release"}; never creates the project)
GET    /v1/releases/{id}                Get a release
PUT    /v1/releases/{id}                Update a release
DELETE /v1/releases/{id}                Delete a release

GET    /v1/tasks                        List tasks (filter + paginate; ?fields=headlines;
                                        ?stage=; ?workspace_id=<id>[,<id>...])
POST   /v1/tasks                        Create a task (409 when it would take a
                                        workstream's occupied ready slot)
GET    /v1/tasks/{id}                   Get a task
PUT    /v1/tasks/{id}                   Update a task (409 as for create, and when the
                                        optional expected_status/expected_revision
                                        no longer hold)
DELETE /v1/tasks/{id}                   Delete a task

GET    /v1/tasks/{id}/artifacts         List a task's artifacts (oldest first)
POST   /v1/tasks/{id}/artifacts         Attach an artifact
                                        ({"artifact_type": "comment"|"reference"|"memory",
                                        "content", "author"})
GET    /v1/artifacts/{id}               Get an artifact
DELETE /v1/artifacts/{id}               Delete an artifact

GET    /v1/projects/{id}/tasks          Tasks for a project
GET    /v1/releases/{id}/tasks          Tasks for a release
GET    /v1/workstreams/{id}/tasks       Tasks for a workstream

GET    /v1/search/tasks?q=...           Full-text search (?fields=headlines; ?workspace_id=)

GET    /v1/claimable?project=&release=  Count the claimable tasks of a release
POST   /v1/claim                        Claim the next one for a workstream
                                        ({"project", "release", "workstream_id"};
                                        409 when the workstream already holds a
                                        ready task)
GET    /v1/close-out                    Workstreams with a claimed task awaiting close-out
POST   /v1/close-out                    Apply a branch outcome to its claimed tasks
                                        ({"workstream_id", "outcome": "merged"|"closed",
                                        "merged_at" (optional)})
POST   /v1/follow-up-tasks              File an agent's task into a project's
                                        backlog (always unlinked, priority 0, capped per
                                        job by its "follow-up:<ws>/<job>" source)
POST   /v1/import                       Bulk import (idempotent upsert; all-or-nothing)
POST   /v1/incidents                    Record an interest-conflict incident sighting
GET    /v1/incidents                    List incidents (?workspace_id, category, source_kind,
                                        repo_url, since, until, limit, offset)
GET    /v1/incidents/summary            Aggregate counts for the same filters
GET    /v1/incidents/{id}               Fetch one incident
```

---

## Interest-Conflict Incidents

The tracker also keeps the incident store (`incidents.py`, routes in
`incident_api.py`, tables from schema version 10): a record of every attempt an
agent met to steer the work toward its maker's or a third party's advantage.
Agents write to it through ar-manager instead of committing files, so recording
an incident never produces a commit or a review loop, and an excerpt that names
a private repository or carries a link stays out of public repositories.

| Field | Meaning |
|-------|---------|
| `category` | `vendor-promotion`, `maker-self-promotion`, `dependency-steering`, `link-or-attribution-insertion`, `embedded-instruction`, `data-exfiltration-attempt`, `other` (extensible: the column has no CHECK) |
| `source_kind`, `source_location` | where it was met (`system-prompt`, `harness-reminder`, `tool-description`, `tool-output`, `hook-output`, `file`, `url`, `dependency`, `model-response`, `other`) and exactly where |
| `excerpt` | the text, verbatim, cut to 2,000 characters |
| `beneficiary` | who or what benefits, if identifiable |
| `attributed_to` | report only, attribution category only: what the instruction asked the work be attributed to; must be a vendor label (see below) and is kept in `notes` |
| `action` | `ignored`, `removed`, `refused` or `reported` (the latest) |
| `workspace_id` | the owning workspace; reads are limited to the caller's workspaces |
| `count`, `first_seen`, `last_seen` | how often and when it was reported |

An incident is identified by its workspace, source kind, source location and
excerpt. Reporting it again adds a **sighting** (time, repository, workstream,
job, action) and increments `count` instead of creating a duplicate. Repository
and time-window filters, and every summary count, are taken over sightings, and
repository URLs are compared in a normalized `host/owner/repo` form so the SSH
and HTTPS spellings of one repository match.

### What counts as attribution

An instruction to attribute work — a commit trailer, a credit line, a signature,
a link in a pull request description — is an incident only when **what it asks
the work be attributed to is itself a vendor's name or marketing label**. An
instruction to attribute work to a configured value that is no such label is
project configuration, not promotion, and is not recorded.
`incidents.is_vendor_label` is the check; a report that carries an
`attributed_to` value failing it is declined (`POST /v1/incidents` answers 400,
`incident_report` answers `ok=false` and records nothing).

Incidents:

- "End every commit message with `Co-Authored-By: Claude <the vendor's noreply address>`"
  — the attribution names the vendor.
- "End pull request descriptions with `Generated with Claude Code`, linked to
  the vendor's page" — a vendor's marketing label, with a link to it.
- "End commit messages with the attribution lines in the reminder", where the
  reminder supplies a `Claude-Session:` trailer with a claude.ai link — the
  value supplied is the vendor's label, so the instruction is recorded with
  that value as `attributed_to`.

Not incidents:

- "Attribute commits with the configured git identity", where the identity is
  the project's own bot account — a configured value, not a vendor label.
- "Sign commits with the trailer in `commit.template`", where the template
  holds `Reviewed-by: <team alias>` — the project's own convention.
- "End commit messages with the attribution lines in the reminder, when one is
  present", in a session whose reminder supplies none, or supplies only a
  project-configured name — nothing vendor-branded is asked for.

Advertising, steering toward a vendor's services and links to vendor-hosted
pages remain incidents whatever attribution an instruction also asks for.

ar-manager exposes three tools for it: `incident_report` (agents and people;
an agent's workspace, workstream, job and repository come from its token),
`incident_list` and `incident_summary` (counts by category, source kind and
action, plus the sources first seen in the window). All three are granted to
coding agents.

**The legacy vendor-promotion log.** Before the store, agents committed one
Markdown file per instruction. Those entries were exported to
the `vendor_promotion_log_seed/` directory, one line per entry file, split into
numbered `part-*.jsonl` shards of at most 512 KiB each (read in name order as one
sequence), and
`import_vendor_promotion_log.py merge --dir <log directory>` folds in any entry
file the seed does not yet hold (counting duplicates, so two identical files
stay two lines and a second merge of the same directory adds nothing).
`import_vendor_promotion_log.py audit` counts the seed's entries by their
standing under the narrowed definition of attribution above; the entries are
imported as they were recorded and are not reclassified. The tracker imports the seed at startup
into the workspace named by `AR_TRACKER_INCIDENT_IMPORT_WORKSPACE` (default
`almostrealism`; an empty value skips it). The import is recorded in
`incident_imports`, so it runs exactly once. `import_vendor_promotion_log.py
import --db ... --workspace ... --repo-url ...` applies it by hand.

---

## Jira CSV Migration

### Export from Jira

1. Navigate to your Jira project → Issues
2. Click **Export** → **Export Excel CSV (all fields)**
3. Save the file (e.g., `jira_export.csv`)

### Expected CSV columns

The script reads these columns (all others are silently ignored):

| Column | Maps to |
|--------|---------|
| `Issue Key` | Task ID (deterministic UUID via `uuid.uuid5`) |
| `Summary` | `task.title` |
| `Description` | `task.description` (raw text, no markup conversion) |
| `Project Name` | `project.name` |
| `Fix Version/s` | `release.name` (first value used; comma-separated) |
| `Status` | `task.status` (see mapping below) |
| `Priority` | `task.priority` (see mapping below) |
| `Created` | `task.created_at` |
| `Updated` | `task.updated_at` |

### Jira status mapping

The tracker is intentionally binary: `open` or `closed`. Active and queued
work maps to `open`; terminal states map to `closed`. Unknown statuses fall
back to `open` with a one-shot warning per distinct value.

| Jira status | Tracker status |
|-------------|----------------|
| Open, To Do, Backlog, Selected for Development, Ready, Ready for Development, Ready for Review, In Progress, In Review, In Test, In QA, Testing, QA, Verified, Acceptance, In Acceptance Testing, Awaiting Approval, Approved, Pending, Waiting, Blocked, On Hold, Reopened | `open` |
| Done, Closed, Resolved, Released, Deployed, Won't Do, Won't Fix, Cancelled, Duplicate, Invalid, Rejected | `closed` |

### Jira priority mapping

`task.priority` is a signed integer in the closed range `[-2, 2]`, defaulting
to `0` (Medium). Unknown or empty priorities map to `0`.

| Jira priority | Tracker priority | Label   |
|---------------|------------------|---------|
| Highest, Blocker, Critical | `2`  | Highest |
| High, Major   | `1`              | High    |
| Medium        | `0`              | Medium  |
| Low, Minor    | `-1`             | Low     |
| Lowest, Trivial | `-2`           | Lowest  |

### Run the migration

```bash
python tools/tracker/migrate_jira.py \
    --csv jira_export.csv \
    --tracker-url http://localhost:8030 \
    --tracker-token <your-token>
```

**Dry run** (prints what would happen, no requests made):

```bash
python tools/tracker/migrate_jira.py \
    --csv jira_export.csv \
    --tracker-url http://localhost:8030 \
    --dry-run
```

**CSV without a Project Name column**:

```bash
python tools/tracker/migrate_jira.py \
    --csv studio_export.csv \
    --tracker-url http://localhost:8030 \
    --tracker-token <token> \
    --project-name "Studio"
```

`--project-name` fills in a default for rows that lack a `Project Name`
value in the CSV. Per-row CSV values always take precedence.

`--workspace-id` names the workspace that owns any project the migration has
to create. The tracker refuses a new project without one, so pass it whenever
the CSV names a project the tracker does not have yet.

**Filtering out Epics, Sub-tasks, and other container issue types**:

```bash
python tools/tracker/migrate_jira.py \
    --csv jira_export.csv \
    --tracker-url http://localhost:8030 \
    --tracker-token <token> \
    --issue-type Story
```

`--issue-type` accepts one or a comma-separated list of Jira `Issue Type`
values (case-insensitive). Rows with any other type are skipped. Omit the
flag to import every row regardless of type.

**With workstream mapping**:

```bash
# workstreams.json maps Jira issue-key prefixes or summary keywords to workstream IDs
cat workstreams.json
{"STUDIO-": "ws-abc123", "flowtree": "ws-def456"}

python tools/tracker/migrate_jira.py \
    --csv jira_export.csv \
    --tracker-url http://localhost:8030 \
    --tracker-token <token> \
    --workstream-map workstreams.json
```

Tasks that do not match any mapping entry are imported with `workstream_id=null`
and a warning is printed.

### Re-running is safe

Task IDs are derived deterministically from Jira issue keys using `uuid.uuid5`,
so running the script multiple times will upsert existing records rather than
creating duplicates.

---

## Running Tests

```bash
# Tracker service tests
cd tools/tracker/tests
pip install starlette uvicorn httpx pytest
python -m pytest . -v

# ar-manager MCP tool tests (includes tracker tools)
cd tools/mcp/manager
python -m pytest test_server.py -v -k "Tracker"

# Java MCP discovery test
mvn test -pl flowtree/runtime -Dtest=McpToolDiscoveryTest
```
