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

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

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
 * updated. When the page held fewer pull requests than its size it is the
 * whole repository, and it answers every branch on its own. Otherwise it is
 * not the whole history of any branch: a branch the page does not mention may
 * have an old merged pull request further down, and a branch it does mention
 * may have older pull requests besides the recent ones it shows. For every
 * branch of such a repository the second lookup asks GitHub directly with the
 * head-filtered {@link GitHubProxyHandler#listPullRequestsForBranch}, whose
 * filtering is server-side and independent of how many other pull requests
 * exist, and the branch's pull requests are those of the page followed by
 * those of the lookup that the page does not show.</p>
 *
 * <p>The second lookup is bounded and cached so that a listing of hundreds of
 * workstreams stays cheap. At most {@link #MAX_BRANCH_LOOKUPS_PER_WARM} branch
 * lookups run per {@link #warm} call, and each result is kept for
 * {@link #BRANCH_TTL_MS} at most. A branch lookup is only ever combined with a
 * fresh repository page, which takes precedence: any change to one of the
 * branch's pull requests (a new one opened, one merged or closed) updates that
 * pull request, which brings it onto the next repository page in its current
 * state. That holds only while the page still reaches back to when the lookup
 * was taken; once enough other pull requests have been updated to push a
 * changed one off the page again, the lookup's copy of it may be out of date.
 * Each lookup therefore records the newest update on the page it was taken
 * against, and is used only while the current page's oldest update is no later
 * than that; otherwise the branch is looked up again. Both times are GitHub's
 * own, so the check does not depend on this process's clock. A branch the
 * budget did not reach is reported as unknown ({@code null}), never with a
 * partial history, and is looked up by a later listing.</p>
 *
 * <p>The lookups are bounded by time as well as by count. A listing calls
 * {@link #warmWithin}, which runs {@link #warm} on a background thread and
 * waits for it only until the listing's deadline. A listing that reaches its
 * deadline is answered from what the cache holds at that moment, so the
 * branches not yet looked up are reported as unknown, while the warm goes on
 * filling the cache for the listing that follows. At most one warm runs at a
 * time, so repeated listings during a slow warm do not multiply the GitHub
 * requests.</p>
 *
 * <p>Every {@link #warm} call first discards the entries that have outlived
 * their lifetime, so the cache holds only what recent listings asked about
 * rather than every repository and branch the process has ever listed.</p>
 *
 * <p>Instances are thread-safe: concurrent listings may warm and read one
 * cache, at worst repeating a lookup. Repository pages and branch lookups are
 * numbered in the order they were requested, and one whose response arrives
 * late never replaces one requested after it. The number, not the clock,
 * decides, because two requests can be issued within the same millisecond. For a page this keeps a merged pull
 * request from being reported open again; a late branch lookup would stay
 * correct, since its coverage time comes from the page it was taken against,
 * but it would displace a newer lookup that stays usable longer and so cause
 * needless repeat lookups.</p>
 */
final class PullRequestStateCache {

    /** How long a repository page is used before it is fetched again, in milliseconds. */
    static final long REPOSITORY_TTL_MS = 60_000L;

    /**
     * The longest a head-filtered branch lookup is used, in milliseconds. See
     * the class javadoc for why it can far exceed {@link #REPOSITORY_TTL_MS},
     * and for the page coverage that retires a lookup sooner.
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
     * @param oldestUpdate the earliest {@code updated_at} on the page, or
     *                     {@code null} when it carries none; every pull request
     *                     updated later is on the page
     * @param newestUpdate the latest {@code updated_at} on the page, or
     *                     {@code null} when it carries none
     * @param resolvedAtMs when the page was requested, in epoch milliseconds
     * @param order        the page's place in the order requests were issued
     */
    private record RepositoryPage(Map<String, List<JsonNode>> byBranch, boolean complete,
                                  Instant oldestUpdate, Instant newestUpdate,
                                  long resolvedAtMs, long order) {
        /**
         * Returns this page unless {@code held} was requested after it, in
         * which case {@code held} is kept. A response that arrives after one
         * requested later describes GitHub as it was earlier, so it must not
         * replace that newer page.
         *
         * @param held the page the cache already holds
         * @return the page to keep
         */
        RepositoryPage replacing(RepositoryPage held) {
            return order > held.order() ? this : held;
        }

        /**
         * Returns whether the page is younger than {@link #REPOSITORY_TTL_MS}.
         *
         * @param nowMs the current time, in epoch milliseconds
         */
        boolean fresh(long nowMs) {
            return nowMs - resolvedAtMs <= REPOSITORY_TTL_MS;
        }

        /**
         * Returns whether the page holds every pull request of the repository
         * updated after {@code since}: either the page is the whole repository,
         * or its oldest update is no later than {@code since}.
         *
         * @param since a GitHub {@code updated_at} time, or {@code null}
         * @return {@code false} when {@code since} or the page's oldest update
         *         is unknown and the page is not the whole repository
         */
        boolean reachesBack(Instant since) {
            if (complete) return true;
            return since != null && oldestUpdate != null && !oldestUpdate.isAfter(since);
        }

        /**
         * Groups a repository-wide listing by head branch. A pull request
         * {@link PullRequest#isFromOtherRepository from another repository} is left out, so a
         * fork's pull request that shares a branch name with a branch of
         * {@code ownerRepo} is never taken for that branch's own.
         *
         * @param ownerRepo the {@code owner/repo} that was listed
         * @param listing   the listing GitHub returned, or {@code null}
         * @param nowMs     when the listing was requested, in epoch milliseconds
         * @param order     the listing's place in the order requests were issued
         * @return the grouped page, or {@code null} when there is no listing
         */
        static RepositoryPage of(String ownerRepo, JsonNode listing, long nowMs, long order) {
            if (listing == null || !listing.isArray()) return null;
            Map<String, List<JsonNode>> byBranch = new LinkedHashMap<>();
            Instant oldest = null;
            Instant newest = null;
            for (JsonNode node : listing) {
                PullRequest pr = new PullRequest(node);
                Instant updated = pr.updatedAt();
                if (updated != null) {
                    if (oldest == null || updated.isBefore(oldest)) oldest = updated;
                    if (newest == null || updated.isAfter(newest)) newest = updated;
                }
                if (pr.isFromOtherRepository(ownerRepo)) continue;
                String branchName = pr.headBranch();
                if (branchName == null || branchName.isEmpty()) continue;
                byBranch.computeIfAbsent(branchName, k -> new ArrayList<>()).add(node);
            }
            boolean complete = listing.size() < GitHubProxyHandler.PULL_REQUEST_PAGE_SIZE;
            return new RepositoryPage(byBranch, complete, oldest, newest, nowMs, order);
        }
    }

    /**
     * The result of one head-filtered branch lookup.
     *
     * @param pullRequests the branch's pull requests, most recently updated
     *                     first; empty when it has none
     * @param coveredSince the newest {@code updated_at} on the repository page
     *                     the lookup was taken against, or {@code null} when
     *                     that page carried none; any pull request updated
     *                     after it may have changed since the lookup
     * @param resolvedAtMs when the lookup was requested, in epoch milliseconds
     * @param order        the lookup's place in the order requests were issued
     */
    private record BranchLookup(List<JsonNode> pullRequests, Instant coveredSince,
                                long resolvedAtMs, long order) {
        /**
         * Returns this lookup unless {@code held} was requested after it, in
         * which case {@code held} is kept. A lookup requested later was taken
         * against a page at least as new, so it stays usable at least as long;
         * a slow response to an earlier request must not replace it.
         *
         * @param held the lookup the cache already holds
         * @return the lookup to keep
         */
        BranchLookup replacing(BranchLookup held) {
            return order > held.order() ? this : held;
        }

        /**
         * Returns whether the lookup is younger than {@link #BRANCH_TTL_MS}.
         *
         * @param nowMs the current time, in epoch milliseconds
         */
        boolean fresh(long nowMs) {
            return nowMs - resolvedAtMs <= BRANCH_TTL_MS;
        }

        /**
         * Returns whether this lookup may be combined with {@code page}: it is
         * younger than {@link #BRANCH_TTL_MS}, and {@code page} holds every
         * pull request updated since the lookup, so the page's copy supersedes
         * any of the lookup's pull requests that changed afterwards.
         *
         * @param page  the repository's current page
         * @param nowMs the current time, in epoch milliseconds
         */
        boolean answersWith(RepositoryPage page, long nowMs) {
            return fresh(nowMs) && page.reachesBack(coveredSince);
        }

        /**
         * Returns {@code recent} followed by every pull request of this lookup
         * whose number {@code recent} does not hold. {@code recent} comes from
         * a fresher listing, so its copy of a pull request both lookups hold is
         * the one kept.
         *
         * @param recent the branch's pull requests on a fresh repository page,
         *               most recently updated first
         * @return the branch's pull requests, each once
         */
        List<JsonNode> after(List<JsonNode> recent) {
            Set<Integer> shown = new HashSet<>();
            for (JsonNode node : recent) shown.add(new PullRequest(node).number());
            List<JsonNode> merged = new ArrayList<>(recent);
            for (JsonNode node : pullRequests) {
                if (!shown.contains(new PullRequest(node).number())) merged.add(node);
            }
            return merged;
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
    private final Map<BranchKey, BranchLookup> branches = new ConcurrentHashMap<>();

    /**
     * Numbers every GitHub request in the order it is issued, so that a late
     * response can be told from a newer one even when both were requested
     * within the same millisecond.
     */
    private final AtomicLong requestOrder = new AtomicLong();

    /** The source of the current time, in epoch milliseconds. */
    private final LongSupplier clock;

    /**
     * Runs the warms {@link #warmWithin} starts, one at a time, on a daemon
     * thread that exits when idle.
     */
    private final ThreadPoolExecutor warmer;

    /** The warm {@link #warmWithin} started last; guarded by {@code this}. */
    private Future<?> inFlight;

    /** Creates a cache that reads the system clock. */
    PullRequestStateCache() {
        this(System::currentTimeMillis);
    }

    /**
     * Creates a cache that reads {@code clock} to date and age its entries.
     *
     * @param clock supplies the current time, in epoch milliseconds
     */
    PullRequestStateCache(LongSupplier clock) {
        this.clock = clock;
        this.warmer = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), runnable -> {
                    Thread thread = new Thread(runnable, "pull-request-state-warm");
                    thread.setDaemon(true);
                    return thread;
                });
        this.warmer.allowCoreThreadTimeOut(true);
    }

    /**
     * Warms the cache for {@code workstreams}, as {@link #warm} does, but
     * waits no longer than {@code deadlineMs} for it. The warm runs on a
     * background thread and is not cancelled at the deadline: it goes on
     * filling the cache, so a later listing finds the branches this one could
     * not wait for.
     *
     * <p>When a warm started by another listing is still running, this one
     * waits for it first, within the same deadline, and then starts its own,
     * which asks GitHub only about what the first did not answer.</p>
     *
     * <p>A warm that ends with an exception counts as finished; the branches
     * it did not answer are reported as unknown, like those of a failed
     * lookup. An interrupted wait returns {@code false} at once.</p>
     *
     * @param handler     the GitHub client to query
     * @param workstreams the workstreams about to be reported
     * @param deadlineMs  the longest to wait, in milliseconds
     * @return {@code true} when the warm for {@code workstreams} finished
     *         within the deadline, {@code false} when the listing must be
     *         answered from a cache the warm is still filling
     */
    boolean warmWithin(GitHubProxyHandler handler, List<Workstream> workstreams, long deadlineMs) {
        long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, deadlineMs));
        List<Workstream> listed = List.copyOf(workstreams);
        while (true) {
            Future<?> running;
            boolean started;
            synchronized (this) {
                started = inFlight == null || inFlight.isDone();
                if (started) inFlight = warmer.submit(() -> warm(handler, listed));
                running = inFlight;
            }
            try {
                running.get(Math.max(0L, until - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (ExecutionException e) {
                // The warm failed part way; what it answered is in the cache.
            } catch (TimeoutException e) {
                return false;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            if (started) return true;
        }
    }

    /**
     * Makes {@link #pullRequests} answer for as many of {@code workstreams} as
     * the lookup budget allows: refreshes the page of every repository they
     * live on whose page is missing or stale, then looks up, within
     * {@link #MAX_BRANCH_LOOKUPS_PER_WARM}, each branch whose page is not the
     * whole repository and no branch lookup answers alongside that page. Entries that have
     * outlived their lifetime are discarded first.
     *
     * <p>Once a branch lookup on a repository fails, no other branch of that
     * repository is looked up in the same call; those branches stay unknown
     * until a later listing. When GitHub is unreachable every lookup would
     * otherwise wait out its own timeout, one after another, on the listing's
     * request path, so an outage costs one failed lookup per repository rather
     * than one per branch.</p>
     *
     * <p>The branch lookups run one after another and together can outlast
     * {@link #REPOSITORY_TTL_MS}. A page that went stale while they ran is
     * fetched again before returning, so the listing that follows is answered
     * rather than reporting every branch as unknown, unless GitHub already
     * failed a request for that repository during this call, in which case it
     * is not asked again until a later listing. The new page supersedes
     * the old one, and a lookup taken against the old page answers alongside
     * it only while it still {@link RepositoryPage#reachesBack reaches back}
     * to that lookup.</p>
     *
     * @param handler     the GitHub client to query
     * @param workstreams the workstreams about to be reported
     */
    void warm(GitHubProxyHandler handler, List<Workstream> workstreams) {
        evictStale();
        Set<String> repositoryNames = new LinkedHashSet<>();
        for (Workstream ws : workstreams) {
            String ownerRepo = GitHubProxyHandler.extractOwnerRepo(ws.getRepoUrl());
            if (ownerRepo != null) repositoryNames.add(ownerRepo);
        }
        refreshPages(handler, repositoryNames);
        Set<String> unreachable = lookUpBranches(handler, workstreams);

        Set<String> expired = new LinkedHashSet<>();
        long now = clock.getAsLong();
        for (String ownerRepo : repositoryNames) {
            if (unreachable.contains(ownerRepo)) continue;
            RepositoryPage page = repositories.get(ownerRepo);
            if (page != null && !page.fresh(now)) expired.add(ownerRepo);
        }
        refreshPages(handler, expired);
    }

    /**
     * Fetches the page of every repository in {@code repositoryNames} whose
     * page is missing or stale. A page requested earlier than the one the
     * cache holds never replaces it.
     *
     * @param handler         the GitHub client to query
     * @param repositoryNames the {@code owner/repo} names to refresh
     */
    private void refreshPages(GitHubProxyHandler handler, Set<String> repositoryNames) {
        for (String ownerRepo : repositoryNames) {
            RepositoryPage existing = repositories.get(ownerRepo);
            if (existing != null && existing.fresh(clock.getAsLong())) continue;
            refreshPage(handler, ownerRepo);
        }
    }

    /**
     * Fetches the page of {@code ownerRepo} and keeps it unless the cache
     * already holds a page requested later.
     *
     * @param handler   the GitHub client to query
     * @param ownerRepo the {@code owner/repo} to list
     * @return {@code true} when GitHub answered, {@code false} when the fetch failed
     */
    private boolean refreshPage(GitHubProxyHandler handler, String ownerRepo) {
        long requestedAt = clock.getAsLong();
        long order = requestOrder.incrementAndGet();
        RepositoryPage page = RepositoryPage.of(ownerRepo,
                handler.listPullRequestsByRepo(ownerRepo), requestedAt, order);
        if (page == null) return false;
        repositories.merge(ownerRepo, page, (held, fetched) -> fetched.replacing(held));
        return true;
    }

    /**
     * Issues the head-filtered branch lookups {@link #warm} needs, within
     * {@link #MAX_BRANCH_LOOKUPS_PER_WARM}, stopping on a repository after its
     * first failed lookup.
     *
     * <p>A page the cache holds that has gone stale since the lookups began is
     * fetched again before the next of its branches is considered, so the
     * branches after it are still looked up rather than skipped as though its
     * refresh had failed. A failed re-fetch stops that repository like a failed
     * branch lookup does.</p>
     *
     * @param handler     the GitHub client to query
     * @param workstreams the workstreams about to be reported
     * @return the {@code owner/repo} names on which a lookup or re-fetch failed
     */
    private Set<String> lookUpBranches(GitHubProxyHandler handler, List<Workstream> workstreams) {
        int budget = MAX_BRANCH_LOOKUPS_PER_WARM;
        Set<String> unreachable = new HashSet<>();
        for (Workstream ws : workstreams) {
            if (budget <= 0) break;
            String ownerRepo = GitHubProxyHandler.extractOwnerRepo(ws.getRepoUrl());
            String branch = ws.getDefaultBranch();
            if (ownerRepo == null || unreachable.contains(ownerRepo)) continue;
            RepositoryPage current = repositories.get(ownerRepo);
            if (current != null && !current.fresh(clock.getAsLong()) && !refreshPage(handler, ownerRepo)) {
                unreachable.add(ownerRepo);
                continue;
            }
            if (!needsBranchLookup(ownerRepo, branch)) continue;
            budget--;
            RepositoryPage page = repositories.get(ownerRepo);
            if (page == null) continue;
            Instant coveredSince = page.newestUpdate();
            long requestedAt = clock.getAsLong();
            long order = requestOrder.incrementAndGet();
            List<PullRequest> found = handler.listPullRequestsForBranch(ownerRepo, branch);
            if (found == null) {
                unreachable.add(ownerRepo);
                continue;
            }
            List<JsonNode> pullRequests = new ArrayList<>();
            for (PullRequest pr : found) pullRequests.add(pr.json());
            BranchLookup lookup = new BranchLookup(List.copyOf(pullRequests), coveredSince,
                    requestedAt, order);
            branches.merge(new BranchKey(ownerRepo, branch), lookup, (held, fetched) -> fetched.replacing(held));
        }
        return unreachable;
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
        long now = clock.getAsLong();
        if (page == null || !page.fresh(now)) return null;
        List<JsonNode> listed = page.byBranch().getOrDefault(branch, List.of());
        if (page.complete()) return listed;
        BranchLookup lookup = branches.get(new BranchKey(ownerRepo, branch));
        return lookup != null && lookup.answersWith(page, now) ? lookup.after(listed) : null;
    }

    /**
     * Returns how many head-filtered branch lookups the cache currently holds,
     * fresh or not.
     *
     * @return the number of cached branch lookups
     */
    int branchLookupCount() {
        return branches.size();
    }

    /**
     * Returns how many repository pages the cache currently holds, fresh or not.
     *
     * @return the number of cached repository pages
     */
    int repositoryPageCount() {
        return repositories.size();
    }

    /**
     * Discards every repository page and branch lookup that has outlived its
     * lifetime. A stale entry is never consulted, so dropping it changes no
     * answer; it only stops the maps from growing with every repository and
     * branch ever listed.
     */
    private void evictStale() {
        long now = clock.getAsLong();
        repositories.values().removeIf(page -> !page.fresh(now));
        branches.values().removeIf(lookup -> !lookup.fresh(now));
    }

    /**
     * Returns whether {@link #warm} must ask GitHub about {@code branch}
     * directly: its repository page is present and fresh but does not hold
     * the whole repository, and no branch lookup
     * {@link BranchLookup#answersWith answers} it alongside that page. A missing or stale page means its refresh just failed (the
     * eviction at the start of {@link #warm} removes a stale page before the
     * refresh), so GitHub is not asked again branch by branch.
     *
     * @param ownerRepo the {@code owner/repo} the branch lives on, or {@code null}
     * @param branch    the head branch, or {@code null}
     * @return {@code true} when a head-filtered lookup is needed
     */
    private boolean needsBranchLookup(String ownerRepo, String branch) {
        if (ownerRepo == null || branch == null || branch.isEmpty()) return false;
        RepositoryPage page = repositories.get(ownerRepo);
        long now = clock.getAsLong();
        if (page == null || !page.fresh(now)) return false;
        if (page.complete()) return false;
        BranchLookup lookup = branches.get(new BranchKey(ownerRepo, branch));
        return lookup == null || !lookup.answersWith(page, now);
    }
}
