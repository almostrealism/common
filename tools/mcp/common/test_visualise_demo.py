"""Smoke test of the visualisation shell: the demo page's wiring, the
vendored three.js import chain, and ``envelope.js`` run under Node over a
schema-valid envelope. The rendering itself needs a WebGL context and is a
manual step (``docs/visualise/README.md``)."""

import json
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

from visualise_schema import validate_envelope  # noqa: E402

_REPO_ROOT = Path(__file__).resolve().parents[3]
_SHARED = _REPO_ROOT / "docs" / "visualise" / "shared"
_NODE = shutil.which("node")


def _envelope():
    """A small concept-graph envelope: two layers, three types, two edges."""
    def node(qualified, kind, group, position):
        return {"id": qualified, "label": qualified.rsplit(".", 1)[-1], "kind": kind,
                "group": group, "position": position, "attrs": {}, "docs": [],
                "source": {"path": f"{qualified.replace('.', '/')}.java", "line": 1}}
    return {
        "schema": "almostrealism-visualise",
        "kind": "concept-graph",
        "generated": {"commit": "abc1234", "at": "2026-12-09T00:00:00Z", "by": "test"},
        "groups": [
            {"id": "layer:base", "label": "base", "kind": "layer", "parent": None},
            {"id": "layer:compute", "label": "compute", "kind": "layer", "parent": None},
            {"id": "module:base/core", "label": "core", "kind": "module", "parent": "layer:base"},
            {"id": "package:base/core/x.core", "label": "x.core", "kind": "package",
             "parent": "module:base/core"},
            {"id": "module:compute/algebra", "label": "algebra", "kind": "module",
             "parent": "layer:compute"},
            {"id": "package:compute/algebra/x.collect", "label": "x.collect",
             "kind": "package", "parent": "module:compute/algebra"},
        ],
        "nodes": [
            node("x.core.Producer", "interface", "package:base/core/x.core", [0, 0, 0]),
            node("x.core.MemoryData", "interface", "package:base/core/x.core", [1, 0, 0]),
            node("x.collect.PackedCollection", "class", "package:compute/algebra/x.collect",
                 [0, 120, 0]),
        ],
        "edges": [
            {"from": "x.collect.PackedCollection", "to": "x.core.MemoryData",
             "kind": "implements"},
            {"from": "x.core.MemoryData", "to": "x.core.Producer", "kind": "gap"},
        ],
        "payload": {"spine": [], "families": [], "layers": []},
    }


_RUNNER = """
import { readFile } from 'node:fs/promises';
const shared = process.argv[2];
const data = process.argv[3];
const { loadEnvelope, checkEnvelope } = await import(shared + '/envelope.js');
const fakeFetch = async (url) => ({ ok: true, json: async () => JSON.parse(await readFile(url, 'utf8')) });
const envelope = await loadEnvelope(data, fakeFetch);
let rejected = false;
try { checkEnvelope({ ...envelope.data, schema: 'other' }); } catch (e) { rejected = true; }
const viewer = await import(shared + '/viewer.js');
const chrome = await import(shared + '/chrome.js');
console.log(JSON.stringify({
  nodes: envelope.nodes.size,
  groups: envelope.groups.size,
  ancestors: envelope.ancestors('x.collect.PackedCollection').map((g) => g.id),
  neighbourhood: [...envelope.neighbourhood('x.collect.PackedCollection', 1)].sort(),
  twoHops: [...envelope.neighbourhood('x.collect.PackedCollection', 2)].sort(),
  search: envelope.search('packed').map((m) => m.id),
  under: envelope.nodesUnder('layer:base').sort(),
  supertypes: envelope.edgesOf('x.collect.PackedCollection', ['implements']).out.map((e) => e.to),
  rejected,
  createViewer: typeof viewer.createViewer,
  createChrome: typeof chrome.createChrome,
  repoLink: chrome.repoLink('https://example.org/r', 'abc1234', 'a/B.java', 7),
  concepts: chrome.conceptEntries({ payload: { spine: [], families: [{ number: 1, name: 'F',
    anchor: 'm.md#f', members: ['x'], gaps: [{ text: '**g**', types: ['x'], anchor: 'm.md#gaps' }] }] } }, 'x'),
}));
"""


class TestDemoWiring(unittest.TestCase):
    """The demo page and shell modules reference the vendored files they need."""

    def test_demo_imports_the_shell_and_loads_the_export(self):
        html = (_SHARED / "demo.html").read_text(encoding="utf-8")
        self.assertIn("import { loadEnvelope } from './envelope.js'", html)
        self.assertIn("import { createViewer } from './viewer.js'", html)
        self.assertIn("import { createChrome } from './chrome.js'", html)
        self.assertIn("loadEnvelope('../data/concept-graph.json')", html)
        self.assertIn('href="chrome.css"', html)

    def test_viewer_imports_the_vendored_three_js(self):
        viewer = (_SHARED / "viewer.js").read_text(encoding="utf-8")
        imports = re.findall(r"from '(\./vendor/three/[^']+)'", viewer)
        self.assertEqual(sorted(imports), ["./vendor/three/OrbitControls.min.js",
                                           "./vendor/three/three.module.min.js"])
        for path in imports:
            self.assertTrue((_SHARED / path).is_file(), path)

    def test_instanced_material_colours_through_instance_colour(self):
        """Per-instance colour is carried by ``setColorAt`` (``instanceColor``),
        which the vendored three.js fragment shader applies whenever
        ``instanceColor`` exists (its fragment ``USE_COLOR`` define is
        ``vertexColors||instancingColor||batchingColor``). The material must NOT
        set ``vertexColors: true``: the glyph geometries carry no per-vertex
        ``color`` attribute, so enabling it makes the vertex shader multiply by an
        absent attribute (WebGL default ``(0,0,0)``) and render every glyph black."""
        viewer = (_SHARED / "viewer.js").read_text(encoding="utf-8")
        self.assertIn("setColorAt", viewer, "per-instance colour mechanism missing")
        material = re.search(r"new THREE\.MeshStandardMaterial\(\{[^}]*\}\)", viewer)
        self.assertIsNotNone(material, "instanced glyph material not found")
        self.assertNotIn("vertexColors", material.group(0))

    def test_orbit_controls_import_their_sibling_module_build(self):
        controls = (_SHARED / "vendor/three/OrbitControls.min.js").read_text(encoding="utf-8")
        self.assertIn('from"./three.module.min.js"', controls)
        self.assertNotIn('from"three"', controls)

    def test_vendoring_record_and_licence_are_present(self):
        vendor = _SHARED / "vendor" / "three"
        self.assertIn("MIT License", (vendor / "LICENSE").read_text(encoding="utf-8"))
        record = (vendor / "VENDORING.md").read_text(encoding="utf-8")
        for name in ("three.module.min.js", "OrbitControls.min.js", "LICENSE"):
            self.assertIn(name, record)

    def test_the_fixture_envelope_is_schema_valid(self):
        self.assertEqual(validate_envelope(_envelope()), [])


@unittest.skipIf(_NODE is None, "node is not installed; the Node smoke run is optional")
class TestEnvelopeUnderNode(unittest.TestCase):
    """``envelope.js`` parses and indexes an envelope without a browser, and the
    viewer and chrome modules resolve their imports."""

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="visualise-demo-test-")

    def tearDown(self):
        shutil.rmtree(self.tmp, ignore_errors=True)

    def test_load_envelope_indexes_the_fixture(self):
        data = os.path.join(self.tmp, "envelope.json")
        with open(data, "w") as handle:
            json.dump(_envelope(), handle)
        runner = os.path.join(self.tmp, "run.mjs")
        with open(runner, "w") as handle:
            handle.write(_RUNNER)
        result = subprocess.run([_NODE, runner, _SHARED.as_uri(), data],
                                capture_output=True, text=True, timeout=120, check=False)
        self.assertEqual(result.returncode, 0, result.stderr)
        out = json.loads(result.stdout.strip().splitlines()[-1])
        self.assertEqual((out["nodes"], out["groups"]), (3, 6))
        self.assertEqual(out["ancestors"], ["layer:compute", "module:compute/algebra",
                                            "package:compute/algebra/x.collect"])
        self.assertEqual(out["neighbourhood"], ["x.collect.PackedCollection",
                                                "x.core.MemoryData"])
        self.assertEqual(out["twoHops"], ["x.collect.PackedCollection", "x.core.MemoryData",
                                          "x.core.Producer"])
        self.assertEqual(out["search"][0], "x.collect.PackedCollection")
        self.assertEqual(out["under"], ["x.core.MemoryData", "x.core.Producer"])
        self.assertEqual(out["supertypes"], ["x.core.MemoryData"])
        self.assertTrue(out["rejected"])
        self.assertEqual((out["createViewer"], out["createChrome"]), ("function", "function"))
        self.assertEqual(out["repoLink"], "https://example.org/r/blob/abc1234/a/B.java#L7")
        self.assertEqual([c["path"] for c in out["concepts"]], ["m.md#f", "m.md#gaps"])

    def test_nodes_under_terminates_on_a_cyclic_group_tree(self):
        runner = os.path.join(self.tmp, "cycle.mjs")
        with open(runner, "w") as handle:
            handle.write(_CYCLE_RUNNER)
        result = subprocess.run([_NODE, runner, _SHARED.as_uri()],
                                capture_output=True, text=True, timeout=30, check=False)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(json.loads(result.stdout.strip().splitlines()[-1]),
                         ["n.A", "n.B"])


_CYCLE_RUNNER = """
const shared = process.argv[2];
const { Envelope } = await import(shared + '/envelope.js');
const envelope = new Envelope({
  schema: 'almostrealism-visualise', kind: 'concept-graph',
  generated: { commit: 'x', at: 'x', by: 'x' },
  groups: [
    { id: 'g:A', label: 'A', kind: 'group', parent: 'g:B' },
    { id: 'g:B', label: 'B', kind: 'group', parent: 'g:A' },
  ],
  nodes: [
    { id: 'n.A', label: 'A', kind: 'class', group: 'g:A', position: [0, 0, 0] },
    { id: 'n.B', label: 'B', kind: 'class', group: 'g:B', position: [0, 0, 0] },
  ],
  edges: [], payload: {},
});
console.log(JSON.stringify(envelope.nodesUnder('g:A').sort()));
"""


if __name__ == "__main__":
    unittest.main()
