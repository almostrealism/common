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

package org.almostrealism.audio.data.test;

import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.data.WaveFeatures;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests for {@link WaveFeatures#meanPooledEmbedding(int)}, the vector the audio library indexes for
 * nearest-neighbour search and prototype discovery.
 */
public class WaveFeaturesTest extends TestSuiteBase {

	/** Bins per feature frame, matching the latent width of the Stable Audio 3 autoencoder. */
	private static final int BINS = 256;

	/**
	 * The embedding is the per-bin mean of the frames.
	 */
	@Test(timeout = 60000)
	public void meanPooledEmbeddingAveragesFrames() {
		PackedCollection data = pack(1.0, 2.0, 3.0,
				3.0, 6.0, 9.0).reshape(2, 3);
		PackedCollection embedding = new WaveFeatures("m", 10.0, 1, 3, 2, data).meanPooledEmbedding();

		assertEquals(3, embedding.getMemLength());
		assertEquals(2.0, embedding.toDouble(0), 1e-9);
		assertEquals(4.0, embedding.toDouble(1), 1e-9);
		assertEquals(6.0, embedding.toDouble(2), 1e-9);
	}

	/**
	 * Feature data that is not laid out as {@code [frames, bins]} has no frames to pool.
	 */
	@Test(timeout = 60000)
	public void meanPooledEmbeddingIsNullWithoutFrames() {
		Assert.assertNull(new WaveFeatures("m", 10.0, 1, 1, 1, new PackedCollection(1)).meanPooledEmbedding());
	}

	/**
	 * Feature data with more than two dimensions is not {@code [frames, bins]} data, so it is
	 * not pooled by reading its first two dimensions as frames and bins.
	 */
	@Test(timeout = 60000)
	public void meanPooledEmbeddingIsNullForHigherRankData() {
		PackedCollection data = new PackedCollection(2, 3, 4).randnFill();
		Assert.assertNull(new WaveFeatures("m", 10.0, 1, 3, 2, data).meanPooledEmbedding());
	}

	/**
	 * Feature data stored as {@code [frames, bins, 1]}, the layout the audio library persists,
	 * holds the same values as {@code [frames, bins]} and is pooled to the same per-bin mean.
	 */
	@Test(timeout = 60000)
	public void meanPooledEmbeddingPoolsTrailingSingletonLayout() {
		PackedCollection data = pack(1.0, 2.0, 3.0, 4.0,
				5.0, 6.0, 7.0, 8.0,
				3.0, 3.0, 3.0, 3.0).reshape(3, 4, 1);
		PackedCollection embedding = new WaveFeatures("m", 10.0, 1, 4, 3, data).meanPooledEmbedding();

		Assert.assertNotNull(embedding);
		assertEquals(4, embedding.getMemLength());
		assertEquals(3.0, embedding.toDouble(0));
		assertEquals(11.0 / 3.0, embedding.toDouble(1));
		assertEquals(13.0 / 3.0, embedding.toDouble(2));
		assertEquals(5.0, embedding.toDouble(3));
	}

	/**
	 * A clip of more than 63 latent frames (about six seconds of Stable Audio 3 latents) pools
	 * without failing, and to the right mean. Pooling by chaining one addition per frame
	 * overflowed the expansion width of the computation at 64 frames.
	 */
	@Test(timeout = 120000)
	public void meanPooledEmbeddingHandlesLongClips() {
		int frames = 88;
		PackedCollection data = new PackedCollection(frames, BINS).randnFill();
		PackedCollection embedding = new WaveFeatures("m", 10.0, 1, BINS, frames, data).meanPooledEmbedding();

		assertEquals(BINS, embedding.getMemLength());

		double[] values = data.toArray();
		double[] pooled = embedding.toArray();
		for (int b = 0; b < BINS; b += 37) {
			double expected = 0;
			for (int f = 0; f < frames; f++) {
				expected += values[f * BINS + b];
			}
			assertEquals(expected / frames, pooled[b], 1e-6);
		}
	}

	/**
	 * Pooling the leading frames gives their mean alone, whatever the later frames hold, for any
	 * number of them.
	 */
	@Test(timeout = 120000)
	public void meanPooledEmbeddingOfLeadingFrames() {
		int frames = 20;
		int bins = 6;
		PackedCollection data = new PackedCollection(frames, bins).randnFill();
		double[] values = data.toArray();
		WaveFeatures features = new WaveFeatures("m", 10.0, 1, bins, frames, data);

		for (int sounding : new int[] { 1, 2, 7, 19, 20, 40 }) {
			int pooled = Math.min(sounding, frames);
			double[] embedding = features.meanPooledEmbedding(sounding).toArray();
			assertEquals(bins, embedding.length);

			for (int b = 0; b < bins; b++) {
				double expected = 0;
				for (int f = 0; f < pooled; f++) expected += values[f * bins + b];
				assertEquals(expected / pooled, embedding[b], 1e-6);
			}
		}
	}

	/**
	 * The embedding of a sample shorter than the clip its features were computed over leaves out
	 * the padding, and that of a sample of unknown length does not.
	 */
	@Test(timeout = 60000)
	public void embeddingOfAShortSampleLeavesOutPadding() {
		PackedCollection data = pack(1.0, 2.0,
				3.0, 4.0,
				50.0, 60.0,
				50.0, 60.0).reshape(4, 2);
		WaveDetails details = new WaveDetails("a", 100);
		details.putFeatures(new WaveFeatures("m", 10.0, 1, 2, 4, data));

		assertEquals(26.0, details.meanPooledEmbedding("m").toDouble(0), 1e-9);
		assertEquals(0.0, details.getDuration(), 0.0);
		Assert.assertEquals("every frame counts when the length is not known", 4, details.getValidFeatureFrameCount());

		// Fifteen samples at 100 Hz reach into the second of ten feature frames per second
		details.setFrameCount(15);
		assertEquals(0.15, details.getDuration(), 1e-12);
		Assert.assertEquals(2, WaveFeatures.soundingFrames(details, "m"));
		Assert.assertEquals(2, details.getValidFeatureFrameCount());
		assertEquals(2.0, details.meanPooledEmbedding("m").toDouble(0), 1e-9);
		assertEquals(3.0, details.meanPooledEmbedding().toDouble(1), 1e-9);
	}
}
