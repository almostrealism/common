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
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.model.WeightGroup;
import org.almostrealism.model.WeightedBlock;

/**
 * The parameters of one 1D convolution: its filters, shaped
 * {@code [outputChannels, inputChannels, kernelSize]}, and an optional per-output-channel bias.
 * The filters of a {@link #transposed transposed convolution} are shaped
 * {@code [inputChannels, outputChannels, kernelSize]} instead. Composite layers that apply many
 * convolutions (gated residual stacks, multi-receptive-field residual blocks) take their
 * parameters as instances of this type rather than as parallel arrays of weights and biases.
 *
 * <p>The filters are the effective weights the convolution applies. Both they and the bias are
 * borrowed, so this object has nothing to release. A {@link WeightGroup} may store a convolution
 * weight-normalised, as a magnitude and a direction; its filters are then a
 * {@link WeightedBlock#weight weight} of the block whose layers apply the convolution, which computes
 * them during its setup and releases them.</p>
 *
 * @see ResidualConvolutionFeatures
 */
public class ConvolutionWeights implements LayerFeatures {
	/**
	 * The filters, shaped {@code [outputChannels, inputChannels, kernelSize]}, or
	 * {@code [inputChannels, outputChannels, kernelSize]} for a transposed convolution.
	 */
	private final PackedCollection weight;

	/** The axis of {@link #weight} that counts the output channels: 0, or 1 for a transposed convolution. */
	private final int outputAxis;

	/** The bias, shaped {@code [outputChannels]}, or null. */
	private final PackedCollection bias;

	/**
	 * Creates the parameters of one convolution from filters and a bias the caller owns.
	 *
	 * @param weight the filters, with three dimensions {@code [out, in, kernel]}
	 * @param bias   the bias, with one value per output channel, or null for none
	 * @throws IllegalArgumentException if the filters are not three-dimensional or the bias
	 *                                  does not hold one value per output channel
	 */
	public ConvolutionWeights(PackedCollection weight, PackedCollection bias) {
		this.outputAxis = 0;
		this.weight = weight;
		this.bias = matchingBias(bias);
	}

	/**
	 * Reads the parameters of the convolution named {@code prefix} in a weight group: the stored
	 * {@code prefix.weight}, or, for a weight-normalised convolution, filters computed by
	 * {@link #weightNorm} from its {@code prefix.weight_g} magnitude and {@code prefix.weight_v}
	 * direction, normalised over everything but the leading axis (the PyTorch default); and its
	 * {@code prefix.bias}, if any.
	 *
	 * <p>Computed filters are a {@link WeightedBlock#weight weight} of {@code block}: they are zero
	 * until its setup runs, when the group must still hold the magnitude and direction, and they are
	 * released with it, also when this constructor fails after creating them.</p>
	 *
	 * @param block   the block whose layers apply the convolution
	 * @param weights the weight group, which keeps ownership of the weights it holds
	 * @param prefix  the convolution's name
	 * @throws IllegalArgumentException if neither form of the filters is present, or the shapes
	 *                                  do not describe a convolution
	 */
	public ConvolutionWeights(WeightedBlock block, WeightGroup weights, String prefix) {
		this(block, weights, prefix, 0);
	}

	/**
	 * Reads the parameters of the convolution named {@code prefix} in a weight group, as
	 * {@link #ConvolutionWeights(WeightedBlock, WeightGroup, String)} does, for filters whose output
	 * channels are counted by {@code outputAxis}. Weight-normalised filters are normalised over
	 * everything but the leading axis whichever axis that is.
	 *
	 * @param block      the block whose layers apply the convolution
	 * @param weights    the weight group, which keeps ownership of the weights it holds
	 * @param prefix     the convolution's name
	 * @param outputAxis the axis of the filters that counts the output channels, 0 or 1
	 * @throws IllegalArgumentException if neither form of the filters is present, or the shapes
	 *                                  do not describe a convolution
	 */
	private ConvolutionWeights(WeightedBlock block, WeightGroup weights, String prefix, int outputAxis) {
		this.outputAxis = outputAxis;

		if (weights.containsKey(prefix + ".weight")) {
			this.weight = weights.require(prefix + ".weight");
		} else {
			PackedCollection magnitude = weights.require(prefix + ".weight_g");
			PackedCollection direction = weights.require(prefix + ".weight_v");
			this.weight = block.weight(direction.getShape(),
					filters -> weightNorm(magnitude, direction, filters));
		}

		this.bias = matchingBias(weights.get(prefix + ".bias"));
	}

	/**
	 * Reads the parameters of the transposed convolution named {@code prefix} in a weight group, as
	 * {@link #ConvolutionWeights(WeightedBlock, WeightGroup, String)} does for a convolution: its
	 * filters are {@code [inputChannels, outputChannels, kernelSize]}, weight-normalised per input
	 * channel when stored as a magnitude and a direction, and its bias holds one value per output
	 * channel.
	 *
	 * @param block   the block whose layers apply the transposed convolution
	 * @param weights the weight group, which keeps ownership of the weights it holds
	 * @param prefix  the transposed convolution's name
	 * @return its parameters
	 * @throws IllegalArgumentException if neither form of the filters is present, or the shapes
	 *                                  do not describe a transposed convolution
	 */
	public static ConvolutionWeights transposed(WeightedBlock block, WeightGroup weights, String prefix) {
		return new ConvolutionWeights(block, weights, prefix, 1);
	}

	/**
	 * Checks this convolution's filters and returns a bias shaped to its output channels.
	 *
	 * @param candidate the bias, or null
	 * @return a {@code [outputChannels]} view of it, or null
	 * @throws IllegalArgumentException if the filters are not three-dimensional, or the bias does
	 *                                  not hold one value per output channel
	 */
	private PackedCollection matchingBias(PackedCollection candidate) {
		TraversalPolicy shape = weight.getShape();
		if (shape.getDimensions() != 3) {
			throw new IllegalArgumentException("Convolution filters must be three-dimensional, not " + shape);
		}

		if (candidate == null) return null;

		int channels = getOutputChannels();
		if (candidate.getShape().getTotalSize() != channels) {
			throw new IllegalArgumentException("A bias of " + candidate.getShape()
					+ " does not match " + channels + " output channels");
		}

		return candidate.reshape(channels);
	}

	/**
	 * Returns the filters, shaped {@code [outputChannels, inputChannels, kernelSize]}, or
	 * {@code [inputChannels, outputChannels, kernelSize]} for a {@link #transposed} convolution.
	 */
	public PackedCollection getWeight() { return weight; }

	/** Returns the bias, shaped {@code [outputChannels]}, or null. */
	public PackedCollection getBias() { return bias; }

	/**
	 * Returns whether these are the parameters of a {@link #transposed} convolution, whose filters
	 * count the input channels on their leading axis.
	 */
	public boolean isTransposed() { return outputAxis == 1; }

	/** Returns the number of output channels. */
	public int getOutputChannels() { return weight.getShape().length(outputAxis); }

	/** Returns the number of input channels. */
	public int getInputChannels() { return weight.getShape().length(1 - outputAxis); }

	/** Returns the kernel size. */
	public int getKernelSize() { return weight.getShape().length(2); }
}
