# AR MCP Servers

Model Context Protocol (MCP) servers that provide specialized tooling for AI-assisted development. These servers extend Claude Code with project-specific tools for documentation, memory, testing, messaging, and more.

## Architecture: ar-manager as Single Entry Point

ar-manager is the **single centralized MCP tool** for all agent jobs. It provides messaging, memory, GitHub, and workstream tools through one HTTP endpoint with HMAC-based temporary authentication.

```
┌─────────────────────────────────────────────────────────────┐
│                    Agent Contexts                            │
│                                                             │
│  Interactive (this repo)   FlowTree Job    FlowTree Job     │
│  ┌──────────────┐        ┌──────────────┐ ┌──────────────┐  │
│  │ Claude Code  │        │ Claude Code  │ │ Claude Code  │  │
│  │ (local)      │        │ (container)  │ │ (container)  │  │
│  │              │        │ other repo   │ │ this repo    │  │
│  └──────┬───────┘        └──────┬───────┘ └──────┬───────┘  │
│         │ stdio                 │ HTTP+HMAC      │ HTTP+HMAC│
│         ▼                       ▼                ▼          │
│  ┌──────────────────────────────────────────────────────┐   │
│  │                    ar-manager                         │   │
│  │              (port 8010, Docker service)               │   │
│  │                                                       │   │
│  │  Tools: send_message, memory_recall, memory_store,    │   │
│  │         workstream_context, github_pr_find,           │   │
│  │         github_pr_review_comments, github_pr_reply,   │   │
│  │         github_create_pr, workstream_get_status, ...  │   │
│  └───┬──────────────┬──────────────┬─────────────────────┘   │
│      │              │              │                         │
│      ▼              ▼              ▼                         │
│  ┌────────┐   ┌──────────┐   ┌──────────┐                  │
│  │Controller│   │ar-memory │   │GitHub API│                  │
│  │ :7780   │   │  :8020   │   │          │                  │
│  │         │   │          │   │          │                  │
│  │ messages│   │ store    │   │ PRs      │                  │
│  │ notify  │   │ search   │   │ commits  │                  │
│  │ stats   │   │ branch   │   │ workflows│                  │
│  └─────────┘   └──────────┘   └──────────┘                  │
└─────────────────────────────────────────────────────────────┘
```

### Three Contexts, One Tool

| Context | How agent reaches ar-manager | Auth |
|---|---|---|
| Interactive (this repo) | stdio subprocess via `.mcp.json` | None (local process) |
| FlowTree job (this repo) | HTTP to ar-manager service | HMAC temp token |
| FlowTree job (other repo) | HTTP to ar-manager service | HMAC temp token |

### HMAC Temporary Tokens

The controller generates a temporary HMAC token at job submission time:
- Token format: `armt_tmp_{hmac}:{payload}` where payload = `{workstreamId}:{jobId}:{expiry}`
- Both controller and ar-manager share `AR_MANAGER_SHARED_SECRET`
- Tokens are valid for 12 hours and grant `read`, `write`, and `memory` scopes
- The workstream_id and job_id are embedded in the token, so tools like `send_message` and `github_pr_find` automatically resolve context

### Tools Available to Agents

| Tool | Purpose |
|------|---------|
| `send_message` | Send a message (stored in memory, optionally notified via Slack) |
| `memory_recall` | Semantic search across agent memories |
| `memory_store` | Store a new memory entry |
| `workstream_context` | Get memories, commits, and jobs for a workstream branch |
| `github_pr_find` | Find open PR for a branch |
| `github_pr_review_comments` | Get code review comments on a PR |
| `github_pr_conversation` | Get PR conversation (issue comments) |
| `github_pr_reply` | Reply to a review comment |
| `github_pr_comment` | Post a top-level comment on a PR conversation |
| `github_list_open_prs` | List open pull requests |
| `github_pr_labels` | Read a PR's labels, draft status, merge state (merged, merged_at, base_branch) and derived `merge_readiness` by number; read `merge_readiness`, not a `ci:` label alone, to decide whether a PR can merge |
| `github_create_pr` | Create a pull request |
| `github_update_pr` | Change an existing pull request's title and/or description |
| `github_set_pr_state` | Close or reopen a pull request (state only) |
| `github_start_test_run` | Start a branch's CI test run via the controller's GitHub credential |
| `github_rerun_failed_jobs` | Rerun only the failed jobs of an existing workflow run, in place, via the controller's GitHub credential |
| `workstream_get_status` | Get job timing statistics |
| `controller_health` | Check controller liveness |
| `inference_health` | Diagnose the inference backend behind `consult`/`memory_recall` |

**Note:** ar-manager currently calls the GitHub API directly for PR operations. We plan to route these through the controller proxy (like messages) in a future update.

### Project-Local Tools

For agents working on **this repo** (almostrealism/common), additional project-local tools are available via `.mcp.json`:

| MCP Tool | Description |
|---|---|
| ~~ar-consultant~~ | **Retired** — `consult` now lives in ar-manager, which carries the documentation corpus and so works from any repository |
| **ar-build-validator** | Static analysis: checkstyle, code policy, test timeouts, duplicate code, ErrorProne. Validates this repository by default, or any Maven checkout (such as a downstream consumer's sibling checkout) passed as `project` |
| **ar-test-runner** | Async test execution with structured result parsing |
| **ar-commit** | Checked commits: commits the staged change with the message in `commit.txt` once both pass the commit-message rules. The private-product-name check is skipped when the repository being committed is itself a configured private product (its `origin` remote name matches one of `AR_PRIVATE_PRODUCT_NAMES`, or its `owner/name` one of `AR_PRIVATE_REPOSITORIES`, case-insensitively); all other checks still run. A configured private repository is refused wherever its slug or a GitHub URL of it appears |
| **ar-jmx** | JVM memory diagnostics via JDK tools |
| **ar-profile-analyzer** | Profile XML analysis for performance investigation |
| **ar-docs** | Documentation search |

These run locally via stdio and are only available when the project's `.mcp.json` defines them.

#### From a repository built on this one

A repository that depends on this one can run these servers from the framework checkout its
FlowTree jobs clone beside the working directory. That checkout's directory is named
`<owner>-<repo>` (`almostrealism-common`), not what a developer's own clone is usually called,
so declare each source through the variable the job sets to the checkout's path, with the
developer layout as the default:

```json
{
  "mcpServers": {
    "ar-test-runner": {
      "command": "python3",
      "args": ["${AR_DEPENDENT_REPO_ALMOSTREALISM_COMMON:-../common}/tools/mcp/test-runner/server.py"]
    }
  }
}
```

A job sets `AR_DEPENDENT_REPO_<OWNER>_<REPO>` for each dependent repository it prepared (the
checkout's directory name in upper case, other characters replaced by `_`). FlowTree expands the
reference when it builds the session's MCP configuration and tool allowlist, and exports the
variable to the session; outside a job it is unset and the default applies. See
[Servers That Ship in a Dependent Repository](../../flowtree/runtime/docs/configuration.md#servers-that-ship-in-a-dependent-repository).
The test runner and the build validator started this way work on the framework checkout by
default; pass `project` to `start_test_run` or `start_validation` to work on the repository that
declared them.

### Configuration

For FlowTree jobs to have ar-manager access, set these environment variables on the controller and ar-manager Docker services:

| Variable | Where | Purpose |
|---|---|---|
| `AR_MANAGER_URL` | Controller | URL of the ar-manager service (default: `http://ar-manager:8010`) |
| `AR_MANAGER_SHARED_SECRET` | Controller + ar-manager | Shared secret for HMAC token generation. Generate with `openssl rand -base64 32` |

See `flowtree/runtime/src/main/resources/workstreams-example.yaml` for full configuration reference.

## Servers

| Server | Directory | Description |
|--------|-----------|-------------|
| **ar-manager** | [manager/](manager/) | Centralized MCP endpoint for messaging, memory, GitHub, and workstream management |
| **ar-secrets** | [secrets/](secrets/) | Auto-pushed stdio server (delivered by the controller to every agent container) that renders workspace secrets into files on the agent's filesystem (see [SECRETS.md](SECRETS.md)) |
| **ar-memory** | [memory/](memory/) | Centralized HTTP memory service with embedding-based search |
| **ar-build-validator** | [build-validator/](build-validator/) | Static analysis: checkstyle, code policy, test timeouts, duplicate code, ErrorProne. Validates this repository by default, or any Maven checkout (such as a downstream consumer's sibling checkout) passed as `project` |
| **ar-test-runner** | [test-runner/](test-runner/) | Async test execution with structured result parsing |
| **ar-commit** | [commit/](commit/) | Checked commits: refuses author attribution, private links, temporary identifiers and private product names, then commits and deletes `commit.txt`. The private-product-name check is skipped when the repository being committed is itself a configured private product (its `origin` remote name matches one of `AR_PRIVATE_PRODUCT_NAMES`, or its `owner/name` one of `AR_PRIVATE_REPOSITORIES`, case-insensitively); all other checks still run. A configured private repository is refused wherever its slug or a GitHub URL of it appears |
| **ar-jmx** | [jmx/](jmx/) | JVM memory diagnostics via JDK tools (jcmd, jstat, JFR) |
| **ar-profile-analyzer** | [profile-analyzer/](profile-analyzer/) | Profile XML analysis for performance investigation |

### Shared Libraries

| Directory | Description |
|-----------|-------------|
| **common/** | `MemoryHTTPClient`, `InferenceBackend`, `DocsRetriever`, `git_context` — the shared substrate ar-manager is built on |

## Docker Infrastructure

ar-memory, the FlowTree controller, and ar-manager run as Docker services
defined in `flowtree/runtime/controller/docker-compose.yml`:

```bash
# Pre-build the controller JAR (from repo root)
mvn package -pl flowtree/runtime -am -DskipTests
mvn dependency:copy-dependencies -pl flowtree/runtime -DoutputDirectory=flowtree/runtime/target/dependency

# Start all services
docker compose -f flowtree/runtime/controller/docker-compose.yml up -d
```

**Host directories:**
- `/Users/Shared/flowtree/controller/` — `workstreams.yaml`, notification tokens
- `/Users/Shared/flowtree/manager/` — `manager-tokens.json`
- `/Users/Shared/flowtree/memory-data/` — SQLite DB and FAISS indices

See `flowtree/runtime/controller/docker-compose.yml` for full configuration.

## Installation

Install all server dependencies at once:

```bash
pip install -r tools/mcp/requirements.txt
```

Individual servers also have their own `requirements.txt` files.

## Running the Python Tests

The whole suite runs in one command:

```bash
python3 -m pytest tools/mcp -q
```

These directories are not Python packages, so every module here shares one
flat namespace. Two rules keep that workable, both asserted by
`common/test_layout.py`:

- **Test files need distinct basenames.** Two `test_x.py` files in two
  non-package directories claim one module name, and collection of any run
  spanning both aborts with "import file mismatch". Name a server's tests
  after the server (`test_secrets_server.py`, not `test_server.py`).
- **Only ar-manager imports `server` by bare name.** Nine directories define
  a top-level `server.py`; a bare `import server` resolves by `sys.path`
  order, so in a multi-directory run the others would silently exercise the
  wrong module. Load the directory's own `server.py` by explicit path
  instead — `test-runner/server_under_test.py` is the pattern to copy.

## LLM Backend Setup

ar-manager uses a local LLM to synthesize documentation into answers. It is not required to run: without one, documentation search, memory recall and history all keep working, and the tools return their retrieval results marked `degraded: true` instead of failing. Backend health is re-probed rather than fixed at startup, so starting or stopping a model takes effect without restarting the MCP server.

**See [Inference Backends in the ar-manager README](manager/README.md#inference-backends) for backend setup and its environment variables.** The former ar-consultant server has been removed; its answer-quality tools are in [manager/eval/qc/](manager/eval/qc/).

## Server Details

Each server has its own README with tool reference and configuration:

- [ar-manager](manager/README.md) -- authentication, deployment, tool tiers
- [ar-memory](memory/README.md) -- HTTP API reference, Docker deployment, URL normalization
- [ar-test-runner](test-runner/README.md) -- test parameters, depth filtering, result parsing
- [ar-jmx](jmx/README.md) -- JVM attachment, heap analysis, JFR recording workflows
- [ar-profile-analyzer](profile-analyzer/README.md) -- profile XML analysis
