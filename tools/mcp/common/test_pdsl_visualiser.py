"""Tests for the PDSL visualiser app under ``docs/visualise/pdsl/``.

Two surfaces are covered. The wiring tests check, without a browser, that the
page and its entry module pull in the shared shell (``envelope.js``,
``viewer.js``, ``chrome.js``) and the app's own modules. The Node tests drive
``trace.js`` over the committed fixtures the way ``test_visualise_demo.py``
drives ``envelope.js``: a small driver module imports the real sources and
prints a JSON summary the test asserts on. Rendering needs a WebGL context and
stays a manual step (``docs/visualise/pdsl/README.md``).

The embed-mode tests drive ``embed.js`` the same way, over a minimal DOM stand-in
and a recording viewer: an envelope handed in by the host renders its built plane
only, the developer chrome is absent, and an attr update rewrites labels in place.
"""

import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

_DIR = os.path.dirname(os.path.abspath(__file__))
if _DIR not in sys.path:
    sys.path.insert(0, _DIR)

_REPO_ROOT = Path(__file__).resolve().parents[3]
_PDSL = _REPO_ROOT / "docs" / "visualise" / "pdsl"
_SHARED = _REPO_ROOT / "docs" / "visualise" / "shared"
_FIXTURES = Path(_DIR) / "fixtures"
_SWIGLU = _FIXTURES / "pdsl-trace-swiglu.json"
_ERROR = _FIXTURES / "pdsl-trace-error.json"
_NODE = shutil.which("node")

# The product statement in the committed fixture's mini document sits on this
# source line and column; smallestCovering over the parse stage must land on it.
_PRODUCT_LINE = 6
_PRODUCT_COLUMN = 5
_PRODUCT_ID = "parse/swiglu_ffn/1"


_RUNNER = """
import { readFile } from 'node:fs/promises';
const shared = process.argv[2];
const pdsl = process.argv[3];
const swiglu = process.argv[4];
const errorFixture = process.argv[5];
const { Envelope } = await import(shared + '/envelope.js');
const { Trace } = await import(pdsl + '/trace.js');

const data = JSON.parse(await readFile(swiglu, 'utf8'));
const trace = new Trace(new Envelope(data));
const product = trace.smallestCovering('parse', %d, %d);
const lineage = [...trace.lineage(product ? product.id : '')].sort();
const blockLineage = [...trace.lineage('block/1')].sort();

const errorData = JSON.parse(await readFile(errorFixture, 'utf8'));
const errorTrace = new Trace(new Envelope(errorData));
const err = errorTrace.error();
const errorToken = err && err.span
  ? errorTrace.smallestCovering('tokens', err.span[0], err.span[1]) : null;

console.log(JSON.stringify({
  productId: product ? product.id : null,
  lineage,
  blockLineage,
  stages: trace.stageIds(),
  payloadStages: data.payload.stages.map((s) => s.id),
  error: errorTrace.error(),
  errorStages: errorTrace.stageIds(),
  errorToken: errorToken ? { id: errorToken.id, span: errorToken.span } : null,
}));
""" % (_PRODUCT_LINE, _PRODUCT_COLUMN)


_LOGIC_RUNNER = """
import { Trace } from '%s/trace.js';
import { stepsFor } from '%s/stepper.js';

// A parse item spanning lines 1-5 through 2-10; a selection that starts on line 1 past that
// column and ends on line 2 before it must still resolve to the covering item (the end caret
// must use the end line's own column, not the start column).
const crossing = new Trace({ payload: { stages: [
  { id: 'parse', items: [{ id: 'cross', span: [1, 5, 2, 10] }] }] } });
const sameLine = new Trace({ payload: { stages: [
  { id: 'parse', items: [{ id: 'same', span: [1, 1, 1, 20] }] }] } });

const stages = ['source', 'tokens', 'parse', 'interpreted', 'built'];
console.log(JSON.stringify({
  multilineId: (crossing.smallestCoveringRange(1, 20, 2, 3) || {}).id ?? null,
  sameLineId: (sameLine.smallestCoveringRange(1, 3, 1, 8) || {}).id ?? null,
  stepsSuccess: stepsFor(stages, null),
  stepsParseError: stepsFor(stages, { stage: 'parse' }),
  stepsUnknownStage: stepsFor(['source', 'tokens', 'parse'], { stage: 'weird' }),
}));
""" % (_PDSL.as_uri(), _PDSL.as_uri())


_EMBED_RUNNER = r"""
import { readFile } from 'node:fs/promises';
const pdsl = process.argv[2];
const fixture = process.argv[3];

// A minimal DOM stand-in: text only. Setting innerHTML throws, so any markup path fails the run.
const created = [];
function element(tag, doc) {
  const node = {
    tagName: tag.toUpperCase(), className: '', hidden: false, children: [], ownerDocument: doc,
    _text: '',
    get textContent() { return this.children.length ? this.children.map((c) => c.textContent).join('') : this._text; },
    set textContent(value) { this.children = []; this._text = String(value); },
    set innerHTML(value) { throw new Error('innerHTML was used'); },
    appendChild(child) { this.children.push(child); return child; },
    replaceChildren(...items) { this.children = items; },
  };
  return node;
}
function makeDocument(ids) {
  const doc = { events: [], byId: {} };
  doc.createElement = (tag) => { const e = element(tag, doc); created.push(e.tagName); return e; };
  doc.getElementById = (id) => doc.byId[id] ?? null;
  doc.dispatchEvent = (event) => { doc.events.push(event.type); return true; };
  for (const id of ids) doc.byId[id] = Object.assign(element('div', doc), { id });
  doc.byId['embed-canvas'] && (doc.byId['embed-canvas'].getContext = () => null);
  return doc;
}

let fetches = 0;
globalThis.fetch = () => { fetches++; throw new Error('the embed mode fetched'); };

// A viewer that records what it is asked to draw.
const calls = { setNodes: [], setEdges: [], setRegions: [], setFocus: [], frame: 0, refreshLabels: 0 };
let viewerOptions = null;
const recordingViewer = (canvas, options) => {
  viewerOptions = options;
  return {
    available: true, reason: '',
    setGroups() {}, onPick() {}, flyTo() {}, clearFocus() {}, dispose() {},
    setNodes(nodes) { calls.setNodes.push(nodes.map((n) => n.id)); },
    setEdges(edges) { calls.setEdges.push(edges.map((e) => [e.from, e.to])); },
    setRegions(regions) { calls.setRegions.push(regions.map((r) => r.id)); },
    setFocus(id, ids) { calls.setFocus.push([id, [...ids]]); },
    frame() { calls.frame++; },
    refreshLabels() { calls.refreshLabels++; },
  };
};

const { createEmbed, GLOBAL_NAME, READY_EVENT } = await import(pdsl + '/embed.js');
const text = await readFile(fixture, 'utf8');
const data = JSON.parse(text);
const built = data.nodes.filter((n) => n.group === 'built').map((n) => n.id);
const otherStages = data.nodes.filter((n) => n.group !== 'built').map((n) => n.id);

// The host labels the first block and leaves the second with its kind.
const hosted = JSON.parse(text);
const first = hosted.nodes.find((n) => n.id === built[0]);
first.attrs.label = 'Channel 1 <b>bold</b>';
first.attrs.note = 'Effects on';

const doc = makeDocument(['canvas', 'labels', 'list', 'notice']);
const parts = { canvas: doc.byId.canvas, labels: doc.byId.labels, list: doc.byId.list, notice: doc.byId.notice };
const embed = createEmbed(parts, { createViewer: recordingViewer });
const shown = embed.load(hosted);
const viewerLabel = viewerOptions.labelOf(first);
hosted.nodes.find((n) => n.id === built[0]).attrs.label = 'changed by the host after load';
const rowsBefore = parts.list.children;
const before = {
  first: embed.labelOf(built[0]), second: embed.labelOf(built[1]),
  viewerLabel,
  listText: rowsBefore.map((row) => row.children.map((span) => span.textContent)),
  listClass: parts.list.className, notice: parts.notice.textContent,
};

const update = embed.updateAttrs(JSON.stringify({
  [built[1]]: { label: 'Channel 2', note: 'Reverb on' },
  [built[0]]: { note: '' },
  [otherStages[0]]: { label: 'not shown' },
  __proto__: { polluted: 'yes' },
}));
const pollution = JSON.parse('{"' + built[1] + '": {"__proto__": {"polluted": "yes"}}}');
embed.updateAttrs(pollution);
const after = {
  first: embed.labelOf(built[0]), second: embed.labelOf(built[1]),
  sameRows: parts.list.children.every((row, i) => row === rowsBefore[i]),
  listText: parts.list.children.map((row) => row.children.map((span) => span.textContent)),
  polluted: ({}).polluted ?? null,
  otherStage: embed.labelOf(otherStages[0]),
};

let rejected = null;
try { embed.load('{"schema": "something else"}'); } catch (error) { rejected = error.message; }
const kept = embed.labelOf(built[1]);

// The page entry point: publish on a document that has the embed page's elements.
const page = makeDocument(['embed-canvas', 'labels', 'blocks', 'notice']);
globalThis.document = page;
await import(pdsl + '/embed.js?page');
const api = globalThis[GLOBAL_NAME];
const pageShown = api.load(text);
const pageResult = {
  published: typeof api.load === 'function' && Object.isFrozen(api),
  events: page.events, readyEvent: READY_EVENT, shown: pageShown,
  listClass: page.byId.blocks.className, notice: page.byId.notice.textContent,
  rows: page.byId.blocks.children.length,
};

console.log(JSON.stringify({
  built, otherStages, shown, calls, before, update, after, rejected, kept, fetches,
  created: [...new Set(created)], page: pageResult,
  labelCap: viewerOptions.labelCap === Infinity,
}));
"""


class TestWiring(unittest.TestCase):
    """The page and its entry module reference the shell and the app modules."""

    def test_index_links_styles_and_entry_module(self):
        html = (_PDSL / "index.html").read_text(encoding="utf-8")
        self.assertIn('href="../shared/chrome.css"', html)
        self.assertIn('href="pdsl.css"', html)
        self.assertIn('src="app.js"', html)

    def test_app_imports_the_shell_and_app_modules(self):
        app = (_PDSL / "app.js").read_text(encoding="utf-8")
        self.assertIn("from '../shared/envelope.js'", app)
        self.assertIn("from '../shared/viewer.js'", app)
        self.assertIn("from '../shared/chrome.js'", app)
        for module in ("trace.js", "glyphs.js", "source-panel.js", "stepper.js", "details.js"):
            self.assertIn(f"from './{module}'", app, module)

    def test_app_modules_exist(self):
        for module in ("app.js", "trace.js", "glyphs.js", "source-panel.js",
                       "stepper.js", "details.js", "pdsl.css"):
            self.assertTrue((_PDSL / module).is_file(), module)

    def test_committed_fixtures_are_envelopes(self):
        for fixture in (_SWIGLU, _ERROR):
            data = json.loads(fixture.read_text(encoding="utf-8"))
            self.assertEqual(data["schema"], "almostrealism-visualise", fixture)
            self.assertEqual(data["kind"], "pdsl-trace", fixture)


@unittest.skipIf(_NODE is None, "node is not installed; the Node run is optional")
class TestTraceUnderNode(unittest.TestCase):
    """``trace.js`` loads a fixture and answers span and lineage queries."""

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="pdsl-visualiser-test-")

    def tearDown(self):
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _run(self):
        runner = os.path.join(self.tmp, "run.mjs")
        with open(runner, "w") as handle:
            handle.write(_RUNNER)
        result = subprocess.run(
            [_NODE, runner, _SHARED.as_uri(), _PDSL.as_uri(), str(_SWIGLU), str(_ERROR)],
            capture_output=True, text=True, timeout=120, check=False)
        self.assertEqual(result.returncode, 0, result.stderr)
        return json.loads(result.stdout.strip().splitlines()[-1])

    def test_smallest_covering_lands_on_the_product_statement(self):
        self.assertEqual(self._run()["productId"], _PRODUCT_ID)

    def test_lineage_contains_the_walk_through_ids(self):
        lineage = set(self._run()["lineage"])
        for present in (_PRODUCT_ID, "block/1", "block/1/0", "block/1/1", "block/1/2",
                        "def/layer/swiglu_ffn", "bind/w1", "bind/w3"):
            self.assertIn(present, lineage, present)

    def test_lineage_excludes_unrelated_siblings(self):
        lineage = set(self._run()["lineage"])
        for absent in ("block/0", "block/2", "bind/w2"):
            self.assertNotIn(absent, lineage, absent)

    def test_lineage_reaches_the_attributed_operations(self):
        lineage = set(self._run()["lineage"])
        reached = [item for item in lineage if item.startswith("op/")]
        self.assertTrue(reached, "the product's lineage reaches no compiled operation")

    def test_selecting_a_built_block_reaches_the_interpreted_plane(self):
        # Selecting a built block must enrich through the parse statement the
        # backward becomes walk reaches, up to its interpreted definition and
        # read bindings, not stop at the built plane.
        lineage = set(self._run()["blockLineage"])
        self.assertIn("block/1", lineage)
        self.assertIn(_PRODUCT_ID, lineage)
        for present in ("def/layer/swiglu_ffn", "bind/w1", "bind/w3"):
            self.assertIn(present, lineage, present)

    def test_stage_order_matches_the_payload(self):
        out = self._run()
        self.assertEqual(out["stages"], out["payloadStages"])

    def test_error_fixture_yields_its_error_and_reached_stages(self):
        out = self._run()
        self.assertIsNotNone(out["error"])
        self.assertEqual(out["error"]["stage"], "parse")
        self.assertIn("parse", out["errorStages"])
        self.assertIn("tokens", out["errorStages"])

    def test_error_position_resolves_to_a_source_token(self):
        out = self._run()
        token = out["errorToken"]
        self.assertIsNotNone(token, "the error position maps to no source token to mark")
        span = out["error"]["span"]
        self.assertEqual([token["span"][0], token["span"][1]], [span[0], span[1]])


@unittest.skipIf(_NODE is None, "node is not installed; the Node run is optional")
class TestTraceLogicUnderNode(unittest.TestCase):
    """``trace.js`` span arithmetic and ``stepper.js`` step selection, over synthetic inputs."""

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="pdsl-visualiser-logic-")

    def tearDown(self):
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _run(self):
        runner = os.path.join(self.tmp, "logic.mjs")
        with open(runner, "w") as handle:
            handle.write(_LOGIC_RUNNER)
        result = subprocess.run([_NODE, runner], capture_output=True, text=True,
                                timeout=120, check=False)
        self.assertEqual(result.returncode, 0, result.stderr)
        return json.loads(result.stdout.strip().splitlines()[-1])

    def test_range_crossing_lines_resolves_to_covering_item(self):
        self.assertEqual(self._run()["multilineId"], "cross")

    def test_range_on_one_line_still_resolves(self):
        self.assertEqual(self._run()["sameLineId"], "same")

    def test_steps_unchanged_for_a_successful_trace(self):
        self.assertEqual(self._run()["stepsSuccess"],
                         ["source", "tokens", "parse", "interpreted", "built"])

    def test_steps_end_at_the_failing_stage(self):
        self.assertEqual(self._run()["stepsParseError"],
                         ["source", "tokens", "parse", "error"])

    def test_steps_fall_back_to_all_stages_for_an_unknown_failing_stage(self):
        self.assertEqual(self._run()["stepsUnknownStage"],
                         ["source", "tokens", "parse", "error"])


class TestEmbedWiring(unittest.TestCase):
    """The embed page carries the built plane and none of the developer chrome."""

    def test_embed_page_links_styles_and_entry_module(self):
        html = (_PDSL / "embed.html").read_text(encoding="utf-8")
        self.assertIn('href="../shared/chrome.css"', html)
        self.assertIn('href="embed.css"', html)
        self.assertIn('src="embed.js"', html)

    def test_embed_page_hides_the_developer_chrome(self):
        html = (_PDSL / "embed.html").read_text(encoding="utf-8")
        for chrome in ('id="picker"', 'id="file"', 'id="search"', 'id="source"', 'id="stepper"',
                       'id="outline"', 'id="details"', 'id="breadcrumb"', 'id="legend"',
                       "<header", "<aside"):
            self.assertNotIn(chrome, html, chrome)

    def test_embed_module_loads_nothing_on_its_own(self):
        embed = (_PDSL / "embed.js").read_text(encoding="utf-8")
        for module in ("chrome.js", "source-panel.js", "stepper.js", "details.js", "app.js"):
            self.assertNotIn(f"/{module}'", embed, module)
        for forbidden in ("fetch(", "FileReader", "XMLHttpRequest", "location", "innerHTML",
                          "insertAdjacentHTML", "eval(", "new Function", "import("):
            self.assertNotIn(forbidden, embed, forbidden)

    def test_standalone_page_does_not_load_the_embed_mode(self):
        self.assertNotIn("embed", (_PDSL / "index.html").read_text(encoding="utf-8"))
        self.assertNotIn("embed", (_PDSL / "app.js").read_text(encoding="utf-8"))


@unittest.skipIf(_NODE is None, "node is not installed; the Node run is optional")
class TestEmbedUnderNode(unittest.TestCase):
    """``embed.js`` over a DOM stand-in: host-supplied envelope, built plane only, attrs in place."""

    out = None

    @classmethod
    def setUpClass(cls):
        tmp = tempfile.mkdtemp(prefix="pdsl-visualiser-embed-")
        try:
            runner = os.path.join(tmp, "embed.mjs")
            with open(runner, "w") as handle:
                handle.write(_EMBED_RUNNER)
            result = subprocess.run([_NODE, runner, _PDSL.as_uri(), str(_SWIGLU)],
                                    capture_output=True, text=True, timeout=120, check=False)
        finally:
            shutil.rmtree(tmp, ignore_errors=True)
        if result.returncode != 0:
            raise AssertionError(result.stderr)
        cls.out = json.loads(result.stdout.strip().splitlines()[-1])

    def test_an_envelope_handed_in_by_the_host_renders_the_built_plane(self):
        out = self.out
        self.assertTrue(out["built"])
        self.assertEqual(out["shown"], len(out["built"]))
        self.assertEqual(out["calls"]["setNodes"], [out["built"]])
        self.assertEqual(out["calls"]["setRegions"], [["built"]])
        self.assertEqual(out["calls"]["setFocus"], [[None, out["built"]]])
        self.assertEqual(len(out["before"]["listText"]), len(out["built"]))
        self.assertTrue(out["labelCap"])

    def test_no_other_stage_is_drawn(self):
        out = self.out
        built = set(out["built"])
        for edge in out["calls"]["setEdges"][0]:
            self.assertIn(edge[0], built)
            self.assertIn(edge[1], built)
        self.assertTrue(out["otherStages"])
        self.assertIsNone(out["after"]["otherStage"])

    def test_labels_and_notes_come_from_the_attrs(self):
        before = self.out["before"]
        self.assertEqual(before["first"], {"label": "Channel 1 <b>bold</b>", "note": "Effects on"})
        self.assertEqual(before["second"]["note"], "")
        self.assertEqual(before["second"]["label"], "ProductStatement")
        self.assertEqual(before["viewerLabel"], "Channel 1 <b>bold</b>\nEffects on")
        self.assertEqual(before["listText"][0], ["Channel 1 <b>bold</b>", "Effects on"])

    def test_host_text_is_inserted_as_text(self):
        # The DOM stand-in throws on innerHTML; the markup survives verbatim as text,
        # and the only elements created are the list rows and their spans.
        self.assertEqual(sorted(self.out["created"]), ["LI", "SPAN"])

    def test_an_attr_update_changes_labels_without_a_reload(self):
        out = self.out
        self.assertEqual(out["update"]["updated"], 2)
        self.assertEqual(out["update"]["unknown"], [out["otherStages"][0]])
        self.assertEqual(out["after"]["second"], {"label": "Channel 2", "note": "Reverb on"})
        self.assertEqual(out["after"]["first"], {"label": "Channel 1 <b>bold</b>", "note": ""})
        self.assertEqual(out["after"]["listText"][1], ["Channel 2", "Reverb on"])
        self.assertTrue(out["after"]["sameRows"], "the list rows were rebuilt")
        self.assertEqual(len(out["calls"]["setNodes"]), 1, "the layout was rebuilt")
        self.assertEqual(out["calls"]["frame"], 1, "the camera was moved")
        self.assertEqual(out["calls"]["refreshLabels"], 2)

    def test_the_host_copy_is_not_shared_and_updates_cannot_pollute_prototypes(self):
        self.assertEqual(self.out["before"]["first"]["label"], "Channel 1 <b>bold</b>")
        self.assertIsNone(self.out["after"]["polluted"])

    def test_an_invalid_envelope_is_rejected_and_the_plane_kept(self):
        self.assertIsNotNone(self.out["rejected"])
        self.assertEqual(self.out["kept"]["label"], "Channel 2")

    def test_the_embed_mode_never_fetches(self):
        self.assertEqual(self.out["fetches"], 0)

    def test_the_page_publishes_the_documented_entry_point(self):
        page = self.out["page"]
        self.assertTrue(page["published"])
        self.assertEqual(page["events"], [page["readyEvent"]])
        self.assertEqual(page["shown"], len(self.out["built"]))
        self.assertEqual(page["rows"], len(self.out["built"]))
        # No WebGL2 in the stand-in: the inert viewer is used and the list is shown instead.
        self.assertEqual(page["listClass"], "embed-list")
        self.assertIn("listed instead", page["notice"])


if __name__ == "__main__":
    unittest.main()
