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

import org.almostrealism.bioscience.connectome.ActivityDataset;
import org.almostrealism.bioscience.connectome.ConnectomeNetwork;
import org.almostrealism.bioscience.connectome.NeuronConnectome;
import org.almostrealism.bioscience.connectome.StimulusProtocol;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestProperties;
import org.almostrealism.util.TestUtils;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

/**
 * Generates at least {@value #TRIAL_SECONDS} trial-seconds of simulated activity and records the
 * throughput in trial-seconds per wall-clock second, together with the host, the backend and the
 * size of the run. Trials last one second, binned at {@value #BIN_STEPS} steps (10 ms). The
 * dataset is written under {@code results/} (not committed); its manifest records the seed,
 * protocol, connectome checksum and wall time.
 *
 * <p>Two substrates: the committed FlyWire 630 sugar circuit, under the three-group protocol of
 * {@link ActivityDatasetTest}, and the whole FlyWire 630 connectome, under a protocol over the
 * sugar and bitter gustatory receptor neurons, recording the neurons of the sugar circuit that are
 * not stimulated. Both runs take far longer than a pipeline test (the whole-brain run is projected
 * at about ten hours on the fastest measured machine), so the tests are long-running and excluded
 * from the pipeline profile; when asked for, a missing connectome fails the whole-brain test on
 * every host.</p>
 */
public class ActivityDatasetThroughputTest extends NeuronConnectomeChecks {
	/** The trial-seconds each run generates at least. */
	public static final int TRIAL_SECONDS = 2000;

	/** The steps of a bin: 10 ms. */
	public static final int BIN_STEPS = 100;

	/** The bins of a trial: one second. */
	public static final int BINS = 100;

	/** The seed of the first pass. */
	public static final int SEED = 0;

	/** The number of neurons recorded from the sugar circuit. */
	public static final int RECORDED = 256;

	/**
	 * {@value #TRIAL_SECONDS} one-second trials of the sugar circuit, 100 replicas at once, under
	 * the randomised three-group protocol, recording the first {@value #RECORDED} neurons in index
	 * order that the protocol does not stimulate (about 51M values, the size the programme plans a
	 * decoder's data at).
	 */
	@Test(timeout = 2400000)
	@TestDepth(2)
	@TestProperties(longRunning = true, excludeProfiles = TestUtils.PIPELINE)
	public void sugarCircuitTrialSeconds() throws IOException {
		try (NeuronConnectome connectome = NeuronConnectome.load(sugarCircuit())) {
			Set<Integer> sugar = new HashSet<>();
			IntStream.of(connectome.indicesOf(ConnectomeNetworkDatasetTest.SUGAR)).forEach(sugar::add);
			int[] recorded = IntStream.range(0, connectome.getNeuronCount())
					.filter(i -> !sugar.contains(i)).limit(RECORDED).toArray();
			assertGenerates("sugar-circuit", connectome, ActivityDatasetTest.randomised(connectome),
					recorded, 100, TRIAL_SECONDS);
		}
	}

	/**
	 * {@value #TRIAL_SECONDS} one-second trials (2,010, a multiple of the replicas) of the whole
	 * FlyWire 630 connectome, 30 replicas at once, the configuration of
	 * {@link ConnectomeNetworkDatasetTest}, under a protocol over the 21 sugar and the 21 bitter
	 * gustatory receptor neurons (each stimulated with probability one half, at 50 to 200 Hz, from
	 * an onset within the first 50 ms), recording the neurons of the committed sugar circuit that
	 * are not stimulated.
	 */
	@Test(timeout = 43200000)
	@TestDepth(2)
	@TestProperties(longRunning = true, excludeProfiles = TestUtils.PIPELINE)
	public void flywire630TrialSeconds() throws IOException {
		long[] circuit;
		try (NeuronConnectome fixture = NeuronConnectome.load(sugarCircuit())) {
			circuit = IntStream.range(0, fixture.getNeuronCount()).mapToLong(fixture::getBodyId).toArray();
		}

		try (NeuronConnectome connectome = NeuronConnectome.load(flywire630())) {
			StimulusProtocol protocol = new StimulusProtocol(List.of("sugar", "bitter"),
					new int[][] { connectome.indicesOf(ConnectomeNetworkDatasetTest.SUGAR),
							connectome.indicesOf(ConnectomeNetworkDatasetTest.BITTER) },
					ActivityDatasetTest.ACTIVE_PROBABILITY, ActivityDatasetTest.MIN_RATE,
					ActivityDatasetTest.MAX_RATE, ActivityDatasetTest.MAX_ONSET);
			Set<Long> stimulated = new HashSet<>();
			LongStream.concat(LongStream.of(ConnectomeNetworkDatasetTest.SUGAR),
					LongStream.of(ConnectomeNetworkDatasetTest.BITTER)).forEach(stimulated::add);
			int[] recorded = connectome.indicesOf(LongStream.of(circuit).filter(id -> !stimulated.contains(id)).toArray());
			assertGenerates("flywire-630", connectome, protocol, recorded, ConnectomeNetworkDatasetTest.REPLICAS,
					(TRIAL_SECONDS + ConnectomeNetworkDatasetTest.REPLICAS - 1)
							/ ConnectomeNetworkDatasetTest.REPLICAS * ConnectomeNetworkDatasetTest.REPLICAS);
		}
	}

	/**
	 * Generates a dataset of one-second trials, logs its throughput and conditions, and saves it
	 * under {@code results/activity-<name>}.
	 *
	 * @param name       the name of the substrate
	 * @param connectome the connectome
	 * @param protocol   the protocol
	 * @param recorded   the recorded neurons
	 * @param replicas   the replicas of the network
	 * @param trials     the trials, a multiple of the replicas
	 * @throws IOException if the dataset cannot be saved
	 */
	private void assertGenerates(String name, NeuronConnectome connectome, StimulusProtocol protocol,
						 int[] recorded, int replicas, int trials) throws IOException {
		ConnectomeNetwork network = new ConnectomeNetwork(connectome, replicas, 0.0, 0);
		try {
			ActivityDataset dataset = ActivityDataset.generate(network, protocol, recorded, BIN_STEPS, BINS, trials, SEED);
			double trialSeconds = trials * BIN_STEPS * BINS * ConnectomeNetwork.DT * 1e-3;
			double wallSeconds = dataset.getWallMillis() * 1e-3;
			double[] rates = dataset.getRates().toArray();
			double meanRate = Arrays.stream(rates).average().orElse(0.0);

			log("substrate=" + name + " host=" + InetAddress.getLocalHost().getHostName()
					+ " backend=" + Hardware.getLocalHardware().getDataContext().getName()
					+ " precision=" + Hardware.getLocalHardware().getPrecision()
					+ " neurons=" + connectome.getNeuronCount() + " edges=" + connectome.getEdgeCount()
					+ " recorded=" + recorded.length + " replicas=" + replicas + " trials=" + trials
					+ " seed=" + SEED);
			log("trialSeconds=" + trialSeconds + " wallSeconds=" + wallSeconds
					+ " trialSecondsPerWallSecond=" + trialSeconds / wallSeconds + " meanRecordedRate=" + meanRate);

			File directory = new File("results/activity-" + name);
			dataset.save(directory);
			log("saved=" + directory.getAbsolutePath());

			Assert.assertTrue(trialSeconds >= TRIAL_SECONDS);
			Assert.assertTrue("non-finite rate", Arrays.stream(rates).allMatch(Double::isFinite));
			Assert.assertTrue("no recorded neuron fired", meanRate > 0);
			dataset.destroy();
		} finally {
			network.destroy();
		}
	}
}
