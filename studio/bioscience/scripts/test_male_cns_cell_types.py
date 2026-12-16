"""Tests for the rate reference and the circuit cut of the cell-type matrix.

The rate step must be the ``RatePopulation`` update the Java tests run, the
control draw must be the one ``CellTypeRateModelTest`` makes, and the cut must
be the sub-block of the full aggregate. These tests need numpy, which
studio/bioscience/scripts/requirements.txt lists; the aggregate is fed a small
in-memory table, so pyarrow is not needed.

Run from the repository root with:

    python3 -m unittest discover -s studio/bioscience/scripts -p "test_*.py"
"""

import json
import math
import os
import sys
import tempfile
import unittest
from unittest import mock

import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import male_cns  # noqa: E402
import male_cns_cell_types  # noqa: E402

CONSTANTS = {"dt": 1e-3, "tau": 0.02, "r_max": 100.0, "gain": 0.5, "drive": 50.0, "steps": 200}


class _Column:
    """A column of ``_Table`` with the ``to_numpy`` the aggregate reads."""

    def __init__(self, values):
        self.values = np.asarray(values, dtype=np.int64)

    def to_numpy(self):
        return self.values


class _Table:
    """The slice of the pyarrow table interface that ``aggregate`` uses."""

    def __init__(self, pre, post, count):
        self.columns = {male_cns.WEIGHT_PRE: pre, male_cns.WEIGHT_POST: post, male_cns.WEIGHT_COUNT: count}
        self.num_rows = len(pre)

    def slice(self, start, length):
        return _Table(*(self.columns[name][start:start + length] for name in
                        (male_cns.WEIGHT_PRE, male_cns.WEIGHT_POST, male_cns.WEIGHT_COUNT)))

    def __getitem__(self, name):
        return _Column(self.columns[name])


class JavaRandomTest(unittest.TestCase):
    """The port draws what ``new java.util.Random(20261026L).nextInt(bound)`` draws."""

    def test_matches_java(self):
        random = male_cns_cell_types.JavaRandom(20261026)
        # Recorded from java.util.Random(20261026L); 1 << 30 takes the power-of-two path and
        # 1,500,000,000 exercises the rejection loop.
        bounds = [7, 16, 1000, 3, 1 << 30, 1_500_000_000, 97]
        self.assertEqual([0, 6, 389, 1, 918785025, 113334809, 91], [random.next_int(b) for b in bounds])

    def test_bound_must_be_positive(self):
        with self.assertRaises(ValueError):
            male_cns_cell_types.JavaRandom(1).next_int(0)


class RateStepTest(unittest.TestCase):
    """One step is exponential Euler on the saturating rectifier."""

    def test_step_matches_equation(self):
        weights = np.array([[0.0, 2.0], [-3.0, 0.0]])
        scale = np.array([0.5, 0.25])
        rates = np.array([10.0, 20.0])
        drive = np.array([1.0, 0.0])
        decay = math.exp(-CONSTANTS["dt"] / CONSTANTS["tau"])
        expected = []
        for i in range(2):
            x = CONSTANTS["gain"] * scale[i] * sum(weights[i, j] * rates[j] for j in range(2)) + drive[i]
            f = CONSTANTS["r_max"] * math.tanh(max(x, 0.0) / CONSTANTS["r_max"])
            expected.append(decay * rates[i] + (1.0 - decay) * f)
        actual = male_cns_cell_types.rate_step(weights, scale, rates, drive, CONSTANTS)
        np.testing.assert_allclose(expected, actual, rtol=0, atol=1e-12)

    def test_no_drive_stays_silent(self):
        weights = np.ones((3, 3))
        final, peak, trace = male_cns_cell_types.rate_run(weights, np.ones(3), [], 0, CONSTANTS)
        self.assertEqual(0.0, np.abs(final).max())
        self.assertEqual(0.0, np.abs(peak).max())
        self.assertEqual(CONSTANTS["steps"], len(trace))


class CutTest(unittest.TestCase):
    """Restriction gives the sub-block; dropping silent types changes no other rate."""

    def test_restricted_aggregate_is_sub_block(self):
        body_ids = np.array([1, 2, 3, 4, 5], dtype=np.int64)
        types = ["a", "b", "b", "c", "d"]
        transmitters = {1: "acetylcholine", 2: "gaba", 3: "acetylcholine", 4: "glutamate", 5: None}
        pre = [1, 2, 3, 4, 5, 1, 4, 2]
        post = [2, 3, 1, 5, 4, 4, 1, 5]
        count = [3, 4, 5, 6, 7, 8, 9, 2]
        table = _Table(pre, post, count)
        names, full, _, _, _ = male_cns_cell_types.aggregate(body_ids, types, transmitters, table)

        kept = {"a", "b", "d"}
        restricted = male_cns_cell_types.restrict_bodies(body_ids, types, types, types, kept)
        cut_names, cut, _, _, _ = male_cns_cell_types.aggregate(restricted[0], restricted[1], transmitters, table)
        index = [names.index(n) for n in cut_names]
        self.assertEqual(sorted(kept), cut_names)
        np.testing.assert_array_equal(full[np.ix_(index, index)], cut)

    def test_dropping_silent_types_is_exact(self):
        # Type 3 only receives inhibition, so its rate stays zero; type 4 is unreachable.
        weights = np.array([[0.0, 0.0, 0.0, 0.0, 9.0],
                            [4.0, 0.0, 0.0, 5.0, 0.0],
                            [0.0, 6.0, 0.0, 7.0, 0.0],
                            [-2.0, -1.0, 0.0, 0.0, 0.0],
                            [0.0, 0.0, 0.0, 0.0, 0.0]])
        scale = np.ones(5)
        full, peak, _ = male_cns_cell_types.rate_run(weights, scale, [0], 2, CONSTANTS)
        self.assertEqual(0.0, peak[3])
        self.assertEqual(0.0, peak[4])

        kept, exact = male_cns_cell_types.select_types([peak], np.zeros(5), [0, 2], 3)
        self.assertTrue(exact)
        self.assertEqual([0, 1, 2], kept)
        cut, _, _ = male_cns_cell_types.rate_run(weights[np.ix_(kept, kept)], scale[kept], [0], 2, CONSTANTS)
        np.testing.assert_array_equal(full[kept], cut)

    def test_fallback_keeps_required_and_best_scored(self):
        peak = np.array([1.0, 2.0, 3.0, 4.0, 5.0])
        scores = np.array([0.0, 9.0, 1.0, 8.0, 2.0])
        kept, exact = male_cns_cell_types.select_types([peak], scores, [0], 3)
        self.assertFalse(exact)
        self.assertEqual([0, 1, 3], kept)

    def test_fallback_never_keeps_an_inactive_type(self):
        # Types 1 and 2 are silent; 3, 4 and 5 are active but only 3 scores above zero.
        peak = np.array([1.0, 0.0, 0.0, 2.0, 3.0, 4.0])
        scores = np.array([0.0, 0.0, 0.0, 5.0, 0.0, 0.0])
        kept, exact = male_cns_cell_types.select_types([peak], scores, [0], 3)
        self.assertFalse(exact)
        self.assertEqual([0, 3, 4], kept)

        kept, exact = male_cns_cell_types.select_types([peak], np.zeros(6), [0], 3)
        self.assertFalse(exact)
        self.assertEqual([0, 3, 4], kept)

    def test_influence_follows_upstream_paths(self):
        # 0 -> 1 -> 2 (target); 3 -> 0 is three hops away; 4 is silent.
        coupling = np.zeros((5, 5))
        coupling[1, 0] = 1.0
        coupling[2, 1] = 2.0
        coupling[0, 3] = 1.0
        coupling[2, 4] = 5.0
        rates = np.array([1.0, 1.0, 1.0, 1.0, 0.0])
        scores = male_cns_cell_types.influence(coupling, rates, 2, 2)
        self.assertGreater(scores[1], 0.0)
        self.assertGreater(scores[0], 0.0)
        self.assertEqual(0.0, scores[3])
        self.assertEqual(0.0, scores[4])


class TextTensorsTest(unittest.TestCase):
    """The text layout of a committed circuit holds the same tensors as the safetensors file."""

    def test_round_trip(self):
        names = ["A", "B", "C"]
        matrix = np.array([[0, -3, 0], [12, 0, 4441], [0, 0, -1]], dtype=np.float32)
        sizes = np.array([3, 1, 2], dtype=np.int32)
        out = np.array([12116, 7, 0], dtype=np.int32)
        with tempfile.TemporaryDirectory() as directory:
            male_cns_cell_types.write_text_tensors(directory, names, matrix, sizes, out)
            with open(os.path.join(directory, male_cns_cell_types.WEIGHTS_TEXT_OUTPUT)) as source:
                lines = source.read().splitlines()
            self.assertEqual(["post\tpre\tweight", "0\t1\t-3", "1\t0\t12", "1\t2\t4441", "2\t2\t-1"], lines)
            tensors = male_cns_cell_types.read_text_tensors(directory)
        np.testing.assert_array_equal(matrix, tensors["weights"])
        np.testing.assert_array_equal(sizes, tensors["type_sizes"])
        np.testing.assert_array_equal(out, tensors["type_out_synapses"])

    def test_stale_binary_removed(self):
        # The loader prefers the binary, so one left by an earlier run would shadow the text layout.
        names = ["A", "B"]
        matrix = np.array([[0, 5], [-2, 0]], dtype=np.float32)
        sizes = np.array([1, 4], dtype=np.int32)
        out = np.array([3, 9], dtype=np.int32)
        with tempfile.TemporaryDirectory() as directory:
            stale = os.path.join(directory, male_cns_cell_types.WEIGHTS_OUTPUT)
            with open(stale, "w") as binary:
                binary.write("stale")
            kept = os.path.join(directory, "other.txt")
            with open(kept, "w") as other:
                other.write("kept")
            male_cns_cell_types.write_text_tensors(directory, names, matrix, sizes, out)
            self.assertFalse(os.path.exists(stale))
            self.assertTrue(os.path.exists(kept))
            tensors = male_cns_cell_types.read_text_tensors(directory)
        np.testing.assert_array_equal(matrix, tensors["weights"])

    def test_writes_without_binary(self):
        with tempfile.TemporaryDirectory() as directory:
            male_cns_cell_types.write_text_tensors(directory, ["A"], np.zeros((1, 1), dtype=np.float32),
                                                   np.array([2], dtype=np.int32), np.array([0], dtype=np.int32))
            self.assertFalse(os.path.exists(os.path.join(directory, male_cns_cell_types.WEIGHTS_OUTPUT)))
            tensors = male_cns_cell_types.read_text_tensors(directory)
        np.testing.assert_array_equal(np.zeros((1, 1), dtype=np.float32), tensors["weights"])
        np.testing.assert_array_equal([2], tensors["type_sizes"])

    def _replace_header(self, directory, filename, header):
        """Rewrites the first line of ``filename``; ``None`` removes it, keeping the data rows."""
        path = os.path.join(directory, filename)
        with open(path) as source:
            lines = source.read().splitlines()
        lines = lines[1:] if header is None else [header] + lines[1:]
        with open(path, "w") as out:
            out.write("".join(line + "\n" for line in lines))

    def _write_pair(self, directory):
        male_cns_cell_types.write_text_tensors(directory, ["A", "B"], np.array([[0, 5], [-2, 0]], dtype=np.float32),
                                               np.array([1, 4], dtype=np.int32), np.array([3, 9], dtype=np.int32))

    def test_missing_or_wrong_header_rejected(self):
        cases = [(male_cns_cell_types.COUNTS_OUTPUT, male_cns_cell_types.COUNTS_HEADER),
                 (male_cns_cell_types.WEIGHTS_TEXT_OUTPUT, male_cns_cell_types.WEIGHTS_TEXT_HEADER)]
        for filename, header in cases:
            fields = header.split("\t")
            for bad in [None, "\t".join(reversed(fields)), "\t".join(fields[:2]), header.upper(),
                        ",".join(fields), header + "\textra"]:
                with self.subTest(filename=filename, header=bad), tempfile.TemporaryDirectory() as directory:
                    self._write_pair(directory)
                    self._replace_header(directory, filename, bad)
                    with self.assertRaises(SystemExit) as raised:
                        male_cns_cell_types.read_text_tensors(directory)
                    self.assertIn(filename, str(raised.exception))

    def test_wrong_field_count_rejected(self):
        """A row with a missing or extra field is refused, as the Java reader refuses it."""
        cases = [(male_cns_cell_types.COUNTS_OUTPUT, ["B\t4", "B\t4\t9\textra", "B\t4\t9\t"]),
                 (male_cns_cell_types.WEIGHTS_TEXT_OUTPUT, ["1\t0", "1\t0\t-2\t7", "1\t0\t-2\t"])]
        for filename, bad_rows in cases:
            for bad in bad_rows:
                with self.subTest(filename=filename, row=bad), tempfile.TemporaryDirectory() as directory:
                    self._write_pair(directory)
                    path = os.path.join(directory, filename)
                    with open(path) as source:
                        lines = source.read().splitlines()
                    with open(path, "w") as out:
                        out.write("".join(line + "\n" for line in lines[:2] + [bad]))
                    with self.assertRaises(SystemExit) as raised:
                        male_cns_cell_types.read_text_tensors(directory)
                    self.assertIn("%s line 3 has" % filename, str(raised.exception))

    def test_empty_table_rejected(self):
        for filename in [male_cns_cell_types.COUNTS_OUTPUT, male_cns_cell_types.WEIGHTS_TEXT_OUTPUT]:
            with self.subTest(filename=filename), tempfile.TemporaryDirectory() as directory:
                self._write_pair(directory)
                open(os.path.join(directory, filename), "w").close()
                with self.assertRaises(SystemExit):
                    male_cns_cell_types.read_text_tensors(directory)

    def test_blank_lines_and_crlf_accepted(self):
        with tempfile.TemporaryDirectory() as directory:
            self._write_pair(directory)
            for filename in [male_cns_cell_types.COUNTS_OUTPUT, male_cns_cell_types.WEIGHTS_TEXT_OUTPUT]:
                path = os.path.join(directory, filename)
                with open(path) as source:
                    lines = source.read().splitlines()
                with open(path, "w", newline="") as out:
                    out.write("\r\n" + "".join(line + "\r\n" for line in lines) + "\n")
            tensors = male_cns_cell_types.read_text_tensors(directory)
        np.testing.assert_array_equal(np.array([[0, 5], [-2, 0]], dtype=np.float32), tensors["weights"])
        np.testing.assert_array_equal([1, 4], tensors["type_sizes"])
        np.testing.assert_array_equal([3, 9], tensors["type_out_synapses"])


class MatchedControlTest(unittest.TestCase):
    """Sensory, non-gustatory, within 20% of outgoing synapses, never repeated."""

    def test_rule(self):
        superclasses = ["cb_sensory", "cb_sensory", "cb_sensory", "cb_motor", "ol_sensory", "cb_sensory"]
        classes = ["gustatory", "gustatory", "mechanosensory", "", "visual", "gustatory"]
        out = [100, 100, 110, 100, 85, 100]
        control = male_cns_cell_types.matched_control([0, 1], superclasses, classes, out, seed=5)
        self.assertEqual(2, len(control))
        self.assertEqual(2, len(set(control)))
        self.assertTrue(set(control) <= {2, 4})

    def test_no_candidate_fails(self):
        with self.assertRaises(SystemExit):
            male_cns_cell_types.matched_control([0], ["cb_sensory"], ["gustatory"], [10])

    def test_experiment_drives_grns_and_their_control(self):
        # One candidate per GRN type: only type 4 + i is within 20% of GRN type i.
        names = ["LB3a", "LB3b", "LB3c", "LB3d", "ca", "cb", "cc", "cd", "MN9"]
        superclasses = ["cb_sensory"] * 8 + ["cb_motor"]
        classes = ["gustatory"] * 4 + ["mechanosensory"] * 4 + [""]
        out = [100, 200, 400, 800, 110, 210, 410, 810, 100]
        driven = male_cns_cell_types.experiment_driven(names, superclasses, classes, out)
        self.assertEqual({"baseline": [], "grn": ["LB3a", "LB3b", "LB3c", "LB3d"],
                          "control": ["ca", "cb", "cc", "cd"]}, driven)


class RateConstantsTest(unittest.TestCase):
    """The circuit cut accepts only a reference run with the current constants."""

    def test_current_constants_accepted(self):
        manifest = {"constants": json.loads(json.dumps(male_cns_cell_types.RATE_CONSTANTS))}
        male_cns_cell_types.require_rate_constants(manifest)

    def test_changed_constant_rejected(self):
        for key, value in (("dt", 2e-3), ("tau", 0.01), ("r_max", 50.0), ("gain", 0.5),
                           ("drive", 25.0), ("steps", 999)):
            constants = dict(male_cns_cell_types.RATE_CONSTANTS)
            constants[key] = value
            with self.subTest(key=key), self.assertRaises(SystemExit):
                male_cns_cell_types.require_rate_constants({"constants": constants})

    def test_missing_or_extra_constants_rejected(self):
        with self.assertRaises(SystemExit):
            male_cns_cell_types.require_rate_constants({})
        partial = dict(male_cns_cell_types.RATE_CONSTANTS)
        del partial["steps"]
        with self.assertRaises(SystemExit):
            male_cns_cell_types.require_rate_constants({"constants": partial})
        extra = dict(male_cns_cell_types.RATE_CONSTANTS, noise=0.1)
        with self.assertRaises(SystemExit):
            male_cns_cell_types.require_rate_constants({"constants": extra})


def _write_matrix_metadata(directory, names, annotation_rows, header=male_cns_cell_types.ANNOTATIONS_HEADER):
    """Writes ``cell-types.txt`` and ``cell-type-annotations.tsv`` with the given header and rows."""
    with open(os.path.join(directory, male_cns_cell_types.TYPES_OUTPUT), "w") as out:
        out.write("".join(name + "\n" for name in names))
    with open(os.path.join(directory, male_cns_cell_types.ANNOTATIONS_OUTPUT), "w") as out:
        if header is not None:
            out.write(header + "\n")
        out.write("".join(row + "\n" for row in annotation_rows))


class TypeMetadataTest(unittest.TestCase):
    """The annotations must give exactly one three-field row per type, in type order."""

    NAMES = ["A", "B", "C"]
    ROWS = ["A\tcb_sensory\tgustatory", "B\tcb_motor\t", "C\tol_sensory\tvisual"]

    def read(self, names, rows, header=male_cns_cell_types.ANNOTATIONS_HEADER):
        with tempfile.TemporaryDirectory() as directory:
            _write_matrix_metadata(directory, names, rows, header)
            return male_cns_cell_types.read_type_metadata(directory)

    def test_header_is_what_the_writers_emit(self):
        self.assertEqual("type\tsuperclass\tclass", male_cns_cell_types.ANNOTATIONS_HEADER)

    def test_leading_blank_line_accepted(self):
        names, superclasses, _ = self.read(self.NAMES, self.ROWS, "\n" + male_cns_cell_types.ANNOTATIONS_HEADER)
        self.assertEqual(self.NAMES, names)
        self.assertEqual(["cb_sensory", "cb_motor", "ol_sensory"], superclasses)

    def test_missing_or_wrong_header_rejected(self):
        """A file without the exact header must not lose its first row to the header slot."""
        for header in (None, "superclass\ttype\tclass", "type\tsuperclass", "Type\tSuperclass\tClass",
                       "type,superclass,class"):
            rows = self.ROWS if header is not None else [self.ROWS[0]] + self.ROWS
            with self.subTest(header=header), self.assertRaises(SystemExit) as raised:
                self.read(self.NAMES, rows, header)
            self.assertIn("header", str(raised.exception))

    def test_empty_annotations_rejected(self):
        with self.assertRaises(SystemExit) as raised:
            self.read(self.NAMES, [], None)
        self.assertIn("header", str(raised.exception))

    def test_reads_annotations(self):
        names, superclasses, classes = self.read(self.NAMES, self.ROWS)
        self.assertEqual(self.NAMES, names)
        self.assertEqual(["cb_sensory", "cb_motor", "ol_sensory"], superclasses)
        self.assertEqual(["gustatory", "", "visual"], classes)

    def test_short_annotations_rejected(self):
        with self.assertRaises(SystemExit) as raised:
            self.read(self.NAMES, self.ROWS[:2])
        self.assertIn("2 rows for the 3 types", str(raised.exception))

    def test_extra_annotations_rejected(self):
        with self.assertRaises(SystemExit):
            self.read(self.NAMES, self.ROWS + ["D\tcb_sensory\tgustatory"])

    def test_wrong_field_count_rejected(self):
        for row in ("B\tcb_motor", "B\tcb_motor\t\textra", "B"):
            rows = [self.ROWS[0], row, self.ROWS[2]]
            with self.subTest(row=row), self.assertRaises(SystemExit) as raised:
                self.read(self.NAMES, rows)
            self.assertIn("line 3", str(raised.exception))

    def test_out_of_order_annotations_rejected(self):
        with self.assertRaises(SystemExit):
            self.read(self.NAMES, [self.ROWS[1], self.ROWS[0], self.ROWS[2]])

    def test_duplicate_type_names_rejected(self):
        """A repeated name would collapse onto one index in the name mappings, so it is refused."""
        for names, repeated in ((["A", "B", "A"], "A"), (["A", "B", "B"], "B"), (["C", "B", "C"], "C")):
            rows = [name + "\tcb_sensory\tgustatory" for name in names]
            with self.subTest(names=names), self.assertRaises(SystemExit) as raised:
                self.read(names, rows)
            self.assertIn("type %r more than once" % repeated, str(raised.exception))


class MatrixInputsTest(unittest.TestCase):
    """The circuit cut accepts only a reference computed from every input file of this matrix."""

    def write_matrix(self, directory):
        _write_matrix_metadata(directory, TypeMetadataTest.NAMES, TypeMetadataTest.ROWS)
        with open(os.path.join(directory, male_cns_cell_types.WEIGHTS_OUTPUT), "w") as out:
            out.write("weights")

    def test_digests_cover_every_input(self):
        with tempfile.TemporaryDirectory() as directory:
            self.write_matrix(directory)
            digests = male_cns_cell_types.matrix_input_digests(directory)
            self.assertEqual({male_cns_cell_types.WEIGHTS_OUTPUT, male_cns_cell_types.TYPES_OUTPUT,
                              male_cns_cell_types.ANNOTATIONS_OUTPUT}, set(digests))
            self.assertEqual(male_cns.sha256(os.path.join(directory, male_cns_cell_types.WEIGHTS_OUTPUT)),
                             digests[male_cns_cell_types.WEIGHTS_OUTPUT])

    def test_same_matrix_accepted(self):
        with tempfile.TemporaryDirectory() as directory:
            self.write_matrix(directory)
            manifest = {"matrix_inputs": json.loads(json.dumps(male_cns_cell_types.matrix_input_digests(directory)))}
            male_cns_cell_types.require_matrix_inputs(manifest, directory)

    def test_changed_input_rejected(self):
        for name in male_cns_cell_types.MATRIX_INPUTS:
            with tempfile.TemporaryDirectory() as directory:
                self.write_matrix(directory)
                manifest = {"matrix_inputs": male_cns_cell_types.matrix_input_digests(directory)}
                with open(os.path.join(directory, name), "a") as out:
                    out.write("changed\n")
                with self.subTest(name=name), self.assertRaises(SystemExit):
                    male_cns_cell_types.require_matrix_inputs(manifest, directory)

    def test_weights_only_manifest_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            self.write_matrix(directory)
            weights = male_cns.sha256(os.path.join(directory, male_cns_cell_types.WEIGHTS_OUTPUT))
            with self.assertRaises(SystemExit):
                male_cns_cell_types.require_matrix_inputs({"matrix_sha256": weights}, directory)


class RateTensorsTest(unittest.TestCase):
    """The circuit cut accepts only the rate tensors its manifest describes."""

    NAMES = ["A", male_cns_cell_types.MN9, "B"]

    def reference(self):
        tensors = {}
        for i, run in enumerate(male_cns_cell_types.RATE_RUNS):
            tensors[run + "_final"] = np.array([0.0, 0.25 * i, 0.5])
            tensors[run + "_peak"] = np.array([0.0, 0.5 * i, 0.75])
        return tensors

    def manifest(self, reference):
        return {"mn9_final": {run: float(reference[run + "_final"][1]) for run in male_cns_cell_types.RATE_RUNS},
                "active_types": {run: int((reference[run + "_peak"] > 0.0).sum())
                                 for run in male_cns_cell_types.RATE_RUNS}}

    def test_matching_tensors_accepted(self):
        reference = self.reference()
        manifest = json.loads(json.dumps(self.manifest(reference)))
        male_cns_cell_types.require_rate_tensors(manifest, reference, self.NAMES)

    def test_changed_mn9_rate_rejected(self):
        for run in male_cns_cell_types.RATE_RUNS:
            reference = self.reference()
            manifest = self.manifest(reference)
            reference[run + "_final"] = reference[run + "_final"] + np.array([0.0, 1e-12, 0.0])
            with self.subTest(run=run), self.assertRaises(SystemExit) as raised:
                male_cns_cell_types.require_rate_tensors(manifest, reference, self.NAMES)
            self.assertIn("final MN9 rate", str(raised.exception))

    def test_changed_active_count_rejected(self):
        for run in male_cns_cell_types.RATE_RUNS:
            reference = self.reference()
            manifest = self.manifest(reference)
            reference[run + "_peak"] = np.array([1e-9, reference[run + "_peak"][1], 0.75])
            with self.subTest(run=run), self.assertRaises(SystemExit) as raised:
                male_cns_cell_types.require_rate_tensors(manifest, reference, self.NAMES)
            self.assertIn("active types", str(raised.exception))

    def test_missing_or_short_tensor_rejected(self):
        for run in male_cns_cell_types.RATE_RUNS:
            for kind in ("_final", "_peak"):
                reference = self.reference()
                manifest = self.manifest(reference)
                missing = dict(reference)
                del missing[run + kind]
                short = dict(reference)
                short[run + kind] = reference[run + kind][:2]
                for tensors in (missing, short):
                    with self.subTest(run=run, kind=kind), self.assertRaises(SystemExit):
                        male_cns_cell_types.require_rate_tensors(manifest, tensors, self.NAMES)

    def test_non_finite_rate_rejected(self):
        for run in male_cns_cell_types.RATE_RUNS:
            for kind in ("_final", "_peak"):
                for position in (0, 2):
                    for value in (float("nan"), float("inf"), float("-inf")):
                        reference = self.reference()
                        manifest = self.manifest(reference)
                        reference[run + kind] = reference[run + kind].copy()
                        reference[run + kind][position] = value
                        with self.subTest(run=run, kind=kind, position=position, value=value), \
                                self.assertRaises(SystemExit) as raised:
                            male_cns_cell_types.require_rate_tensors(manifest, reference, self.NAMES)
                        self.assertIn("not finite", str(raised.exception))
                        self.assertIn(self.NAMES[position], str(raised.exception))

    def test_largest_finite_rate_accepted(self):
        reference = self.reference()
        for run in male_cns_cell_types.RATE_RUNS:
            reference[run + "_final"] = np.array([np.finfo(np.float64).max, reference[run + "_final"][1], 0.5])
        male_cns_cell_types.require_rate_tensors(self.manifest(reference), reference, self.NAMES)

    def test_manifest_without_rates_rejected(self):
        with self.assertRaises(SystemExit):
            male_cns_cell_types.require_rate_tensors({}, self.reference(), self.NAMES)


def _recompute_rows(pairs, names, body_ids, body_types, transmitters, weights):
    """Recomputes spot checks row by row from a ``_Table``, as ``recompute`` does from pyarrow."""
    members = {}
    for body, name in zip(body_ids.tolist(), body_types):
        members.setdefault(name, set()).add(body)
    edges = list(zip(*(weights.columns[name] for name in
                       (male_cns.WEIGHT_PRE, male_cns.WEIGHT_POST, male_cns.WEIGHT_COUNT))))
    checks = []
    for post, pre, kind in pairs:
        value = sum(male_cns.transmitter_sign(transmitters.get(p)) * c for p, q, c in edges
                    if p in members[names[pre]] and q in members[names[post]])
        checks.append({"post": names[post], "pre": names[pre], "post_index": post,
                       "pre_index": pre, "kind": kind, "value": value})
    return checks


class PipelineTest(unittest.TestCase):
    """The conversion, ``rates`` and ``circuit`` modes run end to end on a small synthetic release.

    The release is held in memory: the readers that would open its feather files, and the
    pyarrow-based spot-check recomputation, are replaced, so these tests need only numpy.
    Each GRN type has exactly one control candidate, the GRNs excite ``INa`` which excites MN9,
    the controls excite ``INb`` which inhibits MN9 and ``Zsilent``, and ``Zsilent`` is never active.
    """

    BODIES = [(1, "LB3a", "cb_sensory", "gustatory"), (2, "LB3b", "cb_sensory", "gustatory"),
              (3, "LB3c", "cb_sensory", "gustatory"), (4, "LB3d", "cb_sensory", "gustatory"),
              (5, "ca", "cb_sensory", "mechanosensory"), (6, "cb", "cb_sensory", "mechanosensory"),
              (7, "cc", "cb_sensory", "mechanosensory"), (8, "cd", "cb_sensory", "mechanosensory"),
              (9, "INa", "cb_intrinsic", ""), (10, "INa", "cb_intrinsic", ""),
              (11, "INb", "cb_intrinsic", ""), (12, "MN9", "cb_motor", ""), (13, "Zsilent", "cb_intrinsic", "")]
    EDGES = [(1, 9, 100), (2, 9, 200), (3, 10, 400), (4, 10, 800),
             (5, 11, 110), (6, 11, 210), (7, 11, 410), (8, 11, 810),
             (9, 12, 30), (10, 12, 20), (11, 12, 30), (11, 13, 5)]
    TRANSMITTERS = {11: "gaba"}

    def run_pipeline(self, root, circuit_limit=male_cns_cell_types.CIRCUIT_LIMIT):
        """Converts, runs the reference and cuts the circuit; returns the three output directories."""
        table = _Table(*(list(column) for column in zip(*self.EDGES)))
        bodies = (np.array([b[0] for b in self.BODIES], dtype=np.int64), [b[1] for b in self.BODIES],
                  [b[2] for b in self.BODIES], [b[3] for b in self.BODIES])
        matrix, rates, circuit = (os.path.join(root, name) for name in ("matrix", "rates", "circuit"))
        patches = [mock.patch.object(male_cns, "source_checksums",
                                     return_value={name: "0" * 64 for name in male_cns.SOURCE_FILES}),
                   mock.patch.object(male_cns, "read_typed_bodies", return_value=bodies),
                   mock.patch.object(male_cns, "read_transmitters", return_value=dict(self.TRANSMITTERS)),
                   mock.patch.object(male_cns, "read_weights", return_value=table),
                   mock.patch.object(male_cns_cell_types, "recompute", side_effect=_recompute_rows),
                   mock.patch.object(male_cns_cell_types.choose_pairs, "__defaults__", (3, 2, 2)),
                   mock.patch.multiple(male_cns_cell_types, CIRCUIT_LARGEST_CHECKS=3, CIRCUIT_SAMPLED_CHECKS=2,
                                       CIRCUIT_ZERO_CHECKS=2, CIRCUIT_LIMIT=circuit_limit)]
        for patch in patches:
            patch.start()
            self.addCleanup(patch.stop)
        male_cns_cell_types.main(["--source", "release", "--output", matrix])
        male_cns_cell_types.main(["rates", "--matrix", matrix, "--output", rates])
        male_cns_cell_types.main(["circuit", "--source", "release", "--matrix", matrix,
                                  "--rates", rates, "--output", circuit])
        return matrix, rates, circuit

    def read_reference(self, circuit):
        """Reads the ``rate-reference.json`` that the ``circuit`` mode wrote into ``circuit``."""
        with open(os.path.join(circuit, male_cns_cell_types.RATE_REFERENCE_OUTPUT)) as source:
            return json.load(source)

    def test_rates_records_the_experiment(self):
        with tempfile.TemporaryDirectory() as root:
            matrix, rates, _ = self.run_pipeline(root)
            with open(os.path.join(rates, male_cns_cell_types.MANIFEST_OUTPUT)) as source:
                manifest = json.load(source)
            tensors = male_cns.read_safetensors(os.path.join(rates, male_cns_cell_types.RATES_OUTPUT))
            self.assertEqual(male_cns_cell_types.matrix_input_digests(matrix), manifest["matrix_inputs"])
        self.assertEqual({"baseline": [], "grn": ["LB3a", "LB3b", "LB3c", "LB3d"],
                          "control": ["ca", "cb", "cc", "cd"]}, manifest["driven"])
        self.assertEqual(male_cns_cell_types.RATE_CONSTANTS, manifest["constants"])
        self.assertEqual(0.0, manifest["mn9_final"]["baseline"])
        self.assertGreater(manifest["mn9_final"]["grn"], 1.0)
        self.assertEqual(0.0, manifest["mn9_final"]["control"])
        self.assertEqual({"baseline": 0, "grn": 6, "control": 5}, manifest["active_types"])
        self.assertEqual((male_cns_cell_types.RATE_CONSTANTS["steps"],), tensors["grn_mn9_trace"].shape)
        self.assertEqual(manifest["mn9_final"]["grn"], tensors["grn_mn9_trace"][-1])

    def test_circuit_records_every_matrix_input(self):
        """The circuit's reference names every input file of the matrix the rates were run on."""
        with tempfile.TemporaryDirectory() as root:
            matrix, rates, circuit = self.run_pipeline(root)
            reference = self.read_reference(circuit)
            with open(os.path.join(rates, male_cns_cell_types.MANIFEST_OUTPUT)) as source:
                manifest = json.load(source)
            digests = male_cns_cell_types.matrix_input_digests(matrix)
        self.assertEqual(digests, reference["full_matrix"]["matrix_inputs"])
        self.assertEqual(manifest["matrix_inputs"], reference["full_matrix"]["matrix_inputs"])
        self.assertEqual(set(male_cns_cell_types.MATRIX_INPUTS), set(reference["full_matrix"]["matrix_inputs"]))
        self.assertEqual(manifest["matrix_sha256"],
                         reference["full_matrix"]["matrix_inputs"][male_cns_cell_types.WEIGHTS_OUTPUT])

    def test_exact_cut_drops_only_the_silent_type(self):
        with tempfile.TemporaryDirectory() as root:
            _, rates, circuit = self.run_pipeline(root)
            reference = self.read_reference(circuit)
            full = male_cns.read_safetensors(os.path.join(rates, male_cns_cell_types.RATES_OUTPUT))
            names = male_cns_cell_types.read_type_metadata(circuit)[0]
            tensors = male_cns_cell_types.read_text_tensors(circuit)
            with open(os.path.join(circuit, "SHA256SUMS")) as sums:
                listed = [line.split("  ") for line in sums.read().splitlines()]
            for digest, name in listed:
                self.assertEqual(male_cns.sha256(os.path.join(circuit, name)), digest)
        expected = ["INa", "INb", "LB3a", "LB3b", "LB3c", "LB3d", "MN9", "ca", "cb", "cc", "cd"]
        self.assertEqual(expected, names)
        self.assertTrue(reference["cut"]["exact"])
        self.assertEqual(11, reference["cut"]["kept_types"])
        np.testing.assert_array_equal([2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1], tensors["type_sizes"])
        self.assertEqual(-30.0, tensors["weights"][names.index("MN9"), names.index("INb")])
        self.assertEqual(1500.0, tensors["weights"][names.index("INa")].sum())
        full_names = expected[:7] + ["Zsilent"] + expected[7:]
        kept = [full_names.index(n) for n in names]
        for run in ("grn", "control"):
            np.testing.assert_allclose(full[run + "_final"][kept], reference["final"][run], rtol=0, atol=1e-12)
            self.assertLess(reference["cut"]["deviation"][run]["max_abs"], 1e-12)
        self.assertGreater(reference["cut"]["margin"], 1.0)
        self.assertAlmostEqual(reference["cut"]["full_margin"], reference["cut"]["margin"], places=12)

    def test_inexact_cut_keeps_the_type_reaching_mn9(self):
        """With one free place, the excitatory GRN relay is kept over the inhibitory control relay."""
        with tempfile.TemporaryDirectory() as root:
            _, _, circuit = self.run_pipeline(root, circuit_limit=10)
            reference = self.read_reference(circuit)
            names = male_cns_cell_types.read_type_metadata(circuit)[0]
        self.assertFalse(reference["cut"]["exact"])
        self.assertEqual(["INa", "LB3a", "LB3b", "LB3c", "LB3d", "MN9", "ca", "cb", "cc", "cd"], names)
        self.assertLess(reference["cut"]["deviation"]["grn"]["max_abs"], 1e-12)
        self.assertGreater(reference["cut"]["margin"], 1.0)

    def test_circuit_rejects_a_reference_from_another_matrix(self):
        with tempfile.TemporaryDirectory() as root:
            matrix, rates, _ = self.run_pipeline(root)
            with open(os.path.join(matrix, male_cns_cell_types.TYPES_OUTPUT), "a") as out:
                out.write("\n")
            with self.assertRaises(SystemExit) as raised:
                male_cns_cell_types.main(["circuit", "--source", "release", "--matrix", matrix,
                                          "--rates", rates, "--output", os.path.join(root, "other")])
            self.assertIn("not computed from this matrix", str(raised.exception))
            self.assertFalse(os.path.exists(os.path.join(root, "other")))


if __name__ == "__main__":
    unittest.main()
