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

package org.almostrealism.algebra;

import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.expression.DoubleConstant;
import io.almostrealism.expression.Exp;
import io.almostrealism.expression.Exponent;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.PowerOfTwo;
import io.almostrealism.expression.Sine;
import io.almostrealism.expression.StaticReference;
import io.almostrealism.expression.Sum;
import io.almostrealism.lang.LanguageOperations;
import io.almostrealism.lang.LanguageOperationsStub;
import io.almostrealism.profile.OperationProfileNode;
import io.almostrealism.scope.ExpressionCache;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.test.BackendTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;

/**
 * Verifies that scaling by a power of two is exact on the device.
 *
 * <p>A fast-math {@code pow()} (Metal compiles kernels with fast math) approximates
 * {@code pow(2, e)} through a logarithm and an exponential, and can miss the exact power by one
 * unit in the last place. Scales that must be exact powers of two, such as the shared exponents of
 * block floating-point formats, are corrupted by that. A constant base of two is therefore
 * rendered through {@link PowerOfTwo}, which is exact for every integer exponent.</p>
 *
 * <p>A kernel over few elements is not sent to an accelerator unless one is required, so the
 * tests with few elements evaluate on each of the {@link #backends()}.</p>
 */
public class PowerOfTwoScalingTest extends TestSuiteBase implements BackendTestFeatures {

	/** The smallest exponent whose power of two is a normal single-precision value. */
	private static final int MIN_EXPONENT = -126;

	/** The largest exponent whose power of two is a finite single-precision value. */
	private static final int MAX_EXPONENT = 127;

	/**
	 * Every integer exponent of the single-precision normal range gives the exact power of two.
	 */
	@Test(timeout = 60000)
	public void integerExponentsAreExact() throws IOException {
		int count = MAX_EXPONENT - MIN_EXPONENT + 1;
		PackedCollection exponents = integers(0, count).add(c(MIN_EXPONENT)).evaluate();

		OperationProfileNode profile = new OperationProfileNode("powerOfTwoIntegerExponents");
		PackedCollection result;

		try {
			initKernelMetrics(profile);
			result = pow(c(2.0), cp(exponents)).evaluate();
		} finally {
			logKernelMetrics(profile);
			profile.save("results/powerOfTwoIntegerExponents.xml");
		}

		double[] values = result.toArray(0, count);

		for (int i = 0; i < count; i++) {
			int e = MIN_EXPONENT + i;
			Assert.assertEquals("2^" + e, Math.scalb(1.0, e), values[i], 0.0);
		}
	}

	/**
	 * A biased exponent, the way block floating-point formats store the shared scale (an
	 * unsigned byte {@code e} for the power {@code 2^(e - 127)}), decodes to the exact power of
	 * two when the bias is removed inside the kernel.
	 */
	@Test(timeout = 60000)
	public void biasedExponentsAreExact() {
		int bias = 127;
		int count = 254;
		PackedCollection stored = integers(0, count).add(c(1.0)).evaluate();

		double[] values = pow(c(2.0), cp(stored).subtract(c(bias))).evaluate().toArray(0, count);

		for (int i = 0; i < count; i++) {
			int e = i + 1 - bias;
			Assert.assertEquals("2^" + e, Math.scalb(1.0, e), values[i], 0.0);
		}
	}

	/**
	 * Scaling a value by {@code pow(2, e)} only moves its exponent, so the product is exact.
	 */
	@Test(timeout = 60000)
	public void scalingByAPowerOfTwoIsExact() {
		int count = 64;
		PackedCollection mantissas = integers(0, count).divide(c(64.0)).add(c(1.0)).evaluate();
		PackedCollection exponents = integers(0, count).subtract(c(count / 2.0)).evaluate();

		for (ComputeRequirement backend : backends()) {
			double[] values = evaluate(cp(mantissas).multiply(pow(c(2.0), cp(exponents))), backend)
					.toArray(0, count);

			for (int i = 0; i < count; i++) {
				double mantissa = 1.0 + i / 64.0;
				int e = i - count / 2;
				Assert.assertEquals(backend + " scale " + i, Math.scalb(mantissa, e), values[i], 0.0);
			}
		}
	}

	/**
	 * A fractional exponent still gives {@code 2^x} to single precision, and an exponent beyond
	 * the range of the format still overflows to infinity or underflows to zero.
	 */
	@Test(timeout = 60000)
	public void fractionalAndOutOfRangeExponents() {
		double[] input = { 0.5, -0.5, 3.25, -7.75, 200.0, -200.0 };
		PackedCollection exponents = pack(0.5, -0.5, 3.25, -7.75, 200.0, -200.0);

		for (ComputeRequirement backend : backends()) {
			double[] values = evaluate(pow(c(2.0), cp(exponents)), backend).toArray(0, input.length);

			for (int i = 0; i < 4; i++) {
				double expected = Math.pow(2.0, input[i]);
				Assert.assertEquals(backend + " 2^" + input[i], expected, values[i], expected * 1e-6);
			}

			Assert.assertTrue(backend + " 2^200 overflows: " + values[4],
					Double.isInfinite(values[4]) || values[4] == Math.pow(2.0, 200));
			Assert.assertEquals(backend + " 2^-200 underflows", Math.pow(2.0, -200), values[5], 1e-45);
		}
	}

	/**
	 * A non-finite exponent gives the power {@link Math#pow(double, double)} gives: not-a-number
	 * for not-a-number, infinity for positive infinity and zero for negative infinity.
	 */
	@Test(timeout = 60000)
	public void nonFiniteExponents() {
		PackedCollection exponents = pack(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY);

		for (ComputeRequirement backend : backends()) {
			double[] values = evaluate(pow(c(2.0), cp(exponents)), backend).toArray(0, 3);

			Assert.assertTrue(backend + " 2^NaN: " + values[0], Double.isNaN(values[0]));
			Assert.assertEquals(backend + " 2^inf", Double.POSITIVE_INFINITY, values[1], 0.0);
			Assert.assertEquals(backend + " 2^-inf", 0.0, values[2], 0.0);
		}
	}

	/**
	 * The exponent of a {@link PowerOfTwo} is read by its decomposition as well as by the power
	 * itself, so each of those reads is an occurrence the active {@link ExpressionCache} counts,
	 * and an exponent worth declaring is offered for common sub-expression replacement rather
	 * than being computed once for every read.
	 */
	@Test(timeout = 10000)
	public void exponentIsACommonSubexpression() {
		ExpressionCache cache = new ExpressionCache();
		Expression<Double> exponent = cache.use(() -> {
			Expression<Double> x = Exp.of(new StaticReference<>(Double.class, "x"));
			Exponent.of(new DoubleConstant(2.0), x);
			return x;
		});

		Assert.assertTrue(cache.getFrequentExpressions().toString(),
				cache.getFrequentExpressions().contains(exponent));
	}

	/**
	 * A constant base of two becomes a {@link PowerOfTwo} expression, with the derivative
	 * {@code 2^x ln 2}.
	 */
	@Test(timeout = 10000)
	public void constantBaseOfTwoIsAPowerOfTwo() {
		Expression<Double> x = new StaticReference<>(Double.class, "x");
		Expression<Double> power = Exponent.of(new DoubleConstant(2.0), x);
		Assert.assertTrue(power.getClass().getSimpleName(), power instanceof PowerOfTwo);
		Assert.assertTrue("a power of two is an Exponent", power instanceof Exponent);

		Expression<Double> folded = Exponent.of(new DoubleConstant(2.0), new DoubleConstant(-3.0));
		Assert.assertEquals(0.125, folded.doubleValue().getAsDouble(), 0.0);
	}

	/**
	 * Every constant base that is a power of two, such as {@code 0.5} and {@code 4}, becomes a
	 * {@link PowerOfTwo}, while another constant base stays a general {@link Exponent}.
	 */
	@Test(timeout = 10000)
	public void constantPowerOfTwoBasesAreAPowerOfTwo() {
		Expression<Double> x = new StaticReference<>(Double.class, "x");
		Assert.assertTrue(Exponent.of(new DoubleConstant(0.5), x) instanceof PowerOfTwo);
		Assert.assertTrue(Exponent.of(new DoubleConstant(4.0), x) instanceof PowerOfTwo);
		Assert.assertFalse(Exponent.of(new DoubleConstant(3.0), x) instanceof PowerOfTwo);
	}

	/**
	 * Integer powers of the constant bases {@code 0.5} and {@code 4} are exact on the device.
	 */
	@Test(timeout = 60000)
	public void otherPowerOfTwoBasesAreExact() {
		int count = 60;
		PackedCollection exponents = integers(0, count).subtract(c(count / 2.0)).evaluate();

		for (ComputeRequirement backend : backends()) {
			double[] halves = evaluate(pow(c(0.5), cp(exponents)), backend).toArray(0, count);
			double[] fours = evaluate(pow(c(4.0), cp(exponents)), backend).toArray(0, count);

			for (int i = 0; i < count; i++) {
				int e = i - count / 2;
				Assert.assertEquals(backend + " 0.5^" + e, Math.scalb(1.0, -e), halves[i], 0.0);
				Assert.assertEquals(backend + " 4^" + e, Math.scalb(1.0, 2 * e), fours[i], 0.0);
			}
		}
	}

	/**
	 * The upper bound of a power of two is two raised to the upper bound of its exponent, as it
	 * is for every {@link Exponent}.
	 */
	@Test(timeout = 10000)
	public void upperBoundOfAPowerOfTwo() {
		Expression<Double> power = Exponent.of(new DoubleConstant(2.0),
				Sine.of(new StaticReference<>(Double.class, "x")));
		Assert.assertTrue(power instanceof PowerOfTwo);
		Assert.assertEquals(2L, power.upperBound(null).getAsLong());
	}

	/**
	 * The derivative of {@code b^x} with respect to the exponent is {@code b^x ln b}, on the
	 * diagonal of the Jacobian and zero elsewhere, for the bases {@code 2} and {@code 0.5}. It
	 * is the derivative of the power, not of the decomposition the power renders, whose whole
	 * part is constant between integers and jumps at each of them.
	 */
	@Test(timeout = 60000)
	public void derivativeIsThatOfThePower() {
		double[] input = { 0.0, 1.0, -2.0, 0.5, 3.25 };
		int n = input.length;
		CollectionProducer x = cp(pack(0.0, 1.0, -2.0, 0.5, 3.25));

		for (double base : new double[] { 2.0, 0.5 }) {
			double[] values = pow(c(base), x).delta(x).evaluate().toArray(0, n * n);

			for (int i = 0; i < n; i++) {
				for (int j = 0; j < n; j++) {
					double expected = i == j ? Math.pow(base, input[i]) * Math.log(base) : 0.0;
					Assert.assertEquals("d(" + base + "^x" + i + ")/dx" + j,
							expected, values[i * n + j], 1e-5);
				}
			}
		}
	}

	/**
	 * The upper bound of a power is never below its value when the exponent is known to be
	 * negative, where the power of the bounds is a fraction.
	 */
	@Test(timeout = 10000)
	public void upperBoundOfANegativeExponent() {
		Expression<Double> x = Sine.of(new StaticReference<>(Double.class, "x"));
		Expression<Double> exponent = Sum.<Double>of(x, new DoubleConstant(-2.0));
		Expression<Double> power = Exponent.of(new DoubleConstant(2.0), exponent);

		Assert.assertEquals(-1L, exponent.upperBound(null).getAsLong());
		Assert.assertEquals(1L, power.upperBound(null).getAsLong());
	}

	/**
	 * A replaced exponent changes the rendered decomposition together with the power, and a
	 * replaced base gives the power of the new base rather than a power of two.
	 */
	@Test(timeout = 10000)
	public void replacedOperandsAreRendered() {
		LanguageOperations lang = new LanguageOperationsStub();
		Expression<Double> x = new StaticReference<>(Double.class, "x");
		Expression<Double> y = new StaticReference<>(Double.class, "y");
		Expression<Double> power = Exponent.of(new DoubleConstant(2.0), x);

		Assert.assertEquals(Exponent.of(new DoubleConstant(2.0), y).getExpression(lang),
				power.replace(x, y).getExpression(lang));
		Assert.assertEquals(0.125, power.replace(x, new DoubleConstant(-3.0)).doubleValue().getAsDouble(), 0.0);
		Assert.assertEquals(Exponent.of(y, x).getExpression(lang),
				power.replace(new DoubleConstant(2.0), y).getExpression(lang));
	}

	/**
	 * The derivative of {@code x 2^x} is {@code 2^x (1 + x ln 2)}, so a graph that contains the
	 * power among other operations is not differentiated through the decomposition either.
	 */
	@Test(timeout = 60000)
	public void derivativeOfACompositeIsThatOfThePower() {
		double[] input = { 0.0, 1.0, -2.0, 0.5, 1.25 };
		int n = input.length;
		CollectionProducer x = cp(pack(0.0, 1.0, -2.0, 0.5, 1.25));

		double[] values = x.multiply(pow(c(2.0), x)).delta(x).evaluate().toArray(0, n * n);

		for (int i = 0; i < n * n; i++) {
			double v = input[i / n];
			double expected = i / n == i % n ? Math.pow(2.0, v) * (1.0 + v * Math.log(2.0)) : 0.0;
			Assert.assertEquals("element " + i, expected, values[i], 1e-5);
		}
	}
}
