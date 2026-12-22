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

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

/**
 * A structured "blocked" report produced when a coding agent cannot proceed and
 * declares so through the {@code job_report_blocked} ar-manager tool rather than
 * exiting with free text. It names <em>why</em> the agent stopped from a fixed
 * {@linkplain #CATEGORIES category set} and carries a free-text {@code detail}.
 *
 * <p>A report is the agent's claim. The harness re-verifies a claim where it can:
 * a {@link #GUARDRAIL} block asserts that a guardrail or hook denied the agent,
 * which the worker confirms against the denials actually recorded in the session
 * (see {@link #fetch(String, String, boolean)}). A claim the harness cannot corroborate
 * is kept but marked {@linkplain #isVerified() unverified} so a reader can tell a
 * confirmed block from an asserted one. Claims in the other categories carry no
 * such invariant and are always considered verified.</p>
 *
 * <p>The report drives three outcomes on the worker: {@link EnforcementRunner}
 * does not retry a blocked job, {@link CodingAgentJobEvent} reports it with the
 * terminal {@link JobCompletionEvent.Status#BLOCKED} status, and the category
 * and detail travel on the completion event so they surface in
 * {@code workstream_get_job}.</p>
 *
 * <p>A report may also carry a structured <em>owner-action verdict</em>: the
 * agent states that only the repository owner can clear the block
 * ({@link #isOwnerAction()}), names the CI {@linkplain #getGate() gate} that
 * needs the owner, and the repository {@linkplain #getPaths() paths} the
 * verdict concerns. These are fields of their own, never recovered from the
 * detail text; a report without them behaves exactly as one did before they
 * existed. The controller uses them to hold that gate's remediation on the
 * pull request until the paths change or the owner acts.</p>
 *
 * @author Michael Murray
 */
public final class BlockReport {

    /** A guardrail or hook denied an action the agent needed to take. */
    public static final String GUARDRAIL = "guardrail";
    /** A resource the task requires (a library, a model file, a credential) is absent. */
    public static final String MISSING_RESOURCE = "missing_resource";
    /** The task cannot be acted on as stated without a clarifying decision. */
    public static final String AMBIGUOUS_TASK = "ambiguous_task";
    /** The requested change falls outside what this branch should carry. */
    public static final String OUT_OF_SCOPE = "out_of_scope";
    /** The work already exists (typically already on the base branch). */
    public static final String ALREADY_DONE = "already_done";

    /**
     * The complete, fixed set of block categories. A report whose category is
     * outside this set is rejected at the controller endpoint, so every report
     * that reaches the worker names one of these.
     */
    public static final Set<String> CATEGORIES = Set.of(
            GUARDRAIL, MISSING_RESOURCE, AMBIGUOUS_TASK, OUT_OF_SCOPE, ALREADY_DONE);

    /** The block category; always a member of {@link #CATEGORIES}. */
    private final String category;
    /** Free-text explanation the agent supplied, never {@code null}. */
    private final String detail;
    /** Whether the harness corroborated the claim; see the class javadoc. */
    private final boolean verified;
    /** Whether only the repository owner can clear the block. */
    private final boolean ownerAction;
    /** The CI gate the owner must clear, or empty when no owner-action verdict was given. */
    private final String gate;
    /** The repository paths the owner-action verdict concerns; empty when none was given. */
    private final List<String> paths;

    /**
     * Creates a block report.
     *
     * @param category the block category; must be a member of {@link #CATEGORIES}
     * @param detail   the agent's free-text explanation; {@code null} becomes empty
     * @param verified whether the harness corroborated the claim
     * @throws IllegalArgumentException if {@code category} is not a known category
     */
    public BlockReport(String category, String detail, boolean verified) {
        this(category, detail, verified, false, null, null);
    }

    /**
     * Creates a block report that may carry an owner-action verdict. The
     * verdict must be consistent, so a recorded one always names what the
     * controller needs to hold a gate: an owner-action report names a gate and
     * at least one path and is not {@link #ALREADY_DONE}, and a report without
     * one names neither. Blank paths are dropped and each is stripped.
     *
     * @param category    the block category; must be a member of {@link #CATEGORIES}
     * @param detail      the agent's free-text explanation; {@code null} becomes empty
     * @param verified    whether the harness corroborated the claim
     * @param ownerAction whether only the repository owner can clear the block
     * @param gate        the CI gate the owner must clear; {@code null} becomes empty
     * @param paths       the repository paths the verdict concerns; {@code null} becomes empty
     * @throws IllegalArgumentException if {@code category} is not a known category,
     *         or the owner-action verdict is inconsistent; the message says why
     */
    public BlockReport(String category, String detail, boolean verified,
                       boolean ownerAction, String gate, List<String> paths) {
        if (!isValidCategory(category)) {
            throw new IllegalArgumentException("Unknown block category: " + category);
        }
        this.category = category;
        this.detail = detail == null ? "" : detail;
        this.verified = verified;
        this.ownerAction = ownerAction;
        this.gate = gate == null ? "" : gate.strip();
        this.paths = paths == null ? List.of()
                : paths.stream().map(String::strip).filter(p -> !p.isEmpty()).toList();
        if (!ownerAction) {
            if (!this.gate.isEmpty() || !this.paths.isEmpty()) {
                throw new IllegalArgumentException("gate and paths are only accepted with ownerAction");
            }
        } else if (isAlreadyDone()) {
            throw new IllegalArgumentException("ownerAction is not accepted with category " + ALREADY_DONE);
        } else if (this.gate.isEmpty() || this.paths.isEmpty()) {
            throw new IllegalArgumentException("ownerAction needs a gate and at least one path");
        }
    }

    /**
     * Returns whether {@code category} is one of the known {@link #CATEGORIES}.
     *
     * @param category the candidate category; {@code null} is not valid
     * @return {@code true} when the category is recognised
     */
    public static boolean isValidCategory(String category) {
        return category != null && CATEGORIES.contains(category);
    }

    /** Returns the block category; always a member of {@link #CATEGORIES}. */
    public String getCategory() { return category; }

    /** Returns the agent's free-text explanation; never {@code null}. */
    public String getDetail() { return detail; }

    /**
     * Returns whether the harness corroborated this claim. Always {@code true}
     * outside {@link #GUARDRAIL}; for a guardrail block, {@code true} only when a
     * tool or permission denial was recorded in the session.
     *
     * @return {@code true} when the claim is verified
     */
    public boolean isVerified() { return verified; }

    /**
     * Returns whether the agent stated that only the repository owner can
     * clear this block, naming the gate and the paths it concerns.
     *
     * @return {@code true} for an owner-action verdict
     */
    public boolean isOwnerAction() { return ownerAction; }

    /** Returns the CI gate the owner must clear; empty when no owner-action verdict was given. */
    public String getGate() { return gate; }

    /** Returns the repository paths the owner-action verdict concerns; empty when none were given. */
    public List<String> getPaths() { return paths; }

    /**
     * Returns whether the agent reported that the work already exists, the
     * verdict whose cure is mechanical: publish the base-branch merge the
     * harness made, or re-run CI on the current head.
     *
     * @return {@code true} for an {@link #ALREADY_DONE} report
     */
    public boolean isAlreadyDone() { return ALREADY_DONE.equals(category); }

    /**
     * Returns a human-readable one-line summary suitable for the completion
     * event's error-message slot, naming the category, the verification state
     * when a guardrail claim could not be confirmed, and the detail.
     *
     * @return the summary, never {@code null}
     */
    public String describe() {
        StringBuilder sb = new StringBuilder("Agent reported blocked (").append(category);
        if (!verified) {
            sb.append(", unverified");
        }
        sb.append(")");
        if (!detail.isEmpty()) {
            sb.append(": ").append(detail);
        }
        return sb.toString();
    }

    /**
     * Fetches the block report the agent recorded for a job, computing its
     * verification state from the session's recorded denials.
     *
     * <p>Reads {@code GET .../api/workstreams/{id}/jobs/{jobId}/blocked} on the
     * controller, where the {@code job_report_blocked} tool posted the claim.
     * The read URL is derived from the job's {@code jobId} and the controller
     * base of {@code workstreamUrl} rather than by appending to
     * {@code workstreamUrl} directly: a job's workstream URL is not always a job
     * URL (completion-listener jobs carry the workstream-level
     * {@code .../api/workstreams/{id}}), and appending {@code /blocked} to that
     * would query a path with no job id and never see the report.</p>
     *
     * <p>A {@link #GUARDRAIL} claim is marked verified only when
     * {@code denialRecorded} is {@code true} — i.e. the session actually
     * recorded a tool or permission denial; a guardrail claim with no such
     * denial is kept but marked unverified. Claims in the other categories are
     * always verified.</p>
     *
     * <p>Fire-and-forget: any transport error, a missing record, or a malformed
     * response yields {@code null} (the job was not reported blocked), so a
     * controller hiccup never turns a normal job into a blocked one.</p>
     *
     * @param workstreamUrl  the job's workstream (or workstream-job) URL, from
     *                       which the controller base and workstream id are
     *                       taken; {@code null}/empty when no controller is
     *                       configured
     * @param jobId          the job to read the block for; {@code null}/empty
     *                       when unknown
     * @param denialRecorded whether the session recorded a tool or permission denial
     * @return the fetched report, or {@code null} when the job was not reported blocked
     */
    public static BlockReport fetch(String workstreamUrl, String jobId, boolean denialRecorded) {
        String url = blockedUrl(workstreamUrl, jobId);
        if (url == null) {
            return null;
        }
        String body = get(url);
        if (body == null || !JsonFieldExtractor.extractBoolean(body, "blocked")) {
            return null;
        }
        String category = JsonFieldExtractor.extractString(body, "category");
        if (!isValidCategory(category)) {
            return null;
        }
        String detail = JsonFieldExtractor.extractString(body, "detail");
        boolean verified = !GUARDRAIL.equals(category) || denialRecorded;
        try {
            return new BlockReport(category, detail, verified,
                    JsonFieldExtractor.extractBoolean(body, "ownerAction"),
                    JsonFieldExtractor.extractString(body, "gate"),
                    JsonFieldExtractor.extractStringArray(body, "paths"));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Builds the controller URL that serves a job's block report, rebuilding it
     * around the job id so it is correct whether or not {@code workstreamUrl}
     * already names a job.
     *
     * <p>The controller base and workstream id are taken from
     * {@code workstreamUrl} and recombined with {@code jobId} as
     * {@code <base>/api/workstreams/<wsId>/jobs/<jobId>/blocked}, mirroring
     * {@link ConversationCatchUp#mailboxUrlFor(String)}.</p>
     *
     * @param workstreamUrl the job's workstream (or workstream-job) URL, or
     *                      {@code null}/empty
     * @param jobId         the job to read the block for, or {@code null}/empty
     * @return the blocked-report URL, or {@code null} when either input is
     *         missing or {@code workstreamUrl} is not a workstream URL
     */
    static String blockedUrl(String workstreamUrl, String jobId) {
        if (workstreamUrl == null || workstreamUrl.isEmpty()
                || jobId == null || jobId.isEmpty()) {
            return null;
        }
        String base = WorkspaceResolver.extractControllerBaseUrl(workstreamUrl);
        String workstreamId = WorkspaceResolver.extractWorkstreamId(workstreamUrl);
        if (base == null || workstreamId == null || workstreamId.isEmpty()) {
            return null;
        }
        return base + "/api/workstreams/" + workstreamId + "/jobs/" + jobId + "/blocked";
    }

    /**
     * Issues a short GET and returns the response body, or {@code null} on any
     * non-200 status or transport failure.
     *
     * @param url the absolute URL to read
     * @return the response body, or {@code null}
     */
    private static String get(String url) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            if (conn.getResponseCode() != HttpURLConnection.HTTP_OK) {
                return null;
            }
            try (InputStream in = conn.getInputStream()) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        } catch (IOException e) {
            return null;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }
}
