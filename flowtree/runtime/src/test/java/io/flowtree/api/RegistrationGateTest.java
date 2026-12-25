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
import fi.iki.elonen.NanoHTTPD;
import fi.iki.elonen.NanoHTTPD.Response;
import io.flowtree.JsonFieldExtractor;
import io.flowtree.github.PullRequest;
import io.flowtree.slack.NotifierRegistry;
import io.flowtree.slack.SlackNotifier;
import io.flowtree.workstream.RegistrationLedger;
import io.flowtree.workstream.RegistrationLedger.Entry;
import io.flowtree.workstream.RegistrationLedger.Kind;
import io.flowtree.workstream.Workstream;
import org.almostrealism.io.Console;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Consumer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Tests the workstream registration gate through the registration handler, the
 * path every registration takes: the record of every call, the owner notice,
 * the two-step confirmation, the workspace cap, the duplicate-work refusals
 * (including the 2026-12-21 case of a {@code ci/} branch whose justification
 * names an existing project workstream), the owner override, and that the
 * automated registration paths keep working.
 */
public class RegistrationGateTest extends TestSuiteBase {

    /** The repository every workstream in these tests tracks. */
    private static final String REPO = "git@github.com:almostrealism/common.git";

    /** The verified identity ar-manager stamps on an orchestrator's call. */
    private static final String CALLER = "ar-manager:orchestrator#session-1";

    /** A justification long enough to pass the length floor and naming nothing. */
    private static final String JUSTIFICATION =
            "A new standalone audio codec project spanning several weeks, with its own plan.";

    /** The moment the tests run at. */
    private static final Instant NOW = Instant.parse("2026-12-22T12:00:00Z");

    /** The workstreams the gate sees. */
    private final SlackNotifier notifier = new SlackNotifier(null);
    /** The registry over {@link #notifier}. */
    private final NotifierRegistry registry = new NotifierRegistry(notifier, null);
    /** The record under test. */
    private final RegistrationLedger ledger = new RegistrationLedger();
    /** When each workstream last ran a job. */
    private final Map<String, Instant> lastJobs = new HashMap<>();
    /** The tracker tasks linked to each workstream. */
    private final Map<String, List<String>> tasks = new HashMap<>();
    /** Every notice posted to the owner. */
    private final List<String> notices = new ArrayList<>();
    /** The clock the gate reads; starts at {@link #NOW} and is advanced by tests. */
    private final AdjustableClock clock = new AdjustableClock(NOW);
    /**
     * What precedes the message in a line the handler logs through
     * {@link org.almostrealism.io.ConsoleFeatures#log(String)}.
     */
    private static final String HANDLER_LOG_PREFIX = WorkstreamRegistrationHandler.class.getSimpleName() + ": ";
    /** The console listeners that forward the handler's log lines to a test. */
    private final List<Consumer<String>> consoleListeners = new ArrayList<>();
    /** The gate under test. */
    private final RegistrationGate gate = new RegistrationGate(ledger,
            () -> registry.allWorkstreams().values(), registry::workspaceOf, lastJobs::get,
            id -> tasks.getOrDefault(id, List.of()), (workspace, text) -> notices.add(text),
            clock);

    /** A UTC clock whose instant a test sets. */
    private static final class AdjustableClock extends Clock {
        /** The current instant. */
        private Instant now;

        /** Creates a clock reading {@code start}. */
        AdjustableClock(Instant start) { this.now = start; }

        /** Moves the clock forward by {@code amount}. */
        void advance(Duration amount) { now = now.plus(amount); }

        @Override
        public ZoneId getZone() { return ZoneOffset.UTC; }

        @Override
        public Clock withZone(ZoneId zone) { return this; }

        @Override
        public Instant instant() { return now; }
    }

    /** Builds a handler over the registry, gated by {@link #gate}. */
    private WorkstreamRegistrationHandler handler() {
        return handler(msg -> { });
    }

    /** A handler over the shared registry and gate whose log lines go to {@code log}. */
    private WorkstreamRegistrationHandler handler(Consumer<String> log) {
        return handler(log, (repo, branch) -> List.of());
    }

    /**
     * A handler over the shared registry and gate whose pull-request lookup,
     * consulted for dependent-repo matches, is {@code pullRequests}.
     */
    private WorkstreamRegistrationHandler handler(Consumer<String> log,
            BiFunction<String, String, List<PullRequest>> pullRequests) {
        Consumer<String> listener = line -> {
            int at = line == null ? -1 : line.indexOf(HANDLER_LOG_PREFIX);
            if (at >= 0) log.accept(line.substring(at + HANDLER_LOG_PREFIX.length()).strip());
        };
        Console.root().addListener(listener);
        consoleListeners.add(listener);
        return new WorkstreamRegistrationHandler(registry, Collections.emptyMap(), null,
                session -> "", msg -> NanoHTTPD.newFixedLengthResponse(Response.Status.BAD_REQUEST,
                        "application/json", "{\"ok\":false,\"error\":\"" + msg + "\"}"),
                pullRequests, null, gate);
    }

    /** Removes the console listeners {@link #handler(Consumer, BiFunction)} added. */
    @After
    public void removeConsoleListeners() {
        consoleListeners.forEach(Console.root()::removeListener);
        consoleListeners.clear();
    }

    /** Registers an existing workstream directly, as if registered long ago. */
    private Workstream existing(String branch, String kind) {
        Workstream ws = new Workstream(null, "#w-" + branch.replace('/', '-'));
        ws.setDefaultBranch(branch);
        ws.setRepoUrl(REPO);
        ws.setKind(kind);
        notifier.registerWorkstream(ws);
        return ws;
    }

    /** Builds a gated registration body. */
    private static String body(String branch, String justification, String token, String statement) {
        StringBuilder json = new StringBuilder("{\"defaultBranch\":\"").append(branch)
                .append("\",\"repoUrl\":\"").append(REPO).append("\",\"registrationCaller\":\"")
                .append(CALLER).append("\",\"justification\":\"")
                .append(JsonFieldExtractor.escapeJson(justification)).append("\"");
        if (token != null) json.append(",\"confirmationToken\":\"").append(token).append("\"");
        if (statement != null) {
            json.append(",\"checkedStatement\":\"").append(JsonFieldExtractor.escapeJson(statement)).append("\"");
        }
        return json.append("}").toString();
    }

    /** Reads a response body as JSON. */
    private static JsonNode json(Response response) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            response.getData().transferTo(out);
            return JsonFieldExtractor.MAPPER.readTree(out.toString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The first call is never accepted: it is refused with a token, the
     * justification quoted back verbatim, the likeliest homes, the history and
     * the long warning; it is recorded and announced to the owner.
     */
    @Test(timeout = 10000)
    public void firstCallIsRefusedRecordedAndAnnounced() {
        Workstream other = existing("feature/rendering-pipeline", "feature");
        WorkstreamRegistrationHandler.Registration result =
                handler().register(body("feature/audio-codec", JUSTIFICATION, null, null), "feature/audio-codec");

        assertNull(result.workstream());
        assertEquals(Response.Status.CONFLICT, result.failure().getStatus());
        JsonNode answer = json(result.failure());
        assertFalse(answer.path("ok").asBoolean(true));
        assertEquals("confirmation-required", answer.path("refusal").asText());
        assertEquals(JUSTIFICATION, answer.path("justification").asText());
        assertFalse(answer.path("confirmationToken").asText().isEmpty());
        assertEquals(other.getWorkstreamId(), answer.path("mustAccountFor").get(0).asText());
        assertTrue(answer.path("error").asText().contains("Your prior must be that this one is a violation"));
        assertTrue(answer.path("error").asText().contains("cannot carry ci/ changes"));
        assertTrue(answer.path("history").has("judgedViolations"));
        assertTrue(answer.path("ownerAnnouncement").asText().contains("MUST also tell the owner"));
        assertEquals(1, notifier.getWorkstreams().size());

        List<Entry> attempts = ledger.entries(Kind.ATTEMPT);
        assertEquals(1, attempts.size());
        assertEquals(CALLER, attempts.get(0).caller());
        assertEquals(JUSTIFICATION, attempts.get(0).justification());
        assertEquals("feature/audio-codec", attempts.get(0).branch());
        assertEquals(REPO, attempts.get(0).repoUrl());
        assertEquals(1, notices.size());
        assertTrue(notices.get(0).contains(JUSTIFICATION));
        assertTrue(notices.get(0).contains(other.getWorkstreamId()));
    }

    /**
     * The second call proceeds only with the token, the same justification and
     * a statement naming every listed workstream; the statement is recorded
     * beside the justification and the creation is recorded too.
     */
    @Test(timeout = 10000)
    public void confirmedSecondCallCreatesAndIsRecorded() {
        Workstream other = existing("feature/rendering-pipeline", "feature");
        String token = json(handler().register(body("feature/audio-codec", JUSTIFICATION, null, null),
                "feature/audio-codec").failure()).path("confirmationToken").asText();

        String vague = "I checked the other workstreams and none of them is the home of this work.";
        JsonNode incomplete = json(handler().register(body("feature/audio-codec", JUSTIFICATION, token, vague),
                "feature/audio-codec").failure());
        assertEquals("statement-incomplete", incomplete.path("refusal").asText());
        assertTrue(incomplete.path("error").asText().contains(other.getWorkstreamId()));

        String statement = other.getWorkstreamId() + " carries the rendering pipeline, which shares no code"
                + " or plan with the audio codec.";
        WorkstreamRegistrationHandler.Registration created = handler().register(
                body("feature/audio-codec", JUSTIFICATION, token, statement), "feature/audio-codec");
        assertNull(created.failure());
        assertNotNull(created.workstream());
        assertTrue(created.gateAnswer().path("ownerNotified").isBoolean());

        Entry confirmed = ledger.entries(Kind.CONFIRMED).get(0);
        assertEquals(statement, confirmed.statement());
        Entry record = ledger.creationOf(created.workstream().getWorkstreamId());
        assertEquals(CALLER, record.caller());
        assertEquals(JUSTIFICATION, record.justification());
        assertEquals(1, ledger.registrationCount());
        assertEquals(3, notices.size());

        JsonNode reused = json(handler().register(body("feature/other", JUSTIFICATION, token, statement),
                "feature/other").failure());
        assertEquals("invalid-confirmation", reused.path("refusal").asText());
    }

    /**
     * A confirming call refused for the shape of its own request (here a
     * syndication channel carrying the Slack suffix) is refused before the
     * gate: its token stays pending, nothing is recorded as confirmed, and the
     * corrected call with the same token creates the workstream.
     */
    @Test(timeout = 10000)
    public void malformedConfirmingCallDoesNotSpendTheToken() {
        Workstream other = existing("feature/rendering-pipeline", "feature");
        String token = tokenFor("feature/audio-codec");
        String statement = other.getWorkstreamId() + " carries the rendering pipeline, which shares no code"
                + " or plan with the audio codec.";
        String valid = body("feature/audio-codec", JUSTIFICATION, token, statement);
        String malformed = valid.replace("}", ",\"syndicationChannels\":[\"news" + "+slack\"]}");

        WorkstreamRegistrationHandler.Registration refused = handler().register(malformed, "feature/audio-codec");
        assertNull(refused.workstream());
        assertEquals(Response.Status.BAD_REQUEST, refused.failure().getStatus());
        assertTrue(ledger.entries(Kind.CONFIRMED).isEmpty());
        assertNotNull(ledger.pendingAttempt(token));
        assertEquals(1, notifier.getWorkstreams().size());

        WorkstreamRegistrationHandler.Registration created = handler().register(valid, "feature/audio-codec");
        assertNull(created.failure());
        assertNotNull(created.workstream());
        assertEquals(1, ledger.entries(Kind.CONFIRMED).size());
        assertNull(ledger.pendingAttempt(token));
    }

    /** A token cannot carry a different justification than the one it was issued for. */
    @Test(timeout = 10000)
    public void tokenIsBoundToTheJustification() {
        String token = json(handler().register(body("feature/audio-codec", JUSTIFICATION, null, null),
                "feature/audio-codec").failure()).path("confirmationToken").asText();
        JsonNode answer = json(handler().register(body("feature/audio-codec",
                JUSTIFICATION + " Also unrelated extras.", token, "no workstreams were listed for this"
                        + " repository, so there was nothing to check"), "feature/audio-codec").failure());
        assertEquals("invalid-confirmation", answer.path("refusal").asText());
        assertTrue(notifier.findWorkstreamByBranchAndRepo("feature/audio-codec", REPO) == null);
    }

    /**
     * The 2026-12-21 case: a {@code ci/} branch whose justification names the
     * existing project workstream and its tracker task is refused outright,
     * naming that workstream and telling the caller to change its branch.
     */
    @Test(timeout = 10000)
    public void ciBranchNamingAnExistingProjectWorkstreamIsRefused() {
        Workstream home = existing("project/hpc-design-enforcement", "feature");
        String linked = UUID.randomUUID().toString();
        tasks.put(home.getWorkstreamId(), List.of(linked));
        String justification = "Existing workstream " + home.getWorkstreamId().substring(0, 8)
                + " (project/hpc-design-enforcement, task " + linked.substring(0, 8)
                + ") is a docs/plan branch and cannot carry"
                + " ci/ changes, so the bootstrap needs its own workstream.";

        WorkstreamRegistrationHandler.Registration result = handler().register(
                body("ci/hpc-enforcement-bootstrap", justification, null, null), "ci/hpc-enforcement-bootstrap");

        JsonNode answer = json(result.failure());
        assertEquals("duplicate-work", answer.path("refusal").asText());
        String error = answer.path("error").asText();
        assertTrue(error.contains(home.getWorkstreamId()));
        assertTrue(error.contains("workstream_update_config(workstream_id=\"" + home.getWorkstreamId()));
        assertTrue(error.contains("default_branch=..."));
        assertTrue(answer.path("overlappingWorkstreams").get(0).path("linkedTasks").toString().contains(linked));
        assertEquals(1, notifier.getWorkstreams().size());
        assertEquals("duplicate-work", ledger.entries(Kind.REFUSED).get(0).refusal());
        assertEquals(justification, ledger.entries(Kind.REFUSED).get(0).justification());
        assertEquals(1, notices.size());
    }

    /**
     * Without naming anything, a branch sharing the project words of an
     * active workstream on the repository is refused too.
     */
    @Test(timeout = 10000)
    public void branchSharingTheTagOfAnActiveWorkstreamIsRefused() {
        Workstream home = existing("project/hpc-design-enforcement", "feature");
        lastJobs.put(home.getWorkstreamId(), NOW.minus(Duration.ofDays(2)));
        JsonNode answer = json(handler().register(body("ci/hpc-enforcement-bootstrap", JUSTIFICATION, null, null),
                "ci/hpc-enforcement-bootstrap").failure());
        assertEquals("duplicate-work", answer.path("refusal").asText());
        assertTrue(answer.path("error").asText().contains("[hpc, enforcement]"));
    }

    /** A planning document another open workstream owns, on any branch, is refused. */
    @Test(timeout = 10000)
    public void planningDocumentOwnedElsewhereIsRefused() {
        Workstream home = existing("project/other-name", "feature");
        home.setPlanningDocument("docs/design/x-design.md");
        String body = body("docs/x-edits", JUSTIFICATION, null, null)
                .replace("}", ",\"planningDocument\":\"./docs/design/x-design.md\"}");
        JsonNode answer = json(handler().register(body, "docs/x-edits").failure());
        assertEquals("duplicate-work", answer.path("refusal").asText());
        assertTrue(answer.path("error").asText().contains(home.getWorkstreamId()));
    }

    /**
     * At the cap nothing new opens, whatever the caller passes; archived
     * workstreams do not count, and the refusal lists the idlest first.
     */
    @Test(timeout = 10000)
    public void capRefusesEveryGatedRegistration() {
        Workstream idlest = null;
        for (int i = 0; i < RegistrationGate.MAX_OPEN_WORKSTREAMS; i++) {
            Workstream ws = existing("feature/w" + i + "-alpha", "feature");
            if (i == 0) idlest = ws;
            else lastJobs.put(ws.getWorkstreamId(), NOW.minus(Duration.ofHours(i)));
        }
        JsonNode answer = json(handler().register(body("feature/audio-codec", JUSTIFICATION, null, null),
                "feature/audio-codec").failure());
        assertEquals("workstream-cap", answer.path("refusal").asText());
        String error = answer.path("error").asText();
        assertTrue(error.contains("cap is 20"));
        assertTrue(error.indexOf(idlest.getWorkstreamId()) < error.indexOf("last job 2026"));

        idlest.setArchived(true);
        JsonNode below = json(handler().register(body("feature/audio-codec", JUSTIFICATION, null, null),
                "feature/audio-codec").failure());
        assertEquals("confirmation-required", below.path("refusal").asText());
    }

    /**
     * The automated paths — CI registering a pull request's branch, and a CI
     * submission creating its workstream on demand — carry no caller stamp and
     * keep working at the cap; they are recorded as unattributed.
     */
    @Test(timeout = 10000)
    public void automatedRegistrationsKeepWorkingAndAreRecorded() {
        for (int i = 0; i < RegistrationGate.MAX_OPEN_WORKSTREAMS; i++) existing("feature/w" + i, "feature");
        String ci = "{\"defaultBranch\":\"ci/qa-round\",\"repoUrl\":\"" + REPO + "\"}";
        WorkstreamRegistrationHandler.Registration pr = handler().register(ci, "ci/qa-round");
        assertNotNull(pr.workstream());

        String submit = "{\"targetBranch\":\"qa/consolidate-round\",\"repoUrl\":\"" + REPO + "\"}";
        WorkstreamRegistrationHandler.Registration onDemand =
                handler().resolveOrRegister(submit, "qa/consolidate-round", REPO, null, true);
        assertNotNull(onDemand.workstream());
        assertFalse(onDemand.existing());

        assertEquals(2, ledger.entries(Kind.CREATED).size());
        assertEquals(RegistrationLedger.UNATTRIBUTED, ledger.entries(Kind.CREATED).get(0).caller());
        assertEquals(0, ledger.registrationCount());
    }

    /** A submission forwarded by ar-manager cannot register a workstream as a side effect. */
    @Test(timeout = 10000)
    public void stampedSubmissionCannotCreateAWorkstream() {
        String submit = "{\"targetBranch\":\"feature/side-door\",\"repoUrl\":\"" + REPO
                + "\",\"registrationCaller\":\"" + CALLER + "\"}";
        WorkstreamRegistrationHandler.Registration result =
                handler().resolveOrRegister(submit, "feature/side-door", REPO, null, true);
        assertNull(result.workstream());
        assertEquals("registration-required", json(result.failure()).path("refusal").asText());
        assertTrue(notifier.getWorkstreams().isEmpty());
    }

    /**
     * An owner override lifts the duplicate refusal for exactly its branch,
     * once, and its use is recorded.
     */
    @Test(timeout = 10000)
    public void ownerOverrideLiftsTheDuplicateRefusalOnce() {
        Workstream home = existing("project/hpc-design-enforcement", "feature");
        String justification = "Bootstrap for " + home.getWorkstreamId() + " approved by the owner as separate work.";
        Entry override = ledger.append(Entry.of(Kind.OVERRIDE).withCaller("owner")
                .withTarget(null, REPO, "ci/hpc-enforcement-bootstrap").withNote("separate CI work"));
        WorkstreamRegistrationHandler.Registration created = handler().register(
                body("ci/hpc-enforcement-bootstrap", justification, null, null), "ci/hpc-enforcement-bootstrap");
        assertNotNull(created.workstream());
        assertEquals(override.id(), ledger.creationOf(created.workstream().getWorkstreamId()).override());
        assertNull(ledger.unusedOverride(REPO, "ci/hpc-enforcement-bootstrap"));

        JsonNode other = json(handler().register(body("ci/hpc-enforcement-second", justification, null, null),
                "ci/hpc-enforcement-second").failure());
        assertEquals("duplicate-work", other.path("refusal").asText());
    }

    /** A dispatch-only call is cleared without creating anything, and consumes its token. */
    @Test(timeout = 10000)
    public void dispatchOnlyClearanceCreatesNothing() {
        String first = body("project/plan-audio-codec", JUSTIFICATION, null, null)
                .replace("}", ",\"dispatchOnly\":true}");
        String token = json(handler().register(first, "project/plan-audio-codec").failure())
                .path("confirmationToken").asText();
        String second = body("project/plan-audio-codec", JUSTIFICATION, token,
                "No other workstream exists on this repository, so none could be the home.")
                .replace("}", ",\"dispatchOnly\":true}");
        WorkstreamRegistrationHandler.Registration cleared = handler().register(second, "project/plan-audio-codec");
        assertEquals(Response.Status.OK, cleared.failure().getStatus());
        assertTrue(json(cleared.failure()).path("cleared").asBoolean());
        assertTrue(notifier.getWorkstreams().isEmpty());
        assertEquals(1, ledger.entries(Kind.CLEARED).size());
        assertNull(ledger.pendingAttempt(token));
    }

    /** Issues a confirmation token for {@code branch} with {@link #JUSTIFICATION}. */
    private String tokenFor(String branch) {
        return json(handler().register(body(branch, JUSTIFICATION, null, null), branch).failure())
                .path("confirmationToken").asText();
    }

    /**
     * Registers a workstream on another repository that lists {@link #REPO}
     * as a dependent repository on {@code branch}, so a registration of
     * {@code branch} on {@link #REPO} is answered with it.
     */
    private Workstream coveringDownstream(String branch) {
        Workstream ws = new Workstream(null, "#w-downstream");
        ws.setDefaultBranch(branch);
        ws.setRepoUrl("git@github.com:almostrealism/downstream.git");
        ws.setDependentRepos(List.of(REPO));
        ws.setKind("feature");
        notifier.registerWorkstream(ws);
        return ws;
    }

    /**
     * A gated first call for a branch another workstream already covers as a
     * dependent repository is answered with that workstream: no token is
     * issued, nothing is created, and the call is recorded as EXISTING.
     */
    @Test(timeout = 10000)
    public void dependentRepoMatchIsRecordedAsExistingWithoutAToken() {
        Workstream downstream = coveringDownstream("feature/audio-codec");

        WorkstreamRegistrationHandler.Registration result = handler(msg -> { }, (repo, branch) -> null)
                .register(body("feature/audio-codec", JUSTIFICATION, null, null), "feature/audio-codec");

        assertNull(result.failure());
        assertTrue(result.matchedAsDependentRepo());
        assertEquals(downstream.getWorkstreamId(), result.workstream().getWorkstreamId());
        assertEquals(1, notifier.getWorkstreams().size());
        assertTrue(ledger.entries(Kind.ATTEMPT).isEmpty());
        List<Entry> existing = ledger.entries(Kind.EXISTING);
        assertEquals(1, existing.size());
        assertEquals(downstream.getWorkstreamId(), existing.get(0).workstreamId());
        assertEquals(CALLER, existing.get(0).caller());
        assertEquals("feature/audio-codec", existing.get(0).branch());
    }

    /**
     * A confirming call that finds the branch has since become covered as a
     * dependent repository is answered with the covering workstream before
     * the gate: its token is not spent, nothing is recorded as confirmed, and
     * the reuse is recorded as EXISTING rather than left without an outcome.
     */
    @Test(timeout = 10000)
    public void confirmingCallAnsweredByADependentRepoMatchDoesNotSpendTheToken() {
        String token = tokenFor("feature/audio-codec");
        Workstream downstream = coveringDownstream("feature/audio-codec");

        WorkstreamRegistrationHandler.Registration result = handler(msg -> { }, (repo, branch) -> null)
                .register(body("feature/audio-codec", JUSTIFICATION, token, EMPTY_STATEMENT),
                        "feature/audio-codec");

        assertNull(result.failure());
        assertTrue(result.matchedAsDependentRepo());
        assertEquals(downstream.getWorkstreamId(), result.workstream().getWorkstreamId());
        assertTrue(ledger.entries(Kind.CONFIRMED).isEmpty());
        assertNotNull(ledger.pendingAttempt(token));
        assertEquals(0, ledger.registrationCount());
        assertEquals(downstream.getWorkstreamId(), ledger.entries(Kind.EXISTING).get(0).workstreamId());
    }

    /**
     * A dependent-repo owner whose primary repository has no open pull request
     * on the branch still owns it — its jobs commit to the branch either way —
     * so the gated call is answered with that owner before the gate: no token
     * is issued, nothing is created, and the reuse is recorded as EXISTING.
     */
    @Test(timeout = 10000)
    public void dependentRepoOwnerWithoutOpenPullRequestIsReusedBeforeTheGate() {
        Workstream downstream = coveringDownstream("feature/audio-codec");

        WorkstreamRegistrationHandler.Registration result = handler(msg -> { }, (repo, branch) -> List.of())
                .register(body("feature/audio-codec", JUSTIFICATION, null, null), "feature/audio-codec");

        assertNull(result.failure());
        assertTrue(result.matchedAsDependentRepo());
        assertEquals(downstream.getWorkstreamId(), result.workstream().getWorkstreamId());
        assertEquals(1, notifier.getWorkstreams().size());
        assertEquals(1, ledger.entries(Kind.EXISTING).size());
        assertTrue(ledger.entries(Kind.ATTEMPT).isEmpty());
    }

    /** A statement long enough to confirm when no workstream was listed. */
    private static final String EMPTY_STATEMENT =
            "No other workstream exists on this repository, so none could be the home.";

    /**
     * Gate entries are stamped with the gate's clock, and a token is valid for
     * exactly {@link RegistrationGate#TOKEN_LIFETIME} of that clock: at the
     * boundary it still confirms; one second past it, it is refused.
     */
    @Test(timeout = 10000)
    public void tokenExpiresByTheGateClock() {
        String token = tokenFor("feature/audio-codec");
        Entry attempt = ledger.entries(Kind.ATTEMPT).get(0);
        assertEquals(NOW, attempt.time());

        clock.advance(RegistrationGate.TOKEN_LIFETIME.plusSeconds(1));
        JsonNode expired = json(handler().register(body("feature/audio-codec", JUSTIFICATION, token,
                EMPTY_STATEMENT), "feature/audio-codec").failure());
        assertEquals("invalid-confirmation", expired.path("refusal").asText());
        assertTrue(expired.path("error").asText().contains("expired"));
        assertEquals(NOW.plus(RegistrationGate.TOKEN_LIFETIME).plusSeconds(1),
                ledger.entries(Kind.REFUSED).get(0).time());
        assertTrue(notifier.getWorkstreams().isEmpty());

        String fresh = tokenFor("feature/audio-codec");
        clock.advance(RegistrationGate.TOKEN_LIFETIME);
        WorkstreamRegistrationHandler.Registration created = handler().register(
                body("feature/audio-codec", JUSTIFICATION, fresh, EMPTY_STATEMENT), "feature/audio-codec");
        assertNotNull(created.workstream());
        assertEquals(clock.instant(), ledger.creationOf(created.workstream().getWorkstreamId()).time());
    }

    /**
     * The token is bound to the verified label of the caller, not to the
     * client-sent session id after {@code #}: another session of the same
     * label may confirm, another label may not.
     */
    @Test(timeout = 10000)
    public void tokenIsBoundToTheVerifiedCallerLabel() {
        String token = tokenFor("feature/audio-codec");
        String otherLabel = body("feature/audio-codec", JUSTIFICATION, token, EMPTY_STATEMENT)
                .replace(CALLER, "ar-manager:someone-else#session-1");
        JsonNode refused = json(handler().register(otherLabel, "feature/audio-codec").failure());
        assertEquals("invalid-confirmation", refused.path("refusal").asText());
        assertTrue(refused.path("error").asText().contains("different caller"));

        String otherSession = body("feature/audio-codec", JUSTIFICATION, token, EMPTY_STATEMENT)
                .replace(CALLER, "ar-manager:orchestrator#session-2");
        WorkstreamRegistrationHandler.Registration created = handler().register(otherSession, "feature/audio-codec");
        assertNull(created.failure());
        assertNotNull(created.workstream());

        String statement = created.workstream().getWorkstreamId()
                + " carries the first codec; this second codec shares no code or plan with it.";
        String noSession = body("feature/second-codec", JUSTIFICATION, tokenFor("feature/second-codec"),
                statement).replace(CALLER, "ar-manager:orchestrator");
        assertNotNull(handler().register(noSession, "feature/second-codec").workstream());
    }

    /**
     * A ledger that cannot be written after the workstream is created does
     * not fail the registration: the workstream exists and is returned, and
     * only its creation entry is missing. The handler's log line says why the
     * write failed: it names the ledger file and carries the I/O cause.
     */
    @Test(timeout = 10000)
    public void ledgerWriteFailureAfterCreationDoesNotFailRegistration() throws IOException {
        File dataDirectory = Files.createTempDirectory("registration-gate").toFile();
        File blocked = new File(dataDirectory, RegistrationLedger.FILE_NAME);
        dataDirectory.deleteOnExit();
        assertTrue(blocked.mkdir());
        blocked.deleteOnExit();
        gate.openLedger(dataDirectory);

        List<String> logged = new ArrayList<>();
        String ci = "{\"defaultBranch\":\"ci/qa-round\",\"repoUrl\":\"" + REPO + "\"}";
        WorkstreamRegistrationHandler.Registration pr = handler(logged::add).register(ci, "ci/qa-round");
        assertNull(pr.failure());
        assertNotNull(pr.workstream());
        assertNotNull(notifier.findWorkstreamByBranchAndRepo("ci/qa-round", REPO));
        assertTrue(gate.ledger().entries(Kind.CREATED).isEmpty());

        String failure = logged.stream().filter(line -> line.startsWith("Registration ledger write failed"))
                .findFirst().orElse(null);
        assertNotNull("the handler must log the ledger write failure", failure);
        assertTrue(failure, failure.contains(pr.workstream().getWorkstreamId()));
        assertTrue(failure, failure.contains(blocked.getPath()));
        assertTrue(failure, failure.contains("java.io.FileNotFoundException"));

        Optional<String> reason = gate.recordCreated(ci, pr.workstream(), null);
        assertTrue(reason.isPresent());
        assertTrue(reason.get(), reason.get().contains(blocked.getPath()));
        assertTrue(reason.get(), reason.get().contains("java.io.FileNotFoundException"));
    }

    /**
     * A creation the ledger can record reports no failure and adds exactly
     * one {@link Kind#CREATED} entry for the workstream.
     */
    @Test(timeout = 10000)
    public void recordedCreationReportsNoFailure() {
        String ci = "{\"defaultBranch\":\"ci/qa-round\",\"repoUrl\":\"" + REPO + "\"}";
        List<String> logged = new ArrayList<>();
        WorkstreamRegistrationHandler.Registration pr = handler(logged::add).register(ci, "ci/qa-round");
        assertNotNull(pr.workstream());
        assertTrue(logged.stream().noneMatch(line -> line.startsWith("Registration ledger write failed")));
        assertEquals(1, gate.ledger().entries(Kind.CREATED).size());

        assertFalse(gate.recordCreated(ci, pr.workstream(), null).isPresent());
        assertEquals(2, gate.ledger().entries(Kind.CREATED).size());
        assertEquals(pr.workstream().getWorkstreamId(), gate.ledger().entries(Kind.CREATED).get(1).workstreamId());
    }

    /** The project tag ignores the branch prefix, numbers and generic words. */
    @Test(timeout = 10000)
    public void tagWordsIgnoreThePrefixAndGenericWords() {
        assertEquals(List.of("hpc", "enforcement", "bootstrap"),
                RegistrationGate.tagWords("ci/hpc-enforcement-bootstrap"));
        assertEquals(List.of("consolidate"), RegistrationGate.tagWords("qa/consolidate-17-0605"));
    }
}
