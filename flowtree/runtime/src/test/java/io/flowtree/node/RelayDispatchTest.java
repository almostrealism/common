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
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Tests for how the controller's relay {@link Node} moves its queue to workers through
 * {@link Node#dispatchQueued()} and {@link RelayDispatch}: first-come among the jobs a worker can
 * run, never onto a worker with no free slot, a job offered again only to a worker that claims its
 * starts, and peers that never report still served when no reporting peer can run a job.
 *
 * <p>The relay used to push each job to a random peer whether or not that peer was busy, and a
 * job pushed to a busy worker waited behind that worker's running session while other workers
 * sat idle. These tests drive a real group's relay node against connections that record what
 * they are sent, with each worker's status set as the worker reports it.</p>
 *
 * @author Michael Murray
 */
public class RelayDispatchTest extends TestSuiteBase {

	/** Labels every test worker reports. */
	private static final Map<String, String> LINUX = JobCustodyTest.LINUX;

	/**
	 * Builds the status of a Linux worker with one slot that claims each start.
	 *
	 * @param free  whether its slot is free
	 * @param jobs  the task ids it holds
	 * @return the status
	 */
	private static NodeStatusReport claimingWorker(boolean free, Set<String> jobs) {
		return new NodeStatusReport(!free, LINUX, free ? 1 : 0, 1, jobs, Boolean.TRUE);
	}

	/**
	 * Two workers, one running a long job, and a queue of three: the free worker gets the first
	 * job, nothing is pushed onto the busy worker, the rest wait on the controller in order, and
	 * the moment the long job's worker reports a free slot it is given the next job in line.
	 *
	 * @throws Exception if a proxy cannot be created
	 */
	@Test(timeout = 30000)
	public void twoWorkersOneLongJobAndAQueue() throws Exception {
		NodeGroup group = JobCustodyTest.newGroup();
		try {
			NodeProxy busy = JobCustodyTest.connectPeer(group, 1001, claimingWorker(false, Set.of("long")));
			NodeProxy idle = JobCustodyTest.connectPeer(group, 1002, claimingWorker(true, Set.of()));
			Node relay = group.getRelayNode();
			RecordingConnection toBusy = connect(relay, busy, 1);
			RecordingConnection toIdle = connect(relay, idle, 2);
			for (String id : List.of("job-1", "job-2", "job-3")) {
				relay.addJob(new LabeledTestJob(id, LINUX));
			}

			Assert.assertTrue(relay.dispatchQueued());
			Assert.assertEquals(List.of("job-1"), toIdle.sent);
			Assert.assertEquals("nothing is pushed onto a busy worker", List.of(), toBusy.sent);

			Assert.assertFalse("the idle worker's slot is taken by the job just handed to it",
					relay.dispatchQueued());
			idle.setStatus(claimingWorker(false, Set.of("job-1")));
			Assert.assertFalse(relay.dispatchQueued());
			Assert.assertEquals("the rest wait on the controller, in order",
					List.of("job-2", "job-3"), relay.jobs.snapshot().stream().map(Job::getTaskId).toList());

			busy.setStatus(claimingWorker(true, Set.of()));
			Assert.assertTrue(relay.dispatchQueued());
			Assert.assertEquals("the freed worker gets the next job in line", List.of("job-2"), toBusy.sent);
			Assert.assertEquals(List.of("job-1"), toIdle.sent);
		} finally {
			group.stop();
		}
	}

	/**
	 * A job no worker can run now keeps its place without holding back a later job a free worker
	 * can run.
	 *
	 * @throws Exception if a proxy cannot be created
	 */
	@Test(timeout = 30000)
	public void ineligibleHeadDoesNotBlockLaterJob() throws Exception {
		NodeGroup group = JobCustodyTest.newGroup();
		try {
			NodeProxy worker = JobCustodyTest.connectPeer(group, 1001, claimingWorker(true, Set.of()));
			Node relay = group.getRelayNode();
			RecordingConnection toWorker = connect(relay, worker, 1);
			relay.addJob(new LabeledTestJob("needs-gpu", Map.of("gpu", "true")));
			relay.addJob(new LabeledTestJob("linux-job", LINUX));

			Assert.assertTrue(relay.dispatchQueued());
			Assert.assertEquals(List.of("linux-job"), toWorker.sent);
			Assert.assertTrue("the job no worker can run keeps its place", relay.hasJob("needs-gpu"));
		} finally {
			group.stop();
		}
	}

	/**
	 * A job handed to a worker before is offered again only to a worker with a free slot that
	 * claims each start, so the worker that first took it cannot also run it; a free worker that
	 * does not claim starts is passed over.
	 *
	 * @throws Exception if a proxy cannot be created
	 */
	@Test(timeout = 30000)
	public void reofferGoesOnlyToFreeClaimingWorker() throws Exception {
		NodeGroup group = JobCustodyTest.newGroup();
		try {
			NodeProxy holder = JobCustodyTest.connectPeer(group, 1001,
					claimingWorker(false, Set.of("long", "stuck")));
			NodeProxy legacy = JobCustodyTest.connectPeer(group, 1002,
					new NodeStatusReport(false, LINUX, 1, 1, Set.of(), Boolean.FALSE));
			NodeProxy claiming = JobCustodyTest.connectPeer(group, 1003, claimingWorker(true, Set.of()));
			Node relay = group.getRelayNode();
			RecordingConnection toHolder = connect(relay, holder, 1);
			RecordingConnection toLegacy = connect(relay, legacy, 2);
			RecordingConnection toClaiming = connect(relay, claiming, 3);
			group.getHandOffs().record("stuck", holder, Instant.now().minusSeconds(600));

			relay.addJob(new LabeledTestJob("stuck", LINUX));
			Assert.assertTrue(relay.dispatchQueued());
			Assert.assertEquals(List.of("stuck"), toClaiming.sent);
			Assert.assertEquals(List.of(), toLegacy.sent);
			Assert.assertEquals(List.of(), toHolder.sent);
		} finally {
			group.stop();
		}
	}

	/**
	 * Peers that have never reported a status are still offered a job when no reporting peer can
	 * run it, but not when a reporting peer could.
	 *
	 * @throws Exception if a proxy cannot be created
	 */
	@Test(timeout = 30000)
	public void unreportedPeersServeOnlyWhenNoReportingPeerCan() throws Exception {
		NodeGroup group = JobCustodyTest.newGroup();
		try {
			NodeProxy silent = JobCustodyTest.connectPeer(group, 1001, null);
			Node relay = group.getRelayNode();
			RecordingConnection toSilent = connect(relay, silent, 1);
			relay.addJob(new LabeledTestJob("job-1", LINUX));
			Assert.assertTrue(relay.dispatchQueued());
			Assert.assertEquals(List.of("job-1"), toSilent.sent);

			NodeProxy reporting = JobCustodyTest.connectPeer(group, 1002, claimingWorker(false, Set.of("long")));
			RecordingConnection toReporting = connect(relay, reporting, 2);
			relay.addJob(new LabeledTestJob("job-2", LINUX));
			Assert.assertFalse("a reporting worker can run it once free, so it waits for one",
					relay.dispatchQueued());
			Assert.assertEquals(List.of("job-1"), toSilent.sent);
			Assert.assertEquals(List.of(), toReporting.sent);
		} finally {
			group.stop();
		}
	}

	/**
	 * Connects {@code relay} to {@code peer} through a connection that records the jobs sent.
	 *
	 * @param relay  the relay node
	 * @param peer   the worker's proxy
	 * @param id     the remote node id, unique per peer
	 * @return the connection
	 * @throws IOException never; declared by {@link Connection}
	 */
	private static RecordingConnection connect(Node relay, NodeProxy peer, int id) throws IOException {
		RecordingConnection c = new RecordingConnection(relay, peer, id);
		Assert.assertTrue(relay.connect(c));
		return c;
	}

	/** A connection over a real proxy that records the task ids of the jobs it is sent. */
	private static final class RecordingConnection extends Connection {
		/** The task ids sent, in order. */
		private final List<String> sent = new ArrayList<>();

		/**
		 * Creates the connection.
		 *
		 * @param node   the local node
		 * @param proxy  the peer's proxy
		 * @param id     the remote node id
		 * @throws IOException never; declared by the superclass constructor
		 */
		RecordingConnection(Node node, NodeProxy proxy, int id) throws IOException {
			super(node, proxy, id);
		}

		/** Overridden to a no-op so no listener is registered on the proxy. */
		@Override
		public void start() { }

		/**
		 * Records the job.
		 *
		 * @param j the job handed to the peer
		 */
		@Override
		public void sendJob(Job j) {
			sent.add(j.getTaskId());
		}
	}
}
