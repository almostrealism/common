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

import io.flowtree.job.Job;
import io.flowtree.msg.Connection;
import io.flowtree.msg.NodeProxy;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * How a relay {@link Node} chooses which of its queued jobs to send next, and to which peer.
 *
 * <p>A relay Node holds the jobs its group cannot run itself — on the controller, every accepted
 * job — until a worker can start them. Each pass offers <em>the earliest queued job that some
 * connected worker can start now</em> to such a worker: one whose latest
 * {@link NodeStatusReport status} has the job's required labels and a free slot that no earlier
 * hand-off has already taken ({@link RelayHandOffs#countAwaitingReport}). A job no worker can
 * start now keeps its place in the queue, and a later job that some worker can start is not held
 * behind it. A worker that reports no free slot is never offered a job: a job pushed to a busy
 * worker waits behind that worker's running job, however long it runs, while other workers sit
 * idle, and nothing offers it again.</p>
 *
 * <p>A peer that has never reported a status (a build that does not report one) is offered a job
 * only when no reporting peer has the job's labels, so a fleet of such builds is still served the
 * way it always was. A job offered before ({@link RelayHandOffs#get} has a hand-off for it) is a
 * re-offer: the worker that first took it may still hold it, so it goes only to a peer that
 * {@linkplain NodeStatusReport#isClaimingStarts() claims each start} from the controller, which lets
 * exactly one of the two copies start.</p>
 *
 * @author Michael Murray
 * @see Node#dispatchQueued()
 */
final class RelayDispatch {

	/**
	 * A job and the peer it should be sent to.
	 *
	 * @param job   the queued job
	 * @param peer  the connection to a worker that can start it now
	 */
	record Offer(Job job, Connection peer) { }

	/** The group's record of earlier hand-offs, which says what each peer has been promised. */
	private final RelayHandOffs handOffs;

	/**
	 * Creates the dispatch of a relay Node in a group that records its hand-offs in
	 * {@code handOffs}.
	 *
	 * @param handOffs  the group's hand-off ledger
	 */
	RelayDispatch(RelayHandOffs handOffs) {
		this.handOffs = handOffs;
	}

	/**
	 * Chooses the next offer; see the class documentation.
	 *
	 * @param queue  the relay Node's queued jobs, earliest first
	 * @param peers  the relay Node's peer connections
	 * @return  the offer, or {@code null} when no queued job can be started by any peer now
	 */
	Offer choose(List<Job> queue, Collection<Connection> peers) {
		for (Job job : queue) {
			boolean reoffer = handOffs.get(job.getTaskId()) != null;
			List<Connection> ready = new ArrayList<>();
			List<Connection> unreported = new ArrayList<>();
			boolean eligibleReporter = false;

			for (Connection c : peers) {
				NodeProxy peer = c.getNodeProxy();
				if (peer == null || !peer.isConnected()) continue;

				if (peer.getStatusReportedAt() == null) {
					if (!reoffer) unreported.add(c);
					continue;
				}

				NodeStatusReport status = peer.getStatus();
				if (!Boolean.TRUE.equals(status.canRun(job.getRequiredLabels()))) continue;
				if (reoffer && !status.isClaimingStarts()) continue;
				eligibleReporter = true;

				Integer free = handOffs.freeSlotsOf(peer);
				if (free != null && free > 0) ready.add(c);
			}

			if (!ready.isEmpty()) return new Offer(job, pick(ready));
			if (!eligibleReporter && !unreported.isEmpty()) return new Offer(job, pick(unreported));
		}
		return null;
	}

	/**
	 * Returns one of {@code candidates} at random, so offers spread across equally able workers.
	 *
	 * @param candidates  a non-empty list
	 * @return  the chosen candidate
	 */
	private static Connection pick(List<Connection> candidates) {
		return candidates.get(Node.random.nextInt(candidates.size()));
	}
}
