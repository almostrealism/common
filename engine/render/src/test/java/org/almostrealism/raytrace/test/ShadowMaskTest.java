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
	 * @param light     the light casting the shadow
	 * @param blockers  the surfaces that may block it, possibly none
	 * @return the evaluated mask color
	 */
	private PackedCollection maskAtOrigin(Light light, Sphere... blockers) {
		Producer<PackedCollection> point = v(new Vector(0.0, 0.0, 0.0));
		List<Intersectable> surfaces = List.of(blockers);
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
	@Test(timeout = 5000)
	public void testUnsupportedLightIsLit() {
		assertChannels(1.0, maskAtOrigin(new AmbientLight(), new Sphere(new Vector(0.0, 0.0, 5.0), 1.0)));
	}

	/** A surface between the point and a point light, several units away, shadows the point. */
	@Test(timeout = 10000)
	public void pointLightBlockedBySurfaceIsShadowed() {
		PointLight light = new PointLight(new Vector(0.0, 0.0, 10.0));
		assertChannels(0.0, maskAtOrigin(light, new Sphere(new Vector(0.0, 0.0, 5.0), 1.0)));
	}

	/** A surface off the line toward a point light does not shadow the point. */
	@Test(timeout = 10000)
	public void pointLightUnblockedIsLit() {
		PointLight light = new PointLight(new Vector(0.0, 0.0, 10.0));
		assertChannels(1.0, maskAtOrigin(light, new Sphere(new Vector(5.0, 0.0, 5.0), 1.0)));
	}

	/** A surface on the line but beyond a point light does not shadow the point. */
	@Test(timeout = 10000)
	public void surfaceBeyondPointLightIsLit() {
		PointLight light = new PointLight(new Vector(0.0, 0.0, 3.0));
		assertChannels(1.0, maskAtOrigin(light, new Sphere(new Vector(0.0, 0.0, 8.0), 1.0)));
	}

	/** A surface against the direction of a directional light shadows the point. */
	@Test(timeout = 10000)
	public void directionalLightBlockedIsShadowed() {
		DirectionalAmbientLight light = new DirectionalAmbientLight(new Vector(0.0, 0.0, -1.0));
		assertChannels(0.0, maskAtOrigin(light, new Sphere(new Vector(0.0, 0.0, 5.0), 1.0)));
	}

	/** A surface on the lit side of a directional light's direction does not shadow the point. */
	@Test(timeout = 10000)
	public void directionalLightUnblockedIsLit() {
		DirectionalAmbientLight light = new DirectionalAmbientLight(new Vector(0.0, 0.0, -1.0));
		assertChannels(1.0, maskAtOrigin(light, new Sphere(new Vector(0.0, 0.0, -5.0), 1.0)));
	}

	/** With no surfaces at all, the shadow ray hits nothing and the point is lit. */
	@Test(timeout = 10000)
	public void pointLightWithNoSurfacesIsLit() {
		PackedCollection mask = maskAtOrigin(new PointLight(new Vector(0.0, 0.0, 10.0)));
		assertEquals(3, mask.getMemLength());
		assertChannels(1.0, mask);
	}

	/** Of two surfaces, the one on the line toward a point light shadows the point, in either order. */
	@Test(timeout = 10000)
	public void pointLightBlockedByOneOfTwoSurfacesIsShadowed() {
		PointLight light = new PointLight(new Vector(0.0, 0.0, 10.0));
		Sphere aside = new Sphere(new Vector(5.0, 0.0, 5.0), 1.0);
		Sphere between = new Sphere(new Vector(0.0, 0.0, 5.0), 1.0);
		assertChannels(0.0, maskAtOrigin(light, aside, between));
		assertChannels(0.0, maskAtOrigin(light, between, aside));
	}

	/** Two surfaces, one beyond a point light and one off the line toward it, leave the point lit. */
	@Test(timeout = 10000)
	public void pointLightWithTwoNonBlockingSurfacesIsLit() {
		PointLight light = new PointLight(new Vector(0.0, 0.0, 3.0));
		Sphere beyond = new Sphere(new Vector(0.0, 0.0, 8.0), 1.0);
		Sphere aside = new Sphere(new Vector(5.0, 0.0, 1.5), 1.0);
		assertChannels(1.0, maskAtOrigin(light, beyond, aside));
	}
}
