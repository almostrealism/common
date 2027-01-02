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

package org.almostrealism.collect.computations.test;

import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.uml.Signature;
import org.almostrealism.calculus.ReduceAxis;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.CollectionExponentComputation;
import org.almostrealism.collect.computations.CollectionQuotientComputation;
import org.almostrealism.util.CompilationMeasurement;
import org.almostrealism.util.CompilationMeasurementFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Pins the one computation of the reciprocal. {@code x.reciprocal()}, {@code reciprocal(x)},
 * {@code pow(x, c(-1.0))}, {@code x.pow(-1.0)} and {@code divide(c(1.0), x)} all build the
 * quotient {@code 1 / x}; the power computation {@code x^-1} that {@code reciprocal()} used to
 * build is constructed directly here as the reference it is compared with.
 */
public class ReciprocalProgramTests extends TestSuiteBase implements CompilationMeasurementFeatures, BackendTestFeatures {

	/**
	 * Builds the power computation {@code x^-1} that the reciprocal used to be.
	 *
	 * @param values the values to invert
	 * @return the power computation
	 */
	private CollectionProducer power(PackedCollection values) {
		return new CollectionExponentComputation(values.getShape(), cp(values), c(-1.0));
	}

	/** Every request for the reciprocal builds the quotient computation with one signature. */
	@Test(timeout = 60000)
	public void everyEntryPointBuildsOneProgram() {
		PackedCollection values = pack(-3.0, -0.5, 0.25, 1.5, 4.0);
		CollectionProducer quotient = divide(c(1.0), cp(values));

		Assert.assertEquals(CollectionQuotientComputation.class, quotient.getClass());
		Assert.assertNotNull(Signature.of(quotient));
		for (CollectionProducer reciprocal : new CollectionProducer[] {
				cp(values).reciprocal(), reciprocal(cp(values)),
				pow(cp(values), c(-1.0)), cp(values).pow(-1.0) }) {
			Assert.assertEquals(quotient.getClass(), reciprocal.getClass());
			Assert.assertEquals(Signature.of(quotient), Signature.of(reciprocal));
		}

		Assert.assertNotEquals(quotient.getClass(), power(values).getClass());
	}

	/**
	 * A divisor known to be zero when the graph is built is rejected, as for every quotient. A
	 * zero held in a collection is only known when the kernel runs and is not rejected: the
	 * quotient is built, and gives an infinity there, as {@link #edgeValues()} pins.
	 */
	@Test(timeout = 60000)
	public void knownZeroDivisorIsRejected() {
		Assert.assertThrows(UnsupportedOperationException.class, () -> reciprocal(c(0.0)));
		Assert.assertThrows(UnsupportedOperationException.class, () -> c(0.0).reciprocal());
		Assert.assertEquals(CollectionQuotientComputation.class,
				reciprocal(cp(pack(0.0, 2.0))).getClass());
	}

	/**
	 * A constant base raised to a constant {@code -1} is the reciprocal too, not a power folded
	 * when the graph is built: a known-zero base is rejected as a divisor instead of folding to an
	 * infinity, and any other base builds the quotient and gives {@code 1 / x}.
	 */
	@Test(timeout = 60000)
	public void constantBaseWithExponentMinusOneIsTheReciprocal() {
		Assert.assertThrows(UnsupportedOperationException.class, () -> pow(c(0.0), c(-1.0)));
		Assert.assertThrows(UnsupportedOperationException.class, () -> c(0.0).pow(-1.0));

		CollectionProducer reciprocal = pow(c(2.0), c(-1.0));
		Assert.assertEquals(Signature.of(divide(c(1.0), c(2.0))), Signature.of(reciprocal));
		Assert.assertEquals(0.5, reciprocal.evaluate().toDouble(0), 1e-6);
		Assert.assertEquals(-0.25, c(-4.0).pow(-1.0).evaluate().toDouble(0), 1e-6);
		Assert.assertEquals(8.0, pow(c(2.0), c(3.0)).evaluate().toDouble(0), 1e-6);
	}

	/**
	 * A base of one raised to a constant {@code -1} is the reciprocal as well: the dispatch to the
	 * quotient precedes the identity-base shortcut, so {@code pow(c(1.0), c(-1.0))} builds the same
	 * program as {@code divide(c(1.0), c(1.0))} and gives one. Any other exponent of a base of one
	 * still takes the shortcut.
	 */
	@Test(timeout = 60000)
	public void baseOfOneWithExponentMinusOneIsTheReciprocal() {
		CollectionProducer reciprocal = pow(c(1.0), c(-1.0));
		Assert.assertEquals(CollectionQuotientComputation.class, reciprocal.getClass());
		Assert.assertEquals(Signature.of(divide(c(1.0), c(1.0))), Signature.of(reciprocal));
		Assert.assertEquals(1.0, reciprocal.evaluate().toDouble(0), 1e-6);
		Assert.assertEquals(1.0, c(1.0).pow(-1.0).evaluate().toDouble(0), 1e-6);

		CollectionProducer power = pow(c(1.0), c(3.0));
		Assert.assertNotEquals(CollectionQuotientComputation.class, power.getClass());
		Assert.assertEquals(1.0, power.evaluate().toDouble(0), 1e-6);
	}

	/** An exponent of {@code -1} held in a collection is not known when the graph is built, so it remains a power. */
	@Test(timeout = 60000)
	public void exponentHeldInACollectionRemainsAPower() {
		PackedCollection values = pack(1.0, 2.0, 4.0);
		CollectionProducer power = pow(cp(values), cp(pack(-1.0, -1.0, -1.0)));
		Assert.assertEquals(CollectionExponentComputation.class, power.getClass());
		Assert.assertArrayEquals(new double[] { 1.0, 0.5, 0.25 }, power.evaluate().toArray(), 1e-6);
	}

	/** Measuring a program needs at least one timed run. */
	@Test(timeout = 60000)
	public void measuringWithoutRunsIsRejected() {
		CollectionProducer reciprocal = cp(pack(1.0, 2.0)).reciprocal();
		Assert.assertThrows(IllegalArgumentException.class, () -> measureProgram("reciprocal", reciprocal, 0));
	}

	/** Other constant exponents remain powers. */
	@Test(timeout = 60000)
	public void otherExponentsRemainPowers() {
		PackedCollection values = pack(1.0, 2.0, 4.0);
		Assert.assertNotEquals(CollectionQuotientComputation.class, pow(cp(values), c(-2.0)).getClass());
		Assert.assertNotEquals(CollectionQuotientComputation.class, pow(cp(values), c(-0.5)).getClass());
		Assert.assertArrayEquals(new double[] { 1.0, 0.25, 0.0625 },
				pow(cp(values), c(-2.0)).evaluate().toArray(), 1e-6);
	}

	/**
	 * The quotient and the power give {@code 1 / x} for finite values of either sign, and agree
	 * on the edges: an infinity of the sign of the zero for a zero, a zero for an infinity, and
	 * {@code NaN} for {@code NaN}. The CPU is required, because a backend that compiles with fast
	 * math, such as Metal, does not guarantee arithmetic on non-finite values.
	 */
	@Test(timeout = 60000)
	public void edgeValues() {
		PackedCollection values = pack(-4.0, -0.5, 1e-3, 2.0, 0.0, Double.POSITIVE_INFINITY,
				Double.NEGATIVE_INFINITY, Double.NaN);
		double[] input = values.toArray();
		double[] quotient = evaluate(cp(values).reciprocal(), ComputeRequirement.CPU).toArray();
		double[] power = evaluate(power(values), ComputeRequirement.CPU).toArray();

		for (int i = 0; i < input.length; i++) {
			log("x=" + input[i] + " quotient=" + quotient[i] + " power=" + power[i]);
		}

		for (int i = 0; i < 4; i++) {
			Assert.assertEquals("quotient " + i, 1.0 / input[i], quotient[i], 1e-5 * Math.abs(1.0 / input[i]));
			Assert.assertEquals("power " + i, 1.0 / input[i], power[i], 1e-5 * Math.abs(1.0 / input[i]));
		}

		Assert.assertEquals(Double.POSITIVE_INFINITY, quotient[4], 0.0);
		Assert.assertEquals(quotient[4], power[4], 0.0);
		Assert.assertEquals(0.0, quotient[5], 0.0);
		Assert.assertEquals(0.0, quotient[6], 0.0);
		Assert.assertEquals(quotient[5], power[5], 0.0);
		Assert.assertEquals(quotient[6], power[6], 0.0);
		Assert.assertTrue(Double.isNaN(quotient[7]));
		Assert.assertTrue(Double.isNaN(power[7]));
	}

	/**
	 * The output-reduced delta of the quotient is {@code -g / x²}, the same values as the
	 * power-rule delta of the power computation it replaced, for values of either sign.
	 */
	@Test(timeout = 60000)
	public void gradientMatchesThePowerRule() {
		PackedCollection values = pack(-3.0, -0.5, 0.25, 1.5, 4.0);
		PackedCollection gradient = pack(0.5, -1.0, 2.0, 0.25, -0.75);
		CollectionProducer x = cp(values);

		double[] quotient = x.reciprocal().delta(x, ReduceAxis.OUT, cp(gradient)).evaluate().toArray();
		double[] power = power(values).delta(x, ReduceAxis.OUT, cp(gradient)).evaluate().toArray();

		double[] v = values.toArray();
		double[] g = gradient.toArray();
		for (int i = 0; i < v.length; i++) {
			double expected = -g[i] / (v[i] * v[i]);
			Assert.assertEquals("gradient " + i, expected, quotient[i], 1e-5 * Math.abs(expected));
			Assert.assertEquals("power-rule gradient " + i, expected, power[i], 1e-5 * Math.abs(expected));
		}
	}

	/**
	 * Compares the kernels of the two programs on a fixed case, a vector of 4096 positive values,
	 * by generated source size and by the time of a run. The quotient, which is the chosen
	 * program, generates a kernel no larger than the power's. On the CPU backend the two kernels
	 * are the same size and equally fast, because the power's expression is strength-reduced to the
	 * same division; what the choice changes is the computation, its signature and its derivative
	 * rule, which no longer depend on that reduction.
	 */
	@Test(timeout = 120000)
	public void quotientProgramIsNoLargerThanThePower() {
		PackedCollection values = integers(0, 4096).mod(97.0).divide(10.0).add(0.5).evaluate();

		CompilationMeasurement quotient = measureProgram("reciprocal/quotient", cp(values).reciprocal(), 50);
		CompilationMeasurement power = measureProgram("reciprocal/power", power(values), 50);

		Assert.assertArrayEquals(power.getOutput().toArray(), quotient.getOutput().toArray(), 1e-6);
		Assert.assertTrue(quotient.getMaxSourceChars() <= power.getMaxSourceChars());
	}
}
