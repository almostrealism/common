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

import io.flowtree.msg.NodeProxy;

import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * The most recent relay hand-off of each job a {@link NodeGroup} sent to a peer: which peer
 * accepted it and when.
 *
 * <p>Once a job leaves a group's queues, the hand-off is the only thing the group knows about
 * where it went. {@link JobCustody#of} reads it to tell a job a connected peer accepted from
 * one handed to a peer that has since disconnected, and therefore held by no queue at all.</p>
 *
 * <p>The ledger is bounded to the {@link #capacity} most recent hand-offs, so a long-lived
 * controller does not accumulate one entry per job it ever relayed. A job old enough to have
 * been evicted is reported as having no hand-off, which {@link JobCustody#of} treats as
 * unknown unless every connected peer reports what it holds.</p>
 *
 * @author Michael Murray
 * @see Node#relayJobToPeer(io.flowtree.msg.Connection)
 */
public final class RelayHandOffs {

	/** The default number of hand-offs remembered. */
	public static final int DEFAULT_CAPACITY = 4096;

	/**
	 * One hand-off: the peer that accepted the job, and when.
	 *
	 * @param peer  the peer the job was sent to
	 * @param at    when the send completed
	 */
	public record HandOff(NodeProxy peer, Instant at) { }

	/** The most hand-offs remembered before the oldest is evicted. */
	private final int capacity;

	/** Task id to its most recent hand-off, oldest first. */
	private final LinkedHashMap<String, HandOff> handOffs = new LinkedHashMap<>();

	/**
	 * Task ids whose latest hand-off the receiving peer has listed as held in a status report.
	 * Such a job has reached the peer, so a later report that no longer lists it means the job
	 * finished, not that the report predates its arrival.
	 */
	private final Set<String> acknowledged = new HashSet<>();

	/** Creates a ledger of {@link #DEFAULT_CAPACITY} hand-offs. */
	public RelayHandOffs() {
		this(DEFAULT_CAPACITY);
	}

	/**
	 * Creates a ledger.
	 *
	 * @param capacity  the most hand-offs remembered; at least one
	 */
	public RelayHandOffs(int capacity) {
		this.capacity = Math.max(1, capacity);
	}

	/**
	 * Records that the job {@code taskId} was accepted by {@code peer} at {@code at}, replacing any
	 * earlier hand-off of the same job. Does nothing for a {@code null} task id or peer.
	 *
	 * @param taskId  the job's task id
	 * @param peer    the peer that accepted it
	 * @param at      when it was accepted
	 */
	public synchronized void record(String taskId, NodeProxy peer, Instant at) {
		if (taskId == null || peer == null) return;
		handOffs.remove(taskId);
		acknowledged.remove(taskId);
		handOffs.put(taskId, new HandOff(peer, at));
		while (handOffs.size() > capacity) {
			Map.Entry<String, HandOff> eldest = handOffs.entrySet().iterator().next();
			handOffs.remove(eldest.getKey());
			acknowledged.remove(eldest.getKey());
		}
	}

	/**
	 * Notes a status report from {@code peer}: every job handed to it that the report lists as
	 * held has reached it. Called for each report as it arrives, so a job that starts and finishes
	 * between two dispatch decisions is still seen in the report its worker sent on starting it.
	 *
	 * @param peer  the peer that reported
	 * @param held  the task ids the report lists as held, or {@code null} when it lists none
	 */
	public synchronized void acknowledge(NodeProxy peer, Set<String> held) {
		if (peer == null || held == null) return;
		for (String taskId : held) {
			HandOff handOff = handOffs.get(taskId);
			if (handOff != null && handOff.peer() == peer) acknowledged.add(taskId);
		}
	}

	/**
	 * Returns the most recent hand-off of the job {@code taskId}.
	 *
	 * @param taskId  the job's task id
	 * @return  the hand-off, or {@code null} when none is remembered
	 */
	public synchronized HandOff get(String taskId) {
		return taskId == null ? null : handOffs.get(taskId);
	}

	/**
	 * Returns how many jobs were handed to {@code peer} that its latest status report cannot yet
	 * reflect: hand-offs its report does not list, made too recently before the report for it to
	 * have included them ({@link JobCustody#REPORT_SETTLE}), and never {@link #acknowledge listed}
	 * by an earlier report. Each such job is about to occupy one of the free slots the report
	 * counts, so the slot is no longer free for another job. A job an earlier report listed has
	 * already been counted by the peer itself; its absence now means it finished.
	 *
	 * <p>A peer that has never reported has no report to discount, so the answer is 0; a report
	 * that does not list held jobs counts every hand-off since the settle window before it.</p>
	 *
	 * @param peer  the peer
	 * @return  the number of hand-offs its report does not yet account for
	 */
	public synchronized int countAwaitingReport(NodeProxy peer) {
		Instant reportedAt = peer == null ? null : peer.getStatusReportedAt();
		if (reportedAt == null) return 0;

		Set<String> held = peer.getStatus().heldJobs();
		Instant since = reportedAt.minus(JobCustody.REPORT_SETTLE);
		int count = 0;
		for (Map.Entry<String, HandOff> entry : handOffs.entrySet()) {
			HandOff handOff = entry.getValue();
			if (handOff.peer() != peer || handOff.at().isBefore(since)) continue;
			if (acknowledged.contains(entry.getKey())) continue;
			if (held == null || !held.contains(entry.getKey())) count++;
		}
		return count;
	}

	/**
	 * Returns how many of {@code peer}'s execution slots are free for another job: the free slots
	 * of its latest report, less the hand-offs that report does not yet reflect
	 * ({@link #countAwaitingReport}).
	 *
	 * @param peer  the peer
	 * @return  the free slots, or {@code null} when the peer's report does not say
	 */
	public Integer freeSlotsOf(NodeProxy peer) {
		NodeStatusReport status = peer.getStatus();
		Integer free = status.freeSlots();
		if (free == null) {
			Boolean idle = status.hasFreeSlot();
			if (idle == null) return null;
			free = idle ? 1 : 0;
		}
		return free - countAwaitingReport(peer);
	}
}
