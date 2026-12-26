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
import org.almostrealism.model.Block;

/**
 * The routing stage of a sparse mixture of experts, as the mixture that contains it sees it: a stage
 * that passes its input on unchanged while it records a routing decision, followed by a number of
 * <em>slots</em> that each compute one member's output from that same input and are weighed by the
 * gate the stage recorded for them. The mixture's output is the sum of its weighed slots.
 *
 * <p>The decision can be recorded in two ways, and each routing stage says how many slots it needs.
 * {@link TopKRoutingBlock} routes one row and records the {@code k} members it chose, so it has
 * {@code k} slots, each computing whichever member was chosen for it. {@link SequenceTopKRoutingBlock}
 * routes many rows, each to its own {@code k} members, and records a gate for every member and every
 * row, zero where a row was not routed to a member; it has one slot per member, each computing that
 * member for every row, so each member's weights are read once however many rows chose it.</p>
 *
 * @see LayerRoutingFeatures#topKRouting(TraversalPolicy, PackedCollection, PackedCollection, int, boolean)
 * @see LayerRoutingFeatures#sequenceTopKRouting(TraversalPolicy, PackedCollection, PackedCollection, int, boolean)
 */
public interface MixtureRouting extends Block {

	/**
	 * Returns how many slots the mixture builds after this stage.
	 *
	 * @return the number of slots
	 */
	int getSlots();

	/**
	 * Returns the stage that weighs one slot's output by the gate this stage records for it.
	 *
	 * @param shape the shape of the slot's output
	 * @param slot  the slot whose gate applies, from zero to {@link #getSlots()} exclusive
	 * @return the gate stage
	 */
	Block gate(TraversalPolicy shape, int slot);
}
