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

package io.flowtree.controller;

import io.flowtree.msg.NodeProxy;
import io.flowtree.node.NodeGroup;
import io.flowtree.node.NodeStatusReport;
import io.flowtree.node.RelayHandOffs;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Where a job the controller accepted, and no worker has started, currently sits, as far as the
 * controller's {@link NodeGroup} can tell, and whether a worker able to run it is free.
 *
 * <p>A job that has not started is in one of three situations, and only one of them is a loss:
 * it is still in one of the controller's own queues; a connected peer holds it (queued behind
 * the peer's running work, or about to start); or nothing holds it — it was handed to a peer that
 * has since disconnected or that no longer lists it, or it never reached any queue after the
 * controller restarted. {@link #of} decides which from the group's queues, its record of
 * {@link RelayHandOffs relay hand-offs}, and the {@link NodeStatusReport status} each connected
 * peer last reported, including the task ids it holds. A connected peer whose status does not
 * list its held jobs — a build that does not report them, or a worker that has just reconnected
 * and not reported yet (its earlier proxy reads as disconnected, while it may still hold the job)
 * — leaves the answer {@link Place#UNKNOWN} for a job no other queue holds, rather than a guess.</p>
 *
 * <p>For a job that is still held somewhere, {@link #capacity()} says whether it is only waiting
 * its turn ({@link Capacity#ALL_BUSY}: every worker that could take it is running other work) or
 * is stuck behind something else ({@link Capacity#WORKER_FREE}: a worker that could run it reports
 * a free slot). {@link #workers()} is the controller's view of every connected worker — its
 * labels, free slots, the jobs it holds and when it last said so — recorded with each escalation
 * so the next undispatched job can be diagnosed from the controller's own record.</p>
 *
 * @author Michael Murray
 * @see LostJobRecovery
 */
public final class JobCustody {

	/**
	 * How long after a hand-off a peer's status report must have been sent before its job list is
	 * trusted to reflect that hand-off. A report built just before the job arrived, and received
	 * just after it was sent, would otherwise read as the peer having dropped it.
	 */
	public static final Duration REPORT_SETTLE = Duration.ofSeconds(60);

	/** Where the job sits. */
	public enum Place {
		/** In a queue of the controller's own group, not yet handed to any peer. */
		CONTROLLER_QUEUE,
		/** Held by a connected peer, by its own report or by an unrefuted hand-off to it. */
		PEER,
		/** No queue on the controller or on any connected peer holds it. */
		NOWHERE,
		/** Not on the controller, and the peers' reports cannot say whether one of them holds it. */
		UNKNOWN
	}

	/** Whether a worker that could run the job is free to start it. */
	public enum Capacity {
		/** A worker that could run the job reports a free slot. */
		WORKER_FREE,
		/** Every worker that could run the job reports that it is running other work. */
		ALL_BUSY,
		/** No connected worker has the job's required labels. */
		NO_ELIGIBLE_WORKER,
		/** The workers have not reported enough to say. */
		UNKNOWN;

		/**
		 * Returns the capacity of one worker from whether it reports a free slot.
		 *
		 * @param free  {@link NodeStatusReport#hasFreeSlot()}
		 * @return  {@link #WORKER_FREE}, {@link #ALL_BUSY}, or {@link #UNKNOWN} when it has not said
		 */
		static Capacity of(Boolean free) {
			if (free == null) return UNKNOWN;
			return free ? WORKER_FREE : ALL_BUSY;
		}
	}

	/** Where the job sits. */
	private final Place place;

	/** Whether a worker that could run it is free. */
	private final Capacity capacity;

	/** Why the job is judged to be where it is, for the escalation message. */
	private final String reason;

	/** The controller's view of each connected worker, one line each. */
	private final List<String> workers;

	/**
	 * Creates a custody finding.
	 *
	 * @param place     where the job sits
	 * @param capacity  whether a worker that could run it is free
	 * @param reason    why the job is judged to be there
	 * @param workers   the controller's view of each connected worker
	 */
	private JobCustody(Place place, Capacity capacity, String reason, List<String> workers) {
		this.place = place;
		this.capacity = capacity;
		this.reason = reason;
		this.workers = Collections.unmodifiableList(new ArrayList<>(workers));
	}

	/**
	 * Returns a finding that knows only whether the job is in a controller queue, for a caller
	 * that has no view of the peers: a job not queued locally is taken to be with a peer, and
	 * nothing is known about the workers' capacity.
	 *
	 * @param queuedLocally  whether the job is in one of the controller's queues
	 * @return  the finding
	 */
	public static JobCustody queuedLocally(boolean queuedLocally) {
		return queuedLocally
				? new JobCustody(Place.CONTROLLER_QUEUE, Capacity.UNKNOWN,
						"it is still queued on the controller", List.of())
				: new JobCustody(Place.PEER, Capacity.UNKNOWN,
						"it was handed to a peer that never reported starting it", List.of());
	}

	/**
	 * Returns a finding that knows nothing about where the job is.
	 *
	 * @return  the finding
	 */
	public static JobCustody unknown() {
		return new JobCustody(Place.UNKNOWN, Capacity.UNKNOWN, "its whereabouts are unknown", List.of());
	}

	/**
	 * Locates the job {@code taskId} from {@code group}'s point of view; see the class
	 * documentation for the rules.
	 *
	 * @param group           the controller's group
	 * @param taskId          the job's task id
	 * @param requiredLabels  the labels a worker needs to run the job; {@code null} or empty
	 *                        when any worker can
	 * @param now             the reference instant for report ages
	 * @return  the finding
	 */
	public static JobCustody of(NodeGroup group, String taskId, Map<String, String> requiredLabels,
								Instant now) {
		List<NodeProxy> peers = new ArrayList<>();
		List<String> workers = new ArrayList<>();
		for (NodeProxy peer : group.getServers()) {
			if (peer == null || !peer.isConnected()) continue;
			peers.add(peer);
			workers.add(peer.describeStatus(now));
		}

		Set<String> held = new LinkedHashSet<>();
		group.appendHeldTaskIds(held);
		if (held.contains(taskId)) {
			return new JobCustody(Place.CONTROLLER_QUEUE, capacityAmong(peers, requiredLabels),
					"it is still queued on the controller", workers);
		}

		for (NodeProxy peer : peers) {
			Set<String> jobs = peer.getStatus().heldJobs();
			if (jobs != null && jobs.contains(taskId)) {
				return new JobCustody(Place.PEER, Capacity.of(peer.getStatus().hasFreeSlot()),
						"the connected worker " + peer + " reports holding it", workers);
			}
		}

		NodeProxy unreporting = peers.stream()
				.filter(peer -> peer.getStatus().heldJobs() == null).findFirst().orElse(null);
		RelayHandOffs.HandOff handOff = group.getHandOffs().get(taskId);
		if (handOff != null) {
			NodeProxy peer = handOff.peer();
			if (peers.stream().noneMatch(connected -> connected == peer)) {
				if (unreporting != null) {
					return new JobCustody(Place.UNKNOWN, Capacity.UNKNOWN, "it was handed to " + peer
							+ " at " + handOff.at() + ", which has since disconnected, and "
							+ unreporting + " does not report the jobs it holds", workers);
				}
				return new JobCustody(Place.NOWHERE, Capacity.UNKNOWN, "it was handed to " + peer
						+ " at " + handOff.at() + ", which has since disconnected, and no queue on"
						+ " the controller or on a connected worker holds it", workers);
			}

			Instant reportedAt = peer.getStatusReportedAt();
			if (peer.getStatus().heldJobs() != null && reportedAt != null
					&& reportedAt.isAfter(handOff.at().plus(REPORT_SETTLE))) {
				return new JobCustody(Place.NOWHERE, Capacity.UNKNOWN, "it was handed to " + peer
						+ " at " + handOff.at() + ", but that worker's status at " + reportedAt
						+ " no longer lists it", workers);
			}

			return new JobCustody(Place.PEER, Capacity.of(peer.getStatus().hasFreeSlot()), "it was handed to " + peer + " at "
					+ handOff.at() + " and that worker has not reported since", workers);
		}

		if (unreporting != null) {
			return new JobCustody(Place.UNKNOWN, Capacity.UNKNOWN, "it is not on the controller,"
					+ " and " + unreporting + " does not report the jobs it holds", workers);
		}
		return new JobCustody(Place.NOWHERE, Capacity.UNKNOWN, "no queue on the controller or on"
				+ " any of the " + peers.size() + " connected workers holds it", workers);
	}

	/**
	 * Returns whether any of {@code peers} that could run a job with {@code requiredLabels} is
	 * free. A peer whose labels are unknown might be one, so its presence keeps the answer from
	 * being {@link Capacity#ALL_BUSY} or {@link Capacity#NO_ELIGIBLE_WORKER}.
	 *
	 * @param peers           the connected peers
	 * @param requiredLabels  the job's required labels
	 * @return  the capacity
	 */
	private static Capacity capacityAmong(List<NodeProxy> peers, Map<String, String> requiredLabels) {
		boolean eligible = false;
		boolean uncertain = false;
		for (NodeProxy peer : peers) {
			Boolean canRun = peer.getStatus().canRun(requiredLabels);
			if (canRun == null) {
				uncertain = true;
			} else if (canRun) {
				eligible = true;
				Capacity capacity = Capacity.of(peer.getStatus().hasFreeSlot());
				if (capacity == Capacity.WORKER_FREE) return capacity;
				if (capacity == Capacity.UNKNOWN) uncertain = true;
			}
		}
		if (uncertain) return Capacity.UNKNOWN;
		return eligible ? Capacity.ALL_BUSY : Capacity.NO_ELIGIBLE_WORKER;
	}

	/**
	 * Returns where the job sits.
	 *
	 * @return the place
	 */
	public Place place() { return place; }

	/**
	 * Returns whether a worker that could run the job is free.
	 *
	 * @return the capacity
	 */
	public Capacity capacity() { return capacity; }

	/**
	 * Returns why the job is judged to be where it is.
	 *
	 * @return the reason
	 */
	public String reason() { return reason; }

	/**
	 * Returns the controller's view of each connected worker, one line each.
	 *
	 * @return the workers; may be empty
	 */
	public List<String> workers() { return workers; }

	/**
	 * Returns whether the job is only waiting its turn: something holds it and every worker that
	 * could run it is running other work.
	 *
	 * @return  {@code true} when the job is held and every eligible worker is busy
	 */
	public boolean isWaitingItsTurn() {
		return (place == Place.CONTROLLER_QUEUE || place == Place.PEER)
				&& capacity == Capacity.ALL_BUSY;
	}

	/**
	 * Describes the finding for an escalation: where the job is, why, what that means for it,
	 * and the controller's view of the connected workers.
	 *
	 * @return  the description
	 */
	public String describe() {
		StringBuilder text = new StringBuilder("Custody: ").append(reason).append(". ");
		switch (place) {
			case CONTROLLER_QUEUE:
				text.append(capacity == Capacity.WORKER_FREE
						? "A connected worker with its required labels reports a free slot, so it is"
								+ " not waiting its turn: the controller is not dispatching it."
						: capacity == Capacity.NO_ELIGIBLE_WORKER
								? "No worker with its required labels has connected. It will run when"
										+ " one does."
								: "No worker with its required labels has been seen to take it.")
						.append(" It is not being re-dispatched (that would duplicate the queued copy).");
				break;
			case PEER:
				if (capacity == Capacity.WORKER_FREE) {
					text.append("That worker reports a free slot, yet has not started it. ");
				}
				text.append("A peer may still have it. It is not being re-dispatched (a second run on"
						+ " the same branch is worse than a late one); resubmit it manually if the"
						+ " peer is confirmed gone.");
				break;
			case NOWHERE:
				text.append("Nothing will run it; resubmit it.");
				break;
			default:
				text.append("It will not be re-dispatched automatically; a human should decide"
						+ " whether to resubmit it.");
		}
		text.append(" Connected workers: ").append(workers.isEmpty() ? "none" : String.join("; ", workers));
		return text.toString();
	}
}
