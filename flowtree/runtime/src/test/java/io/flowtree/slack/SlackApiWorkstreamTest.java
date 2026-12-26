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

package io.flowtree.slack;

import com.sun.net.httpserver.HttpServer;
import fi.iki.elonen.NanoHTTPD;
import io.flowtree.github.GitHubProxyHandler;
import io.flowtree.workstream.Workstream;
import io.flowtree.workstream.WorkstreamConfig;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;

import io.flowtree.api.FlowTreeApiEndpoint;

import static org.junit.Assert.*;

/**
 * Tests for the FlowTree HTTP API: workstream registration, update,
 * channel-name auto-generation, collision handling, and submit routing.
 *
 * <p>These tests exercise {@link FlowTreeApiEndpoint} directly via real HTTP
 * connections to a locally bound NanoHTTPD server and do not require a live
 * Slack connection or connected agents.</p>
 */
public class SlackApiWorkstreamTest extends TestSuiteBase {

    /**
     * POST /api/workstreams registers a new workstream and returns its ID.
     * Uses a null bot token so no real Slack channel is created.
     */
    @Test(timeout = 10000)
    public void testApiRegisterWorkstream() throws Exception {
        SlackNotifier notifier = new SlackNotifier(null);
        SlackListener listener = new SlackListener(notifier);

        FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.setListener(listener);
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);

        try {
            int port = endpoint.getListeningPort();
            String body = "{\"defaultBranch\":\"project/plan-20260223-test\","
                + "\"baseBranch\":\"master\","
                + "\"planningDocument\":\"docs/plans/PLAN-20260223-test.md\","
                + "\"channelName\":\"w-project-plan-20260223-test\"}";

            HttpURLConnection conn = (HttpURLConnection) new URL(
                    "http://localhost:" + port + "/api/workstreams").openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");

            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }

            assertEquals(200, conn.getResponseCode());

            String response = new String(conn.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(response.contains("\"ok\":true"));
            assertTrue(response.contains("\"workstreamId\""));
            assertTrue(response.contains("\"channelName\":\"w-project-plan-20260223-test\""));

            Workstream registered = notifier.findWorkstreamByBranch("project/plan-20260223-test");
            assertNotNull("Workstream should be findable by branch", registered);
            assertEquals("master", registered.getBaseBranch());
            assertEquals("docs/plans/PLAN-20260223-test.md", registered.getPlanningDocument());
            assertTrue(registered.isPushToOrigin());
        } finally {
            endpoint.stop();
        }
    }

    /**
     * POST /api/workstreams persists planInstructions alongside
     * planningDocument, as a record of the intent that seeded the work.
     */
    @Test(timeout = 10000)
    public void testApiRegisterWorkstreamWithPlanInstructions() throws Exception {
        SlackNotifier notifier = new SlackNotifier(null);
        SlackListener listener = new SlackListener(notifier);

        FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.setListener(listener);
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);

        try {
            int port = endpoint.getListeningPort();
            String body = "{\"defaultBranch\":\"project/plan-20260918-instructions-test\","
                + "\"baseBranch\":\"master\","
                + "\"planInstructions\":\"Investigate and fix the flaky retry loop.\","
                + "\"channelName\":\"w-project-plan-20260918-instructions-test\"}";

            HttpURLConnection conn = (HttpURLConnection) new URL(
                    "http://localhost:" + port + "/api/workstreams").openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");

            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }

            assertEquals(200, conn.getResponseCode());

            Workstream registered = notifier.findWorkstreamByBranch("project/plan-20260918-instructions-test");
            assertNotNull("Workstream should be findable by branch", registered);
            assertEquals("Investigate and fix the flaky retry loop.", registered.getPlanInstructions());
        } finally {
            endpoint.stop();
        }
    }

    /** POST /api/workstreams requires defaultBranch and returns 400 when absent. */
    @Test(timeout = 10000)
    public void testApiRegisterWorkstreamMissingBranch() throws Exception {
        SlackNotifier notifier = new SlackNotifier(null);

        FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);

        try {
            int port = endpoint.getListeningPort();
            String body = "{\"baseBranch\":\"master\"}";

            HttpURLConnection conn = (HttpURLConnection) new URL(
                    "http://localhost:" + port + "/api/workstreams").openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");

            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }

            assertEquals(400, conn.getResponseCode());

            String error = new String(conn.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(error.contains("defaultBranch"));
        } finally {
            endpoint.stop();
        }
    }

    /** POST /api/workstreams/{id}/update updates an existing workstream in place. */
    @Test(timeout = 10000)
    public void testApiUpdateWorkstream() throws Exception {
        SlackNotifier notifier = new SlackNotifier(null);
        SlackListener listener = new SlackListener(notifier);

        Workstream workstream = new Workstream(null, "w-test");
        workstream.setDefaultBranch("project/test");
        notifier.registerWorkstream(workstream);

        FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.setListener(listener);
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);

        try {
            int port = endpoint.getListeningPort();
            String body = "{\"channelId\":\"C_NEW_123\",\"channelName\":\"#w-test-updated\","
                + "\"planningDocument\":\"docs/plans/PLAN-updated.md\"}";

            URL url = URI.create("http://localhost:" + port
                + "/api/workstreams/" + workstream.getWorkstreamId() + "/update").toURL();
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setDoOutput(true);
            conn.getOutputStream().write(body.getBytes(StandardCharsets.UTF_8));

            assertEquals(200, conn.getResponseCode());
            String response = new String(conn.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(response.contains("\"ok\":true"));

            assertEquals("C_NEW_123", workstream.getChannelId());
            assertEquals("#w-test-updated", workstream.getChannelName());
            assertEquals("docs/plans/PLAN-updated.md", workstream.getPlanningDocument());
        } finally {
            endpoint.stop();
        }
    }

    /**
     * POST /api/workstreams/{id}/update persists planInstructions on an
     * existing workstream, mirroring the registration path.
     */
    @Test(timeout = 10000)
    public void testApiUpdateWorkstreamWithPlanInstructions() throws Exception {
        SlackNotifier notifier = new SlackNotifier(null);
        SlackListener listener = new SlackListener(notifier);

        Workstream workstream = new Workstream(null, "w-test-plan-update");
        workstream.setDefaultBranch("project/plan-update");
        notifier.registerWorkstream(workstream);

        FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.setListener(listener);
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);

        try {
            int port = endpoint.getListeningPort();
            String body = "{\"planInstructions\":\"Refactor the ingestion pipeline.\"}";

            URL url = URI.create("http://localhost:" + port
                + "/api/workstreams/" + workstream.getWorkstreamId() + "/update").toURL();
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setDoOutput(true);
            conn.getOutputStream().write(body.getBytes(StandardCharsets.UTF_8));

            assertEquals(200, conn.getResponseCode());

            assertEquals("Refactor the ingestion pipeline.",
                    workstream.getPlanInstructions());
        } finally {
            endpoint.stop();
        }
    }

    /** POST /api/workstreams/{id}/update returns 400 for an unknown workstream ID. */
    @Test(timeout = 10000)
    public void testApiUpdateWorkstreamNotFound() throws Exception {
        SlackNotifier notifier = new SlackNotifier(null);

        FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);

        try {
            int port = endpoint.getListeningPort();
            String body = "{\"channelId\":\"C_NEW\"}";

            URL url = URI.create("http://localhost:" + port
                + "/api/workstreams/nonexistent/update").toURL();
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setDoOutput(true);
            conn.getOutputStream().write(body.getBytes(StandardCharsets.UTF_8));

            assertEquals(400, conn.getResponseCode());
            String response = new String(conn.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(response.contains("Unknown workstream"));
        } finally {
            endpoint.stop();
        }
    }

    /**
     * Verifies the full lifecycle of the accept-automated-jobs controller config:
     * default is true (a freshly started controller accepts automated jobs
     * — CI auto-resolve retries, completion-listener wake-ups — without an
     * operator having to call {@code controller_update_config} first),
     * POST with accept:false disables it, GET reflects the change,
     * and POST with accept:true re-enables it again.
     */
    @Test(timeout = 10000)
    public void testAcceptAutomatedJobsConfig() throws Exception {
        SlackNotifier notifier = new SlackNotifier(null);
        FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);

        try {
            int port = endpoint.getListeningPort();
            String configUrl = "http://localhost:" + port
                    + "/api/config/accept-automated-jobs";

            assertTrue("Default should accept automated jobs (the"
                    + " default was intentionally flipped to true so a"
                    + " freshly started or redeployed controller accepts"
                    + " automated submissions without a separate"
                    + " controller_update_config call; the existing"
                    + " kill switch — POST accept:false — remains)",
                    endpoint.isAcceptAutomatedJobs());

            HttpURLConnection getConn = (HttpURLConnection)
                    new URL(configUrl).openConnection();
            getConn.setRequestMethod("GET");
            assertEquals(200, getConn.getResponseCode());
            String getResponse = new String(
                    getConn.getInputStream().readAllBytes(),
                    StandardCharsets.UTF_8);
            assertTrue("GET should report true",
                    getResponse.contains("\"acceptAutomatedJobs\":true"));

            HttpURLConnection postConn = (HttpURLConnection)
                    new URL(configUrl).openConnection();
            postConn.setRequestMethod("POST");
            postConn.setDoOutput(true);
            postConn.setRequestProperty("Content-Type", "application/json");
            try (OutputStream os = postConn.getOutputStream()) {
                os.write("{\"accept\":false}".getBytes(StandardCharsets.UTF_8));
            }
            assertEquals(200, postConn.getResponseCode());
            String postResponse = new String(
                    postConn.getInputStream().readAllBytes(),
                    StandardCharsets.UTF_8);
            assertTrue("POST response should confirm false",
                    postResponse.contains("\"acceptAutomatedJobs\":false"));
            assertFalse("Endpoint field should now be false",
                    endpoint.isAcceptAutomatedJobs());

            HttpURLConnection getConn2 = (HttpURLConnection)
                    new URL(configUrl).openConnection();
            getConn2.setRequestMethod("GET");
            assertEquals(200, getConn2.getResponseCode());
            String getResponse2 = new String(
                    getConn2.getInputStream().readAllBytes(),
                    StandardCharsets.UTF_8);
            assertTrue("GET should report false after update",
                    getResponse2.contains("\"acceptAutomatedJobs\":false"));

            HttpURLConnection postConn2 = (HttpURLConnection)
                    new URL(configUrl).openConnection();
            postConn2.setRequestMethod("POST");
            postConn2.setDoOutput(true);
            postConn2.setRequestProperty("Content-Type", "application/json");
            try (OutputStream os = postConn2.getOutputStream()) {
                os.write("{\"accept\":true}".getBytes(StandardCharsets.UTF_8));
            }
            assertEquals(200, postConn2.getResponseCode());
            String postResponse2 = new String(
                    postConn2.getInputStream().readAllBytes(),
                    StandardCharsets.UTF_8);
            assertTrue("POST response should confirm true",
                    postResponse2.contains("\"acceptAutomatedJobs\":true"));
            assertTrue("Endpoint field should now be true",
                    endpoint.isAcceptAutomatedJobs());
        } finally {
            endpoint.stop();
        }
    }

    /**
     * fromBranch: {@code feature/foo} produces {@code w-feature-foo}, because
     * {@code foo} alone is shorter than {@link WorkstreamChannelName#MIN_SEGMENT_CHARACTERS}
     * and the type segment is the only one left to add.
     */
    @Test(timeout = 10000)
    public void testChannelNameFromBranchStandardCase() {
        assertEquals("w-feature-foo", WorkstreamChannelNameTest.name("feature/foo"));
    }

    /**
     * fromBranch: {@code release/v2/bar} adds segments from the end until they hold
     * four characters, producing {@code w-v2-bar}.
     */
    @Test(timeout = 10000)
    public void testChannelNameFromBranchMultipleSlashes() {
        assertEquals("w-v2-bar", WorkstreamChannelNameTest.name("release/v2/bar"));
    }

    /** fromBranch: {@code singlename} (no slash) produces {@code w-singlename}. */
    @Test(timeout = 10000)
    public void testChannelNameFromBranchNoSlash() {
        assertEquals("w-singlename", WorkstreamChannelNameTest.name("singlename"));
    }

    /** fromBranch: branch ending with {@code /} is malformed and returns null. */
    @Test(timeout = 10000)
    public void testChannelNameFromBranchMalformed() {
        assertNull(WorkstreamChannelNameTest.name("feature/"));
    }

    /** fromBranch sanitizes uppercase letters, spaces, and underscores to lowercase hyphens. */
    @Test(timeout = 10000)
    public void testChannelNameFromBranchSanitization() {
        assertEquals("w-my-xyz", WorkstreamChannelNameTest.name("feature/My XYZ!"));
        assertEquals("w-audio-loop", WorkstreamChannelNameTest.name("feature/audio_loop"));
        assertEquals("w-foo-bar", WorkstreamChannelNameTest.name("feature/foo--bar"));
    }

    /** fromBranch truncates names exceeding 80 characters. */
    @Test(timeout = 10000)
    public void testChannelNameFromBranchLengthTruncation() {
        String longSuffix = "a".repeat(79);
        String result = WorkstreamChannelNameTest.name("feature/" + longSuffix);
        assertNotNull(result);
        assertTrue("Channel name must be at most 80 chars", result.length() <= 80);
        assertTrue(result.startsWith("w-"));
    }

    /**
     * When channelName is omitted from the registration body, the controller
     * auto-generates one from the branch name.
     */
    @Test(timeout = 10000)
    public void testApiRegisterWorkstreamAutoChannel() throws Exception {
        SlackNotifier notifier = new SlackNotifier(null);
        SlackListener listener = new SlackListener(notifier);

        FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.setListener(listener);
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);

        try {
            int port = endpoint.getListeningPort();
            String body = "{\"defaultBranch\":\"feature/auto-gen\","
                    + "\"baseBranch\":\"master\"}";

            HttpURLConnection conn = (HttpURLConnection) new URL(
                    "http://localhost:" + port + "/api/workstreams").openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");

            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }

            assertEquals(200, conn.getResponseCode());
            String response = new String(conn.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue("Response must be ok", response.contains("\"ok\":true"));
            assertTrue("Response must contain workstreamId", response.contains("\"workstreamId\""));
            assertTrue("Response must contain auto-generated channelName",
                    response.contains("\"channelName\":\"w-auto-gen\""));

            Workstream registered = notifier.findWorkstreamByBranch("feature/auto-gen");
            assertNotNull("Workstream should be registered", registered);
            String cn = registered.getChannelName();
            assertNotNull("Channel name should be set", cn);
            assertTrue("Channel name should be w-auto-gen", cn.equals("w-auto-gen"));
        } finally {
            endpoint.stop();
        }
    }

    /**
     * When channelName is omitted and the branch's last segment is shorter than
     * {@link WorkstreamChannelName#MIN_SEGMENT_CHARACTERS}, the registration path
     * must derive the multi-segment name through the endpoint: {@code feature/foo}
     * becomes {@code w-feature-foo}, the type segment prepended. This exercises the
     * endpoint wiring for the new rule, which the longer-segment auto-channel test
     * ({@code feature/auto-gen} → {@code w-auto-gen}) does not reach.
     */
    @Test(timeout = 10000)
    public void testApiRegisterWorkstreamAutoChannelShortBranch() throws Exception {
        SlackNotifier notifier = new SlackNotifier(null);
        SlackListener listener = new SlackListener(notifier);

        FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.setListener(listener);
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);

        try {
            int port = endpoint.getListeningPort();
            String body = "{\"defaultBranch\":\"feature/foo\","
                    + "\"baseBranch\":\"master\"}";

            HttpURLConnection conn = (HttpURLConnection) new URL(
                    "http://localhost:" + port + "/api/workstreams").openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");

            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }

            assertEquals(200, conn.getResponseCode());
            String response = new String(conn.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue("Response must be ok", response.contains("\"ok\":true"));
            assertTrue("Short branch must derive the multi-segment name through the endpoint",
                    response.contains("\"channelName\":\"w-feature-foo\""));

            Workstream registered = notifier.findWorkstreamByBranch("feature/foo");
            assertNotNull("Workstream should be registered", registered);
            assertEquals("w-feature-foo", registered.getChannelName());
        } finally {
            endpoint.stop();
        }
    }

    /** An explicit channelName in the request body overrides auto-generation. */
    @Test(timeout = 10000)
    public void testApiRegisterWorkstreamExplicitChannelOverrides() throws Exception {
        SlackNotifier notifier = new SlackNotifier(null);
        SlackListener listener = new SlackListener(notifier);

        FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.setListener(listener);
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);

        try {
            int port = endpoint.getListeningPort();
            String body = "{\"defaultBranch\":\"feature/some-branch\","
                    + "\"baseBranch\":\"master\","
                    + "\"channelName\":\"my-custom-channel\"}";

            HttpURLConnection conn = (HttpURLConnection) new URL(
                    "http://localhost:" + port + "/api/workstreams").openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");

            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }

            assertEquals(200, conn.getResponseCode());
            String response = new String(conn.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(response.contains("\"channelName\":\"my-custom-channel\""));

            Workstream registered = notifier.findWorkstreamByBranch("feature/some-branch");
            assertNotNull(registered);
            assertEquals("my-custom-channel", registered.getChannelName());
        } finally {
            endpoint.stop();
        }
    }

    /**
     * When two registrations would produce the same auto-generated channel name,
     * the second gets a {@code -2} suffix.
     */
    @Test(timeout = 10000)
    public void testApiRegisterWorkstreamCollisionHandling() throws Exception {
        SlackNotifier notifier = new SlackNotifier(null);
        SlackListener listener = new SlackListener(notifier);

        Workstream existing = new Workstream(null, "w-foo-bar");
        existing.setDefaultBranch("feature/foo-bar");
        notifier.registerWorkstream(existing);

        FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.setListener(listener);
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);

        try {
            int port = endpoint.getListeningPort();
            String body = "{\"defaultBranch\":\"bugfix/foo-bar\","
                    + "\"baseBranch\":\"master\"}";

            HttpURLConnection conn = (HttpURLConnection) new URL(
                    "http://localhost:" + port + "/api/workstreams").openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");

            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }

            assertEquals(200, conn.getResponseCode());
            String response = new String(conn.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(response.contains("\"ok\":true"));
            assertTrue("Second registration should get -2 suffix",
                    response.contains("\"channelName\":\"w-foo-bar-2\""));

            Workstream second = notifier.findWorkstreamByBranch("bugfix/foo-bar");
            assertNotNull(second);
            assertEquals("w-foo-bar-2", second.getChannelName());
        } finally {
            endpoint.stop();
        }
    }

    /**
     * Registering Common branch {@code B} (repo = Common) when a non-archived
     * downstream workstream has default branch {@code B} and lists Common among
     * its {@code dependentRepos} reuses that workstream — reporting
     * {@code existing:true}, {@code matchedAsDependentRepo:true} and its id —
     * and creates nothing new. The repository-identity comparison holds across
     * spellings: the downstream workstream lists the HTTPS/{@code .git} form and
     * the registration names the SSH form.
     */
    @Test(timeout = 10000)
    public void testApiRegisterReusesDependentRepoWorkstream() throws Exception {
        SlackNotifier notifier = new SlackNotifier(null);
        Workstream wsRings = new Workstream("C_RINGS", "#w-shared");
        wsRings.setDefaultBranch("feature/shared");
        wsRings.setRepoUrl("git@github.com:almostrealism/ringsdesktop.git");
        wsRings.setDependentRepos(List.of(
                "https://github.com/almostrealism/common.git"));
        notifier.registerWorkstream(wsRings);

        FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);

        try {
            int port = endpoint.getListeningPort();
            String body = "{\"defaultBranch\":\"feature/shared\","
                    + "\"baseBranch\":\"master\","
                    + "\"repoUrl\":\"git@github.com:almostrealism/common.git\"}";

            HttpURLConnection conn = (HttpURLConnection) new URL(
                    "http://localhost:" + port + "/api/workstreams").openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }

            assertEquals(200, conn.getResponseCode());
            String response = new String(conn.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue("response: " + response, response.contains("\"existing\":true"));
            assertTrue("dependent-repo match must be flagged; response: " + response,
                    response.contains("\"matchedAsDependentRepo\":true"));
            assertTrue("must return the owning workstream id; response: " + response,
                    response.contains("\"workstreamId\":\"" + wsRings.getWorkstreamId() + "\""));

            assertEquals("no new workstream must be created",
                    1, notifier.getWorkstreams().size());
            assertNull("nothing must now track (branch, Common)",
                    notifier.findWorkstreamByBranchAndRepo("feature/shared",
                            "git@github.com:almostrealism/common.git"));
        } finally {
            endpoint.stop();
        }
    }

    /**
     * An exact {@code (branch, repo)} match is returned as an ordinary existing
     * match, never a dependent-repo match: a workstream that genuinely tracks
     * Common on the branch wins over any dependent-of relationship, so the flag
     * is absent. This is what keeps the dependent lookup from shadowing a real
     * registration.
     */
    @Test(timeout = 10000)
    public void testApiRegisterExactMatchIsNotADependentMatch() throws Exception {
        SlackNotifier notifier = new SlackNotifier(null);
        Workstream wsCommon = new Workstream("C_COMMON", "#w-shared");
        wsCommon.setDefaultBranch("feature/shared");
        wsCommon.setRepoUrl("git@github.com:almostrealism/common.git");
        notifier.registerWorkstream(wsCommon);

        FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);

        try {
            int port = endpoint.getListeningPort();
            String body = "{\"defaultBranch\":\"feature/shared\","
                    + "\"repoUrl\":\"https://github.com/almostrealism/common.git\"}";

            HttpURLConnection conn = (HttpURLConnection) new URL(
                    "http://localhost:" + port + "/api/workstreams").openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }

            assertEquals(200, conn.getResponseCode());
            String response = new String(conn.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue("response: " + response, response.contains("\"existing\":true"));
            assertFalse("an exact (branch, repo) match must not be flagged as dependent; response: "
                    + response, response.contains("\"matchedAsDependentRepo\":true"));
            assertTrue("must return the tracking workstream id; response: " + response,
                    response.contains("\"workstreamId\":\"" + wsCommon.getWorkstreamId() + "\""));
            assertEquals("no new workstream must be created",
                    1, notifier.getWorkstreams().size());
        } finally {
            endpoint.stop();
        }
    }

    /**
     * A branch whose only dependent-of candidate is archived is refused with a
     * 400 naming that workstream, and nothing is created: registering a fresh
     * workstream would put a second owner on a branch the archived one's jobs
     * committed to, and unarchiving the owner restores the branch to it.
     */
    @Test(timeout = 10000)
    public void testApiRegisterArchivedDependentRepoIsRefused() throws Exception {
        SlackNotifier notifier = new SlackNotifier(null);
        Workstream wsRings = new Workstream("C_RINGS", "#w-shared");
        wsRings.setDefaultBranch("feature/shared");
        wsRings.setRepoUrl("git@github.com:almostrealism/ringsdesktop.git");
        wsRings.setDependentRepos(List.of(
                "git@github.com:almostrealism/common.git"));
        wsRings.setArchived(true);
        notifier.registerWorkstream(wsRings);

        FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);

        try {
            int port = endpoint.getListeningPort();
            String body = "{\"defaultBranch\":\"feature/shared\","
                    + "\"baseBranch\":\"master\","
                    + "\"repoUrl\":\"git@github.com:almostrealism/common.git\"}";

            HttpURLConnection conn = (HttpURLConnection) new URL(
                    "http://localhost:" + port + "/api/workstreams").openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }

            assertEquals(400, conn.getResponseCode());
            String response = new String(conn.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
            assertFalse("an archived candidate must not be a dependent-repo match; response: "
                    + response, response.contains("\"matchedAsDependentRepo\":true"));
            assertTrue("the refusal must name the archived owner; response: " + response,
                    response.contains(notifier.getWorkstreams().values().iterator().next().getWorkstreamId()));

            Workstream created = notifier.findWorkstreamByBranchAndRepo("feature/shared",
                    "git@github.com:almostrealism/common.git");
            assertNull("no workstream tracking Common may be created", created);
            assertEquals("only the archived owner exists", 1, notifier.getWorkstreams().size());
        } finally {
            endpoint.stop();
        }
    }

    /**
     * Success criterion 6: a {@code POST /api/submit} with
     * {@code createWorkstreamIfMissing:true}, {@code settleWithoutReview:true}
     * (a review), {@code targetBranch:B} and {@code repoUrl}=Common, against a
     * controller holding only the downstream workstream that lists Common as a
     * dependent, declines to queue the job while the primary repository's pull
     * request is open (GitHub is a loopback stub that lists it).
     * It returns {@code skipped:true}, {@code matchedAsDependentRepo:true} and
     * the downstream {@code workstreamId}, and creates no workstream — the
     * companion-PR job must not review or commit to the wrong checkout.
     */
    @Test(timeout = 10000)
    public void testApiSubmitDependentRepoMatchSkipsJob() throws Exception {
        SlackNotifier notifier = new SlackNotifier(null);
        Workstream wsRings = new Workstream("C_RINGS", "#w-shared");
        wsRings.setDefaultBranch("feature/shared");
        wsRings.setRepoUrl("git@github.com:almostrealism/ringsdesktop.git");
        wsRings.setDependentRepos(List.of(
                "git@github.com:almostrealism/common.git"));
        notifier.registerWorkstream(wsRings);

        HttpServer github = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        github.createContext("/", exchange -> {
            byte[] listing = "[{\"number\":5,\"state\":\"open\"}]".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, listing.length);
            exchange.getResponseBody().write(listing);
            exchange.close();
        });
        github.start();
        FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, notifier, null,
                new GitHubProxyHandler(Map.of("almostrealism", "tok"),
                        "http://127.0.0.1:" + github.getAddress().getPort()));
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);

        try {
            String response = postSubmit(endpoint.getListeningPort(),
                    "{\"prompt\":\"Review the companion PR\","
                    + "\"targetBranch\":\"feature/shared\","
                    + "\"repoUrl\":\"git@github.com:almostrealism/common.git\","
                    + "\"automated\":true,\"remediationPass\":true,\"settleWithoutReview\":true,"
                    + "\"createWorkstreamIfMissing\":true}");

            assertTrue("the job must be skipped, not queued; response: " + response,
                    response.contains("\"skipped\":true"));
            assertTrue("the skip must flag the dependent-repo match; response: " + response,
                    response.contains("\"matchedAsDependentRepo\":true"));
            assertTrue("the skip must name the owning workstream; response: " + response,
                    response.contains("\"workstreamId\":\"" + wsRings.getWorkstreamId() + "\""));

            assertEquals("no workstream must be created for Common",
                    1, notifier.getWorkstreams().size());
            assertNull("nothing must now track (branch, Common)",
                    notifier.findWorkstreamByBranchAndRepo("feature/shared",
                            "git@github.com:almostrealism/common.git"));
        } finally {
            endpoint.stop();
            github.stop(0);
        }
    }

    /**
     * Two workstreams sharing a defaultBranch but pointing at different repositories
     * must not be cross-routed: a /submit request without a repoUrl disambiguator
     * is rejected as ambiguous.
     */
    @Test(timeout = 10000)
    public void testApiSubmitAmbiguousBranchAcrossDifferentRepos() throws Exception {
        SlackNotifier notifier = new SlackNotifier(null);
        Workstream wsCommon = new Workstream("C_COMMON", "#w-audio-prototypes");
        wsCommon.setDefaultBranch("feature/audio-prototypes");
        wsCommon.setRepoUrl("git@github.com:almostrealism/common.git");
        notifier.registerWorkstream(wsCommon);

        Workstream wsRings = new Workstream("C_RINGS", "#w-audio-prototypes-rings");
        wsRings.setDefaultBranch("feature/audio-prototypes");
        wsRings.setRepoUrl("git@github.com:almostrealism/ringsdesktop.git");
        notifier.registerWorkstream(wsRings);

        FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);

        try {
            int port = endpoint.getListeningPort();
            String body = "{\"prompt\":\"Do something\","
                    + "\"targetBranch\":\"feature/audio-prototypes\"}";

            HttpURLConnection conn = (HttpURLConnection) new URL(
                    "http://localhost:" + port + "/api/submit").openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }

            assertEquals(400, conn.getResponseCode());
            String error = new String(conn.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue("Error should mention ambiguous resolution; was: " + error,
                    error.contains("Ambiguous"));
            assertTrue("Error should name the branch involved",
                    error.contains("feature/audio-prototypes"));
            assertTrue("Error should mention both repositories",
                    error.contains("common") && error.contains("ringsdesktop"));
        } finally {
            endpoint.stop();
        }
    }

    /**
     * When two workstreams share a defaultBranch and the caller supplies a matching
     * repoUrl, the controller routes to the correct workstream without ambiguity.
     */
    @Test(timeout = 10000)
    public void testApiSubmitDisambiguatesByRepoUrl() throws Exception {
        SlackNotifier notifier = new SlackNotifier(null);
        Workstream wsCommon = new Workstream("C_COMMON", "#w-audio-prototypes");
        wsCommon.setDefaultBranch("feature/audio-prototypes");
        wsCommon.setRepoUrl("git@github.com:almostrealism/common.git");
        notifier.registerWorkstream(wsCommon);

        Workstream wsRings = new Workstream("C_RINGS", "#w-audio-prototypes-rings");
        wsRings.setDefaultBranch("feature/audio-prototypes");
        wsRings.setRepoUrl("git@github.com:almostrealism/ringsdesktop.git");
        notifier.registerWorkstream(wsRings);

        FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);

        try {
            int port = endpoint.getListeningPort();
            String body = "{\"prompt\":\"Do something\","
                    + "\"targetBranch\":\"feature/audio-prototypes\","
                    + "\"repoUrl\":\"git@github.com:almostrealism/common.git\"}";

            HttpURLConnection conn = (HttpURLConnection) new URL(
                    "http://localhost:" + port + "/api/submit").openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }

            assertEquals(400, conn.getResponseCode());
            String error = new String(conn.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue("Resolver must not have flagged ambiguity; got: " + error,
                    !error.contains("Ambiguous"));
            assertTrue("Submission must reach the post-resolution server check; got: "
                    + error, error.contains("No FlowTree server"));
        } finally {
            endpoint.stop();
        }
    }

    /**
     * When the caller supplies a repoUrl that matches no registered workstream on the
     * named branch, resolution fails with an explicit error rather than silently
     * cross-routing to a workstream that merely shares the branch name.
     */
    @Test(timeout = 10000)
    public void testApiSubmitRepoUrlMismatchDoesNotCrossRoute() throws Exception {
        SlackNotifier notifier = new SlackNotifier(null);
        Workstream wsCommon = new Workstream("C_COMMON", "#w-audio-prototypes");
        wsCommon.setDefaultBranch("feature/audio-prototypes");
        wsCommon.setRepoUrl("git@github.com:almostrealism/common.git");
        notifier.registerWorkstream(wsCommon);

        FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);

        try {
            int port = endpoint.getListeningPort();
            String body = "{\"prompt\":\"Do something\","
                    + "\"targetBranch\":\"feature/audio-prototypes\","
                    + "\"repoUrl\":\"git@github.com:almostrealism/ringsdesktop.git\"}";

            HttpURLConnection conn = (HttpURLConnection) new URL(
                    "http://localhost:" + port + "/api/submit").openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }

            assertEquals(400, conn.getResponseCode());
            String error = new String(conn.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue("Should report no workstream found, not silently cross-route; got: "
                    + error, error.contains("No workstream found for branch"));
        } finally {
            endpoint.stop();
        }
    }

    /**
     * Submits a POST to {@code /api/submit} on a freshly started endpoint and
     * returns the response body. Submission always stops at the "No FlowTree
     * server configured" check in these tests — nothing is wired to run a job
     * — so the body reports how far resolution got, which is what the
     * workstream-creation tests assert on.
     *
     * @param port the endpoint's listening port
     * @param body the request body JSON
     * @return the response body, from the error stream for a non-200
     * @throws IOException if the request fails
     */
    private String postSubmit(int port, String body) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(
                "http://localhost:" + port + "/api/submit").openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json");
        try (OutputStream os = conn.getOutputStream()) {
            os.write(body.getBytes(StandardCharsets.UTF_8));
        }
        return new String((conn.getResponseCode() == 200
                ? conn.getInputStream() : conn.getErrorStream()).readAllBytes(),
                StandardCharsets.UTF_8);
    }

    /**
     * A submission for a branch with no registered workstream creates one when
     * {@code createWorkstreamIfMissing} is set, so a contributor who never
     * registered a workstream still gets an automated run on their branch.
     */
    @Test(timeout = 10000)
    public void testApiSubmitCreatesWorkstreamWhenMissing() throws Exception {
        SlackNotifier notifier = new SlackNotifier(null);
        FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);

        try {
            String response = postSubmit(endpoint.getListeningPort(),
                    "{\"prompt\":\"Do something\","
                    + "\"targetBranch\":\"feature/unregistered\","
                    + "\"baseBranch\":\"master\","
                    + "\"repoUrl\":\"git@github.com:almostrealism/common.git\","
                    + "\"createWorkstreamIfMissing\":true}");

            assertTrue("Resolution should have succeeded and reached the server check; got: "
                    + response, response.contains("No FlowTree server"));

            Workstream created = notifier.findWorkstreamByBranch("feature/unregistered");
            assertNotNull("Submission should have created the missing workstream", created);
            assertEquals("git@github.com:almostrealism/common.git", created.getRepoUrl());
            assertEquals("master", created.getBaseBranch());
        } finally {
            endpoint.stop();
        }
    }

    /**
     * A workstream created by a submission takes the submission's
     * {@code settledCiTrigger}: it describes the workstream, not the job, and
     * without it a branch whose first job creates its workstream never has its
     * test run started when the review loop settles.
     */
    @Test(timeout = 10000)
    public void testApiSubmitCreatedWorkstreamTakesSettledCiTrigger() throws Exception {
        SlackNotifier notifier = new SlackNotifier(null);
        FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);

        try {
            postSubmit(endpoint.getListeningPort(),
                    "{\"prompt\":\"Do something\","
                    + "\"targetBranch\":\"feature/settled\","
                    + "\"baseBranch\":\"master\","
                    + "\"repoUrl\":\"git@github.com:almostrealism/common.git\","
                    + "\"settledCiTrigger\":\"deployment:test\","
                    + "\"createWorkstreamIfMissing\":true}");

            Workstream created = notifier.findWorkstreamByBranch("feature/settled");
            assertNotNull("Submission should have created the missing workstream", created);
            assertNotNull("The created workstream should carry the settled-CI trigger",
                    created.getSettledCiTrigger());
            assertEquals("deployment:test", created.getSettledCiTrigger().spec());
        } finally {
            endpoint.stop();
        }
    }

    /**
     * A registration that names a repository but omits {@code settledCiTrigger}
     * is given the default {@code deployment:test}. A missing trigger is how a
     * pull request settles its review loop and then stalls in
     * {@code ci: auto-review} with no test run ever started; the controller is
     * the single chokepoint every registration passes through, so defaulting
     * here makes a silently-missing trigger impossible regardless of the client.
     */
    @Test(timeout = 10000)
    public void testApiRegisterDefaultsSettledCiTriggerWhenRepoGiven() throws Exception {
        SlackNotifier notifier = new SlackNotifier(null);
        SlackListener listener = new SlackListener(notifier);

        FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.setListener(listener);
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);

        try {
            int port = endpoint.getListeningPort();
            String body = "{\"defaultBranch\":\"feature/no-trigger\","
                + "\"baseBranch\":\"master\","
                + "\"repoUrl\":\"git@github.com:almostrealism/common.git\","
                + "\"channelName\":\"w-no-trigger\"}";

            HttpURLConnection conn = (HttpURLConnection) new URL(
                    "http://localhost:" + port + "/api/workstreams").openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }
            assertEquals(200, conn.getResponseCode());

            Workstream registered = notifier.findWorkstreamByBranch("feature/no-trigger");
            assertNotNull("Workstream should be findable by branch", registered);
            assertNotNull("A registration with a repoUrl but no trigger gets the default",
                    registered.getSettledCiTrigger());
            assertEquals("deployment:test", registered.getSettledCiTrigger().spec());
        } finally {
            endpoint.stop();
        }
    }

    /**
     * A registration with no repository gets no default trigger: a workstream
     * with nothing to check out runs no CI, so a trigger would name a run that
     * can never start. The default applies only when a {@code repoUrl} is given.
     */
    @Test(timeout = 10000)
    public void testApiRegisterWithoutRepoHasNoDefaultTrigger() throws Exception {
        SlackNotifier notifier = new SlackNotifier(null);
        SlackListener listener = new SlackListener(notifier);

        FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.setListener(listener);
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);

        try {
            int port = endpoint.getListeningPort();
            String body = "{\"defaultBranch\":\"feature/no-repo\","
                + "\"baseBranch\":\"master\","
                + "\"channelName\":\"w-no-repo\"}";

            HttpURLConnection conn = (HttpURLConnection) new URL(
                    "http://localhost:" + port + "/api/workstreams").openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }
            assertEquals(200, conn.getResponseCode());

            Workstream registered = notifier.findWorkstreamByBranch("feature/no-repo");
            assertNotNull("Workstream should be findable by branch", registered);
            assertNull("a repo-less registration gets no default trigger",
                    registered.getSettledCiTrigger());
        } finally {
            endpoint.stop();
        }
    }

    /**
     * A registration that names a repository and an <em>explicit empty</em>
     * {@code settledCiTrigger} is honoured as a deliberate clear: the default is
     * applied only when the field is absent, matching the presence-signal
     * convention the update endpoint uses. A client that supplies an empty value
     * wants no settled CI, and the create path must not override that choice.
     */
    @Test(timeout = 10000)
    public void testApiRegisterExplicitEmptyTriggerIsNotDefaulted() throws Exception {
        SlackNotifier notifier = new SlackNotifier(null);
        SlackListener listener = new SlackListener(notifier);

        FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.setListener(listener);
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);

        try {
            int port = endpoint.getListeningPort();
            String body = "{\"defaultBranch\":\"feature/explicit-empty\","
                + "\"baseBranch\":\"master\","
                + "\"repoUrl\":\"git@github.com:almostrealism/common.git\","
                + "\"settledCiTrigger\":\"\","
                + "\"channelName\":\"w-explicit-empty\"}";

            HttpURLConnection conn = (HttpURLConnection) new URL(
                    "http://localhost:" + port + "/api/workstreams").openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }
            assertEquals(200, conn.getResponseCode());

            Workstream registered = notifier.findWorkstreamByBranch("feature/explicit-empty");
            assertNotNull("Workstream should be findable by branch", registered);
            assertNull("an explicit empty settledCiTrigger is honoured as a clear, not defaulted",
                    registered.getSettledCiTrigger());
        } finally {
            endpoint.stop();
        }
    }

    /**
     * A workstream created by a submission takes the branch, base branch, and
     * repository from it — and nothing else. {@code requiredLabels} on a
     * submission constrains that one job; it must not become a permanent
     * agent-selection default of the workstream the job created.
     */
    @Test(timeout = 10000)
    public void testApiSubmitCreatedWorkstreamDoesNotInheritJobFields() throws Exception {
        SlackNotifier notifier = new SlackNotifier(null);
        FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);

        try {
            postSubmit(endpoint.getListeningPort(),
                    "{\"prompt\":\"Do something\","
                    + "\"targetBranch\":\"feature/labelled\","
                    + "\"baseBranch\":\"master\","
                    + "\"repoUrl\":\"git@github.com:almostrealism/common.git\","
                    + "\"requiredLabels\":{\"gpu\":\"true\"},"
                    + "\"createWorkstreamIfMissing\":true}");

            Workstream created = notifier.findWorkstreamByBranch("feature/labelled");
            assertNotNull("Submission should have created the workstream", created);
            assertEquals("master", created.getBaseBranch());
            assertTrue("Job-level requiredLabels must not become a workstream default,"
                    + " but the workstream has: " + created.getRequiredLabels(),
                    created.getRequiredLabels() == null || created.getRequiredLabels().isEmpty());
        } finally {
            endpoint.stop();
        }
    }

    /**
     * Without the flag, a submission for an unregistered branch is still
     * rejected — workstream creation is opt-in, and the error says how to opt
     * in.
     */
    @Test(timeout = 10000)
    public void testApiSubmitWithoutCreateFlagStillRejectsUnknownBranch() throws Exception {
        SlackNotifier notifier = new SlackNotifier(null);
        FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);

        try {
            String response = postSubmit(endpoint.getListeningPort(),
                    "{\"prompt\":\"Do something\","
                    + "\"targetBranch\":\"feature/unregistered\","
                    + "\"repoUrl\":\"git@github.com:almostrealism/common.git\"}");

            assertTrue("Should report no workstream found; got: " + response,
                    response.contains("No workstream found for branch"));
            assertTrue("Error should name the opt-in; got: " + response,
                    response.contains("createWorkstreamIfMissing"));
            assertNull("Nothing should have been created",
                    notifier.findWorkstreamByBranch("feature/unregistered"));
        } finally {
            endpoint.stop();
        }
    }

    /**
     * Creation needs a repository: a workstream created without one could not
     * be matched again on the next submission, and would have nothing to
     * check out.
     */
    @Test(timeout = 10000)
    public void testApiSubmitCreateRequiresRepoUrl() throws Exception {
        SlackNotifier notifier = new SlackNotifier(null);
        FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);

        try {
            String response = postSubmit(endpoint.getListeningPort(),
                    "{\"prompt\":\"Do something\","
                    + "\"targetBranch\":\"feature/unregistered\","
                    + "\"createWorkstreamIfMissing\":true}");

            assertTrue("Error should name the missing field; got: " + response,
                    response.contains("repoUrl"));
            assertNull("Nothing should have been created without a repository",
                    notifier.findWorkstreamByBranch("feature/unregistered"));
        } finally {
            endpoint.stop();
        }
    }

    /**
     * A repository named in a different but equivalent form — HTTPS without
     * the {@code .git} suffix, as a CI system reports it, against a workstream
     * registered from the SSH clone URL — resolves to the existing workstream
     * rather than creating a duplicate.
     */
    @Test(timeout = 10000)
    public void testApiSubmitCreateReusesWorkstreamRegisteredUnderOtherUrlForm() throws Exception {
        SlackNotifier notifier = new SlackNotifier(null);
        Workstream existing = new Workstream("C_COMMON", "#w-audio-prototypes");
        existing.setDefaultBranch("feature/audio-prototypes");
        existing.setRepoUrl("git@github.com:almostrealism/common.git");
        notifier.registerWorkstream(existing);

        FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);

        try {
            String response = postSubmit(endpoint.getListeningPort(),
                    "{\"prompt\":\"Do something\","
                    + "\"targetBranch\":\"feature/audio-prototypes\","
                    + "\"repoUrl\":\"https://github.com/almostrealism/common\","
                    + "\"createWorkstreamIfMissing\":true}");

            assertTrue("Should have resolved to the existing workstream; got: " + response,
                    response.contains("No FlowTree server"));
            assertEquals("No duplicate workstream should have been created", 1,
                    notifier.findWorkstreamsByBranch("feature/audio-prototypes").size());
        } finally {
            endpoint.stop();
        }
    }

    /**
     * A workstream registered before repositories were recorded names no
     * repository, and so must still match a submission that names one —
     * otherwise every such workstream would be shadowed by a duplicate on the
     * first submission that carries a repoUrl.
     */
    @Test(timeout = 10000)
    public void testApiSubmitMatchesWorkstreamWithoutRepoUrl() throws Exception {
        SlackNotifier notifier = new SlackNotifier(null);
        Workstream existing = new Workstream("C_LEGACY", "#w-legacy");
        existing.setDefaultBranch("feature/legacy");
        notifier.registerWorkstream(existing);

        FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);

        try {
            String response = postSubmit(endpoint.getListeningPort(),
                    "{\"prompt\":\"Do something\","
                    + "\"targetBranch\":\"feature/legacy\","
                    + "\"repoUrl\":\"git@github.com:almostrealism/common.git\","
                    + "\"createWorkstreamIfMissing\":true}");

            assertTrue("Should have resolved to the repository-less workstream; got: "
                    + response, response.contains("No FlowTree server"));
            assertEquals("No duplicate workstream should have been created", 1,
                    notifier.findWorkstreamsByBranch("feature/legacy").size());
        } finally {
            endpoint.stop();
        }
    }

    /**
     * An ambiguous branch is an error even with the creation flag set: two
     * workstreams already share the branch, and creating a third would make
     * the ambiguity permanent.
     */
    @Test(timeout = 10000)
    public void testApiSubmitCreateDoesNotResolveAmbiguity() throws Exception {
        SlackNotifier notifier = new SlackNotifier(null);
        Workstream wsCommon = new Workstream("C_COMMON", "#w-audio-prototypes");
        wsCommon.setDefaultBranch("feature/audio-prototypes");
        wsCommon.setRepoUrl("git@github.com:almostrealism/common.git");
        notifier.registerWorkstream(wsCommon);

        Workstream wsOther = new Workstream("C_OTHER", "#w-audio-prototypes-other");
        wsOther.setDefaultBranch("feature/audio-prototypes");
        wsOther.setRepoUrl("git@github.com:almostrealism/other.git");
        notifier.registerWorkstream(wsOther);

        FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);

        try {
            String response = postSubmit(endpoint.getListeningPort(),
                    "{\"prompt\":\"Do something\","
                    + "\"targetBranch\":\"feature/audio-prototypes\","
                    + "\"createWorkstreamIfMissing\":true}");

            assertTrue("Ambiguity should be reported, not resolved by creating; got: "
                    + response, response.contains("Ambiguous"));
            assertEquals("No third workstream should have been created", 2,
                    notifier.findWorkstreamsByBranch("feature/audio-prototypes").size());
        } finally {
            endpoint.stop();
        }
    }

    /** POST /api/workstreams with a branch ending in {@code /} is rejected as malformed. */
    @Test(timeout = 10000)
    public void testApiRegisterWorkstreamMalformedBranch() throws Exception {
        SlackNotifier notifier = new SlackNotifier(null);

        FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);

        try {
            int port = endpoint.getListeningPort();
            String body = "{\"defaultBranch\":\"feature/\","
                    + "\"baseBranch\":\"master\"}";

            HttpURLConnection conn = (HttpURLConnection) new URL(
                    "http://localhost:" + port + "/api/workstreams").openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");

            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }

            assertEquals(400, conn.getResponseCode());
            String error = new String(conn.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue("Error should mention malformed branch", error.contains("malformed"));
        } finally {
            endpoint.stop();
        }
    }

    /**
     * Tests that registerAndPersistWorkstream adds the workstream to both
     * the in-memory registry and the configuration model.
     */
    @Test(timeout = 10000)
    public void testRegisterAndPersistWorkstream() throws IOException {
        SlackNotifier notifier = new SlackNotifier(null);
        SlackListener listener = new SlackListener(notifier);

        String yaml = "workstreams:\n"
            + "  - channelId: \"C_EXISTING\"\n"
            + "    channelName: \"#existing\"\n"
            + "    defaultBranch: \"feature/existing\"\n";

        File tempFile = File.createTempFile("workstream-test", ".yaml");
        tempFile.deleteOnExit();
        Files.write(tempFile.toPath(), yaml.getBytes());

        WorkstreamConfig config = WorkstreamConfig.loadFromYaml(tempFile);
        config.ensureWorkstreamIds();
        listener.setWorkstreamConfig(config, tempFile);

        for (Workstream ws : config.toWorkstreams()) {
            listener.registerWorkstream(ws);
        }

        Workstream newWs = new Workstream(null, "w-new-project");
        newWs.setDefaultBranch("project/plan-test");
        newWs.setBaseBranch("master");
        newWs.setPlanningDocument("docs/plans/PLAN-test.md");

        listener.registerAndPersistWorkstream(newWs);

        Workstream found = notifier.findWorkstreamByBranch("project/plan-test");
        assertNotNull("New workstream should be registered", found);
        assertEquals("docs/plans/PLAN-test.md", found.getPlanningDocument());

        WorkstreamConfig reloaded = WorkstreamConfig.loadFromYaml(tempFile);
        assertEquals(2, reloaded.getWorkstreams().size());
    }
}
