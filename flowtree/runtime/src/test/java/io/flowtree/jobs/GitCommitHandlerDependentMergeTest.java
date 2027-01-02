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
 * Exercises the end-to-end handling of a dependent repository's base-branch
 * synchronization, from {@link GitRepositorySetup#prepareDependentReposBranches()}
 * through {@link GitCommitHandler#handleDependentRepos(GitRepositorySetup)},
 * against real local git repositories.
 *
 * <p>The pinned outcomes: a dependent base-branch conflict the agent resolves is
 * committed as a merge commit and pushed; a conflict the agent leaves unresolved,
 * abandons, or replaces with a different merge fails the job and pushes nothing
 * (the branch is never left behind its base); a clean synchronization the agent
 * commits on top of itself likewise fails the job and pushes nothing, since that
 * commit never passed the staging guardrails; a clean synchronization the agent
 * does not otherwise change is still published so the remote is not left behind
 * the base — the gap that otherwise left a synchronized dependent branch unpushed;
 * and a branch the setup reset fresh or left already up to date, which the agent
 * does not change, publishes nothing so a finished branch is not resurrected.</p>
 */
public class GitCommitHandlerDependentMergeTest extends TestSuiteBase {

    /** Identity the job authors its git work under. */
    private static final String JOB_NAME = "Job Identity";

    /** Email the job authors its git work under. */
    private static final String JOB_EMAIL = "job-identity@example.com";

    /** The branch the job targets in the dependent repo. */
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

    /** Builds the primary clone, a dependent origin with a working clone, and a publisher clone. */
    @Before
    public void setUp() throws IOException, InterruptedException {
        root = Files.createTempDirectory("git-dep-merge");

        working = seededOrigin("working")[1];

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
     * A dependent repo whose base-branch synchronization conflicts, and which the
     * agent then resolves in place, is committed as a two-parent merge commit and
     * pushed to its origin — the whole point of handing the conflict to the agent.
     */
    @Test(timeout = 120000)
    public void conflictResolvedByAgentIsCommittedAndPushed()
            throws IOException, InterruptedException {
        GitRepositorySetup setup = prepareConflictingDependent();
        Assert.assertTrue("the setup must leave the merge in progress",
                Files.exists(depClone.resolve(".git/MERGE_HEAD")));

        // The agent resolves the conflict and stages the file, without committing.
        Files.writeString(depClone.resolve("README.md"), "resolved by the agent\n",
                StandardCharsets.UTF_8);
        git(depClone, "add", "README.md");

        GitCommitHandler handler = new GitCommitHandler(job());
        handler.handleDependentRepos(setup);

        Assert.assertTrue("a resolved merge must not be recorded as a failure: "
                + handler.getDependentRepoFailures(), handler.getDependentRepoFailures().isEmpty());
        List<DependentRepoPush> pushes = handler.getDependentRepoPushes();
        Assert.assertEquals("the resolved merge must be pushed", 1, pushes.size());
        Assert.assertEquals(DEP_URL, pushes.get(0).repoUrl());
        Assert.assertEquals(TARGET, pushes.get(0).branch());

        String localHead = git(depClone, "rev-parse", "HEAD").trim();
        Assert.assertEquals("the pushed hash must be the local HEAD",
                localHead, pushes.get(0).commitHash());
        Assert.assertEquals("origin must have advanced to the merge commit",
                localHead, git(depBare, "rev-parse", TARGET).trim());
        Assert.assertEquals("the commit must be a two-parent merge commit",
                2, git(depClone, "rev-list", "--parents", "-n", "1", "HEAD").trim().split("\\s+").length - 1);
        Assert.assertEquals("the agent's resolution must be committed", "resolved by the agent\n",
                Files.readString(depClone.resolve("README.md")));
        Assert.assertFalse("no conflict markers may remain in the commit",
                git(depClone, "show", "HEAD:README.md").contains("<<<<<<<"));
    }

    /**
     * An agent edit the staging guardrails reject while the agent resolves a
     * dependent merge is left out of the merge commit, and that omission is
     * recorded as a dependent-repo failure naming the file and its reason, as
     * the non-merge dependent path records a skipped file. The harness's own
     * {@code commit.txt}, which the guardrails also skip, is not reported.
     */
    @Test(timeout = 120000)
    public void rejectedEditInResolvedMergeIsRecordedAsFailure()
            throws IOException, InterruptedException {
        GitRepositorySetup setup = prepareConflictingDependent();

        Files.writeString(depClone.resolve("README.md"), "resolved by the agent\n",
                StandardCharsets.UTF_8);
        git(depClone, "add", "README.md");
        Files.writeString(depClone.resolve("agent-output.log"), "excluded by pattern\n",
                StandardCharsets.UTF_8);
        Files.writeString(depClone.resolve("commit.txt"), "Resolve the dependent conflict\n",
                StandardCharsets.UTF_8);

        GitCommitHandler handler = new GitCommitHandler(job());
        handler.handleDependentRepos(setup);

        Assert.assertEquals("the resolved merge must still be pushed",
                1, handler.getDependentRepoPushes().size());
        Assert.assertEquals("the commit must be a two-parent merge commit",
                2, git(depClone, "rev-list", "--parents", "-n", "1", "HEAD").trim().split("\\s+").length - 1);
        Assert.assertTrue("the rejected file must not be in the merge commit",
                git(depClone, "ls-tree", "--name-only", "HEAD").lines()
                        .noneMatch("agent-output.log"::equals));

        List<String> failures = handler.getDependentRepoFailures();
        Assert.assertEquals("exactly one failure must record the skipped edit: " + failures,
                1, failures.size());
        String failure = failures.get(0);
        Assert.assertTrue("the failure must name the repo: " + failure,
                failure.startsWith(depClone.toString() + " (merge committed, but these files were skipped: "));
        Assert.assertTrue("the failure must name the rejected file and its reason: " + failure,
                failure.contains("agent-output.log (excluded pattern)"));
        Assert.assertFalse("a harness artifact must not be reported as lost work: " + failure,
                failure.contains("commit.txt"));
    }

    /**
     * A base-branch merge that carries a change to a tracked {@code .flowtree/}
     * artifact must not commit that change: the structural guard never commits a
     * FlowTree artifact, so the resolved merge keeps the target branch's own
     * version of it rather than the base version the merge placed in the index.
     */
    @Test(timeout = 120000)
    public void baseCarriedFlowtreeArtifactIsNotCommittedOnMerge()
            throws IOException, InterruptedException {
        // Track a .flowtree artifact in the common ancestor so a one-sided base
        // change to it merges cleanly into the index.
        git(depPublisher, "pull", "-q", "origin", "master");
        Files.createDirectories(depPublisher.resolve(".flowtree"));
        Files.writeString(depPublisher.resolve(".flowtree/kept.txt"), "target version\n",
                StandardCharsets.UTF_8);
        git(depPublisher, "add", ".flowtree/kept.txt");
        git(depPublisher, "commit", "-q", "-m", "track a flowtree artifact");
        git(depPublisher, "push", "-q", "origin", "master");

        git(depClone, "fetch", "-q", "origin");
        git(depClone, "checkout", "-q", "-b", TARGET, "origin/master");
        Files.writeString(depClone.resolve("README.md"), "branch side\n", StandardCharsets.UTF_8);
        git(depClone, "commit", "-q", "-am", "branch edits README");
        git(depClone, "push", "-q", "origin", TARGET);

        // The base conflicts on README and changes the flowtree artifact.
        git(depPublisher, "pull", "-q", "origin", "master");
        Files.writeString(depPublisher.resolve("README.md"), "base side\n", StandardCharsets.UTF_8);
        Files.writeString(depPublisher.resolve(".flowtree/kept.txt"), "base version\n",
                StandardCharsets.UTF_8);
        git(depPublisher, "commit", "-q", "-am", "base edits README and the flowtree artifact");
        git(depPublisher, "push", "-q", "origin", "master");

        GitRepositorySetup setup = preparedSetup(PullRequestDetector.BranchPullRequestState.OPEN);
        setup.prepareDependentReposBranches();
        Assert.assertTrue("the setup must leave the merge in progress",
                Files.exists(depClone.resolve(".git/MERGE_HEAD")));
        Assert.assertEquals("the merge must place the base version of the artifact in the index",
                "base version\n", git(depClone, "show", ":.flowtree/kept.txt"));

        // The agent resolves only the README conflict.
        Files.writeString(depClone.resolve("README.md"), "resolved by the agent\n",
                StandardCharsets.UTF_8);
        git(depClone, "add", "README.md");

        GitCommitHandler handler = new GitCommitHandler(job());
        handler.handleDependentRepos(setup);

        Assert.assertTrue("the resolved merge must not be recorded as a failure: "
                + handler.getDependentRepoFailures(), handler.getDependentRepoFailures().isEmpty());
        Assert.assertEquals("the resolved merge must be pushed",
                1, handler.getDependentRepoPushes().size());
        Assert.assertEquals("the committed merge must keep the target branch's version of the"
                        + " flowtree artifact, not the base version the merge staged",
                "target version\n", git(depClone, "show", "HEAD:.flowtree/kept.txt"));
    }

    /**
     * A dependent repo whose conflict the agent leaves unresolved fails the job
     * and pushes nothing — the branch is never pushed while still behind its base.
     */
    @Test(timeout = 120000)
    public void conflictLeftUnresolvedFailsAndPushesNothing()
            throws IOException, InterruptedException {
        GitRepositorySetup setup = prepareConflictingDependent();
        String remoteBefore = git(depBare, "rev-parse", TARGET).trim();

        // The agent does nothing: the index is left with the unresolved conflict.
        GitCommitHandler handler = new GitCommitHandler(job());
        try {
            handler.handleDependentRepos(setup);
            Assert.fail("an unresolved dependent conflict must fail the job");
        } catch (RuntimeException e) {
            Assert.assertTrue("the failure must name the unresolved conflict and the repo: "
                            + e.getMessage(),
                    e.getMessage().contains("Unresolved merge conflicts")
                            && e.getMessage().contains(depClone.toString()));
        }

        Assert.assertTrue("nothing may be pushed for an unresolved conflict",
                handler.getDependentRepoPushes().isEmpty());
        Assert.assertEquals("origin must not advance while the conflict is unresolved",
                remoteBefore, git(depBare, "rev-parse", TARGET).trim());
    }

    /**
     * With two dependent repos, a first whose conflict the agent resolves and a
     * second whose conflict it leaves unresolved, the job fails and neither is
     * pushed: every dependent is committed before any is published, so the
     * failure of a later repo never follows a partial publication of an earlier one.
     */
    @Test(timeout = 120000)
    public void laterUnresolvedDependentPreventsEarlierPush()
            throws IOException, InterruptedException {
        Path[] second = seededOrigin("dep2");
        Path secondPublisher = root.resolve("dep2-publisher");
        git(root, "clone", "-q", second[0].toString(), secondPublisher.toString());
        configureIdentity(secondPublisher);
        conflictOnReadme(depClone, depPublisher);
        conflictOnReadme(second[1], secondPublisher);
        String firstRemoteBefore = git(depBare, "rev-parse", TARGET).trim();
        String secondRemoteBefore = git(second[0], "rev-parse", TARGET).trim();

        CodingAgentJob job = job();
        job.setDependentRepos(List.of(DEP_URL, "https://example.com/dep2.git"));
        GitRepositorySetup setup = new GitRepositorySetup(job);
        setup.setBranchStateResolver((url, branch) -> PullRequestDetector.BranchPullRequestState.OPEN);
        setup.prepareDependentRepos();
        Assert.assertEquals(List.of(depClone.toString(), second[1].toString()),
                setup.getDependentRepoPaths());
        setup.prepareDependentReposBranches();
        Assert.assertTrue("the second dependent's merge must be left in progress",
                Files.exists(second[1].resolve(".git/MERGE_HEAD")));

        // The agent resolves only the first dependent's conflict.
        Files.writeString(depClone.resolve("README.md"), "resolved by the agent\n",
                StandardCharsets.UTF_8);
        git(depClone, "add", "README.md");

        GitCommitHandler handler = new GitCommitHandler(job);
        try {
            handler.handleDependentRepos(setup);
            Assert.fail("an unresolved conflict in a later dependent must fail the job");
        } catch (RuntimeException e) {
            Assert.assertTrue("the failure must name the unresolved second repo: " + e.getMessage(),
                    e.getMessage().contains("Unresolved merge conflicts")
                            && e.getMessage().contains(second[1].toString()));
        }

        Assert.assertTrue("no dependent may be pushed when a later one fails: "
                + handler.getDependentRepoPushes(), handler.getDependentRepoPushes().isEmpty());
        Assert.assertEquals("the resolved first dependent must not be published",
                firstRemoteBefore, git(depBare, "rev-parse", TARGET).trim());
        Assert.assertEquals("the unresolved second dependent must not be published",
                secondRemoteBefore, git(second[0], "rev-parse", TARGET).trim());
        Assert.assertEquals("the first dependent's merge is still committed locally",
                2, git(depClone, "rev-list", "--parents", "-n", "1", "HEAD").trim().split("\\s+").length - 1);
    }

    /**
     * A dependent repo whose recorded conflict the agent aborts (removing
     * {@code MERGE_HEAD}) while leaving other work fails the job and pushes
     * nothing: the branch would otherwise be published without its base commit.
     */
    @Test(timeout = 120000)
    public void abortedConflictWithOtherWorkFailsAndPushesNothing()
            throws IOException, InterruptedException {
        GitRepositorySetup setup = prepareConflictingDependent();
        String remoteBefore = git(depBare, "rev-parse", TARGET).trim();

        git(depClone, "merge", "--abort");
        Files.writeString(depClone.resolve("extra.txt"), "agent work\n", StandardCharsets.UTF_8);

        GitCommitHandler handler = new GitCommitHandler(job());
        try {
            handler.handleDependentRepos(setup);
            Assert.fail("an abandoned dependent base-branch merge must fail the job");
        } catch (RuntimeException e) {
            Assert.assertTrue("the failure must name the abandoned merge and the repo: "
                            + e.getMessage(),
                    e.getMessage().contains("abandoned")
                            && e.getMessage().contains(depClone.toString()));
        }

        Assert.assertTrue("nothing may be pushed for an abandoned merge",
                handler.getDependentRepoPushes().isEmpty());
        Assert.assertEquals("origin must not advance while the branch is behind its base",
                remoteBefore, git(depBare, "rev-parse", TARGET).trim());
    }

    /**
     * A dependent repo whose recorded conflict the agent resolves and commits
     * itself, then changes further, fails the job and pushes nothing: the merge
     * commit was made outside the harness and never passed the staging
     * guardrails, so publishing it alongside the further change would push
     * content the harness never vetted.
     */
    @Test(timeout = 120000)
    public void conflictCommittedByAgentThenChangedFailsAndPushesNothing()
            throws IOException, InterruptedException {
        GitRepositorySetup setup = prepareConflictingDependent();
        String remoteBefore = git(depBare, "rev-parse", TARGET).trim();

        Files.writeString(depClone.resolve("README.md"), "resolved by the agent\n",
                StandardCharsets.UTF_8);
        git(depClone, "add", "README.md");
        git(depClone, "commit", "-q", "--no-edit");
        Files.writeString(depClone.resolve("extra.txt"), "agent work\n", StandardCharsets.UTF_8);

        assertAgentCommittedMergeRefused(setup, remoteBefore);
    }

    /**
     * A dependent repo whose recorded conflict the agent resolves and commits
     * itself, changing nothing further, fails the job and pushes nothing: the
     * merge commit bypassed the staging guardrails, and the failure — rather than
     * a silent skip — keeps the unpublished merge from going unnoticed.
     */
    @Test(timeout = 120000)
    public void conflictCommittedByAgentWithNoFurtherChangeFailsAndPushesNothing()
            throws IOException, InterruptedException {
        GitRepositorySetup setup = prepareConflictingDependent();
        String remoteBefore = git(depBare, "rev-parse", TARGET).trim();

        Files.writeString(depClone.resolve("README.md"), "resolved by the agent\n",
                StandardCharsets.UTF_8);
        git(depClone, "add", "README.md");
        git(depClone, "commit", "-q", "--no-edit");
        Assert.assertTrue("the agent's commit is recognised as made outside the harness",
                setup.dependentSynchronization(depClone.toString()).isMergeCommittedByAgent());
        Assert.assertFalse("an agent-committed merge is not abandoned",
                setup.dependentSynchronization(depClone.toString()).isAbandoned());
        Assert.assertFalse("an agent-committed merge is not a publishable sync",
                setup.dependentSynchronization(depClone.toString()).isUnchanged());

        assertAgentCommittedMergeRefused(setup, remoteBefore);
    }

    /**
     * A recorded conflict still in progress, or aborted, is not reported as a
     * merge the agent committed; neither is a repo whose sync did not conflict.
     */
    @Test(timeout = 120000)
    public void inProgressOrAbortedConflictIsNotAgentCommitted()
            throws IOException, InterruptedException {
        GitRepositorySetup setup = prepareConflictingDependent();
        Assert.assertFalse("a merge still in progress is not agent-committed",
                setup.dependentSynchronization(depClone.toString()).isMergeCommittedByAgent());
        git(depClone, "merge", "--abort");
        Assert.assertFalse("an aborted merge is not agent-committed",
                setup.dependentSynchronization(depClone.toString()).isMergeCommittedByAgent());
        Assert.assertNull("an unknown path has no synchronization",
                setup.dependentSynchronization(root.resolve("elsewhere").toString()));
    }

    /**
     * A dependent branch the setup brought up to date with a clean base merge,
     * on top of which the agent commits itself without leaving any working-tree
     * change, fails the job and pushes nothing: {@code HEAD} is beyond the sync
     * merge the harness created, the agent's commit never passed the staging
     * guardrails, and the failure — rather than a silent skip — keeps the
     * unpublished commit from going unnoticed, mirroring the conflict path.
     */
    @Test(timeout = 120000)
    public void cleanSyncWithAgentCommitOnTopFailsAndPushesNothing()
            throws IOException, InterruptedException {
        pushDependentBranchWithOwnCommit("dep-only.txt", "dependent change\n");
        advanceDependentMaster("from-base.txt", "base advanced\n");

        GitRepositorySetup setup = preparedSetup(PullRequestDetector.BranchPullRequestState.OPEN);
        setup.prepareDependentReposBranches();
        Assert.assertTrue("the untouched clean merge is a publishable sync",
                setup.dependentSynchronization(depClone.toString()).isUnchanged());
        String remoteBefore = git(depBare, "rev-parse", TARGET).trim();

        Files.writeString(depClone.resolve("unvetted.txt"), "agent commit\n", StandardCharsets.UTF_8);
        git(depClone, "add", "unvetted.txt");
        git(depClone, "commit", "-q", "-m", "agent commit outside the harness");
        Assert.assertFalse("a commit on top of the sync is not the sync itself",
                setup.dependentSynchronization(depClone.toString()).isUnchanged());
        Assert.assertFalse("the sync is still contained, so it is not abandoned",
                setup.dependentSynchronization(depClone.toString()).isAbandoned());
        Assert.assertTrue("a commit on top of the clean sync is recognised as agent-committed",
                setup.dependentSynchronization(depClone.toString()).isCommittedOnByAgent());

        assertAgentCommittedCleanSyncRefused(setup, remoteBefore);
    }

    /**
     * A dependent branch the setup brought up to date with a clean base merge, on
     * top of which the agent commits itself and then also leaves further
     * working-tree changes, fails the job and pushes nothing: committing and
     * pushing the working-tree changes would carry the agent's own commit — which
     * never passed the staging guardrails — along with them.
     */
    @Test(timeout = 120000)
    public void cleanSyncWithAgentCommitThenFurtherChangeFailsAndPushesNothing()
            throws IOException, InterruptedException {
        pushDependentBranchWithOwnCommit("dep-only.txt", "dependent change\n");
        advanceDependentMaster("from-base.txt", "base advanced\n");

        GitRepositorySetup setup = preparedSetup(PullRequestDetector.BranchPullRequestState.OPEN);
        setup.prepareDependentReposBranches();
        Assert.assertTrue("the untouched clean merge is a publishable sync",
                setup.dependentSynchronization(depClone.toString()).isUnchanged());
        String remoteBefore = git(depBare, "rev-parse", TARGET).trim();

        Files.writeString(depClone.resolve("unvetted.txt"), "agent commit\n", StandardCharsets.UTF_8);
        git(depClone, "add", "unvetted.txt");
        git(depClone, "commit", "-q", "-m", "agent commit outside the harness");
        Files.writeString(depClone.resolve("extra.txt"), "further agent work\n",
                StandardCharsets.UTF_8);
        Assert.assertTrue("a commit on top of the clean sync is recognised as agent-committed",
                setup.dependentSynchronization(depClone.toString()).isCommittedOnByAgent());

        assertAgentCommittedCleanSyncRefused(setup, remoteBefore);
    }

    /**
     * An unchanged clean sync is not reported as one the agent committed on top
     * of, because {@code HEAD} is exactly at the sync merge; a path that is no
     * dependent repo of the job has no synchronization to ask.
     */
    @Test(timeout = 120000)
    public void onlyACommitOnTopOfACleanSyncIsAgentCommitted()
            throws IOException, InterruptedException {
        pushDependentBranchWithOwnCommit("dep-only.txt", "dependent change\n");
        advanceDependentMaster("from-base.txt", "base advanced\n");
        GitRepositorySetup setup = preparedSetup(PullRequestDetector.BranchPullRequestState.OPEN);
        setup.prepareDependentReposBranches();

        Assert.assertTrue("the fixture must leave an unchanged clean sync",
                setup.dependentSynchronization(depClone.toString()).isUnchanged());
        Assert.assertFalse("an unchanged clean sync is HEAD-exact, not committed on top of",
                setup.dependentSynchronization(depClone.toString()).isCommittedOnByAgent());
        Assert.assertNull("a path that is no dependent repo has no synchronization",
                setup.dependentSynchronization(root.resolve("elsewhere").toString()));
    }

    /**
     * A recorded base-branch conflict the agent commits itself is handled by
     * {@link BranchSynchronization#isMergeCommittedByAgent()}, not reported as
     * a commit on top of a clean sync.
     */
    @Test(timeout = 120000)
    public void committedConflictIsNotReportedAsCleanSyncCommit()
            throws IOException, InterruptedException {
        GitRepositorySetup setup = prepareConflictingDependent();
        Files.writeString(depClone.resolve("README.md"), "resolved by the agent\n",
                StandardCharsets.UTF_8);
        git(depClone, "add", "README.md");
        git(depClone, "commit", "-q", "--no-edit");

        Assert.assertFalse("a committed conflict is not a clean sync committed on top of",
                setup.dependentSynchronization(depClone.toString()).isCommittedOnByAgent());
        Assert.assertTrue("a committed conflict is reported through the merge path",
                setup.dependentSynchronization(depClone.toString()).isMergeCommittedByAgent());
    }

    /**
     * While the recorded conflict is still in progress, or once it has been
     * aborted, the dependent repo has no base sync in {@code HEAD}.
     */
    @Test(timeout = 120000)
    public void recordedConflictInProgressOrAbortedIsNotASync()
            throws IOException, InterruptedException {
        GitRepositorySetup setup = prepareConflictingDependent();
        Assert.assertFalse("a merge still in progress is not yet a sync",
                setup.dependentSynchronization(depClone.toString()).isUnchanged());
        git(depClone, "merge", "--abort");
        Assert.assertFalse("an aborted merge is not a sync",
                setup.dependentSynchronization(depClone.toString()).isUnchanged());
        Assert.assertTrue("an aborted merge is abandoned",
                setup.dependentSynchronization(depClone.toString()).isAbandoned());
    }

    /**
     * A dependent branch the setup brought up to date with its base through a
     * clean merge is published even when the agent changes nothing else, so
     * {@code origin/<target>} is not left behind the base. This is the gap that
     * otherwise left a synchronized dependent branch's merge unpushed.
     */
    @Test(timeout = 120000)
    public void cleanSyncWithNoAgentChangeIsPublished()
            throws IOException, InterruptedException {
        // The branch and the base advance different files, so the base merge is clean.
        pushDependentBranchWithOwnCommit("dep-only.txt", "dependent change\n");
        advanceDependentMaster("from-base.txt", "base advanced\n");

        GitRepositorySetup setup = preparedSetup(PullRequestDetector.BranchPullRequestState.OPEN);
        setup.prepareDependentReposBranches();
        Assert.assertFalse("a clean sync leaves no merge in progress",
                Files.exists(depClone.resolve(".git/MERGE_HEAD")));
        String localHead = git(depClone, "rev-parse", "HEAD").trim();
        Assert.assertNotEquals("the local branch must be ahead of its remote after the sync",
                localHead, git(depBare, "rev-parse", TARGET).trim());

        GitCommitHandler handler = new GitCommitHandler(job());
        handler.handleDependentRepos(setup);

        List<DependentRepoPush> pushes = handler.getDependentRepoPushes();
        Assert.assertEquals("the clean sync must be published", 1, pushes.size());
        Assert.assertEquals("origin must advance to the sync merge commit",
                localHead, git(depBare, "rev-parse", TARGET).trim());
        Assert.assertEquals(localHead, pushes.get(0).commitHash());
    }

    /**
     * A dependent-only base synchronization the agent does not otherwise change
     * is recorded as a commit, so {@link GitCommitHandler#hasAnyCommit()} is true.
     * Without it a job whose only other change was a skipped primary artifact
     * would read as having published nothing and be reported as all-dropped even
     * though the dependent branch was pushed.
     */
    @Test(timeout = 120000)
    public void cleanSyncWithNoAgentChangeRecordsACommit()
            throws IOException, InterruptedException {
        pushDependentBranchWithOwnCommit("dep-only.txt", "dependent change\n");
        advanceDependentMaster("from-base.txt", "base advanced\n");

        GitRepositorySetup setup = preparedSetup(PullRequestDetector.BranchPullRequestState.OPEN);
        setup.prepareDependentReposBranches();

        GitCommitHandler handler = new GitCommitHandler(job());
        Assert.assertFalse("nothing is committed before handling the dependent repos",
                handler.hasAnyCommit());
        handler.handleDependentRepos(setup);

        Assert.assertTrue("the published base sync must count as a committed change",
                handler.hasAnyCommit());
        Assert.assertEquals("the published base sync must count as a committed change",
                1, handler.getDependentRepoPushes().size());
    }

    /**
     * A dependent branch already up to date with its base, which the agent does
     * not change, publishes nothing: there is no unpushed commit to carry.
     */
    @Test(timeout = 120000)
    public void upToDateBranchWithNoChangePushesNothing()
            throws IOException, InterruptedException {
        // The branch carries origin/master and is not behind it; nothing to merge.
        pushDependentBranchWithOwnCommit("dep-only.txt", "dependent change\n");

        GitRepositorySetup setup = preparedSetup(PullRequestDetector.BranchPullRequestState.OPEN);
        setup.prepareDependentReposBranches();
        String remoteBefore = git(depBare, "rev-parse", TARGET).trim();

        GitCommitHandler handler = new GitCommitHandler(job());
        handler.handleDependentRepos(setup);

        Assert.assertTrue("an up-to-date, unchanged branch publishes nothing",
                handler.getDependentRepoPushes().isEmpty());
        Assert.assertEquals("origin must not advance", remoteBefore,
                git(depBare, "rev-parse", TARGET).trim());
    }

    /**
     * A dependent repo whose recorded base-branch conflict the agent abandons —
     * aborting the recorded merge and leaving a different, unrelated merge in its
     * place — fails the job and pushes nothing: the active {@code MERGE_HEAD} is
     * no longer the recorded merge parent, so the merge is rejected before any
     * commit is made.
     */
    @Test(timeout = 120000)
    public void replacedBaseMergeFailsAndPushesNothing()
            throws IOException, InterruptedException {
        GitRepositorySetup setup = prepareConflictingDependent();
        String remoteBefore = git(depBare, "rev-parse", TARGET).trim();

        // The agent abandons the recorded base merge and merges unrelated work
        // instead, leaving that different merge in progress for the harness.
        git(depClone, "merge", "--abort");
        git(depClone, "checkout", "-q", "-b", "sidework");
        Files.writeString(depClone.resolve("side.txt"), "side work\n", StandardCharsets.UTF_8);
        git(depClone, "add", "side.txt");
        git(depClone, "commit", "-q", "-m", "unrelated side work");
        git(depClone, "checkout", "-q", TARGET);
        git(depClone, "merge", "--no-commit", "--no-ff", "sidework");
        Assert.assertTrue("the replacement merge must be left in progress",
                Files.exists(depClone.resolve(".git/MERGE_HEAD")));

        GitCommitHandler handler = new GitCommitHandler(job());
        try {
            handler.handleDependentRepos(setup);
            Assert.fail("a replaced base-branch merge must fail the job");
        } catch (RuntimeException e) {
            Assert.assertTrue("the failure must name the replaced sync and the repo: "
                            + e.getMessage(),
                    e.getMessage().contains("is not the base-branch synchronization the harness started")
                            && e.getMessage().contains(depClone.toString()));
        }

        Assert.assertTrue("nothing may be pushed for a replaced base merge",
                handler.getDependentRepoPushes().isEmpty());
        Assert.assertEquals("origin must not advance while the branch is behind its base",
                remoteBefore, git(depBare, "rev-parse", TARGET).trim());
    }

    /**
     * A dependent repo whose recorded base-branch conflict the agent abandons —
     * aborting the recorded merge and starting a <em>different</em> merge whose
     * other parent already contains the base commit — fails the job and pushes
     * nothing. The post-commit ancestry check alone cannot catch this: the
     * replacement merge leaves the base commit in {@code HEAD}, so only verifying
     * that the active {@code MERGE_HEAD} is still the recorded merge parent
     * refuses the agent-started merge the harness cannot vouch for.
     */
    @Test(timeout = 120000)
    public void agentStartedMergeContainingBaseFailsAndPushesNothing()
            throws IOException, InterruptedException {
        GitRepositorySetup setup = prepareConflictingDependent();
        String remoteBefore = git(depBare, "rev-parse", TARGET).trim();

        // The agent abandons the recorded base merge and merges a different branch
        // that itself descends from origin/master, so the base commit still ends up
        // in HEAD — yet MERGE_HEAD is no longer the recorded base-branch merge.
        git(depClone, "merge", "--abort");
        git(depClone, "checkout", "-q", "-b", "sidework", "origin/master");
        Files.writeString(depClone.resolve("side.txt"), "side work\n", StandardCharsets.UTF_8);
        git(depClone, "add", "side.txt");
        git(depClone, "commit", "-q", "-m", "side work atop the base");
        git(depClone, "merge-base", "--is-ancestor", "origin/master", "sidework");
        git(depClone, "checkout", "-q", TARGET);
        git(depClone, "merge", "--no-commit", "--no-ff", "-X", "theirs", "sidework");
        Assert.assertTrue("the replacement merge must be left in progress",
                Files.exists(depClone.resolve(".git/MERGE_HEAD")));
        Assert.assertNotEquals("the active MERGE_HEAD must not be the recorded base merge parent",
                git(depClone, "rev-parse", "origin/master").trim(),
                git(depClone, "rev-parse", "MERGE_HEAD").trim());

        GitCommitHandler handler = new GitCommitHandler(job());
        try {
            handler.handleDependentRepos(setup);
            Assert.fail("an agent-started replacement merge must fail the job");
        } catch (RuntimeException e) {
            Assert.assertTrue("the failure must name the agent-started merge and the repo: "
                            + e.getMessage(),
                    e.getMessage().contains("is not the base-branch synchronization the harness started")
                            && e.getMessage().contains(depClone.toString()));
        }

        Assert.assertTrue("nothing may be pushed for an agent-started replacement merge",
                handler.getDependentRepoPushes().isEmpty());
        Assert.assertEquals("origin must not advance to an agent-started merge",
                remoteBefore, git(depBare, "rev-parse", TARGET).trim());
    }

    /**
     * A dependent repo whose recorded base-branch merge the agent aborts, then
     * commits on the target branch and restarts a merge of the <em>same</em> base
     * commit, fails the job and pushes nothing. {@code MERGE_HEAD} still names
     * the recorded merge parent, so only checking that {@code HEAD} is still the
     * target commit the setup merged into catches the agent's own commit, which
     * would otherwise become the merge's first parent and be pushed without
     * passing the staging guardrails.
     */
    @Test(timeout = 120000)
    public void restartedMergeOnAgentCommitFailsAndPushesNothing()
            throws IOException, InterruptedException {
        GitRepositorySetup setup = prepareConflictingDependent();
        String remoteBefore = git(depBare, "rev-parse", TARGET).trim();
        String targetBefore = git(depClone, "rev-parse", "HEAD").trim();

        git(depClone, "merge", "--abort");
        Files.writeString(depClone.resolve("unvetted.txt"), "never staged by the harness\n",
                StandardCharsets.UTF_8);
        git(depClone, "add", "unvetted.txt");
        git(depClone, "commit", "-q", "-m", "agent commit outside the guardrails");
        git(depClone, "merge", "--no-commit", "--no-ff", "-X", "theirs", "origin/master");
        Assert.assertTrue("the restarted merge must be left in progress",
                Files.exists(depClone.resolve(".git/MERGE_HEAD")));
        Assert.assertEquals("the restarted merge must name the recorded base commit",
                git(depClone, "rev-parse", "origin/master").trim(),
                git(depClone, "rev-parse", "MERGE_HEAD").trim());
        Assert.assertNotEquals("the agent's commit must have moved HEAD",
                targetBefore, git(depClone, "rev-parse", "HEAD").trim());

        GitCommitHandler handler = new GitCommitHandler(job());
        try {
            handler.handleDependentRepos(setup);
            Assert.fail("a merge restarted on top of an agent commit must fail the job");
        } catch (RuntimeException e) {
            Assert.assertTrue("the failure must name the moved HEAD, the recorded target and the repo: "
                            + e.getMessage(),
                    e.getMessage().contains("is not the base-branch synchronization the harness started")
                            && e.getMessage().contains("not the target commit " + targetBefore)
                            && e.getMessage().contains(depClone.toString()));
        }

        Assert.assertTrue("nothing may be pushed for a merge restarted on an agent commit",
                handler.getDependentRepoPushes().isEmpty());
        Assert.assertEquals("origin must not advance to the agent's unvetted commit",
                remoteBefore, git(depBare, "rev-parse", TARGET).trim());
        Assert.assertTrue("the restarted merge must be left uncommitted",
                Files.exists(depClone.resolve(".git/MERGE_HEAD")));
    }

    /**
     * An owner's {@code accepted_merge_resolutions} grant names repository-relative
     * paths without naming a repository, so it is honoured only in the job's
     * primary repository. A dependent repo whose conflicting file has the same
     * relative path as a granted one is not committed on the strength of that
     * grant: the guardrail-rejected resolution is refused, the refusal says why,
     * and nothing is pushed.
     */
    @Test(timeout = 120000)
    public void primaryResolutionGrantDoesNotAcceptDependentPath()
            throws IOException, InterruptedException {
        GitRepositorySetup setup = conflictOnExcludedDependentFile();
        String remoteBefore = git(depBare, "rev-parse", TARGET).trim();

        CodingAgentJob job = job();
        job.operatorGrants().setAcceptedMergeResolutions(List.of("notes.log"), "signature");
        Assert.assertTrue("the grant must accept the path in the primary repository",
                job.operatorGrants().acceptsMergeResolution("notes.log"));

        GitCommitHandler handler = new GitCommitHandler(job);
        try {
            handler.handleDependentRepos(setup);
            Assert.fail("a primary-repository grant must not accept a dependent resolution");
        } catch (RuntimeException e) {
            Assert.assertTrue("the refusal must name the rejected path: " + e.getMessage(),
                    e.getMessage().contains("notes.log"));
            Assert.assertTrue("the refusal must say the grant covers the primary repository only: "
                            + e.getMessage(),
                    e.getMessage().contains("primary repository only")
                            && e.getMessage().contains(depClone.toString()));
        }

        Assert.assertTrue("nothing may be pushed on the strength of another repository's grant",
                handler.getDependentRepoPushes().isEmpty());
        Assert.assertEquals("origin must not advance",
                remoteBefore, git(depBare, "rev-parse", TARGET).trim());
        Assert.assertTrue("the merge must be left uncommitted",
                Files.exists(depClone.resolve(".git/MERGE_HEAD")));
    }

    /**
     * An owner's grant that names the dependent path qualified by the dependent
     * checkout's directory, {@code <repository>:<path>}, accepts the agent's
     * resolution there exactly as a plain path does in the primary repository:
     * the guardrail-rejected resolution is committed, the merge is published so
     * the dependent branch is not left behind its base, and the commit's
     * {@code Merge-Resolution-Accepted} trailer names the qualified path.
     */
    @Test(timeout = 120000)
    public void qualifiedResolutionGrantAcceptsDependentPath()
            throws IOException, InterruptedException {
        GitRepositorySetup setup = conflictOnExcludedDependentFile();
        String granted = depClone.getFileName() + ":notes.log";

        CodingAgentJob job = job();
        job.operatorGrants().setAcceptedMergeResolutions(List.of(granted), "signature");

        GitCommitHandler handler = new GitCommitHandler(job);
        handler.handleDependentRepos(setup);

        Assert.assertEquals("the accepted resolution must be published",
                1, handler.getDependentRepoPushes().size());
        Assert.assertFalse("the merge must be committed",
                Files.exists(depClone.resolve(".git/MERGE_HEAD")));
        Assert.assertEquals("origin must carry the agent's resolution",
                git(depClone, "rev-parse", "HEAD").trim(), git(depBare, "rev-parse", TARGET).trim());
        Assert.assertEquals("the agent's resolution must be what was committed",
                "resolved by the agent\n", git(depClone, "show", "HEAD:notes.log"));
        git(depClone, "merge-base", "--is-ancestor", "origin/master", "HEAD");
        String message = git(depClone, "log", "-1", "--format=%B");
        Assert.assertTrue("the trailer must name the repository-qualified path: " + message,
                message.contains("Merge-Resolution-Accepted:")
                        && message.contains("paths=" + granted));
    }

    /**
     * Leaves {@link #depClone} mid-merge of the base into {@link #TARGET} with a
     * conflict on {@code notes.log}, a path the staging guardrails exclude, and
     * the agent's resolution of it staged, so only an owner grant can commit it.
     *
     * @return the setup that started the merge
     * @throws IOException if a file cannot be written
     * @throws InterruptedException if a git command is interrupted
     */
    private GitRepositorySetup conflictOnExcludedDependentFile()
            throws IOException, InterruptedException {
        git(depPublisher, "pull", "-q", "origin", "master");
        Files.writeString(depPublisher.resolve("notes.log"), "seed\n", StandardCharsets.UTF_8);
        git(depPublisher, "add", "notes.log");
        git(depPublisher, "commit", "-q", "-m", "track notes");
        git(depPublisher, "push", "-q", "origin", "master");

        git(depClone, "fetch", "-q", "origin");
        git(depClone, "checkout", "-q", "-b", TARGET, "origin/master");
        Files.writeString(depClone.resolve("notes.log"), "branch side\n", StandardCharsets.UTF_8);
        git(depClone, "commit", "-q", "-am", "branch edits notes");
        git(depClone, "push", "-q", "origin", TARGET);

        Files.writeString(depPublisher.resolve("notes.log"), "base side\n", StandardCharsets.UTF_8);
        git(depPublisher, "commit", "-q", "-am", "base edits notes");
        git(depPublisher, "push", "-q", "origin", "master");

        GitRepositorySetup setup = preparedSetup(PullRequestDetector.BranchPullRequestState.OPEN);
        setup.prepareDependentReposBranches();
        Assert.assertTrue("the setup must leave the merge in progress",
                Files.exists(depClone.resolve(".git/MERGE_HEAD")));

        Files.writeString(depClone.resolve("notes.log"), "resolved by the agent\n",
                StandardCharsets.UTF_8);
        git(depClone, "add", "notes.log");
        return setup;
    }

    /**
     * A dependent branch whose pull request merged by merge commit, its remote
     * branch still present, is fast-forwarded to the base and published although
     * the agent changes nothing there. The remote branch would otherwise stay
     * behind the base, and the primary repository's build checks it out. The
     * push is a fast-forward, so nothing on {@code origin} is overwritten.
     */
    @Test(timeout = 120000)
    public void mergedBranchFastForwardedWithNoChangeIsPublished()
            throws IOException, InterruptedException {
        // A branch exists on origin, merged into the base, which has advanced past it.
        pushDependentBranchWithOwnCommit("dep-only.txt", "dependent change\n");
        git(depPublisher, "fetch", "-q", "origin");
        git(depPublisher, "pull", "-q", "origin", "master");
        git(depPublisher, "merge", "-q", "--no-ff", "origin/" + TARGET);
        git(depPublisher, "push", "-q", "origin", "master");
        advanceDependentMaster("from-base.txt", "base advanced\n");
        String remoteBefore = git(depBare, "rev-parse", TARGET).trim();

        // Its pull request merged, so the setup fast-forwards the branch to origin/master.
        GitRepositorySetup setup = preparedSetup(PullRequestDetector.BranchPullRequestState.MERGED);
        setup.prepareDependentReposBranches();
        Assert.assertEquals("the stale branch must be reset fresh to origin/master",
                git(depClone, "rev-parse", "origin/master").trim(),
                git(depClone, "rev-parse", "HEAD").trim());

        GitCommitHandler handler = new GitCommitHandler(job());
        handler.handleDependentRepos(setup);

        List<DependentRepoPush> pushes = handler.getDependentRepoPushes();
        Assert.assertEquals("the branch brought up to date must be published", 1, pushes.size());
        String remoteAfter = git(depBare, "rev-parse", TARGET).trim();
        Assert.assertEquals("origin must hold the base's head",
                git(depBare, "rev-parse", "master").trim(), remoteAfter);
        Assert.assertEquals(remoteAfter, pushes.get(0).commitHash());
        Assert.assertTrue("there is nothing on the branch to review", pushes.get(0).onlyBaseContent());
        git(depBare, "merge-base", "--is-ancestor", remoteBefore, remoteAfter);
        Assert.assertFalse("taking on the base's content is not work the job committed",
                handler.hasAnyCommit());
    }

    /**
     * A merge the agent starts in a dependent repo for which the setup recorded
     * no base-branch conflict is not the synchronization the harness created, so
     * it fails the job and pushes nothing: committing and pushing an
     * agent-initiated merge the harness cannot vouch for could leave the branch
     * behind its base or publish unrelated content.
     */
    @Test(timeout = 120000)
    public void unrecordedDependentMergeFailsAndPushesNothing()
            throws IOException, InterruptedException {
        // The branch is up to date with its base, so the setup records no conflict.
        pushDependentBranchWithOwnCommit("dep-only.txt", "dependent change\n");

        GitRepositorySetup setup = preparedSetup(PullRequestDetector.BranchPullRequestState.OPEN);
        setup.prepareDependentReposBranches();
        Assert.assertNull("the setup must have recorded no base sync for this repo",
                setup.dependentSynchronization(depClone.toString()).syncedBaseCommit());
        String remoteBefore = git(depBare, "rev-parse", TARGET).trim();

        // The agent starts an unrelated merge the setup never initiated.
        git(depClone, "checkout", "-q", "-b", "sidework");
        Files.writeString(depClone.resolve("side.txt"), "side work\n", StandardCharsets.UTF_8);
        git(depClone, "add", "side.txt");
        git(depClone, "commit", "-q", "-m", "unrelated side work");
        git(depClone, "checkout", "-q", TARGET);
        git(depClone, "merge", "--no-commit", "--no-ff", "sidework");
        Assert.assertTrue("the unrelated merge must be left in progress",
                Files.exists(depClone.resolve(".git/MERGE_HEAD")));

        GitCommitHandler handler = new GitCommitHandler(job());
        try {
            handler.handleDependentRepos(setup);
            Assert.fail("an unrecorded in-progress dependent merge must fail the job");
        } catch (RuntimeException e) {
            Assert.assertTrue("the failure must name the unrecorded merge and the repo: "
                            + e.getMessage(),
                    e.getMessage().contains("recorded no base-branch synchronization conflict")
                            && e.getMessage().contains(depClone.toString()));
        }

        Assert.assertTrue("nothing may be pushed for an unrecorded merge",
                handler.getDependentRepoPushes().isEmpty());
        Assert.assertEquals("origin must not advance for an agent-initiated merge",
                remoteBefore, git(depBare, "rev-parse", TARGET).trim());
    }

    /**
     * A dependent branch the setup brought up to date with a clean base merge,
     * which the agent then resets away before making a change, fails the job and
     * pushes nothing: the base commit is no longer in {@code HEAD}, so the branch
     * is behind its base exactly as an aborted conflict merge would be. The
     * clean-sync marker alone must not let that change be published.
     */
    @Test(timeout = 120000)
    public void cleanSyncResetAwayThenChangedFailsAndPushesNothing()
            throws IOException, InterruptedException {
        // The branch and the base advance different files, so the base merge is clean.
        pushDependentBranchWithOwnCommit("dep-only.txt", "dependent change\n");
        advanceDependentMaster("from-base.txt", "base advanced\n");

        GitRepositorySetup setup = preparedSetup(PullRequestDetector.BranchPullRequestState.OPEN);
        setup.prepareDependentReposBranches();
        Assert.assertFalse("a clean sync leaves no merge in progress",
                Files.exists(depClone.resolve(".git/MERGE_HEAD")));
        Assert.assertTrue("a completed clean merge is a base sync",
                setup.dependentSynchronization(depClone.toString()).isUnchanged());
        String remoteBefore = git(depBare, "rev-parse", TARGET).trim();

        // The agent resets the clean base-sync merge away, then makes a change.
        git(depClone, "reset", "-q", "--hard", "HEAD~1");
        Assert.assertTrue("resetting the sync away abandons it",
                setup.dependentSynchronization(depClone.toString()).isAbandoned());
        Assert.assertFalse("a reset-away sync is no longer a base sync",
                setup.dependentSynchronization(depClone.toString()).isUnchanged());
        Files.writeString(depClone.resolve("dep-only.txt"), "edited after reset\n",
                StandardCharsets.UTF_8);

        GitCommitHandler handler = new GitCommitHandler(job());
        try {
            handler.handleDependentRepos(setup);
            Assert.fail("a reset-away clean base sync must fail the job");
        } catch (RuntimeException e) {
            Assert.assertTrue("the failure must name the abandoned sync and the repo: "
                            + e.getMessage(),
                    e.getMessage().contains("abandoned")
                            && e.getMessage().contains(depClone.toString()));
        }

        Assert.assertTrue("nothing may be pushed for an abandoned clean sync",
                handler.getDependentRepoPushes().isEmpty());
        Assert.assertEquals("origin must not advance while the branch is behind its base",
                remoteBefore, git(depBare, "rev-parse", TARGET).trim());
    }

    /**
     * A dependent branch the setup brought up to date with a clean base merge,
     * which the agent keeps and then changes further, is committed and pushed:
     * the base commit is still in {@code HEAD}, so the branch is not behind its
     * base and the generalized abandonment check does not reject it.
     */
    @Test(timeout = 120000)
    public void cleanSyncPreservedThenChangedIsPushed()
            throws IOException, InterruptedException {
        pushDependentBranchWithOwnCommit("dep-only.txt", "dependent change\n");
        advanceDependentMaster("from-base.txt", "base advanced\n");

        GitRepositorySetup setup = preparedSetup(PullRequestDetector.BranchPullRequestState.OPEN);
        setup.prepareDependentReposBranches();
        Assert.assertFalse("a clean sync leaves no merge in progress",
                Files.exists(depClone.resolve(".git/MERGE_HEAD")));

        Files.writeString(depClone.resolve("extra.txt"), "agent work\n", StandardCharsets.UTF_8);

        GitCommitHandler handler = new GitCommitHandler(job());
        handler.handleDependentRepos(setup);

        Assert.assertTrue("a preserved clean sync with a change must not be a failure: "
                + handler.getDependentRepoFailures(), handler.getDependentRepoFailures().isEmpty());
        Assert.assertEquals("the clean sync plus further change must be pushed",
                1, handler.getDependentRepoPushes().size());
        Assert.assertEquals("origin must advance to the local HEAD",
                git(depClone, "rev-parse", "HEAD").trim(), git(depBare, "rev-parse", TARGET).trim());
        git(depBare, "merge-base", "--is-ancestor", "master", TARGET);
        Assert.assertTrue("the agent's change on top of the sync is its own work in that repository",
                handler.hasCommittedIn(depClone.toString()));
    }

    /**
     * A clean base sync the setup made, published while the agent changed
     * nothing, is a commit ({@link GitCommitHandler#hasAnyCommit()}) but not
     * the agent's work in that repository: {@link GitCommitHandler#hasCommittedIn}
     * stays false, so review threads on the repository's pull request are not
     * exempted from the completion gate by harness bookkeeping alone.
     */
    @Test(timeout = 120000)
    public void cleanSyncWithNoAgentChangeIsNotTheAgentsWork()
            throws IOException, InterruptedException {
        pushDependentBranchWithOwnCommit("dep-only.txt", "dependent change\n");
        advanceDependentMaster("from-base.txt", "base advanced\n");

        GitRepositorySetup setup = preparedSetup(PullRequestDetector.BranchPullRequestState.OPEN);
        setup.prepareDependentReposBranches();

        GitCommitHandler handler = new GitCommitHandler(job());
        handler.handleDependentRepos(setup);

        Assert.assertTrue("the published base sync is still a commit", handler.hasAnyCommit());
        Assert.assertEquals("the base sync is still published",
                1, handler.getDependentRepoPushes().size());
        Assert.assertFalse("a harness-made base sync is not the agent's work in the repository",
                handler.hasCommittedIn(depClone.toString()));
    }

    /**
     * A conflicting base merge the agent resolves is the agent's work in that
     * repository, so {@link GitCommitHandler#hasCommittedIn} reports it.
     */
    @Test(timeout = 120000)
    public void resolvedConflictIsTheAgentsWork()
            throws IOException, InterruptedException {
        GitRepositorySetup setup = prepareConflictingDependent();
        Files.writeString(depClone.resolve("README.md"), "resolved by the agent\n",
                StandardCharsets.UTF_8);
        git(depClone, "add", "README.md");

        GitCommitHandler handler = new GitCommitHandler(job());
        handler.handleDependentRepos(setup);

        Assert.assertTrue("the agent's conflict resolution is its own work in the repository",
                handler.hasCommittedIn(depClone.toString()));
    }

    // ==================== Fixture helpers ====================

    /**
     * Runs the dependent commit handling and asserts it refuses a recorded merge
     * the agent committed itself: the job fails naming the repo, nothing is
     * pushed, and {@code origin/<target>} stays at {@code remoteBefore}.
     */
    private void assertAgentCommittedMergeRefused(GitRepositorySetup setup, String remoteBefore)
            throws IOException, InterruptedException {
        GitCommitHandler handler = new GitCommitHandler(job());
        try {
            handler.handleDependentRepos(setup);
            Assert.fail("a dependent merge committed by the agent must fail the job");
        } catch (RuntimeException e) {
            Assert.assertTrue("the failure must name the agent-committed merge and the repo: "
                            + e.getMessage(),
                    e.getMessage().contains("committed by the agent")
                            && e.getMessage().contains(depClone.toString()));
        }
        Assert.assertTrue("nothing may be pushed for an agent-committed merge",
                handler.getDependentRepoPushes().isEmpty());
        Assert.assertEquals("origin must not advance to an agent-committed merge",
                remoteBefore, git(depBare, "rev-parse", TARGET).trim());
    }

    /**
     * Runs the dependent commit handling and asserts it refuses a clean base
     * synchronization the agent committed on top of: the job fails naming the
     * repo, nothing is pushed, and {@code origin/<target>} stays at
     * {@code remoteBefore}.
     */
    private void assertAgentCommittedCleanSyncRefused(GitRepositorySetup setup, String remoteBefore)
            throws IOException, InterruptedException {
        GitCommitHandler handler = new GitCommitHandler(job());
        try {
            handler.handleDependentRepos(setup);
            Assert.fail("a commit the agent made on top of a clean sync must fail the job");
        } catch (RuntimeException e) {
            Assert.assertTrue("the failure must name the agent commit on the clean sync and the repo: "
                            + e.getMessage(),
                    e.getMessage().contains("on top of it")
                            && e.getMessage().contains(depClone.toString()));
        }
        Assert.assertTrue("nothing may be pushed for an agent commit on a clean sync",
                handler.getDependentRepoPushes().isEmpty());
        Assert.assertEquals("origin must not advance to an agent commit on a clean sync",
                remoteBefore, git(depBare, "rev-parse", TARGET).trim());
    }

    /**
     * Sets up a dependent repo whose branch and base change {@code README.md}
     * incompatibly, runs the setup so the base-branch merge is left in progress,
     * and returns the setup holding the recorded conflict.
     */
    private GitRepositorySetup prepareConflictingDependent()
            throws IOException, InterruptedException {
        conflictOnReadme(depClone, depPublisher);

        GitRepositorySetup setup = preparedSetup(PullRequestDetector.BranchPullRequestState.OPEN);
        setup.prepareDependentReposBranches();
        return setup;
    }

    /**
     * Pushes {@link #TARGET} from {@code clone} with a {@code README.md} change,
     * then advances the base through {@code publisher} with an incompatible one,
     * so synchronizing the branch with its base conflicts.
     */
    private static void conflictOnReadme(Path clone, Path publisher)
            throws IOException, InterruptedException {
        git(clone, "checkout", "-q", "-b", TARGET, "origin/master");
        Files.writeString(clone.resolve("README.md"), "branch side\n", StandardCharsets.UTF_8);
        git(clone, "commit", "-q", "-am", "branch edits README");
        git(clone, "push", "-q", "origin", TARGET);

        git(publisher, "pull", "-q", "origin", "master");
        Files.writeString(publisher.resolve("README.md"), "base side\n", StandardCharsets.UTF_8);
        git(publisher, "commit", "-q", "-am", "base edits README");
        git(publisher, "push", "-q", "origin", "master");
    }

    /** A setup whose dependent-repo map is populated, with the branch state forced to {@code state}. */
    private GitRepositorySetup preparedSetup(PullRequestDetector.BranchPullRequestState state)
            throws IOException, InterruptedException {
        GitRepositorySetup setup = new GitRepositorySetup(job());
        setup.setBranchStateResolver((url, branch) -> state);
        setup.prepareDependentRepos();
        Assert.assertEquals(Collections.singletonList(depClone.toString()),
                setup.getDependentRepoPaths());
        return setup;
    }

    /** A job working in the primary dir on {@link #TARGET}, pushing to origin, with the dependent repo. */
    private CodingAgentJob job() {
        CodingAgentJob job = new CodingAgentJob("ops", "resolve dependent-repo base-branch conflict");
        job.setWorkingDirectory(working.toString());
        job.setTargetBranch(TARGET);
        job.setBaseBranch("master");
        job.setGitUserName(JOB_NAME);
        job.setGitUserEmail(JOB_EMAIL);
        job.setPushToOrigin(true);
        job.setDependentRepos(Collections.singletonList(DEP_URL));
        return job;
    }

    /**
     * Creates {@link #TARGET} from the dependent origin's master, adds a commit
     * carrying {@code file}, and pushes the branch.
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
     * Commits {@code file} on the dependent origin's master through the publisher
     * clone, so {@code origin/master} advances past the target branch's start.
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
        String[] cmd = new String[args.length + 1];
        cmd[0] = GitOperations.resolveGitCommand();
        System.arraycopy(args, 0, cmd, 1, args.length);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(dir.toFile());
        pb.redirectErrorStream(true);
        GitOperations.augmentPath(pb);
        Process process = pb.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        Assert.assertEquals("git " + String.join(" ", args) + ": " + output, 0, process.waitFor());
        return output;
    }
}
