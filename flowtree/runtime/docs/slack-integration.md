# Slack Integration

The Slack integration allows operators to submit coding agent prompts by mentioning a bot in Slack. Results and status updates are posted back to the channel in real time. Running Claude Code sessions can also store messages and send notifications through `ar-manager`'s `send_message` MCP tool.

## Architecture

```
Slack (Socket Mode)          FlowTreeController          FlowTree Network
    |                              |                          |
    |-- @bot fix the bug --------->|                          |
    |                              |-- SlackListener          |
    |                              |   extract prompt          |
    |                              |   create Factory          |
    |<-- "Starting job..." --------|                          |
    |                              |-- Server.sendTask() ---->|
    |                              |                          |-- Node runs job
    |                              |                          |
    |                    FlowTreeApiEndpoint (port 7780)          |
    |<-- "Progress update" --------|<-- ar-manager send_message-|
    |                              |                          |
    |                              |<-- JobCompletionEvent ---|
    |<-- "Job complete!" ----------|                          |
```

## Components

### FlowTreeController

Top-level coordinator. Manages the Slack connection (Socket Mode), HTTP API endpoint, centralized MCP server lifecycle, pushed tool registration, and event routing.

When the YAML config includes an `mcpServers` section, `loadConfig()` starts each server as an HTTP Python process and builds a `centralizedMcpConfig` JSON that is passed to all jobs via `SlackListener`. When `pushedTools` is present, `registerPushedTools()` (called after the API endpoint starts) registers each tool's source file for serving via `GET /api/tools/{name}` and builds a `pushedToolsConfig` JSON that is also passed to all jobs.

**Startup:**

```java
FlowTreeController controller = new FlowTreeController();
controller.loadConfig(new File("workstreams.yaml")); // also starts centralized MCP servers
controller.setApiPort(7780);
controller.start();
```

**Command-line:**

```bash
java -cp flowtree.jar io.flowtree.controller.FlowTreeController \
    --tokens slack-tokens.json \
    --config workstreams.yaml \
    --api-port 7780
```

### SlackListener

Processes incoming Slack messages. Extracts the prompt from `@bot` mentions, looks up the workstream for the channel, creates a `ClaudeCodeJob.Factory`, and submits it to the connected FlowTree agents. If the controller has started centralized MCP servers, the `centralizedMcpConfig` is passed to each factory so agents connect to those servers over HTTP. If pushed tools are configured, the `pushedToolsConfig` is also passed so agents can download and run those tools locally.

**Built-in commands:**

The first two rows are recognized directly in an `@bot` mention message. The rest are
only recognized as subcommands of the `/flowtree` slash command (e.g. `/flowtree stats`).

| Command | Description |
|---------|-------------|
| `/status` | Show workstream status |
| `/task <prompt>`, `/do <prompt>`, `/run <prompt>` | Submit a prompt |
| `/flowtree stats [global]` | Show weekly job statistics (this week and last week): this channel's workstream if it has one, otherwise across all workstreams; `global` always gives the global view |
| `/flowtree archive [keep-channel]` | Archive this channel's workstream, and archive the Slack channel itself unless `keep-channel` is passed |

`/flowtree` subcommands come in two groups, and `/flowtree help` lists them that way.
`info`, `status`, `task`, `cancel`, `config`, `jobs` and `archive` act on the invoking
channel's workstream; in a channel without one they reply that the command needs one and
how to set it up. `stats`, `active` (alias `workstreams`) and `default-channel` are
general and work from any channel. Every reply is ephemeral and goes back through the
command's response URL rather than being posted into the channel, so the general
commands also work in a DM with the app and in channels the bot has not joined.

#### Standard jobs (`/flowtree review`)

Some subcommands submit a *standard job*: a job that CI also dispatches, which a person can
run by hand once they are ready for it. Each one is a named `StandardJob` template in the
`StandardJobs` registry, and the dispatcher looks subcommands up there. Adding another
standard job, such as an auto-resolve `fix-ci` or the docs review, takes one `register` call
naming its CI prompt builder. Standard jobs act on the invoking channel's workstream and
appear in `/flowtree help`.

| Command | Description |
|---------|-------------|
| `/flowtree review [instructions]` | Submit CI's general review of this channel's branch. Any extra text is appended to the prompt |

- **One prompt source.** The prompt is rendered by running CI's own builder
  (`tools/ci/prompts/build-review-prompt.sh`) through `CiPromptScript`, so the Slack
  command and CI use the same template. The controller image bundles that directory at
  `/app/tools/ci/prompts`. `FLOWTREE_CI_PROMPTS_DIR` overrides the location.
- **Review threads.** The review job is asked to read, address and reply to every
  unresolved review thread on the branch's pull request and on its companion pull
  requests in dependent repositories. The companion pull requests are listed in the
  job's instructions, and the review-feedback completion gate covers them.
- **Same guards as CI.** The job is submitted through the `/api/submit` path in-process
  (`FlowTreeApiEndpoint.submit`), so the test-execution limits and the git-identity and
  no-agents checks apply to it. It is a remediation pass, recorded against the head of the
  branch's open pull request; when the branch has no open pull request (or its head cannot
  be looked up) the review is refused. A workstream set up from a local working directory
  has no `repoUrl`, so its pull request cannot be looked up; the review is refused with
  that reason until `/flowtree setup <repo-url> <branch>` gives it one. Before it
  submits, the command refuses while the workstream already has a job running or waiting
  for a worker. Every refusal is answered with its reason. A successful submission is
  answered with the job id and a link to the job's thread.
- **Works when auto-dispatch is paused.** The per-PR remediation cap pauses auto-dispatch
  pending a person, and the command is that person acting, so the cap never refuses it.
  Like a person's commit, it resets the pass count, so auto-dispatch resumes after it.
  Nor is it refused as a repeat of the last pass on the same head: the repeat check
  stops automated re-triggers, and a person asking again has decided the pass should run.
  Only the in-process path a Slack command takes carries this; a `POST /api/submit` body
  that claims a `slack:` `submittedBy` is capped like any other pass.
- **Acknowledged first.** The handler hands the submission to `StandardJobs`' submitter
  and returns, so the command is acknowledged within Slack's three-second deadline; the
  reply arrives through the command's response URL once the submission finishes. A
  workstream is reserved while its request waits on or runs in the submitter: a second
  request for it is refused at once rather than queued, so concurrent standard-job requests
  for one workstream cannot both pass the one-job-in-flight check, and the submitter holds
  at most one request per workstream. Requests for different workstreams run in parallel,
  so a slow prompt build for one workstream does not delay another's reply. The check is a
  pre-check, though. `/api/submit` holds to one job at a time only a branch that several
  workstreams commit to or whose queue has entries, so on any other branch a CI or
  ar-manager submission that arrives between the check and the submit is not excluded.

### SlackNotifier

Sends messages to Slack channels using the Bot User OAuth Token. Handles job-started and job-completed notifications with status indicators. Can create private Slack channels and invite a designated owner user.

**Channel creation:**

When a workstream is registered via the API without an existing channel, `createChannel(name)` creates a **private** Slack channel and optionally invites the configured `channelOwnerUserId`. Returns the new channel ID or `null` in simulation mode (no bot token).

**Null-safe messaging:**

`postMessage` and `postMessageInThread` gracefully handle `null` or empty channel IDs by returning `null` without throwing. This supports workstreams that are registered before their Slack channel exists.

### FlowTreeApiEndpoint

Lightweight HTTP server (NanoHTTPD, default port 7780) that receives status events and Slack messages from agents via the workstream URL pattern.

**Endpoints:**

| Method | Path | Body | Description |
|--------|------|------|-------------|
| GET | `/api/workstreams` | -- | List registered workstreams (see [Workstream listing filters](#workstream-listing-filters) below) |
| GET | `/api/workstreams/{id}/jobs/active` | -- | List jobs still recorded as running for a workstream; each entry carries `jobId`, `workstreamId`, `startedAt`, `heartbeatAt`, `ageSeconds`, `sinceHeartbeatSeconds`, `node` (when known), `state` (`RUNNING`, or `UNRESPONSIVE` once silent past the configured threshold), and `description` (see Javadoc on `FlowTreeApiEndpoint`) |
| GET | `/api/workstreams/{id}/jobs/pending` | -- | List jobs the controller accepted but no worker has started; each entry carries `jobId`, `workstreamId`, `submittedAt`, `ageSeconds`, `submittedBy`, `requiredLabels`, `state` (`SUBMITTED`, or `LOST` once the wait passes the configured threshold), and `description`. Pending jobs are never auto-failed |
| GET | `/api/jobs/{jobId}` | -- | One job's most recent event, read from the job store first so a job is found from the moment it is accepted; carries the event fields plus `state` (`SUBMITTED`, `LOST`, `RUNNING`, `UNRESPONSIVE`, or the terminal status, derived with the same thresholds as the listings above), `submittedAt` when recorded, `phase` when recorded, and `workstreamId` (from the store for a job no notifier has seen yet). `LOST` is a label, not a terminal status: `LostJobRecovery` escalates such a job, and it may still start |
| GET | `/api/queue` | -- | Every entry of the controller's per-branch job queue still waiting or running (`{"ok": true, "entries": [...]}`). A submission with `queueOnBranch: true` (and `onAheadFailure`: `hold` or `run`) is accepted into its repository branch's queue when work is in flight there and started, one at a time in submission order, when the branch is free; while a branch has a queue, other submissions to it are ordered behind it (answered `queued: true` and `skipped: true`). Each entry carries `queueId`, `state` (`QUEUED`, `HELD`, `STARTING`, `STARTED`), `position`, `behindJobId`/`behindQueueId`, `reason` when held and `startedJobId` once started. `GET /api/queue/{queueId}`, `GET /api/jobs/{queueId}` and `GET /api/workstreams/{id}/jobs/queued` read the same entries — see `BranchQueue` |
| POST | `/api/queue/{queueId}/withdraw`, `/api/queue/{queueId}/release` | `{"requestedBy":"...","reason":"..."}` | Withdraw a waiting entry, or let a `HELD` entry start whatever held it; the requester and reason are recorded on the entry and posted to the workstream — see `BranchQueueEndpoints` |
| POST | `/api/jobs/{jobId}/heartbeat` | `{"node":"...","phase":"..."}` | Liveness heartbeat posted on a timer by the job's own harness (`HarnessHeartbeatSender`); records the heartbeat and worker node, and the phase when given |
| POST | `/api/workstreams/{id}/messages` | `{"text":"..."}` | Post a message to the workstream's channel |
| POST | `/api/workstreams/{id}/jobs/{jobId}/messages` | `{"text":"..."}` | Post a message to the job's thread |
| POST | `/api/workstreams/{id}/submit` | `{"prompt":"..."}` | Submit a new job (see [CI Integration: Submit Endpoint](./ci-integration.md#submit-endpoint)) |
| POST | `/api/workstreams` | `{"defaultBranch":"...","channelName":"..."}` | Register a new workstream (auto-creates private Slack channel) |
| POST | `/api/workstreams/{id}/update` | `{"channelId":"...","channelName":"..."}` | Update an existing workstream |
| POST | `/api/workstreams/{id}` | `{"jobId":"...","status":"..."}` | Receive a status event |
| POST | `/api/workstreams/{id}/jobs/{jobId}` | `{"jobId":"...","status":"..."}` | Receive a job status event |
| GET | `/api/health` | -- | Health check |
| GET | `/api/stats` | -- | Weekly job statistics (query params: `workstream`, `period`) |
| GET | `/api/stats/daily` | -- | Agent wall-clock time per day across every workstream (query params: `from`, `to`, `tz`; see [CI Integration: Daily Agent Time Endpoint](./ci-integration.md#daily-agent-time-endpoint)) |
| GET | `/api/throughput/window` | -- | Windowed throughput retrospective (jobs by outcome, spend, tokens, per-kind/runner/model breakdowns). Query params: either `preset` (`1h`, `3h`, `6h`, `24h`, `7d`) or both `from` and `to` as ISO-8601 instants, never both forms; optional `workstream` — see `ThroughputQueryHandler` |
| POST, GET | `/api/workstreams/{id}/jobs/{jobId}/blocked` | `{"category":"...","detail":"..."}` (POST) | Record (POST, from the `job_report_blocked` tool) or read back (GET, by the job's worker) an agent's claim that its job is blocked; an unknown `category` is rejected with 400 — see `BlockedEndpointHandler` |
| GET | `/api/tracker/claimable` | -- | How many tasks of a tracker release an agent could claim (query params: `project`, `release` — names). Returns the tracker's own `{"ok", "release_id", "count"}`; used by CI to decide whether to start a task-planning round. 503 when the tracker is unreachable |
| POST | `/api/tracker/claim` | `{"project", "release", "workstreamId"}` | Claims the next ready task of a tracker release (names) for a registered workstream, linking the task to it. Returns `{"ok": true, "task": {...}}`, or `"task": null` when nothing is claimable. Used by CI after registering the workstream, to hand the claimed task to the agent. 400 when a field is missing or blank, 404 when `workstreamId` is not registered, 503 when no tracker is configured, 502 when the tracker call fails |
| GET | `/api/tools/{name}` | -- | Download a pushed tool's Python source file |
| POST | `/api/alerts` | `{"text":"...","recipients":["..."],"severity":"INFO"}` | Deliver free-form text to the named SMS recipients configured via `setSmsCompliance`, subject to a per-caller rate limit and recipient opt-out. The response reports the `delivered`, `unknown`, `optedOut`, and `known` recipient names — see `AlertRequestHandler` |
| POST | `/api/sms/inbound` | SignalWire form-encoded `From`, `To`, `Body` | Inbound-SMS webhook for carrier compliance keywords (STOP/START/HELP): records or clears the sender's opt-out in the `SmsOptOutRegistry` and replies with cXML — see `InboundSmsHandler` |
| POST | `/api/github/webhook` | GitHub webhook delivery (`application/json`) | Signed GitHub webhook: posts pull request merges, closes and draft-status changes to the channel of the workstream that owns the head branch — see [GitHub Webhooks](./github-webhooks.md) |

#### Workstream listing filters

`GET /api/workstreams` accepts these optional query parameters:

- **Filters:** `workspaceId`, `repoUrl` (matched on repository identity — SSH and HTTPS spellings of one repository are equivalent), `dispatchCapable` (`true`/`false`), `archived` (`true`/`false`, supersedes `includeArchived`), and `lifecycle` (exact-match on the classification added by `includeLifecycle`, applied after enrichment so a single call can ask "show me the merged workstreams").
- **Enrichments:** `includeStatus` (adds `lastJobId`, `lastJobStatus`, `lastJobAt`, `lastJobStartedAt`, `lastJobFinishedAt`), `includePullRequest` (adds `pullRequest`, read from the most recent job that recorded one), `includePullRequestState` (adds `prCount` and `pullRequestState` for `defaultBranch`, counting its pull requests in every state: one page of the repository's 100 most recently updated pull requests, cached for 60s per repository, plus, when the repository has more pull requests than that page holds, a head-filtered lookup for each listed branch (whose older pull requests the page may not show), at most 100 per listing and cached for up to an hour, or until the repository page no longer reaches back to when the lookup was taken; a row whose pull requests are not yet known has no `prCount` and the lifecycle `unknown`), `includeLifecycle` (adds `lifecycle` and `lifecycleReason`; honours `idleDays`, default 14).
- **Deadline:** `enrichmentDeadlineMs` (default 8000, at most 120000) bounds how long the pull-request and lifecycle enrichments wait for GitHub. A caller sets it below its own read timeout. At the deadline the listing is answered with what is known: rows not yet resolved carry no `prCount` and the lifecycle `unknown` (never `prCount: 0` or `idle`), and the lookups continue in the background, one warm at a time, so repeating the listing fills them in.

All enrichments default to off. An empty query value counts as absent. The full Javadoc table is in `FlowTreeApiEndpoint.java` and `WorkstreamListing.java`.

When a `ClaudeCodeJob` has `workstreamUrl` set, it passes the URL to Claude Code as the `AR_WORKSTREAM_URL` environment variable. The `ar-manager` HTTP MCP server reads this (forwarded to it by the controller) and the `send_message` tool POSTs messages to `{url}/messages`.

#### Workstream Registration Endpoint

```
POST /api/workstreams
Content-Type: application/json
```

Registers a new workstream dynamically. When a `channelName` is provided and a Slack bot token is available, a **private** Slack channel is automatically created and the configured `channelOwnerUserId` is invited. This is used by CI pipelines (via `register-workstream.sh`) to create workstreams on the fly when new plan documents are detected.

**Request body:**

| Field | Type | Required | Description |
|-------|------|----------|-------------|
| `defaultBranch` | `string` | Yes | The git branch for this workstream |
| `baseBranch` | `string` | No | Base branch for new branches (default: `"master"`) |
| `repoUrl` | `string` | No | Repository clone URL |
| `planningDocument` | `string` | No | Path to the plan document (relative to repo root) |
| `completionListeners` | `string[]` | No | Workstream IDs to notify with automated wake-up jobs when this workstream completes |
| `dormantForCompletionListeners` | `boolean` | No | Drop completion-listener wake-ups to this workstream while preserving manual submissions; defaults to `false` |
| `maxWallClockHours` | `integer` | No | Workstream-level ceiling on a job's total wall-clock time, in hours. **Omit** the field to let jobs inherit `RestartGovernor.DEFAULT_MAX_WALL_CLOCK`; the controller parses this value as an integer, so sending JSON `null` is **not** the way to inherit — it is read as `0` and disables the ceiling. `0` disables the ceiling for jobs on this workstream |
| `channelName` | `string` | No | Desired Slack channel name (a private channel is created if provided) |
| `kind` | `string` | No | Classification used for archival triage: one of `feature`, `orchestrator`, `standing`. An explicit value wins; otherwise it is inferred from the branch name (`orchestrator` when `defaultBranch` equals `baseBranch`, `standing` when `defaultBranch` starts with `orchestration/`, `feature` otherwise). An unrecognised value is rejected with a 400 |

**Response (200):**

```json
{
  "ok": true,
  "workstreamId": "ws-abc123",
  "channelId": "C0123456789",
  "channelName": "w-project-plan-foo"
}
```

#### Workstream Update Endpoint

```
POST /api/workstreams/{id}/update
Content-Type: application/json
```

Updates fields on an existing workstream. All fields are optional; only provided non-empty fields are applied.

**Request body:**

| Field | Type | Description |
|-------|------|-------------|
| `channelId` | `string` | Override the Slack channel ID |
| `channelName` | `string` | Override the channel display name |
| `defaultBranch` | `string` | Change the target branch |
| `baseBranch` | `string` | Change the base branch |
| `repoUrl` | `string` | Change the repository URL |
| `planningDocument` | `string` | Change the plan document path |
| `completionListeners` | `string[]` | Replace the workstream IDs notified on completion |
| `dormantForCompletionListeners` | `boolean` | Pause or resume automated completion-listener wake-ups to this workstream; omitted values leave the current state unchanged |
| `maxWallClockHours` | `integer` | Change the workstream's wall-clock ceiling. An integer replaces the ceiling (in hours, with `0` disabling it); a **negative** value (e.g. `-1`) clears the override so jobs inherit the default. The controller parses this value as an integer, so JSON `null` is read as `0` and is not the way to clear |
| `kind` | `string` | Change the classification used for archival triage: one of `feature`, `orchestrator`, `standing`. Presence-signalled — omitting the field leaves the current classification untouched; an unrecognised value is rejected with a 400 |

### JobStatsStore

HSQLDB-backed storage for job timing data and statistics. Records job start/completion events with timing metrics extracted from Claude Code output. Provides weekly aggregation queries for the `/flowtree stats` command and the `/api/stats` endpoint.

- Database path: `~/.flowtree/stats` (HSQLDB file database)
- Automatically cleans orphaned STARTED rows older than 7 days on initialization
- Initialized and wired by `FlowTreeController` at startup
- Tracks a `heartbeat_at` timestamp per job, written on every status event the controller receives and on every `POST /api/jobs/{jobId}/heartbeat` the job's harness sends on its own timer, so a job whose subprocess has died without posting a terminal status can still be distinguished from one that is running. `StuckJobScanner` consumes the heartbeat column to fail jobs silent for more than twice the workstream's wall-clock ceiling; the result flows through the same completion path as a real failure
- `getActiveJobs(workstreamId)` returns the `ActiveJob` records (id, workstream, started-at, last heartbeat, node, description) the `GET /api/workstreams/{id}/jobs/active` endpoint exposes; `getPendingJobs(workstreamId)` returns the `PendingJob` records behind `GET /api/workstreams/{id}/jobs/pending`

### WorkstreamMetadataStore

HSQLDB-backed storage for workstream *metadata*. The workstreams YAML holds
configuration only — branch, base branch, repository, dependent repositories,
labels, phase configs, capabilities and flags. Values that grow without bound
or change on every job are metadata and are kept in this store instead, so the
YAML stays small and cheap to rewrite. Today the only metadata field is
`planInstructions`; every other workstream field is configuration.

- Database path: `workstream-metadata` in the directory holding
  `workstreams.yaml` (`/config`, i.e. `/Users/Shared/flowtree/controller/`, in
  the controller stack), beside the `stats` database, so backing up that
  directory backs up configuration, statistics and metadata together
- Opened by `FlowTreeController` when the YAML is loaded and closed on stop
- On every load, metadata still present in the YAML (written by an older
  controller) is committed to the store first and then removed from the YAML
  by an atomic rewrite; a load with nothing to move writes nothing. If the
  database cannot be opened, or that write fails, the metadata stays in the
  YAML and the controller runs as before
- `WorkstreamConfig.toWorkstreams()` reads all metadata in one query, and
  `syncAndSave` commits it to the store before it rewrites the YAML; a failed
  store write fails the save. The API request and response shapes, including
  `planInstructions` in `GET /api/workstreams`, are unchanged

### SlackListener

Manages the mapping between Slack channels and workstreams. Extracts prompts from `@bot` mentions, creates `ClaudeCodeJob.Factory` instances, and submits them to connected agents.

**Dynamic registration:** `registerAndPersistWorkstream(workstream)` registers a workstream in memory and persists the updated config to the YAML file. This is used by the registration API endpoint to support runtime workstream creation from CI pipelines.

### SlackWorkstream

Maps a Slack channel to a set of job defaults. Each workstream has:

- **channelId / channelName** -- the Slack channel (nullable for workstreams created before their channel exists)
- **defaultBranch** -- git branch for commits
- **baseBranch** -- branch to create new target branches from (defaults to `"master"`)
- **planningDocument** -- path to a plan document (relative to repo root) that agents read before starting work
- **repoUrl** -- repository clone URL for automatic checkout
- **allowedTools, maxTurns, maxBudgetUsd** -- job configuration defaults
- **useTmux** -- workstream-level default for whether to launch agents in a `tmux` session (per-call override at submission time)
- **dispatchCapable** -- when `true`, agents on this workstream are permitted to call dispatch / orchestration MCP tools (e.g. `workstream_register`, `workstream_update_config`); defaults to `false` for safety
- **trackerCapabilities** -- tracker roles granted to agents on this workstream. The one role is `planner`: its agents may create tasks with every field set, edit any task in the workspace, and create releases. Without it an agent may still read its workspace's tracker, file a backlog task, and edit the tasks linked to its own workstream. Empty by default; ar-manager enforces the role. `steward`, an earlier role name, is accepted as an alias and stored as `planner`
- **agentPermissionBypassBranches** -- branch-name prefixes (e.g. `ci/`) whose coding-agent jobs may bypass the agent runtime's interactive permission prompts; a job qualifies when its target branch starts with one of the prefixes. Empty by default (no branch qualifies); blank entries are dropped, and a job with no target branch never qualifies. Prefer the per-job grant (`skip_agent_permission_prompts` on `workstream_submit_task`), which applies to one job and is never stored on the workstream
- **maxWallClockHours** -- workstream-level ceiling on a job's wall-clock time, in hours. Defaults are inherited from `RestartGovernor.DEFAULT_MAX_WALL_CLOCK`; setting it on the workstream sets the per-job default (overridable on the job itself) that every job dispatched there starts from. Values below the default lower the ceiling; values above raise it.
- **dormantForCompletionListeners** -- when `true`, automated completion-listener wake-ups targeting this workstream are dropped while manual submissions are still accepted

Workstreams can be defined statically in the YAML config or registered dynamically via `POST /api/workstreams`. A workstream without a `channelId` (registered before its Slack channel is created or in simulation mode) is still functional for job dispatch.

When a job reaches a terminal state, each workstream ID in `completionListeners` receives an automated wake-up job. The controller coalesces repeated notifications from the same source/listener pair, enforces a per-listener single-in-flight debounce, and caps wake-up depth, breadth, and frequency. A listener can set `dormantForCompletionListeners: true` when it has reached a stable state; this drops only automated listener wake-ups, not manual jobs. The debounce clears when the submitted wake-up completes, so a later completion can trigger a new reconciliation.

Agents connect inbound to the controller's FlowTree server. The controller distributes jobs round-robin to whichever agents are currently connected.

## Configuration

### Token Resolution

Tokens are resolved in order (first match wins):

1. `--tokens <file>` CLI argument
2. `./slack-tokens.json` in the working directory
3. `SLACK_BOT_TOKEN` / `SLACK_APP_TOKEN` environment variables

**Token file format:**

```json
{
  "botToken": "xoxb-...",
  "appToken": "xapp-..."
}
```

### Workstream Configuration (YAML)

```yaml
# Channel owner (optional, global).
# Slack user ID to auto-invite when creating new private workstream channels
# via the POST /api/workstreams registration endpoint.
# Get your user ID from Slack profile > "..." > "Copy member ID".
# channelOwnerUserId: U0123456789

# Optional: centralized MCP servers started by the controller as HTTP processes.
# Agents connect over HTTP instead of stdio. Enables shared state and
# cross-project portability. Omit this section for local stdio (the default).
mcpServers:
  ar-memory:
    source: tools/mcp/memory/server.py
    port: 7783

# Optional: pushed MCP tools served as files by the controller and downloaded
# into dev containers on first use. Use for tools that need to run in the
# agent's filesystem namespace rather than the controller's. Each entry
# supports an optional 'env' map for per-tool environment variables. The
# previous default ar-messages and ar-github pushed tools have been retired
# — their functionality is now exposed by the centralized ar-manager HTTP
# MCP server (send_message, github_pr_*, github_read_file, etc.).
# pushedTools: {}

workstreams:
  - channelId: "C0123456789"
    channelName: "#project-agent"
    defaultBranch: "feature/work"
    baseBranch: "master"             # New branches created from origin/<baseBranch>
    pushToOrigin: true
    allowedTools: "Read,Edit,Write,Bash,Glob,Grep,TaskOutput,TaskStop"
    maxTurns: 50
    maxBudgetUsd: 10.0
    # Optional: jobs on this workstream may run up to 12 hours of wall-clock
    # time. Omit to inherit RestartGovernor.DEFAULT_MAX_WALL_CLOCK. Set to 0
    # to disable the ceiling entirely.
    # maxWallClockHours: 12

  # Per-workstream env vars override global pushed tool env.
  # Useful for per-org tokens or workstream-specific config.
  - channelId: "C9876543210"
    channelName: "#ops-agent"
    defaultBranch: "feature/ops"
    baseBranch: "master"
    maxBudgetUsd: 5.0
    env:
      GITHUB_TOKEN: ghp_ops_org_token
```

**Dynamic workstream registration:** Workstreams can also be created at runtime via `POST /api/workstreams`. The registered workstream is added to the in-memory config and persisted back to the YAML file. This is used by the `verify-completion.yaml` CI workflow to create workstreams automatically when a new plan document is detected on a feature branch.

See the [Centralized MCP Servers](coding-agent.md#centralized-mcp-servers) and [Pushed Tools](coding-agent.md#pushed-tools) sections in the coding agent docs for architecture details.

### Environment Variables

| Variable | Description |
|----------|-------------|
| `SLACK_BOT_TOKEN` | Bot User OAuth Token (`xoxb-...`) |
| `SLACK_APP_TOKEN` | App-level token for Socket Mode (`xapp-...`) |
| `SLACK_CHANNEL_ID` | Default channel (when not using YAML config) |
| `SLACK_CHANNEL_NAME` | Human-readable name for the default channel |
| `FLOWTREE_PORT` | FlowTree server listening port (default: `7766`) |
| `GIT_DEFAULT_BRANCH` | Default branch for commits |

### CLI Arguments

| Argument | Description |
|----------|-------------|
| `--tokens, -t <file>` | JSON file with `botToken` and `appToken` |
| `--config, -c <file>` | YAML workstream configuration file |
| `--channel <id>` | Single channel to monitor |
| `--channel-name <name>` | Human-readable channel name |
| `--branch <name>` | Default git branch |
| `--api-port <port>` | HTTP API endpoint port (default: 7780) |
| `--flowtree-port <port>` | FlowTree server listening port (default: 7766) |

## Simulation Mode

When Slack tokens are not provided, the controller starts in **simulation mode**. The HTTP API endpoint still runs, but no Slack connection is established. Use `simulateMessage(channelId, text)` to test the pipeline without a live Slack workspace.

```java
FlowTreeController controller = new FlowTreeController("", "");
controller.registerWorkstream(workstream);
controller.start(); // Enters simulation mode

controller.setEventSimulator((channel, message) -> {
    System.out.println("Would send to " + channel + ": " + message);
});

controller.simulateMessage("C0123456789", "@bot fix the login bug");
```
