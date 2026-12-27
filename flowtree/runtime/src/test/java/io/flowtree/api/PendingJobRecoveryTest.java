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

package io.flowtree.api;

import io.flowtree.controller.JobStatsStore;
import io.flowtree.controller.PendingJob;
import io.flowtree.job.JobFactory;
import io.flowtree.jobs.CodingAgentJob;
import io.flowtree.jobs.ShellCommandJob;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Covers controller-side recovery of persisted {@code SUBMITTED} jobs across a
 * restart: {@link PendingJobRecovery} re-dispatches the serialized factory for
 * a job the {@link JobStatsStore} still reports as {@code SUBMITTED}, exactly
 * once, while a job that has already started or completed — or whose blob was
 * cleared — is not re-dispatched.
 */
public class PendingJobRecoveryTest extends TestSuiteBase {

    /** Creates and initialises a stats store backed by a fresh temp HSQLDB. */
    private JobStatsStore newStatsStore(File dir) {
        JobStatsStore store = new JobStatsStore(new File(dir, "stats").getAbsolutePath());
        store.initialize();
        return store;
    }

    /** Creates and initialises a recovery store backed by a fresh temp HSQLDB. */
    private PendingJobRecovery newRecovery(File dir) {
        PendingJobRecovery recovery =
                new PendingJobRecovery(new File(dir, "job-recovery").getAbsolutePath());
        recovery.initialize();
        return recovery;
    }

    /** The set of job ids the stats store still reports as {@code SUBMITTED}. */
    private Set<String> pendingIds(JobStatsStore store) {
        Set<String> ids = new HashSet<>();
        for (PendingJob job : store.getPendingJobs(null)) {
            ids.add(job.jobId());
        }
        return ids;
    }

    /**
     * A persisted {@code SUBMITTED} job is re-dispatched exactly once, with its
     * factory faithfully reconstructed; a {@code STARTED} job is not.
     */
    @Test(timeout = 30000)
    public void recoversSubmittedButNotStarted() throws Exception {
        File dir = Files.createTempDirectory("recovery").toFile();
        dir.deleteOnExit();
        JobStatsStore stats = newStatsStore(dir);
        PendingJobRecovery previous = newRecovery(dir);
        PendingJobRecovery recovery = null;
        try {
            Instant now = Instant.parse("2026-08-22T12:00:00Z");

            CodingAgentJob.Factory submitted = new CodingAgentJob.Factory("submitted work");
            submitted.setTargetBranch("feature/submitted");
            String submittedId = submitted.getTaskId();
            stats.recordJobSubmitted(submittedId, "ws-1", "submitted work", null, null, now, null, null);
            previous.persist(submittedId, submitted.encode());

            CodingAgentJob.Factory started = new CodingAgentJob.Factory("started work");
            String startedId = started.getTaskId();
            stats.recordJobSubmitted(startedId, "ws-1", "started work", null, null, now, null, null);
            stats.recordJobStarted(startedId, "ws-1", "started work", "node-a", now.plusSeconds(60));
            previous.persist(startedId, started.encode());

            // The restarted controller opens a fresh store over the same file.
            previous.close();
            recovery = newRecovery(dir);

            List<JobFactory> dispatched = new ArrayList<>();
            int count = recovery.recover(pendingIds(stats), dispatched::add);

            Assert.assertEquals("only the SUBMITTED job is re-dispatched", 1, count);
            Assert.assertEquals("exactly one factory handed to dispatch", 1, dispatched.size());
            Assert.assertEquals("the re-dispatched job is the submitted one",
                    submittedId, dispatched.get(0).getTaskId());
            Assert.assertTrue("the re-dispatched factory keeps its type",
                    dispatched.get(0) instanceof CodingAgentJob.Factory);
            Assert.assertEquals("the recovered factory's branch survives",
                    "feature/submitted",
                    ((CodingAgentJob.Factory) dispatched.get(0)).getTargetBranch());

            int again = recovery.recover(pendingIds(stats), dispatched::add);
            Assert.assertEquals("a second sweep in the same process re-dispatches nothing", 0, again);
            Assert.assertEquals(1, dispatched.size());
        } finally {
            previous.close();
            if (recovery != null) recovery.close();
            stats.close();
        }
    }

    /** A terminal job's persisted factory is cleared and never re-dispatched. */
    @Test(timeout = 30000)
    public void clearedFactoryIsNotRecovered() throws Exception {
        File dir = Files.createTempDirectory("recovery-clear").toFile();
        dir.deleteOnExit();
        JobStatsStore stats = newStatsStore(dir);
        PendingJobRecovery recovery = newRecovery(dir);
        try {
            Instant now = Instant.parse("2026-08-22T12:00:00Z");
            CodingAgentJob.Factory factory = new CodingAgentJob.Factory("work");
            String jobId = factory.getTaskId();
            stats.recordJobSubmitted(jobId, "ws-1", "work", null, null, now, null, null);
            recovery.persist(jobId, factory.encode());

            recovery.clear(jobId);

            List<JobFactory> dispatched = new ArrayList<>();
            // The stats row is still SUBMITTED, so only the missing blob keeps it
            // from being recovered — proving clear() removed the factory.
            int count = recovery.recover(pendingIds(stats), dispatched::add);
            Assert.assertEquals("a cleared factory is not re-dispatched", 0, count);
            Assert.assertTrue(dispatched.isEmpty());
        } finally {
            recovery.close();
            stats.close();
        }
    }

    /**
     * A job persisted by the running process — one submitted after the endpoint
     * began accepting requests but before the startup sweep — is not
     * re-dispatched, while a job persisted by a previous process still is.
     */
    @Test(timeout = 30000)
    public void jobPersistedByThisProcessIsNotRecovered() throws Exception {
        File dir = Files.createTempDirectory("recovery-current").toFile();
        dir.deleteOnExit();
        JobStatsStore stats = newStatsStore(dir);
        try {
            Instant now = Instant.parse("2026-08-22T12:00:00Z");

            CodingAgentJob.Factory previous = new CodingAgentJob.Factory("previous process work");
            String previousId = previous.getTaskId();
            stats.recordJobSubmitted(previousId, "ws-1", "previous process work", null, null, now, null, null);
            PendingJobRecovery before = newRecovery(dir);
            before.persist(previousId, previous.encode());
            before.close();

            PendingJobRecovery current = newRecovery(dir);
            try {
                CodingAgentJob.Factory fresh = new CodingAgentJob.Factory("fresh work");
                String freshId = fresh.getTaskId();
                stats.recordJobSubmitted(freshId, "ws-1", "fresh work", null, null, now.plusSeconds(5), null, null);
                current.persist(freshId, fresh.encode());

                Assert.assertEquals("both jobs are still SUBMITTED", 2, pendingIds(stats).size());

                List<JobFactory> dispatched = new ArrayList<>();
                int count = current.recover(pendingIds(stats), dispatched::add);
                Assert.assertEquals("only the previous process's job is re-dispatched", 1, count);
                Assert.assertEquals(previousId, dispatched.get(0).getTaskId());
            } finally {
                current.close();
            }
        } finally {
            stats.close();
        }
    }

    /** Persisted factories survive a close/reopen of the recovery store. */
    @Test(timeout = 30000)
    public void persistedFactorySurvivesReopen() throws Exception {
        File dir = Files.createTempDirectory("recovery-reopen").toFile();
        dir.deleteOnExit();
        JobStatsStore stats = newStatsStore(dir);
        try {
            Instant now = Instant.parse("2026-08-22T12:00:00Z");
            CodingAgentJob.Factory factory = new CodingAgentJob.Factory("durable work");
            String jobId = factory.getTaskId();
            stats.recordJobSubmitted(jobId, "ws-1", "durable work", null, null, now, null, null);

            PendingJobRecovery first = newRecovery(dir);
            first.persist(jobId, factory.encode());
            first.close();

            PendingJobRecovery second = newRecovery(dir);
            try {
                List<JobFactory> dispatched = new ArrayList<>();
                int count = second.recover(pendingIds(stats), dispatched::add);
                Assert.assertEquals("the persisted factory survives a reopen", 1, count);
                Assert.assertEquals(jobId, dispatched.get(0).getTaskId());
            } finally {
                second.close();
            }
        } finally {
            stats.close();
        }
    }

    /**
     * The submission a job was accepted with is kept beside its factory, read
     * back across a reopen, and removed with it when the job ends; a job
     * persisted without one has none.
     */
    @Test(timeout = 30000)
    public void keepsTheSubmissionUntilTheJobEnds() throws Exception {
        File dir = Files.createTempDirectory("recovery-submission").toFile();
        dir.deleteOnExit();
        String body = "{\"prompt\":\"submitted work\",\"requiredLabels\":{\"platform\":\"linux\"}}";
        CodingAgentJob.Factory submitted = new CodingAgentJob.Factory("submitted work");
        CodingAgentJob.Factory bare = new CodingAgentJob.Factory("bare work");

        PendingJobRecovery first = newRecovery(dir);
        first.persist(submitted.getTaskId(), submitted.encode(), body);
        first.persist(bare.getTaskId(), bare.encode());
        first.close();

        PendingJobRecovery second = newRecovery(dir);
        try {
            Assert.assertEquals("the submission survives a reopen", body, second.submission(submitted.getTaskId()));
            Assert.assertNull("a job persisted without a submission has none", second.submission(bare.getTaskId()));
            Assert.assertNull("an unknown job has none", second.submission("job-unknown"));

            second.clear(submitted.getTaskId());
            Assert.assertNull("an ended job's submission is removed", second.submission(submitted.getTaskId()));
        } finally {
            second.close();
        }
    }

    /**
     * A recovery database created before submissions were kept gains the
     * column when it is opened: its existing factories are still recovered and
     * new jobs keep their submissions.
     */
    @Test(timeout = 30000)
    public void addsTheSubmissionColumnToAnEarlierDatabase() throws Exception {
        File dir = Files.createTempDirectory("recovery-migrate").toFile();
        dir.deleteOnExit();
        String path = new File(dir, "job-recovery").getAbsolutePath();
        CodingAgentJob.Factory earlier = new CodingAgentJob.Factory("earlier work");
        try (Connection connection = DriverManager.getConnection(
                "jdbc:hsqldb:file:" + path + ";shutdown=true", "SA", "");
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE recoverable_job (job_id VARCHAR(255) PRIMARY KEY,"
                    + " factory_blob LONGVARCHAR NOT NULL)");
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO recoverable_job (job_id, factory_blob) VALUES (?, ?)")) {
                insert.setString(1, earlier.getTaskId());
                insert.setString(2, earlier.encode());
                insert.executeUpdate();
            }
        }

        PendingJobRecovery recovery = newRecovery(dir);
        try {
            CodingAgentJob.Factory later = new CodingAgentJob.Factory("later work");
            recovery.persist(later.getTaskId(), later.encode(), "{\"prompt\":\"later work\"}");

            Assert.assertEquals("{\"prompt\":\"later work\"}", recovery.submission(later.getTaskId()));
            Assert.assertNull(recovery.submission(earlier.getTaskId()));
            List<JobFactory> dispatched = new ArrayList<>();
            Assert.assertEquals("the earlier factory is still recovered", 1,
                    recovery.recover(Set.of(earlier.getTaskId()), dispatched::add));
        } finally {
            recovery.close();
        }
    }

    /**
     * A job whose persisted factory asks for self-notify is reported across a
     * reopen, still when its factory is persisted again, and no longer once the
     * job ends; a factory without the setting and one of a job kind that never
     * asks for it are not reported.
     */
    @Test(timeout = 30000)
    public void reportsSelfNotifyJobsFromTheirFactoriesUntilTheyEnd() throws Exception {
        File dir = Files.createTempDirectory("recovery-self-notify").toFile();
        dir.deleteOnExit();
        ShellCommandJob.Factory marked = new ShellCommandJob.Factory("echo marked");
        marked.setSelfNotify(true);
        ShellCommandJob.Factory unmarked = new ShellCommandJob.Factory("echo unmarked");
        CodingAgentJob.Factory agent = new CodingAgentJob.Factory("agent work");

        PendingJobRecovery first = newRecovery(dir);
        Assert.assertTrue("an empty store reports no self-notify jobs", first.selfNotifyJobIds().isEmpty());
        first.persist(marked.getTaskId(), marked.toWire());
        first.persist(unmarked.getTaskId(), unmarked.toWire());
        first.persist(agent.getTaskId(), agent.toWire());
        first.close();

        PendingJobRecovery second = newRecovery(dir);
        try {
            Assert.assertEquals("only the self-notify job survives the reopen as self-notify",
                    Set.of(marked.getTaskId()), second.selfNotifyJobIds());

            second.persist(marked.getTaskId(), marked.toWire(), "{\"command\":\"echo again\"}");
            Assert.assertEquals("persisting the factory again keeps the setting",
                    Set.of(marked.getTaskId()), second.selfNotifyJobIds());

            second.clear(marked.getTaskId());
            Assert.assertTrue("an ended job is no longer self-notify", second.selfNotifyJobIds().isEmpty());
        } finally {
            second.close();
        }
    }

    /**
     * A stored blob that does not decode is left out of the self-notify jobs
     * without hiding the jobs whose factories do decode.
     */
    @Test(timeout = 30000)
    public void skipsAnUndecodableBlobWhenReportingSelfNotifyJobs() throws Exception {
        File dir = Files.createTempDirectory("recovery-self-notify-undecodable").toFile();
        dir.deleteOnExit();
        ShellCommandJob.Factory marked = new ShellCommandJob.Factory("echo marked");
        marked.setSelfNotify(true);

        PendingJobRecovery recovery = newRecovery(dir);
        try {
            recovery.persist("job-undecodable", "no.such.Factory::selfNotify:=true");
            recovery.persist(marked.getTaskId(), marked.toWire());
            Assert.assertEquals(Set.of(marked.getTaskId()), recovery.selfNotifyJobIds());
        } finally {
            recovery.close();
        }
    }
}
