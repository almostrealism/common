/*
 * Copyright 2025 Michael Murray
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

package org.almostrealism.audio.midi.test;

import org.almostrealism.audio.midi.MidiCCSource;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * Tests for {@link MidiCCSource}.
 */
public class MidiCCSourceTest extends TestSuiteBase {

	/**
	 * Tests that raw MIDI CC values (0-127) are mapped to normalized range (0.0-1.0).
	 */
	@Test(timeout = 5000)
	public void testDefaultRange() {
		MidiCCSource source = new MidiCCSource(1);

		source.setValue(0);
		assertEquals(0.0, source.getValue(), 0.001);

		source.setValue(127);
		assertEquals(1.0, source.getValue(), 0.001);

		source.setValue(64);
		assertEquals(0.5, source.getValue(), 0.02);  // 64/127 ~= 0.504
	}

	/**
	 * Tests that a custom value range can be set and maps correctly from MIDI values.
	 */
	@Test(timeout = 5000)
	public void testCustomRange() {
		MidiCCSource source = new MidiCCSource(1);
		source.setRange(100.0, 5000.0);

		source.setValue(0);
		assertEquals(100.0, source.getValue(), 0.1);

		source.setValue(127);
		assertEquals(5000.0, source.getValue(), 0.1);

		// Midpoint should be around 2550
		source.setValue(64);
		double mid = source.getValue();
		assertTrue("Mid value should be around 2550", mid > 2400 && mid < 2700);
	}

	/**
	 * Tests that bipolar mode correctly centers around 0 with symmetric min/max.
	 */
	@Test(timeout = 5000)
	public void testBipolarMode() {
		MidiCCSource source = new MidiCCSource(1);
		source.setBipolar(true);
		source.setRange(-1.0, 1.0);

		// Center (64) should be near 0
		source.setValue(64);
		assertEquals(0.0, source.getValue(), 0.02);

		// Min should be -1
		source.setValue(0);
		assertEquals(-1.0, source.getValue(), 0.02);

		// Max should be +1
		source.setValue(127);
		assertEquals(1.0, source.getValue(), 0.02);
	}

	/**
	 * Tests that bipolar mode respects its documented anchors and output range exactly.
	 *
	 * <p>{@link MidiCCSource#normalizeValue(int)} documents the bipolar anchors
	 * {@code 0 = -1.0}, {@code 64 = 0.0} and {@code 127 = +1.0}, and the configured
	 * range sets {@code -1.0} as the minimum output. A shared divisor of {@code 63}
	 * placed {@code 127} at {@code +1.0} but sent {@code 0} to {@code -1.0159} — below
	 * the documented minimum and outside the configured range. {@link #testBipolarMode()}
	 * did not catch this because its {@code 0.02} tolerance is wider than the
	 * {@code 0.0159} overshoot. This asserts the minimum anchor precisely and verifies no
	 * CC value drives the output past either configured bound.</p>
	 */
	@Test(timeout = 5000)
	public void testBipolarRespectsConfiguredRange() {
		MidiCCSource source = new MidiCCSource(1);
		source.setBipolar(true);
		source.setRange(-1.0, 1.0);

		source.setValue(0);
		assertEquals(-1.0, source.getValue(), 1e-9);

		source.setValue(127);
		assertEquals(1.0, source.getValue(), 1e-9);

		for (int cc = 0; cc <= 127; cc++) {
			source.setValue(cc);
			double value = source.getValue();
			assertTrue("CC " + cc + " produced " + value + ", below the configured minimum",
					value >= -1.0);
			assertTrue("CC " + cc + " produced " + value + ", above the configured maximum",
					value <= 1.0);
		}
	}

	/**
	 * Tests that the S-curve in bipolar mode keeps the documented anchors and rises
	 * monotonically from the minimum to the maximum of the configured range.
	 *
	 * <p>Bipolar normalization yields values in {@code [-1, 1]}, while the sine S-curve
	 * {@code 0.5 * (1 + sin(pi * (v - 0.5)))} is shaped for {@code [0, 1]}. Applied to a
	 * bipolar value directly it sends {@code -1} to {@code 1} and {@code 0} to {@code 0},
	 * so CC {@code 0} produced the configured maximum and the output fell rather than
	 * rose across the lower half of the controller's travel.</p>
	 */
	@Test(timeout = 5000)
	public void testBipolarSCurveIsMonotonicBetweenAnchors() {
		MidiCCSource source = new MidiCCSource(1);
		source.setBipolar(true);
		source.setCurve(MidiCCSource.CurveType.S_CURVE);
		source.setRange(-1.0, 1.0);

		source.setValue(0);
		assertEquals(-1.0, source.getValue(), 1e-9);

		source.setValue(64);
		assertEquals(0.0, source.getValue(), 1e-9);

		source.setValue(127);
		assertEquals(1.0, source.getValue(), 1e-9);

		source.setValue(0);
		double previous = source.getValue();

		for (int cc = 1; cc <= 127; cc++) {
			source.setValue(cc);
			double value = source.getValue();
			assertTrue("CC " + cc + " produced " + value + ", below CC " + (cc - 1)
					+ " which produced " + previous, value >= previous);
			previous = value;
		}
	}

	/**
	 * Tests that the S-curve in unipolar mode is applied to the normalized value
	 * directly: the endpoints stay fixed, the curve is point-symmetric about the
	 * center of the controller travel, it rises monotonically, and it follows the
	 * sine shape {@code 0.5 * (1 + sin(pi * (v - 0.5)))} rather than a straight line.
	 */
	@Test(timeout = 5000)
	public void testUnipolarSCurveShape() {
		MidiCCSource source = new MidiCCSource(1);
		source.setCurve(MidiCCSource.CurveType.S_CURVE);

		source.setValue(0);
		assertEquals(0.0, source.getValue(), 1e-9);

		source.setValue(127);
		assertEquals(1.0, source.getValue(), 1e-9);

		source.setValue(32);
		double expected = 0.5 * (1.0 + Math.sin(Math.PI * (32 / 127.0 - 0.5)));
		double low = source.getValue();
		assertEquals(expected, low, 1e-9);
		assertTrue("S-curve should flatten below the linear map near the bottom",
				low < 32 / 127.0);

		source.setValue(127 - 32);
		assertEquals(1.0, low + source.getValue(), 1e-9);

		source.setValue(0);
		double previous = source.getValue();

		for (int cc = 1; cc <= 127; cc++) {
			source.setValue(cc);
			double value = source.getValue();
			assertTrue("CC " + cc + " produced " + value + ", below CC " + (cc - 1)
					+ " which produced " + previous, value > previous);
			previous = value;
		}
	}

	/**
	 * Tests that exponential curve mapping produces lower values at low inputs.
	 */
	@Test(timeout = 5000)
	public void testExponentialCurve() {
		MidiCCSource source = new MidiCCSource(1);
		source.setCurve(MidiCCSource.CurveType.EXPONENTIAL);

		// Exponential should give lower values at low inputs
		source.setValue(32);
		double expValue = source.getValue();

		MidiCCSource linearSource = new MidiCCSource(1);
		linearSource.setValue(32);
		double linearValue = linearSource.getValue();

		assertTrue("Exponential should be lower at low input", expValue < linearValue);
	}

	/**
	 * Tests that logarithmic curve mapping produces higher values at low inputs.
	 */
	@Test(timeout = 5000)
	public void testLogarithmicCurve() {
		MidiCCSource source = new MidiCCSource(1);
		source.setCurve(MidiCCSource.CurveType.LOGARITHMIC);

		// Logarithmic should give higher values at low inputs
		source.setValue(32);
		double logValue = source.getValue();

		MidiCCSource linearSource = new MidiCCSource(1);
		linearSource.setValue(32);
		double linearValue = linearSource.getValue();

		assertTrue("Logarithmic should be higher at low input", logValue > linearValue);
	}

	/**
	 * Tests that smoothing gradually approaches target value over multiple reads.
	 */
	@Test(timeout = 5000)
	public void testSmoothing() {
		MidiCCSource source = new MidiCCSource(1);
		source.setSmoothing(0.9);  // High smoothing

		source.setValue(0);
		source.getValue();

		// Jump to max
		source.setValue(127);
		double firstRead = source.getValue();

		// With 90% smoothing, value should move slowly
		assertTrue("Smoothed value should not jump immediately",
			firstRead < 0.5);

		// Multiple reads should approach target
		for (int i = 0; i < 50; i++) {
			source.getValue();
		}
		double laterRead = source.getValue();
		assertTrue("Value should approach target after multiple reads",
			laterRead > 0.9);
	}

	/**
	 * Tests that getCCNumber() returns the correct MIDI CC number.
	 */
	@Test(timeout = 5000)
	public void testCCNumber() {
		MidiCCSource source = new MidiCCSource(74);  // Cutoff
		assertEquals(74, source.getCCNumber());
	}

	/**
	 * Tests that raw MIDI values are clamped to 0-127 range.
	 */
	@Test(timeout = 5000)
	public void testRawValue() {
		MidiCCSource source = new MidiCCSource(1);

		source.setValue(100);
		assertEquals(100, source.getRawValue());

		// Test clamping
		source.setValue(-10);
		assertEquals(0, source.getRawValue());

		source.setValue(200);
		assertEquals(127, source.getRawValue());
	}

	/**
	 * Tests that isBipolar() reflects the current bipolar setting.
	 */
	@Test(timeout = 5000)
	public void testIsBipolar() {
		MidiCCSource source = new MidiCCSource(1);
		assertFalse(source.isBipolar());

		source.setBipolar(true);
		assertTrue(source.isBipolar());
	}

	/**
	 * Tests that tick() returns a non-null operation for compatibility with temporal graphs.
	 */
	@Test(timeout = 5000)
	public void testTickReturnsOperation() {
		MidiCCSource source = new MidiCCSource(1);
		assertNotNull(source.tick());
	}
}
