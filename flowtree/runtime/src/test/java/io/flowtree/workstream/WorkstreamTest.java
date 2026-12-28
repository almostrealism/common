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

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.flowtree.github.CiTrigger;
import io.flowtree.github.GitHubProxyHandler;
import io.flowtree.jobs.PullRequest;
import org.almostrealism.io.Console;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Verifies the repository-identity predicates {@link Workstream} delegates to
 * {@link RepositoryBinding}: {@code dependsOnRepo} (new) alongside the existing
 * {@code matchesRepo}. Normalisation of the many git URL spellings is covered
 * by {@code GitOperationsTest}; these tests pin the workstream-level contract.
 */
public class WorkstreamTest extends TestSuiteBase {

    /** Builds a workstream naming {@code repoUrl} as its primary repo. */
    private static Workstream workstreamOn(String repoUrl) {
        Workstream ws = new Workstream(null, "#w-test");
        ws.setDefaultBranch("feature/shared");
        ws.setRepoUrl(repoUrl);
        return ws;
    }

    /**
     * A workstream depends on a repository it lists among its dependent repos,
     * and the comparison is by repository identity — an HTTPS/{@code .git}
     * spelling in the list matches an SSH query.
     */
    @Test(timeout = 10000)
    public void testDependsOnRepoMatchesByIdentity() {
        Workstream ws = workstreamOn("git@github.com:almostrealism/downstream-app.git");
        ws.setDependentRepos(List.of("https://github.com/almostrealism/common.git"));

        assertTrue("a dependent repo matches across URL spellings",
                ws.dependsOnRepo("git@github.com:almostrealism/common.git"));
        assertTrue("identical spelling matches too",
                ws.dependsOnRepo("https://github.com/almostrealism/common.git"));
        assertFalse("the primary repo is not a dependent repo",
                ws.dependsOnRepo("git@github.com:almostrealism/downstream-app.git"));
        assertFalse("an unlisted repo does not match",
                ws.dependsOnRepo("git@github.com:almostrealism/other.git"));
    }

    /**
     * A workstream with no dependent repos — null, empty, or queried with a
     * null/empty repo — never reports a dependency.
     */
    @Test(timeout = 10000)
    public void testDependsOnRepoHandlesAbsentInputs() {
        Workstream none = workstreamOn("git@github.com:almostrealism/downstream-app.git");
        assertFalse("a null dependentRepos list is no dependency",
                none.dependsOnRepo("git@github.com:almostrealism/common.git"));

        none.setDependentRepos(List.of());
        assertFalse("an empty dependentRepos list is no dependency",
                none.dependsOnRepo("git@github.com:almostrealism/common.git"));

        Workstream ws = workstreamOn("git@github.com:almostrealism/downstream-app.git");
        ws.setDependentRepos(List.of("git@github.com:almostrealism/common.git"));
        assertFalse("a null query repo matches nothing", ws.dependsOnRepo(null));
        assertFalse("an empty query repo matches nothing", ws.dependsOnRepo(""));
    }

    /**
     * {@code matchesRepo} and {@code dependsOnRepo} are independent: the primary
     * repo matches the former and the dependents match the latter, never
     * crossing over.
     */
    @Test(timeout = 10000)
    public void testMatchesRepoAndDependsOnRepoAreDistinct() {
        Workstream ws = workstreamOn("git@github.com:almostrealism/downstream-app.git");
        ws.setDependentRepos(List.of("git@github.com:almostrealism/common.git"));

        assertTrue(ws.matchesRepo("git@github.com:almostrealism/downstream-app.git"));
        assertFalse(ws.matchesRepo("git@github.com:almostrealism/common.git"));

        assertTrue(ws.dependsOnRepo("git@github.com:almostrealism/common.git"));
        assertFalse(ws.dependsOnRepo("git@github.com:almostrealism/downstream-app.git"));
    }

    /**
     * {@code startSettledCi} gates before touching GitHub: it does nothing when
     * no trigger is configured and nothing for the base branch (which has its
     * own CI on every push), but for a feature branch it reaches the configured
     * trigger — which, pointed at an unreachable API, reports {@code FAILED}
     * rather than being skipped. That distinguishes the branch guard (null)
     * from the trigger actually running (not null).
     */
    @Test(timeout = 15000)
    public void testStartSettledCiGatesOnTriggerAndBranch() {
        // A closed loopback port makes every GitHub read fail fast, so a trigger
        // that is reached reports FAILED without a fake server standing in.
        GitHubProxyHandler github = new GitHubProxyHandler(Map.of("almostrealism", "tok"),
                "http://127.0.0.1:1");
        Workstream ws = workstreamOn("https://github.com/almostrealism/common.git");
        ws.setBaseBranch("master");

        assertNull("no trigger, nothing to start",
                ws.startSettledCi(github, "feature/shared", null, null));

        ws.setSettledCiTrigger(CiTrigger.parse("deployment:test"));
        assertNull("the base branch has its own CI and no review loop",
                ws.startSettledCi(github, "master", null, null));
        assertEquals(CiTrigger.Outcome.FAILED, ws.startSettledCi(github, "feature/shared", null, null));

        GitHubProxyHandler tokenless = new GitHubProxyHandler(Map.of(), "http://127.0.0.1:1");
        assertNull("no org token, nothing to start",
                ws.startSettledCi(tokenless, "feature/shared", null, null));
    }

    /**
     * When no organisation token is configured the skipped trigger is reported
     * with the detail that lets an operator fix it: the trigger spec, the
     * repository, the branch, and the organisation whose token is missing.
     */
    @Test(timeout = 15000)
    public void testMissingTokenIsReportedWithDetail() {
        GitHubProxyHandler tokenless = new GitHubProxyHandler(Map.of(), "http://127.0.0.1:1");
        Workstream ws = workstreamOn("https://github.com/almostrealism/common.git");
        ws.setBaseBranch("master");
        ws.setSettledCiTrigger(CiTrigger.parse("deployment:test"));

        List<String> messages = new ArrayList<>();
        Consumer<String> listener = msg -> {
            if (msg != null) messages.add(msg);
        };
        Console.root().addListener(listener);
        try {
            assertNull(ws.startSettledCi(tokenless, "feature/shared", null, null));
        } finally {
            Console.root().removeListener(listener);
        }

        boolean reported = false;
        for (String line : messages) {
            if (line.contains("deployment:test") && line.contains("almostrealism/common")
                    && line.contains("feature/shared") && line.contains("no GitHub token")
                    && line.contains("configured for almostrealism")) {
                reported = true;
                break;
            }
        }
        assertTrue("the missing-token warning names trigger, repo, branch and org; saw " + messages,
                reported);
    }

    /**
     * When the review loop settles, a dependent repository that carries an open
     * pull request on the branch has its own test run started, alongside the
     * primary repository's. This is the downstream-plus-dependency case: a
     * workstream whose primary repo is a downstream repository lists the
     * repository it builds on as a dependent, and the settled job must start
     * the gating test run on both companion pull requests, not only the
     * primary's.
     */
    @Test(timeout = 15000)
    public void testSettledCiStartsDependentRepoWithOpenPr() {
        RecordingGitHub github = new RecordingGitHub();
        github.openPrRepos.add("almostrealism/common");
        Workstream ws = workstreamOn("https://github.com/almostrealism/downstream-app.git");
        ws.setBaseBranch("master");
        ws.setSettledCiTrigger(CiTrigger.parse("deployment:test"));
        ws.setDependentRepos(List.of("https://github.com/almostrealism/common.git"));

        assertEquals(CiTrigger.Outcome.STARTED, ws.startSettledCi(github, "feature/shared", null, null));
        assertTrue("the primary repo gets its test deployment",
                github.deployed.contains("almostrealism/downstream-app"));
        assertTrue("the dependent repo with an open PR gets its own test deployment",
                github.deployed.contains("almostrealism/common"));
    }

    /**
     * A dependent repository with no open pull request on the branch is not
     * triggered: the branch's work did not open a companion pull request there,
     * so a test run would gate nothing. The primary repository is still started.
     */
    @Test(timeout = 15000)
    public void testSettledCiSkipsDependentRepoWithoutOpenPr() {
        RecordingGitHub github = new RecordingGitHub();
        Workstream ws = workstreamOn("https://github.com/almostrealism/downstream-app.git");
        ws.setBaseBranch("master");
        ws.setSettledCiTrigger(CiTrigger.parse("deployment:test"));
        ws.setDependentRepos(List.of("https://github.com/almostrealism/common.git"));

        assertEquals(CiTrigger.Outcome.STARTED, ws.startSettledCi(github, "feature/shared", null, null));
        assertTrue("the primary repo is still deployed",
                github.deployed.contains("almostrealism/downstream-app"));
        assertFalse("a dependent repo with no open PR on the branch is not deployed",
                github.deployed.contains("almostrealism/common"));
    }

    /**
     * The primary repository builds on its dependents, so its test deployment is
     * keyed on the heads of the companion pull requests: when only a companion
     * branch moves, the primary's unchanged head is tested again against the new
     * companion revision. Each dependent is deployed with no companion key.
     */
    @Test(timeout = 15000)
    public void testSettledCiKeysPrimaryOnCompanionHeads() {
        RecordingGitHub github = new RecordingGitHub();
        github.openPrRepos.add("almostrealism/common");
        github.prHead = "c0ffee";
        Workstream ws = workstreamOn("https://github.com/acme/app.git");
        ws.setBaseBranch("master");
        ws.setSettledCiTrigger(CiTrigger.parse("deployment:test"));
        ws.setDependentRepos(List.of("https://github.com/almostrealism/common.git"));

        assertEquals(CiTrigger.Outcome.STARTED, ws.startSettledCi(github, "feature/shared", null, null));
        assertEquals("deploy:almostrealism/common@c0ffee", github.tasks.get("acme/app"));
        assertTrue("the dependent is deployed", github.deployed.contains("almostrealism/common"));
        assertNull("the dependent is tested alone", github.tasks.get("almostrealism/common"));
    }

    /**
     * When the head of a companion pull request cannot be read, the settlement
     * fails closed: nothing is deployed, neither the primary nor the dependent,
     * because a primary keyed without that companion could match an earlier
     * deployment made against a different companion revision.
     */
    @Test(timeout = 15000)
    public void testSettledCiFailsWhenCompanionHeadIsUnreadable() {
        RecordingGitHub github = new RecordingGitHub();
        github.openPrRepos.add("almostrealism/common");
        github.prHead = null;
        Workstream ws = workstreamOn("https://github.com/acme/app.git");
        ws.setBaseBranch("master");
        ws.setSettledCiTrigger(CiTrigger.parse("deployment:test"));
        ws.setDependentRepos(List.of("https://github.com/almostrealism/common.git"));

        assertEquals(CiTrigger.Outcome.FAILED, ws.startSettledCi(github, "feature/shared", null, null));
        assertTrue("nothing is deployed", github.deployed.isEmpty());
    }

    /**
     * A configured dependent that is not a GitHub repository URL fails the
     * settlement closed rather than being dropped: its pull requests cannot be
     * read, so a primary keyed without it could match an earlier deployment, and
     * neither the primary nor the readable dependent is deployed.
     */
    @Test(timeout = 15000)
    public void testSettledCiFailsWhenDependentIsNotOnGitHub() {
        RecordingGitHub github = new RecordingGitHub();
        github.openPrRepos.add("almostrealism/common");
        Workstream ws = workstreamOn("https://github.com/acme/app.git");
        ws.setBaseBranch("master");
        ws.setSettledCiTrigger(CiTrigger.parse("deployment:test"));
        ws.setDependentRepos(List.of("https://github.com/almostrealism/common.git",
                "https://example.com/acme/lib.git"));

        assertEquals(CiTrigger.Outcome.FAILED, ws.startSettledCi(github, "feature/shared", null, null));
        assertTrue("nothing is deployed", github.deployed.isEmpty());
    }

    /**
     * When a dependent's pull requests cannot be listed at all (no token, or
     * GitHub unreachable), the settlement fails closed rather than treating the
     * dependent as having no companion pull request: a primary keyed without it
     * could match an earlier deployment made against an older companion revision.
     */
    @Test(timeout = 15000)
    public void testSettledCiFailsWhenCompanionLookupFails() {
        RecordingGitHub github = new RecordingGitHub();
        github.openPrRepos.add("almostrealism/common");
        github.prLookupFails = true;
        Workstream ws = workstreamOn("https://github.com/acme/app.git");
        ws.setBaseBranch("master");
        ws.setSettledCiTrigger(CiTrigger.parse("deployment:test"));
        ws.setDependentRepos(List.of("https://github.com/almostrealism/common.git"));

        assertEquals(CiTrigger.Outcome.FAILED, ws.startSettledCi(github, "feature/shared", null, null));
        assertTrue("nothing is deployed", github.deployed.isEmpty());
    }

    /**
     * A dependent whose only pull request on the branch is closed is left out,
     * like one with none: the primary is deployed with no companion key and the
     * dependent is not deployed.
     */
    @Test(timeout = 15000)
    public void testSettledCiIgnoresClosedCompanionPullRequest() {
        RecordingGitHub github = new RecordingGitHub();
        github.openPrRepos.add("almostrealism/common");
        github.prState = "closed";
        Workstream ws = workstreamOn("https://github.com/acme/app.git");
        ws.setBaseBranch("master");
        ws.setSettledCiTrigger(CiTrigger.parse("deployment:test"));
        ws.setDependentRepos(List.of("https://github.com/almostrealism/common.git"));

        assertEquals(CiTrigger.Outcome.STARTED, ws.startSettledCi(github, "feature/shared", null, null));
        assertTrue("the primary is deployed", github.deployed.contains("acme/app"));
        assertNull("the primary is keyed on no companion", github.tasks.get("acme/app"));
        assertFalse("the dependent is not deployed", github.deployed.contains("almostrealism/common"));
    }

    /**
     * Every listing of a workstream's repositories names each repository once,
     * so one listed twice, or a primary repeated among the dependents, is
     * neither queried twice nor started as its own companion.
     */
    @Test(timeout = 10000)
    public void testRepeatedRepositoriesAreListedOnce() {
        Workstream ws = workstreamOn("git@github.com:acme/app.git");
        ws.setDependentRepos(List.of("https://github.com/acme/app.git", "https://github.com/acme/companion.git",
                "git@github.com:acme/companion.git"));
        assertEquals(List.of("https://github.com/acme/companion.git"), ws.companions(null));
        assertEquals(List.of("git@github.com:acme/app.git", "https://github.com/acme/companion.git"),
                ws.checkouts(null));
        assertEquals(List.of("git@github.com:acme/app.git"), ws.companions("git@github.com:acme/companion.git"));

        List<String> queries = new ArrayList<>();
        ws.openPullRequests((ownerRepo, branch) -> {
            queries.add(ownerRepo);
            return List.of();
        });
        assertEquals(List.of("acme/app", "acme/companion"), queries);
    }

    /**
     * {@link Workstream#openPullRequests} lists the open pull requests of its
     * branch across the primary and dependent repositories, querying each by
     * its GitHub slug, and answers {@code null} (never an empty list) when the
     * workstream has no branch or no GitHub primary repository, without asking
     * GitHub at all.
     */
    @Test(timeout = 10000)
    public void testOpenPullRequestsSpansRepositoriesAndRefusesUnknowns() {
        List<String> queries = new ArrayList<>();
        Workstream ws = workstreamOn("git@github.com:acme/app.git");
        ws.setDependentRepos(List.of("https://github.com/acme/companion.git"));
        List<PullRequest> open = ws.openPullRequests((ownerRepo, branch) -> {
            queries.add(ownerRepo + "@" + branch);
            String state = "acme/companion".equals(ownerRepo) ? "open" : "closed";
            return List.of(new PullRequest(JsonNodeFactory.instance.objectNode().put("state", state)));
        });
        assertEquals(List.of("acme/app@feature/shared", "acme/companion@feature/shared"), queries);
        assertEquals(1, open.size());
        assertTrue(open.get(0).isOpen());

        queries.clear();
        Workstream noBranch = workstreamOn("git@github.com:acme/app.git");
        noBranch.setDefaultBranch(null);
        assertNull(noBranch.openPullRequests((ownerRepo, branch) -> {
            queries.add(ownerRepo);
            return List.of();
        }));
        assertNull(workstreamOn(null).openPullRequests((ownerRepo, branch) -> {
            queries.add(ownerRepo);
            return List.of();
        }));
        assertTrue(queries.toString(), queries.isEmpty());
    }

    /**
     * A {@link GitHubProxyHandler} double that answers the reads a settled-CI
     * trigger makes from in-memory state: every organisation has a token, no
     * commit has a prior deployment, and the dependent repositories named in
     * {@link #openPrRepos} report a pull request in {@link #prState} (open by
     * default) while the rest report none. It records the
     * {@code owner/repo} of each deployment it is asked to create in
     * {@link #deployed}, so a test can assert which repositories were triggered.
     */
    private static final class RecordingGitHub extends GitHubProxyHandler {
        /** The {@code owner/repo} of every repository a deployment was created for. */
        private final Set<String> deployed = new HashSet<>();
        /** The {@code owner/repo} of each repository that reports a pull request on the branch. */
        private final Set<String> openPrRepos = new HashSet<>();
        /** The deployment task each repository was deployed with, by {@code owner/repo}. */
        private final Map<String, String> tasks = new HashMap<>();
        /** The head commit every reported pull request carries; {@code null} for none. */
        private String prHead = "feed42";
        /** The state the pull request of each repository in {@link #openPrRepos} reports. */
        private String prState = "open";
        /** Whether listing a repository's pull requests fails, as without a token or GitHub. */
        private boolean prLookupFails;

        /** Creates a double whose org token resolution and GitHub reads are stubbed. */
        RecordingGitHub() {
            super(Map.of("almostrealism", "tok"), "http://127.0.0.1:1");
        }

        @Override
        public String resolveGithubToken(String org) {
            return "tok";
        }

        @Override
        public String fetchHeadSha(String ownerRepo, String branch, String token) {
            return "sha-" + ownerRepo;
        }

        @Override
        public boolean hasDeployment(String ownerRepo, String sha, String environment, String task,
                                     String token) {
            return false;
        }

        @Override
        public boolean createDeployment(String ownerRepo, String ref, String environment, String task,
                                        String description, String token) {
            deployed.add(ownerRepo);
            tasks.put(ownerRepo, task);
            return true;
        }

        @Override
        public List<PullRequest> listPullRequestsForBranch(String ownerRepo, String branch) {
            if (prLookupFails) return null;
            if (!openPrRepos.contains(ownerRepo)) return List.of();
            ObjectNode json = JsonNodeFactory.instance.objectNode().put("state", prState);
            if (prHead != null) json.putObject("head").put("sha", prHead);
            return List.of(new PullRequest(json));
        }
    }
}
