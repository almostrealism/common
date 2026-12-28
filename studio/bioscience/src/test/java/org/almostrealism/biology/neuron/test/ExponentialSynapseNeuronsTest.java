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

package org.almostrealism.biology.neuron.test;

import io.almostrealism.lifecycle.Setup;
import io.almostrealism.relation.Producer;
import org.almostrealism.biology.neuron.ExponentialSynapseNeurons;
import org.almostrealism.biology.neuron.PoissonInput;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.time.SimulationRunner;
import org.almostrealism.time.Temporal;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.function.Supplier;

/**
 * Pins the step of {@link ExponentialSynapseNeurons} to the dynamics it documents, with the
 * constants of the Shiu et al. model (milliseconds and millivolts), and checks the statistics of
 * {@link PoissonInput}. Each test drives the population directly with an input built from the
 * runner's step counter, so the expected values follow from the equations alone.
 */
public class ExponentialSynapseNeuronsTest extends TestSuiteBase {
	/** The duration of one step. */
	private static final double DT = 0.1;

	/** The resting and reset potential. */
	private static final double REST = -52.0;

	/** The membrane time constant. */
	private static final double MEMBRANE_TIME = 20.0;

	/** The synaptic time constant. */
	private static final double SYNAPTIC_TIME = 5.0;

	/**
	 * Creates a population with the model's constants.
	 *
	 * @param count the number of neurons
	 * @return the population
	 */
	private ExponentialSynapseNeurons neurons(int count) {
		return new ExponentialSynapseNeurons(count, DT, REST, REST, -45.0, MEMBRANE_TIME, SYNAPTIC_TIME, 2.2);
	}

	/**
	 * Returns a value on step zero only.
	 *
	 * @param step  the step counter
	 * @param value the value of step zero
	 * @return a producer of the value on step zero and zero afterwards
	 */
	private CollectionProducer onFirstStep(PackedCollection step, double value) {
		return lessThan(cp(step), c(0.5), c(value), c(0.0));
	}

	/**
	 * Returns a runner that steps the population on a given input and returns it to rest before
	 * the first step.
	 *
	 * @param neurons the population
	 * @param step    the step counter
	 * @param input   producer of the {@code 2 * count} input values: membrane kicks, then synaptic
	 *                input
	 * @return the runner
	 */
	private SimulationRunner runner(ExponentialSynapseNeurons neurons, PackedCollection step,
									Producer<PackedCollection> input) {
		return new SimulationRunner(new DrivenNeurons(neurons, input), DT, step);
	}

	/** A population stepped on a fixed input, whose setup is the population's. */
	private static final class DrivenNeurons implements Temporal, Setup {
		/** The population. */
		private final ExponentialSynapseNeurons neurons;

		/** The input of every step. */
		private final Producer<PackedCollection> input;

		/**
		 * Creates the system.
		 *
		 * @param neurons the population
		 * @param input   the input of every step
		 */
		DrivenNeurons(ExponentialSynapseNeurons neurons, Producer<PackedCollection> input) {
			this.neurons = neurons;
			this.input = input;
		}

		@Override
		public Supplier<Runnable> tick() { return neurons.forward(input); }

		@Override
		public Supplier<Runnable> setup() { return neurons.setup(); }
	}

	/**
	 * After one synaptic input below threshold, the membrane follows the exact solution of the
	 * coupled equations: {@code v - v0 = g0 * tauS / (tauS - tauM) * (exp(-t / tauS) - exp(-t / tauM))}.
	 */
	@Test(timeout = 120000)
	public void membraneFollowsExactSolution() {
		int steps = 200;
		double g0 = 10.0;
		try (ExponentialSynapseNeurons neurons = neurons(1);
			 PackedCollection step = new PackedCollection(1)) {
			SimulationRunner runner = runner(neurons, step, concat(c(0.0), onFirstStep(step, g0)));
			SimulationRunner.Recording membrane = runner.record(cp(neurons.getMembrane()), 1, steps);
			runner.run(steps);

			double[] recorded = membrane.getBuffer().toArray();
			for (int j = 0; j < steps; j++) {
				double t = j * DT;
				double expected = REST + g0 * SYNAPTIC_TIME / (SYNAPTIC_TIME - MEMBRANE_TIME)
						* (Math.exp(-t / SYNAPTIC_TIME) - Math.exp(-t / MEMBRANE_TIME));
				Assert.assertEquals("step " + j, expected, recorded[j], 1e-4);
			}

			Assert.assertEquals(0.0, neurons.getSpikeCounts().toDouble(0), 0.0);
			runner.destroy();
		}
	}

	/**
	 * A kick above threshold makes the neuron spike on the next step, and the spike resets the
	 * membrane, clears the synaptic potential (including input that arrived on the same step) and
	 * starts the 22-step refractory countdown. Synaptic input arriving during the 21 held steps is
	 * discarded; the first active step after them adds it again.
	 */
	@Test(timeout = 120000)
	public void spikeResetsMembraneAndSynapse() {
		try (ExponentialSynapseNeurons neurons = neurons(1);
			 PackedCollection step = new PackedCollection(1)) {
			SimulationRunner runner = runner(neurons, step, concat(onFirstStep(step, 10.0), c(3.0)));
			runner.run(1);
			Assert.assertEquals(0.0, neurons.getSpikes().toDouble(0), 0.0);
			Assert.assertEquals(-42.0, neurons.getMembrane().toDouble(0), 1e-5);
			Assert.assertEquals(3.0, neurons.getSynapse().toDouble(0), 1e-6);

			runner.run(1);
			Assert.assertEquals(1.0, neurons.getSpikes().toDouble(0), 0.0);
			Assert.assertEquals(REST, neurons.getMembrane().toDouble(0), 1e-6);
			Assert.assertEquals(0.0, neurons.getSynapse().toDouble(0), 0.0);
			Assert.assertEquals(22, neurons.getRefractorySteps());
			Assert.assertEquals(22.0, neurons.getRefractory().toDouble(0), 0.0);
			Assert.assertEquals(1.0, neurons.getSpikeCounts().toDouble(0), 0.0);

			runner.run(21);
			Assert.assertEquals(REST, neurons.getMembrane().toDouble(0), 1e-6);
			Assert.assertEquals(0.0, neurons.getSynapse().toDouble(0), 0.0);

			runner.run(1);
			Assert.assertEquals(3.0, neurons.getSynapse().toDouble(0), 1e-6);
			runner.destroy();
		}
	}

	/**
	 * Under a supra-threshold kick on every step, a neuron with the refractory period spikes on
	 * steps {@code 1 + 23 k}: the kicks of the spike step and the 21 held steps after it are
	 * discarded, the kick of the first active step brings it above threshold, and it spikes on the
	 * step after, as in Brian2. An exempt neuron spikes on every other step, because the kick of a
	 * spike step is cleared by the reset.
	 */
	@Test(timeout = 120000)
	public void refractoryPeriodSetsTheInterval() {
		int steps = 220;
		try (ExponentialSynapseNeurons neurons = neurons(2);
			 PackedCollection exempt = new PackedCollection(2);
			 PackedCollection input = new PackedCollection(4);
			 PackedCollection step = new PackedCollection(1)) {
			exempt.fill(0.0, 1.0);
			input.fill(10.0, 10.0, 0.0, 0.0);
			neurons.exemptFromRefractoryPeriod(exempt);
			SimulationRunner runner = runner(neurons, step, cp(input));
			SimulationRunner.Recording spikes = runner.record(cp(neurons.getSpikes()), 1, steps);
			runner.run(steps);

			double[] recorded = spikes.getBuffer().toArray();
			for (int s = 0; s < steps; s++) {
				Assert.assertEquals("neuron 0 step " + s, s % 23 == 1 ? 1.0 : 0.0, recorded[2 * s], 0.0);
				Assert.assertEquals("neuron 1 step " + s, s % 2 == 1 ? 1.0 : 0.0, recorded[2 * s + 1], 0.0);
			}

			Assert.assertEquals(10.0, neurons.getSpikeCounts().toDouble(0), 0.0);
			Assert.assertEquals(110.0, neurons.getSpikeCounts().toDouble(1), 0.0);
			runner.destroy();
		}
	}

	/**
	 * A silenced neuron is stepped, spikes and is counted like any other, but the spike vector the
	 * population pushes on is zero for it on every step, while the spikes of an unsilenced neuron
	 * are pushed unchanged. Clearing the mask between steps restores the silenced neuron's output,
	 * because the mask is read on every step.
	 */
	@Test(timeout = 120000)
	public void silencedNeuronSpikesButPushesNothing() {
		int steps = 60;
		int restored = 11;
		try (ExponentialSynapseNeurons neurons = neurons(2);
			 PackedCollection silenced = new PackedCollection(2);
			 PackedCollection input = new PackedCollection(4);
			 PackedCollection pushed = new PackedCollection(2);
			 PackedCollection step = new PackedCollection(1)) {
			silenced.fill(0.0, 1.0);
			input.fill(10.0, 10.0, 0.0, 0.0);
			neurons.silenceOutput(silenced);
			neurons.getForward().setReceptor(protein -> a(cp(pushed), protein));
			SimulationRunner runner = runner(neurons, step, cp(input));
			SimulationRunner.Recording spikes = runner.record(cp(neurons.getSpikes()), 1, steps + restored);
			SimulationRunner.Recording output = runner.record(cp(pushed), 1, steps + restored);
			runner.run(steps);

			double[] recordedSpikes = spikes.getBuffer().toArray();
			double[] recordedOutput = output.getBuffer().toArray();
			for (int s = 0; s < steps; s++) {
				double expected = s % 23 == 1 ? 1.0 : 0.0;
				Assert.assertEquals("neuron 0 spike step " + s, expected, recordedSpikes[2 * s], 0.0);
				Assert.assertEquals("neuron 1 spike step " + s, expected, recordedSpikes[2 * s + 1], 0.0);
				Assert.assertEquals("neuron 0 output step " + s, expected, recordedOutput[2 * s], 0.0);
				Assert.assertEquals("neuron 1 output step " + s, 0.0, recordedOutput[2 * s + 1], 0.0);
			}

			Assert.assertEquals(3.0, neurons.getSpikeCounts().toDouble(0), 0.0);
			Assert.assertEquals(3.0, neurons.getSpikeCounts().toDouble(1), 0.0);

			silenced.clear();
			runner.run(restored);
			Assert.assertEquals(1.0, neurons.getSpikes().toDouble(1), 0.0);
			Assert.assertEquals(1.0, pushed.toDouble(1), 0.0);
			runner.destroy();
		}
	}

	/**
	 * Silencing rejects a mask that does not have one value per neuron, as the refractory
	 * exemption does.
	 */
	@Test(timeout = 120000)
	public void silenceOutputRejectsMismatchedMask() {
		try (ExponentialSynapseNeurons neurons = neurons(3);
			 PackedCollection small = new PackedCollection(2);
			 PackedCollection large = new PackedCollection(4)) {
			for (PackedCollection mask : new PackedCollection[] { small, large }) {
				try {
					neurons.silenceOutput(mask);
					Assert.fail("Accepted a mask of " + mask.getShape().getTotalSize() + " values");
				} catch (IllegalArgumentException expected) {
					log("rejected=" + expected.getMessage());
				}
			}
		}
	}

	/**
	 * A mask value above one, as a mask formed by adding two 0/1 masks gives a neuron in both,
	 * selects the neuron once. Under a supra-threshold kick on every step, neuron 1, exempt and
	 * silenced with mask value 2, spikes on every other step like a neuron with value 1, its
	 * refractory countdown is never negative, and the spike vector it pushes on is zero, never the
	 * negative spike a mask used as a factor would push. Neuron 0, with value 0 in both masks, keeps
	 * its full refractory period and pushes its spikes unchanged.
	 */
	@Test(timeout = 120000)
	public void maskAboveOneSelectsOnce() {
		int steps = 60;
		try (ExponentialSynapseNeurons neurons = neurons(2);
			 PackedCollection mask = new PackedCollection(2);
			 PackedCollection input = new PackedCollection(4);
			 PackedCollection pushed = new PackedCollection(2);
			 PackedCollection step = new PackedCollection(1)) {
			mask.fill(0.0, 2.0);
			input.fill(10.0, 10.0, 0.0, 0.0);
			neurons.exemptFromRefractoryPeriod(mask);
			neurons.silenceOutput(mask);
			neurons.getForward().setReceptor(protein -> a(cp(pushed), protein));
			SimulationRunner runner = runner(neurons, step, cp(input));
			SimulationRunner.Recording spikes = runner.record(cp(neurons.getSpikes()), 1, steps);
			SimulationRunner.Recording refractory = runner.record(cp(neurons.getRefractory()), 1, steps);
			SimulationRunner.Recording output = runner.record(cp(pushed), 1, steps);
			runner.run(steps);

			double[] recordedSpikes = spikes.getBuffer().toArray();
			double[] recordedRefractory = refractory.getBuffer().toArray();
			double[] recordedOutput = output.getBuffer().toArray();
			for (int s = 0; s < steps; s++) {
				double held = s % 23 == 1 ? 1.0 : 0.0;
				Assert.assertEquals("neuron 0 spike step " + s, held, recordedSpikes[2 * s], 0.0);
				Assert.assertEquals("neuron 0 output step " + s, held, recordedOutput[2 * s], 0.0);
				Assert.assertEquals("neuron 1 spike step " + s, s % 2 == 1 ? 1.0 : 0.0,
						recordedSpikes[2 * s + 1], 0.0);
				Assert.assertEquals("neuron 1 countdown step " + s, 0.0, recordedRefractory[2 * s + 1], 0.0);
				Assert.assertEquals("neuron 1 output step " + s, 0.0, recordedOutput[2 * s + 1], 0.0);
				Assert.assertTrue("neuron 0 countdown step " + s, recordedRefractory[2 * s] >= 0.0);
			}

			Assert.assertEquals(3.0, neurons.getSpikeCounts().toDouble(0), 0.0);
			Assert.assertEquals(30.0, neurons.getSpikeCounts().toDouble(1), 0.0);
			runner.destroy();
		}
	}

	/**
	 * With a rate per neuron, each neuron of a Poisson input is kicked with probability
	 * {@code rate * dt} for its own rate: two groups at 150 Hz and 50 Hz each receive a number of
	 * kicks within four standard deviations of its expectation, and a neuron whose rate is zero is
	 * never kicked.
	 */
	@Test(timeout = 120000)
	public void poissonPerNeuronRates() {
		int count = 900;
		int steps = 1000;
		double[] groupRates = { 150e-3, 50e-3, 0.0 };
		try (PackedCollection rates = new PackedCollection(count);
			 PackedCollection step = new PackedCollection(1);
			 PackedCollection total = new PackedCollection(count)) {
			rates.fill(150e-3, 50e-3, 0.0);
			PoissonInput poisson = new PoissonInput(rates, DT, 2.0, step, 11);
			Temporal system = () -> a(cp(total), cp(total).add(poisson.kicks()));
			SimulationRunner runner = new SimulationRunner(system, DT, step);
			runner.run(steps);

			double[] kicks = total.toArray();
			double[] groupKicks = new double[groupRates.length];
			for (int i = 0; i < count; i++) {
				groupKicks[i % groupRates.length] += kicks[i] / 2.0;
			}

			for (int g = 0; g < groupRates.length; g++) {
				double p = groupRates[g] * DT;
				double expected = count / (double) groupRates.length * steps * p;
				double deviation = Math.sqrt(expected * (1 - p));
				Assert.assertEquals("group " + g, expected, groupKicks[g], 4 * deviation);
			}

			Assert.assertEquals(0.0, groupKicks[2], 0.0);
			runner.destroy();
			poisson.destroy();
		}
	}

	/**
	 * Each target of a Poisson input is kicked with probability {@code rate * dt} per step,
	 * independently: over 1000 neurons and 1000 steps at 150 Hz the number of kicks is within four
	 * standard deviations of 15,000, a neuron outside the targets is never kicked, and a seed
	 * reproduces its draws.
	 */
	@Test(timeout = 120000)
	public void poissonKickRate() {
		int count = 1000;
		int steps = 1000;
		try (PackedCollection targets = new PackedCollection(count);
			 PackedCollection step = new PackedCollection(1);
			 PackedCollection total = new PackedCollection(count)) {
			targets.fill(1.0, 1.0, 1.0, 1.0, 0.0);
			PoissonInput poisson = new PoissonInput(150e-3, DT, 2.0, targets, step, 7);
			Temporal system = () -> a(cp(total), cp(total).add(poisson.kicks()));
			SimulationRunner runner = new SimulationRunner(system, DT, step);

			runner.run(steps);
			double[] first = total.toArray();
			double kicks = 0;
			for (int i = 0; i < count; i++) {
				if (i % 5 == 4) {
					Assert.assertEquals("untargeted neuron " + i, 0.0, first[i], 0.0);
				} else {
					kicks += first[i] / 2.0;
				}
			}

			double expected = 0.8 * count * steps * 150e-3 * DT;
			double deviation = Math.sqrt(expected * (1 - 150e-3 * DT));
			Assert.assertEquals(expected, kicks, 4 * deviation);

			total.clear();
			runner.reset();
			runner.run(steps);
			Assert.assertArrayEquals(first, total.toArray(), 0.0);

			runner.destroy();
			poisson.destroy();
		}
	}

	/**
	 * The constructor rejects a nonpositive step duration and a rate whose kick probability per
	 * step would exceed one (which would saturate the Bernoulli draw into a kick on every step),
	 * and accepts the boundary where {@code rate * dt} is exactly one.
	 */
	@Test(timeout = 120000)
	public void poissonRejectsInvalidParameters() {
		try (PackedCollection targets = new PackedCollection(4);
			 PackedCollection step = new PackedCollection(1)) {
			targets.fill(1.0, 1.0, 1.0, 0.0);
			assertConstructorRejected(-1.0, DT, targets, step);
			assertConstructorRejected(1.0, 0.0, targets, step);
			assertConstructorRejected(1.0, -DT, targets, step);
			assertConstructorRejected(20.0, DT, targets, step);
			new PoissonInput(10.0, DT, 2.0, targets, step, 0).destroy();
		}
	}

	/**
	 * Asserts that {@link PoissonInput}'s constructor rejects a rate and step duration with an
	 * {@link IllegalArgumentException}.
	 *
	 * @param rate    the rate
	 * @param dt      the step duration
	 * @param targets the targets
	 * @param step    the step counter
	 */
	private void assertConstructorRejected(double rate, double dt, PackedCollection targets, PackedCollection step) {
		try {
			new PoissonInput(rate, dt, 2.0, targets, step, 0).destroy();
			Assert.fail("Accepted rate " + rate + " and step " + dt);
		} catch (IllegalArgumentException expected) {
			log("rejected=" + expected.getMessage());
		}
	}
}
