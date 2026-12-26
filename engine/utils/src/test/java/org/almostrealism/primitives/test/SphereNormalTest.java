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
import org.almostrealism.geometry.TransformMatrix;
import org.almostrealism.primitives.Sphere;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

/**
 * Tests {@link Sphere#getNormalAt} against the ellipsoid gradient and against the
 * inverse-transpose rule applied by hand to the local-space surface point.
 */
public class SphereNormalTest extends TestSuiteBase {
	/** Single precision tolerance for comparing normalized directions. */
	private static final double TOLERANCE = 1e-5;

	/**
	 * Evaluates the sphere normal at a world point and normalizes it.
	 *
	 * @param s  the sphere
	 * @param p  the world-space surface point
	 * @return the unit normal
	 */
	private Vector normalAt(Sphere s, Vector p) {
		Vector n = new Vector(s.getNormalAt(vector(p.getX(), p.getY(), p.getZ())).get().evaluate(), 0);
		double len = Math.sqrt(n.getX() * n.getX() + n.getY() * n.getY() + n.getZ() * n.getZ());
		return new Vector(n.getX() / len, n.getY() / len, n.getZ() / len);
	}

	/**
	 * Applies the transpose of the upper 3x3 block of the inverse of the sphere transform
	 * to a local-space vector, using only the raw matrix entries, and normalizes the result.
	 *
	 * @param s  the sphere
	 * @param l  the local-space surface point
	 * @return the unit normal given by the inverse-transpose rule
	 */
	private Vector inverseTranspose(Sphere s, Vector l) {
		TransformMatrix m = s.getTransform(true);
		double[] inv = m.getInverse().toArray();
		double[] in = { l.getX(), l.getY(), l.getZ() };
		double[] out = new double[3];

		for (int r = 0; r < 3; r++) {
			for (int c = 0; c < 3; c++) {
				out[r] += inv[c * 4 + r] * in[c];
			}
		}

		double len = Math.sqrt(out[0] * out[0] + out[1] * out[1] + out[2] * out[2]);
		return new Vector(out[0] / len, out[1] / len, out[2] / len);
	}

	/** Asserts that two unit vectors agree componentwise. */
	private void assertDirection(Vector expected, Vector actual) {
		assertEquals(expected.getX(), actual.getX(), TOLERANCE);
		assertEquals(expected.getY(), actual.getY(), TOLERANCE);
		assertEquals(expected.getZ(), actual.getZ(), TOLERANCE);
	}

	/** A non-uniformly scaled sphere has the ellipsoid gradient as its normal. */
	@Test(timeout = 30000)
	public void ellipsoidNormalIsGradient() {
		Sphere s = new Sphere(new Vector(1.0, -2.0, 3.0), 1.0);
		s.setScaleCoefficients(2.0, 1.0, 0.5);
		s.calculateTransform();

		Vector l = new Vector(0.6, 0.64, 0.48);
		Vector p = new Vector(1.0 + 2.0 * l.getX(), -2.0 + l.getY(), 3.0 + 0.5 * l.getZ());

		double gx = l.getX() / 2.0, gy = l.getY(), gz = l.getZ() / 0.5;
		double len = Math.sqrt(gx * gx + gy * gy + gz * gz);

		assertDirection(new Vector(gx / len, gy / len, gz / len), normalAt(s, p));
	}

	/** The normal matches the inverse-transpose rule applied to the local point. */
	@Test(timeout = 30000)
	public void normalMatchesInverseTranspose() {
		Sphere s = new Sphere(new Vector(0.5, 1.0, -1.0), 1.5);
		s.setScaleCoefficients(1.0, 3.0, 2.0);
		s.setRotationCoefficients(0.4, -0.7, 1.1);
		s.calculateTransform();

		Vector l = new Vector(0.0, 0.8, 0.6);
		Vector p = s.getTransform(true).transformAsLocation(l);

		assertDirection(inverseTranspose(s, l), normalAt(s, p));
	}

	/** A uniformly scaled and translated sphere has the radial normal. */
	@Test(timeout = 30000)
	public void uniformSphereNormalIsRadial() {
		Sphere s = new Sphere(new Vector(2.0, 0.0, 0.0), 2.0);
		s.calculateTransform();
		assertDirection(new Vector(1.0, 0.0, 0.0), normalAt(s, new Vector(4.0, 0.0, 0.0)));
	}
}
