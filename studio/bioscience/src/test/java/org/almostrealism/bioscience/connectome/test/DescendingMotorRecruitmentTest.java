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
import io.almostrealism.compute.ComputeRequirement;
import org.almostrealism.bioscience.connectome.ConnectomeNetwork;
import org.almostrealism.bioscience.connectome.NeuronConnectome;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestProperties;
import org.almostrealism.util.TestUtils;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Descending-neuron to motor-neuron recruitment on MaleCNS: a small set of descending cell types is
 * stimulated, one type per experiment, and the mean rate of each leg and neck motor-neuron pool is
 * read out and compared with the same experiment on weight-shuffled MaleCNS connectomes. It is the
 * first experiment that uses what MaleCNS adds over FlyWire, the ventral nerve cord and its motor
 * neurons.
 *
 * <p><b>Parameterisation.</b> The published Shiu et al. (2024) model unchanged: every edge of at
 * least one synapse ({@code connectome_csr.py --min-count 1}), {@link ConnectomeNetwork#SYNAPSE_WEIGHT}
 * (0.275 mV) per synapse. The MaleCNS calibration sweep found no synapse threshold or weight that
 * makes MaleCNS sparse while sugar still drives both MN9s, and its paper-rule point is this one, so
 * the results describe the published model on MaleCNS, not a calibrated MaleCNS model.</p>
 *
 * <p>The protocol and criteria below were fixed before any MaleCNS run:</p>
 * <ul>
 *   <li><b>Stimulated.</b> Each of {@link #DESCENDING_TYPES} in turn, every neuron of the type
 *       (both sides), Poisson input at {@link #RATE} Hz, {@link #TRIALS} trials of
 *       {@link #STEPS} steps (1 s) run at once as replicas, Poisson seed {@link #POISSON_SEED}.</li>
 *   <li><b>Pools.</b> {@link #POOLS}: the neurons whose superclass ends in
 *       {@value #MOTOR_SUPERCLASS_SUFFIX} and whose type begins with the pool's prefix (the
 *       ventral nerve cord's motor-neuron naming: front, middle and hind leg, and neck), both sides
 *       together. The readout of a pool is its mean rate, averaged on the device through
 *       {@link NeuronConnectome#groupAverages(int[]...)}; the fraction of its neurons above
 *       {@link #ACTIVE_RATE} Hz is reported beside it.</li>
 *   <li><b>Control.</b> {@link #SHUFFLES} weight shuffles of the same MaleCNS conversion
 *       ({@code connectome_csr.py --shuffle weights --seed s}, seeds 0 to 18), each run with the
 *       same stimulated neurons and Poisson seed.</li>
 *   <li><b>Significance.</b> For each pair of descending type and pool, the one-sided empirical
 *       p-value {@code (1 + #shuffles whose pool rate >= the real one) / (SHUFFLES + 1)}: ties count
 *       against the real connectome, and the smallest possible value is 0.05.</li>
 *   <li><b>Recruited.</b> A pool is recruited by a type when {@code p <= }{@link #SIGNIFICANCE} (the
 *       real pool rate exceeds every shuffle's) and the real pool rate is at least
 *       {@link #RECRUITMENT_FLOOR} Hz.</li>
 *   <li><b>Family.</b> 16 cells are tested at 0.05 each, so about 0.8 would pass by chance. The
 *       claim that descending stimulation recruits motor pools beyond the shuffled control holds
 *       when at least {@link #FAMILY_MINIMUM} cells are recruited (probability about 0.7% were the
 *       16 cells independent nulls; they share the shuffles, so this is approximate). A fail is a
 *       result to record, never a bound to change.</li>
 *   <li><b>Validity.</b> In every run, the stimulated neurons fire at a mean rate of at least
 *       {@link #STIMULATED_MINIMUM} Hz; otherwise the experiment did not deliver its input.</li>
 * </ul>
 *
 * <p>The figure of each run is logged as {@code recruitmentRun=}, the table as {@code recruitment=}
 * rows, and the family verdict as {@code recruitedCells=}. At about 9 minutes per MaleCNS
 * experiment on Metal, the full table is 80 experiments, about 12 hours, so it is long-running and
 * excluded from the pipeline profile, and a missing dataset fails it on every host.
 * {@link #recruitmentSample()} runs one type on the real connectome and two shuffles, within the
 * 40-minute limit of one agent test run. {@link #poolReadoutIsTheMeanOfNeuronRates()} and
 * {@link #empiricalSignificance()} check the readout and the statistics on the committed synthetic
 * connectome and need no dataset.</p>
 */
public class DescendingMotorRecruitmentTest extends NeuronConnectomeChecks {
	/** The property or environment variable naming the directory of the MaleCNS weight shuffles. */
	public static final String SHUFFLES_PROPERTY = "AR_MALE_CNS_SHUFFLES";

	/** The directory of the MaleCNS shuffles when {@link #SHUFFLES_PROPERTY} is not set. */
	public static final String SHUFFLES_DIRECTORY = DERIVED + "/male-cns/csr-shuffles";

	/**
	 * The descending cell types stimulated, one per experiment: the giant fibre (escape), two
	 * steering neurons, and a forward-walking command neuron.
	 */
	public static final String[] DESCENDING_TYPES = { "DNp01", "DNa01", "DNa02", "DNp09" };

	/** The motor-neuron pools read out, as type prefixes: front, middle and hind leg, and neck. */
	public static final String[] POOLS = { "MNfl", "MNml", "MNhl", "MNnm" };

	/** The ending of the superclass every neuron of a motor-neuron pool must carry. */
	public static final String MOTOR_SUPERCLASS_SUFFIX = "_motor";

	/** The Poisson rate of the stimulated descending neurons, in hertz. */
	public static final double RATE = 100.0;

	/** The number of trials of an experiment, all run at once as replicas. */
	public static final int TRIALS = 30;

	/** The number of steps of one trial: 1 s. */
	public static final int STEPS = 10000;

	/** The Poisson seed of every run. */
	public static final int POISSON_SEED = 0;

	/** The number of weight shuffles, seeds 0 to {@code SHUFFLES - 1}. */
	public static final int SHUFFLES = 19;

	/** The empirical p-value at or below which a pool counts as recruited. */
	public static final double SIGNIFICANCE = 0.05;

	/** The lowest real pool rate, in hertz, that counts as recruitment. */
	public static final double RECRUITMENT_FLOOR = 1.0;

	/** The fewest recruited cells for the family claim to hold. */
	public static final int FAMILY_MINIMUM = 4;

	/** The rate above which a neuron counts as active, in hertz. */
	public static final double ACTIVE_RATE = 10.0;

	/** The lowest mean rate of the stimulated neurons for a run to be valid, in hertz. */
	public static final double STIMULATED_MINIMUM = 50.0;

	/** The number of shuffles of {@link #recruitmentSample()}. */
	public static final int SAMPLE_SHUFFLES = 2;

	/** The full table: every descending type against every pool, real against 19 shuffles. */
	@Test(timeout = 86400000)
	@TestDepth(2)
	@TestProperties(longRunning = true, excludeProfiles = TestUtils.PIPELINE)
	public void recruitmentTable() throws IOException {
		Recruitment recruitment = new Recruitment(maleCns(), DESCENDING_TYPES, POOLS, MOTOR_SUPERCLASS_SUFFIX);
		Table table = recruitment.table(shuffles(SHUFFLES));
		table.assertReadoutsFinite();
		int recruited = table.report(recruitment.types, recruitment.poolNames);
		Assert.assertTrue(recruited + " of " + table.cells() + " cells recruited, fewer than " + FAMILY_MINIMUM,
				recruited >= FAMILY_MINIMUM);
	}

	/**
	 * The giant fibre against every pool on the real connectome and two shuffles: the experiment
	 * within one test run. Two shuffles cannot reach the significance level, so only the validity of
	 * the runs is asserted; the figures are reported.
	 */
	@Test(timeout = 2400000)
	@TestDepth(2)
	@TestProperties(longRunning = true, excludeProfiles = TestUtils.PIPELINE)
	public void recruitmentSample() throws IOException {
		Recruitment recruitment = new Recruitment(maleCns(), new String[] { DESCENDING_TYPES[0] }, POOLS,
				MOTOR_SUPERCLASS_SUFFIX);
		Table table = recruitment.table(shuffles(SAMPLE_SHUFFLES));
		table.report(recruitment.types, recruitment.poolNames);
		table.assertReadoutsFinite();
	}

	/**
	 * On the committed synthetic connectome, with type {@code T0} stimulated and the other four
	 * types as pools, at the amplified synapse weight of the synthetic Brian2 reference so that
	 * activity propagates in 40 neurons, each pool's readout equals the mean of its neurons' rates and its active
	 * fraction the share of them above {@link #ACTIVE_RATE}, both computed here from the per-neuron
	 * rates as the reference.
	 */
	@Test(timeout = 300000)
	public void poolReadoutIsTheMeanOfNeuronRates() throws IOException {
		Recruitment recruitment = new Recruitment(synthetic(), new String[] { "T0" },
				new String[] { "T1", "T2", "T3", "T4" }, "synthetic");
		double synapseWeight = synapseWeight(json(resourceDirectory("/connectome/synthetic-brian2/manifest.json"),
				"manifest.json"));
		try (NeuronConnectome connectome = NeuronConnectome.load(synthetic())) {
			ConnectomeNetwork network = new ConnectomeNetwork(connectome, null, synapseWeight, 5, RATE, 0,
					recruitment.stimulated(0));
			try (PackedCollection rates = network.meanRates(5, 2000, POISSON_SEED).evaluate()) {
				Readout readout = recruitment.readout(connectome, 0, rates);
				double[] neuronRates = rates.toArray();
				Assert.assertTrue("the stimulated type fires", readout.stimulatedRate > 0);

				for (int p = 0; p < recruitment.pools.length; p++) {
					int[] pool = recruitment.pools[p];
					double mean = IntStream.of(pool).mapToDouble(i -> neuronRates[i]).average().orElseThrow();
					double active = IntStream.of(pool).filter(i -> neuronRates[i] > ACTIVE_RATE).count()
							/ (double) pool.length;
					assertEquals("pool " + p + " rate", mean, readout.poolRates[p], 1e-3 * Math.max(1.0, mean));
					assertEquals("pool " + p + " active", active, readout.poolActive[p], 1e-4);
				}
				Assert.assertTrue("some pool is driven", Arrays.stream(readout.poolRates).anyMatch(r -> r > 0));
			} finally {
				network.destroy();
			}
		}
	}

	/**
	 * The empirical p-value counts ties against the real connectome and has its floor at
	 * {@code 1 / (shuffles + 1)}; recruitment needs both the significance and the rate floor.
	 */
	@Test(timeout = 60000)
	public void empiricalSignificance() {
		double[] shuffled = new double[SHUFFLES];
		Arrays.fill(shuffled, 0.5);
		Table table = table(new double[] { 2.0, 0.5, 0.0, 0.9 }, shuffled);
		assertEquals(0.05, table.pValue(0, 0), 1e-12);
		Assert.assertTrue(table.recruited(0, 0));
		assertEquals("a tie counts against the real connectome", 1.0, table.pValue(0, 1), 1e-12);
		assertEquals(1.0, table.pValue(0, 2), 1e-12);
		Assert.assertFalse(table.recruited(0, 2));

		shuffled[3] = 3.0;
		table = table(new double[] { 2.0, 0.9 }, shuffled);
		assertEquals(0.1, table.pValue(0, 0), 1e-12);
		Assert.assertFalse(table.recruited(0, 0));

		table = table(new double[] { 2.0, 0.9 }, new double[SHUFFLES]);
		Assert.assertTrue(table.recruited(0, 0));
		assertEquals(0.05, table.pValue(0, 1), 1e-12);
		Assert.assertFalse("below the rate floor", table.recruited(0, 1));
		assertEquals(2, table.cells());
		table.assertReadoutsFinite();
	}

	/**
	 * Builds the table of one stimulated type whose real pool rates are given and whose every pool
	 * has the same rate on a shuffle, the shuffle's entry of {@code shuffled}.
	 *
	 * @param real     the real rate of each pool
	 * @param shuffled the rate of every pool on each shuffle
	 * @return the table
	 */
	private Table table(double[] real, double[] shuffled) {
		Readout[][] controls = Arrays.stream(shuffled).mapToObj(rate -> {
			double[] rates = new double[real.length];
			Arrays.fill(rates, rate);
			return new Readout[] { new Readout(RATE, rates, new double[real.length], 0) };
		}).toArray(Readout[][]::new);
		return new Table(new Readout[] { new Readout(RATE, real, new double[real.length], 0) }, controls);
	}

	/**
	 * Returns the directories of the first weight shuffles, failing the test when one is absent or
	 * was not written from MaleCNS by the weight shuffle with its seed.
	 *
	 * @param count the number of shuffles, seeds 0 to {@code count - 1}
	 * @return the directories
	 * @throws IOException if a shuffle's metadata cannot be read
	 */
	private File[] shuffles(int count) throws IOException {
		// Near-copy of ConnectomeShuffleDatasetTest shuffle(mode, seed); tracker follow-up
		// "Share the shuffle-directory lookup between connectome dataset tests"
		JsonNode real = json(maleCns(), METADATA_FILE);
		File[] directories = new File[count];
		for (int seed = 0; seed < count; seed++) {
			String name = "weights-" + seed;
			directories[seed] = new File(requireResourceIn(SHUFFLES_PROPERTY, SHUFFLES_DIRECTORY,
					name + "/" + NeuronConnectome.TENSORS_FILE, ComputeRequirement.GPU, ComputeRequirement.CPU), name);
			JsonNode metadata = json(directories[seed], METADATA_FILE);
			for (String key : new String[] { "dataset", "source_sha256", "min_count", "neurons", "edges", "synapses" }) {
				Assert.assertEquals(name + " " + key, real.get(key), metadata.get(key));
			}
			Assert.assertTrue(name + " records no shuffle", metadata.has("shuffle"));
			Assert.assertEquals(name, "weights", metadata.get("shuffle").get("mode").asText());
			Assert.assertEquals(name, seed, metadata.get("shuffle").get("seed").asInt());
		}
		return directories;
	}

	/**
	 * The experiment: the stimulated sets and the pools, resolved from the annotations of the real
	 * connectome, and the way one run is read out.
	 */
	private class Recruitment {
		/** The directory of the real connectome. */
		private final File real;

		/** The stimulated descending types. */
		private final String[] types;

		/** The pool names (type prefixes). */
		private final String[] poolNames;

		/** The neuron indices of each stimulated type. */
		private final int[][] stimulated;

		/** The neuron indices of each pool. */
		private final int[][] pools;

		/** The body ids of every stimulated and pooled neuron, which a shuffle must list alike. */
		private final long[] bodyIds;

		/**
		 * Resolves the stimulated types and the pools on the real connectome, failing the test when
		 * a type or a pool has no neuron; the message lists the superclasses present, so a mismatch
		 * between the annotations and the protocol is visible rather than silently empty.
		 *
		 * @param real             the directory of the real connectome
		 * @param types            the stimulated types
		 * @param poolPrefixes     the type prefix of each pool
		 * @param superclassSuffix the ending of the superclass of every pooled neuron
		 * @throws IOException if the connectome cannot be read
		 */
		Recruitment(File real, String[] types, String[] poolPrefixes, String superclassSuffix) throws IOException {
			this.real = real;
			this.types = types;
			this.poolNames = poolPrefixes;
			this.stimulated = new int[types.length][];
			this.pools = new int[poolPrefixes.length][];

			try (NeuronConnectome connectome = NeuronConnectome.load(real)) {
				String superclasses = Arrays.toString(IntStream.range(0, connectome.getNeuronCount())
						.mapToObj(connectome::getSuperclass).distinct().sorted().toArray());
				for (int t = 0; t < types.length; t++) {
					stimulated[t] = connectome.indicesOfType(types[t]::equals);
					Assert.assertTrue("no neuron of type " + types[t], stimulated[t].length > 0);
					log("descendingType=" + types[t] + " neurons=" + stimulated[t].length);
				}

				for (int p = 0; p < poolPrefixes.length; p++) {
					String prefix = poolPrefixes[p];
					pools[p] = IntStream.of(connectome.indicesOfType(type -> type.startsWith(prefix)))
							.filter(i -> connectome.getSuperclass(i).endsWith(superclassSuffix)).toArray();
					Assert.assertTrue("no neuron of pool " + prefix + " with a superclass ending in "
							+ superclassSuffix + "; superclasses present: " + superclasses, pools[p].length > 0);
					log("pool=" + prefix + " neurons=" + pools[p].length);
				}

				List<Integer> all = new ArrayList<>();
				Arrays.stream(stimulated).forEach(s -> IntStream.of(s).forEach(all::add));
				Arrays.stream(pools).forEach(s -> IntStream.of(s).forEach(all::add));
				bodyIds = all.stream().mapToLong(connectome::getBodyId).toArray();
			}
		}

		/**
		 * Returns the neuron indices of a stimulated type.
		 *
		 * @param type the index of the type
		 * @return the indices
		 */
		int[] stimulated(int type) { return stimulated[type]; }

		/**
		 * Runs every type on the real connectome and on each shuffle.
		 *
		 * @param shuffles the directories of the shuffles
		 * @return the table of readouts
		 * @throws IOException if a connectome cannot be read
		 */
		Table table(File[] shuffles) throws IOException {
			Readout[] real = run(this.real, "real");
			Readout[][] shuffled = new Readout[shuffles.length][];
			for (int s = 0; s < shuffles.length; s++) {
				shuffled[s] = run(shuffles[s], "weights-" + s);
			}
			return new Table(real, shuffled);
		}

		/**
		 * Runs every stimulated type on one connectome and reads out each run.
		 *
		 * @param directory the connectome directory
		 * @param label     the description of the connectome, logged with each run
		 * @return the readout of each type
		 * @throws IOException if the connectome cannot be read
		 */
		private Readout[] run(File directory, String label) throws IOException {
			Readout[] readouts = new Readout[types.length];
			try (NeuronConnectome connectome = NeuronConnectome.load(directory)) {
				int[] indices = IntStream.concat(Arrays.stream(stimulated).flatMapToInt(IntStream::of),
						Arrays.stream(pools).flatMapToInt(IntStream::of)).toArray();
				Assert.assertArrayEquals(label + " body ids", bodyIds,
						IntStream.of(indices).mapToLong(connectome::getBodyId).toArray());

				for (int t = 0; t < types.length; t++) {
					long start = System.currentTimeMillis();
					ConnectomeNetwork network = new ConnectomeNetwork(connectome, null, ConnectomeNetwork.SYNAPSE_WEIGHT,
							TRIALS, RATE, 0, stimulated[t]);
					try (PackedCollection rates = network.meanRates(TRIALS, STEPS, POISSON_SEED).evaluate()) {
						readouts[t] = readout(connectome, t, rates);
					} finally {
						network.destroy();
					}

					log("recruitmentRun=" + label + " type=" + types[t] + " stimulatedRate=" + readouts[t].stimulatedRate
							+ " poolRates=" + Arrays.toString(readouts[t].poolRates)
							+ " poolActive=" + Arrays.toString(readouts[t].poolActive)
							+ " activeNeurons=" + readouts[t].activeNeurons
							+ " wallSeconds=" + (System.currentTimeMillis() - start) / 1000.0);
					Assert.assertTrue(label + " " + types[t] + " stimulated neurons fire at " + readouts[t].stimulatedRate
							+ " Hz, below " + STIMULATED_MINIMUM, readouts[t].stimulatedRate >= STIMULATED_MINIMUM);
				}
			}
			return readouts;
		}

		/**
		 * Reads out one run on the device: the mean rate of the stimulated type and of each pool,
		 * the fraction of each pool above {@link #ACTIVE_RATE}, and the number of active neurons.
		 *
		 * @param connectome the connectome the run used
		 * @param type       the index of the stimulated type
		 * @param rates      the per-neuron mean rates of the run, {@code [N]}
		 * @return the readout
		 */
		Readout readout(NeuronConnectome connectome, int type, PackedCollection rates) {
			int[][] groups = Stream.concat(Stream.of(stimulated[type]), Arrays.stream(pools)).toArray(int[][]::new);

			try (PackedCollection averages = connectome.groupAverages(groups).evaluate();
				 PackedCollection means = matmul(cp(averages), cp(rates)).evaluate();
				 PackedCollection active = matmul(cp(averages), active(rates)).evaluate();
				 PackedCollection total = active(rates).sum().evaluate()) {
				double[] meanValues = means.toArray();
				double[] activeValues = active.toArray();
				return new Readout(meanValues[0], Arrays.copyOfRange(meanValues, 1, meanValues.length),
						Arrays.copyOfRange(activeValues, 1, activeValues.length), (int) Math.round(total.toDouble(0)));
			}
		}
	}

	/**
	 * Returns the indicator of the neurons firing above {@link #ACTIVE_RATE}.
	 *
	 * @param rates the per-neuron rates, {@code [N]}
	 * @return a producer of 1 for each active neuron and 0 for every other
	 */
	private CollectionProducer active(PackedCollection rates) {
		return greaterThan(cp(rates), c(ACTIVE_RATE), c(1.0), c(0.0));
	}

	/** The readout of one run. */
	private static class Readout {
		/** The mean rate of the stimulated neurons, in hertz. */
		private final double stimulatedRate;

		/** The mean rate of each pool, in hertz. */
		private final double[] poolRates;

		/** The fraction of each pool's neurons above {@link #ACTIVE_RATE}. */
		private final double[] poolActive;

		/** The number of neurons of the whole connectome above {@link #ACTIVE_RATE}. */
		private final int activeNeurons;

		/**
		 * Creates a readout.
		 *
		 * @param stimulatedRate the mean rate of the stimulated neurons
		 * @param poolRates      the mean rate of each pool
		 * @param poolActive     the active fraction of each pool
		 * @param activeNeurons  the number of active neurons
		 */
		Readout(double stimulatedRate, double[] poolRates, double[] poolActive, int activeNeurons) {
			this.stimulatedRate = stimulatedRate;
			this.poolRates = poolRates;
			this.poolActive = poolActive;
			this.activeNeurons = activeNeurons;
		}
	}

	/** The readouts of the real connectome and of every shuffle, for every stimulated type. */
	private class Table {
		/** The readout of each type on the real connectome. */
		private final Readout[] real;

		/** The readout of each type on each shuffle, indexed by shuffle then type. */
		private final Readout[][] shuffled;

		/**
		 * Creates a table.
		 *
		 * @param real     the readout of each type on the real connectome
		 * @param shuffled the readout of each type on each shuffle
		 */
		Table(Readout[] real, Readout[][] shuffled) {
			this.real = real;
			this.shuffled = shuffled;
		}

		/** Returns the number of cells: stimulated types times pools. */
		int cells() { return real.length * real[0].poolRates.length; }

		/** Asserts that every pool rate and active fraction of every run is finite and not negative. */
		void assertReadoutsFinite() {
			List<Readout> all = new ArrayList<>(Arrays.asList(real));
			Arrays.stream(shuffled).forEach(s -> all.addAll(Arrays.asList(s)));
			for (Readout readout : all) {
				Assert.assertTrue("pool rates " + Arrays.toString(readout.poolRates), Arrays.stream(readout.poolRates)
						.allMatch(r -> Double.isFinite(r) && r >= 0));
				Assert.assertTrue("active fractions " + Arrays.toString(readout.poolActive),
						Arrays.stream(readout.poolActive).allMatch(a -> a >= 0 && a <= 1));
			}
		}

		/**
		 * Returns the rate of a pool under a stimulated type on each shuffle.
		 *
		 * @param type the index of the stimulated type
		 * @param pool the index of the pool
		 * @return the shuffled pool rates, in shuffle order
		 */
		double[] shuffledRates(int type, int pool) {
			return Arrays.stream(shuffled).mapToDouble(s -> s[type].poolRates[pool]).toArray();
		}

		/**
		 * Returns the one-sided empirical p-value of a cell, counting ties against the real connectome:
		 * {@code (1 + #shuffles whose pool rate >= the real one) / (shuffles + 1)}.
		 *
		 * @param type the index of the stimulated type
		 * @param pool the index of the pool
		 * @return the p-value
		 */
		double pValue(int type, int pool) {
			double rate = real[type].poolRates[pool];
			long atLeast = Arrays.stream(shuffledRates(type, pool)).filter(s -> s >= rate).count();
			return (1.0 + atLeast) / (shuffled.length + 1.0);
		}

		/**
		 * Returns whether a pool is recruited by a type: significant against the shuffles and at least
		 * {@link #RECRUITMENT_FLOOR} on the real connectome.
		 *
		 * @param type the index of the stimulated type
		 * @param pool the index of the pool
		 * @return whether the pool is recruited
		 */
		boolean recruited(int type, int pool) {
			return pValue(type, pool) <= SIGNIFICANCE && real[type].poolRates[pool] >= RECRUITMENT_FLOOR;
		}

		/**
		 * Logs one row per type and pool and the family count, and returns the number of recruited
		 * cells.
		 *
		 * @param types     the names of the stimulated types
		 * @param poolNames the names of the pools
		 * @return the number of recruited cells
		 */
		int report(String[] types, String[] poolNames) {
			int recruitedCells = 0;
			for (int t = 0; t < real.length; t++) {
				for (int p = 0; p < real[t].poolRates.length; p++) {
					double[] sorted = shuffledRates(t, p);
					Arrays.sort(sorted);
					boolean recruited = recruited(t, p);
					if (recruited) recruitedCells++;
					log("recruitment=" + types[t] + "->" + poolNames[p]
							+ " realRate=" + real[t].poolRates[p] + " realActive=" + real[t].poolActive[p]
							+ " shuffledRates=" + Arrays.toString(sorted)
							+ " p=" + pValue(t, p) + " recruited=" + recruited);
				}
			}
			log("recruitedCells=" + recruitedCells + " cells=" + cells() + " shuffles=" + shuffled.length
					+ " familyMinimum=" + FAMILY_MINIMUM);
			return recruitedCells;
		}
	}
}
