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

package io.flowtree.jobs;

import io.flowtree.JsonFieldExtractor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Event object containing details about a job's completion.
 *
 * <p>This event is fired when a job completes (successfully or with failure)
 * and contains all relevant information for status reporting. Generic fields
 * (job ID, status, git info, error info) live here; Claude Code-specific
 * fields (prompt, session, timing) are in {@link CodingAgentJobEvent}.</p>
 *
 * <p>The Claude-specific getter methods on this base class return zero/null
 * defaults so that consumers (like {@code SlackNotifier}) can call them
 * uniformly on any event type. Only {@link CodingAgentJobEvent} returns real
 * values.</p>
 *
 * @author Michael Murray
 * @see CodingAgentJobEvent
 */
public class JobCompletionEvent {

    /**
     * Status of the job completion.
     */
    public enum Status {
        /**
         * Job accepted by the controller but not yet started on a worker.
         *
         * <p>Written by the controller at submission time, before any worker
         * has picked the job up, so a job that is accepted but never starts
         * (the "lost" class) is representable rather than invisible. A
         * {@code SUBMITTED} row carries a {@code submitted_at} and the
         * submitter/required-label metadata; it moves to {@link #STARTED}
         * when the started event lands and to a terminal status on
         * completion.</p>
         */
        SUBMITTED,
        /** Job started but not yet complete */
        STARTED,
        /** Job completed successfully */
        SUCCESS,
        /** Job failed with an error */
        FAILED,
        /** Job was cancelled before completion */
        CANCELLED,
        /**
         * Job exited cleanly but the agent abandoned work it had started —
         * for example, by invoking the test runner and ending its turn while
         * the run was still in progress. Distinguished from SUCCESS so the
         * developer can tell that the agent's session is incomplete and from
         * FAILED so the agent's clean exit is not conflated with a crash.
         */
        DEGRADED,
        /**
         * Agent exited cleanly after declaring, through the
         * {@code job_report_blocked} tool, that it could not proceed — a
         * guardrail or hook blocked it, a required resource was missing, the
         * task was ambiguous or out of scope, or the work already existed.
         * Distinguished from {@link #FAILED} so a structured "cannot proceed"
         * is not read as a crash, and from {@link #SUCCESS} so a declined task
         * is not counted as completed. Enforcement rules do not retry a blocked
         * job; the block's category and detail travel on the event.
         */
        BLOCKED
    }

    /** Marks an elision in {@link #shortDescription(int)}. */
    private static final String ellipsis = "...";

    /** Unique identifier for the job that produced this event. */
    private final String jobId;
    /** Completion status of the job. */
    private final Status status;
    /** Human-readable description of the job. */
    private final String description;
    /**
     * Instant at which this event was created in memory.
     *
     * <p>Stamped at construction by the live code path (an agent constructing
     * the event before posting it to the controller). For events reconstructed
     * from the {@code job_timing} table, this field is overwritten after
     * construction so the value reflects the persisted {@code completed_at}
     * (or {@code started_at} for {@code STARTED} rows) rather than the
     * read-time instant — see {@link JobStatsStore#rowToEvent}.</p>
     */
    private Instant timestamp;

    /**
     * Explicit read-side timestamp applied to events reconstructed from the
     * {@code job_timing} table. Mirrors {@link #timestamp} once
     * {@link #setTimestamp(Instant)} has been called by
     * {@link JobStatsStore#rowToEvent}; before that, the value is whatever
     * the constructor stamp produced. Tests that assert the in-memory-event
     * constructor stamp continue to use {@link #getTimestamp()} directly.
     */
    private Instant eventTime;
    /**
     * When the job started: reported by the job itself on its completion event
     * (see {@link GitManagedJob#fireJobCompleted(Exception)}), or the persisted {@code started_at}
     * when the store reconstructs the event.
     */
    private Instant startedAt;
    /**
     * When the job finished: reported by the job itself on its completion
     * event, or the persisted {@code completed_at} when the store reconstructs it.
     */
    private Instant finishedAt;

    /** Name of the git branch targeted by this job. */
    private String targetBranch;
    /** Hash of the commit created by this job, or {@code null} if no commit was made. */
    private String commitHash;
    /** Files staged for commit during this job. */
    private List<String> stagedFiles;
    /** Files skipped (not staged) during this job, with reasons. */
    private List<String> skippedFiles;
    /** Whether the commit was pushed to the remote origin. */
    private boolean pushed;
    /**
     * Whether every change this job committed falls under a directory marked
     * {@code .ftignore} (see {@link io.flowtree.git.FtignoreMatcher}). Computed
     * by the job, which has the working tree, and carried so the controller can
     * treat such a commit as settling the review loop without inspecting it; see
     * {@link #isSettledWithoutReview()}.
     */
    private boolean onlyIgnoredChanges;
    /**
     * Whether the controller tried to start the settled CI this completion
     * settled the review loop for, and could not. Set on the controller only,
     * never sent over the wire; see {@link #isSettledCiRefused()}.
     */
    private boolean settledCiRefused;

    /** Human-readable description of the error, if the job failed. */
    private String errorMessage;
    /** Exception that caused the job to fail, or {@code null}. */
    private Throwable exception;

    /** URL of the GitHub pull request opened by this job, or {@code null}. */
    private String pullRequestUrl;

    /**
     * Where a failed job's work was preserved — a pushed {@code rescue/<jobId>}
     * branch, or a patch file on the agent host — or {@code null} when nothing
     * was rescued; see {@link WorkingTreeRescue}.
     */
    private String rescueRef;

    /**
     * The rescue patch itself, Base64-encoded, for a rescue that could not be
     * pushed, so the controller can keep it and serve it without access to the
     * agent host; {@code null} otherwise. See {@link #withRescuePatch(String)}.
     */
    private String rescuePatch;

    /** Why change validation refused this job's work, or {@code null}; see {@link ValidationRefusal}. */
    private ValidationRefusal validationRefusal;

    /**
     * Commits this job pushed to dependent repositories, one entry per push.
     * Written by the job and parsed by the controller, which opens a companion
     * pull request for each. Never {@code null}; empty when the job pushed to
     * no dependent repo.
     */
    private List<DependentRepoPush> dependentRepoPushes = Collections.emptyList();

    /**
     * URLs of the companion pull requests the controller opened or reused for
     * this job's dependent-repo pushes. Populated controller-side after the
     * event arrives, so notifiers can report them. Never {@code null}.
     */
    private List<String> companionPullRequestUrls = Collections.emptyList();

    /**
     * Whether the completing job asked its own workstream to be notified
     * with a wake-up job when this event fires. A job-level opt-in,
     * currently only settable by {@link ShellCommandJob}. The receiver of the
     * event, not the job, decides how the wake-up is delivered.
     */
    private boolean selfNotify;

    /**
     * Total USD cost for this job, populated from per-phase cost accumulation
     * or from the {@code job_timing} table during retrieval.
     */
    protected double totalCostUsd;

    /**
     * Per-runner USD cost breakdown, populated from per-phase accumulation or
     * from the {@code job_runner_cost} table during retrieval.
     */
    protected Map<String, Double> costByRunner = Collections.emptyMap();

    /**
     * Per-model USD cost breakdown, populated from per-phase accumulation or
     * from the {@code job_model_cost} table during retrieval.
     */
    protected Map<String, Double> costByModel = Collections.emptyMap();

    /**
     * Whether the recorded cost is a lower bound rather than the true total.
     * Set when at least one agent session was killed by the inactivity watchdog
     * before it emitted its terminal cost JSON, so the cost lost from that
     * session cannot be accounted for. When {@code true}, {@link #totalCostUsd}
     * and the per-runner/per-model breakdowns should be reported as a minimum
     * ("at least") and flagged as incomplete rather than presented as exact.
     */
    protected boolean costIncomplete;

    /**
     * Whether a {@link Status#DEGRADED} completion should still follow the
     * auto-pull-request path a {@link Status#SUCCESS} does. Set by the grader
     * only for a degradation whose work is reviewable and meant to open a pull
     * request — a signal-killed-but-productive primary — so that the controller
     * does not also open pull requests for the other degraded reasons (an
     * abandoned test run, an exhausted post-completion gate) that happen to
     * carry a commit, which it discarded before killed-primary grading existed.
     * Travels over the wire so the reconstructed controller-side event keeps it.
     */
    private boolean autoPublishWhenDegraded;

    /**
     * Creates a new job completion event.
     *
     * @param jobId       the job identifier
     * @param status      the completion status
     * @param description human-readable description of the job
     */
    public JobCompletionEvent(String jobId, Status status, String description) {
        this.jobId = jobId;
        this.status = status;
        this.description = description;
        this.timestamp = Instant.now();
        this.eventTime = this.timestamp;
        this.startedAt = null;
        this.finishedAt = null;
        this.stagedFiles = Collections.emptyList();
        this.skippedFiles = Collections.emptyList();
    }

    /**
     * Creates a started event for a job.
     */
    public static JobCompletionEvent started(String jobId, String description) {
        return new JobCompletionEvent(jobId, Status.STARTED, description);
    }

    /**
     * Creates a success event for a job.
     */
    public static JobCompletionEvent success(String jobId, String description) {
        return new JobCompletionEvent(jobId, Status.SUCCESS, description);
    }

    /**
     * Creates a failure event for a job.
     */
    public static JobCompletionEvent failed(String jobId, String description,
                                            String errorMessage, Throwable exception) {
        JobCompletionEvent event = new JobCompletionEvent(jobId, Status.FAILED, description);
        event.errorMessage = errorMessage;
        event.exception = exception;
        return event;
    }

    /**
     * Reconstructs an event from the JSON {@code body} of a status post, the
     * inverse of {@link #toJson()}. Chooses the concrete type —
     * {@link CodingAgentJobEvent} when the body carries a {@code prompt} or
     * {@code sessionId}, otherwise this base type — then lets the event
     * populate itself from the body via {@link #populateFromBody(String)},
     * which a coding-agent event overrides to add its Claude-specific fields.
     * The caller supplies {@code status} and {@code description} already parsed,
     * and applies any receiver-side state (such as self-notify) afterwards.
     *
     * @param jobId       the job identifier
     * @param status      the already-parsed completion status
     * @param description the job description
     * @param body        the raw JSON body of the status post
     * @return the reconstructed event
     * @throws DateTimeParseException if the body carries a {@code startedAt} or
     *         {@code finishedAt} that is not an ISO-8601 instant
     */
    public static JobCompletionEvent fromStatusBody(String jobId, Status status,
                                                    String description, String body) {
        String prompt = JsonFieldExtractor.extractString(body, "prompt");
        String sessionId = JsonFieldExtractor.extractString(body, "sessionId");
        boolean isClaudeCodeEvent = prompt != null || sessionId != null;
        String errorMessage = JsonFieldExtractor.extractString(body, "errorMessage");

        JobCompletionEvent event;
        if (isClaudeCodeEvent) {
            event = status == Status.FAILED
                    ? CodingAgentJobEvent.failed(jobId, description, errorMessage, null)
                    : new CodingAgentJobEvent(jobId, status, description);
        } else {
            event = status == Status.FAILED
                    ? failed(jobId, description, errorMessage, null)
                    : new JobCompletionEvent(jobId, status, description);
        }
        // A DEGRADED or CANCELLED event carries its reason in errorMessage too;
        // only the FAILED factories set it from the constructor, so restore it
        // for the other statuses rather than dropping the reason the grader wrote.
        if (status != Status.FAILED && errorMessage != null) {
            event.setErrorMessage(errorMessage);
        }
        event.populateFromBody(body);
        return event;
    }

    /**
     * Populates the common git, pull-request, rescue, and dependent-repo-push
     * fields from the JSON {@code body} of a status post. {@link #fromStatusBody}
     * calls this on the event it constructed; a subclass overrides it to add its
     * own fields, calling {@code super.populateFromBody(body)} first.
     *
     * @param body the raw JSON body of the status post
     */
    protected void populateFromBody(String body) {
        withGitInfo(
                JsonFieldExtractor.extractString(body, "targetBranch"),
                JsonFieldExtractor.extractString(body, "commitHash"),
                JsonFieldExtractor.extractStringArray(body, "stagedFiles"),
                JsonFieldExtractor.extractStringArray(body, "skippedFiles"),
                JsonFieldExtractor.extractBoolean(body, "pushed"));
        withOnlyIgnoredChanges(JsonFieldExtractor.extractBoolean(body, "onlyIgnoredChanges"));
        String pullRequestUrl = JsonFieldExtractor.extractString(body, "pullRequestUrl");
        if (pullRequestUrl != null) withPullRequestUrl(pullRequestUrl);
        // The instructions already travel in errorMessage; only the location is restored.
        withRescue(JsonFieldExtractor.extractString(body, "rescueRef"), null);
        withRescuePatch(JsonFieldExtractor.extractString(body, "rescuePatch"));
        withValidationRefusal(ValidationRefusal.fromJson(body));
        withDependentRepoPushes(DependentRepoPush.listFromJson(body));
        withAutoPublishWhenDegraded(JsonFieldExtractor.extractBoolean(body, "autoPublishWhenDegraded"));
        setStartedAt(parseInstant(JsonFieldExtractor.extractString(body, "startedAt")));
        setFinishedAt(parseInstant(JsonFieldExtractor.extractString(body, "finishedAt")));
    }

    /**
     * Parses an ISO-8601 instant from a status post, as {@link #toJson()}
     * writes {@link #startedAt} and {@link #finishedAt}.
     *
     * A time that is present but unreadable is a defect of the job that
     * posted it, and is not passed over as an unknown time.
     *
     * @param text the instant's text, or {@code null}
     * @return the instant, or {@code null} when absent
     * @throws DateTimeParseException if {@code text} is not an ISO-8601 instant
     */
    private static Instant parseInstant(String text) {
        if (text == null || text.isEmpty()) return null;
        return Instant.parse(text);
    }

    /**
     * Creates a {@link Status#CANCELLED} event for a job whose run was
     * superseded before it completed — for example, when a terminal pull
     * request event (merge or close) cancels the in-flight work still running
     * on that branch.
     *
     * <p>Distinguished from {@link Status#FAILED} so a cancellation is not
     * conflated with a crash, and from {@link Status#SUCCESS} so a superseded
     * run is not counted as a completed pass. {@link JobLifecycleRecorder}
     * reads the status to keep a {@code CANCELLED} event out of the per-PR
     * remediation progress count.</p>
     *
     * @param jobId       the job identifier
     * @param description human-readable description of the job
     * @param reason      why the job was cancelled; recorded as the error
     *                    message so the operator can tell a cancellation from a
     *                    stall or a crash
     * @return a new event with {@link Status#CANCELLED} status
     */
    public static JobCompletionEvent cancelled(String jobId, String description,
                                               String reason) {
        JobCompletionEvent event = new JobCompletionEvent(jobId, Status.CANCELLED, description);
        event.errorMessage = reason;
        return event;
    }

    /**
     * Creates a {@link Status#DEGRADED} event for a job whose process
     * exited cleanly but which left work in an incomplete state — most
     * commonly, a test run started via the ar-test-runner MCP that the
     * agent never polled to completion.
     *
     * @param jobId        the job identifier
     * @param description  human-readable description of the job
     * @param errorMessage diagnostic detail describing what was abandoned
     * @return a new event with {@link Status#DEGRADED} status
     */
    public static JobCompletionEvent degraded(String jobId, String description,
                                              String errorMessage) {
        JobCompletionEvent event = new JobCompletionEvent(jobId, Status.DEGRADED, description);
        event.errorMessage = errorMessage;
        return event;
    }

    /**
     * Sets the error message for this event. Used by subclass factory methods
     * and by {@link JobStatsStore#rowToEvent} to restore the persisted
     * {@code error_message} onto an event — such as a {@link Status#SUCCESS}
     * event — whose factory does not take one, so a diagnostic summary (for
     * example enforcement-rule retirement reasons) survives the database round
     * trip.
     *
     * @param errorMessage the error message
     */
    public void setErrorMessage(String errorMessage) {
        this.errorMessage = errorMessage;
    }

    /**
     * Sets the exception for this event.
     * Intended for use by subclass factory methods.
     *
     * @param exception the exception that caused the failure
     */
    protected void setException(Throwable exception) {
        this.exception = exception;
    }

    // ==================== Getters ====================

    /**
     * Returns the unique identifier for the job that produced this event.
     *
     * @return the job ID
     */
    public String getJobId() { return jobId; }

    /**
     * Returns the completion status of the job.
     *
     * @return the job status
     */
    public Status getStatus() { return status; }

    /**
     * Returns a human-readable description of the job.
     *
     * @return the job description
     */
    public String getDescription() { return description; }

    /**
     * Returns the job description shortened to fit the given length, with an
     * ellipsis marking the elision. A description that already fits is
     * returned unchanged, and a missing description yields an empty string
     * rather than {@code null}, so callers can append the result directly.
     *
     * <p>Every channel that reports a job — chat post, SMS alert, listing
     * row — shows the description under a length budget of its own, so the
     * shortening belongs to the event rather than to any one reporter.</p>
     *
     * <p>A budget too small to hold the ellipsis yields a plain truncation
     * instead, and a budget of zero or less yields an empty string. Callers
     * pass a length their own channel imposes, so an awkward budget is a
     * reason to shorten differently rather than to throw.</p>
     *
     * @param maxLength maximum number of characters to retain, including the
     *                  ellipsis
     * @return the (possibly shortened) description, never {@code null}
     */
    public String shortDescription(int maxLength) {
        if (description == null || maxLength <= 0) return "";
        if (description.length() <= maxLength) return description;
        if (maxLength <= ellipsis.length()) return description.substring(0, maxLength);
        return description.substring(0, maxLength - ellipsis.length()) + ellipsis;
    }

    /**
     * Returns the instant at which this event was created.
     *
     * @return the event timestamp
     */
    public Instant getTimestamp() { return timestamp; }

    /**
     * Returns the persisted event timestamp recorded for this event. Mirrors
     * {@link #getTimestamp()} once the event has been reconstructed from
     * {@code job_timing}; equals the constructor stamp before that.
     *
     * <p>Distinct from {@link #getTimestamp()} because the constructor stamp
     * captures the moment an event was instantiated (e.g. an agent's
     * {@code Instant.now()} on emit), while this field is the authoritative
     * event time as recorded in the database. The two are separate so the
     * existing in-memory-event flow keeps working without modification while
     * readers can consult the persisted time explicitly.</p>
     *
     * @return the persisted event timestamp
     */
    public Instant getEventTime() { return eventTime != null ? eventTime : timestamp; }

    /**
     * Returns when the job started: the instant the job itself reported on its
     * completion event, or, for an event reconstructed by
     * {@link JobStatsStore#rowToEvent}, the row's {@code started_at} column.
     *
     * @return the start time, or {@code null} when neither is known
     */
    public Instant getStartedAt() { return startedAt; }

    /**
     * Sets the start time: by the job when it reports its completion, by the
     * controller when it reads a status post, and by {@link JobStatsStore#rowToEvent}.
     *
     * @param startedAt the start time, or {@code null} when unknown
     */
    public void setStartedAt(Instant startedAt) { this.startedAt = startedAt; }

    /**
     * Returns when the job finished: the instant the job itself reported on its
     * completion event, or, for an event reconstructed by
     * {@link JobStatsStore#rowToEvent}, the row's {@code completed_at} (absent
     * for a {@code STARTED} row that never completed).
     *
     * @return the finish time, or {@code null} when neither is known
     */
    public Instant getFinishedAt() { return finishedAt; }

    /**
     * Sets the finish time: by the job when it reports its completion, by the
     * controller when it reads a status post, and by {@link JobStatsStore#rowToEvent}.
     *
     * @param finishedAt the finish time, or {@code null} when unknown
     */
    public void setFinishedAt(Instant finishedAt) { this.finishedAt = finishedAt; }

    /**
     * Overwrites both {@link #timestamp} and {@link #eventTime} on the event.
     * Called from {@link JobStatsStore#rowToEvent} so a row reconstructed from
     * the {@code job_timing} table reports the persisted event time instead of
     * the read-time instant. {@code null} is silently ignored so a partially
     * populated row does not erase an existing stamp.
     *
     * @param time the authoritative event time from the persisted row
     */
    public void setTimestamp(Instant time) {
        if (time == null) return;
        this.timestamp = time;
        this.eventTime = time;
    }

    /**
     * Returns the git branch targeted by this job.
     *
     * @return the target branch name, or {@code null} if not set
     */
    public String getTargetBranch() { return targetBranch; }

    /**
     * Returns the hash of the commit created by this job.
     *
     * @return the commit hash, or {@code null} if no commit was made
     */
    public String getCommitHash() { return commitHash; }

    /**
     * Returns whether this job delivered something a pull request can be opened
     * for: a primary commit, or a push to a dependent repository. The
     * controller's auto-pull-request gate uses this to decide whether a
     * {@link Status#DEGRADED} completion — a signal-killed-but-productive
     * primary — should still open its pull request, where only {@link Status#SUCCESS}
     * did before.
     *
     * @return {@code true} when a commit or dependent-repo push exists
     */
    public boolean deliveredForPullRequest() {
        return commitHash != null || hasPushedDependentWork();
    }

    /**
     * Marks this {@link Status#DEGRADED} completion as one that should still
     * follow the auto-pull-request path a {@link Status#SUCCESS} does. Set by
     * the grader only for a signal-killed-but-productive primary; see
     * {@link #shouldAutoPublishDegraded()}.
     *
     * @param autoPublishWhenDegraded {@code true} to opt this degraded event into auto-PR publication
     * @return this event for chaining
     */
    public JobCompletionEvent withAutoPublishWhenDegraded(boolean autoPublishWhenDegraded) {
        this.autoPublishWhenDegraded = autoPublishWhenDegraded;
        return this;
    }

    /**
     * Returns whether the grader marked this degraded completion for auto-PR
     * publication; see {@link #withAutoPublishWhenDegraded(boolean)}.
     *
     * @return {@code true} when the degraded outcome opted into auto-PR publication
     */
    public boolean isAutoPublishWhenDegraded() { return autoPublishWhenDegraded; }

    /**
     * Returns whether this {@link Status#DEGRADED} completion should open its
     * pull request exactly as a {@link Status#SUCCESS} would: the grader opted
     * it in ({@link #isAutoPublishWhenDegraded()}) and it actually delivered
     * something a pull request can be opened for ({@link #deliveredForPullRequest()}).
     * Other degraded reasons return {@code false} here even when a commit
     * exists, so the controller keeps discarding them as it did before
     * killed-primary grading.
     *
     * @return {@code true} when a degraded event should follow the auto-PR path
     */
    public boolean shouldAutoPublishDegraded() {
        return autoPublishWhenDegraded && deliveredForPullRequest();
    }

    /**
     * Returns the list of files staged for commit during this job.
     *
     * @return the staged file list, never {@code null}
     */
    public List<String> getStagedFiles() { return stagedFiles; }

    /**
     * Returns the list of files skipped (not staged) during this job.
     *
     * @return the skipped file list, never {@code null}
     */
    public List<String> getSkippedFiles() { return skippedFiles; }

    /**
     * Returns whether the commit produced by this job was pushed to the
     * remote origin.
     *
     * @return {@code true} if the commit was pushed
     */
    public boolean isPushed() { return pushed; }

    /**
     * Returns whether this is a successful completion of a job on a branch
     * that left the branch exactly as it found it: no commit, nothing staged,
     * nothing held back by the staging guardrails, no work pushed to any
     * repository. A dependent branch that was only brought up to date with its
     * base is not work ({@link DependentRepoPush#onlyBaseContent()}). A held-back
     * file counts as a change, because the job did edit the tree; the guardrails
     * only kept the edit out of the commit.
     *
     * @return {@code true} for a successful, change-free job with a target branch
     */
    public boolean isSuccessWithoutChanges() {
        return status == Status.SUCCESS
                && targetBranch != null && !targetBranch.isEmpty()
                && commitHash == null && !pushed
                && (stagedFiles == null || stagedFiles.isEmpty())
                && (skippedFiles == null || skippedFiles.isEmpty())
                && !hasPushedDependentWork();
    }

    /**
     * Returns whether this successful completion ends the review loop: either it
     * changed nothing ({@link #isSuccessWithoutChanges()}), or every change it
     * committed falls under an {@code .ftignore}-marked directory
     * ({@link #isOnlyIgnoredChanges()}). An ignored-only commit — a recorded
     * vendor-promotion log entry, for one — is pushed but requires no review, so
     * it settles the loop and starts the settled CI exactly as a change-free
     * review does, rather than triggering another review round.
     *
     * @return {@code true} when a successful job left no change that requires review
     */
    public boolean isSettledWithoutReview() {
        return isSuccessWithoutChanges()
                || (status == Status.SUCCESS
                        && targetBranch != null && !targetBranch.isEmpty()
                        && onlyIgnoredChanges);
    }

    /**
     * Returns whether every change this job committed falls under an
     * {@code .ftignore}-marked directory.
     *
     * @return {@code true} when all committed changes are ignored paths
     */
    public boolean isOnlyIgnoredChanges() { return onlyIgnoredChanges; }

    /**
     * Records whether every change this job committed falls under an
     * {@code .ftignore}-marked directory.
     *
     * @param onlyIgnoredChanges {@code true} when all committed changes are ignored
     * @return this event for chaining
     */
    public JobCompletionEvent withOnlyIgnoredChanges(boolean onlyIgnoredChanges) {
        this.onlyIgnoredChanges = onlyIgnoredChanges;
        return this;
    }

    /**
     * Returns whether this completion settled the review loop
     * ({@link #isSettledWithoutReview()}) but the controller could not start the
     * test run that is to follow. No agent is at work and no test run is coming,
     * so nothing else on the pull request would show that the pass is over.
     *
     * @return {@code true} when the settled CI was attempted and refused
     */
    public boolean isSettledCiRefused() { return settledCiRefused && isSettledWithoutReview(); }

    /**
     * Records whether the controller's attempt to start the settled CI for this
     * completion was refused.
     *
     * @param settledCiRefused {@code true} when the attempt failed
     * @return this event for chaining
     */
    public JobCompletionEvent withSettledCiRefused(boolean settledCiRefused) {
        this.settledCiRefused = settledCiRefused;
        return this;
    }

    /**
     * Returns whether this job pushed the primary repository's changed files to
     * its branch.
     *
     * @return {@code true} when the primary repository had staged files and they
     *         were pushed
     */
    public boolean isPrimaryPushed() {
        return !stagedFiles.isEmpty() && pushed;
    }

    /**
     * Returns whether this job pushed work to any repository — the primary
     * repository or a dependent one. A job whose only change landed in a
     * dependent repository has still pushed work.
     *
     * @return {@code true} when the primary repository or any dependent
     *         repository was pushed
     */
    public boolean hasPushedWork() {
        return isPrimaryPushed() || hasPushedDependentWork();
    }

    /**
     * Returns whether any dependent repository was pushed with content its base
     * does not have, as opposed to a branch only brought up to date.
     *
     * @return {@code true} when a dependent repository received work
     */
    boolean hasPushedDependentWork() {
        return !getDependentWorkPushes().isEmpty();
    }

    /**
     * Returns whether the job stopped short — it ended {@link Status#BLOCKED},
     * {@link Status#FAILED} or {@link Status#DEGRADED} — leaving its branch as it
     * was: no commit and nothing pushed to any repository. Such a job starts no
     * new CI run, so nothing on its pull request reflects that it is over. A
     * {@code DEGRADED} job that changed nothing (for one, a review pass the
     * completion gate held because review threads were left unanswered) is not a
     * clean review either: it neither settles the loop nor leaves work behind.
     *
     * @return {@code true} for a blocked, failed or degraded job that changed nothing
     */
    public boolean isStoppedWithoutChange() {
        return (status == Status.BLOCKED || status == Status.FAILED || status == Status.DEGRADED)
                && (commitHash == null || commitHash.isEmpty()) && !hasPushedWork();
    }

    /**
     * Returns how the job ended, as a short phrase: that it ended without a
     * change but its test run could not be started when
     * {@link #isSettledCiRefused()}, {@code BLOCKED (category)} for a blocked job
     * that named its category, otherwise the status name.
     *
     * @return the outcome phrase
     */
    public String outcomeLabel() {
        if (isSettledCiRefused()) return "without a change, but the test run could not be started";
        String category = getBlockedCategory();
        if (status == Status.BLOCKED && category != null && !category.isEmpty()) {
            return "BLOCKED (" + category + ")";
        }
        return status.name();
    }

    /**
     * Returns why the job stopped: for a completion that settled the review loop
     * but whose test run could not be started ({@link #isSettledCiRefused()}),
     * why no test run follows it; otherwise the job's own account, the agent's
     * block detail for a {@link Status#BLOCKED} job and the error message for
     * any other.
     *
     * @return the reason, or {@code "no reason was given"} when there is none
     */
    public String stopReason() {
        if (isSettledCiRefused()) {
            return "the controller could not start the full test run of the branch and its companion pull requests";
        }
        String text = status == Status.BLOCKED ? getBlockedDetail() : errorMessage;
        return text == null || text.isBlank() ? "no reason was given" : text.strip();
    }

    /**
     * Returns the URL of the GitHub pull request opened by this job.
     *
     * @return the PR URL, or {@code null} if no PR was created
     */
    public String getPullRequestUrl() { return pullRequestUrl; }

    /**
     * Returns the commits this job pushed to dependent repositories.
     *
     * @return the dependent-repo pushes, never {@code null}
     */
    public List<DependentRepoPush> getDependentRepoPushes() { return dependentRepoPushes; }

    /**
     * Returns the pushes that gave a dependent repository content its base does
     * not have: {@link #getDependentRepoPushes()} without the branches only
     * brought up to date ({@link DependentRepoPush#onlyBaseContent()}), which
     * leave nothing to review.
     *
     * @return the dependent-repo pushes that carry work, never {@code null}
     */
    public List<DependentRepoPush> getDependentWorkPushes() {
        return dependentRepoPushes.stream().filter(push -> !push.onlyBaseContent()).toList();
    }

    /**
     * Returns the companion pull request URLs the controller opened or reused
     * for this job's dependent-repo pushes.
     *
     * @return the companion PR URLs, never {@code null}
     */
    public List<String> getCompanionPullRequestUrls() { return companionPullRequestUrls; }

    /**
     * Returns whether the completing job asked its own workstream to be
     * notified with a wake-up job when this event fires.
     *
     * @return {@code true} when self-notification was requested
     */
    public boolean isSelfNotify() { return selfNotify; }

    /**
     * Returns the human-readable error message, if the job failed.
     *
     * @return the error message, or {@code null} if the job succeeded
     */
    public String getErrorMessage() { return errorMessage; }

    /**
     * Returns the exception that caused this job to fail.
     *
     * @return the exception, or {@code null} if the job succeeded
     */
    public Throwable getException() { return exception; }

    // ---- Claude Code-specific getters (defaults for base class) ----

    /** Returns the prompt sent to Claude Code, or null for non-Claude jobs. */
    public String getPrompt() { return null; }
    /** Returns the Claude Code session ID, or null for non-Claude jobs. */
    public String getSessionId() { return null; }
    /** Returns the Claude Code exit code, or 0 for non-Claude jobs. */
    public int getExitCode() { return 0; }
    /** Returns the wall-clock duration in ms, or 0 for non-Claude jobs. */
    public long getDurationMs() { return 0; }
    /** Returns the API call duration in ms, or 0 for non-Claude jobs. */
    public long getDurationApiMs() { return 0; }
    /** Returns the cost in USD, or 0 for non-Claude jobs. */
    public double getCostUsd() { return 0; }
    /** Returns the number of turns, or 0 for non-Claude jobs. */
    public int getNumTurns() { return 0; }
    /** Returns the input tokens the job consumed, or 0 when not captured. */
    public long getInputTokens() { return 0; }
    /** Returns the output tokens the job produced, or 0 when not captured. */
    public long getOutputTokens() { return 0; }
    /** Returns the cache-read tokens the job consumed, or 0 when not captured. */
    public long getCacheReadTokens() { return 0; }
    /** Returns the cache-write tokens the job produced, or 0 when not captured. */
    public long getCacheWriteTokens() { return 0; }
    /** Returns the session subtype (stop reason), or null for non-Claude jobs. */
    public String getSubtype() { return null; }
    /** Returns whether the session is an error, always false for non-Claude jobs. */
    public boolean isSessionError() { return false; }
    /** Returns the number of permission denials, or 0 for non-Claude jobs. */
    public int getPermissionDenials() { return 0; }
    /** Returns the denied tool names, or empty list for non-Claude jobs. */
    public List<String> getDeniedToolNames() { return Collections.emptyList(); }
    /**
     * Returns how the final commit message was produced, or {@code null} for non-Claude jobs.
     * Values: {@code "agent"}, {@code "prompt_fallback"}, {@code "commit_rule_recovered"}.
     */
    public String getCommitMessageSource() { return null; }
    /**
     * Returns the name of the runner that produced this event, or
     * {@code null} for non-coding-agent jobs.
     */
    public String getRunnerName() { return null; }
    /**
     * Returns the block category for a {@link Status#BLOCKED} event (one of
     * {@link BlockReport#CATEGORIES}), or {@code null} when the job was not
     * reported blocked. Only {@link CodingAgentJobEvent} returns a real value.
     */
    public String getBlockedCategory() { return null; }
    /**
     * Returns the agent's free-text block detail for a {@link Status#BLOCKED}
     * event, or {@code null} when the job was not reported blocked.
     */
    public String getBlockedDetail() { return null; }
    /**
     * Returns whether a {@link Status#BLOCKED} event's claim was corroborated by
     * the harness; {@code false} by default and for an unverified guardrail claim.
     */
    public boolean isBlockedVerified() { return false; }
    /**
     * Returns whether a {@link Status#BLOCKED} event carries an owner-action
     * verdict: the agent stated that only the repository owner can clear the
     * block ({@link BlockReport#isOwnerAction()}). {@code false} by default.
     */
    public boolean isBlockedOwnerAction() { return false; }
    /**
     * Returns whether this is a {@link Status#BLOCKED} event whose agent
     * reported the work already done ({@link BlockReport#isAlreadyDone()}),
     * the verdict whose cure is to run CI again.
     */
    public boolean isBlockedAlreadyDone() {
        return status == Status.BLOCKED && BlockReport.ALREADY_DONE.equals(getBlockedCategory());
    }
    /**
     * Returns the CI gate an owner-action verdict names, or {@code null} when
     * the event carries no such verdict.
     */
    public String getBlockedGate() { return null; }
    /**
     * Returns the repository paths an owner-action verdict concerns; empty when
     * the event carries no such verdict.
     */
    public List<String> getBlockedPaths() { return List.of(); }
    /**
     * Returns the per-runner USD cost breakdown for this job, or an empty map
     * for non-coding-agent jobs and events that predate per-runner tracking.
     */
    public Map<String, Double> getCostByRunner() { return costByRunner; }

    /**
     * Returns the entries of {@link #getCostByRunner()} that have a positive
     * cost, in the iteration order of that map.
     *
     * @return runner name to USD cost, excluding runners that cost nothing
     */
    public Map<String, Double> getPositiveCostByRunner() {
        Map<String, Double> positive = new LinkedHashMap<>();
        Map<String, Double> byRunner = getCostByRunner();
        if (byRunner != null) {
            for (Map.Entry<String, Double> entry : byRunner.entrySet()) {
                if (entry.getValue() != null && entry.getValue() > 0.0) {
                    positive.put(entry.getKey(), entry.getValue());
                }
            }
        }
        return positive;
    }

    /**
     * Returns the API call duration as a whole-number percentage of the
     * wall-clock duration.
     *
     * @return the API share of the wall time, or 0 when no wall time is recorded
     */
    public long getApiTimePercent() {
        return getDurationMs() > 0 ? Math.round(100.0 * getDurationApiMs() / getDurationMs()) : 0;
    }

    /**
     * Returns an amount as a whole-number percentage of this job's total cost.
     *
     * @param amountUsd a part of the total cost, such as one runner's cost
     * @return the share of the total, or 0 when the total is not positive
     */
    public long getCostPercent(double amountUsd) {
        return getCostUsd() > 0 ? Math.round(100.0 * amountUsd / getCostUsd()) : 0;
    }

    /**
     * Returns the per-model USD cost breakdown for this job, or an empty map
     * for non-coding-agent jobs and events that predate per-model tracking.
     */
    public Map<String, Double> getCostByModel() { return costByModel; }

    /**
     * Returns whether the recorded cost is incomplete (a lower bound) because
     * an agent session was killed — for inactivity, looping, or by a signal —
     * before reporting its cost.
     *
     * @return {@code true} when the true cost is unknown and exceeds the
     *         reported total; {@code false} when the cost is fully accounted for
     */
    public boolean isCostIncomplete() { return costIncomplete; }

    // ---- Public setters for use by JobStatsStore row reconstruction ----

    /**
     * Sets whether the recorded cost is incomplete (a lower bound).
     *
     * @param costIncomplete {@code true} when a kill (inactivity, looping, or signal) lost cost data
     */
    public void setCostIncomplete(boolean costIncomplete) { this.costIncomplete = costIncomplete; }

    /**
     * Sets the total USD cost for this job.
     *
     * @param totalCostUsd the total cost
     */
    public void setTotalCostUsd(double totalCostUsd) { this.totalCostUsd = totalCostUsd; }

    /**
     * Returns the total USD cost for this job.
     *
     * @return the total cost
     */
    public double getTotalCostUsd() { return totalCostUsd; }

    /**
     * Sets the per-runner cost breakdown for this job.
     *
     * @param costByRunner map of runner name to USD cost
     */
    public void setCostByRunner(Map<String, Double> costByRunner) {
        this.costByRunner = costByRunner != null ? Map.copyOf(costByRunner) : Collections.emptyMap();
    }

    /**
     * Sets the per-model cost breakdown for this job.
     *
     * @param costByModel map of provider/model identifier to USD cost
     */
    public void setCostByModel(Map<String, Double> costByModel) {
        this.costByModel = costByModel != null ? Map.copyOf(costByModel) : Collections.emptyMap();
    }

    // ==================== Builder-pattern setters ====================

    /**
     * Sets git information on this event.
     *
     * @param branch     the target branch name
     * @param commitHash the commit hash (if committed)
     * @param staged     list of staged files
     * @param skipped    list of skipped files (with reasons)
     * @param pushed     whether changes were pushed to origin
     * @return this event for chaining
     */
    public JobCompletionEvent withGitInfo(String branch, String commitHash, List<String> staged,
                                          List<String> skipped, boolean pushed) {
        this.targetBranch = branch;
        this.commitHash = commitHash;
        this.stagedFiles = staged != null ? staged : Collections.emptyList();
        this.skippedFiles = skipped != null ? skipped : Collections.emptyList();
        this.pushed = pushed;
        return this;
    }

    /**
     * Sets the pull request URL for this event.
     *
     * @param url the GitHub PR URL, or null if no PR was found
     * @return this event for chaining
     */
    public JobCompletionEvent withPullRequestUrl(String url) {
        this.pullRequestUrl = url;
        return this;
    }

    /**
     * Records where this failed job's work was preserved, and appends
     * {@code instructions} to the error message so that everyone who reads
     * the failure learns where the work is and how to take it.
     *
     * @param ref          the rescue branch or patch location
     * @param instructions a sentence naming the location and how to use it;
     *                     {@code null} to record the location only
     * @return this event for chaining
     */
    public JobCompletionEvent withRescue(String ref, String instructions) {
        this.rescueRef = ref;
        if (instructions != null && !instructions.isEmpty()) {
            this.errorMessage = errorMessage == null || errorMessage.isEmpty()
                    ? instructions : errorMessage + "\n\n" + instructions;
        }
        return this;
    }

    /**
     * Returns where this failed job's work was preserved.
     *
     * @return the rescue branch or patch location, or {@code null} when nothing was rescued
     */
    public String getRescueRef() { return rescueRef; }

    /**
     * Attaches the rescue patch of a rescue that could not be pushed.
     *
     * @param base64Patch the patch bytes, Base64-encoded; {@code null} for none
     * @return this event for chaining
     */
    public JobCompletionEvent withRescuePatch(String base64Patch) {
        this.rescuePatch = base64Patch == null || base64Patch.isEmpty() ? null : base64Patch;
        return this;
    }

    /**
     * Returns the rescue patch this event carries.
     *
     * @return the Base64-encoded patch, or {@code null} when the event carries none
     */
    public String getRescuePatch() { return rescuePatch; }

    /**
     * Returns the controller path that serves the rescue patch of the job
     * {@code jobId} once its completion event has delivered it.
     *
     * @param jobId the job identifier
     * @return the path, relative to the controller's base URL
     */
    public static String rescuePatchPath(String jobId) {
        return "/api/jobs/" + jobId + "/rescue.patch";
    }

    /**
     * Records why change validation refused this job's work.
     *
     * @param refusal the refusal, or {@code null} when validation did not refuse it
     * @return this event for chaining
     */
    public JobCompletionEvent withValidationRefusal(ValidationRefusal refusal) {
        this.validationRefusal = refusal;
        return this;
    }

    /**
     * Returns why change validation refused this job's work.
     *
     * @return the refusal, or {@code null} when it was not refused
     */
    public ValidationRefusal getValidationRefusal() { return validationRefusal; }

    /**
     * Sets the commits this job pushed to dependent repositories.
     *
     * @param pushes the dependent-repo pushes; {@code null} is treated as empty
     * @return this event for chaining
     */
    public JobCompletionEvent withDependentRepoPushes(List<DependentRepoPush> pushes) {
        this.dependentRepoPushes = pushes != null ? pushes : Collections.emptyList();
        return this;
    }

    /**
     * Sets the companion pull request URLs opened or reused for this job's
     * dependent-repo pushes.
     *
     * @param urls the companion PR URLs; {@code null} is treated as empty
     * @return this event for chaining
     */
    public JobCompletionEvent withCompanionPullRequestUrls(List<String> urls) {
        this.companionPullRequestUrls = urls != null ? urls : Collections.emptyList();
        return this;
    }

    /**
     * Sets whether the completing job asked its own workstream to be
     * notified with a wake-up job when this event fires.
     *
     * @param selfNotify {@code true} to request self-notification
     * @return this event for chaining
     */
    public JobCompletionEvent withSelfNotify(boolean selfNotify) {
        this.selfNotify = selfNotify;
        return this;
    }

    /** Shared Jackson mapper for {@link #toJson()}. */
    private static final ObjectMapper EVENT_MAPPER = new ObjectMapper();

    /**
     * Serializes this event to a JSON string for transmission to the controller.
     *
     * @return JSON string representation of this event
     */
    public String toJson() {
        ObjectNode root = EVENT_MAPPER.createObjectNode();
        root.put("jobId", jobId);
        root.put("status", status.name());
        root.put("description", description);
        root.put("targetBranch", targetBranch);
        root.put("commitHash", commitHash);
        root.put("pushed", pushed);
        root.put("onlyIgnoredChanges", onlyIgnoredChanges);

        ArrayNode stagedArray = root.putArray("stagedFiles");
        for (String f : stagedFiles) stagedArray.add(f);

        ArrayNode skippedArray = root.putArray("skippedFiles");
        for (String f : skippedFiles) skippedArray.add(f);

        root.put("pullRequestUrl", pullRequestUrl);
        root.put("rescueRef", rescueRef);
        if (rescuePatch != null) root.put("rescuePatch", rescuePatch);
        if (validationRefusal != null) validationRefusal.toJson(root);

        ArrayNode pushesArray = root.putArray(DependentRepoPush.JSON_FIELD);
        for (DependentRepoPush push : dependentRepoPushes) push.toJson(pushesArray);

        root.put("selfNotify", selfNotify);
        root.put("errorMessage", errorMessage);
        if (startedAt != null) root.put("startedAt", startedAt.toString());
        if (finishedAt != null) root.put("finishedAt", finishedAt.toString());

        root.put("prompt", getPrompt());
        root.put("sessionId", getSessionId());
        root.put("exitCode", getExitCode());

        root.put("durationMs", getDurationMs());
        root.put("durationApiMs", getDurationApiMs());
        root.put("costUsd", getCostUsd());
        root.put("numTurns", getNumTurns());

        root.put("inputTokens", getInputTokens());
        root.put("outputTokens", getOutputTokens());
        root.put("cacheReadTokens", getCacheReadTokens());
        root.put("cacheWriteTokens", getCacheWriteTokens());

        root.put("subtype", getSubtype());
        root.put("sessionIsError", isSessionError());
        root.put("permissionDenials", getPermissionDenials());

        ArrayNode deniedArray = root.putArray("deniedToolNames");
        for (String t : getDeniedToolNames()) deniedArray.add(t);
        root.put("commitMessageSource", getCommitMessageSource());
        root.put("runnerName", getRunnerName());
        root.put("blockedCategory", getBlockedCategory());
        root.put("blockedDetail", getBlockedDetail());
        root.put("blockedVerified", isBlockedVerified());
        if (isBlockedOwnerAction()) {
            root.put("blockedOwnerAction", true);
            root.put("blockedGate", getBlockedGate());
            ArrayNode blockedPaths = root.putArray("blockedPaths");
            for (String path : getBlockedPaths()) blockedPaths.add(path);
        }

        putDoubleMap(root, "costByRunner", getCostByRunner());
        putDoubleMap(root, "costByModel", getCostByModel());
        root.put("costIncomplete", isCostIncomplete());
        root.put("autoPublishWhenDegraded", autoPublishWhenDegraded);

        try {
            return EVENT_MAPPER.writeValueAsString(root);
        } catch (Exception e) {
            return "{}";
        }
    }

    /**
     * Serialises a {@code Map<String, Double>} as a JSON object child of {@code root}.
     *
     * @param root the parent object node
     * @param key  the field name under which the child object is created
     * @param map  the entries to serialise; {@code null} is treated as empty
     */
    private static void putDoubleMap(ObjectNode root, String key, Map<String, Double> map) {
        ObjectNode node = root.putObject(key);
        if (map == null) return;
        for (Map.Entry<String, Double> e : map.entrySet()) {
            node.put(e.getKey(), e.getValue());
        }
    }

    /**
     * Returns a human-readable summary of this event including job ID, status,
     * description, and commit hash.
     *
     * @return a diagnostic string representation of this event
     */
    @Override
    public String toString() {
        return "JobCompletionEvent{" +
               "jobId='" + jobId + '\'' +
               ", status=" + status +
               ", description='" + description + '\'' +
               ", commitHash='" + commitHash + '\'' +
               '}';
    }
}
