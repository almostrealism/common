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
import java.util.function.BinaryOperator;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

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
	 * <p>The layer is the one-axis case of {@link #convTransposeOperator}, with {@code padding}
	 * positions cropped from each end of the full result.</p>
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
		TraversalPolicy inputShape = shape(batchSize, inputChannels, seqLength);
		TraversalPolicy filterShape = shape(inputChannels, outputChannels, kernelSize);

		if (weights.getShape().getTotalSize() != filterShape.getTotalSize()) {
			throw new IllegalArgumentException("Weight shape mismatch: expected " +
					filterShape + " but got " + weights.getShape());
		}
		PackedCollection filters = weights.reshape(filterShape);

		int[] strides = { stride };
		int[] cropBefore = { padding };
		int[] cropAfter = { padding - outputPadding };
		TraversalPolicy outputShape = convTransposeOutputShape(inputShape, filterShape,
				strides, cropBefore, cropAfter);

		return layer("convTranspose1d", inputShape.traverseEach(), outputShape.traverseEach(),
				convTransposeOperator(inputShape, filters, bias, strides, cropBefore, cropAfter),
				bias != null ? List.of(filters, bias) : List.of(filters),
				new OperationList(), requirements);
	}

	/**
	 * Builds the forward operator of a transposed convolution over any number of volume axes (one
	 * for a sequence, three for a video): every input position scatters its channels, weighted by
	 * a {@code k1 × ... × kN} filter per output channel, onto the output window that starts at the
	 * stride times its position. Along an axis of input length {@code L} the full result has
	 * {@code (L - 1) * s + k} positions, of which {@code cropBefore[a]} are removed from the start
	 * and {@code cropAfter[a]} from the end; a negative {@code cropAfter[a]} extends the axis past
	 * the full result instead, the added positions holding only the bias.
	 *
	 * <p>The computation gathers rather than scatters. Along each axis, position {@code p} of the
	 * full result receives only the inputs {@code p / s - t} for {@code t} from {@code 0} to
	 * {@code ceil(k / s) - 1}, each weighted by filter element {@code p % s + t * s}. The sum visits
	 * those terms alone, in ascending input position, rather than every filter element against an
	 * input spread out with {@code s - 1} zeros between its elements: with a stride of 2 on three
	 * axes that is an eighth of the products. The input is padded with {@code ceil(k / s) - 1} zeros
	 * before each axis, for the windows that reach past it, and the filters are padded to a multiple
	 * of the stride along an axis where they are not one.</p>
	 *
	 * <p>The sum is a {@link LoopedWeightedSumComputation} that loops natively over the input
	 * channels and the terms of every axis but the last, and unrolls only the last.</p>
	 *
	 * @param inputShape the input shape {@code (batch, inChannels, L1, ..., LN)}
	 * @param filters    the filters, of shape {@code (inChannels, outChannels, k1, ..., kN)}
	 * @param biases     the bias of each output channel, of shape {@code (outChannels)}, or
	 *                   {@code null}
	 * @param strides    the stride (upsampling factor) along each volume axis
	 * @param cropBefore the positions removed from the start of each axis of the full result
	 * @param cropAfter  the positions removed from the end of each axis of the full result
	 * @return the transposed convolution operator, whose output has the shape
	 *         {@link #convTransposeOutputShape}
	 * @throws IllegalArgumentException if the shapes do not describe a transposed convolution, a
	 *                                  stride is not positive, a crop before is negative, a crop
	 *                                  removes every position, or the number of biases differs
	 *                                  from the number of output channels
	 */
	default Factor<PackedCollection> convTransposeOperator(TraversalPolicy inputShape,
														   PackedCollection filters,
														   PackedCollection biases,
														   int[] strides, int[] cropBefore,
														   int[] cropAfter) {
		TraversalPolicy filterShape = filters.getShape();
		TraversalPolicy outputShape = convTransposeOutputShape(inputShape, filterShape,
				strides, cropBefore, cropAfter);

		int axes = strides.length;
		int batch = inputShape.length(0);
		int inChannels = inputShape.length(1);
		int outChannels = filterShape.length(1);
		if (biases != null && biases.getShape().getTotalSize() != outChannels) {
			throw new IllegalArgumentException("Transposed convolution requires one bias per output "
					+ "channel, not biases " + biases.getShape() + " for filters " + filterShape);
		}

		int[] terms = new int[axes];
		int[] planes = new int[axes + 1];
		int[] window = new int[axes + 1];
		int[] windowPadding = new int[axes + 1];
		int[] taps = new int[axes + 2];
		planes[0] = batch * inChannels;
		window[0] = planes[0];
		taps[0] = inChannels;
		taps[1] = outChannels;
		for (int a = 0; a < axes; a++) {
			int kernel = filterShape.length(a + 2);
			int lastPosition = outputShape.length(a + 2) + cropBefore[a] - 1;
			terms[a] = (kernel + strides[a] - 1) / strides[a];
			planes[a + 1] = inputShape.length(a + 2);
			window[a + 1] = Math.max(planes[a + 1], lastPosition / strides[a] + 1) + terms[a] - 1;
			windowPadding[a + 1] = terms[a] - 1;
			taps[a + 2] = terms[a] * strides[a];
		}

		int last = axes - 1;
		int volume = outputShape.getTotalSize() / (batch * outChannels);
		int[] outputStride = new int[axes];
		int[] termStride = new int[axes];
		outputStride[last] = 1;
		int outerTerms = 1;
		for (int a = last - 1; a >= 0; a--) {
			outputStride[a] = outputStride[a + 1] * outputShape.length(a + 3);
			termStride[a] = outerTerms;
			outerTerms *= terms[a];
		}

		int channelTerms = outerTerms;
		IntFunction<UnaryOperator<Expression<?>>> position = a -> outputIdx ->
				outputIdx.divide(outputStride[a]).imod(outputShape.length(a + 2)).add(cropBefore[a]);
		IntFunction<BinaryOperator<Expression<?>>> term = a -> (outerIdx, innerIdx) ->
				a == last ? innerIdx : outerIdx.divide(termStride[a]).imod(terms[a]);

		LoopedWeightedSumComputation.InputIndexer inputIndexer = (outputIdx, outerIdx, innerIdx) -> {
			Expression<?> index = outputIdx.divide(volume * outChannels).multiply(inChannels)
					.add(outerIdx.divide(channelTerms));
			for (int a = 0; a < axes; a++) {
				index = index.multiply(window[a + 1])
						.add(position.apply(a).apply(outputIdx).divide(strides[a]))
						.add(term.apply(a).apply(outerIdx, innerIdx));
			}

			return index;
		};

		LoopedWeightedSumComputation.WeightIndexer weightIndexer = (outputIdx, outerIdx, innerIdx) -> {
			Expression<?> index = outerIdx.divide(channelTerms).multiply(outChannels)
					.add(outputIdx.divide(volume).imod(outChannels));
			for (int a = 0; a < axes; a++) {
				Expression<?> flipped = term.apply(a).apply(outerIdx, innerIdx).multiply(-1).add(terms[a] - 1);
				index = index.multiply(taps[a + 2])
						.add(flipped.multiply(strides[a]))
						.add(position.apply(a).apply(outputIdx).imod(strides[a]));
			}

			return index;
		};

		TraversalPolicy windowShape = shape(window);
		TraversalPolicy tapShape = shape(taps);
		return input -> {
			CollectionProducer windows = pad(windowShape, c(input).reshape(planes), windowPadding);
			CollectionProducer weights = tapShape.equalsIgnoreAxis(filterShape) ?
					cp(filters) : pad(tapShape, cp(filters), new int[axes + 2]);

			CollectionProducer result = c(new LoopedWeightedSumComputation("convTransposeLooped",
					outputShape.traverseEach(), inChannels * channelTerms, terms[last],
					windowShape, tapShape, inputIndexer, weightIndexer, windows, weights));

			if (biases != null) {
				result = result.reshape(batch, outChannels, volume)
						.add(cp(biases.reshape(outChannels)).repeat(batch).traverse(2).repeat(volume))
						.reshape(outputShape);
			}

			return result.traverseEach();
		};
	}

	/**
	 * Returns the output shape of a transposed convolution over an input of the given shape:
	 * {@code (batch, outChannels, o1, ..., oN)} with
	 * {@code oA = (LA - 1) * sA + kA - cropBefore[A] - cropAfter[A]}.
	 *
	 * @param inputShape  the input shape {@code (batch, inChannels, L1, ..., LN)}
	 * @param filterShape the filter shape {@code (inChannels, outChannels, k1, ..., kN)}
	 * @param strides     the stride along each volume axis
	 * @param cropBefore  the positions removed from the start of each axis of the full result
	 * @param cropAfter   the positions removed from the end of each axis of the full result
	 * @return the output shape
	 * @throws IllegalArgumentException if the shapes do not describe a transposed convolution over
	 *                                  {@code strides.length} volume axes, a stride is not
	 *                                  positive, a crop before is negative, or a crop removes every
	 *                                  position
	 */
	default TraversalPolicy convTransposeOutputShape(TraversalPolicy inputShape, TraversalPolicy filterShape,
													 int[] strides, int[] cropBefore, int[] cropAfter) {
		int axes = strides.length;
		requireAxes("strides", strides, axes, 1);
		requireAxes("cropBefore", cropBefore, axes, 0);
		requireAxes("cropAfter", cropAfter, axes, Integer.MIN_VALUE);

		if (axes < 1 || inputShape.getDimensions() != axes + 2 || filterShape.getDimensions() != axes + 2
				|| filterShape.length(0) != inputShape.length(1)) {
			throw new IllegalArgumentException("A transposed convolution over " + axes + " volume axes requires "
					+ (axes + 2) + "-D input and filters whose first axis matches the input channels, not input "
					+ inputShape + " and filters " + filterShape);
		}

		int[] out = new int[axes + 2];
		out[0] = inputShape.length(0);
		out[1] = filterShape.length(1);
		for (int a = 0; a < axes; a++) {
			out[a + 2] = (inputShape.length(a + 2) - 1) * strides[a] + filterShape.length(a + 2)
					- cropBefore[a] - cropAfter[a];
			if (out[a + 2] < 1) {
				throw new IllegalArgumentException("Cropping " + cropBefore[a] + " and " + cropAfter[a]
						+ " leaves no output along volume axis " + a);
			}
		}

		return shape(out);
	}

	/**
	 * Requires a per-axis argument of a volumetric layer to name exactly {@code axes} volume axes,
	 * each with a value of at least {@code minimum}.
	 *
	 * @param name    the argument name, for the error message
	 * @param values  the per-axis values
	 * @param axes    the number of volume axes
	 * @param minimum the smallest value allowed
	 * @throws IllegalArgumentException if there is not one value per axis or one is below the minimum
	 */
	private void requireAxes(String name, int[] values, int axes, int minimum) {
		if (values == null || values.length != axes) {
			throw new IllegalArgumentException(name + " requires one value for each of the " + axes
					+ " volume axes");
		}

		for (int v : values) {
			if (v < minimum) {
				throw new IllegalArgumentException(name + " requires values of at least " + minimum
						+ ", not " + v);
			}
		}
	}

	/**
	 * Transposed 1D convolution of a {@code [batch, inputChannels, seqLength]} signal, as a
	 * computation: the one-axis case of {@link #convTransposeOperator}, with {@code padding}
	 * positions cropped from the start of the full result and {@code padding - outputPadding}
	 * from its end. The output length is
	 * {@code (seqLength - 1) * stride - 2 * padding + kernelSize + outputPadding}.
	 *
	 * @param input         the signal, {@code [batch, inputChannels, seqLength]}
	 * @param weights       the kernel, {@code [inputChannels, outputChannels, kernelSize]}
	 * @param bias          the bias, {@code [outputChannels]}, or null
	 * @param stride        the stride (upsampling factor)
	 * @param padding       the padding removed from each end of the output
	 * @param outputPadding the extra length added to the end of the output
	 * @return the output, {@code [batch, outputChannels, outLength]}
	 * @throws IllegalArgumentException if the shapes do not describe a transposed convolution
	 */
	default CollectionProducer convTranspose1d(Producer<PackedCollection> input, PackedCollection weights,
											   PackedCollection bias, int stride, int padding, int outputPadding) {
		return c(convTransposeOperator(shape(input), weights, bias, new int[] { stride },
				new int[] { padding }, new int[] { padding - outputPadding }).getResultant(input));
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
