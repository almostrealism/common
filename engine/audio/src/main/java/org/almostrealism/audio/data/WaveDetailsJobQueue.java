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

package org.almostrealism.audio.data;

import org.almostrealism.concurrent.SuspendableThreadPoolExecutor;
import org.almostrealism.io.ConsoleFeatures;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * The single background worker that runs {@link WaveDetailsJob}s, highest
 * priority first, together with the count of jobs it has been given so that
 * progress can be reported as a fraction.
 *
 * <p>The worker can be paused, which holds back every job whose priority is
 * below the pause priority given at construction, and resumed. It can be
 * stopped and started again; stopping {@link WaveDetailsJob#cancel() cancels} the
 * jobs still waiting and waits a bounded time for the job in flight.</p>
 */
public class WaveDetailsJobQueue implements ConsoleFeatures {
	/** Jobs waiting to run, highest priority first. */
	private final PriorityBlockingQueue<WaveDetailsJob> queue;

	/** The priority below which jobs are held back while paused. */
	private final double pausePriority;

	/** Total number of jobs submitted through {@link #submit}. */
	private int totalJobs;

	/** The running worker, or {@code null} when stopped. */
	private SuspendableThreadPoolExecutor executor;

	/** The executor last shut down by {@link #stop(int)}, whose worker may still run. */
	private SuspendableThreadPoolExecutor stoppedExecutor;

	/**
	 * Creates a queue whose worker is not yet started.
	 *
	 * @param pausePriority the priority below which jobs are held back while paused
	 */
	public WaveDetailsJobQueue(double pausePriority) {
		this.pausePriority = pausePriority;
		this.queue = new PriorityBlockingQueue<>(100,
				Comparator.comparing(WaveDetailsJob::getPriority).reversed());
	}

	/** Starts the worker if it is not already running. */
	public void start() {
		if (executor != null) return;

		executor = new SuspendableThreadPoolExecutor(1, 1,
				60, TimeUnit.MINUTES, queue);
		executor.setPriority(job -> ((WaveDetailsJob) job).getPriority());
	}

	/**
	 * Returns true if the worker is stopped or is holding back jobs below the
	 * pause priority.
	 *
	 * @return true if paused
	 */
	public boolean isPaused() {
		return executor == null || executor.getPriorityThreshold() >= pausePriority;
	}

	/** Holds back every job whose priority is below the pause priority. */
	public void pause() {
		if (executor != null) {
			executor.setPriorityThreshold(pausePriority);
		}
	}

	/** Resumes all suspended jobs. */
	public void resume() {
		executor.resumeAllTasks();
	}

	/**
	 * Runs the given job on the worker, counting it toward {@link #getProgress()}.
	 *
	 * @param job the job to run
	 * @return the same job
	 */
	public WaveDetailsJob submit(WaveDetailsJob job) {
		if (run(job)) totalJobs++;
		return job;
	}

	/**
	 * Hands a job to the worker. A job given to a queue that is not running (never
	 * started, or {@link #stop(int) stopped} or stopping) is refused rather than run:
	 * it is completed at once with {@code null}, the result of a job that failed, so a
	 * caller waiting on it is answered and nothing is analysed (or written to a store)
	 * once the queue has begun to stop.
	 *
	 * @param job the job
	 * @return {@code true} if the worker took the job, {@code false} if it was refused
	 */
	private boolean run(WaveDetailsJob job) {
		SuspendableThreadPoolExecutor running = executor;

		if (running != null) {
			try {
				running.execute(job);
				return true;
			} catch (RejectedExecutionException e) {
				// Stopping: refused below, as for a queue already stopped
			}
		}

		log("Not running " + job + ": analysis is stopped");
		job.complete(null);
		return false;
	}

	/**
	 * Runs the given job on the worker without counting it toward
	 * {@link #getProgress()}. Used for a job that marks a point in the queue
	 * (with a priority below every real job, it runs once they have drained)
	 * rather than doing work of its own.
	 *
	 * @param job the marker job to run
	 */
	public void submitMarker(WaveDetailsJob job) {
		run(job);
	}

	/** Returns how many jobs have been submitted through {@link #submit}. */
	public int getTotalJobs() { return totalJobs; }

	/** Returns how many jobs are waiting to run. */
	public int getPendingJobs() { return queue.size(); }

	/**
	 * Returns the progress as a value between 0.0 (no work done) and 1.0 (complete).
	 *
	 * @return the progress fraction
	 */
	public double getProgress() {
		int totalJobs = getTotalJobs();
		int queueSize = getPendingJobs();

		double total = totalJobs <= 0 ? 1.0 : totalJobs;
		double remaining = queueSize / total;
		double progress = remaining <= 0.0 ? 1.0 : 1.0 - remaining;

		if (queueSize == 0 && progress != 1.0) {
			warn("Progress != 1.0 despite no jobs in progress (" +
					progress + ", " + totalJobs + " total)");
			progress = 1.0;
		}

		return progress;
	}

	/**
	 * Stops the worker, first resuming it if paused (a paused worker would otherwise
	 * wait inside its taken job until interrupted), then waiting up to the given number
	 * of seconds for the job in flight. If it does not finish in time the worker is
	 * interrupted and this waits that long again. Stopping a stopped queue reports
	 * whether the worker last stopped has since terminated. A job that never ran is
	 * {@link WaveDetailsJob#cancel() cancelled}, so nothing goes on waiting for it.
	 *
	 * @param timeout the maximum number of seconds to wait, and again after interrupting
	 * @return {@code true} if the worker has terminated (or never ran), {@code false} if
	 *         it may still be running
	 */
	public boolean stop(int timeout) {
		boolean terminated = true;

		try {
			List<WaveDetailsJob> waiting = new ArrayList<>();
			queue.drainTo(waiting);
			waiting.forEach(WaveDetailsJob::cancel);
			if (executor == null) return stoppedExecutor == null || stoppedExecutor.isTerminated();

			stoppedExecutor = executor;
			executor.resumeAllTasks();
			executor.shutdown();
			if (!executor.awaitTermination(timeout, TimeUnit.SECONDS)) {
				executor.shutdownNow().forEach(job -> ((WaveDetailsJob) job).cancel());
				terminated = executor.awaitTermination(timeout, TimeUnit.SECONDS);
				if (!terminated) warn("Analysis did not stop within " + 2 * timeout +
						" seconds; the job in flight may still write to the store");
			}
		} catch (InterruptedException e) {
			warn("Interrupted waiting for executor to shut down", e);
			Thread.currentThread().interrupt();
			terminated = executor.isTerminated();
		} finally {
			executor = null;
		}

		return terminated;
	}
}
