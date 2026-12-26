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

package org.almostrealism.ml;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.junit.Test;

/**
 * Standalone shape/composition tests for {@link TransformerResamplingFeatures}, using small synthetic
 * weights and no Stable Audio 3 data. These run in normal CI and prove the plumbing of the
 * learned-resampling primitive independently of the real-weight numerical-parity test
 * ({@link SAMEResamplingParityTest}): the building-block producers ({@link
 * TransformerResamplingFeatures#resamplingLinear} and the softmax over the trailing axis) are
 * checked against hand-computed references, and the
 * full encoder/decoder blocks are checked for the expected down-/up-sampled output shapes.
 */
public class TransformerResamplingShapeTest extends SAMEResamplingTestBase {

	/**
	 * {@link TransformerResamplingFeatures#resamplingLinear} must compute {@code y = x W^T + b}
	 * exactly (within float tolerance) for a small hand-computable case.
	 */
	@Test(timeout = 120000)
	public void linearMatchesReference() {
		int rows = 2;
		int in = 3;
		int out = 4;

		PackedCollection x = new PackedCollection(shape(rows, in)).randnFill();
		PackedCollection w = new PackedCollection(shape(out, in)).randnFill();
		PackedCollection b = new PackedCollection(shape(out)).randnFill();

		PackedCollection y = eval(resamplingLinear(cp(x), cp(w), b));
		assertEquals(rows * out, y.getShape().getTotalSize());

		for (int r = 0; r < rows; r++) {
			for (int o = 0; o < out; o++) {
				double expected = b.valueAt(o);
				for (int i = 0; i < in; i++) {
					expected += x.valueAt(r, i) * w.valueAt(o, i);
				}
				assertEquals(expected, y.valueAt(r, o), 1e-4);
			}
		}
	}

	/**
	 * The softmax over the trailing axis ({@code softmax(traverse(lastAxis, x))}) must produce a
	 * valid probability distribution over that axis that matches a direct exp/sum reference.
	 */
	@Test(timeout = 120000)
	public void softmaxMatchesReference() {
		int batch = 1;
		int heads = 2;
		int queries = 3;
		int keys = 4;
		TraversalPolicy shape = shape(batch, heads, queries, keys);

		PackedCollection scores = new PackedCollection(shape).randnFill();
		PackedCollection probs = eval(softmax(traverse(3, cp(scores))));
		assertEquals(shape.getTotalSize(), probs.getShape().getTotalSize());

		for (int h = 0; h < heads; h++) {
			for (int q = 0; q < queries; q++) {
				double max = Double.NEGATIVE_INFINITY;
				for (int k = 0; k < keys; k++) {
					max = Math.max(max, scores.valueAt(0, h, q, k));
				}
				double sum = 0;
				double[] ex = new double[keys];
				for (int k = 0; k < keys; k++) {
					ex[k] = Math.exp(scores.valueAt(0, h, q, k) - max);
					sum += ex[k];
				}

				double rowSum = 0;
				for (int k = 0; k < keys; k++) {
					double expected = ex[k] / sum;
					assertEquals(expected, probs.valueAt(0, h, q, k), 1e-5);
					rowSum += probs.valueAt(0, h, q, k);
				}
				assertEquals(1.0, rowSum, 1e-5);
			}
		}
	}

	/**
	 * The softmax over the trailing axis of a rank-2 input must normalize each row independently and
	 * keep the input's shape, traversed at the axis the input was.
	 */
	@Test(timeout = 120000)
	public void softmaxRank2MatchesReference() {
		PackedCollection scores = new PackedCollection(shape(3, 5)).randnFill();
		PackedCollection probs = eval(softmax(traverse(1, cp(scores))));
		assertEquals(shape(3, 5).traverse(1), probs.getShape());
		assertRowSoftmax(scores, probs, 3, 5);
	}

	/**
	 * The softmax of a rank-1 input traversed at axis 0 normalizes the whole vector as a single row.
	 */
	@Test(timeout = 120000)
	public void softmaxRank1MatchesReference() {
		PackedCollection scores = new PackedCollection(shape(6)).randnFill();
		PackedCollection probs = eval(softmax(traverse(0, cp(scores))));
		assertEquals(shape(6), probs.getShape());
		assertRowSoftmax(scores.reshape(shape(1, 6)), probs.reshape(shape(1, 6)), 1, 6);
	}

	/**
	 * The softmax over the trailing axis must stay finite and exact for logits far outside the range
	 * a direct {@code exp} could represent, because the row maximum is subtracted before
	 * exponentiating.
	 */
	@Test(timeout = 120000)
	public void softmaxStableForLargeLogits() {
		PackedCollection scores = new PackedCollection(shape(2, 4)).randnFill();
		PackedCollection shifted = eval(cp(scores).add(1000.0));
		PackedCollection probs = eval(softmax(traverse(1, cp(shifted))));
		assertFinite(probs);
		assertRowSoftmax(scores, probs, 2, 4);
	}

	/**
	 * The softmax over the trailing axis must give every member of a row of equal logits the same
	 * probability, including when the maximum is tied across the whole row.
	 */
	@Test(timeout = 120000)
	public void softmaxUniformRow() {
		PackedCollection scores = new PackedCollection(shape(2, 4)).fill(3.0);
		PackedCollection probs = eval(softmax(traverse(1, cp(scores))));
		assertRowSoftmax(scores, probs, 2, 4);
		assertEquals(0.25, probs.valueAt(1, 2), 1e-6);
	}

	/**
	 * The Jacobian of the softmax over the trailing axis of a rank-1 input must be
	 * the softmax Jacobian {@code p_i (delta_ij - p_j)}, so the row maximum held constant by the stable
	 * formulation contributes no gradient.
	 */
	@Test(timeout = 120000)
	public void softmaxRank1Jacobian() {
		assertSoftmaxJacobian(new PackedCollection(shape(5)).randnFill(), 1, 5);
	}

	/**
	 * The Jacobian of the softmax over the trailing axis of a rank-2 input must be
	 * block diagonal: each row's softmax Jacobian, and zero between different rows.
	 */
	@Test(timeout = 120000)
	public void softmaxRank2Jacobian() {
		assertSoftmaxJacobian(new PackedCollection(shape(2, 3)).randnFill(), 2, 3);
	}

	/**
	 * Asserts that the Jacobian of the softmax over the trailing axis of {@code scores} with respect
	 * to {@code scores} is, for every pair of elements in the same row, {@code p_i (delta_ij - p_j)},
	 * and zero for every pair in different rows.
	 *
	 * @param scores the logits, of any shape whose last axis has {@code cols} elements
	 * @param rows   the number of rows
	 * @param cols   the length of each row
	 */
	protected void assertSoftmaxJacobian(PackedCollection scores, int rows, int cols) {
		CollectionProducer in = cp(scores);
		int lastAxis = scores.getShape().getDimensions() - 1;
		double[] probs = softmax(traverse(lastAxis, in)).evaluate().toArray();
		double[] jacobian = softmax(traverse(lastAxis, in)).delta(in).evaluate().toArray();
		int n = rows * cols;
		assertEquals(n * n, jacobian.length);

		for (int i = 0; i < n; i++) {
			for (int j = 0; j < n; j++) {
				double expected = i / cols != j / cols ? 0.0
						: probs[i] * ((i == j ? 1.0 : 0.0) - probs[j]);
				assertEquals(expected, jacobian[i * n + j], 1e-6);
			}
		}
	}

	/**
	 * Asserts that each row of {@code probs} is the softmax of the corresponding row of
	 * {@code scores}. A softmax is invariant to shifting a row, so the unshifted logits are a valid
	 * reference for a softmax taken of shifted ones.
	 *
	 * @param scores the logits, {@code [rows, cols]}, before the shift
	 * @param probs  the probabilities to check, {@code [rows, cols]}
	 * @param rows   the number of rows
	 * @param cols   the length of each row
	 */
	protected void assertRowSoftmax(PackedCollection scores, PackedCollection probs,
									int rows, int cols) {
		for (int r = 0; r < rows; r++) {
			double max = Double.NEGATIVE_INFINITY;
			for (int c = 0; c < cols; c++) {
				max = Math.max(max, scores.valueAt(r, c));
			}

			double sum = 0;
			for (int c = 0; c < cols; c++) {
				sum += Math.exp(scores.valueAt(r, c) - max);
			}

			for (int c = 0; c < cols; c++) {
				double expected = Math.exp(scores.valueAt(r, c) - max) / sum;
				assertEquals(expected, probs.valueAt(r, c), 1e-5);
			}
		}
	}

	/**
	 * An encoder block must down-sample {@code [batch, inChannels, L] -> [batch, outChannels, L/stride]}
	 * and produce finite values, with synthetic weights at small dimensions.
	 */
	@Test(timeout = 120000)
	public void encoderBlockDownsamplesShape() {
		ResamplingConfig config = smallConfig(true);
		int length = 8;
		StateDictionary weights = syntheticWeights(config, "enc");

		PackedCollection input = new PackedCollection(shape(1, config.getInChannels(), length)).randnFill();
		PackedCollection out = evalBlock(transformerResamplingBlock(1, length, config, weights, "enc"), input);

		assertEquals(config.getOutChannels() * (length / config.getStride()), out.getShape().getTotalSize());
		assertFinite(out);
	}

	/**
	 * A decoder block must up-sample {@code [batch, inChannels, L] -> [batch, outChannels, L*stride]}
	 * and produce finite values, with synthetic weights at small dimensions (including the
	 * {@code 3} -kernel mapping convolution).
	 */
	@Test(timeout = 120000)
	public void decoderBlockUpsamplesShape() {
		ResamplingConfig config = smallConfig(false);
		int length = 4;
		StateDictionary weights = syntheticWeights(config, "dec");

		PackedCollection input = new PackedCollection(shape(1, config.getInChannels(), length)).randnFill();
		PackedCollection out = evalBlock(transformerResamplingBlock(1, length, config, weights, "dec"), input);

		assertEquals(config.getOutChannels() * (length * config.getStride()), out.getShape().getTotalSize());
		assertFinite(out);
	}

	/**
	 * Regression test for the weight ownership of {@link SAMEResamplingTestBase#evalBlock}: a single
	 * {@link StateDictionary} must survive being used to build and evaluate more than one block, exactly
	 * as the gated parity tests reuse one loaded checkpoint across every stage and the culminating
	 * full-block evaluation. {@code evalBlock} wraps the caller's block in a throwaway {@link
	 * org.almostrealism.model.Model} and must release only the compiled graph, never the model — the
	 * model's layers hold these very weight collections, so destroying it would free the dictionary and
	 * leave the second evaluation reading released memory (a {@code NaN} or crash rather than the same
	 * deterministic output). Identical weights and input therefore must yield bit-for-bit identical
	 * output across the two calls.
	 */
	@Test(timeout = 120000)
	public void reusesWeightsAcrossBlocks() {
		ResamplingConfig config = smallConfig(true);
		int length = 8;
		StateDictionary weights = syntheticWeights(config, "enc");

		PackedCollection input = new PackedCollection(shape(1, config.getInChannels(), length)).randnFill();
		PackedCollection first = null;
		PackedCollection second = null;

		try {
			first = evalBlock(transformerResamplingBlock(1, length, config, weights, "enc"), input);
			second = evalBlock(transformerResamplingBlock(1, length, config, weights, "enc"), input);

			assertFinite(first);
			assertFinite(second);

			int total = first.getShape().getTotalSize();
			assertEquals(second.getShape().getTotalSize(), total);
			double[] a = first.toArray(0, total);
			double[] b = second.toArray(0, total);
			for (int i = 0; i < total; i++) {
				assertEquals(a[i], b[i], 0.0);
			}
		} finally {
			// first and second are evalBlock clones owned and released by SAMEResamplingTestBase.
			input.destroy();
			weights.destroy();
		}
	}

	/**
	 * The intermediate encoder stages must have the segment/chunk shapes the architecture prescribes.
	 */
	@Test(timeout = 120000)
	public void encoderStageShapes() {
		ResamplingConfig config = smallConfig(true);
		int length = 8;
		StateDictionary weights = syntheticWeights(config, "enc");

		PackedCollection input = new PackedCollection(shape(1, config.getInChannels(), length)).randnFill();

		PackedCollection mapped = eval(resamplingMapping(cp(input), config, weights, "enc"));
		assertEquals(config.getOutChannels() * length, mapped.getShape().getTotalSize());

		PackedCollection segment = eval(resamplingSegment(cp(mapped), 1, config, weights, "enc"));
		int numSeg = length / config.getInputSegSize();
		assertEquals(numSeg * config.getSubChunkSize() * config.getDim(), segment.getShape().getTotalSize());
	}

	/**
	 * Asserts that every element of the collection is finite (no {@code NaN} or infinity).
	 *
	 * @param collection the collection to check
	 */
	protected void assertFinite(PackedCollection collection) {
		double[] values = collection.toArray(0, collection.getShape().getTotalSize());
		for (double v : values) {
			if (!Double.isFinite(v)) {
				throw new AssertionError("Non-finite value in output: " + v);
			}
		}
	}
}
