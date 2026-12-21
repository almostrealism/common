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

package org.almostrealism.music.pattern;

import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests for the static layout of the batched pattern renderer: the note-count
 * buckets of {@link BatchedPatternLayerRenderer} and the scalar column layout of
 * {@link BatchedNoteInputs}.
 */
public class BatchedNoteInputsLayoutTest extends TestSuiteBase {

	/** The batched bucket is the smallest configured bucket that fits the note count. */
	@Test(timeout = 10000)
	public void batchedBucketFitsNoteCount() {
		Assert.assertEquals(4, BatchedPatternLayerRenderer.bucketFor(0));
		Assert.assertEquals(4, BatchedPatternLayerRenderer.bucketFor(1));
		Assert.assertEquals(4, BatchedPatternLayerRenderer.bucketFor(4));
		Assert.assertEquals(16, BatchedPatternLayerRenderer.bucketFor(5));
		Assert.assertEquals(64, BatchedPatternLayerRenderer.bucketFor(17));
		Assert.assertEquals(64, BatchedPatternLayerRenderer.bucketFor(64));
		Assert.assertEquals(128, BatchedPatternLayerRenderer.bucketFor(65));
		Assert.assertEquals(512, BatchedPatternLayerRenderer.bucketFor(300));
		Assert.assertEquals(512, BatchedPatternLayerRenderer.bucketFor(512));
		Assert.assertEquals(512, BatchedPatternLayerRenderer.maxBucket());

		BatchedPatternLayerRenderer renderer = new BatchedPatternLayerRenderer(44100, 3);
		Assert.assertEquals(44100, renderer.getSampleRate());
		Assert.assertEquals(3, renderer.getFilterOrder());
	}

	/**
	 * A dispatch's source length is the smallest power of two, from the minimum, that holds
	 * the frames its notes read, up to {@link BatchedPatternLayerRenderer#SOURCE_BUCKET}, and
	 * the next multiple of that bucket beyond it. It never binds less than is read, nor, below
	 * the bucket, more than twice what is read once past the minimum.
	 */
	@Test(timeout = 10000)
	public void sourceLengthFitsFramesRead() {
		int min = BatchedPatternLayerRenderer.MIN_SOURCE_LENGTH;
		int bucket = BatchedPatternLayerRenderer.SOURCE_BUCKET;

		Assert.assertEquals(min, BatchedPatternLayerRenderer.sourceBucketFor(0));
		Assert.assertEquals(min, BatchedPatternLayerRenderer.sourceBucketFor(min));
		Assert.assertEquals(2 * min, BatchedPatternLayerRenderer.sourceBucketFor(min + 1));
		Assert.assertEquals(2048, BatchedPatternLayerRenderer.sourceBucketFor(1027));
		Assert.assertEquals(bucket, BatchedPatternLayerRenderer.sourceBucketFor(bucket));
		Assert.assertEquals(2 * bucket, BatchedPatternLayerRenderer.sourceBucketFor(bucket + 1));
		Assert.assertEquals(3 * bucket, BatchedPatternLayerRenderer.sourceBucketFor(2 * bucket + 1));

		for (int required = 1; required <= 4 * bucket; required += 97) {
			int length = BatchedPatternLayerRenderer.sourceBucketFor(required);
			Assert.assertTrue("source length " + length + " holds " + required, length >= required);
			if (required > min && required <= bucket) {
				Assert.assertTrue("source length " + length + " is under twice " + required,
						length < 2 * required);
			}
		}

		try {
			BatchedPatternLayerRenderer.sourceBucketFor(-1);
			Assert.fail("a negative source length must be rejected");
		} catch (IllegalArgumentException expected) {
			Assert.assertEquals("Source length must not be negative", expected.getMessage());
		}
	}

	/**
	 * A source length near the {@code int} limit is rounded without overflowing: the largest
	 * multiple of the bucket that fits is returned as is, and a length whose rounding would
	 * exceed the {@code int} range is rejected rather than wrapped to a negative shape.
	 */
	@Test(timeout = 10000)
	public void sourceLengthRoundingDoesNotOverflow() {
		int bucket = BatchedPatternLayerRenderer.SOURCE_BUCKET;
		int largest = (Integer.MAX_VALUE / bucket) * bucket;

		Assert.assertEquals(largest, BatchedPatternLayerRenderer.sourceBucketFor(largest));
		Assert.assertEquals(largest, BatchedPatternLayerRenderer.sourceBucketFor(largest - bucket + 1));

		int[] unrepresentable = {largest + 1, Integer.MAX_VALUE};
		for (int required : unrepresentable) {
			try {
				int length = BatchedPatternLayerRenderer.sourceBucketFor(required);
				Assert.fail("rounding " + required + " must be rejected, not return " + length);
			} catch (IllegalArgumentException expected) {
				Assert.assertTrue(expected.getMessage(),
						expected.getMessage().contains(String.valueOf(required)));
			}
		}
	}

	/**
	 * A note count larger than the largest bucket cannot be sized by a single
	 * dispatch, so it is rejected rather than silently given an undersized bucket.
	 */
	@Test(timeout = 10000)
	public void oversizedBucketIsRejected() {
		int max = BatchedPatternLayerRenderer.maxBucket();
		assertBucketRejected(max + 1);
		assertBucketRejected(10000);
	}

	/**
	 * Asserts that {@link BatchedPatternLayerRenderer#bucketFor} rejects a note count.
	 *
	 * @param count the oversized note count
	 */
	private static void assertBucketRejected(int count) {
		try {
			BatchedPatternLayerRenderer.bucketFor(count);
			Assert.fail("bucketFor(" + count + ") must be rejected");
		} catch (IllegalArgumentException expected) {
			Assert.assertEquals("Note count exceeds the largest batch bucket", expected.getMessage());
		}
	}

	/** Batched scalar columns are laid out as nine per layer followed by the filter and volume envelopes. */
	@Test(timeout = 10000)
	public void batchedScalarLayoutIsDisjoint() {
		boolean[] used = new boolean[BatchedNoteInputs.SCALARS];

		for (int l = 0; l < BatchedNoteInputs.LAYERS; l++) {
			mark(used, BatchedNoteInputs.ratioIndex(l));
			for (int p = 0; p < 8; p++) {
				mark(used, BatchedNoteInputs.layerEnvIndex(l, p));
			}
		}

		for (int p = 0; p < 5; p++) {
			mark(used, BatchedNoteInputs.filterAdsrIndex(p));
			mark(used, BatchedNoteInputs.volumeAdsrIndex(p));
		}

		for (int i = 0; i < used.length; i++) {
			Assert.assertTrue("column " + i + " is unused", used[i]);
		}
	}

	/**
	 * Marks a scalar column as used, failing if it was already claimed.
	 *
	 * @param used  the per-column usage flags
	 * @param index the column to mark
	 */
	private static void mark(boolean[] used, int index) {
		Assert.assertFalse("column " + index + " is claimed twice", used[index]);
		used[index] = true;
	}
}
