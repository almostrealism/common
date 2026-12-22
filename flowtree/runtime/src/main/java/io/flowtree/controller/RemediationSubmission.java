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

package io.flowtree.controller;

import io.flowtree.JsonFieldExtractor;
import io.flowtree.slack.StandardJob;

import java.util.List;

/**
 * What the remediation submit gate ({@link RemediationBudgetGuard#admit}) reads
 * from a job submission: whether it is an automated remediation pass, the head
 * it was sent for, what kind of pass it is, who asked for it, which gates it is
 * for, and whether it carries an owner grant.
 *
 * @param remediationPass whether the submission is a remediation pass
 * @param triggerCommit   the commit that triggered it, or {@code null}
 * @param passLabel       the submitter's description of the pass, or {@code null}
 * @param submittedBy     the submitter identity, or {@code null}
 * @param failingGates    the gates (CI job names) the pass is for, or {@code null}
 *                        when the submitter named none, in which case the pass
 *                        kind alone says what it is for
 * @param ownerGrant      whether the submission carries an operator grant only
 *                        a trusted caller can set (protected files unlocked, or
 *                        agent permission prompts bypassed), which is the owner
 *                        acting on a gate
 * @author Michael Murray
 */
public record RemediationSubmission(boolean remediationPass, String triggerCommit, String passLabel,
                                    String submittedBy, List<String> failingGates, boolean ownerGrant) {

    /**
     * Creates a submission, taking an empty trigger commit to mean none and
     * copying the gate list.
     */
    public RemediationSubmission {
        if (triggerCommit != null && triggerCommit.isEmpty()) triggerCommit = null;
        if (failingGates != null) {
            failingGates = failingGates.stream().map(String::strip).filter(g -> !g.isEmpty()).toList();
        }
    }

    /**
     * Creates a submission with no submitter, gate list or owner grant.
     *
     * @param remediationPass whether the submission is a remediation pass
     * @param triggerCommit   the commit that triggered it, or {@code null}
     * @param passLabel       the submitter's description of the pass, or {@code null}
     */
    public RemediationSubmission(boolean remediationPass, String triggerCommit, String passLabel) {
        this(remediationPass, triggerCommit, passLabel, null, null, false);
    }

    /**
     * Reads a submission from the body of a {@code /api/submit} request.
     *
     * @param body the request body
     * @return the submission
     */
    public static RemediationSubmission from(String body) {
        boolean grant = !JsonFieldExtractor.getBoolean(body, "sensitiveFileProtectionEnabled", true)
                || JsonFieldExtractor.getBoolean(body, "bypassAgentPermissionPrompts", false);
        List<String> gates = JsonFieldExtractor.hasField(body, "failingGates")
                ? JsonFieldExtractor.extractStringArray(body, "failingGates") : null;
        return new RemediationSubmission(
                JsonFieldExtractor.getBoolean(body, "remediationPass", false),
                JsonFieldExtractor.extractString(body, "triggerCommit"),
                JsonFieldExtractor.extractString(body, "description"),
                JsonFieldExtractor.extractString(body, "submittedBy"),
                gates, grant);
    }

    /**
     * Returns whether a person asked for this pass by hand (a standard job such
     * as {@code /flowtree review}) rather than CI dispatching it. A hand request
     * always runs: it is how the owner asks for another look.
     *
     * @return {@code true} for a request made by a person
     */
    public boolean isHandRequest() {
        return submittedBy != null && submittedBy.startsWith(StandardJob.SUBMITTED_BY_PREFIX);
    }

    /**
     * Returns whether the owner has acted on the pull request through this
     * submission: asked for it by hand, or sent it with an owner grant.
     *
     * @return {@code true} when the submission is the owner acting
     */
    public boolean isOwnerActing() {
        return isHandRequest() || ownerGrant;
    }
}
