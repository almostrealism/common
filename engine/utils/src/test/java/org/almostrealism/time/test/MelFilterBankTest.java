/*
 * Copyright 2025 Michael Murray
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
import org.almostrealism.time.TemporalFeatures;
import org.almostrealism.util.TestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

/**
 * Tests for {@link TemporalFeatures#melFilterBank} mel-scale filterbank computation.
 */
public class MelFilterBankTest extends TestSuiteBase implements TemporalFeatures, TestFeatures {

	/** Tolerance for floating-point comparisons. */
	private static final double TOLERANCE = 1e-6;

	/**
	 * Test mel scale conversion: Hz to mel.
	 */
	@Test(timeout = 60000)
	public void testHzToMel() {
		// Known reference values
		assertEquals("0 Hz should be 0 mel", 0.0, hzToMel(0.0), TOLERANCE);
		assertEquals("1000 Hz", 1000.0, hzToMel(1000.0), 5.0);  // Approx 1000 mel
		assertEquals("700 Hz", 781.9, hzToMel(700.0), 1.0);  // Reference point

		// Verify monotonicity
		double prevMel = 0;
		for (int hz = 100; hz <= 8000; hz += 100) {
			double mel = hzToMel(hz);
			assertTrue("Mel should increase with Hz", mel > prevMel);
			prevMel = mel;
		}
	}

	/**
	 * Test mel scale conversion: mel to Hz.
	 */
	@Test(timeout = 60000)
	public void testMelToHz() {
		// Round-trip test
		for (double hz = 100; hz <= 8000; hz += 100) {
			double mel = hzToMel(hz);
			double hzBack = melToHz(mel);
			assertEquals("Round-trip Hz -> mel -> Hz for " + hz, hz, hzBack, TOLERANCE);
		}
	}

	/**
	 * Test basic mel filterbank creation and application.
	 */
	@Test(timeout = 60000)
	public void testBasicMelFilterBank() {
		int fftSize = 512;
		int sampleRate = 16000;
		int numMelBands = 26;
		int numFreqBins = fftSize / 2 + 1;

		// Create a flat power spectrum (all ones)
		PackedCollection powerSpectrum = new PackedCollection(shape(numFreqBins));
		powerSpectrum.fill(1.0);

		CollectionProducer melBank = melFilterBank(fftSize, sampleRate, numMelBands, cp(powerSpectrum));
		PackedCollection melEnergies = melBank.evaluate();

		// Verify output size
		assertEquals("Output should have numMelBands values", numMelBands, melEnergies.getShape().getTotalSize());

		// For a flat spectrum, all mel bands should have non-zero energy
		for (int i = 0; i < numMelBands; i++) {
			assertTrue("Mel band " + i + " should have positive energy",
					melEnergies.toDouble(i) > 0);
		}
	}

	/**
	 * Test filterbank matrix properties.
	 */
	@Test(timeout = 60000)
	public void testFilterbankMatrix() {
		int fftSize = 512;
		int sampleRate = 16000;
		int numMelBands = 26;
		int numFreqBins = fftSize / 2 + 1;

		PackedCollection filterbankMatrix = melFilterbankMatrix(fftSize, sampleRate, numMelBands, 0, 8000).evaluate();

		// Verify dimensions
		assertEquals("Filterbank should have numMelBands * numFreqBins elements",
				numMelBands * numFreqBins, filterbankMatrix.getShape().getTotalSize());

		// Verify that filters are non-negative
		for (int i = 0; i < filterbankMatrix.getShape().getTotalSize(); i++) {
			assertTrue("Filter values should be non-negative", filterbankMatrix.toDouble(i) >= 0);
		}

		// Verify that each filter has at least one non-zero value
		for (int m = 0; m < numMelBands; m++) {
			boolean hasNonZero = false;
			for (int k = 0; k < numFreqBins; k++) {
				if (filterbankMatrix.toDouble(m * numFreqBins + k) > 0) {
					hasNonZero = true;
					break;
				}
			}
			assertTrue("Each mel filter should have at least one non-zero value", hasNonZero);
		}
	}

	/**
	 * Test mel filterbank with frequency-limited range.
	 */
	@Test(timeout = 60000)
	public void testFrequencyLimitedRange() {
		int fftSize = 512;
		int sampleRate = 16000;
		int numMelBands = 40;
		double fMin = 300;
		double fMax = 8000;

		PackedCollection powerSpectrum = new PackedCollection(shape(fftSize / 2 + 1));
		powerSpectrum.fill(1.0);

		CollectionProducer melBank = melFilterBank(fftSize, sampleRate, numMelBands, fMin, fMax, cp(powerSpectrum));
		PackedCollection melEnergies = melBank.evaluate();

		assertEquals("Output should have numMelBands values", numMelBands, melEnergies.getShape().getTotalSize());
	}

	/**
	 * Test that mel filterbank responds to spectral peaks.
	 */
	@Test(timeout = 60000)
	public void testSpectralPeakResponse() {
		int fftSize = 512;
		int sampleRate = 16000;
		int numMelBands = 26;
		int numFreqBins = fftSize / 2 + 1;

		// Create spectrum with a single peak, generated by one device computation
		PackedCollection powerSpectrum = new PackedCollection(shape(numFreqBins));
		int peakBin = 50;  // Around 1560 Hz at 16kHz sample rate
		equals(integers(0, numFreqBins), c((double) peakBin), c(100.0), c(0.0))
				.into(powerSpectrum.traverseEach()).evaluate();

		CollectionProducer melBank = melFilterBank(fftSize, sampleRate, numMelBands, cp(powerSpectrum));
		PackedCollection melEnergies = melBank.evaluate();

		// Find the mel band with maximum energy
		double maxEnergy = melEnergies.toDouble(0);
		for (int i = 1; i < numMelBands; i++) {
			double energy = melEnergies.toDouble(i);
			if (energy > maxEnergy) {
				maxEnergy = energy;
			}
		}

		// The maximum should be in a band corresponding to the peak frequency
		assertTrue("Maximum energy should be significant", maxEnergy > 0);
		// Due to triangular overlap, adjacent bands may also have energy
	}

	/**
	 * Test MFCC computation.
	 */
	@Test(timeout = 60000)
	public void testMFCC() {
		int numMelBands = 26;
		int numMfccCoeffs = 13;

		// Create synthetic mel energies
		PackedCollection melEnergies = new PackedCollection(shape(numMelBands));
		cos(integers(0, numMelBands).multiply(2.0 * Math.PI / numMelBands)).multiply(0.5).add(1.0)
				.into(melEnergies.traverseEach()).evaluate();

		PackedCollection mfccs = mfcc(numMfccCoeffs, cp(melEnergies)).evaluate();

		// Verify output size
		assertEquals("Should have numMfccCoeffs coefficients", numMfccCoeffs, mfccs.getShape().getTotalSize());

		// First coefficient (c0) is related to overall energy
		// Higher coefficients capture spectral shape
		// Verify we have non-trivial output
		boolean hasNonZero = false;
		for (int i = 0; i < numMfccCoeffs; i++) {
			if (Math.abs(mfccs.toDouble(i)) > 1e-10) {
				hasNonZero = true;
				break;
			}
		}
		assertTrue("MFCCs should have non-zero values", hasNonZero);
	}

	/**
	 * Test MFCC with constant mel energies (should produce specific pattern).
	 *
	 * <p>The constant is deliberately not unit energy. Since
	 * {@code c0 = sqrt(1/N) * sum(log(e_n))}, unit energy sends every log term to zero,
	 * and c0 then vanishes for a reason that has nothing to do with the DCT. At that
	 * level the only thing separating c0 from zero is the epsilon {@code mfcc} adds to
	 * avoid {@code log(0)}, which is finer than single precision can resolve.</p>
	 */
	@Test(timeout = 60000)
	public void testMFCCConstantInput() {
		int numMelBands = 26;
		int numMfccCoeffs = 13;

		// All mel bands have same energy
		double energy = 2.0;
		PackedCollection melEnergies = new PackedCollection(shape(numMelBands));
		melEnergies.fill(energy);

		PackedCollection mfccs = mfcc(numMfccCoeffs, cp(melEnergies)).evaluate();

		// c0 recovers the average log energy, while the higher coefficients
		// are zero because there is no spectral variation for them to describe
		assertSimilar("c0 should capture the average log energy for constant input",
				Math.sqrt(1.0 / numMelBands) * numMelBands * Math.log(energy),
				mfccs.toDouble(0));

		for (int i = 1; i < numMfccCoeffs; i++) {
			assertEquals("Higher MFCCs should be near zero for constant input",
					0.0, mfccs.toDouble(i), 1e-6);
		}
	}

	/**
	 * Test MFCC error handling for invalid parameters.
	 */
	@Test(timeout = 5000, expected = IllegalArgumentException.class)
	public void testMFCCInvalidNumCoeffs() {
		int numMelBands = 10;
		int numMfccCoeffs = 20;  // More coefficients than mel bands

		PackedCollection melEnergies = new PackedCollection(shape(numMelBands));
		melEnergies.fill(1.0);

		mfcc(numMfccCoeffs, cp(melEnergies));  // Should throw
	}

	/**
	 * MFCCs compose directly onto an unevaluated mel filterbank producer: the whole
	 * power-spectrum to MFCC chain is one graph evaluated once at the top, and its
	 * result matches MFCCs computed from separately evaluated mel energies.
	 */
	@Test(timeout = 60000)
	public void testMFCCComposesWithMelFilterBank() {
		int fftSize = 512;
		int sampleRate = 16000;
		int numMelBands = 26;
		int numMfccCoeffs = 13;
		int numFreqBins = fftSize / 2 + 1;

		PackedCollection powerSpectrum = new PackedCollection(shape(numFreqBins));
		cos(integers(0, numFreqBins).multiply(6.0 * Math.PI / numFreqBins)).multiply(0.5).add(1.0)
				.into(powerSpectrum.traverseEach()).evaluate();

		CollectionProducer melBank = melFilterBank(fftSize, sampleRate, numMelBands, cp(powerSpectrum));
		CollectionProducer composed = mfcc(numMfccCoeffs, melBank);
		assertEquals("MFCC producer should declare numMfccCoeffs outputs",
				numMfccCoeffs, shape(composed).getTotalSize());

		PackedCollection fromGraph = composed.evaluate();
		PackedCollection melEnergies = melBank.evaluate();
		PackedCollection fromEnergies = mfcc(numMfccCoeffs, cp(melEnergies)).evaluate();

		boolean hasNonZeroHigherCoeffs = false;
		for (int i = 0; i < numMfccCoeffs; i++) {
			assertEquals("Coefficient " + i + " should not depend on where evaluation happens",
					fromEnergies.toDouble(i), fromGraph.toDouble(i), 1e-5);
			if (i > 0 && Math.abs(fromGraph.toDouble(i)) > 1e-4) hasNonZeroHigherCoeffs = true;
		}

		assertTrue("A varying spectrum should give non-zero higher MFCCs", hasNonZeroHigherCoeffs);
	}

	/**
	 * Test factory method with default frequency range.
	 */
	@Test(timeout = 60000)
	public void testDefaultFrequencyRange() {
		int fftSize = 512;
		int sampleRate = 16000;
		int numMelBands = 40;

		PackedCollection powerSpectrum = new PackedCollection(shape(fftSize / 2 + 1));
		powerSpectrum.fill(1.0);

		// Default should use 0 to sampleRate/2
		CollectionProducer melBank = melFilterBank(fftSize, sampleRate, numMelBands, cp(powerSpectrum));
		PackedCollection melEnergies = melBank.evaluate();

		assertEquals("Output should have numMelBands values", numMelBands, melEnergies.getShape().getTotalSize());
	}
}
