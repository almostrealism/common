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

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

/**
 * Tests {@link org.almostrealism.collect.ArithmeticFeatures#lerp}, the linear blend
 * {@code from + weight * (to - from)} of two collections.
 */
public class LerpTest extends TestSuiteBase {

	/** Each element is blended by its own weight; weights 0 and 1 give the end values exactly. */
	@Test(timeout = 60000)
	public void blendsElementwise() {
		PackedCollection from = pack(-1.0, 0.5, 2.0, 0.0, 4.0);
		PackedCollection to = pack(1.0, 1.0, 1.0, 1.0, -4.0);
		PackedCollection weight = pack(0.0, 0.4, 0.6, 0.8, 1.0);

		PackedCollection result = lerp(cp(from), cp(to), cp(weight)).evaluate();
		assertEquals(-1.0, result.toDouble(0));
		assertEquals(0.7, result.toDouble(1));
		assertEquals(1.4, result.toDouble(2));
		assertEquals(0.8, result.toDouble(3));
		assertEquals(-4.0, result.toDouble(4));
	}

	/** A single weight blends every element by the same amount. */
	@Test(timeout = 60000)
	public void scalarWeight() {
		PackedCollection from = pack(0.0, 2.0, -2.0);
		PackedCollection to = pack(4.0, 4.0, 4.0);

		PackedCollection result = lerp(cp(from), cp(to), c(0.25)).evaluate();
		assertEquals(1.0, result.toDouble(0));
		assertEquals(2.5, result.toDouble(1));
		assertEquals(-0.5, result.toDouble(2));
	}
}
