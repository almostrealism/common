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

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Predicate;

/**
 * Answers what became of the work a {@link GitManagedJob} produced: whether it
 * was committed, dropped by a staging guardrail, or left behind entirely.
 *
 * <p>These questions decide the job's completion status, and getting them
 * wrong is the failure this class exists to prevent — a job that produced real
 * changes, published none of them, and reported success, leaving the work in a
 * working directory on an agent host where nobody looks. Every path that drops
 * a job's output does so quietly, so the checks here are deliberately
 * suspicious: a question that could not be answered is answered as though work
 * were lost, never as though none existed.</p>
 *
 * <p>A view onto its job, reading the job's commit results and working tree
 * through the job's own accessors. The state it holds is what it recorded
 * itself: the repositories as the work found them, and the capture taken
 * when the work ended.</p>
 *
 * @author Michael Murray
 */
class JobWorkOutcome {

    /** The job whose work this reports on. */
    private final GitManagedJob job;

    /** Whether {@link #capture(boolean, Exception)} has run; {@link #capturedDescription} is authoritative once it has. */
    private boolean captured;

    /** The outcome recorded by {@link #capture(boolean, Exception)}; {@code null} means nothing was orphaned. */
    private String capturedDescription;

    /** The branch's repositories as recorded by {@link #capture(boolean, Exception)}, or {@code null} before it runs. */
    private BranchPullRequests capturedPullRequests;

    /** The repositories' state when the work started, or {@code null} before {@link #recordPreWorkState()}. */
    private WorkingTreeBaseline preWork;

    /** Why change validation refused the work, or {@code null} when it did not. */
    private ValidationRefusal refusal;

    /** Preserves the work of a job that fails after producing it. */
    private final WorkingTreeRescue rescue;

    /**
     * Creates an outcome view of {@code job}.
     *
     * @param job the job to report on
     */
    JobWorkOutcome(GitManagedJob job) {
        this.job = job;
        this.rescue = new WorkingTreeRescue(job);
    }

    /**
     * Records the state of the primary repository and every dependent
     * repository just before the job's work starts, so a later question about
     * what the work changed is answered against the trees the work found, not
     * against the base branch; see {@link #changedByWork(String)} and
     * {@link WorkingTreeRescue#recordPreWorkState(WorkingTreeBaseline)}.
     */
    void recordPreWorkState() {
        List<String> repositories = new ArrayList<>();
        repositories.add(job.getWorkingDirectory());
        repositories.addAll(job.getDependentRepoPaths());
        preWork = WorkingTreeBaseline.record(job, repositories);
        rescue.recordPreWorkState(preWork);
    }

    /**
     * Returns whether the job's work changed the repository at
     * {@code repoPath} — a new commit or different uncommitted changes since
     * {@link #recordPreWorkState()}. Before the work started there is no
     * baseline, and every repository reads as changed: "unchanged" is the
     * permission to skip a phase, so it is never granted on a guess.
     *
     * @param repoPath the primary working directory or a dependent repository
     * @return {@code true} unless the repository is provably as the work found it
     */
    boolean changedByWork(String repoPath) {
        return preWork == null || preWork.changed(repoPath);
    }

    /**
     * Records why change validation refused the job's work, when it did.
     *
     * @param refusal the refusal, or {@code null} when validation passed
     * @return {@code true} when a refusal was recorded, so the caller's
     *         validation should fail
     */
    boolean refuse(ValidationRefusal refusal) {
        if (refusal != null) this.refusal = refusal;
        return refusal != null;
    }

    /**
     * Returns why change validation refused the job's work.
     *
     * @return the refusal, or {@code null} when none was recorded
     */
    ValidationRefusal refusal() {
        return refusal;
    }

    /**
     * Returns the failure message of a job whose work change validation
     * refused: that nothing was committed, where the changes are, and — when a
     * rule recorded one — the rule that refused them, the refused paths and the
     * rule's message, so the job record says why without the session output.
     *
     * @return the failure message
     */
    String describeValidationFailure() {
        String text = "Job failed: change validation rejected this job's work, so nothing"
                + " was committed or pushed. The changes are still in the working tree on the"
                + " agent host.";
        return refusal == null
                ? text + " No rule recorded why; see the validation diagnostics in the session output."
                : text + " " + refusal.describe();
    }

    /**
     * Adds what became of the job's failed work to its completion event: the
     * rescue location and instructions, and the validation refusal.
     *
     * @param event the job's completion event
     */
    void describe(JobCompletionEvent event) {
        rescue.describe(event);
        event.withValidationRefusal(refusal);
    }

    /**
     * Returns the rescue of this job's work, which knows whether and where
     * the work was preserved.
     *
     * @return the rescue; never {@code null}
     */
    WorkingTreeRescue rescue() {
        return rescue;
    }

    /**
     * Returns whether every file the agent changed was dropped by a staging
     * guardrail: the working tree had changes to stage, but none of them
     * survived {@link FileStager}'s guardrails, so nothing was committed.
     *
     * <p>Different from "nothing to do" (a session that made no changes at
     * all): here the job DID produce a change and it was discarded, so the job
     * must not report success.</p>
     *
     * <p>Publication is asked across every repository, not just the primary
     * one. A job whose primary files were all skipped may still have committed
     * a dependent repo, and that job did not have all its changes dropped.</p>
     *
     * @return {@code true} when every changed file was skipped and nothing
     *         was committed anywhere
     */
    boolean allChangesDropped() {
        // A non-empty skip list is itself proof the commit handler ran.
        return !job.getSkippedFiles().isEmpty()
                && job.getStagedFiles().isEmpty()
                && !job.hasPublishedCommit();
    }

    /**
     * Returns whether the job committed in the repository at {@code repoPath},
     * the primary repository or a dependent one. A job whose git operations
     * never ran committed nowhere.
     *
     * @param repoPath a repository working directory
     * @return {@code true} when a commit was made in that repository
     */
    boolean committedIn(String repoPath) {
        GitCommitHandler handler = job.commitHandler();
        return handler != null && handler.hasCommittedIn(repoPath);
    }

    /**
     * Returns the pull-request view of the job's branch across its primary and
     * dependent repositories. Once {@link #capture(boolean, Exception)} has
     * run this is the view it recorded while the workspace lock was held,
     * because the repositories' {@code origin} remotes are read from working
     * directories that may belong to another job by the time the completion
     * event is built. Before that it is read from the job's directories now.
     *
     * @return the branch's pull requests; never {@code null}
     */
    BranchPullRequests branchPullRequests() {
        return capturedPullRequests != null ? capturedPullRequests : BranchPullRequests.forJob(job);
    }

    /**
     * Returns the review threads that hold back a job asked to act on review
     * feedback: unresolved, unanswered threads on the branch's open pull
     * requests (see {@link BranchPullRequests#unansweredThreads}), except those
     * in a repository the job committed to, since that commit may be the fix
     * the thread asked for. A job whose prompt does not
     * ask for review feedback is not held to them, and its pull requests are
     * not looked up.
     *
     * @param prompt       the job's task prompt
     * @param pullRequests the branch's pull requests in every repository
     * @return the threads left unaddressed, empty when there are none
     */
    List<BranchPullRequests.UnansweredThread> unaddressedReviewFeedback(
            String prompt, BranchPullRequests pullRequests) {
        if (!BranchPullRequests.asksForReviewFeedback(prompt)) return Collections.emptyList();
        return pullRequests.unansweredThreads().stream()
                .filter(thread -> !committedIn(thread.pullRequest().repoPath()))
                .toList();
    }

    /**
     * Returns the repositories whose review feedback a job asked to act on it
     * could not have checked: the open pull request, or its review threads,
     * could not be read (see {@link BranchPullRequests#unchecked}). As with
     * {@link #unaddressedReviewFeedback}, a repository the job committed to
     * is left out, and a job whose prompt does not ask for review feedback is
     * not held to any and looks nothing up.
     *
     * @param prompt       the job's task prompt
     * @param pullRequests the branch's pull requests in every repository
     * @return the repositories left unchecked, empty when there are none
     */
    List<BranchPullRequests.UncheckedRepository> uncheckedReviewFeedback(
            String prompt, BranchPullRequests pullRequests) {
        if (!BranchPullRequests.asksForReviewFeedback(prompt)) return Collections.emptyList();
        return pullRequests.unchecked().stream()
                .filter(repository -> !committedIn(repository.repoPath()))
                .toList();
    }

    /**
     * Returns whether a job that publishes its work (it has a target branch,
     * performs git operations, and is not a dry run) ended with nothing
     * committed in any repository.
     *
     * <p>That is the legitimate outcome of a session that deliberately changed
     * nothing. It is a failure to deliver only for a job that had to produce a
     * change, and deciding which applies is up to the caller.</p>
     *
     * @return {@code true} when the job would have published a commit and
     *         committed nothing
     */
    boolean publishedNothing() {
        return publishes() && !job.hasPublishedCommit() && !job.hasAgentCommitted();
    }

    /**
     * Returns a description of what the job was submitted to deliver and did
     * not, or {@code null} when nothing is missing.
     *
     * <p>Only work the harness published counts. A file the agent left under
     * an ignored path, or an answer it gave only in its session, is not a
     * deliverable: it reaches nobody. A commit made only locally, by a job
     * configured not to push to {@code origin}, is not published and does not
     * meet a commit deliverable. Neither does anything a job that does not
     * publish at all (a dry run, no target branch, no git operations) produces:
     * a declared commit deliverable is a contract, and a job that cannot meet
     * it fails rather than being let off the check.</p>
     *
     * <p>Only the primary repository's commit counts, because the deliverable
     * names the target branch there and {@link GitManagedJob#getStagedFiles()}
     * lists only primary-repository files. A job that committed only to a
     * dependent repository left the target branch without a commit, so that
     * commit is read from {@link GitManagedJob#getCommitHash()} rather than
     * from {@link GitManagedJob#hasPublishedCommit()}, which counts every
     * repository.</p>
     *
     * @param deliverable what the job was submitted to deliver, or {@code null}
     *                    when its submitter declared nothing
     * @return a description beginning {@code deliverableMissing=}, or {@code null}
     */
    String describeMissing(JobDeliverable deliverable) {
        if (deliverable == null) return null;
        boolean publishes = publishes();
        List<String> committed = publishes ? job.getStagedFiles() : Collections.emptyList();
        String primaryCommit = job.getCommitHash();
        boolean pushed = publishes && primaryCommit != null && !primaryCommit.isEmpty() && job.isPushToOrigin();
        if (deliverable.isMetBy(pushed, committed)) return null;
        String required = "deliverableMissing=" + deliverable.toWire() + ": the job was submitted to deliver "
                + deliverable.describe(publishes ? job.getTargetBranch() : "its target branch");
        if (!publishes) {
            return required + ", but it does not publish its work (it is a dry run, has no target"
                    + " branch, or performs no git operations)";
        }
        return required + ", and its published commit carried "
                + (committed.isEmpty() ? "no files" : String.join(", ", committed));
    }

    /**
     * Returns whether the job publishes its work at all: it has a target
     * branch, performs git operations, and is not a dry run.
     *
     * @return {@code true} when the job's work is meant to reach a branch
     */
    private boolean publishes() {
        return job.getTargetBranch() != null && !job.getTargetBranch().isEmpty()
                && job.performsGitOperations() && !job.isDryRun();
    }

    /**
     * Returns a description of work the job produced but never published, or
     * {@code null} when its output and its commit agree.
     *
     * <p>A git-managed job that finishes without a commit published nothing.
     * That is correct for a session that deliberately changed nothing — a
     * review that found no defect, an investigation that only reported — and
     * wrong for one that produced something. The two are told apart by what
     * the session left behind: uncommitted changes to non-excluded files in a
     * working tree, or an
     * {@linkplain GitManagedJob#hasAuthoredCommitMessage() authored commit
     * message}.</p>
     *
     * <p>Either one with no commit behind it means the job's output was
     * dropped on the way out, and every path that drops it does so quietly: a
     * {@link GitManagedJob#validateChanges()} that returned false, staging
     * guardrails that passed no file, a phase that threw after the work was
     * already made. Reporting success is what keeps those paths invisible.</p>
     *
     * <p>A tampering revert is checked first; see
     * {@link #describeRevertedWork()}.</p>
     *
     * @return the failure description, or {@code null} when nothing was orphaned
     */
    String describeUnpublishedWork() {
        if (captured) return capturedDescription;
        return computeUnpublishedWork();
    }

    /**
     * Records the outcome while the caller still holds the workspace lock.
     *
     * <p>{@link GitManagedJob#run()} releases that lock in its {@code finally}
     * block before the completion event is built, and the working-tree query
     * below reads a directory that the next job for the same workspace may
     * already have started editing. Asking afterwards can therefore report
     * another job's changes as this one's unpublished work. Asking here, at
     * the end of the locked region, reads the tree this job actually left.</p>
     *
     * <p>Only the primary working directory is read, because only it is under
     * the lock. {@code GitRepositorySetup} places dependent repositories as
     * sibling paths that another job may hold as its own primary, so reading
     * them here could attribute that job's tree to this one. Nothing is lost
     * by leaving them out: a dependent repository that had changes and did not
     * publish them is reported from {@link GitCommitHandler}'s own record of
     * what it committed, which is not a race and not a guess.</p>
     *
     * <p>{@code locked} says whether that region was in fact exclusive.
     * {@link WorkspaceLock#acquire(String)} can fail — an unwritable parent
     * directory, an I/O error — and lets the job continue unlocked, in which
     * case this reading has the same race it was added to remove. It is still
     * the best reading available, and taken here rather than later because
     * later is strictly worse, but the caller is told so it can say the
     * outcome was not observed under exclusion.</p>
     *
     * <p>This is also the last moment the tree is this job's, so a job that
     * did not succeed (it threw, every change was dropped, or work was left
     * unpublished) has its work rescued here; see {@link WorkingTreeRescue}.
     * Rescue is skipped entirely when {@code locked} is false: it commits and
     * pushes the tree to a durable, job-specific ref, and an unlocked snapshot
     * may interleave another job editing the same workspace, so publishing it
     * could present that job's changes as this one's rescued work. The job's
     * own failure is still reported, and the warning above records that the
     * snapshot was not observed under exclusion.</p>
     *
     * @param locked whether the workspace lock was held for this job
     * @param error  the exception the job failed with, or {@code null}
     */
    void capture(boolean locked, Exception error) {
        capturedDescription = computeUnpublishedWork();
        captured = true;
        capturedPullRequests = BranchPullRequests.forJob(job);
        if (!locked) {
            job.warn("Workspace lock was not held; the completion snapshot of "
                    + job.getWorkingDirectory() + " may not reflect this job alone, so its work"
                    + " is not rescued -- publishing a tree that may interleave another job's"
                    + " changes to this job's rescue ref would be worse than declining to rescue");
            return;
        }
        if (error != null) {
            rescue.preserve(error.getMessage() != null ? error.getMessage() : error.toString());
        } else if (allChangesDropped()) {
            rescue.preserve("every change was dropped by the staging guardrails");
        } else if (capturedDescription != null) {
            rescue.preserve(capturedDescription);
        }
    }

    /**
     * Computes the unpublished-work description from the job's current state.
     *
     * @return the failure description, or {@code null} when nothing was orphaned
     */
    private String computeUnpublishedWork() {
        if (!publishes()) return null;

        String reverted = describeRevertedWork();
        if (reverted != null) return reverted;

        GitCommitHandler handler = job.commitHandler();
        List<String> abandoned = handler != null
                ? handler.getDependentRepoFailures() : Collections.emptyList();
        if (!abandoned.isEmpty()) {
            return "A dependent repository had changes that were never published: "
                    + String.join("; ", abandoned)
                    + ". The rest of the job's work may have committed normally.";
        }

        if (job.hasPublishedCommit()) return null;
        if (job.hasAgentCommitted()) return null;

        boolean changesRemain = hasUncommittedChanges(job.getWorkingDirectory());
        boolean messageAuthored = job.hasAuthoredCommitMessage();
        if (!changesRemain && !messageAuthored) return null;

        String produced;
        if (changesRemain && messageAuthored) {
            produced = "the working tree still holds uncommitted changes and the agent wrote a"
                    + " commit message for them";
        } else if (changesRemain) {
            produced = "the working tree still holds uncommitted changes";
        } else {
            produced = "the agent wrote a commit message, so it had changes to describe, yet none"
                    + " of them reached the tree";
        }
        return "Nothing was committed or pushed, but the job produced work: " + produced
                + ". " + describeWhyNotCommitted()
                + " The work is still in the working directory on the agent host, unpublished.";
    }

    /**
     * Says why the job's work was not committed, so that a job which produced
     * work and published none never reports that without a cause: either the
     * commit step's own account of what it found
     * ({@link GitCommitHandler#describeCommitStep()}), or, when the commit step
     * never ran, where the job's execution ended ({@link JobRun#describeEnding()}).
     *
     * @return one or two sentences naming the cause
     */
    String describeWhyNotCommitted() {
        GitCommitHandler handler = job.commitHandler();
        if (handler != null) return handler.describeCommitStep();
        return "The commit step never ran. " + job.execution().describeEnding();
    }

    /**
     * Returns a description of primary-tree work the tampering revert
     * destroyed and no restart replaced, or {@code null} when there is none.
     *
     * <p>This is the one path where the harness itself destroys the session's
     * output, and unlike every other drop nothing is left behind afterwards —
     * no working tree holding the changes, no commit. Without this report the
     * job looks exactly like a session that deliberately did nothing.</p>
     *
     * <p>Checked against the primary commit hash alone rather than
     * {@link GitManagedJob#hasPublishedCommit()}. The revert destroyed
     * primary-tree work, and only a primary commit from the restart replaces
     * it; a dependent-repository commit is different work and would otherwise
     * mask the loss. The reported reason speaks of the agent's changes rather
     * than its commits, because {@link GitTamperingDetector#revert()} also
     * runs for a branch switch, where the reset discarded uncommitted state
     * and no commit ever existed.</p>
     *
     * @return the failure description, or {@code null} when nothing was reverted unreplaced
     */
    String describeRevertedWork() {
        String primaryCommit = job.getCommitHash();
        boolean primaryCommitted = primaryCommit != null && !primaryCommit.isEmpty();
        if (job.hasRevertedAgentWork() && !primaryCommitted) {
            return "Nothing was committed to the primary repository, and the agent's own changes"
                    + " to it were reverted as git tampering. Whatever they held was destroyed"
                    + " and no restart replaced it.";
        }
        return null;
    }

    /**
     * Returns whether any of the job's repositories holds uncommitted changes
     * that {@code git status} actually reported.
     *
     * <p>A query that could not run reads as "no changes" here. That is the
     * right answer for callers deciding whether there is work to act on — a
     * review session, a change-enforcement retry — because acting on a tree
     * nobody could read produces nothing. Callers deciding whether work may
     * have been LOST want {@link #mayHaveUncommittedChanges()} instead.</p>
     *
     * @return {@code true} when changes were observed in any repository
     */
    boolean observedUncommittedChanges() {
        return anyRepository(GitOperations::hasUncommittedChanges);
    }

    /**
     * Returns whether any of the job's repositories holds uncommitted changes,
     * treating a tree that could not be read as one that might.
     *
     * <p>The fail-closed form, for a question where a wrong "no" loses work:
     * whether the job still owes a commit message. See
     * {@link #hasUncommittedChanges(String)}.</p>
     *
     * <p>Covers every repository, which is safe for callers that run while the
     * job still holds its workspace lock. {@link #capture(boolean, Exception)} does not
     * use it, because by then a dependent repository may belong to whoever
     * runs next.</p>
     *
     * @return {@code true} when changes remain or a tree could not be read
     */
    boolean mayHaveUncommittedChanges() {
        return anyRepository(this::hasUncommittedChanges);
    }

    /**
     * Applies {@code test} to the primary working directory and every
     * dependent repository, stopping at the first {@code true}.
     *
     * @param test the per-repository question to ask
     * @return {@code true} when any repository answers {@code true}
     */
    private boolean anyRepository(Predicate<String> test) {
        if (test.test(job.getWorkingDirectory())) return true;
        for (String depPath : job.getDependentRepoPaths()) {
            if (test.test(depPath)) return true;
        }
        return false;
    }

    /**
     * Returns whether {@code repoPath} holds uncommitted changes to files
     * outside the standard exclusion set (see
     * {@link GitOperations#isExcludedPath(String)}), so harness artifacts such
     * as {@code commit.txt} do not read as work.
     *
     * <p>Fails closed. {@link GitOperations#getChangedFiles(String)} returns an
     * empty list when {@code git status} cannot run at all — an inaccessible
     * worktree, a missing git executable, an interrupted query — which is
     * indistinguishable from a clean tree. Every caller reads "no changes" as
     * permission to skip work, so a query that could not answer is treated as
     * "changes may exist" rather than "there are none".</p>
     *
     * @param repoPath the repository root to inspect
     * @return {@code true} when changes remain or the tree could not be read
     */
    boolean hasUncommittedChanges(String repoPath) {
        try {
            for (String file : GitOperations.requireChangedFiles(repoPath)) {
                if (!GitOperations.isExcludedPath(file)) return true;
            }
            return false;
        } catch (IOException e) {
            job.warn("Could not determine whether " + repoPath + " has uncommitted changes;"
                    + " assuming it does: " + e.getMessage());
            return true;
        }
    }
}
