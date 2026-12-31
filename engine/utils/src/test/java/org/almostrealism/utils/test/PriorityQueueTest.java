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

package org.almostrealism.utils.test;

import org.almostrealism.util.TestSuiteBase;
import org.almostrealism.utils.PriorityQueue;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests {@link PriorityQueue}: items come out lowest priority first, and items whose
 * priorities are equal or differ by less than any fixed scale are all kept.
 */
public class PriorityQueueTest extends TestSuiteBase {
	/** Items are retrieved in ascending order of priority, whatever the insertion order. */
	@Test(timeout = 30000)
	public void retrievesLowestPriorityFirst() {
		PriorityQueue q = new PriorityQueue();
		q.put("c", 3.0);
		q.put("a", 1.0);
		q.put("b", 2.0);

		Assert.assertEquals(1.0, q.peek(), 0.0);
		Assert.assertEquals("a", q.next());
		Assert.assertEquals("b", q.next());
		Assert.assertEquals("c", q.next());
		Assert.assertEquals(0, q.size());
	}

	/**
	 * Two different objects put with the same priority are both queued: the size after the
	 * second put is 2, and both come back out.
	 */
	@Test(timeout = 30000)
	public void equalPrioritiesAreAllKept() {
		PriorityQueue q = new PriorityQueue();
		Assert.assertEquals(1, q.put("a", 1.0));
		Assert.assertEquals(2, q.put("b", 1.0));

		Object first = q.next();
		Object second = q.next();
		Assert.assertNotEquals(first, second);
		Assert.assertEquals(0, q.size());
	}

	/**
	 * Priorities 1.0 and 1.0 + 1e-12 differ by less than 1e-10, yet they are different
	 * priorities: both items are kept, and the lower one (1.0) comes out first.
	 */
	@Test(timeout = 30000)
	public void nearlyEqualPrioritiesAreOrdered() {
		PriorityQueue q = new PriorityQueue();
		q.put("higher", 1.0 + 1e-12);
		q.put("lower", 1.0);

		Assert.assertEquals(2, q.size());
		Assert.assertEquals("lower", q.next());
		Assert.assertEquals("higher", q.next());
	}

	/** Items of equal priority come out in the order they were put, first in first out. */
	@Test(timeout = 30000)
	public void equalPrioritiesComeOutInInsertionOrder() {
		PriorityQueue q = new PriorityQueue();
		q.put("first", 2.0);
		q.put("second", 2.0);
		q.put("third", 2.0);

		Assert.assertEquals("first", q.next());
		Assert.assertEquals("second", q.next());
		Assert.assertEquals("third", q.next());
	}

	/**
	 * Priorities 1.0, 500.0 and 1000.0 are far apart, so their comparison must not depend on
	 * any fixed scale factor: they come out lowest first.
	 */
	@Test(timeout = 30000)
	public void widelySeparatedPrioritiesAreOrdered() {
		PriorityQueue q = new PriorityQueue();
		q.put("high", 1000.0);
		q.put("low", 1.0);
		q.put("middle", 500.0);

		Assert.assertEquals(1.0, q.peek(), 0.0);
		Assert.assertEquals("low", q.next());
		Assert.assertEquals("middle", q.next());
		Assert.assertEquals("high", q.next());
	}
}
