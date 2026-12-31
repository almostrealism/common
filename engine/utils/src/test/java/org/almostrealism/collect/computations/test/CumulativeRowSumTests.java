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

	/**
	 * Scans columns of ones at row counts whose reciprocal is not exact: with {@code 41} or
	 * {@code 47} rows a single-precision {@code i * (1 / rows)} puts the first element of row 1 in
	 * row 0, and with {@code 49} rows so does a double-precision one. Every running total is a
	 * small integer, so the comparison is exact.
	 */
	@Test(timeout = 120000)
	public void nonPowerOfTwoRowCounts() {
		for (int rows : new int[] { 41, 47, 49 }) {
			assertCountsRows(rows, 3);
		}
	}

	/**
	 * Scans a column of ones whose triangular mask has {@code 4097^2} elements, more than the
	 * {@code 2^24} integers single precision represents exactly, so a mask built from a
	 * floating-point flat index places some elements in the wrong row on a single-precision device.
	 */
	@Test(timeout = 600000)
	public void rowCountPastSinglePrecisionIntegers() {
		if (skipLongTests) return;
		assertCountsRows(4097, 1);
	}

	/**
	 * Asserts that the cumulative row sum of a {@code [rows, cols]} matrix of ones holds
	 * {@code t + 1} in every column of row {@code t}.
	 *
	 * @param rows the number of rows
	 * @param cols the number of columns
	 */
	private void assertCountsRows(int rows, int cols) {
		PackedCollection result = cumulativeRowSum(c(1.0).repeat(rows * cols).reshape(shape(rows, cols)))
				.evaluate();

		for (int t = 0; t < rows; t++) {
			for (int k = 0; k < cols; k++) {
				Assert.assertEquals("rows=" + rows + " row " + t + " column " + k,
						t + 1.0, result.valueAt(t, k), 0.0);
			}
		}
	}
}
