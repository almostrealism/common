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
import io.flowtree.job.JobFactory;
import io.flowtree.msg.Connection;
import io.flowtree.msg.NodeProxy;
import io.flowtree.test.HeaderOnlySocket;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * Tests for {@link JobCustody}: where the controller's group finds a job that no worker has
 * started, against real {@link NodeGroup} queues, real relay hand-offs and peers whose
 * {@link NodeStatusReport status} is set as a worker would report it.
 *
 * @author Michael Murray
 */
public class JobCustodyTest extends TestSuiteBase {

	/** Labels every eligible test worker reports, and every test job requires. */
	public static final Map<String, String> LINUX = Map.of("platform", "linux");

	/**
	 * Creates a controller-like group with no worker nodes of its own, whose run loop is not
	 * started, so its queues hold exactly what a test puts in them.
	 *
	 * @return the group
	 */
	public static NodeGroup newGroup() {
		Properties p = new Properties();
		p.setProperty("server.port", "0");
		p.setProperty("nodes.initial", "0");
		p.setProperty("servers.total", "0");
		return new NodeGroup(p, new NoJobs());
	}

	/**
	 * Connects a peer to {@code group} that reports the given status.
	 *
	 * @param group   the group the peer connects to
	 * @param port    a port unique among the group's peers, which tells peers apart
	 * @param status  the status the peer reports, or {@code null} for none
	 * @return the peer
	 * @throws Exception if the proxy cannot be created
	 */
	public static NodeProxy connectPeer(NodeGroup group, int port, NodeStatusReport status) throws Exception {
		NodeProxy peer = new NodeProxy(new PortSocket(port));
		peer.flushQueue();
		group.addServer(peer);
		if (status != null) peer.setStatus(status);
		return peer;
	}

	/**
	 * Builds the status a Linux worker with one execution slot reports.
	 *
	 * @param free  whether its slot is free
	 * @param jobs  the task ids it holds, or {@code null} for a build that does not report them
	 * @return the status
	 */
	public static NodeStatusReport linuxWorker(boolean free, Set<String> jobs) {
		return new NodeStatusReport(!free, LINUX, free ? 1 : 0, 1, jobs, null);
	}

	/**
	 * Queues a job requiring {@link #LINUX} in {@code group}'s own queue, as the run loop does
	 * with an accepted job before it is relayed.
	 *
	 * @param group   the group
	 * @param taskId  the job's task id
	 */
	public static void queueJob(NodeGroup group, String taskId) {
		group.addJob(new LabeledTestJob(taskId, LINUX));
	}

	/**
	 * A burst of submissions queued on the controller while every worker able to run them is
	 * busy is waiting its turn — every job of the burst is found on the controller, and none
	 * reads as lost.
	 */
	@Test(timeout = 30000)
	public void burstQueuedBehindBusyWorkersIsWaitingItsTurn() throws Exception {
		NodeGroup group = newGroup();
		try {
			connectPeer(group, 1001, linuxWorker(false, Set.of("job-running")));
			connectPeer(group, 1002, linuxWorker(false, Set.of("job-running-2")));
			for (int i = 0; i < 12; i++) {
				queueJob(group, "burst-" + i);
			}

			for (int i = 0; i < 12; i++) {
				JobCustody custody = JobCustody.of(group, "burst-" + i, LINUX, Instant.now());
				Assert.assertEquals(JobCustody.Place.CONTROLLER_QUEUE, custody.place());
				Assert.assertEquals(JobCustody.Capacity.ALL_BUSY, custody.capacity());
				Assert.assertTrue("burst-" + i + " is only waiting its turn", custody.isWaitingItsTurn());
			}
		} finally {
			group.stop();
		}
	}

	/** A queued job with an idle eligible worker is not waiting its turn: it is not being dispatched. */
	@Test(timeout = 30000)
	public void queuedJobWithIdleEligibleWorkerIsNotWaiting() throws Exception {
		NodeGroup group = newGroup();
		try {
			connectPeer(group, 1001, linuxWorker(false, Set.of()));
			connectPeer(group, 1002, linuxWorker(true, Set.of()));
			group.addJob(new LabeledTestJob("job-stuck", LINUX));

			JobCustody custody = JobCustody.of(group, "job-stuck", LINUX, Instant.now());
			Assert.assertEquals(JobCustody.Place.CONTROLLER_QUEUE, custody.place());
			Assert.assertEquals(JobCustody.Capacity.WORKER_FREE, custody.capacity());
			Assert.assertFalse(custody.isWaitingItsTurn());
			Assert.assertTrue("the escalation says the controller is not dispatching it",
					custody.describe().contains("not dispatching it"));
			Assert.assertEquals("both workers are listed", 2, custody.workers().size());
		} finally {
			group.stop();
		}
	}

	/**
	 * A worker whose only free slot was just promised to another job, in a hand-off its report
	 * does not yet reflect, is not free: custody counts its slots as the relay does
	 * ({@link RelayHandOffs#freeSlotsOf}), so a job queued behind that hand-off is waiting its
	 * turn rather than reading as one the controller fails to dispatch.
	 */
	@Test(timeout = 30000)
	public void slotTakenByAwaitedHandOffIsNotFree() throws Exception {
		NodeGroup group = newGroup();
		try {
			connectPeer(group, 1001, linuxWorker(false, Set.of()));
			NodeProxy idle = connectPeer(group, 1002, linuxWorker(true, Set.of()));
			group.getHandOffs().record("job-sent", idle, Instant.now());
			queueJob(group, "job-next");

			Assert.assertEquals("the relay sees no free slot", Integer.valueOf(0),
					group.getHandOffs().freeSlotsOf(idle));
			JobCustody custody = JobCustody.of(group, "job-next", LINUX, Instant.now());
			Assert.assertEquals(JobCustody.Place.CONTROLLER_QUEUE, custody.place());
			Assert.assertEquals(JobCustody.Capacity.ALL_BUSY, custody.capacity());
			Assert.assertTrue(custody.isWaitingItsTurn());
		} finally {
			group.stop();
		}
	}

	/** A worker whose labels do not match is not counted as busy or free for the job. */
	@Test(timeout = 30000)
	public void queuedJobWithNoEligibleWorkerIsNotWaiting() throws Exception {
		NodeGroup group = newGroup();
		try {
			connectPeer(group, 1001, new NodeStatusReport(true, Map.of("platform", "macos"),
					0, 1, Set.of(), null));
			group.addJob(new LabeledTestJob("job-linux", LINUX));

			JobCustody custody = JobCustody.of(group, "job-linux", LINUX, Instant.now());
			Assert.assertEquals(JobCustody.Capacity.NO_ELIGIBLE_WORKER, custody.capacity());
			Assert.assertFalse(custody.isWaitingItsTurn());
		} finally {
			group.stop();
		}
	}

	/** A worker that does not report its labels keeps the capacity unknown, not "all busy". */
	@Test(timeout = 30000)
	public void workerWithUnreportedLabelsLeavesCapacityUnknown() throws Exception {
		NodeGroup group = newGroup();
		try {
			connectPeer(group, 1001, linuxWorker(false, Set.of()));
			connectPeer(group, 1002, null);
			group.addJob(new LabeledTestJob("job-q", LINUX));

			JobCustody custody = JobCustody.of(group, "job-q", LINUX, Instant.now());
			Assert.assertEquals(JobCustody.Capacity.UNKNOWN, custody.capacity());
			Assert.assertFalse(custody.isWaitingItsTurn());
		} finally {
			group.stop();
		}
	}

	/**
	 * A job relayed to a worker that reports holding it while its slot is busy is with that
	 * worker and waiting its turn; the hand-off goes through the real relay path.
	 */
	@Test(timeout = 30000)
	public void jobHeldByBusyWorkerIsWaitingItsTurn() throws Exception {
		NodeGroup group = newGroup();
		try {
			NodeProxy peer = connectPeer(group, 1001, linuxWorker(false, Set.of("job-x", "job-run")));
			relay(group, peer, "job-x");

			JobCustody custody = JobCustody.of(group, "job-x", LINUX, Instant.now());
			Assert.assertEquals(JobCustody.Place.PEER, custody.place());
			Assert.assertTrue(custody.isWaitingItsTurn());
		} finally {
			group.stop();
		}
	}

	/**
	 * A job relayed to a worker that then restarts — its connection drops, and its queue with
	 * it — is held by no queue anywhere.
	 */
	@Test(timeout = 30000)
	public void jobHandedToWorkerThatRestartedIsNowhere() throws Exception {
		NodeGroup group = newGroup();
		try {
			NodeProxy peer = connectPeer(group, 1001, linuxWorker(false, Set.of()));
			relay(group, peer, "job-r");
			Assert.assertSame("the relay recorded the hand-off",
					peer, group.getHandOffs().get("job-r").peer());

			JobCustody before = JobCustody.of(group, "job-r", LINUX, Instant.now());
			Assert.assertEquals("until the worker reports, the hand-off stands",
					JobCustody.Place.PEER, before.place());

			group.removeServer(peer);
			connectPeer(group, 1002, linuxWorker(true, Set.of()));

			JobCustody after = JobCustody.of(group, "job-r", LINUX, Instant.now());
			Assert.assertEquals(JobCustody.Place.NOWHERE, after.place());
			Assert.assertTrue(after.describe().contains("since disconnected"));
		} finally {
			group.stop();
		}
	}

	/**
	 * A job relayed to a worker whose connection drops and comes back without a restart: the old
	 * proxy reads as disconnected, but the new proxy has not reported yet and may still hold the
	 * job, so its custody is unknown. Once the reconnected worker reports, its list decides.
	 */
	@Test(timeout = 30000)
	public void jobHandedToReconnectedWorkerWithoutReportIsUnknown() throws Exception {
		NodeGroup group = newGroup();
		try {
			NodeProxy peer = connectPeer(group, 1001, linuxWorker(false, Set.of("job-c")));
			relay(group, peer, "job-c");
			group.removeServer(peer);

			NodeProxy reconnected = connectPeer(group, 1002, null);
			Assert.assertNull(reconnected.getStatus().heldJobs());
			JobCustody unreported = JobCustody.of(group, "job-c", LINUX, Instant.now());
			Assert.assertEquals(JobCustody.Place.UNKNOWN, unreported.place());
			Assert.assertEquals(JobCustody.Capacity.UNKNOWN, unreported.capacity());
			Assert.assertTrue(unreported.reason(), unreported.reason().contains("since disconnected"));
			Assert.assertTrue(unreported.reason(),
					unreported.reason().contains(reconnected + " does not report the jobs it holds"));
			Assert.assertFalse(unreported.isWaitingItsTurn());

			reconnected.setStatus(linuxWorker(false, Set.of("job-c")));
			JobCustody kept = JobCustody.of(group, "job-c", LINUX, Instant.now());
			Assert.assertEquals(JobCustody.Place.PEER, kept.place());
			Assert.assertTrue(kept.isWaitingItsTurn());

			reconnected.setStatus(linuxWorker(true, Set.of()));
			JobCustody dropped = JobCustody.of(group, "job-c", LINUX, Instant.now());
			Assert.assertEquals(JobCustody.Place.NOWHERE, dropped.place());
			Assert.assertTrue(dropped.describe().contains("since disconnected"));
		} finally {
			group.stop();
		}
	}

	/**
	 * A worker that reports, well after accepting a job, that it no longer holds it has dropped
	 * it; a report sent too soon after the hand-off to reflect it does not count.
	 */
	@Test(timeout = 30000)
	public void workerReportThatOmitsHandedOffJobIsNowhereOnceSettled() throws Exception {
		NodeGroup group = newGroup();
		try {
			NodeProxy peer = connectPeer(group, 1001, null);
			group.getHandOffs().record("job-d", peer, Instant.now());
			peer.setStatus(linuxWorker(true, Set.of()));
			Assert.assertEquals("a report sent right after the hand-off may predate it",
					JobCustody.Place.PEER, JobCustody.of(group, "job-d", LINUX, Instant.now()).place());

			group.getHandOffs().record("job-d", peer,
					Instant.now().minus(JobCustody.REPORT_SETTLE).minusSeconds(5));
			peer.setStatus(linuxWorker(true, Set.of()));
			JobCustody custody = JobCustody.of(group, "job-d", LINUX, Instant.now());
			Assert.assertEquals(JobCustody.Place.NOWHERE, custody.place());
			Assert.assertTrue(custody.describe().contains("no longer lists it"));
		} finally {
			group.stop();
		}
	}

	/**
	 * After a controller restart the new group has no hand-off records. A pending job that no
	 * connected worker reports holding is held nowhere; one a worker still reports is with it;
	 * and with a worker that does not report its jobs the answer is unknown, not "lost".
	 */
	@Test(timeout = 30000)
	public void afterControllerRestartCustodyComesFromWorkerReports() throws Exception {
		NodeGroup restarted = newGroup();
		try {
			connectPeer(restarted, 1001, linuxWorker(false, Set.of("job-kept")));

			Assert.assertEquals(JobCustody.Place.PEER,
					JobCustody.of(restarted, "job-kept", LINUX, Instant.now()).place());
			Assert.assertEquals(JobCustody.Place.NOWHERE,
					JobCustody.of(restarted, "job-dropped", LINUX, Instant.now()).place());

			connectPeer(restarted, 1002, new NodeStatusReport(false, LINUX));
			Assert.assertEquals(JobCustody.Place.UNKNOWN,
					JobCustody.of(restarted, "job-dropped", LINUX, Instant.now()).place());
		} finally {
			restarted.stop();
		}
	}

	/**
	 * A group reports, as held, the jobs in its own queue, its relay node and its accepted
	 * factories, which is what a worker's status carries to the controller.
	 */
	@Test(timeout = 30000)
	public void groupReportsEveryJobItHolds() {
		NodeGroup group = newGroup();
		try {
			group.addJob(new LabeledTestJob("in-group-queue"));
			group.getRelayNode().addJob(new LabeledTestJob("in-relay-queue"));

			Set<String> held = new LinkedHashSet<>();
			group.appendHeldTaskIds(held);
			Assert.assertTrue(held.containsAll(List.of("in-group-queue", "in-relay-queue")));
			Assert.assertEquals(0, group.getFreeSlotCount());
		} finally {
			group.stop();
		}
	}

	/**
	 * A peer's diagnostics say how current its status is: before it reports, the status age is
	 * absent ({@code reportedAt} is null and the description says it never reported); once it
	 * reports, the time is recorded and the description gives the report's age.
	 */
	@Test(timeout = 30000)
	public void peerStatusDiagnosticsCarryReportAge() throws Exception {
		NodeGroup group = newGroup();
		try {
			NodeProxy peer = connectPeer(group, 1001, null);
			Assert.assertNull(peer.getStatusReportedAt());
			Assert.assertTrue(peer.toJson().get("reportedAt").isNull());
			Assert.assertTrue(peer.toJson().get("connected").asBoolean());
			Assert.assertTrue(peer.describeStatus(Instant.now()).endsWith(" (never reported)"));

			Instant before = Instant.now();
			peer.setStatus(linuxWorker(false, Set.of("job-held")));
			Instant reportedAt = peer.getStatusReportedAt();
			Assert.assertNotNull(reportedAt);
			Assert.assertFalse(reportedAt.isBefore(before));
			Assert.assertEquals(reportedAt.toString(), peer.toJson().get("reportedAt").asText());

			String described = peer.describeStatus(reportedAt.plusSeconds(40));
			Assert.assertTrue(described, described.startsWith(peer.toString() + " "));
			Assert.assertTrue(described, described.contains(peer.getStatus().describe()));
			Assert.assertTrue(described, described.endsWith(" reported 40s ago"));
		} finally {
			group.stop();
		}
	}

	/**
	 * Relays {@code taskId} from {@code group}'s relay node to {@code peer} through
	 * {@link Node#relayJobToPeer(Connection)}, with a connection whose send succeeds.
	 *
	 * @param group   the relaying group
	 * @param peer    the peer the job goes to
	 * @param taskId  the job's task id
	 * @throws IOException never; declared by {@link Connection}
	 */
	private static void relay(NodeGroup group, NodeProxy peer, String taskId) throws IOException {
		Node relayNode = group.getRelayNode();
		relayNode.addJob(new LabeledTestJob(taskId, LINUX));
		Assert.assertTrue(relayNode.relayJobToPeer(new AcceptingConnection(relayNode, peer)));
	}

	/** A socket for a header-only proxy, distinguished from its siblings by its port. */
	private static final class PortSocket extends HeaderOnlySocket {
		/** The port this socket reports. */
		private final int port;

		/**
		 * Creates the socket.
		 *
		 * @param port the port it reports
		 */
		PortSocket(int port) { this.port = port; }

		@Override
		public int getPort() { return port; }
	}

	/** A connection over a real proxy whose job send succeeds without writing anything. */
	private static final class AcceptingConnection extends Connection {
		/**
		 * Creates the connection.
		 *
		 * @param node   the local node
		 * @param proxy  the peer's proxy
		 * @throws IOException never; declared by the superclass constructor
		 */
		AcceptingConnection(Node node, NodeProxy proxy) throws IOException {
			super(node, proxy, 5);
		}

		/**
		 * Accepts the job.
		 *
		 * @param j the job handed to the peer
		 */
		@Override
		public void sendJob(Job j) { }
	}

	/** A default factory that never produces a job, so the group's queues stay as tests set them. */
	private static final class NoJobs implements JobFactory {
		@Override
		public String getTaskId() { return "no-jobs"; }

		@Override
		public Job nextJob() { return null; }

		@Override
		public Job createJob(String data) { return null; }

		@Override
		public String encode() { return NoJobs.class.getName(); }

		@Override
		public String getName() { return "no-jobs"; }

		@Override
		public void set(String key, String value) { }

		@Override
		public double getCompleteness() { return 0; }

		@Override
		public boolean isComplete() { return false; }

		@Override
		public void setPriority(double p) { }

		@Override
		public double getPriority() { return 1; }

		@Override
		public CompletableFuture<Void> getCompletableFuture() { return null; }
	}
}
