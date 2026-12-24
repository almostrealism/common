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

package org.almostrealism.time.test;

import io.almostrealism.code.Precision;
import io.almostrealism.error.Try;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.streams.Semaphore;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.RatePopulation;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.time.DifferentiableTemporal;
import org.almostrealism.util.GradientTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.DoubleSupplier;
import java.util.function.Supplier;

/**
 * Fixtures shared by the backpropagation-through-time tests: a small {@link RatePopulation} whose
 * pre-activations stay clear of the rectifier's kink, a linear system with a closed-form adjoint,
 * readouts of the state alone, and the finite-difference comparison.
 *
 * <p>The fixtures keep every value of order one (rates, drives, readouts and time constants far
 * above the FP32 perturbation), so that a central difference at FP32 measures the gradient rather
 * than rounding.</p>
 *
 * <p>The finite-difference tolerances depend on the precision the active backend runs at:
 * {@code ε, rtol, atol = 1e-6, 1e-5, 1e-9} at FP64 and {@code 1e-2, 2e-2, 1e-5} at FP32.</p>
 */
public abstract class TrajectoryTestBase extends TestSuiteBase implements GradientTestFeatures {
	/** The time step of every population. */
	protected static final double DT = 0.05;

	/** The number of units. */
	protected static final int N = 8;

	/** The maximum rate of every population. */
	protected static final double RMAX = 6.0;

	/**
	 * Waits for a submission, so that its results may be read.
	 *
	 * @param completion the completion of the submission, or {@code null} if it left nothing in flight
	 */
	protected static void complete(Semaphore completion) {
		if (completion != null) completion.waitFor();
	}

	/** The smallest pre-activation every fixture keeps, so no difference crosses the kink. */
	protected static final double KINK_MARGIN = 0.3;

	/** Returns whether the active backend computes at FP64. */
	protected boolean isDoublePrecision() {
		return Hardware.getLocalHardware().getPrecision() == Precision.FP64;
	}

	/** Returns the perturbation of a central difference at the active precision. */
	protected double differenceStep() { return isDoublePrecision() ? 1e-6 : 1e-2; }

	/** Returns the relative tolerance at the active precision. */
	protected double relativeTolerance() { return isDoublePrecision() ? 1e-5 : 2e-2; }

	/** Returns the absolute tolerance at the active precision. */
	protected double absoluteTolerance() { return isDoublePrecision() ? 1e-9 : 1e-5; }

	/**
	 * Asserts {@code |a − n| ≤ rtol·max(|a|, |n|) + atol}.
	 *
	 * @param label    a description of the coordinate
	 * @param analytic the analytic gradient
	 * @param numeric  the finite-difference gradient
	 */
	protected void assertGradient(String label, double analytic, double numeric) {
		double bound = relativeTolerance() * Math.max(Math.abs(analytic), Math.abs(numeric))
				+ absoluteTolerance();
		Assert.assertTrue(label + ": analytic " + analytic + " numeric " + numeric,
				Math.abs(analytic - numeric) <= bound);
	}

	/**
	 * Returns the central difference {@code (L(x + ε e_i) − L(x − ε e_i)) / 2ε} of a loss with
	 * respect to element {@code i} of a collection, restoring the element afterwards.
	 *
	 * @param values the collection to perturb
	 * @param index  the element
	 * @param loss   evaluates the loss for the current values
	 * @return the numeric derivative
	 */
	protected double centralDifference(PackedCollection values, int index, DoubleSupplier loss) {
		try (Perturbation perturbation = new Perturbation(values)) {
			return perturbation.centralDifference(index, loss);
		}
	}

	/**
	 * Perturbs one element of a collection at a time through compiled assignments: the original
	 * values are copied once, and each perturbation writes the copy plus {@code delta} at the
	 * chosen element (a one-hot formed in the graph from a device-held index), so restoring the
	 * original is exact.
	 */
	protected class Perturbation implements Destroyable {
		/** A copy of its original contents. */
		private final PackedCollection original;
		/** The index of the perturbed element. */
		private final PackedCollection index;
		/** The perturbation. */
		private final PackedCollection delta;
		/** The compiled write of {@code original + delta · e_index}. */
		private final Runnable write;

		/**
		 * @param values the collection to perturb
		 */
		Perturbation(PackedCollection values) {
			int size = values.getMemLength();
			this.original = new PackedCollection(values.getShape());
			this.index = new PackedCollection(1);
			this.delta = new PackedCollection(1);
			cp(values).into(original).evaluate();
			CollectionProducer oneHot = TrajectoryTestBase.this.equals(integers(0, size), cp(index), cp(delta), c(0.0));
			this.write = a(cp(values), cp(original).add(oneHot.reshape(values.getShape()))).get();
		}

		/**
		 * Returns the central difference of the loss with respect to one element and restores it.
		 *
		 * @param element the element
		 * @param loss    evaluates the loss for the current values
		 * @return the numeric derivative
		 */
		double centralDifference(int element, DoubleSupplier loss) {
			double eps = differenceStep();
			index.fill((double) element);
			delta.fill(eps);
			write.run();
			double plus = loss.getAsDouble();
			delta.fill(-eps);
			write.run();
			double minus = loss.getAsDouble();
			delta.clear();
			write.run();
			return (plus - minus) / (2 * eps);
		}

		@Override
		public void destroy() {
			Try.runAll(List.of(() -> Destroyable.destroy(write), original::destroy,
					index::destroy, delta::destroy));
		}
	}

	/**
	 * Compares every listed element of an analytic gradient with the central difference of the
	 * loss with respect to the same element of the perturbed collection.
	 *
	 * @param label    the name of the collection
	 * @param analytic the analytic gradient, laid out like {@code values}
	 * @param values   the collection to perturb
	 * @param indices  the elements to check
	 * @param loss     evaluates the loss for the current values
	 */
	protected void assertGradients(String label, double[] analytic, PackedCollection values,
								   int[] indices, DoubleSupplier loss) {
		try (Perturbation perturbation = new Perturbation(values)) {
			for (int i : indices) {
				assertGradient(label + "[" + i + "]", analytic[i], perturbation.centralDifference(i, loss));
			}
		}
	}

	/**
	 * Returns {@code 0, 1, ..., count − 1}.
	 *
	 * @param count the number of indices
	 * @return the indices
	 */
	protected static int[] allIndices(int count) {
		int[] indices = new int[count];
		for (int i = 0; i < count; i++) indices[i] = i;
		return indices;
	}

	/**
	 * Returns {@code Σ a_i b_i}.
	 *
	 * @param a the first vector
	 * @param b the second vector
	 * @return the dot product
	 */
	protected static double dot(double[] a, double[] b) {
		double sum = 0.0;
		for (int i = 0; i < a.length; i++) sum += a[i] * b[i];
		return sum;
	}

	/**
	 * Returns a collection of uniform values in {@code [low, high)}.
	 *
	 * @param shape  the dimensions
	 * @param random the source of randomness
	 * @param low    the smallest value
	 * @param high   the bound of the largest value
	 * @return the collection
	 */
	protected PackedCollection uniform(Random random, double low, double high, int... shape) {
		return rand(shape(shape), random).multiply(high - low).add(low).evaluate();
	}

	/**
	 * Returns a drive sequence {@code (steps, N)} in {@code [1, 1.2)}, high enough that every
	 * pre-activation of a {@link Population} stays above {@link #KINK_MARGIN}.
	 *
	 * @param random the source of randomness
	 * @param steps  the horizon
	 * @return the drive sequence
	 */
	protected PackedCollection driveSequence(Random random, int steps) {
		return uniform(random, 1.0, 1.2, steps, N);
	}

	/**
	 * Returns an excitatory coupling matrix: every entry in {@code [0, 0.15)}, except that the
	 * units the readouts observe (the first 4) receive {@code [0.3, 0.5)} from the 4 they do not.
	 * Every pre-activation is then at least the drive, far from the kink, and the unobserved
	 * units reach the readout strongly enough that their gradients stand well above the rounding
	 * of an FP32 forward pass.
	 *
	 * @param random the source of randomness
	 * @return the {@code (N, N)} coupling matrix
	 */
	protected PackedCollection coupling(Random random) {
		CollectionProducer position = integers(0, N * N);
		CollectionProducer row = floor(position.divide(N));
		CollectionProducer column = position.subtract(row.multiply(N));
		CollectionProducer block = greaterThan(c(3.5), row, c(1.0), c(0.0))
				.multiply(greaterThan(column, c(3.5), c(1.0), c(0.0)));
		CollectionProducer base = rand(shape(N * N), random).multiply(0.15);
		CollectionProducer strong = rand(shape(N * N), random).multiply(0.2).add(0.3);
		return block.multiply(strong).add(c(1.0).subtract(block).multiply(base))
				.reshape(shape(N, N)).evaluate();
	}

	/**
	 * Returns the identity readout on the first 4 of the {@link #N} units.
	 *
	 * @param system the system whose state is read
	 * @return the readout, a function of the state alone
	 */
	protected CollectionProducer identityReadout(DifferentiableTemporal system) {
		return cp(system.getState()).subset(shape(4), 0);
	}

	/**
	 * Returns the non-linear readout {@code tanh(P r)} for a fixed {@code (4, N)} projection.
	 *
	 * @param system     the system whose state is read
	 * @param projection the fixed projection, borrowed
	 * @return the readout, a function of the state alone
	 */
	protected CollectionProducer tanhReadout(DifferentiableTemporal system, PackedCollection projection) {
		return tanh(matmul(cp(projection), cp(system.getState())).reshape(shape(4)));
	}

	/**
	 * A {@link RatePopulation} with a dense random coupling matrix, a positive row scale and
	 * per-unit or one-value gain and time constant, built with the collection constructor so the
	 * test owns every collection.
	 */
	protected class Population implements Destroyable {
		/** The coupling matrix. */
		final PackedCollection weights;
		/** The row scale. */
		final PackedCollection scale;
		/** The producer of the row scale given to the population. */
		final CollectionProducer scaleProducer;
		/** The gain. */
		final PackedCollection gain;
		/** The bias. */
		final PackedCollection bias;
		/** The time constant, or its logarithm for a log-parameterized population. */
		final PackedCollection tau;
		/** The population. */
		final RatePopulation population;

		/**
		 * @param seed    the random seed
		 * @param perUnit whether the gain and time constant hold one value per unit
		 */
		Population(long seed, boolean perUnit) {
			this(seed, perUnit, false);
		}

		/**
		 * @param seed        the random seed
		 * @param perUnit     whether the gain and time constant hold one value per unit
		 * @param logarithmic whether the population holds {@code log(tau)} as the trainable
		 *                    {@code "logTimeConstant"} parameter ({@link RatePopulation#withLogTimeConstant})
		 */
		Population(long seed, boolean perUnit, boolean logarithmic) {
			Random random = new Random(seed);
			weights = coupling(random);
			scale = uniform(random, 0.5, 1.0, N);
			scaleProducer = cp(scale);
			gain = perUnit ? uniform(random, 0.8, 1.2, N) : uniform(random, 0.8, 1.2, 1);
			bias = uniform(random, 0.0, 0.5, N);
			tau = perUnit ? uniform(random, 0.2, 0.4, N) : uniform(random, 0.2, 0.4, 1);
			if (logarithmic) {
				a(cp(tau), log(cp(tau))).get().run();
				population = RatePopulation.withLogTimeConstant(weights, scaleProducer, gain, bias, tau, DT, RMAX);
			} else {
				population = new RatePopulation(weights, scaleProducer, gain, bias, tau, DT, RMAX);
			}
		}

		/**
		 * Returns the pre-activation of every unit for the population's current state and drive.
		 *
		 * @return a producer of {@code g s (W r) + b + u}
		 */
		CollectionProducer preActivation() {
			CollectionProducer g = gain.getMemLength() == 1
					? repeat(N, cp(gain)).reshape(shape(N)) : cp(gain);
			return g.multiply(population.couplingInput()).add(cp(bias)).add(cp(population.getDrive()));
		}

		@Override
		public void destroy() {
			Try.runAll(List.of(population::destroy, weights::destroy, scale::destroy,
					gain::destroy, bias::destroy, tau::destroy));
		}
	}

	/**
	 * The linear system {@code r' = A r + u}, whose adjoint is {@code λ_t = Aᵀ λ_{t+1}} plus the
	 * readout injection, with {@code ∂L/∂A = Σ_t λ_{t+1} r_tᵀ} and {@code ∂L/∂u_t = λ_{t+1}}.
	 */
	protected static class LinearSystem implements DifferentiableTemporal, Destroyable {
		/** The coupling, borrowed. */
		final PackedCollection matrix;
		/** The state. */
		final PackedCollection state;
		/** The next-state buffer. */
		final PackedCollection next;
		/** The drive. */
		final PackedCollection drive;
		/** The parameters. */
		private final Map<String, PackedCollection> parameters;

		/**
		 * @param matrix the coupling {@code A}, {@code (N, N)}
		 */
		LinearSystem(PackedCollection matrix) {
			this.matrix = matrix;
			this.state = new PackedCollection(shape(N));
			this.next = new PackedCollection(shape(N));
			this.drive = new PackedCollection(shape(N));
			Map<String, PackedCollection> map = new LinkedHashMap<>();
			map.put("matrix", matrix);
			this.parameters = Collections.unmodifiableMap(map);
		}

		@Override
		public PackedCollection getState() { return state; }

		@Override
		public PackedCollection getDrive() { return drive; }

		@Override
		public CollectionProducer nextState() {
			return matmul(cp(matrix), cp(state)).reshape(shape(N)).add(cp(drive));
		}

		@Override
		public Map<String, PackedCollection> getParameters() { return parameters; }

		@Override
		public Supplier<Runnable> tick() {
			OperationList tick = new OperationList("Linear System Step");
			tick.add(a("linearUpdate", cp(next), nextState()));
			tick.add(a("linearCopyBack", cp(state), cp(next)));
			return tick;
		}

		@Override
		public void destroy() {
			Try.runAll(List.of(state::destroy, next::destroy, drive::destroy));
		}
	}
}
