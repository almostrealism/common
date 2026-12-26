/*
 * Copyright 2026 Michael Murray
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.almostrealism.ml.audio;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Factor;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;

/**
 * A learned embedding of a single continuous scalar, reusable wherever a model conditions on a
 * continuous control (duration in seconds, tempo, loudness, classifier-free-guidance scale, etc.).
 *
 * <h2>Computation</h2>
 * <p>For an input scalar {@code value} the embedding is</p>
 * <pre>
 * normalized = (clamp(value, minVal, maxVal) - minVal) / (maxVal - minVal)   // host-side, in [0, 1]
 * embedding  = projection( fourierFeatures(normalized) )                     // a producer graph
 * </pre>
 * <p>The Fourier (positional) features of the normalized scalar are produced by the shared
 * builders: {@link org.almostrealism.ml.DiffusionFeatures#fourierFeatures(int, int, Producer,
 * Producer)} for learned frequencies and {@link DiffusionTransformerFeatures#expoFourierFeatures(
 * Producer, int, double, double)} for a fixed ladder. The projection step is therefore the only
 * conditioner-specific math. The normalization is the only host-side arithmetic and operates purely
 * on the scalar method argument at the pipeline boundary; all tensor computation is expressed as
 * a {@link CollectionProducer} graph that the framework compiles to native code.</p>
 *
 * <h2>Dual routing</h2>
 * <p>The single embedding is intended to feed two consumers: a cross-attention conditioning token and
 * a global-conditioning vector. {@link #embed(double)} produces the {@code [1, outDim]} embedding;
 * {@link #globalCond(double)} returns it in the global-conditioning vector shape {@code [1, outDim]}
 * and {@link #crossAttentionToken(double)} returns the same embedding shaped as a length-1
 * cross-attention sequence {@code [1, 1, outDim]}. Both forms derive from the same Fourier-plus-
 * projection computation, so a caller routes one learned embedding to both slots.</p>
 *
 * <h2>Relationship to the Stable Audio 3 duration conditioner</h2>
 * <p>Stable Audio 3 conditions on {@code seconds_total} ({@code min_val 0}, {@code max_val 384},
 * expo Fourier features) via a learned number embedder whose output is routed to both the cross-
 * attention input and the global (adaLN) conditioning. This class is the general framework primitive
 * behind that behaviour; the SA3 range is supplied through the constructor and nothing else is baked
 * in. The Stable Audio 3 number embedder applies a single learned linear projection after its
 * positional embedding, which is the projection form used here. (The Phase 1 plan sketch listed two
 * projection matrices modeling on the diffusion timestep MLP; a single learned projection is used
 * instead, matching both the task specification and the reference model. A model needing a deeper
 * projection head can compose the {@link #embed(double)} producer further.)</p>
 *
 * @author  Michael Murray
 * @see DiffusionTransformerFeatures
 * @see AudioAttentionConditioner
 */
public class NumberConditioner implements DiffusionTransformerFeatures {

	/** Single-scalar batch dimension; one embedding is produced per call. */
	private static final int BATCH = 1;

	/** Lower bound of the input range; values are clamped to {@code [minVal, maxVal]} before embedding. */
	private final double minVal;

	/** Upper bound of the input range; values are clamped to {@code [minVal, maxVal]} before embedding. */
	private final double maxVal;

	/** Output embedding dimensionality. */
	private final int outDim;

	/**
	 * The Fourier features of a normalized scalar, {@code [1, 1] -> [1, fourierDim]}, over learned
	 * frequencies or a fixed ladder.
	 */
	private final Factor<PackedCollection> features;

	/** Projection weight of shape {@code [outDim, fourierDim]} mapping the Fourier features to the embedding. */
	private final PackedCollection projWeight;

	/** Optional projection bias of shape {@code [outDim]}, or {@code null} for no bias. */
	private final PackedCollection projBias;

	/**
	 * Creates a number conditioner with no projection bias.
	 *
	 * @param minVal         lower bound of the input range
	 * @param maxVal         upper bound of the input range; must be greater than {@code minVal}
	 * @param outDim         output embedding dimensionality; must equal {@code projWeight} rows
	 * @param fourierWeights Fourier projection weights of shape {@code [fourierDim/2, 1]}
	 * @param projWeight     projection weight of shape {@code [outDim, fourierDim]}
	 */
	public NumberConditioner(double minVal, double maxVal, int outDim,
							 PackedCollection fourierWeights, PackedCollection projWeight) {
		this(minVal, maxVal, outDim, fourierWeights, projWeight, null);
	}

	/**
	 * Creates a number conditioner.
	 *
	 * @param minVal         lower bound of the input range
	 * @param maxVal         upper bound of the input range; must be greater than {@code minVal}
	 * @param outDim         output embedding dimensionality; must equal {@code projWeight} rows
	 * @param fourierWeights Fourier projection weights of shape {@code [fourierDim/2, 1]}
	 * @param projWeight     projection weight of shape {@code [outDim, fourierDim]}
	 * @param projBias       optional projection bias of shape {@code [outDim]}, or {@code null}
	 */
	public NumberConditioner(double minVal, double maxVal, int outDim,
							 PackedCollection fourierWeights, PackedCollection projWeight,
							 PackedCollection projBias) {
		this(minVal, maxVal, outDim, learnedFourierDim(fourierWeights), fourierWeights,
				0.0, 0.0, projWeight, projBias);
	}

	/**
	 * Creates a number conditioner whose Fourier features are the
	 * {@link #expoFourierFeatures(Producer, int, double, double) deterministic features} over a
	 * geometric frequency ladder rather than learned frequencies; the checkpoint then carries only
	 * the projection.
	 *
	 * @param minVal     lower bound of the input range
	 * @param maxVal     upper bound of the input range; must be greater than {@code minVal}
	 * @param outDim     output embedding dimensionality; must equal {@code projWeight} rows
	 * @param fourierDim number of Fourier feature components (an even count)
	 * @param minFreq    lowest frequency of the ladder
	 * @param maxFreq    highest frequency of the ladder
	 * @param projWeight projection weight of shape {@code [outDim, fourierDim]}
	 * @param projBias   optional projection bias of shape {@code [outDim]}, or {@code null}
	 * @return the conditioner
	 */
	public static NumberConditioner expo(double minVal, double maxVal, int outDim, int fourierDim,
										 double minFreq, double maxFreq,
										 PackedCollection projWeight, PackedCollection projBias) {
		return new NumberConditioner(minVal, maxVal, outDim, fourierDim, null,
				minFreq, maxFreq, projWeight, projBias);
	}

	/**
	 * The Fourier feature count implied by a learned frequency matrix of shape {@code [fourierDim/2, 1]}.
	 *
	 * @param fourierWeights the learned frequency matrix
	 * @return the feature count
	 */
	private static int learnedFourierDim(PackedCollection fourierWeights) {
		if (fourierWeights == null || fourierWeights.getShape().getDimensions() != 2
				|| fourierWeights.getShape().length(1) != 1) {
			throw new IllegalArgumentException("NumberConditioner fourierWeights must have shape [fourierDim/2, 1]");
		}

		return 2 * fourierWeights.getShape().length(0);
	}

	/**
	 * Canonical constructor. When {@code fourierWeights} is non-null the features are the
	 * {@link #fourierFeatures(int, int, Producer, Producer) projection} onto that learned matrix;
	 * otherwise they are the {@link #expoFourierFeatures(Producer, int, double, double) deterministic
	 * features} of the diffusion transformer's timestep, over the geometric ladder from {@code minFreq}
	 * to {@code maxFreq}. The {@code minFreq}/{@code maxFreq} arguments are ignored on the
	 * learned path (callers pass {@code 0.0, 0.0}), and {@code fourierWeights} is {@code null} only on
	 * the expo path.
	 *
	 * @param minVal         lower bound of the input range
	 * @param maxVal         upper bound of the input range; must be greater than {@code minVal}
	 * @param outDim         output embedding dimensionality; must equal {@code projWeight} rows
	 * @param fourier        number of Fourier feature components
	 * @param fourierWeights learned frequency matrix of shape {@code [fourier/2, 1]}, or {@code null}
	 *                       to build the expo ladder instead
	 * @param minFreq        lowest frequency of the expo ladder; ignored when {@code fourierWeights} is non-null
	 * @param maxFreq        highest frequency of the expo ladder; ignored when {@code fourierWeights} is non-null
	 * @param projWeight     projection weight of shape {@code [outDim, fourierDim]}
	 * @param projBias       optional projection bias of shape {@code [outDim]}, or {@code null}
	 */
	private NumberConditioner(double minVal, double maxVal, int outDim, int fourier,
							  PackedCollection fourierWeights, double minFreq, double maxFreq,
							  PackedCollection projWeight, PackedCollection projBias) {
		if (maxVal <= minVal) {
			throw new IllegalArgumentException("NumberConditioner maxVal must be greater than minVal");
		}

		if (outDim <= 0) {
			throw new IllegalArgumentException("NumberConditioner outDim must be positive");
		}

		if (fourier < 2 || fourier % 2 != 0) {
			throw new IllegalArgumentException("NumberConditioner Fourier features must be an even count, not " + fourier);
		}

		if (projWeight == null || projWeight.getShape().getDimensions() != 2) {
			throw new IllegalArgumentException("NumberConditioner projWeight must be a matrix");
		}

		if (projWeight.getShape().length(0) != outDim || projWeight.getShape().length(1) != fourier) {
			throw new IllegalArgumentException("NumberConditioner projWeight must have shape [outDim, fourierDim]");
		}

		if (projBias != null && projBias.getShape().getTotalSize() != outDim) {
			throw new IllegalArgumentException("NumberConditioner projBias must have outDim values");
		}

		this.minVal = minVal;
		this.maxVal = maxVal;
		this.outDim = outDim;
		this.features = fourierWeights == null
				? value -> expoFourierFeatures(value, fourier, minFreq, maxFreq)
				: value -> fourierFeatures(BATCH, fourier, value, cp(fourierWeights));
		this.projWeight = projWeight;
		this.projBias = projBias == null ? null : projBias.flatten();
	}

	/**
	 * Normalizes the input scalar onto {@code [0, 1]} relative to the configured range. The value is
	 * first clamped to {@code [minVal, maxVal]}. This is the only host-side arithmetic and operates on
	 * the scalar method argument at the pipeline boundary.
	 *
	 * @param value the raw input scalar
	 * @return the normalized scalar in {@code [0, 1]}
	 */
	public double normalize(double value) {
		double clamped = Math.max(minVal, Math.min(maxVal, value));
		return (clamped - minVal) / (maxVal - minVal);
	}

	/**
	 * Normalizes a scalar supplied as a producer onto {@code [0, 1]} relative to the configured
	 * range, clamping it to {@code [minVal, maxVal]} first, so a value that changes between runs
	 * is normalized by the compiled graph rather than by host arithmetic. Named for the range it
	 * maps onto, since {@code normalize} on a producer is vector normalization.
	 *
	 * @param value producer of the raw scalar, shape {@code [1, 1]}
	 * @return a producer of the normalized scalar, shape {@code [1, 1]}
	 */
	public CollectionProducer normalizeRange(Producer<PackedCollection> value) {
		CollectionProducer clamped = max(min(c(value), c(shape(BATCH, 1), maxVal)),
				c(shape(BATCH, 1), minVal));
		return clamped.subtract(c(shape(BATCH, 1), minVal)).divide(maxVal - minVal);
	}

	/**
	 * Produces the learned embedding of the given scalar as a {@code [1, outDim]} producer.
	 * <p>
	 * The scalar is normalized onto {@code [0, 1]}, expanded into Fourier features (over the learned
	 * frequencies or the fixed ladder) and projected to the embedding dimension. The result is a producer
	 * (not an evaluated collection), so it composes directly into a larger computation graph.
	 * </p>
	 *
	 * @param value the raw input scalar; clamped to {@code [minVal, maxVal]}
	 * @return a producer of the {@code [1, outDim]} embedding
	 */
	public CollectionProducer embed(double value) {
		return embed(c(shape(BATCH, 1), normalize(value)));
	}

	/**
	 * Produces the learned embedding of an already normalized scalar supplied as a producer, so a
	 * value that changes between runs can be a leaf of a compiled graph rather than a constant
	 * baked into it. The producer holds the value normalized onto {@code [0, 1]} as
	 * {@link #normalize(double)} does.
	 *
	 * @param normalized producer of the normalized scalar, shape {@code [1, 1]}
	 * @return a producer of the {@code [1, outDim]} embedding
	 */
	public CollectionProducer embed(Producer<PackedCollection> normalized) {
		CollectionProducer embedding = matmul(features.getResultant(normalized), cp(projWeight).transpose(1));

		if (projBias != null) {
			embedding = embedding.add(cp(projBias).reshape(shape(BATCH, outDim)));
		}

		return embedding;
	}

	/**
	 * Returns the embedding of the given scalar as a global-conditioning vector of shape
	 * {@code [1, outDim]}. This is the same computation as {@link #embed(double)}; the method names the
	 * global-conditioning consumption form for clarity at call sites that also use
	 * {@link #crossAttentionToken(double)}.
	 *
	 * @param value the raw input scalar; clamped to {@code [minVal, maxVal]}
	 * @return a producer of the {@code [1, outDim]} global-conditioning vector
	 */
	public CollectionProducer globalCond(double value) {
		return embed(value);
	}

	/**
	 * Returns the embedding of the given scalar shaped as a length-1 cross-attention sequence of shape
	 * {@code [1, 1, outDim]} — a single conditioning token. The values are identical to
	 * {@link #embed(double)} and {@link #globalCond(double)}; only the shape differs, so one learned
	 * embedding is routed to both the cross-attention and global-conditioning consumers.
	 *
	 * @param value the raw input scalar; clamped to {@code [minVal, maxVal]}
	 * @return a producer of the {@code [1, 1, outDim]} cross-attention token
	 */
	public CollectionProducer crossAttentionToken(double value) {
		TraversalPolicy tokenShape = shape(BATCH, 1, outDim);
		return embed(value).reshape(tokenShape);
	}

	/**
	 * Returns the output embedding dimensionality.
	 *
	 * @return the embedding dimension ({@code outDim})
	 */
	public int getOutputDim() {
		return outDim;
	}

	/**
	 * Returns the lower bound of the input range.
	 *
	 * @return {@code minVal}
	 */
	public double getMinVal() {
		return minVal;
	}

	/**
	 * Returns the upper bound of the input range.
	 *
	 * @return {@code maxVal}
	 */
	public double getMaxVal() {
		return maxVal;
	}
}
