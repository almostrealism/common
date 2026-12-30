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

package org.almostrealism.audio;

import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.data.WaveDetailsJob;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Verifies the contract of {@link AudioLibrary#stop(int)}: it reports whether the
 * analysis worker has terminated, resumes a paused worker so the job it has taken can
 * finish, and when the worker ignores the interrupt sent by {@code shutdownNow()} it
 * returns {@code false} so callers know the backing store has to stay open.
 */
public class AudioLibraryStopTest extends TestSuiteBase {

	/**
	 * Submits a job whose runner swallows interrupts and only completes once a
	 * latch is released. {@code stop(1)} resumes the worker, waits one second,
	 * interrupts it, and waits one more second; because the interrupt is ignored
	 * it must return {@code false}.
	 */
	@Test(timeout = 60000)
	public void stopReturnsFalseWhenWorkerIgnoresInterrupt() throws Exception {
		AudioLibrary library = newLibrary();

		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);

		try {
			library.submitJob(interruptIgnoringJob(started, release));
			Assert.assertTrue("Worker never started", started.await(10, TimeUnit.SECONDS));

			Assert.assertFalse("stop() must report the worker may still be running",
					library.stop(1));
		} finally {
			release.countDown();
			library.stop(1);
		}
	}

	/**
	 * A job in flight that finishes on its own within the timeout must let
	 * {@code stop} return {@code true}, and stopping the already stopped library
	 * again must also report {@code true} because the earlier worker has terminated.
	 */
	@Test(timeout = 60000)
	public void stopReturnsTrueWhenWorkerFinishes() throws Exception {
		AudioLibrary library = newLibrary();

		CountDownLatch started = new CountDownLatch(1);
		AtomicBoolean finished = new AtomicBoolean();

		try {
			library.submitJob(new WaveDetailsJob(j -> {
				started.countDown();
				sleepUninterrupted(500);
				finished.set(true);
				return null;
			}, null, true, AudioLibrary.HIGH_PRIORITY));

			Assert.assertTrue("Worker never started", started.await(10, TimeUnit.SECONDS));
			Assert.assertTrue("stop() must report the worker terminated", library.stop(10));
			Assert.assertTrue("stop() must wait for the job in flight", finished.get());
			Assert.assertTrue("Stopping a stopped library must report the terminated worker",
					library.stop(1));
		} finally {
			library.stop(1);
		}
	}

	/**
	 * Stopping the library cancels the jobs still waiting, so whoever waits for their
	 * details is told rather than left waiting for a job that never runs, while work that
	 * follows a finished job is not started.
	 */
	@Test(timeout = 60000)
	public void stopCancelsJobsStillWaiting() throws Exception {
		AudioLibrary library = newLibrary();

		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);

		try {
			library.submitJob(interruptIgnoringJob(started, release));
			Assert.assertTrue("Worker never started", started.await(10, TimeUnit.SECONDS));

			WaveDetailsJob waiting = library.submitJob(new WaveDetailsJob(j -> null, null, true,
					AudioLibrary.DEFAULT_PRIORITY));
			CompletableFuture<Void> similarities = library.submitSimilarityJobs(null);
			AtomicBoolean followed = new AtomicBoolean();
			waiting.getFuture().thenRun(() -> followed.set(true));

			library.stop(1);
			Assert.assertTrue("a job that never ran is cancelled", waiting.getFuture().isCancelled());
			Assert.assertTrue("so are the similarity jobs", similarities.isCompletedExceptionally());
			Assert.assertFalse("work that follows the job does not go ahead", followed.get());
		} finally {
			release.countDown();
			library.stop(1);
		}
	}

	/**
	 * A thread waiting for the details of a file still queued when the library stops is
	 * told that they were cancelled, and similarity jobs given to a library that has
	 * already stopped are refused at once rather than left waiting.
	 */
	@Test(timeout = 60000)
	public void stopEndsTheWaitForAQueuedFile() throws Exception {
		AudioLibrary library = newLibrary();

		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);

		try {
			library.submitJob(interruptIgnoringJob(started, release));
			Assert.assertTrue("Worker never started", started.await(10, TimeUnit.SECONDS));

			File file = File.createTempFile("queued", ".wav");
			file.deleteOnExit();
			CompletableFuture<WaveDetails> waiter = CompletableFuture.supplyAsync(() ->
					library.getDetailsForFileAwait(file.getPath(), false));

			long deadline = System.currentTimeMillis() + 10000;
			while (library.getPendingJobs() == 0 && System.currentTimeMillis() < deadline) {
				Thread.sleep(20);
			}
			Assert.assertEquals("the file is queued behind the job in flight", 1, library.getPendingJobs());

			library.stop(1);
			ExecutionException failure = Assert.assertThrows(ExecutionException.class,
					() -> waiter.get(10, TimeUnit.SECONDS));
			Assert.assertEquals(CancellationException.class, failure.getCause().getClass());

			CompletableFuture<Void> refused = library.submitSimilarityJobs(null);
			Assert.assertTrue("a stopped library answers at once", refused.isDone());
			Assert.assertFalse(refused.isCompletedExceptionally());
		} finally {
			release.countDown();
			library.stop(1);
		}
	}

	/**
	 * Stopping a library whose worker is idle must report {@code true}, both on the
	 * first call and on a repeated call against the already stopped library.
	 */
	@Test(timeout = 60000)
	public void stopReturnsTrueWhenIdle() throws Exception {
		AudioLibrary library = newLibrary();
		Assert.assertTrue(library.stop(1));
		Assert.assertTrue(library.stop(1));
	}

	/**
	 * After a timed-out stop, a repeated stop must keep reporting {@code false}
	 * while the earlier worker is still running, and {@code true} once that worker
	 * has finished, since the stopped executor is still tracked.
	 */
	@Test(timeout = 60000)
	public void repeatedStopTracksWorkerThatOutlivedTimeout() throws Exception {
		AudioLibrary library = newLibrary();

		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);

		try {
			WaveDetailsJob job = interruptIgnoringJob(started, release);
			library.submitJob(job);
			Assert.assertTrue("Worker never started", started.await(10, TimeUnit.SECONDS));

			Assert.assertFalse(library.stop(1));
			Assert.assertFalse("A repeated stop must still see the running worker",
					library.stop(1));

			release.countDown();
			job.getFuture().get(10, TimeUnit.SECONDS);

			long deadline = System.currentTimeMillis() + 10000;
			boolean terminated = library.stop(1);
			while (!terminated && System.currentTimeMillis() < deadline) {
				Thread.sleep(50);
				terminated = library.stop(1);
			}

			Assert.assertTrue("A repeated stop must report the worker once it finished",
					terminated);
		} finally {
			release.countDown();
			library.stop(1);
		}
	}

	/**
	 * A paused library holds a below-threshold job inside the worker, which would wait
	 * there until interrupted. {@code stop} must resume the worker first so the job runs
	 * normally, without the interrupt that {@code shutdownNow()} would otherwise send.
	 */
	@Test(timeout = 60000)
	public void stopResumesPausedWorker() throws Exception {
		AudioLibrary library = newLibrary();

		try {
			library.pause();
			Assert.assertTrue(library.isPaused());

			AtomicBoolean ran = new AtomicBoolean();
			AtomicBoolean interrupted = new AtomicBoolean();

			WaveDetailsJob job = new WaveDetailsJob(j -> {
				interrupted.set(Thread.currentThread().isInterrupted());
				ran.set(true);
				return null;
			}, null, true, AudioLibrary.DEFAULT_PRIORITY);
			library.submitJob(job);

			long deadline = System.currentTimeMillis() + 10000;
			while (library.getPendingJobs() > 0 && System.currentTimeMillis() < deadline) {
				Thread.sleep(20);
			}

			Assert.assertEquals("Worker never took the paused job", 0, library.getPendingJobs());
			Assert.assertFalse("A paused job must not run before stop", ran.get());

			Assert.assertTrue("stop() must report the worker terminated", library.stop(30));
			Assert.assertTrue("The paused job must run once stop resumes the worker", ran.get());
			Assert.assertFalse("The paused job must run without being interrupted", interrupted.get());
		} finally {
			library.stop(1);
		}
	}

	/**
	 * When the calling thread is interrupted while {@code stop} waits for a busy
	 * worker, {@code stop} must give up waiting, report {@code false} because the
	 * worker is still running, and restore the caller's interrupt status.
	 */
	@Test(timeout = 60000)
	public void stopReportsRunningWorkerWhenCallerInterrupted() throws Exception {
		AudioLibrary library = newLibrary();

		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);

		try {
			library.submitJob(interruptIgnoringJob(started, release));
			Assert.assertTrue("Worker never started", started.await(10, TimeUnit.SECONDS));

			Thread.currentThread().interrupt();
			boolean terminated = library.stop(30);
			boolean interruptRestored = Thread.interrupted();

			Assert.assertFalse("stop() must report the worker may still be running", terminated);
			Assert.assertTrue("stop() must restore the caller's interrupt status", interruptRestored);
			Assert.assertFalse("A repeated stop must still see the running worker",
					library.stop(1));
		} finally {
			Thread.interrupted();
			release.countDown();
			library.stop(1);
		}
	}

	/**
	 * Creates a library over a fresh temporary directory; its analysis executor is
	 * started by the constructor.
	 */
	private static AudioLibrary newLibrary() throws IOException {
		File root = Files.createTempDirectory("audio-library-stop-test").toFile();
		root.deleteOnExit();
		return new AudioLibrary(root, 44100);
	}

	/**
	 * Creates a high priority job that signals {@code started} and then waits for
	 * {@code release}, ignoring every interrupt, to model a worker that does not
	 * honor {@code shutdownNow()}.
	 */
	private static WaveDetailsJob interruptIgnoringJob(CountDownLatch started, CountDownLatch release) {
		return new WaveDetailsJob(j -> {
			started.countDown();
			boolean released = false;
			while (!released) {
				try {
					release.await();
					released = true;
				} catch (InterruptedException e) {
					// deliberately ignore the interrupt
				}
			}
			return null;
		}, null, true, AudioLibrary.HIGH_PRIORITY);
	}

	/**
	 * Sleeps for the given duration, restarting the sleep if interrupted, and then
	 * restores the interrupt status if one was received.
	 */
	private static void sleepUninterrupted(long millis) {
		long end = System.currentTimeMillis() + millis;
		boolean interrupted = false;
		long remaining = millis;
		while (remaining > 0) {
			try {
				Thread.sleep(remaining);
			} catch (InterruptedException e) {
				interrupted = true;
			}
			remaining = end - System.currentTimeMillis();
		}
		if (interrupted) Thread.currentThread().interrupt();
	}
}
