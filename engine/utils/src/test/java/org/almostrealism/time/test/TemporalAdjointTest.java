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

import io.almostrealism.error.Try;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.CollectionRowGatherComputation;
import org.almostrealism.collect.computations.DynamicCollectionProducer;
import org.almostrealism.time.DifferentiableTemporal;
import org.almostrealism.time.SimulationRunner;
import org.almostrealism.time.TemporalAdjoint;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Checks {@link TemporalAdjoint} driven directly by a {@link SimulationRunner}, without any model:
 * its accumulators, adjoint state and drive gradient against central finite differences of
 * {@code Σ G·readout}, the timing of its restore and readout injection, the final-state restore,
 * a non-linear readout, a linear system with a closed-form adjoint, and the size of its step.
 */
public class TemporalAdjointTest extends TrajectoryTestBase {
	/** An addition to a unit's drive that outweighs the largest input its coupling can give it. */
	private static final double SILENCING_DRIVE = -12.0;

	/**
	 * A forward run of a system recorded as a trainer records it: the initial state and the drive
	 * rows are written by boundary inputs, and the trajectory, drive, final state and readout are
	 * recorded. It also holds the adjoint built over those recordings.
	 */
	private class RecordedRun implements Destroyable {
		/** The system. */
		final DifferentiableTemporal system;
		/** The horizon. */
		final int steps;
		/** The readout. */
		final CollectionProducer readout;
		/** The drive sequence, {@code (steps, N)}. */
		final PackedCollection drive;
		/** The initial state. */
		final PackedCollection initial;
		/** The hand-supplied loss gradient. */
		final PackedCollection lossGradient;
		/** The forward step counter. */
		final PackedCollection step;
		/** The forward runner. */
		final SimulationRunner forward;
		/** The before-step state recording. */
		final SimulationRunner.Recording trajectory;
		/** The before-step drive recording. */
		final SimulationRunner.Recording drives;
		/** The final state. */
		final SimulationRunner.Recording finalState;
		/** The readout recording. */
		final SimulationRunner.Recording output;
		/** The drive gradient. */
		final PackedCollection driveGradient;
		/** The adjoint, once built. */
		TemporalAdjoint adjoint;
		/** The adjoint runner, once built. */
		SimulationRunner adjointRunner;

		/**
		 * @param system   the system
		 * @param steps    the horizon
		 * @param interval the readout interval
		 * @param readout  the readout
		 * @param seed     the seed of the drive, initial state and loss gradient
		 */
		RecordedRun(DifferentiableTemporal system, int steps, int interval,
					CollectionProducer readout, long seed) {
			Random random = new Random(seed);
			this.system = system;
			this.steps = steps;
			this.readout = readout;
			this.drive = driveSequence(random, steps);
			this.initial = uniform(random, 0.0, 3.0, N);
			this.lossGradient = uniform(random, 0.5, 1.0, steps / interval, 4);
			this.step = new PackedCollection(1);
			this.driveGradient = new PackedCollection(shape(steps, N));

			PackedCollection state = system.getState();
			PackedCollection d = system.getDrive();
			forward = new SimulationRunner(system, DT, step);
			forward.addInput(steps, a(cp(state), cp(initial)));
			forward.addInput(1, a(cp(d), rows(shape(1, N), cp(drive), cp(step)).reshape(d.getShape())));
			trajectory = forward.recordBeforeStep(cp(state), 1, steps);
			drives = forward.recordBeforeStep(cp(d), 1, steps);
			finalState = forward.record(cp(state), steps, 1);
			output = forward.record(readout, interval, steps / interval);
		}

		/**
		 * Runs the forward and returns {@code Σ G·readout}.
		 *
		 * @return the loss
		 */
		double loss() {
			forward.reset();
			forward.run(steps);
			return dot(output.getBuffer().toArray(), lossGradient.toArray());
		}

		/**
		 * Builds the adjoint over the recordings with the given targets and its runner.
		 *
		 * @param targets the targets
		 */
		void buildAdjoint(List<Producer<PackedCollection>> targets) {
			adjoint = new TemporalAdjoint(system, trajectory.getBuffer(), drives.getBuffer(),
					finalState.getBuffer(), readout, lossGradient, driveGradient, targets);
			adjointRunner = adjoint.runner(DT, null);
		}

		/** Runs the adjoint sweep from its initial condition. */
		void backward() {
			adjointRunner.reset();
			adjointRunner.run(steps);
		}

		@Override
		public void destroy() {
			List<Runnable> releases = new ArrayList<>();
			if (adjointRunner != null) releases.add(adjointRunner::destroy);
			if (adjoint != null) releases.add(adjoint::destroy);
			releases.add(forward::destroy);
			releases.add(drive::destroy);
			releases.add(initial::destroy);
			releases.add(lossGradient::destroy);
			releases.add(step::destroy);
			releases.add(driveGradient::destroy);
			Try.runAll(releases);
		}
	}

	/**
	 * Checks a {@link org.almostrealism.graph.RatePopulation}'s accumulated gradients with respect
	 * to the coupling matrix, gain, bias, time constant and row scale, its adjoint state
	 * {@code ∂L/∂r_0} and sampled rows of its drive gradient, against central differences.
	 *
	 * @param steps    the horizon
	 * @param interval the readout interval
	 * @param tanh     whether the readout is the non-linear {@code tanh(P r)}
	 * @param silent   units driven so far below the rectifier's kink that they are inactive at every
	 *                 step, while every other unit stays above it
	 */
	private void checkPopulation(int steps, int interval, boolean tanh, int... silent) {
		Population p = new Population(7 + steps, true);
		PackedCollection projection = uniform(new Random(3), -0.1, 0.1, 4, N);
		CollectionProducer readout = tanh ? tanhReadout(p.population, projection)
				: identityReadout(p.population);
		RecordedRun run = new RecordedRun(p.population, steps, interval, readout, 11 + steps);
		if (silent.length > 0) {
			CollectionProducer inhibition = zeros(shape(N));
			for (int unit : silent) inhibition = inhibition.add(oneHot(N, unit).multiply(SILENCING_DRIVE));
			a(cp(run.drive), cp(run.drive).add(inhibition.traverse(0).repeat(steps).reshape(shape(steps, N)))).get().run();
		}

		SimulationRunner.Recording pre = run.forward.recordBeforeStep(p.preActivation(), 1, steps);

		List<Producer<PackedCollection>> targets = new ArrayList<>();
		targets.add(cp(p.weights));
		targets.add(cp(p.gain));
		targets.add(cp(p.bias));
		targets.add(cp(p.tau));
		targets.add(p.scaleProducer);
		run.buildAdjoint(targets);

		run.loss();
		double[] preActivations = pre.getBuffer().toArray();
		for (int i = 0; i < preActivations.length; i++) {
			int unit = i % N;
			double sign = Arrays.stream(silent).anyMatch(s -> s == unit) ? -1.0 : 1.0;
			Assert.assertTrue("pre-activation " + preActivations[i] + " of unit " + unit
					+ " is on the wrong side of, or too close to, the kink", sign * preActivations[i] > KINK_MARGIN);
		}

		run.backward();

		List<PackedCollection> acc = run.adjoint.getAccumulators();
		double[] lambda = run.adjoint.getAdjointState().toArray();
		double[] driveGradient = run.driveGradient.toArray();
		assertGradients("weights", acc.get(0).toArray(), p.weights,
				new int[] {0, 9, 18, 27, 36, 45, 54, 63}, run::loss);
		assertGradients("gain", acc.get(1).toArray(), p.gain, allIndices(N), run::loss);
		assertGradients("bias", acc.get(2).toArray(), p.bias, allIndices(N), run::loss);
		assertGradients("tau", acc.get(3).toArray(), p.tau, allIndices(N), run::loss);
		assertGradients("scale", acc.get(4).toArray(), p.scale, allIndices(N), run::loss);
		assertGradients("initial", lambda, run.initial, allIndices(N), run::loss);
		assertGradients("drive", driveGradient, run.drive,
				new int[] {0, 3, N * (steps - 1) + 5, N * (steps / 2) + 1}, run::loss);

		run.destroy();
		p.destroy();
		projection.destroy();
	}

	/** One step, identity readout at every step. */
	@Test(timeout = 600000)
	public void populationOneStep() {
		checkPopulation(1, 1, false);
	}

	/** Ten steps, identity readout at every step. */
	@Test(timeout = 600000)
	public void populationTenSteps() {
		checkPopulation(10, 1, false);
	}

	/** Ten steps, identity readout every fifth step. */
	@Test(timeout = 600000)
	public void populationReadoutInterval() {
		checkPopulation(10, 5, false);
	}

	/**
	 * Ten steps with the non-linear readout {@code tanh(P r)} every fifth step, so that
	 * {@code h.delta} depends on the state the injection reads.
	 */
	@Test(timeout = 600000)
	public void populationNonLinearReadout() {
		checkPopulation(10, 5, true);
	}

	/**
	 * Ten steps in which one unit the readout observes and one it does not stay below the
	 * rectifier's kink. Their rates only decay, so no gradient reaches their own input: the gain,
	 * bias, row scale, incoming weights and drive of a silent unit have none, while its initial rate
	 * and time constant still do.
	 */
	@Test(timeout = 600000)
	public void populationSilentUnits() {
		checkPopulation(10, 5, false, 1, 6);
	}

	/** The restore and injection rows of {@link #checkRestoreAndInjection} at a short interval. */
	@Test(timeout = 300000)
	public void restoreAndInjectionTiming() {
		checkRestoreAndInjection(12, 3);
	}

	/**
	 * The injected row is exact at intervals whose reciprocal is inexact. A backend compiling with
	 * fast math divides by a constant by multiplying with its reciprocal, and
	 * {@code 82 * (1 / 41)} at FP32 and {@code 98 * (1 / 49)} at FP64 are just below 2, so a row
	 * selected by a quotient that is a whole number would be truncated to the one before it. The
	 * injection must divide the forward time, whose quotient is not whole when it is due.
	 */
	@Test(timeout = 300000)
	public void injectionRowWithInexactReciprocal() {
		checkRestoreAndInjection(123, 41);
		checkRestoreAndInjection(147, 49);
	}

	/**
	 * With {@code A = 0} the state VJP is zero, so {@code λ} before adjoint step {@code m} (recorded
	 * after the injection) is exactly the injected row: {@code G_{(T−m)/k−1}} when {@code m} is a
	 * multiple of {@code k}, and zero otherwise. An after-step recording of the state shows that
	 * adjoint step {@code m} restored trajectory row {@code T−1−m}.
	 *
	 * @param steps    the horizon
	 * @param interval the readout interval
	 */
	private void checkRestoreAndInjection(int steps, int interval) {
		PackedCollection zero = new PackedCollection(shape(N, N));
		LinearSystem system = new LinearSystem(zero);
		RecordedRun run = new RecordedRun(system, steps, interval, identityReadout(system), 5);
		run.buildAdjoint(new ArrayList<>());
		SimulationRunner.Recording lambdas = run.adjointRunner.recordBeforeStep(
				cp(run.adjoint.getAdjointState()), 1, steps);
		SimulationRunner.Recording restored = run.adjointRunner.record(cp(system.getState()), 1, steps);

		run.loss();
		run.backward();

		double[] g = run.lossGradient.toArray();
		double[] l = lambdas.getBuffer().toArray();
		double[] r = restored.getBuffer().toArray();
		double[] trajectory = run.trajectory.getBuffer().toArray();
		for (int m = 0; m < steps; m++) {
			int t = steps - 1 - m;
			for (int i = 0; i < N; i++) {
				double expected = 0.0;
				if (m % interval == 0 && i < 4) expected = g[((steps - m) / interval - 1) * 4 + i];
				assertEquals(expected, l[m * N + i], 1e-6);
				assertEquals(trajectory[t * N + i], r[m * N + i], 1e-6);
			}
		}

		run.destroy();
		system.destroy();
		zero.destroy();
	}

	/**
	 * The injection before adjoint step 0 reads the recorded final state even when the state
	 * collection is overwritten between the forward and the sweep: with the non-linear readout,
	 * the gradients equal those of an untouched sweep.
	 */
	@Test(timeout = 300000)
	public void finalStateRestore() {
		Population p = new Population(21, true);
		PackedCollection projection = uniform(new Random(4), -0.1, 0.1, 4, N);
		RecordedRun run = new RecordedRun(p.population, 10, 5, tanhReadout(p.population, projection), 6);
		List<Producer<PackedCollection>> targets = new ArrayList<>();
		targets.add(cp(p.gain));
		run.buildAdjoint(targets);

		run.loss();
		run.backward();
		double[] gain = run.adjoint.getAccumulators().get(0).toArray();
		double[] lambda = run.adjoint.getAdjointState().toArray();
		double[] drive = run.driveGradient.toArray();

		run.loss();
		p.population.getState().fill(-50.0);
		run.backward();
		Assert.assertArrayEquals(gain, run.adjoint.getAccumulators().get(0).toArray(), 1e-9);
		Assert.assertArrayEquals(lambda, run.adjoint.getAdjointState().toArray(), 1e-9);
		Assert.assertArrayEquals(drive, run.driveGradient.toArray(), 1e-9);

		run.destroy();
		p.destroy();
		projection.destroy();
	}

	/**
	 * A system other than {@link org.almostrealism.graph.RatePopulation}: for the linear system
	 * {@code r' = A r + u} the sweep matches the closed form computed on the host,
	 * {@code λ_t = Aᵀ λ_{t+1} + injection}, {@code ∂L/∂A = Σ λ_{t+1} r_tᵀ},
	 * {@code ∂L/∂u_t = λ_{t+1}}, and the central differences.
	 */
	@Test(timeout = 300000)
	public void linearSystemClosedForm() {
		int steps = 10;
		int interval = 2;
		PackedCollection matrix = uniform(new Random(8), -0.2, 0.2, N, N);
		LinearSystem system = new LinearSystem(matrix);
		RecordedRun run = new RecordedRun(system, steps, interval, identityReadout(system), 9);
		List<Producer<PackedCollection>> targets = new ArrayList<>();
		targets.add(cp(matrix));
		run.buildAdjoint(targets);

		run.loss();
		run.backward();

		double[] a = matrix.toArray();
		double[] g = run.lossGradient.toArray();
		double[] trajectory = run.trajectory.getBuffer().toArray();
		double[] lambda = new double[N];
		double[] gradA = new double[N * N];
		double[] gradU = new double[steps * N];
		for (int t = steps; t >= 1; t--) {
			if (t % interval == 0) {
				for (int i = 0; i < 4; i++) lambda[i] += g[(t / interval - 1) * 4 + i];
			}

			int s = t - 1;
			for (int i = 0; i < N; i++) {
				gradU[s * N + i] = lambda[i];
				for (int j = 0; j < N; j++) gradA[i * N + j] += lambda[i] * trajectory[s * N + j];
			}

			double[] next = new double[N];
			for (int j = 0; j < N; j++) {
				for (int i = 0; i < N; i++) next[j] += a[i * N + j] * lambda[i];
			}

			lambda = next;
		}

		double tolerance = isDoublePrecision() ? 1e-9 : 1e-4;
		Assert.assertArrayEquals(gradA, run.adjoint.getAccumulators().get(0).toArray(), tolerance);
		Assert.assertArrayEquals(gradU, run.driveGradient.toArray(), tolerance);
		Assert.assertArrayEquals(lambda, run.adjoint.getAdjointState().toArray(), tolerance);
		assertGradients("matrix", gradA, matrix, new int[] {0, 10, 23, 63}, run::loss);
		assertGradients("initial", lambda, run.initial, allIndices(N), run::loss);

		run.destroy();
		system.destroy();
		matrix.destroy();
	}

	/**
	 * A readout that reads the drive, or a target the gradient is accumulated for, is rejected when
	 * the adjoint is built, because the injection would leave its contribution out of the gradient;
	 * the same readout is accepted when the collection it reads is not a target.
	 */
	@Test(timeout = 120000)
	public void rejectsReadoutOfMoreThanState() {
		Population p = new Population(51, true);
		CollectionProducer state = identityReadout(p.population);
		CollectionProducer drive = state.add(cp(p.population.getDrive()).subset(shape(4), 0));
		CollectionProducer gain = state.multiply(cp(p.gain).subset(shape(4), 0));

		assertReadoutRejected(p, drive, List.of());
		assertReadoutRejected(p, gain, List.of(cp(p.bias), cp(p.gain)));

		RecordedRun run = new RecordedRun(p.population, 2, 1, gain, 2);
		run.buildAdjoint(List.of(cp(p.bias)));
		run.destroy();
		p.destroy();
	}

	/**
	 * A readout that reads a target through a closure hides that memory from a walk of its process
	 * tree, so it is rejected although no region the walk finds overlaps the target.
	 */
	@Test(timeout = 120000)
	public void rejectsReadoutWhoseMemoryIsHidden() {
		Population p = new Population(52, true);
		PackedCollection scale = p.gain.range(shape(4));
		CollectionProducer hidden = identityReadout(p.population)
				.multiply(new DynamicCollectionProducer(shape(4), args -> scale));

		assertReadoutRejected(p, hidden, List.of(cp(p.gain)));
		p.destroy();
	}

	/**
	 * Asserts that no adjoint can be built with the given readout and targets.
	 *
	 * @param p       the population
	 * @param readout the readout
	 * @param targets the targets
	 */
	private void assertReadoutRejected(Population p, CollectionProducer readout,
									   List<Producer<PackedCollection>> targets) {
		RecordedRun run = new RecordedRun(p.population, 2, 1, readout, 2);
		try {
			run.buildAdjoint(targets);
			Assert.fail("The readout must be rejected");
		} catch (IllegalArgumentException expected) {
			log(expected.getMessage());
		} finally {
			run.destroy();
		}
	}

	/**
	 * The readout interval follows from the rows of the loss gradient, so a loss gradient whose
	 * number of rows does not divide the steps of the trajectory is rejected.
	 */
	@Test(timeout = 120000)
	public void rejectsLossGradientThatDoesNotDivideTheHorizon() {
		Population p = new Population(61, true);
		RecordedRun run = new RecordedRun(p.population, 4, 2, identityReadout(p.population), 2);
		PackedCollection uneven = new PackedCollection(shape(3, 4));

		try {
			new TemporalAdjoint(p.population, run.trajectory.getBuffer(), run.drives.getBuffer(),
					run.finalState.getBuffer(), run.readout, uneven, run.driveGradient, List.of());
			Assert.fail("The loss gradient must be rejected");
		} catch (IllegalArgumentException expected) {
			log(expected.getMessage());
		} finally {
			Try.runAll(List.of(run::destroy, uneven::destroy, p::destroy));
		}
	}

	/**
	 * No computation in an adjoint step (the restore, the VJPs with respect to the state, the drive
	 * and every vector parameter, and the copy back) is larger than the forward step's largest, so
	 * none of them forms an {@code N × N} Jacobian. The horizon is one step, so that the recordings
	 * are no larger than one row. The coupling matrix is not a target here, because its gradient
	 * has {@code N × N} values by nature.
	 */
	@Test(timeout = 120000)
	public void stepFormsNoJacobian() {
		checkStepFormsNoJacobian(true);
	}

	/** As {@link #stepFormsNoJacobian()}, with one gain and one time constant for every unit. */
	@Test(timeout = 120000)
	public void broadcastStepFormsNoJacobian() {
		checkStepFormsNoJacobian(false);
	}

	/**
	 * Asserts that no computation in one adjoint step of a population is larger than the largest of
	 * its forward step.
	 *
	 * @param perUnit whether the gain and time constant hold one value per unit
	 */
	private void checkStepFormsNoJacobian(boolean perUnit) {
		Population p = new Population(31, perUnit);
		RecordedRun run = new RecordedRun(p.population, 1, 1, identityReadout(p.population), 1);
		run.buildAdjoint(List.of(cp(p.gain), cp(p.bias), cp(p.tau), p.scaleProducer));

		long forward = largestComputation(p.population.nextState());
		Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
		long adjoint = largestComputation(run.adjoint.tick(), visited);
		Assert.assertTrue("The walk must reach the row gathers of the restore", visited.stream()
				.anyMatch(CollectionRowGatherComputation.class::isInstance));

		StringBuilder large = new StringBuilder();
		for (Object node : visited) {
			if (node instanceof CollectionProducer && !((CollectionProducer) node).isProvider()
					&& ((CollectionProducer) node).getShape().getTotalSizeLong() > forward) {
				large.append(' ').append(node.getClass().getSimpleName())
						.append(((CollectionProducer) node).getShape());
			}
		}

		log("forward=" + forward + " adjoint=" + adjoint + " larger:" + large);
		Assert.assertTrue("The adjoint step holds computations larger than the forward step's " + forward
				+ ":" + large, adjoint <= forward);

		run.destroy();
		p.destroy();
	}

	/**
	 * The readout injection reads its row from the loss gradient directly: no computation in it is
	 * larger than the state or the loss gradient, so nothing spans the {@code T} steps of the
	 * horizon, as a copy of the loss gradient expanded to one row per step would.
	 */
	@Test(timeout = 120000)
	public void readoutInjectionDoesNotSpanTheHorizon() {
		int steps = 48;
		int interval = 24;

		Population p = new Population(32, true);
		RecordedRun run = new RecordedRun(p.population, steps, interval, identityReadout(p.population), 1);

		/** An adjoint that exposes its readout injection. */
		class ExposedInjection extends TemporalAdjoint {
			/** Creates the adjoint of the recorded run, without targets. */
			ExposedInjection() {
				super(run.system, run.trajectory.getBuffer(), run.drives.getBuffer(),
						run.finalState.getBuffer(), run.readout, run.lossGradient,
						run.driveGradient, new ArrayList<>());
			}

			/** Returns the readout injection. */
			Supplier<Runnable> injection() { return readoutInjection(); }
		}

		ExposedInjection adjoint = new ExposedInjection();
		Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
		long largest = largestComputation(adjoint.injection(), visited);
		Assert.assertTrue("The walk must reach the row gather", visited.stream()
				.anyMatch(CollectionRowGatherComputation.class::isInstance));
		Assert.assertTrue("The injection holds a computation of size " + largest,
				largest <= Math.max(N, run.lossGradient.getShape().getTotalSize()));

		adjoint.destroy();
		run.destroy();
		p.destroy();
	}

	/**
	 * {@link TemporalAdjoint#destroy()} releases its adjoint state and accumulators but not the
	 * recordings or buffers it was given, which stay readable.
	 */
	@Test(timeout = 120000)
	public void destroyReleasesOnlyOwnedState() {
		Population p = new Population(41, true);
		RecordedRun run = new RecordedRun(p.population, 2, 1, identityReadout(p.population), 2);
		List<Producer<PackedCollection>> targets = new ArrayList<>();
		targets.add(cp(p.bias));
		run.buildAdjoint(targets);
		run.loss();
		run.backward();

		PackedCollection lambda = run.adjoint.getAdjointState();
		PackedCollection acc = run.adjoint.getAccumulators().get(0);
		run.adjointRunner.destroy();
		run.adjoint.destroy();
		Assert.assertTrue(lambda.isDestroyed());
		Assert.assertTrue(acc.isDestroyed());
		Assert.assertFalse(run.trajectory.getBuffer().isDestroyed());
		Assert.assertFalse(run.lossGradient.isDestroyed());
		Assert.assertFalse(run.driveGradient.isDestroyed());
		Assert.assertEquals(2 * N, run.trajectory.getBuffer().toArray().length);
		run.adjointRunner = null;
		run.adjoint = null;

		run.destroy();
		p.destroy();
	}
}
