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
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Tests the no-change review skip: a primary phase
 * that left the working tree unchanged produces nothing for the second-pass
 * review to read, so {@link EnforcementRunner} skips the {@code review} rule
 * rather than run a full review session against an untouched tree.
 */
public class EnforcementRunnerReviewSkipTest extends TestSuiteBase {

    /** The dependent repository every spy job reports. */
    private static final String DEPENDENT = "/tmp/review-skip-test-dependent";

    /**
     * A job whose change signals are fixed and whose correction sessions are
     * recorded instead of launched. Only the {@code review} rule is active:
     * enforce-changes, organizational placement and the object-oriented review
     * are off, and no target branch means no staging / commit-message rules.
     */
    private static final class SpyJob extends CodingAgentJob {
        /** Whether the pass left uncommitted changes in any repository. */
        private final boolean changed;
        /** The files the branch adds relative to its base, whatever this pass did. */
        private final List<String> branchFiles;
        /** Rule names whose correction session the runner invoked. */
        private final List<String> correctionRules = new ArrayList<>();

        /**
         * Creates a spy whose primary either changed the primary checkout or did not,
         * on a branch that adds nothing relative to its base.
         *
         * @param changed whether the primary checkout has changes from this pass
         */
        SpyJob(boolean changed) {
            this(changed, false, Collections.emptyList());
        }

        /**
         * Creates a spy whose pass changed the primary checkout, a dependent
         * repository, both or neither, on a branch that already adds
         * {@code branchFiles} relative to its base.
         *
         * @param primaryChanged   whether this pass changed the primary checkout
         * @param dependentChanged whether this pass changed the dependent repository
         * @param branchFiles      the files the branch already adds
         */
        SpyJob(boolean primaryChanged, boolean dependentChanged, List<String> branchFiles) {
            super("t1", "review the branch");
            this.changed = primaryChanged || dependentChanged;
            this.branchFiles = branchFiles;
            setWorkingDirectory("/tmp/review-skip-test");
            setEnforceChanges(false);
            setEnforceOrganizationalPlacement(false);
            setObjectOrientedReviewEnabled(false);
            setWorkOutcome(new JobWorkOutcome(this) {
                @Override
                boolean changedByWork(String repoPath) {
                    return DEPENDENT.equals(repoPath) ? dependentChanged : primaryChanged;
                }
            });
        }

        @Override boolean hasUncommittedChanges() { return changed; }

        @Override List<String> extractNewFilePaths() { return branchFiles; }

        @Override List<String> extractChangedFilePaths() { return branchFiles; }

        @Override public List<String> getDependentRepoPaths() { return List.of(DEPENDENT); }

        @Override
        protected void runCorrectionSession(String prompt, String ruleName) {
            correctionRules.add(ruleName);
        }

        /** Returns the rule names whose correction session ran. */
        List<String> correctionRules() { return correctionRules; }
    }

    /** The predicate is true for an unchanged tree and false once there are changes. */
    @Test(timeout = 30000)
    public void primaryLeftTreeUnchangedReflectsTheChangeSignals() {
        assertTrue(new EnforcementRunner(new SpyJob(false)).primaryLeftTreeUnchanged());
        assertFalse(new EnforcementRunner(new SpyJob(true)).primaryLeftTreeUnchanged());
    }

    /** With no changes from the primary, no review correction session runs. */
    @Test(timeout = 30000)
    public void reviewIsSkippedWhenPrimaryMadeNoChanges() {
        SpyJob job = new SpyJob(false);
        assertTrue(job.isReviewEnabled());
        job.runEnforcementRules();
        assertFalse("the review session must not run on an unchanged tree",
                job.correctionRules().contains("review"));
    }

    /** When the primary did change the tree, the review session still runs. */
    @Test(timeout = 30000)
    public void reviewStillRunsWhenPrimaryMadeChanges() {
        SpyJob job = new SpyJob(true);
        job.runEnforcementRules();
        assertEquals("the review session must run once when there are changes",
                1, job.correctionRules().stream().filter("review"::equals).count());
    }

    /**
     * A pass that changed nothing on a branch that already adds files relative
     * to its base is skipped: the comparison is with the tree the primary phase
     * started from, not with the base branch.
     */
    @Test(timeout = 30000)
    public void unchangedPassOnBranchWithAddedFilesSkipsReview() {
        SpyJob job = new SpyJob(false, false, List.of("src/Added.java", "docs/added.md"));
        EnforcementRunner runner = new EnforcementRunner(job);
        assertTrue(runner.primaryLeftTreeUnchanged());
        assertTrue(runner.passLeftEveryTreeUnchanged());
        job.runEnforcementRules();
        assertFalse("an unchanged pass must not be reviewed because the branch adds files",
                job.correctionRules().contains("review"));
    }

    /** A pass that changed the primary checkout of a branch with added files is reviewed. */
    @Test(timeout = 30000)
    public void primaryChangeOnBranchWithAddedFilesIsReviewed() {
        SpyJob job = new SpyJob(true, false, List.of("src/Added.java"));
        job.runEnforcementRules();
        assertEquals(1, job.correctionRules().stream().filter("review"::equals).count());
    }

    /**
     * A pass whose only change was in a dependent repository changed something
     * and is reviewed, while the rules that work the primary checkout's own diff
     * still do not run against the untouched primary checkout.
     */
    @Test(timeout = 30000)
    public void dependentOnlyChangeIsReviewed() {
        SpyJob job = new SpyJob(false, true, List.of("src/Added.java"));
        EnforcementRunner runner = new EnforcementRunner(job);
        assertTrue(runner.primaryLeftTreeUnchanged());
        assertFalse(runner.passLeftEveryTreeUnchanged());
        for (String name : EnforcementRunner.PRIMARY_CHANGE_RULES) {
            job.addEnforcementRule(EnforcementRule.singleFire(name, "fix " + name));
        }
        job.runEnforcementRules();
        assertEquals(List.of("review"), job.correctionRules());
    }

    /**
     * Before the job's work started there is no baseline, and a repository reads
     * as changed: a skip is never granted without evidence the tree is unchanged.
     */
    @Test(timeout = 30000)
    public void noBaselineReadsAsChanged() {
        CodingAgentJob job = new CodingAgentJob("t2", "no baseline");
        job.setWorkingDirectory("/tmp/review-skip-test");
        assertTrue(job.workOutcome().changedByWork("/tmp/review-skip-test"));
        assertFalse(new EnforcementRunner(job).primaryLeftTreeUnchanged());
    }

    /**
     * A pass that left the primary checkout unchanged runs none of the phases
     * that work the primary checkout's own diff — and could commit to it —
     * while a rule outside that set still does.
     */
    @Test(timeout = 30000)
    public void primaryChangeRulesAreSkippedWhenPrimaryMadeNoChanges() {
        SpyJob job = new SpyJob(false);
        for (String name : EnforcementRunner.PRIMARY_CHANGE_RULES) {
            job.addEnforcementRule(EnforcementRule.singleFire(name, "fix " + name));
        }
        job.addEnforcementRule(EnforcementRule.singleFire("custom-check", "fix it"));
        job.runEnforcementRules();
        assertEquals(List.of("custom-check"), job.correctionRules());
    }

    /** The same phases run when the primary phase did change the primary checkout. */
    @Test(timeout = 30000)
    public void primaryChangeRulesRunWhenPrimaryMadeChanges() {
        SpyJob job = new SpyJob(true);
        job.addEnforcementRule(EnforcementRule.singleFire("organizational-placement", "fix placement"));
        job.addEnforcementRule(EnforcementRule.singleFire("object-oriented-design", "fix design"));
        job.runEnforcementRules();
        assertTrue(job.correctionRules().contains("organizational-placement"));
        assertTrue(job.correctionRules().contains("object-oriented-design"));
    }
}
