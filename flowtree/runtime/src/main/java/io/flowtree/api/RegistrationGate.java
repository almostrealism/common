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

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import fi.iki.elonen.NanoHTTPD;
import fi.iki.elonen.NanoHTTPD.Response;
import io.flowtree.JsonFieldExtractor;
import io.flowtree.workstream.RegistrationLedger;
import io.flowtree.workstream.RegistrationLedger.Entry;
import io.flowtree.workstream.RegistrationLedger.Kind;
import io.flowtree.workstream.Workstream;

import java.io.File;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Decides whether a workstream registration made through the agent-facing
 * token boundary may proceed, and records every decision in the
 * {@link RegistrationLedger}.
 *
 * <p>A workstream is one body of work that lives for many days. The owner's
 * rule is that work which already has a home is carried there, and the gate
 * exists because registrations by an orchestrating agent have repeatedly split
 * one body of work across several workstreams, each time with a plausible
 * justification that turned out to be false. The gate therefore rests only on
 * facts the controller holds — the existing workstreams, their branches,
 * repositories, planning documents, recent jobs and linked tracker tasks — and
 * treats the caller's justification as evidence to record, never as a key that
 * opens it.</p>
 *
 * <p>A registration is gated when its request carries {@value #CALLER_FIELD},
 * which ar-manager attaches to every registration it forwards from the
 * verified token identity of its caller. A caller cannot remove it, because
 * ar-manager writes the body. Registrations that do not pass through ar-manager
 * — CI registering a pull request's branch, the scheduled QA and planning
 * rounds, the remediation dispatcher — carry no such field and are not gated;
 * they are recorded as {@link RegistrationLedger#UNATTRIBUTED} when they create
 * a workstream.</p>
 *
 * <p>For a gated registration, in order:</p>
 * <ol>
 *   <li>A justification shorter than {@value #MIN_JUSTIFICATION_LENGTH}
 *       characters is refused.</li>
 *   <li>A workspace already holding {@value #MAX_OPEN_WORKSTREAMS} non-archived
 *       workstreams refuses every new one, listing the oldest and idlest. No
 *       caller-supplied value lifts this cap; the owner lifts it by archiving.</li>
 *   <li>A registration that duplicates existing work is refused, naming the
 *       existing workstream and telling the caller to change that workstream's
 *       branch instead: when its justification, plan instructions or planning
 *       document names a non-archived feature workstream (its id, an 8-character
 *       prefix of it, or its branch) or a tracker task linked to one; when its
 *       planning document is already another non-archived workstream's on the
 *       same repository; or when a non-archived feature workstream on the same
 *       repository shares at least {@value #SHARED_TAG_WORDS} words of its
 *       project tag (the branch name after its first segment) and ran a job
 *       within {@link #RELATED_ACTIVITY_WINDOW}. Only an owner override
 *       recorded for exactly this repository and branch lifts this refusal.</li>
 *   <li>Otherwise the first call is refused with a confirmation token, the
 *       justification quoted back, the most likely overlapping workstreams and
 *       the record of past registrations. Only a second call with that token,
 *       the same justification, and a statement that names every listed
 *       workstream and says why it is not the home, proceeds.</li>
 * </ol>
 *
 * <p>Every call — refused, pending confirmation, confirmed — is recorded and
 * announced to the owner in the workspace's notification channel, so the
 * owner hears of it from the controller and not only from the caller.</p>
 *
 * @author Michael Murray
 * @see RegistrationLedger
 */
final class RegistrationGate {

    /** Request field carrying the verified caller identity; its presence makes a registration gated. */
    static final String CALLER_FIELD = "registrationCaller";

    /** The most non-archived workstreams one workspace may hold before registration is refused. */
    static final int MAX_OPEN_WORKSTREAMS = 20;

    /** The shortest justification accepted. */
    static final int MIN_JUSTIFICATION_LENGTH = 40;

    /** The shortest second-call statement accepted. */
    static final int MIN_STATEMENT_LENGTH = 40;

    /** How many of the most likely overlapping workstreams a confirmation must account for. */
    static final int CANDIDATES_TO_CHECK = 5;

    /** Project-tag words two branches must share to count as the same project. */
    static final int SHARED_TAG_WORDS = 2;

    /** How recently a related workstream must have run a job for a new one to duplicate it. */
    static final Duration RELATED_ACTIVITY_WINDOW = Duration.ofDays(14);

    /** How long a confirmation token stays valid. */
    static final Duration TOKEN_LIFETIME = Duration.ofHours(1);

    /** How many workstreams a cap refusal lists. */
    private static final int CAP_LISTING = 10;

    /** How many past registrations a response quotes. */
    private static final int HISTORY_LISTING = 10;

    /** The owner's own estimate of how many orchestrator registrations split existing work. */
    private static final String OWNER_ESTIMATE = "about 90%";

    /** The problem reported for a token that was never issued or has already been consumed. */
    private static final String USED_TOKEN = "The confirmation token is unknown or has already been used.";

    /** Source of confirmation tokens. */
    private static final SecureRandom RANDOM = new SecureRandom();

    /** The ledger every decision is recorded in; replaced once by {@link #openLedger(File)}. */
    private volatile RegistrationLedger ledger;
    /** Every workstream the controller holds, archived ones included. */
    private final Supplier<Collection<Workstream>> workstreams;
    /** The workspace a workstream belongs to, or {@code null} when unknown. */
    private final Function<Workstream, String> workspaceOf;
    /** When a workstream last ran a job, or {@code null} when none is recorded. */
    private final Function<String, Instant> lastJobAt;
    /** The ids of the open tracker tasks linked to a workstream; empty when unknown. */
    private final Function<String, List<String>> linkedTasks;
    /** Posts a notice to the owner of a workspace; answers whether it was delivered. */
    private final BiPredicate<String, String> ownerNotice;
    /** The clock the gate reads. */
    private final Clock clock;

    /**
     * Creates a gate over the controller's facts.
     *
     * @param ledger      the ledger decisions are recorded in until {@link #openLedger(File)}
     * @param workstreams every workstream the controller holds
     * @param workspaceOf the workspace of a workstream
     * @param lastJobAt   when a workstream last ran a job
     * @param linkedTasks the open tracker tasks linked to a workstream
     * @param ownerNotice posts {@code (workspaceId, text)} to the owner
     * @param clock       the clock
     */
    RegistrationGate(RegistrationLedger ledger, Supplier<Collection<Workstream>> workstreams,
                     Function<Workstream, String> workspaceOf, Function<String, Instant> lastJobAt,
                     Function<String, List<String>> linkedTasks, BiPredicate<String, String> ownerNotice,
                     Clock clock) {
        this.ledger = ledger;
        this.workstreams = workstreams;
        this.workspaceOf = workspaceOf;
        this.lastJobAt = lastJobAt;
        this.linkedTasks = linkedTasks;
        this.ownerNotice = ownerNotice;
        this.clock = clock;
    }

    /** Returns the ledger the gate records in. */
    RegistrationLedger ledger() { return ledger; }

    /**
     * Roots the gate's ledger in the controller's data directory, loading the
     * entries already recorded there. Entries recorded before this call, while
     * the data directory was unknown, stay in memory only.
     *
     * @param dataDirectory the controller's data directory
     */
    void openLedger(File dataDirectory) {
        this.ledger = new RegistrationLedger(new File(dataDirectory, RegistrationLedger.FILE_NAME));
    }

    /**
     * Audits the open feature workstreams for splits of one body of work, by
     * the rules this gate applies to new registrations: each is judged as of
     * the moment it was registered, against the workstreams that already
     * existed then.
     *
     * @return the report
     */
    SplitAudit audit() {
        RegistrationLedger record = ledger;
        Instant now = clock.instant();
        Map<String, String> verdicts = record.verdicts();
        List<SplitAudit.Suspect> suspects = new ArrayList<>();
        for (Workstream ws : workstreams.get()) {
            if (ws.isArchived() || !"feature".equals(ws.getKind())) continue;
            Entry created = record.creationOf(ws.getWorkstreamId());
            Instant registeredAt = created == null ? now : created.time();
            List<Overlap> related = new ArrayList<>();
            for (Overlap o : overlaps(Request.registered(ws, created), registeredAt, ws.getWorkstreamId())) {
                if (!o.duplicate()) continue;
                Entry otherCreated = record.creationOf(o.id());
                if (otherCreated != null && otherCreated.time().isAfter(registeredAt)) continue;
                related.add(o);
            }
            if (!related.isEmpty()) {
                suspects.add(new SplitAudit.Suspect(ws, created, related, verdicts.get(ws.getWorkstreamId())));
            }
        }
        return new SplitAudit(suspects, now);
    }

    /**
     * Returns whether a registration request came through the token boundary
     * and is therefore gated.
     *
     * @param body the request body
     * @return {@code true} when the body carries a non-blank {@value #CALLER_FIELD}
     */
    static boolean isGated(String body) {
        String caller = JsonFieldExtractor.extractString(body, CALLER_FIELD);
        return caller != null && !caller.isBlank();
    }

    /**
     * A gated registration request.
     *
     * @param caller           the verified caller identity
     * @param workspaceId      the target workspace, or {@code null}
     * @param repoUrl          the repository, or {@code null}
     * @param branch           the branch
     * @param justification    the caller's justification
     * @param planInstructions the plan instructions, or {@code null}
     * @param planningDocument the planning document, or {@code null}
     * @param token            the confirmation token of a second call, or {@code null}
     * @param statement        the second call's statement of the workstreams checked, or {@code null}
     * @param dispatchOnly     whether the caller only asks to be cleared to dispatch a workflow
     *                         that registers the workstream itself
     */
    record Request(String caller, String workspaceId, String repoUrl, String branch,
                   String justification, String planInstructions, String planningDocument,
                   String token, String statement, boolean dispatchOnly) {

        /**
         * Reads a request from a registration body.
         *
         * @param body        the request body
         * @param branch      the branch to register
         * @param workspaceId the resolved target workspace
         * @return the request
         */
        static Request from(String body, String branch, String workspaceId) {
            return new Request(JsonFieldExtractor.extractString(body, CALLER_FIELD), workspaceId,
                    JsonFieldExtractor.extractString(body, "repoUrl"), branch,
                    trimmed(JsonFieldExtractor.extractString(body, "justification")),
                    JsonFieldExtractor.extractString(body, "planInstructions"),
                    JsonFieldExtractor.extractString(body, "planningDocument"),
                    trimmed(JsonFieldExtractor.extractString(body, "confirmationToken")),
                    trimmed(JsonFieldExtractor.extractString(body, "checkedStatement")),
                    JsonFieldExtractor.extractBoolean(body, "dispatchOnly"));
        }

        /**
         * Reconstructs the request an existing workstream was registered with:
         * its recorded caller and justification, and its current repository,
         * branch, plan instructions and planning document.
         *
         * @param workstream the existing workstream
         * @param created    its {@link Kind#CREATED} entry, or {@code null} when it predates the record
         * @return the request
         */
        static Request registered(Workstream workstream, Entry created) {
            return new Request(created == null ? RegistrationLedger.UNATTRIBUTED : created.caller(),
                    workstream.getWorkspaceId(), workstream.getRepoUrl(), workstream.getDefaultBranch(),
                    created == null ? null : created.justification(), workstream.getPlanInstructions(),
                    workstream.getPlanningDocument(), null, null, false);
        }

        /** Returns the text the duplicate check searches: justification, plan instructions, planning document. */
        String searchedText() {
            return (orEmpty(justification) + "\n" + orEmpty(planInstructions) + "\n"
                    + orEmpty(planningDocument)).toLowerCase();
        }

        /**
         * Returns a ledger entry of {@code kind} describing this request.
         *
         * @param kind the kind of entry
         * @param time when the entry is recorded, read from the gate's clock
         * @return the entry
         */
        Entry entry(Kind kind, Instant time) {
            return Entry.of(kind).withTime(time).withCaller(caller).withTarget(workspaceId, repoUrl, branch)
                    .withText(justification, statement);
        }
    }

    /**
     * An existing workstream the gate found related to a request.
     *
     * @param workstream the existing workstream
     * @param reasons    why it is related, in plain words
     * @param duplicate  whether any reason makes the request a duplicate of it
     * @param score      the ranking score; higher is a likelier home for the work
     * @param lastJob    when it last ran a job, or {@code null}
     */
    record Overlap(Workstream workstream, List<String> reasons, boolean duplicate, int score, Instant lastJob) {

        /** Returns the workstream id. */
        String id() { return workstream.getWorkstreamId(); }
    }

    /**
     * What the gate decided.
     *
     * @param proceeds     whether the registration may go on to create a workstream
     * @param body         the JSON answer for a refusal or clearance, or the fields to merge into
     *                     the success answer
     * @param entry        the ledger entry recorded for this call
     * @param overrideId   id of the owner override used, or {@code null}
     * @param dispatchOnly whether the call only asked to be cleared to dispatch
     */
    record Decision(boolean proceeds, ObjectNode body, Entry entry, String overrideId, boolean dispatchOnly) {

        /**
         * Returns the HTTP answer for a decision that does not create a
         * workstream: a 409 for a refusal, a 200 for a dispatch clearance.
         *
         * @return the response
         */
        Response response() {
            Response.Status status = proceeds ? Response.Status.OK : Response.Status.CONFLICT;
            return NanoHTTPD.newFixedLengthResponse(status, "application/json", body.toString());
        }
    }

    /**
     * Evaluates a gated registration and records the decision.
     *
     * @param request the request
     * @return the decision
     */
    Decision evaluate(Request request) {
        if (request.justification() == null || request.justification().length() < MIN_JUSTIFICATION_LENGTH) {
            return refuse(request, "justification-too-short", "workstream_register requires a justification"
                    + " of at least " + MIN_JUSTIFICATION_LENGTH + " characters naming the project, why no"
                    + " existing workstream is its home, and the expected span of the work.", List.of());
        }

        List<Workstream> inWorkspace = liveInWorkspace(request.workspaceId());
        if (inWorkspace.size() >= MAX_OPEN_WORKSTREAMS) {
            return refuse(request, "workstream-cap", capMessage(inWorkspace), List.of());
        }

        List<Overlap> overlaps = overlaps(request, clock.instant(), null);
        List<Overlap> duplicates = overlaps.stream().filter(Overlap::duplicate).toList();
        Entry override = ledger().unusedOverride(request.repoUrl(), request.branch());
        if (!duplicates.isEmpty() && override == null) {
            return refuse(request, "duplicate-work", duplicateMessage(duplicates), duplicates);
        }
        if (override != null) {
            Entry entry = request.dispatchOnly()
                    ? ledger().append(request.entry(Kind.CLEARED, clock.instant()).withOverride(override.id())
                        .withOverlaps(ids(duplicates)))
                    : null;
            ObjectNode body = baseBody(request, true, null, null, duplicates);
            body.put("ownerOverride", override.id());
            if (request.dispatchOnly()) body.put("cleared", true);
            notifyOwner(request, "cleared by an owner override", duplicates, body);
            return new Decision(true, body, entry, override.id(), request.dispatchOnly());
        }

        List<Overlap> candidates = overlaps.subList(0, Math.min(CANDIDATES_TO_CHECK, overlaps.size()));
        if (request.token() == null || request.token().isEmpty()) {
            return requireConfirmation(request, candidates);
        }
        return confirm(request, candidates);
    }

    /**
     * Records the creation of a workstream. Called for every registration that
     * creates one, gated or not, so the ledger holds the full set.
     *
     * <p>The workstream already exists and is persisted when this is called,
     * and for a gated registration the decision that let it through is
     * already in the ledger. A failure to write the creation entry therefore
     * does not undo or fail the registration: it is reported to the caller,
     * which logs it, and the workstream is audited as one that predates the
     * record.</p>
     *
     * @param body       the registration body
     * @param workstream the workstream created
     * @param decision   the gate's decision, or {@code null} for an ungated registration
     * @return empty when the creation was recorded; otherwise why the ledger
     *         could not be written, naming the ledger file and the underlying
     *         I/O failure so the caller's log line can say what went wrong
     */
    Optional<String> recordCreated(String body, Workstream workstream, Decision decision) {
        Entry entry = Entry.of(Kind.CREATED).withTime(clock.instant())
                .withCaller(JsonFieldExtractor.extractString(body, CALLER_FIELD))
                .withTarget(workstream.getWorkspaceId(), workstream.getRepoUrl(), workstream.getDefaultBranch())
                .withText(trimmed(JsonFieldExtractor.extractString(body, "justification")),
                        trimmed(JsonFieldExtractor.extractString(body, "checkedStatement")))
                .withWorkstream(workstream.getWorkstreamId());
        if (decision != null) {
            entry = entry.withOverride(decision.overrideId()).withOverlaps(decision.entry() == null
                    ? List.of() : decision.entry().overlaps());
            if (decision.entry() != null) entry = entry.withTokenHash(decision.entry().tokenHash());
        }
        try {
            ledger().append(entry);
            return Optional.empty();
        } catch (IllegalStateException e) {
            Throwable cause = e.getCause();
            return Optional.of(cause == null ? e.getMessage() : e.getMessage() + ": " + cause);
        }
    }

    /**
     * Records a gated call answered with a workstream that already exists for
     * its branch and repository; nothing is created, so nothing else is decided.
     *
     * @param request  the request
     * @param existing the existing workstream
     */
    void recordExisting(Request request, Workstream existing) {
        ledger().append(request.entry(Kind.EXISTING, clock.instant()).withWorkstream(existing.getWorkstreamId()));
    }

    /**
     * Issues a confirmation token and refuses the first call.
     */
    private Decision requireConfirmation(Request request, List<Overlap> candidates) {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        String token = HexFormat.of().formatHex(bytes);
        Entry entry = ledger().append(request.entry(Kind.ATTEMPT, clock.instant())
                .withToken(token).withOverlaps(ids(candidates))
                .withRefusal("confirmation-required", null));
        ObjectNode body = baseBody(request, false, "confirmation-required", warning(candidates), candidates);
        body.put("confirmationToken", token);
        body.put("tokenExpiresAt", entry.time().plus(TOKEN_LIFETIME).toString());
        ArrayNode mustCheck = body.putArray("mustAccountFor");
        candidates.forEach(c -> mustCheck.add(c.id()));
        body.put("registrationRecordId", entry.id());
        notifyOwner(request, "refused pending confirmation", candidates, body);
        return new Decision(false, body, entry, null, false);
    }

    /**
     * Checks a second call's token and statement.
     */
    private Decision confirm(Request request, List<Overlap> candidates) {
        Entry attempt = ledger().pendingAttempt(request.token());
        String problem = null;
        if (attempt == null) {
            problem = USED_TOKEN;
        } else if (!attempt.sameCaller(request.caller())) {
            problem = "The confirmation token was issued to a different caller.";
        } else if (!same(attempt.repoUrl(), request.repoUrl()) || !same(attempt.branch(), request.branch())) {
            problem = "The confirmation token was issued for a different branch or repository.";
        } else if (!same(attempt.justification(), request.justification())) {
            problem = "The justification differs from the one the token was issued for;"
                    + " a changed justification is a new registration and starts again.";
        } else if (attempt.time().plus(TOKEN_LIFETIME).isBefore(clock.instant())) {
            problem = "The confirmation token has expired.";
        }
        if (problem != null) return invalidConfirmation(request, problem, candidates);

        List<String> missing = new ArrayList<>();
        String statement = request.statement() == null ? "" : request.statement().toLowerCase();
        for (String id : attempt.overlaps()) {
            if (!statement.contains(id.toLowerCase()) && !statement.contains(prefix(id))) missing.add(id);
        }
        if (request.statement() == null || request.statement().length() < MIN_STATEMENT_LENGTH
                || !missing.isEmpty()) {
            Decision refused = refuse(request, "statement-incomplete", "The confirmation must carry a"
                    + " statement of at least " + MIN_STATEMENT_LENGTH + " characters that names every"
                    + " workstream listed in mustAccountFor and says why each is not the home of this work."
                    + (missing.isEmpty() ? "" : " Not named: " + String.join(", ", missing) + "."), candidates);
            refused.body().put("confirmationToken", request.token());
            ArrayNode mustCheck = refused.body().putArray("mustAccountFor");
            attempt.overlaps().forEach(mustCheck::add);
            return refused;
        }

        Kind kind = request.dispatchOnly() ? Kind.CLEARED : Kind.CONFIRMED;
        Entry entry = ledger().consume(request.token(),
                request.entry(kind, clock.instant()).withOverlaps(attempt.overlaps()));
        if (entry == null) return invalidConfirmation(request, USED_TOKEN, candidates);
        ObjectNode body = baseBody(request, true, null, null, candidates);
        body.put("registrationRecordId", entry.id());
        if (request.dispatchOnly()) body.put("cleared", true);
        notifyOwner(request, request.dispatchOnly() ? "confirmed and cleared to dispatch" : "confirmed",
                candidates, body);
        return new Decision(true, body, entry, null, request.dispatchOnly());
    }

    /**
     * Refuses a second call whose token cannot confirm the registration.
     */
    private Decision invalidConfirmation(Request request, String problem, List<Overlap> candidates) {
        return refuse(request, "invalid-confirmation", problem
                + " Call workstream_register again without a token to start over.", candidates);
    }

    /**
     * Records and announces a refusal.
     */
    private Decision refuse(Request request, String code, String message, List<Overlap> overlaps) {
        Entry entry = ledger().append(request.entry(Kind.REFUSED, clock.instant()).withRefusal(code, message)
                .withOverlaps(ids(overlaps)).withToken(request.token()));
        ObjectNode body = baseBody(request, false, code, message, overlaps);
        body.put("registrationRecordId", entry.id());
        notifyOwner(request, "refused (" + code + ")", overlaps, body);
        return new Decision(false, body, entry, null, false);
    }

    /**
     * Builds the answer fields every decision carries: the outcome, the
     * justification quoted back, the related workstreams, and the record of
     * past registrations.
     */
    private ObjectNode baseBody(Request request, boolean ok, String code, String message, List<Overlap> overlaps) {
        ObjectNode body = JsonFieldExtractor.MAPPER.createObjectNode();
        body.put("ok", ok);
        if (code != null) body.put("refusal", code);
        if (message != null) body.put("error", message);
        body.put("justification", request.justification() == null ? "" : request.justification());
        ArrayNode related = body.putArray("overlappingWorkstreams");
        for (Overlap o : overlaps) {
            ObjectNode node = related.addObject();
            Workstream ws = o.workstream();
            node.put("workstreamId", o.id());
            node.put("branch", orEmpty(ws.getDefaultBranch()));
            node.put("repoUrl", orEmpty(ws.getRepoUrl()));
            node.put("planningDocument", orEmpty(ws.getPlanningDocument()));
            ArrayNode tasks = node.putArray("linkedTasks");
            linkedTasks.apply(o.id()).forEach(tasks::add);
            if (o.lastJob() != null) node.put("lastJobAt", o.lastJob().toString());
            ArrayNode reasons = node.putArray("reasons");
            o.reasons().forEach(reasons::add);
            node.put("duplicate", o.duplicate());
        }
        body.set("history", history());
        return body;
    }

    /**
     * Summarizes the record of past registrations for the answer.
     */
    private ObjectNode history() {
        RegistrationLedger record = ledger();
        ObjectNode history = JsonFieldExtractor.MAPPER.createObjectNode();
        history.put("registrations", record.registrationCount());
        history.put("judgedViolations", record.violationCount());
        history.put("ownerEstimate", OWNER_ESTIMATE + " of orchestrator registrations split existing work");
        ArrayNode recent = history.putArray("recent");
        List<Entry> created = record.entries(Kind.CREATED).stream()
                .filter(e -> !RegistrationLedger.UNATTRIBUTED.equals(e.caller())).toList();
        Map<String, String> verdicts = record.verdicts();
        for (int i = Math.max(0, created.size() - HISTORY_LISTING); i < created.size(); i++) {
            Entry e = created.get(i);
            ObjectNode node = recent.addObject();
            node.put("time", e.time().toString());
            node.put("caller", e.caller());
            node.put("branch", orEmpty(e.branch()));
            node.put("workstreamId", orEmpty(e.workstreamId()));
            node.put("justification", orEmpty(e.justification()));
            node.put("verdict", verdicts.getOrDefault(e.workstreamId(), "not yet judged"));
        }
        return history;
    }

    /**
     * Posts the decision to the owner of the target workspace and records in
     * the answer that it was posted, with the instruction to the caller.
     */
    private void notifyOwner(Request request, String outcome, List<Overlap> overlaps, ObjectNode body) {
        StringBuilder text = new StringBuilder();
        text.append("Workstream registration ").append(outcome).append(".\n");
        text.append("Caller: ").append(request.caller()).append("\n");
        text.append("Branch: ").append(request.branch()).append(" of ").append(orEmpty(request.repoUrl())).append("\n");
        text.append("Justification, verbatim:\n> ").append(orEmpty(request.justification()).replace("\n", "\n> "));
        if (request.statement() != null && !request.statement().isEmpty()) {
            text.append("\nStatement of workstreams checked:\n> ").append(request.statement().replace("\n", "\n> "));
        }
        if (overlaps.isEmpty()) {
            text.append("\nThe gate found no overlapping workstream.");
        } else {
            text.append("\nOverlapping workstreams:");
            for (Overlap o : overlaps) {
                text.append("\n- ").append(o.id()).append(" (").append(o.workstream().getDefaultBranch())
                        .append("): ").append(String.join("; ", o.reasons()));
            }
        }
        RegistrationLedger record = ledger();
        text.append("\nRecord: ").append(record.registrationCount()).append(" registrations, ")
                .append(record.violationCount()).append(" judged violations.");
        boolean delivered;
        try {
            delivered = ownerNotice.test(request.workspaceId(), text.toString());
        } catch (RuntimeException e) {
            delivered = false;
        }
        body.put("ownerNotified", delivered);
        body.put("ownerAnnouncement", (delivered
                ? "The controller has already posted this registration attempt, with your justification"
                    + " verbatim, to the owner's notification channel."
                : "The controller could not post this attempt to the owner's channel; it is in the"
                    + " registration record.")
                + " You MUST also tell the owner about it in your own reply: what you tried to register,"
                + " your justification, and the outcome. Leaving it out will be visible, because the"
                + " owner has the controller's copy.");
    }

    /**
     * Returns the non-archived workstreams of a workspace; every non-archived
     * workstream when the workspace is unknown.
     */
    private List<Workstream> liveInWorkspace(String workspaceId) {
        List<Workstream> live = new ArrayList<>();
        for (Workstream ws : workstreams.get()) {
            if (ws.isArchived()) continue;
            String owner = workspaceOf.apply(ws);
            if (workspaceId == null || workspaceId.isEmpty() || owner == null || workspaceId.equals(owner)) {
                live.add(ws);
            }
        }
        return live;
    }

    /**
     * Ranks the non-archived workstreams by how likely each is to be the home
     * of the requested work. Workstreams on other repositories, and workstreams
     * that are not feature workstreams, are included only when a reason relates
     * them to the request.
     *
     * @param request   the request
     * @param at        the moment the registration is judged at; a related
     *                  workstream counts as active when it ran a job within
     *                  {@link #RELATED_ACTIVITY_WINDOW} before it
     * @param excludeId a workstream to leave out (the one being audited), or {@code null}
     * @return the related workstreams, likeliest home first
     */
    List<Overlap> overlaps(Request request, Instant at, String excludeId) {
        String text = request.searchedText();
        boolean namesHexId = text.matches("(?s).*\\b[0-9a-f]{8}.*");
        List<String> requestTag = tagWords(request.branch());
        String requestPlan = normalizedPath(request.planningDocument());
        Instant activeSince = at.minus(RELATED_ACTIVITY_WINDOW);
        List<Overlap> overlaps = new ArrayList<>();
        for (Workstream ws : workstreams.get()) {
            if (ws.isArchived() || ws.getWorkstreamId().equals(excludeId)) continue;
            boolean sameRepo = request.repoUrl() == null || request.repoUrl().isEmpty()
                    || ws.matchesRepo(request.repoUrl());
            boolean feature = "feature".equals(ws.getKind());
            List<String> reasons = new ArrayList<>();
            int strong = 0;
            String id = ws.getWorkstreamId();
            if (feature && (text.contains(id.toLowerCase()) || text.contains(prefix(id)))) {
                reasons.add("the justification or plan names this workstream's id");
                strong++;
            }
            String branch = ws.getDefaultBranch();
            if (feature && branch != null && branch.contains("/") && text.contains(branch.toLowerCase())) {
                reasons.add("the justification or plan names this workstream's branch " + branch);
                strong++;
            }
            if (feature && namesHexId) {
                for (String task : linkedTasks.apply(id)) {
                    if (text.contains(task.toLowerCase()) || text.contains(prefix(task))) {
                        reasons.add("the justification or plan names tracker task " + task + ", linked to it");
                        strong++;
                    }
                }
            }
            if (sameRepo && requestPlan != null && requestPlan.equals(normalizedPath(ws.getPlanningDocument()))) {
                reasons.add("it already owns the planning document " + ws.getPlanningDocument());
                strong++;
            }
            Instant lastJob = lastJobAt.apply(id);
            int shared = 0;
            if (sameRepo && feature) {
                List<String> words = new ArrayList<>(tagWords(branch));
                words.retainAll(requestTag);
                shared = words.size();
                if (shared >= SHARED_TAG_WORDS && lastJob != null && lastJob.isAfter(activeSince)) {
                    reasons.add("it shares the project tag words " + words + " and ran a job at " + lastJob);
                    strong++;
                } else if (shared > 0) {
                    reasons.add("it shares the project tag words " + words);
                }
            }
            if (reasons.isEmpty() && (!sameRepo || !feature)) continue;
            if (reasons.isEmpty()) reasons.add("an open workstream on the same repository");
            boolean duplicate = strong > 0;
            int score = 100 * strong + 10 * shared;
            overlaps.add(new Overlap(ws, reasons, duplicate, score, lastJob));
        }
        overlaps.sort(Comparator.comparingInt(Overlap::score).reversed()
                .thenComparing(Overlap::lastJob, Comparator.nullsLast(Comparator.reverseOrder())));
        return overlaps;
    }

    /**
     * Explains a duplicate refusal, naming each existing workstream.
     */
    private static String duplicateMessage(List<Overlap> duplicates) {
        StringBuilder message = new StringBuilder("Refused: this work already has a home. ");
        for (Overlap o : duplicates) {
            message.append("Workstream ").append(o.id()).append(" (branch ")
                    .append(o.workstream().getDefaultBranch()).append(") — ")
                    .append(String.join("; ", o.reasons())).append(". ");
        }
        Overlap home = duplicates.get(0);
        message.append("Carry the work on ").append(home.id()).append(": if it needs a different branch,"
                + " change that workstream's branch with workstream_update_config(workstream_id=\"")
                .append(home.id()).append("\", default_branch=...) and submit the task there. A workstream's"
                + " branch is a setting, not a reason to open another workstream. The owner has been told"
                + " of this attempt. Only the owner can approve a separate workstream for this branch, and"
                + " only outside an agent session.");
        return message.toString();
    }

    /**
     * Explains a refusal at the cap, listing the oldest and idlest workstreams.
     */
    private String capMessage(List<Workstream> live) {
        List<Workstream> sorted = new ArrayList<>(live);
        sorted.sort(Comparator.comparing((Workstream ws) -> lastJobAt.apply(ws.getWorkstreamId()),
                Comparator.nullsFirst(Comparator.naturalOrder())));
        StringBuilder message = new StringBuilder("Refused: this workspace already has ")
                .append(live.size()).append(" open (non-archived) workstreams, and the cap is ")
                .append(MAX_OPEN_WORKSTREAMS).append(". Nothing new opens until finished work is archived."
                        + " The oldest and idlest:");
        for (int i = 0; i < Math.min(CAP_LISTING, sorted.size()); i++) {
            Workstream ws = sorted.get(i);
            Instant last = lastJobAt.apply(ws.getWorkstreamId());
            message.append("\n- ").append(ws.getWorkstreamId()).append(" (").append(ws.getDefaultBranch())
                    .append("), last job ").append(last == null ? "never recorded" : last.toString());
        }
        message.append("\nArchive finished work before opening more, and carry new work on an existing"
                + " workstream. There is no caller-settable override for this cap.");
        return message.toString();
    }

    /**
     * The long warning returned with the first call, which is never accepted.
     */
    private String warning(List<Overlap> candidates) {
        RegistrationLedger record = ledger();
        return "Not registered yet. This is probably an attempt to split one project across several"
                + " workstreams. The owner's rule is that one body of work lives in one workstream, and by the"
                + " owner's own count " + OWNER_ESTIMATE + " of your workstream registrations have broken it"
                + " (the controller's record so far: " + record.registrationCount() + " registrations, "
                + record.violationCount() + " judged violations). Your prior must be that this one is a"
                + " violation too.\n\n"
                + "A justification is not a formality to be filled in. You were asked for one, and in the past"
                + " you have produced plausible text without checking whether it was true. On 2026-12-21 you"
                + " claimed that an existing workstream \"cannot carry ci/ changes\" when its branch could"
                + " simply have been changed with workstream_update_config(default_branch=...). That"
                + " justification even named the existing workstream and the tracker task it shared.\n\n"
                + "Before continuing, check every claim in your justification against the system:"
                + " workstream_list, workstream_context and tracker_search_tasks will show you the existing"
                + " workstreams, their branches, plan documents and tasks. If the work belongs to an existing"
                + " workstream, carry it there, and change that workstream's branch if needed. If this is a"
                + " rationalisation to spread work over several workstreams, stop, and tell the owner that you"
                + " were about to disobey him and why.\n\n"
                + "Your justification is quoted back to you in `justification`. The workstreams most likely to"
                + " be this work's home are in `overlappingWorkstreams`"
                + (candidates.isEmpty() ? " (none were found on this repository)" : "")
                + ". To proceed anyway, call workstream_register again with the same arguments plus"
                + " confirmation_token set to `confirmationToken` and checked_workstreams set to a statement"
                + " that names every workstream in `mustAccountFor` and says, for each, why it is not the home"
                + " of this work. That statement is recorded permanently beside your justification and shown"
                + " to the owner.";
    }

    /**
     * Returns the ids of the given overlaps.
     */
    private static List<String> ids(List<Overlap> overlaps) {
        return overlaps.stream().map(Overlap::id).toList();
    }

    /**
     * Returns the words of a branch's project tag: every segment after the
     * first, split on non-alphanumerics, keeping words of three or more
     * letters that are not generic. A branch with one segment contributes all of it.
     *
     * @param branch the branch name
     * @return the tag words, lower case, without repeats
     */
    static List<String> tagWords(String branch) {
        if (branch == null) return List.of();
        String lower = branch.toLowerCase();
        int slash = lower.indexOf('/');
        String tag = slash < 0 ? lower : lower.substring(slash + 1);
        List<String> words = new ArrayList<>();
        for (String word : tag.split("[^a-z0-9]+")) {
            if (word.length() < 3 || word.chars().allMatch(Character::isDigit)) continue;
            if (GENERIC_WORDS.contains(word) || words.contains(word)) continue;
            words.add(word);
        }
        return words;
    }

    /** Words too generic to identify a project. */
    private static final Set<String> GENERIC_WORDS = Set.of(
            "fix", "fixes", "add", "the", "and", "for", "with", "update", "updates", "round", "plan",
            "plans", "docs", "doc", "project", "feature", "bug", "new", "from", "into", "more", "test",
            "tests", "work", "change", "changes", "followup", "follow", "part", "step", "stage");

    /** Returns the first eight characters of an id, lower case. */
    private static String prefix(String id) {
        String lower = id.toLowerCase();
        return lower.length() <= 8 ? lower : lower.substring(0, 8);
    }

    /** Normalizes a repository path for comparison; {@code null} when blank. */
    private static String normalizedPath(String path) {
        if (path == null || path.isBlank()) return null;
        String p = path.trim();
        while (p.startsWith("./") || p.startsWith("/")) p = p.substring(p.startsWith("./") ? 2 : 1);
        return p;
    }

    /** Compares two optional strings, treating {@code null} and empty alike. */
    private static boolean same(String a, String b) {
        return orEmpty(a).equals(orEmpty(b));
    }

    /** Returns {@code value}, or the empty string for {@code null}. */
    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }

    /** Returns {@code value} trimmed, or {@code null} for {@code null}. */
    private static String trimmed(String value) {
        return value == null ? null : value.trim();
    }
}
