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

package io.flowtree.controller;

import io.flowtree.github.PullRequestEscalation;
import io.flowtree.github.ReviewActivity;
import io.flowtree.jobs.JobCompletionEvent;
import io.flowtree.slack.NotifierRegistry;
import io.flowtree.slack.SlackNotifier;
import io.flowtree.submission.SkippedSubmission;
import io.flowtree.workstream.Workstream;
import org.almostrealism.io.ConsoleFeatures;

import java.util.List;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.function.Function;

/**
 * The submit-time gate for the per-PR remediation loop. It reads the one
 * {@link RemediationState} record for a workstream and decides whether a
 * remediation-pass submission should be dispatched or skipped, so the
 * controller stops re-dispatching {@code auto-review}/{@code auto-resolve} once
 * a PR has drawn the per-PR cap of passes — a loop that has charged a single PR
 * dozens of jobs.
 *
 * <p>It mirrors the shape of the other submit-time gates
 * ({@code TestExecutionLimitsSubmissionValidator}): {@link #skipReason} returns
 * a human-readable reason to skip, or {@code null} to dispatch. The endpoint
 * turns a non-null reason into the same {@code skipped} response the
 * stale-submission guard returns, so a skip is a successful, non-dispatching
 * outcome.</p>
 *
 * <p>There are two skips. The first is a <em>repeat</em>: a pass re-triggered
 * on the commit the last dispatched pass ran on, of the same kind (the
 * submitter's label), when no review thread has opened on the pull request since
 * ({@link RemediationState#isRepeatOf}). That pass would look at exactly what the
 * last one looked at, so it is skipped without being counted. A new commit, a
 * different kind of pass, or a new review thread dispatches as before; so does
 * any pass whose pull request cannot be looked up. A repeat of a pass that has
 * ended without a reviewable change is reported as settled
 * ({@link Skip#settled()}): the loop has settled on this content, so the
 * endpoint may start the branch's test runs instead of leaving it waiting for a
 * review that is not coming (see {@code SettledCiHandler}). A repeat of a pass
 * that is still running, or that failed, is skipped all the same but is not
 * settled: its outcome is not yet a clean review.</p>
 *
 * <p>The second is the <em>cap</em>. Every dispatched remediation pass
 * counts, whether or not it commits and whatever review comments are open;
 * after {@code budget} of them, auto-dispatch stops and a person is pinged once.
 * A commit the loop did not produce — a person's push, or a manually submitted
 * job's commit — resets the count, so the cap bounds the self-sustaining loop
 * (a pass commits, its commit triggers the next pass) without ever interrupting
 * a PR a person is actively pushing to. A pass a person requests by Slack command
 * ({@code /flowtree review}) resets the count the same way and is never refused
 * by the cap: the cap pauses auto-dispatch pending a person, and that is the
 * person acting. A review triggered by a review pass's
 * own commit is <em>not</em> skipped: it is dispatched and counts toward the
 * cap, which is what ends the loop on its own (a pass that finds nothing commits
 * nothing, so nothing triggers another pass).</p>
 *
 * <p>Before either, an <em>owner-action hold</em> ({@link OwnerActionHold}):
 * when the last pass of a kind ended {@code BLOCKED} with a verdict only the
 * repository owner can clear ({@link #recordVerdict}), a later pass of the same
 * kind for the same gate is not dispatched on a new head — another agent would
 * only rediscover the verdict — and the owner is pinged once per verdict, not
 * once per head. The hold is released, and the pass dispatched, when the head
 * changed one of the paths the verdict named since the head it was given on;
 * when a pass that names its failing gates no longer lists the held gate (an
 * override or bypass reached it); or when the owner acts (a pass a person asked
 * for by hand, or one sent with an owner grant). A pass for any other gate, or
 * of any other kind, is never held, and any doubt — no head to compare, a
 * comparison GitHub cannot answer — dispatches. Nothing a job reports can lift
 * a gate; a hold only stops agents from being sent to it.</p>
 *
 * <p>Each pull request has its own record. The {@code workstreamId} every method
 * takes is the key of one ({@link RemediationTarget#key()}): the workstream's id
 * for its own pull request, and a key that also names the repository for a
 * companion pull request whose passes run on the workstream. Their commits are
 * of different repositories, so neither one's passes count toward the other's
 * cap, repeat it, or release its holds.</p>
 *
 * @author Michael Murray
 * @see RemediationState
 * @see RemediationStateStore
 */
public final class RemediationBudgetGuard implements ConsoleFeatures {

    /** Environment variable that overrides the default per-PR cap. */
    public static final String BUDGET_ENV = "FLOWTREE_REMEDIATION_BUDGET";

    /**
     * Default per-PR cap: after this many dispatched remediation passes,
     * auto-dispatch stops and a person is pinged. Override with
     * {@link #BUDGET_ENV}.
     */
    public static final int DEFAULT_BUDGET = 10;

    /** The per-PR remediation record store, or {@code null} to disable the gate. */
    private final RemediationStateStore store;

    /** Dispatched remediation passes allowed before auto-dispatch stops. */
    private final int budget;

    /** Pings a person: given (workstreamId, message), returns whether it was delivered. */
    private final BiPredicate<String, String> notifier;

    /** Builds the cap-reached ping text for a workstream. */
    private final Function<String, String> escalationMessage;

    /** Looks up a workstream's pull request; {@link PullRequestEscalation#NONE} when there is none. */
    private final Function<String, PullRequestEscalation> pullRequest;

    /** Lists the files changed between two commits of a workstream's repository; see {@link ChangedFiles}. */
    private final ChangedFiles changedFiles;

    /**
     * Creates a gate over {@code store} whose cap-reached ping is the plain
     * message of {@link #capReachedMessage(int)}. Used where no PR context is
     * available to enrich the ping (and by tests).
     *
     * @param store    the remediation record store, or {@code null} to disable
     * @param budget   the per-PR cap; non-positive disables the cap skip
     * @param notifier called once with (workstreamId, message) when the cap is
     *                 first reached, to ping a person; returns whether the ping
     *                 was delivered, so an undelivered one is retried
     */
    public RemediationBudgetGuard(RemediationStateStore store, int budget,
                                  BiPredicate<String, String> notifier) {
        this(store, budget, notifier, workstreamId -> capReachedMessage(budget));
    }

    /**
     * Creates a gate over {@code store} with an explicit cap-reached ping
     * builder, so the ping can list the PR's unresolved review threads and the
     * TODO lines the branch added.
     *
     * @param store             the remediation record store, or {@code null} to disable
     * @param budget            the per-PR cap; non-positive disables the cap skip
     * @param notifier          posts (workstreamId, message), returning delivery
     * @param escalationMessage builds the ping text for a workstream
     */
    public RemediationBudgetGuard(RemediationStateStore store, int budget,
                                  BiPredicate<String, String> notifier,
                                  Function<String, String> escalationMessage) {
        this(store, budget, notifier, escalationMessage, workstreamId -> PullRequestEscalation.NONE);
    }

    /**
     * Creates a gate over {@code store} that also looks up each workstream's pull
     * request, so a pass re-triggered with nothing new to look at is skipped.
     *
     * @param store             the remediation record store, or {@code null} to disable
     * @param budget            the per-PR cap; non-positive disables the cap skip
     * @param notifier          posts (workstreamId, message), returning delivery
     * @param escalationMessage builds the ping text for a workstream
     * @param pullRequest       looks up a workstream's pull request, returning
     *                          {@link PullRequestEscalation#NONE} when there is none
     */
    public RemediationBudgetGuard(RemediationStateStore store, int budget,
                                  BiPredicate<String, String> notifier,
                                  Function<String, String> escalationMessage,
                                  Function<String, PullRequestEscalation> pullRequest) {
        this(store, budget, notifier, escalationMessage, pullRequest, (workstreamId, from, to) -> null);
    }

    /**
     * Creates a gate over {@code store} that also learns which files changed on
     * a workstream's branch between two commits, so an owner-action hold is
     * released when a new head changes one of the paths its verdict named.
     *
     * @param store             the remediation record store, or {@code null} to disable
     * @param budget            the per-PR cap; non-positive disables the cap skip
     * @param notifier          posts (workstreamId, message), returning delivery
     * @param escalationMessage builds the ping text for a workstream
     * @param pullRequest       looks up a workstream's pull request, returning
     *                          {@link PullRequestEscalation#NONE} when there is none
     * @param changedFiles      lists the files changed between two commits, given
     *                          a workstream id; returns {@code null} when it
     *                          cannot tell, which dispatches
     */
    public RemediationBudgetGuard(RemediationStateStore store, int budget,
                                  BiPredicate<String, String> notifier,
                                  Function<String, String> escalationMessage,
                                  Function<String, PullRequestEscalation> pullRequest,
                                  ChangedFiles changedFiles) {
        this.store = store;
        this.budget = budget;
        this.notifier = notifier;
        this.escalationMessage = escalationMessage;
        this.pullRequest = pullRequest;
        this.changedFiles = changedFiles;
    }

    /**
     * Builds a guard whose person-ping posts to the PR's workstream Slack
     * channel, with the cap from {@link #budgetFromEnv()} and a ping that lists
     * the PR's unresolved review threads and the TODO lines the branch added
     * ({@link RemediationEscalation}). This is the controller's production
     * wiring; tests use a constructor with a recording {@link BiPredicate}
     * instead. The ping counts as delivered only when the workstream has a
     * channel and notifier and the post succeeds.
     *
     * @param store      the remediation record store
     * @param notifiers  the registry resolving a workstream's channel and notifier
     * @param escalation builds the enriched ping body for a workstream's PR
     * @param comparison  lists the files changed between two commits of a
     *                    repository ({@code repoUrl, from, to}), or returns
     *                    {@code null} when it cannot tell
     * @return a guard that pings the workstream channel when the cap is reached
     */
    public static RemediationBudgetGuard forChannel(RemediationStateStore store,
                                                    NotifierRegistry notifiers,
                                                    RemediationEscalation escalation,
                                                    ChangedFiles comparison) {
        int budget = budgetFromEnv();
        BiPredicate<String, String> notifier = (workstreamId, message) -> {
            String id = RemediationTarget.parse(workstreamId).workstreamId();
            Workstream ws = notifiers.workstreamFor(id);
            SlackNotifier slack = notifiers.notifierFor(id);
            return ws != null && ws.getChannelId() != null && slack != null
                    && slack.postMessage(ws.getChannelId(), message) != null;
        };
        Function<String, String> message = workstreamId -> {
            RemediationTarget target = RemediationTarget.parse(workstreamId);
            Workstream ws = notifiers.workstreamFor(target.workstreamId());
            return escalation.compose(ws == null ? null : target.repository(ws),
                    ws == null ? null : ws.getDefaultBranch(),
                    ws == null ? null : target.companions(ws), budget);
        };
        Function<String, PullRequestEscalation> pullRequest = workstreamId -> {
            RemediationTarget target = RemediationTarget.parse(workstreamId);
            Workstream ws = notifiers.workstreamFor(target.workstreamId());
            return ws == null ? PullRequestEscalation.NONE
                    : escalation.pullRequest(target.repository(ws), ws.getDefaultBranch(), target.companions(ws));
        };
        ChangedFiles changedFiles = (workstreamId, from, to) -> {
            RemediationTarget target = RemediationTarget.parse(workstreamId);
            Workstream ws = notifiers.workstreamFor(target.workstreamId());
            return ws == null ? null : comparison.between(target.repository(ws), from, to);
        };
        return new RemediationBudgetGuard(store, budget, notifier, message, pullRequest, changedFiles);
    }

    /**
     * Reads the per-PR cap from {@link #BUDGET_ENV}, falling back to
     * {@link #DEFAULT_BUDGET} when it is unset or not a positive integer.
     *
     * @return the configured cap
     */
    public static int budgetFromEnv() {
        String raw = System.getenv(BUDGET_ENV);
        if (raw != null && !raw.isEmpty()) {
            try {
                int parsed = Integer.parseInt(raw.trim());
                if (parsed > 0) return parsed;
            } catch (NumberFormatException ignored) {
                // Fall through to the default.
            }
        }
        return DEFAULT_BUDGET;
    }

    /**
     * Returns why a remediation-pass submission should be skipped, or
     * {@code null} to dispatch it. Only an {@code auto-review}/{@code auto-resolve}
     * pass is gated; any other submission — a person's work, or an automated job
     * that is the primary work being reviewed (a QA round, a planning job, an
     * implementation) — is never skipped. Whether a submission is a remediation
     * pass is stated explicitly by the caller (CI's remediation submitters),
     * never inferred from the generic {@code automated} flag, which every CI
     * submission sets.
     *
     * <p>Dispatching a pass counts it toward the per-PR cap. When the cap is
     * reached this pings a person — once — and marks the record so a later
     * refused submission on the same PR is silent until a commit resets the
     * count. A ping that cannot be delivered (no channel or notifier yet) leaves
     * the record unmarked, so a later refused submission tries again. Every skip
     * is logged with its reason.</p>
     *
     * @param workstreamId    the workstream (branch / PR) key
     * @param remediationPass whether this is a remediation-pass submission
     *                        (an {@code auto-review}/{@code auto-resolve} pass)
     * @param triggerCommit   the commit that triggered the submission, or
     *                        {@code null} when the caller did not supply one
     * @return a skip reason, or {@code null} to dispatch
     */
    public String skipReason(String workstreamId, boolean remediationPass, String triggerCommit) {
        return skipReason(workstreamId, remediationPass, triggerCommit, null);
    }

    /**
     * Returns why a remediation-pass submission should be skipped, or
     * {@code null} to dispatch it, as {@link #skipReason(String, boolean, String)}
     * does, telling passes of different kinds apart by {@code passLabel} when
     * deciding whether one repeats the last.
     *
     * @param workstreamId    the workstream (branch / PR) key
     * @param remediationPass whether this is a remediation-pass submission
     * @param triggerCommit   the commit that triggered the submission, or {@code null}
     * @param passLabel       the submitter's label for the pass (its description),
     *                        or {@code null}
     * @return a skip reason, or {@code null} to dispatch
     */
    public String skipReason(String workstreamId, boolean remediationPass, String triggerCommit,
                             String passLabel) {
        Skip skip = skip(workstreamId, remediationPass, triggerCommit, passLabel);
        return skip == null ? null : skip.reason();
    }

    /**
     * Returns why a remediation-pass submission should be skipped, or
     * {@code null} to dispatch it, as {@link #skipReason(String, boolean, String, String)}
     * does, and also says whether the skip is {@link Skip#settled() settled}: the
     * pass already ran on this commit and ended without a reviewable change, and
     * no review thread has opened since, so the review loop has nothing new to
     * look at. A caller uses that to treat the skip as a clean review rather than
     * as a stop.
     *
     * @param workstreamId    the workstream (branch / PR) key
     * @param remediationPass whether this is a remediation-pass submission
     * @param triggerCommit   the commit that triggered the submission, or {@code null}
     * @param passLabel       the submitter's label for the pass (its description),
     *                        or {@code null}
     * @return the skip, or {@code null} to dispatch
     */
    public Skip skip(String workstreamId, boolean remediationPass, String triggerCommit,
                     String passLabel) {
        return admit(workstreamId, remediationPass, triggerCommit, passLabel).skip();
    }

    /**
     * Decides a submission as {@link #skip} does and returns the decision as an
     * {@link Admission}: either the skip, or the identity of the dispatch it
     * admitted. The caller passes the admission to {@link #dispatched(String,
     * String, Admission)} once the job exists, so the job is registered as the pass
     * of exactly that dispatch. The identity is recorded when the dispatch is
     * decided, so an earlier pass whose job happens to be registered later can
     * never take the place of a later dispatch on the same commit and settle it.
     *
     * @param workstreamId    the workstream (branch / PR) key
     * @param remediationPass whether this is a remediation-pass submission
     * @param triggerCommit   the commit that triggered the submission, or {@code null}
     * @param passLabel       the submitter's label for the pass (its description),
     *                        or {@code null}
     * @return the admission; never {@code null}
     */
    public Admission admit(String workstreamId, boolean remediationPass, String triggerCommit,
                           String passLabel) {
        return admit(workstreamId, remediationPass, triggerCommit, passLabel, false);
    }

    /**
     * Decides a submission as {@link #admit(String, boolean, String, String)}
     * does, treating a pass a person requested as a person's act: it is never
     * refused by the per-PR cap, and it resets the count the way a commit the
     * loop did not produce does, so auto-dispatch resumes after it. Nor is it
     * skipped as a repeat of the last pass: a person asking again has decided it
     * should run.
     *
     * <p>{@code requestedByPerson} is never read from a request body. Only the
     * controller's in-process submission path for a person's Slack command
     * ({@code FlowTreeApiEndpoint.submit}) sets it, so neither CI nor an agent,
     * which reach the controller over {@code POST /api/submit}, can claim it.</p>
     *
     * @param workstreamId      the workstream (branch / PR) key
     * @param remediationPass   whether this is a remediation-pass submission
     * @param triggerCommit     the commit that triggered the submission, or {@code null}
     * @param passLabel         the submitter's label for the pass, or {@code null}
     * @param requestedByPerson whether a person requested the pass through Slack
     * @return the admission; never {@code null}
     */
    public Admission admit(String workstreamId, boolean remediationPass, String triggerCommit,
                           String passLabel, boolean requestedByPerson) {
        return admit(workstreamId, new RemediationSubmission(remediationPass, triggerCommit, passLabel,
                requestedByPerson, null, false));
    }

    /**
     * Decides a submission as {@link #admit(String, boolean, String, String, boolean)}
     * does, first applying any owner-action hold standing on the workstream's
     * pull request (see the class javadoc). A held submission is skipped with a
     * {@link Skip#hold() hold}, which the submitter records on the pull request
     * as waiting on the owner; it is neither counted nor recorded as dispatched.
     * A pass a person requested is the owner acting, so it releases every hold.
     *
     * @param workstreamId the workstream (branch / PR) key
     * @param submission   the submission
     * @return the admission; never {@code null}
     */
    public Admission admit(String workstreamId, RemediationSubmission submission) {
        boolean remediationPass = submission.remediationPass();
        String triggerCommit = submission.triggerCommit();
        String passLabel = submission.passLabel();
        if (store == null || !remediationPass || workstreamId == null || workstreamId.isEmpty()) {
            return new Admission(remediationPass, triggerCommit, null, null, passLabel, null);
        }
        OwnerActionHold hold = standingHold(workstreamId, submission);
        if (hold != null) {
            Skip skip = Skip.held(hold);
            log("Skipping job submission for workstream " + workstreamId + ": " + skip.reason());
            return new Admission(true, triggerCommit, null, skip, passLabel, null);
        }
        String dispatchId = UUID.randomUUID().toString();
        Skip skip = evaluate(workstreamId, triggerCommit, passLabel, dispatchId,
                submission.requestedByPerson());
        if (skip != null) {
            log("Skipping job submission for workstream " + workstreamId + ": " + skip.reason());
            return new Admission(true, triggerCommit, null, skip, passLabel, null);
        }
        return new Admission(true, triggerCommit, dispatchId, null, passLabel, null);
    }

    /**
     * Returns the owner-action hold that keeps {@code submission} from being
     * dispatched, releasing the holds the submission shows to be over, or
     * {@code null} to dispatch it.
     *
     * <p>The owner acting releases every hold on the pull request. Otherwise
     * only holds on the submission's kind of pass apply. A submission that names
     * its failing gates releases a held gate it no longer lists and is held only
     * when every gate it lists is held; one that names none is identified by
     * its kind alone. A hold whose paths the new head changed is released. Any
     * doubt about the paths dispatches without releasing.</p>
     *
     * @param workstreamId the workstream (branch / PR) key
     * @param submission   the remediation-pass submission
     * @return the hold that stands, or {@code null} to dispatch
     */
    private OwnerActionHold standingHold(String workstreamId, RemediationSubmission submission) {
        List<OwnerActionHold> holds = store.holds(workstreamId);
        if (holds.isEmpty()) return null;
        if (submission.isOwnerActing()) {
            log("The owner acted on workstream " + workstreamId + "; releasing " + holds.size()
                    + " owner-action hold(s)");
            holds.forEach(store::releaseHold);
            return null;
        }
        List<OwnerActionHold> ofKind = holds.stream().filter(h -> h.isFor(submission)).toList();
        List<String> gates = submission.failingGates();
        if (gates != null) {
            ofKind.stream().filter(h -> !gates.contains(h.gate())).forEach(h -> {
                log("Gate " + h.gate() + " no longer fails on workstream " + workstreamId
                        + "; releasing its owner-action hold");
                store.releaseHold(h);
            });
            List<OwnerActionHold> failing = ofKind.stream().filter(h -> gates.contains(h.gate())).toList();
            boolean allHeld = !gates.isEmpty()
                    && gates.stream().allMatch(g -> failing.stream().anyMatch(h -> h.gate().equals(g)));
            if (!allHeld) return null;
            ofKind = failing;
        }
        OwnerActionHold standing = null;
        for (OwnerActionHold hold : ofKind) {
            Boolean touched = pathsChanged(hold, submission.triggerCommit());
            if (touched == null) return null;
            if (touched) {
                log("The head of workstream " + workstreamId + " changed a path the " + hold.gate()
                        + " verdict named; releasing its owner-action hold");
                store.releaseHold(hold);
                return null;
            }
            if (standing == null) standing = hold;
        }
        return standing;
    }

    /**
     * Returns whether {@code head} changed a path {@code hold} names since the
     * head the verdict was given on, or {@code null} when that cannot be told.
     *
     * @param hold the standing hold
     * @param head the head the new pass was triggered by, or {@code null}
     * @return {@code true} when a named path changed, {@code false} when none
     *         did, {@code null} when unknown
     */
    private Boolean pathsChanged(OwnerActionHold hold, String head) {
        String verdict = hold.verdictCommit();
        if (head == null || verdict == null) return null;
        if (verdict.equalsIgnoreCase(head)) return false;
        List<String> changed = changedFiles.between(hold.workstreamId(), verdict, head);
        if (changed == null) return null;
        return hold.isTouchedBy(changed);
    }

    /**
     * Records the hold a remediation pass's terminal event establishes, when it
     * ended with an owner-action verdict ({@link RemediationPass#holdFor}), and
     * pings a person the first time that verdict is given. A later pass that
     * reaches the same verdict (one dispatched for another gate that also saw
     * this one) refreshes the hold without a second ping. The pass is the one
     * the store registered for the event's job; an event of an unregistered
     * job holds nothing. When the hold cannot be written, nothing is held and
     * no ping is sent, but the verdict is still reported on the pull request,
     * so a storage failure never silences it.
     *
     * @param event the terminal event
     * @return {@code true} only when the event repeats a verdict already held,
     *         so it needs no further report on the pull request
     */
    public boolean recordVerdict(JobCompletionEvent event) {
        if (store == null || event == null) return false;
        RemediationPass pass = store.registeredPass(event.getJobId());
        if (pass == null) return false;
        OwnerActionHold hold = pass.holdFor(event);
        if (hold == null) return false;
        RemediationStateStore.HoldRecord recorded = store.recordHold(hold);
        if (recorded == RemediationStateStore.HoldRecord.REPEATED) return true;
        if (recorded == RemediationStateStore.HoldRecord.FAILED) {
            warn("Owner-action hold for workstream " + hold.workstreamId()
                    + " could not be recorded; the verdict is reported without a hold");
            return false;
        }
        if (notifier == null || !notifier.test(hold.workstreamId(), ownerActionMessage(hold))) {
            warn("Owner-action alert for workstream " + hold.workstreamId() + " was not delivered");
        }
        return false;
    }

    /**
     * The one-time ping for a new owner-action verdict.
     *
     * @param hold the new hold
     * @return the ping text
     */
    static String ownerActionMessage(OwnerActionHold hold) {
        return "Owner action required on this branch's pull request: the automated remediation pass "
            + "ended BLOCKED because only the repository owner can clear `" + hold.gate() + "` (paths: "
            + String.join(", ", hold.paths()) + "). Further `" + hold.gate() + "` passes are held until "
            + "one of those paths changes or the owner acts (an override or bypass for the gate, or "
            + "`/flowtree review`), so no agent is sent to rediscover this verdict on each new commit.";
    }

    /**
     * Decides the skip for a remediation-pass submission on a known workstream,
     * sending the one cap-reached ping when this call claims it and releasing the
     * claim when the ping is not delivered.
     *
     * @param workstreamId  the workstream (branch / PR) key
     * @param triggerCommit the commit that triggered the submission, or {@code null}
     * @param passLabel     the submitter's label for the pass, or {@code null}
     * @param dispatchId    the identity to record for the dispatch, when it dispatches
     * @param requestedByPerson whether a person requested the pass, which resets the count
     * @return the skip, or {@code null} to dispatch
     */
    private Skip evaluate(String workstreamId, String triggerCommit, String passLabel, String dispatchId,
                          boolean requestedByPerson) {
        PullRequestEscalation pr = pullRequest.apply(workstreamId);
        ReviewActivity activity = pr == null ? null : pr.reviewActivity(passLabel);
        RemediationStateStore.Decision decision = store.evaluateSubmission(workstreamId, budget,
                triggerCommit, activity, dispatchId, requestedByPerson);
        if (decision == RemediationStateStore.Decision.BUDGET_SPENT_NOTIFY
                && !notifyCapReached(workstreamId)) {
            warn("Cap-reached ping for workstream " + workstreamId
                + " was not delivered; a later refused submission will retry it");
            store.releaseNotification(workstreamId);
        }
        switch (decision) {
            case BUDGET_SPENT_NOTIFY:
            case BUDGET_SPENT_SILENT:
                return new Skip("Per-PR remediation cap of " + budget
                    + " passes reached; auto-dispatch paused pending a person", false);
            case ALREADY_SETTLED:
                return new Skip("The last remediation pass of this kind already ran on commit "
                    + triggerCommit + " without a change to review and no review thread has opened since",
                    true);
            case UNANSWERED_THREADS:
                return new Skip("The last remediation pass of this kind already ran on commit "
                    + triggerCommit + " without a change, but " + activity.getWaitingThreads().size()
                    + " review thread(s) are still waiting for an answer: "
                    + String.join(" ", activity.getWaitingThreads()), false);
            case ALREADY_REVIEWED:
                return new Skip("The last remediation pass of this kind was already dispatched on commit "
                    + triggerCommit + " and has not settled; no review thread has opened since", false);
            case UNAVAILABLE:
                return new Skip("Remediation state could not be read; refusing automated submission "
                    + "until it can be read again", false);
            default:
                return null;
        }
    }

    /**
     * Pings a person that the per-PR cap is reached, with the escalation message
     * built for the workstream.
     *
     * @param workstreamId the workstream (branch / PR) key
     * @return {@code true} when the ping was delivered
     */
    private boolean notifyCapReached(String workstreamId) {
        if (notifier == null) return false;
        String message = escalationMessage.apply(workstreamId);
        if (message == null) message = capReachedMessage(budget);
        return notifier.test(workstreamId, message);
    }

    /**
     * The plain cap-reached ping, used when no PR context is available to list
     * the unresolved review threads and branch TODOs.
     *
     * @param budget the per-PR cap that was reached
     * @return the ping text
     */
    public static String capReachedMessage(int budget) {
        return "Per-PR remediation cap reached on this branch: " + budget
            + " auto-review/auto-resolve passes have run. Auto-dispatch is paused for this PR "
            + "until a commit lands — someone should look at the open review threads and the "
            + "TODOs the branch added, and at why it is not converging.";
    }

    /**
     * Records that a submission this guard let through was dispatched as job
     * {@code jobId}. A remediation pass ({@code auto-review}/{@code auto-resolve})
     * is registered as a remediation job, so its terminal event's produced commit
     * is recorded as the workstream's last-produced commit
     * ({@link RemediationStateStore#completeJob}), which lets the next pass that
     * commit triggers be recognised as the loop's own rather than a person's; any
     * other submission — a person's work, or an automated job that is the primary
     * work being reviewed — is not registered, so its commit is never taken as
     * the loop's.
     *
     * @param jobId           the dispatched job's id
     * @param workstreamId    the workstream (branch / PR) key
     * @param remediationPass whether the submission was a remediation pass
     */
    public void dispatched(String jobId, String workstreamId, boolean remediationPass) {
        dispatched(jobId, workstreamId, new Admission(remediationPass, null, null, null, null, null));
    }

    /**
     * Records that the submission {@code admission} admitted was dispatched as
     * job {@code jobId}. A remediation pass is registered with the commit it was
     * sent for, so the controller can report its terminal outcome on that commit
     * ({@link RemediationOutcomeReporter}), and with the identity of its dispatch,
     * so its end can settle the loop only while it is still the last dispatch. A
     * non-remediation job records nothing.
     *
     * <p>The pass is registered on the admission's {@link Admission#head() head}:
     * its trigger commit, or, when the submission named none, the commit it
     * reports on ({@link Admission#reportedOn}). A pass that names neither is
     * registered on no commit and is reported on none ({@link RemediationPass#isAbout}).</p>
     *
     * @param jobId        the dispatched job's id
     * @param workstreamId the workstream the job remediates
     * @param admission    what {@link #admit} decided for the submission
     */
    public void dispatched(String jobId, String workstreamId, Admission admission) {
        if (store == null || !admission.remediationPass()) return;
        store.registerJob(new RemediationPass(jobId, workstreamId, admission.head(),
                admission.dispatchId(), admission.passLabel()));
    }

    /**
     * Why a remediation-pass submission is skipped.
     *
     * <p>A {@link #settled() settled} skip is the one that says the review loop
     * has already settled on this content: the same kind of pass ran on the same
     * commit, ended without a change to review, and nobody has opened a review
     * thread since. The other skips — a repeat of a pass still running or one
     * that failed, the per-PR cap, an unreadable record — stop the loop.</p>
     *
     * <p>A skip with a {@link #hold()} is an owner-action hold: the pass is not
     * sent because its gate waits on the repository owner. It never settles the
     * loop, and the submitter records it on the pull request as waiting on the
     * owner ({@link #toSubmission()}).</p>
     *
     * @param reason  the human-readable reason, reported to the submitter
     * @param settled whether the pass repeats a finished, clean one with nothing
     *                new to look at
     * @param hold    the owner-action hold that stopped the pass, or {@code null}
     */
    public record Skip(String reason, boolean settled, OwnerActionHold hold) {

        /**
         * Creates a skip that is not an owner-action hold.
         *
         * @param reason  the human-readable reason, reported to the submitter
         * @param settled whether the pass repeats a finished, clean one
         */
        public Skip(String reason, boolean settled) {
            this(reason, settled, null);
        }

        /**
         * Creates the skip of a pass held by {@code hold}.
         *
         * @param hold the standing hold
         * @return the skip
         */
        static Skip held(OwnerActionHold hold) {
            return new Skip("Owner action required: only the repository owner can clear " + hold.gate()
                    + " (" + String.join(", ", hold.paths()) + "); its remediation is held until those "
                    + "paths change or the owner acts", false, hold);
        }

        /**
         * Returns the submit endpoint's answer for this skip: its reason and
         * whether it is {@code settled}, and for an owner-action hold also
         * {@code ownerAction} and the {@code gate}.
         *
         * @return the answer
         */
        public SkippedSubmission toSubmission() {
            SkippedSubmission answer = new SkippedSubmission(reason).with("settled", settled);
            return hold == null ? answer : answer.with("ownerAction", true).with("gate", hold.gate());
        }
    }

    /**
     * What {@link #admit} decided for a submission: the {@link Skip} when it is
     * not to be dispatched, and otherwise the identity of the dispatch it was
     * recorded as, which the dispatched job carries ({@link RemediationPass#dispatchId()}).
     *
     * @param remediationPass whether the submission is a remediation pass
     * @param triggerCommit   the commit that triggered the submission, or {@code null}
     * @param dispatchId      the identity of the recorded dispatch, or {@code null}
     *                        when nothing was recorded (a skip, or an ungated submission)
     * @param skip            why the submission is skipped, or {@code null} to dispatch it
     * @param passLabel       the submitter's description of the pass, registered
     *                        with its job so its verdict can be held by kind, or
     *                        {@code null}
     * @param reportedCommit  the pull request head the pass reports its outcome on
     *                        when it names no trigger commit, or {@code null}
     */
    public record Admission(boolean remediationPass, String triggerCommit, String dispatchId, Skip skip,
                            String passLabel, String reportedCommit) {

        /**
         * Returns this admission reporting on {@code commit}. A conflict-resolution
         * pass names its head only this way: the head says which commit the pass's
         * outcome may be reported on, but it is not a trigger commit, so it never
         * fed the gate's evaluation.
         *
         * @param commit the pull request head the pass was sent for, or {@code null}
         * @return a copy of this admission with {@code commit} as its reported commit
         */
        public Admission reportedOn(String commit) {
            return new Admission(remediationPass, triggerCommit, dispatchId, skip, passLabel, commit);
        }

        /**
         * The commit the dispatched pass is registered on: its trigger commit,
         * or its reported commit when it names no trigger commit.
         *
         * @return the commit, or {@code null} when the submission names neither
         */
        public String head() {
            return triggerCommit == null || triggerCommit.isEmpty() ? reportedCommit : triggerCommit;
        }
    }

    /**
     * Lists the files changed on a workstream's branch between two commits, for
     * the owner-action hold's paths test.
     */
    @FunctionalInterface
    public interface ChangedFiles {

        /**
         * Returns the repository-relative files changed between {@code from} and
         * {@code to}.
         *
         * @param source the workstream (or, for the production comparison, the
         *               repository URL) whose commits are compared
         * @param from   the earlier commit
         * @param to     the later commit
         * @return the changed files, or {@code null} when they cannot be listed
         *         completely
         */
        List<String> between(String source, String from, String to);
    }
}
