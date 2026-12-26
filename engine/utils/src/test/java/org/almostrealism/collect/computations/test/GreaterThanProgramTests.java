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

import io.almostrealism.collect.ComparisonExpression;
import io.almostrealism.relation.Producer;
import io.almostrealism.uml.Signature;
import org.almostrealism.calculus.ReduceAxis;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.DefaultTraversableExpressionComputation;
import org.almostrealism.collect.computations.GreaterThanCollection;
import org.almostrealism.util.CompilationMeasurement;
import org.almostrealism.util.CompilationMeasurementFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Pins the one computation of the greater-than selection: {@code greaterThan(a, b, t, f)} and
 * {@code greaterThanConditional(a, b, t, f)}, strict or inclusive, both build a
 * {@link GreaterThanCollection}. The expression computation over a {@link ComparisonExpression}
 * that {@code greaterThanConditional} used to build is constructed directly here as the reference
 * the chosen program is compared with, for values, ties, non-finite operands and gradients.
 */
public class GreaterThanProgramTests extends TestSuiteBase implements CompilationMeasurementFeatures {

	/**
	 * Builds the expression selection {@code a > b ? t : f} (or {@code a >= b}) that
	 * {@code greaterThanConditional} used to be.
	 *
	 * @param a            the left operand
	 * @param b            the right operand
	 * @param t            the value where the condition holds
	 * @param f            the value elsewhere
	 * @param includeEqual whether equal operands meet the condition
	 * @return the expression computation
	 */
	private CollectionProducer expressionSelection(Producer<PackedCollection> a, Producer<PackedCollection> b,
												   Producer<PackedCollection> t, Producer<PackedCollection> f,
												   boolean includeEqual) {
		return compute((shape, args) -> (Producer<PackedCollection>)
						new DefaultTraversableExpressionComputation("greaterThan", shape,
								e -> new ComparisonExpression("greaterThan", shape,
										(l, r) -> greater(l, r, includeEqual),
										e[1], e[2], e[3], e[4]),
								args.toArray(Producer[]::new)),
				null, a, b, t, f);
	}

	/** Both names build the same comparison computation with one signature, strict or inclusive. */
	@Test(timeout = 60000)
	public void bothEntryPointsBuildOneProgram() {
		PackedCollection a = pack(1.0, 2.0, 3.0, 4.0);
		PackedCollection b = pack(2.0, 2.0, 2.0, 2.0);

		for (boolean includeEqual : new boolean[] { false, true }) {
			CollectionProducer selection = greaterThan(cp(a), cp(b), c(1.0), c(-1.0), includeEqual);
			CollectionProducer conditional = greaterThanConditional(cp(a), cp(b), c(1.0), c(-1.0), includeEqual);

			Assert.assertEquals(GreaterThanCollection.class, selection.getClass());
			Assert.assertEquals(selection.getClass(), conditional.getClass());
			Assert.assertNotNull(Signature.of(selection));
			Assert.assertEquals(Signature.of(selection), Signature.of(conditional));
		}

		Assert.assertEquals(Signature.of(greaterThan(cp(a), cp(b), c(1.0), c(-1.0))),
				Signature.of(greaterThanConditional(cp(a), cp(b), c(1.0), c(-1.0))));
	}

	/**
	 * Both programs select the same values: equal operands select the false value for the strict
	 * comparison and the true value for the inclusive one, an infinity compares as a number, and
	 * a {@code NaN} operand never meets the condition, so it selects the false value.
	 */
	@Test(timeout = 60000)
	public void tiesAndNonFiniteOperands() {
		PackedCollection a = pack(1.0, 2.0, 3.0, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.NaN, 2.0);
		PackedCollection b = pack(2.0, 2.0, 2.0, 1e30, -1e30, 0.0, Double.NaN);

		double[] strict = { -1.0, -1.0, 1.0, 1.0, -1.0, -1.0, -1.0 };
		double[] inclusive = { -1.0, 1.0, 1.0, 1.0, -1.0, -1.0, -1.0 };

		Assert.assertArrayEquals(strict,
				greaterThanConditional(cp(a), cp(b), c(1.0), c(-1.0)).evaluate().toArray(), 0.0);
		Assert.assertArrayEquals(strict,
				expressionSelection(cp(a), cp(b), c(1.0), c(-1.0), false).evaluate().toArray(), 0.0);
		Assert.assertArrayEquals(inclusive,
				greaterThanConditional(cp(a), cp(b), c(1.0), c(-1.0), true).evaluate().toArray(), 0.0);
		Assert.assertArrayEquals(inclusive,
				expressionSelection(cp(a), cp(b), c(1.0), c(-1.0), true).evaluate().toArray(), 0.0);
	}

	/**
	 * The output-reduced delta of {@code x > 1 ? 2x : 0} passes {@code 2g} where the condition
	 * holds and nothing elsewhere, for the chosen program and the expression selection alike: the
	 * gradient flows through the selected branch only, never through the compared operands.
	 */
	@Test(timeout = 60000)
	public void zeroBranchGradientsAgree() {
		PackedCollection values = pack(0.2, 0.7, 1.5, 2.5);
		PackedCollection threshold = pack(1.0, 1.0, 1.0, 1.0);
		PackedCollection gradient = pack(0.5, -1.0, 2.0, 1.5);
		CollectionProducer x = cp(values);

		double[] chosen = greaterThanConditional(x, cp(threshold), x.multiply(2.0), c(0.0))
				.delta(x, ReduceAxis.OUT, cp(gradient)).evaluate().toArray();
		double[] expression = expressionSelection(x, cp(threshold), x.multiply(2.0), c(0.0), false)
				.delta(x, ReduceAxis.OUT, cp(gradient)).evaluate().toArray();

		double[] expected = { 0.0, 0.0, 4.0, 3.0 };
		Assert.assertArrayEquals(expected, chosen, 1e-6);
		Assert.assertArrayEquals(expected, expression, 1e-6);
	}

	/**
	 * The full Jacobian of {@code x > 0 ? x : 0} is the step function on its diagonal for both
	 * programs; the expression selection reaches it through the delta of a masked expression.
	 */
	@Test(timeout = 60000)
	public void stepJacobiansAgree() {
		PackedCollection values = pack(-1.5, -0.5, 0.7, 2.5);
		PackedCollection threshold = pack(0.0, 0.0, 0.0, 0.0);
		CollectionProducer x = cp(values);

		double[] chosen = greaterThanConditional(x, cp(threshold), x, c(0.0)).delta(x).evaluate().toArray();
		double[] expression = expressionSelection(x, cp(threshold), x, c(0.0), false).delta(x).evaluate().toArray();

		double[] expected = new double[16];
		expected[2 * 4 + 2] = 1.0;
		expected[3 * 4 + 3] = 1.0;
		Assert.assertArrayEquals(expected, chosen, 1e-6);
		Assert.assertArrayEquals(expected, expression, 1e-6);
	}

	/**
	 * Compares the kernels of the two programs on a fixed case, a clipping of 4096 values at a
	 * threshold, by generated source size and by the time of a run. Both give the same output.
	 */
	@Test(timeout = 120000)
	public void programsCompared() {
		PackedCollection values = integers(0, 4096).mod(31.0).subtract(15.0).evaluate();
		PackedCollection threshold = new PackedCollection(4096).fill(0.5);

		CompilationMeasurement chosen = measureProgram("greaterThan/comparison",
				greaterThanConditional(cp(values), cp(threshold), cp(values), cp(threshold)), 50);
		CompilationMeasurement expression = measureProgram("greaterThan/expression",
				expressionSelection(cp(values), cp(threshold), cp(values), cp(threshold), false), 50);

		Assert.assertArrayEquals(expression.getOutput().toArray(), chosen.getOutput().toArray(), 0.0);
	}
}
