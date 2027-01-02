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

import java.util.List;

/**
 * What the remediation submit gate ({@link RemediationBudgetGuard#admit}) reads
 * from a job submission: whether it is an automated remediation pass, the head
 * it was sent for, what kind of pass it is, who asked for it, which gates it is
 * for, whether it carries an owner grant, and what it declares about the gates of
 * the validate run that sent it.
 *
 * @param remediationPass whether the submission is a remediation pass
 * @param triggerCommit   the commit that triggered it, or {@code null}
 * @param passLabel       the submitter's description of the pass, or {@code null}
 * @param requestedByPerson whether a person asked for the pass by Slack command,
 *                        which only the controller's in-process submission path
 *                        can say and never a request body
 * @param failingGates    the gates (CI job names) the pass is for, or {@code null}
 *                        when the submitter named none, in which case the pass
 *                        kind alone says what it is for
 * @param ownerGrant      whether the submission carries an operator grant only
 *                        a trusted caller can set (protected files unlocked, or
 *                        agent permission prompts bypassed), which is the owner
 *                        acting on a gate
 * @param settlesWithoutReview whether the pass asks for the branch's test run when
 *                        no review is dispatched for it, which only a trusted CI
 *                        submit step does; never for a submission that is not a
 *                        remediation pass
 * @param gatesPassed     whether the pass declares that its validate run's gates
 *                        passed: a review of a clean commit rather than a fix for a
 *                        finding. The field {@code gatesPassed} says so without asking
 *                        for the test run yet, because a further job of the run must
 *                        succeed first; a pass that settles without a review says so
 *                        too. Never for a submission that is not a remediation pass
 * @author Michael Murray
 */
public record RemediationSubmission(boolean remediationPass, String triggerCommit, String passLabel,
                                    boolean requestedByPerson, List<String> failingGates,
                                    boolean ownerGrant, boolean settlesWithoutReview,
                                    boolean gatesPassed) {

    /**
     * Creates a submission, taking an empty trigger commit to mean none, copying
     * the gate list, and keeping what it declares about its gates only when it is
     * a remediation pass.
     */
    public RemediationSubmission {
        if (triggerCommit != null && triggerCommit.isEmpty()) triggerCommit = null;
        if (failingGates != null) {
            failingGates = failingGates.stream().map(String::strip).filter(g -> !g.isEmpty()).toList();
        }
        settlesWithoutReview = remediationPass && settlesWithoutReview;
        gatesPassed = settlesWithoutReview || (remediationPass && gatesPassed);
    }

    /**
     * Creates a submission that declares nothing about its validate run's gates.
     *
     * @param remediationPass   whether the submission is a remediation pass
     * @param triggerCommit     the commit that triggered it, or {@code null}
     * @param passLabel         the submitter's description of the pass, or {@code null}
     * @param requestedByPerson whether a person asked for the pass by Slack command
     * @param failingGates      the gates the pass is for, or {@code null}
     * @param ownerGrant        whether the submission carries an operator grant
     */
    public RemediationSubmission(boolean remediationPass, String triggerCommit, String passLabel,
                                 boolean requestedByPerson, List<String> failingGates,
                                 boolean ownerGrant) {
        this(remediationPass, triggerCommit, passLabel, requestedByPerson, failingGates, ownerGrant,
                false, false);
    }

    /**
     * Creates a submission CI sent, with no gate list or owner grant.
     *
     * @param remediationPass whether the submission is a remediation pass
     * @param triggerCommit   the commit that triggered it, or {@code null}
     * @param passLabel       the submitter's description of the pass, or {@code null}
     */
    public RemediationSubmission(boolean remediationPass, String triggerCommit, String passLabel) {
        this(remediationPass, triggerCommit, passLabel, false, null, false);
    }

    /**
     * Reads a submission from the body of a {@code /api/submit} request. Whether
     * a person asked for it is not read from the body, whose {@code submittedBy}
     * any HTTP caller can write; the caller states it.
     *
     * @param body              the request body
     * @param requestedByPerson whether a person's Slack command submitted the job
     *                          in-process ({@code FlowTreeApiEndpoint.submit})
     * @return the submission
     */
    public static RemediationSubmission from(String body, boolean requestedByPerson) {
        boolean grant = !JsonFieldExtractor.getBoolean(body, "sensitiveFileProtectionEnabled", true)
                || JsonFieldExtractor.getBoolean(body, "bypassAgentPermissionPrompts", false);
        List<String> gates = JsonFieldExtractor.hasField(body, "failingGates")
                ? JsonFieldExtractor.extractStringArray(body, "failingGates") : null;
        return new RemediationSubmission(
                JsonFieldExtractor.getBoolean(body, "remediationPass", false),
                JsonFieldExtractor.extractString(body, "triggerCommit"),
                JsonFieldExtractor.extractString(body, "description"),
                requestedByPerson, gates, grant,
                JsonFieldExtractor.getBoolean(body, "settleWithoutReview", false),
                JsonFieldExtractor.getBoolean(body, "gatesPassed", false));
    }

    /**
     * Returns whether the owner has acted on the pull request through this
     * submission: asked for it by Slack command (a standard job such as
     * {@code /flowtree review}), or sent it with an owner grant.
     *
     * @return {@code true} when the submission is the owner acting
     */
    public boolean isOwnerActing() {
        return requestedByPerson || ownerGrant;
    }
}
