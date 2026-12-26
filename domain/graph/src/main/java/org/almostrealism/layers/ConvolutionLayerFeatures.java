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
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.relation.Factor;
import io.almostrealism.relation.Producer;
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
	 * Creates a cellular layer with learnable weights, some of which it owns, and an explicit
	 * setup operation.
	 *
	 * <p>Declared abstractly so that the 2-D convolutions below can give the layer the filters and
	 * biases they allocate. The default implementation lives on {@link LayerFeatures}.</p>
	 *
	 * @param name         a human-readable label for the layer
	 * @param inputShape   the expected input shape
	 * @param outputShape  the shape produced by the operator
	 * @param operator     the differentiable forward operator
	 * @param weights      the learnable parameter collections
	 * @param owned        those of the weights the layer releases when it is destroyed
	 * @param setup        the setup operation to run before the first forward pass
	 * @param requirements optional compute requirements
	 * @return the constructed {@link CellularLayer}
	 */
	CellularLayer layer(String name, TraversalPolicy inputShape, TraversalPolicy outputShape,
						Factor<PackedCollection> operator,
						List<PackedCollection> weights,
						List<PackedCollection> owned,
						Supplier<Runnable> setup,
						ComputeRequirement... requirements);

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
	 * Creates a dilated 1D convolution block: {@link #convolution1d(Producer, PackedCollection,
	 * PackedCollection, int, int, int)} as a layer that owns its weights. A dilation of one is
	 * the ordinary convolution and is delegated to the existing
	 * {@link #convolution1d(int, int, int, int, int, int, int, PackedCollection, PackedCollection,
	 * ComputeRequirement...)} block.
	 *
	 * @param batchSize      Batch size
	 * @param inputChannels  Number of input channels
	 * @param outputChannels Number of output channels
	 * @param seqLength      Input sequence length
	 * @param kernelSize     Size of the convolution kernel
	 * @param stride         Stride of the convolution
	 * @param padding        Zero-padding added to both sides of the input
	 * @param dilation       Spacing between the kernel taps
	 * @param weights        Weight tensor with shape [outputChannels, inputChannels, kernelSize]
	 * @param bias           Optional bias tensor with shape [outputChannels], may be null
	 * @param requirements   Optional compute requirements
	 * @return Block performing the dilated 1D convolution
	 */
	default Block convolution1d(int batchSize, int inputChannels, int outputChannels,
								int seqLength, int kernelSize, int stride, int padding, int dilation,
								PackedCollection weights, PackedCollection bias,
								ComputeRequirement... requirements) {
		if (dilation == 1) {
			return convolution1d(batchSize, inputChannels, outputChannels, seqLength,
					kernelSize, stride, padding, weights, bias, requirements);
		}

		PackedCollection filters = weights.reshape(shape(outputChannels, inputChannels, kernelSize));
		int outLength = convolution1dOutputLength(seqLength, kernelSize, stride, padding, dilation);
		return layer("conv1dDilated", shape(batchSize, inputChannels, seqLength).traverseEach(),
				shape(batchSize, outputChannels, outLength).traverseEach(),
				input -> convolution1d(input, filters, bias, stride, padding, dilation),
				bias != null ? List.of(filters, bias) : List.of(filters),
				new OperationList(), requirements);
	}

	/**
	 * The output length of a 1D convolution:
	 * {@code (seqLength + 2 * padding - dilation * (kernelSize - 1) - 1) / stride + 1}.
	 *
	 * @param seqLength  Input sequence length
	 * @param kernelSize Size of the convolution kernel
	 * @param stride     Stride of the convolution
	 * @param padding    Zero-padding added to both sides of the input
	 * @param dilation   Spacing between the kernel taps
	 * @return the number of output positions
	 */
	default int convolution1dOutputLength(int seqLength, int kernelSize, int stride, int padding, int dilation) {
		return (seqLength + 2 * padding - dilation * (kernelSize - 1) - 1) / stride + 1;
	}

	/**
	 * A 1D convolution of a {@code [batch, inputChannels, seqLength]} input with arbitrary
	 * stride, zero-padding and dilation, as a computation rather than a layer, so it can be
	 * composed with other producers (gated stacks, coupling networks, conditioning inputs).
	 * Output position {@code t} of output channel {@code o} is
	 * {@code bias[o] + sum_{c,k} weights[o, c, k] * padded[c, t * stride + k * dilation]}.
	 *
	 * <p>The sum is a {@link LoopedWeightedSumComputation}: the input channels are a native loop
	 * and the kernel taps are unrolled, and the computation is always its own kernel, so a
	 * convolution whose input is another convolution's output reads that output from a buffer
	 * rather than recomputing it per element.</p>
	 *
	 * @param input    the input, shaped {@code [batch, inputChannels, seqLength]}
	 * @param weights  the filters, shaped {@code [outputChannels, inputChannels, kernelSize]}
	 * @param bias     the per-output-channel bias, shaped {@code [outputChannels]}, or null
	 * @param stride   the stride
	 * @param padding  zero-padding added to both ends of the input
	 * @param dilation spacing between kernel taps
	 * @return the convolution, shaped {@code [batch, outputChannels, outLength]}
	 * @throws IllegalArgumentException if the shapes do not describe a convolution
	 */
	default CollectionProducer convolution1d(Producer<PackedCollection> input,
											 PackedCollection weights, PackedCollection bias,
											 int stride, int padding, int dilation) {
		TraversalPolicy inputShape = shape(input);
		TraversalPolicy filterShape = weights.getShape();
		if (inputShape.getDimensions() != 3 || filterShape.getDimensions() != 3
				|| filterShape.length(1) != inputShape.length(1)) {
			throw new IllegalArgumentException("convolution1d requires an input [batch, channels, length] and filters"
					+ " [out, channels, kernel], not " + inputShape + " and " + filterShape);
		}

		int batchSize = inputShape.length(0);
		int inputChannels = inputShape.length(1);
		int seqLength = inputShape.length(2);
		int outputChannels = filterShape.length(0);
		int kernelSize = filterShape.length(2);
		int paddedLength = seqLength + 2 * padding;
		int outLength = convolution1dOutputLength(seqLength, kernelSize, stride, padding, dilation);
		if (outLength < 1) {
			throw new IllegalArgumentException("convolution1d of length " + seqLength
					+ " with kernel " + kernelSize + " and dilation " + dilation + " has no output");
		}

		CollectionProducer in = c(input).reshape(batchSize, inputChannels, seqLength);
		if (padding > 0) {
			in = pad(shape(batchSize, inputChannels, paddedLength), in, 0, 0, padding);
		}

		LoopedWeightedSumComputation.InputIndexer inputIndexer = (outputIdx, channelIdx, tapIdx) -> {
			Expression<?> b = outputIdx.divide(outputChannels * outLength);
			Expression<?> t = outputIdx.imod(outLength);
			return b.multiply(inputChannels).add(channelIdx).multiply(paddedLength)
					.add(t.multiply(stride)).add(tapIdx.multiply(dilation));
		};

		LoopedWeightedSumComputation.WeightIndexer weightIndexer = (outputIdx, channelIdx, tapIdx) -> {
			Expression<?> o = outputIdx.divide(outLength).imod(outputChannels);
			return o.multiply(inputChannels * kernelSize).add(channelIdx.multiply(kernelSize)).add(tapIdx);
		};

		CollectionProducer result = c(new LoopedWeightedSumComputation("convolution1dLooped",
				shape(batchSize, outputChannels, outLength).traverseEach(),
				inputChannels, kernelSize,
				shape(batchSize * inputChannels, paddedLength), filterShape,
				inputIndexer, weightIndexer,
				in.reshape(batchSize * inputChannels, paddedLength), cp(weights)))
				.reshape(batchSize, outputChannels, outLength);

		if (bias != null) {
			result = result.add(cp(bias.reshape(outputChannels)).repeat(batchSize)
					.traverse(2).repeat(outLength));
		}

		return result.traverseEach();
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

		Factor<PackedCollection> operator = input ->
				convTranspose1d(input, filters, bias, stride, padding, outputPadding);

		return layer("convTranspose1d", inputShape.traverseEach(), outputShape.traverseEach(),
					operator, bias != null ? List.of(filters, bias) : List.of(filters),
					new OperationList(), requirements);
	}

	/**
	 * Transposed 1D convolution of a {@code [batch, inputChannels, seqLength]} signal, as a
	 * computation: the input is zero-stuffed by {@code stride}, padded by
	 * {@code kernelSize - 1 - padding} on the left, and correlated with the flipped kernel.
	 * The output length is {@code (seqLength - 1) * stride - 2 * padding + kernelSize + outputPadding}.
	 *
	 * @param input         the signal, {@code [batch, inputChannels, seqLength]}
	 * @param weights       the kernel, {@code [inputChannels, outputChannels, kernelSize]}
	 * @param bias          the bias, {@code [outputChannels]}, or null
	 * @param stride        the stride (upsampling factor)
	 * @param padding       the padding removed from each end of the output
	 * @param outputPadding the extra length added to the end of the output
	 * @return the output, {@code [batch, outputChannels, outLength]}
	 */
	default CollectionProducer convTranspose1d(Producer<PackedCollection> input, PackedCollection weights,
											   PackedCollection bias, int stride, int padding, int outputPadding) {
		TraversalPolicy inShape = shape(input);
		int batchSize = inShape.length(0);
		int inputChannels = inShape.length(1);
		int seqLength = inShape.length(2);
		TraversalPolicy filterShape = weights.getShape();
		if (filterShape.getDimensions() != 3 || filterShape.length(0) != inputChannels) {
			throw new IllegalArgumentException("Weight shape " + filterShape +
					" is not [" + inputChannels + ", outputChannels, kernelSize]");
		}

		int outputChannels = filterShape.length(1);
		int kernelSize = filterShape.length(2);
		int outLength = (seqLength - 1) * stride - 2 * padding + kernelSize + outputPadding;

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

		TraversalPolicy loopedOutputShape = shape(batchSize, outputChannels, outLength).traverseEach();
		TraversalPolicy loopedInputShape = shape(batchSize * inputChannels, paddedExpandedLength);

		LoopedWeightedSumComputation.InputIndexer inputIndexer = (outputIdx, outerIdx, innerIdx) -> {
			Expression<?> b = outputIdx.divide(outputChannels * outLength);
			Expression<?> o = outputIdx.imod(outLength);
			return b.multiply(inputChannels).add(outerIdx).multiply(paddedExpandedLength).add(o).add(innerIdx);
		};

		LoopedWeightedSumComputation.WeightIndexer weightIndexer = (outputIdx, outerIdx, innerIdx) -> {
			Expression<?> oc = outputIdx.divide(outLength).imod(outputChannels);
			Expression<?> flippedK = innerIdx.multiply(-1).add(kernelSize - 1);
			return outerIdx.multiply(outputChannels * kernelSize).add(oc.multiply(kernelSize)).add(flippedK);
		};

		LoopedWeightedSumComputation computation = new LoopedWeightedSumComputation(
				"convTranspose1dLooped", loopedOutputShape, inputChannels, kernelSize,
				loopedInputShape, filterShape, inputIndexer, weightIndexer, upsampledFlat, cp(weights));

		CollectionProducer result = c(computation).reshape(batchSize, outputChannels, outLength);
		if (bias != null) {
			result = result.add(cp(bias.reshape(outputChannels)).repeat(batchSize).traverse(2).repeat(outLength));
		}

		return result.traverseEach();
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

		return convolution2d(inputShape, filters, biases, true, 1, padding, setup, requirements);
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
		return convolution2d(padDimensions(inputShape, 2, 4), filters, biases, false, stride, padding,
				new OperationList(), requirements);
	}

	/**
	 * Builds a 2-D convolution block over the given filters: the zero padding, when there is any,
	 * then the convolution layer, whose setup is {@code setup}.
	 *
	 * @param inputShape   the four-dimensional input shape {@code (batch, channels, height, width)}
	 * @param filters      the filters, of shape {@code (filters, channels, size, size)}
	 * @param biases       the bias of each filter, or {@code null} for no bias
	 * @param allocated    whether the filters and biases were allocated for the layer, which then
	 *                     releases them when it is destroyed
	 * @param stride       the distance between the windows of consecutive output positions
	 * @param padding      the number of zeros added to both sides of each spatial axis
	 * @param setup        the operations that initialize the filters and biases, if any
	 * @param requirements optional compute requirements
	 * @return the convolution block
	 * @throws IllegalArgumentException if the shapes do not describe a 2-D convolution, the
	 *                                  stride is not positive, or the padding is negative
	 */
	private Block convolution2d(TraversalPolicy inputShape, PackedCollection filters,
								PackedCollection biases, boolean allocated, int stride, int padding,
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
		List<PackedCollection> weights = biases == null ? List.of(filters) : List.of(filters, biases);
		CellularLayer layer = layer("convolution2d",
								convInputShape.traverse(1), outputShape.traverse(1),
								operator, weights, allocated ? weights : List.of(),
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
	 * <p>The returned block owns the normalized filters: its setup computes them from g and v,
	 * which must still hold their values then, and destroying it releases them. It borrows g, v
	 * and the bias.</p>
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
		return weightNormalized(shape(batchSize, inChannels, seqLength),
				shape(outChannels, inChannels, kernelSize), weightG, weightV,
				filters -> convolution1d(batchSize, inChannels, outChannels, seqLength,
						kernelSize, stride, padding, filters, bias, requirements));
	}

	/**
	 * Builds a block around a convolution whose filters are weight-normalized. The block owns the
	 * filters, computes them during its setup by {@link #weightNorm} and releases them when it is
	 * destroyed.
	 *
	 * @param inputShape  the input shape of the convolution
	 * @param filterShape the shape of the filters, whose leading dimension is the channel count
	 * @param weightG     magnitude parameter, one value per leading-dimension channel
	 * @param weightV     direction parameter matching {@code filterShape}
	 * @param convolution builds the convolution over the filters it is given
	 * @return the block
	 */
	private Block weightNormalized(TraversalPolicy inputShape, TraversalPolicy filterShape,
								   PackedCollection weightG, PackedCollection weightV,
								   Function<PackedCollection, Block> convolution) {
		return Destroyable.initialize(new SequentialBlock(inputShape), block ->
				block.add(convolution.apply(block.state(filterShape,
						filters -> weightNorm(weightG, weightV, filters)))));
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
	 * magnitude per channel. The {@link #weightNorm} operation is run at once, for a caller
	 * that holds the weights itself; the caller owns the returned collection.
	 *
	 * @param weightG Magnitude parameter, one value per leading-dimension channel
	 * @param weightV Direction parameter matching {@code resultShape}
	 * @param resultShape The output shape, whose leading dimension is the channel count
	 * @return The normalized weights with shape {@code resultShape}
	 */
	default PackedCollection weightNormWeights(PackedCollection weightG,
											   PackedCollection weightV,
											   TraversalPolicy resultShape) {
		PackedCollection result = new PackedCollection(resultShape);

		// Optimizing ahead of compilation isolates the norm reduction into its
		// own kernel; embedding it would unroll the sum into every element of
		// the generated expression
		Process.optimized(weightNorm(weightG, weightV, result)).get().run();

		return result;
	}

	/**
	 * Returns the operation that writes the weight-normalized weights W = g * v / ||v|| into
	 * {@code result}, where the L2 norm of the direction tensor v is taken per leading-dimension
	 * channel and g supplies one magnitude per channel.
	 *
	 * <p>The whole normalization is a single computation over the weight collections:
	 * the per-channel norms are a banked reduction, and the scaled result is a
	 * broadcast multiply, so no weight value ever visits the host.</p>
	 *
	 * @param weightG Magnitude parameter, one value per leading-dimension channel
	 * @param weightV Direction parameter matching the shape of {@code result}
	 * @param result  The destination, whose leading dimension is the channel count
	 * @return The operation, such as a block's setup can include
	 */
	default Supplier<Runnable> weightNorm(PackedCollection weightG,
										  PackedCollection weightV,
										  PackedCollection result) {
		int channels = result.getShape().length(0);
		int vSize = result.getShape().getTotalSize() / channels;

		PackedCollection direction = weightV.reshape(shape(channels, vSize)).traverse(1);
		PackedCollection magnitude = weightG.reshape(shape(channels, 1)).traverse(1);
		PackedCollection destination = result.reshape(shape(channels, vSize)).traverse(1);

		CollectionProducer v = cp(direction);
		CollectionProducer norm = sqrt(v.multiply(v).sum());

		return a(cp(destination), v.multiply(cp(magnitude).divide(norm.add(c(1e-12)))));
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
	 * <p>The returned block owns the normalized filters: its setup computes them from g and v,
	 * which must still hold their values then, and destroying it releases them. It borrows g, v
	 * and the bias.</p>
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
		return weightNormalized(shape(batchSize, inChannels, seqLength),
				shape(inChannels, outChannels, kernelSize), weightG, weightV,
				filters -> convTranspose1d(batchSize, inChannels, outChannels, seqLength,
						kernelSize, stride, padding, outputPadding, filters, bias, requirements));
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
