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

package io.flowtree.submission;

import io.flowtree.JsonFieldExtractor;
import io.flowtree.jobs.CodingAgentJob;

import java.util.List;

/**
 * A coding-agent submission the controller accepted and dispatched as a job,
 * and the record of it returned to the submitter.
 *
 * <p>The record names the job and its workstream and echoes the configuration
 * the job will actually run with: the fully resolved phase configuration under
 * the same field names the request uses, which optional phases are active, any
 * resource limit clamped to the workstream's, the merge resolutions the
 * operator accepted, whether the submission registered its workstream, and
 * whether it was dispatched as companion work on the owning workstream.</p>
 *
 * @param factory           the factory of the dispatched job
 * @param workstreamId      the workstream the job runs on
 * @param config            the resolved runner and phase configuration
 * @param limits            the request's resource limits, with any clamping recorded
 * @param workstreamCreated whether the submission registered its workstream
 *                          ({@code createWorkstreamIfMissing}), so a first run on a new
 *                          branch is told apart from a run on an existing workstream
 * @param companion         whether the job is companion work dispatched on the workstream
 *                          that carries the submitted branch as a dependent repository
 */
public record AcceptedSubmission(CodingAgentJob.Factory factory, String workstreamId,
                                 SubmissionConfigResolver config, ResourceLimitOverrides limits,
                                 boolean workstreamCreated, boolean companion) {

    /**
     * Renders the record returned for the submission.
     *
     * @return a JSON object with {@code ok}, {@code jobId}, {@code workstreamId} and the echoed configuration
     */
    public String toJson() {
        StringBuilder json = new StringBuilder();
        json.append("{\"ok\":true,\"jobId\":\"").append(factory.getTaskId())
                .append("\",\"workstreamId\":\"").append(workstreamId).append("\"");
        PhaseConfigResolver.appendBundleJson(json, config.phaseConfigResolver().resolvedBundle());
        config.phaseConfigResolver().appendFallbackResolutionJson(json);
        SubmissionConfigResolver.appendResolvedJobConfigJson(json, factory);
        limits.appendClampedJson(json);
        List<String> accepted = factory.operatorGrants().getAcceptedMergeResolutions();
        if (!accepted.isEmpty()) {
            json.append(",\"acceptedMergeResolutions\":").append(JsonFieldExtractor.toJsonArray(accepted));
        }
        if (workstreamCreated) json.append(",\"workstreamCreated\":true");
        if (companion) json.append(",\"matchedAsDependentRepo\":true,\"companionDispatch\":true");
        return json.append("}").toString();
    }
}
