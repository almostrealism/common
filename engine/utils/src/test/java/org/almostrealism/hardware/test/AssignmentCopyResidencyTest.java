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
import io.almostrealism.streams.LatchSemaphore;
import io.almostrealism.streams.Semaphore;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.MemoryDataFeatures;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.hardware.benchmark.KernelBindingRecorder;
import org.almostrealism.hardware.computations.Assignment;
import org.almostrealism.hardware.jvm.JVMMemoryProvider;
import org.almostrealism.hardware.metal.MetalCommandRunner;
import org.almostrealism.hardware.metal.MetalComputeContext;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Verifies where the memory of a copy made by {@link MemoryDataFeatures#copy} lives, and how
 * often it returns to the host.
 *
 * <p>The copies are made through {@code copy}, which must create an {@link Assignment}: a test whose
 * copy is anything else fails. Repeated runs accumulate no memory, and the memory left overall is
 * less than one more buffer of the size copied. A copy submitted behind pending work does not wait
 * for that work on the submitting thread, on any backend, and on Metal it forces no command-buffer
 * commit; a copy run on the host after waiting for that work is the reference that shows both
 * measures see a round trip. Memory is read without requesting a garbage collection, as in
 * {@link TransientAllocationReleaseTest}.</p>
 *
 * <p>{@link #jvmHeapCopies()} covers each combination of JVM heap and device memory as source and
 * destination: it asserts that each copy is correct and dispatches exactly the kernels its form
 * needs, and logs the route, the host waits and the time per run.</p>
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
	 * A copy created anew for every run, as a section of an arrangement creates its copies, keeps no
	 * more memory after many runs than after the first, and leaves less than one more buffer
	 * allocated overall, whether it is a copy between suppliers or between collections.
	 */
	@Test(timeout = 120000)
	public void supplierCopiesRetainNoMemory() {
		try (PackedCollection src = new PackedCollection(SIZE).fill(2.0);
			 PackedCollection dst = new PackedCollection(SIZE)) {
			long[] assignment = retainedByRepeating(
					() -> assignmentCopy(copy("supplier copy", () -> src, () -> dst, SIZE)));
			Assert.assertEquals(2.0, dst.toDouble(SIZE - 1), 0.0);

			dst.clear();
			long[] collections = retainedByRepeating(
					() -> assignmentCopy(copy("collection copy", p(src), p(dst), SIZE)));
			Assert.assertEquals(2.0, dst.toDouble(SIZE - 1), 0.0);

			log("supplierCopy retainedAfterFirst=" + assignment[0] + " retainedSinceBefore=" + assignment[1]
					+ " collectionCopyRetainedAfterFirst=" + collections[0]
					+ " collectionCopyRetainedSinceBefore=" + collections[1]);
			assertAccumulatesNothing(assignment[0], dst);
			assertAccumulatesNothing(collections[0], dst);
			assertRetainsLessThanABuffer(assignment[1], src);
			assertRetainsLessThanABuffer(collections[1], src);
		}
	}

	/**
	 * A copy of a computed value into a collection, compiled once and run repeatedly, keeps no more
	 * memory after many runs than after the first, and destroying it leaves less than one more buffer
	 * allocated than before it was created; the same holds for such a copy created, compiled, run
	 * and destroyed anew for every run.
	 */
	@Test(timeout = 120000)
	public void computedCopyRetainsNoMemory() {
		try (PackedCollection src = new PackedCollection(SIZE).fill(1.0);
			 PackedCollection dst = new PackedCollection(SIZE)) {
			long[] assignment = retainedByCompiledCopy(
					assignmentCopy(copy("computed copy", cp(src).add(1.0), p(dst), SIZE)));
			Assert.assertEquals(2.0, dst.toDouble(SIZE - 1), 0.0);

			dst.clear();
			long[] repeated = retainedByRepeating(
					() -> assignmentCopy(copy("repeated computed copy", cp(src).add(1.0), p(dst), SIZE)));
			Assert.assertEquals(2.0, dst.toDouble(SIZE - 1), 0.0);

			log("computedCopy retainedAfterRuns=" + assignment[0] + " retainedAfterDestroy=" + assignment[1]
					+ " repeatedRetainedAfterFirst=" + repeated[0]
					+ " repeatedRetainedSinceBefore=" + repeated[1]);
			assertAccumulatesNothing(assignment[0], dst);
			assertAccumulatesNothing(repeated[0], dst);
			assertRetainsLessThanABuffer(assignment[1], src);
			assertRetainsLessThanABuffer(repeated[1], src);
		}
	}

	/**
	 * A copy submitted behind work that has not finished does not return to the host, whether it is
	 * given suppliers, which makes it a kernel, or collections, which the compute context copies.
	 *
	 * <p>On every backend, the thread that submits the copy must not wait for the pending work. When
	 * Metal is configured, the copy is also submitted between a kernel that writes its source and a
	 * kernel that reads its destination, and must commit nothing before the single wait at the end.
	 * {@link QuietCommitPin} holds off the runner's own commit of an idle buffer, so any commit
	 * counted is one the chain forced. A copy that waits for the pending work on the host and then
	 * runs ({@link #hostCopy}) is the reference that shows that both measures see a round-trip.</p>
	 */
	@Test(timeout = 60000)
	public void chainedCopyStaysOnDevice() {
		int n = 4096;

		try (PackedCollection input = new PackedCollection(n);
			 PackedCollection src = new PackedCollection(n);
			 PackedCollection mid = new PackedCollection(n);
			 PackedCollection out = new PackedCollection(n)) {
			integers(1, n + 1).into(input.traverseEach()).evaluate();

			assertRoundTrip("host", true, input, src, mid, out,
					hostCopy(copy("reference chained copy", p(src), p(mid), n)));
			assertRoundTrip("suppliers", false, input, src, mid, out,
					assignmentCopy(copy("chained supplier copy", () -> src, () -> mid, n)));
			assertRoundTrip("collections", false, input, src, mid, out,
					assignmentCopy(copy("chained collection copy", p(src), p(mid), n)));
		}
	}

	/**
	 * Asserts whether the given copy returns to the host when it is submitted behind pending work,
	 * and that it writes the right values. The host waits of the submitting thread are measured on
	 * every backend, and the command-buffer commits as well when Metal is configured.
	 *
	 * @param form     the description of the copy for messages
	 * @param expected true if the copy must return to the host, false if it must not
	 * @param input    the values to copy
	 * @param src      the source of the copy
	 * @param mid      the destination of the copy
	 * @param out      the collection the chain on Metal ends in
	 * @param copy     the copy from {@code src} to {@code mid}
	 */
	private void assertRoundTrip(String form, boolean expected, PackedCollection input, PackedCollection src,
								 PackedCollection mid, PackedCollection out, Supplier<Runnable> copy) {
		a(cp(src).each(), cp(input).each()).get().run();
		mid.clear();

		int waits = waitsWhileSubmitting(copy);
		log("chainedCopy form=" + form + " hostWaitsWhileSubmitting=" + waits);
		Assert.assertArrayEquals(form, input.toArray(), mid.toArray(), 0.0);
		Assert.assertEquals(form + " made the submitting thread wait " + waits + " times", expected, waits > 0);

		MetalComputeContext metal = SemaphoreChainBatchingTest.metalContext();

		if (metal != null) {
			src.clear();
			mid.clear();
			out.clear();

			long commits = commitsBeforeWait(metal, input, src, mid, out, copy);
			log("chainedCopy form=" + form + " commitsBeforeWait=" + commits);
			Assert.assertArrayEquals(form, input.toArray(), out.toArray(), 0.0);
			Assert.assertEquals(form + " made " + commits + " commits before the final wait", expected, commits > 0);
		}
	}

	/**
	 * Submits the given copy behind work that finishes only once the submission has returned, and
	 * returns how many times the submitting thread waited for that work. A submission that does wait
	 * finishes the work itself, so that it is counted rather than blocked forever.
	 *
	 * @param copy the copy
	 * @return the waits of the submitting thread for the pending work
	 */
	private int waitsWhileSubmitting(Supplier<Runnable> copy) {
		Thread submitter = Thread.currentThread();
		AtomicInteger waits = new AtomicInteger();
		LatchSemaphore pending = new LatchSemaphore(1) {
			@Override
			public void waitFor() {
				if (Thread.currentThread() == submitter && !isSettled()) {
					waits.incrementAndGet();
					countDown();
				}

				super.waitFor();
			}
		};

		Runnable run = copy.get();

		try {
			Semaphore done = ((Submittable) run).submit(pending);
			int submitting = waits.get();
			pending.countDown();
			if (done != null) done.waitFor();
			return submitting;
		} finally {
			pending.countDown();
			Destroyable.destroy(run);
		}
	}

	/**
	 * Returns a copy that, submitted behind pending work, waits for that work on the submitting
	 * thread and then runs the given copy there, which is the round trip to the host that the
	 * copies under test must not make.
	 *
	 * @param copy a copy made by {@link MemoryDataFeatures#copy}
	 * @return the copy that waits on the host before it runs
	 */
	private Supplier<Runnable> hostCopy(Supplier<Runnable> copy) {
		return () -> new HostCopy(assignmentCopy(copy).get());
	}

	/**
	 * Returns the given copy, having asserted that it is an {@link Assignment}, so that no test
	 * passes by measuring some other operation.
	 *
	 * @param copy a copy made by {@link MemoryDataFeatures#copy}
	 * @return the same copy
	 */
	private Supplier<Runnable> assignmentCopy(Supplier<Runnable> copy) {
		Assert.assertEquals("The copy under test must be an Assignment", Assignment.class, copy.getClass());
		return copy;
	}

	/**
	 * Measures copies whose source, destination or both are on the JVM heap rather than the device,
	 * for a copy between suppliers, a copy between collections and a copy of a computed value, and
	 * logs for each the kernels it compiled and dispatched, the aggregate slices it copied, the
	 * command-buffer commits that waited on the host and the mean time per run. Asserts that each
	 * copy writes its value, that a copy between suppliers and a copy of a computed value each
	 * dispatch one kernel per run, and that a copy between collections, which the compute context
	 * copies, compiles and dispatches none.
	 */
	@Test(timeout = 300000)
	public void jvmHeapCopies() {
		int n = 4096;
		MetalComputeContext metal = SemaphoreChainBatchingTest.metalContext();
		MetalCommandRunner runner = metal == null ? null : metal.getCommandRunner();
		log("jvmHeapCopies metal=" + (metal != null));

		for (boolean sourceOnHeap : new boolean[] { false, true }) {
			for (boolean destinationOnHeap : new boolean[] { false, true }) {
				try (PackedCollection src = new PackedCollection(n);
					 PackedCollection dst = new PackedCollection(n)) {
					integers(1, n + 1).into(src.traverseEach()).evaluate();
					if (sourceOnHeap) src.reallocate(new JVMMemoryProvider());
					if (destinationOnHeap) dst.reallocate(new JVMMemoryProvider());

					String placement = "source=" + (sourceOnHeap ? "heap" : "device")
							+ " destination=" + (destinationOnHeap ? "heap" : "device");
					assertCopiesAndMeasure(placement + " form=suppliers", 1, runner, src, dst,
							assignmentCopy(copy("heap supplier copy", () -> src, () -> dst, n)));
					assertCopiesAndMeasure(placement + " form=collections", 0, runner, src, dst,
							assignmentCopy(copy("heap collection copy", p(src), p(dst), n)));

					try (PackedCollection computed = cp(src).add(1.0).evaluate()) {
						assertCopiesAndMeasure(placement + " form=computed", 1, runner, computed, dst,
								assignmentCopy(copy("heap computed copy", cp(src).add(1.0), p(dst), n)));
					}
				}
			}
		}
	}

	/**
	 * Compiles the given copy, runs it {@link #TIMED_RUNS} times and logs what it did.
	 *
	 * @param label      the description of the copy for the log
	 * @param dispatches the kernels each run must dispatch, which is also the most it may compile
	 * @param runner     the Metal command runner whose host waits are counted, or null off Metal
	 * @param expected   the values the copy must write
	 * @param dst        the destination of the copy
	 * @param copy       the copy
	 */
	private void assertCopiesAndMeasure(String label, int dispatches, MetalCommandRunner runner,
										PackedCollection expected, PackedCollection dst,
										Supplier<Runnable> copy) {
		dst.clear();

		KernelBindingRecorder recorder = new KernelBindingRecorder();
		recorder.install();
		Runnable run = null;

		try {
			run = copy.get();
			String route = run.getClass().getSimpleName();
			run.run();
			KernelBindingRecorder.Events first = recorder.drain();
			Assert.assertArrayEquals(label, expected.toArray(), dst.toArray(), 0.0);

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
			Assert.assertTrue(label + " compiled " + first.getNativeCompilations() + " kernels",
					first.getNativeCompilations() <= dispatches);
			Assert.assertEquals(label + " dispatches", (long) dispatches * TIMED_RUNS, timed.getDispatches());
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
	 * Asserts that the {@link #RUNS} runs after the first left less than one number per run
	 * allocated, so that anything every run keeps, however small, fails.
	 *
	 * @param retained the bytes the runs after the first left allocated
	 * @param written  the collection the runs wrote, whose memory provider gives the size of a number
	 */
	private void assertAccumulatesNothing(long retained, PackedCollection written) {
		long limit = (long) RUNS * written.getMem().getProvider().getNumberSize();
		Assert.assertTrue(RUNS + " runs left " + retained + " bytes allocated: " + describeAllocatedMemory(5),
				retained < limit);
	}

	/**
	 * Asserts that a copy left less memory allocated than half of the bytes {@code buffer} occupies
	 * on its memory provider, whatever the size of a number there, so that one more buffer of that
	 * size kept by the copy fails. This covers what the first run keeps once;
	 * {@link #assertAccumulatesNothing} covers what every run keeps.
	 *
	 * @param retained the bytes the copy left allocated
	 * @param buffer   a collection of the size a kept buffer would have
	 */
	private void assertRetainsLessThanABuffer(long retained, PackedCollection buffer) {
		long bufferBytes = allocatedMemoryOf(List.of(buffer));
		Assert.assertTrue("The measured buffer occupies no accounted memory", bufferBytes > 0);

		long margin = bufferBytes / 2;
		Assert.assertTrue("The copy left " + retained + " bytes allocated: " + describeAllocatedMemory(5),
				retained < margin);
	}

	/**
	 * A copy that, submitted behind pending work, waits for that work on the submitting thread and
	 * then runs the copy it wraps there: the host round trip a chained copy avoids.
	 */
	private static final class HostCopy implements Runnable, Submittable, Destroyable {
		/** The compiled copy run once the pending work has finished. */
		private final Runnable copy;

		/**
		 * Creates a host copy of the given compiled copy.
		 *
		 * @param copy the compiled copy
		 */
		private HostCopy(Runnable copy) {
			this.copy = copy;
		}

		@Override
		public void run() {
			copy.run();
		}

		@Override
		public Semaphore submit(Semaphore dependsOn) {
			if (dependsOn != null) dependsOn.waitFor();
			copy.run();
			return null;
		}

		@Override
		public void destroy() {
			Destroyable.destroy(copy);
		}
	}
}
