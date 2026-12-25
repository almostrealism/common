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
	 * The lower-triangular mask is exact for row counts that are not powers of two. A mask whose row
	 * and column come from a floating-point {@code floor(index / size)} misplaces entries at exact
	 * multiples of such a size in single precision (16 entries at size 41); every entry must be one
	 * exactly on and below the diagonal and zero above it.
	 */
	@Test(timeout = 60000)
	public void lowerTriangularIsExact() {
		for (int size : new int[] {1, 2, 3, 41, 63, 100}) {
			PackedCollection mask = lowerTriangular(size).evaluate();
			Assert.assertEquals(size * size, mask.getShape().getTotalSize());
			for (int i = 0; i < size; i++) {
				for (int j = 0; j < size; j++) {
					Assert.assertEquals("size " + size + " entry (" + i + ", " + j + ")",
							j <= i ? 1.0 : 0.0, mask.valueAt(i, j), 0.0);
				}
			}
		}
	}

	/** A lower-triangular matrix of no rows, or a negative number, is rejected. */
	@Test(timeout = 60000)
	public void lowerTriangularRejectsNonPositiveSize() {
		Assert.assertThrows(IllegalArgumentException.class, () -> lowerTriangular(0));
		Assert.assertThrows(IllegalArgumentException.class, () -> lowerTriangular(-3));
	}

	/**
	 * Running sums of small integers over a row count that is not a power of two are exact in every
	 * column, the property the phase vocoder relies on when it sums the whole turns removed from each
	 * bin's phase along the frame axis: a single misplaced mask entry adds or drops a turn there.
	 */
	@Test(timeout = 120000)
	public void integerSumsOverManyRowsAreExact() {
		int rows = 41;
		int cols = 1024;

		PackedCollection input = new PackedCollection(shape(rows, cols));
		integers(0, rows).reshape(shape(rows)).traverse(1).repeat(cols).reshape(shape(rows * cols)).multiply(c(7.0))
				.add(integers(0, cols).reshape(shape(cols)).repeat(rows).reshape(shape(rows * cols)).multiply(c(3.0)))
				.mod(5.0).subtract(c(2.0))
				.into(input.reshape(shape(rows * cols)).traverseEach()).evaluate();

		PackedCollection result = cumulativeRowSum(cp(input)).evaluate();
		Assert.assertEquals(rows * cols, result.getShape().getTotalSize());

		for (int k = 0; k < cols; k++) {
			double running = 0.0;
			for (int t = 0; t < rows; t++) {
				running += input.valueAt(t, k);
				Assert.assertEquals("row " + t + " column " + k, running, result.valueAt(t, k), 0.0);
			}
		}
	}
}
