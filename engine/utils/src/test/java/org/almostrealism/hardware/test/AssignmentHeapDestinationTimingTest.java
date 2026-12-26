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

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.computations.Assignment;
import org.almostrealism.hardware.jvm.JVMMemory;
import org.almostrealism.hardware.jvm.JVMMemoryProvider;
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;

/**
 * Measures the cost of an {@link Assignment} of a constant into a destination held in JVM heap
 * memory, alongside the same assignment into a destination held in the default (native or
 * device) memory for reference.
 *
 * <p>For each size the test records, with {@code log}:</p>
 * <ul>
 *   <li>{@code firstUseMs} &mdash; building the assignment with {@code get()} and running it once,
 *       which includes compiling a kernel when the assignment is compiled;</li>
 *   <li>{@code steadyUs} &mdash; the mean time of one further {@code run()};</li>
 *   <li>{@code allocBytes} &mdash; JVM heap bytes allocated per steady-state {@code run()}, summed
 *       over the live threads (native and device allocations are not counted);</li>
 *   <li>{@code route} &mdash; the class of the runnable the assignment produced, which shows
 *       whether it was written directly or compiled.</li>
 * </ul>
 *
 * <p>The destination is the host whenever its memory is {@link JVMMemory}: there is no device
 * copy to avoid, so a compiled kernel can only add compilation and per-dispatch staging of the
 * heap argument through native memory. Every run also checks that each element holds the
 * constant, so the timings are of a correct assignment.</p>
 *
 * <p>Measured on an Apple silicon host with the Metal, JNI and OpenCL contexts available, for
 * n = 16, 1024, 65536 and 1048576 elements in a heap destination. Steady state per run with the
 * direct heap fill: 0.35, 2.3, 7.7 and 136 &micro;s, allocating nothing measurable. With the
 * assignment compiled instead (routed through {@code DestinationEvaluable}): 227, 308, 636 and
 * 3641 &micro;s, allocating 31 KB, 32 KB, 1.06 MB and 4.2 MB of JVM heap per run, and 150 to
 * 690 ms on first use when the kernel had not been compiled yet. The same compiled assignment
 * into a destination in the default memory took 199, 289, 270 and 421 &micro;s per run.</p>
 */
public class AssignmentHeapDestinationTimingTest extends TestSuiteBase {

	/** Destination sizes measured, in elements. */
	private static final int[] SIZES = {16, 1024, 65536, 1 << 20};

	/** Value assigned into every element. */
	private static final double VALUE = 3.0;

	/**
	 * Measures the assignment of a constant into JVM heap destinations and into destinations in
	 * the default memory, across small and large sizes.
	 */
	@Test(timeout = 600000)
	@TestDepth(2)
	public void constantIntoHeapDestination() {
		try (PackedCollection warm = new PackedCollection(8)) {
			a(p(warm), constant(shape(8), 1.0)).get().run();
		}

		for (int n : SIZES) {
			verifyAndMeasure(n, false);
			verifyAndMeasure(n, true);
		}
	}

	/**
	 * Verifies and measures one size and memory placement, and logs the result.
	 *
	 * @param n    the number of elements in the destination
	 * @param heap whether the destination is moved to JVM heap memory
	 */
	private void verifyAndMeasure(int n, boolean heap) {
		int runs = n >= (1 << 20) ? 50 : 500;

		try (PackedCollection dst = new PackedCollection(n)) {
			if (heap) {
				dst.reallocate(new JVMMemoryProvider());
				Assert.assertTrue(dst.getMem() instanceof JVMMemory);
			}

			dst.fill(-1.0);

			long start = System.nanoTime();
			Runnable op = a(p(dst), constant(shape(n), VALUE)).get();
			op.run();
			double firstUseMs = (System.nanoTime() - start) / 1e6;
			assertFilled(dst, n);

			long allocated = allocatedBytes();
			start = System.nanoTime();
			for (int i = 0; i < runs; i++) {
				op.run();
			}
			double steadyUs = (System.nanoTime() - start) / 1e3 / runs;
			long allocPerRun = (allocatedBytes() - allocated) / runs;
			assertFilled(dst, n);

			log("memory=" + (heap ? "heap" : "default") + " n=" + n +
					" firstUseMs=" + String.format("%.3f", firstUseMs) +
					" steadyUs=" + String.format("%.2f", steadyUs) +
					" allocBytes=" + allocPerRun +
					" route=" + op.getClass().getSimpleName());
		}
	}

	/**
	 * Asserts that every element of the destination holds {@link #VALUE}.
	 *
	 * @param dst the destination
	 * @param n   the number of elements
	 */
	private static void assertFilled(PackedCollection dst, int n) {
		double[] values = dst.toArray(0, n);

		for (int i = 0; i < n; i++) {
			Assert.assertEquals(VALUE, values[i], 0.0);
		}
	}

	/**
	 * Returns the JVM heap bytes allocated so far by every live thread.
	 *
	 * @return the allocated bytes
	 */
	private static long allocatedBytes() {
		ThreadMXBean threads = ManagementFactory.getThreadMXBean();

		if (!(threads instanceof com.sun.management.ThreadMXBean)) return 0;

		long total = 0;
		for (long b : ((com.sun.management.ThreadMXBean) threads)
				.getThreadAllocatedBytes(threads.getAllThreadIds())) {
			if (b > 0) total += b;
		}

		return total;
	}
}
