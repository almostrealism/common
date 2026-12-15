/*
 * Copyright 2026 Michael Murray
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.flowtree.api;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import com.fasterxml.jackson.databind.JsonNode;
import io.flowtree.github.GitHubProxyHandler;
import io.flowtree.github.PullRequest;
import io.flowtree.workstream.Workstream;

/**
 * The GitHub pull requests of each workstream branch, as the workstream
 * listing reports them in {@code prCount}, {@code pullRequestState} and
 * {@code lifecycle}.
 *
 * <p>Two lookups fill it. The first is one repository-wide page per
 * repository ({@link GitHubProxyHandler#listPullRequestsByRepo}), split by
 * head branch client-side; it covers every branch whose pull requests were
 * among the {@link GitHubProxyHandler#PULL_REQUEST_PAGE_SIZE} most recently
 * updated, which is the common case for a live branch. A branch that page does
 * not mention is not thereby known to have no pull request: on a repository
 * with more pull requests than one page holds, an old branch's merged pull
 * request is simply further down. For such a branch the second lookup asks
 * GitHub directly with the head-filtered
 * {@link GitHubProxyHandler#listPullRequestsForBranch}, whose filtering is
 * server-side and independent of how many other pull requests exist. When the
 * page held fewer pull requests than its size it is the whole repository, and
 * no branch needs the second lookup.</p>
 *
 * <p>The second lookup is bounded and cached so that a listing of hundreds of
 * workstreams stays cheap. At most {@link #MAX_BRANCH_LOOKUPS_PER_WARM} branch
 * lookups run per {@link #warm} call, and each result is kept for
 * {@link #BRANCH_TTL_MS}. The long lifetime is safe because a branch lookup is
 * only consulted while the branch is absent from the repository page: any
 * change to one of its pull requests (a new one opened, one merged or closed)
 * updates that pull request, which brings it onto the next repository page,
 * and the page then takes precedence. A branch the budget did not reach is
 * reported as unknown ({@code null}), never as having no pull request, and is
 * looked up by a later listing.</p>
 *
 * <p>Instances are thread-safe: concurrent listings may warm and read one
 * cache, at worst repeating a lookup.</p>
 */
final class PullRequestStateCache {

    /** How long a repository page is used before it is fetched again, in milliseconds. */
    static final long REPOSITORY_TTL_MS = 60_000L;

    /**
     * How long a head-filtered branch lookup is used, in milliseconds. See the
     * class javadoc for why it can far exceed {@link #REPOSITORY_TTL_MS}.
     */
    static final long BRANCH_TTL_MS = 60 * 60_000L;

    /** The most head-filtered branch lookups one {@link #warm} call issues. */
    static final int MAX_BRANCH_LOOKUPS_PER_WARM = 100;

    /**
     * One repository-wide page, grouped by head branch.
     *
     * @param byBranch     the page's pull requests from the repository itself,
     *                     grouped by head branch, most recently updated first
     * @param complete     whether the page holds every pull request of the
     *                     repository, so a branch it omits has none
     * @param resolvedAtMs when the page was fetched, in epoch milliseconds
     */
    private record RepositoryPage(Map<String, List<JsonNode>> byBranch, boolean complete,
                                  long resolvedAtMs) {
        /** Returns whether the page is younger than {@link #REPOSITORY_TTL_MS}. */
        boolean fresh() {
            return System.currentTimeMillis() - resolvedAtMs <= REPOSITORY_TTL_MS;
        }

        /**
         * Groups a repository-wide listing by head branch. A pull request
         * {@link PullRequest#isFromOtherRepository from another repository} is left out, so a
         * fork's pull request that shares a branch name with a branch of
         * {@code ownerRepo} is never taken for that branch's own.
         *
         * @param ownerRepo the {@code owner/repo} that was listed
         * @param listing   the listing GitHub returned, or {@code null}
         * @return the grouped page, or {@code null} when there is no listing
         */
        static RepositoryPage of(String ownerRepo, JsonNode listing) {
            if (listing == null || !listing.isArray()) return null;
            Map<String, List<JsonNode>> byBranch = new LinkedHashMap<>();
            for (JsonNode node : listing) {
                PullRequest pr = new PullRequest(node);
                if (pr.isFromOtherRepository(ownerRepo)) continue;
                String branchName = pr.headBranch();
                if (branchName == null || branchName.isEmpty()) continue;
                byBranch.computeIfAbsent(branchName, k -> new ArrayList<>()).add(node);
            }
            boolean complete = listing.size() < GitHubProxyHandler.PULL_REQUEST_PAGE_SIZE;
            return new RepositoryPage(byBranch, complete, System.currentTimeMillis());
        }
    }

    /**
     * The result of one head-filtered branch lookup.
     *
     * @param pullRequests the branch's pull requests, newest first; empty when
     *                     it has none
     * @param resolvedAtMs when the lookup ran, in epoch milliseconds
     */
    private record BranchLookup(List<JsonNode> pullRequests, long resolvedAtMs) {
        /** Returns whether the lookup is younger than {@link #BRANCH_TTL_MS}. */
        boolean fresh() {
            return System.currentTimeMillis() - resolvedAtMs <= BRANCH_TTL_MS;
        }
    }

    /**
     * Identifies one branch of one repository.
     *
     * @param ownerRepo the {@code owner/repo} the branch lives on
     * @param branch    the head branch
     */
    private record BranchKey(String ownerRepo, String branch) { }

    /** Repository pages keyed by {@code owner/repo}. */
    private final Map<String, RepositoryPage> repositories = new ConcurrentHashMap<>();

    /** Branch lookups keyed by repository and branch. */
    // TODO(review): stale BranchLookup entries are never evicted, so this map grows with every branch ever listed.
    private final Map<BranchKey, BranchLookup> branches = new ConcurrentHashMap<>();

    /**
     * Makes {@link #pullRequests} answer for as many of {@code workstreams} as
     * the lookup budget allows: refreshes the page of every repository they
     * live on whose page is missing or stale, then looks up, within
     * {@link #MAX_BRANCH_LOOKUPS_PER_WARM}, each branch that page does not
     * cover and no fresh branch lookup has answered.
     *
     * @param handler     the GitHub client to query
     * @param workstreams the workstreams about to be reported
     */
    void warm(GitHubProxyHandler handler, List<Workstream> workstreams) {
        Set<String> repositoryNames = new LinkedHashSet<>();
        for (Workstream ws : workstreams) {
            String ownerRepo = GitHubProxyHandler.extractOwnerRepo(ws.getRepoUrl());
            if (ownerRepo != null) repositoryNames.add(ownerRepo);
        }
        for (String ownerRepo : repositoryNames) {
            RepositoryPage existing = repositories.get(ownerRepo);
            if (existing != null && existing.fresh()) continue;
            RepositoryPage page = RepositoryPage.of(ownerRepo, handler.listPullRequestsByRepo(ownerRepo));
            if (page != null) repositories.put(ownerRepo, page);
        }

        int budget = MAX_BRANCH_LOOKUPS_PER_WARM;
        for (Workstream ws : workstreams) {
            if (budget <= 0) break;
            String ownerRepo = GitHubProxyHandler.extractOwnerRepo(ws.getRepoUrl());
            String branch = ws.getDefaultBranch();
            if (!needsBranchLookup(ownerRepo, branch)) continue;
            budget--;
            List<PullRequest> found = handler.listPullRequestsForBranch(ownerRepo, branch);
            if (found == null) continue;
            List<JsonNode> pullRequests = new ArrayList<>();
            for (PullRequest pr : found) pullRequests.add(pr.json());
            branches.put(new BranchKey(ownerRepo, branch),
                    new BranchLookup(List.copyOf(pullRequests), System.currentTimeMillis()));
        }
    }

    /**
     * Returns the pull requests of {@code branch} on {@code ownerRepo}, most
     * recent first.
     *
     * @param ownerRepo the {@code owner/repo} the branch lives on, or {@code null}
     * @param branch    the head branch
     * @return the branch's pull requests, empty when it is known to have none,
     *         or {@code null} when they are not known: the repository is not on
     *         GitHub, GitHub could not be asked, or the branch has not been
     *         looked up yet
     */
    List<JsonNode> pullRequests(String ownerRepo, String branch) {
        if (ownerRepo == null || branch == null || branch.isEmpty()) return null;
        RepositoryPage page = repositories.get(ownerRepo);
        if (page == null || !page.fresh()) return null;
        List<JsonNode> listed = page.byBranch().get(branch);
        if (listed != null) return listed;
        if (page.complete()) return List.of();
        BranchLookup lookup = branches.get(new BranchKey(ownerRepo, branch));
        return lookup != null && lookup.fresh() ? lookup.pullRequests() : null;
    }

    /**
     * Returns whether {@link #warm} must ask GitHub about {@code branch}
     * directly: its repository page is present and fresh but neither mentions
     * the branch nor holds the whole repository, and no fresh branch lookup
     * answers it. A stale page means its refresh just failed, so GitHub is not
     * asked again branch by branch.
     *
     * @param ownerRepo the {@code owner/repo} the branch lives on, or {@code null}
     * @param branch    the head branch, or {@code null}
     * @return {@code true} when a head-filtered lookup is needed
     */
    private boolean needsBranchLookup(String ownerRepo, String branch) {
        if (ownerRepo == null || branch == null || branch.isEmpty()) return false;
        RepositoryPage page = repositories.get(ownerRepo);
        if (page == null || !page.fresh()) return false;
        if (page.complete() || page.byBranch().containsKey(branch)) return false;
        BranchLookup lookup = branches.get(new BranchKey(ownerRepo, branch));
        return lookup == null || !lookup.fresh();
    }
}
