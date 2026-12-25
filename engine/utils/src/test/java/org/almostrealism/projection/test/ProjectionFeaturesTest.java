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

package org.almostrealism.projection.test;

import org.almostrealism.algebra.Pair;
import org.almostrealism.algebra.Vector;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.projection.ProjectionFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests the ray direction computed by {@link ProjectionFeatures#direction}, in particular
 * the blurred (depth of field) path, which builds an orthonormal basis around the direction.
 */
public class ProjectionFeaturesTest extends TestSuiteBase implements ProjectionFeatures {
	/**
	 * Returns the blurred ray direction for the single pixel of a one-by-one screen, whose
	 * projection plane coordinates are (0, 0). The direction before blurring is therefore
	 * {@code -focalLength * w} = {@code -w} for a unit focal length.
	 *
	 * <p>The graph is compiled with {@code get()}, as camera callers compile {@code rayAt},
	 * because optimizing a graph that contains {@code rand(...)} currently fails: the
	 * {@code Random} producer is not a {@code Process}.</p>
	 *
	 * @param w the camera's negative view direction
	 * @return the direction, as three values
	 */
	private double[] blurredDirection(Vector w) {
		PackedCollection d = direction(pair(0.0, 0.0), pair(1.0, 1.0), new Pair(1.0, 1.0), 1.0,
				new Vector(1.0, 0.0, 0.0), new Vector(0.0, 1.0, 0.0), w, new Pair(0.01, 0.01)).get().evaluate();
		return d.toArray(0, 3);
	}

	/**
	 * Asserts that a direction is finite and of unit length: the blurred direction is
	 * rescaled to the length of the unblurred one and then normalized.
	 *
	 * @param d the direction
	 */
	private void assertUnitDirection(double[] d) {
		for (double value : d) {
			Assert.assertTrue("component " + value, Double.isFinite(value));
		}

		Assert.assertEquals(1.0, Math.sqrt(d[0] * d[0] + d[1] * d[1] + d[2] * d[2]), 1e-6);
	}

	/**
	 * For the unblurred direction (0.5, 2, 1), x is the smallest component and y > z. The
	 * auxiliary vector for the basis replaces the smallest component with 1, giving (1, 2, 1),
	 * which is not parallel to (0.5, 2, 1), so the basis and the blurred direction are well
	 * defined. Keeping (0.5, 2, 1) itself would make the cross product zero and the result NaN.
	 */
	@Test(timeout = 60000)
	public void blurWhenXIsSmallestAndYExceedsZ() {
		assertUnitDirection(blurredDirection(new Vector(-0.5, -2.0, -1.0)));
	}

	/**
	 * For the unblurred direction (0.5, 1, 2), x is the smallest component and y < z, so the
	 * auxiliary vector is (1, 1, 2) and the blurred direction is well defined.
	 */
	@Test(timeout = 60000)
	public void blurWhenXIsSmallestAndYBelowZ() {
		assertUnitDirection(blurredDirection(new Vector(-0.5, -1.0, -2.0)));
	}
}
