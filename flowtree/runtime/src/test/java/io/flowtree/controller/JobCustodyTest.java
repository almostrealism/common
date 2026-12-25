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
import io.flowtree.node.LabeledTestJob;
import io.flowtree.node.NodeGroup;
import io.flowtree.node.NodeStatusReport;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.time.Instant;
import java.util.Map;
import java.util.Set;

import static io.flowtree.node.NodeGroupFixture.LINUX;
import static io.flowtree.node.NodeGroupFixture.connectPeer;
import static io.flowtree.node.NodeGroupFixture.linuxWorker;
import static io.flowtree.node.NodeGroupFixture.newGroup;
import static io.flowtree.node.NodeGroupFixture.queueJob;
import static io.flowtree.node.NodeGroupFixture.relay;

/**
 * Tests for {@link JobCustody}: where the controller's group finds a job that no worker has
 * started, against real {@link NodeGroup} queues, real relay hand-offs and peers whose
 * {@link NodeStatusReport status} is set as a worker would report it. The group, its peers and
 * the relay are built through {@link io.flowtree.node.NodeGroupFixture}.
 *
 * @author Michael Murray
 */
public class JobCustodyTest extends TestSuiteBase {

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

	/** A worker whose labels do not match is not counted as busy or free for the job. */
	@Test(timeout = 30000)
	public void queuedJobWithNoEligibleWorkerIsNotWaiting() throws Exception {
		NodeGroup group = newGroup();
		try {
			connectPeer(group, 1001, new NodeStatusReport(true, Map.of("platform", "macos"),
					0, 1, Set.of()));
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
}
