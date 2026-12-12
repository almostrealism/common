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
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.data.WaveDetailsFactory;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Verifies that the frequency analysis {@link WaveDetailsFactory} computes for a sample
 * depends only on that sample, including the final analysis window when the sample's
 * length is not a multiple of the window.
 */
public class WaveDetailsFactoryPartialWindowTest extends TestSuiteBase {

	/** Sample rate of the analyzed audio. */
	private static final int SAMPLE_RATE = 44100;

	/** Number of output frequency bins per analysis frame. */
	private static final int BINS = 32;

	/**
	 * Window length, in seconds, chosen so that one analysis frame spans five pooled
	 * spectrum frames: a final window can then be filled anywhere from one to four of them.
	 */
	private static final double WINDOW = 0.5;

	/** Number of audio frames covered by one pooled spectrum frame. */
	private static final int POOLED_FRAME = WaveData.FFT_BINS * WaveData.FFT_POOL;

	/**
	 * A quiet sample whose final window holds one pooled frame is analysed by a fresh
	 * factory, and again by a factory that has just analysed a loud sample whose final
	 * window holds four. The second analysis must not see the loud sample's spectrum in
	 * the part of the final window the quiet sample does not fill.
	 */
	@Test(timeout = 120000)
	public void finalPartialWindowDoesNotDependOnThePreviousSample() {
		double[] alone = analyse(new WaveDetailsFactory(BINS, WINDOW, SAMPLE_RATE), quietSample());

		WaveDetailsFactory shared = new WaveDetailsFactory(BINS, WINDOW, SAMPLE_RATE);
		analyse(shared, loudSample());
		double[] afterLoud = analyse(shared, quietSample());

		Assert.assertEquals(alone.length, afterLoud.length);
		for (int i = 0; i < alone.length; i++) {
			Assert.assertEquals("Frequency value " + i, alone[i], afterLoud[i], 1e-6);
		}
	}

	/**
	 * Frequency data stored by an older version of the analysis may carry another sample's
	 * spectrum in its final frame, so it is not current even for a single channel, and the
	 * factory recomputes it from the audio and records the current version.
	 */
	@Test(timeout = 120000)
	public void monoFrequencyDataFromAnOlderAnalysisIsRecomputed() {
		WaveDetails details = quietSample();
		int staleFrames = 10;
		details.setFreqChannelCount(1);
		details.setFreqFrameCount(staleFrames);
		details.setFreqBinCount(BINS);
		details.setFreqData(new PackedCollection(1, staleFrames, BINS, 1));
		details.setFreqLayoutVersion(WaveDetails.FREQUENCY_LAYOUT_VERSION - 1);

		Assert.assertTrue(details.isFrequencyLayoutCurrent());
		Assert.assertFalse(details.isFrequencyDataCurrent());

		new WaveDetailsFactory(BINS, WINDOW, SAMPLE_RATE).forExisting(details);

		Assert.assertNotEquals("Stale frequency data was kept", staleFrames, details.getFreqFrameCount());
		Assert.assertEquals(WaveDetails.FREQUENCY_LAYOUT_VERSION, details.getFreqLayoutVersion());
		Assert.assertTrue(details.isFrequencyDataCurrent());
	}

	/**
	 * Analyses a sample with the given factory and returns its frequency data.
	 *
	 * @param factory the factory
	 * @param details the sample
	 * @return the frequency data as computed
	 */
	private static double[] analyse(WaveDetailsFactory factory, WaveDetails details) {
		factory.forExisting(details);
		return details.getFreqData().toArray();
	}

	/**
	 * Returns a quiet mono sample of six pooled frames: one complete analysis window and
	 * a final window holding one pooled frame.
	 *
	 * @return the sample
	 */
	private WaveDetails quietSample() {
		return sample("quiet", 6 * POOLED_FRAME, 220.0, 0.01);
	}

	/**
	 * Returns a loud mono sample of nine pooled frames: one complete analysis window and
	 * a final window holding four pooled frames.
	 *
	 * @return the sample
	 */
	private WaveDetails loudSample() {
		return sample("loud", 9 * POOLED_FRAME, 3000.0, 1.0);
	}

	/**
	 * Creates details for a mono tone, with no frequency analysis.
	 *
	 * @param name      the identifier
	 * @param frames    the length, in frames
	 * @param frequency the tone frequency, in Hz
	 * @param amplitude the tone amplitude
	 * @return the details
	 */
	private WaveDetails sample(String name, int frames, double frequency, double amplitude) {
		PackedCollection audio = sin(integers(0, frames).multiply(2 * Math.PI * frequency / SAMPLE_RATE))
				.multiply(amplitude).evaluate();

		WaveDetails details = new WaveDetails(name, SAMPLE_RATE);
		details.setChannelCount(1);
		details.setFrameCount(frames);
		details.setData(audio);
		return details;
	}
}
