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

package org.almostrealism.hardware.mem;

import io.almostrealism.collect.RepeatTraversalOrdering;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests {@link MemoryData#contains(MemoryData)} and {@link MemoryData#overlaps(MemoryData)}, which
 * decide by memory region rather than by object identity whether training may change a weight, at
 * the boundaries of the ranges they compare.
 */
public class MemoryDataRegionTest extends TestSuiteBase {

	/** Number of elements in the root collections. */
	private static final int SIZE = 32;

	/**
	 * Data contains itself, every view of it at any depth, and a view created from the same
	 * allocation in another way that lies within it, including one that ends at its last element.
	 */
	@Test(timeout = 60000)
	public void containsViewsWithinRange() {
		PackedCollection root = new PackedCollection(shape(SIZE));
		PackedCollection view = root.range(new TraversalPolicy(16), 8);
		PackedCollection nested = view.range(new TraversalPolicy(4), 2);
		PackedCollection sibling = root.range(new TraversalPolicy(16), 8);
		PackedCollection atStart = root.range(new TraversalPolicy(1), 8);
		PackedCollection atEnd = root.range(new TraversalPolicy(4), 20);

		Assert.assertTrue(root.contains(root));
		Assert.assertTrue(root.contains(view));
		Assert.assertTrue(root.contains(nested));
		Assert.assertTrue(view.contains(nested));
		Assert.assertTrue(view.contains(sibling));
		Assert.assertTrue(sibling.contains(view));
		Assert.assertTrue(view.contains(atStart));
		Assert.assertTrue(view.contains(atEnd));
	}

	/**
	 * A view does not contain the data it was made from, nor a view of the same allocation that
	 * extends one element past either of its ends, nor data in another allocation of the same size.
	 */
	@Test(timeout = 60000)
	public void doesNotContainDataOutsideRange() {
		PackedCollection root = new PackedCollection(shape(SIZE));
		PackedCollection view = root.range(new TraversalPolicy(16), 8);
		PackedCollection pastEnd = root.range(new TraversalPolicy(4), 21);
		PackedCollection beforeStart = root.range(new TraversalPolicy(4), 7);
		PackedCollection other = new PackedCollection(shape(SIZE));

		Assert.assertFalse(view.contains(root));
		Assert.assertFalse(view.contains(pastEnd));
		Assert.assertFalse(view.contains(beforeStart));
		Assert.assertFalse(root.contains(other));
		Assert.assertFalse(other.contains(view));
	}

	/**
	 * Ranges of the same allocation overlap when they share at least one element, in either order
	 * of comparison, and do not when they are adjacent.
	 */
	@Test(timeout = 60000)
	public void overlapsSharedElements() {
		PackedCollection root = new PackedCollection(shape(SIZE));
		PackedCollection first = root.range(new TraversalPolicy(8), 0);
		PackedCollection adjacent = root.range(new TraversalPolicy(8), 8);
		PackedCollection lastShared = root.range(new TraversalPolicy(8), 7);

		Assert.assertTrue(root.overlaps(first));
		Assert.assertTrue(first.overlaps(root));
		Assert.assertTrue(first.overlaps(lastShared));
		Assert.assertTrue(lastShared.overlaps(first));
		Assert.assertTrue(adjacent.overlaps(lastShared));
		Assert.assertFalse(first.overlaps(adjacent));
		Assert.assertFalse(adjacent.overlaps(first));
	}

	/**
	 * Data in different allocations never overlaps, even at the same offsets.
	 */
	@Test(timeout = 60000)
	public void doesNotOverlapOtherAllocation() {
		PackedCollection a = new PackedCollection(shape(SIZE));
		PackedCollection b = new PackedCollection(shape(SIZE));

		Assert.assertFalse(a.overlaps(b));
		Assert.assertFalse(a.range(new TraversalPolicy(4), 4).overlaps(b.range(new TraversalPolicy(4), 4)));
	}

	/**
	 * A view that repeats two stored values four times does not contain the values stored after
	 * those two, though it has more elements than the distance to them. It does contain itself and
	 * the views made from it, and the data it was made from contains it.
	 */
	@Test(timeout = 60000)
	public void repeatedViewContainsOnlyItsOwnViews() {
		PackedCollection root = new PackedCollection(shape(SIZE));
		PackedCollection stored = root.range(new TraversalPolicy(2), 0);
		PackedCollection repeated = new PackedCollection(shape(8), 0, stored, 0, new RepeatTraversalOrdering(2));

		Assert.assertFalse(repeated.contains(root.range(new TraversalPolicy(4), 2)));
		Assert.assertFalse(repeated.contains(root));
		Assert.assertTrue(repeated.contains(repeated));
		Assert.assertTrue(repeated.contains(repeated.range(new TraversalPolicy(4), 2)));
		Assert.assertTrue(stored.contains(repeated));
		Assert.assertTrue(root.contains(repeated));
		Assert.assertTrue(repeated.overlaps(stored));
		Assert.assertTrue(stored.overlaps(repeated));
	}

	/**
	 * A view that repeats two stored values four times occupies only those two values, although it has
	 * eight elements: it overlaps them, and not the values stored after them. A {@link MemoryRegionList}
	 * of the regions a computation reading the view touches gives the same answers, and asking whether
	 * it may touch some memory gives the same answer for that memory as for a list holding only it.
	 */
	@Test(timeout = 60000)
	public void repeatedViewOccupiesOnlyStoredValues() {
		PackedCollection root = new PackedCollection(shape(SIZE));
		PackedCollection stored = root.range(new TraversalPolicy(2), 0);
		PackedCollection after = root.range(new TraversalPolicy(4), 2);
		PackedCollection repeated = new PackedCollection(shape(8), 0, stored, 0, new RepeatTraversalOrdering(2));

		Assert.assertTrue(repeated.overlaps(stored));
		Assert.assertFalse(repeated.overlaps(after));
		Assert.assertFalse(after.overlaps(repeated));

		MemoryRegionList reads = MemoryRegionList.providers(Process.asProcess(cp(repeated).multiply(2.0)));
		Assert.assertTrue(reads.isComplete());
		Assert.assertTrue(reads.overlaps(stored));
		Assert.assertFalse(reads.overlaps(after));

		for (PackedCollection memory : new PackedCollection[] { stored, after, repeated }) {
			Assert.assertEquals(reads.mayTouch(MemoryRegionList.providers(Process.asProcess(cp(memory)))), reads.mayTouch(memory));
		}

		Assert.assertFalse(reads.mayTouch(after));
	}

	/**
	 * Two views that read the same memory through equal orderings contain each other and each other's
	 * views, although neither was made from the other. Views with different orderings do not.
	 */
	@Test(timeout = 60000)
	public void repeatedViewsWithSameElementsContainEachOther() {
		PackedCollection stored = new PackedCollection(shape(SIZE)).range(new TraversalPolicy(2), 0);
		RepeatTraversalOrdering order = new RepeatTraversalOrdering(2);
		PackedCollection first = new PackedCollection(shape(8), 0, stored, 0, order);
		PackedCollection second = new PackedCollection(shape(8), 0, stored, 0, order);
		PackedCollection other = new PackedCollection(shape(8), 0, stored, 0, new RepeatTraversalOrdering(1));

		Assert.assertTrue(first.hasSameElements(second));
		Assert.assertTrue(first.contains(second));
		Assert.assertTrue(second.contains(first));
		Assert.assertTrue(first.contains(second.range(new TraversalPolicy(4), 2)));
		Assert.assertFalse(other.contains(first));
	}

	/** Data that has been destroyed refers to no memory, so it shares none with anything. */
	@Test(timeout = 60000)
	public void destroyedDataSharesNoMemory() {
		PackedCollection a = new PackedCollection(shape(SIZE));
		PackedCollection b = new PackedCollection(shape(SIZE));
		a.destroy();
		b.destroy();

		Assert.assertFalse(a.overlaps(b));
		Assert.assertFalse(a.contains(b));
		Assert.assertFalse(new PackedCollection(shape(SIZE)).overlaps(a));
	}
}
