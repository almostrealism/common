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
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.expression.ArithmeticGenerator;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.IntegerConstant;
import io.almostrealism.expression.LongConstant;
import io.almostrealism.expression.Product;
import io.almostrealism.expression.Quotient;
import io.almostrealism.expression.Sum;
import io.almostrealism.kernel.KernelIndex;
import io.almostrealism.lang.LanguageOperations;
import io.almostrealism.lang.LanguageOperationsStub;
import io.almostrealism.sequence.ArithmeticIndexSequence;
import io.almostrealism.sequence.DefaultIndex;
import io.almostrealism.sequence.IndexValues;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.HashSet;

/**
 * Tests for the way {@link Sum} combines the places of an integer, {@code (x / n) * n} and
 * {@code x % n}, and the {@link ArithmeticGenerator}s that hold them.
 */
public class SumPlacesTests extends TestSuiteBase implements ExpressionFeatures {
	/** Renders expressions as generated code. */
	private final LanguageOperations lang = new LanguageOperationsStub();

	/**
	 * Tests that an index separated into a position and assembled again is the index itself, for
	 * any number of axes, and that the lower axes alone are its remainder.
	 */
	@Test(timeout = 30000)
	public void positionAndIndexCancel() {
		for (KernelIndex k : new KernelIndex[] { kernel(), kernel().withLimit(24) }) {
			Assert.assertEquals(k, shape(8, 3).index(shape(8, 3).position(k)));
			Assert.assertEquals(k, shape(4, 2, 3).index(shape(4, 2, 3).position(k)));

			Expression<?> row = k.imod(6).divide(3).multiply(3);
			Assert.assertEquals(k.imod(6), Sum.of(row, k.imod(3)));
			Assert.assertEquals(k.imod(6), Sum.of(k.imod(3), row));
		}
	}

	/**
	 * Tests that the round trip through a position cancels for an index that is itself computed,
	 * where the remainder that holds the lower places is simplified until it no longer mentions
	 * the index: the units of {@code 6 * k + z} by 3 are those of {@code z}.
	 */
	@Test(timeout = 30000)
	public void positionAndIndexCancelForComputedIndex() {
		KernelIndex k = kernel();
		DefaultIndex y = new DefaultIndex("y", 4);
		DefaultIndex z = new DefaultIndex("z", 9);

		Expression<?>[] indices = {
				k.multiply(4).add(y), k.multiply(6).add(z), k.multiply(12).add(z), k.multiply(8),
				k.divide(5), k.imod(96), k.imod(96).divide(4), k.multiply(4).add(y).imod(192)
		};

		TraversalPolicy[] shapes = {
				shape(8, 3), shape(4, 2, 3), shape(4, 2, 3, 2), shape(8, 4, 4)
		};

		for (Expression<?> index : indices) {
			for (TraversalPolicy shape : shapes) {
				Assert.assertEquals(index, shape.index(shape.position(index)));
			}
		}
	}

	/**
	 * Tests that the places of a computed index above its units are joined before the units are
	 * added, whether or not dividing the index distributes over its terms, and that the units
	 * still complete them to the index.
	 */
	@Test(timeout = 30000)
	public void upperPlacesOfComputedIndexAreJoined() {
		KernelIndex k = kernel();
		DefaultIndex z = new DefaultIndex("z", 9);

		Expression<?>[] indices = { k.multiply(6).add(z), k.multiply(8).add(z) };
		Expression<?>[] expected = {
				k.multiply(6).add(z).divide(4).multiply(4), k.multiply(8).add(z.divide(4).multiply(4))
		};

		for (int i = 0; i < indices.length; i++) {
			Expression<?> upper = indices[i].divide(12).multiply(12);
			Expression<?> middle = indices[i].imod(12).divide(4).multiply(4);
			Expression<?> joined = Sum.of(upper, middle);

			Assert.assertEquals(expected[i], joined);
			Assert.assertEquals(joined, Sum.of(middle, upper));
			Assert.assertEquals(indices[i], Sum.of(joined, indices[i].imod(4)));
			Assert.assertEquals(indices[i], Sum.of(upper, middle, indices[i].imod(4)));
		}
	}

	/**
	 * Tests that adjacent places of an index are joined wherever they are among the terms of a
	 * wider sum: a sum of every place of the index, given as one flat sum, is the index, and the
	 * other terms of a sum are kept beside the joined places.
	 */
	@Test(timeout = 30000)
	public void placesAreJoinedAmongOtherTerms() {
		KernelIndex k = kernel();
		Expression<?> upper = k.divide(6).multiply(6);
		Expression<?> middle = k.imod(6).divide(3).multiply(3);
		Expression<?> lower = k.imod(3);

		Assert.assertEquals(k, Sum.of(upper, middle, lower));
		Assert.assertEquals(k, Sum.of(lower, upper, middle));
		Assert.assertEquals(k.add(5), Sum.of(upper, new IntegerConstant(5), middle, lower));

		Expression<?> other = k.divide(2);
		Expression<?> sum = Sum.of(middle, other, lower);
		Assert.assertEquals(Sum.of(k.imod(6), other), sum);

		for (int i = 0; i < 24; i++) {
			Assert.assertEquals(i % 6 + i / 2, sum.value(new IndexValues().put(k, i)).longValue());
		}
	}

	/**
	 * Tests that the places of an index are joined however the terms of the sum are grouped and
	 * ordered, and when a place is divided over several terms, so that one request is one
	 * expression.
	 */
	@Test(timeout = 30000)
	public void placesAreJoinedForEveryGrouping() {
		KernelIndex k = kernel();
		Expression<?> upper = k.divide(6).multiply(6);
		Expression<?> middle = k.imod(6).divide(3).multiply(3);
		Expression<?> lower = k.imod(3);
		Expression<?> other = k.divide(2);
		Expression<?> expected = Sum.of(k, other);

		Assert.assertEquals(expected, Sum.of(upper, middle, lower, other));
		Assert.assertEquals(expected, Sum.of(Sum.of(upper, other), Sum.of(middle, lower)));
		Assert.assertEquals(expected, Sum.of(middle, Sum.of(upper, Sum.of(other, lower))));
		Assert.assertEquals(expected, Sum.of(Sum.of(upper, Sum.of(other, lower)), middle));
		Assert.assertEquals(expected, middle.add(other).add(upper).add(lower));
		Assert.assertEquals(expected, lower.add(other).add(middle).add(upper));

		Expression<?> row = k.imod(6).divide(3);
		Assert.assertEquals(k.imod(6), Sum.of(row.multiply(2), lower, row));
		Assert.assertEquals(k.imod(6), row.multiply(2).add(lower).add(row));
	}

	/**
	 * Tests that adding an {@link ArithmeticGenerator} to another expression is one request
	 * whichever operand is added to the other, whether the sum is requested from the operand or
	 * from {@link Sum#of(Expression...)}, and whether or not a zero is among the terms.
	 */
	@Test(timeout = 30000)
	public void generatorSumIsOneExpressionForEveryRequest() {
		DefaultIndex x = new DefaultIndex("x", 64);
		DefaultIndex y = new DefaultIndex("y", 4);
		Expression<?> generator = ArithmeticGenerator.create(x, 4, 4, 16);
		Expression<?> zero = new IntegerConstant(0);

		Expression<?>[] operands = {
				x.imod(4), x.imod(16), y, y.imod(2), new IntegerConstant(5), generator.minus(),
				ArithmeticGenerator.create(x, 3, 4, 16), ArithmeticGenerator.create(x, 16, 16, 64),
				ArithmeticGenerator.create(y, 3, 2, 4), x.imod(16).divide(4).add(1).multiply(y)
		};

		for (Expression<?> operand : operands) {
			Expression<?> sum = Sum.of(generator, operand, zero);
			Assert.assertEquals(sum, Sum.of(operand, zero, generator));
			Assert.assertEquals(sum, Sum.of(generator, operand));
			Assert.assertEquals(sum, Sum.of(operand, generator));
			Assert.assertEquals(sum, generator.add(operand));
			Assert.assertEquals(sum, operand.add(generator));

			for (int i = 0; i < 64; i++) {
				IndexValues values = new IndexValues().put(x, i).put(y, i % 4);
				Assert.assertEquals(generator.value(values).longValue() + operand.value(values).longValue(),
						sum.value(values).longValue());
			}
		}

		Expression<?> product = x.imod(16).divide(4).multiply(y);
		assertSameTerms(Sum.of(generator, product), Sum.of(product, generator));
		Assert.assertEquals(x.imod(4), Sum.of(ArithmeticGenerator.create(x, -4, 4, 16), x.imod(16)));
		Assert.assertEquals(ArithmeticGenerator.create(x, 7, 4, 16),
				Sum.of(generator, ArithmeticGenerator.create(x, 3, 4, 16)));
	}

	/**
	 * Tests that like terms combine into one generator whichever of them comes first and however
	 * they are grouped, including when every one of them is the quotient that a generator scales.
	 */
	@Test(timeout = 30000)
	public void likeGeneratorsCombineInAnyOrder() {
		DefaultIndex x = new DefaultIndex("x", 64);
		DefaultIndex y = new DefaultIndex("y", 4);
		DefaultIndex z = new DefaultIndex("z", 5);
		Expression<?> unit = x.imod(16).divide(4);
		Expression<?> scaled = ArithmeticGenerator.create(x, 3, 4, 16);

		Assert.assertEquals(unit, scaled.getChildren().get(0));
		Assert.assertTrue(Sum.of(unit, y).getChildren().contains(unit));
		Assert.assertEquals(Sum.of(unit, y), Sum.of(y, unit));
		Assert.assertEquals(unit, Sum.of(scaled, ArithmeticGenerator.create(x, -2, 4, 16)));

		Expression<?> expected = Sum.of(ArithmeticGenerator.create(x, 4, 4, 16), y);
		Assert.assertEquals(expected, Sum.of(unit, scaled, y));
		Assert.assertEquals(expected, Sum.of(Sum.of(unit, y), scaled));
		Assert.assertEquals(expected, Sum.of(scaled, Sum.of(unit, y)));
		Assert.assertEquals(expected, Sum.of(scaled, unit, y));

		Expression<?> twice = Sum.of(unit, y, unit, z);
		Assert.assertTrue(twice.getChildren().contains(ArithmeticGenerator.create(x, 2, 4, 16)));
		Assert.assertEquals(twice, Sum.of(Sum.of(unit, y), Sum.of(unit, z)));
		Assert.assertEquals(twice, Sum.of(unit, Sum.of(y, Sum.of(z, unit))));
	}

	/**
	 * Tests that a generator of unit scale is the quotient it would scale wherever it is used, so
	 * no factor of 1 is written, and that scaling the quotient gives a generator, as does dividing
	 * a generator until its scale is 1 and scaling it again.
	 */
	@Test(timeout = 30000)
	public void unitScaleIsNotWritten() {
		KernelIndex k = kernel();
		DefaultIndex y = new DefaultIndex("y", 4);
		Expression<?> unit = k.imod(16).divide(4);

		Assert.assertEquals("(kernel0 % 16) / 4", unit.getExpression(lang));
		Assert.assertEquals(unit, ArithmeticGenerator.create(k, 1, 4, 16));
		Assert.assertEquals(unit, ArithmeticGenerator.create(k, 6, 4, 16).divide(6));
		Assert.assertEquals(k.imod(16), ArithmeticGenerator.create(k, 1, 1, 16));
		Assert.assertFalse(unit.multiply(y).getExpression(lang).contains("* 1"));
		Assert.assertFalse(unit.imod(3).getExpression(lang).contains("* 1"));

		Expression<?> scaled = ArithmeticGenerator.create(k, 6, 4, 16);
		Assert.assertTrue(scaled instanceof ArithmeticGenerator);
		Assert.assertEquals(scaled, unit.multiply(6));
		Assert.assertEquals(scaled, Product.of(new IntegerConstant(3), unit, new IntegerConstant(2)));
		Assert.assertEquals(scaled, scaled.divide(6).multiply(6));
		Assert.assertEquals(ArithmeticGenerator.create(k, 1, 8, 16), unit.divide(2));

		Assert.assertTrue(unit.sequence(k, 64) instanceof ArithmeticIndexSequence);
		for (int i = 0; i < 64; i++) {
			Assert.assertEquals(i % 16 / 4, unit.sequence(k, 64).valueAt(i).intValue());
		}
	}

	/**
	 * Tests that a generator, or the quotient it scales, times a floating-point constant is a
	 * floating-point product, even when the constant is integral.
	 */
	@Test(timeout = 30000)
	public void floatingPointScaleIsNotGenerator() {
		KernelIndex k = kernel();

		for (int scale : new int[] { 1, 3 }) {
			Expression<?> e = ArithmeticGenerator.create(k, scale, 4, 16).multiply(2.0);
			Assert.assertTrue(e.isFP());
			Assert.assertEquals(scale / 4.0, e.divide(8).value(new IndexValues().put(k, 4)).doubleValue(), 0.0);
		}
	}

	/**
	 * Tests that a generator, or the quotient it scales, divided by a floating-point constant is a
	 * floating-point quotient that keeps its fraction, even when the constant is integral: neither
	 * a divisor above every value of the generator, nor one that divides its scale, nor one that
	 * its scale divides makes the division an integer one.
	 */
	@Test(timeout = 30000)
	public void floatingPointDivisorKeepsFraction() {
		KernelIndex k = kernel();

		for (int scale : new int[] { 1, 3, 6 }) {
			Expression<?> generator = ArithmeticGenerator.create(k, scale, 4, 16);

			for (double divisor : new double[] { 2.0, 3.0, 12.0, 100.0 }) {
				Expression<?> e = generator.divide(divisor);
				Assert.assertTrue(scale + " / " + divisor, e.isFP());

				for (int i = 0; i < 16; i++) {
					Assert.assertEquals(scale * (i / 4) / divisor,
							e.value(new IndexValues().put(k, i)).doubleValue(), 1e-12);
				}
			}
		}
	}

	/**
	 * Tests that the coefficients of like integer terms are added exactly, beyond the integers
	 * that a double can represent.
	 */
	@Test(timeout = 30000)
	public void likeTermsAddExactly() {
		DefaultIndex x = new DefaultIndex("x", 64);
		long large = (1L << 53) + 1;

		Assert.assertEquals(ArithmeticGenerator.create(x, large + 2, 4, 16),
				Sum.of(ArithmeticGenerator.create(x, large, 4, 16), ArithmeticGenerator.create(x, 2, 4, 16)));
		Assert.assertEquals(x.multiply(large + 2), Sum.of(x.multiply(large), x.multiply(2L)));
	}

	/**
	 * Tests that places computed in {@code long} arithmetic are not replaced by the
	 * {@code int} index they are the places of, which would narrow the sum.
	 */
	@Test(timeout = 30000)
	public void joiningPlacesKeepsWidth() {
		KernelIndex k = kernel();
		Expression<?> upper = Product.of(Quotient.of(k, new LongConstant(4)), new LongConstant(4));
		Assert.assertEquals(Long.class, upper.getType());

		Expression<?> sum = Sum.of(upper, k.imod(4));
		Assert.assertEquals(Long.class, sum.getType());

		for (int i = 0; i < 24; i++) {
			Assert.assertEquals(i, sum.value(new IndexValues().put(k, i)).longValue());
		}
	}

	/**
	 * Tests that the places of a value that may be negative are joined below an upper place,
	 * where both are taken of the same remainder, which is itself never negative.
	 */
	@Test(timeout = 30000)
	public void placesOfNegativeValueAreJoinedBelowUpperPlace() {
		KernelIndex k = kernel();
		Expression<?> negative = k.add(-5);
		Assert.assertFalse(negative.imod(6).isPossiblyNegative());
		Assert.assertEquals(0, negative.imod(6).lowerBound().orElse(-1));

		Expression<?> row = negative.imod(6).divide(3).multiply(3);
		Expression<?> sum = Sum.of(row, negative.imod(3));
		Assert.assertEquals(negative.imod(6), sum);

		for (int i = 0; i < 24; i++) {
			IndexValues values = new IndexValues().put(k, i);
			Assert.assertEquals(row.value(values).longValue() + negative.imod(3).value(values).longValue(),
					sum.value(values).longValue());
		}
	}

	/**
	 * Tests that an integer with its places from {@code n} upward taken away is its remainder by
	 * {@code n}, both for a product that the factory orders and for the one a generator holds, and
	 * that the difference is kept when the integer may be negative, where the quotient truncates
	 * and the remainder does not.
	 */
	@Test(timeout = 30000)
	public void higherPlacesTakenAwayLeaveRemainder() {
		KernelIndex k = kernel();
		DefaultIndex x = new DefaultIndex("x", 64);
		Expression<?> minusThree = new IntegerConstant(-3);

		Assert.assertEquals(k.imod(3), Sum.of(k, Product.of(Quotient.of(k, new IntegerConstant(3)), minusThree)));
		Assert.assertEquals(x.imod(16).imod(4), Sum.of(x.imod(16), ArithmeticGenerator.create(x, -4, 4, 16)));

		DefaultIndex y = new DefaultIndex("y", 4);
		Expression<?> z = new DefaultIndex("z", 5);
		Expression<?> wide = k.imod(90).add(x.multiply(y)).add(x.multiply(x)).add(y.multiply(z)).add(z);

		for (Expression<?> integer : new Expression<?>[] { k, k.multiply(4).add(y), wide }) {
			Expression<?> upper = Product.of(Quotient.of(integer, new IntegerConstant(3)), minusThree);
			Expression<?> remainder = integer.imod(3);
			Expression<?> other = x.divide(7);

			Assert.assertEquals(remainder, Sum.of(integer, upper));
			Assert.assertEquals(remainder, Sum.of(upper, integer));
			assertSameTerms(Sum.of(remainder, other), Sum.of(Sum.of(integer, upper), other));
			assertSameTerms(Sum.of(remainder, other), Sum.of(integer, upper, other));
			assertSameTerms(Sum.of(remainder, other), Sum.of(other, upper, integer));
			assertSameTerms(Sum.of(remainder, other), Sum.of(Sum.of(integer, other), upper));
			assertSameTerms(Sum.of(remainder, other), Sum.of(integer, Sum.of(upper, other)));
		}

		Assert.assertEquals(Sum.of(k.imod(3), z), Sum.of(Sum.of(k, z),
				Product.of(Quotient.of(k, new IntegerConstant(3)), minusThree)));

		Expression<?> negative = k.add(-5);
		Expression<?> difference = Sum.of(negative,
				Product.of(Quotient.of(negative, new IntegerConstant(3)), minusThree));

		for (int i = 0; i < 24; i++) {
			Assert.assertEquals("at " + i, (i - 5) % 3,
					difference.value(new IndexValues().put(k, i)).longValue());
		}
	}

	/**
	 * Tests that a quotient and a remainder of one value are added as they are when they do not
	 * hold adjacent places of it, or when it may be negative and has no upper place, where the
	 * quotient truncates and the remainder does not.
	 */
	@Test(timeout = 30000)
	public void separatePlacesAreNotJoined() {
		KernelIndex k = kernel();
		Expression<?> negative = k.add(-5);

		Expression<?>[] sums = {
				Sum.of(k.divide(3).multiply(3), k.imod(4)),
				Sum.of(k.divide(3).multiply(4), k.imod(4)),
				Sum.of(k.imod(7).divide(3).multiply(3), k.imod(3)),
				Sum.of(negative.divide(3).multiply(3), negative.imod(3))
		};

		for (int i = 0; i < 24; i++) {
			long[] expected = {
					i / 3 * 3 + i % 4,
					i / 3 * 4 + i % 4,
					i % 7 / 3 * 3 + i % 3,
					(i - 5) / 3 * 3 + Math.floorMod(i - 5, 3)
			};

			for (int s = 0; s < sums.length; s++) {
				Assert.assertEquals("sum " + s + " at " + i, expected[s],
						sums[s].value(new IndexValues().put(k, i)).longValue());
			}
		}
	}

	/**
	 * Asserts that two sums have the same terms in any order, since terms of equal depth are
	 * added in the order they are given.
	 */
	private static void assertSameTerms(Expression<?> expected, Expression<?> actual) {
		Assert.assertTrue(expected instanceof Sum && actual instanceof Sum);
		Assert.assertEquals(expected.getChildren().size(), actual.getChildren().size());
		Assert.assertEquals(new HashSet<>(expected.getChildren()), new HashSet<>(actual.getChildren()));
	}
}
