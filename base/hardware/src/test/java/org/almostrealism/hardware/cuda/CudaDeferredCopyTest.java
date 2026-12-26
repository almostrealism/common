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

package org.almostrealism.hardware.cuda;

import io.almostrealism.concurrent.DefaultLatchSemaphore;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.streams.Semaphore;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.mem.KernelMemoryGuard;
import org.almostrealism.hardware.mem.MemoryDataAdapter;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A device copy whose dependency is not earlier work on the same CUDA stream completes even when
 * that dependency submits its own work to the stream only once something else has completed, as
 * a kernel deferred behind an argument from another context does.
 *
 * <p>If the copy were held in the stream runner until its dependency settled, the dependency's
 * own submission would be held behind the copy, and neither could ever proceed.</p>
 *
 * <p>The ordering under test is decided on the host by {@link CudaComputeContext} and its
 * {@link CudaStreamRunner}, which are the real ones here; only the stream, context and device
 * they drive are stand-ins that record what is enqueued instead of reaching the driver. The test
 * therefore needs no CUDA device and runs on every host.</p>
 *
 * <p>Like the other tests in this module, this does not extend {@code TestSuiteBase},
 * which lives in the engine layer above this module.</p>
 */
public class CudaDeferredCopyTest {
	/** Metadata for the work the dependency submits. */
	private static final OperationMetadata DEFERRED_WORK =
			new OperationMetadata("deferredWork", "Work submitted once a host latch opens");

	/** The placeholder address of the memory copied from. */
	private static final long SOURCE = 0x1000;

	/** The placeholder address of the memory copied to. */
	private static final long DESTINATION = 0x2000;

	/** The placeholder address copied from when the dependency fails. */
	private static final long FAILED_SOURCE = 0x3000;

	/** The placeholder address copied to when the dependency fails. */
	private static final long FAILED_DESTINATION = 0x4000;

	/** The placeholder address copied from without a deferral. */
	private static final long DIRECT_SOURCE = 0x5000;

	/** The placeholder address copied to without a deferral. */
	private static final long DIRECT_DESTINATION = 0x6000;

	/** The number of values copied. */
	private static final int LENGTH = 4;

	/**
	 * A copy that depends on work deferred behind a host latch is not enqueued before the latch
	 * opens; once it opens, the deferred work and then the copy of every byte are enqueued, and
	 * the copy completes.
	 */
	@Test(timeout = 30000)
	public void copyAfterDeferredSubmissionCompletes() {
		List<String> enqueued = new CopyOnWriteArrayList<>();
		RecordingDataContext context = new RecordingDataContext(enqueued);
		CudaComputeContext compute = new CudaComputeContext(context);

		CudaMemoryProvider provider = new CudaMemoryProvider(context, Float.BYTES, 1024, false);
		DeviceData source = new DeviceData(provider, SOURCE);
		DeviceData destination = new DeviceData(provider, DESTINATION);

		DefaultLatchSemaphore latch = new DefaultLatchSemaphore(DEFERRED_WORK, 1);
		Semaphore deferred = latch.then(() -> compute.getStreamRunner().submit(DEFERRED_WORK,
				stream -> enqueued.add("deferred work"), null, null));
		Semaphore copied = compute.copy(source, destination, deferred);
		Assert.assertEquals("Nothing may be enqueued before the latch opens", List.of(), enqueued);

		latch.countDown();
		copied.waitFor();

		Assert.assertEquals(List.of("deferred work",
				copyDescription(SOURCE, DESTINATION, LENGTH * Float.BYTES)), enqueued);
		compute.destroy();
	}

	/**
	 * A copy whose dependency fails is never enqueued and reports that failure. The lease that
	 * protected its memory while it was pending is given back even though the copy never reached
	 * the stream, and the stream is left able to run a later copy.
	 */
	@Test(timeout = 30000)
	public void failedDependencyReleasesLeaseWithoutCopying() throws InterruptedException {
		List<String> enqueued = new CopyOnWriteArrayList<>();
		RecordingDataContext context = new RecordingDataContext(enqueued);
		CudaComputeContext compute = new CudaComputeContext(context);

		CudaMemoryProvider provider = new CudaMemoryProvider(context, Float.BYTES, 1024, false);
		DeviceData source = new DeviceData(provider, FAILED_SOURCE);
		DeviceData destination = new DeviceData(provider, FAILED_DESTINATION);
		KernelMemoryGuard guard = Hardware.getLocalHardware().getKernelMemoryGuard();

		DefaultLatchSemaphore latch = new DefaultLatchSemaphore(DEFERRED_WORK, 1);
		Semaphore copied = compute.copy(source, destination, latch);
		Assert.assertTrue("The source must be leased while the copy is pending", guard.isScheduled(FAILED_SOURCE));
		Assert.assertTrue("The destination must be leased while the copy is pending",
				guard.isScheduled(FAILED_DESTINATION));

		latch.fail(new IllegalStateException("dependency failed"));
		latch.countDown();
		RuntimeException failure = Assert.assertThrows(RuntimeException.class, copied::waitFor);
		Assert.assertTrue("The dependency's failure must be reported, was " + failure,
				hasMessage(failure, "dependency failed"));

		awaitUnscheduled(guard, FAILED_SOURCE);
		awaitUnscheduled(guard, FAILED_DESTINATION);
		Assert.assertEquals("A copy with a failed dependency must not be enqueued", List.of(), enqueued);

		compute.copy(source, destination, null).waitFor();
		Assert.assertEquals(List.of(copyDescription(FAILED_SOURCE, FAILED_DESTINATION,
				LENGTH * Float.BYTES)), enqueued);
		compute.destroy();
	}

	/**
	 * Copies with no dependency, or one that is earlier work on the same stream, are enqueued before
	 * the call returns, in submission order, and give their leases back once they complete.
	 */
	@Test(timeout = 30000)
	public void copyAfterSameStreamWorkIsEnqueuedAtOnce() throws InterruptedException {
		List<String> enqueued = new CopyOnWriteArrayList<>();
		RecordingDataContext context = new RecordingDataContext(enqueued);
		CudaComputeContext compute = new CudaComputeContext(context);

		CudaMemoryProvider provider = new CudaMemoryProvider(context, Float.BYTES, 1024, false);
		DeviceData source = new DeviceData(provider, DIRECT_SOURCE);
		DeviceData destination = new DeviceData(provider, DIRECT_DESTINATION);
		long bytes = LENGTH * Float.BYTES;

		Semaphore first = compute.copy(source, destination, null);
		Semaphore second = compute.copy(destination, source, first);
		Assert.assertEquals(List.of(copyDescription(DIRECT_SOURCE, DIRECT_DESTINATION, bytes),
				copyDescription(DIRECT_DESTINATION, DIRECT_SOURCE, bytes)), enqueued);

		second.waitFor();
		KernelMemoryGuard guard = Hardware.getLocalHardware().getKernelMemoryGuard();
		awaitUnscheduled(guard, DIRECT_SOURCE);
		awaitUnscheduled(guard, DIRECT_DESTINATION);
		compute.destroy();
	}

	/**
	 * Waits until no scheduling lease covers an address. The lease is given back by a completion
	 * callback, which may run just after a waiter on the completion returns. A lease that is never
	 * given back is reported by the test's timeout.
	 *
	 * @param guard   the guard holding the leases
	 * @param address the address
	 */
	private static void awaitUnscheduled(KernelMemoryGuard guard, long address) throws InterruptedException {
		while (guard.isScheduled(address)) {
			Thread.sleep(5);
		}
	}

	/**
	 * Returns whether a failure or any of its causes has the given message.
	 *
	 * @param failure the failure
	 * @param message the message
	 * @return whether it is found
	 */
	private static boolean hasMessage(Throwable failure, String message) {
		for (Throwable t = failure; t != null; t = t.getCause()) {
			if (message.equals(t.getMessage())) return true;
		}

		return false;
	}

	/**
	 * Describes a copy between two allocations.
	 *
	 * @param source      the address copied from
	 * @param destination the address copied to
	 * @param bytes       the number of bytes
	 * @return the description
	 */
	private static String copyDescription(long source, long destination, long bytes) {
		return "copy " + bytes + " bytes from " + source + " to " + destination;
	}

	/** A data context whose device and CUDA context are stand-ins, so that it never starts a driver. */
	private static final class RecordingDataContext extends CudaDataContext {
		/** The stand-in for the device. */
		private final CUDevice device;

		/** The stand-in for the device's context, whose streams record copies. */
		private final CUContext cudaContext;

		/**
		 * Creates the context.
		 *
		 * @param enqueued receives a description of every copy enqueued on a stream of this context
		 */
		private RecordingDataContext(List<String> enqueued) {
			super("recording-cuda", 1024, 0);
			this.device = new CUDevice(0, 0) {
				@Override
				public int getMaxGridDimX() { return 1; }
			};
			this.cudaContext = new CUContext(device, 0L) {
				@Override
				public CUStream newStream() { return new CopyRecordingStream(enqueued); }
			};
		}

		@Override
		public CUDevice getDevice() { return device; }

		@Override
		public CUContext getCudaContext() { return cudaContext; }
	}

	/** A recording stream that also records the copies enqueued on it. */
	private static final class CopyRecordingStream extends CudaStreamRunnerSyncTest.RecordingStream {
		/** Receives a description of every copy. */
		private final List<String> enqueued;

		/**
		 * Creates the stream, which keeps the waits it is asked for out of the enqueued work.
		 *
		 * @param enqueued receives a description of every copy
		 */
		private CopyRecordingStream(List<String> enqueued) {
			super(new CopyOnWriteArrayList<>());
			this.enqueued = enqueued;
		}

		@Override
		public void copy(CUDeviceBuffer source, long sourceOffset,
						 CUDeviceBuffer destination, long destinationOffset, long bytes) {
			enqueued.add(copyDescription(source.getNativePointer() + sourceOffset,
					destination.getNativePointer() + destinationOffset, bytes));
		}
	}

	/** Values at a placeholder device address, which nothing reads, writes or frees. */
	private static final class DeviceData extends MemoryDataAdapter {
		/**
		 * Creates data at the given address.
		 *
		 * @param provider the provider the memory reports
		 * @param address  the placeholder device address
		 */
		private DeviceData(CudaMemoryProvider provider, long address) {
			init(new CudaMemory(provider,
					new CUDeviceBuffer(null, address, (long) LENGTH * Float.BYTES, false)));
		}

		@Override
		public int getMemLength() { return LENGTH; }
	}
}
