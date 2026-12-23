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

/**
 * A dispatched automated remediation job (an auto-review, auto-resolve or
 * conflict-resolution pass) as {@link RemediationStateStore} registered it at
 * submission: which job, which workstream (branch / pull request) it remediates,
 * the commit it was sent for, and the dispatch the submit gate admitted it as.
 *
 * @param jobId         the dispatched job's id
 * @param workstreamId  the workstream the job remediates
 * @param triggerCommit the pull request head the pass was dispatched for, or
 *                      {@code null} when the submitter named none
 * @param dispatchId    the identity {@link RemediationStateStore#evaluateSubmission}
 *                      recorded when it admitted this pass, or {@code null} when the
 *                      pass was registered without one; only the pass of the last
 *                      dispatch can settle the loop ({@link RemediationState#afterPassSettled})
 * @author Michael Murray
 * @see RemediationOutcomeReporter
 */
public record RemediationPass(String jobId, String workstreamId, String triggerCommit, String dispatchId) {

    /**
     * Creates a pass, taking an empty trigger commit or dispatch identity to
     * mean that none was named, so a pass carries {@code null} for either.
     */
    public RemediationPass {
        if (triggerCommit != null && triggerCommit.isEmpty()) triggerCommit = null;
        if (dispatchId != null && dispatchId.isEmpty()) dispatchId = null;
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
        this(jobId, workstreamId, triggerCommit, null);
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
}
