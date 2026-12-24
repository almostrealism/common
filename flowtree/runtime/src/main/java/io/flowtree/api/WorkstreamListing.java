/*
 * Copyright 2026 Michael Murray
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.flowtree.api;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import fi.iki.elonen.NanoHTTPD.IHTTPSession;
import io.flowtree.JsonFieldExtractor;
import io.flowtree.controller.JobRecord;
import io.flowtree.controller.JobStatsStore;
import io.flowtree.github.GitHubProxyHandler;
import io.flowtree.git.RepositoryUrl;
import io.flowtree.github.PullRequest;
import io.flowtree.jobs.JobCompletionEvent;
import io.flowtree.workstream.Workstream;

/**
 * Renders the workstream listing, applying the caller's filters.
 *
 * <p>Separate from {@link FlowTreeApiEndpoint} because the filtering is the
 * substance of the endpoint rather than part of its request routing, and
 * because the endpoint sits at the file-length limit.</p>
 */
final class WorkstreamListing {

    /**
     * The pull requests of each listed branch, shared across every request this
     * process serves so that its lifetimes bound how stale an answer can get
     * rather than one request's duration.
     */
    private static final PullRequestStateCache PULL_REQUESTS = new PullRequestStateCache();

    /**
     * How long, in milliseconds, an enriched listing waits for GitHub when the
     * caller names no {@code enrichmentDeadlineMs}. Below the timeout of the
     * clients that do not name one, so the listing is answered, partially if
     * need be, instead of being abandoned by its caller.
     */
    static final long DEFAULT_ENRICHMENT_DEADLINE_MS = 8_000L;

    /** The longest {@code enrichmentDeadlineMs} a caller may ask for, in milliseconds. */
    static final long MAX_ENRICHMENT_DEADLINE_MS = 120_000L;

    /** Not instantiable: this type is a namespace for the renderer below. */
    private WorkstreamListing() { }

    /**
     * Renders {@code GET /api/workstreams} as a JSON array of registered
     * workstreams with their configuration and capabilities.
     *
     * <p>Accepts optional filters, applied here rather than by the caller so
     * that "which workstreams match this predicate?" costs one request instead
     * of a full listing plus a scan:</p>
     *
     * <ul>
     *   <li>{@code workspaceId} — exact match on the owning workspace.</li>
     *   <li>{@code repoUrl} — matched on repository identity, so the SSH and
     *       HTTPS spellings of one repository are equivalent.</li>
     *   <li>{@code dispatchCapable} — {@code true} or {@code false}.</li>
     *   <li>{@code archived} — {@code true} for archived only, {@code false}
     *       for live only. Supersedes {@code includeArchived}, the older and
     *       coarser parameter, which is still honoured when {@code archived}
     *       is absent.</li>
     *   <li>{@code lifecycle} — exact-match filter on the per-row lifecycle
     *       classification. Applied after enrichment so the same listing
     *       call can ask "show me the merged workstreams" without an extra
     *       round trip per row.</li>
     * </ul>
     *
     * <p>Two further parameters enrich each surviving entry rather than
     * selecting between them:</p>
     *
     * <ul>
     *   <li>{@code includeStatus} — adds {@code lastJobId},
     *       {@code lastJobStatus}, {@code lastJobAt},
     *       {@code lastJobStartedAt} and {@code lastJobFinishedAt}. An
     *       in-flight job past the lost or silence threshold reports the
     *       derived {@code LOST} or {@code UNRESPONSIVE} as its
     *       {@code lastJobStatus}; see
     *       {@link StatsQueryHandler#listedStatus}.</li>
     *   <li>{@code includePullRequest} — adds {@code pullRequest}, read from
     *       the most recent job that recorded one.</li>
     *   <li>{@code includePullRequestState} — adds {@code prCount} and
     *       {@code pullRequestState}, derived from the GitHub pull requests
     *       of {@code defaultBranch} in every state. Both are absent when
     *       those pull requests are not known; see
     *       {@link PullRequestStateCache}.</li>
     *   <li>{@code includeLifecycle} — adds {@code lifecycle} and
     *       {@code lifecycleReason}. The classifier uses GitHub PR state
     *       (when available) plus the persisted last-job timestamp.</li>
     * </ul>
     *
     * <p>All default to off, so the cost of the listing is unchanged for a
     * caller that does not ask for them. The PR and lifecycle enrichments
     * cost one GitHub call per distinct repository in the surviving set, plus
     * a bounded number of per-branch calls on a repository whose pull requests
     * that call does not cover in full; {@link PullRequestStateCache} describes the bound and how long
     * each result is reused.</p>
     *
     * <p>Those GitHub calls are also bounded by time. {@code enrichmentDeadlineMs}
     * says how long the caller is prepared to wait for them, default
     * {@link #DEFAULT_ENRICHMENT_DEADLINE_MS} and at most
     * {@link #MAX_ENRICHMENT_DEADLINE_MS}; a caller sets it below its own read
     * timeout. At the deadline the listing is answered with the pull requests
     * known so far: a row not yet resolved has no {@code prCount} and the
     * lifecycle {@code unknown}, never {@code prCount: 0} or {@code idle}, and
     * the lookups go on in the background, so repeating the listing fills it
     * in.</p>
     *
     * @param session     the request, whose query parameters carry the filters
     * @param workstreams every registered workstream, keyed by id
     * @param stats       supplies the job history and the derived job
     *                    states; a {@code null} handler or one without a
     *                    store leaves the status and pull-request fields absent
     * @return a JSON array of the workstreams that pass every filter
     */
    static String toJson(IHTTPSession session, Map<String, Workstream> workstreams,
            StatsQueryHandler stats) {
        return toJson(session, workstreams, stats, null);
    }

    /**
     * Overload that accepts an injected {@link GitHubProxyHandler} for
     * PR-state enrichment. Production code passes the controller's handler;
     * tests can pass {@code null} and skip the enrichment.
     */
    static String toJson(IHTTPSession session, Map<String, Workstream> workstreams,
            StatsQueryHandler stats, GitHubProxyHandler githubHandler) {
        JobStatsStore statsStore = stats == null ? null : stats.store();
        String workspaceId = RequestParameters.first(session, "workspaceId", null);
        String repoUrl = RequestParameters.first(session, "repoUrl", null);
        String dispatchCapable = RequestParameters.first(session, "dispatchCapable", null);
        String archived = RequestParameters.first(session, "archived", null);
        boolean includeArchived = "true".equalsIgnoreCase(
                RequestParameters.first(session, "includeArchived", "false"));
        boolean includeStatus = "true".equalsIgnoreCase(
                RequestParameters.first(session, "includeStatus", "false"));
        boolean includePullRequest = "true".equalsIgnoreCase(
                RequestParameters.first(session, "includePullRequest", "false"));
        boolean includePullRequestState = "true".equalsIgnoreCase(
                RequestParameters.first(session, "includePullRequestState", "false"));
        boolean includeLifecycle = "true".equalsIgnoreCase(
                RequestParameters.first(session, "includeLifecycle", "false"));
        int idleDays = parseIdleDays(session);
        String lifecycleFilter = RequestParameters.first(session, "lifecycle", "");
        // A lifecycle filter is meaningless without the classification that
        // feeds it — enrich implicitly rather than silently dropping every
        // row when a caller passes `lifecycle` without `includeLifecycle`.
        if (!lifecycleFilter.isEmpty()) {
            includeLifecycle = true;
        }

        // `archived` is the explicit selector; `includeArchived` is the older
        // parameter it generalises. Both are honoured: archived=true means
        // "only archived", archived=false means "only live", and neither means
        // "live unless includeArchived says otherwise".
        Boolean archivedFilter = archived == null ? null : Boolean.valueOf(
                "true".equalsIgnoreCase(archived));

        // First pass: apply the cheap filters so we only pay the per-row
        // GitHub enrichment for surviving workstreams.
        List<Workstream> survivors = new ArrayList<>();
        for (Workstream ws : workstreams.values()) {
            if (archivedFilter != null) {
                if (ws.isArchived() != archivedFilter) continue;
            } else if (!includeArchived && ws.isArchived()) {
                continue;
            }
            if (workspaceId != null && !workspaceId.equals(ws.getWorkspaceId())) continue;
            if (repoUrl != null && !new RepositoryUrl(repoUrl).isSameRepository(new RepositoryUrl(ws.getRepoUrl()))) {
                continue;
            }
            if (dispatchCapable != null
                    && ws.isDispatchCapable() != "true".equalsIgnoreCase(dispatchCapable)) {
                continue;
            }
            survivors.add(ws);
        }

        if ((includePullRequestState || includeLifecycle) && githubHandler != null) {
            long deadline = RequestParameters.number(session, "enrichmentDeadlineMs",
                    DEFAULT_ENRICHMENT_DEADLINE_MS);
            if (deadline <= 0) deadline = DEFAULT_ENRICHMENT_DEADLINE_MS;
            PULL_REQUESTS.warmWithin(githubHandler, survivors,
                    Math.min(deadline, MAX_ENRICHMENT_DEADLINE_MS));
        }

        StringBuilder json = new StringBuilder("[");
        boolean first = true;
        for (Workstream ws : survivors) {
            boolean enriched = false;
            StringBuilder extras = new StringBuilder();
            if ((includeStatus || includePullRequest) && statsStore != null) {
                String statusExtras = statusFields(ws, stats, includeStatus, includePullRequest);
                if (!statusExtras.isEmpty()) {
                    extras.append(statusExtras);
                    enriched = true;
                }
            }
            String lifecycleLabel = null;
            if (includePullRequestState || includeLifecycle) {
                String prFields = prAndLifecycleFields(ws, statsStore,
                        includePullRequestState, includeLifecycle, idleDays);
                if (!prFields.isEmpty()) {
                    extras.append(prFields);
                    enriched = true;
                    lifecycleLabel = LifecycleClassifier.extractLifecycle(prFields);
                }
            }
            // Apply the lifecycle filter now that the classification has run;
            // a `merged` filter must drop rows whose classification is anything
            // else, including rows the enrichment would have added.
            if (!lifecycleFilter.isEmpty()
                    && !lifecycleFilter.equals(lifecycleLabel == null ? "" : lifecycleLabel)) {
                continue;
            }
            if (!first) json.append(",");
            first = false;
            String summary = ws.toSummaryJson();
            if (enriched) {
                json.append(summary, 0, summary.length() - 1).append(extras).append("}");
            } else {
                json.append(summary);
            }
        }
        json.append("]");
        return json.toString();
    }

    /**
     * Parses the {@code idleDays} query parameter, falling back to 14 when
     * absent, blank, non-numeric, or non-positive.
     *
     * @param session the request whose query parameters carry the filter
     * @return the idle window in days
     */
    private static int parseIdleDays(IHTTPSession session) {
        String raw = RequestParameters.first(session, "idleDays", "14");
        try {
            int n = Integer.parseInt(raw);
            return n > 0 ? n : 14;
        } catch (NumberFormatException e) {
            return 14;
        }
    }

    /**
     * Builds the {@code pullRequestState} / {@code prCount} / {@code lifecycle} /
     * {@code lifecycleReason} members for a single workstream. The workstream's
     * PR data is sourced from {@link #PULL_REQUESTS}. The classifier consults PR state, the persisted last
     * job time, and the workstream's {@code kind} so a standing workstream
     * never reports {@code merged} regardless of PR state.
     *
     * <p>{@code branchPrs} is {@code null} when the branch's pull requests are
     * not known (see {@link PullRequestStateCache#pullRequests}) and empty when
     * the branch is known to have none. {@code prCount} is omitted in the first
     * case rather than reported as {@code 0}, and
     * {@link LifecycleClassifier#classify} reads the first as "unknown" and the
     * second as "idle".</p>
     *
     * @param statsStore supplies the workstream's most recent job timestamp
     *                   for the classifier's idle-window comparison;
     *                   {@code null} leaves that comparison unavailable
     */
    private static String prAndLifecycleFields(Workstream ws, JobStatsStore statsStore,
                                                boolean includePullRequestState,
                                                boolean includeLifecycle,
                                                int idleDays) {
        StringBuilder extras = new StringBuilder();
        String ownerRepo = GitHubProxyHandler.extractOwnerRepo(ws.getRepoUrl());
        String branch = ws.getDefaultBranch();
        List<JsonNode> branchPrs = PULL_REQUESTS.pullRequests(ownerRepo, branch);

        if (includePullRequestState && branchPrs != null) {
            extras.append(",\"prCount\":").append(branchPrs.size());
            if (!branchPrs.isEmpty()) {
                JsonNode pr = branchPrs.get(0);
                extras.append(",\"pullRequestState\":").append(prStateJson(pr));
            }
        }

        if (includeLifecycle) {
            Instant lastJobAt = null;
            if (statsStore != null) {
                List<JobCompletionEvent> recent = statsStore.getRecentJobs(ws.getWorkstreamId(), 1);
                if (!recent.isEmpty()) lastJobAt = recent.get(0).getEventTime();
            }
            LifecycleClassifier.Classification cls =
                    LifecycleClassifier.classify(ws, branchPrs, idleDays, lastJobAt);
            extras.append(",\"lifecycle\":\"").append(cls.label).append("\"");
            if (cls.reason != null) {
                extras.append(",\"lifecycleReason\":\"")
                        .append(JsonFieldExtractor.escapeJson(cls.reason)).append("\"");
            }
        }
        return extras.toString();
    }

    /** Renders a single GitHub PR as a JSON object suitable for the {@code pullRequestState} field. */
    private static String prStateJson(JsonNode pr) {
        StringBuilder sb = new StringBuilder("{");
        boolean merged = new PullRequest(pr).isMerged();
        String state = pr.path("state").asText("");
        String effective = merged ? "merged" : state;
        sb.append("\"state\":\"").append(effective).append("\"");
        sb.append(",\"merged\":").append(merged);
        if (!pr.path("merged_at").isMissingNode() && !pr.path("merged_at").isNull()) {
            sb.append(",\"mergedAt\":\"").append(pr.path("merged_at").asText()).append("\"");
        }
        if (!pr.path("closed_at").isMissingNode() && !pr.path("closed_at").isNull()) {
            sb.append(",\"closedAt\":\"").append(pr.path("closed_at").asText()).append("\"");
        }
        sb.append(",\"number\":").append(pr.path("number").asInt());
        sb.append(",\"url\":\"").append(JsonFieldExtractor.escapeJson(pr.path("html_url").asText())).append("\"");
        sb.append("}");
        return sb.toString();
    }

    /**
     * Renders the requested status and pull-request fields for one workstream
     * as JSON object members, each with a leading comma so the caller can
     * splice them into the summary object.
     *
     * <p>Both requests are served from a single job-history read. The
     * pull-request URL is taken from the most recent job that recorded one
     * rather than from the newest job alone, because a workstream's PR does
     * not stop existing when a later job runs without touching it.</p>
     *
     * <p>Timestamps are ISO-8601, matching how the rest of the tool surface
     * renders them; {@code toSummaryJson} itself carries no timestamps to
     * follow.</p>
     *
     * <p>Three timestamp fields are emitted when the row's {@code completed_at}
     * and {@code started_at} differ: {@code lastJobStartedAt} (always) and
     * {@code lastJobFinishedAt} (only when {@code completed_at} is non-null).
     * {@code lastJobAt} is retained as a backwards-compatible alias for the
     * finished-at value when present, so existing callers keep working. Both
     * come from the persisted row, not the constructor stamp, so two listings
     * issued seconds apart return byte-identical values for the same workstream.</p>
     *
     * <p>{@code lastJobStatus} is the derived label from
     * {@link StatsQueryHandler#listedStatus}, so an in-flight job past its
     * lost or silence threshold reads {@code LOST} or {@code UNRESPONSIVE}
     * rather than the stale persisted {@code SUBMITTED} or {@code STARTED}.</p>
     *
     * @param ws                 the workstream to describe
     * @param stats              the job history to read and the thresholds
     *                           the derived status uses; its store is non-null
     * @param includeStatus      whether to emit the last-job fields
     * @param includePullRequest whether to emit the pull-request field
     * @return the members to splice in, or an empty string when there is
     *         nothing to add
     */
    private static String statusFields(Workstream ws, StatsQueryHandler stats,
            boolean includeStatus, boolean includePullRequest) {
        List<JobRecord> recent =
                stats.store().getRecentJobRecords(ws.getWorkstreamId(), PR_SEARCH_DEPTH);
        if (recent.isEmpty()) return "";

        StringBuilder json = new StringBuilder();
        if (includeStatus) {
            JobCompletionEvent latest = recent.get(0).event();
            if (latest.getJobId() != null) {
                json.append(",\"lastJobId\":\"").append(latest.getJobId()).append("\"");
            }
            String status = stats.listedStatus(recent.get(0), Instant.now());
            if (status != null) {
                json.append(",\"lastJobStatus\":\"").append(status).append("\"");
            }
            // getEventTime() returns the persisted row time (or the constructor
            // stamp as a fallback). Use this instead of getTimestamp() to keep
            // two listings issued seconds apart byte-identical.
            Instant eventTime = latest.getEventTime();
            Instant started = latest.getStartedAt();
            Instant finished = latest.getFinishedAt();
            if (eventTime != null) {
                json.append(",\"lastJobAt\":\"").append(eventTime).append("\"");
            }
            if (started != null) {
                json.append(",\"lastJobStartedAt\":\"").append(started).append("\"");
            }
            if (finished != null) {
                json.append(",\"lastJobFinishedAt\":\"").append(finished).append("\"");
            }
        }
        if (includePullRequest) {
            for (JobRecord record : recent) {
                String url = record.event().getPullRequestUrl();
                if (url == null || url.isEmpty()) continue;
                json.append(",\"pullRequest\":{\"url\":\"").append(url).append("\"");
                int number = PullRequest.numberFromUrl(url);
                if (number > 0) json.append(",\"number\":").append(number);
                json.append("}");
                break;
            }
        }
        return json.toString();
    }

    /**
     * How far back to look for a recorded pull request. Deep enough that a run
     * of follow-up jobs does not hide the PR they belong to, shallow enough
     * that the read stays a single indexed query per workstream.
     */
    private static final int PR_SEARCH_DEPTH = 20;
}