---
status: completed
created: 2026-12-09
closed: 2026-12-09
tracker: [b1931f50-749c-4fb8-ad5e-bd22604f2ac6]
---

# Concept visualisation foundation: shared viewer shell, data envelope and concept-graph export

**Tracker task:** b1931f50-749c-4fb8-ad5e-bd22604f2ac6 — "Concept visualisation foundation:
shared viewer shell, data envelope and concept-graph export". This is Stage 1 item 1.1 of the
Common 0.79 objective "Concept visualisation for developer comprehension". The release plan
that took decisions D1–D13 lives on the `plan/common-0.79` branch (PR #1260), not on this
branch; the decisions this work depends on are restated where they are used below. Two web apps build on this
foundation — a concept explorer (item 1.2) and a PDSL processing visualiser (item 1.4) — so
everything delivered here must serve both. A parallel workstream (task 0fde4aab, item 1.3) is
planning the PDSL trace hook, which emits a `pdsl-trace` payload in the *same* envelope defined
here; the envelope's shared part is fixed by this plan and must not drift.

## Outcome

A developer can, with no Maven build and no npm toolchain:

1. Run `python3 scripts/export-concept-graph.py` and get, in a few seconds, a schema-valid
   `docs/visualise/data/concept-graph.json` describing every layered module (`base` → `studio`)
   as a graph of layers, modules, packages, types and their `extends`/`implements` edges, enriched
   with the concept map's type-alignment families and gaps, with a **deterministic precomputed
   3-D layout**.
2. Run `python3 scripts/check-visualisation-data.py` to regenerate the export and validate it
   against the JSON Schema; it exits 0 on master and non-zero once a concept-map type is renamed.
3. Serve `docs/` with one command and open `docs/visualise/shared/demo.html` to see the whole
   graph rendered instanced in a three.js scene, click a glyph to fill a details panel, and find
   `PackedCollection` from the search box — using only the vendored, static ES modules.

Nothing here is wired into CI; that is Stage-1-later (L2) and lives on a `ci/` branch.

## Decisions

The 0.79 release plan already took the architectural decisions D1–D13 (WebGL library, no build
step, placement, one envelope, layout offline, generated classes collapsed, local serve,
WebGL2-only). This plan treats them as settled. The decisions this plan adds, below the release
plan's level, are:

| # | Question | Decision | Why |
|---|---|---|---|
| P1 | Where does the deterministic layout algorithm live? | A new module `tools/mcp/common/graph_layout.py` with `tools/mcp/common/test_graph_layout.py`. **Not** `layout.py`/`test_layout.py` — that name is already taken (see Risks). | It is pure Python with no project dependency, reusable by the PDSL exporter's layout later, and belongs beside the other `tools/mcp/common` building blocks. |
| P2 | How does `snapshot_index.py` grow to carry package/kind/supertypes without breaking its consult role? | A new per-type `type_facts` map keyed by qualified name, added alongside the existing `types` map; `types` and every existing field keep their current shape, and `INDEX_VERSION` bumps to 4. | The index is read by ar-manager at request time; the existing readers must keep working. Adding a parallel map is additive and lets `declares_type`/`type_paths` stay exactly as they are. |
| P3 | Does the exporter read `concept-map.md` (Part II) through `concept_map.py` or a new parser? | Extend `concept_map.py` with a second parser class `AlignmentMap` for `docs/internals/concept-map.md` (Part I spine + layer table, Part II families/members/gaps), kept separate from the existing `ConceptMap` that parses `consult-concept-map.md`. | The two documents have different formats and different jobs (consult retrieval vs human orientation). One module can own both parsers; one class cannot. |
| P4 | How is the layout made stable across runs? | Positions are a pure function of stable ids and the layer/module/package tree, computed with a deterministic, seed-free radial/stratified placement — no RNG, no force simulation, no wall-clock. | D9 requires same input → same positions so a type stays where the developer last saw it. |
| P5 | Which three.js version and how is it vendored? | three.js **r170**, the release vendored by this work: the ES module build (`three.module.min.js`) plus the minified `OrbitControls.min.js`, committed under `docs/visualise/shared/vendor/three/` with the upstream `LICENSE` (MIT) beside them. `VENDORING.md` is the **sole authoritative record** of the version, source URLs and SHA-256s; no other file (this plan included, once merged) is the source of truth. | D1/D2: a vendored static ES module, no bundler. Pin the version in a file, never in code. |
| P6 | How are generated classes handled? | `org.almostrealism.generated.*` (the ~10,000 files in `base/hardware`) collapse to a single aggregate node carrying a `count` attribute; they never enter `nodes` individually. | D10. Keeps the graph at ~1,700 type nodes. |

## Files and modules

### New (all static / Python; no Maven module, no `pom.xml`)

```
docs/visualise/
  README.md                         launch command + what each app is
  schema/
    envelope.schema.json            JSON Schema: the shared envelope
    concept-graph.schema.json       JSON Schema: the concept-graph payload (allOf envelope)
  shared/
    vendor/three/
      three.module.min.js           vendored three.js r170 ES module build
      OrbitControls.min.js          vendored addon (minified build, import patched to the sibling)
      LICENSE                       upstream MIT licence
      VENDORING.md                  version, URL, SHA-256, update procedure
    viewer.js                       scene/camera/picking/instancing API (the shell)
    envelope.js                     load + validate-shape an envelope, index nodes/edges/groups
    chrome.js                       2D chrome: search, breadcrumb, details panel, legend/minimap
    chrome.css                      styles for the 2D chrome (light + dark, high contrast)
    demo.html                       smoke page: loads concept-graph.json through the shell
  data/                             (git-ignored, D6) generated exports land here
scripts/
  export-concept-graph.py           builds docs/visualise/data/concept-graph.json
  check-visualisation-data.py       regenerate + schema-validate; non-zero on drift
tools/mcp/common/
  graph_layout.py                   deterministic layout (P1, P4)
  concept_graph.py                  build_concept_graph(): the envelope in memory (shared by export and check)
  visualise_schema.py               loads/validates envelopes against the JSON Schema (shared by exporter and check)
  test_graph_layout.py              pytest: determinism, bounds, no overlap
  test_export_concept_graph.py      pytest: the exporter end to end on a tiny fixture tree
  test_visualise_demo.py            pytest: demo wiring + envelope.js under Node
```

### Changed

- `tools/mcp/common/snapshot_index.py` — record per-type package/kind/supertypes (P2);
  `INDEX_VERSION` 3 → 4.
- `tools/mcp/common/concept_map.py` — add `AlignmentMap` for `concept-map.md` + the per-layer
  maps (P3).
- `tools/mcp/common/test_snapshot_index.py` — assert the new `type_facts`.
- `tools/mcp/common/test_concept_map.py` — assert `AlignmentMap` parsing.
- `docs/index.html` — add a "Visualise" link in the nav/overview pointing at
  `visualise/README.md` (and `visualise/shared/demo.html`).
- `.gitignore` — ignore `docs/visualise/data/` (D6).

### Explicitly out of scope on this branch

- `.github/workflows/**` and `tools/ci/**` — CI wiring of the check is later item L2, a `ci/`
  branch change (task constraint).
- The two apps (`docs/visualise/explorer/`, `docs/visualise/pdsl/`) — items 1.2 and 1.4.
- The `pdsl-trace` payload schema body — owned by task 0fde4aab; this plan fixes only the shared
  envelope it will nest into, plus a `payloads/README.md` note recording that `pdsl-trace` is
  defined there.

## The envelope schema

The envelope is fixed by the release plan's "Shared data format". The JSON Schema in
`docs/visualise/schema/envelope.schema.json` is Draft 2020-12 and pins the shared shape; the
`concept-graph.schema.json` references it with `allOf` and constrains the `kind`-specific parts.
The `schema` string is the only version marker — never a number in a file name.

### `envelope.schema.json` — field by field

| Field | Type | Meaning |
|---|---|---|
| `schema` | const `"almostrealism-visualise"` | Format marker. A format change changes this string; apps reject anything else. |
| `kind` | enum `"concept-graph"` \| `"pdsl-trace"` | Which payload the file carries. Selects how the app reads `payload`. |
| `generated` | object | Provenance stamp. |
| `generated.commit` | string (sha, or `"unknown"`) | The source commit the export was taken from; the app turns `source` links into repo links at this commit. |
| `generated.at` | string (ISO-8601, UTC) | When it was generated. **Not** used for any logic — display only. |
| `generated.by` | string | The generator, e.g. `"export-concept-graph.py"`. |
| `groups` | array of Group | The nesting containers (layer → module → package → …). |
| `groups[].id` | string, unique | Stable id (e.g. `layer:base`, `module:base/relation`, `package:io.almostrealism.relation`). |
| `groups[].label` | string | Human label shown in chrome and as a region title. |
| `groups[].kind` | string | `layer` \| `module` \| `package` \| `stage` \| `aggregate` (open set; apps ignore kinds they don't style). |
| `groups[].parent` | string \| null | The id of the enclosing group, or null at the root. |
| `nodes` | array of Node | The leaf entities. |
| `nodes[].id` | string, unique, stable | A type node's id is its **qualified name** (D: "ids are stable across runs"). |
| `nodes[].label` | string | Short display name (the simple type name). |
| `nodes[].kind` | string | Glyph selector: `interface` \| `abstract` \| `class` \| `enum` \| `record` \| `annotation` \| `aggregate`. |
| `nodes[].group` | string | The id of the group the node sits in (its package). |
| `nodes[].position` | `[x, y, z]` number triple | Precomputed layout (D9). The browser does no layout. |
| `nodes[].attrs` | object | Free-form, kind-specific (e.g. `count` for the generated aggregate, `supertypeCount`, `subtypeCount`). |
| `nodes[].docs` | array of `{label, path}` | Links to docs (module README, concept-map section). `path` is repo-relative. |
| `nodes[].source` | `{path, line}` \| null | Repo-relative source path and 1-based line; the app links to the hosted repo at `generated.commit`, or to a local path from a checkout. Null for aggregates. |
| `edges` | array of Edge | Relationships. |
| `edges[].from` / `edges[].to` | string | Node or group ids. |
| `edges[].kind` | string | `extends` \| `implements` \| `gap` \| `becomes` \| `flows` \| … (open set). The concept graph uses `extends`, `implements`, `gap`; `becomes`/`flows` are reserved for `pdsl-trace`. |
| `payload` | object | Kind-specific body; shape set by the `concept-graph` / `pdsl-trace` schema. |

**Stability contract for the parallel workstream (task 0fde4aab):** everything above except
`payload` and the `pdsl-trace`-only edge kinds is the shared part. This plan does not change it
after it lands; the PDSL work adds only a `pdsl-trace.schema.json` and reuses the envelope by
`allOf`.

### `concept-graph.schema.json` — `payload`

```jsonc
"payload": {
  "spine":    [ { "id": "...", "concept": "Producer<T>", "where": "base/relation",
                  "what": "A described computation — the recipe, not the result.",
                  "ref": "docs/internals/..." } ],
  "families": [ { "number": 1, "name": "Spatial functions", "anchor": "concept-map.md#1-...",
                  "members": [ "org.almostrealism.algebra.Differentiable", ... ],
                  "gaps": [ { "text": "...", "types": [ ... ], "anchor": "concept-map.md#..." } ] } ],
  "layers":   [ { "id": "layer:base", "builds_on": [], "concepts": "..." } ]
}
```

- **`spine`** — Part I's "foundational spine" table, each row mapped to the type node it names.
- **`families`** — Part II's numbered families: members are node ids (qualified names), gaps carry
  their text, the types they concern, and the anchor to their `### Gaps` entry.
- **`layers`** — Part I's layer table (builds-on order), used to lay the layers out as tiers.

## How the exporter extends `snapshot_index.py` and `concept_map.py`

### `snapshot_index.py` (P2)

Today `build()` records `types: {name -> [paths]}` and `external_types`; `_JAVA_TYPE` captures
only the type name. The extension:

1. Replace the single-group `_JAVA_TYPE` match with a capture of the **declaration keyword** and
   the **`extends`/`implements` clause** up to the class body `{`. A regex is sufficient for the
   declaration line; a brace-counting fallback is not needed because declarations end at the first
   `{` or `;`.
2. Derive each type's **package** from a `package ...;` match at the top of the file.
3. Add `index["type_facts"]` keyed by **qualified name** (`package + "." + simpleName`):
   `{ "simple": "...", "package": "...", "path": "rel/Path.java", "line": N, "kind": "interface|class|abstract|enum|record|annotation", "extends": [ ... ], "implements": [ ... ] }`.
   `kind` is `abstract` when the modifiers contain `abstract`, else the declaration keyword.
   `extends`/`implements` hold the **simple names** as written (generics stripped); resolving them
   to qualified names is the exporter's job (below), because the index must stay dependency-free.
4. Bump `INDEX_VERSION` to 4. `SnapshotIndex` gains a `type_facts(qualifiedOrSimple)` reader and a
   `qualified_names()` iterator. The existing `types`, `declares_type`, `type_paths`,
   `external_types` and every consult path are unchanged — this is purely additive.

Nested types: `type_facts` is built by a nesting-aware scan, not the single-line regex alone. The
file's comments and string/char literals are blanked (offsets kept), each declaration is matched
with its modifiers, and a stack of enclosing type bodies is kept by brace depth, so a nested type
is keyed `package.Outer.Inner` (with `outer` recorded) and two nested types sharing a simple name
under different outer types stay distinct. A type declared inside a method body is keyed under the
type whose body holds the method. Where a nested type's supertypes cannot be resolved, the exporter
leaves the edge out rather than guessing (recorded as a dropped-edge count, see Upkeep).

### `concept_map.py` (P3)

Add an `AlignmentMap` class (and `AlignmentMap.load()/parse()`), parsing
`docs/internals/concept-map.md` and, by the links in its layer table, the per-layer
`*/concept-map.md` files:

- **Part I**: the "foundational spine" table → `SpineEntry(concept, where, what, ref)`; the layer
  table → `LayerEntry(layer, builds_on, concepts, per_layer_map_path)`.
- **Part II**: each `## N. Name` section → `Family(number, name, anchor, members, gaps)` where
  `members` come from the `| Type | Declared as | Module (package) | Members |` table (the first
  column's backticked type, the package from the third column) and `gaps` come from the `### Gaps`
  bullet list under it (`Gap(text, types, anchor)`, types being the backticked names in the bullet).

`AlignmentMap` reuses `_BACKTICK_TYPE` and the heading machinery already in the module. It does not
touch `ConceptMap`; the two coexist. The exporter resolves family members and spine concepts to
node ids via the index's `type_facts` (qualified name), which is also what the upkeep check keys on.

### `export-concept-graph.py`

1. `index = SnapshotIndex(build(repo_root, roots=LAYERED_MODULE_SRC_ROOTS))`, where the roots are
   the `src/main/java` trees of `base` → `studio`. Generated declarations are **retained** in the
   index (so their number is known) and collapsed only while nodes are built (step 3).
2. Build groups: one per layer, module, package. Module parent is its layer; package parent is its
   module. Layer builds-on order comes from `AlignmentMap`. A package group's id carries its module
   (`package:engine/ml/org.almostrealism.ml`), because one Java package can be split across modules
   and a group has one parent.
3. Build nodes from `index.type_facts()`: one per hand-written type, `kind` from the index,
   `group` = its package, `source` = `{path, line}`. Collapse `org.almostrealism.generated.*` into
   one `aggregate` node with `attrs.count`.
4. Build edges: for every type, resolve each `extends`/`implements` simple name against the index's
   qualified names (prefer same-package, then imported names from the file, then a unique global
   match); emit `extends`/`implements` edges to resolved targets only. Add `gap` edges from
   `AlignmentMap` gaps between the types they concern.
5. Attach the `concept-graph` payload (`spine`, `families`, `layers`) with member ids resolved.
6. Compute positions with `graph_layout.layout(groups, nodes, depends_on)` (below), `depends_on`
   being each module's `ar-*` dependencies read from its `pom.xml`, and write them into
   `nodes[].position`.
7. Stamp `generated` (`commit` from `git rev-parse HEAD` when in a checkout, else `"unknown"`;
   `at` from the current UTC time; `by` = the script name).

Steps 1–7 are `concept_graph.build_concept_graph(root) -> dict`, which returns the envelope **in
memory** and writes nothing. The export script validates it (shared `visualise_schema.py`), failing
loudly if the export does not satisfy its own schema, and writes it to
`docs/visualise/data/concept-graph.json` or `--out PATH`. The upkeep check calls the same function
and validates the in-memory result, so it neither mutates the ignored working tree nor reads a
stale file.

## The deterministic layout algorithm (`graph_layout.py`, P4)

A pure function `layout(groups, nodes, depends_on=None) -> {node_id: [x, y, z]}`, deterministic and
seed-free. `depends_on` maps a module group id to the module group ids it depends on; it is the
only input to the dependency nudge, so the rule below is implementable from the declared inputs:

- **Y (vertical) = layer tier.** The six layers stack bottom-to-top in builds-on order
  (`base` at `y=0`, `studio`/`extern` at the top), mirroring Part I's layer diagram. Each layer
  occupies a fixed Y band.
- **Within a layer, modules are placed on a circle** (or a stable grid) ordered by module id, so a
  module keeps its angular slot across runs. A module is nudged toward the modules it depends on
  (from `depends_on`) by a *fixed* distance in the direction of their ring slots' mean, computed
  once in closed form, never by iterative relaxation.
- **Within a module, packages are sub-clusters** on a golden-angle spiral indexed by the package's
  sorted position; within a package, type glyphs are placed on a 3-D golden spiral indexed by the
  type's sorted position. Index → angle/radius is a closed-form function that does **not** depend
  on the package's size, so a type's position is a pure function of `(package, sorted-index)`:
  adding a type moves only the types that sort after it in the same package, and adding a node
  anywhere else moves nothing.
- **No RNG, no `Math.random`, no wall-clock, no force simulation.** Same input → same output (the
  determinism test asserts byte-identical positions across two runs and stability of an existing
  node's position when an unrelated node is added).

The algorithm targets 10^4 nodes; it is O(n) placement, so it runs in well under a second. Positions
are plain floats; the browser only renders them.

## The viewer shell module structure (`docs/visualise/shared/`)

Plain ES modules imported by `<script type="module">`; no bundler. The shell keeps three.js behind
a small API so an app never reaches past it (release plan: "replaceable without changing the apps").

- **`viewer.js`** — `createViewer(canvas, options)` returning an object with:
  `setGroups/setNodes/setEdges(data)` (builds one `InstancedMesh` per glyph `kind`, per-instance
  colour + scale attributes for highlight/dim); `onPick(cb)` (a GPU id-colour pick pass rendered
  off-screen, not raycasting per pointer move); `flyTo(id)` (animated orbit move, replaced by a cut
  under `prefers-reduced-motion`); `setFocus(id, ids)` (focus+context: enlarge `id`, keep the `ids`
  neighbourhood bright, dim the rest, draw edges only for the focused neighbourhood — the chrome
  resolves `ids` from the envelope, by neighbourhood depth for a node or subtree for a group); a
  label layer with level-of-detail
  (labels only for near/focused nodes, capped per frame). Orbit controls come from the vendored
  `OrbitControls.js`. If WebGL2 is unavailable, `createViewer` returns a null renderer and reports
  it, and the 2D chrome keeps working (D13).
- **`envelope.js`** — `loadEnvelope(url)` fetches the JSON, shape-checks it (schema marker + the
  required top-level keys), and indexes nodes/edges/groups by id, exposing neighbour/ancestor
  lookups the chrome and viewer share. Kind-agnostic, so both apps reuse it.
- **`chrome.js` / `chrome.css`** — the 2D navigation surface as semantic HTML (lists, buttons,
  links, landmarks): a search box over groups and nodes, a breadcrumb trail (layer › module ›
  package › type) with back/forward history, a details panel (kind, package, supertypes, subtypes,
  concept-map entries, source + README links), and a legend that doubles as a clickable minimap.
  Selection is two-way bound with the viewer. Keyboard operable with a visible focus ring; the
  current selection announced via `aria-live`; glyph **shape** (not only colour) encodes kind;
  palette has contrast in light and dark themes.
- **`demo.html`** — the smoke page: imports the shell, `loadEnvelope('../data/concept-graph.json')`,
  renders it instanced, wires picking to the details panel. This is what item 1.2/1.4 replace with
  the real apps, and what the demo smoke check loads.

## Vendoring three.js (P5)

- **Version:** three.js **r170** (the current release; pin the exact version in
  `VENDORING.md`, never in source — consistent with "never reference version numbers" by keeping
  it in a dedicated record file, not scattered through code).
- **Licence:** MIT. The upstream `LICENSE` is committed verbatim at
  `docs/visualise/shared/vendor/three/LICENSE`.
- **Location:** `docs/visualise/shared/vendor/three/` — `three.module.min.js` (the ES module build)
  and `OrbitControls.js` (the examples addon, patched only in its import path to point at the
  sibling module build). `VENDORING.md` records the version, the exact download URLs, the SHA-256
  of each file, and the one-line procedure to update (download, replace, update the hashes). No npm,
  no `package.json`, no lockfile.

## Local launch

ES modules do not load from `file://`, so the apps are served (D7). Documented in
`docs/visualise/README.md`:

```
python3 -m http.server --directory docs 8000
# then open http://localhost:8000/visualise/shared/demo.html
```

`docs/index.html` gains a "Visualise" entry linking to `visualise/README.md` and the demo page.
Publishing to pages is later item L1.

## The upkeep check (`scripts/check-visualisation-data.py`)

Modelled on `scripts/check-concept-map.py` (same `sys.path` insert of `tools/mcp/common`, same
exit-code discipline):

1. Regenerate `concept-graph.json` into a temp path (not the committed `data/`, which is git-ignored
   and may be stale).
2. Validate it against `envelope.schema.json` + `concept-graph.schema.json` via `visualise_schema.py`.
3. Fail (exit 1) when a **concept-map type cannot be resolved** to a declared type — i.e. a spine or
   family member named in `concept-map.md`/`consult-concept-map.md` that `index.declares_type`
   rejects. This is the visualisation analogue of `check-concept-map.py` and is what makes the
   acceptance test "non-zero after a concept-map type is renamed" pass.
4. Exit codes: `0` ok; `1` schema-invalid export or an unresolved concept-map type; `2` a required
   input document is missing. Report (not fail on) the count of dropped `extends`/`implements` edges
   whose supertype did not resolve, so a genuine but unrelated unresolved import does not wedge the
   check.

The PDSL trace export is validated by the same script when the `ar-tools` build is present (it is
not, here); on this branch the check covers the concept graph only. Not wired into CI (task
constraint); run directly.

## Tests

- **`tools/mcp/common/test_snapshot_index.py`** (extend): build the index over a tiny fixture tree
  with an interface, an abstract class, an enum and a record across two packages; assert
  `type_facts` records the correct package, kind, and `extends`/`implements` simple names, and that
  `INDEX_VERSION` is 4 and the legacy `types`/`declares_type` behaviour is unchanged.
- **`tools/mcp/common/test_concept_map.py`** (extend): parse a fixture `concept-map.md` with one
  Part II family + a `### Gaps` bullet; assert `AlignmentMap` yields the family, its members (with
  packages), and the gap text/types/anchor; assert the existing `ConceptMap` tests still pass.
- **`tools/mcp/common/test_graph_layout.py`** (new): assert determinism (two `layout()` calls →
  identical positions), that an existing node's position is unchanged when an unrelated node is
  added, that layers occupy disjoint Y bands, and that no two nodes in a package coincide.
- **`tools/mcp/common/test_export_concept_graph.py`** (new): run the exporter against a small
  fixture repo tree (a handful of types across two layers) and assert the output validates against
  the schema, that `generated.commit` is filled, that a generated-package type collapses to one
  aggregate node, and that an `extends` edge between two fixture types is present.
- **Demo smoke check**: a pytest (`test_export_concept_graph.py` or a small
  `test_visualise_demo.py`) that (a) asserts `demo.html` imports the vendored three.js path and
  `loadEnvelope`, and (b) optionally, when `node` is available, loads `envelope.js` under Node and
  runs `loadEnvelope` over a generated fixture envelope to confirm it parses and indexes without a
  browser. The browser-rendering acceptance ("clicking a glyph fills the details panel") is a manual
  step documented in `README.md`; the automated smoke check verifies the wiring, not the pixels.

Run the Python tests narrowly, e.g.
`python3 -m pytest tools/mcp/common/test_export_concept_graph.py tools/mcp/common/test_graph_layout.py`.

## How the work splits into commits

All land as one harness commit, but as distinct logical phases, built bottom-up so each phase is
testable before the next:

1. **Index + alignment parsing.** Extend `snapshot_index.py` (`type_facts`, P2) and `concept_map.py`
   (`AlignmentMap`, P3) with their tests. No visualisation yet; `check-concept-map.py` still passes.
2. **Schema + layout + exporter.** Add `docs/visualise/schema/`, `graph_layout.py`,
   `visualise_schema.py`, `scripts/export-concept-graph.py`, `scripts/check-visualisation-data.py`,
   and their tests; `.gitignore` for `docs/visualise/data/`. End of this phase, the acceptance
   "exports a schema-valid file in seconds / check exits 0 / non-zero on rename" holds.
3. **Viewer shell + vendoring + launch.** Add `docs/visualise/shared/` (vendored three.js,
   `viewer.js`, `envelope.js`, `chrome.*`, `demo.html`), the demo smoke check,
   `docs/visualise/README.md`, and the `docs/index.html` link. End of this phase, serving `docs/`
   and opening the demo renders the graph.

## Risks and open questions

| # | Risk / question | Recommended answer |
|---|---|---|
| R1 | **`layout.py`/`test_layout.py` name clash.** `tools/mcp/common/test_layout.py` already exists but tests *module-name collisions*, not graph layout; the dir is a flat module namespace (no package for tests). A `layout.py` + `test_layout.py` would collide and confuse. | Name the module `graph_layout.py` and its test `test_graph_layout.py` (P1). Confirmed by reading the existing file. |
| R2 | **Regex supertype extraction is imperfect** (generics with nested `<>`, multi-line `implements` lists, annotations between modifiers and keyword). | Parse the declaration up to the first `{`/`;`, strip balanced `<...>`, split the `implements` list on commas. Resolve names best-effort; drop (and count) edges that don't resolve rather than emit wrong ones. A full Java parser is out of scope for a Python, build-free exporter. |
| R3 | **Supertype name resolution ambiguity** (same simple name in two packages). | Resolve in order: same package → a name imported by the declaring file (`external_types` is global, so read the file's own imports in the exporter) → a unique global `type_facts` match; otherwise drop the edge and count it. The check reports the dropped count. |
| R4 | **three.js r170 may be superseded before merge.** | r170 is what was vendored; a later update changes the files and `VENDORING.md` together, following its update procedure, and `VENDORING.md` stays the only authoritative version record. The shell uses only `InstancedMesh`, `ShaderMaterial` id-colour picking and `OrbitControls`, which are stable across recent majors. |
| R5 | **`concept-map.md` Part II is prose-with-tables and may not parse cleanly** for every family (notes, unclear-gaps). | `AlignmentMap` extracts what is structured (the member table's first/third columns, the `### Gaps` bullets' backticked types) and treats free prose as the gap's `text`. Families it cannot parse are reported by the check, not silently dropped. Tested against the real document in phase 1. |
| R6 | **Demo "renders / picking fills the panel" is not automatable headlessly** without a WebGL context. | Automate the wiring (imports present, `envelope.js` parses a fixture under Node); document the visual acceptance as a manual step in `README.md`. Do not fake a pass. |
| R7 | **Envelope drift vs the parallel PDSL workstream (0fde4aab).** | This plan fixes the shared envelope and commits not to change it after landing; PDSL adds only `pdsl-trace.schema.json` via `allOf`. The `edges[].kind` and `groups[].kind` sets are open, so PDSL adds `becomes`/`flows`/`stage` without a schema change here. |
| R8 | **Index size** — adding `type_facts` roughly doubles the per-type data in the image's snapshot index, read by ar-manager. | `type_facts` is compact (simple strings) and only ~1,700 hand-written types; generated classes are excluded. Acceptable; measured in phase 1 if the written index grows unexpectedly. |
| R9 | **CI wiring temptation.** The check is useful in CI, but CI files are locked to `ci/` branches. | Leave it unwired here; file/track L2 as a `ci/` follow-up (it is already in the release plan's later stages). Do not touch `.github/` or `tools/ci/` on this branch. |

## Implementation notes

Where the delivered work differs in detail from the text above, and why:

- **Schema validation needs no installed package.** `jsonschema` is not available to the build-free
  tooling, so `visualise_schema.py` implements the Draft 2020-12 subset the two schemas use and
  rejects any other keyword loudly rather than half-checking it. Uniqueness of ids and resolution of
  `group`/`parent`/edge ends, which JSON Schema cannot express, are checked by `envelope_integrity`.
- **`OrbitControls.min.js`, not `OrbitControls.js`.** The repository's comment-length check applies
  to every committed `.js` file, vendored ones included, and the addon's unminified source carries
  long comments, so the CDN's minified build is vendored (like the core module) and its one import
  specifier is patched to the sibling file. `VENDORING.md` records both hashes.
- **Package group ids carry their module** (`package:engine/ml/org.almostrealism.ml`): several Java
  packages are split across modules, and a group has exactly one parent.
- **Payload additions:** spine rows carry `ids` (every type a row names) beside `id`; anchors and
  `ref`s are repository-relative; `payload.dropped_edges` records the external and unresolved
  supertype counts the check reports.
- **Rendering was verified in a browser.** Headless Chrome loading `demo.html` from `file://`
  rendered the six tiers, the details panel, breadcrumb, focus dimming and neighbourhood edges for
  `?select=org.almostrealism.collect.PackedCollection`, and synthetic clicks through the id-colour
  pick pass returned valid node ids. The automated smoke test still covers only the wiring and
  `envelope.js` under Node; the README keeps the manual check for future changes to the shell.
