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

import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

/**
 * Tests a graph whose computations read a shared input many times, which is the shape that
 * {@link io.almostrealism.scope.ExpressionCache#getValueAt} makes cheap to compile: every
 * normalization reads each component of the vector it normalizes once for its own value and
 * twice more for the length, so the number of paths from the output to the input grows by a
 * factor of seven with every level, while the value of each component is built once.
 */
public class SharedInputCompilationTest extends TestSuiteBase {

	/** The number of times the vector is normalized. */
	private static final int LEVELS = 7;

	/**
	 * Normalizing a vector again and again leaves its direction unchanged, so the result is the
	 * vector divided by its length.
	 */
	@Test(timeout = 120000)
	public void repeatedlyNormalizedVectorKeepsItsDirection() {
		PackedCollection vector = pack(3.0, 4.0, 12.0);

		CollectionProducer normalized = cp(vector);
		for (int i = 0; i < LEVELS; i++) {
			normalized = normalize(normalized);
		}

		PackedCollection result = normalized.evaluate();

		assertEquals(3.0 / 13.0, result.toDouble(0), 1e-5);
		assertEquals(4.0 / 13.0, result.toDouble(1), 1e-5);
		assertEquals(12.0 / 13.0, result.toDouble(2), 1e-5);
	}
}
