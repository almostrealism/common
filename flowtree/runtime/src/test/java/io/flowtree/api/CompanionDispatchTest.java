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
import io.flowtree.controller.RemediationSubmission;
import io.flowtree.jobs.CodingAgentJobFactory;
import io.flowtree.jobs.PullRequest;
import io.flowtree.slack.NotifierRegistry;
import io.flowtree.slack.SlackNotifier;
import io.flowtree.workstream.Workstream;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Tests for {@link CompanionDispatch}: every submission for a branch that a
 * workstream of another repository carries as a dependent repository reaches
 * that owning workstream, obeys the one-job-in-flight rule there, and never
 * produces a second workstream for the branch.
 *
 * <p>The submissions are driven through a live {@link FlowTreeApiEndpoint} the
 * way CI drives them: a review, a fix for a failing check, a merge-conflict
 * resolution, and the registration a plan implementation makes. In-flight jobs
 * are supplied by a notifier whose job tracking is stubbed.</p>
 */
public class CompanionDispatchTest extends FlowTreeApiSubmitTestBase {

    /** The branch the owner and its companion pull request share. */
    private static final String BRANCH = "feature/companion";
    /** The primary repository: the owner workstream tracks it. */
    private static final String PRIMARY_REPO = "git@github.com:almostrealism/downstream.git";
    /** The dependent repository the owner also commits to, where the companion pull request lives. */
    private static final String COMPANION_REPO = "git@github.com:almostrealism/common.git";
    /** JSON parser for response bodies. */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** In-flight job ids reported per workstream id by {@link #notifier}. */
    private final Map<String, List<String>> inFlight = new HashMap<>();
    /** Server that captures the factories the endpoint queues. */
    private QueueCapturingServer server;
    /** The workstream that owns {@link #BRANCH}. */
    private Workstream owner;

    /**
     * Replaces the base notifier with one whose in-flight jobs the test sets,
     * starts the endpoint over it, and registers the owner workstream.
     */
    @Before
    @Override
    public void setUp() throws Exception {
        notifier = new SlackNotifier(null) {
            @Override
            public List<String> getInFlightJobIds(String workstreamId) {
                return new ArrayList<>(inFlight.getOrDefault(workstreamId, Collections.emptyList()));
            }
        };
        endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);
        port = endpoint.getListeningPort();
        server = new QueueCapturingServer();
        endpoint.setServer(server);
        owner = workstream("ws-owner", PRIMARY_REPO);
        owner.setDependentRepos(List.of(COMPANION_REPO));
        notifier.registerWorkstream(owner);
    }

    /** Builds a workstream on {@link #BRANCH} of {@code repoUrl} with a git identity. */
    private static Workstream workstream(String id, String repoUrl) {
        Workstream ws = new Workstream(id, "C_" + id, "#" + id);
        ws.setDefaultBranch(BRANCH);
        ws.setBaseBranch("master");
        ws.setRepoUrl(repoUrl);
        ws.setGitUserName("Test User");
        ws.setGitUserEmail("test@example.com");
        return ws;
    }

    /**
     * Submits a job for {@link #BRANCH} of the companion repository the way the
     * CI submit script does, with {@code extraFields} appended to the body.
     */
    private HttpURLConnection submitCompanion(String extraFields) throws IOException {
        return openPost("/api/submit", "{\"prompt\":\"Fix the failing checks.\","
                + "\"targetBranch\":\"" + BRANCH + "\",\"repoUrl\":\"" + COMPANION_REPO + "\","
                + "\"createWorkstreamIfMissing\":true" + extraFields + "}");
    }

    /** Reads a {@code 200} response as JSON. */
    private static JsonNode ok(HttpURLConnection conn) throws IOException {
        Assert.assertEquals(200, conn.getResponseCode());
        return MAPPER.readTree(readBody(conn));
    }

    /** Registers {@link #BRANCH} of the companion repository the way the CI registration script does. */
    private HttpURLConnection registerCompanion(String extraFields) throws IOException {
        return openPost("/api/workstreams", "{\"defaultBranch\":\"" + BRANCH + "\","
                + "\"baseBranch\":\"master\",\"repoUrl\":\"" + COMPANION_REPO + "\"" + extraFields + "}");
    }

    /**
     * Fix path: a submission for a check that failed on the companion pull
     * request is dispatched on the owning workstream, with the companion
     * repository as the job's primary checkout and the owner's primary
     * repository as its dependent checkout. No workstream is created.
     */
    @Test(timeout = 15000)
    public void failingCheckFixIsDispatchedOnTheOwner() throws IOException {
        JsonNode response = ok(submitCompanion(",\"remediationPass\":true,\"triggerCommit\":\"abc123\""));

        assertTrue(response.toString(), response.get("ok").asBoolean());
        assertFalse(response.has("skipped"));
        Assert.assertEquals("ws-owner", response.get("workstreamId").asText());
        assertTrue(response.get("companionDispatch").asBoolean());
        Assert.assertEquals(1, server.queued.size());
        CodingAgentJobFactory queued = (CodingAgentJobFactory) server.queued.get(0);
        Assert.assertEquals("the agent works in the companion repository", COMPANION_REPO, queued.getRepoUrl());
        Assert.assertEquals(List.of(PRIMARY_REPO), queued.getDependentRepos());
        Assert.assertEquals("no workstream may be created", 1, notifier.getWorkstreams().size());
    }

    /**
     * Conflict-resolution path: the submission the conflict dispatcher makes for
     * a companion branch also runs on the owner, in the companion checkout.
     */
    @Test(timeout = 15000)
    public void conflictResolutionIsDispatchedOnTheOwner() throws IOException {
        JsonNode response = ok(submitCompanion(",\"remediationPass\":true,"
                + "\"description\":\"Resolve merge conflict with master\""));

        Assert.assertEquals("ws-owner", response.get("workstreamId").asText());
        Assert.assertEquals(1, server.queued.size());
        Assert.assertEquals(COMPANION_REPO, ((CodingAgentJobFactory) server.queued.get(0)).getRepoUrl());
        Assert.assertEquals(1, notifier.getWorkstreams().size());
    }

    /**
     * One-job-in-flight path: while the owner has a job running, a companion
     * submission is skipped, naming the running job, and nothing is queued.
     */
    @Test(timeout = 15000)
    public void companionSubmissionIsSkippedWhileTheOwnerHasAJobInFlight() throws IOException {
        inFlight.put("ws-owner", List.of("job-running"));

        JsonNode response = ok(submitCompanion(""));

        assertTrue(response.get("skipped").asBoolean());
        Assert.assertEquals(response.toString(), "collision", response.get("refusal").asText());
        assertBlockedBy("job-running", "ws-owner", response);
        assertTrue(server.queued.isEmpty());
    }

    /** Asserts that one job, on the named workstream, is all that blocks the submission. */
    private static void assertBlockedBy(String jobId, String workstreamId, JsonNode response) {
        Assert.assertEquals(response.toString(), 1, response.get("blockingJobs").size());
        JsonNode blocking = response.get("blockingJobs").get(0);
        Assert.assertEquals(jobId, blocking.get("jobId").asText());
        Assert.assertEquals(workstreamId, blocking.get("workstreamId").asText());
    }

    /**
     * The incident, reproduced: the owner has a job running and its primary pull
     * request is not known to be open. CI registers the companion branch and
     * submits a review for it. The registration resolves to the owner and
     * creates nothing; the review is not dispatched beside the running job.
     */
    @Test(timeout = 15000)
    public void companionRegistrationAndReviewBesideARunningOwnerJobDispatchNothing() throws IOException {
        inFlight.put("ws-owner", List.of("job-running"));

        JsonNode registration = ok(registerCompanion(""));
        JsonNode review = ok(submitCompanion(",\"description\":\"Review branch changes\""));

        assertTrue(registration.get("matchedAsDependentRepo").asBoolean());
        Assert.assertEquals("ws-owner", registration.get("workstreamId").asText());
        assertTrue(review.get("skipped").asBoolean());
        assertTrue(server.queued.isEmpty());
        Assert.assertEquals("no second workstream may be registered", 1, notifier.getWorkstreams().size());
        assertNull(notifier.findWorkstreamByBranchAndRepo(BRANCH, COMPANION_REPO));
    }

    /**
     * The incident's aftermath: a stray workstream tracking the companion
     * repository on the same branch beside the owner makes the branch's owner
     * undeterminable, so a submission resolved to the stray is refused naming
     * both, and nothing is queued.
     */
    @Test(timeout = 15000)
    public void submissionResolvedToAStrayBesideTheOwnerIsRefused() throws IOException {
        notifier.registerWorkstream(workstream("ws-stray", COMPANION_REPO));

        HttpURLConnection conn = submitCompanion("");

        Assert.assertEquals(400, conn.getResponseCode());
        String error = readErrorBody(conn);
        assertTrue(error, error.contains("ws-owner"));
        assertTrue(error, error.contains("ws-stray"));
        assertTrue(server.queued.isEmpty());
    }

    /**
     * Explicit-owner path: a submission that names the stray by
     * {@code workstreamId} is not refused as ambiguous, but while the owner,
     * which commits to the same branch, has a job in flight it is skipped,
     * naming that job and not reporting a companion match.
     */
    @Test(timeout = 15000)
    public void explicitSubmissionIsSkippedWhileAPeerHasAJobInFlight() throws IOException {
        notifier.registerWorkstream(workstream("ws-stray", COMPANION_REPO));
        inFlight.put("ws-owner", List.of("job-owner"));

        JsonNode response = ok(submitCompanion(",\"workstreamId\":\"ws-stray\""));

        assertTrue(response.toString(), response.get("skipped").asBoolean());
        Assert.assertEquals(response.toString(), "collision", response.get("refusal").asText());
        assertBlockedBy("job-owner", "ws-owner", response);
        assertFalse("the stray is not a companion match", response.has("matchedAsDependentRepo"));
        assertTrue(server.queued.isEmpty());
    }

    /**
     * Explicit-owner path with nothing in flight: a submission that names the
     * stray by {@code workstreamId} is dispatched on it as an ordinary job, in
     * the stray's own checkout, and is not reported as companion work.
     */
    @Test(timeout = 15000)
    public void explicitSubmissionBesideAnIdlePeerIsDispatchedAsAnOrdinaryJob() throws IOException {
        notifier.registerWorkstream(workstream("ws-stray", COMPANION_REPO));

        JsonNode response = ok(submitCompanion(",\"workstreamId\":\"ws-stray\""));

        assertFalse(response.toString(), response.has("skipped"));
        Assert.assertEquals("ws-stray", response.get("workstreamId").asText());
        assertFalse(response.has("companionDispatch"));
        Assert.assertEquals(1, server.queued.size());
        Assert.assertEquals(COMPANION_REPO, ((CodingAgentJobFactory) server.queued.get(0)).getRepoUrl());
    }

    /**
     * Path-addressed path: a submission to {@code /api/workstreams/{id}/submit}
     * names its workstream as surely as the body's {@code workstreamId} does,
     * so on a branch it shares with the owner it is not refused as ambiguous
     * and is dispatched on the named workstream.
     */
    @Test(timeout = 15000)
    public void pathAddressedSubmissionBesideAnIdlePeerIsNotRefused() throws IOException {
        notifier.registerWorkstream(workstream("ws-stray", COMPANION_REPO));

        JsonNode response = ok(openPost("/api/workstreams/ws-stray/submit", "{\"prompt\":\"Fix it.\","
                + "\"targetBranch\":\"" + BRANCH + "\",\"repoUrl\":\"" + COMPANION_REPO + "\"}"));

        assertFalse(response.toString(), response.has("skipped"));
        Assert.assertEquals("ws-stray", response.get("workstreamId").asText());
        Assert.assertEquals(1, server.queued.size());
    }

    /**
     * Shell path: a shell command commits nothing, so on a branch two live
     * workstreams share it is dispatched where a coding-agent job would be
     * refused as having no determinable owner.
     *
     * @throws IOException if the request fails
     */
    @Test(timeout = 15000)
    public void shellCommandOnAnAmbiguousBranchIsDispatched() throws IOException {
        notifier.registerWorkstream(workstream("ws-stray", COMPANION_REPO));

        JsonNode response = ok(openPost("/api/submit", "{\"jobType\":\"shell\",\"command\":\"ls\","
                + "\"targetBranch\":\"" + BRANCH + "\",\"repoUrl\":\"" + COMPANION_REPO + "\"}"));

        assertTrue(response.toString(), response.get("ok").asBoolean());
        assertFalse(response.toString(), response.has("skipped"));
        Assert.assertEquals(1, server.queued.size());
    }

    /**
     * Pinned-owner path: a submission for the companion repository that names
     * the owner by {@code workstreamId}, as the re-run of a blocked companion
     * job does, gets the same checkouts as one matched by branch.
     *
     * @throws IOException if the request fails
     */
    @Test(timeout = 15000)
    public void submissionPinnedToTheOwnerWorksInTheCompanionCheckout() throws IOException {
        JsonNode response = ok(submitCompanion(",\"workstreamId\":\"ws-owner\""));

        assertTrue(response.toString(), response.get("companionDispatch").asBoolean());
        CodingAgentJobFactory queued = (CodingAgentJobFactory) server.queued.get(0);
        Assert.assertEquals(COMPANION_REPO, queued.getRepoUrl());
        Assert.assertEquals(List.of(PRIMARY_REPO), queued.getDependentRepos());
    }

    /**
     * Pinned-owner path while the owner works: naming the owner does not let a
     * companion submission start beside the owner's running job.
     *
     * @throws IOException if the request fails
     */
    @Test(timeout = 15000)
    public void submissionPinnedToTheOwnerIsHeldToOneJob() throws IOException {
        inFlight.put("ws-owner", List.of("job-running"));

        JsonNode response = ok(submitCompanion(",\"workstreamId\":\"ws-owner\""));

        assertTrue(response.toString(), response.get("skipped").asBoolean());
        Assert.assertEquals(response.toString(), "collision", response.get("refusal").asText());
        assertBlockedBy("job-running", "ws-owner", response);
        assertTrue(server.queued.isEmpty());
    }

    /**
     * Pinned-owner review: a clean review that names the owner, in the body or
     * the submit path, is covered by the owner's open pull request exactly as
     * one matched by branch. {@code gatesPassed} alone, which CI sends while a
     * further job must succeed before the test run may start, says it is one.
     *
     * @throws IOException if a response cannot be read
     */
    @Test(timeout = 15000)
    public void reviewPinnedToTheOwnerIsCoveredByItsOpenPullRequest() throws IOException {
        NotifierRegistry registry = new NotifierRegistry(notifier, null);
        List<PullRequest> open = List.of(new PullRequest(MAPPER.readTree("{\"state\":\"open\"}")));
        String named = "{\"workstreamId\":\"ws-owner\",\"remediationPass\":true,\"gatesPassed\":true}";
        String unnamed = "{\"remediationPass\":true,\"gatesPassed\":true}";
        WorkstreamRegistrationHandler handler = handler(registry, open);

        Response byBody = dispatch(registry, open).decide(RemediationSubmission.from(named, false), true,
                handler.resolveExisting(named, BRANCH, COMPANION_REPO, null), BRANCH, COMPANION_REPO);
        Response byPath = dispatch(registry, open).decide(RemediationSubmission.from(unnamed, false), true,
                handler.resolveExisting(unnamed, null, COMPANION_REPO, "ws-owner"), owner.branchFor(null), COMPANION_REPO);

        for (Response answer : Arrays.asList(byBody, byPath)) {
            assertNotNull("the owner's review loop covers it", answer);
            JsonNode json = MAPPER.readTree(answer.getData());
            assertTrue(json.toString(), json.get("skipped").asBoolean());
            Assert.assertEquals("ws-owner", json.get("workstreamId").asText());
        }
    }

    /**
     * A submission that names the owner for the owner's own repository is an
     * ordinary job: it is not a companion match, and it keeps the workstream's
     * checkouts.
     *
     * @throws IOException if the request fails
     */
    @Test(timeout = 15000)
    public void submissionForTheOwnersOwnRepositoryIsOrdinary() throws IOException {
        JsonNode response = ok(openPost("/api/submit", "{\"prompt\":\"Fix it.\",\"workstreamId\":\"ws-owner\","
                + "\"repoUrl\":\"" + PRIMARY_REPO + "\"}"));

        assertFalse(response.toString(), response.has("companionDispatch"));
        CodingAgentJobFactory queued = (CodingAgentJobFactory) server.queued.get(0);
        Assert.assertEquals(PRIMARY_REPO, queued.getRepoUrl());
        Assert.assertEquals(List.of(COMPANION_REPO), queued.getDependentRepos());
    }

    /**
     * Concurrency path: a companion submission that chooses to run beside the
     * branch's in-flight work ({@code concurrentOnBranch}) is dispatched on the
     * owner while the owner's job runs, as it would be on any branch.
     */
    @Test(timeout = 15000)
    public void concurrentCompanionSubmissionIsDispatchedBesideTheOwnersJob() throws IOException {
        inFlight.put("ws-owner", List.of("job-running"));

        JsonNode response = ok(submitCompanion(",\"concurrentOnBranch\":true"));

        assertFalse(response.toString(), response.has("skipped"));
        Assert.assertEquals("ws-owner", response.get("workstreamId").asText());
        assertTrue(response.get("companionDispatch").asBoolean());
        Assert.assertEquals(1, server.queued.size());
    }

    /**
     * Lookup-failure path: when the owner's primary pull request cannot be
     * looked up, nothing is decided about a settled companion review, so the
     * submission fails with a {@code 503} rather than being skipped as if the
     * pull request were open.
     *
     * @throws IOException if the response cannot be read
     */
    @Test(timeout = 15000)
    public void unknownPrimaryPullRequestFailsTheSubmission() throws IOException {
        NotifierRegistry registry = new NotifierRegistry(notifier, null);
        String body = "{\"targetBranch\":\"" + BRANCH + "\",\"repoUrl\":\"" + COMPANION_REPO
                + "\",\"remediationPass\":true,\"settleWithoutReview\":true}";
        WorkstreamRegistrationHandler.Registration resolution =
                WorkstreamRegistrationHandler.Registration.dependentRepoMatch(owner);

        Response unknown = dispatch(registry, null).decide(RemediationSubmission.from(body, false), true, resolution, BRANCH, COMPANION_REPO);
        Response open = dispatch(registry, List.of(new PullRequest(MAPPER.readTree("{\"state\":\"open\"}"))))
                .decide(RemediationSubmission.from(body, false), true, resolution, BRANCH, COMPANION_REPO);

        Assert.assertEquals(Response.Status.SERVICE_UNAVAILABLE, unknown.getStatus());
        JsonNode unknownJson = MAPPER.readTree(unknown.getData());
        assertFalse(unknownJson.toString(), unknownJson.get("ok").asBoolean());
        assertFalse("an unknown pull request is not a skip", unknownJson.has("skipped"));
        assertTrue(unknownJson.get("error").asText().contains("could not be determined"));
        Assert.assertEquals(Response.Status.OK, open.getStatus());
        JsonNode openJson = MAPPER.readTree(open.getData());
        assertTrue(openJson.get("skipped").asBoolean());
        Assert.assertEquals("ws-owner", openJson.get("workstreamId").asText());
    }

    /**
     * Plan-implementation path: registering the companion branch with a
     * planning document resolves to the owner and neither creates a workstream
     * nor changes the owner.
     */
    @Test(timeout = 15000)
    public void planRegistrationOfACompanionBranchResolvesToTheOwner() throws IOException {
        JsonNode response = ok(registerCompanion(",\"planningDocument\":\"planning/companion-project.md\""));

        assertTrue(response.get("matchedAsDependentRepo").asBoolean());
        Assert.assertEquals("ws-owner", response.get("workstreamId").asText());
        assertNull("the owner's planning document is untouched", owner.getPlanningDocument());
        Assert.assertEquals(1, notifier.getWorkstreams().size());
    }

    /**
     * Review path: a review that declares its gates passed is dispatched on the
     * owner when the owner's primary pull request is known not to be open, and
     * skipped as covered, naming the owner, while it is open.
     *
     * @throws IOException if the response cannot be read
     */
    @Test(timeout = 15000)
    public void companionReviewIsDispatchedOnlyWhenThePrimaryPullRequestIsNotOpen() throws IOException {
        NotifierRegistry registry = new NotifierRegistry(notifier, null);
        String body = "{\"targetBranch\":\"" + BRANCH + "\",\"repoUrl\":\"" + COMPANION_REPO
                + "\",\"remediationPass\":true,\"settleWithoutReview\":true}";
        WorkstreamRegistrationHandler.Registration resolution =
                WorkstreamRegistrationHandler.Registration.dependentRepoMatch(owner);

        Response closed = dispatch(registry, Collections.emptyList())
                .decide(RemediationSubmission.from(body, false), true, resolution, BRANCH, COMPANION_REPO);
        Response open = dispatch(registry, List.of(new PullRequest(MAPPER.readTree("{\"state\":\"open\"}"))))
                .decide(RemediationSubmission.from(body, false), true, resolution, BRANCH, COMPANION_REPO);

        assertNull("no open primary PR: the review is dispatched", closed);
        assertNotNull("an open primary PR covers the review", open);
        JsonNode json = MAPPER.readTree(open.getData());
        assertTrue(json.toString(), json.get("skipped").asBoolean());
        assertTrue("the answer names the owner", json.get("matchedAsDependentRepo").asBoolean());
    }

    /**
     * Owner not on GitHub: its primary repository has no pull request whose
     * review loop could cover the companion, so the review is dispatched rather
     * than refused as if a lookup had failed.
     */
    @Test(timeout = 15000)
    public void companionReviewIsDispatchedWhenThePrimaryIsNotOnGitHub() {
        owner.setRepoUrl("https://git.example.org/acme/widgets.git");
        String body = "{\"targetBranch\":\"" + BRANCH + "\",\"repoUrl\":\"" + COMPANION_REPO
                + "\",\"remediationPass\":true,\"settleWithoutReview\":true}";

        assertNull(dispatch(new NotifierRegistry(notifier, null), null).decide(RemediationSubmission.from(body, false), true,
                WorkstreamRegistrationHandler.Registration.dependentRepoMatch(owner), BRANCH, COMPANION_REPO));
    }

    /** A dispatcher over {@code registry} whose pull-request lookup always answers {@code prs}. */
    private static CompanionDispatch dispatch(NotifierRegistry registry, List<PullRequest> prs) {
        return new CompanionDispatch(registry, handler(registry, prs));
    }

    /** A registration handler over {@code registry} whose pull-request lookup always answers {@code prs}. */
    private static WorkstreamRegistrationHandler handler(NotifierRegistry registry, List<PullRequest> prs) {
        return new WorkstreamRegistrationHandler(registry,
                Collections.emptyMap(), null, session -> "",
                msg -> NanoHTTPD.newFixedLengthResponse(Response.Status.BAD_REQUEST, "application/json", msg),
                (ownerRepo, branch) -> prs);
    }
}
