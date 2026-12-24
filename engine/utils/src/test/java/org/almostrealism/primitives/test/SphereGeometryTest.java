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
import org.almostrealism.geometry.BoundingSolid;
import org.almostrealism.geometry.Ray;
import org.almostrealism.space.Mesh;
import org.almostrealism.primitives.Sphere;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

/**
 * Tests the host-side geometry of {@link Sphere}: its normal, index of refraction, distance
 * estimate, bounding solid, and triangulation, none of which go through the intersection kernel.
 */
public class SphereGeometryTest extends TestSuiteBase {
	/** The tolerance for comparing coordinates and distances. */
	private static final double TOLERANCE = 1e-6;

	/** The outward normal points from the centre of the sphere to the queried point. */
	@Test(timeout = 30000)
	public void normalPointsOutward() {
		Sphere s = new Sphere(new Vector(0.0, 0.0, 0.0), 1.0);
		Vector n = new Vector(s.getNormalAt(vector(2.0, 0.0, 0.0)).get().evaluate(), 0);

		assertEquals(2.0, n.getX(), TOLERANCE);
		assertEquals(0.0, n.getY(), TOLERANCE);
		assertEquals(0.0, n.getZ(), TOLERANCE);
	}

	/** The index of refraction of the material applies inside the sphere and air applies outside. */
	@Test(timeout = 30000)
	public void indexOfRefractionDependsOnContainment() {
		Sphere s = new Sphere(new Vector(0.0, 0.0, 0.0), 1.0);
		s.setIndexOfRefraction(1.5);

		assertEquals(1.5, s.getIndexOfRefraction(new Vector(0.0, 0.0, 0.5)), TOLERANCE);
		assertEquals(1.0, s.getIndexOfRefraction(new Vector(0.0, 0.0, 2.0)), TOLERANCE);
	}

	/** The distance estimate is the gap between the ray origin and the surface along the centre. */
	@Test(timeout = 30000)
	public void distanceEstimateIsGapToSurface() {
		Sphere s = new Sphere(new Vector(0.0, 0.0, 0.0), 1.0);
		Ray r = new Ray(new Vector(0.0, 0.0, 5.0), new Vector(0.0, 0.0, -1.0));

		assertEquals(4.0, s.estimateDistance(cp(r)).evaluate().toDouble(), TOLERANCE);
	}

	/**
	 * For a sphere away from the origin, the distance estimate is the distance from the ray
	 * origin to the centre less the radius, whatever the ray direction.
	 */
	@Test(timeout = 30000)
	public void distanceEstimateOffCentre() {
		Sphere s = new Sphere(new Vector(1.0, -2.0, 0.5), 0.75);
		Ray r = new Ray(new Vector(2.5, 1.0, -1.5), new Vector(1.0, 0.0, 0.0));

		assertEquals(Math.sqrt(15.25) - 0.75, s.estimateDistance(cp(r)).evaluate().toDouble(), TOLERANCE);
	}

	/**
	 * The producer form of the distance estimate gives the same value as the host formula the
	 * estimate replaced (distance from the ray origin to the centre, less the radius) for rays
	 * inside, outside and on the surface of the sphere.
	 */
	@Test(timeout = 30000)
	public void distanceEstimateProducerMatchesHostFormula() {
		Sphere s = new Sphere(new Vector(1.0, -2.0, 0.5), 0.75);
		double[][] origins = {{2.5, 1.0, -1.5}, {1.2, -1.9, 0.4}, {1.75, -2.0, 0.5}, {-4.0, 3.0, 8.0}};

		for (double[] o : origins) {
			Ray r = new Ray(new Vector(o[0], o[1], o[2]), new Vector(0.0, 1.0, 0.0));
			double dx = o[0] - 1.0;
			double dy = o[1] + 2.0;
			double dz = o[2] - 0.5;
			double expected = Math.sqrt(dx * dx + dy * dy + dz * dz) - 0.75;

			assertEquals(expected, s.estimateDistance(cp(r)).evaluate().toDouble(), TOLERANCE);
			assertEquals(expected, s.surfaceDistance(cp(r.getOrigin())).evaluate().toDouble(), TOLERANCE);
		}
	}

	/**
	 * A march that advances the ray origin by each distance estimate composes into one graph,
	 * evaluated once, and reaches the same origin as evaluating the estimate one step at a time.
	 */
	@Test(timeout = 60000)
	public void marchComposesIntoOneGraph() {
		Sphere s = new Sphere(new Vector(0.5, 0.25, -6.0), 1.5);
		Vector start = new Vector(0.0, 0.0, 2.0);
		Vector direction = new Vector(0.0, 0.0, -1.0);
		int steps = 4;

		double x = start.getX();
		double y = start.getY();
		double z = start.getZ();
		for (int i = 0; i < steps; i++) {
			double d = s.estimateDistance(cp(new Ray(new Vector(x, y, z), direction))).evaluate().toDouble();
			x += direction.getX() * d;
			y += direction.getY() * d;
			z += direction.getZ() * d;
		}

		CollectionProducer origin = cp(start);
		for (int i = 0; i < steps; i++) {
			CollectionProducer d = s.estimateDistance(ray(origin, cp(direction)));
			origin = origin.add(scale(cp(direction), d));
		}

		PackedCollection marched = origin.evaluate();
		assertEquals(x, marched.toDouble(0), TOLERANCE);
		assertEquals(y, marched.toDouble(1), TOLERANCE);
		assertEquals(z, marched.toDouble(2), TOLERANCE);
	}

	/**
	 * Containment for the index of refraction is measured from the centre of a sphere away from
	 * the origin, on both sides of its surface.
	 */
	@Test(timeout = 30000)
	public void indexOfRefractionOffCentre() {
		Sphere s = new Sphere(new Vector(1.0, -2.0, 0.5), 0.75);
		s.setIndexOfRefraction(1.33);

		assertEquals(1.33, s.getIndexOfRefraction(new Vector(1.4, -1.6, 0.8)), TOLERANCE);
		assertEquals(1.0, s.getIndexOfRefraction(new Vector(1.5, -1.5, 1.0)), TOLERANCE);
	}

	/** The bounding solid is the axis-aligned cube of half-width equal to the radius about the centre. */
	@Test(timeout = 30000)
	public void boundingSolidWrapsSphere() {
		Sphere s = new Sphere(new Vector(1.0, 2.0, 3.0), 2.0);
		BoundingSolid b = s.calculateBoundingSolid();

		assertEquals(-1.0, b.minX, TOLERANCE);
		assertEquals(3.0, b.maxX, TOLERANCE);
		assertEquals(0.0, b.minY, TOLERANCE);
		assertEquals(4.0, b.maxY, TOLERANCE);
		assertEquals(1.0, b.minZ, TOLERANCE);
		assertEquals(5.0, b.maxZ, TOLERANCE);
	}

	/** Triangulating the sphere produces the eight-faced octahedral approximation with its six poles. */
	@Test(timeout = 30000)
	public void triangulateBuildsOctahedron() {
		Sphere s = new Sphere(new Vector(0.0, 0.0, 0.0), 1.0);
		Mesh m = s.triangulate();

		assertEquals(8, m.getTriangles().length);

		// The six axis poles are added as mesh points.
		assertTrue(m.getIndex(new Vector(0.0, 1.0, 0.0)) >= 0);
		assertTrue(m.getIndex(new Vector(0.0, 0.0, -1.0)) >= 0);
	}
}
