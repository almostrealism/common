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
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import fi.iki.elonen.NanoHTTPD.IHTTPSession;
import io.flowtree.github.GitHubProxyHandler;
import io.flowtree.workstream.Workstream;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

/**
 * The workstream listing's pull-request enrichment on a repository with more
 * pull requests than one listing page holds, served by a local stub of
 * GitHub's list-pulls endpoint that honours {@code per_page},
 * {@code sort=updated&direction=desc} and the {@code head} filter.
 *
 * <p>The listing's {@link PullRequestStateCache} is shared by the process, so
 * every test lists a repository of its own and none can be answered from
 * another test's cache.</p>
 */
public class PullRequestStateCacheTest extends TestSuiteBase {

    /** JSON parser and builder for listing bodies. */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** The organisation every stubbed repository belongs to. */
    private static final String OWNER = "almostrealism";

    /** Seeded pull requests per repository, oldest update first. */
    private final Map<String, List<ObjectNode>> seeded = new ConcurrentHashMap<>();

    /** Head-filtered requests the stub received, per {@code owner/repo:branch}. */
    private final Map<String, AtomicInteger> headRequests = new ConcurrentHashMap<>();

    /** The stub GitHub server. */
    private HttpServer server;

    /** The client under test, pointed at {@link #server}. */
    private GitHubProxyHandler handler;

    /** Starts the stub server. */
    @Before
    public void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::serve);
        server.start();
        handler = new GitHubProxyHandler(Map.of(OWNER, "tok"),
                "http://127.0.0.1:" + server.getAddress().getPort());
    }

    /** Stops the stub server. */
    @After
    public void tearDown() {
        if (server != null) server.stop(0);
    }

    /**
     * A branch whose pull request merged long ago, beyond the first page of a
     * repository with more than 100 pull requests, reports that pull request
     * and the {@code merged} lifecycle rather than {@code prCount: 0} and
     * {@code idle}.
     */
    @Test(timeout = 30000)
    public void oldMergedBranchBeyondFirstPageReportsMerged() throws Exception {
        String repo = seedRepository("old-merged", 150);

        JsonNode row = single(list(repo, "feature/b-1"));

        assertEquals(1, row.path("prCount").asInt(-1));
        assertEquals("merged", row.path("lifecycle").asText());
        assertEquals("merged", row.path("pullRequestState").path("state").asText());
        assertEquals(1, row.path("pullRequestState").path("number").asInt());
    }

    /** An open pull request whose branch is outside the first page is found. */
    @Test(timeout = 30000)
    public void openPullRequestOutsideFirstPageIsFound() throws Exception {
        String repo = seedRepository("old-open", 150);

        JsonNode row = single(list(repo, "feature/b-2"));

        assertEquals(1, row.path("prCount").asInt(-1));
        assertEquals("open", row.path("pullRequestState").path("state").asText());
        assertEquals("active", row.path("lifecycle").asText());
    }

    /**
     * A branch the first page covers is answered from that page with no
     * head-filtered request, and a branch looked up once is not looked up
     * again by the next listing.
     */
    @Test(timeout = 30000)
    public void fallbackIsNotCalledForBranchesTheFirstPageCovers() throws Exception {
        String repo = seedRepository("covered", 150);

        JsonNode rows = list(repo, "feature/b-120", "feature/b-1");
        assertEquals(2, rows.size());
        assertEquals("merged", rowFor(rows, "feature/b-120").path("lifecycle").asText());
        assertEquals("merged", rowFor(rows, "feature/b-1").path("lifecycle").asText());
        assertEquals(0, headRequestCount(repo, "feature/b-120"));
        assertEquals(1, headRequestCount(repo, "feature/b-1"));

        list(repo, "feature/b-120", "feature/b-1");
        assertEquals(0, headRequestCount(repo, "feature/b-120"));
        assertEquals("a cached branch lookup is reused", 1, headRequestCount(repo, "feature/b-1"));
    }

    /**
     * On a repository whose whole history fits on the first page, a branch the
     * page does not mention has no pull request: it reports {@code prCount: 0}
     * and {@code idle} without any head-filtered request.
     */
    @Test(timeout = 30000)
    public void completeFirstPageAnswersAbsentBranchesWithoutFallback() throws Exception {
        String repo = seedRepository("small", 3);

        JsonNode row = single(list(repo, "feature/never-opened"));

        assertEquals(0, row.path("prCount").asInt(-1));
        assertFalse(row.has("pullRequestState"));
        assertEquals("idle", row.path("lifecycle").asText());
        assertEquals(0, headRequestCount(repo, "feature/never-opened"));
    }

    /**
     * Branch lookups beyond the per-listing budget are reported as unknown,
     * with no {@code prCount}, never as having no pull request; the next
     * listing looks them up.
     */
    @Test(timeout = 60000)
    public void branchesBeyondTheLookupBudgetAreUnknownNotIdle() throws Exception {
        int budget = PullRequestStateCache.MAX_BRANCH_LOOKUPS_PER_WARM;
        String repo = seedRepository("budget", budget + 101);
        String[] branches = new String[budget + 1];
        for (int i = 0; i < branches.length; i++) branches[i] = "feature/b-" + (i + 1);

        JsonNode first = list(repo, branches);
        int unknown = 0;
        for (JsonNode row : first) {
            if ("unknown".equals(row.path("lifecycle").asText())) {
                unknown++;
                assertFalse("an unknown row carries no prCount", row.has("prCount"));
            } else {
                assertEquals(1, row.path("prCount").asInt(-1));
            }
        }
        assertEquals(1, unknown);

        JsonNode second = list(repo, branches);
        for (JsonNode row : second) {
            assertEquals(1, row.path("prCount").asInt(-1));
        }
    }

    /**
     * Seeds {@code count} pull requests on a repository of their own, one per
     * branch {@code feature/b-<n>}, numbered and updated in order so that pull
     * request {@code count} is the most recently updated. Pull request 2 is
     * open; every other one is merged.
     *
     * @param name  distinguishes the repository from other tests'
     * @param count how many pull requests to seed
     * @return the repository's {@code owner/repo}
     */
    private String seedRepository(String name, int count) {
        String repo = OWNER + "/listing-" + name;
        List<ObjectNode> prs = new ArrayList<>();
        Instant base = Instant.parse("2026-01-01T00:00:00Z");
        for (int n = 1; n <= count; n++) {
            ObjectNode pr = MAPPER.createObjectNode();
            pr.put("number", n);
            pr.put("html_url", "https://github.com/" + repo + "/pull/" + n);
            pr.put("updated_at", base.plusSeconds(n * 3600L).toString());
            if (n == 2) {
                pr.put("state", "open");
                pr.putNull("merged_at");
            } else {
                pr.put("state", "closed");
                pr.put("merged_at", base.plusSeconds(n * 3600L).toString());
                pr.put("closed_at", base.plusSeconds(n * 3600L).toString());
            }
            ObjectNode head = pr.putObject("head");
            head.put("ref", "feature/b-" + n);
            head.putObject("repo").put("full_name", repo);
            prs.add(pr);
        }
        seeded.put(repo, prs);
        return repo;
    }

    /**
     * Lists one workstream per branch on {@code repo} with pull-request state
     * and lifecycle enrichment.
     *
     * @param repo     the {@code owner/repo} the workstreams live on
     * @param branches the workstreams' branches
     * @return the listing, parsed
     */
    private JsonNode list(String repo, String... branches) throws IOException {
        Map<String, Workstream> workstreams = new LinkedHashMap<>();
        for (int i = 0; i < branches.length; i++) {
            Workstream ws = new Workstream("ws-" + i, "C" + i, "channel-" + i);
            ws.setRepoUrl("https://github.com/" + repo + ".git");
            ws.setDefaultBranch(branches[i]);
            workstreams.put(ws.getWorkstreamId(), ws);
        }
        IHTTPSession session = session(Map.of(
                "includePullRequestState", "true", "includeLifecycle", "true"));
        return MAPPER.readTree(WorkstreamListing.toJson(session, workstreams, null, handler));
    }

    /** Returns the only row of {@code rows}. */
    private JsonNode single(JsonNode rows) {
        assertEquals(1, rows.size());
        return rows.get(0);
    }

    /** Returns the row of {@code rows} whose default branch is {@code branch}. */
    private JsonNode rowFor(JsonNode rows, String branch) {
        for (JsonNode row : rows) {
            if (branch.equals(row.path("defaultBranch").asText())) return row;
        }
        throw new AssertionError("no row for " + branch + " in " + rows);
    }

    /** Returns how many head-filtered requests the stub received for a branch. */
    private int headRequestCount(String repo, String branch) {
        AtomicInteger count = headRequests.get(repo + ":" + branch);
        return count == null ? 0 : count.get();
    }

    /**
     * Answers a list-pulls request: the head-filtered form returns that
     * branch's pull requests, and the repository-wide form returns the
     * {@code per_page} most recently updated.
     */
    private void serve(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String prefix = "/repos/";
        String suffix = "/pulls";
        if (!path.startsWith(prefix) || !path.endsWith(suffix)) {
            respond(exchange, 404, "{}");
            return;
        }
        String repo = path.substring(prefix.length(), path.length() - suffix.length());
        List<ObjectNode> prs = seeded.getOrDefault(repo, List.of());
        Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
        ArrayNode body = MAPPER.createArrayNode();
        String head = query.get("head");
        if (head != null) {
            String branch = head.substring(head.indexOf(':') + 1);
            headRequests.computeIfAbsent(repo + ":" + branch, k -> new AtomicInteger()).incrementAndGet();
            for (ObjectNode pr : prs) {
                if (branch.equals(pr.path("head").path("ref").asText())) body.add(pr);
            }
        } else {
            assertEquals("updated", query.get("sort"));
            assertEquals("desc", query.get("direction"));
            int perPage = Integer.parseInt(query.getOrDefault("per_page", "30"));
            for (int i = prs.size() - 1; i >= 0 && body.size() < perPage; i--) body.add(prs.get(i));
        }
        respond(exchange, 200, MAPPER.writeValueAsString(body));
    }

    /** Decodes a raw query string into its first value per name. */
    private static Map<String, String> query(String raw) {
        Map<String, String> params = new HashMap<>();
        if (raw == null) return params;
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq < 0) continue;
            params.putIfAbsent(pair.substring(0, eq),
                    URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
        }
        return params;
    }

    /** Writes a JSON response. */
    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    /** Builds a session whose only meaningful member is {@code getParameters()}. */
    private static IHTTPSession session(Map<String, String> params) {
        Map<String, List<String>> parameters = new HashMap<>();
        params.forEach((k, v) -> parameters.put(k, List.of(v)));
        return (IHTTPSession) Proxy.newProxyInstance(IHTTPSession.class.getClassLoader(),
                new Class<?>[] {IHTTPSession.class},
                (proxy, method, args) -> "getParameters".equals(method.getName()) ? parameters : null);
    }
}
