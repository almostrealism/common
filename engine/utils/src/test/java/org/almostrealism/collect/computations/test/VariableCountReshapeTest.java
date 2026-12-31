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

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.ReshapeProducer;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

/**
 * Checks that a {@link ReshapeProducer} of a producer whose count is not fixed can be evaluated
 * into a destination holding several items of its shape, as the computation it reshapes can.
 */
public class VariableCountReshapeTest extends TestSuiteBase {

	/** The number of items in the destination. */
	private static final int ITEMS = 5;

	/**
	 * Reshaping a variable-count input to the shape of one item and evaluating it into a bank of
	 * {@link #ITEMS} items keeps every item, rather than rejecting a result larger than one item.
	 */
	@Test(timeout = 60000)
	public void variableCountReshapeKeepsItsCount() {
		Producer<PackedCollection> input = v(new TraversalPolicy(false, false, 3), 0);
		CollectionProducer reshaped = c(input).reshape(shape(3));
		assertTrue(reshaped instanceof ReshapeProducer);
		assertFalse(((ReshapeProducer) reshaped).isFixedCount());

		PackedCollection values = integers(1, ITEMS * 3 + 1).evaluate().reshape(shape(ITEMS, 3));

		PackedCollection destination = new PackedCollection(shape(ITEMS, 3));
		PackedCollection result = Process.optimized(reshaped).get().into(destination).evaluate(values);

		assertEquals(ITEMS * 3, result.getShape().getTotalSize());
		assertEquals(2, result.getShape().getDimensions());
		assertEquals(ITEMS, result.getShape().length(0));
		assertEquals(3, result.getShape().length(1));
		for (int i = 0; i < ITEMS * 3; i++) {
			assertEquals(i + 1, destination.toDouble(i));
		}
	}
}
