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
		TraversalPolicy filterShape = shape(outputChannels, inputChannels, kernelSize);
		if (weights.getShape().getTotalSize() != filterShape.getTotalSize()) {
			throw new IllegalArgumentException("Weight shape mismatch: expected " +
					filterShape + " but got " + weights.getShape());
		}

		return convolution1d(shape(batchSize, inputChannels, seqLength), weights.reshape(filterShape), bias,
				stride, padding, padding, 1, 1, requirements);
	}

	/**
	 * Creates a 1D convolution layer with independent padding on each side, dilation and channel
	 * groups. An input of {@code length} samples gives
	 * {@code (length + paddingBefore + paddingAfter - (kernel - 1) * dilation - 1) / stride + 1}.
	 *
	 * <p>Independent padding is what distinguishes the ways a convolution can keep its length: a
	 * centered convolution pads both sides alike, and a <em>causal</em> one, whose output never
	 * depends on a later input, pads only before the signal, by {@code (kernel - 1) * dilation}.</p>
	 *
	 * <p>With {@code groups} above one the channels are divided into that many runs of consecutive
	 * channels, and each run of output channels is computed from the matching run of input channels
	 * alone, as PyTorch's {@code Conv1d(..., groups)} does.</p>
	 *
	 * <p>Every setting is computed by the same {@link #weightedSum weighted sum}. A dilated
	 * convolution is an undilated one of each of the {@code dilation} signals obtained by taking
	 * every {@code dilation}-th sample. When it also has a stride, the output is computed for every
	 * sample and the strided ones are kept, so the work does not fall with the stride.</p>
	 *
	 * @param inputShape    the input shape {@code (batch, inputChannels, length)}
	 * @param weights       the weights, shape {@code (outputChannels, inputChannels / groups, kernel)}
	 * @param bias          the bias, shape {@code (outputChannels)}, or {@code null} for none
	 * @param stride        the distance between the windows of consecutive output samples
	 * @param paddingBefore the number of zeros before the first sample
	 * @param paddingAfter  the number of zeros after the last sample
	 * @param dilation      the distance between the samples consecutive kernel elements read
	 * @param groups        the number of channel groups
	 * @param requirements  optional compute requirements
	 * @return the convolution layer
	 * @throws IllegalArgumentException if the shapes and settings do not describe a convolution
	 */
	default Block convolution1d(TraversalPolicy inputShape,
								PackedCollection weights, PackedCollection bias,
								int stride, int paddingBefore, int paddingAfter,
								int dilation, int groups, ComputeRequirement... requirements) {
		TraversalPolicy weightShape = weights.getShape();
		if (inputShape.getDimensions() != 3 || weightShape.getDimensions() != 3) {
			throw new IllegalArgumentException("A 1-D convolution requires a 3-D input and 3-D weights, not "
					+ inputShape + " and " + weightShape);
		} else if (stride < 1 || dilation < 1 || groups < 1 || paddingBefore < 0 || paddingAfter < 0) {
			throw new IllegalArgumentException("Convolution requires a positive stride, dilation and group "
					+ "count and non-negative padding, not stride " + stride + ", dilation " + dilation
					+ ", groups " + groups + " and padding " + paddingBefore + ", " + paddingAfter);
		}

		int batch = inputShape.length(0);
		int inputChannels = inputShape.length(1);
		int length = inputShape.length(2);
		int outputChannels = weightShape.length(0);
		int groupInputs = weightShape.length(1);
		int kernel = weightShape.length(2);
		int paddedLength = length + paddingBefore + paddingAfter;
		int reach = (kernel - 1) * dilation + 1;

		if (outputChannels % groups != 0 || groupInputs * groups != inputChannels) {
			throw new IllegalArgumentException("Weights " + weightShape + " do not map the channels of "
					+ inputShape + " in " + groups + " groups");
		} else if (reach > paddedLength) {
			throw new IllegalArgumentException("A kernel reaching over " + reach
					+ " samples does not fit a padded length of " + paddedLength);
		} else if (bias != null && bias.getShape().getTotalSize() != outputChannels) {
			throw new IllegalArgumentException("Convolution requires one bias per output channel, not "
					+ bias.getShape() + " for " + outputChannels);
		}

		if (kernel == 1 && stride == 1 && groups == 1 && paddedLength == length) {
			return new SequentialBlock(inputShape)
					.enumerate(1, 2, 1)
					.reshape(batch * length, inputChannels)
					.andThenDense(weights.reshape(weightShape.trim()), bias)
					.reshape(batch, length, outputChannels)
					.enumerate(1, 2, 1)
					.reshape(batch, outputChannels, length);
		}

		int outputLength = (paddedLength - reach) / stride + 1;
		TraversalPolicy outputShape = shape(batch, outputChannels, outputLength);

		// Dilated windows start at every sample, and the strided ones are selected afterwards
		int step = dilation == 1 ? stride : 1;
		int skip = stride / step;
		int windows = (outputLength * skip + dilation - 1) / dilation;
		while (windows * dilation % skip != 0) windows++;
		int computedLength = windows * dilation;
		int extent = dilation == 1 ? paddedLength : (windows + kernel - 1) * dilation;

		Factor<PackedCollection> operator = input -> {
			CollectionProducer in = c(input).reshape(inputShape);
			if (extent > length) {
				in = pad(shape(batch, inputChannels, extent), in, 0, 0, paddingBefore);
			}

			CollectionProducer result = groupedWeightedSum(in, cp(weights), groups, step, dilation);
			if (computedLength > outputLength) {
				result = subset(shape(batch, outputChannels, outputLength, 1),
						result.reshape(shape(batch, outputChannels, computedLength / skip, skip)), 0, 0, 0, 0)
						.reshape(outputShape);
			}

			if (bias != null) {
				result = result.add(cp(bias).repeat(batch).traverse(2).repeat(outputLength));
			}

			return result.traverseEach();
		};

		return layer("conv1d", inputShape.traverse(1), outputShape.traverse(1), operator,
				bias == null ? List.of(weights) : List.of(weights, bias), new OperationList(), requirements);
	}

	/**
	 * Slides the kernels of every group of output channels over the matching group of input
	 * channels, without padding, as one {@link #weightedSum weighted sum}. Each of a number of
	 * interleaved signals is filtered separately: with {@code phases} of them, consecutive kernel
	 * elements read samples that are {@code phases} apart.
	 *
	 * @param input   the input, shape {@code (batch, inputChannels, length * phases)}
	 * @param weights the kernels, shape {@code (outputChannels, inputChannels / groups, kernel)}
	 * @param groups  the number of channel groups
	 * @param stride  the distance between consecutive windows of one signal
	 * @param phases  the number of interleaved signals
	 * @return the sums, shape
	 *         {@code (batch, outputChannels, ((length - kernel) / stride + 1) * phases)}
	 */
	private CollectionProducer groupedWeightedSum(CollectionProducer input, CollectionProducer weights,
												  int groups, int stride, int phases) {
		int batch = shape(input).length(0);
		int length = shape(input).length(2) / phases;
		int outputs = shape(weights).length(0) / groups;
		int inputs = shape(weights).length(1);
		int kernel = shape(weights).length(2);
		int outputLength = (length - kernel) / stride + 1;

		TraversalPolicy result = shape(batch, groups, outputs, 1, outputLength, phases);
		TraversalPolicy inputPositions = result
				.withRate(2, 1, outputs)
				.withRate(3, inputs, 1)
				.withRate(4, stride, 1);
		TraversalPolicy weightPositions = result
				.withRate(0, 1, batch)
				.withRate(3, inputs, 1)
				.withRate(4, kernel, outputLength)
				.withRate(5, 1, phases);

		return weightedSum("conv1dFilter", inputPositions, weightPositions, shape(1, 1, 1, inputs, kernel, 1),
				input.reshape(shape(batch, groups, 1, inputs, length, phases)),
				weights.reshape(shape(1, groups, outputs, inputs, kernel, 1)))
				.reshape(shape(batch, groups * outputs, outputLength * phases));
	}

	/**
	 * Creates a layer that filters an excitation signal with impulse responses that change from frame
	 * to frame, the synthesis step of subtractive synthesis: the layer's input is the impulse
	 * responses and the excitation is an operand. Every channel of the excitation is divided into
	 * frames of {@code taps} samples, and each frame is convolved with the {@code taps}-long impulse
	 * response of that channel and frame, {@code output[n] = sum_{i <= n} response[i] excitation[n - i]}
	 * for {@code n} from the start of the frame. A response's tail is not carried into the next frame.
	 *
	 * <p>This is a causal convolution of the excitation with one channel group per frame, whose
	 * kernels, the responses in reverse, are the layer's input rather than its weights.</p>
	 *
	 * <p>The excitation receives no gradient; the impulse responses do.</p>
	 *
	 * @param inputShape   the shape of the impulse responses, {@code (batch, channels * taps, frames)}
	 *                     with the taps of one channel consecutive
	 * @param excitation   the signal to filter, {@code (batch, channels, frames * taps)}
	 * @param requirements optional compute requirements
	 * @return the layer, whose output has the shape of the excitation
	 * @throws IllegalArgumentException if the excitation does not have one frame per impulse response
	 */
	default CellularLayer framewiseConvolution(TraversalPolicy inputShape, Producer<PackedCollection> excitation,
											   ComputeRequirement... requirements) {
		TraversalPolicy outputShape = shape(excitation).extentShape();
		if (inputShape.getDimensions() != 3 || outputShape.getDimensions() != 3
				|| inputShape.length(0) != outputShape.length(0)
				|| inputShape.length(1) % outputShape.length(1) != 0
				|| outputShape.length(2) != inputShape.length(1) / outputShape.length(1) * inputShape.length(2)) {
			throw new IllegalArgumentException("Impulse responses " + inputShape
					+ " do not match the frames of an excitation " + outputShape);
		}

		int channels = outputShape.length(1);
		int frames = inputShape.length(2);
		int taps = inputShape.length(1) / channels;
		int rows = outputShape.length(0) * channels * frames;

		return layer("framewiseConvolution", inputShape.traverseEach(), outputShape.traverseEach(), input -> {
			CollectionProducer responses = permute(
					c(input).reshape(shape(outputShape.length(0), channels, taps, frames)), 0, 1, 3, 2);
			CollectionProducer delayed = pad(shape(1, rows, 2 * taps - 1),
					c(excitation).reshape(shape(1, rows, taps)), 0, 0, taps - 1);
			return groupedWeightedSum(delayed, reverse(responses).reshape(shape(rows, 1, taps)), rows, 1, 1)
					.reshape(outputShape).traverseEach();
		}, List.of(), new OperationList(), requirements);
	}

	/**
	 * Creates a layer that mirrors the spectrum of every odd sub-band of a critically sampled filter
	 * bank, by negating every other sample of it. Decimation leaves the odd bands with their spectrum
	 * reversed, high frequencies first, and this puts every band the same way up; it is its own
	 * inverse. The samples negated are the even ones, starting with the first.
	 *
	 * @param shape        the input and output shape {@code (batch, bands, length)}
	 * @param requirements optional compute requirements
	 * @return the layer
	 * @throws IllegalArgumentException if the shape is not three-dimensional
	 */
	default CellularLayer subbandInversion(TraversalPolicy shape, ComputeRequirement... requirements) {
		if (shape.getDimensions() != 3) {
			throw new IllegalArgumentException("Sub-band inversion requires (batch, bands, length), not " + shape);
		}

		int length = shape.length(2);

		return layer("subbandInversion", shape, shape, input -> {
			CollectionProducer index = integers(0, shape.getTotalSize());
			CollectionProducer oddBand = floor(index.divide(length)).mod(c((double) shape.length(1))).mod(c(2.0));
			CollectionProducer evenSample = index.mod(c((double) length)).add(1.0).mod(c(2.0));
			return c(input).multiply(oddBand.multiply(evenSample).multiply(-2.0).add(1.0).reshape(shape));
		}, requirements);
	}

	/**
	 * Creates a 1D convolution block with dilation and channel groups: the computation of
	 * PyTorch's {@code Conv1d(in, out, kernel, stride, padding, dilation, groups)}.
	 *
	 * <p>Kernel tap {@code k} of output position {@code o} reads input position
	 * {@code o * stride + k * dilation - padding}, so a dilated kernel covers
	 * {@code (kernelSize - 1) * dilation + 1} samples. The channels are split into {@code groups}
	 * equal groups: output channel {@code oc} reads only the {@code inputChannels / groups} input
	 * channels of its group {@code oc / (outputChannels / groups)}, and the weight holds one
	 * {@code [inputChannels / groups, kernelSize]} filter per output channel. The output length is
	 * {@code (seqLength + 2 * padding - (kernelSize - 1) * dilation - 1) / stride + 1}.</p>
	 *
	 * <p>With a dilation and a group count of 1 this is exactly
	 * {@link #convolution1d(int, int, int, int, int, int, int, PackedCollection, PackedCollection,
	 * ComputeRequirement...)}, to which it delegates. Otherwise every output element is a weighted
	 * sum whose loop over the group's input channels is a native loop and whose kernel taps are
	 * unrolled ({@link LoopedWeightedSumComputation}), read through index expressions that carry
	 * the dilation and the group offset.</p>
	 *
	 * @param batchSize      batch size
	 * @param inputChannels  number of input channels, a multiple of {@code groups}
	 * @param outputChannels number of output channels, a multiple of {@code groups}
	 * @param seqLength      input sequence length
	 * @param kernelSize     number of kernel taps
	 * @param stride         stride of the convolution
	 * @param padding        zero-padding added to both sides of the input
	 * @param dilation       spacing between kernel taps
	 * @param groups         number of channel groups
	 * @param weights        weight tensor with shape {@code [outputChannels, inputChannels / groups, kernelSize]}
	 * @param bias           optional bias with shape {@code [outputChannels]}, may be null
	 * @param requirements   optional compute requirements
	 * @return block performing the dilated, grouped 1D convolution
	 */
	default Block convolution1d(int batchSize, int inputChannels, int outputChannels,
								int seqLength, int kernelSize, int stride, int padding,
								int dilation, int groups,
								PackedCollection weights, PackedCollection bias,
								ComputeRequirement... requirements) {
		if (dilation == 1 && groups == 1) {
			return convolution1d(batchSize, inputChannels, outputChannels, seqLength,
					kernelSize, stride, padding, weights, bias, requirements);
		}

		if (dilation < 1 || groups < 1 || inputChannels % groups != 0 || outputChannels % groups != 0) {
			throw new IllegalArgumentException("conv1d with " + inputChannels + " input and "
					+ outputChannels + " output channels cannot use dilation " + dilation
					+ " and " + groups + " groups");
		}

		int groupInputs = inputChannels / groups;
		int groupOutputs = outputChannels / groups;
		int paddedLength = seqLength + 2 * padding;
		int span = (kernelSize - 1) * dilation + 1;
		int outLength = (paddedLength - span) / stride + 1;

		TraversalPolicy inputShape = shape(batchSize, inputChannels, seqLength);
		TraversalPolicy outputShape = shape(batchSize, outputChannels, outLength);
		TraversalPolicy filterShape = shape(outputChannels, groupInputs, kernelSize);

		if (weights.getShape().getTotalSize() != filterShape.getTotalSize()) {
			throw new IllegalArgumentException("Weight shape mismatch: expected " +
					filterShape + " but got " + weights.getShape());
		}
		PackedCollection filters = weights.reshape(filterShape);

		Factor<PackedCollection> operator = input -> {
			CollectionProducer in = c(input);
			if (padding > 0) {
				in = pad(shape(batchSize, inputChannels, paddedLength), in, 0, 0, padding);
			}

			LoopedWeightedSumComputation.InputIndexer inputIndexer = (outputIdx, outerIdx, innerIdx) -> {
				Expression<?> b = outputIdx.divide(outputChannels * outLength);
				Expression<?> group = outputIdx.divide(outLength).imod(outputChannels).divide(groupOutputs);
				Expression<?> position = outputIdx.imod(outLength).multiply(stride);
				Expression<?> channel = group.multiply(groupInputs).add(outerIdx);
				return b.multiply(inputChannels).add(channel).multiply(paddedLength)
						.add(position).add(innerIdx.multiply(dilation));
			};

			LoopedWeightedSumComputation.WeightIndexer weightIndexer = (outputIdx, outerIdx, innerIdx) -> {
				Expression<?> oc = outputIdx.divide(outLength).imod(outputChannels);
				return oc.multiply(groupInputs).add(outerIdx).multiply(kernelSize).add(innerIdx);
			};

			CollectionProducer result = c(new LoopedWeightedSumComputation("conv1dDilated",
					outputShape.traverseEach(), groupInputs, kernelSize,
					shape(batchSize * inputChannels, paddedLength), filterShape,
					inputIndexer, weightIndexer, in, cp(filters)))
					.reshape(batchSize, outputChannels, outLength);

			if (bias != null) {
				result = result.add(cp(bias).repeat(batchSize).traverse(2).repeat(outLength));
			}

			return result.traverseEach();
		};

		return layer("conv1d", inputShape.traverseEach(), outputShape.traverseEach(),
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
	 * <p>Each input sample adds a copy of the kernel to the output, {@code stride} samples after the
	 * copy before it, so output sample {@code n} is reached by {@code ceil(kernelSize / stride)}
	 * input samples: the one at {@code (n + padding) / stride} and those just before it, through the
	 * kernel elements {@code (n + padding) % stride}, that plus {@code stride}, and so on. Only those
	 * terms are summed. The input is preceded by zeros for the samples before its start, and a kernel
	 * that is not a multiple of the stride is followed by zeros up to the next multiple.</p>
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

		int overlap = (kernelSize + stride - 1) / stride;
		int reach = overlap * stride;
		int lastSample = Math.max(seqLength - 1, (outLength - 1 + padding) / stride);
		int paddedLength = overlap + lastSample;
		TraversalPolicy paddedShape = shape(batchSize, inputChannels, paddedLength);
		TraversalPolicy reachShape = shape(inputChannels, outputChannels, reach);

		LoopedWeightedSumComputation.InputIndexer inputIndexer = (output, channel, tap) -> {
			Expression<?> entry = output.divide(outputChannels * outLength);
			Expression<?> sample = output.imod(outLength).add(padding).divide(stride);
			return entry.multiply(inputChannels).add(channel).multiply(paddedLength)
					.add(sample).add(tap.multiply(-1).add(overlap - 1));
		};

		LoopedWeightedSumComputation.WeightIndexer weightIndexer = (output, channel, tap) -> {
			Expression<?> outputChannel = output.divide(outLength).imod(outputChannels);
			Expression<?> phase = output.imod(outLength).add(padding).imod(stride);
			return channel.multiply(outputChannels).add(outputChannel).multiply(reach)
					.add(phase).add(tap.multiply(stride));
		};

		Factor<PackedCollection> operator = input -> {
			CollectionProducer in = c(input);

			if (paddedLength > seqLength) {
				in = pad(paddedShape, in.reshape(inputShape), 0, 0, overlap - 1);
			}

			CollectionProducer filter = cp(filters);
			if (reach > kernelSize) {
				filter = pad(reachShape, filter, 0, 0, 0);
			}

			CollectionProducer result = c(new LoopedWeightedSumComputation("convTranspose1dLooped",
					outputShape.traverseEach(), inputChannels, overlap,
					paddedShape, reachShape, inputIndexer, weightIndexer, in, filter))
					.reshape(outputShape);

			if (bias != null) {
				result = result.add(cp(bias).repeat(batchSize).traverse(2).repeat(outLength));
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
		PackedCollection result = new PackedCollection(resultShape);
		Process.optimized(weightNorm(result, weightG, weightV)).get().run();
		return result;
	}

	/**
	 * Returns the operation that writes the weights {@code g * v / ||v||} into a collection, for a
	 * caller that computes them as part of a larger operation, such as the
	 * {@link org.almostrealism.model.Block#setup() setup} of the block that uses them.
	 *
	 * @param destination the collection to write, whose leading dimension is the channel count
	 * @param weightG     magnitude parameter, one value per leading-dimension channel
	 * @param weightV     direction parameter of the size of {@code destination}
	 * @return the operation
	 * @see #weightNormWeights(PackedCollection, PackedCollection, TraversalPolicy)
	 */
	default Supplier<Runnable> weightNorm(PackedCollection destination,
										  PackedCollection weightG, PackedCollection weightV) {
		int channels = destination.getShape().length(0);
		int size = destination.getShape().getTotalSize() / channels;

		CollectionProducer v = cp(weightV.reshape(shape(channels, size)).traverse(1));
		CollectionProducer norm = sqrt(v.multiply(v).sum());
		return a(cp(destination.reshape(shape(channels, size)).traverse(1)),
				v.multiply(cp(weightG.reshape(shape(channels, 1)).traverse(1)).divide(norm.add(c(1e-12)))));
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
