/*
 * Copyright 2024 Michael Murray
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

package io.almostrealism.collect;

import io.almostrealism.code.ArgumentProvider;
import io.almostrealism.expression.BooleanConstant;
import io.almostrealism.expression.Conditional;
import io.almostrealism.expression.Expression;
import io.almostrealism.relation.Delegated;

import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * A {@link TraversalOrdering} that composes two orderings by applying one after the other.
 *
 * <p>When {@link #indexOf(Expression)} is called, the inner {@code order} is applied first
 * to remap the input index, and then the result is passed to the {@code delegate} ordering.
 * This allows traversal orderings to be chained with {@link TraversalOrdering#compose}.</p>
 */
public class DelegatedTraversalOrdering implements TraversalOrdering, Delegated<TraversalOrdering> {
	/** The first ordering to apply. */
	private final TraversalOrdering order;

	/** The second ordering to apply after the first. */
	private final TraversalOrdering delegate;

	/**
	 * Creates a composed ordering that applies {@code order} and then {@code delegate}.
	 *
	 * @param order    the first ordering
	 * @param delegate the second ordering applied to the result of the first
	 */
	public DelegatedTraversalOrdering(TraversalOrdering order, TraversalOrdering delegate) {
		this.order = order;
		this.delegate = delegate;
	}

	/**
	 * Returns the first (inner) ordering applied by this composition.
	 *
	 * @return the first traversal ordering
	 */
	public TraversalOrdering getOrder() {
		return order;
	}

	/** {@inheritDoc} Returns the second (outer) ordering applied by this composition. */
	@Override
	public TraversalOrdering getDelegate() {
		return delegate;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Returns {@code delegate.indexOf(order.indexOf(idx))}. A negative position from the first
	 * ordering is an absent element: it is returned as it is, and the second ordering is never
	 * asked to map it, since doing so would read its index table out of bounds or turn the absent
	 * element into a stored one. A position known to be negative is returned directly, one that
	 * cannot be negative is mapped directly, and any other is guarded by a {@link Conditional} on
	 * its sign, so generated code consults the second ordering only for a position that exists.</p>
	 */
	@Override
	public Expression<Integer> indexOf(Expression<Integer> idx) {
		Expression<Integer> position = order.indexOf(idx);
		if (position.upperBound(null).orElse(0) < 0) return position;

		Expression<Integer> mapped = getDelegate().indexOf(position);
		if (!position.isPossiblyNegative()) return mapped;

		return (Expression<Integer>) Conditional.of(position.greaterThanOrEqual(0), mapped, position);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>A logical index is a member when the first ordering gives it a position and the
	 * second ordering gives that position a position in turn. When the first position is
	 * known to be negative, the index is not a member and the second ordering is never
	 * asked about it. Otherwise the second test is the positive branch of a {@link Conditional}
	 * on the first, not a conjunction, whose operands generated code evaluates all of: the
	 * second test is evaluated only for a position that exists.</p>
	 */
	@Override
	public Expression<Boolean> containsIndex(Expression<Integer> index) {
		Expression<Integer> position = order.indexOf(index);
		if (position.upperBound(null).orElse(0) < 0) return new BooleanConstant(false);

		return Conditional.of(order.containsIndex(index),
				getDelegate().containsIndex(position), new BooleanConstant(false));
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Every physical position of the composition is one the second ordering produces, so the
	 * composition addresses the backing memory of the second ordering.</p>
	 */
	@Override
	public OptionalInt getLength() {
		return getDelegate().getLength();
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The composition is defined over an index when the first ordering is, and gives it a
	 * position the second ordering is defined over in turn: when the second ordering has a limit
	 * (an {@link #getIndexCount() index count}, or a fixed {@link #getLength() length} its
	 * positions stay below), only the leading indices of the first ordering whose positions are
	 * {@link #getIndexCountWithin(int) within} that limit are counted. Without one, the
	 * composition is defined over what the first ordering is defined over.</p>
	 */
	@Override
	public OptionalInt getIndexCount() {
		OptionalInt length = getDelegate().getLength();
		return countThrough(length.isPresent()
				? getDelegate().getIndexCountWithin(length.getAsInt())
				: getDelegate().getIndexCount());
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The positions of the composition are those of the second ordering, so the indices of the
	 * second ordering with positions within {@code positions} limit which indices of the first
	 * are counted.</p>
	 */
	@Override
	public OptionalInt getIndexCountWithin(int positions) {
		return countThrough(getDelegate().getIndexCountWithin(positions));
	}

	/**
	 * Returns the number of leading indices of the first ordering whose positions are among the
	 * given number of leading indices of the second.
	 *
	 * @param reach the leading indices of the second ordering that may be used, or empty for all
	 * @return the number of leading indices of the composition counted, or empty if unlimited
	 */
	private OptionalInt countThrough(OptionalInt reach) {
		return reach.isPresent() ? order.getIndexCountWithin(reach.getAsInt()) : order.getIndexCount();
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The first ordering maps each logical element of the matrix to a position that the
	 * second ordering then maps to memory. The transpose reads the same elements, so it is the
	 * transpose of the first ordering followed by the same second ordering. When the first
	 * ordering cannot describe its transpose, neither can the composition.</p>
	 */
	@Override
	public Optional<TraversalOrdering> transpose(int rows, int cols) {
		return order.transpose(rows, cols).map(t -> t.compose(getDelegate()));
	}

	/** {@inheritDoc} Binds both of the composed orderings. */
	@Override
	public TraversalOrdering bind(ArgumentProvider provider) {
		TraversalOrdering first = order.bind(provider);
		TraversalOrdering second = getDelegate().bind(provider);
		return first == order && second == getDelegate() ? this : new DelegatedTraversalOrdering(first, second);
	}

	/** {@inheritDoc} Binding the composition binds both of the composed orderings. */
	@Override
	public int getArgumentCount() {
		return order.getArgumentCount() + getDelegate().getArgumentCount();
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The composition is identified by the signatures of both orderings, and has none
	 * unless both of them do.</p>
	 */
	@Override
	public String signature() {
		String first = order.signature();
		String second = getDelegate().signature();
		return first == null || second == null ? null : "(" + first + ")->(" + second + ")";
	}

	/**
	 * Returns {@code true} if the other object is a {@link DelegatedTraversalOrdering} composing
	 * equal orderings in the same order, so that a composition built again for the same layout
	 * (as a view's ordering is, each time a view of the same region is created) is equal to the
	 * first.
	 *
	 * @param obj the object to compare with
	 * @return {@code true} if both compositions apply equal orderings in the same order
	 */
	@Override
	public boolean equals(Object obj) {
		if (obj == this) return true;
		if (!(obj instanceof DelegatedTraversalOrdering)) return false;

		DelegatedTraversalOrdering other = (DelegatedTraversalOrdering) obj;
		return order.equals(other.order) && getDelegate().equals(other.getDelegate());
	}

	/** {@inheritDoc} Consistent with {@link #equals(Object)}. */
	@Override
	public int hashCode() {
		return Objects.hash(order, getDelegate());
	}
}
