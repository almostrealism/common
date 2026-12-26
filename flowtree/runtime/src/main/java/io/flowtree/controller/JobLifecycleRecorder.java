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

import io.flowtree.job.JobFactory;
import io.flowtree.jobs.JobCompletionEvent;

import java.time.Instant;
import java.util.Map;

/**
 * Owns the controller-side writes to {@link JobStatsStore} across a job's
 * lifecycle, so that the controller — not a notifier — is the keeper of its own
 * job record.
 *
 * <p>Before this collaborator existed, a job's durable state was written as a
 * side effect of {@code SlackNotifier.onJobStarted} / {@code onJobCompleted}:
 * a workspace with no Slack notifier configured (or one with a stale workstream
 * map) got no row at all, so the heartbeat updates were no-ops, the stuck-job
 * scanner never saw the job, and the completion path fell back to
 * {@code started_at == completedAt}. The controller now records the three
 * transitions on its own path, regardless of whether any notifier is present:
 * {@link #recordSubmitted} at acceptance, {@link #recordStarted} when the
 * started event lands, and {@link #recordTerminal} at the single terminal
 * choke point ({@code FlowTreeApiEndpoint.completeJob}) — which every terminal
 * event travels, including the synthetic completions
 * {@link StuckJobScanner} routes through it.</p>
 *
 * <p>A separate class rather than inline endpoint code because
 * {@code FlowTreeApiEndpoint} already runs close to the file-length limit, and
 * because the lifecycle writes are a cohesive responsibility of their own. A
 * {@code null} store is tolerated silently (a controller configured without job
 * stats is a supported configuration), so callers never need their own null
 * check.</p>
 *
 * @author Michael Murray
 */
public final class JobLifecycleRecorder {

    /** The backing store; {@code null} disables every record call. */
    private final JobStatsStore statsStore;

    /** The per-PR remediation record store; {@code null} disables the update. */
    private final RemediationStateStore remediationStore;

    /** Reports a stopped remediation pass on its pull request; {@code null} reports nothing. */
    private final RemediationOutcomeReporter outcomeReporter;

    /** Holds a gate whose pass ended with an owner-action verdict; {@code null} holds nothing. */
    private final RemediationBudgetGuard remediationGuard;

    /**
     * Creates a recorder writing through {@code statsStore}, with no remediation
     * record store.
     *
     * @param statsStore the store to write to, or {@code null} to disable
     */
    public JobLifecycleRecorder(JobStatsStore statsStore) {
        this(statsStore, null);
    }

    /**
     * Creates a recorder writing through {@code statsStore} and updating the
     * per-PR remediation record in {@code remediationStore} at each terminal
     * event.
     *
     * @param statsStore       the stats store, or {@code null} to disable
     * @param remediationStore the remediation record store, or {@code null} to
     *                         disable the per-PR remediation update
     */
    public JobLifecycleRecorder(JobStatsStore statsStore, RemediationStateStore remediationStore) {
        this(statsStore, remediationStore, null);
    }

    /**
     * Creates a recorder that also reports, through {@code outcomeReporter}, a
     * remediation pass that ended blocked or failed without a commit, so its
     * pull request stops claiming an agent is at work.
     *
     * @param statsStore       the stats store, or {@code null} to disable
     * @param remediationStore the remediation record store, or {@code null} to
     *                         disable the per-PR remediation update
     * @param outcomeReporter  reports a stopped remediation pass on its pull
     *                         request, or {@code null} to report nothing
     */
    public JobLifecycleRecorder(JobStatsStore statsStore, RemediationStateStore remediationStore,
                                RemediationOutcomeReporter outcomeReporter) {
        this(statsStore, remediationStore, outcomeReporter, null);
    }

    /**
     * Creates a recorder that also records, through {@code remediationGuard}, the
     * owner-action verdict a remediation pass ended with, so later heads do not
     * send another agent to rediscover it ({@link RemediationBudgetGuard#recordVerdict}).
     *
     * @param statsStore       the stats store, or {@code null} to disable
     * @param remediationStore the remediation record store, or {@code null} to
     *                         disable the per-PR remediation update
     * @param outcomeReporter  reports a stopped remediation pass on its pull
     *                         request, or {@code null} to report nothing
     * @param remediationGuard records owner-action holds, or {@code null} to hold nothing
     */
    public JobLifecycleRecorder(JobStatsStore statsStore, RemediationStateStore remediationStore,
                                RemediationOutcomeReporter outcomeReporter,
                                RemediationBudgetGuard remediationGuard) {
        this.statsStore = statsStore;
        this.remediationStore = remediationStore;
        this.outcomeReporter = outcomeReporter;
        this.remediationGuard = remediationGuard;
    }

    /**
     * Records that the controller accepted a job, before any worker has started
     * it. Creates the {@code SUBMITTED} row the instant the controller accepts
     * the job, so a submitted-but-never-started job is representable, and keeps
     * the factory so the job is dispatched again after a restart.
     *
     * @param factory        the job's factory, fully configured
     * @param submission     the request body the job was submitted with, or {@code null}
     * @param workstreamId   the workstream the job belongs to
     * @param description    human-readable description, or {@code null}
     * @param submittedBy    the submitter identity, or {@code null} when unknown
     * @param requiredLabels the node-routing labels the job was submitted with
     * @param submittedAt    the moment the controller accepted the job
     */
    public void recordSubmitted(JobFactory factory, String submission, String workstreamId,
                                String description, String submittedBy, Map<String, String> requiredLabels,
                                Instant submittedAt) {
        if (statsStore == null) return;
        statsStore.recordJobSubmitted(factory, submission, workstreamId, description, submittedBy,
                requiredLabels, submittedAt);
    }

    /**
     * Records that a job has started on a worker, moving an existing
     * {@code SUBMITTED} row to {@code STARTED} (or inserting a fresh row when
     * none exists) and recording the worker {@code node} identity.
     *
     * @param jobId        the job identifier
     * @param workstreamId the workstream the job belongs to
     * @param description  human-readable description, or {@code null}
     * @param node         the worker identity, or {@code null} when unknown
     * @param startedAt    the start timestamp
     */
    public void recordStarted(String jobId, String workstreamId, String description,
                              String node, Instant startedAt) {
        if (statsStore == null) return;
        statsStore.recordJobStarted(jobId, workstreamId, description, node, startedAt);
    }

    /**
     * Records a job's terminal state from its completion event. Delegates to
     * {@link JobStatsStore#recordJobCompleted(String, JobCompletionEvent)} so a
     * scanner-failed job and an ordinary completion both update the row with or
     * without a notifier present.
     *
     * <p>It also updates the per-PR remediation record. Only a job registered as
     * an automated remediation pass contributes: when it produced a commit, that
     * commit is recorded as the workstream's last-produced commit, so the next
     * pass that commit triggers is recognised as the loop's own rather than a
     * person's. The dispatched-pass count is not changed here — a pass is counted
     * when it is dispatched, not when it completes. A pass that settled the loop
     * ({@link JobCompletionEvent#isSettledWithoutReview()}) is recorded as such,
     * so a later repeat of it counts as a clean review. A {@code CANCELLED} event is a
     * superseded run, not a completed pass, so it records nothing. See
     * {@link RemediationStateStore#completeJob}. A pass that ended blocked or
     * failed without a commit is also reported on its pull request
     * ({@link RemediationOutcomeReporter}), read from the registration before
     * {@code completeJob} forgets it. A pass that ended with an owner-action
     * verdict holds its gate ({@link RemediationBudgetGuard#recordVerdict}); a
     * verdict that repeats one already held is not reported on the pull request
     * again, so the owner hears of each verdict once.</p>
     *
     * <p>A job the controller has already cancelled keeps that record. A
     * cancellation does not stop the agent still running the job, so the
     * agent's own completion can arrive later; that event is rejected rather
     * than recorded over {@code CANCELLED}, and the caller must not dispatch
     * it, since the cancellation already released everything waiting on the
     * job.</p>
     *
     * @param workstreamId the workstream the job belongs to
     * @param event        the terminal event
     * @return {@code true} when the event was recorded and should be
     *         dispatched; {@code false} when it is {@code null} or arrived for
     *         a job that was already cancelled
     */
    public boolean recordTerminal(String workstreamId, JobCompletionEvent event) {
        if (event == null) return false;
        if (statsStore != null
                && !statsStore.recordJobCompletedUnlessCancelled(workstreamId, event)) {
            return false;
        }
        if (remediationStore != null) {
            RemediationPass pass = outcomeReporter == null ? null
                    : remediationStore.registeredPass(event.getJobId());
            boolean repeated = remediationGuard != null && remediationGuard.recordVerdict(event);
            if (pass != null && outcomeReporter != null && !repeated) outcomeReporter.report(pass, event);
            remediationStore.completeJob(event.getJobId(), workstreamId, event.getTargetBranch(),
                    event.getCommitHash(), event.getStatus() != JobCompletionEvent.Status.CANCELLED,
                    event.isSettledWithoutReview());
        }
        return true;
    }
}
