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
import io.flowtree.jobs.CodingAgentJob;
import io.flowtree.jobs.JobDeliverable;
import io.flowtree.jobs.PostCompletionCommandValidator;
import org.almostrealism.io.ConsoleFeatures;

import java.util.List;

/**
 * The per-job settings a {@code POST /api/submit} request body overrides on a
 * coding-agent job: test-file protection, enforcement, the deliverable, the
 * optional phases and their limits, operator grants, review, and the
 * post-completion command.
 *
 * <p>The submission starts from the workstream's job defaults
 * ({@link io.flowtree.workstream.Workstream#newJobFactory}) and applies these
 * on top, as {@link ResourceLimitOverrides} does for the resource limits. A
 * field that is absent leaves the workstream's value; where zero or
 * {@code false} is itself meaningful, the field's presence marks the
 * override.</p>
 *
 * @see FlowTreeApiEndpoint
 */
final class JobRequestOverrides implements ConsoleFeatures {

    /** The submission's JSON request body. */
    private final String body;

    /** The workstream the submission targets, named in the log when a value is clamped. */
    private final String workstreamId;

    /**
     * Reads the overrides from a submission's request body.
     *
     * @param body         the JSON request body
     * @param workstreamId the workstream the submission targets
     */
    JobRequestOverrides(String body, String workstreamId) {
        this.body = body;
        this.workstreamId = workstreamId;
    }

    /**
     * Applies the request's overrides to a job factory.
     *
     * @param factory the factory, already carrying the workstream's defaults
     * @return why the request is invalid, or {@code null} when every override applied
     */
    String applyTo(CodingAgentJob.Factory factory) {
        // Test file protection
        if (JsonFieldExtractor.extractBoolean(body, "protectTestFiles")) factory.setProtectTestFiles(true);

        // Enforcement mode (require code changes or loop)
        if (JsonFieldExtractor.extractBoolean(body, "enforceChanges")) factory.setEnforceChanges(true);

        // Cap on enforce-changes re-runs; 0 is meaningful (report an empty
        // result DEGRADED without re-running), so presence decides, not value.
        if (JsonFieldExtractor.hasField(body, "maxEnforceChangesRetries")) {
            int maxEnforceChangesRetries = JsonFieldExtractor.extractInt(body, "maxEnforceChangesRetries");
            if (maxEnforceChangesRetries < 0) {
                return "maxEnforceChangesRetries must not be negative";
            }
            factory.setMaxEnforceChangesRetries(maxEnforceChangesRetries);
        }

        String deliverable = JsonFieldExtractor.extractString(body, "deliverable");
        if (deliverable != null && !deliverable.isEmpty()) {
            try {
                factory.setDeliverable(JobDeliverable.parse(deliverable));
            } catch (IllegalArgumentException e) {
                return e.getMessage();
            }
        }

        // Deduplication mode (local inline session or spawn follow-up job)
        String deduplicationMode = JsonFieldExtractor.extractString(body, "deduplicationMode");
        int maxDeduplicationPasses = JsonFieldExtractor.extractInt(body, "maxDeduplicationPasses");
        if (deduplicationMode != null && !deduplicationMode.isEmpty()) {
            factory.setDeduplicationMode(deduplicationMode);
        }
        if (maxDeduplicationPasses > 0) {
            factory.setMaxDeduplicationPasses(maxDeduplicationPasses);
        }
        // Organizational placement — disabled by default; opt in explicitly
        if (JsonFieldExtractor.hasField(body, "enforceOrganizationalPlacement"))
            factory.setEnforceOrganizationalPlacement(
                    JsonFieldExtractor.extractBoolean(body, "enforceOrganizationalPlacement"));
        // Object-oriented and HPC design reviews — enabled by default; false switches one off
        if (JsonFieldExtractor.hasField(body, "objectOrientedReviewEnabled"))
            factory.setObjectOrientedReviewEnabled(
                    JsonFieldExtractor.extractBoolean(body, "objectOrientedReviewEnabled"));
        if (JsonFieldExtractor.hasField(body, "hpcDesignReviewEnabled"))
            factory.setHpcDesignReviewEnabled(
                    JsonFieldExtractor.extractBoolean(body, "hpcDesignReviewEnabled"));
        // Retrospective phase — disabled by default; opt in explicitly
        if (JsonFieldExtractor.hasField(body, "retrospectiveEnabled"))
            factory.setRetrospectiveEnabled(
                    JsonFieldExtractor.extractBoolean(body, "retrospectiveEnabled"));
        // Falsification phase — disabled by default; opt in explicitly
        if (JsonFieldExtractor.hasField(body, "falsificationEnabled"))
            factory.setFalsificationEnabled(
                    JsonFieldExtractor.extractBoolean(body, "falsificationEnabled"));
        // Collaboration with a peer agent — disabled by default; opt in explicitly
        if (JsonFieldExtractor.hasField(body, "collaborative"))
            factory.setCollaborative(JsonFieldExtractor.extractBoolean(body, "collaborative"));
        // Per-job values override the workstream defaults already on the factory;
        // zero wall-clock hours is meaningful, so presence marks the override.
        if (JsonFieldExtractor.hasField(body, "useTmux"))
            factory.setUseTmux(JsonFieldExtractor.extractBoolean(body, "useTmux"));
        if (JsonFieldExtractor.hasField(body, "maxWallClockHours"))
            factory.setMaxWallClockHours(JsonFieldExtractor.extractInt(body, "maxWallClockHours"));
        // Operator grants: the controller reads them off the request body here
        // and signs each with a secret the agent never sees; see OperatorGrants.
        if (JsonFieldExtractor.hasField(body, "sensitiveFileProtectionEnabled"))
            factory.setSensitiveFileProtectionEnabled(
                    JsonFieldExtractor.extractBoolean(body, "sensitiveFileProtectionEnabled"));
        List<String> acceptedResolutions = List.of();
        if (JsonFieldExtractor.hasField(body, "acceptedMergeResolutions")) {
            try {
                acceptedResolutions =
                        JsonFieldExtractor.extractStrictStringArray(body, "acceptedMergeResolutions");
            } catch (IllegalArgumentException e) {
                log("acceptedMergeResolutions ignored, so no merge resolution"
                        + " will be accepted: " + e.getMessage());
            }
        }
        factory.applyOperatorGrants(acceptedResolutions, System.getenv("AR_AGENT_BYPASS_SECRET"));
        if (JsonFieldExtractor.hasField(body, "reviewEnabled"))
            factory.setReviewEnabled(JsonFieldExtractor.extractBoolean(body, "reviewEnabled"));
        int maxReviewPasses = JsonFieldExtractor.extractInt(body, "maxReviewPasses");
        if (maxReviewPasses > 0) factory.setMaxReviewPasses(maxReviewPasses);
        String postCompletionCommand = JsonFieldExtractor.extractString(body, "postCompletionCommand");
        String postCompletionWorkingDir = JsonFieldExtractor.extractString(body, "postCompletionWorkingDir");
        int maxPostCompletionPasses = JsonFieldExtractor.extractInt(body, "maxPostCompletionPasses");
        int postCompletionTimeoutSeconds = postCompletionTimeoutSeconds();
        if (postCompletionCommand != null && !postCompletionCommand.isEmpty()) {
            factory.setPostCompletionCommand(postCompletionCommand);
            if (postCompletionWorkingDir != null && !postCompletionWorkingDir.isEmpty()) {
                factory.setPostCompletionWorkingDir(postCompletionWorkingDir);
            }
            if (postCompletionTimeoutSeconds > 0) {
                factory.setPostCompletionTimeoutSeconds(postCompletionTimeoutSeconds);
            }
            if (maxPostCompletionPasses > 0) {
                factory.setMaxPostCompletionPasses(maxPostCompletionPasses);
            }
        }
        return null;
    }

    /**
     * Returns the request's post-completion timeout, clamped to its ceiling.
     *
     * @return the timeout in seconds; zero or less when the request sets none
     */
    private int postCompletionTimeoutSeconds() {
        int requested = JsonFieldExtractor.extractInt(body, "postCompletionTimeoutSeconds");
        int clamped = PostCompletionCommandValidator.clampTimeoutSeconds(requested);
        if (clamped != requested) {
            log("Clamping postCompletionTimeoutSeconds from " + requested
                    + " to " + clamped + " for workstream " + workstreamId);
        }
        return clamped;
    }
}
