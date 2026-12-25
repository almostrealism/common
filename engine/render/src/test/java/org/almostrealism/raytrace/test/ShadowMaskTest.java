/*
 * Copyright 2025 Michael Murray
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

package org.almostrealism.raytrace.test;

import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.Vector;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.color.AmbientLight;
import org.almostrealism.color.DirectionalAmbientLight;
import org.almostrealism.color.Light;
import org.almostrealism.color.PointLight;
import org.almostrealism.geometry.Intersectable;
import org.almostrealism.primitives.Sphere;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.List;

/**
 * Tests the shadow mask a {@link Light} casts at a point ({@link Light#shadowMask}): white where
 * the light reaches the point, black where a surface blocks it. The mask is a computation graph,
 * so each case builds it and evaluates it once at the top of the test.
 */
public class ShadowMaskTest extends TestSuiteBase {

	/**
	 * Evaluates the shadow mask of the given light at the origin.
	 *
	 * @param light    the light casting the shadow
	 * @param blocker  the one surface that may block it
	 * @return the evaluated mask color
	 */
	private PackedCollection maskAtOrigin(Light light, Sphere blocker) {
		Producer<PackedCollection> point = v(new Vector(0.0, 0.0, 0.0));
		List<Intersectable> surfaces = List.of(blocker);
		return light.shadowMask(surfaces, point).evaluate();
	}

	/**
	 * Asserts every channel of the given color equals the given value.
	 *
	 * @param expected the expected value of every channel
	 * @param c        the color
	 */
	private void assertChannels(double expected, PackedCollection c) {
		assertEquals(expected, c.toDouble(0), 1e-6);
		assertEquals(expected, c.toDouble(1), 1e-6);
		assertEquals(expected, c.toDouble(2), 1e-6);
	}

	/** A light with no direction to test (neither point nor directional) casts no shadow. */
	@Test(timeout = 30000)
	public void testUnsupportedLightIsLit() {
		assertChannels(1.0, maskAtOrigin(new AmbientLight(), new Sphere(new Vector(0.0, 0.0, 5.0), 1.0)));
	}

	/** A surface between the point and a point light, several units away, shadows the point. */
	@Test(timeout = 30000)
	public void pointLightBlockedBySurfaceIsShadowed() {
		PointLight light = new PointLight(new Vector(0.0, 0.0, 10.0));
		assertChannels(0.0, maskAtOrigin(light, new Sphere(new Vector(0.0, 0.0, 5.0), 1.0)));
	}

	/** A surface off the line toward a point light does not shadow the point. */
	@Test(timeout = 30000)
	public void pointLightUnblockedIsLit() {
		PointLight light = new PointLight(new Vector(0.0, 0.0, 10.0));
		assertChannels(1.0, maskAtOrigin(light, new Sphere(new Vector(5.0, 0.0, 5.0), 1.0)));
	}

	/** A surface on the line but beyond a point light does not shadow the point. */
	@Test(timeout = 30000)
	public void surfaceBeyondPointLightIsLit() {
		PointLight light = new PointLight(new Vector(0.0, 0.0, 3.0));
		assertChannels(1.0, maskAtOrigin(light, new Sphere(new Vector(0.0, 0.0, 8.0), 1.0)));
	}

	/** A surface against the direction of a directional light shadows the point. */
	@Test(timeout = 30000)
	public void directionalLightBlockedIsShadowed() {
		DirectionalAmbientLight light = new DirectionalAmbientLight(new Vector(0.0, 0.0, -1.0));
		assertChannels(0.0, maskAtOrigin(light, new Sphere(new Vector(0.0, 0.0, 5.0), 1.0)));
	}

	/** A surface on the lit side of a directional light's direction does not shadow the point. */
	@Test(timeout = 30000)
	public void directionalLightUnblockedIsLit() {
		DirectionalAmbientLight light = new DirectionalAmbientLight(new Vector(0.0, 0.0, -1.0));
		assertChannels(1.0, maskAtOrigin(light, new Sphere(new Vector(0.0, 0.0, -5.0), 1.0)));
	}
}
