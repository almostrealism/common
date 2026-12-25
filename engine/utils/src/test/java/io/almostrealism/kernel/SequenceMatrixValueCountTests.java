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

package io.almostrealism.kernel;

import io.almostrealism.sequence.ArrayIndexSequence;
import io.almostrealism.sequence.DefaultIndex;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests {@link SequenceMatrix#getValueCount()}: the range of an integer sequence when an
 * {@code int} can count it, and the {@code -1} that means unknown when it cannot, as for the
 * flattened index of a collection with more than {@link Integer#MAX_VALUE} elements.
 */
public class SequenceMatrixValueCountTests extends TestSuiteBase {

	/** Row index of the analysed matrices. */
	private final DefaultIndex row = new DefaultIndex("row", 2);

	/** Column index of the analysed matrices. */
	private final DefaultIndex col = new DefaultIndex("col", 2);

	/**
	 * An integer sequence counts the values from zero through its maximum.
	 */
	@Test(timeout = 30000)
	public void integerRange() {
		SequenceMatrix<Long> matrix = new SequenceMatrix<>(row, col,
				ArrayIndexSequence.of(Long.class, new Number[] { 0L, 3L, 5L, 7L }));
		Assert.assertEquals(8, matrix.getValueCount());
	}

	/**
	 * A sequence whose values reach beyond the {@code int} range reports an unknown count
	 * instead of failing.
	 */
	@Test(timeout = 30000)
	public void rangeBeyondInt() {
		long large = 3L * Integer.MAX_VALUE;
		SequenceMatrix<Long> matrix = new SequenceMatrix<>(row, col,
				ArrayIndexSequence.of(Long.class, new Number[] { 0L, 1L, large, large + 1 }));
		Assert.assertEquals(-1, matrix.getValueCount());
	}

	/**
	 * A sequence whose maximum is exactly {@link Integer#MAX_VALUE} has one more value than an
	 * {@code int} can count, so its count is unknown.
	 */
	@Test(timeout = 30000)
	public void rangeAtIntLimit() {
		SequenceMatrix<Long> matrix = new SequenceMatrix<>(row, col,
				ArrayIndexSequence.of(Long.class, new Number[] { 0L, 1L, 2L, (long) Integer.MAX_VALUE }));
		Assert.assertEquals(-1, matrix.getValueCount());
	}
}
