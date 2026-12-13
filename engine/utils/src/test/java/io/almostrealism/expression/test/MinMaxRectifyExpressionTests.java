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
import io.almostrealism.collect.CollectionExpression;
import io.almostrealism.collect.ConstantCollectionExpression;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.expression.Cast;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.InstanceReference;
import io.almostrealism.expression.Max;
import io.almostrealism.expression.Min;
import io.almostrealism.expression.Rectify;
import io.almostrealism.lang.LanguageOperations;
import io.almostrealism.lang.LanguageOperationsStub;
import io.almostrealism.scope.ArrayVariable;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;

/**
 * Pins the behavior of the clamping expressions {@link Max}, {@link Min}, and the
 * rectified-linear specialisation {@link Rectify}.
 *
 * <p>Each folds constant operands to the {@link Math#max}/{@link Math#min} result, renders
 * through the language {@code max}/{@code min} call, evaluates with the matching {@link Math}
 * operation, and reports a bound derived from the operand bounds. {@link Max#of} additionally
 * promotes {@code max(x, 0)} to a {@link Rectify}.</p>
 */
public class MinMaxRectifyExpressionTests extends TestSuiteBase implements ExpressionFeatures {
	/** Language operations used to render expressions to source. */
	private static final LanguageOperations lang = new LanguageOperationsStub();

	/** {@link Max#of} over two constants folds to the larger; over one operand returns that operand's value. */
	@Test(timeout = 30000)
	public void maxFoldsConstants() {
		Assert.assertEquals(5.0, Max.of(e(3.0), e(5.0)).doubleValue().getAsDouble(), 0.0);
		Assert.assertEquals(4.0, Max.of(e(4.0)).doubleValue().getAsDouble(), 0.0);
	}

	/** {@link Max#of} rejects an empty operand list. */
	@Test(timeout = 30000)
	public void maxRejectsNoOperands() {
		try {
			Max.of();
			Assert.fail("expected IllegalArgumentException");
		} catch (IllegalArgumentException expected) {
			// max requires at least one operand
		}
	}

	/** A zero operand promotes {@code max(x, 0)} to a {@link Rectify} in either operand order. */
	@Test(timeout = 30000)
	public void maxOfZeroPromotesToRectify() {
		Expression<Double> x = kernel().toDouble();
		Assert.assertTrue(Max.of(x, e(0.0)) instanceof Rectify);
		Assert.assertTrue(Max.of(e(0.0), x) instanceof Rectify);
	}

	/** A non-constant {@link Max} renders as a {@code max} call, evaluates via {@link Math#max}, and bounds by the larger operand bound. */
	@Test(timeout = 30000)
	public void maxBuildsNodeWithBounds() {
		Expression a = kernel().imod(4);
		Expression b = kernel().imod(6);
		Expression<Double> node = Max.of(a, b);

		Assert.assertTrue(node instanceof Max);
		Assert.assertTrue(node.getExpression(lang).startsWith("max("));
		Assert.assertEquals(Math.max(3.0, 5.0), node.evaluate(3.0, 5.0).doubleValue(), 0.0);
		Assert.assertEquals(5, node.upperBound(null).orElseThrow());
	}

	/** {@link Min#of} over two constants folds to the smaller. */
	@Test(timeout = 30000)
	public void minFoldsConstants() {
		Assert.assertEquals(3.0, Min.of(e(3.0), e(5.0)).doubleValue().getAsDouble(), 0.0);
		Assert.assertEquals(-2.0, Min.of(e(-2.0), e(7.0)).doubleValue().getAsDouble(), 0.0);
	}

	/** A non-constant {@link Min} renders as a {@code min} call, evaluates via {@link Math#min}, and bounds by the smaller operand bound. */
	@Test(timeout = 30000)
	public void minBuildsNodeWithBounds() {
		Expression a = kernel().imod(4);
		Expression b = kernel().imod(6);
		Expression node = Min.of(a, b);

		Assert.assertTrue(node instanceof Min);
		Assert.assertTrue(node.getExpression(lang).startsWith("min("));
		Assert.assertEquals(Math.min(3.0, 5.0), node.evaluate(3.0, 5.0).doubleValue(), 0.0);
		Assert.assertEquals(3, node.upperBound(null).orElseThrow());
	}

	/**
	 * {@link Max#of} over an integer and a floating-point operand converts the integer
	 * operand to floating point, in either operand order, so the rendered {@code max} call
	 * never mixes argument types.
	 */
	@Test(timeout = 30000)
	public void maxAlignsMixedOperandTypes() {
		Expression index = kernel().imod(4);
		Expression value = e(2.5);
		assertOperandsFloatingPoint(Max.of(index, value));
		assertOperandsFloatingPoint(Max.of(value, index));
	}

	/**
	 * {@link Min#of} over an integer and a floating-point operand converts the integer
	 * operand to floating point, in either operand order, exactly as {@link Max#of} does.
	 * Before {@link Min} and {@link Max} shared one implementation, {@link Min} kept the
	 * mixed types and rendered an ambiguous {@code min(int, double)} call.
	 */
	@Test(timeout = 30000)
	public void minAlignsMixedOperandTypes() {
		Expression index = kernel().imod(4);
		Expression value = e(2.5);
		assertOperandsFloatingPoint(Min.of(index, value));
		assertOperandsFloatingPoint(Min.of(value, index));
	}

	/** Operands that already share a type are left unconverted by both {@link Max} and {@link Min}. */
	@Test(timeout = 30000)
	public void matchingOperandTypesAreUnchanged() {
		Expression a = kernel().imod(4);
		Expression b = kernel().imod(6);
		Assert.assertSame(a, ((Max) Max.of(a, b)).getLeft());
		Assert.assertSame(b, ((Max) Max.of(a, b)).getRight());
		Assert.assertSame(a, ((Min) Min.of(a, b)).getLeft());
		Assert.assertSame(b, ((Min) Min.of(a, b)).getRight());

		Expression rectified = Rectify.of(kernel().imod(4));
		Assert.assertFalse(((Max) rectified).getLeft().isFP());
		Assert.assertFalse(((Max) rectified).getRight().isFP());
	}

	/** {@link Max#of} over three operands chains into nested {@link Max} nodes and folds three constants. */
	@Test(timeout = 30000)
	public void maxChainsMultipleOperands() {
		Expression a = kernel().imod(4);
		Expression b = kernel().imod(6);
		Expression c = kernel().imod(8);
		Expression<Double> node = Max.of(a, b, c);
		Assert.assertTrue(node instanceof Max);
		Assert.assertTrue(((Max) node).getLeft() instanceof Max);
		Assert.assertEquals(9.0, Max.of(e(2.0), e(9.0), e(4.0)).doubleValue().getAsDouble(), 0.0);
	}

	/**
	 * Regenerating a {@link Max} or {@link Min} with new children rebuilds through the factory, so
	 * constant children fold and a zero child promotes {@link Max} to {@link Rectify};
	 * any child count other than two is rejected.
	 */
	@Test(timeout = 30000)
	public void recreateRebuildsThroughFactory() {
		Expression a = kernel().imod(4);
		Expression b = kernel().imod(6);
		Expression<Double> max = Max.of(a, b);
		Expression min = Min.of(a, b);

		Assert.assertEquals(7.0, max.generate(List.of(e(7.0), e(1.0))).doubleValue().getAsDouble(), 0.0);
		Assert.assertEquals(1.0, min.generate(List.of(e(7.0), e(1.0))).doubleValue().getAsDouble(), 0.0);
		Assert.assertTrue(max.generate(List.of(kernel().toDouble(), e(0.0))) instanceof Rectify);
		Assert.assertTrue(min.generate(List.of(kernel().imod(8), kernel().imod(6))) instanceof Min);

		assertRecreateRejects(max, List.of(e(1.0)));
		assertRecreateRejects(min, List.of(e(1.0), e(2.0), e(3.0)));
	}

	/**
	 * Aligning mixed operand types wraps the integer operand in a widening {@link Cast}, which
	 * must keep the operand's bound: a {@link Min} or {@link Max} over a bounded integer and a
	 * bounded floating-point operand still reports the bound derived from both.
	 */
	@Test(timeout = 30000)
	public void mixedOperandTypesKeepBounds() {
		Expression index = kernel().imod(4);
		Expression value = kernel().imod(6).toDouble();
		Assert.assertEquals(3, Min.of(index, value).upperBound(null).orElseThrow());
		Assert.assertEquals(3, Min.of(value, index).upperBound(null).orElseThrow());
		Assert.assertEquals(5, Max.of(index, value).upperBound(null).orElseThrow());
		Assert.assertEquals(5, Max.of(value, index).upperBound(null).orElseThrow());
	}

	/**
	 * A widening {@link Cast} reports the bounds of its operand; a narrowing to {@code int}
	 * reports no bound at all when either operand bound does not fit in an {@code int}, because
	 * an out-of-range value wraps and can land anywhere in the {@code int} range.
	 */
	@Test(timeout = 30000)
	public void castPropagatesBounds() {
		Expression<Double> widened = kernel().imod(4).toDouble();
		Assert.assertTrue(widened instanceof Cast);
		Assert.assertEquals(3, widened.upperBound(null).orElseThrow());
		Assert.assertEquals(0, widened.lowerBound(null).orElseThrow());

		Expression<?> wide = kernel().imod(5_000_000_000L);
		Assert.assertEquals(4_999_999_999L, wide.upperBound(null).orElseThrow());
		Expression<Integer> narrowed = Cast.of(Integer.class, Cast.INT_NAME, wide);
		Assert.assertTrue(narrowed instanceof Cast);
		Assert.assertTrue(narrowed.upperBound(null).isEmpty());
		Assert.assertTrue(narrowed.lowerBound(null).isEmpty());

		Expression<Long> widenedLong = Cast.of(Long.class, Cast.LONG_NAME, wide);
		Assert.assertEquals(4_999_999_999L, widenedLong.upperBound(null).orElseThrow());
		Assert.assertEquals(0, widenedLong.lowerBound(null).orElseThrow());

		Expression<Integer> fitting = Cast.of(Integer.class, Cast.INT_NAME, kernel().imod(4).toDouble());
		Assert.assertTrue(fitting instanceof Cast);
		Assert.assertEquals(3, fitting.upperBound(null).orElseThrow());
		Assert.assertEquals(0, fitting.lowerBound(null).orElseThrow());

		Expression<?> edge = kernel().imod(Integer.MAX_VALUE + 1L);
		Assert.assertEquals(Integer.MAX_VALUE, edge.upperBound(null).orElseThrow());
		Expression<Integer> edgeNarrowed = Cast.of(Integer.class, Cast.INT_NAME, edge.toDouble());
		Assert.assertEquals(Integer.MAX_VALUE, edgeNarrowed.upperBound(null).orElseThrow());
		Assert.assertEquals(0, edgeNarrowed.lowerBound(null).orElseThrow());
	}

	/**
	 * A cast to floating point rounds an operand bound that is not representable outward, so the
	 * bound still holds for the rounded values: under FP32 the cast renders as {@code float}, and
	 * {@code 2^24 + 1} rounds to a neighbouring {@code float}. A bound that would round past the
	 * {@code long} range, such as one near {@link Long#MAX_VALUE}, is dropped rather than kept.
	 */
	@Test(timeout = 30000)
	public void floatingPointCastRoundsBoundsOutward() {
		long unrepresentable = (1L << 24) + 1;
		Expression<?> index = kernel().imod(unrepresentable + 1);
		Assert.assertEquals(unrepresentable, index.upperBound(null).orElseThrow());
		Expression<Double> widened = index.toDouble();
		Assert.assertEquals(unrepresentable + 1, widened.upperBound(null).orElseThrow());
		Assert.assertEquals(0, widened.lowerBound(null).orElseThrow());

		Expression<?> negated = kernel().imod(2).subtract((Expression) index);
		Assert.assertEquals(-unrepresentable, negated.lowerBound(null).orElseThrow());
		Expression<Double> widenedNegated = negated.toDouble();
		Assert.assertEquals(-unrepresentable - 1, widenedNegated.lowerBound(null).orElseThrow());
		Assert.assertEquals(1, widenedNegated.upperBound(null).orElseThrow());

		Expression<?> exact = kernel().imod((1L << 40) + 1);
		Assert.assertEquals(1L << 40, exact.toDouble().upperBound(null).orElseThrow());

		Expression huge = kernel().imod(Long.MAX_VALUE);
		Assert.assertEquals(Long.MAX_VALUE - 1, huge.upperBound(null).orElseThrow());
		Assert.assertTrue(huge.toDouble().upperBound(null).isEmpty());
		Assert.assertEquals(0, huge.toDouble().lowerBound(null).orElseThrow());
		Assert.assertTrue(Max.of(huge, e(1.5)).upperBound(null).isEmpty());
	}

	/**
	 * Widening a truncating {@link Cast} keeps the truncation: {@code (double) (int) v} must not
	 * collapse to {@code (double) v}, so a mixed {@link Min}/{@link Max} whose integer operand is
	 * itself a cast still compares the truncated value. Casts that do not lose the truncation
	 * still flatten.
	 */
	@Test(timeout = 30000)
	public void widenedTruncationIsNotFlattened() {
		ArrayVariable<Double> values = new ArrayVariable<>(Double.class, "v", e(8));
		Expression<Double> value = new InstanceReference<>(values, e(0), e(0));
		Expression<Integer> truncated = Cast.of(Integer.class, Cast.INT_NAME, value);
		Assert.assertTrue(truncated instanceof Cast);

		Expression<Double> widened = Cast.of(Double.class, Cast.FP_NAME, truncated);
		Assert.assertTrue(widened instanceof Cast);
		Assert.assertSame(truncated, widened.getChildren().get(0));

		Expression<Long> longOfInt = Cast.of(Long.class, Cast.LONG_NAME, truncated);
		Assert.assertSame(truncated, longOfInt.getChildren().get(0));

		Expression<Double> other = new InstanceReference<>(values, e(1), e(1));
		Expression integerOperand = truncated;
		for (Expression<?> node : List.of(Min.of(integerOperand, other), Max.of(other, integerOperand))) {
			Expression<?> operand = node.getChildren().stream()
					.filter(c -> c != other).findFirst().orElseThrow();
			Assert.assertTrue(operand instanceof Cast);
			Assert.assertSame(truncated, operand.getChildren().get(0));
		}

		Assert.assertSame(value, Cast.of(Integer.class, Cast.INT_NAME, truncated).getChildren().get(0));
		Expression<Long> asLong = Cast.of(Long.class, Cast.LONG_NAME, value);
		Assert.assertSame(value, Cast.of(Integer.class, Cast.INT_NAME, asLong).getChildren().get(0));
		Expression<Double> asDouble = Cast.of(Double.class, Cast.FP_NAME, truncated);
		Assert.assertSame(value, Cast.of(Integer.class, Cast.INT_NAME, asDouble).getChildren().get(0));
	}

	/**
	 * A {@link Min} or {@link Max} over a mixed integer and floating-point pair remains
	 * differentiable after its integer operand is widened: the widening {@link Cast} passes the
	 * operand derivative through, and a narrowing {@link Cast} has a zero derivative.
	 */
	@Test(timeout = 30000)
	public void mixedOperandTypesRemainDifferentiable() {
		TraversalPolicy shape = new TraversalPolicy(3);
		ArrayVariable<Integer> counts = new ArrayVariable<>(Integer.class, "n", e(8));
		ArrayVariable<Double> values = new ArrayVariable<>(Double.class, "v", e(8));
		Expression count = new InstanceReference<>(counts, e(0), e(0));
		Expression<Double> value = new InstanceReference<>(values, e(0), e(0));

		assertZeroDelta(Min.of(count, value).delta(constantZero(shape)), shape);
		assertZeroDelta(Max.of(value, count).delta(constantZero(shape)), shape);
		assertZeroDelta(count.toDouble().delta(constantZero(shape)), shape);
		assertZeroDelta(value.toInt().delta(constantZero(shape)), shape);
	}

	/**
	 * Differentiating with respect to the cast operand itself separates the two {@link Cast}
	 * derivatives: a cast to floating point passes the operand derivative (one) through, while a
	 * truncating cast is piecewise constant and has a zero derivative.
	 */
	@Test(timeout = 30000)
	public void castDeltaFollowsOperandOnlyWhenFloatingPoint() {
		TraversalPolicy shape = new TraversalPolicy(3);
		ArrayVariable<Integer> counts = new ArrayVariable<>(Integer.class, "n", e(8));
		ArrayVariable<Double> values = new ArrayVariable<>(Double.class, "v", e(8));
		Expression count = new InstanceReference<>(counts, e(0), e(0));
		Expression<Double> value = new InstanceReference<>(values, e(0), e(0));

		CollectionExpression<?> widened = count.toDouble()
				.delta(new ConstantCollectionExpression(shape, count));
		CollectionExpression<?> truncated = Cast.of(Integer.class, Cast.INT_NAME, value)
				.delta(new ConstantCollectionExpression(shape, value));

		Assert.assertEquals(shape.getTotalSize(), widened.getShape().getTotalSize());
		for (int i = 0; i < shape.getTotalSize(); i++) {
			Assert.assertEquals(1.0, widened.getValueAt(e(i)).doubleValue().getAsDouble(), 0.0);
		}

		assertZeroDelta(truncated, shape);
	}

	/**
	 * Asserts that the given derivative has the given shape and is zero at every position.
	 *
	 * @param delta the derivative to check
	 * @param shape the expected shape
	 */
	private void assertZeroDelta(CollectionExpression<?> delta, TraversalPolicy shape) {
		Assert.assertEquals(shape.getTotalSize(), delta.getShape().getTotalSize());
		for (int i = 0; i < shape.getTotalSize(); i++) {
			Assert.assertEquals(0.0, delta.getValueAt(e(i)).doubleValue().getAsDouble(), 0.0);
		}
	}

	/**
	 * Asserts that both operands of the given binary clamp are floating point.
	 *
	 * @param node a {@link Max} or {@link Min} node
	 */
	private static void assertOperandsFloatingPoint(Expression<?> node) {
		Assert.assertEquals(2, node.getChildren().size());
		Assert.assertTrue(node.getChildren().get(0).isFP());
		Assert.assertTrue(node.getChildren().get(1).isFP());
	}

	/**
	 * Asserts that recreating the given node from the given children is rejected.
	 *
	 * @param node     the node to recreate
	 * @param children a child list of the wrong size
	 */
	private static void assertRecreateRejects(Expression<?> node, List<Expression<?>> children) {
		try {
			node.generate(children);
			Assert.fail("expected UnsupportedOperationException");
		} catch (UnsupportedOperationException expected) {
			// only two operands are supported
		}
	}

	/** {@link Rectify#of} folds a constant to {@code max(x, 0)} and clamps a negative constant to zero. */
	@Test(timeout = 30000)
	public void rectifyFoldsConstants() {
		Assert.assertEquals(5.0, Rectify.of(e(5.0)).doubleValue().getAsDouble(), 0.0);
		Assert.assertEquals(0.0, Rectify.of(e(-2.0)).doubleValue().getAsDouble(), 0.0);
	}

	/** A non-constant {@link Rectify} is a {@link Max} against zero and evaluates as a rectifier does. */
	@Test(timeout = 30000)
	public void rectifyBuildsNode() {
		Expression<Double> node = Rectify.of(kernel().toDouble());
		Assert.assertTrue(node instanceof Rectify);
		Assert.assertTrue(node instanceof Max);
		Assert.assertEquals(3.0, node.evaluate(3.0, 0.0).doubleValue(), 0.0);
		Assert.assertEquals(0.0, node.evaluate(-3.0, 0.0).doubleValue(), 0.0);
	}
}
