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

package org.almostrealism.graph.test;

import io.almostrealism.error.Try;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.RatePopulation;
import org.almostrealism.time.SimulationRunner;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Checks the device-read gain, bias and time constant of {@link RatePopulation}: per-unit and
 * one-value collections reproduce the scalar population, a bias equals an added drive, the
 * collection constructor validates its arguments, {@link RatePopulation#getParameters()} is
 * stable, and {@link RatePopulation#destroy()} releases only owned parameters.
 */
public class RatePopulationParameterTest extends TestSuiteBase {
	/** The number of units. */
	private static final int N = 8;

	/** The time step. */
	private static final double DT = 1e-3;

	/** The scalar time constant. */
	private static final double TAU = 0.02;

	/** The scalar gain. */
	private static final double GAIN = 0.7;

	/** The maximum rate. */
	private static final double RMAX = 20.0;

	/**
	 * The tolerance for a value read back from a collection: an FP32 backend stores the nearest
	 * float, so {@code 0.7} reads back as {@code 0.699999988}.
	 */
	private static final double FLOAT_TOLERANCE = 1e-6;

	/** The number of steps each comparison runs. */
	private static final int STEPS = 50;

	/**
	 * Returns a collection of {@code size} copies of {@code value}.
	 *
	 * @param size  the number of values
	 * @param value the value
	 * @return the collection
	 */
	private static PackedCollection filled(int size, double value) {
		return new PackedCollection(size).fill(value);
	}

	/**
	 * Runs {@link #STEPS} steps of a population from fixed rates and drive, and returns its rates.
	 *
	 * @param population the population
	 * @param extraDrive a value added to every unit's drive
	 * @return the rates after the run
	 */
	private double[] run(RatePopulation population, double extraDrive) {
		Random random = new Random(5);
		a(cp(population.getState()), rand(shape(N), random).multiply(5.0)).get().run();
		a(cp(population.getDrive()), rand(shape(N), random).multiply(2.0).add(3.0 + extraDrive)).get().run();
		SimulationRunner runner = new SimulationRunner(population, DT);
		runner.run(STEPS);
		runner.destroy();
		return population.getState().toArray();
	}

	/**
	 * Returns a fixed random coupling matrix.
	 *
	 * @return the matrix
	 */
	private PackedCollection weights() {
		return rand(shape(N, N), new Random(9)).multiply(0.4).subtract(0.2).evaluate();
	}

	/**
	 * Asserts that a population built from the given collections reproduces the scalar
	 * population, driven by the same rates and drive plus {@code extraDrive}.
	 *
	 * @param gain       the gain collection
	 * @param bias       the bias collection
	 * @param tau        the time-constant collection
	 * @param extraDrive the value added to the scalar population's drive
	 */
	private void assertReproducesScalar(PackedCollection gain, PackedCollection bias,
										PackedCollection tau, double extraDrive) {
		PackedCollection weights = weights();
		RatePopulation scalar = new RatePopulation(weights, null, GAIN, DT, TAU, RMAX);
		RatePopulation collections = new RatePopulation(weights, null, gain, bias, tau, DT, RMAX);
		double[] expected = run(scalar, extraDrive);
		double[] actual = run(collections, 0.0);

		for (int i = 0; i < N; i++) {
			assertEquals(expected[i], actual[i], 1e-6 * Math.max(1.0, Math.abs(expected[i])));
		}

		Assert.assertTrue("rates did not move", Math.abs(expected[0]) > 1e-3);
		Try.runAll(List.of(scalar::destroy, collections::destroy, weights::destroy,
				gain::destroy, bias::destroy, tau::destroy));
	}

	/** A per-unit gain equal to the scalar reproduces the scalar population. */
	@Test(timeout = 120000)
	public void perUnitGainReproducesScalar() {
		assertReproducesScalar(filled(N, GAIN), new PackedCollection(N), filled(1, TAU), 0.0);
	}

	/** A per-unit time constant equal to the scalar reproduces the scalar population. */
	@Test(timeout = 120000)
	public void perUnitTimeConstantReproducesScalar() {
		assertReproducesScalar(filled(1, GAIN), new PackedCollection(N), filled(N, TAU), 0.0);
	}

	/** A one-value gain and time constant reproduce the scalar population. */
	@Test(timeout = 120000)
	public void oneValueReproducesScalar() {
		assertReproducesScalar(filled(1, GAIN), new PackedCollection(N), filled(1, TAU), 0.0);
	}

	/**
	 * A log-parameterized time constant {@code rho = log(tau)} reproduces the scalar population,
	 * and adds {@code "logTimeConstant"}, holding {@code rho}, as the fourth parameter.
	 */
	@Test(timeout = 120000)
	public void logTimeConstantReproducesScalar() {
		PackedCollection weights = weights();
		PackedCollection gain = filled(1, GAIN);
		PackedCollection bias = new PackedCollection(N);
		PackedCollection rho = filled(N, Math.log(TAU));
		RatePopulation scalar = new RatePopulation(weights, null, GAIN, DT, TAU, RMAX);
		RatePopulation log = RatePopulation.withLogTimeConstant(weights, null, gain, bias, rho, DT, RMAX);
		Assert.assertTrue(log.isLogTimeConstant());
		Assert.assertEquals(List.of("weights", "gain", "bias", "logTimeConstant"),
				new ArrayList<>(log.getParameters().keySet()));
		Assert.assertSame(rho, log.getParameters().get("logTimeConstant"));

		double[] expected = run(scalar, 0.0);
		double[] actual = run(log, 0.0);
		for (int i = 0; i < N; i++) {
			assertEquals(expected[i], actual[i], 1e-6 * Math.max(1.0, Math.abs(expected[i])));
		}

		Try.runAll(List.of(scalar::destroy, log::destroy, weights::destroy,
				gain::destroy, bias::destroy, rho::destroy));
	}

	/** A bias {@code b} equals driving the scalar population with {@code input + b}. */
	@Test(timeout = 120000)
	public void biasEqualsAddedDrive() {
		assertReproducesScalar(filled(N, GAIN), filled(N, 1.5), filled(N, TAU), 1.5);
	}

	/**
	 * {@link RatePopulation#getParameters()} returns {@code weights}, {@code gain} and {@code bias}
	 * in that order, the same collections on every call, no time constant, and cannot be modified.
	 */
	@Test(timeout = 60000)
	public void parametersAreStable() {
		PackedCollection weights = weights();
		PackedCollection gain = filled(1, GAIN);
		PackedCollection bias = new PackedCollection(N);
		PackedCollection tau = filled(N, TAU);
		RatePopulation population = new RatePopulation(weights, null, gain, bias, tau, DT, RMAX);

		Map<String, PackedCollection> first = population.getParameters();
		Map<String, PackedCollection> second = population.getParameters();
		Assert.assertEquals(List.of("weights", "gain", "bias"), new ArrayList<>(first.keySet()));
		Assert.assertEquals(new ArrayList<>(first.keySet()), new ArrayList<>(second.keySet()));
		Assert.assertSame(weights, first.get("weights"));
		Assert.assertSame(gain, first.get("gain"));
		Assert.assertSame(bias, first.get("bias"));
		Assert.assertFalse(first.containsValue(tau));

		try {
			first.put("tau", tau);
			Assert.fail("The parameter map must be unmodifiable");
		} catch (UnsupportedOperationException expected) {
			// expected
		}

		RatePopulation scalar = new RatePopulation(weights, null, GAIN, DT, TAU, RMAX);
		Assert.assertEquals(List.of("weights", "gain", "bias"),
				new ArrayList<>(scalar.getParameters().keySet()));
		Assert.assertEquals(1, scalar.getParameters().get("gain").getMemLength());

		Try.runAll(List.of(population::destroy, scalar::destroy, weights::destroy,
				gain::destroy, bias::destroy, tau::destroy));
	}

	/**
	 * {@link RatePopulation#destroy()} releases the gain, bias and time constant the scalar
	 * constructor allocated, but not the ones given to the collection constructor.
	 */
	@Test(timeout = 60000)
	public void destroyReleasesOnlyOwnedParameters() {
		PackedCollection weights = weights();
		RatePopulation scalar = new RatePopulation(weights, null, GAIN, DT, TAU, RMAX);
		PackedCollection ownedGain = scalar.getGain();
		PackedCollection ownedBias = scalar.getParameters().get("bias");
		PackedCollection ownedTau = scalar.getTimeConstant();
		scalar.destroy();
		Assert.assertTrue(ownedGain.isDestroyed());
		Assert.assertTrue(ownedBias.isDestroyed());
		Assert.assertTrue(ownedTau.isDestroyed());

		PackedCollection gain = filled(N, GAIN);
		PackedCollection bias = new PackedCollection(N);
		PackedCollection tau = filled(N, TAU);
		RatePopulation borrowed = new RatePopulation(weights, null, gain, bias, tau, DT, RMAX);
		borrowed.destroy();
		Assert.assertFalse(gain.isDestroyed());
		Assert.assertFalse(bias.isDestroyed());
		Assert.assertFalse(tau.isDestroyed());
		Assert.assertFalse(weights.isDestroyed());

		Try.runAll(List.of(weights::destroy, gain::destroy, bias::destroy, tau::destroy));
	}

	/**
	 * Asserts that the collection constructor rejects the given arguments with
	 * {@link IllegalArgumentException}.
	 *
	 * @param gain the gain
	 * @param bias the bias
	 * @param tau  the time constant
	 * @param dt   the time step
	 * @param rMax the maximum rate
	 */
	private void assertRejected(PackedCollection gain, PackedCollection bias, PackedCollection tau,
								double dt, double rMax) {
		PackedCollection weights = weights();
		try {
			new RatePopulation(weights, null, gain, bias, tau, dt, rMax);
			Assert.fail("Expected an IllegalArgumentException");
		} catch (IllegalArgumentException expected) {
			log(expected.getMessage());
		} finally {
			weights.destroy();
		}
	}

	/** A gain of 2 or {@code n + 1} values is rejected (a collection of zero values cannot be built). */
	@Test(timeout = 60000)
	public void rejectsGainSize() {
		for (int size : new int[] {2, N + 1}) {
			assertRejected(new PackedCollection(size), new PackedCollection(N), filled(N, TAU), DT, RMAX);
		}
	}

	/** A time constant of 2 or {@code n + 1} values is rejected. */
	@Test(timeout = 60000)
	public void rejectsTimeConstantSize() {
		for (int size : new int[] {2, N + 1}) {
			assertRejected(filled(N, GAIN), new PackedCollection(N), new PackedCollection(size), DT, RMAX);
		}
	}

	/**
	 * A gain or time constant of {@code n} values whose shape is {@code (n, 1)} is rejected: it holds
	 * one value per unit, but it does not broadcast into the {@code (n)} rates.
	 */
	@Test(timeout = 60000)
	public void rejectsParameterThatDoesNotBroadcastIntoUnits() {
		assertRejected(new PackedCollection(shape(N, 1)), new PackedCollection(N), filled(N, TAU), DT, RMAX);
		assertRejected(filled(N, GAIN), new PackedCollection(N), new PackedCollection(shape(N, 1)), DT, RMAX);
	}

	/** A bias of 1 or {@code n + 1} values is rejected. */
	@Test(timeout = 60000)
	public void rejectsBiasSize() {
		for (int size : new int[] {1, N + 1}) {
			assertRejected(filled(N, GAIN), new PackedCollection(size), filled(N, TAU), DT, RMAX);
		}
	}

	/** A null gain, bias or time constant, and a non-positive {@code dt} or {@code rMax}, are rejected. */
	@Test(timeout = 60000)
	public void rejectsNullsAndNonPositiveScalars() {
		assertRejected(null, new PackedCollection(N), filled(N, TAU), DT, RMAX);
		assertRejected(filled(N, GAIN), null, filled(N, TAU), DT, RMAX);
		assertRejected(filled(N, GAIN), new PackedCollection(N), null, DT, RMAX);
		assertRejected(filled(N, GAIN), new PackedCollection(N), filled(N, TAU), 0.0, RMAX);
		assertRejected(filled(N, GAIN), new PackedCollection(N), filled(N, TAU), -DT, RMAX);
		assertRejected(filled(N, GAIN), new PackedCollection(N), filled(N, TAU), DT, 0.0);
		assertRejected(filled(N, GAIN), new PackedCollection(N), filled(N, TAU), DT, -1.0);
	}

	/**
	 * The gain and time constant of a population are the collections its step reads, whichever
	 * constructor built it, so a population trained in place never reports the values it was built
	 * with instead.
	 */
	@Test(timeout = 60000)
	public void accessorsFollowTheParameters() {
		PackedCollection weights = weights();
		RatePopulation scalar = new RatePopulation(weights, null, GAIN, DT, TAU, RMAX);
		Assert.assertSame(scalar.getParameters().get("gain"), scalar.getGain());
		assertEquals(GAIN, scalar.getGain().toDouble(0), FLOAT_TOLERANCE);

		scalar.getGain().fill(2.0 * GAIN);
		scalar.getTimeConstant().fill(2.0 * TAU);
		assertEquals(2.0 * GAIN, scalar.getGain().toDouble(0), FLOAT_TOLERANCE);
		for (double decay : scalar.decay().evaluate().toArray()) {
			assertEquals(Math.exp(-DT / (2.0 * TAU)), decay, 1e-6);
		}

		Try.runAll(List.of(scalar::destroy, weights::destroy));
	}
}
