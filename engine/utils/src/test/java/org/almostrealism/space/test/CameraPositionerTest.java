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

package org.almostrealism.space.test;

import org.almostrealism.algebra.Vector;
import org.almostrealism.color.ShadableSurface;
import org.almostrealism.primitives.Sphere;
import org.almostrealism.projection.PinholeCamera;
import org.almostrealism.space.CameraPositioner;
import org.almostrealism.space.Scene;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

/**
 * Tests that {@link CameraPositioner} places the camera on the far side of the scene's bounding
 * sphere, opposite the requested camera direction, at the distance that fits the sphere in the
 * camera's narrower field of view.
 */
public class CameraPositionerTest extends TestSuiteBase {

	/**
	 * A single sphere of radius 1 at (1, 2, 3) has a bounding box of side 2, so its bounding
	 * sphere has radius sqrt(3). With a camera direction of (0, 0, -2) the camera moves along
	 * +Z from the centre, and the viewing direction points back at the centre.
	 */
	@Test(timeout = 30000)
	public void positionsCameraOppositeDirection() {
		Scene<ShadableSurface> scene = new Scene<>();
		scene.add(new Sphere(new Vector(1.0, 2.0, 3.0), 1.0));

		PinholeCamera camera = new PinholeCamera();
		double[] fov = camera.getFOV();
		double distance = Math.sqrt(3.0) / Math.sin(Math.min(fov[0], fov[1]));

		CameraPositioner positioner = new CameraPositioner(camera, scene, new Vector(0.0, 0.0, -2.0));

		assertEquals(new Vector(1.0, 2.0, 3.0 + distance), positioner.getLocation());
		assertEquals(new Vector(0.0, 0.0, -distance), positioner.getViewingDirection());
	}

	/**
	 * For an oblique camera direction the offset from the centre is the negated unit direction
	 * scaled by the camera distance.
	 */
	@Test(timeout = 30000)
	public void positionsCameraAlongObliqueDirection() {
		Scene<ShadableSurface> scene = new Scene<>();
		scene.add(new Sphere(new Vector(-0.5, 0.25, 1.5), 2.0));

		PinholeCamera camera = new PinholeCamera();
		double[] fov = camera.getFOV();
		double distance = Math.sqrt(12.0) / Math.sin(Math.min(fov[0], fov[1]));

		CameraPositioner positioner = new CameraPositioner(camera, scene, new Vector(1.0, -2.0, 2.0));

		Vector offset = new Vector(-distance / 3.0, 2.0 * distance / 3.0, -2.0 * distance / 3.0);
		assertEquals(new Vector(-0.5 + offset.getX(), 0.25 + offset.getY(), 1.5 + offset.getZ()),
				positioner.getLocation());
		assertEquals(new Vector(-offset.getX(), -offset.getY(), -offset.getZ()),
				positioner.getViewingDirection());
	}
}
