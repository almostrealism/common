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
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;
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

	/** The signal-to-noise ratio of a full-scale sine quantised to 16 bits, {@code 6.02 * 16 + 1.76} dB. */
	private static final double SIXTEEN_BIT_SNR = 6.02 * 16 + 1.76;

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
	 * The time-stretched output duration scales with the ratio: it is exactly the source length
	 * scaled by the integer-hop ratio {@code synthesisHop / analysisHop}, rounded to a whole frame.
	 */
	@Test(timeout = 240000)
	public void stretchScalesDuration() {
		int fftSize = 1024;
		int overlap = 4;
		int analysisHop = fftSize / overlap;
		int length = 20000;
		WaveData source = tone(440.0, length);

		for (double ratio : new double[] { 0.5, 1.5, 2.0 }) {
			int synthesisHop = Math.max(1, (int) Math.round(analysisHop * ratio));
			int expected = (int) Math.round(length * synthesisHop / (double) analysisHop);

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
		Assert.assertEquals(2 * 8192, boundary.getFrameCount());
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
	 * property that justifies choosing a method that does not merge or lose percussive onsets. The
	 * transient-aware hop reset also keeps most of each onset's energy near it; its pre-echo and
	 * spread are measured against the plain phase vocoder by {@code PhaseVocoderTransientTest}.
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
	 * A clip only a few samples long keeps the duration the requested hops give,
	 * {@code round(frames * round(512 * ratio) / 512)} at the default settings. Halving the frame
	 * down to a one-sample hop would round the synthesis hop to a different ratio (0.5 to 1, 1.3 to
	 * 1), so a 3-sample clip compressed by 0.5 must give 2 samples rather than 3.
	 */
	@Test(timeout = 120000)
	public void tinyInputKeepsRequestedDuration() {
		int[] lengths = {1, 3, 10, 37};
		double[] ratios = {0.5, 0.7, 1.3, 2.0};
		for (int length : lengths) {
			WaveData source = tone(440.0, length);
			for (double ratio : ratios) {
				int expected = (int) Math.max(1, Math.round(length * (double) Math.round(512 * ratio) / 512));
				WaveData stretched = timeStretch(source, ratio);
				Assert.assertEquals("length " + length + " ratio " + ratio,
						expected, stretched.getFrameCount());
				assertNoNaN(stretched.getData(), stretched.getFrameCount());
			}
		}
	}

	/**
	 * A clip shorter than one analysis frame is re-timed, not merely trimmed or zero-extended. A
	 * 500-frame tone stretched by 2 must carry the tone through the second half of its 1000-frame
	 * result instead of ending in silence, at the tone's frequency; and a clip whose two halves are
	 * different tones, compressed by 0.5, must keep the second half's tone in its 250-frame result
	 * instead of returning only the first 250 frames of the source.
	 */
	@Test(timeout = 120000)
	public void shortInputContentIsRetimed() {
		int length = 500;
		double frequency = 2205.0;
		WaveData source = tone(frequency, length);
		double inputRms = rms(source.getData(), 0, length);

		WaveData doubled = timeStretch(source, 2.0);
		Assert.assertEquals(2 * length, doubled.getFrameCount());
		double tailRms = rms(doubled.getData(), length, 2 * length);
		log("sub-frame stretch x2: input rms=" + inputRms + ", second-half rms=" + tailRms);

		double first = 2205.0;
		double second = 6615.0;
		int half = length / 2;
		PackedCollection data = new PackedCollection(shape(length));
		sin(integers(0, half).multiply(2.0 * Math.PI * first / SAMPLE_RATE))
				.into(data.range(shape(half).traverseEach(), 0)).evaluate();
		sin(integers(0, half).multiply(2.0 * Math.PI * second / SAMPLE_RATE))
				.into(data.range(shape(half).traverseEach(), half)).evaluate();

		WaveData halved = timeStretch(new WaveData(data, SAMPLE_RATE), 0.5);
		int frames = halved.getFrameCount();
		Assert.assertEquals(half, frames);
		double firstLevel = toneLevel(halved.getData(), 0, frames, first);
		double secondLevel = toneLevel(halved.getData(), 0, frames, second);
		log("sub-frame stretch x0.5: first-tone level=" + firstLevel + ", second-tone level=" + secondLevel);

		assertTrue("second half rms " + tailRms + " vs input rms " + inputRms, tailRms > 0.5 * inputRms);
		assertCents("sub-frame x2 tail", frequency / SAMPLE_RATE,
				measureFrequency(doubled.getData(), length, 2 * length - 50), 50.0);
		assertTrue("second-half tone level " + secondLevel + " vs first-half tone level " + firstLevel,
				secondLevel > 0.25 * firstLevel);
	}

	/**
	 * A clip shorter than one analysis frame is re-timed at a ratio whose synthesis hop rounds
	 * differently as the frame halves. At 1.3 the requested hops give 666/512 while a 32-sample hop
	 * gives 42/32, so the output lengths differ by a few samples; the frame must still be halved
	 * and the tone carried through the stretched tail at its frequency, at the duration the
	 * requested hops give. The same holds for a compression by 0.7.
	 */
	@Test(timeout = 120000)
	public void shortInputRetimedAtNonDyadicRatio() {
		int length = 500;
		double frequency = 2205.0;
		WaveData source = tone(frequency, length);
		double inputRms = rms(source.getData(), 0, length);

		WaveData stretched = timeStretch(source, 1.3);
		int frames = stretched.getFrameCount();
		Assert.assertEquals(Math.round(length * 666.0 / 512), frames);
		assertNoNaN(stretched.getData(), frames);
		double tailRms = rms(stretched.getData(), length, frames);
		log("sub-frame stretch x1.3: input rms=" + inputRms + ", tail rms=" + tailRms);
		assertTrue("tail rms " + tailRms + " vs input rms " + inputRms, tailRms > 0.5 * inputRms);
		assertCents("sub-frame x1.3 tail", frequency / SAMPLE_RATE,
				measureFrequency(stretched.getData(), length / 2, frames - 50), 50.0);

		WaveData compressed = timeStretch(source, 0.7);
		Assert.assertEquals(Math.round(length * 358.0 / 512), compressed.getFrameCount());
		assertNoNaN(compressed.getData(), compressed.getFrameCount());
	}

	/**
	 * Stretching a click train places each onset at {@code ratio * t}, not offset by the half-frame
	 * delay of the analysis window, and pitch-shifting it leaves each onset at {@code t}. The clicks
	 * sit on the analysis-hop grid, so the frame that resets on an onset is centred on it, and each
	 * output onset is located as the largest sample within half a click spacing of where it belongs.
	 */
	@Test(timeout = 300000)
	public void clickTrainOnsetsAlignWithStretchedTime() {
		int spacing = 4096;
		int impulses = 5;
		int length = spacing * impulses;
		int first = spacing / 2;

		PackedCollection data = new PackedCollection(shape(length));
		greaterThan(c(0.5), mod(integers(0, length).subtract(c((double) first)).add(c((double) length)),
				c((double) spacing)), c(1.0), c(0.0))
				.into(data.traverseEach()).evaluate();
		WaveData source = new WaveData(data, SAMPLE_RATE);
		List<String> errors = new ArrayList<>();
		boolean failed = false;

		for (double ratio : new double[] { 0.5, 1.5, 2.0 }) {
			WaveData stretched = timeStretch(source, ratio);
			int error = onsetError(stretched.getData(), stretched.getFrameCount(), first, spacing, impulses, ratio);
			log("stretch ratio " + ratio + ": largest onset displacement=" + error + " samples, frames=" +
					stretched.getFrameCount());
			errors.add("ratio " + ratio + " onset displacement " + error + ", frames " + stretched.getFrameCount());
			if (error > 4 || stretched.getFrameCount() != Math.round(length * ratio)) failed = true;
		}

		for (double semitones : new double[] { -7.0, 7.0 }) {
			WaveData shifted = pitchShift(source, semitones);
			Assert.assertEquals(length, shifted.getFrameCount());
			int error = onsetError(shifted.getData(), shifted.getFrameCount(), first, spacing, impulses, 1.0);
			log("pitch shift " + semitones + " semitones: largest onset displacement=" + error + " samples");
			errors.add("semitones " + semitones + " onset displacement " + error);
			if (error > 4) failed = true;
		}

		assertFalse(String.join(", ", errors), failed);
	}

	/**
	 * Three seconds of a high tone, stretched at unity ratio through the default settings, come back
	 * as the same tone: its frequency within a few cents and its signal-to-noise ratio against the
	 * source high, over the whole signal and over its final second alike. The tone's bin advances by
	 * hundreds of radians per hop and by about a hundred and seventy thousand over the input, values
	 * a single-precision backend rounds by between a ten-thousandth and a hundredth of a radian, so
	 * this holds on such a backend only if the vocoder keeps every phase it forms bounded. Run with
	 * {@code AR_HARDWARE_PRECISION=FP32} to exercise that path on a CPU backend.
	 */
	@Test(timeout = 1200000)
	public void longToneKeepsFrequencyAndSnr() {
		if (skipLongTests) return;

		double frequency = 9000.0;
		int length = 3 * SAMPLE_RATE;
		WaveData source = tone(frequency, length);

		WaveData stretched = timeStretch(source, 1.0);
		Assert.assertEquals(length, stretched.getFrameCount());

		double[] input = source.getData().toArray(0, length);
		double[] output = stretched.getData().toArray(0, length);
		int end = length - DEFAULT_FFT_SIZE;
		double snr = snr(input, output, DEFAULT_FFT_SIZE, end);
		double finalSnr = snr(input, output, length - SAMPLE_RATE, end);
		double measured = measureFrequency(stretched.getData(), length - SAMPLE_RATE, end);
		log("precision=" + Hardware.getLocalHardware().getPrecision() + ", snr=" + snr +
				" dB, final-second snr=" + finalSnr + " dB, final-second frequency=" +
				measured * SAMPLE_RATE + " Hz");
		assertCents("final second", frequency / SAMPLE_RATE, measured, 5.0);
		assertTrue("SNR " + snr + " dB", snr > 40.0);
		assertTrue("final-second SNR " + finalSnr + " dB", finalSnr > 40.0);
	}

	/**
	 * A minute of a high tone keeps its accuracy to the end. At unity ratio its signal-to-noise
	 * ratio against the source, over the whole minute and over the final second alone, exceeds that
	 * of 16-bit quantisation, so any phase drift stays below 16-bit resolution; stretched by 1.5, its
	 * final second keeps the tone's frequency within a few cents and its RMS within 1% of
	 * {@code 1/sqrt(2)}. On a single-precision backend this needs every phase bounded and nothing
	 * rounded accumulated along the frame axis: an unbounded scan reaches millions of radians, and
	 * wrapping in radians, or summing a rounded deviation every frame, drifts linearly (to final
	 * seconds of 68 dB and 96 dB respectively). Run with {@code AR_HARDWARE_PRECISION=FP32}.
	 */
	@Test(timeout = 1200000)
	public void minuteToneKeepsAccuracyToTheEnd() {
		if (skipLongTests) return;

		int frequency = 9000;
		int length = 60 * SAMPLE_RATE;
		WaveData source = exactTone(frequency, length);
		double[] input = source.getData().toArray(0, length);
		int end = length - DEFAULT_FFT_SIZE;

		WaveData unity = timeStretch(source, 1.0);
		double[] output = unity.getData().toArray(0, length);
		double wholeSnr = snr(input, output, DEFAULT_FFT_SIZE, end);
		double finalSnr = snr(input, output, length - SAMPLE_RATE, end);
		unity.destroy();

		WaveData stretched = timeStretch(source, 1.5);
		int stretchedLength = stretched.getFrameCount();
		int stretchedEnd = stretchedLength - DEFAULT_FFT_SIZE;
		double measured = measureFrequency(stretched.getData(), stretchedEnd - SAMPLE_RATE, stretchedEnd);
		double level = rms(stretched.getData(), stretchedEnd - SAMPLE_RATE, stretchedEnd);
		log("precision=" + Hardware.getLocalHardware().getPrecision() + ", unity snr=" + wholeSnr +
				" dB, final-second snr=" + finalSnr + " dB; ratio 1.5 final-second frequency=" +
				measured * SAMPLE_RATE + " Hz, rms=" + level);
		stretched.destroy();

		assertTrue("SNR " + wholeSnr + " dB", wholeSnr > SIXTEEN_BIT_SNR);
		assertTrue("final-second SNR " + finalSnr + " dB", finalSnr > SIXTEEN_BIT_SNR);
		assertCents("final second at ratio 1.5", frequency / (double) SAMPLE_RATE, measured, 5.0);
		assertEquals(Math.sqrt(0.5), level, 0.01 * Math.sqrt(0.5));
	}

	/**
	 * Generates a unit sine of a whole number of hertz whose phase is exact at every sample on any
	 * backend: the phase of sample {@code i}, in cycles, is {@code ((i mod SAMPLE_RATE) * frequency
	 * mod SAMPLE_RATE) / SAMPLE_RATE}, formed from integers that a single-precision backend holds
	 * exactly. {@link #tone} forms {@code i * 2*pi*f/SAMPLE_RATE} directly, an argument that single
	 * precision rounds by a tenth of a radian after a minute, so its later samples are a jittered
	 * rather than a steady tone.
	 *
	 * @param frequency the frequency, in hertz
	 * @param length    the number of samples
	 * @return the tone at {@link #SAMPLE_RATE}
	 */
	private WaveData exactTone(int frequency, int length) {
		PackedCollection data = new PackedCollection(shape(length));
		CollectionProducer cycle = multiplyMod(integers(0, length).mod((double) SAMPLE_RATE),
				c((double) frequency), SAMPLE_RATE);
		sin(cycle.multiply(2.0 * Math.PI / SAMPLE_RATE)).into(data.traverseEach()).evaluate();
		return new WaveData(data, SAMPLE_RATE);
	}

	/**
	 * Returns the signal-to-noise ratio, in decibels, of {@code output} against {@code reference}
	 * over the samples in {@code [from, to)}.
	 *
	 * @param reference the reference signal
	 * @param output    the signal to compare with it
	 * @param from      the first sample compared
	 * @param to        one past the last sample compared
	 * @return the signal-to-noise ratio, in decibels
	 */
	private static double snr(double[] reference, double[] output, int from, int to) {
		double signalEnergy = 0.0;
		double noiseEnergy = 0.0;
		for (int i = from; i < to; i++) {
			double error = output[i] - reference[i];
			signalEnergy += reference[i] * reference[i];
			noiseEnergy += error * error;
		}
		return 10 * Math.log10(signalEnergy / noiseEnergy);
	}

	/**
	 * Returns the largest displacement, in samples, between where each click of a train should sit
	 * after a stretch by {@code ratio} and the largest-magnitude sample within half a stretched click
	 * spacing of that position.
	 *
	 * @param signal   the stretched signal
	 * @param frames   the number of samples in {@code signal}
	 * @param first    the source position of the first click
	 * @param spacing  the source spacing between clicks
	 * @param impulses the number of clicks
	 * @param ratio    the time ratio between source and output
	 * @return the largest onset displacement
	 */
	private int onsetError(PackedCollection signal, int frames, int first, int spacing, int impulses, double ratio) {
		double[] values = signal.toArray(0, frames);
		int radius = (int) (spacing * ratio / 2);
		int largest = 0;
		for (int j = 0; j < impulses; j++) {
			int expected = (int) Math.round((first + j * spacing) * ratio);
			int best = Math.max(0, expected - radius);
			for (int i = best; i < Math.min(frames, expected + radius); i++) {
				if (Math.abs(values[i]) > Math.abs(values[best])) best = i;
			}
			largest = Math.max(largest, Math.abs(best - expected));
		}
		return largest;
	}

	/**
	 * Measures the amplitude of one frequency in a region of a signal by correlating it with a
	 * complex exponential at that frequency (a single-bin discrete Fourier transform).
	 *
	 * @param signal    the signal
	 * @param start     the first sample of the region
	 * @param end       one past the last sample of the region
	 * @param frequency the frequency in Hz
	 * @return the amplitude of that frequency component in the region
	 */
	private double toneLevel(PackedCollection signal, int start, int end, double frequency) {
		double[] values = signal.toArray(start, end - start);
		double re = 0.0;
		double im = 0.0;
		for (int i = 0; i < values.length; i++) {
			double angle = 2.0 * Math.PI * frequency * i / SAMPLE_RATE;
			re += values[i] * Math.cos(angle);
			im += values[i] * Math.sin(angle);
		}
		return 2.0 * Math.hypot(re, im) / values.length;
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
		// the intermediate stretch by alpha rounds to a zero synthesis hop
		assertRejects(() -> pitchShiftRatio(source, 1e-6));
		// the intermediate stretch by alpha needs a synthesis hop beyond any covering overlap
		assertRejects(() -> pitchShiftRatio(source, 1e6));
	}

	/**
	 * The resampling rate that maps the stretched length back onto the source length is the rate
	 * actually handed to the resampler, so it is the value range-checked: at a sample rate near the
	 * top of the {@code int} range, a downward shift (which shortens the stretch and so raises the
	 * rate) would overflow {@code int} and must be rejected rather than truncated by a cast.
	 */
	@Test(timeout = 60000)
	public void resamplingRateOverflowIsRejected() {
		int length = 4096;
		WaveData source = new WaveData(new PackedCollection(shape(length)), Integer.MAX_VALUE / 2 + 1);

		// alpha 0.5 halves the stretched length, so the resampling rate is about 2 * sampleRate
		assertRejects(() -> pitchShiftRatio(source, 0.5));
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
