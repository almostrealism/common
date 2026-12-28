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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.flowtree.controller.ActiveJob;
import io.flowtree.controller.JobRecord;
import io.flowtree.controller.JobStateUnavailableException;
import io.flowtree.controller.JobStatsStore;
import io.flowtree.jobs.JobCompletionEvent;
import io.flowtree.workstream.Workstream;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.nio.file.Files;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Tests that {@code POST /api/submit} admits at most one job in flight per
 * repository branch, atomically, whichever workstream the submission names.
 *
 * <p>Every submission source — a person's tool, CI, a schedule — reaches the
 * controller through this one path, so these tests drive it over HTTP rather
 * than a client-side pre-check that reads the job list and then submits.</p>
 */
public class BranchSubmissionGateSubmitTest extends FlowTreeApiSubmitTestBase {

    /** Parses submission responses. */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** The repository every workstream in this class commits to. */
    private static final String REPO = "https://github.com/example-org/example-repo.git";

    /** The branch the primary workstream works. */
    private static final String BRANCH = "feature/one-at-a-time";

    /** The primary workstream's identifier. */
    private static final String WORKSTREAM_ID = "ws-gate";

    /** The job statistics store wired into the endpoint. */
    private JobStatsStore store;

    /** The dispatch queue standing in for the FlowTree server. */
    private QueueCapturingServer server;

    /**
     * Wires a job store and a server with one connected agent, and registers
     * the primary workstream.
     *
     * @throws IOException if the store directory cannot be created
     */
    @Before
    public void wire() throws IOException {
        File dir = Files.createTempDirectory("branch-gate").toFile();
        store = new JobStatsStore(new File(dir, "stats").getAbsolutePath());
        store.initialize();
        endpoint.setStatsStore(store);
        notifier.setStatsStore(store);
        server = new QueueCapturingServer();
        endpoint.setServer(server);
        register(WORKSTREAM_ID, REPO, BRANCH, null);
    }

    /** Closes the job store. */
    @After
    public void closeStore() {
        if (store != null) store.close();
    }

    /**
     * Many submissions for one workstream, released at the same instant from
     * separate threads, enqueue exactly one job: the in-flight check and the
     * reservation are one atomic step, so no two submissions both pass it.
     *
     * @throws Exception if a submission thread fails
     */
    @Test(timeout = 60000)
    public void concurrentSubmissionsAcceptExactlyOne() throws Exception {
        List<String> bodies = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            bodies.add("{\"prompt\":\"work " + i + "\",\"workstreamId\":\"" + WORKSTREAM_ID + "\"}");
        }
        assertExactlyOneAccepted(bodies);
    }

    /**
     * Submissions released at the same instant for two workstreams registered
     * on the same repository branch enqueue exactly one job: a reservation
     * held for one workstream blocks the other, not only its own.
     *
     * @throws Exception if a submission thread fails
     */
    @Test(timeout = 60000)
    public void concurrentSubmissionsAcrossWorkstreamsOnOneBranchAcceptExactlyOne() throws Exception {
        register("ws-twin", "git@github.com:example-org/example-repo.git", BRANCH, null);
        List<String> bodies = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            String workstreamId = i % 2 == 0 ? WORKSTREAM_ID : "ws-twin";
            bodies.add("{\"prompt\":\"work " + i + "\",\"workstreamId\":\"" + workstreamId + "\"}");
        }
        assertExactlyOneAccepted(bodies);
    }

    /**
     * A submission that passes the gate and is then rejected by a later
     * guard releases its reservation, so it never leaves the branch held: the
     * next submission is accepted.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 30000)
    public void submissionRejectedAfterTheGateReleasesTheBranch() throws IOException {
        JsonNode rejected = submit("{\"prompt\":\"work\",\"workstreamId\":\"" + WORKSTREAM_ID
                + "\",\"postCompletionCommand\":\"mvn test -pl engine/utils\"}");
        assertFalse(rejected.toString(), rejected.path("ok").asBoolean());
        assertFalse(rejected.toString(), rejected.hasNonNull("jobId"));
        assertTrue(server.queued.isEmpty());

        JsonNode accepted = submit(body(WORKSTREAM_ID));
        assertTrue(accepted.toString(), accepted.hasNonNull("jobId"));
        assertEquals(1, server.queued.size());
    }

    /**
     * A job that was accepted and never picked up holds its branch, and the
     * explicit concurrent-on-branch choice is the way past it: an operator can
     * still run work on the branch beside the dropped job.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 30000)
    public void concurrentOnBranchAdmitsAJobBesideALostOne() throws IOException {
        store.recordJobSubmitted("job-dropped", WORKSTREAM_ID, "dropped work", null, null,
                Instant.now().minusSeconds(48 * 3600), null, null);
        assertEquals("collision", submit(body(WORKSTREAM_ID)).path("refusal").asText());

        JsonNode beside = submit("{\"prompt\":\"beside it\",\"workstreamId\":\"" + WORKSTREAM_ID
                + "\",\"concurrentOnBranch\":true}");
        assertTrue(beside.toString(), beside.hasNonNull("jobId"));
        assertEquals(1, server.queued.size());
    }

    /**
     * Posts every body from its own thread, all released at the same instant,
     * and asserts that exactly one is accepted and every other is refused as
     * a collision.
     *
     * @param bodies the submission bodies
     * @throws Exception if a submission thread fails
     */
    private void assertExactlyOneAccepted(List<String> bodies) throws Exception {
        int submitters = bodies.size();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(submitters);
        try {
            List<Future<JsonNode>> results = new ArrayList<>();
            for (String json : bodies) {
                Callable<JsonNode> submit = () -> {
                    start.await();
                    return submit(json);
                };
                results.add(pool.submit(submit));
            }
            start.countDown();

            int accepted = 0;
            int refused = 0;
            for (Future<JsonNode> result : results) {
                JsonNode response = result.get(30, TimeUnit.SECONDS);
                if (response.hasNonNull("jobId")) accepted++;
                if ("collision".equals(response.path("refusal").asText())) refused++;
            }
            assertEquals("exactly one concurrent submission is accepted", 1, accepted);
            assertEquals("every other one is refused as a collision", submitters - 1, refused);
            assertEquals("exactly one job is enqueued", 1, server.queued.size());
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * A submission while a job is pending is refused, and the refusal names
     * the blocking job and where to look it up.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 30000)
    public void submissionWhileAJobIsPendingNamesTheBlockingJob() throws IOException {
        String first = submit(body(WORKSTREAM_ID)).path("jobId").asText();
        assertFalse(first.isEmpty());

        JsonNode second = submit(body(WORKSTREAM_ID));
        assertFalse("the second job is not accepted", second.hasNonNull("jobId"));
        assertEquals("collision", second.path("refusal").asText());
        String reason = second.path("reason").asText();
        assertTrue(reason, reason.contains(first));
        assertTrue(reason, reason.contains(WORKSTREAM_ID));
        assertTrue(reason, reason.contains("/api/jobs/" + first));
        assertEquals(first, second.path("blockingJobs").get(0).path("jobId").asText());
        assertEquals(1, server.queued.size());
    }

    /**
     * The explicit concurrent-on-branch choice admits a second job beside the
     * one in flight.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 30000)
    public void concurrentOnBranchAdmitsASecondJob() throws IOException {
        assertTrue(submit(body(WORKSTREAM_ID)).hasNonNull("jobId"));
        JsonNode second = submit("{\"prompt\":\"beside it\",\"workstreamId\":\"" + WORKSTREAM_ID
                + "\",\"concurrentOnBranch\":true}");
        assertTrue(second.toString(), second.hasNonNull("jobId"));
        assertEquals(2, server.queued.size());
    }

    /**
     * A job running on a workstream whose dependent repository is checked out
     * on the same branch blocks a submission to the repository's own
     * workstream, and the reverse: both commit to the same repository branch.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 30000)
    public void dependentRepositoryWorkstreamSharesTheBranch() throws IOException {
        register("ws-downstream", "https://github.com/example-org/downstream.git", BRANCH, REPO);
        store.recordJobStarted("job-downstream", "ws-downstream", "downstream work", Instant.now());

        JsonNode refused = submit(body(WORKSTREAM_ID));
        Assert.assertEquals(refused.toString(), "collision", refused.path("refusal").asText());
        assertTrue(refused.path("reason").asText().contains("job-downstream"));

        store.recordJobCompleted("ws-downstream", JobCompletionEvent.success("job-downstream", "done"));
        String upstreamJob = submit(body(WORKSTREAM_ID)).path("jobId").asText();
        assertFalse(upstreamJob.isEmpty());

        JsonNode reverse = submit(body("ws-downstream"));
        Assert.assertEquals(reverse.toString(), "collision", reverse.path("refusal").asText());
        assertTrue(reverse.path("reason").asText().contains(upstreamJob));
    }

    /**
     * A trunk is a branch like any other: a job in flight on a trunk workstream
     * whose dependent repository is checked out on that trunk blocks a
     * submission to the dependent repository's trunk, since both jobs would
     * push it.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 30000)
    public void trunkJobBlocksTheTrunkOfItsDependentRepository() throws IOException {
        register("ws-downstream-trunk", "https://github.com/example-org/downstream.git", "master", REPO);
        register("ws-trunk", REPO, "master", null);
        store.recordJobStarted("job-downstream-trunk", "ws-downstream-trunk", "trunk work", Instant.now());

        JsonNode refused = submit(body("ws-trunk"));
        Assert.assertEquals(refused.toString(), "collision", refused.path("refusal").asText());
        assertTrue(refused.path("reason").asText().contains("job-downstream-trunk"));
        assertTrue(server.queued.isEmpty());
    }

    /**
     * Two workstreams with different primary repositories that check out the
     * same dependent repository on the same branch share that branch: a job in
     * flight on one blocks a submission to the other. Workstreams whose
     * dependent repositories differ do not block each other.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 30000)
    public void sharedDependentRepositoryOnlyBlocksWhenTheSameRepository() throws IOException {
        String shared = "https://github.com/example-org/shared-lib.git";
        register("ws-app-one", "https://github.com/example-org/app-one.git", BRANCH, shared);
        register("ws-app-two", "https://github.com/example-org/app-two.git", BRANCH,
                "git@github.com:example-org/shared-lib.git");
        register("ws-app-three", "https://github.com/example-org/app-three.git", BRANCH,
                "https://github.com/example-org/other-lib.git");
        store.recordJobStarted("job-app-one", "ws-app-one", "app one work", Instant.now());

        JsonNode refused = submit(body("ws-app-two"));
        Assert.assertEquals(refused.toString(), "collision", refused.path("refusal").asText());
        assertTrue(refused.path("reason").asText().contains("job-app-one"));
        assertEquals(1, refused.path("blockingJobs").size());
        assertEquals("ws-app-one", refused.path("blockingJobs").get(0).path("workstreamId").asText());

        JsonNode admitted = submit(body("ws-app-three"));
        assertTrue(admitted.toString(), admitted.hasNonNull("jobId"));
    }

    /**
     * A job submitted for a workstream's dependent repository also checks out
     * and commits to the workstream's primary one, so it blocks a submission to
     * another workstream on the primary repository's branch, and the reverse.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 30000)
    public void companionJobHoldsItsWorkstreamsPrimaryRepository() throws IOException {
        String library = "https://github.com/example-org/library.git";
        register("ws-pair", "git@github.com:example-org/example-repo.git", BRANCH, library);
        String companion = "{\"prompt\":\"companion work\",\"workstreamId\":\"ws-pair\",\"repoUrl\":\""
                + library + "\"}";
        String companionJob = submit(companion).path("jobId").asText();
        assertFalse(companionJob.isEmpty());

        JsonNode refused = submit(body(WORKSTREAM_ID));
        Assert.assertEquals(refused.toString(), "collision", refused.path("refusal").asText());
        assertEquals(companionJob, refused.path("blockingJobs").get(0).path("jobId").asText());

        store.recordJobCompleted("ws-pair", JobCompletionEvent.success(companionJob, "done"));
        String primaryJob = submit(body(WORKSTREAM_ID)).path("jobId").asText();
        assertFalse(primaryJob.isEmpty());
        JsonNode reverse = submit(companion);
        Assert.assertEquals(reverse.toString(), "collision", reverse.path("refusal").asText());
        assertEquals(primaryJob, reverse.path("blockingJobs").get(0).path("jobId").asText());
    }

    /**
     * A second workstream registered on the same repository branch counts as
     * the same branch.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 30000)
    public void anotherWorkstreamOnTheSameBranchBlocks() throws IOException {
        register("ws-twin", "git@github.com:example-org/example-repo.git", BRANCH, null);
        store.recordJobStarted("job-twin", "ws-twin", "twin work", Instant.now());

        JsonNode refused = submit(body(WORKSTREAM_ID));
        Assert.assertEquals(refused.toString(), "collision", refused.path("refusal").asText());
        assertTrue(refused.path("reason").asText().contains("job-twin"));
    }

    /**
     * A submission that sends an empty repository URL names no repository, so
     * it is judged by its workstream's own: a job in flight on another
     * workstream registered on that repository branch still blocks it.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 30000)
    public void emptyRepositoryUrlIsJudgedByTheWorkstreamRepository() throws IOException {
        register("ws-twin", REPO, BRANCH, null);
        store.recordJobStarted("job-twin", "ws-twin", "twin work", Instant.now());

        JsonNode refused = submit("{\"prompt\":\"work\",\"workstreamId\":\"" + WORKSTREAM_ID
                + "\",\"repoUrl\":\"\"}");
        assertFalse(refused.toString(), refused.hasNonNull("jobId"));
        Assert.assertEquals(refused.toString(), "collision", refused.path("refusal").asText());
        assertTrue(refused.path("reason").asText().contains("job-twin"));
        assertTrue(server.queued.isEmpty());
    }

    /**
     * A submission that sends an empty repository URL and an empty target
     * branch names neither, so the accepted job records its workstream's own
     * repository and branch, never the empty strings.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 30000)
    public void emptyRepositoryAndBranchRecordTheWorkstreamDefaults() throws IOException {
        String jobId = submit("{\"prompt\":\"work\",\"workstreamId\":\"" + WORKSTREAM_ID
                + "\",\"repoUrl\":\"\",\"targetBranch\":\"\"}").path("jobId").asText();
        assertFalse(jobId.isEmpty());
        Assert.assertEquals(REPO, store.getJobRecord(jobId).repoUrl());
        Assert.assertEquals(BRANCH, store.getJobRecord(jobId).event().getTargetBranch());
    }

    /**
     * A job on another branch of the repository does not block.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 30000)
    public void anotherBranchDoesNotBlock() throws IOException {
        register("ws-other", REPO, "feature/elsewhere", null);
        store.recordJobStarted("job-other", "ws-other", "other work", Instant.now());

        assertTrue(submit(body(WORKSTREAM_ID)).hasNonNull("jobId"));
    }

    /**
     * A job submitted on another workstream to an explicit target branch is
     * judged by that branch, not by its workstream's own: while it is in
     * flight it blocks a submission to the workstream whose branch it is, and
     * the job record holds the repository and branch it was submitted for.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 30000)
    public void explicitBranchOnAnotherWorkstreamBlocks() throws IOException {
        register("ws-elsewhere", REPO, "feature/elsewhere", null);
        String elsewhere = submit("{\"prompt\":\"work\",\"workstreamId\":\"ws-elsewhere\",\"targetBranch\":\""
                + BRANCH + "\"}").path("jobId").asText();
        assertFalse(elsewhere.isEmpty());
        Assert.assertEquals(BRANCH, store.getJobRecord(elsewhere).event().getTargetBranch());
        Assert.assertEquals(REPO, store.getJobRecord(elsewhere).repoUrl());

        JsonNode refused = submit(body(WORKSTREAM_ID));
        Assert.assertEquals(refused.toString(), "collision", refused.path("refusal").asText());
        assertTrue(refused.path("reason").asText().contains(elsewhere));
        assertEquals(1, server.queued.size());
    }

    /**
     * When the record of a job in flight cannot be read, the branch that job
     * was submitted to is unknown, so the submission is refused as unknown
     * state. It is never judged by the job's workstream's own branch, which
     * would let a submission start beside a job sent to its branch from
     * another workstream.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 30000)
    public void unreadableJobRecordRefusesTheSubmission() throws IOException {
        store.close();
        UnreadableRecordStore unreadable = new UnreadableRecordStore(
                new File(Files.createTempDirectory("branch-gate-record").toFile(), "stats").getAbsolutePath());
        store = unreadable;
        store.initialize();
        endpoint.setStatsStore(store);
        notifier.setStatsStore(store);
        register("ws-elsewhere", REPO, "feature/elsewhere", null);
        String elsewhere = submit("{\"prompt\":\"work\",\"workstreamId\":\"ws-elsewhere\",\"targetBranch\":\""
                + BRANCH + "\"}").path("jobId").asText();
        assertFalse(elsewhere.isEmpty());

        unreadable.failRecords = true;
        JsonNode refused = submit(body(WORKSTREAM_ID));
        assertFalse(refused.toString(), refused.hasNonNull("jobId"));
        Assert.assertEquals(refused.toString(), "jobStateUnknown", refused.path("refusal").asText());
        assertEquals(1, server.queued.size());
    }

    /**
     * A job recorded for another branch does not block, even on a workstream
     * whose own branch is the one asked for: each in-flight job is judged by
     * the branch recorded for it.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 30000)
    public void recordedOtherBranchDoesNotBlock() throws IOException {
        register("ws-twin", REPO, BRANCH, null);
        store.recordJobSubmitted("job-twin-other", "ws-twin", "other branch work", null, null,
                Instant.now(), "feature/elsewhere", REPO);
        JsonNode accepted = submit(body(WORKSTREAM_ID));
        assertTrue(accepted.toString(), accepted.hasNonNull("jobId"));
        assertEquals(1, server.queued.size());
    }

    /**
     * A job accepted long ago and never started (reported as {@code LOST})
     * and a running job that has stopped heartbeating (reported as
     * {@code UNRESPONSIVE}) still block: either can still take the branch.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 30000)
    public void lostAndUnresponsiveJobsStillBlock() throws IOException {
        Instant longAgo = Instant.now().minusSeconds(48 * 3600);
        store.recordJobSubmitted("job-lost", WORKSTREAM_ID, "lost work", null, null, longAgo, null, null);
        JsonNode refused = submit(body(WORKSTREAM_ID));
        assertEquals("collision", refused.path("refusal").asText());
        assertTrue(refused.path("reason").asText().contains("job-lost"));

        store.recordJobCompleted(WORKSTREAM_ID, JobCompletionEvent.failed("job-lost", "lost work", "gone", null));
        store.recordJobStarted("job-silent", WORKSTREAM_ID, "silent work", longAgo);
        JsonNode silent = submit(body(WORKSTREAM_ID));
        assertEquals("collision", silent.path("refusal").asText());
        assertTrue(silent.path("reason").asText().contains("job-silent"));
    }

    /**
     * A finished job does not block the next one.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 30000)
    public void finishedJobDoesNotBlock() throws IOException {
        store.recordJobStarted("job-done", WORKSTREAM_ID, "work", Instant.now().minusSeconds(60));
        store.recordJobCompleted(WORKSTREAM_ID, JobCompletionEvent.success("job-done", "work"));

        assertTrue(submit(body(WORKSTREAM_ID)).hasNonNull("jobId"));
    }

    /**
     * A job that ended between the listing of in-flight jobs and the read of
     * its record does not block: the record read under the queue lock is the
     * newer answer, so a stale listing never refuses the next job.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 30000)
    public void jobEndedSinceTheListingDoesNotBlock() throws IOException {
        store.close();
        StaleListingStore stale = new StaleListingStore(
                new File(Files.createTempDirectory("branch-gate-stale").toFile(), "stats").getAbsolutePath());
        store = stale;
        store.initialize();
        endpoint.setStatsStore(store);
        notifier.setStatsStore(store);
        store.recordJobStarted("job-ended", WORKSTREAM_ID, "work", Instant.now().minusSeconds(60));
        store.recordJobCompleted(WORKSTREAM_ID, JobCompletionEvent.success("job-ended", "work"));

        stale.staleJobId = "job-ended";
        assertEquals(List.of("job-ended"), notifier.getInFlightJobIds(WORKSTREAM_ID));
        JsonNode accepted = submit(body(WORKSTREAM_ID));
        assertTrue(accepted.toString(), accepted.hasNonNull("jobId"));
        assertFalse(accepted.toString(), accepted.has("refusal"));
        assertEquals(1, server.queued.size());
    }

    /**
     * When the job store cannot answer, whether a job is in flight is
     * unknown, so the submission is refused rather than read as "no jobs", and
     * the refusal says the state is unknown rather than reporting a collision.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 30000)
    public void unreadableJobStoreRefusesTheSubmission() throws IOException {
        store.close();

        JsonNode response = submit(body(WORKSTREAM_ID));
        assertFalse(response.toString(), response.hasNonNull("jobId"));
        assertEquals("jobStateUnknown", response.path("refusal").asText());
        assertEquals(0, response.path("blockingJobs").size());
        assertTrue(server.queued.isEmpty());
    }

    /**
     * Registers a workstream with a git identity.
     *
     * @param id        the workstream identifier
     * @param repoUrl   the repository it commits to
     * @param branch    its branch
     * @param dependent a dependent repository checked out on the same branch, or {@code null}
     */
    private void register(String id, String repoUrl, String branch, String dependent) {
        Workstream ws = new Workstream(id, "C_" + id, "#" + id);
        ws.setRepoUrl(repoUrl);
        ws.setDefaultBranch(branch);
        ws.setGitUserName("Test User");
        ws.setGitUserEmail("test@example.com");
        if (dependent != null) ws.setDependentRepos(List.of(dependent));
        notifier.registerWorkstream(ws);
    }

    /**
     * Returns a minimal submission body for a workstream.
     *
     * @param workstreamId the workstream
     * @return the JSON body
     */
    private static String body(String workstreamId) {
        return "{\"prompt\":\"work\",\"workstreamId\":\"" + workstreamId + "\"}";
    }

    /**
     * Posts a submission and parses the response.
     *
     * @param json the request body
     * @return the parsed response
     * @throws IOException if the request fails
     */
    private JsonNode submit(String json) throws IOException {
        HttpURLConnection conn = openPost("/api/submit", json);
        String response = conn.getResponseCode() < 400 ? readBody(conn) : readErrorBody(conn);
        return MAPPER.readTree(response);
    }

    /** A job store whose single-job reads fail on demand while its listings still answer. */
    private static final class UnreadableRecordStore extends JobStatsStore {
        /** Whether {@link #getJobRecord} fails. */
        private volatile boolean failRecords;

        /**
         * Creates the store.
         *
         * @param dbPath the database path
         */
        UnreadableRecordStore(String dbPath) {
            super(dbPath);
        }

        /** Fails while {@link #failRecords} is set, and reads the record otherwise. */
        @Override
        public synchronized JobRecord getJobRecord(String jobId) {
            if (failRecords) throw new JobStateUnavailableException("the record of job " + jobId
                    + " could not be read", null);
            return super.getJobRecord(jobId);
        }
    }

    /** A job store whose running-job listing still names a job after it has ended. */
    private static final class StaleListingStore extends JobStatsStore {
        /** The job the listing names as running whatever its record says, or {@code null}. */
        private volatile String staleJobId;

        /**
         * Creates the store.
         *
         * @param dbPath the database path
         */
        StaleListingStore(String dbPath) {
            super(dbPath);
        }

        /** Lists the running jobs, and the stale job while {@link #staleJobId} is set. */
        @Override
        public synchronized List<ActiveJob> getActiveJobs(String workstreamId) {
            List<ActiveJob> listed = new ArrayList<>(super.getActiveJobs(workstreamId));
            if (staleJobId != null) {
                listed.add(new ActiveJob(staleJobId, workstreamId, Instant.now(), null, "work", null));
            }
            return listed;
        }
    }
}
