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

package io.almostrealism.collect;

import io.almostrealism.expression.Expression;

/**
 * A {@link TraversalOrdering} that shifts every index by a fixed offset.
 *
 * <p>{@link #indexOf(Expression)} returns {@code idx + offset}. It describes a view that begins
 * part way into the logical elements of another ordered sequence: composed before the ordering of
 * that sequence, it makes element {@code i} of the view read element {@code offset + i} of the
 * sequence, which a plain memory offset cannot express once the sequence maps its logical
 * indices onto other physical positions.</p>
 */
public class OffsetTraversalOrdering implements TraversalOrdering {
	/** The number of positions every index is shifted by. */
	private final int offset;

	/**
	 * Creates an ordering that shifts every index by the given offset.
	 *
	 * @param offset the number of positions every index is shifted by
	 */
	public OffsetTraversalOrdering(int offset) {
		this.offset = offset;
	}

	/** Returns the number of positions every index is shifted by. */
	public int getOffset() { return offset; }

	@Override
	public Expression<Integer> indexOf(Expression<Integer> idx) {
		return idx.add(offset).toInt();
	}

	/** {@inheritDoc} The shift is a closed-form function of the index, identified by its offset. */
	@Override
	public String signature() {
		return "offset:" + offset;
	}
}
