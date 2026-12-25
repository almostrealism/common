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

import io.almostrealism.concurrent.DefaultLatchSemaphore;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.streams.Semaphore;
import org.almostrealism.hardware.HardwareException;
import org.almostrealism.hardware.cuda.CudaComputeContext;
import org.almostrealism.hardware.cuda.CudaDataContext;
import org.almostrealism.hardware.cuda.CudaMemory;
import org.almostrealism.hardware.cuda.CudaMemoryProvider;
import org.almostrealism.hardware.cuda.CudaStreamRunner;
import org.almostrealism.hardware.mem.MemoryDataAdapter;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;

/**
 * A device copy whose dependency is not earlier work on the same CUDA stream completes even when
 * that dependency submits its own work to the stream only once something else has completed, as
 * a kernel deferred behind an argument from another context does.
 *
 * <p>If the copy were held in the stream runner until its dependency settled, the dependency's
 * own submission would be held behind the copy, and neither could ever proceed. The test needs a
 * CUDA device and is skipped through {@link Assume} when none is present.</p>
 *
 * <p>Like the other tests in this module, this does not extend {@code TestSuiteBase},
 * which lives in the engine layer above this module.</p>
 */
public class CudaDeferredCopyTest {
	/** Metadata for the work the dependency submits. */
	private static final OperationMetadata DEFERRED_WORK =
			new OperationMetadata("deferredWork", "Work submitted once a host latch opens");

	/**
	 * A copy that depends on work deferred behind a host latch completes once the latch opens,
	 * and copies the source values.
	 */
	@Test(timeout = 60000)
	public void copyAfterDeferredSubmissionCompletes() {
		CudaDataContext context = new CudaDataContext("test-cuda-deferred-copy", 1024L * 1024, 1024);
		context.init();

		try {
			CudaComputeContext compute;

			try {
				compute = new CudaComputeContext(context);
			} catch (LinkageError | HardwareException e) {
				Assume.assumeNoException("CUDA is unavailable", e);
				return;
			}

			try {
				CudaMemoryProvider provider = context.getMemoryProvider();
				CudaStreamRunner runner = compute.getStreamRunner();

				DeviceData source = new DeviceData(provider.allocate(4));
				DeviceData destination = new DeviceData(provider.allocate(4));
				provider.setMem((CudaMemory) source.getMem(), 0, new double[] { 1.0, -2.5, 3.0, 4.75 }, 0, 4);

				DefaultLatchSemaphore latch = new DefaultLatchSemaphore(DEFERRED_WORK, 1);
				Semaphore deferred = latch.then(() -> runner.submit(DEFERRED_WORK, stream -> { }, null, null));
				Semaphore copied = compute.copy(source, destination, deferred);

				latch.countDown();
				copied.waitFor();

				double[] out = new double[4];
				provider.getMem((CudaMemory) destination.getMem(), 0, out, 0, 4);
				Assert.assertArrayEquals(new double[] { 1.0, -2.5, 3.0, 4.75 }, out, 1e-6);

				source.destroy();
				destination.destroy();
			} finally {
				compute.destroy();
			}
		} finally {
			context.destroy();
		}
	}

	/** Four elements of device memory, owned by this data. */
	private static final class DeviceData extends MemoryDataAdapter {
		/**
		 * Creates data backed by the given device memory, which it takes ownership of.
		 *
		 * @param mem the device memory
		 */
		private DeviceData(CudaMemory mem) {
			init(mem);
		}

		@Override
		public int getMemLength() {
			return 4;
		}
	}
}
