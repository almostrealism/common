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

import java.util.function.Function;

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
	 * Creates a leaky ReLU activation layer factory: {@code f(x) = x} for {@code x >= 0} and
	 * {@code f(x) = slope * x} otherwise, PyTorch's {@code LeakyReLU(negative_slope)}.
	 *
	 * @param slope        the slope applied to negative inputs
	 * @param requirements optional compute requirements
	 * @return a function that creates the activation layer for any input shape
	 */
	default Function<TraversalPolicy, CellularLayer> leakyRelu(double slope, ComputeRequirement... requirements) {
		return shape -> leakyRelu(shape, slope, requirements);
	}

	/**
	 * Creates a leaky ReLU layer, f(x) = x for positive x and slope * x otherwise, for the given
	 * shape. With a slope of zero this is the {@link #relu(TraversalPolicy, ComputeRequirement...)
	 * ReLU} layer, and that is the layer returned.
	 *
	 * @param shape        the input and output shape
	 * @param slope        the slope of the negative part
	 * @param requirements optional compute requirements
	 * @return the activation layer
	 */
	default CellularLayer leakyRelu(TraversalPolicy shape, double slope, ComputeRequirement... requirements) {
		if (slope == 0.0) return relu(shape, requirements);

		return layer("leakyRelu", shape, shape, input -> {
			CollectionProducer x = c(input).traverseEach();
			return rectify(x).multiply(c(1.0 - slope)).add(x.multiply(c(slope))).reshape(shape);
		}, requirements);
	}

	/**
	 * Creates an exponentiated sigmoid layer factory: f(x) = maximum * sigmoid(x)^exponent + floor.
	 * It maps an unbounded activation to a positive amplitude. Raising the sigmoid to a power near
	 * ln(10) makes the amplitude grow steadily in decibels over the useful range of x, and the floor
	 * keeps its logarithm finite, which is why synthesizer controls (loudness, filter magnitudes)
	 * are produced this way.
	 *
	 * @param exponent     the power the sigmoid is raised to
	 * @param maximum      the amplitude approached for large x
	 * @param floor        the amplitude approached for very negative x
	 * @param requirements optional compute requirements
	 * @return a function that creates the activation layer for any input shape
	 */
	default Function<TraversalPolicy, CellularLayer> expSigmoid(double exponent, double maximum, double floor,
																ComputeRequirement... requirements) {
		return shape -> expSigmoid(shape, exponent, maximum, floor, requirements);
	}

	/**
	 * Creates an exponentiated sigmoid layer, f(x) = maximum * sigmoid(x)^exponent + floor, for the
	 * given shape.
	 *
	 * @param shape        the input and output shape
	 * @param exponent     the power the sigmoid is raised to
	 * @param maximum      the amplitude approached for large x
	 * @param floor        the amplitude approached for very negative x
	 * @param requirements optional compute requirements
	 * @return the activation layer
	 * @see #expSigmoid(double, double, double, ComputeRequirement...)
	 */
	default CellularLayer expSigmoid(TraversalPolicy shape, double exponent, double maximum, double floor,
									 ComputeRequirement... requirements) {
		return layer("expSigmoid", shape, shape,
				input -> pow(sigmoid(traverseEach(input)), c(exponent))
						.multiply(c(maximum)).add(c(floor)).reshape(shape), requirements);
	}

	/**
	 * Returns the softplus of every element, {@code log(1 + exp(x))}, written in the overflow-free
	 * form {@code max(x, 0) + log(1 + exp(-|x|))} so large inputs do not overflow the exponential.
	 *
	 * @param value the input
	 * @return the element-wise softplus
	 */
	default CollectionProducer softplus(Producer<PackedCollection> value) {
		CollectionProducer x = c(value);
		return rectify(x).add(log(exp(x.abs().minus()).add(c(1.0))));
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
	 * <p>This implementation precomputes the broadcasted alpha/beta tensors to avoid
	 * creating large expression trees during compilation, which significantly improves
	 * compilation performance for long sequences.</p>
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

		// Precompute broadcasted alpha and beta tensors to avoid creating large
		// expression trees during compilation. This is much faster than using
		// repeat() chains in the expression graph for long sequences.
		PackedCollection alphaExpanded = new PackedCollection(shape(batch, channels, seqLen));
		PackedCollection betaExpanded = new PackedCollection(shape(batch, channels, seqLen));

		CollectionProducer channelIndex = mod(
				floor(integers(0, batch * channels * seqLen).divide(c((double) seqLen))),
				c((double) channels));
		a(cp(alphaExpanded), c(alphaExpanded.getShape(), cp(alpha), channelIndex)).get().run();
		a(cp(betaExpanded), c(betaExpanded.getShape(), cp(beta), channelIndex)).get().run();

		return layer("snakeLearnable", shape, shape, input -> {
			CollectionProducer x = c(input);

			// Use precomputed broadcasted tensors - no repeat() needed in expression graph
			CollectionProducer alphaBC = cp(alphaExpanded);
			CollectionProducer betaBC = cp(betaExpanded);

			// f(x) = x + (1/beta) * sin^2(alpha * x)
			CollectionProducer sinPart = sin(x.multiply(alphaBC));
			CollectionProducer sinSquared = pow(sinPart, c(2.0));
			return x.add(sinSquared.divide(betaBC)).traverseEach();
		}, requirements);
	}
}
