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

package org.almostrealism.collect.computations.test;

import io.almostrealism.collect.Algebraic;
import io.almostrealism.compute.Process;
import io.almostrealism.relation.Producer;
import io.almostrealism.uml.Signature;
import org.almostrealism.calculus.ReduceAxis;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.CollectionExtremumComputation;
import org.almostrealism.util.GradientTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Arrays;
import java.util.function.DoubleUnaryOperator;
import java.util.function.UnaryOperator;

/**
 * Verifies the {@link ReduceAxis reduced} deltas that computations derive from their own
 * structure, against the derivative computed on the host and, where it is formed, the
 * contraction of the full Jacobian:
 * <ul>
 *   <li>{@link org.almostrealism.collect.computations.CollectionMaxComputation} and its mirror
 *       {@link org.almostrealism.collect.computations.CollectionMinComputation}, whose extremum
 *       depends only on the element it selects. Each group of the input has a distinct extremum,
 *       so the derivative is defined everywhere it is checked, and the derivative of the minimum
 *       agrees with the central difference at a unique minimum.</li>
 *   <li>Element-wise computations whose operands both depend on the target, which the
 *       chain rule passes on to every operand through the computation's element-wise
 *       partial derivatives.</li>
 *   <li>Element-wise functions of one operand (negation, the exponential, the logarithm, the
 *       trigonometric and hyperbolic functions, powers, extrema with a bound), mean-centering and standardization
 *       written as the formula it is, whose reduced deltas are also checked to form no
 *       computation larger than the function: no Jacobian.</li>
 * </ul>
 *
 * @author Michael Murray
 */
public class ReducedDeltaRulesTest extends TestSuiteBase implements GradientTestFeatures {
	/** The number of elements of the target in the element-wise tests. */
	private static final int SIZE = 5;

	/** The number of groups, and the size of each, in the tests of the maximum. */
	private static final int GROUPS = 3, GROUP_SIZE = 4;

	/**
	 * The number of elements of the target in the tests that bound the size of the reduced
	 * deltas, large enough that a Jacobian would exceed the bound many times over.
	 */
	private static final int WIDE = 48;

	/** The number of rows, and the size of each, in the tests of mean-centering. */
	private static final int ROWS = 8, ROW_SIZE = 6;

	/**
	 * {@code x / (x² + 1)}, whose numerator and denominator both depend on {@code x}, has
	 * the derivative {@code (1 - x²) / (x² + 1)²} at every element, for either axis.
	 */
	@Test(timeout = 60000)
	public void quotientOfDependentOperands() {
		PackedCollection input = new PackedCollection(shape(SIZE)).randnFill();
		PackedCollection gradient = new PackedCollection(shape(SIZE)).randnFill();
		double[] x = input.toArray();
		double[] g = gradient.toArray();

		double[] expected = new double[SIZE];
		for (int i = 0; i < SIZE; i++) {
			double d = x[i] * x[i] + 1;
			expected[i] = g[i] * (1 - x[i] * x[i]) / (d * d);
		}

		CollectionProducer target = cp(input);
		assertAllAxes(target.divide(target.multiply(target).add(c(1.0))), target, cp(gradient), expected);
	}

	/**
	 * {@code x / Σx} divides by a single element broadcast to every position, so the
	 * gradient of each element collects the contribution of every output through the sum:
	 * {@code g_j / S - (Σ_i g_i x_i) / S²}. The values are positive, so the sum is not
	 * close to zero.
	 */
	@Test(timeout = 60000)
	public void quotientByBroadcastSum() {
		PackedCollection input = new PackedCollection(shape(SIZE)).randFill();
		PackedCollection gradient = new PackedCollection(shape(SIZE)).randnFill();
		double[] x = input.toArray();
		double[] g = gradient.toArray();

		double s = Arrays.stream(x).sum();
		double gx = 0;
		for (int i = 0; i < SIZE; i++) {
			gx += g[i] * x[i];
		}

		double[] expected = new double[SIZE];
		for (int j = 0; j < SIZE; j++) {
			expected[j] = g[j] / s - gx / (s * s);
		}

		CollectionProducer target = cp(input);
		CollectionProducer f = target.divide(target.sum());
		assertMatches("out", expected, evaluate(f.delta(target, ReduceAxis.OUT, cp(gradient))));
		assertMatches("jacobian", expected, evaluate(jacobianGradient(f, target, cp(gradient))));
	}

	/**
	 * The sigmoid {@code 1 / (1 + e^-x)} divides a constant by a function of the target,
	 * and has the derivative {@code σ(x)(1 - σ(x))}, also when the target is a matrix.
	 */
	@Test(timeout = 60000)
	public void sigmoid() {
		PackedCollection input = new PackedCollection(shape(2, SIZE)).randnFill();
		PackedCollection gradient = new PackedCollection(shape(2, SIZE)).randnFill();
		double[] x = input.toArray();
		double[] g = gradient.toArray();

		double[] expected = new double[x.length];
		for (int i = 0; i < x.length; i++) {
			double s = 1.0 / (1.0 + Math.exp(-x[i]));
			expected[i] = g[i] * s * (1 - s);
		}

		CollectionProducer target = cp(input);
		assertAllAxes(sigmoid(target), target, cp(gradient), expected);
	}

	/**
	 * A product in which the target appears twice, {@code x · x · 3}, has the derivative
	 * {@code 6x}: the partials of both appearances are summed.
	 */
	@Test(timeout = 60000)
	public void productWithRepeatedOperand() {
		PackedCollection input = new PackedCollection(shape(SIZE)).randnFill();
		PackedCollection gradient = new PackedCollection(shape(SIZE)).randnFill();
		double[] x = input.toArray();
		double[] g = gradient.toArray();

		double[] expected = new double[SIZE];
		for (int i = 0; i < SIZE; i++) {
			expected[i] = g[i] * 6 * x[i];
		}

		CollectionProducer target = cp(input);
		CollectionProducer f = target.multiply(target).multiply(cp(new PackedCollection(shape(SIZE)).fill(3.0)));
		assertAllAxes(f, target, cp(gradient), expected);
	}

	/**
	 * The output-reduced delta passes each group's weight to the position of its maximum,
	 * and nothing to the other positions; with no weight, each maximum is weighted by one.
	 */
	@Test(timeout = 60000)
	public void maxOutputReduced() {
		PackedCollection values = groups();
		PackedCollection gradient = new PackedCollection(shape(GROUPS)).randnFill();
		int[] argmax = maxPositions(values.toArray());
		double[] g = gradient.toArray();

		double[] expected = new double[GROUPS * GROUP_SIZE];
		double[] ones = new double[GROUPS * GROUP_SIZE];
		for (int r = 0; r < GROUPS; r++) {
			expected[r * GROUP_SIZE + argmax[r]] = g[r];
			ones[r * GROUP_SIZE + argmax[r]] = 1.0;
		}

		CollectionProducer input = cp(values);
		CollectionProducer max = max(input.traverse(1));
		assertMatches("weighted", expected, evaluate(max.delta(input, ReduceAxis.OUT, cp(gradient))));
		assertMatches("unweighted", ones, evaluate(max.delta(input, ReduceAxis.OUT)));
	}

	/**
	 * The output-reduced delta of the maximum of a function of the target is the gradient
	 * of the selected element of that function, and agrees with contracting the full
	 * Jacobian of the maximum. The values are positive, so squaring them keeps the
	 * position of each maximum.
	 */
	@Test(timeout = 60000)
	public void maxOutputReducedThroughInput() {
		PackedCollection values = new PackedCollection(shape(GROUPS, GROUP_SIZE)).randFill();
		PackedCollection gradient = new PackedCollection(shape(GROUPS)).randnFill();
		double[] v = values.toArray();
		int[] argmax = maxPositions(v);
		double[] g = gradient.toArray();

		double[] expected = new double[GROUPS * GROUP_SIZE];
		for (int r = 0; r < GROUPS; r++) {
			int i = r * GROUP_SIZE + argmax[r];
			expected[i] = g[r] * 2 * v[i];
		}

		CollectionProducer input = cp(values);
		CollectionProducer max = max(input.multiply(input).traverse(1));
		assertMatches("reduced", expected, evaluate(max.delta(input, ReduceAxis.OUT, cp(gradient))));
		assertMatches("jacobian", expected, evaluate(jacobianGradient(max, input, cp(gradient))));
	}

	/**
	 * The input-reduced delta is the tangent of the element each maximum selects.
	 */
	@Test(timeout = 60000)
	public void maxInputReduced() {
		PackedCollection values = groups();
		PackedCollection tangent = new PackedCollection(shape(GROUPS, GROUP_SIZE)).randnFill();
		int[] argmax = maxPositions(values.toArray());
		double[] t = tangent.toArray();

		double[] expected = new double[GROUPS];
		for (int r = 0; r < GROUPS; r++) {
			expected[r] = t[r * GROUP_SIZE + argmax[r]];
		}

		CollectionProducer input = cp(values);
		CollectionProducer max = max(input.traverse(1));
		assertMatches("tangent", expected, evaluate(max.delta(input, ReduceAxis.IN, cp(tangent))));
	}

	/**
	 * The full Jacobian of each maximum is one at the position it selects and zero
	 * elsewhere, rather than an aggregation of the input's Jacobian.
	 */
	@Test(timeout = 60000)
	public void maxJacobian() {
		PackedCollection values = groups();
		int[] argmax = maxPositions(values.toArray());
		int size = GROUPS * GROUP_SIZE;

		double[] expected = new double[GROUPS * size];
		for (int r = 0; r < GROUPS; r++) {
			expected[r * size + r * GROUP_SIZE + argmax[r]] = 1.0;
		}

		CollectionProducer input = cp(values);
		assertMatches("jacobian", expected, evaluate(max(input.traverse(1)).delta(input)));
	}

	/**
	 * The output-reduced delta of the minimum passes each group's weight to the position of
	 * its minimum, which is selected by {@code indexOfMin} rather than {@code indexOfMax}, and
	 * nothing to the other positions; with no weight, each minimum is weighted by one.
	 */
	@Test(timeout = 60000)
	public void minOutputReduced() {
		PackedCollection values = groups();
		PackedCollection gradient = new PackedCollection(shape(GROUPS)).randnFill();
		int[] argmin = minPositions(values.toArray());
		double[] g = gradient.toArray();

		double[] weighted = new double[GROUPS * GROUP_SIZE];
		double[] unit = new double[GROUPS * GROUP_SIZE];
		for (int r = 0; r < GROUPS; r++) {
			weighted[r * GROUP_SIZE + argmin[r]] = g[r];
			unit[r * GROUP_SIZE + argmin[r]] = 1.0;
		}

		CollectionProducer input = cp(values);
		CollectionProducer min = min(input.traverse(1));
		assertMatches("weighted", weighted, evaluate(min.delta(input, ReduceAxis.OUT, cp(gradient))));
		assertMatches("unweighted", unit, evaluate(min.delta(input, ReduceAxis.OUT)));
	}

	/**
	 * The output-reduced delta of the minimum of a function of the target is the gradient of
	 * the selected element of that function, and agrees with contracting the full Jacobian of
	 * the minimum. The values are positive, so squaring them keeps the position of each minimum.
	 */
	@Test(timeout = 60000)
	public void minOutputReducedThroughInput() {
		PackedCollection values = new PackedCollection(shape(GROUPS, GROUP_SIZE)).randFill();
		PackedCollection gradient = new PackedCollection(shape(GROUPS)).randnFill();
		double[] v = values.toArray();
		int[] argmin = minPositions(v);
		double[] g = gradient.toArray();

		double[] expected = new double[GROUPS * GROUP_SIZE];
		for (int r = 0; r < GROUPS; r++) {
			int i = r * GROUP_SIZE + argmin[r];
			expected[i] = g[r] * 2 * v[i];
		}

		CollectionProducer input = cp(values);
		CollectionProducer min = min(input.multiply(input).traverse(1));
		assertMatches("reduced", expected, evaluate(min.delta(input, ReduceAxis.OUT, cp(gradient))));
		assertMatches("jacobian", expected, evaluate(jacobianGradient(min, input, cp(gradient))));
	}

	/**
	 * The input-reduced delta of the minimum is the tangent of the element each minimum
	 * selects, which differs from the element the maximum would select.
	 */
	@Test(timeout = 60000)
	public void minInputReduced() {
		PackedCollection values = groups();
		PackedCollection tangent = new PackedCollection(shape(GROUPS, GROUP_SIZE)).randnFill();
		double[] v = values.toArray();
		int[] argmin = minPositions(v);
		int[] argmax = maxPositions(v);
		double[] t = tangent.toArray();

		double[] expected = new double[GROUPS];
		for (int r = 0; r < GROUPS; r++) {
			Assert.assertNotEquals("group " + r + " minimum and maximum coincide", argmax[r], argmin[r]);
			expected[r] = t[r * GROUP_SIZE + argmin[r]];
		}

		CollectionProducer input = cp(values);
		CollectionProducer min = min(input.traverse(1));
		assertMatches("tangent", expected, evaluate(min.delta(input, ReduceAxis.IN, cp(tangent))));
	}

	/**
	 * The minimum mirrors the maximum: its full Jacobian is one at the position each minimum
	 * selects and zero elsewhere, rather than an aggregation of the input's Jacobian.
	 */
	@Test(timeout = 60000)
	public void minJacobian() {
		PackedCollection values = groups();
		int[] argmin = minPositions(values.toArray());
		int size = GROUPS * GROUP_SIZE;

		double[] expected = new double[GROUPS * size];
		for (int r = 0; r < GROUPS; r++) {
			expected[r * size + r * GROUP_SIZE + argmin[r]] = 1.0;
		}

		CollectionProducer input = cp(values);
		assertMatches("jacobian", expected, evaluate(min(input.traverse(1)).delta(input)));
	}

	/**
	 * The full Jacobian of the minimum agrees with the numerical gradient at a point whose
	 * minimum is unique: it is one at the position of the minimum and zero elsewhere, and so
	 * is the central difference, since a small perturbation of any other element leaves the
	 * minimum unchanged while a perturbation of the minimum moves it one-for-one. This checks
	 * the selection-based derivative against the definition of the derivative itself.
	 */
	@Test(timeout = 60000)
	public void minJacobianByCentralDifference() {
		// A single group whose minimum (-0.5 at index 3) is unique
		PackedCollection input = pack(0.6, -0.2, 0.9, -0.5, 0.3);
		double[] values = input.toArray();

		double eps = 1e-4;
		double[] expected = new double[values.length];
		for (int i = 0; i < values.length; i++) {
			expected[i] = (hostMin(values, i, eps) - hostMin(values, i, -eps)) / (2 * eps);
		}

		assertMatches("central difference", expected, evaluate(cp(input).min().delta(cp(input))));
	}

	/**
	 * Asserts that the output-reduced and input-reduced deltas of an element-wise
	 * computation, and the contraction of its full Jacobian, all have the expected values.
	 * The Jacobian of an element-wise computation is diagonal, so its vector-Jacobian and
	 * Jacobian-vector products with the same vector are equal.
	 *
	 * @param function the element-wise computation
	 * @param target   the producer to differentiate with respect to
	 * @param vector   the upstream gradient, also used as the tangent
	 * @param expected the expected values
	 */
	private void assertAllAxes(CollectionProducer function, CollectionProducer target,
							   Producer<PackedCollection> vector, double[] expected) {
		assertMatches("out", expected, evaluate(function.delta(target, ReduceAxis.OUT, vector)));
		assertMatches("in", expected, evaluate(function.delta(target, ReduceAxis.IN, vector)));
		assertMatches("jacobian", expected, evaluate(jacobianGradient(function, target, vector)));
	}

	/**
	 * Negation, and with it every subtraction, has the derivative {@code -1} at every element,
	 * and its reduced deltas negate the weight or the tangent: neither forms the
	 * {@code n × n} negative identity, which the reverse-mode delta of a subtraction once
	 * contracted, so that its cost grew with the square of the size.
	 */
	@Test(timeout = 60000)
	public void negation() {
		assertElementwise(CollectionProducer::minus, new PackedCollection(shape(WIDE)).randnFill(), x -> -1.0);
	}

	/**
	 * The exponential, the logarithm, the sine, the cosine, the hyperbolic tangent and a
	 * power of the target each scale the weight (or the tangent) by their element-wise
	 * derivative, without forming the diagonal Jacobian of the function.
	 */
	@Test(timeout = 120000)
	public void elementwiseFunctions() {
		PackedCollection values = new PackedCollection(shape(WIDE)).randnFill();
		PackedCollection positive = cp(new PackedCollection(shape(WIDE)).randFill()).add(0.5).evaluate();

		assertElementwise(CollectionProducer::exp, values, Math::exp);
		assertElementwise(CollectionProducer::log, positive, x -> 1.0 / x);
		assertElementwise(this::sin, values, Math::cos);
		assertElementwise(this::cos, values, x -> -Math.sin(x));
		assertElementwise(this::tanh, values, x -> 1.0 - Math.tanh(x) * Math.tanh(x));
		assertElementwise(x -> x.pow(3.0), values, x -> 3.0 * x * x);
		assertElementwise(CollectionProducer::sqrt, positive, x -> 0.5 / Math.sqrt(x));
	}

	/**
	 * The rectifier {@code max(x, 0)} scales the weight (or the tangent) by its step, one where
	 * the input is positive and zero elsewhere, without forming the diagonal Jacobian of the
	 * function. A rate population's adjoint step differentiates through it, so a Jacobian here
	 * would be the size of the square of the population.
	 */
	@Test(timeout = 60000)
	public void rectifier() {
		assertElementwise(this::rectify, new PackedCollection(shape(WIDE)).randnFill(),
				x -> x > 0 ? 1.0 : 0.0);
	}

	/**
	 * The element-wise maximum and minimum with a bound, on either side, and the clamp built from
	 * both, scale the weight (or the tangent) by one where the target is selected and zero
	 * elsewhere, without forming a Jacobian.
	 */
	@Test(timeout = 120000)
	public void elementwiseExtrema() {
		PackedCollection values = new PackedCollection(shape(WIDE)).randnFill();
		assertElementwise(x -> max(x, c(0.25)), values, x -> x > 0.25 ? 1.0 : 0.0);
		assertElementwise(x -> max(c(0.25), x), values, x -> x > 0.25 ? 1.0 : 0.0);
		assertElementwise(x -> min(x, c(0.25)), values, x -> x < 0.25 ? 1.0 : 0.0);
		assertElementwise(x -> min(c(0.25), x), values, x -> x < 0.25 ? 1.0 : 0.0);
		assertElementwise(x -> bound(x, -0.5, 0.5), values, x -> Math.abs(x) < 0.5 ? 1.0 : 0.0);
	}

	/**
	 * The absolute value scales by the sign of the target, the remainder of dividing by a constant
	 * passes the weight through, and the floor has a derivative of zero, without forming a
	 * Jacobian. The remainder is doubled so that its delta is not the weight itself.
	 */
	@Test(timeout = 60000)
	public void absoluteValueRemainderAndFloor() {
		PackedCollection values = new PackedCollection(shape(WIDE)).randnFill();
		assertElementwise(this::abs, values, x -> x > 0 ? 1.0 : -1.0);
		assertElementwise(x -> mod(x, c(0.75)).multiply(2.0), values, x -> 2.0);
		assertElementwise(this::floor, values, x -> 0.0);
	}

	/**
	 * The delta of the floor of a composite is algebraically zero on every axis, so a consumer
	 * recognizes it and the derivative graph of the composite is not built only to be multiplied
	 * by zero.
	 */
	@Test(timeout = 60000)
	public void floorOfCompositeHasZeroDelta() {
		CollectionProducer x = cp(new PackedCollection(shape(SIZE)).randnFill());
		PackedCollection weights = new PackedCollection(shape(SIZE, SIZE)).randnFill();
		PackedCollection vector = new PackedCollection(shape(SIZE)).randnFill();
		CollectionProducer composite = tanh(matmul(cp(weights), exp(x)).reshape(shape(SIZE)).add(x));

		CollectionProducer jacobian = floor(composite).delta(x);
		Assert.assertTrue(Algebraic.isZero(jacobian));
		Assert.assertEquals(shape(SIZE, SIZE), shape(jacobian));

		for (ReduceAxis axis : new ReduceAxis[] {ReduceAxis.OUT, ReduceAxis.IN}) {
			CollectionProducer reduced = floor(composite).delta(x, axis, cp(vector));
			Assert.assertTrue(axis + " delta must be zero", Algebraic.isZero(reduced));
			Assert.assertEquals(shape(SIZE), shape(reduced));
		}
	}

	/**
	 * The remainder {@code 5 mod x} of dividing by the target has the derivative {@code -q}, the
	 * negated whole quotient, away from the values of {@code x} at which {@code q} jumps.
	 */
	@Test(timeout = 60000)
	public void remainderByDependentDivisor() {
		PackedCollection divisors = PackedCollection.of(0.7, 1.1, 1.9, 2.2, 3.0, 4.5);
		assertElementwise(x -> mod(c(5.0), x), divisors, x -> -Math.floor(5.0 / x));
	}

	/**
	 * The floating-point remainder truncates its quotient, so the whole quotient of {@code -5}
	 * divided by a positive {@code x} is {@code -floor(5 / x)} and the derivative of
	 * {@code -5 mod x} with respect to {@code x} is {@code floor(5 / x)}. A derivative built from
	 * {@code floor(a / b)} would be one larger at every one of these divisors.
	 */
	@Test(timeout = 60000)
	public void remainderOfNegativeDividendByDependentDivisor() {
		PackedCollection divisors = PackedCollection.of(0.7, 1.1, 1.9, 2.2, 3.0, 4.5);
		assertElementwise(x -> mod(c(-5.0), x), divisors, x -> Math.floor(5.0 / x));
	}

	/**
	 * {@code max(sin(x), cos(x))} depends on the target through both operands, so each output
	 * takes the derivative of the operand it selects.
	 */
	@Test(timeout = 60000)
	public void maximumOfDependentOperands() {
		assertElementwise(x -> max(sin(x), cos(x)), new PackedCollection(shape(WIDE)).randnFill(),
				x -> Math.sin(x) > Math.cos(x) ? Math.cos(x) : -Math.sin(x));
	}

	/**
	 * {@code rectify(x)} is the {@code max(x, 0)} computation itself: both are a
	 * {@link CollectionExtremumComputation} with the same signature, the key their compiled kernel
	 * is identified by. The shape of the result is that of {@code x}, whatever its traversal axis.
	 */
	@Test(timeout = 60000)
	public void rectifierIsTheMaximumWithZero() {
		PackedCollection values = new PackedCollection(shape(ROWS, ROW_SIZE)).randnFill();
		CollectionProducer each = cp(values).traverseEach();
		Assert.assertTrue(rectify(each).getClass().getSimpleName(),
				rectify(each) instanceof CollectionExtremumComputation);
		Assert.assertTrue(max(each, c(0.0)).getClass().getSimpleName(),
				max(each, c(0.0)) instanceof CollectionExtremumComputation);
		Assert.assertNotEquals(Signature.of(max(each, c(0.0))), Signature.of(min(each, c(0.0))));

		for (int axis = 0; axis <= 2; axis++) {
			CollectionProducer x = cp(values).traverse(axis);
			CollectionProducer rectified = rectify(x);
			CollectionProducer maximum = max(x, c(0.0));
			Assert.assertSame("axis " + axis, maximum.getClass(), rectified.getClass());
			Assert.assertNotNull("axis " + axis, Signature.of(maximum));
			Assert.assertEquals("axis " + axis, Signature.of(maximum), Signature.of(rectified));
			Assert.assertEquals("axis " + axis, shape(x), shape(rectified));
		}
	}

	/**
	 * The operand order of a maximum with zero does not matter: {@code max(0, x)} has the signature
	 * of {@code rectify(x)}, whether the zero is a constant or a collection of zeros, and the same
	 * derivative, which is zero where {@code x} is zero.
	 */
	@Test(timeout = 60000)
	public void maximumWithZeroIgnoresOperandOrder() {
		PackedCollection values = PackedCollection.of(-1.5, 0.0, 2.5, 0.0, 0.25);
		CollectionProducer x = cp(values);
		Assert.assertEquals(Signature.of(rectify(x)), Signature.of(max(c(0.0), x)));
		Assert.assertEquals(Signature.of(max(x, zeros(shape(x)))), Signature.of(max(zeros(shape(x)), x)));

		assertElementwise(v -> max(c(0.0), v), values, v -> v > 0 ? 1.0 : 0.0);
		assertElementwise(v -> max(zeros(shape(v)), v), values, v -> v > 0 ? 1.0 : 0.0);
		assertElementwise(this::rectify, values, v -> v > 0 ? 1.0 : 0.0);
	}

	/**
	 * A minimum with zero is one computation in either operand order, as a maximum with zero is:
	 * {@code min(0, x)} has the signature of {@code min(x, 0)} and the same derivative, which is
	 * zero where {@code x} is zero.
	 */
	@Test(timeout = 60000)
	public void minimumWithZeroIgnoresOperandOrder() {
		PackedCollection values = PackedCollection.of(-1.5, 0.0, 2.5, 0.0, -0.25);
		CollectionProducer x = cp(values);
		Assert.assertEquals(Signature.of(min(x, c(0.0))), Signature.of(min(c(0.0), x)));

		assertElementwise(v -> min(v, c(0.0)), values, v -> v < 0 ? 1.0 : 0.0);
		assertElementwise(v -> min(c(0.0), v), values, v -> v < 0 ? 1.0 : 0.0);
	}

	/**
	 * How a zero operand is written does not matter: an extremum with a collection of zeros, a
	 * constant fill of zero or a reshaped zero is the computation of the extremum with
	 * {@code c(0.0)}, with the same signature, whichever operand is the zero. The operand is
	 * traversed to its elements, the axis at which a single value is broadcast, because the
	 * traversal axis of the result is part of what is requested.
	 */
	@Test(timeout = 60000)
	public void extremumWithAnyZeroIsOneComputation() {
		CollectionProducer x = cp(new PackedCollection(shape(ROWS, ROW_SIZE)).randnFill()).traverse(2);
		CollectionProducer[] forms = {
				zeros(shape(x)), constant(shape(x), 0.0), c(0.0).reshape(shape(1, 1)), zeros(shape(1))
		};

		for (CollectionProducer zero : forms) {
			String form = zero.describe() + " " + shape(zero);
			Assert.assertEquals(form, Signature.of(rectify(x)), Signature.of(max(x, zero)));
			Assert.assertEquals(form, Signature.of(rectify(x)), Signature.of(max(zero, x)));
			Assert.assertEquals(form, Signature.of(min(x, c(0.0))), Signature.of(min(x, zero)));
			Assert.assertEquals(form, Signature.of(min(x, c(0.0))), Signature.of(min(zero, x)));
		}
	}

	/**
	 * An extremum with any constant, not only zero, is one computation in either operand order and
	 * however the constant is written, and has one derivative: zero where the operands are equal.
	 */
	@Test(timeout = 60000)
	public void extremumWithConstantIgnoresOperandOrder() {
		PackedCollection values = PackedCollection.of(-1.5, 0.25, 2.5, 0.25, 0.0);
		CollectionProducer x = cp(values).traverseEach();

		for (CollectionProducer bound : new CollectionProducer[] {
				c(0.25), constant(shape(x), 0.25), c(0.25).reshape(shape(1, 1)) }) {
			String form = bound.describe() + " " + shape(bound);
			Assert.assertNotNull(form, Signature.of(max(x, bound)));
			Assert.assertEquals(form, Signature.of(max(x, c(0.25))), Signature.of(max(x, bound)));
			Assert.assertEquals(form, Signature.of(max(x, c(0.25))), Signature.of(max(bound, x)));
			Assert.assertEquals(form, Signature.of(min(x, c(0.25))), Signature.of(min(x, bound)));
			Assert.assertEquals(form, Signature.of(min(x, c(0.25))), Signature.of(min(bound, x)));
			Assert.assertEquals(form, shape(x), shape(max(bound, x)));
		}

		Assert.assertNotEquals(Signature.of(max(x, c(0.25))), Signature.of(max(x, c(0.5))));

		assertElementwise(v -> max(v, c(0.25)), values, v -> v > 0.25 ? 1.0 : 0.0);
		assertElementwise(v -> max(c(0.25), v), values, v -> v > 0.25 ? 1.0 : 0.0);
		assertElementwise(v -> min(v, c(0.25)), values, v -> v < 0.25 ? 1.0 : 0.0);
		assertElementwise(v -> min(c(0.25), v), values, v -> v < 0.25 ? 1.0 : 0.0);
	}

	/**
	 * A constant operand whose shape does not broadcast with the other operand is rejected as any
	 * other such operand is, rather than being stretched to fit because its value is known.
	 */
	@Test(timeout = 60000)
	public void extremumRejectsMismatchedConstant() {
		CollectionProducer x = cp(new PackedCollection(shape(4)).randnFill());

		for (CollectionProducer mismatched : new CollectionProducer[] {
				cp(new PackedCollection(shape(3))), zeros(shape(3)), constant(shape(3), 0.25) }) {
			Assert.assertThrows(IllegalArgumentException.class, () -> max(x, mismatched));
			Assert.assertThrows(IllegalArgumentException.class, () -> min(mismatched, x));
		}
	}

	/**
	 * A zero operand that sets the shape of the result still does: a single value rectified
	 * against a collection of zeros is repeated at every position, and its output-reduced delta
	 * gathers the weight of all of them.
	 */
	@Test(timeout = 60000)
	public void extremumOfSingleValueWithZeros() {
		PackedCollection value = PackedCollection.of(1.75);
		PackedCollection gradient = new PackedCollection(shape(SIZE)).randnFill();
		CollectionProducer v = cp(value);
		double sum = Arrays.stream(gradient.toArray()).sum();

		for (CollectionProducer f : new CollectionProducer[] {
				max(v, zeros(shape(SIZE))), max(zeros(shape(SIZE)), v) }) {
			Assert.assertEquals(SIZE, shape(f).getTotalSize());
			assertMatches("value", new double[] { 1.75, 1.75, 1.75, 1.75, 1.75 }, evaluate(f));
			assertMatches("out", new double[] { sum }, evaluate(f.delta(v, ReduceAxis.OUT, cp(gradient))));
		}
	}

	/**
	 * A single value broadcast by a product or a quotient collects the contribution of every
	 * output: {@code s · x} has the output-reduced delta {@code Σ g x} with respect to {@code s},
	 * and {@code x / s} has {@code -Σ g x / s²}, each in the shape of {@code s}.
	 */
	@Test(timeout = 60000)
	public void broadcastScalarTarget() {
		PackedCollection input = new PackedCollection(shape(SIZE)).randnFill();
		PackedCollection gradient = new PackedCollection(shape(SIZE)).randnFill();
		PackedCollection scalar = PackedCollection.of(1.75);
		double[] x = input.toArray();
		double[] g = gradient.toArray();
		double gx = 0;
		for (int i = 0; i < SIZE; i++) gx += g[i] * x[i];

		CollectionProducer s = cp(scalar);
		CollectionProducer product = s.multiply(cp(input)).delta(s, ReduceAxis.OUT, cp(gradient));
		CollectionProducer quotient = cp(input).divide(s).delta(s, ReduceAxis.OUT, cp(gradient));
		Assert.assertEquals(1, shape(product).getTotalSize());
		Assert.assertEquals(1, shape(quotient).getTotalSize());
		assertMatches("product", new double[] { gx }, evaluate(product));
		assertMatches("quotient", new double[] { -gx / (1.75 * 1.75) }, evaluate(quotient));
	}

	/**
	 * A power whose exponent depends on the target, {@code x^x}, declares no element-wise
	 * partial for its exponent, so its deltas fall back to the general rule and still have
	 * the derivative {@code x^x · (ln x + 1)} on every axis.
	 */
	@Test(timeout = 60000)
	public void powerOfDependentExponent() {
		PackedCollection input = cp(new PackedCollection(shape(SIZE)).randFill()).add(0.5).evaluate();
		PackedCollection gradient = new PackedCollection(shape(SIZE)).randnFill();
		double[] x = input.toArray();
		double[] g = gradient.toArray();

		double[] expected = new double[SIZE];
		for (int i = 0; i < SIZE; i++) {
			expected[i] = g[i] * Math.pow(x[i], x[i]) * (Math.log(x[i]) + 1.0);
		}

		CollectionProducer target = cp(input);
		assertAllAxes(target.pow(target), target, cp(gradient), expected);
	}

	/**
	 * The deviation of each element from the mean of its row, {@code x - mean(x)}, has the
	 * output-reduced delta {@code g - mean(g)} along each row and the input-reduced delta
	 * {@code t - mean(t)}, and neither forms a computation larger than the input: the mean
	 * broadcast back to the row is subtracted through a negation whose reduced delta is
	 * element-wise.
	 */
	@Test(timeout = 60000)
	public void meanCentering() {
		PackedCollection input = new PackedCollection(shape(ROWS, ROW_SIZE)).randnFill();
		PackedCollection vector = new PackedCollection(shape(ROWS, ROW_SIZE)).randnFill();
		double[] v = vector.toArray();

		double[] expected = new double[v.length];
		for (int r = 0; r < ROWS; r++) {
			double mean = 0;
			for (int i = 0; i < ROW_SIZE; i++) mean += v[r * ROW_SIZE + i];
			mean /= ROW_SIZE;

			for (int i = 0; i < ROW_SIZE; i++) {
				expected[r * ROW_SIZE + i] = v[r * ROW_SIZE + i] - mean;
			}
		}

		CollectionProducer target = cp(input);
		CollectionProducer f = subtractMean(target.traverse(1));
		assertMatches("out", expected, evaluate(f.delta(target, ReduceAxis.OUT, cp(vector))));
		assertMatches("in", expected, evaluate(f.delta(target, ReduceAxis.IN, cp(vector))));
		assertReduced(f, target, cp(vector));
	}

	/**
	 * Standardization written out as the formula it is, the deviation from the mean divided
	 * by the square root of the mean squared deviation, differentiates by the derivative
	 * rules alone to the closed form {@code (g - mean(g) - x̂ · mean(g · x̂)) / σ} along each
	 * row, and its reduced deltas form no computation larger than the input. The Jacobian
	 * {@code (δᵢⱼ - 1/n - x̂ᵢ x̂ⱼ / n) / σ} of each row is symmetric, so the input-reduced
	 * delta of a tangent equal to {@code g} has the same closed form, and both axes are checked.
	 */
	@Test(timeout = 120000)
	public void standardization() {
		double eps = 1e-5;
		PackedCollection input = new PackedCollection(shape(ROWS, ROW_SIZE)).randnFill();
		PackedCollection gradient = new PackedCollection(shape(ROWS, ROW_SIZE)).randnFill();
		double[] x = input.toArray();
		double[] g = gradient.toArray();

		double[] expected = new double[x.length];
		for (int r = 0; r < ROWS; r++) {
			int start = r * ROW_SIZE;
			double mean = 0;
			for (int i = 0; i < ROW_SIZE; i++) mean += x[start + i];
			mean /= ROW_SIZE;

			double variance = 0;
			for (int i = 0; i < ROW_SIZE; i++) variance += (x[start + i] - mean) * (x[start + i] - mean);
			double sigma = Math.sqrt(variance / ROW_SIZE + eps);

			double gMean = 0;
			double gxMean = 0;
			for (int i = 0; i < ROW_SIZE; i++) {
				gMean += g[start + i] / ROW_SIZE;
				gxMean += g[start + i] * (x[start + i] - mean) / sigma / ROW_SIZE;
			}

			for (int i = 0; i < ROW_SIZE; i++) {
				double xHat = (x[start + i] - mean) / sigma;
				expected[start + i] = (g[start + i] - gMean - xHat * gxMean) / sigma;
			}
		}

		CollectionProducer target = cp(input);
		CollectionProducer deviation = subtractMean(target.traverse(1));
		CollectionProducer standardDeviation = mean(sq(deviation)).add(c(eps)).sqrt();
		CollectionProducer standardized = deviation.divide(standardDeviation);

		assertMatches("out", expected, evaluate(standardized.delta(target, ReduceAxis.OUT, cp(gradient))));
		assertMatches("in", expected, evaluate(standardized.delta(target, ReduceAxis.IN, cp(gradient))));
		assertReduced(standardized, target, cp(gradient));
	}

	/**
	 * A window of each row, {@code x[r, 1..2]}, carries the weight back to the elements it reads,
	 * with zero for the elements it skips, and its input-reduced delta reads the tangent at the
	 * same window; the output-reduced delta pads the weight rather than contracting the Jacobian
	 * of the subset, so neither delta forms a computation larger than the input.
	 */
	@Test(timeout = 60000)
	public void subsetWindow() {
		int width = 2;
		int start = 1;
		PackedCollection input = new PackedCollection(shape(ROWS, ROW_SIZE)).randnFill();
		PackedCollection gradient = new PackedCollection(shape(ROWS, width)).randnFill();
		PackedCollection tangent = new PackedCollection(shape(ROWS, ROW_SIZE)).randnFill();
		double[] g = gradient.toArray();
		double[] t = tangent.toArray();

		double[] out = new double[ROWS * ROW_SIZE];
		double[] in = new double[ROWS * width];
		for (int r = 0; r < ROWS; r++) {
			for (int j = 0; j < width; j++) {
				out[r * ROW_SIZE + start + j] = g[r * width + j];
				in[r * width + j] = t[r * ROW_SIZE + start + j];
			}
		}

		CollectionProducer target = cp(input);
		CollectionProducer window = target.subset(shape(ROWS, width), 0, start);
		assertMatches("out", out, evaluate(window.delta(target, ReduceAxis.OUT, cp(gradient))));
		assertMatches("jacobian", out, evaluate(jacobianGradient(window, target, cp(gradient))));
		assertMatches("in", in, evaluate(window.delta(target, ReduceAxis.IN, cp(tangent))));

		long bound = target.getShape().getTotalSizeLong();
		long outLargest = largestComputation(window.delta(target, ReduceAxis.OUT, cp(gradient)));
		long inLargest = largestComputation(window.delta(target, ReduceAxis.IN, cp(tangent)));
		Assert.assertTrue("out largest=" + outLargest + " bound=" + bound, outLargest <= bound);
		Assert.assertTrue("in largest=" + inLargest + " bound=" + bound, inLargest <= bound);
	}

	/**
	 * The rotation of each row by half its width, {@code [-x₂, x₁]} (the {@code rotate_half} of
	 * rotary position embedding), concatenates two subsets of the same target. Each half of the
	 * weight is carried back to the half of the row it was read from, negated for the half that
	 * was negated, without the Jacobian of the concatenation or of either subset being formed.
	 */
	@Test(timeout = 60000)
	public void concatenatedHalves() {
		int half = ROW_SIZE / 2;
		PackedCollection input = new PackedCollection(shape(ROWS, ROW_SIZE)).randnFill();
		PackedCollection vector = new PackedCollection(shape(ROWS, ROW_SIZE)).randnFill();
		double[] v = vector.toArray();

		double[] out = new double[v.length];
		double[] in = new double[v.length];
		for (int r = 0; r < ROWS; r++) {
			for (int i = 0; i < half; i++) {
				out[r * ROW_SIZE + i] = v[r * ROW_SIZE + half + i];
				out[r * ROW_SIZE + half + i] = -v[r * ROW_SIZE + i];
				in[r * ROW_SIZE + i] = -v[r * ROW_SIZE + half + i];
				in[r * ROW_SIZE + half + i] = v[r * ROW_SIZE + i];
			}
		}

		CollectionProducer target = cp(input);
		CollectionProducer first = target.subset(shape(ROWS, half), 0, 0);
		CollectionProducer second = target.subset(shape(ROWS, half), 0, half);
		CollectionProducer rotated = concat(1, second.minus(), first);
		assertMatches("out", out, evaluate(rotated.delta(target, ReduceAxis.OUT, cp(vector))));
		assertMatches("jacobian", out, evaluate(jacobianGradient(rotated, target, cp(vector))));
		assertMatches("in", in, evaluate(rotated.delta(target, ReduceAxis.IN, cp(vector))));
		assertReduced(rotated, target, cp(vector));
	}

	/**
	 * Asserts that an element-wise function of the target has, on every axis, the derivative
	 * computed on the host, and that its reduced deltas form no computation larger than the
	 * function.
	 *
	 * @param function   the element-wise function, applied to the target
	 * @param input      the values of the target
	 * @param derivative the derivative of the function at a value, computed on the host
	 */
	private void assertElementwise(UnaryOperator<CollectionProducer> function, PackedCollection input,
								   DoubleUnaryOperator derivative) {
		PackedCollection vector = new PackedCollection(input.getShape()).randnFill();
		double[] x = input.toArray();
		double[] v = vector.toArray();

		double[] expected = new double[x.length];
		for (int i = 0; i < x.length; i++) {
			expected[i] = v[i] * derivative.applyAsDouble(x[i]);
		}

		CollectionProducer target = cp(input);
		CollectionProducer f = function.apply(target);
		assertAllAxes(f, target, cp(vector), expected);
		assertReduced(f, target, cp(vector));
	}

	/**
	 * Asserts that neither reduced delta of a function holds a computation larger than the
	 * function itself, which a delta that formed a Jacobian would.
	 *
	 * @param function the function to differentiate
	 * @param target   the producer to differentiate with respect to
	 * @param vector   the upstream gradient, also used as the tangent
	 */
	private void assertReduced(CollectionProducer function, CollectionProducer target,
							   Producer<PackedCollection> vector) {
		long bound = Math.max(function.getShape().getTotalSizeLong(), target.getShape().getTotalSizeLong());
		long out = largestComputation(function.delta(target, ReduceAxis.OUT, vector));
		long in = largestComputation(function.delta(target, ReduceAxis.IN, vector));
		Assert.assertTrue("out largest=" + out + " bound=" + bound, out <= bound);
		Assert.assertTrue("in largest=" + in + " bound=" + bound, in <= bound);
	}

	/**
	 * Returns {@link #GROUPS} groups of {@link #GROUP_SIZE} normally distributed values,
	 * whose maxima are distinct with probability one.
	 *
	 * @return the input values
	 */
	private PackedCollection groups() {
		return new PackedCollection(shape(GROUPS, GROUP_SIZE)).randnFill();
	}

	/**
	 * Returns the position of the maximum within each group of values.
	 *
	 * @param values {@link #GROUPS} groups of {@link #GROUP_SIZE} values
	 * @return the position of each group's maximum
	 */
	private static int[] maxPositions(double[] values) {
		int[] argmax = new int[GROUPS];
		for (int r = 0; r < GROUPS; r++) {
			for (int i = 1; i < GROUP_SIZE; i++) {
				if (values[r * GROUP_SIZE + i] > values[r * GROUP_SIZE + argmax[r]]) argmax[r] = i;
			}
		}

		return argmax;
	}

	/**
	 * Returns the position of the minimum within each group of values.
	 *
	 * @param values {@link #GROUPS} groups of {@link #GROUP_SIZE} values
	 * @return the position of each group's minimum
	 */
	private static int[] minPositions(double[] values) {
		int[] argmin = new int[GROUPS];
		for (int r = 0; r < GROUPS; r++) {
			for (int i = 1; i < GROUP_SIZE; i++) {
				if (values[r * GROUP_SIZE + i] < values[r * GROUP_SIZE + argmin[r]]) argmin[r] = i;
			}
		}

		return argmin;
	}

	/**
	 * Computes, on the host, the minimum of the values with one element perturbed, used to form
	 * the central difference the selection-based derivative is checked against.
	 *
	 * @param values the unperturbed values
	 * @param index  the position of the element to perturb
	 * @param delta  the amount to add to the element at {@code index}
	 * @return the minimum of the perturbed values
	 */
	private static double hostMin(double[] values, int index, double delta) {
		double min = Double.POSITIVE_INFINITY;
		for (int i = 0; i < values.length; i++) {
			double v = values[i] + (i == index ? delta : 0.0);
			if (v < min) min = v;
		}

		return min;
	}

	/**
	 * Optimizes and evaluates a producer.
	 *
	 * @param producer the producer to evaluate
	 * @return the result
	 */
	private PackedCollection evaluate(Producer<PackedCollection> producer) {
		return Process.optimized(producer).get().evaluate();
	}

	/**
	 * Asserts that a result has the expected values.
	 *
	 * @param name     the name of the result, for failure messages
	 * @param expected the expected values
	 * @param actual   the result
	 */
	private void assertMatches(String name, double[] expected, PackedCollection actual) {
		Assert.assertEquals(name + " size", expected.length, actual.getShape().getTotalSize());
		double[] values = actual.toArray(0, expected.length);
		for (int i = 0; i < expected.length; i++) {
			Assert.assertEquals(name + " [" + i + "] of " + Arrays.toString(values),
					expected[i], values[i], 1e-5);
		}

		actual.destroy();
	}
}
