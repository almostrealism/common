---
status: completed
created: 2026-12-09
closed: 2026-12-10
tracker: [c9e2bd72-df3f-4c37-8ee2-adb00357e29e]
---

# Concept explorer v1: spatial browsing of layers, modules, packages and types from a concept

**Tracker task:** c9e2bd72 — "Concept explorer, first version: spatial browsing of layers,
modules, packages and types from a concept". This is Stage 1 item 1.2 of the Common 0.79
objective "Concept visualisation for developer comprehension". The release plan that took the
objective's decisions D1–D13 lives on the `plan/common-0.79` branch (PR #1260),
`docs/plans/0.79/PLAN.md`, section "Concept explorer design"; the decisions this work depends
on are restated where they are used below.

This item builds directly on the **visualisation foundation** (Stage 1 item 1.1), delivered by
PR #1269 (`docs/plans/PLAN-20261209-visualise-foundation.md`) and now merged to `master`. The
foundation is the one source of the shared
viewer shell (`docs/visualise/shared/`), the envelope and concept-graph JSON schemas
(`docs/visualise/schema/`) and the `scripts/export-concept-graph.py` exporter. This plan uses
those APIs as they actually are; it does not redesign them. Where the explorer needs something
the shell does not yet have, this plan lists it as a small, named addition to
`docs/visualise/shared/` (see [Minimal shell additions](#minimal-shell-additions)) and keeps it
to the smallest change that serves both this app and the PDSL visualiser (item 1.4).

## Outcome

A developer serving `docs/` and opening `docs/visualise/explorer/` can, with no Maven build and
no npm toolchain:

1. **Start from a concept.** A start panel lists the concept map's own entry points read from the
   export's payload: the foundational spine (`Producer`, `Evaluable`, `Process`,
   `PackedCollection`, `CollectionProducer`, …), the Part II type-alignment families, and the six
   per-layer maps. Choosing one highlights the types that realise it across layers, frames the
   camera on them, and dims everything else (focus + context). The start panel lists every concept
   entry point exhaustively; the shell's search box is the fourth entry point, reaching any module,
   package or type in the graph, and selecting a type surfaces, in its details panel, the
   concept-map entries (spine, family, gaps) that mention it.
2. **Move spatially outward.** From a highlighted concept the developer steps to a member type and
   then walks the group tree — layer → module → package → type — through the breadcrumb trail and
   back/forward history, with the camera following each selection.
3. **See relationships and gaps.** The focused type's `extends`/`implements` edges are drawn
   (toggleable); its supertypes and subtypes are listed in the details panel. The concept map's
   recorded gaps are drawn as dashed "missing-link" markers between the types they concern, and a
   gap's text and map anchor appear in the panel when it is selected.
4. **Do all of it without the 3-D view.** Search, the trail, the details panel (with doc and
   source links), and the legend/minimap are semantic HTML, keyboard operable, and announced to a
   screen reader. The 3-D scene follows the 2-D selection and the reverse; when WebGL2 is absent
   the app says so and the 2-D navigation still works.
5. **Share a view by URL.** The selected concept or node is reflected into the URL, and opening
   that URL restores the selection.

Nothing here is wired into CI; publishing to pages (L1) and running the data check in CI (L2) are
later items on a `ci/` branch.

### Acceptance (run it)

Matches the release plan's item-1.2 acceptance and the tracker task's "done when":

- Export (`python3 scripts/export-concept-graph.py`), serve (`python3 -m http.server --directory
  docs 8000`) and open `/visualise/explorer/`.
- Choosing the foundational spine highlights `Producer`, `Evaluable`, `Process`,
  `PackedCollection`, `CollectionProducer` (and the rest of the spine) in `base` and `compute`,
  frames them, and stepping outward from a member reaches every module whose types extend or
  implement them.
- Choosing an alignment family (for example "Spatial functions") shows its members across modules
  and its gaps as dashed markers; selecting a gap shows its text.
- From the search box, using only the keyboard and the 2-D panels, a developer reaches a type's
  details and source link and walks its supertypes.
- The full graph stays interactive (no visible stall while orbiting) on an integrated-GPU laptop.

## What the foundation already provides (and the explorer reuses verbatim)

The foundation is not a starting sketch to be rewritten; it is the substrate. The explorer adds a
thin app layer on top of these, which are used exactly as delivered:

- **`shared/viewer.js` — `createViewer(canvas, options)`** returns `{ available, reason,
  setGroups(groups), setNodes(nodes), setEdges(edges), onPick(handler), flyTo(id),
  setFocus(id, ids), clearFocus(), dispose() }`. It draws one `InstancedMesh` per glyph kind
  (shape encodes kind, colour encodes layer — `GLYPHS` and `LAYER_COLOURS` are exported), picks
  with an off-screen id-colour pass, and does focus + context: `setFocus(id, ids)` enlarges `id`,
  keeps the `ids` set bright, dims the rest, draws only the edges whose endpoints are both in the
  focus set, and labels the focus set (capped per frame). `flyTo(id)` animates to one node or one
  group's centre (a cut under `prefers-reduced-motion`). When WebGL2 is missing, `createViewer`
  returns an inert viewer whose methods are no-ops and whose `available` is false.
- **`shared/envelope.js` — `loadEnvelope(url)` and `Envelope`** give `get(id)`, `isNode(id)`,
  `ancestors(id)`, `nodesUnder(groupId)`, `edgesOf(id, kinds)`, `neighbourhood(id, depth)`,
  `search(query, limit)`, and the `groups`, `nodes`, `children` (with `children.get(null)` the
  root layers), `members`, `outgoing`, `incoming` and `payload` indexes. Kind-agnostic; runs under
  Node.
- **`shared/chrome.js` — `createChrome(parts, envelope, viewer, options)`** returns
  `{ select(id) }` and wires the search box, the breadcrumb trail with back/forward history, the
  details panel (kind, package, supertypes, subtypes, concept-map entries, doc and source links),
  and the legend that doubles as a clickable minimap of the layers. Selection is two-way bound with
  the viewer. It exports `repoLink(base, commit, path, line)` and
  `conceptEntries(envelope, id)` (the spine/family/gap entries that mention a node).
- **`schema/` and the export.** The `concept-graph` payload carries `spine`, `families` (each with
  `members` and `gaps`), `layers` and `dropped_edges`. `gap` edges are already present in
  `envelope.edges` (`kind: "gap"`, `attrs: { family, anchor }`). Type nodes carry
  `attrs: { supertypeCount, subtypeCount, package }`; the ~10,000 generated classes are one
  collapsed `aggregate` node with `attrs.count`.

The explorer therefore does **not** reimplement search, the trail, the details panel, the legend,
picking, focus + context, instancing or level-of-detail labels. It adds: a concept entry-point
start panel, a concept selection (highlight a member set with no single enlarged node), a
relationship-edge toggle, a gap list, and URL state — plus the three minimal shell additions those
need.

## Decisions

The release plan settled D1–D13 (three.js, no build step, `docs/visualise/`, one envelope, offline
layout, generated classes collapsed, local serve, WebGL2-only, 2-D complete on its own). This plan
treats them as fixed. Below the release plan's level, this plan adds:

| # | Question | Decision | Why |
|---|---|---|---|
| C1 | Where does the explorer live and how is it structured? | `docs/visualise/explorer/`: `index.html`, `explorer.js` (wiring), `concepts.js` (pure entry-point/selection/URL logic), `explorer.css`. No new Maven module. | D3. Mirrors the foundation's `shared/` layout; the pure logic is isolated in `concepts.js` so it is unit-testable under Node without a DOM or WebGL. |
| C2 | What are the entry points in v1? | The start panel lists the spine rows, the Part II families and the six per-layer maps, read from `payload.spine`, `payload.families` and `payload.layers`. The shell's search box (`envelope.search`) is the fourth entry point; it scores nodes and groups, so it reaches any type, package or module, and selecting a type surfaces its concept-map entries in the details panel. | These are the concept map's own structure as the export carries it. The concept entry points are reached exhaustively through the start panel rather than through search, because `envelope.search` scores only nodes and groups and the envelope's shared shape is fixed; a payload-aware concept search would be an envelope/shell change out of scope here. The consult-map entries are **not** in the `concept-graph` payload, so they are not an entry point in v1 (see R1); adding them is an exporter change. |
| C3 | How is a concept (a set of types, not one node) selected and framed? | The explorer calls `viewer.setFocus(null, memberIds)` to highlight the set with no single enlarged node, and a new `viewer.frame(memberIds)` to fit the camera to their bounding box. A member type is then entered through the ordinary `chrome.select(id)` node path. | `setFocus` already dims the rest and draws intra-set edges for any `ids`; passing `null` as the focus id suppresses the single-node enlargement, which is correct for a family. Framing a set is the one camera capability the shell lacks (`flyTo` takes a single id). |
| C4 | How are gaps shown as "missing links"? | `gap` edges are already exported and drawn when their endpoints are in focus. The viewer is extended to style edges by kind so `gap` edges render **dashed** (addition S2). The gap's text and map anchor are shown in a gap list in the concept panel; selecting a gap focuses its types so the dashed line is visible. | D (accessibility): "gaps are dashed and labelled." A dashed line is the recorded "missing-link" marker; colour alone is not relied on. |
| C5 | How does the relationship toggle work? | Entirely in the explorer, by calling `viewer.setEdges(edges)` with the subset it wants — all edges, `extends`/`implements` only, or none. No shell change. Direction (supertype vs subtype) is conveyed by the details panel's "Supertypes"/"Subtypes" lists, which the foundation already renders. | The layout is stratified by layer tier, not by inheritance direction, so geometry cannot honestly encode "supertypes up, subtypes down" in v1; the panel lists carry the direction. Arrowheads are out of scope (see R4). |
| C6 | How is URL state kept in sync as the user navigates? | A new `onSelect(id)` callback option on `createChrome` (addition S3) lets the explorer write the current node/group id into the URL; the explorer owns a separate `?concept=` parameter for a concept selection. On load the explorer restores whichever is present. | `createChrome` exposes `select(id)` to drive selection in, but emits no event when the user selects via a glyph, search or the trail; the explorer needs that event to reflect state out to the URL. Two lines in the shell, reused by the PDSL app. |

## Files

### New — all static, no Maven module, no `pom.xml`

```
docs/visualise/explorer/
  index.html        the explorer page: search + trail + canvas + concept start panel + details + legend
  explorer.js       wiring: loadEnvelope, createViewer, createChrome, the concept panel, URL state, edge toggle
  concepts.js       pure logic (no DOM, no WebGL): entry-point list from payload, concept -> member ids,
                    gap resolution, URL state encode/decode, relationship-edge filtering
  explorer.css      explorer-only styles layered over shared/chrome.css (start panel, gap list, toggle)
tools/mcp/common/
  test_visualise_explorer.py   pytest: unit tests for concepts.js under Node + smoke checks for the page
```

`explorer.css` complements `shared/chrome.css`; it does not fork it. `index.html` reuses the same
chrome element ids the shell expects (`search`, `results`, `breadcrumb`, `back`, `forward`,
`details`, `legend`, `live`, the canvas and the label layer) so `createChrome`/`createViewer` wire
to it unchanged, and adds the explorer-only elements (the start panel, the relationship toggle).

### Changed — small additions to the shared shell only (see [Minimal shell additions](#minimal-shell-additions))

- `docs/visualise/shared/viewer.js` — add `frame(ids)` (S1) and edge styling by kind for dashed
  gaps (S2); add both to the inert viewer as no-ops.
- `docs/visualise/shared/chrome.js` — add the `onSelect(id)` option (S3).
- `docs/visualise/shared/chrome.css` — only if a shared style is needed for the dashed-gap legend
  swatch; the explorer-specific styling lives in `explorer.css`.
- `docs/visualise/README.md` — add the explorer to the "What is here" table and the launch note
  (open `/visualise/explorer/` as well as the shell demo).
- `docs/index.html` — point the "Visualise" entry at the explorer (the foundation added the link
  to the shell demo; the explorer is the first real app).

### Explicitly out of scope on this branch

- The PDSL visualiser (`docs/visualise/pdsl/`, item 1.4) and the `pdsl-trace` payload.
- Exporter changes: the explorer reads the export as the foundation defines it. Consult-map entry
  points (R1), a type's methods and "uses" edges (release-plan L3), expanding the generated
  aggregate (L4), and the concept-map editing aid (L5) all need exporter work and are later items.
- `.github/workflows/**` and `tools/ci/**` — CI wiring is L1/L2, a `ci/` branch change.
- Any change to the envelope's shared shape — it is fixed by the foundation and the parallel PDSL
  workstream depends on it not drifting.

## Entry points — the start panel

The start panel is a landmarked region in `index.html`, built by `explorer.js` from pure functions
in `concepts.js` that read `envelope.payload`. It lists, as semantic HTML lists of buttons:

- **Foundational spine** — one entry per `payload.spine` row, labelled by `row.concept` with
  `row.where` (the module) and `row.what` (the one-line description). Choosing it selects the
  concept formed by `row.ids` (every type the row names).
- **Alignment families** — one entry per `payload.families` row, labelled `Family {number}:
  {name}`, with a count of members and of gaps. Choosing it selects the concept formed by
  `family.members`, and expands a gap sub-list (see [Relationships and gaps](#relationships-and-gaps)).
- **Per-layer maps** — one entry per `payload.layers` row. Its `id` is a group id (`layer:base`),
  so choosing it is an ordinary group selection: `chrome.select('layer:base')`, which the shell
  already handles (focus the subtree, fly to the layer). The link to `layer.map` is rendered by the
  explorer's start panel from `payload.layers[].map` (the shell renders group links only from
  `item.docs`, which a group record does not carry), so the map link is explorer-owned.
- **Search** — the shell's search box, unchanged, reaching any type, package or module.

Choosing a spine or family entry is a **concept selection** (not a node/group id), handled by the
explorer rather than `chrome.select`:

```
selectConcept(ids, panelContent):
  viewer.setFocus(null, ids)      // highlight the set, dim the rest, no single enlarged node
  viewer.setEdges(edgesFor(toggleState))  // relationship edges per the toggle
  viewer.frame(ids)               // fit the camera to the set's bounding box (S1)
  render the concept panel: description, member buttons (each -> chrome.select(id)), gap list
  write ?concept=... into the URL (C6)
```

Because `setFocus` draws the intra-set `extends`/`implements` and `gap` edges, choosing the spine
shows how its types connect across `base` and `compute`; choosing a family shows its branching
hierarchy among its members. The member buttons are the bridge from the concept view into the
spatial node view: clicking one calls `chrome.select(id)`, which focuses that node's
neighbourhood, flies to it, and seeds the breadcrumb trail.

## Moving spatially: layer → module → package → type

Once a member type is entered, movement is the foundation's, used unchanged:

- The **breadcrumb trail** (`envelope.ancestors(id)` + the node) renders `layer › module › package
  › type`; each ancestor is a button that selects that group.
- Selecting a **group** focuses every node under it (`envelope.nodesUnder(groupId)`) and flies the
  camera to the group centre, so stepping up the trail zooms out to the package, module and layer;
  stepping back down re-focuses.
- **Back/forward** history moves through prior selections.
- The **legend/minimap** lists the six layers (coloured) as buttons that jump to a layer.

"Stepping outward from the spine to every module whose types implement or extend them" (the
acceptance) is this trail walk starting from a highlighted spine member: its details panel lists
its subtypes/supertypes across modules, each a button that selects the related type, whose
breadcrumb then names its module.

## Relationships and gaps

- **`extends`/`implements` edges.** Drawn by the viewer for the focused neighbourhood (both
  endpoints in the focus set). The explorer adds a **relationship toggle** (a labelled radio group,
  since a checkbox cannot carry three accessible states) with three honest states via
  `viewer.setEdges`: *all* (extends/implements + gap), *inheritance only* (extends/implements),
  *off*. The details panel's "Supertypes (n)" and
  "Subtypes (n)" lists (already rendered by the shell from `edgesOf(id, ['extends','implements'])`)
  carry the direction and are the keyboard path through the hierarchy.
- **The `Node` cross-link.** Part I calls out that `MemoryData` and `Producer` both extend `Node`;
  with `Node` focused, the converging `extends` edges from both are visible in its neighbourhood,
  and its "Subtypes" list names them — no special case needed.
- **Gaps as missing-link markers.** Each `payload.families[].gaps[]` entry carries `text`, the
  `types` it concerns, and an `anchor` into `docs/internals/concept-map.md`. The matching `gap`
  edges are already in `envelope.edges`. When a family is selected, the concept panel lists its
  gaps as buttons; selecting a gap focuses its `types` (`viewer.setFocus(null, gap.types)`) and
  ensures that gap's `gap` edge is in the drawn edge set so the **dashed** `gap` line between them
  is shown (addition S2; see R9 for why selection must include the edge rather than relying on the
  relationship toggle), and the panel shows the gap's full `text` and a link to its map anchor. A gap on a single type (an unmet contract, no second
  endpoint) has no edge to draw; it is shown as a labelled marker on that type and its text in the
  panel. The foundation's `conceptEntries(envelope, id)` already surfaces, on any focused type, the
  gaps that concern it, so a gap is reachable both from its family and from a member type.

## Focus and context with level of detail, at full-graph scale

The release plan's "Scale and performance" budget (10^4 nodes/edges, interactive on an
integrated-GPU laptop, JSON parsed in under a second) is met by the foundation and preserved — the
explorer adds no per-node Java-side or per-frame work:

- **Instancing** — one draw call per glyph kind; changing focus rewrites per-instance colour and
  scale, never rebuilds geometry (foundation).
- **Focus + context** — the selected concept/type and its neighbourhood render at full strength;
  everything else stays visible but dimmed, so position keeps meaning (foundation `setFocus`).
- **Level-of-detail labels** — labels are drawn only for the focused set, capped per frame, and
  hidden when projected outside the view (foundation). The explorer adds no always-on labels.
- **Edges on demand** — only the focused neighbourhood's edges are drawn; the relationship toggle
  can suppress them entirely. Never all edges at once.
- **The generated-class aggregate stays collapsed** — it is one `aggregate` node; the explorer
  does not expand it (expanding is L4).

The one new camera operation, `frame(ids)` (S1), is a one-off bounding-box fit on selection, not a
per-frame cost.

## 2-D navigation and accessibility (usable without the 3-D view)

The 2-D surface is the foundation's chrome plus the explorer's start panel and toggle, all semantic
HTML and keyboard operable — this is the release plan's accessibility decision and the task's
"must work on its own for keyboard and screen-reader users":

- **Search** — the shell's search box over concepts, modules, packages and types; `Enter` selects
  the top match, `Escape` clears (foundation).
- **Trail** — breadcrumb `layer › module › package › type` with **back** and **forward** buttons
  (foundation).
- **Details panel** — kind, id, package, supertypes, subtypes, concept-map entries, and a
  "Documentation and source" list with links to the module README, the concept-map section and the
  source file at the export's commit (foundation `repoLink`). For a concept selection the explorer
  renders its own panel (description, members, gaps) in the same region.
- **Legend / minimap** — glyph-shape-per-kind legend and a clickable layer minimap (foundation).
- **Start panel** — the explorer's entry-point lists, keyboard-reachable buttons.
- **Relationship toggle** — a labelled control, keyboard operable.
- **Announcements** — the current selection is announced through the shell's `aria-live` region;
  the explorer announces a concept selection the same way ("Selected family Spatial functions, 7
  types, 2 gaps").
- **Colour is never the only carrier** — glyph shape encodes kind; gaps are dashed and labelled;
  the palette has contrast in light and dark themes (foundation).
- **Reduced motion** — camera flights (including `frame`) become cuts under
  `prefers-reduced-motion` (foundation convention, extended to `frame`).
- **No WebGL2** — the inert viewer reports why and the 2-D navigation keeps working; the start
  panel, search, trail, details and legend are all independent of the canvas.

## Deep links (URL state)

The explorer reflects the current selection into the URL and restores it on load, so a view can be
shared or bookmarked. Encoding/decoding is pure logic in `concepts.js`:

- `?select=<id>` — a node or group id (the same parameter the shell demo already honours). Written
  whenever `chrome.select` fires, via the new `onSelect` callback (S3).
- `?concept=spine:<rowId>` / `?concept=family:<number>` / `?concept=gap:<family>.<index>` — a
  concept selection the explorer owns. `?concept=family:...` may be combined with a `gap` to open
  that gap.
- `?rel=all|inheritance|off` — the relationship toggle state (optional; defaults to inheritance).

On load the explorer applies `?concept=` first (if present), else `?select=`, else shows the start
panel. Ids are stable across exports (a type's id is its qualified name), so a saved URL survives
regeneration — the same guarantee the release plan's data format makes.

## Minimal shell additions

Three small, named additions to `docs/visualise/shared/`, each justified by a capability the
explorer needs and the shell lacks, each small and each reusable by the PDSL visualiser:

- **S1 — `viewer.frame(ids)`** in `viewer.js`. Fit the camera to the bounding box of a set of node
  ids (centre `controls.target`, place the camera at the same framing offset `setNodes` already
  uses, a cut under reduced motion, otherwise the existing eased animation). Reuses the `Box3`
  logic already in `setNodes` and `centreOf`. Needed because `flyTo` frames one id only, and a
  concept spans many types across layers. Added to the inert viewer as a no-op. ~15 lines.
- **S2 — edge styling by kind** in `viewer.js`. Today `applyFocus` draws every focused edge as one
  solid grey `LineSegments`. Split the focused edges by `edge.kind` and draw `gap` edges with a
  dashed material (`LineDashedMaterial` + `computeLineDistances`), keeping `extends`/`implements`
  solid. Expose it as `options.edgeStyle(kind) -> { color, dashed }` with a default that returns
  solid grey for everything except `gap` (dashed), so the shell stays kind-agnostic and the PDSL
  app can style `becomes`/`flows`. Needed for gaps to read as "missing links" and for the
  accessibility rule that gaps are dashed, not colour-coded alone.
- **S3 — `createChrome(..., { onSelect })`** in `chrome.js`. Call `options.onSelect(id)` at the end
  of `select(id)` when set. Two lines. Needed so the explorer can reflect selection into the URL;
  without it the chrome drives selection in but emits nothing out. Reused by the PDSL app for the
  same URL-sync purpose.

These are the only shell changes. Everything else the explorer needs is composition of the existing
API. The relationship toggle is pure explorer code (`viewer.setEdges`), the start panel and concept
selection are explorer code over `setFocus`/`frame`/`chrome.select`, and URL state is explorer code
over `onSelect`.

## Tests

The rendering cannot be checked headlessly without a WebGL context, so — exactly as the foundation
does — the automated tests cover wiring and pure logic, and the pixels are a documented manual
step. Tests go in `tools/mcp/common/test_visualise_explorer.py`, run narrowly (e.g. `python3 -m
pytest tools/mcp/common/test_visualise_explorer.py`):

- **Page smoke checks** (no browser): assert `explorer/index.html` imports the shared shell
  modules by relative path (`../shared/envelope.js`, `../shared/viewer.js`, `../shared/chrome.js`)
  and the local `concepts.js`, references the shared `../shared/chrome.css`, and declares the
  chrome element ids the shell wires to (`search`, `results`, `breadcrumb`, `back`, `forward`,
  `details`, `legend`, `live`, canvas, label layer) plus the start-panel and toggle elements. This
  mirrors the foundation's `test_demo_imports_the_shell_and_loads_the_export`, which checks the
  page's shell-module and stylesheet imports; the vendored three.js chain is imported by
  `viewer.js` (not the page) and is already covered by the foundation's own viewer test.
- **Unit tests for `concepts.js` under Node** (the foundation's `test_visualise_demo.py` already
  runs `envelope.js` under Node, so the harness exists): over a small fixture envelope, assert the
  entry-point list is built from `payload.spine`/`families`/`layers`; that a spine row resolves to
  its `ids`; that a family resolves to its `members` and its gaps to `{ text, types, anchor }`;
  that the relationship-edge filter returns the right subset for `all` / `inheritance` / `off`; and
  that the URL encode/decode round-trips `select`, `concept` (spine/family/gap) and `rel`.
- **Shell-addition unit tests**: extend the foundation's `test_visualise_demo.py` coverage (or add
  cases here) to assert `edgeStyle` defaults style `gap` dashed and inheritance solid, and that
  `createChrome` calls `onSelect` with the selected id. `frame` is exercised by the Node-level
  viewer only to the extent the inert viewer is a no-op; its camera behaviour is a manual check.
- **Scripted headless-browser check (if the foundation has one).** The foundation verified
  rendering with headless Chrome over `file://` (`--allow-file-access-from-files
  --use-angle=swiftshader`) as a manual acceptance, not a committed automated test; there is no
  committed headless harness to extend. If that manual procedure is run for the explorer, it checks:
  the start panel lists the spine and families; choosing the spine highlights `Producer`/
  `Evaluable`/`PackedCollection` and frames them; choosing a family shows dashed gap markers and a
  gap's text on selection; `?concept=` and `?select=` restore state. These steps are documented in
  `docs/visualise/README.md` as the explorer's manual acceptance, mirroring the shell demo's.

Do not fake a pass: the browser-rendering acceptance is manual and documented, and the automated
tests verify wiring and pure logic only.

## How the work splits into commits

All land as one harness commit, but as distinct logical phases, each testable before the next:

1. **Shell additions (S1–S3).** `viewer.frame`, edge styling by kind (dashed gaps), and the
   `chrome.onSelect` option, with their unit tests. The existing shell demo and the foundation's
   tests still pass unchanged. End of phase: the shell can frame a set, draw dashed gaps, and emit
   selection events.
2. **Pure explorer logic (`concepts.js`) + its tests.** Entry-point list, concept → member ids,
   gap resolution, relationship-edge filtering, URL encode/decode — all pure, all unit-tested under
   Node. No page yet.
3. **The explorer page.** `index.html`, `explorer.js`, `explorer.css`: wire `loadEnvelope`,
   `createViewer`, `createChrome`, the start panel, the concept selection, the relationship toggle
   and URL state; the page smoke checks; the `docs/visualise/README.md` and `docs/index.html`
   updates. End of phase: serving `docs/` and opening `/visualise/explorer/` meets the acceptance.

## Risks and open questions

| # | Risk / question | Recommended answer |
|---|---|---|
| R1 | **Consult-map entries are not an entry point.** The task and the release plan's "Concept explorer design" both mention the consult concept-map entries among entry points, but the foundation's `concept-graph` payload carries only `spine`, `families` and `layers` — not the consult entries. | Ship v1 with spine, families, per-layer maps and search (C2), which is exactly the task's own "Concept entry points" bullet. Adding consult entries is an exporter change (a `consult` array in the payload) and the foundation envelope's shared shape is fixed; file it as a follow-up against the exporter/release-plan L-items rather than widening scope here. |
| R2 | **A concept is a set, not a node, so the shell's trail/history does not cover concept selections.** The breadcrumb and back/forward are keyed on envelope ids. | Keep the concept selection a separate "start" surface (the concept panel) that bridges into the node trail via member buttons; the trail/history remains the foundation's, over nodes and groups. This matches "start from a concept, then move spatially to types". URL `?concept=` makes a concept view deep-linkable even though it is not in the node history. |
| R3 | **`setFocus(null, ids)` relies on a null focus id suppressing enlargement.** The explorer uses `null` as the focus id for a concept highlight. | Confirmed against `viewer.js`: `applyFocus` enlarges only the entry whose id `=== focus.id`, and `null` matches no node; the label/edge logic tolerates a null id. This is current behaviour, not a new contract, but note it in `concepts.js`/`explorer.js` so a future shell change does not break it silently. If the shell author prefers an explicit API, a one-line `setHighlight(ids)` alias is an alternative to relying on `null`; recommended only if review wants the intent named. |
| R4 | **"Supertypes up, subtypes down" cannot be honoured by geometry in v1.** The layout is stratified by layer tier, so an edge's vertical direction does not encode inheritance direction. | Convey direction through the details panel's Supertypes/Subtypes lists (C5), which the shell already renders, and draw the edges undirected. Arrowheads or an inheritance-oriented sub-layout are a later item; do not re-layout in the browser (D9 keeps layout offline and deterministic). |
| R5 | **Scale of a family/spine highlight.** A family may name many types across modules; framing and highlighting a large set could be visually noisy. | `setFocus` dims non-members, so the set stands out regardless of size; `frame` fits the whole set. If a family is large, the member list in the concept panel is the precise, keyboard path. No cap needed for v1's set sizes (families are small; the spine is ~9 concepts). |
| R6 | **URL state for a concept depends on stable row/family ids.** `?concept=spine:<rowId>` needs a stable identifier for a spine row. | Use the spine row's own `id` (the first named type's node id, already in `payload.spine[].id`) or its index when `id` is null; use `family.number` for a family and `family.number.gapIndex` for a gap. All are stable across exports. Encode/decode is unit-tested (C6, Tests). |
| R7 | **Shell additions must not break the parallel PDSL work or the shell demo.** S1–S3 touch shared files. | All three are additive and default to current behaviour: `frame` is new, `edgeStyle` defaults to the current solid grey except for `gap`, `onSelect` is an optional no-op when unset. The foundation's `demo.html` and its tests must still pass (phase 1 gate). The envelope's shared shape is untouched, so the PDSL workstream is unaffected. |
| R8 | **The explorer depends on the foundation shell.** | Resolved: the foundation (PR #1269) is merged to `master`, so `docs/visualise/shared/` is present on the base branch and the explorer's imports resolve directly. The plan names the exact shell APIs, so the implementation targets them as they are. |
| R9 | **A selected gap's dashed line depends on gap edges being in the drawn edge set, which the default toggle excludes.** The viewer's `applyFocus` draws only edges already in `state.edges` (last set via `setEdges`) whose endpoints are both in focus. The relationship toggle (C5) defines *inheritance only* — the stated default (Deep links) — as `extends`/`implements` with no `gap` edges. So selecting a gap and calling `setFocus(null, gap.types)` (C4) would highlight the types but draw no dashed line, because the `gap` edge is not in `state.edges` under the default. | Make a gap's dashed line independent of the extends/implements toggle: when a gap is selected, the explorer sets the drawn edge set to include that gap's `gap` edge (for example `viewer.setEdges(inheritanceEdges ∪ {thisGapEdge})`, or temporarily raising the toggle to *all*) before `setFocus(null, gap.types)`. Equivalently, treat the toggle as governing only `extends`/`implements` and always include the selected gap's edge. The gap-edge filter and this interaction are part of `concepts.js`'s relationship-edge logic and are unit-tested (Tests). Decide which framing the toggle takes (does *inheritance only* suppress a deliberately-selected gap, or not?) during implementation; both honour "gaps are dashed and labelled". |
