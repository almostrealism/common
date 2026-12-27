# PDSL processing visualiser

A browser view of how one `.pdsl` document becomes a `Block` or `Model`. It shows the pipeline as
five planes receding front to back:

1. **Source and tokens** — the document text, each token a tile on a monospaced page.
2. **Parse tree** — the definitions, statements and expressions parsed from the text, each behind
   the text it came from.
3. **Interpreted** — the definitions the interpreter sorted and the argument bindings in scope.
4. **Built blocks** — the block graph, boxes sized by output shape, with data-flow edges.
5. **Compiled operations** — the operation tree a compiled model (or a compiled layer) produced,
   with its generated kernel source.

Threads connect each item to what it became in the next plane. Selecting an item — by clicking the
source, picking a glyph, searching, or walking the stage outline — highlights its lineage through
every plane at once.

Everything here is static: plain ES modules on top of the shared visualisation shell
(`../shared/`), with no build step. Trace data is generated on demand into the git-ignored
`../data/pdsl/` directory.

## Launch

ES modules do not load from `file://`, so serve `docs/`:

```
python3 scripts/generate-pdsl-samples.py
python3 -m http.server --directory docs 8000
# then open http://localhost:8000/visualise/pdsl/
```

The page offers each pre-generated sample in a picker. If no samples have been generated it shows
the generation command instead of an empty list. You can also open any `pdsl-trace` file from disk
with the file picker (or by dropping it on the page), and load a same-origin trace by URL with
`?src=../data/pdsl/<name>.json`.

## Generating a trace of any document

Build the tools once, then trace any document with `PdslTraceCommand`:

```
mvn install -DskipTests -pl tools -am
mvn -q exec:java -pl tools \
  -Dexec.mainClass=org.almostrealism.ui.PdslTraceCommand \
  -Dexec.args="--document /pdsl/feed_forward.pdsl --entry swiglu_ffn --kind layer --compile \
               --input 1,4 --bindings docs/visualise/pdsl/samples/swiglu_ffn.bindings.json \
               --source-path engine/ml/src/main/resources/pdsl/feed_forward.pdsl \
               --out docs/visualise/data/pdsl/swiglu_ffn.json"
```

- `--document` is a `.pdsl` file path or an absolute classpath resource; `--entry` is the layer or
  model to build; `--kind` is `layer` or `model`.
- `--input` is the input shape (`1,4`). `--bindings` is a JSON file mapping each argument name to a
  shape (`{"shape": [8,4]}`, a zero-filled weight), a number, a boolean, or a nested object (bound
  as a configuration map that a `settings.field`-style access reads).
- `--compile` compiles the result so the trace carries the compiled operations and their generated
  source. A `model` always compiles; a `layer` compiles only with `--compile`.
- `--source-path` is the document's repository-relative path, used for the source links in the
  details panel. `--commit` records the source commit the export was taken from (default `unknown`).
- Without `--out` the command writes `docs/visualise/data/pdsl-trace.json`, which the page opens
  with `?src=../data/pdsl-trace.json`.

The command exits `0` when it wrote a valid trace, `2` when it wrote a trace whose document failed
to parse, interpret or compile (the trace then carries the error at its source position), and `1`
on a bad argument or an I/O error. A trace file is always written on `0` or `2`.

## Samples

`samples/samples.json` lists the bundled samples, and `scripts/generate-pdsl-samples.py` generates
all of them (or one, with `--only <name>`):

| Sample | Document | What it shows |
|---|---|---|
| `swiglu_ffn` | `feed_forward.pdsl` | A compiled SwiGLU feed-forward layer: the `product` of two inline branches around a gated hidden dimension. The selection walk-through below uses it. |
| `gated_ffn_model` | `samples/gated_ffn_model.pdsl` | A small, import-free model: a residual `accum` around a gated product, then a `for` loop of `dense` + `relu` stages. |
| `parse_error` | `samples/parse_error.pdsl` | A layer whose second statement is missing its closing `)`. The trace loads, shows the stages that were reached, and marks the error at its source position. |

Generation writes each trace to `../data/pdsl/<name>.json`, validates it against
`../schema/pdsl-trace.schema.json`, and writes `../data/pdsl/index.json`, the list the page reads.
`scripts/check-visualisation-data.py` regenerates and validates the samples when the tools build is
present, and skips them otherwise.

## Embed mode

`embed.html` shows only the built plane of a trace, for an application that hosts the visualiser
in a web view or a page of its own. It has none of the developer chrome (no picker, file input,
search, stepper, token cursor, source panel, compiled plane or source links), and it never loads
anything by itself: no `fetch`, no file, no URL parameters. The host hands the envelope in.

`embed.js` publishes a frozen `window.pdslVisualiser` and then dispatches a
`pdsl-visualiser-ready` event on `document`. Module scripts run before the page's `load` event,
so a host that waits for the page to finish loading can call it at once:

| Call | Does |
|---|---|
| `pdslVisualiser.load(envelope)` | Shows the built plane (`group: "built"`) of a `pdsl-trace` envelope, given as a JSON string or a plain object (copied). Returns the number of blocks shown. Throws, keeping the plane already shown, when the value is not an envelope or has no built plane. |
| `pdslVisualiser.updateAttrs(updates)` | Merges attrs into shown blocks: `{"<node id>": {"label": "…", "note": "…"}}`, a JSON string or an object. Labels and notes change in place; the layout, camera and meshes are kept. Returns `{updated, unknown}`, where `unknown` lists ids that are not blocks on the built plane. |
| `pdslVisualiser.labelOf(id)` | The `{label, note}` a block shows, or `null`. |

Each block is labelled with its node's `attrs.label` and, on a second line, `attrs.note`, when they
are non-blank strings; otherwise with the node's own label (the block kind) and no note. Text from
the envelope is set as text, never as markup, and nothing in it is evaluated. The blocks are also
written as a text list: visually hidden beside a working 3-D view, and shown in its place when
WebGL2 is not available.

A host page that imports the module instead of loading `embed.html` uses `createEmbed(parts)`,
the same API over elements it supplies (`canvas`, `labels`, `list`, `notice`).

From a JavaFX `WebView`, for example, pass the envelope as a string so nothing has to be quoted
into script source: `((JSObject) engine.executeScript("window.pdslVisualiser")).call("load", json)`.

The embed mode loads from any origin that serves ES modules, including a class-path URL in an
application that serves these folders from its class path (`ar-tools` carries them under
`visualise/`; see "Class-path resources" in `../README.md`).

## Deep links

The URL is the shareable state: `?trace=<sample>` or `?src=<path>`, plus `&stage=<stageId>` and
`&select=<itemId>`. Ids are the trace's stable ids (the stage plus the item's path), so
`index.html?trace=swiglu_ffn&select=parse/swiglu_ffn/1` opens with the `product` statement
selected. A trace opened from disk has no URL; its link carries only the stage and selection and
reopens them after the same file is opened again.

## Accessibility

Every task can be done without the 3-D view. The stage stepper walks each stage, the per-stage
outline lists every item as a keyboard-operable tree, the source panel has a keyboard token cursor,
and the details panel shows the shapes of every built block. Glyph shape encodes kind, `becomes`
threads are dashed and `flows` threads solid, the error mark is an underline plus a warning sign,
and selections are announced through the shell's live region — nothing is carried by colour alone.
Without WebGL2 the shell returns an inert viewer and the 2-D panels are a complete surface on their
own.

## Manual acceptance

Rendering cannot be checked headlessly without a WebGL context, so the automated tests
(`tools/mcp/common/test_pdsl_visualiser.py`) cover the wiring and run the DOM-free trace model
under Node. After generating the samples and serving `docs/`, check the rest by hand:

1. Open `swiglu_ffn` and click `product` in the source panel: the product's parse node, its
   interpreted definition, the `w1`/`w3` bindings, the built block with output shape `[1, 8]`, and
   its attributed operations light up, with threads. `block/0`, `block/2` and the `w2` binding stay
   dim.
2. Hide the canvas (or disable WebGL) and walk every stage with the stepper, opening each built
   block's details: all show input and output shapes.
3. Open `parse_error`: the error is underlined at its position and the stepper ends at the error.
