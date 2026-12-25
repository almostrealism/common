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

import io.flowtree.jobs.JobCompletionEvent;

/**
 * A dispatched automated remediation job (an auto-review, auto-resolve or
 * conflict-resolution pass) as {@link RemediationStateStore} registered it at
 * submission: which job, which pull request it remediates, the commit it was
 * sent for, and the dispatch the submit gate admitted it as.
 *
 * @param jobId         the dispatched job's id
 * @param workstreamId  the key of the pull request the job remediates
 *                      ({@link RemediationTarget#key()}): the workstream's id,
 *                      with the repository when it is a companion's
 * @param triggerCommit the pull request head the pass was dispatched for, or
 *                      {@code null} when the submitter named none
 * @param dispatchId    the identity {@link RemediationStateStore#evaluateSubmission}
 *                      recorded when it admitted this pass, or {@code null} when the
 *                      pass was registered without one; only the pass of the last
 *                      dispatch can settle the loop ({@link RemediationState#afterPassSettled})
 * @param passLabel     the submitter's description of the pass, which says what
 *                      kind of pass it is ({@link OwnerActionHold#isFor}), or
 *                      {@code null} when the submitter gave none
 * @author Michael Murray
 * @see RemediationOutcomeReporter
 */
public record RemediationPass(String jobId, String workstreamId, String triggerCommit, String dispatchId,
                              String passLabel) {

    /**
     * The longest pass label kept, in characters: the width of the store's
     * label and pass-kind columns. A longer submitter description is cut to
     * this length, both when the pass is registered and when a submission's
     * kind is read ({@link OwnerActionHold#isFor}), so a long description
     * neither loses the registration nor changes which hold applies.
     */
    public static final int LABEL_LIMIT = 1000;

    /**
     * Creates a pass, taking an empty trigger commit, dispatch identity or
     * label to mean that none was named, so a pass carries {@code null} for it,
     * and cutting the label to {@link #LABEL_LIMIT} characters.
     */
    public RemediationPass {
        if (triggerCommit != null && triggerCommit.isEmpty()) triggerCommit = null;
        if (dispatchId != null && dispatchId.isEmpty()) dispatchId = null;
        passLabel = limitLabel(passLabel);
        if (passLabel != null && passLabel.isEmpty()) passLabel = null;
    }

    /**
     * Returns {@code label} cut to {@link #LABEL_LIMIT} characters.
     *
     * @param label a submitter's description of a pass, or {@code null}
     * @return the label, at most {@link #LABEL_LIMIT} long, or {@code null}
     */
    static String limitLabel(String label) {
        return label == null || label.length() <= LABEL_LIMIT ? label : label.substring(0, LABEL_LIMIT);
    }

    /**
     * Creates a pass with no label.
     *
     * @param jobId         the dispatched job's id
     * @param workstreamId  the workstream the job remediates
     * @param triggerCommit the pull request head the pass was dispatched for, or {@code null}
     * @param dispatchId    the identity of the dispatch that admitted it, or {@code null}
     */
    public RemediationPass(String jobId, String workstreamId, String triggerCommit, String dispatchId) {
        this(jobId, workstreamId, triggerCommit, dispatchId, null);
    }

    /**
     * Creates a pass registered without a dispatch identity, which can be
     * reported on but can never settle the loop.
     *
     * @param jobId         the dispatched job's id
     * @param workstreamId  the workstream the job remediates
     * @param triggerCommit the pull request head the pass was dispatched for, or {@code null}
     */
    public RemediationPass(String jobId, String workstreamId, String triggerCommit) {
        this(jobId, workstreamId, triggerCommit, null, null);
    }

    /**
     * Returns whether a pull request whose head is {@code headSha} is still the
     * commit this pass was sent for. A different head means a newer commit,
     * with a pipeline of its own, has replaced the one the pass saw. A pass
     * registered with no commit is about no head: nothing says which commit it
     * saw, so its outcome is never pinned on one a person may have pushed since.
     *
     * @param headSha the pull request's current head commit
     * @return {@code true} when the pass is about {@code headSha}
     */
    public boolean isAbout(String headSha) {
        return triggerCommit != null && triggerCommit.equalsIgnoreCase(headSha);
    }

    /**
     * Returns the hold this pass's terminal event establishes: when it ended
     * with an owner-action verdict ({@link JobCompletionEvent#isBlockedOwnerAction()}),
     * a hold on the verdict's gate for this kind of pass, about the head the
     * pass was sent for; otherwise {@code null}.
     *
     * @param event the pass's terminal event
     * @return the hold, or {@code null} when the event carries no owner-action verdict
     */
    public OwnerActionHold holdFor(JobCompletionEvent event) {
        if (event == null || event.getStatus() != JobCompletionEvent.Status.BLOCKED
                || !event.isBlockedOwnerAction()) {
            return null;
        }
        String gate = event.getBlockedGate();
        OwnerActionHold hold = new OwnerActionHold(workstreamId, passLabel,
                gate == null ? "" : gate.strip(), event.getBlockedPaths(), triggerCommit);
        return hold.gate().isEmpty() || hold.paths().isEmpty() ? null : hold;
    }
}
