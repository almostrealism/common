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
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;

/**
 * Residual stacks of dilated 1D convolutions over {@code [batch, channels, length]} signals:
 * the two forms that waveform and latent-sequence models are built from.
 *
 * <ul>
 *   <li>{@link #gatedResidualStack} — a non-causal stack of dilated convolutions with a gated
 *       tanh activation, residual and skip connections and optional conditioning, whose output
 *       is the sum of the layers' skip contributions. This is the conditioning network of
 *       flow-based and variational audio models (their posterior encoders and coupling layers)
 *       and the body of WaveNet-style generators.</li>
 *   <li>{@link #dilatedResidualBlock} — a chain of leaky-rectified dilated convolutions, each
 *       added back to its input, which the upsampling stages of neural vocoders run at several
 *       kernel sizes and average (a multi-receptive-field fusion).</li>
 * </ul>
 *
 * <p>Both build a computation from {@link #convolution1d(Producer, PackedCollection,
 * PackedCollection, int, int, int)}, whose convolutions are each their own kernel, so a stack of
 * any depth is a sequence of convolution kernels joined by element-wise expressions rather than
 * one expression that recomputes earlier layers. Every convolution preserves the length of the
 * signal ({@code padding = dilation * (kernelSize - 1) / 2} with an odd kernel).</p>
 *
 * @see ConvolutionWeights
 */
public interface ResidualConvolutionFeatures extends ConvolutionLayerFeatures {

	/**
	 * The padding that preserves the length of a stride-one convolution with an odd kernel:
	 * {@code dilation * (kernelSize - 1) / 2}.
	 *
	 * @param kernelSize the kernel size, which must be odd
	 * @param dilation   the spacing between kernel taps
	 * @return the padding added to each end
	 * @throws IllegalArgumentException if the kernel size is even
	 */
	default int lengthPreservingPadding(int kernelSize, int dilation) {
		if (kernelSize % 2 == 0) {
			throw new IllegalArgumentException("A length-preserving convolution needs an odd kernel, not " + kernelSize);
		}

		return dilation * (kernelSize - 1) / 2;
	}

	/**
	 * A length-preserving stride-one convolution with the given dilation.
	 *
	 * @param input    the signal, {@code [batch, channels, length]}
	 * @param conv     the convolution's parameters
	 * @param dilation the spacing between kernel taps
	 * @return the convolved signal, {@code [batch, outputChannels, length]}
	 * @throws IllegalArgumentException if the parameters are those of a transposed convolution,
	 *                                  whose filters count the input channels on their leading axis
	 */
	default CollectionProducer sameConvolution1d(Producer<PackedCollection> input, ConvolutionWeights conv, int dilation) {
		if (conv.isTransposed()) {
			throw new IllegalArgumentException("Filters of a transposed convolution, "
					+ conv.getWeight().getShape() + ", cannot be applied as a convolution");
		}

		return convolution1d(input, conv.getWeight(), conv.getBias(), 1,
				lengthPreservingPadding(conv.getKernelSize(), dilation), dilation);
	}

	/**
	 * A gated residual stack of dilated convolutions. With {@code H} the hidden channel count of
	 * {@code input} and {@code n} the number of layers, layer {@code i} computes
	 * <pre>
	 *   a    = conv_i(x)                       dilation rate^i, 2H output channels
	 *   a    = a + cond_i                      when conditioning is given
	 *   g    = tanh(a[:H]) * sigmoid(a[H:])
	 *   r    = resSkip_i(g)                    pointwise, 2H outputs (H for the last layer)
	 *   x    = x + r[:H],  out = out + r[H:]   (the last layer adds all of r to out)
	 * </pre>
	 * and the stack returns {@code out}. {@code cond_i} is slice {@code [2Hi, 2H(i+1))} of a
	 * pointwise convolution of the conditioning signal, which has either the input's length or
	 * length one (a global vector broadcast over time).
	 *
	 * @param input        the signal, {@code [batch, H, length]}
	 * @param conditioning the conditioning signal {@code [batch, conditionChannels, length or 1]},
	 *                     or null for an unconditioned stack
	 * @param layers       the dilated convolution of each layer, {@code H -> 2H}
	 * @param resSkip      the pointwise convolution of each layer, {@code H -> 2H} ({@code H -> H}
	 *                     for the last)
	 * @param condition    the pointwise conditioning projection,
	 *                     {@code conditionChannels -> 2Hn}; ignored when {@code conditioning} is null
	 * @param dilationRate the base of the per-layer dilation
	 * @return the summed skip output, {@code [batch, H, length]}
	 * @throws IllegalArgumentException if the parameters do not describe such a stack
	 */
	default CollectionProducer gatedResidualStack(Producer<PackedCollection> input,
												  Producer<PackedCollection> conditioning,
												  ConvolutionWeights[] layers,
												  ConvolutionWeights[] resSkip,
												  ConvolutionWeights condition,
												  int dilationRate) {
		TraversalPolicy shape = shape(input);
		int batch = shape.length(0);
		int hidden = shape.length(1);
		int length = shape.length(2);
		int n = layers.length;
		if (resSkip.length != n || n == 0) {
			throw new IllegalArgumentException("A gated residual stack needs one residual/skip convolution per layer");
		}

		CollectionProducer cond = null;
		int condLength = 0;
		if (conditioning != null) {
			cond = sameConvolution1d(conditioning, condition, 1);
			condLength = shape(cond).length(2);
			if (shape(cond).length(1) != 2 * hidden * n || (condLength != 1 && condLength != length)) {
				throw new IllegalArgumentException("Conditioning projection " + shape(cond)
						+ " does not supply 2 * " + hidden + " channels for " + n + " layers over " + length);
			}
		}

		TraversalPolicy half = shape(batch, hidden, length);
		CollectionProducer x = c(input);
		CollectionProducer out = null;
		int dilation = 1;

		for (int i = 0; i < n; i++) {
			CollectionProducer a = sameConvolution1d(x, layers[i], dilation);
			if (cond != null) {
				CollectionProducer slice = cond.subset(shape(batch, 2 * hidden, condLength), 0, 2 * hidden * i, 0);
				a = a.add(condLength == 1 ? slice.reshape(batch, 2 * hidden).traverse(2).repeat(length) : slice);
			}

			CollectionProducer r = sameConvolution1d(gatedTanh(a, 1), resSkip[i], 1);
			CollectionProducer skip;
			if (i < n - 1) {
				x = x.add(r.subset(half, 0, 0, 0));
				skip = r.subset(half, 0, hidden, 0);
			} else {
				skip = r;
			}

			out = out == null ? skip : out.add(skip);
			dilation *= dilationRate;
		}

		return out;
	}

	/**
	 * A residual block of leaky-rectified dilated convolutions. For each dilation {@code d_j}:
	 * <pre>
	 *   t = dilated_j(leakyRelu(x))                     dilation d_j
	 *   t = pointwise_j(leakyRelu(t))                   dilation 1, when second convolutions are given
	 *   x = x + t
	 * </pre>
	 * Every convolution maps the channel count to itself and preserves the length.
	 *
	 * @param input     the signal, {@code [batch, channels, length]}
	 * @param dilated   the first convolution of each step, with dilation {@code dilations[j]}
	 * @param second    the second convolution of each step (dilation one), or null for blocks
	 *                  whose steps have a single convolution
	 * @param dilations the dilation of each step
	 * @param slope     the negative slope of the leaky rectifier
	 * @return the block output, {@code [batch, channels, length]}
	 * @throws IllegalArgumentException if the arrays do not have one entry per step
	 */
	default CollectionProducer dilatedResidualBlock(Producer<PackedCollection> input,
													ConvolutionWeights[] dilated,
													ConvolutionWeights[] second,
													int[] dilations, double slope) {
		if (dilated.length != dilations.length || (second != null && second.length != dilations.length)) {
			throw new IllegalArgumentException("A dilated residual block needs one convolution per dilation");
		}

		CollectionProducer x = c(input);
		for (int j = 0; j < dilations.length; j++) {
			CollectionProducer t = sameConvolution1d(leakyRelu(x, slope), dilated[j], dilations[j]);
			if (second != null) {
				t = sameConvolution1d(leakyRelu(t, slope), second[j], 1);
			}

			x = x.add(t);
		}

		return x;
	}
}
