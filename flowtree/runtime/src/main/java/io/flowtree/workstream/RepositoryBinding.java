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

package io.flowtree.workstream;

import io.flowtree.git.RepositoryUrl;
import io.flowtree.github.CiTrigger;
import io.flowtree.github.GitHubProxyHandler;
import io.flowtree.github.PullRequest;
import io.flowtree.jobs.CodingAgentJob;
import org.almostrealism.io.ConsoleFeatures;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.StringJoiner;
import java.util.function.BiFunction;

/**
 * The set of git repositories a {@link Workstream} is bound to: the primary
 * repository it tracks and checks out, plus any dependent repositories cloned
 * alongside it as siblings.
 *
 * <p>This is a cohesive collaborator extracted from {@link Workstream} so the
 * repository-identity predicates live with the state they read. Every
 * comparison is by repository <em>identity</em> rather than string equality
 * (see {@link RepositoryUrl#isSameRepository(RepositoryUrl)}), so a caller
 * naming a repository in a different but equivalent form — SSH instead of
 * HTTPS, or without the {@code .git} suffix — still matches the binding that
 * tracks it. {@link Workstream} holds one of these and delegates its
 * {@code repoUrl}/{@code dependentRepos} accessors and the {@code matchesRepo}
 * / {@code dependsOnRepo} predicates to it, so the public API is unchanged.</p>
 *
 * @author Michael Murray
 * @see Workstream
 */
final class RepositoryBinding implements ConsoleFeatures {

    /** Git remote URL of the primary repository; when set the job clones it before starting work. */
    private String repoUrl;

    /** Additional repository URLs to clone alongside the primary repo. */
    private List<String> dependentRepos;

    /** CI started on the primary repository when a review loop settles; see {@link #getSettledCiTrigger()}. */
    private CiTrigger settledCiTrigger;

    /**
     * Returns the primary git repository URL for automatic checkout.
     *
     * @return the repository URL, or {@code null} when unset
     */
    String getRepoUrl() {
        return repoUrl;
    }

    /**
     * Sets the primary git repository URL for automatic checkout.
     *
     * @param repoUrl the git clone URL (e.g., "https://github.com/owner/repo.git")
     */
    void setRepoUrl(String repoUrl) {
        this.repoUrl = repoUrl;
    }

    /**
     * Returns the GitHub {@code owner/repo} slug of the primary repository; see
     * {@link RepositoryUrl#getGitHubSlug()}.
     *
     * @return the slug, or {@code null} when the repository is unset or is not
     *         hosted on {@code github.com}
     */
    String getGitHubSlug() {
        return new RepositoryUrl(repoUrl).getGitHubSlug();
    }

    /**
     * Lists the open pull requests of {@code branch} in the primary repository
     * and in every dependent repository, since a workstream's branch is carried
     * into each of them.
     *
     * <p>The answer is all or nothing: when any repository cannot be checked
     * (it is not a GitHub repository, its pull requests cannot be listed, the
     * listing fills a whole {@link GitHubProxyHandler#PULL_REQUEST_PAGE_SIZE page}
     * and so may have left an open one on a later page, or a listed pull
     * request's state cannot be read) the result is {@code null},
     * never a partial list that would read as "nothing else open".</p>
     *
     * @param branch       the branch whose pull requests to list
     * @param pullRequests lists the pull requests of {@code (owner/repo, branch)},
     *                     as {@link GitHubProxyHandler#listPullRequestsForBranch}
     *                     does, returning {@code null} when GitHub could not be asked
     * @return the open pull requests, empty when every repository is known to
     *         have none, or {@code null} when any repository could not be checked
     */
    List<PullRequest> openPullRequests(String branch,
                                       BiFunction<String, String, List<PullRequest>> pullRequests) {
        if (branch == null || branch.isEmpty() || repoUrl == null) return null;
        List<PullRequest> open = new ArrayList<>();
        for (String repository : checkouts(null)) {
            String ownerRepo = new RepositoryUrl(repository).getGitHubSlug();
            if (ownerRepo == null) return null;
            List<PullRequest> listed = pullRequests.apply(ownerRepo, branch);
            if (listed == null || listed.size() >= GitHubProxyHandler.PULL_REQUEST_PAGE_SIZE) return null;
            for (PullRequest pr : listed) {
                if (!pr.hasReadableState()) return null;
                if (pr.isOpen()) open.add(pr);
            }
        }
        return open;
    }

    /**
     * Determines whether the primary repository is the one named by
     * {@code repoUrl}, comparing by repository identity.
     *
     * @param repoUrl the repository URL to test; may be {@code null}
     * @return {@code true} when both name the same repository; {@code false}
     *         when either side is absent
     */
    boolean matchesRepo(String repoUrl) {
        return new RepositoryUrl(this.repoUrl).isSameRepository(new RepositoryUrl(repoUrl));
    }

    /**
     * Returns the dependent repository URLs cloned as siblings of the primary
     * repo, or {@code null} when none are configured.
     *
     * @return the dependent repository URLs, or {@code null}
     */
    List<String> getDependentRepos() {
        return dependentRepos;
    }

    /**
     * Sets the dependent repository URLs.
     *
     * @param dependentRepos list of git clone URLs for dependent repos
     */
    void setDependentRepos(List<String> dependentRepos) {
        this.dependentRepos = dependentRepos;
    }

    /**
     * Determines whether any dependent repository is the one named by
     * {@code repoUrl}, comparing by repository identity.
     *
     * <p>This is how a workstream whose primary repo is a downstream
     * repository recognises a registration for one of the repositories it
     * builds on: the shared branch is covered by this workstream rather than
     * by a duplicate registered for the dependency.</p>
     *
     * @param repoUrl the repository URL to test; may be {@code null}
     * @return {@code true} when some dependent repository names the same
     *         repository as {@code repoUrl}; {@code false} when the list is
     *         empty or {@code repoUrl} is absent
     */
    boolean dependsOnRepo(String repoUrl) {
        return dependentNamed(repoUrl) != null;
    }

    /**
     * Returns the entry of the dependent repositories that names the same
     * repository as {@code repoUrl}.
     *
     * @param repoUrl the repository URL to find; may be {@code null}
     * @return the listed URL, or {@code null} when no dependent repository is that one
     */
    private String dependentNamed(String repoUrl) {
        if (dependentRepos == null || repoUrl == null) return null;
        RepositoryUrl named = new RepositoryUrl(repoUrl);
        for (String dependent : dependentRepos) {
            if (new RepositoryUrl(dependent).isSameRepository(named)) return dependent;
        }
        return null;
    }

    /**
     * Returns the repository a request means by {@code repoUrl}, written as this
     * binding lists it, so every form of one repository's URL gives one answer.
     *
     * @param repoUrl the repository the request names; {@code null} or blank for
     *                the primary repository
     * @return the primary repository (which may be {@code null}), the dependent
     *         repository it names, or {@code repoUrl} itself, without surrounding
     *         blanks, when this binding lists no such repository
     */
    String repositoryNamed(String repoUrl) {
        if (repoUrl == null || repoUrl.isBlank() || matchesRepo(repoUrl)) return this.repoUrl;
        String dependent = dependentNamed(repoUrl);
        return dependent != null ? dependent : repoUrl.strip();
    }

    /**
     * Returns the repository a job on this binding checks out as its primary.
     *
     * @param primaryRepo the repository the job works in, or {@code null} for this binding's own
     * @return {@code primaryRepo} when given, otherwise the primary repository;
     *         {@code null} when neither is set
     */
    String primaryCheckout(String primaryRepo) {
        return primaryRepo != null && !primaryRepo.isEmpty() ? primaryRepo : repoUrl;
    }

    /**
     * Returns the repositories of this binding other than the one a job works
     * in, each listed once by repository identity: the checkouts beside it,
     * whose pull requests on the same branch are its companions. This binding's
     * own primary repository comes first when the job works in another one, so a
     * job that works in a dependent repository still checks out the repository
     * its workstream tracks.
     *
     * @param primaryRepo the repository the job works in, or {@code null} for this binding's own
     * @return the other repositories; never {@code null}
     */
    List<String> companions(String primaryRepo) {
        List<RepositoryUrl> listed = new ArrayList<>();
        listed.add(new RepositoryUrl(primaryCheckout(primaryRepo)));
        List<String> bound = new ArrayList<>();
        if (repoUrl != null) bound.add(repoUrl);
        if (dependentRepos != null) bound.addAll(dependentRepos);
        List<String> companions = new ArrayList<>();
        for (String repo : bound) {
            RepositoryUrl candidate = new RepositoryUrl(repo);
            if (listed.stream().anyMatch(candidate::isSameRepository)) continue;
            listed.add(candidate);
            companions.add(repo);
        }
        return companions;
    }

    /**
     * Returns the repositories a job on this binding checks out: its
     * {@link #primaryCheckout primary checkout}, when there is one, followed by
     * its {@link #companions}.
     *
     * @param primaryRepo the repository the job works in, or {@code null} for this binding's own
     * @return the checkouts, primary first; never {@code null}
     */
    List<String> checkouts(String primaryRepo) {
        List<String> checkouts = new ArrayList<>();
        String primary = primaryCheckout(primaryRepo);
        if (primary != null) checkouts.add(primary);
        checkouts.addAll(companions(primaryRepo));
        return checkouts;
    }

    /**
     * Configures a job factory to check out {@link #checkouts(String)}: the
     * primary checkout, when there is one, as the factory's repository and
     * the rest as its dependent repositories, replacing any it already had.
     *
     * @param factory     the job factory to configure
     * @param primaryRepo the repository the job works in, or {@code null} for this binding's own
     */
    void configureCheckouts(CodingAgentJob.Factory factory, String primaryRepo) {
        String primary = primaryCheckout(primaryRepo);
        if (primary != null) factory.setRepoUrl(primary);
        factory.setDependentRepos(companions(primaryRepo));
    }

    /**
     * Returns the CI started on each repository the workstream touches when its
     * review loop settles, or {@code null} for none.
     *
     * <p>A coding job that finishes successfully with nothing to commit is how
     * a review loop ends: each review that found something pushed a fix, which
     * started another validation and another review, until one found nothing.
     * That is when the expensive CI is worth running, so the controller starts
     * this trigger for the branch then. The trigger does nothing for a commit
     * that already has it, so the controller fires it on every such job
     * without tracking earlier ones. CI never depends on this: when the
     * controller is down the same CI can be started by hand.</p>
     *
     * <p>The trigger spec is repository-agnostic — {@code deployment:test}
     * starts the test run of whichever repository it targets — so the same
     * trigger applies to the primary repository and to each
     * {@link #getDependentRepos() dependent repository} that carries an open
     * pull request on the branch (see {@link #startSettledCi}). Each repository
     * gets its own invocation against its own head commit, so one review loop
     * that spans a downstream repository and a repository it builds on starts
     * the gating test run of both.</p>
     *
     * @return the trigger, or {@code null}
     */
    CiTrigger getSettledCiTrigger() {
        return settledCiTrigger;
    }

    /**
     * Sets the CI started on the primary repository when a review loop settles.
     *
     * @param settledCiTrigger the trigger, or {@code null} for none
     */
    void setSettledCiTrigger(CiTrigger settledCiTrigger) {
        this.settledCiTrigger = settledCiTrigger;
    }

    /**
     * Starts the {@link #getSettledCiTrigger() settled CI} for {@code branch} of
     * the primary repository and of every dependent repository that carries an
     * open pull request on the branch, when there is a trigger.
     *
     * <p>Does nothing for the base branch, which has its own CI on every push
     * and no review loop, and nothing when the primary repository is not on
     * GitHub or no token is configured for a repository's organisation.</p>
     *
     * <p>A dependent repository is only triggered when it has an open pull
     * request on the branch: a review loop that touched only the primary
     * repository leaves the dependents without a companion pull request, and a
     * test run on a repository whose branch gates nothing would be wasted. The
     * primary repository is not gated this way — by the time its review loop
     * settles it has the pull request the loop ran on. Each dependent is
     * resolved against its own organisation token, since a downstream
     * repository and the repository it builds on commonly live in different
     * organisations.</p>
     *
     * <p>The primary repository builds on its dependents, so its run is keyed
     * on their heads too (see {@link CiTrigger#start(GitHubProxyHandler, String,
     * String, String, String)}): when only a companion branch moved since the
     * primary's last run, the primary is tested again against the new
     * companion revision, while a repeat for the same pair still starts
     * nothing. Each dependent is tested alone. When a configured dependent is
     * not a GitHub repository URL, when its pull requests cannot be listed (no
     * token, or GitHub unreachable), or when the head of a
     * companion pull request cannot be read, nothing is started and the outcome
     * is {@link CiTrigger.Outcome#FAILED}: keying the primary on the companions
     * it could read would let an earlier run against a different companion
     * revision count as {@link CiTrigger.Outcome#ALREADY_STARTED}. Only a
     * successful listing with no open pull request leaves a dependent out.</p>
     *
     * <p>A job that worked in another repository than the primary settles only
     * that repository, whether or not the primary has an open pull request, so
     * when {@code settledRepo} names one, dependent or not, its run alone is
     * started. The primary's own review loop has not settled then: its run
     * starts when that loop settles, keyed on the companion heads as they are
     * at that time.</p>
     *
     * <p>When {@code expectedHead} is given, it is a commit of the repository
     * that settled, and that repository's run starts only while its head is
     * still that commit; when a newer commit replaced it, nothing is started in
     * any repository and the outcome is {@link CiTrigger.Outcome#SUPERSEDED}.</p>
     *
     * @param github       the GitHub operations, holding the per-organisation tokens
     * @param githubOrg    the primary repository's organisation whose token to
     *                     use; {@code null} to derive it from the repository URL
     * @param baseBranch   the workstream's base branch; {@code null} for {@code master}
     * @param branch       the branch whose review loop settled
     * @param settledRepo  the repository whose review settled ({@link #repositoryNamed});
     *                     {@code null} for the primary
     * @param expectedHead the head commit of the settled repository the loop settled
     *                     on, or {@code null} to start CI for whatever the head is
     * @return the settled repository's outcome, or {@code null} when nothing was
     *         attempted for it; the other repositories' outcomes are logged
     */
    CiTrigger.Outcome startSettledCi(GitHubProxyHandler github, String githubOrg, String baseBranch,
                                     String branch, String settledRepo, String expectedHead) {
        if (settledCiTrigger == null || branch == null || branch.isEmpty()
                || branch.equals(baseBranch != null ? baseBranch : "master")) {
            return null;
        }
        String settled = repositoryNamed(settledRepo);
        if (!Objects.equals(settled, repoUrl)) {
            return startSettledCiForRepo(github, settled, null, branch, null, expectedHead);
        }
        List<String> open = new ArrayList<>();
        StringJoiner heads = new StringJoiner(",");
        for (String dependent : companions(null)) {
            String ownerRepo = new RepositoryUrl(dependent).getGitHubSlug();
            if (ownerRepo == null) {
                warn("Settled CI " + settledCiTrigger.spec() + " for " + branch
                        + " not started: the dependent repository " + dependent
                        + " is not a GitHub repository whose pull requests can be read");
                return CiTrigger.Outcome.FAILED;
            }
            List<PullRequest> prs = github.listPullRequestsForBranch(ownerRepo, branch);
            if (prs == null) {
                warn("Settled CI " + settledCiTrigger.spec() + " for " + branch
                        + " not started: the pull requests of " + ownerRepo + " could not be read");
                return CiTrigger.Outcome.FAILED;
            }
            PullRequest pr = prs.stream().filter(PullRequest::isOpen).findFirst().orElse(null);
            if (pr == null) continue;
            if (pr.headSha() == null) {
                warn("Settled CI " + settledCiTrigger.spec() + " for " + branch
                        + " not started: the head of the companion pull request in "
                        + ownerRepo + " could not be read");
                return CiTrigger.Outcome.FAILED;
            }
            open.add(dependent);
            heads.add(ownerRepo + "@" + pr.headSha());
        }
        CiTrigger.Outcome primary = startSettledCiForRepo(github, repoUrl, githubOrg, branch,
                heads.length() == 0 ? null : heads.toString(), expectedHead);
        if (primary == CiTrigger.Outcome.SUPERSEDED) return primary;
        for (String dependent : open) {
            startSettledCiForRepo(github, dependent, null, branch, null, null);
        }
        return primary;
    }

    /**
     * Starts the settled CI for {@code branch} of one repository, resolving its
     * organisation token.
     *
     * @param github     the GitHub operations, holding the per-organisation tokens
     * @param repoUrl    the repository to start CI for
     * @param githubOrg  the organisation whose token to use; {@code null} to
     *                   derive it from {@code repoUrl}
     * @param branch     the branch whose review loop settled
     * @param companions the companion heads the run is tested against, as
     *                   {@link CiTrigger#start(GitHubProxyHandler, String, String, String, String)}
     *                   takes them; {@code null} when tested alone
     * @param expectedHead the head commit the run is for, or {@code null} for
     *                   whatever the head is
     * @return the outcome, or {@code null} when the repository is not on GitHub
     *         or no token is configured for its organisation
     */
    private CiTrigger.Outcome startSettledCiForRepo(GitHubProxyHandler github, String repoUrl,
                                                    String githubOrg, String branch, String companions,
                                                    String expectedHead) {
        String ownerRepo = new RepositoryUrl(repoUrl).getGitHubSlug();
        if (ownerRepo == null) {
            return null;
        }
        String org = githubOrg != null && !githubOrg.isEmpty()
                ? githubOrg : GitHubProxyHandler.extractOrgFromRepoUrl(repoUrl);
        String token = github.resolveGithubToken(org);
        if (token == null) {
            warn("Settled CI " + settledCiTrigger.spec() + " for " + ownerRepo + " " + branch
                    + " not started: no GitHub token is configured for " + org);
            return null;
        }
        return settledCiTrigger.start(github, ownerRepo, branch, companions, expectedHead, token);
    }
}
