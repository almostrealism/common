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

package io.almostrealism.code;

import io.almostrealism.expression.Expression;
import io.almostrealism.expression.Mask;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.lang.LanguageOperations;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.scope.ReadPositions;
import io.almostrealism.scope.ScopeSettings;

/**
 * A statement that adds a value into an element of an array as one indivisible update:
 * {@code destination += value}, where concurrent updates of the same element by different
 * kernel threads all take effect.
 *
 * <p>An ordinary {@link ExpressionAssignment} of {@code destination = destination + value} is a
 * read followed by a write. When two kernel threads perform it on the same element at the same
 * time, both may read the old value, and one of the two additions is lost. That cannot happen in
 * a kernel where every thread owns the elements it writes, which is how almost every computation
 * is structured. A scatter, in which each thread owns a <em>source</em> and writes to positions
 * chosen at run time, has no such ownership, and its writes must be atomic.</p>
 *
 * <p>The statement is a property of the expression tree, not text spliced into generated code: it
 * is rendered by {@link LanguageOperations#atomicAccumulation(String, String)}, which each backend
 * implements with the indivisible update its language provides (a native atomic add, or a
 * compare-and-swap loop). A backend that cannot express one refuses to render the statement
 * rather than falling back to a read-modify-write.</p>
 *
 * <p>Because the order in which concurrent updates land is not defined, the accumulated value is
 * exact only when every partial sum is exactly representable at the precision of the destination,
 * such as integer-valued contributions whose partial sums stay within the range of exactly
 * representable integers ({@code 2^24} in single precision). Otherwise the result agrees with an
 * ordered sum to within floating-point rounding.</p>
 *
 * <p>The destination and the value, and what follows from them alone, are handled by
 * {@link WriteStatement}, which this statement shares with {@link ExpressionAssignment}. The
 * statement deliberately is not an {@link ExpressionAssignment}: optimizations that rewrite an
 * assignment, such as promoting a repeatedly updated element to a local accumulator, assume the
 * element is owned by the thread, which is exactly what an atomic accumulation does not
 * assume.</p>
 *
 * @param <T> the type of the accumulated value
 *
 * @see LanguageOperations#atomicAccumulation(String, String)
 * @see WriteStatement
 */
public class AtomicAccumulation<T> extends WriteStatement<T, AtomicAccumulation<T>> {

	/**
	 * Creates an atomic accumulation of the given value into the given element.
	 *
	 * <p>The accumulation writes to the {@link Expression#getAssignmentTarget() assignment target}
	 * of the destination. For a destination wrapped in a {@link Mask}, which is how
	 * {@link ArrayVariable#reference(Expression)} returns an element when
	 * {@link ScopeSettings#enableInstanceReferenceMasking} is set, that is the masked element,
	 * exactly as {@link Mask#assign(Expression)} assigns to it.</p>
	 *
	 * @param destination the array element to accumulate into, whose assignment target must be a
	 *                    {@link Expression#isVariableReference() variable reference}
	 * @param value       the value to add
	 * @throws IllegalArgumentException if either expression is {@code null}, or the destination is
	 *         not a reference to an element of an array
	 */
	public AtomicAccumulation(Expression<T> destination, Expression<T> value) {
		super(destination == null ? null : destination.getAssignmentTarget(), value);

		if (destination == null || value == null) {
			throw new IllegalArgumentException("An atomic accumulation needs a destination and a value");
		}

		if (!getDestination().isVariableReference()) {
			throw new IllegalArgumentException("Cannot atomically accumulate into " + getDestination());
		}
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>An atomic accumulation is, by definition, an atomic update.</p>
	 */
	@Override
	public boolean isAtomicUpdate() { return true; }

	/**
	 * {@inheritDoc}
	 *
	 * <p>Renders through {@link LanguageOperations#atomicAccumulation(String, String)}.</p>
	 */
	@Override
	public String getStatement(LanguageOperations lang) {
		return lang.atomicAccumulation(getDestination().getExpression(lang), getValue().getExpression(lang));
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>An accumulation reads its destination as well as writing it, so everything the
	 * destination reads counts.</p>
	 */
	@Override
	protected void appendDestinationReadPositions(ReadPositions reads) {
		if (reads.visit(getDestination())) getDestination().appendReadPositions(reads);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The destination is taken as it is: it is already an assignment target.</p>
	 */
	@Override
	protected AtomicAccumulation<T> create(Expression<T> destination, Expression<T> value) {
		return new AtomicAccumulation<>(destination, value);
	}

	@Override
	protected AtomicAccumulation<T> self() { return this; }

	/**
	 * {@inheritDoc}
	 *
	 * <p>An atomic accumulation always simplifies into an atomic accumulation, whose destination
	 * and value are simplified.</p>
	 */
	@Override
	public AtomicAccumulation<T> simplify(KernelStructureContext context, int depth) {
		return simplifyOperands(context, depth);
	}
}
