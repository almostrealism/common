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

package org.almostrealism.primitives.test;

import org.almostrealism.algebra.Vector;
import org.almostrealism.color.Light;
import org.almostrealism.color.PointLight;
import org.almostrealism.color.RGB;
import org.almostrealism.primitives.SphericalLight;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.Random;

/**
 * Tests {@link SphericalLight}: its default state, the number of samples it produces, how it divides
 * its intensity across them, the attenuation it stamps on each, and that the samples sit on its
 * surface.
 */
public class SphericalLightTest extends TestSuiteBase {
	/** The tolerance for comparing intensities, coefficients, and radii. */
	private static final double TOLERANCE = 1e-6;

	/** A new spherical light has unit intensity, one sample, and inverse-square attenuation. */
	@Test(timeout = 30000)
	public void defaultsAreUnitIntensityAndInverseSquare() {
		SphericalLight light = new SphericalLight();

		assertEquals(1.0, light.getIntensity(), TOLERANCE);
		assertEquals(1, light.getSampleCount());

		double[] att = light.getAttenuationCoefficients();
		assertEquals(0.0, att[0], TOLERANCE);
		assertEquals(0.0, att[1], TOLERANCE);
		assertEquals(1.0, att[2], TOLERANCE);

		assertEquals("Spherical Light", light.toString());
		assertEquals(0, light.getParticleVertices().length);
	}

	/** Requesting a number of samples yields that many lights, splitting the intensity evenly. */
	@Test(timeout = 30000)
	public void samplesSplitIntensity() {
		// A radius of one leaves the surface transform at unit scale, so each sample sits
		// exactly on the unit sphere regardless of the random angles used to place it.
		SphericalLight light = new SphericalLight(new Vector(0.0, 0.0, 0.0), 1.0);
		light.setIntensity(6.0);
		light.setAttenuationCoefficients(0.1, 0.2, 0.3);

		Light[] samples = light.getSamples(3);
		assertEquals(3, samples.length);

		for (Light l : samples) {
			PointLight p = (PointLight) l;
			assertEquals(2.0, p.getIntensity(), TOLERANCE);

			double[] att = p.getAttenuationCoefficients();
			assertEquals(0.1, att[0], TOLERANCE);
			assertEquals(0.2, att[1], TOLERANCE);
			assertEquals(0.3, att[2], TOLERANCE);

			// The sample lies on the surface of the unit sphere.
			assertEquals(1.0, p.getLocation().length(), TOLERANCE);
		}
	}

	/**
	 * Every sample of a light of size 2 lies at distance exactly 2 from its location, the
	 * radius of the sphere, not at size squared.
	 */
	@Test(timeout = 30000)
	public void samplesLieAtRadiusSize() {
		Vector center = new Vector(1.0, -2.0, 0.5);
		SphericalLight light = new SphericalLight(center, 2.0);

		light.setSampleSource(new Random(1));

		for (Light l : light.getSamples(50)) {
			Vector p = ((PointLight) l).getLocation();
			double dx = p.getX() - 1.0;
			double dy = p.getY() + 2.0;
			double dz = p.getZ() - 0.5;
			assertEquals(2.0, Math.sqrt(dx * dx + dy * dy + dz * dz), 1e-5);
		}
	}

	/**
	 * The samples are uniform over the sphere. By Archimedes' hat-box theorem the height
	 * {@code z} of a uniform point on the unit sphere is uniform on {@code [-1, 1]}, so
	 * {@code E[z] = 0}, {@code E[z^2] = 1/3} and {@code P(|z| > 0.9) = 0.1}; by symmetry
	 * half of the points have {@code x > 0}. With 2000 samples the standard error of each
	 * estimate is under 0.012, so a tolerance of 0.04 is beyond three standard errors.
	 * Sampling the polar angle uniformly instead gives {@code E[z^2] = 1/2} and
	 * {@code P(|z| > 0.9) = 0.29}.
	 */
	@Test(timeout = 60000)
	public void samplesAreUniformOverSphere() {
		int n = 2000;
		SphericalLight light = new SphericalLight(new Vector(0.0, 0.0, 0.0), 1.0);
		light.setSampleSource(new Random(12345));
		Light[] samples = light.getSamples(n);

		double sumZ = 0, sumZ2 = 0;
		int polar = 0, positiveX = 0;

		for (Light l : samples) {
			Vector p = ((PointLight) l).getLocation();
			double z = p.getZ();
			sumZ += z;
			sumZ2 += z * z;
			if (Math.abs(z) > 0.9) polar++;
			if (p.getX() > 0) positiveX++;
		}

		assertEquals(0.0, sumZ / n, 0.04);
		assertEquals(1.0 / 3.0, sumZ2 / n, 0.04);
		assertEquals(0.1, polar / (double) n, 0.04);
		assertEquals(0.5, positiveX / (double) n, 0.04);
	}

	/**
	 * A light of size zero, the size a new {@link SphericalLight} has, is a point: every sample
	 * lies at its location and has its color, although its transform is singular.
	 */
	@Test(timeout = 30000)
	public void sizeZeroLightSamplesItsLocation() {
		SphericalLight light = new SphericalLight();
		light.setLocation(new Vector(1.0, -2.0, 0.5));
		light.setColor(new RGB(0.25, 0.5, 0.75));

		Light[] samples = light.getSamples(3);
		assertEquals(3, samples.length);

		for (Light l : samples) {
			Vector p = ((PointLight) l).getLocation();
			assertEquals(1.0, p.getX(), TOLERANCE);
			assertEquals(-2.0, p.getY(), TOLERANCE);
			assertEquals(0.5, p.getZ(), TOLERANCE);
			assertEquals(0.25, l.getColor().getRed(), TOLERANCE);
			assertEquals(0.5, l.getColor().getGreen(), TOLERANCE);
			assertEquals(0.75, l.getColor().getBlue(), TOLERANCE);
		}
	}

	/** The default sample count drives how many lights the no-argument sampler returns. */
	@Test(timeout = 30000)
	public void defaultSampleCountDrivesSampleArray() {
		SphericalLight light = new SphericalLight(new Vector(0.0, 0.0, 0.0), 1.0);
		light.setSampleCount(4);
		assertEquals(4, light.getSampleCount());
		assertEquals(4, light.getSamples().length);
	}
}
