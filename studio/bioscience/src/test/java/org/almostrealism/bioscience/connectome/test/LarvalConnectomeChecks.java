/*
 * Copyright 2026 Michael Murray
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.almostrealism.bioscience.connectome.test;

import org.almostrealism.bioscience.connectome.ConnectomeNetwork;
import org.almostrealism.bioscience.connectome.NeuronConnectome;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.RatePopulation;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.time.SimulationRunner;
import org.junit.Assert;

import java.io.File;
import java.io.IOException;
import java.util.stream.DoubleStream;

/**
 * The two development runs of the larval whole-brain connectome of Winding et al. (2023), shared
 * by the test on the committed hand-made fixture ({@link LarvalConnectomeTest}) and the test on
 * the converted dataset ({@link LarvalConnectomeDatasetTest}): one spiking run of the Shiu et al.
 * (2024) model ({@link ConnectomeNetwork}) and one rate run of a {@link RatePopulation} over the
 * connectome as a dense matrix. The larval brain has about 3,000 neurons, so the dense matrix has
 * about 9M entries and fits on any device; it is the substrate on which training through time, a
 * decoder or an implant can iterate quickly before an adult connectome.
 *
 * <p>The larval dataset has no Brian2 reference, so these runs validate nothing about the
 * biology: each asserts only that the state stays finite (and, for the rate run, within the bound
 * of the activation) and that the driven neurons respond, and logs its throughput
 * ({@code perStepMicros=}, {@code simulatedPerWallSecond=}), never asserting a time.</p>
 */
public abstract class LarvalConnectomeChecks extends NeuronConnectomeChecks {
	/** The Poisson rate of the input to each driven neuron of the spiking run, in hertz. */
	public static final double POISSON_RATE = 150.0;

	/** The rate model's time step, in seconds. */
	public static final double RATE_DT = 1e-3;

	/** The rate model's time constant, in seconds. */
	public static final double RATE_TAU = 0.02;

	/** The rate model's maximum rate. */
	public static final double RATE_MAX = 100.0;

	/** The rate model's gain on the signed synapse count of each input. */
	public static final double RATE_GAIN = 0.003;

	/** The drive written into the input of each driven unit of the rate run. */
	public static final double RATE_DRIVE = 50.0;

	/**
	 * Runs the spiking model on a converted connectome with Poisson input to some neurons, logs
	 * its throughput and checks that the membrane stays finite and the network fires.
	 *
	 * @param directory  the converted connectome
	 * @param stimulated the neurons driven by Poisson input
	 * @param warmup     the steps run before timing, which include compiling the step
	 * @param steps      the steps timed
	 * @throws IOException if the connectome cannot be read
	 */
	protected void assertSpikingRun(File directory, int[] stimulated, int warmup, int steps) throws IOException {
		try (NeuronConnectome connectome = NeuronConnectome.load(directory)) {
			ConnectomeNetwork network = new ConnectomeNetwork(connectome, POISSON_RATE, 0, stimulated);
			try {
				SimulationRunner runner = network.getRunner();
				runner.run(warmup);
				long start = System.nanoTime();
				runner.run(steps);
				logThroughput("spiking", connectome, stimulated.length, steps,
						(System.nanoTime() - start) / 1e9, steps * ConnectomeNetwork.DT / 1000);

				Assert.assertTrue("non-finite membrane potential", DoubleStream.of(
						network.getNeurons().getMembrane().toArray()).allMatch(Double::isFinite));
				double spikes = DoubleStream.of(network.getNeurons().getSpikeCounts().toArray()).sum();
				log("totalSpikes=" + spikes);
				Assert.assertTrue("no neuron fired under the Poisson input", spikes > 0);
			} finally {
				network.destroy();
			}
		}
	}

	/**
	 * Runs a {@link RatePopulation} over the connectome's signed synapse counts as a dense
	 * {@code [N, N]} matrix with some units driven, logs its throughput and checks that every
	 * rate stays finite and within {@code [0, RATE_MAX]} and that the driven units respond.
	 *
	 * @param directory the converted connectome
	 * @param driven    the driven units
	 * @param warmup    the steps run before timing, which include compiling the step
	 * @param steps     the steps timed
	 * @throws IOException if the connectome cannot be read
	 */
	protected void assertRateRun(File directory, int[] driven, int warmup, int steps) throws IOException {
		try (NeuronConnectome connectome = NeuronConnectome.load(directory);
			 PackedCollection dense = cp(connectome.getWeights()).multiply(1.0).evaluate()) {
			int n = connectome.getNeuronCount();
			assertEquals((long) n * n, dense.getMemLength());

			RatePopulation population = new RatePopulation(dense.reshape(shape(n, n)), null,
					RATE_GAIN, RATE_DT, RATE_TAU, RATE_MAX);
			SimulationRunner runner = new SimulationRunner(population, RATE_DT);
			try {
				a(cp(population.getInput()), connectome.mask(driven).multiply(RATE_DRIVE)).get().run();
				runner.run(warmup);
				long start = System.nanoTime();
				runner.run(steps);
				logThroughput("rate", connectome, driven.length, steps,
						(System.nanoTime() - start) / 1e9, steps * RATE_DT);

				double[] rates = population.getRates().toArray();
				Assert.assertTrue("a rate left [0, " + RATE_MAX + "]", DoubleStream.of(rates)
						.allMatch(r -> Double.isFinite(r) && r >= 0.0 && r <= RATE_MAX));
				for (int unit : driven) {
					Assert.assertTrue("driven unit " + unit + " did not respond", rates[unit] > 0.0);
				}
			} finally {
				runner.destroy();
				population.destroy();
			}
		}
	}

	/**
	 * Logs the throughput of a timed run.
	 *
	 * @param model            the name of the model run
	 * @param connectome       the connectome
	 * @param driven           the number of driven neurons
	 * @param steps            the steps timed
	 * @param wallSeconds      the wall-clock time of those steps
	 * @param simulatedSeconds the simulated time of those steps
	 */
	private void logThroughput(String model, NeuronConnectome connectome, int driven, int steps,
							   double wallSeconds, double simulatedSeconds) {
		log("model=" + model + " backend=" + Hardware.getLocalHardware().getDataContext().getName()
				+ " neurons=" + connectome.getNeuronCount() + " edges=" + connectome.getEdgeCount()
				+ " driven=" + driven + " steps=" + steps);
		log("model=" + model + " perStepMicros=" + wallSeconds * 1e6 / steps
				+ " simulatedPerWallSecond=" + simulatedSeconds / wallSeconds);
	}
}
