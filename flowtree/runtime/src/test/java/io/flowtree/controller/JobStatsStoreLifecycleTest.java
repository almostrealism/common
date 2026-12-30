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

import io.flowtree.jobs.BlockReport;
import io.flowtree.jobs.CodingAgentJobEvent;
import io.flowtree.jobs.JobCompletionEvent;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Covers the controller-owned job-state lifecycle persisted by
 * {@link JobStatsStore}: the {@code SUBMITTED → STARTED → terminal} progression,
 * the new submission columns, {@link JobStatsStore#getPendingJobs(String)}, and
 * that an existing database opens again without error (backfill-safe migration).
 */
public class JobStatsStoreLifecycleTest extends TestSuiteBase {

    /** Creates and initialises a store backed by a fresh temp HSQLDB at {@code dir/stats}. */
    private JobStatsStore newStore(File dir) {
        JobStatsStore store = new JobStatsStore(new File(dir, "stats").getAbsolutePath());
        store.initialize();
        return store;
    }

    /** A submitted job is pending (not active); the submitter and labels round-trip. */
    @Test(timeout = 30000)
    public void submittedJobIsPendingWithMetadata() throws Exception {
        File dir = Files.createTempDirectory("lifecycle-submit").toFile();
        dir.deleteOnExit();
        JobStatsStore store = newStore(dir);
        try {
            Instant submittedAt = Instant.parse("2026-08-22T12:00:00Z");
            Map<String, String> labels = new LinkedHashMap<>();
            labels.put("platform", "macos");
            store.recordJobSubmitted("job-1", "ws-1", "do the thing",
                    "operator@example", labels, submittedAt, null, null);

            Assert.assertTrue("a submitted-only job is not active",
                    store.getActiveJobs("ws-1").isEmpty());

            List<PendingJob> pending = store.getPendingJobs("ws-1");
            Assert.assertEquals("the submitted job should be pending", 1, pending.size());
            PendingJob job = pending.get(0);
            Assert.assertEquals("job-1", job.jobId());
            Assert.assertEquals("operator@example", job.submittedBy());
            Assert.assertEquals("platform=macos", job.requiredLabels());
            Assert.assertEquals("do the thing", job.description());
            Assert.assertEquals(submittedAt, job.submittedAt());
        } finally {
            store.close();
        }
    }

    /**
     * The branch and repository a job was submitted for are recorded with its
     * {@code SUBMITTED} row, survive its start, and are kept when its
     * completion event names no branch.
     */
    @Test(timeout = 30000)
    public void submittedTargetIsRecordedAndKept() throws Exception {
        File dir = Files.createTempDirectory("lifecycle-target").toFile();
        dir.deleteOnExit();
        JobStatsStore store = newStore(dir);
        try {
            String repo = "https://github.com/example-org/example-repo.git";
            Instant submittedAt = Instant.parse("2026-08-22T12:00:00Z");
            store.recordJobSubmitted("job-1", "ws-1", "do the thing", null, null, submittedAt,
                    "feature/target", repo);
            Assert.assertEquals("feature/target", store.getJobRecord("job-1").event().getTargetBranch());
            Assert.assertEquals(repo, store.getJobRecord("job-1").repoUrl());

            store.recordJobStarted("job-1", "ws-1", "do the thing", "node-1", submittedAt.plusSeconds(5));
            Assert.assertEquals("feature/target", store.getJobRecord("job-1").event().getTargetBranch());

            store.recordJobCompleted("ws-1", JobCompletionEvent.success("job-1", "do the thing"));
            Assert.assertEquals("a completion naming no branch keeps the submitted one",
                    "feature/target", store.getJobRecord("job-1").event().getTargetBranch());
            Assert.assertEquals(repo, store.getJobRecord("job-1").repoUrl());
        } finally {
            store.close();
        }
    }

    /** SUBMITTED → STARTED moves the job from the pending list to the active list, recording node. */
    @Test(timeout = 30000)
    public void startedJobTransitionsOutOfPending() throws Exception {
        File dir = Files.createTempDirectory("lifecycle-start").toFile();
        dir.deleteOnExit();
        JobStatsStore store = newStore(dir);
        try {
            Instant submittedAt = Instant.parse("2026-08-22T12:00:00Z");
            Instant startedAt = submittedAt.plusSeconds(90);
            store.recordJobSubmitted("job-1", "ws-1", "do the thing",
                    null, null, submittedAt, null, null);
            store.recordJobStarted("job-1", "ws-1", "do the thing", "halo (10.0.0.2)", startedAt);

            Assert.assertTrue("a started job is no longer pending",
                    store.getPendingJobs("ws-1").isEmpty());

            List<ActiveJob> active = store.getActiveJobs("ws-1");
            Assert.assertEquals("the started job should be active", 1, active.size());
            ActiveJob job = active.get(0);
            Assert.assertEquals("job-1", job.jobId());
            Assert.assertEquals("the real start time overwrites the submit placeholder",
                    startedAt, job.startedAt());
            Assert.assertEquals("the worker node identity is recorded", "halo (10.0.0.2)", job.node());
        } finally {
            store.close();
        }
    }

    /** A second STARTED for an already-started job does not move its start time. */
    @Test(timeout = 30000)
    public void repeatedStartedDoesNotMoveStartTime() throws Exception {
        File dir = Files.createTempDirectory("lifecycle-restart").toFile();
        dir.deleteOnExit();
        JobStatsStore store = newStore(dir);
        try {
            Instant submittedAt = Instant.parse("2026-08-22T12:00:00Z");
            Instant firstStart = submittedAt.plusSeconds(90);
            Instant secondStart = submittedAt.plusSeconds(600);
            store.recordJobSubmitted("job-1", "ws-1", "job", null, null, submittedAt, null, null);
            store.recordJobStarted("job-1", "ws-1", "job", "node-a", firstStart);
            store.recordJobStarted("job-1", "ws-1", "job", "node-b", secondStart);

            ActiveJob job = store.getActiveJobs("ws-1").get(0);
            Assert.assertEquals("a re-reported start must not move started_at", firstStart, job.startedAt());
        } finally {
            store.close();
        }
    }

    /** The full submit → start → complete path ends in a terminal, non-active, non-pending row. */
    @Test(timeout = 30000)
    public void fullLifecycleEndsTerminal() throws Exception {
        File dir = Files.createTempDirectory("lifecycle-full").toFile();
        dir.deleteOnExit();
        JobStatsStore store = newStore(dir);
        try {
            Instant submittedAt = Instant.parse("2026-08-22T12:00:00Z");
            store.recordJobSubmitted("job-1", "ws-1", "job", "submitter", null, submittedAt, null, null);
            store.recordJobStarted("job-1", "ws-1", "job", "node-a", submittedAt.plusSeconds(60));
            store.recordJobCompleted("ws-1",
                    JobCompletionEvent.success("job-1", "job"));

            Assert.assertTrue("a completed job is not pending", store.getPendingJobs("ws-1").isEmpty());
            Assert.assertTrue("a completed job is not active", store.getActiveJobs("ws-1").isEmpty());
            JobCompletionEvent persisted = store.getJob("job-1");
            Assert.assertNotNull("the job row must survive to terminal", persisted);
            Assert.assertEquals(JobCompletionEvent.Status.SUCCESS, persisted.getStatus());
        } finally {
            store.close();
        }
    }

    /**
     * A heartbeat can record the worker node on a still-{@code SUBMITTED} row
     * before the {@code STARTED} event lands; the subsequent node-less
     * {@code STARTED} transition must preserve that identity rather than clear it.
     */
    @Test(timeout = 30000)
    public void startedWithoutNodePreservesHeartbeatNode() throws Exception {
        File dir = Files.createTempDirectory("lifecycle-node").toFile();
        dir.deleteOnExit();
        JobStatsStore store = newStore(dir);
        try {
            Instant submittedAt = Instant.parse("2026-08-22T12:00:00Z");
            store.recordJobSubmitted("job-1", "ws-1", "job", null, null, submittedAt, null, null);
            store.recordHeartbeat("job-1", submittedAt.plusSeconds(30), "worker (10.0.0.9)");
            store.recordJobStarted("job-1", "ws-1", "job", null, submittedAt.plusSeconds(60));

            ActiveJob job = store.getActiveJobs("ws-1").get(0);
            Assert.assertEquals("a node-less STARTED must not clear the heartbeat node",
                    "worker (10.0.0.9)", job.node());
        } finally {
            store.close();
        }
    }

    /**
     * A STARTED event that arrives with no prior SUBMITTED row still produces an
     * active row (controller restart / missing submission record).
     */
    @Test(timeout = 30000)
    public void startedWithoutSubmitInsertsActiveRow() throws Exception {
        File dir = Files.createTempDirectory("lifecycle-nosubmit").toFile();
        dir.deleteOnExit();
        JobStatsStore store = newStore(dir);
        try {
            store.recordJobStarted("job-x", "ws-1", "job", "node-a", Instant.now());
            Assert.assertEquals("a bare started job is active", 1, store.getActiveJobs("ws-1").size());
            Assert.assertTrue("and never appears as pending", store.getPendingJobs("ws-1").isEmpty());
        } finally {
            store.close();
        }
    }

    /**
     * The named regression: a phase update arriving before, or without, a
     * {@code STARTED} event promotes a still-{@code SUBMITTED} row to
     * {@code STARTED}, so a job that recorded phases but whose single
     * {@code STARTED} event was lost is reported running rather than pending.
     */
    @Test(timeout = 30000)
    public void phaseUpdatePromotesSubmittedToStarted() throws Exception {
        File dir = Files.createTempDirectory("lifecycle-phase-promote").toFile();
        dir.deleteOnExit();
        JobStatsStore store = newStore(dir);
        try {
            Instant submittedAt = Instant.parse("2026-08-22T12:00:00Z");
            store.recordJobSubmitted("job-1", "ws-1", "job", null, null, submittedAt, null, null);
            store.recordPhase("job-1", "primary");

            Assert.assertTrue("a phase update promotes the row out of pending",
                    store.getPendingJobs("ws-1").isEmpty());
            List<ActiveJob> active = store.getActiveJobs("ws-1");
            Assert.assertEquals("the phase update makes the job active", 1, active.size());
            Assert.assertEquals("job-1", active.get(0).jobId());
            Assert.assertEquals("the phase itself is still recorded",
                    "primary", store.getJobPhase("job-1"));
        } finally {
            store.close();
        }
    }

    /**
     * A heartbeat on a still-{@code SUBMITTED} row promotes it to
     * {@code STARTED}, seeding {@code started_at} from the heartbeat instant and
     * recording the worker node the heartbeat named.
     */
    @Test(timeout = 30000)
    public void heartbeatPromotesSubmittedToStartedWithNode() throws Exception {
        File dir = Files.createTempDirectory("lifecycle-beat-promote").toFile();
        dir.deleteOnExit();
        JobStatsStore store = newStore(dir);
        try {
            Instant submittedAt = Instant.parse("2026-08-22T12:00:00Z");
            Instant beatAt = submittedAt.plusSeconds(45);
            store.recordJobSubmitted("job-1", "ws-1", "job", null, null, submittedAt, null, null);
            store.recordHeartbeat("job-1", beatAt, "worker (10.0.0.4)");

            Assert.assertTrue("a heartbeat promotes the row out of pending",
                    store.getPendingJobs("ws-1").isEmpty());
            List<ActiveJob> active = store.getActiveJobs("ws-1");
            Assert.assertEquals("the heartbeat makes the job active", 1, active.size());
            ActiveJob job = active.get(0);
            Assert.assertEquals("started_at is seeded from the heartbeat instant",
                    beatAt, job.startedAt());
            Assert.assertEquals("the heartbeat node is recorded",
                    "worker (10.0.0.4)", job.node());
        } finally {
            store.close();
        }
    }

    /**
     * Promotion is idempotent: a liveness signal on a row already {@code STARTED}
     * leaves its real {@code started_at} in place rather than moving it to the
     * signal instant.
     */
    @Test(timeout = 30000)
    public void promotionDoesNotMoveExistingStartTime() throws Exception {
        File dir = Files.createTempDirectory("lifecycle-promote-idempotent").toFile();
        dir.deleteOnExit();
        JobStatsStore store = newStore(dir);
        try {
            Instant submittedAt = Instant.parse("2026-08-22T12:00:00Z");
            Instant startedAt = submittedAt.plusSeconds(60);
            store.recordJobSubmitted("job-1", "ws-1", "job", null, null, submittedAt, null, null);
            store.recordJobStarted("job-1", "ws-1", "job", "node-a", startedAt);
            store.recordHeartbeat("job-1", submittedAt.plusSeconds(600), null);

            ActiveJob job = store.getActiveJobs("ws-1").get(0);
            Assert.assertEquals("a heartbeat on a STARTED row must not move started_at",
                    startedAt, job.startedAt());
        } finally {
            store.close();
        }
    }

    /**
     * Promotion never resurrects a terminal row: a late heartbeat or phase
     * update arriving after completion leaves the job terminal, not active.
     */
    @Test(timeout = 30000)
    public void promotionNeverResurrectsTerminalRow() throws Exception {
        File dir = Files.createTempDirectory("lifecycle-promote-terminal").toFile();
        dir.deleteOnExit();
        JobStatsStore store = newStore(dir);
        try {
            Instant submittedAt = Instant.parse("2026-08-22T12:00:00Z");
            store.recordJobSubmitted("job-1", "ws-1", "job", null, null, submittedAt, null, null);
            store.recordJobStarted("job-1", "ws-1", "job", "node-a", submittedAt.plusSeconds(60));
            store.recordJobCompleted("ws-1", JobCompletionEvent.success("job-1", "job"));

            store.recordHeartbeat("job-1", submittedAt.plusSeconds(600), "zombie (10.0.0.9)");
            store.recordPhase("job-1", "review");

            Assert.assertTrue("a late signal must not make a terminal job active",
                    store.getActiveJobs("ws-1").isEmpty());
            Assert.assertTrue("a late signal must not make a terminal job pending",
                    store.getPendingJobs("ws-1").isEmpty());
            Assert.assertEquals("the job stays terminal",
                    JobCompletionEvent.Status.SUCCESS, store.getJob("job-1").getStatus());
        } finally {
            store.close();
        }
    }

    /**
     * A {@code BLOCKED} completion persists its structured category, detail, and
     * verification flag, and they survive a close/reopen (the controller-restart
     * case): without persistence a reopened store would reconstruct the base
     * event whose block getters are all null.
     */
    @Test(timeout = 30000)
    public void blockedJobPersistsCategoryDetailAndVerified() throws Exception {
        File dir = Files.createTempDirectory("lifecycle-blocked").toFile();
        dir.deleteOnExit();

        JobStatsStore first = newStore(dir);
        Instant submittedAt = Instant.parse("2026-08-22T12:00:00Z");
        first.recordJobSubmitted("job-blk", "ws-1", "do the thing", null, null, submittedAt, null, null);
        first.recordJobStarted("job-blk", "ws-1", "do the thing", "node-a", submittedAt.plusSeconds(60));
        first.recordJobCompleted("ws-1", CodingAgentJobEvent.blocked("job-blk", "do the thing",
                new BlockReport(BlockReport.MISSING_RESOURCE, "model file absent", true)));

        JobCompletionEvent persisted = first.getJob("job-blk");
        Assert.assertEquals(JobCompletionEvent.Status.BLOCKED, persisted.getStatus());
        Assert.assertEquals("missing_resource", persisted.getBlockedCategory());
        Assert.assertEquals("model file absent", persisted.getBlockedDetail());
        assertTrue("the verified flag is persisted", persisted.isBlockedVerified());
        first.close();

        JobStatsStore second = newStore(dir);
        try {
            JobCompletionEvent reread = second.getJob("job-blk");
            Assert.assertEquals("the block survives a reopen",
                    JobCompletionEvent.Status.BLOCKED, reread.getStatus());
            Assert.assertEquals("the category survives a reopen",
                    "missing_resource", reread.getBlockedCategory());
            Assert.assertEquals("the detail survives a reopen",
                    "model file absent", reread.getBlockedDetail());
            assertTrue("the verified flag survives a reopen", reread.isBlockedVerified());
        } finally {
            second.close();
        }
    }

    /**
     * An unverified guardrail block persists its {@code false} verification flag,
     * so a reader can still tell an asserted block from a corroborated one.
     */
    @Test(timeout = 30000)
    public void blockedJobPersistsUnverifiedFlag() throws Exception {
        File dir = Files.createTempDirectory("lifecycle-blocked-unverified").toFile();
        dir.deleteOnExit();
        JobStatsStore store = newStore(dir);
        try {
            store.recordJobStarted("job-u", "ws-1", "job", "node-a", Instant.now());
            store.recordJobCompleted("ws-1", CodingAgentJobEvent.blocked("job-u", "job",
                    new BlockReport(BlockReport.GUARDRAIL, "claimed a hook denial", false)));

            JobCompletionEvent persisted = store.getJob("job-u");
            Assert.assertEquals(JobCompletionEvent.Status.BLOCKED, persisted.getStatus());
            Assert.assertEquals("guardrail", persisted.getBlockedCategory());
            Assert.assertFalse("an unverified claim stays unverified", persisted.isBlockedVerified());
        } finally {
            store.close();
        }
    }

    /**
     * A {@code SUCCESS} completion that carries a diagnostic {@code error_message}
     * — enforcement-rule retirement reasons, folded onto the event at completion
     * — keeps that message when the job is read back, including after a
     * close/reopen (the controller-restart case). Without the restore in
     * {@code rowToEvent} the {@code SUCCESS} factory takes no message and the
     * reasons the feature exists to surface would vanish on reload.
     */
    @Test(timeout = 30000)
    public void successJobPreservesDiagnosticErrorMessageAcrossReload() throws Exception {
        File dir = Files.createTempDirectory("lifecycle-success-msg").toFile();
        dir.deleteOnExit();

        String retirement = "Enforcement rule 'staging-skip' retired: violation is "
                + "environment-determined and was not retried — every changed file was "
                + "rejected by a staging guardrail this job cannot bypass";

        JobStatsStore first = newStore(dir);
        Instant submittedAt = Instant.parse("2026-08-22T12:00:00Z");
        first.recordJobStarted("job-ok", "ws-1", "do the thing", "node-a", submittedAt.plusSeconds(60));
        JobCompletionEvent success = JobCompletionEvent.success("job-ok", "do the thing");
        success.setErrorMessage(retirement);
        first.recordJobCompleted("ws-1", success);

        JobCompletionEvent persisted = first.getJob("job-ok");
        Assert.assertEquals(JobCompletionEvent.Status.SUCCESS, persisted.getStatus());
        Assert.assertEquals("a SUCCESS row keeps its diagnostic message on read-back",
                retirement, persisted.getErrorMessage());
        first.close();

        JobStatsStore second = newStore(dir);
        try {
            JobCompletionEvent reread = second.getJob("job-ok");
            Assert.assertEquals("the status survives a reopen",
                    JobCompletionEvent.Status.SUCCESS, reread.getStatus());
            Assert.assertEquals("the diagnostic message survives a reopen",
                    retirement, reread.getErrorMessage());
        } finally {
            second.close();
        }
    }

    /** An existing database opens again without error and old rows read back (migration safety). */
    @Test(timeout = 30000)
    public void existingDatabaseReopensWithNewColumns() throws Exception {
        File dir = Files.createTempDirectory("lifecycle-reopen").toFile();
        dir.deleteOnExit();

        JobStatsStore first = newStore(dir);
        Instant submittedAt = Instant.parse("2026-08-22T12:00:00Z");
        first.recordJobSubmitted("job-1", "ws-1", "job", "submitter", null, submittedAt, null, null);
        first.close();

        JobStatsStore second = newStore(dir);
        try {
            List<PendingJob> pending = second.getPendingJobs("ws-1");
            Assert.assertEquals("the pending row survives a reopen", 1, pending.size());
            Assert.assertEquals("submitter", pending.get(0).submittedBy());
            assertTrue("the submit time survives a reopen",
                    submittedAt.equals(pending.get(0).submittedAt()));
        } finally {
            second.close();
        }
    }

    /**
     * The submission time survives the move to {@code STARTED}; a job whose row
     * was created by a start event, and an unknown job, report none.
     */
    @Test(timeout = 30000)
    public void submittedAtSurvivesStartAndIsAbsentWithoutSubmission() throws Exception {
        File dir = Files.createTempDirectory("lifecycle-submitted-at").toFile();
        dir.deleteOnExit();
        JobStatsStore store = newStore(dir);
        try {
            Instant submittedAt = Instant.parse("2026-08-22T12:00:00Z");
            store.recordJobSubmitted("job-1", "ws-1", "job", null, null, submittedAt, null, null);
            store.recordJobStarted("job-1", "ws-1", "job", "node-a", submittedAt.plusSeconds(600));
            store.recordJobStarted("job-2", "ws-1", "job", submittedAt.plusSeconds(60));

            Assert.assertEquals("the submission time survives the start",
                    submittedAt, store.getSubmittedAt("job-1"));
            Assert.assertNull("a row created by a start event has no submission time",
                    store.getSubmittedAt("job-2"));
            Assert.assertNull("an unknown job has no submission time",
                    store.getSubmittedAt("no-such-job"));
            Assert.assertNull("a null id has no submission time", store.getSubmittedAt(null));
        } finally {
            store.close();
        }
    }

    /**
     * {@link JobStatsStore#getJobRecord} returns one consistent snapshot of a
     * job's row: a {@code SUBMITTED} row carries a pending record (no active
     * one), a {@code STARTED} row carries an active record (no pending one), a
     * terminal row carries neither, and every snapshot reports the event,
     * submission time and phase from that same read. An unknown or null id has
     * no record.
     */
    @Test(timeout = 30000)
    public void getJobRecordIsOneConsistentSnapshot() throws Exception {
        File dir = Files.createTempDirectory("lifecycle-record").toFile();
        dir.deleteOnExit();
        JobStatsStore store = newStore(dir);
        try {
            Instant submittedAt = Instant.parse("2026-08-22T12:00:00Z");
            store.recordJobSubmitted("job-1", "ws-1", "job", "submitter", null, submittedAt, null, null);

            JobRecord submitted = store.getJobRecord("job-1");
            Assert.assertNotNull("a submitted job has a record", submitted);
            Assert.assertEquals(JobCompletionEvent.Status.SUBMITTED, submitted.event().getStatus());
            Assert.assertNotNull("a submitted row carries its pending record", submitted.pending());
            Assert.assertNull("a submitted row carries no active record", submitted.active());
            Assert.assertEquals("ws-1", submitted.pending().workstreamId());
            Assert.assertEquals(submittedAt, submitted.submittedAt());
            Assert.assertNull("no phase has been recorded yet", submitted.phase());
            Assert.assertNull("a submitted job has not started, so no started_at surfaces",
                    submitted.event().getStartedAt());

            store.recordJobStarted("job-1", "ws-1", "job", "node-a", submittedAt.plusSeconds(60));
            store.recordPhase("job-1", "review");
            JobRecord started = store.getJobRecord("job-1");
            Assert.assertEquals(JobCompletionEvent.Status.STARTED, started.event().getStatus());
            Assert.assertNull("a started row carries no pending record", started.pending());
            Assert.assertNotNull("a started row carries its active record", started.active());
            Assert.assertEquals("ws-1", started.active().workstreamId());
            Assert.assertEquals("the submission time survives the start", submittedAt, started.submittedAt());
            Assert.assertEquals("the recorded phase surfaces in the same snapshot", "review", started.phase());

            store.recordJobCompleted("ws-1", JobCompletionEvent.success("job-1", "job"));
            JobRecord done = store.getJobRecord("job-1");
            Assert.assertEquals(JobCompletionEvent.Status.SUCCESS, done.event().getStatus());
            Assert.assertNull("a finished job is neither pending", done.pending());
            Assert.assertNull("a finished job is neither active", done.active());

            Assert.assertNull("an unknown job has no record", store.getJobRecord("no-such-job"));
            Assert.assertNull("a null id has no record", store.getJobRecord(null));
        } finally {
            store.close();
        }
    }

    /**
     * {@link JobStatsStore#getRecentJobRecords} returns a workstream's records
     * newest first, each with the pending or active record its status implies,
     * bounded by the limit and scoped to the workstream; {@link
     * JobStatsStore#getRecentJobs} returns the same events in the same order.
     */
    @Test(timeout = 30000)
    public void getRecentJobRecordsCarryPendingAndActiveRecords() throws Exception {
        File dir = Files.createTempDirectory("lifecycle-recent-records").toFile();
        dir.deleteOnExit();
        JobStatsStore store = newStore(dir);
        try {
            Instant base = Instant.parse("2026-08-22T12:00:00Z");
            store.recordJobSubmitted("job-done", "ws-1", "job", "submitter", null, base, null, null);
            store.recordJobStarted("job-done", "ws-1", "job", "node-a", base.plusSeconds(10));
            store.recordJobCompleted("ws-1", JobCompletionEvent.success("job-done", "job"));
            store.recordJobStarted("job-running", "ws-1", "job", "node-a", base.plusSeconds(7200));
            store.recordJobSubmitted("job-queued", "ws-1", "job", "submitter", null,
                    base.plusSeconds(10800), null, null);
            store.recordJobSubmitted("job-other", "ws-2", "job", "submitter", null, base, null, null);

            List<JobRecord> records = store.getRecentJobRecords("ws-1", 10);
            Assert.assertEquals("only ws-1's three jobs are returned", 3, records.size());
            Assert.assertEquals("job-done", records.get(0).event().getJobId());
            Assert.assertNull(records.get(0).pending());
            Assert.assertNull(records.get(0).active());

            JobRecord queued = records.stream()
                    .filter(r -> "job-queued".equals(r.event().getJobId())).findFirst().orElseThrow();
            Assert.assertNotNull("a submitted row carries its pending record", queued.pending());
            Assert.assertNull(queued.active());
            Assert.assertEquals(base.plusSeconds(10800), queued.pending().submittedAt());

            JobRecord running = records.stream()
                    .filter(r -> "job-running".equals(r.event().getJobId())).findFirst().orElseThrow();
            Assert.assertNotNull("a started row carries its active record", running.active());
            Assert.assertNull(running.pending());

            List<JobCompletionEvent> events = store.getRecentJobs("ws-1", 10);
            Assert.assertEquals(records.size(), events.size());
            for (int i = 0; i < events.size(); i++) {
                Assert.assertEquals(records.get(i).event().getJobId(), events.get(i).getJobId());
            }

            Assert.assertEquals("the limit bounds the result", 1,
                    store.getRecentJobRecords("ws-1", 1).size());
            Assert.assertTrue("an unknown workstream has no records",
                    store.getRecentJobRecords("no-such-ws", 10).isEmpty());
        } finally {
            store.close();
        }
    }

    /**
     * Cancellation moves a pending or running job to {@code CANCELLED} with the
     * reason recorded, and takes it out of the pending and active views.
     */
    @Test(timeout = 30000)
    public void cancelIfInFlightCancelsPendingAndRunningJobs() throws Exception {
        File dir = Files.createTempDirectory("lifecycle-cancel").toFile();
        dir.deleteOnExit();
        JobStatsStore store = newStore(dir);
        try {
            Instant submittedAt = Instant.parse("2026-08-22T12:00:00Z");
            store.recordJobSubmitted("job-pending", "ws-1", "job", null, null, submittedAt, null, null);
            store.recordJobSubmitted("job-running", "ws-1", "job", null, null, submittedAt, null, null);
            store.recordJobStarted("job-running", "ws-1", "job", "node-a", submittedAt.plusSeconds(60));

            Instant cancelledAt = submittedAt.plusSeconds(3600);
            assertTrue("a pending job transitions",
                    store.cancelIfInFlight("job-pending", cancelledAt, "pull request #7 merged"));
            assertTrue("a running job transitions",
                    store.cancelIfInFlight("job-running", cancelledAt, "pull request #7 merged"));

            Assert.assertTrue("no job is still pending", store.getPendingJobs("ws-1").isEmpty());
            Assert.assertTrue("no job is still active", store.getActiveJobs("ws-1").isEmpty());
            JobCompletionEvent persisted = store.getJob("job-running");
            Assert.assertEquals(JobCompletionEvent.Status.CANCELLED, persisted.getStatus());
            Assert.assertEquals("pull request #7 merged", persisted.getErrorMessage());

            Assert.assertFalse("a second cancellation of the same job does not transition",
                    store.cancelIfInFlight("job-running", cancelledAt.plusSeconds(1), "again"));
            Assert.assertEquals("the first reason is kept", "pull request #7 merged",
                    store.getJob("job-running").getErrorMessage());
        } finally {
            store.close();
        }
    }

    /**
     * A job cancelled while still {@code SUBMITTED} never started, so its
     * {@code started_at} column still holds the submission placeholder; the event
     * read back must expose no {@code startedAt}, or a job that never ran would
     * appear to have started at submission time. A job cancelled after a real
     * start keeps that start time, proving the guard distinguishes the two.
     */
    @Test(timeout = 30000)
    public void cancelledBeforeStartExposesNoStartedAt() throws Exception {
        File dir = Files.createTempDirectory("lifecycle-cancel-nostart").toFile();
        dir.deleteOnExit();
        JobStatsStore store = newStore(dir);
        try {
            Instant submittedAt = Instant.parse("2026-08-22T12:00:00Z");
            store.recordJobSubmitted("job-1", "ws-1", "job", null, null, submittedAt, null, null);
            assertTrue("a pending job cancels",
                    store.cancelIfInFlight("job-1", submittedAt.plusSeconds(120), "superseded"));

            JobRecord record = store.getJobRecord("job-1");
            Assert.assertEquals(JobCompletionEvent.Status.CANCELLED, record.event().getStatus());
            Assert.assertNull("a job cancelled before it started exposes no startedAt",
                    record.event().getStartedAt());
            Assert.assertNull("getJob agrees the cancelled-never-started job has no startedAt",
                    store.getJob("job-1").getStartedAt());

            Instant realStart = submittedAt.plusSeconds(60);
            store.recordJobSubmitted("job-2", "ws-1", "job", null, null, submittedAt, null, null);
            store.recordJobStarted("job-2", "ws-1", "job", "node-a", realStart);
            assertTrue("a running job cancels",
                    store.cancelIfInFlight("job-2", submittedAt.plusSeconds(300), "superseded"));

            JobCompletionEvent started = store.getJob("job-2");
            Assert.assertEquals(JobCompletionEvent.Status.CANCELLED, started.getStatus());
            Assert.assertEquals("a job cancelled after a real start keeps that start time",
                    realStart, started.getStartedAt());
        } finally {
            store.close();
        }
    }

    /**
     * A job that already completed on its own keeps its terminal record: the
     * cancellation does not transition it, and an unknown job or null arguments
     * transition nothing.
     */
    @Test(timeout = 30000)
    public void cancelIfInFlightLeavesCompletedJobUntouched() throws Exception {
        File dir = Files.createTempDirectory("lifecycle-cancel-terminal").toFile();
        dir.deleteOnExit();
        JobStatsStore store = newStore(dir);
        try {
            Instant submittedAt = Instant.parse("2026-08-22T12:00:00Z");
            store.recordJobSubmitted("job-1", "ws-1", "job", null, null, submittedAt, null, null);
            store.recordJobStarted("job-1", "ws-1", "job", "node-a", submittedAt.plusSeconds(60));
            store.recordJobCompleted("ws-1", JobCompletionEvent.success("job-1", "job"));

            Assert.assertFalse("a completed job is not cancelled",
                    store.cancelIfInFlight("job-1", submittedAt.plusSeconds(3600), "late"));
            Assert.assertEquals("the job keeps its own terminal status",
                    JobCompletionEvent.Status.SUCCESS, store.getJob("job-1").getStatus());
            Assert.assertFalse("an unknown job is not cancelled",
                    store.cancelIfInFlight("no-such-job", submittedAt, "late"));
            Assert.assertFalse("a null id is not cancelled",
                    store.cancelIfInFlight(null, submittedAt, "late"));
            Assert.assertFalse("a null instant is not cancelled",
                    store.cancelIfInFlight("job-1", null, "late"));
        } finally {
            store.close();
        }
    }

    /**
     * A non-cancellation terminal event is refused when the row is already
     * {@code CANCELLED}, so a late completion cannot overwrite a cancellation;
     * the cancellation event itself and a completion for any other job are
     * recorded. A {@code null} event records nothing.
     */
    @Test(timeout = 30000)
    public void recordJobCompletedUnlessCancelledRefusesLateCompletion() throws Exception {
        File dir = Files.createTempDirectory("lifecycle-unless-cancelled").toFile();
        dir.deleteOnExit();
        JobStatsStore store = newStore(dir);
        try {
            Instant submittedAt = Instant.parse("2026-08-22T12:00:00Z");
            store.recordJobSubmitted("job-cancelled", "ws-1", "job", null, null, submittedAt, null, null);
            store.recordJobStarted("job-cancelled", "ws-1", "job", "node-a", submittedAt.plusSeconds(60));
            assertTrue(store.cancelIfInFlight("job-cancelled", submittedAt.plusSeconds(3600),
                    "pull request #7 merged"));

            Assert.assertTrue("the cancellation event itself is recorded",
                    store.recordJobCompletedUnlessCancelled("ws-1",
                            JobCompletionEvent.cancelled("job-cancelled", "job", "pull request #7 merged")));
            Assert.assertFalse("a late success cannot overwrite a cancellation",
                    store.recordJobCompletedUnlessCancelled("ws-1",
                            JobCompletionEvent.success("job-cancelled", "job")));
            Assert.assertEquals("the job stays CANCELLED", JobCompletionEvent.Status.CANCELLED,
                    store.getJob("job-cancelled").getStatus());
            Assert.assertEquals("the cancellation reason is kept", "pull request #7 merged",
                    store.getJob("job-cancelled").getErrorMessage());

            store.recordJobSubmitted("job-running", "ws-1", "job", null, null, submittedAt, null, null);
            store.recordJobStarted("job-running", "ws-1", "job", "node-a", submittedAt.plusSeconds(60));
            Assert.assertTrue("a completion for an uncancelled job is recorded",
                    store.recordJobCompletedUnlessCancelled("ws-1",
                            JobCompletionEvent.success("job-running", "job")));
            Assert.assertEquals(JobCompletionEvent.Status.SUCCESS,
                    store.getJob("job-running").getStatus());

            Assert.assertFalse("a null event records nothing",
                    store.recordJobCompletedUnlessCancelled("ws-1", null));
        } finally {
            store.close();
        }
    }

    /**
     * A closed store holds no {@code CANCELLED} row to protect, so it reports a
     * terminal event as not rejected ({@code true}); the caller then dispatches
     * the event exactly as it did before the late-completion guard existed,
     * rather than treating the unavailable store as a cancellation.
     */
    @Test(timeout = 30000)
    public void recordJobCompletedUnlessCancelledDispatchesWhenStoreClosed() throws Exception {
        File dir = Files.createTempDirectory("lifecycle-unless-cancelled-closed").toFile();
        dir.deleteOnExit();
        JobStatsStore store = newStore(dir);
        store.close();
        Assert.assertTrue("a closed store rejects nothing, so the caller still dispatches",
                store.recordJobCompletedUnlessCancelled("ws-1",
                        JobCompletionEvent.success("job-x", "job")));
    }

    /**
     * A completion for a job the store has no row for — a node that runs
     * without this controller having seen it start — is recorded with the
     * start and finish the job itself reported, not with a start equal to
     * the moment the completion arrived. A reported start later than the
     * finish is not believed, and the finish stands in for it.
     */
    @Test(timeout = 30000)
    public void completionWithoutAStartRowKeepsTheReportedStart() throws Exception {
        File dir = Files.createTempDirectory("lifecycle-reported-start").toFile();
        dir.deleteOnExit();
        JobStatsStore store = newStore(dir);
        try {
            Instant started = Instant.parse("2026-08-22T12:00:00Z");
            Instant finished = started.plusSeconds(2000);
            JobCompletionEvent event = JobCompletionEvent.failed("job-1", "job", "the review session failed", null);
            event.setStartedAt(started);
            event.setFinishedAt(finished);
            store.recordJobCompleted("ws-1", event);

            JobCompletionEvent recorded = store.getJob("job-1");
            Assert.assertEquals("the job's own start is recorded", started, recorded.getStartedAt());
            Assert.assertEquals(JobCompletionEvent.Status.FAILED, recorded.getStatus());

            JobCompletionEvent backwards = JobCompletionEvent.success("job-2", "job");
            backwards.setStartedAt(finished.plusSeconds(60));
            backwards.setFinishedAt(finished);
            store.recordJobCompleted("ws-1", backwards);
            Assert.assertEquals("a start after the finish is not recorded",
                    finished, store.getJob("job-2").getStartedAt());
        } finally {
            store.close();
        }
    }

    /**
     * A completion's reported start replaces the placeholder start of a row
     * still {@code SUBMITTED}, but never moves the start of a row the job's own
     * {@code STARTED} event already recorded; both rows take the reported finish.
     */
    @Test(timeout = 30000)
    public void reportedStartReplacesOnlyASubmittedPlaceholder() throws Exception {
        File dir = Files.createTempDirectory("lifecycle-reported-start-rows").toFile();
        dir.deleteOnExit();
        JobStatsStore store = newStore(dir);
        try {
            Instant submittedAt = Instant.parse("2026-08-22T12:00:00Z");
            Instant reportedStart = submittedAt.plusSeconds(300);
            Instant finished = submittedAt.plusSeconds(2000);

            store.recordJobSubmitted("job-s", "ws-1", "job", null, null, submittedAt, null, null);
            JobCompletionEvent fromSubmitted = JobCompletionEvent.success("job-s", "job");
            fromSubmitted.setStartedAt(reportedStart);
            fromSubmitted.setFinishedAt(finished);
            store.recordJobCompleted("ws-1", fromSubmitted);
            JobCompletionEvent submittedRow = store.getJob("job-s");
            Assert.assertEquals("the reported start replaces the submission placeholder",
                    reportedStart, submittedRow.getStartedAt());
            Assert.assertEquals(finished, submittedRow.getFinishedAt());
            Assert.assertEquals(JobCompletionEvent.Status.SUCCESS, submittedRow.getStatus());

            Instant recordedStart = submittedAt.plusSeconds(60);
            store.recordJobSubmitted("job-r", "ws-1", "job", null, null, submittedAt, null, null);
            store.recordJobStarted("job-r", "ws-1", "job", "node-a", recordedStart);
            JobCompletionEvent fromStarted = JobCompletionEvent.success("job-r", "job");
            fromStarted.setStartedAt(reportedStart);
            fromStarted.setFinishedAt(finished);
            store.recordJobCompleted("ws-1", fromStarted);
            JobCompletionEvent startedRow = store.getJob("job-r");
            Assert.assertEquals("a STARTED row keeps the start it already recorded",
                    recordedStart, startedRow.getStartedAt());
            Assert.assertEquals(finished, startedRow.getFinishedAt());
        } finally {
            store.close();
        }
    }
}
