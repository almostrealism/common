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

package org.almostrealism.hardware.test;

import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.PackedCollectionRepeat;
import org.almostrealism.hardware.computations.Assignment;
import org.almostrealism.hardware.computations.HardwareEvaluable;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Validates how {@link Assignment#get()} routes a value that is a
 * {@link HardwareEvaluable} wrapping a kernel into a
 * provider destination. A wrapper whose result processor only re-views the kernel's result
 * without changing its layout (a reshape) may let the kernel write straight into the
 * destination; a wrapper whose result processor changes the layout (a repeat) may not, because
 * the kernel's own result is smaller than the destination and only the processed view holds
 * every element the assignment must write.
 */
public class AssignmentDestinationRoutingTest extends TestSuiteBase {

	/**
	 * Assigns a repeat of a kernel result into a destination the size of the repetition and
	 * verifies that every repeated element is written, not only the elements the kernel itself
	 * produces.
	 */
	@Test(timeout = 60000)
	public void repeatedKernelFillsDestination() {
		assertRepeatFillsDestination();
	}

	/**
	 * Repeats {@link #repeatedKernelFillsDestination()} with
	 * {@link PackedCollectionRepeat#enableShortCircuit} set, so that the repeat evaluates as a
	 * {@link HardwareEvaluable} whose result processor
	 * re-views the kernel's smaller result as the repetition. The assignment must not route the
	 * kernel straight into the destination and drop that processor.
	 */
	@Test(timeout = 60000)
	public void repeatResultProcessorFillsDestination() {
		boolean shortCircuit = PackedCollectionRepeat.enableShortCircuit;

		try {
			PackedCollectionRepeat.enableShortCircuit = true;
			assertRepeatFillsDestination();
		} finally {
			PackedCollectionRepeat.enableShortCircuit = shortCircuit;
		}
	}

	/**
	 * Assigns three repetitions of a doubled four-element collection into a twelve-element
	 * destination and asserts every element of every repetition.
	 */
	private void assertRepeatFillsDestination() {
		int n = 4;
		int r = 3;

		try (PackedCollection src = pack(1.0, 2.0, 3.0, 4.0);
			 PackedCollection dst = new PackedCollection(r * n)) {
			dst.fill(-1.0);

			CollectionProducer value = cp(src).multiply(2.0).repeat(r);
			a(p(dst.reshape(shape(r, n))), value).get().run();

			for (int i = 0; i < r; i++) {
				for (int j = 0; j < n; j++) {
					assertEquals(2.0 * src.toDouble(j), dst.toDouble(i * n + j));
				}
			}
		}
	}

	/**
	 * Assigns a reshape of a kernel result into a destination of the reshaped size and verifies
	 * that every element is written in order. A reshape does not change the layout, so the
	 * kernel still evaluates straight into the destination rather than being compiled with the
	 * assignment.
	 */
	@Test(timeout = 60000)
	public void reshapedKernelFillsDestination() {
		int n = 6;

		try (PackedCollection src = pack(1.0, 2.0, 3.0, 4.0, 5.0, 6.0);
			 PackedCollection dst = new PackedCollection(n)) {
			dst.fill(-1.0);

			CollectionProducer value = cp(src).multiply(2.0).reshape(shape(2, 3));
			Runnable op = a(p(dst.reshape(shape(2, 3))), value).get();
			Assert.assertTrue("expected the reshape to evaluate into the destination, got " +
					op.getClass().getName(), op instanceof HardwareEvaluable);
			op.run();

			for (int i = 0; i < n; i++) {
				assertEquals(2.0 * src.toDouble(i), dst.toDouble(i));
			}
		}
	}
}
