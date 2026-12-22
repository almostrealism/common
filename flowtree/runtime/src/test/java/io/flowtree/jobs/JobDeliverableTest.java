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

import io.flowtree.jobs.agent.AgentRunResult;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Tests {@link JobDeliverable}: its wire form, and the completion status the
 * production {@link CodingAgentJobEvent} classifier reports for a job that did
 * or did not publish what it was submitted to deliver.
 */
public class JobDeliverableTest extends TestSuiteBase {

    /** The real repository each classified job is attached to. */
    private GitTestRepository repo;

    /**
     * A job whose published commit is simulated: it reports having committed
     * exactly {@code committed} in the primary repository, or nothing when that
     * list is empty, optionally beside a commit in a dependent repository.
     */
    private static class PublishedJob extends CodingAgentJob {
        /** The files the simulated primary commit carried. */
        private final List<String> committed;

        /** Whether a dependent repository was committed to as well. */
        private final boolean dependentCommitted;

        /**
         * Creates a job that committed nowhere but the primary repository.
         *
         * @param committed the files its commit carried; empty for no commit
         */
        PublishedJob(List<String> committed) {
            this(committed, false);
        }

        /**
         * Creates the job.
         *
         * @param committed          the files its primary commit carried; empty for none
         * @param dependentCommitted whether a dependent repository was committed to
         */
        PublishedJob(List<String> committed, boolean dependentCommitted) {
            super("deliverable-test", "write the plan");
            this.committed = committed;
            this.dependentCommitted = dependentCommitted;
            setReviewEnabled(false);
        }

        @Override
        protected boolean hasPublishedCommit() { return !committed.isEmpty() || dependentCommitted; }

        @Override
        public String getCommitHash() { return committed.isEmpty() ? null : "0123456789abcdef"; }

        @Override
        public List<String> getStagedFiles() { return committed; }

        /**
         * Records a primary session that ran for 90 seconds and was then
         * killed by SIGTERM (exit 143), as the signal-kill path sees it.
         */
        void killPrimaryBySignal() {
            absorbResult(new AgentRunResult(143, false, "partial work output", "sess-killed",
                    90_000L, 0L, 2, 0.0, "error", true,
                    Collections.emptyList(), Collections.emptyMap()));
            capturePrimaryOutcome();
        }
    }

    /**
     * Creates a repository on a feature branch for the jobs to be attached to.
     *
     * @throws Exception if git cannot be run
     */
    @Before
    public void setUp() throws Exception {
        repo = GitTestRepository.create("job-deliverable-test", false);
        repo.write("README.md", "seed\n");
        repo.commitAll("seed");
        repo.git("checkout", "--quiet", "-b", "feature/test");
    }

    /**
     * Deletes the repository.
     *
     * @throws Exception if it cannot be deleted
     */
    @After
    public void tearDown() throws Exception {
        if (repo != null) repo.close();
    }

    /** Every accepted wire form parses and renders back unchanged. */
    @Test(timeout = 10000)
    public void wireFormsRoundTrip() {
        for (String wire : List.of("commit", "report", "commit:docs/research/hpc/**")) {
            assertEquals(wire, JobDeliverable.parse(wire).toWire());
        }
        assertEquals("docs/**", JobDeliverable.parse(" commit:docs/** ").pathGlob());
    }

    /** Anything outside the closed set of forms is refused, not guessed at. */
    @Test(timeout = 10000)
    public void unknownFormsAreRefused() {
        for (String wire : Arrays.asList(null, "", "pr", "artifact", "commit:", "Commit", "report:x")) {
            try {
                JobDeliverable.parse(wire);
                fail("accepted deliverable " + wire);
            } catch (IllegalArgumentException e) {
                assertTrue(e.getMessage(), e.getMessage().contains("deliverable must be"));
            }
        }
    }

    /** A glob is met only by a pushed commit carrying a file that matches it. */
    @Test(timeout = 10000)
    public void globIsMetOnlyByAMatchingCommittedFile() {
        JobDeliverable plans = JobDeliverable.parse("commit:docs/research/hpc/**");
        assertTrue(plans.isMetBy(true, List.of("README.md", "docs/research/hpc/a/plan.md")));
        assertFalse(plans.isMetBy(true, List.of("docs/research/other.md")));
        assertFalse(plans.isMetBy(false, List.of("docs/research/hpc/a/plan.md")));
        assertTrue(JobDeliverable.parse("commit").isMetBy(true, List.of("anything")));
        assertFalse(JobDeliverable.parse("commit").isMetBy(false, List.of()));
        assertTrue(JobDeliverable.parse("report").isMetBy(false, List.of()));
    }

    /** Each kind of deliverable describes what it requires of a job on its branch. */
    @Test(timeout = 10000)
    public void describesWhatItRequires() {
        assertEquals("a commit on feature/x", JobDeliverable.parse("commit").describe("feature/x"));
        assertEquals("a commit on feature/x touching docs/**",
                JobDeliverable.parse("commit:docs/**").describe("feature/x"));
        assertEquals("a report", JobDeliverable.parse("report").describe("feature/x"));
    }

    /**
     * A job submitted to deliver a commit that published none is FAILED, not
     * the SUCCESS a clean exit with nothing committed otherwise is.
     */
    @Test(timeout = 60000)
    public void missingCommitFails() {
        PublishedJob job = new PublishedJob(List.of());
        assertEquals(JobCompletionEvent.Status.SUCCESS, classify(job).getStatus());

        job.enforceChanges().setDeliverable(JobDeliverable.parse("commit"));
        CodingAgentJobEvent event = classify(job);
        assertEquals(JobCompletionEvent.Status.FAILED, event.getStatus());
        assertTrue(event.getErrorMessage(), event.getErrorMessage().startsWith("deliverableMissing=commit"));
    }

    /**
     * A research job told where its output must land fails when it committed
     * elsewhere, and succeeds when its commit reached that path.
     */
    @Test(timeout = 60000)
    public void commitOutsideTheDeclaredPathFails() {
        PublishedJob elsewhere = new PublishedJob(List.of("notes.md"));
        elsewhere.enforceChanges().setDeliverable(JobDeliverable.parse("commit:docs/research/hpc/**"));
        CodingAgentJobEvent event = classify(elsewhere);
        assertEquals(JobCompletionEvent.Status.FAILED, event.getStatus());
        assertTrue(event.getErrorMessage(), event.getErrorMessage().contains("docs/research/hpc/**"));
        assertTrue(event.getErrorMessage(), event.getErrorMessage().contains("notes.md"));

        PublishedJob delivered = new PublishedJob(List.of("docs/research/hpc/study.md"));
        delivered.enforceChanges().setDeliverable(JobDeliverable.parse("commit:docs/research/hpc/**"));
        assertEquals(JobCompletionEvent.Status.SUCCESS, classify(delivered).getStatus());
    }

    /**
     * A commit kept local by a job configured not to push to {@code origin}
     * reaches nobody, so it does not meet a commit deliverable.
     */
    @Test(timeout = 60000)
    public void localOnlyCommitDoesNotMeetACommitDeliverable() {
        PublishedJob local = new PublishedJob(List.of("docs/research/hpc/study.md"));
        local.setPushToOrigin(false);
        local.enforceChanges().setDeliverable(JobDeliverable.parse("commit:docs/research/hpc/**"));
        CodingAgentJobEvent event = classify(local);
        assertEquals(JobCompletionEvent.Status.FAILED, event.getStatus());
        assertTrue(event.getErrorMessage(),
                event.getErrorMessage().startsWith("deliverableMissing=commit:docs/research/hpc/**"));

        PublishedJob report = new PublishedJob(List.of("notes.md"));
        report.setPushToOrigin(false);
        report.enforceChanges().setDeliverable(JobDeliverable.parse("report"));
        assertEquals(JobCompletionEvent.Status.SUCCESS, classify(report).getStatus());
    }

    /**
     * A commit made only in a dependent repository leaves the target branch
     * without one, so it does not meet a commit deliverable; a primary commit
     * beside it does.
     */
    @Test(timeout = 60000)
    public void dependentOnlyCommitDoesNotMeetACommitDeliverable() {
        PublishedJob dependentOnly = new PublishedJob(List.of(), true);
        dependentOnly.enforceChanges().setDeliverable(JobDeliverable.parse("commit"));
        CodingAgentJobEvent event = classify(dependentOnly);
        assertEquals(JobCompletionEvent.Status.FAILED, event.getStatus());
        assertTrue(event.getErrorMessage(), event.getErrorMessage().startsWith("deliverableMissing=commit"));
        assertTrue(event.getErrorMessage(), event.getErrorMessage().contains("no files"));

        PublishedJob both = new PublishedJob(List.of("README.md"), true);
        both.enforceChanges().setDeliverable(JobDeliverable.parse("commit"));
        assertEquals(JobCompletionEvent.Status.SUCCESS, classify(both).getStatus());
    }

    /**
     * A job that does not publish its work cannot meet a declared commit
     * deliverable, even when it committed the matching file locally, so it is
     * FAILED rather than let off the check. Without a declaration, or with
     * {@code report}, the same job still succeeds.
     */
    @Test(timeout = 60000)
    public void nonPublishingJobDoesNotMeetACommitDeliverable() {
        PublishedJob dryRun = new PublishedJob(List.of("docs/research/hpc/study.md"));
        dryRun.setDryRun(true);
        assertEquals(JobCompletionEvent.Status.SUCCESS, classify(dryRun).getStatus());

        dryRun.enforceChanges().setDeliverable(JobDeliverable.parse("commit:docs/research/hpc/**"));
        CodingAgentJobEvent event = classify(dryRun);
        assertEquals(JobCompletionEvent.Status.FAILED, event.getStatus());
        assertTrue(event.getErrorMessage(),
                event.getErrorMessage().startsWith("deliverableMissing=commit:docs/research/hpc/**"));
        assertTrue(event.getErrorMessage(), event.getErrorMessage().contains("does not publish"));

        PublishedJob noTarget = new PublishedJob(List.of("README.md"));
        noTarget.enforceChanges().setDeliverable(JobDeliverable.parse("commit"));
        noTarget.setWorkingDirectory(repo.dir().toString());
        CodingAgentJobEvent untargeted = noTarget.createEvent(null);
        assertEquals(JobCompletionEvent.Status.FAILED, untargeted.getStatus());
        assertTrue(untargeted.getErrorMessage(), untargeted.getErrorMessage().contains("its target branch"));

        PublishedJob report = new PublishedJob(List.of());
        report.setDryRun(true);
        report.enforceChanges().setDeliverable(JobDeliverable.parse("report"));
        assertEquals(JobCompletionEvent.Status.SUCCESS, classify(report).getStatus());
    }

    /**
     * A signal-killed job whose only commit landed in a dependent repository,
     * or stayed local, would otherwise be the auto-publishable DEGRADED a
     * killed-but-productive job earns; a declared commit deliverable makes it
     * FAILED with the deliverable shortfall and the kill cause. Without a
     * declaration it stays DEGRADED, and a killed job whose primary commit
     * was pushed meets the deliverable and stays DEGRADED as well.
     */
    @Test(timeout = 60000)
    public void signalKilledJobIsHeldToItsDeliverable() {
        PublishedJob undeclared = new PublishedJob(List.of(), true);
        undeclared.killPrimaryBySignal();
        CodingAgentJobEvent degraded = classify(undeclared);
        assertEquals(JobCompletionEvent.Status.DEGRADED, degraded.getStatus());
        assertTrue(degraded.isAutoPublishWhenDegraded());

        PublishedJob dependentOnly = new PublishedJob(List.of(), true);
        dependentOnly.enforceChanges().setDeliverable(JobDeliverable.parse("commit"));
        dependentOnly.killPrimaryBySignal();
        CodingAgentJobEvent event = classify(dependentOnly);
        assertEquals(JobCompletionEvent.Status.FAILED, event.getStatus());
        assertTrue(event.getErrorMessage(), event.getErrorMessage().startsWith("deliverableMissing=commit"));
        assertTrue(event.getErrorMessage(), event.getErrorMessage().contains("SIGTERM"));
        assertFalse(event.isAutoPublishWhenDegraded());

        PublishedJob local = new PublishedJob(List.of("README.md"));
        local.setPushToOrigin(false);
        local.enforceChanges().setDeliverable(JobDeliverable.parse("commit"));
        local.killPrimaryBySignal();
        CodingAgentJobEvent unpushed = classify(local);
        assertEquals(JobCompletionEvent.Status.FAILED, unpushed.getStatus());
        assertTrue(unpushed.getErrorMessage(), unpushed.getErrorMessage().startsWith("deliverableMissing=commit"));

        PublishedJob delivered = new PublishedJob(List.of("README.md"));
        delivered.enforceChanges().setDeliverable(JobDeliverable.parse("commit"));
        delivered.killPrimaryBySignal();
        assertEquals(JobCompletionEvent.Status.DEGRADED, classify(delivered).getStatus());
    }

    /** A job declared to deliver only a report is not held to a commit. */
    @Test(timeout = 60000)
    public void reportNeedsNoCommit() {
        PublishedJob job = new PublishedJob(List.of());
        job.enforceChanges().setDeliverable(JobDeliverable.parse("report"));
        CodingAgentJobEvent event = classify(job);
        assertEquals(JobCompletionEvent.Status.SUCCESS, event.getStatus());
        assertNull(event.getErrorMessage());
    }

    /**
     * Attaches the repository and its feature branch to {@code job} and returns
     * the completion event the production classifier builds for it.
     *
     * @param job the job to classify
     * @return the completion event
     */
    private CodingAgentJobEvent classify(PublishedJob job) {
        job.setWorkingDirectory(repo.dir().toString());
        job.setTargetBranch("feature/test");
        job.setBaseBranch("master");
        return job.createEvent(null);
    }
}
