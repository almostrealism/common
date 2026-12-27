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
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.NAryExpression;
import io.almostrealism.expression.Product;
import io.almostrealism.expression.StaticReference;
import io.almostrealism.expression.Sum;
import io.almostrealism.lang.LanguageOperations;
import io.almostrealism.lang.LanguageOperationsStub;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;
import java.util.function.Function;

/**
 * Verifies that integer products and integer sums put their operands in one canonical order
 * ({@link NAryExpression#operandOrder()}), so that the same operands generate the same code
 * whatever order they were written in. Floating-point products and sums keep the order their
 * operands were written in instead (see {@code ProductOperandOrderTests} and
 * {@code SumAdditionOrderTests}).
 */
public class OperandOrderTests extends TestSuiteBase implements ExpressionFeatures {
	/** Language operations used to render expressions to source. */
	private static final LanguageOperations lang = new LanguageOperationsStub();

	/** The orders in which three operands can be written. */
	private static final int[][] PERMUTATIONS = {
			{0, 1, 2}, {0, 2, 1}, {1, 0, 2}, {1, 2, 0}, {2, 0, 1}, {2, 1, 0}
	};

	/**
	 * Returns three operands of the given type, of the same depth and size.
	 *
	 * @param type the type of the operands
	 * @param <T>  the type of the operands
	 * @return the operands
	 */
	private <T> List<Expression<?>> operands(Class<T> type) {
		return List.of(new StaticReference<>(type, "a"),
				new StaticReference<>(type, "b"),
				new StaticReference<>(type, "c"));
	}

	/** An integer product renders the same for every order of its operands. */
	@Test(timeout = 30000)
	public void integerProductIsIndependentOfWrittenOrder() {
		assertOrderIndependent("product", Integer.class, Product::of);
	}

	/** An integer sum renders the same for every order of its terms. */
	@Test(timeout = 30000)
	public void integerSumIsIndependentOfWrittenOrder() {
		assertOrderIndependent("sum", Integer.class, Sum::of);
	}

	/**
	 * An integer product with a constant keeps the constant last, and the other operands in the
	 * same order as the product without it.
	 */
	@Test(timeout = 30000)
	public void constantFactorStaysLast() {
		List<Expression<?>> x = operands(Integer.class);
		Expression<?> scaled = Product.of(e(3), x.get(2), x.get(0), x.get(1));
		List<Expression<?>> children = scaled.getChildren();
		Assert.assertEquals(4, children.size());
		Assert.assertEquals(3L, children.get(3).longValue().getAsLong());
		Assert.assertEquals(Product.of(x.get(0), x.get(1), x.get(2)).getExpression(lang),
				Product.of(children.get(0), children.get(1), children.get(2)).getExpression(lang));
	}

	/**
	 * Integer operands of different depth are still ordered deepest first, as before the order
	 * was made total.
	 */
	@Test(timeout = 30000)
	public void deeperOperandsComeFirst() {
		List<Expression<?>> x = operands(Integer.class);
		Expression<?> deep = Sum.of(x.get(0), x.get(1));
		Expression<?> product = Product.of(x.get(2), deep);
		Assert.assertSame(deep, product.getChildren().get(0));
	}

	/**
	 * When an index is referenced both with and without its limit, the indices of the
	 * expression report the limit whichever operand comes first.
	 */
	@Test(timeout = 30000)
	public void indexLimitIsIndependentOfOperandOrder() {
		int n = 40;
		Expression<?> limited = kernel().withLimit(n * n).multiply(n);
		Expression<?> unlimited = kernel().imod(n);

		for (Expression<?> e : List.of(limited.add(unlimited), unlimited.add(limited),
				Sum.of(unlimited, limited), Sum.of(limited, unlimited))) {
			Assert.assertEquals(1, e.getIndices().size());
			Assert.assertEquals((long) n * n, e.getIndices().iterator().next().getLimit().getAsLong());
		}
	}

	/**
	 * Asserts that combining operands of the given type in every written order produces equal
	 * expressions with identical generated code.
	 *
	 * @param name    the operation, for messages
	 * @param type    the type of the operands
	 * @param combine creates the expression from operands in a written order
	 */
	private void assertOrderIndependent(String name, Class<?> type,
										Function<Expression<?>[], Expression<?>> combine) {
		List<Expression<?>> x = operands(type);
		Expression<?> reference = null;

		for (int[] order : PERMUTATIONS) {
			Expression<?> result = combine.apply(new Expression[] { x.get(order[0]), x.get(order[1]), x.get(order[2]) });
			Assert.assertEquals(name + " width", 3, result.getChildren().size());

			if (reference == null) {
				reference = result;
			} else {
				Assert.assertEquals(name + " code", reference.getExpression(lang), result.getExpression(lang));
				Assert.assertEquals(name + " equality", reference, result);
			}
		}
	}
}
