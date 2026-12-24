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
import fi.iki.elonen.NanoHTTPD.IHTTPSession;
import fi.iki.elonen.NanoHTTPD.Method;
import fi.iki.elonen.NanoHTTPD.Response;
import io.flowtree.JsonFieldExtractor;
import io.flowtree.slack.NotifierRegistry;
import io.flowtree.slack.SlackNotifier;
import io.flowtree.workstream.RegistrationLedger;
import io.flowtree.workstream.RegistrationLedger.Entry;
import io.flowtree.workstream.RegistrationLedger.Kind;
import io.flowtree.workstream.Workstream;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Clock;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Tests the owner's controls over the registration record: they refuse every
 * caller without the owner's secret (and everyone when none is configured),
 * each use is appended to the record, verdicts feed the violation count, and
 * the split audit reports a workstream registered beside the home of its work.
 */
public class RegistrationEndpointsTest extends TestSuiteBase {

    /** The owner's secret configured in these tests. */
    private static final String SECRET = "owner-secret-value";

    /** Builds a session answering only the method, path, headers and nothing else. */
    private static IHTTPSession session(Method method, String uri, Map<String, String> headers) {
        return (IHTTPSession) Proxy.newProxyInstance(IHTTPSession.class.getClassLoader(),
                new Class<?>[] { IHTTPSession.class }, (proxy, m, args) -> switch (m.getName()) {
                    case "getMethod" -> method;
                    case "getUri" -> uri;
                    case "getHeaders" -> headers;
                    default -> null;
                });
    }

    /** Reads a response body as JSON. */
    private static JsonNode json(Response response) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        response.getData().transferTo(out);
        return JsonFieldExtractor.MAPPER.readTree(out.toString(StandardCharsets.UTF_8));
    }

    /** Creates endpoints over {@code notifier} whose requests carry {@code body}. */
    private static RegistrationEndpoints endpoints(SlackNotifier notifier, String body, String secret) {
        return new RegistrationEndpoints(new NotifierRegistry(notifier, null), () -> null,
                new RequestBodyReader() {
                    @Override
                    public String read(IHTTPSession session) {
                        return body;
                    }
                }, () -> secret, Clock.systemUTC());
    }

    /** Without the owner's secret, no override or verdict is recorded. */
    @Test(timeout = 10000)
    public void ownerRoutesRefuseWithoutTheSecret() throws IOException {
        String body = "{\"repoUrl\":\"r\",\"branch\":\"ci/x\",\"reason\":\"separate CI work\"}";
        RegistrationEndpoints configured = endpoints(new SlackNotifier(null), body, SECRET);
        Response noHeader = configured.handleIfMatches(Method.POST, RegistrationEndpoints.PATH + "/override",
                session(Method.POST, "", Map.of()));
        assertEquals(Response.Status.FORBIDDEN, noHeader.getStatus());
        Response wrong = configured.handleIfMatches(Method.POST, RegistrationEndpoints.PATH + "/override",
                session(Method.POST, "", Map.of(RegistrationEndpoints.OWNER_SECRET_HEADER, "guess")));
        assertEquals(Response.Status.FORBIDDEN, wrong.getStatus());

        RegistrationEndpoints unconfigured = endpoints(new SlackNotifier(null), body, null);
        Response refused = unconfigured.handleIfMatches(Method.POST, RegistrationEndpoints.PATH + "/verdict",
                session(Method.POST, "", Map.of(RegistrationEndpoints.OWNER_SECRET_HEADER, "")));
        assertEquals(Response.Status.FORBIDDEN, refused.getStatus());
        assertTrue(configured.gate().ledger().entries().isEmpty());
        assertTrue(unconfigured.gate().ledger().entries().isEmpty());
    }

    /** With the secret, an override is recorded and becomes usable for exactly its branch. */
    @Test(timeout = 10000)
    public void ownerOverrideIsRecorded() throws IOException {
        String body = "{\"repoUrl\":\"r\",\"branch\":\"ci/x\",\"reason\":\"separate CI work\"}";
        RegistrationEndpoints endpoints = endpoints(new SlackNotifier(null), body, SECRET);
        Response response = endpoints.handleIfMatches(Method.POST, RegistrationEndpoints.PATH + "/override",
                session(Method.POST, "", Map.of(RegistrationEndpoints.OWNER_SECRET_HEADER, SECRET)));
        assertEquals(Response.Status.OK, response.getStatus());
        Entry override = endpoints.gate().ledger().unusedOverride("r", "ci/x");
        assertEquals("owner", override.caller());
        assertEquals("separate CI work", override.note());
        assertNull(endpoints.gate().ledger().unusedOverride("r", "ci/y"));
    }

    /** A verdict is appended and counted; the listing reports the count. */
    @Test(timeout = 10000)
    public void verdictsFeedTheViolationCount() throws IOException {
        String body = "{\"workstreamId\":\"ws-split\",\"verdict\":\"violation\",\"note\":\"split\"}";
        RegistrationEndpoints endpoints = endpoints(new SlackNotifier(null), body, SECRET);
        Response response = endpoints.handleIfMatches(Method.POST, RegistrationEndpoints.PATH + "/verdict",
                session(Method.POST, "", Map.of(RegistrationEndpoints.OWNER_SECRET_HEADER, SECRET)));
        assertEquals(1, json(response).path("judgedViolations").asInt());

        JsonNode listing = json(endpoints.handleIfMatches(Method.GET, RegistrationEndpoints.PATH,
                session(Method.GET, "", Map.of())));
        assertEquals(1, listing.path("judgedViolations").asInt());
        assertEquals("verdict", listing.path("entries").get(0).path("kind").asText());
    }

    /** No route edits or removes an entry: other methods and paths are not served here. */
    @Test(timeout = 10000)
    public void nothingEditsOrRemovesAnEntry() {
        RegistrationEndpoints endpoints = endpoints(new SlackNotifier(null), "{}", SECRET);
        Map<String, String> owner = Map.of(RegistrationEndpoints.OWNER_SECRET_HEADER, SECRET);
        assertNull(endpoints.handleIfMatches(Method.DELETE, RegistrationEndpoints.PATH, session(Method.DELETE, "", owner)));
        assertNull(endpoints.handleIfMatches(Method.PUT, RegistrationEndpoints.PATH, session(Method.PUT, "", owner)));
        assertNull(endpoints.handleIfMatches(Method.POST, RegistrationEndpoints.PATH + "/delete",
                session(Method.POST, "", owner)));
    }

    /**
     * The audit reports a workstream registered beside the home of its work,
     * with the justification it was registered on.
     */
    @Test(timeout = 10000)
    public void auditReportsASplitWithItsJustification() throws IOException {
        SlackNotifier notifier = new SlackNotifier(null);
        Workstream home = new Workstream(null, "#w-hpc");
        home.setDefaultBranch("project/hpc-design-enforcement");
        home.setRepoUrl("git@github.com:org/app.git");
        notifier.registerWorkstream(home);
        Workstream split = new Workstream(null, "#w-hpc-ci");
        split.setDefaultBranch("ci/hpc-enforcement-bootstrap");
        split.setRepoUrl("git@github.com:org/app.git");
        notifier.registerWorkstream(split);
        RegistrationEndpoints endpoints = endpoints(notifier, "{}", SECRET);
        File dir = Files.createTempDirectory("registrations").toFile();
        dir.deleteOnExit();
        endpoints.open(dir);
        String justification = home.getWorkstreamId() + " is a docs/plan branch and cannot carry ci/ changes.";
        endpoints.gate().ledger().append(Entry.of(Kind.CREATED).withCaller("ar-manager:orch")
                .withWorkstream(split.getWorkstreamId()).withText(justification, null));

        JsonNode audit = json(endpoints.handleIfMatches(Method.GET, RegistrationEndpoints.PATH + "/audit",
                session(Method.GET, "", Map.of())));
        JsonNode suspect = audit.path("suspects").get(0);
        assertEquals(split.getWorkstreamId(), suspect.path("workstreamId").asText());
        assertEquals(justification, suspect.path("justification").asText());
        assertEquals(home.getWorkstreamId(), suspect.path("related").get(0).path("workstreamId").asText());
        assertEquals(1, audit.path("suspects").size());
        assertTrue(new File(dir, RegistrationLedger.FILE_NAME).isFile());
    }
}
