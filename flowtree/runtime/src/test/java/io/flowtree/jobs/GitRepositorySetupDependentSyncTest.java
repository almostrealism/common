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

package io.flowtree.jobs;

import io.flowtree.git.GitOperations;
import io.flowtree.git.TransientGitException;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Verifies that {@link GitRepositorySetup#prepareDependentReposBranches()}
 * brings a dependent repo's branch up to date with its base branch before the
 * agent runs, never builds on a stale same-named branch whose content the base
 * already carries, never discards a commit the base lacks, and hands a
 * conflicting base-branch merge to the agent.
 *
 * <p>Each test uses real local git repositories so the exact commands the setup
 * issues are exercised. The dependent repo's pull-request state is injected via
 * {@link GitRepositorySetup#setBranchStateResolver}, so no network is touched.</p>
 */
public class GitRepositorySetupDependentSyncTest extends TestSuiteBase {

    /** Identity the job authors its git work under. */
    private static final String JOB_NAME = "Job Identity";

    /** Email the job authors its git work under. */
    private static final String JOB_EMAIL = "job-identity@example.com";

    /** The branch the job targets in both the primary and dependent repos. */
    private static final String TARGET = "feature/dependent-change";

    /** Clone URL whose repo name ("dep") matches the pre-seeded dependent clone. */
    private static final String DEP_URL = "https://example.com/dep.git";

    /** Temporary parent directory holding every repository for one test. */
    private Path root;

    /** The primary repo's working clone (the job's working directory). */
    private Path working;

    /** The bare repository standing in for the dependent repo's {@code origin}. */
    private Path depBare;

    /** The working clone of the dependent repo, cloned as a sibling of {@link #working}. */
    private Path depClone;

    /** A second clone of the dependent origin, used to advance {@code master} out of band. */
    private Path depPublisher;

    /**
     * Builds the primary repo clone, a dependent origin with a working clone
     * matching the dependent repo name, and an out-of-band publisher clone used
     * to advance the dependent origin's master.
     */
    @Before
    public void setUp() throws IOException, InterruptedException {
        root = Files.createTempDirectory("git-dep-sync");

        Path[] primary = seededOrigin("working");
        working = primary[1];

        Path[] dep = seededOrigin("dep");
        depBare = dep[0];
        depClone = dep[1];

        depPublisher = root.resolve("dep-publisher");
        git(root, "clone", "-q", depBare.toString(), depPublisher.toString());
        configureIdentity(depPublisher);
    }

    /** Recursively deletes the temporary repositories. */
    @After
    public void tearDown() throws IOException {
        if (root != null && Files.exists(root)) {
            try (Stream<Path> walk = Files.walk(root)) {
                walk.sorted(Comparator.reverseOrder())
                        .forEach(p -> { try { Files.delete(p); } catch (IOException ignored) { } });
            }
        }
    }

    /**
     * The incident the fix addresses in its benign form: a dependent branch that
     * is behind the base branch and whose pull request is still open is merged up
     * to date before the agent runs, so a consumer that builds against it sees the
     * base branch's latest content.
     */
    @Test(timeout = 90000)
    public void openBranchBehindBaseIsMergedUpToDate() throws IOException, InterruptedException {
        pushDependentBranchWithOwnCommit("dep-only.txt", "dependent change\n");
        advanceDependentMaster("from-base.txt", "base advanced\n");

        prepareDependent(PullRequestDetector.BranchPullRequestState.OPEN);

        Assert.assertEquals("must remain on the target branch",
                TARGET, currentBranch(depClone));
        Assert.assertTrue("base branch's new file must be present after the sync merge",
                Files.exists(depClone.resolve("from-base.txt")));
        Assert.assertTrue("the branch's own commit must be preserved",
                Files.exists(depClone.resolve("dep-only.txt")));
    }

    /**
     * A dependent branch whose same-named pull request has already merged (by a
     * merge commit) is not built on: it is an ancestor of the base, so the setup
     * fast-forwards it to the base and the agent starts from the base's content.
     * A file the base retired after the merge is not brought back by the stale
     * head.
     */
    @Test(timeout = 90000)
    public void mergedPullRequestBranchStartsFreshFromBase()
            throws IOException, InterruptedException {
        pushDependentBranchWithOwnCommit("dep-only.txt", "dependent change\n");
        landDependentBranchInBase("--no-ff", "dep-only.txt");
        advanceDependentMaster("from-base.txt", "base advanced\n");

        prepareDependent(PullRequestDetector.BranchPullRequestState.MERGED);

        Assert.assertEquals("must remain on the target branch",
                TARGET, currentBranch(depClone));
        Assert.assertEquals("branch must be reset to origin/master",
                git(depPublisher, "rev-parse", "origin/master").trim(),
                git(depClone, "rev-parse", "HEAD").trim());
        Assert.assertFalse("the stale branch must not bring back a file the base retired",
                Files.exists(depClone.resolve("dep-only.txt")));
        Assert.assertTrue("the base branch's content must be present",
                Files.exists(depClone.resolve("from-base.txt")));
    }

    /**
     * The regression this fix closes: a merged pull request whose remote head was
     * deleted (GitHub auto-deletes merged branches) but which survives as a stale
     * local branch in a reused dependent clone. No {@code origin/<target>} exists,
     * so the remote-head advance is skipped, yet the branch is still finished and
     * must be started fresh from the base rather than merged back to life. Before
     * the fix the staleness check was gated on the remote head existing, so this
     * branch had the base merged into its abandoned head instead of being reset.
     */
    @Test(timeout = 90000)
    public void mergedBranchWithDeletedRemoteHeadStartsFreshFromBase()
            throws IOException, InterruptedException {
        createLocalStaleBranchNoRemote("dep-only.txt", "dependent change\n");
        git(depClone, "push", "-q", "origin", TARGET + ":master");
        landDependentBranchInBase(null, "dep-only.txt");
        advanceDependentMaster("from-base.txt", "base advanced\n");

        prepareDependent(PullRequestDetector.BranchPullRequestState.MERGED);

        Assert.assertEquals("must remain on the target branch",
                TARGET, currentBranch(depClone));
        Assert.assertEquals("branch must be reset to origin/master",
                git(depPublisher, "rev-parse", "origin/master").trim(),
                git(depClone, "rev-parse", "HEAD").trim());
        Assert.assertFalse("the stale branch must not bring back a file the base retired",
                Files.exists(depClone.resolve("dep-only.txt")));
        Assert.assertTrue("the base branch's content must be present",
                Files.exists(depClone.resolve("from-base.txt")));
    }

    /**
     * A pull request closed without merging, whose change reached the base
     * through another one (here a squash of the same change), leaves a branch
     * that is not an ancestor of the base but whose every change is in it: the
     * agent starts from the base's content. Whether a branch is restarted is
     * decided by its content, never by its pull request's state; a branch that
     * holds a commit the base lacks is kept (see {@link DependentLeftoverBranchTest}).
     */
    @Test(timeout = 90000)
    public void closedPullRequestBranchStartsFreshFromBase()
            throws IOException, InterruptedException {
        pushDependentBranchWithOwnCommit("dep-only.txt", "dependent change\n");
        landDependentBranchInBase("--squash", "dep-only.txt");
        advanceDependentMaster("from-base.txt", "base advanced\n");

        prepareDependent(PullRequestDetector.BranchPullRequestState.CLOSED);

        Assert.assertFalse("the stale branch must not bring back a file the base retired",
                Files.exists(depClone.resolve("dep-only.txt")));
        Assert.assertTrue("the base branch's content must be present",
                Files.exists(depClone.resolve("from-base.txt")));
    }

    /**
     * A branch with no pull request that is behind the base branch, and whose
     * change the base already carries (squashed in), is started from the base.
     */
    @Test(timeout = 90000)
    public void noPullRequestBranchBehindBaseStartsFresh()
            throws IOException, InterruptedException {
        pushDependentBranchWithOwnCommit("dep-only.txt", "dependent change\n");
        landDependentBranchInBase("--squash", "dep-only.txt");
        advanceDependentMaster("from-base.txt", "base advanced\n");

        prepareDependent(PullRequestDetector.BranchPullRequestState.NONE);

        Assert.assertFalse("a branch behind the base with no PR must be restarted",
                Files.exists(depClone.resolve("dep-only.txt")));
    }

    /**
     * A branch with no pull request that is NOT behind the base (a branch a prior
     * job just created from the current base, whose companion pull request has
     * not opened yet) is reused, not discarded.
     */
    @Test(timeout = 90000)
    public void noPullRequestBranchNotBehindBaseIsReused()
            throws IOException, InterruptedException {
        pushDependentBranchWithOwnCommit("dep-only.txt", "dependent change\n");

        prepareDependent(PullRequestDetector.BranchPullRequestState.NONE);

        Assert.assertTrue("an up-to-date branch with no PR must be kept",
                Files.exists(depClone.resolve("dep-only.txt")));
    }

    /**
     * When the base-branch merge conflicts, the setup leaves it in progress for
     * the agent to resolve — exactly as a primary-repo conflict is handed to the
     * agent — rather than aborting and failing the job before the agent runs. It
     * records the conflict (the repo, its files, and the merged base commit) so
     * the agent can be told which repo and files conflict, and
     * {@link GitCommitHandler} can later produce the merge commit.
     */
    @Test(timeout = 90000)
    public void conflictingBaseMergeIsLeftInProgressForAgent() throws IOException, InterruptedException {
        // Both the branch and the base change README.md in incompatible ways.
        git(depClone, "checkout", "-q", "-b", TARGET, "origin/master");
        Files.writeString(depClone.resolve("README.md"), "branch side\n", StandardCharsets.UTF_8);
        git(depClone, "commit", "-q", "-am", "branch edits README");
        git(depClone, "push", "-q", "origin", TARGET);

        git(depPublisher, "pull", "-q", "origin", "master");
        Files.writeString(depPublisher.resolve("README.md"), "base side\n", StandardCharsets.UTF_8);
        git(depPublisher, "commit", "-q", "-am", "base edits README");
        git(depPublisher, "push", "-q", "origin", "master");

        GitRepositorySetup setup = newDependentSetup(PullRequestDetector.BranchPullRequestState.OPEN);
        setup.prepareDependentRepos();
        setup.prepareDependentReposBranches();

        Assert.assertTrue("the conflicted merge must be left in progress (MERGE_HEAD present)",
                Files.exists(depClone.resolve(".git/MERGE_HEAD")));

        List<DependentMergeConflict> conflicts = setup.getDependentMergeConflicts();
        Assert.assertEquals("one dependent repo must be recorded as conflicted",
                1, conflicts.size());
        DependentMergeConflict conflict = conflicts.get(0);
        Assert.assertEquals(depClone.toString(), conflict.repoPath());
        Assert.assertTrue("the conflicted file must be recorded: " + conflict.conflictFiles(),
                conflict.conflictFiles().contains("README.md"));
        Assert.assertEquals("the recorded merge parent must be the merged base head",
                git(depPublisher, "rev-parse", "origin/master").trim(),
                conflict.mergeParent());
        Assert.assertEquals("the recorded merge parent must equal MERGE_HEAD",
                git(depClone, "rev-parse", "MERGE_HEAD").trim(),
                conflict.mergeParent());
        Assert.assertEquals("the merge parent is recoverable by path",
                conflict.mergeParent(), setup.getDependentMergeParent(depClone.toString()));
        String head = git(depClone, "rev-parse", "HEAD").trim();
        Assert.assertEquals("the recorded merge target must be the pre-merge HEAD, the merge's first parent",
                head, setup.getDependentMergeTarget(depClone.toString()));
        Assert.assertNotEquals("the merge target must not be confused with the merged base commit",
                conflict.mergeParent(), setup.getDependentMergeTarget(depClone.toString()));
        Assert.assertNull("a repo with no conflicting synchronization has no recorded merge target",
                setup.getDependentMergeTarget(depPublisher.toString()));
    }

    /**
     * A dependent fetch that cannot reach origin fails the job loudly rather than
     * warning and continuing: the freshness and base-synchronization decisions
     * depend on up-to-date origin refs, so building against stale refs is not
     * allowed. The dependent clone's origin is pointed at a non-existent path
     * after the clone step so only the fetch fails.
     */
    @Test(timeout = 90000)
    public void dependentFetchFailureFailsLoudly() throws IOException, InterruptedException {
        pushDependentBranchWithOwnCommit("dep-only.txt", "dependent change\n");

        GitRepositorySetup setup = newDependentSetup(PullRequestDetector.BranchPullRequestState.OPEN);
        setup.prepareDependentRepos();
        Assert.assertEquals(Collections.singletonList(depClone.toString()),
                setup.getDependentRepoPaths());

        git(depClone, "remote", "set-url", "origin",
                root.resolve("absent-origin.git").toString());

        try {
            setup.prepareDependentReposBranches();
            Assert.fail("a failed dependent fetch must fail loudly, not warn and continue");
        } catch (TransientGitException e) {
            Assert.assertTrue("message must name the failed fetch and the repo: " + e.getMessage(),
                    e.getMessage().contains("Failed to fetch from origin")
                            && e.getMessage().contains(depClone.toString()));
        }
    }

    /**
     * A dependent repo whose default branch differs from the job's base branch
     * (a framework on {@code master} beside a consumer on {@code main}) has no
     * {@code origin/main}; the missing target branch is created from the
     * dependent repo's own default branch rather than failing the job.
     */
    @Test(timeout = 90000)
    public void missingTargetIsCreatedFromDefaultBranchWhenBaseBranchIsAbsent()
            throws IOException, InterruptedException {
        advanceDependentMaster("from-default.txt", "default branch content\n");

        GitRepositorySetup setup = newDependentSetup(PullRequestDetector.BranchPullRequestState.NONE, "main");
        setup.prepareDependentRepos();
        setup.prepareDependentReposBranches();

        Assert.assertEquals("must be on the newly created target branch",
                TARGET, currentBranch(depClone));
        Assert.assertEquals("target branch must start at the dependent repo's default branch",
                git(depPublisher, "rev-parse", "origin/master").trim(),
                git(depClone, "rev-parse", "HEAD").trim());
        Assert.assertTrue("the default branch's content must be present",
                Files.exists(depClone.resolve("from-default.txt")));
    }

    /**
     * When the dependent repo carries neither {@code origin/<base>} nor a
     * recorded default branch, creating the target branch fails loudly.
     */
    @Test(timeout = 90000)
    public void missingTargetFailsWhenNeitherBaseNorDefaultBranchResolves()
            throws IOException, InterruptedException {
        GitRepositorySetup setup = newDependentSetup(PullRequestDetector.BranchPullRequestState.NONE, "main");
        setup.prepareDependentRepos();
        git(depClone, "config", "remote.origin.followRemoteHEAD", "never");
        git(depClone, "symbolic-ref", "--delete", "refs/remotes/origin/HEAD");

        try {
            setup.prepareDependentReposBranches();
            Assert.fail("creating the target branch with no resolvable start point must fail");
        } catch (IOException e) {
            Assert.assertTrue("message must name the failed branch creation: " + e.getMessage(),
                    e.getMessage().contains("git checkout -b " + TARGET));
        }
    }

    // ==================== Fixture helpers ====================

    /**
     * Builds a {@link GitRepositorySetup} for the single dependent repo with its
     * branch pull-request state forced to {@code state} and a {@code master}
     * base branch, without running any preparation step.
     */
    private GitRepositorySetup newDependentSetup(PullRequestDetector.BranchPullRequestState state) {
        return newDependentSetup(state, "master");
    }

    /**
     * Builds a {@link GitRepositorySetup} for the single dependent repo with its
     * branch pull-request state forced to {@code state} and the job's base branch
     * set to {@code baseBranch}, without running any preparation step.
     */
    private GitRepositorySetup newDependentSetup(PullRequestDetector.BranchPullRequestState state,
                                                 String baseBranch) {
        CodingAgentJob job = new CodingAgentJob("ops", "dependent sync");
        job.setWorkingDirectory(working.toString());
        job.setTargetBranch(TARGET);
        job.setBaseBranch(baseBranch);
        job.setDependentRepos(Collections.singletonList(DEP_URL));
        job.setGitUserName(JOB_NAME);
        job.setGitUserEmail(JOB_EMAIL);

        GitRepositorySetup setup = new GitRepositorySetup(job);
        setup.setBranchStateResolver((url, branch) -> state);
        return setup;
    }

    /**
     * Runs {@link GitRepositorySetup#prepareDependentRepos()} then
     * {@link GitRepositorySetup#prepareDependentReposBranches()} with the branch
     * pull-request state forced to {@code state}.
     */
    private void prepareDependent(PullRequestDetector.BranchPullRequestState state)
            throws IOException, InterruptedException {
        GitRepositorySetup setup = newDependentSetup(state);
        setup.prepareDependentRepos();
        Assert.assertEquals(Collections.singletonList(depClone.toString()),
                setup.getDependentRepoPaths());
        setup.prepareDependentReposBranches();
    }

    /**
     * Creates {@link #TARGET} from the dependent origin's master, adds a commit
     * carrying {@code file}, and pushes the branch — so the dependent clone is
     * left on the target branch with a commit of its own.
     */
    private void pushDependentBranchWithOwnCommit(String file, String content)
            throws IOException, InterruptedException {
        git(depClone, "checkout", "-q", "-b", TARGET, "origin/master");
        Files.writeString(depClone.resolve(file), content, StandardCharsets.UTF_8);
        git(depClone, "add", file);
        git(depClone, "commit", "-q", "-m", "dependent branch commit");
        git(depClone, "push", "-q", "origin", TARGET);
    }

    /**
     * Creates {@link #TARGET} from the dependent origin's master and adds a commit
     * carrying {@code file}, leaving the dependent clone on the target branch but
     * never pushing it — so the branch exists only locally and no
     * {@code origin/<target>} ref is present, standing in for a merged branch whose
     * remote head GitHub has deleted while a stale local branch survives in a
     * reused dependent clone.
     */
    private void createLocalStaleBranchNoRemote(String file, String content)
            throws IOException, InterruptedException {
        git(depClone, "checkout", "-q", "-b", TARGET, "origin/master");
        Files.writeString(depClone.resolve(file), content, StandardCharsets.UTF_8);
        git(depClone, "add", file);
        git(depClone, "commit", "-q", "-m", "dependent branch commit");
    }

    /**
     * Lands the dependent origin's {@link #TARGET} in its master through the
     * publisher clone — merged with {@code mergeFlag} ({@code --no-ff} or
     * {@code --squash}), or, when {@code mergeFlag} is {@code null}, already on
     * master — and then retires {@code retiredFile} from master, as a later
     * base commit would.
     */
    private void landDependentBranchInBase(String mergeFlag, String retiredFile)
            throws IOException, InterruptedException {
        git(depPublisher, "fetch", "-q", "origin");
        git(depPublisher, "pull", "-q", "origin", "master");
        if (mergeFlag != null) {
            git(depPublisher, "merge", "-q", mergeFlag, "origin/" + TARGET);
            if ("--squash".equals(mergeFlag)) {
                git(depPublisher, "commit", "-q", "-m", "squash of " + TARGET);
            }
        }
        git(depPublisher, "rm", "-q", retiredFile);
        git(depPublisher, "commit", "-q", "-m", "retire " + retiredFile);
        git(depPublisher, "push", "-q", "origin", "master");
    }

    /**
     * Commits {@code file} on the dependent origin's master through the
     * out-of-band publisher clone, so {@code origin/master} advances past the
     * point the target branch was created from.
     */
    private void advanceDependentMaster(String file, String content)
            throws IOException, InterruptedException {
        git(depPublisher, "pull", "-q", "origin", "master");
        Files.writeString(depPublisher.resolve(file), content, StandardCharsets.UTF_8);
        git(depPublisher, "add", file);
        git(depPublisher, "commit", "-q", "-m", "advance base branch");
        git(depPublisher, "push", "-q", "origin", "master");
    }

    /**
     * Builds a bare origin seeded with one commit on {@code master} and a working
     * clone of it, both children of {@link #root}.
     *
     * @param name the basename; the bare origin is {@code <name>.git} and the
     *             clone is {@code <name>}, matching the repo name
     *             {@link WorkspaceResolver#extractRepoName(String)} derives
     * @return the pair {@code {bare, clone}}
     */
    private Path[] seededOrigin(String name) throws IOException, InterruptedException {
        Path bareDir = root.resolve(name + ".git");
        git(root, "init", "-q", "--bare", "--initial-branch=master", bareDir.toString());

        Path seed = Files.createDirectory(root.resolve(name + "-seed"));
        git(seed, "init", "-q", "--initial-branch=master");
        configureIdentity(seed);
        Files.writeString(seed.resolve("README.md"), "seed\n", StandardCharsets.UTF_8);
        git(seed, "add", "README.md");
        git(seed, "commit", "-q", "-m", "seed");
        git(seed, "remote", "add", "origin", bareDir.toString());
        git(seed, "push", "-q", "origin", "master");

        Path clone = root.resolve(name);
        git(root, "clone", "-q", bareDir.toString(), clone.toString());
        configureIdentity(clone);
        return new Path[] {bareDir, clone};
    }

    /** Returns the current branch name of {@code dir}. */
    private static String currentBranch(Path dir) throws IOException, InterruptedException {
        return git(dir, "rev-parse", "--abbrev-ref", "HEAD").trim();
    }

    /** Configures a committable identity in {@code dir}'s local git config. */
    private static void configureIdentity(Path dir) throws IOException, InterruptedException {
        git(dir, "config", "user.name", JOB_NAME);
        git(dir, "config", "user.email", JOB_EMAIL);
        git(dir, "config", "commit.gpgsign", "false");
    }

    /**
     * Runs a git sub-command in {@code dir} independently of the code under test,
     * failing the test when it exits non-zero.
     */
    private static String git(Path dir, String... args) throws IOException, InterruptedException {
        GitOperations.Result result = run(dir, args);
        Assert.assertEquals("git " + String.join(" ", args) + ": " + result.output(),
                0, result.exitCode());
        return result.output();
    }

    /** Runs a git sub-command in {@code dir} and returns its result whatever the exit code. */
    private static GitOperations.Result run(Path dir, String... args)
            throws IOException, InterruptedException {
        String[] cmd = new String[args.length + 1];
        cmd[0] = GitOperations.resolveGitCommand();
        System.arraycopy(args, 0, cmd, 1, args.length);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(dir.toFile());
        pb.redirectErrorStream(true);
        GitOperations.augmentPath(pb);
        Process process = pb.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new GitOperations.Result(List.of(args), process.waitFor(), output);
    }
}
