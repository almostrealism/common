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

import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.concurrent.Submittable;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.streams.Semaphore;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.MemoryDataFeatures;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.hardware.benchmark.KernelBindingRecorder;
import org.almostrealism.hardware.jvm.JVMMemoryProvider;
import org.almostrealism.hardware.mem.MemoryDataCopy;
import org.almostrealism.hardware.metal.MetalCommandRunner;
import org.almostrealism.hardware.metal.MetalComputeContext;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;

import java.util.List;
import java.util.function.Supplier;

/**
 * Compares where the memory of a copy made by {@link MemoryDataFeatures#copy} lives, and how
 * often it returns to the host, with a {@link MemoryDataCopy} of the same memory.
 *
 * <p>The copies are made through {@code copy}, so they are whatever
 * {@link MemoryDataFeatures#enableAssignmentCopy} selects, and each test runs the same work as
 * an explicit {@link MemoryDataCopy} as the reference: the memory the copy keeps after
 * repeated runs, and after it is destroyed, is no more than the reference keeps; and an
 * assignment copy submitted between two kernels on Metal forces no command-buffer commit, so the
 * data stays on the device until the one wait at the end. Memory is read without requesting a garbage
 * collection, as in {@link TransientAllocationReleaseTest}.</p>
 *
 * <p>{@link #jvmHeapCopies()} measures, for each combination of JVM heap and device memory as
 * source and destination, the route each form of copy takes, the kernels it dispatches, the
 * host waits it forces and its time per run, and asserts only that each copy is correct.</p>
 */
public class AssignmentCopyResidencyTest extends TestSuiteBase implements AllocationTestFeatures {
	/** Keeps the open command buffer open until a test closes it, so commits are counted exactly. */
	@Rule
	public final QuietCommitPin quietCommit = new QuietCommitPin();

	/** Elements in each collection of the memory tests: a buffer large enough to dominate a reading. */
	private static final int SIZE = 1 << 18;

	/** Runs after the first. */
	private static final int RUNS = 24;

	/** How long a reading may take to settle after a run, in milliseconds. */
	private static final long SETTLE_MILLIS = 5000;

	/** Runs of each copy timed by {@link #jvmHeapCopies()}. */
	private static final int TIMED_RUNS = 200;

	/**
	 * A copy between suppliers created anew for every run, as a section of an arrangement creates
	 * its copies, keeps no more memory after many runs than after the first, and no more than a
	 * {@link MemoryDataCopy} created the same way.
	 */
	@Test(timeout = 120000)
	public void supplierCopiesRetainNoMemory() {
		try (PackedCollection src = new PackedCollection(SIZE).fill(2.0);
			 PackedCollection dst = new PackedCollection(SIZE)) {
			long[] assignment = retainedByRepeating(() -> copy("supplier copy", () -> src, () -> dst, SIZE));
			Assert.assertEquals(2.0, dst.toDouble(SIZE - 1), 0.0);

			dst.clear();
			long[] reference = retainedByRepeating(() -> new MemoryDataCopy("reference copy", () -> src, () -> dst, SIZE));
			Assert.assertEquals(2.0, dst.toDouble(SIZE - 1), 0.0);

			log("supplierCopy retainedAfterFirst=" + assignment[0] + " retainedSinceBefore=" + assignment[1]
					+ " memoryDataCopyRetainedAfterFirst=" + reference[0]
					+ " memoryDataCopyRetainedSinceBefore=" + reference[1]);
			assertRetainsNoMoreThan(assignment[0], reference[0], src);
			assertRetainsNoMoreThan(assignment[1], reference[1], src);
		}
	}

	/**
	 * A copy of a computed value into a collection, compiled once and run repeatedly, keeps no more
	 * memory after many runs than after the first, and destroying it leaves no more memory allocated
	 * than before it was created; the same holds for the {@link MemoryDataCopy} reference, which owns
	 * the buffer it evaluates the computation into.
	 */
	@Test(timeout = 120000)
	public void computedCopyRetainsNoMemory() {
		try (PackedCollection src = new PackedCollection(SIZE).fill(1.0);
			 PackedCollection dst = new PackedCollection(SIZE)) {
			long[] assignment = retainedByCompiledCopy(copy("computed copy", cp(src).add(1.0), p(dst), SIZE));
			Assert.assertEquals(2.0, dst.toDouble(SIZE - 1), 0.0);

			dst.clear();
			long[] reference = retainedByCompiledCopy(
					new MemoryDataCopy("reference computed copy", cp(src).add(1.0), p(dst), SIZE));
			Assert.assertEquals(2.0, dst.toDouble(SIZE - 1), 0.0);

			log("computedCopy retainedAfterRuns=" + assignment[0] + " retainedAfterDestroy=" + assignment[1]
					+ " memoryDataCopyRetainedAfterRuns=" + reference[0]
					+ " memoryDataCopyRetainedAfterDestroy=" + reference[1]);
			assertRetainsNoMoreThan(assignment[0], reference[0], src);
			assertRetainsNoMoreThan(assignment[1], reference[1], src);
		}
	}

	/**
	 * On Metal, a copy submitted between a kernel that writes its source and a kernel that reads
	 * its destination joins their command buffer when it is an assignment: submitting the three
	 * commits nothing, so nothing returns to the host, and the single wait at the end sees the
	 * copied values. A {@link MemoryDataCopy} commits the buffer to wait for its source on the host;
	 * the reference is asserted to commit, which shows the count can see the round-trip the copy
	 * must avoid. The copy is asserted to commit nothing whatever
	 * {@link MemoryDataFeatures#enableAssignmentCopy} selects, so with it off, where the copy is a
	 * {@link MemoryDataCopy} and does return to the host, this test fails.
	 */
	@Test(timeout = 60000)
	public void chainedCopyStaysOnDevice() {
		MetalComputeContext metal = SemaphoreChainBatchingTest.metalContext();
		Assume.assumeTrue("Command-buffer commits are counted on Metal only", metal != null);

		int n = 4096;

		try (PackedCollection input = new PackedCollection(n);
			 PackedCollection src = new PackedCollection(n);
			 PackedCollection mid = new PackedCollection(n);
			 PackedCollection out = new PackedCollection(n)) {
			integers(1, n + 1).into(input.traverseEach()).evaluate();

			long assignment = commitsBeforeWait(metal, input, src, mid, out,
					copy("chained copy", () -> src, () -> mid, n));
			Assert.assertArrayEquals(input.toArray(), out.toArray(), 0.0);

			out.clear();
			mid.clear();
			long reference = commitsBeforeWait(metal, input, src, mid, out,
					new MemoryDataCopy("reference chained copy", () -> src, () -> mid, n));
			Assert.assertArrayEquals(input.toArray(), out.toArray(), 0.0);

			log("chainedCopy enableAssignmentCopy=" + enableAssignmentCopy + " commitsBeforeWait=" + assignment
					+ " memoryDataCopyCommitsBeforeWait=" + reference);
			Assert.assertTrue("A chained MemoryDataCopy committed nothing, so the count cannot see a round-trip",
					reference > 0);
			Assert.assertEquals("A chained copy committed the command buffer before the final wait",
					0, assignment);
		}
	}

	/**
	 * Measures copies whose source, destination or both are on the JVM heap rather than the device,
	 * for a copy between suppliers, a copy between collections and a {@link MemoryDataCopy}, and
	 * logs for each the kernels it compiled and dispatched, the aggregate slices it copied, the
	 * command-buffer commits that waited on the host and the mean time per run. Asserts only that
	 * each copy writes its source.
	 */
	@Test(timeout = 300000)
	public void jvmHeapCopies() {
		int n = 4096;
		MetalComputeContext metal = SemaphoreChainBatchingTest.metalContext();
		MetalCommandRunner runner = metal == null ? null : metal.getCommandRunner();
		log("jvmHeapCopies enableAssignmentCopy=" + enableAssignmentCopy + " metal=" + (metal != null));

		for (boolean sourceOnHeap : new boolean[] { false, true }) {
			for (boolean destinationOnHeap : new boolean[] { false, true }) {
				try (PackedCollection src = new PackedCollection(n);
					 PackedCollection dst = new PackedCollection(n)) {
					integers(1, n + 1).into(src.traverseEach()).evaluate();
					if (sourceOnHeap) src.reallocate(new JVMMemoryProvider());
					if (destinationOnHeap) dst.reallocate(new JVMMemoryProvider());

					String placement = "source=" + (sourceOnHeap ? "heap" : "device")
							+ " destination=" + (destinationOnHeap ? "heap" : "device");
					assertCopiesAndMeasure(placement + " form=suppliers", runner, src, dst,
							copy("heap supplier copy", () -> src, () -> dst, n));
					assertCopiesAndMeasure(placement + " form=collections", runner, src, dst,
							copy("heap collection copy", p(src), p(dst), n));
					assertCopiesAndMeasure(placement + " form=MemoryDataCopy", runner, src, dst,
							new MemoryDataCopy("heap reference copy", () -> src, () -> dst, n));
				}
			}
		}
	}

	/**
	 * Compiles the given copy, runs it {@link #TIMED_RUNS} times and logs what it did.
	 *
	 * @param label  the description of the copy for the log
	 * @param runner the Metal command runner whose host waits are counted, or null off Metal
	 * @param src    the source of the copy
	 * @param dst    the destination of the copy
	 * @param copy   the copy
	 */
	private void assertCopiesAndMeasure(String label, MetalCommandRunner runner, PackedCollection src,
										PackedCollection dst, Supplier<Runnable> copy) {
		dst.clear();

		KernelBindingRecorder recorder = new KernelBindingRecorder();
		recorder.install();
		Runnable run = null;

		try {
			run = copy.get();
			String route = run.getClass().getSimpleName();
			run.run();
			KernelBindingRecorder.Events first = recorder.drain();
			Assert.assertArrayEquals(label, src.toArray(), dst.toArray(), 0.0);

			long hostWaits = runner == null ? -1 : runner.getHostCompleteCommitCount();
			long start = System.nanoTime();
			for (int i = 0; i < TIMED_RUNS; i++) {
				run.run();
			}
			double microsPerRun = (System.nanoTime() - start) / 1e3 / TIMED_RUNS;
			KernelBindingRecorder.Events timed = recorder.drain();
			hostWaits = runner == null ? -1 : runner.getHostCompleteCommitCount() - hostWaits;

			log(label + " route=" + route + " kernelsCompiled=" + first.getNativeCompilations()
					+ " dispatchesPerRun=" + timed.getDispatches() / (double) TIMED_RUNS
					+ " aggregateCopiesInPerRun=" + timed.getCopiesIn() / (double) TIMED_RUNS
					+ " aggregateCopiesBackPerRun=" + timed.getCopiesBack() / (double) TIMED_RUNS
					+ " hostWaitsPerRun=" + (hostWaits < 0 ? "n/a" : String.valueOf(hostWaits / (double) TIMED_RUNS))
					+ " microsPerRun=" + String.format("%.1f", microsPerRun));
		} finally {
			Destroyable.destroy(run);
			recorder.uninstall();
		}
	}

	/**
	 * Submits, without waiting, a kernel writing {@code src} from {@code input}, the given copy and a
	 * kernel writing {@code out} from {@code mid}, each depending on the one before, then waits once.
	 *
	 * @param metal the Metal context whose commits are counted
	 * @param input the values the chain starts from
	 * @param src   the source of the copy
	 * @param mid   the destination of the copy
	 * @param out   the collection the chain ends in
	 * @param copy  the copy from {@code src} to {@code mid}
	 * @return the command-buffer commits made before the final wait
	 */
	private long commitsBeforeWait(MetalComputeContext metal, PackedCollection input, PackedCollection src,
								   PackedCollection mid, PackedCollection out, Supplier<Runnable> copy) {
		int n = input.getMemLength();
		Submittable write = SemaphoreChainBatchingTest.copyKernel(input, src, n, ComputeRequirement.MTL);
		Submittable read = SemaphoreChainBatchingTest.copyKernel(mid, out, n, ComputeRequirement.MTL);
		Submittable between = (Submittable) copy.get();

		MetalCommandRunner runner = metal.getCommandRunner();
		long baseline = runner.getCommitCount();

		Semaphore done = read.submit(between.submit(write.submit(null)));
		long issued = runner.getCommitCount() - baseline;
		if (done != null) done.waitFor();
		return issued;
	}

	/**
	 * Runs a copy obtained from {@code copies} once to establish the baseline, then
	 * {@link #RUNS} more copies from it, each compiled, run and destroyed, and returns how much
	 * more memory is allocated afterwards than at the baseline and than before the first run, so
	 * that memory the first run keeps for good is not absorbed into the baseline.
	 *
	 * @param copies creates the copy for each run
	 * @return the bytes the runs after the first left allocated, and the bytes all the runs left
	 *         allocated compared with before the first
	 */
	private long[] retainedByRepeating(Supplier<Supplier<Runnable>> copies) {
		long before = allocatedMemory();
		runOnce(copies.get());
		long baseline = allocatedMemory();

		for (int i = 0; i < RUNS; i++) {
			runOnce(copies.get());
		}

		long afterRuns = settledAllocatedMemory(baseline, SETTLE_MILLIS) - baseline;
		return new long[] { afterRuns, settledAllocatedMemory(before, SETTLE_MILLIS) - before };
	}

	/**
	 * Compiles the given copy, runs it once to establish the baseline and {@link #RUNS} more
	 * times, then destroys it.
	 *
	 * @param copy the copy
	 * @return the bytes the runs after the first left allocated, and the bytes left allocated
	 *         after the copy was destroyed compared with before it was compiled
	 */
	private long[] retainedByCompiledCopy(Supplier<Runnable> copy) {
		long before = allocatedMemory();
		OperationList list = new OperationList("compiled copy", false);
		list.add(copy);
		Runnable run = list.get();

		try {
			run.run();
			long baseline = allocatedMemory();
			for (int i = 0; i < RUNS; i++) {
				run.run();
			}

			long afterRuns = settledAllocatedMemory(baseline, SETTLE_MILLIS) - baseline;
			Destroyable.destroy(run);
			run = null;
			return new long[] { afterRuns, settledAllocatedMemory(before, SETTLE_MILLIS) - before };
		} finally {
			Destroyable.destroy(run);
		}
	}

	/**
	 * Compiles the given copy, runs it once and destroys what was compiled.
	 *
	 * @param copy the copy
	 */
	private void runOnce(Supplier<Runnable> copy) {
		Runnable run = copy.get();
		run.run();
		Destroyable.destroy(run);
	}

	/**
	 * Asserts that a copy left no more memory allocated than its {@link MemoryDataCopy}
	 * reference, allowing less than half of the bytes {@code buffer} occupies on its memory
	 * provider, whatever the size of a number there, so that one more buffer of that size kept by
	 * the copy fails. A reference that released memory is compared as having retained none: the
	 * copy must then retain nothing, not release what the reference released.
	 *
	 * @param retained  the bytes the copy left allocated
	 * @param reference the bytes the reference left allocated
	 * @param buffer    a collection of the size a kept buffer would have
	 */
	private void assertRetainsNoMoreThan(long retained, long reference, PackedCollection buffer) {
		long bufferBytes = allocatedMemoryOf(List.of(buffer));
		Assert.assertTrue("The measured buffer occupies no accounted memory", bufferBytes > 0);

		long margin = bufferBytes / 2;
		Assert.assertTrue("The copy left " + retained + " bytes allocated where a MemoryDataCopy left "
						+ reference + ": " + describeAllocatedMemory(5),
				retained < Math.max(reference, 0) + margin);
	}
}
