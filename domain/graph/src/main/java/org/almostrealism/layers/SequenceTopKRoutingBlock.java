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
import org.almostrealism.hardware.OperationList;
import org.almostrealism.model.Block;

import java.util.function.Supplier;

/**
 * The routing stage of a sparse mixture of experts for a whole sequence: it passes its input through
 * unchanged and, as it does, routes every row of the input to that row's own {@code k} members and
 * records, for every member and every row, how much the member's output counts for the row. The
 * gate of a member a row was not routed to is zero.
 *
 * <p>A row is one router-width run of the input: a {@code [1, positions, width]} sequence has one row
 * per position. Each row is scored by every member with {@code router @ row}; its chosen members are
 * its {@code k} highest scores ({@link #largestMask(Producer, int)}, ties to the lower position); and
 * their gates are the softmax probabilities of their scores, over every member when
 * {@code renormalize} is {@code false} and over the chosen members alone when it is {@code true}. For
 * each row these are the gates {@link TopKRoutingBlock} computes for that row alone.</p>
 *
 * <p>Recording a gate for every member rather than the chosen members' positions is what lets the
 * mixture apply its members <em>grouped by member</em>: one {@link #getSlots() slot} per member, each
 * computing that member's output for every row with that member's own weights, read once, and
 * weighed row by row by the member's {@link #gate(TraversalPolicy, int) gates}. No row gathers a
 * member's weights, and the rows a member was not routed to contribute nothing to the sum, because
 * their gate is zero. Every member is computed for every row, so the work is {@code members / k} times
 * what the routed rows alone would need; computing a member for only its routed rows would need a
 * row count that depends on the data, which a computation graph's fixed shapes do not express.</p>
 *
 * <p>The forward pass first records every row's scores, then ranks and gates them from that record:
 * the {@code [rows, members, members]} comparisons of the ranking read each score from memory rather
 * than each recomputing {@code router @ row}. The gates are written to state by the forward pass and
 * read from it by the gate stages, so they are constants of the backward pass: the router weights and
 * the top-{@code k} selection receive no gradient, while the incoming gradient passes through this
 * stage unchanged and reaches every member's input through the gates. The scores and
 * {@link #getGates() gates} collections are this block's own state, allocated when it is built and
 * released when it is {@linkplain #destroy() destroyed}.</p>
 *
 * @see LayerRoutingFeatures#sequenceTopKRouting(TraversalPolicy, PackedCollection, int, boolean)
 */
public class SequenceTopKRoutingBlock extends AbstractTopKRoutingBlock {

	/** The number of router-width rows of the input. */
	private final int rows;

	/** Every row's score for every member, {@code [rows, members]}, written by the forward pass. */
	private final PackedCollection scores;

	/** The gate of every member for every row, {@code [members, rows]}, written by the forward pass. */
	private final PackedCollection gates;

	/**
	 * Creates the routing stage for an input of the given shape.
	 *
	 * @param inputShape  the input shape, whose total size is a whole number of router-width rows
	 * @param router      the router weights, {@code [members, width]}
	 * @param k           how many members each row is routed to
	 * @param renormalize whether the gates are normalized over each row's chosen members only
	 * @throws IllegalArgumentException if the shapes do not agree, or {@code k} is not between one
	 *                                  and the number of members
	 */
	public SequenceTopKRoutingBlock(TraversalPolicy inputShape, PackedCollection router, int k,
									boolean renormalize) {
		this(inputShape, router, null, k, renormalize);
	}

	/**
	 * Creates the routing stage for an input of the given shape, whose router adds a bias to every
	 * member's score of every row.
	 *
	 * @param inputShape  the input shape, whose total size is a whole number of router-width rows
	 * @param router      the router weights, {@code [members, width]}
	 * @param bias        the router bias, {@code [members]}, or {@code null} for none
	 * @param k           how many members each row is routed to
	 * @param renormalize whether the gates are normalized over each row's chosen members only
	 * @throws IllegalArgumentException if the shapes do not agree, or {@code k} is not between one
	 *                                  and the number of members
	 */
	public SequenceTopKRoutingBlock(TraversalPolicy inputShape, PackedCollection router,
									PackedCollection bias, int k, boolean renormalize) {
		super(inputShape, router, bias, k, renormalize);

		if (inputShape.getTotalSize() % getRouterWidth() != 0) {
			throw new IllegalArgumentException("A router of width " + getRouterWidth()
					+ " cannot route the rows of an input of shape " + inputShape);
		}

		this.rows = inputShape.getTotalSize() / getRouterWidth();
		this.scores = new PackedCollection(shape(rows, members));
		this.gates = new PackedCollection(shape(members, rows));
	}

	/**
	 * Returns the collection the forward pass writes the gates to, {@code [members, rows]}: entry
	 * {@code [m, r]} is how much member {@code m}'s output counts for row {@code r}, zero when the row
	 * was not routed to the member.
	 *
	 * @return the gates of every member for every row
	 */
	public PackedCollection getGates() {
		return gates;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>There is one slot for each member, which computes that member for every row.</p>
	 */
	@Override
	public int getSlots() {
		return members;
	}

	/**
	 * Returns the stage that weighs a member's output by its gates: every row of the output is
	 * multiplied by the member's gate for that row, so the rows not routed to the member become zero.
	 *
	 * @param shape  the shape of the member's output, a whole number of elements for each row
	 * @param member the member whose gates apply
	 * @return the gate stage
	 * @throws IllegalArgumentException if {@code shape} does not hold the same number of elements
	 *                                  for every row
	 */
	@Override
	public Block gate(TraversalPolicy shape, int member) {
		if (shape.getTotalSize() % rows != 0) {
			throw new IllegalArgumentException("An output of shape " + shape
					+ " is not divided among " + rows + " rows");
		}

		int width = shape.getTotalSize() / rows;
		TraversalPolicy perRow = shape(rows, width);
		return layer("gate", shape, shape, input -> {
			CollectionProducer rowGates = repeat(width,
					cp(gates.range(shape(rows, 1), member * rows)).traverse(1)).reshape(perRow);
			return multiply(c(input).reshape(perRow), rowGates).reshape(shape);
		});
	}

	/** {@inheritDoc} */
	@Override
	protected Supplier<Runnable> forwardPush(Producer<PackedCollection> in) {
		CollectionProducer score = cp(scores);
		CollectionProducer chosen = largestMask(score, k);
		CollectionProducer highest = perRow(score.traverse(1).max());
		CollectionProducer weights = score.subtract(highest).exp();
		CollectionProducer pool = renormalize ? weights.multiply(chosen) : weights;
		CollectionProducer total = perRow(pool.traverse(1).sum());

		OperationList ops = new OperationList("sequence top-" + k + " routing");
		ops.add(into("routing scores", biased(matmul(p(router), reshape(shape(rows, getRouterWidth()).traverse(1), in))
				.reshape(shape(rows, members)), rows), p(scores), false));
		ops.add(into("routing gates", weights.multiply(chosen).divide(total).transpose(),
				p(gates), false));
		ops.add(getDownstream().push(in));
		return ops;
	}

	/**
	 * Spreads one value per row across that row's members: the {@code [rows, members]} collection
	 * whose row {@code r} holds value {@code r} in every entry.
	 *
	 * @param values one value for each row
	 * @return the values repeated across the members of their rows
	 */
	private CollectionProducer perRow(CollectionProducer values) {
		return repeat(members, values.reshape(shape(rows, 1)).traverse(1)).reshape(shape(rows, members));
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Releases the {@code scores} and {@code gates} collections this stage allocated to make and
	 * carry its routing decision.</p>
	 */
	@Override
	public void destroy() {
		super.destroy();
		scores.destroy();
		gates.destroy();
	}
}
