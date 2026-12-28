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
import fi.iki.elonen.NanoHTTPD;
import fi.iki.elonen.NanoHTTPD.Response;
import io.flowtree.controller.JobStatsStore;
import io.flowtree.controller.RemediationBudgetGuard;
import io.flowtree.github.CiTrigger;
import io.flowtree.github.GitHubProxyHandler;
import io.flowtree.jobs.PullRequest;
import io.flowtree.jobs.JobCompletionEvent;
import io.flowtree.slack.NotifierRegistry;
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
import java.nio.file.Files;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Tests the on-demand settled-CI route of {@link SettledCiHandler}
 * ({@code POST /api/workstreams/{id}/settled-ci}): the posted branch's test run
 * is started through the workstream's trigger without a job having ended, and
 * every {@link CiTrigger.Outcome} is reported distinctly so a failed start is
 * never read as a started run. Also covers the withheld-review path: a
 * remediation pass whose gates passed, refused because automated jobs are off
 * or skipped as a repeat because only a companion branch moved, has the test
 * runs of every repository in the pair started instead.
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
    private static class RecordingGitHub extends GitHubProxyHandler {
        /** {@code owner/repo@ref} of every deployment created. */
        private final List<String> deployed = new ArrayList<>();
        /** Whether the head commit already carries the deployment. */
        private boolean alreadyDeployed;
        /** Whether GitHub refuses to create the deployment. */
        private boolean refuse;
        /** The {@code owner/repo} of every repository with an open pull request on the branch. */
        private final Set<String> openPullRequests = new HashSet<>();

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
        public boolean hasDeployment(String ownerRepo, String sha, String environment, String task,
                                     String token) {
            return alreadyDeployed;
        }

        @Override
        public boolean createDeployment(String ownerRepo, String ref, String environment, String task,
                                        String description, String token) {
            if (refuse) return false;
            deployed.add(ownerRepo + "@" + ref);
            return true;
        }

        @Override
        public List<PullRequest> listPullRequestsForBranch(String ownerRepo, String branch) {
            if (!openPullRequests.contains(ownerRepo)) return List.of();
            ObjectNode json = new ObjectMapper().createObjectNode().put("state", "open");
            json.putObject("head").put("sha", "c0ffee");
            return List.of(new PullRequest(json));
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
        return new SettledCiHandler(id -> WORKSTREAM_ID.equals(id) ? ws : null, () -> null, github,
                new FixedBodyReader(body));
    }

    /** Opens an empty job store in a new directory. */
    private static JobStatsStore jobStore() throws IOException {
        JobStatsStore store = new JobStatsStore(
                Files.createTempDirectory("settled-ci").resolve("stats").toString());
        store.initialize();
        return store;
    }

    /** Settles {@link #settledEvent} over a controller that dispatched its job to work in {@code repoUrl}. */
    private static CiTrigger.Outcome settleJobIn(String repoUrl, Workstream ws, GitHubProxyHandler github)
            throws IOException {
        JobStatsStore store = jobStore();
        try {
            store.recordJobSubmitted("job-1", WORKSTREAM_ID, "review", null, null, Instant.now(), BRANCH, repoUrl);
            return new SettledCiHandler(id -> ws, () -> store, github, new FixedBodyReader(null))
                    .onJobCompleted(WORKSTREAM_ID, settledEvent());
        } finally {
            store.close();
        }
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
     * A job that worked in a dependent repository and ends without a change
     * starts that repository's settled CI alone: the review of the workstream's
     * own pull request has not settled.
     */
    @Test(timeout = 30000)
    public void jobCompletionInADependentRepositoryStartsItsOwnRunAlone() throws IOException {
        String dependent = "https://github.com/almostrealism/dependent.git";
        Workstream ws = workstream("deployment:test");
        ws.setDependentRepos(List.of(dependent));
        RecordingGitHub github = new RecordingGitHub();

        CiTrigger.Outcome outcome = settleJobIn(dependent, ws, github);

        assertEquals(CiTrigger.Outcome.STARTED, outcome);
        assertEquals(List.of("almostrealism/dependent@" + BRANCH), github.deployed);
    }

    /**
     * A job that worked in a repository the workstream does not list settles
     * that repository only: the workstream's own run is not started for it.
     */
    @Test(timeout = 30000)
    public void jobCompletionInAnUnlistedRepositoryDoesNotStartThePrimary() throws IOException {
        RecordingGitHub github = new RecordingGitHub();
        CiTrigger.Outcome outcome = settleJobIn("https://github.com/almostrealism/unlisted.git",
                workstream("deployment:test"), github);

        assertEquals(CiTrigger.Outcome.STARTED, outcome);
        assertEquals(List.of("almostrealism/unlisted@" + BRANCH), github.deployed);
    }

    /** A job recorded for the workstream's own repository starts that repository's settled CI. */
    @Test(timeout = 30000)
    public void jobRecordedForTheOwnRepositoryStartsThePrimary() throws IOException {
        RecordingGitHub github = new RecordingGitHub();
        assertEquals(CiTrigger.Outcome.STARTED,
                settleJobIn(COMMON_REPO, workstream("deployment:test"), github));
        assertEquals(List.of("almostrealism/common@" + BRANCH), github.deployed);
    }

    /**
     * When the job's record is missing or the store cannot be read, which
     * repository settled is unknown: nothing is started, the workstream's own
     * run least of all, and the outcome is a failure.
     */
    @Test(timeout = 30000)
    public void jobWithoutAReadableRecordStartsNothing() throws IOException {
        RecordingGitHub github = new RecordingGitHub();
        JobStatsStore store = jobStore();
        SettledCiHandler handler = new SettledCiHandler(id -> workstream("deployment:test"), () -> store,
                github, new FixedBodyReader(null));
        try {
            assertEquals(CiTrigger.Outcome.FAILED,
                    handler.onJobCompleted(WORKSTREAM_ID, settledEvent()));
        } finally {
            store.close();
        }
        assertEquals(CiTrigger.Outcome.FAILED,
                handler.onJobCompleted(WORKSTREAM_ID, settledEvent()));
        assertTrue(github.deployed.isEmpty());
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

    /** Clone URL of a downstream repository whose workstream lists Common as a dependent. */
    private static final String DOWNSTREAM_REPO = "https://github.com/almostrealism/downstream.git";

    /** Clone URL of Common, the workstream's own repository in {@link #workstream(String)}. */
    private static final String COMMON_REPO = "https://github.com/almostrealism/common.git";

    /** A submission body for {@link #BRANCH} of {@code repoUrl} with the given extra fields. */
    private static String submission(String repoUrl, String fields) {
        return "{\"automated\":true,\"targetBranch\":\"" + BRANCH + "\",\"repoUrl\":\""
                + repoUrl + "\"" + fields + "}";
    }

    /** The head {@link RecordingGitHub} reports for {@link #BRANCH}. */
    private static final String HEAD = "sha-" + BRANCH;

    /** A remediation pass for the head commit whose validate run's gates passed. */
    private static final String SETTLES = ",\"remediationPass\":true,\"settleWithoutReview\":true,"
            + "\"triggerCommit\":\"" + HEAD + "\"";

    /** The same pass for a commit that is no longer the head of {@link #BRANCH}. */
    private static final String SETTLES_OLDER = ",\"remediationPass\":true,\"settleWithoutReview\":true,"
            + "\"triggerCommit\":\"older0\"";

    /** A registration handler over the workstreams of {@code notifier}, with open companion PRs. */
    private static WorkstreamRegistrationHandler registrations(SlackNotifier notifier) {
        return registrations(notifier, List.of(
                new PullRequest(new ObjectMapper().createObjectNode().put("state", "open"))));
    }

    /** A registration handler over {@code notifier} whose pull-request lookup always answers {@code prs}. */
    private static WorkstreamRegistrationHandler registrations(SlackNotifier notifier, List<PullRequest> prs) {
        return new WorkstreamRegistrationHandler(new NotifierRegistry(notifier, null),
                Collections.emptyMap(), null, session -> "",
                msg -> NanoHTTPD.newFixedLengthResponse(Response.Status.BAD_REQUEST,
                        "application/json", "{}"),
                (ownerRepo, branch) -> prs);
    }

    /** A downstream workstream on {@link #BRANCH} that lists Common as its dependent repository. */
    private static Workstream downstreamWorkstream() {
        Workstream ws = workstream("deployment:test");
        ws.setRepoUrl(DOWNSTREAM_REPO);
        ws.setDependentRepos(List.of(COMMON_REPO));
        return ws;
    }

    /** Parses a JSON response body. */
    private static JsonNode json(String body) {
        try {
            return new ObjectMapper().readTree(body);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Automated jobs are off and a passing validate run's review is refused: no
     * review is coming, so the branch's test run is started from the refusal.
     * The response is still the refusal, with the outcome beside it.
     */
    @Test(timeout = 10000)
    public void offSwitchRefusalStartsTheTestRun() {
        RecordingGitHub github = new RecordingGitHub();
        SlackNotifier notifier = new SlackNotifier(null);
        notifier.registerWorkstream(workstream("deployment:test"));

        JsonNode body = json(handler(null, github, null).automatedRejection(
                submission(COMMON_REPO, SETTLES), null, registrations(notifier)));

        assertFalse(body.get("ok").asBoolean());
        assertTrue(body.get("automated").asBoolean());
        assertEquals("STARTED", body.get("settledCi").asText());
        assertEquals(List.of("almostrealism/common@" + BRANCH), github.deployed);
        assertEquals("the refusal registers nothing", 1, notifier.getWorkstreams().size());
    }

    /**
     * A refused pass that did not declare its gates passed (a build failure or
     * a gate finding), or that is not a remediation pass, starts nothing: its
     * failure is for a person, and the refusal is unchanged.
     */
    @Test(timeout = 10000)
    public void offSwitchRefusalWithoutPassingGatesStartsNothing() {
        RecordingGitHub github = new RecordingGitHub();
        SlackNotifier notifier = new SlackNotifier(null);
        notifier.registerWorkstream(workstream("deployment:test"));
        SettledCiHandler handler = handler(null, github, null);

        for (String fields : List.of("", ",\"remediationPass\":true",
                ",\"settleWithoutReview\":true")) {
            JsonNode body = json(handler.automatedRejection(
                    submission(COMMON_REPO, fields), null, registrations(notifier)));
            assertFalse(body.get("ok").asBoolean());
            assertTrue(body.get("automated").asBoolean());
            assertNull(fields, body.get("settledCi"));
        }
        assertTrue(github.deployed.isEmpty());
    }

    /**
     * The companion of a pair is refused too; it starts nothing itself, since
     * the owning repository's refusal starts the test runs of both, and the
     * response names the owner so the companion reads as a companion.
     */
    @Test(timeout = 10000)
    public void offSwitchRefusalOfACompanionNamesItsOwner() {
        RecordingGitHub github = new RecordingGitHub();
        SlackNotifier notifier = new SlackNotifier(null);
        Workstream owner = downstreamWorkstream();
        notifier.registerWorkstream(owner);

        JsonNode body = json(handler(null, github, null).automatedRejection(
                submission(COMMON_REPO, SETTLES), null, registrations(notifier)));

        assertTrue(body.get("matchedAsDependentRepo").asBoolean());
        assertEquals(owner.getWorkstreamId(), body.get("workstreamId").asText());
        assertNull(body.get("settledCi"));
        assertTrue(github.deployed.isEmpty());
        assertEquals("the refusal registers nothing", 1, notifier.getWorkstreams().size());
    }

    /**
     * A companion whose owner has no open pull request, or one that could not
     * be looked up, is not known to be covered by anything: its own test run is
     * started from the refusal, and only its own.
     */
    @Test(timeout = 10000)
    public void offSwitchRefusalOfACompanionWithNoOpenOwnerStartsItsOwnRun() {
        SlackNotifier notifier = new SlackNotifier(null);
        notifier.registerWorkstream(downstreamWorkstream());

        for (WorkstreamRegistrationHandler registrations : List.of(
                registrations(notifier, List.of()), registrations(notifier, null))) {
            RecordingGitHub github = new RecordingGitHub();
            github.openPullRequests.add("almostrealism/common");

            JsonNode body = json(handler(null, github, null).automatedRejection(
                    submission(COMMON_REPO, SETTLES), null, registrations));

            assertFalse(body.get("ok").asBoolean());
            assertNull(body.get("matchedAsDependentRepo"));
            assertEquals("STARTED", body.get("settledCi").asText());
            assertEquals(List.of("almostrealism/common@" + BRANCH), github.deployed);
        }
    }

    /**
     * A companion's own review is skipped as a settled repeat. Its trigger
     * commit is a commit of the companion repository, so it is compared with
     * that repository's head and not with the primary's: the companion's run is
     * started for its head, and a superseded companion commit starts nothing.
     */
    @Test(timeout = 10000)
    public void repeatSkipOfACompanionIsCheckedAgainstTheCompanionHead() {
        RecordingGitHub github = new RecordingGitHub() {
            @Override
            public String fetchHeadSha(String ownerRepo, String branch, String token) {
                return ownerRepo.equals("almostrealism/common") ? "companion1" : "primary1";
            }
        };
        github.openPullRequests.add("almostrealism/common");
        SettledCiHandler handler = handler(null, github, null);
        String pass = ",\"remediationPass\":true,\"settleWithoutReview\":true,\"triggerCommit\":\"";
        RemediationBudgetGuard.Skip settled = new RemediationBudgetGuard.Skip("already ran", true);

        assertEquals("SUPERSEDED", handler.onReviewWithheld(
                submission(COMMON_REPO, pass + "older0\""), downstreamWorkstream(), settled));
        assertTrue(github.deployed.isEmpty());

        assertEquals("STARTED", handler.onReviewWithheld(
                submission(COMMON_REPO, pass + "companion1\""), downstreamWorkstream(), settled));
        assertEquals(List.of("almostrealism/common@" + BRANCH), github.deployed);
    }

    /**
     * Only the companion branch moved, so the primary's pass was skipped as a
     * repeat of the one that already ran on its head. That is a settled review:
     * the test runs of the primary and of the companion with an open pull
     * request are started.
     */
    @Test(timeout = 10000)
    public void repeatSkipStartsTheTestRunsOfThePair() {
        RecordingGitHub github = new RecordingGitHub();
        github.openPullRequests.add("almostrealism/common");
        Workstream owner = downstreamWorkstream();

        String settledCi = handler(null, github, null).onReviewWithheld(
                submission(DOWNSTREAM_REPO, SETTLES), owner,
                new RemediationBudgetGuard.Skip("already ran on commit c1", true));

        assertEquals("STARTED", settledCi);
        assertEquals(List.of("almostrealism/downstream@" + BRANCH, "almostrealism/common@" + BRANCH),
                github.deployed);
    }

    /**
     * A pass that names its workstream but no branch is for the workstream's
     * default branch, so that branch's test run is started when it is withheld.
     */
    @Test(timeout = 10000)
    public void aWithheldReviewWithoutABranchIsForTheDefaultBranch() {
        RecordingGitHub github = new RecordingGitHub();
        Workstream ws = workstream("deployment:test");
        ws.setDefaultBranch(BRANCH);

        assertEquals("STARTED", handler(null, github, null).onReviewWithheld(
                "{\"targetBranch\":\"\"" + SETTLES + "}", ws,
                new RemediationBudgetGuard.Skip("already ran", true)));
        assertEquals(List.of("almostrealism/common@" + BRANCH), github.deployed);
    }

    /**
     * A delayed submission for an older commit arrives after a newer one was
     * pushed. Its review settled, but the newer head's gates and review have not
     * run, so no repository's test run is started and the outcome says the
     * commit was superseded.
     */
    @Test(timeout = 10000)
    public void aWithheldReviewOfASupersededCommitStartsNothing() {
        RecordingGitHub github = new RecordingGitHub();
        github.openPullRequests.add("almostrealism/common");

        String settledCi = handler(null, github, null).onReviewWithheld(
                submission(DOWNSTREAM_REPO, SETTLES_OLDER), downstreamWorkstream(),
                new RemediationBudgetGuard.Skip("already ran on commit older0", true));

        assertEquals("SUPERSEDED", settledCi);
        assertTrue(github.deployed.isEmpty());
    }

    /** The same holds when automated jobs are off: a superseded commit's refusal starts nothing. */
    @Test(timeout = 10000)
    public void anOffSwitchRefusalOfASupersededCommitStartsNothing() {
        RecordingGitHub github = new RecordingGitHub();
        SlackNotifier notifier = new SlackNotifier(null);
        notifier.registerWorkstream(workstream("deployment:test"));

        JsonNode body = json(handler(null, github, null).automatedRejection(
                submission(COMMON_REPO, SETTLES_OLDER), null, registrations(notifier)));

        assertEquals("SUPERSEDED", body.get("settledCi").asText());
        assertTrue(github.deployed.isEmpty());
    }

    /**
     * A settling submission that names no trigger commit cannot be matched to
     * the head, so no test run is attempted on its behalf.
     */
    @Test(timeout = 10000)
    public void aWithheldReviewWithoutATriggerCommitStartsNothing() {
        RecordingGitHub github = new RecordingGitHub();

        String settledCi = handler(null, github, null).onReviewWithheld(
                submission(COMMON_REPO, ",\"remediationPass\":true,\"settleWithoutReview\":true"),
                workstream("deployment:test"), new RemediationBudgetGuard.Skip("already ran", true));

        assertEquals(SettledCiHandler.NOT_ATTEMPTED, settledCi);
        assertTrue(github.deployed.isEmpty());
    }

    /**
     * A skip that stops the loop (the per-PR cap) is not a settled review, and
     * a repeat whose gates did not pass is not one either: neither starts a run.
     */
    @Test(timeout = 10000)
    public void otherSkipsStartNothing() {
        RecordingGitHub github = new RecordingGitHub();
        SettledCiHandler handler = handler(null, github, null);
        Workstream ws = workstream("deployment:test");

        assertNull(handler.onReviewWithheld(submission(COMMON_REPO, SETTLES), ws,
                new RemediationBudgetGuard.Skip("Per-PR remediation cap of 10 passes reached", false)));
        assertNull(handler.onReviewWithheld(submission(COMMON_REPO, ",\"remediationPass\":true"),
                ws, new RemediationBudgetGuard.Skip("already ran on commit c1", true)));
        assertTrue(github.deployed.isEmpty());
    }

    /**
     * Through a running endpoint: with automated jobs off a settling pass is
     * still refused (no job), and the refusal carries the settled-CI outcome —
     * here {@code NOT_ATTEMPTED}, since the endpoint holds no GitHub token. With
     * automated jobs on the refusal path is not taken at all.
     */
    @Test(timeout = 10000)
    public void endpointReportsTheSettledCiOfARefusedPass() throws IOException {
        SlackNotifier notifier = new SlackNotifier(null);
        notifier.registerWorkstream(workstream("deployment:test"));
        FlowTreeApiEndpoint endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);
        try {
            endpoint.setAcceptAutomatedJobs(false);
            JsonNode off = post(endpoint, submission(COMMON_REPO, SETTLES + ",\"prompt\":\"review\""));
            assertFalse(off.get("ok").asBoolean());
            assertTrue(off.get("automated").asBoolean());
            assertEquals(SettledCiHandler.NOT_ATTEMPTED, off.get("settledCi").asText());

            endpoint.setAcceptAutomatedJobs(true);
            JsonNode on = post(endpoint, submission(COMMON_REPO, SETTLES + ",\"prompt\":\"review\""));
            assertNull("automated jobs on: not refused", on.get("automated"));
            assertNull(on.get("settledCi"));
        } finally {
            endpoint.stop();
        }
    }

    /** Posts {@code body} to the submit route of a running endpoint and parses the answer. */
    private static JsonNode post(FlowTreeApiEndpoint endpoint, String body) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) URI.create("http://localhost:"
                + endpoint.getListeningPort() + "/api/submit").toURL().openConnection();
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setDoOutput(true);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(body.getBytes(StandardCharsets.UTF_8));
        }
        InputStream in = conn.getResponseCode() < 400 ? conn.getInputStream() : conn.getErrorStream();
        return new ObjectMapper().readTree(in);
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
