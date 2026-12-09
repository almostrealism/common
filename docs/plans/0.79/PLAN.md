# Common 0.79 — Release Plan

This is the release plan for **Common 0.79**. It is the input goal decomposition reads to keep the
0.79 backlog right: everything under `docs/plans/0.79/` is read as the release's full scope, with
`docs/GOALS.md` as the "why" when that document exists. It is not a workstream's plan. Nobody
implements from it directly; work happens through the tracker tasks that come from it, and each of
those is planned on its own before it is implemented.

Much of what 0.79 holds will arrive as framework tasks filed by downstream applications' release
planning; this plan covers Common's own objectives only.

## How this plan is organised

- **Objectives** are numbered sections (`## Objective 1 — ...`). Each one leads with its outcome
  and the decisions it takes, then lists its staged items, then the survey that supports them.
  New objectives are appended as further numbered sections below the last one; nothing in an
  existing objective needs to change when one is added.
- **Staged items** are the units goal decomposition turns into tasks. Each is bounded to one
  change, names the components it touches, and has acceptance a developer checks by running the
  app. An item that already has a tracker task names the task's id, so decomposition links to it
  instead of filing a duplicate.
- **Decisions taken from recommendations** collects every open question this plan answered with
  its own recommendation, so the owner can overrule any of them in review.
- **[Open questions](#open-questions)** lists the points the plan does not settle, for the
  owner to decide.

## Objectives

| # | Objective | Stage 1 items in 0.79 |
|---|---|---|
| 1 | [Concept visualisation for developer comprehension](#objective-1--concept-visualisation-for-developer-comprehension) | 4 |

---

## Decisions taken from recommendations

Each of these was an open question. The plan adopts the recommendation shown; overrule any of
them in review and the affected items change with it.

| # | Question | Decision adopted | Main alternative |
|---|---|---|---|
| D1 | Which WebGL approach? | **three.js**, its ES module build vendored into the repository with its licence, used through a small shared shell. | Raw WebGL2, or a thinner layer such as regl (see [WebGL approach](#webgl-approach)). |
| D2 | Build step or none? | **None.** Plain ES modules and static files; no npm, no bundler, no transpiler. | A Vite/esbuild project under `tools/`. |
| D3 | Where do the apps live? | **`docs/visualise/`** (`shared/`, `schema/`, `explorer/`, `pdsl/`), as part of the documentation portal. | A directory under `tools/`. |
| D4 | Where do the exporters live? | Concept graph: **Python, `scripts/export-concept-graph.py`**, extending `tools/mcp/common/snapshot_index.py` and `concept_map.py`. PDSL trace: **Java, a `PdslTrace` capability in `domain/graph` (`org.almostrealism.dsl`)** with its launch entry point in the `tools` module (`ar-tools`). | A Java reflection exporter over the built class path. |
| D5 | One data format or two? | **One JSON envelope** (nodes, edges, groups, source links, generation stamp) with a `kind` of `concept-graph` or `pdsl-trace` and a kind-specific payload, described by JSON Schema in `docs/visualise/schema/`. | Separate ad hoc formats per app. |
| D6 | Is generated data committed? | **No.** Exports are generated on demand into `docs/visualise/data/`, which is ignored by git. A check script keeps the generators working. | Commit generated JSON and check it is fresh. |
| D7 | How are the apps served in 0.79? | **Local launch**: a one-line static server over `docs/` (ES modules do not load from `file://`). Published pages are a later stage. | Publish on GitHub Pages in 0.79. |
| D8 | How do they stay current? | **Regenerated on demand, checked like `check-concept-map.py`**: a `scripts/check-visualisation-data.py` regenerates and schema-validates both exports. Wiring it into CI is a later `ci/` branch change. | Generate in CI on every push from 0.79. |
| D9 | Layout computed where? | **Offline, in the exporter**, deterministically (same input, same positions), so the browser only renders. | Force-directed layout in the browser. |
| D10 | Generated classes (`org.almostrealism.generated`, about 10,000 files in `base/hardware`)? | **Collapsed to one aggregate node** in the concept graph, expandable later. | Include every generated class. |
| D11 | Weights when tracing a PDSL document? | **Zero-filled at bound shapes** from a small JSON binding file: the visualiser shows structure and shapes, not values. | Require real weights. |
| D12 | Which PDSL extensions does the trace entry point load? | **Those on the `ar-tools` class path** (the `PdslExtension` services, including `ar-ml`'s attention primitives). Documents needing explicitly registered primitives from higher modules are a later stage. | Move the entry point to a higher module. |
| D13 | Browser support | **Current desktop Chrome, Firefox and Safari with WebGL2.** No WebGL1 fallback; the 2D navigation still works when WebGL is unavailable. | Add a WebGL1 path. |
| D14 | Where do source links point when the export came from an unpushed or modified checkout? | **The default branch, with a visible staleness banner**; links use `generated.commit` only when it is published and the tree was clean (see [Shared data format](#shared-data-format)). | Serve the repository root and link to local files, so links always match the checkout. |

---

## Objective 1 — Concept visualisation for developer comprehension

### Outcome

Two static web apps, built on one shared foundation, give a developer a spatial view of the
framework's concepts, with 2D elements that are a complete navigation surface on their own:

1. **Concept explorer** — the concept map made navigable. A developer starts from a concept (the
   foundational `Producer`/`Evaluable`/`PackedCollection` spine, or a type-alignment family) and
   moves spatially through the layers, modules, packages and types that realise it, with
   supertype/interface relationships and the concept map's known gaps visible.
2. **PDSL processing visualiser** — given a PDSL document, the user sees each processing step
   spatially: source → parse tree → interpreted structure → the built graph of layers and
   operations, with shapes → what is compiled, linked to the source text, a stepper and a
   details panel.

The PDSL visualiser needs a structured trace of the pipeline's steps. That trace is a framework
capability in its own right: an opt-in, non-invasive export from the PDSL loader that any tool can
use.

### Stage 1 — what 0.79 commits to

A first useful version of each app on the shared foundation. Four items; the dependency order is
foundation → explorer, and foundation + trace hook → PDSL visualiser. The foundation and the trace
hook can proceed in parallel: the envelope they share is fixed by this plan
([Shared data format](#shared-data-format)).

#### 1.1 Shared foundation and data export

- **Tracker task:** `b1931f50-749c-4fb8-ad5e-bd22604f2ac6`
- **Blocked by:** nothing.
- **Delivers:**
  - `docs/visualise/shared/` — the viewer shell: vendored three.js ES module build and licence;
    renderer, camera controls (orbit plus animated "fly to"), GPU picking for instanced meshes, a
    label layer with level of detail; the shared 2D chrome (search, breadcrumb trail with
    back/forward, details panel, legend/minimap) as plain semantic HTML.
  - `docs/visualise/schema/` — JSON Schema for the envelope and the `concept-graph` payload.
  - `scripts/export-concept-graph.py` — writes `docs/visualise/data/concept-graph.json`. It
    extends `tools/mcp/common/snapshot_index.py` to record each type's package, kind and declared
    supertypes (`extends`/`implements`), and `tools/mcp/common/concept_map.py` to read Part I (the
    spine and layer table) and Part II (families, members, gaps) of
    `docs/internals/concept-map.md`, the per-layer `*/concept-map.md` files and the consult map
    entries it already parses. Layout is computed here (D9).
  - `scripts/check-visualisation-data.py` — regenerates the exports and validates them against
    the schema; fails when a concept-map type does not resolve to a declared type.
  - A link from `docs/index.html`, a short `docs/visualise/README.md` with the launch command, and
    the same static-server launch instructions added to `docs/README.md`. `docs/README.md` today
    tells a developer to open `docs/index.html` directly (a `file://` path); following that and
    clicking the new link would load the app's ES modules from `file://`, where they cannot load,
    so this item makes the documented entry path serve `docs/` over HTTP (D7).
- **Components touched:** `docs/visualise/` (new, static), `docs/index.html`, `docs/README.md`,
  `scripts/`, `.gitignore` (ignore `docs/visualise/data/`, D6), `tools/mcp/common/snapshot_index.py`,
  `tools/mcp/common/concept_map.py` and their tests.
- **Acceptance (run it):**
  - `python3 scripts/export-concept-graph.py` completes in seconds without a Maven build and
    writes a schema-valid file covering every module from `base` to `studio`.
  - `python3 scripts/check-visualisation-data.py` exits 0 on master, and non-zero after a type
    named in the concept map is renamed.
  - Serving `docs/` and opening the shell's demo page renders the whole exported graph instanced;
    clicking a glyph fills the details panel; the search box finds `PackedCollection`.
  - An export made with an uncommitted edit to a tracked file records `generated.dirty: true`,
    and so does an export made with a new, untracked Java type file in the tree. In both cases
    the shell links source to the default branch and shows the staleness banner (D14).

#### 1.2 Concept explorer v1

- **Tracker task:** `c9e2bd72-df3f-4c37-8ee2-adb00357e29e`
- **Blocked by:** 1.1.
- **Delivers:** `docs/visualise/explorer/` — see [Concept explorer design](#concept-explorer-design).
- **Components touched:** `docs/visualise/explorer/`, `docs/visualise/shared/` (only for
  shared-component fixes).
- **Acceptance (run it):**
  - Choosing the foundational spine highlights `Producer`, `Evaluable`, `Process`,
    `PackedCollection`, `CollectionProducer` (and the rest of the spine) in `base` and `compute`,
    and stepping outward reaches every module whose types extend or implement them.
  - Choosing an alignment family (for example "Spatial functions") shows its members across
    modules, its branching hierarchy, and its gaps as markers whose text appears on selection.
  - From the search box, using only the keyboard and the 2D panels, a developer reaches a type's
    details and source link and walks its supertypes.
  - The full graph stays interactive while orbiting on an integrated-GPU laptop.

#### 1.3 PDSL trace hook

- **Tracker task:** `0fde4aab-9c42-4dfd-abe0-1898a425cd78`
- **Blocked by:** nothing.
- **Delivers:** see [PDSL trace hook design](#pdsl-trace-hook-design) — the `PdslTrace` capability
  in `org.almostrealism.dsl`, end positions on parse nodes, and a launch entry point in `ar-tools`
  that writes `pdsl-trace.json`.
- **Components touched:** `domain/graph` (`PdslLoader`, `PdslParser`, `PdslNode`,
  `PdslInterpreter`, new `PdslTrace`), `tools` (`ar-tools`, launch entry point),
  `docs/visualise/schema/` (the `pdsl-trace` payload), a new test in `engine/ml` next to
  `PdslLoaderTest`.
- **Acceptance (run it):**
  - The new test traces `feed_forward.pdsl`'s `swiglu_ffn`, asserts every stage is present, that
    each built block links to a parse node whose span covers its statement, and that shapes equal
    those of the untraced build.
  - The existing PDSL tests pass unchanged (an untraced load behaves exactly as today).
  - Running the entry point on one bundled layer and one bundled model writes trace files that
    validate against the schema.
  - The trace's `generated` block carries `commit`, `dirty` and `published`, computed by the
    same rule as the concept-graph export ([Shared data format](#shared-data-format)). The
    envelope is shared, so the PDSL visualiser's source links depend on these fields too.

#### 1.4 PDSL visualiser v1

- **Tracker task:** `849f7861-abde-4d2f-8cc4-45e62dee2411`
- **Blocked by:** 1.1 and 1.3.
- **Delivers:** `docs/visualise/pdsl/` — see [PDSL visualiser design](#pdsl-visualiser-design) —
  and a script that regenerates sample traces for a few bundled documents.
- **Components touched:** `docs/visualise/pdsl/`, `docs/visualise/shared/` (only for
  shared-component fixes), `scripts/` (sample-trace generation).
- **Acceptance (run it):**
  - Opening the `swiglu_ffn` trace and selecting `product(...)` in the source highlights its parse
    node, its interpreted statement, the built product block with output shape
    `[1, hidden_dim]`, and the operations it compiled to.
  - The stepper alone walks every stage; the details panel shows input/output shapes for every
    built block.
  - A trace of a document with a parse error opens and shows the error at its source position.

### Later stages — not committed for 0.79

Each is bounded; decomposition does not file them for 0.79 unless this plan moves them into
Stage 1.

| Item | What | Touches |
|---|---|---|
| L1 | **Publish the apps**: a CI job that generates the exports and publishes `docs/` (with `docs/visualise/`) as pages. A `ci/` branch change. | `.github/workflows/` |
| L2 | **Check in CI**: run `scripts/check-visualisation-data.py` in the `checkstyle` job, so a concept-map or pipeline change that breaks an export fails the build. A `ci/` branch change. | `.github/workflows/analysis.yaml` |
| L3 | **Explorer: members and call relationships** — a type's methods, and "uses" edges from imports, at the closest zoom. | exporter, explorer |
| L4 | **Explorer: expand the generated-class aggregate** on demand, paged. | exporter, explorer |
| L5 | **Explorer: concept-map editing aid** — show types no concept-map entry covers, as candidates for new map entries or gaps. | explorer, `concept_map.py` |
| L6 | **Explorer: `flowtree` and `tools` groups** — today outside the concept map's scope; add when the map covers them. | exporter |
| L7 | **PDSL: trace inside the browser** — paste a document and trace it through a local trace service instead of a pre-generated file. | `ar-tools`, PDSL visualiser |
| L8 | **PDSL: explicitly registered primitives** — trace documents that need primitives registered by higher modules (for example the audio DSP primitives in `studio/compose`). | entry point placement, `studio/compose` |
| L9 | **PDSL: backward pass and gradients** — show the backward operations a compiled model adds when backpropagation is on. | `PdslTrace`, PDSL visualiser |
| L10 | **PDSL: kernel view** — from a compiled operation, open the generated kernel source and argument bindings from an `OperationProfileNode`, linked to the blocks it came from. | PDSL visualiser, profile export |
| L11 | **Diff view** — compare two exports (two commits, or two documents) and highlight what changed. | both apps |

### Shared foundation

#### WebGL approach

**Decision: three.js (D1), no build step (D2).**

| Option | For | Against |
|---|---|---|
| **three.js** | Mature, MIT-licensed, ships as an ES module, so it loads without a bundler. `InstancedMesh` draws thousands of glyphs in one call, picking and raycasting are built in, and line and text helpers exist. Easy for contributors to read. | Larger than a thin wrapper (vendored once). A scene graph we only partly use. |
| Raw WebGL2 | No dependency, full control. | Every buffer, shader, camera, picking pass and text renderer is ours to write and maintain: weeks of infrastructure before either app shows anything. |
| regl / twgl | Thin and fast. | No scene graph, picking or text: most of the raw-WebGL work remains. |
| Babylon.js | Capable, good inspector. | Heavier and game-oriented. Its typical use pulls in a build toolchain. |
| deck.gl | Excellent at large instanced layers. | Built around map and 2.5D layer views. Nested 3D hierarchies and fly-through cameras fight its model. |
| 3d-force-graph / sigma.js | Graph views out of the box. | Force layouts do not encode the layer → module → package structure that is the point of the explorer. Sigma is 2D. |

The shared shell keeps three.js behind a small API (scene, instanced glyph sets, edges, labels,
pick, fly-to), so an app never depends on more of three.js than it needs. If profiling ever shows
the shell is the bottleneck, it can be replaced without changing the apps.

#### Shared data format

**Decision: one JSON envelope, two payload kinds (D5).** Both apps load the same envelope, so the
shell's search, breadcrumb trail, details panel and legend work on either.

```json
{
  "schema": "almostrealism-visualise",
  "kind": "concept-graph | pdsl-trace",
  "generated": { "commit": "<sha>", "dirty": false, "published": true,
                 "at": "<ISO time>", "by": "<generator>" },
  "groups": [ { "id": "...", "label": "...", "kind": "layer|module|package|stage|...", "parent": "..." } ],
  "nodes":  [ { "id": "...", "label": "...", "kind": "...", "group": "...",
                "position": [x, y, z], "attrs": { },
                "docs": [ { "label": "...", "path": "docs/..." } ],
                "source": { "path": "repo/relative/Path.java", "line": 42 } } ],
  "edges":  [ { "from": "...", "to": "...", "kind": "extends|implements|gap|becomes|flows|..." } ],
  "payload": { }
}
```

- Ids are stable across runs (a type's id is its qualified name; a trace item's id is its stage
  plus its path in that stage), so a link or a saved view survives regeneration.
- Source links are repository-relative paths and lines. The app turns them into a link to the
  hosted repository at `generated.commit`. That link resolves only when the commit has been
  pushed and the exported files match it, which is not true of an export made from a local
  checkout with an unpushed commit or uncommitted changes. So the generator also records
  `generated.dirty` and `generated.published`. `generated.dirty` is true whenever the exported
  input is not exactly the committed tree: a modified or deleted tracked file, and also an
  untracked file under the scanned roots. The concept-graph exporter builds on
  `snapshot_index.py`, which walks the filesystem rather than git's index, so a new Java file
  that is not yet committed enters the graph. Checking tracked files alone would mark that
  export clean and link it to a commit that lacks the type, so the check uses
  `git status --porcelain --untracked-files=all` over the scanned roots. That command does not
  report files git ignores, and the walk skips only its own fixed list of directories, so the
  exporter also leaves git-ignored paths out of the scan. `generated.published` records whether
  `generated.commit` is an ancestor of the remote default branch, read from the local
  remote-tracking ref, with no network call. When the commit is published and the tree is
  clean, links point at `generated.commit`. Otherwise they point at the default branch, and the
  app shows a banner saying source links may not match the exported code (D14). Local file links
  are not offered in Stage 1: they resolve only when the repository root — not just `docs/` — is
  served, which the Stage 1 launch command
  ([Build, serve and currency](#build-serve-and-currency)) does not do.
- `concept-graph` payload: the spine, the alignment families with their members and gaps (gap
  text, the types it concerns, and its anchor in `docs/internals/concept-map.md`), and the
  per-layer concept-map entries.
- `pdsl-trace` payload: the document text, the stage list, and per-stage items, with `becomes`
  edges linking each item to what it became in the next stage.
- The schema is versioned by a `schema` field change, never by a number in file names.

#### Placement

**Decision (D3, D4).**

- **The apps: `docs/visualise/`.** They are documentation: their purpose is comprehension,
  and the documentation portal (`docs/index.html`, with its hand-written `docs/js/` and
  `docs/css/`) is already a static site, which is where a developer looking for an explanation
  goes. They are not a Maven module and create none.
- **The concept-graph exporter: Python in `scripts/`, on `tools/mcp/common/`.** The concept map is
  already parsed by `tools/mcp/common/concept_map.py`, and the source tree's declared types are
  already indexed by `tools/mcp/common/snapshot_index.py`; `scripts/check-concept-map.py` shows the
  pattern of a script built on both. Supertype and package extraction is behaviour of the index,
  so it is added to the index, not to a new helper. Python needs no Maven build and does not load
  the hardware layer, which a reflection-based Java exporter would.
- **The PDSL trace: `domain/graph`, package `org.almostrealism.dsl`.** It records what the
  loader, parser and interpreter do, so it lives with them (the PDSL language core). It is
  domain-agnostic and belongs in the core, not in a module above it.
- **The trace launch entry point: the `tools` module (`ar-tools`).** It needs the `PdslExtension`
  services of `ar-ml` and a JSON writer, and `tools/pom.xml` already depends on `ar-ml` and on
  `jackson-databind`. `domain/graph` does not depend on a JSON library, so the trace there is plain
  data and its JSON form is written at the entry point.

#### Build, serve and currency

- **Build:** none (D2). Vendored three.js is a static file with its licence beside it.
- **Serve (D7):** `python3 -m http.server --directory docs` (or any static server), then open
  `/visualise/explorer/` or `/visualise/pdsl/`. Opening the HTML from `file://` cannot work because
  browsers do not load ES modules from it. Publishing is later stage L1.
- **Currency (D6, D8):** exports are regenerated on demand, so a checkout always shows itself.
  `scripts/check-visualisation-data.py` regenerates both kinds (the PDSL samples only when the
  `ar-tools` build is present) and validates them against the schema. Like
  `scripts/check-concept-map.py`, it is not wired into CI by Stage 1. Running it in CI is later
  stage L2, a `ci/` branch change.

### Scale and performance

The concept graph has six layers, 32 layered modules, about 140 packages and about 1,700
hand-written type files (from the `src/main/java` trees of `base` to `studio`), plus about 10,000
generated classes in `org.almostrealism.generated`. A large PDSL model's trace reaches thousands of
built blocks and operations. Design for 10^4 nodes and 10^4 edges at interactive frame rates.

- **Instancing:** one `InstancedMesh` per glyph kind, with per-instance colour and scale attributes
  for highlight and dimming. Changing focus rewrites attributes and never rebuilds geometry.
- **Level of detail:**
  - Far: layers and modules as solid regions with labels.
  - Middle: packages as clusters.
  - Near: individual type glyphs and their labels.
  - Edges are drawn only for the focused neighbourhood (configurable depth), never all at once.
  - In the PDSL visualiser, a stage far from the current one is drawn as a summary plane.
- **Focus + context:** the selected concept or item and its neighbourhood render at full
  strength. Everything else stays visible but dimmed and unlabelled, so position always carries
  meaning.
- **Labels:** labels are drawn only for the visible, focused or near items, capped per frame, and
  laid out to avoid overlap. Text is never rasterised for every node.
- **Precomputed layout (D9):** the browser does no layout work. Positions are deterministic, so a
  type stays where a developer last saw it across regenerations.
- **Aggregates (D10):** generated classes collapse to one node. Large packages show a count until
  zoomed.
- **Picking:** a GPU pick pass (id colours rendered off-screen) is used, because raycasting over
  10^4 instances on every pointer move is too costly.
- **Budget:** the acceptance target is no visible stall while orbiting the full concept graph on
  an integrated-GPU laptop. The JSON must load and parse in under a second.

### Accessibility

**Decision: every task in both apps can be done with the 2D elements alone.** The 3D view is the
spatial explanation, not the only way to use the apps.

- Search, the breadcrumb trail, the back/forward history, the details panel, the legend/minimap
  and the PDSL stage stepper are semantic HTML (lists, buttons, links, landmarks). The 3D view
  follows the selection made there, and the reverse.
- Everything is keyboard operable, with a visible focus indicator. Arrow keys move between
  siblings, parent and child in the trail and between stages in the stepper.
- A screen reader announces the current selection (`aria-live`) as its kind, name, location and
  relationship counts.
- Colour is never the only carrier of meaning: glyph shape encodes type kind, and gaps are dashed
  and labelled. The palette has sufficient contrast in light and dark themes.
- `prefers-reduced-motion` replaces camera flights with cuts.
- When WebGL2 is unavailable, the apps say so and keep the 2D navigation working (D13).

### Concept explorer design

**Outcome:** a developer starts from a concept and moves spatially through the layers, modules,
packages and types that realise it.

- **Space:**
  - The six layers (`base → compute → domain → engine → extern / studio`) are stacked tiers,
    bottom to top, mirroring the layer diagram in `docs/internals/concept-map.md` Part I.
  - Modules are regions on their tier, arranged so a module sits above the modules it depends
    on.
  - Packages are clusters inside a module.
  - Types are glyphs inside a package, with the glyph shape set by kind: interface, abstract
    class, class, enum/record.
- **Entry points:** the start view lists the concepts of the concept map:
  - the foundational spine (Part I);
  - each type-alignment family (Part II: spatial functions, intersection, graphs, fields on
    grids, neural dynamics, audio processing, tokenization, audio autoencoders, transformer
    configurations, neural encoders, chemical structure, asynchronous evaluation);
  - each layer's map;
  - the consult concept map entries.

  Choosing one highlights the types that realise it and flies through them in layer order.
- **Relationships:** extends/implements edges point up to supertypes and down to subtypes, and
  can be toggled. The cross-link Part I calls out (`MemoryData` and `Producer` both extend `Node`)
  is visible as edges converging on `Node`.
- **Gaps:** each recorded gap is a dashed marker between the types it concerns (or on the single
  type, for an unmet contract), with its text and a link to its section in the concept map.
- **2D navigation:**
  - search over concepts, modules, packages and types;
  - a breadcrumb trail layer › module › package › type, with back/forward;
  - a details panel showing kind, package, supertypes, subtypes and concept-map entries, with
    links to the module README, the concept-map section and the source;
  - a legend of layers and modules that doubles as a clickable minimap.

### PDSL visualiser design

**Outcome:** given a PDSL document, the user sees each processing step spatially and how each
item became the next.

- **Space:** one plane per stage, front to back:
  1. Source and tokens.
  2. Parse tree: `Program`, its definitions and statements, and the expression nodes under them.
  3. Interpreted structure: the layer, model, config, data and state definitions, with argument
     and data-block bindings.
  4. Built graph: the blocks, nested as built. A box's footprint shows its output shape, and its
     edges show the data flow through `branch`, `accum`, `product`, `concat_blocks` and
     `accum_blocks`.
  5. Compiled form: the compiled model's operation list, and the generated source when the trace
     carries a profile.

  `becomes` threads connect an item to what it produced in the next stage.
- **2D linking:**
  - The source text panel highlights the selected item's span, and selecting text selects the
    smallest item covering it.
  - The stage stepper (previous/next, or a stage list) moves the camera between planes.
  - The details panel shows the input/output `TraversalPolicy`, parameters and weight shapes, the
    definition the item came from and, for compiled items, the operation name and source.
- **Errors:** a parse or interpretation error ends the trace at the failing stage. The visualiser
  shows every stage reached and the error at its source position.

### PDSL trace hook design

**Outcome:** a structured, opt-in record of one PDSL processing run, available to any tool.

- **Opt-in and non-invasive:**
  - A trace is attached to a `PdslLoader`, the same seam that already accepts a primitive
    registrar (`PdslLoader(Consumer<PdslInterpreter>)`).
  - A loader without a trace records nothing, allocates nothing extra, and behaves exactly as
    today.
  - Recording observes and never decides: it holds references to what the pipeline produced
    and never changes what is built.
  - There is no static or global state.
- **What it records, in order:**
  1. The source text.
  2. The tokens (type, value, line, column).
  3. The `PdslNode.Program`, with each node's span. Nodes carry only a start line and column
     today, so the parser records an end position from the last token it consumed. Synthetic
     `InlineBlock` nodes keep the positions the parser gives them.
  4. The interpreter's definitions and the bindings in scope.
  5. Each `Block` built for each statement, nested as built, with input and output
     `TraversalPolicy`, its weight/parameter shapes, and the node it came from.
  6. When compilation is requested, the `CompiledModel` structure and, when profiling is on, the
     existing `OperationProfileNode`.
- **Entry point (in `ar-tools`):**
  - Inputs: a document (a file or a bundled resource), an entry layer or model name, an input
    shape, and a JSON binding of argument shapes and values. Weights are zero-filled at those
    shapes (D11).
  - Output: `pdsl-trace.json` in the shared envelope.
  - Compilation runs on the default backend. The trace records structure only, so no backend
    choice changes what is shown.

### Survey — the concept map today

- **`docs/internals/concept-map.md`** (756 lines) has two parts.
  - **Part I — Layered concept overview** gives:
    - the stack `base → compute → domain → engine → extern / studio`;
    - the foundational spine table: `Producer`, `Evaluable`, `Process`,
      `Expression`/`Scope`/`Computation`, `TraversalPolicy`, `MemoryData`, `PackedCollection`,
      `CollectionProducer`, `CollectionFeatures`, each with its module and a deeper internals
      document;
    - the cross-link through `Node`;
    - a per-layer index table.
  - **Part II — Type-alignment families and known gaps** has twelve numbered families, each with:
    - a table of `Type | Declared as | Module (package) | Members`, which gives the source-verified
      `extends`/`implements` relationships;
    - a `### Gaps` list of relationships the type system does not yet express, or declared
      contracts not honoured at runtime.

    It closes with "How to use this map".
- **Per-layer maps:** `base/`, `compute/`, `domain/`, `engine/`, `extern/` and
  `studio/concept-map.md`, about 480 lines together. Each maps its layer's modules and concepts,
  with tables of concept, module (package) and role.
- **`docs/internals/consult-concept-map.md`** is the machine-readable map consult retrieves
  against. It has one `##` entry per concept, each with these bold-labelled fields:
  - Concept;
  - Module;
  - Canonical types;
  - Extension points;
  - Near-duplicates and anti-patterns;
  - Keywords.
- **`tools/mcp/common/concept_map.py`** parses the consult map into `ConceptEntry` objects and
  scores them against questions. `undeclared_types` backs the upkeep check. It depends on no
  project modules.
- **`scripts/check-concept-map.py`** loads the consult map and builds a
  `tools/mcp/common/snapshot_index.py` index of declared types. It fails when an entry names a type
  the tree no longer declares. It is deliberately not wired into CI (CI-file lock).
- **`tools/mcp/common/snapshot_index.py`** indexes paths, declared type names (Java, including
  nested types, and Python classes) to their files, imported external names, scripts and
  constants. It does not record packages or supertypes yet; Stage 1 item 1.1 adds them.
- **Module and package structure:**
  - `llms.txt` lists every module by layer, with its README, its `docs/modules/*.html` page and
    its layer's concept map.
  - The layer READMEs (`base/README.md` … `studio/README.md`) are the module-by-module reference.
  - The root `pom.xml` lists the modules in layer order.
  - Counted from `src/main/java`, the hand-written Java type files are about:

    | Layer | Type files |
    |---|---|
    | base | 590, plus about 10,000 generated classes in `base/hardware` |
    | compute | 200 |
    | domain | 310 |
    | engine | 380 |
    | extern | 8 |
    | studio | 230 |
- **Documentation portal:**
  - `docs/index.html` is a static site with hand-written `docs/js/docs.js` and `docs/css/style.css`.
  - `docs/README.md` says to open it directly in a browser.
  - No workflow publishes it today.

### Survey — the PDSL pipeline today

The language core is `domain/graph`, package `org.almostrealism.dsl`: 14 classes, about 6,400
lines. The language is documented in `docs/internals/pdsl-language.md`.

1. **Source → tokens:** `PdslLexer.tokenize()` returns `PdslToken`s, each with a type, a value, a
   1-based line and a column. Tokens have no offset or end.
2. **Tokens → parse tree:** `PdslParser.parse()` returns a `PdslNode.Program`, and errors are a
   `PdslParseException`.
   - Node classes:
     - Top level: `Import`, and the definitions `ConfigDef`, `DataDef`, `StateDef`, `LayerDef`
       and `ModelDef`.
     - Statements: `LetStatement`, `ReturnStatement`, `BranchStatement`, `AccumStatement`,
       `ProductStatement`, `ConcatBlocksStatement`, `AccumBlocksStatement`, `StackStatement`,
       `ForStatement`, `ForEachChannelStatement` and `ExpressionStatement`.
     - Expressions: literals, `Identifier`, `ShapeLiteral`, `FunctionCall`, `BinaryOp`,
       `UnaryOp`, `FieldAccess`, `Subscript`, `InlineBlock` and `WeightRef`.
   - Every node has a start line and column only. The parser synthesises some `InlineBlock`s.
   - `PdslLoader.parse`, `parseResource` and `parseResources` are the usual entry points; the
     resource forms follow imports transitively.
3. **Parse tree → interpreted structure:** `PdslInterpreter` sorts the definitions into layer,
   model, config, data and state maps.
   - Names are resolved through an `Environment` whose outermost scope is a `ProgramScope`, and
     data blocks are pre-populated into it.
   - Built-ins live in `PdslBuiltins`, and primitives in `PdslPrimitive`.
   - `PdslLoader` makes a fresh interpreter for each call.
4. **Interpreted structure → built graph:**
   - `PdslLoader.buildLayer(program, name, inputShape, args)` returns a `Block` (in practice a
     `SequentialBlock`).
   - `buildModel` returns a `Model`, with an overload that takes a `WeightGroup`.
   - `evaluateConfig` and `evaluateDataDef` return maps.
   - Shapes come from `Block.getInputShape()`/`getOutputShape()`, and `Model.getBlocks()` lists
     the blocks.
5. **Built graph → compiled computation:** `Model.compile(...)` delegates to
   `CompiledModel.compile`.
   - It builds and optimises a setup `OperationList`.
   - It pushes the forward cells into a forward `OperationList`, which is flattened and
     optimised.
   - It adds a backward pass when backpropagation is on.
   - With an `OperationProfile`, operations are recorded in the existing profile tree
     (`OperationProfileNode`, `base/code`), which saves to XML and is read by the `ar-tools`
     profile viewers.
- **Hooks today:**
  - The only hook is the `PdslLoader(Consumer<PdslInterpreter>)` primitive registrar. The
    interpreter also accepts `registerPrimitive` and a multi-channel dispatcher.
  - There is no listener or trace.
  - `Block.describe()` returns a string. There is no JSON or graph export of a block or model.
- **Extensions:**
  - `PdslExtension.discover()` loads services through `ServiceLoader`. The only provider is
    `ar-ml`'s `AttentionPrimitives`.
  - The audio DSP primitives in `studio/compose` are registered explicitly, through the loader's
    registrar.
- **Bundled documents:**

  | Directory | Documents |
  |---|---|
  | `engine/ml/src/main/resources/pdsl/` | 23 (for example `feed_forward`, `transformer_block`, `attention`, `llama2`, `qwen3`, `clap2`), plus 7 in `audio/` and 3 in `midi/` |
  | `studio/bioscience/src/main/resources/pdsl/` | 1 (`connectome`) |
  | `engine/ml/src/test/resources/pdsl/` | 22 test fixtures, plus 10 in `imports/`, 3 in `rejected/` and 4 in `tutorial/` |
  | `studio/compose/src/test/resources/pdsl/audio/` | 5 |
- **End-to-end tests usable as trace fixtures:**
  - `PdslLoaderTest` (with `test_layers.pdsl` and `test_model_definitions.pdsl`);
  - `FeedForwardAssetTest` (`feed_forward.pdsl`);
  - `PdslTutorialExamplesTest`;
  - `PdslNestedLayerShapeTest`.
- **Related plan already in progress:** [PDSL for Research and Education](../PDSL_FOR_RESEARCH_AND_EDUCATION.md)
  (`status: in-progress`) proposes overlapping PDSL tooling, none of it built yet:
  - its design principle 7 and "Form follows the picture" idea 5 call for a data-flow diagram
    generated from the parsed program, and for rejecting constructs the diagram cannot show;
  - its Phase 2 proposes `pdsl shapes` (the shape at every line, without running the model) and
    `pdsl check` (parse, binding and shape errors with positions, threading line and column
    through `PdslParseException` and the interpreter's error sites);
  - its Phase 2 runner is a `main` class in `engine/ml`, not in `ar-tools`.

  Item 1.3's parse-node spans and recorded shapes are the data those tools need, and item 1.4's
  built-graph plane is a form of that diagram. See [Open questions](#open-questions).

---

## Open questions

These are points a reviewer raised or this plan's review found that the plan does not settle.
The owner decides each one; none of them blocks filing the Stage 1 tasks as written.

1. **What counts as "published"?** D14 treats a commit as published only when it is an ancestor
   of the remote default branch. A commit pushed to a feature branch (for example the head of an
   open pull request) therefore counts as unpublished, and its export links to the default
   branch with a staleness banner, even though a hosted link to that commit would resolve. The
   alternative is "reachable from any remote-tracking ref". That links more exports precisely,
   but the commit is then kept alive only by a branch or pull request: after a squash merge or a
   branch deletion, the hosted link keeps resolving only while the host retains the pull
   request's refs, and a commit that was pushed but never opened as a pull request can vanish.
2. **One provenance rule in two languages.** The concept-graph exporter (Python, item 1.1) and
   the trace entry point (Java, item 1.3) must both compute `dirty` and `published` the same way.
   That is two implementations of one rule, and they can drift. Alternatives: a shared
   specification in the schema directory with a check in `scripts/check-visualisation-data.py`
   that both agree on the same tree, or a trace that records only `commit` and leaves `dirty`
   and `published` for the sample-trace script (item 1.4) to stamp.
3. **Coordination with the PDSL research plan.** Item 1.3 adds end positions to parse nodes and
   records shapes per block. That plan's `pdsl check` and `pdsl shapes` need the same positions
   and shapes. Should item 1.3 be specified so those tools can reuse `PdslTrace`, so the
   positions are added once? Should its diagram principle ("make the diagram the check") be
   met by the PDSL visualiser, or kept separate? The two entry points also differ in placement
   (`ar-tools` here, `engine/ml` there). Settle the placement before either is built, so PDSL
   tooling does not end up split across two modules.

---

## Getting this plan decomposed

- **The version.** The root `pom.xml` on master holds version **0.78**.
  `tools/ci/resolve-release-scope.sh` reads that version and looks for `docs/plans/<version>/PLAN.md`.
  This plan is therefore in scope for decomposition only once the root `pom.xml` on master holds
  `0.79`. Until then, decomposition run against master would resolve "Common 0.78", whose plan
  directory has no `PLAN.md`.
- **No self-call.** This repository does not run goal decomposition on itself.
  `.github/workflows/goal-decomposition.yaml` is a reusable workflow (`workflow_call` only), and
  no workflow here calls it for Common's own releases. Consumers call it for theirs.
- **The CI change it needs:** a caller workflow, added on a `ci/` branch, that runs on pushes to
  master changing `docs/GOALS.md`, `docs/plans/**` or `pom.xml`, plus a manual dispatch. It calls
  the reusable workflow with `project: Common` and the default version file (`pom.xml`). Because
  the framework and the tracker project are the same, every task goes into the one release. This
  plan does not make that change.
- **No goals document yet.** `docs/GOALS.md` does not exist in this repository. The decomposition
  prompt works from the release plan alone when it is absent. A goals document for Common is
  worth writing, so later plans have a stated "why".
- **Existing tasks.** The four Stage 1 tasks above already exist, in the backlog stage and linked
  to the workstream that wrote this plan. Their source is not decomposition's own, so
  decomposition treats them as already tracked and does not file duplicates. When it needs a
  dependency on one of them, it names that task in `blocked_by`.
