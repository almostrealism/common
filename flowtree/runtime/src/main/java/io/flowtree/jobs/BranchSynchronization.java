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
import io.flowtree.git.StatusEntry;
import io.flowtree.git.TransientGitException;
import org.almostrealism.io.ConsoleFeatures;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Brings one repository's working branch up to date with its remote and its
 * base branch before the agent starts, and remembers what it did so the harness
 * can decide afterwards what may be published.
 *
 * <p>The primary repository and every dependent repository each have one of
 * these, prepared by the same {@link #prepare()}. {@link GitRepositorySetup}
 * creates them; {@link GitCommitHandler} asks them whether the branch still is
 * what the harness left and whether {@code origin} lacks it.</p>
 *
 * <h2>How the branch is brought up to date</h2>
 * <p>The branch's content, never its pull request's state, decides:</p>
 * <ul>
 *   <li>A branch contained in {@code origin/<base>} by ancestry, as after its
 *       pull request merged with a merge commit, is fast-forwarded to the base.</li>
 *   <li>A branch whose every change is in the base by content
 *       ({@link LeftoverBranch#isContainedInBase()}), as after a squash or rebase
 *       merge, is continued from the base; see {@link #restartFromBase()}.</li>
 *   <li>Any other branch keeps its work and has the base merged in. A conflict
 *       is left in progress for the agent to resolve, and {@link GitCommitHandler}
 *       produces the merge commit.</li>
 * </ul>
 *
 * <p>A branch that exists on {@code origin} starts from there. A local commit
 * {@code origin} lacks is kept only when it is a synchronization the harness
 * itself recorded ({@link #syncRef()}); see {@link #advanceToRemote()}.</p>
 *
 * <p>No step rewrites the remote branch: every resulting head descends from
 * {@code origin/<target>}, so publishing it is a fast-forward. No step discards
 * a commit without first recording it ({@link #preserveTip}).</p>
 */
class BranchSynchronization implements ConsoleFeatures {

    /**
     * Attempts for a transient git sync step (fetch, pull, reset) before it is
     * reported as an infrastructure failure. A non-fast-forward sync or a lock
     * held by a concurrent process usually clears within a couple of tries.
     */
    private static final int SYNC_ATTEMPTS = 3;

    /** Backoff unit between sync retries; the wait grows linearly per attempt. */
    private static final long SYNC_BACKOFF_MILLIS = 500L;

    /** Most file names listed in a log message about conflicts. */
    private static final int MAX_LISTED_CONFLICTS = 10;

    /** Most file names listed in the label of a stash. */
    private static final int MAX_LISTED_RESIDUE = 5;

    /** The job the repository is prepared for. */
    private final GitManagedJob job;

    /** The repository's working directory. */
    private final String repoPath;

    /** Whether this is the job's own repository rather than a dependent one. */
    private final boolean primary;

    /** Files left with conflict markers by the base merge, in status order. */
    private final List<String> conflictFiles = new ArrayList<>();

    /** The base commit of a conflicting merge left in progress, or {@code null}. */
    private String mergeParent;

    /**
     * The branch's {@code HEAD} when that conflicting merge was started, or
     * {@code null}. A merge cannot change {@code HEAD} while it is in progress,
     * so a different {@code HEAD} means the agent started another merge.
     */
    private String mergeTarget;

    /**
     * The remote-tracking name of the base the branch is synchronized with, set
     * once {@code origin} is fetched; see {@link #resolveRemoteBase()}.
     */
    private String remoteBase;

    /** The {@code HEAD} the preparation left, before the agent ran. */
    private String preparedHead;

    /**
     * The synchronization with the base that {@code HEAD} was left at: the
     * base's head, a restart, or a clean merge, made by this job or by an
     * earlier one that never published it. It holds no commit of an agent's, so
     * it may be published by itself. {@code null} when the branch needed none.
     */
    private String syncCommit;

    /** Whether {@link #syncCommit} has exactly the base's content. */
    private boolean baseContentOnly;

    /** Whether the branch holds work of its own that the base does not have. */
    private boolean keepsOwnWork;

    /**
     * Creates the synchronization of one repository. Nothing runs until
     * {@link #prepare()}.
     *
     * @param job      the owning job, for the branches and the commit identity
     * @param repoPath the repository's working directory
     * @param primary  whether this is the job's own repository
     */
    BranchSynchronization(GitManagedJob job, String repoPath, boolean primary) {
        this.job = job;
        this.repoPath = repoPath;
        this.primary = primary;
    }

    /**
     * Puts the repository on the target branch, up to date with its remote and
     * its base.
     *
     * <ol>
     *   <li>Pin the push target, so a bare push cannot reach the base's upstream.</li>
     *   <li>Stash uncommitted residue that would block a branch switch.</li>
     *   <li>Fetch {@code origin}, dropping the remote-tracking refs of branches
     *       deleted there: a finished branch the host deleted must not look as
     *       though it still needed publishing. A dependent repository may be a
     *       local one with no {@code origin} at all, and then skips this; the
     *       job's own repository is published to {@code origin}, so one that
     *       cannot be fetched ends the job.</li>
     *   <li>Check out the target branch.</li>
     *   <li>Advance it to {@code origin/<target>} when that exists.</li>
     *   <li>Synchronize it with the base; see the class documentation.</li>
     * </ol>
     *
     * @throws TransientGitException if origin cannot be reached or synced with
     * @throws IOException           if a git command fails
     * @throws InterruptedException  if a command is interrupted
     */
    void prepare() throws IOException, InterruptedException {
        log("Preparing branch " + job.getTargetBranch() + " in " + repoPath);
        configurePushDefaults();
        stashResidue();

        if (!primary && !git().hasOriginRemote()) {
            log("No origin remote in " + repoPath + " -- skipping fetch");
        } else if (GitOperations.retryTransient(SYNC_ATTEMPTS, SYNC_BACKOFF_MILLIS,
                () -> git().execute("fetch", "--prune", "origin")) != 0) {
            throw new TransientGitException("Failed to fetch from origin after " + SYNC_ATTEMPTS
                    + " attempts in " + repoPath + " -- the branch cannot be brought up"
                    + " to date without current origin refs");
        }

        remoteBase = resolveRemoteBase();
        checkOutTargetBranch();
        if (remoteTargetExists()) {
            advanceToRemote();
        } else {
            log("No remote branch " + remoteTarget() + " in " + repoPath + " -- skipping pull");
        }
        if (hasRemoteBase()) {
            synchronizeWithBase();
        }
        preparedHead = head();
    }

    // ==================== What the synchronization did ====================

    /**
     * Returns whether this is the job's own repository.
     *
     * @return {@code false} for a dependent repository
     */
    boolean isPrimary() { return primary; }

    /**
     * Returns whether the base merge conflicted and was left in progress.
     *
     * @return {@code true} when the agent has a conflict to resolve
     */
    boolean hasConflict() { return mergeParent != null; }

    /**
     * Returns the files the base merge left with conflict markers.
     *
     * @return the conflicted paths, empty when the merge did not conflict
     */
    List<String> getConflictFiles() { return new ArrayList<>(conflictFiles); }

    /**
     * Returns the base commit of the merge left in progress. This is the
     * harness's own record, taken before the agent ran, unlike
     * {@code MERGE_HEAD}, which the agent can rewrite; see
     * {@link FileStager#trustedMergeParent}.
     *
     * @return the merge's second parent, or {@code null} when none is in progress
     */
    String getMergeParent() { return mergeParent; }

    /**
     * Returns the branch's {@code HEAD} when the merge left in progress was
     * started: the first parent that merge must still have when committed.
     *
     * @return the merge's first parent, or {@code null} when none was left in progress
     */
    String getMergeTarget() { return mergeTarget; }

    /**
     * Returns the commit {@code HEAD} must still contain for the branch not to
     * be behind its base: the base commit of a merge left in progress, or the
     * commit the synchronization moved the branch to.
     *
     * @return that commit, or {@code null} when nothing was synchronized
     */
    String syncedBaseCommit() { return mergeParent != null ? mergeParent : syncCommit; }

    /**
     * Returns the {@code HEAD} the preparation left for the agent.
     *
     * @return the commit, or {@code null} before {@link #prepare()}
     */
    String getPreparedHead() { return preparedHead; }

    /**
     * Returns whether the branch holds changes of its own that the base does
     * not have, so it was kept rather than started again from the base.
     *
     * @return {@code true} for a branch with work of its own
     */
    boolean keepsOwnWork() { return keepsOwnWork; }

    /**
     * Returns the branch's own commits that the base does not have; see
     * {@link LeftoverBranch#commitsNotInBase()}.
     *
     * @return the commits, each as its abbreviated hash and subject
     * @throws IOException          if a git command fails
     * @throws InterruptedException if a command is interrupted
     */
    List<String> commitsNotInBase() throws IOException, InterruptedException {
        return leftoverBranch().commitsNotInBase();
    }

    /**
     * Returns whether the synchronized head has exactly the base's content, so
     * publishing it moves the remote branch and gives a reviewer nothing to read.
     *
     * @return {@code true} for a branch fast-forwarded to, or continued from, the base
     */
    boolean hasOnlyBaseContent() { return baseContentOnly; }

    // ==================== What became of it ====================

    /**
     * Returns whether {@code HEAD} is still exactly the commit the harness
     * left, with no merge in progress. Exact equality is what keeps a commit the
     * agent made on top, which never passed the staging guardrails, from being
     * published with it.
     *
     * @return {@code true} when the branch is the harness's synchronization alone
     * @throws IOException          if a git command fails
     * @throws InterruptedException if a command is interrupted
     */
    boolean isUnchanged() throws IOException, InterruptedException {
        return syncCommit != null && !GitOperations.isMergeInProgress(repoPath) && syncCommit.equals(head());
    }

    /**
     * Returns whether {@code origin} has the target branch and lacks
     * {@code HEAD}. A branch {@code origin} does not have is behind nothing, so
     * it is not unpublished in this sense.
     *
     * @return {@code true} when the remote branch is missing local commits
     * @throws IOException          if a git command fails
     * @throws InterruptedException if a command is interrupted
     */
    boolean isUnpublished() throws IOException, InterruptedException {
        return remoteTargetExists() && !git().isAncestor("HEAD", remoteTarget());
    }

    /**
     * Returns whether {@code HEAD} no longer contains what the synchronization
     * brought in: the agent aborted the merge or reset it away, so the branch
     * is behind its base again.
     *
     * @return {@code true} when the synchronization was abandoned
     * @throws IOException          if a git command fails
     * @throws InterruptedException if a command is interrupted
     */
    boolean isAbandoned() throws IOException, InterruptedException {
        String base = syncedBaseCommit();
        return base != null && !GitOperations.isMergeInProgress(repoPath) && !git().isAncestor(base, "HEAD");
    }

    /**
     * Returns whether the agent committed the merge left in progress itself. Such
     * a commit never passed the staging guardrails or the
     * {@code accepted_merge_resolutions} checks of {@link RepositoryCommitter}.
     *
     * @return {@code true} when the merge was committed outside the harness
     * @throws IOException          if a git command fails
     * @throws InterruptedException if a command is interrupted
     */
    boolean isMergeCommittedByAgent() throws IOException, InterruptedException {
        return mergeParent != null && !GitOperations.isMergeInProgress(repoPath)
                && git().isAncestor(mergeParent, "HEAD");
    }

    /**
     * Returns whether the agent ran {@code git commit} itself on top of the
     * branch the harness prepared, whether or not it needed synchronizing. Such
     * a commit never passed the staging guardrails. An untouched branch, one
     * reset to before the prepared commit ({@link #isAbandoned()}) and a
     * conflicting merge ({@link #isMergeCommittedByAgent()}) are not reported here.
     *
     * @return {@code true} when {@code HEAD} is beyond the prepared commit
     * @throws IOException          if a git command fails
     * @throws InterruptedException if a command is interrupted
     */
    boolean isCommittedOnByAgent() throws IOException, InterruptedException {
        return preparedHead != null && mergeParent == null && !GitOperations.isMergeInProgress(repoPath)
                && !preparedHead.equals(head()) && git().isAncestor(preparedHead, "HEAD");
    }

    // ==================== Preparation steps ====================

    /**
     * Applies the repository-local git configuration that keeps an agent's push
     * from reaching the base's upstream; {@link GitRepositorySetup} explains
     * both settings. This protection is not best effort: a write that fails
     * ends the preparation.
     *
     * @throws IOException          if a git command fails or exits non-zero
     * @throws InterruptedException if a command is interrupted
     */
    private void configurePushDefaults() throws IOException, InterruptedException {
        git().executeForResult("config", "push.default", "current").requireSuccess();
        git().executeForResult("config", "branch.autoSetupMerge", "false").requireSuccess();
    }

    /**
     * Stashes uncommitted changes an earlier job left, wiping the working tree
     * when the stash itself fails (a file left in a {@code needs merge} state,
     * for one). Stashing only preserves residue for later inspection; letting
     * the new job proceed takes priority.
     *
     * <p>A failed {@code git status} aborts the preparation rather than reading
     * as a clean tree, because the steps that follow can hard-reset it.</p>
     *
     * @throws IOException          if the tree cannot be listed or cleaned
     * @throws InterruptedException if a command is interrupted
     */
    private void stashResidue() throws IOException, InterruptedException {
        List<String> dirty = GitOperations.requireChangedFiles(repoPath);
        if (dirty.isEmpty()) return;

        Set<String> excluded = job.getAllExcludedPatterns();
        List<String> work = dirty.stream()
                .filter(file -> !FileStager.matchesAnyPattern(file, excluded)).toList();
        String files = listed(work.isEmpty() ? dirty : work, MAX_LISTED_RESIDUE);
        if (work.isEmpty()) {
            log("Only excluded files are dirty in " + repoPath + " (" + files
                    + ") -- stashing to allow branch switch");
        } else {
            warn("Uncommitted changes found in " + repoPath + ": " + files + " -- stashing");
        }

        if (git().execute("stash", "push", "--include-untracked", "-m",
                "flowtree: interrupted job residue before " + job.getTaskId() + " [" + files + "]") != 0) {
            warn("Failed to stash uncommitted changes in " + repoPath + " (" + files
                    + ") -- wiping working tree to allow new job to proceed");
            wipeWorkingTree();
        }
    }

    /**
     * Discards every uncommitted change: aborts a merge in progress, resets the
     * index and working tree to {@code HEAD} and removes untracked files.
     *
     * @throws IOException          if the tree cannot be cleaned
     * @throws InterruptedException if a command is interrupted
     */
    private void wipeWorkingTree() throws IOException, InterruptedException {
        if (GitOperations.isMergeInProgress(repoPath)) {
            git().execute("merge", "--abort");
        }
        git().executeForResult("reset", "--hard", "HEAD").requireSuccess();
        git().executeForResult("clean", "-fd").requireSuccess();
        log("Working tree wiped (stash fallback) in " + repoPath);
    }

    /**
     * Checks out the target branch, creating it when it exists nowhere.
     *
     * <p>Whether a missing branch may be created is the job's setting for its
     * own repository only. A dependent repository gets its branch whenever a
     * job first needs one there, so it is always created.</p>
     *
     * @throws IOException          if the branch cannot be checked out
     * @throws InterruptedException if a command is interrupted
     */
    private void checkOutTargetBranch() throws IOException, InterruptedException {
        String target = job.getTargetBranch();
        if (primary) {
            if (!job.ensureOnTargetBranch()) {
                throw new RuntimeException("Failed to switch to target branch: " + target);
            }
            return;
        }
        boolean exists = git().branchExists(target);
        if (!git().checkoutBranch(target, remoteBase, true, false)) {
            throw new IOException("git checkout " + (exists ? "" : "-b ") + target + " failed in " + repoPath);
        }
    }

    /**
     * Returns the base the target branch is created from and synchronized with:
     * {@code origin/<base>}, or, in a dependent repository that has no such
     * branch, the repository's own default branch. A dependent repository need
     * not share the primary's base-branch name, which the job states for its own
     * repository. When neither resolves, {@code origin/<base>} is returned, so a
     * branch creation fails naming the expected ref.
     *
     * @return the remote-tracking name of the base
     * @throws IOException          if a git command fails
     * @throws InterruptedException if a command is interrupted
     */
    private String resolveRemoteBase() throws IOException, InterruptedException {
        String named = "origin/" + job.getBaseBranch();
        if (primary || git().refExists("refs/remotes/" + named)) return named;
        GitOperations.Result head = git().executeForStdout(
                "symbolic-ref", "--quiet", "--short", "refs/remotes/origin/HEAD");
        String defaultBranch = head.output().trim();
        return head.succeeded() && git().refExists("refs/remotes/" + defaultBranch) ? defaultBranch : named;
    }

    /**
     * Puts the branch at {@code origin/<target>}: by fast-forward when possible,
     * otherwise by a hard reset. Both race with a remote branch that moves
     * meanwhile, so each is retried.
     *
     * <p>A local commit {@code origin} lacks was left by an earlier job that did
     * not publish it, and may be one the harness refused because an agent made
     * it outside the staging guardrails. Anything built on it would publish it,
     * so the branch is reset to {@code origin} and the commit stays reachable
     * ({@link #preserveTip}). Two heads ahead of {@code origin} are kept: a
     * synchronization the harness recorded, and any head of a job that does not
     * push, whose commits are meant to stay in this checkout.</p>
     *
     * @throws TransientGitException if the branch cannot be put there
     * @throws IOException           if a git command fails
     * @throws InterruptedException  if a command is interrupted
     */
    private void advanceToRemote() throws IOException, InterruptedException {
        String remote = remoteTarget();
        if (isUnpublished()) {
            if (git().isAncestor(remote, "HEAD") && (!job.isPushToOrigin() || isRecordedSync())) {
                log("Keeping " + head() + ", ahead of " + remote + ", in " + repoPath);
                return;
            }
            warn("Local commits on " + job.getTargetBranch() + " in " + repoPath + " are not on "
                    + remote + "; resetting to it");
            preserveTip(head());
        } else if (GitOperations.retryTransient(SYNC_ATTEMPTS, SYNC_BACKOFF_MILLIS,
                () -> git().execute("pull", "--ff-only", "origin", job.getTargetBranch())) == 0) {
            log("Up to date with " + remote + " at " + head() + " in " + repoPath);
            return;
        }
        if (GitOperations.retryTransient(SYNC_ATTEMPTS, SYNC_BACKOFF_MILLIS,
                () -> git().execute("reset", "--hard", remote)) != 0) {
            throw new TransientGitException("Failed to sync with " + remote + " in " + repoPath);
        }
        log("Reset to " + remote + " at " + head() + " in " + repoPath);
    }

    // ==================== Synchronization with the base ====================

    /**
     * Brings the branch up to date with the base; the class documentation
     * describes each case.
     *
     * @throws IOException          if a git command fails
     * @throws InterruptedException if a command is interrupted
     */
    private void synchronizeWithBase() throws IOException, InterruptedException {
        LeftoverBranch branch = leftoverBranch();
        if (branch.continuesBase()) {
            resumeUnpublished(true);
        } else if (git().isAncestor("HEAD", remoteBase)) {
            fastForwardTo(remoteBase);
            recordSync(true);
        } else if (branch.isContainedInBase()) {
            restartFromBase();
            recordSync(true);
        } else {
            keepsOwnWork = true;
            if (git().isAncestor(remoteBase, "HEAD")) {
                resumeUnpublished(false);
            } else {
                mergeBase();
            }
        }
    }

    /**
     * Continues a branch whose every change is already in the base from the
     * base's content, without discarding or force-pushing anything: a commit
     * with the base's tree is created whose first parent is the branch's tip and
     * whose second parent is the base, and the branch is fast-forwarded to it.
     * The old tip stays in the branch's history, so it needs no ref of its own,
     * the content is exactly the base's, and publishing it is a fast-forward of
     * {@code origin/<target>}.
     * Resetting only the local branch would leave the old remote head in place,
     * and the push reconciliation would merge it back in.
     *
     * @throws IOException          if a git command fails
     * @throws InterruptedException if a command is interrupted
     */
    private void restartFromBase() throws IOException, InterruptedException {
        String oldTip = head();
        String baseHead = git().revision(remoteBase);
        String target = job.getTargetBranch();
        String message = "Continue " + target + " from " + remoteBase + "\n\n"
                + "Every change on " + target + " at " + oldTip + " is already in "
                + remoteBase + " at " + baseHead + ", so the branch continues from the base's"
                + " content. The earlier tip is this commit's first parent.\n";
        fastForwardTo(git().executeForResult("commit-tree", remoteBase + "^{tree}",
                "-p", oldTip, "-p", baseHead, "-m", message).requireSuccess().output().trim());
    }

    /**
     * Fast-forwards the branch to {@code revision}.
     *
     * @param revision a descendant of {@code HEAD}
     * @throws IOException          if the branch cannot be fast-forwarded
     * @throws InterruptedException if a command is interrupted
     */
    private void fastForwardTo(String revision) throws IOException, InterruptedException {
        if (git().execute("merge", "--ff-only", revision) != 0) {
            throw new IOException("Failed to bring " + job.getTargetBranch() + " in " + repoPath
                    + " up to date with " + remoteBase + " (fast-forward to " + revision + ")");
        }
    }

    /**
     * Merges the base into the branch. A conflict is recorded and left in
     * progress for the agent. A merge that fails without starting (no
     * {@code MERGE_HEAD}, as with unrelated histories) is not a conflict the
     * agent can resolve, so it fails the preparation.
     *
     * @throws IOException          if the merge cannot be started
     * @throws InterruptedException if a command is interrupted
     */
    private void mergeBase() throws IOException, InterruptedException {
        String target = head();
        String baseHead = git().revision(remoteBase);
        log("Merging " + remoteBase + " at " + baseHead + " into " + target + " in " + repoPath);
        int exitCode = git().execute("merge", remoteBase, "--no-edit", "-m",
                "Merge " + remoteBase + " into " + job.getTargetBranch());
        if (exitCode == 0) {
            recordSync(false);
            return;
        }
        if (!GitOperations.isMergeInProgress(repoPath)) {
            throw new IOException("git merge " + remoteBase + " failed (exit " + exitCode + ") in " + repoPath
                    + " without starting a merge; " + job.getTargetBranch()
                    + " cannot be synchronized with its base");
        }

        for (StatusEntry entry : GitOperations.requireStatusEntries(repoPath)) {
            if (entry.isUnmerged()) conflictFiles.add(entry.path());
        }
        mergeParent = baseHead;
        mergeTarget = target;
        log("Merge of " + remoteBase + " conflicted in " + repoPath + " (" + conflictFiles.size() + " file(s): "
                + listed(conflictFiles, MAX_LISTED_CONFLICTS) + ") -- left in progress for the agent to resolve");
    }

    /**
     * Records that the synchronization moved the branch to the current
     * {@code HEAD}, also under {@link #syncRef()} so that a later job can tell
     * this commit from one an agent made. Only a head made from what
     * {@code origin} has is recorded there: a job that does not push, or a
     * branch {@code origin} does not have, may carry local commits underneath.
     *
     * @param baseContentOnly whether that commit has exactly the base's content
     * @throws IOException          if a git command fails or the ref cannot be written
     * @throws InterruptedException if a command is interrupted
     */
    private void recordSync(boolean baseContentOnly) throws IOException, InterruptedException {
        this.syncCommit = head();
        this.baseContentOnly = baseContentOnly;
        if (job.isPushToOrigin() && remoteTargetExists()) {
            git().executeForResult("update-ref", syncRef(), syncCommit).requireSuccess();
        }
        log("Synchronized " + job.getTargetBranch() + " with " + remoteBase + " in " + repoPath
                + " (now at " + syncCommit + ")");
    }

    /**
     * Takes over a synchronization an earlier job recorded in this checkout and
     * never published, because it failed or was stopped first. The branch
     * already contains the base, so this job has nothing to synchronize, yet
     * {@code origin} is still behind. Any other head is left alone: having the
     * base's content does not show who made the commits that led to it.
     *
     * @param baseContentOnly whether {@code HEAD} has exactly the base's content
     * @throws IOException          if a git command fails
     * @throws InterruptedException if a command is interrupted
     */
    private void resumeUnpublished(boolean baseContentOnly) throws IOException, InterruptedException {
        log("Already up to date with " + remoteBase + " in " + repoPath);
        if (isRecordedSync() && isUnpublished()) {
            this.syncCommit = head();
            this.baseContentOnly = baseContentOnly;
            log("The synchronization at " + syncCommit + " in " + repoPath + " was never published");
        }
    }

    /**
     * Keeps {@code tip} reachable under
     * {@code refs/flowtree/replaced/<taskId>/<branch>} before the branch moves
     * away from it. The move is refused when the ref cannot be written, so
     * nothing is discarded unrecorded.
     *
     * @param tip the commit the branch points at now
     * @throws IOException          when the ref cannot be written
     * @throws InterruptedException if a command is interrupted
     */
    private void preserveTip(String tip) throws IOException, InterruptedException {
        String ref = "refs/flowtree/replaced/" + job.getTaskId() + "/" + job.getTargetBranch();
        git().executeForResult("update-ref", ref, tip).requireSuccess();
        log("Recorded the previous tip of " + job.getTargetBranch() + " (" + tip + ") as " + ref);
    }

    // ==================== Repository queries ====================

    /** Returns git operations bound to the repository, under the job's current identity. */
    private GitOperations git() { return job.gitOperations(repoPath); }

    /** Returns the comparison, by content, of the checked-out branch with its base. */
    private LeftoverBranch leftoverBranch() { return new LeftoverBranch(git(), repoPath, remoteBase); }

    /** Returns the remote-tracking name of the target branch. */
    private String remoteTarget() { return "origin/" + job.getTargetBranch(); }

    /** Returns the local ref naming the last synchronization the harness made on the published target branch. */
    private String syncRef() { return "refs/flowtree/synced/" + job.getTargetBranch(); }

    /** Returns whether {@code HEAD} is the synchronization recorded under {@link #syncRef()}. */
    private boolean isRecordedSync() throws IOException, InterruptedException {
        return head().equals(git().revision(syncRef()));
    }

    /** Returns the full hash of {@code HEAD}. */
    private String head() throws IOException, InterruptedException { return git().revision("HEAD"); }

    /** Returns whether {@code origin} had the target branch when last fetched. */
    private boolean remoteTargetExists() throws IOException, InterruptedException {
        return git().refExists("refs/remotes/" + remoteTarget());
    }

    /**
     * Returns whether there is a base to synchronize with: a base branch,
     * distinct from the target branch, that {@code origin} has.
     *
     * @return {@code true} when the base can be merged in
     * @throws IOException          if a git command fails
     * @throws InterruptedException if a command is interrupted
     */
    private boolean hasRemoteBase() throws IOException, InterruptedException {
        String base = job.getBaseBranch();
        if (base == null || base.isEmpty() || remoteBase.equals(remoteTarget())) return false;
        if (git().refExists("refs/remotes/" + remoteBase)) return true;
        log("Remote base branch " + remoteBase + " does not exist in " + repoPath + " -- skipping sync");
        return false;
    }

    /**
     * Joins the first {@code limit} of {@code files}, noting how many were left out.
     *
     * @param files the file names
     * @param limit the most names to list
     * @return the joined names
     */
    private static String listed(List<String> files, int limit) {
        return files.size() <= limit ? String.join(", ", files)
                : String.join(", ", files.subList(0, limit)) + " (+" + (files.size() - limit) + " more)";
    }

    @Override
    public String formatMessage(String msg) {
        String id = job.getTaskId();
        return "BranchSynchronization" + (id == null || id.isEmpty() ? "" : " [" + id + "]") + ": " + msg;
    }
}
