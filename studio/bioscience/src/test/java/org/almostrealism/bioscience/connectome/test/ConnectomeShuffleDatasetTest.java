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
import io.almostrealism.code.DataContext;
import io.almostrealism.compute.ComputeRequirement;
import org.almostrealism.bioscience.connectome.ConnectomeNetwork;
import org.almostrealism.bioscience.connectome.NeuronConnectome;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.io.SystemUtils;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestProperties;
import org.almostrealism.util.TestUtils;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.time.Instant;
import java.util.Arrays;
import java.util.Optional;
import java.util.function.DoubleUnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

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
 * {@link #SHUFFLES_DIRECTORY}). At 2 to 6 minutes an experiment on Metal, depending on the host,
 * simulating the full weight control takes 4 to 11 hours and the degree report about as long, so
 * these tests are long-running and excluded from the pipeline profile; a missing dataset fails them
 * on every host. With a complete ledger (below) they simulate nothing and take a few minutes.
 * {@link #weightShuffleSample()} runs the same experiment on {@link #SAMPLE_REAL_RUNS} real run and
 * {@link #SAMPLE_SHUFFLES} shuffles, in about 25 minutes.</p>
 *
 * <p>Every run is recorded in a {@link ShuffleRunLedger} as it finishes, and a run already recorded
 * for the same connectome tensors and the same experiment is read from it rather than simulated
 * again. {@link #recordShuffleControl()} measures unrecorded runs within one bounded invocation,
 * so the full sample is completed by repeating it; the committed ledger
 * ({@link #LEDGER_FILE}) is the record of the control's runs.</p>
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

	/** The kind of a run of the real connectome, beside the shuffle modes. */
	public static final String REAL = "real";

	/** The property or environment variable naming the ledger of recorded runs. */
	public static final String LEDGER_PROPERTY = "AR_FLYWIRE_630_SHUFFLE_LEDGER";

	/**
	 * The ledger of recorded runs when {@link #LEDGER_PROPERTY} is not set, relative to the module
	 * directory the tests run in: the committed record of the control.
	 */
	public static final String LEDGER_FILE = "src/test/resources/connectome/shuffle-control/flywire-630-sugar-100Hz.tsv";

	/**
	 * The property or environment variable naming the kinds {@link #recordShuffleControl()}
	 * measures, comma-separated, in order: {@link #REAL}, {@code weights}, {@code degree}.
	 */
	public static final String RECORD_KINDS_PROPERTY = "AR_SHUFFLE_CONTROL_KINDS";

	/**
	 * The property or environment variable giving the minutes {@link #recordShuffleControl()} may
	 * spend simulating; it starts no run it expects to end later.
	 */
	public static final String RECORD_MINUTES_PROPERTY = "AR_SHUFFLE_CONTROL_MINUTES";

	/** The minutes {@link #recordShuffleControl()} spends when {@link #RECORD_MINUTES_PROPERTY} is not set. */
	public static final int RECORD_MINUTES = 30;

	/**
	 * The property or environment variable giving the number of shuffles of each mode
	 * {@link #shuffledActivityReport()} measures, never fewer than {@link #SAMPLE_SHUFFLES}.
	 */
	public static final String ACTIVITY_SHUFFLES_PROPERTY = "AR_SHUFFLE_ACTIVITY_SAMPLES";

	/** The operating system, architecture and processor count of the host, recorded with each run. */
	private static final String PLATFORM = System.getProperty("os.name") + " " + System.getProperty("os.version")
			+ " " + System.getProperty("os.arch") + " cpus=" + Runtime.getRuntime().availableProcessors();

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
	 * Reports how much activity the networks carry, to tell a shuffled brain that is silent
	 * beyond the stimulated sugar GRNs from one whose activity merely misses MN9: the activity
	 * summary ({@link ConnectomeNetwork#activity}) of the Brian2 reference, of real run 0 and of
	 * the first {@link #ACTIVITY_SHUFFLES_PROPERTY} shuffles of each mode (by default, and at
	 * least, {@link #SAMPLE_SHUFFLES}: the property can only enlarge the sample), each shuffle with
	 * Poisson seed {@link #SHUFFLED_POISSON_SEED} like real run 0. The runs are simulated and not recorded in the ledger. It asserts that the
	 * stimulated neurons fire in every run, that the Brian2 reference and the real run reach
	 * neurons beyond the stimulated ones, and that every shuffle does too (a shuffled brain is not
	 * silent beyond the GRNs) but reaches fewer of them than the real run.
	 */
	@Test(timeout = 2400000)
	@TestDepth(2)
	@TestProperties(longRunning = true, excludeProfiles = TestUtils.PIPELINE)
	public void shuffledActivityReport() throws IOException {
		Experiment experiment = new Experiment();
		int shuffles = Integer.parseInt(SystemUtils.getProperty(ACTIVITY_SHUFFLES_PROPERTY,
				String.valueOf(SAMPLE_SHUFFLES)));
		Assert.assertTrue(ACTIVITY_SHUFFLES_PROPERTY + "=" + shuffles + " measures fewer than the "
				+ SAMPLE_SHUFFLES + " shuffles of the sample", shuffles >= SAMPLE_SHUFFLES);
		assertReachesUnstimulated("the Brian2 reference", experiment.referenceActivity());
		double[] real = experiment.activity(flywire630(), SHUFFLED_POISSON_SEED, "real poissonSeed=" + SHUFFLED_POISSON_SEED);
		assertReachesUnstimulated("the real run", real);

		for (String mode : new String[] { "weights", "degree" }) {
			for (int seed = 0; seed < shuffles; seed++) {
				File directory = experiment.shuffle(mode, seed);
				String name = mode + " shuffle " + seed;
				double[] activity = experiment.activity(directory, SHUFFLED_POISSON_SEED,
						"shuffleMode=" + mode + " shuffleSeed=" + seed);
				assertReachesUnstimulated(name, activity);
				Assert.assertTrue(name + " reaches at least as many unstimulated neurons as the real run",
						activity[ConnectomeNetwork.ACTIVE_UNSTIMULATED_NEURONS]
								< real[ConnectomeNetwork.ACTIVE_UNSTIMULATED_NEURONS]);
			}
		}
	}

	/**
	 * Asserts that the stimulated neurons of a run fire and that its activity reaches neurons
	 * beyond them.
	 *
	 * @param name     the description of the run, used in the failure messages
	 * @param activity the run's activity summary ({@link ConnectomeNetwork#activity})
	 */
	private static void assertReachesUnstimulated(String name, double[] activity) {
		Assert.assertTrue(name + ": the stimulated neurons are silent",
				activity[ConnectomeNetwork.MEAN_STIMULATED_RATE] > 0);
		Assert.assertTrue(name + " reaches no neuron beyond the stimulated ones",
				activity[ConnectomeNetwork.ACTIVE_UNSTIMULATED_NEURONS] > 0);
	}

	/**
	 * Measures, within one test invocation, the runs of the full control and of the degree report
	 * that the ledger has not yet recorded, and records each as it finishes: the real runs, then
	 * the weight shuffles, then the degree shuffles, restricted to the kinds
	 * {@link #RECORD_KINDS_PROPERTY} names. It starts no run it expects to end after
	 * {@link #RECORD_MINUTES_PROPERTY} minutes, judged by the longest run so far. Repeated, it
	 * completes the ledger, after which {@link #weightShuffleControl()} and
	 * {@link #degreeShuffleReport()} evaluate the full sample from it without simulating again.
	 * It asserts only that every rate it holds is finite and non-negative; the control's
	 * criteria are those two tests'.
	 */
	@Test(timeout = 2400000)
	@TestDepth(2)
	@TestProperties(longRunning = true, excludeProfiles = TestUtils.PIPELINE)
	public void recordShuffleControl() throws IOException {
		Experiment experiment = new Experiment();
		Allowance allowance = new Allowance(60.0 * Integer.parseInt(
				SystemUtils.getProperty(RECORD_MINUTES_PROPERTY, String.valueOf(RECORD_MINUTES))));
		String kinds = SystemUtils.getProperty(RECORD_KINDS_PROPERTY, REAL + ",weights,degree");

		for (String kind : kinds.split(",")) {
			kind = kind.trim();
			double[] rates = experiment.rates(kind, REAL.equals(kind) ? REAL_RUNS : SHUFFLES, allowance);
			long pending = Arrays.stream(rates).filter(Double::isNaN).count();
			log("kind=" + kind + " recorded=" + (rates.length - pending) + " pending=" + pending);
			for (int seed = 0; seed < rates.length; seed++) {
				Assert.assertTrue(kind + " " + seed + ": MN9 rate " + rates[seed],
						Double.isNaN(rates[seed]) || (Double.isFinite(rates[seed]) && rates[seed] >= 0));
			}
		}

		log("measuredRuns=" + allowance.runs + " simulationSeconds=" + allowance.seconds);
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

		/** The body id of every neuron of the real connectome, in index order. */
		private final long[] neuronIds;

		/** The number of trials, run at once as replicas. */
		private final int trials;

		/** The number of steps of one trial. */
		private final int steps;

		/** The synaptic potential of one synapse the reference ran with, in millivolts. */
		private final double synapseWeight;

		/** MN9's rate in the Brian2 reference. */
		private final double referenceRate;

		/** The {@code connectome.json} of the real FlyWire 630 connectome every shuffle must match. */
		private final JsonNode provenance;

		/** The directory of the Brian2 reference. */
		private final File reference;

		/** The SHA-256 of the reference's manifest, which defines the experiment. */
		private final String referenceSha256;

		/** The recorded runs, reused when the same run is asked for again. */
		private final ShuffleRunLedger ledger;

		/**
		 * Reads the Brian2 reference, failing the test when it is absent, and opens the ledger.
		 *
		 * @throws IOException if the reference or the ledger cannot be read
		 */
		Experiment() throws IOException {
			String name = "sugarR_630_" + RATE + "Hz";
			reference = new File(requireResourceIn(ConnectomeNetworkDatasetTest.REFERENCE_PROPERTY,
					DERIVED + "/flywire/brian2-reference", name + "/rates.safetensors",
					ComputeRequirement.GPU, ComputeRequirement.CPU), name);
			JsonNode manifest = json(reference, "manifest.json");
			referenceSha256 = sha256(reference, "manifest.json");
			ledger = new ShuffleRunLedger(new File(SystemUtils.getProperty(LEDGER_PROPERTY, LEDGER_FILE)));
			log("ledger=" + ledger.getFile().getAbsolutePath() + " recordedRuns=" + ledger.getEntries().size());
			Assert.assertEquals(RATE, manifest.get("rate_hz").asDouble(), 0.0);
			stimulated = indices(manifest, "stimulated_indices");
			stimulatedIds = bodyIds(manifest, "stimulated");
			Assert.assertTrue("stimulated neurons recorded", stimulated.length > 0);
			trials = manifest.get("trials").asInt();
			steps = (int) Math.round(manifest.get("duration_s").asDouble() * 1000 / ConnectomeNetwork.DT);
			synapseWeight = synapseWeight(manifest);
			provenance = json(flywire630(), METADATA_FILE);
			Assert.assertEquals("flywire-630", provenance.get("dataset").asText());

			try (NeuronConnectome connectome = NeuronConnectome.load(flywire630());
				 StateDictionary brian = new StateDictionary(reference.getPath())) {
				assertStimulatedIds(connectome);
				neuronIds = connectome.getBodyIds();
				referenceRate = brian.get("rates").toArray()[connectome.indicesOf(ConnectomeNetworkDatasetTest.MN9)[0]];
			}
			log("mn9ReferenceRate=" + referenceRate + " threshold=" + threshold());
			Assert.assertTrue("MN9 reference rate " + referenceRate, referenceRate > 0);
		}

		/**
		 * Returns the SHA-256 of a file of a directory, failing the test when it cannot be read.
		 *
		 * @param directory the directory
		 * @param name      the file name
		 * @return the digest in hexadecimal
		 */
		private String sha256(File directory, String name) {
			String digest = SystemUtils.digest(SystemUtils.SHA_256, new File(directory, name));
			Assert.assertNotNull("SHA-256 of " + name + " in " + directory, digest);
			return digest;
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
		 * Runs the real connectome with Poisson seeds 0 to {@code runs - 1}, reusing the runs the
		 * ledger has recorded.
		 *
		 * @param runs the number of runs
		 * @return MN9's rate in each run
		 * @throws IOException if the connectome or the ledger cannot be read
		 */
		double[] realRates(int runs) throws IOException {
			return rates(REAL, runs, Allowance.unlimited());
		}

		/**
		 * Runs the shuffles of a mode with seeds 0 to {@code count - 1}, each with Poisson seed
		 * {@link #SHUFFLED_POISSON_SEED}, after checking that each was written from FlyWire 630 by
		 * that mode and seed, reusing the runs the ledger has recorded.
		 *
		 * @param mode  the shuffle mode
		 * @param count the number of shuffles
		 * @return MN9's rate in each shuffled run
		 * @throws IOException if a shuffle or the ledger cannot be read
		 */
		double[] shuffledRates(String mode, int count) throws IOException {
			return rates(mode, count, Allowance.unlimited());
		}

		/**
		 * Returns MN9's rate in runs 0 to {@code count - 1} of a kind: the real connectome with
		 * those Poisson seeds, or the shuffles of a mode with those seeds and Poisson seed
		 * {@link #SHUFFLED_POISSON_SEED}. Every shuffle is checked by {@link #shuffle(String, int)}
		 * before any run is simulated. A run the ledger has recorded for the same data and
		 * experiment is read from it; any other is simulated, if the allowance permits, and
		 * recorded. A run the allowance did not permit is {@link Double#NaN}.
		 *
		 * @param kind      {@link #REAL}, or the shuffle mode
		 * @param count     the number of runs
		 * @param allowance the wall-clock time the simulations may take
		 * @return MN9's rate in each run
		 * @throws IOException if a connectome or the ledger cannot be read or written
		 */
		double[] rates(String kind, int count, Allowance allowance) throws IOException {
			boolean real = REAL.equals(kind);
			File[] directories = new File[count];
			for (int seed = 0; seed < count; seed++) {
				directories[seed] = real ? flywire630() : shuffle(kind, seed);
			}

			double[] rates = new double[count];
			for (int seed = 0; seed < count; seed++) {
				File directory = directories[seed];
				ShuffleRunLedger.Key key = new ShuffleRunLedger.Key(kind, real ? -1 : seed,
						real ? seed : SHUFFLED_POISSON_SEED, sha256(directory, NeuronConnectome.TENSORS_FILE),
						referenceSha256, trials, steps, synapseWeight);
				String label = real ? "real poissonSeed=" + seed : "shuffleMode=" + kind + " shuffleSeed=" + seed;
				Optional<ShuffleRunLedger.Entry> recorded = ledger.find(key);

				if (recorded.isPresent()) {
					rates[seed] = recorded.get().mn9Rate();
					log(label + " mn9Rate=" + rates[seed] + " activated=" + activates(rates[seed])
							+ " recordedAt=" + recorded.get().recordedAt());
				} else if (allowance.permitsAnother()) {
					rates[seed] = measure(directory, key, label, allowance);
				} else {
					rates[seed] = Double.NaN;
				}
			}

			return rates;
		}

		/**
		 * Simulates one run and records it in the ledger.
		 *
		 * @param directory the connectome directory
		 * @param key       the run
		 * @param label     the description of the run, logged with its result
		 * @param allowance the allowance, told how long the run took
		 * @return MN9's rate in hertz
		 * @throws IOException if the connectome cannot be read or the ledger written
		 */
		private double measure(File directory, ShuffleRunLedger.Key key, String label,
							   Allowance allowance) throws IOException {
			long start = System.currentTimeMillis();
			try (NeuronConnectome connectome = NeuronConnectome.load(directory)) {
				ConnectomeNetwork network = network(connectome);
				double rate = mn9Rate(connectome, network, key.poissonSeed(), label);
				double seconds = (System.currentTimeMillis() - start) / 1000.0;
				network.destroy();
				allowance.spent(seconds);
				String backends = Hardware.getLocalHardware().getAllDataContexts().stream()
						.map(DataContext::getName).collect(Collectors.joining("+"));
				ledger.record(new ShuffleRunLedger.Entry(key, rate, seconds, backends, PLATFORM,
						Instant.now().toString()));
				return rate;
			}
		}

		/**
		 * Returns the directory of one shuffle, failing the test when it is absent or was not
		 * written from FlyWire 630 by the given mode and seed. A shuffle preserves the edge count
		 * and the multiset of signed entries, so its {@link #SHUFFLE_PROVENANCE_KEYS} must equal
		 * those of the real connectome, and its stored tensors must agree with its own totals; a
		 * shuffle of a different source, filter or connectome fails here. Shuffling rewires edges and
		 * leaves the neurons in place, so the body id at every index must also be the real
		 * connectome's. Neither the provenance nor the ledger's key, the SHA-256 of the tensors,
		 * covers the neuron table; without this check a shuffle that listed MN9 at another index
		 * would have another neuron's rate read, or reused from the ledger, as MN9's.
		 *
		 * @param mode the shuffle mode
		 * @param seed the shuffle seed
		 * @return the directory
		 * @throws IOException if its metadata cannot be read
		 */
		File shuffle(String mode, int seed) throws IOException {
			String name = mode + "-" + seed;
			File directory = shuffleDirectory(SHUFFLES_PROPERTY, SHUFFLES_DIRECTORY, mode, seed);
			JsonNode metadata = json(directory, METADATA_FILE);
			for (String key : SHUFFLE_PROVENANCE_KEYS) {
				Assert.assertEquals(name + " " + key, provenance.get(key), metadata.get(key));
			}
			assertTotals(directory);
			Assert.assertTrue(name + " records no shuffle", metadata.has("shuffle"));
			JsonNode record = metadata.get("shuffle");
			Assert.assertEquals(name, mode, record.get("mode").asText());
			Assert.assertEquals(name, seed, record.get("seed").asInt());
			try (NeuronConnectome connectome = NeuronConnectome.load(directory)) {
				assertStimulatedIds(connectome);
				Assert.assertArrayEquals(name + " body ids", neuronIds, connectome.getBodyIds());
			}
			return directory;
		}

		/**
		 * Fails the test unless the stimulated indices are the reference's stimulated body ids in a
		 * connectome, since one that lists its neurons in another order would drive other neurons.
		 *
		 * @param connectome the connectome
		 */
		private void assertStimulatedIds(NeuronConnectome connectome) {
			Assert.assertArrayEquals("stimulated body ids", stimulatedIds,
					IntStream.of(stimulated).mapToLong(connectome::getBodyId).toArray());
		}

		/**
		 * Creates the network of the experiment on a connectome, with the reference's synapse weight,
		 * failing the test unless the stimulated indices are the reference's stimulated body ids in
		 * that connectome ({@link #assertStimulatedIds}).
		 *
		 * @param connectome the connectome
		 * @return the network, which the caller destroys
		 */
		private ConnectomeNetwork network(NeuronConnectome connectome) {
			assertStimulatedIds(connectome);
			return new ConnectomeNetwork(connectome, null, synapseWeight, trials, RATE, 0, stimulated);
		}

		/**
		 * Runs every trial of the experiment once on a connectome and returns the network's activity
		 * summary ({@link ConnectomeNetwork#activity}) over the trial-averaged rates, logging it
		 * with MN9's rate. Nothing is recorded in the ledger.
		 *
		 * @param directory   the connectome directory
		 * @param poissonSeed the Poisson seed
		 * @param label       the description of the run, logged with its result
		 * @return the activity summary
		 * @throws IOException if the connectome cannot be read
		 */
		double[] activity(File directory, int poissonSeed, String label) throws IOException {
			long start = System.currentTimeMillis();
			try (NeuronConnectome connectome = NeuronConnectome.load(directory)) {
				ConnectomeNetwork network = network(connectome);
				try (PackedCollection rates = network.meanRates(trials, steps, poissonSeed).evaluate();
					 PackedCollection activity = network.activity(cp(rates)).evaluate()) {
					double mn9 = rates.toDouble(connectome.indicesOf(ConnectomeNetworkDatasetTest.MN9)[0]);
					return logActivity(label, activity.toArray(), mn9, (System.currentTimeMillis() - start) / 1000.0);
				} finally {
					network.destroy();
				}
			}
		}

		/**
		 * Returns the activity summary of the Brian2 reference's rates on the real connectome,
		 * logging it with MN9's reference rate.
		 *
		 * @return the activity summary
		 * @throws IOException if the connectome or the reference cannot be read
		 */
		double[] referenceActivity() throws IOException {
			try (NeuronConnectome connectome = NeuronConnectome.load(flywire630());
				 StateDictionary brian = new StateDictionary(reference.getPath())) {
				ConnectomeNetwork network = network(connectome);
				try (PackedCollection activity = network.activity(cp(brian.get("rates"))).evaluate()) {
					return logActivity("brian2Reference", activity.toArray(), referenceRate, 0.0);
				} finally {
					network.destroy();
				}
			}
		}

		/**
		 * Logs an activity summary.
		 *
		 * @param label    the description of the run
		 * @param activity the activity summary
		 * @param mn9      MN9's rate in hertz
		 * @param seconds  the wall-clock seconds the run took
		 * @return the activity summary
		 */
		private double[] logActivity(String label, double[] activity, double mn9, double seconds) {
			log(label + " activeNeurons=" + activity[ConnectomeNetwork.ACTIVE_NEURONS]
					+ " activeUnstimulated=" + activity[ConnectomeNetwork.ACTIVE_UNSTIMULATED_NEURONS]
					+ " meanActiveRate=" + activity[ConnectomeNetwork.MEAN_ACTIVE_RATE]
					+ " meanStimulatedRate=" + activity[ConnectomeNetwork.MEAN_STIMULATED_RATE]
					+ " mn9Rate=" + mn9 + " wallSeconds=" + seconds);
			return activity;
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

	/** The wall-clock time the simulations of one test invocation may take. */
	private static class Allowance {
		/** The seconds the simulations may take. */
		private final double limit;

		/** The number of runs simulated. */
		private int runs;

		/** The seconds the simulated runs took. */
		private double seconds;

		/** The longest run, in seconds. */
		private double longest;

		/**
		 * Creates an allowance.
		 *
		 * @param limit the seconds the simulations may take
		 */
		Allowance(double limit) { this.limit = limit; }

		/** Returns a new allowance that permits every run, so its counts belong to one caller. */
		static Allowance unlimited() { return new Allowance(Double.POSITIVE_INFINITY); }

		/** Returns whether another run, as long as the longest so far, ends within the limit. */
		boolean permitsAnother() { return seconds + longest <= limit; }

		/**
		 * Counts a simulated run.
		 *
		 * @param runSeconds the seconds it took
		 */
		void spent(double runSeconds) {
			runs++;
			seconds += runSeconds;
			longest = Math.max(longest, runSeconds);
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
