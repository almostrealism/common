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

import io.almostrealism.code.Computation;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.ExplicitIndexTraversalOrdering;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.AcceleratedComputationOperation;
import org.almostrealism.hardware.ProcessDetailsFactory;
import org.almostrealism.hardware.computations.Loop;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Verifies that a {@link Loop} repeats every argument of its atom on each iteration, including
 * an argument that is computed before the kernel is dispatched
 * ({@link ProcessDetailsFactory#hasComputedArguments()}), rather than reading that argument's
 * value from the first iteration on every later one.
 */
public class LoopComputedArgumentTest extends TestSuiteBase {
	/** Number of elements of the state each loop updates. */
	private static final int SIZE = 4;

	/** Number of iterations of each loop. */
	private static final int ITERATIONS = 3;

	/**
	 * Returns a reshape of the state plus one, whose ordering reverses the order of its
	 * elements. A reshape with an ordering of its own is read from memory, so it is an argument
	 * computed before the kernel that reads it is dispatched.
	 *
	 * @param state the state the value is computed from
	 * @param reverse the indices of the ordering
	 * @return the reversed value
	 */
	private CollectionProducer reversedIncrement(PackedCollection state, PackedCollection reverse) {
		return cp(state).add(1.0)
				.reshape(shape(SIZE).withOrder(new ExplicitIndexTraversalOrdering(reverse)));
	}

	/**
	 * Compiles the given operation on its own and reports whether any of its arguments is
	 * computed before dispatch.
	 *
	 * @param operation the operation to compile
	 * @return the answer of {@link ProcessDetailsFactory#hasComputedArguments()}
	 */
	private boolean hasComputedArguments(Computation<Void> operation) {
		AcceleratedComputationOperation<Void> compiled = compileRunnable(operation);
		compiled.load();
		return compiled.getDetailsFactory().hasComputedArguments();
	}

	/**
	 * An assignment whose value is an inline expression of collections has no argument
	 * computed before dispatch, while one whose value is a reordering reshape does.
	 */
	@Test(timeout = 60000)
	public void computedArgumentsAreDetected() {
		try (PackedCollection state = pack(1.0, 2.0, 3.0, 4.0);
			 PackedCollection reverse = pack(3.0, 2.0, 1.0, 0.0)) {
			Assert.assertFalse("an inline value has no computed argument",
					hasComputedArguments(a(p(state), cp(state).add(1.0))));
			Assert.assertTrue("a reordering reshape is computed before dispatch",
					hasComputedArguments(a(p(state), reversedIncrement(state, reverse))));
		}
	}

	/**
	 * A loop whose atom reads only memory and inline expressions is compiled into a single
	 * kernel, and that kernel performs every iteration.
	 */
	@Test(timeout = 60000)
	public void loopOverBoundArgumentsIsOneKernel() {
		try (PackedCollection state = pack(1.0, 2.0, 3.0, 4.0)) {
			Loop loop = new Loop(a(p(state), cp(state).add(1.0)), ITERATIONS);
			Runnable run = loop.get();
			Assert.assertTrue("the loop must compile to one kernel",
					run instanceof AcceleratedComputationOperation);
			run.run();

			for (int i = 0; i < SIZE; i++) {
				Assert.assertEquals(i + 1.0 + ITERATIONS, state.toDouble(i), 1e-6);
			}
		}
	}

	/**
	 * A loop whose atom assigns the state a reshape of a computation of that state, through an
	 * ordering that reverses its elements, computes the reshape from the state each iteration
	 * leaves behind rather than from the state before the first iteration.
	 */
	@Test(timeout = 60000)
	public void loopRecomputesReorderingReshapeEachIteration() {
		double[] expected = {1.0, 2.0, 3.0, 4.0};
		for (int n = 0; n < ITERATIONS; n++) {
			double[] next = new double[SIZE];
			for (int i = 0; i < SIZE; i++) {
				next[i] = expected[SIZE - 1 - i] + 1.0;
			}
			expected = next;
		}

		try (PackedCollection state = pack(1.0, 2.0, 3.0, 4.0);
			 PackedCollection reverse = pack(3.0, 2.0, 1.0, 0.0)) {
			new Loop(a(p(state), reversedIncrement(state, reverse)), ITERATIONS).get().run();

			for (int i = 0; i < SIZE; i++) {
				Assert.assertEquals("element " + i, expected[i], state.toDouble(i), 1e-6);
			}
		}
	}
}
