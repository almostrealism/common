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

package org.almostrealism.hardware.test;

import io.almostrealism.compute.Process;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.hardware.mem.MemorySharingRegime;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests {@link MemorySharingRegime} on operation lists built directly from assignments, with no
 * model or layer involved: the regime shares the transient memory of any operation whose steps
 * expose the memory they touch.
 */
public class MemorySharingRegimeTest extends TestSuiteBase {
	/** The length of each collection. */
	private static final int SIZE = 8;

	/**
	 * In a sequence of steps, two transient buffers whose intervals do not overlap share memory
	 * and the result is that of the same sequence without sharing; a transient buffer read and
	 * overwritten by one step keeps its value from pass to pass and its own memory; memory that
	 * is not declared transient is never moved.
	 */
	@Test(timeout = 60000)
	public void sharesBuffersWithDisjointIntervals() {
		PackedCollection x = new PackedCollection(SIZE).randFill();
		double[] values = x.toArray();

		PackedCollection a = transientCollection();
		PackedCollection b = transientCollection();
		PackedCollection c = transientCollection();
		PackedCollection accumulator = transientCollection();
		PackedCollection out = new PackedCollection(SIZE);

		OperationList list = new OperationList("sequence");
		list.add(a(p(a), cp(x).multiply(2.0)));
		list.add(Process.of(() -> () -> { }, p(x)));
		list.add(a(p(b), cp(a).add(1.0)));
		list.add(a(p(c), cp(b).multiply(3.0)));
		list.add(a(p(out), cp(c).subtract(cp(x))));
		list.add(a(p(accumulator), cp(accumulator).add(cp(x))));
		Assert.assertFalse(list.isUniformComputation());

		MemorySharingRegime regime = new MemorySharingRegime(list);
		try {
			Assert.assertTrue(regime.establish());
			Assert.assertNull(regime.getFallbackReason());
			regime.verify();

			Assert.assertEquals(4, regime.getTransientCount());
			Assert.assertEquals(2, regime.getSharedCount());
			Assert.assertTrue(regime.isShared(a));
			Assert.assertTrue(regime.isShared(c));
			Assert.assertFalse(regime.isShared(b));
			Assert.assertFalse(regime.isShared(accumulator));
			Assert.assertFalse(regime.isShared(out));
			Assert.assertSame(a.getMem(), c.getMem());
			Assert.assertNull(out.getDelegate());
			Assert.assertTrue(regime.getOccupiedBytes() < regime.getTransientBytes());

			Runnable run = list.get();
			run.run();
			run.run();

			double[] result = out.toArray();
			double[] accumulated = accumulator.toArray();
			for (int i = 0; i < SIZE; i++) {
				Assert.assertEquals((values[i] * 2.0 + 1.0) * 3.0 - values[i], result[i], 1e-5);
				Assert.assertEquals(2.0 * values[i], accumulated[i], 1e-5);
			}
		} finally {
			regime.destroy();
		}

		Assert.assertTrue(a.isDestroyed());
		Assert.assertTrue(c.isDestroyed());
		Assert.assertFalse(b.isDestroyed());
		Assert.assertFalse(accumulator.isDestroyed());
		Assert.assertEquals(0, regime.getSharedBytes());
	}

	/**
	 * A transient buffer only part of which is written by the first step that touches it keeps
	 * the rest of its values from pass to pass, so it is not shared.
	 */
	@Test(timeout = 60000)
	public void partiallyWrittenBufferIsNotShared() {
		PackedCollection x = new PackedCollection(SIZE).randFill();
		PackedCollection partial = transientCollection();
		PackedCollection a = transientCollection();
		PackedCollection b = transientCollection();

		OperationList list = new OperationList("partial");
		list.add(a(subset(shape(SIZE / 2), p(partial), 0), subset(shape(SIZE / 2), cp(x), 0).multiply(2.0)));
		list.add(Process.of(() -> () -> { }, p(x)));
		list.add(a(p(a), cp(partial).add(1.0)));
		list.add(Process.of(() -> () -> { }, p(x)));
		list.add(a(p(b), cp(x).add(1.0)));

		MemorySharingRegime regime = new MemorySharingRegime(list);
		try {
			regime.establish();
			Assert.assertFalse(regime.isShared(partial));
		} finally {
			regime.destroy();
		}
	}

	/**
	 * A step that does not expose the memory it touches makes the regime share nothing, rather
	 * than guess that the step touches nothing.
	 */
	@Test(timeout = 60000)
	public void opaqueStepFallsBack() {
		PackedCollection x = new PackedCollection(SIZE).randFill();
		PackedCollection a = transientCollection();
		PackedCollection b = transientCollection();
		PackedCollection c = transientCollection();

		OperationList list = new OperationList("opaque");
		list.add(a(p(a), cp(x).multiply(2.0)));
		list.add(() -> () -> { });
		list.add(a(p(b), cp(a).add(1.0)));
		list.add(a(p(c), cp(b).multiply(3.0)));

		MemorySharingRegime regime = new MemorySharingRegime(list);
		try {
			Assert.assertFalse(regime.establish());
			Assert.assertNotNull(regime.getFallbackReason());
			Assert.assertEquals(0, regime.getSharedCount());
			Assert.assertNull(a.getDelegate());
			Assert.assertNull(c.getDelegate());
		} finally {
			regime.destroy();
		}
	}

	/**
	 * Memory already shared under one regime cannot be analysed by another, since a second
	 * assignment of the same memory could overlap the first.
	 */
	@Test(timeout = 60000)
	public void memorySharedUnderAnotherRegimeIsRefused() {
		PackedCollection x = new PackedCollection(SIZE).randFill();
		PackedCollection a = transientCollection();
		PackedCollection b = transientCollection();
		PackedCollection c = transientCollection();

		OperationList list = new OperationList("first");
		list.add(a(p(a), cp(x).multiply(2.0)));
		list.add(Process.of(() -> () -> { }, p(x)));
		list.add(a(p(b), cp(a).add(1.0)));
		list.add(a(p(c), cp(b).multiply(3.0)));

		MemorySharingRegime first = new MemorySharingRegime(list);
		try {
			Assert.assertTrue(first.establish());

			OperationList second = new OperationList("second");
			second.add(a(p(c), cp(x).add(1.0)));
			try {
				new MemorySharingRegime(second).establish();
				Assert.fail("memory shared under another regime must be refused");
			} catch (IllegalStateException e) {
				Assert.assertTrue(e.getMessage(), e.getMessage().contains("another memory sharing regime"));
			}
		} finally {
			first.destroy();
		}
	}

	/**
	 * A regime that {@link MemorySharingRegime#retain() retains} the memory of an operation pins
	 * every transient buffer it touches, so that a second regime over the same operation finds
	 * nothing to share while the first is in use; destroying the first removes the pins, and the
	 * buffers are shared again.
	 */
	@Test(timeout = 60000)
	public void retainedMemoryIsNotSharedUntilReleased() {
		PackedCollection x = new PackedCollection(SIZE).randFill();
		PackedCollection a = transientCollection();
		PackedCollection b = transientCollection();
		PackedCollection c = transientCollection();
		OperationList list = disjointSequence(x, a, b, c);

		MemorySharingRegime retained = new MemorySharingRegime(list);
		retained.retain();
		try {
			Assert.assertFalse(a.isTransient());
			Assert.assertFalse(c.isTransient());

			MemorySharingRegime second = new MemorySharingRegime(list);
			try {
				Assert.assertFalse(second.establish());
				Assert.assertEquals(0, second.getTransientCount());
				Assert.assertNull(a.getDelegate());
				Assert.assertNull(c.getDelegate());
			} finally {
				second.destroy();
			}

			Assert.assertFalse("a regime that shared nothing must not remove another's pins", a.isTransient());
		} finally {
			retained.destroy();
		}

		Assert.assertTrue(a.isTransient());
		Assert.assertTrue(b.isTransient());
		Assert.assertTrue(c.isTransient());

		MemorySharingRegime third = new MemorySharingRegime(list);
		try {
			Assert.assertTrue(third.establish());
			Assert.assertTrue(third.isShared(a));
			Assert.assertTrue(third.isShared(c));
		} finally {
			third.destroy();
		}
	}

	/**
	 * A transient buffer a regime does not move keeps the memory the compiled operation refers
	 * to, so the regime pins it: another regime over an operation that touches it leaves it in
	 * place until the first is destroyed. The buffers it moved are not pinned.
	 */
	@Test(timeout = 60000)
	public void unsharedBufferIsPinnedByItsRegime() {
		PackedCollection x = new PackedCollection(SIZE).randFill();
		PackedCollection a = transientCollection();
		PackedCollection b = transientCollection();
		PackedCollection c = transientCollection();

		MemorySharingRegime first = new MemorySharingRegime(disjointSequence(x, a, b, c));
		try {
			Assert.assertTrue(first.establish());
			Assert.assertFalse(first.isShared(b));
			Assert.assertFalse(b.isTransient());
			Assert.assertTrue(a.isTransient());

			PackedCollection d = transientCollection();
			OperationList other = new OperationList("other");
			other.add(a(p(b), cp(x).add(1.0)));
			other.add(Process.of(() -> () -> { }, p(x)));
			other.add(a(p(d), cp(x).add(2.0)));

			MemorySharingRegime second = new MemorySharingRegime(other);
			try {
				second.establish();
				Assert.assertEquals(1, second.getTransientCount());
				Assert.assertNull(b.getDelegate());
			} finally {
				second.destroy();
			}
		} finally {
			first.destroy();
		}

		Assert.assertTrue(b.isTransient());
		Assert.assertFalse(b.isDestroyed());
	}

	/** Pins nest, and removing a pin that was never placed is refused. */
	@Test(timeout = 60000)
	public void pinsNest() {
		PackedCollection a = transientCollection();
		a.pin();
		a.pin();
		Assert.assertFalse(a.isTransient());
		a.unpin();
		Assert.assertFalse(a.isTransient());
		a.unpin();
		Assert.assertTrue(a.isTransient());

		try {
			a.unpin();
			Assert.fail("removing a pin that was never placed must throw");
		} catch (IllegalStateException e) {
			Assert.assertTrue(e.getMessage(), e.getMessage().contains("not pinned"));
		}

		a.pin();
		try {
			a.relocate(new PackedCollection(SIZE), 0);
			Assert.fail("pinned memory must not be relocated");
		} catch (UnsupportedOperationException e) {
			Assert.assertNull(a.getDelegate());
		} finally {
			a.unpin();
		}
	}

	/**
	 * Builds a sequence of steps in which {@code a} and {@code c} are live over intervals that do
	 * not overlap, separated by a host step, and {@code b} is live over both.
	 *
	 * @param x the input
	 * @param a the first transient buffer
	 * @param b the transient buffer read by the last step
	 * @param c the second transient buffer
	 * @return the list
	 */
	private OperationList disjointSequence(PackedCollection x, PackedCollection a,
										   PackedCollection b, PackedCollection c) {
		OperationList list = new OperationList("disjoint");
		list.add(a(p(a), cp(x).multiply(2.0)));
		list.add(Process.of(() -> () -> { }, p(x)));
		list.add(a(p(b), cp(a).add(1.0)));
		list.add(a(p(c), cp(b).multiply(3.0)));
		return list;
	}

	/**
	 * Creates a collection of {@link #SIZE} elements declared transient.
	 *
	 * @return the collection
	 */
	private PackedCollection transientCollection() {
		PackedCollection collection = new PackedCollection(SIZE);
		collection.setTransient(true);
		return collection;
	}
}
