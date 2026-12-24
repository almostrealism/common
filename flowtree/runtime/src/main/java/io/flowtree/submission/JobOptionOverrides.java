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
import io.flowtree.jobs.CodingAgentJobFactory;
import io.flowtree.jobs.JobDeliverable;

/**
 * The per-job behaviour switches one job submission asks for: test-file
 * protection, the enforce-changes loop and its deliverable, deduplication,
 * the optional review and design phases, tmux and wall-clock limits, and
 * sensitive-file protection.
 *
 * <p>A job starts from its workstream's defaults (see
 * {@code Workstream#newJobFactory}); each switch named in the submission body
 * overrides the matching default. A switch whose zero or {@code false} value is
 * meaningful ({@code maxEnforceChangesRetries}, {@code maxWallClockHours}, and
 * every phase toggle) is applied whenever the field is present, so its presence
 * marks the override; a count that only raises a default
 * ({@code maxDeduplicationPasses}, {@code maxReviewPasses}) is applied only
 * when positive. Resource caps that are clamped to the workstream's limits are
 * {@link ResourceLimitOverrides}; the phase configuration is resolved by
 * {@link SubmissionConfigResolver}.</p>
 *
 * @author Michael Murray
 */
public final class JobOptionOverrides {

    /** The JSON submission body the switches are read from. */
    private final String body;

    /** The parsed {@code deliverable}, or {@code null} when absent or invalid. */
    private final JobDeliverable deliverable;

    /** Why the switches cannot be accepted, or {@code null} when they can. */
    private final String validationError;

    /**
     * Reads the switches from a submission body. {@link #validationError()}
     * reports whether they are acceptable.
     *
     * @param body the JSON submission body
     */
    public JobOptionOverrides(String body) {
        this.body = body;

        String error = null;
        if (JsonFieldExtractor.hasField(body, "maxEnforceChangesRetries")
                && JsonFieldExtractor.extractInt(body, "maxEnforceChangesRetries") < 0) {
            error = "maxEnforceChangesRetries must not be negative";
        }

        JobDeliverable parsed = null;
        String requested = JsonFieldExtractor.extractString(body, "deliverable");
        if (error == null && requested != null && !requested.isEmpty()) {
            try {
                parsed = JobDeliverable.parse(requested);
            } catch (IllegalArgumentException e) {
                error = e.getMessage();
            }
        }

        this.deliverable = parsed;
        this.validationError = error;
    }

    /**
     * Returns why these switches cannot be accepted, or {@code null} when they
     * can: a negative {@code maxEnforceChangesRetries}, or a
     * {@code deliverable} that {@link JobDeliverable#parse(String)} refuses.
     *
     * @return the error message, or {@code null}
     */
    public String validationError() {
        return validationError;
    }

    /**
     * Applies every switch the submission names to a job factory that already
     * holds the workstream's defaults.
     *
     * @param factory the job factory to configure
     * @throws IllegalStateException when {@link #validationError()} reports an error
     */
    public void applyTo(CodingAgentJobFactory factory) {
        if (validationError != null) throw new IllegalStateException(validationError);

        if (JsonFieldExtractor.extractBoolean(body, "protectTestFiles")) factory.setProtectTestFiles(true);
        if (JsonFieldExtractor.extractBoolean(body, "enforceChanges")) factory.setEnforceChanges(true);
        if (JsonFieldExtractor.hasField(body, "maxEnforceChangesRetries")) {
            factory.setMaxEnforceChangesRetries(JsonFieldExtractor.extractInt(body, "maxEnforceChangesRetries"));
        }
        if (deliverable != null) factory.setDeliverable(deliverable);

        String deduplicationMode = JsonFieldExtractor.extractString(body, "deduplicationMode");
        if (deduplicationMode != null && !deduplicationMode.isEmpty()) {
            factory.setDeduplicationMode(deduplicationMode);
        }
        int maxDeduplicationPasses = JsonFieldExtractor.extractInt(body, "maxDeduplicationPasses");
        if (maxDeduplicationPasses > 0) factory.setMaxDeduplicationPasses(maxDeduplicationPasses);

        if (JsonFieldExtractor.hasField(body, "enforceOrganizationalPlacement"))
            factory.setEnforceOrganizationalPlacement(
                    JsonFieldExtractor.extractBoolean(body, "enforceOrganizationalPlacement"));
        if (JsonFieldExtractor.hasField(body, "objectOrientedReviewEnabled"))
            factory.setObjectOrientedReviewEnabled(
                    JsonFieldExtractor.extractBoolean(body, "objectOrientedReviewEnabled"));
        if (JsonFieldExtractor.hasField(body, "hpcDesignReviewEnabled"))
            factory.setHpcDesignReviewEnabled(JsonFieldExtractor.extractBoolean(body, "hpcDesignReviewEnabled"));
        if (JsonFieldExtractor.hasField(body, "retrospectiveEnabled"))
            factory.setRetrospectiveEnabled(JsonFieldExtractor.extractBoolean(body, "retrospectiveEnabled"));
        if (JsonFieldExtractor.hasField(body, "falsificationEnabled"))
            factory.setFalsificationEnabled(JsonFieldExtractor.extractBoolean(body, "falsificationEnabled"));
        if (JsonFieldExtractor.hasField(body, "collaborative"))
            factory.setCollaborative(JsonFieldExtractor.extractBoolean(body, "collaborative"));

        if (JsonFieldExtractor.hasField(body, "useTmux"))
            factory.setUseTmux(JsonFieldExtractor.extractBoolean(body, "useTmux"));
        if (JsonFieldExtractor.hasField(body, "maxWallClockHours"))
            factory.setMaxWallClockHours(JsonFieldExtractor.extractInt(body, "maxWallClockHours"));
        if (JsonFieldExtractor.hasField(body, "sensitiveFileProtectionEnabled"))
            factory.setSensitiveFileProtectionEnabled(
                    JsonFieldExtractor.extractBoolean(body, "sensitiveFileProtectionEnabled"));

        if (JsonFieldExtractor.hasField(body, "reviewEnabled"))
            factory.setReviewEnabled(JsonFieldExtractor.extractBoolean(body, "reviewEnabled"));
        int maxReviewPasses = JsonFieldExtractor.extractInt(body, "maxReviewPasses");
        if (maxReviewPasses > 0) factory.setMaxReviewPasses(maxReviewPasses);
    }
}
