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
import io.flowtree.github.CiTrigger;
import io.flowtree.github.GitHubProxyHandler;
import io.flowtree.jobs.JobCompletionEvent;
import io.flowtree.workstream.Workstream;
import org.almostrealism.io.ConsoleFeatures;

import java.util.function.Function;

/**
 * Starts a workstream's settled CI — the merge-gating test run named by its
 * {@link Workstream#getSettledCiTrigger() settled-CI trigger} — for
 * {@link FlowTreeApiEndpoint}.
 *
 * <p>The settled CI is started on two paths, both owned here:</p>
 * <ul>
 *   <li>the job-completion path, {@link #onJobCompleted(String, JobCompletionEvent)}:
 *       a job that ends without a reviewable change
 *       ({@link JobCompletionEvent#isSettledWithoutReview()}) ends the review
 *       loop, so the branch's test run starts;</li>
 *   <li>the on-demand route {@code POST /api/workstreams/{id}/settled-ci} with
 *       body {@code {"branch":"<target>"}}, {@link #handleStart(IHTTPSession, String)}:
 *       a CI pipeline that deliberately does not submit a review job — for
 *       example because the pull request is held until another pull request
 *       merges — still has the branch's test run started, with no job to end.</li>
 * </ul>
 *
 * <p>The on-demand route reports the {@link CiTrigger.Outcome} explicitly so a
 * caller never mistakes a failed start for a started run:</p>
 * <table>
 *   <caption>Response per outcome</caption>
 *   <tr><th>Outcome</th><th>Status</th><th>Body</th></tr>
 *   <tr><td>{@link CiTrigger.Outcome#STARTED}</td><td>200</td>
 *       <td>{@code {"ok":true,"started":true,"outcome":"STARTED"}}</td></tr>
 *   <tr><td>{@link CiTrigger.Outcome#ALREADY_STARTED}</td><td>200</td>
 *       <td>{@code {"ok":true,"started":true,"outcome":"ALREADY_STARTED"}} — the
 *       head commit already has its run</td></tr>
 *   <tr><td>nothing attempted</td><td>200</td>
 *       <td>{@code {"ok":true,"started":false,"outcome":"NOT_ATTEMPTED"}} — no
 *       trigger, the base branch, or no token for the organisation</td></tr>
 *   <tr><td>{@link CiTrigger.Outcome#FAILED}</td><td>500</td>
 *       <td>{@code {"ok":false,"started":false,"outcome":"FAILED","error":"..."}}</td></tr>
 * </table>
 * <p>An unknown workstream is a 404, and a missing or non-string {@code branch}
 * a 400.</p>
 *
 * @author Michael Murray
 * @see Workstream#startSettledCi(GitHubProxyHandler, String)
 */
final class SettledCiHandler implements ConsoleFeatures {

    /** Outcome name reported when {@link Workstream#startSettledCi} attempted nothing. */
    static final String NOT_ATTEMPTED = "NOT_ATTEMPTED";

    /** Resolves a workstream identifier to its workstream, or {@code null} when unknown. */
    private final Function<String, Workstream> workstreams;
    /** The GitHub operations the settled-CI trigger runs through. */
    private final GitHubProxyHandler github;
    /** Reads the POST body from a NanoHTTPD session. */
    private final RequestBodyReader bodyReader;

    /**
     * Creates a handler.
     *
     * @param workstreams   resolves a workstream identifier, {@code null} when unknown
     * @param github        the GitHub operations, holding the per-organisation tokens
     * @param bodyReader    reads the POST body of a request
     */
    SettledCiHandler(Function<String, Workstream> workstreams, GitHubProxyHandler github,
                     RequestBodyReader bodyReader) {
        this.workstreams = workstreams;
        this.github = github;
        this.bodyReader = bodyReader;
    }

    /**
     * Starts the settled CI of the event's target branch when the job ended
     * without a reviewable change — nothing committed, or only
     * {@code .ftignore}-marked paths — which ends the review loop.
     *
     * @param workstreamId the workstream the status event was posted to
     * @param event        the job's status event
     * @return the outcome, or {@code null} when the event does not settle the
     *         loop, the workstream is unknown, or nothing was attempted
     */
    CiTrigger.Outcome onJobCompleted(String workstreamId, JobCompletionEvent event) {
        if (!event.isSettledWithoutReview()) return null;
        Workstream settled = workstreams.apply(workstreamId);
        return settled == null ? null : settled.startSettledCi(github, event.getTargetBranch());
    }

    /**
     * Handles {@code POST /api/workstreams/{id}/settled-ci}: starts the settled
     * CI for the posted {@code branch} without a job having ended. See the
     * class javadoc for the response per outcome.
     *
     * @param session      the HTTP session
     * @param workstreamId the workstream identifier from the URL path
     * @return the JSON response
     */
    Response handleStart(IHTTPSession session, String workstreamId) {
        Workstream workstream = workstreams.apply(workstreamId);
        if (workstream == null) {
            return error(Response.Status.NOT_FOUND, "Unknown workstream: " + workstreamId);
        }
        String body = bodyReader.read(session);
        if (body == null) return error(Response.Status.BAD_REQUEST, "Failed to read request body");
        String branch;
        try {
            branch = JsonFieldExtractor.extractStrictString(body, "branch");
        } catch (IllegalArgumentException e) {
            return error(Response.Status.BAD_REQUEST, e.getMessage());
        }
        if (branch == null || branch.isEmpty()) {
            return error(Response.Status.BAD_REQUEST, "Missing required field: branch");
        }

        CiTrigger.Outcome outcome = workstream.startSettledCi(github, branch);
        log("Settled CI requested for workstream " + workstreamId + " branch "
                + branch + ": " + (outcome == null ? NOT_ATTEMPTED : outcome));
        return outcomeResponse(outcome, workstreamId, branch);
    }

    /**
     * Builds the response reporting a settled-CI start, mapping each outcome as
     * the class javadoc describes.
     *
     * @param outcome      the outcome, or {@code null} when nothing was attempted
     * @param workstreamId the workstream the run was requested for
     * @param branch       the branch the run was requested for
     * @return the JSON response
     */
    private Response outcomeResponse(CiTrigger.Outcome outcome, String workstreamId, String branch) {
        if (outcome == CiTrigger.Outcome.FAILED) {
            return NanoHTTPD.newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json",
                    "{\"ok\":false,\"started\":false,\"outcome\":\"FAILED\",\"error\":"
                    + FlowTreeApiEndpoint.escapeJsonValue("Settled CI for workstream " + workstreamId
                        + " branch " + branch + " could not be started: the branch head could not be"
                        + " read or GitHub refused the request")
                    + "}");
        }
        boolean started = outcome != null;
        String name = started ? outcome.name() : NOT_ATTEMPTED;
        return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "application/json",
                "{\"ok\":true,\"started\":" + started + ",\"outcome\":\"" + name + "\"}");
    }

    /**
     * Builds an {@code ok:false} JSON response carrying the given status and message.
     *
     * @param status  the HTTP status
     * @param message the error message
     * @return the JSON response
     */
    private static Response error(Response.Status status, String message) {
        return NanoHTTPD.newFixedLengthResponse(status, "application/json",
                "{\"ok\":false,\"error\":" + FlowTreeApiEndpoint.escapeJsonValue(message) + "}");
    }
}
