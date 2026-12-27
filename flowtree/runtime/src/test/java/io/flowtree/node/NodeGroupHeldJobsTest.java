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
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Tests for what a {@link NodeGroup} knows about the jobs it holds and has handed on: the task
 * ids in its own queues, its record of relay hand-offs ({@link RelayHandOffs}), and the status
 * its peers last reported. These are general platform queries; any consumer may read them.
 *
 * @author Michael Murray
 */
public class NodeGroupHeldJobsTest extends TestSuiteBase {

	/**
	 * A group reports, as held, the jobs in its own queue, its relay node and its accepted
	 * factories, which is what its status carries to its peers.
	 */
	@Test(timeout = 30000)
	public void groupReportsEveryJobItHolds() {
		NodeGroup group = NodeGroupFixture.newGroup();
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
	 * A job relayed through {@link Node#relayJobToPeer(io.flowtree.msg.Connection)} leaves the
	 * group's queues and is recorded as handed to the peer that accepted it.
	 */
	@Test(timeout = 30000)
	public void relayRecordsTheHandOff() throws Exception {
		NodeGroup group = NodeGroupFixture.newGroup();
		try {
			NodeProxy peer = NodeGroupFixture.connectPeer(group, 1001,
					NodeGroupFixture.linuxWorker(false, Set.of()));
			NodeGroupFixture.relay(group, peer, "job-r");

			Assert.assertSame("the relay recorded the hand-off",
					peer, group.getHandOffs().get("job-r").peer());
			Set<String> held = new LinkedHashSet<>();
			group.appendHeldTaskIds(held);
			Assert.assertFalse("a relayed job is no longer in the group's queues",
					held.contains("job-r"));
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
		NodeGroup group = NodeGroupFixture.newGroup();
		try {
			NodeProxy peer = NodeGroupFixture.connectPeer(group, 1001, null);
			Assert.assertNull(peer.getStatusReportedAt());
			Assert.assertTrue(peer.toJson().get("reportedAt").isNull());
			Assert.assertTrue(peer.toJson().get("connected").asBoolean());
			Assert.assertTrue(peer.describeStatus(Instant.now()).endsWith(" (never reported)"));

			Instant before = Instant.now();
			peer.setStatus(NodeGroupFixture.linuxWorker(false, Set.of("job-held")));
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
}
