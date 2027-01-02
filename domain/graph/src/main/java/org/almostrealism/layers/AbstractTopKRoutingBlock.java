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
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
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

	/** One score offset per member, {@code [members]}, added to every row's scores; or {@code null}. */
	protected final PackedCollection bias;

	/**
	 * Creates the routing stage for an input of the given shape, which it passes through unchanged.
	 * A row's score for a member is {@code router @ row}, plus that member's entry of {@code bias}
	 * when there is one: the scores of a linear router layer with a bias.
	 *
	 * @param inputShape  the input shape
	 * @param router      the router weights, {@code [members, width]}
	 * @param bias        the router bias, {@code [members]}, or {@code null} for none
	 * @param k           how many members each row is routed to
	 * @param renormalize whether the gates are normalized over each row's chosen members only
	 * @throws IllegalArgumentException if the router is not two-dimensional, the bias does not hold
	 *                                  one value per member, or {@code k} is not between one and the
	 *                                  number of members
	 */
	protected AbstractTopKRoutingBlock(TraversalPolicy inputShape, PackedCollection router,
									   PackedCollection bias, int k, boolean renormalize) {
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

		if (bias != null && bias.getShape().getTotalSize() != members) {
			throw new IllegalArgumentException("A router bias of shape " + bias.getShape()
					+ " does not hold one value for each of " + members + " members");
		}

		this.router = router;
		this.bias = bias;
		this.k = k;
		this.renormalize = renormalize;
	}

	/**
	 * Returns the router's scores of {@code rows} rows of the input: the router is a linear layer,
	 * so each row's scores are the {@link #denseOperator dense operator} of the router weights and
	 * bias applied to it, one score per member.
	 *
	 * @param in   the input, {@code rows} rows of the router width
	 * @param rows the number of routed rows
	 * @return the scores, {@code [rows, members]}
	 */
	protected CollectionProducer scores(Producer<PackedCollection> in, int rows) {
		return c(denseOperator(shape(rows, getRouterWidth()), router.getShape(), p(router),
				bias == null ? null : p(bias)).getResultant(in));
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
