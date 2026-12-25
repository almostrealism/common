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
import io.flowtree.controller.RemediationBudgetGuard;
import io.flowtree.github.CiTrigger;
import io.flowtree.github.GitHubProxyHandler;
import io.flowtree.jobs.JobCompletionEvent;
import io.flowtree.jobs.PullRequestDetector.BranchPullRequestState;
import io.flowtree.workstream.Workstream;
import org.almostrealism.io.ConsoleFeatures;

import java.util.function.Function;
import org.almostrealism.io.JsonString;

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
 *   <li>the withheld-review path, {@link #automatedRejection} and
 *       {@link #onReviewWithheld}: a remediation pass whose gates passed — it
 *       says so with {@value #SETTLE_FIELD} — is refused because automated jobs
 *       are off, or skipped because the same pass already ran on the commit,
 *       ended without a change to review, and no review thread opened since.
 *       No review is coming, so the submission is treated as a clean review
 *       and the test run starts, on the primary
 *       repository and on every dependent repository with an open pull request
 *       on the branch, or on the dependent repository alone when the submission
 *       is that companion's own, provided the submission's {@code triggerCommit} is still
 *       the branch head ({@link CiTrigger.Outcome#SUPERSEDED} otherwise). The
 *       response reports the outcome as {@code settledCi}.</li>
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
 * @see Workstream#startSettledCi(GitHubProxyHandler, String, String, String)
 */
final class SettledCiHandler implements ConsoleFeatures {

    /** Outcome name reported when {@link Workstream#startSettledCi} attempted nothing. */
    static final String NOT_ATTEMPTED = "NOT_ATTEMPTED";

    /**
     * The submission field by which a remediation pass declares that its
     * validate run's gates passed, so that the test run may start when no
     * review is dispatched for it. Only a trusted CI submit step sets it.
     */
    private static final String SETTLE_FIELD = "settleWithoutReview";

    /**
     * The submission field by which a remediation pass states that its validate
     * run's gates passed without asking for the test run yet, because a further
     * job of the run must succeed before {@value #SETTLE_FIELD} is sent. It
     * starts nothing; see {@link #declaresGatesPassed}.
     */
    private static final String GATES_PASSED_FIELD = "gatesPassed";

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
     * {@code .ftignore}-marked paths — which ends the review loop. What settled
     * is the repository the job worked in ({@link JobCompletionEvent#getRepoUrl()}):
     * a job on a dependent repository starts that repository's run alone.
     *
     * @param workstreamId the workstream the status event was posted to
     * @param event        the job's status event
     * @return the outcome, or {@code null} when the event does not settle the
     *         loop, the workstream is unknown, or nothing was attempted
     */
    CiTrigger.Outcome onJobCompleted(String workstreamId, JobCompletionEvent event) {
        if (!event.isSettledWithoutReview()) return null;
        Workstream settled = workstreams.apply(workstreamId);
        return settled == null ? null
                : settled.startSettledCi(github, event.getTargetBranch(), event.getRepoUrl(), null);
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

        CiTrigger.Outcome outcome = workstream.startSettledCi(github, branch, null, null);
        log("Settled CI requested for workstream " + workstreamId + " branch "
                + branch + ": " + (outcome == null ? NOT_ATTEMPTED : outcome));
        return outcomeResponse(outcome, workstreamId, branch);
    }

    /**
     * Builds the response to an automated submission refused because automated
     * jobs are off. When the submission is a remediation pass whose gates passed
     * ({@link #settlesWithoutReview}), the review it asked for is never coming,
     * so the branch's test run is started from here and its outcome reported as
     * {@code settledCi}. The workstream is resolved, never registered: with
     * automated jobs off nothing is created. A branch that resolves only as a
     * dependent repository is reported as {@code matchedAsDependentRepo} while
     * the owner's pull request is open, since that pull request's own
     * submission starts the test runs of the pair. Otherwise the branch's own
     * run is started: starting it twice for one commit starts nothing.
     *
     * @param body             the submission body
     * @param pathWorkstreamId the workstream from the request path; may be {@code null}
     * @param registrations    resolves the submission's workstream
     * @return the JSON response body, {@code ok:false} with {@code automated:true}
     */
    String automatedRejection(String body, String pathWorkstreamId,
                              WorkstreamRegistrationHandler registrations) {
        StringBuilder json = new StringBuilder("{\"ok\":false,"
                + "\"error\":\"Automated job submissions are currently disabled\",\"automated\":true");
        if (settlesWithoutReview(body)) {
            String branch = JsonFieldExtractor.extractString(body, "targetBranch");
            WorkstreamRegistrationHandler.Registration resolved = registrations.resolveExisting(body,
                    branch, JsonFieldExtractor.extractString(body, "repoUrl"), pathWorkstreamId);
            if (resolved.failure() != null) {
                log("No workstream for branch " + branch + "; its test run was not started");
            } else if (resolved.matchedAsDependentRepo() && registrations.primaryPullRequestState(
                    resolved.workstream(), branch) == BranchPullRequestState.OPEN) {
                json.append(",\"matchedAsDependentRepo\":true,\"workstreamId\":")
                        .append(new JsonString(resolved.workstream().getWorkstreamId()));
            } else {
                json.append(",\"settledCi\":")
                        .append(new JsonString(startWithoutReview(resolved.workstream(), branch, body)));
            }
        }
        return json.append('}').toString();
    }

    /**
     * Starts the test run when a remediation pass was skipped as
     * {@link RemediationBudgetGuard.Skip#settled() settled}
     * and declared that its gates passed: the same pass already looked at this
     * commit and ended without a change to review, nobody has opened a review
     * thread since, so the loop has settled. A repeat of a pass that is still
     * running, or that failed, starts nothing.
     * This is what moves a pull request on when only its companion branch in a
     * dependent repository changed: the primary head, and with it the dedupe
     * key, stayed the same.
     *
     * @param body       the submission body
     * @param workstream the workstream the pass was for
     * @param skip       the skip the remediation guard decided
     * @return the outcome's name, reported as {@code settledCi}, or {@code null}
     *         when the skip does not settle the loop
     */
    String onReviewWithheld(String body, Workstream workstream,
                            RemediationBudgetGuard.Skip skip) {
        if (!skip.settled() || !settlesWithoutReview(body)) return null;
        return startWithoutReview(workstream, JsonFieldExtractor.extractString(body, "targetBranch"), body);
    }

    /**
     * Whether a submission asks for the test run when no review is dispatched:
     * a remediation pass that sets {@value #SETTLE_FIELD}.
     *
     * @param body the submission body
     * @return {@code true} when the submission settles without a review
     */
    private static boolean settlesWithoutReview(String body) {
        return JsonFieldExtractor.getBoolean(body, "remediationPass", false)
                && JsonFieldExtractor.getBoolean(body, SETTLE_FIELD, false);
    }

    /**
     * Whether a submission is a remediation pass whose gates passed: a review of
     * a clean commit rather than a fix for a finding. A pass that asks for the
     * test run ({@value #SETTLE_FIELD}) says so too.
     *
     * @param body the submission body
     * @return {@code true} when the submission declares that its gates passed
     */
    static boolean declaresGatesPassed(String body) {
        return settlesWithoutReview(body) || (JsonFieldExtractor.getBoolean(body, "remediationPass", false)
                && JsonFieldExtractor.getBoolean(body, GATES_PASSED_FIELD, false));
    }

    /**
     * Starts the settled CI of {@code branch} because no review is coming.
     *
     * <p>What settled is the review of the submission's {@code triggerCommit},
     * so the run starts only while that commit is still the branch head. A
     * delayed submission for an older commit finds a newer head whose own gates
     * and review have not run, and starts nothing
     * ({@link CiTrigger.Outcome#SUPERSEDED}). A submission that names no trigger
     * commit cannot be matched to a head, so nothing is attempted. The commit
     * belongs to the repository the submission names ({@code repoUrl}), which is
     * a dependent repository for a companion's own review.</p>
     *
     * @param workstream the workstream whose settled CI to start
     * @param branch     the branch whose test run to start
     * @param body       the submission body, naming the repository and the trigger commit
     * @return the outcome's name, or {@link #NOT_ATTEMPTED}
     */
    private String startWithoutReview(Workstream workstream, String branch, String body) {
        String triggerCommit = JsonFieldExtractor.extractString(body, "triggerCommit");
        CiTrigger.Outcome outcome = triggerCommit == null || triggerCommit.isEmpty() ? null
                : workstream.startSettledCi(github, branch,
                        JsonFieldExtractor.extractString(body, "repoUrl"), triggerCommit);
        String name = outcome == null ? NOT_ATTEMPTED : outcome.name();
        log("No review is coming for workstream " + workstream.getWorkstreamId() + " branch "
                + branch + "; settled CI: " + name);
        return name;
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
                    + new JsonString("Settled CI for workstream " + workstreamId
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
                "{\"ok\":false,\"error\":" + new JsonString(message) + "}");
    }
}
