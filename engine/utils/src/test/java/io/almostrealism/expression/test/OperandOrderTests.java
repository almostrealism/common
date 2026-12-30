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
import io.almostrealism.expression.BooleanConstant;
import io.almostrealism.expression.DoubleConstant;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.IntegerConstant;
import io.almostrealism.expression.NAryExpression;
import io.almostrealism.expression.Product;
import io.almostrealism.expression.StaticReference;
import io.almostrealism.expression.Sum;
import io.almostrealism.lang.LanguageOperations;
import io.almostrealism.lang.LanguageOperationsStub;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.sequence.DefaultIndex;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Comparator;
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
	 * Two operands of the same depth and size keep their order whatever the values of the
	 * constants inside them, so the index operands of consecutive terms of a progression,
	 * {@code (k + c) * 3} and {@code (j % 7) * 5}, are listed the same way for every {@code c}.
	 */
	@Test(timeout = 30000)
	public void orderIgnoresConstantValues() {
		DefaultIndex k = new DefaultIndex("k", 1000);
		DefaultIndex j = new DefaultIndex("j", 100);
		Expression<?> other = j.imod(7).multiply(5);
		Comparator<Expression<?>> order = NAryExpression.operandOrder();

		Expression<?> first = Sum.of(k.add(1).multiply(3), other);
		Assert.assertEquals(2, first.getChildren().size());
		boolean progressionFirst = !first.getChildren().get(0).equals(other);

		for (int c = 2; c < 200; c++) {
			Expression<?> shifted = k.add(c).multiply(3);
			Assert.assertEquals(shifted.treeDepth(), other.treeDepth());
			Assert.assertEquals(shifted.countNodes(), other.countNodes());
			Assert.assertEquals("offset " + c, progressionFirst, order.compare(shifted, other) < 0);

			Expression<?> sum = Sum.of(other, shifted);
			Assert.assertEquals("offset " + c, progressionFirst ? shifted : other, sum.getChildren().get(0));
		}
	}

	/**
	 * Operands over different indices are different shapes, so {@code (k + c) * 3} keeps its
	 * place against {@code (j + 5) * 3} for every {@code c}, including the values of {@code c}
	 * on either side of {@code 5}, and the order is the same from either side.
	 */
	@Test(timeout = 30000)
	public void orderSeparatesIndicesBeforeConstants() {
		DefaultIndex k = new DefaultIndex("k", 1000);
		DefaultIndex j = new DefaultIndex("j", 1000);
		Expression<?> other = j.add(5).multiply(3);
		Comparator<Expression<?>> order = NAryExpression.operandOrder();

		Assert.assertNotEquals(0, k.add(5).multiply(3).compareShape(other));
		boolean progressionFirst = order.compare(k.add(1).multiply(3), other) < 0;

		for (int c = 2; c < 20; c++) {
			Expression<?> shifted = k.add(c).multiply(3);
			Assert.assertEquals("offset " + c, progressionFirst, order.compare(shifted, other) < 0);
			Assert.assertEquals("offset " + c, -Integer.signum(order.compare(shifted, other)),
					Integer.signum(order.compare(other, shifted)));
		}
	}

	/**
	 * Reads of different arrays are different shapes, so {@code a[k + c]} keeps its place against
	 * {@code b[k + 5]} for every {@code c}, on either side of {@code 5}, while two reads of one
	 * array at different offsets share a shape and are ordered by the offset.
	 */
	@Test(timeout = 30000)
	public void orderSeparatesArraysBeforeConstants() {
		DefaultIndex k = new DefaultIndex("k", 1000);
		ArrayVariable<Double> a = new ArrayVariable<>(Double.class, "a", new IntegerConstant(10000));
		ArrayVariable<Double> b = new ArrayVariable<>(Double.class, "b", new IntegerConstant(10000));
		Expression<?> other = b.reference(k.add(5));
		Comparator<Expression<?>> order = NAryExpression.operandOrder();

		Assert.assertNotEquals(0, a.reference(k.add(5)).compareShape(other));
		Assert.assertEquals(0, a.reference(k.add(5)).compareShape(a.reference(k.add(6))));
		Assert.assertTrue(a.reference(k.add(5)).compareConstants(a.reference(k.add(6))) < 0);

		boolean progressionFirst = order.compare(a.reference(k.add(1)), other) < 0;

		for (int c = 2; c < 20; c++) {
			Expression<?> shifted = a.reference(k.add(c));
			Assert.assertEquals(shifted.treeDepth(), other.treeDepth());
			Assert.assertEquals(shifted.countNodes(), other.countNodes());
			Assert.assertEquals("offset " + c, progressionFirst, order.compare(shifted, other) < 0);
			Assert.assertEquals("offset " + c, -Integer.signum(order.compare(shifted, other)),
					Integer.signum(order.compare(other, shifted)));
		}
	}

	/**
	 * The numbers the code generator puts into the names it creates come from global counters,
	 * so they must not decide the order: the kernel index and an argument offset
	 * {@code _v<n>Offset}, or a temporary index {@code ci_<n>} and the offset, are listed the
	 * same way whatever {@code n} is, and two compilations of one computation generate the same
	 * source.
	 */
	@Test(timeout = 30000)
	public void orderIgnoresGeneratedNumbering() {
		Expression<?> kernel = kernel();
		boolean kernelFirst = Sum.of(kernel, offset(0)).getChildren().get(0) == kernel;
		DefaultIndex first = new DefaultIndex("ci_0", 8);
		boolean indexFirst = Sum.of(first, offset(0)).getChildren().get(0) == first;

		for (int n = 1; n < 500; n++) {
			Expression<?> offset = offset(n);
			Assert.assertEquals("offset " + n, kernelFirst, Sum.of(offset, kernel).getChildren().get(0) == kernel);
			Assert.assertEquals("offset " + n, kernelFirst, Sum.of(kernel, offset).getChildren().get(0) == kernel);

			DefaultIndex index = new DefaultIndex("ci_" + n, 8);
			Assert.assertEquals("index " + n, indexFirst, Sum.of(offset, index).getChildren().get(0) == index);
			Assert.assertEquals("index " + n, indexFirst, Sum.of(index, offset(3 * n + 7)).getChildren().get(0) == index);
		}
	}

	/**
	 * Returns a reference to the offset of a generated argument, named the way the code generator
	 * names it.
	 *
	 * @param n the number of the argument
	 * @return the offset reference
	 */
	private Expression<?> offset(int n) {
		return new StaticReference<>(Integer.class, "_v" + n + "Offset");
	}

	/**
	 * Expressions that differ only in the values of their constants have the same shape, and are
	 * ordered by those values, compared numerically rather than by their text; expressions of
	 * different structure have different shapes.
	 */
	@Test(timeout = 30000)
	public void shapeIgnoresConstantsWhichOrderNumerically() {
		DefaultIndex k = new DefaultIndex("k", 1000);
		Expression<?> nine = k.add(9).multiply(3);
		Expression<?> ten = k.add(10).multiply(3);
		Expression<?> scaled = k.add(9).multiply(4);

		Assert.assertEquals(0, nine.compareShape(ten));
		Assert.assertEquals(0, nine.compareShape(scaled));
		Assert.assertTrue(nine.compareConstants(ten) < 0);
		Assert.assertTrue(ten.compareConstants(nine) > 0);
		Assert.assertTrue(nine.compareConstants(scaled) < 0);
		Assert.assertEquals(0, nine.compareConstants(k.add(9).multiply(3)));

		Assert.assertNotEquals(0, nine.compareShape(k.imod(9).multiply(3)));
		Assert.assertEquals(-Integer.signum(nine.compareShape(k.imod(9).multiply(3))),
				Integer.signum(k.imod(9).multiply(3).compareShape(nine)));

		Assert.assertTrue(e(-2).compareConstants(e(1)) < 0);
		Assert.assertTrue(new DoubleConstant(0.5).compareConstants(e(1)) < 0);
		Assert.assertEquals(0, new BooleanConstant(true).compareConstants(e(1)));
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
