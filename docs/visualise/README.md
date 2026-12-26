# Visualisation

Browser views of the framework for developer comprehension. Everything here is static: plain ES
modules and a vendored three.js, with no build step and no npm toolchain. The data each view
shows is exported by Python scripts that need no Maven build.

## Launch

ES modules do not load from `file://`, so serve `docs/`:

```
python3 scripts/export-concept-graph.py
python3 -m http.server --directory docs 8000
# then open http://localhost:8000/visualise/explorer/ (the concept explorer)
# or     http://localhost:8000/visualise/shared/demo.html (the shell demo)
```

The export takes a few seconds and writes `docs/visualise/data/concept-graph.json`, which is
git-ignored; re-run it after pulling to see the current tree. `demo.html?select=<id>` opens with a
node or group selected, e.g. `?select=org.almostrealism.collect.PackedCollection`.

The PDSL visualiser is served the same way, from its own page:

```
python3 scripts/generate-pdsl-samples.py          # needs the ar-tools build; see pdsl/README.md
python3 -m http.server --directory docs 8000
# then open http://localhost:8000/visualise/pdsl/
```

It traces one `.pdsl` document through the pipeline. `pdsl/README.md` covers generating a trace of
any document, the pre-generated samples, the embed mode (`pdsl/embed.html`, for an application
that hosts the visualiser and hands it an envelope), deep links and manual acceptance.

## Class-path resources

Serving `docs/` as above is how the views are launched locally, and it is unchanged. In addition,
the `ar-tools` build copies `shared/`, `pdsl/` and `schema/` from this folder, byte for byte, to
`visualise/shared/`, `visualise/pdsl/` and `visualise/schema/` on its class path (the `<resources>`
section of `tools/pom.xml`), so an application that embeds the visualiser can serve them from its
class path, e.g. `getResource("visualise/pdsl/embed.html")`. There is no JavaScript build step and
no second copy in the repository: this folder is the only source, and
`VisualiserResourcesTest` (in `tools`) fails when the packaged files differ from it. `explorer/`,
`payloads/` and the generated `data/` are not packaged.

## What is here

| Path | What it is |
|---|---|
| `schema/envelope.schema.json` | JSON Schema (Draft 2020-12) of the envelope every view loads: `schema`, `kind`, `generated`, `groups`, `nodes`, `edges`, `payload`. |
| `schema/concept-graph.schema.json` | The `concept-graph` payload: the concept map's spine, families (with gaps) and layers. |
| `schema/pdsl-trace.schema.json` | The `pdsl-trace` payload: how one `.pdsl` document became a `Block` or `Model` — source, tokens, parse tree, interpreted definitions and bindings, built blocks, and (when compiled) the operation tree. |
| `explorer/` | The concept explorer: start from a concept (spine, family or per-layer map), highlight the types that realise it, step outward through the layer → module → package → type trail, see `extends`/`implements` edges and the concept map's gaps drawn as dashed missing-link markers, and share a view by URL. `explorer/concepts.js` holds its pure entry-point/selection/URL logic. |
| `payloads/README.md` | Where each payload kind is defined. |
| `pdsl/` | The PDSL processing visualiser: a trace of source → parse tree → interpreted definitions → built block graph → compiled operations, plus its embed mode (`embed.html`, `embed.js`). See `pdsl/README.md`. |
| `shared/viewer.js` | The 3-D shell: instanced glyphs (shape encodes kind, colour encodes layer), id-colour picking, focus+context, fly-to, level-of-detail labels. Falls back to an inert viewer without WebGL2. |
| `shared/envelope.js` | Loads, shape-checks and indexes an envelope (neighbours, ancestors, search). Kind-agnostic; also runs under Node. |
| `shared/chrome.js`, `shared/chrome.css` | The 2-D chrome: search, breadcrumb with back/forward, details panel, legend/minimap. Keyboard operable, announced through `aria-live`, light and dark themes. |
| `shared/demo.html` | The smoke page: loads `data/concept-graph.json` through the shell. |
| `shared/vendor/three/` | Vendored three.js; `VENDORING.md` is the version record. |
| `data/` | Generated exports (git-ignored). |

## The concept graph

`scripts/export-concept-graph.py` indexes the `src/main/java` trees of every layered module
(`base` → `studio`) and reads `docs/internals/concept-map.md` with its per-layer maps:

- **Groups** — layers (stacked in builds-on order), modules, packages. A package group's id carries
  its module (`package:engine/ml/org.almostrealism.ml`), because a Java package can be split across
  modules.
- **Nodes** — every hand-written type; the id is the qualified name (`Outer.Inner` for nested
  types). The ~10,000 generated classes collapse into one `aggregate` node with `attrs.count`.
- **Edges** — `extends`/`implements` to supertypes that resolve to a node (same enclosing type,
  same package, the file's imports, then a unique global match); `gap` edges between the types a
  concept-map gap concerns. Supertypes that do not resolve (mostly JDK types) are counted in
  `payload.dropped_edges`, never guessed.
- **Positions** — computed by `tools/mcp/common/graph_layout.py`: deterministic and seed-free, so a
  type keeps its place from one export to the next.

## Upkeep check

```
python3 scripts/check-visualisation-data.py
```

Regenerates the export in memory, validates it against the schemas, and fails (exit 1) when a type
named by the concept maps — a spine row or family member of `docs/internals/concept-map.md` (by
package and name), or a canonical type of `docs/internals/consult-concept-map.md` — is no longer
declared. Exit 2 means an input document is missing. It is not wired into CI.

## Manual acceptance

The rendering cannot be checked headlessly without a WebGL context, so the automated smoke tests
(`tools/mcp/common/test_visualise_demo.py` for the shell, `test_visualise_explorer.py` for the
explorer) verify the wiring and run the pure logic under Node. After changing the shell, check the
demo by hand:

1. Export, serve and open the demo as above; the six layers appear as stacked tiers of glyphs.
2. Type `PackedCollection` in the search box and press Enter: the camera flies to it, its
   neighbourhood stays bright with edges drawn, the rest dims, and the details panel lists its
   supertypes, subtypes, concept-map entries, README and source links.
3. Click a glyph: the details panel and breadcrumb update; Back returns to the previous selection.
4. Tab through the page: every control is reachable and shows a focus ring.

After changing the explorer, check `/visualise/explorer/` by hand:

1. The start panel lists the foundational spine, the alignment families and the per-layer maps.
2. Choosing the spine highlights `Producer`, `Evaluable`, `PackedCollection` (and the rest) across
   `base` and `compute`, frames them and dims everything else.
3. Choosing a family shows its members and its gaps; selecting a gap draws a dashed line between the
   types it concerns and shows the gap's text. A gap on a single type draws no line; that type is
   enlarged and labelled instead, and the panel says why.
4. Choosing a concept whose types span tiers (the spine) frames all of them, in a portrait window
   as well as a landscape one.
5. The relationship toggle switches between all edges, inheritance only, and none.
6. `?concept=spine:<id>` / `?concept=family:<n>` / `?select=<id>` restore the view on load, and the
   URL updates as you navigate. Opening a `?concept=` deep link in a portrait window frames the
   restored concept without clipping it (the first fit reads the real viewport, not a square one).
7. Tab through the start panel, trail, details and toggle: every control is reachable without the
   3-D view.
