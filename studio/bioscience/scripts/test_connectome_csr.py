"""Tests for the compressed-sparse-row conversion of neuron-level connectomes.

``compressed_rows`` decides which presynaptic neuron and value the Java loader
reads at every position, and the synthetic conversion is the path the committed
Java test fixture is written by. Both are pinned here. These tests need
numpy, which studio/bioscience/scripts/requirements.txt lists.

Run from the repository root with:

    python3 -m unittest discover -s studio/bioscience/scripts -p "test_*.py"
"""

import contextlib
import importlib.util
import io
import json
import os
import sys
import tempfile
import unittest

import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import brian2_reference  # noqa: E402
import connectome_csr  # noqa: E402
import male_cns  # noqa: E402


class CompressedRowsTest(unittest.TestCase):
    """Rows are postsynaptic neurons, entries sorted by presynaptic neuron."""

    def test_rows_are_postsynaptic(self):
        pre = np.array([2, 0, 1, 2], dtype=np.int64)
        post = np.array([0, 2, 0, 1], dtype=np.int64)
        values = np.array([5, -3, 7, 1], dtype=np.int64)
        offsets, columns, ordered = connectome_csr.compressed_rows(4, pre, post, values)
        self.assertEqual([0, 2, 3, 4, 4], offsets.tolist())
        self.assertEqual([1, 2, 2, 0], columns.tolist())
        self.assertEqual([7, 5, 1, -3], ordered.tolist())

    def test_empty(self):
        empty = np.zeros(0, dtype=np.int64)
        offsets, columns, ordered = connectome_csr.compressed_rows(3, empty, empty, empty)
        self.assertEqual([0, 0, 0, 0], offsets.tolist())
        self.assertEqual(0, len(columns))

    def test_duplicate_edge(self):
        pre = np.array([1, 1], dtype=np.int64)
        post = np.array([0, 0], dtype=np.int64)
        with self.assertRaises(ValueError):
            connectome_csr.compressed_rows(2, pre, post, np.array([1, 2], dtype=np.int64))

    def test_index_out_of_range(self):
        with self.assertRaises(ValueError):
            connectome_csr.compressed_rows(2, np.array([2], dtype=np.int64),
                                           np.array([0], dtype=np.int64), np.array([1], dtype=np.int64))


class SyntheticConversionTest(unittest.TestCase):
    """The synthetic dataset converts with spot checks that agree with its rows."""

    def test_convert(self):
        with tempfile.TemporaryDirectory() as output:
            metadata = connectome_csr.convert(connectome_csr.synthetic(40), output, 1, {}, "test")
            self.assertEqual(40, metadata["neurons"])
            self.assertEqual(metadata["edges"], metadata["excitatory_edges"] + metadata["inhibitory_edges"])
            for name in (connectome_csr.TENSORS_OUTPUT, connectome_csr.NEURONS_OUTPUT,
                         connectome_csr.SPOT_CHECKS_OUTPUT, "SHA256SUMS"):
                self.assertTrue(os.path.exists(os.path.join(output, name)), name)

    def test_min_count_drops_edges(self):
        with tempfile.TemporaryDirectory() as output:
            everything = connectome_csr.convert(connectome_csr.synthetic(40), output, 1, {}, "test")
        with tempfile.TemporaryDirectory() as output:
            strong = connectome_csr.convert(connectome_csr.synthetic(40), output, 10, {}, "test")
        self.assertLess(strong["edges"], everything["edges"])


class SubsetTest(unittest.TestCase):
    """A subset keeps the chosen neurons in order and exactly the edges joining two of them."""

    def test_induced_edges(self):
        full = connectome_csr.synthetic(40)
        keep = np.zeros(40, dtype=bool)
        keep[[3, 7, 8, 20, 31]] = True
        part = full.subset("part", keep, "five neurons")
        self.assertEqual(full.body_ids[keep].tolist(), part.body_ids.tolist())
        self.assertEqual(full.signs[keep].tolist(), part.signs.tolist())
        self.assertEqual(5, len(part.annotations))

        joined = keep[full.pre] & keep[full.post]
        expected = sorted(zip(full.body_ids[full.pre[joined]].tolist(),
                              full.body_ids[full.post[joined]].tolist(), full.count[joined].tolist()))
        actual = sorted(zip(part.body_ids[part.pre].tolist(), part.body_ids[part.post].tolist(),
                            part.count.tolist()))
        self.assertEqual(expected, actual)
        self.assertIn("five neurons", part.description["neurons"])

    def test_convert_spot_checks_the_subset(self):
        keep = np.arange(40) % 2 == 0
        part = connectome_csr.synthetic(40).subset("part", keep, "even neurons")
        with tempfile.TemporaryDirectory() as output:
            metadata = connectome_csr.convert(part, output, 1, {}, "test")
        self.assertEqual(20, metadata["neurons"])
        self.assertEqual(len(part.count), metadata["edges"])


class SafetensorsRoundTripTest(unittest.TestCase):
    """What write_safetensors writes, read_safetensors reads back exactly."""

    def test_round_trip(self):
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, "t.safetensors")
            ints = np.array([[1, -2, 3], [4, 5, -6]])
            floats = np.array([0.5, -1.25])
            male_cns.write_safetensors(path, [("i", "I32", ints), ("f", "F32", floats)])
            tensors = male_cns.read_safetensors(path)
            self.assertEqual(ints.tolist(), tensors["i"].tolist())
            self.assertEqual(floats.tolist(), tensors["f"].tolist())


class KickScheduleTest(unittest.TestCase):
    """The Brian2 fixture's kick schedule: seeded, and only on the driven neurons."""

    def test_schedule(self):
        drive = brian2_reference.kick_schedule(10, (2, 5), 4000, 150.0, 3)
        self.assertEqual((4000, 10), drive.shape)
        self.assertEqual({0.0, brian2_reference.KICK_MV}, set(np.unique(drive).tolist()))
        self.assertEqual({2, 5}, set(np.nonzero(drive)[1].tolist()))
        kicks = (drive > 0).sum()
        self.assertAlmostEqual(2 * 4000 * 0.015, kicks, delta=4 * np.sqrt(2 * 4000 * 0.015))
        np.testing.assert_array_equal(drive, brian2_reference.kick_schedule(10, (2, 5), 4000, 150.0, 3))


class EventsTest(unittest.TestCase):
    """The references store a run as (step, neuron) events, from which the dense run is exact."""

    def test_events(self):
        array = np.zeros((4, 3))
        array[0, 2] = 1
        array[2, 0] = 68.75
        array[2, 1] = 1
        self.assertEqual([[0, 2], [2, 0], [2, 1]], brian2_reference.events(array).tolist())

    def test_no_events(self):
        self.assertEqual((0, 2), brian2_reference.events(np.zeros((5, 4))).shape)

    def test_compressed_steps(self):
        array = np.zeros((4, 3))
        array[0, 2] = 1.5
        array[2, 0] = 68.75
        array[2, 1] = 2.0
        offsets, neurons, values = brian2_reference.compressed_steps(array)
        self.assertEqual([0, 1, 1, 3, 3], offsets.tolist())
        self.assertEqual([2, 0, 1], neurons.tolist())
        self.assertEqual([1.5, 68.75, 2.0], values.tolist())
        rebuilt = np.zeros_like(array)
        for step in range(4):
            row = slice(offsets[step], offsets[step + 1])
            rebuilt[step, neurons[row]] = values[row]
        np.testing.assert_array_equal(array, rebuilt)


class NeuronTableTest(unittest.TestCase):
    """read_neurons reads back the body ids and annotations convert wrote, in index order."""

    def test_round_trip(self):
        dataset = connectome_csr.synthetic(40)
        with tempfile.TemporaryDirectory() as output:
            connectome_csr.convert(dataset, output, 1, {}, "test")
            body_ids, annotations = connectome_csr.read_neurons(output)
        self.assertEqual(dataset.body_ids.tolist(), body_ids.tolist())
        self.assertEqual([tuple(a) for a in dataset.annotations], annotations)


class ModelInputsTest(unittest.TestCase):
    """The experiment command hands the authors' model the converted edges and the named neurons."""

    def test_connectivity_lists_every_entry_by_row(self):
        connectome = {"row_offsets": np.array([0, 2, 2, 3]), "presynaptic": np.array([1, 2, 0]),
                      "weights": np.array([4, -1, 7])}
        pre, post, signed = brian2_reference.connectivity(connectome)
        self.assertEqual([1, 2, 0], pre.tolist())
        self.assertEqual([0, 0, 2], post.tolist())
        self.assertEqual([4, -1, 7], signed.tolist())

    def test_connectivity_of_a_conversion_rebuilds_its_edges(self):
        dataset = connectome_csr.synthetic(40)
        with tempfile.TemporaryDirectory() as output:
            connectome_csr.convert(dataset, output, 1, {}, "test")
            connectome = male_cns.read_safetensors(os.path.join(output, connectome_csr.TENSORS_OUTPUT))
        pre, post, signed = brian2_reference.connectivity(connectome)
        expected = sorted(zip(dataset.pre.tolist(), dataset.post.tolist(),
                              (dataset.signs[dataset.pre] * dataset.count).tolist()))
        self.assertEqual(expected, sorted(zip(pre.tolist(), post.tolist(), signed.tolist())))

    def test_stimulated_by_id_and_type(self):
        body_ids = np.array([10, 20, 30, 40])
        annotations = [("A", "", "", "", "L"), ("B", "", "", "", "R"), ("A", "", "", "", "R"),
                       ("", "", "", "", "")]
        self.assertEqual([0, 2], brian2_reference.stimulated_indices(body_ids, annotations, types=["A"]))
        self.assertEqual([1, 3], brian2_reference.stimulated_indices(body_ids, annotations, ids=[40, 20]))
        self.assertEqual([0, 1, 2], brian2_reference.stimulated_indices(body_ids, annotations, [20], ["A"]))

    def test_stimulated_by_type_on_a_side(self):
        body_ids = np.array([10, 20, 30, 40])
        annotations = [("A", "", "", "", "L"), ("A", "", "", "", "R"), ("A", "", "", "", "R"),
                       ("B", "", "", "", "L")]
        self.assertEqual([1, 2], brian2_reference.stimulated_indices(
            body_ids, annotations, types=["A"], sides=["R"]))
        self.assertEqual([0, 1, 2], brian2_reference.stimulated_indices(
            body_ids, annotations, types=["A"], sides=["L", "R"]))
        self.assertEqual([0, 3], brian2_reference.stimulated_indices(
            body_ids, annotations, ids=[40], types=["A"], sides=["L"]))

    def test_stimulated_rejects_unknown_names(self):
        body_ids = np.array([10, 20])
        annotations = [("A", "", "", "", ""), ("B", "", "", "", "")]
        with self.assertRaises(SystemExit):
            brian2_reference.stimulated_indices(body_ids, annotations, ids=[99])
        with self.assertRaises(SystemExit):
            brian2_reference.stimulated_indices(body_ids, annotations, types=["C"])
        with self.assertRaises(SystemExit):
            brian2_reference.stimulated_indices(body_ids, annotations)


class SilencingTest(unittest.TestCase):
    """Silencing as the authors' model does it, and the optional neuron sets of an experiment."""

    def test_silenced_weights_zero_outgoing_synapses_only(self):
        pre = np.array([0, 1, 2, 1, 0], dtype=np.int64)
        signed = np.array([5, -3, 7, 2, -4], dtype=np.int64)
        # Neuron 1 is silenced: the edges out of it go to zero, the edges into it (from 0 and 2) stay.
        self.assertEqual([5, 0, 7, 0, -4], brian2_reference.silenced_weights(pre, signed, [1]).tolist())
        self.assertEqual(signed.tolist(), brian2_reference.silenced_weights(pre, signed, []).tolist())

    def test_optional_indices(self):
        body_ids = np.array([10, 20, 30])
        annotations = [("A", "", "", "", "L"), ("B", "", "", "", "R"), ("A", "", "", "", "R")]
        self.assertEqual([], brian2_reference.optional_indices(body_ids, annotations))
        self.assertEqual([1, 2], brian2_reference.optional_indices(body_ids, annotations, ids=[20], types=["A"],
                                                                   sides=["R"]))
        with self.assertRaises(SystemExit):
            brian2_reference.optional_indices(body_ids, annotations, ids=[99])
        # Sides alone name no neuron: they are rejected rather than silently dropped.
        with self.assertRaises(SystemExit):
            brian2_reference.optional_indices(body_ids, annotations, sides=["R"])

    def test_second_rate(self):
        # Zero is a valid rate for the second set; only an absent rate is rejected.
        brian2_reference.require_second_rate([1], 0.0)
        brian2_reference.require_second_rate([1], 100.0)
        brian2_reference.require_second_rate([], None)
        with self.assertRaises(SystemExit):
            brian2_reference.require_second_rate([1], None)

    def test_second_rate_range(self):
        # The platform's range is [0, one kick per step]; the bounds are accepted.
        brian2_reference.require_second_rate([1], 10000.0)
        for rate in (-1.0, 10001.0, float("nan"), float("inf")):
            with self.assertRaises(SystemExit):
                brian2_reference.require_second_rate([1], rate)
        # Without a second set the rate is not read.
        brian2_reference.require_second_rate([], 10001.0)

    def test_parse_options(self):
        self.assertEqual([], brian2_reference.parse_ints(None))
        self.assertEqual([3, 12], brian2_reference.parse_ints("3,12"))
        self.assertEqual(["LB3a", "LB3b"], brian2_reference.parse_names("LB3a,LB3b"))


class RunSummaryTest(unittest.TestCase):
    """The calibration quantities of a Poisson-input run."""

    def test_counts_rates_and_onsets(self):
        # Two trials of 0.1 s: neuron 7 (driven) fires 3 times per trial (30 Hz),
        # neuron 9 fires twice in trial 0 only (10 Hz mean, 20 Hz in trial 0),
        # neuron 5 fires once in each trial, at 20 ms and at 40 ms.
        times = [0.01, 0.02, 0.03, 0.01, 0.05, 0.09, 0.02, 0.04, 0.03, 0.06]
        trials = [0, 0, 0, 1, 1, 1, 0, 1, 0, 0]
        ids = [7, 7, 7, 7, 7, 7, 5, 5, 9, 9]
        summary = brian2_reference.run_summary(times, trials, ids, 2, 0.1, [7], [5, 9, 3])
        self.assertEqual(1, summary["active"])
        self.assertEqual(0, summary["active_unstimulated"])
        self.assertEqual({"median": 1.5, "min": 1, "max": 2}, summary["active_per_trial"])
        self.assertAlmostEqual(10.0, summary["watched"]["5"]["rate"])
        self.assertEqual(2, summary["watched"]["5"]["trials_fired"])
        self.assertAlmostEqual(30.0, summary["watched"]["5"]["onset_median_ms"])
        self.assertAlmostEqual(10.0, summary["watched"]["5"]["onset_iqr_ms"])
        self.assertEqual(1, summary["watched"]["9"]["trials_fired"])
        self.assertAlmostEqual(30.0, summary["watched"]["9"]["onset_median_ms"])
        self.assertEqual(0, summary["watched"]["3"]["trials_fired"])
        self.assertIsNone(summary["watched"]["3"]["onset_median_ms"])

    @unittest.skipUnless(importlib.util.find_spec("pandas") and importlib.util.find_spec("pyarrow"),
                         "summarize reads parquet spike tables through pandas and pyarrow")
    def test_summarize_command_reads_run_directory(self):
        import pandas as pd

        with tempfile.TemporaryDirectory() as run:
            # One trial of 0.5 s: driven neuron 7 fires 6 times (12 Hz), neuron 4 fires 5 times
            # (exactly 10 Hz, not active), watched neuron 5 fires 7 times (14 Hz) from 12 ms.
            spikes = pd.DataFrame({"t": [0.01 * i for i in range(1, 7)] + [0.1] * 5 + [0.012 + 0.05 * i for i in range(7)],
                                   "trial": [0] * 18, "flywire_id": [7] * 6 + [4] * 5 + [5] * 7})
            spikes.to_parquet(os.path.join(run, "probe.parquet"))
            with open(os.path.join(run, brian2_reference.MANIFEST_OUTPUT), "w") as manifest:
                json.dump({"experiment": "probe", "rate_hz": 150.0, "trials": 1, "duration_s": 0.5,
                           "stimulated": ["7"], "synapse_mv": 0.2}, manifest)
            output = io.StringIO()
            with contextlib.redirect_stdout(output):
                brian2_reference.main(["summarize", "--watch", "5", run])
            summary = json.loads(output.getvalue())
        self.assertEqual("probe", summary["experiment"])
        self.assertEqual(150.0, summary["rate_hz"])
        self.assertEqual(0.2, summary["synapse_mv"])
        self.assertEqual(2, summary["active"])
        self.assertEqual(1, summary["active_unstimulated"])
        self.assertAlmostEqual(14.0, summary["watched"]["5"]["rate"])
        self.assertEqual(1, summary["watched"]["5"]["trials_fired"])
        self.assertAlmostEqual(12.0, summary["watched"]["5"]["onset_median_ms"])
        self.assertAlmostEqual(0.0, summary["watched"]["5"]["onset_iqr_ms"])


if __name__ == "__main__":
    unittest.main()
