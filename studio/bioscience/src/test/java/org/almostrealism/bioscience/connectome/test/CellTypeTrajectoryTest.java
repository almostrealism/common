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

import io.almostrealism.code.Precision;
import io.almostrealism.error.Try;
import io.almostrealism.profile.OperationProfileNode;
import io.almostrealism.streams.Semaphore;
import org.almostrealism.bioscience.connectome.CellTypeConnectome;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.RatePopulation;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.layers.ParameterUpdate;
import org.almostrealism.model.TrajectoryModel;
import org.almostrealism.time.SimulationRunner;
import org.almostrealism.time.Temporal;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Backpropagation through time on the committed 250-type MaleCNS sugar circuit: the scalar
 * {@link RatePopulation}, whose gain and time constant are now device-read collections, still
 * reaches the rates of the program it replaced, and a 200-step forward plus backward pass of a
 * {@link TrajectoryModel} with the gain and bias trainable is timed and profiled.
 */
public class CellTypeTrajectoryTest extends CellTypeRateChecks {
	/** The horizon of the timed pass. */
	private static final int HORIZON = 200;

	/** The readout interval of the timed pass. */
	private static final int READOUT_INTERVAL = 10;

	/**
	 * The largest absolute difference allowed at FP32 between the scalar population's rates and
	 * those of the constant program it replaced: twice the 1.24e-4 by which a single FP32 run of
	 * this experiment differs from the FP64 rates (the measurement {@link CellTypeSugarCircuitTest}
	 * documents), since each program carries its own FP32 error. Measured on a Mac Studio, the
	 * two programs differed by up to 1.3e-4, on Metal and on JNI FP32 alike.
	 */
	private static final double FP32_AGREEMENT = 2.5e-4;

	/** The number of timed repetitions of each pass. */
	private static final int REPETITIONS = 3;

	/**
	 * The scalar-constructor population reaches, after {@link #STEPS} steps of the sugar drive,
	 * the rates of the step it replaced, built here exactly as before: the gain and decay
	 * folded into the kernel as constants, {@code decay * r + (1 - decay) * f(gain * s (.) (W r) + input)}.
	 * At FP64 every rate agrees to 1e-6 relative (with an absolute floor for rates near zero); on
	 * a Mac Studio the largest difference measured 2.8e-15 relative. At FP32 the two programs
	 * round differently (the decay is formed in the kernel rather than folded as a constant, and
	 * the gain is read from memory) and the recurrence amplifies that rounding, so they are held
	 * to {@link #FP32_AGREEMENT}.
	 *
	 * @throws IOException if the circuit cannot be read
	 */
	@Test(timeout = 300000)
	public void scalarRatesMatchConstantProgram() throws IOException {
		try (CellTypeConnectome connectome = CellTypeConnectome.load(sugarCircuit());
			 RatePopulation population = population(connectome)) {
			int n = connectome.getTypeCount();
			int[] driven = indices(connectome, SUGAR_GRNS);
			double decay = Math.exp(-DT / TAU);
			PackedCollection rates = new PackedCollection(shape(n));
			PackedCollection next = new PackedCollection(shape(n));
			PackedCollection input = new PackedCollection(shape(n));
			CollectionProducer coupling = multiply(connectome.inverseTypeSizes(),
					matmul(cp(connectome.getWeights()), cp(rates)).reshape(shape(n)));
			CollectionProducer target = tanh(rectify(coupling.multiply(GAIN).add(cp(input))).divide(R_MAX))
					.multiply(R_MAX);
			Temporal constants = () -> {
				OperationList tick = new OperationList("Constant Rate Step");
				tick.add(a("constantUpdate", cp(next), cp(rates).multiply(decay).add(target.multiply(1.0 - decay))));
				tick.add(a("constantCopyBack", cp(rates), cp(next)));
				return tick;
			};

			SimulationRunner runner = new SimulationRunner(population, DT);
			double[] actual = responseRates(runner, population, driven, STEPS);

			cp(population.getDrive()).into(input).evaluate();
			SimulationRunner reference = new SimulationRunner(constants, DT);
			reference.run(STEPS);
			double[] expected = rates.toArray();

			boolean fp64 = Hardware.getLocalHardware().getPrecision() == Precision.FP64;
			double largest = 0.0;
			for (int i = 0; i < n; i++) {
				double bound = fp64 ? 1e-6 * Math.max(1.0, Math.abs(expected[i])) : FP32_AGREEMENT;
				double difference = Math.abs(expected[i] - actual[i]);
				largest = Math.max(largest, difference);
				Assert.assertTrue("type " + i + ": " + expected[i] + " against " + actual[i], difference <= bound);
			}

			log("backend=" + backend() + " largestDifference=" + largest
					+ " mn9=" + actual[connectome.indexOf(MN9)]);
			Try.runAll(List.of(reference::destroy, runner::destroy, rates::destroy,
					next::destroy, input::destroy));
		}
	}

	/**
	 * Times a 200-step forward and backward pass of the circuit with the gain and bias trainable,
	 * logs the adjoint/forward ratio, and saves the operation profile of one profiled pass to
	 * {@code results/cellTypeTrajectory.xml}. The gradients must be finite and not all zero.
	 *
	 * @throws IOException if the circuit cannot be read or the profile cannot be saved
	 */
	@Test(timeout = 1200000)
	public void forwardBackwardTiming() throws IOException {
		OperationProfileNode profile = new OperationProfileNode("cellTypeTrajectory");

		try (CellTypeConnectome connectome = CellTypeConnectome.load(sugarCircuit());
			 RatePopulation population = population(connectome)) {
			int n = connectome.getTypeCount();
			int[] driven = indices(connectome, SUGAR_GRNS);
			SimulationRunner driveSetup = new SimulationRunner(population, DT);
			responseRates(driveSetup, population, driven, 0);
			driveSetup.destroy();
			PackedCollection drive = repeat(HORIZON, cp(population.getDrive()))
					.reshape(shape(HORIZON, n)).evaluate();

			PackedCollection gradient = rand(shape(HORIZON / READOUT_INTERVAL, n), new Random(7))
					.multiply(2.0).subtract(1.0).evaluate();
			List<PackedCollection> captured = new ArrayList<>();
			TrajectoryModel model = new TrajectoryModel(population, DT, HORIZON,
					cp(population.getState()), READOUT_INTERVAL, profile);
			for (String name : List.of("gain", "bias")) {
				PackedCollection g = new PackedCollection(population.getParameters().get(name).getShape());
				captured.add(g);
				model.setParameterUpdate(name, (ParameterUpdate<PackedCollection>)
						(label, weights, grad) -> a("capture", cp(g), grad));
			}

			long compileStart = System.nanoTime();
			complete(model.submitForward(null, drive));
			complete(model.submitBackward(null, gradient));
			double firstPassSeconds = (System.nanoTime() - compileStart) / 1e9;

			long forwardNanos = 0;
			long backwardNanos = 0;
			for (int r = 0; r < REPETITIONS; r++) {
				long start = System.nanoTime();
				complete(model.submitForward(null, drive));
				long middle = System.nanoTime();
				complete(model.submitBackward(null, gradient));
				long end = System.nanoTime();
				forwardNanos += middle - start;
				backwardNanos += end - middle;
			}

			double forwardMillis = forwardNanos / 1e6 / REPETITIONS;
			double backwardMillis = backwardNanos / 1e6 / REPETITIONS;
			log("backend=" + backend() + " types=" + n + " steps=" + HORIZON
					+ " firstPassSeconds=" + firstPassSeconds
					+ " forwardMillis=" + forwardMillis + " backwardMillis=" + backwardMillis
					+ " adjointForwardRatio=" + backwardMillis / forwardMillis
					+ " forwardStepMicros=" + forwardMillis * 1e3 / HORIZON
					+ " adjointStepMicros=" + backwardMillis * 1e3 / HORIZON);

			double norm = 0.0;
			for (PackedCollection g : captured) {
				for (double v : g.toArray()) {
					Assert.assertTrue("non-finite gradient", Double.isFinite(v));
					norm += Math.abs(v);
				}
			}

			Assert.assertTrue("every gradient is zero", norm > 0.0);

			List<Runnable> releases = new ArrayList<>();
			releases.add(model::destroy);
			releases.add(drive::destroy);
			releases.add(gradient::destroy);
			captured.forEach(g -> releases.add(g::destroy));
			Try.runAll(releases);
		} finally {
			profile.save("results/cellTypeTrajectory.xml");
		}
	}

	/**
	 * Waits for a submission, so that its duration covers the work it issued.
	 *
	 * @param completion the completion of the submission, or {@code null} if it left nothing in flight
	 */
	private static void complete(Semaphore completion) {
		if (completion != null) completion.waitFor();
	}
}
