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
import io.almostrealism.lifecycle.Setup;
import io.almostrealism.relation.Composition;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.Cell;
import org.almostrealism.graph.CellularPropagation;
import org.almostrealism.graph.Receptor;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.model.AccumulationBlock;
import org.almostrealism.model.Block;
import org.almostrealism.model.ConcatenationBlock;
import org.almostrealism.model.SequentialBlock;

import java.util.Collections;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Factory interface for structural routing layers that compose blocks.
 *
 * <p>{@link LayerFeatures} is a large interface covering both simple transformation
 * layers (dense, norm, activation) and structural routing layers (accum, concat,
 * product, residual, similarity). This interface captures the latter category —
 * methods that combine or route the outputs of multiple blocks rather than
 * applying a pointwise transformation to a single input.</p>
 *
 * <h2>Routing vs Simple Layers</h2>
 * <ul>
 *   <li><strong>Simple layers</strong> ({@link LayerFeatures}): dense, rmsnorm, softmax, activation —
 *       apply a transformation to one input and produce one output</li>
 *   <li><strong>Routing layers</strong> ({@link LayerRoutingFeatures}): accum, concat, product,
 *       residual, similarity, weightedSum — combine or route outputs of multiple sub-blocks</li>
 * </ul>
 *
 * <h2>Typical Usage</h2>
 * <p>Transformer and attention implementations implement or extend this interface so
 * they can use skip-connections ({@link #residual}), gated activations ({@link #product}),
 * multi-head similarity ({@link #similarity}), and parallel embedding fans ({@link #concatBlocks}).</p>
 *
 * <p>Like all {@code Features} interfaces, this is a mixin: a type that needs these
 * operations should <em>implement</em> this interface (the methods are stateless
 * {@code default} methods) rather than accept or hold a {@code Features} instance —
 * passing one around as an object defeats the purpose of the pattern.</p>
 *
 * @see LayerFeatures
 * @see org.almostrealism.ml.AttentionFeatures
 */
public interface LayerRoutingFeatures extends LayerFeatures {

	/**
	 * Creates an accumulation layer that adds the output of the given cell to the layer's input.
	 *
	 * @deprecated Does not support backpropagation. Use {@link #accum(TraversalPolicy, CellularPropagation, ComputeRequirement...)} instead.
	 * @param shape        the input and output shape
	 * @param value        the cell whose output is accumulated with the input
	 * @param requirements optional compute requirements
	 * @return the constructed accumulation {@link CellularLayer}
	 */
	@Deprecated
	default CellularLayer accum(TraversalPolicy shape, Cell<PackedCollection> value, ComputeRequirement... requirements) {
		if (!allowNonComposites) {
			throw new UnsupportedOperationException("accum will not support backpropagation");
		}

		warn("accum will not support backpropagation");
		return layer("accum", shape, shape, Cell.of((input, next) -> {
			Cell.CaptureReceptor<PackedCollection> r = new Cell.CaptureReceptor<>();
			value.setReceptor(r);

			OperationList ops = new OperationList();
			ops.add(value.push(input));
			if (next != null) ops.add(next.push(add(traverseEach(input), traverseEach(r.getReceipt()))));
			return ops;
		}), null, requirements);
	}

	/**
	 * Creates an accumulation layer that element-wise adds the output of an auxiliary
	 * propagation path to the main input.
	 *
	 * @param shape        the input and output shape
	 * @param aux          the auxiliary propagation whose output is added to the input
	 * @param requirements optional compute requirements
	 * @return the constructed accumulation {@link CellularLayer}
	 */
	default CellularLayer accum(TraversalPolicy shape,
								CellularPropagation<PackedCollection> aux,
								ComputeRequirement... requirements) {
		return compose("accum", shape, aux,
				(input, auxValue) -> add(traverseEach(input), traverseEach(auxValue)),
				requirements);
	}

	/**
	 * Creates a concatenation layer factory that concatenates the main input and the auxiliary block's
	 * output along the given axis.
	 *
	 * @param axis         the axis along which to concatenate
	 * @param aux          the auxiliary block whose output is concatenated with the main input
	 * @param requirements optional compute requirements
	 * @return a function that creates the concatenation layer for any main input shape
	 */
	default Function<TraversalPolicy, CellularLayer> concat(int axis, Block aux, ComputeRequirement... requirements) {
		return shape -> {
			TraversalPolicy auxShape = aux.getOutputShape();
			if (auxShape.getDimensions() != shape.getDimensions()) {
				throw new IllegalArgumentException();
			}

			return concat(shape,
					shape.replaceDimension(axis, shape.length(axis) + auxShape.length(axis)),
					aux, requirements);
		};
	}

	/**
	 * Creates a concatenation layer with explicit input and output shapes.
	 *
	 * @param inputShape   the main input shape
	 * @param outputShape  the shape after concatenation
	 * @param aux          the auxiliary block whose output is concatenated
	 * @param requirements optional compute requirements
	 * @return the constructed concatenation {@link CellularLayer}
	 */
	default CellularLayer concat(TraversalPolicy inputShape,
								 TraversalPolicy outputShape,
								 Block aux,
								 ComputeRequirement... requirements) {
		return compose("concat", inputShape, aux, outputShape,
				(input, auxValue) -> concat(outputShape, input, auxValue),
				requirements);
	}

	/**
	 * Creates a product layer that element-wise multiplies the input by a fixed producer value.
	 *
	 * @deprecated Does not support backpropagation.
	 * @param value        the producer supplying the fixed multiplier values
	 * @param requirements optional compute requirements
	 * @return the constructed product {@link CellularLayer}
	 */
	@Deprecated
	default CellularLayer product(Producer<PackedCollection> value, ComputeRequirement... requirements) {
		warn("product will not support backpropagation");
		TraversalPolicy shape = shape(value);
		return layer("product", shape, shape,
				input -> multiply(traverseEach(input), traverseEach(value)),
				requirements);
	}

	/**
	 * Creates a product layer that computes the element-wise product of the outputs of two cells.
	 *
	 * @deprecated Does not support backpropagation.
	 * @param inputShape   the input shape fed to both cells
	 * @param outputShape  the shape of the resulting product
	 * @param a            the first cell
	 * @param b            the second cell
	 * @param requirements optional compute requirements
	 * @return the constructed product {@link CellularLayer}
	 */
	@Deprecated
	default CellularLayer product(TraversalPolicy inputShape, TraversalPolicy outputShape,
								  Cell<PackedCollection> a, Cell<PackedCollection> b,
								  ComputeRequirement... requirements) {
		warn("product will not support backpropagation");
		return layer("product", inputShape, outputShape, Cell.of((input, next) -> {
			Cell.CaptureReceptor<PackedCollection> ar = new Cell.CaptureReceptor<>();
			a.setReceptor(ar);

			Cell.CaptureReceptor<PackedCollection> br = new Cell.CaptureReceptor<>();
			b.setReceptor(br);

			OperationList ops = new OperationList();
			ops.add(a.push(input));
			ops.add(b.push(input));
			if (next != null)
				ops.add(next.push(multiply(traverseEach(ar.getReceipt()), traverseEach(br.getReceipt()))));
			return ops;
		}), null, requirements);
	}

	/**
	 * Apply each of the given blocks to the same input and sum their outputs element-wise.
	 * Every block must produce the same output shape; that shape is also the layer's
	 * output shape. The N-block generalisation of {@link SequentialBlock#accum(Block, Block,
	 * ComputeRequirement...)}.
	 *
	 * <p>Each block receives the layer's input independently, its output is captured via
	 * {@link Cell.CaptureReceptor}, and all captured outputs are summed in order to form
	 * the final output.</p>
	 *
	 * <h4>Relationship to {@code sum_channels}</h4>
	 *
	 * <p>{@code accumBlocks} sums <em>across multiple {@link Block} sources</em>: each
	 * sub-block sees the same input and the layer's output is the element-wise sum of
	 * the sub-block outputs. The summation axis is the implicit "branch" axis introduced
	 * by enumerating the sub-blocks; no axis of any single sub-block's output tensor is
	 * collapsed.</p>
	 *
	 * <p>The PDSL interpreter's {@code sum_channels()} construct (see
	 * {@code PdslInterpreter#callSumChannels}) is the orthogonal operation: it operates
	 * on a <em>single</em> upstream block whose output already has shape {@code [C, S]}
	 * and reduces along axis 0 to yield {@code [1, S]}. The summation axis is internal
	 * to that single block's output tensor.</p>
	 *
	 * <p>Both names contain "sum", but they sum over different things and are not
	 * substitutable. Use {@code accumBlocks} when you have N independent sub-blocks
	 * and want their outputs combined; use {@code sum_channels()} when you have one
	 * multi-channel tensor and want the channel axis collapsed.</p>
	 *
	 * @param inputShape   the input tensor shape
	 * @param blocks       the sub-blocks to apply in parallel and sum
	 * @param requirements optional compute requirements
	 * @return an {@link AccumulationBlock} whose output is the element-wise sum of all block
	 *         outputs and whose backward pass reaches every sub-block
	 * @throws IllegalArgumentException if no blocks are given, or the blocks do not all accept
	 *                                  {@code inputShape} and share an output shape
	 */
	default Block accumBlocks(TraversalPolicy inputShape,
							  List<Block> blocks,
							  ComputeRequirement... requirements) {
		AccumulationBlock accum = new AccumulationBlock(inputShape, blocks);
		if (requirements.length > 0) {
			accum.setComputeRequirements(List.of(requirements));
		}
		return accum;
	}

	/**
	 * Creates the routing stage of a sparse mixture of experts, a {@link TopKRoutingBlock} that owns
	 * the {@code chosen} and {@code gates} collections the later stages read its decision from. See
	 * {@link TopKRoutingBlock} for the scoring, selection and gate computation.
	 *
	 * @param inputShape   the input shape, whose total size is the router's input width
	 * @param router       the router weights, {@code [members, width]}
	 * @param k            how many members each input is routed to
	 * @param renormalize  whether the gates are normalized over the chosen members only
	 * @return the routing stage
	 * @throws IllegalArgumentException if the shapes do not agree, or {@code k} is not between one
	 *                                  and the number of members
	 */
	default TopKRoutingBlock topKRouting(TraversalPolicy inputShape, PackedCollection router, int k,
										 boolean renormalize) {
		return topKRouting(inputShape, router, null, k, renormalize);
	}

	/**
	 * Creates the routing stage of a sparse mixture of experts whose router is a linear layer with a
	 * bias: each member's score is {@code router @ input} plus that member's entry of {@code bias}.
	 * Otherwise as {@link #topKRouting(TraversalPolicy, PackedCollection, int, boolean)}.
	 *
	 * @param inputShape   the input shape, whose total size is the router's input width
	 * @param router       the router weights, {@code [members, width]}
	 * @param bias         the router bias, {@code [members]}, or {@code null} for none
	 * @param k            how many members each input is routed to
	 * @param renormalize  whether the gates are normalized over the chosen members only
	 * @return the routing stage
	 * @throws IllegalArgumentException if the shapes do not agree, or {@code k} is not between one
	 *                                  and the number of members
	 */
	default TopKRoutingBlock topKRouting(TraversalPolicy inputShape, PackedCollection router,
										 PackedCollection bias, int k, boolean renormalize) {
		return new TopKRoutingBlock(inputShape, router, bias, k, renormalize);
	}

	/**
	 * Creates the routing stage of a sparse mixture of experts over every row of a sequence, a
	 * {@link SequenceTopKRoutingBlock} that routes each router-width row of its input to that row's own
	 * {@code k} members and owns the {@code [members, rows]} gates the members' gate stages read. See
	 * {@link SequenceTopKRoutingBlock} for the scoring, selection and gate computation, and for how a
	 * mixture applies its members grouped by member after it.
	 *
	 * @param inputShape   the input shape, a whole number of router-width rows
	 * @param router       the router weights, {@code [members, width]}
	 * @param k            how many members each row is routed to
	 * @param renormalize  whether the gates are normalized over each row's chosen members only
	 * @return the routing stage
	 * @throws IllegalArgumentException if the shapes do not agree, or {@code k} is not between one
	 *                                  and the number of members
	 */
	default SequenceTopKRoutingBlock sequenceTopKRouting(TraversalPolicy inputShape, PackedCollection router,
														 int k, boolean renormalize) {
		return sequenceTopKRouting(inputShape, router, null, k, renormalize);
	}

	/**
	 * Creates the routing stage of a sparse mixture of experts over every row of a sequence, whose
	 * router is a linear layer with a bias added to every row's scores. Otherwise as
	 * {@link #sequenceTopKRouting(TraversalPolicy, PackedCollection, int, boolean)}.
	 *
	 * @param inputShape   the input shape, a whole number of router-width rows
	 * @param router       the router weights, {@code [members, width]}
	 * @param bias         the router bias, {@code [members]}, or {@code null} for none
	 * @param k            how many members each row is routed to
	 * @param renormalize  whether the gates are normalized over each row's chosen members only
	 * @return the routing stage
	 * @throws IllegalArgumentException if the shapes do not agree, or {@code k} is not between one
	 *                                  and the number of members
	 */
	default SequenceTopKRoutingBlock sequenceTopKRouting(TraversalPolicy inputShape, PackedCollection router,
														 PackedCollection bias, int k, boolean renormalize) {
		return new SequenceTopKRoutingBlock(inputShape, router, bias, k, renormalize);
	}

	/**
	 * Apply each of the given blocks to the same input and concatenate their outputs.
	 * The output shape is automatically computed as the sum of each block's output size.
	 *
	 * <p>Each block receives the layer's input independently, its output is captured via
	 * {@link Cell.CaptureReceptor}, and all captured outputs are concatenated in order
	 * to form the final output. The backward pass gives each block the slice of the output
	 * gradient for its segment of the concatenation and sums the blocks' input gradients, so the
	 * weights inside every concatenated part train.</p>
	 *
	 * @param inputShape the input tensor shape
	 * @param blocks     the sub-blocks to apply in parallel and concatenate
	 * @param requirements optional compute requirements
	 * @return a {@link ConcatenationBlock} whose output is the concatenation of all block outputs
	 *         and whose backward pass reaches every sub-block
	 * @throws IllegalArgumentException if no blocks are given, or a block does not accept
	 *                                  {@code inputShape}
	 */
	default Block concatBlocks(TraversalPolicy inputShape,
							   List<Block> blocks,
							   ComputeRequirement... requirements) {
		ConcatenationBlock concat = new ConcatenationBlock(inputShape, blocks);
		if (requirements.length > 0) {
			concat.setComputeRequirements(List.of(requirements));
		}
		return concat;
	}

	/**
	 * Creates an element-wise product layer factory using the given auxiliary branch.
	 *
	 * @param aux          the auxiliary propagation whose output is multiplied element-wise with the main input
	 * @param requirements optional compute requirements
	 * @return a function that creates the product layer for any input shape
	 */
	default Function<TraversalPolicy, CellularLayer> product(CellularPropagation<PackedCollection> aux,
															 ComputeRequirement... requirements) {
		return shape -> product(shape, aux, requirements);
	}

	/**
	 * Creates an element-wise product layer for the given shape using the given auxiliary branch.
	 *
	 * @param shape        the input (and output) shape
	 * @param aux          the auxiliary propagation whose output is multiplied element-wise
	 * @param requirements optional compute requirements
	 * @return the constructed product {@link CellularLayer}
	 */
	default CellularLayer product(TraversalPolicy shape,
								  CellularPropagation<PackedCollection> aux,
								  ComputeRequirement... requirements) {
		return compose("product", shape, aux,
				(input, auxValue) -> multiply(traverseEach(input), traverseEach(auxValue)),
				requirements);
	}

	/**
	 * Creates a linear-interpolation (lerp) block.
	 * Expects a concatenated input of shape ({@code 3 * hiddenSize}) laid out as
	 * {@code [from | weight | to]}, and computes:
	 * <pre>output = from + weight * (to - from)</pre>
	 * which equals {@code (1 - weight) * from + weight * to}.
	 *
	 * @param hiddenSize the size of each of the three input segments and the output
	 * @return a factory that builds the lerp layer for any (3 * hiddenSize) input shape
	 */
	default Function<TraversalPolicy, Block> lerp(int hiddenSize) {
		return inputShape -> lerpLayer(inputShape, hiddenSize);
	}

	/**
	 * Creates a residual block factory that wraps the given block factory in a skip-connection.
	 *
	 * @param block a factory that produces the inner block for a given shape
	 * @return a function that creates a residual block wrapping the inner block
	 */
	default Function<TraversalPolicy, Block> residual(Function<TraversalPolicy, Block> block) {
		return shape -> residual(block.apply(shape));
	}

	/**
	 * Wraps a block in a residual skip-connection by accumulating the block's output with the input.
	 *
	 * @param block the inner block; its input and output shapes must have the same total size
	 * @return a {@link SequentialBlock} that adds the inner block's output to its input
	 * @throws IllegalArgumentException if the block's input and output shapes have different total sizes
	 */
	default Block residual(Block block) {
		block.getInputShape().requireReshape(block.getOutputShape());

		SequentialBlock residual = new SequentialBlock(block.getInputShape());
		residual.accum(block);
		return residual;
	}

	/**
	 * Creates a composed layer factory using the output shape of the auxiliary block.
	 *
	 * @param name         a human-readable label for the composed layer
	 * @param aux          the auxiliary branch whose output is the second argument to {@code operator}
	 * @param operator     the composition operator combining the main input and auxiliary output
	 * @param requirements optional compute requirements
	 * @return a function that creates the composed layer for any main input shape
	 */
	default Function<TraversalPolicy, CellularLayer> compose(String name,
															 Block aux,
															 Composition<PackedCollection> operator,
															 ComputeRequirement... requirements) {
		return shape -> compose(name, shape, aux.getOutputShape(), aux, operator, requirements);
	}

	/**
	 * Creates a composed layer factory with an explicit output shape.
	 *
	 * @param name         a human-readable label for the composed layer
	 * @param aux          the auxiliary branch
	 * @param outputShape  the shape produced by the composed layer
	 * @param operator     the composition operator
	 * @param requirements optional compute requirements
	 * @return a function that creates the composed layer for any main input shape
	 */
	default Function<TraversalPolicy, CellularLayer> compose(String name,
															 Block aux,
															 TraversalPolicy outputShape,
															 Composition<PackedCollection> operator,
															 ComputeRequirement... requirements) {
		return shape -> compose(name, shape, aux, outputShape, operator, requirements);
	}

	/**
	 * Creates a composed layer using the auxiliary block's output shape as the auxiliary input shape.
	 *
	 * @param name         a human-readable label for the composed layer
	 * @param inputShape   the main input shape
	 * @param aux          the auxiliary branch block
	 * @param outputShape  the output shape of the composed layer
	 * @param operator     the composition operator
	 * @param requirements optional compute requirements
	 * @return the constructed composed {@link CellularLayer}
	 */
	default CellularLayer compose(String name,
								  TraversalPolicy inputShape,
								  Block aux, TraversalPolicy outputShape,
								  Composition<PackedCollection> operator,
								  ComputeRequirement... requirements) {
		return compose(name, inputShape, aux.getOutputShape(), outputShape, aux, operator, requirements);
	}

	/**
	 * Creates a composed layer where input and auxiliary shapes are both equal to {@code shape}.
	 *
	 * @param name         a human-readable label for the composed layer
	 * @param shape        the shape used for both the main input and the auxiliary input
	 * @param aux          the auxiliary branch propagation
	 * @param operator     the composition operator
	 * @param requirements optional compute requirements
	 * @return the constructed composed {@link CellularLayer}
	 */
	default CellularLayer compose(String name,
								  TraversalPolicy shape,
								  CellularPropagation<PackedCollection> aux,
								  Composition<PackedCollection> operator,
								  ComputeRequirement... requirements) {
		return compose(name, shape, shape, aux, operator, requirements);
	}

	/**
	 * Creates a composed layer with the same output shape as the main input shape.
	 *
	 * @param name         a human-readable label for the composed layer
	 * @param shape        the main input (and output) shape
	 * @param auxShape     the shape of data coming from the auxiliary branch
	 * @param aux          the auxiliary branch propagation
	 * @param operator     the composition operator
	 * @param requirements optional compute requirements
	 * @return the constructed composed {@link CellularLayer}
	 */
	default CellularLayer compose(String name,
								  TraversalPolicy shape,
								  TraversalPolicy auxShape,
								  CellularPropagation<PackedCollection> aux,
								  Composition<PackedCollection> operator,
								  ComputeRequirement... requirements) {
		return compose(name, shape, auxShape, shape, aux, operator, requirements);
	}

	/**
	 * Core composed-layer factory that wires the auxiliary branch into a composition operator.
	 *
	 * <p>The auxiliary branch's forward output is captured and provided as the second argument
	 * to {@code operator} whenever the main forward cell is pushed. The backward pass propagates
	 * gradients through both branches.</p>
	 *
	 * <p>The auxiliary branch must be reached by the same compiled pass as this layer, so that its
	 * forward output is available when the main forward cell is pushed and its backward cell is driven
	 * when gradients flow. A branch computed on an auxiliary input of the same
	 * {@link org.almostrealism.model.Model} (added with
	 * {@link org.almostrealism.model.Model#addInput(Block)}) satisfies this and trains normally.</p>
	 *
	 * <p>When the main forward cell is pushed before the auxiliary branch has been reached — the
	 * branch belongs to a model that is compiled after this layer's — the operator reads the
	 * auxiliary input record instead: the same buffer the branch writes its output into whenever it
	 * runs, and the same one the backward pass reads, so that model must run before this layer's.
	 * The backward pass is wired identically in both cases and still pushes the auxiliary gradient
	 * into the branch's backward cell. The record exists only while
	 * {@link Layer#ioTracking IO tracking} is enabled; without it, an unreached branch is an error.</p>
	 *
	 * <p>With assignment-based recording ({@link DefaultCellularLayer#enableMemoryDataCopy} false) the
	 * auxiliary record is a computation that may be compiled into the same kernel as the operator,
	 * so a reached branch hands the operator the branch's output itself rather than the record, which
	 * the operator could otherwise read while another thread is still writing it. The record is still
	 * written for the backward pass and for a branch that this pass does not reach. A memory-copy
	 * record completes before the operator runs, so in that mode the operator reads the record.</p>
	 *
	 * @param name         a human-readable label for the composed layer
	 * @param inputShape   the main input shape
	 * @param auxShape     the shape of data from the auxiliary branch
	 * @param outputShape  the output shape of the composed layer
	 * @param aux          the auxiliary branch propagation
	 * @param operator     the composition operator combining main input and auxiliary output
	 * @param requirements optional compute requirements
	 * @return the constructed composed {@link CellularLayer}
	 */
	default CellularLayer compose(String name,
								  TraversalPolicy inputShape,
								  TraversalPolicy auxShape,
								  TraversalPolicy outputShape,
								  CellularPropagation<PackedCollection> aux,
								  Composition<PackedCollection> operator,
								  ComputeRequirement... requirements) {
		PackedCollection auxInput = Layer.ioTracking ? new PackedCollection(auxShape) : null;

		Cell<PackedCollection> auxExit = Cell.of((in, next) -> {
			if (auxInput == null) {
				return next.push(in);
			} else {
				OperationList op = new OperationList(name + " composed layer (Entry)");
				op.add(into(name + " composed layer (Input Record)", in,
						p(auxInput), DefaultCellularLayer.enableMemoryDataCopy));
				op.add(next.push(DefaultCellularLayer.enableMemoryDataCopy ? p(auxInput) : in));
				return op;
			}
		});
		aux.getForward().setReceptor(auxExit);

		Cell.CaptureReceptor<PackedCollection> auxReceptor = new Cell.CaptureReceptor<>();
		auxExit.setReceptor(auxReceptor);

		Supplier<Runnable> setup = new OperationList();
		if (aux instanceof Setup) {
			setup = ((Setup) aux).setup();
		}

		DefaultCellularLayer layer = new DefaultCellularLayer(name, outputShape,
				Cell.of((input, next) -> {
					if (next == null) return new OperationList();

					Producer<PackedCollection> auxOutput = auxReceptor.getReceipt();
					// Branch not reached by this pass: read the record it fills when its model runs,
					// which (per this method's javadoc) must be before this one.
					if (auxOutput == null && auxInput != null) {
						auxOutput = p(auxInput);
					} else if (auxOutput == null) {
						throw new IllegalStateException(name + " cannot read its auxiliary branch: the branch"
								+ " has not been reached and AR_GRAPH_IO_TRACKING is disabled, so no record"
								+ " of its output exists");
					}

					return next.push(operator.compose(input, auxOutput));
				}),
				null, Collections.emptyList(), setup);
		if (requirements.length > 0) layer.setComputeRequirements(List.of(requirements));

		layer.init(inputShape, Layer.ioTracking, true);

		String mainName = name + " main";
		BackPropagationCell mainBackward = new BackPropagationCell(mainName,
				DefaultGradientPropagation.create(mainName, in -> operator.compose(in, p(auxInput))));
		mainBackward.setForwardInput(layer::getInput);

		String auxName = name + " aux";
		BackPropagationCell auxBackward = new BackPropagationCell(auxName,
				DefaultGradientPropagation.create(auxName, in -> operator.compose(p(layer.getInput()), in)));
		auxBackward.setForwardInput(auxInput);
		auxBackward.setReceptor(aux.getBackward());

		layer.setBackward(new LayerFeatures.LearningCell() {
			@Override
			public void setParameterUpdate(ParameterUpdate<PackedCollection> update) {
				if (aux instanceof Learning) {
					((Learning) aux).setParameterUpdate(update);
				}
			}

			@Override
			public Supplier<Runnable> push(Producer<PackedCollection> input) {
				OperationList op = new OperationList(name + " Composed Backward");
				op.add(auxBackward.push(input));
				op.add(mainBackward.push(input));
				return op;
			}

			@Override
			public void setReceptor(Receptor<PackedCollection> r) {
				mainBackward.setReceptor(r);
			}
		});
		return layer;
	}

	/**
	 * Creates a pairwise similarity layer factory that computes a weighted inner product
	 * between the main input and the key block output across spatial positions.
	 *
	 * <p>The key block must produce a 4-D output of shape {@code (batch, c, dim, s2)}.
	 * The resulting layer maps inputs of some query shape to an output of shape
	 * {@code (batch, c, s1, s2)}.</p>
	 *
	 * @param k   the key block whose output forms one side of the similarity computation
	 * @param c   the number of channels (heads)
	 * @param s1  the number of query positions
	 * @param s2  the number of key positions
	 * @return a function that creates the similarity {@link CellularLayer} for any query input shape
	 */
	default Function<TraversalPolicy, CellularLayer> similarity(
			Block k, int c, int s1, int s2) {
		if (k.getOutputShape().getDimensions() != 4 ||
				k.getOutputShape().length(1) != c ||
				k.getOutputShape().length(3) != s2) {
			throw new IllegalArgumentException();
		}

		int batchSize = k.getOutputShape().length(0);
		int dim = k.getOutputShape().length(2);

		TraversalPolicy outputShape = shape(batchSize, c, s1, s2).traverseEach();

		return compose("similarity", k, outputShape, (a, b) -> {
			TraversalPolicy leftShape = shape(batchSize, c, dim, s1, 1);
			TraversalPolicy rightShape = shape(batchSize, c, dim, 1, s2);

			TraversalPolicy resultShape = shape(batchSize, c, 1, s1, s2);
			TraversalPolicy leftPosition = leftShape.repeat(4, s2);
			TraversalPolicy rightPosition = rightShape.repeat(3, s1);
			TraversalPolicy groupShape = shape(1, 1, dim, 1, 1);

			return weightedSum("similarity",
					resultShape,
					leftPosition, rightPosition,
					groupShape, groupShape,
					reshape(leftShape, c(a)),
					reshape(rightShape, c(b)))
					.reshape(outputShape);
		});
	}

	/**
	 * Creates a weighted-sum (attention value aggregation) layer factory that multiplies
	 * attention weights against a value block and sums over the head dimension.
	 *
	 * <p>The value block must produce a 4-D output of shape {@code (batch, heads, dimHead, size)}.
	 * The resulting layer output has shape {@code (batch, heads, size, dimHead)}.</p>
	 *
	 * @param v       the value block whose output is aggregated by the attention weights
	 * @param heads   the number of attention heads
	 * @param dimHead the per-head feature dimension
	 * @param size    the sequence length (number of key/value positions)
	 * @return a function that creates the weighted-sum {@link CellularLayer} for any attention-weight input shape
	 */
	default Function<TraversalPolicy, CellularLayer> weightedSum(
			Block v, int heads, int dimHead, int size) {
		if (v.getOutputShape().getDimensions() != 4 ||
				v.getOutputShape().length(1) != heads ||
				v.getOutputShape().length(2) != dimHead ||
				v.getOutputShape().length(3) != size) {
			throw new IllegalArgumentException();
		}

		int batchSize = v.getOutputShape().length(0);

		if (enableWeightedSum) {
			return null;
		} else {
			return compose("weightedSum", v, shape(batchSize, heads, size, dimHead),
					(a, b) -> {
						CollectionProducer pa = c(a)
								.traverse(4)
								.repeat(dimHead);
						CollectionProducer pb = c(b)
								.traverse(2)
								.enumerate(3, 1)
								.traverse(2)
								.repeat(size);
						return multiply(pa, pb)
								.reshape(batchSize, heads, size, size, dimHead)
								.traverse(3)
								.enumerate(4, 1)
								.sum(4);
					});
		}
	}
}
