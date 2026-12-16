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
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.model.WeightGroup;

import java.util.HashMap;
import java.util.Map;

/**
 * The member of a weight group that one slot of a PDSL {@code mixture} computes with: a member
 * chosen when the model runs, not when it is built. The body of a {@code mixture} reads its weights
 * through this view exactly as the body of a {@code stack} reads a member's {@link WeightGroup}, with
 * the same dotted paths ({@code e.gate_proj.weight}), but each tensor it reaches is a
 * {@link CollectionProducer} that selects the chosen member's tensor from all of them.
 *
 * <p>Each tensor is selected from the {@link WeightGroup#stacked stacked} tensors of every member of
 * that name: a row of the stack, at the position the router recorded for this slot. The stack is a
 * {@link CollectionProducer} that reads the members' weights in place, not a copy of them. A view
 * creates the cache of its group's stacks itself, and the view of every other slot of the mixture
 * is derived from it with {@link #atPosition(PackedCollection)}, so the slots share the cache and
 * each tensor name is stacked once however many slots read it.</p>
 */
public final class PdslRoutedMember implements CollectionFeatures {

	/** The group the member is chosen from. */
	private final WeightGroup group;

	/** The dotted path from a member to this view, empty or ending in a dot. */
	private final String prefix;

	/** The stacked tensors of the group, by name, shared by every slot of the mixture. */
	private final Map<String, CollectionProducer> stacks;

	/** The chosen member's position in the group, written by the routing stage. */
	private final PackedCollection position;

	/**
	 * Creates the view of the member chosen for one slot of a mixture, with a new cache of the
	 * group's stacked tensors. The views of the mixture's other slots are obtained from this one
	 * with {@link #atPosition(PackedCollection)}, which shares that cache.
	 *
	 * @param group    the group the member is chosen from
	 * @param position the one-element collection the routing stage writes the slot's member to
	 */
	public PdslRoutedMember(WeightGroup group, PackedCollection position) {
		this(group, "", new HashMap<>(), position);
	}

	/**
	 * Creates a view of the weights below a path of the chosen member.
	 *
	 * @param group    the group the member is chosen from
	 * @param prefix   the dotted path from a member to this view, empty or ending in a dot
	 * @param stacks   the stacked tensors of the group, by name, shared by every slot
	 * @param position the one-element collection the routing stage writes the slot's member to
	 */
	private PdslRoutedMember(WeightGroup group, String prefix,
							 Map<String, CollectionProducer> stacks, PackedCollection position) {
		this.group = group;
		this.prefix = prefix;
		this.stacks = stacks;
		this.position = position;
	}

	/**
	 * Returns the same view of the member chosen at another position, such as another slot of the
	 * same mixture. The returned view reads the same group, below the same path, and shares this
	 * view's cache of stacked tensors.
	 *
	 * @param position the one-element collection the routing stage writes that member's position to
	 * @return the view of the member at {@code position}
	 */
	public PdslRoutedMember atPosition(PackedCollection position) {
		return new PdslRoutedMember(group, prefix, stacks, position);
	}

	/**
	 * Returns what a field of this view names: the chosen member's tensor when the path names a
	 * tensor, or a view of the weights below it when the path names a group of them. The members'
	 * names are read from the first member, since every member of a mixture has the same weights.
	 *
	 * @param field the field name
	 * @return a producer of the chosen member's tensor, or a view one level further down
	 * @throws PdslParseException if no member holds a tensor or group by that path
	 */
	public Object field(String field) {
		String path = prefix + field;
		WeightGroup first = group.group(group.firstMember("read a mixture member's weights"));
		if (first.containsKey(path)) return selected(path);
		if (first.group(path).size() > 0) {
			return new PdslRoutedMember(group, path + ".", stacks, position);
		}

		try {
			first.require(path);
		} catch (IllegalArgumentException e) {
			throw new PdslParseException("The members of a mixture hold no weight " + path
					+ ": " + e.getMessage());
		}
		throw new PdslParseException("The members of a mixture hold no weight " + path);
	}

	/**
	 * Returns the producer of the chosen member's tensor of the given name: the row of the stacked
	 * tensors at the position the routing stage recorded, in the shape each member's tensor has.
	 *
	 * @param path the tensor's name within a member
	 * @return the producer of the chosen member's tensor
	 */
	private CollectionProducer selected(String path) {
		CollectionProducer stack = stacks.computeIfAbsent(path, group::stacked);
		TraversalPolicy stackShape = shape(stack);
		TraversalPolicy memberShape = stackShape.subset(1);
		int members = stackShape.length(0);
		int memberSize = memberShape.getTotalSize();
		return rows(shape(1, memberSize), reshape(shape(members, memberSize), stack), p(position))
				.reshape(memberShape);
	}
}
