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
import io.flowtree.controller.RescuedJob;
import io.flowtree.controller.JobRecord;
import io.flowtree.controller.JobStateUnavailableException;
import io.flowtree.controller.JobStatsStore;
import io.flowtree.jobs.BranchRefusal;
import io.flowtree.jobs.JobCompletionEvent;
import io.flowtree.jobs.ValidationRefusal;
import io.flowtree.slack.NotifierRegistry;
import io.flowtree.slack.SlackNotifier;

import java.io.ByteArrayInputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Serves the read-only job record endpoints for {@link FlowTreeApiEndpoint}.
 *
 * <p>Routes dispatched by this handler, all matched by {@link #handleIfMatches}:</p>
 * <ul>
 *   <li>{@code GET /api/workstreams/{id}/jobs?limit=N} — recent jobs for a workstream</li>
 *   <li>{@code GET /api/jobs/{jobId}} — a single job record</li>
 *   <li>{@code GET /api/workstreams/{id}/jobs/active}, {@code .../jobs/pending} and
 *       {@code GET /api/jobs/in-flight} — the running, waiting and in-flight jobs,
 *       answered by the {@link StatsQueryHandler} from the job store</li>
 *   <li>{@code GET /api/workstreams/{id}/rescues} — the workstream's rescued jobs,
 *       newest first, each with its {@code rescueRef}, its {@code validationRefusal}
 *       when change validation refused it, and {@code laterSuccess} when a job
 *       succeeded on the branch after it</li>
 *   <li>{@code GET /api/workstreams/{id}/refusal} — the change-validation refusal
 *       standing on the branch ({@code {"refused":false}} when none), read by the
 *       next job on the branch; see {@link BranchRefusal}</li>
 *   <li>{@code GET /api/jobs/{jobId}/rescue.patch} — the rescue patch the controller
 *       kept for a job whose rescue could not be pushed</li>
 * </ul>
 *
 * <p>The first two answer with the same JSON shape, produced here, so a job
 * looks identical whether it was reached through its workstream's listing or
 * by its own ID.</p>
 *
 * @author Michael Murray
 * @see FlowTreeApiEndpoint
 */
public final class JobQueryHandler {

    /** The path prefix of every per-workstream route. */
    private static final String WORKSTREAMS_PATH = "/api/workstreams/";

    /** The path prefix of the single-job routes. */
    private static final String JOBS_PATH = "/api/jobs/";

    /** The route suffix, under a workstream, listing its rescued jobs. */
    private static final String RESCUES_SUFFIX = "/rescues";

    /** The route suffix, under a job, serving its rescue patch; see {@link JobCompletionEvent#rescuePatchPath}. */
    private static final String RESCUE_PATCH_SUFFIX = "/rescue.patch";

    /** Resolves the notifier and workstream that own a given job. */
    private final NotifierRegistry notifiers;

    /**
     * Supplies the stats handler holding each running job's recorded phase.
     * A supplier because the endpoint's stats store is attached after
     * construction.
     */
    private final Supplier<StatsQueryHandler> stats;

    /**
     * Creates a handler reading job records through the given registry.
     *
     * @param notifiers the registry owning the job history
     * @param stats     supplies the stats handler, whose recorded phase is
     *                  reported on a single-job lookup; may supply {@code null}
     */
    JobQueryHandler(NotifierRegistry notifiers, Supplier<StatsQueryHandler> stats) {
        this.notifiers = notifiers;
        this.stats = stats;
    }

    /**
     * Answers a request when it is one of the job routes this handler serves
     * (see the class description). The in-flight listing is matched before the
     * single-job lookup, which would otherwise read {@code in-flight} as a job ID.
     *
     * @param method  the request method; only {@code GET} is served
     * @param uri     the request path
     * @param session the request, whose {@code limit} parameter (default 10) bounds a workstream's listing
     * @return the response, or {@code null} when the request is not one of these routes
     */
    Response handleIfMatches(NanoHTTPD.Method method, String uri, NanoHTTPD.IHTTPSession session) {
        if (!NanoHTTPD.Method.GET.equals(method)) return null;
        if (uri.startsWith(WORKSTREAMS_PATH) && uri.endsWith("/jobs/active")) {
            return statsHandler().handleActiveJobs(workstreamId(uri, "/jobs/active"));
        }
        if (uri.startsWith(WORKSTREAMS_PATH) && uri.endsWith("/jobs/pending")) {
            return statsHandler().handlePendingJobs(workstreamId(uri, "/jobs/pending"));
        }
        if (uri.startsWith(WORKSTREAMS_PATH) && uri.endsWith(RESCUES_SUFFIX)) {
            return listRescues(workstreamId(uri, RESCUES_SUFFIX));
        }
        if (uri.startsWith(WORKSTREAMS_PATH) && uri.endsWith(BranchRefusal.ROUTE_SUFFIX)) {
            return standingRefusal(workstreamId(uri, BranchRefusal.ROUTE_SUFFIX));
        }
        if (uri.startsWith(WORKSTREAMS_PATH) && uri.endsWith("/jobs")) {
            String limitParam = session.getParameters().getOrDefault("limit", List.of("10")).get(0);
            int limit = 10;
            try { limit = Integer.parseInt(limitParam); } catch (NumberFormatException ignored) { }
            return listJobs(workstreamId(uri, "/jobs"), limit);
        }
        if ("/api/jobs/in-flight".equals(uri)) return statsHandler().handleInFlight();
        if (uri.startsWith(JOBS_PATH) && uri.endsWith(RESCUE_PATCH_SUFFIX)) {
            return rescuePatch(uri.substring(JOBS_PATH.length(), uri.length() - RESCUE_PATCH_SUFFIX.length()));
        }
        if (uri.startsWith(JOBS_PATH)) return getJob(uri.substring(JOBS_PATH.length()));
        return null;
    }

    /**
     * Returns the workstream ID in a {@code /api/workstreams/{id}...} path.
     *
     * @param uri    the request path
     * @param suffix the route's fixed ending after the ID
     * @return the ID between the workstreams prefix and the suffix
     */
    private static String workstreamId(String uri, String suffix) {
        return uri.substring(WORKSTREAMS_PATH.length(), uri.length() - suffix.length());
    }

    /**
     * Returns the stats handler, or a store-less one when none is supplied, which
     * answers each stats route with its documented "not configured" result.
     *
     * @return the stats handler; never {@code null}
     */
    private StatsQueryHandler statsHandler() {
        StatsQueryHandler handler = stats != null ? stats.get() : null;
        return handler != null ? handler : new StatsQueryHandler(null);
    }

    /**
     * Returns the job store, or {@code null} when none is configured.
     *
     * @return the store, or {@code null}
     */
    private JobStatsStore store() {
        StatsQueryHandler handler = stats != null ? stats.get() : null;
        return handler != null ? handler.store() : null;
    }

    /**
     * Handles {@code GET /api/workstreams/{id}/rescues}: the workstream's
     * rescued jobs, newest first, as a JSON array. Empty when there are none
     * or no job store is configured.
     *
     * @param workstreamId the workstream identifier
     * @return JSON array of rescues
     */
    Response listRescues(String workstreamId) {
        JobStatsStore store = store();
        List<RescuedJob> rescues = store == null ? List.of() : store.getRescues(workstreamId);
        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < rescues.size(); i++) {
            if (i > 0) json.append(",");
            json.append(rescues.get(i).toJson());
        }
        return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "application/json", json.append("]").toString());
    }

    /**
     * Handles {@code GET /api/workstreams/{id}/refusal}: the change-validation
     * refusal standing on the workstream's branch, or {@code {"refused":false}}.
     *
     * @param workstreamId the workstream identifier
     * @return the refusal as JSON
     */
    Response standingRefusal(String workstreamId) {
        JobStatsStore store = store();
        BranchRefusal refusal = store == null ? null : store.getStandingRefusal(workstreamId);
        return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "application/json",
                refusal == null ? "{\"refused\":false}" : refusal.toJson());
    }

    /**
     * Handles {@code GET /api/jobs/{jobId}/rescue.patch}: the rescue patch kept
     * for the job, exactly as git wrote it.
     *
     * @param jobId the job identifier
     * @return the patch, or 404 when none is kept
     */
    Response rescuePatch(String jobId) {
        JobStatsStore store = store();
        byte[] patch = store == null ? null : store.getRescuePatch(jobId);
        if (patch == null) {
            return NanoHTTPD.newFixedLengthResponse(Response.Status.NOT_FOUND,
                    "application/json", "{\"ok\":false,\"error\":\"No rescue patch for this job\"}");
        }
        return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "text/x-diff",
                new ByteArrayInputStream(patch), patch.length);
    }

    /**
     * Handles {@code GET /api/workstreams/{id}/jobs?limit=N}.
     * Returns the most recent jobs for the workstream, newest first.
     *
     * @param workstreamId the workstream identifier
     * @param limit        maximum number of jobs to return
     * @return JSON array of job events
     */
    Response listJobs(String workstreamId, int limit) {
        SlackNotifier n = notifiers.notifierFor(workstreamId);
        List<JobCompletionEvent> page = n != null
                ? n.getRecentJobs(workstreamId, limit) : new ArrayList<>();

        StringBuilder json = new StringBuilder("[");
        boolean first = true;
        for (JobCompletionEvent event : page) {
            if (!first) json.append(",");
            first = false;
            json.append(jobEventToJson(event));
        }
        json.append("]");

        return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "application/json", json.toString());
    }

    /**
     * Handles {@code GET /api/jobs/{jobId}}.
     * Returns the most recent event for the specified job.
     *
     * <p>The job is read from the controller's job store first, which records
     * a job from the moment it is accepted, and from the notifiers' in-memory
     * history only when the store does not know it (or none is configured). A
     * job that is submitted but not yet started, or lost, therefore has a
     * record here, as it does in the pending-job listing.</p>
     *
     * <p>Besides the event fields, the response carries the job's derived
     * {@code state} ({@code SUBMITTED}, {@code LOST}, {@code RUNNING},
     * {@code UNRESPONSIVE}, or the terminal status; see
     * {@link StatsQueryHandler#derivedJob}), its {@code submittedAt} when
     * recorded, and its {@code phase} when one is recorded. The derived state
     * and the {@code workstreamId} of a job that has not finished are resolved
     * together from one read of the store, which carries the workstream a job
     * no notifier has seen yet.</p>
     *
     * @param jobId the job identifier
     * @return JSON object for the job event, 404 if not found, or 503 when the
     *         job store cannot be read
     */
    Response getJob(String jobId) {
        StatsQueryHandler statsHandler = stats != null ? stats.get() : null;
        JobStatsStore store = statsHandler != null ? statsHandler.store() : null;

        JobRecord record;
        try {
            record = store != null ? store.getJobRecord(jobId) : null;
        } catch (JobStateUnavailableException e) {
            return StatsQueryHandler.unavailable(e);
        }
        JobCompletionEvent event = record != null ? record.event() : notifiers.findJob(jobId);
        if (event == null) {
            return NanoHTTPD.newFixedLengthResponse(Response.Status.NOT_FOUND,
                    "application/json", "{\"ok\":false,\"error\":\"Job not found\"}");
        }

        StatsQueryHandler.DerivedJobView derived = statsHandler != null
                ? statsHandler.derivedJob(record, event.getStatus(), Instant.now()) : null;

        String workstreamId = notifiers.findWorkstreamIdForJob(jobId);
        if (workstreamId == null && derived != null) {
            workstreamId = derived.workstreamId();
        }
        String json = withRunDetails(jobEventToJson(event, workstreamId), event,
                notifiers.findRecentJob(jobId));

        if (derived != null) {
            json = withField(json, "state", derived.state());
            if (record != null) {
                Instant submittedAt = record.submittedAt();
                json = withField(json, "submittedAt", submittedAt == null ? null : submittedAt.toString());
                json = withField(json, "phase", record.phase());
            }
        }

        return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "application/json", json);
    }

    /**
     * Adds what the job was asked and what it produced: {@code prompt},
     * {@code stagedFiles} and {@code numTurns}. Each is read from the recorded
     * event and, where that lacks it, from the controller's in-memory event
     * for the same job, which is the richer of the two while the controller
     * that ran the job is up. A value neither carries is omitted.
     *
     * @param json  the job object, ending in its closing brace
     * @param event the event the object was built from
     * @param live  the in-memory event for the same job, or {@code null}
     * @return the object with the available fields added
     */
    private static String withRunDetails(String json, JobCompletionEvent event, JobCompletionEvent live) {
        String prompt = event.getPrompt();
        if ((prompt == null || prompt.isEmpty()) && live != null) prompt = live.getPrompt();
        List<String> staged = event.getStagedFiles();
        if ((staged == null || staged.isEmpty()) && live != null) staged = live.getStagedFiles();
        int turns = event.getNumTurns() > 0 || live == null ? event.getNumTurns() : live.getNumTurns();
        StringBuilder extra = new StringBuilder();
        if (staged != null && !staged.isEmpty()) {
            extra.append(",\"stagedFiles\":").append(JsonFieldExtractor.toJsonArray(staged));
        }
        if (turns > 0) extra.append(",\"numTurns\":").append(turns);
        String withExtra = json.substring(0, json.length() - 1) + extra + "}";
        return withField(withExtra, "prompt", prompt);
    }

    /**
     * Returns a JSON object with one more string field, or the object unchanged
     * when the value is {@code null} or empty.
     *
     * @param json  a JSON object, ending in its closing brace
     * @param name  the field name
     * @param value the field value
     * @return the object with the field added
     */
    private static String withField(String json, String name, String value) {
        if (value == null || value.isEmpty()) return json;
        return json.substring(0, json.length() - 1) + ",\"" + name + "\":\""
                + JsonFieldExtractor.escapeJson(value) + "\"}";
    }

    /**
     * Serialises a {@link JobCompletionEvent} to a JSON object string.
     *
     * @param event the event to serialise
     * @return JSON object string
     */
    private String jobEventToJson(JobCompletionEvent event) {
        return jobEventToJson(event, null);
    }

    /**
     * Serialises a {@link JobCompletionEvent} to a JSON object string,
     * optionally including the owning workstream identifier.
     *
     * <p>Three properties of the emitted shape are deliberate:</p>
     * <ul>
     *   <li>{@code timestamp} comes from the event's own time, which is the
     *       persisted row's value when there is one and the constructor stamp
     *       when the event is still purely in memory (a pre-persist
     *       {@code CodingAgentJob} whose terminal event has not landed). Both
     *       the single-job lookup and the workstream listing therefore report
     *       when the job happened, not when the controller read it.</li>
     *   <li>{@code costIncomplete} is always emitted, matching
     *       {@link JobCompletionEvent#toJson()} and the documented wire shape,
     *       so a consumer never has to read its absence as {@code false}.</li>
     *   <li>The cost block is emitted when the total is positive <em>or</em>
     *       the cost is incomplete. A killed session (inactivity, looping, or a
     *       signal) can leave the total at zero despite real, uncosted work, and
     *       the total and breakdowns are still worth reporting as a lower bound.</li>
     * </ul>
     *
     * @param event         the event to serialise
     * @param workstreamId  the workstream that owns this job, or {@code null}
     * @return JSON object string
     */
    private String jobEventToJson(JobCompletionEvent event, String workstreamId) {
        StringBuilder j = new StringBuilder();
        j.append("{");
        j.append("\"jobId\":\"").append(JsonFieldExtractor.escapeJson(event.getJobId())).append("\"");
        j.append(",\"status\":\"").append(event.getStatus().name()).append("\"");
        j.append(",\"description\":\"").append(JsonFieldExtractor.escapeJson(event.getDescription())).append("\"");
        Instant eventTime = event.getEventTime();
        j.append(",\"timestamp\":\"").append(eventTime.toString()).append("\"");
        Instant started = event.getStartedAt();
        if (started != null) {
            j.append(",\"startedAt\":\"").append(started.toString()).append("\"");
        }
        Instant finished = event.getFinishedAt();
        if (finished != null) {
            j.append(",\"finishedAt\":\"").append(finished.toString()).append("\"");
        }
        if (workstreamId != null) {
            j.append(",\"workstreamId\":\"").append(JsonFieldExtractor.escapeJson(workstreamId)).append("\"");
        }
        if (event.getTargetBranch() != null) {
            j.append(",\"targetBranch\":\"").append(JsonFieldExtractor.escapeJson(event.getTargetBranch())).append("\"");
        }
        if (event.getCommitHash() != null) {
            j.append(",\"commitHash\":\"").append(JsonFieldExtractor.escapeJson(event.getCommitHash())).append("\"");
        }
        if (event.getPullRequestUrl() != null) {
            j.append(",\"pullRequestUrl\":\"").append(JsonFieldExtractor.escapeJson(event.getPullRequestUrl())).append("\"");
        }
        if (event.getErrorMessage() != null) {
            j.append(",\"errorMessage\":\"").append(JsonFieldExtractor.escapeJson(event.getErrorMessage())).append("\"");
        }
        if (event.getRescueRef() != null) {
            j.append(",\"rescueRef\":\"").append(JsonFieldExtractor.escapeJson(event.getRescueRef())).append("\"");
        }
        if (event.getValidationRefusal() != null) {
            j.append(",\"").append(ValidationRefusal.JSON_FIELD).append("\":")
                    .append(event.getValidationRefusal().toJson());
        }
        if (event.getBlockedCategory() != null) {
            j.append(",\"blockedCategory\":\"")
                    .append(JsonFieldExtractor.escapeJson(event.getBlockedCategory())).append("\"");
            j.append(",\"blockedDetail\":\"")
                    .append(JsonFieldExtractor.escapeJson(
                            event.getBlockedDetail() == null ? "" : event.getBlockedDetail())).append("\"");
            j.append(",\"blockedVerified\":").append(event.isBlockedVerified());
        }
        double totalCost = event.getTotalCostUsd();
        boolean costIncomplete = event.isCostIncomplete();
        j.append(",\"costIncomplete\":").append(costIncomplete);
        if (totalCost > 0 || costIncomplete) {
            j.append(String.format(",\"totalCostUsd\":%.2f", totalCost));
            Map<String, Double> costByRunner = event.getCostByRunner();
            if (costByRunner != null && !costByRunner.isEmpty()) {
                j.append(",\"costByRunner\":{");
                boolean first = true;
                for (Map.Entry<String, Double> e : costByRunner.entrySet()) {
                    if (!first) j.append(",");
                    first = false;
                    j.append("\"").append(JsonFieldExtractor.escapeJson(e.getKey())).append("\":")
                        .append(String.format("%.2f", e.getValue() != null ? e.getValue() : 0.0));
                }
                j.append("}");
            }
            Map<String, Double> costByModel = event.getCostByModel();
            if (costByModel != null && !costByModel.isEmpty()) {
                j.append(",\"costByModel\":{");
                boolean first = true;
                for (Map.Entry<String, Double> e : costByModel.entrySet()) {
                    if (!first) j.append(",");
                    first = false;
                    j.append("\"").append(JsonFieldExtractor.escapeJson(e.getKey())).append("\":")
                        .append(String.format("%.2f", e.getValue() != null ? e.getValue() : 0.0));
                }
                j.append("}");
            }
        }
        j.append("}");
        return j.toString();
    }
}
