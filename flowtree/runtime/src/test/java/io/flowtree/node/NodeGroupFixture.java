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
import org.junit.Assert;

import java.io.IOException;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * A {@link NodeGroup} whose queues, peers and relay hand-offs a test sets up by hand: a group
 * with no worker nodes and no running loop, peers over {@link HeaderOnlySocket header-only}
 * sockets that report a chosen {@link NodeStatusReport status}, and a relay through the real
 * {@link Node#relayJobToPeer(Connection)} path. It is public so that tests of any consumer of a
 * group's state (a custody reader, for example) can build that state through the platform's own
 * code rather than by recording it directly.
 *
 * @author Michael Murray
 */
public final class NodeGroupFixture {

	/** Labels every eligible test worker reports, and every test job requires. */
	public static final Map<String, String> LINUX = Map.of("platform", "linux");

	/** Not instantiated; every member is static. */
	private NodeGroupFixture() { }

	/**
	 * Creates a group with no worker nodes of its own, whose run loop is not started, so its
	 * queues hold exactly what a test puts in them.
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
		return new NodeStatusReport(!free, LINUX, free ? 1 : 0, 1, jobs);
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
	 * Relays {@code taskId} from {@code group}'s relay node to {@code peer} through
	 * {@link Node#relayJobToPeer(Connection)}, with a connection whose send succeeds, and
	 * asserts that the relay reports success.
	 *
	 * @param group   the relaying group
	 * @param peer    the peer the job goes to
	 * @param taskId  the job's task id
	 * @throws IOException never; declared by {@link Connection}
	 */
	public static void relay(NodeGroup group, NodeProxy peer, String taskId) throws IOException {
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
