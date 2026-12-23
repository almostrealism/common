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
import io.flowtree.git.RepositoryUrl;
import io.flowtree.jobs.CodingAgentJob;
import io.flowtree.slack.NotifierRegistry;
import io.flowtree.workstream.Workstream;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Decides how a job submission for a branch reaches the one workstream that
 * owns it, when more than one workstream's jobs commit to that branch.
 *
 * <p>A job checks out every repository of its workstream on the same branch,
 * so a workstream whose primary repository is downstream and which lists a
 * repository among its {@code dependentRepos} commits to that repository's
 * branch as surely as a workstream tracking it does. Such a branch is a
 * <em>companion</em> branch, and its pull request a companion pull request.
 * Two workstreams committing to one branch means two agents on it, so this
 * class holds every submission for such a branch to one owner and to the
 * one-job-in-flight rule there:</p>
 * <ol>
 *   <li><b>Ambiguous owner.</b> A submission resolved by branch (not by an
 *       explicit {@code workstreamId}) whose workstream shares the branch with
 *       another live workstream is refused with a {@code 400} naming them:
 *       nothing can say which of them owns it, so nothing is dispatched.</li>
 *   <li><b>Companion covered by its owner.</b> A submission matched only as a
 *       dependent-repository branch ({@link
 *       WorkstreamRegistrationHandler.Registration#matchedAsDependentRepo()})
 *       that declares its quality gates passed ({@code settleWithoutReview}),
 *       while the owner's primary repository may have an open pull request on
 *       the branch, is skipped: that pull request's review loop covers both,
 *       and the response says so ({@code matchedAsDependentRepo}).</li>
 *   <li><b>Work in flight.</b> When the owner of a companion branch, or any
 *       other live workstream committing to the branch, has a job running or
 *       pending, the submission is skipped with {@code inFlight: true} and the
 *       job ids.</li>
 *   <li><b>Companion work.</b> Any other companion submission — a check that
 *       failed on the companion pull request, a test failure, a merge
 *       conflict, a plan implementation, or a review the owner's loop does not
 *       cover — is dispatched <em>on the owning workstream</em>, with the
 *       submitting repository as the job's primary checkout (so the agent works
 *       in that repository, where the findings are) and the owner's primary
 *       repository among its dependent checkouts.</li>
 * </ol>
 *
 * <p>Ordinary submissions for a branch nothing else commits to are unaffected.
 * There is no request field that waives any of these rules.</p>
 */
final class CompanionDispatch {

    /** The workspace notifier registry: workstreams and their in-flight jobs. */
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
     * @param body         the raw submission body JSON
     * @param resolution   the successful resolution of the submission's workstream
     * @param targetBranch the branch the submission names, or {@code null} for the
     *                     workstream's default branch
     * @param repoUrl      the repository the submission names, or {@code null}
     * @return the decision; never {@code null}
     */
    Decision decide(String body, WorkstreamRegistrationHandler.Registration resolution,
                    String targetBranch, String repoUrl) {
        Workstream workstream = resolution.workstream();
        boolean companion = resolution.matchedAsDependentRepo();
        String branch = targetBranch != null && !targetBranch.isEmpty()
                ? targetBranch : workstream.getDefaultBranch();
        List<Workstream> peers = peers(workstream, branch, repoUrl);

        // Known gap, tracked as "CompanionDispatch.decide ignores the workstream named by the submit URL
        // path": only the body's workstreamId counts as an explicit owner here.
        String explicitId = JsonFieldExtractor.extractString(body, "workstreamId");
        if (!peers.isEmpty() && !workstream.getWorkstreamId().equals(explicitId)) {
            String message = "Branch " + branch + " is committed to by workstream "
                    + workstream.getWorkstreamId() + " and by "
                    + peers.stream().map(Workstream::getWorkstreamId).collect(Collectors.joining(", "))
                    + ", so its owner cannot be determined. No job was dispatched; archive the"
                    + " duplicate workstream(s) so that one owner remains.";
            log.accept("Refusing submission: " + message);
            return new Decision(errorResponse.apply(message), null, null);
        }

        if (companion && JsonFieldExtractor.getBoolean(body, "settleWithoutReview", false)
                && registrations.primaryPullRequestMayBeOpen(workstream, branch)) {
            return skip(workstream, "Branch " + branch + " of " + repoUrl
                    + " is covered as a dependent repo of workstream " + workstream.getWorkstreamId(), "");
        }

        List<String> inFlight = new ArrayList<>(companion
                ? notifiers.getInFlightJobIds(workstream.getWorkstreamId()) : List.of());
        peers.forEach(peer -> inFlight.addAll(notifiers.getInFlightJobIds(peer.getWorkstreamId())));
        if (!inFlight.isEmpty()) {
            return skip(companion ? workstream : null, "Work is in flight on branch " + branch
                    + " (jobs " + String.join(", ", inFlight) + "); a second agent is not dispatched"
                    + " beside it", ",\"inFlight\":true,\"inFlightJobIds\":"
                    + JsonFieldExtractor.toJsonArray(inFlight));
        }
        if (companion) {
            log.accept("Dispatching the companion submission for branch " + branch + " of " + repoUrl
                    + " on its owning workstream " + workstream.getWorkstreamId());
            return new Decision(null, workstream, repoUrl);
        }
        return new Decision(null, null, null);
    }

    /**
     * Returns every live workstream other than {@code workstream} whose jobs
     * commit to {@code branch} of a repository a job on {@code workstream}
     * commits to: the submission's repository when it names one (the controller
     * makes it the job's primary checkout), the workstream's own, and each of
     * its dependent repositories.
     *
     * @param workstream the workstream the submission resolved to
     * @param branch     the branch the job targets
     * @param repoUrl    the repository the submission names, or {@code null}
     * @return the other workstreams, each listed once
     */
    private List<Workstream> peers(Workstream workstream, String branch, String repoUrl) {
        List<String> repositories = new ArrayList<>();
        if (repoUrl != null && !repoUrl.isEmpty()) repositories.add(repoUrl);
        if (workstream.getRepoUrl() != null) repositories.add(workstream.getRepoUrl());
        if (workstream.getDependentRepos() != null) repositories.addAll(workstream.getDependentRepos());
        Map<String, Workstream> peers = new LinkedHashMap<>();
        for (String repo : repositories) {
            for (Workstream candidate : notifiers.findAllCommittingToBranch(branch, repo)) {
                if (candidate.isArchived()
                        || candidate.getWorkstreamId().equals(workstream.getWorkstreamId())) continue;
                peers.put(candidate.getWorkstreamId(), candidate);
            }
        }
        return new ArrayList<>(peers.values());
    }

    /**
     * Builds a skip decision: an {@code ok} response with {@code skipped: true}
     * and the reason, naming the owner when the branch is a companion branch.
     *
     * @param owner  the owning workstream of a companion branch, or {@code null}
     * @param reason why nothing was dispatched
     * @param extra  further JSON members, each led by a comma, or {@code ""}
     * @return the decision
     */
    private Decision skip(Workstream owner, String reason, String extra) {
        log.accept("Skipping job submission — " + reason);
        String ownerJson = owner == null ? "" : ",\"matchedAsDependentRepo\":true,\"workstreamId\":"
                + FlowTreeApiEndpoint.escapeJsonValue(owner.getWorkstreamId());
        return new Decision(NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "application/json",
                "{\"ok\":true,\"skipped\":true" + ownerJson + ",\"reason\":"
                + FlowTreeApiEndpoint.escapeJsonValue(reason) + extra + "}"), null, null);
    }

    /**
     * The outcome of {@link #decide}: a response that ends the submission, or
     * leave to dispatch it — on the owning workstream with the submitting
     * repository as the primary checkout when it is a companion submission.
     */
    static final class Decision {

        /** The response ending the submission, or {@code null} to dispatch it. */
        private final Response response;
        /** The owning workstream companion work is dispatched on; {@code null} for any other job. */
        private final Workstream owner;
        /** The companion repository, the job's primary checkout; {@code null} unless {@link #owner} is set. */
        private final String companionRepo;

        /**
         * Creates a decision.
         *
         * @param response      the response ending the submission, or {@code null}
         * @param owner         the owning workstream of companion work, or {@code null}
         * @param companionRepo the companion repository, or {@code null}
         */
        private Decision(Response response, Workstream owner, String companionRepo) {
            this.response = response;
            this.owner = owner;
            this.companionRepo = companionRepo;
        }

        /** Returns the response ending the submission, or {@code null} to dispatch it. */
        Response response() { return response; }

        /** Returns whether the job is companion work dispatched on the owning workstream. */
        boolean companion() { return owner != null; }

        /**
         * Points a companion job's checkouts at the companion repository: it
         * becomes the primary checkout, where the agent works and where the
         * submission's findings are, and the owner's own repositories other
         * than it become the dependent checkouts. Does nothing for any other job.
         *
         * @param factory the job factory, already configured from the owning workstream
         */
        void applyTo(CodingAgentJob.Factory factory) {
            if (owner == null) return;
            RepositoryUrl primary = new RepositoryUrl(companionRepo);
            List<String> dependents = new ArrayList<>();
            if (owner.getRepoUrl() != null) dependents.add(owner.getRepoUrl());
            if (owner.getDependentRepos() != null) dependents.addAll(owner.getDependentRepos());
            dependents.removeIf(repo -> new RepositoryUrl(repo).isSameRepository(primary));
            factory.setRepoUrl(companionRepo);
            factory.setDependentRepos(dependents);
        }

        /**
         * Appends to a submission response the members that say the job is
         * companion work on the owning workstream. Appends nothing otherwise.
         *
         * @param json the response being built
         */
        void appendJson(StringBuilder json) {
            if (owner != null) json.append(",\"matchedAsDependentRepo\":true,\"companionDispatch\":true");
        }
    }
}
