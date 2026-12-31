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
import org.almostrealism.hardware.mem.RAM;
import org.junit.Assert;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.ToLongFunction;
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
		return sumOverAccountingProviders(HardwareMemoryProvider::getAllocatedMemory);
	}

	/**
	 * The sum of {@link HardwareMemoryProvider#getPeakAllocatedMemory()} over every accounting
	 * memory provider of the configured backends: the most each has held since its peak was
	 * last {@link #resetPeakAllocatedMemory() reset}. With a single accounting provider this is
	 * the exact peak of {@link #allocatedMemory()}; with several it is an upper bound, since
	 * their peaks need not have occurred at the same moment.
	 *
	 * @return the summed peak allocated bytes
	 * @throws AssertionError if no configured memory provider accounts for its allocations
	 */
	default long peakAllocatedMemory() {
		return sumOverAccountingProviders(HardwareMemoryProvider::getPeakAllocatedMemory);
	}

	/**
	 * Sums a reading over every accounting memory provider of the configured backends.
	 *
	 * @param reading the bytes to read from each provider
	 * @return the sum of the readings
	 * @throws AssertionError if no configured memory provider accounts for its allocations
	 */
	private long sumOverAccountingProviders(ToLongFunction<HardwareMemoryProvider<?>> reading) {
		List<HardwareMemoryProvider<?>> providers = accountingMemoryProviders();
		Assert.assertFalse("No memory provider of the configured backends accounts for its allocations",
				providers.isEmpty());
		return providers.stream().mapToLong(reading).sum();
	}

	/**
	 * Starts a new peak measurement on every accounting memory provider of the configured
	 * backends: each provider's peak becomes what it holds now (see
	 * {@link HardwareMemoryProvider#resetPeakAllocatedMemory()}), so a following
	 * {@link #peakAllocatedMemory()} reports the most held from this point on.
	 */
	default void resetPeakAllocatedMemory() {
		accountingMemoryProviders().forEach(HardwareMemoryProvider::resetPeakAllocatedMemory);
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
	 */
	default long allocatedMemoryOf(Collection<? extends MemoryData> data) {
		List<HardwareMemoryProvider<?>> providers = accountingMemoryProviders();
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
