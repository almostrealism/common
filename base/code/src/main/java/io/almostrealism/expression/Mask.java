/*
 * Copyright 2025 Michael Murray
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

package io.almostrealism.expression;

import io.almostrealism.code.ExpressionAssignment;
import io.almostrealism.collect.CollectionExpression;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.sequence.IndexValues;

import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;

/**
 * A mask expression that evaluates to a value when a boolean condition is true,
 * and to zero otherwise.
 *
 * <p>This is a specialised {@link Conditional} where the negative branch is always
 * {@code 0}. It is generated automatically by {@link Conditional#create} when one
 * branch is a zero constant, providing a simpler representation for gating patterns.</p>
 *
 * @param <T> the numeric type of the masked value
 */
public class Mask<T extends Number> extends Conditional<T> {
	/**
	 * Constructs a mask expression that returns {@code value} when {@code mask} is true
	 * and zero otherwise.
	 *
	 * @param mask  the boolean guard expression
	 * @param value the expression returned when the mask is true
	 */
	protected Mask(Expression<Boolean> mask, Expression<T> value) {
		super(value.getType(), mask, (Expression) value, (Expression) new IntegerConstant(0));
	}

	public Expression<Boolean> getMask() { return (Expression<Boolean>) getChildren().get(0); }
	public Expression<T> getMaskedValue() { return (Expression<T>) getChildren().get(1); }

	/**
	 * {@inheritDoc}
	 *
	 * <p>A mask is zero when its condition is known not to hold, or its masked value is known
	 * to be zero, even when the other is not known.</p>
	 */
	@Override
	public boolean isKnownZero(IndexValues values) {
		return getMask().isKnownZero(values) || getMaskedValue().isKnownZero(values);
	}

	/**
	 * Returns an expression gated by this mask's guard, with the given value in place
	 * of the masked value.
	 *
	 * @param value the expression returned when the mask is true
	 * @param <V>   the numeric type of the value
	 * @return the simplified masked expression
	 */
	public <V> Expression<V> withMaskedValue(Expression<V> value) {
		return Mask.of(getMask(), value);
	}

	/**
	 * Assigns to the masked value, which is the only branch of a mask that can be an
	 * assignment target. Whether the assignment is supported is decided by the masked
	 * value itself.
	 *
	 * @param exp the expression to assign
	 * @return the assignment to the masked value
	 * @throws UnsupportedOperationException if the masked value is not an assignment target
	 */
	@Override
	public ExpressionAssignment<T> assign(Expression exp) {
		return getMaskedValue().assign(exp);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>A write to a mask lands in the target of its masked value, the same element
	 * {@link #assign(Expression)} assigns to.</p>
	 */
	@Override
	public Expression<T> getAssignmentTarget() {
		return getMaskedValue().getAssignmentTarget();
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>A mask is {@code condition ? value : 0}, so its derivative is
	 * {@code condition ? d(value)/dx : 0}: the derivative of the masked value, gated by the same
	 * guard. The guard is treated as independent of the target (as in {@link Conditional#delta},
	 * the measure-zero boundary where the condition flips is not differentiated), so the mask is
	 * re-applied element by element to the derivative through
	 * {@link CollectionExpression#masked(Expression)}.</p>
	 *
	 * <p>Re-applying the guard is essential: dropping it would carry the masked value's derivative
	 * into every element, including those the condition switches off. Because a {@link Mask} is
	 * produced automatically whenever a {@link Conditional} has a literal-zero branch — and a
	 * {@link io.almostrealism.collect.DiagonalCollectionExpression} is a diagonal of such masks —
	 * an unguarded derivative corrupts the Jacobian of any zero-branch conditional and the nested
	 * delta of any element-wise op. Masking only zeroes entries, so the sparse single-column
	 * structure a masked reference relies on is preserved; see {@code masked}.</p>
	 */
	@Override
	public CollectionExpression delta(CollectionExpression target) {
		return getMaskedValue().delta(target).masked(getMask());
	}

	@Override
	public Expression simplify(KernelStructureContext context, int depth) {
		if (getMaskedValue().doubleValue().orElse(0.0) == 1.0) {
			// Attempting normal simplification here causes infinite regress,
			// as this Expression is functionally equivalent to its first argument
			return Mask.of(getMask().simplify(context, depth + 1), getMaskedValue());
		}

		return super.simplify(context, depth);
	}

	@Override
	public Expression<T> recreate(List<Expression<?>> children) {
		return Mask.of((Expression<Boolean>) children.get(0), (Expression<T>) children.get(1));
	}

	@Override
	public boolean isMasked() { return true; }

	/**
	 * {@inheritDoc}
	 *
	 * <p>A mask compared against the constant it masks reduces to the mask itself. Integral
	 * values are compared exactly, so distinct {@code long} values that share a
	 * floating-point representation are never treated as equal.</p>
	 */
	@Override
	public Optional<Expression<?>> equalityWith(Expression<?> other) {
		OptionalLong maskedLong = getMaskedValue().longValue();
		OptionalLong valueLong = other.longValue();

		if (maskedLong.isPresent() && valueLong.isPresent()) {
			return maskedLong.getAsLong() == valueLong.getAsLong() ?
					Optional.of(this) : Optional.empty();
		}

		OptionalDouble masked = getMaskedValue().doubleValue();
		OptionalDouble value = other.doubleValue();

		if (masked.isPresent() && value.isPresent() && masked.getAsDouble() == value.getAsDouble()) {
			return Optional.of(this);
		}

		return Optional.empty();
	}

	/**
	 * Creates a mask expression, applying constant-folding and zero-value short-circuits.
	 *
	 * <p>If the mask is statically true the value is returned unchanged; if false a zero
	 * constant is returned. If the value is already zero a zero constant is returned.</p>
	 *
	 * @param mask  the boolean guard expression
	 * @param value the expression returned when the mask is true
	 * @param <T>   the numeric type of the value
	 * @return the simplified expression
	 */
	public static <T> Expression<T> of(Expression<Boolean> mask, Expression<T> value) {
		Optional<Boolean> b = mask.booleanValue();

		if (b.isPresent()) {
			if (b.get()) {
				return value;
			} else {
				return (Expression) new IntegerConstant(0);
			}
		} else if (value.doubleValue().orElse(1) == 0) {
			return value.isFP() ? (Expression) new DoubleConstant(0.0) :
					(Expression) new IntegerConstant(0);
		} else {
			return new Mask(mask, value);
		}
	}
}