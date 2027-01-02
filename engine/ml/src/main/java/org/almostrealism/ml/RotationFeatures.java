/*
 * Copyright 2025 Michael Murray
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

package org.almostrealism.ml;

import io.almostrealism.code.Precision;
import io.almostrealism.collect.CollectionExpression;
import io.almostrealism.collect.TraversableExpression;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.expression.Conditional;
import io.almostrealism.expression.Expression;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.PairFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.DefaultTraversableExpressionComputation;
import org.almostrealism.layers.CellularLayer;
import org.almostrealism.layers.LayerRoutingFeatures;
import org.almostrealism.ml.midi.HeadGroupConfig;

import java.util.List;
import java.util.function.Function;

/**
 * Provides Rotary Position Embedding (RoPE) implementations for transformer attention.
 *
 * <p>Rotary Position Embeddings encode positional information by rotating query and key
 * vectors in the complex plane. This approach was introduced in RoFormer and is now
 * widely used in models like Llama, Qwen, and Mistral for its advantages:</p>
 *
 * <ul>
 *   <li><strong>Relative positions:</strong> RoPE naturally encodes relative positions through rotation angles</li>
 *   <li><strong>No learned parameters:</strong> Position embeddings are computed from sinusoidal frequencies</li>
 *   <li><strong>Extrapolation:</strong> Can handle sequences longer than seen during training (with appropriate theta)</li>
 *   <li><strong>Efficiency:</strong> Applied only to Q/K, not to values or output projections</li>
 * </ul>
 *
 * <h2>RoPE Mathematics</h2>
 * <p>For a vector x at position p, RoPE applies rotation:</p>
 * <pre>
 * RoPE(x, p) = [x_0 * cos(p*theta_0) - x_1 * sin(p*theta_0),
 *              x_0 * sin(p*theta_0) + x_1 * cos(p*theta_0),
 *              x_2 * cos(p*theta_1) - x_3 * sin(p*theta_1),
 *              ...]
 * </pre>
 *
 * <p>Where theta_i = 1 / (base^(2i/d)) and base is typically 10000 (or 1000000 for extended context).</p>
 *
 * <h2>Key Methods</h2>
 * <ul>
 *   <li>{@link #ropeRotation} - Single-position rotation for autoregressive generation</li>
 *   <li>{@link #applyRotaryPositionEmbedding} - Full-sequence rotation for batch processing</li>
 *   <li>{@link #computeRotaryFreqs} - Precomputes frequency tensors from inverse frequencies</li>
 *   <li>{@link #rotaryAngles} - The {@code [seqLen, pairs]} angle table; a caller may supply its
 *       own table (axial positions, an unrotated row) to the angle-table overloads of
 *       {@link #applyRotaryPositionEmbedding}</li>
 * </ul>
 *
 * <h2>Usage Example (Autoregressive)</h2>
 * <pre>{@code
 * // Precompute frequency tensor
 * CollectionProducer freqCis = RotationFeatures.computeRopeFreqs(theta, headSize, seqLen);
 *
 * // In attention layer
 * keys.add(ropeRotation(shape(kvHeads, headSize/2, 2), freqCis, position));
 * queries.add(ropeRotation(shape(heads, headSize/2, 2), freqCis, position));
 * }</pre>
 *
 * <h2>Usage Example (Full Sequence)</h2>
 * <pre>{@code
 * // Precompute inverse frequencies once
 * PackedCollection invFreq = new PackedCollection(shape(dimHead / 2));
 * a(cp(invFreq.each()), computeInvFreq(dimHead, theta).each()).get().run();
 *
 * // Apply to full sequence
 * queries.add(applyRotaryPositionEmbedding(shape(batch, heads, seqLen, dimHead), invFreq));
 * keys.add(applyRotaryPositionEmbedding(shape(batch, heads, seqLen, dimHead), invFreq));
 * }</pre>
 *
 * <p>Like all {@code Features} interfaces, this is a mixin: a type that needs these
 * operations should <em>implement</em> this interface (the methods are stateless
 * {@code default} methods) rather than accept or hold a {@code Features} instance —
 * passing one around as an object defeats the purpose of the pattern.</p>
 *
 * @see AttentionFeatures
 * @see org.almostrealism.algebra.PairFeatures
 */
public interface RotationFeatures extends PairFeatures, LayerRoutingFeatures {

	/**
	 * Creates a RoPE rotation layer for single-position autoregressive attention using split-half format.
	 *
	 * <p>This method applies rotary embeddings at a specific position, suitable for
	 * token-by-token generation where only one position is processed at a time.</p>
	 *
	 * <p>Split-half format pairs elements as (x[i], x[i+headSize/2]) for rotation,
	 * which matches PyTorch's Qwen/Llama RoPE implementation:</p>
	 * <pre>
	 * output[i] = x[i] * cos[i] - x[i+headSize/2] * sin[i]
	 * output[i+headSize/2] = x[i+headSize/2] * cos[i] + x[i] * sin[i]
	 * </pre>
	 *
	 * <p>Input shape interpretation (heads, freqDim, 2):</p>
	 * <ul>
	 *   <li>When used with interleaved layout (legacy): dimension 2 is [even, odd] elements</li>
	 *   <li>When used with split-half layout: dimension 2 is [firstHalf, secondHalf] elements</li>
	 * </ul>
	 *
	 * <p><strong>IMPORTANT:</strong> For Qwen/Llama models, use with split-half reshape:
	 * {@code reshape(shape(kvDim), shape(kvHeads, 2, headSize/2))} followed by
	 * permutation to get (kvHeads, headSize/2, 2).</p>
	 *
	 * <p>The rotation is a single element-wise computation: element {@code idx} is component
	 * {@code k = idx % 2} of pair {@code f = (idx / 2) % freqDim}, combined with the other
	 * component of the same pair and the {@code [cos, sin]} entries of {@code f} in the row of
	 * {@code weights} selected by {@code position}. Every operand is read from the layer input,
	 * the frequency table or the position directly, never from an intermediate gather, so the
	 * layer compiles to one kernel per call; when {@code weights} is itself an element-wise
	 * computation (see {@link #computeRopeFreqs(int, CollectionProducer)}), only the row the
	 * rotation reads is computed.</p>
	 *
	 * <p><b>Rotation at an arbitrary position.</b> A precomputed table holds the angles of a fixed
	 * number of positions, so a position at or beyond its row count has no row to read. When
	 * {@code weights} is instead the one-dimensional {@code (headSize/2)} vector of inverse
	 * frequencies (see {@link #computeInvFreq(int, double)}), the angle of pair {@code f} is
	 * computed in the kernel as {@code position * invFreq[f]} and its cosine and sine taken there,
	 * so any non-negative position is rotated, with no table and no bound. At a position a table
	 * covers, the two forms apply the same rotation: the table built by
	 * {@link #computeRopeFreqs(int, CollectionProducer)} from the same inverse frequencies holds
	 * exactly {@code cos} and {@code sin} of the same product at that row. This is what lets a
	 * key/value-cache decode run past the length of any table: rotary attention scores depend only on
	 * the distance between query and key positions, so keys rotated once at their absolute positions
	 * remain correct however far the sequence runs.</p>
	 *
	 * @param shape Input shape (heads, headSize/2, 2) - last dimension is [x1, x2] pair
	 * @param weights Either the precomputed frequency tensor (seqLen, headSize/2, 2) containing
	 *                [cos, sin], indexed by position, or the inverse frequencies (headSize/2), from
	 *                which the angle at any position is computed
	 * @param position Producer that provides the current sequence position
	 * @param requirements Compute requirements for hardware acceleration
	 * @return CellularLayer that applies RoPE rotation
	 * @throws IllegalArgumentException if shape is not 3D or doesn't end with dimension 2, or if
	 *                                  {@code weights} is neither a table nor inverse frequencies
	 *                                  for {@code headSize/2} pairs
	 */
	default CellularLayer ropeRotation(TraversalPolicy shape, CollectionProducer weights,
									   Producer<PackedCollection> position,
									   ComputeRequirement... requirements) {
		if (shape.getDimensions() != 3 || shape.length(2) != 2)
			throw new IllegalArgumentException();

		int freqDim = shape.length(1);
		boolean tabulated = isRopeTable(weights, freqDim);
		TraversalPolicy outputShape = shape.traverseEach();

		return layer("ropeRotation", shape, shape, input ->
				new DefaultTraversableExpressionComputation("ropeRotation", outputShape, true,
						args -> CollectionExpression.create(outputShape, idx -> {
							Expression<?> k = idx.imod(2);
							Expression<?> f = idx.divide(2).imod(freqDim);
							return rotateRopePair(args, tabulated, freqDim, f, k,
									idx, idx.add(1).subtract(k.multiply(2)));
						}),
						input, weights, position),
				List.of(), requirements);
	}

	/**
	 * Creates a RoPE rotation layer for single-position autoregressive attention that reads and
	 * writes the per-head layout directly: {@code (1, heads * headSize)} in, {@code (heads, headSize)}
	 * out, with element {@code i} of each head paired with element {@code i + headSize / 2}.
	 *
	 * <p>This is exactly the rotation {@link #ropeRotation} applies between the split-half gather of
	 * {@link AttentionFeatures#reshapeToSplitHalfRope} and the merge of
	 * {@link AttentionFeatures#reshapeFromSplitHalfRope}:</p>
	 * <pre>
	 * output[h, i]            = x[h, i] * cos[i] - x[h, i + headSize/2] * sin[i]
	 * output[h, i + headSize/2] = x[h, i + headSize/2] * cos[i] + x[h, i] * sin[i]
	 * </pre>
	 * <p>Expressed as one element-wise computation over the per-head layout, the two permutations
	 * become index arithmetic on the input rather than layers of their own, so the rotation of a
	 * query or key compiles to one kernel instead of three.</p>
	 *
	 * @param heads        the number of heads
	 * @param headSize     the size of each head, which must be even
	 * @param weights      either the precomputed {@code (seqLen, headSize/2, 2)} table of
	 *                     {@code [cos, sin]} pairs, indexed by position, or the {@code (headSize/2)}
	 *                     inverse frequencies, from which the angle at any position is computed
	 * @param position     producer of the current sequence position
	 * @param requirements compute requirements for hardware acceleration
	 * @return CellularLayer that applies the rotation in the per-head layout
	 * @throws IllegalArgumentException if {@code heads} is not positive, {@code headSize} is not a
	 *                                  positive even number, or {@code weights} is neither a table
	 *                                  nor inverse frequencies for {@code headSize/2} pairs
	 */
	default CellularLayer splitHalfRopeRotation(int heads, int headSize, CollectionProducer weights,
												Producer<PackedCollection> position,
												ComputeRequirement... requirements) {
		if (heads <= 0 || headSize <= 0 || headSize % 2 != 0) {
			throw new IllegalArgumentException("Expected a positive number of heads and a positive even head size, got "
					+ heads + " heads of " + headSize);
		}

		int freqDim = headSize / 2;
		boolean tabulated = isRopeTable(weights, freqDim);
		TraversalPolicy inputShape = shape(1, heads * headSize);
		TraversalPolicy outputShape = shape(heads, headSize);
		TraversalPolicy elements = outputShape.traverseEach();

		return layer("splitHalfRopeRotation", inputShape, outputShape, input ->
				new DefaultTraversableExpressionComputation("splitHalfRopeRotation", elements, true,
						args -> CollectionExpression.create(elements, idx -> {
							Expression<?> within = idx.imod(headSize);
							Expression<?> half = within.divide(freqDim);
							return rotateRopePair(args, tabulated, freqDim, within.imod(freqDim), half,
									idx, idx.add(freqDim).subtract(half.multiply(headSize)));
						}),
						input, weights, position),
				List.of(), requirements);
	}

	/**
	 * Returns whether the given rotary weights are a {@code (seqLen, freqDim, 2)} table of
	 * {@code [cos, sin]} pairs rather than the {@code (freqDim)} inverse frequencies.
	 *
	 * @param weights the rotary weights
	 * @param freqDim the number of rotated pairs per head
	 * @return true for a table, false for inverse frequencies
	 * @throws IllegalArgumentException if {@code weights} is neither
	 */
	private boolean isRopeTable(CollectionProducer weights, int freqDim) {
		TraversalPolicy weightsShape = weights.getShape();
		boolean tabulated = weightsShape.getDimensions() == 3;
		if (tabulated && (weightsShape.length(2) != 2 || weightsShape.length(1) != freqDim)) {
			throw new IllegalArgumentException("Expected a (seqLen, " + freqDim + ", 2) frequency table, got "
					+ weightsShape);
		} else if (!tabulated && (weightsShape.getDimensions() != 1 || weightsShape.getTotalSize() != freqDim)) {
			throw new IllegalArgumentException("Expected a (seqLen, " + freqDim + ", 2) frequency table or ("
					+ freqDim + ") inverse frequencies, got " + weightsShape);
		}

		return tabulated;
	}

	/**
	 * Returns one element of a rotated pair, for the single-position rotations whose arguments are
	 * the input ({@code args[1]}), the rotary weights ({@code args[2]}) and the position
	 * ({@code args[3]}). The pair {@code f} is rotated by its angle at the position, read from the
	 * table row selected by the position or computed from the inverse frequency of {@code f}; the
	 * first component of the pair ({@code component} zero) becomes {@code x cos - partner sin} and
	 * the second {@code x cos + partner sin}.
	 *
	 * @param args      the arguments of the rotation computation
	 * @param tabulated whether the rotary weights are a table rather than inverse frequencies
	 * @param freqDim   the number of rotated pairs per head
	 * @param f         the index of the pair
	 * @param component which component of the pair the element is, zero or one
	 * @param element   the input index of the element
	 * @param partner   the input index of the other component of the pair
	 * @return the rotated value of the element
	 */
	private Expression<?> rotateRopePair(TraversableExpression[] args, boolean tabulated, int freqDim,
										 Expression<?> f, Expression<?> component,
										 Expression<?> element, Expression<?> partner) {
		Expression<? extends Number> cos;
		Expression<? extends Number> sin;
		if (tabulated) {
			Expression<?> row = args[3].getValueAt(e(0)).toInt().multiply(freqDim * 2);
			Expression<?> cosIdx = row.add(f.multiply(2));
			cos = args[2].getValueAt(cosIdx);
			sin = args[2].getValueAt(cosIdx.add(1));
		} else {
			Expression<? extends Number> angle =
					args[3].getValueAt(e(0)).multiply(args[2].getValueAt(f));
			cos = angle.cos();
			sin = angle.sin();
		}

		Expression<? extends Number> xCos = args[1].getValueAt(element).multiply(cos);
		Expression<? extends Number> partnerSin = args[1].getValueAt(partner).multiply(sin);
		return Conditional.of(component.eq(0), xCos.subtract(partnerSin), xCos.add(partnerSin));
	}

	/**
	 * Precomputes a RoPE frequency tensor (freqCis) for autoregressive single-position attention.
	 *
	 * <p>Computes cos and sin values for all positions in [0, seqLen) using the given theta
	 * as the RoPE base frequency:</p>
	 * <pre>
	 * invFreq[i] = 1.0 / theta^(2*i / headDim)
	 * angle      = position * invFreq[i]
	 * freqCis[pos, i, 0] = cos(angle)
	 * freqCis[pos, i, 1] = sin(angle)
	 * </pre>
	 *
	 * @param theta   RoPE base frequency (e.g., 10000 for Llama, 1000000 for Qwen3)
	 * @param headDim per-head dimension
	 * @param seqLen  maximum sequence length to precompute
	 * @return frequency tensor of shape (seqLen, headDim/2, 2) with [cos, sin] pairs
	 * @throws IllegalArgumentException for any {@code headDim} or {@code theta} that
	 *                                  {@link #computeInvFreq(int, double)} rejects
	 */
	static CollectionProducer computeRopeFreqs(double theta, int headDim, int seqLen) {
		RotationFeatures rf = new RotationFeatures() {};
		return rf.computeRopeFreqs(seqLen, rf.computeInvFreq(headDim, theta));
	}

	/**
	 * Precomputes a RoPE frequency tensor (freqCis) for autoregressive single-position attention
	 * from already-computed inverse frequencies, rather than from a base frequency.
	 *
	 * <p>This is the single-position counterpart of {@link #computeRotaryFreqs(int, PackedCollection)}
	 * (which produces the duplicated-angle layout the full-sequence rotation consumes): it produces
	 * the {@code [cos, sin]} pairs the cached {@link #ropeRotation} indexes by position. The rotation
	 * applied at position {@code p} is therefore identical to the one the full-sequence
	 * {@link #applyRotaryPositionEmbedding(CollectionProducer, PackedCollection) rotation} applies at
	 * row {@code p} of the same {@code invFreq}, so a single-position decode and a full-sequence
	 * forward over the same inverse frequencies agree. The static {@link #computeRopeFreqs(double,
	 * int, int)} overload delegates here after deriving the inverse frequencies from a base.</p>
	 *
	 * <pre>
	 * angle              = position * invFreq[i]
	 * freqCis[pos, i, 0] = cos(angle)
	 * freqCis[pos, i, 1] = sin(angle)
	 * </pre>
	 *
	 * @param seqLen  maximum sequence length to precompute
	 * @param invFreq inverse frequencies, shape {@code (headDim / 2)}, one per rotated feature pair
	 * @return frequency tensor of shape {@code (seqLen, headDim / 2, 2)} with {@code [cos, sin]} pairs
	 */
	default CollectionProducer computeRopeFreqs(int seqLen, PackedCollection invFreq) {
		return computeRopeFreqs(seqLen, cp(invFreq));
	}

	/**
	 * Precomputes a RoPE frequency tensor (freqCis) from a producer of inverse frequencies; the
	 * {@link #computeRopeFreqs(int, PackedCollection) stored-weight} and
	 * {@link #computeRopeFreqs(double, int, int) base-frequency} overloads both route here, so the
	 * frequency layout is defined once.
	 *
	 * <p>The single most important property of this method is that it must build its result with
	 * {@link CollectionProducer} operations, never a Java loop that writes elements with
	 * {@code setMem}: a Java loop hides the computation from the native compiler (losing hardware
	 * acceleration and kernel fusion) and from automatic differentiation (gradients cannot flow
	 * through {@code setMem}). It has been reverted to Java math before; the graph below is the only
	 * acceptable implementation.</p>
	 *
	 * <p>Each element is one function of its own angle, {@code pos * invFreq[f]}, so the table is a
	 * single element-wise computation rather than a concatenation of a cosine and a sine table. A
	 * consumer that reads one row, as the single-position {@link #ropeRotation} does, embeds it and
	 * computes that row inline instead of evaluating the whole table on every call.</p>
	 *
	 * @param seqLen  maximum sequence length to precompute
	 * @param invFreq producer of the inverse frequencies, shape {@code (headDim / 2)}
	 * @return frequency tensor of shape {@code (seqLen, headDim / 2, 2)} with {@code [cos, sin]} pairs
	 */
	default CollectionProducer computeRopeFreqs(int seqLen, CollectionProducer invFreq) {
		int freqDim = invFreq.getShape().getTotalSize();
		TraversalPolicy shape = shape(seqLen, freqDim, 2);

		return new DefaultTraversableExpressionComputation("ropeFrequencies", shape, true,
				args -> CollectionExpression.create(shape, idx -> {
					Expression<? extends Number> angle = idx.divide(2 * freqDim)
							.multiply(args[1].getValueAt(idx.divide(2).imod(freqDim)));
					return Conditional.of(idx.imod(2).eq(0), angle.cos(), angle.sin());
				}),
				invFreq.reshape(shape(freqDim)));
	}

	/**
	 * Computes the RoPE inverse frequencies for full rotary embedding of a head:
	 * {@code invFreq[i] = theta^(-2i / dimHead)} for {@code i} in {@code [0, dimHead / 2)},
	 * evaluated as {@code exp(-2i * ln(theta) / dimHead)}. Passed to
	 * {@link #applyRotaryPositionEmbedding}, these rotate all {@code dimHead} dimensions of each
	 * head (a shorter array rotates only a leading part of each head).
	 *
	 * <p>The table is the {@link #sinusoidalFrequencies(Producer, int, double, double) frequency
	 * ladder} of sinusoidal encodings with no frequency shift and a maximum period of
	 * {@code theta}, so RoPE and the sinusoidal position tables build one computation. Rotary
	 * embeddings such as {@link org.almostrealism.ml.midi.FundamentalMusicEmbedding} use this
	 * method rather than repeating the formula. Like {@link #computeRopeFreqs(int, CollectionProducer)}, it must build
	 * its result with {@link CollectionProducer} operations, never a Java loop feeding a constant
	 * collection: that would hide the table from the native compiler and from automatic
	 * differentiation.</p>
	 *
	 * @param dimHead per-head dimension
	 * @param theta   RoPE base frequency (e.g., 10000 for Llama, 1000000 for Qwen3)
	 * @return the inverse frequencies, shape {@code (dimHead / 2)}
	 * @throws IllegalArgumentException if {@code dimHead} is not positive and even, so that the
	 *                                  frequencies could not rotate the whole head, or if
	 *                                  {@code theta} is not a finite positive number, for which
	 *                                  the inverse frequencies would be {@code NaN}, or is so far
	 *                                  below one that the largest inverse frequency,
	 *                                  {@code theta^(-(dimHead - 2) / dimHead)}, would overflow
	 *                                  single precision to infinity (and the rotation angles to
	 *                                  {@code NaN}), or so far above one that the smallest inverse
	 *                                  frequency, the same power, would fall below the smallest
	 *                                  normal single-precision value (and be flushed to zero,
	 *                                  leaving that part of the head unrotated)
	 */
	default CollectionProducer computeInvFreq(int dimHead, double theta) {
		if (dimHead <= 0 || dimHead % 2 != 0) {
			throw new IllegalArgumentException("Full rotary embedding needs a positive even head dimension, not " +
					dimHead);
		}

		if (!(theta > 0) || Double.isInfinite(theta)) {
			throw new IllegalArgumentException("RoPE base must be finite and positive, not " + theta);
		}

		double extremeExponent = -2.0 * (dimHead / 2 - 1) * Math.log(theta) / dimHead;
		if (extremeExponent > Math.log(-Precision.FP32.minValue())) {
			throw new IllegalArgumentException("RoPE base " + theta + " gives inverse frequencies up to e^" +
					extremeExponent + ", which overflow single precision for head dimension " + dimHead);
		}

		if (extremeExponent < Math.log(Float.MIN_NORMAL)) {
			throw new IllegalArgumentException("RoPE base " + theta + " gives inverse frequencies down to e^" +
					extremeExponent + ", which underflow single precision for head dimension " + dimHead);
		}

		return sinusoidalFrequencies(integers(0, dimHead / 2), dimHead, 0.0, theta);
	}

	/**
	 * Computes the inverse frequencies of YaRN context extension (Peng et al., "YaRN: Efficient
	 * Context Window Extension of Large Language Models"): the RoPE inverse frequencies of
	 * {@link #computeInvFreq(int, double)}, with each pair's frequency interpolated between its
	 * original value and that value divided by {@code factor}, by how many turns the pair makes
	 * over the original context.
	 *
	 * <p>Pair {@code i} completes {@code originalContext * invFreq[i] / (2 pi)} turns over the
	 * original context. Pairs completing more than {@code betaFast} turns keep their frequency
	 * (extrapolation), pairs completing fewer than {@code betaSlow} have it divided by
	 * {@code factor} (interpolation), and those between move linearly from one to the other:</p>
	 * <pre>
	 * low    = (d / 2) ln(originalContext / (2 pi betaFast)) / ln(theta)
	 * high   = (d / 2) ln(originalContext / (2 pi betaSlow)) / ln(theta)
	 * ramp_i = clamp((i - low) / (high - low), 0, 1)
	 * inv_i  = invFreq_i (1 - ramp_i) + (invFreq_i / factor) ramp_i
	 * </pre>
	 * <p>As in the reference YaRN implementation (with no truncation of the bounds), {@code low} is
	 * raised to at least zero and {@code high} lowered to at most {@code d - 1} before the ramp is
	 * built, and when the two coincide {@code high} is moved up by {@code 0.001} so that the ramp
	 * remains a step rather than a division by zero.</p>
	 * <p>With {@code factor} one the result is {@link #computeInvFreq(int, double)}. The attention
	 * scaling YaRN pairs with these frequencies is {@link #yarnConcentration(double)}.</p>
	 *
	 * @param dimHead         per-head dimension
	 * @param theta           RoPE base frequency
	 * @param factor          context extension factor, at least one
	 * @param originalContext the context length the model was first trained on
	 * @param betaFast        turns above which a pair keeps its frequency
	 * @param betaSlow        turns below which a pair's frequency is fully interpolated
	 * @return the inverse frequencies, shape {@code (dimHead / 2)}
	 * @throws IllegalArgumentException if {@code factor} is below one, {@code originalContext} is
	 *                                  not positive, {@code betaFast} is not above
	 *                                  {@code betaSlow}, {@code betaSlow} is not positive,
	 *                                  {@code theta} is not above one (the bounds divide by its
	 *                                  logarithm), or {@link #computeInvFreq} rejects the head
	 *                                  dimension or base
	 */
	default CollectionProducer computeYarnInvFreq(int dimHead, double theta, double factor,
												  int originalContext, double betaFast, double betaSlow) {
		if (!(factor >= 1.0) || originalContext <= 0 || !(betaFast > betaSlow) || !(betaSlow > 0)) {
			throw new IllegalArgumentException("YaRN needs a factor of at least one, a positive original"
					+ " context and betaFast > betaSlow > 0, not factor " + factor + ", context "
					+ originalContext + ", betaFast " + betaFast + ", betaSlow " + betaSlow);
		}

		if (!(theta > 1.0)) {
			throw new IllegalArgumentException("YaRN needs a RoPE base above one, not " + theta);
		}

		double half = dimHead / 2.0;
		double low = Math.max(0.0,
				half * Math.log(originalContext / (2 * Math.PI * betaFast)) / Math.log(theta));
		double high = Math.min(dimHead - 1.0,
				half * Math.log(originalContext / (2 * Math.PI * betaSlow)) / Math.log(theta));
		if (high == low) high += 0.001;

		CollectionProducer ramp = bound(integers(0, dimHead / 2).add(-low).multiply(1.0 / (high - low)),
				0.0, 1.0);
		return computeInvFreq(dimHead, theta).multiply(ramp.multiply(1.0 / factor - 1.0).add(1.0));
	}

	/**
	 * Returns the YaRN attention scaling for a context extension factor, {@code 0.1 ln(factor) + 1}
	 * (one for a factor of one). Multiplying the rotary cosines and sines by it scales every query
	 * and key, and so every attention logit by its square, which is how YaRN keeps the entropy of
	 * attention over the extended context close to what it was over the original one.
	 *
	 * @param factor context extension factor, at least one
	 * @return the scaling of the rotated queries and keys
	 */
	default double yarnConcentration(double factor) {
		return factor <= 1.0 ? 1.0 : 0.1 * Math.log(factor) + 1.0;
	}

	/**
	 * Precomputes the rotary table of YaRN context extension: the {@code [cos, sin]} table of
	 * {@link #computeRopeFreqs(int, CollectionProducer)} over {@link #computeYarnInvFreq}, with
	 * every entry multiplied by {@link #yarnConcentration(double)}, so the rotation that reads it
	 * also applies YaRN's attention scaling to the rotated queries and keys.
	 *
	 * @param seqLen          the number of positions the table covers
	 * @param dimHead         per-head dimension
	 * @param theta           RoPE base frequency
	 * @param factor          context extension factor, at least one
	 * @param originalContext the context length the model was first trained on
	 * @param betaFast        turns above which a pair keeps its frequency
	 * @param betaSlow        turns below which a pair's frequency is fully interpolated
	 * @return the table, shape {@code (seqLen, dimHead / 2, 2)}
	 */
	default CollectionProducer computeYarnRopeFreqs(int seqLen, int dimHead, double theta, double factor,
													int originalContext, double betaFast, double betaSlow) {
		return computeRopeFreqs(seqLen,
				computeYarnInvFreq(dimHead, theta, factor, originalContext, betaFast, betaSlow))
				.multiply(yarnConcentration(factor));
	}

	/**
	 * Computes rotary frequency tensor from inverse frequencies for full-sequence RoPE.
	 *
	 * <p>This precomputes position * inv_freq for all positions, producing a tensor
	 * that can be used with {@link #applyRotaryPositionEmbedding} for batch processing.</p>
	 *
	 * @param seqLen Maximum sequence length to compute frequencies for
	 * @param invFreq Inverse frequency tensor of shape (dimHead/4)
	 * @return Frequency tensor of shape (seqLen, dimHead/2) ready for cos/sin computation
	 */
	default CollectionProducer computeRotaryFreqs(int seqLen, PackedCollection invFreq) {
		CollectionProducer angles = rotaryAngles(seqLen, invFreq);
		// Duplicate along axis 1: (seqLen, freqDim) -> (seqLen, 2*freqDim)
		return concat(1, angles, angles);
	}

	/**
	 * The rotation angle of every rotated feature pair at every position of a sequence whose
	 * position is its index: {@code angles[p, i] = p * invFreq[i]}, the outer product of the
	 * positions {@code [0, seqLen)} with the inverse frequencies. This is the angle table
	 * {@link #applyRotaryPositionEmbedding(CollectionProducer, CollectionProducer)} rotates by.
	 *
	 * @param seqLen  the number of positions
	 * @param invFreq the inverse frequencies, one per rotated feature pair
	 * @return the angles, shape {@code (seqLen, invFreq.length)}
	 */
	default CollectionProducer rotaryAngles(int seqLen, PackedCollection invFreq) {
		return rotaryAngles(seqLen, cp(invFreq));
	}

	/**
	 * The rotation angle of every rotated feature pair at every position, from a producer of the
	 * inverse frequencies (such as {@link #computeInvFreq(int, double)}): the producer form of
	 * {@link #rotaryAngles(int, PackedCollection)}, which delegates here.
	 *
	 * @param seqLen  the number of positions
	 * @param invFreq the inverse frequencies, one per rotated feature pair
	 * @return the angles, shape {@code (seqLen, invFreq.length)}
	 */
	default CollectionProducer rotaryAngles(int seqLen, CollectionProducer invFreq) {
		int freqDim = invFreq.getShape().getTotalSize();
		// Outer product: positions (seqLen,1) x invFreq (1,freqDim) -> (seqLen, freqDim)
		CollectionProducer positions = integers(0, seqLen).reshape(shape(seqLen, 1));
		return matmul(positions, invFreq.reshape(shape(1, freqDim)));
	}

	/**
	 * Creates a function that applies rotary position embedding to any compatible input shape.
	 *
	 * @param invFreq Inverse frequency tensor for computing rotations
	 * @return Function mapping input shape to a CellularLayer that applies RoPE
	 */
	default Function<TraversalPolicy, CellularLayer> applyRotaryPositionEmbedding(PackedCollection invFreq) {
		return inputShape -> applyRotaryPositionEmbedding(inputShape, invFreq);
	}

	/**
	 * Applies rotary positional embedding to a full sequence input.
	 *
	 * <p>This method applies RoPE to all positions in a sequence simultaneously,
	 * suitable for batch processing or full-sequence attention. The rotation is applied
	 * only to the first {@code rotaryDim} dimensions; remaining dimensions pass through unchanged.</p>
	 *
	 * <p>Implementation:</p>
	 * <ol>
	 *   <li>Precomputes frequency tensor from invFreq for all positions</li>
	 *   <li>Expands frequencies to match batch and head dimensions</li>
	 *   <li>Applies rotation: x * cos(freqs) + rotate_half(x) * sin(freqs)</li>
	 *   <li>Concatenates rotated and non-rotated portions</li>
	 * </ol>
	 *
	 * @param inputShape Shape (batchSize, heads, seqLen, dimHead)
	 * @param invFreq Inverse frequency tensor of shape (dimHead/4)
	 * @return CellularLayer that applies RoPE to the input
	 * @throws IllegalArgumentException if inputShape is not 4-dimensional
	 */
	default CellularLayer applyRotaryPositionEmbedding(TraversalPolicy inputShape, PackedCollection invFreq) {
		if (inputShape.getDimensions() != 4) {
			throw new IllegalArgumentException("Expected 4D input for sequence rotary embedding");
		}

		return layer("sequenceRotaryEmbedding", inputShape, inputShape,
				input -> applyRotaryPositionEmbedding(c(input), invFreq), List.of());
	}

	/**
	 * Applies rotary positional embedding to a full sequence by an explicit angle table, as a
	 * layer: the {@link CellularLayer} form of
	 * {@link #applyRotaryPositionEmbedding(CollectionProducer, CollectionProducer)}.
	 *
	 * @param inputShape shape {@code (batchSize, heads, seqLen, dimHead)}
	 * @param angles     the angle of every rotated pair at every position, shape
	 *                   {@code (seqLen, rotatedPairs)}
	 * @return the layer applying the rotation
	 * @throws IllegalArgumentException if {@code inputShape} is not 4-dimensional
	 */
	default CellularLayer applyRotaryPositionEmbedding(TraversalPolicy inputShape, CollectionProducer angles) {
		if (inputShape.getDimensions() != 4) {
			throw new IllegalArgumentException("Expected 4D input for sequence rotary embedding");
		}

		return layer("sequenceRotaryEmbedding", inputShape, inputShape,
				input -> applyRotaryPositionEmbedding(c(input), angles), List.of());
	}

	/**
	 * Applies rotary positional embedding to a full sequence, returning a {@link CollectionProducer}
	 * rather than a {@link CellularLayer}.
	 *
	 * <p>This is the producer-level form of {@link #applyRotaryPositionEmbedding(TraversalPolicy,
	 * PackedCollection)}: it builds the same rotation graph (rotate the first {@code rotaryDim}
	 * feature dimensions, pass the remainder through unchanged) but composes directly into a larger
	 * {@link CollectionProducer} computation without an intervening {@link CellularLayer}. The
	 * {@link CellularLayer} overload delegates here, so the two implementations cannot drift. It is
	 * used by attention variants (such as the learned-resampling transformer block) that build their
	 * query/key rotation inline rather than as a standalone layer.</p>
	 *
	 * @param input   input of shape {@code (batchSize, heads, seqLen, dimHead)}
	 * @param invFreq inverse frequency tensor; {@code rotaryDim = 2 * invFreq.length}
	 * @return the rotated sequence, with the same shape as {@code input}
	 * @throws IllegalArgumentException if {@code input} is not 4-dimensional or {@code rotaryDim}
	 *                                  exceeds {@code dimHead}
	 */
	default CollectionProducer applyRotaryPositionEmbedding(CollectionProducer input, PackedCollection invFreq) {
		TraversalPolicy inputShape = input.getShape();
		if (inputShape.getDimensions() != 4) {
			throw new IllegalArgumentException("Expected 4D input for sequence rotary embedding");
		}

		return applyRotaryPositionEmbedding(input, rotaryAngles(inputShape.length(2), invFreq));
	}

	/**
	 * Applies rotary positional embedding to a full sequence, rotating each position by its own
	 * row of an explicit angle table rather than by its index times a set of inverse frequencies.
	 * Row {@code p} of {@code angles} holds the angle of every rotated feature pair of position
	 * {@code p}: feature {@code i} is rotated with feature {@code i + n} (the split-half pairing)
	 * by {@code angles[p, i]}, for the {@code n} columns of the table, and the features beyond
	 * {@code 2n} pass through unchanged.
	 *
	 * <p>The index-position rotation of {@link #applyRotaryPositionEmbedding(CollectionProducer,
	 * PackedCollection)} is the special case {@code angles = }{@link #rotaryAngles}, and delegates
	 * here. An explicit table expresses the other position schemes: a two-dimensional (axial)
	 * rotary embedding, whose angles mix a row and a column coordinate, or a sequence whose
	 * leading prefix tokens are not rotated (an all-zero row rotates by nothing).</p>
	 *
	 * @param input  input of shape {@code (batchSize, heads, seqLen, dimHead)}
	 * @param angles the angles, shape {@code (seqLen, n)} with {@code 2n <= dimHead}
	 * @return the rotated sequence, with the same shape as {@code input}
	 * @throws IllegalArgumentException if {@code input} is not 4-dimensional, the table does not
	 *                                  have one row per position, or it rotates more features
	 *                                  than a head holds
	 */
	default CollectionProducer applyRotaryPositionEmbedding(CollectionProducer input, CollectionProducer angles) {
		TraversalPolicy inputShape = input.getShape();
		if (inputShape.getDimensions() != 4) {
			throw new IllegalArgumentException("Expected 4D input for sequence rotary embedding");
		}

		int batchSize = inputShape.length(0);
		int heads = inputShape.length(1);
		int seqLen = inputShape.length(2);
		int dimHead = inputShape.length(3);

		if (angles.getShape().getDimensions() != 2 || angles.getShape().length(0) != seqLen) {
			throw new IllegalArgumentException("Rotary angle table " + angles.getShape()
					+ " does not hold one row for each of the " + seqLen + " positions");
		}

		CollectionProducer freqs = concat(1, angles, angles);
		int rotaryDim = freqs.getShape().length(1);
		if (rotaryDim > dimHead) {
			throw new IllegalArgumentException("rotaryDim " + rotaryDim + " exceeds dimHead " + dimHead);
		}

		// Rotate the first rotaryDim feature dimensions.
		CollectionProducer rotaryPart =
				input.subset(shape(batchSize, heads, seqLen, rotaryDim), 0, 0, 0, 0);
		CollectionProducer rotated =
				applyRotaryTransform(rotaryPart, freqs, batchSize, heads, seqLen, rotaryDim);

		if (rotaryDim == dimHead) {
			return rotated;
		}

		// Pass the remaining (non-rotary) dimensions through unchanged.
		CollectionProducer nonRotaryPart =
				input.subset(shape(batchSize, heads, seqLen, dimHead - rotaryDim), 0, 0, 0, rotaryDim);
		return concat(3, rotated, nonRotaryPart);
	}

	/**
	 * Applies the rotary transform to an input tensor.
	 *
	 * <p>This implements the core RoPE formula:
	 * output = input * cos(freqs) + rotate_half(input) * sin(freqs)</p>
	 *
	 * @param input Input tensor (batchSize, heads, seqLen, rotaryDim)
	 * @param freqs Frequency tensor (seqLen, rotaryDim)
	 * @param batchSize Batch dimension
	 * @param heads Number of attention heads
	 * @param seqLen Sequence length
	 * @param rotaryDim Dimension to apply rotation (typically dimHead/2)
	 * @return Rotated tensor with same shape as input
	 */
	default CollectionProducer applyRotaryTransform(
			CollectionProducer input,
			CollectionProducer freqs,
			int batchSize, int heads, int seqLen, int rotaryDim) {
	
		// Validate input shapes
		if (input.getShape().getDimensions() != 4) {
			throw new IllegalArgumentException("Input must have 4 dimensions, got: " + input.getShape());
		}
	
		if (input.getShape().length(0) != batchSize || input.getShape().length(1) != heads ||
			input.getShape().length(2) != seqLen || input.getShape().length(3) != rotaryDim) {
			throw new IllegalArgumentException("Input shape " + input.getShape() +
				" doesn't match expected (" + batchSize + ", " + heads + ", " + seqLen + ", " + rotaryDim + ")");
		}

		// Expand freqs from (seqLen, rotaryDim) to (batchSize, heads, seqLen, rotaryDim)
		CollectionProducer expandedFreqs = freqs
				.repeat(0, batchSize)    // (batchSize, seqLen, rotaryDim)
				.repeat(1, heads);       // (batchSize, heads, seqLen, rotaryDim)

		CollectionProducer cosFreqs = cos(expandedFreqs);
		CollectionProducer sinFreqs = sin(expandedFreqs);

		CollectionProducer rotateHalfInput =
				rotateHalf(input, batchSize, heads, seqLen, rotaryDim);

		// input * cos(freqs) + rotate_half(input) * sin(freqs)
		return input.multiply(cosFreqs).add(rotateHalfInput.multiply(sinFreqs));
	}

	/**
	 * Rotates the input tensor by swapping and negating halves.
	 *
	 * <p>For input [..., d], returns [..., -x2, x1] where:</p>
	 * <ul>
	 *   <li>x1 is the first half: input[..., 0:d/2]</li>
	 *   <li>x2 is the second half: input[..., d/2:d]</li>
	 * </ul>
	 *
	 * <p>This is the "rotate_half" operation from the original RoPE implementation,
	 * used to compute the imaginary component of the complex rotation.</p>
	 *
	 * @param input Input tensor (batchSize, heads, seqLen, rotaryDim)
	 * @param batchSize Batch dimension
	 * @param heads Number of attention heads
	 * @param seqLen Sequence length
	 * @param rotaryDim Dimension being rotated (must be even)
	 * @return Tensor with halves swapped and first half negated
	 */
	default CollectionProducer rotateHalf(
			CollectionProducer input,
			int batchSize, int heads, int seqLen, int rotaryDim) {
		int halfDim = rotaryDim / 2;
		
		// Extract first half (x1)
		CollectionProducer x1 =
				input.subset(shape(batchSize, heads, seqLen, halfDim),
						0, 0, 0, 0);
		
		// Extract second half (x2)
		CollectionProducer x2 =
				input.subset(shape(batchSize, heads, seqLen, halfDim),
						0, 0, 0, halfDim);
		
		// Return concatenation of [-x2, x1] along dimension 3
		return concat(3, x2.minus(), x1);
	}

	/**
	 * Creates a layer that applies per-head-group rotary position embedding
	 * for Multidimensional Relative Attention (MRA).
	 *
	 * <p>Unlike standard {@link #ropeRotation}, which applies the same rotation to all heads,
	 * this method partitions heads into groups and applies per-group RoPE with different
	 * precomputed frequencies and position values. All group frequency tables are combined
	 * into a single tensor, and per-head position routing is handled via masked summation
	 * of group positions.</p>
	 *
	 * @param totalHeads  total number of heads being rotated
	 * @param headSize    per-head dimension
	 * @param headsInGroup number of heads per group for this call
	 * @param headGroups  per-group RoPE configuration
	 * @param requirements compute requirements
	 * @return layer applying MRA rotary embedding
	 */
	default CellularLayer mraRopeRotation(int totalHeads, int headSize,
										  int[] headsInGroup,
										  HeadGroupConfig[] headGroups,
										  ComputeRequirement... requirements) {
		int freqDim = headSize / 2;
		int numGroups = headGroups.length;
		TraversalPolicy inputShape = shape(totalHeads, freqDim, 2);
		int totalHeadFreq = totalHeads * freqDim;
		int weightsFreqSize = freqDim * 2;
		int outputSize = totalHeads * freqDim * 2;

		int[] headOffsets = new int[numGroups + 1];
		for (int g = 0; g < numGroups; g++) {
			headOffsets[g + 1] = headOffsets[g] + headsInGroup[g];
		}

		return layer("mraRopeRotation", inputShape, inputShape, input -> {
			CollectionProducer indices = integers(0, totalHeadFreq);

			// Gather cos/sin for each group separately and combine with group membership masks.
			// Each group's freqCis is a compact expression; avoiding a combined concat eliminates
			// the exponential kernel expression growth that occurs when multiple lazy freqCis
			// producers are concatenated and then inlined at every gather reference site.
			CollectionProducer totalCos = null;
			CollectionProducer totalSin = null;
			for (int g = 0; g < numGroups; g++) {
				int maskStart = headOffsets[g] * freqDim;
				int maskEnd = headOffsets[g + 1] * freqDim;

				CollectionProducer posOffset =
						c(headGroups[g].position).multiply(c((double) weightsFreqSize));
				CollectionProducer cosIdx =
						mod(indices, c((double) freqDim)).multiply(c(2.0)).add(posOffset);
				CollectionProducer sinIdx = cosIdx.add(c(1.0));

				CollectionProducer groupCos =
						c(shape(totalHeadFreq), headGroups[g].freqCis, cosIdx);
				CollectionProducer groupSin =
						c(shape(totalHeadFreq), headGroups[g].freqCis, sinIdx);

				CollectionProducer mask = indices.greaterThanOrEqual(c((double) maskStart))
						.multiply(indices.lessThan(c((double) maskEnd)));

				totalCos = (totalCos == null)
						? mask.multiply(groupCos) : totalCos.add(mask.multiply(groupCos));
				totalSin = (totalSin == null)
						? mask.multiply(groupSin) : totalSin.add(mask.multiply(groupSin));
			}

			CollectionProducer x1IndexMap = integers(0, totalHeadFreq).multiply(c(2.0));
			CollectionProducer x2IndexMap = x1IndexMap.add(c(1.0));
			CollectionProducer x1 = c(shape(totalHeadFreq), input, x1IndexMap);
			CollectionProducer x2 = c(shape(totalHeadFreq), input, x2IndexMap);

			CollectionProducer out1 = x1.multiply(totalCos).subtract(x2.multiply(totalSin));
			CollectionProducer out2 = x2.multiply(totalCos).add(x1.multiply(totalSin));

			TraversalPolicy pairs = shape(totalHeadFreq, 2);
			CollectionProducer outputSourceMap = gridIndex(pairs, 0).reshape(shape(outputSize));
			CollectionProducer componentMap = gridIndex(pairs, 1).reshape(shape(outputSize));
			CollectionProducer out1Vals = c(shape(outputSize), out1, outputSourceMap);
			CollectionProducer out2Vals = c(shape(outputSize), out2, outputSourceMap);
			CollectionProducer result = greaterThan(componentMap, c(0.5), out2Vals, out1Vals, true);

			return result.reshape(inputShape);
		}, List.of(), requirements);
	}

	/**
	 * Returns a default instance of RotationFeatures.
	 * Useful for static access to RoPE utilities without implementing the interface.
	 *
	 * @return A new RotationFeatures instance
	 */
	static RotationFeatures getInstance() {
		return new RotationFeatures() { };
	}
}