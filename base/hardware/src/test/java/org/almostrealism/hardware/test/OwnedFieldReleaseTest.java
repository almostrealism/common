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

import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Owned;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.relation.Provider;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.OperationListRunner;
import org.almostrealism.hardware.kernel.KernelSeriesCache;
import org.almostrealism.hardware.mem.Bytes;
import org.almostrealism.hardware.mem.Heap;
import org.almostrealism.hardware.mem.MemoryDataArgumentMap;
import org.almostrealism.hardware.mem.MemoryDataCacheManager;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * Verifies, for each class of this module whose {@link Owned} fields replaced hand-written
 * release code, that destroying the owner releases the memory it owns exactly once, in the order
 * the class requires, and leaves memory it was given by a caller usable.
 *
 * <p>Unlike most tests in this project, this one does not extend {@code TestSuiteBase}:
 * that class lives in the engine layer, which sits above this module.</p>
 */
public class OwnedFieldReleaseTest {

	/** A buffer that records each time it is destroyed in a shared log. */
	private static final class LoggedBytes extends Bytes {
		/** The log every buffer of one test appends its name to when destroyed. */
		private final List<String> log;
		/** The name recorded in the log. */
		private final String name;
		/** The number of times this buffer has been destroyed. */
		private int destroyed;

		/**
		 * Allocates the buffer.
		 *
		 * @param length the number of elements
		 * @param log    the shared destroy log
		 * @param name   the name recorded in the log
		 */
		LoggedBytes(int length, List<String> log, String name) {
			super(length);
			this.log = log;
			this.name = name;
		}

		/** Records the destroy, then frees the memory. */
		@Override
		public void destroy() {
			destroyed++;
			log.add(name);
			super.destroy();
		}
	}

	/** A runnable that records each time it is destroyed. */
	private static final class LoggedRunnable implements Runnable, Supplier<Object>, Destroyable {
		/** The log every resource of one test appends its name to when destroyed. */
		private final List<String> log;
		/** The name recorded in the log. */
		private final String name;
		/** The number of times this runnable has been destroyed. */
		private int destroyed;

		/**
		 * Creates the runnable.
		 *
		 * @param log  the shared destroy log
		 * @param name the name recorded in the log
		 */
		LoggedRunnable(List<String> log, String name) {
			this.log = log;
			this.name = name;
		}

		@Override
		public void run() { }

		@Override
		public Object get() { return this; }

		@Override
		public void destroy() {
			destroyed++;
			log.add(name);
		}
	}

	/** A cache manager that exposes its backing block, so a test can observe its release. */
	private static final class ObservedCacheManager extends MemoryDataCacheManager {
		/**
		 * Creates a cache of {@code maxEntries} entries of {@code entrySize} elements.
		 *
		 * @param maxEntries the number of entries
		 * @param entrySize  the elements per entry
		 */
		ObservedCacheManager(int maxEntries, int entrySize) {
			super(maxEntries, entrySize, data -> null);
		}

		/**
		 * Returns the backing block, allocating it if it has not been allocated yet.
		 *
		 * @return the backing block
		 */
		Bytes block() { return getData(); }
	}

	/**
	 * Destroying a {@link MemoryDataCacheManager} releases the block it allocated, and a second
	 * destroy releases nothing further.
	 */
	@Test(timeout = 30000)
	public void cacheManagerReleasesItsBlock() {
		ObservedCacheManager manager = new ObservedCacheManager(2, 4);
		manager.setValue(1, new double[] { 1, 2, 3, 4 });
		Bytes block = manager.block();
		Assert.assertFalse(block.isDestroyed());

		manager.destroy();
		Assert.assertTrue("the block the cache allocated is released", block.isDestroyed());

		manager.destroy();
		Assert.assertTrue(block.isDestroyed());
	}

	/**
	 * Destroying a {@link KernelSeriesCache} releases the cache manager it was given sole
	 * responsibility for, and with it the manager's block.
	 */
	@Test(timeout = 30000)
	public void seriesCacheReleasesItsCacheManager() {
		ObservedCacheManager manager = new ObservedCacheManager(2, 4);
		manager.setValue(0, new double[] { 4, 3, 2, 1 });
		Bytes block = manager.block();

		KernelSeriesCache cache = new KernelSeriesCache(
				new OperationMetadata("ownedFieldReleaseTest", "ownedFieldReleaseTest"), 4, true, manager);
		cache.destroy();
		Assert.assertTrue("the cache manager's block is released", block.isDestroyed());

		cache.destroy();
	}

	/**
	 * Leaving a {@link Heap} stage releases its backing block and then everything registered with
	 * it, dependent operations before created memory, each once; memory allocated outside the
	 * stage stays usable, and destroying the heap releases its root block.
	 */
	@Test(timeout = 30000)
	public void heapStageReleasesBlockAndDependencies() {
		List<String> log = new ArrayList<>();
		LoggedBytes created = new LoggedBytes(4, log, "created");
		LoggedRunnable operation = new LoggedRunnable(log, "operation");
		Bytes outside = new Bytes(4);
		outside.setMem(0, 7.0);

		Heap heap = new Heap(64, 32);
		Bytes root = heap.getStage().getBytes();
		List<Bytes> stageBlock = new ArrayList<>();

		try {
			heap.use(() -> Heap.stage(() -> {
				stageBlock.add(Heap.getDefault().getStage().getBytes());
				Heap.addCreatedMemory(created);
				Heap.addOperation(operation);
			}));

			Assert.assertTrue("the stage's block is released", stageBlock.get(0).isDestroyed());
			Assert.assertEquals(List.of("operation", "created"), log);
			Assert.assertEquals(1, operation.destroyed);
			Assert.assertEquals(1, created.destroyed);
			Assert.assertTrue(created.isDestroyed());

			Assert.assertFalse("the root block outlives the stage", root.isDestroyed());
			Assert.assertFalse("memory allocated outside the stage is not released", outside.isDestroyed());
			Assert.assertEquals(7.0, outside.toDouble(0), 0.0);
		} finally {
			heap.destroy();
			outside.destroy();
		}

		Assert.assertTrue("destroying the heap releases the root block", root.isDestroyed());
		Assert.assertEquals("nothing registered with the stage is released again", 2, log.size());
	}

	/**
	 * Destroying an {@link OperationListRunner} releases each member it was handed that is
	 * {@link Destroyable}, once, skips members that are not, and a second destroy releases
	 * nothing further.
	 */
	@Test(timeout = 30000)
	public void runnerReleasesItsMembers() {
		List<String> log = new ArrayList<>();
		LoggedRunnable first = new LoggedRunnable(log, "first");
		LoggedRunnable second = new LoggedRunnable(log, "second");
		Runnable plain = () -> { };

		OperationListRunner runner = new OperationListRunner(new OperationMetadata("runner", "runner"),
				new ArrayList<>(List.of(first, plain, second)), null, null);
		runner.destroy();
		Assert.assertEquals(List.of("first", "second"), log);

		runner.destroy();
		Assert.assertEquals(1, first.destroyed);
		Assert.assertEquals(1, second.destroyed);
	}

	/**
	 * Destroying a {@link MemoryDataArgumentMap} releases the aggregate buffer it created, once,
	 * and leaves the argument folded into that buffer, which a caller supplied, usable.
	 */
	@Test(timeout = 30000)
	public void argumentMapReleasesItsAggregate() {
		List<String> log = new ArrayList<>();
		List<LoggedBytes> aggregates = new ArrayList<>();
		MemoryDataArgumentMap map = MemoryDataArgumentMap.create(null, length -> {
			LoggedBytes aggregate = new LoggedBytes(length, log, "aggregate");
			aggregates.add(aggregate);
			return aggregate;
		});

		Bytes input = new Bytes(4);
		input.setMem(0, 3.0);

		try {
			Supplier<Provider<MemoryData>> argument = () -> new Provider<>(input);
			Assert.assertNotNull(map.get((Supplier) argument));
			Assert.assertTrue("the input is folded into the aggregate", map.hasReplacements());
			Assert.assertNotNull(map.getAggregateSupplier().get());
			Assert.assertEquals(1, aggregates.size());

			map.destroy();
			Assert.assertTrue("the aggregate the map created is released", aggregates.get(0).isDestroyed());

			map.destroy();
			Assert.assertEquals("a second destroy releases nothing further", List.of("aggregate"), log);

			Assert.assertFalse("the folded input is not released", input.isDestroyed());
			Assert.assertEquals(3.0, input.toDouble(0), 0.0);
		} finally {
			input.destroy();
		}
	}
}
