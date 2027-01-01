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

import fi.iki.elonen.NanoHTTPD;
import fi.iki.elonen.NanoHTTPD.Response;
import io.flowtree.JsonFieldExtractor;
import io.flowtree.controller.JobLifecycleRecorder;
import io.flowtree.github.CiTrigger;
import io.flowtree.github.GitHubProxyHandler;
import io.flowtree.jobs.JobCompletionEvent;
import io.flowtree.slack.NotifierRegistry;
import org.almostrealism.io.ConsoleFeatures;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Set;
import java.util.function.BiConsumer;

/**
 * Handles a status event an agent posts to {@code /api/workstreams/{id}} or
 * {@code /api/workstreams/{id}/jobs/{jobId}} on behalf of
 * {@link FlowTreeApiEndpoint}.
 *
 * <p>The event is rebuilt from the posted body by
 * {@link JobCompletionEvent#fromStatusBody}. A {@link JobCompletionEvent.Status#SUCCESS}
 * completion always attempts the auto-pull-request path; a
 * {@link JobCompletionEvent.Status#DEGRADED} one attempts it only when
 * {@link JobCompletionEvent#shouldAutoPublishDegraded()} holds: the grader
 * marked the outcome auto-publishable (today only a signal-killed but
 * productive primary) and the job delivered something to open a pull request
 * for. Every other {@code DEGRADED} reason is discarded. {@code publish} itself no-ops
 * when no pull request was requested, so the gate only decides whether to
 * attempt one; every other completion discards the pending context.</p>
 *
 * <p>A {@code STARTED} event records the controller-owned started row and
 * notifies the workstream; every other status is a terminal event and travels
 * the endpoint's single terminal choke point
 * ({@link FlowTreeApiEndpoint#completeJob}). Every event is also a liveness
 * signal for the stuck-job scanner.</p>
 *
 * <p>Extracted from {@code FlowTreeApiEndpoint} so the status-event path has
 * its own home rather than inflating the endpoint's dispatch class.</p>
 *
 * @author Michael Murray
 * @see FlowTreeApiEndpoint
 */
final class StatusEventHandler implements ConsoleFeatures {

    /** Builds the 400 response for a rejected request. */
    private final GitHubProxyHandler.ErrorResponder badRequest;
    /** Job ids eligible for self-notify; membership, not the body, decides the flag. */
    private final Set<String> selfNotifyJobs;
    /** Opens or discards the pending auto pull request of a completing job. */
    private final AutoPullRequestPublisher autoPrPublisher;
    /** Tracks the settled-CI waits a completing job may end. */
    private final SettledCiHandler settledCiHandler;
    /** Records each event as a liveness signal. */
    private final StatsQueryHandler statsQueryHandler;
    /** Records the controller-owned started row. */
    private final JobLifecycleRecorder jobLifecycleRecorder;
    /** Resolves the completion listener of a workstream. */
    private final NotifierRegistry notifiers;
    /** The endpoint's terminal choke point: (workstreamId, event). */
    private final BiConsumer<String, JobCompletionEvent> completeJob;

    /**
     * Creates a handler bound to the endpoint's current collaborators.
     *
     * @param badRequest           builds the 400 response for a rejected request
     * @param selfNotifyJobs       job ids eligible for self-notify
     * @param autoPrPublisher      the auto pull request publisher
     * @param settledCiHandler     the settled-CI handler
     * @param statsQueryHandler    records heartbeats
     * @param jobLifecycleRecorder records the started row
     * @param notifiers            resolves a workstream's completion listener
     * @param completeJob          dispatches a terminal event
     */
    StatusEventHandler(GitHubProxyHandler.ErrorResponder badRequest, Set<String> selfNotifyJobs,
                       AutoPullRequestPublisher autoPrPublisher, SettledCiHandler settledCiHandler,
                       StatsQueryHandler statsQueryHandler, JobLifecycleRecorder jobLifecycleRecorder,
                       NotifierRegistry notifiers, BiConsumer<String, JobCompletionEvent> completeJob) {
        this.badRequest = badRequest;
        this.selfNotifyJobs = selfNotifyJobs;
        this.autoPrPublisher = autoPrPublisher;
        this.settledCiHandler = settledCiHandler;
        this.statsQueryHandler = statsQueryHandler;
        this.jobLifecycleRecorder = jobLifecycleRecorder;
        this.notifiers = notifiers;
        this.completeJob = completeJob;
    }

    /**
     * Handles one posted status event.
     *
     * @param body         the posted JSON body, or {@code null} when it could not be read
     * @param workstreamId the workstream the event belongs to
     * @return {@code {"ok":true}}, or a 400 response for a missing or invalid
     *         status, or a start or finish time that is not an ISO-8601 instant
     */
    Response handle(String body, String workstreamId) {
        if (body == null) {
            return badRequest.respond("Failed to read request body");
        }

        String status = JsonFieldExtractor.extractString(body, "status");
        if (status == null || status.isEmpty()) {
            return badRequest.respond("Missing required field: status");
        }

        String jobId = JsonFieldExtractor.extractString(body, "jobId");
        String description = JsonFieldExtractor.extractString(body, "description");

        JobCompletionEvent.Status eventStatus;
        try {
            eventStatus = JobCompletionEvent.Status.valueOf(status);
        } catch (IllegalArgumentException e) {
            return badRequest.respond("Invalid status: " + status);
        }

        // Rebuild the event from the posted body (inverse of toJson); self-notify
        // is resolved from the server-side registry, not the body.
        JobCompletionEvent event;
        try {
            event = JobCompletionEvent.fromStatusBody(jobId, eventStatus, description, body);
        } catch (DateTimeParseException e) {
            return badRequest.respond("Invalid time: " + e.getParsedString());
        }
        event.withSelfNotify(jobId != null && selfNotifyJobs.remove(jobId));

        log("Status event: " + eventStatus + " for job " + jobId + " in workstream " + workstreamId);

        // DEGRADED publishes only for the auto-publishable, delivered outcome;
        // see JobCompletionEvent.shouldAutoPublishDegraded().
        boolean shouldPublish = eventStatus == JobCompletionEvent.Status.SUCCESS
                || (eventStatus == JobCompletionEvent.Status.DEGRADED
                        && event.shouldAutoPublishDegraded());
        if (jobId != null && shouldPublish) {
            autoPrPublisher.publish(event);
        } else if (jobId != null) {
            autoPrPublisher.discard(jobId);
        }

        // A refused start is reported on the pull request with the pass's outcome.
        event.withSettledCiRefused(
                settledCiHandler.onJobCompleted(workstreamId, event) == CiTrigger.Outcome.FAILED);

        // Every status event is also a liveness signal, so the stuck-job
        // scanner sees progress without the agent posting anything extra.
        if (jobId != null) {
            statsQueryHandler.recordHeartbeat(jobId, Instant.now());
        }
        if (eventStatus == JobCompletionEvent.Status.STARTED) {
            // Controller-owned STARTED row with node identity; see JobLifecycleRecorder.
            jobLifecycleRecorder.recordStarted(jobId, workstreamId, description,
                    JsonFieldExtractor.extractString(body, "node"), Instant.now());
            notifiers.completionListener(workstreamId).onJobStarted(workstreamId, event);
        } else {
            completeJob.accept(workstreamId, event);
        }
        return NanoHTTPD.newFixedLengthResponse(Response.Status.OK,
                "application/json", "{\"ok\":true}");
    }
}
