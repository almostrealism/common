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

import io.almostrealism.collect.DefaultTraversalOrdering;
import io.almostrealism.compute.Process;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.HardwareException;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.hardware.mem.MemorySharingRegime;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Tests {@link MemorySharingRegime} on operation lists built directly from assignments, with no
 * model or layer involved: the regime shares the transient memory of any operation whose steps
 * expose the memory they touch.
 */
public class MemorySharingRegimeTest extends TestSuiteBase implements AllocationTestFeatures {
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
	 * A retained operation with a step that hides memory may refer to buffers it cannot pin, so
	 * while it is retained another regime over an operation whose steps all expose their memory
	 * moves nothing; once the retaining regime is destroyed, that operation is shared again.
	 * A retained operation whose steps expose their memory does not have this effect.
	 */
	@Test(timeout = 60000)
	public void retainedOpaqueOperationBlocksSharing() {
		PackedCollection x = new PackedCollection(SIZE).randFill();
		PackedCollection a = transientCollection();
		PackedCollection b = transientCollection();
		PackedCollection c = transientCollection();
		OperationList list = disjointSequence(x, a, b, c);

		OperationList visible = new OperationList("visible");
		visible.add(a(p(new PackedCollection(SIZE)), cp(x).add(1.0)));
		MemorySharingRegime visibleRetainer = new MemorySharingRegime(visible);
		visibleRetainer.retain();
		Assert.assertFalse(visibleRetainer.isRetainingHiddenMemory());

		OperationList opaque = new OperationList("opaque");
		opaque.add(() -> () -> { });
		MemorySharingRegime opaqueRetainer = new MemorySharingRegime(opaque);
		try {
			opaqueRetainer.retain();
			Assert.assertTrue(opaqueRetainer.isRetainingHiddenMemory());

			MemorySharingRegime blocked = new MemorySharingRegime(list);
			try {
				Assert.assertFalse(blocked.establish());
				Assert.assertNotNull(blocked.getFallbackReason());
				Assert.assertTrue(blocked.getFallbackReason(), blocked.getFallbackReason().contains("retained"));
				Assert.assertEquals(0, blocked.getSharedCount());
				Assert.assertNull(a.getDelegate());
				Assert.assertNull(c.getDelegate());
				Assert.assertTrue(blocked.isPinning(a));
				Assert.assertFalse(blocked.isRetainingHiddenMemory());
			} finally {
				blocked.destroy();
			}
		} finally {
			opaqueRetainer.destroy();
		}

		Assert.assertFalse(opaqueRetainer.isRetainingHiddenMemory());
		opaqueRetainer.destroy();

		MemorySharingRegime shared = new MemorySharingRegime(list);
		try {
			Assert.assertTrue(shared.establish());
			Assert.assertTrue(shared.isShared(a));
			Assert.assertTrue(shared.isShared(c));
		} finally {
			shared.destroy();
			visibleRetainer.destroy();
		}
	}

	/**
	 * A regime that retains an operation hiding memory and is then dropped without being
	 * destroyed, as a compiled model whose owner never destroys it is, stops blocking sharing once
	 * it is collected: no regime can reach the operation any more, so it can never run again.
	 */
	@Test(timeout = 60000)
	public void abandonedOpaqueRetainerStopsBlockingSharing() {
		Assert.assertTrue(awaitAbandonedHiddenMemoryRetainers(30000));

		retainOpaqueOperation();
		Assert.assertTrue(MemorySharingRegime.isSharingBlockedByHiddenMemory());
		Assert.assertTrue("an abandoned retainer must stop blocking sharing once collected",
				awaitAbandonedHiddenMemoryRetainers(30000));

		PackedCollection x = new PackedCollection(SIZE).randFill();
		PackedCollection a = transientCollection();
		PackedCollection c = transientCollection();
		MemorySharingRegime shared = new MemorySharingRegime(disjointSequence(x, a, transientCollection(), c));
		try {
			Assert.assertTrue(shared.establish());
			Assert.assertTrue(shared.isShared(a));
			Assert.assertTrue(shared.isShared(c));
		} finally {
			shared.destroy();
		}
	}

	/**
	 * Retains an operation with a step that does not expose the memory it touches under a regime
	 * that is dropped without being destroyed.
	 */
	private void retainOpaqueOperation() {
		OperationList opaque = new OperationList("abandoned opaque");
		opaque.add(() -> () -> { });
		MemorySharingRegime abandoned = new MemorySharingRegime(opaque);
		abandoned.retain();
		Assert.assertTrue(abandoned.isRetainingHiddenMemory());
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
	 * the buffers, still transient, but moves none of them while the first is in use; destroying
	 * both removes the pins, and the buffers are shared again.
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
			Assert.assertTrue(a.isTransient());
			Assert.assertTrue(a.isPinned());
			Assert.assertTrue(c.isPinned());
			Assert.assertTrue(retained.isPinning(a));

			MemorySharingRegime second = new MemorySharingRegime(list);
			try {
				Assert.assertFalse(second.establish());
				Assert.assertEquals(3, second.getTransientCount());
				Assert.assertEquals(0, second.getSharedCount());
				Assert.assertNull(a.getDelegate());
				Assert.assertNull(c.getDelegate());
				Assert.assertTrue(second.isPinning(a));
				Assert.assertTrue(second.isPinning(c));
			} finally {
				second.destroy();
			}

			Assert.assertTrue("a regime's destruction must not remove another's pins", a.isPinned());
		} finally {
			retained.destroy();
		}

		Assert.assertFalse(a.isPinned());
		Assert.assertFalse(b.isPinned());
		Assert.assertFalse(c.isPinned());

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
	 * A buffer pinned by one live operation stays in place for every operation compiled against
	 * it while the first is in use: a regime that finds it pinned pins it too, so that when the
	 * first is destroyed the buffer is still held by the second, and a third regime cannot move
	 * memory the second refers to. Only once the last owner is destroyed is the buffer shared.
	 */
	@Test(timeout = 60000)
	public void pinIsHandedOffBetweenLiveOwners() {
		PackedCollection x = new PackedCollection(SIZE).randFill();
		PackedCollection a = transientCollection();
		PackedCollection b = transientCollection();
		PackedCollection c = transientCollection();
		OperationList list = disjointSequence(x, a, b, c);

		MemorySharingRegime first = new MemorySharingRegime(list);
		first.retain();

		MemorySharingRegime second = new MemorySharingRegime(list);
		try {
			second.retain();
			Assert.assertTrue(second.isPinning(a));
		} finally {
			first.destroy();
		}

		try {
			Assert.assertTrue("the second owner must still hold a pin", a.isPinned());
			Assert.assertTrue(c.isPinned());

			MemorySharingRegime third = new MemorySharingRegime(list);
			try {
				Assert.assertFalse(third.establish());
				Assert.assertNull(a.getDelegate());
				Assert.assertNull(c.getDelegate());
				Assert.assertFalse(a.isDestroyed());
			} finally {
				third.destroy();
			}
		} finally {
			second.destroy();
		}

		Assert.assertFalse(a.isPinned());

		MemorySharingRegime fourth = new MemorySharingRegime(list);
		try {
			Assert.assertTrue(fourth.establish());
			Assert.assertTrue(fourth.isShared(a));
		} finally {
			fourth.destroy();
		}
	}

	/**
	 * A buffer that another live operation pins after the analysis but before it is moved refuses
	 * the move. The regime leaves it in place with its own memory and pins it as well. The other
	 * tenant of its block is moved as usual and, though it occupies the block alone, it is
	 * counted and reported as shared, consistently with its memory belonging to the regime.
	 */
	@Test(timeout = 60000)
	public void bufferPinnedBeforeItIsMovedIsHeld() {
		PackedCollection x = new PackedCollection(SIZE).randFill();
		PackedCollection a = pinnedOnRelocation();
		PackedCollection b = transientCollection();
		PackedCollection c = transientCollection();
		OperationList list = disjointSequence(x, a, b, c);

		MemorySharingRegime regime = new MemorySharingRegime(list);
		try {
			Assert.assertTrue(regime.establish());
			Assert.assertEquals(3, regime.getTransientCount());
			Assert.assertEquals(1, regime.getSharedCount());
			Assert.assertNull(a.getDelegate());
			Assert.assertFalse(a.isDestroyed());
			Assert.assertTrue(regime.isPinning(a));
			Assert.assertFalse(regime.isShared(a));
			Assert.assertNotNull(c.getDelegate());
			Assert.assertTrue(regime.isShared(c));
			Assert.assertFalse(c.isPinned());
			Assert.assertEquals(regime.getTransientBytes(), regime.getOccupiedBytes());
			regime.verify();

			double[] values = x.toArray();
			list.get().run();
			double[] result = c.toArray();
			for (int i = 0; i < SIZE; i++) {
				Assert.assertEquals((values[i] * 2.0 + 1.0) * 3.0, result[i], 1e-5);
			}
		} finally {
			regime.destroy();
		}

		Assert.assertTrue("only the concurrent pin must remain", a.isPinned());
		a.unpin();
		Assert.assertFalse(a.isPinned());
		Assert.assertFalse(a.isDestroyed());
		Assert.assertTrue(c.isDestroyed());
	}

	/**
	 * When every tenant of a block is pinned by another live operation just before it is moved,
	 * no buffer moves onto the block, so the block is released at once: the regime shares nothing,
	 * holds no shared memory, and the memory its buffers occupy is exactly their own. Every buffer
	 * keeps its memory and its value, and the regime pins each of them.
	 */
	@Test(timeout = 60000)
	public void blockWithEveryTenantHeldIsReleased() {
		PackedCollection x = new PackedCollection(SIZE).randFill();
		PackedCollection a = pinnedOnRelocation();
		PackedCollection b = transientCollection();
		PackedCollection c = pinnedOnRelocation();
		OperationList list = disjointSequence(x, a, b, c);

		MemorySharingRegime regime = new MemorySharingRegime(list);
		try {
			Assert.assertFalse(regime.establish());
			Assert.assertNull(regime.getFallbackReason());
			Assert.assertEquals(3, regime.getTransientCount());
			Assert.assertEquals(0, regime.getSharedCount());
			Assert.assertEquals(0, regime.getSharedBytes());
			Assert.assertEquals(regime.getTransientBytes(), regime.getOccupiedBytes());

			for (PackedCollection buffer : new PackedCollection[] { a, b, c }) {
				Assert.assertNull(buffer.getDelegate());
				Assert.assertFalse(buffer.isDestroyed());
				Assert.assertFalse(regime.isShared(buffer));
				Assert.assertTrue(regime.isPinning(buffer));
			}

			double[] values = x.toArray();
			list.get().run();
			double[] first = a.toArray();
			double[] result = c.toArray();
			for (int i = 0; i < SIZE; i++) {
				Assert.assertEquals(values[i] * 2.0, first[i], 1e-5);
				Assert.assertEquals((values[i] * 2.0 + 1.0) * 3.0, result[i], 1e-5);
			}
		} finally {
			regime.destroy();
		}

		Assert.assertFalse(b.isPinned());
		Assert.assertTrue("only the concurrent pins must remain", a.isPinned() && c.isPinned());
		a.unpin();
		c.unpin();
		Assert.assertFalse(a.isDestroyed());
		Assert.assertFalse(c.isDestroyed());
	}

	/**
	 * When a buffer is moved onto other memory by another regime after the analysis but before
	 * this regime moves it, establishing fails, and the regime is released before the failure
	 * reaches the caller: the tenant of the same block that was already moved is left without
	 * memory, no shared memory is held, no pin remains and nothing is reported as shared.
	 */
	@Test(timeout = 60000)
	public void failedRelocationReleasesTheRegime() {
		PackedCollection x = new PackedCollection(SIZE).randFill();
		PackedCollection foreign = new PackedCollection(SIZE);
		PackedCollection a = transientCollection();
		PackedCollection b = transientCollection();
		PackedCollection c = new PackedCollection(SIZE) {
			@Override
			public synchronized void relocate(MemoryData target, int offset) {
				if (target != null && getDelegate() == null) super.relocate(foreign, 0);
				super.relocate(target, offset);
			}
		};
		c.setTransient(true);

		MemorySharingRegime regime = new MemorySharingRegime(disjointSequence(x, a, b, c));
		try {
			regime.establish();
			Assert.fail("a buffer moved by another regime before this one moves it must fail establishing");
		} catch (IllegalStateException e) {
			Assert.assertEquals(0, regime.getSharedCount());
			Assert.assertEquals(0, regime.getSharedBytes());
			Assert.assertEquals(0, regime.getTransientCount());
			Assert.assertFalse(regime.isShared(a));
			Assert.assertFalse(regime.isPinning(b));
			Assert.assertFalse(b.isPinned());
			Assert.assertFalse(b.isDestroyed());
			Assert.assertNull(a.getDelegate());
			Assert.assertTrue(a.isDestroyed());
			Assert.assertSame(foreign, c.getDelegate());
		} finally {
			regime.destroy();
		}
	}

	/**
	 * When relocating a buffer fails with an {@link Error} rather than an exception, such as an
	 * {@link OutOfMemoryError}, the regime is still released before the error reaches the
	 * caller: the tenant of the same block that was already moved is left without memory, no
	 * shared memory is held, no pin remains and nothing is reported as shared.
	 */
	@Test(timeout = 60000)
	public void relocationErrorReleasesTheRegime() {
		PackedCollection x = new PackedCollection(SIZE).randFill();
		PackedCollection a = transientCollection();
		PackedCollection b = transientCollection();
		PackedCollection c = new PackedCollection(SIZE) {
			@Override
			public synchronized void relocate(MemoryData target, int offset) {
				if (target != null) throw new OutOfMemoryError("simulated relocation failure");
				super.relocate(target, offset);
			}
		};
		c.setTransient(true);

		MemorySharingRegime regime = new MemorySharingRegime(disjointSequence(x, a, b, c));
		try {
			regime.establish();
			Assert.fail("an error while relocating a buffer must fail establishing");
		} catch (OutOfMemoryError e) {
			Assert.assertEquals("simulated relocation failure", e.getMessage());
			Assert.assertEquals(0, regime.getSharedCount());
			Assert.assertEquals(0, regime.getSharedBytes());
			Assert.assertEquals(0, regime.getTransientCount());
			Assert.assertFalse(regime.isShared(a));
			Assert.assertFalse(regime.isPinning(b));
			Assert.assertFalse(b.isPinned());
			Assert.assertFalse(b.isDestroyed());
			Assert.assertNull(a.getDelegate());
			Assert.assertTrue(a.isDestroyed());
			Assert.assertNull(c.getDelegate());
			Assert.assertFalse(c.isDestroyed());
		} finally {
			regime.destroy();
		}
	}

	/**
	 * Retaining is all or nothing: when another regime moves a buffer after it is checked and
	 * before it is pinned, the pins already placed on earlier buffers are removed before the
	 * failure is rethrown, so no buffer stays pinned by a regime that failed to retain.
	 */
	@Test(timeout = 60000)
	public void failedRetainReleasesItsPins() {
		PackedCollection x = new PackedCollection(SIZE).randFill();
		PackedCollection foreign = new PackedCollection(SIZE);
		PackedCollection a = transientCollection();
		PackedCollection b = transientCollection();
		PackedCollection c = movedOnPin(foreign);

		MemorySharingRegime regime = new MemorySharingRegime(disjointSequence(x, a, b, c));
		try {
			regime.retain();
			Assert.fail("a buffer moved by another regime before it is pinned must fail retaining");
		} catch (IllegalStateException e) {
			assertNoPins(regime, a, b, c);
			Assert.assertSame(foreign, c.getDelegate());
		} finally {
			regime.destroy();
		}

		MemorySharingRegime after = new MemorySharingRegime(disjointSequence(x, a, b, transientCollection()));
		try {
			Assert.assertTrue(after.establish());
			Assert.assertTrue(after.isShared(a));
		} finally {
			after.destroy();
		}
	}

	/**
	 * A regime that falls back because a step hides memory retains the buffers the steps expose,
	 * and that is all or nothing too: a buffer moved by another regime before it is pinned makes
	 * {@link MemorySharingRegime#establish()} fail with no pin left on the buffers before it.
	 */
	@Test(timeout = 60000)
	public void failedFallbackReleasesItsPins() {
		PackedCollection x = new PackedCollection(SIZE).randFill();
		PackedCollection foreign = new PackedCollection(SIZE);
		PackedCollection a = transientCollection();
		PackedCollection b = transientCollection();
		PackedCollection c = movedOnPin(foreign);

		OperationList list = new OperationList("opaque");
		list.add(a(p(a), cp(x).multiply(2.0)));
		list.add(() -> () -> { });
		list.add(a(p(b), cp(a).add(1.0)));
		list.add(a(p(c), cp(b).multiply(3.0)));

		MemorySharingRegime regime = new MemorySharingRegime(list);
		try {
			regime.establish();
			Assert.fail("a buffer moved by another regime before it is pinned must fail falling back");
		} catch (IllegalStateException e) {
			assertNoPins(regime, a, b, c);
			Assert.assertEquals(0, regime.getSharedCount());
			Assert.assertFalse(a.isDestroyed());
			Assert.assertFalse(b.isDestroyed());
		} finally {
			regime.destroy();
		}
	}

	/**
	 * Retaining an operation that hides memory is recorded before any of its buffers is pinned,
	 * so a regime that establishes sharing while those pins are being placed already falls back
	 * instead of moving buffers the hidden step may refer to.
	 */
	@Test(timeout = 60000)
	public void hiddenMemoryIsRecordedBeforePinning() {
		PackedCollection x = new PackedCollection(SIZE).randFill();
		OperationList other = disjointSequence(x, transientCollection(),
				transientCollection(), transientCollection());
		List<String> observed = new ArrayList<>();

		PackedCollection probe = new PackedCollection(SIZE) {
			@Override
			public synchronized void pin() {
				if (observed.isEmpty()) {
					MemorySharingRegime concurrent = new MemorySharingRegime(other);
					try {
						observed.add(concurrent.establish() ? "shared" : concurrent.getFallbackReason());
					} finally {
						concurrent.destroy();
					}
				}

				super.pin();
			}
		};
		probe.setTransient(true);

		OperationList opaque = new OperationList("opaque");
		opaque.add(a(p(probe), cp(x).multiply(2.0)));
		opaque.add(() -> () -> { });

		MemorySharingRegime retainer = new MemorySharingRegime(opaque);
		try {
			retainer.retain();
			Assert.assertTrue(retainer.isRetainingHiddenMemory());
			Assert.assertTrue(retainer.isPinning(probe));
			Assert.assertEquals(1, observed.size());
			Assert.assertTrue(observed.get(0), observed.get(0).contains("retained"));
		} finally {
			retainer.destroy();
		}
	}

	/**
	 * Retaining an operation that hides memory, when it fails part way, removes the record of the
	 * hidden memory along with its pins, so it does not keep every other regime from sharing.
	 */
	@Test(timeout = 60000)
	public void failedOpaqueRetainReleasesHiddenMemory() {
		PackedCollection x = new PackedCollection(SIZE).randFill();
		PackedCollection foreign = new PackedCollection(SIZE);
		PackedCollection a = transientCollection();
		PackedCollection c = movedOnPin(foreign);

		OperationList opaque = new OperationList("opaque");
		opaque.add(a(p(a), cp(x).multiply(2.0)));
		opaque.add(() -> () -> { });
		opaque.add(a(p(c), cp(a).add(1.0)));

		MemorySharingRegime regime = new MemorySharingRegime(opaque);
		try {
			regime.retain();
			Assert.fail("a buffer moved by another regime before it is pinned must fail retaining");
		} catch (IllegalStateException e) {
			Assert.assertFalse(regime.isRetainingHiddenMemory());
			assertNoPins(regime, a, c);
		} finally {
			regime.destroy();
		}

		PackedCollection b2 = transientCollection();
		PackedCollection a2 = transientCollection();
		PackedCollection c2 = transientCollection();
		MemorySharingRegime after = new MemorySharingRegime(disjointSequence(x, a2, b2, c2));
		try {
			Assert.assertTrue(after.establish());
			Assert.assertTrue(after.isShared(a2));
			Assert.assertTrue(after.isShared(c2));
		} finally {
			after.destroy();
		}
	}

	/**
	 * Asserts that neither the regime nor anything else pins any of the given buffers.
	 *
	 * @param regime  the regime that failed
	 * @param buffers the buffers its operation touches
	 */
	private static void assertNoPins(MemorySharingRegime regime, PackedCollection... buffers) {
		for (PackedCollection buffer : buffers) {
			Assert.assertFalse(regime.isPinning(buffer));
			Assert.assertFalse(buffer.isPinned());
		}
	}

	/**
	 * A transient buffer a regime does not move keeps the memory the compiled operation refers
	 * to, so the regime pins it: another regime over an operation that touches it leaves it in
	 * place, pinning it as well, until the first is destroyed. The buffers it moved are not
	 * pinned.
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
			Assert.assertTrue(b.isPinned());
			Assert.assertFalse(a.isPinned());

			PackedCollection d = transientCollection();
			OperationList other = new OperationList("other");
			other.add(a(p(b), cp(x).add(1.0)));
			other.add(Process.of(() -> () -> { }, p(x)));
			other.add(a(p(d), cp(x).add(2.0)));

			MemorySharingRegime second = new MemorySharingRegime(other);
			try {
				second.establish();
				Assert.assertEquals(2, second.getTransientCount());
				Assert.assertNull(b.getDelegate());
				Assert.assertTrue(second.isPinning(b));
			} finally {
				second.destroy();
			}

			Assert.assertTrue(b.isPinned());
		} finally {
			first.destroy();
		}

		Assert.assertFalse(b.isPinned());
		Assert.assertTrue(b.isTransient());
		Assert.assertFalse(b.isDestroyed());
	}

	/**
	 * Pins nest, removing a pin that was never placed is refused, and pinned memory cannot be
	 * relocated; pinning does not change whether memory is declared transient.
	 */
	@Test(timeout = 60000)
	public void pinsNest() {
		PackedCollection a = transientCollection();
		a.pin();
		a.pin();
		Assert.assertTrue(a.isPinned());
		Assert.assertTrue(a.isTransient());
		a.unpin();
		Assert.assertTrue(a.isPinned());
		a.unpin();
		Assert.assertFalse(a.isPinned());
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
		} catch (IllegalStateException e) {
			Assert.assertTrue(e.getMessage(), e.getMessage().contains("Pinned"));
			Assert.assertNull(a.getDelegate());
			Assert.assertFalse(a.isDestroyed());
		} finally {
			a.unpin();
		}
	}

	/**
	 * Memory that is already a view of other memory cannot be relocated onto a third, which would
	 * take it from the regime that placed it, but it can be left without memory; memory that is
	 * not declared transient cannot be relocated at all.
	 */
	@Test(timeout = 60000)
	public void relocationRequiresOwnMemory() {
		PackedCollection a = transientCollection();
		PackedCollection first = new PackedCollection(SIZE);
		PackedCollection second = new PackedCollection(SIZE);

		a.relocate(first, 0);
		Assert.assertSame(first, a.getDelegate());

		try {
			a.relocate(second, 0);
			Assert.fail("a view of other memory must not be relocated");
		} catch (IllegalStateException e) {
			Assert.assertSame(first, a.getDelegate());
		}

		a.relocate(null, 0);
		Assert.assertNull(a.getDelegate());
		Assert.assertTrue(a.isDestroyed());

		try {
			second.relocate(first, 0);
			Assert.fail("memory that is not transient must not be relocated");
		} catch (UnsupportedOperationException e) {
			Assert.assertNull(second.getDelegate());
		}
	}

	/**
	 * A target the memory does not fit within, by length or by offset, is refused before the
	 * memory is released, so the memory keeps its own storage and the values it held; a target it
	 * fits within exactly is then accepted.
	 */
	@Test(timeout = 60000)
	public void relocationOntoUndersizedTargetKeepsMemory() {
		PackedCollection a = transientCollection();
		a.fill(3.0, 4.0, 5.0, 6.0, 7.0, 8.0, 9.0, 10.0);

		PackedCollection small = new PackedCollection(SIZE - 1);
		PackedCollection exact = new PackedCollection(SIZE);

		try {
			a.relocate(small, 0);
			Assert.fail("memory must not be relocated onto a target shorter than it");
		} catch (HardwareException e) {
			Assert.assertTrue(e.getMessage(), e.getMessage().contains("beyond the length"));
		}

		try {
			a.relocate(exact, 1);
			Assert.fail("memory must not be relocated past the end of its target");
		} catch (HardwareException e) {
			Assert.assertTrue(e.getMessage(), e.getMessage().contains("beyond the length"));
		}

		Assert.assertNull(a.getDelegate());
		Assert.assertFalse(a.isDestroyed());
		Assert.assertTrue(a.isTransient());
		for (int i = 0; i < SIZE; i++) {
			Assert.assertEquals(3.0 + i, a.toDouble(i), 0.0);
		}

		a.relocate(exact, 0);
		Assert.assertSame(exact, a.getDelegate());
		Assert.assertEquals(0, a.getDelegateOffset());
		Assert.assertFalse(a.isDestroyed());
	}

	/**
	 * A negative offset is refused before the memory is released, even onto a target long enough
	 * that the offset and the length of the memory together still fit within it, so the memory
	 * keeps its own storage and the values it held.
	 */
	@Test(timeout = 60000)
	public void relocationAtNegativeOffsetKeepsMemory() {
		PackedCollection a = transientCollection();
		a.fill(3.0, 4.0, 5.0, 6.0, 7.0, 8.0, 9.0, 10.0);

		PackedCollection target = new PackedCollection(SIZE);

		for (int offset : new int[] { -1, Integer.MIN_VALUE }) {
			try {
				a.relocate(target, offset);
				Assert.fail("memory must not be relocated before the start of its target");
			} catch (HardwareException e) {
				Assert.assertTrue(e.getMessage(), e.getMessage().contains("out of bounds"));
			}

			Assert.assertNull(a.getDelegate());
			Assert.assertFalse(a.isDestroyed());
			Assert.assertTrue(a.isTransient());
		}

		for (int i = 0; i < SIZE; i++) {
			Assert.assertEquals(3.0 + i, a.toDouble(i), 0.0);
		}
	}

	/**
	 * Memory given a delegate ordering with no delegate is refused relocation before anything
	 * changes, whether onto a shorter target, a target it fits or none, because the move would
	 * discard the ordering; it keeps its own memory and the values it held.
	 */
	@Test(timeout = 60000)
	public void relocationOfOrderedMemoryIsRefused() {
		PackedCollection a = transientCollection();
		a.fill(3.0, 4.0, 5.0, 6.0, 7.0, 8.0, 9.0, 10.0);

		a.setDelegate(null, 0, new DefaultTraversalOrdering(SIZE - 1));

		MemoryData[] targets = { new PackedCollection(SIZE - 1), new PackedCollection(SIZE), null };

		for (MemoryData target : targets) {
			try {
				a.relocate(target, 0);
				Assert.fail("memory read through a delegate ordering must not be relocated");
			} catch (IllegalStateException e) {
				Assert.assertTrue(e.getMessage(), e.getMessage().contains("delegate ordering"));
			}

			Assert.assertNull(a.getDelegate());
			Assert.assertFalse(a.isDestroyed());
			Assert.assertTrue(a.isTransient());
		}

		for (int i = 0; i < SIZE; i++) {
			Assert.assertEquals(3.0 + i, a.toDouble(i), 0.0);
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
	 * Creates a transient collection of {@link #SIZE} elements that is pinned, as if by another
	 * live operation, just before it would be moved onto other memory, so that it refuses the move.
	 *
	 * @return the collection
	 */
	private PackedCollection pinnedOnRelocation() {
		PackedCollection collection = new PackedCollection(SIZE) {
			@Override
			public synchronized void relocate(MemoryData target, int offset) {
				if (target != null && !isPinned()) pin();
				super.relocate(target, offset);
			}
		};
		collection.setTransient(true);
		return collection;
	}

	/**
	 * Creates a transient collection of {@link #SIZE} elements that another regime moves onto the
	 * given memory just before it is first pinned, as when a concurrent relocation races with
	 * the pin.
	 *
	 * @param foreign the memory the collection is moved onto
	 * @return the collection
	 */
	private PackedCollection movedOnPin(PackedCollection foreign) {
		PackedCollection collection = new PackedCollection(SIZE) {
			@Override
			public synchronized void pin() {
				if (getDelegate() == null && !isPinned()) relocate(foreign, 0);
				super.pin();
			}
		};
		collection.setTransient(true);
		return collection;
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
