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
 * Checks that a constant folded to a non-finite value reaches the device as that value.
 *
 * <p>The math-function factories fold a constant operand at graph-building time, so
 * {@code exp(1000)} becomes the constant {@code +Infinity} and {@code log(-1)} the constant
 * {@code NaN} before any kernel is generated. Each is combined here with a collection argument,
 * so the folded constant is a literal in a compiled kernel, and the kernel must produce the
 * IEEE-754 value the device's own function call would have produced, not a finite stand-in.</p>
 */
public class NonFiniteConstantTests extends TestSuiteBase {

	/** An overflowing exponential stays infinite in the kernel that reads it. */
	@Test(timeout = 60000)
	public void foldedInfinityReachesTheDevice() {
		PackedCollection x = pack(1.0, 2.0, 3.0);
		PackedCollection result = exp(c(1000.0)).multiply(p(x)).evaluate();

		assertEquals(3, result.getShape().getTotalSize());
		assertTrue("expected +Infinity, was " + result.toDouble(0),
				Double.isInfinite(result.toDouble(0)) && result.toDouble(0) > 0);
		assertTrue("expected +Infinity, was " + result.toDouble(2),
				Double.isInfinite(result.toDouble(2)) && result.toDouble(2) > 0);
	}

	/** The logarithm of zero stays negative infinity in the kernel that reads it. */
	@Test(timeout = 60000)
	public void foldedNegativeInfinityReachesTheDevice() {
		PackedCollection x = pack(1.0, 2.0, 3.0);
		PackedCollection result = log(c(0.0)).add(p(x)).evaluate();

		assertTrue("expected -Infinity, was " + result.toDouble(1),
				Double.isInfinite(result.toDouble(1)) && result.toDouble(1) < 0);
	}

	/** The logarithm of a negative number stays NaN rather than becoming zero. */
	@Test(timeout = 60000)
	public void foldedNotANumberReachesTheDevice() {
		PackedCollection x = pack(1.0, 2.0, 3.0);
		PackedCollection result = log(c(-1.0)).add(p(x)).evaluate();

		assertTrue("expected NaN, was " + result.toDouble(0), Double.isNaN(result.toDouble(0)));
		assertTrue("expected NaN, was " + result.toDouble(2), Double.isNaN(result.toDouble(2)));
	}
}
