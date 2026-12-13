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

package io.almostrealism.scope.test;

import io.almostrealism.expression.IntegerConstant;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.scope.Repeated;
import io.almostrealism.sequence.DefaultIndex;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests the {@link Repeated#Repeated(String, OperationMetadata, DefaultIndex) counted loop}
 * constructor, which every loop that counts an index from zero to its limit one at a time is
 * built with: the element loop of an assignment and the accumulation loops of a collection
 * computation.
 */
public class RepeatedCountedLoopTest extends TestSuiteBase {

	/**
	 * The loop takes the name and metadata it is given, declares a variable named after the
	 * index, steps it by one, and continues while the index is less than its limit.
	 */
	@Test(timeout = 10000)
	public void countsIndexToItsLimit() {
		DefaultIndex index = new DefaultIndex("loop_e", 128);
		Repeated<Void> loop = new Repeated<>("elements",
				new OperationMetadata("elements", "Elements"), index);

		Assert.assertEquals("elements", loop.getName());
		Assert.assertEquals("elements", loop.getMetadata().getDisplayName());
		Assert.assertEquals("loop_e", loop.getIndex().getName());
		Assert.assertEquals(new IntegerConstant(1), loop.getInterval());
		Assert.assertEquals(index.lessThan(new IntegerConstant(128)), loop.getCondition());
		Assert.assertNotEquals(index.lessThan(new IntegerConstant(127)), loop.getCondition());
	}

	/**
	 * A loop of a single iteration is still a loop over that one value of the index.
	 */
	@Test(timeout = 10000)
	public void singleIteration() {
		DefaultIndex index = new DefaultIndex("loop_i", 1);
		Repeated<Void> loop = new Repeated<>("once", new OperationMetadata("once", "Once"), index);

		Assert.assertEquals("loop_i", loop.getIndex().getName());
		Assert.assertEquals(index.lessThan(new IntegerConstant(1)), loop.getCondition());
	}

	/**
	 * An index without a limit gives the loop no bound, which is refused rather than
	 * producing a loop that never ends.
	 */
	@Test(timeout = 10000)
	public void indexWithoutLimitIsRefused() {
		assertRefused(IllegalArgumentException.class, () ->
				new Repeated<Void>("unbounded", new OperationMetadata("unbounded", "Unbounded"),
						new DefaultIndex("loop_u")));
	}

	/**
	 * A limit beyond the range of an {@code int} cannot be the bound of an {@code int} loop
	 * index, and is refused rather than silently truncated.
	 */
	@Test(timeout = 10000)
	public void limitBeyondIntIsRefused() {
		assertRefused(ArithmeticException.class, () ->
				new Repeated<Void>("huge", new OperationMetadata("huge", "Huge"),
						new DefaultIndex("loop_h", (long) Integer.MAX_VALUE + 1)));
	}

	/**
	 * Metadata is required, as it is for every named {@link Repeated}.
	 */
	@Test(timeout = 10000)
	public void missingMetadataIsRefused() {
		assertRefused(IllegalArgumentException.class, () ->
				new Repeated<Void>("anonymous", null, new DefaultIndex("loop_a", 4)));
	}

	/**
	 * Asserts that constructing the loop with the given action throws the given type of exception.
	 *
	 * @param expected the type of exception the construction must throw
	 * @param construction the construction of the loop
	 */
	private static void assertRefused(Class<? extends RuntimeException> expected, Runnable construction) {
		try {
			construction.run();
		} catch (RuntimeException e) {
			Assert.assertTrue("expected " + expected.getSimpleName() + " but was " + e,
					expected.isInstance(e));
			return;
		}

		Assert.fail("expected " + expected.getSimpleName());
	}
}
