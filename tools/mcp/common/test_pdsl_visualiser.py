"""Tests for the PDSL visualiser app under ``docs/visualise/pdsl/``.

Two surfaces are covered. The wiring tests check, without a browser, that the
page and its entry module pull in the shared shell (``envelope.js``,
``viewer.js``, ``chrome.js``) and the app's own modules. The Node tests drive
``trace.js`` over the committed fixtures the way ``test_visualise_demo.py``
drives ``envelope.js``: a small driver module imports the real sources and
prints a JSON summary the test asserts on. Rendering needs a WebGL context and
stays a manual step (``docs/visualise/pdsl/README.md``).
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

const errorData = JSON.parse(await readFile(errorFixture, 'utf8'));
const errorTrace = new Trace(new Envelope(errorData));
const err = errorTrace.error();
const errorToken = err && err.span
  ? errorTrace.smallestCovering('tokens', err.span[0], err.span[1]) : null;

console.log(JSON.stringify({
  productId: product ? product.id : null,
  lineage,
  stages: trace.stageIds(),
  payloadStages: data.payload.stages.map((s) => s.id),
  error: errorTrace.error(),
  errorStages: errorTrace.stageIds(),
  errorToken: errorToken ? { id: errorToken.id, span: errorToken.span } : null,
}));
""" % (_PRODUCT_LINE, _PRODUCT_COLUMN)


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


if __name__ == "__main__":
    unittest.main()
