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
import io.almostrealism.lifecycle.Lifecycle;
import io.almostrealism.lifecycle.Setup;
import io.almostrealism.relation.Producer;
import org.almostrealism.calculus.ReduceAxis;
import org.almostrealism.collect.CollectionProducer;
import io.almostrealism.streams.Semaphore;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.RatePopulation;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.layers.ParameterUpdate;
import org.almostrealism.model.TrajectoryModel;
import org.almostrealism.optimize.MeanSquaredError;
import org.almostrealism.time.DifferentiableTemporal;
import org.almostrealism.time.SimulationRunner;
import org.almostrealism.util.TestDepth;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Supplier;

/**
 * Validates {@link TrajectoryModel}: its gradients against central finite differences of the
 * {@link MeanSquaredError} loss {@code ModelOptimizer} uses, the parameter-to-update mapping, the
 * per-pass binding of the caller's collections, the final-state restore, the state-completeness
 * contract and ownership.
 */
public class TrajectoryModelTest extends TrajectoryTestBase {

	/**
	 * A model over a system together with a sample (drive sequence, initial state, target), the
	 * loss and a capturing update per parameter.
	 */
	private class Harness implements Destroyable {
		/** The model. */
		final TrajectoryModel model;
		/** The drive sequence of the sample. */
		final PackedCollection drive;
		/** The initial state of the sample. */
		final PackedCollection initial;
		/** The target readout of the sample. */
		final PackedCollection target;
		/** The loss. */
		final MeanSquaredError mse;
		/** The gradient each capturing update copied, by parameter name. */
		final Map<String, PackedCollection> captured;
		/** Loss gradients handed to the model, released with the harness. */
		final List<PackedCollection> gradients;

		/**
		 * @param system   the system
		 * @param steps    the horizon
		 * @param interval the readout interval
		 * @param readout  the readout
		 * @param seed     the seed of the sample
		 */
		Harness(DifferentiableTemporal system, int steps, int interval, CollectionProducer readout, long seed) {
			Random random = new Random(seed);
			this.model = new TrajectoryModel(system, DT, steps, readout, interval);
			this.drive = driveSequence(random, steps);
			this.initial = uniform(random, 0.0, 3.0, N);
			this.target = uniform(random, 0.0, 0.5, steps / interval, 4);
			this.mse = new MeanSquaredError(model.getOutputShape().traverseEach());
			this.captured = new LinkedHashMap<>();
			this.gradients = new ArrayList<>();
			system.getParameters().forEach((name, values) ->
					captured.put(name, new PackedCollection(values.getShape())));
		}

		/** Installs the capturing update on every parameter. */
		void captureAll() {
			model.setParameterUpdate(capture());
		}

		/**
		 * Returns an update that copies the gradient into {@link #captured} and leaves the
		 * parameter unchanged.
		 *
		 * @return the capturing update
		 */
		ParameterUpdate<PackedCollection> capture() {
			return (name, weights, gradient) -> a("capture", cp(captured.get(name)), gradient);
		}

		/**
		 * Runs a forward pass of the sample and returns the loss: the mean of
		 * {@link MeanSquaredError}'s terms {@code (y − t)²}, formed on the host in double precision
		 * from the recorded output so that the central difference measures the output's change
		 * rather than the rounding of the terms on an FP32 backend.
		 *
		 * @return the mean of the squared differences
		 */
		double loss() {
			complete(model.submitForward(null, drive, initial));
			double[] y = model.getOutput().toArray();
			double[] t = target.toArray();
			double sum = 0.0;
			for (int i = 0; i < y.length; i++) sum += (y[i] - t[i]) * (y[i] - t[i]);
			return sum / y.length;
		}

		/**
		 * Returns a new collection holding the loss gradient for the current output.
		 *
		 * @return {@code ∂L/∂y}
		 */
		PackedCollection lossGradient() {
			PackedCollection g = new PackedCollection(model.getOutputShape());
			c(mse.gradient(cp(model.getOutput()), cp(target))).reshape(g.getShape()).into(g).evaluate();
			gradients.add(g);
			return g;
		}

		/** Runs a backward pass with the loss gradient of the current output. */
		void backward() {
			complete(model.submitBackward(null, lossGradient()));
		}

		/**
		 * Returns the captured gradients, the drive gradient and the initial-state gradient.
		 *
		 * @return every gradient, by name
		 */
		Map<String, double[]> snapshot() {
			Map<String, double[]> values = new LinkedHashMap<>();
			captured.forEach((name, g) -> values.put(name, g.toArray()));
			values.put("drive", model.getDriveGradient().toArray());
			values.put("initial", model.getInitialStateGradient().toArray());
			return values;
		}

		@Override
		public void destroy() {
			List<Runnable> releases = new ArrayList<>();
			releases.add(model::destroy);
			releases.add(drive::destroy);
			releases.add(initial::destroy);
			releases.add(target::destroy);
			captured.values().forEach(c -> releases.add(c::destroy));
			gradients.forEach(g -> releases.add(g::destroy));
			Try.runAll(releases);
		}
	}

	/**
	 * Asserts that two snapshots of gradients are equal.
	 *
	 * @param expected  the expected gradients
	 * @param actual    the actual gradients
	 * @param tolerance the absolute tolerance
	 */
	private static void assertSameGradients(Map<String, double[]> expected, Map<String, double[]> actual,
											double tolerance) {
		Assert.assertEquals(expected.keySet(), actual.keySet());
		expected.forEach((name, values) -> Assert.assertArrayEquals(name, values, actual.get(name), tolerance));
	}

	/**
	 * The finite-difference harness: one forward and backward with every parameter captured, then
	 * central differences of the loss for sampled weights, every gain and bias value, the initial
	 * state and sampled drive entries (including {@code u_0}).
	 *
	 * @param steps    the horizon
	 * @param interval the readout interval
	 * @param perUnit  whether the gain and time constant hold one value per unit
	 */
	private void checkGradients(int steps, int interval, boolean perUnit) {
		checkGradients(new Population(100 + steps + interval, perUnit), steps, interval);
	}

	/**
	 * The finite-difference harness on a given population, including the
	 * {@code "logTimeConstant"} gradient when the population has that parameter.
	 *
	 * @param p        the population, released by this method
	 * @param steps    the horizon
	 * @param interval the readout interval
	 */
	private void checkGradients(Population p, int steps, int interval) {
		boolean perUnit = p.gain.getMemLength() == N;
		Harness h = new Harness(p.population, steps, interval, identityReadout(p.population), 7 * steps);
		h.captureAll();

		h.loss();
		h.backward();

		double[] weights = h.captured.get("weights").toArray();
		double[] gain = h.captured.get("gain").toArray();
		double[] bias = h.captured.get("bias").toArray();
		double[] drive = h.model.getDriveGradient().toArray();
		double[] initial = h.model.getInitialStateGradient().toArray();
		Assert.assertEquals(perUnit ? N : 1, gain.length);

		assertGradients("weights", weights, p.weights, new int[] {0, 9, 18, 27, 36, 45, 54, 63}, h::loss);
		assertGradients("gain", gain, p.gain, allIndices(gain.length), h::loss);
		assertGradients("bias", bias, p.bias, allIndices(N), h::loss);
		if (p.population.isLogTimeConstant()) {
			double[] rho = h.captured.get("logTimeConstant").toArray();
			Assert.assertEquals(perUnit ? N : 1, rho.length);
			assertGradients("logTimeConstant", rho, p.tau, allIndices(rho.length), h::loss);
		}

		assertGradients("initial", initial, h.initial, allIndices(N), h::loss);
		assertGradients("drive", drive, h.drive, new int[] {0, 1, N * (steps / 2) + 2, N * (steps - 1) + 7}, h::loss);

		if (steps >= 100) {
			double u0 = 0.0;
			double r0 = 0.0;
			for (int i = 0; i < N; i++) {
				u0 = Math.max(u0, Math.abs(drive[i]));
				r0 = Math.max(r0, Math.abs(initial[i]));
			}

			log("u0=" + u0 + " r0=" + r0);
			Assert.assertTrue("drive gradient at u_0 is " + u0, u0 > 1e-3);
			Assert.assertTrue("initial-state gradient is " + r0, r0 > 1e-3);
		}

		h.destroy();
		p.destroy();
	}

	/** One step, per-unit gain and time constant. */
	@Test(timeout = 600000)
	public void gradientsOneStep() {
		checkGradients(1, 1, true);
	}

	/** Ten steps, readout every step. */
	@Test(timeout = 600000)
	public void gradientsTenSteps() {
		checkGradients(10, 1, true);
	}

	/** Ten steps, readout every fifth step. */
	@Test(timeout = 600000)
	public void gradientsTenStepsInterval() {
		checkGradients(10, 5, true);
	}

	/** One hundred steps, readout every step. */
	@Test(timeout = 1200000)
	@TestDepth(2)
	public void gradientsHundredSteps() {
		checkGradients(100, 1, true);
	}

	/** One hundred steps, readout every fifth step. */
	@Test(timeout = 1200000)
	@TestDepth(2)
	public void gradientsHundredStepsInterval() {
		checkGradients(100, 5, true);
	}

	/**
	 * A one-value gain and time constant broadcast to every unit: the gain gradient has shape
	 * {@code (1)} and is the sum over units, as the central difference of the single value shows.
	 */
	@Test(timeout = 600000)
	public void gradientsBroadcast() {
		checkGradients(1, 1, false);
		checkGradients(10, 5, false);
	}

	/** One hundred steps with a broadcast gain and time constant. */
	@Test(timeout = 1200000)
	@TestDepth(2)
	public void gradientsBroadcastHundredSteps() {
		checkGradients(100, 1, false);
	}

	/**
	 * A trainable, log-parameterized time constant: the gradient with respect to
	 * {@code rho = log(tau)} matches central differences, per unit and broadcast.
	 */
	@Test(timeout = 600000)
	public void gradientsLogTimeConstant() {
		checkGradients(new Population(91, true, true), 10, 5);
		checkGradients(new Population(92, false, true), 10, 1);
	}

	/**
	 * At {@code T = 1} the bias gradient equals a direct one-step delta of the readout loss, built
	 * without the adjoint machinery.
	 */
	@Test(timeout = 300000)
	public void oneStepMatchesDirectDelta() {
		Population p = new Population(55, true);
		Harness h = new Harness(p.population, 1, 1, identityReadout(p.population), 3);
		h.captureAll();
		h.loss();
		h.backward();

		a(cp(p.population.getState()), cp(h.initial)).get().run();
		a(cp(p.population.getDrive()), cp(h.drive).reshape(shape(N))).get().run();
		CollectionProducer loss = p.population.nextState().subset(shape(4), 0)
				.subtract(cp(h.target).reshape(shape(4))).pow(2.0).sum().divide(4.0);
		double[] direct = loss.delta(cp(p.bias)).evaluate().toArray();
		double[] analytic = h.captured.get("bias").toArray();
		for (int i = 0; i < N; i++) {
			assertGradient("bias[" + i + "]", analytic[i], direct[i]);
		}

		h.destroy();
		p.destroy();
	}

	/**
	 * A new model trains nothing; enabling one parameter by name (after construction, before the
	 * first backward) gives exactly that parameter an accumulator and a nonzero gradient; enabling
	 * every parameter and then disabling the weights by name leaves exactly gain and bias.
	 */
	@Test(timeout = 300000)
	public void parameterMapping() {
		Population p = new Population(61, true);

		Harness none = new Harness(p.population, 5, 5, identityReadout(p.population), 1);
		double[] weightsBefore = p.weights.toArray();
		none.loss();
		none.backward();
		Assert.assertTrue(none.model.getAdjoint().getTargets().isEmpty());
		Assert.assertArrayEquals(weightsBefore, p.weights.toArray(), 0.0);
		none.destroy();

		Harness one = new Harness(p.population, 5, 5, identityReadout(p.population), 1);
		one.model.setParameterUpdate("gain", one.capture());
		one.loss();
		one.backward();
		Assert.assertEquals(1, one.model.getAdjoint().getTargets().size());
		Assert.assertTrue(one.model.getAdjoint().getTargets().get(0).refersTo(cp(p.gain)));
		double norm = 0.0;
		for (double v : one.captured.get("gain").toArray()) norm += Math.abs(v);
		Assert.assertTrue("gain gradient is zero", norm > 0.0);
		Assert.assertEquals(0.0, Math.abs(one.captured.get("bias").toArray()[0]), 0.0);
		one.destroy();

		Harness some = new Harness(p.population, 5, 5, identityReadout(p.population), 1);
		some.captureAll();
		some.model.setParameterUpdate("weights", ParameterUpdate.disabled());
		some.loss();
		some.backward();
		Assert.assertEquals(2, some.model.getAdjoint().getTargets().size());
		Assert.assertTrue(some.model.getAdjoint().getTargets().get(0).refersTo(cp(p.gain)));
		Assert.assertTrue(some.model.getAdjoint().getTargets().get(1).refersTo(cp(p.bias)));
		Assert.assertEquals(2, some.model.getAdjoint().getAccumulators().size());
		some.destroy();

		p.destroy();
	}

	/**
	 * An enabled update {@link ParameterUpdate#excluding excluding} the weights, as
	 * {@code Model.freeze} installs it, leaves the weights without an accumulator or a gradient,
	 * exactly as a disabled update would; excluding a collection that is not a parameter trains
	 * every parameter.
	 */
	@Test(timeout = 300000)
	public void excludedParameterIsFrozen() {
		Population p = new Population(63, true);

		Harness frozen = new Harness(p.population, 5, 5, identityReadout(p.population), 1);
		frozen.model.setParameterUpdate(frozen.capture().excluding(List.of(p.weights)));
		frozen.loss();
		frozen.backward();
		Assert.assertEquals(2, frozen.model.getAdjoint().getTargets().size());
		Assert.assertTrue(frozen.model.getAdjoint().getTargets().get(0).refersTo(cp(p.gain)));
		Assert.assertTrue(frozen.model.getAdjoint().getTargets().get(1).refersTo(cp(p.bias)));
		Assert.assertEquals(2, frozen.model.getAdjoint().getAccumulators().size());
		for (double v : frozen.captured.get("weights").toArray()) Assert.assertEquals(0.0, v, 0.0);
		double norm = 0.0;
		for (double v : frozen.captured.get("gain").toArray()) norm += Math.abs(v);
		Assert.assertTrue("gain gradient is zero", norm > 0.0);
		frozen.destroy();

		try (PackedCollection unrelated = new PackedCollection(1)) {
			Harness all = new Harness(p.population, 5, 5, identityReadout(p.population), 1);
			all.model.setParameterUpdate(all.capture().excluding(List.of(unrelated)));
			all.loss();
			all.backward();
			Assert.assertEquals(3, all.model.getAdjoint().getTargets().size());
			Assert.assertEquals(3, all.model.getAdjoint().getAccumulators().size());
			all.destroy();
		}

		p.destroy();
	}

	/**
	 * A parameter whose collection is read-only, as a weight mapped from a checkpoint is, gets no
	 * accumulator, no gradient and no update even when the installed update overrides
	 * {@link ParameterUpdate#isAppliedTo} to claim every collection; the other parameters train.
	 */
	@Test(timeout = 300000)
	public void readOnlyParameterIsFrozenWhateverTheUpdate() {
		Population p = new Population(61, true);
		PackedCollection readOnlyWeights = new PackedCollection(p.weights.getShape()) {
			@Override
			public boolean isReadOnly() { return true; }
		};
		a(cp(readOnlyWeights), cp(p.weights)).get().run();
		RatePopulation mapped = new RatePopulation(readOnlyWeights, p.scaleProducer, p.gain, p.bias,
				p.tau, DT, RMAX);

		Harness h = new Harness(mapped, 5, 5, identityReadout(mapped), 1);
		ParameterUpdate<PackedCollection> capture = h.capture();
		List<String> applied = new ArrayList<>();
		h.model.setParameterUpdate(new ParameterUpdate<>() {
			@Override
			public Supplier<Runnable> apply(String name, Producer<PackedCollection> weights,
											Producer<PackedCollection> gradient) {
				applied.add(name);
				return capture.apply(name, weights, gradient);
			}

			@Override
			public boolean isAppliedTo(MemoryData data) { return true; }
		});
		h.loss();
		h.backward();

		Assert.assertEquals(List.of("gain", "bias"), applied);
		Assert.assertEquals(2, h.model.getAdjoint().getTargets().size());
		Assert.assertTrue(h.model.getAdjoint().getTargets().get(0).refersTo(cp(p.gain)));
		Assert.assertTrue(h.model.getAdjoint().getTargets().get(1).refersTo(cp(p.bias)));
		Assert.assertEquals(2, h.model.getAdjoint().getAccumulators().size());
		for (double v : h.captured.get("weights").toArray()) Assert.assertEquals(0.0, v, 0.0);
		double norm = 0.0;
		for (double v : h.captured.get("bias").toArray()) norm += Math.abs(v);
		Assert.assertTrue("bias gradient is zero", norm > 0.0);

		h.destroy();
		Try.runAll(List.of(mapped::destroy, readOnlyWeights::destroy, p::destroy));
	}

	/**
	 * An unknown parameter name is rejected, and both setters throw once the first backward pass
	 * has built the adjoint.
	 */
	@Test(timeout = 300000)
	public void setterRules() {
		Population p = new Population(62, true);
		Harness h = new Harness(p.population, 5, 5, identityReadout(p.population), 1);

		try {
			h.model.setParameterUpdate("nonexistent", h.capture());
			Assert.fail("An unknown name must be rejected");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage().contains("gain"));
		}

		h.loss();
		h.backward();

		try {
			h.model.setParameterUpdate("gain", h.capture());
			Assert.fail("A setter after the first backward must throw");
		} catch (IllegalStateException expected) {
			log(expected.getMessage());
		}

		try {
			h.model.setParameterUpdate(h.capture());
			Assert.fail("A setter after the first backward must throw");
		} catch (IllegalStateException expected) {
			log(expected.getMessage());
		}

		h.destroy();
		p.destroy();
	}

	/**
	 * A first backward pass whose adjoint build fails part way, here because an installed update
	 * throws when its operation is requested after the adjoint and its runner exist, leaves the
	 * model without an adjoint: the setters still accept updates, and the next backward pass
	 * builds the adjoint again and forms the same gradients as a model that never failed.
	 */
	@Test(timeout = 300000)
	public void failedAdjointBuildCanBeRetried() {
		Population p = new Population(64, true);
		Harness reference = new Harness(p.population, 5, 5, identityReadout(p.population), 1);
		reference.captureAll();
		reference.loss();
		reference.backward();
		Map<String, double[]> expected = reference.snapshot();
		reference.destroy();

		Harness h = new Harness(p.population, 5, 5, identityReadout(p.population), 1);
		IllegalStateException failure = new IllegalStateException("update unavailable");
		h.model.setParameterUpdate((name, weights, gradient) -> { throw failure; });
		h.loss();

		try {
			h.backward();
			Assert.fail("The failing update must fail the first backward pass");
		} catch (IllegalStateException e) {
			Assert.assertSame(failure, e);
		}

		Assert.assertNull("a failed build must not leave an adjoint", h.model.getAdjoint());
		h.captureAll();
		h.backward();
		Assert.assertNotNull(h.model.getAdjoint());
		Assert.assertEquals(3, h.model.getAdjoint().getTargets().size());
		assertSameGradients(expected, h.snapshot(), 1e-9);

		h.destroy();
		p.destroy();
	}

	/**
	 * Asserts that the constructor rejects the arguments with {@link IllegalArgumentException}.
	 *
	 * @param system   the system
	 * @param dt       the runner duration
	 * @param steps    the horizon
	 * @param interval the readout interval
	 */
	private void assertRejected(DifferentiableTemporal system, double dt, int steps, int interval) {
		try {
			new TrajectoryModel(system, dt, steps, identityReadout(system), interval);
			Assert.fail("Expected an IllegalArgumentException for dt=" + dt + " steps=" + steps
					+ " interval=" + interval);
		} catch (IllegalArgumentException expected) {
			log(expected.getMessage());
		}
	}

	/**
	 * The constructor rejects a non-positive {@code dt}, horizon or interval, and a horizon that is
	 * not a multiple of the interval, with {@link IllegalArgumentException}.
	 */
	@Test(timeout = 60000)
	public void rejectsInvalidHorizon() {
		Population p = new Population(63, true);
		assertRejected(p.population, 0.0, 10, 5);
		assertRejected(p.population, -DT, 10, 5);
		assertRejected(p.population, DT, 0, 5);
		assertRejected(p.population, DT, -10, 5);
		assertRejected(p.population, DT, 10, 0);
		assertRejected(p.population, DT, 10, -5);
		assertRejected(p.population, DT, 10, 3);
		p.destroy();
	}

	/**
	 * A gradient or drive of the wrong shape is rejected when the call is made.
	 */
	@Test(timeout = 120000)
	public void rejectsWrongShapes() {
		Population p = new Population(64, true);
		Harness h = new Harness(p.population, 10, 5, identityReadout(p.population), 1);
		PackedCollection wrongDrive = new PackedCollection(shape(9, N));
		PackedCollection wrongGradient = new PackedCollection(shape(3, 4));

		try {
			complete(h.model.submitForward(null, wrongDrive));
			Assert.fail("A drive of the wrong shape must be rejected");
		} catch (IllegalArgumentException expected) {
			log(expected.getMessage());
		}

		h.loss();
		try {
			complete(h.model.submitBackward(null, wrongGradient));
			Assert.fail("A gradient of the wrong shape must be rejected");
		} catch (IllegalArgumentException expected) {
			log(expected.getMessage());
		}

		Try.runAll(List.of(h::destroy, p::destroy, wrongDrive::destroy, wrongGradient::destroy));
	}

	/**
	 * The adjoint reads only the model's own recordings and copies: overwriting the drive and initial-state
	 * collections passed to the forward, after it returns and before the backward, does not change
	 * the gradients.
	 */
	@Test(timeout = 300000)
	public void backwardReadsOnlyRecordings() {
		Population p = new Population(71, true);
		Harness h = new Harness(p.population, 10, 5, identityReadout(p.population), 2);
		h.captureAll();
		h.loss();
		h.backward();
		Map<String, double[]> untouched = h.snapshot();

		h.loss();
		h.drive.clear();
		h.initial.clear();
		h.backward();
		assertSameGradients(untouched, h.snapshot(), 1e-9);

		h.destroy();
		p.destroy();
	}

	/**
	 * Two consecutive forwards without an initial state both start from zero: the second sample's
	 * readout equals that sample run on a fresh model, although the preceding backward left the
	 * state at {@code r_0}.
	 */
	@Test(timeout = 300000)
	public void forwardsWithoutInitialStateStartFromZero() {
		Population p = new Population(72, true);
		Harness first = new Harness(p.population, 10, 5, identityReadout(p.population), 3);
		first.captureAll();
		PackedCollection secondDrive = driveSequence(new Random(99), 10);

		complete(first.model.submitForward(null, first.drive));
		first.backward();
		complete(first.model.submitForward(null, secondDrive));
		double[] reused = first.model.getOutput().toArray();

		Harness fresh = new Harness(p.population, 10, 5, identityReadout(p.population), 3);
		complete(fresh.model.submitForward(null, secondDrive));
		Assert.assertArrayEquals(fresh.model.getOutput().toArray(), reused, 1e-9);

		Try.runAll(List.of(first::destroy, fresh::destroy, secondDrive::destroy, p::destroy));
	}

	/**
	 * Two backward passes after one forward, given two distinct gradient collections, with the
	 * non-linear readout and parameters left unchanged by the capturing updates: the second pass's
	 * gradients equal those of the second gradient on a fresh model. This checks both that the
	 * once-compiled injection reads the owned loss-gradient buffer and that the final state is
	 * restored before the first injection (the first sweep leaves the state at {@code r_0}).
	 */
	@Test(timeout = 300000)
	public void repeatedBackwardUsesEachGradient() {
		Population p = new Population(73, true);
		PackedCollection projection = uniform(new Random(5), -0.1, 0.1, 4, N);
		Harness h = new Harness(p.population, 10, 5, tanhReadout(p.population, projection), 4);
		h.captureAll();
		Random random = new Random(12);
		PackedCollection g1 = uniform(random, -1.0, 1.0, 2, 4);
		PackedCollection g2 = uniform(random, -1.0, 1.0, 2, 4);

		complete(h.model.submitForward(null, h.drive, h.initial));
		complete(h.model.submitBackward(null, g1));
		complete(h.model.submitBackward(null, g2));
		Map<String, double[]> repeated = h.snapshot();

		Harness fresh = new Harness(p.population, 10, 5, tanhReadout(p.population, projection), 4);
		fresh.captureAll();
		complete(fresh.model.submitForward(null, h.drive, h.initial));
		complete(fresh.model.submitBackward(null, g2));
		assertSameGradients(fresh.snapshot(), repeated, 1e-9);

		Try.runAll(List.of(h::destroy, fresh::destroy, g1::destroy, g2::destroy,
				projection::destroy, p::destroy));
	}

	/**
	 * Several passes issued one after another, each ordered only by the completion of the pass
	 * before it and given its own collections, leave the gradients that passes waited for one at a
	 * time leave: nothing a pass issues relies on the host having waited for the pass before it.
	 */
	@Test(timeout = 300000)
	public void chainedPassesMatchWaitedPasses() {
		Population p = new Population(74, true);
		Harness waited = new Harness(p.population, 10, 5, identityReadout(p.population), 5);
		Harness chained = new Harness(p.population, 10, 5, identityReadout(p.population), 5);
		waited.captureAll();
		chained.captureAll();
		Random random = new Random(13);
		PackedCollection otherDrive = driveSequence(random, 10);
		PackedCollection g1 = uniform(random, -1.0, 1.0, 2, 4);
		PackedCollection g2 = uniform(random, -1.0, 1.0, 2, 4);

		complete(waited.model.submitForward(null, otherDrive));
		complete(waited.model.submitBackward(null, g1));
		complete(waited.model.submitForward(null, waited.drive, waited.initial));
		complete(waited.model.submitBackward(null, g2));

		Semaphore pending = chained.model.submitForward(null, otherDrive);
		pending = chained.model.submitBackward(pending, g1);
		pending = chained.model.submitForward(pending, waited.drive, waited.initial);
		Assert.assertNotNull("the forward pass was waited for before it returned", pending);
		pending = chained.model.submitBackward(pending, g2);
		Assert.assertNotNull("the backward pass was waited for before it returned", pending);
		complete(pending);

		assertSameGradients(waited.snapshot(), chained.snapshot(), 1e-9);
		Try.runAll(List.of(waited::destroy, chained::destroy, otherDrive::destroy,
				g1::destroy, g2::destroy, p::destroy));
	}

	/**
	 * A separate runner stepping the borrowed system between the forward and the backward does not
	 * change the gradients.
	 */
	@Test(timeout = 300000)
	public void foreignRunnerBetweenPasses() {
		Population p = new Population(74, true);
		PackedCollection projection = uniform(new Random(6), -0.1, 0.1, 4, N);
		Harness h = new Harness(p.population, 10, 5, tanhReadout(p.population, projection), 5);
		h.captureAll();
		h.loss();
		h.backward();
		Map<String, double[]> untouched = h.snapshot();

		h.loss();
		a(cp(p.population.getDrive()), rand(shape(N), new Random(1)).multiply(3.0)).get().run();
		SimulationRunner foreign = new SimulationRunner(p.population, DT);
		foreign.run(17);
		foreign.destroy();
		h.backward();
		assertSameGradients(untouched, h.snapshot(), 1e-9);

		Try.runAll(List.of(h::destroy, projection::destroy, p::destroy));
	}

	/**
	 * A linear system whose {@link Setup} and {@link Lifecycle} hooks overwrite its state.
	 */
	private static class HookedLinearSystem extends LinearSystem implements Setup, Lifecycle {
		/**
		 * @param matrix the coupling
		 */
		HookedLinearSystem(PackedCollection matrix) {
			super(matrix);
		}

		@Override
		public Supplier<Runnable> setup() {
			return a("hookSetup", cp(getState()), constant(shape(N), 3.0));
		}

		@Override
		public void reset() {
			getState().fill(-4.0);
		}
	}

	/**
	 * The state-completeness contract: a system whose setup and reset overwrite its state gives
	 * the same readouts and gradients as the same system without the hooks, because the initial
	 * state is written by a boundary input after both.
	 */
	@Test(timeout = 300000)
	public void stateOverwritingHooks() {
		PackedCollection matrix = uniform(new Random(13), -0.2, 0.2, N, N);
		LinearSystem plain = new LinearSystem(matrix);
		HookedLinearSystem hooked = new HookedLinearSystem(matrix);
		Harness a = new Harness(plain, 10, 2, identityReadout(plain), 8);
		Harness b = new Harness(hooked, 10, 2, identityReadout(hooked), 8);
		a.captureAll();
		b.captureAll();

		assertEquals(a.loss(), b.loss(), 1e-9);
		Assert.assertArrayEquals(a.model.getOutput().toArray(), b.model.getOutput().toArray(), 1e-9);
		a.backward();
		b.backward();
		assertSameGradients(a.snapshot(), b.snapshot(), 1e-9);

		Try.runAll(List.of(a::destroy, b::destroy, plain::destroy, hooked::destroy, matrix::destroy));
	}

	/**
	 * Ownership: after {@link TrajectoryModel#destroy()} the system's collections and the caller's
	 * drive, initial-state and gradient collections remain usable (a fresh runner over the system
	 * runs), the model-owned buffers are released, and a second destroy is a no-op. A model
	 * destroyed before any backward (no adjoint built) releases cleanly too.
	 */
	@Test(timeout = 300000)
	public void destroyReleasesOnlyOwnedState() {
		Population p = new Population(75, true);

		Harness early = new Harness(p.population, 5, 5, identityReadout(p.population), 1);
		early.loss();
		PackedCollection earlyOutput = early.model.getOutput();
		early.model.destroy();
		Assert.assertTrue(earlyOutput.isDestroyed());
		Assert.assertNull(early.model.getAdjoint());
		early.model.destroy();

		Harness h = new Harness(p.population, 5, 5, identityReadout(p.population), 1);
		h.captureAll();
		h.loss();
		h.backward();
		PackedCollection output = h.model.getOutput();
		PackedCollection driveGradient = h.model.getDriveGradient();
		PackedCollection initialGradient = h.model.getInitialStateGradient();
		PackedCollection lambda = h.model.getAdjoint().getAdjointState();
		h.model.destroy();
		h.model.destroy();

		Assert.assertTrue(output.isDestroyed());
		Assert.assertTrue(driveGradient.isDestroyed());
		Assert.assertTrue(initialGradient.isDestroyed());
		Assert.assertTrue(lambda.isDestroyed());
		for (PackedCollection c : List.of(p.population.getState(), p.population.getDrive(),
				p.weights, p.gain, p.bias, p.tau, h.drive, h.initial, h.gradients.get(0))) {
			Assert.assertFalse(c.isDestroyed());
		}

		SimulationRunner runner = new SimulationRunner(p.population, DT);
		runner.run(3);
		runner.destroy();
		Assert.assertEquals(N, p.population.getState().toArray().length);
		Assert.assertEquals(5 * N, h.drive.toArray().length);

		Try.runAll(List.of(early::destroy, h::destroy, p::destroy));
	}
}
