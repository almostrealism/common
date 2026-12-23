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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.flowtree.github.PullRequest;
import io.flowtree.slack.SlackNotifier;
import io.flowtree.tracker.TrackerService;
import io.flowtree.tracker.TrackerService.TaskHeadline;
import io.flowtree.tracker.TrackerService.TaskHeadlines;
import io.flowtree.workstream.Workstream;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

/**
 * What the controller proposes for a workstream once its pull request has
 * merged: archive it, wait until its jobs finish, or nothing at all.
 *
 * <p>A merged branch usually means the workstream is finished, but only
 * usually. The offer is therefore a proposal posted with the merge
 * announcement, never an archive: a person (or {@code /flowtree archive},
 * {@code workstream_archive}) carries it out. The disposition is decided in
 * this order:</p>
 * <ol>
 *   <li>{@link Disposition#NOT_ELIGIBLE} for a workstream that outlives any
 *       one pull request — {@code kind} {@code standing} or
 *       {@code orchestrator}, or one granted the {@code planner} tracker role
 *       — and for one already archived. Nothing is added to the merge
 *       announcement.</li>
 *   <li>{@link Disposition#DEFERRED} while any job on the workstream is
 *       running or accepted but not yet started: archiving then would strand
 *       that job, so the announcement names the jobs instead of offering.</li>
 *   <li>{@link Disposition#DEFERRED} while another pull request on the
 *       workstream's branch is still open, in its own repository or in any
 *       dependent repository the branch is carried into: an open pull request
 *       is the strongest sign the work goes on, so the announcement names them
 *       instead of offering. When those pull requests cannot be checked (the
 *       lookup failed, timed out, or returned a state that cannot be read) the
 *       offer is deferred too, since "unknown" must never read as "nothing
 *       open".</li>
 *   <li>{@link Disposition#OFFERED} otherwise, listing the open
 *       {@code backlog} tasks still linked to the workstream. Close-out
 *       finishes the linked {@code ready} tasks on merge; a backlog task is
 *       left linked, and has to be closed or unlinked so it can be picked up
 *       afresh.</li>
 * </ol>
 *
 * @param workstreamId   the workstream whose pull request merged
 * @param disposition    what is proposed
 * @param reason         why, in a few words
 * @param inFlightJobIds the running or pending jobs; empty unless deferred
 * @param openPullRequests the other pull requests still open on the branch;
 *                       empty unless deferred for them
 * @param linkedBacklog  the open backlog tasks still linked; empty unless offered
 * @param backlogOmitted how many further linked backlog tasks the tracker's
 *                       first page left out of {@code linkedBacklog}
 * @param backlogError   why the linked tasks could not be listed, or {@code null}
 * @author Michael Murray
 * @see GitHubWebhookHandler
 */
public record MergeArchiveOffer(String workstreamId, Disposition disposition, String reason,
                                List<String> inFlightJobIds, List<PullRequest> openPullRequests,
                                List<TaskHeadline> linkedBacklog,
                                int backlogOmitted, String backlogError) {

    /** Builds the JSON form returned in the webhook response. */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * What the JSON form says in place of {@link #backlogError()}. The JSON is
     * returned to GitHub, which keeps it in the webhook's delivery log, so it
     * must not echo the tracker's own error text (a raw HTTP error body, for
     * example); the full message is written to the controller log instead.
     */
    public static final String BACKLOG_ERROR_SUMMARY =
            "the tracker could not list the linked backlog tasks; see the controller log";

    /**
     * The reason given when the branch's other pull requests could not be
     * checked, so whether one is still open is unknown.
     */
    public static final String UNCHECKED_PULL_REQUESTS =
            "the branch's other pull requests could not be checked";

    /** What the controller proposes for a workstream whose pull request merged. */
    public enum Disposition {
        /** Archiving is offered. */
        OFFERED,
        /**
         * A job is running or pending, or another pull request on the branch
         * is open or could not be checked; archiving is not offered yet.
         */
        DEFERRED,
        /** The workstream is never archived on a merge. */
        NOT_ELIGIBLE
    }

    /**
     * Decides the offer for a workstream whose pull request merged.
     *
     * @param workstream       the workstream
     * @param inFlightJobIds   the workstream's running or pending jobs
     * @param openPullRequests lists the pull requests still open on the
     *                         workstream's branch, as
     *                         {@link Workstream#openPullRequests} does, returning
     *                         {@code null} when they could not be checked; asked
     *                         only when nothing earlier decides the offer
     * @param tracker          the tracker to list linked backlog tasks from, or
     *                         {@code null} when none is configured
     * @return the offer
     */
    public static MergeArchiveOffer of(Workstream workstream, List<String> inFlightJobIds,
                                       Supplier<List<PullRequest>> openPullRequests,
                                       TrackerService tracker) {
        String id = workstream.getWorkstreamId();
        String exemption = workstream.getArchivalExemption();
        if (exemption != null) {
            return notEligible(id, "exempt as " + exemption + ": outlives any one pull request");
        }
        if (workstream.isArchived()) return notEligible(id, "already archived");
        if (!inFlightJobIds.isEmpty()) {
            return new MergeArchiveOffer(id, Disposition.DEFERRED,
                    inFlightJobIds.size() + " job(s) still running or pending",
                    List.copyOf(inFlightJobIds), List.of(), List.of(), 0, null);
        }
        // Known limitation, filed in the tracker: the merged PR itself is not
        // excluded, so a lagging GitHub listing that still shows it open defers the offer.
        List<PullRequest> open = openPullRequests.get();
        if (open == null) {
            return new MergeArchiveOffer(id, Disposition.DEFERRED, UNCHECKED_PULL_REQUESTS,
                    List.of(), List.of(), List.of(), 0, null);
        }
        if (!open.isEmpty()) {
            return new MergeArchiveOffer(id, Disposition.DEFERRED,
                    open.size() + " other pull request(s) still open on the branch",
                    List.of(), List.copyOf(open), List.of(), 0, null);
        }
        if (tracker == null) return offered(id, new TaskHeadlines(List.of(), 0), null);
        try {
            return offered(id, tracker.openBacklogTasks(id), null);
        } catch (IOException e) {
            return offered(id, new TaskHeadlines(List.of(), 0), e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    /**
     * Builds an offer to archive a workstream with no job running or pending
     * and no other pull request open on its branch.
     *
     * @param workstreamId the workstream
     * @param backlog      the linked backlog tasks the tracker listed
     * @param backlogError why the tasks could not be listed, or {@code null}
     * @return the offer
     */
    private static MergeArchiveOffer offered(String workstreamId, TaskHeadlines backlog,
                                             String backlogError) {
        return new MergeArchiveOffer(workstreamId, Disposition.OFFERED,
                "no job running or pending and no other pull request open",
                List.of(), List.of(), backlog.tasks(), backlog.omitted(), backlogError);
    }

    /**
     * Builds an offer for a workstream that is never archived on a merge.
     *
     * @param workstreamId the workstream
     * @param reason       why it is not eligible
     * @return the offer
     */
    private static MergeArchiveOffer notEligible(String workstreamId, String reason) {
        return new MergeArchiveOffer(workstreamId, Disposition.NOT_ELIGIBLE, reason,
                List.of(), List.of(), List.of(), 0, null);
    }

    /**
     * Returns the text appended to the merge announcement.
     *
     * @return Slack mrkdwn text, or {@code null} when nothing is added
     */
    public String slackText() {
        if (disposition == Disposition.NOT_ELIGIBLE) return null;
        StringBuilder text = new StringBuilder();
        if (disposition == Disposition.DEFERRED) {
            text.append("Not offering to archive this workstream yet: ").append(reason);
            if (!inFlightJobIds.isEmpty()) {
                text.append(" (");
                for (int i = 0; i < inFlightJobIds.size(); i++) {
                    if (i > 0) text.append(", ");
                    text.append('`').append(SlackNotifier.escapeText(inFlightJobIds.get(i))).append('`');
                }
                return text.append("). Archive it once they finish.").toString();
            }
            if (!openPullRequests.isEmpty()) {
                text.append(':');
                for (PullRequest pr : openPullRequests) text.append("\n• ").append(pr.slackLink());
                return text.append("\nArchive it once they are merged or closed.").toString();
            }
            return text.append(". Archive it once none is open.").toString();
        }
        text.append("No job is running or pending on this workstream. Archive it with ")
                .append("`/flowtree archive` (or `workstream_archive`) if it is finished.");
        if (backlogError != null) {
            text.append("\nThe linked backlog tasks could not be listed: ")
                    .append(SlackNotifier.escapeText(backlogError));
        } else if (!linkedBacklog.isEmpty()) {
            text.append("\nOpen backlog tasks still linked to it — close or unlink each:");
            for (TaskHeadline task : linkedBacklog) {
                text.append("\n• ").append(SlackNotifier.escapeText(task.title()))
                        .append(" (`").append(SlackNotifier.escapeText(task.id())).append("`)");
            }
            if (backlogOmitted > 0) text.append("\n• … and ").append(backlogOmitted).append(" more");
        }
        return text.toString();
    }

    /**
     * Returns the JSON form of the offer, as carried in the webhook response.
     * A failed backlog listing is reported as {@link #BACKLOG_ERROR_SUMMARY},
     * never as the tracker's own error text.
     *
     * @return a JSON object
     */
    public ObjectNode toJson() {
        ObjectNode json = MAPPER.createObjectNode();
        json.put("workstreamId", workstreamId);
        json.put("disposition", disposition.name().toLowerCase(Locale.ROOT));
        json.put("reason", reason);
        ArrayNode jobs = json.putArray("inFlightJobIds");
        inFlightJobIds.forEach(jobs::add);
        ArrayNode prs = json.putArray("openPullRequests");
        for (PullRequest pr : openPullRequests) {
            prs.addObject().put("number", pr.number()).put("url", pr.htmlUrl());
        }
        ArrayNode tasks = json.putArray("linkedBacklogTasks");
        for (TaskHeadline task : linkedBacklog) {
            tasks.addObject().put("id", task.id()).put("title", task.title());
        }
        if (backlogOmitted > 0) json.put("linkedBacklogOmitted", backlogOmitted);
        if (backlogError != null) json.put("linkedBacklogError", BACKLOG_ERROR_SUMMARY);
        return json;
    }
}
