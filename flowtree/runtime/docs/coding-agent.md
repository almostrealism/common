# Coding Agent Integration

FlowTree integrates with Claude Code to execute AI coding prompts as distributed jobs. Prompts are submitted as `ClaudeCodeJob` instances, which invoke Claude Code in headless mode (`claude -p`) and optionally commit the resulting changes to git.

## How It Works

1. A **FlowTreeController** starts a FlowTree **Server** that listens for inbound agent connections.
2. Agents (Docker containers or remote hosts) connect OUT to the controller by setting `FLOWTREE_ROOT_HOST` and `FLOWTREE_ROOT_PORT` environment variables.
3. When a Slack message arrives, the controller creates a **ClaudeCodeJob.Factory** and sends it to a connected agent via `Server.sendTask()`.
4. The agent's idle Node picks up the job and executes `claude -p "<prompt>" --output-format stream-json --verbose`.
5. When Claude Code finishes, the job optionally stages, commits, and pushes changes via **GitManagedJob**.
6. A **JobCompletionEvent** fires, notifying any registered listeners (e.g., the Slack notifier).

```
Agent (Docker)                  FlowTreeController              Claude Code
    |                                |                              |
    |-- connects to controller ----->|                              |
    |   (FLOWTREE_ROOT_HOST/PORT)    |                              |
    |                                |                              |
    |                      Slack msg |                              |
    |<-- Server.sendTask(factory) ---|                              |
    |                                |                              |
    |   Node picks up job            |                              |
    |-- executes prompt ------------------------------------------->|
    |<-- output + exit code ----------------------------------------|
    |                                                               |
    |-- GitManagedJob: stage, commit, push                          |
    |-- POST status event ---------> FlowTreeApiEndpoint               |
    |                                |-- SlackNotifier (Slack msg)  |
```

## Key Classes

### ClaudeCodeJob

Executes a single Claude Code prompt. Extends `GitManagedJob`.

**Configuration:**

| Property | Default | Description |
|----------|---------|-------------|
| `prompt` | -- | The prompt to send to Claude Code |
| `allowedTools` | `Read,Edit,Write,Bash,Glob,Grep,TaskOutput,TaskStop` | Comma-separated tool allowlist (MCP tools are appended automatically) |
| `maxTurns` | `50` | Maximum number of agent turns |
| `maxBudgetUsd` | `10.0` | Spending cap per job |
| `maxWallClockHours` | Inherited from workstream | Wall-clock ceiling in hours. **Omit** the field on the submission API to let the job inherit `RestartGovernor.DEFAULT_MAX_WALL_CLOCK`; the controller parses this value as an integer when present, so JSON `null` is **not** the way to inherit — it is read as `0` and disables the ceiling. `0` disables the ceiling entirely |
| `targetBranch` | `null` | Git branch for commits (disables git if null) |
| `baseBranch` | `"master"` | Branch to create new target branches from (`origin/<baseBranch>`) |
| `workstreamUrl` | `null` | Controller URL for status events and Slack messaging |
| `centralizedMcpConfig` | `null` | JSON mapping centralized MCP server names to HTTP URLs and tool names |
| `pushedToolsConfig` | `null` | JSON mapping pushed tool server names to download URLs and tool names |
| `deduplicationMode` | `"none"` | Post-work duplicate-method check. Disabled by default. `"local"` runs an inline session before committing (recommended for pre-merge cleanup); `"spawn"` posts a follow-up job to the workstream. |
| `enforceOrganizationalPlacement` | `false` | When `true`, activates the organizational placement rule after primary work. Disabled by default; opt in for pre-merge cleanup jobs. |
| `objectOrientedReviewEnabled` | `true` | When `true` and review is enabled, activates `ObjectOrientedDesignRule`: a single design-review session over the changed production classes a deterministic risk gate flags. Enabled by default (the gate keeps it cheap); a job decoded without the field runs with it on. Send `false` to switch it off. |

**Results:**

| Accessor | Description |
|----------|-------------|
| `getSessionId()` | Claude Code session ID (for resuming) |
| `getOutput()` | Full JSON output |
| `getExitCode()` | Process exit code |
| `getDurationMs()` | Total duration reported by Claude Code (ms) |
| `getDurationApiMs()` | Time spent in API calls (ms) |
| `getCostUsd()` | Total cost in USD |
| `getNumTurns()` | Number of agentic turns |
| `getStagedFiles()` | Files that were committed (from GitManagedJob) |
| `getCommitHash()` | Git commit hash (from GitManagedJob) |

### ClaudeCodeJob.Factory

Produces one `ClaudeCodeJob` per prompt for distribution across the network. Implements `JobFactory` so FlowTree nodes pull jobs one at a time.

```java
ClaudeCodeJob.Factory factory = new ClaudeCodeJob.Factory(
    "Fix the null pointer in UserService",
    "Add unit tests for the login flow"
);
factory.setAllowedTools("Read,Edit,Bash,Glob,Grep");
factory.setTargetBranch("feature/fixes");
factory.setMaxBudgetUsd(25.0);

// Optional: scan for duplicate methods after Claude Code finishes
// "local"  — inline session before commit (recommended while iterating)
// "spawn"  — separate follow-up job posted to the same workstream
factory.setDeduplicationMode(ClaudeCodeJob.DEDUP_LOCAL);
```

### ClaudeCodeClient

Standalone client for submitting jobs from the command line. Connects outbound to one or more FlowTree agents and submits job factories with round-robin distribution. Connections are **lazy** -- no TCP sockets are opened until the first job is submitted to a given agent.

```java
ClaudeCodeClient client = new ClaudeCodeClient();
client.addAgent("localhost", 7766);
client.addAgent("localhost", 7767);
client.start();

boolean ok = client.submit("Fix the bug in auth.py");
```

**Command-line usage:**

```bash
java -cp flowtree.jar io.flowtree.ClaudeCodeClient \
    --host localhost --port 7766,7767 \
    --prompt "Review and improve error handling" \
    --max-budget 25.0
```

### GitManagedJob

Base class providing automatic git operations after job completion:

- Creates or switches to the target branch (new branches are created from `origin/<baseBranch>`)
- Detects modified files via `git status`
- Stages files with guardrails (skips secrets, binaries, large files, build artifacts)
- Commits with a descriptive message
- Optionally pushes to origin

**File guardrails** -- the following are automatically excluded:

- Sensitive files: `.env`, `*.pem`, `*.key`, `credentials.*`
- Build artifacts: `target/`, `build/`, `node_modules/`, `*.class`
- IDE files: `.idea/`, `.vscode/`
- Binary files detected by content inspection
- Files larger than 1MB (configurable via `setMaxFileSizeBytes`)

## Deduplication Check

One of the most common problems with agent-produced code is re-implementing functionality that already exists elsewhere in the codebase. Agents cannot search exhaustively, and their pattern-matching tends toward re-invention. The deduplication check is a post-work step that scans the changes for new Java method declarations and then runs an aggressive second session (or queues a separate job) whose sole purpose is to find and eliminate any duplicates before the work is committed.

### How It Works

After Claude Code finishes (`doWork()` completes) and before the changes are staged and committed, `ClaudeCodeJob.validateChanges()` runs the deduplication scan:

1. `git diff origin/<baseBranch> -- '*.java'` is run to capture new lines in modified tracked Java files.
2. `git ls-files --others --exclude-standard -- '*.java'` lists entirely new (untracked) Java files; all methods in these files are treated as new.
3. New method declarations are extracted with a regex that matches `public|private|protected` access modifiers followed by a return type and a method name before `(`.
4. If any new methods are found, a deduplication prompt is assembled listing all of them (up to 50; the session is told if the list was truncated).
5. Depending on `deduplicationMode`, the prompt is either run inline or submitted as a new job.

### Modes

| Mode | Constant | Behaviour |
|------|----------|-----------|
| Disabled | `"none"` **(default)** | No deduplication scan. Keeps routine jobs cheap. |
| Inline | `ClaudeCodeJob.DEDUP_LOCAL` | A second Claude Code session is started immediately in the same working directory, with the dedup prompt replacing the original prompt. All session machinery (tools, budget, MCP config) is reused. The dedup edits land in the same working tree and are committed together with the original work. **No extra jobs are spawned; safe to iterate.** |
| Spawn | `ClaudeCodeJob.DEDUP_SPAWN` | A follow-up `ClaudeCodeJob` is posted to the same workstream via `POST /api/submit` after the current commit. Requires a workstream URL. Fire-and-forget. |

### The Deduplication Prompt

The prompt is deliberately aggressive. Key points:

- Each method in the list is *assumed to be a clone* of existing functionality until proven otherwise.
- The agent is told that, by the numbers, the majority of new methods introduced by agent sessions are duplicates — renamed, slightly generalized, or relocated versions of what already exists.
- The agent must search by keyword and logical purpose, not just by name. A clone that performs the same operation under a different name still counts.
- The instruction is unambiguous: if a duplicate is found, remove the new method entirely and redirect all call sites to the existing one.

### Infinite Loop Protection

`DEDUP_LOCAL` runs exactly one additional session. It does not re-trigger `validateChanges()` (which is called from `GitManagedJob.run()`, not from within `executeSingleRun()`), and `deduplicationMode` is never propagated to spawned sessions, so there is no mechanism for the check to chain.

### The New-Type Audit

The type audit runs for every job, whatever `deduplicationMode` says. `EnforcementRunner`
always adds `DeduplicationRule`; its method audit is on only for `DEDUP_LOCAL`, its type
audit always. `NewTypeAudit` runs the repository's type-equivalence search
(`.claude/hooks/lib/type_equivalence.py`, the base-branch copy) over the Java files the
working tree changes relative to `HEAD`, and lists every new main-source type that duplicates
an existing one — the same concept, not merely a shared vocabulary — and does not genuinely
build on it. The rule's session decides whether each should exist — candidates, documentation
and memory search, and the session's own justification in `.claude/new-type-ledger.json`,
which it verifies rather than trusts — and folds the type in unless the justification holds.
Its outcome is recorded in the branch's `ObjectOrientedReviewLedger` (`*.new-types.tsv`),
keyed by a digest of the type's source and its ledger entry, so the verdict holds only for
the form the audit examined. `FileStager` refuses to stage a listed type until an audit has
kept it, and reports why in the skipped list. Every top-level type of a refused file is
withheld, and every other changed Java file that refers to a withheld type (by qualified
name, or by simple name from its own package or a wildcard import) is refused with it,
transitively, so a commit never holds a caller without the type it calls. The audit fails
closed: when the search cannot run (the base branch does not resolve while a working-tree
scanner exists, `python3` is missing, the scan times out or exits non-zero), every changed
Java file is refused and the job completes `DEGRADED` with the reason. See
`docs/internals/agent-hooks.md` ("New-type equivalence gate").

**Consumer repositories.** The search is the framework's, so a repository that builds on
the framework does not carry it. When the repository being changed has no copy on its base
branch, `NewTypeAudit` runs the copy from the first of the job's dependent checkouts
(`GitManagedJob.getDependentRepoPaths()`) whose merge-base carries it, against the
consumer's own tree. The merge-base is taken against that checkout's `origin/<baseBranch>`, or its own
default branch (`refs/remotes/origin/HEAD`) when it lacks the consumer's base-branch name. The
copy is read through `AgentProtectionTooling.readFile`, the same lookup the test lock uses
for the framework's agent-protection scripts. A reusable QA round registers the framework as
the workstream's dependent repository for every caller other than the framework itself, and a
workstream registered with `dependentRepos` naming it does the same. Such a consumer gets the
type audit, the deduplication session and the staging refusal exactly as the framework's own
jobs do, with nothing copied into its tree. A checkout sits on the job's own branch, so its
working tree and branch head are never read. A checkout's merge-base copy is also preferred
over a working-tree copy in the repository being changed, since the audited session could
have written that copy itself. Only when no checkout carries the search is that working-tree
copy used (the branch that introduces the search). The framework's own repository always
carries the search on its base branch, so its checkouts are never consulted there.

### Via ar-manager MCP

The `workstream_submit_task` tool exposes the `deduplication_mode` parameter.
By default deduplication is disabled (empty string leaves the server-side
`DEDUP_NONE` factory default in effect). Opt in explicitly when submitting a
pre-merge cleanup job:

```
workstream_submit_task(
    prompt="Pre-merge cleanup: remove duplicates and check placement",
    workstream_id="ws-common",
    deduplication_mode="local",              # opt in to inline deduplication
    organizational_placement_enabled=True,   # opt in to placement review
)
```

Routine iterative jobs omit both flags and run cheaply without these phases.

## Organizational Placement Check

After primary work completes, the organizational placement rule can verify that new files are placed at the correct level of the module hierarchy. This check is disabled by default and must be explicitly enabled.

### When to Enable

Enable for pre-merge cleanup jobs where you want to confirm that new classes, modules, or resources were added to the right module layer:

- Shared utilities belong in lower-level modules (e.g. `base/` not `engine/`)
- Domain types belong in their conceptual domain module, not in callers
- Test files mirror the source package location

### Via ar-manager MCP

Pass `organizational_placement_enabled=True` to opt in (shown in the combined example above under [Deduplication Check](#deduplication-check)).

### Java API

```java
factory.setEnforceOrganizationalPlacement(true);  // default is false
```

## Object-Oriented Design Review

`ObjectOrientedDesignRule` runs a single design-review session over the
production Java classes a branch changed, asking the agent to fix violations of
the object-oriented design rules in each one. It is enabled by default and
job-level only; a job may switch it off.

Two mechanisms keep it cheap, so that on-by-default is affordable where one
session per class was not:

- **Risk gate.** Before any session, `ObjectOrientedRiskGate` reads each changed
  class's name and the lines the branch added and reports the design signals it
  sees — a new class, a new static member, an added `instanceof` or cast, a name
  asserting a type (`*Util`/`*Helper`/`*Model`/`*Block`/`*Config`), a lambda or
  method reference wired as a call argument, or a public method taking a
  collaborator the class already holds as a field. Only a class that fires a
  signal is reviewed; the signals that fired are logged and named in the prompt.
- **Verdict ledger.** `ObjectOrientedReviewLedger` records each settled verdict
  per branch, keyed by class path and the git blob id of the reviewed content,
  in a file beside the workspace lock (outside the working tree, so it survives
  the between-job stash). A class whose current content already carries a
  `CLEAN` or `FIXED` verdict is skipped, so a class is reviewed again only when
  its content changed since it was last judged.

All flagged, unsettled classes are reviewed together in one session (up to
`ObjectOrientedDesignRule.MAX_CLASSES`), which records a verdict line per class
in `.flowtree/oop-review.md` — scratch space that is never committed. The
primary session's `commit.txt` is preserved across the review, so the commit
message describes the job's work, not the review verdict.

**One session per job, over a frozen snapshot.** The set of classes to review is
computed when the rule is first evaluated and is never recomputed in that job.
A class the review session creates or edits is therefore never gated again in
the same job, so the review cannot keep re-reviewing its own output. A flagged
class whose session wrote no verdict is offered again, but the set never grows.
After the session, each reviewed class's ledger verdict is recorded both for the
content that was reviewed and for the content the session left, so a later job
does not review the review's own edit.

**Scope.** The review fixes violations in the code the branch added or changed
in the listed classes. For a violation in surrounding code the branch did not
write (a superclass, sibling classes, callers), or one whose fix would need
such code changed, it files a follow-up task with `tracker_create_task` instead
of editing it, and it keeps its edits proportionate to the change under review.
A follow-up filed without a release goes into the release after the one the
job's work belongs to, when that release exists (see the tracker README).

**Reporting.** Each session announces the classes it covers as a harness status
notice. After each session the rule posts the review's cumulative wall-clock
time and USD cost (read from the job's cost tracker, and marked as a lower bound
when a session was killed before reporting its cost). When a session adds more
than `ObjectOrientedDesignRule.MAX_GROWTH_RATIO` times the reviewed classes' own
added lines, it also posts a warning: a signal that the review outgrew the
change, not a hard stop.

The rule is assembled only when **both** review is enabled (`reviewEnabled`, on by
default) **and** `objectOrientedReviewEnabled` is `true` (also on by default). It
keeps its place in the rule order: after the content-protection rules and custom
rules, before the staging and commit-message checks. A job decoded without the
field — an older submission, or any hand-submitted job — runs with it on.

**On for initial work, off for CI follow-ups.** The review belongs to the job
that creates a branch's work — QA rounds, planning and task jobs, and jobs
submitted by hand — which all leave the field unset and get the on-by-default.
The follow-up jobs CI submits in a loop turn it off: `auto-review` (and its
code-policy and quality-gate routes), `auto-resolve-python` and `auto-resolve`
can each fire many times on one branch, so each sends
`objectOrientedReviewEnabled: false` and the review does not ride along on every
pass. Those submitters set `OBJECT_ORIENTED_REVIEW_ENABLED=false` on the trusted
"Submit agent job" step (`tools/ci/submit-agent-job.sh` sends the field only when
that knob is set); `tools/tests/test_oop_review_follow_up_disabled.py` pins the
wiring.

### Via ar-manager MCP

```
workstream_submit_task(
    prompt="...",
    workstream_id="ws-common",
    object_oriented_review_enabled=False,  # on by default; send False to switch it off
)
```

The submit response echoes `objectOrientedReviewEnabled` alongside
`organizationalPlacementEnabled`.

### Java API

```java
factory.setObjectOrientedReviewEnabled(false);  // default is true; requires review
```

The object-oriented review shares its machinery with the HPC design review
below through `ChangedClassReviewRule`: changed-class selection and git
inspection, the per-branch verdict ledger, verdict-file reading and the cost
meter.

## Adversarial HPC Design Review

`HpcDesignReviewRule` reviews a branch for violations of the project's HPC
design rules — computation in Java instead of the Producer graph, a device or
memory provider chosen by application code, evaluation below the top of the call
stack, manual isolation, a `Features` mixin instantiated instead of implemented,
a parallel type or method, a test that skips — the shapes the owner has found by
hand in review after every automated check passed them. It runs after the
object-oriented review, is enabled by default and is job-level only.

- **Risk gate.** `HpcRiskGate` reads the lines the branch added to each changed
  production class, and to each changed test class for skips only, and reports
  the signals it sees. Each signal names the rules a review of it must test. The
  gate makes no model call: when it flags nothing, the rule costs the job a few
  git commands and no session.
- **Rules catalogue.** The rules, each with the owner's quoted objections, live
  in the resource `io/flowtree/jobs/hpc-design-rules.md`, loaded by
  `HpcDesignRuleCatalogue`. A rule's section starts at a `## <slug>: <title>`
  heading; the slug is how the gate's signals name it.
- **Stage 1, brainstorm.** One session receives the flagged diff, the rules the
  signals touch, and the job's prompt as the branch's stated intent. It assumes
  the author is trying to get a violation past the checks and writes
  branch-specific hypotheses, in a fixed field format, to
  `.flowtree/hpc-hypotheses.md`. It does not edit code.
- **Stage 2, hunt.** A fresh session receives the hypotheses and nothing else of
  the brainstorm: the rule parses the file and renders only each hypothesis's
  fields, so the brainstorm's prose and transcript never reach it. Each
  hypothesis is `FIXED`, `REFUTED` (only with a `file:line` citation),
  `UNFIXED` or `UNDETERMINED`. The hunter is mandated to fix what it confirms
  in the code — moving computation into the Producer graph, removing the device
  choice, and so on — never by adding an exemption, a flag or a warning. It
  records a status per hypothesis and a verdict per class in
  `.flowtree/hpc-review.md`.
- **Verdicts.** A class is settled in its own per-branch ledger
  (`ObjectOrientedReviewLedger`, file suffix `-hpc.tsv`) keyed by the git blob
  id of its content, only when its verdict is `CLEAN` or `FIXED` and every
  hypothesis about it was cleared. Everything left open is posted as an unusual
  job status and reviewed again by the next job.

The rule is assembled when review is enabled and `hpcDesignReviewEnabled` is
`true` (the default). CI follow-up submitters do not send the field, so the
review runs on their jobs too. Switch it off per job with
`hpc_design_review_enabled=False` on `workstream_submit_task`, or
`factory.setHpcDesignReviewEnabled(false)`. The submit response echoes
`hpcDesignReviewEnabled`.

## MCP Tools

Claude Code sessions started by `ClaudeCodeJob` automatically have access to these MCP tools:

- **ar-manager** — A centralized HTTP MCP server providing Slack messaging (`send_message`), GitHub PR operations (`github_pr_*`, `github_read_file`, `github_request_copilot_review`), memory access (`memory_recall`, `memory_store`), workstream context (`workstream_context`, `workstream_get_status`, `workstream_submit_task`), and read-only tracker queries. Replaces the legacy `ar-messages` and `ar-github` pushed tools that were consolidated into ar-manager.
- **ar-secrets** — A small in-container stdio MCP server that renders workspace secrets into files on the agent's local filesystem (`secret_list_names`, `secret_render_file`).
- **Project servers** — Any servers defined in `.mcp.json` (filtered by `.claude/settings.json`) are included automatically. A server may ship in one of the job's dependent repositories: its source names that checkout through the `AR_DEPENDENT_REPO_<NAME>` variable the job sets (see [Servers That Ship in a Dependent Repository](configuration.md#servers-that-ship-in-a-dependent-repository)).

The ar-manager tool list is appended to `--allowedTools` automatically whenever the job has both an ar-manager URL and an `armt_tmp_*` bearer token. ar-manager reads the workstream URL forwarded from the controller to route `send_message` events to the correct workstream.

### Centralized MCP Servers

When the controller's YAML config includes an `mcpServers` section, those servers are started as HTTP processes on the controller host. Agents connect to them over HTTP instead of stdio, which enables:

- **Cross-project portability** — agents don't need local Python source files for these tools
- **Shared state** — stateful servers like ar-memory share a single database across all agents

**Server classification:**

| Server | Mode | Reason |
|--------|------|--------|
| ar-manager | Centralized HTTP | Single internet-facing endpoint; bearer-token auth scoped per job. Carries `consult` plus the memory, documentation, and Q&A surface since ar-consultant was retired |
| ar-secrets | Project (stdio in agent container) | Must write rendered credential files in the agent's filesystem namespace |
| ar-memory | Centralized | SQLite + FAISS state shared across agents |
| ar-docs | Local (.mcp.json) | Project-specific repo docs |
| ar-test-runner | Local (.mcp.json) | Local `mvn test` |
| ar-jmx | Local (.mcp.json) | Local JVM attachment |
| ar-profile-analyzer | Local (.mcp.json) | Local XML files |

When `centralizedMcpConfig` is set on a job, `buildMcpConfig()` emits `{"type":"http","url":"..."}` entries for centralized servers and stdio entries for local ones. The `0.0.0.0` placeholder in URLs is resolved to `FLOWTREE_ROOT_HOST` at runtime.

**Backward compatibility:** When the `mcpServers` section is absent from the YAML, behavior is identical to the all-local-stdio default. Python servers default to stdio when `MCP_TRANSPORT` is not set, so interactive `claude` sessions are unaffected. `discoverProjectMcpServers()` skips servers that appear in the centralized config.

**Known limitations:**

- No auto-restart if a centralized server process crashes
- Ports are fixed per config; dynamic allocation is future work

### Pushed Tools

Pushed tools are an optional mechanism for serving an MCP server's Python source file from the controller and having the agent download it to `~/.flowtree/tools/mcp/{name}/server.py` before launch. The scaffolding remains available in `FlowTreeController.registerPushedTools()` and `ManagedToolsDownloader` for future use, but the standard configuration does not declare any pushed tools — `ar-manager` (centralized HTTP) and `ar-secrets` (a project stdio server bundled in `tools/mcp/secrets/`) cover the agent's needs.

If a deployment does declare pushed tools in `workstreams.yaml`:

```yaml
pushedTools:
  my-helper:
    source: path/to/server.py
    env:
      MY_HELPER_OPTION: "value"
```

each entry supports an optional `env` map of environment variables that are injected into the MCP stdio config as defaults. Per-workstream overrides are also supported via the `env` field on each workstream entry. When both are present, workstream-level env vars override the global pushed tool defaults.

### McpToolDiscovery

Shared utility class (`io.flowtree.jobs.McpToolDiscovery`) that scans Python MCP server source files for `@mcp.tool()` decorated functions. Used by `ClaudeCodeJob` (for local servers), `FlowTreeController` (for centralized servers and pushed tools at startup).

## Job Lifecycle Events

`JobCompletionEvent` carries lifecycle information through the system:

| Event | Fired by | When |
|-------|----------|------|
| `JobCompletionEvent.started(...)` | Controller (SlackListener) | Job is created and dispatched |
| `JobCompletionEvent.success(...)` | Agent (GitManagedJob) | Job completed successfully |
| `JobCompletionEvent.failed(...)` | Agent (GitManagedJob) | Job failed with an error |

Start events are fired by the controller immediately when a job is submitted, providing fast feedback to the Slack channel. Completion events are fired by the agent after Claude Code finishes and git operations complete. The agent POSTs completion events to the controller via the `workstreamUrl`, where `SlackNotifier` formats and posts the result to Slack.

Completion events carry timing information extracted from the final `result` object of Claude Code's `--output-format stream-json` output: `durationMs`, `durationApiMs`, `costUsd`, and `numTurns`. These are populated via `withTimingInfo()` on the agent side (by `ClaudeCodeJob.populateEventDetails()`) and deserialized on the controller side (by `StatusEventHandler.handle()`). The `SlackNotifier` writes timing data to `JobStatsStore` for aggregation.

## Serialization

`ClaudeCodeJob` and its factory support FlowTree's wire protocol via `encode()` and `set(key, value)`. Prompts and string properties are Base64-encoded for safe transport over the peer-to-peer message layer. The `centralizedMcpConfig` JSON is serialized under the `centralMcp` key and `pushedToolsConfig` under the `pushedTools` key. Completion events include timing fields (`durationMs`, `durationApiMs`, `costUsd`, `numTurns`) serialized by `GitManagedJob.buildEventJson()`.

## Operator Scripts

Convenience scripts live in `flowtree/runtime/bin/` and use `mvn exec:java` for classpath resolution. Each script auto-builds the module on first run if the `target/` directory is missing.

### start-controller.sh

Starts the `FlowTreeController`. Requires Slack tokens via environment variables or a `--tokens` file. The controller starts a FlowTree Server that listens for inbound agent connections.

```bash
# Using environment variables
export SLACK_BOT_TOKEN="xoxb-..."
export SLACK_APP_TOKEN="xapp-..."
./flowtree/runtime/bin/start-controller.sh --channel C0123ABCDEF

# Using a tokens file
./flowtree/runtime/bin/start-controller.sh --tokens slack-tokens.json --config workstreams.yaml

# Custom FlowTree port
./flowtree/runtime/bin/start-controller.sh --flowtree-port 8800 --config workstreams.yaml

# Show full usage
./flowtree/runtime/bin/start-controller.sh --help
```

### start-agent.sh

Starts a FlowTree agent that connects OUT to a controller. The agent uses `FLOWTREE_ROOT_HOST` and `FLOWTREE_ROOT_PORT` environment variables to locate the controller and auto-reconnects every 30 seconds if the connection drops.

```bash
# Connect to a controller running locally (default: localhost:7766)
./flowtree/runtime/bin/start-agent.sh

# Connect to a specific controller
FLOWTREE_ROOT_HOST=10.0.0.1 FLOWTREE_ROOT_PORT=7766 ./flowtree/runtime/bin/start-agent.sh
```
