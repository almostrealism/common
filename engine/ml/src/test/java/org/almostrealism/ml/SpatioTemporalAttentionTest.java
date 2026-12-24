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
}
