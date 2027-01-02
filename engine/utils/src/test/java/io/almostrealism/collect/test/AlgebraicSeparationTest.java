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

package io.almostrealism.collect.test;

import io.almostrealism.collect.Algebraic;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Computable;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.SplitIndexTraversalOrdering;
import org.almostrealism.collect.computations.CollectionSumComputation;
import org.almostrealism.collect.computations.EpsilonConstantComputation;
import org.almostrealism.collect.computations.ReshapeProducer;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.OptionalDouble;

/**
 * Verifies that the linear-algebraic classification of a computation lives on
 * {@link Algebraic} and not on {@link Computable} or {@link Producer}. A computation
 * need not produce numeric values at all, so whether it is a zero, identity, diagonal or
 * row-monomial transformation, or a uniform constant, is only meaningful for the
 * computations that declare themselves {@link Algebraic}; any other computation is
 * answered conservatively by the static queries on {@link Algebraic}.
 *
 * @author Michael Murray
 */
public class AlgebraicSeparationTest extends TestSuiteBase {

	/** The queries that classify a computation as a linear transformation. */
	private static final List<String> ALGEBRAIC_QUERIES = Arrays.asList(
			"isZero", "isIdentity", "isDiagonal", "getDiagonalScalar", "isRowMonomial", "getConstant");

	/** The numeric hooks that are specific to collection producers. */
	private static final List<String> COLLECTION_HOOKS = Arrays.asList(
			"multiply", "isReduction");

	/**
	 * Neither {@link Computable} nor {@link Producer} exposes an algebraic query or a
	 * numeric collection hook, while {@link Algebraic} exposes every algebraic query.
	 */
	@Test(timeout = 10000)
	public void computableHasNoNumericQueries() {
		for (Method method : Computable.class.getMethods()) {
			Assert.assertFalse("Computable must not declare " + method.getName(),
					ALGEBRAIC_QUERIES.contains(method.getName()));
			Assert.assertFalse("Computable must not declare " + method.getName(),
					COLLECTION_HOOKS.contains(method.getName()));
		}

		for (Method method : Producer.class.getMethods()) {
			Assert.assertFalse("Producer must not declare " + method.getName(),
					ALGEBRAIC_QUERIES.contains(method.getName()));
			Assert.assertFalse("Producer must not declare " + method.getName(),
					COLLECTION_HOOKS.contains(method.getName()));
		}

		List<String> algebraic = Arrays.stream(Algebraic.class.getMethods())
				.map(Method::getName).distinct().toList();
		for (String query : ALGEBRAIC_QUERIES) {
			Assert.assertTrue("Algebraic must declare " + query, algebraic.contains(query));
		}
	}

	/**
	 * A computation that is not {@link Algebraic} is never classified as a special
	 * transformation, and never reported as a collection reduction.
	 */
	@Test(timeout = 10000)
	public void nonAlgebraicComputableIsConservative() {
		Computable dog = new Computable() { };

		Assert.assertFalse(dog instanceof Algebraic);
		Assert.assertFalse(Algebraic.isZero(dog));
		Assert.assertFalse(Algebraic.isIdentity(1, dog));
		Assert.assertFalse(Algebraic.isDiagonal(1, dog));
		Assert.assertFalse(Algebraic.isRowMonomial(dog));
		Assert.assertFalse(Algebraic.getDiagonalScalar(1, dog).isPresent());
		Assert.assertFalse(Algebraic.getConstant(dog).isPresent());
		Assert.assertFalse(Algebraic.isZero(null));

		Producer<String> name = () -> args -> "dog";
		Assert.assertFalse(CollectionProducer.isReduction(name));
	}

	/**
	 * Collection computations are {@link Algebraic}, and the static queries reach the
	 * classification they declare.
	 */
	@Test(timeout = 30000)
	public void collectionComputationsAreAlgebraic() {
		CollectionProducer zeros = zeros(shape(3));
		Assert.assertTrue(zeros instanceof Algebraic);
		Assert.assertTrue(Algebraic.isZero(zeros));
		Assert.assertFalse(Algebraic.isZero(cp(pack(1.0, 2.0, 3.0))));

		OptionalDouble constant = Algebraic.getConstant(c(2.5));
		Assert.assertTrue(constant.isPresent());
		Assert.assertEquals(2.5, constant.getAsDouble(), 0.0);

		OptionalDouble zero = Algebraic.getConstant(zeros);
		Assert.assertTrue(zero.isPresent());
		Assert.assertEquals(0.0, zero.getAsDouble(), 0.0);
		Assert.assertFalse(Algebraic.getConstant(cp(pack(1.0, 2.0, 3.0))).isPresent());

		PackedCollection x = pack(1.0, 2.0, 3.0, 4.0);
		Assert.assertTrue(CollectionProducer.isReduction(new CollectionSumComputation(cp(x))));
		Assert.assertFalse(CollectionProducer.isReduction(cp(x)));
	}

	/**
	 * {@link Algebraic#getConstant(Object)} reports the exact constant of an {@link Algebraic}
	 * value that has one, and nothing for a computation with no known constant, a non-algebraic
	 * value and {@code null}.
	 */
	@Test(timeout = 30000)
	public void getConstantReportsOnlyTheKnownConstant() {
		assertConstant(1.0, c(1.0));
		assertConstant(2.5, c(2.5).repeat(4));
		assertConstant(0.5, c(0.5));
		assertConstant(Math.nextUp(1.0), c(Math.nextUp(1.0)));

		Assert.assertFalse(Algebraic.getConstant(cp(pack(1.0, 1.0, 1.0))).isPresent());
		Assert.assertFalse(Algebraic.getConstant(new Computable() { }).isPresent());
		Assert.assertFalse(Algebraic.getConstant((Producer<String>) () -> args -> "dog").isPresent());
		Assert.assertFalse(Algebraic.getConstant(null).isPresent());
	}

	/**
	 * A single value is the identity of multiplication only when it is known to be exactly one,
	 * which a reshape of it does not alter.
	 */
	@Test(timeout = 30000)
	public void singleValueIdentityIsExactlyOne() {
		Assert.assertTrue(Algebraic.isIdentity(1, c(1.0)));
		Assert.assertTrue(Algebraic.isIdentity(1, new ReshapeProducer(shape(1, 1), c(1.0))));

		Assert.assertFalse(Algebraic.isIdentity(1, c(0.5)));
		Assert.assertFalse(Algebraic.isIdentity(1, c(Math.nextUp(1.0))));
		Assert.assertFalse(Algebraic.isIdentity(1, cp(pack(1.0))));
		Assert.assertFalse(Algebraic.isIdentity(1, null));
	}

	/**
	 * Repeating a constant gives a constant of the repeated shape, whether it is repeated directly
	 * or through a {@link ReshapeProducer} over it.
	 */
	@Test(timeout = 30000)
	public void repeatKeepsTheConstantOfAReshape() {
		CollectionProducer repeated = repeat(3, new ReshapeProducer(shape(2, 2), c(2.5).repeat(4)));
		assertConstant(2.5, repeated);
		Assert.assertEquals(repeat(3, cp(new PackedCollection(shape(2, 2)))).getShape(), repeated.getShape());

		double[] values = repeated.evaluate().toArray();
		Assert.assertEquals(12, values.length);
		for (double value : values) Assert.assertEquals(2.5, value, 0.0);
	}

	/**
	 * Repeating an epsilon gives an epsilon of the repeated shape, whether it is repeated directly or
	 * through a {@link ReshapeProducer} over it, rather than the zero its nominal value would give.
	 */
	@Test(timeout = 30000)
	public void repeatKeepsAnEpsilon() {
		TraversalPolicy expected = repeat(3, cp(new PackedCollection(shape(2, 2)))).getShape();

		for (Producer<?> epsilon : List.<Producer<?>>of(
				new EpsilonConstantComputation(shape(2, 2)),
				new ReshapeProducer(shape(2, 2), new EpsilonConstantComputation(shape(4))))) {
			CollectionProducer repeated = repeat(3, epsilon);
			Assert.assertTrue(repeated instanceof EpsilonConstantComputation);
			Assert.assertEquals(expected, repeated.getShape());
		}
	}

	/**
	 * A {@link ReshapeProducer} reports the constant of the producer it reshapes, and none when that
	 * producer has none.
	 */
	@Test(timeout = 30000)
	public void reshapeKeepsTheConstant() {
		assertConstant(2.5, new ReshapeProducer(shape(2, 2), c(2.5).repeat(4)));
		Assert.assertFalse(Algebraic.getConstant(
				new ReshapeProducer(shape(2, 2), cp(new PackedCollection(shape(4))))).isPresent());
	}

	/**
	 * A {@link ReshapeProducer} whose explicit shape carries an ordering of its own reports no
	 * constant, even when the producer it reshapes is one.
	 */
	@Test(timeout = 30000)
	public void orderedReshapeReportsNoConstant() {
		TraversalPolicy reversed = shape(4).withOrder(SplitIndexTraversalOrdering.of(3, 2, 1, 0));
		Assert.assertFalse(Algebraic.getConstant(new ReshapeProducer(reversed, c(2.5).repeat(4))).isPresent());
	}

	/**
	 * A {@link ReshapeProducer} is the identity its producer is, but one whose explicit shape carries
	 * an ordering of its own reads the entries from other positions: the identity with its columns
	 * exchanged is not classified as an identity, diagonal or row-monomial matrix, so a product with
	 * it is not folded into the operand. Zeros read in another order are still zeros.
	 */
	@Test(timeout = 30000)
	public void orderedReshapeReportsNoMatrixStructure() {
		TraversalPolicy exchanged = shape(2, 2).withOrder(SplitIndexTraversalOrdering.of(1, 0, 3, 2));
		ReshapeProducer plain = new ReshapeProducer(shape(2, 2), identity(2));
		ReshapeProducer ordered = new ReshapeProducer(exchanged, identity(2));

		Assert.assertTrue(Algebraic.isIdentity(2, plain));
		Assert.assertTrue(Algebraic.isDiagonal(2, plain));

		Assert.assertFalse(Algebraic.isIdentity(2, ordered));
		Assert.assertFalse(Algebraic.isDiagonal(2, ordered));
		Assert.assertFalse(Algebraic.isRowMonomial(ordered));
		Assert.assertFalse(Algebraic.getDiagonalScalar(2, ordered).isPresent());

		CollectionProducer operand = cp(pack(1.0, 2.0, 3.0, 4.0)).reshape(2, 2);
		Assert.assertNotSame(operand, matmul(ordered, operand));

		Assert.assertTrue(Algebraic.isZero(new ReshapeProducer(exchanged, zeros(shape(2, 2)))));
		assertConstant(0.0, new ReshapeProducer(exchanged, zeros(shape(2, 2))));
	}

	/**
	 * Asserts that a value is known to be exactly one constant.
	 *
	 * @param expected the constant
	 * @param value    the value to check
	 */
	private void assertConstant(double expected, Object value) {
		OptionalDouble constant = Algebraic.getConstant(value);
		Assert.assertTrue(constant.isPresent());
		Assert.assertEquals(expected, constant.getAsDouble(), 0.0);
	}
}
