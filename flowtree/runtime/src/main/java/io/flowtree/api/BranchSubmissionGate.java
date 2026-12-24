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

import io.flowtree.JsonFieldExtractor;
import io.flowtree.controller.JobStateUnavailableException;
import io.flowtree.git.RepositoryUrl;
import io.flowtree.slack.NotifierRegistry;
import io.flowtree.workstream.Workstream;
import org.almostrealism.io.ConsoleFeatures;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Admits at most one job in flight per repository branch, atomically, on the
 * controller's submission path.
 *
 * <p>Two jobs on one branch race to push it, so a coding-agent submission is
 * refused while any job that commits to the same branch is active or pending.
 * "The same branch" is the same branch of the same repository, whichever
 * workstream holds it: the target workstream itself, another workstream whose
 * own branch it is, or a workstream that checks the repository out as a
 * dependent repository on that branch. A job that has gone quiet
 * ({@code UNRESPONSIVE}) or was never picked up ({@code LOST}) still counts:
 * either can still take the branch.</p>
 *
 * <p>Atomicity comes from a reservation. A submission {@link #claim() claims}
 * the gate for the whole of its handling and {@link Claim#reserve reserves}
 * its branch under the gate's lock: the in-flight check and the reservation
 * are one step, and a reservation blocks every later claim on the branch
 * until the submission's handling ends — by which time an accepted job's
 * {@code SUBMITTED} row exists and blocks in its place. Every source that
 * submits through {@code POST /api/submit} or its in-process form reaches this
 * gate: a tool or CI, a schedule, a person's {@code /flowtree} command, and
 * the controller's own re-runs. Two paths queue a job without it: a person's
 * message in a workstream channel ({@code SlackListener}) and a
 * completion-listener wake-up ({@code CompletionListenerFanout}). Their jobs
 * are still recorded in flight, so the gate refuses submissions behind them,
 * but neither path is refused itself: either can start a second job beside one
 * already in flight. Routing both through this gate, with a refusal reported
 * to the person or deferred for a wake-up, is tracked as separate work.</p>
 *
 * <p>The one way past it is the submission's own {@code concurrentOnBranch}
 * choice, the explicit decision to run beside the job in flight. When the job
 * record cannot be read the submission is refused: whether a job is in flight
 * is then unknown, and unknown is not "none".</p>
 *
 * <p>A follow-up a running job submits for its own branch is refused like any
 * other while that job is still in flight. In particular, a
 * {@code deduplicationMode=spawn} job posts its deduplication follow-up before
 * it finishes, so that follow-up is refused; deferring the submission to the
 * parent's terminal event is tracked as separate work.</p>
 *
 * @see FlowTreeApiEndpoint
 */
public final class BranchSubmissionGate implements ConsoleFeatures {

    /**
     * The registered workstreams, any of which may commit to a submission's
     * branch, and the jobs in flight on each.
     */
    private final NotifierRegistry notifiers;

    /** The reservations of submissions still being handled; guarded by {@code this}. */
    private final List<Claim> reserved = new ArrayList<>();

    /**
     * Creates a gate over the registered workstreams and their jobs.
     *
     * @param notifiers the registry of every workstream and its jobs in flight
     */
    public BranchSubmissionGate(NotifierRegistry notifiers) {
        this.notifiers = notifiers;
    }

    /**
     * Opens a claim for one submission's handling. Close it when the handling
     * ends, accepted or not, so a reservation it made is released.
     *
     * @return the claim
     */
    public Claim claim() {
        return new Claim();
    }

    /**
     * Decides a reservation under the gate's lock.
     *
     * @param claim the claim asking
     * @return the refusal, or {@code null} when the claim now holds its branch
     */
    private synchronized Refusal decide(Claim claim) {
        if (!claim.concurrentOnBranch) {
            for (Claim other : reserved) {
                if (other.overlaps(claim)) {
                    return new Refusal(claim.describe() + " another submission for the same branch (workstream "
                            + other.workstream.getWorkstreamId() + ") is being accepted at this moment.", List.of());
                }
            }
            Refusal refusal = blockingJobs(claim);
            if (refusal != null) return refusal;
        }
        reserved.add(claim);
        return null;
    }

    /**
     * Finds the jobs in flight on every workstream that commits to the claim's branch.
     *
     * @param claim the claim
     * @return the refusal naming them, or {@code null} when none is in flight
     */
    private Refusal blockingJobs(Claim claim) {
        Map<String, Workstream> sharing = new LinkedHashMap<>();
        sharing.put(claim.workstream.getWorkstreamId(), claim.workstream);
        for (Workstream other : notifiers.allWorkstreams().values()) {
            if (claim.isCommittedToBy(other)) sharing.putIfAbsent(other.getWorkstreamId(), other);
        }
        List<BlockingJob> blocking = new ArrayList<>();
        for (String workstreamId : sharing.keySet()) {
            try {
                notifiers.getInFlightJobIds(workstreamId).forEach(job -> blocking.add(new BlockingJob(job, workstreamId)));
            } catch (JobStateUnavailableException e) {
                warn("Refusing a submission: job state of workstreamId=" + workstreamId
                        + " is unknown: " + e.getMessage());
                return new Refusal(claim.describe() + " whether a job is in flight on workstream " + workstreamId
                        + " cannot be determined (" + e.getMessage() + "). Unknown is not \"none\";"
                        + " submit again once the controller's job record can be read.", List.of());
            }
        }
        if (blocking.isEmpty()) return null;
        StringBuilder reason = new StringBuilder(claim.describe()).append(" work is already in flight on it:");
        for (BlockingJob job : blocking) {
            reason.append(" job ").append(job.jobId()).append(" on workstream ").append(job.workstreamId())
                    .append(" (see GET /api/jobs/").append(job.jobId()).append(" or workstream_get_job);");
        }
        reason.append(" Only one job runs on a branch at a time: submit again once it has reached a"
                + " terminal status, or set concurrentOnBranch=true only if both jobs may run on the"
                + " branch together.");
        return new Refusal(reason.toString(), blocking);
    }

    /**
     * One submission's hold on the gate, from the start of its handling to the
     * end. A claim reserves at most one branch.
     */
    public final class Claim implements AutoCloseable {
        /** The workstream the submission resolved to; {@code null} until reserved. */
        private Workstream workstream;
        /** The repository the job checks out. */
        private RepositoryUrl repository;
        /** The repositories checked out beside it on the same branch. */
        private List<RepositoryUrl> dependents = List.of();
        /** The branch the job commits to. */
        private String branch;
        /** Whether the submission chose to run beside a job in flight. */
        private boolean concurrentOnBranch;

        /** Creates an empty claim; see {@link BranchSubmissionGate#claim()}. */
        private Claim() {
        }

        /**
         * Reserves the branch a job will commit to, refusing it while another
         * job on that branch is in flight or another submission holds it.
         *
         * @param workstream         the workstream the submission resolved to
         * @param repoUrl            the repository the submission names, or
         *                           {@code null} for the workstream's own
         * @param targetBranch       the branch the submission names, or
         *                           {@code null} for the workstream's own
         * @param concurrentOnBranch the submission's explicit choice to run
         *                           beside a job in flight on the branch
         * @return the refusal, or {@code null} when the branch is reserved
         */
        public Refusal reserve(Workstream workstream, String repoUrl, String targetBranch,
                               boolean concurrentOnBranch) {
            if (this.workstream != null) throw new IllegalStateException("a claim reserves one branch");
            this.workstream = workstream;
            this.repository = new RepositoryUrl(repoUrl != null ? repoUrl : workstream.getRepoUrl());
            List<RepositoryUrl> dependentUrls = new ArrayList<>();
            if (workstream.getDependentRepos() != null) {
                workstream.getDependentRepos().forEach(url -> dependentUrls.add(new RepositoryUrl(url)));
            }
            this.dependents = dependentUrls;
            this.branch = targetBranch != null ? targetBranch : workstream.getDefaultBranch();
            this.concurrentOnBranch = concurrentOnBranch;
            Refusal refusal = decide(this);
            if (refusal != null) this.workstream = null;
            return refusal;
        }

        /**
         * Returns whether {@code other} commits to a repository this claim's
         * job checks out, on this claim's branch.
         *
         * @param other a registered workstream
         * @return {@code true} when the two jobs would share a branch
         */
        private boolean isCommittedToBy(Workstream other) {
            // TODO(review): commitsTo checks only other's default branch; its in-flight job on an explicit targetBranch equal to this branch is not seen.
            if (branch == null) return false;
            if (other.commitsTo(repository.toString(), branch)) return true;
            for (RepositoryUrl dependent : dependents) {
                if (other.commitsTo(dependent.toString(), branch)) return true;
            }
            return false;
        }

        /**
         * Returns whether this held reservation covers any branch {@code claim}
         * asks for.
         *
         * @param claim the claim asking
         * @return {@code true} when the two would share a branch
         */
        private boolean overlaps(Claim claim) {
            if (workstream.getWorkstreamId().equals(claim.workstream.getWorkstreamId())) return true;
            if (!Objects.equals(branch, claim.branch) || branch == null) return false;
            for (RepositoryUrl mine : repositories()) {
                for (RepositoryUrl theirs : claim.repositories()) {
                    if (mine.isSameRepository(theirs)) return true;
                }
            }
            return false;
        }

        /** Returns every repository this claim's job checks out on its branch. */
        private List<RepositoryUrl> repositories() {
            List<RepositoryUrl> all = new ArrayList<>(dependents);
            all.add(0, repository);
            return all;
        }

        /** Opens a refusal message with the branch and workstream asked for. */
        private String describe() {
            return "Submission refused: branch " + branch
                    + (repository.getSlug() == null ? "" : " of " + repository.getSlug())
                    + " (workstream " + workstream.getWorkstreamId() + ") is taken:";
        }

        /** Releases the reservation, if this claim made one. */
        @Override
        public void close() {
            synchronized (BranchSubmissionGate.this) {
                reserved.remove(this);
            }
        }
    }

    /**
     * A job in flight that blocks a submission.
     *
     * @param jobId        the job
     * @param workstreamId the workstream it runs on
     */
    public record BlockingJob(String jobId, String workstreamId) {
    }

    /**
     * Why a submission was refused.
     *
     * @param reason       the message for the submitter, naming each blocking
     *                     job and how to look it up
     * @param blockingJobs the jobs in flight that block it; empty when the
     *                     job state is unknown or another submission holds the branch
     */
    public record Refusal(String reason, List<BlockingJob> blockingJobs) {

        /**
         * Returns the submission response for the refusal: a skip, as every
         * other submit-time guard answers, marked {@code refusal: "collision"}.
         *
         * @return the JSON body
         */
        public String toJson() {
            StringBuilder json = new StringBuilder("{\"ok\":true,\"skipped\":true,\"refusal\":\"collision\","
                    + "\"reason\":\"").append(JsonFieldExtractor.escapeJson(reason)).append("\",\"blockingJobs\":[");
            for (int i = 0; i < blockingJobs.size(); i++) {
                if (i > 0) json.append(',');
                json.append("{\"jobId\":\"").append(JsonFieldExtractor.escapeJson(blockingJobs.get(i).jobId()))
                        .append("\",\"workstreamId\":\"")
                        .append(JsonFieldExtractor.escapeJson(blockingJobs.get(i).workstreamId())).append("\"}");
            }
            return json.append("]}").toString();
        }
    }
}
