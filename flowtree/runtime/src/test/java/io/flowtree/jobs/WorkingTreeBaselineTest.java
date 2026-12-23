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

import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Checks {@link WorkingTreeBaseline} and {@link JobWorkOutcome#changedByWork(String)}
 * against real repositories: a primary checkout on a branch that already adds
 * files relative to {@code master}, and a dependent repository beside it. What
 * the work changed is measured from the trees the work started from, so the
 * branch's existing additions never read as a change.
 */
public class WorkingTreeBaselineTest extends TestSuiteBase {

    /** The primary checkout, on a branch adding a file relative to master. */
    private GitTestRepository primary;

    /** A dependent repository of the same job. */
    private GitTestRepository dependent;

    /** A job over both repositories. */
    private GitManagedJob job;

    /**
     * Creates both repositories and a job whose primary working directory and
     * dependent repository are them.
     *
     * @throws Exception if git fails
     */
    @Before
    public void setUp() throws Exception {
        primary = GitTestRepository.create("baseline-primary", false);
        primary.write("README.md", "base\n");
        primary.commitAll("base");
        primary.git("checkout", "-q", "-b", "feature/test");
        primary.write("src/Added.java", "class Added { }\n");
        primary.commitAll("the branch adds a file");

        dependent = GitTestRepository.create("baseline-dependent", false);
        dependent.write("lib.txt", "library\n");
        dependent.commitAll("library");

        String dependentPath = dependent.dir().toString();
        job = new GitManagedJob("baseline-job") {
            @Override
            protected void doWork() { }

            @Override
            public String getTaskString() {
                return getTaskId();
            }

            @Override
            public List<String> getDependentRepoPaths() {
                return List.of(dependentPath);
            }
        };
        job.setWorkingDirectory(primary.dir().toString());
    }

    /**
     * Removes both repositories.
     *
     * @throws Exception if a directory cannot be removed
     */
    @After
    public void tearDown() throws Exception {
        primary.close();
        dependent.close();
    }

    /** Work that changed nothing leaves every repository unchanged, though the branch adds files. */
    @Test(timeout = 60000)
    public void unchangedTreesOnABranchWithAddedFilesReadAsUnchanged() {
        JobWorkOutcome outcome = new JobWorkOutcome(job);
        outcome.recordPreWorkState();
        assertFalse(outcome.changedByWork(job.getWorkingDirectory()));
        assertFalse(outcome.changedByWork(dependent.dir().toString()));
    }

    /** An uncommitted change in the dependent repository changes only that repository. */
    @Test(timeout = 60000)
    public void dependentChangeIsAttributedToTheDependent() throws Exception {
        WorkingTreeBaseline baseline = WorkingTreeBaseline.record(job,
                List.of(job.getWorkingDirectory(), dependent.dir().toString()));
        dependent.write("lib.txt", "library, edited\n");
        assertEquals(List.of(dependent.dir().toString()), baseline.changedRepositories());
        assertFalse(baseline.changed(job.getWorkingDirectory()));
    }

    /** An uncommitted change, and a commit, in the primary checkout each read as a change. */
    @Test(timeout = 60000)
    public void primaryEditAndCommitReadAsChanged() throws Exception {
        JobWorkOutcome outcome = new JobWorkOutcome(job);
        outcome.recordPreWorkState();
        primary.write("src/Added.java", "class Added { int x; }\n");
        assertTrue(outcome.changedByWork(job.getWorkingDirectory()));

        outcome.recordPreWorkState();
        primary.commitAll("a commit the work made");
        assertTrue("a commit moves HEAD, which is a change even with a clean tree",
                outcome.changedByWork(job.getWorkingDirectory()));
        assertFalse(outcome.changedByWork(dependent.dir().toString()));
    }

    /** A repository that was not recorded reads as changed. */
    @Test(timeout = 60000)
    public void unrecordedRepositoryReadsAsChanged() {
        WorkingTreeBaseline baseline = WorkingTreeBaseline.record(job, List.of(job.getWorkingDirectory()));
        assertTrue(baseline.changed(dependent.dir().toString()));
    }
}
