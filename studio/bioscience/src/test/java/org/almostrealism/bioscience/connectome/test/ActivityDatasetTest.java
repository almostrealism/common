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
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.almostrealism.bioscience.connectome.ActivityDataset;
import org.almostrealism.bioscience.connectome.ConnectomeNetwork;
import org.almostrealism.bioscience.connectome.NeuronConnectome;
import org.almostrealism.bioscience.connectome.StimulusProtocol;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.optimize.ValueTarget;
import org.almostrealism.time.SimulationRunner;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;

/**
 * The simulated-activity dataset on the committed FlyWire 630 sugar circuit (451 neurons, the
 * neurons that fire in the authors' sugar experiment), under a randomised protocol over the 21
 * sugar gustatory receptor neurons split into three groups of seven in index order. The circuit
 * annotates no cell types, so the split is a declared partition, not a biological one. The tests
 * show that a dataset is a pure function of its seed, that its bins account for every spike, and
 * that it agrees with the network's own experiments: {@link ConnectomeNetwork#meanRates} for the
 * one protocol that method can express, a network given one replica's condition in every replica
 * for a randomised protocol, and the spikes of every step for bins of one step.
 */
public class ActivityDatasetTest extends NeuronConnectomeChecks {
	/** The number of steps of a bin in most tests: 5 ms. */
	public static final int BIN_STEPS = 50;

	/** The number of bins of a trial in most tests: a trial of 200 ms. */
	public static final int BINS = 40;

	/** The probability that a group is stimulated in a trial of the randomised protocol. */
	public static final double ACTIVE_PROBABILITY = 0.5;

	/** The lowest rate of a stimulated group of the randomised protocol, in hertz. */
	public static final double MIN_RATE = 50.0;

	/** The highest rate of a stimulated group of the randomised protocol, in hertz. */
	public static final double MAX_RATE = 200.0;

	/** The latest onset of the randomised protocol, in milliseconds. */
	public static final double MAX_ONSET = 50.0;

	/**
	 * Returns the randomised protocol over three groups of seven sugar neurons of a connectome.
	 *
	 * @param connectome the sugar circuit or a whole FlyWire 630 connectome
	 * @return the protocol
	 */
	public static StimulusProtocol randomised(NeuronConnectome connectome) {
		int[] sugar = connectome.indicesOf(ConnectomeNetworkDatasetTest.SUGAR);
		int[][] groups = IntStream.range(0, 3)
				.mapToObj(g -> Arrays.copyOfRange(sugar, 7 * g, 7 * (g + 1))).toArray(int[][]::new);
		return new StimulusProtocol(List.of("sugar_0", "sugar_1", "sugar_2"), groups,
				ACTIVE_PROBABILITY, MIN_RATE, MAX_RATE, MAX_ONSET);
	}

	/**
	 * Generates a dataset on a fresh network of the sugar circuit, recording every neuron, and
	 * releases the network.
	 *
	 * @param connectome the sugar circuit
	 * @param protocol   the protocol
	 * @param replicas   the replicas of the network
	 * @param binSteps   the steps of a bin
	 * @param bins       the bins of a trial
	 * @param trials     the trials
	 * @param seed       the seed
	 * @return the dataset
	 */
	private ActivityDataset generate(NeuronConnectome connectome, StimulusProtocol protocol, int replicas,
									 int binSteps, int bins, int trials, int seed) {
		ConnectomeNetwork network = new ConnectomeNetwork(connectome, replicas, 0.0, 0);
		try {
			ActivityDataset dataset = ActivityDataset.generate(network, protocol,
					IntStream.range(0, connectome.getNeuronCount()).toArray(), binSteps, bins, trials, seed);
			log("trials=" + trials + " replicas=" + replicas + " trialMs=" + binSteps * bins * ConnectomeNetwork.DT
					+ " wallMs=" + dataset.getWallMillis());
			return dataset;
		} finally {
			network.destroy();
		}
	}

	/**
	 * Two datasets generated with one seed are identical, collection for collection and byte for
	 * byte on disk (the manifests differ only in the recorded wall-clock time), and survive a
	 * round trip through the files; a dataset generated with another seed differs in its stimulus
	 * and its activity. The protocol draws a different condition for different trials, and no
	 * neuron fires in any bin that ends before the first onset of its trial.
	 */
	@Test(timeout = 600000)
	public void deterministicPerSeed() throws IOException {
		try (NeuronConnectome connectome = NeuronConnectome.load(sugarCircuit())) {
			StimulusProtocol protocol = randomised(connectome);
			ActivityDataset first = generate(connectome, protocol, 4, BIN_STEPS, BINS, 8, 11);
			ActivityDataset second = generate(connectome, protocol, 4, BIN_STEPS, BINS, 8, 11);
			ActivityDataset other = generate(connectome, protocol, 4, BIN_STEPS, BINS, 8, 12);

			for (String key : List.of(ActivityDataset.RATES, ActivityDataset.STIMULUS, ActivityDataset.ACTIVE,
					ActivityDataset.STIMULUS_RATES, ActivityDataset.ONSETS)) {
				Assert.assertArrayEquals(key, first.get(key).toArray(), second.get(key).toArray(), 0.0);
			}

			double[] rates = first.getRates().toArray();
			double[] stimulus = first.getStimulus().toArray();
			double spikes = Arrays.stream(rates).sum();
			log("spikeRateSum=" + spikes + " otherSeedSpikeRateSum=" + Arrays.stream(other.getRates().toArray()).sum());
			Assert.assertTrue("no neuron fired", spikes > 0);
			Assert.assertFalse("another seed gave the same activity",
					Arrays.equals(rates, other.getRates().toArray()));
			Assert.assertFalse("another seed gave the same stimulus",
					Arrays.equals(stimulus, other.getStimulus().toArray()));

			double[] active = first.get(ActivityDataset.ACTIVE).toArray();
			double[] rate = first.get(ActivityDataset.STIMULUS_RATES).toArray();
			double[] onsets = first.get(ActivityDataset.ONSETS).toArray();
			long conditions = IntStream.range(0, 8)
					.mapToObj(t -> Arrays.toString(Arrays.copyOfRange(rate, 3 * t, 3 * t + 3))).distinct().count();
			log("activeGroups=" + Arrays.stream(active).sum() + " of " + active.length
					+ " distinctConditions=" + conditions);
			Assert.assertTrue("only " + conditions + " distinct conditions in 8 trials", conditions > 4);
			assertDrawnWithin(protocol, active, rate, onsets);
			assertSilentBeforeOnset(active, onsets, rates, connectome.getNeuronCount());

			File a = Files.createTempDirectory("activity-a").toFile();
			File b = Files.createTempDirectory("activity-b").toFile();
			first.save(a);
			second.save(b);
			Assert.assertArrayEquals(Files.readAllBytes(new File(a, ActivityDataset.DATA_FILE).toPath()),
					Files.readAllBytes(new File(b, ActivityDataset.DATA_FILE).toPath()));
			JsonNode manifestA = json(a, ActivityDataset.MANIFEST_FILE);
			JsonNode manifestB = json(b, ActivityDataset.MANIFEST_FILE);
			((ObjectNode) manifestA).remove("wall_ms");
			((ObjectNode) manifestB).remove("wall_ms");
			Assert.assertEquals(manifestA, manifestB);
			Assert.assertEquals(connectome.getChecksum(), manifestA.get("connectome_sha256").asText());
			Assert.assertEquals(11, manifestA.get("seed").asInt());

			StateDictionary loaded = new StateDictionary(a.getPath());
			Assert.assertArrayEquals(rates, loaded.require(ActivityDataset.RATES).toArray(), 1e-3);
			Assert.assertArrayEquals(stimulus, loaded.require(ActivityDataset.STIMULUS).toArray(), 1e-3);
			loaded.destroy();

			first.destroy();
			second.destroy();
			other.destroy();
		}
	}

	/**
	 * Asserts that every drawn condition lies within the protocol's distribution: activity 0 or
	 * 1, the rate of a stimulated group in the declared interval and zero otherwise, and the
	 * onset a whole step no later than the latest.
	 *
	 * @param protocol the protocol
	 * @param active   the activity of each group of each trial
	 * @param rates    the rate of each group of each trial
	 * @param onsets   the onset of each group of each trial
	 */
	private static void assertDrawnWithin(StimulusProtocol protocol, double[] active, double[] rates, double[] onsets) {
		for (int i = 0; i < active.length; i++) {
			Assert.assertTrue(active[i] == 0.0 || active[i] == 1.0);
			if (active[i] == 0.0) {
				Assert.assertEquals(0.0, rates[i], 0.0);
				Assert.assertEquals(0.0, onsets[i], 0.0);
			} else {
				Assert.assertTrue("rate " + rates[i], rates[i] >= protocol.getMinRate() - 1e-3
						&& rates[i] < protocol.getMaxRate() + 1e-3);
				Assert.assertTrue("onset " + onsets[i], onsets[i] >= 0
						&& onsets[i] <= protocol.getMaxOnsetSteps() && onsets[i] == Math.floor(onsets[i]));
			}
		}
	}

	/**
	 * Asserts that no neuron fires in a bin that ends no later than the first onset of its trial,
	 * since the circuit is silent without input, and that a trial with no stimulated group is
	 * silent throughout.
	 *
	 * @param active  the activity of each of 3 groups of each trial
	 * @param onsets  the onset of each group of each trial, in steps
	 * @param rates   the binned rates, {@code [trials, BINS, neurons]}
	 * @param neurons the number of recorded neurons
	 */
	private static void assertSilentBeforeOnset(double[] active, double[] onsets, double[] rates, int neurons) {
		int trials = active.length / 3;
		for (int t = 0; t < trials; t++) {
			int trial = t;
			double first = IntStream.range(0, 3).filter(g -> active[3 * trial + g] == 1.0)
					.mapToDouble(g -> onsets[3 * trial + g]).min().orElse(Double.MAX_VALUE);
			for (int b = 0; b < BINS && (b + 1) * BIN_STEPS <= first; b++) {
				int offset = (t * BINS + b) * neurons;
				double sum = Arrays.stream(rates, offset, offset + neurons).sum();
				Assert.assertEquals("trial " + t + " bin " + b + " precedes the first onset " + first, 0.0, sum, 0.0);
			}
		}
	}

	/**
	 * The binned counts of every recorded neuron of every trial of the last pass sum to that
	 * neuron's spike count at the end of the trial, as the network's neurons count it.
	 */
	@Test(timeout = 600000)
	public void binsSumToSpikeCounts() throws IOException {
		try (NeuronConnectome connectome = NeuronConnectome.load(sugarCircuit())) {
			int n = connectome.getNeuronCount();
			int replicas = 3;
			int trials = 6;
			int[] recorded = IntStream.range(0, n).filter(i -> i % 2 == 0).toArray();
			ConnectomeNetwork network = new ConnectomeNetwork(connectome, replicas, 0.0, 0);
			ActivityDataset dataset = ActivityDataset.generate(network, randomised(connectome),
					recorded, BIN_STEPS, BINS, trials, 5);

			double[] counts = network.getNeurons().getSpikeCounts().toArray();
			double[] rates = dataset.getRates().toArray();
			double binSeconds = BIN_STEPS * ConnectomeNetwork.DT * 1e-3;
			int c = recorded.length;
			double total = 0;
			for (int r = 0; r < replicas; r++) {
				int trial = trials - replicas + r;
				for (int j = 0; j < c; j++) {
					double sum = 0;
					for (int b = 0; b < BINS; b++) {
						sum += rates[(trial * BINS + b) * c + j] * binSeconds;
					}

					Assert.assertEquals("trial " + trial + " neuron " + recorded[j],
							counts[r * n + recorded[j]], sum, 1e-3);
					total += sum;
				}
			}

			log("lastPassSpikes=" + total);
			Assert.assertTrue("no recorded neuron fired", total > 0);
			dataset.destroy();
			network.destroy();
		}
	}

	/**
	 * Under the one protocol {@link ConnectomeNetwork#meanRates} expresses (all 21 sugar neurons at
	 * 200 Hz from the first step, varied only by seed) the binned rates, averaged over bins and
	 * trials, equal {@code meanRates} for the same trials and seeds.
	 */
	@Test(timeout = 600000)
	public void fixedProtocolMatchesMeanRates() throws IOException {
		try (NeuronConnectome connectome = NeuronConnectome.load(sugarCircuit())) {
			int n = connectome.getNeuronCount();
			int[] sugar = connectome.indicesOf(ConnectomeNetworkDatasetTest.SUGAR);
			StimulusProtocol fixed = new StimulusProtocol(List.of("sugar"), new int[][] { sugar },
					1.0, 200.0, 200.0, 0.0);
			int replicas = 4;
			int trials = 8;
			int seed = 3;
			ActivityDataset dataset = generate(connectome, fixed, replicas, BIN_STEPS, BINS, trials, seed);

			ConnectomeNetwork reference = new ConnectomeNetwork(connectome, replicas, 200.0, 0, sugar);
			double[] expected = reference.meanRates(trials, (long) BIN_STEPS * BINS, seed).evaluate().toArray();
			reference.destroy();

			double[] rates = dataset.getRates().toArray();
			double[] mean = new double[n];
			for (int i = 0; i < rates.length; i++) {
				mean[i % n] += rates[i] / (trials * BINS);
			}

			Assert.assertTrue(Arrays.stream(dataset.getStimulus().toArray()).allMatch(v -> v == 200.0));
			Assert.assertArrayEquals(expected, mean, 1e-3);
			int mn9 = connectome.indexOf(ConnectomeNetworkDatasetTest.MN9);
			log("mn9MeanRate=" + mean[mn9] + " meanRates=" + expected[mn9]);
			Assert.assertTrue("MN9 is silent", expected[mn9] > 0);
			dataset.destroy();
		}
	}

	/**
	 * Under the randomised protocol every replica receives its own condition, and each replica's
	 * activity equals that of the same replica of a network in which every replica is given that
	 * condition (the same set, rates and onsets) with the same seed, so the replicas draw the same
	 * Poisson kicks and any difference would be conditions leaking between replicas.
	 */
	@Test(timeout = 600000)
	public void replicaConditionsMatchUniformRuns() throws IOException {
		try (NeuronConnectome connectome = NeuronConnectome.load(sugarCircuit())) {
			int n = connectome.getNeuronCount();
			int replicas = 3;
			int seed = 2;
			long steps = (long) BIN_STEPS * BINS;
			StimulusProtocol protocol = randomised(connectome);
			ActivityDataset dataset = generate(connectome, protocol, replicas, BIN_STEPS, BINS, replicas, seed);
			double[] rates = dataset.getRates().toArray();
			double[] conditions = dataset.get(ActivityDataset.STIMULUS_RATES).toArray();
			long distinct = IntStream.range(0, replicas)
					.mapToObj(r -> Arrays.toString(Arrays.copyOfRange(conditions, 3 * r, 3 * r + 3))).distinct().count();
			log("conditions=" + Arrays.toString(conditions));
			Assert.assertEquals("the replicas were not given distinct conditions", replicas, distinct);

			ConnectomeNetwork drawn = new ConnectomeNetwork(connectome, replicas, 0.0, 0);
			StimulusProtocol.Draw draw = protocol.stimulate(drawn);
			draw.setSeed(seed);
			PackedCollection neuronRates = draw.neuronRates().evaluate();
			PackedCollection neuronOnsets = draw.neuronOnsets().evaluate();

			for (int r = 0; r < replicas; r++) {
				ConnectomeNetwork uniform = new ConnectomeNetwork(connectome, replicas, 0.0, seed);
				uniform.stimulateReplicas(row(neuronRates, r, replicas, n), row(neuronOnsets, r, replicas, n));
				uniform.getRunner().run(steps);
				double[] counts = uniform.getNeurons().getSpikeCounts().toArray();

				double total = 0;
				for (int i = 0; i < n; i++) {
					double sum = 0;
					for (int b = 0; b < BINS; b++) {
						sum += rates[(r * BINS + b) * n + i] * BIN_STEPS * ConnectomeNetwork.DT * 1e-3;
					}

					Assert.assertEquals("replica " + r + " neuron " + i, counts[r * n + i], sum, 1e-3);
					total += sum;
				}

				log("replica=" + r + " spikes=" + total);
				uniform.destroy();
			}

			neuronRates.destroy();
			neuronOnsets.destroy();
			draw.destroy();
			drawn.destroy();
			dataset.destroy();
		}
	}

	/**
	 * Returns one replica's row of a per-replica collection, repeated for every replica.
	 *
	 * @param values   the {@code [replicas * n]} values
	 * @param replica  the replica
	 * @param replicas the number of replicas
	 * @param n        the number of neurons
	 * @return a producer of the {@code [replicas * n]} repeated row
	 */
	private CollectionProducer row(PackedCollection values, int replica, int replicas, int n) {
		return cp(values).reshape(shape(replicas, n)).subset(shape(1, n), replica, 0).reshape(shape(n))
				.traverse(0).repeat(replicas).reshape(shape(replicas * n));
	}

	/**
	 * With bins of a single step, the binned counts equal the spikes recorded step by step from a
	 * network given the same protocol and seed.
	 */
	@Test(timeout = 600000)
	public void singleStepBinsMatchStepwiseSpikes() throws IOException {
		try (NeuronConnectome connectome = NeuronConnectome.load(sugarCircuit())) {
			int n = connectome.getNeuronCount();
			int replicas = 3;
			int steps = 600;
			int seed = 9;
			StimulusProtocol protocol = randomised(connectome);
			ActivityDataset dataset = generate(connectome, protocol, replicas, 1, steps, replicas, seed);
			double[] rates = dataset.getRates().toArray();

			ConnectomeNetwork network = new ConnectomeNetwork(connectome, replicas, 0.0, 0);
			StimulusProtocol.Draw draw = protocol.stimulate(network);
			draw.setSeed(seed);
			network.getPoisson().setSeed(seed);
			SimulationRunner runner = network.getRunner();
			SimulationRunner.Recording spikes = runner.record(cp(network.getNeurons().getSpikes()), 1, steps);
			runner.run(steps);
			double[] stepwise = spikes.getBuffer().toArray();

			int total = 0;
			for (int r = 0; r < replicas; r++) {
				for (int k = 0; k < steps; k++) {
					for (int i = 0; i < n; i++) {
						double count = rates[(r * steps + k) * n + i] * ConnectomeNetwork.DT * 1e-3;
						double expected = stepwise[(k * replicas + r) * n + i];
						Assert.assertEquals("replica " + r + " step " + k + " neuron " + i, expected, count, 1e-4);
						total += (int) expected;
					}
				}
			}

			log("spikes=" + total);
			Assert.assertTrue("no neuron fired", total > 0);
			draw.destroy();
			network.destroy();
			dataset.destroy();
		}
	}

	/**
	 * A neuron that is both in a stimulated set and driven by a positive per-replica rate is
	 * exempt from its refractory period exactly once: after it spikes its refractory countdown is
	 * zero, never the negative period a doubled exemption mask would give it, while a neuron
	 * that is driven neither way keeps the full refractory period.
	 */
	@Test(timeout = 600000)
	public void stimulatedSetOverlappingReplicaRatesStaysExempt() throws IOException {
		try (NeuronConnectome connectome = NeuronConnectome.load(sugarCircuit())) {
			int n = connectome.getNeuronCount();
			int replicas = 2;
			int steps = 400;
			int[] sugar = connectome.indicesOf(ConnectomeNetworkDatasetTest.SUGAR);
			ConnectomeNetwork network = new ConnectomeNetwork(connectome, replicas, MAX_RATE, 3, sugar);

			CollectionProducer neuronRates = connectome.mask(sugar).multiply(c(MAX_RATE))
					.traverse(0).repeat(replicas).reshape(shape(replicas * n));
			PackedCollection neuronOnsets = new PackedCollection(shape(replicas * n));
			neuronOnsets.clear();

			network.stimulateReplicas(neuronRates, cp(neuronOnsets));
			SimulationRunner runner = network.getRunner();
			SimulationRunner.Recording refractory = runner.record(cp(network.getNeurons().getRefractory()), 1, steps);
			SimulationRunner.Recording spikes = runner.record(cp(network.getNeurons().getSpikes()), 1, steps);
			runner.run(steps);
			double[] countdowns = refractory.getBuffer().toArray();
			double[] fired = spikes.getBuffer().toArray();

			int exemptSpikes = 0;
			int heldSpikes = 0;
			for (int k = 0; k < steps; k++) {
				for (int j = 0; j < replicas * n; j++) {
					int index = k * replicas * n + j;
					Assert.assertTrue("step " + k + " neuron " + j + " countdown " + countdowns[index],
							countdowns[index] >= 0.0);
					if (fired[index] < 0.5) continue;

					int neuron = j % n;
					boolean driven = Arrays.stream(sugar).anyMatch(i -> i == neuron);
					if (driven) {
						Assert.assertEquals("driven neuron " + j + " at step " + k, 0.0, countdowns[index], 0.0);
						exemptSpikes++;
					} else {
						Assert.assertEquals("undriven neuron " + j + " at step " + k,
								network.getNeurons().getRefractorySteps(), countdowns[index], 0.0);
						heldSpikes++;
					}
				}
			}

			log("exemptSpikes=" + exemptSpikes + " heldSpikes=" + heldSpikes);
			Assert.assertTrue("no driven neuron fired", exemptSpikes > 0);
			Assert.assertTrue("no undriven neuron fired", heldSpikes > 0);
			neuronOnsets.destroy();
			network.destroy();
		}
	}

	/**
	 * A protocol rejects overlapping groups and rates above one kick per step, and a network
	 * rejects per-replica stimulation once it has been built.
	 */
	@Test(timeout = 300000)
	public void rejectsInvalidProtocols() throws IOException {
		assertRejected(IllegalArgumentException.class, "overlapping groups", () -> new StimulusProtocol(
				List.of("a", "b"), new int[][] { {0, 1}, {1, 2} }, 0.5, 10.0, 20.0, 0.0));
		assertRejected(IllegalArgumentException.class, "a rate above one kick per step", () -> new StimulusProtocol(
				List.of("a"), new int[][] { {0} }, 0.5, 10.0, 20000.0, 0.0));
		assertRejected(IllegalArgumentException.class, "a probability above one", () -> new StimulusProtocol(
				List.of("a"), new int[][] { {0} }, 1.5, 10.0, 20.0, 0.0));

		try (NeuronConnectome connectome = NeuronConnectome.load(sugarCircuit())) {
			ConnectomeNetwork network = new ConnectomeNetwork(connectome, 2, 0.0, 0);
			network.getRunner();
			assertRejected(IllegalStateException.class, "a protocol installed in a built network",
					() -> randomised(connectome).stimulate(network));
			network.destroy();
		}
	}

	/**
	 * Asserts that a call fails with an exception of a given type.
	 *
	 * @param type        the type of the exception
	 * @param description what the call does wrong
	 * @param call        the call
	 */
	private void assertRejected(Class<? extends RuntimeException> type, String description, Runnable call) {
		try {
			call.run();
			Assert.fail("Accepted " + description);
		} catch (RuntimeException e) {
			Assert.assertTrue(description + " threw " + e, type.isInstance(e));
			log("rejected=" + e.getMessage());
		}
	}

	/**
	 * As a dataset of value targets, the activity yields one pair per trial in trial order: the
	 * trial's per-bin stimulus as the input and its binned rates as the expected output, each
	 * holding exactly that trial's slice of the dataset's collections.
	 */
	@Test(timeout = 600000)
	public void trialsAsValueTargets() throws IOException {
		try (NeuronConnectome connectome = NeuronConnectome.load(sugarCircuit());
			 ActivityDataset dataset = generate(connectome, randomised(connectome), 2, BIN_STEPS, 4, 4, 5)) {
			int n = connectome.getNeuronCount();
			int g = 3;
			double[] rates = dataset.getRates().toArray();
			double[] stimulus = dataset.getStimulus().toArray();
			Assert.assertEquals(4, dataset.getTrialCount());

			int t = 0;
			for (ValueTarget<PackedCollection> target : dataset) {
				Assert.assertEquals(shape(4, g), target.getInput().getShape());
				Assert.assertEquals(shape(4, n), target.getExpectedOutput().getShape());
				Assert.assertArrayEquals(Arrays.copyOfRange(stimulus, t * 4 * g, (t + 1) * 4 * g),
						target.getInput().toArray(), 0.0);
				Assert.assertArrayEquals(Arrays.copyOfRange(rates, t * 4 * n, (t + 1) * 4 * n),
						target.getExpectedOutput().toArray(), 0.0);
				t++;
			}

			Assert.assertEquals(4, t);
		}
	}
}
