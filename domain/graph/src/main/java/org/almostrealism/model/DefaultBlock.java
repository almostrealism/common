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
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.Cell;
import org.almostrealism.graph.Receptor;
import org.almostrealism.hardware.OperationList;

import java.util.function.Supplier;

/**
 * A simple {@link Block} implementation that wraps pre-constructed forward and backward cells.
 *
 * <p>{@code DefaultBlock} exposes the wrapped cells through a thin entry-cell shim that
 * intercepts {@link Cell#setReceptor(Receptor)} calls so the downstream receptor can be
 * swapped without modifying the inner forward cell's wiring.</p>
 *
 * <p>If the forward cell is {@code null}, the entry cell acts as a pass-through directly
 * to the downstream receptor.</p>
 *
 * <p>A subclass that computes its forward and backward passes itself, rather than wrapping cells,
 * uses the {@linkplain #DefaultBlock(TraversalPolicy, TraversalPolicy) cell-free constructor} and
 * overrides the template-method hooks {@link #forwardPush(Producer)} and
 * {@link #backwardPush(Producer, Receptor)}, pushing to {@link #getDownstream()} as its forward
 * output. This keeps the entry-cell and receptor-swap machinery in one place rather than
 * reimplemented per subclass.</p>
 *
 * @see Block
 * @see SequentialBlock
 * @author Michael Murray
 */
public class DefaultBlock implements Block {
	/** The expected input shape for this block. */
	private final TraversalPolicy inputShape;

	/** The shape produced by this block's forward cell. */
	private final TraversalPolicy outputShape;

	/** The setup operation run once before the first forward pass. */
	private final Supplier<Runnable> setup;

	/** The user-supplied forward transformation cell. */
	private final Cell<PackedCollection> forward;

	/** The user-supplied backward gradient cell. */
	private final Cell<PackedCollection> backward;

	/** The lazily constructed entry-cell shim returned by {@link #getForward()}. */
	private Cell<PackedCollection> entry;

	/** Receptor that forwards pushes to the optional downstream receptor. */
	private final Receptor<PackedCollection> push;

	/** The downstream receptor attached via the entry cell's {@code setReceptor} method. */
	private Receptor<PackedCollection> downstream;

	/** The lazily constructed backward entry cell used when a subclass supplies the backward pass. */
	private Cell<PackedCollection> backwardEntry;

	/** Whether this block computes its passes through the template-method hooks rather than cells. */
	private final boolean templated;

	/**
	 * Creates a block whose forward and backward passes are computed by the
	 * {@link #forwardPush(Producer)} and {@link #backwardPush(Producer, Receptor)} template-method
	 * hooks, which a subclass overrides, and whose setup is the {@link #forwardSetup()} hook. The
	 * forward pass defaults to passing the input through to {@link #getDownstream()}, the backward
	 * pass to passing the gradient through to its receptor, and the setup to a no-op.
	 *
	 * @param inputShape  the expected input shape
	 * @param outputShape the shape produced by the forward pass
	 */
	protected DefaultBlock(TraversalPolicy inputShape, TraversalPolicy outputShape) {
		this(inputShape, outputShape, null, null, new OperationList(), true);
	}

	/**
	 * Creates a block with a no-op setup operation.
	 *
	 * @param inputShape  the expected input shape
	 * @param outputShape the shape produced by the forward cell
	 * @param forward     the forward transformation cell, or {@code null} for pass-through
	 * @param backward    the backward gradient cell
	 */
	public DefaultBlock(TraversalPolicy inputShape, TraversalPolicy outputShape,
						Cell<PackedCollection> forward, Cell<PackedCollection> backward) {
		this(inputShape, outputShape, forward, backward, new OperationList());
	}

	/**
	 * Creates a block with a custom setup operation.
	 *
	 * @param inputShape  the expected input shape
	 * @param outputShape the shape produced by the forward cell
	 * @param forward     the forward transformation cell, or {@code null} for pass-through
	 * @param backward    the backward gradient cell
	 * @param setup       the setup operation to run before the first forward pass
	 */
	public DefaultBlock(TraversalPolicy inputShape, TraversalPolicy outputShape,
						Cell<PackedCollection> forward, Cell<PackedCollection> backward,
						Supplier<Runnable> setup) {
		this(inputShape, outputShape, forward, backward, setup, false);
	}

	/**
	 * Core constructor shared by the cell-wrapping and template-method forms.
	 *
	 * @param inputShape  the expected input shape
	 * @param outputShape the shape produced by the forward cell
	 * @param forward     the forward transformation cell, or {@code null} for pass-through or templated
	 * @param backward    the backward gradient cell, or {@code null} for templated
	 * @param setup       the setup operation to run before the first forward pass
	 * @param templated   whether the backward pass is supplied by {@link #backwardPush(Producer, Receptor)}
	 */
	private DefaultBlock(TraversalPolicy inputShape, TraversalPolicy outputShape,
						 Cell<PackedCollection> forward, Cell<PackedCollection> backward,
						 Supplier<Runnable> setup, boolean templated) {
		this.inputShape = inputShape;
		this.outputShape = outputShape;
		this.setup = setup;
		this.forward = forward;
		this.backward = backward;
		this.templated = templated;

		this.push = in -> {
			OperationList op = new OperationList();
			if (downstream != null) op.add(downstream.push(in));
			return op;
		};

		if (this.forward != null) {
			this.forward.setReceptor(push);
		}
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>For a templated block (one built through the
	 * {@linkplain #DefaultBlock(TraversalPolicy, TraversalPolicy) cell-free constructor}) this is the
	 * {@link #forwardSetup()} hook, so a subclass that overrides that hook has its initialization run
	 * through the block-level setup path {@link Model#setup()} drives. For a cell-wrapping block it is
	 * the setup operation supplied at construction.</p>
	 */
	@Override
	public Supplier<Runnable> setup() {
		return templated ? forwardSetup() : setup;
	}

	/** {@inheritDoc} */
	@Override
	public TraversalPolicy getInputShape() {
		return inputShape;
	}

	/** {@inheritDoc} */
	@Override
	public TraversalPolicy getOutputShape() {
		return outputShape;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Returns a lazily constructed entry cell. If a forward cell was provided it delegates
	 * push operations to it; otherwise it passes directly to the downstream receptor.</p>
	 */
	@Override
	public Cell<PackedCollection> getForward() {
		if (entry == null) {
			entry = new Cell<>() {
				@Override
				public Supplier<Runnable> setup() {
					return forwardSetup();
				}

				@Override
				public Supplier<Runnable> push(Producer<PackedCollection> in) {
					return forwardPush(in);
				}

				@Override
				public void setReceptor(Receptor<PackedCollection> r) {
					Cell.warnReceptorReplacement(DefaultBlock.this, DefaultBlock.this.downstream);
					DefaultBlock.this.downstream = r;
				}

				@Override
				public Receptor<PackedCollection> getReceptor() {
					return DefaultBlock.this.downstream;
				}
			};
		}

		return entry;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Returns the supplied backward cell. When this block was constructed cell-free (a subclass
	 * supplying its backward pass through {@link #backwardPush(Producer, Receptor)}), returns a
	 * lazily constructed entry cell that drives that hook instead.</p>
	 */
	@Override
	public Cell<PackedCollection> getBackward() {
		if (backward != null || !templated) {
			return backward;
		}
		if (backwardEntry == null) {
			backwardEntry = Cell.of(this::backwardPush);
		}
		return backwardEntry;
	}

	/**
	 * The setup operation of the forward pass. Defaults to the forward cell's setup, or a no-op when
	 * there is none; a templated subclass overrides this if its forward pass needs setup.
	 *
	 * @return the forward setup operation
	 */
	protected Supplier<Runnable> forwardSetup() {
		return forward == null ? new OperationList() : forward.setup();
	}

	/**
	 * The forward pass. Defaults to the forward cell's push, or passing the input through to
	 * {@link #getDownstream()} when there is no forward cell; a templated subclass overrides this to
	 * compute its output and push it to {@link #getDownstream()}.
	 *
	 * @param in the input to this block
	 * @return the forward operation
	 */
	protected Supplier<Runnable> forwardPush(Producer<PackedCollection> in) {
		return forward == null ? push.push(in) : forward.push(in);
	}

	/**
	 * The backward pass of a templated subclass. Defaults to passing the incoming gradient through
	 * unchanged to {@code next}, which leaves the preceding stages trainable; a subclass overrides
	 * this to compute a gradient of its own.
	 *
	 * @param in   the incoming gradient
	 * @param next the receptor of the preceding stage, or {@code null} if there is none
	 * @return the backward operation
	 */
	protected Supplier<Runnable> backwardPush(Producer<PackedCollection> in, Receptor<PackedCollection> next) {
		OperationList ops = new OperationList();
		if (next != null) ops.add(next.push(in));
		return ops;
	}

	/**
	 * The receptor that forwards this block's output to the downstream stage attached through the
	 * entry cell. A templated subclass pushes its forward output here.
	 *
	 * @return the downstream receptor
	 */
	protected Receptor<PackedCollection> getDownstream() {
		return push;
	}
}
