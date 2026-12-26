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

import io.flowtree.controller.ActiveJob;
import io.flowtree.controller.JobRecord;
import io.flowtree.controller.PendingJob;
import io.flowtree.workstream.Workstream;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.time.Duration;
import java.time.Instant;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests of the values {@link BranchSubmissionGate} decides with:
 * {@link BranchSubmissionGate.BlockingJob#since}, which orders the jobs in
 * flight, {@link BranchSubmissionGate.BlockingJob#isLost}, which holds a
 * {@link BranchQueue} entry behind a job that never started, and
 * {@link BranchSubmissionGate.Target#of}, which fills in what a job does not name.
 */
public class BranchSubmissionGateRecordsTest extends TestSuiteBase {

    /** The lost threshold the tests judge pending jobs by. */
    private static final Duration THRESHOLD = Duration.ofMinutes(30);

    /** The reference instant of every test. */
    private static final Instant NOW = Instant.parse("2026-12-25T12:00:00Z");

    /** A job held only in memory has no known start and is never lost. */
    @Test(timeout = 10000)
    public void jobWithoutRecordHasNoStartAndIsNotLost() {
        BranchSubmissionGate.BlockingJob job = new BranchSubmissionGate.BlockingJob("job-1", "ws-1", null);
        assertNull(job.since());
        assertFalse(job.isLost(THRESHOLD, NOW));
    }

    /** A running job is dated by its start and is not lost, however old it is. */
    @Test(timeout = 10000)
    public void runningJobIsDatedByItsStartAndNeverLost() {
        Instant started = NOW.minus(Duration.ofHours(5));
        ActiveJob active = new ActiveJob("job-1", "ws-1", started, started, "running", "node-1");
        BranchSubmissionGate.BlockingJob job = blocking(new JobRecord(null, null, active, started, null, null));
        assertEquals(started, job.since());
        assertFalse(job.isLost(THRESHOLD, NOW));
    }

    /**
     * A pending job is dated by its acceptance, and is lost only once it has
     * waited past the threshold: not at the threshold itself.
     */
    @Test(timeout = 10000)
    public void pendingJobIsLostOnlyPastTheThreshold() {
        Instant recent = NOW.minus(Duration.ofMinutes(5));
        Instant atThreshold = NOW.minus(THRESHOLD);
        Instant old = NOW.minus(Duration.ofHours(2));

        BranchSubmissionGate.BlockingJob fresh = pending(recent);
        BranchSubmissionGate.BlockingJob edge = pending(atThreshold);
        BranchSubmissionGate.BlockingJob lost = pending(old);

        assertEquals(recent, fresh.since());
        assertEquals(old, lost.since());
        assertFalse(fresh.isLost(THRESHOLD, NOW));
        assertFalse(edge.isLost(THRESHOLD, NOW));
        assertTrue(lost.isLost(THRESHOLD, NOW));
    }

    /** A record with neither a pending nor an active row (the job ended) has no start and is not lost. */
    @Test(timeout = 10000)
    public void endedJobHasNoStartAndIsNotLost() {
        BranchSubmissionGate.BlockingJob job = blocking(new JobRecord(null, null, null, NOW, null, null));
        assertNull(job.since());
        assertFalse(job.isLost(THRESHOLD, NOW));
    }

    /** What the job names wins over the workstream's own repository and branch. */
    @Test(timeout = 10000)
    public void targetKeepsWhatTheJobNames() {
        Workstream ws = workstream();
        BranchSubmissionGate.Target target =
                BranchSubmissionGate.Target.of("ws-1", ws, "https://example.com/other.git", "feature/x");
        assertEquals("ws-1", target.workstreamId());
        assertSame(ws, target.workstream());
        assertEquals("https://example.com/other.git", target.repoUrl());
        assertEquals("feature/x", target.branch());
    }

    /** A null or empty repository or branch defaults to the workstream's own. */
    @Test(timeout = 10000)
    public void targetDefaultsToTheWorkstream() {
        Workstream ws = workstream();
        BranchSubmissionGate.Target unnamed = BranchSubmissionGate.Target.of("ws-1", ws, null, null);
        BranchSubmissionGate.Target empty = BranchSubmissionGate.Target.of("ws-1", ws, "", "");
        assertEquals("https://example.com/repo.git", unnamed.repoUrl());
        assertEquals("project/main-work", unnamed.branch());
        assertEquals("https://example.com/repo.git", empty.repoUrl());
        assertEquals("project/main-work", empty.branch());
    }

    /**
     * A job of a workstream that is not registered keeps what it names, and
     * what it does not name is unknown rather than defaulted.
     */
    @Test(timeout = 10000)
    public void targetOfUnregisteredWorkstreamLeavesUnnamedValuesUnknown() {
        BranchSubmissionGate.Target named =
                BranchSubmissionGate.Target.of("ws-gone", null, "https://example.com/repo.git", "feature/y");
        assertEquals("ws-gone", named.workstreamId());
        assertNull(named.workstream());
        assertEquals("https://example.com/repo.git", named.repoUrl());
        assertEquals("feature/y", named.branch());

        BranchSubmissionGate.Target unnamed = BranchSubmissionGate.Target.of("ws-gone", null, "", null);
        assertNull(unnamed.repoUrl());
        assertNull(unnamed.branch());
    }

    /**
     * Returns a job in flight with the given record.
     *
     * @param record the job's record
     * @return the job
     */
    private static BranchSubmissionGate.BlockingJob blocking(JobRecord record) {
        return new BranchSubmissionGate.BlockingJob("job-1", "ws-1", record);
    }

    /**
     * Returns a pending job accepted at {@code submittedAt}.
     *
     * @param submittedAt when the job was accepted
     * @return the job
     */
    private static BranchSubmissionGate.BlockingJob pending(Instant submittedAt) {
        PendingJob pending = new PendingJob("job-1", "ws-1", submittedAt, "tester", null, "waiting");
        return blocking(new JobRecord(null, pending, null, submittedAt, null, null));
    }

    /**
     * Returns a registered workstream with its own repository and default branch.
     *
     * @return the workstream
     */
    private static Workstream workstream() {
        Workstream ws = new Workstream("ws-1", "C123", "#test");
        ws.setRepoUrl("https://example.com/repo.git");
        ws.setDefaultBranch("project/main-work");
        return ws;
    }
}
