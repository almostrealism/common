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

package org.almostrealism.collect.computations.test;

import org.almostrealism.algebra.MatrixFeatures;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests that {@link MatrixFeatures#cumulativeRowSum} matches a host-computed per-column prefix sum
 * and leaves accumulation inside each column rather than carrying it across columns.
 */
public class CumulativeRowSumTests extends TestSuiteBase implements MatrixFeatures {

	/**
	 * Pins the exact output of a small fixed matrix so the per-column accumulation is checked
	 * against independently computed constants.
	 */
	@Test(timeout = 60000)
	public void fixedValues() {
		PackedCollection input = pack(1.0, 2.0, 3.0, 4.0, 5.0, 6.0).reshape(shape(3, 2));
		PackedCollection result = cumulativeRowSum(cp(input)).evaluate();

		Assert.assertEquals(6, result.getShape().getTotalSize());
		// column 0: 1, 1+3, 1+3+5 = 1, 4, 9 ; column 1: 2, 2+4, 2+4+6 = 2, 6, 12
		assertEquals(1.0, result.valueAt(0, 0));
		assertEquals(2.0, result.valueAt(0, 1));
		assertEquals(4.0, result.valueAt(1, 0));
		assertEquals(6.0, result.valueAt(1, 1));
		assertEquals(9.0, result.valueAt(2, 0));
		assertEquals(12.0, result.valueAt(2, 1));
	}

	/**
	 * Checks a larger random matrix against a host reference: each output element is the sum of the
	 * input elements of its column from the top through its own row, and the accumulation never
	 * crosses a column boundary.
	 */
	@Test(timeout = 60000)
	public void randomMatrix() {
		int rows = 17;
		int cols = 9;

		PackedCollection input = new PackedCollection(shape(rows, cols));
		rand(input.getShape()).into(input.traverseEach()).evaluate();

		PackedCollection result = cumulativeRowSum(cp(input)).evaluate();
		Assert.assertEquals(rows * cols, result.getShape().getTotalSize());

		for (int k = 0; k < cols; k++) {
			double running = 0.0;
			for (int t = 0; t < rows; t++) {
				running += input.valueAt(t, k);
				assertSimilar(running, result.valueAt(t, k), 1e-5);
			}
		}
	}
}
