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

package org.almostrealism.model;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.lifecycle.Setup;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Owned;
import io.almostrealism.profile.OperationProfile;
import org.almostrealism.CodeFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.Cell;
import org.almostrealism.graph.CellularPropagation;
import org.almostrealism.graph.Receptor;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.layers.BackwardPass;
import org.almostrealism.layers.CapturedGradientCell;
import org.almostrealism.layers.Learning;
import org.almostrealism.layers.ParameterUpdate;
import org.almostrealism.layers.Tracking;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The top-level container for neural network models in the Almost Realism framework.
 * Model provides a high-level API for building, training, and executing neural networks
 * by composing blocks and managing their interconnections.
 *
 * <p>A Model consists of:</p>
 * <ul>
 *   <li>A main sequential block chain for the primary data flow</li>
 *   <li>Optional auxiliary input blocks for multi-input architectures</li>
 *   <li>A parameter update strategy for training</li>
 * </ul>
 *
 * <h2>Building Models</h2>
 * <p>Models are built by adding blocks sequentially:</p>
 * <pre>{@code
 * Model model = new Model(shape(784));
 * model.add(dense(256));
 * model.add(relu(model.getOutputShape()));
 * model.add(dense(10));
 * model.add(softmax());
 * }</pre>
 *
 * <h2>Training</h2>
 * <p>Models support gradient-based training through parameter updates:</p>
 * <pre>{@code
 * Model model = new Model(inputShape, learningRate);
 * CompiledModel compiled = model.compile(true);  // Enable backprop
 *
 * // Training loop
 * for (batch : data) {
 *     PackedCollection output = compiled.forward(input);
 *     PackedCollection gradient = computeGradient(output, target);
 *     compiled.backward(gradient);
 * }
 * }</pre>
 *
 * <h2>Multi-Input Models</h2>
 * <p>For models with multiple inputs (e.g., attention with queries, keys, values):</p>
 * <pre>{@code
 * Model model = new Model(queryShape);
 * model.addInput(keyBlock);
 * model.addInput(valueBlock);
 * model.add(attentionLayer);
 * }</pre>
 *
 * <h2>Compilation</h2>
 * <p>Before execution, models should be compiled for optimal performance:</p>
 * <ul>
 *   <li>{@link #compile()} - Compile with default settings (backprop enabled)</li>
 *   <li>{@link #compile(boolean)} - Control backpropagation support</li>
 *   <li>{@link #compile(OperationProfile)} - Compile with profiling</li>
 * </ul>
 *
 * @see Block
 * @see CompiledModel
 * @see SequentialBlock
 * @author Michael Murray
 */
public class Model implements Setup, Destroyable, Tracking, CodeFeatures {
	/** The learning rate of a model created without one. */
	private static final double DEFAULT_LEARNING_RATE = 1e-5;

	/** The sequential chain of blocks that constitutes this model's forward path. */
	private SequentialBlock blocks;
	/** Auxiliary input blocks whose outputs are injected at specific points in the forward path. */
	private List<Block> inputs;
	/** The auxiliary inputs whose outputs layers read from memory; see {@link #captureInput(Block)}. */
	@Owned private List<CapturedGradientCell> captures = new ArrayList<>();

	/**
	 * The parameter-update strategy installed on every block, {@link ParameterUpdate#excluding
	 * excluding} the {@link #frozen} weights; may be {@code null}.
	 */
	private ParameterUpdate<PackedCollection> parameterUpdate;

	/**
	 * Every {@link #parameterUpdate} this model has created. Backward passes compiled before one was
	 * replaced still use its memory, so all of them are kept until the model is destroyed.
	 */
	@Owned private List<ParameterUpdate<PackedCollection>> createdUpdates = new ArrayList<>();

	/** The weights training must leave unchanged, each compared by identity; see {@link #freeze(Collection)}. */
	private final Set<MemoryData> frozen = Collections.newSetFromMap(new IdentityHashMap<>());

	/** The number of times this model has been compiled; used to warn on repeated compilation. */
	private int compilations;

	/** The compute requirements every pass of a compilation is compiled and run under; may be {@code null}. */
	private List<ComputeRequirement> requirements;

	/** Whether every layer of this model keeps an output buffer of its own when compiled for inference. */
	private boolean layerOutputsRetained;

	/**
	 * Creates a new model with no initial shape.
	 */
	public Model() {
		this((TraversalPolicy) null);
	}

	/**
	 * Creates a new model with the specified input shape and default learning rate.
	 *
	 * @param shape the expected input shape for the model
	 */
	public Model(TraversalPolicy shape) {
		this(shape, DEFAULT_LEARNING_RATE);
	}

	/**
	 * Creates a new model with the specified input shape and learning rate.
	 *
	 * @param shape the expected input shape for the model
	 * @param learningRate the learning rate for gradient-based optimization
	 */
	public Model(TraversalPolicy shape, double learningRate) {
		this(shape, ParameterUpdate.scaled(learningRate));
	}

	/**
	 * Creates a new model with the specified input shape and parameter update strategy.
	 *
	 * @param shape the expected input shape for the model
	 * @param parameterUpdate the strategy for updating model parameters during training
	 */
	public Model(TraversalPolicy shape, ParameterUpdate<PackedCollection> parameterUpdate) {
		this(new SequentialBlock(shape), parameterUpdate);
	}

	/**
	 * Creates a new model with the default learning rate whose main chain is the given empty block,
	 * as {@link #Model(SequentialBlock, ParameterUpdate)} does.
	 *
	 * @param blocks the empty chain that the model's layers are added to; its input shape is the
	 *               model's
	 * @throws IllegalArgumentException if the chain already holds blocks
	 */
	public Model(SequentialBlock blocks) {
		this(blocks, ParameterUpdate.scaled(DEFAULT_LEARNING_RATE));
	}

	/**
	 * Creates a new model whose main chain is the given empty block, which the model owns from
	 * here on. A model whose layers are built over weights it creates passes a
	 * {@link WeightedBlock}, which then owns those weights and computes them during setup.
	 *
	 * @param blocks          the empty chain that the model's layers are added to; its input
	 *                        shape is the model's
	 * @param parameterUpdate the strategy for updating model parameters during training
	 * @throws IllegalArgumentException if the chain already holds blocks
	 */
	public Model(SequentialBlock blocks, ParameterUpdate<PackedCollection> parameterUpdate) {
		if (!blocks.getBlocks().isEmpty()) {
			throw new IllegalArgumentException("A model's chain must start empty");
		}

		this.blocks = blocks;
		this.inputs = new ArrayList<>();
		setParameterUpdate(parameterUpdate);
	}

	/**
	 * Sets the parameter update strategy for the main chain and every auxiliary input block that
	 * implements {@link Learning}, so that a weight computed on an auxiliary input (the key/value
	 * projection of cross-attention, which lives on a branch of the context input) trains like one
	 * on the main chain.
	 *
	 * @param update the parameter update strategy to use during training
	 */
	public void setParameterUpdate(ParameterUpdate<PackedCollection> update) {
		this.parameterUpdate = update == null ? null : update.excluding(frozen);
		if (parameterUpdate != null) createdUpdates.add(parameterUpdate);

		blocks.setParameterUpdate(parameterUpdate);
		inputs.forEach(b -> {
			if (b instanceof Learning) {
				((Learning) b).setParameterUpdate(parameterUpdate);
			}
		});
	}

	/**
	 * Declares weights of this model that training must leave unchanged. The update this model
	 * installs on its blocks is {@link ParameterUpdate#excluding(Collection) excluding} them,
	 * whether it is installed before or after this call and however often it is replaced, so no
	 * gradient is formed for them and they are never updated. What is frozen is the memory of the
	 * weights, so a layer that reads it through any other view does not train it either. Freezing a
	 * view leaves the rest of the memory it views trainable, including the rest of a weight that a
	 * layer updates as a whole. Freezing takes effect for backward passes compiled after this call.
	 *
	 * @param weights the weights to freeze
	 * @return this model for method chaining
	 */
	public Model freeze(Collection<? extends MemoryData> weights) {
		frozen.addAll(weights);
		return this;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Propagates the setting to the main sequential chain and to every auxiliary input
	 * block that implements {@link Tracking}.</p>
	 */
	@Override
	public void setInputTracking(boolean inputTracking) {
		blocks.setInputTracking(inputTracking);
		Tracking.propagate(inputs, inputTracking);
	}

	/**
	 * Sets whether every layer of this model keeps an output buffer of its own when the model
	 * is compiled for inference. By default an inference compile establishes a
	 * {@link org.almostrealism.hardware.mem.MemorySharingRegime} for its forward pass, which
	 * shares memory between transient buffers, layer outputs among them, whose contents are never
	 * needed at the same time, and a shared output cannot be read after a pass (see
	 * {@link org.almostrealism.layers.DefaultCellularLayer#getOutput()}); retaining the outputs
	 * compiles the model without sharing, which keeps every one of them readable, at the cost of
	 * that memory. To keep only some outputs, call
	 * {@link org.almostrealism.layers.DefaultCellularLayer#retainOutput()} on those layers
	 * instead. It must be set before the model is compiled.
	 *
	 * @param retained true to give every layer an output buffer of its own
	 */
	public void setLayerOutputsRetained(boolean retained) { this.layerOutputsRetained = retained; }

	/**
	 * Returns whether every layer of this model keeps an output buffer of its own when the model
	 * is compiled for inference.
	 *
	 * @return true if layer outputs are retained
	 * @see #setLayerOutputsRetained(boolean)
	 */
	public boolean isLayerOutputsRetained() { return layerOutputsRetained; }

	/**
	 * Sets the {@link ComputeRequirement}s that the setup, forward and backward passes of every
	 * compilation of this model are compiled and run under, so that the whole pass is placed on
	 * the compute contexts they select rather than each operation being placed on its own.
	 *
	 * <p>Without requirements, each operation goes to the context its own size favors: a small
	 * operation to a CPU context and a large one to an accelerator. A model whose pass interleaves
	 * the two then waits on the host at every switch, for the accelerator's work to complete before
	 * the CPU operation that reads it may start. A model made of many small operations over
	 * accelerator-resident memory &mdash; a single-position decode step, for example &mdash; runs
	 * faster with the whole pass on the accelerator.</p>
	 *
	 * @param requirements the requirements, or none to let each operation choose its own context
	 */
	public void setComputeRequirements(ComputeRequirement... requirements) {
		this.requirements = requirements.length == 0 ? null : List.of(requirements);
	}

	/**
	 * Returns the {@link ComputeRequirement}s every pass of a compilation of this model is
	 * compiled and run under.
	 *
	 * @return the requirements, or {@code null} when each operation chooses its own context
	 * @see #setComputeRequirements(ComputeRequirement...)
	 */
	public List<ComputeRequirement> getComputeRequirements() {
		return requirements;
	}

	/**
	 * Returns all blocks in this model's main sequential chain.
	 *
	 * @return an unmodifiable list of blocks
	 */
	public List<Block> getBlocks() {
		return blocks.getBlocks();
	}

	/**
	 * Adds a block to this model's main sequential chain.
	 *
	 * @param b the block to add
	 * @return this model for method chaining
	 */
	public Model add(Block b) {
		blocks.add(b);
		return this;
	}

	/**
	 * Adds a block to this model using a factory function.
	 * The factory receives the current output shape and produces a block. If the block cannot
	 * be added, for example because of its input shape, it is destroyed before the failure
	 * propagates, since nothing else holds it.
	 *
	 * @param block a function that creates a block from the current output shape
	 * @return this model for method chaining
	 */
	public Model add(Function<TraversalPolicy, ? extends Block> block) {
		blocks.add(block);
		return this;
	}

	/**
	 * Adds an auxiliary input block for multi-input architectures.
	 * Auxiliary inputs are used for architectures like attention mechanisms
	 * that require multiple separate input streams.
	 *
	 * <p>A compiled forward pass runs the auxiliary inputs in reverse order of addition, and all
	 * of them before the main chain, so the main chain may read what any auxiliary input writes,
	 * and an auxiliary input may read what an input added after it writes.</p>
	 *
	 * @param b the auxiliary input block
	 * @return this model for method chaining
	 */
	public Model addInput(Block b) {
		if (b instanceof Learning) {
			((Learning) b).setParameterUpdate(parameterUpdate);
		}

		inputs.add(b);
		return this;
	}

	/**
	 * Adds an auxiliary input block whose output is captured in memory, for layers of the main chain
	 * to read wherever they need it, as every block of a diffusion model reads the timestep embedding:
	 *
	 * <pre>{@code
	 * CollectionProducer time = model.captureInput(timeEmbedding);
	 * model.add(layer("scale", shape, shape, in -> c(in).multiply(time)));
	 * }</pre>
	 *
	 * <p>The model writes the memory before the main chain runs, by an assignment of the block's
	 * output that is part of the forward pass like any other operation. When it is trained, the
	 * gradients of all the layers that read the memory are added up and sent back through the block,
	 * so its weights train like those of the main chain. A block that merely writes its output
	 * to memory, with {@link Block#andThen(org.almostrealism.graph.Receptor)}, receives no gradient
	 * from the layers reading it, since nothing connects them to the block.</p>
	 *
	 * <p>Layers compute with the returned producer, and select any elements of it they need within that
	 * computation. A layer that reads the memory through a separate view, or whose computation hides the
	 * memory it reads, is refused when the model is compiled for training, since its gradient would be
	 * incomplete. So is a model whose layers read the output of a block that does not
	 * {@link Block#isGradientPropagated() propagate} a gradient, such as one with no backward cell or a
	 * chain that ends in one; it can still be compiled for inference. Other auxiliary inputs must not
	 * read the value, since they may run before the block. The memory belongs to the model and is
	 * released by {@link #destroy()}.</p>
	 *
	 * @param b the auxiliary input block, complete, with no receptor for its output
	 * @return a producer of the block's output, as captured in the current forward pass
	 */
	public CollectionProducer captureInput(Block b) {
		addInput(b);

		CapturedGradientCell capture =
				new CapturedGradientCell("captured input " + inputs.size(), b.getOutputShape());
		captures.add(capture);
		if (b.isGradientPropagated()) capture.setReceptor(b.getBackward());
		CollectionProducer value = capture.getValue();
		Receptor<PackedCollection> write = output -> into(capture.getName(), output, value, false);
		b.andThen(write);
		return value;
	}

	/**
	 * Creates and adds a new sequential block to this model.
	 *
	 * @return the new sequential block for adding layers
	 */
	public SequentialBlock sequential() {
		SequentialBlock seq = new SequentialBlock(blocks.getOutputShape());
		add(seq);
		return seq;
	}

	/**
	 * Returns all auxiliary input blocks.
	 *
	 * @return an unmodifiable list of input blocks
	 */
	public List<Block> getInputs() {
		return Collections.unmodifiableList(inputs);
	}

	/**
	 * Returns the first block in the main chain.
	 *
	 * @return the first block
	 */
	public Block firstBlock() { return blocks.firstBlock(); }

	/**
	 * Returns whether a gradient pushed back through the main chain reaches the model's input. It does
	 * not when any block of the chain, at any depth, discards the gradient before it gets there, even
	 * though the blocks after that one still train.
	 *
	 * @return {@code true} if the gradient with respect to the input can be computed
	 * @see Block#isGradientPropagatedToInput()
	 */
	public boolean isGradientPropagatedToInput() { return blocks.isGradientPropagatedToInput(); }

	/**
	 * Returns the last block in the main chain.
	 *
	 * @return the last block
	 */
	public Block lastBlock() { return blocks.lastBlock(); }

	/**
	 * Returns the input shape expected by this model.
	 *
	 * @return the input shape
	 */
	public TraversalPolicy getInputShape() { return firstBlock().getInputShape(); }

	/**
	 * Returns the output shape produced by this model.
	 *
	 * @return the output shape
	 */
	public TraversalPolicy getOutputShape() { return lastBlock().getOutputShape(); }

	/**
	 * Returns setup operations for initializing all blocks in this model.
	 *
	 * @return a supplier of runnable setup operations
	 */
	@Override
	public Supplier<Runnable> setup() {
		OperationList setup = new OperationList("Model Setup");
		inputs.forEach(b -> setup.add(b.setup()));
		setup.add(blocks.setup());
		return setup;
	}

	/**
	 * Returns all forward cells for the main chain and auxiliary inputs.
	 *
	 * @return a list of forward cells
	 */
	public List<Cell<PackedCollection>> forward() {
		return Stream.concat(Stream.of(
							blocks.getForward()),
							inputs.stream().map(CellularPropagation::getForward))
				.collect(Collectors.toUnmodifiableList());
	}

	/**
	 * Returns the backward cell of this model. Each gradient of the model output pushed into it starts
	 * a {@link BackwardPass}: the gradient is pushed through the main chain, and the gradients of the
	 * {@link #captureInput(Block) captured inputs} its layers read are sent through the blocks that
	 * produced them. The receptor of the cell is that of the main chain, which receives the gradient
	 * of the main input.
	 *
	 * @return the backward cell
	 */
	public Cell<PackedCollection> backward() {
		Cell<PackedCollection> pass = Cell.of((outputGradient, chain) ->
				BackwardPass.start("Model Backward", captures, p -> chain.push(outputGradient)));
		return pass.andThen(blocks.getBackward());
	}

	/**
	 * Records that this model has been compiled, warning when it is compiled more than once.
	 *
	 * <p>Compiling the same {@link Model} instance a second time is unsafe. A prior
	 * {@link CompiledModel#destroy()} may have released activation buffers that this
	 * model's backward cells still reference, and an inference compilation mutates
	 * shared model state (input tracking) without restoring it. Either condition can
	 * leave a subsequent compilation wired to released memory, producing
	 * {@link NullPointerException}s during the backward pass. Build a fresh
	 * {@link Model} for each compilation instead.</p>
	 */
	public void recordCompilation() {
		compilations++;

		if (compilations > 1) {
			warn("Model has been compiled " + compilations + " times; recompiling the same " +
					"Model instance may reference buffers released by a previous " +
					"CompiledModel.destroy() and can cause unexpected behavior during execution");
		}
	}

	/**
	 * Compiles this model with backpropagation enabled.
	 *
	 * @return a compiled model ready for execution
	 */
	public CompiledModel compile() {
		return CompiledModel.compile(this);
	}

	/**
	 * Compiles this model with backpropagation and profiling.
	 *
	 * @param profile the operation profile for performance monitoring
	 * @return a compiled model ready for execution
	 */
	public CompiledModel compile(OperationProfile profile) {
		return CompiledModel.compile(this, profile);
	}

	/**
	 * Compiles this model with optional backpropagation support.
	 *
	 * @param backprop whether to enable backpropagation
	 * @return a compiled model ready for execution
	 */
	public CompiledModel compile(boolean backprop) {
		return CompiledModel.compile(this, backprop, false, null);
	}

	/**
	 * Compiles this model with optional backpropagation and profiling.
	 *
	 * @param backprop whether to enable backpropagation
	 * @param profile the operation profile for performance monitoring
	 * @return a compiled model ready for execution
	 */
	public CompiledModel compile(boolean backprop, OperationProfile profile) {
		return CompiledModel.compile(this, backprop, false, profile);
	}

	/**
	 * Compiles this model with backpropagation and optional gradient return.
	 *
	 * @param backprop whether to enable backpropagation
	 * @param returnGradient whether to return input gradients from backward pass
	 * @return a compiled model ready for execution
	 */
	public CompiledModel compile(boolean backprop, boolean returnGradient) {
		return CompiledModel.compile(this, backprop, returnGradient, null);
	}

	/**
	 * Compiles this model with full configuration options.
	 *
	 * @param backprop whether to enable backpropagation
	 * @param returnGradient whether to return input gradients from backward pass
	 * @param profile the operation profile for performance monitoring
	 * @return a compiled model ready for execution
	 */
	public CompiledModel compile(boolean backprop, boolean returnGradient, OperationProfile profile) {
		return CompiledModel.compile(this, backprop, returnGradient, profile);
	}

	/**
	 * Destroys this model and releases all resources: its blocks, its auxiliary inputs and the
	 * {@link io.almostrealism.lifecycle.Owned} fields of subclasses.
	 * After calling this method, the model should not be used.
	 */
	@Override
	public void destroy() {
		if (blocks != null) {
			blocks.destroy();
			blocks = null;
		}

		if (inputs != null) {
			inputs.forEach(Block::destroy);
			inputs = null;
		}

		Destroyable.super.destroy();
	}
}
