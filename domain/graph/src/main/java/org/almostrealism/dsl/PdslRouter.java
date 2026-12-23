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

package org.almostrealism.dsl;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.LayerRoutingFeatures;
import org.almostrealism.layers.SequenceTopKRoutingBlock;
import org.almostrealism.layers.TopKRoutingBlock;

/**
 * The router of a PDSL {@code mixture}: the value of {@code top_k_router(weights, k, renormalize)}
 * or {@code top_k_router(weights, bias, k, renormalize)}.
 * It decides, for each input, which {@code k} members of the mixture receive it and how much each
 * member's output counts, as described by {@link LayerRoutingFeatures#topKRouting}.
 *
 * <p>A router is a build-time value. The {@code mixture} statement asks it for the stage that makes
 * the decision; that stage owns the state the decision is recorded in.</p>
 */
public final class PdslRouter implements LayerRoutingFeatures {

	/** The router weights, {@code [members, width]}. */
	private final PackedCollection weights;

	/** The router bias, {@code [members]}, added to every member's score; or {@code null}. */
	private final PackedCollection bias;

	/** How many members each input is sent to. */
	private final int k;

	/** Whether the gates are normalized over the chosen members only. */
	private final boolean renormalize;

	/**
	 * Creates a top-k router.
	 *
	 * @param weights     the router weights, {@code [members, width]}
	 * @param bias        the router bias, {@code [members]}, or {@code null} for none
	 * @param k           how many members each input is sent to
	 * @param renormalize whether the gates are normalized over the chosen members only
	 * @throws PdslParseException if the weights are not two-dimensional, the bias does not hold one
	 *                            value per member, or {@code k} is not between one and the number
	 *                            of members
	 */
	public PdslRouter(PackedCollection weights, PackedCollection bias, int k, boolean renormalize) {
		if (weights.getShape().getDimensions() != 2) {
			throw new PdslParseException("top_k_router() weights must be [members, width], not "
					+ weights.getShape());
		} else if (k < 1 || k > weights.getShape().length(0)) {
			throw new PdslParseException("top_k_router() cannot choose " + k + " of "
					+ weights.getShape().length(0) + " members");
		} else if (bias != null && bias.getShape().getTotalSize() != weights.getShape().length(0)) {
			throw new PdslParseException("top_k_router() bias " + bias.getShape()
					+ " does not hold one value for each of " + weights.getShape().length(0) + " members");
		}

		this.weights = weights;
		this.bias = bias;
		this.k = k;
		this.renormalize = renormalize;
	}

	/** Returns how many members each input is sent to. */
	public int getK() { return k; }

	/** Returns the number of members the router chooses among. */
	public int getMembers() { return weights.getShape().length(0); }

	/**
	 * Returns the stage that makes the routing decision for an input of the given shape. The stage
	 * owns the {@code chosen} and {@code gates} collections it records its decision in: its caller
	 * reads the chosen members through {@link TopKRoutingBlock#getChosen()}, and weighs a slot's
	 * output by its gate through {@link TopKRoutingBlock#gate(TraversalPolicy, int)}.
	 *
	 * @param inputShape the shape of the input being routed
	 * @return the routing stage, which passes its input through unchanged
	 */
	public TopKRoutingBlock routing(TraversalPolicy inputShape) {
		return topKRouting(inputShape, weights, bias, k, renormalize);
	}

	/**
	 * Returns whether an input of the given shape holds more than one router-width row, which a
	 * {@code mixture} routes row by row with {@link #sequenceRouting(TraversalPolicy)} and applies
	 * grouped by member, rather than as the single row {@link #routing(TraversalPolicy)} routes.
	 *
	 * @param inputShape the shape of the input being routed
	 * @return whether the input holds several rows
	 */
	public boolean routesRows(TraversalPolicy inputShape) {
		return inputShape.getTotalSize() > weights.getShape().length(1);
	}

	/**
	 * Returns the stage that routes every row of an input of the given shape, each to its own
	 * {@code k} members. The stage owns the {@code [members, rows]} gates it records its decision in:
	 * its caller weighs each member's output, row by row, through
	 * {@link SequenceTopKRoutingBlock#gate(TraversalPolicy, int)}.
	 *
	 * @param inputShape the shape of the input being routed, a whole number of router-width rows
	 * @return the routing stage, which passes its input through unchanged
	 */
	public SequenceTopKRoutingBlock sequenceRouting(TraversalPolicy inputShape) {
		return sequenceTopKRouting(inputShape, weights, bias, k, renormalize);
	}
}
