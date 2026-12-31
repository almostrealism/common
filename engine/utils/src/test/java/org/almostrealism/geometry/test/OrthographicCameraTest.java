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
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.geometry.TransformMatrix;
import org.almostrealism.projection.OrthographicCamera;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Checks the rays of an {@link OrthographicCamera} against origins derived by hand from
 * the camera basis, and that a singular {@link TransformMatrix} refuses to invert.
 *
 * <p>The camera basis is {@code w = -view / |view|}, {@code u = up x w / |up x w|} and
 * {@code v = w x u}. A screen position {@code pos} on a screen of size {@code sd} maps to
 * the plane offset {@code (a, b) = (pos / sd - 0.5) * projectionDimensions}, and the ray
 * starts at {@code location + a u + b v} and points along the viewing direction.</p>
 */
public class OrthographicCameraTest extends TestSuiteBase {

	/**
	 * A camera at (5, 0, 0) looking down the negative x axis with y up. By hand,
	 * w = (1, 0, 0), u = (0, 1, 0) x (1, 0, 0) = (0, 0, -1) and v = w x u = (0, 1, 0).
	 * With projection 4 x 2 on a 10 x 10 screen, the position (7.5, 2.5) gives
	 * (a, b) = (0.25 * 4, -0.25 * 2) = (1, -0.5), so the origin is
	 * (5, 0, 0) + 1 (0, 0, -1) - 0.5 (0, 1, 0) = (5, -0.5, -1).
	 */
	@Test(timeout = 20000)
	public void translatedRotatedCameraOrigin() {
		OrthographicCamera camera = new OrthographicCamera(
				new Vector(5.0, 0.0, 0.0), new Vector(-1.0, 0.0, 0.0),
				new Vector(0.0, 1.0, 0.0), 4.0, 2.0);

		PackedCollection ray = camera.rayAt(pair(7.5, 2.5), pair(10.0, 10.0)).evaluate();
		assertRay(ray, 5.0, -0.5, -1.0, -1.0, 0.0, 0.0);
	}

	/**
	 * The default camera sits at the origin looking along +z with y up, so by hand
	 * w = (0, 0, -1), u = (0, 1, 0) x (0, 0, -1) = (-1, 0, 0) and v = (0, 1, 0).
	 * With projection 3.5 x 2 on a 7 x 4 screen, the position (5.25, 3) gives
	 * (a, b) = (0.25 * 3.5, 0.25 * 2) = (0.875, 0.5), so the origin is (-0.875, 0.5, 0):
	 * the horizontal offset follows u rather than being mirrored.
	 */
	@Test(timeout = 20000)
	public void defaultCameraFollowsBasis() {
		OrthographicCamera camera = new OrthographicCamera();

		PackedCollection ray = camera.rayAt(pair(5.25, 3.0), pair(7.0, 4.0)).evaluate();
		assertRay(ray, -0.875, 0.5, 0.0, 0.0, 0.0, 1.0);
	}

	/**
	 * The camera's rotation matrix has rows u, v, w and an identity fourth row, so its
	 * inverse is its transpose: for the camera above, the inverse maps the camera axis
	 * (1, 0, 0) back to u = (0, 0, -1).
	 */
	@Test(timeout = 20000)
	public void rotationMatrixIsInvertible() {
		OrthographicCamera camera = new OrthographicCamera(
				new Vector(5.0, 0.0, 0.0), new Vector(-1.0, 0.0, 0.0),
				new Vector(0.0, 1.0, 0.0));

		TransformMatrix rotation = camera.getRotationMatrix();
		Assert.assertEquals(1.0, rotation.determinant(), 1e-9);

		Vector world = rotation.getInverse().transformAsOffset(new Vector(1.0, 0.0, 0.0));
		Assert.assertEquals(0.0, world.getX(), 1e-6);
		Assert.assertEquals(0.0, world.getY(), 1e-6);
		Assert.assertEquals(-1.0, world.getZ(), 1e-6);
	}

	/**
	 * A matrix with a zero row has determinant zero and no inverse; asking for one must fail
	 * rather than silently answering with the identity.
	 */
	@Test(timeout = 20000)
	public void singularMatrixDoesNotInvert() {
		TransformMatrix singular = new TransformMatrix(new double[][] {
				{1.0, 0.0, 0.0}, {0.0, 1.0, 0.0}, {0.0, 0.0, 1.0}});
		Assert.assertEquals(0.0, singular.determinant(), 0.0);
		Assert.assertThrows(IllegalStateException.class, singular::getInverse);
	}

	/**
	 * Asserts that a ray (origin followed by direction) has the given components.
	 */
	private static void assertRay(PackedCollection ray, double ox, double oy, double oz,
								  double dx, double dy, double dz) {
		double[] expected = {ox, oy, oz, dx, dy, dz};
		double[] actual = ray.toArray(0, 6);
		for (int i = 0; i < 6; i++) {
			Assert.assertEquals("component " + i, expected[i], actual[i], 1e-6);
		}
	}
}
