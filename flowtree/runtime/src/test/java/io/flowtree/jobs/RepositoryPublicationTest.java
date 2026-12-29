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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Runs whole jobs against real local repositories and checks what each leaves
 * on every {@code origin}: a branch brought up to date with its base must be up
 * to date there too, in a dependent repository the job did not change as much
 * as in one it did, and the job's completion event must say what was published.
 *
 * <p>The incident behind these tests: a dependent branch left over from a
 * merged pull request was fast-forwarded to the base in the job's checkout
 * only. Its remote branch stayed behind, and the primary repository's build,
 * which checks that branch out, failed to compile.</p>
 */
public class RepositoryPublicationTest extends TestSuiteBase {

    /** The branch the job targets in every repository. */
    private static final String TARGET = DependentRepoFixture.TARGET;

    /** Real local repositories for one test. */
    private DependentRepoFixture repos;

    /** Creates the primary and dependent repositories. */
    @Before
    public void setUp() throws IOException, InterruptedException {
        repos = DependentRepoFixture.create("publication");
    }

    /** Deletes the repositories. */
    @After
    public void tearDown() throws IOException {
        if (repos != null) repos.close();
    }

    /** A dependent branch with work of its own, only brought up to date, reaches origin with the base in it. */
    @Test(timeout = 120000)
    public void branchOnlyBroughtUpToDateIsPublished() throws IOException, InterruptedException {
        String oldTip = pushEarlierRound("own.txt");
        advanceBase("from-base.txt");

        PublishingJob job = new PublishingJob("sync-only", repos);
        job.run();

        assertRemoteContains("master", oldTip);
        JsonNode push = job.onlyDependentPush();
        Assert.assertEquals(remoteHead(), push.get("commitHash").asText());
        Assert.assertFalse("the branch still has work of its own to review",
                push.path("onlyBaseContent").asBoolean());
    }

    /** The incident: the pull request merged by merge commit and its remote branch is still there. */
    @Test(timeout = 120000)
    public void mergeCommitMergedBranchIsPublished() throws IOException, InterruptedException {
        String oldTip = pushEarlierRound("own.txt");
        mergeEarlierRound();
        advanceBase("from-base.txt");

        PublishingJob job = new PublishingJob("merged", repos);
        job.run();

        assertRemoteContains("master", oldTip);
        assertPublishedAsBaseContent(job);
    }

    /** The pull request was squash-merged: the remote branch takes on the base's content by fast-forward. */
    @Test(timeout = 120000)
    public void squashMergedBranchIsPublishedFresh() throws IOException, InterruptedException {
        String oldTip = pushEarlierRound("first.txt", "second.txt");
        squashEarlierRound();
        retireFromBase("first.txt");

        PublishingJob job = new PublishingJob("squashed", repos);
        job.run();

        assertRemoteContains("master", oldTip);
        assertPublishedAsBaseContent(job);
    }

    /**
     * One job both resets a branch past an unvetted commit and continues it from
     * the base: the second move must not lose the record of the first.
     */
    @Test(timeout = 120000)
    public void unvettedCommitOnSquashMergedBranchStaysInTheCheckout() throws IOException, InterruptedException {
        String oldTip = pushEarlierRound("first.txt", "second.txt");
        squashEarlierRound();
        retireFromBase("first.txt");
        repos.commitFile(repos.depClone, "unvetted.txt", "never reviewed\n", "agent's own commit");
        String unvetted = repos.head(repos.depClone);

        PublishingJob job = new PublishingJob("squashed-unvetted", repos);
        job.run();

        assertRemoteContains("master", oldTip);
        assertPublishedAsBaseContent(job);
        assertKeptOnlyInCheckout(unvetted);
    }

    /** The pull request was rebase-merged onto a base that had moved: the same outcome as a squash merge. */
    @Test(timeout = 120000)
    public void rebaseMergedBranchIsPublishedFresh() throws IOException, InterruptedException {
        String oldTip = pushEarlierRound("first.txt", "second.txt");
        repos.git(repos.depPublisher, "fetch", "-q", "origin");
        advanceBase("before-rebase.txt");
        repos.git(repos.depPublisher, "cherry-pick", "origin/master..origin/" + TARGET);
        retireFromBase("first.txt");

        PublishingJob job = new PublishingJob("rebased", repos);
        job.run();

        assertRemoteContains("master", oldTip);
        assertPublishedAsBaseContent(job);
    }

    /** The event names what was published in the primary repository and in the dependent one. */
    @Test(timeout = 120000)
    public void resultReportsEveryRepository() throws IOException, InterruptedException {
        pushEarlierRound("own.txt");
        advanceBase("from-base.txt");

        PublishingJob job = new PublishingJob("primary-work", repos);
        job.primaryWork = "work.txt";
        job.run();

        JsonNode push = job.onlyDependentPush();
        Assert.assertEquals(DependentRepoFixture.DEP_URL, push.get("repoUrl").asText());
        Assert.assertEquals(TARGET, push.get("branch").asText());
        Assert.assertEquals(remoteHead(), push.get("commitHash").asText());
        JsonNode event = job.completion();
        Assert.assertTrue("the primary push must be reported", event.get("pushed").asBoolean());
        Assert.assertEquals("the reported commit must be what the primary's origin holds",
                repos.git(repos.root.resolve("working.git"), "rev-parse", TARGET).trim(),
                event.get("commitHash").asText());
    }

    /** A merged branch the host deleted stays deleted: no remote branch, so nothing there is behind. */
    @Test(timeout = 120000)
    public void deletedRemoteBranchIsNotRecreated() throws IOException, InterruptedException {
        pushEarlierRound("own.txt");
        mergeEarlierRound();
        advanceBase("from-base.txt");
        repos.git(repos.depPublisher, "push", "-q", "origin", "--delete", TARGET);

        PublishingJob job = new PublishingJob("deleted", repos);
        job.run();

        Assert.assertNotEquals("the finished branch must not be recreated", 0,
                repos.run(repos.depBare, "rev-parse", "--verify", TARGET).exitCode());
        Assert.assertEquals(0, job.completion().path("dependentRepoPushes").size());
    }

    /**
     * A job stopped after preparing the repository leaves the synchronization
     * unpublished in the checkout. The next job starts again from origin,
     * arrives at the same commit and publishes it.
     */
    @Test(timeout = 120000)
    public void synchronizationLeftByAStoppedJobIsPublishedByTheNext()
            throws IOException, InterruptedException {
        String oldTip = pushEarlierRound("own.txt");
        advanceBase("from-base.txt");
        repos.preparedSetup(PullRequestDetector.BranchPullRequestState.OPEN).prepareDependentReposBranches();
        String synchronizedHead = repos.head(repos.depClone);
        Assert.assertEquals("the stopped job published nothing", oldTip, remoteHead());
        // Commit dates have one-second resolution: the next job must run in a later second
        Thread.sleep(1100);

        new PublishingJob("next", repos).run();

        Assert.assertEquals("the merge already made must be published, not a second one",
                synchronizedHead, remoteHead());
        assertRemoteContains("master", oldTip);
    }

    /**
     * A commit an earlier job's agent left on a branch already up to date is not
     * the harness's own, so a job that changes nothing does not publish it.
     */
    @Test(timeout = 120000)
    public void unvettedLocalCommitIsNotPublishedAlone() throws IOException, InterruptedException {
        String oldTip = pushEarlierRound("own.txt");
        repos.commitFile(repos.depClone, "unvetted.txt", "never reviewed\n", "agent's own commit");

        PublishingJob job = new PublishingJob("unvetted", repos);
        job.run();

        Assert.assertEquals(oldTip, remoteHead());
        Assert.assertEquals(0, job.completion().path("dependentRepoPushes").size());
    }

    /** A commit the agent makes itself on a branch fast-forwarded to the base is refused, as on a merged one. */
    @Test(timeout = 120000)
    public void agentCommitOnFastForwardedBranchIsRefused() throws IOException, InterruptedException {
        String oldTip = pushEarlierRound("own.txt");
        mergeEarlierRound();
        advanceBase("from-base.txt");

        assertAgentCommitRefused("agent-commit", oldTip);
    }

    /** A commit the agent makes on a synchronization taken over from a stopped job is refused as on a new one. */
    @Test(timeout = 120000)
    public void agentCommitOnResumedSynchronizationIsRefused() throws IOException, InterruptedException {
        String oldTip = pushEarlierRound("own.txt");
        advanceBase("from-base.txt");
        repos.preparedSetup(PullRequestDetector.BranchPullRequestState.OPEN).prepareDependentReposBranches();

        assertAgentCommitRefused("resumed-commit", oldTip);
    }

    /** A commit the agent makes on a branch that needed no synchronization is refused, not left silently local. */
    @Test(timeout = 120000)
    public void agentCommitOnUpToDateBranchIsRefused() throws IOException, InterruptedException {
        assertAgentCommitRefused("up-to-date-commit", pushEarlierRound("own.txt"));
    }

    /**
     * A commit an earlier job was refused for is not carried to origin by the
     * next job's merge of a base that moved since: the branch starts again from
     * origin, and the commit stays reachable in the checkout.
     */
    @Test(timeout = 120000)
    public void unvettedLocalCommitIsNotPublishedUnderALaterMerge() throws IOException, InterruptedException {
        String oldTip = pushEarlierRound("own.txt");
        repos.commitFile(repos.depClone, "unvetted.txt", "never reviewed\n", "agent's own commit");
        String unvetted = repos.head(repos.depClone);
        advanceBase("from-base.txt");

        PublishingJob job = new PublishingJob("merge-over-unvetted", repos);
        job.run();

        assertRemoteContains("master", oldTip);
        Assert.assertEquals(remoteHead(), job.onlyDependentPush().get("commitHash").asText());
        assertKeptOnlyInCheckout(unvetted);
    }

    /**
     * Commits that cancel each other out leave the branch with exactly the
     * base's content, which says nothing about who made them: they are not
     * published either.
     */
    @Test(timeout = 120000)
    public void unvettedCommitsWithTheBasesContentAreNotPublished() throws IOException, InterruptedException {
        String oldTip = pushEarlierRound("own.txt");
        mergeEarlierRound();
        advanceBase("from-base.txt");
        repos.git(repos.depClone, "pull", "-q", "--ff-only", "origin", "master");
        repos.commitFile(repos.depClone, "unvetted.txt", "never reviewed\n", "agent's own commit");
        repos.git(repos.depClone, "rm", "-q", "unvetted.txt");
        repos.git(repos.depClone, "commit", "-q", "-m", "agent takes it back");
        String unvetted = repos.head(repos.depClone);

        PublishingJob job = new PublishingJob("cancelled-out", repos);
        job.run();

        assertRemoteContains("master", oldTip);
        assertPublishedAsBaseContent(job);
        assertKeptOnlyInCheckout(unvetted);
    }

    /**
     * No ref an agent writes in the checkout vouches for its commit: a later job
     * does not publish it, whatever harness ref names it.
     */
    @Test(timeout = 120000)
    public void unvettedCommitNamedByAHarnessRefIsNotPublished() throws IOException, InterruptedException {
        String oldTip = pushEarlierRound("own.txt");
        advanceBase("from-base.txt");
        repos.preparedSetup(PullRequestDetector.BranchPullRequestState.OPEN).prepareDependentReposBranches();
        repos.commitFile(repos.depClone, "unvetted.txt", "never reviewed\n", "agent's own commit");
        String unvetted = repos.head(repos.depClone);
        repos.git(repos.depClone, "update-ref", "refs/flowtree/synced/" + TARGET, unvetted);

        PublishingJob job = new PublishingJob("forged-ref", repos);
        job.run();

        assertRemoteContains("master", oldTip);
        Assert.assertEquals(remoteHead(), job.onlyDependentPush().get("commitHash").asText());
        assertKeptOnlyInCheckout(unvetted);
    }

    /**
     * A dry run does not publish, so it discards no local commit, and it leaves
     * the primary repository's checked-out branch alone when that is not the
     * job's branch.
     */
    @Test(timeout = 120000)
    public void dryRunMovesNoBranchItWouldNotPublish() throws IOException, InterruptedException {
        String oldTip = pushEarlierRound("own.txt");
        repos.commitFile(repos.depClone, "local.txt", "local work\n", "an earlier job's commit");
        String local = repos.head(repos.depClone);
        repos.git(repos.working, "push", "-q", "origin", "origin/master:refs/heads/" + TARGET);
        repos.commitFile(repos.working, "other.txt", "another branch's work\n", "work on another branch");
        String checkedOut = repos.head(repos.working);

        PublishingJob job = new PublishingJob("dry-run", repos);
        job.setDryRun(true);
        GitRepositorySetup setup = new GitRepositorySetup(job);
        setup.prepareDependentRepos();
        setup.prepare();
        setup.prepareDependentReposBranches();

        Assert.assertEquals("the checked-out branch is not the job's to move", checkedOut, repos.head(repos.working));
        Assert.assertEquals("the local commit must stay on the branch", local, repos.head(repos.depClone));
        Assert.assertEquals(oldTip, remoteHead());
    }

    /** A job that does not push leaves its commits in the checkout, so the next such job continues from them. */
    @Test(timeout = 120000)
    public void localCommitIsKeptForAJobThatDoesNotPush() throws IOException, InterruptedException {
        String oldTip = pushEarlierRound("own.txt");
        repos.commitFile(repos.depClone, "local.txt", "local work\n", "an earlier job's commit");
        String local = repos.head(repos.depClone);
        advanceBase("from-base.txt");

        PublishingJob job = new PublishingJob("local-only", repos);
        job.setPushToOrigin(false);
        job.run();

        Assert.assertEquals("SUCCESS", job.completion().get("status").asText());
        Assert.assertTrue(repos.isAncestor(repos.depClone, local, "HEAD"));
        Assert.assertTrue(repos.isAncestor(repos.depClone, "origin/master", "HEAD"));
        Assert.assertEquals(oldTip, remoteHead());

        PublishingJob pushing = new PublishingJob("pushing-after", repos);
        pushing.run();

        assertRemoteContains("master", oldTip);
        Assert.assertEquals(remoteHead(), pushing.onlyDependentPush().get("commitHash").asText());
        assertKeptOnlyInCheckout(local);
    }

    /**
     * A dependent repository whose default branch is not named as the job's base
     * is brought up to date with its own default branch, and published.
     */
    @Test(timeout = 120000)
    public void branchIsSynchronizedWithTheRepositorysOwnDefaultBranch() throws IOException, InterruptedException {
        String oldTip = pushEarlierRound("own.txt");
        advanceBase("from-base.txt");
        repos.git(repos.depBare, "branch", "-m", "master", "main");
        repos.git(repos.depBare, "symbolic-ref", "HEAD", "refs/heads/main");
        repos.git(repos.depClone, "fetch", "-q", "--prune", "origin");
        repos.git(repos.depClone, "remote", "set-head", "origin", "main");

        GitRepositorySetup setup = repos.preparedSetup(PullRequestDetector.BranchPullRequestState.CLOSED);
        setup.prepareDependentReposBranches();
        Assert.assertEquals("the agent must be told the base this repository really has", "origin/main",
                setup.mergeConflictSummary().dependentLeftovers().get(0).remoteBase());

        PublishingJob job = new PublishingJob("other-default", repos);
        job.run();

        assertRemoteContains("main", oldTip);
        Assert.assertEquals(remoteHead(), job.onlyDependentPush().get("commitHash").asText());
    }

    /**
     * The primary repository goes through the same synchronization: a branch
     * whose pull request was squash-merged continues from the base, and the
     * job's work is published on top without the retired file.
     */
    @Test(timeout = 120000)
    public void squashMergedPrimaryBranchIsPublishedFresh() throws IOException, InterruptedException {
        Path working = repos.working;
        repos.git(working, "checkout", "-q", "-b", TARGET, "origin/master");
        repos.commitFile(working, "own.txt", "earlier round\n", "earlier round");
        repos.git(working, "push", "-q", "origin", TARGET);
        String oldTip = repos.head(working);
        repos.git(working, "checkout", "-q", "master");
        repos.git(working, "merge", "-q", "--squash", TARGET);
        repos.git(working, "commit", "-q", "-m", "squash of the earlier round");
        repos.git(working, "rm", "-q", "own.txt");
        repos.git(working, "commit", "-q", "-m", "retire own.txt");
        repos.git(working, "push", "-q", "origin", "master");

        PublishingJob job = new PublishingJob("primary-squashed", repos);
        job.primaryWork = "work.txt";
        job.run();

        Assert.assertEquals("SUCCESS", job.completion().get("status").asText());
        Path bare = repos.root.resolve("working.git");
        Assert.assertTrue(repos.isAncestor(bare, "master", TARGET));
        Assert.assertTrue("the push must be a fast-forward", repos.isAncestor(bare, oldTip, TARGET));
        Assert.assertEquals("only this job's work may differ from the base", "work.txt",
                repos.git(bare, "diff", "--name-only", "master", TARGET).trim());
    }

    /** Pushes {@link #TARGET} in the dependent repository with one commit per file, and returns its tip. */
    private String pushEarlierRound(String... files) throws IOException, InterruptedException {
        repos.git(repos.depClone, "checkout", "-q", "-b", TARGET, "origin/master");
        for (String file : files) {
            repos.commitFile(repos.depClone, file, "earlier round\n", "add " + file);
        }
        repos.git(repos.depClone, "push", "-q", "origin", TARGET);
        return repos.head(repos.depClone);
    }

    /** Merges the pushed {@link #TARGET} into the dependent repository's base with a merge commit. */
    private void mergeEarlierRound() throws IOException, InterruptedException {
        repos.git(repos.depPublisher, "fetch", "-q", "origin");
        repos.git(repos.depPublisher, "merge", "-q", "--no-ff", "origin/" + TARGET);
    }

    /** Squash-merges the pushed {@link #TARGET} into the dependent repository's base. */
    private void squashEarlierRound() throws IOException, InterruptedException {
        repos.git(repos.depPublisher, "fetch", "-q", "origin");
        repos.git(repos.depPublisher, "merge", "-q", "--squash", "origin/" + TARGET);
        repos.git(repos.depPublisher, "commit", "-q", "-m", "squash of the earlier round");
    }

    /** Commits {@code file} on the dependent repository's base and pushes the base. */
    private void advanceBase(String file) throws IOException, InterruptedException {
        repos.commitFile(repos.depPublisher, file, "from the base\n", "advance the base");
        repos.git(repos.depPublisher, "push", "-q", "origin", "HEAD:master");
    }

    /** Removes {@code file} from the dependent repository's base and pushes the base. */
    private void retireFromBase(String file) throws IOException, InterruptedException {
        repos.git(repos.depPublisher, "rm", "-q", file);
        repos.git(repos.depPublisher, "commit", "-q", "-m", "retire " + file);
        repos.git(repos.depPublisher, "push", "-q", "origin", "HEAD:master");
    }

    /** Returns the head of {@link #TARGET} on the dependent repository's origin. */
    private String remoteHead() throws IOException, InterruptedException {
        return repos.git(repos.depBare, "rev-parse", TARGET).trim();
    }

    /**
     * Runs a job whose agent commits in the dependent repository itself, and
     * asserts it fails and leaves the remote branch at {@code remoteTip}.
     */
    private void assertAgentCommitRefused(String taskId, String remoteTip) throws IOException, InterruptedException {
        PublishingJob job = new PublishingJob(taskId, repos);
        job.dependentCommit = "unvetted.txt";
        job.run();

        JsonNode event = job.completion();
        Assert.assertEquals("FAILED", event.get("status").asText());
        Assert.assertTrue(event.toString(),
                event.path("errorMessage").asText().contains("bypassed the staging guardrails"));
        Assert.assertEquals("nothing may be pushed", remoteTip, remoteHead());
    }

    /** Asserts {@code commit} did not reach the dependent origin and is still reachable from a ref in the checkout. */
    private void assertKeptOnlyInCheckout(String commit) throws IOException, InterruptedException {
        Assert.assertNotEquals("the commit must not reach origin", 0,
                repos.run(repos.depBare, "cat-file", "-e", commit).exitCode());
        Assert.assertFalse("the commit must stay reachable in the checkout",
                repos.git(repos.depClone, "for-each-ref", "--contains", commit,
                        "refs/flowtree/replaced/").isBlank());
    }

    /** Asserts the dependent repository's remote branch contains each of {@code revisions}. */
    private void assertRemoteContains(String... revisions) throws IOException, InterruptedException {
        for (String revision : revisions) {
            Assert.assertTrue("the remote branch must contain " + revision,
                    repos.isAncestor(repos.depBare, revision, TARGET));
        }
    }

    /**
     * Asserts the remote branch has exactly the base's content, so no file the
     * base has since retired came back, and that the job reported the push as
     * no work of its own.
     */
    private void assertPublishedAsBaseContent(PublishingJob job) throws IOException, InterruptedException {
        Assert.assertEquals("the published branch must differ from the base in nothing", "",
                repos.git(repos.depBare, "diff", "--name-only", "master", TARGET).trim());
        JsonNode push = job.onlyDependentPush();
        Assert.assertEquals(remoteHead(), push.get("commitHash").asText());
        Assert.assertTrue(push.path("onlyBaseContent").asBoolean());
        List<DependentRepoPush> received = DependentRepoPush.listFromJson(job.completion().toString());
        Assert.assertEquals(List.of(new DependentRepoPush(
                DependentRepoFixture.DEP_URL, TARGET, remoteHead(), true)), received);
        JobCompletionEvent event = JobCompletionEvent.success("job", "review")
                .withGitInfo(TARGET, null, List.of(), List.of(), job.completion().get("pushed").asBoolean())
                .withDependentRepoPushes(received);
        Assert.assertTrue("a branch only brought up to date is not a change the job made",
                event.isSuccessWithoutChanges());
    }

    /** A job on {@link #TARGET} whose agent does only what the test scripts. */
    private static final class PublishingJob extends GitManagedJob {

        /** The repositories the job works in. */
        private final DependentRepoFixture repos;

        /** The JSON of every status event the job posted. */
        private final List<String> events = new ArrayList<>();

        /** File the agent leaves uncommitted in the primary repository, or {@code null}. */
        private String primaryWork;

        /** File the agent commits itself in the dependent repository, or {@code null}. */
        private String dependentCommit;

        /**
         * Creates the job.
         *
         * @param taskId the job id
         * @param repos  the repositories
         */
        PublishingJob(String taskId, DependentRepoFixture repos) {
            super(taskId);
            this.repos = repos;
            setWorkingDirectory(repos.working.toString());
            setTargetBranch(TARGET);
            setBaseBranch("master");
            setPushToOrigin(true);
            setGitUserName("Fixture Identity");
            setGitUserEmail("fixture@example.com");
            setDependentRepos(List.of(DependentRepoFixture.DEP_URL));
            setWorkstreamUrl("http://127.0.0.1:9/api/workstreams/ws/jobs/" + taskId);
        }

        @Override
        protected void doWork() {
            try {
                if (primaryWork != null) repos.write(repos.working, primaryWork, "this job's work\n");
                if (dependentCommit != null) {
                    repos.commitFile(repos.depClone, dependentCommit, "unvetted\n", "agent's own commit");
                }
            } catch (IOException | InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public String getTaskString() {
            return getTaskId();
        }

        @Override
        protected void postJson(String url, String json) {
            events.add(json);
        }

        /** Returns the job's completion event. */
        JsonNode completion() throws IOException {
            Assert.assertFalse("the job must report its completion", events.isEmpty());
            return new ObjectMapper().readTree(events.get(events.size() - 1));
        }

        /** Returns the single dependent push of a job that succeeded. */
        JsonNode onlyDependentPush() throws IOException {
            JsonNode event = completion();
            Assert.assertEquals(event.toString(), "SUCCESS", event.get("status").asText());
            Assert.assertEquals("one dependent push must be reported", 1, event.path("dependentRepoPushes").size());
            return event.get("dependentRepoPushes").get(0);
        }
    }
}
