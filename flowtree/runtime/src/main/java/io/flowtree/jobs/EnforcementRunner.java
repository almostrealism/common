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
import org.almostrealism.io.ConsoleFeatures;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Orchestrates the post-run enforcement rules for a {@link CodingAgentJob}.
 *
 * <p>This collaborator owns the rule-set assembly and the retry loop that was
 * formerly inlined in {@code CodingAgentJob}. It drives the rules but defers
 * the actual agent execution back to the job: correction sessions go through
 * {@link CodingAgentJob#runCorrectionSession(String, String)} (which test spies
 * override) and plain re-runs through {@link CodingAgentJob#executeSingleRun()},
 * so behavior — and the job's testable surface — is unchanged.</p>
 *
 * <p>Lives in {@code io.flowtree.jobs} so it can reach the job's package-private
 * run primitives without widening the public API.</p>
 */
class EnforcementRunner implements ConsoleFeatures {

    /**
     * How many consecutive correction attempts may leave the working tree
     * exactly as they found it, with the rule still violated, before the rule
     * is retired for as long as the tree stays that way.
     *
     * <p>An attempt that changes nothing and leaves the violation in place
     * shows the agent cannot (or will not) satisfy the rule from where it is;
     * another identical attempt is the same question asked again. One repeat
     * is allowed, since a session can end early for reasons of its own. Without
     * this bound a rule the agent cannot satisfy, such as a guardrail rejecting
     * content the agent did not write, runs until the job-wide caps stop it:
     * more than a dozen sessions on one branch in eleven minutes, each
     * re-verifying the same impossibility.</p>
     */
    static final int MAX_NO_PROGRESS_ATTEMPTS = 2;

    /**
     * The rule that reviews what the pass changed, wherever it changed it: the
     * second-pass review. It does not run when the pass left every repository
     * as it found it ({@link #passLeftEveryTreeUnchanged()}), and it does run
     * for a pass whose only change was in a dependent repository, since that
     * pass did change something.
     */
    static final Set<String> PASS_CHANGE_RULES = Set.of("review");

    /**
     * The rules that work the primary checkout's own diff and may commit to it:
     * deduplication, organizational placement and the object-oriented design
     * review. None runs when the pass left the primary checkout as it found it
     * ({@link #primaryLeftTreeUnchanged()}): a job whose work was only in a
     * dependent repository, or that changed nothing, must not have a later
     * phase commit to the primary checkout on its behalf.
     */
    static final Set<String> PRIMARY_CHANGE_RULES = Set.of(
            "deduplication", "organizational-placement", "object-oriented-design");

    /** The job whose configuration and run primitives this runner drives. */
    private final CodingAgentJob job;

    /**
     * Creates a runner bound to the given job.
     *
     * @param job the job to run enforcement rules for
     */
    EnforcementRunner(CodingAgentJob job) {
        this.job = job;
    }

    /**
     * Returns whether this pass left the primary checkout exactly as the
     * primary phase found it: no agent commit, and the same {@code HEAD} and
     * uncommitted changes as when the work started
     * ({@link JobWorkOutcome#changedByWork(String)}).
     *
     * <p>The comparison is with the tree the work started from, not with the
     * base branch. A branch that already adds files differs from its base
     * whether or not this pass touched it, so a base-branch comparison skipped
     * only on branches that added nothing at all.</p>
     *
     * @return {@code true} when the pass changed nothing in the primary checkout
     */
    boolean primaryLeftTreeUnchanged() {
        return !job.hasAgentCommitted()
                && !job.workOutcome().changedByWork(job.getWorkingDirectory());
    }

    /**
     * Returns whether this pass left every repository — the primary checkout
     * and each dependent repository of the workstream — exactly as the primary
     * phase found it.
     *
     * <p>A second-pass review of such a pass reviews nothing: each no-op review
     * was a full session run against trees the pass had not touched.
     * {@link #run()} skips the {@link #PASS_CHANGE_RULES} and records the skip
     * in the job's phase messages when this holds. A pass that changed only a
     * dependent repository still changed something, and is reviewed.</p>
     *
     * @return {@code true} when the pass produced nothing to review anywhere
     */
    boolean passLeftEveryTreeUnchanged() {
        if (!primaryLeftTreeUnchanged()) return false;
        for (String dependent : job.getDependentRepoPaths()) {
            if (job.workOutcome().changedByWork(dependent)) return false;
        }
        return true;
    }

    /**
     * Returns why {@code ruleName} has nothing to act on in this pass, or
     * {@code null} when it should be evaluated.
     *
     * @param ruleName the rule about to be evaluated
     * @return the skip reason, or {@code null}
     */
    private String unchangedPassSkipReason(String ruleName) {
        if (PASS_CHANGE_RULES.contains(ruleName) && passLeftEveryTreeUnchanged()) {
            return "the primary phase made no changes to the primary checkout or any dependent"
                    + " repository, so there is nothing new to review";
        }
        if (PRIMARY_CHANGE_RULES.contains(ruleName) && primaryLeftTreeUnchanged()) {
            return "the primary phase made no changes to the primary checkout, so there is"
                    + " nothing new to review";
        }
        return null;
    }

    /**
     * Builds the ordered list of enforcement rules active for the job, based on
     * its configuration flags.
     *
     * <p>Rules are evaluated in declaration order: built-in rules first, then any
     * custom rules registered via {@link CodingAgentJob#addEnforcementRule}.</p>
     *
     * @return ordered list of active enforcement rules; never {@code null}
     */
    List<EnforcementRule> buildActiveRules() {
        List<EnforcementRule> rules = new ArrayList<>();
        if (job.isEnforceChanges()) {
            rules.add(job.enforceChanges().createRule());
        }
        // Review is deliberately NOT gated on the primary phase's outcome. A
        // primary phase that reports failure has still been observed to leave
        // work review can recover, so skipping review on the strength of that
        // report discards changes that would have landed. What makes review
        // pointless is a tree that cannot be pushed — a merge conflict, a git
        // failure, or a run that never intended to push — not a bad primary
        // result. Falsification is gated (see CodingAgentJob#doWork) because it
        // reasons about work the agent claims to have completed; review reasons
        // about the tree, which exists either way.
        ReviewRule reviewRule = job.isReviewEnabled() ? new ReviewRule(job.getMaxReviewPasses()) : null;
        job.setActiveReviewRule(reviewRule);
        if (reviewRule != null) rules.add(reviewRule);
        // The type audit runs for every job, whatever its deduplication mode; the
        // method audit only when the job asks for it inline (see DeduplicationRule).
        rules.add(new DeduplicationRule(job.getMaxDeduplicationPasses(),
                CodingAgentJob.DEDUP_LOCAL.equals(job.getDeduplicationMode())));
        if (job.isEnforceOrganizationalPlacement()) {
            rules.add(new OrganizationalPlacementRule());
        }
        if (job.getPostCompletionCommand() != null && !job.getPostCompletionCommand().isEmpty()) {
            rules.add(new PostCompletionCommandRule(
                    job.getPostCompletionCommand(),
                    job.getPostCompletionWorkingDir(),
                    job.getPostCompletionTimeoutSeconds(),
                    job.getMaxPostCompletionPasses()));
        }
        if (job.isEnforceMavenDependencies()) {
            rules.add(new MavenDependencyProtectionRule());
        }
        rules.addAll(job.getCustomEnforcementRules());
        if (reviewRule != null && job.isObjectOrientedReviewEnabled()) {
            // One session per job over a frozen snapshot of the flagged classes, run after the
            // content-protection rules so its session cannot spend the attempt cap before they run.
            rules.add(new ObjectOrientedDesignRule());
        }
        if (reviewRule != null && job.isHpcDesignReviewEnabled()) {
            // Two sessions (brainstorm, then hunt) only when its risk gate flags a changed class.
            rules.add(new HpcDesignReviewRule());
        }
        if (job.getTargetBranch() != null && !job.getTargetBranch().isEmpty()) {
            // Checked after the content rules above, right before the final
            // commit-message check -- see StagingSkipRule's class javadoc.
            rules.add(new StagingSkipRule());
            // Always last: verifies commit.txt is present and agent-authored.
            rules.add(new CommitMessageRule());
        }
        return rules;
    }

    /**
     * Runs all active enforcement rules in sequence.
     *
     * <p>For each rule that detects a violation, a correction session is started
     * and the check is repeated until the violation is resolved or the rule's
     * maximum retry count is exhausted. Rules are independent: a failure in one
     * rule does not prevent subsequent rules from running.</p>
     *
     * <p>Exits early if the agent commits during a correction session — the
     * tampering-detection path in {@code GitManagedJob} handles that case.</p>
     *
     * <p>Exits immediately, running no rule, when the agent reported a
     * {@link BlockReport} for this job: it declared it could not proceed, so
     * retrying a rule would re-ask a question the agent already answered. The
     * block is the terminal outcome (see {@link CodingAgentJobEvent#statusFor}),
     * not a violation to correct.</p>
     *
     * <p>A rule that exhausts its retries is retired for good only when its
     * per-rule cap exceeded the absolute ceiling (re-running would hit the
     * ceiling again), an exhaustion fallback resolved it, or it reports no
     * retries left (see {@link EnforceChangesRule}'s whole-job budget). Otherwise it
     * re-enters across passes, bounded by the global total-attempt cap. A rule
     * retired after {@link #MAX_NO_PROGRESS_ATTEMPTS} attempts that changed
     * nothing is remembered with the working-tree fingerprint it stalled on:
     * it is skipped while the tree still matches, and re-enters once something
     * else, such as another rule's correction, changes the tree.</p>
     */
    void run() {
        BlockReport blockReport = job.sessionAccumulator().blockReport();
        if (blockReport != null) {
            // A reported block is the outcome, not a violation; no rule is retried.
            log("Enforcement skipped — agent reported blocked (" + blockReport.getCategory()
                    + (blockReport.isVerified() ? "" : ", unverified") + ")");
            job.harnessStatus().unusual("Enforcement skipped: agent reported blocked ("
                    + blockReport.getCategory() + ")");
            return;
        }
        List<EnforcementRule> rules = buildActiveRules();
        int totalAttempts = 0;
        boolean anyRuleCorrectionRan;
        Set<String> skipNoted = new HashSet<>();
        Set<String> exhaustedRules = new HashSet<>();
        Map<String, String> stalledRules = new HashMap<>();
        do {
            // The RestartGovernor is the universal stop: once the global session
            // cap or the job-wide dollar/turn budget is exhausted, no further
            // correction sessions may launch regardless of per-rule caps.
            if (!job.restartGovernor().canLaunchSession()) {
                warn("Enforcement halted before completion -- " + job.restartGovernor().blockReason());
                break;
            }
            anyRuleCorrectionRan = false;
            for (EnforcementRule rule : rules) {
                String ruleName = rule.getName();
                if (exhaustedRules.contains(ruleName)) {
                    continue;
                }
                if (stalledRules.containsKey(ruleName)
                        && stalledRules.get(ruleName).equals(workingTreeFingerprint(rule))) {
                    continue;
                }
                // Nothing to review when the pass changed nothing; see unchangedPassSkipReason.
                String skipReason = unchangedPassSkipReason(ruleName);
                if (skipReason != null) {
                    if (skipNoted.add(ruleName)) {
                        log("Enforcement rule '" + ruleName + "': skipped — primary phase made no changes");
                        job.harnessStatus().unusual("Phase '" + ruleName + "' skipped: " + skipReason);
                    }
                    continue;
                }
                if (!rule.isViolated(job)) {
                    log("Enforcement rule '" + ruleName + "': no violation");
                    continue;
                }

                log("Enforcement rule '" + ruleName + "': violation detected");

                // Re-evaluated before every attempt (loop foot); environment-determined
                // means zero further retries. See classifyViolation.
                ViolationClassification classification = rule.classifyViolation(job);

                // Correction attempts in a single pass are bounded by the rule's own cap
                // and the absolute safety ceiling, whichever is smaller. When the rule's
                // cap exceeds the ceiling, the ceiling is what stops the pass — and in that
                // case the rule is retired afterwards so it cannot re-enter and run away.
                int ruleCap = Math.min(rule.getMaxRetries(), CodingAgentJob.DEFAULT_MAX_RULE_ENTRIES);
                boolean ceilingLimited = rule.getMaxRetries() > CodingAgentJob.DEFAULT_MAX_RULE_ENTRIES;
                int attempts = 0;
                int noProgressAttempts = 0;
                while (!classification.isEnvironmentDetermined()
                        && attempts < ruleCap
                        && noProgressAttempts < MAX_NO_PROGRESS_ATTEMPTS
                        && rule.isViolated(job)
                        && !job.hasAgentCommitted()
                        && totalAttempts < CodingAgentJob.DEFAULT_MAX_TOTAL_ENFORCEMENT_ATTEMPTS
                        && job.restartGovernor().canLaunchSession()) {
                    attempts++;
                    totalAttempts++;
                    anyRuleCorrectionRan = true;
                    log("Enforcement rule '" + ruleName
                            + "': correction attempt " + attempts);
                    String treeBefore = workingTreeFingerprint(rule);
                    String correctionPrompt = rule.buildCorrectionPrompt(job);
                    if (correctionPrompt != null) {
                        job.runCorrectionSession(correctionPrompt, ruleName);
                    } else {
                        if ("enforce-changes".equals(ruleName)) {
                            job.setEnforcementAttempt(job.getEnforcementAttempt() + 1);
                            log("enforce_changes found no changes; restarting PRIMARY (retry "
                                    + job.getEnforcementAttempt() + ")");
                        }
                        Path rerunCommitFile = job.resolveWorkingPath("commit.txt");
                        String savedForRerun = null;
                        if (rerunCommitFile != null && Files.exists(rerunCommitFile)) {
                            try { savedForRerun = Files.readString(rerunCommitFile, StandardCharsets.UTF_8); }
                            catch (IOException e) { warn("Could not save commit.txt: " + e.getMessage()); }
                        }
                        String previousActivity = job.getCurrentActivity();
                        if (!"enforce-changes".equals(ruleName)) {
                            job.setCurrentActivity(ruleName);
                        }
                        try {
                            job.executeSingleRun();
                        } finally {
                            job.setCurrentActivity(previousActivity);
                        }
                        boolean rerunWroteCommit = rerunCommitFile != null && Files.exists(rerunCommitFile);
                        if (!rerunWroteCommit && savedForRerun != null && rerunCommitFile != null) {
                            try { Files.writeString(rerunCommitFile, savedForRerun, StandardCharsets.UTF_8); }
                            catch (IOException e) { warn("Could not restore commit.txt: " + e.getMessage()); }
                        }
                    }
                    rule.onCorrectionAttempted(job);
                    if (job.hasAgentCommitted()) break;
                    noProgressAttempts = treeBefore != null && treeBefore.equals(workingTreeFingerprint(rule))
                            ? noProgressAttempts + 1 : 0;
                    // Re-classify while still violated, so a correction that made the
                    // remaining violation environment-determined stops the loop.
                    if (rule.isViolated(job)) classification = rule.classifyViolation(job);
                }

                if (!job.hasAgentCommitted() && rule.isViolated(job)) {
                    boolean stalled = noProgressAttempts >= MAX_NO_PROGRESS_ATTEMPTS;
                    if (classification.isEnvironmentDetermined() || stalled || attempts >= ruleCap) {
                        String reason;
                        boolean retireForGood;
                        if (classification.isEnvironmentDetermined()) {
                            reason = "violation is environment-determined and was not retried — "
                                    + classification.getReason();
                            retireForGood = true;
                        } else if (stalled) {
                            reason = noProgressAttempts + " consecutive correction attempts left the working"
                                    + " tree unchanged and the violation in place";
                            retireForGood = false;
                        } else if (ceilingLimited) {
                            reason = "reached the absolute entry ceiling of "
                                    + CodingAgentJob.DEFAULT_MAX_RULE_ENTRIES
                                    + " and was skipped to prevent runaway cost";
                            retireForGood = true;
                        } else {
                            reason = "exhausted " + attempts + " retries without resolution";
                            retireForGood = false;
                        }
                        recordRetirement(ruleName, reason);
                        if ("post-completion-command".equals(ruleName)) job.setPostCompletionCapHit(true);
                        boolean fallbackApplied = applyExhaustionFallback(rule, job);
                        // Retire for good when a later pass has nothing left to attempt;
                        // a stalled rule re-enters once something changes the tree.
                        if (retireForGood || fallbackApplied || rule.getMaxRetries() == 0) {
                            exhaustedRules.add(ruleName);
                        } else if (stalled) {
                            String stalledOn = workingTreeFingerprint(rule);
                            if (stalledOn != null) stalledRules.put(ruleName, stalledOn);
                        }
                    } else if (totalAttempts >= CodingAgentJob.DEFAULT_MAX_TOTAL_ENFORCEMENT_ATTEMPTS) {
                        // The job-wide ceiling stopped this rule before its own cap; the rule
                        // is left violated, so record why alongside the other retirement paths
                        // rather than only logging it.
                        recordRetirement(ruleName, "reached the job-wide ceiling of "
                                + CodingAgentJob.DEFAULT_MAX_TOTAL_ENFORCEMENT_ATTEMPTS
                                + " total enforcement attempts before the violation was resolved");
                    }
                } else if ("post-completion-command".equals(ruleName) && ((PostCompletionCommandRule) rule).isCapHit()) {
                    job.setPostCompletionCapHit(true);
                }
                if (totalAttempts >= CodingAgentJob.DEFAULT_MAX_TOTAL_ENFORCEMENT_ATTEMPTS) break;
            }
        } while (totalAttempts < CodingAgentJob.DEFAULT_MAX_TOTAL_ENFORCEMENT_ATTEMPTS
                && anyRuleCorrectionRan && !job.hasAgentCommitted());

        if (totalAttempts >= CodingAgentJob.DEFAULT_MAX_TOTAL_ENFORCEMENT_ATTEMPTS) {
            warn("Enforcement aborted after " + totalAttempts + " total attempts (cap: "
                    + CodingAgentJob.DEFAULT_MAX_TOTAL_ENFORCEMENT_ATTEMPTS + ") — giving up to"
                    + " avoid an unbounded retry loop");
        }
    }

    /**
     * Retires a rule: logs it, reports it as an unusual harness status, and
     * records it on the job's {@link JobSessionAccumulator} so the reason
     * travels on the completion event and is visible in {@code workstream_get_job}
     * and {@code workstream_context}.
     *
     * @param ruleName the rule being retired
     * @param reason   why the rule was retired (environment-determined, no
     *                 progress, ceiling, or exhausted retries)
     */
    private void recordRetirement(String ruleName, String reason) {
        String retirement = "Enforcement rule '" + ruleName + "' retired: " + reason;
        warn(retirement);
        job.harnessStatus().unusual(retirement);
        job.sessionAccumulator().recordEnforcementRetirement(retirement);
    }

    /**
     * Returns a fingerprint of the job's uncommitted working-tree state as it
     * bears on {@code rule}: every changed file outside scratch space, plus the
     * rule's own {@linkplain EnforcementRule#getProgressPaths() progress paths};
     * see {@link GitOperations#fingerprintUncommittedState}.
     *
     * <p>A job without a working directory has no tree to judge; git would
     * otherwise inspect the JVM's own working directory.</p>
     *
     * @param rule the rule whose progress is being measured
     * @return the fingerprint, or {@code null} when it cannot be computed (no
     *         working directory, not a git working tree, a failed status
     *         query), in which case no attempt is ever judged to have made no
     *         progress
     */
    private String workingTreeFingerprint(EnforcementRule rule) {
        if (job.getWorkingDirectory() == null) {
            return null;
        }
        try {
            return GitOperations.fingerprintUncommittedState(job.getWorkingDirectory(),
                    rule.getProgressPaths().toArray(new String[0]));
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Invokes the rule-specific fallback when a rule's per-pass cap is exhausted.
     * The fallback writes a usable commit message so the job can proceed.
     *
     * @return {@code true} if a fallback was applied (so the rule is now resolved
     *         and should not be re-entered); {@code false} if the rule has no
     *         fallback
     */
    private boolean applyExhaustionFallback(EnforcementRule rule, CodingAgentJob job) {
        if (!"commit-message".equals(rule.getName())) return false;

        // The fallback synthesises a subject from the files the job changed — a
        // description of what was done. That is a reasonable
        // stand-in when the agent worked and merely failed to describe itself,
        // and a fabrication when the primary phase hard-failed: it would label a
        // tree the agent never successfully worked on with a message implying it
        // had. Downstream, that message is what a reviewer reads and what the
        // status rollup treats as a completed unit of work.
        //
        // Refusing here leaves the rule unresolved, which is the honest outcome:
        // the job reports a failure it actually had rather than a success it
        // manufactured.
        if (job.isPrimaryPhaseHardFailed()) {
            warn("commit-message rule: not writing a fallback commit message because"
                    + " the primary phase hard-failed; a generated message would"
                    + " describe work that was not done");
            job.harnessStatus().unusual("commit-message fallback suppressed after a"
                    + " hard primary failure");
            return false;
        }

        Path commitFile = job.resolveWorkingPath("commit.txt");
        if (commitFile == null) return false;
        String fallback = job.commitMessageBuilder().buildExhaustionFallback(job);
        try {
            Files.writeString(commitFile, fallback, StandardCharsets.UTF_8);
            log("commit-message rule: wrote fallback commit message to commit.txt");
            return true;
        } catch (IOException e) {
            warn("Could not write fallback commit.txt: " + e.getMessage());
            return false;
        }
    }
}
