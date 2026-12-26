/*
 * Copyright 2026 Michael Murray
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
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.relation.Producer;
import org.almostrealism.CodeFeatures;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.Cell;
import org.almostrealism.graph.Receptor;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.layers.DefaultGradientPropagation;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * The backward {@link Cell} of a value that several consumers read: it sums the gradients pushed into
 * it and sends the sum to its receptor once per {@link BackwardPass}, after every consumer has
 * contributed, whatever the order in which they do so.
 *
 * <p>Each gradient is added as it arrives rather than captured and summed afterwards, because a
 * consumer that is itself fed by an accumulator clears the gradient it emitted once it is read.</p>
 *
 * @see BranchBlock
 * @see ParallelBlock
 * @author Michael Murray
 */
class GradientAccumulator implements Cell<PackedCollection>, CodeFeatures, Destroyable {
	/** Source of the {@link #forwardPosition positions} at which forward passes reach accumulated values. */
	private static final AtomicLong positions = new AtomicLong();

	/** Label of the operations this accumulator emits. */
	private final String name;

	/** Shape of the accumulated gradient. */
	private final TraversalPolicy shape;

	/**
	 * The accumulated sum, allocated the first time a backward pass needs it (see {@link #gradient()}),
	 * or {@code null} before then.
	 */
	private PackedCollection gradient;

	/** Receives the sum when it is {@link #release() released}; may be {@code null}. */
	private Receptor<PackedCollection> upstream;

	/** When the most recent forward pass reached the accumulated value, relative to other values. */
	private long forwardPosition;

	/**
	 * Creates an accumulator for gradients of the given shape.
	 *
	 * @param name  label of the operations it emits
	 * @param shape the shape of the gradients
	 */
	GradientAccumulator(String name, TraversalPolicy shape) {
		this.name = name;
		this.shape = shape;
	}

	/** Records that the forward pass being built has reached the value whose gradient is accumulated. */
	void reachForward() { forwardPosition = positions.incrementAndGet(); }

	/**
	 * Returns when the most recent forward pass reached the accumulated value: a value computed from
	 * another has the greater position.
	 *
	 * @return the position, or zero if no forward pass has reached the value
	 */
	long getForwardPosition() { return forwardPosition; }

	/**
	 * {@inheritDoc}
	 *
	 * <p>Adds the gradient to the sum, which is sent upstream when the {@link BackwardPass} releases
	 * this accumulator.</p>
	 */
	@Override
	public Supplier<Runnable> push(Producer<PackedCollection> input) {
		return contribute(() -> {
			OperationList ops = new OperationList(name + " Aggregate");
			ops.add(a(name + " aggregate", p(gradient().each()), add(p(gradient().each()), input)));
			if (DefaultGradientPropagation.enableDiagnosticGrad) {
				ops.add(() -> () -> gradient().print());
			}
			return ops;
		});
	}

	/**
	 * Builds the operations of a push that contributes gradients to this accumulator, either
	 * directly ({@link #push}) or through the backward cells whose receptor it is (the backward
	 * cell of a {@link ParallelBlock}, which distributes its gradient to its children). The
	 * accumulator is recorded for release by the {@link BackwardPass} open on this thread, which
	 * is opened for this push if there is none, so its sum is sent upstream once, after every
	 * contribution of the pass.
	 *
	 * @param contributions builds the operations that add to the sum
	 * @return the operations of the push, followed by those of the releases of a pass it opened
	 */
	Supplier<Runnable> contribute(Supplier<Supplier<Runnable>> contributions) {
		return BackwardPass.build(() -> {
			BackwardPass.defer(this);
			return contributions.get();
		});
	}

	/**
	 * Sends the sum upstream and clears it for the next step.
	 *
	 * @return the operations that do so
	 */
	Supplier<Runnable> release() {
		OperationList ops = new OperationList(name + " Backward");
		if (upstream != null) ops.add(upstream.push(p(gradient())));
		ops.add(a(name + " clear", p(gradient().each()), c(0.0)));
		return ops;
	}

	/** {@inheritDoc} */
	@Override
	public void setReceptor(Receptor<PackedCollection> r) {
		Cell.warnReceptorReplacement(this, upstream);
		this.upstream = r;
	}

	/** {@inheritDoc} */
	@Override
	public Receptor<PackedCollection> getReceptor() { return upstream; }

	/**
	 * Returns the buffer the gradients are accumulated into, allocating it the first time a backward
	 * pass is built. An accumulator used only for inference never builds one, so it never holds a
	 * buffer the size of its value that nothing reads.
	 *
	 * @return the gradient accumulation buffer
	 */
	private synchronized PackedCollection gradient() {
		if (gradient == null) gradient = new PackedCollection(shape);
		return gradient;
	}

	/** {@inheritDoc} */
	@Override
	public void destroy() {
		Destroyable.destroy(gradient);
	}
}
