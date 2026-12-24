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
import io.flowtree.controller.JobRecord;
import io.flowtree.controller.JobStateUnavailableException;
import io.flowtree.controller.JobStatsStore;
import io.flowtree.git.RepositoryUrl;
import io.flowtree.jobs.JobCompletionEvent;
import io.flowtree.slack.NotifierRegistry;
import io.flowtree.slack.SlackNotifier;
import io.flowtree.workstream.Workstream;
import org.almostrealism.io.ConsoleFeatures;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Admits at most one job in flight per repository branch, atomically, on the
 * controller's submission path.
 *
 * <p>Two jobs on one branch race to push it, so a coding-agent submission is
 * refused while any job that commits to the same branch is active or pending.
 * Every job, in flight or being submitted, is described by one
 * {@link Target}: its workstream, the repositories it checks out and the
 * branch it commits to. An in-flight job's target is the repository and branch
 * the controller recorded when it accepted the job, so a job submitted to an
 * explicit branch is matched by that branch whichever workstream it runs on;
 * a job with no recorded target (one queued before targets were recorded, or
 * not through this path) is taken to work its workstream's own repository and
 * branch. Two targets share a branch when {@link Target#overlaps} says so, and
 * that one predicate decides which jobs in flight hold the branch. A job
 * that has gone quiet ({@code UNRESPONSIVE}) or was never picked up
 * ({@code LOST}) still counts: either can still take the branch.</p>
 *
 * <p>Atomicity comes from {@link BranchQueue}: every committing submission
 * passes {@link BranchQueue#admit}, which takes the queue lock and holds it
 * until the submission returns, so the in-flight check made here and the
 * accepted job's {@code SUBMITTED} row, with its target, are one step and no
 * two submissions are decided at once. Every source that submits through
 * {@code POST /api/submit} or its in-process form reaches this gate: a tool or
 * CI, a schedule, a person's {@code /flowtree} command, and the controller's
 * own re-runs. A person's message in a workstream channel
 * ({@code SlackListener}) and a completion-listener wake-up
 * ({@code CompletionListenerFanout}) queue their jobs without this path: their
 * jobs are recorded in flight and block submissions behind them, but those two
 * paths are not refused themselves.</p>
 *
 * <p>The one way past the gate is the submission's own
 * {@code concurrentOnBranch} choice, the explicit decision to run beside the job
 * in flight. When the job record cannot be read the submission is refused with
 * {@link #JOB_STATE_UNKNOWN}, not {@link #COLLISION}: whether a job is in
 * flight is then unknown, and unknown is not "none". A follow-up a running job
 * submits for its own branch waits in the branch's queue
 * ({@code queueOnBranch}) until that job ends.</p>
 *
 * @see FlowTreeApiEndpoint
 */
public final class BranchSubmissionGate implements ConsoleFeatures {

    /** The {@code refusal} value of a submission refused because work is in flight on its branch. */
    static final String COLLISION = "collision";

    /** The {@code refusal} value of a submission refused because the jobs in flight cannot be read. */
    static final String JOB_STATE_UNKNOWN = "jobStateUnknown";

    /**
     * The registered workstreams, any of which may commit to a submission's
     * branch, and the jobs in flight on each.
     */
    private final NotifierRegistry notifiers;

    /**
     * Creates a gate over the registered workstreams and their jobs.
     *
     * @param notifiers the registry of every workstream and its jobs in flight
     */
    public BranchSubmissionGate(NotifierRegistry notifiers) {
        this.notifiers = notifiers;
    }

    /**
     * Decides whether a job may start on the branch it commits to, refusing it
     * while another job on that branch is in flight. Call it only from a
     * submission that {@link BranchQueue#admit} admitted to start now: the
     * queue lock it holds is what makes this check and the job's recorded
     * {@code SUBMITTED} row one step.
     *
     * @param workstream         the workstream the submission resolved to
     * @param repoUrl            the repository the submission names, or
     *                           {@code null} for the workstream's own
     * @param targetBranch       the branch the submission names, or
     *                           {@code null} for the workstream's own
     * @param concurrentOnBranch the submission's explicit choice to run
     *                           beside a job in flight on the branch
     * @return the refusal, or {@code null} when the job may start
     */
    public Refusal check(Workstream workstream, String repoUrl, String targetBranch, boolean concurrentOnBranch) {
        if (concurrentOnBranch) return null;
        Target target = Target.of(workstream, repoUrl, targetBranch);
        List<BlockingJob> blocking;
        try {
            blocking = overlapping(target, workstream);
        } catch (JobStateUnavailableException e) {
            return unknown(workstream, repoUrl, targetBranch, e);
        }
        if (blocking.isEmpty()) return null;
        StringBuilder reason = new StringBuilder(target.describe()).append(" work is already in flight on it:");
        for (BlockingJob job : blocking) {
            reason.append(" job ").append(job.jobId()).append(" on workstream ").append(job.workstreamId())
                    .append(" (see GET /api/jobs/").append(job.jobId()).append(" or workstream_get_job);");
        }
        reason.append(" Only one job runs on a branch at a time: submit again once it has reached a"
                + " terminal status, or set concurrentOnBranch=true only if both jobs may run on the"
                + " branch together.");
        return new Refusal(COLLISION, reason.toString(), blocking);
    }

    /**
     * Refuses a submission because which jobs are in flight on its branch could
     * not be read, by this gate or by the {@link BranchQueue} deciding whether
     * it waits. The failure that was seen is the answer: unknown is not "none",
     * and the store is not asked again in the hope of a different reply.
     *
     * @param workstream   the workstream the submission resolved to
     * @param repoUrl      the repository the submission names, or {@code null} for the workstream's own
     * @param targetBranch the branch the submission names, or {@code null} for the workstream's own
     * @param failure      why the jobs in flight could not be read
     * @return the {@link #JOB_STATE_UNKNOWN} refusal
     */
    public Refusal unknown(Workstream workstream, String repoUrl, String targetBranch,
                           JobStateUnavailableException failure) {
        warn("Refusing a submission: " + failure.getMessage());
        return new Refusal(JOB_STATE_UNKNOWN, Target.of(workstream, repoUrl, targetBranch).describe()
                + " whether a job is in flight on it cannot be determined (" + failure.getMessage()
                + "). Unknown is not \"none\"; submit again once the controller's job record can be read.",
                List.of());
    }

    /**
     * Returns the jobs in flight, on any registered workstream, that share the
     * branch a job of {@code workstreamId} would commit to, by the same
     * {@link Target#overlaps} predicate that refuses a submission. The
     * controller's {@link BranchQueue} orders work by this answer, so the queue
     * never starts a job the gate would then refuse, and never lets a
     * submission that asked to queue run into the gate's refusal instead.
     *
     * @param workstreamId the workstream the job runs on
     * @param repoUrl      the repository the job names, or {@code null} for the workstream's own
     * @param branch       the branch the job names, or {@code null} for the workstream's own
     * @return the jobs in flight on that branch, each with its workstream
     * @throws JobStateUnavailableException when a workstream's jobs cannot be
     *         listed: which jobs are in flight is then unknown
     */
    List<BlockingJob> jobsInFlight(String workstreamId, String repoUrl, String branch) {
        Workstream workstream = notifiers.workstreamFor(workstreamId);
        Target target = workstream != null ? Target.of(workstream, repoUrl, branch)
                : new Target(workstreamId, null, repoUrl, branch);
        return overlapping(target, workstream);
    }

    /**
     * Finds the jobs in flight, on any registered workstream or on
     * {@code own}, whose target overlaps {@code target}.
     *
     * @param target the job being decided on
     * @param own    the workstream that job runs on, which may not be registered yet;
     *               {@code null} when it is unknown
     * @return the overlapping jobs
     * @throws JobStateUnavailableException when a workstream's jobs cannot be listed
     */
    private List<BlockingJob> overlapping(Target target, Workstream own) {
        Map<String, Workstream> workstreams = new LinkedHashMap<>(notifiers.allWorkstreams());
        if (own != null) workstreams.putIfAbsent(target.workstreamId(), own);
        List<BlockingJob> blocking = new ArrayList<>();
        for (Workstream workstream : workstreams.values()) {
            String workstreamId = workstream.getWorkstreamId();
            List<String> inFlight;
            try {
                inFlight = notifiers.getInFlightJobIds(workstreamId);
            } catch (JobStateUnavailableException e) {
                throw new JobStateUnavailableException("the jobs of workstream " + workstreamId
                        + " cannot be listed: " + e.getMessage(), e);
            }
            for (String jobId : inFlight) {
                if (targetOf(jobId, workstream).overlaps(target)) {
                    blocking.add(new BlockingJob(jobId, workstreamId));
                }
            }
        }
        return blocking;
    }

    /**
     * Returns the target of a job in flight on {@code workstream}: the
     * repository and branch recorded for it when the controller accepted it,
     * or, for a job held only in memory, the branch its event names.
     *
     * @param jobId      the job
     * @param workstream the workstream it runs on
     * @return the job's target
     * @throws JobStateUnavailableException when the job's record cannot be read
     */
    private Target targetOf(String jobId, Workstream workstream) {
        SlackNotifier owner = notifiers.notifierFor(workstream.getWorkstreamId());
        JobStatsStore store = owner == null ? null : owner.getStatsStore();
        JobRecord recorded = store == null ? null : store.getJobRecord(jobId);
        if (recorded != null) {
            return Target.of(workstream, recorded.repoUrl(), recorded.event().getTargetBranch());
        }
        JobCompletionEvent event = notifiers.findRecentJob(jobId);
        return Target.of(workstream, null, event == null ? null : event.getTargetBranch());
    }

    /**
     * What one job commits to: the workstream it runs on, the repository it
     * names and the branch. The job also checks out the workstream's dependent
     * repositories on the same branch ({@link Workstream#dependsOnRepo}), with
     * the same commit lifecycle, so it commits to that branch of each of them
     * too. That holds on a trunk branch as well: a trunk job pushes the trunk
     * of every repository it checks out.
     *
     * @param workstreamId the workstream the job runs on
     * @param workstream   that workstream, whose dependent repositories the job
     *                     checks out; {@code null} when it is not registered
     * @param repoUrl      the repository the job names; {@code null} when unknown
     * @param branch       the branch it commits to; {@code null} when unknown
     */
    record Target(String workstreamId, Workstream workstream, String repoUrl, String branch) {

        /**
         * Describes a job on {@code workstream}, defaulting what the job does
         * not name to the workstream's own repository and branch.
         *
         * @param workstream the workstream the job runs on
         * @param repoUrl    the repository the job names, or {@code null}
         * @param branch     the branch the job names, or {@code null} or empty
         * @return the target
         */
        static Target of(Workstream workstream, String repoUrl, String branch) {
            return new Target(workstream.getWorkstreamId(), workstream,
                    repoUrl != null ? repoUrl : workstream.getRepoUrl(),
                    branch != null && !branch.isEmpty() ? branch : workstream.getDefaultBranch());
        }

        /**
         * Returns whether this job checks out {@code url}: it is the repository
         * the job names, or one its workstream depends on.
         *
         * @param url the repository
         * @return {@code true} when the job checks out that repository
         */
        boolean checksOut(String url) {
            return new RepositoryUrl(repoUrl).isSameRepository(new RepositoryUrl(url))
                    || (workstream != null && workstream.dependsOnRepo(url));
        }

        /**
         * Returns whether two jobs share a branch: they run on the same
         * workstream, or they commit to the same branch of a repository both
         * check out.
         *
         * @param other the other job's target
         * @return {@code true} when the two jobs would share a branch
         */
        boolean overlaps(Target other) {
            if (workstreamId.equals(other.workstreamId)) return true;
            if (branch == null || !branch.equals(other.branch)) return false;
            if (other.checksOut(repoUrl)) return true;
            List<String> dependents = workstream == null ? null : workstream.getDependentRepos();
            return dependents != null && dependents.stream().anyMatch(other::checksOut);
        }

        /**
         * Opens a refusal message with the branch and workstream asked for.
         *
         * @return the opening of the message
         */
        String describe() {
            String slug = new RepositoryUrl(repoUrl).getSlug();
            return "Submission refused: branch " + branch + (slug == null ? "" : " of " + slug)
                    + " (workstream " + workstreamId + ") is taken:";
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
     * @param code         the response's {@code refusal} value: {@link #COLLISION}
     *                     when work is in flight on the branch, {@link #JOB_STATE_UNKNOWN}
     *                     when the jobs in flight cannot be read
     * @param reason       the message for the submitter, naming each blocking
     *                     job and how to look it up
     * @param blockingJobs the jobs in flight that block it; empty when the
     *                     job state is unknown
     */
    public record Refusal(String code, String reason, List<BlockingJob> blockingJobs) {

        /**
         * Returns the fields the refusal adds to the submission's skip
         * response: its {@code refusal} code and the blocking jobs, each with
         * its leading comma.
         *
         * @return the JSON fields
         */
        public String responseFields() {
            StringBuilder json = new StringBuilder(",\"refusal\":\"" + code + "\",\"blockingJobs\":[");
            for (int i = 0; i < blockingJobs.size(); i++) {
                if (i > 0) json.append(',');
                json.append("{\"jobId\":\"").append(JsonFieldExtractor.escapeJson(blockingJobs.get(i).jobId()))
                        .append("\",\"workstreamId\":\"")
                        .append(JsonFieldExtractor.escapeJson(blockingJobs.get(i).workstreamId())).append("\"}");
            }
            return json.append(']').toString();
        }
    }
}
