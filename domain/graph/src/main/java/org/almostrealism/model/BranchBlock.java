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
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.Cell;
import org.almostrealism.graph.CellularPropagation;
import org.almostrealism.graph.Receptor;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.layers.DefaultGradientPropagation;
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
 * <p>During the backward pass each child pushes its gradient into a shared accumulator
 * buffer ({@link #gradient()}). Once all gradients have been summed the accumulated gradient
 * is pushed upstream and the buffer is zeroed for the next step. What releases the sum is the
 * gradient of the main path (the downstream receptor of {@link #getForward()}), which arrives
 * after those of the children, or, when nothing consumes the main path so that no gradient ever
 * arrives on it, the {@link #completeBackward() completion} of the backward pass. The consumers
 * of a value may therefore all read it through branches, with none of them on the value's own
 * chain.</p>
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

	/** The lazily constructed backward cell returned by {@link #getBackward()}. */
	private Cell<PackedCollection> backwards;

	/** The child blocks whose forward cells receive input and backward cells provide gradients. */
	private List<Block> children;

	/**
	 * Accumulated gradient sum from all child backward passes, allocated the first time a
	 * backward pass needs it (see {@link #gradient()}), or {@code null} before then.
	 */
	private PackedCollection gradient;

	/**
	 * Whether the backward pass being built has accumulated a gradient into {@link #gradient()}
	 * that it has not yet pushed upstream.
	 */
	private boolean pending;

	/** Receptor that adds each child's gradient into the {@link #gradient() accumulation buffer}. */
	private final Receptor<PackedCollection> aggregator;

	/**
	 * Creates a new branch block for data of the given shape.
	 *
	 * @param shape the input (and output) shape for this branch point
	 */
	public BranchBlock(TraversalPolicy shape) {
		this.shape = shape;

		this.push = in -> {
			pending = false;
			OperationList op = new OperationList();
			children.stream().map(CellularPropagation::getForward).forEach(r -> op.add(r.push(in)));
			if (downstream != null) op.add(downstream.push(in));
			return op;
		};

		this.children = new ArrayList<>();

		if (DefaultGradientPropagation.enableDiagnosticGrad) {
			this.aggregator = (input) -> {
				OperationList op = new OperationList("BranchBlock Aggregate");
				op.add(a("aggregate",
						p(gradient().each()), add(p(gradient().each()), input)));
				op.add(() -> () -> {
					gradient().print();
				});
				return op;
			};
		} else {
			this.aggregator = (input) ->
					a("aggregate",
							p(gradient().each()), add(p(gradient().each()), input));
		}
	}

	/** {@inheritDoc} */
	@Override
	public Supplier<Runnable> setup() {
		return new OperationList("BranchBlock Setup");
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
	 * <p>Returns a lazily constructed backward cell. When pushed with a gradient, it accumulates
	 * the gradient into the shared buffer, then {@link #completeBackward() completes} this block:
	 * the accumulated value is forwarded upstream and the buffer is cleared.</p>
	 */
	@Override
	public Cell<PackedCollection> getBackward() {
		if (backwards == null) {
			backwards = Cell.of((input, next) -> {
				OperationList op = new OperationList("BranchBlock Backward");
				op.add(accumulate(input));
				op.add(completeBackward());
				return op;
			});
		}

		return backwards;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Completes every child first, so that a gradient still held by a branch point inside a
	 * child reaches this one, and then pushes the accumulated gradient upstream and clears the
	 * buffer, unless the main path's gradient has already released it.</p>
	 */
	@Override
	public Supplier<Runnable> completeBackward() {
		OperationList op = new OperationList("BranchBlock Complete");
		children.forEach(child -> op.add(child.completeBackward()));

		if (pending) {
			pending = false;
			Receptor<PackedCollection> upstream = getBackward().getReceptor();
			if (upstream != null) op.add(upstream.push(p(gradient())));
			op.add(a("clearBranchGradient", p(gradient().each()), c(0.0)));
		}

		return op;
	}

	/**
	 * Adds a gradient to the {@link #gradient() accumulation buffer} and records that the buffer
	 * holds one which the backward pass being built has yet to push upstream.
	 *
	 * @param input the gradient of a child or of the main path
	 * @return the operation that accumulates it
	 */
	private Supplier<Runnable> accumulate(Producer<PackedCollection> input) {
		pending = true;
		return aggregator.push(input);
	}

	/**
	 * Returns the buffer the gradients of this branch's children are accumulated into, allocating
	 * it the first time a backward pass is built. A branch used only for inference never builds
	 * one, so it never holds a buffer the size of its input that nothing reads.
	 *
	 * @return the gradient accumulation buffer
	 */
	private synchronized PackedCollection gradient() {
		if (gradient == null) gradient = new PackedCollection(shape);
		return gradient;
	}

	/**
	 * Appends a child block to this branch.
	 *
	 * <p>The child's backward cell is wired to push its gradient into the shared
	 * {@link #gradient() accumulation buffer}. If this branch already holds a {@link ParameterUpdate}
	 * and the child implements {@link Learning}, the child receives it too.</p>
	 *
	 * @param <T> the concrete type of the child block
	 * @param l   the child to append
	 * @return {@code l}, for fluent chaining
	 */
	public <T extends Block> T append(T l) {
		children.add(l);
		l.getBackward().setReceptor(this::accumulate);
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
	 * <p>Releases the backward cell and the gradient accumulation buffer.</p>
	 */
	@Override
	public void destroy() {
		Destroyable.destroy(backwards);
		Destroyable.destroy(gradient);
	}
}
