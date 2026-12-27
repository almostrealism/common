/*
 * Copyright 2026 Michael Murray
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.almostrealism.bioscience.connectome.test;

import com.fasterxml.jackson.databind.JsonNode;
import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.bioscience.connectome.ConnectomeNetwork;
import org.almostrealism.bioscience.connectome.NeuronConnectome;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.CompressedRowTraversalOrdering;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.CounterRandom;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.time.SimulationRunner;
import org.almostrealism.util.AllocationTestFeatures;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.lang.ref.Reference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.StreamSupport;

/**
 * {@link ConnectomeNetwork} against Brian2 runs of the same equations, on two committed
 * connectomes: the synthetic one, and the FlyWire 630 sugar circuit, the 451 neurons that fire
 * in the Brian2 sugar experiment with every edge joining them, at the model's own synapse weight.
 * Each reference, written by {@code brian2_reference.py synthetic} or {@code circuit}, is a
 * seeded schedule of membrane kicks and every spike that follows, as {@code (step, neuron)}
 * events. The schedule makes a run deterministic, so the network must reproduce the spikes, up
 * to a one-step shift of a rare spike that FP32 puts on the other side of the threshold (see
 * {@link #assertMatchesBrian2}). The sugar circuit is the full experiment scaled down: the same connectome, signs,
 * synapse weight, delays and input neurons, over half a second of simulated time with MN9
 * firing near its full-brain rate. Needs no dataset, so it runs everywhere.
 */
public class ConnectomeNetworkTest extends NeuronConnectomeChecks implements AllocationTestFeatures {
	/** The directory of the synthetic connectome's Brian2 reference, under the test resources. */
	public static final String BRIAN2_RESOURCE = "/connectome/synthetic-brian2/";

	/**
	 * The directory of the synthetic connectome's Brian2 reference with neurons 2 and 7 silenced,
	 * under the test resources.
	 */
	public static final String SILENCED_BRIAN2_RESOURCE = "/connectome/synthetic-silenced-brian2/";

	/** The directory of the sugar circuit's Brian2 reference, under the test resources. */
	public static final String SUGAR_CIRCUIT_BRIAN2_RESOURCE = "/connectome/sugar-circuit-brian2/";

	/** The file of a text Brian2 reference that holds its kick schedule and spike events. */
	public static final String EVENTS_FILE = "events.json";

	/** The FlyWire root id of MN9, the proboscis motor neuron the sugar circuit drives. */
	public static final long MN9 = 720575940660219265L;

	/**
	 * Under the reference's kick schedule and synapse weight, the network emits exactly the
	 * spikes Brian2 emits: the same neurons on the same steps, including every spike carried
	 * through the delayed, signed synapses.
	 */
	@Test(timeout = 300000)
	public void matchesBrian2Spikes() throws IOException {
		assertMatchesBrian2(synthetic(), BRIAN2_RESOURCE, 1);
	}

	/**
	 * Three replicas under the same schedule each emit exactly the spikes Brian2 emits, so the
	 * batched sparse product keeps the replicas apart, and the mean rates of one pass of three
	 * trials are the reference's spike counts over the run.
	 */
	@Test(timeout = 300000)
	public void replicasEachMatchBrian2Spikes() throws IOException {
		assertMatchesBrian2(synthetic(), BRIAN2_RESOURCE, 3);
	}

	/**
	 * With neurons 2 and 7 silenced as the authors' model silences them (every synapse out of
	 * them set to zero), two replicas each emit exactly the spikes Brian2 emits. Neuron 2 is kicked
	 * and inhibitory, and silencing it releases neuron 17, which never fires otherwise; neuron 7 is
	 * not kicked and fires through the connectome. Both keep spiking while silenced and the
	 * reference counts their spikes, so the network must silence their output rather than clamp
	 * them: a clamped neuron would have no spikes, and an unsilenced one would leave neuron 17
	 * silent.
	 */
	@Test(timeout = 300000)
	public void silencedMatchesBrian2Spikes() throws IOException {
		int[] silenced = assertMatchesBrian2(synthetic(), SILENCED_BRIAN2_RESOURCE, 2);
		int[] unsilenced = spikesPerNeuron(resourceDirectory(BRIAN2_RESOURCE + "manifest.json"));
		log("silencedSpikes=" + silenced[2] + "," + silenced[7] + " neuron17=" + silenced[17]
				+ " neuron17Unsilenced=" + unsilenced[17]);
		Assert.assertTrue("silenced neuron 2 spikes", silenced[2] > 0);
		Assert.assertTrue("silenced neuron 7 spikes", silenced[7] > 0);
		Assert.assertEquals("neuron 17 without silencing", 0, unsilenced[17]);
		Assert.assertTrue("neuron 17 with neuron 2 silenced", silenced[17] > 0);
	}

	/**
	 * A second stimulated set is driven at its own rate: neurons 0 to 2 at 150 Hz and neurons 3 and
	 * 4 at 50 Hz each fire close to their rate (slightly below it, as in
	 * {@link #poissonInputDrivesItsTargets()}). The twenty trials run at once as replicas, and the
	 * allowance is about three standard deviations of a Poisson count over their four simulated
	 * seconds.
	 */
	@Test(timeout = 300000)
	public void secondStimulatedSetFiresAtItsOwnRate() throws IOException {
		try (NeuronConnectome connectome = NeuronConnectome.load(synthetic())) {
			ConnectomeNetwork network = new ConnectomeNetwork(connectome, 20, 150.0, 11, 0, 1, 2);
			network.stimulate(50.0, 3, 4);
			double[] rates = network.meanRates(20, 2000).evaluate().toArray();
			log("rates=" + rates[0] + "," + rates[1] + "," + rates[2] + "," + rates[3] + "," + rates[4]);
			for (int i = 0; i < 5; i++) {
				if (i < 3) {
					Assert.assertEquals("neuron " + i, 147.0, rates[i], 18.0);
				} else {
					Assert.assertEquals("neuron " + i, 49.5, rates[i], 10.5);
				}
			}

			network.destroy();
		}
	}

	/**
	 * On the 40-neuron synthetic connectome, neurons 0 to 2 are a stimulated set and neurons 0 to
	 * 3 are also driven by per-replica rates in both of two replicas, so neurons 0 to 2 are driven
	 * both ways. Every driven neuron is exempt from its refractory period exactly once: its
	 * countdown stays zero on every step, never the negative period a doubled exemption would
	 * give it, while an undriven neuron that fires through the connectome is held for the full
	 * period and no countdown is ever negative.
	 */
	@Test(timeout = 300000)
	public void overlappingStimuliKeepRefractoryNonNegative() throws IOException {
		int replicas = 2;
		int steps = 400;
		int[] perReplica = {0, 1, 2, 3};
		try (NeuronConnectome connectome = NeuronConnectome.load(synthetic());
			 PackedCollection onsets = new PackedCollection(shape(replicas * connectome.getNeuronCount()))) {
			int n = connectome.getNeuronCount();
			ConnectomeNetwork network = new ConnectomeNetwork(connectome, null, 4.0, replicas, 150.0, 5, 0, 1, 2);
			onsets.clear();
			network.stimulateReplicas(connectome.mask(perReplica).multiply(c(150.0))
					.traverse(0).repeat(replicas).reshape(shape(replicas * n)), cp(onsets));
			SimulationRunner runner = network.getRunner();
			SimulationRunner.Recording refractory = runner.record(cp(network.getNeurons().getRefractory()), 1, steps);
			SimulationRunner.Recording spikes = runner.record(cp(network.getNeurons().getSpikes()), 1, steps);
			runner.run(steps);

			double[] countdowns = refractory.getBuffer().toArray();
			double[] fired = spikes.getBuffer().toArray();
			int drivenSpikes = 0;
			int heldSpikes = 0;
			for (int i = 0; i < steps * replicas * n; i++) {
				int neuron = (i % (replicas * n)) % n;
				Assert.assertTrue("entry " + i + " countdown " + countdowns[i], countdowns[i] >= 0.0);
				if (neuron < perReplica.length) {
					Assert.assertEquals("driven entry " + i, 0.0, countdowns[i], 0.0);
					if (fired[i] > 0.5) drivenSpikes++;
				} else if (fired[i] > 0.5) {
					Assert.assertEquals("undriven entry " + i,
							network.getNeurons().getRefractorySteps(), countdowns[i], 0.0);
					heldSpikes++;
				}
			}

			log("drivenSpikes=" + drivenSpikes + " heldSpikes=" + heldSpikes);
			Assert.assertTrue("no driven neuron fired", drivenSpikes > 0);
			Assert.assertTrue("no undriven neuron fired", heldSpikes > 0);
			network.destroy();
		}
	}

	/**
	 * The activity summary computed on the device agrees with the rates it summarises: on the
	 * synthetic connectome with neurons 0 to 2 driven at 150 Hz and neurons 3 and 4 at 50 Hz, and a
	 * synapse weight that lets the activity spread, it counts the neurons with a nonzero rate, those
	 * of them outside the stimulated sets, the mean rate over the active neurons and the mean rate
	 * of the five stimulated neurons, as counted on the host from the same rates. The activity
	 * reaches unstimulated neurons, and a network with no input is silent: every value is zero.
	 */
	@Test(timeout = 300000)
	public void activitySummarisesRates() throws IOException {
		try (NeuronConnectome connectome = NeuronConnectome.load(synthetic())) {
			ConnectomeNetwork network = new ConnectomeNetwork(connectome, null, 4.0, 2, 150.0, 7, 0, 1, 2);
			network.stimulate(50.0, 3, 4);
			try (PackedCollection rates = network.meanRates(4, 2000).evaluate();
				 PackedCollection activity = network.activity(cp(rates)).evaluate()) {
				double[] r = rates.toArray();
				double[] summary = activity.toArray();
				long active = IntStream.range(0, r.length).filter(i -> r[i] > 0).count();
				long beyond = IntStream.range(5, r.length).filter(i -> r[i] > 0).count();
				double meanActive = IntStream.range(0, r.length).mapToDouble(i -> r[i]).sum() / active;
				double meanStimulated = IntStream.range(0, 5).mapToDouble(i -> r[i]).sum() / 5;
				log("activity=" + Arrays.toString(summary));
				Assert.assertEquals(ConnectomeNetwork.ACTIVITY_SIZE, summary.length);
				Assert.assertEquals(active, summary[ConnectomeNetwork.ACTIVE_NEURONS], 0.0);
				Assert.assertEquals(beyond, summary[ConnectomeNetwork.ACTIVE_UNSTIMULATED_NEURONS], 0.0);
				Assert.assertEquals(meanActive, summary[ConnectomeNetwork.MEAN_ACTIVE_RATE], 1e-4 * meanActive);
				Assert.assertEquals(meanStimulated, summary[ConnectomeNetwork.MEAN_STIMULATED_RATE],
						1e-4 * meanStimulated);
				Assert.assertTrue("no unstimulated neuron fired", beyond > 0);
			} finally {
				network.destroy();
			}

			ConnectomeNetwork silent = new ConnectomeNetwork(connectome, 150.0, 0);
			try (PackedCollection activity = silent.activity(silent.meanRates(1, 500)).evaluate()) {
				Assert.assertArrayEquals(new double[ConnectomeNetwork.ACTIVITY_SIZE], activity.toArray(), 0.0);
			} finally {
				silent.destroy();
			}
		}
	}

	/**
	 * A neuron is driven at one rate, so a second set that repeats a stimulated neuron is
	 * rejected, and the experiment cannot change once the network has been stepped, since its
	 * compiled setup would not see the change.
	 */
	@Test(timeout = 300000)
	public void experimentIsValidatedAndFixedOnceRun() throws IOException {
		try (NeuronConnectome connectome = NeuronConnectome.load(synthetic())) {
			ConnectomeNetwork network = new ConnectomeNetwork(connectome, 150.0, 0, 0, 1);
			try {
				network.stimulate(50.0, 1, 2);
				Assert.fail("Accepted neuron 1 in two stimulated sets");
			} catch (IllegalArgumentException expected) {
				log("rejected=" + expected.getMessage());
			}

			network.silence(3);
			network.getRunner().run(10);
			try {
				network.silence(4);
				Assert.fail("Accepted a change of the silenced neurons after the network ran");
			} catch (IllegalStateException expected) {
				log("rejected=" + expected.getMessage());
			}

			Assert.assertArrayEquals(new int[] {3}, network.getSilenced());
			network.destroy();
		}
	}

	/**
	 * A further stimulated set is rejected for a negative rate, a rate above one kick per step
	 * (10 kHz at the model's 0.1 ms step), a neuron outside the connectome or a neuron named twice;
	 * silencing is rejected for a neuron outside the connectome or named twice. A rejected call
	 * changes nothing: the silenced neurons stay those named before, and a rejected set leaves its
	 * neurons free for a later set.
	 */
	@Test(timeout = 300000)
	public void stimulateAndSilenceRejectInvalidNeurons() throws IOException {
		try (NeuronConnectome connectome = NeuronConnectome.load(synthetic())) {
			int n = connectome.getNeuronCount();
			ConnectomeNetwork network = new ConnectomeNetwork(connectome, 150.0, 0, 0);
			network.silence(5);
			assertRejected("negative rate", () -> network.stimulate(-1.0, 1));
			assertRejected("rate not a number", () -> network.stimulate(Double.NaN, 1));
			assertRejected("rate above one kick per step", () -> network.stimulate(10001.0, 1));
			assertRejected("negative neuron", () -> network.stimulate(50.0, -1));
			assertRejected("neuron " + n, () -> network.stimulate(50.0, 1, n));
			assertRejected("neuron 1 twice", () -> network.stimulate(50.0, 1, 1));
			assertRejected("silenced neuron " + n, () -> network.silence(2, n));
			assertRejected("silenced neuron -1", () -> network.silence(-1));
			assertRejected("silenced neuron 2 twice", () -> network.silence(2, 2));
			Assert.assertArrayEquals(new int[] {5}, network.getSilenced());

			network.stimulate(10000.0, 1);
			network.stimulate(0.0, 2);
			network.destroy();
		}
	}

	/**
	 * Silencing neurons and then silencing none before the network runs transmits every spike
	 * again: under the same Poisson draws the mean rates equal those of a network that was never
	 * silenced, while keeping neurons 2 and 7 silenced changes the rates downstream of them. The
	 * synapse weight of the synthetic Brian2 reference makes the connectome carry the stimulated
	 * neurons' activity.
	 */
	@Test(timeout = 300000)
	public void silencingNoneRestoresTransmission() throws IOException {
		try (NeuronConnectome connectome = NeuronConnectome.load(synthetic())) {
			double[] plain = silencedRates(connectome, null);
			double[] cleared = silencedRates(connectome, new int[0]);
			double[] silenced = silencedRates(connectome, new int[] {2, 7});
			Assert.assertArrayEquals(plain, cleared, 0.0);

			long changed = IntStream.range(0, plain.length)
					.filter(i -> i != 2 && i != 7 && plain[i] != silenced[i]).count();
			log("downstreamChanged=" + changed);
			Assert.assertTrue("silencing neurons 2 and 7 changed no other neuron's rate", changed > 0);
		}
	}

	/**
	 * Returns the mean rates of five trials of the synthetic connectome's first five neurons driven
	 * at 150 Hz with a synapse weight of 4 mV, after silencing neurons 2 and 7 and then the given
	 * neurons.
	 *
	 * @param connectome the synthetic connectome
	 * @param silenced   the neurons silenced last, or {@code null} to silence nothing at all
	 * @return the mean rate of each neuron
	 */
	private double[] silencedRates(NeuronConnectome connectome, int[] silenced) {
		ConnectomeNetwork network = new ConnectomeNetwork(connectome, null, 4.0, 1, 150.0, 11, 0, 1, 2, 3, 4);
		try {
			if (silenced != null) {
				network.silence(2, 7);
				network.silence(silenced);
				Assert.assertArrayEquals(silenced, network.getSilenced());
			}

			return network.meanRates(5, 2000).evaluate().toArray();
		} finally {
			network.destroy();
		}
	}

	/**
	 * Asserts that a call is rejected with an {@link IllegalArgumentException}.
	 *
	 * @param description what the call does wrong
	 * @param call        the call
	 */
	private void assertRejected(String description, Runnable call) {
		try {
			call.run();
			Assert.fail("Accepted " + description);
		} catch (IllegalArgumentException expected) {
			log("rejected=" + expected.getMessage());
		}
	}

	/**
	 * Reads the spike count of every neuron that a Brian2 reference's manifest records.
	 *
	 * @param reference the directory of the reference
	 * @return the spike count of each neuron
	 * @throws IOException if the manifest cannot be read
	 */
	protected int[] spikesPerNeuron(File reference) throws IOException {
		return ints(json(reference, "manifest.json").get("spikes_per_neuron"));
	}

	/**
	 * On the FlyWire sugar circuit, under kicks to the 21 sugar GRNs at 200 Hz and the model's
	 * synapse weight of 0.275 mV, the network emits the spikes Brian2 emits over 5000 steps, MN9's
	 * among them, up to the FP32 timing allowance of {@link #assertMatchesBrian2}.
	 */
	@Test(timeout = 600000)
	public void sugarCircuitMatchesBrian2Spikes() throws IOException {
		int[] counts = assertMatchesBrian2(sugarCircuit(), SUGAR_CIRCUIT_BRIAN2_RESOURCE, 1);
		try (NeuronConnectome connectome = NeuronConnectome.load(sugarCircuit())) {
			int mn9 = connectome.indexOf(MN9);
			log("mn9Spikes=" + counts[mn9]);
			Assert.assertTrue("MN9 is silent in the reference", counts[mn9] > 20);
		}
	}

	/**
	 * Two replicas of the sugar circuit under the same schedule each emit the spikes Brian2 emits,
	 * so the batched sparse product keeps replicas of a real connectome apart.
	 */
	@Test(timeout = 600000)
	public void sugarCircuitReplicasEachMatchBrian2Spikes() throws IOException {
		assertMatchesBrian2(sugarCircuit(), SUGAR_CIRCUIT_BRIAN2_RESOURCE, 2);
	}

	/**
	 * Groups {@code (step, neuron)} events by neuron.
	 *
	 * @param events  the events, step and neuron interleaved, in step order
	 * @param neurons the number of neurons
	 * @return the steps of each neuron's events, in order
	 */
	protected static int[][] byNeuron(int[] events, int neurons) {
		return IntStream.range(0, neurons)
				.mapToObj(i -> IntStream.range(0, events.length / 2)
						.filter(e -> events[2 * e + 1] == i).map(e -> events[2 * e]).toArray())
				.toArray(int[][]::new);
	}

	/**
	 * Runs the network on a connectome with a number of replicas under a reference's kick
	 * schedule and synapse weight, and asserts that every replica emits the reference's spikes:
	 * each neuron the same number, each within one step of the reference's, and at most one in a
	 * thousand displaced at all. Brian2 integrates in FP64; an FP32 backend can put a membrane that
	 * the reference leaves a hair above threshold just below it, and the neuron then crosses one
	 * step later (on the sugar circuit, a NumPy FP64 run of the same step reproduces all 7917
	 * reference spikes and an FP32 run shifts exactly one neuron's spike at step 925 by one step).
	 * A run with fewer than a thousand spikes must therefore match exactly. The mean rates of one
	 * pass must be the reference's spike counts over the run. Neurons the reference silenced
	 * (its manifest's {@code silenced}, absent in a reference without silencing) are silenced in
	 * the network too, and their spikes are compared like every other.
	 *
	 * @param directory the connectome directory
	 * @param resource  the directory of the Brian2 reference, under the test resources
	 * @param replicas  the number of replicas
	 * @return the reference's spike count of each neuron
	 * @throws IOException if the connectome or the reference cannot be read
	 */
	protected int[] assertMatchesBrian2(File directory, String resource, int replicas) throws IOException {
		File reference = resourceDirectory(resource + "manifest.json");
		JsonNode manifest = json(reference, "manifest.json");
		int steps = manifest.get("steps").asInt();
		double synapseWeight = manifest.get("synapse_mv").asDouble();
		int[] driven = ints(manifest.get("driven"));
		int[] silenced = manifest.has("silenced") ? ints(manifest.get("silenced")) : new int[0];
		int[] counts = spikesPerNeuron(reference);

		try (NeuronConnectome connectome = NeuronConnectome.load(directory);
			 Brian2Events brian = brian2Events(reference, manifest)) {
			int n = connectome.getNeuronCount();
			CompressedRowTraversalOrdering schedule = brian.schedule(n);
			PackedCollection drive = new PackedCollection(shape(steps, n), 0, brian.getKickValues(), 0, schedule);
			ConnectomeNetwork network = new ConnectomeNetwork(connectome, drive,
					synapseWeight, replicas, 0.0, 0, driven);
			network.silence(silenced);
			SimulationRunner runner = network.getRunner();
			SimulationRunner.Recording spikes = runner.record(cp(network.getNeurons().getSpikes()), 1, steps);
			runner.run(steps);

			double[] actual = spikes.getBuffer().toArray();
			int[][] expected = byNeuron(brian.getSpikes(), n);
			int total = manifest.get("spikes").asInt();
			for (int r = 0; r < replicas; r++) {
				int replica = r;
				int[] events = IntStream.range(0, steps * n)
						.filter(i -> actual[((i / n) * replicas + replica) * n + i % n] != 0.0)
						.flatMap(i -> IntStream.of(i / n, i % n)).toArray();
				int[][] emitted = byNeuron(events, n);

				int shifted = 0;
				for (int i = 0; i < n; i++) {
					Assert.assertEquals("replica " + r + " spike count of neuron " + i,
							expected[i].length, emitted[i].length);
					for (int k = 0; k < expected[i].length; k++) {
						int offset = emitted[i][k] - expected[i][k];
						Assert.assertTrue("replica " + r + " neuron " + i + " spiked at step " + emitted[i][k]
								+ ", Brian2 at step " + expected[i][k], Math.abs(offset) <= 1);
						if (offset != 0) shifted++;
					}
				}

				log("replica=" + r + " brianSpikes=" + total + " shiftedSpikes=" + shifted);
				Assert.assertTrue(shifted + " spikes shifted by a step", shifted <= total / 1000);
			}

			double[] rates = network.meanRates(replicas, steps).evaluate().toArray();
			for (int i = 0; i < n; i++) {
				Assert.assertEquals("rate of neuron " + i, counts[i] * 1000.0 / (steps * ConnectomeNetwork.DT),
						rates[i], 1e-3);
			}

			network.destroy();
			schedule.getRowOffsets().destroy();
			schedule.getColumns().destroy();
			return counts;
		}
	}

	/**
	 * Reads the kick schedule and spike events of a Brian2 reference. A reference written with
	 * {@code brian2_reference.py --text} holds them in {@value #EVENTS_FILE} as integer arrays and
	 * leaves out the kick values, since every kick is the manifest's {@code kick_mv}; they are then
	 * built from it. Any other reference holds them in safetensors files read through a
	 * {@link StateDictionary}.
	 *
	 * @param reference the directory of the reference
	 * @param manifest  the reference's manifest
	 * @return the events, which the caller closes
	 * @throws IOException if the reference cannot be read
	 */
	protected Brian2Events brian2Events(File reference, JsonNode manifest) throws IOException {
		if (new File(reference, EVENTS_FILE).exists()) {
			JsonNode events = json(reference, EVENTS_FILE);
			int[] neurons = ints(events.get("kick_neurons"));
			PackedCollection values = c(manifest.get("kick_mv").asDouble())
					.repeat(neurons.length).reshape(shape(neurons.length)).evaluate();
			return new Brian2Events(ints(events.get("kick_offsets")), neurons,
					values, ints(events.get("spikes")), values);
		}

		StateDictionary brian = new StateDictionary(reference.getPath());
		try {
			return new Brian2Events(brian.require("kick_offsets").toIntArray(),
					brian.require("kick_neurons").toIntArray(), brian.require("kick_values"),
					brian.require("spikes").toIntArray(), brian);
		} catch (RuntimeException e) {
			brian.destroy();
			throw e;
		}
	}

	/**
	 * Reads a JSON array of integers.
	 *
	 * @param array the array
	 * @return its elements
	 */
	protected static int[] ints(JsonNode array) {
		return StreamSupport.stream(array.spliterator(), false).mapToInt(e -> e.asInt()).toArray();
	}

	/**
	 * The kick schedule of a Brian2 reference, in compressed rows by step, and the spikes that
	 * follow it as {@code (step, neuron)} events, flattened. Closing it releases the memory the
	 * kick values live in.
	 */
	protected static class Brian2Events implements AutoCloseable {
		/** The offset of each step's first kick, one more than the number of steps. */
		private final int[] kickOffsets;

		/** The neuron of each kick. */
		private final int[] kickNeurons;

		/** The membrane kick of each kick, in mV. */
		private final PackedCollection kickValues;

		/** The spikes, step and neuron interleaved, in step order. */
		private final int[] spikes;

		/** The owner of the kick values' memory, destroyed on close. */
		private final Destroyable owner;

		/**
		 * Creates the events of a reference.
		 *
		 * @param kickOffsets the offset of each step's first kick
		 * @param kickNeurons the neuron of each kick
		 * @param kickValues  the membrane kick of each kick
		 * @param spikes      the spikes as interleaved {@code (step, neuron)} events
		 * @param owner       the owner of the kick values' memory
		 */
		public Brian2Events(int[] kickOffsets, int[] kickNeurons, PackedCollection kickValues,
							int[] spikes, Destroyable owner) {
			this.kickOffsets = kickOffsets;
			this.kickNeurons = kickNeurons;
			this.kickValues = kickValues;
			this.spikes = spikes;
			this.owner = owner;
		}

		/**
		 * Returns the kick schedule as a sparse ordering of a {@code [steps, neurons]} drive.
		 *
		 * @param neurons the number of neurons
		 * @return the ordering, whose index collections the caller destroys
		 */
		public CompressedRowTraversalOrdering schedule(int neurons) {
			return CompressedRowTraversalOrdering.of(neurons, kickOffsets, kickNeurons);
		}

		/** Returns the membrane kick of each kick, in mV. */
		public PackedCollection getKickValues() { return kickValues; }

		/** Returns the spikes, step and neuron interleaved, in step order. */
		public int[] getSpikes() { return spikes; }

		/** Releases the memory the kick values live in. */
		@Override
		public void close() {
			owner.destroy();
		}
	}

	/**
	 * Neurons driven by a 150 Hz Poisson input fire close to that rate (a kick arriving on the
	 * step of a spike is cleared by the reset, so slightly below it), and with the model's synapse
	 * weight the synthetic connectome is too weak to carry their activity to any other neuron.
	 */
	@Test(timeout = 300000)
	public void poissonInputDrivesItsTargets() throws IOException {
		int[] stimulated = {0, 1, 2};
		try (NeuronConnectome connectome = NeuronConnectome.load(synthetic())) {
			ConnectomeNetwork network = new ConnectomeNetwork(connectome, 150.0, 11, stimulated);
			double[] rates = network.meanRates(5, 2000).evaluate().toArray();
			for (int i = 0; i < rates.length; i++) {
				if (i < stimulated.length) {
					Assert.assertEquals("neuron " + i, 147.0, rates[i], 30.0);
				} else {
					Assert.assertEquals("neuron " + i, 0.0, rates[i], 0.0);
				}
			}

			network.destroy();
		}
	}

	/** Without any input, every neuron stays at rest and the network is silent. */
	@Test(timeout = 300000)
	public void silentWithoutInput() throws IOException {
		try (NeuronConnectome connectome = NeuronConnectome.load(synthetic())) {
			ConnectomeNetwork network = new ConnectomeNetwork(connectome, 150.0, 0);
			double[] rates = network.meanRates(1, 2000).evaluate().toArray();
			for (int i = 0; i < rates.length; i++) {
				Assert.assertEquals("neuron " + i, 0.0, rates[i], 0.0);
			}

			network.destroy();
		}
	}

	/**
	 * The constructor rejects a Poisson seed outside its range and a negative rate as invalid
	 * arguments, so a caller cannot build a network that would draw from an invalid stream. The
	 * rejection releases the network state the constructor had already allocated rather than
	 * leaking it (see {@link ConnectomeNetwork}'s constructor cleanup).
	 */
	@Test(timeout = 300000)
	public void constructorRejectsInvalidPoissonArguments() throws IOException {
		try (NeuronConnectome connectome = NeuronConnectome.load(synthetic())) {
			assertConstructorRejected(connectome, 150.0, CounterRandom.SEED_LIMIT);
			assertConstructorRejected(connectome, 150.0, -1);
			assertConstructorRejected(connectome, -1.0, 0);
		}
	}

	/**
	 * Asserts that {@link ConnectomeNetwork}'s constructor rejects a Poisson rate and seed with an
	 * {@link IllegalArgumentException}.
	 *
	 * @param connectome the connectome
	 * @param rate       the Poisson rate in hertz
	 * @param seed       the Poisson seed
	 */
	private void assertConstructorRejected(NeuronConnectome connectome, double rate, int seed) {
		try {
			new ConnectomeNetwork(connectome, rate, seed).destroy();
			Assert.fail("Accepted rate " + rate + " and seed " + seed);
		} catch (IllegalArgumentException expected) {
			log("rejected=" + expected.getMessage());
		}
	}

	/**
	 * The constructor rejects a drive that does not have one column per neuron, and releases the
	 * state it allocated before reading the drive (the step counter and the delay line among it)
	 * rather than leaking it. A subclass records that state when the drive is read, since a
	 * constructor that throws never hands the network back.
	 */
	@Test(timeout = 300000)
	public void constructorRejectsMisShapedDriveAndReleasesState() throws IOException {
		try (NeuronConnectome connectome = NeuronConnectome.load(synthetic());
			 PackedCollection drive = new PackedCollection(shape(2, connectome.getNeuronCount() + 1))) {
			List<PackedCollection> allocated = new ArrayList<>();
			try {
				stateRecordingNetwork(connectome, drive, allocated).destroy();
				Assert.fail("Accepted a drive of " + drive.getShape());
			} catch (IllegalArgumentException expected) {
				log("rejected=" + expected.getMessage());
			}

			Assert.assertEquals(2, allocated.size());
			for (PackedCollection state : allocated) {
				Assert.assertTrue("State " + state.getShape() + " was not released", state.isDestroyed());
			}

			Assert.assertFalse("The caller's drive was released", drive.isDestroyed());
		}
	}

	/**
	 * Builds a two-replica {@link ConnectomeNetwork} that records the step counter and delay line
	 * it has allocated at the moment it reads its drive, so a test can check that a constructor
	 * which rejects the drive releases them. The subclass is anonymous because the constructor
	 * reads the drive before a named subclass could assign a field of its own, while the list an
	 * anonymous class captures is available from the start.
	 *
	 * @param connectome the connectome to simulate
	 * @param drive      the caller's drive, one row per step and one column per neuron
	 * @param allocated  the list that receives the allocated state
	 * @return the network, if the constructor accepts the drive
	 */
	private static ConnectomeNetwork stateRecordingNetwork(NeuronConnectome connectome, PackedCollection drive,
														   List<PackedCollection> allocated) {
		return new ConnectomeNetwork(connectome, drive, ConnectomeNetwork.SYNAPSE_WEIGHT, 2, 150.0, 0, 0) {
			@Override
			protected CollectionProducer scheduled(PackedCollection schedule) {
				allocated.add(getStep());
				allocated.add(getRing());
				return super.scheduled(schedule);
			}
		};
	}

	/**
	 * {@link ConnectomeNetwork#getStateMemLength()} counts every tensor the network allocates for
	 * itself and none of the caller's: with no drive of the caller's, one replica of {@code N}
	 * neurons holds the step counter and the Poisson seed (one element each), the targets
	 * ({@code replicas * N}), the delay line ({@code (delay + 1) * replicas * N}), the spike totals
	 * ({@code N}), the five neuron state vectors ({@code replicas * N} each) and the silent drive
	 * ({@code N}); a caller's drive is not counted, and the connectome never is. The Poisson rates
	 * ({@code replicas * N}) are counted too, and the silencing mask ({@code replicas * N}) once a
	 * neuron is silenced.
	 */
	@Test(timeout = 300000)
	public void stateMemLengthCountsEveryOwnedTensor() throws IOException {
		try (NeuronConnectome connectome = NeuronConnectome.load(synthetic())) {
			long n = connectome.getNeuronCount();
			int rows = (int) ((ConnectomeNetwork.DELAY + 1e-3 * ConnectomeNetwork.DT) / ConnectomeNetwork.DT) + 1;

			for (int replicas : new int[] {1, 3}) {
				ConnectomeNetwork network = new ConnectomeNetwork(connectome, replicas, 150.0, 0, 0);
				try {
					long count = replicas * n;
					Assert.assertEquals(rows, network.getRing().getShape().length(0));
					Assert.assertEquals("replicas=" + replicas,
							2 + count + count + rows * count + n + 5 * count + n, network.getStateMemLength());
					network.silence(1);
					Assert.assertEquals("replicas=" + replicas + " silenced",
							2 + 3 * count + rows * count + n + 5 * count + n, network.getStateMemLength());
				} finally {
					network.destroy();
				}
			}

			try (PackedCollection drive = new PackedCollection(shape(4, (int) n))) {
				ConnectomeNetwork network = new ConnectomeNetwork(connectome, drive,
						ConnectomeNetwork.SYNAPSE_WEIGHT, 1, 150.0, 0, 0);
				try {
					Assert.assertEquals(2 + n + n + rows * n + n + 5 * n, network.getStateMemLength());
				} finally {
					network.destroy();
				}
			}
		}
	}

	/**
	 * {@link ConnectomeNetwork#meanRates(int, long, int)} rejects a seed range whose later passes
	 * would run past {@link CounterRandom#SEED_LIMIT}, and does so before any state is cleared or
	 * any trial run, rather than throwing partway through after earlier passes have already mutated
	 * the network.
	 */
	@Test(timeout = 300000)
	public void meanRatesRejectsSeedRangeOverflow() throws IOException {
		try (NeuronConnectome connectome = NeuronConnectome.load(synthetic())) {
			ConnectomeNetwork network = new ConnectomeNetwork(connectome, 150.0, 0, 0);
			try {
				network.meanRates(2, 10, CounterRandom.SEED_LIMIT - 1);
				Assert.fail("Accepted a two-pass run whose second seed is past the limit");
			} catch (IllegalArgumentException expected) {
				log("rejected=" + expected.getMessage());
			} finally {
				network.destroy();
			}
		}
	}

	/**
	 * Destroying a network releases everything it allocated, including the buffers of the PDSL
	 * step layer it builds, while the connectome's weights, which belong to the caller, stay
	 * alive: their values are unchanged and a second network over the same connectome reproduces
	 * the first network's rates exactly.
	 */
	@Test(timeout = 300000)
	public void destroyReleasesStepLayerButNotConnectome() throws IOException {
		int replicas = 512;
		double synapseWeight = 40 * ConnectomeNetwork.SYNAPSE_WEIGHT;

		try (NeuronConnectome connectome = NeuronConnectome.load(synthetic())) {
			long count = (long) replicas * connectome.getNeuronCount();
			long countBytes = count * Hardware.getLocalHardware().getPrecision().bytes();
			double[] weights = connectome.getWeights().toArray();
			long before = allocatedMemory();

			ConnectomeNetwork network = new ConnectomeNetwork(connectome, null, synapseWeight,
					replicas, 150.0, 11, 0, 1, 2);
			double[] rates;
			try (PackedCollection result = network.meanRates(replicas, 200).evaluate()) {
				rates = result.toArray();
			}

			long inUse = allocatedMemory();
			long state = network.getStateMemLength() * Hardware.getLocalHardware().getPrecision().bytes();
			log("before=" + before + " inUse=" + inUse + " state=" + state);
			Assert.assertTrue("the network state was not allocated", inUse >= before + state);

			network.destroy();
			long destroyed = settledAllocatedMemory(before + countBytes / 2, 5000);
			log("destroyed=" + destroyed);
			Assert.assertTrue("destroying the network left " + (destroyed - before) + " bytes: " +
					describeAllocatedMemory(5), destroyed <= before + countBytes / 2);
			Reference.reachabilityFence(network);

			Assert.assertArrayEquals(weights, connectome.getWeights().toArray(), 0.0);
			ConnectomeNetwork second = new ConnectomeNetwork(connectome, null, synapseWeight,
					replicas, 150.0, 11, 0, 1, 2);
			try (PackedCollection result = second.meanRates(replicas, 200).evaluate()) {
				Assert.assertArrayEquals(rates, result.toArray(), 0.0);
			} finally {
				second.destroy();
			}
		}
	}
}
