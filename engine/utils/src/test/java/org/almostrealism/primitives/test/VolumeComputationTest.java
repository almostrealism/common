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

import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.physics.Volume;
import org.almostrealism.primitives.BoxVolume;
import org.almostrealism.primitives.Plane;
import org.almostrealism.primitives.SphericalVolume;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

/**
 * Tests the computation forms of {@link Volume}: that each is a graph which composes with the
 * computation that uses it, and that an intersection carries its hit flag rather than a sentinel
 * distance.
 *
 * <p>The tolerance is {@code 1e-5}: every expected value is a few single-precision operations on
 * quantities no larger than ten, whose rounding error is a few multiples of {@code 1e-6} at
 * most.</p>
 */
public class VolumeComputationTest extends TestSuiteBase {
	/** The tolerance for comparing computed coordinates; see the class documentation. */
	private static final double TOLERANCE = 1e-5;

	/**
	 * The point where a line meets a ball is computed in the same graph as the intersection: from
	 * {@code (0, 0, 5)} along {@code (0, 0, -1)} a ball of radius 2 is met at distance 3, at
	 * {@code (0, 0, 2)}.
	 */
	@Test(timeout = 60000)
	public void sphereHitPointComposes() {
		SphericalVolume ball = new SphericalVolume(2.0);
		CollectionProducer p = vector(0.0, 0.0, 5.0);
		CollectionProducer d = vector(0.0, 0.0, -1.0);

		CollectionProducer intersection = ball.intersection(p, d);
		PackedCollection hit = p.add(d.multiply(c(intersection, 0))).evaluate();

		assertEquals(0.0, hit.toDouble(0), TOLERANCE);
		assertEquals(0.0, hit.toDouble(1), TOLERANCE);
		assertEquals(2.0, hit.toDouble(2), TOLERANCE);
		assertEquals(1.0, intersection.evaluate().toDouble(1), 0.0);
	}

	/**
	 * A miss is reported by its flag, with a distance of zero, so no sentinel distance is
	 * computed on the device: a line beside a ball and a line parallel to a slab both miss.
	 */
	@Test(timeout = 60000)
	public void missIsFlagged() {
		PackedCollection beside = new SphericalVolume(2.0)
				.intersection(vector(0.0, 5.0, 5.0), vector(0.0, 0.0, -1.0)).evaluate();
		assertEquals(0.0, beside.toDouble(0), 0.0);
		assertEquals(0.0, beside.toDouble(1), 0.0);

		Plane slab = new Plane();
		slab.setWidth(4.0);
		slab.setHeight(2.0);
		slab.setThickness(0.1);
		slab.setOrientation(vector(0.0, 1.0, 0.0));
		slab.setSurfaceNormal(vector(0.0, 0.0, 1.0));

		PackedCollection parallel = slab.intersection(vector(0.0, 0.0, 5.0), vector(1.0, 0.0, 0.0)).evaluate();
		assertEquals(0.0, parallel.toDouble(0), 0.0);
		assertEquals(0.0, parallel.toDouble(1), 0.0);
	}

	/**
	 * The nearest intersection of a miss and a hit is the hit at any distance, including one so
	 * large that adding one to it gives the same number in single and in double precision, and
	 * the nearest of two misses is a miss.
	 */
	@Test(timeout = 60000)
	public void nearestPrefersDistantHitToMiss() {
		Plane faces = new Plane();
		double distance = 1e17;

		PackedCollection nearest = faces.nearest(
				faces.intersectionAt(c(0.0), c(0.0)),
				faces.intersectionAt(c(distance), c(1.0))).evaluate();
		assertEquals(1.0, nearest.toDouble(1), 0.0);
		assertEquals(1.0, nearest.toDouble(0) / distance, 1e-6);

		PackedCollection none = faces.nearest(
				faces.intersectionAt(c(0.0), c(0.0)),
				faces.intersectionAt(c(distance), c(0.0))).evaluate();
		assertEquals(0.0, none.toDouble(1), 0.0);
	}

	/**
	 * Containment composes with a computed point: a box 4 wide, 2 high and 6 deep contains the
	 * centre of its top wall, reached here by moving from the centre of the box along its normal,
	 * and does not contain the centre of the box.
	 */
	@Test(timeout = 60000)
	public void boxContainmentComposes() {
		BoxVolume box = new BoxVolume();
		box.setWidth(4.0);
		box.setHeight(2.0);
		box.setDepth(6.0);
		box.setWallThickness(0.1);
		box.setSurfaceNormal(new double[] {0.0, -1.0, 0.0});
		box.setOrientation(new double[] {0.0, 0.0, 1.0});

		CollectionProducer centre = vector(0.0, 0.0, 0.0);
		CollectionProducer top = centre.add(vector(0.0, 1.0, 0.0));

		assertEquals(1.0, box.containment(top).evaluate().toDouble(0), 0.0);
		assertEquals(0.0, box.containment(centre).evaluate().toDouble(0), 0.0);
	}

	/**
	 * The surface coordinates of a slab are a computation of the point: the corner
	 * {@code (2, 1, 0)} of a slab 4 wide and 2 high, with up {@code (0, 1, 0)} and normal
	 * {@code (0, 0, 1)} so that across is {@code (1, 0, 0)}, has coordinates {@code (1, 0)}, and
	 * those map back to the corner.
	 */
	@Test(timeout = 60000)
	public void slabCoordinatesRoundTripInOneGraph() {
		Plane slab = new Plane();
		slab.setWidth(4.0);
		slab.setHeight(2.0);
		slab.setOrientation(vector(0.0, 1.0, 0.0));
		slab.setSurfaceNormal(vector(0.0, 0.0, 1.0));

		PackedCollection corner = slab.spatialCoordinates(slab.surfaceCoordinates(vector(2.0, 1.0, 0.0)))
				.evaluate();
		assertEquals(2.0, corner.toDouble(0), TOLERANCE);
		assertEquals(1.0, corner.toDouble(1), TOLERANCE);
		assertEquals(0.0, corner.toDouble(2), TOLERANCE);
	}

	/**
	 * The slab of a plane is bounded only along the normal, while its containment is also bounded
	 * along the surface: for a plane 4 wide, 2 high and 0.1 thick, a point 10 along the across
	 * axis is in the slab but not contained, a point 0.05 along the normal is in both, and
	 * a point beyond the thickness is in neither.
	 */
	@Test(timeout = 60000)
	public void slabIgnoresExtentAlongTheSurface() {
		Plane plane = new Plane();
		plane.setWidth(4.0);
		plane.setHeight(2.0);
		plane.setThickness(0.1);
		plane.setOrientation(vector(0.0, 1.0, 0.0));
		plane.setSurfaceNormal(vector(0.0, 0.0, 1.0));

		CollectionProducer far = vector(10.0, 0.0, 0.0);
		assertEquals(1.0, plane.slab(far).evaluate().toDouble(0), 0.0);
		assertEquals(0.0, plane.containment(far).evaluate().toDouble(0), 0.0);

		CollectionProducer edge = vector(0.0, 0.0, 0.05);
		assertEquals(1.0, plane.slab(edge).evaluate().toDouble(0), 0.0);
		assertEquals(1.0, plane.containment(edge).evaluate().toDouble(0), 0.0);

		CollectionProducer beyond = vector(0.0, 0.0, 0.5);
		assertEquals(0.0, plane.slab(beyond).evaluate().toDouble(0), 0.0);
		assertEquals(0.0, plane.containment(beyond).evaluate().toDouble(0), 0.0);
	}

	/**
	 * A line with no direction misses a ball with a distance of zero, although the distance along
	 * it is not a number.
	 */
	@Test(timeout = 60000)
	public void undefinedDistanceIsAPlainMiss() {
		PackedCollection result = new SphericalVolume(2.0)
				.intersection(vector(0.0, 0.0, 5.0), vector(0.0, 0.0, 0.0)).evaluate();
		assertEquals(0.0, result.toDouble(0), 0.0);
		assertEquals(0.0, result.toDouble(1), 0.0);
	}

	/**
	 * The surface coordinates of many points map to one point each: the corners {@code (0, 0)} and
	 * {@code (1, 1)} and the centre of a slab 4 wide and 2 high.
	 */
	@Test(timeout = 60000)
	public void slabCoordinatesOfManyPoints() {
		Plane slab = new Plane();
		slab.setWidth(4.0);
		slab.setHeight(2.0);
		slab.setOrientation(vector(0.0, 1.0, 0.0));
		slab.setSurfaceNormal(vector(0.0, 0.0, 1.0));

		PackedCollection uv = pack(0.0, 0.0, 1.0, 1.0, 0.5, 0.5).reshape(shape(3, 2));
		double[] expected = {-2.0, 1.0, 0.0, 2.0, -1.0, 0.0, 0.0, 0.0, 0.0};
		PackedCollection points = slab.spatialCoordinates(cp(uv)).evaluate();
		assertEquals(3, points.getShape().length(0));

		for (int i = 0; i < expected.length; i++) {
			assertEquals(expected[i], points.toDouble(i), TOLERANCE);
		}
	}
}
