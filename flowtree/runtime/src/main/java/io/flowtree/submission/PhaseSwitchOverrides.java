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

/**
 * The on/off switches one job submission sets explicitly: the optional phases
 * a job runs (organizational placement, the object-oriented and HPC design
 * reviews, the review phase, the retrospective, falsification), whether it
 * collaborates with a peer agent, and whether its session runs under tmux.
 *
 * <p>A job starts from the workstream's defaults. A switch the submission
 * names replaces that default with the value it carries, {@code false}
 * included; a switch it does not name leaves the default in place, so presence
 * in the body, not the value, marks the override.</p>
 *
 * <p>The counterpart of {@link ResourceLimitOverrides}, which carries the limits
 * a submission asks for; {@link SubmissionConfigResolver#appendResolvedJobConfigJson}
 * reports the switches the job ended up with.</p>
 *
 * @author Michael Murray
 */
public final class PhaseSwitchOverrides {

    /** Whether to enforce organizational placement, or {@code null} when the submission does not say. */
    private final Boolean placement;

    /** Whether to run the object-oriented design review, or {@code null} when the submission does not say. */
    private final Boolean objectOrientedReview;

    /** Whether to run the HPC design review, or {@code null} when the submission does not say. */
    private final Boolean hpcDesignReview;

    /** Whether to run the retrospective, or {@code null} when the submission does not say. */
    private final Boolean retrospective;

    /** Whether to run falsification, or {@code null} when the submission does not say. */
    private final Boolean falsification;

    /** Whether to collaborate with a peer agent, or {@code null} when the submission does not say. */
    private final Boolean collaborative;

    /** Whether to run the session under tmux, or {@code null} when the submission does not say. */
    private final Boolean useTmux;

    /** Whether to run the review phase, or {@code null} when the submission does not say. */
    private final Boolean review;

    /**
     * Reads the switches a submission body names.
     *
     * @param body the JSON submission body
     */
    public PhaseSwitchOverrides(String body) {
        this.placement = named(body, "enforceOrganizationalPlacement");
        this.objectOrientedReview = named(body, "objectOrientedReviewEnabled");
        this.hpcDesignReview = named(body, "hpcDesignReviewEnabled");
        this.retrospective = named(body, "retrospectiveEnabled");
        this.falsification = named(body, "falsificationEnabled");
        this.collaborative = named(body, "collaborative");
        this.useTmux = named(body, "useTmux");
        this.review = named(body, "reviewEnabled");
    }

    /**
     * Returns the value a submission body gives a switch, or {@code null} when
     * it does not name the switch.
     *
     * @param body  the JSON submission body
     * @param field the switch's field name
     * @return the switch value, or {@code null} when absent
     */
    // TODO(review): same presence-gated read as master's JsonFieldExtractor.ifBooleanPresent; consider one helper.
    private static Boolean named(String body, String field) {
        return JsonFieldExtractor.hasField(body, field) ? JsonFieldExtractor.extractBoolean(body, field) : null;
    }

    /**
     * Sets every switch the submission named on a job factory that already
     * holds the workstream's defaults, leaving the others as they are.
     *
     * @param factory the job factory to configure
     */
    public void applyTo(CodingAgentJobFactory factory) {
        if (placement != null) factory.setEnforceOrganizationalPlacement(placement);
        if (objectOrientedReview != null) factory.setObjectOrientedReviewEnabled(objectOrientedReview);
        if (hpcDesignReview != null) factory.setHpcDesignReviewEnabled(hpcDesignReview);
        if (retrospective != null) factory.setRetrospectiveEnabled(retrospective);
        if (falsification != null) factory.setFalsificationEnabled(falsification);
        if (collaborative != null) factory.setCollaborative(collaborative);
        if (useTmux != null) factory.setUseTmux(useTmux);
        if (review != null) factory.setReviewEnabled(review);
    }
}
