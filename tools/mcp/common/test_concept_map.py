"""Tests for the curated concept map: parsing, retrieval, and the upkeep
check that flags entries naming a type the source tree no longer declares."""

import os
import sys
import unittest
from pathlib import Path

_DIR = os.path.dirname(os.path.abspath(__file__))
if _DIR not in sys.path:
    sys.path.insert(0, _DIR)

from concept_map import (  # noqa: E402
    AlignmentMap, ConceptMap, backticked_types, heading_anchor, parse_layer_map,
)

# The repository root, resolved from this file so it is correct whatever
# sys.path entry (including an unresolved ``..`` one) imported the modules.
_REPO_ROOT = Path(__file__).resolve().parents[3]

# A small map in the real document's format, including a "## Format" section
# whose bold labels describe the fields rather than populate them, and a
# non-entry heading, so the parser's "an entry has >= 1 canonical type" rule is
# exercised directly.
_SAMPLE = """# Consult Concept Map

Intro prose.

## Format

- **Concept:** a plain statement of the idea.
- **Canonical types:** the interface and its implementations, in backticks.

---

## IndexSequence

- **Concept:** a finite sequence of the integer index values an index can take.
- **Module:** `base/code` (ar-code).
- **Canonical types:** `IndexSequence`, `ArithmeticIndexSequence`, `ArrayIndexSequence`
- **Extension points:** implement `IndexSequence` for a new sequence shape.
- **Near-duplicates and anti-patterns:** do not write a new `Set<Integer>`.
- **Keywords:** integer membership; index options; set of integers

## Cell

- **Concept:** a node that receives and transmits data in the graph.
- **Module:** `domain/graph` (ar-graph).
- **Canonical types:** `Cell`, `Receptor`, `Transmitter`
- **Extension points:** implement `Cell`.
- **Near-duplicates and anti-patterns:** do not build a parallel node type.
- **Keywords:** cell; computation graph node; push-based data flow
"""


class TestParsing(unittest.TestCase):

    def setUp(self):
        self.map = ConceptMap.parse(_SAMPLE)

    def test_only_sections_with_canonical_types_are_entries(self):
        # "## Format" and the title are not entries; the two concepts are.
        self.assertEqual([e.name for e in self.map.entries],
                         ["IndexSequence", "Cell"])

    def test_fields_and_types_are_parsed(self):
        entry = self.map.entries[0]
        self.assertEqual(entry.canonical_types,
                         ["IndexSequence", "ArithmeticIndexSequence",
                          "ArrayIndexSequence"])
        self.assertEqual(entry.keywords,
                         ["integer membership", "index options",
                          "set of integers"])
        self.assertIn("finite sequence", entry.statement)
        self.assertIn("ar-code", entry.module)

    def test_line_range_covers_the_entry(self):
        entry = self.map.entries[0]
        self.assertGreater(entry.end, entry.start)
        lines = _SAMPLE.split("\n")
        self.assertEqual(lines[entry.start - 1].strip(), "## IndexSequence")

    def test_render_names_concept_types_and_extension(self):
        text = self.map.entries[0].render()
        self.assertIn("Concept: IndexSequence", text)
        self.assertIn("Canonical types: IndexSequence", text)
        self.assertIn("Extension points:", text)


class TestMatching(unittest.TestCase):

    def setUp(self):
        self.map = ConceptMap.parse(_SAMPLE)

    def test_integer_membership_matches_index_sequence_first(self):
        top = self.map.match("integer membership for index options")
        self.assertTrue(top)
        self.assertEqual(top[0].name, "IndexSequence")

    def test_a_touched_type_name_matches_its_concept(self):
        # The file being touched reaches the matcher as a token; the canonical
        # type it declares selects the concept.
        top = self.map.match("editing Transmitter.java")
        self.assertEqual(top[0].name, "Cell")

    def test_an_unrelated_query_matches_nothing(self):
        self.assertEqual(self.map.match("quarterly revenue forecast"), [])

    def test_incidental_word_overlap_alone_does_not_surface_an_entry(self):
        # "node" appears in the Cell statement, but with no keyword phrase,
        # concept name or canonical type matched it must not surface the entry.
        self.assertEqual(self.map.match("a node in the deployment pipeline"), [])

    def test_keyword_fragment_inside_a_word_does_not_surface_an_entry(self):
        # The "cell" keyword is a substring of "cancellation" and "excellent",
        # but a keyword must match on word boundaries, not as an incidental
        # fragment, so neither query surfaces the Cell entry.
        self.assertEqual(self.map.match("how is job cancellation handled"), [])
        self.assertEqual(self.map.match("the excellent new feature"), [])

    def test_keyword_as_a_whole_word_surfaces_its_entry(self):
        # The same "cell" keyword, standing as its own word, qualifies the entry.
        top = self.map.match("what is a cell")
        self.assertTrue(top)
        self.assertEqual(top[0].name, "Cell")


class TestUndeclaredTypes(unittest.TestCase):

    def setUp(self):
        self.map = ConceptMap.parse(_SAMPLE)

    def test_a_missing_type_flags_its_entry(self):
        present = {"IndexSequence", "ArithmeticIndexSequence",
                   "ArrayIndexSequence", "Cell", "Receptor"}  # Transmitter gone
        flagged = self.map.undeclared_types(lambda name: name in present)
        self.assertEqual([(e.name, missing) for e, missing in flagged],
                         [("Cell", ["Transmitter"])])

    def test_no_entry_is_flagged_when_every_type_exists(self):
        self.assertEqual(self.map.undeclared_types(lambda name: True), [])


class TestRealMap(unittest.TestCase):
    """The shipped map parses, covers the core concepts, and names only types
    that exist — the guarantee scripts/check-concept-map.py enforces."""

    def setUp(self):
        self.map = ConceptMap.load()
        self.assertIsNotNone(self.map, "docs/internals/consult-concept-map.md "
                             "must be present and loadable")

    def test_core_concepts_are_present(self):
        names = {e.name for e in self.map.entries}
        for concept in ("Producer", "Evaluable", "CollectionProducer",
                        "PackedCollection", "TraversalPolicy", "Expression",
                        "Index", "IndexSequence", "Scope", "Cell", "Block",
                        "Model", "Receptor", "MemoryProvider"):
            self.assertIn(concept, names)
        self.assertTrue(any("Submittable" in n and "Semaphore" in n
                            for n in names))

    def test_every_canonical_type_is_declared_in_the_source_tree(self):
        from snapshot_index import SnapshotIndex, build

        index = SnapshotIndex(build(str(_REPO_ROOT)))
        flagged = self.map.undeclared_types(index.declares_type)
        self.assertEqual(
            flagged, [],
            "concept-map entries name types absent from the source tree: "
            + "; ".join(f"{e.name}: {missing}" for e, missing in flagged))

    def test_integer_membership_matches_index_sequence_first(self):
        top = self.map.match("integer membership for index options")
        self.assertTrue(top)
        self.assertEqual(top[0].name, "IndexSequence")


_ALIGNMENT = """# Concept Map

# Part I — Layered concept overview

## The foundational spine

| Concept | Where | What it is | Deeper reference |
|---|---|---|---|
| `Producer<T>` | `base/relation` | A described computation. | [Producer Pattern](producer-evaluable-pattern.md) |
| `Expression<T>`, `Scope<T>` | `base/code` | The expression tree. | [Expressions](expression-evaluation.md) |

## The layers and their per-layer maps

| Layer | Builds on | Core concepts it contributes | Per-layer map |
|---|---|---|---|
| **base** | — | `Producer`. | [base/concept-map.md](../../base/concept-map.md) |
| **compute** | base | `PackedCollection`. | [compute/concept-map.md](../../compute/concept-map.md) |

# Part II — Type-alignment families and known gaps

## 1. Spatial functions

| Type | Declared as | Module (package) | Members |
|---|---|---|---|
| `Differentiable<T>` | interface | `compute/algebra` (`org.almostrealism.algebra`) | none |
| `Curve<T>` | `extends Gradient<T>, Node` | `compute/geometry` (`org.almostrealism.geometry`) | `getValueAt` |

### Gaps

- **`Differentiable` is a marker with no members** — any operation lives on
  `Gradient`/`Curve` instead.
- **`Volume.intersect` is host-valued.**

## 2. Empty family

Prose only.
"""

_LAYER = """# base — Concept Map

## The spine: describe, then execute

| Concept | Module (package) | Role |
|---|---|---|
| `Producer<T>` | `relation` | recipe |
| automatic differentiation | none | prose |
"""


class TestAlignmentMap(unittest.TestCase):
    """Parsing ``docs/internals/concept-map.md``: spine, layers, families, gaps."""

    def setUp(self):
        self.map = AlignmentMap.parse(_ALIGNMENT, "docs/internals/concept-map.md")

    def test_spine_rows(self):
        self.assertEqual([e.types for e in self.map.spine],
                         [["Producer"], ["Expression", "Scope"]])
        first = self.map.spine[0]
        self.assertEqual(first.where, "base/relation")
        self.assertEqual(first.what, "A described computation.")
        self.assertEqual(first.ref, "docs/internals/producer-evaluable-pattern.md")

    def test_layer_table(self):
        self.assertEqual([(l.layer, l.builds_on, l.per_layer_map_path)
                          for l in self.map.layers],
                         [("base", [], "base/concept-map.md"),
                          ("compute", ["base"], "compute/concept-map.md")])

    def test_family_members_carry_their_packages(self):
        family = self.map.families[0]
        self.assertEqual((family.number, family.name, family.anchor),
                         (1, "Spatial functions", "concept-map.md#1-spatial-functions"))
        self.assertEqual([m.qualified for m in family.members],
                         ["org.almostrealism.algebra.Differentiable",
                          "org.almostrealism.geometry.Curve"])
        self.assertEqual(family.members[1].module, "compute/geometry")

    def test_gaps_carry_text_types_and_anchor(self):
        gaps = self.map.families[0].gaps
        self.assertEqual(len(gaps), 2)
        self.assertIn("any operation lives on `Gradient`/`Curve` instead.", gaps[0].text)
        self.assertEqual(gaps[0].types, ["Differentiable", "Gradient", "Curve"])
        self.assertEqual(gaps[0].anchor, "concept-map.md#gaps")
        self.assertEqual(gaps[1].types, ["Volume"])

    def test_a_family_without_a_member_table_is_reported(self):
        self.assertEqual(len(self.map.families), 2)
        self.assertEqual(len(self.map.problems), 1)
        self.assertIn("family 2", self.map.problems[0])

    def test_unresolved_names_spine_types_and_moved_members(self):
        declared = {"Producer", "Expression"}
        qualified = {"org.almostrealism.algebra.Differentiable"}
        missing = self.map.unresolved(declared.__contains__, qualified.__contains__)
        self.assertEqual([name for _, name in missing],
                         ["Scope", "org.almostrealism.geometry.Curve"])

    def test_layer_map_types_and_anchors(self):
        entries = parse_layer_map(_LAYER, "base/concept-map.md")
        self.assertEqual([(e.type, e.anchor) for e in entries],
                         [("Producer", "base/concept-map.md#the-spine-describe-then-execute")])

    def test_helpers(self):
        self.assertEqual(heading_anchor("5. Neural dynamics: populations"),
                         "5-neural-dynamics-populations")
        self.assertEqual(backticked_types("`Mesh.neighbors` and `org.x.Atom` and `tick()`"),
                         ["Mesh", "org.x.Atom"])


class TestRealAlignmentMap(unittest.TestCase):
    """The checked-in orientation map parses into every family it declares."""

    def test_real_map_parses(self):
        parsed = AlignmentMap.load(str(_REPO_ROOT))
        self.assertIsNotNone(parsed)
        self.assertEqual(parsed.problems, [])
        self.assertGreaterEqual(len(parsed.spine), 5)
        self.assertEqual([l.layer for l in parsed.layers],
                         ["base", "compute", "domain", "engine", "extern", "studio"])
        self.assertGreaterEqual(len(parsed.families), 10)
        for family in parsed.families:
            self.assertTrue(family.members, family.name)
            self.assertTrue(all(m.package for m in family.members), family.name)
        self.assertEqual(sorted(parsed.layer_maps), sorted(l.layer for l in parsed.layers))



if __name__ == "__main__":
    unittest.main()
