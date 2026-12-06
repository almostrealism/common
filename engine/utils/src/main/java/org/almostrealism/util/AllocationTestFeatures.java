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
import io.almostrealism.code.MemoryProvider;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.mem.HardwareMemoryProvider;
import org.almostrealism.hardware.mem.MemorySharingRegime;
import org.junit.Assert;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Test support for measuring how much native memory the configured backends hold, so that a
 * test can assert that repeating an operation does not accumulate allocations.
 *
 * <p>Every reading sums {@link HardwareMemoryProvider#getAllocatedMemory()} over the distinct
 * memory providers of every configured {@link DataContext}; a provider shared by several
 * contexts is counted once. Readings are taken without requesting a garbage collection: memory
 * an operation allocates for its own use is expected to be released deterministically, so a
 * test that needed the collector to pass would be hiding exactly the defect it checks for.</p>
 *
 * <p>{@link #awaitAbandonedHiddenMemoryRetainers(long)} is the exception: it requests collection
 * on purpose, because it waits for other code to drop compiled operations without destroying them,
 * which only the collector can observe.</p>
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
		List<HardwareMemoryProvider<?>> providers = accountingMemoryProviders();
		Assert.assertFalse("No memory provider of the configured backends accounts for its allocations",
				providers.isEmpty());
		return providers.stream().mapToLong(HardwareMemoryProvider::getAllocatedMemory).sum();
	}

	/**
	 * The bytes of {@link #allocatedMemory()} that hold the given data: the backing memory of
	 * each distinct root among them that currently lives on an accounting memory provider. Data
	 * held elsewhere, such as a file mapping a kernel has not yet moved to a device, counts for
	 * nothing, and memory shared by several of them is counted once.
	 *
	 * @param data the data whose memory is measured, such as the weights of a model
	 * @return the allocated bytes holding {@code data}
	 */
	default long allocatedMemoryOf(Collection<? extends MemoryData> data) {
		List<HardwareMemoryProvider<?>> providers = accountingMemoryProviders();
		Set<MemoryData> roots = Collections.newSetFromMap(new IdentityHashMap<>());
		long bytes = 0;

		for (MemoryData value : data) {
			MemoryData root = value.getRootDelegate();
			if (root.getMem() == null || !roots.add(root)) continue;

			MemoryProvider<?> provider = root.getMem().getProvider();
			if (providers.contains(provider)) {
				bytes += (long) root.getDelegatedLength() * provider.getNumberSize();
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
		long deadline = System.currentTimeMillis() + timeoutMillis;
		long allocated = allocatedMemory();

		while (allocated > limit && System.currentTimeMillis() < deadline) {
			try {
				Thread.sleep(20);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				break;
			}

			allocated = allocatedMemory();
		}

		return allocated;
	}

	/**
	 * Waits until no regime that retains an operation hiding memory blocks memory sharing
	 * ({@link MemorySharingRegime#isSharingBlockedByHiddenMemory()}), requesting garbage collection
	 * while it waits. A test that compiles a model with memory sharing calls this first, because
	 * earlier code in the same JVM may have dropped such a compiled model without destroying it,
	 * and that model blocks sharing until it is collected. A regime that is still reachable keeps
	 * blocking, and this returns {@code false} once the timeout passes.
	 *
	 * @param timeoutMillis the longest time to wait, in milliseconds
	 * @return true when sharing is no longer blocked
	 */
	default boolean awaitAbandonedHiddenMemoryRetainers(long timeoutMillis) {
		long deadline = System.currentTimeMillis() + timeoutMillis;

		while (MemorySharingRegime.isSharingBlockedByHiddenMemory() && System.currentTimeMillis() < deadline) {
			System.gc();

			try {
				Thread.sleep(20);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				break;
			}
		}

		return !MemorySharingRegime.isSharingBlockedByHiddenMemory();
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
		Set<MemoryProvider<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
		List<HardwareMemoryProvider<?>> providers = new ArrayList<>();

		for (DataContext<MemoryData> context : Hardware.getLocalHardware().getAllDataContexts()) {
			for (MemoryProvider<?> provider : context.getMemoryProviders()) {
				if (provider instanceof HardwareMemoryProvider && seen.add(provider)) {
					providers.add((HardwareMemoryProvider<?>) provider);
				}
			}
		}

		return providers;
	}
}
