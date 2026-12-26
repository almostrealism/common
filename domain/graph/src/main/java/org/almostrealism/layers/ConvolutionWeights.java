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

import java.util.function.Supplier;

/**
 * The parameters of one 1D convolution: its filters, shaped
 * {@code [outputChannels, inputChannels, kernelSize]}, and an optional per-output-channel bias.
 * Composite layers that apply many convolutions (gated residual stacks, multi-receptive-field
 * residual blocks) take their parameters as instances of this type rather than as parallel
 * arrays of weights and biases.
 *
 * <p>The filters are the effective weights the convolution applies. Parameters read from a
 * {@link WeightGroup} with {@link #ConvolutionWeights(WeightGroup, String)} may be stored
 * weight-normalised, as a magnitude and a direction; their filters are then computed by the
 * {@link #setup()} of this object, which owns them and releases them when it is
 * {@link #destroy() destroyed}. They are zero-filled until that setup has run, so whatever applies
 * the convolution includes it in its own setup. Filters and biases supplied by a caller, and those
 * read from a group as stored, are borrowed, need no setup and are never released here.</p>
 *
 * @see ResidualConvolutionFeatures
 */
public class ConvolutionWeights implements Setup, Destroyable, LayerFeatures {
	/** The filters, shaped {@code [outputChannels, inputChannels, kernelSize]}. */
	private final PackedCollection weight;

	/** The bias, shaped {@code [outputChannels]}, or null. */
	private final PackedCollection bias;

	/** The magnitude the filters are computed from, or null for filters used as stored. */
	private PackedCollection magnitude;

	/** The direction the filters are computed from, or null for filters used as stored. */
	private PackedCollection direction;

	/** The filters this object computes from a weight-normalised form, or null if it computes none. */
	@Owned
	private PackedCollection resolved;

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
	 * {@code prefix.weight}, or, for a weight-normalised convolution, the filters {@link #setup()}
	 * computes from its {@code prefix.weight_g} magnitude and {@code prefix.weight_v} direction,
	 * normalised over everything but the leading axis (the PyTorch default); and its
	 * {@code prefix.bias}, if any.
	 *
	 * @param weights the weight group, which keeps ownership of the weights it holds
	 * @param prefix  the convolution's name
	 * @throws IllegalArgumentException if neither form of the filters is present, or the shapes
	 *                                  do not describe a convolution
	 */
	public ConvolutionWeights(WeightGroup weights, String prefix) {
		if (weights.containsKey(prefix + ".weight")) {
			this.weight = weights.require(prefix + ".weight");
		} else {
			this.magnitude = weights.require(prefix + ".weight_g");
			this.direction = weights.require(prefix + ".weight_v");
			this.resolved = new PackedCollection(direction.getShape());
			this.weight = resolved;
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

	/**
	 * Returns the operation that computes the filters of a weight-normalised convolution by
	 * {@link #weightNorm}, or an empty one for filters used as stored. It reads the magnitude and
	 * direction from the weight group, which must still hold them when it runs.
	 *
	 * @return the operation to run before the convolution is applied
	 */
	@Override
	public Supplier<Runnable> setup() {
		return resolved == null ? new OperationList() : weightNorm(magnitude, direction, resolved);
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
