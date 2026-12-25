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

package org.almostrealism.layers;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Owned;
import io.almostrealism.relation.Producer;
import io.almostrealism.uml.Named;
import org.almostrealism.CodeFeatures;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.Cell;
import org.almostrealism.graph.Receptor;
import org.almostrealism.hardware.OperationList;

import java.util.function.Supplier;

/**
 * The backward {@link Cell} of a value that several consumers read: it adds up the gradients the
 * consumers push into it and sends their sum to its {@link #setReceptor(Receptor) receptor} once.
 *
 * <p>Every consumer pushes its gradient in the same way and in any order, and one that never pushes a
 * gradient contributes nothing. The sum is sent, and the buffer that held it cleared for the next
 * step, by the {@link #release()} that the {@link BackwardPass} being built places after the last
 * gradient the cell receives in that pass. The sum must be read by the operations the receptor returns:
 * after them the buffer is zero.</p>
 *
 * <p>The buffer is allocated when a backward pass first needs it, so a model used only for inference
 * holds no gradient memory.</p>
 *
 * <p>A {@link org.almostrealism.graph.SummationCell} also sums what is pushed into it, but it is a
 * {@link org.almostrealism.time.Temporal} cell of the forward graph: it holds a single value and a
 * second buffer it is copied to, both allocated when it is created, and a clock decides when its
 * {@code tick()} sends the value. This cell holds a value of any shape, and the consumers that push
 * into it decide when its sum is complete.</p>
 *
 * @see org.almostrealism.model.BranchBlock
 * @see org.almostrealism.model.ParallelBlock
 */
public class GradientAccumulationCell implements Cell<PackedCollection>, Named, Destroyable, CodeFeatures {
	/** Names the value whose gradient this is, in the operations of the backward pass. */
	private final String name;

	/** The shape of the gradient. */
	private final TraversalPolicy shape;

	/** The sum of the gradients received so far, or {@code null} until a backward pass is built. */
	@Owned private PackedCollection gradient;

	/** Receives the sum, or {@code null} when nothing upstream takes a gradient. */
	private Receptor<PackedCollection> upstream;

	/**
	 * Creates a cell with no receptor.
	 *
	 * @param name  names the value whose gradient this is
	 * @param shape the shape of the gradient
	 */
	public GradientAccumulationCell(String name, TraversalPolicy shape) {
		this.name = name;
		this.shape = shape;
	}

	/** {@inheritDoc} */
	@Override
	public String getName() { return name; }

	/**
	 * {@inheritDoc}
	 *
	 * <p>Adds one consumer's gradient to the sum. The sum is sent upstream at the end of the
	 * {@link BackwardPass} being built, or directly after this gradient when none is.</p>
	 *
	 * @param input the gradient, of the same total size as the value
	 * @return the operation that adds the gradient
	 */
	@Override
	public Supplier<Runnable> push(Producer<PackedCollection> input) {
		return push(input, shape.traverse(0), 0);
	}

	/**
	 * Adds the gradient of a contiguous part of the value to the same part of the sum. A consumer that
	 * reads only this part has no gradient for the rest of the value, so the rest of the sum is left
	 * as it is.
	 *
	 * @param input  the gradient of the part, of the same total size as {@code part}
	 * @param part   the shape of the part
	 * @param offset the position in the value of the first element of the part
	 * @return the operation that adds the gradient
	 */
	protected Supplier<Runnable> push(Producer<PackedCollection> input, TraversalPolicy part, int offset) {
		return BackwardPass.join(name + " backward", pass -> {
			pass.open(this);

			PackedCollection sum = gradient().range(part, offset);
			Supplier<Runnable> add = a(name + " aggregate", p(sum.each()), add(p(sum.each()), input));
			if (!DefaultGradientPropagation.enableDiagnosticGrad) return add;

			OperationList op = new OperationList(name + " aggregate");
			op.add(add);
			op.add(() -> () -> gradient().print());
			return op;
		});
	}

	/**
	 * Creates the operations that send the sum upstream and clear it for the next step. They must run
	 * after every gradient of the pass has been added, which is where {@link BackwardPass} puts them.
	 *
	 * @return the operations that end this cell's part of a backward pass
	 */
	protected Supplier<Runnable> release() {
		OperationList op = new OperationList(name + " release");
		if (upstream != null) op.add(upstream.push(p(gradient())));
		op.add(a(name + " clear", p(gradient().each()), c(0.0)));
		return op;
	}

	/** {@inheritDoc} */
	@Override
	public void setReceptor(Receptor<PackedCollection> upstream) {
		Cell.warnReceptorReplacement(this, this.upstream);
		this.upstream = upstream;
	}

	/** {@inheritDoc} */
	@Override
	public Receptor<PackedCollection> getReceptor() { return upstream; }

	/**
	 * Returns the buffer holding the sum, allocating it the first time a backward pass is built.
	 *
	 * @return the accumulation buffer
	 */
	private synchronized PackedCollection gradient() {
		if (gradient == null) gradient = new PackedCollection(shape);
		return gradient;
	}
}
