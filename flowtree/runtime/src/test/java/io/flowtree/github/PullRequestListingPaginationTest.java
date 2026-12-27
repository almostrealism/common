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

package io.flowtree.github;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.flowtree.jobs.PullRequest;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

/**
 * Tests that {@link GitHubProxyHandler#listPullRequestsForBranch} reads every
 * page of a branch's pull requests rather than the first hundred.
 *
 * <p>A local stub serves GitHub's page-numbered list-pulls endpoint for a
 * branch with more pull requests than fit on one page, the open one last.</p>
 */
public class PullRequestListingPaginationTest extends TestSuiteBase {

    /** Reads the requested page number from a list-pulls query. */
    private static final Pattern PAGE = Pattern.compile("(?:^|&)page=(\\d+)");

    /** How many pull requests the stubbed branch has. */
    private static final int PULL_REQUESTS = 250;

    /** The stub GitHub API. */
    private HttpServer server;

    /** How many listing requests the stub answered. */
    private final AtomicInteger requests = new AtomicInteger();

    /** When set, the stub fails every request for this page number. */
    private volatile int failingPage;

    /**
     * Starts the stub.
     *
     * @throws IOException if the stub cannot be started
     */
    @Before
    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::answer);
        server.start();
    }

    /** Stops the stub. */
    @After
    public void stop() {
        if (server != null) server.stop(0);
    }

    /**
     * A branch with more than one page of pull requests is listed whole, and
     * the open pull request on the last page is found.
     */
    @Test(timeout = 30000)
    public void branchBeyondOnePageIsListedWhole() {
        GitHubProxyHandler handler = handler();

        List<PullRequest> prs = handler.listPullRequestsForBranch("example-org/example-repo", "feature/busy");

        assertNotNull(prs);
        assertEquals(PULL_REQUESTS, prs.size());
        assertEquals("one request per page", 3, requests.get());
        PullRequest open = handler.findOpenPullRequest("example-org/example-repo", "feature/busy");
        assertNotNull("the open pull request is on the last page", open);
        assertEquals(PULL_REQUESTS, open.number());
    }

    /**
     * A page that cannot be read makes the whole listing unknown rather than
     * a truncated one that looks complete.
     */
    @Test(timeout = 30000)
    public void unreadablePageIsNotReadAsTheEndOfTheListing() {
        failingPage = 2;

        assertNull(handler().listPullRequestsForBranch("example-org/example-repo", "feature/busy"));
    }

    /**
     * Builds a handler pointed at the stub.
     *
     * @return the handler
     */
    private GitHubProxyHandler handler() {
        return new GitHubProxyHandler(Map.of("example-org", "tok"),
                "http://127.0.0.1:" + server.getAddress().getPort());
    }

    /**
     * Answers one page of the listing: closed pull requests numbered from 1,
     * the last one open, {@code per_page} to a page.
     *
     * @param exchange the request
     * @throws IOException if the reply cannot be written
     */
    private void answer(HttpExchange exchange) throws IOException {
        requests.incrementAndGet();
        String query = exchange.getRequestURI().getRawQuery();
        Matcher matcher = PAGE.matcher(query == null ? "" : query);
        int page = matcher.find() ? Integer.parseInt(matcher.group(1)) : 1;
        if (page == failingPage) {
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
            return;
        }
        int size = GitHubProxyHandler.PULL_REQUEST_PAGE_SIZE;
        StringBuilder body = new StringBuilder("[");
        for (int n = (page - 1) * size + 1; n <= Math.min(page * size, PULL_REQUESTS); n++) {
            if (body.length() > 1) body.append(',');
            body.append("{\"number\":").append(n)
                    .append(",\"state\":\"").append(n == PULL_REQUESTS ? "open" : "closed")
                    .append("\",\"html_url\":\"http://x/pull/").append(n)
                    .append("\",\"head\":{\"ref\":\"feature/busy\"}}");
        }
        byte[] bytes = body.append(']').toString().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
