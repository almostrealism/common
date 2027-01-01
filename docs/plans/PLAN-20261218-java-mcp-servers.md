---
status: proposed
created: 2026-12-18
closed:
tracker: [fe95cad1-0a0e-4c19-b8df-3c15cc642333]
---

# Plan: Every MCP Server in Java, on a Framework Where the Schema Is the Only Path

## Summary

The owner has ruled that Python is unsuitable for production software. Every MCP server in
this repository moves to Java. The larger deliverable is a **reusable Java MCP server
framework**, so that building the next MCP server is a small, standard piece of work. The
framework must enforce the owner's rule **by construction**:

> A tool's published input schema is the ONLY path for arguments. Undeclared values cannot
> exist in tool code. Any mismatch fails the build or the start.

The Python attempt to enforce this rule (PR #1386) found 17 bypass routes. Every one exists
because Python offers no boundary that the language itself enforces. The fix was to scan
source and bytecode and to fork a sandbox process. Java does have such a boundary: the
module system (JPMS) with strong encapsulation, plus a static type system and annotation
processing at compile time. The design below rests on those three things and on no scanning
at all.

Shape of the result:

- **`ar-mcp-processor`**, an annotation processor. It derives each tool's JSON schema, its
  argument binder and the server's tool registry from one compile-time model of a typed Java
  `record`. A type the schema cannot express, a duplicate name or a missing description fails
  `javac`.
- **`ar-mcp-framework`**, a named JPMS module. It contains the protocol (JSON-RPC 2.0, MCP
  lifecycle, `tools/list`, `tools/call`), the stdio and streamable-HTTP transports, and
  authentication (the `armt_tmp_` HMAC tokens and the static token file). It exports only an
  API package with annotations, `Caller`, result and failure types, and a launcher entry
  point. The `TemporaryTokens` codec stays unexported: the framework mints ar-manager's
  upstream tokens itself ([Q17](#8-open-questions-for-the-owner)).
  Transport, protocol, binding and auth internals are in non-exported, non-opened packages.
  Tool code cannot name them at compile time and cannot reach them by reflection.
- **`ar-mcp-testing`**, a harness that drives a server through its real transport in a child
  JVM, plus a contract-test runner that runs the same cases against the Python and Java
  implementations.
- **`ar-mcp-manager`** (ar-manager, 74 tools) and **`ar-mcp-devtools`** (the eight local stdio
  servers) are ported tool by tool. Parity is measured by contract tests, then the agent
  configuration is cut over and the Python servers and their requirements are deleted.

Recommendation on PR #1386: **cut it down**. Salvage the small parameter cleanups. Do not
merge the process-isolation and source-scanning machinery: it would be production code that
this plan deletes within months. See [§6](#6-the-interim-python-schema-bound-work-pr-1386).

Rough total effort is about 30 agent-weeks over ten stages, with a critical path of 20 to 24
weeks when the small-server ports run in parallel with ar-manager. Three of them (framework,
transports, tooling) produce the reusable deliverable before any server is ported.

---

## 1. Current state (researched from the code)

### 1.1 Inventory of MCP servers

Two components that look like MCP servers are not: **ar-memory** (`tools/mcp/memory`) and
**ar-tracker** (`tools/tracker`) are plain REST services. ar-memory's `server.py` header says
its MCP transport "has been removed". Agents reach both only through ar-manager. They are out
of scope here; see [Q6](#8-open-questions-for-the-owner).

| Server | Source | Tools | Transport | Auth | Outbound dependencies | Deployment | Tests |
|---|---|---|---|---|---|---|---|
| **ar-manager** | `tools/mcp/manager` (~21k LOC) | **74** (51 granted to agents, 23 excluded) | Streamable HTTP only, stateless (`stateless_http=True`), path `/`, port 8010. stdio is refused (`startup.py`). | `armt_tmp_` HMAC tokens, static token file, OAuth 2.1 (`oauth.py`, 870 lines) for remote connector clients | FlowTree controller REST (`controller_client.py`), including GitHub via `/api/github/proxy` (the manager holds no GitHub token); ar-tracker `:8030` (`tracker_client.py`); ar-memory `:8020` (`common/memory_http_client.py`); inference (`common/inference.py`: llama.cpp, Ollama, MLX, OpenRouter); docs corpus, snapshot index and concept map for `consult` | `tools/mcp/manager/Dockerfile` (python:3.11-slim, docs corpus baked in at build), compose service in `flowtree/runtime/controller/docker-compose.yml` on the controller host, public over Tailscale Funnel; launchd plist and `start.sh` for a bare checkout | ~1,848 test functions (~26.6k LOC). Almost all call tool functions in-process with mocks. `tests/test_send_message_transport.py` runs real uvicorn with minted tokens. |
| **ar-secrets** | `tools/mcp/secrets/server.py` (310 LOC) | 2: `secret_list_names`, `secret_render_file` | stdio | Reads `AR_MANAGER_TOKEN` and `AR_WORKSTREAM_ID` from the environment, decodes the token and checks that its workstream matches; forwards it as a bearer to the controller | Controller `GET /api/secrets...`; writes files on the agent host | Mandatory built-in **pushed tool**: the controller serves it at `/api/tools/ar-secrets` and `ManagedToolsDownloader` downloads the single file to `~/.flowtree/tools/mcp/ar-secrets/server.py` | `test_secrets_server.py`, 15 tests, mocked `urlopen` |
| **ar-test-runner** | `tools/mcp/test-runner` (~3.5k LOC) | 7 | stdio (low-level `Server`) | none | `mvn` subprocesses, detached watcher process, surefire XML, `runs/` directory | Project `.mcp.json` entry (`python3 tools/mcp/test-runner/server.py`) | ~203 tests, handler called directly |
| **ar-build-validator** | `tools/mcp/build-validator` (1.3k LOC) | 6 | stdio (low-level `Server`) | none | `mvn` checkstyle, ErrorProne, CodePolicy; `runs/` | `.mcp.json` | 13 tests |
| **ar-commit** | `tools/mcp/commit` (582 LOC) | 2: `check_commit`, `commit` | stdio | none (config from `AR_PRIVATE_PRODUCT_NAMES`, `AR_PLAN_DIRECTORIES`) | `git`; imports `.claude/hooks/lib/inline_comment_check.py`, `private_url_check.py`, `scripts/check-temporary-identifiers.py` | `.mcp.json` | 45 tests against real temporary git repos |
| **ar-jmx** | `tools/mcp/jmx` (1.7k LOC) | 14 | stdio | none | `jcmd`, `jstat`, `jfr`, `java ... HeapAnalyzer` subprocesses; reads test-runner run metadata | `.mcp.json` | 16 tests |
| **ar-profile-analyzer** | `tools/mcp/profile-analyzer` (292 LOC live, 492 dead) | 9 | stdio | none | `mvn exec:java ... ProfileAnalyzerCLI` per call | `.mcp.json` | none |
| **ar-transcript-analyzer** | `tools/mcp/transcript-analyzer` (842 LOC) | 9 | stdio | none | reads opencode JSONL transcripts | **not registered anywhere** | 19 parser tests |
| **ar-docs** | `docs/mcp/server.py` (710 LOC) | 7 | stdio (low-level `Server`) | none | filesystem (its search logic is duplicated in `tools/mcp/common/docs_retriever.py`) | `.mcp.json` | 4 tests |

Total: **9 MCP servers and 130 tools**. ar-manager has 74 of them.

Shared Python library: `tools/mcp/common` (~9k LOC, ~515 tests). Some of its modules are used
outside the MCP servers: `plan_front_matter.py` by `tools/ci/sweep-plans.py`;
`concept_graph.py`, `visualise_schema.py` and `snapshot_index.py` by `scripts/`. Those
modules do not leave when the servers do; see [§5.6](#56-retiring-the-python-servers).

### 1.2 How agents reach the servers today

- **`McpConfigBuilder`** (`flowtree/runtime/.../jobs/McpConfigBuilder.java`) writes the agent's
  MCP config:
  - an HTTP entry for ar-manager with `Authorization: Bearer armt_tmp_...`;
  - stdio entries for pushed tools (`pythonCommand ~/.flowtree/tools/mcp/{name}/server.py`);
  - stdio entries discovered from the project `.mcp.json`. The first `args` entry is the
    Python file, entries are filtered by `enabledMcpjsonServers`, and ar-manager is always
    skipped.
- **The tool allowlist** is a set of Java constants in `McpConfigBuilder`:
  - `AR_MANAGER_TOOL_NAMES` (51), `EXCLUDED_AR_MANAGER_TOOLS` (23) and
    `DISPATCH_AR_MANAGER_TOOLS` (2).
  - `McpToolClassificationParityTest` keeps them equal to `GRANTED_TOOLS`, `EXCLUDED_TOOLS`
    and `DISPATCH_TOOLS` in `tools/mcp/manager/tool_capabilities.py`.
  - `McpConfigBuilderTest.allowlistCoversEveryArManagerTool` cross-checks them against the
    Python sources.
  - Tool names of project and pushed servers come from **regex-parsing Python source**
    (`McpToolDiscovery`).
- **Hard-coded tool names in prompts**: `InstructionPromptBuilder`, `DeduplicationRule` and
  `ReviewRule` (the last matches the stream marker `mcp__ar-manager__memory_store`). Tool
  names are therefore a compatibility surface.

### 1.3 Authentication today

- **Token format.** `armt_tmp_{b64url(HMAC-SHA256(payload))}:{b64url(payload)}`, with payload
  `{workstreamId}:{jobId}:{expiryEpochSeconds}`, base64url without padding. Job tokens
  minted by the controller have a 12-hour TTL.
- **Minting** is done by `SecretsRequestHandler.generateTemporaryToken`, called from
  `FlowTreeApiEndpoint.handleSubmit`, `SlackListener` and `CompletionListenerFanout`.
  ar-manager mints too: `auth.py::_mint_temp_token(workstream_id, job_id="ar-manager",
  ttl_seconds=60)`, called with only a workstream id by `workspace_secret_list_names` and
  `workspace_secret_render_file` in `workspace_tools.py`, so those tokens name the job
  `ar-manager` and live 60 seconds.
- **Shared secret.** `AR_MANAGER_SHARED_SECRET_FILE`, then `AR_MANAGER_SHARED_SECRET`, on both
  sides.
- **Verification in ar-manager.** `auth.py::_validate_temp_token` gives every temp token
  fixed scopes `read, write, submit, github, memory-read, memory-write` and the label
  `tmp:{ws}/{job}`.
  - Static tokens come from `AR_MANAGER_TOKENS` or the token file
    (`{"tokens":[{value,scopes,label,workspaceScopes}]}`), compared in constant time.
  - Workspace scope is resolved from the workstream via `workspace_map`.
- **How tools learn the workstream and job.** `_decode_current_request_token_full` calls
  `mcp.get_context().request_context.request` and **re-reads the `Authorization` header inside
  tool code**, falling back to ContextVars and thread-locals. That is bypass route 5
  (production example: the deferred `mcp.get_context()` call in `auth.py`).
- **On the Java side**, `SecretsRequestHandler.extractWorkstreamIdFromTempToken` verifies the
  same format but never extracts the job id. `isAdminToken` compares the bearer to the raw
  shared secret.

### 1.4 The existing Java side

| Need | What exists | Reuse? |
|---|---|---|
| HTTP serving | The controller uses **NanoHTTPD** (`FlowTreeApiEndpoint`, 1576 of 1600 allowed lines, hand-routed). Tomcat 9 (`javax.servlet`), Jetty 9 and Netty are declared but barely or never used. Tests already use **JDK `com.sun.net.httpserver.HttpServer`** for fake upstreams. | Use the JDK server (module `jdk.httpserver`): no dependency, fully supported, sufficient for this load (ar-manager is rate-limited to 60 req/min per caller). Do not build on NanoHTTPD, which is unmaintained. |
| JSON | Jackson (databind and YAML), its version managed in the root pom. `JsonFieldExtractor` in `flowtree/base`. | The framework uses **jackson-core streaming only**, so no reflective databind touches framework types. Servers may use databind for their own upstream DTOs. |
| HTTP clients | `java.net.http.HttpClient` in `TrackerService`, `OpenRouterPricing` and `OpencodeRunner`. `HttpURLConnection` elsewhere. | `java.net.http.HttpClient` for every upstream client. |
| Auth | Minting and verification in `SecretsRequestHandler`. | Move the codec into the framework (`TemporaryTokens`) and have the controller delegate to it. One implementation, with golden vectors shared with Python during the transition. |
| Controller client | None general. `ControllerGitHubProxy` and `ConversationCatchUp` cover single endpoints. | Write typed clients in `ar-mcp-manager`. |
| Test harnesses | `FlowTreeApiSubmitTestBase` (endpoint on an ephemeral port), `SecretsEndpointTest` (token template), JDK `HttpServer` fakes in `GitHubProxyHandlerTest` and `TaskCloseOutReconcilerTest`. | Use this pattern for the fake upstream in `ar-mcp-testing`. |
| Build | `release 17`; ErrorProne is the only annotation processor; **no `module-info.java` anywhere**; JUnit 4. | The MCP modules are the first JPMS modules in the repository (see [§3.1](#31-modules)). |

**Host processes.** No MCP server should be hosted inside an existing Java process:

- **Not in the controller.**
  - ar-manager is reachable from the public internet through Tailscale Funnel; the controller
    is not. Merging them widens the controller's exposure.
  - A controller restart would cut every agent's tool access mid-job.
  - `FlowTreeApiEndpoint` has no room left.
  - The controller classpath (AWS SDK, Slack, Netty, Tomcat, Jython) is the opposite of the
    minimal module graph the encapsulation guarantee needs ([§2.5](#25-reflection-native-code-and-the-jvm)).
- **Not in the worker JVM.** The stdio servers run per agent session and must be separate
  processes anyway; a worker-hosted server would also touch worker pickup, which is frozen.

ar-manager stays its own container, calling the controller over HTTP as today. The stdio
servers stay child processes of the agent.

### 1.5 The Java MCP ecosystem: official SDK versus our own protocol layer

**Caveat:** web access was denied in this session, so the SDK facts below come from knowledge
current to mid-2026. [Stage 0](#stage-0--decisions-and-feasibility-spike) re-verifies each one
before the decision is final.

The official SDK is `io.modelcontextprotocol.sdk:mcp`, originally contributed from Spring AI.

| Criterion | Official SDK | Own implementation in `ar-mcp-framework` |
|---|---|---|
| Protocol versions | Tracks the specification (2024-11-05, 2025-03-26, 2025-06-18, and newer as released) with version negotiation. | We implement only what we serve: version negotiation over a fixed supported list (2025-06-18 and 2025-03-26 at minimum, plus the newest the clients we use send, confirmed in Stage 0). |
| Streamable HTTP | Server transport on the **Jakarta Servlet** API (needs Jetty 12 or Tomcat 10+; the repo has only `javax.servlet` Tomcat 9 / Jetty 9), plus SSE and stateless variants; Spring WebFlux/WebMVC variants live with Spring. | Stateless streamable HTTP on `com.sun.net.httpserver`: `POST` returns `application/json`, notifications get `202`, `GET` gets `405`, `MCP-Protocol-Version` is validated. This is the mode ar-manager already runs in (`stateless_http=True`). |
| stdio | Yes. | Yes: newline-delimited JSON-RPC on stdin/stdout, logs to stderr only. |
| Runtime dependencies | Project Reactor throughout (sync API wraps async), Jackson through its own mapper abstraction, servlet API. | jackson-core only. |
| Maturity | Widely used, moved quickly through 0.x with breaking API changes. | Our code. The protocol surface for a tools-only server is small: `initialize`, `notifications/initialized`, `ping`, `tools/list`, `tools/call`, `notifications/cancelled`, and errors for everything else. |
| **Control over argument binding** | **Inadequate for the rule.** A tool handler is a function of `(exchange, CallToolRequest)`. `CallToolRequest.arguments()` is a `Map<String,Object>` with every undeclared value in it, and the exchange exposes the session and the transport context (headers). The input schema is a separately supplied JSON value, so drift is possible by construction. Annotation-driven tool declaration in the Spring ecosystem builds schemas by runtime reflection. | Complete. The only thing tool code ever receives is an instance of its declared record, built by a binder generated from the same model as the published schema. |

**Decision recommended: implement the protocol ourselves and use the official SDK only as a
test-scope interoperability client.**

- The SDK's core abstraction hands raw arguments and the transport to handlers. Wrapping it
  would leave those objects alive in the same module graph as tool code, which is the
  situation the Python work spent 12 commits trying to contain.
- Its servlet and Reactor dependencies would make the minimal, fully modular runtime in
  [§2.5](#25-reflection-native-code-and-the-jvm) much harder.
- As a test client, the SDK is the independent implementation that proves our server
  interoperates (`SdkInteroperabilityTest` in `ar-mcp-testing`,
  [Stage 3](#stage-3--developer-tooling-harness-docs-registration-bypass-suite)). The Python
  SDK client serves the same purpose for the contract runner.

---

## 2. The framework: the rule holds by construction

### 2.1 Declaring a tool

Each tool is declared **once**, as a record for its arguments plus a handler:

```java
/** Sends a message to the workstream's conversation. */
@McpTool(name = "send_message", grant = Grant.AGENT, scopes = Scope.WRITE)
public record SendMessage(
        @Describe("The message text to send.") @MaxLength(20000) String text,
        @Describe("Workstream; defaults to the caller's job binding.") Optional<WorkstreamId> workstreamId,
        @Describe("Activity tag for the message.") @Default("") String activity)
        implements ToolArguments<SendMessage.Result> {

    /** Result of {@link SendMessage}. */
    public record Result(boolean ok, long seq, boolean duplicate) { }
}

/** Handler; the framework passes only the bound record and the caller. */
final class SendMessageTool implements ToolHandler<SendMessage, SendMessage.Result> {
    @Override
    public SendMessage.Result call(SendMessage arguments, Caller caller) throws ToolFailure { ... }
}
```

**Rules the processor enforces (each violation is a `javac` error):**

- Argument types come from a closed set:
  - `String`, `boolean`, `int`, `long`, `double` and their boxes, and enums;
  - `Optional<T>`, `List<T>`, `Set<T>`;
  - nested records that are themselves `@McpArguments`;
  - typed string wrappers that implement `StringValue` (such as `WorkstreamId`).
- `Map<String, T>` is allowed only when the field is annotated `@OpenKeys`, which publishes
  `additionalProperties: {schema of T}`. Openness is therefore declared in the schema, never
  silent.
- **`Object`, `JsonNode`, `Map<String,Object>`, arrays of `Object`, raw types, wildcards and
  type variables are refused.** These are the types through which an undeclared value could
  travel.
- Every component and every tool needs a non-empty `@Describe` (published as `description`).
- Tool names must match `^[a-z_][a-z0-9_]*$` and be unique per server. JSON property names are
  derived by one fixed rule (camelCase to snake_case). A collision after conversion is an
  error, and there is no per-field rename annotation, so the Python `Field(alias=)` drift class
  does not exist.
- `@Default` values must parse as the component type. Constraints (`@MaxLength`, `@Min`,
  `@Max`, `@Pattern`) must apply to their type. Each one is published in the schema **and**
  enforced by the generated binder from the same model.
- A handler must implement `ToolHandler<A, R>` for an `A` annotated `@McpTool`. Every
  `@McpTool` needs exactly one handler, and every handler a declared tool.
- The `Caller` is a handler parameter, never a record component. It does not appear in the
  schema and cannot be supplied by a client.

**What the processor generates, per tool and from one in-memory model:**

- the input schema and output schema (JSON Schema 2020-12, as MCP requires);
- an `ArgumentShape`, a pure data descriptor of names, types, constraints and defaults that
  the framework's binder interprets;
- a factory `SendMessage create(BoundValues)` that calls the canonical constructor.

**Per server, it also generates:**

- a `GeneratedToolRegistry` (an immutable list, registered as the module's single `provides`
  service for `McpServerDefinition`);
- `META-INF/ar-mcp/<server>.tools.json`, the manifest of names, grants, scopes and schemas;
- `<server>.md`, the documentation page ([§3.3](#33-generated-documentation)).

Because schema, binder and documentation come from one model in one compiler pass, there is
nothing to compare at runtime, and **a mismatch between them is not expressible**. The
remaining mismatch (a jar built by one processor version run with another framework version)
is caught **at start**: the registry carries the processor's model version, and the framework
refuses a registry it did not expect.

### 2.2 Binding: unknown fields are rejected, never stripped

The framework's binder (an internal package) parses `params.arguments` with the jackson-core
streaming parser, driven by the `ArgumentShape`.

- **Declared properties** are read into framework-internal `BoundValues` and validated against
  the constraints.
- **Undeclared properties** are passed over with `skipChildren()`. They are never decoded
  into a `String`, never put in a collection, and never become a Java value. Their **names**
  only are collected.
- **If any undeclared name was seen, the call is rejected** with JSON-RPC error `-32602
  Invalid params` and the message `unknown argument(s): x, y` (names only, sorted, never
  values). No handler runs.
- A type mismatch, a constraint violation, a missing required argument or a duplicate key is
  rejected the same way.

**Why reject rather than strip and report (the Python branch strips and reports):**

1. **Stripping changes the meaning of a call silently.** A client that misspells a safety
   argument (`dry_ru` for `dry_run`, `queue_behind_inflight` with a typo) would have its call
   executed as if the argument were absent: a destructive action proceeds, and the report
   arrives after the damage. Rejection fails before any side effect.
2. **A rejected call costs the model one retry against the published schema.** It learns the
   schema; a stripped call teaches it nothing.
3. **The MCP specification expects servers to validate tool input against `inputSchema`.**
   Our schemas publish `additionalProperties: false`, and rejection is what that statement
   means.
4. **Rejection keeps the guarantee simple.** No code path, not even an error-reporting path,
   ever handles an undeclared value. The ignored-arguments notice in the Python design needed
   its own merge logic for dict results, text results and error results.

**Compatibility cost.** Today's Python servers (FastMCP's pydantic argument models) silently
ignore unknown keys. Any agent prompt or script that sends extra keys will start getting
errors. The contract suite records each such case ([§5.2](#52-behavioural-parity-contract-tests-against-both-implementations)),
and the cut-over notes list them. This is an owner decision ([Q1](#8-open-questions-for-the-owner)).

The raw request bytes are read into a framework-owned `byte[]`. After binding, that array is
overwritten with zeros and Jackson's buffer recycling is disabled for the framework's parser
factory, so the raw text does not outlive the call in a reachable buffer. That matters only
for the residual in [§2.5](#25-reflection-native-code-and-the-jvm).

### 2.3 Tool code cannot reach the request, the headers or the transport

The framework is the named module `org.almostrealism.mcp`:

```java
module org.almostrealism.mcp {
    requires com.fasterxml.jackson.core;      // not transitive
    requires jdk.httpserver;                  // not transitive
    requires java.net.http;                   // not transitive: UpstreamClient's implementation only

    exports org.almostrealism.mcp.api;        // annotations, ToolArguments, ToolHandler,
                                              // Caller, ForwardingCredential, UpstreamClient,
                                              // WorkstreamCredentials, UpstreamCredential,
                                              // ToolFailure, StringValue, results
    exports org.almostrealism.mcp.launch;     // McpServerDefinition (SPI), Launcher.main

    // Not exported: org.almostrealism.mcp.tokens (TemporaryTokens, §5.3); see the note below

    uses org.almostrealism.mcp.launch.McpServerDefinition;
    // No `opens`. Internal packages: .protocol, .transport.stdio, .transport.http,
    // .binding, .auth.internal, .dispatch, .verify
}
```

Consequences:

- **At compile time**, a server module that tries to name
  `org.almostrealism.mcp.transport.http.HttpExchangeAdapter` (or any internal type) fails:
  the package is not exported.
- **At run time**, core reflection and `MethodHandles` can load such a class by name but
  cannot invoke or access its members. `setAccessible(true)` throws
  `InaccessibleObjectException` because the package is not open to the caller. Only the
  framework module itself can open its packages (`Module.addOpens` is caller-sensitive), and
  it never does.
- **The exported API contains no type that carries a header, a session, a request id, raw
  arguments or a transport handle.** `ApiSurfaceTest` compiles the exported API's public
  signatures into a pinned list, so adding such a type is a reviewed change and not an
  accident.
- **There is no ambient request state.** No `ThreadLocal`, `ScopedValue` or static holds the
  current request. The handler is invoked with exactly `(A arguments, Caller caller)`.

**Where `TemporaryTokens` lives.** §5.3 makes `TemporaryTokens` the one token codec, used by
the controller and ar-manager. It lives in its own package, `org.almostrealism.mcp.tokens`,
which the block above does not export to server modules:

- The controller (`flowtree/runtime`) runs on the class path. There the framework jar is part
  of the unnamed module and its `module-info` is ignored, so the controller needs no export.
  It can see the internal packages too, which costs nothing because the controller never
  hosts tool code.
- ar-manager is a named module on the module path, and its tools mint workstream-scoped tokens
  today (§1.3, the `workspace_secret_*` tools). Following the recommendation of
  [Q17](#8-open-questions-for-the-owner), the framework mints them instead, using the shared
  secret from the server's `AuthConfiguration`. Tool code never holds the secret or a token
  string. Concretely:
  - **The type.** `WorkstreamCredentials`, an exported interface in
    `org.almostrealism.mcp.api` with one method,
    `ForwardingCredential forWorkstream(WorkstreamId workstreamId)`. The job id
    (`ar-manager`) and the TTL (60 seconds) are fixed by the framework, matching
    `_mint_temp_token` today (§1.3); neither is a parameter. The only implementation is
    internal (`.auth.internal`), so tool code cannot construct one. `ApiSurfaceTest` pins the
    interface and its single signature.
  - **How a tool asks for it.** `@McpTool` gains an attribute,
    `credentials = UpstreamCredential.WORKSTREAM` (default `NONE`; `UpstreamCredential` an
    exported enum). `Caller` gains a component `Optional<WorkstreamCredentials>
    workstreamCredentials`, which the dispatcher fills only for a tool that declares
    `WORKSTREAM`. This keeps the handler signature at exactly `(A arguments, Caller caller)`,
    the same route `Caller.bearer()` already uses for stdio, rather than adding a third
    parameter or constructor injection. The attribute is published in the manifest and the
    generated docs page ([§3.3](#33-generated-documentation)), so a reviewer sees which tools
    can mint.
  - **Launch-time failure.** The launcher refuses to start a server whose registry contains a
    `WORKSTREAM` tool when its `AuthConfiguration` has no shared secret, naming the tools.
    Today the Python tools return `"Shared secret not configured on ar-manager"` per call
    instead; that is a deliberate behavioural difference for the contract suite (§5.2) to
    record.
  - **What it does not restrict.** The framework mints for whatever workstream the tool passes.
    Whether the caller may act on that workstream stays server logic, as it is today
    (`_require_workstream_in_scope` in both `workspace_secret_*` tools, before minting); see
    the scope-check paragraph below.

If the owner answers Q17 the other way, the smallest change is a qualified export,
`exports org.almostrealism.mcp.tokens to org.almostrealism.mcp.manager;`, with the shared
secret passed to ar-manager as launch configuration. An unqualified export would hand the
codec, and with it the means to mint a token for any workstream and job, to every server
module, and is not proposed.

**Caller identity** is computed at the boundary by the framework's own authenticator and
passed as a typed value:

```java
public record Caller(
        Optional<JobBinding> job,           // workstreamId + jobId, from a verified armt_tmp_ token
        Set<Scope> scopes,
        String label,                       // "tmp:{ws}/{job}" or the static token's label
        Set<String> workspaceScopes,        // empty = unscoped
        Verification verification,         // VERIFIED (HTTP, HMAC checked) or ASSERTED (stdio, see below)
        Optional<ForwardingCredential> bearer,      // stdio only; empty for every HTTP caller
        Optional<WorkstreamCredentials> workstreamCredentials) { }  // only for credentials = WORKSTREAM
```

`ForwardingCredential` is an exported final class with no public constructor and no
accessor, `toString` or `equals` that reveals its value. The only exported method that
accepts it is the framework's upstream client, `UpstreamClient` (a thin exported wrapper over
`java.net.http.HttpClient`, so the module also `requires java.net.http`), which writes it into
an `Authorization` header that tool code never sees. `ApiSurfaceTest` pins both types, so a
value accessor cannot be added without a reviewed change.

**`UpstreamClient`'s exported signatures use only `java.base` and framework types**, never
`java.net.http` types, which is why `requires java.net.http` above is not `transitive`:

- A request is a framework record, `UpstreamRequest(String upstream, HttpMethod method,
  String path, Map<String, List<String>> query, Optional<byte[]> body, String contentType)`
  (`HttpMethod` an exported enum). `upstream` names a base URL from the server's launch
  configuration (for ar-secrets, the controller URL), and `path` is resolved against it, so
  a tool cannot direct a credential at a host the launcher did not configure.
- The client exposes `UpstreamResponse send(UpstreamRequest request, Optional<ForwardingCredential> credential)`.
  `UpstreamResponse` is a record of status, content type and body bytes, with no request or
  response headers.
- There is no header parameter and no `HttpRequest.Builder` anywhere in the API. Exposing
  `HttpRequest.Builder` would force `requires transitive java.net.http` and would let tool code
  set its own `Authorization` header, which defeats the opaque credential. Redirects are not
  followed (`HttpClient.Redirect.NEVER`), so the credential cannot be carried to another host.
- `ApiSurfaceTest` asserts that no exported signature names a `java.net.http` type. A server
  module that wants a general HTTP client for credentials it holds itself (ar-manager's
  typed upstream clients, §1.4) declares its own `requires java.net.http`; that client cannot
  obtain a `ForwardingCredential`'s value, so the guarantee does not depend on it.
- `UpstreamClient` does not make the hop confidential. ar-secrets reaches the controller at
  whatever `AR_CONTROLLER_URL` names, plain `http://` in the default deployment.
  `PLAN-20261205-post-quantum-cryptography.md` (item 3a) records that plain-HTTP hop as a
  deployment issue. The Java port neither fixes nor worsens it: `UpstreamClient` accepts an
  `https://` upstream exactly as the Python `urllib` client does.

Whether `UpstreamClient` is also the only HTTP client ar-manager uses for its own
launch-configured credentials, or whether server modules may build `java.net.http` clients
directly, is open: see [Q16](#8-open-questions-for-the-owner).

Authentication is **not pluggable server code**. The framework implements the project's two
schemes itself (the `armt_tmp_` HMAC tokens and the static token file), configured per server
by a typed `AuthConfiguration` at launch. No server module contains code that receives
headers, so no server can leak them. A future scheme is added to the framework, where every
server gets it and the boundary stays in one place.

For **stdio servers**, there are no headers. ar-secrets today takes the job token from the
environment variable `AR_MANAGER_TOKEN`. The stdio transport reads it once at start, decodes
it (the agent host does not hold the shared secret, so it cannot be verified there), and
supplies it as a `Caller` with `verification = ASSERTED`. The controller still verifies the
token when the tool forwards it. The tool receives the forwarding credential as the opaque
`Caller.bearer()` handle described above, which only `UpstreamClient` accepts.

**HTTP callers get no forwarding handle**: `bearer()` is empty whenever `verification` is
`VERIFIED`. ar-manager does not forward the caller's token to the controller today, and the
Java port keeps it that way. It authenticates upstream with credentials it holds itself:
where a controller endpoint needs a workstream-scoped `armt_tmp_` token, a short-lived one is
minted with the shared secret (as `server._mint_temp_token` does today, in
`workspace_secret_list_names` and `workspace_secret_render_file`). In the Java port the
framework mints it through `TemporaryTokens` and hands the tool a `ForwardingCredential`
(see "Where `TemporaryTokens` lives" above). Forwarding a verified caller's bearer would let
tool code replay a client credential against a service the caller never addressed, so the
framework offers no way to do it. A server's own upstream credentials (the shared secret, the
tracker token) are launch configuration, never request data.

**Scope checks** are declarative (`@McpTool(scopes = ...)`) and enforced by the dispatcher
before the handler runs. That replaces the 70 `_require_scope` calls in the manager's
non-test sources, any of which could be forgotten. Workspace, org and repository scoping
(`workspace_map.py`) needs controller lookups, so it stays server logic. It is a function of
`Caller` and the declared arguments, never of the request.

### 2.4 No kill switches, exemption lists or escape hatches

- **No configuration property, environment variable or system property** weakens binding,
  rejection or the encapsulation checks. `ConfigurationSurfaceTest` asserts that the
  framework's typed configuration records have no such field.
- **No "retired arguments", raw-arguments accessor, pre-dispatch hook, interceptor or
  listener** is exposed. A removed parameter is simply undeclared, and calls carrying it are
  rejected like any other unknown argument.
- **No per-server or per-tool opt-out** from the processor's rules. A tool that "needs" an
  arbitrary JSON blob gets a typed record or an `@OpenKeys Map<String, T>` with a published
  schema.
- **The dispatch table is built once** from the generated registry into an immutable
  structure inside a non-exported package. There is no runtime registration API, so there is
  nothing to replace after a "seal".

### 2.5 Reflection, native code and the JVM

JPMS encapsulation holds only if the framework runs as a **named module on the module path**,
the JVM has not been told to open it, and the tool module cannot step outside the Java
language. The framework establishes this at start, before reading any request, by checking
the **effective state of the JVM** rather than scanning code:

1. `Launcher.class.getModule().isNamed()`, and the server module is named. On the class path
   everything would be one open unnamed module, so a class-path launch refuses to start.
2. For every module in the boot layer other than the framework itself (a module always has
   access to its own packages, so `isOpen(pkg, framework)` is trivially true) and every
   internal framework package: `!framework.isOpen(pkg, m) && !framework.isExported(pkg, m)`.
   This catches `--add-opens` and `--add-exports` from the command line, from
   `JDK_JAVA_OPTIONS` or from a jar manifest, because it checks the outcome and not the
   means.
3. **Forbidden capability modules are absent** from the boot layer: `java.instrument`,
   `jdk.attach`, `jdk.unsupported` (`sun.misc.Unsafe`), `java.management`, `jdk.management`,
   `jdk.jdi`, `jdk.jdwp.agent`, `jdk.hotspot.agent`, `jdk.jcmd`. The launcher starts the JVM
   with `--limit-modules` set to the server's own module graph, and the deployed ar-manager
   image is a **jlink** runtime that does not contain these modules at all. Without
   `java.management`, nothing in-process can take a heap dump; without `jdk.unsupported` and
   `java.instrument`, there is no `Unsafe` and no agent API.
4. **No agents or debuggers**: `ProcessHandle.current().info().arguments()` (in `java.base`)
   contains no `-javaagent`, `-agentlib`, `-agentpath` or `-Xdebug`, and the launcher passes
   `-XX:+DisableAttachMechanism`, so a subprocess spawned by a tool cannot attach back to the
   server JVM. The flag's presence in the arguments is verified. `arguments()` returns an
   `Optional`, empty when the platform cannot report the command line; the check fails
   closed, so an empty result refuses start rather than passing it. Stage 0 confirms that
   it is populated for the process's own JVM on Linux and macOS.
5. **No environment-injected JVM options** (proposed; [Q15](#8-open-questions-for-the-owner)
   decides it). Item 4 alone has a gap: `ProcessHandle.Info.arguments()` reports the
   process's own argv. Options injected through `JAVA_TOOL_OPTIONS` (read by the JVM itself),
   `JDK_JAVA_OPTIONS` (expanded inside the `java` launcher) or the legacy `_JAVA_OPTIONS` do
   not appear there, so an `-agentpath:` native JVMTI agent supplied that way passes item 4.
   Item 3 does not cover it either, because a native agent needs no Java module. The start
   check therefore refuses to start when any of those three variables is set in the server's
   environment (`System.getenv` is in `java.base`), and `tools/bin/ar-mcp` unsets them before
   `exec`. Stage 0 confirms, on the JDKs the agent hosts actually run, that none of these
   variables' options become visible through `arguments()`.

This is a fixed list of JDK capabilities, the same for every server, with no exemption. A
server that would need one of them (ar-jmx attaching to *other* JVMs) gets it the way the
Python server does: by running `jcmd` and `jstat` as subprocesses against the target JVM.

**Residual risks, stated plainly:**

- **JNI on JDK 17.** `System.loadLibrary` is in `java.base`, so a tool module that ships a
  native library could read process memory. On **JDK 24 and later** the launcher adds
  `--illegal-native-access=deny` with no `--enable-native-access` grant, which closes this,
  and the start check verifies the option. Closing this residual therefore depends on the
  *runtime* JDK, not on the bytecode level. The plan that moves the runtime is
  `PLAN-20261123-jdk-25-native-access.md` (status `in-progress`; it moves CI runners and
  agents to JDK 25 while the bytecode stays at 17). `PLAN-20261121-java-25-upgrade.md` is the
  wider survey it narrows. Until the runtime move lands, the residual is reduced (a tool
  author would have to write and ship C), not eliminated. Three details follow from that:
  - `--illegal-native-access` does not exist on JDK 17 or 21, and an unrecognised option
    aborts JVM start, so the launcher must pass it only when the runtime is 24 or later.
  - The stdio servers run on whatever JDK the agent host has. Hosts are mixed today (the
    jdk-25 plan records Oracle JDK 21 on one agent host; others run 17), so the residual
    closes per host, not all at once.
  - That plan adds `--enable-native-access=ALL-UNNAMED` to every JVM the repository
    launches. The MCP launcher must not inherit it: the framework and server modules are
    named, so `ALL-UNNAMED` would not grant them access anyway, but the start check should
    refuse any `--enable-native-access` naming an MCP module.
- **`/proc/self/mem`.** Any code with file I/O on Linux can read its own process memory.
  Zeroing the request buffer ([§2.2](#22-binding-unknown-fields-are-rejected-never-stripped))
  narrows the window, but heap garbage is not erased promptly. The Python branch had the same
  residual (`PR_SET_DUMPABLE` does not stop a process reading itself). Eliminating it requires
  **process separation**: the framework's boundary (transport, auth, binding) runs in one
  process and the tool code in a child JVM that receives only the bound record. The framework
  can offer that as its only execution model or as the model for ar-manager only; this is
  [Q3](#8-open-questions-for-the-owner). The recommendation is in-process for the stdio
  devtools (the caller is the same agent that owns the machine) and an owner decision for
  ar-manager.
- **Process environment.** A tool can call `System.getenv`. This is not a request channel,
  since the environment is fixed at launch, but for stdio servers it holds the agent's job
  token. The framework reads the token once; the tool could read it again. It is the same
  credential the caller already holds, so nothing is gained, but it is noted.

### 2.6 The 17 Python bypass routes in the Java design

The routes come from the adversarial verification of `tools/mcp/common/schema_bound.py`
(namespace `bugs`, branch `project/mcp-schema-bound-arguments`) and
`tools/mcp/common/test_bypass_schema_bound.py` on that branch (16 tests; the 17th, the
unenforced ar-secrets server, has no test of its own). Each route is restated in Java by
`SchemaBoundBypassTest` in `ar-mcp-testing` ([Stage 3](#stage-3--developer-tooling-harness-docs-registration-bypass-suite)):
fixture server modules attempt the route, and the test asserts that the attempt fails at
compile, at start or at run time as stated.

| # | Python route | Java design | Status |
|---|---|---|---|
| 1 | Import alias of `request_ctx` | There is no request-context object anywhere. The transport types are in non-exported packages, so an import of them is a compile error. | **Eliminated** |
| 2 | Computed `getattr(mcp, "get_"+"context")` | No exported type has a context accessor. `Class.forName` on an internal class loads it, but `Method.invoke` throws `IllegalAccessException` and `setAccessible` throws `InaccessibleObjectException`. | **Eliminated** |
| 3 | `sys.modules` / `vars()` lookup | No global module dictionary. `MethodHandles.privateLookupIn` requires the target package to be open to the caller, and it never is (verified at start, §2.5 item 2). | **Eliminated** |
| 4 | `importlib` plus computed `getattr` | Same as 3. `ServiceLoader` finds only the exported `McpServerDefinition` SPI. | **Eliminated** |
| 5 | Read in a helper the handler calls (production: `_decode_current_request_token_full` in `auth.py`) | The boundary is the module, not the function. A helper in the tool module has exactly the handler's rights. The production need (workstream and job from the token) is served by `Caller`. | **Eliminated** |
| 6 | `functools.wraps` hides the body from source scanning | Nothing scans source. Decorators, proxies and wrappers are ordinary code in the tool module with the same rights as everything else. | **Eliminated** |
| 7 | Frame inspection (`sys._getframe`) | `StackWalker` exposes classes and method names, never locals. JVMTI and JDI need an agent or attach: forbidden modules absent, no `-agentlib`, attach disabled (§2.5 items 3-4). | **Eliminated** |
| 8 | `gc.get_objects()` | No Java API enumerates heap objects. A heap dump needs `java.management`/`jdk.management` (absent), `jcmd` against this JVM (attach disabled) or JVMTI (no agents). | **Eliminated**, except the `/proc/self/mem` residual (§2.5) |
| 9 | Frame walk reaches the unstripped arguments (value leak) | There are no reachable frame locals. Undeclared values are never materialized (§2.2), and the call is rejected before any handler runs. | **Eliminated**, except the `/proc/self/mem` and JNI-on-17 residuals |
| 10 | `gc` scan finds the live request (value leak) | As 8 and 9. The raw `byte[]` is zeroed after binding, and undeclared values never became objects. | **Eliminated**, except the same residuals |
| 11 | `retired_arguments` callable receives an undeclared value | No such mechanism. The binder's only inputs are the generated shape and the bytes. `ApiSurfaceTest` pins the exported API so no hook can appear unreviewed. | **Eliminated** |
| 12 | Retired callable sees the raw session | No session type is exported, and there is no pre-dispatch code path. | **Eliminated** |
| 13 | Arbitrary HTTP headers reach tool code | Headers are read only by the framework's internal authenticator, which produces a `Caller`. No exported type carries headers, and server modules contain no authentication code (§2.3). | **Eliminated** |
| 14 | Call handler replaced after seal | No runtime registration API. The dispatch table is immutable, built from generated code inside a non-exported package. | **Eliminated** |
| 15 | Forged `_sealed = True` | There is no seal state to forge. The guarantees are compile-time (processor) and JVM-enforced (module system), not flags. | **Eliminated** |
| 16 | A new server on plain FastMCP starts and serves | **Reduced, not eliminated.** A Java `main` can do anything, including writing a JSON-RPC loop by hand. Three controls make that path visible and non-deployable: (a) a `maven-enforcer-plugin` `bannedDependencies` rule refuses the official SDK's group (`io.modelcontextprotocol.sdk:*`, per §1.5; Stage 0 confirms the coordinates, and a pattern of `io.modelcontextprotocol:*` would not match that group) outside test scope in every module. No pom in the repository uses the enforcer plugin today, so this is a new root-pom plugin for the owner to add; (b) agent registration consumes only processor-generated manifests and the framework launcher command ([§3.4](#34-registering-a-new-server-with-the-agent-configuration)), so a hand-rolled server has no path into an agent's config except a hand-edited `.mcp.json`; (c) `McpRegistrationTest` fails the build if any `.mcp.json` server or pushed tool is not launched through `ar-mcp`. Unlike Python's one-line `FastMCP(...)`, the unsanctioned path also means writing the protocol yourself. | **Reduced** |
| 17 | ar-secrets runs on plain FastMCP, unenforced | ar-secrets is ported onto the framework like every other server. The launcher is the only entry point, and there is no server-level opt-out. Its port has a staging constraint ([Stage 6](#stage-6--ar-secrets-and-java-pushed-tools)). | **Eliminated** once Stage 6 lands |

**New routes that Java introduces, and their answers:**

- **Jackson polymorphic typing or default typing.** Not used: binding is generated and
  shape-driven, with no databind on argument types.
- **Serialization gadgets.** No Java serialization anywhere in the framework.
- **Exception messages carrying input.** Errors name properties only.
  `ErrorMessageValueTest` sends canary values and asserts they never appear in any error.
- **Logs as a side channel.** The framework never logs request bodies or argument values,
  only tool name, caller label, duration and outcome. `LogValueTest` asserts that canaries
  never reach the log.
- **Class-path launch.** Refused at start (§2.5 item 1).

---

## 3. Developer tooling: a new server is a small, standard amount of work

### 3.1 Modules

**Agents may not create Maven modules (`CLAUDE.md`).** Every module below is created by the
owner. Each stage that needs one lists it under *Owner prerequisite*.

A new top-level aggregator directory, `mcp/`, sits beside `flowtree/` and `tools/`, standalone
above the engine layer. It cannot go under `tools/mcp`, because `tools/` is itself the
`ar-tools` jar module (which depends on `ar-ml` and the whole stack).

| Directory | Artifact | JPMS module | Depends on | Why it is separate |
|---|---|---|---|---|
| `mcp/processor` | `ar-mcp-processor` | (processor path only) | JDK only | An annotation processor must be its own artifact on `annotationProcessorPaths`, and must not be a runtime dependency. |
| `mcp/framework` | `ar-mcp-framework` | `org.almostrealism.mcp` | `jackson-core`, `jdk.httpserver`, `java.net.http` (the root pom's `dependencyManagement` lists `jackson-databind` and `jackson-dataformat-yaml` but not `jackson-core`, so the module's pom pins `jackson-core` to the same Jackson version) | The encapsulation guarantee requires it to be a distinct named module from all tool code. |
| `mcp/testing` | `ar-mcp-testing` | `org.almostrealism.mcp.testing` | `ar-mcp-framework`, `junit`; test scope: the official MCP Java SDK client | The harness and contract runner are used by every server's tests; keeping them out of the framework keeps JUnit and the SDK out of production. (It could become a `test-jar` of the framework if the owner prefers fewer modules.) |
| `mcp/manager` | `ar-mcp-manager` | `org.almostrealism.mcp.manager` | `ar-mcp-framework`, `jackson-databind` (own upstream DTOs, `opens` its DTO packages to databind only) | Central, container-deployed, different dependency set and release cadence. |
| `mcp/devtools` | `ar-mcp-devtools` | `org.almostrealism.mcp.devtools` | `ar-mcp-framework` | The eight local stdio servers share run storage, polling, Maven project resolution and the launcher; one module with one `McpServerDefinition` per server keeps them together without eight modules. |

**Dependency graph (arrows mean "depends on"):**

```
ar-mcp-processor  (annotation processor path of every server module; no runtime edge)

ar-mcp-manager ─────┐
ar-mcp-devtools ────┼──► ar-mcp-framework ──► jackson-core, jdk.httpserver, java.net.http
ar-mcp-testing ─────┘            ▲
                                 │
flowtree/runtime ────────────────┘   (TemporaryTokens only; see §5.3)
```

- Nothing in `base/`, `compute/`, `domain/`, `engine/`, `extern/` or `studio/` depends on
  `mcp/`.
- `mcp/` depends on no `ar-*` module.
- `flowtree/runtime` gains one edge, to `ar-mcp-framework`, so that the controller and the
  framework share the token codec. It does **not** depend on the server modules: tool lists
  reach it through committed manifests ([§3.4](#34-registering-a-new-server-with-the-agent-configuration)).

**FlowTree freeze.** Nothing here changes nodes, queues, routing, worker pickup or the job
wire format. The changes in `flowtree/runtime` are limited to agent configuration
(`McpConfigBuilder`, `McpToolDiscovery`, `ManagedToolsDownloader`'s fetch of a pushed tool)
and token minting (`SecretsRequestHandler`). The pushed-tools configuration crosses the wire
inside an existing string field of `CodingAgentJobCodec`; [Stage 6](#stage-6--ar-secrets-and-java-pushed-tools)
keeps that field's shape. If the owner considers even an additive entry kind inside it a
wire-format change, that is [Q10](#8-open-questions-for-the-owner).

An owner clarification recorded on 2026-12-13 bears on this: the freeze covers the FlowTree
framework itself (controller, node and job-distribution machinery), not the job
implementations that plug into it. `McpConfigBuilder`, `McpToolDiscovery` and the
coding-agent job's tool provisioning look like job-implementation code under that reading;
`CodingAgentJobCodec` and `ManagedToolsDownloader`'s fetch path are the parts Q10 still needs
a ruling on.

**Repository documentation the new modules touch.** Creating `mcp/` also means adding it to
the module map in the root `CLAUDE.md` and to the dependency graph in `.github/CLAUDE.md`,
which states the CI layer gating. Those edits go with the owner's module creation in Stage 1.

**JPMS in this repository.** These are the first `module-info.java` files. Surefire runs a
named module's tests on the module path by default; `ar-mcp-testing` drives servers in a
child JVM through the real launcher, so test behaviour equals production behaviour.
[Stage 0](#stage-0--decisions-and-feasibility-spike) confirms that ErrorProne, checkstyle,
CodePolicy and the duplicate-code check all accept named modules.

### 3.2 Template: what a new server is

A new server needs four kinds of file and no framework code:

```
mcp/devtools/src/main/java/org/almostrealism/mcp/devtools/<server>/
    package-info.java          @McpServer(name = "ar-<server>", transports = STDIO, auth = NONE)
    <Tool>.java                one record per tool (@McpTool, @Describe ...)
    <Tool>Tool.java            one ToolHandler per tool
mcp/devtools/src/test/java/.../<server>/
    <Server>ServerTest.java    extends McpServerTestBase; drives the real stdio transport
```

`@McpServer` on the package generates the `McpServerDefinition`, the registry, the manifest
and the docs page. `module-info.java` gains one `provides` line (the processor fails the
build if it is missing). An example server, `ar-mcp-example` (an `echo` and an `add` tool),
lives in `mcp/testing/src/test` as the living template: it is compiled with the real
processor and driven by the real harness in `ar-mcp-testing`'s own build. `mcp/README.md`
walks through it.

It cannot live in `mcp/framework/src/test`: the harness is in `ar-mcp-testing`, which
depends on `ar-mcp-framework`, so a framework test that used the harness would need a
dependency from the framework back to `ar-mcp-testing`. Maven rejects that cycle in every
scope, test scope included. The framework's own tests (Stages 1 and 2) therefore use small
fixture servers in their own test sources and launch the child JVM with `ProcessBuilder`
directly, without the harness.

### 3.3 Generated documentation

The processor writes `<server>.md` (tool, description, arguments table, result schema,
grant, scopes) and the `.tools.json` manifest. Both are **committed** under
`docs/mcp/servers/`. `GeneratedDocsFreshnessTest` regenerates them and fails the build on any
difference, so the documented schema is always the published schema. `docs/mcp/README.md`
links them, and ar-docs serves them like any other doc.

### 3.4 Registering a new server with the agent configuration

**One launcher command** for every stdio server: `tools/bin/ar-mcp <server>`.

- It resolves the installed `ar-mcp-devtools` jar and its module path from the local Maven
  repository.
- If they are missing or older than the checkout, it builds them once with
  `mvn -o -q install -pl mcp/devtools -am -DskipTests`.
- It then `exec`s `java --module-path ... --limit-modules ... -XX:+DisableAttachMechanism -m
  org.almostrealism.mcp/org.almostrealism.mcp.launch.Launcher --server ar-<server>`.

**Registering a server:**

- **Project server** (runs from the checkout): one `.mcp.json` entry,
  `{"command": "tools/bin/ar-mcp", "args": ["<server>"]}`.
- **Tool names for the allowlist.** `McpToolDiscovery` reads the committed manifest
  `docs/mcp/servers/<server>.tools.json` instead of regex-parsing Python. The Python path is
  deleted in [Stage 9](#stage-9--retire-python).
- **ar-manager's grant classification** is declared on each tool (`grant = AGENT | OPERATOR |
  DISPATCH`). `McpToolClassificationParityTest` compares `McpConfigBuilder`'s constants with
  the manager manifest instead of `tool_capabilities.py`. A tool added without updating the
  constants still fails the build, as today.
- **Pushed tool** (central distribution): [Stage 6](#stage-6--ar-secrets-and-java-pushed-tools).

**The full cost of a new stdio server:** records and handlers, one `provides` line, one
`.mcp.json` entry, a committed docs page that the build regenerates for you, and a test
class extending the harness base.

### 3.5 Test harnesses

`ar-mcp-testing` provides:

- **`McpServerHarness`** launches a server through the real `Launcher` in a child JVM on the
  module path, over stdio or over HTTP on an ephemeral port. The child JVM matters: an
  in-process test would not exercise module-path launch and the start checks.
- **`McpClientDriver`** is a minimal typed client: `initialize`, `listTools`,
  `call(name, json)`, raw-frame send for malformed-input tests, and protocol-version
  selection.
- **`McpServerTestBase`** (JUnit 4, every `@Test` with a timeout) starts the harness once per
  class and asserts the server's `tools/list` equals the committed manifest.
  It does not extend `TestSuiteBase`: that class lives in `ar-utils` (`engine/utils`), and
  §3.1 says `mcp/` depends on no `ar-*` module. It therefore also lacks `TestSuiteBase`'s
  `@TestDepth` handling and the CI test-profile filtering. The precedent is `base/io`
  (`HostFingerprintTest` is plain JUnit for the same reason). Whether that is acceptable for
  `mcp/`, or `ar-mcp-testing` takes a test-scope edge to `ar-utils`, is
  [Q14](#8-open-questions-for-the-owner).
- **`FakeUpstream`** is a JDK `HttpServer` on `127.0.0.1:0` that serves scripted responses
  and records every outbound request (method, path, query, body, headers), so tests assert
  what a tool *sent* as well as what it returned.
- **`ContractSuite`** runs a directory of contract cases ([§5.2](#52-behavioural-parity-contract-tests-against-both-implementations))
  against any target: the Java server via `McpServerHarness`, or the Python server launched
  as a subprocess with its upstream URLs pointed at the `FakeUpstream`.
- **Interoperability:** `SdkInteroperabilityTest` connects the official MCP Java SDK client
  (test scope only) to an example server over both transports, so we are not only testing
  against ourselves.

---

## 4. Placement summary

- The framework, processor and harness are domain-agnostic infrastructure, so they go at the
  most general home: a standalone `mcp/` aggregator with no `ar-*` dependency, usable by any
  future server, including servers in dependent repositories.
- The servers sit next to the framework, not inside `flowtree/` (they are not FlowTree's job
  system) and not inside `tools/` (which is a heavy jar module).
- Token minting and verification move to one class in the framework, used by both the
  controller and ar-manager.

---

## 5. Migration

### 5.1 Order

1. Framework, transports and tooling (Stages 1-3). Nothing is ported until a new server can
   be built and tested end to end.
2. The small stdio servers with no auth (Stage 4: ar-docs, ar-profile-analyzer, ar-commit,
   ar-transcript-analyzer if kept). They prove the template on real tools.
3. The Maven-driving servers (Stage 5: ar-test-runner, ar-build-validator, ar-jmx), which
   share run storage and process management.
4. ar-secrets and Java pushed tools (Stage 6).
5. ar-manager in five sub-stages (Stage 7a-7e), cut over in Stage 8.
6. Retire Python (Stage 9).

### 5.2 Behavioural parity: contract tests against both implementations

- **One directory per tool.** A contract case lives in
  `mcp/<module>/src/test/contracts/<server>/<tool>/<case>.json`. It holds:
  - the caller (token kind and scopes);
  - the arguments;
  - the scripted upstream exchanges (controller, tracker, memory, GitHub proxy, inference);
  - the expected result, normalized (timestamps and ids masked by declared JSONPath
    patterns);
  - the expected outbound requests.
- **Every tool has at least:**
  - one success case;
  - one case per error branch that the Python tests cover;
  - one scope-denied case;
  - for ar-manager, one token-derived-context case (no `workstream_id` given) and one
    explicit-override case.
- **`ContractSuite` runs each case against Python and against Java.** A tool is *ported* when
  every case passes on both. The parity matrix (130 rows, one per tool) is generated from the
  suite results and committed as `docs/mcp/parity.md` during the migration.
- **The only intended divergence is unknown-argument rejection** (§2.2). Those cases carry
  `"expect": {"python": ..., "java": ...}` and are listed in the cut-over notes. Any other
  divergence is a bug in one implementation, fixed before the tool counts as ported.
- **The Python unit tests (~2,700) are not translated line by line.** The contract cases
  carry their behavioural content. Java unit tests are written for Java logic that the
  contracts do not reach (token codec, binder, run store, execution limits).
  `execution_limits.py` (the submit caps that enforce the test-execution limits; 233 test
  functions in `tools/mcp/manager/test_execution_limits.py`) is the exception: it is ported
  test for test, because it is a security control.

### 5.3 Authentication and token compatibility

- **`TemporaryTokens`** (framework, package `org.almostrealism.mcp.tokens`, not exported to
  server modules; see §2.3 and Q17) mints and verifies the exact current format:
  HMAC-SHA256, base64url without padding, payload `ws:job:expiry`, constant-time comparison,
  the same shared-secret file and environment fallbacks.
  - `SecretsRequestHandler.generateTemporaryToken` and `extractWorkstreamIdFromTempToken`
    delegate to it, which removes the second Java implementation.
  - `TemporaryTokenGoldenVectorTest` checks a committed vector file (secret, payload, token,
    expected verdict, including expired and tampered cases) against the Java implementation.
    A matching Python test checks the same file until Python is deleted.
- **Static token file.** Same JSON shape, same `AR_MANAGER_TOKENS` / `AR_MANAGER_TOKEN_FILE`
  precedence, same scopes and `workspaceScopes` semantics. Existing personal tokens keep
  working unchanged.
- **Temp-token scopes** stay as they are: `read, write, submit, github, memory-read,
  memory-write`, with no `pipeline`.
- **`isAdminToken`** (bearer equals the raw shared secret) is controller behaviour and stays
  in the controller. It is not part of any MCP server.
- **OAuth 2.1** is not ported in Stage 7. The memory from the ar-manager HTTP-only migration
  records the owner considering dropping it if no remote connector client needs it. That is
  [Q5](#8-open-questions-for-the-owner). Until it is decided, the Python server keeps
  answering OAuth flows on its own port during the side-by-side period.

### 5.4 Side by side, and the cut-over

**ar-manager:**

- The Java image runs as a second compose service, `ar-manager-java`, on port **8011**, with
  the same token file, shared secret and upstreams. The Python service stays on 8010.
- **Dogfood period (two weeks or more).** Operators point their personal MCP config at 8011.
  The contract suite runs in CI against both on every change to either.
- **Cut-over is one configuration change.** The controller's configured ar-manager URL is
  pointed at the Java service (or the compose port mapping is swapped so 8010 serves Java).
  Tool names, schemas (except unknown-argument rejection), the token format and the URL shape
  are unchanged, so no job, prompt or agent configuration changes. No per-workstream canary
  is proposed: routing a subset of jobs would need a new job field, which the freeze rules
  out.
- **Rollback** is the reverse configuration change, with the Python service still running.
  It stays deployed, idle, for two weeks after cut-over.

**stdio servers:**

- Tool names are part of prompts (`mcp__ar-test-runner__start_test_run`), so a stdio server
  cannot run under the same name twice in one session. During development, the Java version
  is registered as `<name>-java` in a local, uncommitted config and exercised by the contract
  suite.
- **Cut-over is one commit per server**, replacing its `.mcp.json` command with
  `tools/bin/ar-mcp <server>`. Rollback is reverting that commit. There is no runtime switch
  between implementations: a switch would be exactly the kind of kill switch the design
  forbids.

### 5.5 Deployment changes

- **ar-manager image.** A multi-stage Dockerfile, `mcp/manager/Dockerfile`:
  - a Maven build stage;
  - a `jlink` stage producing a runtime with only the module graph's JDK modules (which
    physically omits the forbidden capability modules of §2.5);
  - the docs corpus and snapshot index baked in as today.

  A module graph computed from `requires` omits modules that are reached only as service
  providers. ar-manager calls OpenRouter over `https://` (`common/inference.py`), and on JDK
  17 and 21 the elliptic-curve TLS key exchange lives in `jdk.crypto.ec` (merged into
  `java.base` only in JDK 22), so a runtime without it can fail the TLS handshake. The jlink
  stage, and the `--limit-modules` set of §2.5 item 3, therefore add the needed provider
  modules explicitly with `--add-modules`, and the image check confirms that the forbidden
  modules are still absent afterwards.

  `HEALTHCHECK` stays on `/_health`, and the compose service, volumes and port stay the same.
  The snapshot index is generated by `tools/mcp/common/snapshot_index.py` at image build;
  until that builder is ported ([Q6](#8-open-questions-for-the-owner)), the build stage keeps
  running it as a build-time script, not as production code.
- **Agent hosts.**
  - The stdio servers need a JDK (already present: workers are Java) and the
    `ar-mcp-devtools` jar in the local Maven repository. `tools/bin/ar-mcp` builds it on
    first use.
  - Workers that already run `mvn install` preflight seeding get it for free.
  - Python is no longer needed for MCP on agent hosts after Stage 9.
- **CI.** Every change below is under `.github/workflows/` and lands on a `ci/...` branch,
  per the CI-file lock:
  - the `build` job compiles `mcp/`;
  - a `test-mcp` job runs the `mcp/` module tests and the contract suite (with the Python
    requirements installed only while both implementations exist), and appears in
    `analysis.needs` if it uploads coverage;
  - `docker-build` builds the Java ar-manager image;
  - after Stage 9, the MCP steps of `python-tests` are removed.

  `.github/CLAUDE.md` and `docs/ci/` are read before each of these changes.

### 5.6 Retiring the Python servers

**Stage 9 deletes:**

- `tools/mcp/{manager,secrets,test-runner,build-validator,commit,jmx,profile-analyzer,transcript-analyzer}`;
- `docs/mcp/server.py` and its test;
- every per-server `requirements.txt` and the MCP part of `tools/mcp/requirements.txt`;
- the Python branch of `McpToolDiscovery`;
- the `pythonCommand` path for pushed tools;
- the manager's Dockerfile, plist, `start.sh` and `setup.sh` (their Java equivalents replace
  them);
- the Python golden-vector test.

**Stage 9 does not delete** `tools/mcp/common` modules still used outside the servers
(`plan_front_matter.py` by `tools/ci/sweep-plans.py`; `concept_graph.py`,
`visualise_schema.py` and `snapshot_index.py` by `scripts/`), nor ar-memory and ar-tracker.
Moving those is outside this plan's scope unless the owner widens it ([Q6](#8-open-questions-for-the-owner)).
`tools/mcp/commit` calls Python hook scripts (`inline_comment_check.py`,
`private_url_check.py`, `check-temporary-identifiers.py`). The Java ar-commit runs those as
subprocesses, as it does today, until they are ported ([Q8](#8-open-questions-for-the-owner)).

### 5.7 Risks and rollback

| Risk | Mitigation | Rollback |
|---|---|---|
| Unknown-argument rejection breaks prompts or scripts that send stray keys | Contract cases list each one. During dogfood, the Java server's rejection log (names only) is reviewed, and the senders are fixed before cut-over. | Configuration revert to Python |
| JPMS friction (automatic modules, surefire, ErrorProne, checkstyle) | Stage 0 spike. The framework has only jackson-core (an explicit module) as a dependency. | n/a (found before any port) |
| Behaviour drift in the 74 manager tools | Contract suite on both; five sub-stages; strict parity of names and schemas | Configuration revert |
| Agent hosts without the devtools jar at session start (first-use build latency or offline Maven) | Launcher builds once and caches. Preflight seeding installs it. `MCP_TOOL_TIMEOUT` is already 30 minutes. | Revert the `.mcp.json` commit |
| Consult quality regresses (inference prompts, tiers, citation verification) | The consult evaluation harness (`tools/mcp/manager/eval`) is run against both implementations before Stage 7e is accepted. | Configuration revert |
| `/proc/self/mem` and JNI residuals | Stated in §2.5; [Q3](#8-open-questions-for-the-owner) (process separation) and the JDK 25 upgrade close them | n/a |
| Port takes longer than planned while the Python servers stay in production | Python servers keep running unchanged until each cut-over; no stage leaves both half-switched | n/a |

---

## 6. The interim Python schema-bound work (PR #1386)

PR #1386 (branch `project/mcp-schema-bound-arguments`) is open: 12 commits, about 5,000 added
lines. It moves eight of the nine servers onto `SchemaBoundMCP`:

- a source and bytecode raw-channel scan;
- seal checks;
- pinned handler tables;
- a `sitecustomize` launch gate;
- a forked zygote and worker process model (`handler_process.py`) that runs every tool
  handler in an isolated process;
- typed-function rewrites of the four low-level servers.

14 of its 16 bypass tests pass. The two `retired_arguments` tests cannot pass by
construction: they contradict each other, and the keyword they call was removed. ar-secrets
cannot be migrated by an agent job, because `**/secrets/**` cannot be staged.

**Recommendation: cut it down.** Close #1386 without merging the enforcement machinery, and
land a small salvage PR instead.

**Salvage (a few hundred lines, low risk, useful to the Java port):**

- Removal of the legacy `model`, `effort`, `default_runner` and `runners` parameters and of
  `_reject_removed_config_params`. Those calls are already rejected today, and removing them
  makes the Python and Java schemas equal.
- `queue_behind_inflight` as a described, typed `Field`.
- The startup refusal of a manager tool that is in neither `GRANTED_TOOLS` nor
  `EXCLUDED_TOOLS` (`tool_capabilities.unclassified`).

**Stop (not merged):** `schema_bound.py`, `handler_process.py`, `sitecustomize.py`, the
`.mcp.json` `PYTHONPATH` additions and the matching `McpConfigBuilder` env pass-through, and
the typed rewrites of test-runner, build-validator, jmx and ar-docs.

**Why stop the larger part:**

1. **It would be production code with a lifespan of months.** Each server it touches is
   rewritten in Java and deleted in this plan. Its schema changes would churn the contract
   baseline twice.
2. **Its guarantee is the scanning approach the owner has rejected.** Its own docstring
   concedes that process isolation is the real guarantee and the scans only report mistakes
   early. Code at server module top level, before the seal, can still monkeypatch anything.
3. **It adds operational risk to the most important service now.** It fork-execs a zygote
   per server and moves the ar-manager request path across a socket boundary, months before
   that service is replaced. It also forks without exec on macOS developer machines, where
   forking a threaded Python process is unsafe.
4. **What it protects against in the interim is small.** Agents call these tools with
   schema-shaped arguments. The known production instance of a raw-channel read (route 5,
   token context in `auth.py`) is the one the Java `Caller` replaces.

If the owner instead wants the interim protection for the months before Stage 8, the minimum
worth merging is the process isolation for ar-manager alone, with the two contradictory
`retired_arguments` tests rewritten as one test asserting the keyword is refused. That is
[Q11](#8-open-questions-for-the-owner).

---

## 7. Stages

Every stage is independently mergeable. It leaves the system working, and no stage depends
on a later one to be correct. Effort is in agent-weeks of focused work and is rough. Test
class names are the ones each stage adds. Where `*Test` names a group, the stage lists each
class.

### Stage 0 — Decisions and feasibility spike

- **Work:**
  - The owner answers [§8](#8-open-questions-for-the-owner).
  - A throwaway spike (not merged) confirms:
    1. a named module with a `module-info.java` builds under the root pom with ErrorProne,
       checkstyle, CodePolicy and the duplicate-code check;
    2. surefire runs its tests on the module path;
    3. `--limit-modules` and a jlink image work with jackson-core, and a server in that
       image completes an `https://` request (the provider modules of §5.5);
    4. the `isOpen`/`isExported` start check detects `--add-opens` given by command line,
       `JDK_JAVA_OPTIONS` and manifest;
    5. the current facts about the official SDK in §1.5, and the protocol versions sent by
       the agent clients in use.
- **Acceptance:** this plan updated with the decisions and the spike's findings;
  `status: approved`.
- **Effort:** 0.5 week.

### Stage 1 — Framework core and annotation processor

- **Owner prerequisite:** create the `mcp/` aggregator and the `mcp/processor` and
  `mcp/framework` module skeletons.
- **Work:**
  - annotations and API types;
  - the processor (model, schema generation, shape, factory, registry, manifest, docs page,
    all build-failing diagnostics);
  - the binder (streaming, reject unknown, constraints, zeroing);
  - JSON-RPC 2.0 and the MCP lifecycle (`initialize` with version negotiation, `ping`,
    `tools/list`, `tools/call`, cancellation, error codes);
  - the stdio transport;
  - start-time verification (§2.5);
  - `Launcher`;
  - fixture servers in the framework's test sources, launched in a child JVM with
    `ProcessBuilder` (the harness and the example server arrive with `ar-mcp-testing` in
    Stage 3; §3.2 explains why they cannot be framework test code).
- **Tests:**
  - `ToolProcessorTest`: in-memory `javax.tools` compilation of fixture sources, one case
    per refusal in §2.1 asserting the diagnostic, plus a golden schema for every supported
    type;
  - `ArgumentBinderTest`: unknown, missing, mistyped, duplicate key, constraints, defaults,
    `Optional` absent versus null, nested records, `@OpenKeys`, and that the input buffer is
    zeroed;
  - `JsonRpcProtocolTest`;
  - `ProtocolVersionNegotiationTest`;
  - `StdioTransportTest`;
  - `StartupVerificationTest`, one case per §2.5 refusal:
    - class-path launch refused (item 1);
    - `--add-opens` and `--add-exports` of an internal package refused (item 2);
    - forbidden module present refused (item 3);
    - `-javaagent` refused, `-XX:+DisableAttachMechanism` missing refused, and an empty
      `arguments()` refused (item 4). The last implies that the check reads the argument
      list through a seam the test can supply, since a real JVM always reports it on the
      platforms Stage 0 confirms;
    - on a JDK 24+ runtime, `--illegal-native-access=deny` missing refused and an
      `--enable-native-access` naming an MCP module refused (the JNI residual);
    - if Q15 accepts item 5, one case each for `JAVA_TOOL_OPTIONS`, `JDK_JAVA_OPTIONS` and
      `_JAVA_OPTIONS` set;
  - `ApiSurfaceTest`;
  - `ConfigurationSurfaceTest`;
  - `ErrorMessageValueTest`;
  - `LogValueTest`.
- **Acceptance:**
  - a fixture server answers `tools/list` and `tools/call` over stdio in a child JVM on
    the module path;
  - every §2.1 refusal fails compilation with a named diagnostic;
  - every §2.5 check refuses the corresponding bad launch.
- **Effort:** 3 weeks.

### Stage 2 — HTTP transport and authentication

- **Work:**
  - stateless streamable HTTP on `com.sun.net.httpserver` (path configurable, `/` for
    ar-manager);
  - `MCP-Protocol-Version` and `Origin`/`Host` validation as the specification requires;
  - `/_health`;
  - per-caller rate limiting;
  - `TemporaryTokens`;
  - the static token file;
  - `Caller` construction;
  - `ForwardingCredential` and `UpstreamClient` (§2.3);
  - `WorkstreamCredentials`, the `@McpTool(credentials = ...)` attribute, the
    `Caller.workstreamCredentials()` component and the launch-time refusal of a `WORKSTREAM`
    tool without a shared secret (§2.3, Q17);
  - declarative scope enforcement;
  - `SecretsRequestHandler` delegating to `TemporaryTokens`.
- **Tests:**
  - `StreamableHttpTransportTest`;
  - `BearerAuthenticationTest` (missing, malformed, expired, tampered, static, workspace
    scopes; 401 responses);
  - `TemporaryTokenGoldenVectorTest` (and its Python twin over the same vector file);
  - `ScopeEnforcementTest`;
  - `UpstreamClientTest` (against `FakeUpstream`-style JDK `HttpServer` fakes: the credential
    reaches the configured upstream as `Authorization`, an unconfigured upstream name is
    refused, a redirect is not followed);
  - `WorkstreamCredentialsTest` (a `WORKSTREAM` tool's credential reaches `FakeUpstream` as an
    `armt_tmp_` token for the requested workstream, job id `ar-manager`, 60-second expiry,
    that the controller's verifier accepts; a `NONE` tool's `Caller` has no
    `workstreamCredentials`; a server with a `WORKSTREAM` tool and no shared secret refuses
    to start);
  - `RateLimitTest`;
  - the existing `SecretsEndpointTest`, unchanged and passing.
- **Acceptance:**
  - a token minted by the controller authenticates against a fixture server over HTTP, and
    the handler sees the right `Caller`.
- **Not in this stage:** `SdkInteroperabilityTest`. §3.1 gives the official SDK client only
  to `ar-mcp-testing` (test scope), which does not exist until Stage 3, so the interop test
  runs there against the example server. Running it here instead would mean a second
  test-scope SDK dependency in `ar-mcp-framework`.
- **Effort:** 2 weeks.

### Stage 3 — Developer tooling: harness, docs, registration, bypass suite

- **Owner prerequisite:** create the `mcp/testing` module.
- **Work:**
  - `McpServerHarness`, `McpClientDriver`, `McpServerTestBase`, `FakeUpstream` and
    `ContractSuite` (with the Python launch target);
  - committed generated docs and `GeneratedDocsFreshnessTest`;
  - `tools/bin/ar-mcp`;
  - `McpToolDiscovery` reading manifests (Python path kept until Stage 9);
  - `McpRegistrationTest`;
  - the enforcer rule banning the SDK outside test scope;
  - `SchemaBoundBypassTest` (all 17 routes, §2.6);
  - the example server `ar-mcp-example` in `mcp/testing/src/test` (§3.2);
  - `mcp/README.md` with the template walkthrough.
- **Tests:**
  - `SchemaBoundBypassTest`;
  - `SdkInteroperabilityTest` (official SDK client against the example server over HTTP and
    stdio);
  - `ContractSuiteSelfTest`: a contract case run against the example server and against a
    trivial Python fixture server;
  - `GeneratedDocsFreshnessTest`;
  - `McpRegistrationTest`;
  - `McpToolDiscoveryTest`, extended for manifests.
- **Acceptance:**
  - a developer can add a new stdio server following `mcp/README.md` by touching only the
    files in §3.2 and the `.mcp.json` entry;
  - all 17 routes fail as §2.6 states;
  - the official SDK client interoperates with the example server over both transports.
- **Effort:** 2 weeks.

### Stage 4 — Small stdio servers

- **Owner prerequisite:** create the `mcp/devtools` module.
- **Work:** port ar-docs (7 tools), ar-profile-analyzer (9; it keeps calling
  `ProfileAnalyzerCLI` as a subprocess; the dead Python code is not ported), ar-commit (2)
  and, if kept ([Q7](#8-open-questions-for-the-owner)), ar-transcript-analyzer (9). Write the
  contract cases, then cut over each `.mcp.json` entry, one commit per server.
- **Tests:**
  - `DocsServerTest`;
  - `ProfileAnalyzerServerTest`;
  - `CommitServerTest` (ports the 45 real-git-repo cases);
  - `TranscriptAnalyzerServerTest`;
  - their contract suites.
- **Acceptance:** contract parity on every tool; agent sessions use the Java servers;
  `McpConfigBuilderTest` passes with manifest-based discovery.
- **Effort:** 2 weeks.

### Stage 5 — Maven-driving servers

- **Work:**
  - port ar-test-runner (7 tools, including selection-cap validation, fork discovery, the
    detached watcher and preflight);
  - port ar-build-validator (6, including `_assert_safe_command`);
  - port ar-jmx (14, all via `jcmd`/`jstat`/`jfr`/`HeapAnalyzer` subprocesses);
  - port their shared code (run store, polling, build-tree detection, Maven project and
    repository resolution).
- **Tests:**
  - `TestRunnerServerTest`;
  - `RunValidationTest` (selection caps: these are enforcement, ported case for case);
  - `BuildValidatorServerTest`;
  - `SafeCommandTest`;
  - `JmxServerTest`;
  - `RunStoreTest`;
  - contract suites.
- **Acceptance:** contract parity; `.mcp.json` cut over; a real agent session runs a bounded
  test selection and a validation through the Java servers.
- **Effort:** 4 weeks.

### Stage 6 — ar-secrets and Java pushed tools

- **Constraint:** `GitJobConfig.DEFAULT_EXCLUDED_PATTERNS` contains `**/secrets/**`, so an
  agent job cannot stage files under a `secrets` directory, which is where the natural
  package `...devtools.secrets` would live. The plan does **not** route around this by
  choosing a name that dodges the pattern. Either the owner lands this stage by hand, or the
  owner explicitly approves a package name ([Q4](#8-open-questions-for-the-owner)).
- **Work:**
  - port the two tools, with the stdio `Caller` (`ASSERTED`, opaque forwarding bearer) of
    §2.3;
  - pushed-tool provisioning for Java: the controller serves the devtools module path as one
    archive at the existing `/api/tools/{name}` endpoint, `ManagedToolsDownloader` unpacks
    it, and `McpConfigBuilder` launches `ar-mcp` instead of `pythonCommand` for an entry whose
    downloaded artifact is an archive;
  - the controller Dockerfile copies the built archive instead of `tools/mcp/secrets/`.
- **Dependency on `PLAN-20261115-pluggable-job-serialization.md`** (status `in-progress`).
  That plan carries the pushed-tools JSON as `pushedToolsConfig` (job key `pushedTools`) in
  the string codec and as `optional string pushed_tools_config` in its protobuf codec, with
  the content "JSON text, as today". The archive entry kind this stage adds must therefore
  be an addition inside that JSON, readable by both codecs, and `PushedToolEntry`
  (`io.flowtree.workstream`) must accept it. Whichever of the two lands second checks the
  other's round-trip tests.
- **Tests:**
  - `SecretsServerTest` (the 15 Python cases);
  - `ManagedToolsDownloaderTest` and `McpConfigBuilderTest`, extended for the archive form;
  - `PushedToolsSelfTestTest`, unchanged and passing.
- **Acceptance:** a job on a worker gets the Java ar-secrets and renders a secret file;
  route 17 is closed.
- **Effort:** 1.5 weeks.

### Stage 7 — ar-manager, in five mergeable sub-stages

- **Owner prerequisite:** create the `mcp/manager` module.
- **Merge and deploy rule:** each sub-stage merges with its tools contract-tested against
  Python. The Java service is not deployed for agents until 7e.

| Sub-stage | Tools | Main work | Tests | Effort |
|---|---|---|---|---|
| 7a | `controller_health`, `agent_options`, `controller_update_config`, `phase_config_explain`, `throughput_window`, and the 13 `workstream_*` tools including `workstream_submit_task` and `workstream_update_config` (18) | Server skeleton, Dockerfile, typed controller client, workspace and org scoping (`WorkspaceScope`), execution limits | `ControllerClientTest`, `WorkspaceScopeTest`, `ExecutionLimitsTest` (233 cases ported), `WorkstreamToolsContractTest`, `WorkstreamSubmitContractTest` | 3 weeks |
| 7b | 18 `tracker_*` tools | Tracker client, planner-role capabilities | `TrackerClientTest`, `TrackerToolsContractTest` | 1.5 weeks |
| 7c | 20 `github_*` tools | GitHub through the controller proxy (REST and GraphQL), private-link detection on writes | `GitHubProxyClientTest`, `PrivateLinkDetectorTest`, `GitHubToolsContractTest` | 2.5 weeks |
| 7d | 5 messaging (`send_message`, `await_message`, `mailbox_peek`, `send_alert`, `job_report_blocked`), 4 `project_*`, 4 `workspace_*` tools (13) | Mailbox and await, alerts, plan commit and read with front-matter validation, secrets via controller | `MessagingToolsContractTest`, `ProjectToolsContractTest`, `WorkspaceToolsContractTest`, `PlanFrontMatterTest` | 2 weeks |
| 7e | `memory_recall`, `memory_store`, `memory_namespaces`, `inference_health`, `consult` | Memory client; inference backends over HTTP (llama.cpp, Ollama, OpenRouter; MLX only through an HTTP server, Q9); consult engine (docs retriever, snapshot index reader, concept map, evidence tiers, citation verifier, conversations) | `MemoryClientTest`, `InferenceBackendTest`, `CitationVerifierTest`, `ConsultTiersTest`, `ConsultEngineTest`, `MemoryToolsContractTest`, and the consult eval set run against both | 4 weeks |

Total: 74 tools; about 13 weeks.

- **Acceptance for 7e:**
  - all 74 tools at contract parity;
  - `McpToolClassificationParityTest` reads the manager manifest;
  - the Java image passes the `docker-build` checks (corpus present, server starts in the
    packaged layout, jlink image lacks the forbidden modules).

### Stage 8 — ar-manager cut-over

- **Work:**
  - add the `ar-manager-java` compose service on 8011 and run the dogfood period;
  - review the unknown-argument rejection log;
  - switch the controller's configured ar-manager URL;
  - keep Python idle for two weeks;
  - land the CI changes on a `ci/...` branch;
  - update `docs/tutorials/08-flowtree-stack-setup.html` and `tools/mcp/README.md` for the
    Java service.
- **Tests:** the `send_message` transport scenario restated in Java
  (`SendMessageTransportTest`, real HTTP, minted tokens); the full contract suite against
  the deployed image in CI.
- **Acceptance:** two weeks of agent jobs on the Java service with no rollback; the rejection
  log reviewed.
- **Effort:** 1 week of work plus the soak.

### Stage 9 — Retire Python

- **Work:** the deletions in §5.6; `McpToolDiscovery` Python path removed; Python contract
  targets removed from `ContractSuite`; CI MCP Python steps removed (on a `ci/...` branch);
  `tools/mcp/CLAUDE.md` and `README.md` rewritten for the Java framework; `docs/mcp/parity.md`
  removed.
- **Tests:** `McpRegistrationTest` (no Python servers remain registered); `McpToolDiscoveryTest`
  (manifest-only); the remaining Python tests for the retained `tools/mcp/common` modules.
- **Acceptance:** `grep -rn --include='*.py' -E '^\s*(from|import) mcp\b' tools docs` is
  empty (restricted to Python sources: an unrestricted grep also matches Markdown, including
  this plan); no `.mcp.json` or pushed tool starts Python; `McpToolDiscoveryTest` and
  `McpToolDiscoveryGenericTypesTest` no longer embed Python `from mcp` fixtures.
- **Effort:** 1 week.

**Effort summary:**

| Stage | Weeks |
|---|---|
| 0 | 0.5 |
| 1 | 3 |
| 2 | 2 |
| 3 | 2 |
| 4 | 2 |
| 5 | 4 |
| 6 | 1.5 |
| 7 | 13 |
| 8 | 1 plus soak |
| 9 | 1 |

That is about **30 agent-weeks** of work if done serially. Stages 4-6 can run in parallel
with Stage 7 once Stage 3 has merged, giving a critical path of about 20-24 weeks.

---

## 8. Open questions for the owner

1. **Unknown arguments: reject (recommended, §2.2) or strip and report** (the #1386
   behaviour)?
2. **Java baseline.** Build on JDK 17 now and close the JNI residual when the JDK 25 runtime
   move (`PLAN-20261123-jdk-25-native-access.md`, in progress) reaches the hosts that run MCP
   servers (recommended), or make that move a prerequisite? The bytecode level can stay at
   17 either way; only the runtime matters for `--illegal-native-access`.
3. **Process separation.** Should ar-manager (multi-tenant, public-facing) run tool code in
   a child JVM that receives only bound records, eliminating the `/proc/self/mem` residual
   (§2.5) at the cost of a second JVM and a serialization hop? Should every server?
   Recommendation: ar-manager only, and only if you judge the residual material. In-process
   otherwise.
4. **ar-secrets staging.** Do you land Stage 6 yourself, or approve a specific package name
   for the server? This plan will not pick a name to dodge `**/secrets/**`.
5. **OAuth 2.1** in ar-manager: port it, or drop it (no remote connector client needs it)?
6. **Scope.** ar-memory (fastembed/ONNX and FAISS) and ar-tracker are Python REST services,
   not MCP servers, and the retained `tools/mcp/common` modules (`snapshot_index.py`,
   `concept_graph.py`, `visualise_schema.py`, `plan_front_matter.py`) feed CI and scripts. Are
   they in this plan, in a follow-up plan, or staying Python?
7. **ar-transcript-analyzer** is registered nowhere. Port it or delete it?
8. **ar-commit's Python hook checks** (`inline_comment_check.py`, `private_url_check.py`,
   `check-temporary-identifiers.py`). Keep invoking them as subprocesses (recommended for this
   plan) or port them to Java as part of it?
9. **MLX inference** runs in-process in Python on Apple Silicon. Accept it only through an
   HTTP server (for example `mlx_lm.server`), or drop the backend?
10. **FlowTree freeze boundary.** Stage 6 changes the content (not the field) of the
    pushed-tools configuration string carried by `CodingAgentJobCodec`, and how
    `ManagedToolsDownloader` fetches it. Is that inside the freeze? (The 2026-12-13
    clarification, summarized in §3.1, places job implementations outside it.) The in-progress
    `PLAN-20261115-pluggable-job-serialization.md` also changes how that field is encoded;
    Stage 6 lists what the two plans must agree on.
11. **PR #1386.** Accept the cut-down recommendation (§6), or merge ar-manager's process
    isolation as interim protection?
12. **New modules.** Approve the five modules and the `mcp/` aggregator (§3.1), or fold
    `ar-mcp-testing` into a framework `test-jar` (four modules)? With five modules the example
    server and `SdkInteroperabilityTest` live in `ar-mcp-testing`, because the framework
    cannot depend back on its own harness (§3.2). With the `test-jar` they move into the
    framework's test sources, and the SDK becomes a test-scope dependency of the framework.
13. **Strict parity** of tool names and schemas during the port (recommended), or permission
    to fix tool-surface warts (for example the 18 `github_*` tools that each take `org`/`repo`
    overrides) as part of it? Any change to names also touches prompts in
    `InstructionPromptBuilder`, `DeduplicationRule` and `ReviewRule`.
14. **Test base for `mcp/`.** The root `CLAUDE.md` requires test classes to extend
    `TestSuiteBase`, which is in `ar-utils`. Accept plain JUnit 4 tests in `mcp/` (as
    `base/io` already does), or give `ar-mcp-testing` a test-scope dependency on `ar-utils`,
    pulling the engine stack into the MCP modules' test classpath? (§3.5)
15. **Environment-injected JVM options.** Should the start check refuse to start when
    `JAVA_TOOL_OPTIONS`, `JDK_JAVA_OPTIONS` or `_JAVA_OPTIONS` is set (proposed as §2.5
    item 5)? Some hosts may set one of them for unrelated reasons (proxy or memory
    settings). `tools/bin/ar-mcp` unsets all three before `exec`, so such a host still
    starts the stdio servers, but their JVMs silently lose those settings; any that a server
    needs (an outbound proxy, a heap size) must then be passed as explicit launcher options.
16. **Outbound HTTP from server modules.** `UpstreamClient` (§2.3) is the only way to use a
    `ForwardingCredential`. Should it also be the only outbound HTTP client server modules may
    use, so every upstream is named in launch configuration and recorded in one place, or may
    a server such as ar-manager build its own `java.net.http` clients for credentials it holds
    itself? The first is stricter but makes `UpstreamClient` carry ar-manager's needs as well
    (GraphQL through the GitHub proxy, long-polling `await_message`, inference streaming).
17. **Who mints ar-manager's upstream tokens.** Today `workspace_tools.py` calls
    `server._mint_temp_token(workstream_id)`, so tool code holds the shared secret and gets
    the token as a string (job id `ar-manager`, 60-second TTL, §1.3). Ported as is,
    `TemporaryTokens` would be exported to ar-manager (qualified, §2.3) and the shared secret
    handed to tool code as launch configuration. That tool code could then mint a token for
    any workstream and any job id, with any TTL. The alternative, which §2.3 and §5.3 are
    written against, keeps the secret inside the framework: `WorkstreamCredentials`, handed
    only to tools declared `credentials = WORKSTREAM`, takes a workstream id and returns a
    `ForwardingCredential` (job id and TTL fixed by the framework), which only `UpstreamClient`
    accepts, and `TemporaryTokens` stays unexported to server modules. It is stricter, but
    not complete: such a tool can still obtain a credential for any workstream id it passes,
    and only the server's own `_require_workstream_in_scope`-style check stops it. Binding the
    credential to the caller's verified workspace scopes inside the framework would close that,
    but needs the controller lookups that §2.3 leaves to server logic. Framework minting also
    widens `UpstreamClient` to ar-manager's controller calls, which ties this question to Q16.
    Recommendation: the framework mints, because it applies §2.3's opaque-credential rule to
    the one credential that is worth most.
