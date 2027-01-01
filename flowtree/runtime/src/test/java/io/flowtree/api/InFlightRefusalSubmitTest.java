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

import io.flowtree.JsonFieldExtractor;
import io.flowtree.controller.JobStatsStore;
import io.flowtree.workstream.Workstream;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * HTTP-level tests for the {@code refuseIfInFlight} submission field (see
 * {@link InFlightSubmissionGuard}): a standing workstream whose job must never
 * run twice at once, such as the goal-decomposition round, gets exactly one job
 * however many submissions arrive together, and a retried submission does not
 * create a second job.
 */
public class InFlightRefusalSubmitTest extends FlowTreeApiSubmitTestBase {

    /** Workstream every submission in this class targets. */
    private static final String WORKSTREAM_ID = "ws-in-flight-refusal";

    /** How many refusing submissions the race test releases at once. */
    private static final int RACERS = 8;

    /** The stats store the endpoint reads in-flight jobs from. */
    private JobStatsStore statsStore;

    /** The server double that captures every dispatched job. */
    private QueueCapturingServer server;

    /** Wires the stats store and a dispatching server, and registers the workstream. */
    @Before
    public void wire() throws IOException {
        File dir = Files.createTempDirectory("in-flight-refusal").toFile();
        statsStore = new JobStatsStore(new File(dir, "stats").getAbsolutePath());
        statsStore.initialize();
        endpoint.setStatsStore(statsStore);
        notifier.setStatsStore(statsStore);
        server = new QueueCapturingServer();
        endpoint.setServer(server);

        Workstream ws = new Workstream(WORKSTREAM_ID, "C_refusal", "#refusal");
        ws.setDefaultBranch("orchestration/goal-decomposition");
        ws.setGitUserName("Test User");
        ws.setGitUserEmail("test@example.com");
        notifier.registerWorkstream(ws);
    }

    /**
     * Several refusing submissions released together, the way two merges a few
     * seconds apart each trigger a decomposition run, produce exactly one job:
     * one is accepted and every other is skipped naming it.
     */
    @Test(timeout = 60000)
    public void submissionsArrivingTogetherStartExactlyOneJob() throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(RACERS);
        try {
            List<Future<String>> results = new ArrayList<>();
            for (int i = 0; i < RACERS; i++) {
                Callable<String> racer = () -> {
                    start.await();
                    return post(true);
                };
                results.add(pool.submit(racer));
            }
            start.countDown();

            List<String> accepted = new ArrayList<>();
            List<String> skipped = new ArrayList<>();
            for (Future<String> result : results) {
                String body = result.get(30, TimeUnit.SECONDS);
                String jobId = JsonFieldExtractor.extractString(body, "jobId");
                if (jobId != null) {
                    accepted.add(jobId);
                } else {
                    assertTrue("every other submission is skipped: " + body,
                            JsonFieldExtractor.extractBoolean(body, "skipped"));
                    skipped.add(JsonFieldExtractor.extractString(body, "inFlightJobId"));
                }
            }

            assertEquals("exactly one submission becomes a job", 1, accepted.size());
            assertEquals("every other submission is skipped", RACERS - 1, skipped.size());
            for (String inFlight : skipped) {
                Assert.assertEquals("a skip names the job in flight", accepted.get(0), inFlight);
            }
            assertEquals("exactly one job is dispatched", 1, server.queued.size());
            assertEquals("exactly one job is pending", 1, statsStore.getPendingJobs(WORKSTREAM_ID).size());
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * A retried submission (the same request sent again, as a re-run of a
     * workflow step would) is skipped while the first job is pending, and still
     * skipped once that job is running.
     */
    @Test(timeout = 30000)
    public void aRetriedSubmissionDoesNotCreateASecondJob() throws IOException {
        String first = JsonFieldExtractor.extractString(post(true), "jobId");
        assertNotNull("the first submission becomes a job", first);

        String retry = post(true);
        assertTrue("a retry while the job is pending is skipped: " + retry,
                JsonFieldExtractor.extractBoolean(retry, "skipped"));
        assertEquals(first, JsonFieldExtractor.extractString(retry, "inFlightJobId"));

        statsStore.recordJobStarted(first, WORKSTREAM_ID, "decompose", "node-a", Instant.now());
        String whileRunning = post(true);
        assertTrue("a retry while the job is running is skipped: " + whileRunning,
                JsonFieldExtractor.extractBoolean(whileRunning, "skipped"));
        assertEquals(1, server.queued.size());
    }

    /** Once the job in flight has finished, the next refusing submission is accepted. */
    @Test(timeout = 30000)
    public void aSubmissionAfterTheJobFinishesIsAccepted() throws IOException {
        String first = JsonFieldExtractor.extractString(post(true), "jobId");
        statsStore.recordJobStarted(first, WORKSTREAM_ID, "decompose", "node-a", Instant.now());
        statsStore.recordJobCompleted(first, WORKSTREAM_ID, "SUCCESS", Instant.now(), "decompose",
                0, 0, 0.0, 0, null, 0, "success", false, 0, null, null, null, null);

        String next = post(true);
        assertFalse("a finished job no longer blocks: " + next, JsonFieldExtractor.extractBoolean(next, "skipped"));
        assertEquals(2, server.queued.size());
    }

    /**
     * A submission that does not ask for the refusal is left to the branch gate:
     * it runs beside the job in flight when it chooses to, and is otherwise
     * refused as a collision rather than by this guard.
     */
    @Test(timeout = 30000)
    public void aSubmissionWithoutTheFieldIsLeftToTheBranchGate() throws IOException {
        assertNotNull(JsonFieldExtractor.extractString(post(true), "jobId"));

        String collision = post(body(false));
        assertTrue(collision, JsonFieldExtractor.extractBoolean(collision, "skipped"));
        assertEquals(BranchSubmissionGate.COLLISION, JsonFieldExtractor.extractString(collision, "refusal"));
        assertNull("the refusal is not this guard's: " + collision,
                JsonFieldExtractor.extractString(collision, "inFlightJobId"));

        String beside = post(concurrent(false));
        assertFalse(beside, JsonFieldExtractor.extractBoolean(beside, "skipped"));
        assertEquals(2, server.queued.size());
    }

    /**
     * Choosing to run beside in-flight work on the branch does not lift the
     * in-flight refusal, which has no bypass once asked for.
     */
    @Test(timeout = 30000)
    public void concurrentOnBranchDoesNotLiftTheRefusal() throws IOException {
        String first = JsonFieldExtractor.extractString(post(true), "jobId");
        String second = post(concurrent(true));
        assertTrue(second, JsonFieldExtractor.extractBoolean(second, "skipped"));
        assertEquals(first, JsonFieldExtractor.extractString(second, "inFlightJobId"));
        assertEquals(1, server.queued.size());
    }

    /**
     * A stats store that cannot list its jobs is not "no jobs": the refusing
     * submission is rejected as unavailable and nothing is dispatched.
     */
    @Test(timeout = 30000)
    public void anUnreadableStatsStoreRejectsARefusingSubmission() throws IOException {
        statsStore.close();
        HttpURLConnection conn = openPost("/api/submit", body(true));
        assertEquals(503, conn.getResponseCode());
        assertEquals(0, server.queued.size());
    }

    /**
     * With no stats store the controller cannot see what is in flight, so a
     * refusing submission fails closed instead of being accepted unchecked.
     */
    @Test(timeout = 30000)
    public void withoutAStatsStoreARefusingSubmissionIsRejected() throws IOException {
        endpoint.setStatsStore(null);
        HttpURLConnection conn = openPost("/api/submit", body(true));
        assertEquals(400, conn.getResponseCode());
        assertTrue(readErrorBody(conn).contains(InFlightSubmissionGuard.REFUSE_IF_IN_FLIGHT));
        assertEquals(0, server.queued.size());
    }

    /**
     * Posts a submission for the workstream and returns the response body.
     *
     * @param refuseIfInFlight whether the body asks for the in-flight refusal
     * @return the response body
     * @throws IOException if the request fails
     */
    private String post(boolean refuseIfInFlight) throws IOException {
        return post(body(refuseIfInFlight));
    }

    /**
     * Posts a submission body and returns the response body.
     *
     * @param body the JSON body
     * @return the response body
     * @throws IOException if the request fails
     */
    private String post(String body) throws IOException {
        HttpURLConnection conn = openPost("/api/submit", body);
        assertEquals(200, conn.getResponseCode());
        try (InputStream in = conn.getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /**
     * Builds a submission body that chooses to run beside work in flight on the branch.
     *
     * @param refuseIfInFlight whether the body also asks for the in-flight refusal
     * @return the JSON body
     */
    private static String concurrent(boolean refuseIfInFlight) {
        return "{\"" + BranchQueue.CONCURRENT_ON_BRANCH + "\":true," + body(refuseIfInFlight).substring(1);
    }

    /**
     * Builds a submission body for the workstream.
     *
     * @param refuseIfInFlight whether the body asks for the in-flight refusal
     * @return the JSON body
     */
    private static String body(boolean refuseIfInFlight) {
        return "{\"prompt\":\"Reconcile release tasks.\",\"workstreamId\":\"" + WORKSTREAM_ID + "\","
                + "\"targetBranch\":\"orchestration/goal-decomposition\","
                + "\"description\":\"Reconcile release tasks with the release plan\""
                + (refuseIfInFlight ? ",\"refuseIfInFlight\":true" : "") + "}";
    }
}
