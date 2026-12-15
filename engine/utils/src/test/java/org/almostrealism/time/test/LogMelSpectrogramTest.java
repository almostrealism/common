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

package org.almostrealism.time.test;

import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.time.SpectrogramFeatures;
import org.almostrealism.time.TemporalFeatures;
import org.almostrealism.time.computations.WindowComputation;
import org.almostrealism.util.TestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.function.DoubleUnaryOperator;

import static org.junit.Assert.fail;

/**
 * Tests for the centered log-mel front ends of {@link SpectrogramFeatures}, as a
 * {@link TemporalFeatures} implementor reaches them:
 * {@link SpectrogramFeatures#reflectPad}, the {@link WindowComputation.Type#HANN_PERIODIC periodic Hann}
 * window, the {@link SpectrogramFeatures#dft direct DFT}, the
 * {@link SpectrogramFeatures#htkMelFilterbank HTK} and
 * {@link SpectrogramFeatures#slaneyMelFilterbank Slaney} filterbanks,
 * {@link SpectrogramFeatures#logMelSpectrogram} and {@link SpectrogramFeatures#whisperLogMelSpectrogram}.
 * Each is compared against a direct double-precision evaluation of its definition (the definitions
 * {@code torchaudio}, {@code librosa} and Whisper's feature extractor implement), computed here in the
 * test as the reference.
 */
public class LogMelSpectrogramTest extends TestSuiteBase implements TemporalFeatures, TestFeatures {

	/** Reflect padding mirrors the signal about its end samples without repeating them. */
	@Test(timeout = 60000)
	public void reflectPadMirrorsAboutTheEndSamples() {
		PackedCollection signal = pack(1, 2, 3, 4, 5);
		PackedCollection padded = reflectPad(cp(signal), 3).evaluate();
		double[] expected = {4, 3, 2, 1, 2, 3, 4, 5, 4, 3, 2};
		assertEquals(expected.length, padded.getShape().getTotalSize());
		for (int i = 0; i < expected.length; i++) {
			assertEquals(expected[i], padded.toDouble(i), 1e-9);
		}
	}

	/**
	 * Reflect padding is exact only while one reflection reaches every padded sample, so a padding
	 * as long as the signal, or a negative one, is rejected; the longest padding it accepts, one
	 * sample shorter than the signal, still mirrors exactly.
	 */
	@Test(timeout = 60000)
	public void reflectPadRejectsAPaddingThatIsNotShorterThanTheSignal() {
		PackedCollection signal = pack(1, 2, 3, 4);
		for (int padding : new int[] {4, 9, -1}) {
			try {
				reflectPad(cp(signal), padding);
				fail("reflectPad should reject a padding of " + padding + " for four samples");
			} catch (IllegalArgumentException expected) {
				// expected
			}
		}

		PackedCollection padded = reflectPad(cp(signal), 3).evaluate();
		double[] expected = {4, 3, 2, 1, 2, 3, 4, 3, 2, 1};
		assertEquals(expected.length, padded.getShape().getTotalSize());
		for (int i = 0; i < expected.length; i++) {
			assertEquals(expected[i], padded.toDouble(i), 1e-9);
		}
	}

	/**
	 * Reflect padding about a valid length read at run time pads the first {@code L} samples of a
	 * longer buffer exactly as {@link TemporalFeatures#reflectPad(io.almostrealism.relation.Producer, int)}
	 * pads those samples alone: the samples after them are never read, and one compiled kernel pads
	 * every valid length.
	 */
	@Test(timeout = 60000)
	public void reflectPadAboutARuntimeLengthMatchesTheShorterSignal() {
		PackedCollection buffer = pack(1, 2, 3, 4, 5, 90, 91, 92);
		PackedCollection length = new PackedCollection(shape(1));
		PackedCollection padded = new PackedCollection(shape(8 + 6));
		Runnable pad = a(p(padded), reflectPad(cp(buffer), 3, cp(length))).get();

		for (int valid : new int[] {5, 4, 8}) {
			length.fill((double) valid);
			pad.run();
			PackedCollection alone = reflectPad(cp(buffer.range(shape(valid))), 3).evaluate();
			for (int i = 0; i < valid + 6; i++) {
				assertEquals("valid " + valid + " sample " + i, alone.toDouble(i), padded.toDouble(i), 1e-9);
			}
		}
	}

	/**
	 * The frames {@link TemporalFeatures#logMelFrames} computes from a signal padded by half a window
	 * are the frames {@link TemporalFeatures#logMelSpectrogram} computes from the signal itself.
	 */
	@Test(timeout = 120000)
	public void logMelFramesOfThePaddedSignalMatchTheSpectrogram() {
		int fftSize = 64;
		int hop = 16;
		int samples = 200;
		PackedCollection signal = sin(integers(0, samples).multiply(c(0.37))).evaluate();
		PackedCollection whole = logMelSpectrogram(fftSize, hop, 16000, 8, 50, 8000, cp(signal)).evaluate();
		PackedCollection frames = logMelFrames(fftSize, hop, 16000, 8, 50, 8000,
				reflectPad(cp(signal), fftSize / 2), 1 + samples / hop).evaluate();
		assertEquals(whole.getShape().getTotalSize(), frames.getShape().getTotalSize());
		for (int i = 0; i < whole.getShape().getTotalSize(); i++) {
			assertEquals("value " + i, whole.toDouble(i), frames.toDouble(i), 1e-6);
		}
	}

	/** The periodic Hann window divides by the window length, not by the length minus one. */
	@Test(timeout = 60000)
	public void periodicHannDividesByTheLength() {
		int size = 16;
		PackedCollection window = window(WindowComputation.Type.HANN_PERIODIC, size).evaluate();
		for (int n = 0; n < size; n++) {
			assertEquals(0.5 * (1 - Math.cos(2 * Math.PI * n / size)), window.toDouble(n), 1e-6);
		}
	}

	/** The HTK filterbank matches its continuous triangle definition at every bin. */
	@Test(timeout = 60000)
	public void htkFilterbankMatchesItsDefinition() {
		int fftSize = 64;
		int sampleRate = 8000;
		int bands = 10;
		PackedCollection bank = htkMelFilterbank(fftSize, sampleRate, bands, 50, 3500).evaluate();
		double[][] expected = referenceFilterbank(fftSize, sampleRate, bands, 50, 3500);
		assertEquals((fftSize / 2 + 1) * bands, bank.getShape().getTotalSize());
		for (int k = 0; k < expected.length; k++) {
			for (int m = 0; m < bands; m++) {
				assertEquals("bin " + k + " band " + m, expected[k][m], bank.toDouble(k * bands + m), 1e-5);
			}
		}
	}

	/** The log-mel spectrogram of a two-tone signal matches a direct DFT evaluation of every frame. */
	@Test(timeout = 120000)
	public void logMelMatchesDirectEvaluation() {
		int fftSize = 64;
		int hop = 16;
		int sampleRate = 8000;
		int bands = 12;
		int length = 300;

		PackedCollection signal = sin(integers(0, length).multiply(2 * Math.PI * 440 / sampleRate)).multiply(0.6)
				.add(sin(integers(0, length).multiply(2 * Math.PI * 1900 / sampleRate).add(0.4)).multiply(0.3))
				.evaluate();
		double[] samples = new double[length];
		for (int i = 0; i < length; i++) {
			samples[i] = signal.toDouble(i);
		}

		PackedCollection mel = logMelSpectrogram(fftSize, hop, sampleRate, bands, 50, 4000, cp(signal)).evaluate();

		double[][] expected = referenceLogMel(samples, fftSize, hop, sampleRate, bands, 50, 4000);
		assertEquals(expected.length * bands, mel.getShape().getTotalSize());
		for (int t = 0; t < expected.length; t++) {
			for (int m = 0; m < bands; m++) {
				assertEquals("frame " + t + " band " + m, expected[t][m], mel.toDouble(t * bands + m), 2e-3);
			}
		}
	}

	/**
	 * The direct DFT transforms every run of a length that is not a power of two exactly as the
	 * definition {@code X[k] = sum of x[n] e^(-2 pi i k n / N)} does.
	 */
	@Test(timeout = 60000)
	public void dftOfAnyLengthMatchesTheDefinition() {
		int size = 12;
		int runs = 3;
		PackedCollection input = sin(integers(0, size * runs).multiply(c(0.83)))
				.add(cos(integers(0, size * runs).multiply(c(0.21))).multiply(c(0.5))).evaluate();
		PackedCollection spectrum = dft(size, cp(input)).evaluate();
		assertEquals(runs * size * 2, spectrum.getShape().getTotalSize());

		for (int r = 0; r < runs; r++) {
			for (int k = 0; k < size; k++) {
				double re = 0;
				double im = 0;
				for (int n = 0; n < size; n++) {
					double x = input.toDouble(r * size + n);
					re += x * Math.cos(2 * Math.PI * k * n / size);
					im -= x * Math.sin(2 * Math.PI * k * n / size);
				}
				int index = (r * size + k) * 2;
				assertEquals("run " + r + " bin " + k + " re", re, spectrum.toDouble(index), 1e-4);
				assertEquals("run " + r + " bin " + k + " im", im, spectrum.toDouble(index + 1), 1e-4);
			}
		}
	}

	/** Whisper's 128-band Slaney filterbank for 400-sample windows matches its definition at every bin. */
	@Test(timeout = 60000)
	public void slaneyFilterbankMatchesItsDefinition() {
		int fftSize = 400;
		int sampleRate = 16000;
		int bands = 128;
		PackedCollection bank = slaneyMelFilterbank(fftSize, sampleRate, bands, 0, 8000).evaluate();
		double[][] expected = referenceSlaneyFilterbank(fftSize, sampleRate, bands, 0, 8000);
		assertEquals((fftSize / 2 + 1) * bands, bank.getShape().getTotalSize());
		for (int k = 0; k < expected.length; k++) {
			for (int m = 0; m < bands; m++) {
				assertEquals("bin " + k + " band " + m, expected[k][m], bank.toDouble(k * bands + m), 1e-6);
			}
		}
	}

	/**
	 * Whisper's features of a broadband signal that falls silent partway match a double-precision
	 * evaluation of their definition in every band of every frame. The silent frames sit at the
	 * floor of eight decades below the loudest energy, so the clamp is exercised as well; the
	 * 400-sample windows are transformed by the direct DFT.
	 */
	@Test(timeout = 120000)
	public void whisperFeaturesMatchDirectEvaluation() {
		int fftSize = 400;
		int hop = 160;
		int sampleRate = 16000;
		int bands = 128;
		int length = 4000;

		CollectionProducer index = integers(0, length);
		CollectionProducer tone = sin(index.multiply(index).multiply(c(0.002))).multiply(c(0.5))
				.add(sin(index.multiply(c(0.37))).multiply(c(0.3)));
		PackedCollection signal = greaterThan(c(2500.0), index, tone, c(0.0)).evaluate();
		double[] samples = new double[length];
		for (int i = 0; i < length; i++) {
			samples[i] = signal.toDouble(i);
		}

		PackedCollection features = whisperLogMelSpectrogram(fftSize, hop, sampleRate, bands, cp(signal)).evaluate();
		double[][] expected = referenceWhisper(samples, fftSize, hop, sampleRate, bands);
		int frames = length / hop;
		assertEquals(frames, expected.length);
		assertEquals(bands * frames, features.getShape().getTotalSize());

		double worst = 0;
		for (int m = 0; m < bands; m++) {
			for (int t = 0; t < frames; t++) {
				double actual = features.toDouble(m * frames + t);
				worst = Math.max(worst, Math.abs(actual - expected[t][m]));
				assertEquals("band " + m + " frame " + t, expected[t][m], actual, 5e-4);
			}
		}
		log("worstDifference=" + worst);
	}

	/** Whisper features need at least one hop of samples. */
	@Test(timeout = 60000)
	public void whisperFeaturesRejectASignalShorterThanOneHop() {
		try {
			whisperLogMelSpectrogram(400, 160, 16000, 128, integers(0, 159));
			fail("a 159-sample signal was accepted at hop 160");
		} catch (IllegalArgumentException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains("one hop"));
		}
	}

	/**
	 * A signal of at least one hop but no longer than half a 400-sample window cannot be
	 * reflect-padded, so Whisper features reject it up front, naming the window, for every length
	 * from one hop to half the window.
	 */
	@Test(timeout = 60000)
	public void whisperFeaturesRejectASignalNoLongerThanHalfAWindow() {
		for (int length : new int[] { 160, 180, 200 }) {
			try {
				whisperLogMelSpectrogram(400, 160, 16000, 128, integers(0, length));
				fail("a " + length + "-sample signal was accepted with 400-sample windows");
			} catch (IllegalArgumentException expected) {
				assertTrue(expected.getMessage(), expected.getMessage().contains("longer than 200 samples"));
			}
		}
	}

	/**
	 * The shortest signal Whisper features accept with 400-sample windows, 201 samples, yields its
	 * single frame, which matches the direct evaluation of the definition in every band.
	 */
	@Test(timeout = 120000)
	public void whisperFeaturesOfTheShortestSignalMatchDirectEvaluation() {
		int length = 201;
		PackedCollection signal = sin(integers(0, length).multiply(c(0.37))).multiply(c(0.5)).evaluate();
		double[] samples = new double[length];
		for (int i = 0; i < length; i++) {
			samples[i] = signal.toDouble(i);
		}

		PackedCollection features = whisperLogMelSpectrogram(400, 160, 16000, 128, cp(signal)).evaluate();
		double[][] expected = referenceWhisper(samples, 400, 160, 16000, 128);
		assertEquals(1, expected.length);
		assertEquals(128, features.getShape().getTotalSize());
		for (int m = 0; m < 128; m++) {
			assertEquals("band " + m, expected[0][m], features.toDouble(m), 5e-4);
		}
	}

	/**
	 * The reference filterbank, {@code [bins][bands]}, evaluated in double precision.
	 *
	 * @param fftSize    the FFT size
	 * @param sampleRate the sample rate
	 * @param bands      the number of bands
	 * @param fMin       the lowest mel point
	 * @param fMax       the highest mel point
	 * @return the weights
	 */
	private double[][] referenceFilterbank(int fftSize, int sampleRate, int bands, double fMin, double fMax) {
		double melMin = hzToMel(fMin);
		double step = (hzToMel(fMax) - melMin) / (bands + 1);
		double[] points = new double[bands + 2];
		for (int p = 0; p < points.length; p++) {
			points[p] = melToHz(melMin + p * step);
		}
		return referenceTriangles(points, fftSize, sampleRate, false);
	}

	/**
	 * The reference Slaney filterbank, {@code [bins][bands]}, as {@code librosa.filters.mel} defines
	 * it: edges equally spaced on the Slaney mel scale (linear at {@code 200 / 3} Hz per mel below
	 * 1 kHz, logarithmic with step {@code ln(6.4) / 27} above), each band scaled to unit area.
	 *
	 * @param fftSize    the FFT size
	 * @param sampleRate the sample rate
	 * @param bands      the number of bands
	 * @param fMin       the lowest edge
	 * @param fMax       the highest edge
	 * @return the weights
	 */
	private double[][] referenceSlaneyFilterbank(int fftSize, int sampleRate, int bands, double fMin, double fMax) {
		double linear = 200.0 / 3.0;
		double logStep = Math.log(6.4) / 27.0;
		DoubleUnaryOperator toMel = hz -> hz < 1000 ? hz / linear : 15 + Math.log(hz / 1000) / logStep;
		double melMin = toMel.applyAsDouble(fMin);
		double step = (toMel.applyAsDouble(fMax) - melMin) / (bands + 1);
		double[] points = new double[bands + 2];
		for (int p = 0; p < points.length; p++) {
			double mel = melMin + p * step;
			points[p] = mel < 15 ? mel * linear : 1000 * Math.exp(logStep * (mel - 15));
		}
		return referenceTriangles(points, fftSize, sampleRate, true);
	}

	/**
	 * The triangles between consecutive edges, {@code [bins][bands]}, evaluated at each bin's
	 * frequency in double precision.
	 *
	 * @param points         the {@code bands + 2} edges in Hz
	 * @param fftSize        the FFT size
	 * @param sampleRate     the sample rate
	 * @param areaNormalized whether each band is scaled by {@code 2 / (upper - lower)}
	 * @return the weights
	 */
	private double[][] referenceTriangles(double[] points, int fftSize, int sampleRate, boolean areaNormalized) {
		int bins = fftSize / 2 + 1;
		int bands = points.length - 2;
		double[][] weights = new double[bins][bands];
		for (int k = 0; k < bins; k++) {
			double f = k * (double) (sampleRate / 2) / (bins - 1);
			for (int m = 0; m < bands; m++) {
				double rising = (f - points[m]) / (points[m + 1] - points[m]);
				double falling = (points[m + 2] - f) / (points[m + 2] - points[m + 1]);
				double scale = areaNormalized ? 2.0 / (points[m + 2] - points[m]) : 1.0;
				weights[k][m] = Math.max(0, Math.min(rising, falling)) * scale;
			}
		}
		return weights;
	}

	/**
	 * The reference log-mel spectrogram, {@code [frames][bands]}: reflect padding, a periodic Hann
	 * window, a direct DFT of each frame, the HTK filterbank and the decibel conversion.
	 *
	 * @param samples    the signal
	 * @param fftSize    the FFT size
	 * @param hop        the hop size
	 * @param sampleRate the sample rate
	 * @param bands      the number of bands
	 * @param fMin       the lowest mel point
	 * @param fMax       the highest mel point
	 * @return the spectrogram in decibels
	 */
	private double[][] referenceLogMel(double[] samples, int fftSize, int hop, int sampleRate,
									   int bands, double fMin, double fMax) {
		double[][] energies = referenceMel(referencePower(samples, fftSize, hop, 1 + samples.length / hop),
				referenceFilterbank(fftSize, sampleRate, bands, fMin, fMax));
		double[][] result = new double[energies.length][bands];
		for (int t = 0; t < energies.length; t++) {
			for (int m = 0; m < bands; m++) {
				result[t][m] = 10 * Math.log10(Math.max(energies[t][m], 1e-10));
			}
		}
		return result;
	}

	/**
	 * The reference Whisper features, {@code [frames][bands]} with {@code n / hop} frames: the power
	 * of the centered frames (the last dropped) on the Slaney filterbank from 0 Hz to the Nyquist
	 * frequency, {@code log10} floored at 1e-10, raised to at least the maximum minus 8, then
	 * {@code (x + 4) / 4}.
	 *
	 * @param samples    the signal
	 * @param fftSize    the FFT size
	 * @param hop        the hop size
	 * @param sampleRate the sample rate
	 * @param bands      the number of bands
	 * @return the features, time-major
	 */
	private double[][] referenceWhisper(double[] samples, int fftSize, int hop, int sampleRate, int bands) {
		double[][] energies = referenceMel(referencePower(samples, fftSize, hop, samples.length / hop),
				referenceSlaneyFilterbank(fftSize, sampleRate, bands, 0, sampleRate / 2.0));
		double max = Double.NEGATIVE_INFINITY;
		for (double[] frame : energies) {
			for (int m = 0; m < bands; m++) {
				frame[m] = Math.log10(Math.max(frame[m], 1e-10));
				max = Math.max(max, frame[m]);
			}
		}
		for (double[] frame : energies) {
			for (int m = 0; m < bands; m++) {
				frame[m] = (Math.max(frame[m], max - 8) + 4) / 4;
			}
		}
		return energies;
	}

	/**
	 * Projects power spectra onto a filterbank.
	 *
	 * @param power the power spectra, {@code [frames][bins]}
	 * @param bank  the filterbank, {@code [bins][bands]}
	 * @return the band energies, {@code [frames][bands]}
	 */
	private static double[][] referenceMel(double[][] power, double[][] bank) {
		int bands = bank[0].length;
		double[][] result = new double[power.length][bands];
		for (int t = 0; t < power.length; t++) {
			for (int m = 0; m < bands; m++) {
				for (int k = 0; k < bank.length; k++) {
					result[t][m] += power[t][k] * bank[k][m];
				}
			}
		}
		return result;
	}

	/**
	 * The power spectra of the first frames of a signal centered by reflect padding: frame
	 * {@code t} is the periodic-Hann weighted window centered on sample {@code t * hop}, and its
	 * power is computed by a direct DFT for the {@code fftSize / 2 + 1} non-negative bins.
	 *
	 * @param samples the signal
	 * @param fftSize the FFT size
	 * @param hop     the hop size
	 * @param frames  the number of frames
	 * @return the power spectra, {@code [frames][bins]}
	 */
	private static double[][] referencePower(double[] samples, int fftSize, int hop, int frames) {
		int n = samples.length;
		int pad = fftSize / 2;
		double[] padded = new double[n + 2 * pad];
		for (int j = 0; j < padded.length; j++) {
			int offset = Math.abs(j - pad);
			padded[j] = samples[(n - 1) - Math.abs((n - 1) - offset)];
		}

		int bins = fftSize / 2 + 1;
		double[][] power = new double[frames][bins];
		for (int t = 0; t < frames; t++) {
			for (int k = 0; k < bins; k++) {
				double re = 0;
				double im = 0;
				for (int j = 0; j < fftSize; j++) {
					double w = 0.5 * (1 - Math.cos(2 * Math.PI * j / fftSize));
					double x = padded[t * hop + j] * w;
					re += x * Math.cos(2 * Math.PI * k * j / fftSize);
					im -= x * Math.sin(2 * Math.PI * k * j / fftSize);
				}
				power[t][k] = re * re + im * im;
			}
		}
		return power;
	}
}
