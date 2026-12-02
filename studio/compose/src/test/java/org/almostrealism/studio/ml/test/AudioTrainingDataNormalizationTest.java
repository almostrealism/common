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

package org.almostrealism.studio.ml.test;

import org.almostrealism.audio.data.WaveData;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.studio.ml.AudioTrainingDataCollector;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Pins the amplitude normalization {@link AudioTrainingDataCollector} applies to
 * loaded audio, without needing any audio files on disk: the peak magnitude is
 * scaled to exactly 1, silence is left untouched, the buffer is rewritten in place,
 * and a buffer of realistic length still compiles.
 */
public class AudioTrainingDataNormalizationTest extends TestSuiteBase {
	/** Sample rate used for the synthetic audio. */
	private static final int SAMPLE_RATE = 44100;

	/**
	 * Exposes the protected normalization step of the collector to the test.
	 */
	private static class ExposedCollector extends AudioTrainingDataCollector {
		/**
		 * Normalizes the given audio exactly as the collector does when
		 * amplitude normalization is enabled.
		 *
		 * @param audio the audio to normalize
		 * @return whatever the collector returns
		 */
		WaveData normalize(WaveData audio) {
			return normalizeAmplitude(audio);
		}
	}

	/**
	 * Builds stereo audio whose samples, taken in order across both channels, rise
	 * linearly from {@code peak * (1 / frames - 1)} to {@code peak}, so the audio
	 * holds negative and positive samples and its largest magnitude, {@code peak},
	 * is the final sample of the second channel.
	 *
	 * @param frames number of frames per channel
	 * @param peak   the largest absolute sample value
	 * @return the audio
	 */
	private WaveData stereoRamp(int frames, double peak) {
		int total = 2 * frames;
		PackedCollection data = integers(0, total).add(c(1.0))
				.multiply(c(2.0 * peak / total)).subtract(c(peak))
				.evaluate().reshape(shape(2, frames));
		return new WaveData(data, SAMPLE_RATE);
	}

	/**
	 * A quiet buffer is scaled up so its peak magnitude becomes exactly 1, and
	 * every sample is scaled by the same factor.
	 */
	@Test(timeout = 120000)
	public void quietAudioIsScaledToUnitPeak() {
		WaveData audio = stereoRamp(8, 0.25);
		double[] before = audio.getData().toArray(0, 16);

		WaveData result = new ExposedCollector().normalize(audio);
		double[] after = result.getData().toArray(0, 16);

		for (int i = 0; i < before.length; i++) {
			Assert.assertEquals("Sample " + i, before[i] * 4.0, after[i], 1e-6);
		}
		Assert.assertEquals(1.0, after[15] < 0 ? -after[15] : after[15], 1e-6);
	}

	/**
	 * A loud buffer is scaled down so its peak magnitude becomes exactly 1.
	 */
	@Test(timeout = 120000)
	public void loudAudioIsScaledToUnitPeak() {
		WaveData audio = stereoRamp(8, 4.0);
		double[] before = audio.getData().toArray(0, 16);

		double[] after = new ExposedCollector().normalize(audio).getData().toArray(0, 16);

		for (int i = 0; i < before.length; i++) {
			Assert.assertEquals("Sample " + i, before[i] / 4.0, after[i], 1e-6);
		}
	}

	/**
	 * Silence has no peak to divide by and must stay silent rather than becoming
	 * non-finite.
	 */
	@Test(timeout = 120000)
	public void silentAudioStaysSilent() {
		WaveData audio = new WaveData(new PackedCollection(2, 8), SAMPLE_RATE);

		double[] after = new ExposedCollector().normalize(audio).getData().toArray(0, 16);

		for (int i = 0; i < after.length; i++) {
			Assert.assertEquals("Sample " + i, 0.0, after[i], 0.0);
		}
	}

	/**
	 * Normalization rewrites the buffer of the audio it is given and returns the
	 * same instance, so the caller has no intermediate allocation to release.
	 */
	@Test(timeout = 120000)
	public void normalizationIsInPlace() {
		WaveData audio = stereoRamp(8, 0.5);
		PackedCollection data = audio.getData();

		WaveData result = new ExposedCollector().normalize(audio);

		Assert.assertSame(audio, result);
		Assert.assertSame(data, result.getData());
		Assert.assertEquals(1.0, Math.abs(data.toDouble(15)), 1e-6);
	}

	/**
	 * One second of stereo audio must normalize. The peak is a whole-buffer
	 * reduction read by every sample, so unless the graph is optimized before it
	 * is evaluated that reduction is inlined at each element and the expression
	 * grows with the length of the buffer until it no longer compiles.
	 */
	@Test(timeout = 120000)
	public void realisticLengthAudioIsNormalized() {
		WaveData audio = stereoRamp(SAMPLE_RATE, 0.5);

		PackedCollection data = new ExposedCollector().normalize(audio).getData();

		Assert.assertEquals(1.0, Math.abs(data.toDouble(2 * SAMPLE_RATE - 1)), 1e-6);
		Assert.assertEquals(1.0 / SAMPLE_RATE - 1.0, data.toDouble(0), 1e-6);
	}
}
