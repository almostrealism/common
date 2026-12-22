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
import fi.iki.elonen.NanoHTTPD.IHTTPSession;
import fi.iki.elonen.NanoHTTPD.Response;
import io.flowtree.JsonFieldExtractor;
import io.flowtree.jobs.BlockReport;
import io.flowtree.jobs.BlockReportRegistry;

import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Handles the job "blocked" endpoint
 * ({@code POST|GET /api/workstreams/{id}/jobs/{jobId}/blocked}) for
 * {@link FlowTreeApiEndpoint}.
 *
 * <p>The {@code job_report_blocked} ar-manager tool POSTs a {@code category}
 * (one of {@link BlockReport#CATEGORIES}) and a free-text {@code detail}; the
 * handler records the claim in a {@link BlockReportRegistry} keyed by job id. A
 * category outside the fixed set is rejected with a 400, so only a well-formed
 * claim is ever stored.</p>
 *
 * <p>The worker that ran the job reads the claim back with a GET before it
 * decides whether to run enforcement (see {@link BlockReport#fetch(String,
 * String, boolean)}). The GET answers {@code {"blocked":true,"category":...,
 * "detail":...}} when a report exists and {@code {"blocked":false}} otherwise.
 * Verification is the worker's concern; the controller only stores and returns
 * the agent's claim.</p>
 *
 * <p>A {@link BlockReport#MISSING_RESOURCE} report may also carry
 * {@code rerunRequiredLabels}, an object of the Node labels the work should
 * continue on. The handler passes it to {@link BlockedJobRerun}, which re-runs
 * the job on those labels once it ends blocked, and refuses the whole report
 * with a 400 when the re-run cannot be promised, so the agent can report the
 * block again without it. A later report that names no labels withdraws an
 * earlier request.</p>
 *
 * <p>A report may also carry an owner-action verdict ({@code ownerAction},
 * {@code gate}, {@code paths}; see {@link BlockReport#isOwnerAction()}). An
 * inconsistent verdict — a gate or paths without {@code ownerAction}, an
 * {@code ownerAction} without a gate and at least one path, or one on an
 * {@link BlockReport#ALREADY_DONE} report, which {@link BlockReport} itself
 * refuses — is answered with a 400 before
 * anything is recorded, so a stored verdict always names what the controller
 * needs to hold a gate. A report without the fields is recorded as before.</p>
 *
 * @author Michael Murray
 * @see FlowTreeApiEndpoint
 * @see BlockReportRegistry
 */
public final class BlockedEndpointHandler {

    /** The request field naming the labels a blocked job's work should continue on. */
    static final String RERUN_LABELS_FIELD = "rerunRequiredLabels";

    /** The controller's record of reported blocks, keyed by job id. */
    private final BlockReportRegistry registry;
    /** Re-runs a blocked job on the labels it named, or {@code null} when re-runs are unavailable. */
    private final BlockedJobRerun rerun;
    /** Reads the POST body from a NanoHTTPD session; reused from the parent endpoint. */
    private final Function<IHTTPSession, String> readBody;
    /** Builds a 400 error response with the given message. */
    private final Function<String, Response> errorResponse;
    /** Emits a log line via the parent endpoint's logger. */
    private final Consumer<String> log;

    /**
     * Constructs a handler bound to the given registry, which refuses every
     * request to re-run a blocked job.
     *
     * @param registry      the registry reports are recorded in and read from
     * @param readBody      body reader supplied by the parent endpoint
     * @param errorResponse 400-error response factory
     * @param log           log line consumer
     */
    BlockedEndpointHandler(BlockReportRegistry registry,
                           Function<IHTTPSession, String> readBody,
                           Function<String, Response> errorResponse,
                           Consumer<String> log) {
        this(registry, null, readBody, errorResponse, log);
    }

    /**
     * Constructs a handler bound to the given registry and re-run collaborator.
     *
     * @param registry      the registry reports are recorded in and read from
     * @param rerun         re-runs a blocked job on the labels it named, or
     *                      {@code null} to refuse every such request
     * @param readBody      body reader supplied by the parent endpoint
     * @param errorResponse 400-error response factory
     * @param log           log line consumer
     */
    BlockedEndpointHandler(BlockReportRegistry registry,
                           BlockedJobRerun rerun,
                           Function<IHTTPSession, String> readBody,
                           Function<String, Response> errorResponse,
                           Consumer<String> log) {
        this.registry = registry;
        this.rerun = rerun;
        this.readBody = readBody;
        this.errorResponse = errorResponse;
        this.log = log;
    }

    /**
     * Records a block an agent reported for a job, and the request to re-run it
     * on other Node labels when the report carries one.
     *
     * @param session the HTTP session carrying the {@code category}/{@code detail} body
     * @param jobId   the job identifier from the URL path, or {@code null}
     * @return a JSON response: {@code {"ok":true}} on success, with
     *         {@code rerunRequested} and the labels when a re-run was requested;
     *         400 on a missing job id, an unknown category, an inconsistent
     *         owner-action verdict, or a re-run request that cannot be honoured
     */
    public Response handlePost(IHTTPSession session, String jobId) {
        if (jobId == null || jobId.isEmpty()) {
            return errorResponse.apply("A block can only be reported for a job");
        }
        String body = readBody.apply(session);
        if (body == null) {
            return errorResponse.apply("Failed to read request body");
        }
        String category = JsonFieldExtractor.extractString(body, "category");
        if (!BlockReport.isValidCategory(category)) {
            return errorResponse.apply("Unknown block category: " + category
                    + "; expected one of " + BlockReport.CATEGORIES);
        }
        BlockReport report;
        try {
            report = new BlockReport(category, JsonFieldExtractor.extractString(body, "detail"), false,
                    JsonFieldExtractor.getBoolean(body, "ownerAction", false),
                    JsonFieldExtractor.extractString(body, "gate"),
                    JsonFieldExtractor.extractStrictStringArray(body, "paths"));
        } catch (IllegalArgumentException e) {
            return errorResponse.apply(e.getMessage());
        }
        // Non-string label values are dropped; rejecting them is the tracker follow-up
        // "Reject non-string rerunLabels values in the job blocked endpoint".
        Map<String, String> rerunLabels = JsonFieldExtractor.extractStringObject(body, RERUN_LABELS_FIELD);
        if (JsonFieldExtractor.hasField(body, RERUN_LABELS_FIELD)) {
            String refusal = requestRerun(jobId, category, rerunLabels);
            if (refusal != null) return errorResponse.apply(refusal);
        } else if (rerun != null) {
            rerun.withdraw(jobId);
        }
        registry.record(jobId, report);
        log.accept("Job " + jobId + " reported blocked (" + category + ")");
        String rerunJson = rerunLabels.isEmpty() ? ""
                : ",\"rerunRequested\":true,\"" + RERUN_LABELS_FIELD + "\":"
                        + JsonFieldExtractor.toJsonObject(rerunLabels);
        return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "application/json",
                "{\"ok\":true" + rerunJson + "}");
    }

    /**
     * Records a request to re-run a blocked job on other Node labels.
     *
     * @param jobId    the job reporting the block
     * @param category the block category the report names
     * @param labels   the labels the work should continue on, as parsed; empty
     *                 when the field was present but named no string labels
     * @return why the request is refused, or {@code null} when it was recorded
     */
    private String requestRerun(String jobId, String category, Map<String, String> labels) {
        if (!BlockReport.MISSING_RESOURCE.equals(category)) {
            return RERUN_LABELS_FIELD + " is only accepted with category "
                    + BlockReport.MISSING_RESOURCE + ", not " + category;
        }
        if (labels.isEmpty()) {
            return RERUN_LABELS_FIELD + " must be an object of label names to string values";
        }
        if (rerun == null) {
            return "This controller cannot re-run a blocked job";
        }
        return rerun.request(jobId, labels);
    }

    /**
     * Returns the block reported for a job, for the worker to read before it
     * runs enforcement. The report is consumed as it is read; a job's block is
     * delivered once, to the one worker that acts on it.
     *
     * @param jobId the job identifier from the URL path, or {@code null}
     * @return {@code {"blocked":true,"category":...,"detail":...}} when a report
     *         exists, {@code {"blocked":false}} otherwise
     */
    public Response handleGet(String jobId) {
        BlockReport report = jobId == null ? null : registry.consume(jobId).orElse(null);
        if (report == null) {
            return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "application/json",
                    "{\"blocked\":false}");
        }
        String verdict = !report.isOwnerAction() ? ""
                : ",\"ownerAction\":true,\"gate\":\"" + JsonFieldExtractor.escapeJson(report.getGate())
                        + "\",\"paths\":" + JsonFieldExtractor.toJsonArray(report.getPaths());
        String json = "{\"blocked\":true,\"category\":\""
                + JsonFieldExtractor.escapeJson(report.getCategory())
                + "\",\"detail\":\"" + JsonFieldExtractor.escapeJson(report.getDetail()) + "\"" + verdict + "}";
        return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "application/json", json);
    }
}
