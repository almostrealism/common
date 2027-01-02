/*
 * Copyright 2024 Michael Murray
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.almostrealism.model;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.lifecycle.Owned;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.Cell;
import org.almostrealism.graph.CellularPropagation;
import org.almostrealism.graph.Receptor;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.layers.GradientAccumulationCell;
import org.almostrealism.layers.Learning;
import org.almostrealism.layers.ParameterUpdate;
import org.almostrealism.layers.Tracking;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Supplier;

/**
 * A {@link Block} that distributes a single forward input to multiple parallel child
 * blocks and aggregates their backward gradients.
 *
 * <p>During the forward pass every {@link #append(Block) appended} child
 * receives the same input producer. Any downstream receptor set on the entry cell also
 * receives the input directly.</p>
 *
 * <p>During the backward pass each child, and whatever follows this block on the main path, pushes its
 * gradient into one {@link GradientAccumulationCell}, which sends the sum upstream once every gradient
 * of the {@link org.almostrealism.layers.BackwardPass} has been added. The order in which they arrive
 * does not matter, and a path that delivers no gradient, such as one that ends in a copy into a
 * collection, contributes nothing.</p>
 *
 * @see Block
 * @see SequentialBlock
 * @author Michael Murray
 */
public class BranchBlock implements Block, Learning, Tracking {
	/** The common input/output shape for this branch point. */
	private final TraversalPolicy shape;

	/** The parameter update strategy propagated to all child blocks that implement {@link Learning}. */
	private ParameterUpdate<PackedCollection> parameterUpdate;

	/** The lazily constructed entry cell returned by {@link #getForward()}. */
	private Cell<PackedCollection> entry;

	/** Receptor that fans out each push to all children and the optional downstream. */
	private final Receptor<PackedCollection> push;

	/** The optional downstream receptor attached to the entry cell. */
	private Receptor<PackedCollection> downstream;

	/**
	 * The backward cell of this block, which the main path and every child push their gradients into
	 * and which sends their sum upstream.
	 */
	@Owned private GradientAccumulationCell backwards;

	/** The child blocks whose forward cells receive input and backward cells provide gradients. */
	private List<Block> children;

	/**
	 * Creates a new branch block for data of the given shape.
	 *
	 * @param shape the input (and output) shape for this branch point
	 */
	public BranchBlock(TraversalPolicy shape) {
		this.shape = shape;

		this.push = in -> {
			OperationList op = new OperationList();
			children.stream().map(CellularPropagation::getForward).forEach(r -> op.add(r.push(in)));
			if (downstream != null) op.add(downstream.push(in));
			return op;
		};

		this.children = new ArrayList<>();

		this.backwards = new GradientAccumulationCell("BranchBlock", shape);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Runs the setup of every {@link #append(Block) appended} child. A child is part of this
	 * branch point, so nothing else in the model runs its setup.</p>
	 */
	@Override
	public Supplier<Runnable> setup() {
		OperationList setup = new OperationList("BranchBlock Setup");
		children.forEach(child -> setup.add(child.setup()));
		return setup;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Stores the update and propagates it to every child branch that implements {@link Learning},
	 * so a weight computed inside a branch (the key/value projection of cross-attention, say) trains
	 * when the branch is fed from an auxiliary input rather than the main chain.</p>
	 */
	@Override
	public void setParameterUpdate(ParameterUpdate<PackedCollection> update) {
		this.parameterUpdate = update;

		children.forEach(child -> {
			if (child instanceof Learning) {
				((Learning) child).setParameterUpdate(update);
			}
		});
	}

	/** {@inheritDoc} */
	@Override
	public TraversalPolicy getInputShape() {
		return shape;
	}

	/** {@inheritDoc} */
	@Override
	public TraversalPolicy getOutputShape() {
		return shape;
	}

	/**
	 * Returns an unmodifiable view of the child blocks appended to this block.
	 *
	 * @return an unmodifiable list of child {@link Block} instances
	 */
	public List<Block> getChildren() {
		return Collections.unmodifiableList(children);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Propagates the setting to every child branch that implements {@link Tracking}.</p>
	 */
	@Override
	public void setInputTracking(boolean inputTracking) {
		Tracking.propagate(children, inputTracking);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Returns a lazily constructed entry cell that fans out each push to all child forward
	 * cells and any downstream receptor. The receptor set on the returned cell becomes
	 * the optional downstream pass-through.</p>
	 */
	@Override
	public Cell<PackedCollection> getForward() {
		if (entry == null) {
			entry = new Cell<>() {
				@Override
				public Supplier<Runnable> push(Producer<PackedCollection> in) {
					return push.push(in);
				}

				@Override
				public void setReceptor(Receptor<PackedCollection> r) {
					Cell.warnReceptorReplacement(BranchBlock.this, BranchBlock.this.downstream);
					BranchBlock.this.downstream = r;
				}

				@Override
				public Receptor<PackedCollection> getReceptor() {
					return BranchBlock.this.downstream;
				}
			};
		}

		return entry;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Returns the cell that sums the gradients of the main path and of the children. The main
	 * path has no special part in the backward pass: its gradient may arrive before, between or
	 * after those of the children, or not at all.</p>
	 */
	@Override
	public Cell<PackedCollection> getBackward() {
		return backwards;
	}

	/**
	 * Appends a child block to this branch.
	 *
	 * <p>The child's backward cell is wired to push its gradient into the {@link #getBackward()
	 * backward cell} of this block, as the main path does. If this branch already holds a
	 * {@link ParameterUpdate} and the child implements {@link Learning}, the child receives it
	 * too.</p>
	 *
	 * @param <T> the concrete type of the child block
	 * @param l   the child to append
	 * @return {@code l}, for fluent chaining
	 */
	public <T extends Block> T append(T l) {
		children.add(l);
		l.getBackward().setReceptor(backwards);
		if (parameterUpdate != null && l instanceof Learning) {
			((Learning) l).setParameterUpdate(parameterUpdate);
		}
		return l;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Propagates the requirements to every child block appended to this branch, so a
	 * requirement applied to the branch point reaches the layers inside each branch.</p>
	 */
	@Override
	public void setComputeRequirements(List<ComputeRequirement> requirements) {
		children.forEach(child -> child.setComputeRequirements(requirements));
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Releases the {@link #append(Block) appended} children and the backward cell, together
	 * with the gradient it accumulates. A child is part of this branch point: nothing else in the
	 * model holds it as a step, so the branch is the only place its memory can be released from.
	 * A block that must outlive this branch is appended inside a block that
	 * {@link SequentialBlock#borrow(Block) borrows} it. As the
	 * {@link io.almostrealism.lifecycle.Destroyable} contract requires, the inherited
	 * {@code destroy()} runs as well.</p>
	 */
	@Override
	public void destroy() {
		children.forEach(Block::destroy);
		children.clear();

		Block.super.destroy();
	}
}
