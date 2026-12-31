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

import io.almostrealism.uml.Signature;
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

	/**
	 * Resampling between rates whose reduced ratio has a period above one reads every frame at
	 * {@code i * fromRate / toRate}, across many periods, both up and down, including a ratio
	 * whose reduced advance exceeds its period ({@code 441/160}); repeating the call gives the
	 * same samples.
	 */
	@Test(timeout = 60000)
	public void multiFramePeriodsReadExactPositions() {
		Assert.assertArrayEquals(new double[] { 0.0, 1.5, 3.0, 4.5 },
				resampled(PackedCollection.of(0.0, 1.0, 2.0, 3.0, 4.0, 5.0), 3, 2), 1e-5);
		Assert.assertArrayEquals(new double[] { 0.0, 2.0 / 3.0, 4.0 / 3.0, 2.0, 8.0 / 3.0, 3.0 },
				resampled(ramp0to3(), 2, 3), 1e-5);

		int frames = 1000;
		int length = WaveData.resampledFrameCount(frames, 44100, 16000);
		Assert.assertEquals(363, length);

		double[] expected = new double[length];
		for (int i = 0; i < length; i++) expected[i] = i * 441.0 / 160.0;

		double[] first = resampled(integers(0, frames).evaluate(), 44100, 16000);
		Assert.assertArrayEquals(expected, first, 1e-3);
		Assert.assertArrayEquals(first, resampled(integers(0, frames).evaluate(), 44100, 16000), 0.0);
	}

	/**
	 * Coprime rates whose residue products exceed 2<sup>24</sup> still read exact positions:
	 * 44101 to 16000 does not reduce, so a whole second covers every residue of the period,
	 * and the product {@code r*12101} reaches about 1.9e8. A parity source (0, 1, 0, 1, ...)
	 * makes a left neighbour that is one frame off visible as an error near one, and a ramp
	 * checks the interpolated position itself, including residue 4198 whose rounded product
	 * would otherwise select source frame 11571 instead of 11570.
	 */
	@Test(timeout = 120000)
	public void coprimeRatesReadExactPositions() {
		int from = 44101;
		int to = 16000;
		int frames = from;
		int length = WaveData.resampledFrameCount(frames, from, to);
		Assert.assertEquals(to, length);

		double[] parity = new double[length];
		double[] ramp = new double[length];
		for (int i = 0; i < length; i++) {
			long numerator = (long) i * from;
			long left = numerator / to;
			double fraction = (numerator % to) / (double) to;
			parity[i] = left % 2 == 0 ? fraction : 1.0 - fraction;
			ramp[i] = left + fraction;
		}

		Assert.assertEquals(11570, (4198L * from) / to);
		double[] parityResult = resampled(mod(integers(0, frames), c(2)).evaluate(), from, to);
		Assert.assertArrayEquals(parity, parityResult, 1e-4);
		double[] rampResult = resampled(integers(0, frames).evaluate(), from, to);
		Assert.assertEquals(ramp[4198], rampResult[4198], 1e-2);
		Assert.assertArrayEquals(ramp, rampResult, 1e-2);
	}

	/** A period above {@link WaveData#MAX_RESAMPLE_PERIOD} is rejected rather than resampled inexactly. */
	@Test(timeout = 60000)
	public void periodsAboveTheExactBoundAreRejected() {
		int rate = WaveData.MAX_RESAMPLE_PERIOD + 1;
		try {
			mono(PackedCollection.of(0.5, 0.25), 1).resample(0, rate);
			Assert.fail("a period above the exact bound must be rejected");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains(String.valueOf(rate)));
		}
	}

	/**
	 * A resampled frame count beyond {@link Integer#MAX_VALUE} is refused rather than
	 * wrapping to a negative count that would be clamped to a single frame: 2048 frames at
	 * 1 Hz become 2<sup>31</sup> frames at 2<sup>20</sup> Hz. The largest count that fits
	 * is still returned.
	 */
	@Test(timeout = 60000)
	public void frameCountsBeyondTheIntRangeAreRejected() {
		int rate = WaveData.MAX_RESAMPLE_PERIOD;
		assertRefused(() -> WaveData.resampledFrameCount(2048, 1, rate),
				"Resampling 2048 frames from 1 to " + rate + " Hz produces 2147483648 frames, above 2147483647");
		Assert.assertEquals(2047 * rate, WaveData.resampledFrameCount(2047, 1, rate));

		try (PackedCollection samples = new PackedCollection(2048)) {
			assertRefused(() -> mono(samples, 1).resample(0, rate),
					"Resampling 2048 frames from 1 to " + rate + " Hz produces 2147483648 frames, above 2147483647");
		}
	}

	/**
	 * A frame count that fits in an {@code int} but whose position table, rounded up to
	 * whole periods, does not is refused: 6143 frames at 3 Hz become 2147134123 frames at
	 * 2<sup>20</sup> Hz, which needs 2048 periods of 2<sup>20</sup> entries.
	 */
	@Test(timeout = 60000)
	public void positionTablesBeyondTheIntRangeAreRejected() {
		int rate = WaveData.MAX_RESAMPLE_PERIOD;
		Assert.assertEquals(2147134123, WaveData.resampledFrameCount(6143, 3, rate));

		try (PackedCollection samples = new PackedCollection(6143)) {
			assertRefused(() -> mono(samples, 3).resample(0, rate),
					"Resampling to 2147134123 frames needs a position table of 2147483648 entries, above 2147483647");
		}
	}

	/**
	 * A count that falls exactly half-way between two integers rounds up even when the
	 * product of the frame count and the target rate exceeds 2<sup>53</sup>, where a
	 * double-precision product would lose the half and round down: 852741104 frames from
	 * 1705482208 to 1492188009 Hz is exactly 746094004.5 frames. Below and above the
	 * half-way point the count rounds to the nearer integer, and a half-way count of a
	 * small clip (3 frames halved) also rounds up.
	 */
	@Test(timeout = 60000)
	public void halfWayCountsRoundUpExactly() {
		Assert.assertEquals(746094005, WaveData.resampledFrameCount(852741104, 1705482208, 1492188009));
		Assert.assertEquals(536765437, WaveData.resampledFrameCount(837900572, 1675801144, 1073530873));
		Assert.assertEquals(2, WaveData.resampledFrameCount(3, 2, 1));
		Assert.assertEquals(1, WaveData.resampledFrameCount(4, 3, 1));
		Assert.assertEquals(2, WaveData.resampledFrameCount(5, 3, 1));
		Assert.assertEquals(Integer.MAX_VALUE,
				WaveData.resampledFrameCount(Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE - 1)
						+ 1);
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
	 * {@link WaveData#leading(int)} copies the first frames of every channel, in the layout of
	 * the source, and refuses a length that is not positive or longer than the audio.
	 */
	@Test(timeout = 60000)
	public void leadingCopiesTheFirstFramesOfEveryChannel() {
		WaveData stereo = new WaveData(PackedCollection.of(1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 7.0, 8.0).reshape(2, 4), 8000);
		WaveData head = stereo.leading(3);
		Assert.assertEquals(2, head.getChannelCount());
		Assert.assertEquals(3, head.getFrameCount());
		Assert.assertEquals(8000, head.getSampleRate());
		Assert.assertArrayEquals(new double[] { 1.0, 2.0, 3.0 }, head.getChannelData(0).toArray(0, 3), 0.0);
		Assert.assertArrayEquals(new double[] { 5.0, 6.0, 7.0 }, head.getChannelData(1).toArray(0, 3), 0.0);

		WaveData mono = mono(PackedCollection.of(0.5, -0.25, 0.375), 8000);
		WaveData first = mono.leading(1);
		Assert.assertEquals(1, first.getData().getShape().getDimensions());
		Assert.assertArrayEquals(new double[] { 0.5 }, first.getChannelData(0).toArray(0, 1), 0.0);
		Assert.assertArrayEquals(new double[] { 0.5, -0.25, 0.375 },
				mono.leading(3).getChannelData(0).toArray(0, 3), 0.0);

		assertRefused(() -> mono.leading(0), "Cannot keep 0 of 3 frames");
		assertRefused(() -> mono.leading(4), "Cannot keep 4 of 3 frames");
		assertRefused(() -> stereo.leading(-1), "Cannot keep -1 of 4 frames");
	}

	/**
	 * {@link WaveData#withFrameCount(int)} truncates or zero-pads every channel to exactly the
	 * requested length, keeps the rank, channel count and sample rate, returns a new copy even
	 * when the length is unchanged, and refuses a length that is not positive.
	 */
	@Test(timeout = 60000)
	public void withFrameCountTruncatesOrPadsEveryChannel() {
		WaveData stereo = new WaveData(PackedCollection.of(1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 7.0, 8.0).reshape(2, 4), 8000);
		WaveData longer = stereo.withFrameCount(6);
		Assert.assertEquals(2, longer.getChannelCount());
		Assert.assertEquals(6, longer.getFrameCount());
		Assert.assertEquals(8000, longer.getSampleRate());
		Assert.assertArrayEquals(new double[] { 1.0, 2.0, 3.0, 4.0, 0.0, 0.0 },
				longer.getChannelData(0).toArray(0, 6), 0.0);
		Assert.assertArrayEquals(new double[] { 5.0, 6.0, 7.0, 8.0, 0.0, 0.0 },
				longer.getChannelData(1).toArray(0, 6), 0.0);

		WaveData shorter = stereo.withFrameCount(2);
		Assert.assertEquals(2, shorter.getFrameCount());
		Assert.assertArrayEquals(new double[] { 5.0, 6.0 }, shorter.getChannelData(1).toArray(0, 2), 0.0);

		WaveData mono = mono(PackedCollection.of(0.5, -0.25, 0.375), 8000);
		WaveData same = mono.withFrameCount(3);
		Assert.assertNotSame(mono, same);
		Assert.assertNotSame(mono.getData(), same.getData());
		Assert.assertEquals(1, same.getData().getShape().getDimensions());
		Assert.assertArrayEquals(new double[] { 0.5, -0.25, 0.375 }, same.getChannelData(0).toArray(0, 3), 0.0);

		WaveData padded = mono.withFrameCount(5);
		Assert.assertEquals(1, padded.getData().getShape().getDimensions());
		Assert.assertArrayEquals(new double[] { 0.5, -0.25, 0.375, 0.0, 0.0 },
				padded.getChannelData(0).toArray(0, 5), 0.0);

		assertRefused(() -> mono.withFrameCount(0), "Cannot fit audio to 0 frames");
		assertRefused(() -> stereo.withFrameCount(-2), "Cannot fit audio to -2 frames");
	}

	/**
	 * {@link WaveData#withFrameCount(int)} fits audio with more long channels than a kernel takes
	 * arguments on a backend with a small argument limit, since the samples are read as one input
	 * whatever the channel count, and the result does not share memory with the source.
	 */
	@Test(timeout = 120000)
	public void withFrameCountFitsMoreChannelsThanAKernelTakes() {
		int channels = 40;
		int frames = 1200;
		WaveData source = new WaveData(
				integers(0, channels * frames).reshape(channels, frames).evaluate(), 8000);

		for (int length : new int[] { frames - 100, frames, frames + 100 }) {
			WaveData fitted = source.withFrameCount(length);
			Assert.assertEquals(channels, fitted.getChannelCount());
			Assert.assertEquals(length, fitted.getFrameCount());

			double[] values = fitted.getData().toArray();
			for (int i = 0; i < values.length; i++) {
				int frame = i % length;
				double expected = frame < frames ? i / length * frames + frame : 0.0;
				Assert.assertEquals("length " + length + " at " + i, expected, values[i], 0.0);
			}

			fitted.getData().clear();
			fitted.destroy();
			Assert.assertEquals(channels * frames - 1.0,
					source.getData().toDouble(channels * frames - 1), 0.0);
		}

		source.destroy();
	}

	/**
	 * {@link WaveData#mono(int, int)} keeps exactly the beginning of {@link WaveData#mono(int)}
	 * when lowering, raising or keeping the rate of stereo audio, so converting only the frames a
	 * clip needs changes none of them.
	 */
	@Test(timeout = 60000)
	public void boundedMonoMatchesTheBeginningOfTheFullConversion() {
		int frames = 44100;
		CollectionProducer time = integers(0, frames).multiply(c(2 * Math.PI / 44100));
		PackedCollection samples = concat(0,
				sin(time.multiply(c(440.0))).reshape(shape(1, frames)),
				sin(time.multiply(c(9000.0))).reshape(shape(1, frames))).evaluate();
		WaveData stereo = new WaveData(samples.reshape(2, frames), 44100);

		assertBoundedMatchesFull(stereo, 16000, 4000);
		assertBoundedMatchesFull(stereo, 48000, 1000);
		assertBoundedMatchesFull(stereo, 44100, 2500);
	}

	/**
	 * {@link WaveData#mono(int, int)} returns the whole conversion when it already fits, returns
	 * mono audio at the rate itself when it is short enough, copies a long mono clip at the rate
	 * rather than returning it, and refuses a bound or a rate that is not positive.
	 */
	@Test(timeout = 60000)
	public void boundedMonoBoundaries() {
		WaveData stereo = new WaveData(PackedCollection.of(1.0, 2.0, 3.0, 3.0, 2.0, -1.0).reshape(2, 3), 32000);
		WaveData whole = stereo.mono(32000, 10);
		Assert.assertEquals(3, whole.getFrameCount());
		Assert.assertArrayEquals(new double[] { 2.0, 2.0, 1.0 }, whole.getChannelData(0).toArray(0, 3), 1e-6);

		WaveData audio = mono(PackedCollection.of(0.5, -0.25, 0.375), 32000);
		Assert.assertSame(audio, audio.mono(32000, 3));

		WaveData head = audio.mono(32000, 2);
		Assert.assertNotSame(audio, head);
		Assert.assertEquals(2, head.getFrameCount());
		Assert.assertArrayEquals(new double[] { 0.5, -0.25 }, head.getChannelData(0).toArray(0, 2), 0.0);
		Assert.assertArrayEquals(new double[] { 0.5, -0.25, 0.375 },
				audio.getChannelData(0).toArray(0, 3), 0.0);

		assertRefused(() -> audio.mono(32000, 0), "Cannot keep 0 frames");
		assertRefused(() -> audio.mono(32000, Integer.MIN_VALUE), "Cannot keep " + Integer.MIN_VALUE + " frames");
		assertRefused(() -> audio.mono(0, 10), "Sample rates must be positive");
	}

	/**
	 * Asserts that {@link WaveData#mono(int, int)} returns {@code maxFrames} frames equal to the
	 * first {@code maxFrames} frames of {@link WaveData#mono(int)}.
	 *
	 * @param audio      audio longer than the bound, at its rate and the new one
	 * @param sampleRate the new sample rate
	 * @param maxFrames  the bound
	 */
	private void assertBoundedMatchesFull(WaveData audio, int sampleRate, int maxFrames) {
		WaveData full = audio.mono(sampleRate);
		WaveData bounded = audio.mono(sampleRate, maxFrames);
		Assert.assertTrue(full.getFrameCount() > maxFrames);
		Assert.assertEquals(sampleRate, bounded.getSampleRate());
		Assert.assertEquals(1, bounded.getChannelCount());
		Assert.assertEquals(maxFrames, bounded.getFrameCount());
		Assert.assertArrayEquals(full.getChannelData(0).toArray(0, maxFrames),
				bounded.getChannelData(0).toArray(0, maxFrames), 1e-5);
	}

	/**
	 * Asserts that an action is refused with an {@link IllegalArgumentException} of the given
	 * message.
	 *
	 * @param action  the action
	 * @param message the message expected
	 */
	private static void assertRefused(Runnable action, String message) {
		try {
			action.run();
		} catch (IllegalArgumentException e) {
			Assert.assertEquals(message, e.getMessage());
			return;
		}

		Assert.fail("Expected the refusal: " + message);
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

	/**
	 * {@link WaveData#atRate(int, int)} converts each channel as {@link WaveData#mono(int, int)}
	 * converts mono audio and keeps at most the requested frames, whether the computation is
	 * optimized first ({@code evaluate()}) or run as it is ({@code get().evaluate()}, as an
	 * autoencoder runs its input).
	 */
	@Test(timeout = 60000)
	public void atRateKeepsChannels() {
		int frames = 600;
		PackedCollection samples = new PackedCollection(2, frames).randnFill();
		WaveData stereo = new WaveData(samples, 48000);

		for (int rate : new int[] { 16000, 96000 }) {
			PackedCollection converted = stereo.atRate(rate, 150).evaluate();
			Assert.assertArrayEquals(new int[] { 2, 150 }, converted.getShape().extent());

			PackedCollection unoptimized = stereo.atRate(rate, 150).get().evaluate();

			for (int c = 0; c < 2; c++) {
				double[] channel = mono(stereo.getChannelData(c), 48000).mono(rate, 150)
						.getChannelData(0).toArray(0, 150);
				Assert.assertArrayEquals(channel, converted.toArray(c * 150, 150), 1e-6);
				Assert.assertArrayEquals(channel, unoptimized.toArray(c * 150, 150), 1e-6);
			}
		}

		Assert.assertFalse("the source is left alone", samples.isDestroyed());
	}

	/**
	 * A channel is converted exactly as the same audio alone is, however many frames the
	 * channels before it hold. On a single-precision backend a source frame is exact as an index
	 * only below 2<sup>24</sup>, which each channel here is well within and the two together
	 * are not.
	 */
	@Test(timeout = 240000)
	public void atRateReadsEveryChannelOfLongAudioExactly() {
		int frames = 9_000_000;
		int tail = 3000;
		int length = WaveData.resampledFrameCount(frames, 48000, 16000);

		try (PackedCollection samples = new PackedCollection(2, frames)) {
			PackedCollection second = samples.range(shape(frames), frames);
			second.randnFill();

			try (PackedCollection alone = mono(second, 48000).atRate(16000, length).evaluate();
				 PackedCollection converted = new WaveData(samples, 48000).atRate(16000, length).evaluate()) {
				Assert.assertArrayEquals(alone.toArray(length - tail, tail),
						converted.toArray(2 * length - tail, tail), 1e-5);
			}
		}
	}

	/** Audio already at the requested rate keeps its samples, up to the requested frames. */
	@Test(timeout = 60000)
	public void atRateKeepsAudioAlreadyAtTheRate() {
		WaveData audio = mono(ramp0to3(), 44100);
		Assert.assertArrayEquals(new double[] { 0.0, 1.0, 2.0, 3.0 },
				audio.atRate(44100, 8).evaluate().toArray(), 0.0);
		Assert.assertArrayEquals(new double[] { 0.0, 1.0 },
				audio.atRate(44100, 2).evaluate().toArray(), 0.0);
	}

	/**
	 * When there is no channel to add or drop and no frame to pad, conforming is the same
	 * computation as {@link WaveData#atRate(int, int)}, at the audio's own rate and at another.
	 */
	@Test(timeout = 60000)
	public void conformIsAtRateWhenNothingIsFitted() {
		WaveData stereo = new WaveData(new PackedCollection(2, 600).randnFill(), 48000);

		for (int rate : new int[] { 48000, 16000 }) {
			for (int frames : new int[] { 600, 150 }) {
				if (WaveData.resampledFrameCount(600, 48000, rate) < frames) continue;

				String expected = Signature.of(stereo.atRate(rate, frames));
				Assert.assertNotNull(expected);
				Assert.assertEquals(expected, Signature.of(stereo.conform(rate, 2, frames)));
				Assert.assertArrayEquals(stereo.atRate(rate, frames).evaluate().toArray(),
						stereo.conform(rate, 2, frames).evaluate().toArray(), 0.0);
			}
		}
	}

	/**
	 * Audio with more channels than a kernel takes arguments is converted to another rate, and its
	 * last channel repeated, as each of its channels is alone.
	 */
	@Test(timeout = 240000)
	public void conformManyChannelsAtAnotherRate() {
		int channels = 40;
		WaveData audio = new WaveData(new PackedCollection(channels, 300).randnFill(), 48000);

		PackedCollection conformed = audio.conform(16000, channels + 2, 110).evaluate();
		Assert.assertArrayEquals(new int[] { channels + 2, 110 }, conformed.getShape().extent());

		for (int c : new int[] { 0, 17, channels - 1, channels + 1 }) {
			double[] channel = mono(audio.getChannelData(Math.min(c, channels - 1)), 48000)
					.mono(16000, 100).getChannelData(0).toArray(0, 100);
			Assert.assertArrayEquals(channel, conformed.toArray(c * 110, 100), 1e-6);
			Assert.assertArrayEquals(new double[10], conformed.toArray(c * 110 + 100, 10), 0.0);
		}
	}

	/**
	 * Conforming at another rate gives the converted samples, truncated or padded, with the
	 * channels filled as {@link WaveData#conform(int, int, int)} fills them.
	 */
	@Test(timeout = 60000)
	public void conformAtAnotherRate() {
		PackedCollection samples = new PackedCollection(600).randnFill();
		WaveData audio = mono(samples, 48000);

		double[] expected = audio.mono(16000, 200).getChannelData(0).toArray();
		PackedCollection conformed = audio.conform(16000, 2, 250).evaluate();
		Assert.assertArrayEquals(new int[] { 2, 250 }, conformed.getShape().extent());

		for (int c = 0; c < 2; c++) {
			Assert.assertArrayEquals(expected, conformed.toArray(c * 250, 200), 1e-6);
			Assert.assertArrayEquals(new double[50], conformed.toArray(c * 250 + 200, 50), 0.0);
		}
	}
}
