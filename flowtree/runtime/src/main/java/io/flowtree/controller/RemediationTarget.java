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

import io.flowtree.git.RepositoryUrl;
import io.flowtree.workstream.Workstream;

import java.util.Objects;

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
 * <p>The repository is kept in its canonical form
 * ({@link RepositoryUrl#getCanonicalUrl()}), so every spelling of its URL on one
 * host is one target and one record, whether or not the workstream lists the
 * repository, and a workstream whose list is rewritten in another spelling keeps
 * its records.
 * {@link Workstream#repositoryNamed} gives the URL the workstream lists for it.</p>
 *
 * @param workstreamId the workstream the pass runs on
 * @param repoUrl      the canonical URL of the pull request's repository, or
 *                     {@code null} when it is the workstream's own
 * @author Michael Murray
 */
public record RemediationTarget(String workstreamId, String repoUrl) {

    /** Creates a target; a blank repository is the workstream's own, and any other is put in its canonical form. */
    public RemediationTarget {
        repoUrl = repoUrl == null || repoUrl.isBlank() ? null : new RepositoryUrl(repoUrl).getCanonicalUrl();
    }

    /**
     * Returns the pull request a submission for {@code repoUrl} on
     * {@code workstream} works on. On a workstream with no repository of its
     * own, each repository a submission names has its own pull request.
     *
     * @param workstream the workstream the submission resolved to
     * @param repoUrl    the repository the submission names; {@code null} or blank
     *                   for the workstream's own
     * @return the target
     */
    public static RemediationTarget of(Workstream workstream, String repoUrl) {
        String named = workstream.repositoryNamed(repoUrl);
        return new RemediationTarget(workstream.getWorkstreamId(),
                Objects.equals(named, workstream.getRepoUrl()) ? null : named);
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

    /** Returns the target as log messages name it: the workstream, and the repository when it is a companion's. */
    @Override
    public String toString() {
        return repoUrl == null ? "workstream " + workstreamId : "workstream " + workstreamId + " (" + repoUrl + ")";
    }
}
