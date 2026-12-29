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
import java.util.ArrayList;
import java.util.List;

/**
 * Reproduces, end to end against real local git repositories, a job on a
 * reused workstream whose dependent repository still holds the same-named
 * branch from an earlier round of work, and pins that such a job publishes its
 * work in the dependent repository without any person running git.
 *
 * <p>The incident this guards against: an earlier round's dependent branch held
 * one commit that the base branch had superseded with a different version of
 * the same change, and its pull request had been closed. The setup restarted
 * the branch from the base locally only, so the job's push was rejected by the
 * old remote head, the push reconciliation merged that head back in, and the
 * resulting conflict on a test file failed the finished job at push and left
 * the workstream unable to publish. The shapes covered here are that superseded
 * leftover, a leftover whose work landed in the base through a squash merge, a
 * leftover holding a commit the base does not have, and a dependent checkout
 * left mid-merge by such a failed job.</p>
 *
 * <p>Each test plays the agent itself: it resolves any conflict the setup hands
 * it at the start the way its instructions say (resolve, then {@code git add}),
 * writes a new file of work, and then runs the harness's commit and push.</p>
 */
public class DependentLeftoverBranchTest extends TestSuiteBase {

    /** The file both the earlier round and the base branch changed. */
    private static final String SHARED_FILE = "Shared.java";

    /** The new file the simulated agent writes as this job's work. */
    private static final String WORK_FILE = "work.txt";

    /** Real local repositories for one test. */
    private DependentRepoFixture repos;

    /** Creates the primary and dependent repositories. */
    @Before
    public void setUp() throws IOException, InterruptedException {
        repos = DependentRepoFixture.create("dep-leftover");
    }

    /** Deletes the repositories. */
    @After
    public void tearDown() throws IOException {
        if (repos != null) repos.close();
    }

    /**
     * The incident: the earlier round's branch holds one commit the base
     * superseded with a different version of the same change, and its pull
     * request was closed. The difference is handed to the agent when the job
     * starts, the agent's resolution is committed by the harness, and the push
     * succeeds as a fast-forward that keeps the old commit and is not behind
     * the base. No conflict ever reaches the push.
     */
    @Test(timeout = 120000)
    public void supersededLeftoverIsHandedToAgentAtStartAndPublishes()
            throws IOException, InterruptedException {
        String oldTip = leftoverSupersededByBase();

        GitRepositorySetup setup = repos.preparedSetup(PullRequestDetector.BranchPullRequestState.CLOSED);
        setup.prepareDependentReposBranches();

        List<DependentMergeConflict> conflicts = setup.getDependentMergeConflicts();
        Assert.assertEquals("the leftover's difference from the base must be handed to the agent"
                + " when the job starts", 1, conflicts.size());
        Assert.assertTrue("the conflicted file must be named: " + conflicts.get(0).conflictFiles(),
                conflicts.get(0).conflictFiles().contains(SHARED_FILE));

        DependentRepoFixture.ScriptedAgentJob job = playAgentAndPublish(setup);

        assertPublishedWithWork(job, oldTip);
        Assert.assertEquals("the agent's resolution (the base's version) must be published",
                "ported on the base\n", repos.git(repos.depBare, "show", DependentRepoFixture.TARGET
                        + ":" + SHARED_FILE));
    }

    /**
     * An earlier round of two commits landed in the base through a squash
     * merge and the base then edited one of its files again. Everything on the
     * branch is in the base, so the setup starts the branch from the base again
     * without asking the agent anything, keeps the old tip as an ancestor so
     * it can always be found, and the job's push is a fast-forward.
     */
    @Test(timeout = 120000)
    public void squashMergedLeftoverRestartsFromBaseKeepingOldTip()
            throws IOException, InterruptedException {
        repos.git(repos.depClone, "checkout", "-q", "-b", DependentRepoFixture.TARGET, "origin/master");
        repos.commitFile(repos.depClone, "a.txt", "first\n", "add a");
        repos.commitFile(repos.depClone, "b.txt", "second\n", "add b");
        repos.git(repos.depClone, "push", "-q", "origin", DependentRepoFixture.TARGET);
        String oldTip = repos.head(repos.depClone);

        repos.git(repos.depPublisher, "fetch", "-q", "origin");
        repos.git(repos.depPublisher, "merge", "-q", "--squash", "origin/" + DependentRepoFixture.TARGET);
        repos.git(repos.depPublisher, "commit", "-q", "-m", "squash of the earlier round");
        repos.commitFile(repos.depPublisher, "a.txt", "edited after landing\n", "follow-up edit");
        repos.git(repos.depPublisher, "push", "-q", "origin", "master");

        GitRepositorySetup setup = repos.preparedSetup(PullRequestDetector.BranchPullRequestState.MERGED);
        setup.prepareDependentReposBranches();

        Assert.assertTrue("a leftover wholly in the base needs no resolution",
                setup.getDependentMergeConflicts().isEmpty());
        Assert.assertEquals("the restarted branch must have exactly the base's content",
                repos.git(repos.depClone, "rev-parse", "origin/master^{tree}").trim(),
                repos.git(repos.depClone, "rev-parse", "HEAD^{tree}").trim());
        Assert.assertTrue("the old tip must stay an ancestor so it can be found again",
                repos.isAncestor(repos.depClone, oldTip, "HEAD"));

        DependentRepoFixture.ScriptedAgentJob job = playAgentAndPublish(setup);

        assertPublishedWithWork(job, oldTip);
        Assert.assertEquals("the base's later edit must be published, not the leftover's version",
                "edited after landing\n", repos.git(repos.depBare, "show",
                        DependentRepoFixture.TARGET + ":a.txt"));
    }

    /**
     * A job that ends after preparing the dependent repository and before
     * publishing leaves the restart commit local. The next job finds the branch
     * already continuing from the base and keeps it exactly as it is: no second
     * restart commit is stacked on the first, and that job still publishes its
     * work as a fast-forward.
     */
    @Test(timeout = 120000)
    public void unpublishedRestartIsNotRestartedAgain() throws IOException, InterruptedException {
        repos.git(repos.depClone, "checkout", "-q", "-b", DependentRepoFixture.TARGET, "origin/master");
        repos.commitFile(repos.depClone, "a.txt", "first\n", "add a");
        repos.git(repos.depClone, "push", "-q", "origin", DependentRepoFixture.TARGET);
        String oldTip = repos.head(repos.depClone);
        repos.git(repos.depPublisher, "fetch", "-q", "origin");
        repos.git(repos.depPublisher, "merge", "-q", "--squash", "origin/" + DependentRepoFixture.TARGET);
        repos.git(repos.depPublisher, "commit", "-q", "-m", "squash of the earlier round");
        repos.git(repos.depPublisher, "push", "-q", "origin", "master");

        repos.preparedSetup(PullRequestDetector.BranchPullRequestState.MERGED).prepareDependentReposBranches();
        String restart = repos.head(repos.depClone);
        Assert.assertNotEquals("the first job must continue the branch from the base", oldTip, restart);
        Assert.assertEquals("preparing the branch must not publish anything", oldTip,
                repos.git(repos.depBare, "rev-parse", DependentRepoFixture.TARGET).trim());

        GitRepositorySetup next = repos.preparedSetup(PullRequestDetector.BranchPullRequestState.MERGED);
        next.prepareDependentReposBranches();

        Assert.assertEquals("the unpublished restart must be kept, not restarted again",
                restart, repos.head(repos.depClone));
        Assert.assertEquals("the second job must answer for the restart it took over", restart,
                next.dependentSynchronization(repos.depClone.toString()).syncedBaseCommit());
        Assert.assertTrue("a branch already at the base's content needs no resolution",
                next.getDependentMergeConflicts().isEmpty());

        DependentRepoFixture.ScriptedAgentJob job = playAgentAndPublish(next);

        assertPublishedWithWork(job, oldTip);
        Assert.assertEquals("exactly one restart commit may be published", "1",
                repos.git(repos.depBare, "rev-list", "--count", "--grep=^Continue ",
                        oldTip + ".." + DependentRepoFixture.TARGET).trim());
    }

    /**
     * An earlier round whose branch holds one commit the base does not have is
     * never restarted: the commit is kept, the base is merged in, and the job
     * publishes its work on top of both.
     */
    @Test(timeout = 120000)
    public void leftoverCommitNotInBaseIsKept() throws IOException, InterruptedException {
        repos.git(repos.depClone, "checkout", "-q", "-b", DependentRepoFixture.TARGET, "origin/master");
        repos.commitFile(repos.depClone, "extra.txt", "not in the base\n", "earlier round's own work");
        repos.git(repos.depClone, "push", "-q", "origin", DependentRepoFixture.TARGET);
        String oldTip = repos.head(repos.depClone);
        repos.commitFile(repos.depPublisher, "from-base.txt", "base advanced\n", "advance the base");
        repos.git(repos.depPublisher, "push", "-q", "origin", "master");

        GitRepositorySetup setup = repos.preparedSetup(PullRequestDetector.BranchPullRequestState.CLOSED);
        setup.prepareDependentReposBranches();

        Assert.assertTrue("the commit not in the base must be kept",
                repos.isAncestor(repos.depClone, oldTip, "HEAD"));
        Assert.assertTrue("the base must be merged in",
                repos.isAncestor(repos.depClone, "origin/master", "HEAD"));
        String prompt = new InstructionPromptBuilder().setPrompt("work")
                .setBaseBranch("master").setTargetBranch(DependentRepoFixture.TARGET)
                .setMergeConflicts(setup.mergeConflictSummary()).build();
        Assert.assertTrue("the agent must be told, before it starts, which earlier commit is kept: " + prompt,
                prompt.contains("Earlier Work in Dependent Repositories")
                        && prompt.contains("earlier round's own work")
                        && prompt.contains(repos.depClone.toString()));

        DependentRepoFixture.ScriptedAgentJob job = playAgentAndPublish(setup);

        assertPublishedWithWork(job, oldTip);
        Assert.assertEquals("the kept commit's file must be published", "not in the base\n",
                repos.git(repos.depBare, "show", DependentRepoFixture.TARGET + ":extra.txt"));
    }

    /**
     * A dependent checkout in the state a failed job of the incident left it:
     * its own work committed locally on the base but never pushed, and the push
     * reconciliation's merge of the old remote head left unresolved. The next
     * job on the workstream starts cleanly, publishes, and the failed job's
     * unpublished commit is still reachable from a ref, not discarded.
     */
    @Test(timeout = 120000)
    public void strandedCheckoutRecoversOnNextJob() throws IOException, InterruptedException {
        String oldTip = leftoverSupersededByBase();
        repos.git(repos.depClone, "fetch", "-q", "origin");
        repos.git(repos.depClone, "reset", "-q", "--hard", "origin/master");
        repos.commitFile(repos.depClone, "failed-job.txt", "the failed job's work\n", "unpublished work");
        String unpublished = repos.head(repos.depClone);
        Assert.assertNotEquals("the stranded checkout's merge must conflict", 0,
                repos.run(repos.depClone, "merge", "origin/" + DependentRepoFixture.TARGET).exitCode());

        GitRepositorySetup setup = repos.preparedSetup(PullRequestDetector.BranchPullRequestState.CLOSED);
        setup.prepareDependentReposBranches();

        DependentRepoFixture.ScriptedAgentJob job = playAgentAndPublish(setup);

        assertPublishedWithWork(job, oldTip);
        Assert.assertFalse("the failed job's unpublished commit must still be reachable from a ref",
                repos.git(repos.depClone, "for-each-ref", "--contains", unpublished,
                        "--format=%(refname)").isBlank());
    }

    /**
     * A job that commits work in the dependent repository and then fails
     * before publishing it has that commit pushed to {@code rescue/<jobId>} in
     * the dependent repository's own origin, and its failure message names, for
     * that repository, the rescue branch, the working branch's state and the next
     * step, under a first line saying no person's git step is needed. The next
     * job on the workstream then publishes without anyone running git, and the
     * failed job's commit is still reachable.
     */
    @Test(timeout = 120000)
    public void failedJobRescuesDependentWorkAndNextJobPublishes() throws IOException, InterruptedException {
        String oldTip = leftoverSupersededByBase();
        FailingJob failed = new FailingJob("job-dependent-failed", repos);
        failed.run();

        String message = failed.errorMessage();
        String rescue = WorkingTreeRescue.BRANCH_PREFIX + "job-dependent-failed";
        Assert.assertTrue("the dependent repository's work must be pushed to its own rescue branch",
                repos.run(repos.depBare, "rev-parse", "--verify", rescue).exitCode() == 0);
        Assert.assertEquals("the rescue must carry the failed job's commit", "the failed job's work\n",
                repos.git(repos.depBare, "show", rescue + ":failed-job.txt"));
        Assert.assertTrue("the failure must say no person's git step is needed: " + message,
                message.contains("No git step by a person is needed"));
        Assert.assertTrue("the failure must name the repository and its rescue branch: " + message,
                message.contains(repos.depClone + ": ") && message.contains(rescue));
        Assert.assertTrue("the failure must describe the working branch and the next step: " + message,
                message.contains("Working branch " + DependentRepoFixture.TARGET)
                        && message.contains("Next step: none is needed"));
        String unpublished = repos.git(repos.depBare, "rev-parse", rescue + "^").trim();

        GitRepositorySetup setup = repos.preparedSetup(PullRequestDetector.BranchPullRequestState.CLOSED);
        setup.prepareDependentReposBranches();
        DependentRepoFixture.ScriptedAgentJob next = playAgentAndPublish(setup);

        assertPublishedWithWork(next, oldTip);
        Assert.assertFalse("the failed job's commit must still be reachable from a ref",
                repos.git(repos.depClone, "for-each-ref", "--contains", unpublished,
                        "--format=%(refname)").isBlank());
    }

    /**
     * A job whose work commits in the dependent repository and then throws, as
     * a job does whose harness fails after the agent's work; it records the
     * error message of the completion event it reports.
     */
    private static final class FailingJob extends GitManagedJob {

        /** The repositories the job works in. */
        private final DependentRepoFixture repos;

        /** The JSON of every status event the job posted. */
        private final List<String> events = new ArrayList<>();

        /**
         * Creates the job.
         *
         * @param taskId the job id
         * @param repos  the repositories
         */
        FailingJob(String taskId, DependentRepoFixture repos) {
            super(taskId);
            this.repos = repos;
            setWorkingDirectory(repos.working.toString());
            setTargetBranch(DependentRepoFixture.TARGET);
            setBaseBranch("master");
            setPushToOrigin(true);
            setGitUserName("Fixture Identity");
            setGitUserEmail("fixture@example.com");
            setDependentRepos(List.of(DependentRepoFixture.DEP_URL));
            setWorkstreamUrl("http://127.0.0.1:9/api/workstreams/ws-dependent/jobs/" + taskId);
        }

        /** Resolves the start conflict to the base's version, commits work in the dependent checkout, then fails. */
        @Override
        protected void doWork() {
            try {
                repos.write(repos.depClone, SHARED_FILE,
                        repos.git(repos.depClone, "show", "origin/master:" + SHARED_FILE));
                repos.git(repos.depClone, "add", SHARED_FILE);
                repos.commitFile(repos.depClone, "failed-job.txt", "the failed job's work\n", "unpublished work");
            } catch (IOException | InterruptedException e) {
                throw new IllegalStateException(e);
            }
            throw new IllegalStateException("harness failure after the work was committed");
        }

        @Override
        public String getTaskString() {
            return getTaskId();
        }

        @Override
        protected void postJson(String url, String json) {
            events.add(json);
        }

        /**
         * Returns the error message of the job's last status event.
         *
         * @return the error message
         */
        String errorMessage() throws IOException {
            Assert.assertFalse("the job must report its completion", events.isEmpty());
            JsonNode event = new ObjectMapper().readTree(events.get(events.size() - 1));
            Assert.assertEquals("FAILED", event.get("status").asText());
            return event.get("errorMessage").asText();
        }
    }

    /**
     * Builds the incident's shape: the base and the earlier round's branch each
     * changed {@link #SHARED_FILE} differently after it was added to the base,
     * the branch holding exactly one commit the base does not have.
     *
     * @return the earlier round's branch tip
     */
    private String leftoverSupersededByBase() throws IOException, InterruptedException {
        repos.commitFile(repos.depPublisher, SHARED_FILE, "original\n", "add the shared file");
        repos.git(repos.depPublisher, "push", "-q", "origin", "master");
        repos.git(repos.depClone, "fetch", "-q", "origin");
        repos.git(repos.depClone, "checkout", "-q", "-b", DependentRepoFixture.TARGET, "origin/master");
        repos.commitFile(repos.depClone, SHARED_FILE, "ported on the branch\n", "port on the branch");
        repos.git(repos.depClone, "push", "-q", "origin", DependentRepoFixture.TARGET);
        repos.commitFile(repos.depPublisher, SHARED_FILE, "ported on the base\n", "port on the base");
        repos.git(repos.depPublisher, "push", "-q", "origin", "master");
        return repos.head(repos.depClone);
    }

    /**
     * Plays the agent — resolves every conflict the setup handed it to the
     * base's version and stages it, then writes {@link #WORK_FILE} — and runs
     * the harness's dependent commit and push.
     *
     * @param setup the prepared setup
     * @return the job, whose push-conflict hook records whether it was needed
     */
    private DependentRepoFixture.ScriptedAgentJob playAgentAndPublish(GitRepositorySetup setup)
            throws IOException, InterruptedException {
        for (DependentMergeConflict conflict : setup.getDependentMergeConflicts()) {
            for (String file : conflict.conflictFiles()) {
                repos.write(repos.depClone, file,
                        repos.git(repos.depClone, "show", conflict.mergeParent() + ":" + file));
                repos.git(repos.depClone, "add", file);
            }
        }
        repos.write(repos.depClone, WORK_FILE, "this job's work\n");

        DependentRepoFixture.ScriptedAgentJob job = repos.job();
        GitCommitHandler handler = new GitCommitHandler(job);
        handler.handleDependentRepos(setup);
        Assert.assertTrue("nothing may be left unpublished: " + handler.getDependentRepoFailures(),
                handler.getDependentRepoFailures().isEmpty());
        Assert.assertEquals("the dependent repository must be pushed",
                1, handler.getDependentRepoPushes().size());
        return job;
    }

    /**
     * Asserts the dependent branch was published with the job's work, as a
     * fast-forward over the earlier round's tip, not behind the base, and
     * without any conflict reaching the push.
     */
    private void assertPublishedWithWork(DependentRepoFixture.ScriptedAgentJob job, String oldTip)
            throws IOException, InterruptedException {
        String remote = repos.git(repos.depBare, "rev-parse", DependentRepoFixture.TARGET).trim();
        Assert.assertEquals("origin must hold the local head", repos.head(repos.depClone), remote);
        Assert.assertEquals("the job's work must be published", "this job's work\n",
                repos.git(repos.depBare, "show", remote + ":" + WORK_FILE));
        Assert.assertTrue("the earlier round's tip must remain an ancestor (a fast-forward)",
                repos.isAncestor(repos.depBare, oldTip, remote));
        Assert.assertTrue("the published branch must not be behind its base",
                repos.isAncestor(repos.depBare, "master", remote));
        Assert.assertEquals("no conflict may reach the push", 0, job.pushConflicts);
    }
}
