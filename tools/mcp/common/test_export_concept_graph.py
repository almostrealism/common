"""Tests for the concept-graph export, its schema validation and the upkeep
check, run end to end over a small fixture repository."""

import copy
import importlib.util
import io
import json
import os
import shutil
import sys
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path

_DIR = os.path.dirname(os.path.abspath(__file__))
if _DIR not in sys.path:
    sys.path.insert(0, _DIR)

from concept_graph import build_concept_graph, module_dependencies  # noqa: E402
from visualise_schema import (  # noqa: E402
    UnsupportedKeyword, envelope_integrity, validate, validate_envelope,
)

_REPO_ROOT = Path(__file__).resolve().parents[3]


def _script(name):
    """The module of the hyphen-named script ``scripts/<name>``."""
    spec = importlib.util.spec_from_file_location(
        name.replace("-", "_")[:-3], _REPO_ROOT / "scripts" / name)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


_MAP = """# Concept Map

## The foundational spine

| Concept | Where | What it is | Deeper reference |
|---|---|---|---|
| `Shape<T>` | `base/core` | The root shape. | [Shapes](shapes.md) |

## The layers and their per-layer maps

| Layer | Builds on | Core concepts it contributes | Per-layer map |
|---|---|---|---|
| **base** | — | `Shape`. | [base/concept-map.md](../../base/concept-map.md) |
| **compute** | base | `Circle`. | [compute/concept-map.md](../../compute/concept-map.md) |
| **domain** | base, compute | nothing. | [domain/concept-map.md](../../domain/concept-map.md) |
| **engine** | domain | nothing. | [engine/concept-map.md](../../engine/concept-map.md) |
| **extern** | engine | nothing. | [extern/concept-map.md](../../extern/concept-map.md) |
| **studio** | engine | nothing. | [studio/concept-map.md](../../studio/concept-map.md) |

## 1. Round things

| Type | Declared as | Module (package) | Members |
|---|---|---|---|
| `Shape<T>` | interface | `base/core` (`org.fixture.core`) | none |
| `Circle` | `class implements Shape` | `compute/round` (`org.fixture.round`) | `radius()` |

### Gaps

- **`Circle` and `Shape` disagree** about something.
"""

_CONSULT = """# Consult Concept Map

## Shapes

- **Concept:** shapes.
- **Canonical types:** `Shape`
"""

_FILES = {
    "base/core/pom.xml": "<project><parent><artifactId>ar-parent</artifactId></parent>"
                         "<artifactId>ar-core</artifactId></project>",
    "base/core/src/main/java/org/fixture/core/Shape.java":
        "package org.fixture.core;\n\nimport java.util.function.Supplier;\n\n"
        "public interface Shape<T> extends Supplier<T> { }\n",
    "base/core/src/main/java/org/fixture/core/AbstractShape.java":
        "package org.fixture.core;\n\npublic abstract class AbstractShape<T> "
        "implements Shape<T> {\n    public static class Part { }\n}\n",
    "base/core/src/main/java/org/almostrealism/generated/GeneratedOperation1.java":
        "package org.almostrealism.generated;\npublic class GeneratedOperation1 { }\n",
    "base/core/src/main/java/org/almostrealism/generated/GeneratedOperation2.java":
        "package org.almostrealism.generated;\npublic class GeneratedOperation2 { }\n",
    "compute/round/pom.xml": "<project><parent><artifactId>ar-parent</artifactId></parent>"
                             "<artifactId>ar-round</artifactId><dependencies><dependency>"
                             "<artifactId>ar-core</artifactId></dependency></dependencies>"
                             "</project>",
    "compute/round/src/main/java/org/fixture/round/Circle.java":
        "package org.fixture.round;\n\nimport org.fixture.core.AbstractShape;\n\n"
        "public class Circle extends AbstractShape<Double> implements Comparable<Circle> {\n"
        "    public int compareTo(Circle c) { return 0; }\n}\n",
    "compute/round/README.md": "# round\n",
    "docs/internals/concept-map.md": _MAP,
    "docs/internals/consult-concept-map.md": _CONSULT,
    "base/concept-map.md": "# base\n\n## Spine\n\n| Concept | Role |\n|---|---|\n"
                           "| `Shape` | root |\n",
}


for _layer in ("compute", "domain", "engine", "extern", "studio"):
    _FILES[f"{_layer}/concept-map.md"] = f"# {_layer}\n"


class _Fixture(unittest.TestCase):
    """A fixture repository with two populated layers and the real schemas."""

    def setUp(self):
        self.root = tempfile.mkdtemp(prefix="concept-graph-test-")
        for rel, text in _FILES.items():
            self._write(rel, text)
        shutil.copytree(_REPO_ROOT / "docs" / "visualise" / "schema",
                        os.path.join(self.root, "docs", "visualise", "schema"))

    def tearDown(self):
        shutil.rmtree(self.root, ignore_errors=True)

    def _write(self, rel, text):
        path = os.path.join(self.root, rel)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "w") as handle:
            handle.write(text)

    def _export(self):
        return build_concept_graph(self.root, commit="abc1234",
                                   generated_at="2026-12-09T00:00:00Z")


class TestExport(_Fixture):

    def test_export_validates_against_the_schema(self):
        self.assertEqual(validate_envelope(self._export(), self.root), [])

    def test_generated_commit_is_filled(self):
        self.assertEqual(self._export()["generated"]["commit"], "abc1234")
        unknown = build_concept_graph(self.root)["generated"]["commit"]
        self.assertEqual(unknown, "unknown")

    def test_generated_classes_collapse_to_one_aggregate_node(self):
        nodes = self._export()["nodes"]
        aggregates = [n for n in nodes if n["kind"] == "aggregate"]
        self.assertEqual(len(aggregates), 1)
        self.assertEqual(aggregates[0]["attrs"]["count"], 2)
        self.assertIsNone(aggregates[0]["source"])
        self.assertFalse(any(".generated." in n["id"] for n in nodes
                             if n["kind"] != "aggregate"))

    def test_supertype_edges_resolve_through_imports_and_packages(self):
        edges = {(e["from"], e["to"], e["kind"]) for e in self._export()["edges"]}
        self.assertIn(("org.fixture.round.Circle", "org.fixture.core.AbstractShape",
                       "extends"), edges)
        self.assertIn(("org.fixture.core.AbstractShape", "org.fixture.core.Shape",
                       "implements"), edges)
        self.assertIn(("org.fixture.round.Circle", "org.fixture.core.Shape", "gap"),
                      edges)
        dropped = self._export()["payload"]["dropped_edges"]
        self.assertEqual(dropped, {"external": 1, "unresolved": 1})

    def test_groups_nodes_and_payload(self):
        envelope = self._export()
        groups = {g["id"]: g for g in envelope["groups"]}
        self.assertEqual([g["id"] for g in envelope["groups"] if g["kind"] == "layer"],
                         ["layer:base", "layer:compute", "layer:domain", "layer:engine",
                          "layer:extern", "layer:studio"])
        self.assertEqual(groups["package:compute/round/org.fixture.round"]["parent"],
                         "module:compute/round")
        nodes = {n["id"]: n for n in envelope["nodes"]}
        self.assertEqual(nodes["org.fixture.core.AbstractShape"]["kind"], "abstract")
        self.assertIn("org.fixture.core.AbstractShape.Part", nodes)
        self.assertEqual(nodes["org.fixture.round.Circle"]["source"],
                         {"path": "compute/round/src/main/java/org/fixture/round/Circle.java",
                          "line": 5})
        self.assertIn({"label": "compute/round README", "path": "compute/round/README.md"},
                      nodes["org.fixture.round.Circle"]["docs"])
        self.assertIn({"label": "base concept map", "path": "base/concept-map.md#spine"},
                      nodes["org.fixture.core.Shape"]["docs"])
        payload = envelope["payload"]
        self.assertEqual(payload["spine"][0]["id"], "org.fixture.core.Shape")
        self.assertEqual(payload["families"][0]["members"],
                         ["org.fixture.core.Shape", "org.fixture.round.Circle"])
        self.assertEqual(payload["families"][0]["gaps"][0]["anchor"],
                         "docs/internals/concept-map.md#gaps")
        self.assertEqual(payload["layers"][1], {"id": "layer:compute",
                                                "builds_on": ["layer:base"],
                                                "concepts": "`Circle`.",
                                                "map": "compute/concept-map.md"})
        self.assertGreater(nodes["org.fixture.round.Circle"]["position"][1],
                           nodes["org.fixture.core.Shape"]["position"][1])

    def test_concept_names_prefer_a_top_level_type_over_a_nested_one(self):
        self._write("base/core/src/main/java/org/fixture/core/Holder.java",
                    "package org.fixture.core;\n\npublic class Holder {\n"
                    "    public static class Circle { }\n}\n")
        gap = self._export()["payload"]["families"][0]["gaps"][0]
        self.assertEqual(gap["types"], ["org.fixture.round.Circle", "org.fixture.core.Shape"])

    def test_layer_map_links_only_the_type_the_map_names(self):
        self._write("base/core/src/main/java/org/fixture/core/Holder.java",
                    "package org.fixture.core;\n\npublic class Holder {\n"
                    "    public static class Shape { }\n}\n")
        self._write("compute/round/src/main/java/org/fixture/round/Shape.java",
                    "package org.fixture.round;\npublic class Shape { }\n")
        nodes = {n["id"]: n for n in self._export()["nodes"]}
        link = {"label": "base concept map", "path": "base/concept-map.md#spine"}
        self.assertIn(link, nodes["org.fixture.core.Shape"]["docs"])
        for other in ("org.fixture.core.Holder.Shape", "org.fixture.round.Shape"):
            self.assertEqual([d for d in nodes[other]["docs"]
                              if d["label"].endswith("concept map")], [], other)

    def test_a_stale_qualified_name_does_not_fall_back_to_a_simple_match(self):
        self._write("docs/internals/concept-map.md",
                    _MAP.replace("**`Circle` and `Shape` disagree**",
                                 "**`org.fixture.gone.Circle` and `Shape` disagree**"))
        gap = self._export()["payload"]["families"][0]["gaps"][0]
        self.assertEqual(gap["types"], ["org.fixture.core.Shape"])

    def test_a_concept_name_shared_by_two_top_level_types_resolves_to_nothing(self):
        self._write("base/core/src/main/java/org/fixture/core/Circle.java",
                    "package org.fixture.core;\npublic class Circle { }\n")
        gap = self._export()["payload"]["families"][0]["gaps"][0]
        self.assertEqual(gap["types"], ["org.fixture.core.Shape"])

    def test_module_dependencies_come_from_poms(self):
        self.assertEqual(module_dependencies(self.root, ["base/core", "compute/round"]),
                         {"compute/round": ["base/core"]})

    def test_two_exports_are_identical(self):
        self.assertEqual(json.dumps(self._export(), sort_keys=True),
                         json.dumps(self._export(), sort_keys=True))


class TestScripts(_Fixture):

    def _run(self, script, *args):
        out, err = io.StringIO(), io.StringIO()
        module = _script(script)
        with redirect_stdout(out), redirect_stderr(err):
            if script == "check-visualisation-data.py":
                status = module.check(self.root)
            else:
                status = module.main(list(args), root=self.root)
        return status, out.getvalue() + err.getvalue()

    def test_export_script_writes_the_default_path(self):
        status, output = self._run("export-concept-graph.py")
        self.assertEqual(status, 0, output)
        path = os.path.join(self.root, "docs", "visualise", "data", "concept-graph.json")
        with open(path) as handle:
            self.assertEqual(json.load(handle)["kind"], "concept-graph")

    def test_check_passes_on_a_consistent_tree_and_writes_nothing(self):
        status, output = self._run("check-visualisation-data.py")
        self.assertEqual(status, 0, output)
        self.assertFalse(os.path.exists(os.path.join(self.root, "docs", "visualise", "data")))

    def test_check_fails_once_a_concept_map_type_is_renamed(self):
        os.remove(os.path.join(self.root, "compute/round/src/main/java/org/fixture/round/"
                                          "Circle.java"))
        self._write("compute/round/src/main/java/org/fixture/round/Disc.java",
                    "package org.fixture.round;\npublic class Disc { }\n")
        status, output = self._run("check-visualisation-data.py")
        self.assertEqual(status, 1)
        self.assertIn("org.fixture.round.Circle", output)

    def test_check_fails_once_a_member_moves_package(self):
        self._write("docs/internals/concept-map.md",
                    _MAP.replace("(`org.fixture.round`)", "(`org.fixture.elsewhere`)"))
        status, output = self._run("check-visualisation-data.py")
        self.assertEqual(status, 1)
        self.assertIn("org.fixture.elsewhere.Circle", output)

    def test_check_reports_a_missing_map(self):
        os.remove(os.path.join(self.root, "docs/internals/concept-map.md"))
        self.assertEqual(self._run("check-visualisation-data.py")[0], 2)


class TestSchemaValidation(_Fixture):

    def test_wrong_marker_and_missing_fields_are_rejected(self):
        envelope = self._export()
        broken = copy.deepcopy(envelope)
        broken["schema"] = "something-else"
        del broken["nodes"][0]["position"]
        problems = validate_envelope(broken, self.root)
        self.assertTrue(any("$.schema" in p for p in problems), problems)
        self.assertTrue(any("missing 'position'" in p for p in problems), problems)

    def test_payload_shape_is_checked_for_the_concept_graph_kind(self):
        broken = self._export()
        broken["payload"]["families"][0]["number"] = "one"
        self.assertTrue(validate_envelope(broken, self.root))

    def test_position_must_be_a_number_triple(self):
        broken = self._export()
        broken["nodes"][0]["position"] = [1.0, 2.0]
        self.assertTrue(validate_envelope(broken, self.root))

    def test_a_missing_kind_schema_is_reported_not_skipped(self):
        os.remove(os.path.join(self.root, "docs", "visualise", "schema",
                               "concept-graph.schema.json"))
        problems = validate_envelope(self._export(), self.root)
        self.assertTrue(any("no schema for kind 'concept-graph'" in p for p in problems),
                        problems)

    def test_referential_faults_are_reported(self):
        broken = self._export()
        broken["edges"].append({"from": "nowhere", "to": broken["nodes"][0]["id"],
                                "kind": "extends"})
        broken["nodes"].append(dict(broken["nodes"][0]))
        problems = envelope_integrity(broken)
        self.assertTrue(any("unknown from nowhere" in p for p in problems), problems)
        self.assertTrue(any("duplicate node id" in p for p in problems), problems)

    def test_an_unsupported_keyword_is_refused(self):
        schema_path = os.path.join(self.root, "docs", "visualise", "schema", "odd.schema.json")
        with open(schema_path, "w") as handle:
            json.dump({"type": "object", "patternProperties": {}}, handle)
        with self.assertRaises(UnsupportedKeyword):
            validate({}, "odd.schema.json", self.root)


if __name__ == "__main__":
    unittest.main()
