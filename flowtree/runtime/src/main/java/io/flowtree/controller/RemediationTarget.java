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

import java.util.List;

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
 * kept under {@link #key()}, and each is looked up, compared and reported on in
 * its own repository.</p>
 *
 * @param workstreamId the workstream the pass runs on
 * @param repoUrl      the repository of the pull request, or {@code null} when it
 *                     is the workstream's own
 * @author Michael Murray
 */
public record RemediationTarget(String workstreamId, String repoUrl) {

    /** Separates the workstream from the repository in a {@link #key()}; a workstream id never contains it. */
    private static final char SEPARATOR = ' ';

    /**
     * Returns the pull request a submission for {@code repoUrl} on
     * {@code workstream} works on. A repository the workstream lists is written
     * as the workstream writes it, so every form of its URL names one target.
     *
     * @param workstream the workstream the submission resolved to
     * @param repoUrl    the repository the submission names; {@code null} or blank
     *                   for the workstream's own
     * @return the target
     */
    public static RemediationTarget of(Workstream workstream, String repoUrl) {
        String id = workstream.getWorkstreamId();
        if (repoUrl == null || repoUrl.isBlank() || workstream.getRepoUrl() == null
                || workstream.matchesRepo(repoUrl)) {
            return new RemediationTarget(id, null);
        }
        RepositoryUrl named = new RepositoryUrl(repoUrl);
        return new RemediationTarget(id, workstream.checkouts(null).stream()
                .filter(repo -> new RepositoryUrl(repo).isSameRepository(named))
                .findFirst().orElse(repoUrl.strip()));
    }

    /**
     * Reads a target back from its {@link #key()}.
     *
     * @param key the key
     * @return the target
     */
    public static RemediationTarget parse(String key) {
        int at = key.indexOf(SEPARATOR);
        return at < 0 ? new RemediationTarget(key, null)
                : new RemediationTarget(key.substring(0, at), key.substring(at + 1));
    }

    /**
     * Returns the key this pull request's remediation record is kept under: the
     * workstream id alone for the workstream's own pull request, and the id
     * followed by the repository for another's.
     *
     * @return the key
     */
    public String key() {
        return repoUrl == null ? workstreamId : workstreamId + SEPARATOR + repoUrl;
    }

    /**
     * Returns the repository the pull request is in.
     *
     * @param workstream the workstream named by {@link #workstreamId()}
     * @return the repository URL, or {@code null} when the workstream has none
     */
    public String repository(Workstream workstream) {
        return repoUrl == null ? workstream.getRepoUrl() : repoUrl;
    }

    /**
     * Returns the other repositories of the workstream, whose pull requests on
     * the same branch are this one's companions.
     *
     * @param workstream the workstream named by {@link #workstreamId()}
     * @return the repository URLs; may be {@code null} when the workstream lists none
     */
    public List<String> companions(Workstream workstream) {
        if (repoUrl == null) return workstream.getDependentRepos();
        List<String> checkouts = workstream.checkouts(repoUrl);
        return checkouts.subList(1, checkouts.size());
    }
}
