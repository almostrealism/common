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

package org.almostrealism.audio.data.test;

import org.almostrealism.audio.data.SupplierWaveDataProvider;
import org.almostrealism.audio.data.WaveDataProvider;
import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.mem.NativeRef;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;
import java.util.Set;

/**
 * Verifies the playback-rate resampling of
 * {@link org.almostrealism.audio.data.WaveDataProviderAdapter#getChannelData(int, double)}: the
 * time of each output frame is derived from its index, so the result reads the source at
 * {@code index * rate}, and a call holds no memory beyond the audio it returns.
 */
public class WaveDataProviderPlaybackRateTest extends TestSuiteBase implements AllocationTestFeatures {

	/** The number of frames in the ramp each provider supplies. */
	private static final int FRAMES = 4096;

	/**
	 * A provider of the ramp {@code 0, 1, 2, ...} at the output sample rate, so the value of
	 * every frame is its own position.
	 *
	 * @param key the cache key of the provider, unique to the test
	 * @return the provider
	 */
	private WaveDataProvider ramp(String key) {
		PackedCollection ramp = integers(0, FRAMES).evaluate();
		return new SupplierWaveDataProvider(key, () -> ramp, OutputLine.sampleRate);
	}

	/**
	 * Asserts that each frame of the resampled ramp holds the source position it was read from.
	 *
	 * @param rate the playback rate
	 */
	private void assertReadsScaledPositions(double rate) {
		PackedCollection result = ramp("playback-rate-" + rate).getChannelData(0, rate);
		Assert.assertEquals((int) (FRAMES / rate), result.getMemLength());

		int checked = Math.min(result.getMemLength(), (int) ((FRAMES - 2) / rate));
		for (int i = 0; i < checked; i++) {
			Assert.assertEquals("frame " + i + " at rate " + rate, i * rate, result.toDouble(i), 1e-2);
		}
	}

	/** Faster playback reads every {@code rate}-th source frame, and slower playback interpolates. */
	@Test(timeout = 120000)
	public void framesReadTheSourceAtTheirScaledPosition() {
		assertReadsScaledPositions(2.0);
		assertReadsScaledPositions(1.5);
		assertReadsScaledPositions(0.5);
	}

	/**
	 * Positions stay exact late in a long clip, one of more than 230 seconds: doubling the rate
	 * reads whole source frames, and halving it reads whole frames and the midpoints between them,
	 * which are within half a frame of their position where single precision cannot hold them.
	 */
	@Test(timeout = 240000)
	public void longClipReadsExactPositions() {
		int frames = 240 * OutputLine.sampleRate;
		PackedCollection ramp = integers(0, frames).evaluate();
		WaveDataProvider provider =
				new SupplierWaveDataProvider("playback-rate-long", () -> ramp, OutputLine.sampleRate);

		for (double rate : new double[] {2.0, 0.5}) {
			PackedCollection result = provider.getChannelData(0, rate);
			Assert.assertEquals((int) (frames / rate), result.getMemLength());

			int last = (int) ((frames - 2) / rate);
			double[] tail = result.toArray(last - 5000, 5000);
			for (int i = 0; i < tail.length; i++) {
				int frame = last - 5000 + i;
				Assert.assertEquals("frame " + frame + " at rate " + rate, frame * rate, tail[i],
						rate < 1.0 ? 0.5 : 0.0);
			}

			result.destroy();
		}

		ramp.destroy();
	}

	/**
	 * Once the resampling operation is compiled, a call allocates only the audio it returns: the
	 * playback rate it passes to the operation is released, and no timeline is read.
	 */
	@Test(timeout = 120000)
	public void resamplingHoldsOnlyTheResult() {
		WaveDataProvider provider = ramp("playback-rate-memory");
		provider.getChannelData(0, 1.25).destroy();

		Set<NativeRef<?>> baseline = allocatedBlocks();
		PackedCollection result = provider.getChannelData(0, 1.25);

		long held = settledAllocatedSince(baseline, allocatedMemoryOf(List.of(result)), 1_000);
		Assert.assertEquals(allocatedMemoryOf(List.of(result)), held);
		result.destroy();
	}
}
