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
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;
import java.util.function.Function;

/**
 * Verifies that products and integer sums put their operands in one canonical order
 * ({@link NAryExpression#operandOrder()}), so that the same operands generate the same code,
 * and so the same rounding, whatever order they were written in. A floating-point sum keeps
 * the order its terms were written in instead (see {@code SumAdditionOrderTests}).
 */
public class OperandOrderTests extends TestSuiteBase implements ExpressionFeatures {
	/** Language operations used to render expressions to source. */
	private static final LanguageOperations lang = new LanguageOperationsStub();

	/** The orders in which three operands can be written. */
	private static final int[][] PERMUTATIONS = {
			{0, 1, 2}, {0, 2, 1}, {1, 0, 2}, {1, 2, 0}, {2, 0, 1}, {2, 1, 0}
	};

	/** Three floating-point operands of the same depth and size. */
	private List<Expression<?>> operands() {
		return operands(Double.class);
	}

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

	/** A floating-point product renders the same for every order of its operands. */
	@Test(timeout = 30000)
	public void productIsIndependentOfWrittenOrder() {
		assertOrderIndependent("product", Product::of);
	}

	/** An integer sum renders the same for every order of its terms. */
	@Test(timeout = 30000)
	public void integerSumIsIndependentOfWrittenOrder() {
		assertOrderIndependent("sum", Integer.class, Sum::of);
	}

	/**
	 * A product with a constant keeps the constant last, and the other operands in the same
	 * order as the product without it.
	 */
	@Test(timeout = 30000)
	public void constantFactorStaysLast() {
		List<Expression<?>> x = operands();
		Expression<?> scaled = Product.of(e(3.0), x.get(2), x.get(0), x.get(1));
		List<Expression<?>> children = scaled.getChildren();
		Assert.assertEquals(4, children.size());
		Assert.assertEquals(3.0, children.get(3).doubleValue().getAsDouble(), 0.0);
		Assert.assertEquals(Product.of(x.get(0), x.get(1), x.get(2)).getExpression(lang),
				Product.of(children.get(0), children.get(1), children.get(2)).getExpression(lang));
	}

	/**
	 * Operands of different depth are still ordered deepest first, as before the order was
	 * made total.
	 */
	@Test(timeout = 30000)
	public void deeperOperandsComeFirst() {
		List<Expression<?>> x = operands();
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
	 * Three shifted views of one input multiplied in different written orders compute
	 * identical values on the device: with the operands in one canonical order the two kernels
	 * are the same program, so they round the same way.
	 */
	@Test(timeout = 60000)
	public void kernelProductIsIndependentOfWrittenOrder() {
		assertKernelOrderIndependent(v -> v[0].multiply(v[1]).multiply(v[2]),
				v -> v[2].multiply(v[0]).multiply(v[1]));
	}

	/**
	 * Asserts that combining the operands in every written order produces equal expressions
	 * with identical generated code.
	 *
	 * @param name    the operation, for messages
	 * @param combine creates the expression from operands in a written order
	 */
	private void assertOrderIndependent(String name, Function<Expression<?>[], Expression<?>> combine) {
		assertOrderIndependent(name, Double.class, combine);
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

	/**
	 * Asserts that two combinations of three shifted views of one random input, which differ
	 * only in the written order of the views, produce bitwise identical values.
	 *
	 * @param first  combines the views in one order
	 * @param second combines the same views in another order
	 */
	private void assertKernelOrderIndependent(Function<CollectionProducer[], CollectionProducer> first,
											  Function<CollectionProducer[], CollectionProducer> second) {
		int size = 4096;
		PackedCollection input = new PackedCollection(size + 3).randFill();

		CollectionProducer[] views = new CollectionProducer[3];
		for (int k = 0; k < 3; k++) {
			views[k] = subset(shape(size), cp(input), k + 1);
		}

		double[] a = first.apply(views).evaluate().toArray(0, size);
		double[] b = second.apply(views).evaluate().toArray(0, size);

		for (int i = 0; i < size; i++) {
			Assert.assertEquals("element " + i, a[i], b[i], 0.0);
		}
	}
}
