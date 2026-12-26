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

import java.util.ArrayList;
import java.util.List;

/**
 * Tests the order in which a {@link Sum} adds its terms.
 *
 * <p>Floating-point addition is not associative, so a floating-point sum must keep the terms in
 * the order they were written: through creation, through the like-term pass of a sum wider than
 * {@link Sum#maxCoefficientExtractionWidth}, through {@link Sum#flatten()} of nested sums and
 * through {@link Expression#simplify()}. An integer sum is still put in depth order, so integer
 * sums of the same terms share one form.</p>
 */
public class SumAdditionOrderTests extends TestSuiteBase implements ExpressionFeatures {

	/**
	 * Returns a fresh floating-point reference leaf with the given name.
	 *
	 * @param name the name of the referenced value
	 * @return a new reference expression
	 */
	private Expression<Double> fp(String name) {
		return new StaticReference<>(Double.class, name);
	}

	/**
	 * Returns a fresh integer reference leaf with the given name.
	 *
	 * @param name the name of the referenced value
	 * @return a new reference expression
	 */
	private Expression<Integer> integer(String name) {
		return new StaticReference<>(Integer.class, name);
	}

	/**
	 * Returns the names of the given leaves, or the rendered form of any term that is not
	 * a {@link StaticReference}, in order.
	 *
	 * @param terms the terms
	 * @return their names
	 */
	private List<String> names(List<? extends Expression<?>> terms) {
		List<String> names = new ArrayList<>();
		terms.forEach(t -> names.add(t.getExpression(Expression.defaultLanguage())));
		return names;
	}

	/**
	 * A floating-point sum keeps a shallow term ahead of a deeper one, where an integer
	 * sum of the same shape puts the deeper term first.
	 */
	@Test(timeout = 30000)
	public void floatingPointSumKeepsWrittenOrder() {
		Expression<?> fpSum = Sum.of(fp("a"), Product.of(fp("b"), fp("c")));
		Assert.assertTrue(fpSum instanceof Sum);
		Assert.assertEquals("a", fpSum.getChildren().get(0).getExpression(Expression.defaultLanguage()));
		Assert.assertTrue(fpSum.getChildren().get(1) instanceof Product);

		Expression<?> intSum = Sum.of(integer("a"), Product.of(integer("b"), integer("c")));
		Assert.assertTrue(intSum instanceof Sum);
		Assert.assertTrue(intSum.getChildren().get(0) instanceof Product);
		Assert.assertEquals("a", intSum.getChildren().get(1).getExpression(Expression.defaultLanguage()));
	}

	/**
	 * Integer sums of the same terms written in different orders reach the same form;
	 * floating-point sums do not, because they add in a different order.
	 */
	@Test(timeout = 30000)
	public void onlyIntegerSumsAreCanonical() {
		Expression<?> intForward = Sum.of(integer("a"), Product.of(integer("b"), integer("c")));
		Expression<?> intReverse = Sum.of(Product.of(integer("b"), integer("c")), integer("a"));
		Assert.assertEquals(intForward, intReverse);

		Expression<?> fpForward = Sum.of(fp("a"), Product.of(fp("b"), fp("c")));
		Expression<?> fpReverse = Sum.of(Product.of(fp("b"), fp("c")), fp("a"));
		Assert.assertNotEquals(fpForward, fpReverse);
	}

	/**
	 * A floating-point sum with more distinct terms than the like-term pass examines keeps
	 * them in order, rather than moving the examined terms behind the rest.
	 */
	@Test(timeout = 30000)
	public void wideFloatingPointSumIsNotRotated() {
		int count = Sum.maxCoefficientExtractionWidth + 3;
		List<String> expected = new ArrayList<>();
		Expression<?>[] terms = new Expression[count];
		for (int i = 0; i < count; i++) {
			String name = "t" + i;
			expected.add(name);
			terms[i] = fp(name);
		}

		Expression<?> sum = Sum.of(terms);
		Assert.assertTrue(sum instanceof Sum);
		Assert.assertEquals(expected, names(sum.getChildren()));
		Assert.assertEquals(expected, names(sum.simplify().getChildren()));
	}

	/**
	 * Like terms of a floating-point sum combine at the position of the first of them,
	 * and the remaining terms keep their order around it.
	 */
	@Test(timeout = 30000)
	public void combinedLikeTermsKeepTheirPosition() {
		Expression<?> sum = Sum.of(fp("a"), fp("b"), fp("a"), fp("c"));
		Assert.assertTrue(sum instanceof Sum);
		List<Expression<?>> children = sum.getChildren();
		Assert.assertEquals(3, children.size());
		Assert.assertTrue(children.get(0) instanceof Product);
		Assert.assertEquals(2.0, children.get(0).getChildren().stream()
				.filter(c -> c.doubleValue().isPresent())
				.findFirst().orElseThrow().doubleValue().getAsDouble(), 0.0);
		Assert.assertEquals(List.of("b", "c"), names(children.subList(1, 3)));
	}

	/**
	 * Flattening a floating-point sum puts the terms of a nested sum where that sum stood,
	 * so the flattened terms are in the order they are added.
	 */
	@Test(timeout = 30000)
	public void floatingPointNestedSumFlattensInPlace() {
		Expression<?> sum = Sum.of(fp("a"), Sum.of(fp("b"), fp("c")), fp("d"));
		Assert.assertEquals(List.of("a", "b", "c", "d"), names(sum.flatten()));
		Assert.assertEquals(List.of("a", "b", "c", "d"), names(sum.simplify().flatten()));
	}

	/**
	 * Builds a sum node directly, bypassing the creation-time merge of nested sums, so that
	 * {@link Sum#flatten()} is handed a sum that still holds another sum as a term.
	 */
	@SafeVarargs
	private Sum<?> nested(Expression<? extends Number>... terms) {
		return new Sum<Double>(terms) { };
	}

	/**
	 * A floating-point sum holding a nested sum splices the nested terms in at the position
	 * the nested sum occupied, recursively, while an integer sum lists the nested terms first.
	 */
	@Test(timeout = 30000)
	public void nestedSumNodeFlattensByArithmetic() {
		Sum<?> fpSum = nested(fp("a"), nested(fp("b"), nested(fp("c"), fp("d"))), fp("e"));
		Assert.assertEquals(List.of("a", "b", "c", "d", "e"), names(fpSum.flatten()));

		Sum<?> intSum = nested(integer("a"), nested(integer("b"), integer("c")), integer("d"));
		Assert.assertEquals(List.of("b", "c", "a", "d"), names(intSum.flatten()));

		Sum<?> flat = nested(fp("a"), fp("b"));
		Assert.assertEquals(List.of("a", "b"), names(flat.flatten()));
	}
}
