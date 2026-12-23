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

    /** The JSON submission body the switches are read from. */
    private final String body;

    /**
     * Creates the switches a submission body names.
     *
     * @param body the JSON submission body
     */
    public PhaseSwitchOverrides(String body) {
        this.body = body;
    }

    /**
     * Returns the value the submission gives a switch, or {@code null} when it
     * does not name the switch.
     *
     * @param field the switch's field name
     * @return the switch value, or {@code null} when absent
     */
    private Boolean named(String field) {
        return JsonFieldExtractor.hasField(body, field) ? JsonFieldExtractor.extractBoolean(body, field) : null;
    }

    /**
     * Sets every switch the submission named on a job factory that already
     * holds the workstream's defaults, leaving the others as they are.
     *
     * @param factory the job factory to configure
     */
    public void applyTo(CodingAgentJobFactory factory) {
        Boolean placement = named("enforceOrganizationalPlacement");
        if (placement != null) factory.setEnforceOrganizationalPlacement(placement);
        Boolean objectOrientedReview = named("objectOrientedReviewEnabled");
        if (objectOrientedReview != null) factory.setObjectOrientedReviewEnabled(objectOrientedReview);
        Boolean hpcDesignReview = named("hpcDesignReviewEnabled");
        if (hpcDesignReview != null) factory.setHpcDesignReviewEnabled(hpcDesignReview);
        Boolean retrospective = named("retrospectiveEnabled");
        if (retrospective != null) factory.setRetrospectiveEnabled(retrospective);
        Boolean falsification = named("falsificationEnabled");
        if (falsification != null) factory.setFalsificationEnabled(falsification);
        Boolean collaborative = named("collaborative");
        if (collaborative != null) factory.setCollaborative(collaborative);
        Boolean useTmux = named("useTmux");
        if (useTmux != null) factory.setUseTmux(useTmux);
        Boolean review = named("reviewEnabled");
        if (review != null) factory.setReviewEnabled(review);
    }
}
