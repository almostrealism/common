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
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.flowtree.api.GitHubWebhookHandler.Delivery;
import io.flowtree.api.GitHubWebhookHandler.Outcome;
import io.flowtree.api.MergeArchiveOffer.Disposition;
import io.flowtree.controller.JobStatsStore;
import io.flowtree.github.GitHubWebhookSignature;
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

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Tests the archive offer {@link GitHubWebhookHandler} attaches to a merged
 * pull request's announcement: offered for an idle workstream with its linked
 * backlog tasks listed, deferred while a job is running or pending, and never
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

    /** The registered workstream. */
    private Workstream workstream;

    /** The registry the handler routes through. */
    private NotifierRegistry registry;

    /** The handler under test. */
    private GitHubWebhookHandler handler;

    /** Stand-in for the tracker service. */
    private HttpServer tracker;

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
    }

    /** Stops the tracker stub. */
    @After
    public void tearDown() {
        if (tracker != null) tracker.stop(0);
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
            out.write(reply);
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
     * A job accepted long ago and still pending defers the offer even when
     * more than a recent-history window of newer jobs has finished since: the
     * job store is asked for every in-flight job, not only the recent ones.
     *
     * @throws IOException if the temporary store directory cannot be created
     */
    @Test(timeout = 60000)
    public void oldPendingJobBeyondHistoryWindowDefersOffer() throws IOException {
        File dir = Files.createTempDirectory("merge-offer-store").toFile();
        JobStatsStore store = new JobStatsStore(new File(dir, "stats").getAbsolutePath());
        store.initialize();
        try {
            Instant base = Instant.now().minusSeconds(3600);
            store.recordJobSubmitted("job-old", WORKSTREAM, "old work", null, null, base);
            for (int i = 0; i < 110; i++) {
                String id = "job-" + i;
                store.recordJobStarted(id, WORKSTREAM, "work", base.plusSeconds(60 + i));
                store.recordJobCompleted(WORKSTREAM, JobCompletionEvent.success(id, "work"));
            }
            assertFalse(store.getRecentJobs(WORKSTREAM, 100).stream()
                    .anyMatch(e -> "job-old".equals(e.getJobId())));
            registry.primary().setStatsStore(store);

            MergeArchiveOffer offer = deliverClosed("d-old-pending", true).archiveOffer();

            assertEquals(Disposition.DEFERRED, offer.disposition());
            assertEquals(List.of("job-old"), offer.inFlightJobIds());
        } finally {
            store.close();
        }
    }
}
