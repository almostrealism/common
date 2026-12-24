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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.flowtree.JsonFieldExtractor;
import io.flowtree.git.RepositoryUrl;
import io.flowtree.jobs.JobCompletionEvent;

import java.time.Instant;
import java.util.Collection;

/**
 * A submission the controller accepted to run after the work already in
 * flight on its repository branch: one entry of a branch's queue.
 *
 * <p>An entry is not a job. It holds the submission body that will become a
 * job when the branch is free, and it has its own {@link #queueId()}, distinct
 * from the id of the job it becomes ({@link #startedJobId()}). Because it is
 * not a job, it has no {@code job_timing} row: it is never counted as pending
 * or lost while it waits, and the lost-job escalation never sees it.</p>
 *
 * <p>Entries on one branch are ordered by {@link #seq()}, the order in which
 * the controller accepted them, except that the controller's continuation of a
 * job that ended blocked is placed ahead of every entry waiting on its branch,
 * since it takes the blocked job's turn. The entry at the head of a branch's queue
 * waits on {@link #aheadJobId()}, the most recent job it has seen in flight on
 * the branch; the outcome of that job decides whether the entry starts or is
 * {@link State#HELD held}.</p>
 *
 * @param queueId          the entry's identifier
 * @param seq              the entry's place in its branch's order: the acceptance order, increasing across
 *                         all branches, or one below the branch's first waiting entry for a continuation
 * @param workstreamId     the workstream the submission resolved to
 * @param repoUrl          the repository the job checks out, as submitted or as its workstream names it;
 *                         {@code null} for a workstream with no repository
 * @param branch           the branch the job will check out and push
 * @param description      the job's description, or {@code null}
 * @param submittedBy      the submitter identity, or {@code null}
 * @param body             the submission body that becomes the job
 * @param state            where the entry is in its life
 * @param askedToQueue     whether the submission asked to queue; {@code false} for a submission the
 *                         controller ordered behind an existing queue on its own
 * @param runIfAheadFails  whether the submission chose to start even when the job ahead did not succeed
 * @param triggerReason    the trigger reason the job this entry becomes is recorded with, or {@code null}
 *                         for an ordinary submission, which keeps the default
 * @param aheadJobId       the job the entry waits on, or {@code null} when it waits only on earlier entries
 * @param heldReason       why the entry is held, or why it ended; {@code null} otherwise
 * @param startedJobId     the job the entry became, once started
 * @param queuedAt         when the controller accepted the entry
 * @param changedAt        when the entry last changed state
 * @param changedBy        who made the last state change: the controller, or the person or orchestrator
 *                         who withdrew or released it
 */
public record QueuedJob(String queueId, long seq, String workstreamId, String repoUrl, String branch,
                        String description, String submittedBy, String body, State state,
                        boolean askedToQueue, boolean runIfAheadFails, String triggerReason, String aheadJobId,
                        String heldReason, String startedJobId, Instant queuedAt,
                        Instant changedAt, String changedBy) {

    /** The identity recorded for a state change the controller made itself. */
    public static final String CONTROLLER = "controller";

    /** Where an entry is in its life. */
    public enum State {
        /** Waiting its turn behind earlier entries or work in flight on the branch. */
        QUEUED,
        /**
         * Stopped before starting, with a {@link #heldReason() reason} that was reported to the
         * workstream: the job ahead failed, was blocked or lost, or the entry could not be started.
         * Everything queued behind a held entry waits with it. Only the owner or an orchestrator
         * releases or withdraws it.
         */
        HELD,
        /** Being submitted as a job; an entry found in this state after a restart is held, never re-run. */
        STARTING,
        /** Submitted as {@link #startedJobId()}, which holds the branch until it ends. */
        STARTED,
        /** Finished: its job ended, or the submission was skipped by a submit guard when released. */
        DONE,
        /** Withdrawn before it started; it never runs. */
        WITHDRAWN;

        /**
         * Returns whether an entry in this state still waits to start.
         *
         * @return {@code true} for {@link #QUEUED}, {@link #HELD} and {@link #STARTING}
         */
        public boolean isWaiting() {
            return this == QUEUED || this == HELD || this == STARTING;
        }
    }

    /**
     * Returns whether this entry is queued on a repository branch: the same branch
     * name in the same repository, however the repository URL is spelled. A
     * workstream with no repository matches only another with none.
     *
     * @param otherRepoUrl the repository
     * @param otherBranch  the branch
     * @return {@code true} when both name the same repository branch
     */
    public boolean isOnBranch(String otherRepoUrl, String otherBranch) {
        if (!branch.equals(otherBranch)) return false;
        if (repoUrl == null || otherRepoUrl == null) return repoUrl == null && otherRepoUrl == null;
        return new RepositoryUrl(repoUrl).isSameRepository(new RepositoryUrl(otherRepoUrl));
    }

    /**
     * Returns this entry in another state, recording who changed it, when and why.
     *
     * @param newState the new state
     * @param reason   the reason recorded for it, or {@code null}
     * @param by       who made the change
     * @param at       when
     * @return the changed entry
     */
    public QueuedJob withState(State newState, String reason, String by, Instant at) {
        return new QueuedJob(queueId, seq, workstreamId, repoUrl, branch, description, submittedBy, body,
                newState, askedToQueue, runIfAheadFails, triggerReason, aheadJobId, reason, startedJobId, queuedAt, at, by);
    }

    /**
     * Returns this entry waiting on another job.
     *
     * @param jobId the job it now waits on
     * @return the changed entry
     */
    public QueuedJob withAhead(String jobId) {
        return new QueuedJob(queueId, seq, workstreamId, repoUrl, branch, description, submittedBy, body,
                state, askedToQueue, runIfAheadFails, triggerReason, jobId, heldReason, startedJobId, queuedAt,
                changedAt, changedBy);
    }

    /**
     * Returns this entry started as a job.
     *
     * @param jobId the job it became
     * @param at    when
     * @return the changed entry, in {@link State#STARTED}
     */
    public QueuedJob startedAs(String jobId, Instant at) {
        return new QueuedJob(queueId, seq, workstreamId, repoUrl, branch, description, submittedBy, body,
                State.STARTED, askedToQueue, runIfAheadFails, triggerReason, aheadJobId, null, jobId, queuedAt, at, CONTROLLER);
    }

    /**
     * Describes how the job this entry waits on ended, when that was not a success.
     *
     * @param ahead the recorded event of {@link #aheadJobId()}, or {@code null} when the controller has none
     * @return why the entry should not start, or {@code null} when the job ahead succeeded
     */
    public String aheadFailure(JobCompletionEvent ahead) {
        if (ahead == null) return "The controller has no record of how job " + aheadJobId + " ahead of it ended";
        if (ahead.getStatus() == JobCompletionEvent.Status.SUCCESS) return null;
        return "Job " + aheadJobId + " ahead of it on " + branch + " ended " + ahead.getStatus();
    }

    /**
     * Returns the submission this entry becomes when its turn comes: the body as
     * submitted, pinned to its workstream, without the given fields.
     *
     * @param removed the request fields that do not apply to the replay
     * @return the JSON body to submit
     * @throws IllegalStateException if the stored body is not a JSON object
     */
    public String submission(Collection<String> removed) {
        try {
            ObjectNode json = JsonFieldExtractor.MAPPER.readValue(body, ObjectNode.class);
            json.remove(removed);
            json.put("workstreamId", workstreamId);
            return json.toString();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Queue entry " + queueId + " holds a body that is not a JSON object: "
                    + e.getOriginalMessage(), e);
        }
    }

    /**
     * Renders the entry for the status endpoints, with its place in its branch's queue.
     *
     * @param position the 1-based position among the branch's waiting entries, or {@code 0} when it no
     *                 longer waits
     * @param behind   the queue id of the entry directly ahead of it, or {@code null} when it is first
     * @return a new JSON object, owned by the caller
     */
    public ObjectNode toJson(int position, String behind) {
        ObjectNode json = JsonFieldExtractor.MAPPER.createObjectNode();
        json.put("queueId", queueId);
        json.put("state", state.name());
        json.put("queued", state.isWaiting());
        json.put("position", position);
        json.put("behindJobId", position == 1 ? aheadJobId : null);
        json.put("behindQueueId", behind);
        json.put("workstreamId", workstreamId);
        json.put("repoUrl", repoUrl);
        json.put("branch", branch);
        json.put("description", description);
        json.put("submittedBy", submittedBy);
        json.put("askedToQueue", askedToQueue);
        json.put("onAheadFailure", runIfAheadFails ? "run" : "hold");
        json.put("triggerReason", triggerReason);
        json.put("reason", heldReason);
        json.put("startedJobId", startedJobId);
        json.put("queuedAt", queuedAt == null ? null : queuedAt.toString());
        json.put("changedAt", changedAt == null ? null : changedAt.toString());
        json.put("changedBy", changedBy);
        return json;
    }
}
