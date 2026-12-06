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

import io.almostrealism.code.Memory;
import io.almostrealism.code.MemoryProvider;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Verifies the contract of {@link org.almostrealism.hardware.mem.MemoryDataAdapter#evict()} and
 * {@link org.almostrealism.hardware.mem.MemoryDataAdapter#restore()} directly on collections:
 * eviction releases the backing memory and marks the data restorable, restoration allocates
 * memory of the same length that is usable again, and the documented no-op cases (a view, data
 * that is not evicted, data destroyed after eviction) leave the data as it was.
 */
public class MemoryDataEvictionTest extends TestSuiteBase {
	/** Elements in each collection. */
	private static final int SIZE = 64;

	/**
	 * Evicting releases the memory, and restoring allocates fresh memory of the same length that
	 * can be written and read again.
	 */
	@Test(timeout = 60000)
	public void evictReleasesAndRestoreReallocates() {
		PackedCollection data = new PackedCollection(shape(SIZE));

		try {
			data.fill(1.5);
			Memory before = data.getMem();
			assertNotNull(before);
			assertFalse(data.isEvicted());

			data.evict();
			assertTrue(data.isEvicted());
			Assert.assertNull(data.getMem());

			data.restore();
			assertFalse(data.isEvicted());
			assertNotNull(data.getMem());
			assertEquals(SIZE, data.getMemLength());

			data.fill(2.5);
			assertEquals(2.5, data.toDouble(0));
			assertEquals(2.5, data.toDouble(SIZE - 1));
		} finally {
			data.destroy();
		}
	}

	/**
	 * Evicting data that is already evicted changes nothing, and a single restore makes it usable.
	 */
	@Test(timeout = 60000)
	public void repeatedEvictNeedsOneRestore() {
		PackedCollection data = new PackedCollection(shape(SIZE));

		try {
			data.evict();
			data.evict();
			assertTrue(data.isEvicted());
			Assert.assertNull(data.getMem());

			data.restore();
			assertFalse(data.isEvicted());
			data.fill(3.0);
			assertEquals(3.0, data.toDouble(SIZE / 2));
		} finally {
			data.destroy();
		}
	}

	/**
	 * Restoring data that was never evicted leaves its memory and contents as they were.
	 */
	@Test(timeout = 60000)
	public void restoreWithoutEvictIsNoOp() {
		PackedCollection data = new PackedCollection(shape(SIZE));

		try {
			data.fill(4.0);
			Memory before = data.getMem();

			data.restore();
			Assert.assertSame(before, data.getMem());
			assertFalse(data.isEvicted());
			assertEquals(4.0, data.toDouble(SIZE - 1));
		} finally {
			data.destroy();
		}
	}

	/**
	 * Evicting a view of other data does nothing: the view keeps reading the memory of the data
	 * it is a view of, which stays allocated.
	 */
	@Test(timeout = 60000)
	public void evictOnViewIsNoOp() {
		PackedCollection data = new PackedCollection(shape(SIZE));

		try {
			data.fill(5.0);
			PackedCollection view = data.range(shape(SIZE / 2), SIZE / 4);

			view.evict();
			assertFalse(view.isEvicted());
			assertFalse(data.isEvicted());
			assertNotNull(data.getMem());
			Assert.assertSame(data.getMem(), view.getMem());
			assertEquals(5.0, view.toDouble(0));
		} finally {
			data.destroy();
		}
	}

	/**
	 * Destroying evicted data clears the eviction, so a later restore does not allocate memory
	 * for data that has been destroyed.
	 */
	@Test(timeout = 60000)
	public void destroyClearsEviction() {
		PackedCollection data = new PackedCollection(shape(SIZE));

		data.evict();
		assertTrue(data.isEvicted());

		data.destroy();
		assertFalse(data.isEvicted());

		data.restore();
		assertFalse(data.isEvicted());
		Assert.assertNull(data.getMem());
	}

	/**
	 * Reassigning evicted data ends the eviction, so a later restore keeps the reassigned memory
	 * rather than replacing it with a fresh allocation.
	 */
	@Test(timeout = 60000)
	public void reassignClearsEviction() {
		PackedCollection data = new PackedCollection(shape(SIZE));

		try {
			MemoryProvider<?> provider = data.getMem().getProvider();
			data.evict();
			assertTrue(data.isEvicted());

			Memory assigned = provider.allocate(SIZE);
			data.reassign(assigned);
			assertFalse(data.isEvicted());
			Assert.assertSame(assigned, data.getMem());

			data.restore();
			Assert.assertSame(assigned, data.getMem());
			data.fill(6.0);
			assertEquals(6.0, data.toDouble(SIZE - 1));
		} finally {
			data.destroy();
		}
	}

	/**
	 * A buffer released by two owners, as a heap stage and a consumer that adopted the release
	 * both release an output allocated for one request, is destroyed once: the second destroy,
	 * whether it runs after the first or alongside it on another thread, finds no memory to
	 * return, throws nothing, and leaves the data destroyed.
	 *
	 * @throws InterruptedException if the test thread is interrupted while joining
	 */
	@Test(timeout = 60000)
	public void destroyByTwoOwnersReleasesOnce() throws InterruptedException {
		PackedCollection sequential = new PackedCollection(shape(SIZE));
		sequential.destroy();
		sequential.destroy();
		Assert.assertNull(sequential.getMem());
		assertTrue(sequential.isDestroyed());

		for (int i = 0; i < 64; i++) {
			PackedCollection shared = new PackedCollection(shape(SIZE));
			AtomicReference<Throwable> failure = new AtomicReference<>();
			CountDownLatch start = new CountDownLatch(1);

			Runnable owner = () -> {
				try {
					start.await();
					shared.destroy();
				} catch (Throwable t) {
					failure.compareAndSet(null, t);
				}
			};

			Thread heap = new Thread(owner);
			Thread consumer = new Thread(owner);
			heap.start();
			consumer.start();
			start.countDown();
			heap.join(10000);
			consumer.join(10000);

			Assert.assertNull("destroying from two owners must not fail", failure.get());
			Assert.assertNull(shared.getMem());
			assertTrue(shared.isDestroyed());
		}
	}
}
