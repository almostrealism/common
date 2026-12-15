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

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.almostrealism.compute.ComputeRequirement;
import org.almostrealism.bioscience.connectome.ConnectomeNetwork;
import org.almostrealism.bioscience.connectome.NeuronConnectome;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestProperties;
import org.almostrealism.util.TestUtils;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.function.DoubleUnaryOperator;
import java.util.stream.IntStream;
import java.util.stream.StreamSupport;

/**
 * The shuffled-connectome control of Shiu et al. (2024) on FlyWire 630: the sugar experiment that
 * activates MN9 on the real connectome must not activate it on connectomes whose weights are
 * shuffled. The experiment is the one {@link ConnectomeNetworkDatasetTest#sugar100Hz()} runs: the
 * 21 sugar gustatory receptor neurons of the paper driven at 100 Hz, for the trials of the 100 Hz
 * Brian2 reference, every trial a replica of one pass.
 *
 * <p>The numbers below were fixed before any run, as the plan of this control states them:</p>
 * <ul>
 *   <li><b>Sample.</b> {@link #SHUFFLES} weight shuffles, seeds 0 to 99, matching the paper's
 *       denominator, and {@link #REAL_RUNS} runs of the real connectome that differ only in the
 *       Poisson seed (seeds 0 to 9). Every shuffled run uses Poisson seed 0, so it differs from
 *       real run 0 only in its wiring.</li>
 *   <li><b>Activated.</b> A run activates MN9 when MN9's trial-averaged rate is at least
 *       {@link #ACTIVATION_FRACTION} of its rate in the real-connectome Brian2 reference at 100 Hz,
 *       the relative scale of the MaleCNS selectivity control
 *       ({@link ConnectomeNetworkDatasetTest#MALE_CNS_CONTROL_FRACTION}).</li>
 *   <li><b>Pass.</b> MN9 is activated in every real run and in at most
 *       {@link #SHUFFLED_ACTIVATION_LIMIT} shuffled runs. Were the true shuffled rate the paper's
 *       1%, six or more activations of 100 would occur with probability below 0.1%. A count above
 *       the bound is a finding to report and investigate, never a bound to raise.</li>
 *   <li><b>Report.</b> The number of activated shuffled runs with its 95% (Clopper-Pearson)
 *       binomial interval, and the distribution of MN9's rate over the shuffles, logged as
 *       {@code activatedShuffles=}, {@code interval95=} and {@code mn9ShuffledRates=}. The
 *       degree-preserving shuffle is run and reported the same way; the paper has no figure for it,
 *       so it has no pass bound.</li>
 * </ul>
 *
 * <p>The shuffles are written by {@code connectome_csr.py --dataset flywire-630 --shuffle <mode>
 * --seed <s>} into {@code <mode>-<s>} directories of {@link #SHUFFLES_PROPERTY} (by default
 * {@link #SHUFFLES_DIRECTORY}). At about 6 minutes an experiment on Metal, the full weight control
 * takes about 11 hours and the degree report about 10, so these tests are long-running and excluded
 * from the pipeline profile; a missing dataset fails them on every host.
 * {@link #weightShuffleSample()} runs the same experiment on {@link #SAMPLE_REAL_RUNS} real run and
 * {@link #SAMPLE_SHUFFLES} shuffles, in about 25 minutes.</p>
 */
public class ConnectomeShuffleDatasetTest extends NeuronConnectomeChecks {
	/** The property or environment variable naming the directory of the FlyWire 630 shuffles. */
	public static final String SHUFFLES_PROPERTY = "AR_FLYWIRE_630_SHUFFLES";

	/** The directory of the FlyWire 630 shuffles when {@link #SHUFFLES_PROPERTY} is not set. */
	public static final String SHUFFLES_DIRECTORY = DERIVED + "/flywire/csr-630-shuffles";

	/** The Poisson rate of the sugar input, in hertz. */
	public static final int RATE = 100;

	/** The number of shuffles of each mode, seeds 0 to {@code SHUFFLES - 1}. */
	public static final int SHUFFLES = 100;

	/** The number of runs of the real connectome, Poisson seeds 0 to {@code REAL_RUNS - 1}. */
	public static final int REAL_RUNS = 10;

	/** The fraction of MN9's Brian2 reference rate at which a run counts as activating MN9. */
	public static final double ACTIVATION_FRACTION = 0.05;

	/** The most weight-shuffled runs of {@link #SHUFFLES} that may activate MN9. */
	public static final int SHUFFLED_ACTIVATION_LIMIT = 5;

	/** The number of real runs of {@link #weightShuffleSample()}. */
	public static final int SAMPLE_REAL_RUNS = 1;

	/** The number of weight shuffles of {@link #weightShuffleSample()}, seeds 0 to 2. */
	public static final int SAMPLE_SHUFFLES = 3;

	/**
	 * The most of the {@link #SAMPLE_SHUFFLES} shuffles of {@link #weightShuffleSample()} that may
	 * activate MN9. It keeps the guarantee of {@link #SHUFFLED_ACTIVATION_LIMIT}: were the true
	 * shuffled rate 1%, two or more activations of 3 would occur with probability 0.03%, below
	 * 0.1%, while one would occur 3% of the time.
	 */
	public static final int SAMPLE_SHUFFLED_ACTIVATION_LIMIT = 1;

	/** The Poisson seed of every shuffled run. */
	public static final int SHUFFLED_POISSON_SEED = 0;

	/**
	 * The entries of {@code connectome.json} a shuffle shares with the real FlyWire 630 connectome:
	 * its dataset, source and source checksums, edge filter and sign rule, the neuron, edge,
	 * synapse, excitatory-edge, inhibitory-edge and inhibitory-neuron totals, and the largest
	 * in-degree, all of which a shuffle of either mode preserves.
	 */
	private static final String[] PROVENANCE_KEYS = {
			"dataset", "source", "source_sha256", "neurons_rule", "sign", "min_count",
			"neurons", "edges", "synapses", "excitatory_edges", "inhibitory_edges",
			"inhibitory_neurons", "max_in_degree"
	};

	/** The weight shuffle stays below its bound over the full sample. */
	@Test(timeout = 86400000)
	@TestDepth(2)
	@TestProperties(longRunning = true, excludeProfiles = TestUtils.PIPELINE)
	public void weightShuffleControl() throws IOException {
		assertShuffleControl("weights", REAL_RUNS, SHUFFLES, SHUFFLED_ACTIVATION_LIMIT);
	}

	/** The weight shuffle on one real run and three shuffles: the control within one test run. */
	@Test(timeout = 2400000)
	@TestDepth(2)
	@TestProperties(longRunning = true, excludeProfiles = TestUtils.PIPELINE)
	public void weightShuffleSample() throws IOException {
		assertShuffleControl("weights", SAMPLE_REAL_RUNS, SAMPLE_SHUFFLES, SAMPLE_SHUFFLED_ACTIVATION_LIMIT);
	}

	/**
	 * The degree-preserving shuffle over the full sample, reported as the weight shuffle is. The
	 * paper has no figure for it, so there is no pass bound: only the shuffles' provenance and a
	 * finite, non-negative MN9 rate in every run are asserted.
	 */
	@Test(timeout = 86400000)
	@TestDepth(2)
	@TestProperties(longRunning = true, excludeProfiles = TestUtils.PIPELINE)
	public void degreeShuffleReport() throws IOException {
		Experiment experiment = new Experiment();
		double[] rates = experiment.shuffledRates("degree", SHUFFLES);
		reportShuffles(experiment, "degree", rates);
		for (int seed = 0; seed < rates.length; seed++) {
			Assert.assertTrue("degree shuffle " + seed + ": MN9 rate " + rates[seed],
					Double.isFinite(rates[seed]) && rates[seed] >= 0);
		}
	}

	/**
	 * Runs the real connectome and its shuffles, reports the shuffled outcome, and asserts that MN9
	 * is activated in every real run and in at most {@code limit} shuffled runs.
	 *
	 * @param mode     the shuffle mode
	 * @param realRuns the number of real runs, Poisson seeds 0 to {@code realRuns - 1}
	 * @param shuffles the number of shuffles, seeds 0 to {@code shuffles - 1}
	 * @param limit    the most shuffled runs that may activate MN9
	 * @throws IOException if a connectome or the reference cannot be read
	 */
	protected void assertShuffleControl(String mode, int realRuns, int shuffles, int limit) throws IOException {
		Experiment experiment = new Experiment();
		double[] real = experiment.realRates(realRuns);
		double[] shuffled = experiment.shuffledRates(mode, shuffles);
		int activated = reportShuffles(experiment, mode, shuffled);

		for (int run = 0; run < real.length; run++) {
			Assert.assertTrue("real run " + run + ": MN9 rate " + real[run] + " is below the activation threshold "
					+ experiment.threshold(), experiment.activates(real[run]));
		}
		Assert.assertTrue(activated + " of " + shuffles + " " + mode + "-shuffled runs activate MN9, more than "
				+ limit, activated <= limit);
	}

	/**
	 * Logs the count of shuffled runs that activate MN9, its 95% binomial interval, and the
	 * distribution of MN9's rate over the shuffles.
	 *
	 * @param experiment the experiment
	 * @param mode       the shuffle mode
	 * @param rates      MN9's rate in each shuffled run
	 * @return the number of shuffled runs that activate MN9
	 */
	private int reportShuffles(Experiment experiment, String mode, double[] rates) {
		ActivationCount count = new ActivationCount(experiment, rates);
		double[] interval = count.interval95();
		double[] sorted = rates.clone();
		Arrays.sort(sorted);
		log("shuffleMode=" + mode + " shuffles=" + rates.length + " activatedShuffles=" + count.activated
				+ " interval95=[" + interval[0] + ", " + interval[1] + "] threshold=" + experiment.threshold());
		log("mn9ShuffledRates=" + Arrays.toString(sorted) + " median=" + sorted[sorted.length / 2]);
		return count.activated;
	}

	/**
	 * The FlyWire 630 sugar experiment at {@link #RATE} as its Brian2 reference describes it, with
	 * MN9's reference rate and the threshold derived from it.
	 */
	private class Experiment {
		/** The stimulated indices of the reference. */
		private final int[] stimulated;

		/** The stimulated body ids of the reference. */
		private final long[] stimulatedIds;

		/** The number of trials, run at once as replicas. */
		private final int trials;

		/** The number of steps of one trial. */
		private final int steps;

		/** The synaptic potential of one synapse the reference ran with, in millivolts. */
		private final double synapseWeight;

		/** MN9's rate in the Brian2 reference. */
		private final double referenceRate;

		/** The {@code connectome.json} of the real FlyWire 630 connectome every shuffle must match. */
		private final JsonObject provenance;

		/**
		 * Reads the Brian2 reference, failing the test when it is absent.
		 *
		 * @throws IOException if the reference cannot be read
		 */
		Experiment() throws IOException {
			String name = "sugarR_630_" + RATE + "Hz";
			File reference = new File(requireResourceIn(ConnectomeNetworkDatasetTest.REFERENCE_PROPERTY,
					DERIVED + "/flywire/brian2-reference", name + "/rates.safetensors",
					ComputeRequirement.GPU, ComputeRequirement.CPU), name);
			JsonObject manifest = json(reference, "manifest.json").getAsJsonObject();
			Assert.assertEquals(RATE, manifest.get("rate_hz").getAsDouble(), 0.0);
			stimulated = StreamSupport.stream(manifest.getAsJsonArray("stimulated_indices").spliterator(), false)
					.mapToInt(JsonElement::getAsInt).toArray();
			stimulatedIds = StreamSupport.stream(manifest.getAsJsonArray("stimulated").spliterator(), false)
					.mapToLong(e -> Long.parseLong(e.getAsString())).toArray();
			trials = manifest.get("trials").getAsInt();
			steps = (int) Math.round(manifest.get("duration_s").getAsDouble() * 1000 / ConnectomeNetwork.DT);
			synapseWeight = synapseWeight(manifest);
			provenance = json(flywire630(), METADATA_FILE).getAsJsonObject();
			Assert.assertEquals("flywire-630", provenance.get("dataset").getAsString());

			try (NeuronConnectome connectome = NeuronConnectome.load(flywire630());
				 StateDictionary brian = new StateDictionary(reference.getPath())) {
				Assert.assertArrayEquals("stimulated body ids", stimulatedIds,
						IntStream.of(stimulated).mapToLong(connectome::getBodyId).toArray());
				referenceRate = brian.get("rates").toArray()[connectome.indicesOf(ConnectomeNetworkDatasetTest.MN9)[0]];
			}
			log("mn9ReferenceRate=" + referenceRate + " threshold=" + threshold());
			Assert.assertTrue("MN9 reference rate " + referenceRate, referenceRate > 0);
		}

		/** Returns the rate at or above which a run activates MN9. */
		double threshold() { return ACTIVATION_FRACTION * referenceRate; }

		/**
		 * Returns whether a rate of MN9 counts as activation.
		 *
		 * @param rate MN9's trial-averaged rate in hertz
		 * @return whether it reaches {@link #threshold()}
		 */
		boolean activates(double rate) { return rate >= threshold(); }

		/**
		 * Runs the real connectome with Poisson seeds 0 to {@code runs - 1}.
		 *
		 * @param runs the number of runs
		 * @return MN9's rate in each run
		 * @throws IOException if the connectome cannot be read
		 */
		double[] realRates(int runs) throws IOException {
			File directory = flywire630();
			try (NeuronConnectome connectome = NeuronConnectome.load(directory)) {
				ConnectomeNetwork network = network(connectome);
				double[] rates = new double[runs];
				for (int run = 0; run < runs; run++) {
					rates[run] = mn9Rate(connectome, network, run, "real poissonSeed=" + run);
				}
				network.destroy();
				return rates;
			}
		}

		/**
		 * Runs the shuffles of a mode with seeds 0 to {@code count - 1}, each with Poisson seed
		 * {@link #SHUFFLED_POISSON_SEED}, after checking that each was written from FlyWire 630 by
		 * that mode and seed.
		 *
		 * @param mode  the shuffle mode
		 * @param count the number of shuffles
		 * @return MN9's rate in each shuffled run
		 * @throws IOException if a shuffle cannot be read
		 */
		double[] shuffledRates(String mode, int count) throws IOException {
			File[] directories = new File[count];
			for (int seed = 0; seed < count; seed++) {
				directories[seed] = shuffle(mode, seed);
			}

			double[] rates = new double[count];
			for (int seed = 0; seed < count; seed++) {
				try (NeuronConnectome connectome = NeuronConnectome.load(directories[seed])) {
					Assert.assertArrayEquals("stimulated body ids", stimulatedIds,
							IntStream.of(stimulated).mapToLong(connectome::getBodyId).toArray());
					ConnectomeNetwork network = network(connectome);
					rates[seed] = mn9Rate(connectome, network, SHUFFLED_POISSON_SEED,
							"shuffleMode=" + mode + " shuffleSeed=" + seed);
					network.destroy();
				}
			}
			return rates;
		}

		/**
		 * Returns the directory of one shuffle, failing the test when it is absent or was not
		 * written from FlyWire 630 by the given mode and seed. A shuffle preserves the edge count
		 * and the multiset of signed entries, so its {@link #PROVENANCE_KEYS} must equal those of
		 * the real connectome, and its stored tensors must agree with its own totals; a shuffle of
		 * a different source, filter or connectome fails here.
		 *
		 * @param mode the shuffle mode
		 * @param seed the shuffle seed
		 * @return the directory
		 * @throws IOException if its metadata cannot be read
		 */
		private File shuffle(String mode, int seed) throws IOException {
			String name = mode + "-" + seed;
			File directory = new File(requireResourceIn(SHUFFLES_PROPERTY, SHUFFLES_DIRECTORY,
					name + "/" + NeuronConnectome.TENSORS_FILE, ComputeRequirement.GPU, ComputeRequirement.CPU), name);
			JsonObject metadata = json(directory, METADATA_FILE).getAsJsonObject();
			for (String key : PROVENANCE_KEYS) {
				Assert.assertEquals(name + " " + key, provenance.get(key), metadata.get(key));
			}
			assertTotals(directory);
			Assert.assertTrue(name + " records no shuffle", metadata.has("shuffle"));
			JsonObject record = metadata.getAsJsonObject("shuffle");
			Assert.assertEquals(name, mode, record.get("mode").getAsString());
			Assert.assertEquals(name, seed, record.get("seed").getAsInt());
			return directory;
		}

		/**
		 * Creates the network of the experiment on a connectome, with the reference's synapse weight.
		 *
		 * @param connectome the connectome
		 * @return the network, which the caller destroys
		 */
		private ConnectomeNetwork network(NeuronConnectome connectome) {
			return new ConnectomeNetwork(connectome, null, synapseWeight, trials, RATE, 0, stimulated);
		}

		/**
		 * Runs every trial of the experiment once and returns MN9's trial-averaged rate.
		 *
		 * @param connectome  the connectome
		 * @param network     the network on it
		 * @param poissonSeed the Poisson seed
		 * @param label       the description of the run, logged with its result
		 * @return MN9's rate in hertz
		 */
		private double mn9Rate(NeuronConnectome connectome, ConnectomeNetwork network, int poissonSeed, String label) {
			long start = System.currentTimeMillis();
			double[] rates = network.meanRates(trials, steps, poissonSeed).evaluate().toArray();
			double rate = rates[connectome.indicesOf(ConnectomeNetworkDatasetTest.MN9)[0]];
			log(label + " mn9Rate=" + rate + " activated=" + activates(rate)
					+ " wallSeconds=" + (System.currentTimeMillis() - start) / 1000.0);
			return rate;
		}
	}

	/** A number of runs that activated MN9 out of a number run: an observed binomial count. */
	private static class ActivationCount {
		/** The number of runs that activated MN9. */
		private final int activated;

		/** The number of runs. */
		private final int runs;

		/**
		 * Counts the runs whose MN9 rate reaches the threshold of an experiment.
		 *
		 * @param experiment the experiment, which decides activation
		 * @param rates      MN9's rate in each run
		 */
		ActivationCount(Experiment experiment, double[] rates) {
			this.activated = (int) Arrays.stream(rates).filter(experiment::activates).count();
			this.runs = rates.length;
		}

		/**
		 * Returns the exact (Clopper-Pearson) 95% interval of the activation probability.
		 *
		 * @return the lower and upper bounds
		 */
		double[] interval95() {
			double lower = activated == 0 ? 0.0 : root(p -> 0.975 - cumulative(activated - 1, p), true);
			double upper = activated == runs ? 1.0 : root(p -> cumulative(activated, p) - 0.025, false);
			return new double[] { lower, upper };
		}

		/**
		 * Returns the probability of at most {@code k} activations in {@link #runs} runs that each
		 * activate with probability {@code p}.
		 *
		 * @param k the largest number of activations
		 * @param p the probability of activation
		 * @return the cumulative probability
		 */
		double cumulative(int k, double p) {
			double sum = 0.0;
			double logChoose = 0.0;
			for (int i = 0; i <= k; i++) {
				if (i > 0) logChoose += Math.log(runs - i + 1) - Math.log(i);
				sum += Math.exp(logChoose + i * Math.log(p) + (runs - i) * Math.log1p(-p));
			}
			return Math.min(1.0, sum);
		}

		/**
		 * Finds the root in (0, 1) of a function monotonic in the probability by bisection.
		 *
		 * @param f          the function
		 * @param increasing whether it increases with the probability
		 * @return the root
		 */
		private static double root(DoubleUnaryOperator f, boolean increasing) {
			double low = 0.0;
			double high = 1.0;
			for (int i = 0; i < 100; i++) {
				double middle = (low + high) / 2;
				if ((f.applyAsDouble(middle) < 0) == increasing) {
					low = middle;
				} else {
					high = middle;
				}
			}
			return (low + high) / 2;
		}
	}
}
