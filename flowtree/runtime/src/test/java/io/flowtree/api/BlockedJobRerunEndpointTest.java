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
import io.flowtree.jobs.BlockReport;
import io.flowtree.jobs.CodingAgentJobEvent;
import io.flowtree.jobs.CodingAgentJobFactory;
import io.flowtree.jobs.JobCompletionEvent;
import io.flowtree.workstream.Workstream;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;

/**
 * End-to-end tests, over HTTP, of continuing a blocked job on other Node
 * labels: a job submitted through {@code POST /api/submit} reports itself
 * blocked through {@code POST .../jobs/{jobId}/blocked} with
 * {@code rerunRequiredLabels}, and when its terminal {@code BLOCKED} event
 * reaches {@link FlowTreeApiEndpoint#completeJob} the controller dispatches a
 * new job on exactly those labels with the original's settings, while a re-run
 * cannot ask for another.
 */
public class BlockedJobRerunEndpointTest extends FlowTreeApiSubmitTestBase {

    /** Workstream every test submits to. */
    private static final String WORKSTREAM_ID = "ws-blocked-rerun";

    /** The prompt of the job that blocks. */
    private static final String PROMPT = "Profile the Metal kernels.";

    /** Server that captures the factories the endpoint dispatches. */
    private QueueCapturingServer server;
    /** Stats store backing the endpoint's job lifecycle records. */
    private JobStatsStore stats;

    /**
     * Wires a capturing server, a stats store and a data directory holding the
     * recovery database, and registers the workstream.
     *
     * @throws IOException if the temporary data directory cannot be created
     */
    @Before
    public void attachServer() throws IOException {
        File dataDir = Files.createTempDirectory("blocked-rerun").toFile();
        dataDir.deleteOnExit();
        stats = new JobStatsStore(new File(dataDir, "stats").getAbsolutePath());
        stats.initialize();
        server = new QueueCapturingServer();
        endpoint.setServer(server);
        endpoint.setStatsStore(stats);
        endpoint.setDataDirectory(dataDir);
        Workstream ws = new Workstream(WORKSTREAM_ID, "C_rerun", "#rerun");
        ws.setDefaultBranch("project/blocked-rerun");
        ws.setGitUserName("Test User");
        ws.setGitUserEmail("test@example.com");
        notifier.registerWorkstream(ws);
    }

    /** Closes the stats store. */
    @After
    public void closeStats() {
        stats.close();
    }

    /**
     * A job that reports it lacks a resource and names {@code platform:macos}
     * is dispatched again, after it ends blocked, as a new job that runs only on
     * a macOS Node and keeps the original's prompt and test lock, while the
     * operator's grant to lift sensitive-file protection is not carried over.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 30000)
    public void blockedJobContinuesOnTheLabelsItNamed() throws IOException {
        String jobId = submitLinuxJob();
        CodingAgentJobFactory original = (CodingAgentJobFactory) server.queued.get(0);
        Assert.assertFalse("the original carries the operator's grant",
                original.isSensitiveFileProtectionEnabled());

        String reply = reportBlocked(jobId, Map.of("platform", "macos"), 200);
        Assert.assertTrue(reply, reply.contains("\"rerunRequested\":true"));
        Assert.assertEquals("nothing is dispatched while the job runs", 1, server.queued.size());

        endpoint.completeJob(WORKSTREAM_ID, blocked(jobId));

        Assert.assertEquals("the blocked job is dispatched again", 2, server.queued.size());
        CodingAgentJobFactory rerun = (CodingAgentJobFactory) server.queued.get(1);
        Assert.assertNotEquals("the re-run is a new job", jobId, rerun.getTaskId());
        Assert.assertEquals("the re-run runs only on a macOS Node",
                Map.of("platform", "macos"), rerun.getRequiredLabels());
        Assert.assertEquals(List.of(PROMPT), rerun.getPrompts());
        Assert.assertTrue("the per-job test lock is kept", rerun.isProtectTestFiles());
        Assert.assertTrue("the operator's grant is not carried to the re-run",
                rerun.isSensitiveFileProtectionEnabled());
        Assert.assertEquals("the re-run is recorded as submitted", JobCompletionEvent.Status.SUBMITTED,
                stats.getJob(rerun.getTaskId()).getStatus());
    }

    /**
     * The re-run's own report cannot ask for another re-run: it is refused with
     * a 400 naming the job it continues, and nothing more is dispatched when the
     * re-run ends blocked too.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 30000)
    public void reRunCannotAskForAnotherReRun() throws IOException {
        String jobId = submitLinuxJob();
        reportBlocked(jobId, Map.of("platform", "macos"), 200);
        endpoint.completeJob(WORKSTREAM_ID, blocked(jobId));
        String rerunId = server.queued.get(1).getTaskId();

        String refusal = reportBlocked(rerunId, Map.of("platform", "linux"), 400);
        endpoint.completeJob(WORKSTREAM_ID, blocked(rerunId));

        Assert.assertTrue(refusal, refusal.contains(jobId));
        Assert.assertEquals("a re-run is never re-run again", 2, server.queued.size());
    }

    /**
     * A job that ends blocked without having asked to continue elsewhere is not
     * dispatched again.
     *
     * @throws IOException if a request fails
     */
    @Test(timeout = 30000)
    public void blockedJobWithoutARequestIsNotReRun() throws IOException {
        String jobId = submitLinuxJob();

        endpoint.completeJob(WORKSTREAM_ID, blocked(jobId));

        Assert.assertEquals(1, server.queued.size());
    }

    /**
     * Submits a Linux-only job carrying a test lock and an operator grant, and
     * returns the dispatched job's id.
     *
     * @return the id of the job the endpoint dispatched
     * @throws IOException if the request fails
     */
    private String submitLinuxJob() throws IOException {
        HttpURLConnection conn = openPost("/api/submit", "{\"prompt\":\"" + PROMPT + "\","
                + "\"workstreamId\":\"" + WORKSTREAM_ID + "\",\"requiredLabels\":{\"platform\":\"linux\"},"
                + "\"protectTestFiles\":true,\"sensitiveFileProtectionEnabled\":false}");
        Assert.assertEquals(200, conn.getResponseCode());
        Assert.assertEquals("the submission is dispatched once", 1, server.queued.size());
        return server.queued.get(0).getTaskId();
    }

    /**
     * Reports a job blocked for want of a resource, asking to continue on
     * {@code labels}, and returns the response body.
     *
     * @param jobId          the job reporting the block
     * @param labels         the labels the work should continue on
     * @param expectedStatus the HTTP status the endpoint must answer with
     * @return the response body
     * @throws IOException if the request fails
     */
    private String reportBlocked(String jobId, Map<String, String> labels, int expectedStatus)
            throws IOException {
        HttpURLConnection conn = openPost("/api/workstreams/" + WORKSTREAM_ID + "/jobs/" + jobId + "/blocked",
                "{\"category\":\"missing_resource\",\"detail\":\"no Metal device on this host\","
                        + "\"rerunRequiredLabels\":" + JsonFieldExtractor.toJsonObject(labels) + "}");
        Assert.assertEquals(expectedStatus, conn.getResponseCode());
        return expectedStatus == 200
                ? new String(conn.getInputStream().readAllBytes(), StandardCharsets.UTF_8)
                : readErrorBody(conn);
    }

    /**
     * Returns the terminal event of a job that ended blocked for want of a resource.
     *
     * @param jobId the job that ended
     * @return the blocked event
     */
    private static JobCompletionEvent blocked(String jobId) {
        return CodingAgentJobEvent.blocked(jobId, PROMPT,
                new BlockReport(BlockReport.MISSING_RESOURCE, "no Metal device on this host", true));
    }
}
