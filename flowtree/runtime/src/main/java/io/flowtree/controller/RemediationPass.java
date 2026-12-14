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
 * and the commit it was sent for.
 *
 * @param jobId         the dispatched job's id
 * @param workstreamId  the workstream the job remediates
 * @param triggerCommit the pull request head the pass was dispatched for, or
 *                      {@code null} when the submitter named none
 * @author Michael Murray
 * @see RemediationOutcomeReporter
 */
public record RemediationPass(String jobId, String workstreamId, String triggerCommit) {

    /**
     * Returns whether a pull request whose head is {@code headSha} is still the
     * commit this pass was sent for. A pass that named no trigger commit is
     * taken to be about whatever the head is; a different head means a newer
     * commit, with a pipeline of its own, has replaced the one the pass saw.
     *
     * @param headSha the pull request's current head commit
     * @return {@code true} when the pass is about {@code headSha}
     */
    public boolean isAbout(String headSha) {
        return triggerCommit == null || triggerCommit.isEmpty()
                || triggerCommit.equalsIgnoreCase(headSha);
    }
}
