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
import io.flowtree.github.PullRequest;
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
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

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

    /**
     * Requests the stub received that did not ask for the most recently
     * updated pull requests first. The stub runs on the server's own thread,
     * where a failed assertion would not fail the test, so {@link #tearDown}
     * checks this list instead.
     */
    private final List<String> unsortedRequests = new CopyOnWriteArrayList<>();

    /**
     * Listings the stub holds back, keyed by {@code owner/repo} for a
     * repository-wide listing and by {@code owner/repo:branch} for a
     * head-filtered one: the answer is built from the pull requests seeded
     * when the request arrives and sent once the test releases it. Each is
     * held once.
     */
    private final Map<String, Hold> holds = new ConcurrentHashMap<>();

    /**
     * Repositories, by {@code owner/repo}, whose head-filtered requests the
     * stub answers with a server error, as GitHub does during an outage. The
     * request is still counted in {@link #headRequests}.
     */
    private final Set<String> failingHeads = ConcurrentHashMap.newKeySet();

    /**
     * Repositories, by {@code owner/repo}, whose repository-wide requests the
     * stub answers with a server error, as GitHub does during an outage.
     */
    private final Set<String> failingPages = ConcurrentHashMap.newKeySet();

    /**
     * Repositories, by {@code owner/repo}, whose repository-wide requests the
     * stub answers once and then fails with a server error, as when GitHub
     * goes down part way through a listing.
     */
    private final Set<String> failingRefetches = ConcurrentHashMap.newKeySet();

    /** Repository-wide requests received, by {@code owner/repo}. */
    private final Map<String, AtomicInteger> pageRequests = new ConcurrentHashMap<>();

    /**
     * A request the stub holds back until the test releases it.
     *
     * @param arrived counted down when the request reaches the stub
     * @param release the stub answers once this is counted down
     */
    private record Hold(CountDownLatch arrived, CountDownLatch release) { }

    /**
     * A clock the stub advances by one second for every request it receives,
     * standing in for GitHub's latency, or {@code null} for none.
     */
    private volatile AtomicLong requestClock;

    /** The stub GitHub server. */
    private HttpServer server;

    /** Serves the stub's requests concurrently, so a held request blocks no other. */
    private ExecutorService serverThreads;

    /** The client under test, pointed at {@link #server}. */
    private GitHubProxyHandler handler;

    /** Starts the stub server. */
    @Before
    public void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::serve);
        serverThreads = Executors.newCachedThreadPool();
        server.setExecutor(serverThreads);
        server.start();
        handler = new GitHubProxyHandler(Map.of(OWNER, "tok"),
                "http://127.0.0.1:" + server.getAddress().getPort());
    }

    /** Stops the stub server and fails the test if it received an unsorted request. */
    @After
    public void tearDown() {
        holds.values().forEach(hold -> hold.release().countDown());
        if (server != null) server.stop(0);
        if (serverThreads != null) serverThreads.shutdownNow();
        assertTrue("requests without sort=updated&direction=desc: " + unsortedRequests,
                unsortedRequests.isEmpty());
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
     * On a repository with more pull requests than the first page holds, every
     * listed branch is looked up by head, whether or not the page mentions it,
     * because the page need not show all of a branch's pull requests; a branch
     * looked up once is not looked up again by the next listing.
     */
    @Test(timeout = 30000)
    public void branchesOfAnIncompleteFirstPageAreLookedUpOnce() throws Exception {
        String repo = seedRepository("covered", 150);

        JsonNode rows = list(repo, "feature/b-120", "feature/b-1");
        assertEquals(2, rows.size());
        assertEquals("merged", rowFor(rows, "feature/b-120").path("lifecycle").asText());
        assertEquals(1, rowFor(rows, "feature/b-120").path("prCount").asInt(-1));
        assertEquals("merged", rowFor(rows, "feature/b-1").path("lifecycle").asText());
        assertEquals(1, headRequestCount(repo, "feature/b-120"));
        assertEquals(1, headRequestCount(repo, "feature/b-1"));

        list(repo, "feature/b-120", "feature/b-1");
        assertEquals("a cached branch lookup is reused", 1, headRequestCount(repo, "feature/b-120"));
        assertEquals("a cached branch lookup is reused", 1, headRequestCount(repo, "feature/b-1"));
    }

    /**
     * A branch whose recent pull request is on the first page but whose older
     * merged pull request is not reports both: {@code prCount: 2}, the recent
     * one's state, and the {@code merged} lifecycle the older one earns, rather
     * than the {@code abandoned} that the recent closed pull request alone
     * would give. The pull request on both listings is counted once.
     */
    @Test(timeout = 30000)
    public void olderPullRequestsOfABranchOnTheFirstPageAreCounted() throws Exception {
        String repo = seedRepository("history", 150);
        ObjectNode closed = pullRequest(repo, 700, "feature/b-1",
                Instant.parse("2027-01-01T00:00:00Z"), false);
        closed.putNull("merged_at");
        seeded.get(repo).add(closed);

        JsonNode row = single(list(repo, "feature/b-1"));

        assertEquals(2, row.path("prCount").asInt(-1));
        assertEquals(700, row.path("pullRequestState").path("number").asInt());
        assertEquals("closed", row.path("pullRequestState").path("state").asText());
        assertEquals("merged", row.path("lifecycle").asText());
        assertEquals(1, headRequestCount(repo, "feature/b-1"));
    }

    /**
     * GitHub's {@code head} filter names only the owner, so the head-filtered
     * lookup can return a pull request opened from another repository of the
     * same owner on a branch of the same name. That pull request is not the
     * branch's own and is neither counted nor allowed to make the row active.
     */
    @Test(timeout = 30000)
    public void branchLookupLeavesOutPullRequestsFromOtherRepositories() throws Exception {
        String repo = seedRepository("same-owner", 150);
        ObjectNode foreign = pullRequest(repo, 800, "feature/b-1",
                Instant.parse("2025-01-01T00:00:00Z"), true);
        ((ObjectNode) foreign.path("head").path("repo")).put("full_name", OWNER + "/elsewhere");
        seeded.get(repo).add(foreign);

        JsonNode row = single(list(repo, "feature/b-1"));

        assertEquals(1, row.path("prCount").asInt(-1));
        assertEquals(1, row.path("pullRequestState").path("number").asInt());
        assertEquals("merged", row.path("lifecycle").asText());
    }

    /**
     * On a repository whose whole history fits on the first page, the page
     * answers every branch without any head-filtered request: a branch it does
     * not mention has no pull request and reports {@code prCount: 0} and
     * {@code idle}, and a branch it mentions reports its pull requests.
     */
    @Test(timeout = 30000)
    public void completeFirstPageAnswersEveryBranchWithoutFallback() throws Exception {
        String repo = seedRepository("small", 3);

        JsonNode rows = list(repo, "feature/never-opened", "feature/b-2");

        JsonNode absent = rowFor(rows, "feature/never-opened");
        assertEquals(0, absent.path("prCount").asInt(-1));
        assertFalse(absent.has("pullRequestState"));
        assertEquals("idle", absent.path("lifecycle").asText());
        JsonNode covered = rowFor(rows, "feature/b-2");
        assertEquals(1, covered.path("prCount").asInt(-1));
        assertEquals("active", covered.path("lifecycle").asText());
        assertEquals(0, headRequestCount(repo, "feature/never-opened"));
        assertEquals(0, headRequestCount(repo, "feature/b-2"));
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
     * When a branch beyond the first page has several pull requests, the
     * reported state is that of the most recently updated one, as it is for a
     * branch the first page covers, even when an older pull request was
     * updated after a newer one closed.
     */
    @Test(timeout = 30000)
    public void branchLookupReportsTheMostRecentlyUpdatedPullRequest() throws Exception {
        String repo = seedRepository("reopened", 150);
        Instant reopened = Instant.parse("2025-06-01T00:00:00Z");
        List<ObjectNode> prs = seeded.get(repo);
        prs.removeIf(pr -> pr.path("number").asInt() == 1);
        prs.add(pullRequest(repo, 1, "feature/b-1", reopened, true));
        prs.add(pullRequest(repo, 500, "feature/b-1", reopened.minusSeconds(3600), false));

        JsonNode row = single(list(repo, "feature/b-1"));

        assertEquals(2, row.path("prCount").asInt(-1));
        assertEquals(1, row.path("pullRequestState").path("number").asInt());
        assertEquals("open", row.path("pullRequestState").path("state").asText());
        assertEquals("active", row.path("lifecycle").asText());
    }

    /**
     * Entries that have outlived their lifetime are discarded by the next
     * {@link PullRequestStateCache#warm}, including those of repositories and
     * branches that listing no longer mentions, while a branch lookup younger
     * than {@link PullRequestStateCache#BRANCH_TTL_MS} is kept and reused.
     */
    @Test(timeout = 30000)
    public void warmEvictsExpiredEntries() {
        String repo = seedRepository("evicted", 150);
        String other = seedRepository("evicted-other", 3);
        AtomicLong now = new AtomicLong(1_000_000L);
        PullRequestStateCache cache = new PullRequestStateCache(now::get);

        cache.warm(handler, List.of(workstream(repo, "feature/b-1")));
        assertEquals(1, cache.repositoryPageCount());
        assertEquals(1, cache.branchLookupCount());
        assertEquals(1, cache.pullRequests(repo, "feature/b-1").size());

        now.addAndGet(PullRequestStateCache.REPOSITORY_TTL_MS + 1);
        cache.warm(handler, List.of(workstream(other, "feature/b-1")));
        assertEquals("the expired page of the unlisted repository is dropped",
                1, cache.repositoryPageCount());
        assertEquals("a branch lookup within its lifetime is kept", 1, cache.branchLookupCount());

        cache.warm(handler, List.of(workstream(repo, "feature/b-1")));
        assertEquals(1, cache.pullRequests(repo, "feature/b-1").size());
        assertEquals("the kept lookup answers without a new request",
                1, headRequestCount(repo, "feature/b-1"));

        now.addAndGet(PullRequestStateCache.BRANCH_TTL_MS + 1);
        cache.warm(handler, List.of());
        assertEquals(0, cache.repositoryPageCount());
        assertEquals(0, cache.branchLookupCount());
        assertNull(cache.pullRequests(repo, "feature/b-1"));
    }

    /**
     * A branch lookup is used only while the repository page still holds every
     * pull request updated since the lookup. Once a pull request of the branch
     * changes and then enough other pull requests are updated to push it off
     * the page again, the lookup's older copy is not used; the branch is
     * looked up again and reports the pull request's current state.
     */
    @Test(timeout = 30000)
    public void branchLookupIsRetiredOnceAChangedPullRequestLeavesThePage() {
        String repo = seedRepository("left-page", 150);
        Instant base = Instant.parse("2026-01-01T00:00:00Z");
        List<ObjectNode> prs = seeded.get(repo);
        AtomicLong now = new AtomicLong(1_000_000L);
        PullRequestStateCache cache = new PullRequestStateCache(now::get);

        cache.warm(handler, List.of(workstream(repo, "feature/b-2")));
        assertTrue(new PullRequest(cache.pullRequests(repo, "feature/b-2").get(0)).isOpen());

        prs.removeIf(pr -> pr.path("number").asInt() == 2);
        prs.add(pullRequest(repo, 2, "feature/b-2", base.plusSeconds(200 * 3600L), false));
        now.addAndGet(PullRequestStateCache.REPOSITORY_TTL_MS + 1);
        cache.warm(handler, List.of(workstream(repo, "feature/b-2")));
        List<JsonNode> onPage = cache.pullRequests(repo, "feature/b-2");
        assertEquals(1, onPage.size());
        assertTrue("the page's copy supersedes the lookup's", new PullRequest(onPage.get(0)).isMerged());
        assertEquals("the page still reaches back to the lookup", 1, headRequestCount(repo, "feature/b-2"));

        for (int n = 151; n <= 250; n++) {
            prs.add(pullRequest(repo, n, "feature/c-" + n, base.plusSeconds((300L + n) * 3600L), false));
        }
        now.addAndGet(PullRequestStateCache.REPOSITORY_TTL_MS + 1);
        cache.warm(handler, List.of(workstream(repo, "feature/b-2")));
        List<JsonNode> afterLeaving = cache.pullRequests(repo, "feature/b-2");
        assertEquals("the branch is looked up again", 2, headRequestCount(repo, "feature/b-2"));
        assertEquals(1, afterLeaving.size());
        assertTrue("the stale open copy is not reported", new PullRequest(afterLeaving.get(0)).isMerged());
    }

    /**
     * Branch lookups that together outlast {@link PullRequestStateCache#REPOSITORY_TTL_MS}
     * leave the cache answering the listing that follows: every repository's
     * page, including that of a repository needing no lookup at all, and every
     * branch that was looked up, are known after {@link PullRequestStateCache#warm}
     * rather than reported as unknown because their pages expired mid-warm.
     */
    @Test(timeout = 60000)
    public void pagesThatExpireDuringBranchLookupsStillAnswer() {
        String complete = seedRepository("ttl-complete", 3);
        String busy = seedRepository("ttl-busy", 170);
        AtomicLong now = new AtomicLong(1_000_000L);
        requestClock = now;
        PullRequestStateCache cache = new PullRequestStateCache(now::get);
        List<Workstream> workstreams = new ArrayList<>();
        workstreams.add(workstream(complete, "feature/b-2"));
        for (int n = 1; n <= 70; n++) workstreams.add(workstream(busy, "feature/b-" + n));

        long started = now.get();
        cache.warm(handler, workstreams);
        assertTrue("the lookups outlast a page's lifetime",
                now.get() - started > PullRequestStateCache.REPOSITORY_TTL_MS);

        List<JsonNode> completeAnswer = cache.pullRequests(complete, "feature/b-2");
        assertTrue("the complete page still answers", completeAnswer != null);
        assertEquals(1, completeAnswer.size());
        for (int n = 1; n <= 70; n++) {
            String branch = "feature/b-" + n;
            assertEquals("each branch off the page is looked up once: " + branch,
                    1, headRequestCount(busy, branch));
            List<JsonNode> answer = cache.pullRequests(busy, branch);
            assertTrue("every branch answers: " + branch, answer != null);
            assertEquals(1, answer.size());
        }
    }

    /**
     * When a page goes stale during the branch lookups and GitHub then fails
     * to list it again, the rest of that repository's branches are not looked
     * up and the page is not asked for again branch by branch: one failed
     * re-fetch stops the repository, and {@link PullRequestStateCache#warm}
     * makes no closing attempt for it, so a listing during an outage waits on
     * at most one failed re-fetch per repository.
     */
    @Test(timeout = 60000)
    public void failedRefetchDuringBranchLookupsStopsTheRepository() {
        String busy = seedRepository("ttl-refetch-outage", 170);
        failingRefetches.add(busy);
        AtomicLong now = new AtomicLong(1_000_000L);
        requestClock = now;
        PullRequestStateCache cache = new PullRequestStateCache(now::get);
        List<Workstream> workstreams = new ArrayList<>();
        for (int n = 1; n <= 70; n++) workstreams.add(workstream(busy, "feature/b-" + n));

        cache.warm(handler, workstreams);

        assertEquals("the first page and one failed re-fetch, with no closing attempt",
                2, pageRequests.get(busy).get());
        assertEquals(1, headRequestCount(busy, "feature/b-1"));
        assertEquals("branches after the failed re-fetch are not looked up",
                0, headRequestCount(busy, "feature/b-70"));
        int lookedUp = 0;
        for (int n = 1; n <= 70; n++) lookedUp += headRequestCount(busy, "feature/b-" + n);
        assertTrue("the lookups stopped part way: " + lookedUp, lookedUp > 0 && lookedUp < 70);
        assertNull("a stale page answers nothing", cache.pullRequests(busy, "feature/b-1"));
    }

    /**
     * When two listings warm one cache at once, the repository page whose
     * response arrives last is not necessarily the newest: a slow response to
     * an earlier request describes GitHub as it was before. Such a page must
     * not replace the page a later listing requested, or a pull request that
     * merged in between is reported open again for the page's whole lifetime.
     */
    @Test(timeout = 30000)
    public void lateRepositoryPageDoesNotReplaceANewerOne() throws Exception {
        assertLatePageIsNotKept("late-page", 1_000L);
    }

    /**
     * A late repository page is not kept even when it and the newer page were
     * requested within the same millisecond, so the clock cannot tell them
     * apart; the order in which they were requested still does.
     */
    @Test(timeout = 30000)
    public void lateRepositoryPageRequestedInTheSameMillisecondIsNotKept() throws Exception {
        assertLatePageIsNotKept("late-page-same-ms", 0L);
    }

    /**
     * While a GitHub outage makes head-filtered lookups fail, one listing
     * issues one failed lookup per repository rather than one per branch, and
     * reports the branches it did not look up as unknown. Once GitHub answers
     * again, the next listing looks every branch up.
     */
    @Test(timeout = 30000)
    public void failedBranchLookupStopsTheRestOfTheRepositoryForThatListing() throws Exception {
        String repo = seedRepository("outage", 150);
        String[] branches = {"feature/b-1", "feature/b-3", "feature/b-4"};
        failingHeads.add(repo);

        JsonNode during = list(repo, branches);
        int requested = 0;
        for (String branch : branches) {
            requested += headRequestCount(repo, branch);
            assertEquals("unknown", rowFor(during, branch).path("lifecycle").asText());
            assertFalse(rowFor(during, branch).has("prCount"));
        }
        assertEquals("one failed lookup for the repository", 1, requested);

        failingHeads.remove(repo);
        JsonNode after = list(repo, branches);
        for (String branch : branches) {
            assertEquals(1, rowFor(after, branch).path("prCount").asInt(-1));
            assertEquals("merged", rowFor(after, branch).path("lifecycle").asText());
        }
    }

    /**
     * When GitHub fails the repository-wide listing, even a repository small
     * enough for one page reports its branches as unknown with no
     * {@code prCount}, never as {@code idle} with none, and no branch is looked
     * up by head. The failure is not cached: once GitHub answers again, the
     * next listing reports the branches' pull requests.
     */
    @Test(timeout = 30000)
    public void failedRepositoryPageReportsUnknownAndIsNotCached() throws Exception {
        String repo = seedRepository("page-outage", 3);
        String[] branches = {"feature/never-opened", "feature/b-2"};
        failingPages.add(repo);

        JsonNode during = list(repo, branches);
        for (String branch : branches) {
            assertEquals("unknown", rowFor(during, branch).path("lifecycle").asText());
            assertFalse(rowFor(during, branch).has("prCount"));
            assertFalse(rowFor(during, branch).has("pullRequestState"));
            assertEquals(0, headRequestCount(repo, branch));
        }

        failingPages.remove(repo);
        JsonNode after = list(repo, branches);
        assertEquals(0, rowFor(after, "feature/never-opened").path("prCount").asInt(-1));
        assertEquals("idle", rowFor(after, "feature/never-opened").path("lifecycle").asText());
        assertEquals(1, rowFor(after, "feature/b-2").path("prCount").asInt(-1));
        assertEquals("active", rowFor(after, "feature/b-2").path("lifecycle").asText());
    }

    /**
     * A warm that outlasts its deadline returns at the deadline, with the
     * branches looked up before it answered and the rest unknown, and goes on
     * in the background: once GitHub answers, the branches it was waiting for
     * are filled in without being looked up a second time.
     */
    @Test(timeout = 30000)
    public void warmReturnsAtItsDeadlineAndKeepsFillingTheCache() throws Exception {
        String repo = seedRepository("deadline-cache", 150);
        PullRequestStateCache cache = new PullRequestStateCache();
        Hold hold = new Hold(new CountDownLatch(1), new CountDownLatch(1));
        holds.put(repo + ":feature/b-3", hold);
        List<Workstream> workstreams = List.of(workstream(repo, "feature/b-1"),
                workstream(repo, "feature/b-3"), workstream(repo, "feature/b-4"));

        long started = System.nanoTime();
        boolean finished = cache.warmWithin(handler, workstreams, 2_000L);
        long waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertFalse("the held lookup keeps the warm from finishing", finished);
        assertTrue("the warm returned at its deadline: " + waitedMs + " ms", waitedMs < 10_000L);
        assertTrue(hold.arrived().await(10, TimeUnit.SECONDS));
        assertEquals(1, cache.pullRequests(repo, "feature/b-1").size());
        assertNull("not yet answered", cache.pullRequests(repo, "feature/b-3"));
        assertNull("not yet looked up", cache.pullRequests(repo, "feature/b-4"));

        hold.release().countDown();
        assertTrue("the next warm waits for the one still running",
                cache.warmWithin(handler, workstreams, 10_000L));
        for (String branch : List.of("feature/b-1", "feature/b-3", "feature/b-4")) {
            assertEquals(1, cache.pullRequests(repo, branch).size());
            assertEquals("looked up once: " + branch, 1, headRequestCount(repo, branch));
        }
    }

    /**
     * A listing whose enrichment reaches the caller's
     * {@code enrichmentDeadlineMs} is answered at that deadline: the rows
     * resolved so far carry their {@code prCount}, the others carry none and
     * the lifecycle {@code unknown}, never {@code prCount: 0} or {@code idle}.
     * The next listing reports every row.
     */
    @Test(timeout = 60000)
    public void listingAtItsDeadlineReportsUnresolvedRowsAsUnknown() throws Exception {
        String repo = seedRepository("deadline-listing", 150);
        Hold hold = new Hold(new CountDownLatch(1), new CountDownLatch(1));
        holds.put(repo + ":feature/b-3", hold);
        String[] branches = {"feature/b-1", "feature/b-3", "feature/b-4"};

        long started = System.nanoTime();
        JsonNode during = list(repo, Map.of("enrichmentDeadlineMs", "3000"), branches);
        long waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertTrue("answered at the deadline: " + waitedMs + " ms", waitedMs < 15_000L);
        assertEquals(3, during.size());
        assertEquals(1, rowFor(during, "feature/b-1").path("prCount").asInt(-1));
        for (String branch : List.of("feature/b-3", "feature/b-4")) {
            JsonNode row = rowFor(during, branch);
            assertFalse("an unresolved row has no prCount: " + branch, row.has("prCount"));
            assertFalse(row.has("pullRequestState"));
            assertEquals("unknown", row.path("lifecycle").asText());
        }

        hold.release().countDown();
        JsonNode after = list(repo, Map.of("enrichmentDeadlineMs", "20000"), branches);
        for (String branch : branches) {
            assertEquals(1, rowFor(after, branch).path("prCount").asInt(-1));
            assertEquals("merged", rowFor(after, branch).path("lifecycle").asText());
        }
    }

    /**
     * Warms one cache from two threads: the first listing's repository-wide
     * request is held at the stub while pull request 2 merges and a second
     * listing, {@code advanceMs} later, fetches the newer page. The held, older
     * response must not replace that page.
     *
     * @param name      distinguishes the repository from other tests'
     * @param advanceMs how far the clock moves between the two requests
     */
    private void assertLatePageIsNotKept(String name, long advanceMs) throws Exception {
        String repo = seedRepository(name, 3);
        AtomicLong now = new AtomicLong(1_000_000L);
        PullRequestStateCache cache = new PullRequestStateCache(now::get);
        Hold hold = new Hold(new CountDownLatch(1), new CountDownLatch(1));
        holds.put(repo, hold);

        Thread earlier = new Thread(() -> cache.warm(handler, List.of(workstream(repo, "feature/b-2"))));
        earlier.start();
        assertTrue("the earlier listing reaches GitHub", hold.arrived().await(10, TimeUnit.SECONDS));

        List<ObjectNode> prs = seeded.get(repo);
        prs.removeIf(pr -> pr.path("number").asInt() == 2);
        prs.add(pullRequest(repo, 2, "feature/b-2", Instant.parse("2026-02-01T00:00:00Z"), false));
        now.addAndGet(advanceMs);
        cache.warm(handler, List.of(workstream(repo, "feature/b-2")));
        assertTrue(new PullRequest(cache.pullRequests(repo, "feature/b-2").get(0)).isMerged());

        hold.release().countDown();
        earlier.join(10_000L);
        assertFalse("the earlier listing finishes", earlier.isAlive());
        List<JsonNode> kept = cache.pullRequests(repo, "feature/b-2");
        assertEquals(1, kept.size());
        assertTrue("the page requested later is kept", new PullRequest(kept.get(0)).isMerged());
    }

    /**
     * When two listings look up one branch at once, a slow response to the
     * earlier lookup must not replace the lookup a later listing took against
     * a newer page. The later lookup stays usable while the page reaches back
     * to its own, newer coverage time; were it replaced, the branch would be
     * looked up again as soon as the page stopped reaching back to the older one.
     */
    @Test(timeout = 30000)
    public void lateBranchLookupDoesNotReplaceANewerOne() throws Exception {
        String repo = seedRepository("late-lookup", 150);
        String branch = "feature/b-2";
        Instant base = Instant.parse("2026-01-01T00:00:00Z");
        List<ObjectNode> prs = seeded.get(repo);
        AtomicLong now = new AtomicLong(1_000_000L);
        PullRequestStateCache cache = new PullRequestStateCache(now::get);
        Hold hold = new Hold(new CountDownLatch(1), new CountDownLatch(1));
        holds.put(repo + ":" + branch, hold);

        Thread earlier = new Thread(() -> cache.warm(handler, List.of(workstream(repo, branch))));
        earlier.start();
        assertTrue("the earlier lookup reaches GitHub", hold.arrived().await(10, TimeUnit.SECONDS));

        for (int n = 151; n <= 160; n++) {
            prs.add(pullRequest(repo, n, "feature/c-" + n, base.plusSeconds(n * 3600L), false));
        }
        now.addAndGet(PullRequestStateCache.REPOSITORY_TTL_MS + 1);
        cache.warm(handler, List.of(workstream(repo, branch)));
        assertEquals(2, headRequestCount(repo, branch));

        hold.release().countDown();
        earlier.join(10_000L);
        assertFalse("the earlier listing finishes", earlier.isAlive());

        for (int n = 161; n <= 255; n++) {
            prs.add(pullRequest(repo, n, "feature/c-" + n, base.plusSeconds(n * 3600L), false));
        }
        now.addAndGet(PullRequestStateCache.REPOSITORY_TTL_MS + 1);
        cache.warm(handler, List.of(workstream(repo, branch)));
        assertEquals("the later lookup still answers", 2, headRequestCount(repo, branch));
        List<JsonNode> answered = cache.pullRequests(repo, branch);
        assertEquals(1, answered.size());
        assertTrue(new PullRequest(answered.get(0)).isOpen());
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
            prs.add(pullRequest(repo, n, "feature/b-" + n, base.plusSeconds(n * 3600L), n == 2));
        }
        seeded.put(repo, prs);
        return repo;
    }

    /**
     * Builds one pull request of {@code repo}, merged when it is not open.
     *
     * @param repo    the {@code owner/repo} it belongs to
     * @param number  its number, which also orders it by creation
     * @param branch  its head branch
     * @param updated when it was last updated, and merged when it is not open
     * @param open    whether it is open
     * @return the pull request as GitHub's list-pulls endpoint returns it
     */
    private static ObjectNode pullRequest(String repo, int number, String branch,
                                          Instant updated, boolean open) {
        ObjectNode pr = MAPPER.createObjectNode();
        pr.put("number", number);
        pr.put("html_url", "https://github.com/" + repo + "/pull/" + number);
        pr.put("updated_at", updated.toString());
        if (open) {
            pr.put("state", "open");
            pr.putNull("merged_at");
        } else {
            pr.put("state", "closed");
            pr.put("merged_at", updated.toString());
            pr.put("closed_at", updated.toString());
        }
        ObjectNode head = pr.putObject("head");
        head.put("ref", branch);
        head.putObject("repo").put("full_name", repo);
        return pr;
    }

    /**
     * Builds a workstream on {@code repo} whose default branch is {@code branch}.
     *
     * @param repo   the {@code owner/repo} it lives on
     * @param branch its default branch
     * @return the workstream
     */
    private static Workstream workstream(String repo, String branch) {
        Workstream ws = new Workstream("ws-" + branch, "C-" + branch, "channel-" + branch);
        ws.setRepoUrl("https://github.com/" + repo + ".git");
        ws.setDefaultBranch(branch);
        return ws;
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
        return list(repo, Map.of(), branches);
    }

    /**
     * Lists one workstream per branch on {@code repo} with pull-request state
     * and lifecycle enrichment and the further query parameters {@code extra}.
     *
     * @param repo     the {@code owner/repo} the workstreams live on
     * @param extra    further query parameters, such as {@code enrichmentDeadlineMs}
     * @param branches the workstreams' branches
     * @return the listing, parsed
     */
    private JsonNode list(String repo, Map<String, String> extra, String... branches) throws IOException {
        Map<String, Workstream> workstreams = new LinkedHashMap<>();
        for (int i = 0; i < branches.length; i++) {
            Workstream ws = new Workstream("ws-" + i, "C" + i, "channel-" + i);
            ws.setRepoUrl("https://github.com/" + repo + ".git");
            ws.setDefaultBranch(branches[i]);
            workstreams.put(ws.getWorkstreamId(), ws);
        }
        Map<String, String> params = new HashMap<>(extra);
        params.put("includePullRequestState", "true");
        params.put("includeLifecycle", "true");
        IHTTPSession session = session(params);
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
     * {@code per_page} most recently updated. Both honour
     * {@code sort=updated&direction=desc}; without it they fall back to
     * GitHub's default, newest created first, and the request is recorded in
     * {@link #unsortedRequests}.
     */
    private void serve(HttpExchange exchange) throws IOException {
        AtomicLong latency = requestClock;
        if (latency != null) latency.addAndGet(1_000L);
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
        List<ObjectNode> ordered = new ArrayList<>(prs);
        if ("updated".equals(query.get("sort")) && "desc".equals(query.get("direction"))) {
            ordered.sort(Comparator.comparing((ObjectNode pr) -> pr.path("updated_at").asText()).reversed());
        } else {
            unsortedRequests.add(exchange.getRequestURI().toString());
            ordered.sort(Comparator.comparingInt((ObjectNode pr) -> pr.path("number").asInt()).reversed());
        }
        ArrayNode body = MAPPER.createArrayNode();
        String head = query.get("head");
        String branch = head == null ? null : head.substring(head.indexOf(':') + 1);
        if (branch != null) {
            headRequests.computeIfAbsent(repo + ":" + branch, k -> new AtomicInteger()).incrementAndGet();
            if (failingHeads.contains(repo)) {
                respond(exchange, 502, "{\"message\":\"Server Error\"}");
                return;
            }
        } else {
            int received = pageRequests.computeIfAbsent(repo, k -> new AtomicInteger()).incrementAndGet();
            if (failingPages.contains(repo) || (received > 1 && failingRefetches.contains(repo))) {
                respond(exchange, 502, "{\"message\":\"Server Error\"}");
                return;
            }
        }
        int perPage = Integer.parseInt(query.getOrDefault("per_page", "30"));
        for (ObjectNode pr : ordered) {
            if (body.size() >= perPage) break;
            if (branch == null || branch.equals(pr.path("head").path("ref").asText())) body.add(pr);
        }
        String answer = MAPPER.writeValueAsString(body);
        Hold hold = holds.remove(branch == null ? repo : repo + ":" + branch);
        if (hold != null) {
            hold.arrived().countDown();
            try {
                hold.release().await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        respond(exchange, 200, answer);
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
