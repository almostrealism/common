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
import io.flowtree.jobs.PostCompletionCommandValidator;
import io.flowtree.workstream.Workstream;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;

import static org.junit.Assert.assertEquals;
/**
 * Records the exact {@code 400} response each request handler of
 * {@link FlowTreeApiEndpoint} returns for a rejected request: the status, the
 * content type, and the {@code {"ok":false,"error":...}} body, byte for byte.
 *
 * <p>Every request goes through the live endpoint, so the test pins what a client
 * receives on the wire independently of how a handler is given the collaborator
 * that builds the response.</p>
 */
public class ApiErrorResponseTest extends FlowTreeApiSubmitTestBase {

    /** Archiving a workstream that was never registered is rejected. */
    @Test(timeout = 10000)
    public void lifecycleUnknownWorkstream() throws IOException {
        assertRejected(openPost("/api/workstreams/ws-missing/archive", "{}"),
                "Unknown workstream: ws-missing");
    }

    /** Reading the mailbox of a workstream that was never registered is rejected. */
    @Test(timeout = 10000)
    public void mailboxUnknownWorkstream() throws IOException {
        assertRejected(openGet("/api/workstreams/ws-missing/mailbox"),
                "Unknown workstream: ws-missing");
    }

    /** Reporting a block with a category outside the known set is rejected. */
    @Test(timeout = 10000)
    public void blockedUnknownCategory() throws IOException {
        assertRejected(openPost("/api/workstreams/ws-1/jobs/job-1/blocked", "{\"category\":\"nope\"}"),
                "Unknown block category: nope; expected one of " + BlockReport.CATEGORIES);
    }

    /** A claimable-task query that names no release is rejected. */
    @Test(timeout = 10000)
    public void trackerClaimableWithoutRelease() throws IOException {
        endpoint.setTrackerService("http://127.0.0.1:1", null);
        assertRejected(openGet("/api/tracker/claimable?project=Framework"),
                "project and release are required");
    }

    /** A claim whose body is not JSON is rejected. */
    @Test(timeout = 10000)
    public void trackerClaimWithInvalidBody() throws IOException {
        endpoint.setTrackerService("http://127.0.0.1:1", null);
        assertRejected(openPost("/api/tracker/claim", "not json"),
                "request body is not valid JSON");
    }

    /** A throughput window naming both a preset and explicit bounds is rejected. */
    @Test(timeout = 30000)
    public void throughputPresetAndBounds() throws Exception {
        File dir = Files.createTempDirectory("api-error-throughput").toFile();
        dir.deleteOnExit();
        JobStatsStore store = new JobStatsStore(new File(dir, "stats").getAbsolutePath());
        store.initialize();
        endpoint.setStatsStore(store);

        assertRejected(openGet("/api/throughput/window?preset=3h&from=2026-01-01T00:00:00Z"),
                "Supply either 'preset' or 'from'/'to', not both");
    }

    /** An unknown path under {@code /api/runners} is rejected. */
    @Test(timeout = 10000)
    public void runnerUnknownEndpoint() throws IOException {
        assertRejected(openGet("/api/runners/bogus"), "unknown runner endpoint: /api/runners/bogus");
    }

    /** A submission whose post-completion command runs a module's whole suite is rejected. */
    @Test(timeout = 15000)
    public void submitBroadTestCommand() throws IOException {
        endpoint.setServer(new QueueCapturingServer());
        Workstream ws = new Workstream("ws-broad", "C_ws-broad", "#ws-broad");
        ws.setDefaultBranch("feature/ws-broad");
        ws.setGitUserName("Test User");
        ws.setGitUserEmail("test@example.com");
        notifier.registerWorkstream(ws);

        String command = "mvn test -pl engine/utils";
        assertRejected(openPost("/api/submit", "{\"prompt\":\"Fix the bug.\",\"workstreamId\":\"ws-broad\","
                        + "\"postCompletionCommand\":\"" + command + "\"}"),
                new PostCompletionCommandValidator(command).validate().formatRejection());
    }

    /**
     * Asserts that a response is the endpoint's {@code 400} rejection carrying {@code message}.
     *
     * @param conn    the connection whose response to read
     * @param message the error message the response must carry
     * @throws IOException if the response cannot be read
     */
    private void assertRejected(HttpURLConnection conn, String message) throws IOException {
        assertEquals(400, conn.getResponseCode());
        assertEquals("application/json", conn.getContentType());
        assertEquals("{\"ok\":false,\"error\":\"" + JsonFieldExtractor.escapeJson(message) + "\"}",
                readErrorBody(conn));
    }

    /**
     * Opens a GET connection to the local endpoint.
     *
     * @param path the request path and query
     * @return the connection
     * @throws IOException if the connection cannot be opened
     */
    private HttpURLConnection openGet(String path) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(
                "http://localhost:" + port + path).openConnection();
        conn.setRequestMethod("GET");
        return conn;
    }
}
