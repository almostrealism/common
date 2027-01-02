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

import io.almostrealism.code.DataContext;
import io.almostrealism.code.Precision;
import io.almostrealism.compute.ComputeRequirement;
import org.almostrealism.hardware.DriverSelection;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.HardwareException;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.cl.CLDataContext;
import org.almostrealism.hardware.cl.CLMemory;
import org.almostrealism.hardware.cl.CLMemoryProvider;
import org.almostrealism.hardware.cuda.CudaDataContext;
import org.almostrealism.hardware.cuda.CudaMemory;
import org.almostrealism.hardware.cuda.CudaMemoryProvider;
import org.almostrealism.hardware.mem.HardwareMemoryProvider;
import org.almostrealism.hardware.mem.RAM;
import org.almostrealism.hardware.metal.MetalDataContext;
import org.almostrealism.hardware.metal.MetalMemory;
import org.almostrealism.hardware.metal.MetalMemoryProvider;
import org.almostrealism.io.SystemUtils;
import org.almostrealism.nio.NativeMemoryProvider;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.IntSupplier;

/**
 * The memory accounting every {@link HardwareMemoryProvider} promises, checked against real
 * allocations of each provider this host can create, so that all of them are held to the same
 * tests. A provider whose backend this host does not have is not among them, so nothing is
 * skipped; a backend that was started but does not work fails the tests.
 */
@RunWith(Parameterized.class)
public class BackendMemoryAccountingTest extends TestSuiteBase {
	/** Number of elements in each block allocated by these tests. */
	private static final int BLOCK_ELEMENTS = 1024;

	/** Bytes in each block, for the 4-byte elements every provider under test uses. */
	private static final long BLOCK_BYTES = 4L * BLOCK_ELEMENTS;

	/** Number of threads used by the concurrent tests. */
	private static final int THREADS = 8;

	/** The providers created by the current test. */
	private final List<HardwareMemoryProvider<RAM>> providers = new ArrayList<>();

	/**
	 * Creates the provider under test, given its memory ceiling in bytes and how many elements
	 * more than requested its backend is to grant.
	 */
	private final BiFunction<Long, IntSupplier, HardwareMemoryProvider> createProvider;

	/** How many elements more than requested the backend of the provider under test grants. */
	private volatile int excess;

	/**
	 * Creates the tests of one provider.
	 *
	 * @param name           the name of the provider, for reporting
	 * @param createProvider creates the provider, with 4-byte elements, given its ceiling in bytes
	 *                       and the excess elements its backend grants
	 */
	public BackendMemoryAccountingTest(String name,
									   BiFunction<Long, IntSupplier, HardwareMemoryProvider> createProvider) {
		this.createProvider = createProvider;
	}

	/**
	 * Returns the providers to test: both modes of the native one, which every host has, and that
	 * of each accelerator backend this host started.
	 *
	 * @return the name of each provider and the function creating it
	 */
	@Parameterized.Parameters(name = "{0}")
	public static List<Object[]> backends() {
		List<Object[]> backends = new ArrayList<>();
		backends.add(backend("native direct", (max, excess) -> nativeProvider(max, true, excess)));
		backends.add(backend("native calloc", (max, excess) -> nativeProvider(max, false, excess)));

		for (DataContext<MemoryData> context : Hardware.getLocalHardware().getAllDataContexts()) {
			if (context instanceof CLDataContext cl) {
				backends.add(backend("OpenCL", (max, excess) ->
						new CLMemoryProvider(cl, cl.getMemoryQueue(), 4, max, CLMemoryProvider.Location.DEVICE) {
							@Override
							protected CLMemory createMemory(int size, long bytes) {
								return super.createMemory(size + excess.getAsInt(), bytes + 4L * excess.getAsInt());
							}
						}));
			} else if (context instanceof MetalDataContext metal) {
				backends.add(backend("Metal", (max, excess) ->
						new MetalMemoryProvider(metal, 4, max) {
							@Override
							protected MetalMemory createMemory(int size, long bytes) {
								return super.createMemory(size + excess.getAsInt(), bytes + 4L * excess.getAsInt());
							}
						}));
			} else if (context instanceof CudaDataContext cuda) {
				backends.add(backend("CUDA", (max, excess) ->
						new CudaMemoryProvider(cuda, 4, max, false) {
							@Override
							protected CudaMemory createMemory(int size, long bytes) {
								return super.createMemory(size + excess.getAsInt(), bytes + 4L * excess.getAsInt());
							}
						}));
			}
		}

		return backends;
	}

	/**
	 * Returns the parameters for the tests of one provider.
	 *
	 * @param name           the name of the provider
	 * @param createProvider creates the provider, given its ceiling in bytes and the excess
	 *                       elements its backend grants
	 * @return the parameters
	 */
	private static Object[] backend(String name,
									BiFunction<Long, IntSupplier, HardwareMemoryProvider> createProvider) {
		return new Object[] { name, createProvider };
	}

	/**
	 * Creates a native provider.
	 *
	 * @param max    its ceiling in bytes
	 * @param direct whether it allocates direct buffers rather than calloc blocks
	 * @param excess the excess elements its backend grants
	 * @return the provider
	 */
	private static NativeMemoryProvider nativeProvider(long max, boolean direct, IntSupplier excess) {
		return new NativeMemoryProvider(Precision.FP32, max, false, null, direct) {
			@Override
			protected RAM createMemory(int size, long bytes) {
				return super.createMemory(size + excess.getAsInt(), bytes + 4L * excess.getAsInt());
			}
		};
	}

	/** Destroys the providers the test created. */
	@After
	public void destroyProviders() {
		providers.forEach(HardwareMemoryProvider::destroy);
	}

	/**
	 * Every accelerator this host is meant to have was started, and so is among the
	 * {@link #backends()} tested: one named in {@code AR_HARDWARE_DRIVER}, and one the wildcard
	 * offers on a host known to have the device. Without this, an accelerator that failed to start
	 * would only be missing from the list.
	 */
	@Test(timeout = 120000)
	public void expectedAcceleratorsAreTested() {
		DriverSelection drivers = DriverSelection.parse(SystemUtils.getProperty("AR_HARDWARE_DRIVER"),
				SystemUtils.isMacOS(), SystemUtils.isAarch64());

		for (ComputeRequirement requested : drivers.getRequirements()) {
			ComputeRequirement type = requested.resolve();
			boolean expected = drivers.isRequired(requested) || type == ComputeRequirement.MTL ||
					(type == ComputeRequirement.CUDA && CudaDataContext.isDeviceAvailable());
			if (!expected) continue;

			Assert.assertTrue(type + " was not started", Hardware.getLocalHardware().isAvailable(type));
		}
	}

	/** Every block adds the bytes it reports to the total, and releasing it takes them off again. */
	@Test(timeout = 120000)
	public void totalFollowsAllocationAndRelease() {
		HardwareMemoryProvider<RAM> provider = provider(16);
		Assert.assertEquals(0, provider.getAllocatedMemory());

		RAM first = provider.allocate(BLOCK_ELEMENTS);
		Assert.assertEquals(BLOCK_BYTES, first.getSize());
		Assert.assertEquals(BLOCK_BYTES, provider.getAllocatedMemory());

		RAM second = provider.allocate(3 * BLOCK_ELEMENTS);
		Assert.assertEquals(3 * BLOCK_BYTES, second.getSize());
		Assert.assertEquals(4 * BLOCK_BYTES, provider.getAllocatedMemory());

		provider.deallocate(BLOCK_ELEMENTS, first);
		Assert.assertEquals(3 * BLOCK_BYTES, provider.getAllocatedMemory());

		provider.deallocate(3 * BLOCK_ELEMENTS, second);
		Assert.assertEquals(0, provider.getAllocatedMemory());
		Assert.assertEquals(0, provider.getAllocatedCount());
	}

	/**
	 * A block of no elements is either rejected before anything is counted (OpenCL cannot create
	 * one), or created, counted as the bytes it reports (one element), and released again,
	 * leaving nothing counted. Two of them held at once have addresses of their own, so each is
	 * tracked and released separately.
	 */
	@Test(timeout = 120000)
	public void emptyBlockIsCounted() {
		HardwareMemoryProvider<RAM> provider = provider(16);
		RAM empty;

		try {
			empty = provider.allocate(0);
		} catch (IllegalArgumentException rejected) {
			Assert.assertEquals(0, provider.getAllocatedMemory());
			Assert.assertEquals(0, provider.getAllocatedCount());
			return;
		}

		Assert.assertEquals(BLOCK_BYTES / BLOCK_ELEMENTS, empty.getSize());
		Assert.assertEquals(empty.getSize(), provider.getAllocatedMemory());
		Assert.assertEquals(1, provider.getAllocatedCount());

		RAM another = provider.allocate(0);
		Assert.assertNotEquals(empty.getContainerPointer(), another.getContainerPointer());
		Assert.assertEquals(2, provider.getAllocatedCount());

		provider.deallocate(0, another);
		Assert.assertFalse(provider.isReleased(empty));
		Assert.assertEquals(empty.getSize(), provider.getAllocatedMemory());

		provider.deallocate(0, empty);
		Assert.assertEquals(0, provider.getAllocatedMemory());
		Assert.assertEquals(0, provider.getAllocatedCount());
	}

	/**
	 * Every block reads as zeros until it is written, including one allocated after blocks of the
	 * same size were filled with other values and released, whose storage the backend may hand out
	 * again. Code throughout the project reads collections it has created and not yet written, so
	 * no caller clears a new one, and a provider that fails here is defective.
	 */
	@Test(timeout = 120000)
	public void newBlockIsZeroed() {
		HardwareMemoryProvider<RAM> provider = provider(16);
		double[] written = new double[BLOCK_ELEMENTS];
		Arrays.fill(written, 7.0);

		for (int round = 0; round < 4; round++) {
			List<RAM> blocks = new ArrayList<>();
			for (int i = 0; i < 4; i++) {
				blocks.add(provider.allocate(BLOCK_ELEMENTS));
			}

			for (RAM block : blocks) {
				double[] values = new double[BLOCK_ELEMENTS];
				Arrays.fill(values, -1.0);
				provider.getMem(block, 0, values, 0, BLOCK_ELEMENTS);
				Assert.assertArrayEquals("round " + round, new double[BLOCK_ELEMENTS], values, 0.0);
				provider.setMem(block, 0, written, 0, BLOCK_ELEMENTS);
			}

			blocks.forEach(block -> provider.deallocate(BLOCK_ELEMENTS, block));
		}
	}

	/** Releasing a block a second time does not take its bytes off the total again. */
	@Test(timeout = 120000)
	public void repeatedReleaseCountsOnce() {
		HardwareMemoryProvider<RAM> provider = provider(16);
		RAM held = provider.allocate(BLOCK_ELEMENTS);
		RAM released = provider.allocate(BLOCK_ELEMENTS);

		provider.deallocate(BLOCK_ELEMENTS, released);
		provider.deallocate(BLOCK_ELEMENTS, released);
		Assert.assertEquals(BLOCK_BYTES, provider.getAllocatedMemory());

		provider.deallocate(BLOCK_ELEMENTS, held);
		Assert.assertEquals(0, provider.getAllocatedMemory());
	}

	/**
	 * The peak rises with the total, holds while blocks are released and smaller amounts are
	 * allocated, and is lowered only by a reset, to the bytes allocated at that moment.
	 */
	@Test(timeout = 120000)
	public void peakHoldsUntilReset() {
		HardwareMemoryProvider<RAM> provider = provider(16);
		RAM first = provider.allocate(BLOCK_ELEMENTS);
		RAM second = provider.allocate(2 * BLOCK_ELEMENTS);
		Assert.assertEquals(3 * BLOCK_BYTES, provider.getPeakAllocatedMemory());

		provider.deallocate(2 * BLOCK_ELEMENTS, second);
		Assert.assertEquals(3 * BLOCK_BYTES, provider.getPeakAllocatedMemory());

		RAM third = provider.allocate(BLOCK_ELEMENTS);
		Assert.assertEquals(3 * BLOCK_BYTES, provider.getPeakAllocatedMemory());

		provider.deallocate(BLOCK_ELEMENTS, third);
		provider.resetPeakAllocatedMemory();
		Assert.assertEquals(BLOCK_BYTES, provider.getPeakAllocatedMemory());

		RAM fourth = provider.allocate(BLOCK_ELEMENTS);
		Assert.assertEquals(2 * BLOCK_BYTES, provider.getPeakAllocatedMemory());

		provider.deallocate(BLOCK_ELEMENTS, first);
		provider.deallocate(BLOCK_ELEMENTS, fourth);
		Assert.assertEquals(2 * BLOCK_BYTES, provider.getPeakAllocatedMemory());

		provider.resetPeakAllocatedMemory();
		Assert.assertEquals(0, provider.getPeakAllocatedMemory());
	}

	/**
	 * An allocation that does not fit under the ceiling is refused and changes neither figure,
	 * and the same allocation succeeds once a block has been released.
	 */
	@Test(timeout = 120000)
	public void refusedAllocationIsNotCounted() {
		HardwareMemoryProvider<RAM> provider = provider(2);
		RAM first = provider.allocate(BLOCK_ELEMENTS);
		RAM second = provider.allocate(BLOCK_ELEMENTS);

		try {
			provider.allocate(BLOCK_ELEMENTS);
			Assert.fail("An allocation beyond the ceiling was accepted");
		} catch (HardwareException e) {
			Assert.assertEquals("Memory Max Reached", e.getMessage());
		}

		Assert.assertEquals(2 * BLOCK_BYTES, provider.getAllocatedMemory());
		Assert.assertEquals(2 * BLOCK_BYTES, provider.getPeakAllocatedMemory());

		provider.deallocate(BLOCK_ELEMENTS, first);
		RAM third = provider.allocate(BLOCK_ELEMENTS);
		Assert.assertEquals(2 * BLOCK_BYTES, provider.getAllocatedMemory());

		provider.deallocate(BLOCK_ELEMENTS, second);
		provider.deallocate(BLOCK_ELEMENTS, third);
		Assert.assertEquals(0, provider.getAllocatedMemory());
	}

	/**
	 * A block whose backend granted another size than the one reserved for it is refused and
	 * freed, and leaves nothing counted, so an allocation of the whole ceiling still fits.
	 */
	@Test(timeout = 120000)
	public void blockOfAnotherSizeIsRefused() {
		HardwareMemoryProvider<RAM> provider = provider(4);
		excess = 1;

		IllegalStateException refusal = Assert.assertThrows(
				"A block larger than the reservation was accepted",
				IllegalStateException.class, () -> provider.allocate(BLOCK_ELEMENTS));
		Assert.assertTrue(refusal.getMessage(),
				refusal.getMessage().contains("does not occupy the " + BLOCK_BYTES + " bytes"));
		Assert.assertEquals("The block could not be freed", 0, refusal.getSuppressed().length);
		Assert.assertEquals(0, provider.getAllocatedCount());
		Assert.assertEquals(0, provider.getAllocatedMemory());

		excess = 0;
		RAM whole = provider.allocate(4 * BLOCK_ELEMENTS);
		Assert.assertEquals(4 * BLOCK_BYTES, whole.getSize());
		Assert.assertEquals(4 * BLOCK_BYTES, provider.getAllocatedMemory());

		provider.deallocate(4 * BLOCK_ELEMENTS, whole);
		Assert.assertEquals(0, provider.getAllocatedMemory());
	}

	/** Blocks that are dropped without being released are reclaimed when the ceiling is reached. */
	@Test(timeout = 120000)
	public void discardedBlocksAreReclaimed() {
		HardwareMemoryProvider<RAM> provider = provider(4);

		for (int i = 0; i < 12; i++) {
			Assert.assertEquals(BLOCK_BYTES, provider.allocate(BLOCK_ELEMENTS).getSize());
		}

		Assert.assertTrue(provider.getAllocatedMemory() <= 4 * BLOCK_BYTES);
		Assert.assertEquals(4 * BLOCK_BYTES, provider.getPeakAllocatedMemory());
	}

	/**
	 * Threads that allocate at once, all holding what they allocated, bring the total and the
	 * peak to exactly the bytes held; once all have released at once, the total is zero and the
	 * peak is unchanged.
	 */
	@Test(timeout = 120000)
	public void concurrentAllocationsAreAllCounted() throws Exception {
		int perThread = 16;
		long expected = THREADS * perThread * BLOCK_BYTES;
		HardwareMemoryProvider<RAM> provider = provider(THREADS * perThread);
		CyclicBarrier allStarted = new CyclicBarrier(THREADS);
		CyclicBarrier allHeld = new CyclicBarrier(THREADS, () -> {
			Assert.assertEquals(expected, provider.getAllocatedMemory());
			Assert.assertEquals(expected, provider.getPeakAllocatedMemory());
		});

		onEveryThread(() -> {
			List<RAM> held = new ArrayList<>();
			allStarted.await();
			for (int i = 0; i < perThread; i++) held.add(provider.allocate(BLOCK_ELEMENTS));

			allHeld.await();
			for (RAM block : held) provider.deallocate(BLOCK_ELEMENTS, block);
			return held.size();
		});

		Assert.assertEquals(0, provider.getAllocatedMemory());
		Assert.assertEquals(expected, provider.getPeakAllocatedMemory());
	}

	/**
	 * While threads allocate and release continually, the peak never falls below a total read
	 * before it nor rises above what the threads could hold together, and nothing remains counted
	 * when they finish.
	 */
	@Test(timeout = 120000)
	public void concurrentChurnKeepsPeakAboveTotal() throws Exception {
		HardwareMemoryProvider<RAM> provider = provider(THREADS);
		CyclicBarrier allStarted = new CyclicBarrier(THREADS);

		onEveryThread(() -> {
			allStarted.await();

			for (int i = 0; i < 200; i++) {
				RAM block = provider.allocate(BLOCK_ELEMENTS);
				long total = provider.getAllocatedMemory();
				long peak = provider.getPeakAllocatedMemory();
				Assert.assertTrue(total + " bytes with a peak of " + peak, total >= BLOCK_BYTES && peak >= total);
				provider.deallocate(BLOCK_ELEMENTS, block);
			}

			return null;
		});

		Assert.assertEquals(0, provider.getAllocatedMemory());
		Assert.assertTrue(provider.getPeakAllocatedMemory() <= THREADS * BLOCK_BYTES);
	}

	/** Threads competing for the last bytes under the ceiling are admitted for exactly what fits. */
	@Test(timeout = 120000)
	public void concurrentAllocationsRespectCeiling() throws Exception {
		int fitting = 3;
		HardwareMemoryProvider<RAM> provider = provider(fitting);
		CyclicBarrier allStarted = new CyclicBarrier(THREADS);

		List<RAM> admitted = new ArrayList<>();

		for (RAM block : onEveryThread(() -> {
			allStarted.await();

			try {
				return provider.allocate(BLOCK_ELEMENTS);
			} catch (HardwareException e) {
				return null;
			}
		})) {
			if (block != null) admitted.add(block);
		}

		Assert.assertEquals(fitting, admitted.size());
		Assert.assertEquals(fitting * BLOCK_BYTES, provider.getAllocatedMemory());
		Assert.assertEquals(fitting * BLOCK_BYTES, provider.getPeakAllocatedMemory());

		for (RAM block : admitted) provider.deallocate(BLOCK_ELEMENTS, block);
		Assert.assertEquals(0, provider.getAllocatedMemory());
	}

	/**
	 * Creates the provider under test with a ceiling of a number of blocks, to be destroyed when
	 * the test finishes.
	 *
	 * @param blocks the number of blocks that fit under the ceiling
	 * @return the provider
	 */
	private HardwareMemoryProvider<RAM> provider(int blocks) {
		HardwareMemoryProvider<RAM> provider = createProvider.apply(blocks * BLOCK_BYTES, () -> excess);
		Assert.assertEquals(4, provider.getNumberSize());
		Assert.assertEquals(blocks * BLOCK_BYTES, provider.getMemoryMax());
		providers.add(provider);
		return provider;
	}

	/**
	 * Runs a task on {@link #THREADS} threads at once and waits for all of them, failing if any
	 * of them fails.
	 *
	 * @param task the task to run
	 * @param <V>  the type of its result
	 * @return the result from each thread
	 */
	private static <V> List<V> onEveryThread(Callable<V> task) throws Exception {
		ExecutorService executor = Executors.newFixedThreadPool(THREADS);

		try {
			List<Future<V>> running = new ArrayList<>();
			for (int i = 0; i < THREADS; i++) running.add(executor.submit(task));

			List<V> results = new ArrayList<>();
			for (Future<V> result : running) results.add(result.get(60, TimeUnit.SECONDS));
			return results;
		} finally {
			executor.shutdownNow();
		}
	}
}
