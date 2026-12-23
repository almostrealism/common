# MCP Server Development Guidelines

## CRITICAL: Adding a New Tool to server.py

**Every single time an agent has added a new MCP tool to `tools/mcp/manager/server.py`, it has
failed to register it correctly. The tool appeared in the source code but was invisible to MCP
clients. This has happened with `dependent_repos`, `required_labels`,
`github_request_copilot_review`, and others. NOT ONCE was a new tool introduced correctly on the
first attempt.**

Before committing, verify all three requirements below. There is a test suite in
`flowtree/runtime/src/test/java/io/flowtree/jobs/McpToolDiscoveryTest.java` that catches violations.

---

## The Schema Is the Only Path: `SchemaBoundMCP`

Every MCP server in this repository builds its tools on `SchemaBoundMCP`
(`tools/mcp/common/schema_bound.py`). A tool's published input schema is the
only way a value can reach it: a property that is not in the schema does not
exist. The mechanism is structural, not a test:

- **One declaration.** A tool is a typed Python function registered with
  `@mcp.tool()` on a `SchemaBoundMCP` instance. Its `inputSchema` is generated
  from the signature, so the two cannot disagree. Per-parameter descriptions
  and constraints go in `Annotated[T, Field(description=..., ge=...)]` on the
  parameter itself. There are no hand-written `inputSchema` dicts, no
  `@server.list_tools()`/`@server.call_tool()` dispatch and no parallel lists of
  parameter names. Resources, prompts and custom routes cannot be registered.
- **Handlers run in another process.** `seal()` (which every `run`/app entry
  point calls before serving) forks a handler process from the server as it
  stands before its first request (`common/handler_process.py`).
  `SchemaBoundMCP.call_tool`, the only dispatch, strips every property the
  schema does not declare and sends the declared arguments to that process as
  JSON. Request objects, the session, headers, the SDK request context and the
  undeclared values exist only in the boundary process, so nothing a handler
  does (frame walks, heap scans, aliased imports, helpers, context variables)
  can reach them. The dropped names (never their values) come back as
  `ignored_arguments`. A served handler's effects on in-process state happen in
  the handler process, so a test that patches a tool's collaborators calls
  `mcp.call_tool_in_this_process` (or the function itself) instead.
- **Caller identity is declared.** What a handler needs from the transport is
  computed in the boundary and declared as `caller_context`: ar-manager passes
  `auth.CALLER_CONTEXT`, the scopes and token binding its auth middleware
  derives from the `Authorization` header. Those values travel with each call;
  the header does not.
- **Startup refusal.** Registration and `seal()` raise `ToolRegistrationError`
  and the server exits non-zero when a handler declares `*args`/`**kwargs`, a
  positional-only, unannotated or `Context` parameter; when its parameters and
  its schema differ; when its code names a raw-request channel or a reflective
  route to one; when it reads a name that is neither a parameter nor a defined
  global; when a tool was registered around `SchemaBoundMCP`; or when the
  server's class is a subclass. These checks report mistakes early; isolation,
  not these checks, is what keeps request data from handlers.
- **Sealing is final.** Sealed state lives outside the instance, the tool
  records are frozen, the dispatch attributes cannot be rebound, the tool
  call/list protocol handlers are pinned (a write has no effect, replacing the
  table raises), and a tool function swapped after sealing never runs.
- **Launch gate.** `common/sitecustomize.py` makes any process started with
  `tools/mcp/common` on `PYTHONPATH` refuse to serve a FastMCP server that is
  not a sealed `SchemaBoundMCP`. `.mcp.json` sets that `PYTHONPATH` for every
  server, `McpConfigBuilder` carries a server's `.mcp.json` `env` into the agent
  session's MCP config, and the ar-manager image sets it for its own process.

`ar-secrets` is not migrated yet: it lives under `tools/mcp/secrets/`, a path
the job harness refuses to stage (`**/secrets/**`), and it is provisioned to
agent hosts as a single downloaded `server.py`, so the shared modules would
have to be delivered beside it. `EveryServerIsSchemaBoundTest` fails until it
is.

## The Three Requirements

### Requirement 1: The `@mcp.tool()` Decorator

Every tool function **MUST** be immediately preceded by `@mcp.tool()` on the line directly above
the `def` statement. Without the decorator the function is a plain Python function, not an MCP
tool, and MCP clients cannot see it.

**Correct:**
```python
@mcp.tool()
def github_request_copilot_review(
    pr_number: int = 0,
    workstream_id: str = "",
    branch: str = "",
) -> dict:
    """Request a GitHub Copilot automated code review on a pull request.
    ...
    """
    ...
```

**Wrong (function exists but will be invisible to MCP clients):**
```python
# Missing @mcp.tool() — this is just a plain Python function
def github_request_copilot_review(pr_number: int = 0) -> dict:
    ...
```

### Requirement 2: Parameters in the Function Signature

Every parameter the tool accepts **MUST** be declared in the function signature with a type hint.
The schema is generated from the signature, and `SchemaBoundMCP` refuses to start a server whose
handler takes `**kwargs`/`*args`, leaves a parameter unannotated, or reads a value any other way.
A value a caller sends that the signature does not declare is stripped and reported back in
`ignored_arguments`; it never reaches the handler.

```python
@mcp.tool()
def workstream_register(
    default_branch: str,
    justification: str,           # <-- required (no default), so it comes before defaulted params
    base_branch: str = "master",
    required_labels: str = "",    # <-- declared here, appears in MCP schema
) -> dict:
    ...
```

### Requirement 3: A Complete Docstring

FastMCP uses the docstring for the tool's description in the schema. An absent or malformed
docstring results in no description being shown to the model. Include:

- A one-line summary
- A blank line
- An `Args:` section listing every parameter
- A `Returns:` section

Follow the pattern of `workstream_submit_task` (in
`tools/mcp/manager/workstream_submit_tools.py` — the function grew out of
`server.py` when the manager was split across per-domain `*_tools.py` modules
to keep individual files under the Python line cap; see
[McpToolDiscovery.locateManagerSources](../../flowtree/runtime/src/main/java/io/flowtree/jobs/McpToolDiscovery.java))
exactly.

---

## JSON-object parameters: `phase_configs`, `requiredLabels`, etc.

Several MCP tools (`workstream_submit_task`, `workstream_register`,
`workstream_update_config`, `workspace_update_config`) accept structured
data through string-typed parameters that the tool then parses locally:

- `required_labels: str = ""` — a comma-separated `key:value` CSV.
- `dependent_repos: str = ""` — a comma-separated list of git URLs.
- `default_phase_config: str = ""` — JSON object with optional
  `runner` / `model` / `effort` / `provider` keys. Sets the container's
  default `PhaseConfig` (the `defaultPhaseConfig` of the bundle described
  in `flowtree/docs/architecture/PHASES.md`), applied to every phase that has
  no dedicated `phase_configs` entry. Parsed by
  `_parse_default_phase_config_json`, which checks runners against the known
  set and efforts against `VALID_EFFORT_LEVELS`; `provider` is opaque and
  passed through to the controller unchanged.
  Example: `'{"runner": "opencode", "model": "qwen3-coder:exacto",
  "effort": "medium", "provider": "openrouter"}'`
- `phase_configs: str = ""` — JSON object mapping
  [`Phase`](../../flowtree/agents/src/main/java/io/flowtree/jobs/agent/Phase.java)
  wire names (`"primary"`, `"enforce-changes"`, `"review"`, `"deduplication"`,
  `"organizational-placement"`, `"maven-dependency-protection"`,
  `"post-completion"`, `"commit-message"`, `"git-tampering-restart"`,
  `"push-conflict-resolution"`, `"retrospective"`, `"falsification"`) to
  objects with `runner`, `model`, `effort`, and `provider` keys (all
  optional). Each named phase overrides
  `default_phase_config` field-by-field. Parsed by
  `_parse_phase_configs_json` with the same per-field validation as
  `default_phase_config`. Example:
  `'{"primary": {"runner": "opencode", "model": "claude-sonnet-5",
  "effort": "high", "provider": "anthropic"},
  "deduplication": {"runner": "opencode", "provider": "openrouter"}}'`

### Removed legacy parameters — `model`, `effort`, `default_runner`, `runners`

These four parameters are **no longer accepted** on any of the four tools.
They were job/workstream/workspace-level shortcuts that propagated as
defaults and silently defeated per-phase overrides field-by-field, so they
were a recurring source of surprising behaviour. They are not in any tool's
schema, so like any other undeclared argument a value passed under one of
these names is stripped at the boundary, never reaches a handler, and is
named back to the caller in `ignored_arguments`. This is a deliberate clean
break — there is no silent translation. Migrate
callers as follows:

| Removed parameter | Replacement |
|-------------------|-------------|
| `model="opus"` | `default_phase_config='{"model": "opus"}'` (or per phase via `phase_configs`) |
| `effort="high"` | `default_phase_config='{"effort": "high"}'` |
| `default_runner="claude"` | `default_phase_config='{"runner": "claude"}'` |
| `runners='{"review": "opencode"}'` | `phase_configs='{"review": {"runner": "opencode"}}'` |

Workstream and workspace YAML on disk may still contain the legacy fields
(`model`, `effort`, `defaultRunner`, `runners`). They continue to load and
are auto-migrated into `defaultPhaseConfig` / `phaseConfigs` on the Java side
(an INFO-level deprecation notice is logged on load). The next time the
controller writes that config back, only the new shape is emitted — a
save-then-load cycle migrates the file in place. See
`WorkstreamConfig.migrateLegacyConfigToPhaseConfig`.

When adding a new structured parameter, follow the pattern from
`_parse_phase_configs_json` and `_parse_default_phase_config_json` in
`tools/mcp/manager/phase_config.py`: parse, validate locally (phase keys,
runners against `_KNOWN_RUNNER_NAMES`, efforts against
`VALID_EFFORT_LEVELS`, opaque fields like `model` passed through to the
controller), and return a 400-style `{"ok": False, "error": "..."}`
dict on shape errors so the caller fails fast instead of waiting on a
controller round-trip.

## The Exact Pattern to Follow

Copy the structure of `workstream_submit_task` when adding a new tool:

```python
@mcp.tool()
def your_new_tool(
    required_param: str,
    optional_param: str = "",
    optional_bool: bool = False,
) -> dict:
    """One-line summary of what this tool does.

    More detailed explanation if needed. Describe when to use this
    tool and what it returns.

    Args:
        required_param: Description of this required parameter.
        optional_param: Description of this optional parameter. Defaults
            to empty string meaning X.
        optional_bool: If true, enables Y behaviour. Defaults to False.

    Returns:
        dict with ok=True on success or ok=False with error details.
    """
    _require_scope("write")
    _audit("your_new_tool", required_param=required_param)
    # ... implementation
    return {"ok": True}
```

---

## The Enforcement Test

After adding a new tool, verify it passes:

```bash
cd /path/to/almostrealism-common
mvn test -pl flowtree/runtime -Dtest=McpToolDiscoveryTest
```

The test `managerAllExpectedToolsAreRegisteredInServerPy` checks that every expected tool name
appears in the `@mcp.tool()` registry. When you add a new tool, also add its name to the
`expected` set in that test so future sessions cannot silently drop it.

The test `managerToolParametersAreProperlyDeclaredInSignatures` checks that key parameters for
important tools are declared in the function signature (not hidden in the body).

---

## What to Do When Adding a New Tool

1. Write the function with the `@mcp.tool()` decorator (Requirement 1 above).
2. Declare all parameters in the signature with type hints (Requirement 2 above).
3. Write a complete docstring (Requirement 3 above).
4. Add the tool name to the `expected` set in `McpToolDiscoveryTest.managerAllExpectedToolsAreRegisteredInServerPy`.
5. Add parameter assertions to `McpToolDiscoveryTest.managerToolParametersAreProperlyDeclaredInSignatures` for any parameters that are not obvious (e.g., optional parameters that were historically missed).
6. Add the tool name to the `expected` set in `TestToolRegistration.test_expected_tool_count` in `tools/mcp/manager/test_server.py`.
7. **Update the agent allowlist in `flowtree/runtime/src/main/java/io/flowtree/jobs/McpConfigBuilder.java`.** Every new tool must be classified as either:
   - **Granted to agents:** add the bare tool name to `AR_MANAGER_TOOL_NAMES`. The Claude Code harness will then include `mcp__ar-manager__<name>` in the launched agent's `--allowedTools` list.
   - **Deliberately excluded:** add the tool name to `EXCLUDED_AR_MANAGER_TOOLS` (admin/orchestration tools, shared-state mutations, anything an autonomous coding agent should not invoke).

   The `allowlistCoversEveryArManagerTool` test in `McpConfigBuilderTest` fails when a tool exists in `server.py` but is in neither set, forcing this decision before merge. The historical failure mode was that new tools were registered on the server but never added to the harness allowlist, so the Claude Code subprocess silently blocked them — the test prevents that.
8. Run `mvn test -pl flowtree/runtime -Dtest=McpToolDiscoveryTest,McpConfigBuilderTest` and confirm all tests pass.
9. Run `python -m pytest tools/mcp/manager/test_server.py` and confirm all tests pass.

---

## Security Rules for Workspace Secrets

Two MCP servers expose secret handling and the rules below apply to **both
pairs without exception**:

- **`ar-secrets`** (stdio in the agent container) — `secret_list_names`,
  `secret_render_file`.  This is what coding agents launched by
  `CodingAgentJob` must call; the rendered file lands on the agent's host.
- **`ar-manager`** (HTTP on the controller) —
  `workspace_secret_list_names`, `workspace_secret_render_file`.  These
  exist for admin/Slack flows that run alongside the controller and are
  excluded from the coding-agent allowlist
  (`EXCLUDED_AR_MANAGER_TOOLS` in `McpConfigBuilder.java`).  An agent that
  reaches for the `workspace_secret_*` names will be denied by the harness;
  the fix is to call the `ar-secrets` pair, not to widen the allowlist.

See `tools/mcp/SECRETS.md` for the full topology and tool reference.

These rules exist because a single accidental echo of a secret into an
agent response, a log line, or a PR description permanently compromises
that credential.

### NEVER read the rendered file back into context

After calling `secret_render_file` (or `workspace_secret_render_file` in
admin tooling), the caller MUST NOT:
- Read the rendered file with any tool (`Read`, `Bash cat`, etc.)
- Echo or print its contents in any response
- Pass its path to a tool that returns file contents

The rendered file is an ephemeral on-disk resource for the process that follows.
Treat it as write-only from the caller's perspective.

### NEVER include secret values in commits, logs, or PR descriptions

Secret values must never appear in:
- Commit messages or commit diffs (`git show`, `git diff`)
- PR titles, descriptions, or review comments
- Log output from `Bash`, test runners, or any tool
- Agent responses, reasoning text, or tool call arguments

If you are about to write something that contains a value from a secret payload
— stop.  Replace it with a placeholder like `<REDACTED>` in any context that
persists beyond the current tool call.

### NEVER return payload values from controller helpers

Any Python helper in `ar-secrets` or `ar-manager` that fetches a
`/api/secrets/{name}` response MUST pass the `payload` only into the
template renderer — never into a return value that crosses the MCP channel
back to the caller.

### Audit log expectations

Every render call (`secret_render_file` on `ar-secrets`,
`workspace_secret_render_file` on `ar-manager`) writes a `secret_access`
audit line via `_audit()`.  The audit line MUST include workstream ID,
secret name, and job ID, but MUST NOT include any key/value from the
payload.  Verify this when adding new code paths that touch secret
payloads.

---

## File Length

Python sources are capped at 1600 lines, the same limit Checkstyle applies to
Java. There is no Checkstyle equivalent for Python here, so
`scripts/check-python-file-lengths.sh` enforces it and fails the build.

Files above the cap are listed in that script with the size they had when the
exemption was granted. That size is a ceiling: an exempt file may shrink freely
and may never grow. Adding to one means splitting it first.

This is why the ar-manager tools live in per-domain `*_tools.py` modules beside
`server.py` rather than inside it. That suffix is also what makes a module part
of the tool surface — see the note on `McpToolDiscovery.locateManagerSources`
before adding a new one.

## One Maven Run at a Time Per Project

`ar-test-runner` and `ar-build-validator` both invoke Maven against the same
`target/` directories, and the policy checks walk that tree while they work.
Two runs overlapping is not merely slow, it is wrong: one deletes and rewrites
a directory the other is part-way through reading.

The failure is worse than a crash because it looks like a result. A validation
overlapping a test run exits non-zero with a `NoSuchFileException` under
`target/` and no violations parsed, which reads as "the check failed" when it
means "the check never ran".

`common/build_tree.py` is the shared reading of what each server has recorded:

- `in_flight(project_root)` — the runs still using a project's build tree. A
  run counts while its process is alive, or while its record is inside its own
  timeout (a server holds no process between one check and the next). A record
  left behind by a dead parent ages out, so one crash cannot block everything
  after it.
- `conflict_message(...)` — what `start_test_run` and `start_validation` return
  instead of starting.
- `race_diagnosis(output)` — recognises an overlap that happened anyway, and is
  attached to the affected check as a `note`. Detection can never be complete:
  a plain `mvn` in a shell leaves no record to find.

When adding a server that runs Maven, register its runs directory in
`RUN_DIRECTORIES` and check `in_flight` before starting. Two things worth
knowing before changing `race_diagnosis`: every Maven run mentions `target`
constantly, so the lost-file marker and the path must be on the same line; and
"No source directories found" is **not** a signal — the policy detector logs it
on runs that go on to pass.

## Server Directory Map

Directories are under `tools/mcp/` unless a full path is given.

| Directory | Server name | Tool registration pattern |
|-----------|-------------|---------------------------|
| `manager/` | ar-manager | `@mcp.tool()` on a `SchemaBoundMCP`, in `server.py` and the `*_tools.py` modules beside it |
| `build-validator/` | ar-build-validator | `@mcp.tool()` on a `SchemaBoundMCP` |
| `test-runner/` | ar-test-runner | `@mcp.tool()` on a `SchemaBoundMCP` |
| `jmx/` | ar-jmx | `@mcp.tool()` on a `SchemaBoundMCP` |
| `commit/` | ar-commit | `@mcp.tool()` on a `SchemaBoundMCP` |
| `profile-analyzer/` | ar-profile-analyzer | `@mcp.tool()` on a `SchemaBoundMCP` |
| `transcript-analyzer/` | ar-transcript-analyzer | `@mcp.tool()` on a `SchemaBoundMCP` |
| `../../docs/mcp/` | ar-docs | `@mcp.tool()` on a `SchemaBoundMCP` |
| `secrets/` | ar-secrets | plain FastMCP `@mcp.tool()` (not yet migrated; see above) |

Two directories under `tools/mcp/` are not MCP servers. `memory/` is the ar-memory REST
service: its MCP transport has been removed, and agents reach memory only through ar-manager's
memory tools (via `common/memory_http_client.py`). `common/` is a library of modules the
servers share.

Keep `@mcp.tool()` immediately above the `def` (a `description=` argument must fit on that
line; put long descriptions in a module constant). `McpToolDiscovery.discoverToolNames()` finds
tools by that decorator line. It also recognises a `@server.list_tools()` handler returning
`Tool(name=...)` entries and dynamic registration through `.tool()(fn)` calls, which no server
currently uses.
