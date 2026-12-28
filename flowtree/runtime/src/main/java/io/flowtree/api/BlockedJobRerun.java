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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.flowtree.JsonFieldExtractor;
import io.flowtree.job.AbstractJobFactory;
import io.flowtree.jobs.BlockReport;
import io.flowtree.jobs.JobCompletionEvent;
import io.flowtree.controller.JobCompletionListener;
import org.almostrealism.io.ConsoleFeatures;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * Continues a job that ended {@link JobCompletionEvent.Status#BLOCKED} for want
 * of a resource on a Node that has it: the controller's half of the
 * {@code rerunRequiredLabels} argument of the {@code job_report_blocked} tool.
 *
 * <p>An agent that finds its Node lacks what the task needs (a GPU, a macOS
 * toolchain, a library only one kind of host carries) reports the block with
 * category {@link BlockReport#MISSING_RESOURCE} and names the labels a Node must
 * carry for the work to continue there. {@link #request} records that while the
 * job is still running. The re-run is one of the controller's
 * {@link JobCompletionListener completion listeners}: when
 * {@link FlowTreeApiEndpoint#completeJob} delivers the job's terminal event,
 * {@link #onJobCompleted} submits the job's original request again with those
 * labels in place of the ones it ran with, so the work moves to the right kind
 * of Node without anyone re-submitting it.</p>
 *
 * <p>The re-run is submitted through the endpoint's own request path, the one a
 * {@code POST /api/submit} body takes, with no exemption meant for a person's
 * command, so every submit-time check applies to it again: the automated-jobs
 * switch, the per-PR remediation cap, the test-execution limits, the
 * git-identity and no-agents checks, and the workstream's resource ceilings. It
 * carries the original's prompt and every per-job setting, with these
 * differences:</p>
 * <ul>
 *   <li>its {@code requiredLabels} are exactly the labels the agent named, and
 *       its {@code workstreamId} is the workstream the original belonged to;</li>
 *   <li>the fields that only scheduled the original ({@code delaySeconds},
 *       {@code startedAfter}) are dropped, so it runs as soon as a Node
 *       matches;</li>
 *   <li>the operator grants the original carried ({@code
 *       sensitiveFileProtectionEnabled}, {@code acceptedMergeResolutions},
 *       {@code bypassAgentPermissionPrompts}) are dropped, so a re-run never
 *       holds a permission its agent's request could reuse;</li>
 *   <li>it is marked {@code automated} and names the job it continues in
 *       {@value #RERUN_OF}.</li>
 * </ul>
 *
 * <p>Re-running is bounded. A job is re-run at most once and only when it ends
 * {@code BLOCKED}; a job whose submission names {@value #RERUN_OF} cannot ask
 * for another re-run, so a re-run that is still stuck stops and reports. Only a
 * job the controller holds a submission for can be re-run (a completion-listener
 * wake-up has none), and a request is refused while automated jobs are switched
 * off. A remediation pass (an automated review or fix of a pull request) is
 * never re-run this way: the per-PR remediation guard alone decides whether such
 * a pass is dispatched again, and would treat a replay on the same commit as a
 * repeat. A request lives in memory between the report and the job's end, so a
 * controller restart in that window drops it and the job ends {@code BLOCKED}
 * as it would have without one. Each outcome is posted to the workstream as a
 * notice, and the re-run's job record carries the trigger reason
 * {@value #TRIGGER_REASON}: recorded here when the re-run starts at once, and
 * by {@link BranchQueue} when it waits in its branch's queue for other work to
 * end and starts later.</p>
 *
 * @author Michael Murray
 * @see BlockedEndpointHandler
 * @see PendingJobRecovery#submission(String)
 */
final class BlockedJobRerun implements JobCompletionListener, ConsoleFeatures {

    /** The trigger reason recorded for a re-run on its {@code job_timing} row. */
    static final String TRIGGER_REASON = "blocked_rerun";

    /** The submission field naming the job a re-run continues. */
    static final String RERUN_OF = "rerunOf";

    /** The submission field marking an automated review or fix pass on a pull request. */
    private static final String REMEDIATION_PASS = "remediationPass";

    /** Submission fields that only scheduled the original job. */
    private static final List<String> SCHEDULING_FIELDS = List.of("delaySeconds", "startedAfter");

    /** Submission fields carrying an operator grant, which a re-run never inherits. */
    private static final List<String> OPERATOR_GRANT_FIELDS = List.of(
            "sensitiveFileProtectionEnabled", "acceptedMergeResolutions", "bypassAgentPermissionPrompts");

    /**
     * A recorded request to continue a job elsewhere if it ends blocked.
     *
     * @param jobId      the job that asked
     * @param labels     the labels a Node must carry to run the re-run
     * @param submission the JSON body the job was submitted with, captured when
     *                   the request was made
     */
    private record Request(String jobId, Map<String, String> labels, String submission) {

        /**
         * Renders the labels the way a submitter writes them: {@code key:value}
         * pairs joined by commas.
         *
         * @return the rendered labels
         */
        String target() {
            StringJoiner joined = new StringJoiner(",");
            labels.forEach((key, value) -> joined.add(key + ":" + value));
            return joined.toString();
        }

        /**
         * Builds the re-run's submission from the original's: the labels and
         * workstream set, the scheduling fields and operator grants dropped, and
         * the re-run marked {@code automated} and tied to the job it continues.
         *
         * @param workstreamId the workstream the original job belonged to
         * @return the JSON body to submit
         * @throws IllegalArgumentException if the stored submission is not a JSON object
         */
        String rerunSubmission(String workstreamId) {
            ObjectNode body;
            try {
                body = JsonFieldExtractor.MAPPER.readValue(submission, ObjectNode.class);
            } catch (JsonProcessingException e) {
                throw new IllegalArgumentException("The stored submission is not a JSON object: "
                        + e.getOriginalMessage(), e);
            }
            body.remove(SCHEDULING_FIELDS);
            body.remove(OPERATOR_GRANT_FIELDS);
            ObjectNode required = body.putObject("requiredLabels");
            labels.forEach(required::put);
            body.put("workstreamId", workstreamId);
            body.put("automated", true);
            // rerunOf reaches only the submit body; the tracker follow-up "Thread rerunOf through
            // CodingAgentJobFactory, the job, the codec and the job record" carries it further.
            body.put(RERUN_OF, jobId);
            return body.toString();
        }
    }

    /** Requests recorded for jobs that have not yet ended, keyed by job id. */
    private final Map<String, Request> requests = new ConcurrentHashMap<>();

    /** Returns the submission a job that has not yet ended was accepted with, or {@code null}. */
    private final Function<String, String> submissions;

    /** Submits a request body by the in-process submit path and returns the response JSON. */
    private final Function<String, String> submit;

    /** Whether the controller currently accepts automated jobs. */
    private final BooleanSupplier acceptingAutomatedJobs;

    /** Records a trigger reason for a job: {@code (jobId, reason)}. */
    private final BiConsumer<String, String> triggerReasons;

    /** Posts a notice to a workstream: {@code (workstreamId, text)}. */
    private final BiConsumer<String, String> notices;

    /**
     * Creates the re-run collaborator over the endpoint's submission path.
     *
     * @param submissions            looks up the submission of a job that has not yet ended
     * @param submit                 submits a request body and returns the response JSON
     * @param acceptingAutomatedJobs whether automated jobs are currently accepted
     * @param triggerReasons         records a trigger reason, given {@code (jobId, reason)}
     * @param notices                posts a notice, given {@code (workstreamId, text)}
     */
    BlockedJobRerun(Function<String, String> submissions,
                    Function<String, String> submit,
                    BooleanSupplier acceptingAutomatedJobs,
                    BiConsumer<String, String> triggerReasons,
                    BiConsumer<String, String> notices) {
        this.submissions = submissions;
        this.submit = submit;
        this.acceptingAutomatedJobs = acceptingAutomatedJobs;
        this.triggerReasons = triggerReasons;
        this.notices = notices;
    }

    /**
     * Records that a running job asks to be re-run on Nodes carrying
     * {@code labels} if it ends {@code BLOCKED}, replacing any earlier request
     * for the same job.
     *
     * @param jobId  the job reporting the block
     * @param labels the labels a Node must carry for the work to continue
     * @return why the request is refused, or {@code null} when it was recorded
     */
    String request(String jobId, Map<String, String> labels) {
        if (jobId == null || jobId.isEmpty()) {
            return "A re-run can only be requested for a job";
        }
        if (labels == null || labels.isEmpty()) {
            return "rerunRequiredLabels names no labels";
        }
        try {
            labels.forEach(AbstractJobFactory::requireEncodableLabel);
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
        if (!acceptingAutomatedJobs.getAsBoolean()) {
            return "Automated jobs are switched off, so the controller will not re-run job " + jobId
                    + "; report the block without rerunRequiredLabels";
        }
        String submission = submissions.apply(jobId);
        if (submission == null || submission.isEmpty()) {
            return "The controller holds no submission for job " + jobId + ": only a job submitted"
                    + " through the submit endpoint can be re-run, while it is still running";
        }
        String rerunOf = JsonFieldExtractor.extractString(submission, RERUN_OF);
        if (rerunOf != null) {
            return "Job " + jobId + " is already the re-run of job " + rerunOf
                    + ", and a re-run is not re-run again; report the block without rerunRequiredLabels";
        }
        if (JsonFieldExtractor.getBoolean(submission, REMEDIATION_PASS, false)) {
            return "Job " + jobId + " is a remediation pass, and whether one is dispatched again is decided"
                    + " by the per-PR remediation guard, not by the job; report the block without"
                    + " rerunRequiredLabels";
        }
        Request request = new Request(jobId, new LinkedHashMap<>(labels), submission);
        requests.put(jobId, request);
        log("Job " + jobId + " asks to be re-run on " + request.target() + " if it ends blocked");
        return null;
    }

    /**
     * Withdraws a job's re-run request, when a later block report from the
     * same job names no labels: the agent's last report is its final word.
     *
     * @param jobId the job whose request is withdrawn
     */
    void withdraw(String jobId) {
        if (jobId != null && requests.remove(jobId) != null) {
            log("Job " + jobId + " withdrew its re-run request");
        }
    }

    /**
     * Acts on a job's terminal event: when the job asked to be re-run and
     * ended {@code BLOCKED}, submits its original request again on the labels
     * it named and posts the outcome to the workstream. Any other ending drops
     * the request, with a notice saying so. A submission that fails, however it
     * fails, is reported in the notice rather than thrown, so the completion
     * listeners after this one, and the rest of the terminal handling, still run.
     *
     * @param workstreamId the workstream the job belongs to
     * @param event        the job's terminal event
     */
    @Override
    public void onJobCompleted(String workstreamId, JobCompletionEvent event) {
        if (event == null || event.getJobId() == null) return;
        Request request = requests.remove(event.getJobId());
        if (request == null) return;

        String asked = "Job " + request.jobId() + " asked to continue on " + request.target();
        if (event.getStatus() != JobCompletionEvent.Status.BLOCKED) {
            notices.accept(workstreamId, asked + " if it ended blocked, but it ended "
                    + event.getStatus() + ", so it was not re-run.");
            return;
        }
        if (!acceptingAutomatedJobs.getAsBoolean()) {
            notices.accept(workstreamId, asked
                    + ", but automated jobs are switched off, so it was not re-run.");
            return;
        }

        String response;
        try {
            response = submit.apply(request.rerunSubmission(workstreamId));
        } catch (RuntimeException e) {
            warn("The re-run of blocked job " + request.jobId() + " could not be submitted", e);
            reportNotSubmitted(workstreamId, asked,
                    e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            return;
        }
        // A skip dispatched nothing: the job ids a collision refusal names are those of the jobs in its way.
        String rerunJobId = response == null || JsonFieldExtractor.extractBoolean(response, "skipped")
                ? null : JsonFieldExtractor.extractString(response, "jobId");
        String queueId = response == null ? null : JsonFieldExtractor.extractString(response, "queueId");
        if ((rerunJobId == null || rerunJobId.isEmpty()) && queueId != null && !queueId.isEmpty()) {
            log("Queued the re-run of blocked job " + request.jobId() + " as queue entry " + queueId);
            notices.accept(workstreamId, asked + " after it ended blocked for want of a resource. Other work is"
                    + " in flight on its branch, so the re-run was queued as entry " + queueId + " at the head"
                    + " of the branch's queue and starts there when that work ends.");
            return;
        }
        if (rerunJobId == null || rerunJobId.isEmpty()) {
            String reason = response == null ? null : JsonFieldExtractor.extractString(response, "error");
            if (reason == null || reason.isEmpty()) {
                reason = response == null ? null : JsonFieldExtractor.extractString(response, "reason");
            }
            reportNotSubmitted(workstreamId, asked, reason);
            return;
        }
        triggerReasons.accept(rerunJobId, TRIGGER_REASON);
        log("Re-ran blocked job " + request.jobId() + " as " + rerunJobId + " on " + request.target());
        notices.accept(workstreamId, asked + " after it ended blocked for want of a resource,"
                + " and was re-run there as job " + rerunJobId + ".");
    }

    /**
     * Tells a workstream that the re-run a blocked job asked for was not
     * submitted, and why.
     *
     * @param workstreamId the workstream the job belongs to
     * @param asked        what the job asked for, which opens the notice
     * @param reason       why the re-run was not submitted, or {@code null} when
     *                     the submit path gave no reason
     */
    private void reportNotSubmitted(String workstreamId, String asked, String reason) {
        notices.accept(workstreamId, asked + " after it ended blocked, but the re-run was not submitted: "
                + (reason == null || reason.isEmpty() ? "the submit endpoint created no job" : reason));
    }
}
