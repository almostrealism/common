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

import org.almostrealism.audio.data.WaveData;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Verifies the pooled and aggregated spectra {@link WaveData} computes from its
 * per-frame spectrum, checking each against a reference derived from the unpooled
 * {@link WaveData#fft(int)} of the same audio.
 */
public class WaveDataPooledFftTest extends TestSuiteBase {

	/** Sample rate of the analyzed audio. */
	private static final int SAMPLE_RATE = 44100;

	/** Number of spectrum bins in one unpooled frame. */
	private static final int BINS = WaveData.FFT_BINS / 2;

	/**
	 * A clip shorter than two transform frames has one spectrum frame, which fills only
	 * one of the four rows a pooled frame is the maximum over. The other rows must not
	 * contribute: the pooled spectrum of a constant signal, whose energy is entirely in
	 * the lowest bin, must be silent in every other pooled bin, rather than reporting
	 * the raw samples left in the transform's scratch input.
	 */
	@Test(timeout = 60000)
	public void singleFramePoolingIgnoresTheTransformInput() {
		PackedCollection samples = new PackedCollection(1500).fill(0.5);
		WaveData data = new WaveData(samples, SAMPLE_RATE);

		assertPooledMatchesReference(data);
	}

	/**
	 * Pooling works through the spectrum in batches; when the last batch is partial,
	 * the rows it does not fill must not keep the spectrum of the previous batch. The
	 * clip here is loud only in its second to fourth frames and silent in its last,
	 * which lands alone in the final pooling batch, so that last pooled frame must be
	 * silent.
	 */
	@Test(timeout = 120000)
	public void partialPoolingBatchIgnoresThePreviousBatch() {
		int count = 4 * (WaveData.POOL_BATCH_OUT) + 1;
		int frames = count * WaveData.FFT_BINS;
		int loudStart = WaveData.FFT_BINS;
		int loudEnd = 4 * WaveData.FFT_BINS;

		PackedCollection tone = sin(integers(0, loudEnd - loudStart)
				.multiply(2 * Math.PI * 1000.0 / SAMPLE_RATE)).evaluate();
		PackedCollection samples = new PackedCollection(frames);
		samples.setFrom(loudStart, tone);
		WaveData data = new WaveData(samples, SAMPLE_RATE);

		PackedCollection pooled = data.fft(0, true);
		int rows = pooled.getShape().length(0);
		double[] last = pooled.range(shape(WaveData.FFT_POOL_BINS), (rows - 1) * WaveData.FFT_POOL_BINS).toArray();
		for (int b = 0; b < last.length; b++) {
			Assert.assertEquals("Pooled bin " + b + " of the silent last frame", 0.0, last[b], 1e-6);
		}

		assertPooledMatchesReference(data);
	}

	/**
	 * The aggregated spectrum of mono audio is the mean over time of its per-frame
	 * spectrum.
	 */
	@Test(timeout = 60000)
	public void aggregatedFftOfMonoAudioIsTheMeanSpectrum() {
		WaveData data = new WaveData(tone(440.0, 8 * WaveData.FFT_BINS), SAMPLE_RATE);

		PackedCollection aggregated = data.aggregatedFft(false);
		Assert.assertEquals(BINS, aggregated.getShape().length(0));
		assertClose(meanSpectrum(data), aggregated.toArray());
	}

	/**
	 * The aggregated spectrum of multi-channel audio is the aggregated spectrum of its
	 * mono mixdown: a tone in the left channel with a silent right channel aggregates
	 * like the same tone at half amplitude in one channel.
	 */
	@Test(timeout = 60000)
	public void aggregatedFftOfStereoAudioIsTheMixdownSpectrum() {
		int frames = 8 * WaveData.FFT_BINS;
		PackedCollection stereo = new PackedCollection(2, frames);
		stereo.setFrom(0, tone(440.0, frames));
		WaveData data = new WaveData(stereo, SAMPLE_RATE);

		PackedCollection half = tone(440.0, frames);
		WaveData mixdown = new WaveData(cp(half).multiply(0.5).evaluate(), SAMPLE_RATE);

		assertClose(mixdown.aggregatedFft(false).toArray(), data.aggregatedFft(false).toArray());
	}

	/**
	 * Channel {@code -1} transforms the mono mixdown of every channel, pooled or not: the
	 * pooled spectrum of a stereo clip on channel {@code -1} equals the pooled spectrum of
	 * its mixdown.
	 */
	@Test(timeout = 60000)
	public void allChannelsPooledFftIsTheMixdownSpectrum() {
		int frames = 16 * WaveData.FFT_BINS;
		PackedCollection stereo = new PackedCollection(2, frames);
		stereo.setFrom(0, tone(440.0, frames));
		stereo.setFrom(frames, tone(1200.0, frames));
		WaveData data = new WaveData(stereo, SAMPLE_RATE);

		WaveData mixdown = new WaveData(data.mono().evaluate(), SAMPLE_RATE);

		assertClose(mixdown.fft(0, true).toArray(), data.fft(-1, true).toArray());
	}

	/**
	 * Only {@code -1} selects the mixdown: any other negative channel is rejected, for
	 * stereo and mono audio alike, rather than silently transforming the mixdown.
	 */
	@Test(timeout = 60000)
	public void otherNegativeChannelIsRejected() {
		int frames = 4 * WaveData.FFT_BINS;
		PackedCollection stereo = new PackedCollection(2, frames);
		stereo.setFrom(0, tone(440.0, frames));
		stereo.setFrom(frames, tone(1200.0, frames));

		WaveData stereoData = new WaveData(stereo, SAMPLE_RATE);
		WaveData monoData = new WaveData(tone(440.0, frames), SAMPLE_RATE);

		assertChannelRejected(stereoData, -2);
		assertChannelRejected(monoData, -2);
	}

	/**
	 * Asserts that a pooled transform of the given channel is rejected as out of range.
	 *
	 * @param data    the audio
	 * @param channel the channel to transform
	 */
	private static void assertChannelRejected(WaveData data, int channel) {
		try {
			data.fft(channel, true);
			Assert.fail("Channel " + channel + " should be rejected");
		} catch (IndexOutOfBoundsException expected) {
			Assert.assertNotNull(expected);
		}
	}

	/**
	 * Returns a sine tone of the given frequency and length.
	 *
	 * @param frequency the tone frequency, in Hz
	 * @param frames    the length, in frames
	 * @return the samples
	 */
	private PackedCollection tone(double frequency, int frames) {
		return sin(integers(0, frames).multiply(2 * Math.PI * frequency / SAMPLE_RATE)).evaluate();
	}

	/**
	 * Returns the mean over time of the unpooled spectrum of the first channel.
	 *
	 * @param data the audio
	 * @return the mean spectrum, one value per bin
	 */
	private static double[] meanSpectrum(WaveData data) {
		PackedCollection spectrum = data.fft(0);
		int count = spectrum.getShape().length(0);
		double[] values = spectrum.toArray();
		double[] mean = new double[BINS];
		for (int t = 0; t < count; t++) {
			for (int k = 0; k < BINS; k++) {
				mean[k] += values[t * BINS + k] / count;
			}
		}
		return mean;
	}

	/**
	 * Asserts that the pooled spectrum of the first channel is, frame by frame and bin
	 * by bin, the maximum of the unpooled spectrum over the
	 * {@link WaveData#FFT_POOL} frames and bins each pooled value covers, counting only
	 * frames the audio actually has.
	 *
	 * @param data the audio
	 */
	private static void assertPooledMatchesReference(WaveData data) {
		PackedCollection spectrum = data.fft(0);
		int count = spectrum.getShape().length(0);
		double[] values = spectrum.toArray();

		PackedCollection pooled = data.fft(0, true);
		int rows = pooled.getShape().length(0);
		double[] actual = pooled.toArray();

		for (int r = 0; r < rows; r++) {
			for (int b = 0; b < WaveData.FFT_POOL_BINS; b++) {
				double expected = 0.0;
				for (int t = r * WaveData.FFT_POOL; t < Math.min(count, (r + 1) * WaveData.FFT_POOL); t++) {
					for (int k = b * WaveData.FFT_POOL; k < (b + 1) * WaveData.FFT_POOL; k++) {
						expected = Math.max(expected, values[t * BINS + k]);
					}
				}

				Assert.assertEquals("Pooled frame " + r + " bin " + b, expected,
						actual[r * WaveData.FFT_POOL_BINS + b], 1e-4 * Math.max(1.0, expected));
			}
		}
	}

	/**
	 * Asserts that two spectra agree bin by bin, relative to their peak.
	 *
	 * @param expected the expected spectrum
	 * @param actual   the actual spectrum
	 */
	private static void assertClose(double[] expected, double[] actual) {
		Assert.assertEquals(expected.length, actual.length);
		double peak = 0.0;
		for (double v : expected) peak = Math.max(peak, Math.abs(v));
		for (int k = 0; k < expected.length; k++) {
			Assert.assertEquals("Bin " + k, expected[k], actual[k], 1e-4 * Math.max(1.0, peak));
		}
	}
}
