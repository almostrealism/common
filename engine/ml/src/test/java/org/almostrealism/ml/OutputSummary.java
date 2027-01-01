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

import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.junit.Assert;

/**
 * A compact fingerprint of a model output: its sum, its sum of squares, its first, middle and last
 * values, and the sum of its values each weighted by its relative position, which changes when values
 * are exchanged even though the other entries may not. It is recorded once from a model and compared
 * against later runs of the same model on the same synthetic weights and input. A test that pins a
 * refactoring as behaviour-preserving records the fingerprint before the change and asserts it after.
 *
 * <p>The entries are computed as one {@link CollectionProducer} and held in a collection; only the
 * finished entries are read, when they are compared with the recorded ones.</p>
 */
public class OutputSummary implements CollectionFeatures {

	/** Relative tolerance of a comparison, scaled by the magnitude of each recorded entry. */
	private static final double RELATIVE_TOLERANCE = 1e-5;

	/** The sum, sum of squares, first, middle and last values, and position-weighted sum. */
	private final PackedCollection entries;

	/**
	 * Summarizes the given output.
	 *
	 * @param output the model output
	 */
	public OutputSummary(PackedCollection output) {
		int size = output.getShape().getTotalSize();
		CollectionProducer values = cp(output).reshape(shape(size));
		CollectionProducer position = integers(0, size).add(1.0).divide(size).reshape(shape(size));
		this.entries = concat(0, values.sum(), values.sq().sum(),
				c(shape(3), values, c(0, size / 2, size - 1)),
				values.multiply(position).sum()).evaluate();
	}

	/**
	 * Asserts that this summary matches a recorded one, entry by entry, within a relative tolerance.
	 *
	 * @param expected the recorded summary entries, in the order this class computes them
	 */
	public void assertMatches(double... expected) {
		Assert.assertEquals("entries of " + this, entries.getShape().getTotalSize(), expected.length);
		for (int i = 0; i < expected.length; i++) {
			Assert.assertEquals("entry " + i + " of " + this, expected[i], entries.toDouble(i),
					RELATIVE_TOLERANCE * Math.max(1.0, Math.abs(expected[i])));
		}
	}

	/** Returns the entries of this summary, in the order this class computes them. */
	@Override
	public String toString() {
		return entries.toArrayString();
	}
}
