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

import io.almostrealism.code.Memory;
import io.almostrealism.code.MemoryProvider;
import io.almostrealism.code.Precision;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.jvm.JVMMemoryProvider;
import org.almostrealism.nio.NativeMemoryProvider;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Every memory provider honours the documented contract that new memory reads as zero, including
 * a block a driver hands back after another buffer of the same size released it with other
 * contents. The reproduction does not rely on a fresh block happening to be clean: it fills a set
 * of buffers with a non-zero value, releases them, allocates the same number at the same size
 * again (the allocation pattern most likely to receive the released blocks back), and reads every
 * element. It is run on every provider of every configured backend, so on the OpenCL lane it
 * covers {@code CLMemoryProvider}, and on explicit JVM and direct-buffer providers.
 */
public class NewMemoryReadsZeroTest extends TestSuiteBase implements AllocationTestFeatures {
	/** How many buffers are dirtied, released and allocated again in each round. */
	private static final int BUFFERS = 8;

	/** How many rounds of dirtying and reallocating are run for each size. */
	private static final int ROUNDS = 3;

	/** Element counts of the buffers: smaller than a page, and several megabytes. */
	private static final int[] SIZES = { 1000, 1 << 20 };

	/** The value written into buffers before they are released. */
	private static final double DIRTY = 7.0;

	/** Size of the buffers whose allocation time is measured, in bytes. */
	private static final long TIMED_BYTES = 64L * 1024 * 1024;

	/** How many buffers are allocated to measure the allocation time. */
	private static final int TIMED_ALLOCATIONS = 5;

	/** A new collection allocated from the configured backend reads as zero after a dirty one is released. */
	@Test(timeout = 120000)
	public void newCollectionReadsZero() {
		for (int size : SIZES) {
			for (int round = 0; round < ROUNDS; round++) {
				List<PackedCollection> dirty = new ArrayList<>();
				for (int i = 0; i < BUFFERS; i++) {
					PackedCollection c = new PackedCollection(size);
					c.fill(DIRTY);
					Assert.assertEquals(DIRTY, c.toDouble(size - 1), 0.0);
					dirty.add(c);
				}

				dirty.forEach(PackedCollection::destroy);

				for (int i = 0; i < BUFFERS; i++) {
					PackedCollection c = new PackedCollection(size);
					assertAllZero("PackedCollection(" + size + ")", c.toArray(0, size));
					c.destroy();
				}
			}
		}
	}

	/** Every memory provider of every configured backend allocates memory that reads as zero. */
	@Test(timeout = 300000)
	public void configuredProvidersAllocateZeroedMemory() {
		for (MemoryProvider<? extends Memory> provider : configuredProviders()) {
			assertAllocatesZeroed(provider);
		}
	}

	/** The JVM provider and a direct-buffer native provider allocate memory that reads as zero. */
	@Test(timeout = 120000)
	public void hostProvidersAllocateZeroedMemory() {
		assertAllocatesZeroed(new JVMMemoryProvider());

		NativeMemoryProvider direct = new NativeMemoryProvider(Precision.FP32, 64L * 1024 * 1024, false, null, true);

		try {
			assertAllocatesZeroed(direct);
		} finally {
			direct.destroy();
		}
	}

	/**
	 * Logs the time each configured provider takes to allocate a large buffer, which for the
	 * OpenCL provider includes filling it with zeros on the device and waiting for the fill.
	 */
	@Test(timeout = 300000)
	public void largeAllocationTime() {
		for (MemoryProvider<? extends Memory> provider : configuredProviders()) {
			long nanos = allocationNanos(provider);
			log(provider.getName() + " " + provider.getClass().getSimpleName() +
					" allocateNanosPer64MB=" + nanos);
			Assert.assertTrue(nanos > 0);
		}
	}

	/**
	 * Runs {@link #ROUNDS} rounds of dirtying, releasing and reallocating {@link #BUFFERS}
	 * buffers of each of the {@link #SIZES} on {@code provider}, asserting that every element of
	 * every reallocated buffer reads as zero.
	 *
	 * @param provider the provider to check
	 * @param <T>      the type of memory it allocates
	 */
	private <T extends Memory> void assertAllocatesZeroed(MemoryProvider<T> provider) {
		String name = provider.getName() + " " + provider.getClass().getSimpleName();

		for (int size : SIZES) {
			double[] dirty = new double[size];
			Arrays.fill(dirty, DIRTY);

			for (int round = 0; round < ROUNDS; round++) {
				List<T> released = new ArrayList<>();
				for (int i = 0; i < BUFFERS; i++) {
					T mem = provider.allocate(size);
					provider.setMem(mem, 0, dirty, 0, size);
					Assert.assertEquals(DIRTY, provider.toArray(mem, size)[size - 1], 0.0);
					released.add(mem);
				}

				released.forEach(mem -> provider.deallocate(size, mem));

				for (int i = 0; i < BUFFERS; i++) {
					T mem = provider.allocate(size);
					assertAllZero(name + " allocate(" + size + ")", provider.toArray(mem, size));
					provider.deallocate(size, mem);
				}
			}
		}
	}

	/**
	 * Measures the average time {@code provider} takes to allocate a buffer of
	 * {@link #TIMED_BYTES}, releasing each before the next, and checks that the first and last
	 * elements of each read as zero.
	 *
	 * @param provider the provider to measure
	 * @param <T>      the type of memory it allocates
	 * @return the average allocation time in nanoseconds
	 */
	private <T extends Memory> long allocationNanos(MemoryProvider<T> provider) {
		int size = (int) (TIMED_BYTES / provider.getNumberSize());
		long total = 0;

		for (int i = 0; i < TIMED_ALLOCATIONS; i++) {
			long start = System.nanoTime();
			T mem = provider.allocate(size);
			total += System.nanoTime() - start;
			assertAllZero(provider.getName() + " allocate(" + size + ") ends",
					new double[] { provider.toArray(mem, 0, 1)[0], provider.toArray(mem, size - 1, 1)[0] });
			provider.deallocate(size, mem);
		}

		return total / TIMED_ALLOCATIONS;
	}

	/**
	 * The distinct memory providers of every configured backend.
	 *
	 * @return the providers
	 */
	private List<MemoryProvider<? extends Memory>> configuredProviders() {
		List<MemoryProvider<? extends Memory>> providers = memoryProviders();
		Assert.assertFalse("no memory provider is configured", providers.isEmpty());
		return providers;
	}

	/**
	 * Asserts that every value is zero, naming the first that is not.
	 *
	 * @param what   a description of the memory that was read
	 * @param values the values read
	 */
	private static void assertAllZero(String what, double[] values) {
		for (int i = 0; i < values.length; i++) {
			if (values[i] != 0.0) {
				Assert.fail(what + " read " + values[i] + " at " + i + " instead of zero");
			}
		}
	}
}
