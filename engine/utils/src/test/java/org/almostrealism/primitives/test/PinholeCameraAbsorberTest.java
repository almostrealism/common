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

import io.almostrealism.compute.Process;
import io.almostrealism.relation.Evaluable;
import org.almostrealism.algebra.Pair;
import org.almostrealism.algebra.Vector;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.color.RGB;
import org.almostrealism.primitives.AbsorptionPlane;
import org.almostrealism.primitives.Pinhole;
import org.almostrealism.primitives.PinholeCameraAbsorber;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Tests {@link PinholeCameraAbsorber}: how it assembles a pinhole aperture and an absorption-plane
 * film, the pose and dimensions it exposes, and that it absorbs, intersects and maps coordinates by
 * deferring to those two components.
 */
public class PinholeCameraAbsorberTest extends TestSuiteBase {
	/** The tolerance for comparing positions, distances, and coordinates. */
	private static final double TOLERANCE = 1e-6;

	/** The focal length used to offset the film plane behind the aperture. */
	private static final double FOCAL_LENGTH = 5.0;

	/**
	 * Returns a pinhole oriented so that its surface normal is {@code (0, 0, 1)}, its up axis is
	 * {@code (0, 1, 0)}, and its hole has the given radius.
	 *
	 * @param radius the hole radius
	 * @return the pinhole
	 */
	private Pinhole pinhole(double radius) {
		Pinhole pinhole = new Pinhole();
		pinhole.setSurfaceNormal(vector(0.0, 0.0, 1.0));
		pinhole.setOrientation(vector(0.0, 1.0, 0.0));
		pinhole.setRadius(radius);
		return pinhole;
	}

	/**
	 * Returns a four-by-four absorption plane with unit pixels, oriented to match {@link #pinhole},
	 * with the AWT display suppressed.
	 *
	 * @return the film plane
	 */
	private AbsorptionPlane film() {
		AbsorptionPlane plane = new AbsorptionPlane();
		plane.disableDisplay();
		plane.setSurfaceNormal(vector(0.0, 0.0, 1.0));
		plane.setOrientation(vector(0.0, 1.0, 0.0));
		plane.setPixelSize(1.0);
		plane.setWidth(4.0);
		plane.setHeight(4.0);
		return plane;
	}

	/**
	 * Returns a camera assembled from a fresh pinhole and film with the shared focal length.
	 *
	 * @return the camera
	 */
	private PinholeCameraAbsorber camera() {
		return new PinholeCameraAbsorber(pinhole(1.0), film(), FOCAL_LENGTH);
	}

	/** Assembly offsets the film one focal length behind the aperture along the inverse normal. */
	@Test(timeout = 30000)
	public void assemblyOffsetsFilmBehindAperture() {
		PinholeCameraAbsorber cam = camera();

		double[] planePos = cam.getPlanePosition();
		assertEquals(0.0, planePos[0], TOLERANCE);
		assertEquals(0.0, planePos[1], TOLERANCE);
		assertEquals(-FOCAL_LENGTH, planePos[2], TOLERANCE);

		assertTrue(cam.getPinhole() != null);
		assertTrue(cam.getAbsorptionPlane() != null);
	}

	/** The pose and dimension accessors read through to the film plane and aperture. */
	@Test(timeout = 30000)
	public void poseAndDimensionsAreExposed() {
		PinholeCameraAbsorber cam = camera();

		cam.setLocation(new Vector(1.0, 2.0, 3.0));
		assertEquals(2.0, cam.getLocation().getY(), TOLERANCE);

		cam.setWidth(8);
		cam.setHeight(6);
		assertEquals(8, cam.getWidth());
		assertEquals(6, cam.getHeight());

		cam.setPixelSize(2.0);
		assertEquals(2.0, cam.getPixelSize(), TOLERANCE);

		assertEquals(1.0, cam.getViewingDirection().getZ(), TOLERANCE);
		assertEquals(1.0, cam.getUpDirection().getY(), TOLERANCE);

		// The f-number is the focal length over the aperture diameter (twice the hole radius).
		cam.setFocalLength(4.0);
		assertEquals(2.0, cam.getFNumber(), TOLERANCE);

		cam.setPlanePosition(new double[] { 0.0, 0.0, -9.0 });
		assertEquals(-9.0, cam.getPlanePosition()[2], TOLERANCE);
	}

	/** A point inside the slab is inside the camera; a distant point is not. */
	@Test(timeout = 30000)
	public void insideFollowsComponents() {
		PinholeCameraAbsorber cam = camera();
		assertTrue(cam.inside(vector(0.5, 0.0, 0.0)));
		assertFalse(cam.inside(vector(0.0, 0.0, 100.0)));
	}

	/** The intersection distance is the nearest hit of the aperture or film plane. */
	@Test(timeout = 30000)
	public void intersectIsNearestComponent() {
		PinholeCameraAbsorber cam = camera();
		double d = cam.intersect(new Vector(0.0, 0.0, 5.0), new Vector(0.0, 0.0, -1.0));
		assertEquals(4.5, d, TOLERANCE);
	}

	/** A photon outside the hole but within the aperture slab is absorbed at the pinhole. */
	@Test(timeout = 30000)
	public void absorbUsesPinholeFirst() {
		PinholeCameraAbsorber cam = camera();
		assertTrue(cam.absorb(new Vector(2.0, 0.0, 0.0), new Vector(0.0, 0.0, 1.0), 1.0));
	}

	/**
	 * Surface coordinates are those of the four-by-four film: the point {@code (1, 0.5, 0)} is a
	 * quarter of the width to the right of the centre and an eighth of the height above it.
	 */
	@Test(timeout = 30000)
	public void surfaceCoordsDelegateToFilm() {
		double[] uv = camera().getSurfaceCoords(vector(1.0, 0.5, 0.0));
		assertEquals(0.75, uv[0], TOLERANCE);
		assertEquals(0.375, uv[1], TOLERANCE);
	}

	/**
	 * A ray leaves the film, one focal length behind the camera, towards the centre of the
	 * aperture. At {@code (3, 1)} of a {@code (4, 4)} screen the film point is {@code (1, 1, -5)}
	 * from the aperture, so the ray starts there plus the camera location and its direction is
	 * {@code (-1, -1, 5) / sqrt(27)}. The position is an argument of the graph, so one compiled
	 * ray serves every position: the middle of the screen gives the axis of the camera.
	 */
	@Test(timeout = 60000)
	public void rayLeavesFilmThroughAperture() {
		PinholeCameraAbsorber cam = camera();
		cam.setLocation(new Vector(10.0, 20.0, 30.0));

		Evaluable<? extends PackedCollection> ray =
				Process.optimized(cam.rayAt(v(shape(2), 0), pair(4.0, 4.0))).get();
		assertRay(new double[] { 11.0, 21.0, 25.0, -1.0, -1.0, 5.0 }, ray.evaluate(new Pair(3.0, 1.0)));
		assertRay(new double[] { 10.0, 20.0, 25.0, 0.0, 0.0, 5.0 }, ray.evaluate(new Pair(2.0, 2.0)));
	}

	/** With a colour receiver the ray is the same, and each evaluation sets the colour. */
	@Test(timeout = 60000)
	public void rayUpdatesColorReceiver() {
		List<double[]> received = new ArrayList<>();
		PinholeCameraAbsorber cam = camera();
		cam.setLocation(new Vector(10.0, 20.0, 30.0));
		cam.setColorable((r, g, b) -> received.add(new double[] { r, g, b }));

		assertRay(new double[] { 11.0, 21.0, 25.0, -1.0, -1.0, 5.0 },
				cam.rayAt(pair(3.0, 1.0), pair(4.0, 4.0)).evaluate());
		assertEquals(1, received.size());
		for (double channel : received.get(0)) assertEquals(0.0, channel, 0.0);
	}

	/**
	 * Once a photon is recorded on the film the receiver gets its colour, a sixth of it at the
	 * pixel itself and half as much two pixels away. The photon at {@code (-0.5, -0.5)} falls on
	 * pixel {@code (2, 1)}; the rest of the film, which has no display, holds no colour at all.
	 */
	@Test(timeout = 60000)
	public void rayColorIsWeightedByDistanceToRecordedPixels() {
		List<double[]> received = new ArrayList<>();
		PinholeCameraAbsorber cam = camera();
		cam.setLocation(new Vector(0.0, 0.0, 0.0));
		cam.setColorable((r, g, b) -> received.add(new double[] { r, g, b }));

		AbsorptionPlane film = cam.getAbsorptionPlane();
		assertTrue(film.absorb(new Vector(-0.5, -0.5, 0.0), new Vector(0.0, 0.0, 1.0), 2.5));
		RGB recorded = film.getImage()[2][1];
		assertTrue(recorded.length() > 0.0);

		cam.rayAt(pair(2.0, 1.0), pair(4.0, 4.0)).evaluate();
		cam.rayAt(pair(2.0, 3.0), pair(4.0, 4.0)).evaluate();

		assertEquals(2, received.size());
		double[] expected = { recorded.getRed(), recorded.getGreen(), recorded.getBlue() };
		for (int i = 0; i < 3; i++) {
			assertEquals(expected[i] / 6.0, received.get(0)[i], TOLERANCE);
			assertEquals(expected[i] / 12.0, received.get(1)[i], TOLERANCE);
		}
	}

	/**
	 * Asserts the origin of a ray and that its direction is the unit vector along the given one.
	 *
	 * @param expected the origin followed by a vector along the direction
	 * @param ray      the ray
	 */
	private void assertRay(double[] expected, PackedCollection ray) {
		double length = Math.sqrt(expected[3] * expected[3] + expected[4] * expected[4]
				+ expected[5] * expected[5]);

		for (int i = 0; i < 3; i++) {
			assertEquals(expected[i], ray.toDouble(i), 1e-5);
			assertEquals(expected[3 + i] / length, ray.toDouble(3 + i), TOLERANCE);
		}
	}

	/** Coordinate mapping is delegated to the film plane. */
	@Test(timeout = 30000)
	public void spatialCoordsDelegateToFilm() {
		PinholeCameraAbsorber cam = camera();
		double[] xyz = cam.spatialCoordinates(pair(1.0, 0.0)).evaluate().toArray();
		assertEquals(2.0, xyz[0], TOLERANCE);
		assertEquals(2.0, xyz[1], TOLERANCE);
		assertEquals(0.0, xyz[2], TOLERANCE);
	}
}
