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
import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import java.util.stream.StreamSupport;

/**
 * The sugar-sensing experiment of Shiu et al. (2024) on whole-brain connectomes, compared with the
 * authors' Brian2 model. Each experiment is the one its Brian2 reference's manifest describes:
 * Poisson input at a rate to the stimulated neurons, a number of trials of a duration (all trials
 * in one pass, one replica each) and a synapse weight. The mean rate of every neuron must agree
 * with the reference within the spread of two independent Brian2 runs:
 * <ul>
 *   <li>MN9, the proboscis motor neuron the experiment is known for, within 5%;</li>
 *   <li>over every neuron above 10 Hz in either run, a median relative difference of at most 3%
 *       and a 90th percentile of at most 8%;</li>
 *   <li>at least 48 of the 50 fastest neurons in common.</li>
 * </ul>
 * <p>As a negative control, the same input to as many neurons spread evenly over the connectome
 * leaves MN9 silent on FlyWire 630, and on MaleCNS drives each MN9 at no more than
 * {@link #MALE_CNS_CONTROL_FRACTION} of its sugar rate.</p>
 *
 * <p>On FlyWire 630 the references are written by {@code brian2_reference.py sugar}, which drives
 * the 21 sugar gustatory receptor neurons of the paper. Two more are written by
 * {@code brian2_reference.py experiment} on the converted FlyWire 630 connectome, for the
 * paper's two other manipulations: the sugar neurons at 100 Hz with a neuron silenced, and the
 * sugar neurons at 100 Hz against the 21 bitter gustatory receptor neurons at 40 Hz. On MaleCNS they are written by
 * {@code brian2_reference.py experiment --name male-cns_<rate>Hz}, which runs the same model on
 * the converted connectome and records the neurons it was asked to drive.</p>
 *
 * <p>The connectomes and the references live outside the repository, by default under
 * {@value NeuronConnectomeChecks#DERIVED}. An experiment on FlyWire 630 takes about 8 minutes, so
 * these tests are long-running and excluded from the pipeline profile: they run when asked for,
 * and then missing data fails the test on every host. The pipeline runs the same network on the
 * committed sugar circuit, the neurons the FlyWire experiment activates, against Brian2 spike for
 * spike ({@link ConnectomeNetworkTest}).</p>
 */
public class ConnectomeNetworkDatasetTest extends NeuronConnectomeChecks {
	/** The property or environment variable naming the directory of the FlyWire Brian2 references. */
	public static final String REFERENCE_PROPERTY = "AR_FLYWIRE_BRIAN2_REFERENCE";

	/** The property or environment variable naming the directory of the MaleCNS Brian2 references. */
	public static final String MALE_CNS_REFERENCE_PROPERTY = "AR_MALE_CNS_BRIAN2_REFERENCE";

	/** The FlyWire root id of MN9. */
	public static final long MN9 = 720575940660219265L;

	/** The MaleCNS body ids of the two MN9s, one on each side. */
	public static final long[] MALE_CNS_MN9 = { 10331L, 16949L };

	/** The FlyWire root ids of the 21 sugar gustatory receptor neurons. */
	public static final long[] SUGAR = {
			720575940624963786L, 720575940630233916L, 720575940637568838L, 720575940638202345L,
			720575940617000768L, 720575940630797113L, 720575940632889389L, 720575940621754367L,
			720575940621502051L, 720575940640649691L, 720575940639332736L, 720575940616885538L,
			720575940639198653L, 720575940620900446L, 720575940617937543L, 720575940632425919L,
			720575940633143833L, 720575940612670570L, 720575940628853239L, 720575940629176663L,
			720575940611875570L
	};

	/**
	 * The FlyWire root ids of the 21 bitter gustatory receptor neurons that the authors drive
	 * against the sugar neurons (the {@code neu_bitter} of their {@code figures.ipynb}).
	 */
	public static final long[] BITTER = {
			720575940621778381L, 720575940602353632L, 720575940617094208L, 720575940619197093L,
			720575940626287336L, 720575940618600651L, 720575940627692048L, 720575940630195909L,
			720575940646212996L, 720575940610483162L, 720575940645743412L, 720575940627578156L,
			720575940622298631L, 720575940621008895L, 720575940629146711L, 720575940610259370L,
			720575940610481370L, 720575940619028208L, 720575940614281266L, 720575940613061118L,
			720575940604027168L
	};

	/**
	 * The FlyWire root id of the fastest neuron of the 100 Hz sugar reference, which the silencing
	 * experiment silences, as the authors silence the most active neurons of a sugar experiment
	 * one at a time. It is not a sugar neuron: it fires through the connectome.
	 */
	public static final long SUGAR_100HZ_FASTEST = 720575940622695448L;

	/**
	 * The largest fraction of its 150 Hz sugar rate at which each MaleCNS MN9 may fire under the
	 * control input. It is the same relative scale as the MN9 agreement tolerance of
	 * {@link #assertRatesAgree}, a factor of 5 to 7 above both Brian2 runs of the published model on
	 * the control (0.75% and 0.96%), and it still fails any model in which arbitrary input drives
	 * MN9 to a twentieth of its sugar response. It was fixed before the verification run.
	 */
	public static final double MALE_CNS_CONTROL_FRACTION = 0.05;

	/** The number of trials of the experiment. */
	public static final int TRIALS = 30;

	/** The number of trials simulated at once: every trial of the experiment in one pass. */
	public static final int REPLICAS = TRIALS;

	/** The number of steps of the replica comparison. */
	public static final int REPLICA_STEPS = 400;

	/** The number of steps of one trial: 1 s. */
	public static final int STEPS = 10000;

	/**
	 * Returns the directory of a FlyWire 630 Brian2 reference, failing the calling test when it is
	 * absent.
	 *
	 * @param rate the Poisson rate of the experiment in hertz
	 * @return the directory
	 */
	private File reference(int rate) {
		return flywireReference("sugarR_630_" + rate + "Hz");
	}

	/**
	 * Returns the directory of a FlyWire 630 Brian2 reference by its experiment name, failing the
	 * calling test when it is absent.
	 *
	 * @param experiment the name of the experiment, the reference's directory
	 * @return the directory
	 */
	private File flywireReference(String experiment) {
		return reference(REFERENCE_PROPERTY, DERIVED + "/flywire/brian2-reference", experiment);
	}

	/**
	 * Returns the directory of a MaleCNS Brian2 reference, failing the calling test when it is
	 * absent.
	 *
	 * @param rate the Poisson rate of the experiment in hertz
	 * @return the directory
	 */
	private File maleCnsReference(int rate) {
		return reference(MALE_CNS_REFERENCE_PROPERTY, DERIVED + "/male-cns/brian2-reference", "male-cns_" + rate + "Hz");
	}

	/**
	 * Returns the directory of one Brian2 reference, failing the calling test when it is absent.
	 *
	 * @param property         the property naming the directory of the references
	 * @param defaultDirectory the directory of the references when the property is not set
	 * @param experiment       the name of the experiment, the reference's directory
	 * @return the directory
	 */
	private File reference(String property, String defaultDirectory, String experiment) {
		return new File(requireResourceIn(property, defaultDirectory, experiment + "/rates.safetensors",
				ComputeRequirement.GPU, ComputeRequirement.CPU), experiment);
	}

	/** Sugar input at 100 Hz agrees with Brian2. */
	@Test(timeout = 2400000)
	@TestDepth(2)
	@TestProperties(longRunning = true, excludeProfiles = TestUtils.PIPELINE)
	public void sugar100Hz() throws IOException {
		assertMatchesBrian2(flywire630(), reference(100), MN9);
	}

	/**
	 * Sugar input at 100 Hz with the fastest neuron of that experiment silenced agrees with
	 * Brian2's {@code brian2_reference.py experiment --stimulate-ids <sugar> --silence-ids <that
	 * neuron> --rate 100}. The silenced neuron keeps firing and is compared like every other.
	 */
	@Test(timeout = 2400000)
	@TestDepth(2)
	@TestProperties(longRunning = true, excludeProfiles = TestUtils.PIPELINE)
	public void sugar100HzFastestSilenced() throws IOException {
		File reference = flywireReference("sugar-silence-53886_630_100Hz");
		JsonObject manifest = json(reference, "manifest.json").getAsJsonObject();
		Assert.assertEquals(String.valueOf(SUGAR_100HZ_FASTEST),
				manifest.getAsJsonArray("silenced").get(0).getAsString());
		assertMatchesBrian2(flywire630(), reference, MN9);
	}

	/**
	 * Sugar input at 100 Hz against bitter input at 40 Hz, a point of the authors' figure on
	 * opposing tastes, agrees with Brian2's {@code brian2_reference.py experiment
	 * --stimulate-ids <sugar> --stimulate2-ids <bitter> --rate 100 --rate2 40}. Bitter input at
	 * this rate lowers MN9 by about a third. At 100 Hz it lowers MN9 to about 5 Hz, where two
	 * Brian2 runs of 30 trials differ by about 11%, so no simulation could be held to the MN9
	 * tolerance there (see the internals page).
	 */
	@Test(timeout = 2400000)
	@TestDepth(2)
	@TestProperties(longRunning = true, excludeProfiles = TestUtils.PIPELINE)
	public void sugar100HzAgainstBitter40Hz() throws IOException {
		File reference = flywireReference("sugar-bitter_630_100Hz_40Hz");
		JsonObject manifest = json(reference, "manifest.json").getAsJsonObject();
		Assert.assertArrayEquals(LongStream.of(BITTER).sorted().toArray(),
				LongStream.of(bodyIds(manifest, "stimulated2")).sorted().toArray());
		assertMatchesBrian2(flywire630(), reference, MN9);
	}

	/** Sugar input at 150 Hz, the model's default rate, agrees with Brian2. */
	@Test(timeout = 2400000)
	@TestDepth(2)
	@TestProperties(longRunning = true, excludeProfiles = TestUtils.PIPELINE)
	public void sugar150Hz() throws IOException {
		assertMatchesBrian2(flywire630(), reference(150), MN9);
	}

	/** Sugar input at 200 Hz agrees with Brian2. */
	@Test(timeout = 2400000)
	@TestDepth(2)
	@TestProperties(longRunning = true, excludeProfiles = TestUtils.PIPELINE)
	public void sugar200Hz() throws IOException {
		assertMatchesBrian2(flywire630(), reference(200), MN9);
	}

	/** The same input to 21 neurons spread evenly over FlyWire 630 leaves MN9 silent. */
	@Test(timeout = 2400000)
	@TestDepth(2)
	@TestProperties(longRunning = true, excludeProfiles = TestUtils.PIPELINE)
	public void nonGustatoryInputLeavesMn9Silent() throws IOException {
		try (NeuronConnectome connectome = NeuronConnectome.load(flywire630())) {
			assertControlLeavesMn9Silent(connectome, SUGAR.length, ConnectomeNetwork.SYNAPSE_WEIGHT,
					connectome.indicesOf(SUGAR), MN9);
		}
	}

	/** MaleCNS under the input of its 100 Hz reference agrees with Brian2. */
	@Test(timeout = 2400000)
	@TestDepth(2)
	@TestProperties(longRunning = true, excludeProfiles = TestUtils.PIPELINE)
	public void maleCns100Hz() throws IOException {
		assertMatchesBrian2(maleCns(), maleCnsReference(100), MALE_CNS_MN9);
	}

	/** MaleCNS under the input of its 150 Hz reference agrees with Brian2. */
	@Test(timeout = 2400000)
	@TestDepth(2)
	@TestProperties(longRunning = true, excludeProfiles = TestUtils.PIPELINE)
	public void maleCns150Hz() throws IOException {
		assertMatchesBrian2(maleCns(), maleCnsReference(150), MALE_CNS_MN9);
	}

	/** MaleCNS under the input of its 200 Hz reference agrees with Brian2. */
	@Test(timeout = 2400000)
	@TestDepth(2)
	@TestProperties(longRunning = true, excludeProfiles = TestUtils.PIPELINE)
	public void maleCns200Hz() throws IOException {
		assertMatchesBrian2(maleCns(), maleCnsReference(200), MALE_CNS_MN9);
	}

	/**
	 * Replica 0 of a network of {@link #REPLICAS} replicas of FlyWire 630 under sugar input emits
	 * exactly the spikes of a network of one replica. The two draw the same Poisson kicks for
	 * replica 0, so any difference is replicas leaking into one another. The delay line of the
	 * larger network holds 72.6M elements (logged), past the {@code 2^24} below which a single-precision
	 * backend represents every integer, so this also requires the delay line to be addressed
	 * exactly.
	 */
	@Test(timeout = 2400000)
	@TestDepth(2)
	@TestProperties(longRunning = true, excludeProfiles = TestUtils.PIPELINE)
	public void replicasMatchOneReplica() throws IOException {
		try (NeuronConnectome connectome = NeuronConnectome.load(flywire630())) {
			int n = connectome.getNeuronCount();
			double[] single = spikeCounts(connectome, 1);
			double[] batch = spikeCounts(connectome, REPLICAS);

			int active = (int) IntStream.range(0, n).filter(i -> single[i] > 0).count();
			int[] differing = IntStream.range(0, n).filter(i -> single[i] != batch[i]).toArray();
			log("activeNeurons=" + active + " differingNeurons=" + differing.length);
			Assert.assertTrue("only " + active + " neurons fired", active > 100);
			Assert.assertEquals("neurons whose replica-0 spike count differs from one replica's, first "
					+ Arrays.toString(Arrays.copyOf(differing, Math.min(10, differing.length))), 0, differing.length);
		}
	}

	/**
	 * Runs {@link #REPLICA_STEPS} steps of sugar input at 200 Hz on a network of a number of
	 * replicas and returns the spike counts of the neurons of replica 0.
	 *
	 * @param connectome the connectome
	 * @param replicas   the number of replicas
	 * @return the spike count of each neuron of replica 0
	 */
	private double[] spikeCounts(NeuronConnectome connectome, int replicas) {
		int n = connectome.getNeuronCount();
		ConnectomeNetwork network = new ConnectomeNetwork(connectome, replicas, 200.0, 0,
				connectome.indicesOf(SUGAR));
		log("replicas=" + replicas + " delayLineElements=" + network.getRing().getShape().getTotalSizeLong());
		network.getRunner().run(REPLICA_STEPS);
		double[] counts = Arrays.copyOf(network.getNeurons().getSpikeCounts().toArray(), n);
		network.destroy();
		return counts;
	}

	/**
	 * The input of the 150 Hz MaleCNS reference, given instead to as many positions spread evenly
	 * over the connectome (less any that fall on the gustatory class), drives each MN9 at no more
	 * than {@link #MALE_CNS_CONTROL_FRACTION} of its rate under sugar input in that reference.
	 *
	 * <p>The criterion is selectivity rather than silence, unlike the FlyWire control
	 * ({@link #nonGustatoryInputLeavesMn9Silent()}). Under the unchanged parameters of Shiu et al.,
	 * any such input ignites widespread activity on MaleCNS, which is denser than FlyWire, and the
	 * authors' own Brian2 model fires the left MN9 at 1.17 and 1.50 Hz under this exact input
	 * (0.75% and 0.96% of its 156.10 Hz sugar rate), so no correct simulation of the published model
	 * is silent here. What the model must still do is keep the sugar-specific readout an order of
	 * magnitude or more above the response to arbitrary input. The control drives 77 positions
	 * less those on the gustatory class; the number actually driven is logged as
	 * {@code controlNeurons=}.</p>
	 */
	@Test(timeout = 2400000)
	@TestDepth(2)
	@TestProperties(longRunning = true, excludeProfiles = TestUtils.PIPELINE)
	public void maleCnsNonGustatoryInputIsSelectiveForMn9() throws IOException {
		File reference = maleCnsReference(150);
		JsonObject manifest = json(reference, "manifest.json").getAsJsonObject();
		try (NeuronConnectome connectome = NeuronConnectome.load(maleCns());
			 StateDictionary brian = new StateDictionary(reference.getPath())) {
			int[] gustatory = IntStream.range(0, connectome.getNeuronCount())
					.filter(i -> "gustatory".equals(connectome.getNeuronClass(i))).toArray();
			double[] sugar = brian.get("rates").toArray();
			Assert.assertEquals(connectome.getNeuronCount(), sugar.length);
			assertControlIsSelectiveForMn9(connectome, manifest.getAsJsonArray("stimulated_indices").size(),
					synapseWeight(manifest), gustatory, sugar, MALE_CNS_MN9);
		}
	}

	/**
	 * Gives 150 Hz Poisson input to neurons spread evenly over a connectome, other than some
	 * excluded neurons, and asserts that MN9 stays silent.
	 *
	 * @param connectome    the connectome
	 * @param count         the number of positions the control neurons are spread over
	 * @param synapseWeight the synaptic potential of one synapse
	 * @param excluded      the indices of neurons the control must not drive
	 * @param mn9           the body ids of MN9
	 */
	protected void assertControlLeavesMn9Silent(NeuronConnectome connectome, int count, double synapseWeight,
												int[] excluded, long... mn9) {
		double[] rates = controlRates(connectome, count, synapseWeight, excluded);
		for (int index : connectome.indicesOf(mn9)) {
			log("mn9Rate=" + rates[index]);
			Assert.assertEquals(0.0, rates[index], 0.5);
		}
	}

	/**
	 * Gives 150 Hz Poisson input to neurons spread evenly over a connectome, other than some
	 * excluded neurons, and asserts that each MN9 fires at no more than
	 * {@link #MALE_CNS_CONTROL_FRACTION} of its rate under sugar input.
	 *
	 * @param connectome    the connectome
	 * @param count         the number of positions the control neurons are spread over
	 * @param synapseWeight the synaptic potential of one synapse
	 * @param excluded      the indices of neurons the control must not drive
	 * @param sugarRates    the rate of every neuron under sugar input at 150 Hz (the Brian2 reference)
	 * @param mn9           the body ids of MN9
	 */
	protected void assertControlIsSelectiveForMn9(NeuronConnectome connectome, int count, double synapseWeight,
												  int[] excluded, double[] sugarRates, long... mn9) {
		double[] rates = controlRates(connectome, count, synapseWeight, excluded);
		for (int index : connectome.indicesOf(mn9)) {
			double bound = MALE_CNS_CONTROL_FRACTION * sugarRates[index];
			log("mn9ControlRate=" + rates[index] + " mn9SugarReferenceRate=" + sugarRates[index]
					+ " mn9ControlRatio=" + rates[index] / sugarRates[index]);
			Assert.assertTrue("MN9 (neuron " + index + ") sugar reference rate " + sugarRates[index],
					sugarRates[index] > 0);
			Assert.assertTrue("MN9 (neuron " + index + ") control rate " + rates[index]
					+ " exceeds " + bound, rates[index] <= bound);
		}
	}

	/**
	 * Gives 150 Hz Poisson input, for {@link #TRIALS} trials of {@link #STEPS} steps, to
	 * {@code count} positions spread evenly over a connectome, dropping any that are excluded,
	 * and returns the mean rate of every neuron. The number of neurons actually driven is logged
	 * as {@code controlNeurons=}.
	 *
	 * @param connectome    the connectome
	 * @param count         the number of positions the control neurons are spread over
	 * @param synapseWeight the synaptic potential of one synapse
	 * @param excluded      the indices of neurons the control must not drive
	 * @return the mean rate of every neuron in hertz
	 */
	private double[] controlRates(NeuronConnectome connectome, int count, double synapseWeight, int[] excluded) {
		int n = connectome.getNeuronCount();
		Set<Integer> skip = new HashSet<>();
		for (int index : excluded) skip.add(index);
		int[] control = IntStream.range(0, count).map(i -> (int) ((i + 0.5) * n / count))
				.filter(i -> !skip.contains(i)).toArray();
		log("controlNeurons=" + control.length);

		ConnectomeNetwork network = new ConnectomeNetwork(connectome, null, synapseWeight, REPLICAS, 150.0, 0, control);
		double[] rates = network.meanRates(TRIALS, STEPS).evaluate().toArray();
		network.destroy();
		return rates;
	}

	/**
	 * Runs the experiment a Brian2 reference describes and compares the mean rate of every neuron
	 * with the reference's. The manifest gives the Poisson rate, the stimulated neurons (whose body
	 * ids must be the connectome's at those indices), the number and length of the trials, and the
	 * synapse weight (the model's when the manifest predates recording it), and, when it records
	 * them, a second stimulated set with its rate and the silenced neurons. Every trial runs at
	 * once, one replica each.
	 *
	 * @param directory the connectome directory
	 * @param reference the directory of the Brian2 reference
	 * @param recorded  the body ids of the neurons whose rate must agree within 5% (MN9)
	 * @throws IOException if the connectome or the reference cannot be read
	 */
	protected void assertMatchesBrian2(File directory, File reference, long... recorded) throws IOException {
		JsonObject manifest = json(reference, "manifest.json").getAsJsonObject();
		double rate = manifest.get("rate_hz").getAsDouble();
		int trials = manifest.get("trials").getAsInt();
		int steps = (int) Math.round(manifest.get("duration_s").getAsDouble() * 1000 / ConnectomeNetwork.DT);
		int[] stimulated = indices(manifest, "stimulated_indices");
		long[] stimulatedIds = bodyIds(manifest, "stimulated");
		int[] stimulated2 = indices(manifest, "stimulated2_indices");
		int[] silenced = indices(manifest, "silenced_indices");

		try (NeuronConnectome connectome = NeuronConnectome.load(directory);
			 StateDictionary brian = new StateDictionary(reference.getPath())) {
			double[] expected = brian.get("rates").toArray();
			Assert.assertEquals(connectome.getNeuronCount(), expected.length);
			Assert.assertArrayEquals("stimulated body ids", stimulatedIds,
					IntStream.of(stimulated).mapToLong(connectome::getBodyId).toArray());
			Assert.assertArrayEquals("second stimulated body ids", bodyIds(manifest, "stimulated2"),
					IntStream.of(stimulated2).mapToLong(connectome::getBodyId).toArray());
			Assert.assertArrayEquals("silenced body ids", bodyIds(manifest, "silenced"),
					IntStream.of(silenced).mapToLong(connectome::getBodyId).toArray());

			ConnectomeNetwork network = new ConnectomeNetwork(connectome, null, synapseWeight(manifest),
					trials, rate, 0, stimulated);
			if (stimulated2.length > 0) network.stimulate(manifest.get("rate2_hz").getAsDouble(), stimulated2);
			network.silence(silenced);
			long start = System.currentTimeMillis();
			double[] actual = network.meanRates(trials, steps).evaluate().toArray();
			log("experiment=" + manifest.get("experiment").getAsString() + " stimulated=" + stimulated.length
					+ " stimulated2=" + stimulated2.length + " silenced=" + silenced.length
					+ " simulatedSeconds=" + trials * steps * ConnectomeNetwork.DT / 1000
					+ " wallSeconds=" + (System.currentTimeMillis() - start) / 1000.0);
			network.destroy();

			assertRatesAgree(actual, expected, connectome.indicesOf(recorded));
		}
	}

	/**
	 * Returns the neuron indices a manifest records under a key, or none when it predates
	 * recording them.
	 *
	 * @param manifest the reference's manifest
	 * @param key      the key of the indices
	 * @return the indices
	 */
	private static int[] indices(JsonObject manifest, String key) {
		return !manifest.has(key) ? new int[0]
				: StreamSupport.stream(manifest.getAsJsonArray(key).spliterator(), false)
						.mapToInt(JsonElement::getAsInt).toArray();
	}

	/**
	 * Returns the body ids a manifest records under a key, as strings, or none when it predates
	 * recording them.
	 *
	 * @param manifest the reference's manifest
	 * @param key      the key of the body ids
	 * @return the body ids
	 */
	private static long[] bodyIds(JsonObject manifest, String key) {
		return !manifest.has(key) ? new long[0]
				: StreamSupport.stream(manifest.getAsJsonArray(key).spliterator(), false)
						.mapToLong(e -> Long.parseLong(e.getAsString())).toArray();
	}

	/**
	 * Returns the synapse weight a Brian2 reference ran with: the recorded one, or the model's for
	 * a manifest that predates recording it.
	 *
	 * @param manifest the reference's manifest
	 * @return the synaptic potential of one synapse in millivolts
	 */
	private static double synapseWeight(JsonObject manifest) {
		return manifest.has("synapse_mv") ? manifest.get("synapse_mv").getAsDouble() : ConnectomeNetwork.SYNAPSE_WEIGHT;
	}

	/**
	 * Asserts that two sets of mean rates agree within the tolerance of this test.
	 *
	 * @param actual   the rates of the network
	 * @param expected the rates of the reference
	 * @param mn9      the indices of MN9
	 */
	protected void assertRatesAgree(double[] actual, double[] expected, int... mn9) {
		double[] relative = IntStream.range(0, expected.length)
				.filter(i -> actual[i] > 10 || expected[i] > 10)
				.mapToDouble(i -> Math.abs(actual[i] - expected[i]) / Math.max(actual[i], expected[i]))
				.sorted().toArray();
		double median = relative[relative.length / 2];
		double p90 = relative[(int) (0.9 * (relative.length - 1))];
		Set<Integer> fastestActual = fastest(actual, 50);
		Set<Integer> fastestExpected = fastest(expected, 50);
		fastestActual.retainAll(fastestExpected);

		log("neuronsAbove10Hz=" + relative.length + " medianRelative=" + median + " p90Relative=" + p90
				+ " top50Overlap=" + fastestActual.size());
		for (int index : mn9) {
			log("mn9=" + actual[index] + " mn9Reference=" + expected[index]);
			Assert.assertEquals("MN9 (neuron " + index + ")", expected[index], actual[index], 0.05 * expected[index]);
		}
		Assert.assertTrue("median relative difference " + median, median <= 0.03);
		Assert.assertTrue("90th percentile relative difference " + p90, p90 <= 0.08);
		Assert.assertTrue("top-50 overlap " + fastestActual.size(), fastestActual.size() >= 48);
	}

	/**
	 * Returns the indices of the fastest neurons.
	 *
	 * @param rates the rate of every neuron
	 * @param count the number of neurons to return
	 * @return the indices of the {@code count} highest rates
	 */
	private static Set<Integer> fastest(double[] rates, int count) {
		Integer[] order = IntStream.range(0, rates.length).boxed().toArray(Integer[]::new);
		Arrays.sort(order, Comparator.comparingDouble(i -> -rates[i]));
		return new HashSet<>(Arrays.asList(order).subList(0, count));
	}
}
