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

import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests the general pieces of attention over the flattened space-time tokens of video:
 * {@link RotationFeatures#axialRotaryAngles}, {@link SequenceAttentionFeatures#chunkCausalLogitMask},
 * {@link SequenceAttentionFeatures#groupedQueryHeads} and the masked
 * {@link SequenceAttentionFeatures#scaledDotProductAttention(CollectionProducer, CollectionProducer,
 * CollectionProducer, CollectionProducer)}.
 */
public class SpatioTemporalAttentionTest extends TestSuiteBase implements SequenceAttentionFeatures {

	/**
	 * On a grid of 2 frames of 2×3 tokens with the bands 1 and 0.5, the time axis offset by 4
	 * preceding frames and the height and width centred and the width doubled, the table has one
	 * row per token (12) and one column per axis and band (6), and every entry is the hand-worked
	 * product of that axis's coordinate and band: token (t, h, w) has coordinates
	 * {@code (t + 4, h - 0.5, 2 * (w - 1))}.
	 */
	@Test(timeout = 60000)
	public void axialAnglesHandWorked() {
		CollectionProducer bands = cp(pack(1.0, 0.5));
		PackedCollection angles = axialRotaryAngles(new int[] { 2, 2, 3 },
				new double[] { -4, 0.5, 1 }, new double[] { 1, 1, 2 }, bands).evaluate();

		assertEquals(12, angles.getShape().length(0));
		assertEquals(6, angles.getShape().length(1));

		double[] band = { 1.0, 0.5 };
		int n = 0;
		for (int t = 0; t < 2; t++) {
			for (int h = 0; h < 2; h++) {
				for (int w = 0; w < 3; w++) {
					double[] coordinate = { t + 4, h - 0.5, 2.0 * (w - 1) };
					for (int a = 0; a < 3; a++) {
						for (int b = 0; b < 2; b++) {
							assertEquals("token " + n + " axis " + a + " band " + b,
									coordinate[a] * band[b], angles.toDouble(n * 6 + a * 2 + b), 1e-6);
						}
					}
					n++;
				}
			}
		}
	}

	/**
	 * Rotating queries and keys by an axial table preserves each head's norm, and the score of a
	 * query and key depends only on the difference of their grid coordinates: shifting every
	 * time coordinate by the same offset leaves the scores unchanged.
	 */
	@Test(timeout = 120000)
	public void axialRotationIsRelative() {
		PackedCollection q = new PackedCollection(shape(1, 2, 8, 16)).randnFill();
		PackedCollection k = new PackedCollection(shape(1, 2, 8, 16)).randnFill();
		CollectionProducer bands = cp(pack(1.0, 0.3));
		int[] grid = { 2, 2, 2 };

		CollectionProducer near = axialRotaryAngles(grid, new double[] { 0, 0.5, 0.5 }, new double[] { 1, 1, 1 }, bands);
		CollectionProducer far = axialRotaryAngles(grid, new double[] { -7, 0.5, 0.5 }, new double[] { 1, 1, 1 }, bands);

		PackedCollection rotated = applyRotaryPositionEmbedding(cp(q), near).evaluate();
		double[] a = q.toArray();
		double[] b = rotated.toArray();
		for (int row = 0; row < 16; row++) {
			double before = 0;
			double after = 0;
			for (int i = 0; i < 16; i++) {
				before += a[row * 16 + i] * a[row * 16 + i];
				after += b[row * 16 + i] * b[row * 16 + i];
			}
			assertEquals("norm of row " + row, before, after, 1e-3);
		}

		PackedCollection scoresNear = scaledDotProduct(applyRotaryPositionEmbedding(cp(q), near),
				applyRotaryPositionEmbedding(cp(k), near), true).evaluate();
		PackedCollection scoresFar = scaledDotProduct(applyRotaryPositionEmbedding(cp(q), far),
				applyRotaryPositionEmbedding(cp(k), far), true).evaluate();
		double[] x = scoresNear.toArray();
		double[] y = scoresFar.toArray();
		for (int i = 0; i < x.length; i++) {
			assertEquals("score " + i, x[i], y[i], 1e-3);
		}
	}

	/**
	 * Chunks of 2 tokens, 3 query chunks starting at chunk 1 over 4 key chunks, with lookbacks
	 * of 1, 2 and 9: query chunk 1 sees key chunk 1 only, query chunk 2 sees chunks 1 and 2,
	 * and query chunk 3 sees chunks 0 to 3, worked by hand token by token.
	 */
	@Test(timeout = 60000)
	public void chunkMaskHandWorked() {
		PackedCollection mask = chunkCausalLogitMask(shape(1, 1, 6, 8), 2, 1, cp(pack(1, 2, 9))).evaluate();
		boolean[][] visible = {
				{ false, true, false, false },
				{ false, true, true, false },
				{ true, true, true, true } };

		for (int q = 0; q < 6; q++) {
			for (int k = 0; k < 8; k++) {
				double value = mask.toDouble(q * 8 + k);
				if (visible[q / 2][k / 2]) {
					assertEquals("query " + q + " key " + k, 0.0, value, 0.0);
				} else {
					assertTrue("query " + q + " key " + k + " must be masked", value <= -MASKED_LOGIT_PENALTY);
				}
			}
		}
	}

	/**
	 * The key mask of two batches with 2 heads, 2 queries and 3 keys, from the validities
	 * {@code [1, 0, 1]} and {@code [0, 1, 1]}: every head and query of a batch receives zero for
	 * a valid key and the full penalty for an invalid one.
	 */
	@Test(timeout = 60000)
	public void keyMaskBroadcastsValidityPerBatch() {
		PackedCollection validity = pack(1.0, 0.0, 1.0, 0.0, 1.0, 1.0).reshape(shape(2, 3));
		PackedCollection mask = keyLogitMask(shape(2, 2, 2, 3), cp(validity)).evaluate();
		assertEquals(24, mask.getShape().getTotalSize());

		for (int b = 0; b < 2; b++) {
			for (int row = 0; row < 4; row++) {
				for (int k = 0; k < 3; k++) {
					double expected = validity.toDouble(b * 3 + k) > 0 ? 0.0 : -MASKED_LOGIT_PENALTY;
					assertEquals("batch " + b + " row " + row + " key " + k,
							expected, mask.toDouble((b * 4 + row) * 3 + k), 1e3);
				}
			}
		}
	}

	/**
	 * Without a lookback, chunks of one token from chunk zero ask for the token-causal mask, and
	 * receive the very computation {@link SequenceAttentionFeatures#causalLogitMask} builds.
	 */
	@Test(timeout = 60000)
	public void singleTokenChunksAreTheCausalMask() {
		CollectionProducer chunk = chunkCausalLogitMask(shape(1, 2, 5, 5), 1, 0, null);
		CollectionProducer causal = causalLogitMask(shape(1, 2, 5, 5));
		assertEquals(causal.getClass(), chunk.getClass());

		double[] a = chunk.evaluate().toArray();
		double[] b = causal.evaluate().toArray();
		for (int i = 0; i < a.length; i++) {
			assertEquals(b[i], a[i], 0.0);
		}
	}

	/**
	 * Masked attention over two chunks of two tokens: the outputs of the first chunk do not
	 * change when the keys and values of the second chunk change, those of the second chunk do,
	 * grouped heads are expanded so query heads 0 and 1 read group 0, and two evaluations agree
	 * exactly.
	 */
	@Test(timeout = 120000)
	public void maskedGroupedAttention() {
		PackedCollection q = new PackedCollection(shape(1, 4, 4, 8)).randnFill();
		PackedCollection k = new PackedCollection(shape(1, 2, 4, 8)).randnFill();
		PackedCollection v = new PackedCollection(shape(1, 2, 4, 8)).randnFill();

		PackedCollection expanded = groupedQueryHeads(cp(k), 4).evaluate();
		double[] grouped = k.toArray();
		double[] heads = expanded.toArray();
		for (int h = 0; h < 4; h++) {
			for (int i = 0; i < 32; i++) {
				assertEquals("head " + h + " element " + i, grouped[(h / 2) * 32 + i], heads[h * 32 + i], 0.0);
			}
		}

		CollectionProducer mask = chunkCausalLogitMask(shape(1, 4, 4, 4), 2, 0, null);
		double[] first = scaledDotProductAttention(cp(q), groupedQueryHeads(cp(k), 4),
				groupedQueryHeads(cp(v), 4), mask).evaluate().toArray();
		double[] repeat = scaledDotProductAttention(cp(q), groupedQueryHeads(cp(k), 4),
				groupedQueryHeads(cp(v), 4), mask).evaluate().toArray();

		CollectionProducer shift = pad(k.getShape(), zeros(shape(1, 2, 2, 8)).add(3.0), 0, 0, 2, 0);
		double[] changed = scaledDotProductAttention(cp(q),
				groupedQueryHeads(cp(k).add(shift), 4),
				groupedQueryHeads(cp(v).add(shift), 4), mask).evaluate().toArray();

		for (int h = 0; h < 4; h++) {
			double secondChunk = 0;
			for (int token = 0; token < 4; token++) {
				for (int i = 0; i < 8; i++) {
					int index = (h * 4 + token) * 8 + i;
					assertEquals("repeat " + index, first[index], repeat[index], 0.0);
					if (token < 2) {
						assertEquals("first chunk of head " + h + " must not see the second", first[index], changed[index], 1e-6);
					} else {
						secondChunk = Math.max(secondChunk, Math.abs(first[index] - changed[index]));
					}
				}
			}
			assertTrue("second chunk of head " + h + " sees its own keys", secondChunk > 1e-3);
		}
	}

	/**
	 * With a single axis the table is that axis's block alone, without a concatenation: 4
	 * positions with coordinate {@code (i - 1) * 0.5} and the bands 2 and 3 give
	 * {@code angles[i, b] = (i - 1) * 0.5 * band[b]}.
	 */
	@Test(timeout = 60000)
	public void singleAxisAngles() {
		PackedCollection angles = axialRotaryAngles(new int[] { 4 }, new double[] { 1 },
				new double[] { 0.5 }, cp(pack(2.0, 3.0))).evaluate();
		assertEquals(4, angles.getShape().length(0));
		assertEquals(2, angles.getShape().length(1));

		double[] band = { 2.0, 3.0 };
		for (int i = 0; i < 4; i++) {
			for (int b = 0; b < 2; b++) {
				assertEquals("position " + i + " band " + b, (i - 1) * 0.5 * band[b],
						angles.toDouble(i * 2 + b), 1e-6);
			}
		}
	}

	/**
	 * Per-axis arrays of different lengths, no axes at all, or an empty axis are rejected before
	 * any computation is built.
	 */
	@Test(timeout = 60000)
	public void axialAnglesRejectMalformedGrids() {
		CollectionProducer bands = cp(pack(1.0));
		Assert.assertThrows("no axes", IllegalArgumentException.class, () ->
				axialRotaryAngles(new int[0], new double[0], new double[0], bands));
		Assert.assertThrows("missing origin", IllegalArgumentException.class, () ->
				axialRotaryAngles(new int[] { 2, 2 }, new double[] { 0 }, new double[] { 1, 1 }, bands));
		Assert.assertThrows("missing scale", IllegalArgumentException.class, () ->
				axialRotaryAngles(new int[] { 2, 2 }, new double[] { 0, 0 }, new double[] { 1 }, bands));
		Assert.assertThrows("empty axis", IllegalArgumentException.class, () ->
				axialRotaryAngles(new int[] { 2, 0 }, new double[] { 0, 0 }, new double[] { 1, 1 }, bands));
	}

	/**
	 * Logits that are not 4-dimensional, chunks of no tokens, and query or key extents that are
	 * not whole chunks are rejected.
	 */
	@Test(timeout = 60000)
	public void chunkMaskRejectsPartialChunks() {
		Assert.assertThrows("2-d logits", IllegalArgumentException.class, () -> chunkCausalLogitMask(shape(6, 8), 2, 0, null));
		Assert.assertThrows("empty chunks", IllegalArgumentException.class, () -> chunkCausalLogitMask(shape(1, 1, 6, 8), 0, 1, null));
		Assert.assertThrows("partial query chunk", IllegalArgumentException.class, () -> chunkCausalLogitMask(shape(1, 1, 5, 8), 2, 0, null));
		Assert.assertThrows("partial key chunk", IllegalArgumentException.class, () -> chunkCausalLogitMask(shape(1, 1, 6, 7), 2, 0, null));
	}

	/**
	 * Query heads that are not a multiple of the groups are rejected, and as many query heads as
	 * groups return the grouped heads unchanged.
	 */
	@Test(timeout = 60000)
	public void groupedHeadsValidateAndPassThrough() {
		CollectionProducer grouped = cp(new PackedCollection(shape(1, 2, 3, 4)).randnFill());
		Assert.assertThrows("3 heads over 2 groups", IllegalArgumentException.class, () -> groupedQueryHeads(grouped, 3));
		assertTrue("one head per group is the grouped heads", grouped == groupedQueryHeads(grouped, 2));
	}

	/**
	 * Splitting {@code (rows, heads, d)} into heads places element {@code (r, h, i)} at
	 * {@code (0, h, r, i)}, and merging back gives {@code (rows, heads * d)} with the original
	 * values in their original order.
	 */
	@Test(timeout = 60000)
	public void attentionHeadsAndRowsAreInverse() {
		int rows = 3;
		int heads = 2;
		int d = 4;
		PackedCollection input = new PackedCollection(shape(rows, heads, d)).randnFill();

		PackedCollection split = attentionHeads(cp(input)).evaluate();
		assertEquals(4, split.getShape().getDimensions());
		assertEquals(1, split.getShape().length(0));
		assertEquals(heads, split.getShape().length(1));
		assertEquals(rows, split.getShape().length(2));
		assertEquals(d, split.getShape().length(3));

		double[] original = input.toArray();
		double[] byHead = split.toArray();
		for (int r = 0; r < rows; r++) {
			for (int h = 0; h < heads; h++) {
				for (int i = 0; i < d; i++) {
					assertEquals("row " + r + " head " + h + " element " + i,
							original[(r * heads + h) * d + i], byHead[(h * rows + r) * d + i], 0.0);
				}
			}
		}

		PackedCollection merged = attentionRows(attentionHeads(cp(input))).evaluate();
		assertEquals(2, merged.getShape().getDimensions());
		assertEquals(rows, merged.getShape().length(0));
		assertEquals(heads * d, merged.getShape().length(1));
		double[] restored = merged.toArray();
		for (int i = 0; i < original.length; i++) {
			assertEquals("element " + i, original[i], restored[i], 0.0);
		}
	}
}
