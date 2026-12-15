"""Tests for the shuffled-connectome controls.

A shuffle must keep exactly what its mode promises (the weight multiset; every
neuron's in-degree and out-degree), must be the same for the same seed whatever
order the edges arrive in, and must give the cell-type matrix that the type
aggregation of the shuffled compressed rows gives, so a seed names one shuffled
brain at both levels. These tests need numpy, which
studio/bioscience/scripts/requirements.txt lists, and use only the synthetic
dataset, whose neurons carry types.

Run from the repository root with:

    python3 -m unittest studio/bioscience/scripts/test_connectome_shuffle.py
"""

import contextlib
import io
import json
import os
import sys
import tempfile
import unittest

import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import connectome_csr  # noqa: E402
import connectome_shuffle  # noqa: E402
import male_cns  # noqa: E402
import male_cns_cell_types  # noqa: E402

NEURONS = 200


def _edges(neurons=NEURONS):
    """Returns the neuron count and signed edges of the synthetic dataset."""
    dataset = connectome_csr.synthetic(neurons)
    return neurons, dataset.pre, dataset.post, dataset.signs[dataset.pre] * dataset.count


def _keys(n, pre, post):
    """Returns the sorted (post, pre) keys of an edge list."""
    return np.sort(post * n + pre)


class InvariantsTest(unittest.TestCase):
    """Each mode keeps the weight multiset and every neuron's in-degree and out-degree."""

    def assert_degrees_and_weights(self, n, original, shuffled):
        pre0, post0, values0 = original
        pre1, post1, values1 = shuffled
        self.assertEqual(sorted(values0.tolist()), sorted(values1.tolist()))
        self.assertEqual(np.bincount(pre0, minlength=n).tolist(), np.bincount(pre1, minlength=n).tolist())
        self.assertEqual(np.bincount(post0, minlength=n).tolist(), np.bincount(post1, minlength=n).tolist())
        self.assertEqual(len(pre1), len(np.unique(post1 * n + pre1)), "duplicate edge")

    def test_weights_permutes_weights_over_the_same_edges(self):
        n, pre, post, values = _edges()
        shuffled = connectome_shuffle.shuffle_edges(n, pre, post, values, "weights", 7)[:3]
        self.assert_degrees_and_weights(n, (pre, post, values), shuffled)
        self.assertEqual(_keys(n, pre, post).tolist(), _keys(n, shuffled[0], shuffled[1]).tolist())

        real = dict(zip((post * n + pre).tolist(), values.tolist()))
        moved = sum(real[k] != v for k, v in zip((shuffled[1] * n + shuffled[0]).tolist(), shuffled[2].tolist()))
        self.assertGreater(moved, len(values) // 2, "most edges should receive another weight")

    def test_degree_rewires_and_keeps_outgoing_weights(self):
        n, pre, post, values = _edges()
        pre1, post1, values1, record = connectome_shuffle.shuffle_edges(n, pre, post, values, "degree", 7)
        self.assert_degrees_and_weights(n, (pre, post, values), (pre1, post1, values1))

        for neuron in range(n):
            self.assertEqual(sorted(values[pre == neuron].tolist()), sorted(values1[pre1 == neuron].tolist()))
        before_loops = int((pre == post).sum())
        self.assertLessEqual(int((pre1 == post1).sum()), before_loops, "a self connection was created")

        common = np.intersect1d(_keys(n, pre, post), _keys(n, pre1, post1))
        self.assertLess(len(common), len(pre) // 2, "most edges should be rewired")
        self.assertGreater(record["swaps"], len(pre))
        self.assertEqual(connectome_shuffle.DEGREE_ROUNDS, record["rounds"])

    def test_require_invariants_accepts_both_modes(self):
        n, pre, post, values = _edges()
        for mode in connectome_shuffle.MODES:
            shuffled = connectome_shuffle.shuffle_edges(n, pre, post, values, mode, 3)[:3]
            connectome_shuffle.require_invariants(n, (pre, post, values), shuffled, mode)

    def test_require_invariants_rejects_violations(self):
        n, pre, post, values = _edges()
        changed = values.copy()
        changed[0] += 1
        with self.assertRaises(ValueError):
            connectome_shuffle.require_invariants(n, (pre, post, values), (pre, post, changed), "weights")

        moved = post.copy()
        moved[0] = (moved[0] + 1) % n
        while (moved[0] * n + pre[0]) in set((post * n + pre).tolist()):
            moved[0] = (moved[0] + 1) % n
        with self.assertRaises(ValueError):
            connectome_shuffle.require_invariants(n, (pre, post, values), (pre, moved, values), "degree")

    def test_degree_rejects_moved_outgoing_weights_with_the_same_sum(self):
        pre, post = np.array([0, 0, 1, 1]), np.array([1, 2, 2, 3])
        original = (pre, post, np.array([2, 4, 3, 3]))
        moved = (pre, post, np.array([3, 3, 2, 4]))
        with self.assertRaisesRegex(ValueError, "outgoing weights"):
            connectome_shuffle.require_invariants(4, original, moved, "degree")
        connectome_shuffle.require_invariants(4, original, moved, "weights")

    def test_degree_rejects_a_new_self_connection(self):
        values = np.array([1, 1, 1])
        ring = (np.array([0, 1, 2]), np.array([1, 2, 0]), values)
        looped = (np.array([0, 1, 2]), np.array([0, 2, 1]), values)
        with self.assertRaisesRegex(ValueError, "self connection"):
            connectome_shuffle.require_invariants(3, ring, looped, "degree")
        connectome_shuffle.require_invariants(3, looped, looped, "degree")

    def test_unknown_mode_or_negative_seed_rejected(self):
        n, pre, post, values = _edges()
        with self.assertRaises(ValueError):
            connectome_shuffle.shuffle_edges(n, pre, post, values, "types", 0)
        with self.assertRaises(ValueError):
            connectome_shuffle.shuffle_edges(n, pre, post, values, "weights", -1)


class DeterminismTest(unittest.TestCase):
    """A seed names one shuffle, whatever order the edges arrive in; another seed names another."""

    def test_same_seed_same_shuffle(self):
        n, pre, post, values = _edges()
        for mode in connectome_shuffle.MODES:
            first = connectome_shuffle.shuffle_edges(n, pre, post, values, mode, 11)
            second = connectome_shuffle.shuffle_edges(n, pre, post, values, mode, 11)
            for a, b in zip(first[:3], second[:3]):
                self.assertEqual(a.tolist(), b.tolist(), mode)
            self.assertEqual(first[3], second[3])

    def test_input_order_does_not_matter(self):
        n, pre, post, values = _edges()
        order = np.random.default_rng(5).permutation(len(pre))
        for mode in connectome_shuffle.MODES:
            first = connectome_shuffle.shuffle_edges(n, pre, post, values, mode, 11)[:3]
            second = connectome_shuffle.shuffle_edges(n, pre[order], post[order], values[order], mode, 11)[:3]
            for a, b in zip(first, second):
                self.assertEqual(a.tolist(), b.tolist(), mode)

    def test_different_seed_different_shuffle(self):
        n, pre, post, values = _edges()
        for mode in connectome_shuffle.MODES:
            first = connectome_shuffle.shuffle_edges(n, pre, post, values, mode, 0)[:3]
            second = connectome_shuffle.shuffle_edges(n, pre, post, values, mode, 1)[:3]
            self.assertFalse(all(np.array_equal(a, b) for a, b in zip(first, second)), mode)

    def test_record_names_mode_and_seed(self):
        n, pre, post, values = _edges()
        record = connectome_shuffle.shuffle_edges(n, pre, post, values, "weights", 42)[3]
        self.assertEqual(("weights", 42), (record["mode"], record["seed"]))
        self.assertEqual(connectome_shuffle.DESCRIPTIONS["weights"], record["method"])


class ConversionTest(unittest.TestCase):
    """``connectome_csr.py --shuffle`` writes the shuffle to a new directory with its provenance."""

    def test_convert_records_the_shuffle(self):
        with tempfile.TemporaryDirectory() as root:
            real = connectome_csr.convert(connectome_csr.synthetic(NEURONS), os.path.join(root, "real"), 1, {}, "t")
            output = os.path.join(root, "weights-3")
            metadata = connectome_csr.convert(connectome_csr.synthetic(NEURONS), output, 1, {}, "t", "weights", 3)
            for key in ("neurons", "edges", "synapses", "inhibitory_edges"):
                self.assertEqual(real[key], metadata[key], key)
            self.assertEqual(("weights", 3), (metadata["shuffle"]["mode"], metadata["shuffle"]["seed"]))
            with open(os.path.join(output, connectome_csr.METADATA_OUTPUT)) as source:
                self.assertEqual(metadata["shuffle"], json.load(source)["shuffle"])
            with open(os.path.join(output, "README.md")) as source:
                self.assertIn("Mode: `weights`, seed 3", source.read())
            with open(os.path.join(output, "SHA256SUMS")) as source:
                names = []
                for line in source:
                    digest, name = line.split()
                    names.append(name)
                    self.assertEqual(digest, male_cns.sha256(os.path.join(output, name)))
            self.assertNotIn(connectome_csr.SPOT_CHECKS_OUTPUT, names)
            self.assertFalse(os.path.exists(os.path.join(output, connectome_csr.SPOT_CHECKS_OUTPUT)))
            self.assertTrue(os.path.exists(os.path.join(root, "real", connectome_csr.SPOT_CHECKS_OUTPUT)))

            tensors = male_cns.read_safetensors(os.path.join(output, connectome_csr.TENSORS_OUTPUT))
            original = male_cns.read_safetensors(os.path.join(root, "real", connectome_csr.TENSORS_OUTPUT))
            self.assertEqual(original["row_offsets"].tolist(), tensors["row_offsets"].tolist())
            self.assertEqual(sorted(original["weights"].tolist()), sorted(tensors["weights"].tolist()))
            self.assertNotEqual(original["weights"].tolist(), tensors["weights"].tolist())

    def test_entry_signs_follow_the_mode(self):
        with tempfile.TemporaryDirectory() as root:
            real = os.path.join(root, "real")
            connectome_csr.convert(connectome_csr.synthetic(NEURONS), real, 1, {}, "t")
            signs = male_cns.read_safetensors(os.path.join(real, connectome_csr.TENSORS_OUTPUT))["signs"]
            for mode, (seed, disagreeing) in {"weights": (3, True), "degree": (3, False)}.items():
                output = os.path.join(root, mode)
                connectome_csr.convert(connectome_csr.synthetic(NEURONS), output, 1, {}, "t", mode, seed)
                tensors = male_cns.read_safetensors(os.path.join(output, connectome_csr.TENSORS_OUTPUT))
                self.assertEqual(signs.tolist(), tensors["signs"].tolist(), mode)
                mismatched = int((np.sign(tensors["weights"]) != tensors["signs"][tensors["presynaptic"]]).sum())
                self.assertEqual(disagreeing, mismatched > 0, "%s: %d mismatched entries" % (mode, mismatched))
                with open(os.path.join(output, "README.md")) as source:
                    self.assertEqual(disagreeing, "differ from the `signs` entry of its presynaptic neuron" in source.read(), mode)

    def test_provenance_matches_the_real_connectome(self):
        keys = ("dataset", "source", "source_sha256", "neurons_rule", "sign", "min_count",
                "neurons", "edges", "synapses", "excitatory_edges", "inhibitory_edges",
                "inhibitory_neurons", "max_in_degree")
        sums = {"edges.csv": "0" * 64}
        with tempfile.TemporaryDirectory() as root:
            real = connectome_csr.convert(connectome_csr.synthetic(NEURONS), os.path.join(root, "real"), 2, sums, "t")
            for mode in connectome_shuffle.MODES:
                output = os.path.join(root, mode)
                connectome_csr.convert(connectome_csr.synthetic(NEURONS), output, 2, sums, "t", mode, 5)
                with open(os.path.join(output, connectome_csr.METADATA_OUTPUT)) as source:
                    written = json.load(source)
                for key in keys:
                    self.assertEqual(real[key], written[key], "%s: %s" % (mode, key))
            other = connectome_csr.convert(connectome_csr.synthetic(NEURONS), os.path.join(root, "other"), 1, sums,
                                           "t", "weights", 5)
            self.assertNotEqual(real["min_count"], other["min_count"])
            self.assertNotEqual(real["synapses"], other["synapses"])

    def test_existing_directory_is_never_overwritten(self):
        with tempfile.TemporaryDirectory() as output:
            marker = os.path.join(output, connectome_csr.METADATA_OUTPUT)
            with open(marker, "w") as out:
                out.write("{}")
            with self.assertRaises(SystemExit):
                connectome_csr.convert(connectome_csr.synthetic(NEURONS), output, 1, {}, "t", "degree", 0)
            with open(marker) as source:
                self.assertEqual("{}", source.read())

    def test_shuffle_and_seed_go_together(self):
        with tempfile.TemporaryDirectory() as root:
            for extra in (["--shuffle", "weights"], ["--seed", "1"]):
                with self.assertRaises(SystemExit), contextlib.redirect_stderr(io.StringIO()):
                    connectome_csr.main(["--dataset", "synthetic", "--output", os.path.join(root, "x")] + extra)
                self.assertFalse(os.path.exists(os.path.join(root, "x")))

    def test_cell_types_refuses_an_existing_directory_before_reading(self):
        with tempfile.TemporaryDirectory() as output:
            with self.assertRaises(SystemExit):
                male_cns_cell_types.main(["--source", os.path.join(output, "absent"), "--output", output,
                                          "--shuffle", "weights", "--seed", "0"])
            with self.assertRaises(SystemExit), contextlib.redirect_stderr(io.StringIO()):
                male_cns_cell_types.main(["--source", output, "--output", os.path.join(output, "new"),
                                          "--seed", "0"])

    def test_negative_seed_refused_before_reading(self):
        with tempfile.TemporaryDirectory() as root:
            absent = os.path.join(root, "absent")
            output = os.path.join(root, "new")
            with self.assertRaises(SystemExit) as refused:
                connectome_csr.main(["--dataset", "flywire-630", "--source", absent, "--output", output,
                                     "--shuffle", "degree", "--seed", "-1"])
            self.assertIn("must not be negative", str(refused.exception))
            with self.assertRaises(SystemExit) as refused:
                male_cns_cell_types.main(["--source", absent, "--output", output,
                                          "--shuffle", "weights", "--seed", "-1"])
            self.assertIn("must not be negative", str(refused.exception))
            self.assertFalse(os.path.exists(output))

    def test_csr_refuses_an_existing_directory_before_reading(self):
        with tempfile.TemporaryDirectory() as output:
            with self.assertRaises(SystemExit) as refused:
                connectome_csr.main(["--dataset", "flywire-630", "--source", os.path.join(output, "absent"),
                                     "--output", output, "--shuffle", "weights", "--seed", "0"])
            self.assertIn("only to a new directory", str(refused.exception))


class TypeMatrixAgreementTest(unittest.TestCase):
    """The shuffled type matrix is the type aggregation of the shuffled compressed rows."""

    def aggregate_rows(self, directory):
        """Sums the written compressed rows by the types of ``neurons.tsv``."""
        tensors = male_cns.read_safetensors(os.path.join(directory, connectome_csr.TENSORS_OUTPUT))
        _, annotations = connectome_csr.read_neurons(directory)
        names = sorted(set(a[0] for a in annotations))
        types = np.array([names.index(a[0]) for a in annotations])
        rows = np.repeat(np.arange(len(annotations)), np.diff(tensors["row_offsets"]))
        matrix = np.zeros((len(names), len(names)))
        np.add.at(matrix, (types[rows], types[tensors["presynaptic"]]), tensors["weights"])
        return names, matrix

    def test_both_modes_agree(self):
        for mode in connectome_shuffle.MODES:
            for seed in (0, 9):
                with tempfile.TemporaryDirectory() as root:
                    output = os.path.join(root, "%s-%d" % (mode, seed))
                    connectome_csr.convert(connectome_csr.synthetic(NEURONS), output, 1, {}, "t", mode, seed)
                    names, rows = self.aggregate_rows(output)

                dataset = connectome_csr.synthetic(NEURONS)
                result = male_cns_cell_types.shuffled_aggregate(dataset, mode, seed)
                type_names, matrix, sizes, out_synapses, kept, edges, record = result
                self.assertEqual(names, type_names)
                self.assertEqual(rows.tolist(), matrix.tolist(), "%s seed %d" % (mode, seed))
                self.assertEqual((mode, seed), (record["mode"], record["seed"]))
                self.assertEqual(len(dataset.pre), kept)
                self.assertEqual(NEURONS, int(sizes.sum()))
                self.assertEqual(int(dataset.count.sum()), int(out_synapses.sum()))

                pairs = [(p, q, "all") for p in range(len(names)) for q in range(len(names))]
                for check in male_cns_cell_types.recompute_edges(pairs, type_names, edges):
                    self.assertEqual(matrix[check["post_index"], check["pre_index"]], check["value"])

    def test_shuffle_changes_the_type_matrix(self):
        dataset = connectome_csr.synthetic(NEURONS)
        real = male_cns_cell_types.accumulate(
            np.array([int(a[0][1:]) for a in dataset.annotations])[dataset.pre],
            np.array([int(a[0][1:]) for a in dataset.annotations])[dataset.post],
            dataset.signs[dataset.pre] * dataset.count, 5)[0].reshape(5, 5)
        for mode in connectome_shuffle.MODES:
            shuffled = male_cns_cell_types.shuffled_aggregate(dataset, mode, 0)[1]
            self.assertFalse(np.array_equal(real, shuffled), mode)
            self.assertEqual(real.sum(), shuffled.sum(), mode)


if __name__ == "__main__":
    unittest.main()
