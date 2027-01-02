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

package org.almostrealism.util;

import io.almostrealism.code.DataContext;
import io.almostrealism.code.Memory;
import io.almostrealism.code.MemoryProvider;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.mem.HardwareMemoryProvider;
import org.almostrealism.hardware.mem.NativeRef;
import org.almostrealism.hardware.mem.RAM;
import org.almostrealism.hardware.mem.ReleaseOrigin;
import org.junit.Assert;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.LongPredicate;
import java.util.function.LongSupplier;
import java.util.function.ToLongFunction;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Test support for measuring how much native memory the configured backends hold, so that a
 * test can assert that repeating an operation does not accumulate allocations.
 *
 * <p>Every reading sums {@link HardwareMemoryProvider#getAllocatedMemory()} over the distinct
 * memory providers of every configured {@link DataContext}; a provider shared by several
 * contexts is counted once. Readings are taken without requesting a garbage collection: memory
 * an operation allocates for its own use is expected to be released deterministically, so a
 * test that needed the collector to pass would be hiding exactly the defect it checks for.</p>
 */
public interface AllocationTestFeatures {

	/**
	 * The bytes currently allocated by every memory provider of the configured backends that
	 * accounts for its allocations.
	 *
	 * @return the allocated bytes
	 * @throws AssertionError if no configured memory provider accounts for its allocations
	 */
	default long allocatedMemory() {
		return accountedBytes(HardwareMemoryProvider::getAllocatedMemory);
	}

	/**
	 * The high-water mark of {@link #allocatedMemory()} since the last
	 * {@link #resetPeakAllocatedMemory()}: the sum of the
	 * {@link HardwareMemoryProvider#getPeakAllocatedMemory() marks} of every accounting memory
	 * provider. Each provider raises its mark on every allocation, so unlike a sample of
	 * {@link #allocatedMemory()} this cannot miss a buffer that was allocated and released
	 * between two readings. With several providers the marks need not have been reached at the
	 * same moment, so the sum is an upper bound on the most they held together.
	 *
	 * @return the peak allocated bytes
	 * @throws AssertionError if no configured memory provider accounts for its allocations
	 */
	default long peakAllocatedMemory() {
		return accountedBytes(HardwareMemoryProvider::getPeakAllocatedMemory);
	}

	/**
	 * The sum of {@code reading} over every accounting memory provider, such as
	 * {@link HardwareMemoryProvider#getAllocatedMemory()}, failing unless some configured
	 * memory provider accounts for its allocations, so that a reading of 0 bytes cannot pass
	 * for a measurement.
	 *
	 * @param reading the bytes to read from each provider
	 * @return the sum of the readings
	 * @throws AssertionError if no configured memory provider accounts for its allocations
	 */
	private long accountedBytes(ToLongFunction<HardwareMemoryProvider<?>> reading) {
		return requireAccountingMemoryProviders().stream().mapToLong(reading).sum();
	}

	/**
	 * The {@link #accountingMemoryProviders() accounting memory providers}, failing when there
	 * are none, so that a measurement taken on a backend that does not account for its
	 * allocations fails instead of reading as if nothing were allocated.
	 *
	 * @return the providers, which are never empty
	 * @throws AssertionError if no configured memory provider accounts for its allocations
	 */
	private List<HardwareMemoryProvider<?>> requireAccountingMemoryProviders() {
		List<HardwareMemoryProvider<?>> providers = accountingMemoryProviders();
		Assert.assertFalse("No memory provider of the configured backends accounts for its allocations",
				providers.isEmpty());
		return providers;
	}

	/**
	 * Restarts the high-water mark of every accounting memory provider from what it holds now,
	 * so that {@link #peakAllocatedMemory()} measures only the operation that follows.
	 *
	 * @throws AssertionError if no configured memory provider accounts for its allocations
	 */
	default void resetPeakAllocatedMemory() {
		requireAccountingMemoryProviders().forEach(HardwareMemoryProvider::resetPeakAllocatedMemory);
	}

	/**
	 * The bytes of {@link #allocatedMemory()} that hold the given data: the {@linkplain RAM#getSize()
	 * size} each accounting memory provider counts for the backing block of each distinct root
	 * among them that currently lives on one. Data
	 * held elsewhere, such as a file mapping a kernel has not yet moved to a device, counts for
	 * nothing, and memory shared by several of them is counted once.
	 *
	 * @param data the data whose memory is measured, such as the weights of a model
	 * @return the allocated bytes holding {@code data}
	 * @throws AssertionError if no configured memory provider accounts for its allocations
	 */
	default long allocatedMemoryOf(Collection<? extends MemoryData> data) {
		List<HardwareMemoryProvider<?>> providers = requireAccountingMemoryProviders();
		Set<MemoryData> roots = Collections.newSetFromMap(new IdentityHashMap<>());
		long bytes = 0;

		for (MemoryData value : data) {
			MemoryData root = value.getRootDelegate();
			if (root.getMem() == null || !roots.add(root)) continue;

			if (root.getMem() instanceof RAM block && providers.contains(block.getProvider())) {
				bytes += block.getSize();
			}
		}

		return bytes;
	}

	/**
	 * Reads {@link #allocatedMemory()} until it is at most {@code limit} or {@code timeoutMillis}
	 * have passed. A buffer is released when the work reading it completes, which a completion
	 * callback may report a moment after the evaluation that waited for that work has returned,
	 * so a single reading taken immediately can include releases that are already due.
	 *
	 * @param limit         the reading that ends the wait early
	 * @param timeoutMillis the longest time to keep reading, in milliseconds
	 * @return the last reading
	 */
	default long settledAllocatedMemory(long limit, long timeoutMillis) {
		return settled(this::allocatedMemory, limit, timeoutMillis);
	}

	/**
	 * The blocks every accounting memory provider currently holds, identified by reference: a
	 * baseline for {@link #allocatedSince(Set)}. Unlike a reading of {@link #allocatedMemory()},
	 * it is not disturbed by memory that earlier work releases while the measured work runs.
	 *
	 * @return the blocks allocated now
	 * @throws AssertionError if no configured memory provider accounts for its allocations, so
	 *                        that an empty baseline and a reading of 0 bytes since it cannot pass
	 *                        for a measurement
	 */
	default Set<NativeRef<?>> allocatedBlocks() {
		Set<NativeRef<?>> blocks = Collections.newSetFromMap(new IdentityHashMap<>());
		requireAccountingMemoryProviders().forEach(provider -> blocks.addAll(provider.getAllocated()));
		return blocks;
	}

	/**
	 * The blocks allocated since {@code baseline} was taken and not yet released, whichever of
	 * the baseline's own blocks have been released in the meantime.
	 *
	 * @param baseline the blocks allocated before the work, from {@link #allocatedBlocks()}
	 * @return the allocated blocks that are not in {@code baseline}
	 */
	default Set<NativeRef<?>> blocksSince(Set<NativeRef<?>> baseline) {
		Set<NativeRef<?>> blocks = allocatedBlocks();
		blocks.removeIf(baseline::contains);
		return blocks;
	}

	/**
	 * The {@link #blocksSince(Set) blocks allocated since} {@code baseline} whose size is accepted.
	 *
	 * @param baseline the blocks allocated before the work, from {@link #allocatedBlocks()}
	 * @param size     accepts the sizes to include, in bytes
	 * @return the allocated blocks of those sizes that are not in {@code baseline}
	 */
	default Set<NativeRef<?>> blocksSince(Set<NativeRef<?>> baseline, LongPredicate size) {
		Set<NativeRef<?>> blocks = blocksSince(baseline);
		blocks.removeIf(block -> !size.test(block.getSize()));
		return blocks;
	}

	/**
	 * The bytes held by the {@link #blocksSince(Set) blocks allocated since} {@code baseline} was
	 * taken: the memory the work done since then still holds.
	 *
	 * @param baseline the blocks allocated before the work, from {@link #allocatedBlocks()}
	 * @return the bytes held by the blocks that are not in {@code baseline}
	 */
	default long allocatedSince(Set<NativeRef<?>> baseline) {
		return blocksSince(baseline).stream().mapToLong(NativeRef::getSize).sum();
	}

	/**
	 * Reads {@link #allocatedSince(Set)} until it is at most {@code limit} or
	 * {@code timeoutMillis} have passed, for the reason {@link #settledAllocatedMemory} waits.
	 * Garbage collection may run during the wait and release memory of its own accord, so a block
	 * held when the wait begins that the collector reclaims during it
	 * ({@link ReleaseOrigin#COLLECTED}) was leaked rather than released, and its bytes are still
	 * counted: the wait for asynchronous releases cannot hide a leak.
	 *
	 * @param baseline      the blocks allocated before the work, from {@link #allocatedBlocks()}
	 * @param limit         the reading that ends the wait early
	 * @param timeoutMillis the longest time to keep reading, in milliseconds
	 * @return the last reading
	 */
	default long settledAllocatedSince(Set<NativeRef<?>> baseline, long limit, long timeoutMillis) {
		return settled(unreleasedSince(baseline, size -> true, NativeRef::getSize), limit, timeoutMillis);
	}

	/**
	 * Counts the {@link #blocksSince(Set, LongPredicate) blocks allocated since} {@code baseline}
	 * whose size is accepted, until there are at most {@code limit} of them or {@code timeoutMillis} have
	 * passed, for the reason {@link #settledAllocatedMemory} waits. The sizes accepted are those an
	 * owner must release, so a block the garbage collector reclaims during the wait is still
	 * counted, as {@link #settledAllocatedSince} counts its bytes.
	 *
	 * @param baseline      the blocks allocated before the work, from {@link #allocatedBlocks()}
	 * @param size          accepts the sizes to count, in bytes
	 * @param limit         the count that ends the wait early
	 * @param timeoutMillis the longest time to keep counting, in milliseconds
	 * @return the last count
	 */
	default long settledBlocksSince(Set<NativeRef<?>> baseline, LongPredicate size,
									long limit, long timeoutMillis) {
		return settled(unreleasedSince(baseline, size, block -> 1), limit, timeoutMillis);
	}

	/**
	 * A reading, for {@link #settled}, of the blocks allocated since {@code baseline} that no owner
	 * has released: those still allocated, and those held when this method is called that the
	 * garbage collector has reclaimed since.
	 *
	 * @param baseline the blocks allocated before the work, from {@link #allocatedBlocks()}
	 * @param size     accepts the sizes to include, in bytes
	 * @param measure  what each block adds to the reading
	 * @return the reading
	 */
	private LongSupplier unreleasedSince(Set<NativeRef<?>> baseline, LongPredicate size,
										 ToLongFunction<NativeRef<?>> measure) {
		Set<NativeRef<?>> held = blocksSince(baseline, size);
		return () -> Stream.concat(blocksSince(baseline, size).stream(),
						held.stream().filter(block -> block.getFreedBy() == ReleaseOrigin.COLLECTED))
				.mapToLong(measure).sum();
	}

	/**
	 * Takes {@code reading} until it is at most {@code limit} or {@code timeoutMillis} have passed.
	 *
	 * @param reading       the reading to take
	 * @param limit         the reading that ends the wait early
	 * @param timeoutMillis the longest time to keep reading, in milliseconds
	 * @return the last reading
	 */
	private static long settled(LongSupplier reading, long limit, long timeoutMillis) {
		long deadline = System.currentTimeMillis() + timeoutMillis;
		long allocated = reading.getAsLong();

		while (allocated > limit && System.currentTimeMillis() < deadline) {
			try {
				Thread.sleep(20);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				break;
			}

			allocated = reading.getAsLong();
		}

		return allocated;
	}

	/**
	 * Describes the largest allocation sites of every accounting memory provider, for a failure
	 * message. Sites are recorded only when {@code AR_HARDWARE_ALLOCATION_TRACE_FRAMES} is set.
	 *
	 * @param sites the most allocation sites to list per provider
	 * @return the description
	 */
	default String describeAllocatedMemory(int sites) {
		return accountingMemoryProviders().stream()
				.map(provider -> provider.getName() + ": " + provider.describeAllocations(sites))
				.collect(Collectors.joining("\n"));
	}

	/**
	 * The distinct memory providers of the configured backends that account for their
	 * allocations.
	 *
	 * @return the providers
	 */
	default List<HardwareMemoryProvider<?>> accountingMemoryProviders() {
		List<HardwareMemoryProvider<?>> providers = new ArrayList<>();

		for (MemoryProvider<?> provider : memoryProviders()) {
			if (provider instanceof HardwareMemoryProvider) {
				providers.add((HardwareMemoryProvider<?>) provider);
			}
		}

		return providers;
	}

	/**
	 * The distinct memory providers of every configured {@link DataContext}, whether or not
	 * they account for their allocations; a provider shared by several contexts is listed once.
	 *
	 * @return the providers
	 */
	default List<MemoryProvider<? extends Memory>> memoryProviders() {
		Set<MemoryProvider<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
		List<MemoryProvider<? extends Memory>> providers = new ArrayList<>();

		for (DataContext<MemoryData> context : Hardware.getLocalHardware().getAllDataContexts()) {
			context.getMemoryProviders().stream().filter(seen::add).forEach(providers::add);
		}

		return providers;
	}
}
