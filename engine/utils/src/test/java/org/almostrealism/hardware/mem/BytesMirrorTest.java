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

import io.almostrealism.code.Memory;
import io.almostrealism.code.MemoryProvider;
import io.almostrealism.collect.TraversalOrdering;
import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.ExplicitIndexTraversalOrdering;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.jvm.JVMMemoryProvider;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests that a {@link BytesMirror} presents the current backing memory of its source, follows
 * the source when it moves, moves the source when it is itself moved, and never frees the
 * source's memory.
 */
public class BytesMirrorTest extends TestSuiteBase {

	/** Length of the source collections. */
	private static final int SIZE = 6;

	/**
	 * A mirror spans the source's stored elements at the source's offset, and reads the values
	 * stored there.
	 */
	@Test(timeout = 30000)
	public void mirrorsSourceRegion() {
		try (PackedCollection owner = new PackedCollection(SIZE)) {
			owner.fill(1.0, 2.0, 3.0, 4.0, 5.0, 6.0);
			PackedCollection range = new PackedCollection(shape(3), 0, owner, 2);

			BytesMirror mirror = new BytesMirror(range);
			Assert.assertSame(range, mirror.getSource());
			Assert.assertSame(owner.getMem(), mirror.getMem());
			Assert.assertEquals(2, mirror.getOffset());
			Assert.assertEquals(3, mirror.getMemLength());
			Assert.assertNull(mirror.getDelegate());
			Assert.assertEquals(3.0, mirror.toDouble(0), 0.0);
			Assert.assertEquals(5.0, mirror.toDouble(2), 0.0);
		}
	}

	/**
	 * Reallocating the source after the mirror is created leaves the mirror reading the
	 * source's new memory, including values written to it after the move.
	 */
	@Test(timeout = 30000)
	public void followsReallocatedSource() {
		JVMMemoryProvider jvm = new JVMMemoryProvider();

		try (PackedCollection owner = new PackedCollection(SIZE)) {
			owner.fill(1.0, 2.0, 3.0, 4.0, 5.0, 6.0);
			BytesMirror mirror = new BytesMirror(owner);
			Memory before = owner.getMem();

			owner.reallocate(jvm);
			owner.setMem(4, 50.0);

			Assert.assertNotSame(before, owner.getMem());
			Assert.assertSame(owner.getMem(), mirror.getMem());
			Assert.assertSame(jvm, mirror.getMem().getProvider());
			Assert.assertEquals(50.0, mirror.toDouble(4), 0.0);
			Assert.assertEquals(6.0, mirror.toDouble(5), 0.0);
		}
	}

	/**
	 * Moving the mirror moves its source, so values written through the mirror afterwards
	 * reach the source rather than a copy only the mirror holds.
	 */
	@Test(timeout = 30000)
	public void reallocatingMirrorMovesSource() {
		JVMMemoryProvider jvm = new JVMMemoryProvider();

		try (PackedCollection owner = new PackedCollection(SIZE)) {
			owner.fill(1.0, 2.0, 3.0, 4.0, 5.0, 6.0);
			MemoryProvider<?> original = owner.getMem().getProvider();
			BytesMirror mirror = new BytesMirror(owner);

			mirror.reallocate(jvm);
			Assert.assertSame(jvm, owner.getMem().getProvider());
			Assert.assertSame(owner.getMem(), mirror.getMem());

			mirror.setMem(0, 10.0);
			Assert.assertEquals(10.0, owner.toDouble(0), 0.0);

			mirror.reassign(original.reallocate(owner.getMem(), 0, SIZE));
			Assert.assertSame(original, owner.getMem().getProvider());
			Assert.assertEquals(10.0, owner.toDouble(0), 0.0);
			Assert.assertEquals(6.0, mirror.toDouble(5), 0.0);
		}
	}

	/** A mirror does not own the memory it presents: destroying it leaves the source readable. */
	@Test(timeout = 30000)
	public void mirrorDoesNotOwnSourceMemory() {
		try (PackedCollection owner = new PackedCollection(SIZE)) {
			owner.fill(7.0);
			BytesMirror mirror = new BytesMirror(owner);
			Assert.assertFalse(mirror.ownsMemory(owner.getMem()));

			mirror.destroy();
			Assert.assertEquals(7.0, owner.toDouble(SIZE - 1), 0.0);
		}
	}

	/** An ordered root stores its own elements, so it can be mirrored. */
	@Test(timeout = 30000)
	public void mirrorsOrderedRoot() {
		try (PackedCollection root = orderedRoot()) {
			Assert.assertFalse(root.hasInheritedOrdering());
			Assert.assertSame(root, new BytesMirror(root).getSource());
		}
	}

	/**
	 * A regular view that reads its memory through the ordering of its delegate has no
	 * contiguous region of its own, so it cannot be mirrored.
	 */
	@Test(timeout = 30000, expected = IllegalArgumentException.class)
	public void refusesViewOfOrderedDelegate() {
		try (PackedCollection root = orderedRoot()) {
			PackedCollection view = new PackedCollection(shape(4), 0, root, 0);
			Assert.assertTrue(view.hasInheritedOrdering());
			new BytesMirror(view);
		}
	}

	/**
	 * Creates a four-element collection that reads its own memory through a permutation.
	 *
	 * @return the ordered root
	 */
	private PackedCollection orderedRoot() {
		TraversalOrdering order = new ExplicitIndexTraversalOrdering(pack(2, 0, 3, 1));
		return new PackedCollection(new TraversalPolicy(order, 4));
	}
}
