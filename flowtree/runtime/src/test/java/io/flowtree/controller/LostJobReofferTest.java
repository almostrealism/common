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
import io.flowtree.node.JobCustody;
import io.flowtree.node.JobCustodyTest;
import io.flowtree.node.NodeGroup;
import io.flowtree.node.NodeStatusReport;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Tests for how {@link LostJobRecovery} offers a waiting job again: a job handed to a worker
 * that is busy, while another worker able to run it is free, and a job lost with a worker that
 * restarted, are offered again rather than left to wait or merely escalated — but only when every
 * worker that may hold a copy claims each start, so the job cannot run twice. A job that cannot
 * safely be offered again is escalated once a free worker has been passed over for
 * {@link LostJobRecovery#FREE_WORKER_BOUND}.
 *
 * <p>Hand-offs are recorded at real instants, so each scan is made relative to the current time.</p>
 *
 * @author Michael Murray
 */
public class LostJobReofferTest extends TestSuiteBase {

	/** Job IDs the scanner offered again, in order. */
	private final List<String> reoffered = new ArrayList<>();

	/** Alert messages a scan raised. */
	private final List<String> alerts = new ArrayList<>();

	/**
	 * Creates a stats store over a fresh temporary database holding one pending job.
	 *
	 * @param jobId        the pending job
	 * @param submittedAt  when it was submitted
	 * @return the store
	 * @throws Exception if the temporary directory cannot be created
	 */
	private static JobStatsStore storeWith(String jobId, Instant submittedAt) throws Exception {
		File dir = Files.createTempDirectory("lost-job-reoffer").toFile();
		dir.deleteOnExit();
		JobStatsStore store = new JobStatsStore(new File(dir, "stats").getAbsolutePath());
		store.initialize();
		store.recordJobSubmitted(jobId, "ws-1", "waiting job", "alice", JobCustodyTest.LINUX, submittedAt);
		return store;
	}

	/**
	 * Creates a scanner that locates jobs in {@code group} and records what it offers again.
	 *
	 * @param store       the store to scan
	 * @param group       the controller's group
	 * @param reofferable what the re-offer action answers
	 * @return the scanner
	 */
	private LostJobRecovery scanner(JobStatsStore store, NodeGroup group, boolean reofferable) {
		LostJobRecovery scanner = new LostJobRecovery(store, null, alerts::add,
				job -> JobCustody.of(group, job.jobId(), job.requiredLabelMap(), Instant.now()), null);
		scanner.setReoffer(jobId -> {
			reoffered.add(jobId);
			return reofferable;
		});
		return scanner;
	}

	/**
	 * Builds the status a Linux worker with one slot reports.
	 *
	 * @param free    whether its slot is free
	 * @param jobs    the task ids it holds
	 * @param claims  whether it claims each start
	 * @return the status
	 */
	private static NodeStatusReport worker(boolean free, Set<String> jobs, boolean claims) {
		return new NodeStatusReport(!free, JobCustodyTest.LINUX, free ? 1 : 0, 1, jobs, claims);
	}

	/**
	 * A job handed to a worker that is running a long job, while another worker able to run it
	 * is free, is offered again once its hand-off is {@link LostJobRecovery#REOFFER_AFTER} old,
	 * not again before a further interval, and is not escalated.
	 *
	 * @throws Exception if the store or a proxy cannot be created
	 */
	@Test(timeout = 60000)
	public void jobHeldByBusyWorkerIsOfferedToFreeWorker() throws Exception {
		Instant now = Instant.now();
		JobStatsStore store = storeWith("job-waiting", now.minus(Duration.ofMinutes(10)));
		NodeGroup group = JobCustodyTest.newGroup();
		try {
			NodeProxy busy = JobCustodyTest.connectPeer(group, 3001,
					worker(false, Set.of("long", "job-waiting"), true));
			JobCustodyTest.connectPeer(group, 3002, worker(true, Set.of(), true));
			group.getHandOffs().record("job-waiting", busy, now.minus(Duration.ofSeconds(30)));

			LostJobRecovery scanner = scanner(store, group, true);
			Assert.assertTrue(scanner.scanOnce(now).isEmpty());
			Assert.assertTrue("a fresh hand-off is given time to start", reoffered.isEmpty());

			Instant later = now.plus(LostJobRecovery.REOFFER_AFTER);
			Assert.assertTrue(scanner.scanOnce(later).isEmpty());
			Assert.assertEquals(List.of("job-waiting"), reoffered);

			Assert.assertTrue(scanner.scanOnce(later.plusSeconds(30)).isEmpty());
			Assert.assertEquals("not offered again before another interval", 1, reoffered.size());
			Assert.assertTrue(scanner.scanOnce(later.plus(LostJobRecovery.REOFFER_AFTER)).isEmpty());
			Assert.assertEquals(2, reoffered.size());
			Assert.assertTrue("a job being offered again is not escalated", alerts.isEmpty());
		} finally {
			group.stop();
			store.close();
		}
	}

	/**
	 * A job that a worker held when it restarted is held by no queue afterwards, and is offered
	 * again by the first scan that finds it so, instead of waiting for a human.
	 *
	 * @throws Exception if the store or a proxy cannot be created
	 */
	@Test(timeout = 60000)
	public void jobLostToWorkerRestartIsOfferedAgain() throws Exception {
		Instant now = Instant.now();
		JobStatsStore store = storeWith("job-relayed", now.minus(Duration.ofMinutes(15)));
		NodeGroup group = JobCustodyTest.newGroup();
		try {
			NodeProxy restarted = JobCustodyTest.connectPeer(group, 3001,
					worker(false, Set.of("job-relayed"), true));
			group.getHandOffs().record("job-relayed", restarted, now.minus(Duration.ofMinutes(10)));
			group.removeServer(restarted);
			JobCustodyTest.connectPeer(group, 3002, worker(true, Set.of(), true));

			LostJobRecovery scanner = scanner(store, group, true);
			Assert.assertTrue(scanner.scanOnce(now).isEmpty());
			Assert.assertEquals(List.of("job-relayed"), reoffered);
			Assert.assertTrue(alerts.isEmpty());
		} finally {
			group.stop();
			store.close();
		}
	}

	/**
	 * A job held by a worker that does not claim its starts is never offered again, since that
	 * worker could still start it; once a free worker has been passed over for
	 * {@link LostJobRecovery#FREE_WORKER_BOUND} it is escalated, saying where it sits.
	 *
	 * @throws Exception if the store or a proxy cannot be created
	 */
	@Test(timeout = 60000)
	public void jobHeldByNonClaimingWorkerIsEscalatedNotReoffered() throws Exception {
		Instant now = Instant.now();
		JobStatsStore store = storeWith("job-held", now.minus(Duration.ofMinutes(10)));
		NodeGroup group = JobCustodyTest.newGroup();
		try {
			NodeProxy holder = JobCustodyTest.connectPeer(group, 3001,
					worker(false, Set.of("long", "job-held"), false));
			JobCustodyTest.connectPeer(group, 3002, worker(true, Set.of(), true));
			group.getHandOffs().record("job-held", holder, now.minus(Duration.ofMinutes(10)));

			LostJobRecovery scanner = scanner(store, group, true);
			Assert.assertTrue(scanner.scanOnce(now).isEmpty());
			Assert.assertTrue(scanner.scanOnce(now.plus(Duration.ofMinutes(10))).isEmpty());
			Assert.assertEquals(List.of("job-held"),
					scanner.scanOnce(now.plus(LostJobRecovery.FREE_WORKER_BOUND)));
			Assert.assertTrue("a worker that may start it holds it", reoffered.isEmpty());
			Assert.assertEquals(1, alerts.size());
			Assert.assertTrue(alerts.get(0), alerts.get(0).contains("job-held"));
			Assert.assertTrue(alerts.get(0), alerts.get(0).contains("Connected workers: "));
		} finally {
			group.stop();
			store.close();
		}
	}

	/**
	 * When the re-offer action cannot offer a job (its factory is gone, say), the job is not
	 * treated as offered, and a job no queue holds is escalated as before.
	 *
	 * @throws Exception if the store or a proxy cannot be created
	 */
	@Test(timeout = 60000)
	public void failedReofferFallsBackToEscalation() throws Exception {
		Instant now = Instant.now();
		JobStatsStore store = storeWith("job-gone", now.minus(Duration.ofMinutes(15)));
		NodeGroup group = JobCustodyTest.newGroup();
		try {
			JobCustodyTest.connectPeer(group, 3001, worker(true, Set.of(), true));

			LostJobRecovery scanner = scanner(store, group, false);
			Assert.assertTrue(scanner.scanOnce(now).isEmpty());
			Assert.assertEquals(List.of("job-gone"), scanner.scanOnce(now.plus(Duration.ofMinutes(1))));
			Assert.assertEquals(List.of("job-gone", "job-gone"), reoffered);
			Assert.assertEquals(1, alerts.size());
		} finally {
			group.stop();
			store.close();
		}
	}
}
