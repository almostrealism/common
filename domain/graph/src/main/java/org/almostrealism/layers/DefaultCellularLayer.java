/*
 * Copyright 2025 Michael Murray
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
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.relation.Producer;
import io.almostrealism.uml.Nameable;
import org.almostrealism.CodeFeatures;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.Cell;
import org.almostrealism.graph.CellAdapter;
import org.almostrealism.graph.Receptor;
import org.almostrealism.hardware.HardwareFeatures;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.hardware.mem.MemorySharingRegime;

import java.util.Collections;
import java.util.List;
import java.util.function.Supplier;

/**
 * The standard implementation of {@link CellularLayer} that manages forward and backward
 * cells, input/output tracking, and weight management.
 *
 * <p>{@code DefaultCellularLayer} wraps a forward cell and a backward cell, adding
 * optional input/output recording for debugging and gradient computation. When
 * tracking is enabled (via {@link #init(TraversalPolicy, boolean, boolean)}), the
 * layer captures its input and output in {@link PackedCollection} buffers so that
 * backpropagation can access the recorded forward-pass data.</p>
 *
 * <p>The layer manages a pipeline of internal cells:</p>
 * <ul>
 *   <li><b>entry</b> - Optionally records the input and forwards it</li>
 *   <li><b>forward</b> - The user-supplied transformation cell</li>
 *   <li><b>exit</b> - Records the output</li>
 * </ul>
 *
 * @see CellularLayer
 * @see LayerFeatures
 * @author Michael Murray
 */
public class DefaultCellularLayer implements CellularLayer, CodeFeatures, Learning, Tracking, Nameable {
	/** The expected input shape, set during {@link #init(TraversalPolicy, boolean, boolean)}. */
	private TraversalPolicy inputShape;

	/** The shape of output data produced by this layer. */
	private final TraversalPolicy outputShape;

	/** The setup operation for this layer, run before forward passes. */
	private final Supplier<Runnable> setup;

	/** The forward-pass transformation cell. */
	private Cell<PackedCollection> forward;

	/** The backward-pass gradient cell. */
	private Cell<PackedCollection> backward;

	/** The learnable parameters for this layer. */
	private List<PackedCollection> weights;

	/**
	 * The collections allocated for this layer, which it releases when it is destroyed: those of
	 * its {@link #weights}, and any other state the layer alone writes and reads, such as the
	 * record of an auxiliary input. It borrows every other weight from whoever supplied it, and
	 * that weight outlives the layer.
	 */
	private List<PackedCollection> owned;

	/** The entry cell that optionally records input and forwards it. */
	private Cell<PackedCollection> entry;

	/** The exit cell that records the forward cell's output. */
	private Cell<PackedCollection> exit;

	/** The combined forward cell exposed to external callers. */
	private Cell<PackedCollection> fw;

	/** An optional monitoring receptor for NaN/zero detection on output. */
	private Receptor<PackedCollection> monitor;

	/** The human-readable name for this layer, used in logging and diagnostics. */
	private String name;

	/** Optional compute requirements to apply to operations in this layer. */
	private List<ComputeRequirement> requirements;

	/** Whether the entry cell records forward-pass inputs for use during backpropagation. */
	private boolean inputTrackingEnabled;

	/**
	 * The recorded forward-pass input. A layer initialized with input tracking holds it from
	 * {@link #init} on, so the layer owns every allocation it will need from the moment it is
	 * built. Turning tracking off releases it; turning tracking on again lets a new one be created
	 * when it is next needed, by the first push of the entry cell or by {@link #getInput()}.
	 */
	private PackedCollection input;

	/**
	 * The recorded forward-pass output. It is created when it is first needed rather than
	 * by {@link #init}: by the first push of this layer's cells, or by {@link #getOutput()}.
	 * Unless it is {@link #retainOutput() retained} it is
	 * {@link PackedCollection#setTransient(boolean) transient}, so that a
	 * {@link MemorySharingRegime} may share its memory with other transient memory.
	 */
	private PackedCollection output;

	/**
	 * Whether this layer records its output, as requested from {@link #init}. The
	 * {@link #output} field cannot serve as this flag, because the buffer is created lazily.
	 */
	private boolean outputTracking;

	/** Whether the output must keep a buffer of its own, never shared with other memory. */
	private boolean outputRetained;

	/**
	 * Creates a layer with a no-op setup operation and no learnable weights.
	 *
	 * <p>The output shape is inferred from the forward cell's shape.</p>
	 *
	 * @param name     a human-readable label used in logging and diagnostics
	 * @param forward  the forward-pass transformation cell
	 * @param backward the backward-pass gradient cell
	 */
	public DefaultCellularLayer(String name,
								Cell<PackedCollection> forward,
								Cell<PackedCollection> backward) {
		this(name, forward, backward, new OperationList());
	}

	/**
	 * Creates a layer with a custom setup operation and no learnable weights.
	 *
	 * <p>The output shape is inferred from the forward cell's shape.</p>
	 *
	 * @param name     a human-readable label used in logging and diagnostics
	 * @param forward  the forward-pass transformation cell
	 * @param backward the backward-pass gradient cell
	 * @param setup    the setup operation to run before the first forward pass
	 */
	public DefaultCellularLayer(String name,
								Cell<PackedCollection> forward,
								Cell<PackedCollection> backward,
								Supplier<Runnable> setup) {
		this(name, forward, backward, Collections.emptyList(), setup);
	}

	/**
	 * Creates a layer with learnable weights, inferring the output shape from the forward cell.
	 *
	 * @param name     a human-readable label used in logging and diagnostics
	 * @param forward  the forward-pass transformation cell
	 * @param backward the backward-pass gradient cell
	 * @param weights  the learnable parameter collections for this layer
	 * @param setup    the setup operation to run before the first forward pass
	 * @throws IllegalArgumentException if the output shape cannot be inferred from the forward cell
	 */
	public DefaultCellularLayer(String name,
								Cell<PackedCollection> forward,
								Cell<PackedCollection> backward,
								List<PackedCollection> weights,
								Supplier<Runnable> setup) {
		this(name, Component.shape(forward).orElseThrow(IllegalArgumentException::new), forward, backward, weights, setup);
	}

	/**
	 * Creates a layer with an explicit output shape, no weights, and a no-op setup.
	 *
	 * @param name        a human-readable label used in logging and diagnostics
	 * @param outputShape the shape produced by the forward cell
	 * @param forward     the forward-pass transformation cell
	 * @param backward    the backward-pass gradient cell
	 */
	public DefaultCellularLayer(String name,
								TraversalPolicy outputShape,
								Cell<PackedCollection> forward,
								Cell<PackedCollection> backward) {
		this(name, outputShape, forward, backward, Collections.emptyList(), new OperationList());
	}

	/**
	 * Creates a layer that borrows its weights, leaving them alive when it is destroyed.
	 *
	 * @param name        a human-readable label used in logging and diagnostics
	 * @param outputShape the shape produced by the forward cell
	 * @param forward     the forward-pass transformation cell
	 * @param backward    the backward-pass gradient cell
	 * @param weights     the learnable parameter collections for this layer
	 * @param setup       the setup operation to run before the first forward pass
	 */
	public DefaultCellularLayer(String name,
								TraversalPolicy outputShape,
								Cell<PackedCollection> forward,
								Cell<PackedCollection> backward,
								List<PackedCollection> weights,
								Supplier<Runnable> setup) {
		this(name, outputShape, forward, backward, weights, Collections.emptyList(), setup);
	}

	/**
	 * Full constructor that sets all fields directly.
	 *
	 * @param name        a human-readable label used in logging and diagnostics
	 * @param outputShape the shape produced by the forward cell
	 * @param forward     the forward-pass transformation cell
	 * @param backward    the backward-pass gradient cell
	 * @param weights     the learnable parameter collections for this layer
	 * @param owned       the collections that were allocated for this layer, among its weights or
	 *                    other state it alone uses, which it releases when it is destroyed; the
	 *                    other weights belong to whoever supplied them, such as a
	 *                    {@code StateDictionary}, and outlive the layer
	 * @param setup       the setup operation to run before the first forward pass
	 */
	public DefaultCellularLayer(String name,
								TraversalPolicy outputShape,
								Cell<PackedCollection> forward,
								Cell<PackedCollection> backward,
								List<PackedCollection> weights,
								List<PackedCollection> owned,
								Supplier<Runnable> setup) {
		setName(name);
		this.owned = owned;
		this.outputShape = outputShape;
		this.setup = setup;
		this.forward = forward;
		this.backward = backward;
		this.weights = weights;
	}

	@Override
	public void setName(String name) { this.name = name; }

	@Override
	public String getName() { return name; }

	public List<ComputeRequirement> getComputeRequirements() { return requirements; }

	@Override
	public void setComputeRequirements(List<ComputeRequirement> requirements) { this.requirements = requirements; }

	/**
	 * Initializes tracking buffers and wires up the entry/exit pipeline.
	 *
	 * <p>When {@code outputTracking} is true, the forward cell is wrapped so that every push
	 * copies its result into an output buffer. That buffer is not allocated here: it is created
	 * the first time a push of this layer's cells, or a call to {@link #getOutput()}, needs it.
	 * When {@code inputTracking} is additionally true, the entry cell copies each incoming value
	 * into an input buffer before forwarding it; that buffer is allocated here, for the given
	 * shape. An input buffer created before this call is destroyed first, since it has the shape
	 * the layer was initialized with then.</p>
	 *
	 * <p>Inputs and outputs are recorded with kernel assignments. The input record is a
	 * computation, and a list of computations with one count is compiled into a single kernel
	 * whose threads run the record and the forward computation together. A forward computation
	 * that read the recorded buffer at an element another thread writes (a softmax reads every
	 * element) would then race with the record, so the forward cell is given the incoming value
	 * itself and the record is only kept for the backward pass.</p>
	 *
	 * @param inputShape    the expected shape of data arriving at this layer's forward cell
	 * @param inputTracking whether to capture the forward-pass input in a buffer
	 * @param outputTracking whether to capture the forward-pass output in a buffer
	 * @throws UnsupportedOperationException if {@code inputTracking} is true but
	 *                                        {@code outputTracking} is false
	 */
	public void init(TraversalPolicy inputShape, boolean inputTracking, boolean outputTracking) {
		this.inputShape = inputShape;

		if (!outputTracking) {
			if (inputTracking) throw new UnsupportedOperationException();
			return;
		}

		this.inputTrackingEnabled = inputTracking;
		releaseInput();
		getInput();
		this.outputTracking = outputTracking;

		this.entry = new EntryCell();
		this.entry.setReceptor(forward);

		this.exit = new ExitCell();
		this.forward.setReceptor(exit);
	}

	/**
	 * The first cell of this layer's pipeline: it records the incoming value in the input buffer
	 * while input tracking is enabled, and forwards the value to the forward cell. Whether to
	 * record is decided on every push from the current input buffer, so that
	 * {@link #setInputTracking(boolean)} takes effect without rebuilding the pipeline.
	 */
	private class EntryCell extends CellAdapter<PackedCollection> {
		/**
		 * Forwards the incoming value to the forward cell, first recording it in the input buffer
		 * when input tracking is enabled (see {@link #init(TraversalPolicy, boolean, boolean)}).
		 *
		 * @param in the incoming value
		 * @return the operation that records and forwards the value
		 */
		@Override
		public Supplier<Runnable> push(Producer<PackedCollection> in) {
			Receptor<PackedCollection> next = getReceptor();
			PackedCollection recorded = getInput();
			if (recorded == null) return next.push(in);

			OperationList op = new OperationList(DefaultCellularLayer.this.getName() + " layer (Entry)");
			op.add(into(DefaultCellularLayer.this.getName() + " layer (Input Record)", in, p(recorded),
					false, getComputeRequirements()));
			if (HardwareFeatures.outputMonitoring) {
				op.add(new MonitorReceptor(DefaultCellularLayer.this.getName() + " layer (Input Monitor)",
						getInputShape(), getOutputShape())
						.push(p(recorded)));
			}

			op.add(next.push(in));
			return op;
		}
	}

	/**
	 * The last cell of this layer's pipeline: it records the forward cell's result in the output
	 * buffer, which is where the layer's output is read from.
	 */
	private class ExitCell extends CellAdapter<PackedCollection> {
		/**
		 * Records the forward cell's result in the output buffer.
		 *
		 * @param in the forward cell's result
		 * @return the operation that records the result
		 */
		@Override
		public Supplier<Runnable> push(Producer<PackedCollection> in) {
			return output(in, p(outputForPush()));
		}
	}

	/**
	 * Reconfigures whether this layer tracks (copies) its input during the forward pass.
	 * When {@code inputTracking} is {@code true}, the entry cell copies input data into
	 * a dedicated buffer before forwarding, enabling backpropagation to access the original
	 * input. When {@code false}, the entry cell passes input through without copying,
	 * eliminating overhead for inference-only execution.
	 *
	 * <p>The entry cell decides on every push, from {@link #getInput()}, whether to copy or pass
	 * through, so the existing entry cell automatically uses the correct path on the next forward
	 * pass. No cell rebuild is needed.</p>
	 *
	 * <p>Turning tracking off releases the input buffer, and turning it on again lets a new one be
	 * created when it is next needed. A backward cell that reads the recorded input must therefore
	 * obtain it from {@link #getInput()} when it is pushed, as the {@link BackPropagationCell}s
	 * wired by {@link LayerFeatures} do, rather than keep the buffer it saw when it was wired.</p>
	 *
	 * <p>Must be called before the computation graph is optimized (i.e., before
	 * {@code Process.optimize()} or {@code OperationList.flatten().optimize()}).
	 * Calling it after optimization has undefined behavior.</p>
	 *
	 * @param inputTracking whether to enable input tracking for this layer
	 * @throws IllegalStateException if the layer has not been initialized via {@link #init}
	 */
	@Override
	public void setInputTracking(boolean inputTracking) {
		if (!this.outputTracking) {
			throw new IllegalStateException("Layer has not been initialized");
		}

		if (this.inputTrackingEnabled == inputTracking) {
			return;
		}

		this.inputTrackingEnabled = inputTracking;
		if (!inputTracking) releaseInput();
	}

	/** Destroys the input buffer, if one has been created, so that the next one is created anew. */
	private void releaseInput() {
		Destroyable.destroy(input);
		input = null;
	}

	/**
	 * Returns whether the entry cell records forward-pass inputs, as last set by {@link #init}
	 * or {@link #setInputTracking(boolean)}. A compile without backpropagation turns it off.
	 *
	 * @return true when inputs are recorded for the backward pass
	 */
	public boolean isInputTracking() { return inputTrackingEnabled; }

	/**
	 * Builds the output recording operation, optionally appending a monitor push.
	 *
	 * @param in  the producer whose value is to be recorded
	 * @param out the destination buffer producer
	 * @return an operation that copies {@code in} into {@code out} and, if a monitor is
	 *         set, additionally pushes {@code out} to {@link #getMonitor()}
	 */
	private Supplier<Runnable> output(Producer<PackedCollection> in, Producer<PackedCollection> out) {
		Supplier<Runnable> o = into(getName() + " layer " +
				getInputShape() + "->" + getOutputShape(), in, out, false,
				getComputeRequirements());
		if (getMonitor() == null) {
			return o;
		}

		OperationList op = new OperationList(getName() + " layer (Output and Monitor)");
		op.add(o);
		op.add(getMonitor().push(out));
		return op;
	}

	/**
	 * Returns the recorded forward-pass input, or {@code null} if input tracking is disabled.
	 * The buffer is created by this call if input tracking is enabled and no push has created
	 * it yet.
	 *
	 * @return the input buffer populated during the last forward pass, or {@code null}
	 */
	public PackedCollection getInput() {
		if (input == null && inputTrackingEnabled) {
			input = new PackedCollection(inputShape);
		}

		return input;
	}

	/**
	 * Returns the recorded forward-pass output, or {@code null} if output tracking is disabled.
	 * The buffer is created by this call if no push has created it yet.
	 *
	 * <p>The output is transient memory, which a model compiled for inference shares with other
	 * transient memory whose contents are never needed at the same time (see
	 * {@link MemorySharingRegime}); a shared output holds this layer's values only between this
	 * layer's write and the next write by memory sharing it. Such an output is not returned: a
	 * caller that needs it after a pass calls {@link #retainOutput()} before the model is
	 * compiled. When the compiled model is destroyed, the shared memory is released and a new
	 * output is created the next time it is needed.</p>
	 *
	 * @return the output buffer populated during the last forward pass, or {@code null}
	 * @throws IllegalStateException if the output shares memory with other memory
	 */
	public PackedCollection getOutput() {
		if (isOutputShared()) {
			throw new IllegalStateException("The output of " + getName() + " shares memory with other " +
					"memory of a model compiled for inference, and is overwritten during each pass; " +
					"call retainOutput() on the layer, or retain the outputs of its Model, before compiling");
		}

		return outputTracking ? output() : null;
	}

	/**
	 * Returns the output buffer for a push of this layer's cells, creating it if needed.
	 *
	 * @return the output buffer the pushed operations write and read
	 * @throws IllegalStateException if the output shares memory with other memory, which is to
	 *                               say the layer belongs to a model that was already compiled for
	 *                               inference with memory sharing and is still in use
	 */
	private PackedCollection outputForPush() {
		if (isOutputShared()) {
			throw new IllegalStateException("The output of " + getName() + " shares memory with other " +
					"memory of a model compiled for inference with memory sharing; that model " +
					"cannot be compiled again while the compiled model is in use");
		}

		return output();
	}

	/**
	 * Returns the output buffer, creating it when there is none, or when the one there is has
	 * no memory because the {@link MemorySharingRegime} it was shared under was released.
	 *
	 * @return the output buffer
	 */
	private PackedCollection output() {
		if (output == null || output.isDestroyed()) {
			output = new PackedCollection(outputShape);
			output.setTransient(!outputRetained);
		}

		return output;
	}

	/**
	 * Keeps a buffer of this layer's own for its output, so that it is never shared with other
	 * memory when the model is compiled for inference and {@link #getOutput()} remains valid
	 * after a pass. It must be called before the model is compiled.
	 *
	 * @throws IllegalStateException if the output already shares memory with other memory
	 */
	public void retainOutput() {
		if (isOutputShared()) {
			throw new IllegalStateException("The output of " + getName() + " is already shared");
		}

		this.outputRetained = true;
		if (output != null) output.setTransient(false);
	}

	/**
	 * Returns whether {@link #retainOutput()} has been called on this layer.
	 *
	 * @return true when the output keeps a buffer of its own
	 */
	public boolean isOutputRetained() { return outputRetained; }

	/**
	 * Returns whether the output of this layer shares memory with other memory, which is the
	 * case for most layers of a model compiled for inference while the compiled model is in use:
	 * the transient output has been moved onto shared memory. {@link #getOutput()} throws while
	 * it does.
	 *
	 * @return true when the output is shared
	 */
	public boolean isOutputShared() {
		return output != null && output.isTransient() && output.getDelegate() != null;
	}

	/** {@inheritDoc} */
	@Override
	public Supplier<Runnable> setup() { return setup; }

	/**
	 * Returns the optional monitoring receptor for this layer's output.
	 *
	 * @return the monitor receptor, or {@code null} if none has been set
	 */
	public Receptor<PackedCollection> getMonitor() {
		return monitor;
	}

	/**
	 * Sets an optional monitoring receptor that receives the recorded output on every
	 * forward pass, useful for NaN/zero detection and diagnostics.
	 *
	 * @param monitor the receptor to notify after each output recording, or {@code null}
	 *                to disable monitoring
	 */
	public void setMonitor(Receptor<PackedCollection> monitor) {
		this.monitor = monitor;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>When output tracking is disabled, returns the raw forward cell directly.
	 * When output tracking is enabled, returns a composite cell that first pushes
	 * through the entry/forward/exit pipeline and then forwards the recorded output
	 * to any downstream receptor.</p>
	 */
	@Override
	public Cell<PackedCollection> getForward() {
		if (!this.outputTracking) {
			return this.forward;
		} else if (fw == null) {
			fw = Cell.of((in, next) -> {
				OperationList op = new OperationList(getName() + " Layer (Forward)");
				op.add(entry.push(in));
				if (next != null) op.add(next.push(p(outputForPush())));
				return op;
			});
		}

		return fw;
	}

	/**
	 * Replaces the backward-pass gradient cell.
	 *
	 * <p>This is used when the backward cell must be constructed separately from the
	 * forward cell and assigned after initial construction.</p>
	 *
	 * @param backward the new backward cell to use for gradient propagation
	 */
	public void setBackward(Cell<PackedCollection> backward) {
		this.backward = backward;
	}

	/** {@inheritDoc} */
	@Override
	public Cell<PackedCollection> getBackward() {
		return backward;
	}

	/** {@inheritDoc} */
	@Override
	public TraversalPolicy getInputShape() { return inputShape; }

	/** {@inheritDoc} */
	@Override
	public TraversalPolicy getOutputShape() { return outputShape; }

	/** {@inheritDoc} */
	@Override
	public List<PackedCollection> getWeights() { return weights; }

	/**
	 * {@inheritDoc}
	 *
	 * <p>Delegates the update to the forward cell if it implements {@link Learning}, and
	 * likewise to the backward cell.</p>
	 */
	@Override
	public void setParameterUpdate(ParameterUpdate<PackedCollection> update) {
		if (forward instanceof Learning) ((Learning) forward).setParameterUpdate(update);
		if (backward instanceof Learning) ((Learning) backward).setParameterUpdate(update);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Releases all resources held by this layer, including the forward and backward cells,
	 * the input/output tracking buffers, the setup operation, and the weights that were
	 * allocated for it; weights it borrows are left to whoever supplied them.
	 * An output that shares memory belongs to the {@link MemorySharingRegime} that shares it,
	 * and is released with it rather than here.
	 * After this call the layer is no longer usable: input and output tracking are turned off,
	 * so {@link #getInput()} and {@link #getOutput()} return {@code null} instead of creating a
	 * new buffer that nothing would release.</p>
	 */
	@Override
	public void destroy() {
		Destroyable.destroy(forward);
		Destroyable.destroy(backward);
		inputTrackingEnabled = false;
		releaseInput();
		outputTracking = false;
		if (!isOutputShared()) Destroyable.destroy(output);
		Destroyable.destroy(setup);

		owned.forEach(PackedCollection::destroy);
		owned = Collections.emptyList();
		weights = null;

		forward = null;
		backward = null;
		output = null;
		entry = null;
	}

	/**
	 * {@inheritDoc}
	 *
	 * @return a human-readable string of the form {@code "name inputShape->outputShape"}
	 */
	@Override
	public String describe() {
		return getName() + " " + getInputShape() + "->" + getOutputShape();
	}
}
