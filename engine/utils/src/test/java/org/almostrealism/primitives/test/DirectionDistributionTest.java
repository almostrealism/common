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
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.space.distribution.OverlayBRDF;
import org.almostrealism.space.distribution.ReflectiveProbabilityDistribution;
import org.almostrealism.space.distribution.RefractiveProbabilityDistribution;
import org.almostrealism.space.distribution.UniformHemisphericalDistribution;
import org.almostrealism.stats.SphericalProbabilityDistribution;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.Random;

/**
 * Tests the outgoing directions chosen by the distributions in
 * {@link org.almostrealism.space.distribution}, with the surface normal along {@code +z}.
 */
public class DirectionDistributionTest extends TestSuiteBase {
	/** The surface normal used throughout. */
	private static final Vector NORMAL = new Vector(0.0, 0.0, 1.0);

	/** The tolerance for comparing directions. */
	private static final double TOLERANCE = 1e-9;

	/**
	 * Returns one sample from the given distribution.
	 *
	 * @param d  the distribution
	 * @param in the unit vector towards the photon's origin
	 * @return the sampled direction
	 */
	private Vector sample(SphericalProbabilityDistribution d, Vector in) {
		return new Vector(d.getSample(in.toArray(), NORMAL.toArray()).get().evaluate(), 0);
	}

	/**
	 * Asserts that two directions are equal component by component.
	 *
	 * @param expected the expected direction
	 * @param actual   the actual direction
	 */
	private void assertDirection(Vector expected, Vector actual) {
		assertEquals("x", expected.getX(), actual.getX(), TOLERANCE);
		assertEquals("y", expected.getY(), actual.getY(), TOLERANCE);
		assertEquals("z", expected.getZ(), actual.getZ(), TOLERANCE);
	}

	/** A mirror sends the photon back out on the far side of the normal. */
	@Test(timeout = 30000)
	public void reflectionMirrorsAboutNormal() {
		assertDirection(new Vector(-0.6, 0.0, 0.8),
				sample(new ReflectiveProbabilityDistribution(), new Vector(0.6, 0.0, 0.8)));
	}

	/** The multiplier scales the sampled direction. */
	@Test(timeout = 30000)
	public void multiplierScalesSample() {
		ReflectiveProbabilityDistribution d = new ReflectiveProbabilityDistribution();
		d.setMultiplier(2.0);
		assertDirection(new Vector(-1.2, 0.0, 1.6), sample(d, new Vector(0.6, 0.0, 0.8)));
	}

	/**
	 * At 30 degrees into an index of 1.5, the photon continues into the surface, bent towards the
	 * normal so that the sine of its angle is a third.
	 */
	@Test(timeout = 30000)
	public void refractionObeysSnellsLaw() {
		RefractiveProbabilityDistribution d = new RefractiveProbabilityDistribution();
		d.setRefractiveIndex(1.5);

		Vector in = new Vector(0.5, 0.0, Math.sqrt(0.75));
		assertDirection(new Vector(-1.0 / 3.0, 0.0, -Math.sqrt(8.0) / 3.0), sample(d, in));
	}

	/** A photon arriving along the normal passes straight through. */
	@Test(timeout = 30000)
	public void refractionAtNormalIncidenceGoesStraightThrough() {
		RefractiveProbabilityDistribution d = new RefractiveProbabilityDistribution();
		d.setRefractiveIndex(1.5);
		assertDirection(new Vector(0.0, 0.0, -1.0), sample(d, NORMAL));
	}

	/** Beyond the critical angle of an index below one, the photon is reflected instead. */
	@Test(timeout = 30000)
	public void refractionBeyondCriticalAngleReflects() {
		RefractiveProbabilityDistribution d = new RefractiveProbabilityDistribution();
		d.setRefractiveIndex(0.5);

		Vector in = new Vector(Math.sqrt(0.75), 0.0, 0.5);
		assertDirection(new Vector(-Math.sqrt(0.75), 0.0, 0.5), sample(d, in));
	}

	/** Hemispherical samples are unit vectors on the side of the normal. */
	@Test(timeout = 30000)
	public void hemisphericalStaysOnNormalSide() {
		UniformHemisphericalDistribution d = new UniformHemisphericalDistribution();

		for (int i = 0; i < 100; i++) {
			Vector s = sample(d, new Vector(0.6, 0.0, 0.8));
			assertTrue("Sample below the surface: " + s, s.getZ() >= 0.0);
			assertEquals(1.0, s.length(), 1e-6);
		}
	}

	/** An overlay sums its children's samples and, by default, normalizes the sum. */
	@Test(timeout = 30000)
	public void overlaySumsChildren() {
		Vector in = new Vector(0.6, 0.0, 0.8);
		OverlayBRDF overlay = new OverlayBRDF(new SphericalProbabilityDistribution[] {
				new ReflectiveProbabilityDistribution(), new ReflectiveProbabilityDistribution() });

		assertDirection(new Vector(-0.6, 0.0, 0.8), sample(overlay, in));

		overlay.setNormalizeResult(false);
		assertDirection(new Vector(-1.2, 0.0, 1.6), sample(overlay, in));
	}

	/**
	 * A batch of incoming directions is reflected by one computation, each about its own normal.
	 * The tolerance is {@code 1e-6}: the reflection is a handful of single-precision operations on
	 * unit vectors, whose rounding error is a few multiples of {@code 6e-8}.
	 */
	@Test(timeout = 30000)
	public void reflectionOfBatch() {
		PackedCollection in = pack(0.6, 0.0, 0.8, 0.0, 0.0, 1.0).reshape(shape(2, 3));
		PackedCollection normals = pack(0.0, 0.0, 1.0, 1.0, 0.0, 0.0).reshape(shape(2, 3));

		PackedCollection out = new PackedCollection(shape(2, 3));
		((CollectionProducer) new ReflectiveProbabilityDistribution().getSample(cp(in), cp(normals)))
				.into(out).evaluate();

		double[] expected = { -0.6, 0.0, 0.8, 0.0, 0.0, -1.0 };
		for (int i = 0; i < expected.length; i++) {
			assertEquals(expected[i], out.toDouble(i), 1e-6);
		}
	}

	/**
	 * Hemispherical directions follow from the uniform values supplied: {@code u = 0.25} gives the
	 * height {@code z = 1 - 2u = 0.5} and {@code v = 0} the azimuth zero, so the direction is
	 * {@code (sqrt(0.75), 0, 0.5)}; {@code u = 0.75} gives {@code z = -0.5}, below the surface, so the
	 * direction is negated to {@code (-sqrt(0.75), 0, 0.5)}. The tolerance is that of
	 * {@link #reflectionOfBatch()}.
	 */
	@Test(timeout = 30000)
	public void hemisphericalFollowsSuppliedValues() {
		PackedCollection normals = pack(0.0, 0.0, 1.0, 0.0, 0.0, 1.0).reshape(shape(2, 3));
		PackedCollection uniform = pack(0.25, 0.0, 0.75, 0.0).reshape(shape(2, 2));

		PackedCollection out = hemisphericalDirection(cp(normals), cp(uniform)).evaluate();

		double[] expected = { Math.sqrt(0.75), 0.0, 0.5, -Math.sqrt(0.75), 0.0, 0.5 };
		for (int i = 0; i < expected.length; i++) {
			assertEquals(expected[i], out.toDouble(i), 1e-6);
		}
	}

	/**
	 * Hemispherical samples drawn from equally seeded sources are identical, and a batch of them
	 * covers the hemisphere uniformly: the mean height of a uniform hemisphere is {@code 1/2}, and
	 * the standard error of the mean of 2000 heights (standard deviation {@code 1/sqrt(12)}) is
	 * about {@code 0.0065}, so {@code 0.04} is six standard errors.
	 */
	@Test(timeout = 60000)
	public void hemisphericalIsReproducibleFromSeed() {
		int count = 2000;
		CollectionProducer normals = repeat(count, vector(0.0, 0.0, 1.0)).reshape(count, 3);

		PackedCollection first = ((CollectionProducer) new UniformHemisphericalDistribution(new Random(42))
				.getSample(normals, normals)).evaluate();
		PackedCollection second = ((CollectionProducer) new UniformHemisphericalDistribution(new Random(42))
				.getSample(normals, normals)).evaluate();

		double total = 0.0;
		for (int k = 0; k < count; k++) {
			double x = first.toDouble(3 * k);
			double y = first.toDouble(3 * k + 1);
			double z = first.toDouble(3 * k + 2);

			assertTrue("Sample below the surface", z >= 0.0);
			assertEquals(1.0, Math.sqrt(x * x + y * y + z * z), 1e-5);
			for (int i = 0; i < 3; i++) {
				assertEquals(first.toDouble(3 * k + i), second.toDouble(3 * k + i), 0.0);
			}

			total += z;
		}

		assertEquals(0.5, total / count, 0.04);
	}
}
