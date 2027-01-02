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

import fi.iki.elonen.NanoHTTPD.Response;
import io.flowtree.controller.ActiveJob;
import io.flowtree.controller.JobStatsStore;
import io.flowtree.controller.PendingJob;
import io.flowtree.jobs.JobCompletionEvent;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

/**
 * Verifies the controller-side job-state routes on {@link StatsQueryHandler}:
 * the dedicated heartbeat route
 * ({@link StatsQueryHandler#handleHeartbeat(String, String)}) that records the
 * heartbeat, node identity, and phase the harness posts; the pending-job
 * listing; and the configurable silence/lost thresholds that drive the derived
 * {@code UNRESPONSIVE}/{@code LOST} labels in the rendered JSON.
 */
public class StatsQueryHandlerHeartbeatTest extends TestSuiteBase {

    /** Creates and initialises a store backed by a fresh temp HSQLDB. */
    private JobStatsStore newStore() throws Exception {
        File dir = Files.createTempDirectory("heartbeat-handler").toFile();
        dir.deleteOnExit();
        JobStatsStore store = new JobStatsStore(new File(dir, "stats").getAbsolutePath());
        store.initialize();
        return store;
    }

    /** A posted heartbeat records the node, refreshes liveness, and records the phase. */
    @Test(timeout = 30000)
    public void heartbeatRecordsNodeAndPhase() throws Exception {
        JobStatsStore store = newStore();
        try {
            Instant startedAt = Instant.now().minusSeconds(120);
            store.recordJobStarted("job-1", "ws-1", "job", startedAt);

            StatsQueryHandler handler = new StatsQueryHandler(store);
            handler.handleHeartbeat("job-1",
                    "{\"node\":\"halo (10.0.0.2)\",\"pid\":4242,\"phase\":\"review\"}");

            List<ActiveJob> active = store.getActiveJobs("ws-1");
            Assert.assertEquals(1, active.size());
            ActiveJob job = active.get(0);
            Assert.assertEquals("the heartbeat records the worker node", "halo (10.0.0.2)", job.node());
            assertNotNull("the heartbeat refreshes liveness", job.heartbeatAt());
            Assert.assertEquals("the heartbeat records the phase", "review", store.getJobPhase("job-1"));
        } finally {
            store.close();
        }
    }

    /** A heartbeat with no store configured answers without throwing. */
    @Test(timeout = 30000)
    public void heartbeatWithoutStoreIsNoOp() {
        StatsQueryHandler handler = new StatsQueryHandler(null);
        Assert.assertNotNull("the handler still answers with no store",
                handler.handleHeartbeat("job-1", "{\"node\":\"n\"}"));
    }

    /** The pending-job listing labels a job LOST once it waits past the configured lost threshold. */
    @Test(timeout = 30000)
    public void pendingListingLabelsLostPastConfiguredThreshold() throws Exception {
        JobStatsStore store = newStore();
        try {
            store.recordJobSubmitted("job-1", "ws-1", "job", "submitter", null,
                    Instant.now().minusSeconds(300), null, null);

            StatsQueryHandler handler = new StatsQueryHandler(store);
            handler.setLostThreshold(Duration.ofSeconds(60));

            String body = body(handler.handlePendingJobs("ws-1"));
            Assert.assertTrue("the pending job is listed", body.contains("\"jobId\":\"job-1\""));
            Assert.assertTrue("a job older than the lost threshold is labelled LOST",
                    body.contains("\"state\":\"LOST\""));
        } finally {
            store.close();
        }
    }

    /**
     * With no threshold configured the listing defaults to
     * {@link PendingJob#DEFAULT_LOST_THRESHOLD} (three hours), the same default
     * the scanner uses, so the two never drift: a job that has waited just under
     * three hours is still {@code SUBMITTED}, one that has waited just past it is
     * {@code LOST}.
     */
    @Test(timeout = 30000)
    public void pendingListingDefaultsToThreeHourLostThreshold() throws Exception {
        JobStatsStore store = newStore();
        try {
            Assert.assertEquals("the handler shares the scanner's default lost threshold",
                    Duration.ofHours(3), PendingJob.DEFAULT_LOST_THRESHOLD);

            store.recordJobSubmitted("job-waiting", "ws-1", "job", "submitter", null,
                    Instant.now().minus(Duration.ofMinutes(179)), null, null);
            store.recordJobSubmitted("job-dropped", "ws-2", "job", "submitter", null,
                    Instant.now().minus(Duration.ofMinutes(181)), null, null);

            StatsQueryHandler handler = new StatsQueryHandler(store);

            String waiting = body(handler.handlePendingJobs("ws-1"));
            Assert.assertTrue("a job under three hours old is SUBMITTED by default",
                    waiting.contains("\"state\":\"SUBMITTED\""));
            Assert.assertFalse("a job under three hours old is not yet LOST",
                    waiting.contains("\"state\":\"LOST\""));

            String dropped = body(handler.handlePendingJobs("ws-2"));
            Assert.assertTrue("a job past three hours is LOST under the default threshold",
                    dropped.contains("\"state\":\"LOST\""));
        } finally {
            store.close();
        }
    }

    /** A null/non-positive threshold restores the generous defaults, so a fresh job is not flagged. */
    @Test(timeout = 30000)
    public void nonPositiveThresholdRestoresDefaults() throws Exception {
        JobStatsStore store = newStore();
        try {
            store.recordJobStarted("job-1", "ws-1", "job", "node-a",
                    Instant.now().minusSeconds(30));

            StatsQueryHandler handler = new StatsQueryHandler(store);
            handler.setSilentThreshold(Duration.ofSeconds(-1));

            String body = body(handler.handleActiveJobs("ws-1"));
            Assert.assertTrue("a recently-active job is RUNNING under the default threshold",
                    body.contains("\"state\":\"RUNNING\""));
        } finally {
            store.close();
        }
    }

    /**
     * The in-flight count is computed from the non-terminal active/pending
     * views across every workstream: a {@code STARTED} row and a
     * {@code SUBMITTED}-but-assigned row both count, while a terminal row does
     * not. This is the regression guard — a future non-terminal status omitted
     * from those views would fail to be counted here.
     */
    @Test(timeout = 30000)
    public void inFlightCountsStartedAndSubmittedButNotTerminal() throws Exception {
        JobStatsStore store = newStore();
        try {
            // A STARTED job in one workstream.
            store.recordJobStarted("job-active", "ws-1", "job", "node-a",
                    Instant.now().minusSeconds(30));
            // A SUBMITTED-but-not-started job in a different workstream.
            store.recordJobSubmitted("job-pending", "ws-2", "job", "submitter", null,
                    Instant.now().minusSeconds(10), null, null);
            // A terminal job that must NOT count.
            store.recordJobStarted("job-done", "ws-1", "job", "node-b",
                    Instant.now().minusSeconds(600));
            store.recordJobCompleted("ws-1",
                    JobCompletionEvent.success("job-done", "job"));

            StatsQueryHandler handler = new StatsQueryHandler(store);
            String body = body(handler.handleInFlight());

            Assert.assertEquals("one STARTED job counts as active, across all workstreams",
                    "{\"active\":1,\"pending\":1,\"total\":2}", body);
        } finally {
            store.close();
        }
    }

    /** With no store configured the in-flight probe reads as zero rather than failing. */
    @Test(timeout = 30000)
    public void inFlightWithoutStoreIsZero() throws Exception {
        StatsQueryHandler handler = new StatsQueryHandler(null);
        Assert.assertEquals("{\"active\":0,\"pending\":0,\"total\":0}",
                body(handler.handleInFlight()));
    }

    /** Reads a NanoHTTPD response body as a UTF-8 string. */
    private static String body(Response response) throws Exception {
        return new String(response.getData().readAllBytes(), StandardCharsets.UTF_8);
    }
}
