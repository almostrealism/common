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
import io.almostrealism.relation.Factor;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.geometry.GeometryFeatures;
import org.almostrealism.hardware.OperationList;

import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Factory interface for creating activation function layers.
 *
 * <p>This interface provides methods for constructing common activation functions
 * used in neural networks, including ReLU, SiLU, GELU, Softmax, and Snake activations.</p>
 *
 * <p>Classes implementing this interface must provide an implementation of
 * {@link #layer(String, TraversalPolicy, TraversalPolicy, Factor, ComputeRequirement...)}
 * to create the actual layer instances.</p>
 *
 * <p>Like all {@code Features} interfaces, this is a mixin: a type that needs these
 * operations should <em>implement</em> this interface (the methods are stateless
 * {@code default} methods) rather than accept or hold a {@code Features} instance —
 * passing one around as an object defeats the purpose of the pattern.</p>
 *
 * @see LayerFeatures
 */
public interface ActivationFeatures extends GeometryFeatures {

	/**
	 * When {@code true} (default), softmax uses {@code subtractIgnoreZero} and {@code expIgnoreZero}
	 * to skip zero-padding tokens in the attention computation.
	 */
	boolean enableIgnoreZero = true;

	/**
	 * When {@code true} (default), the multi-dimensional softmax subtracts the per-row maximum
	 * before exponentiating to improve numerical stability.
	 */
	boolean enableLogStability = true;

	/**
	 * Creates a layer with the specified properties.
	 * This method must be implemented by classes that provide layer creation functionality.
	 *
	 * @param name         a human-readable label for the layer
	 * @param inputShape   the shape of data entering the forward cell
	 * @param outputShape  the shape produced by the forward cell
	 * @param operator     the differentiable forward operator
	 * @param requirements optional compute requirements
	 * @return the constructed {@link CellularLayer}
	 */
	CellularLayer layer(String name, TraversalPolicy inputShape, TraversalPolicy outputShape,
						Factor<PackedCollection> operator, ComputeRequirement... requirements);

	/**
	 * Creates a cellular layer with learnable weights, that owns the collections which were
	 * allocated for it, and an explicit setup operation.
	 *
	 * <p>Declared abstractly so that the activations below, and the convolutions and normalizations
	 * of the interfaces that extend this one, can give a layer what they allocate for it and compute
	 * the values during its setup. The default implementation lives on {@link LayerFeatures}.</p>
	 *
	 * @param name         a human-readable label for the layer
	 * @param inputShape   the expected input shape
	 * @param outputShape  the shape produced by the operator
	 * @param operator     the differentiable forward operator
	 * @param weights      the learnable parameter collections
	 * @param owned        the weights, or other state only this layer uses, that it releases when
	 *                     it is destroyed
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
	 * Creates a Softmax activation layer factory.
	 * Softmax normalizes the input into a probability distribution where all values
	 * sum to 1 and each value is between 0 and 1.
	 *
	 * <p>The output shape will match the input shape.</p>
	 */
	default Function<TraversalPolicy, CellularLayer> softmax() {
		return shape -> softmax(shape);
	}

	/**
	 * Creates a flat softmax layer for a 1-D input of the given size.
	 *
	 * @param size the number of elements in the input/output vector
	 * @return the softmax {@link CellularLayer}
	 */
	default CellularLayer softmax(int size) {
		return softmax(shape(size));
	}

	/**
	 * Creates a flat softmax layer for the given shape.
	 *
	 * <p>The softmax normalizes over the <em>whole</em> tensor: every element of the output
	 * is non-negative and all of them together sum to 1, regardless of the rank of
	 * {@code shape}. For per-row normalization use
	 * {@link #softmax(TraversalPolicy, boolean, ComputeRequirement...)} or
	 * {@link #logSoftmax(Producer)}.</p>
	 *
	 * @param shape the input/output shape
	 * @return the softmax {@link CellularLayer}
	 */
	default CellularLayer softmax(TraversalPolicy shape) {
		TraversalPolicy flat = shape(1, shape.getTotalSize());
		return layer("softmax", shape, shape,
				input -> logSoftmax(c(input).reshape(flat)).exp().reshape(shape));
	}

	/**
	 * Returns a factory that creates a softmax layer for any given input shape,
	 * with optional max-subtraction for numerical stability.
	 *
	 * @param subtractMax  when {@code true}, subtracts the per-row max before exponentiation
	 * @param requirements optional compute requirements forwarded to the layer
	 * @return a function from shape to a configured softmax {@link CellularLayer}
	 */
	default Function<TraversalPolicy, CellularLayer> softmax(boolean subtractMax, ComputeRequirement... requirements) {
		return shape -> softmax(shape, subtractMax, requirements);
	}

	/**
	 * Creates a 2-D softmax layer with an optional max-subtraction step for stability.
	 *
	 * @param shape        the input/output shape; must have at least 2 dimensions
	 * @param subtractMax  when {@code true}, subtracts the per-row max before exponentiation
	 * @param requirements optional compute requirements
	 * @return the softmax {@link CellularLayer}
	 * @throws IllegalArgumentException if {@code shape} has fewer than 2 dimensions
	 */
	default CellularLayer softmax(TraversalPolicy shape, boolean subtractMax, ComputeRequirement... requirements) {
		if (shape.getDimensions() < 2) {
			throw new IllegalArgumentException();
		}

		int axis = shape.getDimensions() - 1;
		int seqLen = shape.length(axis);
		double eps = 1e-5;

		if (enableLogStability) {
			return layer("softmax2d", shape, shape,
					input -> logSoftmax(input).exp(), requirements);
		} else {
			return layer("softmax2d", shape, shape, input -> {
				CollectionProducer o = traverse(axis, input);

				if (subtractMax) {
					if (enableIgnoreZero) {
						o = o.max();
						o = o.expand(seqLen);
						o = traverse(axis + 1, input).subtractIgnoreZero(o);
					} else {
						o = o.max().add(eps);
						o = o.expand(seqLen);
						o = traverse(axis + 1, input).subtract(o);
					}
				}

				o = o.expIgnoreZero().traverse(axis);

				if (subtractMax && enableIgnoreZero) {
					o = o.divide(o.sum().expand(seqLen));
				} else {
					o = o.divide(o.sum().add(eps).expand(seqLen));
				}

				return o;
			}, requirements);
		}
	}

	/**
	 * Creates a log-softmax layer factory that accepts any input shape.
	 *
	 * @param requirements optional compute requirements
	 * @return a function that creates a log-softmax layer for a given shape
	 */
	default Function<TraversalPolicy, CellularLayer> logSoftmax(ComputeRequirement... requirements) {
		return shape -> logSoftmax(shape, requirements);
	}

	/**
	 * Creates a log-softmax layer factory that validates the last dimension matches {@code size}.
	 *
	 * @param size         the expected size of the last dimension
	 * @param requirements optional compute requirements
	 * @return a function that creates a log-softmax layer for a shape whose last dimension is {@code size}
	 * @throws IllegalArgumentException if the shape's last dimension does not equal {@code size}
	 */
	default Function<TraversalPolicy, CellularLayer> logSoftmax(int size, ComputeRequirement... requirements) {
		return shape -> {
			shape = padDimensions(shape, 2);
			if (shape.length(1) != size) {
				throw new IllegalArgumentException();
			}

			return logSoftmax(shape, requirements);
		};
	}

	/**
	 * Creates a log-softmax layer for the given shape.
	 *
	 * <p>The shape is padded to at least 2 dimensions; each slice along axis 0 is
	 * normalized independently, using the numerically stable form computed by
	 * {@link #logSoftmax(Producer)}.</p>
	 *
	 * @param shape        the input/output shape
	 * @param requirements optional compute requirements
	 * @return the log-softmax {@link CellularLayer}
	 */
	default CellularLayer logSoftmax(TraversalPolicy shape, ComputeRequirement... requirements) {
		TraversalPolicy layerShape = padDimensions(shape, 2).traverse(1);
		TraversalPolicy rows = layerShape.flatten(true);

		return layer("logSoftmax", layerShape, layerShape, input ->
						logSoftmax(c(input).reshape(rows)).reshape(layerShape),
				requirements);
	}

	/**
	 * Computes the log-softmax of {@code input} over its last axis, independently for every
	 * position of the leading axes, in the numerically stable log-sum-exp form
	 * {@code (x - m) - log(sum(exp(x - m)))} where {@code m} is the maximum of each row.
	 *
	 * <p>Subtracting the row maximum keeps every exponent at or below zero, so a single
	 * large logit cannot overflow {@code exp} and a row of large negative logits cannot
	 * underflow it to a zero sum. The subtracted maximum does not change the result, or its
	 * gradient: the derivative through it is exactly zero, because the result is invariant
	 * to any shift of a row. It is therefore held constant for differentiation
	 * ({@link #stopGradient(Producer)}), so a backward pass neither selects the maximum nor
	 * builds the terms through it that would cancel. The softmax is the {@code exp()} of this
	 * producer.</p>
	 *
	 * @param input the logits; must have at least 2 dimensions
	 * @return the log-softmax of each row of {@code input}, with the shape of {@code input}
	 * @throws IllegalArgumentException if {@code input} has fewer than 2 dimensions
	 */
	default CollectionProducer logSoftmax(Producer<PackedCollection> input) {
		TraversalPolicy shape = shape(input);
		if (shape.getDimensions() < 2) {
			throw new IllegalArgumentException("logSoftmax requires at least 2 dimensions, got " + shape);
		}

		int axis = shape.getDimensions() - 1;
		int size = shape.length(axis);

		CollectionProducer max = stopGradient(traverse(axis, input).max());
		CollectionProducer stable = traverse(axis + 1, input).subtract(max.expand(size));
		CollectionProducer logSum = stable.exp().traverse(axis).sum().log().expand(size);
		return stable.subtract(logSum);
	}

	/**
	 * Creates a ReLU (Rectified Linear Unit) activation layer factory.
	 * ReLU returns max(0, x) for each element.
	 *
	 * @param requirements Optional compute requirements
	 * @return Function that creates a ReLU activation layer for any input shape
	 */
	default Function<TraversalPolicy, CellularLayer> relu(ComputeRequirement... requirements) {
		return shape -> relu(shape, requirements);
	}

	/**
	 * Creates a ReLU layer for the given shape.
	 *
	 * @param shape        the input/output shape
	 * @param requirements optional compute requirements
	 * @return the ReLU {@link CellularLayer}
	 */
	default CellularLayer relu(TraversalPolicy shape, ComputeRequirement... requirements) {
		return layer("relu", shape, shape, input -> rectify(input), requirements);
	}

	/**
	 * Creates a leaky ReLU activation layer factory: {@code x} for non-negative inputs and
	 * {@code slope * x} for negative ones.
	 *
	 * @param slope        the gradient applied to negative inputs, in {@code [0, 1]}
	 * @param requirements optional compute requirements
	 * @return function that creates a leaky ReLU layer for any input shape
	 */
	default Function<TraversalPolicy, CellularLayer> leakyRelu(double slope, ComputeRequirement... requirements) {
		return shape -> leakyRelu(shape, slope, requirements);
	}

	/**
	 * Creates a leaky ReLU layer for the given shape.
	 *
	 * @param shape        the input/output shape
	 * @param slope        the gradient applied to negative inputs, in {@code [0, 1]}
	 * @param requirements optional compute requirements
	 * @return the leaky ReLU {@link CellularLayer}
	 */
	default CellularLayer leakyRelu(TraversalPolicy shape, double slope, ComputeRequirement... requirements) {
		return layer("leakyRelu", shape, shape, input -> leakyRelu(traverseEach(input), slope), requirements);
	}

	/**
	 * The gated tanh activation of a channel-split input: the input's {@code axis} is divided
	 * into two equal halves {@code a} and {@code b}, and the result is
	 * {@code tanh(a) * sigmoid(b)}, with the halved axis. This is the gate of gated
	 * convolutional stacks (dilated residual networks for audio and the coupling networks of
	 * normalising flows), where a convolution produces both halves at once.
	 *
	 * @param input the input, whose {@code axis} has an even length
	 * @param axis  the axis to split
	 * @return the gated activation, shaped like {@code input} with {@code axis} halved
	 * @throws IllegalArgumentException if the axis length is odd
	 */
	default CollectionProducer gatedTanh(Producer<PackedCollection> input, int axis) {
		TraversalPolicy shape = shape(input);
		int length = shape.length(axis);
		if (length % 2 != 0) {
			throw new IllegalArgumentException("gatedTanh requires an even length on axis " + axis + ", not " + shape);
		}

		TraversalPolicy half = shape.replaceDimension(axis, length / 2);
		int[] secondPosition = new int[shape.getDimensions()];
		secondPosition[axis] = length / 2;

		CollectionProducer in = c(input);
		CollectionProducer filter = in.subset(half, new int[shape.getDimensions()]);
		CollectionProducer gate = in.subset(half, secondPosition);
		return tanh(filter).multiply(sigmoid(gate));
	}

	/**
	 * Creates a SiLU (Sigmoid Linear Unit) activation layer factory.
	 * SiLU is defined as: f(x) = x * sigmoid(x)
	 *
	 * <p>Also known as Swish activation.</p>
	 *
	 * @param requirements Optional compute requirements
	 * @return Function that creates a SiLU activation layer for any input shape
	 */
	default Function<TraversalPolicy, CellularLayer> silu(ComputeRequirement... requirements) {
		return shape -> silu(shape, requirements);
	}

	/**
	 * Creates a SiLU layer for the given shape.
	 *
	 * @param shape        the input/output shape
	 * @param requirements optional compute requirements
	 * @return the SiLU {@link CellularLayer}
	 */
	default CellularLayer silu(TraversalPolicy shape, ComputeRequirement... requirements) {
		return layer("silu", shape, shape, input -> multiply(traverseEach(input), sigmoid(traverseEach(input))), requirements);
	}

	/**
	 * Creates a GELU (Gaussian Error Linear Unit) activation layer factory, in its tanh
	 * approximation: f(x) = 0.5 * x * (1 + tanh(sqrt(2/pi) * (x + 0.044715 * x^3))). For the exact
	 * form, see {@link #geluErf(ComputeRequirement...)}.
	 *
	 * @param requirements Optional compute requirements
	 * @return Function that creates a GELU activation layer for any input shape
	 */
	default Function<TraversalPolicy, CellularLayer> gelu(ComputeRequirement... requirements) {
		return shape -> gelu(shape, requirements);
	}

	/**
	 * Creates a GELU layer for the given shape.
	 *
	 * @param shape        the input/output shape
	 * @param requirements optional compute requirements
	 * @return the GELU {@link CellularLayer}
	 */
	default CellularLayer gelu(TraversalPolicy shape, ComputeRequirement... requirements) {
		// 0.5 * x * (1 + math.tanh(sqrt(2 / pi) * (x + 0.044715 * x^3)))
		return layer("gelu", shape, shape, input -> {
			CollectionProducer x = c(input).traverseEach();
			CollectionProducer x3 = pow(x, c(3));
			CollectionProducer tanh =
					tanh(x.add(x3.multiply(c(0.044715)))
							.multiply(c(ROOT_2_BY_PI)));
			return c(0.5).multiply(x).multiply(tanh.add(c(1)));
		}, requirements);
	}

	/**
	 * Creates a factory for the exact GELU activation, {@code x * Phi(x)} with {@code Phi} the
	 * standard normal distribution function: f(x) = 0.5 * x * (1 + erf(x / sqrt(2))). This is
	 * PyTorch's default {@code GELU()}, and Hugging Face's {@code "gelu"} activation, which models
	 * trained with it (Whisper-style audio encoders among them) expect; {@link #gelu} is the tanh
	 * approximation, PyTorch's {@code GELU(approximate="tanh")}.
	 *
	 * @param requirements optional compute requirements
	 * @return a function that creates the activation layer for any input shape
	 */
	default Function<TraversalPolicy, CellularLayer> geluErf(ComputeRequirement... requirements) {
		return shape -> geluErf(shape, requirements);
	}

	/**
	 * Creates an exact GELU layer, 0.5 * x * (1 + erf(x / sqrt(2))), for the given shape.
	 *
	 * @param shape        the input and output shape
	 * @param requirements optional compute requirements
	 * @return the activation layer
	 * @see #geluErf(ComputeRequirement...)
	 */
	default CellularLayer geluErf(TraversalPolicy shape, ComputeRequirement... requirements) {
		return layer("geluErf", shape, shape, input -> {
			CollectionProducer x = c(input).traverseEach();
			return c(0.5).multiply(x).multiply(erf(x.multiply(c(1.0 / Math.sqrt(2.0)))).add(c(1.0)));
		}, requirements);
	}

	/**
	 * Creates a Sigmoid activation layer factory.
	 * Sigmoid is defined as: f(x) = 1 / (1 + exp(-x))
	 *
	 * @param requirements Optional compute requirements
	 * @return Function that creates a Sigmoid activation layer for any input shape
	 */
	default Function<TraversalPolicy, CellularLayer> sigmoid(ComputeRequirement... requirements) {
		return shape -> sigmoid(shape, requirements);
	}

	/**
	 * Creates a Sigmoid activation layer for the given shape.
	 *
	 * @param shape        the input (and output) shape
	 * @param requirements optional compute requirements
	 * @return the constructed Sigmoid {@link CellularLayer}
	 */
	default CellularLayer sigmoid(TraversalPolicy shape, ComputeRequirement... requirements) {
		return layer("sigmoid", shape, shape,
				input -> sigmoid(traverseEach(input)), requirements);
	}

	/**
	 * Creates a Tanh activation layer factory.
	 * Tanh is defined as: f(x) = (exp(x) - exp(-x)) / (exp(x) + exp(-x))
	 *
	 * @param requirements Optional compute requirements
	 * @return Function that creates a Tanh activation layer for any input shape
	 */
	default Function<TraversalPolicy, CellularLayer> tanh(ComputeRequirement... requirements) {
		return shape -> tanh(shape, requirements);
	}

	/**
	 * Creates a Tanh activation layer for the given shape.
	 *
	 * @param shape        the input (and output) shape
	 * @param requirements optional compute requirements
	 * @return the constructed Tanh {@link CellularLayer}
	 */
	default CellularLayer tanh(TraversalPolicy shape, ComputeRequirement... requirements) {
		return layer("tanh", shape, shape,
				input -> tanh(traverseEach(input)), requirements);
	}

	/**
	 * Creates a Snake activation layer factory with default alpha=1.0.
	 * Snake activation is defined as: f(x) = x + (1/alpha) * sin^2(alpha * x)
	 *
	 * <p>Snake is a learnable periodic activation function that provides smoother
	 * gradients than ReLU and is particularly effective for audio synthesis tasks.</p>
	 *
	 * @param requirements Optional compute requirements
	 * @return Function that creates a Snake activation layer for any input shape
	 * @see #snake(double, ComputeRequirement...)
	 */
	default Function<TraversalPolicy, CellularLayer> snake(ComputeRequirement... requirements) {
		return snake(1.0, requirements);
	}

	/**
	 * Creates a Snake activation layer factory with specified alpha parameter.
	 * Snake activation is defined as: f(x) = x + (1/alpha) * sin^2(alpha * x)
	 *
	 * @param alpha The frequency parameter for the sinusoidal component (default 1.0)
	 * @param requirements Optional compute requirements
	 * @return Function that creates a Snake activation layer for any input shape
	 */
	default Function<TraversalPolicy, CellularLayer> snake(double alpha, ComputeRequirement... requirements) {
		return shape -> snake(shape, alpha, requirements);
	}

	/**
	 * Creates a Snake activation layer with specified shape and alpha parameter.
	 * Snake activation is defined as: f(x) = x + (1/alpha) * sin^2(alpha * x)
	 *
	 * @param shape Input and output shape for the layer
	 * @param alpha The frequency parameter for the sinusoidal component
	 * @param requirements Optional compute requirements
	 * @return CellularLayer implementing Snake activation
	 */
	default CellularLayer snake(TraversalPolicy shape, double alpha, ComputeRequirement... requirements) {
		return layer("snake", shape, shape, input -> {
			CollectionProducer x = c(input).traverseEach();
			// f(x) = x + (1/alpha) * sin^2(alpha * x)
			CollectionProducer sinPart = sin(x.multiply(c(alpha)));
			CollectionProducer sinSquared = pow(sinPart, c(2.0));
			return x.add(sinSquared.multiply(c(1.0 / alpha)));
		}, requirements);
	}

	/**
	 * Creates a learnable Snake activation layer factory with per-channel alpha and beta parameters.
	 * Snake activation is defined as: f(x) = x + (1/beta) * sin^2(alpha * x)
	 *
	 * <p>This variant is used by Stable Audio Open / DAC autoencoders where alpha and beta
	 * are learned parameters stored per-channel.</p>
	 *
	 * @param alpha Per-channel frequency parameter, shape (channels,)
	 * @param beta Per-channel scaling parameter, shape (channels,)
	 * @param requirements Optional compute requirements
	 * @return Function that creates a learnable Snake activation layer for any input shape
	 */
	default Function<TraversalPolicy, CellularLayer> snake(PackedCollection alpha,
														   PackedCollection beta,
														   ComputeRequirement... requirements) {
		return shape -> snake(shape, alpha, beta, requirements);
	}

	/**
	 * Creates a learnable Snake activation layer with per-channel alpha and beta parameters.
	 * Snake activation is defined as: f(x) = x + (1/beta) * sin^2(alpha * x)
	 *
	 * <p>For input shape (batch, channels, length), alpha and beta should have shape (channels,).
	 * The activation is applied element-wise with channel-specific parameters.</p>
	 *
	 * <p>The alpha and beta tensors broadcast to the input shape are precomputed to avoid
	 * creating large expression trees during compilation, which significantly improves
	 * compilation performance for long sequences. The layer owns both: its setup computes them
	 * from {@code alpha} and {@code beta}, which are borrowed and must still hold their values
	 * then, and destroying the layer releases them.</p>
	 *
	 * @param shape Input shape, typically (batch, channels, length)
	 * @param alpha Per-channel frequency parameter, shape (channels,)
	 * @param beta Per-channel scaling parameter, shape (channels,)
	 * @param requirements Optional compute requirements
	 * @return CellularLayer implementing learnable Snake activation
	 */
	default CellularLayer snake(TraversalPolicy shape, PackedCollection alpha,
								PackedCollection beta, ComputeRequirement... requirements) {
		int channels = shape.length(1);
		int seqLen = shape.length(2);
		int batch = shape.length(0);

		PackedCollection alphaExpanded = new PackedCollection(shape(batch, channels, seqLen));
		PackedCollection betaExpanded = new PackedCollection(shape(batch, channels, seqLen));

		CollectionProducer channelIndex = mod(
				floor(integers(0, batch * channels * seqLen).divide(c((double) seqLen))),
				c((double) channels));
		OperationList setup = new OperationList("Snake Parameter Expansion");
		setup.add(a(cp(alphaExpanded), c(alphaExpanded.getShape(), cp(alpha), channelIndex)));
		setup.add(a(cp(betaExpanded), c(betaExpanded.getShape(), cp(beta), channelIndex)));

		return layer("snakeLearnable", shape, shape, input -> {
			CollectionProducer x = c(input);

			// Use precomputed broadcasted tensors - no repeat() needed in expression graph
			CollectionProducer alphaBC = cp(alphaExpanded);
			CollectionProducer betaBC = cp(betaExpanded);

			// f(x) = x + (1/beta) * sin^2(alpha * x)
			CollectionProducer sinPart = sin(x.multiply(alphaBC));
			CollectionProducer sinSquared = pow(sinPart, c(2.0));
			return x.add(sinSquared.divide(betaBC)).traverseEach();
		}, List.of(), List.of(alphaExpanded, betaExpanded), setup, requirements);
	}
}
