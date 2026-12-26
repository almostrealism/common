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

package org.almostrealism.util;

import org.almostrealism.collect.PackedCollection;
import org.junit.Test;

/**
 * Tests for the {@link TestFeatures#largestDeviation(PackedCollection, PackedCollection)}
 * and {@link TestFeatures#largestDeviation(double, PackedCollection)} reductions, in
 * particular that they cover the whole collection whatever traversal axis it carries.
 */
public class LargestDeviationTest extends TestSuiteBase {

	/**
	 * A per-element ({@code traverseEach()}) view that agrees with the reference only at
	 * its first element must report the largest difference over every element.
	 */
	@Test(timeout = 60000)
	public void pairOfEachTraversedViews() {
		PackedCollection expected = pack(1.0, 2.0, 3.0, 4.0).traverseEach();
		PackedCollection actual = pack(1.0, 2.5, 1.0, 4.25).traverseEach();
		assertEquals(2.0, largestDeviation(expected, actual), 1e-6);
		assertEquals(2.0, largestDeviation(actual, expected), 1e-6);
	}

	/**
	 * Mixed traversal axes on the two arguments must still compare every element.
	 */
	@Test(timeout = 60000)
	public void pairWithDifferentTraversals() {
		PackedCollection expected = pack(0.0, 0.0, 0.0, 0.0, 0.0, 0.0);
		PackedCollection actual = pack(0.0, 0.5, 0.0, 0.0, -3.0, 0.0).traverseEach();
		assertEquals(3.0, largestDeviation(expected, actual), 1e-6);
	}

	/**
	 * A per-element view compared with a uniform value must report the worst element,
	 * not the first.
	 */
	@Test(timeout = 60000)
	public void uniformValueAgainstEachTraversedView() {
		PackedCollection actual = pack(0.25, -0.75, 0.5, 0.1).traverseEach();
		assertEquals(0.75, largestDeviation(0.0, actual), 1e-6);
		assertEquals(1.0, largestDeviation(-0.5, actual), 1e-6);
	}

	/**
	 * A two-dimensional collection traversed by row must be compared over all rows.
	 */
	@Test(timeout = 60000)
	public void rowTraversedMatrix() {
		PackedCollection expected = new PackedCollection(shape(3, 2).traverse(1));
		PackedCollection actual = pack(0.0, 0.0, 0.0, 0.0, 0.0, 7.0)
				.reshape(shape(3, 2).traverse(1));
		assertEquals(7.0, largestDeviation(expected, actual), 1e-6);
		assertEquals(7.0, largestDeviation(0.0, actual), 1e-6);
	}
}
