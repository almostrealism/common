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

package org.almostrealism.color.test;

import org.almostrealism.color.RGB;
import org.almostrealism.texture.SpectrumMap;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests for the wavelength constructor {@link RGB#RGB(double)}.
 *
 * <p>The constructor's colour bands were written as inclusive integer ranges
 * ({@code <= 439} then {@code >= 440}) applied to a {@code double}, so a fractional
 * wavelength between two bands (439.5nm, for example) matched none of them and was
 * rendered black. The bands are now contiguous half-open intervals; each boundary is
 * checked here with a wavelength half a nanometre below it.</p>
 */
public class RGBWavelengthTest extends TestSuiteBase {
	/** Tolerance for comparing channel values. */
	private static final double EPSILON = 1e-5;

	/**
	 * Asserts the three channels of the colour constructed for a wavelength.
	 *
	 * @param nanom the wavelength in nanometres
	 * @param r     the expected red channel
	 * @param g     the expected green channel
	 * @param b     the expected blue channel
	 */
	private static void assertWavelength(double nanom, double r, double g, double b) {
		RGB c = new RGB(nanom);
		Assert.assertEquals("red at " + nanom, r, c.getRed(), EPSILON);
		Assert.assertEquals("green at " + nanom, g, c.getGreen(), EPSILON);
		Assert.assertEquals("blue at " + nanom, b, c.getBlue(), EPSILON);
	}

	/** A wavelength in the green-to-yellow band produces partial red and full green. */
	@Test(timeout = 30000)
	public void greenWavelength() {
		assertWavelength(550.0, 40.0 / 70.0, 1.0, 0.0);
	}

	/** Fractional wavelengths just below each colour-band boundary are not black. */
	@Test(timeout = 30000)
	public void fractionalWavelengthsAtColourBoundaries() {
		assertWavelength(439.5, 0.5 / 90.0, 0.0, 1.0);
		assertWavelength(489.5, 0.0, 49.5 / 50.0, 1.0);
		assertWavelength(509.5, 0.0, 1.0, 0.5 / 20.0);
		assertWavelength(579.5, 69.5 / 70.0, 1.0, 0.0);
		assertWavelength(644.5, 1.0, 0.5 / 65.0, 0.0);
	}

	/**
	 * Fractional wavelengths at the boundaries of the edge-intensity ramps keep their
	 * intensity: 419.5nm and 700.5nm fell between the ramp and flat ranges and were
	 * given zero intensity.
	 */
	@Test(timeout = 30000)
	public void fractionalWavelengthsAtIntensityBoundaries() {
		double low = 0.3 + 0.7 * 69.5 / 70.0;
		assertWavelength(419.5, low * 20.5 / 90.0, 0.0, low);

		double high = 0.3 + 0.7 * 79.5 / 80.0;
		assertWavelength(700.5, high, 0.0, 0.0);
	}

	/** Whole-number wavelengths at each boundary belong to the band that starts there. */
	@Test(timeout = 30000)
	public void boundaryWavelengths() {
		assertWavelength(440.0, 0.0, 0.0, 1.0);
		assertWavelength(490.0, 0.0, 1.0, 1.0);
		assertWavelength(510.0, 0.0, 1.0, 0.0);
		assertWavelength(580.0, 1.0, 1.0, 0.0);
		assertWavelength(645.0, 1.0, 0.0, 0.0);
		assertWavelength(800.0, 0.0, 0.0, 0.0);
	}

	/**
	 * A spectrum concentrated in a narrow band around 550nm integrates to the colour
	 * of that wavelength. The distribution is expressed in micrometres.
	 */
	@Test(timeout = 60000)
	public void spectrumMapIntegratesNarrowBand() {
		SpectrumMap spectrum = new SpectrumMap();
		spectrum.addRange(0.55, 0.5501, 1.0);

		RGB integrated = spectrum.getIntegrated();
		Assert.assertEquals(40.0 / 70.0, integrated.getRed(), 2e-3);
		Assert.assertEquals(1.0, integrated.getGreen(), 2e-3);
		Assert.assertEquals(0.0, integrated.getBlue(), 2e-3);
	}
}
