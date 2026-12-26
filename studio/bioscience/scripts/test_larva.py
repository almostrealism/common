"""Tests for reading the larval connectome of Winding et al. (2023).

The reader is checked on the hand-made source fixture committed under
``src/test/resources/connectome/larva-source`` (no data of the real dataset is
committed), on malformed variants of it, each of which must be rejected with a
message naming the problem, and through the conversion that writes the
committed ``larva-fixture`` the Java tests load. These tests need numpy, which
studio/bioscience/scripts/requirements.txt lists.

Run from the repository root with:

    python3 -m unittest discover -s studio/bioscience/scripts -p "test_*.py"
"""

import json
import os
import shutil
import sys
import tempfile
import unittest

import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import connectome_csr  # noqa: E402
import larva  # noqa: E402

_RESOURCES = os.path.join(os.path.dirname(os.path.abspath(__file__)), os.pardir,
                          "src", "test", "resources", "connectome")
SOURCE = os.path.normpath(os.path.join(_RESOURCES, "larva-source"))
FIXTURE = os.path.normpath(os.path.join(_RESOURCES, "larva-fixture"))
FIXTURE_IDS = [7101, 7202, 7303, 7404, 7505, 7606, 7707, 7808, 7909, 8010]


def write(directory, name, text):
    """Writes a text file into a directory and returns its path."""
    path = os.path.join(directory, name)
    with open(path, "w") as out:
        out.write(text)
    return path


class MatrixTest(unittest.TestCase):
    """The matrix is read in its column order, row = presynaptic, with every non-zero cell an edge."""

    def test_fixture(self):
        matrix = larva.read_matrix(os.path.join(SOURCE, larva.MATRIX_FILE))
        self.assertEqual(FIXTURE_IDS, matrix.body_ids.tolist())
        pre, post, count = matrix.edges()
        self.assertEqual(17, len(pre))
        self.assertEqual(64, int(count.sum()))
        edges = {(int(a), int(b)): int(c) for a, b, c in zip(pre, post, count)}
        self.assertEqual(5, edges[(0, 1)])
        self.assertEqual(1, edges[(4, 4)])
        self.assertEqual(1, edges[(8, 0)])
        self.assertNotIn((1, 0), edges)

    def test_rows_in_another_order(self):
        with tempfile.TemporaryDirectory() as directory:
            path = write(directory, "m.csv", "label,30,10,20\n10,0,0,2\n20,4,0,0\n30,0,1,0\n")
            pre, post, count = larva.read_matrix(path).edges()
        # Index order is the column order: 30 -> 0, 10 -> 1, 20 -> 2.
        self.assertEqual({(1, 2, 2), (2, 0, 4), (0, 1, 1)},
                         set(zip(pre.tolist(), post.tolist(), count.tolist())))

    def test_integral_values_written_as_decimals(self):
        with tempfile.TemporaryDirectory() as directory:
            path = write(directory, "m.csv", ",1,2\n1,0,3.0\n2,1.0,0\n")
            self.assertEqual([[0, 3], [1, 0]], larva.read_matrix(path).counts.tolist())

    def test_edges_by_body_reads_row_and_column(self):
        matrix = larva.read_matrix(os.path.join(SOURCE, larva.MATRIX_FILE))
        pre, post, count = matrix.edges_by_body(7505)
        edges = sorted(zip(pre.tolist(), post.tolist(), count.tolist()))
        self.assertEqual([(7202, 7505, 2), (7505, 7404, 3), (7505, 7505, 1), (7505, 7808, 9)], edges)


class MalformedMatrixTest(unittest.TestCase):
    """A malformed matrix is rejected with a message naming the line and the problem."""

    def assertRejected(self, text, *fragments):
        with tempfile.TemporaryDirectory() as directory:
            path = write(directory, "m.csv", text)
            with self.assertRaises(ValueError) as caught:
                larva.read_matrix(path)
        for fragment in fragments:
            self.assertIn(fragment, str(caught.exception))

    def test_empty(self):
        self.assertRejected("", "first line")

    def test_header_without_neurons(self):
        self.assertRejected("label\n", "first line")

    def test_id_not_an_integer(self):
        self.assertRejected(",1,x\n1,0,0\n", "line 1, column 3", "not an integer")

    def test_id_not_positive(self):
        self.assertRejected(",1,-4\n1,0,0\n-4,0,0\n", "not positive")

    def test_duplicate_column(self):
        self.assertRejected(",1,2,1\n1,0,0,0\n2,0,0,0\n", "skeleton id 1 labels columns 2 and 4")

    def test_row_too_short(self):
        self.assertRejected(",1,2\n1,0\n2,0,0\n", "line 2", "2 fields, expected 3")

    def test_row_too_long(self):
        self.assertRejected(",1,2\n1,0,0\n2,0,0,0\n", "line 3", "4 fields, expected 3")

    def test_row_not_in_header(self):
        self.assertRejected(",1,2\n1,0,0\n3,0,0\n", "line 3", "3 is not a column")

    def test_duplicate_row(self):
        self.assertRejected(",1,2\n1,0,0\n1,0,0\n", "line 3", "already labels line 2")

    def test_missing_row(self):
        self.assertRejected(",1,2,3\n1,0,0,0\n3,0,0,0\n", "1 of the 3 header neurons have no row", "[2]")

    def test_negative_count(self):
        self.assertRejected(",1,2\n1,0,-1\n2,0,0\n", "line 2, column 3", "non-negative integer")

    def test_fractional_count(self):
        self.assertRejected(",1,2\n1,0,0\n2,0.5,0\n", "line 3, column 2", "non-negative integer")

    def test_count_not_a_number(self):
        self.assertRejected(",1,2\n1,0,\n2,0,0\n", "line 2, column 3", "not a number")

    def test_count_not_finite(self):
        self.assertRejected(",1,2\n1,0,inf\n2,0,0\n", "line 2, column 3", "non-negative integer")


class AnnotationsTest(unittest.TestCase):
    """The optional annotation table is validated against the matrix's neurons."""

    HEADER = "\t".join(larva.ANNOTATION_COLUMNS) + "\n"

    def read(self, text, body_ids=(10, 20, 30)):
        with tempfile.TemporaryDirectory() as directory:
            return larva.read_annotations(write(directory, "a.tsv", text), np.array(body_ids))

    def assertRejected(self, text, *fragments):
        with self.assertRaises(ValueError) as caught:
            self.read(text)
        for fragment in fragments:
            self.assertIn(fragment, str(caught.exception))

    def test_unlisted_neurons_are_empty(self):
        annotations = self.read(self.HEADER + "20\tT\tS\tC\tgaba\tR\n")
        self.assertEqual([("", "", "", "", ""), ("T", "S", "C", "gaba", "R"), ("", "", "", "", "")],
                         annotations)

    def test_wrong_header(self):
        self.assertRejected("id\ttype\n10\tA\n", "the header is")

    def test_wrong_field_count(self):
        self.assertRejected(self.HEADER + "10\tT\tgaba\n", "line 2", "3 fields, expected 6")

    def test_unknown_neuron(self):
        self.assertRejected(self.HEADER + "40\tT\t\t\t\tL\n", "line 2", "40 is not a neuron")

    def test_duplicate_neuron(self):
        self.assertRejected(self.HEADER + "10\tT\t\t\t\tL\n10\tU\t\t\t\tR\n", "line 3", "line 2")

    def test_bad_side(self):
        self.assertRejected(self.HEADER + "10\tT\t\t\t\tleft\n", "line 2", "side 'left'")


class ConversionTest(unittest.TestCase):
    """The conversion of the source fixture is the committed larva-fixture, and validates."""

    DATA_FILES = (connectome_csr.TEXT_TENSORS_OUTPUT, connectome_csr.NEURONS_OUTPUT,
                  connectome_csr.METADATA_OUTPUT, connectome_csr.SPOT_CHECKS_OUTPUT)

    def committed_sums(self):
        with open(os.path.join(FIXTURE, "SHA256SUMS")) as listing:
            return {name: digest for digest, name in (line.split() for line in listing if line.strip())}

    def test_reproduces_committed_fixture(self):
        with tempfile.TemporaryDirectory() as output:
            connectome_csr.main(["--dataset", "larva", "--source", SOURCE, "--output", output, "--text"])
            committed = self.committed_sums()
            for name in self.DATA_FILES:
                self.assertEqual(committed[name], connectome_csr.male_cns.sha256(os.path.join(output, name)), name)

    def test_text_layout_holds_the_safetensors_tensors(self):
        with tempfile.TemporaryDirectory() as root:
            text, binary = os.path.join(root, "text"), os.path.join(root, "binary")
            connectome_csr.main(["--dataset", "larva", "--source", SOURCE, "--output", text, "--text"])
            connectome_csr.main(["--dataset", "larva", "--source", SOURCE, "--output", binary])
            self.assertFalse(os.path.exists(os.path.join(text, connectome_csr.TENSORS_OUTPUT)))
            with open(os.path.join(text, connectome_csr.TEXT_TENSORS_OUTPUT)) as source:
                written = json.load(source)
            stored = connectome_csr.male_cns.read_safetensors(os.path.join(binary, connectome_csr.TENSORS_OUTPUT))
        self.assertEqual(["row_offsets", "presynaptic", "weights", "signs"], list(written))
        for name, values in written.items():
            self.assertEqual(stored[name].tolist(), values, name)

    def test_text_layout_refuses_a_value_it_cannot_hold_exactly(self):
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, connectome_csr.TEXT_TENSORS_OUTPUT)
            with self.assertRaises(SystemExit):
                connectome_csr.write_text_tensors(path, [("weights", [1, -connectome_csr.male_cns.FP32_EXACT_LIMIT])])

    def test_signs_and_annotations(self):
        dataset = connectome_csr.read_larva(SOURCE)
        self.assertEqual(FIXTURE_IDS, dataset.body_ids.tolist())
        self.assertEqual([1, -1, 1, 1, -1, 1, 1, 1, 1, 1], dataset.signs.tolist())
        self.assertEqual(("local-B", "interneuron", "LN", "gaba", "L"), dataset.annotations[1])
        self.assertEqual(("", "", "", "", ""), dataset.annotations[9])
        self.assertEqual([larva.MATRIX_FILE, larva.ANNOTATIONS_FILE], dataset.sources)

    def test_without_annotations_every_neuron_is_excitatory(self):
        with tempfile.TemporaryDirectory() as source:
            shutil.copy(os.path.join(SOURCE, larva.MATRIX_FILE), source)
            dataset = connectome_csr.read_larva(source)
            with tempfile.TemporaryDirectory() as output:
                metadata = connectome_csr.convert(dataset, os.path.join(output, "csr"), 1, {}, "test")
        self.assertEqual([1] * 10, dataset.signs.tolist())
        self.assertEqual(0, metadata["inhibitory_edges"])
        self.assertIn("no %s" % larva.ANNOTATIONS_FILE, metadata["sign"])

    def test_malformed_source_exits_with_the_problem(self):
        with tempfile.TemporaryDirectory() as source:
            write(source, larva.MATRIX_FILE, ",1,2\n1,0,0\n1,0,0\n")
            with self.assertRaises(SystemExit) as caught:
                connectome_csr.read_larva(source)
        self.assertIn("already labels line 2", str(caught.exception))

    def test_other_matrix_file(self):
        with tempfile.TemporaryDirectory() as source:
            write(source, "ad_connectivity_matrix.csv", ",5,6\n5,0,2\n6,0,0\n")
            dataset = connectome_csr.read_larva(source, "ad_connectivity_matrix.csv")
        self.assertEqual([5, 6], dataset.body_ids.tolist())
        self.assertEqual([(0, 1, 2)], list(zip(dataset.pre.tolist(), dataset.post.tolist(), dataset.count.tolist())))


if __name__ == "__main__":
    unittest.main()
