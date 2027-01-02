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

import org.junit.Assert;
import org.junit.Test;

import java.util.concurrent.atomic.AtomicLong;

/**
 * {@link HardwareMemoryProvider} returns the bytes it reserved for a block exactly when the
 * block stops existing, whichever step of an allocation or release its backend fails.
 *
 * <p>Like {@link HardwareMemoryProviderLeaseTest}, this needs no real hardware and does not
 * extend {@code TestSuiteBase}. The same contract is checked against the real backends in the
 * engine layer; the failures here are ones a real backend cannot be made to produce.</p>
 */
public class HardwareMemoryProviderAccountingTest {

	/** The ceiling of the providers under test. */
	private static final long MAX = 1000;

	/** The bytes are already reserved while the backend is creating the block. */
	@Test(timeout = 30000)
	public void bytesAreReservedBeforeTheBackendIsAsked() {
		SimulatedMemoryProvider provider = new SimulatedMemoryProvider(MAX);
		provider.onCreate = () -> Assert.assertEquals(400, provider.getAllocatedMemory());

		RAM block = provider.allocate(400);
		Assert.assertEquals(400, provider.getAllocatedMemory());
		Assert.assertEquals(400, block.getSize());
	}

	/**
	 * An allocation whose backend fails holds nothing afterwards, though the bytes it had
	 * reserved while trying remain visible in the peak.
	 */
	@Test(timeout = 30000)
	public void failedCreationReturnsTheBytes() {
		for (Throwable failure : new Throwable[] {
				new IllegalStateException("simulated"), new OutOfMemoryError("simulated") }) {
			SimulatedMemoryProvider provider = new SimulatedMemoryProvider(MAX);
			provider.onCreate = () -> {
				if (failure instanceof Error) throw (Error) failure;
				throw (RuntimeException) failure;
			};

			Assert.assertSame(failure, Assert.assertThrows(Throwable.class, () -> provider.allocate(400)));
			Assert.assertEquals(0, provider.getAllocatedMemory());
			Assert.assertEquals(400, provider.getPeakAllocatedMemory());
			Assert.assertEquals(0, provider.getAllocatedCount());
		}
	}

	/**
	 * When the reference a block would be freed through cannot be built, the backend's block still
	 * exists, so its bytes stay counted rather than being returned for another allocation to use.
	 */
	@Test(timeout = 30000)
	public void blockWithoutReferenceStaysCounted() {
		OutOfMemoryError failure = new OutOfMemoryError("simulated");
		SimulatedMemoryProvider provider = new SimulatedMemoryProvider(MAX) {
			@Override
			protected NativeRef<RAM> nativeRef(RAM ram) { throw failure; }
		};

		Assert.assertSame(failure, Assert.assertThrows(Throwable.class, () -> provider.allocate(400)));
		Assert.assertEquals(0, provider.freed.get());
		Assert.assertEquals(400, provider.getAllocatedMemory());
	}

	/** A block that is not the size reserved for it is refused, freed, and leaves nothing counted. */
	@Test(timeout = 30000)
	public void blockOfAnotherSizeIsRefused() {
		SimulatedMemoryProvider provider = new SimulatedMemoryProvider(MAX);
		provider.excess = 1;

		Assert.assertThrows(IllegalStateException.class, () -> provider.allocate(400));
		Assert.assertEquals(1, provider.freed.get());
		Assert.assertEquals(0, provider.getAllocatedMemory());
		Assert.assertEquals(0, provider.getAllocatedCount());
	}

	/**
	 * A refused block that the backend fails to free is still allocated, so it stays tracked and
	 * counted at the size it has, until the collector finds it and freeing it succeeds. The
	 * failure to free it is attached to the refusal the caller receives.
	 */
	@Test(timeout = 60000)
	public void refusedBlockThatCannotBeFreedIsReleasedLater() throws InterruptedException {
		SimulatedMemoryProvider provider = new SimulatedMemoryProvider(MAX);
		AtomicLong countedWhenRetried = new AtomicLong(-1);
		provider.excess = 1;
		provider.onFree = () -> {
			provider.onFree = () -> countedWhenRetried.set(provider.getAllocatedMemory());
			throw new IllegalStateException("simulated");
		};

		IllegalStateException refusal =
				Assert.assertThrows(IllegalStateException.class, () -> provider.allocate(400));
		Assert.assertEquals(1, refusal.getSuppressed().length);
		Assert.assertEquals("simulated", refusal.getSuppressed()[0].getMessage());

		while (provider.freed.get() == 0 || provider.getAllocatedCount() != 0) {
			System.gc();
			Thread.sleep(10);
		}

		Assert.assertEquals("The block must be counted until it is freed", 401, countedWhenRetried.get());
		Assert.assertEquals(1, provider.freed.get());
		Assert.assertEquals(0, provider.getAllocatedMemory());
	}

	/** A block created while the provider is destroyed is refused, freed, and leaves nothing counted. */
	@Test(timeout = 30000)
	public void blockCreatedDuringDestroyIsRefused() {
		SimulatedMemoryProvider provider = new SimulatedMemoryProvider(MAX);
		provider.onCreate = provider::destroy;

		Assert.assertThrows(IllegalStateException.class, () -> provider.allocate(400));
		Assert.assertEquals(1, provider.freed.get());
		Assert.assertEquals(0, provider.getAllocatedMemory());
	}

	/**
	 * A release whose backend fails leaves the block allocated and counted, and releasing it
	 * again once the backend recovers returns its bytes once.
	 */
	@Test(timeout = 30000)
	public void failedReleaseKeepsTheBytes() {
		SimulatedMemoryProvider provider = new SimulatedMemoryProvider(MAX);
		RAM block = provider.allocate(400);

		provider.onFree = () -> {
			throw new IllegalStateException("simulated");
		};
		Assert.assertThrows(IllegalStateException.class, () -> provider.deallocate(400, block));
		Assert.assertEquals(400, provider.getAllocatedMemory());

		provider.onFree = () -> { };
		provider.deallocate(400, block);
		Assert.assertEquals(0, provider.getAllocatedMemory());
		Assert.assertEquals(1, provider.freed.get());
	}

	/**
	 * Releasing a block again after its backend has freed it does nothing, even though such a
	 * block cannot report its address, and its bytes are returned only once.
	 */
	@Test(timeout = 30000)
	public void releasingAFreedBlockAgainDoesNothing() {
		SimulatedMemoryProvider provider = new SimulatedMemoryProvider(MAX);
		RAM held = provider.allocate(300);
		RAM block = provider.allocate(400);

		provider.deallocate(400, block);
		Assert.assertFalse(block.isActive());
		Assert.assertTrue(provider.isReleased(block));

		provider.deallocate(400, block);
		Assert.assertEquals(1, provider.freed.get());
		Assert.assertEquals(300, provider.getAllocatedMemory());
		Assert.assertEquals(1, provider.getAllocatedCount());

		provider.deallocate(300, held);
		Assert.assertEquals(0, provider.getAllocatedMemory());
	}

	/**
	 * {@link HardwareMemoryProvider#getAllocatedMemory(java.util.function.Predicate)} sums the
	 * bytes of exactly the live blocks its filter selects, and a released block no longer counts.
	 */
	@Test(timeout = 30000)
	public void filteredAllocatedMemoryCountsMatchingLiveBlocks() {
		SimulatedMemoryProvider provider = new SimulatedMemoryProvider(MAX);
		Assert.assertEquals(0, provider.getAllocatedMemory(ref -> true));

		RAM small = provider.allocate(300);
		RAM large = provider.allocate(400);
		Assert.assertEquals(700, provider.getAllocatedMemory(ref -> true));
		Assert.assertEquals(0, provider.getAllocatedMemory(ref -> false));
		Assert.assertEquals(400, provider.getAllocatedMemory(ref -> ref.getSize() > 300));
		Assert.assertEquals(300, provider.getAllocatedMemory(ref -> ref.getSize() <= 300));

		provider.deallocate(400, large);
		Assert.assertEquals(300, provider.getAllocatedMemory(ref -> true));
		Assert.assertEquals(0, provider.getAllocatedMemory(ref -> ref.getSize() > 300));

		provider.deallocate(300, small);
		Assert.assertEquals(0, provider.getAllocatedMemory(ref -> true));
	}

	/** Blocks retained past {@link HardwareMemoryProvider#destroy()} count until they are released. */
	@Test(timeout = 30000)
	public void retainedBlocksCountAfterDestroy() {
		SimulatedMemoryProvider provider = new SimulatedMemoryProvider(MAX);
		RAM block = provider.allocate(400);

		provider.destroy();
		Assert.assertEquals(400, provider.getAllocatedMemory());

		provider.deallocate(400, block);
		Assert.assertEquals(0, provider.getAllocatedMemory());
	}
}
