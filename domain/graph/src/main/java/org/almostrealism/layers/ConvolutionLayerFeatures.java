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
import io.almostrealism.compute.Process;
import io.almostrealism.expression.Expression;
import io.almostrealism.relation.Factor;
import org.almostrealism.algebra.MatrixFeatures;
import org.almostrealism.algebra.computations.LoopedWeightedSumComputation;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.model.Block;
import org.almostrealism.model.SequentialBlock;

import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Factory interface for convolution and pooling layers.
 *
 * <p>This collaborator interface groups the methods that build convolutional kernels
 * — 1-D convolution, 1-D transposed convolution, 2-D convolution, 2-D max pooling,
 * and weight-normalised variants of the 1-D forms. They are lifted out of
 * {@link LayerFeatures} so that the umbrella interface stays focused on
 * fundamental layer-construction primitives.</p>
 *
 * <p>{@link LayerFeatures} extends this interface, so any class that implements
 * {@code LayerFeatures} continues to see every convolution method without
 * modification. Default methods here call {@link #layer(String, TraversalPolicy,
 * TraversalPolicy, Factor, List, Supplier, ComputeRequirement...) layer(...)},
 * {@link #pad(TraversalPolicy, TraversalPolicy, int...) pad(...)} and
 * {@link #randnInit(PackedCollection, double) randnInit(...)} — the abstract
 * declarations below — which {@link LayerFeatures} satisfies via its existing
 * default implementations.</p>
 *
 * <p>Like all {@code Features} interfaces, this is a mixin: a type that needs these
 * operations should <em>implement</em> this interface (the methods are stateless
 * {@code default} methods) rather than accept or hold a {@code Features} instance —
 * passing one around as an object defeats the purpose of the pattern.</p>
 *
 * @see LayerFeatures
 * @see NormalizationLayerFeatures
 * @author Michael Murray
 */
public interface ConvolutionLayerFeatures extends MatrixFeatures, ActivationFeatures, ConsoleFeatures {

	/**
	 * Creates a cellular layer with learnable weights and an explicit setup operation.
	 *
	 * <p>This signature is declared abstractly so that the convolution default methods
	 * below can wire weights and parameter-initialisation operations into the layer.
	 * The default implementation lives on {@link LayerFeatures}.</p>
	 *
	 * @param name         a human-readable label for the layer
	 * @param inputShape   the expected input shape
	 * @param outputShape  the shape produced by the operator
	 * @param operator     the differentiable forward operator
	 * @param weights      the learnable parameter collections
	 * @param setup        the setup operation to run before the first forward pass
	 * @param requirements optional compute requirements
	 * @return the constructed {@link CellularLayer}
	 */
	CellularLayer layer(String name, TraversalPolicy inputShape, TraversalPolicy outputShape,
						Factor<PackedCollection> operator,
						List<PackedCollection> weights,
						Supplier<Runnable> setup,
						ComputeRequirement... requirements);

	/**
	 * Creates a padding block that embeds the input at a given position within a larger shape.
	 * Declared abstractly so {@link #convolution2d(TraversalPolicy, int, int, int, boolean,
	 * ComputeRequirement...) convolution2d} can wrap its kernel in a pad block when padding is
	 * non-zero. The default implementation lives on {@link LayerFeatures}.
	 *
	 * @param inputShape  the shape of the data to embed
	 * @param paddedShape the target padded shape
	 * @param pos         the offset position within the padded output
	 * @return a block whose forward cell pads to {@code paddedShape} and backward subsets back
	 */
	Block pad(TraversalPolicy inputShape, TraversalPolicy paddedShape,
			  int... pos);

	/**
	 * Returns a setup operation that initializes the given weight collection with random
	 * normal values scaled by the given factor. Declared abstractly so 2-D convolutions can
	 * initialise filter weights at layer construction time. The default implementation lives
	 * on {@link LayerFeatures}.
	 *
	 * @param weights the weight collection to initialize
	 * @param scale   the scalar multiplier applied to each sampled normal value
	 * @return a {@link Supplier} of the initialization {@link Runnable}
	 */
	Supplier<Runnable> randnInit(PackedCollection weights,
								 double scale);

	/**
	 * Creates a 1D convolution block with kernel size 1 (pointwise convolution).
	 * This is a convenience method that delegates to the full convolution1d with stride=1.
	 *
	 * @param batchSize Batch size
	 * @param inputChannels Number of input channels
	 * @param outputChannels Number of output channels (filters)
	 * @param seqLength Sequence length
	 * @param kernelSize Must be 1 for this overload
	 * @param padding Must be 0 for this overload
	 * @param weights Weight tensor with shape [outputChannels, inputChannels, kernelSize]
	 * @param bias Optional bias tensor with shape [outputChannels], may be null
	 * @return Block performing the 1D convolution
	 */
	default Block convolution1d(int batchSize, int inputChannels, int outputChannels,
								int seqLength, int kernelSize, int padding,
								PackedCollection weights, PackedCollection bias) {
		return convolution1d(batchSize, inputChannels, outputChannels, seqLength,
							kernelSize, 1, padding, weights, bias);
	}

	/**
	 * Creates a 1D convolution block with arbitrary kernel size, stride, and padding.
	 *
	 * <p>Implements the standard 1D convolution operation commonly used in audio processing
	 * and sequence modeling. The output length is computed as:
	 * out_length = (seq_length + 2*padding - kernel_size) / stride + 1</p>
	 *
	 * @param batchSize Batch size
	 * @param inputChannels Number of input channels
	 * @param outputChannels Number of output channels (filters)
	 * @param seqLength Input sequence length
	 * @param kernelSize Size of the convolution kernel
	 * @param stride Stride of the convolution (for downsampling, use stride &gt; 1)
	 * @param padding Zero-padding added to both sides of the input
	 * @param weights Weight tensor with shape [outputChannels, inputChannels, kernelSize]
	 * @param bias Optional bias tensor with shape [outputChannels], may be null
	 * @param requirements Optional compute requirements
	 * @return Block performing the 1D convolution
	 */
	default Block convolution1d(int batchSize, int inputChannels, int outputChannels,
								int seqLength, int kernelSize, int stride, int padding,
								PackedCollection weights, PackedCollection bias,
								ComputeRequirement... requirements) {
		// For kernel size 1 and stride 1, use optimized pointwise implementation
		if (kernelSize == 1 && stride == 1 && padding == 0) {
			weights = weights.reshape(weights.getShape().trim());
			return new SequentialBlock(shape(batchSize, inputChannels, seqLength))
					.enumerate(1, 2, 1)
					.reshape(batchSize * seqLength, inputChannels)
					.andThenDense(weights, bias)
					.reshape(batchSize, seqLength, outputChannels)
					.enumerate(1, 2, 1)
					.reshape(batchSize, outputChannels, seqLength);
		}

		// Calculate output length
		int paddedLength = seqLength + 2 * padding;
		int outLength = (paddedLength - kernelSize) / stride + 1;

		TraversalPolicy inputShape = shape(batchSize, inputChannels, seqLength);
		TraversalPolicy outputShape = shape(batchSize, outputChannels, outLength);
		TraversalPolicy filterShape = shape(outputChannels, inputChannels, kernelSize);

		// Ensure weights have correct shape
		if (weights.getShape().getTotalSize() != filterShape.getTotalSize()) {
			throw new IllegalArgumentException("Weight shape mismatch: expected " +
					filterShape + " but got " + weights.getShape());
		}
		PackedCollection filters = weights.reshape(filterShape);

		Factor<PackedCollection> operator = input -> {
			CollectionProducer in = c(input);

			// Apply padding if needed
			if (padding > 0) {
				in = pad(shape(batchSize, inputChannels, paddedLength), in, 0, 0, padding);
			}

			// Reshape for convolution: (batch, 1, channels, paddedLength) - 4D
			CollectionProducer conv = in.reshape(-1, 1, inputChannels, paddedLength);
			CollectionProducer filter = cp(filters.reshape(1, outputChannels, inputChannels, kernelSize));

			// Define positions for weighted sum
			// Use batch from reshaped producer to match conv2d's pattern
			int bs = conv.getShape().length(0);
			TraversalPolicy resultShape = shape(bs, outputChannels, 1, outLength);
			TraversalPolicy inputPositions = resultShape
					.withRate(1, 1, outputChannels)
					.withRate(2, inputChannels, 1)
					.withRate(3, stride, 1);  // Add stride rate for position variation
			TraversalPolicy filterPositions = resultShape
					.withRate(0, 1, bs)
					.withRate(2, inputChannels, 1)
					.withRate(3, kernelSize, outLength);
			TraversalPolicy groupShape = shape(1, 1, inputChannels, kernelSize);

			CollectionProducer result = weightedSum("conv1dFilter",
					inputPositions, filterPositions,
					groupShape, conv, filter);

			// Add bias if provided
			if (bias != null) {
				int t = outLength;
				result = result.reshape(bs, outputChannels, t)
						.add(cp(bias).repeat(bs).traverse(2).repeat(t));
			}

			return result.reshape(-1, outputChannels, outLength).traverseEach();
		};

		return layer("conv1d", inputShape.traverse(1), outputShape.traverse(1),
					operator, bias != null ? List.of(filters, bias) : List.of(filters),
					new OperationList(), requirements);
	}

	/**
	 * Creates a 1D transposed convolution (deconvolution) block for upsampling.
	 *
	 * <p>Transposed convolution is the gradient operation of a normal convolution,
	 * commonly used in decoder networks for upsampling. The output length is computed as:
	 * {@code out_length = (seq_length - 1) * stride - 2 * padding + kernel_size}</p>
	 *
	 * <p>The implementation works by upsampling the input (inserting zeros between elements),
	 * padding for convolution boundaries, then performing standard convolution with the
	 * transposed weight layout. Specifically:</p>
	 * <ol>
	 *   <li>Upsample input by placing each element in a cell of size {@code stride},
	 *       with zeros filling the remaining positions</li>
	 *   <li>Trim to the correct expanded length: {@code (seqLength - 1) * stride + 1}</li>
	 *   <li>Pad with {@code kernelSize - 1 - padding} zeros on each side</li>
	 *   <li>Perform standard convolution using {@code weightedSum}</li>
	 * </ol>
	 *
	 * @param batchSize Batch size
	 * @param inputChannels Number of input channels
	 * @param outputChannels Number of output channels
	 * @param seqLength Input sequence length
	 * @param kernelSize Size of the convolution kernel
	 * @param stride Stride (upsampling factor)
	 * @param padding Padding to remove from output
	 * @param weights Weight tensor with shape [inputChannels, outputChannels, kernelSize]
	 * @param bias Optional bias tensor with shape [outputChannels], may be null
	 * @param requirements Optional compute requirements
	 * @return Block performing the transposed 1D convolution
	 */
	default Block convTranspose1d(int batchSize, int inputChannels, int outputChannels,
								  int seqLength, int kernelSize, int stride, int padding,
								  PackedCollection weights, PackedCollection bias,
								  ComputeRequirement... requirements) {
		return convTranspose1d(batchSize, inputChannels, outputChannels, seqLength,
				kernelSize, stride, padding, 0, weights, bias, requirements);
	}

	/**
	 * Creates a 1D transposed convolution (deconvolution) layer with output padding.
	 *
	 * @param batchSize Batch size
	 * @param inputChannels Number of input channels
	 * @param outputChannels Number of output channels
	 * @param seqLength Input sequence length
	 * @param kernelSize Size of the convolution kernel
	 * @param stride Stride (upsampling factor)
	 * @param padding Padding to remove from output
	 * @param outputPadding Additional size added to output
	 * @param weights Weight tensor with shape [inputChannels, outputChannels, kernelSize]
	 * @param bias Optional bias tensor with shape [outputChannels], may be null
	 * @param requirements Optional compute requirements
	 * @return Block performing the transposed 1D convolution
	 */
	default Block convTranspose1d(int batchSize, int inputChannels, int outputChannels,
								  int seqLength, int kernelSize, int stride, int padding,
								  int outputPadding, PackedCollection weights, PackedCollection bias,
								  ComputeRequirement... requirements) {
		int outLength = (seqLength - 1) * stride - 2 * padding + kernelSize + outputPadding;

		TraversalPolicy inputShape = shape(batchSize, inputChannels, seqLength);
		TraversalPolicy outputShape = shape(batchSize, outputChannels, outLength);
		TraversalPolicy filterShape = shape(inputChannels, outputChannels, kernelSize);

		if (weights.getShape().getTotalSize() != filterShape.getTotalSize()) {
			throw new IllegalArgumentException("Weight shape mismatch: expected " +
					filterShape + " but got " + weights.getShape());
		}
		PackedCollection filters = weights.reshape(filterShape);

		Factor<PackedCollection> operator = input -> {
			CollectionProducer in = c(input);

			int expandedLength = (seqLength - 1) * stride + 1;
			int leftPadding = kernelSize - 1 - padding;
			int paddedExpandedLength = outLength + kernelSize - 1;

			TraversalPolicy upsampleCellShape = shape(batchSize * inputChannels, seqLength, stride);
			CollectionProducer upsampled = pad(upsampleCellShape,
					in.reshape(batchSize * inputChannels, seqLength, 1),
					0, 0, 0);

			CollectionProducer upsampledFlat = upsampled.reshape(batchSize * inputChannels, seqLength * stride);

			if (seqLength * stride > expandedLength) {
				upsampledFlat = upsampledFlat.subset(shape(batchSize * inputChannels, expandedLength), 0, 0);
			}

			if (paddedExpandedLength > expandedLength) {
				upsampledFlat = pad(shape(batchSize * inputChannels, paddedExpandedLength),
						upsampledFlat, 0, leftPadding);
			}

			CollectionProducer result;

			{
				TraversalPolicy loopedOutputShape = shape(batchSize, outputChannels, outLength).traverseEach();
				TraversalPolicy loopedInputShape = shape(batchSize * inputChannels, paddedExpandedLength);

				final int ocLen = outLength;
				final int icChannels = inputChannels;
				final int ocChannels = outputChannels;
				final int kSize = kernelSize;
				final int paddedLen = paddedExpandedLength;

				LoopedWeightedSumComputation.InputIndexer inputIndexer = (outputIdx, outerIdx, innerIdx) -> {
					Expression<?> b = outputIdx.divide(ocChannels * ocLen);
					Expression<?> o = outputIdx.imod(ocLen);
					return b.multiply(icChannels).add(outerIdx).multiply(paddedLen).add(o).add(innerIdx);
				};

				LoopedWeightedSumComputation.WeightIndexer weightIndexer = (outputIdx, outerIdx, innerIdx) -> {
					Expression<?> oc = outputIdx.divide(ocLen).imod(ocChannels);
					Expression<?> flippedK = innerIdx.multiply(-1).add(kSize - 1);
					return outerIdx.multiply(ocChannels * kSize).add(oc.multiply(kSize)).add(flippedK);
				};

				LoopedWeightedSumComputation computation = new LoopedWeightedSumComputation(
						"convTranspose1dLooped",
						loopedOutputShape,
						inputChannels,
						kernelSize,
						loopedInputShape,
						filterShape,
						inputIndexer,
						weightIndexer,
						upsampledFlat,
						cp(filters));

				result = c(computation).reshape(batchSize, outputChannels, outLength);
			}

			if (bias != null) {
				result = result.reshape(batchSize, outputChannels, outLength)
						.add(cp(bias).repeat(batchSize).traverse(2).repeat(outLength));
			}

			return result.traverseEach();
		};

		return layer("convTranspose1d", inputShape.traverseEach(), outputShape.traverseEach(),
					operator, bias != null ? List.of(filters, bias) : List.of(filters),
					new OperationList(), requirements);
	}

	/**
	 * Creates a 2-D convolution block factory with an explicit channel count and a learnable bias.
	 *
	 * @param inputChannels the number of input channels; when not 1, the input shape is validated
	 * @param filterCount   the number of convolutional filters
	 * @param size          the spatial size of each filter
	 * @param padding       the amount of zero-padding added to each spatial dimension
	 * @param requirements  optional compute requirements
	 * @return a function that creates a 2-D convolution block for any input shape
	 */
	default Function<TraversalPolicy, Block> convolution2d(int inputChannels, int filterCount, int size, int padding,
																   ComputeRequirement... requirements) {
		return convolution2d(inputChannels, filterCount, size, padding, true, requirements);
	}

	/**
	 * Creates a 2-D convolution block factory with an explicit channel count and optional bias.
	 *
	 * @param inputChannels the number of input channels; when not 1, the input shape is validated
	 * @param filterCount   the number of convolutional filters
	 * @param size          the spatial size of each filter
	 * @param padding       the amount of zero-padding added to each spatial dimension
	 * @param bias          when {@code true}, a learnable bias is added to each filter output
	 * @param requirements  optional compute requirements
	 * @return a function that creates a 2-D convolution block for any input shape
	 */
	default Function<TraversalPolicy, Block> convolution2d(int inputChannels, int filterCount, int size, int padding,
														   boolean bias, ComputeRequirement... requirements) {
		if (inputChannels != 1) {
			return shape -> {
				shape = padDimensions(shape, 2, 4);
				int c = shape.getDimensions() > 2 ? shape.length(1) : 1;
				if (c != inputChannels) {
					throw new IllegalArgumentException();
				}

				return convolution2d(shape, filterCount, size, padding, bias, requirements);
			};
		}

		return shape -> convolution2d(shape, filterCount, size, padding, bias, requirements);
	}

	/**
	 * Creates a 2-D convolution block factory with no padding and a learnable bias.
	 *
	 * @param filterCount  the number of convolutional filters
	 * @param size         the spatial size of each filter (height and width)
	 * @param requirements optional compute requirements
	 * @return a function that creates a 2-D convolution block for any input shape
	 */
	default Function<TraversalPolicy, Block> convolution2d(int filterCount, int size, ComputeRequirement... requirements) {
		return convolution2d(filterCount, size, 0, requirements);
	}

	/**
	 * Creates a 2-D convolution block factory with the given padding and a learnable bias.
	 *
	 * @param filterCount  the number of convolutional filters
	 * @param size         the spatial size of each filter
	 * @param padding      the amount of zero-padding added to each spatial dimension
	 * @param requirements optional compute requirements
	 * @return a function that creates a 2-D convolution block for any input shape
	 */
	default Function<TraversalPolicy, Block> convolution2d(int filterCount, int size, int padding, ComputeRequirement... requirements) {
		return shape -> convolution2d(shape, filterCount, size, padding, true, requirements);
	}

	/**
	 * Creates a 2-D convolution block with no padding and a learnable bias.
	 *
	 * @param inputShape   the input shape (must be 4-D: batch × channels × height × width)
	 * @param filterCount  the number of convolutional filters
	 * @param size         the spatial size of each filter
	 * @param requirements optional compute requirements
	 * @return the constructed convolution block
	 */
	default Block convolution2d(TraversalPolicy inputShape, int filterCount,
										int size, ComputeRequirement... requirements) {
		return convolution2d(inputShape, filterCount, size, 0, true, requirements);
	}

	/**
	 * Creates a 2-D convolution block with no padding and optional bias.
	 *
	 * @param inputShape   the input shape (must be 4-D)
	 * @param filterCount  the number of convolutional filters
	 * @param size         the spatial size of each filter
	 * @param bias         when {@code true}, a learnable bias vector is added to each filter output
	 * @param requirements optional compute requirements
	 * @return the constructed convolution block
	 */
	default Block convolution2d(TraversalPolicy inputShape, int filterCount,
										int size, boolean bias, ComputeRequirement... requirements) {
		return convolution2d(inputShape, filterCount, size, 0, bias, requirements);
	}

	/**
	 * Core 2-D convolution block factory.
	 *
	 * <p>Initialises filter and bias weights, builds the forward operator using the weighted-sum
	 * convolution pattern, and wires backpropagation through {@link DefaultGradientPropagation}.</p>
	 *
	 * @param inputShape   the input shape (must be 4-D or auto-padded to 4-D)
	 * @param filterCount  the number of convolutional filters
	 * @param size         the spatial size of each filter
	 * @param padding      the amount of zero-padding added to each spatial dimension
	 * @param bias         when {@code true}, a learnable bias is added to each filter output
	 * @param requirements optional compute requirements
	 * @return the constructed convolution block
	 */
	default Block convolution2d(TraversalPolicy inputShape, int filterCount,
								int size, int padding,
								boolean bias, ComputeRequirement... requirements) {
		inputShape = padDimensions(inputShape, 2, 4);

		if (inputShape.getDimensions() != 4) {
			throw new IllegalArgumentException();
		}

		int channels = inputShape.length(1);

		TraversalPolicy filterShape = shape(filterCount, channels, size, size);
		PackedCollection filters = new PackedCollection(filterShape);

		TraversalPolicy biasShape = shape(filterCount);
		PackedCollection biases = bias ? new PackedCollection(biasShape) : null;

		OperationList setup = new OperationList();
		setup.add(randnInit(filters, 1.0 / (channels * size * size)));
		if (biases != null) {
			setup.add(randnInit(biases, 1.0 / (channels * size * size)));
		}

		return convolution2d(inputShape, filters, biases, 1, padding, setup, requirements);
	}

	/**
	 * Creates a 2-D convolution block over the given filters, as a checkpoint supplies them, that
	 * pads each spatial axis with {@code padding} zeros on both sides and moves its filters
	 * {@code stride} positions at a time. An input of height {@code h} gives an output of height
	 * {@code (h + 2 * padding - size) / stride + 1}, and likewise for the width: the shape of
	 * PyTorch's {@code Conv2d(in, out, size, stride, padding)}.
	 *
	 * @param inputShape   the input shape {@code (batch, channels, height, width)}, or a shape
	 *                     of fewer dimensions with leading ones implied
	 * @param filters      the filters, of shape {@code (filters, channels, size, size)}
	 * @param biases       the bias of each filter, of shape {@code (filters)}, or {@code null}
	 *                     for no bias
	 * @param stride       the distance between the windows of consecutive output positions
	 * @param padding      the number of zeros added to both sides of each spatial axis
	 * @param requirements optional compute requirements
	 * @return the convolution block
	 * @throws IllegalArgumentException if the shapes do not describe a 2-D convolution, the
	 *                                  stride is not positive, or the padding is negative
	 */
	default Block convolution2d(TraversalPolicy inputShape, PackedCollection filters,
								PackedCollection biases, int stride, int padding,
								ComputeRequirement... requirements) {
		return convolution2d(padDimensions(inputShape, 2, 4), filters, biases, stride, padding,
				new OperationList(), requirements);
	}

	/**
	 * Builds a 2-D convolution block over the given filters: the zero padding, when there is any,
	 * then the convolution layer, whose setup is {@code setup}.
	 *
	 * @param inputShape   the four-dimensional input shape {@code (batch, channels, height, width)}
	 * @param filters      the filters, of shape {@code (filters, channels, size, size)}
	 * @param biases       the bias of each filter, or {@code null} for no bias
	 * @param stride       the distance between the windows of consecutive output positions
	 * @param padding      the number of zeros added to both sides of each spatial axis
	 * @param setup        the operations that initialize the filters and biases, if any
	 * @param requirements optional compute requirements
	 * @return the convolution block
	 * @throws IllegalArgumentException if the shapes do not describe a 2-D convolution, the
	 *                                  stride is not positive, or the padding is negative
	 */
	private Block convolution2d(TraversalPolicy inputShape, PackedCollection filters,
								PackedCollection biases, int stride, int padding,
								OperationList setup, ComputeRequirement... requirements) {
		if (inputShape.getDimensions() != 4 || filters.getShape().getDimensions() != 4) {
			throw new IllegalArgumentException("A 2-D convolution requires a 4-D input and 4-D filters, not "
					+ inputShape + " and " + filters.getShape());
		}

		if (padding < 0) {
			throw new IllegalArgumentException("Convolution requires a non-negative padding, not " + padding);
		}

		int batch = inputShape.length(0);
		int channels = inputShape.length(1);
		int height = inputShape.length(2) + 2 * padding;
		int width = inputShape.length(3) + 2 * padding;
		int filterCount = filters.getShape().length(0);
		int size = filters.getShape().length(2);

		TraversalPolicy convInputShape = shape(batch, channels, height, width);
		Factor<PackedCollection> operator = convolution2dOperator(convInputShape, filters, biases, stride);
		TraversalPolicy outputShape = shape(batch, filterCount,
				(height - size) / stride + 1, (width - size) / stride + 1);
		CellularLayer layer = layer("convolution2d",
								convInputShape.traverse(1), outputShape.traverse(1),
								operator,
								biases == null ? List.of(filters) : List.of(filters, biases),
								setup, requirements);

		if (padding > 0) {
			SequentialBlock block = new SequentialBlock(inputShape);
			block.add(pad(inputShape, convInputShape, 0, 0, padding, padding));
			block.add(layer);
			return block;
		} else {
			return layer;
		}
	}

	/**
	 * Builds the forward operator of a 2-D convolution without padding: a weighted sum of
	 * every {@code channels × size × size} window of the input with each filter, plus the
	 * bias of that filter when one is given, in the shape
	 * {@code (batch, filters, height - size + 1, width - size + 1)}.
	 *
	 * <p>The windows slide over the input, so the weighted sum's traversal of the input
	 * cannot be transposed, and its gradient with respect to the input contracts the full
	 * Jacobian of the operator.</p>
	 *
	 * @param inputShape the input shape {@code (batch, channels, height, width)}
	 * @param filters    the filters, of shape {@code (filters, channels, size, size)}
	 * @param biases     the bias of each filter, of shape {@code (filters)}, or {@code null}
	 *                   for no bias
	 * @return the convolution operator
	 * @throws IllegalArgumentException if the input or the filters are not 4-D, their
	 *                                  channel counts differ, the filters are not square,
	 *                                  the filters are larger than the input, or the
	 *                                  number of biases differs from the number of filters
	 */
	default Factor<PackedCollection> convolution2dOperator(TraversalPolicy inputShape,
														   PackedCollection filters,
														   PackedCollection biases) {
		return convolution2dOperator(inputShape, filters, biases, 1);
	}

	/**
	 * Builds the forward operator of a 2-D convolution without padding that moves its filters
	 * {@code stride} positions at a time along both spatial axes, in the shape
	 * {@code (batch, filters, (height - size) / stride + 1, (width - size) / stride + 1)}.
	 * Output position {@code (y, x)} is the weighted sum of the window whose top left corner is
	 * input position {@code (y * stride, x * stride)}.
	 *
	 * @param inputShape the input shape {@code (batch, channels, height, width)}
	 * @param filters    the filters, of shape {@code (filters, channels, size, size)}
	 * @param biases     the bias of each filter, of shape {@code (filters)}, or {@code null}
	 *                   for no bias
	 * @param stride     the distance between the windows of consecutive output positions
	 * @return the convolution operator
	 * @throws IllegalArgumentException if the input or the filters are not 4-D, their
	 *                                  channel counts differ, the filters are not square,
	 *                                  the filters are larger than the input, the number of
	 *                                  biases differs from the number of filters, or the
	 *                                  stride is not positive
	 */
	default Factor<PackedCollection> convolution2dOperator(TraversalPolicy inputShape,
														   PackedCollection filters,
														   PackedCollection biases,
														   int stride) {
		TraversalPolicy filterShape = filters.getShape();
		if (stride < 1) {
			throw new IllegalArgumentException("Convolution requires a positive stride, not " + stride);
		}

		if (inputShape.getDimensions() != 4 || filterShape.getDimensions() != 4
				|| filterShape.length(1) != inputShape.length(1)
				|| filterShape.length(2) != filterShape.length(3)
				|| filterShape.length(2) > inputShape.length(2)
				|| filterShape.length(3) > inputShape.length(3)) {
			throw new IllegalArgumentException("Convolution requires a 4-D input and 4-D square filters "
					+ "with matching channels that fit within the input, not input " + inputShape
					+ " and filters " + filterShape);
		}

		if (biases != null && biases.getShape().getTotalSize() != filterShape.length(0)) {
			throw new IllegalArgumentException("Convolution requires one bias per filter, not biases "
					+ biases.getShape() + " for filters " + filterShape);
		}

		int batch = inputShape.length(0);
		int channels = inputShape.length(1);
		int height = inputShape.length(2);
		int width = inputShape.length(3);
		int filterCount = filterShape.length(0);
		int size = filterShape.length(2);
		int outHeight = (height - size) / stride + 1;
		int outWidth = (width - size) / stride + 1;

		return input -> {
			CollectionProducer conv =
					c(input).reshape(-1, 1, channels, height, width);
			CollectionProducer filter =
					cp(filters.reshape(1, filterCount, channels, size, size));

			int bs = conv.getShape().length(0);

			TraversalPolicy resultShape = shape(batch, filterCount, 1, outHeight, outWidth);
			TraversalPolicy inputPositions = resultShape
					.withRate(1, 1, filterCount)
					.withRate(2, channels, 1)
					.withRate(3, stride, 1)
					.withRate(4, stride, 1);
			TraversalPolicy filterPositions = resultShape
					.withRate(0, 1, batch)
					.withRate(2, channels, 1)
					.withRate(3, size, outHeight)
					.withRate(4, size, outWidth);
			TraversalPolicy groupShape =
					shape(1, 1, channels, size, size);
			CollectionProducer result =
					weightedSum("convolutionFilter",
							inputPositions, filterPositions,
							groupShape, conv, filter);

			if (biases != null) {
				int t = outHeight * outWidth;
				result = result.reshape(bs, filterCount, t)
						.add(cp(biases).repeat(bs).traverse(2).repeat(t));
			}

			return result
					.reshape(-1, filterCount, outHeight, outWidth)
					.traverseEach();
		};
	}

	/**
	 * Creates a 3-D convolution block over volumetric (for example spatio-temporal) data, as a
	 * checkpoint supplies its filters: the input of shape {@code (batch, channels, depth, height,
	 * width)} is padded with zeros by {@code paddingBefore[a]} positions before and
	 * {@code paddingAfter[a]} positions after each of the three volume axes, and every
	 * {@code channels × kD × kH × kW} window, moved {@code strides[a]} positions at a time, is
	 * reduced with each filter. An axis of padded length {@code L} and kernel {@code k} gives
	 * {@code (L - k) / stride + 1} outputs. With symmetric padding this is PyTorch's
	 * {@code Conv3d(in, out, (kD, kH, kW), stride, padding)}.
	 *
	 * <p>The padding is given per side so that a convolution can be causal along an axis: with
	 * {@code kD - 1} positions before and none after the first volume axis, output position
	 * {@code d} reads only input positions {@code d - kD + 1 .. d}, as
	 * {@link #causalConvolution3d} builds it.</p>
	 *
	 * <p>The whole convolution is one weighted sum over the six-dimensional window positions,
	 * as {@link #convolution2dOperator(TraversalPolicy, PackedCollection, PackedCollection, int)}
	 * computes the two-dimensional one, never a sequence of two-dimensional convolutions.</p>
	 *
	 * @param inputShape    the input shape {@code (batch, channels, depth, height, width)}
	 * @param filters       the filters, of shape {@code (filters, channels, kD, kH, kW)}
	 * @param biases        the bias of each filter, of shape {@code (filters)}, or {@code null}
	 * @param strides       the stride along the depth, height and width axes
	 * @param paddingBefore the zeros added before the depth, height and width axes
	 * @param paddingAfter  the zeros added after the depth, height and width axes
	 * @param requirements  optional compute requirements
	 * @return the convolution block
	 * @throws IllegalArgumentException if the shapes do not describe a 3-D convolution, a stride
	 *                                  is not positive, or a padding is negative
	 */
	default Block convolution3d(TraversalPolicy inputShape, PackedCollection filters,
								PackedCollection biases, int[] strides,
								int[] paddingBefore, int[] paddingAfter,
								ComputeRequirement... requirements) {
		requireVolumeAxes("paddingBefore", paddingBefore, 0);
		requireVolumeAxes("paddingAfter", paddingAfter, 0);

		if (inputShape.getDimensions() != 5) {
			throw new IllegalArgumentException("A 3-D convolution requires a 5-D input, not " + inputShape);
		}

		TraversalPolicy paddedShape = shape(inputShape.length(0), inputShape.length(1),
				inputShape.length(2) + paddingBefore[0] + paddingAfter[0],
				inputShape.length(3) + paddingBefore[1] + paddingAfter[1],
				inputShape.length(4) + paddingBefore[2] + paddingAfter[2]);
		Factor<PackedCollection> operator = convolution3dOperator(paddedShape, filters, biases, strides);
		TraversalPolicy outputShape = convolution3dOutputShape(paddedShape, filters.getShape(), strides);
		CellularLayer layer = layer("convolution3d",
				paddedShape.traverse(1), outputShape.traverse(1), operator,
				biases == null ? List.of(filters) : List.of(filters, biases),
				new OperationList(), requirements);

		if (paddedShape.equals(inputShape)) {
			return layer;
		}

		SequentialBlock block = new SequentialBlock(inputShape);
		block.add(pad(inputShape, paddedShape, 0, 0, paddingBefore[0], paddingBefore[1], paddingBefore[2]));
		block.add(layer);
		return block;
	}

	/**
	 * Creates a 3-D convolution block with the same zero padding on both sides of each volume
	 * axis, the shape of PyTorch's {@code Conv3d(in, out, kernel, stride, padding)}.
	 *
	 * @param inputShape   the input shape {@code (batch, channels, depth, height, width)}
	 * @param filters      the filters, of shape {@code (filters, channels, kD, kH, kW)}
	 * @param biases       the bias of each filter, or {@code null}
	 * @param strides      the stride along the depth, height and width axes
	 * @param padding      the zeros added on both sides of the depth, height and width axes
	 * @param requirements optional compute requirements
	 * @return the convolution block
	 * @see #convolution3d(TraversalPolicy, PackedCollection, PackedCollection, int[], int[], int[], ComputeRequirement...)
	 */
	default Block convolution3d(TraversalPolicy inputShape, PackedCollection filters,
								PackedCollection biases, int[] strides, int[] padding,
								ComputeRequirement... requirements) {
		return convolution3d(inputShape, filters, biases, strides, padding, padding, requirements);
	}

	/**
	 * Creates a 3-D convolution block that is causal along its first volume axis (time, for
	 * video): the depth axis is padded with {@code kD - 1} zeros before and none after, so the
	 * window of output depth {@code d} ends at input depth {@code d * strideD} and the output
	 * never depends on a later input depth, while the height and width axes are padded
	 * symmetrically with {@code spatialPadding} zeros.
	 * With a depth stride of 1 the output has as many depth positions as the input.
	 *
	 * @param inputShape     the input shape {@code (batch, channels, depth, height, width)}
	 * @param filters        the filters, of shape {@code (filters, channels, kD, kH, kW)}
	 * @param biases         the bias of each filter, or {@code null}
	 * @param strides        the stride along the depth, height and width axes
	 * @param spatialPadding the zeros added on both sides of the height and width axes
	 * @param requirements   optional compute requirements
	 * @return the causal convolution block
	 */
	default Block causalConvolution3d(TraversalPolicy inputShape, PackedCollection filters,
									  PackedCollection biases, int[] strides, int spatialPadding,
									  ComputeRequirement... requirements) {
		int kernelDepth = filters.getShape().length(2);
		return convolution3d(inputShape, filters, biases, strides,
				new int[] { kernelDepth - 1, spatialPadding, spatialPadding },
				new int[] { 0, spatialPadding, spatialPadding }, requirements);
	}

	/**
	 * Builds the forward operator of a 3-D convolution without padding: a weighted sum of every
	 * {@code channels × kD × kH × kW} window of the input with each filter, the window of output
	 * position {@code (d, y, x)} starting at input position
	 * {@code (d * strides[0], y * strides[1], x * strides[2])}, plus the bias of the filter when one
	 * is given. The result has the shape {@link #convolution3dOutputShape}.
	 *
	 * @param inputShape the input shape {@code (batch, channels, depth, height, width)}
	 * @param filters    the filters, of shape {@code (filters, channels, kD, kH, kW)}
	 * @param biases     the bias of each filter, of shape {@code (filters)}, or {@code null}
	 * @param strides    the stride along the depth, height and width axes
	 * @return the convolution operator
	 * @throws IllegalArgumentException if the shapes do not describe a 3-D convolution or a stride
	 *                                  is not positive
	 */
	default Factor<PackedCollection> convolution3dOperator(TraversalPolicy inputShape,
														   PackedCollection filters,
														   PackedCollection biases,
														   int[] strides) {
		TraversalPolicy filterShape = filters.getShape();
		TraversalPolicy outputShape = convolution3dOutputShape(inputShape, filterShape, strides);

		if (biases != null && biases.getShape().getTotalSize() != filterShape.length(0)) {
			throw new IllegalArgumentException("Convolution requires one bias per filter, not biases "
					+ biases.getShape() + " for filters " + filterShape);
		}

		int batch = inputShape.length(0);
		int channels = inputShape.length(1);
		int filterCount = filterShape.length(0);
		int outDepth = outputShape.length(2);
		int outHeight = outputShape.length(3);
		int outWidth = outputShape.length(4);

		return input -> {
			CollectionProducer conv = c(input).reshape(-1, 1, channels,
					inputShape.length(2), inputShape.length(3), inputShape.length(4));
			CollectionProducer filter = cp(filters.reshape(1, filterCount, channels,
					filterShape.length(2), filterShape.length(3), filterShape.length(4)));

			TraversalPolicy resultShape = shape(batch, filterCount, 1, outDepth, outHeight, outWidth);
			TraversalPolicy inputPositions = resultShape
					.withRate(1, 1, filterCount)
					.withRate(2, channels, 1)
					.withRate(3, strides[0], 1)
					.withRate(4, strides[1], 1)
					.withRate(5, strides[2], 1);
			TraversalPolicy filterPositions = resultShape
					.withRate(0, 1, batch)
					.withRate(2, channels, 1)
					.withRate(3, filterShape.length(2), outDepth)
					.withRate(4, filterShape.length(3), outHeight)
					.withRate(5, filterShape.length(4), outWidth);
			TraversalPolicy groupShape = shape(1, 1, channels,
					filterShape.length(2), filterShape.length(3), filterShape.length(4));
			CollectionProducer result = weightedSum("convolution3dFilter",
					inputPositions, filterPositions, groupShape, conv, filter);

			int volume = outDepth * outHeight * outWidth;
			if (biases != null) {
				result = result.reshape(batch, filterCount, volume)
						.add(cp(biases).repeat(batch).traverse(2).repeat(volume));
			}

			return result.reshape(-1, filterCount, outDepth, outHeight, outWidth).traverseEach();
		};
	}

	/**
	 * Returns the output shape of a 3-D convolution without padding over an input of the given
	 * shape: {@code (batch, filters, (D - kD) / sD + 1, (H - kH) / sH + 1, (W - kW) / sW + 1)}.
	 *
	 * @param inputShape  the input shape {@code (batch, channels, depth, height, width)}
	 * @param filterShape the filter shape {@code (filters, channels, kD, kH, kW)}
	 * @param strides     the stride along the depth, height and width axes
	 * @return the output shape
	 * @throws IllegalArgumentException if the shapes do not describe a 3-D convolution, or a
	 *                                  stride is not positive
	 */
	default TraversalPolicy convolution3dOutputShape(TraversalPolicy inputShape,
													 TraversalPolicy filterShape, int[] strides) {
		requireVolumeAxes("strides", strides, 1);

		if (inputShape.getDimensions() != 5 || filterShape.getDimensions() != 5
				|| filterShape.length(1) != inputShape.length(1)) {
			throw new IllegalArgumentException("A 3-D convolution requires a 5-D input and 5-D filters "
					+ "with matching channels, not input " + inputShape + " and filters " + filterShape);
		}

		int[] out = new int[3];
		for (int a = 0; a < 3; a++) {
			int length = inputShape.length(a + 2);
			int kernel = filterShape.length(a + 2);
			if (kernel > length) {
				throw new IllegalArgumentException("Filter " + filterShape + " does not fit within input "
						+ inputShape + " along volume axis " + a);
			}
			out[a] = (length - kernel) / strides[a] + 1;
		}

		return shape(inputShape.length(0), filterShape.length(0), out[0], out[1], out[2]);
	}

	/**
	 * Creates a 3-D transposed convolution block (the gradient of a 3-D convolution with
	 * respect to its input, as used to upsample a volume). Every input position scatters its
	 * channels, weighted by a {@code kD × kH × kW} filter per output channel, onto the output
	 * window that starts at the stride times its position; the full result along an axis of
	 * input length {@code L} has {@code (L - 1) * s + k} (for stride {@code s}) positions, of which
	 * {@code cropBefore[a]} are removed from the start and {@code cropAfter[a]} from the end. With
	 * symmetric cropping {@code p} this is PyTorch's {@code ConvTranspose3d(in, out, kernel,
	 * stride, padding=p)}.
	 *
	 * <p>The computation gathers rather than scatters: the input is spread out with
	 * {@code s - 1} zeros between neighbouring positions, padded with {@code k - 1} zeros
	 * before, and every output position is the weighted sum of the window that ends at it, with
	 * the filter flipped along all three axes. The sum loops natively over the input channels and
	 * the depth and height of the filter window, and unrolls only its width.</p>
	 *
	 * @param inputShape   the input shape {@code (batch, inChannels, depth, height, width)}
	 * @param filters      the filters, of shape {@code (inChannels, outChannels, kD, kH, kW)}
	 * @param biases       the bias of each output channel, of shape {@code (outChannels)}, or
	 *                     {@code null}
	 * @param strides      the stride (upsampling factor) along the depth, height and width axes
	 * @param cropBefore   the positions removed from the start of each axis of the full result
	 * @param cropAfter    the positions removed from the end of each axis of the full result
	 * @param requirements optional compute requirements
	 * @return the transposed convolution block
	 * @throws IllegalArgumentException if the shapes do not describe a 3-D transposed convolution,
	 *                                  a stride is not positive, or a crop is negative or removes
	 *                                  every position
	 */
	default Block convTranspose3d(TraversalPolicy inputShape, PackedCollection filters,
								  PackedCollection biases, int[] strides,
								  int[] cropBefore, int[] cropAfter,
								  ComputeRequirement... requirements) {
		requireVolumeAxes("strides", strides, 1);
		requireVolumeAxes("cropBefore", cropBefore, 0);
		requireVolumeAxes("cropAfter", cropAfter, 0);

		TraversalPolicy filterShape = filters.getShape();
		if (inputShape.getDimensions() != 5 || filterShape.getDimensions() != 5
				|| filterShape.length(0) != inputShape.length(1)) {
			throw new IllegalArgumentException("A 3-D transposed convolution requires a 5-D input and "
					+ "5-D filters whose first axis matches the input channels, not input " + inputShape
					+ " and filters " + filterShape);
		}

		int batch = inputShape.length(0);
		int inChannels = inputShape.length(1);
		int outChannels = filterShape.length(1);
		int[] length = new int[3];
		int[] kernel = new int[3];
		int[] padded = new int[3];
		int[] out = new int[3];
		for (int a = 0; a < 3; a++) {
			length[a] = inputShape.length(a + 2);
			kernel[a] = filterShape.length(a + 2);
			out[a] = (length[a] - 1) * strides[a] + kernel[a] - cropBefore[a] - cropAfter[a];
			if (out[a] < 1) {
				throw new IllegalArgumentException("Cropping " + cropBefore[a] + " and " + cropAfter[a]
						+ " leaves no output along volume axis " + a);
			}

			// k - 1 zeros before the spread input, and enough after it for the last window
			padded[a] = Math.max(length[a] * strides[a] + kernel[a] - 1,
					out[a] + cropBefore[a] + kernel[a] - 1);
		}

		if (biases != null && biases.getShape().getTotalSize() != outChannels) {
			throw new IllegalArgumentException("Transposed convolution requires one bias per output "
					+ "channel, not biases " + biases.getShape() + " for filters " + filterShape);
		}

		TraversalPolicy outputShape = shape(batch, outChannels, out[0], out[1], out[2]);
		int planes = batch * inChannels;

		Factor<PackedCollection> operator = input -> {
			CollectionProducer spread = pad(
					shape(planes, length[0], strides[0], length[1], strides[1], length[2], strides[2]),
					c(input).reshape(planes, length[0], 1, length[1], 1, length[2], 1),
					0, 0, 0, 0, 0, 0, 0)
					.reshape(planes, length[0] * strides[0], length[1] * strides[1], length[2] * strides[2]);
			CollectionProducer window = pad(shape(planes, padded[0], padded[1], padded[2]), spread,
					0, kernel[0] - 1, kernel[1] - 1, kernel[2] - 1);

			// The native loop runs over the input channels and the depth and height of the filter
			// window; only the filter width is unrolled, so each loop body stays small.
			int planesPerChannel = kernel[0] * kernel[1];
			LoopedWeightedSumComputation.InputIndexer inputIndexer = (outputIdx, outerIdx, innerIdx) -> {
				Expression<?> x = outputIdx.imod(out[2]).add(innerIdx).add(cropBefore[2]);
				Expression<?> y = outputIdx.divide(out[2]).imod(out[1])
						.add(outerIdx.imod(kernel[1])).add(cropBefore[1]);
				Expression<?> z = outputIdx.divide(out[2] * out[1]).imod(out[0])
						.add(outerIdx.divide(kernel[1]).imod(kernel[0])).add(cropBefore[0]);
				Expression<?> plane = outputIdx.divide(out[2] * out[1] * out[0] * outChannels)
						.multiply(inChannels).add(outerIdx.divide(planesPerChannel));
				return plane.multiply(padded[0]).add(z).multiply(padded[1]).add(y).multiply(padded[2]).add(x);
			};

			LoopedWeightedSumComputation.WeightIndexer weightIndexer = (outputIdx, outerIdx, innerIdx) -> {
				Expression<?> oc = outputIdx.divide(out[2] * out[1] * out[0]).imod(outChannels);
				Expression<?> ic = outerIdx.divide(planesPerChannel);
				Expression<?> flippedPlane = outerIdx.imod(planesPerChannel).multiply(-1).add(planesPerChannel - 1);
				Expression<?> flippedColumn = innerIdx.multiply(-1).add(kernel[2] - 1);
				return ic.multiply(outChannels).add(oc).multiply(planesPerChannel).add(flippedPlane)
						.multiply(kernel[2]).add(flippedColumn);
			};

			CollectionProducer result = c(new LoopedWeightedSumComputation("convTranspose3dLooped",
					outputShape.traverseEach(), inChannels * planesPerChannel, kernel[2],
					shape(planes, padded[0], padded[1], padded[2]), filterShape,
					inputIndexer, weightIndexer, window, cp(filters)));

			if (biases != null) {
				int volume = out[0] * out[1] * out[2];
				result = result.reshape(batch, outChannels, volume)
						.add(cp(biases).repeat(batch).traverse(2).repeat(volume))
						.reshape(outputShape);
			}

			return result.traverseEach();
		};

		return layer("convTranspose3d", inputShape.traverseEach(), outputShape.traverseEach(),
				operator, biases == null ? List.of(filters) : List.of(filters, biases),
				new OperationList(), requirements);
	}

	/**
	 * Creates a 3-D transposed convolution block that is causal along its first volume axis:
	 * the full result is cropped by {@code kD - sD} positions at the end of the depth axis and
	 * none at the start, so each input depth {@code d} contributes only to output depths
	 * {@code d * sD .. d * sD + kD - 1} and output depth {@code j} depends only on input depths
	 * up to {@code j / sD} — never on a later one. An input of depth {@code D} gives
	 * {@code D * sD} output depths. The height and width axes are cropped symmetrically by
	 * {@code spatialPadding}.
	 *
	 * @param inputShape     the input shape {@code (batch, inChannels, depth, height, width)}
	 * @param filters        the filters, of shape {@code (inChannels, outChannels, kD, kH, kW)}
	 * @param biases         the bias of each output channel, or {@code null}
	 * @param strides        the stride (upsampling factor) along the depth, height and width axes
	 * @param spatialPadding the positions cropped from both ends of the height and width axes
	 * @param requirements   optional compute requirements
	 * @return the causal transposed convolution block
	 * @throws IllegalArgumentException if the depth kernel is shorter than the depth stride
	 */
	default Block causalConvTranspose3d(TraversalPolicy inputShape, PackedCollection filters,
										PackedCollection biases, int[] strides, int spatialPadding,
										ComputeRequirement... requirements) {
		int kernelDepth = filters.getShape().length(2);
		if (kernelDepth < strides[0]) {
			throw new IllegalArgumentException("A causal transposed convolution requires a depth kernel "
					+ "of at least the depth stride, not " + kernelDepth + " < " + strides[0]);
		}

		return convTranspose3d(inputShape, filters, biases, strides,
				new int[] { 0, spatialPadding, spatialPadding },
				new int[] { kernelDepth - strides[0], spatialPadding, spatialPadding }, requirements);
	}

	/**
	 * Creates a spatio-temporal patch embedding: the input volume of shape
	 * {@code (batch, channels, depth, height, width)} is cut into non-overlapping
	 * {@code pD × pH × pW} patches and each patch is projected to one token of {@code filters}
	 * features, giving {@code (batch, tokens, filters)} with the tokens ordered depth-major
	 * (then height, then width). The projection is exactly a {@link #convolution3d 3-D
	 * convolution} whose kernel and stride are both the patch size, so the filters have the
	 * layout of PyTorch's {@code Conv3d(channels, features, patch, stride=patch)} weight,
	 * {@code (filters, channels, pD, pH, pW)}, and the patch vector is flattened channel-major.
	 *
	 * @param inputShape   the input shape {@code (batch, channels, depth, height, width)}, whose
	 *                     volume axes are multiples of the patch size
	 * @param filters      the projection, of shape {@code (features, channels, pD, pH, pW)}
	 * @param biases       the bias of each feature, or {@code null}
	 * @param requirements optional compute requirements
	 * @return the patch embedding block
	 * @throws IllegalArgumentException if a volume axis is not a multiple of the patch size
	 */
	default Block patchEmbedding3d(TraversalPolicy inputShape, PackedCollection filters,
								   PackedCollection biases, ComputeRequirement... requirements) {
		TraversalPolicy filterShape = filters.getShape();
		int[] patch = { filterShape.length(2), filterShape.length(3), filterShape.length(4) };
		for (int a = 0; a < 3; a++) {
			if (inputShape.length(a + 2) % patch[a] != 0) {
				throw new IllegalArgumentException("Input " + inputShape + " is not a whole number of "
						+ filterShape + " patches along volume axis " + a);
			}
		}

		int batch = inputShape.length(0);
		int features = filterShape.length(0);
		int tokens = (inputShape.length(2) / patch[0]) * (inputShape.length(3) / patch[1])
				* (inputShape.length(4) / patch[2]);

		SequentialBlock block = new SequentialBlock(inputShape);
		block.add(convolution3d(inputShape, filters, biases, patch, new int[3], new int[3], requirements));
		block.reshape(batch, features, tokens);
		block.permute(0, 2, 1);
		return block;
	}

	/**
	 * Creates the inverse of a spatio-temporal patch embedding's rearrangement: tokens of shape
	 * {@code (batch, tokens, pD * pH * pW * channels)}, ordered depth-major over a
	 * {@code grid[0] × grid[1] × grid[2]} grid of patches, are placed back into a volume of shape
	 * {@code (batch, channels, grid[0] * pD, grid[1] * pH, grid[2] * pW)}. Each token vector is
	 * read channel-last, {@code (pD, pH, pW, channels)}, the layout in which diffusion
	 * transformers' final projection produces it. The block has no weights; the projection
	 * from the model width to the patch vector is a dense layer before it.
	 *
	 * @param batch    the batch size
	 * @param channels the channels of the output volume
	 * @param grid     the number of patches along the depth, height and width axes
	 * @param patch    the patch size along the depth, height and width axes
	 * @return the rearrangement block
	 */
	default Block patchUnembedding3d(int batch, int channels, int[] grid, int[] patch) {
		requireVolumeAxes("grid", grid, 1);
		requireVolumeAxes("patch", patch, 1);

		TraversalPolicy tokenShape = shape(batch, grid[0] * grid[1] * grid[2],
				patch[0] * patch[1] * patch[2] * channels);
		SequentialBlock block = new SequentialBlock(tokenShape);
		block.reshape(batch, grid[0], grid[1], grid[2], patch[0], patch[1], patch[2], channels);
		block.permute(0, 7, 1, 4, 2, 5, 3, 6);
		block.reshape(batch, channels, grid[0] * patch[0], grid[1] * patch[1], grid[2] * patch[2]);
		return block;
	}

	/**
	 * Requires a per-axis argument of a volumetric layer to name exactly the three volume axes,
	 * each with a value of at least {@code minimum}.
	 *
	 * @param name    the argument name, for the error message
	 * @param values  the per-axis values
	 * @param minimum the smallest value allowed
	 * @throws IllegalArgumentException if there are not three values or one is below the minimum
	 */
	private void requireVolumeAxes(String name, int[] values, int minimum) {
		if (values == null || values.length != 3) {
			throw new IllegalArgumentException(name + " requires one value for each of the 3 volume axes");
		}

		for (int v : values) {
			if (v < minimum) {
				throw new IllegalArgumentException(name + " requires values of at least " + minimum
						+ ", not " + v);
			}
		}
	}

	/**
	 * Creates a 2D max-pooling layer factory that applies the given pooling window size
	 * to any input shape supplied at layer construction time.
	 *
	 * @param size the height and width of the square pooling window
	 * @return a function that creates a {@link CellularLayer} for any 4-D input shape
	 */
	default Function<TraversalPolicy, CellularLayer> pool2d(int size) {
		return shape -> pool2d(shape, size);
	}

	/**
	 * Creates a 2D max-pooling layer for a specific 4-D input shape.
	 *
	 * <p>The input is expected to have dimensions {@code (N, C, H, W)}.
	 * The output shape is {@code (N, C, H/size, W/size)}.</p>
	 *
	 * @param inputShape   the 4-D input shape {@code (batch, channels, height, width)}
	 * @param size         the height and width of the square pooling window
	 * @param requirements optional compute requirements
	 * @return the constructed max-pooling {@link CellularLayer}
	 */
	default CellularLayer pool2d(TraversalPolicy inputShape, int size, ComputeRequirement... requirements) {
		inputShape = padDimensions(inputShape, 2, 4);

		if (inputShape.getDimensions() != 4) {
			throw new IllegalArgumentException();
		}

		int n = inputShape.length(0);
		int c = inputShape.length(1);
		int h = inputShape.length(2);
		int w = inputShape.length(3);

		TraversalPolicy outputShape =
					shape(n, c, h / size, w / size).alignCount(inputShape);

		Factor<PackedCollection> operator = input ->
				c(input)
						.reshape(-1, c, h, w)
						.traverse(2)
						.enumerate(3, size)
						.enumerate(3, size)
						.max(4)
						.reshape(outputShape.traverseEach());
		return layer("pool2d", inputShape, outputShape, operator, requirements);
	}

	/**
	 * Creates a Conv1d layer with weight normalization.
	 *
	 * <p>Weight normalization decomposes the weight matrix W into a direction component v
	 * and a magnitude component g: W = g * v / ||v||</p>
	 *
	 * <p>This is used by Stable Audio Open / DAC autoencoders.</p>
	 *
	 * @param batchSize Batch size
	 * @param inChannels Input channels
	 * @param outChannels Output channels
	 * @param seqLength Input sequence length
	 * @param kernelSize Convolution kernel size
	 * @param stride Convolution stride
	 * @param padding Padding amount
	 * @param weightG Magnitude parameter, shape (outChannels, 1, 1)
	 * @param weightV Direction parameter, shape (outChannels, inChannels, kernelSize)
	 * @param bias Bias, shape (outChannels,) or null
	 * @param requirements Optional compute requirements
	 * @return Block implementing weight-normalized Conv1d
	 */
	default Block wnConv1d(int batchSize, int inChannels, int outChannels, int seqLength,
						   int kernelSize, int stride, int padding,
						   PackedCollection weightG, PackedCollection weightV,
						   PackedCollection bias, ComputeRequirement... requirements) {
		// Compute normalized weights: W = g * v / ||v||
		// ||v|| is computed per output channel (norm over inChannels * kernelSize)
		PackedCollection normalizedWeights = computeWeightNormWeights(weightG, weightV,
				outChannels, inChannels, kernelSize);

		// Use standard conv1d with the normalized weights
		return convolution1d(batchSize, inChannels, outChannels, seqLength,
				kernelSize, stride, padding, normalizedWeights, bias, requirements);
	}

	/**
	 * Computes normalized weights from weight normalization parameters.
	 * W = g * v / ||v|| where ||v|| is computed per output channel.
	 */
	default PackedCollection computeWeightNormWeights(PackedCollection weightG,
													  PackedCollection weightV,
													  int outChannels, int inChannels, int kernelSize) {
		// weightG shape: (outChannels, 1, 1)
		// weightV shape: (outChannels, inChannels, kernelSize)
		// Output shape: (outChannels, inChannels, kernelSize)
		return weightNormWeights(weightG, weightV,
				shape(outChannels, inChannels, kernelSize));
	}

	/**
	 * Computes weight-normalized weights W = g * v / ||v||, where the L2 norm of the
	 * direction tensor v is taken per leading-dimension channel and g supplies one
	 * magnitude per channel.
	 *
	 * <p>The whole normalization is a single computation over the weight collections:
	 * the per-channel norms are a banked reduction, and the scaled result is a
	 * broadcast multiply, so no weight value ever visits the host.</p>
	 *
	 * @param weightG Magnitude parameter, one value per leading-dimension channel
	 * @param weightV Direction parameter matching {@code resultShape}
	 * @param resultShape The output shape, whose leading dimension is the channel count
	 * @return The normalized weights with shape {@code resultShape}
	 */
	default PackedCollection weightNormWeights(PackedCollection weightG,
											   PackedCollection weightV,
											   TraversalPolicy resultShape) {
		int channels = resultShape.length(0);
		int vSize = resultShape.getTotalSize() / channels;

		PackedCollection result = new PackedCollection(resultShape);
		PackedCollection direction = weightV.reshape(shape(channels, vSize)).traverse(1);
		PackedCollection magnitude = weightG.reshape(shape(channels, 1)).traverse(1);
		PackedCollection destination = result.reshape(shape(channels, vSize)).traverse(1);

		CollectionProducer v = cp(direction);
		CollectionProducer norm = sqrt(v.multiply(v).sum());

		// Optimizing ahead of compilation isolates the norm reduction into its
		// own kernel; embedding it would unroll the sum into every element of
		// the generated expression
		Process.optimized(a(cp(destination),
				v.multiply(cp(magnitude).divide(norm.add(c(1e-12)))))).get().run();

		return result;
	}

	/**
	 * Creates a ConvTranspose1d layer with weight normalization.
	 *
	 * @param batchSize Batch size
	 * @param inChannels Input channels
	 * @param outChannels Output channels
	 * @param seqLength Input sequence length
	 * @param kernelSize Convolution kernel size
	 * @param stride Convolution stride
	 * @param padding Padding amount
	 * @param weightG Magnitude parameter, shape (inChannels, 1, 1) for transposed
	 * @param weightV Direction parameter, shape (inChannels, outChannels, kernelSize)
	 * @param bias Bias, shape (outChannels,) or null
	 * @param requirements Optional compute requirements
	 * @return Block implementing weight-normalized ConvTranspose1d
	 */
	default Block wnConvTranspose1d(int batchSize, int inChannels, int outChannels, int seqLength,
									int kernelSize, int stride, int padding,
									PackedCollection weightG, PackedCollection weightV,
									PackedCollection bias, ComputeRequirement... requirements) {
		return wnConvTranspose1d(batchSize, inChannels, outChannels, seqLength,
				kernelSize, stride, padding, 0, weightG, weightV, bias, requirements);
	}

	/**
	 * Creates a ConvTranspose1d layer with weight normalization and output padding.
	 *
	 * @param batchSize Batch size
	 * @param inChannels Input channels
	 * @param outChannels Output channels
	 * @param seqLength Input sequence length
	 * @param kernelSize Convolution kernel size
	 * @param stride Convolution stride
	 * @param padding Padding amount
	 * @param outputPadding Additional size added to output
	 * @param weightG Magnitude parameter, shape (inChannels, 1, 1) for transposed
	 * @param weightV Direction parameter, shape (inChannels, outChannels, kernelSize)
	 * @param bias Bias, shape (outChannels,) or null
	 * @param requirements Optional compute requirements
	 * @return Block implementing weight-normalized ConvTranspose1d
	 */
	default Block wnConvTranspose1d(int batchSize, int inChannels, int outChannels, int seqLength,
									int kernelSize, int stride, int padding, int outputPadding,
									PackedCollection weightG, PackedCollection weightV,
									PackedCollection bias, ComputeRequirement... requirements) {
		// For transposed conv, weight shape is (inChannels, outChannels, kernelSize)
		// Normalize over outChannels * kernelSize per input channel
		PackedCollection normalizedWeights = computeWeightNormWeightsTransposed(weightG, weightV,
				inChannels, outChannels, kernelSize);

		return convTranspose1d(batchSize, inChannels, outChannels, seqLength,
				kernelSize, stride, padding, outputPadding, normalizedWeights, bias, requirements);
	}

	/**
	 * Computes normalized weights for transposed convolution.
	 * W = g * v / ||v|| where ||v|| is computed per input channel (first dimension).
	 */
	default PackedCollection computeWeightNormWeightsTransposed(PackedCollection weightG,
																PackedCollection weightV,
																int inChannels, int outChannels, int kernelSize) {
		return weightNormWeights(weightG, weightV,
				shape(inChannels, outChannels, kernelSize));
	}
}
