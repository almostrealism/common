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
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.uml.Signature;
import org.almostrealism.calculus.ReduceAxis;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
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
public class GreaterThanProgramTests extends TestSuiteBase implements CompilationMeasurementFeatures,
		ComparisonSelectionTestFeatures, BackendTestFeatures {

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
	 * The CPU is required, because a backend that compiles with fast math, such as Metal, does not
	 * guarantee comparisons of non-finite values.
	 */
	@Test(timeout = 60000)
	public void tiesAndNonFiniteOperands() {
		PackedCollection a = pack(1.0, 2.0, 3.0, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.NaN, 2.0);
		PackedCollection b = pack(2.0, 2.0, 2.0, 1e30, -1e30, 0.0, Double.NaN);

		double[] strict = { -1.0, -1.0, 1.0, 1.0, -1.0, -1.0, -1.0 };
		double[] inclusive = { -1.0, 1.0, 1.0, 1.0, -1.0, -1.0, -1.0 };

		Assert.assertArrayEquals(strict, evaluate(
				greaterThanConditional(cp(a), cp(b), c(1.0), c(-1.0)), ComputeRequirement.CPU).toArray(), 0.0);
		Assert.assertArrayEquals(strict, evaluate(
				expressionSelection(cp(a), cp(b), c(1.0), c(-1.0), false), ComputeRequirement.CPU).toArray(), 0.0);
		Assert.assertArrayEquals(inclusive, evaluate(
				greaterThanConditional(cp(a), cp(b), c(1.0), c(-1.0), true), ComputeRequirement.CPU).toArray(), 0.0);
		Assert.assertArrayEquals(inclusive, evaluate(
				expressionSelection(cp(a), cp(b), c(1.0), c(-1.0), true), ComputeRequirement.CPU).toArray(), 0.0);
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
	 * threshold, by generated source size and by the time of a run. Both give the same output, and
	 * the comparison, which is the chosen program, generates no more source than the expression.
	 * The time is logged only, because it varies from run to run.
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
		Assert.assertTrue(chosen.getSourceChars() <= expression.getSourceChars());
	}
}
