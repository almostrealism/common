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

import io.flowtree.workstream.Workstream;

/**
 * The pull request a remediation pass works on: the workstream the pass runs on
 * and the repository, of those the workstream's jobs check out, whose pull
 * request on the workstream's branch it is.
 *
 * <p>Most passes work on the pull request of the workstream's own repository. A
 * companion pass is dispatched on the workstream that owns the shared branch but
 * works on the pull request of a dependent repository. The two are different
 * pull requests with commits of different repositories, so each has its own
 * record in {@link RemediationStateStore} (cap, last pass, owner-action holds),
 * which is keyed by both parts, and each is looked up, compared and reported on
 * in its own repository.</p>
 *
 * @param workstreamId the workstream the pass runs on
 * @param repoUrl      the repository of the pull request, or {@code null} when it
 *                     is the workstream's own
 * @author Michael Murray
 */
public record RemediationTarget(String workstreamId, String repoUrl) {

    /** Creates a target, taking a blank repository to mean the workstream's own. */
    public RemediationTarget {
        if (repoUrl != null && repoUrl.isBlank()) repoUrl = null;
    }

    /**
     * Returns the pull request a submission for {@code repoUrl} on
     * {@code workstream} works on. The repository is written as the workstream
     * lists it ({@link Workstream#repositoryNamed}), so every form of its URL
     * names one target. A workstream with no repository has one pull request.
     *
     * @param workstream the workstream the submission resolved to
     * @param repoUrl    the repository the submission names; {@code null} or blank
     *                   for the workstream's own
     * @return the target
     */
    public static RemediationTarget of(Workstream workstream, String repoUrl) {
        String own = workstream.getRepoUrl();
        String named = own == null ? null : workstream.repositoryNamed(repoUrl);
        return new RemediationTarget(workstream.getWorkstreamId(), own == null || own.equals(named) ? null : named);
    }

    /**
     * Returns whether this names no workstream, and so no pull request. Nothing
     * is recorded for such a target.
     *
     * @return {@code true} when there is no pull request to keep a record of
     */
    public boolean isUnknown() {
        return workstreamId == null || workstreamId.isEmpty();
    }

    /**
     * Returns the repository the pull request is in, as the workstream names it
     * ({@link Workstream#repositoryNamed}).
     *
     * @param workstream the workstream named by {@link #workstreamId()}
     * @return the repository URL, or {@code null} when the workstream has none
     */
    public String repository(Workstream workstream) {
        return workstream.repositoryNamed(repoUrl);
    }

    /** Returns the target as log messages name it: the workstream, and the repository when it is a companion's. */
    @Override
    public String toString() {
        return repoUrl == null ? "workstream " + workstreamId : "workstream " + workstreamId + " (" + repoUrl + ")";
    }
}
