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

import io.almostrealism.collect.Algebraic;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.relation.Countable;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Factor;
import io.almostrealism.relation.Producer;
import org.almostrealism.Ops;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.CollectionSlotUpdateComputation;
import org.almostrealism.collect.computations.RandomProducer;
import org.almostrealism.graph.Cell;
import org.almostrealism.graph.CollectionReceptor;
import org.almostrealism.hardware.HardwareFeatures;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.io.Console;
import org.almostrealism.model.Block;
import org.almostrealism.model.DefaultBlock;

import java.util.Collections;
import java.util.List;
import java.util.OptionalDouble;
import java.util.Random;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * A comprehensive factory interface for creating neural network layers.
 * LayerFeatures provides methods for constructing all common layer types used in
 * deep learning, including dense layers, convolutions, normalizations, and more.
 *
 * <p>This interface follows the mix-in pattern and is typically implemented by classes
 * that need access to layer creation functionality. Most layer factory methods return
 * a {@code Function<TraversalPolicy, Block>} or {@code Function<TraversalPolicy, CellularLayer>},
 * allowing layers to be created with flexible input shapes.</p>
 *
 * <p>Activation functions (ReLU, SiLU, GELU, Softmax, Snake, etc.) are provided by the
 * {@link ActivationFeatures} interface, which this interface extends.</p>
 *
 * <h2>How LayerFeatures Is Organised</h2>
 *
 * <p>{@code LayerFeatures} is a thematic umbrella that brings together several focused
 * collaborator interfaces. The split keeps each file readable and lets domain code
 * extend exactly the families it needs:</p>
 * <ul>
 *   <li>{@link ConvolutionLayerFeatures} — 1-D and 2-D convolutions, transposed convolutions,
 *       2-D max pooling, and weight-normalised variants</li>
 *   <li>{@link NormalizationLayerFeatures} — group normalization and RMS normalization</li>
 *   <li>{@link LayerRoutingFeatures} (subtype) — accumulation, concatenation, residual,
 *       similarity, weighted-sum and other routing constructs that combine multiple sub-blocks</li>
 *   <li>{@link ActivationFeatures} (parent) — ReLU, SiLU, GELU, Softmax, Snake, etc.</li>
 * </ul>
 * <p>{@code LayerFeatures} itself retains the foundational layer-construction primitives:
 * the {@code layer(...)} factories that wire forward and backward cells, shape-validation
 * utilities, copy/{@code into} helpers, dense layer factories, scale, lerp, and the
 * shape-manipulation block factories ({@link #passThrough(TraversalPolicy) passThrough},
 * {@link #flattened()}, {@link #reshape(TraversalPolicy, TraversalPolicy) reshape},
 * {@link #subset(TraversalPolicy, TraversalPolicy, int...) subset},
 * {@link #pad(TraversalPolicy, TraversalPolicy, int...) pad},
 * {@link #repeatEach(TraversalPolicy, int, ComputeRequirement...) repeatEach}) and the
 * {@link #cacheWrite(TraversalPolicy, CollectionProducer, Producer) cacheWrite} block that
 * records a forward pass in caller-owned state.</p>
 *
 * <h2>Layer Categories</h2>
 *
 * <h3>Linear Layers</h3>
 * <ul>
 *   <li>{@link #dense(int, int)} - Fully connected (dense) layer</li>
 *   <li>{@code dense(PackedCollection, PackedCollection)} - Dense layer with pre-defined weights</li>
 * </ul>
 *
 * <h3>Convolutional Layers</h3>
 * <ul>
 *   <li>{@code convolution2d(int, int, int)} - 2D convolution layer (see {@link ConvolutionLayerFeatures})</li>
 *   <li>{@code convolution1d(...)} - 1D convolution (see {@link ConvolutionLayerFeatures})</li>
 *   <li>{@code pool2d(int)} - 2D max pooling layer (see {@link ConvolutionLayerFeatures})</li>
 * </ul>
 *
 * <h3>Normalization Layers</h3>
 * <ul>
 *   <li>{@code norm(int)} - Group normalization (see {@link NormalizationLayerFeatures})</li>
 *   <li>{@code norm(PackedCollection, PackedCollection)} - Layer normalization with weights</li>
 *   <li>{@code rmsnorm(PackedCollection)} - RMS normalization (see {@link NormalizationLayerFeatures})</li>
 * </ul>
 *
 * <h3>Shape Manipulation</h3>
 * <ul>
 *   <li>{@link #reshape(TraversalPolicy, TraversalPolicy)} - Reshape layer</li>
 *   <li>{@link #flattened()} - Flatten layer</li>
 *   <li>{@link #subset(TraversalPolicy, TraversalPolicy)} - Subset extraction</li>
 *   <li>{@link #pad(TraversalPolicy, TraversalPolicy, int...)} - Padding layer</li>
 * </ul>
 *
 * <h3>Composition Operations</h3>
 * <ul>
 *   <li>{@link LayerRoutingFeatures#residual(Block)} - Residual connection</li>
 *   <li>{@code accum(TraversalPolicy, CellularPropagation)} - Element-wise addition</li>
 *   <li>{@code product(CellularPropagation)} - Element-wise multiplication</li>
 *   <li>{@code concat(int, Block)} - Concatenation along an axis</li>
 *   <li>{@link LayerRoutingFeatures#compose(String, TraversalPolicy, Block, TraversalPolicy, io.almostrealism.relation.Composition, io.almostrealism.compute.ComputeRequirement...)} - General composition</li>
 * </ul>
 *
 * <h2>Usage Patterns</h2>
 *
 * <h3>Function-Based Layer Creation</h3>
 * <p>Most methods return functions that take input shape and produce layers:</p>
 * <pre>{@code
 * Function<TraversalPolicy, CellularLayer> denseFactory = dense(256);
 * CellularLayer layer = denseFactory.apply(inputShape);
 * }</pre>
 *
 * <h3>Using with Model</h3>
 * <p>Layers integrate seamlessly with the Model class:</p>
 * <pre>{@code
 * Model model = new Model(shape(784));
 * model.add(dense(256));
 * model.add(relu(model.getOutputShape()));
 * model.add(dense(10));
 * model.add(softmax());
 * }</pre>
 *
 * <h3>Pre-trained Weights</h3>
 * <p>Layers can be created with pre-defined weights:</p>
 * <pre>{@code
 * PackedCollection weights = stateDict.get("layer.weight");
 * PackedCollection biases = stateDict.get("layer.bias");
 * CellularLayer layer = dense(weights, biases).apply(inputShape);
 * }</pre>
 *
 * <p>Like all {@code Features} interfaces, this is a mixin: a type that needs these
 * operations should <em>implement</em> this interface (the methods are stateless
 * {@code default} methods) rather than accept or hold a {@code Features} instance —
 * passing one around as an object defeats the purpose of the pattern.</p>
 *
 * @see ActivationFeatures
 * @see ConvolutionLayerFeatures
 * @see NormalizationLayerFeatures
 * @see LayerRoutingFeatures
 * @see CellularLayer
 * @see Block
 * @see org.almostrealism.model.Model
 * @author Michael Murray
 */
public interface LayerFeatures extends ConvolutionLayerFeatures, NormalizationLayerFeatures,
		ResidualConvolutionFeatures, CouplingFlowFeatures {

	/**
	 * When {@code false} (default), composite operations (e.g., accumulation, product) are always
	 * used. When {@code true}, simpler non-composite paths may be taken when available.
	 */
	boolean allowNonComposites = false;

	/** When {@code true} (default), weighted-sum accumulation blocks are generated for residual paths. */
	boolean enableWeightedSum = true;

	/** Child console used for layer-level diagnostic output. */
	Console console = CollectionFeatures.console.child();

	/**
	 * Checks if two shapes are compatible for layer output.
	 * Compatible means: same total size and same effective dimensions
	 * (ignoring traversal axis differences).
	 *
	 * <p>This method is used during shape validation to determine if
	 * a layer's computed output shape matches its declared output shape.</p>
	 *
	 * @param actual The actual shape produced by the layer's operator
	 * @param expected The declared output shape of the layer
	 * @return true if shapes are compatible, false otherwise
	 * @see #validateFactorShape(String, TraversalPolicy, TraversalPolicy, Factor)
	 */
	default boolean isShapeCompatible(TraversalPolicy actual, TraversalPolicy expected) {
		// Must have same total size
		if (actual.getTotalSize() != expected.getTotalSize()) {
			return false;
		}

		// dimensions must match exactly (ignoring traversal axis)
		return actual.equalsIgnoreAxis(expected);
	}

	/**
	 * Validates that a Factor produces output with the expected shape.
	 * This method applies the operator to a placeholder producer with the input shape
	 * and verifies the result has the expected output shape.
	 *
	 * <p>This validation is used to catch shape mismatches at layer creation time rather than at runtime.</p>
	 *
	 * @param name Layer name for error messages
	 * @param inputShape Expected input shape
	 * @param outputShape Expected output shape
	 * @param operator The Factor to validate
	 * @throws IllegalArgumentException if the operator produces an incompatible shape
	 * @see #isShapeCompatible(TraversalPolicy, TraversalPolicy)
	 */
	default void validateFactorShape(String name,
									 TraversalPolicy inputShape,
									 TraversalPolicy outputShape,
									 Factor<PackedCollection> operator) {
		// Create a dynamic producer with the input shape that does nothing
		// This avoids allocating actual memory for shape validation
		Producer<PackedCollection> testInput = func(inputShape, args -> null);

		// Apply the operator using getResultant
		Producer<PackedCollection> result = operator.getResultant(testInput);

		// Extract the result shape
		TraversalPolicy actualShape = shape(result);

		// Validate
		if (!isShapeCompatible(actualShape, outputShape)) {
			throw new IllegalArgumentException(
					"Layer '" + name + "' operator produces shape " + actualShape +
							" but declared output shape is " + outputShape);
		}
	}

	/**
	 * Creates a cellular layer from raw forward and backward cells.
	 *
	 * @param name         a human-readable label for the layer
	 * @param inputShape   the expected input shape
	 * @param outputShape  the shape produced by the forward cell
	 * @param forward      the forward-pass cell
	 * @param backward     the backward-pass gradient propagation strategy
	 * @param requirements optional compute requirements
	 * @return the constructed {@link CellularLayer}
	 * @deprecated prefer operator-based factory methods
	 */
	@Deprecated
	default CellularLayer layer(String name, TraversalPolicy inputShape, TraversalPolicy outputShape,
								Cell<PackedCollection> forward, BackPropagation backward,
								ComputeRequirement... requirements) {
		return layer(name, inputShape, outputShape, forward, backward,
				Collections.emptyList(), new OperationList(), requirements);
	}

	/**
	 * Creates a pass-through layer factory that invokes {@code consumer} with each forward-pass value.
	 *
	 * @param consumer the consumer that receives the evaluated output for inspection
	 * @return a function that creates a monitoring block for any input shape
	 */
	default Function<TraversalPolicy, Block> monitor(Consumer<PackedCollection> consumer) {
		return layer(Cell.of((in, next) -> {
				OperationList op = new OperationList("Monitor Layer");
				op.add(() -> {
					Evaluable<PackedCollection> eval = in.get();

					return () -> consumer.accept(eval.evaluate());
				});
				op.add(next.push(in));
				return op;
			}), Cell.of((in, next) -> next.push(in)));
	}

	/**
	 * Creates a shape-independent block factory from forward and backward factors.
	 *
	 * @param forward  the forward-pass differentiable factor
	 * @param backward the backward-pass gradient factor
	 * @return a function that creates a {@link DefaultBlock} for any input shape
	 */
	default Function<TraversalPolicy, Block> layer(Factor<PackedCollection> forward,
												   Factor<PackedCollection> backward) {
		return layer(Cell.of(forward), Cell.of(backward));
	}

	/**
	 * Creates a shape-independent block factory from forward and backward cells.
	 *
	 * @param forward  the forward-pass cell
	 * @param backward the backward-pass gradient cell
	 * @return a function that creates a {@link DefaultBlock} for any input shape
	 */
	default Function<TraversalPolicy, Block> layer(Cell<PackedCollection> forward,
												   Cell<PackedCollection> backward) {
		return shape -> new DefaultBlock(shape, shape, forward, backward);
	}

	/**
	 * Creates a cellular layer factory that accepts any input shape and keeps the same output shape.
	 *
	 * @param name         a human-readable label for the layer
	 * @param operator     the differentiable forward operator
	 * @param requirements optional compute requirements
	 * @return a function that creates the layer for any given shape
	 */
	default Function<TraversalPolicy, CellularLayer> layer(String name,
														   Factor<PackedCollection> operator,
														   ComputeRequirement... requirements) {
		return shape -> layer(name, shape, operator, requirements);
	}

	/**
	 * Creates a cellular layer where the input and output shapes are the same.
	 *
	 * @param name         a human-readable label for the layer
	 * @param shape        the input (and output) shape
	 * @param operator     the differentiable forward operator
	 * @param requirements optional compute requirements
	 * @return the constructed {@link CellularLayer}
	 */
	default CellularLayer layer(String name, TraversalPolicy shape,
								Factor<PackedCollection> operator,
								ComputeRequirement... requirements) {
		return layer(name, shape, shape, operator, requirements);
	}

	/**
	 * Creates a cellular layer with distinct input and output shapes and no learnable weights.
	 *
	 * @param name         a human-readable label for the layer
	 * @param inputShape   the expected input shape
	 * @param outputShape  the shape produced by the operator
	 * @param operator     the differentiable forward operator
	 * @param requirements optional compute requirements
	 * @return the constructed {@link CellularLayer}
	 */
	@Override
	default CellularLayer layer(String name, TraversalPolicy inputShape, TraversalPolicy outputShape,
								Factor<PackedCollection> operator,
								ComputeRequirement... requirements) {
		return layer(name, inputShape, outputShape, operator, Collections.emptyList(), requirements);
	}

	/**
	 * Creates a layer that produces each output element by gathering the input element
	 * named by the corresponding index of {@code indices}.
	 *
	 * <p>{@code indices} is an operand of the gather, so a permutation or selection expressed
	 * as arithmetic over {@link #integers(int, int)} is evaluated within the gather's own
	 * kernel. Precomputing the same indices into a collection would instead hold an index
	 * table in memory and move it from the host.</p>
	 *
	 * @param name         the name of the resulting layer
	 * @param inputShape   the shape of the layer's input
	 * @param outputShape  the shape of the layer's output
	 * @param indices      producer of one input index per output element
	 * @param requirements optional compute requirements
	 * @return a {@link CellularLayer} gathering input elements by index
	 */
	default CellularLayer gather(String name, TraversalPolicy inputShape, TraversalPolicy outputShape,
								 Producer<PackedCollection> indices, ComputeRequirement... requirements) {
		int inputSize = inputShape.getTotalSize();
		int outputSize = outputShape.getTotalSize();

		return layer(name, inputShape, outputShape,
				input -> c(shape(outputSize), c(input).reshape(shape(inputSize)), indices)
						.reshape(outputShape), requirements);
	}

	/**
	 * Creates a cellular layer with learnable weights and a no-op setup operation.
	 *
	 * @param name         a human-readable label for the layer
	 * @param inputShape   the expected input shape
	 * @param outputShape  the shape produced by the operator
	 * @param operator     the differentiable forward operator
	 * @param weights      the learnable parameter collections
	 * @param requirements optional compute requirements
	 * @return the constructed {@link CellularLayer}
	 */
	@Override
	default CellularLayer layer(String name, TraversalPolicy inputShape, TraversalPolicy outputShape,
								Factor<PackedCollection> operator,
								List<PackedCollection> weights,
								ComputeRequirement... requirements) {
		return layer(name, inputShape, outputShape, operator, weights, new OperationList(), requirements);
	}

	/**
	 * Creates a cellular layer with shape validation.
	 *
	 * <p>This method validates that the operator produces the expected output shape before creating
	 * the layer. If the operator produces an incompatible shape, an {@link IllegalArgumentException}
	 * is thrown at layer creation time rather than at runtime.</p>
	 *
	 * <p><b>Important:</b> Each layer's operator is responsible for producing output that matches
	 * the declared output shape. If internal computations produce different shapes (e.g., matmul
	 * conventions), the operator must include an explicit reshape to the declared output shape.</p>
	 *
	 * @param name Layer name for identification and error messages
	 * @param inputShape Expected input shape for the layer
	 * @param outputShape Expected output shape for the layer
	 * @param operator The transformation to apply (must produce outputShape from inputShape)
	 * @param weights Learnable parameters for this layer
	 * @param setup Initialization operation for the layer
	 * @param requirements Optional compute requirements
	 * @return A new CellularLayer with the validated operator
	 * @throws IllegalArgumentException if the operator produces an incompatible shape
	 * @see #validateFactorShape(String, TraversalPolicy, TraversalPolicy, Factor)
	 */
	@Override
	default CellularLayer layer(String name, TraversalPolicy inputShape, TraversalPolicy outputShape,
								Factor<PackedCollection> operator,
								List<PackedCollection> weights,
								Supplier<Runnable> setup,
								ComputeRequirement... requirements) {
		validateFactorShape(name, inputShape, outputShape, operator);

		return layer(name, inputShape, outputShape, Cell.of(operator),
				DefaultGradientPropagation.create(name, operator, weights.stream().map(this::cp)),
				weights, setup, requirements);
	}

	/**
	 * Core layer factory that wires a forward cell and a backward propagation strategy into a
	 * fully initialised {@link DefaultCellularLayer}.
	 *
	 * <p>The backward cell is wrapped in a {@link BackPropagationCell}. Input and output tracking
	 * is enabled according to {@link Layer#ioTracking}. If monitoring is enabled, a
	 * {@link MonitorReceptor} is installed on the layer's output.</p>
	 *
	 * @param name         a human-readable label for the layer
	 * @param inputShape   the expected input shape
	 * @param outputShape  the shape produced by the forward cell
	 * @param forward      the forward-pass cell
	 * @param backward     the backward-pass gradient propagation strategy
	 * @param weights      the learnable parameter collections
	 * @param setup        the setup operation to run before the first forward pass
	 * @param requirements optional compute requirements
	 * @return the fully initialised {@link CellularLayer}
	 */
	default CellularLayer layer(String name, TraversalPolicy inputShape, TraversalPolicy outputShape,
								Cell<PackedCollection> forward, BackPropagation backward,
								List<PackedCollection> weights, Supplier<Runnable> setup,
								ComputeRequirement... requirements) {
		BackPropagationCell backwardCell = new BackPropagationCell(name, backward);
		DefaultCellularLayer layer = new DefaultCellularLayer(name, outputShape, forward, backwardCell, weights, setup);
		if (requirements.length > 0) layer.setComputeRequirements(List.of(requirements));

		layer.init(inputShape, Layer.ioTracking, true);
		if (HardwareFeatures.outputMonitoring)
			layer.setMonitor(new MonitorReceptor(
					name, inputShape, outputShape,
					weights.toArray(PackedCollection[]::new)));

		backwardCell.setForwardInput(layer::getInput);
		return layer;
	}

	/**
	 * Creates an operation that copies data from one producer to another with total-size validation.
	 *
	 * <p>When the input and output shapes match exactly (ignoring traversal axis), the assignment is
	 * emitted directly. When they differ but describe the same total number of elements, the source is
	 * reshaped into the destination layout before the assignment, so an equal-size copy between
	 * compatible layouts is permitted. Only a genuine total-size mismatch — where the element counts
	 * differ — throws an {@link IllegalArgumentException} immediately, ensuring real shape bugs are
	 * caught at layer creation time rather than causing subtle numerical errors at runtime.</p>
	 *
	 * @param name Operation name for error messages
	 * @param in The source producer
	 * @param out The destination producer
	 * @param copy If true and count is 1, uses memory copy; otherwise uses assignment
	 * @param requirements Optional compute requirements for the operation
	 * @return A supplier that produces the copy operation
	 * @throws IllegalArgumentException if the input and output total sizes differ
	 * @see #isShapeCompatible(TraversalPolicy, TraversalPolicy)
	 */
	default Supplier<Runnable> into(String name,
								 Producer<PackedCollection> in, Producer<PackedCollection> out,
								 boolean copy,
								 ComputeRequirement... requirements) {
		return into(name, in, out, copy, requirements.length > 0 ? List.of(requirements) : null);
	}

	/**
	 * Creates an operation that copies data from one producer to another with total-size validation.
	 *
	 * <p>When the input and output shapes match exactly (ignoring traversal axis), the assignment is
	 * emitted directly. When they differ but describe the same total number of elements, the source is
	 * reshaped into the destination layout before the assignment, so an equal-size copy between
	 * compatible layouts is permitted. Only a genuine total-size mismatch — where the element counts
	 * differ — throws an {@link IllegalArgumentException} immediately, ensuring real shape bugs are
	 * caught at layer creation time rather than causing subtle numerical errors at runtime.</p>
	 *
	 * @param name Operation name for error messages
	 * @param in The source producer
	 * @param out The destination producer
	 * @param copy If true and count is 1, uses memory copy; otherwise uses assignment
	 * @param requirements Optional list of compute requirements for the operation
	 * @return A supplier that produces the copy operation
	 * @throws IllegalArgumentException if the input and output total sizes differ
	 * @see #isShapeCompatible(TraversalPolicy, TraversalPolicy)
	 */
	default Supplier<Runnable> into(String name,
								 Producer<PackedCollection> in, Producer<PackedCollection> out,
								 boolean copy,
								 List<ComputeRequirement> requirements) {
		TraversalPolicy shape = shape(in);
		TraversalPolicy outShape = shape(out);

		OperationList op = new OperationList(name);
		op.setComputeRequirements(requirements);

		if (shape.getTotalSizeLong() != outShape.getTotalSizeLong()) {
			// Fail fast on a genuine total-size mismatch, regardless of copy mode
			throw new IllegalArgumentException(
					"Size mismatch in '" + name + "': " +
							shape + " (" + shape.getTotalSizeLong() + " elements) does not match " +
							outShape + " (" + outShape.getTotalSizeLong() + " elements)");
		}

		if (!copy || shape.getCountLong() > 1) {
			if (shape.equalsIgnoreAxis(outShape)) {
				int axis = shape.alignCount(Countable.countLong(in)).getTraversalAxis();
				op.add(a(name, traverse(axis, out), traverse(axis, in)));
			} else {
				Producer<PackedCollection> reshaped = reshape(outShape, in);
				int axis = outShape.alignCount(Countable.countLong(reshaped)).getTraversalAxis();
				op.add(a(name, traverse(axis, out), traverse(axis, reshaped)));
			}
		} else {
			op.add(Ops.o().copy(name, in, out, shape.getTotalSize()));
		}

		return op;
	}

	/**
	 * Creates a {@link CollectionReceptor} that writes into the given destination collection.
	 *
	 * @param dest the destination {@link PackedCollection}
	 * @return a receptor that copies incoming values into {@code dest}
	 */
	default CollectionReceptor into(PackedCollection dest) {
		return new CollectionReceptor(dest);
	}

	/**
	 * Creates a {@link CollectionReceptor} that writes into a position within the given destination.
	 *
	 * @param dest the destination {@link PackedCollection}
	 * @param pos  a producer for the offset position within {@code dest}
	 * @return a receptor that copies incoming values into {@code dest} at the given position
	 */
	default CollectionReceptor into(PackedCollection dest, Producer<PackedCollection> pos) {
		return new CollectionReceptor(dest, pos);
	}

	/**
	 * Creates a flatten block factory that preserves the leading count dimension.
	 *
	 * @return a function that creates a flattening block for any input shape
	 */
	default Function<TraversalPolicy, Block> flattened() {
		return flattened(true);
	}

	/**
	 * Creates a flatten block factory.
	 *
	 * @param preserveCount when {@code true}, the leading batch/count dimension is preserved;
	 *                      when {@code false}, all dimensions are collapsed to one
	 * @return a function that creates a flattening block for any input shape
	 */
	default Function<TraversalPolicy, Block> flattened(boolean preserveCount) {
		return shape -> {
			TraversalPolicy outputShape = shape.flatten(preserveCount);
			return new DefaultBlock(shape, outputShape,
					Cell.of((in, next) -> next.push(reshape(outputShape, in))),
					Cell.of((in, next) -> next.push(reshape(shape, in))));
		};
	}

	/**
	 * Creates a pass-through block whose forward and backward cells both forward
	 * their input unchanged.
	 *
	 * <p>The backward pass is a true gradient pass-through (gradient of the identity
	 * function is the identity function), not a no-op — gradients flow through
	 * pass-through blocks unchanged.</p>
	 *
	 * <p>The name {@code passThrough} avoids clashing with
	 * {@link org.almostrealism.algebra.MatrixFeatures#identity(TraversalPolicy)
	 * MatrixFeatures.identity(TraversalPolicy)}, which returns an identity matrix
	 * (a {@link CollectionProducer}) rather than a pass-through {@link Block}.</p>
	 *
	 * @param shape the input (and output) shape of the pass-through
	 * @return a {@link Block} whose forward and backward cells both push their input downstream
	 */
	default Block passThrough(TraversalPolicy shape) {
		return new DefaultBlock(shape, shape,
				Cell.of((in, next) -> next.push(in)),
				Cell.of((in, next) -> next.push(in)));
	}

	/**
	 * Creates a reshape block that reinterprets data with a new shape.
	 *
	 * @param inputShape  the original shape
	 * @param outputShape the target shape; must have the same total size as {@code inputShape}
	 * @return a block whose forward cell reshapes to {@code outputShape} and backward reshapes back
	 * @throws IllegalArgumentException if the total sizes differ
	 */
	default Block reshape(TraversalPolicy inputShape, TraversalPolicy outputShape) {
		inputShape.requireReshape(outputShape);

		return new DefaultBlock(inputShape, outputShape,
				Cell.of((in, next) -> next.push(reshape(outputShape, in))),
				Cell.of((in, next) -> next.push(reshape(inputShape, in))));
	}

	/**
	 * Creates a layer that reorders the axes of its input: output axis {@code i} is input axis
	 * {@code order[i]}, so {@code permute(shape(b, s, h, d), 0, 2, 1, 3)} produces
	 * {@code [b, h, s, d]}, exchanging the sequence and head axes the way a multi-head attention
	 * lays out one row per head.
	 *
	 * @param inputShape the input shape
	 * @param order      the input axis that becomes each output axis; a permutation of
	 *                   {@code 0 .. inputShape.getDimensions() - 1}
	 * @return the permuting {@link CellularLayer}
	 */
	default CellularLayer permute(TraversalPolicy inputShape, int... order) {
		TraversalPolicy outputShape = inputShape.permute(order).extentShape();
		return layer("permute", inputShape, outputShape, in -> permute(in, order));
	}

	/**
	 * Creates a layer that duplicates every row of a {@code [rows, size]} input {@code n}
	 * consecutive times, producing {@code [rows * n, size]} with
	 * {@code output[r * n + k] = input[r]} for {@code 0 <= k < n}.
	 *
	 * <p>This is the interleaved counterpart of tiling the whole input {@code n} times: the
	 * copies of one row are adjacent. Grouped-query attention uses it to give every query head
	 * the key or value row of the KV head that serves it. The duplication is a single
	 * {@link #gather gather} whose indices are computed by the graph.</p>
	 *
	 * @param inputShape   the {@code [rows, size]} input shape
	 * @param n            the number of consecutive copies of each row
	 * @param requirements optional compute requirements
	 * @return a layer producing the {@code [rows * n, size]} duplication
	 * @throws IllegalArgumentException if the input is not 2-D or {@code n < 1}
	 */
	default CellularLayer repeatEach(TraversalPolicy inputShape, int n,
									 ComputeRequirement... requirements) {
		if (inputShape.getDimensions() != 2) {
			throw new IllegalArgumentException("repeatEach expects a [rows, size] input, got " + inputShape);
		}

		int rows = inputShape.length(0);
		int size = inputShape.length(1);
		return repeatEach(inputShape, shape(rows * n, size), size, n, requirements);
	}

	/**
	 * Creates a layer that duplicates every consecutive run of {@code size} input elements
	 * {@code n} times, with the input and output declared in whatever shapes the caller sees
	 * them in: the rows of a {@code [rows, size]} tensor may equally be stored as one flat
	 * {@code [1, rows * size]} vector, as a per-position key or value projection is. The
	 * output holds {@code n} times the input's elements, with the copies of each run adjacent:
	 * {@code output[(r * n + k) * size + i] = input[r * size + i]} for {@code 0 <= k < n}.
	 *
	 * @param inputShape   the input shape, holding a whole number of runs
	 * @param outputShape  the output shape, holding {@code n} times the input's elements
	 * @param size         the run length
	 * @param n            the number of consecutive copies of each run
	 * @param requirements optional compute requirements
	 * @return a layer producing the duplication
	 * @throws IllegalArgumentException if {@code n < 1}, the input does not hold whole runs,
	 *                                  or the output does not hold {@code n} copies of the input
	 */
	default CellularLayer repeatEach(TraversalPolicy inputShape, TraversalPolicy outputShape,
									 int size, int n, ComputeRequirement... requirements) {
		int inputSize = inputShape.getTotalSize();
		if (n < 1) {
			throw new IllegalArgumentException("repeatEach requires at least one copy of each run");
		} else if (size < 1 || inputSize % size != 0) {
			throw new IllegalArgumentException("repeatEach input " + inputShape
					+ " does not hold whole runs of " + size);
		} else if (outputShape.getTotalSize() != inputSize * n) {
			throw new IllegalArgumentException("repeatEach output " + outputShape
					+ " does not hold " + n + " copies of " + inputShape);
		}

		CollectionProducer index = integers(0, inputSize * n);
		CollectionProducer sourceRun = floor(floor(index.divide(size)).divide(n));
		return gather("repeatEach", inputShape, outputShape,
				sourceRun.multiply(size).add(index.mod(size)), requirements);
	}

	/**
	 * Creates a block that writes its input into one row of a caller-owned 2-D cache and
	 * passes the input downstream unchanged.
	 *
	 * <p>The cache is {@code [rows, rowSize]} state that persists across forward passes; on
	 * every pass the row selected by {@code position} is replaced with the current input and
	 * all other rows are kept. The write is a
	 * {@link org.almostrealism.collect.computations.CollectionSlotUpdateComputation slot update}
	 * assigned back into the cache through {@link #into(String, Producer, Producer, boolean, ComputeRequirement...)},
	 * so it is part of the compiled operation order rather than a host-side copy — the
	 * Producer form of {@link #into(PackedCollection, Producer)}. This is the mechanism
	 * behind a key/value cache: the row written here is read by later stages of the same
	 * forward pass and by every following pass.</p>
	 *
	 * <p>The rows form a ring: the row written is {@code position mod rows}, so a position at or
	 * beyond the cache's row count replaces the row written {@code rows} positions earlier, and
	 * the cache holds the most recent {@code rows} inputs. This is how a key/value cache rolls
	 * past its length. The modulus is the cache's own row count, so no caller passes it; a
	 * position already in {@code [0, rows)} addresses the same row it always did, as
	 * {@code position mod rows == position} there, and a position the caller already reduced by
	 * the same row count is unchanged by reducing it again.</p>
	 *
	 * <p>The backward cell passes gradients through unchanged, as the block is the identity
	 * on its signal path; nothing propagates into the cache.</p>
	 *
	 * <p>Element offsets into the cache are formed on integers inside the kernel, so they are exact
	 * for any cache that fits in a 32-bit offset; a cache of more than {@link Integer#MAX_VALUE}
	 * elements is rejected here rather than written at a wrapped offset.</p>
	 *
	 * @param inputShape the input (and output) shape, with {@code rowSize} elements in total
	 * @param cache      the {@code [rows, rowSize]} cache to write
	 * @param position   producer of the non-negative position, shape {@code [1]}; the row written
	 *                   is this position modulo the cache's row count
	 * @return a pass-through block that records its input in the cache
	 * @throws IllegalArgumentException if the cache is not 2-D, has more than
	 *                                  {@link Integer#MAX_VALUE} elements, or its rows do not hold
	 *                                  one input
	 */
	default Block cacheWrite(TraversalPolicy inputShape, CollectionProducer cache,
							 Producer<PackedCollection> position) {
		TraversalPolicy cacheShape = shape(cache).requireDimensions("cacheWrite", 2)
				.requireIntegerAddressable("cacheWrite");
		int rows = cacheShape.length(0);
		int rowSize = cacheShape.length(1);
		if (inputShape.getTotalSize() != rowSize) {
			throw new IllegalArgumentException("cacheWrite input " + inputShape
					+ " does not fill one row of " + cacheShape);
		}

		CollectionProducer row = c(position).mod((double) rows);
		String name = "cacheWrite-" + rows + "x" + rowSize;
		return new DefaultBlock(inputShape, inputShape,
				Cell.of((in, next) -> {
					OperationList ops = new OperationList(name);
					ops.add(into(name,
							new CollectionSlotUpdateComputation(cacheShape, 1, rows * rowSize, rowSize, rowSize,
									cache, c(in).reshape(shape(rowSize)), row),
							cache, false));
					ops.add(next.push(in));
					return ops;
				}),
				Cell.of((in, next) -> next.push(in)));
	}

	/**
	 * Creates a layer whose output is one row of a caller-owned 2-D cache; the layer does not
	 * read its input.
	 *
	 * <p>This is the read that pairs with {@link #cacheWrite}: a row recorded by one forward
	 * pass is read back by a later pass, which is how a recurrent layer carries its hidden
	 * state from one step to the next. The row selected by {@code position} is gathered into
	 * the layer's output at this layer's place in the compiled operation order, so a write to
	 * the same row by a later stage of the same pass does not change what this layer read. Like
	 * the write, the read addresses row {@code position mod rows}, so it reads back the row a
	 * {@link #cacheWrite} at the same position wrote.</p>
	 *
	 * @param inputShape the shape of the input, which is not read
	 * @param cache      the {@code [rows, rowSize]} cache to read
	 * @param position   producer of the non-negative position, shape {@code [1]}; the row read
	 *                   is this position modulo the cache's row count
	 * @return a layer producing the {@code [rowSize]} row
	 * @throws IllegalArgumentException if the cache is not 2-D or has more than
	 *                                  {@link Integer#MAX_VALUE} elements
	 */
	default CellularLayer cacheRead(TraversalPolicy inputShape, CollectionProducer cache,
									Producer<PackedCollection> position) {
		TraversalPolicy cacheShape = shape(cache).requireDimensions("cacheRead", 2)
				.requireIntegerAddressable("cacheRead");
		int rows = cacheShape.length(0);
		int rowSize = cacheShape.length(1);
		CollectionProducer row = c(position).mod((double) rows);
		return layer("cacheRead-" + rows + "x" + rowSize, inputShape, shape(rowSize),
				input -> rows(shape(rowSize), cache, row));
	}

	/**
	 * Creates a function that produces a Block for subset extraction operations using position from TraversalPolicy.
	 * This method provides a functional interface for creating subset blocks where the position coordinates
	 * are derived from a TraversalPolicy's extent.
	 *
	 * @param subsetShape The shape of the extracted subset
	 * @param pos The TraversalPolicy whose extent provides position coordinates
	 * @return A function that takes input shape and returns a Block for subset operations
	 *
	 * @see #subset(TraversalPolicy, TraversalPolicy, int...)
	 */
	default Function<TraversalPolicy, Block> subset(TraversalPolicy subsetShape, TraversalPolicy pos) {
		return inputShape -> subset(inputShape, subsetShape, pos.extent());
	}

	/**
	 * Creates a Block that performs subset extraction in the forward pass and padding in the backward pass.
	 * This is commonly used in neural network architectures where you need to crop data in one direction
	 * and pad it back in the reverse direction during backpropagation.
	 *
	 * <p>The forward operation extracts a subset from the input at the specified position,
	 * while the backward operation pads the gradient back to the original input size.</p>
	 *
	 * @param inputShape The shape of the input data
	 * @param subsetShape The shape of the extracted subset
	 * @param pos The position coordinates where to extract the subset from
	 * @return A Block that performs subset extraction forward and padding backward
	 *
	 * @see #subset(TraversalPolicy, Producer, int...)
	 * @see CollectionFeatures#subset
	 */
	default Block subset(TraversalPolicy inputShape, TraversalPolicy subsetShape, int... pos) {
		if (inputShape.getDimensions() != subsetShape.getDimensions()) {
			throw new IllegalArgumentException("Cannot take a " + subsetShape + " subset of " +
					inputShape + " with different number of dimensions");
		} else if (subsetShape.getDimensions() != pos.length) {
			throw new IllegalArgumentException("Subset shape " + subsetShape +
					" does not match position (" + pos.length + " dimensions)");
		}

		return new DefaultBlock(inputShape, subsetShape,
				Cell.of((in, next) ->
						next.push(subset(subsetShape, in, pos))),
				Cell.of((in, next) ->
						next.push(pad(inputShape, new TraversalPolicy(true, pos), in))));
	}

	/**
	 * Creates a padding block that embeds the input at a given position within a larger shape.
	 *
	 * @param inputShape   the shape of the data to embed
	 * @param paddedShape  the target padded shape
	 * @param pos          the offset position within the padded output
	 * @return a block whose forward cell pads to {@code paddedShape} and backward subsets back
	 */
	@Override
	default Block pad(TraversalPolicy inputShape, TraversalPolicy paddedShape, int... pos) {
			return new DefaultBlock(inputShape, paddedShape,
				Cell.of((in, next) ->
						next.push(pad(paddedShape, in, pos))),
				Cell.of((in, next) ->
						next.push(subset(inputShape, in, pos))));
	}

	/**
	 * The producer-level affine map {@code x @ weight^T + bias} over the last axis of {@code x}.
	 * Every leading axis is treated as a row, so a {@code [..., in]} input yields a
	 * {@code [..., out]} output. This is the graph-composition counterpart of the {@link #dense}
	 * layer for use inside a single kernel expression.
	 *
	 * @param x      the input, shape {@code [..., in]}
	 * @param weight the weight matrix, shape {@code [out, in]}
	 * @param bias   the bias vector, shape {@code [out]}, or {@code null} for none
	 * @return a producer of shape {@code [..., out]}
	 */
	default CollectionProducer linear(CollectionProducer x, PackedCollection weight, PackedCollection bias) {
		TraversalPolicy xs = x.getShape();
		int rank = xs.getDimensions();
		int in = xs.length(rank - 1);
		int rows = xs.getTotalSize() / in;
		int out = weight.getShape().length(0);

		if (weight.getShape().getTotalSize() != out * in) {
			throw new IllegalArgumentException("Weight " + weight.getShape() +
					" does not map " + in + " input features");
		}

		CollectionProducer y = matmul(x.reshape(rows, in), cp(weight).reshape(out, in).transpose(1));
		if (bias != null) {
			y = y.add(cp(bias).reshape(out).repeat(0, rows));
		}

		return y.reshape(xs.replaceDimension(rank - 1, out));
	}

	/**
	 * The producer-level two-layer perceptron {@code linear(silu(linear(x)))}, where
	 * {@code silu(z) = z * sigmoid(z)}, applied over the last axis of {@code x}.
	 *
	 * @param x         the input, shape {@code [..., in]}
	 * @param weightIn  first linear weight, shape {@code [hidden, in]}
	 * @param biasIn    first linear bias, shape {@code [hidden]}, or {@code null} for none
	 * @param weightOut second linear weight, shape {@code [out, hidden]}
	 * @param biasOut   second linear bias, shape {@code [out]}, or {@code null} for none
	 * @return a producer of shape {@code [..., out]}
	 */
	default CollectionProducer siluMlp(CollectionProducer x,
									  PackedCollection weightIn, PackedCollection biasIn,
									  PackedCollection weightOut, PackedCollection biasOut) {
		CollectionProducer hidden = linear(x, weightIn, biasIn);
		return linear(hidden.multiply(sigmoid(hidden)), weightOut, biasOut);
	}

	/**
	 * Creates a dense layer factory using the input shape's size as the node count.
	 *
	 * @param nodes the number of output nodes
	 * @return a function that creates a dense layer for any input shape
	 */
	default Function<TraversalPolicy, CellularLayer> dense(int nodes) {
		return shape -> dense(shape.getSize(), nodes).apply(shape);
	}

	/**
	 * Creates a dense layer factory with a learnable bias and weight initialisation.
	 *
	 * @param size  the number of input features
	 * @param nodes the number of output nodes
	 * @return a function that creates a dense layer for any input shape
	 */
	default Function<TraversalPolicy, CellularLayer> dense(int size, int nodes) {
		return dense(size, nodes, true);
	}

	/**
	 * Creates a dense layer factory with weight initialisation and optional bias.
	 *
	 * @param size  the number of input features
	 * @param nodes the number of output nodes
	 * @param bias  when {@code true}, a learnable bias is added
	 * @return a function that creates a dense layer for any input shape
	 */
	default Function<TraversalPolicy, CellularLayer> dense(int size, int nodes, boolean bias) {
		return dense(size, nodes, bias, true);
	}

	/**
	 * Creates a dense layer factory with full control over bias and weight initialisation.
	 *
	 * @param size         the number of input features
	 * @param nodes        the number of output nodes
	 * @param bias         when {@code true}, a learnable bias is added
	 * @param init         when {@code true}, weights are initialised from a scaled random normal distribution
	 * @param requirements optional compute requirements
	 * @return a function that creates a dense layer for any input shape
	 */
	default Function<TraversalPolicy, CellularLayer> dense(int size, int nodes,
														   boolean bias, boolean init,
														   ComputeRequirement... requirements) {
		return inputShape -> dense(inputShape, new PackedCollection(shape(nodes, size)), bias, init, requirements);
	}

	/**
	 * Creates a dense layer factory backed by pre-allocated weights with no bias and no initialisation.
	 *
	 * @param weights      the pre-allocated weight matrix of shape {@code [nodes, size]}
	 * @param requirements optional compute requirements
	 * @return a function that creates a dense layer for any input shape
	 */
	default Function<TraversalPolicy, CellularLayer> dense(PackedCollection weights,
														   ComputeRequirement... requirements) {
		return inputShape -> dense(inputShape, weights, false, false, requirements);
	}

	/**
	 * Creates a dense layer factory backed by pre-allocated weights and biases.
	 *
	 * @param weights      the pre-allocated weight matrix of shape {@code [nodes, size]}
	 * @param biases       the pre-allocated bias vector of shape {@code [nodes]}
	 * @param requirements optional compute requirements
	 * @return a function that creates a dense layer for any input shape
	 */
	default Function<TraversalPolicy, CellularLayer> dense(PackedCollection weights,
														   PackedCollection biases,
														   ComputeRequirement... requirements) {
		return inputShape -> dense(inputShape, weights, biases, false, requirements);
	}

	/**
	 * Creates a dense layer factory whose weight matrix is the value of a producer, with no
	 * bias: the layer computes {@code weights @ input} with whatever matrix the producer yields
	 * when the layer runs. The matrix is an operand, not a parameter of the layer, so it is not
	 * registered as a weight and receives no gradient; the input's gradient passes as for any
	 * dense layer.
	 *
	 * @param weights      the producer of the weight matrix, of shape {@code [nodes, size]}
	 * @param requirements optional compute requirements
	 * @return a function that creates the dense layer for any input shape
	 * @throws IllegalArgumentException if the weight matrix is not 2-D or its size does not match
	 *                                  the input
	 */
	default Function<TraversalPolicy, CellularLayer> dense(Producer<PackedCollection> weights,
														   ComputeRequirement... requirements) {
		TraversalPolicy weightShape = shape(weights);
		if (weightShape.getDimensions() != 2) {
			throw new IllegalArgumentException("A dense weight must be [nodes, size], not " + weightShape);
		}

		return inputShape -> {
			TraversalPolicy outputShape = inputShape
					.replaceDimension(inputShape.getDimensions() - 1, weightShape.length(0));
			return layer("dense " + weightShape.length(1), inputShape.traverseEach(),
					outputShape.traverseEach(),
					denseOperator(inputShape, weightShape, weights, null),
					List.of(), requirements);
		};
	}

	/**
	 * Creates a layer factory that adds a tensor to its input, the tensor's shape matching the
	 * input's trailing axes and repeated across the leading ones: a {@code [13, 1280]} table of
	 * position embeddings added to every chunk of a {@code [chunks, 13, 1280]} input, for example.
	 * The tensor is an operand, not a parameter of the layer, so it receives no gradient; the
	 * input's gradient passes through unchanged.
	 *
	 * @param addend       the tensor to add
	 * @param requirements optional compute requirements
	 * @return a function that creates the layer for any input whose trailing axes are the
	 *         tensor's shape
	 * @throws IllegalArgumentException when the layer is created, if the input's trailing axes
	 *                                  do not match the tensor's shape
	 */
	default Function<TraversalPolicy, CellularLayer> addBroadcast(Producer<PackedCollection> addend,
																  ComputeRequirement... requirements) {
		TraversalPolicy addendShape = shape(addend);
		return inputShape -> {
			int leading = inputShape.getDimensions() - addendShape.getDimensions();
			if (leading < 0 || !inputShape.subset(leading).equalsIgnoreAxis(addendShape)) {
				throw new IllegalArgumentException("Cannot add " + addendShape + " to every "
						+ "trailing block of " + inputShape);
			}

			int repetitions = inputShape.getTotalSize() / addendShape.getTotalSize();
			return layer("addBroadcast", inputShape, inputShape, input -> c(input).reshape(inputShape)
					.add(c(addend).reshape(shape(addendShape.getTotalSize())).traverse(0)
							.repeat(repetitions).reshape(inputShape)), requirements);
		};
	}

	/**
	 * Returns the sinusoidal position table of the Transformer and of Whisper-style audio
	 * encoders: row {@code p} holds {@code sin(p * w_i)} in its first {@code channels / 2} entries
	 * and {@code cos(p * w_i)} in the rest, for {@code w_i = 10000^(-i / (channels / 2 - 1))}.
	 * It is the {@link #sinusoidalPositions(Producer, int, boolean, double, double, double) general
	 * table} of the positions {@code 0} to {@code length - 1} with a frequency shift of one.
	 *
	 * @param length   the number of positions
	 * @param channels the width of each position's embedding, even and at least four
	 * @return the producer of the {@code [length, channels]} table
	 * @throws IllegalArgumentException if {@code channels} is odd or smaller than four
	 */
	default CollectionProducer sinusoidalPositions(int length, int channels) {
		if (channels % 2 != 0 || channels < 4) {
			throw new IllegalArgumentException("A sinusoidal position table needs an even width of "
					+ "at least four, not " + channels);
		}

		return sinusoidalPositions(integers(0, length), channels, false, 1.0, 1.0, 10000.0);
	}

	/**
	 * Returns the sinusoidal embeddings of arbitrary positions, such as the timesteps of a diffusion
	 * model. With {@code h = channels / 2} frequencies {@code w_i = exp(-ln(maxPeriod) * i / (h -
	 * frequencyShift))}, the row of position {@code t} holds {@code sin(scale * t * w_i)} in its
	 * first {@code h} entries and {@code cos(scale * t * w_i)} in the next {@code h}, or the cosines
	 * first when {@code cosineFirst} is set; an odd {@code channels} leaves a final zero. Each cosine
	 * is computed as the sine a quarter turn ahead, so the table is one element-wise expression. The
	 * frequencies are the {@link #sinusoidalFrequencies(Producer, int, double, double) ladder} of the
	 * table.
	 *
	 * @param positions      the {@code n} positions, of any shape
	 * @param channels       the width of each position's embedding, at least two
	 * @param cosineFirst    whether the cosines come before the sines
	 * @param frequencyShift the shift of the denominator of the frequency spacing
	 * @param scale          the factor applied to the arguments of the sinusoids
	 * @param maxPeriod      the ratio of the first frequency to the one {@code h - frequencyShift}
	 *                       places after it; below one, the frequencies rise instead of falling
	 * @return the producer of the {@code [n, channels]} table
	 * @throws IllegalArgumentException if {@code channels} is smaller than two, or the shift leaves
	 *                                  a table of several frequencies with no spacing
	 */
	default CollectionProducer sinusoidalPositions(Producer<PackedCollection> positions, int channels,
												   boolean cosineFirst, double frequencyShift,
												   double scale, double maxPeriod) {
		int half = channels / 2;
		int width = 2 * half;
		int count = shape(positions).getTotalSize();
		CollectionProducer channel = integers(0, count * width).mod((double) width);
		CollectionProducer frequency = sinusoidalFrequencies(channel.mod((double) half), channels,
				frequencyShift, maxPeriod);
		CollectionProducer position = broadcast(shape(count, 1, width), 1,
				c(positions).reshape(shape(count, 1))).reshape(shape(count * width));
		CollectionProducer secondHalf = floor(channel.divide(c((double) half)));
		CollectionProducer quarterTurns = cosineFirst ? c(1.0).subtract(secondHalf) : secondHalf;
		CollectionProducer table = sin(position.multiply(frequency).multiply(c(scale))
				.add(quarterTurns.multiply(c(Math.PI / 2)))).reshape(shape(count, width));
		return width == channels ? table : pad(shape(count, channels), table, 0, 0);
	}

	/**
	 * Returns the frequency ladder of a {@link #sinusoidalPositions(Producer, int, boolean, double,
	 * double, double) sinusoidal table}: with {@code h = channels / 2}, the frequency of each index
	 * {@code i} is {@code w_i = exp(-ln(maxPeriod) * i / (h - frequencyShift))}. A ladder of a single
	 * frequency ({@code h = 1}) has no spacing: its frequency is one for any shift.
	 *
	 * @param index          the indices {@code i}, each below {@code h}
	 * @param channels       the width of the table the ladder belongs to, at least two
	 * @param frequencyShift the shift of the denominator of the frequency spacing
	 * @param maxPeriod      the ratio of the first frequency to the one {@code h - frequencyShift}
	 *                       places after it; below one, the frequencies rise instead of falling
	 * @return the producer of the frequency of each index, in the shape of {@code index}
	 * @throws IllegalArgumentException if {@code channels} is smaller than two, or the shift leaves
	 *                                  a ladder of several frequencies with no spacing
	 */
	default CollectionProducer sinusoidalFrequencies(Producer<PackedCollection> index, int channels,
													 double frequencyShift, double maxPeriod) {
		int half = channels / 2;
		if (half < 1 || (half > 1 && half == frequencyShift)) {
			throw new IllegalArgumentException("A sinusoidal table of width " + channels
					+ " has no frequency spacing with a shift of " + frequencyShift);
		}

		double spacing = half == 1 ? 0.0 : -Math.log(maxPeriod) / (half - frequencyShift);
		return c(index).multiply(c(spacing)).exp();
	}

	/**
	 * Creates a dense layer, optionally allocating a bias collection.
	 *
	 * @param inputShape   the expected input shape
	 * @param weights      the weight matrix of shape {@code [nodes, size]}
	 * @param bias         when {@code true}, a zero-initialised bias collection is allocated
	 * @param init         when {@code true}, weights are initialised from a scaled random normal distribution
	 * @param requirements optional compute requirements
	 * @return the constructed dense {@link CellularLayer}
	 */
	default CellularLayer dense(TraversalPolicy inputShape,
								PackedCollection weights,
								boolean bias, boolean init,
								ComputeRequirement... requirements) {
		return dense(inputShape, weights,
				bias ? new PackedCollection(shape(weights.getShape().length(0))) : null,
				init, requirements);
	}

	/**
	 * Core dense layer factory with explicit weight and bias collections.
	 *
	 * <p>Builds a matrix-multiply operator ({@code weights @ input + bias}) and wraps it in
	 * a {@link CellularLayer} with automatic differentiation for backpropagation.</p>
	 *
	 * @param inputShape   the expected input shape
	 * @param weights      the weight matrix of shape {@code [nodes, size]}
	 * @param biases       the bias vector of shape {@code [nodes]}, or {@code null} for no bias
	 * @param init         when {@code true}, weights are initialised from a scaled random normal distribution
	 * @param requirements optional compute requirements
	 * @return the constructed dense {@link CellularLayer}
	 * @throws IllegalArgumentException if the weight matrix is not 2-D or the size does not match the input
	 */
	default CellularLayer dense(TraversalPolicy inputShape,
								PackedCollection weights,
								PackedCollection biases,
								boolean init,
								ComputeRequirement... requirements) {
		Factor<PackedCollection> operator = denseOperator(inputShape, weights, biases);
		TraversalPolicy weightShape = weights.getShape();
		int size = weightShape.length(1);
		TraversalPolicy outputShape = inputShape
				.replaceDimension(inputShape.getDimensions() - 1, weightShape.length(0));

		OperationList setup = new OperationList("dense " + size + " init");
		if (init) {
			RandomProducer randn = randn(weightShape, getInitializationRandom());
			setup.add(() -> randn::refresh);
			setup.add(a(p(weights.each()), divide(randn.traverseEach(), c(size).traverseAll())));
			if (biases != null) {
				setup.add(a(p(biases.each()), c(0.0)));
			}
		}

		return layer("dense " + size, inputShape.traverseEach(), outputShape.traverseEach(),
				operator, biases != null ? List.of(weights, biases) : List.of(weights),
				setup,
				requirements);
	}

	/**
	 * Builds the forward operator of a dense layer, {@code weights @ input + bias}, applied
	 * to every row of the last axis of the input and reshaped to the input shape with its
	 * last dimension replaced by the number of nodes. The bias is repeated for every row
	 * explicitly, so it is added per node even when there are as many rows as nodes (an
	 * implicit broadcast would then pair bias entries with rows). Every computation the
	 * operator is built from has an {@link org.almostrealism.calculus.ReduceAxis#OUT
	 * output-reduced} delta, so the backward pass forms the weight and input gradients without
	 * materializing the operator's Jacobian. This holds on both lowerings of the matrix
	 * multiply: the multiply and sum of its vector path (at most 1000 nodes) and the weighted
	 * sum a wider layer is lowered to, whose reduced delta is the transposed weighted sum of
	 * the upstream gradient with the other operand.
	 *
	 * <p>A scalar feature (a weight of size one) projects as an outer product. Written as
	 * {@code matmul(weights, input)}, a {@code [rows, 1]} column input is indistinguishable from a
	 * single column vector, and the matrix multiply's single-vector path collapses the batch to one
	 * row; the size-one case is therefore written as {@code input @ weightsᵀ} — the
	 * {@code [rows, 1] × [1, nodes]} product that yields {@code [rows, nodes]} for any number of
	 * rows — while a wider feature keeps the {@code weights @ input} product unchanged.</p>
	 *
	 * @param inputShape the expected input shape, whose last dimension is the input size
	 * @param weights    the weight matrix of shape {@code [nodes, size]}
	 * @param biases     the bias vector of shape {@code [nodes]}, or {@code null} for no bias
	 * @return the dense operator
	 * @throws IllegalArgumentException if the weight matrix is not 2-D or the size does not match the input
	 */
	default Factor<PackedCollection> denseOperator(TraversalPolicy inputShape,
												   PackedCollection weights,
												   PackedCollection biases) {
		return denseOperator(inputShape, weights.getShape(), p(weights), biases);
	}

	/**
	 * Builds the forward operator of a dense layer whose weight matrix is the value of a
	 * producer rather than a stored collection: {@code weights @ input + bias}, with the
	 * same shapes, flattening and bias handling as
	 * {@link #denseOperator(TraversalPolicy, PackedCollection, PackedCollection)}. The
	 * matrix may be computed when the operator runs, for example gathered from a stacked
	 * tensor by an index the same forward pass chose.
	 *
	 * @param inputShape  the expected input shape, whose last dimension is the input size
	 * @param weightShape the shape of the weight matrix, {@code [nodes, size]}
	 * @param weights     the producer of the weight matrix
	 * @param biases      the bias vector of shape {@code [nodes]}, or {@code null} for no bias
	 * @return the dense operator
	 * @throws IllegalArgumentException if the weight matrix is not 2-D or the size does not match the input
	 */
	default Factor<PackedCollection> denseOperator(TraversalPolicy inputShape,
												   TraversalPolicy weightShape,
												   Producer<PackedCollection> weights,
												   PackedCollection biases) {
		if (weightShape.getDimensions() != 2) {
			throw new IllegalArgumentException();
		}

		int nodes = weightShape.length(0);
		int size = weightShape.length(1);

		// Use a flat shape for matmul
		TraversalPolicy flat = padDimensions(inputShape, 2)
						.flatten(true, size)
						.traverse(1);
		if (flat.length(1) != size) {
			throw new IllegalArgumentException();
		}

		TraversalPolicy outputShape = inputShape
				.replaceDimension(inputShape.getDimensions() - 1, nodes);
		int rows = flat.length(0);
		return input -> {
			// A size-one feature projects as the outer product input @ weightsᵀ (see javadoc).
			// The weight is a [nodes, 1] column, so reshaping it to [1, nodes] is its transpose.
			CollectionProducer result = size == 1
					? matmul(reshape(shape(rows, 1), input), reshape(shape(1, nodes), weights))
					: matmul(weights, reshape(flat, input));
			if (biases != null) {
				// The bias is viewed as one [nodes] item, so it repeats whole whatever traversal it carries.
				result = result.add(repeat(rows, reshape(shape(nodes), p(biases))).reshape(result.getShape()));
			}

			return result.reshape(outputShape);
		};
	}

	/**
	 * Creates a trainable token embedding: each input value is a row index into {@code table}
	 * and is replaced by that row, so an input of {@code n} token ids becomes an output of
	 * {@code (n, dim)} embedding vectors. The rows are gathered with
	 * {@link #rows(TraversalPolicy, io.almostrealism.relation.Producer, io.almostrealism.relation.Producer)},
	 * and the table is a learnable weight of the layer, so the backward pass accumulates the
	 * output gradient of every position into the row that position selected.
	 *
	 * @param inputShape   the shape of the token ids
	 * @param table        the embedding table, shape {@code (vocabSize, dim)}
	 * @param requirements optional compute requirements
	 * @return the embedding {@link CellularLayer}, whose output shape is {@code inputShape}
	 *         with a trailing {@code dim} axis
	 * @throws IllegalArgumentException if the table is not two-dimensional
	 */
	default CellularLayer embedding(TraversalPolicy inputShape, PackedCollection table,
									ComputeRequirement... requirements) {
		if (table.getShape().getDimensions() != 2) {
			throw new IllegalArgumentException("Embedding table must be (vocabSize, dim), not " + table.getShape());
		}

		TraversalPolicy outputShape = inputShape.appendDimension(table.getShape().length(1));
		return layer("embedding", inputShape, outputShape,
				ids -> rows(outputShape, p(table), ids), List.of(table), requirements);
	}

	/**
	 * Creates a scalar scaling layer factory that multiplies every element of the input
	 * by the given constant.
	 *
	 * @param scale        the scalar multiplier applied to all input elements
	 * @param requirements optional compute requirements
	 * @return a function that creates the scaling {@link Block} for any input shape
	 */
	default Function<TraversalPolicy, Block> scale(double scale, ComputeRequirement... requirements) {
		return shape -> scale(shape, scale, requirements);
	}

	/**
	 * Creates a scalar scaling layer that multiplies every element of the given input shape
	 * by the given constant.
	 *
	 * @param shape        the input and output shape
	 * @param scale        the scalar multiplier applied to all input elements
	 * @param requirements optional compute requirements
	 * @return the scaling {@link Block}, or a {@link #passThrough(TraversalPolicy) pass-through} when
	 *         {@code scale} is one
	 */
	default Block scale(TraversalPolicy shape, double scale, ComputeRequirement... requirements) {
		return scale(shape, c(scale), requirements);
	}

	/**
	 * Creates a scaling layer that multiplies every element of the given input shape by a single
	 * factor, a producer of one value. A factor {@link Algebraic#isIdentity(int, Object) known to be
	 * the identity} changes nothing, so the result is then a pass-through that builds no operation of
	 * its own, as {@link #scale(TraversalPolicy, int, Producer, List, ComputeRequirement...)} gives for
	 * per-position factors of one.
	 *
	 * @param shape        the input and output shape
	 * @param factor       the factor, a producer of a single value
	 * @param requirements optional compute requirements
	 * @return the scaling {@link Block}, or a {@link #passThrough(TraversalPolicy) pass-through} when
	 *         {@code factor} is the constant one
	 * @throws IllegalArgumentException if {@code factor} is not a single value
	 */
	default Block scale(TraversalPolicy shape, Producer<PackedCollection> factor,
						ComputeRequirement... requirements) {
		return scale(shape, factor, Collections.emptyList(), requirements);
	}

	/**
	 * Creates the scaling layer every scale of a whole input builds: the single {@code factor}
	 * multiplies each element, and {@code weights}, the collections it is built from, are registered as
	 * the layer's learnable parameters. Without weights a factor of the constant one is a pass-through.
	 *
	 * @param shape        the input and output shape
	 * @param factor       the factor, a producer of a single value
	 * @param weights      the learnable parameters of the factor (empty for a fixed factor)
	 * @param requirements optional compute requirements
	 * @return the scaling {@link Block}
	 * @throws IllegalArgumentException if {@code factor} is not a single value
	 */
	default Block scale(TraversalPolicy shape, Producer<PackedCollection> factor,
						List<PackedCollection> weights, ComputeRequirement... requirements) {
		if (shape(factor).getTotalSizeLong() != 1) {
			throw new IllegalArgumentException("scale must be a single value, not " + shape(factor));
		}

		if (weights.isEmpty() && Algebraic.isIdentity(1, factor)) return passThrough(shape);

		return layer("scale", shape, shape, input -> multiply(c(input).each(), factor), weights, requirements);
	}

	/**
	 * Creates a scaling block that multiplies every element of the input by a stored scalar
	 * parameter (a single-value collection, typically a learned or running statistic), or passes the
	 * input through unchanged when no parameter is supplied.
	 *
	 * @param shape        the input and output shape
	 * @param scale        the scalar multiplier as a one-element collection, or {@code null} for the identity
	 * @param requirements optional compute requirements
	 * @return the scaling {@link Block}, or a {@link #passThrough(TraversalPolicy) pass-through} when {@code scale} is {@code null}
	 */
	default Block scale(TraversalPolicy shape, PackedCollection scale, ComputeRequirement... requirements) {
		return scale == null ? passThrough(shape) : scale(shape, cp(scale), List.of(scale), requirements);
	}

	/**
	 * Creates a scaling layer that multiplies the input by one factor per position along the
	 * given axis, the same factor being applied across every other non-batch axis. A factor of
	 * zero masks that position out entirely.
	 *
	 * @param shape        the input and output shape, whose first axis is the batch
	 * @param axis         the axis the factors index (never the batch axis)
	 * @param factors      the factors, shape {@code (batch, shape.length(axis))}
	 * @param requirements optional compute requirements
	 * @return the scaling {@link Block}, or a {@link #passThrough(TraversalPolicy) pass-through} when
	 *         the factors are the constant one
	 */
	default Block scale(TraversalPolicy shape, int axis, Producer<PackedCollection> factors,
						ComputeRequirement... requirements) {
		return scale(shape, axis, factors, Collections.emptyList(), requirements);
	}

	/**
	 * Creates a scaling layer that multiplies the input by one factor per position along the
	 * given axis, as {@link #scale(TraversalPolicy, int, Producer, ComputeRequirement...)}, and
	 * registers {@code weights} as the layer's learnable parameters so that a backward pass
	 * differentiates the factors with respect to them.
	 *
	 * <p>The forward computation is identical to the weightless overload — the factors multiply
	 * the input the same way whether or not any weights are registered. The difference is only in
	 * the backward pass: when {@code factors} is a re-parameterization built from {@code weights}
	 * (for example the per-head differential-attention lambda, {@code exp(q1·k1) − exp(q2·k2) +
	 * λinit}, built from four learned vectors), registering those vectors as the layer's weights is
	 * what lets {@link DefaultGradientPropagation} compute a gradient with respect to them; without
	 * it the factors are captured as a constant and the re-parameterization never trains. Passing an
	 * empty list reproduces the weightless overload exactly.</p>
	 *
	 * <p>Factors {@link Algebraic#getConstant(Object) known to be the constant} one change nothing, so
	 * without weights the result is a pass-through that builds no operation of its own.</p>
	 *
	 * @param shape        the input and output shape, whose first axis is the batch
	 * @param axis         the axis the factors index (never the batch axis)
	 * @param factors      the factors, shape {@code (batch, shape.length(axis))}
	 * @param weights      the collections {@code factors} is built from, registered as the layer's
	 *                     learnable parameters (empty for the weightless behaviour)
	 * @param requirements optional compute requirements
	 * @return the scaling {@link Block}, or a {@link #passThrough(TraversalPolicy) pass-through} when
	 *         the factors are the constant one and there are no {@code weights}
	 */
	default Block scale(TraversalPolicy shape, int axis, Producer<PackedCollection> factors,
						List<PackedCollection> weights, ComputeRequirement... requirements) {
		CollectionProducer scale = broadcast(shape, axis, factors);
		OptionalDouble constant = Algebraic.getConstant(scale);
		if (weights.isEmpty() && constant.isPresent() && constant.getAsDouble() == 1.0) {
			return passThrough(shape);
		}

		return layer("scaleAlongAxis", shape, shape,
				input -> c(input).multiply(scale), weights, requirements);
	}

	/**
	 * Creates a feature-wise affine modulation layer (FiLM): every element is multiplied by the
	 * factor of its batch entry and position along the given axis, and then has that position's
	 * offset added, {@code factor * x + offset}, each factor and offset applying across every other
	 * non-batch axis. It is the affine counterpart of
	 * {@link #scale(TraversalPolicy, int, Producer, ComputeRequirement...)}, computed as one
	 * operation. Along the channel axis of a {@code (batch, seqLen, dim)} activation it gives every
	 * batch entry its own factor and offset per channel, which is how adaptive layer normalization
	 * conditions a normalized activation.
	 *
	 * <p>The factors and offsets are operands of the layer, not weights of it: the backward pass
	 * delivers the output gradient times the factors to the input, and no gradient to the factors
	 * or the offsets.</p>
	 *
	 * @param shape        the input and output shape, whose first axis is the batch
	 * @param axis         the axis the factors and offsets index (never the batch axis)
	 * @param factors      the factors, shape {@code (batch, shape.length(axis))}
	 * @param offsets      the offsets, shape {@code (batch, shape.length(axis))}
	 * @param requirements optional compute requirements
	 * @return the constructed modulation {@link CellularLayer}
	 */
	default CellularLayer modulate(TraversalPolicy shape, int axis, Producer<PackedCollection> factors,
								   Producer<PackedCollection> offsets, ComputeRequirement... requirements) {
		return layer("modulateAlongAxis", shape, shape,
				input -> c(input).multiply(broadcast(shape, axis, factors))
						.add(broadcast(shape, axis, offsets)), requirements);
	}

	/**
	 * Returns the source of the random values that layers created through this instance
	 * draw their initial weights from, or {@code null} to draw them from an unseeded
	 * source, which is the default.
	 *
	 * <p>Returning a seeded {@link Random} makes weight initialization
	 * reproducible: layers built in the same order draw the same weights on every run.
	 * With the default {@code java} random implementation values are drawn when a layer's
	 * setup runs, so the source is consumed in the order the layers are initialized; with
	 * the {@code counter} implementation a seed is drawn when the layer is built, so it is
	 * consumed in the order the layers are constructed.</p>
	 *
	 * @return the random source for weight initialization, or {@code null}
	 */
	default Random getInitializationRandom() {
		return null;
	}

	/**
	 * Returns a setup operation that initializes the given weight collection with random
	 * normal values scaled by the given factor.
	 *
	 * @param weights the weight collection to initialize
	 * @param scale   the scalar multiplier applied to each sampled normal value
	 * @return a {@link Supplier} of the initialization {@link Runnable}
	 */
	@Override
	default Supplier<Runnable> randnInit(PackedCollection weights, double scale) {
		OperationList setup = new OperationList();
		RandomProducer randn = randn(shape(weights), getInitializationRandom());
		setup.add(() -> randn::refresh);
		setup.add(a(p(weights.each()), multiply(randn.traverseEach(), c(scale).traverse(0))));
		return setup;
	}

	/**
	 * Builds a linear-interpolation layer for the given input shape.
	 *
	 * @param inputShape must have total size {@code 3 * hiddenSize}
	 * @param hiddenSize size of the output and of each segment in the input
	 * @return a CellularLayer computing {@code from + weight * (to - from)}
	 */
	default CellularLayer lerpLayer(TraversalPolicy inputShape, int hiddenSize) {
		TraversalPolicy outputShape = shape(hiddenSize);
		return layer("lerp", inputShape, outputShape, input -> {
			CollectionProducer inp = c(input);
			CollectionProducer from = subset(outputShape, inp, 0);
			CollectionProducer weight = subset(outputShape, inp, hiddenSize);
			CollectionProducer to = subset(outputShape, inp, 2 * hiddenSize);
			return from.add(weight.multiply(to.subtract(from)));
		});
	}

	/**
	 * Projects one of the three gates stacked into a GRU weight matrix.
	 *
	 * <p>GRU weights arrive from a model checkpoint stacked as
	 * {@code (3 * size, inputSize)} in reset, update, candidate order, with the biases
	 * stacked the same way. This slices out the requested gate's rows and returns
	 * {@code W_gate @ input + b_gate}.</p>
	 *
	 * @param weight    stacked weights of shape {@code (3 * size, inputSize)}
	 * @param bias      stacked biases of shape {@code (3 * size)}
	 * @param input     the vector to project, of shape {@code (inputSize)}
	 * @param gate      gate index: 0 for reset, 1 for update, 2 for candidate
	 * @param size      hidden size, the number of rows belonging to each gate
	 * @param inputSize length of the input vector
	 * @return the gate projection, of shape {@code (size)}
	 */
	default CollectionProducer gruGate(PackedCollection weight, PackedCollection bias,
									   Producer<PackedCollection> input,
									   int gate, int size, int inputSize) {
		return add(
				matmul(cp(weight.range(shape(size, inputSize), gate * size * inputSize)), input),
				cp(bias.range(shape(size), gate * size))).reshape(shape(size));
	}

	/**
	 * Advances a GRU layer by one step from weights in the stacked checkpoint layout.
	 *
	 * <p>Computes {@code r = sigmoid(W_ir x + b_ir + W_hr h + b_hr)},
	 * {@code z = sigmoid(W_iz x + b_iz + W_hz h + b_hz)},
	 * {@code n = tanh(W_in x + b_in + r * (W_hn h + b_hn))} and
	 * {@code h' = (1 - z) n + z h}.</p>
	 *
	 * @param weightIh  stacked input-hidden weights, {@code (3 * size, inputSize)}
	 * @param weightHh  stacked hidden-hidden weights, {@code (3 * size, size)}
	 * @param biasIh    stacked input-hidden biases, {@code (3 * size)}
	 * @param biasHh    stacked hidden-hidden biases, {@code (3 * size)}
	 * @param input     the step's input, of shape {@code (inputSize)}
	 * @param hidden    the previous hidden state, of shape {@code (size)}
	 * @param size      hidden size
	 * @param inputSize length of the input vector
	 * @return the new hidden state, of shape {@code (size)}
	 */
	default CollectionProducer gruStep(PackedCollection weightIh, PackedCollection weightHh,
									   PackedCollection biasIh, PackedCollection biasHh,
									   Producer<PackedCollection> input,
									   Producer<PackedCollection> hidden,
									   int size, int inputSize) {
		CollectionProducer r = sigmoid(add(
				gruGate(weightIh, biasIh, input, 0, size, inputSize),
				gruGate(weightHh, biasHh, hidden, 0, size, size)));
		CollectionProducer z = sigmoid(add(
				gruGate(weightIh, biasIh, input, 1, size, inputSize),
				gruGate(weightHh, biasHh, hidden, 1, size, size)));
		CollectionProducer n = tanh(add(
				gruGate(weightIh, biasIh, input, 2, size, inputSize),
				r.multiply(gruGate(weightHh, biasHh, hidden, 2, size, size))));

		return add(c(1.0).subtract(z).multiply(n), z.multiply(hidden)).reshape(shape(size));
	}

	/**
	 * A {@link Cell} that also implements {@link Learning}, combining data-flow
	 * propagation with gradient-based weight update support.
	 */
	interface LearningCell extends Cell<PackedCollection>, Learning { }
}
