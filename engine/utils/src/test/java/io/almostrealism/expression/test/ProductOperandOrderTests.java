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
import io.almostrealism.expression.Product;
import io.almostrealism.expression.StaticReference;
import io.almostrealism.expression.Sum;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;

/**
 * Verifies the order in which {@link Product} combines its factors: floating-point factors
 * keep the order they were written in, whatever their depth, while integer factors are put
 * in depth order, and a floating-point product flattens a nested product only where the
 * nested one shares its arithmetic, at the position it occupied.
 */
public class ProductOperandOrderTests extends TestSuiteBase implements ExpressionFeatures {

	/**
	 * Returns a fresh floating-point reference leaf.
	 *
	 * @param name the name of the referenced value
	 * @return a new reference expression
	 */
	private Expression<Double> fp(String name) {
		return new StaticReference<>(Double.class, name);
	}

	/**
	 * Returns a fresh integer reference leaf.
	 *
	 * @param name the name of the referenced value
	 * @return a new reference expression
	 */
	private Expression<Integer> integer(String name) {
		return new StaticReference<>(Integer.class, name);
	}

	/**
	 * Returns the product of the given factors, which must not simplify to anything other
	 * than a {@link Product}.
	 *
	 * @param factors the factors
	 * @return the product
	 */
	private Product<?> product(Expression<?>... factors) {
		Expression<?> result = Product.of(factors);
		Assert.assertTrue("expected a product but got " + result, result instanceof Product);
		return (Product<?>) result;
	}

	/**
	 * A shallow floating-point factor written before a deeper one stays first, although depth
	 * order would put the deeper factor first.
	 */
	@Test(timeout = 30000)
	public void floatingPointFactorsKeepWrittenOrder() {
		Expression<Double> shallow = fp("a");
		Expression<?> deep = Sum.of(fp("b"), fp("c"));
		Assert.assertTrue(deep.treeDepth() > shallow.treeDepth());

		Product<?> p = product(shallow, deep);
		Assert.assertTrue(p.isFP());
		Assert.assertEquals(List.of(shallow, deep), p.getChildren());

		Product<?> reversed = product(deep, shallow);
		Assert.assertEquals(List.of(deep, shallow), reversed.getChildren());
	}

	/**
	 * Three floating-point factors of increasing depth keep their written order, so two
	 * products over the same factors written in different orders are different expressions.
	 */
	@Test(timeout = 30000)
	public void floatingPointProductsOfPermutedFactorsDiffer() {
		Expression<Double> a = fp("a");
		Expression<?> b = Sum.of(fp("b"), fp("c"));
		Expression<?> c = Sum.of(Sum.of(fp("d"), fp("e")), Product.of(fp("f"), fp("g")));

		Product<?> abc = product(a, b, c);
		Product<?> cba = product(c, b, a);
		Assert.assertEquals(List.of(a, b, c), abc.getChildren());
		Assert.assertEquals(List.of(c, b, a), cba.getChildren());
		Assert.assertNotEquals(abc, cba);
	}

	/**
	 * Integer factors are put in depth order, the deepest first, whichever order they are
	 * written in, so products over the same factors have one form.
	 */
	@Test(timeout = 30000)
	public void integerFactorsAreSortedByDepth() {
		Expression<Integer> shallow = integer("i");
		Expression<?> deep = Sum.of(integer("j"), integer("k"));

		Product<?> p = product(shallow, deep);
		Assert.assertFalse(p.isFP());
		Assert.assertEquals(List.of(deep, shallow), p.getChildren());
		Assert.assertEquals(p, product(deep, shallow));
	}

	/**
	 * A floating-point factor that is itself a floating-point product is merged in place: its
	 * factors take the position it occupied rather than moving to the front.
	 */
	@Test(timeout = 30000)
	public void floatingPointNestedProductMergesInPlace() {
		Expression<Double> a = fp("a");
		Expression<Double> b = fp("b");
		Expression<Double> c = fp("c");
		Expression<Double> d = fp("d");

		Product<?> p = product(a, Product.of(b, c), d);
		Assert.assertEquals(List.of(a, b, c, d), p.getChildren());
		Assert.assertEquals(List.of(a, b, c, d), p.flatten());
	}

	/**
	 * Flattening a floating-point product keeps a nested integer product as one factor at its
	 * position, since that product is evaluated, and wraps, in integer arithmetic before it
	 * joins the floating-point factors. The integer path would instead list its factors first.
	 */
	@Test(timeout = 30000)
	public void floatingPointFlattenKeepsIntegerProductWhole() {
		Expression<Double> a = fp("a");
		Expression<?> indices = Product.of(integer("i"), integer("j"));
		Assert.assertTrue(indices instanceof Product);
		Assert.assertFalse(indices.isFP());

		Expression<Double> b = fp("b");
		Product<?> p = product(a, indices, b);
		Assert.assertTrue(p.isFP());
		Assert.assertEquals(List.of(a, indices, b), p.getChildren());
		Assert.assertEquals(List.of(a, indices, b), p.flatten());
	}

	/**
	 * Flattening an integer product lists the factors of its nested integer products first,
	 * followed by its other factors.
	 */
	@Test(timeout = 30000)
	public void integerFlattenHoistsNestedFactors() {
		Expression<Integer> i = integer("i");
		Expression<Integer> j = integer("j");
		Expression<Integer> k = integer("k");

		Product<?> p = product(i, Product.of(j, k));
		Assert.assertEquals(3, p.flatten().size());
		Assert.assertTrue(p.flatten().containsAll(List.of(i, j, k)));
	}
}
