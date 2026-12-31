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

package io.almostrealism.expression.test;

import io.almostrealism.code.ExpressionFeatures;
import io.almostrealism.expression.ArithmeticGenerator;
import io.almostrealism.expression.DoubleConstant;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.IntegerConstant;
import io.almostrealism.sequence.DefaultIndex;
import io.almostrealism.sequence.IndexValues;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Verifies that dividing an {@link ArithmeticGenerator}, {@code ((i % mod) / granularity) * scale},
 * keeps the value of the division: an integer divisor may coarsen the generator, but a
 * floating-point divisor, even one with an integer value such as {@code 2.0}, divides exactly.
 */
public class ArithmeticGeneratorDivisionTest extends TestSuiteBase implements ExpressionFeatures {

	/** The number of index positions checked. */
	private static final int LENGTH = 48;

	/**
	 * A generator divided by a floating-point constant with an integer value is a floating-point
	 * quotient equal to the exact division at every position, for every scale and granularity.
	 */
	@Test(timeout = 10000)
	public void floatingPointDivisorDividesExactly() {
		DefaultIndex index = new DefaultIndex("i", LENGTH);

		for (long scale : new long[] { 1, 2, 3 }) {
			for (long granularity : new long[] { 1, 2, 3 }) {
				Expression<? extends Number> generator = ArithmeticGenerator.create(index, scale, granularity, 12);

				for (double divisor : new double[] { 2.0, 4.0, 5.0 }) {
					Expression<?> quotient = generator.divide(new DoubleConstant(divisor));
					String context = "((i % 12) / " + granularity + ") * " + scale + " / " + divisor;
					Assert.assertTrue(context + " is floating-point", quotient.isFP());

					for (int i = 0; i < LENGTH; i++) {
						double expected = ((i % 12) / granularity) * scale / divisor;
						Assert.assertEquals(context + " at " + i, expected,
								quotient.value(new IndexValues().put(index, i)).doubleValue(), 0.0);
					}
				}
			}
		}
	}

	/**
	 * A generator divided by an integer constant still divides as an integer, coarsening the
	 * generator to the truncated quotient at every position.
	 */
	@Test(timeout = 10000)
	public void integerDivisorTruncates() {
		DefaultIndex index = new DefaultIndex("i", LENGTH);

		for (long granularity : new long[] { 1, 2, 3 }) {
			Expression<? extends Number> generator = ArithmeticGenerator.create(index, 1, granularity, 12);
			Expression<?> quotient = generator.divide(new IntegerConstant(2));
			Assert.assertFalse(quotient.isFP());

			for (int i = 0; i < LENGTH; i++) {
				long expected = ((i % 12) / granularity) / 2;
				Assert.assertEquals("granularity " + granularity + " at " + i, expected,
						quotient.value(new IndexValues().put(index, i)).longValue());
			}
		}
	}

	/**
	 * A generator with a granularity above one divided by a non-constant divisor keeps its
	 * granularity: the quotient is {@code ((i % mod) / granularity) / x}, not
	 * {@code (i % mod) / x}.
	 */
	@Test(timeout = 10000)
	public void nonConstantDivisorKeepsGranularity() {
		DefaultIndex index = new DefaultIndex("i", LENGTH);
		DefaultIndex divisor = new DefaultIndex("d", 8);
		Expression<? extends Number> generator = ArithmeticGenerator.create(index, 1, 3, 12);
		Expression<?> quotient = generator.divide(divisor);

		for (int i = 0; i < LENGTH; i++) {
			for (int d = 1; d < 8; d++) {
				long expected = ((i % 12) / 3) / d;
				Assert.assertEquals("i = " + i + ", d = " + d, expected,
						quotient.value(new IndexValues().put(index, i).put(divisor, d)).longValue());
			}
		}
	}
}
