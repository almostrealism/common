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
import io.almostrealism.compute.ParallelProcess;
import io.almostrealism.compute.Process;
import io.almostrealism.concurrent.Submittable;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.profile.OperationProfile;
import io.almostrealism.streams.Semaphore;
import org.almostrealism.CodeFeatures;
import org.almostrealism.Ops;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.CollectionContainer;
import org.almostrealism.graph.Cell;
import org.almostrealism.graph.Receptor;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.hardware.mem.MemorySharingRegime;
import org.almostrealism.io.Console;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.io.SystemUtils;
import org.almostrealism.layers.Layer;
import org.almostrealism.layers.LayerFeatures;

import java.util.ArrayList;
import java.util.List;

/**
 * An optimized, executable version of a {@link Model} that is ready for inference
 * and optionally training. CompiledModel encapsulates the compiled forward and
 * backward pass operations for efficient execution.
 *
 * <p>CompiledModel is produced by calling {@link Model#compile()} and provides:</p>
 * <ul>
 *   <li>Optimized forward pass execution via {@link #forward(PackedCollection, PackedCollection...)}</li>
 *   <li>Backward pass for gradient computation via {@link #backward(PackedCollection)}</li>
 *   <li>Model reset functionality via {@link #reset()}</li>
 * </ul>
 *
 * <h2>Inference Usage</h2>
 * <pre>{@code
 * Model model = new Model(shape(784));
 * // ... add layers ...
 * CompiledModel compiled = model.compile(false);  // Inference only
 *
 * PackedCollection output = compiled.forward(input);
 * }</pre>
 *
 * <h2>Training Usage</h2>
 * <pre>{@code
 * Model model = new Model(inputShape, learningRate);
 * // ... add layers ...
 * CompiledModel compiled = model.compile(true);  // Enable backprop
 *
 * // Training loop
 * for (int epoch = 0; epoch < epochs; epoch++) {
 *     for (batch : data) {
 *         PackedCollection output = compiled.forward(input);
 *         PackedCollection gradient = lossFunction.gradient(output, target);
 *         compiled.backward(gradient);
 *     }
 * }
 * }</pre>
 *
 * <h2>Multi-Input Models</h2>
 * <p>For models with auxiliary inputs:</p>
 * <pre>{@code
 * // Primary input + additional inputs as varargs
 * PackedCollection output = compiled.forward(query, key, value);
 * }</pre>
 *
 * <h2>Gradient Return</h2>
 * <p>When compiled with {@code returnGradient=true}, the backward pass returns
 * the gradient with respect to the input, useful for stacking models or computing
 * input sensitivities:</p>
 * <pre>{@code
 * CompiledModel compiled = model.compile(true, true);  // backprop + return gradient
 * PackedCollection inputGradient = compiled.backward(outputGradient);
 * }</pre>
 *
 * @see Model#compile()
 * @see Model#compile(boolean, boolean, OperationProfile)
 * @author Michael Murray
 */
public class CompiledModel implements Destroyable, CodeFeatures {
	/**
	 * Whether a compile without backpropagation establishes a {@link MemorySharingRegime} for
	 * its forward pass, which shares the memory of transient buffers, such as layer outputs,
	 * whose contents are never needed at the same time. Read from
	 * {@code AR_GRAPH_MEMORY_SHARING}; on unless that is set to {@code disabled}. It exists
	 * for equivalence runs and for bisecting.
	 */
	public static boolean enableMemorySharing =
			SystemUtils.isEnabled("AR_GRAPH_MEMORY_SHARING").orElse(true);

	/**
	 * Whether a compile that shares memory checks, after assigning it, that no step of the
	 * forward pass touches two buffers that share memory ({@link MemorySharingRegime#verify()}).
	 * Read from {@code AR_GRAPH_MEMORY_SHARING_VERIFY}; off by default.
	 */
	public static boolean enableMemorySharingVerification =
			SystemUtils.isEnabled("AR_GRAPH_MEMORY_SHARING_VERIFY").orElse(false);

	/** Containers of the inputs the forward pass reads (primary followed by auxiliary). */
	private final List<InputContainer> inputs;
	/** The collection the forward pass writes the model output into. */
	private final PackedCollection output;

	/** One-time setup/reset operation run before the first forward pass. */
	private final Runnable setup;
	/** Compiled forward-pass operation. */
	private final Runnable forward;

	/** Container of the gradient with respect to the model output, which the backward pass reads. */
	private final InputContainer outputGradient;
	/** The collection the backward pass writes the gradient with respect to the input into; may be {@code null}. */
	private final PackedCollection inputGradient;
	/** Compiled backward-pass operation; {@code null} when backprop is disabled. */
	private final Runnable backward;

	/** The regime sharing the transient memory of the forward pass; may be {@code null}. */
	private final MemorySharingRegime memorySharing;

	/**
	 * The regime that {@link MemorySharingRegime#retain() pins} the transient memory of passes
	 * compiled without sharing, so that no other compile moves it while this model is in use;
	 * may be {@code null}.
	 */
	private final MemorySharingRegime retainedMemory;

	/**
	 * The last forward cell of the source model, whose receptor
	 * {@link #compile(Model, boolean, boolean, OperationProfile)} set to deliver the
	 * {@link #getOutput() output}; {@code null} for a model that was not compiled from a
	 * {@link Model}, and after {@link #destroy()}.
	 */
	private Cell<PackedCollection> outputCell;

	/** The receptor the compile installed on {@link #outputCell}. */
	private Receptor<PackedCollection> outputReceptor;

	/** The receptor {@link #outputCell} had before the compile, restored by {@link #destroy()}. */
	private Receptor<PackedCollection> previousOutputReceptor;

	/**
	 * The first backward cell of the source model, whose receptor the compile set to deliver the
	 * gradient with respect to the input; {@code null} when that gradient is not returned.
	 */
	private Cell<PackedCollection> gradientCell;

	/** The receptor the compile installed on {@link #gradientCell}. */
	private Receptor<PackedCollection> gradientReceptor;

	/** The receptor {@link #gradientCell} had before the compile, restored by {@link #destroy()}. */
	private Receptor<PackedCollection> previousGradientReceptor;

	/**
	 * Creates a new compiled model with all required components.
	 * This constructor is typically called by {@link #compile(Model, boolean, boolean, OperationProfile)}.
	 *
	 * @param inputs         containers of all inputs the forward pass reads (primary + auxiliary)
	 * @param output         the collection the forward pass writes the output into
	 * @param setup          the setup/reset operation
	 * @param forward        the compiled forward pass operation
	 * @param outputGradient container of the gradient with respect to the output that the backward pass reads
	 * @param inputGradient  the collection the backward pass writes the gradient with respect to the
	 *                       input into, or {@code null} if the model does not return it
	 * @param backward       the compiled backward pass operation, or {@code null} without backprop
	 */
	protected CompiledModel(List<InputContainer> inputs, PackedCollection output,
							Runnable setup, Runnable forward,
							InputContainer outputGradient, PackedCollection inputGradient,
							Runnable backward) {
		this(inputs, output, setup, forward, outputGradient, inputGradient, backward, null, null);
	}

	/**
	 * Creates a new compiled model whose forward pass shares transient memory under the given regime.
	 *
	 * @param inputs         containers of all inputs the forward pass reads (primary + auxiliary)
	 * @param output         the collection the forward pass writes the output into
	 * @param setup          the setup/reset operation
	 * @param forward        the compiled forward pass operation
	 * @param outputGradient container of the gradient with respect to the output that the backward pass reads
	 * @param inputGradient  the collection the backward pass writes the gradient with respect to the
	 *                       input into, or {@code null} if the model does not return it
	 * @param backward       the compiled backward pass operation, or {@code null} without backprop
	 * @param memorySharing  the regime sharing the forward pass's transient memory, which this model
	 *                       releases when it is destroyed, or {@code null} if nothing is shared
	 * @param retainedMemory the regime pinning the transient memory of passes compiled without
	 *                       sharing, which this model releases when it is destroyed, or {@code null}
	 */
	protected CompiledModel(List<InputContainer> inputs, PackedCollection output,
							Runnable setup, Runnable forward,
							InputContainer outputGradient, PackedCollection inputGradient,
							Runnable backward, MemorySharingRegime memorySharing,
							MemorySharingRegime retainedMemory) {
		this.memorySharing = memorySharing;
		this.retainedMemory = retainedMemory;
		this.inputs = inputs;
		this.output = output;
		this.setup = setup;
		this.forward = forward;
		this.outputGradient = outputGradient;
		this.inputGradient = inputGradient;
		this.backward = backward;
	}

	/**
	 * Returns the primary input shape.
	 *
	 * @return the shape expected for the first input
	 */
	public TraversalPolicy getInputShape() { return getInputShape(0); }

	/**
	 * Returns the number of inputs this model expects.
	 *
	 * @return the number of inputs (primary + auxiliary)
	 */
	public int getInputCount() { return inputs.size(); }

	/**
	 * Returns the shape of a specific input.
	 *
	 * @param index the input index (0 = primary input)
	 * @return the shape expected for that input
	 */
	public TraversalPolicy getInputShape(int index) { return inputs.get(index).getShape(); }

	/**
	 * Returns the output shape.
	 *
	 * @return the shape of the model output
	 */
	public TraversalPolicy getOutputShape() { return output.getShape(); }

	/**
	 * Returns the collection the forward pass writes the model output into. It is the same
	 * collection for every pass, and holds a pass's result once that pass has completed.
	 *
	 * @return the output collection
	 */
	public PackedCollection getOutput() { return output; }

	/**
	 * Returns the regime sharing the transient memory of the forward pass, or {@code null} when
	 * the model was compiled with backpropagation, with {@link #enableMemorySharing} off, or
	 * with its {@link Model#setLayerOutputsRetained(boolean) layer outputs retained}. A regime
	 * that shared nothing is still returned; see {@link MemorySharingRegime#getFallbackReason()}.
	 *
	 * <p>The regime is returned for inspection only. This model owns it and releases it in
	 * {@link #destroy()}; a caller must never destroy it, because doing so detaches the shared
	 * layer buffers that later forward passes of this model still write to.
	 *
	 * @return the memory sharing regime, or {@code null}
	 */
	public MemorySharingRegime getMemorySharingRegime() { return memorySharing; }

	/**
	 * Executes the forward pass with the given inputs: the pass is issued as by
	 * {@link #submitForward(Semaphore, PackedCollection, PackedCollection...)} and waited for.
	 *
	 * @param input the primary input data
	 * @param args additional inputs for multi-input models
	 * @return the model output
	 */
	public PackedCollection forward(PackedCollection input, PackedCollection... args) {
		Semaphore completion = submitForward(null, input, args);
		if (completion != null) completion.waitFor();
		return getOutput();
	}

	/**
	 * Issues the forward pass with the given inputs, ordered after {@code dependsOn}, and returns
	 * its completion without waiting for it, so that a caller running several passes in sequence
	 * waits only where it reads a result on the host.
	 *
	 * <p>The inputs are bound to the pass as it is issued, so the next pass may be given other
	 * inputs as soon as this returns; the contents of these inputs must not change, and the
	 * {@link #getOutput() output} must not be read, until the returned completion has fired.</p>
	 *
	 * @param dependsOn the completion the pass must be ordered after, or {@code null}
	 * @param input     the primary input data
	 * @param args      additional inputs for multi-input models
	 * @return the completion of the pass, or {@code null} if nothing it issued remains in flight
	 */
	public Semaphore submitForward(Semaphore dependsOn, PackedCollection input, PackedCollection... args) {
		inputs.get(0).set(input);
		for (int i = 1; i < inputs.size(); i++) {
			int a = i - 1;
			inputs.get(i).set(a < args.length ? args[a] : null);
		}

		return Submittable.of(forward).submit(dependsOn);
	}

	/**
	 * Executes the backward pass with the given gradient: the pass is issued as by
	 * {@link #submitBackward(Semaphore, PackedCollection)} and waited for.
	 * This computes gradients and updates model parameters according to the
	 * parameter update strategy set during model construction.
	 *
	 * @param gradient the gradient of the loss with respect to model output
	 * @return the gradient with respect to input, or null if not configured to return gradients
	 */
	public PackedCollection backward(PackedCollection gradient) {
		Semaphore completion = submitBackward(null, gradient);
		if (completion != null) completion.waitFor();
		return inputGradient;
	}

	/**
	 * Issues the backward pass with the given gradient, ordered after {@code dependsOn}, and
	 * returns its completion without waiting for it. The parameter updates of the pass are made
	 * by the time the completion fires, so a forward pass that must see them is ordered after it.
	 *
	 * <p>The gradient is bound to the pass as it is issued; its contents must not change, and the
	 * gradient with respect to the input (when the model returns one) must not be read, until the
	 * returned completion has fired.</p>
	 *
	 * @param dependsOn the completion the pass must be ordered after, or {@code null}
	 * @param gradient  the gradient of the loss with respect to model output
	 * @return the completion of the pass, or {@code null} if nothing it issued remains in flight
	 */
	public Semaphore submitBackward(Semaphore dependsOn, PackedCollection gradient) {
		outputGradient.set(gradient);
		return Submittable.of(backward).submit(dependsOn);
	}

	/**
	 * Resets the model to its initial state.
	 * This runs the setup operations to reinitialize all layers.
	 */
	public void reset() {
		setup.run();
	}

	/**
	 * Destroys this compiled model and releases all resources.
	 * After calling this method, the model should not be used.
	 *
	 * <p><strong>Warning:</strong> this also releases memory that is shared with the
	 * originating {@link Model}. The forward and backward operations capture buffers
	 * owned by the model's layers (for example, the activation buffer that each layer's
	 * {@code BackPropagationCell} holds via {@code setForwardInput}). Destroying this
	 * {@link CompiledModel} frees those buffers, so the source {@link Model} must not be
	 * reused or recompiled afterward — a later compilation would wire its backward pass
	 * to released memory and fail with a {@link NullPointerException}. Build a fresh
	 * {@link Model} if another compilation is needed.</p>
	 *
	 * <p>The {@link #getMemorySharingRegime() memory sharing regime}, when there is one, is
	 * released too, and the buffers it shared are left without memory, to be replaced by their
	 * owners when they are needed again.</p>
	 *
	 * <p>The receptors the compile attached to the source model to deliver the
	 * {@link #getOutput() output} and the gradient with respect to the input are detached, and
	 * those two collections, which the compile allocated, are released, so a result still needed
	 * afterwards is copied out before this call. When a later compile of the same model chained its
	 * own receptors after these, they still write into the collections, which are then left
	 * alive. The source model may be destroyed before or after this one.</p>
	 */
	@Override
	public void destroy() {
		Destroyable.destroy(forward);
		Destroyable.destroy(backward);
		Destroyable.destroy(memorySharing);
		Destroyable.destroy(retainedMemory);

		if (detach(outputCell, outputReceptor, previousOutputReceptor)) output.destroy();
		if (detach(gradientCell, gradientReceptor, previousGradientReceptor)) inputGradient.destroy();

		outputCell = null;
		gradientCell = null;
	}

	/**
	 * Restores the receptor a cell of the source model had before the compile, unless a later
	 * compile has attached another one since. A cell left with no receptor, because the source
	 * model was destroyed first, has nothing to restore.
	 *
	 * @param cell      the cell, or {@code null} when the compile attached nothing
	 * @param installed the receptor the compile installed on it
	 * @param previous  the receptor it had before the compile
	 * @return {@code true} if nothing writes through {@code installed} any longer, so that the
	 *         collection it delivers to can be released
	 */
	private static boolean detach(Cell<PackedCollection> cell, Receptor<PackedCollection> installed,
								  Receptor<PackedCollection> previous) {
		if (cell == null) return false;

		Receptor<PackedCollection> current = cell.getReceptor();
		if (current != installed) return current == null;

		cell.setReceptor(previous);
		return true;
	}

	/**
	 * Records the receptors the compile installed on the source model's cells, together with the
	 * ones they replaced, so that {@link #destroy()} can restore them.
	 *
	 * @param lastForward              the last forward cell of the source model
	 * @param previousForwardReceptor  the receptor it had before the compile
	 * @param firstBackward            the first backward cell, or {@code null} when the gradient
	 *                                 with respect to the input is not returned
	 * @param previousBackwardReceptor the receptor the first backward cell had before the compile
	 */
	private void attachedTo(Cell<PackedCollection> lastForward,
							Receptor<PackedCollection> previousForwardReceptor,
							Cell<PackedCollection> firstBackward,
							Receptor<PackedCollection> previousBackwardReceptor) {
		this.outputCell = lastForward;
		this.outputReceptor = lastForward.getReceptor();
		this.previousOutputReceptor = previousForwardReceptor;

		if (firstBackward != null) {
			this.gradientCell = firstBackward;
			this.gradientReceptor = firstBackward.getReceptor();
			this.previousGradientReceptor = previousBackwardReceptor;
		}
	}

	/**
	 * Compiles the given model with backpropagation enabled and no operation profile.
	 *
	 * @param model the model to compile
	 * @return a compiled, ready-to-run model
	 */
	public static CompiledModel compile(Model model) {
		return compile(model, true, false, null);
	}

	/**
	 * Compiles the given model with backpropagation enabled and the provided operation profile.
	 *
	 * @param model   the model to compile
	 * @param profile the operation profile for timing instrumentation; may be {@code null}
	 * @return a compiled, ready-to-run model
	 */
	public static CompiledModel compile(Model model, OperationProfile profile) {
		return compile(model, true, false, profile);
	}

	/**
	 * Compiles the given model, optionally enabling backpropagation and gradient retrieval.
	 *
	 * <p>Without backpropagation, a {@link MemorySharingRegime} is established for the
	 * optimized forward list before it is compiled: transient buffers whose contents are never
	 * needed at the same time, which include the outputs of layers that are not
	 * {@link org.almostrealism.layers.DefaultCellularLayer#retainOutput() retained}, share memory.
	 * This is skipped when {@link #enableMemorySharing} is off and when the model's
	 * {@link Model#setLayerOutputsRetained(boolean) layer outputs are retained}; a compile that does
	 * not share instead {@link MemorySharingRegime#retain() pins} the transient memory its passes
	 * touch, so that a later compile that shares cannot move memory this one depends on (the
	 * activations a backward pass reads, for example) while it is in use. While the returned
	 * model is in use, the model it was compiled from cannot be compiled again: a later push of a
	 * layer whose output is shared throws. The returned model owns the regime; a compile that
	 * throws releases it before the exception propagates, and also restores the receptors this
	 * compile attached to the last forward cell and, when the input gradient is returned, to the
	 * first backward cell, releasing the output buffers they wrote into, so the model can be
	 * compiled again without running the failed compile's receivers.</p>
	 *
	 * <p>A compile without backpropagation turns off the input tracking of the model's layers,
	 * releasing their input buffers. A compile with backpropagation turns it on again (unless
	 * {@link Layer#ioTracking} is off), so a model compiled for inference can later be compiled
	 * for training; its backward cells read each layer's current input buffer when they are
	 * pushed, never one that was released.</p>
	 *
	 * @param model          the model to compile
	 * @param backprop       {@code true} to compile the backward pass
	 * @param returnGradient {@code true} to allocate and return the input gradient after backward
	 * @param profile        operation profile for timing instrumentation; may be {@code null}
	 * @return a compiled, ready-to-run model
	 */
	public static CompiledModel compile(Model model,
										boolean backprop, boolean returnGradient,
										OperationProfile profile) {
		model.recordCompilation();

		OperationList setupPass = new OperationList("CompiledModel Setup", model.getComputeRequirements());
		setupPass.add(model.setup());
		Runnable setup = Process.optimized(setupPass).get();

		List<InputContainer> inputs = new ArrayList<>();
		inputs.add(new InputContainer(model.firstBlock().getInputShape()));
		model.getInputs().forEach(p -> inputs.add(new InputContainer(p.getInputShape())));

		InputContainer outputGradient = new InputContainer(model.lastBlock().getOutputShape());

		PackedCollection output = new PackedCollection(model.lastBlock().getOutputShape());
		Receptor<PackedCollection> outputReceptor = out ->
				Ops.o().a("Model Forward Output", Ops.o().p(output), out);

		// Chain with existing receptor if one was set (e.g., via andThen() for cache writes)
		Cell<PackedCollection> lastForward = model.lastBlock().getForward();
		Receptor<PackedCollection> existingReceptor = lastForward.getReceptor();
		if (existingReceptor != null) {
			lastForward.setReceptor(Receptor.to(existingReceptor, outputReceptor));
		} else {
			lastForward.setReceptor(outputReceptor);
		}

		PackedCollection gradOut;
		Cell<PackedCollection> firstBackward = returnGradient ? model.firstBlock().getBackward() : null;
		Receptor<PackedCollection> existingBackwardReceptor = returnGradient ? firstBackward.getReceptor() : null;

		if (returnGradient) {
			gradOut = new PackedCollection(model.firstBlock().getInputShape());
			Receptor<PackedCollection> gradientReceptor = out ->
					Ops.o().a("Model Backward Output", Ops.o().p(gradOut), out);
			firstBackward.setReceptor(existingBackwardReceptor == null ? gradientReceptor :
					Receptor.to(existingBackwardReceptor, gradientReceptor));
		} else {
			gradOut = null;
		}

		if (!backprop) {
			model.setInputTracking(false);
		} else if (Layer.ioTracking) {
			model.setInputTracking(true);
		}

		boolean share = !backprop && enableMemorySharing && !model.isLayerOutputsRetained();
		MemorySharingRegime memorySharing = null;
		MemorySharingRegime retainedMemory = null;

		try {
			List<Cell<PackedCollection>> cells = model.forward();
			OperationList forward = new OperationList("CompiledModel Forward", model.getComputeRequirements());
			for (int i = cells.size() - 1; i >= 0; i--) {
				forward.add(cells.get(i).push(inputs.get(i)));
			}

			ParallelProcess<?, Runnable> p = forward.flatten().optimize();

			if (share) {
				memorySharing = new MemorySharingRegime(p);
				if (memorySharing.establish() && enableMemorySharingVerification) {
					memorySharing.verify();
				}
			}

			ParallelProcess<?, Runnable> q;

			if (backprop) {
				OperationList backward = new OperationList("CompiledModel Backward", model.getComputeRequirements());
				backward.add(model.backward().push(outputGradient));
				q = backward.flatten().optimize();
			} else {
				q = null;
			}

			if (!share) {
				OperationList passes = new OperationList("CompiledModel Passes");
				passes.add(p);
				if (q != null) passes.add(q);

				retainedMemory = new MemorySharingRegime(passes);
				retainedMemory.retain();
			}

			if (p instanceof OperationList) ((OperationList) p).setProfile(profile);
			if (q instanceof OperationList) ((OperationList) q).setProfile(profile);

			CompiledModel compiled = new CompiledModel(inputs, output, setup, p.get(),
					outputGradient, gradOut, q == null ? null : q.get(), memorySharing, retainedMemory);

			compiled.attachedTo(lastForward, existingReceptor, firstBackward, existingBackwardReceptor);
			compiled.reset();
			return compiled;
		} catch (RuntimeException | Error e) {
			if (memorySharing != null) memorySharing.destroy();
			if (retainedMemory != null) retainedMemory.destroy();
			lastForward.setReceptor(existingReceptor);
			output.destroy();

			if (returnGradient) {
				firstBackward.setReceptor(existingBackwardReceptor);
				gradOut.destroy();
			}

			throw e;
		}
	}

	/**
	 * The {@link CollectionContainer} of one input of a compiled pass: an input of the forward pass, or
	 * the gradient the backward pass receives. A pass binds the collection set on it as the pass is
	 * issued, and a copy of that collection is ordered after the work the pass depends on by the
	 * backend, rather than waiting for that work on the host before the collection is resolved.
	 *
	 * <p>It refuses a collection whose shape differs from the one the model was compiled for.</p>
	 */
	protected static class InputContainer extends CollectionContainer implements ConsoleFeatures {
		/**
		 * Creates the container of an input of the given shape.
		 *
		 * @param shape the shape of the input the model was compiled for
		 */
		public InputContainer(TraversalPolicy shape) {
			super(shape);
		}

		/**
		 * Sets the collection the next pass reads for this input. A missing input is reported
		 * but accepted; an input of a different shape is rejected, as by any
		 * {@link CollectionContainer}.
		 *
		 * @param input the collection the next pass reads for this input
		 * @throws IllegalArgumentException if the shape of {@code input} differs from the shape
		 *                                  of this input, ignoring the traversal axis
		 */
		@Override
		public void set(PackedCollection input) {
			if (input == null) warn("null input");
			super.set(input);
		}

		@Override
		public Console console() {
			return LayerFeatures.console;
		}
	}
}
