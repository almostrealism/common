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
import fi.iki.elonen.NanoHTTPD.Response;
import io.flowtree.github.CiTrigger;
import io.flowtree.github.GitHubProxyHandler;
import io.flowtree.jobs.JobCompletionEvent;
import io.flowtree.slack.SlackNotifier;
import io.flowtree.workstream.Workstream;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Tests the on-demand settled-CI route of {@link SettledCiHandler}
 * ({@code POST /api/workstreams/{id}/settled-ci}): the posted branch's test run
 * is started through the workstream's trigger without a job having ended, and
 * every {@link CiTrigger.Outcome} is reported distinctly so a failed start is
 * never read as a started run.
 */
public class SettledCiHandlerTest extends TestSuiteBase {

    /** The identifier the stub workstream lookup answers to. */
    private static final String WORKSTREAM_ID = "ws-held";
    /** The feature branch whose settled CI is requested. */
    private static final String BRANCH = "feature/held";

    /**
     * A GitHub double whose reads succeed from memory. It records the
     * {@code owner/repo} and ref of every deployment it is asked to create, and
     * can be told the head commit already has its deployment or that GitHub
     * refuses the creation.
     */
    private static final class RecordingGitHub extends GitHubProxyHandler {
        /** {@code owner/repo@ref} of every deployment created. */
        private final List<String> deployed = new ArrayList<>();
        /** Whether the head commit already carries the deployment. */
        private boolean alreadyDeployed;
        /** Whether GitHub refuses to create the deployment. */
        private boolean refuse;

        /** Creates a double over an unreachable API so no real request is made. */
        RecordingGitHub() {
            super(Map.of("almostrealism", "tok"), "http://127.0.0.1:1");
        }

        @Override
        public String resolveGithubToken(String org) {
            return "tok";
        }

        @Override
        public String fetchHeadSha(String ownerRepo, String branch, String token) {
            return "sha-" + branch;
        }

        @Override
        public boolean hasDeployment(String ownerRepo, String sha, String environment, String token) {
            return alreadyDeployed;
        }

        @Override
        public boolean createDeployment(String ownerRepo, String ref, String environment,
                                        String description, String token) {
            if (refuse) return false;
            deployed.add(ownerRepo + "@" + ref);
            return true;
        }
    }

    /** A body reader that answers every request with one fixed body. */
    private static final class FixedBodyReader extends RequestBodyReader {
        /** The body returned for every request. */
        private final String body;

        /** Creates a reader returning {@code body}. */
        FixedBodyReader(String body) {
            this.body = body;
        }

        @Override
        public String read(NanoHTTPD.IHTTPSession session) {
            return body;
        }
    }

    /** A workstream on Common's repository with the given settled-CI trigger spec. */
    private static Workstream workstream(String trigger) {
        Workstream ws = new Workstream(null, "#w-held");
        ws.setDefaultBranch(BRANCH);
        ws.setBaseBranch("master");
        ws.setRepoUrl("https://github.com/almostrealism/common.git");
        ws.setSettledCiTrigger(CiTrigger.parse(trigger));
        return ws;
    }

    /** Builds the handler under test over one workstream and a fixed request body. */
    private static SettledCiHandler handler(Workstream ws, GitHubProxyHandler github, String body) {
        return new SettledCiHandler(id -> WORKSTREAM_ID.equals(id) ? ws : null, github,
                new FixedBodyReader(body));
    }

    /** The request body naming {@link #BRANCH}. */
    private static String branchBody(String branch) {
        return "{\"branch\":\"" + branch + "\"}";
    }

    /** Parses a fixed-length response's body as JSON. */
    private static JsonNode json(Response response) {
        try (InputStream in = response.getData()) {
            return new ObjectMapper().readTree(in);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * A workstream with a deployment trigger has its test deployment created
     * for the posted branch, and the response reports the run as started.
     */
    @Test(timeout = 10000)
    public void startsDeploymentForPostedBranch() {
        RecordingGitHub github = new RecordingGitHub();
        Response response = handler(workstream("deployment:test"), github, branchBody(BRANCH))
                .handleStart(null, WORKSTREAM_ID);

        assertEquals(Response.Status.OK, response.getStatus());
        JsonNode body = json(response);
        assertTrue(body.get("ok").asBoolean());
        assertTrue("a created deployment is a started run", body.get("started").asBoolean());
        assertEquals("STARTED", body.get("outcome").asText());
        assertEquals("exactly one deployment is created", 1, github.deployed.size());
        assertEquals("almostrealism/common@" + BRANCH, github.deployed.get(0));
    }

    /**
     * A head commit that already carries its deployment is reported as
     * started, with the outcome naming why nothing new was created.
     */
    @Test(timeout = 10000)
    public void alreadyStartedHeadReportsStartedWithoutDeploying() {
        RecordingGitHub github = new RecordingGitHub();
        github.alreadyDeployed = true;
        JsonNode body = json(handler(workstream("deployment:test"), github, branchBody(BRANCH))
                .handleStart(null, WORKSTREAM_ID));

        assertTrue(body.get("started").asBoolean());
        assertEquals("ALREADY_STARTED", body.get("outcome").asText());
        assertTrue("no second deployment for the same head", github.deployed.isEmpty());
    }

    /**
     * A workstream with no settled-CI trigger attempts nothing and says so:
     * {@code started:false} with a successful response, because there is no
     * run for the caller to wait for.
     */
    @Test(timeout = 10000)
    public void workstreamWithoutTriggerReportsNotStarted() {
        RecordingGitHub github = new RecordingGitHub();
        Response response = handler(workstream(null), github, branchBody(BRANCH))
                .handleStart(null, WORKSTREAM_ID);

        assertEquals(Response.Status.OK, response.getStatus());
        JsonNode body = json(response);
        assertTrue(body.get("ok").asBoolean());
        assertFalse(body.get("started").asBoolean());
        assertEquals(SettledCiHandler.NOT_ATTEMPTED, body.get("outcome").asText());
        assertTrue(github.deployed.isEmpty());
    }

    /**
     * GitHub refusing the deployment is a failure, never a started run: the
     * response is an error with {@code ok:false} and {@code started:false}.
     */
    @Test(timeout = 10000)
    public void refusedDeploymentIsReportedAsFailure() {
        RecordingGitHub github = new RecordingGitHub();
        github.refuse = true;
        Response response = handler(workstream("deployment:test"), github, branchBody(BRANCH))
                .handleStart(null, WORKSTREAM_ID);

        assertEquals(Response.Status.INTERNAL_ERROR, response.getStatus());
        JsonNode body = json(response);
        assertFalse(body.get("ok").asBoolean());
        assertFalse(body.get("started").asBoolean());
        assertEquals("FAILED", body.get("outcome").asText());
        assertTrue(body.get("error").asText().contains(BRANCH));
    }

    /** An unknown workstream identifier is a 404 and touches nothing. */
    @Test(timeout = 10000)
    public void unknownWorkstreamIsNotFound() {
        RecordingGitHub github = new RecordingGitHub();
        Response response = handler(workstream("deployment:test"), github, branchBody(BRANCH))
                .handleStart(null, "ws-unknown");

        assertEquals(Response.Status.NOT_FOUND, response.getStatus());
        assertFalse(json(response).get("ok").asBoolean());
        assertTrue(github.deployed.isEmpty());
    }

    /** A request that names no branch is rejected before any GitHub call. */
    @Test(timeout = 10000)
    public void missingBranchIsBadRequest() {
        RecordingGitHub github = new RecordingGitHub();
        Response response = handler(workstream("deployment:test"), github, "{}")
                .handleStart(null, WORKSTREAM_ID);

        assertEquals(Response.Status.BAD_REQUEST, response.getStatus());
        assertTrue(github.deployed.isEmpty());
    }

    /**
     * A non-string {@code branch} value is rejected as a 400 before any GitHub
     * call, rather than coercing a neighbouring string into the branch and
     * starting CI for the wrong ref.
     */
    @Test(timeout = 10000)
    public void nonStringBranchIsBadRequest() {
        RecordingGitHub github = new RecordingGitHub();
        Response response = handler(workstream("deployment:test"), github,
                "{\"branch\":123,\"other\":\"feature/x\"}")
                .handleStart(null, WORKSTREAM_ID);

        assertEquals(Response.Status.BAD_REQUEST, response.getStatus());
        assertFalse(json(response).get("ok").asBoolean());
        assertTrue("no CI is started for a malformed branch", github.deployed.isEmpty());
    }

    /** A SUCCESS event that left the branch unchanged, settling the review loop. */
    private static JobCompletionEvent settledEvent() {
        return new JobCompletionEvent("job-1", JobCompletionEvent.Status.SUCCESS, "done")
                .withGitInfo(BRANCH, null, List.of(), List.of(), false);
    }

    /**
     * A job that ends without a reviewable change starts the settled CI of the
     * event's target branch through the workstream's trigger.
     */
    @Test(timeout = 10000)
    public void jobCompletionStartsSettledCiForTargetBranch() {
        RecordingGitHub github = new RecordingGitHub();
        CiTrigger.Outcome outcome = handler(workstream("deployment:test"), github, null)
                .onJobCompleted(WORKSTREAM_ID, settledEvent());

        assertEquals(CiTrigger.Outcome.STARTED, outcome);
        assertEquals("exactly one deployment is created", 1, github.deployed.size());
        assertEquals("almostrealism/common@" + BRANCH, github.deployed.get(0));
    }

    /**
     * A job whose completion does not settle the review loop (here a FAILED
     * status) starts no settled CI and reports nothing attempted.
     */
    @Test(timeout = 10000)
    public void jobCompletionThatDoesNotSettleStartsNothing() {
        RecordingGitHub github = new RecordingGitHub();
        JobCompletionEvent event = new JobCompletionEvent("job-1", JobCompletionEvent.Status.FAILED, "boom")
                .withGitInfo(BRANCH, null, List.of(), List.of(), false);

        assertNull(handler(workstream("deployment:test"), github, null)
                .onJobCompleted(WORKSTREAM_ID, event));
        assertTrue(github.deployed.isEmpty());
    }

    /**
     * A settling completion posted to an unknown workstream attempts nothing,
     * rather than starting CI for a workstream that is not there.
     */
    @Test(timeout = 10000)
    public void jobCompletionForUnknownWorkstreamStartsNothing() {
        RecordingGitHub github = new RecordingGitHub();
        assertNull(handler(workstream("deployment:test"), github, null)
                .onJobCompleted("ws-unknown", settledEvent()));
        assertTrue(github.deployed.isEmpty());
    }

    /**
     * A real {@code POST /api/workstreams/{id}/settled-ci} to a running
     * {@link FlowTreeApiEndpoint} reaches this handler: a registered workstream
     * without a trigger answers 200 with {@code NOT_ATTEMPTED}, which no other
     * route produces, and an unknown workstream answers this handler's 404.
     */
    @Test(timeout = 10000)
    public void endpointRoutesSettledCiRequestsToHandler() throws IOException {
        SlackNotifier notifier = new SlackNotifier(null);
        Workstream ws = workstream(null);
        notifier.registerWorkstream(ws);

        FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);
        try {
            HttpURLConnection known = postSettledCi(endpoint, ws.getWorkstreamId());
            assertEquals(200, known.getResponseCode());
            JsonNode body = new ObjectMapper().readTree(known.getInputStream());
            assertTrue(body.get("ok").asBoolean());
            assertFalse(body.get("started").asBoolean());
            assertEquals(SettledCiHandler.NOT_ATTEMPTED, body.get("outcome").asText());

            HttpURLConnection unknown = postSettledCi(endpoint, "ws-unknown");
            assertEquals(404, unknown.getResponseCode());
            JsonNode error = new ObjectMapper().readTree(unknown.getErrorStream());
            assertTrue(error.get("error").asText().contains("ws-unknown"));
        } finally {
            endpoint.stop();
        }
    }

    /** Posts a request naming {@link #BRANCH} to the settled-CI route of a running endpoint. */
    private static HttpURLConnection postSettledCi(FlowTreeApiEndpoint endpoint, String workstreamId)
            throws IOException {
        HttpURLConnection conn = (HttpURLConnection) URI.create("http://localhost:"
                + endpoint.getListeningPort() + "/api/workstreams/" + workstreamId + "/settled-ci")
                .toURL().openConnection();
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setDoOutput(true);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(branchBody(BRANCH).getBytes(StandardCharsets.UTF_8));
        }
        return conn;
    }
}
