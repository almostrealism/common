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

package org.almostrealism.geometry.test;

import org.almostrealism.algebra.Vector;
import org.almostrealism.color.PointLight;
import org.almostrealism.geometry.Locatable;
import org.almostrealism.geometry.Positioned;
import org.almostrealism.primitives.Sphere;
import org.almostrealism.projection.PinholeCamera;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;

/**
 * Exercises scene elements of different kinds through their shared {@link Locatable}
 * supertype: a surface (through {@link org.almostrealism.geometry.BasicGeometry}), a camera
 * (through {@link org.almostrealism.projection.OrthographicCamera}) and a light
 * ({@link PointLight}) are placed by one piece of code that knows only {@link Locatable}.
 */
public class LocatableTest extends TestSuiteBase {

	/**
	 * Moves every element to the same location through {@link Locatable#setLocation(Vector)},
	 * then confirms that each element's float-based {@link Positioned} view reports that
	 * location, so the two placement contracts agree on every implementation.
	 */
	@Test(timeout = 10000)
	public void placesGeometryCameraAndLightThroughLocatable() {
		Sphere sphere = new Sphere(new Vector(0.0, 0.0, 0.0), 1.0);
		PinholeCamera camera = new PinholeCamera();
		PointLight light = new PointLight(new Vector(0.0, 0.0, 0.0));

		List<Locatable> elements = List.of(sphere, camera, light);
		List<Positioned> views = List.of(sphere, camera, light);

		Vector target = new Vector(1.5, -2.0, 3.25);
		elements.forEach(element -> element.setLocation(target));

		for (Positioned view : views) {
			float[] position = view.getPosition();
			Assert.assertEquals(1.5, position[0], 1e-6);
			Assert.assertEquals(-2.0, position[1], 1e-6);
			Assert.assertEquals(3.25, position[2], 1e-6);
		}

		// Locatable specifies the resulting location, not that the given Vector instance is kept.
		Assert.assertEquals(target, sphere.getLocation());
		Assert.assertEquals(target, camera.getLocation());
		Assert.assertEquals(target, light.getLocation());
	}
}
