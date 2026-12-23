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
import org.almostrealism.graph.Receptor;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.model.Block;

import java.util.function.Supplier;

/**
 * The routing stage of a sparse mixture of experts: it passes its input through unchanged and, as
 * it does, records which {@code k} members of the mixture the input is sent to and how much each
 * one's output counts. The stages after it read that decision from {@link #getChosen() chosen} and
 * {@link #getGates() gates}, which is how a decision made from the input can select the weights
 * later stages compute with.
 *
 * <p>The router scores every member with {@code router @ input}. The chosen members are the
 * {@code k} highest scores, highest first ({@link #indicesOfMax(Producer, int)}). Their gates are
 * the softmax probabilities of their scores: over every member when {@code renormalize} is
 * {@code false}, and over the chosen members alone when it is {@code true}, which is the
 * softmax-then-renormalize of a top-k router computed directly. Ranking the scores rather than their
 * probabilities chooses the same members, since the softmax preserves order.</p>
 *
 * <p>The stage routes one input row per run, so it serves a model that processes one position at a
 * time; {@link SequenceTopKRoutingBlock} routes every row of a sequence in one run. Its forward
 * pass passes the input through unchanged, so its backward pass passes the incoming gradient through
 * unchanged to the preceding stages, leaving them trainable. The routing decision
 * itself is not differentiated: the router weights and the discrete top-k selection receive no
 * gradient through it.</p>
 *
 * <p>The {@code chosen} and {@code gates} collections exist only to carry this stage's decision to
 * the stages that read it; they are this block's own state, allocated when it is built and released
 * when it is {@linkplain #destroy() destroyed} with the {@link org.almostrealism.model.Model} that
 * contains it.</p>
 *
 * @see LayerRoutingFeatures#topKRouting(TraversalPolicy, PackedCollection, int, boolean)
 */
public class TopKRoutingBlock extends AbstractTopKRoutingBlock {

	/** The chosen members' positions, {@code [k]}, written by the forward pass. */
	private final PackedCollection chosen;

	/** The chosen members' gates, {@code [k]}, written by the forward pass. */
	private final PackedCollection gates;

	/**
	 * Creates the routing stage for an input of the given shape.
	 *
	 * @param inputShape  the input shape, whose total size is the router's input width
	 * @param router      the router weights, {@code [members, width]}
	 * @param k           how many members each input is routed to
	 * @param renormalize whether the gates are normalized over the chosen members only
	 * @throws IllegalArgumentException if the shapes do not agree, or {@code k} is not between one
	 *                                  and the number of members
	 */
	public TopKRoutingBlock(TraversalPolicy inputShape, PackedCollection router, int k,
							boolean renormalize) {
		this(inputShape, router, null, k, renormalize);
	}

	/**
	 * Creates the routing stage for an input of the given shape, whose router adds a bias to every
	 * member's score.
	 *
	 * @param inputShape  the input shape, whose total size is the router's input width
	 * @param router      the router weights, {@code [members, width]}
	 * @param bias        the router bias, {@code [members]}, or {@code null} for none
	 * @param k           how many members each input is routed to
	 * @param renormalize whether the gates are normalized over the chosen members only
	 * @throws IllegalArgumentException if the shapes do not agree, or {@code k} is not between one
	 *                                  and the number of members
	 */
	public TopKRoutingBlock(TraversalPolicy inputShape, PackedCollection router, PackedCollection bias,
							int k, boolean renormalize) {
		super(inputShape, router, bias, k, renormalize);

		if (inputShape.getTotalSize() != getRouterWidth()) {
			throw new IllegalArgumentException("A router of width " + getRouterWidth()
					+ " cannot route an input of shape " + inputShape);
		}

		this.chosen = new PackedCollection(shape(k));
		this.gates = new PackedCollection(shape(k));
	}

	/**
	 * Returns the collection the forward pass writes the chosen members' positions to, {@code [k]}.
	 *
	 * @return the chosen members' positions
	 */
	public PackedCollection getChosen() {
		return chosen;
	}

	/**
	 * Returns the collection the forward pass writes the chosen members' gates to, {@code [k]}.
	 *
	 * @return the chosen members' gates
	 */
	public PackedCollection getGates() {
		return gates;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>There is one slot for each of the {@code k} chosen members.</p>
	 */
	@Override
	public int getSlots() {
		return k;
	}

	/**
	 * Returns the stage that weighs one slot's output by its gate: every element is multiplied by
	 * entry {@code slot} of the {@link #getGates() gates} this stage records.
	 *
	 * @param shape the shape of the slot's output
	 * @param slot  the slot whose gate applies
	 * @return the gate stage
	 */
	@Override
	public Block gate(TraversalPolicy shape, int slot) {
		return layer("gate", shape, shape,
				input -> multiply(c(input).each(), cp(gates.range(shape(1), slot))));
	}

	/** {@inheritDoc} */
	@Override
	protected Supplier<Runnable> forwardPush(Producer<PackedCollection> in) {
		CollectionProducer scores = biased(matmul(p(router), reshape(shape(getRouterWidth()), in))
				.reshape(shape(members)), 1).traverse(0);
		CollectionProducer positions = indicesOfMax(scores, k);
		CollectionProducer top = rows(shape(k, 1), reshape(shape(members, 1), scores), positions)
				.reshape(shape(k)).traverse(0);
		CollectionProducer highest = max(scores);
		CollectionProducer weights = top.subtract(repeat(k, highest).reshape(shape(k))).exp().traverse(0);
		CollectionProducer pool = renormalize ? weights
				: scores.subtract(repeat(members, highest).reshape(shape(members))).exp().traverse(0);

		OperationList ops = new OperationList("top-" + k + " routing");
		ops.add(into("routing positions", positions, p(chosen), false));
		ops.add(into("routing gates",
				weights.divide(repeat(k, pool.sum()).reshape(shape(k))), p(gates), false));
		ops.add(getDownstream().push(in));
		return ops;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Releases the {@code chosen} and {@code gates} collections this stage allocated to carry its
	 * routing decision.</p>
	 */
	@Override
	public void destroy() {
		super.destroy();
		chosen.destroy();
		gates.destroy();
	}
}
