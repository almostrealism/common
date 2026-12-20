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

import io.almostrealism.concurrent.DefaultLatchSemaphore;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.streams.Semaphore;
import org.almostrealism.hardware.HardwareException;
import org.almostrealism.hardware.ctx.SubmissionStream;
import org.almostrealism.hardware.metal.MTLCommandBuffer;
import org.almostrealism.hardware.metal.MTLCommandQueue;
import org.almostrealism.hardware.metal.MTLEvent;
import org.almostrealism.hardware.metal.MetalCommandRunner;
import org.almostrealism.hardware.metal.MetalComputeContext;
import org.almostrealism.hardware.metal.MetalSemaphore;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Rule;
import org.junit.Test;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;

/**
 * Validates how a host wait for a {@link MetalCommandRunner} dispatch observes that the GPU has
 * finished: by the timeline signal of the dispatch's command buffer, polled for up to
 * {@link SubmissionStream#completionSpinMicros}, rather than by the buffer's completion, which
 * Metal reports later. A wait settled by the signal returns with the buffer drained exactly as
 * after a completed wait, and the signal never settles a wait that it cannot tell apart from a
 * failure: a buffer reported as failed, or a timeline released by a buffer closed after the one
 * being waited for.
 *
 * <p>Every test runs on a runner of its own over a command queue of its own, created after the
 * polling window has been set, since a runner reads the window when it is created. The window is
 * generous so that the GPU always signals within it, which makes the expected path
 * deterministic. For the same reason every test runs with the quiet delay lengthened by
 * {@link QuietCommitPin}: a buffer committed by the quiet delay before its wait begins can be
 * drained by its completed handler first, leaving the wait nothing to settle by the signal.</p>
 *
 * <p>A host that cannot read the timeline's value (see {@link MTLEvent#isSignalReadable()}) is
 * a supported configuration in which a runner never polls: there every scenario verifies that
 * fallback instead, with each wait settled by its buffer's completion, its callbacks run and its
 * failures reported exactly as with polling, and no wait counted as settled by a signal.</p>
 */
public class MetalCommandRunnerSignalWaitTest extends TestSuiteBase {
	/** Keeps each buffer open until its wait closes it (see the class documentation). */
	// TODO(review): per-test overrideQuietCommit calls here and in SemaphoreChainBatchingTest are now redundant with this rule.
	@Rule
	public final QuietCommitPin quietCommit = new QuietCommitPin();

	/** A polling window far longer than an empty command buffer takes to reach the GPU and run. */
	private static final int WINDOW_MICROS = 1_000_000;

	/** The number of dispatches each repeated scenario waits for. */
	private static final int WAITS = 20;

	/** The error text of a buffer the failing runner reports as failed. */
	private static final String FAILURE = "Reported command buffer failure";

	/** How long, in seconds, a test waits for a waiting thread to reach or leave its wait. */
	private static final long THREAD_TIMEOUT_SECONDS = 30;

	/**
	 * Each of a sequence of dispatches, each waited for at once, is settled by its buffer's
	 * timeline signal, and by the time each wait returns the dispatch's released-memory callback
	 * and a callback registered for the buffer's completion have both run, on the runner's
	 * thread rather than the waiting one.
	 */
	@Test(timeout = 120000)
	public void waitIsSettledBySignalWithCallbacksRun() {
		withRunner(WINDOW_MICROS, MetalCommandRunner::new, runner -> {
			Thread waiting = Thread.currentThread();

			for (int i = 0; i < WAITS; i++) {
				AtomicBoolean released = new AtomicBoolean();
				AtomicReference<Thread> completed = new AtomicReference<>();

				MetalSemaphore dispatch = runner.submit(null, buffer -> { }, null, () -> released.set(true));
				dispatch.whenComplete(() -> completed.set(Thread.currentThread()));
				dispatch.waitFor();

				assertTrue("The released-memory callback must have run when the wait returns", released.get());
				assertTrue("The completion callback must have run when the wait returns", completed.get() != null);
				assertNotSame("Completion callbacks run on the runner's thread", waiting, completed.get());
			}

			assertEquals("Every wait must be settled by its buffer's signal, when the runner polls",
					(double) (runner.isPollingForCompletion() ? WAITS : 0),
					(double) runner.getSignalCompletionCount());
		});
	}

	/**
	 * A buffer that the runner reports as failed is not settled by its signal, although the GPU
	 * executed it and signaled the timeline: the wait falls back to the buffer's completion,
	 * which reports the failure, and throws it.
	 */
	@Test(timeout = 120000)
	public void failedBufferIsNotSettledBySignal() {
		withRunner(WINDOW_MICROS, FailedBufferRunner::new, runner -> {
			MetalSemaphore dispatch = runner.submit(null, buffer -> { }, null, null);

			Throwable failure = NativeExecutionFailureTest.failureOf(dispatch);
			assertTrue("The reported failure must be thrown, got " + failure,
					failure instanceof HardwareException && failure.getMessage().contains(FAILURE));
			assertEquals("A failed buffer must not be settled by its signal",
					0.0, (double) runner.getSignalCompletionCount());
		});
	}

	/**
	 * A failure that Metal reports for a buffer after a wait has observed the buffer's signal, but
	 * by the time the runner drains the buffer, is recorded and thrown by the wait, rather than
	 * the buffer's dispatches being treated as executed. The runner here reports the failure only
	 * when the buffer is inspected on the runner's own thread, which is where it is drained, so
	 * the waiting thread's inspection before the drain finds none.
	 */
	@Test(timeout = 120000)
	public void failureReportedAtDrainIsRecorded() {
		withRunner(WINDOW_MICROS, LateFailureRunner::new, runner -> {
			MetalSemaphore dispatch = runner.submit(null, buffer -> { }, null, null);

			Throwable failure = NativeExecutionFailureTest.failureOf(dispatch);
			assertTrue("The failure reported at the drain must be thrown, got " + failure,
					failure instanceof HardwareException && failure.getMessage().contains(FAILURE));
			assertEquals("The failure must be counted as an error completion",
					1.0, (double) runner.getErrorCompletionCount());
		});
	}

	/**
	 * Once a later command buffer has been closed, the timeline can be released past the buffer
	 * being waited for without that buffer having executed, so its signal does not settle the
	 * wait, which waits for the buffer's completion instead. A wait for the dispatch in the most
	 * recently closed buffer, or in the open buffer the wait closes, is settled by the signal as
	 * usual once the buffers before it have been drained.
	 *
	 * <p>The second buffer is committed with nothing waiting for it, so its completed handler may
	 * drain it before it is waited for, which leaves the wait nothing to settle; what that wait must
	 * never do is fall back to waiting for the buffer's completion. The third buffer stays open
	 * until it is waited for, because the quiet delay is set longer than the test, so its wait
	 * registers before the buffer is committed and is always settled by the signal, which keeps
	 * the signal path covered deterministically.</p>
	 */
	@Test(timeout = 120000)
	public void laterClosedBufferDefersToCompletion() {
		boolean bridges = MetalCommandRunner.enableHostSignaledBridges;
		MetalCommandRunner.enableHostSignaledBridges = true;
		Destroyable quiet = SubmissionStream.overrideQuietCommit((int) TimeUnit.SECONDS.toMicros(120));

		try {
			withRunner(WINDOW_MICROS, MetalCommandRunner::new, runner -> {
				MetalSemaphore first = runner.submit(null, buffer -> { }, null, null);

				// Each bridged dispatch closes the open buffer and starts another
				MetalSemaphore second = runner.submit(null, buffer -> { }, MetalCommandFailureTest.settled(), null);
				MetalSemaphore third = runner.submit(null, buffer -> { }, MetalCommandFailureTest.settled(), null);
				assertNotSame(first.getCommandBuffer(), second.getCommandBuffer());
				assertNotSame(second.getCommandBuffer(), third.getCommandBuffer());

				int signaled = runner.isPollingForCompletion() ? 1 : 0;

				first.waitFor();
				assertEquals("A buffer followed by a closed buffer must wait for its completion",
						0.0, (double) runner.getSignalCompletionCount());

				// Settled by its signal, or already drained by its completed handler
				long signals = runner.getSignalCompletionCount();
				long drained = runner.getDrainedWaitCount();
				second.waitFor();
				assertEquals("The most recently closed buffer must be settled by its signal",
						(double) signaled, (double) (runner.getSignalCompletionCount() - signals
								+ signaled * (runner.getDrainedWaitCount() - drained)));

				signals = runner.getSignalCompletionCount();
				drained = runner.getDrainedWaitCount();
				third.waitFor();
				assertEquals("The buffer the wait closes must be settled by its signal",
						(double) signaled, (double) (runner.getSignalCompletionCount() - signals));
				assertEquals("The buffer the wait closes cannot have been drained before the wait",
						0.0, (double) (runner.getDrainedWaitCount() - drained));
			});
		} finally {
			MetalCommandRunner.enableHostSignaledBridges = bridges;
			quiet.destroy();
		}
	}

	/**
	 * A wait for a dispatch whose buffer is still held for its host-signaled bridge when the wait
	 * begins is settled by the buffer's signal once the bridge is released and the buffer
	 * committed, exactly as a wait for a buffer that was ready when it closed. Whether the bridge
	 * has been signaled by the time a wait registers depends on when its callback thread runs,
	 * so the way the wait is settled must not depend on it. The bridge here is released only
	 * once the waiting thread is blocked in the wait for the held buffer's commit, which makes
	 * the held case the one exercised on every run.
	 */
	@Test(timeout = 120000)
	public void heldBufferIsSettledBySignalOnceCommitted() {
		boolean bridges = MetalCommandRunner.enableHostSignaledBridges;
		MetalCommandRunner.enableHostSignaledBridges = true;
		Destroyable quiet = SubmissionStream.overrideQuietCommit((int) TimeUnit.SECONDS.toMicros(120));

		try {
			withRunner(WINDOW_MICROS, MetalCommandRunner::new, runner -> {
				DefaultLatchSemaphore foreign = new DefaultLatchSemaphore((Semaphore) null, 1);
				MetalSemaphore bridged = runner.submit(null, buffer -> { }, foreign, null);
				AtomicReference<Throwable> waitFailure = new AtomicReference<>();

				Thread waiter = new Thread(() -> {
					try {
						bridged.waitFor();
					} catch (Throwable t) {
						waitFailure.set(t);
					}
				});

				try {
					waiter.start();
					awaitCommitWait(waiter);
					foreign.countDown();
					waiter.join(TimeUnit.SECONDS.toMillis(THREAD_TIMEOUT_SECONDS));
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					throw new AssertionError("Interrupted while waiting for the waiting thread", e);
				} finally {
					foreign.countDown();
				}

				assertFalse("The wait must end once its bridge is released", waiter.isAlive());
				assertNull("The wait for a released bridge must not fail", waitFailure.get());
				assertEquals("A wait for a buffer held for its bridge must be settled by its signal",
						runner.isPollingForCompletion() ? 1.0 : 0.0, (double) runner.getSignalCompletionCount());
			});
		} finally {
			MetalCommandRunner.enableHostSignaledBridges = bridges;
			quiet.destroy();
		}
	}

	/**
	 * Waits until the given thread is blocked waiting for a command buffer to be committed, which
	 * a wait for a buffer held for its host-signaled bridge does once it has registered. Shared
	 * with the other Metal runner tests of this package that release a bridge only after a wait
	 * on it has registered.
	 *
	 * @param thread the waiting thread
	 * @throws InterruptedException if the test thread is interrupted
	 */
	static void awaitCommitWait(Thread thread) throws InterruptedException {
		long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(THREAD_TIMEOUT_SECONDS);

		while (!isInCommitWait(thread)) {
			if (!thread.isAlive() || System.currentTimeMillis() > deadline) {
				throw new AssertionError("The wait never blocked on the held buffer's commit");
			}

			Thread.sleep(5);
		}
	}

	/**
	 * Returns whether the given thread is blocked inside a wait for a command buffer's commit.
	 *
	 * @param thread the thread to inspect
	 * @return true if the thread is waiting and a commit wait is on its stack
	 */
	private static boolean isInCommitWait(Thread thread) {
		Thread.State state = thread.getState();
		if (state != Thread.State.WAITING && state != Thread.State.TIMED_WAITING) return false;

		for (StackTraceElement frame : thread.getStackTrace()) {
			if (frame.getClassName().endsWith(".CommandBatch") && frame.getMethodName().startsWith("awaitCommit")) {
				return true;
			}
		}

		return false;
	}

	/**
	 * With a polling window of zero, no wait polls the timeline: every wait is settled by its
	 * buffer's completion, with its callbacks run, as before polling was introduced.
	 */
	@Test(timeout = 120000)
	public void zeroWindowWaitsForCompletion() {
		withRunner(0, MetalCommandRunner::new, runner -> {
			assertFalse("A runner created with a zero window must not poll", runner.isPollingForCompletion());

			for (int i = 0; i < WAITS; i++) {
				AtomicBoolean released = new AtomicBoolean();
				runner.submit(null, buffer -> { }, null, () -> released.set(true)).waitFor();
				assertTrue("The released-memory callback must have run when the wait returns", released.get());
			}

			assertEquals("No wait may be settled by a signal when polling is disabled",
					0.0, (double) runner.getSignalCompletionCount());
		});
	}

	/**
	 * Runs {@code test} against a runner created by {@code factory} over a new command queue,
	 * with the given polling window in force when the runner is created, and destroys the runner
	 * and releases the queue afterwards. Does nothing, apart from logging, when no Metal context
	 * is available.
	 *
	 * @param windowMicros the polling window the runner is created with
	 * @param factory      creates the runner over the queue
	 * @param test         the scenario to run against the runner
	 */
	private void withRunner(int windowMicros, Function<MTLCommandQueue, MetalCommandRunner> factory,
							RunnerScenario test) {
		MetalComputeContext metal = SemaphoreChainBatchingTest.metalContext();
		if (metal == null) {
			log("skipping, no MetalComputeContext available");
			return;
		}

		int window = SubmissionStream.completionSpinMicros;
		SubmissionStream.completionSpinMicros = windowMicros;
		MTLCommandQueue queue = metal.getMtlDevice().newCommandQueue();
		MetalCommandRunner runner;

		try {
			runner = factory.apply(queue);
		} finally {
			SubmissionStream.completionSpinMicros = window;
		}

		try {
			test.run(runner);
		} finally {
			runner.destroy();
			queue.release();
		}
	}

	/** A scenario run against a dedicated runner. */
	@FunctionalInterface
	private interface RunnerScenario {
		/**
		 * Runs the scenario.
		 *
		 * @param runner the runner under test
		 */
		void run(MetalCommandRunner runner);
	}

	/**
	 * A runner that reports every command buffer as failed once it completes, as Metal does for a
	 * buffer the GPU faulted on. The buffers still execute and signal the timeline; only their
	 * reported status differs.
	 */
	private static final class FailedBufferRunner extends MetalCommandRunner {
		/**
		 * Creates a runner on the given queue.
		 *
		 * @param queue the Metal command queue
		 */
		private FailedBufferRunner(MTLCommandQueue queue) {
			super(queue);
		}

		@Override
		protected String errorOf(MTLCommandBuffer buffer) {
			return FAILURE;
		}
	}

	/**
	 * A runner that reports every command buffer as failed only when the buffer is inspected on a
	 * thread other than the one that created the runner (the test's, which is also the waiting
	 * thread): the runner's own thread, where buffers are drained. A wait polling for the
	 * buffer's signal therefore sees no failure, and the drain that follows sees one, as it would
	 * for a failure Metal reports between the two.
	 */
	private static final class LateFailureRunner extends MetalCommandRunner {
		/** The thread that created the runner, which is the one that waits for its dispatches. */
		private final Thread waiting = Thread.currentThread();

		/**
		 * Creates a runner on the given queue.
		 *
		 * @param queue the Metal command queue
		 */
		private LateFailureRunner(MTLCommandQueue queue) {
			super(queue);
		}

		@Override
		protected String errorOf(MTLCommandBuffer buffer) {
			return Thread.currentThread() == waiting ? null : FAILURE;
		}
	}
}
