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

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.audio.TimeStretchFeatures;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.time.TemporalFeatures;
import org.almostrealism.time.computations.SincResampleComputation;
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Random;
import java.util.function.DoubleSupplier;

/**
 * Measures the aliasing of the resampling step of pitch-shift, comparing the band-limited
 * {@link TemporalFeatures#bandLimitedResample} with the linear interpolation of {@link WaveData#resample}, on
 * signals whose correct result is known.
 *
 * <ul>
 *   <li>Content wholly above the new Nyquist frequency (a tone, and band-limited noise near the
 *       top of the band) must vanish when read at a lower rate: whatever is left has folded back
 *       into the band. The metric is the output level relative to the input level.</li>
 *   <li>A tone inside the new band must come out as the same tone at the new rate: the metric is
 *       the signal-to-error ratio against the exact sinusoid, measured in the interior.</li>
 *   <li>A pitch-shift up of a tone that the shift carries above the Nyquist frequency must be
 *       silent rather than fold back.</li>
 * </ul>
 *
 * @author Michael Murray
 */
public class PitchShiftAliasingTest extends TestSuiteBase implements TimeStretchFeatures {
	/** The sample rate of the test signals. */
	private static final int SAMPLE_RATE = 44100;

	/** The length of the test signals, in samples. */
	private static final int LENGTH = SAMPLE_RATE / 2;

	/** The number of output samples at each end excluded from the measurements (the zero-padded edges). */
	private static final int EDGE = 256;

	/**
	 * The highest level, relative to the input, the band-limited resampler may leave of content
	 * above the new Nyquist frequency. A Blackman window's stopband is about 74 dB down; the bound
	 * leaves a margin for the transition band's tail.
	 */
	private static final double MAX_ALIAS = -60.0;

	/**
	 * The smallest signal-to-error ratio of an in-band tone after band-limited resampling, in double
	 * precision. The interpolation error of the windowed sinc is set by its stopband and pass-band
	 * ripple, far below this; the bound leaves room for a single-precision backend.
	 */
	private static final double MIN_TONE_SNR = 50.0;

	/**
	 * Resampling to two thirds of the rate (a step of 1.5) content between 16 and 20 kHz, all above
	 * the new Nyquist frequency of 14.7 kHz, must leave almost nothing; linear interpolation folds it
	 * back into the band.
	 */
	@Test(timeout = 300000)
	public void downsamplingRemovesContentAboveNyquist() {
		int toRate = SAMPLE_RATE * 2 / 3;
		int outLength = WaveData.resampledFrameCount(LENGTH, SAMPLE_RATE, toRate);

		String[] names = { "tone 18 kHz", "noise 16-20 kHz" };
		for (int s = 0; s < names.length; s++) {
			try (PackedCollection source = s == 0 ? tone(18000.0) : noise(16000.0, 20000.0)) {
				double inputLevel = level(source.toArray(0, LENGTH), 0, LENGTH);
				double linear = relativeLevel(linear(source, toRate), outLength, inputLevel);
				double sinc = relativeLevel(bandLimited(source, toRate, outLength), outLength, inputLevel);
				log(names[s] + " aliasLinear=" + linear + "dB aliasBandLimited=" + sinc + "dB");
				assertTrue(names[s] + " band-limited alias " + sinc + " dB", sinc < MAX_ALIAS);
				assertTrue(names[s] + " band-limited " + sinc + " dB not below linear " + linear + " dB",
						sinc < linear - 20.0);
			}
		}
	}

	/**
	 * A 1 kHz and a 5 kHz tone, read at a step of 1.5 (down) and 0.75 (up), come out as the exact
	 * sinusoid at the new rate.
	 */
	@Test(timeout = 300000)
	public void inBandToneIsPreserved() {
		for (double frequency : new double[] { 1000.0, 5000.0 }) {
			for (int toRate : new int[] { SAMPLE_RATE * 2 / 3, SAMPLE_RATE * 4 / 3 }) {
				double step = (double) SAMPLE_RATE / toRate;
				int outLength = WaveData.resampledFrameCount(LENGTH, SAMPLE_RATE, toRate);
				try (PackedCollection source = tone(frequency)) {
					double[] expected = new double[outLength];
					for (int i = 0; i < outLength; i++) {
						expected[i] = Math.sin(2.0 * Math.PI * frequency * i * step / SAMPLE_RATE);
					}

					double linear = snr(linear(source, toRate), expected);
					double sinc = snr(bandLimited(source, toRate, outLength), expected);
					log("frequency=" + frequency + " step=" + step + " snrLinear=" + linear +
							"dB snrBandLimited=" + sinc + "dB");
					assertTrue("band-limited SNR " + sinc + " dB", sinc > MIN_TONE_SNR);
				}
			}
		}
	}

	/**
	 * Resampling at an unchanged rate returns the input, edges included, even for a 21 kHz tone that
	 * lies above the pass band a rate change would leave.
	 */
	@Test(timeout = 300000)
	public void equalRatesReturnTheInput() {
		try (PackedCollection source = tone(21000.0)) {
			double[] expected = source.toArray(0, LENGTH);
			double[] actual = bandLimited(source, SAMPLE_RATE, LENGTH);
			double largest = 0.0;
			for (int i = 0; i < LENGTH; i++) {
				largest = Math.max(largest, Math.abs(actual[i] - expected[i]));
			}
			log("equalRateMaxError=" + largest);
			assertTrue("max error " + largest, largest < 1e-4);
		}
	}

	/**
	 * The filter widens with the step only when the rate is reduced, and rates and lengths that are
	 * not positive are rejected.
	 */
	@Test(timeout = 300000)
	public void resamplerConfiguration() {
		Assert.assertEquals(4 * RESAMPLING_ZERO_CROSSINGS,
				TemporalFeatures.resamplingTaps(SAMPLE_RATE, SAMPLE_RATE * 2 / 3));
		Assert.assertEquals(2 * RESAMPLING_ZERO_CROSSINGS,
				TemporalFeatures.resamplingTaps(SAMPLE_RATE, 2 * SAMPLE_RATE));

		try (PackedCollection source = tone(1000.0)) {
			Assert.assertThrows(IllegalArgumentException.class,
					() -> bandLimitedResample(cp(source), 0, SAMPLE_RATE, LENGTH));
			Assert.assertThrows(IllegalArgumentException.class,
					() -> bandLimitedResample(cp(source), SAMPLE_RATE, -1, LENGTH));
			Assert.assertThrows(IllegalArgumentException.class,
					() -> bandLimitedResample(cp(source), SAMPLE_RATE, SAMPLE_RATE, 0));
		}
	}

	/**
	 * The resampling computation rejects steps that are not positive and a tap count that is not a
	 * positive even number, whatever the rates its caller derived them from.
	 */
	@Test(timeout = 60000)
	public void resampleComputationRejectsInvalidConfiguration() {
		try (PackedCollection source = tone(1000.0)) {
			TraversalPolicy shape = shape(16).traverseEach();
			Assert.assertThrows(IllegalArgumentException.class,
					() -> new SincResampleComputation(shape, 0, 1, 1.0, 64, cp(source)));
			Assert.assertThrows(IllegalArgumentException.class,
					() -> new SincResampleComputation(shape, 1, -2, 1.0, 64, cp(source)));
			Assert.assertThrows(IllegalArgumentException.class,
					() -> new SincResampleComputation(shape, 1, 2, 1.0, 63, cp(source)));
			Assert.assertThrows(IllegalArgumentException.class,
					() -> new SincResampleComputation(shape, 1, 2, 1.0, 0, cp(source)));
		}
	}

	/**
	 * A consumer that embeds the resampling, rather than reading the result of its own kernel, sees
	 * the same samples: the sum over the taps written out by {@code getValueAt} matches the loop the
	 * isolated kernel runs, edges included.
	 */
	@Test(timeout = 300000)
	public void embeddedResampleMatchesKernel() {
		int length = 512;
		int toRate = SAMPLE_RATE * 2;
		int outLength = WaveData.resampledFrameCount(length, SAMPLE_RATE, toRate);
		try (PackedCollection source = sin(integers(0, length)
				.multiply(2.0 * Math.PI * 1000.0 / SAMPLE_RATE)).evaluate();
			 PackedCollection kernel = bandLimitedResample(cp(source), SAMPLE_RATE, toRate, outLength).evaluate();
			 PackedCollection embedded = bandLimitedResample(cp(source), SAMPLE_RATE, toRate, outLength)
					 .add(c(1.0)).get().evaluate()) {
			double largest = 0.0;
			for (int i = 0; i < outLength; i++) {
				largest = Math.max(largest, Math.abs(embedded.toDouble(i) - 1.0 - kernel.toDouble(i)));
			}
			log("embeddedResampleMaxError=" + largest);
			assertTrue("max error " + largest, largest < 1e-4);
			double rms = level(kernel.toArray(0, outLength), EDGE, outLength - EDGE);
			assertTrue("tone level " + rms, rms > 0.5);
		}
	}

	/**
	 * Positions whose product with the input rate exceeds the 32-bit range are still exact: between
	 * coprime rates (44101 to 16000 Hz) the numerator {@code i * 44101} passes {@code 2^31} after
	 * 48696 output samples, and a low tone read on both sides of that point is still the exact
	 * sinusoid at the new rate.
	 */
	@Test(timeout = 300000)
	public void positionsBeyondTheIntRangeAreExact() {
		int fromRate = 44101;
		int toRate = 16000;
		int outLength = 60000;
		int length = (int) ((long) outLength * fromRate / toRate) + 1;
		double frequency = 500.0;
		try (PackedCollection source = sin(integers(0, length)
				.multiply(2.0 * Math.PI * frequency / fromRate)).evaluate();
			 PackedCollection resampled = bandLimitedResample(cp(source), fromRate, toRate, outLength).evaluate()) {
			double[] expected = new double[outLength];
			for (int i = 0; i < outLength; i++) {
				expected[i] = Math.sin(2.0 * Math.PI * frequency * i / toRate);
			}
			double ratio = snr(resampled.toArray(0, outLength), expected);
			log("coprimeRateSnr=" + ratio + "dB");
			assertTrue("SNR " + ratio + " dB", ratio > MIN_TONE_SNR);
		}
	}

	/**
	 * A signal of several minutes, whose output samples times taps exceed the {@code int} range, must
	 * be resampled in one evaluation, and as accurately at its end as a short one.
	 */
	@Test(timeout = 900000)
	@TestDepth(2)
	public void longSignalIsResampledWhole() {
		int toRate = 40000;
		int outLength = 17_000_000;
		int length = (int) ((long) outLength * SAMPLE_RATE / toRate) + 1;
		int tail = 100_000;
		assertTrue("Contributions fit the int range",
				(long) outLength * TemporalFeatures.resamplingTaps(SAMPLE_RATE, toRate) > Integer.MAX_VALUE);

		// a period of 147 samples, a whole number of them, so the source is exact at any position
		double frequency = SAMPLE_RATE / 147.0;
		try (PackedCollection source = sin(integers(0, length).mod(147.0)
				.multiply(2.0 * Math.PI / 147.0)).evaluate();
			 PackedCollection resampled = bandLimitedResample(cp(source), SAMPLE_RATE, toRate, outLength).evaluate()) {
			double[] expected = new double[tail];
			int start = outLength - tail - EDGE;
			for (int i = 0; i < tail; i++) {
				expected[i] = Math.sin(2.0 * Math.PI * frequency * (start + i) / toRate);
			}
			double ratio = snr(resampled.toArray(start, tail), expected);
			log("longSignalSnr=" + ratio + "dB");
			assertTrue("SNR " + ratio + " dB", ratio > MIN_TONE_SNR);
		}
	}

	/**
	 * A 15 kHz tone shifted up by seven semitones would land at 22.5 kHz, above the Nyquist
	 * frequency, so the shifted clip must not hold its image folded back to {@code 44.1 - 22.5} kHz.
	 * The metric is the level of the output at that folded frequency relative to the input tone; the
	 * total level is logged as well, but it also holds the stretch's own in-band artifacts, which a
	 * resampler rightly passes. The linear-resample path the shift used before is reproduced from the
	 * same stretch for comparison.
	 */
	@Test(timeout = 600000)
	public void upwardShiftDoesNotFoldBack() {
		double alpha = Math.pow(2.0, 7.0 / 12.0);
		double frequency = 15000.0;
		double folded = SAMPLE_RATE - frequency * alpha;
		try (PackedCollection data = tone(frequency)) {
			double inputLevel = level(data.toArray(0, LENGTH), 0, LENGTH);
			WaveData source = new WaveData(data, SAMPLE_RATE);
			WaveData shifted = pitchShiftRatio(source, alpha);
			double[] shiftedSamples = shifted.getChannelData(0).toArray(0, LENGTH);
			double sinc = toneLevel(shiftedSamples, LENGTH, folded);
			double sincTotal = relativeLevel(shiftedSamples, LENGTH, inputLevel);

			WaveData stretched = timeStretch(source, alpha);
			int rate = (int) Math.round(SAMPLE_RATE * (double) LENGTH / stretched.getFrameCount());
			WaveData linearShift = stretched.resample(0, rate);
			int linearLength = Math.min(LENGTH, linearShift.getFrameCount());
			double[] linearSamples = linearShift.getChannelData(0).toArray(0, linearLength);
			double linear = toneLevel(linearSamples, linearLength, folded);
			double linearTotal = relativeLevel(linearSamples, linearLength, inputLevel);
			log("alpha=" + alpha + " foldedHz=" + folded + " aliasLinear=" + linear + "dB aliasBandLimited=" + sinc
					+ "dB totalLinear=" + linearTotal + "dB totalBandLimited=" + sincTotal + "dB");
			assertTrue("shifted alias " + sinc + " dB", sinc < MAX_ALIAS);
			assertTrue("shifted alias " + sinc + " dB not below linear " + linear + " dB", sinc < linear - 20.0);
			shifted.destroy();
			stretched.destroy();
			linearShift.destroy();
		}
	}

	/**
	 * Returns a unit sinusoid of {@link #LENGTH} samples, computed on the device.
	 *
	 * @param frequency the frequency in Hz
	 * @return the samples, owned by the caller
	 */
	private PackedCollection tone(double frequency) {
		return sin(integers(0, LENGTH).multiply(2.0 * Math.PI * frequency / SAMPLE_RATE)).evaluate();
	}

	/**
	 * Returns band-limited noise of {@link #LENGTH} samples: a sum of sinusoids at every 10 Hz
	 * between two frequencies, with random phases from a fixed seed, so its spectrum lies wholly in
	 * that band. The sum is computed on the device.
	 *
	 * @param low  the lowest frequency, in Hz
	 * @param high the highest frequency, in Hz
	 * @return the samples, owned by the caller
	 */
	private PackedCollection noise(double low, double high) {
		int count = (int) Math.round((high - low) / 10.0) + 1;
		Random random = new Random(7);
		try (PackedCollection phases = new PackedCollection(count)) {
			DoubleSupplier draw = random::nextDouble;
			phases.fill(draw);
			CollectionProducer time = integers(0, LENGTH).reshape(shape(LENGTH)).traverse(1).repeat(count)
					.reshape(shape(LENGTH, count));
			CollectionProducer frequency = integers(0, count).multiply(10.0).add(low).reshape(shape(count))
					.repeat(LENGTH).reshape(shape(LENGTH, count));
			CollectionProducer phase = cp(phases).reshape(shape(count)).repeat(LENGTH).reshape(shape(LENGTH, count));
			CollectionProducer angle = time.multiply(frequency).multiply(2.0 * Math.PI / SAMPLE_RATE)
					.add(phase.multiply(2.0 * Math.PI));
			return sum(sin(angle).traverse(1)).reshape(shape(LENGTH)).evaluate();
		}
	}

	/**
	 * Resamples with linear interpolation ({@link WaveData#resample}).
	 *
	 * @param source the samples at {@link #SAMPLE_RATE}
	 * @param toRate the new sample rate
	 * @return the resampled samples
	 */
	private double[] linear(PackedCollection source, int toRate) {
		WaveData resampled = new WaveData(source, SAMPLE_RATE).resample(0, toRate);
		double[] samples = resampled.getChannelData(0).toArray(0, resampled.getFrameCount());
		resampled.destroy();
		return samples;
	}

	/**
	 * Resamples with {@link TemporalFeatures#bandLimitedResample}.
	 *
	 * @param source    the samples at {@link #SAMPLE_RATE}
	 * @param toRate    the new sample rate
	 * @param outLength the number of output samples
	 * @return the resampled samples
	 */
	private double[] bandLimited(PackedCollection source, int toRate, int outLength) {
		try (PackedCollection resampled = bandLimitedResample(cp(source), SAMPLE_RATE, toRate, outLength).evaluate()) {
			return resampled.toArray(0, outLength);
		}
	}

	/**
	 * Returns the RMS level of a range of samples.
	 *
	 * @param samples the samples
	 * @param from    the first sample
	 * @param to      the end of the range, exclusive
	 * @return the RMS level
	 */
	private static double level(double[] samples, int from, int to) {
		double energy = 0.0;
		for (int i = from; i < to; i++) {
			energy += samples[i] * samples[i];
		}
		return Math.sqrt(energy / (to - from));
	}

	/**
	 * Returns the RMS level of the interior of an output, in decibels relative to an input level.
	 *
	 * @param samples    the output samples
	 * @param length     the number of output samples to consider
	 * @param inputLevel the input RMS level
	 * @return the relative level in decibels
	 */
	private static double relativeLevel(double[] samples, int length, double inputLevel) {
		return 20.0 * Math.log10(level(samples, EDGE, length - EDGE) / inputLevel);
	}

	/**
	 * Returns the amplitude of one frequency in the interior of an output, in decibels relative to a
	 * unit sinusoid, from a Hann-windowed projection onto that frequency (whose side lobes keep
	 * other content from leaking into the measurement).
	 *
	 * @param samples   the output samples
	 * @param length    the number of output samples to consider
	 * @param frequency the frequency to measure, in Hz
	 * @return the amplitude in decibels
	 */
	private static double toneLevel(double[] samples, int length, double frequency) {
		int count = length - 2 * EDGE;
		double re = 0.0;
		double im = 0.0;
		double gain = 0.0;
		for (int n = 0; n < count; n++) {
			double hann = 0.5 - 0.5 * Math.cos(2.0 * Math.PI * n / (count - 1));
			double angle = 2.0 * Math.PI * frequency * (n + EDGE) / SAMPLE_RATE;
			re += hann * samples[n + EDGE] * Math.cos(angle);
			im += hann * samples[n + EDGE] * Math.sin(angle);
			gain += hann;
		}
		return 20.0 * Math.log10(2.0 * Math.hypot(re, im) / gain);
	}

	/**
	 * Returns the signal-to-error ratio of an output against the exact signal, over the interior.
	 *
	 * @param actual   the output
	 * @param expected the exact signal
	 * @return the ratio in decibels
	 */
	private static double snr(double[] actual, double[] expected) {
		double signal = 0.0;
		double error = 0.0;
		int length = Math.min(actual.length, expected.length);
		for (int i = EDGE; i < length - EDGE; i++) {
			signal += expected[i] * expected[i];
			error += (actual[i] - expected[i]) * (actual[i] - expected[i]);
		}
		return 10.0 * Math.log10(signal / error);
	}
}
