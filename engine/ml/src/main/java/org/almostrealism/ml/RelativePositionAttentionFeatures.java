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

package org.almostrealism.ml;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.expression.Expression;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.IndexProjectionProducerComputation;
import org.almostrealism.layers.ConvolutionWeights;
import org.almostrealism.layers.LayerFeatures;

/**
 * Multi-head self-attention with windowed relative-position representations (Shaw et al.,
 * "Self-Attention with Relative Position Representations"), over channel-first
 * {@code [batch, channels, length]} signals, and the encoder layer built around it — the
 * text/content encoder of the VITS family of speech and singing models.
 *
 * <p>With queries {@code q}, keys {@code k} and values {@code v} from pointwise convolutions,
 * head dimension {@code d}, window {@code w}, and learned relative embeddings {@code Ek} and
 * {@code Ev} of {@code 2w + 1} rows:</p>
 * <pre>
 *   s[i, j] = (q_i / sqrt(d)) . k_j  +  (q_i / sqrt(d)) . Ek[j - i + w]     (second term 0 if |j - i| &gt; w)
 *   p       = softmax_j(s)
 *   o_i     = sum_j p[i, j] v_j  +  sum_{|j - i| &lt;= w} p[i, j] Ev[j - i + w]
 * </pre>
 * <p>The relative terms are computed against the {@code 2w + 1} embeddings only, and moved
 * between relative ({@code [length, 2w + 1]}) and absolute ({@code [length, length]}) indexing
 * by index projections over a zero-padded tensor, so no {@code length x length x (2w + 1)}
 * tensor is formed. The relative embeddings are either shared by all heads
 * ({@code [1, 2w + 1, d]}) or per head ({@code [heads, 2w + 1, d]}).</p>
 */
public interface RelativePositionAttentionFeatures extends LayerFeatures {

	/**
	 * Windowed relative-position multi-head self-attention.
	 *
	 * @param input          the signal, {@code [batch, channels, length]}
	 * @param heads          the number of heads, which divides {@code channels}
	 * @param query          the query projection (pointwise, channels to channels)
	 * @param key            the key projection
	 * @param value          the value projection
	 * @param output         the output projection
	 * @param relativeKeys   the relative key embeddings, {@code [1 or heads, 2w + 1, d]}
	 * @param relativeValues the relative value embeddings, {@code [1 or heads, 2w + 1, d]}
	 * @return the attention output, {@code [batch, channels, length]}
	 * @throws IllegalArgumentException if the shapes are inconsistent
	 */
	default CollectionProducer relativePositionSelfAttention(Producer<PackedCollection> input, int heads,
															 ConvolutionWeights query, ConvolutionWeights key,
															 ConvolutionWeights value, ConvolutionWeights output,
															 PackedCollection relativeKeys,
															 PackedCollection relativeValues) {
		TraversalPolicy shape = shape(input);
		int batch = shape.length(0);
		int channels = shape.length(1);
		int length = shape.length(2);
		if (channels % heads != 0) {
			throw new IllegalArgumentException(heads + " heads do not divide " + channels + " channels");
		}

		int dim = channels / heads;
		int window = (relativeKeys.getShape().length(1) - 1) / 2;

		CollectionProducer q = splitHeads(sameConvolution1d(input, query, 1), heads)
				.multiply(c(1.0 / Math.sqrt(dim)));
		CollectionProducer k = splitHeads(sameConvolution1d(input, key, 1), heads);
		CollectionProducer v = splitHeads(sameConvolution1d(input, value, 1), heads);

		CollectionProducer relativeLogits = scaledDotProduct(q, perHead(relativeKeys, batch, heads), true);
		CollectionProducer scores = scaledDotProduct(q, k, true)
				.add(relativeToAbsolute(relativeLogits, window));
		CollectionProducer weights = softmax(traverse(shape(scores).getDimensions() - 1, scores));

		CollectionProducer attended = scaledDotProduct(weights, v, false)
				.add(scaledDotProduct(absoluteToRelative(weights, window),
						perHead(relativeValues, batch, heads), false));

		CollectionProducer merged = attended.permute(0, 1, 3, 2).reshape(batch, channels, length);
		return sameConvolution1d(merged, output, 1);
	}

	/**
	 * One post-norm encoder layer of relative-position attention and a convolutional
	 * feed-forward network:
	 * <pre>
	 *   x = layerNorm1(x + attention(x))
	 *   x = layerNorm2(x + conv2(relu(conv1(x))))
	 * </pre>
	 * where both feed-forward convolutions are length-preserving.
	 *
	 * @param input          the signal, {@code [batch, channels, length]}
	 * @param heads          the number of heads
	 * @param query          the query projection
	 * @param key            the key projection
	 * @param value          the value projection
	 * @param output         the attention output projection
	 * @param relativeKeys   the relative key embeddings
	 * @param relativeValues the relative value embeddings
	 * @param norm1Gamma     scale of the first layer normalization
	 * @param norm1Beta      shift of the first layer normalization
	 * @param feedForward1   the first feed-forward convolution (channels to filter channels)
	 * @param feedForward2   the second feed-forward convolution (filter channels to channels)
	 * @param norm2Gamma     scale of the second layer normalization
	 * @param norm2Beta      shift of the second layer normalization
	 * @param eps            the layer-normalization epsilon
	 * @return the layer output, {@code [batch, channels, length]}
	 */
	default CollectionProducer relativePositionEncoderLayer(Producer<PackedCollection> input, int heads,
															ConvolutionWeights query, ConvolutionWeights key,
															ConvolutionWeights value, ConvolutionWeights output,
															PackedCollection relativeKeys,
															PackedCollection relativeValues,
															PackedCollection norm1Gamma, PackedCollection norm1Beta,
															ConvolutionWeights feedForward1,
															ConvolutionWeights feedForward2,
															PackedCollection norm2Gamma, PackedCollection norm2Beta,
															double eps) {
		CollectionProducer x = c(input);
		CollectionProducer attention = relativePositionSelfAttention(x, heads, query, key, value, output,
				relativeKeys, relativeValues);
		x = channelLayerNorm(x.add(attention), norm1Gamma, norm1Beta, eps);

		CollectionProducer hidden = rectify(sameConvolution1d(x, feedForward1, 1));
		return channelLayerNorm(x.add(sameConvolution1d(hidden, feedForward2, 1)), norm2Gamma, norm2Beta, eps);
	}

	/**
	 * Splits a {@code [batch, heads * d, length]} signal into {@code [batch, heads, length, d]}.
	 *
	 * @param x     the signal
	 * @param heads the number of heads
	 * @return the per-head sequences
	 */
	default CollectionProducer splitHeads(CollectionProducer x, int heads) {
		TraversalPolicy shape = shape(x);
		int batch = shape.length(0);
		int dim = shape.length(1) / heads;
		return x.reshape(batch, heads, dim, shape.length(2)).permute(0, 1, 3, 2);
	}

	/**
	 * Broadcasts relative embeddings, shared ({@code [1, r, d]}) or per head ({@code [heads, r, d]}),
	 * to {@code [batch, heads, r, d]}.
	 *
	 * @param embeddings the embeddings
	 * @param batch      the batch size
	 * @param heads      the number of heads
	 * @return the broadcast embeddings
	 */
	default CollectionProducer perHead(PackedCollection embeddings, int batch, int heads) {
		TraversalPolicy shape = embeddings.getShape();
		int rows = shape.length(1);
		int dim = shape.length(2);
		if (shape.length(0) == 1) {
			return cp(embeddings).reshape(rows, dim).traverse(0).repeat(batch * heads)
					.reshape(batch, heads, rows, dim);
		} else if (shape.length(0) == heads) {
			return cp(embeddings).reshape(heads, rows, dim).traverse(0).repeat(batch)
					.reshape(batch, heads, rows, dim);
		}

		throw new IllegalArgumentException("Relative embeddings " + shape + " are neither shared nor per head");
	}

	/**
	 * Moves logits indexed by relative position, {@code [..., length, 2w + 1]} with column
	 * {@code r} the offset {@code r - w}, to absolute indexing {@code [..., length, length]}:
	 * {@code out[i, j] = rel[i, j - i + w]}, and zero where {@code |j - i| > w}.
	 *
	 * @param relative the logits by relative position
	 * @param window   the window {@code w}
	 * @return the logits by absolute position
	 */
	default CollectionProducer relativeToAbsolute(CollectionProducer relative, int window) {
		TraversalPolicy shape = shape(relative);
		int dims = shape.getDimensions();
		int length = shape.length(dims - 2);
		int rows = shape.getTotalSize() / shape.length(dims - 1);
		int span = 2 * length - 1;

		CollectionProducer flat = relative.reshape(rows, 2 * window + 1);
		CollectionProducer spanned;
		if (length - 1 > window) {
			int pad = length - 1 - window;
			spanned = pad(shape(rows, span), flat, 0, pad);
		} else {
			spanned = flat.subset(shape(rows, span), 0, window - (length - 1));
		}

		TraversalPolicy result = shape.replaceDimension(dims - 1, length);
		return new IndexProjectionProducerComputation("relativeToAbsolute", result.traverseEach(),
				idx -> {
					Expression<?> row = idx.divide(length);
					Expression<?> i = row.imod(length);
					Expression<?> j = idx.imod(length);
					return row.multiply(span).add(j).add(i.multiply(-1)).add(length - 1);
				}, spanned);
	}

	/**
	 * Moves weights indexed by absolute position, {@code [..., length, length]}, to relative
	 * indexing {@code [..., length, 2w + 1]}: {@code out[i, r] = abs[i, i + r - w]}, and zero
	 * where {@code i + r - w} is outside the sequence.
	 *
	 * <p>The padded input width {@code length + 2w} does not determine the window on its own,
	 * and a compiled kernel is identified by the computation's name and inputs rather than by
	 * its projection, so the window is part of the name.</p>
	 *
	 * @param absolute the weights by absolute position
	 * @param window   the window {@code w}
	 * @return the weights by relative position
	 */
	default CollectionProducer absoluteToRelative(CollectionProducer absolute, int window) {
		TraversalPolicy shape = shape(absolute);
		int dims = shape.getDimensions();
		int length = shape.length(dims - 1);
		int rows = shape.getTotalSize() / length;
		int width = 2 * window + 1;
		int padded = length + 2 * window;

		CollectionProducer spanned = pad(shape(rows, padded), absolute.reshape(rows, length), 0, window);
		TraversalPolicy result = shape.replaceDimension(dims - 1, width);
		return new IndexProjectionProducerComputation("absoluteToRelativeWindow" + window, result.traverseEach(),
				idx -> {
					Expression<?> row = idx.divide(width);
					Expression<?> i = row.imod(length);
					Expression<?> r = idx.imod(width);
					return row.multiply(padded).add(i).add(r);
				}, spanned);
	}
}
