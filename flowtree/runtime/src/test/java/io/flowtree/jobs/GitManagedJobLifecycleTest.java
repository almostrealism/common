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
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Verifies, against real git repositories, that a {@link GitManagedJob} is
 * finalised exactly once, at the end of its own execution, and that the
 * failure it records always names its cause.
 *
 * <p>The regression these tests guard against: a review session failed with
 * an {@link Error} rather than an exception. The job's failure handler caught
 * only exceptions, so the job was finalised as if nothing had gone wrong
 * except that its work was not committed — "Nothing was committed or pushed,
 * but the job produced work", with no cause — and its recorded start and
 * finish were both the moment the controller received the completion.</p>
 */
public class GitManagedJobLifecycleTest extends TestSuiteBase {

    /** The branch every job works on. */
    private static final String TARGET = "feature/test";

    /** What a job's work does to the working tree after the harness prepared it. */
    @FunctionalInterface
    private interface Work {
        /**
         * Changes the working tree as an agent would.
         *
         * @param job  the job doing the work
         * @param repo the job's working copy
         * @throws Exception to fail the job's work
         */
        void perform(LifecycleJob job, GitTestRepository repo) throws Exception;
    }

    /** A job whose work the test supplies, and which records every status it posts. */
    private static final class LifecycleJob extends GitManagedJob {
        /** The job's working copy. */
        private final GitTestRepository repo;

        /** What the job's work does. */
        private final Work work;

        /** Whether {@link #validateChanges()} accepts the work. */
        private final boolean valid;

        /** Whether the job reports that its agent authored a commit message. */
        private volatile boolean authored;

        /** What releasing the job's environment throws, or {@code null} when it succeeds. */
        private volatile Error releaseError;

        /** Whether posting the status event fails. */
        private volatile boolean postFails;

        /** Every status event the job posted. */
        private final List<JsonNode> events = new CopyOnWriteArrayList<>();

        /**
         * Creates a job that performs {@code work} on {@code repo}.
         *
         * @param taskId the task id
         * @param repo   the working copy
         * @param valid  whether the job's validation accepts its changes
         * @param work   the work
         */
        LifecycleJob(String taskId, GitTestRepository repo, boolean valid, Work work) {
            super(taskId);
            this.repo = repo;
            this.valid = valid;
            this.work = work;
        }

        @Override
        protected void doWork() {
            try {
                work.perform(this, repo);
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        protected void releaseEnvironment() {
            super.releaseEnvironment();
            if (releaseError != null) throw releaseError;
        }

        @Override
        protected boolean validateChanges() {
            return valid;
        }

        @Override
        protected boolean hasAuthoredCommitMessage() {
            return authored;
        }

        @Override
        public String getTaskString() {
            return getTaskId();
        }

        @Override
        protected void postJson(String url, String json) {
            try {
                JsonNode node = new ObjectMapper().readTree(json);
                if (node.has("status") && postFails) throw new IllegalStateException("the post failed");
                if (node.has("status")) events.add(node);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** The stand-in for the remote. */
    private GitTestRepository origin;

    /** The jobs' working copy. */
    private GitTestRepository work;

    /** Builds a remote and a working copy on {@code feature/test}. */
    @Before
    public void setUp() throws Exception {
        origin = GitTestRepository.create("lifecycle-origin", true);
        work = GitTestRepository.create("lifecycle-work", false);
        work.git("remote", "add", "origin", origin.dir().toString());
        work.write("shared.txt", "base\n");
        work.commitAll("initial");
        work.git("push", "--quiet", "origin", "master");
        work.git("checkout", "--quiet", "-b", TARGET);
        work.git("push", "--quiet", "origin", TARGET);
    }

    /** Deletes both repositories. */
    @After
    public void tearDown() throws IOException {
        if (work != null) work.close();
        if (origin != null) origin.close();
    }

    /**
     * The incident's shape: a phase after the work was made fails with an
     * {@link Error}. The job reports one completion, FAILED, naming the error
     * and the session it ended — not the cause-less "nothing was committed" —
     * with a start before its finish, and its work is rescued. The error is
     * then rethrown, so the worker thread still sees it.
     */
    @Test(timeout = 120000)
    public void errorDuringALaterPhaseIsRecordedWithItsCause() throws Exception {
        LifecycleJob job = configure(new LifecycleJob("job-error", work, true, (j, repo) -> {
            repo.write("work.txt", "the primary session's work\n");
            repo.write("commit.txt", "Do the work\n");
            j.execution().enter("running the review session");
            Thread.sleep(20L);
            throw new NoClassDefFoundError("io/flowtree/jobs/Missing");
        }));
        try {
            job.run();
            Assert.fail("the error must reach the worker thread once the job is finalised");
        } catch (NoClassDefFoundError e) {
            assertEquals("io/flowtree/jobs/Missing", e.getMessage());
        }

        assertEquals("the job is finalised exactly once", 1, job.events.size());
        JsonNode event = job.events.get(0);
        assertEquals("FAILED", event.get("status").asText());
        String message = event.get("errorMessage").asText();
        assertTrue(message, message.contains("java.lang.NoClassDefFoundError: io/flowtree/jobs/Missing"));
        assertTrue(message, message.contains("ended the job while running the review session"));
        assertFalse(message, message.startsWith("Nothing was committed"));

        Instant started = Instant.parse(event.get("startedAt").asText());
        Instant finished = Instant.parse(event.get("finishedAt").asText());
        assertTrue("the job started before it finished: " + started + " / " + finished,
                started.isBefore(finished));

        String rescue = WorkingTreeRescue.BRANCH_PREFIX + "job-error";
        Assert.assertEquals("the work is rescued", "the primary session's work\n", origin.show(rescue, "work.txt"));
        assertTrue("the run returned only after its completion was settled",
                job.getCompletableFuture().isDone());
    }

    /**
     * An {@link Error} while the work's outcome is captured does not skip the
     * finalisation: the completion is still reported, FAILED and naming the
     * error, the job's future is completed, and the error reaches the worker.
     */
    @Test(timeout = 120000)
    public void errorDuringCaptureIsReportedAndRethrown() throws Exception {
        LifecycleJob job = configure(new LifecycleJob("job-capture", work, true, (j, repo) -> { }));
        job.setWorkOutcome(new JobWorkOutcome(job) {
            @Override
            void capture(boolean locked, Exception error) {
                throw new NoClassDefFoundError("io/flowtree/jobs/Missing");
            }
        });
        Assert.assertThrows(NoClassDefFoundError.class, job::run);

        assertEquals(1, job.events.size());
        assertEquals("FAILED", job.events.get(0).get("status").asText());
        String message = job.events.get(0).get("errorMessage").asText();
        assertTrue(message, message.contains("java.lang.NoClassDefFoundError: io/flowtree/jobs/Missing"));
        assertTrue("waiters are unblocked", job.getCompletableFuture().isDone());
    }

    /**
     * An {@link Error} while the job's environment is released is reported as
     * the job's failure and rethrown, and does not leave the job unfinished.
     */
    @Test(timeout = 120000)
    public void errorDuringReleaseIsReportedAndRethrown() throws Exception {
        LifecycleJob job = configure(new LifecycleJob("job-release", work, true, (j, repo) -> { }));
        job.releaseError = new NoClassDefFoundError("io/flowtree/jobs/Missing");
        Assert.assertSame(job.releaseError, Assert.assertThrows(NoClassDefFoundError.class, job::run));

        assertEquals(1, job.events.size());
        assertEquals("FAILED", job.events.get(0).get("status").asText());
        String message = job.events.get(0).get("errorMessage").asText();
        assertTrue(message, message.contains("java.lang.NoClassDefFoundError: io/flowtree/jobs/Missing"));
        assertTrue("waiters are unblocked", job.getCompletableFuture().isDone());
    }

    /**
     * When the capture fails with an exception and the release then fails with an
     * {@link Error}, the exception is the reported failure, and the error is
     * attached to it and still reaches the worker.
     */
    @Test(timeout = 120000)
    public void errorAfterAnExceptionInFinalisationIsRethrown() throws Exception {
        IllegalStateException captureFailure = new IllegalStateException("the capture failed");
        LifecycleJob job = configure(new LifecycleJob("job-capture-release", work, true, (j, repo) -> { }));
        job.setWorkOutcome(new JobWorkOutcome(job) {
            @Override
            void capture(boolean locked, Exception error) {
                throw captureFailure;
            }
        });
        job.releaseError = new NoClassDefFoundError("io/flowtree/jobs/Missing");
        Assert.assertSame(job.releaseError, Assert.assertThrows(NoClassDefFoundError.class, job::run));

        Assert.assertSame(captureFailure, job.execution().failure());
        Assert.assertArrayEquals(new Throwable[] {job.releaseError}, captureFailure.getSuppressed());
        assertEquals("the capture failed", job.events.get(0).get("errorMessage").asText());
        assertTrue("waiters are unblocked", job.getCompletableFuture().isDone());
    }

    /**
     * A failure to release the environment after the work has failed neither
     * replaces the first failure nor is lost: it is attached to it.
     */
    @Test(timeout = 120000)
    public void laterFailureIsAttachedToTheFirst() throws Exception {
        NoClassDefFoundError first = new NoClassDefFoundError("io/flowtree/jobs/Missing");
        LifecycleJob job = configure(new LifecycleJob("job-both", work, true, (j, repo) -> {
            throw first;
        }));
        job.releaseError = new StackOverflowError("release");
        Assert.assertSame(first, Assert.assertThrows(NoClassDefFoundError.class, job::run));

        String message = job.events.get(0).get("errorMessage").asText();
        assertTrue(message, message.contains("java.lang.NoClassDefFoundError: io/flowtree/jobs/Missing"));
        Assert.assertArrayEquals(new Throwable[] {job.releaseError}, job.execution().failure().getSuppressed());
        assertTrue("waiters are unblocked", job.getCompletableFuture().isDone());
    }

    /**
     * A failure while the completion is reported neither replaces the
     * {@link Error} that ended the job nor leaves the job's future incomplete.
     */
    @Test(timeout = 120000)
    public void failedReportDoesNotReplaceTheError() throws Exception {
        LifecycleJob job = configure(new LifecycleJob("job-report", work, true, (j, repo) -> {
            throw new NoClassDefFoundError("io/flowtree/jobs/Missing");
        }));
        job.postFails = true;
        Assert.assertThrows(NoClassDefFoundError.class, job::run);
        assertTrue("waiters are unblocked", job.getCompletableFuture().isDone());
    }

    /**
     * A job whose agent wrote a commit message but left no change behind is
     * told what the commit step found, not only that nothing was committed.
     */
    @Test(timeout = 120000)
    public void unpublishedWorkCarriesTheCommitStepsAccount() throws Exception {
        LifecycleJob job = configure(new LifecycleJob("job-empty", work, true,
                (j, repo) -> j.authored = true));
        job.run();

        assertEquals(1, job.events.size());
        JsonNode event = job.events.get(0);
        assertEquals("FAILED", event.get("status").asText());
        String message = event.get("errorMessage").asText();
        assertTrue(message, message.contains("Nothing was committed or pushed"));
        assertTrue(message, message.contains("The commit step ran: git status listed no changed file in "));
    }

    /**
     * Even a job that never started has a stated reason for not having
     * committed: where its execution stood.
     */
    @Test(timeout = 30000)
    public void reasonBeforeTheJobRunsSaysTheCommitStepNeverRan() {
        LifecycleJob job = configure(new LifecycleJob("job-account", work, true, (j, repo) -> { }));
        String reason = job.workOutcome().describeWhyNotCommitted();
        assertEquals("The commit step never ran. The job ended while waiting to start.", reason);
    }

    /**
     * A job whose only change is a file the staging guardrails refuse is told
     * that no changed file passed them, and which file was refused and why.
     */
    @Test(timeout = 120000)
    public void guardrailRefusalIsTheCommitStepsAccount() throws Exception {
        LifecycleJob job = configure(new LifecycleJob("job-guarded", work, true, (j, repo) -> {
            repo.write("server.pem", "not a real key\n");
            j.authored = true;
        }));
        job.run();

        assertEquals(1, job.events.size());
        String step = job.commitHandler().describeCommitStep();
        assertTrue(step, step.startsWith("The commit step ran: none of the 1 changed files in "));
        assertTrue(step, step.contains("passed the staging guardrails (server.pem (excluded pattern))"));
        assertEquals(step, job.workOutcome().describeWhyNotCommitted());
    }

    /**
     * A job whose work was committed gives the commit it made as the commit
     * step's account, naming the same commit its completion reports.
     */
    @Test(timeout = 120000)
    public void committedWorkIsTheCommitStepsAccount() throws Exception {
        LifecycleJob job = configure(new LifecycleJob("job-committed", work, true, (j, repo) -> {
            repo.write("work.txt", "committed work\n");
            repo.write("commit.txt", "Do the work\n");
            j.authored = true;
        }));
        job.run();

        assertEquals(1, job.events.size());
        String hash = job.commitHandler().getCommitHash();
        assertTrue("a commit was made", hash != null && !hash.isEmpty());
        assertEquals("The commit step ran: committed " + hash + " in " + work.dir() + ".",
                job.commitHandler().describeCommitStep());
    }

    /**
     * A dry run stages the work but makes no commit, and its account says so
     * rather than naming a commit that does not exist.
     */
    @Test(timeout = 120000)
    public void dryRunIsTheCommitStepsAccount() throws Exception {
        LifecycleJob job = configure(new LifecycleJob("job-dry", work, true, (j, repo) -> {
            repo.write("work.txt", "staged but not committed\n");
            repo.write("commit.txt", "Do the work\n");
            j.authored = true;
        }));
        job.setDryRun(true);
        job.run();

        assertEquals(1, job.events.size());
        Assert.assertNull("no commit is made on a dry run", job.commitHandler().getCommitHash());
        assertEquals("The commit step ran: dry run: the commit in " + work.dir() + " was not made.",
                job.commitHandler().describeCommitStep());
    }

    /**
     * A commit step that was created but never completed in the primary
     * repository says so, rather than claiming an account it does not have.
     */
    @Test(timeout = 30000)
    public void unfinishedCommitStepSaysItDidNotFinish() {
        LifecycleJob job = configure(new LifecycleJob("job-unfinished", work, true, (j, repo) -> { }));
        assertEquals("The commit step began but did not finish in the primary repository.",
                new GitCommitHandler(job).describeCommitStep());
    }

    /** Points {@code job} at the working copy and a status URL whose posts it records. */
    private LifecycleJob configure(LifecycleJob job) {
        job.setWorkingDirectory(work.dir().toString());
        job.setTargetBranch(TARGET);
        job.setBaseBranch("master");
        job.setPushToOrigin(true);
        job.setGitUserName(GitTestRepository.USER);
        job.setGitUserEmail(GitTestRepository.EMAIL);
        job.setWorkstreamUrl("http://127.0.0.1:9/api/workstreams/ws-lifecycle/jobs/" + job.getTaskId());
        return job;
    }
}
