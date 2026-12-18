---
status: completed
created: 2026-12-09
closed: 2026-12-16
tracker: [0fde4aab-9c42-4dfd-abe0-1898a425cd78]
---

# PDSL processing trace: opt-in, non-invasive export of each pipeline stage

## Outcome

A PDSL document that is loaded today produces a `Block` or a `Model` and nothing else. After this
change, the same pipeline can be asked — *opt-in, and only when asked* — for a structured record of
how the document became that computation: its source text, its tokens, its parse tree with source
spans, the interpreter's definitions and bindings, each built block linked back to the parse node
that produced it, and (when compilation is requested) the compiled form. The record is a plain Java
object, `PdslTrace`, that any tool can read — a visualiser, a debugger, or a test. A launch entry
point in `ar-tools` runs the pipeline with a trace and writes it as `pdsl-trace.json` in the shared
visualisation envelope.

This is Stage 1 item 1.3 of the Common 0.79 objective "Concept visualisation for developer
comprehension". It is a framework capability in its own right; the visualiser (item 1.4) is only its
first consumer.

Two properties are non-negotiable and the tests assert both:

- **Non-invasive.** A `PdslLoader` with no trace attached behaves exactly as today — identical
  blocks, identical shapes, no extra allocation, no behaviour change. Tracing observes what the
  pipeline produced; it never decides anything the pipeline builds.
- **Opt-in through the loader seam, not static state.** A trace is attached to one `PdslLoader`
  instance, the same seam that already accepts a primitive registrar. There is no global or static
  trace.

## Decisions

These follow the Common 0.79 release plan (its "PDSL trace hook design" and "Shared data format"
sections), which lives in the goal-decomposition workstream rather than in this repository. The
rationale for each decision is stated inline in the table below, so the decisions stand on their own
here. Overrule any of them in review and the affected work changes with it.

| # | Decision | Rationale / alternative |
|---|---|---|
| T1 | `PdslTrace` lives in `domain/graph`, package `org.almostrealism.dsl`, beside the pipeline it observes (D4). | It is part of the language core, not a tool. The launch entry point — and only it — lives in `ar-tools`. |
| T2 | A trace is attached to a `PdslLoader` through constructor injection, alongside the existing `Consumer<PdslInterpreter>` registrar. | Matches the existing non-static seam. A trace records one run, so a loader built for a trace is a per-run object; constructor injection avoids mutable mid-build state. Alternative: a `trace(...)` attach method — rejected, it invites attaching a trace to a shared/cached loader. |
| T3 | The trace is a passive recorder: the loader and interpreter call into it at stage boundaries only when a trace is present (`trace != null`), and every call is an observation of an already-built artefact. | Guarantees non-invasiveness mechanically: there is no code path where the trace's presence changes a built result. |
| T4 | Parse nodes gain an **end** position (end line, end column) in addition to the start they carry today. The parser records it from the last token it consumed for the node. | Required so a built block can be linked to the source *span* of its statement. Adding end positions does not change any parse *result* (the AST's definitions, statements, expressions and their values are untouched); it only adds metadata. See §2 (End positions on parse nodes). |
| T5 | Block→node linkage is recorded by the interpreter diffing the target block's children before and after each statement it interprets, attributing the newly added child blocks to that statement's node. No field is added to `Block`. | `Block` is an interface with many implementations; adding a "source node" member to it would bind a general type to a PDSL-specific concern. The diff seam sits at the single point where statements become blocks (`interpretBody`/`interpretModelBody`) and recurses naturally for nested blocks. |
| T6 | Weights are **zero-filled at bound shapes** from a small JSON binding file; the trace records structure and shapes, never values (D11). | The visualiser shows shape and structure. Real checkpoints are neither needed nor wanted at the entry point. |
| T7 | The entry point loads the `PdslExtension` services on the `ar-tools` class path (which includes `ar-ml`'s attention primitives) and compiles on the default backend (D12). | The trace records structure only, so no backend choice changes what is shown. Documents that need primitives registered explicitly from a higher module are a later stage. |
| T8 | The `pdsl-trace` payload is a kind-specific payload *inside* the shared envelope (D5); this plan owns only that payload and its schema fragment. The envelope (`schema`, `kind`, `generated`, `groups`, `nodes`, `edges`) is owned by the shared-foundation workstream (task `b1931f50`). | One envelope, two payload kinds, so the shared shell works on either. |

## Current state (verified on this branch)

The language core is `domain/graph`, package `org.almostrealism.dsl`. The relevant classes and the
facts that shape the design:

- **`PdslLoader`** (`PdslLoader.java`) is the public entry point. It holds a
  `Consumer<PdslInterpreter> primitiveRegistrar` (default no-op), and builds a **fresh**
  `PdslInterpreter` for every call through a private `newInterpreter(program)` that applies the
  registrar. `parse(String)` runs `new PdslLexer(source).tokenize()` then `new PdslParser(tokens).parse()`.
  `buildLayer`/`buildModel`/`evaluateConfig`/`evaluateDataDef` each delegate to a fresh interpreter.
  This is the seam the trace attaches to.
- **Classpath resources are parsed once per JVM.** `parseResource(path)` goes through the private
  `parseSingleResource`, which memoizes each resource's `Program` in the static `RESOURCE_CACHE`
  (`computeIfAbsent(..., resource -> parse(readResource(resource)))`). On a cache hit `parse(String)`
  is **not called at all**. A resource that declares `import`s is then assembled by `mergeResources`
  into a new `Program` whose definitions come from several documents. Both facts shape §3: a hook
  placed only in `parse(String)` records nothing for a resource some earlier load already parsed,
  and a merged program has more than one source document.
- **`PdslToken`** (`PdslToken.java`) carries `type`, `value`, 1-based `line`, 1-based `column`. It has
  **no** end offset.
- **`PdslNode`** (`PdslNode.java`) base class carries `final int line, column` (the **start** only),
  threaded through every subclass constructor; the parser sets them from the node's keyword/first
  token (e.g. `new PdslNode.ConfigDef(name, entries, kw.getLine(), kw.getColumn())`). There is no end
  position. `PdslNode.Program` holds `getImports()` and `getDefinitions()`.
- **`PdslParser`** (`PdslParser.java`) is recursive descent over a `List<PdslToken>` with an `int pos`
  cursor and a `consume(type)` that returns the token and advances. Each node's start comes from the
  first token of its production; the **last token consumed before the node is returned** is the end of
  its span.
- **`PdslInterpreter`** (`PdslInterpreter.java`) sorts definitions into `layerDefs`, `modelDefs`,
  `configDefs`, `dataDefs`, `stateDefs`. `buildLayer(def, …)` creates a `SequentialBlock` and calls
  `interpretBody(body, block, env)`, which loops `interpretStatement(stmt, block, env)`.
  `interpretModelBody(body, model, env)` is **not** a wrapper around `interpretStatement`: it has its
  own dispatch over the four statement kinds a model body allows (expression, `let`, `for`, `stack`)
  and adds results through `addToModel`. `interpretStatement` and its helpers (`interpretBranch`,
  `interpretProduct`, …) add child blocks to the target through `addToBlock`. Nested statements
  (`product`, `branch`, `accum`, …) recurse into new `SequentialBlock`s; `for` and `stack` re-enter
  `interpretBody`/`interpretModelBody` once per iteration or member. A `let` bound to an inline block
  (`let x = { … }`) calls `block.branch()`, which appends a `BranchBlock` to the target — so a `let`
  can add a block. A call to another PDSL `layer` goes through `callUserLayer`, which either builds the
  callee immediately or (when the callee declares no input shape) returns a factory that `addToBlock`
  applies; either way the callee's own `buildLayer` → `interpretBody` runs inside the caller's
  statement. The two body loops together are the choke point where statements become blocks.
- **`SequentialBlock.getBlocks()`** and **`Model.getBlocks()`** expose the child block list;
  `Block.getInputShape()`/`getOutputShape()` give shapes; `Block.describe()` is a string summary.
- **`Model.compile(…)`** delegates to `CompiledModel.compile`, which builds setup, forward and
  (optionally) backward `OperationList`s. With an `OperationProfile`, operations are recorded in an
  `OperationProfileNode` (`base/code`), which `recordCompilation` fills with generated source and
  argument metadata (`getOperationSources()` → `Map<String, List<OperationSource>>`), saves to XML and
  is read by the `ar-tools` profile viewers.
- **Hooks today:** only the primitive registrar. There is no listener, trace, or JSON/graph export of
  a block or model. `PdslExtension.discover()` loads services via `ServiceLoader`; `ar-ml`'s
  `AttentionPrimitives` is the only provider.
- **No visualisation directory yet.** `docs/visualise/` (schema and data directories) does not exist
  on master, and `.gitignore` has no entry for `docs/visualise/data/`. Both are expected from the
  shared-foundation workstream (see Dependencies).
- **No JSON Schema validator on any class path.** No `pom.xml` in the repository declares a JSON
  Schema validation library; `ar-tools` has `jackson-databind`, which parses JSON but does not
  validate it against a schema. See open question 9.

**Coordination.** Open PR #1264 (`qa/pdsl-20261208-122801`) moves the SAME autoencoder's stage order
into audio PDSL assets: it touches `engine/ml/.../audio/same_autoencoder.pdsl`, `.../audio/patch_transform.pdsl`,
`channel_projection.pdsl`, `SAMEAutoEncoder.java`, `ChannelProjectionAssetTest.java`,
`SAMEAutoEncoderAssetTest.java` and some docs. **This plan touches none of those.** Its fixtures are
`feed_forward.pdsl` (`swiglu_ffn`) and `PdslLoaderTest`, which #1264 does not modify.

## Approach

### 1. `PdslTrace` and its stage records (`domain/graph`, `org.almostrealism.dsl`)

`PdslTrace` is an ordered record of one processing run. It is a container of stage records; it holds
references to what the pipeline produced and derives everything it reports from them. It records, in
order:

1. **Source.** The document text and a label (the resource path or file name).
2. **Tokens.** For each `PdslToken`: type, value, line, column.
3. **Parse.** The `PdslNode.Program` and, per node, its span — start line/column (today's fields) and
   end line/column (new, see §2). Synthetic `InlineBlock` nodes keep the positions the parser gives
   them.
4. **Interpreted.** The definitions the interpreter sorted (layer/model/config/data/state names and
   their defining nodes), and the argument and data-block bindings in scope for the build (name →
   shape/kind; values are not recorded, per T6).
5. **Built.** Each `Block` produced for each statement, nested as built. Per block: input and output
   `TraversalPolicy`, its weight/parameter shapes, and the parse node it came from.
6. **Compiled** (only when compilation was requested). The `CompiledModel`'s forward/backward
   `OperationList` structure and, when an `OperationProfile` was supplied, the existing
   `OperationProfileNode` (operation names, and generated source via `OperationSource`).

Shape of the type (names indicative, to be finalised in review):

- `PdslTrace` with `getSource()`, `getTokens()`, `getParse()`, `getInterpreted()`, `getBuilt()`,
  `getCompiled()` (the last may be absent).
- Nested record types, each a plain immutable value with getters, no behaviour:
  `SourceStage`, `TokenRecord`, `ParseStage` (wraps the `Program` plus a node→span lookup),
  `InterpretedStage` (definition and binding records), `BlockRecord` (shapes, weight shapes, the
  owning node, and child `BlockRecord`s), `CompiledStage`.
- `BlockRecord` holds the parse node and the block it describes by reference, so a consumer can ask the
  node for its span and the block for its shapes without the trace duplicating either.

`PdslTrace` carries the serialisation of its own stages to the `pdsl-trace` payload as a method on the
type (not an external exporter): `PatternSystemManager`, which can produce MIDI events, owns its
`toMidiEvents(...)` method, and by the same rule the trace owns the method that renders its stages. The
entry point in `ar-tools` wraps that payload in the shared envelope (the envelope is not a
`domain/graph` concern).

The record types carry **no** `.evaluate()`/`.get()` calls and build **no** Producer graphs — they
read shapes (`TraversalPolicy`) and structure off already-built objects. They are orchestration
metadata, not computation.

### 2. End positions on parse nodes (`PdslNode`, `PdslParser`)

Add an end position to the `PdslNode` base class without changing any parse result:

- Add `endLine`/`endColumn` to `PdslNode`, defaulting to the start position (so a node whose end is
  never set reports a zero-width span at its start, never a wrong span). Expose `getEndLine()`/
  `getEndColumn()`. Because the subclass constructors already take `(…, line, column)` and are
  numerous, the end is set after construction through a package-private `spanTo(PdslToken last)` (or
  `setEnd(int,int)`) on `PdslNode` rather than threaded through every constructor — this keeps the
  change to the constructors at zero.
- In `PdslParser`, after each node is constructed, call `node.spanTo(previousToken)` where
  `previousToken` is the last token the production consumed (`tokens.get(pos - 1)`). The end column is
  that token's column plus its value length. A single helper on the parser (`span(node)` returning the
  node) wraps the `return` of each production, so the change is mechanical and localised.
- Synthetic `InlineBlock`s and any node the parser builds without a trailing token keep their start as
  their end (the default), which is correct — they occupy the span the parser already gave them.

**Why this does not change parse results.** The AST's node types, their fields, their values and their
nesting are untouched; `equals`/identity of nodes is unaffected (nodes compare by identity today). End
positions are pure additive metadata. The parser test (§7) asserts the tree built for a fixture is
structurally identical with and without the span-recording path exercised, and that spans, where set,
cover the production's tokens.

This change is always on (every node gets two ints), independent of whether a trace is attached. That
is deliberate and costs two ints per node; it is not part of the trace's "zero extra allocation when
off" guarantee, which concerns the trace's stage lists.

### 3. Attaching the trace through the loader seam (`PdslLoader`, `PdslInterpreter`)

- Add a `PdslLoader` constructor (and field) taking an optional `PdslTrace` alongside the registrar,
  e.g. `PdslLoader(Consumer<PdslInterpreter> registrar, PdslTrace trace)`, with the existing
  constructors delegating with `trace = null`. No static state.
- `parse(String)` (when `trace != null`) records the **source** and **tokens** stages from the lexer
  output and the **parse** stage from the `Program`. The token list is already in hand between
  `tokenize()` and `parse()`.
- **Resource loads.** Because `parseSingleResource` skips `parse(String)` on a `RESOURCE_CACHE` hit
  (see Current state), a traced loader must not take the cached path: when `trace != null`,
  `parseSingleResource` parses the resource text afresh through `parse(String)` and does **not**
  store the result in the cache (the untraced path is unchanged). Parsing is a pure function of the
  text, so the fresh `Program` equals the cached one structurally, and the trace's block→node links
  then point at the nodes of the program actually built. For a resource with `import`s, the source
  and tokens stages hold **one document per resource** (labelled by its normalised path), and each
  parse-node record names the document its span belongs to — a span alone is ambiguous across files.
- `newInterpreter(program)` passes the trace to the interpreter it constructs. `PdslInterpreter` gains
  an optional `PdslTrace` field (null by default).
- `PdslInterpreter`, when it has a trace, records the **interpreted** stage once its definition maps
  and the build's `ProgramScope`/`Environment` bindings are populated, and records the **built** stage
  as it builds:
  - `interpretBody` wraps each `interpretStatement(stmt, …)` call, and `interpretModelBody` wraps the
    handling of each statement in its own loop (it does not call `interpretStatement`), by
    snapshotting `block.getBlocks()` size (or `model.getBlocks()` size) before and after, attributing
    the blocks added in that window to `stmt`'s node (T5). Recursion into nested bodies — including a
    called user `layer`, whose `buildLayer` runs inside the caller's statement — records the nested
    `BlockRecord`s under their parent, which needs the trace to keep a stack of the record currently
    being filled (pushed on entry to a body, popped on exit). A `for`/`stack` statement re-enters the
    body loop on the **same** target block, so its window and its inner statements' windows both see
    the same new children. The innermost statement is the block's `node` (the schema's `node` is a
    single reference); the enclosing `for`/`stack` node is recorded on the block as its iteration
    context (loop variable value or stack member), not as a second owner.
  - Each `BlockRecord` reads `getInputShape()`/`getOutputShape()` off the block, and the weight/
    parameter shapes from the arguments and `WeightRef` resolutions the interpreter performed for that
    statement (shapes are known there; see the open question on enumerating weights off a built block).
- Every trace interaction in the loader and interpreter is behind `if (trace != null)`. With no trace
  the pipeline runs its existing path untouched.

**Verifying zero cost when off.** Three ways, in order of strength:
1. The equivalence test (§7) builds `swiglu_ffn` with and without a trace and asserts the two builds
   produce the same block structure and the same input/output shapes — the observable guarantee.
2. The existing PDSL suite (`PdslLoaderTest`, `FeedForwardAssetTest`, `PdslTutorialExamplesTest`,
   `PdslNestedLayerShapeTest`) passes unchanged, proving an untraced load is behaviourally identical.
3. By construction: every new allocation (stage lists, records) sits behind `trace != null`, so a null
   trace allocates nothing beyond the always-on end-position ints on nodes.

### 4. Capturing the compiled form

- The entry point (not the loader) decides whether to compile, because compilation is a model-level
  step outside the load. When the entry point builds a `Model`, it calls `model.compile(…)` and hands
  the resulting `CompiledModel` to the trace's `CompiledStage`.
- `CompiledStage` records the forward and backward `OperationList` structure (operation count and the
  nested operation tree) read off the `CompiledModel`.
- When the entry point compiles with an `OperationProfile`, the resulting `OperationProfileNode` is
  attached to the `CompiledStage` as-is — its operation names, its child tree, and its
  `getOperationSources()` generated source. This reuses the existing profile type that the `ar-tools`
  viewers already read; the trace does not re-model it.
- For a layer-only trace (no `Model`), the compiled stage is absent. That is expected and the schema
  marks it optional.

### 5. The launch entry point (`ar-tools`)

A class in the `tools` module (`ar-tools`, which already depends on `ar-ml` and `jackson-databind`)
with a `main(String[])`, following the pattern of the existing `ProfileAnalyzerCLI`/`HeapAnalyzer`
entry points. It is named for what it *is* (it produces a trace), e.g. `PdslTraceCommand` — not a
`…Exporter`/`…Writer` utility.

Inputs:
- A document: a `.pdsl` file path, or a bundled classpath resource (e.g. `/pdsl/feed_forward.pdsl`).
- An entry name and kind: a layer or model name defined in the document.
- An input shape (e.g. `1,512`), parsed to a `TraversalPolicy`.
- A small JSON **binding file**: argument names → shapes (and scalar values such as `epsilon`).
  Weights named by the binding are allocated **zero-filled** at their bound shapes (T6). The binding
  file carries structure, not checkpoints.

Behaviour:
- Builds a `PdslLoader(PdslExtension-registered primitives, trace)`, parses the document (resolving
  imports for the resource forms), builds the named layer or model with the bound args, and — for a
  model — compiles on the default backend (optionally with an `OperationProfile`).
- Writes `pdsl-trace.json`: the `PdslTrace`'s payload wrapped in the shared envelope, with
  `kind: "pdsl-trace"`, the `generated` stamp (commit, time, generator name), and the envelope's
  `nodes`/`edges`/`groups` derived from the stages (one group per stage; `becomes` edges linking each
  item to what it became in the next stage).
- Output path defaults to `docs/visualise/data/` (to be git-ignored, D6) or an explicit `--out`.
  Neither the directory nor its `.gitignore` entry exists on master today; if the shared-foundation
  work has not added them when this lands, this work adds the `.gitignore` entry itself.

The entry point owns the JSON binding parsing and the envelope wrapping; `PdslTrace` owns only its own
payload (§1).

### 6. The `pdsl-trace` payload schema (`docs/visualise/schema/`)

A JSON Schema fragment describing the `payload` object when `kind == "pdsl-trace"`. The envelope
schema itself is owned by task `b1931f50`; this plan contributes the payload fragment and references
the envelope. The payload is:

```json
{
  "document": { "label": "feed_forward.pdsl", "text": "…" },
  "stages": [
    { "id": "source",      "label": "Source" },
    { "id": "tokens",      "label": "Tokens",      "items": [ { "id": "tok/0", "type": "LAYER", "value": "layer", "span": [30,1,30,6] } ] },
    { "id": "parse",       "label": "Parse tree",  "items": [ { "id": "parse/swiglu_ffn", "kind": "LayerDef", "label": "swiglu_ffn", "span": [30,1,37,2] } ] },
    { "id": "interpreted", "label": "Interpreted", "items": [ { "id": "def/layer/swiglu_ffn", "kind": "layer" }, { "id": "bind/w1", "kind": "weight", "shape": [8,4] } ] },
    { "id": "built",       "label": "Built blocks","items": [ { "id": "block/0", "label": "rmsnorm", "inputShape": [1,4], "outputShape": [1,4], "weights": [[4]], "node": "parse/…", "children": [] } ] },
    { "id": "compiled",    "label": "Compiled",    "items": [ { "id": "op/forward", "label": "forward", "children": [] } ] }
  ]
}
```

- `span` is `[startLine, startColumn, endLine, endColumn]`.
- Each item's `id` is stable across runs: its stage plus its path within that stage (envelope rule).
- `becomes` edges in the envelope link, e.g., the `parse` item of a statement to the `built` block it
  produced, and a built block to its `compiled` operations.
- The `compiled` stage and any `weights`/`node` fields are optional; a layer-only trace omits
  `compiled`.
- The schema is versioned by the envelope's `schema` field, never by a number in a file name (D5).

### 7. Tests (`engine/ml`, next to `PdslLoaderTest`)

All tests extend `TestSuiteBase` and carry a `timeout`. They all live in `engine/ml`
(`ar-ml`), which is the lowest module that depends on both `ar-graph` (for `PdslParser`/
`PdslNode`/`PdslLoader`) and `ar-utils` (for `TestSuiteBase`). `domain/graph` itself has no
`src/test` tree and does not depend on `ar-utils`, so a `TestSuiteBase` test cannot live beside
the parser in `domain/graph` without a new module dependency, which is out of scope here.

- **Traced-vs-untraced equivalence** (`engine/ml`, next to `PdslLoaderTest`/`FeedForwardAssetTest`):
  trace `feed_forward.pdsl`'s `swiglu_ffn` with bound weight shapes, and build the same layer with no
  trace. Assert the two produce the same block structure and the same input/output shapes at every
  level. This is the non-invasiveness guarantee.
- **Stage presence and span coverage** (same class): assert every stage (source, tokens, parse,
  interpreted, built) is present; that each built block links to a parse node whose span **covers** its
  statement (the block for `rmsnorm` maps to the `rmsnorm(...)` statement node, the nested
  `product(...)` blocks to the `product` statement and its `InlineBlock` branches); and that the built
  shapes equal those of the untraced build (`[1,dim]` in, `[1,dim]` out, `[1,hidden_dim]` at the gated
  product).
- **Parser span test** (`engine/ml`, next to `PdslLoaderTest`): build a fixture's `Program` through
  `PdslParser` (directly, or via `PdslLoader.parse`), assert the tree is structurally identical to the
  pre-change tree (end positions add nothing to node values), and assert spans cover their productions.
  The parser under test is in `domain/graph`, but the test itself lives in `engine/ml` for the module
  reason given at the head of this section.

- **Schema validation of two bundled documents** (`ar-tools`, beside `ProfileAnalyzerCLITest` — it
  runs `PdslTraceCommand`, which lives in `ar-tools`, and `ar-ml` does not depend on `ar-tools`, so
  this test cannot live in `engine/ml`): run the entry point on
  one bundled **layer** (`feed_forward.pdsl` / `swiglu_ffn`) and one bundled **model** (a small
  transformer/LM model asset not touched by PR #1264), and validate each emitted `pdsl-trace.json`
  against the payload schema (and the shared envelope schema once available). Uses zero-filled weights
  from a bundled binding file. How the validation is performed is open (question 9): no JSON Schema
  validator is on any class path today.
- The existing PDSL suite is run unchanged as the behavioural-equivalence backstop.

Run these narrowly: `PdslLoaderTest`, the new trace test, `FeedForwardAssetTest`, and the parser test —
a bounded selection, never a module suite. Broad verification is CI's.

## Commit breakdown

The harness commits the working tree once; these are the logical phases to complete, left together in
the tree:

1. **End positions on parse nodes.** `PdslNode` end fields + `spanTo`, `PdslParser` span recording, and
   the parser span test. Self-contained; no trace yet.
2. **`PdslTrace` and the loader/interpreter seam.** The `PdslTrace` type and stage records in
   `org.almostrealism.dsl`, the loader constructor/field, the interpreter's optional trace and the
   block-diff linkage, all behind `trace != null`.
3. **The launch entry point in `ar-tools`.** `PdslTraceCommand` with `main`, JSON binding parsing,
   zero-filled weight allocation, model compilation, and envelope wrapping around the trace's payload.
4. **The `pdsl-trace` payload schema** in `docs/visualise/schema/`, referencing the shared envelope.
5. **Tests in `engine/ml`** (equivalence, stage presence, span coverage, parser spans) and the
   two-document schema validation in `ar-tools`, plus a bundled binding file.

## Success criteria

- `swiglu_ffn` traced: every stage present; every built block links to a parse node whose span covers
  its statement; traced shapes equal untraced shapes. (Acceptance from release plan §1.3.)
- The same holds when `feed_forward.pdsl` was already in `RESOURCE_CACHE` before the traced load
  (the source, tokens and parse stages are still present).
- An untraced build produces identical blocks and shapes to master; the existing PDSL tests pass
  unchanged.
- The entry point on one bundled layer and one bundled model writes `pdsl-trace.json` files that
  validate against the payload schema (and the envelope schema when available).
- `mcp__ar-build-validator__start_validation` is clean (checkstyle, code policy, test timeouts,
  duplicate code).

## Dependencies

- **Shared envelope schema** (task `b1931f50`, PR #1269): this plan references it and contributes the
  `pdsl-trace` payload fragment. If the envelope schema is not yet merged when this work lands, the
  payload fragment and tests validate against the payload shape alone, and a follow-up wires in the
  envelope reference. Work does not block on it.
- **No new Maven modules.** `ar-tools` already depends on `ar-ml` and `jackson-databind`; the entry
  point needs nothing new. `domain/graph` already has what `PdslTrace` needs.
- **PR #1264** must not be disturbed; fixtures chosen to avoid its files.

## Risks and open questions

Each is listed with a recommended answer.

1. **Enumerating a built block's weight/parameter shapes.** `Block` has no generic "list my weights"
   accessor; `Learning` is a marker with only `setParameterUpdate`. *Recommendation:* record weight and
   parameter shapes at the point the interpreter **resolves** them — the bound `producer(...)`
   parameters and `WeightRef` resolutions for each statement — where the shapes are already known,
   rather than reflecting them off the built block. The `built` stage then reports, per block, the
   shapes that fed it. If a block-level accessor is wanted later, that is a separate `Block`/`Tracking`
   enhancement, out of scope here.
2. **Block↔statement attribution for statements that add nothing or add many.** A `let` bound to an
   ordinary expression adds no block; a `let` bound to an inline block adds a `BranchBlock` through
   `block.branch()`; a `product`/`accum` adds one composite with nested children; a `for`/`stack` adds
   one block per iteration or member. *Recommendation:* the before/after child-count diff handles all
   of these — zero new children means the statement maps to no block (recorded as such), the inline
   `let`'s `BranchBlock` is attributed to the `let`, and a composite's children are recorded by
   recursion. Verify against `swiglu_ffn`, whose `product(...)` is the composite case; the test
   fixture should also cover an inline-block `let` and a `for`, which `swiglu_ffn` does not contain.
3. **Attaching a trace to a reused/cached loader.** A `PdslTrace` records one run; a loader reused
   across runs with a single trace would conflate them. *Recommendation:* make the trace a
   constructor-injected per-run field (T2); the entry point builds a dedicated loader per trace.
   Document that a traced loader is single-run.
4. **`RESOURCE_CACHE` and end positions.** The parse cache shares one `Program` across builds. End
   positions are set once at parse time and are immutable thereafter, so cache sharing is safe. *No
   change needed;* a test parses a cached resource twice and asserts identical spans. The cache does
   matter to the trace itself: a cache hit never reaches `parse(String)`, which is why §3 has a traced
   loader parse resources afresh. The equivalence test should therefore load `feed_forward.pdsl` as a
   resource **after** an untraced load of it has populated the cache, so it fails if the bypass is
   missing.
5. **Compiled stage cost and backend.** Compiling a model allocates real operations even with
   zero-filled weights, and some assets are large. *Recommendation:* keep the compiled stage opt-in at
   the entry point (compile only when asked), default the model fixture to a small asset, and run the
   schema-validation test at a modest size. The trace records structure only, so the default backend is
   fine (T7).
6. **Which bundled model to use as the second fixture.** Must be a `ModelDef` not touched by PR #1264
   and small enough to build/compile quickly with zero-filled weights. *Recommendation:* choose the
   smallest available transformer/LM model asset (e.g. a `transformer_block`/`llama2`/`qwen3`-family
   asset) at a tiny config; finalise in implementation after confirming it builds from a binding file.
7. **Tokens stage size for large documents.** A big document yields many token records. *Recommendation:*
   the tokens stage is a flat list of small records; acceptable for the bundled fixtures. If payload
   size becomes a concern for the visualiser, truncation/streaming is a visualiser-side concern
   (item 1.4), not this payload's.
8. **`InlineBlock` synthetic-node spans.** Parser-synthesised `InlineBlock`s have only a start.
   *Recommendation:* they keep start-as-end (the default), which the design explicitly accepts; the
   span-coverage test asserts coverage for the author-written statements, not the synthetic nodes.
9. **How the schema-validation test validates.** No module declares a JSON Schema validator, and
   agents may not add dependencies. The options are: (a) the project owner adds a validator
   dependency to `ar-tools` (test scope) before this work starts; (b) the test checks the emitted
   JSON's structure with `jackson-databind` against the fields the schema requires, and the schema
   file is validated separately (for example by a Python check in CI); (c) defer real validation to
   the visualiser workstream. *Recommendation:* (a) if the owner is willing, since the success
   criterion says "validate against the payload schema"; otherwise (b), with the success criterion
   reworded to match what the test actually checks. This needs a decision before implementation.
10. **Nested user-layer calls and the trace stack.** A statement that calls another PDSL `layer`
    builds the callee inside that statement (immediately, or when `addToBlock` applies the returned
    factory), and the callee's statements run their own body loop. *Recommendation:* the trace keeps
    a stack of the `BlockRecord` being filled, so the callee's records nest under the calling
    statement's block. `swiglu_ffn` does not exercise this — `rmsnorm`, `dense` and `silu` are
    built-ins (`PdslBuiltins`), not PDSL layers — so the span-coverage test needs a second small
    fixture in which one `layer` calls another, and asserts the callee's blocks nest beneath the
    calling statement with spans inside the callee's definition.
