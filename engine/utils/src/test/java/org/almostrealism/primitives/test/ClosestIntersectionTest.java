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

import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.Vector;
import org.almostrealism.geometry.ClosestIntersection;
import org.almostrealism.geometry.ContinuousField;
import org.almostrealism.geometry.Intersectable;
import org.almostrealism.geometry.Ray;
import org.almostrealism.primitives.Sphere;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Tests the graph-based selection of {@link ClosestIntersection}: the nearest non-negative
 * distance wins regardless of operand order, hits behind the ray origin are ignored, and a
 * miss (including an empty operand list) reports a distance of exactly -1.
 */
public class ClosestIntersectionTest extends TestSuiteBase {
	/** Single precision tolerance for distances and coordinates. */
	private static final double TOLERANCE = 1e-5;

	/**
	 * Builds a ray producer from an origin and direction.
	 *
	 * @param ox origin x
	 * @param oy origin y
	 * @param oz origin z
	 * @param dx direction x
	 * @param dy direction y
	 * @param dz direction z
	 * @return the ray producer
	 */
	private Producer<Ray> rayAt(double ox, double oy, double oz, double dx, double dy, double dz) {
		return (Producer) ray(ox, oy, oz, dx, dy, dz);
	}

	/**
	 * Collects the given spheres into the operand list of a {@link ClosestIntersection}.
	 *
	 * @param spheres the operands, in order
	 * @return the operand list
	 */
	private static List<Intersectable> operands(Sphere... spheres) {
		List<Intersectable> l = new ArrayList<>();
		for (Sphere s : spheres) l.add(s);
		return l;
	}

	/**
	 * Evaluates the distance reported by a {@link ClosestIntersection}.
	 *
	 * @param c the intersection
	 * @return the distance
	 */
	private static double distance(ClosestIntersection c) {
		return c.getDistance().get().evaluate().toDouble(0);
	}

	/** The nearer sphere is selected whether it is listed first or last. */
	@Test(timeout = 30000)
	public void nearerOperandWinsInEitherOrder() {
		Sphere far = new Sphere(new Vector(0.0, 0.0, -5.0), 1.0);
		Sphere near = new Sphere(new Vector(0.0, 0.0, 3.0), 1.0);

		ClosestIntersection farFirst =
				new ClosestIntersection(rayAt(0.0, 0.0, 10.0, 0.0, 0.0, -1.0), operands(far, near));
		ClosestIntersection nearFirst =
				new ClosestIntersection(rayAt(0.0, 0.0, 10.0, 0.0, 0.0, -1.0), operands(near, far));

		for (ClosestIntersection c : List.of(farFirst, nearFirst)) {
			assertEquals(6.0, distance(c), TOLERANCE);
			Vector hit = new Vector(c.get(0).get().evaluate(), 0);
			assertEquals(4.0, hit.getZ(), TOLERANCE);
		}
	}

	/** A sphere entirely behind the ray origin is ignored in favour of one in front. */
	@Test(timeout = 30000)
	public void operandBehindOriginIsIgnored() {
		Sphere behind = new Sphere(new Vector(0.0, 0.0, 20.0), 1.0);
		Sphere ahead = new Sphere(new Vector(0.0, 0.0, 0.0), 1.0);

		ClosestIntersection c =
				new ClosestIntersection(rayAt(0.0, 0.0, 10.0, 0.0, 0.0, -1.0), operands(behind, ahead));
		assertEquals(9.0, distance(c), TOLERANCE);

		Vector n = new Vector(c.getNormalAt(c.get(0)).get().evaluate(), 0);
		assertEquals(1.0, n.getZ() / n.length(), TOLERANCE);
	}

	/** A ray that misses every operand reports a distance of exactly -1. */
	@Test(timeout = 30000)
	public void missReportsMinusOne() {
		ClosestIntersection c = new ClosestIntersection(rayAt(10.0, 10.0, 10.0, 0.0, 0.0, -1.0),
				operands(new Sphere(), new Sphere(new Vector(0.0, 0.0, -5.0), 1.0)));
		assertEquals(-1.0, distance(c), 0.0);
	}

	/** An empty operand list reports a distance of exactly -1. */
	@Test(timeout = 30000)
	public void emptyOperandsReportMinusOne() {
		ClosestIntersection c =
				new ClosestIntersection(rayAt(0.0, 0.0, 10.0, 0.0, 0.0, -1.0), new ArrayList<>());
		assertEquals(-1.0, distance(c), 0.0);
		assertEquals(1, c.size());
	}

	/**
	 * The normal of a {@link ClosestIntersection} is the closest operand's own
	 * {@link org.almostrealism.geometry.ContinuousField#getNormalAt}, so shaders read the same
	 * quantity from it as from a single surface's intersection, even at an off-centre hit where
	 * the surface normal differs from the ray direction.
	 */
	@Test(timeout = 30000)
	public void normalIsClosestOperandsNormal() {
		Sphere near = new Sphere(new Vector(0.0, 0.0, 0.0), 1.0);
		Sphere far = new Sphere(new Vector(0.0, 0.0, -5.0), 1.0);

		ClosestIntersection c =
				new ClosestIntersection(rayAt(0.6, 0.0, 10.0, 0.0, 0.0, -1.0), operands(far, near));
		Vector actual = new Vector(c.getNormalAt(c.get(0)).get().evaluate(), 0);

		Producer<Ray> r = rayAt(0.6, 0.0, 10.0, 0.0, 0.0, -1.0);
		ContinuousField single = near.intersectAt(r);
		Vector expected = new Vector(single.getNormalAt(single.get(0)).get().evaluate(), 0);

		assertTrue(expected.length() > 0.5);
		assertEquals(expected.getX(), actual.getX(), TOLERANCE);
		assertEquals(expected.getY(), actual.getY(), TOLERANCE);
		assertEquals(expected.getZ(), actual.getZ(), TOLERANCE);
	}
}
