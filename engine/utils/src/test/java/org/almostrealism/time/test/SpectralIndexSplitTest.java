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

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.time.SpectrogramFeatures;
import org.almostrealism.time.TemporalFeatures;
import org.almostrealism.time.computations.WindowComputation;
import org.almostrealism.util.TestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

/**
 * Tests the spectral features whose kernels locate each element of a matrix by its row and
 * column, at a length of {@code 41}: a single-precision device that applies a division by
 * {@code 41} as a multiplication by its rounded reciprocal puts the first element of row {@code 1}
 * in row {@code 0}. Each result is compared with a reference computed on the host.
 */
public class SpectralIndexSplitTest extends TestSuiteBase implements TemporalFeatures, TestFeatures {
	/** A length whose single-precision reciprocal is not exact at the first row boundary. */
	private static final int SIZE = 41;

	/**
	 * {@link SpectrogramFeatures#dft(int, io.almostrealism.relation.Producer)} of several runs of
	 * length {@code 41} matches the defining sum.
	 */
	@Test(timeout = 120000)
	public void dftOfNonPowerOfTwoLength() {
		int runs = 3;
		PackedCollection input = new PackedCollection(shape(runs * SIZE)).randFill();

		PackedCollection spectrum = dft(SIZE, cp(input)).evaluate();

		for (int r = 0; r < runs; r++) {
			assertSpectrum("run " + r, input, r * SIZE, spectrum, r * SIZE * 2, null);
		}
	}

	/**
	 * {@link SpectrogramFeatures#stft} with a {@code 41}-sample window frames the signal at the
	 * expected samples: every frame matches the transform of its own windowed samples.
	 */
	@Test(timeout = 120000)
	public void stftFramesNonPowerOfTwoWindow() {
		int hopSize = 10;
		int numFrames = 9;
		int length = (numFrames - 1) * hopSize + SIZE;

		PackedCollection signal = new PackedCollection(shape(length)).randFill();

		PackedCollection window = window(WindowComputation.Type.HANN, SIZE).evaluate();
		PackedCollection frames = stft(SIZE, hopSize, WindowComputation.Type.HANN, cp(signal), numFrames)
				.evaluate();

		for (int f = 0; f < numFrames; f++) {
			assertSpectrum("frame " + f, signal, f * hopSize, frames, f * SIZE * 2, window);
		}
	}

	/**
	 * {@link SpectrogramFeatures#mfcc} over {@code 41} mel bands, returning {@code 41} coefficients,
	 * matches the orthonormal DCT-II of the log energies.
	 */
	@Test(timeout = 120000)
	public void mfccOfNonPowerOfTwoBandCount() {
		PackedCollection energies = cp(new PackedCollection(shape(SIZE)).randFill()).add(c(0.5)).evaluate();
		double[] logEnergies = new double[SIZE];
		for (int n = 0; n < SIZE; n++) {
			logEnergies[n] = Math.log(energies.toDouble(n));
		}

		PackedCollection coefficients = mfcc(SIZE, cp(energies)).evaluate();

		for (int k = 0; k < SIZE; k++) {
			double sum = 0.0;
			for (int n = 0; n < SIZE; n++) {
				sum += logEnergies[n] * Math.cos(Math.PI * k * (2 * n + 1) / (2.0 * SIZE));
			}

			double expected = Math.sqrt((k == 0 ? 1.0 : 2.0) / SIZE) * sum;
			assertEquals("coefficient " + k, expected, coefficients.toDouble(k), 1e-3);
		}
	}

	/**
	 * Asserts that {@code SIZE} interleaved complex values of {@code spectrum} are the discrete
	 * Fourier transform of {@code SIZE} values of {@code signal}, each multiplied by the matching
	 * window value when a window is given.
	 *
	 * @param label          a description of the run for failure messages
	 * @param signal         the transformed values
	 * @param signalOffset   the position of the first transformed value
	 * @param spectrum       the computed spectra
	 * @param spectrumOffset the position of the first real part
	 * @param window         the window applied before the transform, or {@code null} for none
	 */
	private void assertSpectrum(String label, PackedCollection signal, int signalOffset,
								PackedCollection spectrum, int spectrumOffset, PackedCollection window) {
		for (int k = 0; k < SIZE; k++) {
			double re = 0.0;
			double im = 0.0;
			for (int n = 0; n < SIZE; n++) {
				double x = signal.toDouble(signalOffset + n) * (window == null ? 1.0 : window.toDouble(n));
				double angle = 2.0 * Math.PI * ((long) k * n % SIZE) / SIZE;
				re += x * Math.cos(angle);
				im -= x * Math.sin(angle);
			}

			assertEquals(label + " bin " + k + " real", re, spectrum.toDouble(spectrumOffset + 2 * k), 1e-3);
			assertEquals(label + " bin " + k + " imaginary", im, spectrum.toDouble(spectrumOffset + 2 * k + 1), 1e-3);
		}
	}
}
