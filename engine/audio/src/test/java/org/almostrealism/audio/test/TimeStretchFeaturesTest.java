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

package org.almostrealism.audio.test;

import org.almostrealism.audio.TimeStretchFeatures;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.time.TemporalFeatures;
import org.almostrealism.util.TestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Tests for {@link TimeStretchFeatures}: that time-stretch preserves pitch while scaling duration,
 * that pitch-shift scales pitch while preserving duration, and that both are free of NaN/clipping
 * and reject invalid input. Frequency is measured by interpolated zero crossings, which is accurate
 * to well within the cents tolerances asserted.
 */
public class TimeStretchFeaturesTest extends TestSuiteBase implements TimeStretchFeatures, TestFeatures {

	/** The sample rate of the synthetic test signals, in Hz. */
	private static final int SAMPLE_RATE = 44100;

	/**
	 * A time-stretched sine keeps its frequency across a range of ratios. This is the defining
	 * property: stretching changes duration, not pitch.
	 */
	@Test(timeout = 240000)
	public void stretchPreservesFrequency() {
		double frequency = 440.0;
		int length = 22050;
		WaveData source = tone(frequency, length);
		double inputFrequency = measureFrequency(source.getData(), 0, length);

		for (double ratio : new double[] { 0.5, 1.0, 1.5, 2.0 }) {
			WaveData stretched = timeStretch(source, ratio);
			PackedCollection data = stretched.getData();
			int frames = stretched.getFrameCount();

			assertNoNaN(data, frames);
			double outputFrequency = measureFrequency(data, 1024, frames - 1024);
			assertCents("ratio " + ratio, inputFrequency, outputFrequency, 25.0);
		}
	}

	/**
	 * The time-stretched output duration scales with the ratio. Measured over a signal much longer
	 * than one analysis frame, so the frame-edge discrepancy is a small fraction of the length.
	 */
	@Test(timeout = 240000)
	public void stretchScalesDuration() {
		int fftSize = 1024;
		int overlap = 4;
		int analysisHop = fftSize / overlap;
		int length = 20000;
		WaveData source = tone(440.0, length);
		int numFrames = TemporalFeatures.computeNumFrames(length, fftSize, analysisHop);

		for (double ratio : new double[] { 0.5, 1.5, 2.0 }) {
			int synthesisHop = Math.max(1, (int) Math.round(analysisHop * ratio));
			int expected = (numFrames - 1) * synthesisHop + fftSize;

			WaveData stretched = timeStretch(source, ratio, fftSize, overlap);
			Assert.assertEquals("ratio " + ratio, expected, stretched.getFrameCount());

			// the effective duration ratio converges on the requested ratio as the signal grows
			double measured = stretched.getFrameCount() / (double) length;
			assertTrue("ratio " + ratio + " measured " + measured,
					Math.abs(measured - ratio) < 0.08 * ratio);
		}
	}

	/**
	 * A pitch-shifted sine lands on {@code 440 * 2^(s/12)} within a cents tolerance for both upward
	 * and downward and fractional shifts.
	 */
	@Test(timeout = 300000)
	public void pitchShiftHitsTargetFrequency() {
		double frequency = 440.0;
		int length = 22050;
		WaveData source = tone(frequency, length);

		for (double semitones : new double[] { -12.0, -5.0, -0.5, 3.5, 7.0 }) {
			WaveData shifted = pitchShift(source, semitones);
			int frames = shifted.getFrameCount();
			assertNoNaN(shifted.getData(), frames);

			double expected = frequency * Math.pow(2.0, semitones / 12.0);
			double measured = measureFrequency(shifted.getData(), 1024, frames - 1024) * SAMPLE_RATE;
			assertCents("semitones " + semitones, expected / SAMPLE_RATE, measured / SAMPLE_RATE, 30.0);
		}
	}

	/**
	 * Pitch-shift preserves the input duration (within one frame), unlike time-stretch.
	 */
	@Test(timeout = 240000)
	public void pitchShiftPreservesDuration() {
		WaveData source = tone(440.0, 22050);

		for (double semitones : new double[] { -7.0, 7.0 }) {
			WaveData shifted = pitchShift(source, semitones);
			double measured = shifted.getFrameCount() / (double) source.getFrameCount();
			assertTrue("semitones " + semitones + " measured " + measured,
					Math.abs(measured - 1.0) < 0.05);
		}
	}

	/**
	 * An identity pitch-shift (ratio 1.0) resamples at the source rate, which makes
	 * {@link WaveData#resample} return an alias of the stretched intermediate rather than a fresh
	 * buffer. The result must still hold valid, finite audio at the original frequency for both mono
	 * and stereo: this guards that releasing the intermediate does not corrupt an output that was
	 * copied out of that alias.
	 */
	@Test(timeout = 300000)
	public void pitchShiftIdentityPreservesSignal() {
		double frequency = 440.0;
		int length = 22050;
		WaveData mono = tone(frequency, length);

		WaveData shifted = pitchShiftRatio(mono, 1.0);
		int frames = shifted.getFrameCount();
		Assert.assertEquals(1, shifted.getChannelCount());
		Assert.assertFalse(shifted.getData().isDestroyed());
		assertNoNaN(shifted.getData(), frames);
		double measured = measureFrequency(shifted.getData(), 1024, frames - 1024) * SAMPLE_RATE;
		assertCents("mono identity", frequency, measured, 30.0);

		double leftFrequency = 330.0;
		double rightFrequency = 550.0;
		PackedCollection data = new PackedCollection(shape(2, length));
		sin(integers(0, length).multiply(2.0 * Math.PI * leftFrequency / SAMPLE_RATE))
				.into(data.range(shape(length).traverseEach(), 0)).evaluate();
		sin(integers(0, length).multiply(2.0 * Math.PI * rightFrequency / SAMPLE_RATE))
				.into(data.range(shape(length).traverseEach(), length)).evaluate();
		WaveData stereo = new WaveData(data, SAMPLE_RATE);

		WaveData stereoShifted = pitchShiftRatio(stereo, 1.0);
		int stereoFrames = stereoShifted.getFrameCount();
		Assert.assertEquals(2, stereoShifted.getChannelCount());
		Assert.assertFalse(stereoShifted.getData().isDestroyed());
		double left = measureFrequency(stereoShifted.getChannelData(0), 1024, stereoFrames - 1024) * SAMPLE_RATE;
		double right = measureFrequency(stereoShifted.getChannelData(1), 1024, stereoFrames - 1024) * SAMPLE_RATE;
		assertCents("stereo identity left", leftFrequency, left, 30.0);
		assertCents("stereo identity right", rightFrequency, right, 30.0);
	}

	/**
	 * Each channel of a stereo signal is stretched coherently: a left/right pair at different
	 * frequencies keeps both frequencies, and the result stays two channels.
	 */
	@Test(timeout = 240000)
	public void stereoStretchKeepsBothChannels() {
		int length = 22050;
		double leftFrequency = 330.0;
		double rightFrequency = 550.0;

		PackedCollection data = new PackedCollection(shape(2, length));
		sin(integers(0, length).multiply(2.0 * Math.PI * leftFrequency / SAMPLE_RATE))
				.into(data.range(shape(length).traverseEach(), 0)).evaluate();
		sin(integers(0, length).multiply(2.0 * Math.PI * rightFrequency / SAMPLE_RATE))
				.into(data.range(shape(length).traverseEach(), length)).evaluate();
		WaveData source = new WaveData(data, SAMPLE_RATE);

		WaveData stretched = timeStretch(source, 1.5);
		Assert.assertEquals(2, stretched.getChannelCount());

		int frames = stretched.getFrameCount();
		double left = measureFrequency(stretched.getChannelData(0), 1024, frames - 1024) * SAMPLE_RATE;
		double right = measureFrequency(stretched.getChannelData(1), 1024, frames - 1024) * SAMPLE_RATE;
		assertCents("left", leftFrequency, left, 25.0);
		assertCents("right", rightFrequency, right, 25.0);
	}

	/**
	 * A full-scale broadband input stretched by the vocoder produces no NaN/Inf, and its RMS is
	 * preserved within tolerance. The plan drives the broadband case at headroom and checks RMS
	 * rather than a hard peak bound, because a phase vocoder changes the crest factor and a
	 * full-scale input can legitimately exceed unity peak even with exact overlap-add normalisation.
	 */
	@Test(timeout = 240000)
	public void broadbandStaysFiniteAndPreservesEnergy() {
		int length = 20000;
		PackedCollection data = new PackedCollection(shape(length));
		rand(shape(length)).multiply(2.0).subtract(1.0).multiply(0.5)
				.into(data.traverseEach()).evaluate();
		WaveData source = new WaveData(data, SAMPLE_RATE);
		double inputRms = rms(data, 0, length);

		WaveData stretched = timeStretch(source, 1.5);
		int frames = stretched.getFrameCount();
		assertNoNaN(stretched.getData(), frames);

		double outputRms = rms(stretched.getData(), 1024, frames - 1024);
		assertTrue("RMS " + inputRms + " -> " + outputRms,
				outputRms > 0.5 * inputRms && outputRms < 2.0 * inputRms);
	}

	/**
	 * Extreme but valid ratios and semitone shifts still behave: a sine stretched by 0.25x and 4.0x
	 * keeps its frequency, and a tone shifted by -24 and +24 semitones lands two octaves away.
	 */
	@Test(timeout = 300000)
	public void edgeRatiosAndSemitones() {
		double frequency = 440.0;
		int length = 22050;
		WaveData source = tone(frequency, length);
		double inputFrequency = measureFrequency(source.getData(), 0, length);

		for (double ratio : new double[] { 0.25, 4.0 }) {
			// a higher overlap keeps the synthesis frames overlapping even at a large stretch,
			// where the default 4x overlap would collapse to non-overlapping synthesis frames
			WaveData stretched = timeStretch(source, ratio, 2048, 8);
			int frames = stretched.getFrameCount();
			assertNoNaN(stretched.getData(), frames);
			double measured = measureFrequency(stretched.getData(), 2048, frames - 2048);
			assertCents("ratio " + ratio, inputFrequency, measured, 35.0);
		}

		for (double semitones : new double[] { -24.0, 24.0 }) {
			WaveData shifted = pitchShift(source, semitones);
			int frames = shifted.getFrameCount();
			assertNoNaN(shifted.getData(), frames);
			double expected = frequency * Math.pow(2.0, semitones / 12.0);
			double measured = measureFrequency(shifted.getData(), 1024, frames - 1024) * SAMPLE_RATE;
			assertCents("semitones " + semitones, expected / SAMPLE_RATE, measured / SAMPLE_RATE, 50.0);
		}
	}

	/**
	 * A large stretch through the default settings stays continuous. At ratio 4 the default 4x
	 * overlap would make the synthesis hop equal to the FFT size, leaving the zero-valued Hann
	 * endpoints as periodic dropouts; the default overload must instead raise the overlap. A
	 * dropout in a 440 Hz sine shows up as a sample-to-sample jump far above the sine's own
	 * maximum slope of {@code 2 * pi * 440 / 44100}, about 0.063 per sample at unit amplitude.
	 */
	@Test(timeout = 300000)
	public void largeDefaultStretchHasNoDropouts() {
		double frequency = 440.0;
		int length = 22050;
		WaveData source = tone(frequency, length);
		double inputFrequency = measureFrequency(source.getData(), 0, length);

		WaveData stretched = timeStretch(source, 4.0);
		PackedCollection data = stretched.getData();
		int frames = stretched.getFrameCount();
		assertNoNaN(data, frames);
		assertTrue("frames " + frames, frames > 3 * length);

		int start = 2048;
		int end = frames - 2048;
		double maxJump = 0.0;
		double previous = data.toDouble(start);
		for (int i = start + 1; i < end; i++) {
			double value = data.toDouble(i);
			maxJump = Math.max(maxJump, Math.abs(value - previous));
			previous = value;
		}
		assertTrue("max sample-to-sample jump " + maxJump, maxJump < 0.25);
		assertTrue("rms " + rms(data, start, end), rms(data, start, end) > 0.3);
		assertCents("ratio 4.0", inputFrequency, measureFrequency(data, start, end), 35.0);
	}

	/**
	 * Explicit STFT settings whose synthesis hop would exceed half the FFT size are rejected: such a
	 * hop leaves output samples covered only by the near-zero ends of a single window (or by none
	 * at all once the hop exceeds the window), so the stretch would be filled with gaps. The
	 * boundary hop of exactly half the FFT size is accepted.
	 */
	@Test(timeout = 120000)
	public void synthesisHopBeyondHalfWindowIsRejected() {
		WaveData source = tone(440.0, 8192);

		// hop 512 * 4 = 2048, equal to the FFT size
		assertRejects(() -> timeStretch(source, 4.0, 2048, 4));
		// hop 512 * 2.5 = 1280, between half the FFT size and the FFT size
		assertRejects(() -> timeStretch(source, 2.5, 2048, 4));
		// hop 512 * 8 = 4096, larger than the window
		assertRejects(() -> timeStretch(source, 8.0, 2048, 4));
		// a ratio too large for any overlap of the default frame size
		assertRejects(() -> timeStretch(source, 2000.0));

		WaveData boundary = timeStretch(source, 2.0, 2048, 4);
		int numFrames = TemporalFeatures.computeNumFrames(8192, 2048, 512);
		Assert.assertEquals((numFrames - 1) * 1024 + 2048, boundary.getFrameCount());
	}

	/**
	 * Pitch-shift returns exactly the source's frame count for large shifts in both directions and
	 * for stereo, even though the intermediate stretch is frame-quantised: with 2048/512 framing a
	 * 22050-frame source resamples to 24064 frames at {@code alpha = 0.5} and 20480 frames at
	 * {@code alpha = 4}, so the result must be cropped or zero-extended to the source length.
	 */
	@Test(timeout = 300000)
	public void pitchShiftKeepsExactSourceLength() {
		double frequency = 440.0;
		int length = 22050;
		WaveData source = tone(frequency, length);

		for (double semitones : new double[] { -12.0, 24.0 }) {
			WaveData shifted = pitchShift(source, semitones);
			Assert.assertEquals("semitones " + semitones, length, shifted.getFrameCount());
			assertNoNaN(shifted.getData(), length);

			double expected = frequency * Math.pow(2.0, semitones / 12.0);
			double measured = measureFrequency(shifted.getData(), 1024, length - 4096) * SAMPLE_RATE;
			assertCents("semitones " + semitones, expected, measured, 50.0);
		}

		PackedCollection data = new PackedCollection(shape(2, length));
		sin(integers(0, length).multiply(2.0 * Math.PI * 330.0 / SAMPLE_RATE))
				.into(data.range(shape(length).traverseEach(), 0)).evaluate();
		sin(integers(0, length).multiply(2.0 * Math.PI * 550.0 / SAMPLE_RATE))
				.into(data.range(shape(length).traverseEach(), length)).evaluate();
		WaveData stereoShifted = pitchShift(new WaveData(data, SAMPLE_RATE), -12.0);
		Assert.assertEquals(2, stereoShifted.getChannelCount());
		Assert.assertEquals(length, stereoShifted.getFrameCount());
		double left = measureFrequency(stereoShifted.getChannelData(0), 1024, length - 4096) * SAMPLE_RATE;
		double right = measureFrequency(stereoShifted.getChannelData(1), 1024, length - 4096) * SAMPLE_RATE;
		assertCents("stereo left", 165.0, left, 50.0);
		assertCents("stereo right", 275.0, right, 50.0);
	}

	/**
	 * Time-stretching a click train keeps its transients temporally resolvable: the output has the
	 * same number of impulse peaks as the input, and their spacing scales by the ratio. This is the
	 * property that justifies choosing a method that does not merge or lose percussive onsets; the
	 * further sharpening of each onset (a transient-aware hop reset) is a tracked refinement that
	 * does not change these counts.
	 */
	@Test(timeout = 240000)
	public void clickTrainTransientsStayResolvable() {
		int spacing = 4096;
		int impulses = 7;
		int length = spacing * impulses;

		PackedCollection data = new PackedCollection(shape(length));
		greaterThan(c(0.5), mod(integers(0, length), c((double) spacing)), c(1.0), c(0.0))
				.into(data.traverseEach()).evaluate();
		WaveData source = new WaveData(data, SAMPLE_RATE);
		int inputPeaks = countPeaks(source.getData(), 0, length, spacing / 2);

		for (double ratio : new double[] { 1.5, 2.0 }) {
			WaveData stretched = timeStretch(source, ratio);
			int frames = stretched.getFrameCount();
			assertNoNaN(stretched.getData(), frames);

			// distinct onsets must stay resolvable: a refractory gap of half the expected output
			// spacing groups the (smeared) ringing of one onset without merging adjacent onsets
			int refractory = (int) (spacing * ratio / 2);
			int outputPeaks = countPeaks(stretched.getData(), 0, frames, refractory);
			assertTrue("ratio " + ratio + " peaks " + outputPeaks + " vs " + inputPeaks,
					Math.abs(outputPeaks - inputPeaks) <= 1);

			double measuredSpacing = peakSpacing(stretched.getData(), 0, frames, refractory);
			assertTrue("ratio " + ratio + " spacing " + measuredSpacing + " vs " + (spacing * ratio),
					Math.abs(measuredSpacing - spacing * ratio) < 0.15 * spacing * ratio);

			// the transient-aware hop reset keeps each onset's energy concentrated near its peak
			// rather than smeared across the gap: most output energy lies within one frame of a peak
			int window = 2048;
			int[] peaks = peakPositions(stretched.getData(), 0, frames, refractory);
			double total = energy(stretched.getData(), 0, frames);
			double nearPeaks = 0.0;
			for (int peak : peaks) {
				nearPeaks += energy(stretched.getData(), Math.max(0, peak - window), Math.min(frames, peak + window));
			}
			assertTrue("ratio " + ratio + " energy concentration " + (nearPeaks / total),
					nearPeaks / total > 0.6);
		}
	}

	/**
	 * A clip shorter than one analysis frame is handled (zero-padded) rather than crashing.
	 */
	@Test(timeout = 120000)
	public void shortInputIsHandled() {
		PackedCollection data = new PackedCollection(shape(500));
		sin(integers(0, 500).multiply(2.0 * Math.PI * 440.0 / SAMPLE_RATE))
				.into(data.traverseEach()).evaluate();
		WaveData source = new WaveData(data, SAMPLE_RATE);

		WaveData stretched = timeStretch(source, 2.0);
		Assert.assertNotNull(stretched);
		assertTrue(stretched.getFrameCount() > 0);
		assertNoNaN(stretched.getData(), stretched.getFrameCount());
	}

	/**
	 * Padding a clip shorter than one analysis frame does not change its output duration: the
	 * stretched result is trimmed back to {@code round(frames * synthesisHop / analysisHop)}, and a
	 * pitch-shift of the same short clip keeps its original length.
	 */
	@Test(timeout = 120000)
	public void shortInputKeepsRequestedDuration() {
		int length = 500;
		WaveData source = tone(440.0, length);

		WaveData doubled = timeStretch(source, 2.0);
		Assert.assertEquals(2 * length, doubled.getFrameCount());
		assertNoNaN(doubled.getData(), doubled.getFrameCount());

		WaveData halved = timeStretch(source, 0.5);
		Assert.assertEquals(length / 2, halved.getFrameCount());

		WaveData shifted = pitchShift(source, 7.0);
		assertTrue("frames " + shifted.getFrameCount(), Math.abs(shifted.getFrameCount() - length) <= 2);
		assertNoNaN(shifted.getData(), shifted.getFrameCount());
	}

	/**
	 * A stereo clip shorter than one analysis frame takes the path that releases both the padded
	 * analysis copy and each channel's reconstructed intermediate. The caller's source must survive
	 * unchanged, and the result must be live, two channels of the requested length, and finite.
	 */
	@Test(timeout = 120000)
	public void shortStereoInputReleasesOnlyIntermediates() {
		int length = 500;
		PackedCollection data = new PackedCollection(shape(2, length));
		sin(integers(0, length).multiply(2.0 * Math.PI * 440.0 / SAMPLE_RATE))
				.into(data.range(shape(length).traverseEach(), 0)).evaluate();
		sin(integers(0, length).multiply(2.0 * Math.PI * 660.0 / SAMPLE_RATE))
				.into(data.range(shape(length).traverseEach(), length)).evaluate();
		WaveData source = new WaveData(data, SAMPLE_RATE);
		double[] before = data.toArray(0, 2 * length);

		WaveData stretched = timeStretch(source, 2.0);

		Assert.assertFalse(data.isDestroyed());
		Assert.assertNotNull(source.getData());
		Assert.assertArrayEquals(before, data.toArray(0, 2 * length), 0.0);

		Assert.assertEquals(2, stretched.getChannelCount());
		Assert.assertEquals(2 * length, stretched.getFrameCount());
		Assert.assertFalse(stretched.getData().isDestroyed());
		assertNoNaN(stretched.getChannelData(0), 2 * length);
		assertNoNaN(stretched.getChannelData(1), 2 * length);
		assertTrue(rms(stretched.getChannelData(0), 0, 2 * length) > 0.0);
		assertTrue(rms(stretched.getChannelData(1), 0, 2 * length) > 0.0);
	}

	/**
	 * A mono clip shorter than one analysis frame takes the padded path whose stretched intermediate
	 * is longer than the trimmed output. The result must be a fresh owned buffer, not a shorter view
	 * aliasing that intermediate, so the caller's source survives unchanged and the result is live,
	 * mono, the requested length, and finite.
	 */
	@Test(timeout = 120000)
	public void shortMonoInputReleasesOnlyIntermediates() {
		int length = 500;
		WaveData source = tone(440.0, length);
		PackedCollection data = source.getData();
		double[] before = data.toArray(0, length);

		WaveData stretched = timeStretch(source, 2.0);

		Assert.assertFalse(data.isDestroyed());
		Assert.assertArrayEquals(before, data.toArray(0, length), 0.0);

		Assert.assertEquals(1, stretched.getChannelCount());
		Assert.assertEquals(2 * length, stretched.getFrameCount());
		Assert.assertFalse(stretched.getData().isDestroyed());
		assertNoNaN(stretched.getChannelData(0), 2 * length);
		assertTrue(rms(stretched.getChannelData(0), 0, 2 * length) > 0.0);
	}

	/**
	 * Ratios that cannot be represented by an integer synthesis hop or an integer resampling rate
	 * are rejected rather than silently clamped to a different stretch or shift.
	 */
	@Test(timeout = 60000)
	public void unrepresentableRatiosAreRejected() {
		WaveData source = tone(440.0, 4096);

		// 512 * 1e-4 rounds to a zero hop, which would previously have been clamped to one sample
		assertRejects(() -> timeStretch(source, 1e-4));
		// the synthesis hop exceeds the int range
		assertRejects(() -> timeStretch(source, 1e10));
		// a hop that fits in an int but exceeds half of any default frame size the overlap can reach
		assertRejects(() -> timeStretch(source, 2e6));
		// sampleRate / alpha exceeds the int range
		assertRejects(() -> pitchShiftRatio(source, 1e-6));
		// sampleRate / alpha rounds to zero, which would previously have been clamped to one
		assertRejects(() -> pitchShiftRatio(source, 1e6));
	}

	/**
	 * The stretched-length overflow guard in {@code stretchPadded} rejects settings whose
	 * reconstructed length would exceed the integer buffer range, before any buffer is allocated or
	 * STFT graph is built. The default overloads cannot reach this guard because they cap the
	 * synthesis hop at half a {@value TimeStretchFeatures#DEFAULT_FFT_SIZE}-sample frame; a large
	 * frame size with full overlap drives the hop and frame count high enough to overflow {@code int}
	 * for a source of only a few hundred thousand frames, so explicit settings are used here.
	 */
	@Test(timeout = 60000)
	public void stretchedLengthOverflowIsRejected() {
		int fftSize = 65536;
		int overlap = fftSize;
		int frames = 131072;
		WaveData source = new WaveData(new PackedCollection(shape(frames)), SAMPLE_RATE);

		// analysisHop 1, synthesisHop 32768 (= fftSize / 2): (numFrames - 1) * synthesisHop + fftSize
		// overflows int, so the guard throws before the STFT graph is built or evaluated
		assertRejects(() -> timeStretch(source, (double) (fftSize / 2), fftSize, overlap));
	}

	/**
	 * Invalid arguments are rejected with a clear exception rather than producing a silent wrong
	 * result.
	 */
	@Test(timeout = 60000)
	public void invalidArgumentsAreRejected() {
		WaveData source = tone(440.0, 4096);

		assertRejects(() -> timeStretch(source, 0.0));
		assertRejects(() -> timeStretch(source, -1.0));
		assertRejects(() -> pitchShift(source, Double.NaN));
		assertRejects(() -> pitchShiftRatio(source, 0.0));
	}

	/**
	 * Asserts that running the given operation throws {@link IllegalArgumentException}.
	 *
	 * @param operation the operation expected to reject its input
	 */
	private void assertRejects(Runnable operation) {
		try {
			operation.run();
			Assert.fail("Expected IllegalArgumentException");
		} catch (IllegalArgumentException expected) {
			// expected
		}
	}

	/**
	 * Builds a mono sine {@link WaveData} at the test sample rate.
	 *
	 * @param frequency the tone frequency in Hz
	 * @param length    the number of frames
	 * @return the tone
	 */
	private WaveData tone(double frequency, int length) {
		PackedCollection data = new PackedCollection(shape(length));
		sin(integers(0, length).multiply(2.0 * Math.PI * frequency / SAMPLE_RATE))
				.into(data.traverseEach()).evaluate();
		return new WaveData(data, SAMPLE_RATE);
	}

	/**
	 * Estimates the fundamental frequency, in cycles per sample, of a region of a signal from the
	 * span between its first and last interpolated upward zero crossings. Interpolating the crossing
	 * position to sub-sample resolution makes the estimate accurate to far better than a sample over
	 * the hundreds of cycles the tests use.
	 *
	 * @param signal the signal
	 * @param start  the first sample of the region
	 * @param end    one past the last sample of the region
	 * @return the estimated frequency in cycles per sample, or 0 if fewer than two crossings
	 */
	private double measureFrequency(PackedCollection signal, int start, int end) {
		double first = -1.0;
		double last = -1.0;
		int count = 0;
		double previous = signal.toDouble(start);
		for (int i = start + 1; i < end; i++) {
			double value = signal.toDouble(i);
			if (previous < 0.0 && value >= 0.0) {
				double position = (i - 1) + (value == previous ? 0.0 : -previous / (value - previous));
				if (first < 0.0) first = position;
				last = position;
				count++;
			}
			previous = value;
		}
		return count < 2 ? 0.0 : (count - 1) / (last - first);
	}

	/**
	 * Counts impulse peaks in a region: clusters of samples whose magnitude exceeds a fraction of
	 * the region's peak, separated by at least a refractory gap, each counted once.
	 *
	 * @param signal     the signal
	 * @param start      the first sample of the region
	 * @param end        one past the last sample of the region
	 * @param refractory the minimum gap between distinct peaks
	 * @return the number of distinct peaks
	 */
	private int countPeaks(PackedCollection signal, int start, int end, int refractory) {
		return peakPositions(signal, start, end, refractory).length;
	}

	/**
	 * Returns the mean spacing between consecutive impulse peaks in a region.
	 *
	 * @param signal     the signal
	 * @param start      the first sample of the region
	 * @param end        one past the last sample of the region
	 * @param refractory the minimum gap between distinct peaks
	 * @return the mean inter-peak spacing, or 0 if fewer than two peaks
	 */
	private double peakSpacing(PackedCollection signal, int start, int end, int refractory) {
		int[] peaks = peakPositions(signal, start, end, refractory);
		if (peaks.length < 2) return 0.0;
		return (peaks[peaks.length - 1] - peaks[0]) / (double) (peaks.length - 1);
	}

	/**
	 * Locates impulse-peak positions in a region: the first sample of each cluster of samples whose
	 * magnitude exceeds 30% of the region's peak magnitude, where clusters are separated by the
	 * refractory gap so that the ringing around one onset is not counted as several.
	 *
	 * @param signal     the signal
	 * @param start      the first sample of the region
	 * @param end        one past the last sample of the region
	 * @param refractory the minimum gap between distinct peaks
	 * @return the peak positions, in sample order
	 */
	private int[] peakPositions(PackedCollection signal, int start, int end, int refractory) {
		double peak = 0.0;
		for (int i = start; i < end; i++) {
			peak = Math.max(peak, Math.abs(signal.toDouble(i)));
		}
		double threshold = 0.3 * peak;

		List<Integer> positions = new ArrayList<>();
		int last = -refractory - 1;
		for (int i = start; i < end; i++) {
			if (Math.abs(signal.toDouble(i)) > threshold && i - last > refractory) {
				positions.add(i);
				last = i;
			}
		}
		return positions.stream().mapToInt(Integer::intValue).toArray();
	}

	/**
	 * Computes the total energy (sum of squared samples) of a region of a signal.
	 *
	 * @param signal the signal
	 * @param start  the first sample of the region
	 * @param end    one past the last sample of the region
	 * @return the summed squared amplitude
	 */
	private double energy(PackedCollection signal, int start, int end) {
		double sum = 0.0;
		for (int i = start; i < end; i++) {
			double value = signal.toDouble(i);
			sum += value * value;
		}
		return sum;
	}

	/**
	 * Computes the root-mean-square of a region of a signal.
	 *
	 * @param signal the signal
	 * @param start  the first sample of the region
	 * @param end    one past the last sample of the region
	 * @return the RMS amplitude
	 */
	private double rms(PackedCollection signal, int start, int end) {
		double sum = 0.0;
		for (int i = start; i < end; i++) {
			double value = signal.toDouble(i);
			sum += value * value;
		}
		return Math.sqrt(sum / (end - start));
	}

	/**
	 * Asserts a region of a signal contains no NaN or infinite samples.
	 *
	 * @param signal the signal
	 * @param length the number of samples to check
	 */
	private void assertNoNaN(PackedCollection signal, int length) {
		for (int i = 0; i < length; i++) {
			assertTrue("NaN/Inf at " + i, Double.isFinite(signal.toDouble(i)));
		}
	}

	/**
	 * Asserts a measured frequency is within a cents tolerance of an expected frequency.
	 *
	 * @param message   an identifying message
	 * @param expected  the expected frequency (same units as {@code measured})
	 * @param measured  the measured frequency
	 * @param cents     the tolerance in cents
	 */
	private void assertCents(String message, double expected, double measured, double cents) {
		double error = 1200.0 * Math.log(measured / expected) / Math.log(2.0);
		assertTrue(message + ": expected " + expected + ", measured " + measured +
				" (" + error + " cents)", Math.abs(error) < cents);
	}
}
