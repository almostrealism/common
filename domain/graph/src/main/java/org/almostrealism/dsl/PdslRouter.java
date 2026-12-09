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
import org.almostrealism.model.Block;
import org.almostrealism.model.DefaultBlock;

/**
 * The router of a PDSL {@code mixture}: the value of {@code top_k_router(weights, k, renormalize)}.
 * It decides, for each input, which {@code k} members of the mixture receive it and how much each
 * member's output counts, as described by {@link LayerRoutingFeatures#topKRouting}.
 *
 * <p>A router is a build-time value. The {@code mixture} statement asks it for the stage that makes
 * the decision, and passes it the state the decision is recorded in.</p>
 */
public final class PdslRouter implements LayerRoutingFeatures {

	/** The router weights, {@code [members, width]}. */
	private final PackedCollection weights;

	/** How many members each input is sent to. */
	private final int k;

	/** Whether the gates are normalized over the chosen members only. */
	private final boolean renormalize;

	/**
	 * Creates a top-k router.
	 *
	 * @param weights     the router weights, {@code [members, width]}
	 * @param k           how many members each input is sent to
	 * @param renormalize whether the gates are normalized over the chosen members only
	 * @throws PdslParseException if the weights are not two-dimensional or {@code k} is not between
	 *                            one and the number of members
	 */
	public PdslRouter(PackedCollection weights, int k, boolean renormalize) {
		if (weights.getShape().getDimensions() != 2) {
			throw new PdslParseException("top_k_router() weights must be [members, width], not "
					+ weights.getShape());
		} else if (k < 1 || k > weights.getShape().length(0)) {
			throw new PdslParseException("top_k_router() cannot choose " + k + " of "
					+ weights.getShape().length(0) + " members");
		}

		this.weights = weights;
		this.k = k;
		this.renormalize = renormalize;
	}

	/** Returns how many members each input is sent to. */
	public int getK() { return k; }

	/** Returns the number of members the router chooses among. */
	public int getMembers() { return weights.getShape().length(0); }

	/**
	 * Returns the stage that makes the routing decision for an input of the given shape and records
	 * it in the given state.
	 *
	 * @param inputShape the shape of the input being routed
	 * @param chosen     receives the chosen members' positions, {@code [k]}
	 * @param gates      receives the chosen members' gates, {@code [k]}
	 * @return the routing stage, which passes its input through unchanged
	 */
	public DefaultBlock routing(TraversalPolicy inputShape, PackedCollection chosen, PackedCollection gates) {
		return topKRouting(inputShape, weights, k, renormalize, chosen, gates);
	}

	/**
	 * Returns the stage that weighs one slot's output by its gate: every element is multiplied by
	 * entry {@code slot} of the gates the routing stage recorded.
	 *
	 * @param shape the shape of the slot's output
	 * @param gates the gates the routing stage records, {@code [k]}
	 * @param slot  the slot whose gate applies
	 * @return the gate stage
	 */
	public Block gate(TraversalPolicy shape, PackedCollection gates, int slot) {
		return layer("gate", shape, shape,
				input -> multiply(c(input).each(), cp(gates.range(shape(1), slot))));
	}
}
