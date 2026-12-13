"""Tests for the concept explorer app (``docs/visualise/explorer/``): page
smoke checks on the wiring, the pure ``concepts.js`` logic run under Node, and
the three shell additions it relies on (``viewer.frame``, edge styling by kind
with dashed gaps, and the ``createChrome`` ``onSelect`` callback). The rendering
itself needs a WebGL context and is a documented manual step
(``docs/visualise/README.md``)."""

import json
import math
import os
import re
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
_SHARED = _REPO_ROOT / "docs" / "visualise" / "shared"
_EXPLORER = _REPO_ROOT / "docs" / "visualise" / "explorer"
_NODE = shutil.which("node")

_CHROME_IDS = ("search", "results", "breadcrumb", "back", "forward",
               "details", "legend", "live", "viewer-canvas", "labels")
_EXPLORER_ELEMENTS = ("start", "start-spine", "start-families", "start-layers", "relationship")


class TestExplorerPageWiring(unittest.TestCase):
    """The explorer page imports the shell and the local logic and declares the
    element ids the shell and the explorer wire to."""

    def setUp(self):
        self.html = (_EXPLORER / "index.html").read_text(encoding="utf-8")

    def test_imports_the_shell_modules_and_local_concepts(self):
        self.assertIn("from '../shared/envelope.js'", self.html)
        self.assertIn("from '../shared/viewer.js'", self.html)
        self.assertIn("from '../shared/chrome.js'", self.html)
        self.assertIn("from './concepts.js'", self.html)
        self.assertIn("from './explorer.js'", self.html)

    def test_references_the_shared_and_explorer_stylesheets(self):
        self.assertIn('href="../shared/chrome.css"', self.html)
        self.assertIn('href="explorer.css"', self.html)

    def test_declares_every_chrome_element_id(self):
        for element_id in _CHROME_IDS:
            self.assertIn(f'id="{element_id}"', self.html, element_id)

    def test_declares_the_explorer_start_panel_and_toggle(self):
        for element_id in _EXPLORER_ELEMENTS:
            self.assertIn(f'id="{element_id}"', self.html, element_id)
        for value in ("all", "inheritance", "off"):
            self.assertIn(f'value="{value}"', self.html, value)

    def test_search_control_promises_only_what_search_reaches(self):
        """The shell's search scores nodes and groups only, so the search
        label and placeholder name types, packages and modules and do not claim
        to find concepts (the start panel is the concept entry point)."""
        label = re.search(r'<label[^>]*for="search"[^>]*>([^<]*)</label>', self.html).group(1)
        placeholder = re.search(r'id="search"[^>]*placeholder="([^"]*)"', self.html).group(1)
        for text in (label, placeholder):
            self.assertNotIn("concept", text.lower())
            self.assertIn("types", text.lower())

    def test_explorer_css_does_not_redefine_shared_theme_tokens(self):
        """The explorer stylesheet layers over chrome.css; it reuses the shared
        theme tokens rather than redeclaring the ``:root`` palette."""
        css = (_EXPLORER / "explorer.css").read_text(encoding="utf-8")
        self.assertNotIn(":root", css)
        self.assertIn("var(--", css)


_FIXTURE = r"""
const data = {
  schema: 'almostrealism-visualise', kind: 'concept-graph',
  generated: { commit: 'abc1234', at: 'x', by: 'test' },
  groups: [
    { id: 'layer:base', label: 'base', kind: 'layer', parent: null },
    { id: 'package:base/core/x', label: 'x', kind: 'package', parent: 'layer:base' },
  ],
  nodes: [
    { id: 'x.A', label: 'A', kind: 'interface', group: 'package:base/core/x', position: [0, 0, 0], attrs: {}, docs: [] },
    { id: 'x.B', label: 'B', kind: 'class', group: 'package:base/core/x', position: [1, 0, 0], attrs: {}, docs: [] },
    { id: 'x.C', label: 'C', kind: 'class', group: 'package:base/core/x', position: [2, 0, 0], attrs: {}, docs: [] },
  ],
  edges: [
    { from: 'x.B', to: 'x.A', kind: 'implements' },
    { from: 'x.C', to: 'x.A', kind: 'extends' },
    { from: 'x.A', to: 'x.B', kind: 'gap', attrs: { family: 1, anchor: 'm.md#gaps' } },
  ],
  payload: {
    spine: [
      { id: 'x.A', ids: ['x.A', 'x.B'], concept: '`A`', where: 'base', what: '**the A**', ref: 'docs/a.md' },
      { id: null, ids: [], concept: 'Unresolved', where: 'base', what: 'none', ref: 'docs/b.md' },
    ],
    families: [
      { number: 1, name: 'Spatial functions', anchor: 'm.md#1', members: ['x.A', 'x.C'],
        gaps: [
          { text: '**gap one**', types: ['x.A', 'x.B'], anchor: 'm.md#gaps' },
          { text: 'single', types: ['x.C'], anchor: 'm.md#gaps' },
        ] },
    ],
    layers: [
      { id: 'layer:base', builds_on: [], concepts: 'core', map: 'base/concept-map.md' },
    ],
  },
};
"""

_CONCEPTS_RUNNER = """
const shared = process.argv[2];
const explorer = process.argv[3];
const { Envelope } = await import(shared + '/envelope.js');
const c = await import(explorer + '/concepts.js');
""" + _FIXTURE + """
const envelope = new Envelope(data);
const points = c.entryPoints(envelope);

const spineRow = c.resolveConcept(points, { kind: 'spine', rowId: 'x.A' });
const spineHash = c.resolveConcept(points, { kind: 'spine', rowId: '#1' });
const family = c.resolveConcept(points, { kind: 'family', number: 1 });
const gap = c.resolveConcept(points, { kind: 'gap', number: 1, index: 0 });
const singleGap = c.resolveConcept(points, { kind: 'gap', number: 1, index: 1 });
const missing = c.resolveConcept(points, { kind: 'family', number: 99 });

const roundTrip = (state) => c.decodeState(c.encodeState(state));

console.log(JSON.stringify({
  spineLen: points.spine.length,
  spine0ids: points.spine[0].ids,
  spine0rowId: points.spine[0].rowId,
  spine1rowId: points.spine[1].rowId,
  famLen: points.families.length,
  famMembers: points.families[0].members,
  famGapCount: points.families[0].gapCount,
  gap0: points.families[0].gaps[0],
  layersLen: points.layers.length,
  layer0label: points.layers[0].label,
  spineResolveIds: spineRow.ids,
  spineHashResolveIds: spineHash.ids,
  familyResolveMembers: family.members,
  familyResolveGapCount: family.gaps.length,
  gapResolveIds: gap.ids,
  gapResolveEdges: gap.gapEdges,
  singleGapResolveIds: singleGap.ids,
  singleGapResolveEdges: singleGap.gapEdges,
  singleGapFocusId: singleGap.focusId,
  singleGapNote: singleGap.note,
  gapFocusId: gap.focusId,
  gapNote: gap.note,
  spineFocusId: spineRow.focusId,
  familyFocusId: family.focusId,
  unresolvedSpineNote: spineHash.note,
  unresolvedSpineFocusId: spineHash.focusId,
  spineNote: spineRow.note,
  familyNote: family.note,
  missing: missing,
  relAll: c.relationshipEdges(envelope, 'all').map((e) => e.kind).sort(),
  relInh: c.relationshipEdges(envelope, 'inheritance').map((e) => e.kind).sort(),
  relOff: c.relationshipEdges(envelope, 'off'),
  drawnAllGapKinds: c.drawnEdges(envelope, 'all', gap.gapEdges).map((e) => e.kind).sort(),
  drawnInhGapKinds: c.drawnEdges(envelope, 'inheritance', gap.gapEdges).map((e) => e.kind).sort(),
  drawnOffGapKinds: c.drawnEdges(envelope, 'off', gap.gapEdges).map((e) => e.kind).sort(),
  drawnAllNoConcept: c.drawnEdges(envelope, 'all', []).map((e) => e.kind).sort(),
  encSelect: c.encodeState({ select: 'x.A' }),
  encSpine: c.encodeState({ concept: { kind: 'spine', rowId: 'x.A' } }),
  encFamily: c.encodeState({ concept: { kind: 'family', number: 1 } }),
  encGap: c.encodeState({ concept: { kind: 'gap', number: 1, index: 0 } }),
  encRel: c.encodeState({ select: 'x.A', rel: 'all' }),
  encDefaultRel: c.encodeState({ select: 'x.A', rel: 'inheritance' }),
  rtSelect: roundTrip({ select: 'x.A', rel: 'inheritance' }),
  rtSpine: roundTrip({ concept: { kind: 'spine', rowId: 'x.A' }, rel: 'inheritance' }),
  rtFamily: roundTrip({ concept: { kind: 'family', number: 1 }, rel: 'inheritance' }),
  rtGap: roundTrip({ concept: { kind: 'gap', number: 1, index: 0 }, rel: 'all' }),
  parseFamilyClean: c.parseConcept('family:1'),
  parseFamilyTrailing: c.parseConcept('family:1x'),
  parseFamilyDecimal: c.parseConcept('family:1.5'),
  parseGapClean: c.parseConcept('gap:1.0'),
  parseGapTrailing: c.parseConcept('gap:1.0x'),
  parseGapTrailingNumber: c.parseConcept('gap:1x.0'),
  parseGapExtraDot: c.parseConcept('gap:1.0.2'),
  parseGapNoIndex: c.parseConcept('gap:1'),
}));
"""

_SHELL_RUNNER = """
const shared = process.argv[2];
const { Envelope } = await import(shared + '/envelope.js');
const viewer = await import(shared + '/viewer.js');
const chrome = await import(shared + '/chrome.js');
""" + _FIXTURE + """
// A minimal DOM so chrome's element builder runs under Node.
globalThis.Node = class {};
const makeEl = () => ({
  addEventListener() {}, setAttribute() {}, append() {}, replaceChildren() {},
  textContent: '', value: '', disabled: false, style: {},
});
globalThis.document = { createElement: () => makeEl() };

const envelope = new Envelope(data);
const parts = {};
for (const id of ['search', 'results', 'breadcrumb', 'back', 'forward', 'details', 'legend', 'live']) {
  parts[id] = makeEl();
}
const fakeViewer = { onPick() {}, setFocus() {}, flyTo() {}, clearFocus() {}, setEdges() {} };
let captured = null;
const api = chrome.createChrome(parts, envelope, fakeViewer, { onSelect: (id) => { captured = id; } });
api.select('x.A');
api.select('');

// The inert viewer (no WebGL context) still exposes frame as a no-op.
const inert = viewer.createViewer({ getContext: () => null });

console.log(JSON.stringify({
  gapDashed: viewer.defaultEdgeStyle('gap').dashed,
  gapHasColour: typeof viewer.defaultEdgeStyle('gap').colour === 'number',
  extendsDashed: viewer.defaultEdgeStyle('extends').dashed,
  implementsDashed: viewer.defaultEdgeStyle('implements').dashed,
  onSelectCaptured: captured,
  inertAvailable: inert.available,
  inertHasFrame: typeof inert.frame,
  frameSquare: viewer.frameDistance(10, 50, 1),
  framePortrait: viewer.frameDistance(10, 50, 0.5),
  frameLandscape: viewer.frameDistance(10, 50, 2),
  frameZeroAspect: viewer.frameDistance(10, 50, 0),
  frameDoubleRadius: viewer.frameDistance(20, 50, 1),
}));
"""

_STARTUP_RUNNER = """
const shared = process.argv[2];
const explorerDir = process.argv[3];
const { Envelope } = await import(shared + '/envelope.js');
const concepts = await import(explorerDir + '/concepts.js');
const { startExplorer } = await import(explorerDir + '/explorer.js');
""" + _FIXTURE + """
// A minimal DOM and a recording viewer/chrome, so the page wiring runs under Node.
const makeEl = () => ({
  addEventListener() {}, setAttribute() {}, append() {}, replaceChildren() {},
  textContent: '', value: '', style: {},
});

async function start(search, viewerAvailable) {
  const elements = new Map();
  globalThis.document = {
    getElementById: (id) => { if (!elements.has(id)) elements.set(id, makeEl()); return elements.get(id); },
    querySelectorAll: () => [],
    createElement: () => makeEl(),
  };
  globalThis.location = { search, pathname: '/explorer/' };
  const urls = [];
  globalThis.history = { replaceState: (state, title, url) => urls.push(url) };
  const calls = [];
  const viewer = {
    available: viewerAvailable, reason: 'WebGL2 is not available in this browser',
    setGroups() {}, setNodes() {}, setEdges() {},
    setFocus: (id, ids) => calls.push(['setFocus', id, ids]),
    frame: (ids) => calls.push(['frame', ids]),
    clearFocus: () => calls.push(['clearFocus']),
  };
  let onSelect = null;
  const createChrome = (parts, envelope, v, options) => {
    onSelect = options.onSelect;
    return { select: (id) => { calls.push(['select', id]); onSelect(id); } };
  };
  await startExplorer({
    dataUrl: 'unused', repoUrl: 'https://example.invalid/repo',
    loadEnvelope: async () => new Envelope(data),
    createViewer: () => viewer, createChrome,
    repoLink: () => null, concepts,
  });
  return { notice: elements.get('notice').textContent, urls, calls };
}

console.log(JSON.stringify({
  valid: await start('?concept=family:1', true),
  stale: await start('?concept=family:99', true),
  staleWithSelect: await start('?concept=gap:1.7&select=x.B', true),
  staleWithoutWebgl: await start('?concept=spine:missing', false),
  selectOnly: await start('?select=x.C', true),
  malformed: await start('?concept=garbage', true),
  malformedWithSelect: await start('?concept=gap:1&select=x.B', true),
  malformedTrailing: await start('?concept=family:1x', true),
}));
"""


@unittest.skipIf(_NODE is None, "node is not installed; the Node run is optional")
class TestConceptsUnderNode(unittest.TestCase):
    """``concepts.js`` builds the entry points, resolves concepts and round-trips
    URL state, all without a DOM."""

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="visualise-explorer-test-")

    def tearDown(self):
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _run(self, source):
        runner = os.path.join(self.tmp, "run.mjs")
        with open(runner, "w") as handle:
            handle.write(source)
        result = subprocess.run([_NODE, runner, _SHARED.as_uri(), _EXPLORER.as_uri()],
                                capture_output=True, text=True, timeout=120, check=False)
        self.assertEqual(result.returncode, 0, result.stderr)
        return json.loads(result.stdout.strip().splitlines()[-1])

    def test_entry_points_and_resolution(self):
        out = self._run(_CONCEPTS_RUNNER)
        self.assertEqual(out["spineLen"], 2)
        self.assertEqual(out["spine0ids"], ["x.A", "x.B"])
        self.assertEqual(out["spine0rowId"], "x.A")
        self.assertEqual(out["spine1rowId"], "#1")
        self.assertEqual(out["famLen"], 1)
        self.assertEqual(out["famMembers"], ["x.A", "x.C"])
        self.assertEqual(out["famGapCount"], 2)
        self.assertEqual(out["gap0"], {"index": 0, "text": "**gap one**",
                                       "types": ["x.A", "x.B"], "anchor": "m.md#gaps"})
        self.assertEqual(out["layersLen"], 1)
        self.assertEqual(out["layer0label"], "base")

    def test_concept_resolution_to_ids_and_gap_edges(self):
        out = self._run(_CONCEPTS_RUNNER)
        self.assertEqual(out["spineResolveIds"], ["x.A", "x.B"])
        self.assertEqual(out["spineHashResolveIds"], [])
        self.assertEqual(out["familyResolveMembers"], ["x.A", "x.C"])
        self.assertEqual(out["familyResolveGapCount"], 2)
        self.assertEqual(out["gapResolveIds"], ["x.A", "x.B"])
        self.assertEqual(out["gapResolveEdges"], [{"from": "x.A", "to": "x.B", "kind": "gap"}])
        self.assertEqual(out["singleGapResolveIds"], ["x.C"])
        self.assertEqual(out["singleGapResolveEdges"], [])
        self.assertIsNone(out["missing"])

    def test_single_type_gap_is_marked_on_its_type(self):
        """A gap on one type has no edge, so it names that type as the focus the
        viewer enlarges and labels, with a panel note; a two-type gap and the
        set-valued concepts keep a null focus (no single enlarged node)."""
        out = self._run(_CONCEPTS_RUNNER)
        self.assertEqual(out["singleGapFocusId"], "x.C")
        self.assertIn("single type", out["singleGapNote"])
        self.assertIsNone(out["gapFocusId"])
        self.assertIsNone(out["gapNote"])
        self.assertIsNone(out["spineFocusId"])
        self.assertIsNone(out["familyFocusId"])

    def test_concept_with_no_resolved_types_says_so(self):
        """A concept none of whose types resolved has empty ids, so it carries a
        note explaining why nothing is highlighted; concepts that resolved to
        types (spine row, family) carry no note."""
        out = self._run(_CONCEPTS_RUNNER)
        self.assertEqual(out["spineHashResolveIds"], [])
        self.assertEqual(out["unresolvedSpineNote"],
                         "None of the types this concept names are in the graph, "
                         "so nothing is highlighted.")
        self.assertIsNone(out["unresolvedSpineFocusId"])
        self.assertIsNone(out["spineNote"])
        self.assertIsNone(out["familyNote"])

    def test_explorer_leaves_the_scene_undimmed_for_an_empty_concept(self):
        """The explorer only focuses and frames a concept that has types; an
        empty one clears the focus instead of dimming every node."""
        source = (_EXPLORER / "explorer.js").read_text()
        self.assertRegex(source, r"if \(resolved\.ids\.length\) \{\s*viewer\.setFocus\(")
        self.assertRegex(source, r"\} else \{\s*viewer\.clearFocus\(\);")

    def test_deep_link_to_a_concept_selects_it(self):
        """A ``?concept=`` that resolves focuses and frames its types, keeps
        the token in the URL and leaves the notice empty."""
        out = self._run(_STARTUP_RUNNER)["valid"]
        self.assertEqual(out["notice"], "")
        self.assertIn(["setFocus", None, ["x.A", "x.C"]], out["calls"])
        self.assertIn(["frame", ["x.A", "x.C"]], out["calls"])
        self.assertEqual(out["urls"][-1], "?concept=family%3A1")
        self.assertNotIn("select", [call[0] for call in out["calls"]])

    def test_stale_concept_deep_link_is_reported_and_dropped(self):
        """A ``?concept=`` naming nothing in the graph is reported in the
        notice, removed from the URL, and highlights nothing."""
        out = self._run(_STARTUP_RUNNER)["stale"]
        self.assertEqual(out["notice"], "The linked concept family:99 is not in this concept graph; "
                                        "choose one from the start panel.")
        self.assertEqual(out["urls"][-1], "/explorer/")
        self.assertEqual([call for call in out["calls"] if call[0] != "clearFocus"], [])

    def test_stale_concept_deep_link_falls_back_to_select(self):
        """When the concept token is stale, a ``?select=`` in the same URL
        still applies, and the URL ends up naming only that selection."""
        out = self._run(_STARTUP_RUNNER)["staleWithSelect"]
        self.assertIn("gap:1.7", out["notice"])
        self.assertIn(["select", "x.B"], out["calls"])
        self.assertEqual(out["urls"][-1], "?select=x.B")

    def test_stale_concept_notice_keeps_the_no_webgl_notice(self):
        """The stale-link message is appended to, not replacing, the notice the
        page shows when WebGL is unavailable."""
        notice = self._run(_STARTUP_RUNNER)["staleWithoutWebgl"]["notice"]
        self.assertTrue(notice.startswith("WebGL2 is not available in this browser;"), notice)
        self.assertTrue(notice.endswith("The linked concept spine:missing is not in this concept graph; "
                                        "choose one from the start panel."), notice)

    def test_select_deep_link_without_concept(self):
        """A bare ``?select=`` applies through the chrome with no notice."""
        out = self._run(_STARTUP_RUNNER)["selectOnly"]
        self.assertEqual(out["notice"], "")
        self.assertEqual(out["calls"], [["select", "x.C"]])
        self.assertEqual(out["urls"][-1], "?select=x.C")

    def test_malformed_concept_deep_link_is_reported_and_dropped(self):
        """A ``?concept=`` that does not parse as a concept token is reported
        verbatim, removed from the URL, and highlights nothing."""
        out = self._run(_STARTUP_RUNNER)["malformed"]
        self.assertEqual(out["notice"], "The linked concept garbage is not in this concept graph; "
                                        "choose one from the start panel.")
        self.assertEqual(out["urls"][-1], "/explorer/")
        self.assertEqual(out["calls"], [])

    def test_malformed_concept_deep_link_falls_back_to_select(self):
        """A gap token missing its index is reported, and the ``?select=``
        beside it still applies and becomes the only state in the URL."""
        out = self._run(_STARTUP_RUNNER)["malformedWithSelect"]
        self.assertIn("The linked concept gap:1 is not", out["notice"])
        self.assertEqual(out["calls"], [["select", "x.B"]])
        self.assertEqual(out["urls"][-1], "?select=x.B")

    def test_parse_concept_rejects_malformed_numeric_tokens(self):
        """A family or gap token whose numeric part carries a trailing
        remainder (``family:1x``, ``gap:1.0x``, ``gap:1.0.2``) is malformed and
        parses to null, so it is never silently resolved to the integer prefix;
        a clean token still parses."""
        out = self._run(_CONCEPTS_RUNNER)
        self.assertEqual(out["parseFamilyClean"], {"kind": "family", "number": 1})
        self.assertIsNone(out["parseFamilyTrailing"])
        self.assertIsNone(out["parseFamilyDecimal"])
        self.assertEqual(out["parseGapClean"], {"kind": "gap", "number": 1, "index": 0})
        self.assertIsNone(out["parseGapTrailing"])
        self.assertIsNone(out["parseGapTrailingNumber"])
        self.assertIsNone(out["parseGapExtraDot"])
        self.assertIsNone(out["parseGapNoIndex"])

    def test_malformed_trailing_token_is_reported_not_silently_resolved(self):
        """A ``family:1x`` token (a real family number with a trailing
        remainder) is reported as a dead link and dropped from the URL rather
        than silently selecting family 1."""
        out = self._run(_STARTUP_RUNNER)["malformedTrailing"]
        self.assertEqual(out["notice"], "The linked concept family:1x is not in this concept graph; "
                                        "choose one from the start panel.")
        self.assertEqual(out["urls"][-1], "/explorer/")
        self.assertEqual(out["calls"], [])

    def test_relationship_edge_filter(self):
        out = self._run(_CONCEPTS_RUNNER)
        self.assertEqual(out["relAll"], ["extends", "gap", "implements"])
        self.assertEqual(out["relInh"], ["extends", "implements"])
        self.assertEqual(out["relOff"], [])

    def test_drawn_edges_force_gap_without_duplicating(self):
        """``drawnEdges`` forces a selected concept's gap edges into the drawn
        set under ``inheritance``/``off``, but does not draw a gap already in
        the ``all`` base a second time."""
        out = self._run(_CONCEPTS_RUNNER)
        self.assertEqual(out["drawnAllGapKinds"], ["extends", "gap", "implements"])
        self.assertEqual(out["drawnInhGapKinds"], ["extends", "gap", "implements"])
        self.assertEqual(out["drawnOffGapKinds"], ["gap"])
        self.assertEqual(out["drawnAllNoConcept"], ["extends", "gap", "implements"])

    def test_url_state_round_trips(self):
        out = self._run(_CONCEPTS_RUNNER)
        self.assertEqual(out["encDefaultRel"], "?select=x.A")
        self.assertIn("rel=all", out["encRel"])
        self.assertEqual(out["rtSelect"], {"select": "x.A", "concept": None, "rel": "inheritance"})
        self.assertEqual(out["rtSpine"],
                         {"select": None, "concept": {"kind": "spine", "rowId": "x.A"}, "rel": "inheritance"})
        self.assertEqual(out["rtFamily"],
                         {"select": None, "concept": {"kind": "family", "number": 1}, "rel": "inheritance"})
        self.assertEqual(out["rtGap"],
                         {"select": None, "concept": {"kind": "gap", "number": 1, "index": 0}, "rel": "all"})

    def test_shell_additions(self):
        out = self._run(_SHELL_RUNNER)
        self.assertTrue(out["gapDashed"])
        self.assertTrue(out["gapHasColour"])
        self.assertFalse(out["extendsDashed"])
        self.assertFalse(out["implementsDashed"])
        self.assertEqual(out["onSelectCaptured"], "x.A")
        self.assertFalse(out["inertAvailable"])
        self.assertEqual(out["inertHasFrame"], "function")

    def test_frame_distance_fits_the_bounding_sphere(self):
        """``frameDistance`` keeps the whole bounding sphere inside the view:
        at least ``radius / sin(halfFov)`` away (the old fixed offset of about
        0.97 x the diagonal clipped it), further for a portrait viewport, set by
        the vertical field of view for a landscape one, and linear in radius."""
        out = self._run(_SHELL_RUNNER)
        fits = 10 / math.sin(math.radians(25))
        self.assertGreaterEqual(out["frameSquare"], fits)
        self.assertGreater(out["frameSquare"], 0.97 * 20)
        self.assertGreater(out["framePortrait"], out["frameSquare"])
        half_horizontal = math.atan(math.tan(math.radians(25)) * 0.5)
        self.assertGreaterEqual(out["framePortrait"], 10 / math.sin(half_horizontal))
        self.assertAlmostEqual(out["frameLandscape"], out["frameSquare"], places=9)
        self.assertAlmostEqual(out["frameZeroAspect"], out["frameSquare"], places=9)
        self.assertAlmostEqual(out["frameDoubleRadius"], 2 * out["frameSquare"], places=9)


if __name__ == "__main__":
    unittest.main()
