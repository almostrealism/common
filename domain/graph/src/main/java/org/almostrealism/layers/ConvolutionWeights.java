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
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Owned;
import io.almostrealism.lifecycle.Setup;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.model.WeightGroup;
import org.almostrealism.model.WeightedBlock;

import java.util.function.Supplier;

/**
 * The parameters of one 1D convolution: its filters, shaped
 * {@code [outputChannels, inputChannels, kernelSize]}, and an optional per-output-channel bias.
 * The filters of a {@link #transposed transposed convolution} are shaped
 * {@code [inputChannels, outputChannels, kernelSize]} instead. Composite layers that apply many
 * convolutions (gated residual stacks, multi-receptive-field residual blocks) take their
 * parameters as instances of this type rather than as parallel arrays of weights and biases.
 *
 * <p>The filters are the effective weights the convolution applies. Parameters may be given
 * weight-normalised, as a magnitude and a direction, whether read from a {@link WeightGroup} or
 * {@link #weightNormalized supplied by a caller}; their filters are then created by this object,
 * which owns them and releases them when it is {@link #destroy() destroyed}, and are computed by
 * its {@link #setup()}, which the block or model that applies the convolution runs as part of its
 * own. A {@link WeightedBlock} that {@link WeightedBlock#own owns} the object does both. Biases,
 * and filters that were supplied or stored in their effective form, are borrowed and never
 * released here.</p>
 *
 * @see ResidualConvolutionFeatures
 */
public class ConvolutionWeights implements Setup, Destroyable, LayerFeatures {
	/**
	 * The filters, shaped {@code [outputChannels, inputChannels, kernelSize]}, or
	 * {@code [inputChannels, outputChannels, kernelSize]} for a transposed convolution.
	 */
	private final PackedCollection weight;

	/** The axis of {@link #weight} that counts the output channels: 0, or 1 for a transposed convolution. */
	private final int outputAxis;

	/** The bias, shaped {@code [outputChannels]}, or null. */
	private PackedCollection bias;

	/** The filters this object created from a weight-normalised form, or null if it created none. */
	@Owned
	private PackedCollection resolved;

	/** The operation that computes {@link #resolved} from its weight-normalised form, or null. */
	private Supplier<Runnable> normalization;

	/**
	 * Creates the parameters of one convolution from filters and a bias the caller owns.
	 *
	 * @param weight the filters, with three dimensions {@code [out, in, kernel]}
	 * @param bias   the bias, with one value per output channel, or null for none
	 * @throws IllegalArgumentException if the filters are not three-dimensional or the bias
	 *                                  does not hold one value per output channel
	 */
	public ConvolutionWeights(PackedCollection weight, PackedCollection bias) {
		this(weight, null, null, bias, 0);
	}

	/**
	 * Reads the parameters of the convolution named {@code prefix} in a weight group: the stored
	 * {@code prefix.weight}, or, for a weight-normalised convolution, filters computed by
	 * {@link #weightNorm} from its {@code prefix.weight_g} magnitude and {@code prefix.weight_v}
	 * direction, normalised over everything but the leading axis (the PyTorch default); and its
	 * {@code prefix.bias}, if any.
	 *
	 * <p>Computed filters belong to this object. They are zero-filled until its {@link #setup()}
	 * runs, and the group must still hold the magnitude and direction then.</p>
	 *
	 * @param weights the weight group, which keeps ownership of the weights it holds
	 * @param prefix  the convolution's name
	 * @throws IllegalArgumentException if neither form of the filters is present, or the shapes
	 *                                  do not describe a convolution
	 */
	public ConvolutionWeights(WeightGroup weights, String prefix) {
		this(weights, prefix, 0);
	}

	/**
	 * Reads the parameters of the convolution named {@code prefix} in a weight group, as
	 * {@link #ConvolutionWeights(WeightGroup, String)} does, for filters whose output channels are
	 * counted by {@code outputAxis}. Weight-normalised filters are normalised over everything but
	 * the leading axis whichever axis that is.
	 *
	 * @param weights    the weight group, which keeps ownership of the weights it holds
	 * @param prefix     the convolution's name
	 * @param outputAxis the axis of the filters that counts the output channels, 0 or 1
	 * @throws IllegalArgumentException if neither form of the filters is present, or the shapes
	 *                                  do not describe a convolution
	 */
	private ConvolutionWeights(WeightGroup weights, String prefix, int outputAxis) {
		this(weights.containsKey(prefix + ".weight") ? weights.require(prefix + ".weight") : null,
				weights.containsKey(prefix + ".weight") ? null : weights.require(prefix + ".weight_g"),
				weights.containsKey(prefix + ".weight") ? null : weights.require(prefix + ".weight_v"),
				weights.get(prefix + ".bias"), outputAxis);
	}

	/**
	 * Creates the parameters of one convolution from either form of its filters. This is the one
	 * place where the filters of a weight-normalised convolution are allocated.
	 *
	 * @param weight     the filters to borrow, or null to create them from the weight-normalised form
	 * @param magnitude  the magnitude of each channel of the leading axis, read only when
	 *                   {@code weight} is null
	 * @param direction  the direction, shaped as the filters, read only when {@code weight} is null
	 * @param bias       the bias, with one value per output channel, or null for none
	 * @param outputAxis the axis of the filters that counts the output channels, 0 or 1
	 * @throws IllegalArgumentException if the shapes do not describe a convolution
	 */
	private ConvolutionWeights(PackedCollection weight, PackedCollection magnitude,
							   PackedCollection direction, PackedCollection bias, int outputAxis) {
		this.outputAxis = outputAxis;
		this.resolved = weight == null ? new PackedCollection(direction.getShape()) : null;
		this.weight = weight == null ? resolved : weight;

		Destroyable.initialize(this, conv -> {
			if (conv.resolved != null) {
				conv.resolved.clear();
				conv.normalization = weightNorm(magnitude, direction, conv.resolved);
			}

			conv.bias = matchingBias(bias);
		});
	}

	/**
	 * Creates the parameters of a weight-normalised convolution from the magnitude and direction a
	 * caller holds. The filters belong to the returned object and are computed by its
	 * {@link #setup()}, when the magnitude and direction must still hold their values.
	 *
	 * @param magnitude  one value per channel of the leading axis of {@code direction}
	 * @param direction  the direction, shaped as the filters: {@code [out, in, kernel]}, or
	 *                   {@code [in, out, kernel]} for a transposed convolution
	 * @param bias       the bias, with one value per output channel, or null for none
	 * @param transposed whether the convolution is a transposed one
	 * @return the parameters, which own the filters
	 * @throws IllegalArgumentException if the shapes do not describe a convolution
	 */
	public static ConvolutionWeights weightNormalized(PackedCollection magnitude, PackedCollection direction,
													  PackedCollection bias, boolean transposed) {
		return new ConvolutionWeights(null, magnitude, direction, bias, transposed ? 1 : 0);
	}

	/**
	 * Reads the parameters of the transposed convolution named {@code prefix} in a weight group,
	 * as {@link #ConvolutionWeights(WeightGroup, String)} does for a convolution: its filters are
	 * {@code [inputChannels, outputChannels, kernelSize]}, weight-normalised per input channel when
	 * stored as a magnitude and a direction, and its bias holds one value per output channel.
	 *
	 * @param weights the weight group, which keeps ownership of the weights it holds
	 * @param prefix  the transposed convolution's name
	 * @return its parameters, which own any filters they computed
	 * @throws IllegalArgumentException if neither form of the filters is present, or the shapes
	 *                                  do not describe a transposed convolution
	 */
	public static ConvolutionWeights transposed(WeightGroup weights, String prefix) {
		return new ConvolutionWeights(weights, prefix, 1);
	}

	/**
	 * Returns the operation that computes the filters this object created from their
	 * weight-normalised form, reading the magnitude and direction when it runs; for filters that
	 * were stored or supplied as they are, it does nothing.
	 *
	 * @return the operation
	 */
	@Override
	public Supplier<Runnable> setup() {
		return normalization == null ? new OperationList() : normalization;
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

	/** Returns the number of output channels. */
	public int getOutputChannels() { return weight.getShape().length(outputAxis); }

	/** Returns the number of input channels. */
	public int getInputChannels() { return weight.getShape().length(1 - outputAxis); }

	/** Returns the kernel size. */
	public int getKernelSize() { return weight.getShape().length(2); }
}
