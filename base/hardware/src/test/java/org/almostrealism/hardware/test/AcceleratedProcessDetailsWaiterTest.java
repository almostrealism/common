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
import org.almostrealism.hardware.HardwareException;
import org.almostrealism.hardware.mem.AcceleratedProcessDetails;
import org.almostrealism.hardware.mem.MemoryReplacementManager;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Verifies that a thread waiting in {@link AcceleratedProcessDetails#awaitReady()} issues a ready
 * dispatch itself instead of parking until the listener executor gets to it.
 *
 * <p>Every caller of {@code AcceleratedOperation.apply} waits in {@code awaitReady()} straight
 * away. When the {@link AcceleratedProcessDetails#whenReady(Runnable) whenReady} listener (which
 * issues the dispatch) is only handed to an executor, each dispatch costs two cross-thread
 * hand-offs: one to wake an executor thread and one to wake the waiter again. These tests give the
 * details an executor that holds its tasks until the test runs them, so a waiter that does not run
 * the listener itself never returns.</p>
 *
 * <p>Each expectation also holds when hardware is configured synchronous, where
 * {@code whenReady} and {@code result} run the listener on the calling thread before any waiter
 * arrives.</p>
 *
 * <p>Unlike most tests in this project, this one does not extend {@code TestSuiteBase}:
 * that class lives in the engine layer, which sits above this module.</p>
 */
public class AcceleratedProcessDetailsWaiterTest {

	/**
	 * Creates process details over {@code args}, whose arguments are passed through unreplaced,
	 * with a readiness latch, as {@code AcceleratedOperation.apply} does.
	 *
	 * @param args     the original arguments, {@code null} where an argument is still to come
	 * @param executor the executor the details hand ready listeners to
	 * @return the process details
	 */
	private static AcceleratedProcessDetails details(Object[] args, Executor executor) {
		AcceleratedProcessDetails details = new AcceleratedProcessDetails(
				args, 0, new MemoryReplacementManager(null, null, null), executor);
		details.setReadyLatch(new DefaultLatchSemaphore((OperationMetadata) null, 1));
		return details;
	}

	/**
	 * Waits until {@code thread} is blocked, so that work done afterwards is known to happen
	 * while it waits.
	 *
	 * @param thread the thread to wait for
	 */
	private static void awaitBlocked(Thread thread) {
		long deadline = System.currentTimeMillis() + 10000;

		while (thread.getState() != Thread.State.WAITING && thread.getState() != Thread.State.TIMED_WAITING) {
			Assert.assertTrue("the waiting thread did not block", System.currentTimeMillis() < deadline);
			Assert.assertTrue("the waiting thread ended before blocking", thread.isAlive());
			Thread.onSpinWait();
		}
	}

	/**
	 * A dispatch that is ready when its waiter arrives is issued by the waiter, exactly once,
	 * even though the executor it was handed to never runs it in time.
	 */
	@Test(timeout = 30000)
	public void waiterIssuesReadyDispatch() {
		HeldExecutor executor = new HeldExecutor();
		AcceleratedProcessDetails details = details(new Object[] { new Object() }, executor);

		AtomicInteger runs = new AtomicInteger();
		AtomicReference<Thread> ranOn = new AtomicReference<>();

		details.whenReady(() -> {
			runs.incrementAndGet();
			ranOn.set(Thread.currentThread());
		});

		details.awaitReady();

		Assert.assertEquals("the dispatch should have been issued before awaitReady returned", 1, runs.get());
		Assert.assertSame("the waiting thread should issue the dispatch", Thread.currentThread(), ranOn.get());

		executor.runHeld();
		Assert.assertEquals("the executor must not issue the dispatch again", 1, runs.get());
	}

	/**
	 * A waiter that arrives before the arguments are complete never runs the listener early: the
	 * listener runs once, after the last argument has been delivered, and not on the waiter.
	 */
	@Test(timeout = 30000)
	public void waiterDoesNotIssueDispatchBeforeArguments() throws InterruptedException {
		HeldExecutor executor = new HeldExecutor();
		AcceleratedProcessDetails details = details(new Object[1], executor);

		AtomicInteger runs = new AtomicInteger();
		AtomicReference<Thread> ranOn = new AtomicReference<>();

		details.whenReady(() -> {
			runs.incrementAndGet();
			ranOn.set(Thread.currentThread());
		});

		Thread waiter = new Thread(details::awaitReady, "awaitReady waiter");
		waiter.setDaemon(true);
		waiter.start();
		awaitBlocked(waiter);

		Assert.assertEquals("the dispatch must wait for its arguments", 0, runs.get());

		details.result(0, new Object());
		executor.runHeld();
		waiter.join(10000);

		Assert.assertFalse(waiter.isAlive());
		Assert.assertEquals(1, runs.get());
		Assert.assertNotSame("a waiter that was already blocked does not issue the dispatch",
				waiter, ranOn.get());
	}

	/**
	 * An interrupted waiter leaves the dispatch to the executor, as before, and its interrupt
	 * status is kept.
	 */
	@Test(timeout = 30000)
	public void interruptedWaiterLeavesDispatchToExecutor() throws InterruptedException {
		HeldExecutor executor = new HeldExecutor();
		AcceleratedProcessDetails details = details(new Object[] { new Object() }, executor);

		AtomicInteger runs = new AtomicInteger();
		AtomicReference<Thread> ranOn = new AtomicReference<>();
		AtomicBoolean interruptKept = new AtomicBoolean();

		details.whenReady(() -> {
			runs.incrementAndGet();
			ranOn.set(Thread.currentThread());
		});

		Thread waiter = new Thread(() -> {
			Thread.currentThread().interrupt();
			details.awaitReady();
			interruptKept.set(Thread.currentThread().isInterrupted());
		}, "interrupted awaitReady waiter");
		waiter.setDaemon(true);
		waiter.start();

		if (runs.get() == 0) {
			awaitBlocked(waiter);
			executor.runHeld();
		}

		waiter.join(10000);

		Assert.assertFalse(waiter.isAlive());
		Assert.assertEquals(1, runs.get());
		Assert.assertNotSame("an interrupted waiter must not issue the dispatch", waiter, ranOn.get());
		Assert.assertTrue("the interrupt status must be kept", interruptKept.get());
	}

	/**
	 * A failure raised by a dispatch the waiter issued itself is reported by {@code awaitReady}
	 * the same way as one raised on the executor, including on a later wait.
	 */
	@Test(timeout = 30000)
	public void failureOfWaiterIssuedDispatchReachesAwaitReady() {
		HeldExecutor executor = new HeldExecutor();
		AcceleratedProcessDetails details = details(new Object[] { new Object() }, executor);
		IllegalStateException failure = new IllegalStateException("launch failed");

		try {
			details.whenReady(() -> { throw failure; });
		} catch (IllegalStateException e) {
			// Synchronous hardware runs the listener on this thread
			Assert.assertSame(failure, e);
		}

		for (int i = 0; i < 2; i++) {
			try {
				details.awaitReady();
				Assert.fail("awaitReady should have reported the listener failure");
			} catch (HardwareException e) {
				Assert.assertSame(failure, e.getCause());
			}
		}

		executor.runHeld();
	}

	/**
	 * A failing listener does not drop the listeners taken with it: every one of them runs and
	 * counts the readiness latch down, so {@code awaitReady} reports the first failure instead
	 * of waiting forever for a latch count that will never arrive.
	 */
	@Test(timeout = 30000)
	public void failingListenerDoesNotDropLaterListeners() {
		HeldExecutor executor = new HeldExecutor();
		AcceleratedProcessDetails details = new AcceleratedProcessDetails(
				new Object[1], 0, new MemoryReplacementManager(null, null, null), executor);
		details.setReadyLatch(new DefaultLatchSemaphore((OperationMetadata) null, 3));

		IllegalStateException first = new IllegalStateException("first launch failed");
		IllegalStateException second = new IllegalStateException("second launch failed");
		AtomicInteger laterRuns = new AtomicInteger();

		details.whenReady(() -> { throw first; });
		details.whenReady(() -> { throw second; });
		details.whenReady(laterRuns::incrementAndGet);

		try {
			details.result(0, new Object());
		} catch (IllegalStateException e) {
			// Synchronous hardware runs the listeners on the delivering thread
			Assert.assertSame("the first failure should be the one rethrown", first, e);
		}

		try {
			details.awaitReady();
			Assert.fail("awaitReady should have reported the listener failure");
		} catch (HardwareException e) {
			Assert.assertSame("the first failure should be reported", first, e.getCause());
		}

		Assert.assertEquals("the listener after the failing ones should still run", 1, laterRuns.get());

		executor.runHeld();
		Assert.assertEquals("the executor must not run the listeners again", 1, laterRuns.get());
	}

	/**
	 * A dispatch that is ready when its listener is registered, as it is for an operation whose
	 * arguments are all in hand when it is applied, is left to the thread that waits for it:
	 * nothing is handed to the executor, so issuing it wakes no other thread.
	 */
	@Test(timeout = 30000)
	public void readyDispatchWakesNoExecutorThread() {
		HeldExecutor executor = new HeldExecutor();
		AcceleratedProcessDetails details = details(new Object[] { new Object() }, executor);

		AtomicInteger runs = new AtomicInteger();
		AtomicReference<Thread> ranOn = new AtomicReference<>();

		details.whenReady(() -> {
			runs.incrementAndGet();
			ranOn.set(Thread.currentThread());
		});

		details.awaitReady();

		Assert.assertEquals("the dispatch should have been issued before awaitReady returned", 1, runs.get());
		Assert.assertSame("the waiting thread should issue the dispatch", Thread.currentThread(), ranOn.get());
		Assert.assertEquals("a ready dispatch must not be handed to the executor", 0, executor.getReceivedCount());
	}

	/**
	 * An argument delivered before any listener is registered, as happens while an invocation is
	 * still being constructed, hands nothing to the executor, since there is nothing yet for it to
	 * run: the listener registered afterwards is issued by the thread that waits for it.
	 */
	@Test(timeout = 30000)
	public void argumentDeliveredBeforeListenerHandsNothingToExecutor() {
		HeldExecutor executor = new HeldExecutor();
		AcceleratedProcessDetails details = details(new Object[1], executor);

		details.result(0, new Object());
		Assert.assertEquals("no listener is registered for the executor to run", 0, executor.getReceivedCount());

		AtomicInteger runs = new AtomicInteger();
		AtomicReference<Thread> ranOn = new AtomicReference<>();

		details.whenReady(() -> {
			runs.incrementAndGet();
			ranOn.set(Thread.currentThread());
		});

		details.awaitReady();

		Assert.assertEquals(1, runs.get());
		Assert.assertSame("the waiting thread should issue the dispatch", Thread.currentThread(), ranOn.get());
		Assert.assertEquals("the dispatch must not be handed to the executor", 0, executor.getReceivedCount());
	}

	/**
	 * A listener registered while a waiter is already blocked in {@code awaitReady}, which has
	 * passed the point where it runs pending listeners, is handed to the executor rather than left
	 * pending for a waiter that will never look for it again.
	 */
	@Test(timeout = 30000)
	public void listenerRegisteredWhileWaiterBlockedIsHandedToExecutor() throws InterruptedException {
		HeldExecutor executor = new HeldExecutor();
		AcceleratedProcessDetails details = details(new Object[] { new Object() }, executor);

		Thread waiter = new Thread(details::awaitReady, "awaitReady waiter");
		waiter.setDaemon(true);
		waiter.start();
		awaitBlocked(waiter);

		AtomicInteger runs = new AtomicInteger();
		AtomicReference<Thread> ranOn = new AtomicReference<>();

		details.whenReady(() -> {
			runs.incrementAndGet();
			ranOn.set(Thread.currentThread());
		});

		if (runs.get() == 0) {
			Assert.assertEquals("the listener must be handed to the executor", 1, executor.getReceivedCount());
			executor.runHeld();
		}

		waiter.join(10000);

		Assert.assertFalse("the blocked waiter should have been released", waiter.isAlive());
		Assert.assertEquals(1, runs.get());
		Assert.assertNotSame("a waiter that was already blocked does not issue the dispatch", waiter, ranOn.get());
	}

	/**
	 * A listener registered after {@code awaitReady} has returned has no waiter left to run it,
	 * so it is handed to the executor instead of never running.
	 */
	@Test(timeout = 30000)
	public void listenerRegisteredAfterWaitReturnedIsHandedToExecutor() {
		HeldExecutor executor = new HeldExecutor();
		AcceleratedProcessDetails details = details(new Object[] { new Object() }, executor);

		AtomicInteger firstRuns = new AtomicInteger();
		AtomicInteger laterRuns = new AtomicInteger();

		details.whenReady(firstRuns::incrementAndGet);
		details.awaitReady();
		Assert.assertEquals(1, firstRuns.get());
		Assert.assertEquals("the first listener must not be handed to the executor", 0, executor.getReceivedCount());

		details.whenReady(laterRuns::incrementAndGet);

		if (laterRuns.get() == 0) {
			Assert.assertEquals("the later listener must be handed to the executor", 1, executor.getReceivedCount());
			executor.runHeld();
		}

		Assert.assertEquals("the later listener should run exactly once", 1, laterRuns.get());
		Assert.assertEquals("the first listener must not run again", 1, firstRuns.get());
	}

	/**
	 * When an interrupted waiter hands the pending listeners to an executor that refuses them,
	 * they can never run: they are settled with the refusal, so {@code awaitReady} reports it
	 * instead of waiting forever, and a {@code whenReadyFailed} handler releases what the
	 * dispatch held.
	 */
	@Test(timeout = 30000)
	public void refusedHandOffSettlesListeners() throws InterruptedException {
		Executor refusing = task -> { throw new RejectedExecutionException("executor shut down"); };
		AcceleratedProcessDetails details = details(new Object[] { new Object() }, refusing);

		AtomicInteger runs = new AtomicInteger();
		AtomicReference<Throwable> handled = new AtomicReference<>();
		AtomicReference<Throwable> reported = new AtomicReference<>();

		details.whenReady(runs::incrementAndGet);
		details.whenReadyFailed(handled::set);

		Thread waiter = new Thread(() -> {
			Thread.currentThread().interrupt();

			try {
				details.awaitReady();
			} catch (HardwareException e) {
				reported.set(e.getCause());
			}
		}, "interrupted awaitReady waiter");
		waiter.setDaemon(true);
		waiter.start();
		waiter.join(10000);

		Assert.assertFalse("the waiter must not wait for a listener that can never run", waiter.isAlive());

		if (runs.get() == 0) {
			Assert.assertTrue("awaitReady should report the refusal",
					reported.get() instanceof RejectedExecutionException);
			Assert.assertSame("the failure handler should receive the refusal", reported.get(), handled.get());
		} else {
			// Synchronous hardware ran the listener on registration, so nothing was refused
			Assert.assertNull(reported.get());
			Assert.assertNull(handled.get());
		}
	}

	/**
	 * When an interrupted waiter hands the pending listeners to an executor that runs the task on
	 * the calling thread and a listener throws, the failure does not escape {@code awaitReady}
	 * raw: it is reported as the {@link HardwareException} {@code awaitReady} documents, with the
	 * listener's failure as its cause, and is not mistaken for a terminal processing failure.
	 */
	@Test(timeout = 30000)
	public void inlineHandOffListenerFailureIsReportedByAwaitReady() throws InterruptedException {
		HeldExecutor executor = new HeldExecutor();
		executor.runInline(true);
		AcceleratedProcessDetails details = details(new Object[] { new Object() }, executor);

		IllegalStateException listenerFailure = new IllegalStateException("dispatch failed");
		AtomicInteger runs = new AtomicInteger();
		AtomicReference<Throwable> handled = new AtomicReference<>();
		AtomicReference<Throwable> reported = new AtomicReference<>();
		AtomicReference<Throwable> escaped = new AtomicReference<>();
		AtomicBoolean interruptRestored = new AtomicBoolean();

		try {
			details.whenReady(() -> {
				runs.incrementAndGet();
				throw listenerFailure;
			});
		} catch (IllegalStateException e) {
			// Synchronous hardware runs the listener as it is registered
		}

		details.whenReadyFailed(handled::set);

		Thread waiter = new Thread(() -> {
			Thread.currentThread().interrupt();

			try {
				details.awaitReady();
			} catch (HardwareException e) {
				reported.set(e.getCause());
			} catch (RuntimeException | Error e) {
				escaped.set(e);
			}

			interruptRestored.set(Thread.currentThread().isInterrupted());
		}, "interrupted awaitReady waiter");
		waiter.setDaemon(true);
		waiter.start();
		waiter.join(10000);

		Assert.assertFalse("the waiter should have returned", waiter.isAlive());
		Assert.assertNull("the listener's failure must not escape awaitReady unwrapped", escaped.get());
		Assert.assertEquals("the listener should run exactly once", 1, runs.get());
		Assert.assertSame("awaitReady should report the listener's failure as its cause",
				listenerFailure, reported.get());
		Assert.assertNull("a listener that ran is not a processing failure", handled.get());
		Assert.assertEquals("the interrupt should be preserved for the caller",
				true, interruptRestored.get());

		Assert.assertTrue("at most the interrupted waiter's hand-off reaches the executor",
				executor.getReceivedCount() <= 1);
	}

	/**
	 * When the executor fails to accept a hand-off for a reason other than a refusal, the failure
	 * reaches the thread that delivered the argument, the listener stays pending, and the hand-off
	 * is not left counted as queued: a later refusal therefore settles the listener, so an
	 * interrupted waiter is released and reports that refusal instead of waiting forever for a
	 * task that was never accepted.
	 */
	@Test(timeout = 30000)
	public void failedSubmissionIsNotCountedAsQueued() throws InterruptedException {
		AtomicInteger submissions = new AtomicInteger();
		IllegalStateException submissionFailure = new IllegalStateException("executor broken");
		Executor failing = task -> {
			if (submissions.incrementAndGet() == 1) throw submissionFailure;
			throw new RejectedExecutionException("executor shut down");
		};

		AcceleratedProcessDetails details = details(new Object[1], failing);
		AtomicInteger runs = new AtomicInteger();
		AtomicReference<Throwable> reported = new AtomicReference<>();
		details.whenReady(runs::incrementAndGet);

		Throwable delivered = null;

		try {
			details.result(0, new Object());
		} catch (IllegalStateException e) {
			delivered = e;
		}

		if (submissions.get() == 0) {
			// Synchronous hardware ran the listener on the delivering thread, so nothing was handed off
			Assert.assertEquals(1, runs.get());
			return;
		}

		Assert.assertSame("the submission failure should reach the delivering thread",
				submissionFailure, delivered);
		Assert.assertEquals("a listener whose task was never accepted must not have run", 0, runs.get());

		Thread waiter = new Thread(() -> {
			Thread.currentThread().interrupt();

			try {
				details.awaitReady();
			} catch (HardwareException e) {
				reported.set(e.getCause());
			}
		}, "interrupted awaitReady waiter");
		waiter.setDaemon(true);
		waiter.start();
		waiter.join(10000);

		Assert.assertFalse("the waiter must not wait for a hand-off that was never accepted", waiter.isAlive());
		Assert.assertEquals("the interrupted waiter's hand-off should have been attempted", 2, submissions.get());
		Assert.assertTrue("awaitReady should report the refusal",
				reported.get() instanceof RejectedExecutionException);
		Assert.assertEquals(0, runs.get());
	}

	/**
	 * When the last argument arrives while a waiter is already blocked and the executor fails to
	 * accept the hand-off for a reason other than a refusal, no thread is left to run the listener:
	 * it is settled with that failure before the failure reaches the delivering thread, so the
	 * blocked waiter is released and reports it, and a {@code whenReadyFailed} handler releases
	 * what the dispatch held.
	 */
	@Test(timeout = 30000)
	public void failedSubmissionAfterWaiterArrivedReleasesBlockedWaiter() throws InterruptedException {
		AtomicInteger submissions = new AtomicInteger();
		IllegalStateException submissionFailure = new IllegalStateException("executor broken");
		Executor failing = task -> {
			submissions.incrementAndGet();
			throw submissionFailure;
		};

		AcceleratedProcessDetails details = details(new Object[1], failing);
		AtomicInteger runs = new AtomicInteger();
		AtomicReference<Throwable> handled = new AtomicReference<>();
		AtomicReference<Throwable> reported = new AtomicReference<>();
		details.whenReady(runs::incrementAndGet);
		details.whenReadyFailed(handled::set);

		Thread waiter = new Thread(() -> {
			try {
				details.awaitReady();
			} catch (HardwareException e) {
				reported.set(e.getCause());
			}
		}, "awaitReady waiter");
		waiter.setDaemon(true);
		waiter.start();
		awaitBlocked(waiter);

		Throwable delivered = null;

		try {
			details.result(0, new Object());
		} catch (IllegalStateException e) {
			delivered = e;
		}

		waiter.join(10000);
		Assert.assertFalse("the blocked waiter must be released", waiter.isAlive());

		if (submissions.get() == 0) {
			// Synchronous hardware ran the listener on the delivering thread, so nothing was handed off
			Assert.assertEquals(1, runs.get());
			Assert.assertNull(delivered);
			Assert.assertNull(reported.get());
			Assert.assertNull(handled.get());
			return;
		}

		Assert.assertEquals("the delivered argument should hand the listener off once", 1, submissions.get());
		Assert.assertSame("the submission failure should reach the delivering thread",
				submissionFailure, delivered);
		Assert.assertEquals("a listener whose task was never accepted must not have run", 0, runs.get());
		Assert.assertSame("awaitReady should report the submission failure", submissionFailure, reported.get());
		Assert.assertSame("the failure handler should receive the submission failure",
				submissionFailure, handled.get());
	}

	/**
	 * When a listener registered while a waiter is already blocked is handed to an executor that
	 * refuses it, the listener can never run: it is settled with the refusal, so the blocked waiter
	 * is released and reports it instead of waiting forever, and a {@code whenReadyFailed} handler
	 * releases what the dispatch held.
	 */
	@Test(timeout = 30000)
	public void refusedLateListenerReleasesBlockedWaiter() throws InterruptedException {
		AtomicInteger refusals = new AtomicInteger();
		Executor refusing = task -> {
			refusals.incrementAndGet();
			throw new RejectedExecutionException("executor shut down");
		};
		AcceleratedProcessDetails details = details(new Object[] { new Object() }, refusing);

		AtomicReference<Throwable> reported = new AtomicReference<>();
		Thread waiter = new Thread(() -> {
			try {
				details.awaitReady();
			} catch (HardwareException e) {
				reported.set(e.getCause());
			}
		}, "awaitReady waiter");
		waiter.setDaemon(true);
		waiter.start();
		awaitBlocked(waiter);

		AtomicInteger runs = new AtomicInteger();
		AtomicReference<Throwable> handled = new AtomicReference<>();
		details.whenReadyFailed(handled::set);
		details.whenReady(runs::incrementAndGet);

		waiter.join(10000);
		Assert.assertFalse("the blocked waiter must be released", waiter.isAlive());

		if (runs.get() == 0) {
			Assert.assertEquals("the late listener must be offered to the executor once", 1, refusals.get());
			Assert.assertTrue("awaitReady should report the refusal",
					reported.get() instanceof RejectedExecutionException);
			Assert.assertSame("the failure handler should receive the refusal", reported.get(), handled.get());
		} else {
			// Synchronous hardware ran the listener on registration, so nothing was refused
			Assert.assertEquals(1, runs.get());
			Assert.assertEquals(0, refusals.get());
			Assert.assertNull(reported.get());
			Assert.assertNull(handled.get());
		}
	}

	/**
	 * A listener registered after {@code awaitReady} has returned, and refused by the executor,
	 * does not throw from {@code whenReady}: the refusal settles the listener, reaches the
	 * {@code whenReadyFailed} handler and is reported by a later {@code awaitReady}.
	 */
	@Test(timeout = 30000)
	public void refusedListenerAfterWaitReturnedIsSettled() {
		AtomicInteger refusals = new AtomicInteger();
		Executor refusing = task -> {
			refusals.incrementAndGet();
			throw new RejectedExecutionException("executor shut down");
		};
		AcceleratedProcessDetails details = details(new Object[] { new Object() }, refusing);

		AtomicInteger firstRuns = new AtomicInteger();
		details.whenReady(firstRuns::incrementAndGet);
		details.awaitReady();
		Assert.assertEquals(1, firstRuns.get());
		Assert.assertEquals("the first listener must not be offered to the executor", 0, refusals.get());

		AtomicInteger laterRuns = new AtomicInteger();
		AtomicReference<Throwable> handled = new AtomicReference<>();
		details.whenReadyFailed(handled::set);
		details.whenReady(laterRuns::incrementAndGet);

		if (laterRuns.get() == 0) {
			Assert.assertEquals("the later listener must be offered to the executor once", 1, refusals.get());
			Assert.assertTrue("the failure handler should receive the refusal",
					handled.get() instanceof RejectedExecutionException);

			try {
				details.awaitReady();
				Assert.fail("awaitReady should report the refusal");
			} catch (HardwareException e) {
				Assert.assertSame(handled.get(), e.getCause());
			}
		} else {
			Assert.assertEquals(1, laterRuns.get());
			Assert.assertNull(handled.get());
		}

		Assert.assertEquals("the first listener must not run again", 1, firstRuns.get());
	}

	/**
	 * When the executor accepts a hand-off and then refuses a second one while the first is still
	 * queued, as an executor shut down in between does, the refusal leaves the listeners to the
	 * queued task: the dispatch is issued once that task runs, and {@code awaitReady} reports no
	 * failure, rather than the refusal abandoning a dispatch that was still going to be issued.
	 */
	@Test(timeout = 30000)
	public void refusalLeavesListenersToAcceptedHandOff() throws InterruptedException {
		HeldExecutor executor = new HeldExecutor();
		AcceleratedProcessDetails details = details(new Object[1], executor);

		AtomicInteger runs = new AtomicInteger();
		AtomicReference<Throwable> handled = new AtomicReference<>();
		AtomicReference<Throwable> reported = new AtomicReference<>();

		details.whenReady(runs::incrementAndGet);
		details.whenReadyFailed(handled::set);
		details.result(0, new Object());

		if (runs.get() == 1) {
			// Synchronous hardware ran the listener on the delivering thread, so nothing was handed off
			Assert.assertEquals(0, executor.getReceivedCount());
			return;
		}

		Assert.assertEquals("the delivered argument should hand the listener off", 1, executor.getReceivedCount());
		executor.refuseNew();

		Thread waiter = new Thread(() -> {
			Thread.currentThread().interrupt();

			try {
				details.awaitReady();
			} catch (HardwareException e) {
				reported.set(e.getCause());
			}
		}, "interrupted awaitReady waiter");
		waiter.setDaemon(true);
		waiter.start();
		awaitBlocked(waiter);

		Assert.assertEquals("the interrupted waiter's hand-off should have been refused", 1, executor.getRefusedCount());
		Assert.assertNull("the refusal must not fail listeners an accepted hand-off will run", handled.get());

		executor.runHeld();
		waiter.join(10000);

		Assert.assertFalse("the waiter should be released by the accepted hand-off", waiter.isAlive());
		Assert.assertEquals("the dispatch should be issued exactly once", 1, runs.get());
		Assert.assertNull("awaitReady must not report the refusal", reported.get());
		Assert.assertNull(handled.get());
	}

	/**
	 * When an executor runs a hand-off on the calling thread and a listener in it throws a
	 * {@link RejectedExecutionException} (as a nested dispatch refused by its own executor does),
	 * that is a listener failure, not a refusal of the hand-off. It must not be counted as one: if
	 * it were, the record of accepted hand-offs still queued would fall below the true number, and
	 * a later refusal would fail listeners that a queued hand-off is still going to run.
	 */
	@Test(timeout = 30000)
	public void listenerRefusalOnInlineHandOffIsNotCountedAsRefusal() {
		HeldExecutor executor = new HeldExecutor();
		executor.runInline(true);
		AcceleratedProcessDetails details = details(new Object[1], executor);

		AtomicInteger firstRuns = new AtomicInteger();
		details.whenReady(() -> {
			firstRuns.incrementAndGet();
			throw new RejectedExecutionException("nested dispatch refused");
		});

		try {
			details.result(0, new Object());
		} catch (RejectedExecutionException e) {
			// The listener's own failure, propagated by the synchronous path
		}

		Assert.assertEquals("the first listener should have run exactly once", 1, firstRuns.get());
		if (executor.getReceivedCount() == 0) {
			// Synchronous hardware ran the listener on the delivering thread, so nothing was handed off
			return;
		}

		try {
			details.awaitReady();
			Assert.fail("awaitReady should report the listener's failure");
		} catch (HardwareException e) {
			Assert.assertTrue(e.getCause() instanceof RejectedExecutionException);
		}

		AtomicReference<Throwable> handled = new AtomicReference<>();
		details.whenReadyFailed(handled::set);

		executor.runInline(false);
		AtomicInteger queuedRuns = new AtomicInteger();
		details.whenReady(queuedRuns::incrementAndGet);
		Assert.assertEquals("the later listener should be held by the executor", 2, executor.getReceivedCount());

		executor.refuseNew();
		AtomicInteger refusedRuns = new AtomicInteger();
		details.whenReady(refusedRuns::incrementAndGet);
		Assert.assertEquals("the last hand-off should have been refused", 1, executor.getRefusedCount());
		Assert.assertNull("the refusal must not fail listeners an accepted hand-off will run", handled.get());

		executor.runHeld();
		Assert.assertEquals("the held hand-off should run the queued listener", 1, queuedRuns.get());
		Assert.assertEquals("the held hand-off should run the listener whose hand-off was refused",
				1, refusedRuns.get());
		Assert.assertNull(handled.get());
		Assert.assertEquals("the first listener must not run again", 1, firstRuns.get());
	}

	/**
	 * An {@link Executor} that holds the tasks it is given until {@link #runHeld()} runs them on
	 * the calling thread, standing in for a listener executor whose threads have not yet been
	 * scheduled. After {@link #refuseNew()} it refuses further tasks, as a shut down executor
	 * does, while still holding those it accepted before.
	 */
	private static final class HeldExecutor implements Executor {
		/** Tasks received and not yet run. */
		private final List<Runnable> held = new ArrayList<>();

		/** The number of tasks received, whether or not they have been run since. */
		private int received;

		/** Whether tasks are refused from now on. */
		private boolean refusing;

		/** The number of tasks refused. */
		private int refused;

		/** Whether accepted tasks are run immediately on the calling thread rather than held. */
		private boolean inline;

		/**
		 * Holds {@code task} until {@link #runHeld()}, runs it on the calling thread after
		 * {@link #runInline(boolean) runInline(true)}, or refuses it after {@link #refuseNew()}.
		 *
		 * @param task the task to hold or run
		 * @throws RejectedExecutionException if this executor is refusing tasks, or if a task run
		 *                                    inline throws one
		 */
		@Override
		public void execute(Runnable task) {
			boolean runNow;

			synchronized (this) {
				if (refusing) {
					refused++;
					throw new RejectedExecutionException("executor shut down");
				}

				received++;
				runNow = inline;
				if (!runNow) held.add(task);
			}

			if (runNow) task.run();
		}

		/**
		 * Chooses whether tasks accepted from now on are run immediately on the calling thread,
		 * as a caller-runs executor does, or held until {@link #runHeld()}.
		 *
		 * @param inline true to run accepted tasks on the calling thread
		 */
		synchronized void runInline(boolean inline) {
			this.inline = inline;
		}

		/** Refuses every task given from now on, keeping those already held. */
		synchronized void refuseNew() {
			refusing = true;
		}

		/**
		 * Returns the number of tasks this executor has refused.
		 *
		 * @return the number of tasks refused
		 */
		synchronized int getRefusedCount() {
			return refused;
		}

		/**
		 * Returns the number of tasks this executor has been given, including those already run.
		 *
		 * @return the number of tasks received
		 */
		synchronized int getReceivedCount() {
			return received;
		}

		/** Runs, on the calling thread, every task held so far. */
		void runHeld() {
			List<Runnable> tasks;

			synchronized (this) {
				tasks = new ArrayList<>(held);
				held.clear();
			}

			tasks.forEach(Runnable::run);
		}
	}
}
