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
import io.flowtree.controller.JobRecord;
import io.flowtree.controller.JobStateUnavailableException;
import io.flowtree.controller.JobStatsStore;
import io.flowtree.git.RepositoryUrl;
import io.flowtree.jobs.JobCompletionEvent;
import io.flowtree.slack.NotifierRegistry;
import io.flowtree.slack.SlackNotifier;
import io.flowtree.workstream.Workstream;
import org.almostrealism.io.ConsoleFeatures;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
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
 * <p>This gate says which jobs hold a branch and words the refusal;
 * {@link BranchQueue#admit} makes the one decision. Every committing submission
 * passes it: it takes the queue lock, holds it until the submission returns,
 * reads {@link #jobsInFlight} once, and starts the job, queues it, or refuses
 * it with this gate's refusal. The in-flight read and the accepted job's
 * {@code SUBMITTED} row, with its target, are therefore one step and no two
 * submissions are decided at once. Every source that submits through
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
     * Refuses a submission because jobs are in flight on its branch.
     * {@link BranchQueue#admit} decides that the submission would start beside
     * them, from the {@link #jobsInFlight} it read under the queue lock, so this
     * refusal and the job's recorded {@code SUBMITTED} row are one step.
     *
     * @param target   the submission's target ({@link Target#of})
     * @param blocking the jobs in flight on its branch; not empty
     * @return the {@link #COLLISION} refusal, naming each blocking job
     */
    Refusal collision(Target target, List<BlockingJob> blocking) {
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
     * not be read. The failure that was seen is the answer: unknown is not
     * "none", and the store is not asked again in the hope of a different reply.
     *
     * @param target  the submission's target ({@link Target#of})
     * @param failure why the jobs in flight could not be read
     * @return the {@link #JOB_STATE_UNKNOWN} refusal
     */
    Refusal unknown(Target target, JobStateUnavailableException failure) {
        warn("Refusing a submission: " + failure.getMessage());
        return new Refusal(JOB_STATE_UNKNOWN, target.describe()
                + " whether a job is in flight on it cannot be determined (" + failure.getMessage()
                + "). Unknown is not \"none\"; submit again once the controller's job record can be read.",
                List.of());
    }

    /**
     * Returns the jobs in flight, on any registered workstream or on the
     * target's own workstream, whose target {@link Target#overlaps} the
     * {@code target}. This one answer is what {@link BranchQueue} orders a
     * branch's work by and what refuses a submission that would start beside
     * that work. A job whose record shows it has ended is not in flight.
     *
     * @param target the job being decided on; its workstream may not be
     *               registered yet, and is {@code null} when it is unknown
     * @return the overlapping jobs, each with its workstream and record, newest
     *         first ({@link BlockingJob#since}), a job with no known start last
     * @throws JobStateUnavailableException when a workstream's jobs, or a
     *         job's record, cannot be read: which jobs are in flight is then unknown
     */
    List<BlockingJob> jobsInFlight(Target target) {
        Map<String, Workstream> workstreams = new LinkedHashMap<>(notifiers.allWorkstreams());
        if (target.workstream() != null) workstreams.putIfAbsent(target.workstreamId(), target.workstream());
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
            SlackNotifier owner = notifiers.notifierFor(workstreamId);
            JobStatsStore store = owner == null ? null : owner.getStatsStore();
            for (String jobId : inFlight) {
                JobRecord recorded = store == null ? null : store.getJobRecord(jobId);
                if (recorded != null && recorded.pending() == null && recorded.active() == null) continue;
                if (targetOf(jobId, recorded, workstream).overlaps(target)) {
                    blocking.add(new BlockingJob(jobId, workstreamId, recorded));
                }
            }
        }
        blocking.sort(Comparator.comparing(BlockingJob::since,
                Comparator.nullsFirst(Comparator.naturalOrder())).reversed());
        return blocking;
    }

    /**
     * Returns the target of a job in flight on {@code workstream}: the
     * repository and branch recorded for it when the controller accepted it,
     * or, for a job held only in memory, the branch its event names.
     *
     * @param jobId      the job
     * @param recorded   the job's record, or {@code null} when it has none
     * @param workstream the workstream it runs on
     * @return the job's target
     */
    private Target targetOf(String jobId, JobRecord recorded, Workstream workstream) {
        if (recorded != null) {
            return Target.of(workstream.getWorkstreamId(), workstream, recorded.repoUrl(),
                    recorded.event().getTargetBranch());
        }
        JobCompletionEvent event = notifiers.findRecentJob(jobId);
        return Target.of(workstream.getWorkstreamId(), workstream, null,
                event == null ? null : event.getTargetBranch());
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
         * Describes a job on a workstream. What the job does not name (a
         * {@code null} or empty value) defaults to the workstream's own
         * repository and branch ({@link Workstream#repoFor},
         * {@link Workstream#branchFor}), the same defaults the job itself is
         * built with, or is unknown ({@code null}) when the workstream is not
         * registered.
         *
         * @param workstreamId the workstream the job runs on
         * @param workstream   that workstream, or {@code null} when it is not registered
         * @param repoUrl      the repository the job names, or {@code null} or empty
         * @param branch       the branch the job names, or {@code null} or empty
         * @return the target
         */
        static Target of(String workstreamId, Workstream workstream, String repoUrl, String branch) {
            if (workstream != null) {
                return new Target(workstreamId, workstream, workstream.repoFor(repoUrl), workstream.branchFor(branch));
            }
            return new Target(workstreamId, null, unknownIfEmpty(repoUrl), unknownIfEmpty(branch));
        }

        /**
         * Returns what a job of an unregistered workstream names, or {@code null}
         * (unknown) when it names nothing.
         *
         * @param value the value the job names, or {@code null} or empty
         * @return the value, or {@code null}
         */
        private static String unknownIfEmpty(String value) {
            return value == null || value.isEmpty() ? null : value;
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
     * A job in flight on a branch: one that blocks a submission beside it, and
     * that a {@link BranchQueue} entry waits behind.
     *
     * @param jobId        the job
     * @param workstreamId the workstream it runs on
     * @param record       its record as read when it was found in flight, with
     *                     its pending or active row; {@code null} for a job held
     *                     only in memory
     */
    public record BlockingJob(String jobId, String workstreamId, JobRecord record) {

        /**
         * Returns when the job started, or when it was accepted if it is
         * pending; {@code null} for a job held only in memory.
         *
         * @return the instant, or {@code null} when not known
         */
        Instant since() {
            if (record == null) return null;
            if (record.active() != null) return record.active().startedAt();
            return record.pending() == null ? null : record.pending().submittedAt();
        }

        /**
         * Returns whether the job is pending past the lost threshold: accepted
         * and never picked up. A running job, or one held only in memory, is not lost.
         *
         * @param threshold the wait after which a pending job counts as lost
         * @param now       the reference instant
         * @return {@code true} when the job is lost
         */
        boolean isLost(Duration threshold, Instant now) {
            return record != null && record.active() == null && record.pending() != null
                    && record.pending().isLost(threshold, now);
        }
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
         * Returns the submission's skip response: the reason, the
         * {@code refusal} code and the blocking jobs.
         *
         * @return the response
         */
        Response toResponse() {
            StringBuilder json = new StringBuilder(",\"refusal\":\"" + JsonFieldExtractor.escapeJson(code)
                    + "\",\"blockingJobs\":[");
            for (int i = 0; i < blockingJobs.size(); i++) {
                if (i > 0) json.append(',');
                json.append("{\"jobId\":\"").append(JsonFieldExtractor.escapeJson(blockingJobs.get(i).jobId()))
                        .append("\",\"workstreamId\":\"")
                        .append(JsonFieldExtractor.escapeJson(blockingJobs.get(i).workstreamId())).append("\"}");
            }
            return FlowTreeApiEndpoint.skippedResponse(reason, json.append(']').toString());
        }
    }
}
