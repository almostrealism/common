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

package org.almostrealism.layers;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.model.DefaultBlock;

/**
 * A routing stage that scores the members of a mixture with a router matrix and sends each input row
 * to its {@code k} highest-scoring members, passing its input through unchanged. It holds what every
 * top-k routing stage holds, the router, {@code k} and whether the gates are renormalized over the
 * chosen members, and checks them once, when the stage is built; a subclass decides how many rows it
 * routes and how it records the decision for the {@linkplain MixtureRouting slots} after it.
 *
 * @see TopKRoutingBlock
 * @see SequenceTopKRoutingBlock
 */
public abstract class AbstractTopKRoutingBlock extends DefaultBlock implements MixtureRouting, LayerRoutingFeatures {

	/** The router weights, {@code [members, width]}. */
	protected final PackedCollection router;

	/** How many members each row is routed to. */
	protected final int k;

	/** Whether the gates are normalized over each row's chosen members only. */
	protected final boolean renormalize;

	/** The number of members the router chooses among. */
	protected final int members;

	/**
	 * Creates the routing stage for an input of the given shape, which it passes through unchanged.
	 *
	 * @param inputShape  the input shape
	 * @param router      the router weights, {@code [members, width]}
	 * @param k           how many members each row is routed to
	 * @param renormalize whether the gates are normalized over each row's chosen members only
	 * @throws IllegalArgumentException if the router is not two-dimensional, or {@code k} is not
	 *                                  between one and the number of members
	 */
	protected AbstractTopKRoutingBlock(TraversalPolicy inputShape, PackedCollection router, int k,
									   boolean renormalize) {
		super(inputShape, inputShape);

		if (router.getShape().getDimensions() != 2) {
			throw new IllegalArgumentException("A router must be [members, width], not "
					+ router.getShape());
		}

		this.members = router.getShape().length(0);
		if (k < 1 || k > members) {
			throw new IllegalArgumentException("A router of " + members
					+ " members cannot route to " + k + " of them");
		}

		this.router = router;
		this.k = k;
		this.renormalize = renormalize;
	}

	/**
	 * Returns the width of one routed row: the number of input values the router scores at a time.
	 *
	 * @return the router's input width
	 */
	public int getRouterWidth() {
		return router.getShape().length(1);
	}
}
