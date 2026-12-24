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

import fi.iki.elonen.NanoHTTPD.Response;
import io.flowtree.JsonFieldExtractor;
import io.flowtree.jobs.PullRequestDetector.BranchPullRequestState;
import io.flowtree.slack.NotifierRegistry;
import io.flowtree.submission.SkippedSubmission;
import io.flowtree.workstream.Workstream;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Decides how a job submission for a branch reaches the one workstream that
 * owns it, when more than one workstream's jobs commit to that branch.
 *
 * <p>A job checks out every repository of its workstream on the same branch,
 * so a workstream whose primary repository is downstream and which lists a
 * repository among its {@code dependentRepos} commits to that repository's
 * branch as surely as a workstream tracking it does. Such a branch is a
 * <em>companion</em> branch, and its pull request a companion pull request.
 * This class decides who owns a submission for such a branch:</p>
 * <ol>
 *   <li><b>Ambiguous owner.</b> A submission that does not name its workstream
 *       (by the body's {@code workstreamId} or the submit URL's path) and whose
 *       resolved workstream shares the branch with another live workstream is
 *       refused with a {@code 400} naming them: nothing can say which of them
 *       owns it, so nothing is dispatched.</li>
 *   <li><b>Companion covered by its owner.</b> A submission matched only as a
 *       dependent-repository branch ({@link
 *       WorkstreamRegistrationHandler.Registration#matchedAsDependentRepo()})
 *       that declares its quality gates passed
 *       ({@link SettledCiHandler#declaresGatesPassed}), while the owner's primary repository may have an open pull request on
 *       the branch, is skipped: that pull request's review loop covers both,
 *       and the response says so ({@code matchedAsDependentRepo}). When the
 *       owner's pull request cannot be looked up the submission is skipped
 *       too, so an outage never starts a second agent, and the response says
 *       that it was not known ({@code primaryPullRequestUnknown}).</li>
 *   <li><b>Companion work.</b> Any other companion submission — a check that
 *       failed on the companion pull request, a test failure, a merge
 *       conflict, a plan implementation, or a review the owner's loop does not
 *       cover — is dispatched <em>on the owning workstream</em>.</li>
 * </ol>
 *
 * <p>A submission for a dependent repository that names the owning workstream
 * itself resolves as the same match, so the replay of a queued companion
 * submission and the re-run of a blocked one, which the controller pins to the
 * owner, are decided as the original was. A job's checkouts are not decided
 * here: every submission works in the repository it names, with the
 * workstream's others beside it ({@link Workstream#configureCheckouts}).</p>
 *
 * <p>Whether the submission may start beside the work already in flight on the
 * branch is not decided here: the {@link Decision} says whether the branch is
 * shared, and {@link BranchQueue#admit} — the one place a submission is
 * admitted to its branch — counts the work in flight there and holds a shared
 * branch to one job at a time, honouring {@code queueOnBranch},
 * {@code concurrentOnBranch}, queue releases and blocked-job continuations as it
 * does on any branch.</p>
 *
 * <p>Ordinary submissions for a branch nothing else commits to are unaffected.</p>
 */
final class CompanionDispatch {

    /** The workspace notifier registry: which workstreams commit to a branch. */
    private final NotifierRegistry notifiers;
    /** The registration handler, which answers whether an owner has an open pull request. */
    private final WorkstreamRegistrationHandler registrations;
    /** Builds the {@code 400} response for a refused submission. */
    private final Function<String, Response> errorResponse;
    /** Emits a log line via the parent endpoint's logger. */
    private final Consumer<String> log;

    /**
     * Creates the dispatcher.
     *
     * @param notifiers     the workspace notifier registry
     * @param registrations the registration handler
     * @param errorResponse builds the {@code 400} response for a refusal
     * @param log           log line consumer
     */
    CompanionDispatch(NotifierRegistry notifiers, WorkstreamRegistrationHandler registrations,
                      Function<String, Response> errorResponse, Consumer<String> log) {
        this.notifiers = notifiers;
        this.registrations = registrations;
        this.errorResponse = errorResponse;
        this.log = log;
    }

    /**
     * Decides a submission that resolved to {@code resolution}.
     *
     * @param body             the raw submission body JSON
     * @param resolution       the successful resolution of the submission's workstream
     * @param targetBranch     the branch the submission names, or {@code null} for the
     *                         workstream's default branch
     * @param repoUrl          the repository the submission names, or {@code null}
     * @param pathWorkstreamId the workstream the submit URL's path names, or {@code null}
     * @return the decision; never {@code null}
     */
    Decision decide(String body, WorkstreamRegistrationHandler.Registration resolution,
                    String targetBranch, String repoUrl, String pathWorkstreamId) {
        Workstream workstream = resolution.workstream();
        boolean matched = resolution.matchedAsDependentRepo();
        String branch = targetBranch != null && !targetBranch.isEmpty()
                ? targetBranch : workstream.getDefaultBranch();
        List<String> peers = notifiers.findPeersOnBranch(workstream, branch, repoUrl).stream()
                .map(Workstream::getWorkstreamId).toList();
        boolean shared = matched || !peers.isEmpty();

        String id = workstream.getWorkstreamId();
        boolean named = id.equals(JsonFieldExtractor.extractString(body, "workstreamId")) || id.equals(pathWorkstreamId);
        if (!peers.isEmpty() && !named) {
            String message = "Branch " + branch + " is committed to by workstream " + id + " and by "
                    + String.join(", ", peers) + ", so its owner cannot be determined. No job was dispatched;"
                    + " archive the duplicate workstream(s) so that one owner remains.";
            log.accept("Refusing submission: " + message);
            return new Decision(errorResponse.apply(message), null, shared);
        }

        BranchPullRequestState primaryPr = matched && SettledCiHandler.declaresGatesPassed(body)
                ? registrations.primaryPullRequestState(workstream, branch) : null;
        if (primaryPr == BranchPullRequestState.OPEN) {
            return covered(workstream, "Branch " + branch + " of " + repoUrl
                    + " is covered as a dependent repo of workstream " + id, false);
        }
        if (primaryPr == BranchPullRequestState.UNKNOWN) {
            return covered(workstream, "Whether workstream " + id + " has an open pull request on branch "
                    + branch + " of its primary repository could not be determined, so no second agent is"
                    + " dispatched for " + repoUrl + "; submit again once GitHub can be reached", true);
        }

        if (matched) {
            log.accept("Dispatching the companion submission for branch " + branch + " of " + repoUrl
                    + " on its owning workstream " + id);
        }
        return new Decision(null, matched ? workstream : null, shared);
    }

    /**
     * Skips a companion review the owner's own pull request covers, or may
     * cover: the response names the owner, and says so when the owner's pull
     * request could not be looked up ({@code primaryPullRequestUnknown}), so a
     * lookup failure is never reported as an open pull request.
     *
     * @param owner   the owning workstream
     * @param reason  why nothing was dispatched
     * @param unknown whether the owner's pull request could not be looked up
     * @return the decision
     */
    private Decision covered(Workstream owner, String reason, boolean unknown) {
        log.accept("Skipping job submission — " + reason);
        SkippedSubmission skip = Decision.ownedBy(new SkippedSubmission(reason), owner);
        return new Decision((unknown ? skip.with("primaryPullRequestUnknown", true) : skip).toResponse(),
                null, true);
    }

    /**
     * The outcome of {@link #decide}: a response that ends the submission, or
     * leave to dispatch it — on the owning workstream when it is a companion
     * submission — together with whether the branch is shared, which {@link BranchQueue#admit}
     * holds to one job at a time.
     */
    static final class Decision {

        /** The response ending the submission, or {@code null} to dispatch it. */
        private final Response response;
        /** The owning workstream companion work is dispatched on; {@code null} for any other job. */
        private final Workstream owner;
        /** Whether the branch is held to one job at a time; see {@link #shared()}. */
        private final boolean shared;

        /**
         * Creates a decision.
         *
         * @param response the response ending the submission, or {@code null}
         * @param owner    the owning workstream of companion work, or {@code null}
         * @param shared   whether the branch is held to one job at a time
         */
        private Decision(Response response, Workstream owner, boolean shared) {
            this.response = response;
            this.owner = owner;
            this.shared = shared;
        }

        /** Returns the response ending the submission, or {@code null} to dispatch it. */
        Response response() { return response; }

        /** Returns whether the job is companion work dispatched on the owning workstream. */
        boolean companion() { return owner != null; }

        /**
         * Returns whether another workstream commits to the branch, or the
         * submission reached its workstream only as a companion branch, so that
         * the branch is held to one job at a time.
         */
        boolean shared() { return shared; }

        /**
         * Returns the skip for a submission on this shared branch while
         * {@code inFlight} runs or waits on it, naming the owner of a companion
         * branch.
         *
         * @param branch   the branch
         * @param inFlight the jobs in flight on the branch
         * @return the skip
         */
        SkippedSubmission occupied(String branch, List<String> inFlight) {
            SkippedSubmission skip = new SkippedSubmission("Work is in flight on branch " + branch + " (jobs "
                    + String.join(", ", inFlight) + "); a second agent is not dispatched beside it")
                    .with("inFlight", true).with("inFlightJobIds", inFlight);
            return owner == null ? skip : ownedBy(skip, owner);
        }

        /** Returns {@code skip} naming {@code owner} as the companion branch's owning workstream. */
        private static SkippedSubmission ownedBy(SkippedSubmission skip, Workstream owner) {
            return skip.with("matchedAsDependentRepo", true).with("workstreamId", owner.getWorkstreamId());
        }
    }
}
