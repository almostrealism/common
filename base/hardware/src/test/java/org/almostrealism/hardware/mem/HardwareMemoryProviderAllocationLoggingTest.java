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

/**
 * {@link HardwareMemoryProvider#logLargeAllocation(long, long)} is the single decision every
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

	/** Number of bytes per element the test provider reports, matching FP64 storage. */
	private static final int FP64_BYTES = 8;

	/** Minimal concrete provider used only to reach the protected logging decision under test. */
	private static class TestProvider extends HardwareMemoryProvider<RAM> {
		@Override
		protected void deallocate(NativeRef<RAM> ref) {
			throw new UnsupportedOperationException("No allocation is ever registered by these tests");
		}

		@Override
		public void getMem(RAM mem, int sOffset, double[] out, int oOffset, int length) {
			throw new UnsupportedOperationException("No allocation is ever registered by these tests");
		}

		@Override
		public int getNumberSize() { return FP64_BYTES; }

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
		TestProvider provider = new TestProvider();

		withLogging(false, () ->
				Assert.assertFalse("Nothing should be logged while logging is disabled",
						provider.logLargeAllocation(1024 * MB, 40 * MB)));
	}

	/** With logging enabled, only an allocation strictly larger than the threshold is logged. */
	@Test(timeout = 30000)
	public void enabledLogsOnlyAboveThreshold() {
		TestProvider provider = new TestProvider();

		withLogging(true, () -> {
			Assert.assertTrue("An allocation larger than the threshold should be logged",
					provider.logLargeAllocation(41 * MB, 40 * MB));
			Assert.assertFalse("An allocation equal to the threshold should not be logged",
					provider.logLargeAllocation(40 * MB, 40 * MB));
			Assert.assertFalse("An allocation smaller than the threshold should not be logged",
					provider.logLargeAllocation(39 * MB, 40 * MB));
		});
	}

	/**
	 * The regression that motivated the consolidation: the decision is on bytes, not on the
	 * element count. A 30-million-element FP64 allocation is 240 million bytes, well above a
	 * 40 MB threshold, yet its element count (30M) is below that threshold's value as a plain
	 * number. Gating the log on the element count, as the divergent providers did, would have
	 * returned false here for any precision wider than one byte.
	 */
	@Test(timeout = 30000)
	public void comparesBytesNotElementCount() {
		TestProvider provider = new TestProvider();
		int elements = 30_000_000;
		long bytes = (long) provider.getNumberSize() * elements;

		Assert.assertEquals("The FP64 allocation should be 240 million bytes", 240_000_000L, bytes);
		Assert.assertTrue("The byte size is above the 40 MB threshold", bytes > 40 * MB);
		Assert.assertTrue("The element count alone is below the threshold's value as a number",
				elements < 40 * MB);

		withLogging(true, () ->
				Assert.assertTrue("A 240-million-byte allocation must be logged against a 40 MB threshold",
						provider.logLargeAllocation(bytes, 40 * MB)));
	}
}
