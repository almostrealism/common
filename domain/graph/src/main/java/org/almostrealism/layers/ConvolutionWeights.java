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
import org.almostrealism.model.SequentialBlock;
import org.almostrealism.model.WeightGroup;

import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The parameters of one 1D convolution: its filters, shaped
 * {@code [outputChannels, inputChannels, kernelSize]}, and an optional per-output-channel bias.
 * Composite layers that apply many convolutions (gated residual stacks, multi-receptive-field
 * residual blocks) take their parameters as instances of this type rather than as parallel
 * arrays of weights and biases.
 *
 * <p>The filters are the effective weights the convolution applies. Parameters read from a
 * {@link WeightGroup} may be stored weight-normalised, as a magnitude and a direction; their
 * filters are then {@link SequentialBlock#state(TraversalPolicy, Function) state} of the block or
 * model that applies the convolution, whose setup computes them and which releases them. This
 * object owns nothing: every collection it refers to belongs to that block, to the group or to
 * the caller.</p>
 *
 * @see ResidualConvolutionFeatures
 */
public class ConvolutionWeights implements LayerFeatures {
	/** The filters, shaped {@code [outputChannels, inputChannels, kernelSize]}. */
	private final PackedCollection weight;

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
	 * <p>Computed filters are allocated through {@code state}. They are zero-filled until the setup
	 * of the block or model that allocated them runs, and the group must still hold the magnitude
	 * and direction then.</p>
	 *
	 * @param weights the weight group, which keeps ownership of the weights it holds
	 * @param prefix  the convolution's name
	 * @param state   allocates initialized state of the block or model that applies the convolution,
	 *                such as {@link SequentialBlock#state(TraversalPolicy, Function)}
	 * @throws IllegalArgumentException if neither form of the filters is present, or the shapes
	 *                                  do not describe a convolution
	 */
	public ConvolutionWeights(WeightGroup weights, String prefix,
							  BiFunction<TraversalPolicy, Function<PackedCollection, Supplier<Runnable>>,
									  PackedCollection> state) {
		if (weights.containsKey(prefix + ".weight")) {
			this.weight = weights.require(prefix + ".weight");
		} else {
			PackedCollection magnitude = weights.require(prefix + ".weight_g");
			PackedCollection direction = weights.require(prefix + ".weight_v");
			this.weight = state.apply(direction.getShape(),
					filters -> weightNorm(magnitude, direction, filters));
		}

		this.bias = matchingBias(weights.get(prefix + ".bias"));
	}

	/**
	 * Checks this convolution's filters and returns a bias shaped to its output channels.
	 *
	 * @param candidate the bias, or null
	 * @return a {@code [outputChannels]} view of it, or null
	 * @throws IllegalArgumentException if the filters are not {@code [out, in, kernel]}, or the
	 *                                  bias does not hold one value per output channel
	 */
	private PackedCollection matchingBias(PackedCollection candidate) {
		TraversalPolicy shape = weight.getShape();
		if (shape.getDimensions() != 3) {
			throw new IllegalArgumentException("Convolution filters must be [out, in, kernel], not " + shape);
		}

		if (candidate == null) return null;

		int channels = getOutputChannels();
		if (candidate.getShape().getTotalSize() != channels) {
			throw new IllegalArgumentException("A bias of " + candidate.getShape()
					+ " does not match " + channels + " output channels");
		}

		return candidate.reshape(channels);
	}

	/** Returns the filters, shaped {@code [outputChannels, inputChannels, kernelSize]}. */
	public PackedCollection getWeight() { return weight; }

	/** Returns the bias, shaped {@code [outputChannels]}, or null. */
	public PackedCollection getBias() { return bias; }

	/** Returns the number of output channels. */
	public int getOutputChannels() { return weight.getShape().length(0); }

	/** Returns the number of input channels. */
	public int getInputChannels() { return weight.getShape().length(1); }

	/** Returns the kernel size. */
	public int getKernelSize() { return weight.getShape().length(2); }
}
