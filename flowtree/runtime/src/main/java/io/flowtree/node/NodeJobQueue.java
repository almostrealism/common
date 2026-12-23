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

package io.flowtree.node;

import io.flowtree.Server;
import io.flowtree.job.Job;
import io.flowtree.msg.Connection;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * The jobs a {@link Node} holds and has not started, in the order it will take them, and the
 * encoded jobs that failed on it and are retried when it has nothing else to do.
 *
 * <p>Every operation is atomic with respect to the others, so a Node's worker thread, its
 * activity thread and the threads that hand it jobs can share one queue. A thread waiting in
 * {@link #await} is woken when a job is added.</p>
 *
 * @author Michael Murray
 * @see Node
 */
public final class NodeJobQueue {

	/** The queued jobs, earliest first. Also the monitor every operation synchronizes on. */
	private final List<Job> jobs = new ArrayList<>();

	/**
	 * Encoded jobs that failed during execution, retried when the queue is empty; {@code null}
	 * while the retry is disabled.
	 */
	private List<String> failed;

	/** The most failed jobs kept for retry. */
	private int maxFailed;

	/**
	 * Appends {@code j} and wakes a waiting thread.
	 *
	 * @param j  the job; must not be {@code null}
	 * @return  its index in the queue, or -1 when the same job is already queued
	 */
	public int add(Job j) {
		synchronized (jobs) {
			if (jobs.contains(j)) return -1;
			jobs.add(j);
			jobs.notifyAll();
			return jobs.size() - 1;
		}
	}

	/**
	 * Puts {@code j} at the head of the queue and wakes a waiting thread.
	 *
	 * @param j  the job; must not be {@code null}
	 */
	public void addFirst(Job j) {
		synchronized (jobs) {
			jobs.add(0, j);
			jobs.notifyAll();
		}
	}

	/**
	 * Removes and returns the earliest queued job, or, when none is queued, a failed job decoded
	 * for another attempt.
	 *
	 * @return  the job, or {@code null} when there is neither
	 */
	public Job take() {
		synchronized (jobs) {
			if (!jobs.isEmpty()) return jobs.remove(0);
			if (failed == null || failed.isEmpty()) return null;
			return Server.instantiateJobClass(failed.remove(0));
		}
	}

	/**
	 * Removes and returns the next offer {@code dispatch} chooses from the queued jobs, while no
	 * other thread can change them, so that choosing a job and removing it cannot be separated by
	 * another thread taking the same job.
	 *
	 * @param dispatch  chooses which queued job goes to which peer
	 * @param peers     the peer connections the job may be sent to
	 * @return  the offer, whose job is no longer queued, or {@code null} when there is none
	 */
	RelayDispatch.Offer takeOffer(RelayDispatch dispatch, Collection<Connection> peers) {
		synchronized (jobs) {
			RelayDispatch.Offer offer = dispatch.choose(jobs, peers);
			if (offer != null) jobs.remove(offer.job());
			return offer;
		}
	}

	/**
	 * Removes every queued job with task id {@code taskId}.
	 *
	 * @param taskId  the task id
	 * @return  whether any job was removed
	 */
	public boolean removeTask(String taskId) {
		synchronized (jobs) {
			return jobs.removeIf(j -> taskId != null && taskId.equals(j.getTaskId()));
		}
	}

	/**
	 * Returns whether a job with task id {@code taskId} is queued.
	 *
	 * @param taskId  the task id; {@code null} matches nothing
	 * @return  whether it is queued
	 */
	public boolean contains(String taskId) {
		if (taskId == null) return false;
		synchronized (jobs) {
			for (Job j : jobs) {
				if (taskId.equals(j.getTaskId())) return true;
			}
		}
		return false;
	}

	/**
	 * Adds the task id of every queued job to {@code ids}; a job without one is skipped.
	 *
	 * @param ids  receives the task ids
	 */
	public void appendTaskIds(Set<String> ids) {
		synchronized (jobs) {
			for (Job j : jobs) {
				if (j.getTaskId() != null) ids.add(j.getTaskId());
			}
		}
	}

	/**
	 * Returns a copy of the queued jobs, earliest first.
	 *
	 * @return  the copy
	 */
	public List<Job> snapshot() {
		synchronized (jobs) {
			return new ArrayList<>(jobs);
		}
	}

	/**
	 * Returns the number of queued jobs.
	 *
	 * @return  the number
	 */
	public int size() {
		synchronized (jobs) {
			return jobs.size();
		}
	}

	/**
	 * Blocks until a job is queued or {@code millis} elapse; returns at once when one already is.
	 *
	 * @param millis  the longest wait
	 * @throws InterruptedException  if the waiting thread is interrupted
	 */
	public void await(long millis) throws InterruptedException {
		synchronized (jobs) {
			if (jobs.isEmpty()) jobs.wait(millis);
		}
	}

	/**
	 * Keeps up to {@code max} failed jobs for retry; a positive value enables the retry.
	 *
	 * @param max  the most failed jobs kept
	 */
	public void setMaxFailed(int max) {
		synchronized (jobs) {
			this.maxFailed = max;
			if (max > 0 && failed == null) failed = new ArrayList<>();
		}
	}

	/**
	 * Keeps an encoded failed job for retry, dropping the newest beyond the limit.
	 *
	 * @param data  the encoded job
	 * @return  the number of failed jobs kept, or -1 when the retry is disabled
	 */
	public int addFailed(String data) {
		synchronized (jobs) {
			if (failed == null) return -1;
			failed.add(data);
			if (failed.size() > maxFailed) failed.remove(failed.size() - 1);
			return failed.size();
		}
	}

	/**
	 * Returns a copy of the encoded failed jobs kept for retry.
	 *
	 * @return  the copy, or {@code null} while the retry is disabled
	 */
	public List<String> failedSnapshot() {
		synchronized (jobs) {
			return failed == null ? null : new ArrayList<>(failed);
		}
	}
}
