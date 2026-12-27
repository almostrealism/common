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

import io.flowtree.api.PendingJobRecovery;
import io.flowtree.job.Job;
import io.flowtree.jobs.GitManagedJobFactory;
import io.flowtree.jobs.JobCompletionEvent;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.time.Instant;

import static org.junit.Assert.assertEquals;

/**
 * Proves that {@link JobLifecycleRecorder} persists the full job lifecycle
 * with <em>no</em> notifier in the loop — the crux of the controller-owned
 * tracking work. Every transition is driven straight through the recorder
 * against a real store, exactly as the controller does, so a workspace with no
 * Slack notifier still gets a complete job row at submit, start, and terminal.
 */
public class JobLifecycleRecorderTest extends TestSuiteBase {

    /** Creates and initialises a store backed by a fresh temp HSQLDB. */
    private JobStatsStore newStore() throws Exception {
        File dir = Files.createTempDirectory("recorder-test").toFile();
        dir.deleteOnExit();
        JobStatsStore store = new JobStatsStore(new File(dir, "stats").getAbsolutePath());
        store.initialize();
        return store;
    }

    /** Returns a factory for a job with the given id. */
    private static GitManagedJobFactory job(String jobId) {
        return new GitManagedJobFactory(jobId) {
            @Override
            public Job nextJob() { return null; }

            @Override
            public Job createJob(String data) { return null; }

            @Override
            public double getCompleteness() { return 0; }
        };
    }

    /** The recorder writes submit → start → terminal with no notifier present. */
    @Test(timeout = 30000)
    public void recordsFullLifecycleWithoutNotifier() throws Exception {
        JobStatsStore store = newStore();
        try {
            JobLifecycleRecorder recorder = new JobLifecycleRecorder(store);
            Instant submittedAt = Instant.parse("2026-08-22T12:00:00Z");

            recorder.recordSubmitted(job("job-1"), null, "ws-1", "job", "submitter", submittedAt);
            Assert.assertEquals("submit writes a pending row", 1, store.getPendingJobs("ws-1").size());

            recorder.recordStarted("job-1", "ws-1", "job", "node-a", submittedAt.plusSeconds(60));
            Assert.assertTrue("start clears the pending row", store.getPendingJobs("ws-1").isEmpty());
            Assert.assertEquals("start writes an active row", 1, store.getActiveJobs("ws-1").size());

            recorder.recordTerminal("ws-1", JobCompletionEvent.failed("job-1", "job", "boom", null));
            Assert.assertTrue("terminal clears the active row", store.getActiveJobs("ws-1").isEmpty());
            Assert.assertEquals("terminal status is persisted",
                    JobCompletionEvent.Status.FAILED, store.getJob("job-1").getStatus());
        } finally {
            store.close();
        }
    }

    /** The row's labels, repository and branch are the ones the job's factory carries. */
    @Test(timeout = 30000)
    public void submittedRowCarriesTheFactorysTarget() throws Exception {
        JobStatsStore store = newStore();
        try {
            GitManagedJobFactory factory = job("job-1");
            factory.setRequiredLabel("platform", "macos");
            factory.setTargetBranch("feature/x");
            factory.setRepoUrl("https://github.com/acme/widgets.git");
            new JobLifecycleRecorder(store).recordSubmitted(factory, null, "ws-1", "job", null,
                    Instant.parse("2026-08-22T12:00:00Z"));
            assertEquals("platform=macos", store.getPendingJobs("ws-1").get(0).requiredLabels());
            assertEquals("feature/x", store.getJobRecord("job-1").event().getTargetBranch());
            assertEquals("https://github.com/acme/widgets.git", store.getJobRecord("job-1").repoUrl());
        } finally {
            store.close();
        }
    }

    /**
     * A job whose factory cannot be kept is dispatched all the same, so its row
     * is written: the job stays visible, and holds its branch.
     */
    @Test(timeout = 30000)
    public void rowIsWrittenWhenTheFactoryCannotBeKept() throws Exception {
        JobStatsStore store = newStore();
        File dir = Files.createTempDirectory("recorder-recovery").toFile();
        PendingJobRecovery closed =
                new PendingJobRecovery(new File(dir, PendingJobRecovery.DATABASE_NAME).getAbsolutePath());
        closed.initialize();
        closed.close();
        try {
            store.setRecovery(closed);
            new JobLifecycleRecorder(store).recordSubmitted(job("job-1"), null, "ws-1", "job", null,
                    Instant.parse("2026-08-22T12:00:00Z"));
            assertEquals(1, store.getPendingJobs("ws-1").size());
        } finally {
            store.close();
        }
    }

    /**
     * A scanner-style synthetic failure recorded through the terminal path
     * persists even when the job was only ever SUBMITTED (never STARTED) — the
     * DEAD path must not depend on a notifier either.
     */
    @Test(timeout = 30000)
    public void recordsTerminalForNeverStartedJob() throws Exception {
        JobStatsStore store = newStore();
        try {
            JobLifecycleRecorder recorder = new JobLifecycleRecorder(store);
            recorder.recordSubmitted(job("job-1"), null, "ws-1", "job", null,
                    Instant.parse("2026-08-22T12:00:00Z"));
            recorder.recordTerminal("ws-1",
                    JobCompletionEvent.failed("job-1", "job", "stalled", null));
            Assert.assertEquals(JobCompletionEvent.Status.FAILED, store.getJob("job-1").getStatus());
        } finally {
            store.close();
        }
    }

    /**
     * A cancelled job's agent keeps running, so its own completion can arrive
     * after the cancellation. That late event is rejected — the record stays
     * {@code CANCELLED} with the cancellation reason — while the cancellation
     * event itself, dispatched after the row moved to {@code CANCELLED}, is
     * accepted.
     */
    @Test(timeout = 30000)
    public void lateCompletionOfCancelledJobIsRejected() throws Exception {
        JobStatsStore store = newStore();
        try {
            JobLifecycleRecorder recorder = new JobLifecycleRecorder(store);
            Instant submittedAt = Instant.parse("2026-08-22T12:00:00Z");
            recorder.recordSubmitted(job("job-1"), null, "ws-1", "job", null, submittedAt);
            recorder.recordStarted("job-1", "ws-1", "job", "node-a", submittedAt.plusSeconds(60));

            JobCompletionEvent cancel = JobCompletionEvent.cancelled("job-1", "job", "pull request #7 merged");
            Assert.assertTrue(store.cancelIfInFlight("job-1", cancel.getTimestamp(), "pull request #7 merged"));
            Assert.assertTrue("the cancellation event itself is recorded",
                    recorder.recordTerminal("ws-1", cancel));

            Assert.assertFalse("a late success is rejected",
                    recorder.recordTerminal("ws-1", JobCompletionEvent.success("job-1", "job")));
            Assert.assertFalse("a late failure is rejected",
                    recorder.recordTerminal("ws-1", JobCompletionEvent.failed("job-1", "job", "boom", null)));
            JobCompletionEvent persisted = store.getJob("job-1");
            Assert.assertEquals("the job stays CANCELLED", JobCompletionEvent.Status.CANCELLED, persisted.getStatus());
            Assert.assertEquals("the cancellation reason is kept", "pull request #7 merged",
                    persisted.getErrorMessage());
        } finally {
            store.close();
        }
    }

    /**
     * The rejection is specific to cancelled jobs: a completion for a job in
     * any other state, or for a job with no row, is recorded; a {@code null}
     * event is not.
     */
    @Test(timeout = 30000)
    public void completionOfUncancelledJobIsAccepted() throws Exception {
        JobStatsStore store = newStore();
        try {
            JobLifecycleRecorder recorder = new JobLifecycleRecorder(store);
            recorder.recordSubmitted(job("job-1"), null, "ws-1", "job", null,
                    Instant.parse("2026-08-22T12:00:00Z"));
            Assert.assertTrue("a running job's completion is recorded",
                    recorder.recordTerminal("ws-1", JobCompletionEvent.success("job-1", "job")));
            Assert.assertEquals(JobCompletionEvent.Status.SUCCESS, store.getJob("job-1").getStatus());

            Assert.assertTrue("a job with no row is recorded",
                    recorder.recordTerminal("ws-1", JobCompletionEvent.failed("job-2", "job", "x", null)));
            Assert.assertEquals(JobCompletionEvent.Status.FAILED, store.getJob("job-2").getStatus());

            Assert.assertFalse("a null event is not recorded", recorder.recordTerminal("ws-1", null));
        } finally {
            store.close();
        }
    }

    /**
     * A store that is present but not open (never initialised, or already
     * closed at shutdown) rejects nothing, so an ordinary terminal event is
     * still dispatched rather than silently dropped. This keeps a job's
     * listeners from hanging when the stats store is unavailable, matching the
     * {@link #nullStoreIsSilent() null-store} behaviour: only an
     * already-{@code CANCELLED} row suppresses dispatch.
     */
    @Test(timeout = 30000)
    public void closedStoreStillDispatchesTerminalEvent() throws Exception {
        JobStatsStore store = newStore();
        store.close();
        JobLifecycleRecorder recorder = new JobLifecycleRecorder(store);
        Assert.assertTrue("a closed store must not suppress an ordinary completion",
                recorder.recordTerminal("ws-1", JobCompletionEvent.success("job-1", "job")));
        Assert.assertTrue("a closed store must not suppress a failure either",
                recorder.recordTerminal("ws-1", JobCompletionEvent.failed("job-2", "job", "boom", null)));
    }

    /** A null store is tolerated silently so a stats-less controller records nothing. */
    @Test(timeout = 30000)
    public void nullStoreIsSilent() {
        JobLifecycleRecorder recorder = new JobLifecycleRecorder(null);
        recorder.recordSubmitted(job("job-1"), null, "ws-1", "job", null, Instant.now());
        recorder.recordStarted("job-1", "ws-1", "job", null, Instant.now());
        recorder.recordTerminal("ws-1", JobCompletionEvent.success("job-1", "job"));
        Assert.assertTrue("every lifecycle call must no-op without throwing", true);
    }
}
