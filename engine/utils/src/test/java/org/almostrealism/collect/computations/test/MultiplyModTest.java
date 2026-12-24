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

import org.almostrealism.collect.ArithmeticFeatures;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

/**
 * Tests for {@link ArithmeticFeatures#multiplyMod}, which describes {@code (a * b) mod n} for
 * integers in {@code [0, n)} without forming a product beyond the exact-integer range of single
 * precision. Every case compares the kernel result with the exact product computed in
 * {@code long} arithmetic, covering both the direct path (moduli up to {@code 4096}, where
 * {@code (n - 1)^2 < 2^24}) and the radix-split path above it, including the boundary between
 * them and the largest supported modulus.
 */
public class MultiplyModTest extends TestSuiteBase {

	/**
	 * Small modulus on the direct path, including zero factors and the largest residue.
	 */
	@Test(timeout = 60000)
	public void smallModulus() {
		assertMultiplyMod(7, pack(0, 1, 3, 6, 6, 5, 0),
				pack(5, 6, 4, 6, 1, 5, 0));
	}

	/**
	 * The largest modulus still on the direct path, where {@code (n - 1)^2} is just below
	 * {@code 2^24}.
	 */
	@Test(timeout = 60000)
	public void directPathBoundary() {
		assertMultiplyMod(4096, pack(4095, 4095, 2048, 1, 0, 1234),
				pack(4095, 2, 2, 4095, 4095, 3071));
	}

	/**
	 * The smallest modulus on the radix-split path, one past the direct-path boundary.
	 */
	@Test(timeout = 60000)
	public void splitPathBoundary() {
		assertMultiplyMod(4097, pack(4096, 4096, 2048, 1, 0, 4095, 65),
				pack(4096, 2, 3, 4096, 4096, 4095, 63));
	}

	/**
	 * The largest documented modulus, {@code 2^16}, with factor pairs whose full products lie far
	 * beyond {@code 2^24} and would be rounded before the modulo if formed directly.
	 */
	@Test(timeout = 60000)
	public void largestModulus() {
		assertMultiplyMod(65536, pack(65535, 65535, 40961, 12345, 32768, 1, 0, 255),
				pack(65535, 65533, 54321, 60001, 3, 65535, 65535, 257));
	}

	/**
	 * A modulus that is neither a power of two nor a perfect square, so the radix
	 * {@code ceil(sqrt(n))} does not divide {@code n}.
	 */
	@Test(timeout = 60000)
	public void nonSquareModulus() {
		assertMultiplyMod(50000, pack(49999, 49999, 30011, 223, 224, 7),
				pack(49999, 224, 41117, 224, 223, 49993));
	}

	/**
	 * {@link ArithmeticFeatures#floorMod} reduces negative and positive integers to the range
	 * {@code [0, modulus)} exactly, including exact multiples of the modulus.
	 */
	@Test(timeout = 60000)
	public void floorModIsNeverNegative() {
		int modulus = 384;
		PackedCollection values = pack(-1000, -768, -385, -384, -1, 0, 1, 383, 384, 1000);
		PackedCollection result = floorMod(cp(values), modulus).evaluate();

		for (int i = 0; i < values.getShape().getTotalSize(); i++) {
			assertEquals("floorMod of " + values.toDouble(i),
					(double) Math.floorMod((int) values.toDouble(i), modulus), result.toDouble(i), 0.0);
		}
	}

	/**
	 * Evaluates {@code multiplyMod} over paired factors and checks every element against the
	 * exact {@code (a * b) mod n}.
	 *
	 * @param n the modulus
	 * @param a the first factors, integers in {@code [0, n)}
	 * @param b the second factors, integers in {@code [0, n)}, as many as {@code a}
	 */
	private void assertMultiplyMod(int n, PackedCollection a, PackedCollection b) {
		int count = a.getShape().getTotalSize();
		assertEquals(count, b.getShape().getTotalSize());

		PackedCollection result = multiplyMod(cp(a), cp(b), n).evaluate();
		assertEquals(count, result.getShape().getTotalSize());

		for (int i = 0; i < count; i++) {
			long factorA = (long) a.toDouble(i);
			long factorB = (long) b.toDouble(i);
			long expected = (factorA * factorB) % n;
			assertEquals("(" + factorA + " * " + factorB + ") mod " + n,
					(double) expected, result.toDouble(i), 0.0);
		}
	}
}
