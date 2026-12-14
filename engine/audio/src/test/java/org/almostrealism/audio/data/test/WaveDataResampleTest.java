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
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Verifies {@link WaveData#resample(int, int)}, which interpolates through a producer
 * computation rather than a host-side loop: the equal-rate short circuit, the empty-channel
 * edge case, and the linear interpolation itself (up- and down-sampling), including the
 * clamping of the final output frames to the last source frame.
 */
public class WaveDataResampleTest extends TestSuiteBase {

	/** A mono {@link WaveData} wrapping the given samples at the given rate. */
	private static WaveData mono(PackedCollection samples, int rate) {
		return new WaveData(samples, rate);
	}

	/** The ramp {@code {0, 1, 2, 3}} shared by the interpolation tests. */
	private static PackedCollection ramp0to3() {
		return PackedCollection.of(0.0, 1.0, 2.0, 3.0);
	}

	/** The samples of a resample, read back to the host for comparison. */
	private static double[] resampled(PackedCollection samples, int fromRate, int toRate) {
		WaveData result = mono(samples, fromRate).resample(0, toRate);
		return result.getChannelData(0).toArray(0, result.getFrameCount());
	}

	/**
	 * A zero-frame channel cannot reach resampling: a {@link WaveData} wraps a
	 * {@link PackedCollection}, which rejects a zero-size buffer, so {@code getFrameCount()}
	 * is always at least one and the last-frame index resampling reads is always valid.
	 */
	@Test(timeout = 60000)
	public void anEmptyWaveDataIsNotConstructible() {
		try {
			new WaveData(1, 0, 44100);
			Assert.fail("a zero-frame WaveData must not be constructible");
		} catch (IllegalArgumentException expected) {
			// expected: PackedCollection rejects a zero-size buffer
		}
	}

	/** Resampling to the same rate returns the samples unchanged. */
	@Test(timeout = 60000)
	public void sameRateIsUnchanged() {
		double[] expected = { 0.5, -0.25, 0.375 };
		Assert.assertArrayEquals(expected,
				resampled(PackedCollection.of(0.5, -0.25, 0.375), 32000, 32000), 0.0);
	}

	/** Upsampling 2x interpolates the midpoints and clamps the trailing frames to the last sample. */
	@Test(timeout = 60000)
	public void upsamplingInterpolatesMidpointsAndClampsTheTail() {
		// length = round(4 * 8 / 4) = 8, step = 4 / 8 = 0.5; positions 0, .5, 1, ... 3.5.
		// The last two positions floor to frame 3, the final frame, so both read it.
		double[] expected = { 0.0, 0.5, 1.0, 1.5, 2.0, 2.5, 3.0, 3.0 };
		Assert.assertArrayEquals(expected, resampled(ramp0to3(), 4, 8), 1e-5);
	}

	/** Downsampling 2x keeps every other source frame. */
	@Test(timeout = 60000)
	public void downsamplingKeepsEveryOtherFrame() {
		// length = round(4 * 4 / 8) = 2, step = 8 / 4 = 2; positions 0 and 2.
		double[] expected = { 0.0, 2.0 };
		Assert.assertArrayEquals(expected, resampled(ramp0to3(), 8, 4), 1e-5);
	}

	/** A clip too short to keep a frame at the lower rate still keeps one. */
	@Test(timeout = 60000)
	public void aClipTooShortToKeepAFrameKeepsOne() {
		Assert.assertArrayEquals(new double[] { 0.5 },
				resampled(PackedCollection.of(0.5), 44100, 8000), 0.0);
	}

	/**
	 * {@link WaveData#resampledFrameCount(int, int, int)} reports the frame count a
	 * resample produces without doing it: equal rates pass the count through, a rate
	 * change scales and rounds, the result never drops below one, and a non-positive
	 * rate is rejected like {@link WaveData#resample(int, int)} itself.
	 */
	@Test(timeout = 60000)
	public void resampledFrameCountMatchesTheResample() {
		Assert.assertEquals("equal rates pass the count through",
				441, WaveData.resampledFrameCount(441, 44100, 44100));
		Assert.assertEquals("downsampling 44.1k->32k scales and rounds",
				320, WaveData.resampledFrameCount(441, 44100, 32000));
		Assert.assertEquals("upsampling 8k->32k scales up",
				800, WaveData.resampledFrameCount(200, 8000, 32000));
		Assert.assertEquals("a count that would round to zero is clamped to one",
				1, WaveData.resampledFrameCount(1, 44100, 8000));

		// The count agrees with the length resample actually produces.
		Assert.assertEquals(resampled(ramp0to3(), 4, 8).length, WaveData.resampledFrameCount(4, 4, 8));
		Assert.assertEquals(resampled(ramp0to3(), 8, 4).length, WaveData.resampledFrameCount(4, 8, 4));

		try {
			WaveData.resampledFrameCount(100, 0, 32000);
			Assert.fail("a non-positive source rate must be rejected");
		} catch (IllegalArgumentException expected) {
			// expected
		}
	}

	/** A non-positive sample rate is rejected. */
	@Test(timeout = 60000)
	public void nonPositiveRatesAreRejected() {
		try {
			mono(PackedCollection.of(0.5, 0.25), 0).resample(0, 32000);
			Assert.fail("a non-positive source rate must be rejected");
		} catch (IllegalArgumentException expected) {
			// expected
		}
		try {
			mono(PackedCollection.of(0.5, 0.25), 44100).resample(0, 0);
			Assert.fail("a non-positive target rate must be rejected");
		} catch (IllegalArgumentException expected) {
			// expected
		}
	}

	/** {@link WaveData#mono(int)} at the same rate averages the channels of multi-channel audio. */
	@Test(timeout = 60000)
	public void monoAtTheSameRateAveragesTheChannels() {
		WaveData stereo = new WaveData(PackedCollection.of(1.0, 2.0, 3.0, 3.0, 2.0, -1.0).reshape(2, 3), 32000);
		WaveData mono = stereo.mono(32000);
		Assert.assertEquals(32000, mono.getSampleRate());
		Assert.assertArrayEquals(new double[] { 2.0, 2.0, 1.0 },
				mono.getChannelData(0).toArray(0, mono.getFrameCount()), 1e-6);
	}

	/** {@link WaveData#mono(int)} returns mono audio already at the rate itself. */
	@Test(timeout = 60000)
	public void monoOfMonoAtTheSameRateIsUnchanged() {
		WaveData audio = mono(PackedCollection.of(0.5, -0.25, 0.375), 32000);
		WaveData mono = audio.mono(32000);
		Assert.assertSame(audio, mono);
		Assert.assertArrayEquals(new double[] { 0.5, -0.25, 0.375 },
				mono.getChannelData(0).toArray(0, mono.getFrameCount()), 0.0);
	}

	/**
	 * {@link WaveData#mono(int)} at a lower rate keeps a tone the new rate can represent and
	 * attenuates one it cannot, instead of folding it into the band below the new Nyquist
	 * frequency: from 44.1 kHz to 16 kHz, a 1 kHz tone in one channel survives at half its
	 * amplitude (the mixdown averages it with the other channel), while a 12 kHz tone in the
	 * other, which plain resampling folds to 4 kHz, all but vanishes.
	 */
	@Test(timeout = 60000)
	public void monoAtALowerRateAttenuatesWhatTheRateCannotRepresent() {
		int frames = 44100;
		CollectionProducer time = integers(0, frames).multiply(c(2 * Math.PI / 44100));
		PackedCollection samples = concat(0,
				sin(time.multiply(c(1000.0))).reshape(shape(1, frames)),
				sin(time.multiply(c(12000.0))).reshape(shape(1, frames))).evaluate();

		WaveData mono = new WaveData(samples.reshape(2, frames), 44100).mono(16000);
		Assert.assertEquals(16000, mono.getSampleRate());
		Assert.assertEquals(16000, mono.getFrameCount());

		double[] output = mono.getChannelData(0).toArray(0, mono.getFrameCount());
		double kept = amplitude(output, 1000.0, 16000);
		double folded = amplitude(output, 4000.0, 16000);
		log("kept=" + kept + " folded=" + folded);
		Assert.assertEquals(0.5, kept, 0.02);
		Assert.assertTrue("folded tone of amplitude " + folded, folded < 0.01);
	}

	/**
	 * The amplitude of one frequency in the middle half of a signal, as a single DFT bin.
	 *
	 * @param signal     the samples
	 * @param frequency  the frequency, in Hz
	 * @param sampleRate the sample rate, in Hz
	 * @return the amplitude
	 */
	private static double amplitude(double[] signal, double frequency, int sampleRate) {
		int start = signal.length / 4;
		int length = signal.length / 2;
		double re = 0;
		double im = 0;
		for (int i = start; i < start + length; i++) {
			double angle = 2 * Math.PI * frequency * i / sampleRate;
			re += signal[i] * Math.cos(angle);
			im += signal[i] * Math.sin(angle);
		}
		return 2 * Math.hypot(re, im) / length;
	}
}
