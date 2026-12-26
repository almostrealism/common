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

package org.almostrealism.render.test;

import io.almostrealism.lifecycle.Owned;
import org.almostrealism.algebra.Vector;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.geometry.HeightField;
import org.almostrealism.projection.PinholeCamera;
import org.almostrealism.render.ImplicitSurfaceRenderer;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.List;

/**
 * Destroys an {@link ImplicitSurfaceRenderer} and checks that the per-pixel state and image it
 * declares {@link Owned} are released, while the surface data the caller supplied still reads
 * its values.
 */
public class ImplicitSurfaceRendererReleaseTest extends TestSuiteBase implements AllocationTestFeatures {

	/**
	 * The collections behind the image, distance, reflectance and bracket views are released,
	 * the allocated memory falls by at least the size of all eleven per-pixel collections, and
	 * the heights of the height field are untouched.
	 */
	@Test(timeout = 60000)
	public void destroyReleasesPixelStateAndKeepsSurface() {
		int size = 4;
		int n = size * size;
		PackedCollection heights = pack(0.0, 0.1, 0.2, 0.3).reshape(shape(2, 2));
		double lastHeight = heights.toDouble(3);
		HeightField surface = new HeightField(cp(heights), -1.0, -1.0, 2.0, 2.0);
		PinholeCamera camera = new PinholeCamera(new Vector(0.0, 3.0, 6.0), new Vector(0.0, -0.45, -1.0),
				new Vector(0.0, 1.0, 0.0), 1.0, 1.0, 1.0);
		ImplicitSurfaceRenderer renderer = new ImplicitSurfaceRenderer(surface, camera, size, size);

		List<PackedCollection> views = List.of(renderer.getImage(), renderer.getDistance(),
				renderer.getReflectance(), renderer.getBracketEnd());
		long imageBytes = allocatedMemoryOf(List.of(renderer.getImage()));
		long viewBytes = allocatedMemoryOf(views);
		assertTrue("The renderer's image is not held by an accounting memory provider", imageBytes > 0);

		long numberSize = imageBytes / (3L * n);
		long ownedBytes = numberSize * (17L * n + 1);
		long during = allocatedMemory();

		renderer.destroy();
		renderer.destroy();

		long after = settledAllocatedMemory(during - ownedBytes, 2000);
		log("view bytes=" + viewBytes + " owned bytes=" + ownedBytes + " during=" + during + " after=" + after);
		assertEquals(0, allocatedMemoryOf(views));
		assertTrue("Destroying the renderer released " + (during - after) + " of " + ownedBytes + " bytes",
				during - after >= ownedBytes);

		assertFalse(heights.isDestroyed());
		assertEquals(lastHeight, heights.toDouble(3), 0.0);
		heights.destroy();
	}
}
