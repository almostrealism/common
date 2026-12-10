---
status: completed
created: 2026-12-09
closed: 2026-12-10
tracker: [849f7861-abde-4d2f-8cc4-45e62dee2411]
---

# PDSL processing visualiser, first version: source → parse tree → built graph → compiled operations

**Tracker task:** 849f7861-abde-4d2f-8cc4-45e62dee2411. This is Stage 1 item 1.4 of the Common 0.79
objective "Concept visualisation for developer comprehension". The release plan is
`docs/plans/0.79/PLAN.md` on `plan/common-0.79` (PR #1260). Its sections "1.4 PDSL visualiser v1",
"PDSL visualiser design", "Scale and performance" and "Accessibility", and its decisions D1–D14, are
settled; this plan builds on them and does not reopen them. D14 (source links from an unpushed or
modified checkout) was added to the release plan after this plan's first draft. How this plan
follows it, and the gap it exposes in the foundation, are in
[Source links and D14](#source-links-and-d14).

The task depended on two pieces that were unmerged when this plan was drafted; both have since
merged to master and are present on this branch, so phase 1 proceeds directly against them with no
branch merge needed. This plan was written against their code as it stood on their branches:

| Dependency | Branch / PR | What this plan uses from it |
|---|---|---|
| Visualisation foundation (task b1931f50) | `project/visualise-foundation`, PR #1269 | `docs/visualise/shared/` (`viewer.js`, `envelope.js`, `chrome.js`, `chrome.css`, vendored three.js), `docs/visualise/schema/envelope.schema.json`, `tools/mcp/common/visualise_schema.py`, `scripts/check-visualisation-data.py`, `.gitignore` for `docs/visualise/data/` |
| PDSL trace hook (task 0fde4aab) | `project/pdsl-trace-hook`, PR #1273 | `PdslTrace` (`domain/graph`, `org.almostrealism.dsl`), end positions on `PdslNode`/`PdslToken`, `PdslTraceCommand` (`tools`, `org.almostrealism.ui`), `docs/visualise/schema/pdsl-trace-payload.schema.json` |

Open PR #1275 (mixture-of-experts routing) changes the PDSL parser, interpreter and nodes. Its
effect on the trace is covered in [Effect of PR #1275](#effect-of-pr-1275-mixture-of-experts-routing).

## Outcome

After generating the sample traces and serving `docs/`, a developer opens
`http://localhost:8000/visualise/pdsl/` and:

1. Picks a trace from a list of pre-generated samples, or opens any `pdsl-trace` file from disk.
2. Sees the document's processing as five planes receding front to back: **source and tokens →
   parse tree → interpreted definitions and bindings → built block graph (boxes sized by output
   shape, data-flow edges) → compiled operations**. Threads connect an item to what it became in
   the next plane.
3. Clicks `product(...)` in the source panel of the `swiglu_ffn` trace. The selection highlights
   the product's parse node, the interpreted definition and bindings it reads, the built product
   block (output shape `[1, 8]`, which is `[1, hidden_dim]` at the sample's dimensions), and the
   operations it compiled to. The details panel shows the block's input and output shapes, weight
   shapes, the definition it came from and, for an operation, its name and generated source.
4. Can do all of this without the 3-D view: the stage stepper walks every stage, the per-stage
   outline lists every item, the details panel shows shapes for every built block, and everything
   is keyboard operable.
5. Opens the trace of a document with a parse error. It loads, shows the stages that were reached,
   and marks the error at its source position.

Nothing is wired into CI. The visualiser is static files under `docs/visualise/pdsl/` with no build
step (D2). Trace data is generated on demand into the git-ignored `docs/visualise/data/` (D6).

## Decisions

The release plan's D1–D14 stand. The decisions below are this plan's own, taken below the release
plan's level. Overrule any of them in review and the affected phase changes with it.

| # | Question | Decision | Why |
|---|---|---|---|
| V1 | Where are trace positions computed? | **In the exporter, in Java**: a new `PdslTraceEnvelope` type in `tools` (`org.almostrealism.ui`) builds the envelope's groups, nodes, edges and positions from a `PdslTrace`. `PdslTraceCommand` constructs it and writes it. | D9 puts layout in the exporter, so the browser only renders. A developer running the launch command directly must get a file the viewer loads; a Python post-pass would leave that file unloadable. `PdslTraceEnvelope` *is* the envelope of one trace. It replaces the private `collectGraph`/`addNode` helpers now in `PdslTraceCommand`. It is not a helper class. |
| V2 | How are the planes laid out? | **Source-aligned for the front three planes, flow-aligned for the built plane, outline for the compiled plane.** See [Spatial layout](#spatial-layout). | Parse nodes and interpreted definitions sit directly behind the text they came from, so threads from source to parse run straight back along Z. The built graph is about data flow, not text, so it gets its own left-to-right flow layout. |
| V3 | What does a click in the source panel select? | The **smallest parse item** whose span covers the caret. Tokens are selectable from the 3-D view and the outline, but not from a source click. | A token carries no meaning of its own; the statement or expression it belongs to does. The release plan's "smallest item covering it" is read over the parse stage, which is what makes the `product(...)` acceptance land on the product statement. |
| V4 | What is "highlighted" on a selection? | The item's **lineage**, computed in `trace.js` as follows. Let *S* be the selected item plus its `contains` descendants. The lineage is *S*; every item reachable from *S* by following `becomes` edges **forward only**; every item reachable from *S* by following them **backward only**; the interpreted definition of the parse definition that encloses any parse member; and every binding with a `reads` edge into a parse member. The two walks never change direction, so a statement does not pull in its siblings through a shared ancestor. The lineage is drawn bright, with its threads, and the rest is dimmed. | A selection's meaning is its history through the pipeline. The shell's default focus, the N-hop neighbourhood, would pull in unrelated siblings through `contains` edges. A walk that may reverse direction would do the same through the definition, which every statement of a layer shares. |
| V5 | How does the app use the shell? | Through the shell's public API only, with **small additive options** (S1–S6 below) on `viewer.js` and `chrome.js`. Existing callers (`docs/visualise/shared/demo.html`, the concept explorer) are unchanged by default. | The release plan allows touching `docs/visualise/shared/` for shared-component fixes. An app must never reach past the shell into three.js. |
| V6 | What do the samples cover? | `swiglu_ffn` (from `feed_forward.pdsl`, compiled through a one-layer model), one **model** sample with no `import`, and one **parse-error** sample. The model sample and the error sample are documents committed under `docs/visualise/pdsl/samples/`. | `PdslTrace.toPayload` renders a single document. Every bundled model in `engine/ml` imports another document (`llama2.pdsl` imports `transformer.pdsl`), so its spans would point into text the panel does not show. Imported documents wait for per-document attribution (task 8aa94dc5). |
| V7 | How are compiled operations linked to built blocks? | By **order-preserving attribution recorded by the exporter** (addition A6). An operation that cannot be attributed is shown as *unattributed*, never guessed. | No interface exposes a block-to-operation mapping, and layer names repeat (`LayerFeatures.dense` names every dense layer `"dense <size>"`), so matching names alone would mislink. |
| V8 | Where does the app's non-DOM logic live? | In `docs/visualise/pdsl/trace.js`, a DOM-free ES module that runs under Node. | It can then be tested without a browser, as `envelope.js` is in the foundation. |

## What exists today (verified on the dependency branches)

### The shell (PR #1269)

- `envelope.js`: `checkEnvelope(data)` requires `schema === "almostrealism-visualise"`, the seven
  top-level keys, and an `[x, y, z]` `position` on every node. `new Envelope(data)` indexes the
  data: `get`, `isNode`, `ancestors`, `nodesUnder`, `edgesOf(id, kinds)`,
  `neighbourhood(id, depth)` and `search`. `loadEnvelope(url)` fetches and wraps.
- `viewer.js`: `createViewer(canvas, {labelLayer, colourOf})` returns `available`, `reason`,
  `setGroups`, `setNodes`, `setEdges`, `onPick`, `flyTo(id)`, `setFocus(id, ids)`, `clearFocus`
  and `dispose`.
  - There is one `InstancedMesh` per glyph kind, and a GPU id-colour pick pass.
  - `GLYPHS` is a fixed table keyed by the concept-graph kinds; an unknown kind draws as a cube.
  - Every instance has uniform scale 1, or 1.8 when focused.
  - Edges are drawn only between ids in the focus set, all in one colour.
  - Labels are drawn only for the focus set, capped at 40.
  - Camera moves become cuts under `prefers-reduced-motion`.
  - Without WebGL2 it returns an inert viewer with `available: false` and a `reason` string.
- `chrome.js`: `createChrome(parts, envelope, viewer, {repoUrl, depth})` provides search, a
  breadcrumb, back/forward, a details panel, a legend/minimap and an `aria-live` region.
  - It returns `{select}`. It also exports `repoLink(base, commit, path, line)` and
    `conceptEntries`.
  - The legend imports `GLYPHS` and `LAYER_COLOURS` directly from `viewer.js`, not from the viewer
    instance.
  - The details body is concept-specific: package, supertypes and subtypes over
    `extends`/`implements`, and concept-map entries.
  - Focus on selecting a node is `envelope.neighbourhood(id, depth)`. Selecting a group focuses
    `envelope.nodesUnder(id)`.
  - `repoLink` links at `generated.commit`, falling back to `master` only when the commit is
    `unknown`. It does not implement D14 (see [Source links and D14](#source-links-and-d14)).
- `envelope.schema.json`: the envelope `kind` is an enum of `concept-graph` and `pdsl-trace`.
  `generated` requires exactly `{commit, at, by}`, with `additionalProperties: false`, and
  `commit` must match `^([0-9a-f]{7,40}|unknown)$`. A node requires `source`, which may be `null`.
  The edge `kind` is an open string.
- `visualise_schema.py`: `validate_envelope` selects `<kind>.schema.json`, so a `pdsl-trace`
  envelope needs **`pdsl-trace.schema.json`**. Until that file exists, every `pdsl-trace`
  envelope is reported as "no schema for kind 'pdsl-trace'". It implements only a keyword subset
  (`$ref`, `type`, `const`, `enum`, `required`, `properties`, `additionalProperties`, `items`,
  `prefixItems`, `minItems`, `maxItems`, `minLength`, `pattern`, `minimum`, `allOf`, `anyOf`) and
  raises `UnsupportedKeyword` on anything else. `envelope_integrity` checks id uniqueness, group
  parents and edge ends.
- `docs/visualise/payloads/README.md` already names `../schema/pdsl-trace.schema.json` as the
  `pdsl-trace` schema.
- Launch: `python3 -m http.server --directory docs 8000` (`docs/visualise/README.md`).

### The trace (PR #1273)

- `PdslTrace` is attached through `new PdslLoader(registrar, trace)`. `toPayload()` returns
  `{document: {label, text}, stages: [...]}`, with stage ids `source`, `tokens`, `parse`,
  `interpreted`, `built` and (model only) `compiled`.
  - `source`: no items. The text is in `payload.document.text`.
  - `tokens`: `{id: "tok/<i>", type, value, span}`, flattened across every parsed document.
  - `parse`: **top-level definitions only**: `{id: "parse/<name>", kind, label, span}`. There are
    no statement or expression items yet (follow-up task 7a04eaa4).
  - `interpreted`: definitions `{id: "def/<kind>/<name>", kind, label}` and bindings
    `{id: "bind/<name>", kind, shape?}`. Neither carries a span.
  - `built`: `{id: "block/<i>[/<j>…]", label, inputShape, outputShape, weights, node: span,
    children}`.
    - The label is the called function's name for an expression statement, else the statement
      class name (`ProductStatement`, `ForStatement`, …).
    - A loop records one child per iteration. A multi-block statement reports its shapes from its
      first block to its last.
  - `compiled`: `{id: "op[/<i>…]", label, source?: [{code, argumentKeys?, argumentNames?}],
    children}`, rendered from the `OperationProfileNode`. Nothing links an operation to a block.
- For `swiglu_ffn` at `dim 4`, `hidden 8` (the `PdslTraceTest` fixture), the built stage is three
  top-level records:
  - `block/0` `rmsnorm` `[1,4]→[1,4]`;
  - `block/1`, the product, `→[1,8]`, whose children are the inline blocks' `dense`, `silu` and
    `dense` records, all inside the product's span (feed_forward.pdsl lines 32–35);
  - `block/2` `dense` `→[1,4]`.

  The parse stage has six items, one per definition in the document. The interpreted stage has
  those six definitions and five bindings.
- `PdslTraceCommand --document --entry --kind layer|model --input --bindings [--out]`:
  - It writes `docs/visualise/data/pdsl-trace.json` by default.
  - Only `--kind model` compiles: the model is compiled with an `OperationProfileNode` assigned to
    the hardware, so generated source is captured.
  - A bindings file maps a name to `{"shape": [...]}` (a zero-filled weight), a number or a
    boolean.
  - `parseOptions` reads every `--name` as taking the next argument as its value, so there are no
    valueless flags today. A bare `--compile` followed by `--input 1,4` would read `--input` as
    the value of `compile` and drop `1,4`.
  - It is launched as `mvn -q exec:java -pl tools -Dexec.mainClass=org.almostrealism.ui.PdslTraceCommand -Dexec.args="..."`,
    the same way as `ProfileAnalyzerCLI` in `docs/internals/profiling.md`.
- **The envelope it writes does not match the foundation's envelope** (`PdslTraceCommand.envelope`):

  | Field | Written today | Required by `envelope.schema.json` |
  |---|---|---|
  | `schema` | `"pdsl-visualise"` | `"almostrealism-visualise"`; `checkEnvelope` throws on anything else |
  | `generated` | `{generator, time, document}` | `{commit, at, by}` |
  | groups | `{id, label}` | also `kind` and `parent` |
  | nodes | `{id, group, label}` | also `kind`, `position`, `attrs`, `docs` and `source`; `checkEnvelope` throws "has no [x, y, z] position" |
  | edges | `{from, to, relation}` | `kind` instead of `relation`; `additionalProperties: false` |
  | payload schema | `pdsl-trace-payload.schema.json`, payload only | `pdsl-trace.schema.json`, `allOf` the envelope |
  | edges written | `becomes` from each parse *definition* whose span contains a built record's span, and `contains` from a built record to its children | (no constraint beyond the field names) |

  Today, **no trace file the command writes can be opened by the shell.** Fixing this is addition A1.
- On a parse error, `trace()` throws and nothing is written. `PdslParseException` has no structured
  position. The parser's `error()` puts "at line N, column M" in the message text only. The
  lexer's two throws use "at N:M", and the interpreter formats its own messages. The interpreter
  also throws `PdslParseException` for interpretation failures (for example, every check in #1275's
  `interpretMixture`), so the exception type does not say which stage failed.
- **Expression spans are incomplete.** `PdslParser.span(node)` sets a node's end from the last
  token consumed, but only the node a production returns is wrapped:
  - In a left-associative chain (`a + b + c`) or a postfix chain (`x.f.g`, `m.proj(y)[0]`), the
    inner nodes are never passed to `span()`, so their end equals their start.
  - A `BinaryOp` starts at its operator token and a `Subscript` at its `[`, so even the outer
    node's span does not cover its left operand.

  Today only definition spans and statement spans are read, so nothing notices. A3 reads every
  expression span, and depends on a node's span covering its children's.
- A real sample could not be generated in this planning session: the job's guard forbids a second
  checkout, and this branch does not yet contain #1273. The payload above is read from
  `PdslTrace.toPayload`, `PdslTraceCommand` and the assertions in `PdslTraceTest` and
  `PdslTraceCommandTest`. Phase 1 starts by generating the real `swiglu_ffn` trace and checking it
  against this description.

## Additions the visualiser needs

Each item is small and named, and says which branch it belongs on. "This branch" means
`project/pdsl-visualiser`, after #1269 and #1273 have merged to master and master has been merged
in. If either is still open when implementation starts, merge its branch into this one instead.
The two branches touch disjoint files except `.gitignore`. Both add a `docs/visualise/data/` line,
in different places and under different comments, so the merge does not conflict but leaves the
entry twice; keep one.

### Trace side (Java)

| # | Addition | Branch | Detail |
|---|---|---|---|
| A1 | **Envelope conformance** | **`project/pdsl-trace-hook` (PR #1273), before it merges.** It is a defect against #1273's own acceptance ("writes trace files that validate against the schema"). It moves to this branch only if #1273 merges without it. | Write `schema: "almostrealism-visualise"`; `generated: {commit, at, by}`, with `commit` taken from a new `--commit <sha>` option (default `"unknown"`) and `by: "PdslTraceCommand"`; groups with `kind: "stage"` and `parent: null`; nodes with every required field (`position` may be `[0,0,0]` until A2 lands, and `source` is `null` until A2 lands); edges with `kind`. `generated.at` must be UTC (`Instant.now().toString()` already is). `dirty`/`published` (D14) are not written while the foundation schema forbids them; see [Source links and D14](#source-links-and-d14). Rename `pdsl-trace-payload.schema.json` to `pdsl-trace.schema.json`: an `allOf` of `envelope.schema.json` that constrains `kind` to `pdsl-trace` and puts the current payload definition under `properties.payload`, staying within the `visualise_schema.py` keyword subset. |
| A2 | **`PdslTraceEnvelope` with layout and typed edges** (V1) | This branch | A new class in `tools` (`org.almostrealism.ui`), constructed from a `PdslTrace` (and its payload map). It owns groups, nodes, edges and the deterministic positions of [Spatial layout](#spatial-layout). It replaces `PdslTraceCommand.collectGraph`/`addNode`/`spanContains`. Edge kinds: `becomes`, `contains` (parent → child within a stage), `flows` (data flow in the built plane) and `reads` (binding → the parse items that name it). The `becomes` edges are exactly these:<br>• token → the smallest parse item covering it;<br>• parse definition → interpreted definition;<br>• parse statement → the built record whose `node` span equals the statement's span;<br>• built record → each operation attributed to it (A6).<br>The parse → built edge skips the interpreted plane, because the interpreter keeps no per-statement record (R3). It replaces today's edge from the enclosing parse *definition* to every built record. Node `attrs` carry what the details panel shows: span, shapes, weights, statement kind, iteration index, `hasSource`. Node `source` is `{path, line}` when a new `--source-path` option gives the document's repository-relative path, and `null` otherwise (the field is required). |
| A3 | **Statement- and expression-level parse items** | This branch; this *is* follow-up task 7a04eaa4, which should be moved into this release and closed by this work | `PdslTrace.toPayload` recurses from each definition into its parameters, statements, inline blocks and expressions. Each item is `{id, kind, label, span, children}`. Ids are paths: `parse/<def>/<stmtIndex>/<childIndex>…` for statements and what they contain, and `parse/<def>/param/<name>` for parameters. Parameters therefore never shift statement indices, and `parse/swiglu_ffn/1` is the product statement. The definition-level id `parse/<def>` is unchanged. **Spans first:** `PdslParser` must give every expression node a span that covers its children (see [What exists today](#the-trace-pr-1273)). That means spanning the inner nodes of left-associative and postfix chains, and starting `BinaryOp` and `Subscript` at their left operand rather than at the operator or `[`. Moving a node's start also moves the `getLine()`/`getColumn()` that error messages read. Choose between that and a separate span start, and check `PdslParserSpanTest` for anything that depends on the current start. Labels: the function name for a `FunctionCall`, the identifier for an `Identifier`/`WeightRef`, the keyword for a statement. The release plan's design requires this ("the expression nodes under them"), and so does the `product(...)` acceptance. |
| A4 | **Spans on interpreted definitions; a document count** | This branch | The definition item gains `span` (`DefinitionRecord.getNode()` is already held). Bindings gain `param`, the span of the entry definition's `Parameter` of that name, when one exists. The payload gains `documentCount` (`documents.size()`), so the app can warn when a trace spans imported documents whose spans it cannot place (until task 8aa94dc5). |
| A5 | **Trace through a parse or interpretation error** | This branch | `PdslParseException` gains optional `line`/`column` fields, set by `PdslParser.error()` and the lexer's two throws, with the message unchanged. `PdslTrace.recordError(stage, message, line, column)` records the failure. The stage comes from the phase in which the failure was caught (lexing and parsing in `PdslLoader.parse`, interpretation and building in `buildLayer`/`buildModel`, compiling in the command), never from the exception type, because the interpreter throws `PdslParseException` too. `toPayload` emits `error: {stage, message, span}` and only the stages reached. `PdslTraceCommand` catches the failure, writes the envelope anyway, logs the error, and exits **2** ("trace written; the document failed"), which is distinct from 1 (bad arguments or I/O). The payload schema gains the optional `error` object. An interpreter error with no position carries the span of the statement being interpreted (the innermost open trace frame). |
| A6 | **Compile a layer; attribute operations to blocks** (V7) | This branch | `parseOptions` learns valueless flags: a `--name` followed by another `--name`, or by nothing, is `true`. Without this, `--compile --input 1,4` misparses. `--compile` with `--kind layer` wraps the built block in a one-block `Model` at the input shape and compiles it exactly as the model path does (one shared method; no second compile path). This is needed because the acceptance asks for the operations `swiglu_ffn` (a layer) compiled to. Attribution: the exporter walks the profile's operation tree in pre-order alongside the leaf built records in build order, and assigns each operation subtree to the next record it matches. The matching rule is fixed in phase 1 from a real `swiglu_ffn` profile (see R2). An unmatched subtree gets `attrs.attributed: false` and no `becomes` edge. |
| A7 | **Object bindings** | This branch | In the bindings file, a JSON object without `"shape"` binds a `Map` of its converted fields. `PdslInterpreter.evaluateFieldAccess` already reads a `Map`, which is how a `settings.dim`-style config parameter is supplied. This lets later samples (and developers' own documents) bind config-style parameters. |

### Shell side (`docs/visualise/shared/`, this branch)

Every addition is an option or a new method. Defaults keep today's behaviour, so `demo.html` and
`test_visualise_demo.py` are unaffected.

| # | Addition | Detail |
|---|---|---|
| S1 | `createViewer(canvas, {glyphs})` | An app-supplied glyph table merged over `GLYPHS`, so trace kinds get their own shapes instead of the cube fallback. The legend reads the merged table. The chrome imports `GLYPHS` from the module today, so the viewer must expose the merged table (for example as `viewer.glyphs`, and on the inert viewer too) and the legend must read it from there. |
| S2 | `createViewer(canvas, {sizeOf})` | `sizeOf(node) → [sx, sy, sz]`, a non-uniform per-instance scale; focus multiplies it. This sizes built boxes by output shape. |
| S3 | `createViewer(canvas, {edgeStyle})` | `edgeStyle(kind) → {colour, dashed}`, so threads are drawn per kind and colour is never the only carrier (dashed `becomes`, solid `flows`). |
| S4 | `viewer.setRegions(regions)` | Translucent, outlined boxes (`{id, label, min, max, kind}`), drawn under the glyphs and not pickable. Used for stage planes, for nested built containers, and for the summary plane of a far stage (LOD). |
| S5 | `createChrome(..., {focusOf, details, groupColour})` | `focusOf(id) → Set` replaces `neighbourhood(id, depth)` for nodes (V4); a group selection (a stage plane) keeps `nodesUnder(id)`. `details(id) → Node \| null` replaces the default details body when it returns a node. `groupColour(group)` colours the legend/minimap (stages instead of layers). |
| S6 | `chrome.onSelect(handler)` | Called after every selection from any source (pick, search, history), so the app can sync the source panel, stepper, outline and URL. |

## Producing and loading a trace

### The launch command (developer)

Build once, then trace any document:

```
mvn install -DskipTests -pl tools -am
mvn -q exec:java -pl tools \
  -Dexec.mainClass=org.almostrealism.ui.PdslTraceCommand \
  -Dexec.args="--document /pdsl/feed_forward.pdsl --entry swiglu_ffn --kind layer --compile \
               --input 1,4 --bindings docs/visualise/pdsl/samples/swiglu_ffn.bindings.json \
               --source-path engine/ml/src/main/resources/pdsl/feed_forward.pdsl \
               --commit <sha> --out docs/visualise/data/pdsl/swiglu_ffn.json"
```

`--compile`, `--source-path` and `--commit` are additions A6, A2 and A1. Without `--out`, the
command writes `docs/visualise/data/pdsl-trace.json`, which the visualiser can open by URL (below).

### Sample traces (`scripts/generate-pdsl-samples.py`)

- `docs/visualise/pdsl/samples/samples.json` lists the samples:
  `{name, label, document, sourcePath, entry, kind, compile, input, bindings}`.
- `generate-pdsl-samples.py` runs the launch command once per sample:
  - The commit comes from `git rev-parse HEAD` in a checkout; otherwise it is `unknown`.
  - Each trace is written to `docs/visualise/data/pdsl/<name>.json` and validated with
    `visualise_schema.validate_envelope`.
  - Finally it writes `docs/visualise/data/pdsl/index.json` (`[{name, label, file, error?}]`).
- Exit codes: 0 when every trace is written and valid; 1 when a trace is invalid or a non-error
  sample fails; 2 when the `ar-tools` build is missing. It then prints the `mvn install` line
  above.
- The error sample must exit the command with 2 (A5). Any other result fails the script.
- `--only <name>` regenerates one sample.
- `--dry-run` prints the command line for each sample and runs nothing (used by
  `test_generate_pdsl_samples.py`).

| Sample | Document | Entry | Notes |
|---|---|---|---|
| `swiglu_ffn` | `/pdsl/feed_forward.pdsl` | layer `swiglu_ffn`, `--compile`, input `1,4` | Bindings `norm_weights [4]`, `w1 [8,4]`, `w2 [4,8]`, `w3 [8,4]`, `epsilon 1e-5`. The acceptance sample. |
| `gated_ffn_model` | `docs/visualise/pdsl/samples/gated_ffn_model.pdsl` | model `gated_ffn_model`, input `1,4` | A small model with no import: `rmsnorm`, a `product` of two inline blocks, a residual `accum`, and a `for` loop of two `dense` + `relu` stages. It covers branch, accum, product and loop structure in one compiled model (V6). The loop body reuses one square weight (`dense(w_loop)` with `w_loop [4,4]`, as `looped_projection` in `trace_fixtures.pdsl` names its loop body's weights as parameters): a bindings file binds one tensor per name, and neither today's format nor A7 can bind a list for the loop variable to index. |
| `parse_error` | `docs/visualise/pdsl/samples/parse_error.pdsl` | layer `broken` | A layer whose second statement is missing its closing `)`. The command writes the trace and exits 2. |

`scripts/check-visualisation-data.py` gains the PDSL half that the release plan (D8) describes.
When the `ar-tools` build is present, it regenerates the samples into a temporary directory and
validates them. Otherwise it reports "PDSL samples skipped: ar-tools not built" and does not fail.

### Loading in the app

- **Sample list.** The app fetches `../data/pdsl/index.json` and offers each sample in a
  `<select>`. If the index is missing, the page shows the one-line generation command instead of an
  empty list.
- **By URL.** `?src=<path>` loads any same-origin relative path, e.g.
  `?src=../data/pdsl-trace.json` for the command's default output. An absolute or cross-origin
  `src` is refused with a message.
- **From disk.** An `<input type="file">` (also a drop target) reads the file with `FileReader`.
  The result goes through `JSON.parse` and the shell's `Envelope` constructor, which runs
  `checkEnvelope`, so a hand-picked file gets the same checks as a fetched one.
- **Load errors.** A malformed file, wrong `schema` or wrong `kind` is reported in the status
  region with the reason, and the previous trace stays loaded. A trace carrying `payload.error` is
  *not* a load error (see [Errors](#errors)).

## Spatial layout

Planes are perpendicular to Z, one per plane, receding from the viewer: plane *k* sits at
`z = −k·Δz`, with `Δz = 60`. Units are those of the envelope's `position`. All positions are a pure
function of the payload, with no randomness and no clock, so a regenerated trace puts every item in
the same place (D9).

| Plane | Stages | Layout | Glyph (S1) |
|---|---|---|---|
| 0 | `source`, `tokens` | **The page.** Token *t* sits at `x = (column − 1)·cw`, `y = −(line − 1)·lh`, with `cw = 0.6`, `lh = 1.6`: a monospaced page that mirrors the source panel. Tile width = `(endColumn − column)·cw`. | flat tile |
| 1 | `parse` | **Relief behind the text.** A parse item sits behind the centre of its span: `x` = centre column, `y` = its start line, on plane 1's page. Its depth in the tree pushes it further back: `z = z₁ − depth·Δd`, with `Δd = 3`. Nodes that share a span (an `ExpressionStatement` and its `FunctionCall`) are therefore separated in depth, not overlapped. | definition: tall prism; statement: octahedron; expression: sphere; `InlineBlock`: ring |
| 2 | `interpreted` | **Definitions behind their source.** Each definition sits at the start line of its parse definition (A4 span), in a left column. The entry definition's bindings sit in a column to its right, at the lines of their `Parameter` declarations, or stacked under the definition when there is no parameter span. | definition: prism; binding: cylinder, with the weight shape in its label |
| 3 | `built` | **Data flow, left to right.** Top-level records run along `x` in build order. A container record (product, branch, concat/accum blocks, `let` inline branch, mixture) stacks its parallel paths along `y`; loop iterations (for, stack) continue along `x`. A container is drawn as a region (S4) enclosing its children, plus an entry glyph at its left edge. A box's size (S2) shows its output shape: height `1 + log₂(last axis)`, depth `1 + log₂(product of the other axes)`, fixed width. The exact shape is in the label and the details panel. | box |
| 4 | `compiled` | **Operation outline.** Pre-order index *i* at `y = −i·1.2`; tree depth *d* at `x = d·3`. | operation: cube; operation with generated source: dodecahedron |

- **Between planes.** `becomes` threads are the four kinds listed under A2:
  - token → smallest covering parse item;
  - parse definition → interpreted definition (bindings join separately, through `reads` edges
    into the parse items that name them);
  - parse statement → the built record whose `node` span equals the statement's span;
  - built record → its attributed operations (A6).

  Planes 0–2 share line positions, so the front threads are nearly straight along −Z. The built
  and compiled planes are not text-aligned, so their threads are diagonal. This is accepted; the
  stepper frames one plane at a time.
- **Plane frames.** Each plane is a region (S4) titled with its stage label, so the 3-D view always
  says where you are.
- **Paths inside a container.** `PdslTrace` records a container's children flattened in build
  order. The exporter (A2) groups them into paths: a child belongs to the `InlineBlock` parse item
  whose span covers it (A3), and children covered by no inline block are sequential. `flows` edges
  link consecutive records on a path; for a container, they link its entry to each path's first
  record and each path's last record to the next sibling.
- **Loop iterations.** A `for`/`stack`/mixture record has one child per body statement per
  iteration. The iteration index is `childIndex ÷ bodyStatementCount`, recorded as
  `attrs.iteration`.

## The stepper and the outline

- **The stage stepper** is a `<nav aria-label="Processing stages">` holding an `<ol>`: one button
  per stage present in `payload.stages` (Source, Tokens, Parse tree, Interpreted, Built blocks,
  Compiled), plus Previous/Next buttons.
  - The current stage has `aria-current="step"`.
  - Each step shows its item count.
  - Stepping calls `viewer.flyTo(stageGroupId)`, a cut under reduced motion, and sets far stages to
    their summary region. Every plane more than one step away keeps its frame region but has its
    glyphs dimmed and unlabelled (the release plan's "summary plane").
  - Keys: ←/→ when the stepper has focus; `[`/`]` anywhere outside a text input.
- **The outline** sits under the stepper: the current stage's items as a nested list of buttons
  (`role="tree"` with `treeitem`s). ↑/↓ move between siblings, ← to the parent, → to the first
  child, Enter selects. The outline is how the stage's items are reached without the 3-D view.
  For a large stage, children beyond the first 200 are behind a "show N more" button.
- When the selection changes (S6), the stepper moves to the selected item's stage, and the outline
  expands to it and scrolls it into view.
- On a trace with an error, the stepper ends at the stage that failed, with an **Error** step that
  selects the error.

## Linked selection: source panel ↔ 3-D

- **The source panel** is a `<pre>` holding `payload.document.text`. Each token is a `<span>` with
  `data-item="tok/<i>"`, built from the token spans; comments and whitespace stay plain text. It
  has a line-number gutter and is a single tab stop.
- **Source → item.**
  - A click, or the end of a text selection, is converted to `(line, column)`.
  - `trace.js` `smallestCovering(stage="parse", line, column)` finds the smallest parse item whose
    span covers it (V3). For a selection, it finds the smallest parse item covering the whole
    selection.
  - That item is passed to `chrome.select(id)`.
  - With the keyboard: the arrow keys move a token cursor (a highlighted token with
    `aria-activedescendant`), and Enter selects as a click would.
- **Item → source.** On every selection (S6), the panel highlights the spans of the lineage
  (V4):
  - The selected item's own span is marked strongly (background plus outline).
  - The spans of its other parse-stage lineage members are marked lightly.
  - The panel scrolls the main span into view.
  - Items without a span (operations, built records with no node) highlight the span of the
    nearest ancestor along `becomes` that has one.
- **3-D ↔ item.**
  - A pick calls `chrome.select` (already wired by the shell).
  - `focusOf` (S5) returns the lineage, so the viewer brightens and threads exactly the items the
    source panel marks.
  - The label cap (40) shows the lineage's labels first.
- **Acceptance walk-through (`swiglu_ffn`).**
  1. A click on `product` (line 32) selects the parse item for the `ProductStatement` spanning
     lines 32–35.
  2. Its lineage (V4) holds:
     - the tokens inside the span, including `product`;
     - the interpreted definition `def/layer/swiglu_ffn`, as the definition that encloses it;
     - the bindings `bind/w1` and `bind/w3`, through `reads` edges into the identifiers inside the
       span;
     - the built record `block/1` (`outputShape [1, 8]`), reached through the `becomes` edges of
       the statement and of the inline-block statements under it, with its child records;
     - the operations attributed to `block/1` and its children.

     It does not hold `block/0`, `block/2` or `bind/w2`.
  3. All of these are highlighted in the 3-D view and in the source panel, and the details panel
     shows the product statement.

## The details panel

Rendered by the app's `details(id)` (S5) into the shell's details section. It shows the selected
item's stage, kind, label and id, then by stage:

| Stage | Shows |
|---|---|
| tokens | type, value, `line:column–line:column` |
| parse | node kind, span, the definition it belongs to; links to its children and to what it became |
| interpreted | definition kind and name; for a binding, its kind (`weight`/`producer`/`scalar`/`weights`/`value`) and shape |
| built | **input and output `TraversalPolicy`** (e.g. `[1, 4] → [1, 8]`), weight/parameter shapes, the statement kind, the PDSL definition and source line it came from (a link into the source panel), its iteration index if any, and its children |
| compiled | operation name, whether it is attributed (and to which block), and for each generated source: the `code` in a `<pre>` (collapsed beyond 60 lines, expandable) with its argument names/keys. A "no generated source was recorded" line for grouping nodes. |
| error | the message, stage and position, with a button that moves the source caret there |

When the item's node has a `source` (A2), the panel also links to the document in the hosted
repository through the shell's `repoLink`, following D14 as described in
[Source links and D14](#source-links-and-d14).

## Source links and D14

D14 says a source link points at `generated.commit` only when that commit is published (an
ancestor of the remote default branch) and the export was taken from a clean tree. Otherwise it
points at the default branch, and the app shows a banner saying the links may not match the
exported code. The release plan's envelope carries this as `generated.dirty` and
`generated.published`.

The foundation on PR #1269 does not implement D14 yet:
- `envelope.schema.json` allows only `{commit, at, by}` under `generated`
  (`additionalProperties: false`), so an envelope carrying `dirty`/`published` fails validation;
- `repoLink` links at `generated.commit` whenever it is not `unknown`;
- there is no staleness banner.

This is foundation work: the schema, `repoLink` and the banner are shared by both apps, so the fix
belongs on #1269 (or a follow-up to it), not in the PDSL app. Once it lands:
- `PdslTraceCommand` gains `--dirty` and `--published` (valueless flags, A6), written into
  `generated`. The Java command does not run git itself.
- `generate-pdsl-samples.py` computes them by the release plan's rule ("Shared data format"):
  - `dirty` is true when the traced input is not exactly the committed tree. That includes an
    untracked file, not only a modified or deleted tracked one, so the check is
    `git status --porcelain --untracked-files=all`. It runs over the documents a sample reads
    (`engine/ml/src/main/resources/pdsl/` and `docs/visualise/pdsl/samples/`), because node
    `source` links point only into those documents. An untracked `.pdsl` file that a sample
    reads would otherwise be exported as clean.
  - `published` is `git merge-base --is-ancestor <commit> origin/<default>` against the local
    remote-tracking ref, with no network call. The release plan's open question 1 (does a commit
    reachable only from a feature branch count as published?) may change this rule. Whatever it
    settles applies here unchanged.
- The PDSL app gets the banner and link behaviour from the shell, and adds nothing of its own.

**Conflict with item 1.3's acceptance.** The release plan's item 1.3 (the trace hook, #1273) now
also requires the trace's `generated` block to carry `commit`, `dirty` and `published`, computed by
the same rule as the concept-graph export. While the foundation schema forbids `dirty` and
`published`, #1273 cannot meet that criterion and also write files that validate. A1 therefore
writes only `commit` for now. This also differs from item 1.3 as written, which has the trace
entry point compute the flags rather than the sample script; that choice is the release plan's
open question 2, discussed next. Raise both points on #1273 together with A1.

Keeping git out of the Java command is one of the alternatives the release plan leaves open in its
open question 2 ("one provenance rule in two languages"): the trace records only `commit`, and the
sample-trace script stamps `dirty` and `published`. If the owner settles that question the other
way (each exporter computes both itself), `PdslTraceCommand` must run the same git checks as the
concept-graph exporter, and the two flags above go away.

If the foundation has not done this by the time phase 1 starts, the trace omits `dirty`/`published`
and the links behave as `repoLink` does today. That is recorded as open question R12.

## Errors

- **Parse or lex error** (A5). The payload has `source`, `tokens` (up to the failure) and
  `error: {stage: "parse", message, span}`. The source panel underlines the error span (wavy
  underline plus a ⚠ marker, so it is not shown by colour alone) and shows the message inline
  under the line. The stepper ends at Tokens → Error. The error is selected on load and announced
  through `aria-live`.
- **Interpretation error.** Stages through `parse` are present (and `built` up to the failing
  statement). The error span is the failing statement's.
- **Error without a position.** The panel shows the message in a banner and no underline.

## Scale for large models

The release plan's target is 10^4 nodes and 10^4 edges at interactive frame rates, with JSON parsed
in under a second.

- **Instancing:** the shell draws one `InstancedMesh` per glyph kind. With S1 that is about ten
  kinds across all planes, and a selection change only rewrites per-instance attributes.
- **Edges:** threads are drawn only for the focused lineage (the shell's focus rule), never all at
  once. `contains` edges are used for indexing and the outline, never drawn wholesale.
- **Summary planes:** planes more than one step from the current stage keep their frame region but
  have dimmed, unlabelled glyphs.
- **Outline paging:** 200 children at a time.
- **Source code size.** The `code` of generated sources dominates file size for a compiled model.
  The envelope nodes carry only `attrs.hasSource`, and the details panel reads code from the
  payload on demand. Phase 3 measures the model sample's file size and parse time. If a trace
  exceeds the budget, the recommended remedy is a `--max-source-bytes` option on the command that
  truncates each `code` with a marker; nothing is dropped silently.
- **Token plane:** one tile per token, about 2,000 for a large document, which instancing handles.
- **Layout cost** is O(n) in the exporter; the browser does none.

## Accessibility

Every task can be done with the 2-D elements alone; the 3-D view follows them.

- **Landmarks:**
  - `header` (trace picker, file open, search);
  - `nav` (stepper);
  - `main` (canvas plus label layer, with an `aria-label` that says how to use the 2-D controls);
  - an `aside` holding the source panel, the outline and the details.
- **Keyboard:**
  - stepper ←/→, plus `[`/`]` anywhere outside a text input;
  - outline arrows and Enter;
  - a token cursor in the source panel;
  - the shell's search, back/forward and breadcrumb.
  - Every control shows a visible focus ring (`chrome.css`).
- **Announcements** through the shell's `aria-live` region, for example "Selected built block
  ProductStatement, output [1, 8], stage Built blocks, 3 children, N operations". The label is the
  record's own: a statement that is not a function call is labelled with its statement class.
  Stage changes and load results are announced too.
- **Not by colour alone.** Glyph shape encodes kind (S1); `becomes` threads are dashed and `flows`
  solid (S3); the error mark is an underline plus ⚠; lineage marks in the source differ by outline
  as well as fill.
- **Motion:** `flyTo` already cuts under `prefers-reduced-motion`.
- **Without WebGL2:** the shell returns an inert viewer (`available: false`), and the page shows its
  `reason`. The source panel, stepper, outline and details are a complete surface on their own
  (this is acceptance 2).
- **Themes:** `pdsl.css` uses the shell's custom properties, so light and dark themes keep their
  contrast.

## Deep links

- The URL is the shareable state: `?trace=<sample>` or `?src=<path>`, plus `&stage=<stageId>` and
  `&select=<itemId>`.
  - Example: `index.html?trace=swiglu_ffn&select=parse/swiglu_ffn/1` opens the acceptance
    selection.
  - Ids are the payload's stable ids (stage plus path), URL-encoded.
- The app updates the URL with `history.replaceState` on every selection and step. Back/forward
  stay the shell's in-page history, not browser history entries.
- On load, `select` wins over `stage` (the stepper follows the selection). An unknown id is
  reported in the status region and ignored.
- A trace opened from disk has no URL. Its deep link carries only `stage`/`select`, and the page
  notes that the link reopens the selection only after the same file is opened.

## Files under `docs/visualise/pdsl/`

```
docs/visualise/pdsl/
  index.html          the page: landmarks, picker, stepper, canvas, source panel, outline, details
  app.js              wiring: loading (sample list, ?src, file), shell setup, URL state, panels
  trace.js            DOM-free model over an Envelope + payload: stage order, items by id, span
                      arithmetic (covers, smallestCovering), lineage over becomes/reads, error access
  source-panel.js     source text with token spans, lineage highlighting, caret → item, token cursor
  stepper.js          the stage stepper and the per-stage outline tree
  details.js          the details renderer passed to the chrome (S5)
  glyphs.js           the trace glyph table (S1), sizeOf (S2), edge styles (S3), stage colours
  pdsl.css            layout and panel styles on top of shared/chrome.css
  README.md           launch, sample generation, deep links, manual acceptance
  samples/
    samples.json                  the sample list read by scripts/generate-pdsl-samples.py
    swiglu_ffn.bindings.json      shape and scalar bindings, one file per sample
    gated_ffn_model.pdsl          the import-free model sample (V6)
    gated_ffn_model.bindings.json
    parse_error.pdsl              the deliberately broken sample
    parse_error.bindings.json
```

Elsewhere:
- `scripts/generate-pdsl-samples.py` (new);
- `scripts/check-visualisation-data.py` (PDSL half);
- `docs/visualise/README.md` (a row for `pdsl/` and the launch lines);
- `docs/visualise/payloads/README.md` (the producer of `pdsl-trace` becomes `PdslTraceCommand`);
- `docs/index.html` (link to `visualise/pdsl/`).

There is no new Maven module and no `pom.xml` change. `tools` already has `ar-ml` and
`jackson-databind`.

## Effect of PR #1275 (mixture-of-experts routing)

PR #1275 adds a `mixture group as name by router { body }` statement. Its effect on what the
visualiser reads:

- **New node kind:** `PdslNode.MixtureStatement`, a parse item kind `"MixtureStatement"`, and a
  built record label `"MixtureStatement"` (`BlockRecord.getLabel()` falls back to the class name).
  The visualiser treats kinds as an open set:
  - an unknown statement kind gets the statement glyph and its class name as its label;
  - `MixtureStatement` is laid out as a container, like `accum_blocks`.
- **New token type:** `MIXTURE` (`"mixture"`). `by` stays an `IDENTIFIER`. Token types are only
  displayed, so nothing breaks.
- **Built structure:**
  - `interpretMixture` appends the router stage to the target block, then runs `interpretBody`
    once per slot (k times) into separate member blocks, then calls `accum`.
  - Under the trace frame stack, the mixture's record therefore has the router's and the
    accumulation's blocks as its own `added` blocks, and k × (body statements) child records.
  - The iteration rule above (`childIndex ÷ bodyStatementCount`) recovers the slot, and the
    exporter (A2) lays slots out as parallel paths.
  - The per-slot gate stage is added to the member block outside any statement frame, so it is not
    a child record of its own. It is part of the slot's member block, which the trace does not
    expose. This is accepted for the first version: the details panel lists the mixture's slots
    and their statements.
- **Bindings:** the routed member `name` is bound in a slot-local environment, not as a build
  argument, so it produces no binding record. Its field reads (`m.gate_proj.weight`) appear as
  `FieldAccess` parse items (A3).
- **Spans:** #1273 wraps every parser production in `span(...)`; #1275's new
  `parseMixtureStatement()` does not. Whichever lands second must wrap it, or the mixture's end
  position stays at its start and the source highlight covers only the keyword. Flag this on
  whichever of the two PRs is still open when the other merges.
- **Weights:** `dense(w)` may now take a producer (a chosen member's weight). `recordWeight`
  records any `Shape` argument, so the producer's shape is recorded as a weight shape. The binding
  kinds are unchanged.

No change is needed in this plan's design. A mixture sample can be added once #1275 merges (as
`samples.json` entry `mixture`, built from `MixturePrimitivesTest`'s
`test_mixture_primitives.pdsl` shape set). It is not part of this task.

## Tests

| Test | Where | Asserts |
|---|---|---|
| `PdslTraceCommandTest` (extend) | `tools/src/test/java/org/almostrealism/ui/test/` | **A1:** the envelope has the marker, `generated.{commit,at,by}`, and every required group/node/edge field. **A2:** positions are deterministic (two traces → identical positions); every `becomes` edge is one of the four kinds listed under A2; every built record has a `becomes` edge from a parse statement with an equal span; no `becomes` edge runs from a parse definition to a built record. **A6 flags:** `--compile --input 1,4` parses `compile` as true and `input` as `1,4`. **A5:** a broken document writes an envelope with `payload.error.span` at the broken token, and `run` returns 2. **A6:** `--kind layer --compile` on `swiglu_ffn` carries a compiled stage, and at least one operation is attributed to `block/1` or its children. **A7:** an object binding reaches a field access. |
| `PdslTraceTest` (extend) | `engine/ml/src/test/java/org/almostrealism/dsl/` | **A3:** `swiglu_ffn`'s parse stage has a `ProductStatement` item whose span equals `block/1`'s `node`, plus two `InlineBlock` children. **A4:** interpreted definitions carry spans, and `documentCount == 1`. The existing untraced-equals-traced assertion still holds. |
| `PdslParserSpanTest` (extend) | `engine/ml/src/test/java/org/almostrealism/dsl/` | `PdslParseException` carries `line`/`column` for a missing `)`, and its message is unchanged. **A3 spans:** in `a + b + c`, `x.f.g` and `m[0]`, every expression node's span covers the spans of its children, and no inner node has an empty span. |
| `test_visualise_schema` cases (extend `test_export_concept_graph.py` or add `test_pdsl_trace_schema.py`) | `tools/mcp/common/` | `pdsl-trace.schema.json` loads within the supported keyword subset. A committed small fixture envelope (`tools/mcp/common/fixtures/pdsl-trace-swiglu.json`, written by hand to the A1–A6 shape) validates, and a copy with a broken edge fails `envelope_integrity`. |
| `test_pdsl_visualiser.py` (new) | `tools/mcp/common/` | **Wiring:** `index.html` imports `../shared/envelope.js`, `viewer.js`, `chrome.js` and the app modules. **Under Node, when `node` is available:** `trace.js` loads the fixture; `smallestCovering("parse", 32, 5)` returns the product statement; its lineage contains the ids named in the walk-through and none of `block/0`, `block/2` or `bind/w2`; the stage order matches `payload.stages`; an error fixture yields its error and the reached stages. |
| `test_generate_pdsl_samples.py` (new) | `tools/mcp/common/` | Every `samples.json` entry names a bindings file that exists and an entry that the document declares (a regex over `layer\|model <name>(`). `--dry-run` prints the expected `mvn exec:java` command lines. Exit 2 when the build is absent. |
| Shell regression | `tools/mcp/common/test_visualise_demo.py` (unchanged) | Must still pass after S1–S6: the defaults are unchanged. |

Run them narrowly:
- Java: `mcp__ar-test-runner__start_test_run` with `test_classes` `PdslTraceCommandTest`
  (module `tools`), and `PdslTraceTest`, `PdslParserSpanTest` (module `engine/ml`).
- Python: by file, e.g.
  `python3 -m pytest tools/mcp/common/test_pdsl_visualiser.py tools/mcp/common/test_generate_pdsl_samples.py`.

**Manual acceptance** (in `docs/visualise/pdsl/README.md`). Rendering cannot be checked headlessly
without a WebGL context, as the foundation found. After generating the samples and serving `docs/`:

1. Open `swiglu_ffn` and click `product` in the source: the product's parse node, the interpreted
   definition and its `w1`/`w3` bindings, `block/1` with `[1, 8]`, and its attributed operations
   light up, with threads.
2. With the canvas hidden (or WebGL disabled), walk every stage with the stepper and open each
   built block's details: all show input/output shapes.
3. Open `parse_error`: the error is underlined at its position, and the stepper ends at Error.

A headless-Chrome pass over the same three steps, as the foundation did for its demo, is
recommended before review.

## Commit breakdown

Everything lands as one harness commit per session. The phases below are the logical order, each
testable before the next.

1. **Trace export completes the envelope** (`domain/graph`, `tools`, `docs/visualise/schema/`).
   - Generate the real `swiglu_ffn` trace first and check it against
     [What exists today](#what-exists-today-verified-on-the-dependency-branches). Record any
     difference in this plan.
   - Then A1 (if #1273 merged without it), A3, A4, A5, A6, A7 and A2 (`PdslTraceEnvelope`), with
     the Java tests.
2. **Shell options** (`docs/visualise/shared/`): S1–S6, all additive. `test_visualise_demo.py`
   stays green.
3. **Samples** (`docs/visualise/pdsl/samples/`, `scripts/generate-pdsl-samples.py`,
   `scripts/check-visualisation-data.py`): the three samples, generation, validation and the
   scale measurement.
4. **The app** (`docs/visualise/pdsl/*.js`, `index.html`, `pdsl.css`): loading, layout rendering,
   stepper/outline, source panel, details, errors, deep links, plus `test_pdsl_visualiser.py` and
   its fixtures.
5. **Docs and launch** (`docs/visualise/pdsl/README.md`, `docs/visualise/README.md`,
   `docs/visualise/payloads/README.md`, `docs/index.html`): launch and generation commands, deep
   links, manual acceptance. Set this plan to `completed`, with `closed` set to that day.

Before finishing, run:
- the build validator;
- the inline-comment check (`.claude/hooks/lib/inline_comment_check.py`);
- the temporary-identifier check.

Durable files (code, javadoc, READMEs) describe behaviour and never cite this plan's handles
(V*, A*, S*, R*) or task ids.

## Risks and open questions

| # | Risk / question | Recommended answer |
|---|---|---|
| R1 | **Dependency timing.** #1269 and #1273 are unmerged, and A1 is a defect in #1273. As of this review, no comment on #1273 raises A1. The release plan's item 1.3 acceptance now also asks for `dirty`/`published` in the trace, which the foundation schema rejects (see [Source links and D14](#source-links-and-d14)). | Raise A1 on PR #1273 now, so it merges conformant, and note there that its `dirty`/`published` criterion waits on the foundation schema and on the release plan's open question 2. Start implementation when both are on master. If they are not, merge both branches into this one (only `.gitignore` overlaps). |
| R2 | **Operation attribution (A6) may not be reliable.** Optimisation can merge kernels across layers. Operation-list names come from `DefaultCellularLayer` (`"<name> Layer (Forward)"`), and no interface exposes a block's name, so a name-based match would need a cast to a concrete class, which the design rules forbid. | Phase 1 inspects the real `swiglu_ffn` profile tree. If attribution can be made by structure (the order of the model's forward operation-list children against the leaf built records), use it. Wherever it cannot, mark operations `attributed: false` and link them only to the compiled root. The acceptance's "operations it compiled to" is then met for every operation that is attributed, and the panel says so honestly for the rest. If no structural rule works, propose a block-name accessor on an interface as a separate task instead of casting. |
| R3 | **"Its interpreted statement".** The interpreter records definitions and bindings, not per-statement artefacts. The statement's interpreted result *is* its built record. | The interpreted-plane highlight for a statement is its enclosing definition plus the bindings it reads (`reads` edges), and the built record carries the statement's result. Do not add a per-statement interpreted record for the first version. |
| R4 | **Imported documents.** `toPayload` renders only the first document and flattens all tokens and parse items, so any sample with an `import` mis-places spans. | Keep the samples import-free (V6). Show a warning banner when `documentCount > 1` (A4). Per-document attribution is task 8aa94dc5; a `llama2` sample (which also needs A7's object bindings for `settings`) follows it. |
| R5 | **The model sample is not an `engine/ml` asset.** The task asks for "one model definition"; every bundled model imports another document. | Commit `gated_ffn_model.pdsl` beside the visualiser as a teaching sample (V6). If review insists on a bundled asset, use `llama2` after task 8aa94dc5 lands, at tiny dimensions through A7. |
| R6 | **Trace size from generated source.** | Measure in phase 3. If a sample breaks the one-second parse budget, add `--max-source-bytes` with explicit truncation markers. |
| R7 | **Shell changes could disturb the concept explorer** (item 1.2, built in parallel on the same shell). | S1–S6 are options and new methods whose defaults reproduce today's behaviour. `test_visualise_demo.py` is the guard. Tell the explorer workstream about S5/S6, which it may want too. |
| R8 | **WebGL draws 1-pixel lines**, so threads can be faint. | Thread only the focused lineage, enlarge the focused glyph (shell), dash `becomes` threads, and label endpoints (label cap). Thick-line geometry is a later improvement, not this version. |
| R9 | **`for each channel`** is not represented faithfully by the trace's frame recorder (documented in `PdslTrace`). | Out of scope. The visualiser shows whatever records exist, and the README notes the limitation. |
| R10 | **Rendering is not testable headlessly.** | Automate the wiring and everything in `trace.js` under Node. Keep the three manual acceptance steps in the README, and do a headless-Chrome check before review. Never claim a visual pass that was not observed. |
| R11 | **Exit code 2 for an error trace** could be mistaken for failure by callers. | It is documented in the command's usage text and handled explicitly by `generate-pdsl-samples.py`. A trace file is always written when the exit code is 0 or 2. |
| R12 | **D14 is not in the foundation.** The release plan's `generated.dirty`/`published` and the staleness banner are absent from #1269: its schema rejects both fields, and `repoLink` trusts any commit but `unknown`. Without them, a trace generated from an unpushed commit links to code that does not exist on the host. | Fix it in the foundation (follow-up task 62c5b039, or on #1269 before it merges) rather than in the PDSL app; see [Source links and D14](#source-links-and-d14). The PDSL work adds only the two command flags and the sample-script git checks once the schema accepts them. Until then, the samples script can pass `--commit unknown` for a dirty or unpublished tree, so links fall back to `master` at the cost of the banner. |
| R13 | **Expression spans need a parser change** (A3). Inner chain nodes have no end, and `BinaryOp`/`Subscript` spans do not cover their left operand. The change touches `PdslParser` in `domain/graph`, which #1275 also edits. | Make the span change on this branch with its own test, after #1273 and #1275 have merged. Expect a small merge in `PdslParser`, where #1275 adds `parseMixtureStatement`. If it proves invasive, fall back for the first version to definition and statement items only, plus `FunctionCall` items, whose spans are complete. `smallestCovering` then lands on the statement, which still meets the `product(...)` acceptance. |
| R14 | **Overlap with the PDSL research plan** (`docs/plans/PDSL_FOR_RESEARCH_AND_EDUCATION.md`). That plan proposes `pdsl check` (parse, binding and shape errors with positions), `pdsl shapes` (the shape at every line) and "make the diagram the check". A3's complete expression spans and A5's structured error positions are exactly what `pdsl check` needs. `PdslTraceEnvelope`'s layout in `tools` is a diagram generated from the parsed program. The release plan's open question 3 asks whether these should share one implementation and where it lives (`ar-tools` here, `engine/ml` there). It is unsettled. | Keep A3 and A5 in `domain/graph` (`PdslParser`, `PdslParseException`, `PdslTrace`), where any later PDSL tool can reuse them, and keep only envelope layout and the command in `tools`. Do not build any part of `pdsl check`/`pdsl shapes` or a diagram-as-validity check here. If the owner settles question 3 before phase 1, re-check where A2 belongs against that answer. |
