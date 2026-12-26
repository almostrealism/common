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

package org.almostrealism.ml;

import org.almostrealism.collect.PackedCollection;
import org.junit.Assert;

import java.util.Arrays;

/**
 * A compact fingerprint of a model output (its sum, its sum of squares and its first, middle and
 * last values), recorded once from a model and compared against later runs of the same model on the
 * same synthetic weights and input. A test that pins a refactoring as behaviour-preserving records
 * the fingerprint before the change and asserts it after.
 */
public class OutputSummary {

	/** Relative tolerance of a comparison, scaled by the magnitude of each recorded entry. */
	private static final double RELATIVE_TOLERANCE = 1e-5;

	/** The sum, sum of squares, and first, middle and last values. */
	private final double[] entries;

	/**
	 * Summarizes the given output.
	 *
	 * @param output the model output
	 */
	public OutputSummary(PackedCollection output) {
		double[] values = output.toArray();
		double sum = 0.0;
		double squares = 0.0;
		for (double value : values) {
			sum += value;
			squares += value * value;
		}

		this.entries = new double[] { sum, squares, values[0], values[values.length / 2], values[values.length - 1] };
	}

	/**
	 * Asserts that this summary matches a recorded one, entry by entry, within a relative tolerance.
	 *
	 * @param expected the recorded summary entries, in the order this class computes them
	 */
	public void assertMatches(double... expected) {
		Assert.assertEquals(entries.length, expected.length);
		for (int i = 0; i < expected.length; i++) {
			Assert.assertEquals("entry " + i + " of " + this, expected[i], entries[i],
					RELATIVE_TOLERANCE * Math.max(1.0, Math.abs(expected[i])));
		}
	}

	@Override
	public String toString() {
		return Arrays.toString(entries);
	}
}
