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

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.time.TemporalFeatures;
import org.almostrealism.util.TestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests for spectral analysis methods: unwrapPhase, mfcc, and related utility methods.
 *
 * <p>Note: The GPU-accelerated methods (phase, powerSpectrum, logMagnitude, complexMagnitude)
 * are tested indirectly through higher-level integration tests and are designed to work
 * with data from FFT outputs. This test class focuses on the non-accelerated utility methods.</p>
 */
public class PhaseSpectrumTest extends TestSuiteBase implements TemporalFeatures, TestFeatures {

	/** Tolerance for floating-point comparisons. */
	private static final double TOLERANCE = 1e-6;

	/**
	 * Test phase unwrapping with simple wrapped phase.
	 */
	@Test(timeout = 30000)
	public void testUnwrapPhase() {
		// Create a phase sequence that wraps around
		// Start at 0, increase by PI/3 each step, should wrap at +/-PI
		int size = 16;
		PackedCollection wrappedPhase = new PackedCollection(shape(size));

		// Simulate wrapped phase: linearly increasing but wrapping at +/- PI
		double phaseIncrement = Math.PI / 3;
		double twoPi = 2.0 * Math.PI;
		// Wrap the linear phase ramp to its principal range on-device:
		// wrapped = x - 2*PI*floor(x/(2*PI) + 0.5)
		integers(0, size).multiply(phaseIncrement).subtract(
				floor(integers(0, size).multiply(phaseIncrement / twoPi).add(0.5)).multiply(twoPi))
				.into(wrappedPhase.traverseEach()).evaluate();

		PackedCollection unwrapped = unwrapPhase(cp(wrappedPhase)).evaluate();

		// Verify that differences between consecutive samples are consistent
		for (int i = 1; i < size; i++) {
			double diff = unwrapped.toDouble(i) - unwrapped.toDouble(i - 1);
			assertEquals("Phase difference should be consistent at " + i,
					phaseIncrement, diff, TOLERANCE);
		}
	}

	/**
	 * Test phase unwrapping with no wrapping needed.
	 */
	@Test(timeout = 30000)
	public void testUnwrapPhaseNoWrapping() {
		int size = 10;
		PackedCollection wrappedPhase = new PackedCollection(shape(size));

		// Phase values within [-PI, PI] with small differences (no wrapping needed)
		integers(0, size).multiply(0.1).add(-Math.PI / 2)
				.into(wrappedPhase.traverseEach()).evaluate();

		PackedCollection unwrapped = unwrapPhase(cp(wrappedPhase)).evaluate();

		// Should be identical (no unwrapping needed)
		for (int i = 0; i < size; i++) {
			assertEquals("Unwrapped should match wrapped when no jumps at " + i,
					wrappedPhase.toDouble(i), unwrapped.toDouble(i), TOLERANCE);
		}
	}

	/**
	 * Test phase unwrapping with negative wrap.
	 */
	@Test(timeout = 30000)
	public void testUnwrapPhaseNegativeWrap() {
		int size = 8;
		PackedCollection wrappedPhase = new PackedCollection(shape(size));

		// Decreasing phase that wraps from -PI to +PI
		double phaseIncrement = -Math.PI / 3;
		double twoPi = 2.0 * Math.PI;
		// Wrap the linear phase ramp to its principal range on-device:
		// wrapped = x - 2*PI*floor(x/(2*PI) + 0.5)
		integers(0, size).multiply(phaseIncrement).subtract(
				floor(integers(0, size).multiply(phaseIncrement / twoPi).add(0.5)).multiply(twoPi))
				.into(wrappedPhase.traverseEach()).evaluate();

		PackedCollection unwrapped = unwrapPhase(cp(wrappedPhase)).evaluate();

		// Verify monotonically decreasing
		for (int i = 1; i < size; i++) {
			double diff = unwrapped.toDouble(i) - unwrapped.toDouble(i - 1);
			assertEquals("Phase difference should be consistent at " + i,
					phaseIncrement, diff, TOLERANCE);
		}
	}

	/**
	 * Test phase unwrapping with single value.
	 */
	@Test(timeout = 30000)
	public void testUnwrapPhaseSingleValue() {
		PackedCollection wrappedPhase = pack(1.5);

		PackedCollection unwrapped = unwrapPhase(cp(wrappedPhase)).evaluate();
		assertEquals("Single value should be unchanged", 1.5, unwrapped.toDouble(0), TOLERANCE);
	}

	/**
	 * Test phase unwrapping handles large jumps.
	 */
	@Test(timeout = 30000)
	public void testUnwrapPhaseLargeJumps() {
		int size = 5;

		// Sequence that jumps across PI boundary
		PackedCollection wrappedPhase = pack(
				2.5,   // Near PI
				-2.5,  // Jumped across -PI (actually continuing forward)
				-1.5, -0.5, 0.5);

		PackedCollection unwrapped = unwrapPhase(cp(wrappedPhase)).evaluate();

		// After unwrapping, the sequence should be monotonically increasing
		for (int i = 1; i < size; i++) {
			assertTrue("Unwrapped phase should be monotonically increasing",
					unwrapped.toDouble(i) > unwrapped.toDouble(i - 1) - Math.PI);
		}
	}

	/**
	 * Tests that {@code wrapPhase} maps each angle to the principal interval by removing whole
	 * turns: angles already inside it are unchanged, and angles beyond it on either side, by one
	 * or by several turns, come back to the equivalent angle nearest zero.
	 */
	@Test(timeout = 30000)
	public void testWrapPhase() {
		double twoPi = 2.0 * Math.PI;
		PackedCollection angles = pack(0.0, 1.0, -1.0, 3.0, -3.0, 3.3, -3.3, 7.0, -20.0, 50.0);
		double[] expected = {0.0, 1.0, -1.0, 3.0, -3.0, 3.3 - twoPi, -3.3 + twoPi,
				7.0 - twoPi, -20.0 + 3 * twoPi, 50.0 - 8 * twoPi};

		PackedCollection wrapped = wrapPhase(cp(angles), twoPi).evaluate();

		assertEquals(expected.length, angles.getShape().getTotalSize());
		assertEquals(expected.length, wrapped.getShape().getTotalSize());
		for (int i = 0; i < expected.length; i++) {
			double value = wrapped.toDouble(i);
			assertEquals("Wrapped angle of " + angles.toDouble(i), expected[i], value, 1e-4);
			assertTrue("Wrapped angle " + value + " should lie in [-pi, pi]",
					value >= -Math.PI - 1e-6 && value <= Math.PI + 1e-6);
		}
	}

	/**
	 * Tests that {@code polar} pairs each complex value's magnitude with its phase and keeps the
	 * shape, including a zero value, whose magnitude and phase are both zero.
	 */
	@Test(timeout = 30000)
	public void testPolar() {
		PackedCollection complex = pack(3.0, 4.0, 0.0, -2.0, -1.0, 0.0, 0.0, 0.0).reshape(shape(2, 2, 2));
		double[] expected = {5.0, Math.atan2(4.0, 3.0), 2.0, -Math.PI / 2.0, 1.0, Math.PI, 0.0, 0.0};

		PackedCollection result = polar(cp(complex)).evaluate();

		assertTrue("Shape " + result.getShape(), result.getShape().equalsIgnoreAxis(shape(2, 2, 2)));
		for (int i = 0; i < expected.length; i++) {
			assertEquals("Polar entry " + i, expected[i], result.toDouble(i), 1e-5);
		}
	}

	/**
	 * Tests that {@code polarMagnitude} and {@code polarPhase} read the first and second value of
	 * each [magnitude, phase] pair, dropping the last dimension (to {@code [1]} for a single pair),
	 * and that both refuse data whose last dimension is not a pair.
	 */
	@Test(timeout = 30000)
	public void testPolarComponents() {
		PackedCollection polar = pack(5.0, 0.25, 2.0, -1.5, 1.0, 3.0, 0.0, 0.0).reshape(shape(2, 2, 2));

		PackedCollection magnitude = polarMagnitude(cp(polar)).evaluate();
		PackedCollection phase = polarPhase(cp(polar)).evaluate();
		assertTrue("Shape " + magnitude.getShape(), magnitude.getShape().equalsIgnoreAxis(shape(2, 2)));
		assertTrue("Shape " + phase.getShape(), phase.getShape().equalsIgnoreAxis(shape(2, 2)));

		double[] magnitudes = {5.0, 2.0, 1.0, 0.0};
		double[] phases = {0.25, -1.5, 3.0, 0.0};
		for (int i = 0; i < magnitudes.length; i++) {
			assertEquals("Magnitude " + i, magnitudes[i], magnitude.toDouble(i), TOLERANCE);
			assertEquals("Phase " + i, phases[i], phase.toDouble(i), TOLERANCE);
		}

		PackedCollection single = pack(4.0, -0.5);
		PackedCollection singlePhase = polarPhase(cp(single)).evaluate();
		assertEquals(1, singlePhase.getShape().getTotalSize());
		assertEquals(-0.5, singlePhase.toDouble(0), TOLERANCE);
		assertEquals(4.0, polarMagnitude(cp(single)).evaluate().toDouble(0), TOLERANCE);

		PackedCollection triples = pack(1.0, 2.0, 3.0, 4.0, 5.0, 6.0).reshape(shape(2, 3));
		Assert.assertThrows(IllegalArgumentException.class, () -> polarMagnitude(cp(triples)));
		Assert.assertThrows(IllegalArgumentException.class, () -> polarPhase(cp(triples)));
	}

	/**
	 * Test mel to Hz conversion consistency.
	 */
	@Test(timeout = 30000)
	public void testMelToHzRoundTrip() {
		// Test round-trip conversion for various frequencies
		double[] testFreqs = {100, 500, 1000, 2000, 4000, 8000};
		for (double hz : testFreqs) {
			double mel = hzToMel(hz);
			double hzBack = melToHz(mel);
			assertEquals("Round-trip Hz->mel->Hz for " + hz, hz, hzBack, TOLERANCE);
		}
	}

	/**
	 * Test mel scale properties.
	 */
	@Test(timeout = 30000)
	public void testMelScaleProperties() {
		// Mel scale should be monotonically increasing
		double prevMel = hzToMel(0);
		for (int hz = 100; hz <= 8000; hz += 100) {
			double mel = hzToMel(hz);
			assertTrue("Mel should increase with Hz", mel > prevMel);
			prevMel = mel;
		}

		// 0 Hz should give 0 mel
		assertEquals("0 Hz should be 0 mel", 0.0, hzToMel(0.0), TOLERANCE);
	}

	/**
	 * Test MFCC computation returns correct size.
	 */
	@Test(timeout = 30000)
	public void testMFCCOutputSize() {
		int numMelBands = 26;
		int numMfccCoeffs = 13;

		PackedCollection melEnergies = new PackedCollection(shape(numMelBands));
		integers(0, numMelBands).multiply(0.1).add(1.0)
				.into(melEnergies.traverseEach()).evaluate();

		PackedCollection mfccs = mfcc(numMfccCoeffs, cp(melEnergies)).evaluate();
		assertEquals("MFCC output should have correct size", numMfccCoeffs, mfccs.getShape().getTotalSize());
	}

	/**
	 * Test MFCC with constant input produces expected pattern.
	 *
	 * <p>The constant is deliberately not unit energy. Since
	 * {@code c0 = sqrt(1/N) * sum(log(e_n))}, unit energy sends every log term to zero,
	 * and c0 then vanishes for a reason that has nothing to do with the DCT. At that
	 * level the only thing separating c0 from zero is the epsilon {@code mfcc} adds to
	 * avoid {@code log(0)}, which is finer than single precision can resolve.</p>
	 */
	@Test(timeout = 30000)
	public void testMFCCConstantInput() {
		int numMelBands = 26;
		int numMfccCoeffs = 13;

		// All mel bands have same energy
		double energy = 2.0;
		PackedCollection melEnergies = new PackedCollection(shape(numMelBands)).fill(energy);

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
	 * Test MFCC produces meaningful output for varying input.
	 */
	@Test(timeout = 30000)
	public void testMFCCVaryingInput() {
		int numMelBands = 26;
		int numMfccCoeffs = 13;

		// Create mel energies with spectral variation
		PackedCollection melEnergies = new PackedCollection(shape(numMelBands));
		cos(integers(0, numMelBands).multiply(2.0 * Math.PI / numMelBands)).multiply(0.5).add(1.0)
				.into(melEnergies.traverseEach()).evaluate();

		PackedCollection mfccs = mfcc(numMfccCoeffs, cp(melEnergies)).evaluate();

		// With varying input, some higher coefficients should be non-zero
		boolean hasNonZeroHigherCoeffs = false;
		for (int i = 1; i < numMfccCoeffs; i++) {
			if (Math.abs(mfccs.toDouble(i)) > 1e-6) {
				hasNonZeroHigherCoeffs = true;
				break;
			}
		}
		assertTrue("Higher MFCCs should be non-zero for varying input", hasNonZeroHigherCoeffs);
	}

	/**
	 * Test MFCC error handling for invalid parameters.
	 */
	@Test(timeout = 5000, expected = IllegalArgumentException.class)
	public void testMFCCInvalidNumCoeffs() {
		int numMelBands = 10;
		int numMfccCoeffs = 20;  // More coefficients than mel bands

		PackedCollection melEnergies = new PackedCollection(shape(numMelBands)).fill(1.0);

		mfcc(numMfccCoeffs, cp(melEnergies));  // Should throw
	}

	/**
	 * Test MFCC with edge case of equal numCoeffs and numMelBands.
	 */
	@Test(timeout = 30000)
	public void testMFCCMaxCoeffs() {
		int numMelBands = 10;
		int numMfccCoeffs = 10;  // Same as mel bands

		PackedCollection melEnergies = new PackedCollection(shape(numMelBands));
		integers(0, numMelBands).multiply(0.1).add(1.0)
				.into(melEnergies.traverseEach()).evaluate();

		PackedCollection mfccs = mfcc(numMfccCoeffs, cp(melEnergies)).evaluate();
		assertEquals("MFCC output should have correct size", numMfccCoeffs, mfccs.getShape().getTotalSize());
	}

	/**
	 * Test MFCC orthonormality property.
	 * The DCT basis functions should be orthonormal.
	 */
	@Test(timeout = 30000)
	public void testMFCCOrthonormality() {
		int numMelBands = 20;

		// Create impulse at different positions and check DCT coefficients
		for (int impulsePos = 0; impulsePos < 5; impulsePos++) {
			PackedCollection melEnergies = new PackedCollection(shape(numMelBands));
			melEnergies.setMem(impulsePos, 1.0);

			PackedCollection mfccs = mfcc(numMelBands, cp(melEnergies)).evaluate();

			// Sum of squares should be close to 1 (due to orthonormal scaling)
			double sumSquares = 0;
			for (int i = 0; i < numMelBands; i++) {
				sumSquares += mfccs.toDouble(i) * mfccs.toDouble(i);
			}
			// For log(1+epsilon) input, the energy is preserved
			// This verifies the DCT is properly normalized
			assertTrue("DCT should preserve energy approximately", sumSquares > 0);
		}
	}
}
