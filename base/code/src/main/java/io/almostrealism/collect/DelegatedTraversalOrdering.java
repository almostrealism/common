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
import io.almostrealism.expression.IntegerConstant;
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
	private TraversalOrdering order;

	/** The second ordering to apply after the first. */
	private TraversalOrdering delegate;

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
	 * <p>Returns {@code delegate.indexOf(order.indexOf(idx))} for an index the first ordering
	 * gives a position, and the first ordering's negative position for an absent element, so
	 * the element stays absent rather than being mapped by the second ordering (a shift would
	 * make it a valid position). When the position is known to be negative, it is returned and
	 * the second ordering is not consulted at all; when it is known to be non-negative, the
	 * second ordering's position is returned without a test. Otherwise the choice is made when
	 * the index is known, and the second ordering is asked only about an
	 * {@link #existingPosition(Expression) existing position}, so a lookup never reads its
	 * index table out of bounds even where generated code computes both choices.</p>
	 */
	@Override
	public Expression<Integer> indexOf(Expression<Integer> idx) {
		Expression<Integer> position = order.indexOf(idx);
		if (position.upperBound(null).orElse(0) < 0) return position;

		Expression<Integer> mapped = getDelegate().indexOf(existingPosition(idx));
		if (position.lowerBound(null).orElse(-1) >= 0) return mapped;
		return (Expression<Integer>) Conditional.of(position.greaterThanOrEqual(0), mapped, position);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>A logical index is a member when the first ordering gives it a position and the
	 * second ordering gives that position a position in turn. When the first position is
	 * known to be negative, the index is not a member and the second ordering is never
	 * asked about it. Otherwise both tests are combined with a conjunction, and the second
	 * ordering is asked only about an {@link #existingPosition(Expression) existing position},
	 * so its test is safe to evaluate whether or not the first one holds.</p>
	 */
	@Override
	public Expression<Boolean> containsIndex(Expression<Integer> index) {
		Expression<Integer> position = order.indexOf(index);
		if (position.upperBound(null).orElse(0) < 0) return new BooleanConstant(false);

		return order.containsIndex(index).and(getDelegate().containsIndex(existingPosition(index)));
	}

	/**
	 * Returns the position the first ordering gives the index when that position exists, and
	 * zero when it is negative (an absent element). The second ordering is only ever asked to
	 * map this position: generated code may compute it before testing whether the element is
	 * present, and a negative position passed to a lookup would read its index table out of
	 * bounds. Whether the element is present is decided by the first position itself.
	 *
	 * @param idx the logical index
	 * @return the first ordering's position for the index, or zero where it is negative
	 */
	public Expression<Integer> existingPosition(Expression<Integer> idx) {
		Expression<Integer> position = order.indexOf(idx);
		if (position.lowerBound(null).orElse(-1) >= 0) return position;
		return (Expression<Integer>) Conditional.of(position.greaterThanOrEqual(0), position, new IntegerConstant(0));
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
	 * <p>The first ordering maps the indices to positions below its own extent, and the second
	 * ordering maps those positions, so the extent is that of the second ordering over the
	 * extent of the first.</p>
	 */
	@Override
	public long getExtent(long count) {
		return getDelegate().getExtent(order.getExtent(count));
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The composition enumerates the segments the first ordering enumerates: its members, and
	 * their segments and offsets, are those of the first ordering, and each member is stored where
	 * the second ordering maps the position the first ordering gives it. A sparse matrix whose
	 * entries are themselves stored in another order is enumerated this way. A member is stored
	 * only when the second ordering {@link TraversalOrdering#containsIndex(Expression) contains}
	 * the position the first ordering gives it, so a member the second ordering marks absent is
	 * reported as not {@link OrderingSegments#contains(Expression) contained}.</p>
	 */
	@Override
	public Optional<OrderingSegments> segments(int segmentLength) {
		return order.segments(segmentLength).map(first -> new OrderingSegments() {
			@Override
			public Expression<Integer> start(Expression<?> segment) { return first.start(segment); }

			@Override
			public Expression<Integer> length(Expression<?> segment) { return first.length(segment); }

			@Override
			public Expression<Integer> offset(Expression<?> member) { return first.offset(member); }

			@Override
			public Expression<Integer> position(Expression<?> member) {
				return getDelegate().indexOf(first.storedPosition(member));
			}

			@Override
			public Expression<Boolean> contains(Expression<?> member) {
				return first.contains(member).and(getDelegate().containsIndex(first.storedPosition(member)));
			}
		});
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
	 * equal orderings in the same order. A composition is created afresh each time a memory
	 * ordering is composed through a delegation chain, so two views reading the same memory in
	 * the same order are recognized by their parts rather than by identity.
	 *
	 * @param obj the object to compare with
	 * @return {@code true} if both compositions apply equal orderings in the same order
	 */
	@Override
	public boolean equals(Object obj) {
		if (obj == this) return true;
		if (obj == null || obj.getClass() != getClass()) return false;

		DelegatedTraversalOrdering other = (DelegatedTraversalOrdering) obj;
		return Objects.equals(order, other.order) && Objects.equals(getDelegate(), other.getDelegate());
	}

	/** {@inheritDoc} Consistent with {@link #equals(Object)}. */
	@Override
	public int hashCode() {
		return Objects.hash(order, getDelegate());
	}
}
