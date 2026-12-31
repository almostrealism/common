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
import io.almostrealism.expression.Cast;
import io.almostrealism.expression.Conditional;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.InstanceReference;
import io.almostrealism.expression.IntegerConstant;
import io.almostrealism.expression.LongConstant;
import io.almostrealism.expression.Mask;
import io.almostrealism.expression.Minus;
import io.almostrealism.expression.Mod;
import io.almostrealism.expression.Product;
import io.almostrealism.expression.Quotient;
import io.almostrealism.expression.ShiftRight;
import io.almostrealism.expression.Sum;
import io.almostrealism.kernel.KernelIndex;
import io.almostrealism.lang.LanguageOperations;
import io.almostrealism.lang.LanguageOperationsStub;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.scope.Method;
import io.almostrealism.sequence.ArithmeticIndexSequence;
import io.almostrealism.sequence.DefaultIndex;
import io.almostrealism.sequence.IndexValues;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Arrays;
import java.util.HashSet;
import java.util.concurrent.atomic.AtomicInteger;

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
	 * Tests that like terms are combined, and a place divided over several of them is joined,
	 * whatever the number of terms and wherever the like terms are among them.
	 */
	@Test(timeout = 30000)
	public void likeTermsOfWideSumAreCombined() {
		KernelIndex k = kernel();
		Expression<?> row = k.imod(6).divide(3);

		for (int width : new int[] { 2, 7, 8, 9, 40 }) {
			Expression<?>[] terms = new Expression[width + 3];
			Expression<?>[] combined = new Expression[width + 1];

			for (int i = 0; i < width; i++) {
				terms[i + 1] = combined[i + 1] = new DefaultIndex("i" + i, 10 + i);
			}

			terms[0] = row.multiply(2);
			terms[width + 1] = k.imod(3);
			terms[width + 2] = row;
			combined[0] = k.imod(6);
			assertSameTerms(Sum.of(combined), Sum.of(terms));

			terms[0] = terms[width + 1] = k.divide(5);
			terms[width + 2] = k.divide(5).multiply(3);
			combined[0] = k.divide(5).multiply(5);
			assertSameTerms(Sum.of(combined), Sum.of(terms));
		}
	}

	/**
	 * Tests that a term and its opposite cancel among other terms as they do on their own, and
	 * that a negated term is combined with its multiples, whether the values are integers or not.
	 */
	@Test(timeout = 30000)
	public void oppositesAreCombinedAmongOtherTerms() {
		DefaultIndex x = new DefaultIndex("x", 64);
		DefaultIndex y = new DefaultIndex("y", 4);
		Expression<?>[] values = { x, x.divide(3), x.multiply(y), x.toDouble().divide(3.0) };

		for (Expression<?> value : values) {
			Assert.assertTrue(value.minus() instanceof Minus);
			Assert.assertEquals(new IntegerConstant(0), Sum.of(value, value.minus()));
			Assert.assertEquals(y, Sum.of(value, y, value.minus()));
			Assert.assertEquals(y, Sum.of(value.minus(), value, y));
		}

		for (Expression<?> value : new Expression[] { x, x.divide(3), x.toDouble().divide(3.0) }) {
			Assert.assertEquals(Sum.of(value.multiply(2), y), Sum.of(value.multiply(3), y, value.minus()));
		}
	}

	/**
	 * Tests that a term added to itself is scaled as a whole however many times it is repeated,
	 * including a term that is itself a sum.
	 */
	@Test(timeout = 30000)
	public void repeatedTermIsScaledForAnyCount() {
		DefaultIndex x = new DefaultIndex("x", 64);
		DefaultIndex y = new DefaultIndex("y", 4);

		for (Expression<?> value : new Expression[] { x, x.divide(3), x.add(y) }) {
			for (int count : new int[] { 3, 7, 8, 9, 40 }) {
				Expression<?>[] terms = new Expression[count];
				Arrays.fill(terms, value);
				Assert.assertEquals(value.multiply(count), Sum.of(terms));
			}
		}
	}

	/**
	 * Tests that a remainder is completed by the places above it when dividing the index gives
	 * them a form that no longer mentions it, as {@code (k / 5) / 6} is {@code k / 30}, in every
	 * order and grouping of the places.
	 */
	@Test(timeout = 30000)
	public void remainderIsCompletedBySimplifiedHigherPlaces() {
		KernelIndex k = kernel();
		DefaultIndex y = new DefaultIndex("y", 4);
		Expression<?>[] indices = { k.divide(5), k.imod(96).divide(4), k.multiply(4).add(y) };

		for (Expression<?> index : indices) {
			for (int[] radix : new int[][] { { 4, 12 }, { 2, 8 }, { 4, 16 } }) {
				Expression<?> upper = index.divide(radix[1]).multiply(radix[1]);
				Expression<?> middle = index.imod(radix[1]).divide(radix[0]).multiply(radix[0]);
				Expression<?> lower = index.imod(radix[0]);

				Assert.assertEquals(index, Sum.of(upper, index.imod(radix[1])));
				Assert.assertEquals(index, Sum.of(upper, middle, lower));
				Assert.assertEquals(index, Sum.of(lower, middle, upper));
				Assert.assertEquals(index, Sum.of(Sum.of(upper, lower), middle));
				Assert.assertEquals(index, Sum.of(Sum.of(upper, middle), lower));
			}
		}
	}

	/**
	 * Tests that the places of many separate integers in one sum are all joined, in a time that
	 * does not grow with the cube of their number.
	 */
	@Test(timeout = 30000)
	public void placesOfManyIntegersAreJoined() {
		int count = 2048;
		Expression<?>[] terms = new Expression[2 * count];
		HashSet<Expression<?>> expected = new HashSet<>();

		for (int i = 0; i < count; i++) {
			DefaultIndex index = new DefaultIndex("i" + i, 1000);
			terms[i] = index.divide(3).multiply(3);
			terms[terms.length - 1 - i] = index.imod(3);
			expected.add(index);
		}

		Expression<?> sum = Sum.of(terms);
		Assert.assertEquals(count, sum.getChildren().size());
		Assert.assertEquals(expected, new HashSet<>(sum.getChildren()));
	}

	/**
	 * Tests that the places of many integers that are themselves sums, whose terms have to be merged
	 * once they are joined, are all joined without the sum being created again for each of them.
	 */
	@Test(timeout = 20000)
	public void placesOfManySumsAreJoined() {
		int count = 2048;
		DefaultIndex i = new DefaultIndex("i", 1000);
		Expression<?>[] terms = new Expression[2 * count];
		long scale = 0;

		for (int n = 0; n < count; n++) {
			Expression<?> integer = i.multiply(3 * n + 1).add(1);
			terms[n] = integer.divide(3).multiply(3);
			terms[terms.length - 1 - n] = integer.imod(3);
			scale += 3 * n + 1;
		}

		Expression<?> sum = Sum.of(terms);
		Assert.assertEquals(2, sum.getChildren().size());

		for (int v = 0; v < 8; v++) {
			Assert.assertEquals(v * scale + count, sum.value(new IndexValues().put(i, v)).longValue());
		}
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
	 * Tests that taking higher places away does not narrow a sum. The units of
	 * {@code (64 * k + 1) % 2^20} by 64 are {@code 1}, which no longer refers to the kernel index
	 * that makes the arithmetic 64-bit, so a loop index added to them and scaled would be multiplied
	 * in 32 bits and overflow. The value is compared with that of the sum as it was written.
	 */
	@Test(timeout = 30000)
	public void higherPlacesTakenAwayKeepArithmeticWidth() {
		KernelIndex k = kernel();
		DefaultIndex j = new DefaultIndex("j", 16384);
		Expression<?> column = j.multiply(64);
		Expression<?> position = k.multiply(64).add(1).imod(1 << 20);
		Expression<?> upper = position.divide(64).multiply(-64);

		Expression<?>[] sums = {
				Sum.of(position, upper, column), Sum.of(upper, column, position),
				Sum.of(Sum.of(position, upper), column), Sum.of(position, Sum.of(upper, column))
		};

		for (Expression<?> sum : sums) {
			Expression<?> scaled = sum.multiply(16384);

			for (int i : new int[] { 0, 1, 2047, 2048, 4096, 16383 }) {
				IndexValues values = new IndexValues().put(k, 3).put(j, i);
				long x = generatedValue(position, values).value;
				long unoptimized = (x + x / 64 * -64 + i * 64L) * 16384;
				Assert.assertEquals("at " + i, unoptimized, generatedValue(scaled, values).value);
			}
		}
	}

	/**
	 * Tests that combining like terms does not narrow a sum. The multiples of the kernel index in
	 * {@code 64 * k + 64 * j - 64 * k} cancel, which would leave only {@code 64 * j}, so the sum
	 * scaled by {@code 2^14} would be multiplied in 32 bits and overflow. The value is compared with
	 * that of the sum as it was written, in every order and grouping of its terms, including a
	 * grouping in which the cancelling terms, or the kernel index and its opposite, are a sum of
	 * their own. Terms that do not refer to the kernel index still cancel.
	 */
	@Test(timeout = 30000)
	public void cancelledLikeTermsKeepArithmeticWidth() {
		KernelIndex k = kernel();
		DefaultIndex j = new DefaultIndex("j", 16384);
		Expression<?> column = j.multiply(64);
		Expression<?> up = k.multiply(64);
		Expression<?> down = k.multiply(-64);

		Expression<?>[] sums = {
				Sum.of(up, column, down), Sum.of(column, down, up),
				Sum.of(Sum.of(up, column), down), Sum.of(up, Sum.of(column, down)),
				Sum.of(Sum.of(up, down), column), Sum.of(Sum.of(k, k.minus()).multiply(64), column)
		};

		for (Expression<?> sum : sums) {
			Assert.assertTrue(sum.isWide());
			Expression<?> scaled = sum.multiply(16384);

			for (int i : new int[] { 0, 1, 2047, 2048, 4096, 16383 }) {
				IndexValues values = new IndexValues().put(k, 3).put(j, i);
				Assert.assertEquals("at " + i, i * 64L * 16384, generatedValue(scaled, values).value);
			}
		}

		Assert.assertEquals(new IntegerConstant(0), Sum.of(j.multiply(64), j.multiply(-64)));
	}

	/**
	 * Tests that keeping cancelling multiples of the kernel index, so the sum is not narrowed, does
	 * not keep the other like terms of the same sum from being combined: {@code 2 * i + 3 * i}
	 * beside {@code 64 * k - 64 * k} is still {@code 5 * i}, in every order of the terms, and the
	 * value is that of the sum as it was written, scaled without overflow.
	 */
	@Test(timeout = 30000)
	public void keptWideTermsDoNotStopOtherCombinations() {
		KernelIndex k = kernel();
		DefaultIndex j = new DefaultIndex("j", 16384);
		DefaultIndex i = new DefaultIndex("i", 8);
		Expression<?> column = j.multiply(64);
		Expression<?> up = k.multiply(64);
		Expression<?> down = k.multiply(-64);
		Expression<?> expected = Sum.of(up, column, down, i.multiply(5));
		Assert.assertEquals(4, expected.getChildren().size());

		Expression<?>[] sums = {
				Sum.of(up, column, i.multiply(2), down, i.multiply(3)),
				Sum.of(i.multiply(3), down, column, i.multiply(2), up)
		};

		for (Expression<?> sum : sums) {
			assertSameTerms(expected, sum);
			Expression<?> scaled = sum.multiply(16384);

			for (int n : new int[] { 0, 1, 2047, 16383 }) {
				IndexValues values = new IndexValues().put(k, 3).put(j, n).put(i, 7);
				Assert.assertEquals("at " + n, (n * 64L + 35) * 16384, generatedValue(scaled, values).value);
			}
		}
	}

	/**
	 * Tests that higher places are still taken away when that does not narrow the sum: when the
	 * integer does not refer to the kernel index, and when the remainder or another term of the sum
	 * refers to it as well.
	 */
	@Test(timeout = 30000)
	public void higherPlacesAreTakenAwayWhenWidthIsKept() {
		KernelIndex k = kernel();
		DefaultIndex x = new DefaultIndex("x", 4096);
		Expression<?> loop = x.multiply(64).add(1).imod(1 << 12);
		Expression<?> thread = k.multiply(64).add(x.imod(64)).imod(1 << 20);

		Assert.assertEquals(new IntegerConstant(1), Sum.of(loop, loop.divide(64).multiply(-64)));
		Assert.assertEquals(thread.imod(4096), Sum.of(thread, thread.divide(4096).multiply(-4096)));
		Assert.assertEquals(k.add(x.imod(64)), Sum.of(thread, k, thread.divide(64).multiply(-64)));
	}

	/**
	 * Tests that a term which mentions the kernel index without being computed from it does not count
	 * as 64-bit. A {@link Mask}, a {@link Conditional} and a {@link Cast} to {@code int} are 32-bit
	 * whatever their condition or operand is, so higher places are not taken away beside them when
	 * that would leave them the only terms that mention the kernel index.
	 */
	@Test(timeout = 30000)
	public void kernelIndexOutsideResultDoesNotKeepWidth() {
		KernelIndex k = kernel();
		DefaultIndex j = new DefaultIndex("j", 16384);
		Expression<?> column = j.multiply(64);
		Expression<?> position = k.multiply(64).add(1).imod(1 << 20);
		Expression<?> upper = position.divide(64).multiply(-64);

		Expression<?>[] narrow = {
				Mask.of(k.lessThan(8), column),
				Conditional.of(k.lessThan(8), column, j),
				Cast.of(Integer.class, Cast.INT_NAME, k.toLong(true)).add(column)
		};

		for (Expression<?> term : narrow) {
			Assert.assertTrue(term.containsKernelIndex());
			Assert.assertFalse(term.isWide());

			for (Expression<?> sum : new Expression<?>[] {
					Sum.of(position, upper, term), Sum.of(term, upper, position) }) {
				Assert.assertTrue(sum.isWide());
				Expression<?> scaled = sum.multiply(16384);

				for (int i : new int[] { 0, 1, 2048, 16383 }) {
					IndexValues values = new IndexValues().put(k, 3).put(j, i);
					long unoptimized = (1 + generatedValue(term, values).value) * 16384;
					Assert.assertEquals("at " + i, unoptimized, generatedValue(scaled, values).value);
				}
			}
		}
	}

	/**
	 * Tests that {@link Expression#isWide()} agrees with the width the generated code gives each kind
	 * of expression, which is that of the operands of its result and not that of a condition, the
	 * operand of a cast, the amount of a shift, the position of an array element or the arguments
	 * of a call.
	 */
	@Test(timeout = 30000)
	public void wideExpressionsAreThoseOfGeneratedCode() {
		KernelIndex k = kernel();
		DefaultIndex j = new DefaultIndex("j", 16);
		Expression<Boolean> condition = k.lessThan(8);
		IndexValues values = new IndexValues().put(k, 3).put(j, 5);

		Expression<?>[] wide = {
				k, k.multiply(4).add(j), k.imod(16).divide(4), k.minus(), new LongConstant(1L << 40),
				Mask.of(condition, k), Conditional.of(condition, j, k), j.toLong(true)
		};
		Expression<?>[] narrow = {
				j, j.multiply(4).add(1), new LongConstant(4L), new IntegerConstant(4),
				Mask.of(condition, j), Conditional.of(condition, j, j.add(1)),
				Cast.of(Integer.class, Cast.INT_NAME, k.toLong(true))
		};

		for (Expression<?> e : wide) {
			Assert.assertTrue(e.getExpression(lang), e.isWide());
			Assert.assertTrue(e.getExpression(lang), generatedValue(e, values).wide);
		}

		for (Expression<?> e : narrow) {
			Assert.assertFalse(e.getExpression(lang), e.isWide());
			Assert.assertFalse(e.getExpression(lang), generatedValue(e, values).wide);
		}

		Assert.assertTrue(ShiftRight.of(k, j).isWide());
		Assert.assertFalse(ShiftRight.of(j, k).isWide());
		Assert.assertFalse(condition.isWide());
		Assert.assertFalse(k.multiply(2.0).isWide());

		ArrayVariable<Integer> ints = new ArrayVariable<>(Integer.class, "ints", e(8));
		ArrayVariable<Long> longs = new ArrayVariable<>(Long.class, "longs", e(8));
		Assert.assertFalse(new InstanceReference<>(ints, k, k).isWide());
		Assert.assertTrue(new InstanceReference<>(longs, j, j).isWide());

		Assert.assertFalse(new Method<>(Integer.class, "count", k).isWide());
		Assert.assertTrue(new Method<>(Long.class, "count", j).isWide());
	}

	/**
	 * Tests that the width of an expression with operands is determined once, however many of the
	 * expressions that refer to it ask for it.
	 */
	@Test(timeout = 20000)
	public void widthOfSharedExpressionsIsFoundOnce() {
		AtomicInteger computed = new AtomicInteger();
		Expression<Integer> shared = new Minus<>(kernel()) {
			@Override
			protected boolean computeWide() {
				computed.incrementAndGet();
				return super.computeWide();
			}
		};

		for (int i = 0; i < 16; i++) {
			Assert.assertTrue(Sum.of(shared, new DefaultIndex("i" + i, 16)).isWide());
			Assert.assertTrue(Product.of(shared, new DefaultIndex("j" + i, 16)).isWide());
		}

		Assert.assertEquals(1, computed.get());
	}

	/**
	 * Tests that a sum has the same value in every order when an integer could be joined with either
	 * of two places taken away from it, and that in a sum of all three terms the integer is joined
	 * with the lower places, so that every order of the terms gives one expression.
	 */
	@Test(timeout = 30000)
	public void competingPlacesKeepValueInAnyOrder() {
		KernelIndex k = kernel();
		Expression<?> thirds = k.divide(3).multiply(-3);
		Expression<?> fifths = k.divide(5).multiply(-5);
		Expression<?> joined = Sum.of(k.imod(3), fifths);

		Expression<?>[] flat = {
				Sum.of(k, thirds, fifths), Sum.of(k, fifths, thirds), Sum.of(thirds, k, fifths),
				Sum.of(fifths, k, thirds), Sum.of(thirds, fifths, k), Sum.of(fifths, thirds, k),
				Sum.of(Sum.of(thirds, fifths), k)
		};

		for (Expression<?> sum : flat) {
			Assert.assertEquals(joined, sum);
			Assert.assertEquals(joined.getExpression(lang), sum.getExpression(lang));
		}

		Expression<?>[] sums = {
				Sum.of(k, thirds, fifths), Sum.of(fifths, thirds, k), Sum.of(thirds, k, fifths),
				Sum.of(Sum.of(k, thirds), fifths), Sum.of(thirds, Sum.of(fifths, k)),
				Sum.of(Sum.of(thirds, fifths), k)
		};

		for (Expression<?> sum : sums) {
			for (int i = 0; i < 30; i++) {
				Assert.assertEquals("at " + i, i - i / 3 * 3 - i / 5 * 5,
						sum.value(new IndexValues().put(k, i)).longValue());
			}
		}
	}

	/** The value that generated code gives an integer expression, and whether it is 64-bit. */
	private static class GeneratedValue {
		/** The value, wrapped to 32 bits by every operation without a 64-bit operand. */
		private final long value;

		/** Whether the expression is a 64-bit integer in generated code. */
		private final boolean wide;

		/**
		 * Constructs a value, which wraps if it is not wide.
		 */
		private GeneratedValue(long value, boolean wide) {
			this.value = wide ? value : (int) value;
			this.wide = wide;
		}
	}

	/**
	 * Evaluates an integer expression with the operand widths of generated code, where the kernel
	 * index is a 64-bit integer, a loop index and a literal that fits are 32-bit integers, and an
	 * operation is as wide as the wider of its operands. The branches of a conditional are operands
	 * of its result, and its condition is not.
	 */
	private static GeneratedValue generatedValue(Expression<?> e, IndexValues values) {
		if (e.longValue().isPresent()) {
			long value = e.longValue().getAsLong();
			return new GeneratedValue(value, value != (int) value);
		} else if (e.getChildren().isEmpty()) {
			return new GeneratedValue(e.value(values).longValue(), e.isKernelIndex());
		}

		if (e instanceof Conditional) {
			GeneratedValue positive = generatedValue(e.getChildren().get(1), values);
			GeneratedValue negative = generatedValue(e.getChildren().get(2), values);
			boolean selected = e.getChildren().get(0).value(values).doubleValue() != 0.0;
			return new GeneratedValue(selected ? positive.value : negative.value, positive.wide || negative.wide);
		}

		GeneratedValue result = generatedValue(e.getChildren().get(0), values);
		if (e instanceof Cast) return new GeneratedValue(result.value, e.isLong());
		if (e instanceof Minus) return new GeneratedValue(-result.value, result.wide);

		for (Expression<?> child : e.getChildren().subList(1, e.getChildren().size())) {
			GeneratedValue next = generatedValue(child, values);
			long value;

			if (e instanceof Sum) {
				value = result.value + next.value;
			} else if (e instanceof Product) {
				value = result.value * next.value;
			} else if (e instanceof Quotient) {
				value = result.value / next.value;
			} else {
				Assert.assertTrue(e instanceof Mod);
				value = result.value % next.value;
			}

			result = new GeneratedValue(value, result.wide || next.wide);
		}

		return result;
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
