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
import org.almostrealism.algebra.MatrixFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.io.ConsoleFeatures;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Factory interface for normalization layers.
 *
 * <p>This collaborator interface groups the methods that build normalization
 * kernels — group normalization (with all its overloads) and RMS normalization
 * (with all its overloads). They are lifted out of {@link LayerFeatures} so that
 * the umbrella interface stays focused on fundamental layer-construction
 * primitives.</p>
 *
 * <p>{@link LayerFeatures} extends this interface, so any class that implements
 * {@code LayerFeatures} continues to see every normalization method without
 * modification. Default methods here call {@link #layer(String, TraversalPolicy,
 * TraversalPolicy, Factor, List, List, Supplier, ComputeRequirement...) layer(...)} and
 * {@link #layer(String, TraversalPolicy, TraversalPolicy, Factor, List,
 * ComputeRequirement...) layer(...)} (the abstract declarations below) — which
 * {@link LayerFeatures} satisfies via its existing default implementations.</p>
 *
 * <p>Like all {@code Features} interfaces, this is a mixin: a type that needs these
 * operations should <em>implement</em> this interface (the methods are stateless
 * {@code default} methods) rather than accept or hold a {@code Features} instance —
 * passing one around as an object defeats the purpose of the pattern.</p>
 *
 * @see LayerFeatures
 * @see ConvolutionLayerFeatures
 * @author Michael Murray
 */
public interface NormalizationLayerFeatures extends MatrixFeatures, ActivationFeatures, ConsoleFeatures {

	/**
	 * Creates a cellular layer with learnable weights and a no-op setup operation.
	 *
	 * <p>Declared abstractly so that the normalization default methods below can wire
	 * scale and shift parameters into the layer. The default implementation lives on
	 * {@link LayerFeatures}.</p>
	 *
	 * @param name         a human-readable label for the layer
	 * @param inputShape   the expected input shape
	 * @param outputShape  the shape produced by the operator
	 * @param operator     the differentiable forward operator
	 * @param weights      the learnable parameter collections
	 * @param requirements optional compute requirements
	 * @return the constructed {@link CellularLayer}
	 */
	CellularLayer layer(String name, TraversalPolicy inputShape, TraversalPolicy outputShape,
						Factor<PackedCollection> operator,
						List<PackedCollection> weights,
						ComputeRequirement... requirements);

	/**
	 * Calculate the effective width for a normalization layer. This will always be
	 * the total size of weights or biases (if they are present), otherwise it will
	 * simply be the total size of the {@link TraversalPolicy} divided by the desired
	 * number of groups. This size is critical to the distinction between so called
	 * "batch" normalization versus "layer" normalization.
	 *
	 * @param shape
	 * @param groups
	 * @param weights
	 * @param biases
	 * @return
	 */
	default int normSize(TraversalPolicy shape, int groups, PackedCollection weights, PackedCollection biases) {
		if (weights != null) {
			return weights.getShape().getTotalSize();
		} else if (biases != null) {
			return biases.getShape().getTotalSize();
		} else {
			return shape.getTotalSize();
		}
	}

	/**
	 * Creates a group-normalization layer factory with a single group and trainable parameters.
	 *
	 * @param requirements optional compute requirements
	 * @return a function that creates a norm {@link CellularLayer} for any input shape
	 */
	default Function<TraversalPolicy, CellularLayer> norm(ComputeRequirement... requirements) {
		return norm(1, requirements);
	}

	/**
	 * Creates a group-normalization layer factory with the given number of groups and trainable parameters.
	 *
	 * @param groups       the number of normalization groups
	 * @param requirements optional compute requirements
	 * @return a function that creates a norm {@link CellularLayer} for any input shape
	 */
	default Function<TraversalPolicy, CellularLayer> norm(int groups, ComputeRequirement... requirements) {
		return shape -> norm(shape, groups, requirements);
	}

	/**
	 * Creates a group-normalization layer factory with pre-allocated weights and biases
	 * and a single group, using the hardware default epsilon.
	 *
	 * @param weights      the normalization scale parameters
	 * @param biases       the normalization shift parameters
	 * @param requirements optional compute requirements
	 * @return a function that creates a norm {@link CellularLayer} for any input shape
	 */
	default Function<TraversalPolicy, CellularLayer> norm(PackedCollection weights,
														  PackedCollection biases,
														  ComputeRequirement... requirements) {
		return shape -> norm(shape, 1, weights, biases, false, requirements);
	}

	/**
	 * Creates a group-normalization layer factory with pre-allocated weights, biases, and
	 * an explicit epsilon, using a single group.
	 *
	 * @param weights      the normalization scale parameters
	 * @param biases       the normalization shift parameters
	 * @param eps          small constant for numerical stability
	 * @param requirements optional compute requirements
	 * @return a function that creates a norm {@link CellularLayer} for any input shape
	 */
	default Function<TraversalPolicy, CellularLayer> norm(PackedCollection weights,
														  PackedCollection biases,
														  double eps,
														  ComputeRequirement... requirements) {
		return shape -> norm(shape, 1, weights, biases, eps, false, requirements);
	}

	/**
	 * Creates a normalization layer factory of the given family with pre-allocated weights,
	 * optional biases and an explicit epsilon, so that a block builder can be parameterized by
	 * the normalization its checkpoint was trained with.
	 * @param type         the normalization family
	 * @param weights      the normalization scale parameters
	 * @param biases       the normalization shift parameters, or {@code null} for none
	 * @param eps          small constant for numerical stability
	 * @param requirements optional compute requirements
	 * @return a function that creates the normalization {@link CellularLayer} for any input shape
	 */
	default Function<TraversalPolicy, CellularLayer> norm(NormalizationType type,
														  PackedCollection weights,
														  PackedCollection biases,
														  double eps,
														  ComputeRequirement... requirements) {
		if (type == NormalizationType.RMS) {
			return shape -> rmsnorm(shape, weights, biases, eps, requirements);
		}

		return norm(weights, biases, eps, requirements);
	}

	/**
	 * Creates a normalization layer factory of the given family with pre-allocated weights and
	 * optional biases, using the family's {@link NormalizationType#defaultEpsilon() default epsilon}.
	 * @param type         the normalization family
	 * @param weights      the normalization scale parameters
	 * @param biases       the normalization shift parameters, or {@code null} for none
	 * @param requirements optional compute requirements
	 * @return a function that creates the normalization {@link CellularLayer} for any input shape
	 */
	default Function<TraversalPolicy, CellularLayer> norm(NormalizationType type,
														  PackedCollection weights,
														  PackedCollection biases,
														  ComputeRequirement... requirements) {
		return norm(type, weights, biases, type.defaultEpsilon(), requirements);
	}


	/**
	 * Creates a trainable group-normalization layer for the given shape.
	 *
	 * @param shape        the input and output shape
	 * @param groups       the number of normalization groups
	 * @param requirements optional compute requirements
	 * @return the constructed norm {@link CellularLayer}
	 */
	default CellularLayer norm(TraversalPolicy shape, int groups, ComputeRequirement... requirements) {
		return norm(shape, groups, true, requirements);
	}

	/**
	 * Creates a group-normalization layer with optional parameter training for the given shape.
	 *
	 * @param shape        the input and output shape
	 * @param groups       the number of normalization groups
	 * @param trainable    when {@code true}, scale and shift parameters are learnable
	 * @param requirements optional compute requirements
	 * @return the constructed norm {@link CellularLayer}
	 */
	default CellularLayer norm(TraversalPolicy shape, int groups,
							   boolean trainable, ComputeRequirement... requirements) {
		return norm(shape, normSize(shape, groups, null, null), groups, trainable, requirements);
	}

	/**
	 * Creates a group-normalization layer with an explicit parameter size and optional training.
	 *
	 * @param shape        the input and output shape
	 * @param size         the total number of normalization parameters
	 * @param groups       the number of normalization groups
	 * @param trainable    when {@code true}, scale and shift parameters are learnable
	 * @param requirements optional compute requirements
	 * @return the constructed norm {@link CellularLayer}
	 */
	default CellularLayer norm(TraversalPolicy shape, int size, int groups,
							   boolean trainable, ComputeRequirement... requirements) {
		PackedCollection weights = trainable ? new PackedCollection(size) : null;
		PackedCollection biases = trainable ? new PackedCollection(size) : null;
		return norm(shape, size, groups, weights, biases,
				trainable ? List.of(weights, biases) : List.of(),
				Hardware.getLocalHardware().epsilon(), true, requirements);
	}

	/**
	 * Creates a group-normalization layer deriving the shape from the given weights or biases,
	 * without initializing the parameters.
	 *
	 * @param groups       the number of normalization groups
	 * @param weights      the normalization scale parameters (used to infer shape when non-null)
	 * @param biases       the normalization shift parameters (used to infer shape when weights is null)
	 * @param requirements optional compute requirements
	 * @return the constructed norm {@link CellularLayer}
	 */
	default CellularLayer norm(int groups,
							   PackedCollection weights,
							   PackedCollection biases,
							   ComputeRequirement... requirements) {
		return norm(groups, weights, biases, false, requirements);
	}

	/**
	 * Creates a group-normalization layer deriving the shape from the given weights or biases,
	 * with optional parameter initialization.
	 *
	 * @param groups       the number of normalization groups
	 * @param weights      the normalization scale parameters (used to infer shape when non-null)
	 * @param biases       the normalization shift parameters (used to infer shape when weights is null)
	 * @param init         when {@code true}, scale parameters are initialized to 1 and bias to 0
	 * @param requirements optional compute requirements
	 * @return the constructed norm {@link CellularLayer}
	 */
	default CellularLayer norm(int groups, PackedCollection weights, PackedCollection biases,
							   boolean init, ComputeRequirement... requirements) {
		TraversalPolicy shape;

		if (weights != null) {
			shape = shape(weights);
		} else if (biases != null) {
			shape = shape(biases);
		} else {
			throw new IllegalArgumentException();
		}

		return norm(shape, groups, weights, biases, init, requirements);
	}

	/**
	 * Creates a group-normalization layer for the given shape with pre-allocated weights and biases,
	 * using a single group and initializing the parameters.
	 *
	 * @param shape        the input and output shape
	 * @param weights      the normalization scale parameters
	 * @param biases       the normalization shift parameters
	 * @param requirements optional compute requirements
	 * @return the constructed norm {@link CellularLayer}
	 */
	default CellularLayer norm(TraversalPolicy shape,
							   PackedCollection weights,
							   PackedCollection biases,
							   ComputeRequirement... requirements) {
		return norm(shape, 1, weights, biases, requirements);
	}

	/**
	 * Creates a group-normalization layer for the given shape with pre-allocated weights and biases,
	 * initializing the parameters.
	 *
	 * @param shape        the input and output shape
	 * @param groups       the number of normalization groups
	 * @param weights      the normalization scale parameters
	 * @param biases       the normalization shift parameters
	 * @param requirements optional compute requirements
	 * @return the constructed norm {@link CellularLayer}
	 */
	default CellularLayer norm(TraversalPolicy shape, int groups,
							   PackedCollection weights,
							   PackedCollection biases,
							   ComputeRequirement... requirements) {
		return norm(shape, groups, weights, biases, true, requirements);
	}

	/**
	 * Creates a group-normalization layer with optional parameter initialization,
	 * deriving the normalization size from the shape and weights.
	 *
	 * @param shape        the input and output shape
	 * @param groups       the number of normalization groups
	 * @param weights      the normalization scale parameters
	 * @param biases       the normalization shift parameters
	 * @param init         when {@code true}, scale parameters are initialized to 1 and bias to 0
	 * @param requirements optional compute requirements
	 * @return the constructed norm {@link CellularLayer}
	 */
	default CellularLayer norm(TraversalPolicy shape, int groups,
							   PackedCollection weights,
							   PackedCollection biases,
							   boolean init,
							   ComputeRequirement... requirements) {
		return norm(shape, normSize(shape, groups, weights, biases),
				groups, weights, biases, init, requirements);
	}

	/**
	 * Creates a group-normalization layer with an explicit normalization size, using
	 * the hardware default epsilon.
	 *
	 * @param shape        the input and output shape
	 * @param size         the total number of normalization parameters
	 * @param groups       the number of normalization groups
	 * @param weights      the normalization scale parameters
	 * @param biases       the normalization shift parameters
	 * @param init         when {@code true}, scale parameters are initialized to 1 and bias to 0
	 * @param requirements optional compute requirements
	 * @return the constructed norm {@link CellularLayer}
	 */
	default CellularLayer norm(TraversalPolicy shape, int size, int groups,
							   PackedCollection weights,
							   PackedCollection biases,
							   boolean init,
							   ComputeRequirement... requirements) {
		return norm(shape, size, groups, weights, biases,
				Hardware.getLocalHardware().epsilon(), init, requirements);
	}

	/**
	 * Creates a group-normalization layer with an explicit epsilon value, deriving the
	 * normalization size from the shape and weights.
	 *
	 * @param shape        the input and output shape
	 * @param groups       the number of normalization groups
	 * @param weights      the normalization scale parameters
	 * @param biases       the normalization shift parameters
	 * @param eps          small constant added to variance for numerical stability
	 * @param init         when {@code true}, scale parameters are initialized to 1 and bias to 0
	 * @param requirements optional compute requirements
	 * @return the constructed norm {@link CellularLayer}
	 */
	default CellularLayer norm(TraversalPolicy shape, int groups,
							   PackedCollection weights,
							   PackedCollection biases,
							   double eps, boolean init,
							   ComputeRequirement... requirements) {
		return norm(shape, normSize(shape, groups, weights, biases),
				groups, weights, biases, eps, init, requirements);
	}

	/**
	 * Creates a fully specified group-normalization layer with explicit size and epsilon.
	 *
	 * <p>Normalizes the input over groups, applies learnable scale ({@code weights}) and
	 * shift ({@code biases}) parameters, and outputs the same shape as the input. Every run of
	 * {@code size} consecutive values is split into {@code groups} groups of consecutive values,
	 * and each group is shifted to zero mean and divided by its standard deviation.</p>
	 *
	 * <p>A parameter holds either one value per feature of a run ({@code size} values) or one
	 * value per span of consecutive features: with {@code n} values, value {@code c} applies to
	 * features {@code c * size / n} up to {@code (c + 1) * size / n}. The second form is the
	 * per-channel affine of a channel-first {@code [batch, channels, ...]} layout, where a run is
	 * one batch entry ({@code size = channels * positions}) and every channel spans its
	 * positions: PyTorch's {@code GroupNorm}. Each such span lies within one group, so {@code n} is a
	 * multiple of {@code groups}. The weights and biases describe the same spans, so they hold equally
	 * many values: a bias of another length than its weight is a mismatched parameter.</p>
	 *
	 * <p>The parameters belong to the caller: destroying the layer leaves them alive.</p>
	 *
	 * @param shape        the input and output shape
	 * @param size         the number of consecutive values that form one normalized run
	 * @param groups       the number of normalization groups
	 * @param weights      the normalization scale parameters, {@code size} values or one per span
	 *                     (may be null for no scaling)
	 * @param biases       the normalization shift parameters, {@code size} values or one per span
	 *                     (may be null for no bias)
	 * @param eps          small constant added to variance for numerical stability
	 * @param init         when {@code true}, scale parameters are initialized to 1 and bias to 0
	 * @param requirements optional compute requirements
	 * @return the constructed norm {@link CellularLayer}
	 * @throws IllegalArgumentException if a parameter holds neither {@code size} values nor one per
	 *                                  equal span within the groups, the weights and biases differ in
	 *                                  size, or the groups divide neither {@code size} nor the input
	 */
	default CellularLayer norm(TraversalPolicy shape,
							   int size, int groups,
							   PackedCollection weights,
							   PackedCollection biases,
							   double eps, boolean init,
							   ComputeRequirement... requirements) {
		return norm(shape, size, groups, weights, biases, List.of(), eps, init, requirements);
	}

	/**
	 * Builds the group-normalization layer over parameters that were supplied by a caller or
	 * allocated for the layer.
	 *
	 * @param shape        the input and output shape
	 * @param size         the number of consecutive values that form one normalized run
	 * @param groups       the number of normalization groups
	 * @param weights      the normalization scale parameters, {@code size} values or one per span
	 *                     (may be null for no scaling)
	 * @param biases       the normalization shift parameters, {@code size} values or one per span
	 *                     (may be null for no bias)
	 * @param owned        those of the weights and biases that were allocated for the layer, which
	 *                     releases them when it is destroyed
	 * @param eps          small constant added to variance for numerical stability
	 * @param init         when {@code true}, scale parameters are initialized to 1 and bias to 0
	 * @param requirements optional compute requirements
	 * @return the constructed norm {@link CellularLayer}
	 */
	private CellularLayer norm(TraversalPolicy shape,
							   int size, int groups,
							   PackedCollection weights,
							   PackedCollection biases,
							   List<PackedCollection> owned,
							   double eps, boolean init,
							   ComputeRequirement... requirements) {
		for (PackedCollection parameter : new PackedCollection[] { weights, biases }) {
			if (parameter == null) continue;

			int values = shape(parameter).getTotalSize();
			boolean spans = values > 0 && size % values == 0 && values % groups == 0;
			if (values != size && !spans) {
				throw new IllegalArgumentException("Normalization parameters " + parameter.getShape()
						+ " cover neither every feature nor equal spans of the " + groups
						+ " groups of a run of " + size);
			}
		}

		if (weights != null && biases != null
				&& shape(weights).getTotalSize() != shape(biases).getTotalSize()) {
			throw new IllegalArgumentException("Normalization weights " + weights.getShape()
					+ " and biases " + biases.getShape() + " differ in size");
		}

		if (size % groups != 0) {
			if (shape.getTotalSizeLong() % groups == 0) {
				warn("Group normalization may span across batches");
			} else {
				throw new IllegalArgumentException();
			}
		}

		List<PackedCollection> prop = new ArrayList<>();
		if (weights != null) prop.add(weights);
		if (biases != null) prop.add(biases);

		PackedCollection w = weights == null ? null : weights.flatten();
		PackedCollection b = biases == null ? null : biases.flatten();

		OperationList setup = new OperationList();
		if (init) {
			if (w != null) setup.add(a(p(w.each()), c(1)));
			if (b != null) setup.add(a(p(b.each()), c(0.0)));
		}

		TraversalPolicy outputShape = shape.traverse(1);
		return layer("norm", outputShape, outputShape,
				input -> normalize(input, size, groups, w, b, eps).reshape(outputShape.traverseEach()),
				prop, owned, setup, requirements);
	}

	/**
	 * The normalization a {@link #norm(TraversalPolicy, int, int, PackedCollection, PackedCollection,
	 * double, boolean, ComputeRequirement...) norm layer} applies, as a computation: every run of
	 * {@code size} consecutive values is divided into {@code groups} groups, each group is shifted
	 * to zero mean and scaled to unit variance ({@code eps} added to the variance), and the
	 * optional scale and shift are applied, per feature or per span of consecutive features.
	 *
	 * @param input   the values, whose total size is a multiple of {@code size}
	 * @param size    the number of features normalized together
	 * @param groups  the number of groups the features are divided into
	 * @param weights the scale, {@code size} values or one per equal span of features, or null
	 * @param biases  the shift, {@code size} values or one per equal span of features, or null
	 * @param eps     the value added to the variance
	 * @return the normalized values, shaped {@code [rows, size]}
	 */
	default CollectionProducer normalize(Producer<PackedCollection> input, int size, int groups,
										 PackedCollection weights, PackedCollection biases, double eps) {
		CollectionProducer in = c(input).reshape(-1, groups, Math.toIntExact(size / groups));
		CollectionProducer out = in.subtractMean(2).divide(in.variance(2).add(c(eps)).sqrt());
		out = out.reshape(-1, Math.toIntExact(size)).traverse(1);

		if (weights != null) out = out.multiply(perFeature(out, weights.flatten()));
		if (biases != null) out = out.add(perFeature(out, biases.flatten()));
		return out;
	}

	/**
	 * Layer normalization over the channel axis of a channel-first {@code [batch, channels,
	 * length]} signal: at every position the channel vector is normalized to zero mean and unit
	 * variance and given the per-channel scale and shift. This is the layer normalization of
	 * convolutional and relative-position transformer encoders that keep their activations
	 * channel-first.
	 *
	 * @param input the signal, {@code [batch, channels, length]}
	 * @param gamma the per-channel scale, or null
	 * @param beta  the per-channel shift, or null
	 * @param eps   the value added to the variance
	 * @return the normalized signal, {@code [batch, channels, length]}
	 */
	default CollectionProducer channelLayerNorm(Producer<PackedCollection> input,
												PackedCollection gamma, PackedCollection beta, double eps) {
		TraversalPolicy shape = shape(input);
		int batch = shape.length(0);
		int channels = shape.length(1);
		int length = shape.length(2);
		CollectionProducer positions = permute(input, 0, 2, 1).reshape(batch * length, channels);
		return normalize(positions, channels, 1, gamma, beta, eps)
				.reshape(batch, length, channels).permute(0, 2, 1);
	}

	/**
	 * Creates an RMS-normalization layer factory with trainable scale parameters and bias
	 * for the given feature size.
	 *
	 * @param size         the number of features to normalize
	 * @param requirements optional compute requirements
	 * @return a function that creates the RMSNorm {@link CellularLayer} for any input shape
	 */
	default Function<TraversalPolicy, CellularLayer> rmsnorm(int size, ComputeRequirement... requirements) {
		return rmsnorm(size, true, requirements);
	}

	/**
	 * Creates an RMS-normalization layer factory with trainable scale parameters and optional bias
	 * for the given feature size.
	 *
	 * @param size         the number of features to normalize
	 * @param bias         when {@code true}, a learnable bias is included
	 * @param requirements optional compute requirements
	 * @return a function that creates the RMSNorm {@link CellularLayer} for any input shape
	 */
	default Function<TraversalPolicy, CellularLayer> rmsnorm(int size, boolean bias, ComputeRequirement... requirements) {
		return shape -> {
			PackedCollection weights = new PackedCollection(shape(size)).fill(1.0);
			PackedCollection biases = bias ? new PackedCollection(shape(size)) : null;
			return rmsnorm(shape, weights, biases,
					bias ? List.of(weights, biases) : List.of(weights),
					NormalizationType.RMS.defaultEpsilon(), requirements);
		};
	}


	/**
	 * Creates an RMS-normalization layer using the shape of the provided weights and no bias.
	 *
	 * @param weights      the normalization scale parameters; their shape is used as the layer shape
	 * @param requirements optional compute requirements
	 * @return the constructed RMSNorm {@link CellularLayer}
	 */
	default CellularLayer rmsnorm(PackedCollection weights,
								  ComputeRequirement... requirements) {
		return rmsnorm(weights.getShape(), weights, null, requirements);
	}

	/**
	 * Creates an RMS-normalization layer using the shape of the provided weights, no bias, and an
	 * explicit epsilon.
	 *
	 * @param weights      the normalization scale parameters; their shape is used as the layer shape
	 * @param epsilon      small constant for numerical stability
	 * @param requirements optional compute requirements
	 * @return the constructed RMSNorm {@link CellularLayer}
	 */
	default CellularLayer rmsnorm(PackedCollection weights,
								  double epsilon,
								  ComputeRequirement... requirements) {
		return rmsnorm(weights.getShape(), weights, null, epsilon, requirements);
	}

	/**
	 * Creates an RMS-normalization layer using the shape of the provided weights, with bias.
	 *
	 * @param weights      the normalization scale parameters; their shape is used as the layer shape
	 * @param biases       the normalization shift parameters
	 * @param requirements optional compute requirements
	 * @return the constructed RMSNorm {@link CellularLayer}
	 */
	default CellularLayer rmsnorm(PackedCollection weights,
								  PackedCollection biases,
								  ComputeRequirement... requirements) {
		return rmsnorm(weights.getShape(), weights, biases, requirements);
	}

	/**
	 * Creates an RMS-normalization layer using the shape of the provided weights, with bias
	 * and an explicit epsilon.
	 *
	 * @param weights      the normalization scale parameters; their shape is used as the layer shape
	 * @param biases       the normalization shift parameters
	 * @param epsilon      small constant for numerical stability
	 * @param requirements optional compute requirements
	 * @return the constructed RMSNorm {@link CellularLayer}
	 */
	default CellularLayer rmsnorm(PackedCollection weights,
								  PackedCollection biases,
								  double epsilon,
								  ComputeRequirement... requirements) {
		return rmsnorm(weights.getShape(), weights, biases, epsilon, requirements);
	}

	/**
	 * Creates an RMS-normalization layer for the given shape with weights and no bias,
	 * using the default epsilon of {@code 1e-5}.
	 *
	 * @param shape        the input and output shape
	 * @param weights      the normalization scale parameters
	 * @param requirements optional compute requirements
	 * @return the constructed RMSNorm {@link CellularLayer}
	 */
	default CellularLayer rmsnorm(TraversalPolicy shape,
								  PackedCollection weights,
								  ComputeRequirement... requirements) {
		return rmsnorm(shape, weights, null, requirements);
	}

	/**
	 * Creates an RMS-normalization layer for the given shape with weights, no bias, and
	 * an explicit epsilon.
	 *
	 * @param shape        the input and output shape
	 * @param weights      the normalization scale parameters
	 * @param epsilon      small constant for numerical stability
	 * @param requirements optional compute requirements
	 * @return the constructed RMSNorm {@link CellularLayer}
	 */
	default CellularLayer rmsnorm(TraversalPolicy shape,
								  PackedCollection weights,
								  double epsilon,
								  ComputeRequirement... requirements) {
		return rmsnorm(shape, weights, null, epsilon, requirements);
	}

	/**
	 * Creates an RMS-normalization layer for the given shape with weights and bias,
	 * using the {@link NormalizationType#defaultEpsilon() default epsilon} of root-mean-square
	 * normalization, {@code 1e-5}.
	 *
	 * @param shape        the input and output shape
	 * @param weights      the normalization scale parameters
	 * @param biases       the normalization shift parameters (may be null)
	 * @param requirements optional compute requirements
	 * @return the constructed RMSNorm {@link CellularLayer}
	 */
	default CellularLayer rmsnorm(TraversalPolicy shape,
								  PackedCollection weights,
								  PackedCollection biases,
								  ComputeRequirement... requirements) {
		return rmsnorm(shape, weights, biases, NormalizationType.RMS.defaultEpsilon(), requirements);
	}

	/**
	 * RMS (Root Mean Square) normalization layer with configurable epsilon.
	 *
	 * <p>The statistic is taken over the last axis of {@code weights}: every consecutive run of
	 * that many input features is one vector, normalized by its own root mean square. The scale
	 * (and bias) is then applied over the full extent of the weights. With 1-D weights of
	 * {@code n} elements this is the usual RMSNorm of each {@code n}-feature vector. With
	 * {@code [heads, headSize]} weights, each head's {@code headSize} slice of the input is
	 * normalized separately while every head keeps its own scale — the per-head query/key
	 * normalization of Qwen3-style attention.</p>
	 *
	 * <p>The weights and biases belong to the caller: destroying the layer leaves them alive.</p>
	 *
	 * @param shape Input/output shape
	 * @param weights Normalization weights; the last axis is the normalized vector length
	 * @param biases Optional biases (can be null), with the same number of elements as the weights
	 * @param epsilon Small constant for numerical stability (e.g., 1e-5 or 1e-6)
	 * @param requirements Compute requirements
	 * @return RMSNorm layer
	 * @throws IllegalArgumentException if the biases do not have as many elements as the weights
	 */
	default CellularLayer rmsnorm(TraversalPolicy shape,
								  PackedCollection weights,
								  PackedCollection biases,
								  double epsilon,
								  ComputeRequirement... requirements) {
		return rmsnorm(shape, weights, biases, List.of(), epsilon, requirements);
	}

	/**
	 * Builds the RMS-normalization layer over parameters that were supplied by a caller or
	 * allocated for the layer.
	 *
	 * @param shape        the input and output shape
	 * @param weights      the normalization scale parameters
	 * @param biases       the normalization shift parameters (may be null)
	 * @param owned        those of the weights and biases that were allocated for the layer, which
	 *                     releases them when it is destroyed
	 * @param epsilon      small constant for numerical stability
	 * @param requirements optional compute requirements
	 * @return the constructed RMSNorm {@link CellularLayer}
	 * @throws IllegalArgumentException if the biases do not have as many elements as the weights
	 */
	private CellularLayer rmsnorm(TraversalPolicy shape,
								  PackedCollection weights,
								  PackedCollection biases,
								  List<PackedCollection> owned,
								  double epsilon,
								  ComputeRequirement... requirements) {
		TraversalPolicy weightShape = weights.getShape();
		int extent = weightShape.getTotalSize();
		int size = weightShape.length(weightShape.getDimensions() - 1);

		if (biases != null && biases.getShape().getTotalSize() != extent) {
			throw new IllegalArgumentException("RMSNorm biases " + biases.getShape()
					+ " do not match weights " + weightShape);
		}

		// Every vector of `size` features is one row: its root mean square is reduced per row and
		// applied per row, so inputs holding many vectors (a sequence of positions, for example)
		// normalize each vector by its own statistic.
		List<PackedCollection> parameters = biases == null ? List.of(weights) : List.of(weights, biases);
		return layer("rmsnorm", shape, shape, input -> {
			CollectionProducer rows = c(input).reshape(-1, 1, size).traverse(2);
			CollectionProducer out = rows.divide(rows.pow(2.0).mean(2).add(c(epsilon)).sqrt());
			out = out.reshape(-1, extent).traverse(1);

			out = out.multiply(perFeature(out, weights.flatten()));

			if (biases != null) {
				out = out.add(perFeature(out, biases.flatten()));
			}

			return out.reshape(shape);
		}, parameters, owned, new OperationList(), requirements);
	}

	/**
	 * Creates a {@code DynamicTanh} (DyT) normalization layer factory, deriving the layer
	 * shape from the input at construction time.
	 *
	 * <p>DyT replaces a statistical normalization layer (LayerNorm / RMSNorm) with a learnable
	 * element-wise hyperbolic tangent and a per-channel affine transform. Because it carries no
	 * mean/variance reduction it is selectable anywhere {@link #norm(PackedCollection, PackedCollection,
	 * ComputeRequirement...) norm} or {@link #rmsnorm(PackedCollection, PackedCollection,
	 * ComputeRequirement...) rmsnorm} are used.</p>
	 *
	 * @param alpha        the learnable scale applied inside {@code tanh}; either a scalar
	 *                     ({@code [1]}) or one value per feature
	 * @param weight       the learnable per-feature output scale (may be {@code null})
	 * @param bias         the learnable per-feature output shift (may be {@code null})
	 * @param requirements optional compute requirements
	 * @return a function that creates the DyT {@link CellularLayer} for any input shape
	 */
	default Function<TraversalPolicy, CellularLayer> dynamicTanh(PackedCollection alpha,
																 PackedCollection weight,
																 PackedCollection bias,
																 ComputeRequirement... requirements) {
		return shape -> dynamicTanh(shape, alpha, weight, bias, requirements);
	}

	/**
	 * {@code DynamicTanh} (DyT) normalization layer.
	 *
	 * <p>Computes {@code y = weight ⊙ tanh(alpha · x) + bias} element-wise, applying the affine
	 * parameters over the trailing feature axis (the same axis {@link #rmsnorm(TraversalPolicy,
	 * PackedCollection, PackedCollection, double, ComputeRequirement...) rmsnorm} normalizes). Unlike
	 * LayerNorm/RMSNorm it computes no reduction statistics, so the entire operation is a single
	 * differentiable {@link CollectionProducer} graph rather than a host-side calculation.</p>
	 *
	 * @param shape        the input and output shape
	 * @param alpha        the learnable scale applied inside {@code tanh}; a scalar ({@code [1]})
	 *                     applies to every feature, otherwise one value per feature is required
	 * @param weight       the learnable per-feature output scale (may be {@code null} for no scale)
	 * @param bias         the learnable per-feature output shift (may be {@code null} for no shift)
	 * @param requirements optional compute requirements
	 * @return the constructed DyT {@link CellularLayer}
	 * @throws IllegalArgumentException if the parameters do not describe a normalization of
	 *                                  {@code shape} (see {@link #dynamicTanhSize})
	 */
	default CellularLayer dynamicTanh(TraversalPolicy shape,
									  PackedCollection alpha,
									  PackedCollection weight,
									  PackedCollection bias,
									  ComputeRequirement... requirements) {
		dynamicTanhSize(shape, alpha, weight, bias);

		List<PackedCollection> params = new ArrayList<>();
		params.add(alpha);
		if (weight != null) params.add(weight);
		if (bias != null) params.add(bias);

		return layer("dynamicTanh", shape, shape,
				input -> dynamicTanh(c(input), alpha, weight, bias), params, requirements);
	}

	/**
	 * {@code DynamicTanh} (DyT) normalization as a {@link CollectionProducer} rather than a
	 * {@link CellularLayer}.
	 *
	 * <p>Computes {@code y = weight ⊙ tanh(alpha · x) + bias} over the trailing feature axis, the
	 * producer-level form of {@link #dynamicTanh(TraversalPolicy, PackedCollection, PackedCollection,
	 * PackedCollection, ComputeRequirement...)}. The {@link CellularLayer} overload delegates here so
	 * the two cannot drift; this form is for computations that compose DyT inline in a larger producer
	 * rather than as a standalone trainable layer.</p>
	 *
	 * @param input  the input producer; the affine parameters apply over its trailing feature axis
	 * @param alpha  the learnable scale applied inside {@code tanh}; a scalar ({@code [1]}) or one
	 *               value per feature
	 * @param weight the learnable per-feature output scale (may be {@code null} for no scale)
	 * @param bias   the learnable per-feature output shift (may be {@code null} for no shift)
	 * @return the normalized producer, with the same shape as {@code input}
	 * @throws IllegalArgumentException if the parameters do not describe a normalization of the
	 *                                  input's shape (see {@link #dynamicTanhSize})
	 */
	default CollectionProducer dynamicTanh(CollectionProducer input,
										   PackedCollection alpha,
										   PackedCollection weight,
										   PackedCollection bias) {
		TraversalPolicy shape = input.getShape();
		int size = dynamicTanhSize(shape, alpha, weight, bias);

		PackedCollection a = alpha.flatten();
		PackedCollection w = weight == null ? null : weight.flatten();
		PackedCollection b = bias == null ? null : bias.flatten();

		CollectionProducer in = input.reshape(-1, size).traverse(1);
		CollectionProducer out = tanh(in.multiply(a.getShape().getTotalSize() == 1 ? cp(a) : perFeature(in, a)));
		if (w != null) out = out.multiply(perFeature(out, w));
		if (b != null) out = out.add(perFeature(out, b));

		return out.reshape(shape);
	}

	/**
	 * Tiles a per-feature parameter across every run of a normalization's {@code (runs, size)} view,
	 * so that entry {@code c} of the parameter reaches feature {@code c} of every run. Applied
	 * implicitly, a {@code size}-long vector against a view holding exactly as many runs as features
	 * pairs with the runs rather than the features (every feature of run {@code r} would take entry
	 * {@code r}), which is why each normalization repeats its parameters across the runs explicitly,
	 * as the dense layer does with its bias.
	 *
	 * <p>A parameter of fewer values than {@code size}, which must divide it, applies each value to
	 * a span of {@code size / values} consecutive features: the per-channel parameter of a
	 * channel-first layout, each channel spanning its positions.</p>
	 *
	 * @param view      the {@code (runs, size)} view the parameter applies to
	 * @param parameter the per-feature parameter, {@code size} values, or the per-span parameter,
	 *                  a divisor of {@code size} values
	 * @return the parameter, repeated for every run, in the shape of {@code view}
	 */
	private CollectionProducer perFeature(CollectionProducer view, PackedCollection parameter) {
		TraversalPolicy viewShape = shape(view);
		int runs = viewShape.length(0);
		int features = viewShape.length(1);
		int values = parameter.getShape().getTotalSize();
		CollectionProducer repeated = repeat(runs, cp(parameter));
		if (values != features) {
			repeated = broadcast(shape(runs, values, features / values), 1, repeated);
		}

		return repeated.reshape(viewShape);
	}

	/**
	 * Returns the number of consecutive features a {@code DynamicTanh} (DyT) normalization applies its
	 * parameters to, after checking that the parameters describe a normalization of {@code shape}.
	 * The run length is that of the weight, or of the bias when there is no weight, or the length of
	 * the last axis of {@code shape} when there is neither.
	 *
	 * @param shape  the shape of the input to normalize
	 * @param alpha  the learnable scale applied inside {@code tanh}: a scalar ({@code [1]}) or one
	 *               value per feature
	 * @param weight the learnable per-feature output scale (may be {@code null} for no scale)
	 * @param bias   the learnable per-feature output shift (may be {@code null} for no shift)
	 * @return the number of features in each run
	 * @throws IllegalArgumentException if {@code alpha} is missing, the weight or bias is not
	 *                                  1-dimensional, the weight and bias differ in length,
	 *                                  {@code alpha} is neither a scalar nor one value per feature,
	 *                                  or the runs do not tile {@code shape}
	 */
	default int dynamicTanhSize(TraversalPolicy shape, PackedCollection alpha,
								PackedCollection weight, PackedCollection bias) {
		if (alpha == null) {
			throw new IllegalArgumentException("DynamicTanh requires a learnable alpha");
		}

		if ((weight != null && weight.getShape().getDimensions() != 1) ||
				(bias != null && bias.getShape().getDimensions() != 1)) {
			throw new IllegalArgumentException("DynamicTanh weight and bias must be 1-dimensional");
		}

		int size = weight != null ? weight.getShape().getTotalSize()
				: bias != null ? bias.getShape().getTotalSize()
				: shape.length(shape.getDimensions() - 1);

		if (bias != null && bias.getShape().getTotalSize() != size) {
			throw new IllegalArgumentException("DynamicTanh bias " + bias.getShape()
					+ " does not match the weight " + weight.getShape());
		}

		int alphaSize = alpha.getShape().getTotalSize();
		if (alphaSize != 1 && alphaSize != size) {
			throw new IllegalArgumentException("DynamicTanh alpha must be a scalar or match the feature size");
		}

		if (shape.getTotalSizeLong() % size != 0) {
			throw new IllegalArgumentException("DynamicTanh scales runs of " + size
					+ " features, which do not tile the input shape " + shape);
		}

		return size;
	}
}
