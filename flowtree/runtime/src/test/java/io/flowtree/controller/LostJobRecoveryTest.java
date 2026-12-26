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

import java.io.File;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import io.flowtree.msg.NodeProxy;
import io.flowtree.node.NodeGroupFixture;
import io.flowtree.node.NodeGroup;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests for {@link LostJobRecovery}: a job accepted but never started is
 * escalated exactly once past the lost threshold, a still-fresh pending job is
 * left alone, and the escalation names the job and which lost situation it is in.
 * The scenarios at the end locate jobs in a real controller group: a burst of
 * submissions waiting on busy workers is not escalated, while a job no queue
 * holds — dropped from a burst, or by a worker or controller restart — is.
 */
public class LostJobRecoveryTest extends TestSuiteBase {

	/** Workstream ids of notices a scan posted. */
	private final List<String> noticeWorkstreams = new ArrayList<>();

	/** Notice messages a scan posted. */
	private final List<String> notices = new ArrayList<>();

	/** Alert messages a scan raised. */
	private final List<String> alerts = new ArrayList<>();

	/**
	 * Creates and initialises a stats store backed by a fresh temporary database.
	 *
	 * @return the initialised store
	 * @throws Exception if the temporary directory cannot be created
	 */
	private JobStatsStore newStore() throws Exception {
		File tempDir = Files.createTempDirectory("lost-job-test").toFile();
		tempDir.deleteOnExit();
		JobStatsStore store = new JobStatsStore(new File(tempDir, "stats").getAbsolutePath());
		store.initialize();
		return store;
	}

	/**
	 * Creates a scanner over {@code store} that records what it escalates.
	 *
	 * @param store         the store to scan
	 * @param queuedLocally whether a job is reported still queued on the controller
	 * @return the scanner
	 */
	private LostJobRecovery newScanner(JobStatsStore store, boolean queuedLocally) {
		return new LostJobRecovery(store,
				(ws, msg) -> { noticeWorkstreams.add(ws); notices.add(msg); },
				alerts::add,
				job -> JobCustody.queuedLocally(queuedLocally),
				null);
	}

	/** A job submitted past the lost threshold is escalated once, by notice and alert. */
	@Test(timeout = 60000)
	public void lostJobIsEscalatedOnce() throws Exception {
		JobStatsStore store = newStore();
		Instant now = Instant.parse("2026-11-05T12:00:00Z");
		store.recordJobSubmitted("job-lost", "ws-1", "implement the thing",
				"alice", null, now.minus(Duration.ofMinutes(240)), null, null);

		LostJobRecovery scanner = newScanner(store, false);

		List<String> raised = scanner.scanOnce(now);

		Assert.assertEquals(List.of("job-lost"), raised);
		Assert.assertEquals(List.of("ws-1"), noticeWorkstreams);
		Assert.assertEquals(1, alerts.size());
		Assert.assertTrue("the escalation names the job", alerts.get(0).contains("job-lost"));

		// A second scan must not escalate the same job again.
		Assert.assertTrue(scanner.scanOnce(now.plus(Duration.ofMinutes(10))).isEmpty());
		Assert.assertEquals(1, alerts.size());
	}

	/** A pending job still within the lost threshold is not escalated. */
	@Test(timeout = 60000)
	public void freshPendingJobIsLeftAlone() throws Exception {
		JobStatsStore store = newStore();
		Instant now = Instant.parse("2026-11-05T12:00:00Z");
		store.recordJobSubmitted("job-fresh", "ws-1", "just submitted",
				"alice", null, now.minus(Duration.ofMinutes(5)), null, null);

		LostJobRecovery scanner = newScanner(store, true);

		Assert.assertTrue(scanner.scanOnce(now).isEmpty());
		Assert.assertTrue(alerts.isEmpty());
		Assert.assertTrue(notices.isEmpty());
	}

	/** The message distinguishes a job still queued here from one handed to a peer. */
	@Test(timeout = 60000)
	public void escalationDistinguishesQueuedFromRelayed() throws Exception {
		JobStatsStore queuedStore = newStore();
		Instant now = Instant.parse("2026-11-05T12:00:00Z");
		queuedStore.recordJobSubmitted("job-queued", "ws-1", "waiting for a worker",
				"alice", null, now.minus(Duration.ofMinutes(240)), null, null);
		newScanner(queuedStore, true).scanOnce(now);
		Assert.assertTrue("queued-locally message explains the missing worker",
				alerts.get(0).contains("still queued on the controller"));

		alerts.clear();
		JobStatsStore relayedStore = newStore();
		relayedStore.recordJobSubmitted("job-relayed", "ws-1", "handed to a peer",
				"alice", null, now.minus(Duration.ofMinutes(240)), null, null);
		newScanner(relayedStore, false).scanOnce(now);
		Assert.assertTrue("relayed message warns against a duplicate run",
				alerts.get(0).contains("handed to a peer"));
	}

	/**
	 * A delivery that throws must not mark the job escalated: the next scan has to
	 * try again, otherwise the one notice the feature promises is silently lost.
	 */
	@Test(timeout = 60000)
	public void failedDeliveryIsRetriedOnNextScan() throws Exception {
		JobStatsStore store = newStore();
		Instant now = Instant.parse("2026-11-05T12:00:00Z");
		store.recordJobSubmitted("job-retry", "ws-1", "alert sink down",
				"alice", null, now.minus(Duration.ofMinutes(240)), null, null);

		boolean[] sinkUp = {false};
		LostJobRecovery scanner = new LostJobRecovery(store, null,
				msg -> {
					if (!sinkUp[0]) throw new IllegalStateException("alert service unavailable");
					alerts.add(msg);
				},
				job -> JobCustody.queuedLocally(false), null);

		Assert.assertTrue("a failed delivery is not reported as escalated",
				scanner.scanOnce(now).isEmpty());
		Assert.assertTrue(alerts.isEmpty());

		sinkUp[0] = true;
		Assert.assertEquals("the next scan retries the escalation",
				List.of("job-retry"), scanner.scanOnce(now.plus(Duration.ofMinutes(5))));
		Assert.assertEquals(1, alerts.size());
		Assert.assertTrue(alerts.get(0).contains("job-retry"));

		Assert.assertTrue("once delivered it is not raised again",
				scanner.scanOnce(now.plus(Duration.ofMinutes(10))).isEmpty());
		Assert.assertEquals(1, alerts.size());
	}

	/** A throwing queue probe for one job neither aborts the scan nor suppresses that job. */
	@Test(timeout = 60000)
	public void probeFailureForOneJobDoesNotBlockOthers() throws Exception {
		JobStatsStore store = newStore();
		Instant now = Instant.parse("2026-11-05T12:00:00Z");
		store.recordJobSubmitted("job-bad", "ws-1", "probe throws",
				"alice", null, now.minus(Duration.ofMinutes(300)), null, null);
		store.recordJobSubmitted("job-good", "ws-2", "probe fine",
				"alice", null, now.minus(Duration.ofMinutes(240)), null, null);

		LostJobRecovery scanner = new LostJobRecovery(store,
				(ws, msg) -> { noticeWorkstreams.add(ws); notices.add(msg); },
				alerts::add,
				job -> {
					if ("job-bad".equals(job.jobId())) throw new NullPointerException("no node group yet");
					return JobCustody.queuedLocally(false);
				},
				null);

		Assert.assertEquals(List.of("job-good"), scanner.scanOnce(now));
		Assert.assertEquals(List.of("ws-2"), noticeWorkstreams);
		Assert.assertEquals(1, alerts.size());
	}

	/**
	 * A job still held by its requested submission delay is waiting by design and
	 * is never escalated, however long ago it was submitted; once the delay has
	 * elapsed and it is still unstarted, it is.
	 */
	@Test(timeout = 60000)
	public void deferredDispatchIsNotLost() throws Exception {
		JobStatsStore store = newStore();
		Instant now = Instant.parse("2026-11-05T12:00:00Z");
		store.recordJobSubmitted("job-delayed", "ws-1", "delaySeconds=7200",
				"alice", null, now.minus(Duration.ofMinutes(240)), null, null);

		boolean[] deferred = {true};
		LostJobRecovery scanner = new LostJobRecovery(store,
				(ws, msg) -> { noticeWorkstreams.add(ws); notices.add(msg); },
				alerts::add,
				job -> JobCustody.queuedLocally(true),
				taskId -> deferred[0] && "job-delayed".equals(taskId));

		Assert.assertTrue(scanner.scanOnce(now).isEmpty());
		Assert.assertTrue(alerts.isEmpty());
		Assert.assertTrue(notices.isEmpty());

		deferred[0] = false;
		Assert.assertEquals(List.of("job-delayed"),
				scanner.scanOnce(now.plus(Duration.ofMinutes(5))));
		Assert.assertEquals(1, alerts.size());
	}

	/**
	 * Pins the default lost threshold at three hours: a scanner left at its
	 * default leaves a job that has waited just under three hours alone (a busy
	 * pool can legitimately keep a healthy job queued that long) and escalates
	 * one that has waited past three hours.
	 */
	@Test(timeout = 60000)
	public void defaultLostThresholdIsThreeHours() throws Exception {
		Assert.assertEquals(Duration.ofHours(3), PendingJob.DEFAULT_LOST_THRESHOLD);

		JobStatsStore store = newStore();
		Instant now = Instant.parse("2026-11-05T12:00:00Z");
		store.recordJobSubmitted("job-waiting", "ws-1", "pool still busy",
				"alice", null, now.minus(Duration.ofHours(3).minusMinutes(1)), null, null);

		LostJobRecovery scanner = newScanner(store, true);
		Assert.assertEquals("the default threshold is three hours",
				Duration.ofHours(3), scanner.lostThreshold());
		Assert.assertTrue("a job under three hours old is not yet lost",
				scanner.scanOnce(now).isEmpty());

		store.recordJobSubmitted("job-dropped", "ws-2", "no worker ever came",
				"alice", null, now.minus(Duration.ofHours(3).plusMinutes(1)), null, null);
		Assert.assertEquals("a job past three hours is escalated",
				List.of("job-dropped"), scanner.scanOnce(now));
	}

	/**
	 * Creates a scanner that locates jobs in {@code group}, as the controller's does.
	 *
	 * @param store the store to scan
	 * @param group the controller's group
	 * @return the scanner
	 */
	private LostJobRecovery locatingScanner(JobStatsStore store, NodeGroup group) {
		return new LostJobRecovery(store,
				(ws, msg) -> { noticeWorkstreams.add(ws); notices.add(msg); },
				alerts::add,
				job -> JobCustody.of(group, job.jobId(), job.requiredLabelMap(), Instant.now()),
				null);
	}

	/**
	 * Records {@code count} jobs requiring {@link NodeGroupFixture#LINUX}, named
	 * {@code prefix-0} onwards, all submitted at {@code submittedAt}.
	 *
	 * @param store       the store
	 * @param prefix      the task id prefix
	 * @param count       how many jobs
	 * @param submittedAt when they were submitted
	 */
	private static void submitBurst(JobStatsStore store, String prefix, int count, Instant submittedAt) {
		for (int i = 0; i < count; i++) {
			store.recordJobSubmitted(prefix + "-" + i, "ws-burst", "burst job " + i,
					"cadence", NodeGroupFixture.LINUX, submittedAt, null, null);
		}
	}

	/**
	 * A burst of submissions that has waited hours on the controller while every
	 * worker that can run it is busy is only waiting its turn and is not escalated,
	 * however old. Once a worker reports a free slot and the jobs still sit there,
	 * they are not being dispatched, and each is escalated with the controller's
	 * view of the workers.
	 */
	@Test(timeout = 60000)
	public void burstWaitingOnBusyWorkersIsNotEscalated() throws Exception {
		JobStatsStore store = newStore();
		Instant now = Instant.parse("2026-11-05T12:00:00Z");
		submitBurst(store, "burst", 10, now.minus(Duration.ofHours(5)));

		NodeGroup group = NodeGroupFixture.newGroup();
		try {
			NodeProxy worker = NodeGroupFixture.connectPeer(group, 2001,
					NodeGroupFixture.linuxWorker(false, Set.of("long-running")));
			for (int i = 0; i < 10; i++) NodeGroupFixture.queueJob(group, "burst-" + i);

			LostJobRecovery scanner = locatingScanner(store, group);
			Assert.assertTrue(scanner.scanOnce(now).isEmpty());
			Assert.assertTrue(scanner.scanOnce(now.plus(Duration.ofMinutes(5))).isEmpty());
			Assert.assertTrue("nothing waiting its turn is escalated", alerts.isEmpty());

			worker.setStatus(NodeGroupFixture.linuxWorker(true, Set.of()));
			Assert.assertEquals(10, scanner.scanOnce(now.plus(Duration.ofMinutes(10))).size());
			Assert.assertTrue(alerts.get(0).contains("not dispatching it"));
			Assert.assertTrue("the escalation records the controller's view of the workers",
					alerts.get(0).contains("Connected workers: ") && alerts.get(0).contains("slots=1/1"));
		} finally {
			group.stop();
		}
	}

	/**
	 * A job dropped during a burst — held by no queue on the controller or any
	 * worker — is escalated on the second scan that finds it so, well inside the
	 * lost threshold, while the rest of the burst, still queued behind busy
	 * workers, is not.
	 */
	@Test(timeout = 60000)
	public void jobDroppedFromBurstIsEscalatedWhileTheRestWait() throws Exception {
		JobStatsStore store = newStore();
		Instant now = Instant.parse("2026-11-05T12:00:00Z");
		submitBurst(store, "burst", 8, now.minus(Duration.ofMinutes(20)));

		NodeGroup group = NodeGroupFixture.newGroup();
		try {
			NodeGroupFixture.connectPeer(group, 2001, NodeGroupFixture.linuxWorker(false, Set.of("other")));
			for (int i = 0; i < 7; i++) NodeGroupFixture.queueJob(group, "burst-" + i);

			LostJobRecovery scanner = locatingScanner(store, group);
			Assert.assertTrue("one sighting is not enough: the job may be between queues",
					scanner.scanOnce(now).isEmpty());
			Assert.assertEquals(List.of("burst-7"), scanner.scanOnce(now.plus(Duration.ofMinutes(5))));
			Assert.assertEquals(1, alerts.size());
			Assert.assertTrue(alerts.get(0).contains("no queue on the controller or on any"));
			Assert.assertTrue(scanner.scanOnce(now.plus(Duration.ofMinutes(10))).isEmpty());
		} finally {
			group.stop();
		}
	}

	/**
	 * A job relayed to a worker that then restarts is gone with the worker's
	 * queue, and is escalated within two scans; a job that was only found nowhere
	 * once, and then turned up in a queue, is not.
	 */
	@Test(timeout = 60000)
	public void jobLostToWorkerRestartIsEscalated() throws Exception {
		JobStatsStore store = newStore();
		Instant now = Instant.parse("2026-11-05T12:00:00Z");
		store.recordJobSubmitted("job-relayed", "ws-1", "relayed", "alice",
				NodeGroupFixture.LINUX, now.minus(Duration.ofMinutes(15)), null, null);
		store.recordJobSubmitted("job-between", "ws-2", "between queues", "alice",
				NodeGroupFixture.LINUX, now.minus(Duration.ofMinutes(15)), null, null);

		NodeGroup group = NodeGroupFixture.newGroup();
		try {
			NodeProxy worker = NodeGroupFixture.connectPeer(group, 2001,
					NodeGroupFixture.linuxWorker(false, Set.of("job-relayed")));
			group.getHandOffs().record("job-relayed", worker, Instant.now());

			LostJobRecovery scanner = locatingScanner(store, group);
			Assert.assertTrue(scanner.scanOnce(now).isEmpty());

			group.removeServer(worker);
			NodeGroupFixture.connectPeer(group, 2002, NodeGroupFixture.linuxWorker(false, Set.of()));
			NodeGroupFixture.queueJob(group, "job-between");
			Assert.assertTrue(scanner.scanOnce(now.plus(Duration.ofMinutes(5))).isEmpty());
			Assert.assertEquals(List.of("job-relayed"),
					scanner.scanOnce(now.plus(Duration.ofMinutes(10))));
			Assert.assertTrue(alerts.get(0).contains("since disconnected"));
		} finally {
			group.stop();
		}
	}

	/**
	 * After a controller restart the group starts empty. A pending job no
	 * connected worker reports holding — one the restart did not re-dispatch — is
	 * escalated; one a worker still holds while busy is not.
	 */
	@Test(timeout = 60000)
	public void jobLostAcrossControllerRestartIsEscalated() throws Exception {
		JobStatsStore store = newStore();
		Instant now = Instant.parse("2026-11-05T12:00:00Z");
		store.recordJobSubmitted("job-kept", "ws-1", "still with a worker", "alice",
				NodeGroupFixture.LINUX, now.minus(Duration.ofHours(6)), null, null);
		store.recordJobSubmitted("job-gone", "ws-2", "not re-dispatched", "alice",
				NodeGroupFixture.LINUX, now.minus(Duration.ofMinutes(30)), null, null);

		NodeGroup restarted = NodeGroupFixture.newGroup();
		try {
			NodeGroupFixture.connectPeer(restarted, 2001,
					NodeGroupFixture.linuxWorker(false, Set.of("job-kept")));

			LostJobRecovery scanner = locatingScanner(store, restarted);
			Assert.assertTrue(scanner.scanOnce(now).isEmpty());
			Assert.assertEquals(List.of("job-gone"), scanner.scanOnce(now.plus(Duration.ofMinutes(5))));
			Assert.assertTrue(scanner.scanOnce(now.plus(Duration.ofMinutes(10))).isEmpty());
		} finally {
			restarted.stop();
		}
	}
}
