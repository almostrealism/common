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
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.flowtree.api.GitHubWebhookHandler.Delivery;
import io.flowtree.api.GitHubWebhookHandler.Outcome;
import io.flowtree.api.MergeArchiveOffer.Disposition;
import io.flowtree.controller.JobStatsStore;
import io.flowtree.controller.PendingJob;
import io.flowtree.github.GitHubProxyHandler;
import io.flowtree.github.GitHubWebhookSignature;
import io.flowtree.github.PullRequest;
import io.flowtree.jobs.JobCompletionEvent;
import io.flowtree.slack.NotifierRegistry;
import io.flowtree.slack.SlackNotifier;
import io.flowtree.tracker.TrackerService;
import io.flowtree.workstream.TrackerRoles;
import io.flowtree.workstream.Workstream;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Tests the archive offer {@link GitHubWebhookHandler} attaches to a merged
 * pull request's announcement: offered for an idle workstream with its linked
 * backlog tasks listed, deferred while a job is running or pending or while
 * another pull request on the branch is open or cannot be checked, and never
 * made for a standing, orchestrator or planner workstream.
 *
 * <p>Routing goes through a real {@link NotifierRegistry} over a
 * {@link SlackNotifier} without a bot token whose message callback records
 * what would have been posted; the tracker is a local HTTP stub.</p>
 */
public class MergeArchiveOfferTest extends TestSuiteBase {

    /** The webhook secret the tests sign with. */
    private static final String SECRET = "test-webhook-secret";

    /** The repository the workstream is registered for. */
    private static final String REPO = "https://github.com/example-org/example-repo.git";

    /** The branch the workstream is registered for. */
    private static final String BRANCH = "feature/example";

    /** The workstream id. */
    private static final String WORKSTREAM = "ws-example";

    /** Parses response bodies and tracker stub replies. */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** The JSON of each message the notifier would have posted. */
    private final List<String> posted = new ArrayList<>();

    /** The query strings the tracker stub received for {@code /v1/tasks}. */
    private final List<String> trackerQueries = new ArrayList<>();

    /** The HTTP status the tracker stub answers with. */
    private int trackerStatus = 200;

    /** The body the tracker stub answers {@code /v1/tasks} with. */
    private String trackerTasks = "{\"ok\":true,\"tasks\":[],\"total\":0}";

    /** How long the tracker stub waits before answering, in milliseconds. */
    private long trackerDelayMillis;

    /**
     * When positive, the tracker stub sends its reply one byte at a time with
     * this many milliseconds between bytes, each gap far shorter than any
     * per-read timeout.
     */
    private long trackerByteIntervalMillis;

    /**
     * The pull requests the GitHub stub lists for each {@code owner/repo}; a
     * repository mapped to {@code null} is one GitHub could not be asked about,
     * and a repository absent from the map has none.
     */
    private final Map<String, List<PullRequest>> branchPullRequests = new HashMap<>();

    /** The {@code owner/repo@branch} of each pull-request lookup the stub received. */
    private final List<String> pullRequestQueries = new ArrayList<>();

    /** How long the GitHub stub waits before answering, in milliseconds. */
    private long pullRequestDelayMillis;

    /** The registered workstream. */
    private Workstream workstream;

    /** The registry the handler routes through. */
    private NotifierRegistry registry;

    /** The handler under test. */
    private GitHubWebhookHandler handler;

    /** Stand-in for the tracker service. */
    private HttpServer tracker;

    /** The job store a test attached to the notifier, or {@code null}. */
    private JobStatsStore store;

    /** The temporary directory holding {@link #store}, or {@code null}. */
    private Path storeDir;

    /**
     * Registers one workstream, starts the tracker stub and builds the handler.
     *
     * @throws IOException if the tracker stub cannot be started
     */
    @Before
    public void setUp() throws IOException {
        tracker = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        tracker.createContext("/v1/tasks", this::answerTasks);
        tracker.start();

        SlackNotifier notifier = new SlackNotifier(null);
        notifier.setMessageCallback(posted::add);
        workstream = new Workstream(WORKSTREAM, "C0EXAMPLE", "#example");
        workstream.setDefaultBranch(BRANCH);
        workstream.setRepoUrl(REPO);
        notifier.registerWorkstream(workstream);
        registry = new NotifierRegistry(notifier, null);
        handler = new GitHubWebhookHandler(registry, new RequestBodyReader());
        handler.setSecret(SECRET);
        handler.setTracker(new TrackerService("http://127.0.0.1:" + tracker.getAddress().getPort(), null));
        handler.setPullRequests(this::listPullRequests);
    }

    /**
     * Stands in for GitHub's branch pull-request listing: answers from
     * {@link #branchPullRequests} after {@link #pullRequestDelayMillis}.
     *
     * @param ownerRepo the repository slug
     * @param branch    the head branch
     * @return the listed pull requests, or {@code null} when the repository is
     *         mapped to {@code null}
     */
    private List<PullRequest> listPullRequests(String ownerRepo, String branch) {
        pullRequestQueries.add(ownerRepo + "@" + branch);
        if (pullRequestDelayMillis > 0) {
            try {
                Thread.sleep(pullRequestDelayMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return branchPullRequests.containsKey(ownerRepo) ? branchPullRequests.get(ownerRepo) : List.of();
    }

    /**
     * Builds a pull request as GitHub's listing reports it.
     *
     * @param number the pull request number
     * @param state  {@code open}, {@code closed}, or {@code null} to omit the state
     * @param merged whether it merged
     * @return the pull request
     */
    private static PullRequest pullRequest(int number, String state, boolean merged) {
        ObjectNode json = MAPPER.createObjectNode();
        json.put("number", number);
        if (state != null) json.put("state", state);
        json.put("html_url", "https://github.com/example-org/example-repo/pull/" + number);
        if (merged) json.put("merged_at", "2026-01-01T00:00:00Z");
        else json.putNull("merged_at");
        return new PullRequest(json);
    }

    /**
     * Stops the tracker stub, and closes and deletes the job store when a
     * test opened one.
     *
     * @throws IOException if the store directory cannot be deleted
     */
    @After
    public void tearDown() throws IOException {
        if (tracker != null) tracker.stop(0);
        if (store != null) store.close();
        if (storeDir != null) {
            try (Stream<Path> paths = Files.walk(storeDir)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).collect(Collectors.toList())) {
                    Files.delete(path);
                }
            }
        }
    }

    /**
     * Opens a job store in a temporary directory and attaches it to the
     * notifier; {@link #tearDown()} closes and deletes it.
     *
     * @param opened the store to open, not yet initialized
     * @return the opened store
     */
    private <S extends JobStatsStore> S attachStore(S opened) {
        opened.initialize();
        store = opened;
        registry.primary().setStatsStore(opened);
        return opened;
    }

    /**
     * Returns the database path for a store in a fresh temporary directory.
     *
     * @return the database path
     * @throws IOException if the directory cannot be created
     */
    private String storePath() throws IOException {
        storeDir = Files.createTempDirectory("merge-offer-store");
        return storeDir.resolve("stats").toString();
    }

    /**
     * Answers {@code GET /v1/tasks} with {@link #trackerTasks}.
     *
     * @param exchange the request
     * @throws IOException if the reply cannot be written
     */
    private void answerTasks(HttpExchange exchange) throws IOException {
        trackerQueries.add(exchange.getRequestURI().getRawQuery());
        if (trackerDelayMillis > 0) {
            try {
                Thread.sleep(trackerDelayMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        byte[] reply = trackerTasks.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(trackerStatus, reply.length);
        try (OutputStream out = exchange.getResponseBody()) {
            if (trackerByteIntervalMillis <= 0) {
                out.write(reply);
                return;
            }
            for (byte b : reply) {
                out.write(b);
                out.flush();
                try {
                    Thread.sleep(trackerByteIntervalMillis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /**
     * Delivers a signed {@code pull_request.closed} for the workstream's branch.
     *
     * @param deliveryId the delivery identifier
     * @param merged     whether the pull request merged
     * @return the delivery
     */
    private Delivery deliverClosed(String deliveryId, boolean merged) {
        String json = "{\"action\":\"closed\",\"number\":42,"
                + "\"pull_request\":{\"number\":42,"
                + "\"html_url\":\"https://github.com/example-org/example-repo/pull/42\","
                + "\"title\":\"Add the example\",\"state\":\"closed\",\"merged\":" + merged + ","
                + "\"merged_at\":" + (merged ? "\"2026-01-01T00:00:00Z\"" : "null") + ","
                + "\"merged_by\":" + (merged ? "{\"login\":\"merger\"}" : "null") + ","
                + "\"head\":{\"ref\":\"" + BRANCH + "\",\"repo\":{\"clone_url\":\"" + REPO + "\"}},"
                + "\"base\":{\"ref\":\"master\"}},\"sender\":{\"login\":\"actor\"}}";
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        return handler.deliver("pull_request", deliveryId, new GitHubWebhookSignature(SECRET).sign(body), body);
    }

    /**
     * Reads the JSON body GitHub would receive for a delivery.
     *
     * @param delivery the delivery
     * @return the parsed response body
     * @throws IOException if the body cannot be read
     */
    private static JsonNode responseBody(Delivery delivery) throws IOException {
        try (InputStream in = delivery.toResponse().getData()) {
            return MAPPER.readTree(in.readAllBytes());
        }
    }

    /**
     * Merging an idle workstream's pull request offers to archive it, in the
     * merge announcement and in the response body.
     *
     * @throws IOException if the response body cannot be read
     */
    @Test(timeout = 30000)
    public void mergeOfIdleWorkstreamOffersArchive() throws IOException {
        Delivery delivery = deliverClosed("d-idle", true);

        assertEquals(Outcome.POSTED, delivery.outcome());
        assertEquals(Disposition.OFFERED, delivery.archiveOffer().disposition());
        assertEquals(1, posted.size());
        String message = posted.get(0);
        assertTrue(message, message.contains("merged into `master` by merger"));
        assertTrue(message, message.contains("/flowtree archive"));
        assertFalse(message, message.contains("backlog"));
        assertFalse(workstream.isArchived());

        JsonNode offer = responseBody(delivery).path("archiveOffer");
        assertEquals("offered", offer.path("disposition").asText());
        assertEquals(WORKSTREAM, offer.path("workstreamId").asText());
        assertEquals(1, trackerQueries.size());
        String query = trackerQueries.get(0);
        assertTrue(query, query.contains("workstream_id=" + WORKSTREAM));
        assertTrue(query, query.contains("stage=backlog"));
        assertTrue(query, query.contains("status=open"));
    }

    /** A job accepted but not yet started defers the offer and names the job. */
    @Test(timeout = 30000)
    public void mergeWithPendingJobDefersOffer() {
        registry.primary().onJobSubmitted(WORKSTREAM,
                new JobCompletionEvent("job-pending", JobCompletionEvent.Status.SUBMITTED, "pending work"));
        posted.clear();

        Delivery delivery = deliverClosed("d-pending", true);

        assertEquals(Outcome.POSTED, delivery.outcome());
        MergeArchiveOffer offer = delivery.archiveOffer();
        assertEquals(Disposition.DEFERRED, offer.disposition());
        assertEquals(List.of("job-pending"), offer.inFlightJobIds());
        String message = posted.get(0);
        assertTrue(message, message.contains("Not offering to archive"));
        assertTrue(message, message.contains("`job-pending`"));
        assertFalse(message, message.contains("/flowtree archive"));
        assertTrue(trackerQueries.isEmpty());
        assertFalse(workstream.isArchived());
    }

    /** A running job defers the offer just as a pending one does. */
    @Test(timeout = 30000)
    public void mergeWithRunningJobDefersOffer() {
        registry.primary().onJobStarted(WORKSTREAM, JobCompletionEvent.started("job-running", "running work"));
        posted.clear();

        Delivery delivery = deliverClosed("d-running", true);

        assertEquals(Disposition.DEFERRED, delivery.archiveOffer().disposition());
        assertEquals(List.of("job-running"), delivery.archiveOffer().inFlightJobIds());
    }

    /** A finished job does not stand in the way of the offer. */
    @Test(timeout = 30000)
    public void mergeAfterJobFinishedOffersArchive() {
        registry.primary().onJobStarted(WORKSTREAM, JobCompletionEvent.started("job-done", "work"));
        registry.primary().onJobCompleted(WORKSTREAM, JobCompletionEvent.success("job-done", "work"));
        posted.clear();

        assertEquals(Disposition.OFFERED, deliverClosed("d-done", true).archiveOffer().disposition());
    }

    /**
     * Standing and orchestrator workstreams are never offered for archival;
     * the merge is still announced, with nothing added.
     *
     * @throws IOException if the response body cannot be read
     */
    @Test(timeout = 30000)
    public void standingAndOrchestratorWorkstreamsAreSkipped() throws IOException {
        workstream.setKind("standing");
        Delivery standing = deliverClosed("d-standing", true);
        assertEquals(Outcome.POSTED, standing.outcome());
        assertEquals(Disposition.NOT_ELIGIBLE, standing.archiveOffer().disposition());
        assertEquals("not_eligible", responseBody(standing).path("archiveOffer").path("disposition").asText());

        workstream.setKind("orchestrator");
        assertEquals(Disposition.NOT_ELIGIBLE, deliverClosed("d-orchestrator", true).archiveOffer().disposition());

        assertEquals(2, posted.size());
        for (String message : posted) {
            assertTrue(message, message.contains("merged into `master` by merger"));
            assertFalse(message, message.contains("archive"));
        }
        assertTrue(trackerQueries.isEmpty());
    }

    /** A workstream holding the planner tracker role is never offered for archival. */
    @Test(timeout = 30000)
    public void plannerWorkstreamIsSkipped() {
        workstream.setTrackerCapabilities(List.of(TrackerRoles.PLANNER));

        Delivery delivery = deliverClosed("d-planner", true);

        assertEquals(Disposition.NOT_ELIGIBLE, delivery.archiveOffer().disposition());
        assertFalse(posted.get(0), posted.get(0).contains("archive"));
        assertTrue(trackerQueries.isEmpty());
    }

    /**
     * The open backlog tasks still linked to the workstream are listed in the
     * offer, with contributor-controlled titles escaped.
     *
     * @throws IOException if the response body cannot be read
     */
    @Test(timeout = 30000)
    public void linkedBacklogTasksAppearInOffer() throws IOException {
        trackerTasks = "{\"ok\":true,\"total\":2,\"tasks\":["
                + "{\"id\":\"task-a\",\"title\":\"Follow up on <!channel> & more\",\"stage\":\"backlog\"},"
                + "{\"id\":\"task-b\",\"title\":\"Second idea\",\"stage\":\"backlog\"}]}";

        Delivery delivery = deliverClosed("d-backlog", true);

        MergeArchiveOffer offer = delivery.archiveOffer();
        assertEquals(Disposition.OFFERED, offer.disposition());
        assertEquals(List.of(new TrackerService.TaskHeadline("task-a", "Follow up on <!channel> & more"),
                new TrackerService.TaskHeadline("task-b", "Second idea")), offer.linkedBacklog());
        String message = posted.get(0);
        assertTrue(message, message.contains("close or unlink each"));
        assertTrue(message, message.contains("Follow up on &lt;!channel&gt; &amp; more (`task-a`)"));
        assertTrue(message, message.contains("Second idea (`task-b`)"));
        assertFalse(message, message.contains("<!channel>"));

        JsonNode tasks = responseBody(delivery).path("archiveOffer").path("linkedBacklogTasks");
        assertEquals(2, tasks.size());
        assertEquals("task-a", tasks.get(0).path("id").asText());
    }

    /** A tracker that refuses still leaves the offer made, saying the tasks could not be listed. */
    @Test(timeout = 30000)
    public void trackerFailureStillOffers() {
        trackerStatus = 500;
        trackerTasks = "{\"ok\":false}";

        MergeArchiveOffer offer = deliverClosed("d-tracker-down", true).archiveOffer();

        assertEquals(Disposition.OFFERED, offer.disposition());
        assertTrue(offer.backlogError(), offer.backlogError().contains("HTTP 500"));
        assertTrue(posted.get(0), posted.get(0).contains("could not be listed"));
    }

    /**
     * The webhook response, which GitHub keeps in its delivery log, reports a
     * failed backlog listing with a fixed description and never echoes the
     * tracker's error body; the offer itself still carries the full message.
     *
     * @throws IOException if the response body cannot be read
     */
    @Test(timeout = 30000)
    public void trackerErrorBodyIsNotEchoedInResponse() throws IOException {
        trackerStatus = 500;
        trackerTasks = "internal-detail: tracker database unavailable";

        Delivery delivery = deliverClosed("d-tracker-body", true);

        assertTrue(delivery.archiveOffer().backlogError(),
                delivery.archiveOffer().backlogError().contains("internal-detail"));
        String body = responseBody(delivery).toString();
        assertFalse(body, body.contains("internal-detail"));
        assertFalse(body, body.contains("HTTP 500"));
        assertEquals(MergeArchiveOffer.BACKLOG_ERROR_SUMMARY,
                responseBody(delivery).path("archiveOffer").path("linkedBacklogError").asText());
    }

    /**
     * An offer whose backlog was listed carries no error field in its JSON form.
     *
     * @throws IOException if the response body cannot be read
     */
    @Test(timeout = 30000)
    public void listedBacklogCarriesNoErrorInResponse() throws IOException {
        Delivery delivery = deliverClosed("d-tracker-ok", true);

        assertNull(delivery.archiveOffer().backlogError());
        assertTrue(responseBody(delivery).path("archiveOffer").path("linkedBacklogError").isMissingNode());
    }

    /** A pull request closed without merging carries no offer. */
    @Test(timeout = 30000)
    public void closeWithoutMergeMakesNoOffer() {
        Delivery delivery = deliverClosed("d-closed", false);

        assertEquals(Outcome.POSTED, delivery.outcome());
        assertNull(delivery.archiveOffer());
        assertFalse(posted.get(0), posted.get(0).contains("archive"));
    }

    /**
     * When more backlog tasks are linked than the tracker's first page holds,
     * the offer lists the page and says how many it left out.
     *
     * @throws IOException if the response body cannot be read
     */
    @Test(timeout = 30000)
    public void truncatedBacklogSaysHowManyWereLeftOut() throws IOException {
        trackerTasks = "{\"ok\":true,\"total\":250,\"tasks\":["
                + "{\"id\":\"task-a\",\"title\":\"First\"},"
                + "{\"id\":\"task-b\",\"title\":\"Second\"}]}";

        Delivery delivery = deliverClosed("d-truncated", true);

        MergeArchiveOffer offer = delivery.archiveOffer();
        assertEquals(2, offer.linkedBacklog().size());
        assertEquals(248, offer.backlogOmitted());
        String message = posted.get(0);
        assertTrue(message, message.contains("First (`task-a`)"));
        assertTrue(message, message.contains("and 248 more"));
        assertTrue(trackerQueries.get(0), trackerQueries.get(0).contains("limit=200"));
        assertEquals(248, responseBody(delivery).path("archiveOffer").path("linkedBacklogOmitted").asInt());
    }

    /**
     * A tracker reporting no more tasks than it returned leaves nothing out,
     * and the response carries no omitted count.
     *
     * @throws IOException if the response body cannot be read
     */
    @Test(timeout = 30000)
    public void completeBacklogOmitsNothing() throws IOException {
        trackerTasks = "{\"ok\":true,\"total\":1,\"tasks\":[{\"id\":\"task-a\",\"title\":\"Only\"}]}";

        Delivery delivery = deliverClosed("d-complete", true);

        assertEquals(0, delivery.archiveOffer().backlogOmitted());
        assertFalse(posted.get(0), posted.get(0).contains("more"));
        assertTrue(responseBody(delivery).path("archiveOffer").path("linkedBacklogOmitted").isMissingNode());
    }

    /**
     * A tracker slower than the lookup's deadline does not hold the webhook
     * reply past GitHub's ten-second delivery window: the lookup gives up, and
     * the offer is still made, saying the tasks could not be listed.
     */
    @Test(timeout = 30000)
    public void slowTrackerDoesNotHoldTheDelivery() {
        trackerDelayMillis = 8000;

        long start = System.nanoTime();
        Delivery delivery = deliverClosed("d-slow", true);
        long elapsedMillis = (System.nanoTime() - start) / 1_000_000;

        assertEquals(Outcome.POSTED, delivery.outcome());
        assertEquals(Disposition.OFFERED, delivery.archiveOffer().disposition());
        assertTrue("delivery took " + elapsedMillis + "ms", elapsedMillis < 6000);
        assertTrue(String.valueOf(delivery.archiveOffer().backlogError()),
                delivery.archiveOffer().backlogError() != null);
        assertTrue(posted.get(0), posted.get(0).contains("could not be listed"));
    }

    /**
     * A tracker that answers at once but then sends its reply a byte at a time
     * cannot hold the webhook reply either: the lookup's two-second bound is a
     * deadline for the whole exchange, not a timeout on each read. The stub's
     * full reply would take about ten seconds to arrive.
     */
    @Test(timeout = 30000)
    public void tricklingTrackerDoesNotHoldTheDelivery() {
        trackerByteIntervalMillis = 300;

        long start = System.nanoTime();
        Delivery delivery = deliverClosed("d-trickle", true);
        long elapsedMillis = (System.nanoTime() - start) / 1_000_000;

        assertEquals(Outcome.POSTED, delivery.outcome());
        assertEquals(Disposition.OFFERED, delivery.archiveOffer().disposition());
        assertTrue("delivery took " + elapsedMillis + "ms", elapsedMillis < 6000);
        assertTrue(String.valueOf(delivery.archiveOffer().backlogError()),
                delivery.archiveOffer().backlogError() != null);
        assertTrue(posted.get(0), posted.get(0).contains("could not be listed"));
    }

    /**
     * A job accepted long ago and still pending defers the offer even when
     * more than a recent-history window of newer jobs has finished since: the
     * job store is asked for every in-flight job, not only the recent ones.
     *
     * @throws IOException if the temporary store directory cannot be created
     */
    @Test(timeout = 60000)
    public void oldPendingJobBeyondHistoryWindowDefersOffer() throws IOException {
        JobStatsStore jobs = attachStore(new JobStatsStore(storePath()));
        Instant base = Instant.now().minusSeconds(3600);
        jobs.recordJobSubmitted("job-old", WORKSTREAM, "old work", null, null, base, null, null);
        for (int i = 0; i < 110; i++) {
            String id = "job-" + i;
            jobs.recordJobStarted(id, WORKSTREAM, "work", base.plusSeconds(60 + i));
            jobs.recordJobCompleted(WORKSTREAM, JobCompletionEvent.success(id, "work"));
        }
        assertFalse(jobs.getRecentJobs(WORKSTREAM, 100).stream()
                .anyMatch(e -> "job-old".equals(e.getJobId())));

        MergeArchiveOffer offer = deliverClosed("d-old-pending", true).archiveOffer();

        assertEquals(Disposition.DEFERRED, offer.disposition());
        assertEquals(List.of("job-old"), offer.inFlightJobIds());
    }

    /**
     * A submission announced to the notifier but never written to the store
     * (the Slack and shell-command paths) still defers the offer when a store
     * is configured.
     *
     * @throws IOException if the store directory cannot be created
     */
    @Test(timeout = 30000)
    public void submissionMissingFromStoreDefersOffer() throws IOException {
        JobStatsStore jobs = attachStore(new JobStatsStore(storePath()));
        registry.primary().onJobSubmitted(WORKSTREAM, JobCompletionEvent.started("job-slack", "slack work"));
        assertNull(jobs.getJob("job-slack"));
        posted.clear();

        MergeArchiveOffer offer = deliverClosed("d-unpersisted", true).archiveOffer();

        assertEquals(Disposition.DEFERRED, offer.disposition());
        assertEquals(List.of("job-slack"), offer.inFlightJobIds());
        assertTrue(posted.get(0), posted.get(0).contains("`job-slack`"));
    }

    /**
     * A job the notifier still remembers as running, but which the store
     * records as finished, does not defer the offer.
     *
     * @throws IOException if the store directory cannot be created
     */
    @Test(timeout = 30000)
    public void jobFinishedInStoreDoesNotDeferOffer() throws IOException {
        JobStatsStore jobs = attachStore(new JobStatsStore(storePath()));
        jobs.recordJobStarted("job-elsewhere", WORKSTREAM, "work", Instant.now().minusSeconds(60));
        registry.primary().onJobStarted(WORKSTREAM, JobCompletionEvent.started("job-elsewhere", "work"));
        jobs.recordJobCompleted(WORKSTREAM, JobCompletionEvent.success("job-elsewhere", "work"));

        MergeArchiveOffer offer = deliverClosed("d-finished-elsewhere", true).archiveOffer();

        assertEquals(Disposition.OFFERED, offer.disposition());
        assertTrue(offer.inFlightJobIds().isEmpty());
    }

    /**
     * A job known to both the store and the notifier is named once.
     *
     * @throws IOException if the store directory cannot be created
     */
    @Test(timeout = 30000)
    public void jobKnownToStoreAndNotifierIsNamedOnce() throws IOException {
        JobStatsStore jobs = attachStore(new JobStatsStore(storePath()));
        jobs.recordJobSubmitted("job-both", WORKSTREAM, "work", null, null, Instant.now().minusSeconds(60), null, null);
        registry.primary().onJobSubmitted(WORKSTREAM,
                new JobCompletionEvent("job-both", JobCompletionEvent.Status.SUBMITTED, "work"));

        assertEquals(List.of("job-both"), deliverClosed("d-both", true).archiveOffer().inFlightJobIds());
    }

    /**
     * A job that starts between the store's pending and active queries is
     * returned by both of them, and is still named only once.
     *
     * @throws IOException if the store directory cannot be created
     */
    @Test(timeout = 30000)
    public void jobStartingBetweenStoreQueriesIsNamedOnce() throws IOException {
        JobStatsStore jobs = attachStore(new StartsAfterPendingQuery(storePath()));
        jobs.recordJobSubmitted("job-moving", WORKSTREAM, "work", null, null, Instant.now().minusSeconds(60), null, null);

        MergeArchiveOffer offer = deliverClosed("d-moving", true).archiveOffer();

        assertEquals(Disposition.DEFERRED, offer.disposition());
        assertEquals(List.of("job-moving"), offer.inFlightJobIds());
    }

    /**
     * A tracker that answers 200 with an empty body, or with JSON that has no
     * {@code tasks} array, is reported as a failed listing rather than read
     * as a workstream with no linked backlog tasks.
     */
    @Test(timeout = 30000)
    public void trackerReplyWithoutTasksIsReportedNotReadAsEmpty() {
        trackerTasks = "";
        MergeArchiveOffer empty = deliverClosed("d-empty-reply", true).archiveOffer();
        assertEquals(Disposition.OFFERED, empty.disposition());
        assertNotNull(empty.backlogError());
        assertTrue(empty.backlogError(), empty.backlogError().contains("no tasks array"));
        assertTrue(posted.get(0), posted.get(0).contains("could not be listed"));

        trackerTasks = "{\"ok\":true,\"total\":3}";
        MergeArchiveOffer noArray = deliverClosed("d-no-array", true).archiveOffer();
        assertTrue(noArray.backlogError(), noArray.backlogError().contains("no tasks array"));
        assertTrue(noArray.linkedBacklog().isEmpty());

        trackerTasks = "{\"ok\":true,\"total\":0,\"tasks\":[]}";
        assertNull(deliverClosed("d-empty-array", true).archiveOffer().backlogError());
    }

    /**
     * Task and job identifiers are escaped in the announcement like titles
     * are, so an identifier cannot inject a Slack mention or link.
     */
    @Test(timeout = 30000)
    public void identifiersAreEscapedInAnnouncement() {
        trackerTasks = "{\"ok\":true,\"total\":1,\"tasks\":[{\"id\":\"<!here>&x\",\"title\":\"t\"}]}";
        deliverClosed("d-task-id", true);
        assertTrue(posted.get(0), posted.get(0).contains("(`&lt;!here&gt;&amp;x`)"));
        assertFalse(posted.get(0), posted.get(0).contains("<!here>"));

        registry.primary().onJobStarted(WORKSTREAM, JobCompletionEvent.started("<!channel>", "work"));
        posted.clear();
        deliverClosed("d-job-id", true);
        assertTrue(posted.get(0), posted.get(0).contains("`&lt;!channel&gt;`"));
        assertFalse(posted.get(0), posted.get(0).contains("<!channel>"));
    }

    /**
     * A job store that throws while the offer is decided does not lose the
     * merge announcement: it is posted without an offer, and the delivery is
     * not left claimed.
     *
     * @throws IOException if the store directory cannot be created
     */
    @Test(timeout = 30000)
    public void failingJobStoreStillAnnouncesMerge() throws IOException {
        attachStore(new FailsPendingQuery(storePath()));

        Delivery delivery = deliverClosed("d-store-fails", true);

        assertEquals(Outcome.POSTED, delivery.outcome());
        assertNull(delivery.archiveOffer());
        assertEquals(1, posted.size());
        assertTrue(posted.get(0), posted.get(0).contains("merged into `master` by merger"));
        assertFalse(posted.get(0), posted.get(0).contains("archive"));
        assertEquals(Outcome.DUPLICATE, deliverClosed("d-store-fails", true).outcome());
    }

    /**
     * A job store that cannot answer (closed here, as after a failed open)
     * leaves the job state unknown, so archiving is not offered: a failed
     * query is never read as a workstream with no job running.
     *
     * @throws IOException if the store directory cannot be created
     */
    @Test(timeout = 30000)
    public void unreadableJobStoreDoesNotOfferArchive() throws IOException {
        attachStore(new JobStatsStore(storePath())).close();

        Delivery delivery = deliverClosed("d-store-closed", true);

        assertEquals(Outcome.POSTED, delivery.outcome());
        MergeArchiveOffer offer = delivery.archiveOffer();
        assertTrue(String.valueOf(offer), offer == null || offer.disposition() != Disposition.OFFERED);
        assertFalse(posted.get(0), posted.get(0).contains("Archive it with"));
    }

    /**
     * Another pull request still open on the workstream's branch (here one
     * targeting a different base) defers the offer and names it; the tracker is
     * not asked for backlog tasks.
     *
     * @throws IOException if the response body cannot be read
     */
    @Test(timeout = 30000)
    public void openPullRequestOnBranchDefersOffer() throws IOException {
        branchPullRequests.put("example-org/example-repo",
                List.of(pullRequest(43, "open", false), pullRequest(42, "closed", true)));

        Delivery delivery = deliverClosed("d-open-pr", true);

        assertEquals(Outcome.POSTED, delivery.outcome());
        MergeArchiveOffer offer = delivery.archiveOffer();
        assertEquals(Disposition.DEFERRED, offer.disposition());
        assertEquals(1, offer.openPullRequests().size());
        assertEquals(43, offer.openPullRequests().get(0).number());
        assertEquals(List.of("example-org/example-repo@" + BRANCH), pullRequestQueries);
        String message = posted.get(0);
        assertTrue(message, message.contains("Not offering to archive"));
        assertTrue(message, message.contains("PR #43"));
        assertFalse(message, message.contains("/flowtree archive"));
        assertTrue(trackerQueries.isEmpty());
        JsonNode prs = responseBody(delivery).path("archiveOffer").path("openPullRequests");
        assertEquals(1, prs.size());
        assertEquals(43, prs.get(0).path("number").asInt());
        assertFalse(workstream.isArchived());
    }

    /** Merged and closed pull requests on the branch do not stand in the way of the offer. */
    @Test(timeout = 30000)
    public void finishedPullRequestsOnBranchStillOffer() {
        branchPullRequests.put("example-org/example-repo",
                List.of(pullRequest(42, "closed", true), pullRequest(40, "closed", false)));

        MergeArchiveOffer offer = deliverClosed("d-finished-prs", true).archiveOffer();

        assertEquals(Disposition.OFFERED, offer.disposition());
        assertTrue(offer.openPullRequests().isEmpty());
    }

    /**
     * A pull request open on the branch in a dependent repository the
     * workstream carries its branch into defers the offer as one in the
     * primary repository does.
     */
    @Test(timeout = 30000)
    public void openPullRequestInDependentRepositoryDefersOffer() {
        workstream.setDependentRepos(List.of("git@github.com:example-org/companion.git"));
        branchPullRequests.put("example-org/companion", List.of(pullRequest(7, "open", false)));

        MergeArchiveOffer offer = deliverClosed("d-dependent-open", true).archiveOffer();

        assertEquals(Disposition.DEFERRED, offer.disposition());
        assertEquals(7, offer.openPullRequests().get(0).number());
        assertTrue(pullRequestQueries.toString(), pullRequestQueries.contains("example-org/companion@" + BRANCH));
    }

    /**
     * When GitHub cannot list the branch's pull requests, in the primary or a
     * dependent repository, the offer is deferred: an unknown is never read as
     * "nothing open".
     */
    @Test(timeout = 30000)
    public void failedPullRequestLookupDefersOffer() {
        branchPullRequests.put("example-org/example-repo", null);
        MergeArchiveOffer primary = deliverClosed("d-lookup-fails", true).archiveOffer();
        assertEquals(Disposition.DEFERRED, primary.disposition());
        assertEquals(MergeArchiveOffer.UNCHECKED_PULL_REQUESTS, primary.reason());
        assertTrue(posted.get(0), posted.get(0).contains("could not be checked"));
        assertFalse(posted.get(0), posted.get(0).contains("/flowtree archive"));
        assertTrue(trackerQueries.isEmpty());

        branchPullRequests.clear();
        workstream.setDependentRepos(List.of("https://github.com/example-org/companion.git"));
        branchPullRequests.put("example-org/companion", null);
        assertEquals(Disposition.DEFERRED, deliverClosed("d-dependent-fails", true).archiveOffer().disposition());
    }

    /**
     * A dependent repository that is not on GitHub cannot be checked, so the
     * offer is deferred rather than made as though it had no pull requests.
     */
    @Test(timeout = 30000)
    public void dependentRepositoryOffGitHubDefersOffer() {
        workstream.setDependentRepos(List.of("https://git.example.org/example-org/companion.git"));

        MergeArchiveOffer offer = deliverClosed("d-dependent-elsewhere", true).archiveOffer();

        assertEquals(Disposition.DEFERRED, offer.disposition());
        assertEquals(MergeArchiveOffer.UNCHECKED_PULL_REQUESTS, offer.reason());
    }

    /** A listed pull request whose state cannot be read defers the offer. */
    @Test(timeout = 30000)
    public void unreadablePullRequestStateDefersOffer() {
        branchPullRequests.put("example-org/example-repo", List.of(pullRequest(44, null, false)));

        MergeArchiveOffer offer = deliverClosed("d-unreadable-state", true).archiveOffer();

        assertEquals(Disposition.DEFERRED, offer.disposition());
        assertEquals(MergeArchiveOffer.UNCHECKED_PULL_REQUESTS, offer.reason());
    }

    /**
     * A listing that fills GitHub's page may have left an open pull request on
     * a later page, so the offer is deferred rather than read as "nothing open".
     */
    @Test(timeout = 30000)
    public void fullPageOfFinishedPullRequestsDefersOffer() {
        List<PullRequest> page = new ArrayList<>();
        for (int n = 1; n <= GitHubProxyHandler.PULL_REQUEST_PAGE_SIZE; n++) {
            page.add(pullRequest(n, "closed", true));
        }
        branchPullRequests.put("example-org/example-repo", page);

        MergeArchiveOffer offer = deliverClosed("d-full-page", true).archiveOffer();

        assertEquals(Disposition.DEFERRED, offer.disposition());
        assertEquals(MergeArchiveOffer.UNCHECKED_PULL_REQUESTS, offer.reason());
    }

    /** Without a configured pull-request lookup the offer is deferred, never made blind. */
    @Test(timeout = 30000)
    public void missingPullRequestLookupDefersOffer() {
        handler.setPullRequests(null);

        MergeArchiveOffer offer = deliverClosed("d-no-lookup", true).archiveOffer();

        assertEquals(Disposition.DEFERRED, offer.disposition());
        assertEquals(MergeArchiveOffer.UNCHECKED_PULL_REQUESTS, offer.reason());
    }

    /**
     * A pull-request lookup that throws is a defect, since the lister reports
     * an unreachable repository with {@code null}: it is not presented as a
     * deferred offer, and the merge is still announced, without any offer.
     */
    @Test(timeout = 30000)
    public void throwingPullRequestLookupAnnouncesMergeWithoutOffer() {
        handler.setPullRequests((ownerRepo, branch) -> {
            throw new IllegalStateException("listing failed");
        });

        Delivery delivery = deliverClosed("d-lookup-throws", true);

        assertEquals(Outcome.POSTED, delivery.outcome());
        assertNull(delivery.archiveOffer());
        assertEquals(1, posted.size());
        assertFalse(posted.get(0), posted.get(0).contains("archive"));
        assertTrue(trackerQueries.isEmpty());
        assertFalse(workstream.isArchived());
    }

    /**
     * The merged pull request itself never defers the offer, even while
     * GitHub's listing still reports it open; only another one does.
     */
    @Test(timeout = 30000)
    public void mergedPullRequestStillListedOpenDoesNotDeferOffer() {
        branchPullRequests.put("example-org/example-repo", List.of(pullRequest(42, "open", false)));

        MergeArchiveOffer offer = deliverClosed("d-lagging-listing", true).archiveOffer();

        assertEquals(Disposition.OFFERED, offer.disposition());
        assertTrue(offer.openPullRequests().isEmpty());
    }

    /**
     * An {@link Error} raised by the pull-request lookup is a defect, not a
     * failed lookup: it is not read as a deferred offer but reaches the caller.
     */
    @Test(timeout = 30000)
    public void errorInPullRequestLookupIsNotSwallowed() {
        handler.setPullRequests((ownerRepo, branch) -> {
            throw new AssertionError("lookup defect");
        });

        try {
            deliverClosed("d-lookup-error", true);
            fail("an Error from the pull-request lookup was swallowed");
        } catch (AssertionError e) {
            assertEquals("lookup defect", e.getMessage());
        }
    }

    /**
     * A pull-request lookup that does not answer in time neither holds the
     * delivery past GitHub's window nor lets the offer through.
     */
    @Test(timeout = 30000)
    public void slowPullRequestLookupDefersOfferWithinDeadline() {
        pullRequestDelayMillis = 20000;

        long start = System.nanoTime();
        Delivery delivery = deliverClosed("d-slow-lookup", true);
        long elapsedMillis = (System.nanoTime() - start) / 1_000_000;

        assertEquals(Outcome.POSTED, delivery.outcome());
        assertEquals(Disposition.DEFERRED, delivery.archiveOffer().disposition());
        assertEquals(MergeArchiveOffer.UNCHECKED_PULL_REQUESTS, delivery.archiveOffer().reason());
        assertTrue("took " + elapsedMillis + " ms", elapsedMillis < 8000);
    }

    /** A store whose pending-job query always fails. */
    private static final class FailsPendingQuery extends JobStatsStore {
        /**
         * Creates the store.
         *
         * @param dbPath the database path
         */
        FailsPendingQuery(String dbPath) {
            super(dbPath);
        }

        @Override
        public synchronized List<PendingJob> getPendingJobs(String workstreamId) {
            throw new IllegalStateException("pending-job query failed");
        }
    }

    /**
     * A store whose pending jobs all start as soon as they have been listed,
     * so the next active-job query sees them again.
     */
    private static final class StartsAfterPendingQuery extends JobStatsStore {
        /**
         * Creates the store.
         *
         * @param dbPath the database path
         */
        StartsAfterPendingQuery(String dbPath) {
            super(dbPath);
        }

        @Override
        public synchronized List<PendingJob> getPendingJobs(String workstreamId) {
            List<PendingJob> pending = super.getPendingJobs(workstreamId);
            for (PendingJob job : pending) {
                recordJobStarted(job.jobId(), job.workstreamId(), "work", Instant.now());
            }
            return pending;
        }
    }
}
