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
 * {@code (1 - weight) * from + weight * to} of two collections.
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

	/**
	 * A weight of 1 selects {@code to} exactly even beside a value many orders of magnitude larger,
	 * so a hard 0/1 mask is a select in single precision too.
	 */
	@Test(timeout = 60000)
	public void hardWeightsSelectExactly() {
		PackedCollection from = pack(1e12, 0.25);
		PackedCollection to = pack(0.25, 1e12);

		PackedCollection result = lerp(cp(from), cp(to), cp(pack(1.0, 0.0))).evaluate();
		assertEquals(0.25, result.toDouble(0));
		assertEquals(0.25, result.toDouble(1));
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
