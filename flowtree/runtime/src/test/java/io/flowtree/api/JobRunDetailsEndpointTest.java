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
import fi.iki.elonen.NanoHTTPD;
import io.flowtree.controller.JobStatsStore;
import io.flowtree.jobs.CodingAgentJobEvent;
import io.flowtree.jobs.JobCompletionEvent;
import io.flowtree.slack.SlackNotifier;
import io.flowtree.workstream.Workstream;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.InputStream;
import java.net.URL;
import java.nio.file.Files;
import java.time.Instant;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

/**
 * Verifies that {@code GET /api/jobs/{id}} reports what a job was asked and
 * what it produced ({@code prompt}, {@code stagedFiles}, {@code numTurns}),
 * taking them from the controller's in-memory event when the stats store's
 * record does not keep them, and omitting them when neither has them.
 */
public class JobRunDetailsEndpointTest extends TestSuiteBase {

    /** JSON parser for response bodies. */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** The endpoint under test. */
    private FlowTreeApiEndpoint endpoint;
    /** The notifier holding the in-memory job history. */
    private SlackNotifier notifier;
    /** The stats store, shared by the endpoint and the notifier as in production. */
    private JobStatsStore store;
    /** Listening port of the endpoint. */
    private int port;

    /** Starts an endpoint whose notifier and endpoint share one stats store. */
    @Before
    public void setUp() throws Exception {
        File dir = Files.createTempDirectory("job-run-details").toFile();
        store = new JobStatsStore(new File(dir, "stats").getAbsolutePath());
        store.initialize();
        notifier = new SlackNotifier(null);
        notifier.setStatsStore(store);
        notifier.registerWorkstream(new Workstream("ws-1", null, "w-ws-1"));
        endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.setStatsStore(store);
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);
        port = endpoint.getListeningPort();
    }

    /** Stops the endpoint and closes the store. */
    @After
    public void tearDown() {
        if (endpoint != null) endpoint.stop();
        if (store != null) store.close();
    }

    /** A finished job reports its prompt, staged files and turn count. */
    @Test(timeout = 30000)
    public void finishedJobReportsPromptStagedFilesAndTurns() throws Exception {
        CodingAgentJobEvent event = new CodingAgentJobEvent("job-1", JobCompletionEvent.Status.SUCCESS, "work");
        event.withClaudeCodeInfo("Fix the parser", "session", 0);
        event.withTimingInfo(1000, 900, 1.5, 17);
        event.withGitInfo("feature/x", null, List.of("src/Parser.java", "src/ParserTest.java"),
                List.of(), true);
        store.recordJobCompleted("ws-1", event);
        notifier.onJobCompleted("ws-1", event);

        JsonNode job = get("/api/jobs/job-1");
        assertEquals("Fix the parser", job.get("prompt").asText());
        assertEquals(17, job.get("numTurns").asInt());
        assertEquals(2, job.get("stagedFiles").size());
        assertEquals("src/Parser.java", job.get("stagedFiles").get(0).asText());
    }

    /** A job with no prompt, staged files or turns on record omits the fields. */
    @Test(timeout = 30000)
    public void absentDetailsAreOmitted() throws Exception {
        store.recordJobSubmitted("job-2", "ws-1", "queued", "someone", null, Instant.now(), null, null);

        JsonNode job = get("/api/jobs/job-2");
        assertFalse(job.has("prompt"));
        assertFalse(job.has("stagedFiles"));
        assertFalse(job.has("numTurns"));
    }

    /** Reads one job record from the endpoint. */
    private JsonNode get(String path) throws Exception {
        try (InputStream in = new URL("http://localhost:" + port + path).openStream()) {
            return MAPPER.readTree(in);
        }
    }
}
