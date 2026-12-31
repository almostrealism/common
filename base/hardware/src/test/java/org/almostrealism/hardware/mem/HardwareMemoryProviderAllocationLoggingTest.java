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

import org.almostrealism.hardware.cl.CLMemoryProvider;
import org.almostrealism.hardware.cuda.CudaMemoryProvider;
import org.almostrealism.hardware.metal.MetalMemoryProvider;
import org.almostrealism.nio.NativeMemoryProvider;
import org.junit.Assert;
import org.junit.Test;

/**
 * {@link HardwareMemoryProvider#logLargeAllocation(int, long)} is the single decision every
 * hardware memory provider now shares to decide whether an allocation is large enough to log.
 * Each provider's {@code allocate(int)} used to gate this log itself, and three of the four
 * compared the element count against a byte-denominated {@code N MB} threshold rather than the
 * allocation's size in bytes, so for FP64 they logged only at eight times the documented size.
 * These tests pin the consolidated behaviour: the comparison is on bytes, is strictly greater
 * than the threshold, and happens only when logging is enabled.
 *
 * <p>Like {@link HardwareMemoryProviderLeaseTest}, this does not extend {@code TestSuiteBase}:
 * that class lives in the engine layer, above this module, so depending on it would invert the
 * module graph. It needs no real hardware; the decision is exercised on a minimal concrete
 * subclass whose backend methods are never invoked.</p>
 */
public class HardwareMemoryProviderAllocationLoggingTest {

	/** One megabyte in bytes. */
	private static final long MB = 1024 * 1024;

	/** Number of bytes per element for an FP64 provider, the precision that surfaced the bug. */
	private static final int FP64_BYTES = 8;

	/**
	 * Minimal concrete provider used only to reach the protected logging decision under test.
	 * Its {@link #getNumberSize()} is configurable so a test can choose one byte per element
	 * (element count equals byte count, for exercising the threshold boundary directly) or
	 * eight (FP64, for exercising the element-count-to-bytes conversion).
	 */
	private static class TestProvider extends HardwareMemoryProvider<RAM> {
		/** Bytes per element this provider reports from {@link #getNumberSize()}. */
		private final int numberSize;

		/**
		 * Creates a provider reporting the given element size.
		 *
		 * @param numberSize the number of bytes per element
		 */
		private TestProvider(int numberSize) {
			super(Long.MAX_VALUE);
			this.numberSize = numberSize;
		}

		@Override
		protected RAM createMemory(int size, long bytes) {
			throw new UnsupportedOperationException("No allocation is ever made by these tests");
		}

		@Override
		protected void deallocate(NativeRef<RAM> ref) {
			throw new UnsupportedOperationException("No allocation is ever registered by these tests");
		}

		@Override
		public void getMem(RAM mem, int sOffset, double[] out, int oOffset, int length) {
			throw new UnsupportedOperationException("No allocation is ever registered by these tests");
		}

		@Override
		public int getNumberSize() { return numberSize; }

		@Override
		public String getName() { return "test-provider"; }
	}

	/**
	 * Runs {@code body} with large-allocation logging forced on or off, restoring the flag
	 * afterwards so the process-wide default does not leak into other tests.
	 *
	 * @param enabled whether logging is enabled while {@code body} runs
	 * @param body    the work to run under that setting
	 */
	private void withLogging(boolean enabled, Runnable body) {
		boolean previous = HardwareMemoryProvider.enableLargeAllocationLogging;

		try {
			HardwareMemoryProvider.enableLargeAllocationLogging = enabled;
			body.run();
		} finally {
			HardwareMemoryProvider.enableLargeAllocationLogging = previous;
		}
	}

	/** With logging disabled, even an allocation far above the threshold is not logged. */
	@Test(timeout = 30000)
	public void disabledNeverLogs() {
		TestProvider provider = new TestProvider(FP64_BYTES);

		withLogging(false, () ->
				Assert.assertFalse("Nothing should be logged while logging is disabled",
						provider.logLargeAllocation(1024 * (int) MB, 40 * MB)));
	}

	/**
	 * With logging enabled and one byte per element, the element count equals the byte count,
	 * so this exercises the threshold boundary directly: an allocation is logged only when it
	 * is strictly larger than the threshold. The three provider thresholds the branch wires in
	 * (10 MB, 20 MB, 40 MB) are each honoured.
	 */
	@Test(timeout = 30000)
	public void enabledLogsOnlyAboveThreshold() {
		TestProvider provider = new TestProvider(1);

		withLogging(true, () -> {
			for (long threshold : new long[] { 10 * MB, 20 * MB, 40 * MB }) {
				Assert.assertTrue("An allocation larger than " + threshold + " bytes should be logged",
						provider.logLargeAllocation((int) threshold + 1, threshold));
				Assert.assertFalse("An allocation equal to " + threshold + " bytes should not be logged",
						provider.logLargeAllocation((int) threshold, threshold));
				Assert.assertFalse("An allocation smaller than " + threshold + " bytes should not be logged",
						provider.logLargeAllocation((int) threshold - 1, threshold));
			}
		});
	}

	/**
	 * The regression that motivated the consolidation: the decision is on bytes, not on the
	 * element count, and the conversion from elements to bytes happens inside the shared method
	 * using {@link HardwareMemoryProvider#getNumberSize()}. A 30-million-element FP64 allocation
	 * is 240 million bytes, well above a 40 MB threshold, yet its element count (30M) is below
	 * that threshold's value as a plain number. Gating the log on the element count, as the
	 * divergent providers did, would have returned false here for any precision wider than one
	 * byte; passing the element count to {@code logLargeAllocation} now logs it correctly.
	 */
	@Test(timeout = 30000)
	public void comparesBytesNotElementCount() {
		TestProvider provider = new TestProvider(FP64_BYTES);
		int elements = 30_000_000;
		long bytes = (long) provider.getNumberSize() * elements;

		Assert.assertEquals("The FP64 allocation should be 240 million bytes", 240_000_000L, bytes);
		Assert.assertTrue("The byte size is above the 40 MB threshold", bytes > 40 * MB);
		Assert.assertTrue("The element count alone is below the threshold's value as a number",
				elements < 40 * MB);

		withLogging(true, () -> {
			Assert.assertTrue("A 30M-element FP64 allocation (240M bytes) must be logged against 40 MB",
					provider.logLargeAllocation(elements, 40 * MB));
			Assert.assertFalse("A 30M-element single-byte allocation (30M bytes) is below 40 MB",
					new TestProvider(1).logLargeAllocation(elements, 40 * MB));
		});
	}

	/**
	 * Pins the byte threshold each provider passes to {@link HardwareMemoryProvider#logLargeAllocation(int, long)}
	 * to the value its documentation promises: 10 MB for OpenCL, 20 MB for native, 40 MB for
	 * Metal and CUDA. The shared decision converts and compares bytes correctly regardless of
	 * the threshold, so the remaining way the log could fire at the wrong size is a provider
	 * wiring the wrong threshold constant; this guards that each still passes its documented one.
	 */
	@Test(timeout = 30000)
	public void providersWireTheirDocumentedThresholds() {
		Assert.assertEquals("OpenCL allocations are logged above 10 MB", 10 * MB, CLMemoryProvider.largeAllocationSize);
		Assert.assertEquals("Native allocations are logged above 20 MB", 20 * MB, NativeMemoryProvider.largeAllocationSize);
		Assert.assertEquals("Metal allocations are logged above 40 MB", 40 * MB, MetalMemoryProvider.largeAllocationSize);
		Assert.assertEquals("CUDA allocations are logged above 40 MB", 40 * MB, CudaMemoryProvider.largeAllocationSize);
	}
}
