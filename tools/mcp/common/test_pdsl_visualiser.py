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


if __name__ == "__main__":
    unittest.main()
