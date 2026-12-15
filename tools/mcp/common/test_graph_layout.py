"""Tests for the deterministic visualisation layout."""

import itertools
import json
import math
import os
import sys
import unittest

_DIR = os.path.dirname(os.path.abspath(__file__))
if _DIR not in sys.path:
    sys.path.insert(0, _DIR)

from graph_layout import DEPENDENCY_NUDGE, LAYER_HEIGHT, layout  # noqa: E402


def _graph(extra_nodes=()):
    """Two layers, three modules, four packages and a few dozen types."""
    groups = [
        {"id": "layer:base", "kind": "layer", "parent": None},
        {"id": "layer:compute", "kind": "layer", "parent": None},
        {"id": "module:base/a", "kind": "module", "parent": "layer:base"},
        {"id": "module:base/b", "kind": "module", "parent": "layer:base"},
        {"id": "module:compute/c", "kind": "module", "parent": "layer:compute"},
        {"id": "package:base/a/p1", "kind": "package", "parent": "module:base/a"},
        {"id": "package:base/a/p2", "kind": "package", "parent": "module:base/a"},
        {"id": "package:base/b/p3", "kind": "package", "parent": "module:base/b"},
        {"id": "package:compute/c/p4", "kind": "package", "parent": "module:compute/c"},
    ]
    nodes = []
    for package, count in (("package:base/a/p1", 40), ("package:base/a/p2", 5),
                           ("package:base/b/p3", 12), ("package:compute/c/p4", 300)):
        for i in range(count):
            nodes.append({"id": f"{package}.T{i:03d}", "group": package})
    nodes.extend(extra_nodes)
    return groups, nodes


class TestLayout(unittest.TestCase):

    def test_two_runs_are_byte_identical(self):
        groups, nodes = _graph()
        first = json.dumps(layout(groups, nodes), sort_keys=True)
        second = json.dumps(layout(groups, list(reversed(nodes))), sort_keys=True)
        self.assertEqual(first, second)

    def test_adding_an_unrelated_node_keeps_existing_positions(self):
        groups, nodes = _graph()
        before = layout(groups, nodes)
        after = layout(groups, nodes + [{"id": "package:base/a/p2.Z999",
                                         "group": "package:base/a/p2"}])
        for node_id, position in before.items():
            self.assertEqual(after[node_id], position, node_id)

    def test_adding_a_type_to_a_package_moves_only_later_types(self):
        groups, nodes = _graph()
        before = layout(groups, nodes)
        after = layout(groups, nodes + [{"id": "package:base/a/p1.T020a",
                                         "group": "package:base/a/p1"}])
        for i in range(21):
            node_id = f"package:base/a/p1.T{i:03d}"
            self.assertEqual(after[node_id], before[node_id], node_id)
        self.assertNotEqual(after["package:base/a/p1.T021"],
                            before["package:base/a/p1.T021"])

    def test_layers_occupy_disjoint_y_bands(self):
        groups, nodes = _graph()
        positions = layout(groups, nodes)
        base = [p[1] for k, p in positions.items() if k.startswith("package:base")]
        compute = [p[1] for k, p in positions.items() if k.startswith("package:compute")]
        self.assertLess(max(base), min(compute))
        self.assertLess(max(abs(y) for y in base), LAYER_HEIGHT / 2)
        self.assertLess(max(abs(y - LAYER_HEIGHT) for y in compute), LAYER_HEIGHT / 2)

    def test_no_two_nodes_in_a_package_coincide(self):
        groups, nodes = _graph()
        positions = layout(groups, nodes)
        by_package = {}
        for node in nodes:
            by_package.setdefault(node["group"], []).append(positions[node["id"]])
        for package, points in by_package.items():
            closest = min(math.dist(a, b) for a, b in itertools.combinations(points, 2))
            self.assertGreater(closest, 0.1, package)

    def test_dependency_moves_a_module_by_a_fixed_offset(self):
        groups, nodes = _graph()
        plain = layout(groups, nodes)
        nudged = layout(groups, nodes, {"module:base/a": ["module:base/b"]})
        node_id = "package:base/a/p1.T000"
        self.assertAlmostEqual(math.dist(plain[node_id], nudged[node_id]),
                               DEPENDENCY_NUDGE, places=3)
        self.assertEqual(plain["package:base/b/p3.T000"], nudged["package:base/b/p3.T000"])

    def test_every_node_is_placed_even_without_a_module(self):
        groups = [{"id": "loose", "kind": "stage", "parent": None}]
        positions = layout(groups, [{"id": "a", "group": "loose"},
                                    {"id": "b", "group": "loose"}])
        self.assertEqual(sorted(positions), ["a", "b"])
        self.assertNotEqual(positions["a"], positions["b"])


if __name__ == "__main__":
    unittest.main()
