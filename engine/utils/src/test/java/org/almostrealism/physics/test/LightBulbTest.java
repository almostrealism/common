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

package org.almostrealism.physics.test;

import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.Vector;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.geometry.GeometryFeatures;
import org.almostrealism.light.LightBulb;
import org.almostrealism.light.PlanarLight;
import org.almostrealism.physics.Clock;
import org.almostrealism.physics.Volume;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

/**
 * Tests {@link LightBulb}: the directions it emits and the volume queries of a source that has no
 * surface, along with the {@link GeometryFeatures#sphericalDirection(Producer) mapping} from
 * uniform values to directions that it draws from.
 *
 * <p>The tolerance is {@code 1e-5}: the expected values are a few single-precision operations on
 * quantities of order one.</p>
 */
public class LightBulbTest extends TestSuiteBase {
	/** The tolerance for comparing directions; see the class documentation. */
	private static final double TOLERANCE = 1e-5;

	/**
	 * The mapping from uniform pairs {@code (u, v)} to directions has height {@code 1 - 2u} and
	 * azimuth {@code 2 pi v}: {@code (0.5, 0)} is along x, {@code (0.5, 0.25)} along y,
	 * {@code (0, 0.7)} the pole, and {@code (0.2, 0.5)} is {@code (-0.8, 0, 0.6)}.
	 */
	@Test(timeout = 60000)
	public void uniformPairsMapToDirections() {
		PackedCollection uniform = pack(0.5, 0.0, 0.5, 0.25, 0.0, 0.7, 0.2, 0.5).reshape(shape(4, 2));
		double[] expected = {1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0, -0.8, 0.0, 0.6};

		PackedCollection directions = sphericalDirection(cp(uniform)).evaluate();
		assertEquals(4, directions.getShape().length(0));
		assertEquals(3, directions.getShape().length(1));

		for (int i = 0; i < expected.length; i++) {
			assertEquals(expected[i], directions.toDouble(i), TOLERANCE);
		}
	}

	/** Emitted directions and normals are unit vectors, and two emissions differ. */
	@Test(timeout = 60000)
	public void emitsUnitDirections() {
		LightBulb bulb = new LightBulb();
		Vector first = new Vector(bulb.emit().evaluate(), 0);
		Vector second = new Vector(bulb.emit().evaluate(), 0);
		Vector normal = new Vector(bulb.getNormalAt(vector(1.0, 2.0, 3.0)).evaluate(), 0);

		assertEquals(1.0, first.length(), TOLERANCE);
		assertEquals(1.0, second.length(), TOLERANCE);
		assertEquals(1.0, normal.length(), TOLERANCE);
		assertTrue(first.subtract(second).length() > 0.0);
	}

	/**
	 * A planar light emits along its normal, or, with light propagation over a hemisphere, along
	 * unit directions on the side of its normal that differ between emissions.
	 */
	@Test(timeout = 60000)
	public void planarLightEmitsOnTheSideOfItsNormal() {
		Vector normal = new Vector(0.0, 0.6, -0.8);
		PlanarLight light = new PlanarLight();
		light.setSurfaceNormal(normal);
		assertEquals(0.0, new Vector(light.emit().evaluate(), 0).subtract(normal).length(), TOLERANCE);

		light.setLightPropagation(true);
		Vector previous = normal;

		for (int i = 0; i < 20; i++) {
			Vector direction = new Vector(light.emit().evaluate(), 0);
			assertEquals(1.0, direction.length(), TOLERANCE);
			assertTrue(direction.dotProduct(normal) >= -TOLERANCE);
			assertTrue(direction.subtract(previous).length() > 0.0);
			previous = direction;
		}
	}

	/** Each emission moves the next one later by the time between photons. */
	@Test(timeout = 60000)
	public void emissionAdvancesNextEmit() {
		LightBulb bulb = new LightBulb();
		bulb.setClock(new Clock());
		bulb.setPower(0.5);

		double interval = bulb.getNextEmit();
		assertTrue(interval > 0.0);
		bulb.emit();
		assertEquals(2.0 * interval, bulb.getNextEmit(), 1e-9);
	}

	/** A bulb contains no point, no line meets it, and its surface coordinates are all zero. */
	@Test(timeout = 60000)
	public void bulbHasNoSurface() {
		LightBulb bulb = new LightBulb();
		assertFalse(bulb.inside(vector(0.0, 0.0, 0.0)));
		assertEquals(Volume.MISS,
				bulb.intersect(new Vector(0.0, 0.0, 5.0), new Vector(0.0, 0.0, -1.0)), 0.0);

		double[] xyz = bulb.spatialCoordinates(pair(0.3, 0.6)).evaluate().toArray();
		double[] uv = bulb.getSurfaceCoords(vector(1.0, 2.0, 3.0));
		assertEquals(3, xyz.length);
		assertEquals(2, uv.length);
		for (double x : xyz) assertEquals(0.0, x, 0.0);
		for (double u : uv) assertEquals(0.0, u, 0.0);
	}

	/**
	 * A planar light emits from points of its rectangle that differ between emissions, and its
	 * surface coordinates are the inverse of its spatial coordinates.
	 */
	@Test(timeout = 60000)
	public void planarLightEmitsFromItsSurface() {
		PlanarLight light = new PlanarLight();
		light.setSurfaceNormal(new Vector(0.0, 0.0, 1.0));
		light.setOrientation(new Vector(0.0, 1.0, 0.0));
		light.setWidth(4.0);
		light.setHeight(2.0);

		PackedCollection normal = light.getNormalAt(vector(1.0, 0.5, 0.0)).evaluate();
		assertEquals(0.0, normal.toDouble(0), 0.0);
		assertEquals(0.0, normal.toDouble(1), 0.0);
		assertEquals(1.0, normal.toDouble(2), 0.0);

		Vector previous = null;

		for (int i = 0; i < 10; i++) {
			Vector position =new Vector(light.getEmitPosition().evaluate(), 0);
			assertTrue(Math.abs(position.getX()) <= 2.0 + TOLERANCE);
			assertTrue(Math.abs(position.getY()) <= 1.0 + TOLERANCE);
			assertEquals(0.0, position.getZ(), TOLERANCE);
			if (previous != null) assertTrue(position.subtract(previous).length() > 0.0);
			previous = position;
		}

		PackedCollection point = light.spatialCoordinates(pair(0.75, 0.25)).evaluate();
		assertEquals(1.0, point.toDouble(0), TOLERANCE);
		assertEquals(0.5, point.toDouble(1), TOLERANCE);

		PackedCollection uv = light.surfaceCoordinates(light.spatialCoordinates(pair(0.3, 0.6))).evaluate();
		assertEquals(0.3, uv.toDouble(0), TOLERANCE);
		assertEquals(0.6, uv.toDouble(1), TOLERANCE);
	}
}
