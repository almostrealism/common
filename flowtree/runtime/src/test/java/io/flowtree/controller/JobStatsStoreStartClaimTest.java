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

import io.flowtree.job.StartVerdict;
import io.flowtree.jobs.JobCompletionEvent;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Tests for the start claim and the withdrawal kept by {@link JobStatsStore}: the one decision
 * that makes offering a waiting job to a second worker safe. However many workers hold a copy of
 * a job, exactly one is allowed to start it; a withdrawn job is never started, and a started job
 * is never withdrawn; and the decision holds across a controller restart.
 *
 * @author Michael Murray
 */
public class JobStatsStoreStartClaimTest extends TestSuiteBase {

	/** The instant the test jobs are submitted at. */
	private static final Instant SUBMITTED_AT = Instant.parse("2026-12-23T06:00:00Z");

	/** The workstream the test jobs belong to, which each worker's claim names. */
	private static final String WORKSTREAM = "ws-1";

	/**
	 * Creates and initialises a store at {@code dir/stats}.
	 *
	 * @param dir  the directory
	 * @return the store
	 */
	private static JobStatsStore open(File dir) {
		JobStatsStore store = new JobStatsStore(new File(dir, "stats").getAbsolutePath());
		store.initialize();
		return store;
	}

	/**
	 * A job offered to two workers — the one that first took it and the one it was offered to
	 * again — is started by exactly one: the first claim is granted and the second refused, and
	 * the job is recorded as started on the first worker.
	 *
	 * @throws Exception if the temporary directory cannot be created
	 */
	@Test(timeout = 30000)
	public void secondWorkerToClaimIsRefused() throws Exception {
		File dir = Files.createTempDirectory("start-claim").toFile();
		dir.deleteOnExit();
		JobStatsStore store = open(dir);
		try {
			store.recordJobSubmitted("job-1", "ws-1", "work", null, null, SUBMITTED_AT);

			Assert.assertEquals(StartVerdict.GRANTED,
					store.claimStart("job-1", WORKSTREAM, "worker-b", SUBMITTED_AT.plusSeconds(600)));
			Assert.assertEquals(StartVerdict.REFUSED,
					store.claimStart("job-1", WORKSTREAM, "worker-a", SUBMITTED_AT.plusSeconds(4000)));

			List<ActiveJob> active = store.getActiveJobs("ws-1");
			Assert.assertEquals(1, active.size());
			Assert.assertEquals("worker-b", active.get(0).node());
			Assert.assertEquals(SUBMITTED_AT.plusSeconds(600), active.get(0).startedAt());
		} finally {
			store.close();
		}
	}

	/**
	 * A worker whose granted claim never got its answer claims again: the repeated claim is
	 * granted, without moving the recorded start, while a different worker and a claim naming no
	 * worker are still refused. A worker claiming a job it was granted after the job ended is
	 * refused too.
	 *
	 * @throws Exception if the temporary directory cannot be created
	 */
	@Test(timeout = 30000)
	public void sameWorkerReclaimingAfterLostAnswerIsGranted() throws Exception {
		File dir = Files.createTempDirectory("start-claim-retry").toFile();
		dir.deleteOnExit();
		JobStatsStore store = open(dir);
		try {
			store.recordJobSubmitted("job-1", "ws-1", "work", null, null, SUBMITTED_AT);
			Instant granted = SUBMITTED_AT.plusSeconds(60);

			Assert.assertEquals(StartVerdict.GRANTED, store.claimStart("job-1", WORKSTREAM, "host/42/Node 0", granted));
			Assert.assertEquals(StartVerdict.GRANTED,
					store.claimStart("job-1", WORKSTREAM, "host/42/Node 0", granted.plusSeconds(15)));
			Assert.assertEquals(StartVerdict.REFUSED,
					store.claimStart("job-1", WORKSTREAM, "host/43/Node 0", granted.plusSeconds(30)));
			Assert.assertEquals(StartVerdict.REFUSED, store.claimStart("job-1", WORKSTREAM, null, granted.plusSeconds(45)));

			List<ActiveJob> active = store.getActiveJobs("ws-1");
			Assert.assertEquals(1, active.size());
			Assert.assertEquals("host/42/Node 0", active.get(0).node());
			Assert.assertEquals(granted, active.get(0).startedAt());

			Assert.assertTrue(store.cancelIfInFlight("job-1", granted.plusSeconds(90), "stopped"));
			Assert.assertEquals(StartVerdict.REFUSED,
					store.claimStart("job-1", WORKSTREAM, "host/42/Node 0", granted.plusSeconds(120)));
		} finally {
			store.close();
		}
	}

	/**
	 * A claim for a job with no row records the trigger reason staged for it before the row
	 * existed, as {@link JobStatsStore#recordJobStarted} would, rather than {@code manual}.
	 *
	 * @throws Exception if the temporary directory cannot be created or the row cannot be read
	 */
	@Test(timeout = 30000)
	public void claimInsertingARowKeepsTheStagedTriggerReason() throws Exception {
		File dir = Files.createTempDirectory("start-claim-trigger").toFile();
		dir.deleteOnExit();
		JobStatsStore store = open(dir);
		try {
			store.setTriggerReason("woken", "completion_listener");
			Assert.assertEquals(StartVerdict.GRANTED,
					store.claimStart("woken", WORKSTREAM, "worker-a", SUBMITTED_AT.plusSeconds(60)));
			store.recordJobStarted("woken", WORKSTREAM, "work", null, SUBMITTED_AT.plusSeconds(61));

			try (PreparedStatement ps = store.connection().prepareStatement(
					"SELECT trigger_reason, node FROM job_timing WHERE job_id = ?")) {
				ps.setString(1, "woken");
				try (ResultSet rs = ps.executeQuery()) {
					Assert.assertTrue(rs.next());
					Assert.assertEquals("completion_listener", rs.getString(1));
					Assert.assertEquals("worker-a", rs.getString(2));
				}
			}
		} finally {
			store.close();
		}
	}

	/**
	 * A claim with no worker is granted once, for a waiting job, and a second claim with no
	 * worker is refused: an unnamed claimant is never taken for the worker already granted.
	 *
	 * @throws Exception if the temporary directory cannot be created
	 */
	@Test(timeout = 30000)
	public void unnamedClaimsAreNeverTakenForTheGrantedWorker() throws Exception {
		File dir = Files.createTempDirectory("start-claim-unnamed").toFile();
		dir.deleteOnExit();
		JobStatsStore store = open(dir);
		try {
			store.recordJobSubmitted("job-1", "ws-1", "work", null, null, SUBMITTED_AT);
			Assert.assertEquals(StartVerdict.GRANTED, store.claimStart("job-1", WORKSTREAM, null, SUBMITTED_AT.plusSeconds(60)));
			Assert.assertEquals(StartVerdict.REFUSED, store.claimStart("job-1", WORKSTREAM, null, SUBMITTED_AT.plusSeconds(75)));
		} finally {
			store.close();
		}
	}

	/**
	 * Claims racing from many workers at once grant exactly one start.
	 *
	 * @throws Exception if the temporary directory cannot be created or a claim fails
	 */
	@Test(timeout = 30000)
	public void concurrentClaimsGrantExactlyOne() throws Exception {
		File dir = Files.createTempDirectory("start-claim-race").toFile();
		dir.deleteOnExit();
		JobStatsStore store = open(dir);
		ExecutorService pool = Executors.newFixedThreadPool(8);
		try {
			store.recordJobSubmitted("job-1", "ws-1", "work", null, null, SUBMITTED_AT);
			List<Callable<StartVerdict>> claims = new ArrayList<>();
			for (int i = 0; i < 16; i++) {
				String worker = "worker-" + i;
				claims.add(() -> store.claimStart("job-1", WORKSTREAM, worker, Instant.now()));
			}

			int granted = 0;
			for (Future<StartVerdict> verdict : pool.invokeAll(claims)) {
				if (verdict.get() == StartVerdict.GRANTED) granted++;
				else Assert.assertEquals(StartVerdict.REFUSED, verdict.get());
			}
			Assert.assertEquals(1, granted);
		} finally {
			pool.shutdownNow();
			store.close();
		}
	}

	/**
	 * A withdrawn job is never started, and a started job cannot be withdrawn.
	 *
	 * @throws Exception if the temporary directory cannot be created
	 */
	@Test(timeout = 30000)
	public void withdrawalAndClaimExcludeEachOther() throws Exception {
		File dir = Files.createTempDirectory("start-claim-withdraw").toFile();
		dir.deleteOnExit();
		JobStatsStore store = open(dir);
		try {
			store.recordJobSubmitted("withdrawn", "ws-1", "work", null, null, SUBMITTED_AT);
			store.recordJobSubmitted("started", "ws-1", "work", null, null, SUBMITTED_AT);

			Assert.assertTrue(store.withdrawIfPending("withdrawn", SUBMITTED_AT.plusSeconds(60), "not needed"));
			Assert.assertEquals(StartVerdict.REFUSED,
					store.claimStart("withdrawn", WORKSTREAM, "worker-a", SUBMITTED_AT.plusSeconds(120)));
			Assert.assertEquals(JobCompletionEvent.Status.CANCELLED, store.getJob("withdrawn").getStatus());

			Assert.assertEquals(StartVerdict.GRANTED,
					store.claimStart("started", WORKSTREAM, "worker-a", SUBMITTED_AT.plusSeconds(60)));
			Assert.assertFalse("a started job is not withdrawn",
					store.withdrawIfPending("started", SUBMITTED_AT.plusSeconds(120), "too late"));
			Assert.assertEquals(1, store.getActiveJobs("ws-1").size());
			Assert.assertTrue(store.getPendingJobs("ws-1").isEmpty());
		} finally {
			store.close();
		}
	}

	/**
	 * The decision is kept in the database, so a claim granted before a controller restart still
	 * refuses a second worker after it, and a job still waiting before the restart can be claimed
	 * after it.
	 *
	 * @throws Exception if the temporary directory cannot be created
	 */
	@Test(timeout = 30000)
	public void claimsHoldAcrossRestart() throws Exception {
		File dir = Files.createTempDirectory("start-claim-restart").toFile();
		dir.deleteOnExit();
		JobStatsStore before = open(dir);
		before.recordJobSubmitted("claimed", "ws-1", "work", null, null, SUBMITTED_AT);
		before.recordJobSubmitted("waiting", "ws-1", "work", null, null, SUBMITTED_AT);
		Assert.assertEquals(StartVerdict.GRANTED,
				before.claimStart("claimed", WORKSTREAM, "worker-a", SUBMITTED_AT.plusSeconds(60)));
		before.close();

		JobStatsStore after = open(dir);
		try {
			Assert.assertEquals(StartVerdict.REFUSED,
					after.claimStart("claimed", WORKSTREAM, "worker-b", SUBMITTED_AT.plusSeconds(3600)));
			Assert.assertEquals(StartVerdict.GRANTED,
					after.claimStart("waiting", WORKSTREAM, "worker-b", SUBMITTED_AT.plusSeconds(3600)));
		} finally {
			after.close();
		}
	}

	/**
	 * A job the store has no row for is granted once and recorded as started in the workstream
	 * the claim names, and the worker's later started event fills in its description without
	 * moving the start or its worker.
	 *
	 * @throws Exception if the temporary directory cannot be created
	 */
	@Test(timeout = 30000)
	public void claimWithoutRowIsGrantedOnceAndCompletedByStartedEvent() throws Exception {
		File dir = Files.createTempDirectory("start-claim-norow").toFile();
		dir.deleteOnExit();
		JobStatsStore store = open(dir);
		try {
			Instant claimedAt = SUBMITTED_AT.plusSeconds(30);
			Assert.assertEquals(StartVerdict.GRANTED, store.claimStart("job-x", "ws-9", "worker-a", claimedAt));
			Assert.assertEquals(StartVerdict.REFUSED, store.claimStart("job-x", "ws-9", "worker-b", claimedAt));
			Assert.assertEquals("the claim records the job in its own workstream",
					1, store.getActiveJobs("ws-9").size());

			store.recordJobStarted("job-x", "ws-9", "late work", "worker-c", claimedAt.plusSeconds(5));
			List<ActiveJob> active = store.getActiveJobs("ws-9");
			Assert.assertEquals(1, active.size());
			Assert.assertEquals(claimedAt, active.get(0).startedAt());
			Assert.assertEquals("worker-a", active.get(0).node());
			Assert.assertEquals("late work", active.get(0).description());
		} finally {
			store.close();
		}
	}

	/**
	 * A claim that names no workstream, for a job the store has no row for, is refused and
	 * records nothing: the controller cannot say whose job it would be starting.
	 *
	 * @throws Exception if the temporary directory cannot be created
	 */
	@Test(timeout = 30000)
	public void claimWithoutRowOrWorkstreamIsRefused() throws Exception {
		File dir = Files.createTempDirectory("start-claim-nows").toFile();
		dir.deleteOnExit();
		JobStatsStore store = open(dir);
		try {
			Assert.assertEquals(StartVerdict.REFUSED,
					store.claimStart("job-y", null, "worker-a", SUBMITTED_AT.plusSeconds(30)));
			Assert.assertNull(store.getJob("job-y"));
		} finally {
			store.close();
		}
	}
}
