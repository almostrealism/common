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
import io.flowtree.test.HeaderOnlySocket;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.time.Instant;
import java.util.Collections;
import java.util.Set;

/**
 * Tests for {@link RelayHandOffs}: replacement of a job's earlier hand-off, eviction of the
 * oldest hand-off once the ledger is full, and the {@code null} arguments it ignores.
 *
 * @author Michael Murray
 */
public class RelayHandOffsTest extends TestSuiteBase {

	/** A reference instant for hand-off times. */
	private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

	/**
	 * Creates a peer proxy over a socket with no live connection behind it.
	 *
	 * @return the proxy
	 * @throws Exception if the proxy cannot be created
	 */
	private static NodeProxy peer() throws Exception {
		return new NodeProxy(new HeaderOnlySocket());
	}

	/**
	 * A recorded hand-off is returned with the peer and instant it was recorded with, and a job
	 * never handed off has none.
	 *
	 * @throws Exception if a proxy cannot be created
	 */
	@Test(timeout = 30000)
	public void recordedHandOffIsReturned() throws Exception {
		RelayHandOffs ledger = new RelayHandOffs();
		NodeProxy peer = peer();
		ledger.record("job-a", peer, T0);

		RelayHandOffs.HandOff handOff = ledger.get("job-a");
		Assert.assertNotNull(handOff);
		Assert.assertSame(peer, handOff.peer());
		Assert.assertEquals(T0, handOff.at());
		Assert.assertNull("a job never handed off has no hand-off", ledger.get("job-b"));
	}

	/**
	 * Recording a job again replaces its earlier hand-off with the later peer and instant.
	 *
	 * @throws Exception if a proxy cannot be created
	 */
	@Test(timeout = 30000)
	public void laterHandOffReplacesEarlier() throws Exception {
		RelayHandOffs ledger = new RelayHandOffs();
		NodeProxy first = peer();
		NodeProxy second = peer();
		ledger.record("job-a", first, T0);
		ledger.record("job-a", second, T0.plusSeconds(60));

		Assert.assertSame(second, ledger.get("job-a").peer());
		Assert.assertEquals(T0.plusSeconds(60), ledger.get("job-a").at());
	}

	/**
	 * Once the ledger holds {@code capacity} hand-offs, recording another evicts the oldest; a job
	 * re-recorded becomes the newest, so it outlives one recorded after it the first time.
	 *
	 * @throws Exception if a proxy cannot be created
	 */
	@Test(timeout = 30000)
	public void oldestHandOffIsEvictedAtCapacity() throws Exception {
		RelayHandOffs ledger = new RelayHandOffs(2);
		NodeProxy peer = peer();
		ledger.record("job-a", peer, T0);
		ledger.record("job-b", peer, T0.plusSeconds(1));
		ledger.record("job-a", peer, T0.plusSeconds(2));
		ledger.record("job-c", peer, T0.plusSeconds(3));

		Assert.assertNull("the least recently recorded job is evicted", ledger.get("job-b"));
		Assert.assertEquals(T0.plusSeconds(2), ledger.get("job-a").at());
		Assert.assertEquals(T0.plusSeconds(3), ledger.get("job-c").at());
	}

	/**
	 * A capacity below one is raised to one, so the ledger still remembers the latest hand-off.
	 *
	 * @throws Exception if a proxy cannot be created
	 */
	@Test(timeout = 30000)
	public void capacityBelowOneKeepsLatestHandOff() throws Exception {
		RelayHandOffs ledger = new RelayHandOffs(0);
		NodeProxy peer = peer();
		ledger.record("job-a", peer, T0);
		ledger.record("job-b", peer, T0.plusSeconds(1));

		Assert.assertNull(ledger.get("job-a"));
		Assert.assertNotNull(ledger.get("job-b"));
	}

	/**
	 * A {@code null} task id or peer records nothing, and looking up a {@code null} task id finds
	 * nothing.
	 *
	 * @throws Exception if a proxy cannot be created
	 */
	@Test(timeout = 30000)
	public void nullArgumentsAreIgnored() throws Exception {
		RelayHandOffs ledger = new RelayHandOffs(1);
		NodeProxy peer = peer();
		ledger.record("job-a", peer, T0);
		ledger.record(null, peer, T0.plusSeconds(1));
		ledger.record("job-b", null, T0.plusSeconds(1));

		Assert.assertNull(ledger.get(null));
		Assert.assertNull("a null peer records nothing", ledger.get("job-b"));
		Assert.assertNotNull("ignored records must not evict a real hand-off", ledger.get("job-a"));
	}

	/**
	 * A job the peer's report listed as held has reached it, so a later report that no longer
	 * lists it (the job finished) frees the slot instead of counting the hand-off as still on its
	 * way. A hand-off no report has listed is still counted against the peer's free slots.
	 *
	 * @throws Exception if a proxy cannot be created
	 */
	@Test(timeout = 30000)
	public void acknowledgedHandOffNoLongerAwaitsReport() throws Exception {
		RelayHandOffs ledger = new RelayHandOffs();
		NodeProxy peer = peer();
		Instant now = Instant.now();
		ledger.record("job-a", peer, now);
		ledger.record("job-b", peer, now);

		NodeStatusReport running = new NodeStatusReport(true, Collections.emptyMap(), 1, 2,
				Set.of("job-a"), Boolean.TRUE);
		peer.setStatus(running);
		ledger.acknowledge(peer, running.heldJobs());
		Assert.assertEquals("only the unlisted hand-off awaits a report", 1,
				ledger.countAwaitingReport(peer));

		peer.setStatus(new NodeStatusReport(false, Collections.emptyMap(), 2, 2,
				Collections.emptySet(), Boolean.TRUE));
		Assert.assertEquals("the finished job no longer occupies a slot", 1,
				ledger.countAwaitingReport(peer));
		Assert.assertEquals(Integer.valueOf(1), ledger.freeSlotsOf(peer));

		ledger.record("job-a", peer, Instant.now());
		Assert.assertEquals("a new hand-off of the same job awaits a new report", 2,
				ledger.countAwaitingReport(peer));
	}
}
