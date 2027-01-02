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

package org.almostrealism.model;

import io.almostrealism.collect.Shape;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A set of named weight tensors organized by a dotted naming hierarchy, such as the weights of a
 * model checkpoint ({@code model.layers.0.self_attn.q_proj.weight}).
 *
 * <p>Each dotted name is a path: the tensor named {@code model.norm.weight} is read with
 * {@link #get(String)}, and everything under {@code model.layers} is itself a group, read with
 * {@link #group(String)}, whose names omit that prefix. {@link #members()} lists the first segment
 * of every name, which is how a model repeats a construction once per layer of a checkpoint without
 * computing names.</p>
 *
 * <p>This is the contract a model description reads its weights through, independent of where they
 * came from or how they are stored.</p>
 */
public interface WeightGroup extends CollectionFeatures {

	/**
	 * Returns the weight with the given name.
	 *
	 * @param key the weight's name within this group
	 * @return the weight, or {@code null} if this group holds none by that name
	 */
	PackedCollection get(String key);

	/**
	 * Returns the weight with the given name, failing when this group holds none. The failure
	 * should help a reader find the intended name, for example by naming the closest names the
	 * group does hold.
	 *
	 * @param key the weight's name within this group
	 * @return the weight
	 * @throws IllegalArgumentException if this group holds no weight named {@code key}
	 */
	PackedCollection require(String key);

	/**
	 * Returns the weight with the given name viewed in the shape a reader expects of it, failing
	 * when this group holds none or holds it in another shape. Trailing dimensions of size one are
	 * not compared: a checkpoint may store a 1x1 convolution kernel as {@code [out, in, 1]} where the
	 * reader computes with the matrix {@code [out, in]}, and the view gives the reader the shape it
	 * computes with. Any other difference is rejected, including a tensor of the same size in
	 * another layout (a transposed matrix, say), whose values a view would silently misread.
	 *
	 * @param key      the weight's name within this group
	 * @param expected the shape the reader expects
	 * @return the weight, viewed in {@code expected}
	 * @throws IllegalArgumentException if this group holds no weight named {@code key}, or holds it
	 *                                  in a shape that differs from {@code expected} other than by
	 *                                  trailing dimensions of size one; the message names the key
	 *                                  and both shapes
	 */
	default PackedCollection require(String key, TraversalPolicy expected) {
		PackedCollection weight = require(key);
		if (weight.getShape().trim().equalsIgnoreAxis(expected.trim())) {
			weight = weight.range(expected);
		}

		return Shape.requireShape("Weight " + key, weight, expected);
	}

	/**
	 * Returns the shape of the weight with the given name, whichever form the group holds it in.
	 * Asking for a shape does not use the weight's values, so a group that records which of its
	 * weights were read does not count it as a read. This default takes the shape from
	 * {@link #require(String)}, which suits a group that holds every weight as a collection and keeps
	 * no such record; any other group overrides it.
	 *
	 * @param key the weight's name within this group
	 * @return the weight's shape
	 * @throws IllegalArgumentException if this group holds no weight named {@code key}
	 */
	default TraversalPolicy shapeOf(String key) {
		return require(key).getShape();
	}

	/**
	 * Checks that this group holds every weight named in {@code shapes}, each stored with exactly
	 * the shape given for it, as {@link Shape#requireShape(String, Object, TraversalPolicy)} compares
	 * them: the same dimensions, order and rates, whatever the traversal axis. Unlike
	 * {@link #require(String, TraversalPolicy)}, which hands the reader a view in the shape it
	 * expects and so may ignore trailing dimensions of size one, this is the check for a reader
	 * that computes with each tensor in the shape it is stored in. Only the shapes are examined
	 * ({@link #shapeOf(String)}), so a weight held in another form than a collection is checked like
	 * any other, and a check is not a read of the weight. Weights of this group that
	 * {@code shapes} does not name are ignored.
	 *
	 * @param shapes the expected shape of each weight, by name
	 * @throws IllegalArgumentException if a weight is missing, naming it, or has another shape,
	 *                                  naming it and both shapes
	 */
	default void requireShapes(Map<String, TraversalPolicy> shapes) {
		shapes.forEach((key, expected) -> Shape.requireShape("Weight " + key, shapeOf(key), expected));
	}

	/**
	 * Returns the values of the weight with the given name as a {@link CollectionProducer}, the
	 * form a computation reads a weight in. For a weight held in memory this reads that memory;
	 * a group whose weights are stored in another form (quantised, for example) returns the
	 * computation that produces the values from it, so the conversion becomes part of whatever
	 * kernel reads the weight. This is the accessor that works for every weight a group holds,
	 * where {@link #get(String)} works only for those it holds as collections.
	 *
	 * @param key the weight's name within this group
	 * @return a producer of the weight's values
	 * @throws IllegalArgumentException if this group holds no weight named {@code key}
	 */
	default CollectionProducer producer(String key) {
		return cp(require(key));
	}

	/**
	 * Returns the weights under one name of this group's hierarchy, as a group of their own whose
	 * names omit that name and the dot after it.
	 *
	 * @param name a name, or dotted path of names, within this group
	 * @return the weights under {@code name}; empty if there are none
	 */
	WeightGroup group(String name);

	/**
	 * Returns the distinct first segments of the names in this group, in a stable order. Names
	 * that are all whole numbers, such as the layers of a checkpoint, are in numeric order.
	 *
	 * @return the names at the top of this group's hierarchy
	 */
	List<String> members();

	/**
	 * Returns the first member of this group, failing when the group has no members. This is for a
	 * reader that derives sizes from a representative member — the first layer of a checkpoint, say
	 * — and needs a clear failure, rather than an index error, when the group it expected is absent
	 * or empty.
	 *
	 * @param operation what the member is needed for, named in the failure message
	 * @return the first member's name, in {@link #members()} order
	 * @throws IllegalArgumentException if this group has no members
	 */
	default String firstMember(String operation) {
		List<String> members = members();
		if (members.isEmpty()) {
			throw new IllegalArgumentException("Cannot " + operation + ": the group has no members");
		}
		return members.get(0);
	}

	/**
	 * Returns whether this group holds a weight with the given name.
	 *
	 * @param key the weight's name within this group
	 * @return true if the weight exists
	 */
	boolean containsKey(String key);

	/**
	 * Returns the number of weights in this group.
	 *
	 * @return the weight count
	 */
	int size();

	/**
	 * Returns the weight named {@code key} of every member of this group, in
	 * {@link #members()} order, as one collection with a new leading axis: member {@code i}'s
	 * tensor is row {@code i}. This is the layout a computation needs to choose among the members
	 * at run time, by gathering a row with a computed index, which separate tensors cannot offer.
	 *
	 * <p>The result is a {@link CollectionProducer}, not a new collection. No member's memory is
	 * copied: the stack is read in place by whatever computation gathers from it, so the members'
	 * weights remain the only storage of their values. When the members' tensors are already
	 * consecutive rows of one collection, as a checkpoint lays them out to serve this, and each
	 * reads its row in plain order, with no {@link io.almostrealism.collect.TraversalOrdering}
	 * of its own or inherited from that collection, the result reads that collection, a single
	 * kernel argument. Otherwise it is a {@link #concat(int, Producer[]) concatenation} of the
	 * members' tensors along a new leading axis. A kernel reading it takes every member's tensor as
	 * an argument, unless there are more large members than a backend with a small limit on kernel
	 * arguments accepts. In that case the concatenation computes groups of members with kernels of
	 * their own, and the kernel reads those groups instead.</p>
	 *
	 * @param key the name of the weight within each member, such as {@code gate_proj.weight}
	 * @return a producer of shape {@code [members, ...]}, where {@code ...} is the shape every
	 *         member's weight has
	 * @throws IllegalArgumentException if this group has no members, a member has no weight named
	 *                                  {@code key}, or the members' weights differ in shape
	 */
	default CollectionProducer stacked(String key) {
		List<String> members = members();
		if (members.isEmpty()) {
			throw new IllegalArgumentException("Cannot stack " + key + " over a group with no members");
		}

		PackedCollection first = group(members.get(0)).require(key);
		TraversalPolicy memberShape = first.getShape();
		int memberSize = memberShape.getTotalSize();
		TraversalPolicy rowShape = memberShape.prependDimension(1);
		List<Producer<PackedCollection>> rows = new ArrayList<>(members.size());
		boolean laidOut = first.getDelegate() != null;
		for (int i = 0; i < members.size(); i++) {
			PackedCollection weight = group(members.get(i)).require(key);
			if (!weight.getShape().equalsIgnoreAxis(memberShape)) {
				throw new IllegalArgumentException("Cannot stack " + key + ": member "
						+ members.get(i) + " has shape " + weight.getShape()
						+ " where member " + members.get(0) + " has " + memberShape);
			}
			laidOut = laidOut && weight.isRegularLayout() && weight.getDelegate() == first.getDelegate()
					&& weight.getDelegateOffset() == first.getDelegateOffset() + i * memberSize;
			rows.add(reshape(rowShape, cp(weight)));
		}

		if (laidOut) {
			return cp(new PackedCollection(memberShape.prependDimension(members.size()), 0,
					first.getDelegate(), first.getDelegateOffset()));
		}

		return concat(0, rows.toArray(new Producer[0]));
	}
}
