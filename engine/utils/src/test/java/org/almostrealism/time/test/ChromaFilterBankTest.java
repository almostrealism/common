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
import org.almostrealism.time.SpectralFeatures;
import org.almostrealism.util.TestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import static org.junit.Assert.fail;

/**
 * Tests for {@link SpectralFeatures#chromaFilterBank}: a pure tone lands in its pitch class (0 = C),
 * the two non-zero weights of every in-band bin sum to one, and bins outside the band are zero.
 */
public class ChromaFilterBankTest extends TestSuiteBase implements SpectralFeatures, TestFeatures {

	/** The FFT size the chroma band is built for. */
	private static final int FFT_SIZE = 8192;
	/** The sample rate the bin frequencies are derived from. */
	private static final int SAMPLE_RATE = 44100;
	/** The lowest frequency admitted to the chromagram, in Hz. */
	private static final double F_MIN = 100;
	/** The highest frequency admitted to the chromagram, in Hz. */
	private static final double F_MAX = 5000;

	/** The bin nearest a frequency projects almost entirely onto that frequency's pitch class. */
	@Test(timeout = 60000)
	public void aPureToneLandsInItsPitchClass() {
		// A4 = 440 Hz is pitch class 9 (A); C5 = 523.25 Hz is pitch class 0 (C), reached by wrap-around
		assertPitchClass(440.0, 9);
		assertPitchClass(523.25, 0);
	}

	/** Every bin inside the band splits its unit weight between the two nearest pitch classes. */
	@Test(timeout = 60000)
	public void inBandWeightsSumToOne() {
		int bins = FFT_SIZE / 2 + 1;
		PackedCollection bank = chromaFilterBank(FFT_SIZE, SAMPLE_RATE, F_MIN, F_MAX).evaluate();
		double binHz = (double) SAMPLE_RATE / FFT_SIZE;

		for (int k = 0; k < bins; k++) {
			double rowSum = chromaRowSum(bank, k);
			double f = k * binHz;
			if (f >= F_MIN && f <= F_MAX) {
				assertEquals("bin " + k, 1.0, rowSum, 1e-5);
			} else {
				assertEquals("bin " + k, 0.0, rowSum, 1e-9);
			}
		}
	}

	/**
	 * The band is inclusive: with one-hertz bins, the bins at exactly {@code fMin} and {@code fMax}
	 * keep their unit weight while the bins immediately outside them are zero.
	 */
	@Test(timeout = 60000)
	public void bandEdgesAreInclusive() {
		int fftSize = 1024;
		int sampleRate = 1024;
		int lowBin = 100;
		int highBin = 400;
		PackedCollection bank = chromaFilterBank(fftSize, sampleRate, lowBin, highBin).evaluate();

		assertEquals("bin below fMin", 0.0, chromaRowSum(bank, lowBin - 1), 1e-9);
		assertEquals("bin at fMin", 1.0, chromaRowSum(bank, lowBin), 1e-5);
		assertEquals("bin at fMax", 1.0, chromaRowSum(bank, highBin), 1e-5);
		assertEquals("bin above fMax", 0.0, chromaRowSum(bank, highBin + 1), 1e-9);
	}

	/** An empty or inverted band, and a non-positive FFT size, are rejected. */
	@Test(timeout = 60000)
	public void rejectsAnEmptyBandOrNonPositiveSize() {
		assertRejected(FFT_SIZE, F_MAX, F_MIN);
		assertRejected(FFT_SIZE, F_MIN, F_MIN);
		assertRejected(0, F_MIN, F_MAX);
	}

	/**
	 * A band reaching down to 0 Hz is rejected, since it would admit the DC bin, which has no pitch
	 * class; a positive {@code fMin} below the first bin is accepted and leaves the DC row empty.
	 */
	@Test(timeout = 60000)
	public void rejectsABandThatAdmitsTheDcBin() {
		assertRejected(FFT_SIZE, 0.0, F_MAX);
		assertRejected(FFT_SIZE, -F_MIN, F_MAX);

		PackedCollection bank = chromaFilterBank(1024, 1024, 0.5, 400).evaluate();
		assertEquals("DC bin", 0.0, chromaRowSum(bank, 0), 1e-9);
		assertEquals("first bin above DC", 1.0, chromaRowSum(bank, 1), 1e-5);
	}

	/**
	 * Asserts that building a chroma filter bank with the given arguments is rejected.
	 *
	 * @param fftSize the FFT size
	 * @param fMin    the lowest frequency of the band, in Hz
	 * @param fMax    the highest frequency of the band, in Hz
	 */
	private void assertRejected(int fftSize, double fMin, double fMax) {
		try {
			chromaFilterBank(fftSize, SAMPLE_RATE, fMin, fMax);
			fail("chromaFilterBank should reject fftSize " + fftSize + ", band " + fMin + " to " + fMax);
		} catch (IllegalArgumentException expected) {
			// expected
		}
	}

	/**
	 * Sums the twelve pitch-class weights of one row of a chroma filter bank.
	 *
	 * @param bank the evaluated filter bank, shape {@code [numFreqBins, 12]}
	 * @param bin  the frequency bin whose row is summed
	 * @return the total weight the bin contributes to the chromagram
	 */
	private static double chromaRowSum(PackedCollection bank, int bin) {
		double sum = 0;
		for (int pc = 0; pc < 12; pc++) sum += bank.toDouble(bin * 12 + pc);
		return sum;
	}

	/** Frequencies outside the band contribute nothing to the chromagram. */
	@Test(timeout = 60000)
	public void outOfBandTonesAreZero() {
		assertChromaEnergyZero(50.0);
		assertChromaEnergyZero(6000.0);
	}

	/**
	 * Asserts that a tone at the given frequency projects most strongly onto the expected pitch class.
	 *
	 * @param frequency     the tone frequency in Hz
	 * @param expectedClass the pitch class (0 = C) the chromagram should peak at
	 */
	private void assertPitchClass(double frequency, int expectedClass) {
		PackedCollection chroma = toneChroma(frequency);
		int peak = 0;
		for (int pc = 1; pc < 12; pc++) {
			if (chroma.toDouble(pc) > chroma.toDouble(peak)) peak = pc;
		}
		assertEquals("frequency " + frequency, expectedClass, peak);
	}

	/**
	 * Asserts that a tone at the given frequency contributes no energy to the chromagram.
	 *
	 * @param frequency the tone frequency in Hz, expected to be outside the chroma band
	 */
	private void assertChromaEnergyZero(double frequency) {
		PackedCollection chroma = toneChroma(frequency);
		double total = 0;
		for (int pc = 0; pc < 12; pc++) total += chroma.toDouble(pc);
		assertEquals("frequency " + frequency, 0.0, total, 1e-9);
	}

	/** The chromagram of a spectrum whose energy is entirely in the bin nearest the frequency. */
	private PackedCollection toneChroma(double frequency) {
		int bins = FFT_SIZE / 2 + 1;
		double binHz = (double) SAMPLE_RATE / FFT_SIZE;
		int bin = (int) Math.round(frequency / binHz);

		// a one-hot power spectrum with all energy in the single nearest bin, built in the graph
		CollectionProducer power = greaterThan(abs(integers(0, bins).subtract(c((double) bin))),
				c(0.5), c(0.0), c(1.0));

		return matmul(power.reshape(shape(1, bins)),
				chromaFilterBank(FFT_SIZE, SAMPLE_RATE, F_MIN, F_MAX)).reshape(shape(12)).evaluate();
	}
}
