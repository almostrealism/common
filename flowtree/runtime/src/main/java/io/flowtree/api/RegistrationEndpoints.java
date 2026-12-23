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

import com.fasterxml.jackson.databind.node.ObjectNode;
import fi.iki.elonen.NanoHTTPD;
import fi.iki.elonen.NanoHTTPD.IHTTPSession;
import fi.iki.elonen.NanoHTTPD.Method;
import fi.iki.elonen.NanoHTTPD.Response;
import io.flowtree.JsonFieldExtractor;
import io.flowtree.slack.NotifierRegistry;
import io.flowtree.slack.SlackNotifier;
import io.flowtree.tracker.TrackerService;
import io.flowtree.workstream.RegistrationLedger;
import io.flowtree.workstream.RegistrationLedger.Entry;
import io.flowtree.workstream.RegistrationLedger.Kind;
import org.almostrealism.io.ConsoleFeatures;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The controller's workstream registration record and the owner's controls
 * over it, served under {@value #PATH}.
 *
 * <ul>
 *   <li>{@code GET {@value #PATH}} — every recorded registration, with the
 *       counts of attributed registrations and judged violations.</li>
 *   <li>{@code GET {@value #PATH}/audit} — the {@link SplitAudit} of the open
 *       workstreams.</li>
 *   <li>{@code POST {@value #PATH}/audit} — posts that audit to the owner.</li>
 *   <li>{@code POST {@value #PATH}/override} — {@code {"repoUrl","branch","reason"}}:
 *       a one-time owner approval of a registration the duplicate check would
 *       refuse.</li>
 *   <li>{@code POST {@value #PATH}/verdict} —
 *       {@code {"workstreamId","verdict","note"}}: the owner's judgement of a
 *       past registration, {@code violation} or {@code legitimate}.</li>
 * </ul>
 *
 * <p>The three {@code POST} routes are the owner's and require the
 * {@value #OWNER_SECRET_HEADER} header to equal the secret in the
 * {@value #OWNER_SECRET_ENV} environment variable of the controller process.
 * The secret is held by the controller alone; no agent environment carries it
 * and no ar-manager tool calls these routes, so an override or a verdict is
 * something only the owner can do, outside an agent session. When the variable
 * is unset the routes refuse every request. Each use is itself appended to the
 * record. Nothing here edits or removes an entry.</p>
 *
 * <p>This type also builds the {@link RegistrationGate} over the controller's
 * live facts, roots the record in the data directory, and posts the audit to
 * the owner weekly when it finds anything.</p>
 *
 * @author Michael Murray
 */
final class RegistrationEndpoints implements ConsoleFeatures {

    /** Route prefix. */
    static final String PATH = "/api/workstream-registrations";

    /** Environment variable holding the owner's secret. */
    static final String OWNER_SECRET_ENV = "AR_REGISTRATION_OWNER_SECRET";

    /** Header carrying the owner's secret (NanoHTTPD lower-cases header names). */
    static final String OWNER_SECRET_HEADER = "x-owner-secret";

    /** The shortest reason accepted for an owner override. */
    static final int MIN_OVERRIDE_REASON = 10;

    /** Days between scheduled audits. */
    private static final long AUDIT_PERIOD_DAYS = 7;

    /** Workspace notifiers: the workstreams, their jobs, and the owners' channels. */
    private final NotifierRegistry notifiers;
    /** Reads a request body. */
    private final Function<IHTTPSession, String> readBody;
    /** The owner's secret, or {@code null} when none is configured. */
    private final Supplier<String> ownerSecret;
    /** The gate built over the controller's facts; it owns the registration record. */
    private final RegistrationGate gate;
    /** Runs the weekly audit; {@code null} until {@link #open(File)}. */
    private ScheduledExecutorService auditSchedule;

    /**
     * Creates the endpoints over the controller's facts.
     *
     * @param notifiers   the workspace notifiers
     * @param tracker     the tracker service, or a supplier of {@code null} when none is configured
     * @param readBody    reads a request body
     * @param ownerSecret the owner's secret, or a supplier of {@code null}
     * @param clock       the clock
     */
    RegistrationEndpoints(NotifierRegistry notifiers, Supplier<TrackerService> tracker,
                          Function<IHTTPSession, String> readBody, Supplier<String> ownerSecret, Clock clock) {
        this.notifiers = notifiers;
        this.readBody = readBody;
        this.ownerSecret = ownerSecret;
        this.gate = new RegistrationGate(new RegistrationLedger(), () -> notifiers.allWorkstreams().values(),
                notifiers::workspaceOf, notifiers::lastJobAt, id -> linkedTasks(tracker.get(), id),
                this::postToOwner, clock);
    }

    /**
     * Creates the endpoints reading the owner's secret from {@value #OWNER_SECRET_ENV}.
     *
     * @param notifiers the workspace notifiers
     * @param tracker   the tracker service supplier
     * @param readBody  reads a request body
     */
    RegistrationEndpoints(NotifierRegistry notifiers, Supplier<TrackerService> tracker,
                          Function<IHTTPSession, String> readBody) {
        this(notifiers, tracker, readBody, () -> System.getenv(OWNER_SECRET_ENV), Clock.systemUTC());
    }

    /** Returns the gate registrations pass through. */
    RegistrationGate gate() { return gate; }

    /**
     * Roots the record in the controller's data directory and starts the
     * weekly audit. A second call replaces the record and keeps the schedule.
     *
     * @param dataDirectory the controller's data directory
     */
    synchronized void open(File dataDirectory) {
        gate.openLedger(dataDirectory);
        if (auditSchedule != null) return;
        auditSchedule = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "workstream-split-audit");
            thread.setDaemon(true);
            return thread;
        });
        auditSchedule.scheduleAtFixedRate(this::postAuditIfAny, 1, AUDIT_PERIOD_DAYS, TimeUnit.DAYS);
    }

    /**
     * Answers a request under {@value #PATH}, or returns {@code null} for any other.
     *
     * @param method  the HTTP method
     * @param uri     the request path
     * @param session the session
     * @return the response, or {@code null}
     */
    Response handleIfMatches(Method method, String uri, IHTTPSession session) {
        if (!uri.equals(PATH) && !uri.startsWith(PATH + "/")) return null;
        String sub = uri.substring(PATH.length());
        if (Method.GET.equals(method) && sub.isEmpty()) return json(Response.Status.OK, listing());
        if (Method.GET.equals(method) && "/audit".equals(sub)) return json(Response.Status.OK, gate.audit().toJson());
        if (!Method.POST.equals(method)) return null;
        if (!"/audit".equals(sub) && !"/override".equals(sub) && !"/verdict".equals(sub)) return null;
        Response refused = requireOwner(session);
        if (refused != null) return refused;
        String body = readBody.apply(session);
        if (body == null) return error(Response.Status.BAD_REQUEST, "Failed to read request body");
        if ("/audit".equals(sub)) return postAudit();
        if ("/override".equals(sub)) return override(body);
        return verdict(body);
    }

    /**
     * Lists the whole record.
     */
    private ObjectNode listing() {
        RegistrationLedger record = gate.ledger();
        ObjectNode node = JsonFieldExtractor.MAPPER.createObjectNode();
        node.put("ok", true);
        node.put("registrations", record.registrationCount());
        node.put("judgedViolations", record.violationCount());
        node.set("entries", record.toJson());
        return node;
    }

    /**
     * Records an owner override for one repository and branch.
     */
    private Response override(String body) {
        String repoUrl = JsonFieldExtractor.extractString(body, "repoUrl");
        String branch = JsonFieldExtractor.extractString(body, "branch");
        String reason = JsonFieldExtractor.extractString(body, "reason");
        if (branch == null || branch.isBlank()) return error(Response.Status.BAD_REQUEST, "branch is required");
        if (reason == null || reason.trim().length() < MIN_OVERRIDE_REASON) {
            return error(Response.Status.BAD_REQUEST, "reason is required (at least "
                    + MIN_OVERRIDE_REASON + " characters); it is recorded with the override");
        }
        Entry entry = gate.ledger().append(Entry.of(Kind.OVERRIDE).withCaller("owner")
                .withTarget(null, repoUrl, branch).withNote(reason.trim()));
        postToOwner(null, "Owner override recorded for branch " + branch + " of " + repoUrl
                + ": the next registration of exactly this branch skips the duplicate check. Reason: " + reason.trim());
        ObjectNode node = JsonFieldExtractor.MAPPER.createObjectNode();
        node.put("ok", true);
        node.set("override", entry.toJson());
        return json(Response.Status.OK, node);
    }

    /**
     * Records an owner verdict on a past registration.
     */
    private Response verdict(String body) {
        String workstreamId = JsonFieldExtractor.extractString(body, "workstreamId");
        String verdict = JsonFieldExtractor.extractString(body, "verdict");
        if (workstreamId == null || workstreamId.isBlank()) {
            return error(Response.Status.BAD_REQUEST, "workstreamId is required");
        }
        if (!RegistrationLedger.VIOLATION.equals(verdict) && !RegistrationLedger.LEGITIMATE.equals(verdict)) {
            return error(Response.Status.BAD_REQUEST, "verdict must be '" + RegistrationLedger.VIOLATION
                    + "' or '" + RegistrationLedger.LEGITIMATE + "'");
        }
        RegistrationLedger record = gate.ledger();
        Entry entry = record.append(Entry.of(Kind.VERDICT).withCaller("owner").withWorkstream(workstreamId)
                .withVerdict(verdict, JsonFieldExtractor.extractString(body, "note")));
        ObjectNode node = JsonFieldExtractor.MAPPER.createObjectNode();
        node.put("ok", true);
        node.set("verdict", entry.toJson());
        node.put("judgedViolations", record.violationCount());
        return json(Response.Status.OK, node);
    }

    /**
     * Posts the audit to the owner and answers with it.
     */
    private Response postAudit() {
        SplitAudit audit = gate.audit();
        ObjectNode node = audit.toJson();
        node.put("ownerNotified", postToEveryOwner(audit.toText()));
        return json(Response.Status.OK, node);
    }

    /**
     * Posts the audit to the owner when it reports anything; the weekly task.
     */
    private void postAuditIfAny() {
        try {
            SplitAudit audit = gate.audit();
            if (!audit.suspects().isEmpty()) postToEveryOwner(audit.toText());
        } catch (RuntimeException e) {
            warn("Scheduled workstream split audit failed: " + e.getMessage());
        }
    }

    /**
     * Refuses a request that does not carry the owner's secret.
     *
     * @return the refusal, or {@code null} when the secret matches
     */
    private Response requireOwner(IHTTPSession session) {
        String expected = ownerSecret.get();
        if (expected == null || expected.isEmpty()) {
            return error(Response.Status.FORBIDDEN, "Owner controls are not configured on this controller ("
                    + OWNER_SECRET_ENV + " is unset).");
        }
        String presented = session.getHeaders().get(OWNER_SECRET_HEADER);
        if (presented == null || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                presented.getBytes(StandardCharsets.UTF_8))) {
            return error(Response.Status.FORBIDDEN, "This route is the owner's and requires the owner's secret.");
        }
        return null;
    }

    /**
     * Posts a notice to the owner of a workspace: its notifier's default channel.
     *
     * @param workspaceId the workspace, or {@code null} for the primary one
     * @param text        the notice
     * @return whether it was posted
     */
    private boolean postToOwner(String workspaceId, String text) {
        return post(notifiers.notifierForWorkspace(workspaceId), text);
    }

    /**
     * Posts a notice to the owner of every workspace.
     *
     * @param text the notice
     * @return whether it reached at least one
     */
    private boolean postToEveryOwner(String text) {
        Set<SlackNotifier> targets = new LinkedHashSet<>(notifiers.notifiersByWorkspace().values());
        if (targets.isEmpty() && notifiers.primary() != null) targets.add(notifiers.primary());
        boolean any = false;
        for (SlackNotifier n : targets) any |= post(n, text);
        return any;
    }

    /** Posts to a notifier's default channel; {@code false} when it has none or the post failed. */
    private static boolean post(SlackNotifier notifier, String text) {
        if (notifier == null) return false;
        String channel = notifier.getDefaultChannelId();
        return channel != null && !channel.isEmpty() && notifier.postMessage(channel, text) != null;
    }

    /**
     * Returns the ids of the open tracker tasks linked to a workstream; empty
     * when there is no tracker or it cannot be asked.
     */
    private List<String> linkedTasks(TrackerService tracker, String workstreamId) {
        if (tracker == null) return List.of();
        try {
            List<String> ids = new ArrayList<>();
            tracker.openLinkedTasks(workstreamId).tasks().forEach(t -> ids.add(t.id()));
            return ids;
        } catch (IOException e) {
            warn("Could not list the tracker tasks of " + workstreamId + ": " + e.getMessage());
            return List.of();
        }
    }

    /** Answers with a JSON body. */
    private static Response json(Response.Status status, ObjectNode body) {
        return NanoHTTPD.newFixedLengthResponse(status, "application/json", body.toString());
    }

    /** Answers with {@code {"ok":false,"error":message}}. */
    private static Response error(Response.Status status, String message) {
        ObjectNode node = JsonFieldExtractor.MAPPER.createObjectNode();
        node.put("ok", false);
        node.put("error", message);
        return json(status, node);
    }
}
