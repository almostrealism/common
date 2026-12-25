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

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Handles repository cloning, branch preparation, and base-branch
 * synchronization for a {@link GitManagedJob} run.
 *
 * <p>This class encapsulates the setup phases that must complete before
 * the coding agent starts work: cloning the repository if absent, stashing
 * residual changes, checking out the target branch, pulling the latest
 * remote state, and optionally merging in changes from the base branch.</p>
 *
 * <p>When a merge attempt produces conflicts, {@link #hasMergeConflicts()}
 * returns {@code true} and {@link #getConflictFiles()} returns the list of
 * conflicted paths.  The merge is intentionally left in progress so that
 * the coding agent can resolve the conflict markers in place and produce a
 * proper two-parent merge commit via {@link GitCommitHandler}.</p>
 *
 * <h2>Push-target safety</h2>
 *
 * <p>Every checkout this class prepares — the primary working tree and each
 * dependent repo — is given two pieces of repository-local git configuration
 * that protect an agent's work from landing on the wrong branch:</p>
 * <ul>
 *   <li>{@code push.default=current} — a bare {@code git push} pushes to a
 *       remote branch of the <em>same name</em> as the current branch, never
 *       to the current branch's tracking branch.</li>
 *   <li>{@code branch.autoSetupMerge=false} — a branch created with
 *       {@code git checkout -b x origin/master} is not configured to track
 *       {@code origin/master}.</li>
 * </ul>
 *
 * <p>These close a gap the {@code block-branch-track-master} hook cannot see.
 * That hook refuses a command that <em>creates</em> a branch tracking master,
 * but it cannot inspect a branch that <em>already</em> tracks master: under
 * git's default {@code push.default=simple}, a bare {@code git push} on such a
 * branch pushes to master's upstream. Setting {@code push.default=current}
 * makes the push target the current branch's name regardless of what it
 * tracks, and disabling {@code branch.autoSetupMerge} stops the tracking link
 * from being set up in the first place. The configuration is applied as
 * repository-local git config (not relied upon from the agent image) so it
 * holds on every node regardless of the image's global git configuration.</p>
 */
class GitRepositorySetup implements ConsoleFeatures {

    /**
     * Attempts for a transient git sync step (fetch, pull, reset) before it is
     * reported as an infrastructure failure. A non-fast-forward sync or a lock
     * held by a concurrent process usually clears within a couple of tries.
     */
    private static final int SYNC_ATTEMPTS = 3;

    /** Backoff unit between sync retries; the wait grows linearly per attempt. */
    private static final long SYNC_BACKOFF_MILLIS = 500L;

    /** The job whose repository is being prepared. */
    private final GitManagedJob job;

    /** Set to {@code true} when a merge conflict is detected during base-branch sync. */
    private boolean mergeConflictsDetected;

    /** Paths of files that were in a conflicted state during base-branch synchronization. */
    private final List<String> conflictFiles = new ArrayList<>();

    /**
     * The base-branch commit merged in by {@link #synchronize()} when that
     * merge was left in progress for the agent, or {@code null}.
     */
    private String mergeParent;

    /**
     * The full hash of the clean base-synchronization merge commit
     * {@link #synchronize()} made in the primary repository (the no-conflict
     * path), or {@code null} when it made none; see {@link #wasBaseSynced()}.
     */
    private String baseSyncCommit;

    /**
     * Dependent repositories whose base-branch synchronization conflicted and
     * was left in progress for the agent to resolve; see
     * {@link #synchronizeDependent} and {@link DependentMergeConflict}.
     */
    private final List<DependentMergeConflict> dependentMergeConflicts = new ArrayList<>();

    /**
     * Dependent repositories whose base-branch synchronization conflicted, each
     * mapped to the full hash of the target branch's {@code HEAD} when the setup
     * started that merge — the merge's first parent. An in-progress merge whose
     * {@code HEAD} has moved is not the one the setup started, even when its
     * {@code MERGE_HEAD} still names the recorded base commit; see
     * {@link #getDependentMergeTarget(String)}.
     */
    private final Map<String, String> dependentMergeTargets = new LinkedHashMap<>();

    /**
     * Dependent repositories this setup brought up to date with their base by
     * creating a clean base-synchronization merge commit (the no-conflict path
     * of {@link #synchronizeDependent}), each mapped to the full hash of that
     * merge commit. A change is published only while that commit is still
     * contained in {@code HEAD}, so an agent that reset the clean merge away is
     * not published behind its base ({@link #isDependentSyncAbandoned}); and the
     * sync alone is published only while {@code HEAD} is exactly that commit, so
     * no commit the agent made itself is pushed without passing the staging
     * guardrails ({@link #wasDependentBaseSynced}).
     */
    private final Map<String, String> dependentReposBaseSynced = new LinkedHashMap<>();

    /**
     * Resolved dependent-repo filesystem path to its clone URL, in clone order.
     * Ordered so {@link #getDependentRepoPaths()} preserves the order the repos
     * were declared, and keyed by path so {@link #getDependentRepoUrl(String)}
     * can recover each repo's URL — which commit handling needs to report a
     * {@link DependentRepoPush} but would otherwise lose after cloning.
     */
    private final Map<String, String> dependentRepoUrlsByPath = new LinkedHashMap<>();

    /**
     * Dependent repositories whose leftover branch was wholly contained in the
     * base and was continued from the base's content by {@link #restartFromBase},
     * each mapped to the full hash of the harness-made continuation commit.
     * Like {@link #dependentReposBaseSynced}, {@code HEAD} must still contain it
     * at publication and the agent may not commit on top of it; unlike a clean
     * sync it is never published on its own.
     */
    private final Map<String, String> dependentRestarts = new LinkedHashMap<>();

    /**
     * Dependent repositories whose branch carries commits the base does not,
     * from an earlier round whose pull request is no longer open; kept, and
     * named to the agent through {@link #mergeConflictSummary()}.
     */
    private final List<DependentLeftoverWork> dependentLeftovers = new ArrayList<>();

    /**
     * Resolves a dependent-repo branch's pull-request state, used to tell the
     * agent what became of an earlier round whose commits the branch still
     * carries. It never decides whether work is kept: that is decided from the
     * branch's content alone (see {@link #prepareDependentRepoBranch}).
     * Lazily defaulted to a {@link PullRequestDetector} query through the
     * controller GitHub proxy by {@link #branchStateResolver()}; a test may
     * inject a stand-in via {@link #setBranchStateResolver}.
     */
    private DependentBranchStateResolver branchStateResolver;

    /**
     * Reports the pull-request state of a dependent repo's target branch, so the
     * setup can decide whether to reuse the branch or start it fresh from the
     * base branch. Production resolves it from GitHub; a test supplies the state
     * directly without a network call.
     */
    @FunctionalInterface
    interface DependentBranchStateResolver {
        /**
         * Returns the pull-request state of {@code branch} in the repository at
         * {@code dependentRepoUrl}.
         *
         * @param dependentRepoUrl the dependent repository's clone URL
         * @param branch           the branch whose pull-request state is wanted
         * @return the branch's pull-request state, never {@code null}
         */
        PullRequestDetector.BranchPullRequestState resolve(String dependentRepoUrl, String branch);
    }

    /**
     * Creates a new {@code GitRepositorySetup} for the given job.
     *
     * @param job the owning job; used for git command execution and configuration
     */
    GitRepositorySetup(GitManagedJob job) {
        this.job = job;
    }

    // ==================== Public Entry Points ====================

    /**
     * Resolves the working directory, cloning the repository if required.
     *
     * <p>When {@link GitManagedJob#getRepoUrl()} is set but
     * {@link GitManagedJob#getWorkingDirectory()} is either null or absent
     * on disk, the repository is cloned into the resolved workspace path.</p>
     *
     * @return the resolved working directory path
     * @throws IOException          if a git command fails
     * @throws InterruptedException if a command is interrupted
     */
    String resolveAndClone() throws IOException, InterruptedException {
        String workingDirectory = job.getWorkingDirectory();
        String repoUrl = job.getRepoUrl();

        if (workingDirectory != null && !workingDirectory.isEmpty()) {
            File workDir = new File(workingDirectory);
            if (!new File(workDir, ".git").exists() && !workDir.exists()) {
                log("Working directory does not exist, cloning " + repoUrl + " into " + workingDirectory);
                cloneRepository(workingDirectory);
            }
            return workingDirectory;
        }

        String resolvedPath = resolveWorkspacePath();
        log("Resolved workspace path: " + resolvedPath);

        File resolvedDir = new File(resolvedPath);
        if (new File(resolvedDir, ".git").exists()) {
            log("Repository already exists at " + resolvedPath);
            return resolvedPath;
        }

        cloneRepository(resolvedPath);
        return resolvedPath;
    }

    /**
     * Prepares the working directory for agent use.
     *
     * <p>Steps performed (in order):
     * <ol>
     *   <li>Stash any uncommitted changes that would block a branch switch.</li>
     *   <li>Fetch the latest refs from {@code origin}.</li>
     *   <li>Check out the target branch (creating it if configured to do so).</li>
     *   <li>Pull the latest remote state (fast-forward; falls back to hard-reset).</li>
     *   <li>Merge in the base branch, recording conflicts when they occur.</li>
     * </ol>
     *
     * @throws IOException          if a git command fails
     * @throws InterruptedException if a command is interrupted
     */
    void prepare() throws IOException, InterruptedException {
        // 0. Pin the push target so a bare push cannot reach master's upstream.
        configurePushDefaults(job.gitOperations(job.getWorkingDirectory()));

        // 1. Stash any uncommitted changes so they do not block branch switches.
        List<String> allDirtyFiles = getAllDirtyFiles();
        if (!allDirtyFiles.isEmpty()) {
            List<String> nonExcluded = filterExcluded(allDirtyFiles);

            List<String> labelFiles = nonExcluded.isEmpty() ? allDirtyFiles : nonExcluded;
            String fileList = labelFiles.size() <= 5
                    ? String.join(", ", labelFiles)
                    : String.join(", ", labelFiles.subList(0, 5))
                            + " (+" + (labelFiles.size() - 5) + " more)";

            if (!nonExcluded.isEmpty()) {
                warn("Uncommitted changes found: " + fileList + " -- stashing");
            } else {
                log("Only excluded files are dirty (" + fileList + ") -- stashing to allow branch switch");
            }

            String stashMessage = "flowtree: interrupted job residue before "
                    + job.getTaskId() + " [" + fileList + "]";
            if (job.executeGit("stash", "push", "--include-untracked", "-m", stashMessage) == 0) {
                log("Working directory cleaned (changes stashed)");
            } else {
                warn("Failed to stash uncommitted changes (" + fileList
                        + ") -- wiping working tree to allow new job to proceed");
                wipeWorkingTree();
            }
        }

        // 2. Fetch latest from origin, retrying a transient failure before
        //    reporting it as an infrastructure failure rather than crashing.
        log("Fetching latest from origin...");
        if (GitOperations.retryTransient(SYNC_ATTEMPTS, SYNC_BACKOFF_MILLIS,
                () -> job.executeGit("fetch", "origin")) != 0) {
            throw new TransientGitException(
                    "Failed to fetch from origin after " + SYNC_ATTEMPTS + " attempts");
        }

        // 3. Checkout target branch.
        if (!job.ensureOnTargetBranch()) {
            throw new RuntimeException("Failed to switch to target branch: " + job.getTargetBranch());
        }

        // 4. Sync with remote if remote branch exists.
        String targetBranch = job.getTargetBranch();
        boolean remoteBranchExists = job.executeGit(
                "show-ref", "--verify", "--quiet",
                "refs/remotes/origin/" + targetBranch) == 0;
        if (remoteBranchExists) {
            log("Syncing with origin/" + targetBranch + "...");
            // Both the fast-forward pull and the hard-reset fallback race with
            // a target branch that advances during the job, so retry each with
            // bounded backoff before failing the sync.
            int pullResult = GitOperations.retryTransient(SYNC_ATTEMPTS, SYNC_BACKOFF_MILLIS,
                    () -> job.executeGit("pull", "--ff-only", "origin", targetBranch));
            if (pullResult != 0) {
                log("Fast-forward pull failed; resetting to origin/" + targetBranch);
                int resetResult = GitOperations.retryTransient(SYNC_ATTEMPTS, SYNC_BACKOFF_MILLIS,
                        () -> job.executeGit("reset", "--hard", "origin/" + targetBranch));
                if (resetResult != 0) {
                    throw new TransientGitException(
                            "Failed to sync with origin/" + targetBranch
                                    + " -- both pull and reset failed");
                }
            }
            String headHash = job.executeGitWithOutput("rev-parse", "--short", "HEAD").trim();
            log("Working directory is up to date with origin/" + targetBranch + " at " + headHash);
        } else {
            log("No remote branch origin/" + targetBranch + " -- skipping pull");
        }

        // 5. Synchronize with the base branch.
        synchronize();
    }

    /**
     * Returns whether the most recent {@link #prepare()} call encountered
     * merge conflicts when synchronizing with the base branch.
     *
     * @return true if a merge conflict was detected
     */
    boolean hasMergeConflicts() {
        return mergeConflictsDetected;
    }

    /**
     * Returns the list of files that had merge conflicts during the last
     * {@link #prepare()} call.
     *
     * @return the list of conflicted file paths, or an empty list if none
     */
    List<String> getConflictFiles() {
        return conflictFiles;
    }

    /**
     * Returns the base-branch commit that the most recent {@link #prepare()}
     * merged into the target branch and left in progress for the agent to
     * resolve, or {@code null} when no merge was left in progress.
     *
     * <p>This is the harness's own record of the merge it started, taken
     * before the agent ran. Staging compares merge content against it rather
     * than against {@code .git/MERGE_HEAD}, which the agent can rewrite: content
     * identical to this commit came from the base branch, not from the agent.
     * See {@link FileStager#trustedMergeParent}.</p>
     *
     * @return the merge parent's full SHA, or {@code null}
     */
    String getMergeParent() {
        return mergeParent;
    }

    /**
     * Returns the dependent repositories whose base-branch synchronization
     * conflicted and was left in progress for the agent to resolve, each with
     * its conflicted files and the base-branch commit merged in.
     *
     * @return the dependent-repo conflicts, empty when none conflicted
     */
    List<DependentMergeConflict> getDependentMergeConflicts() {
        return new ArrayList<>(dependentMergeConflicts);
    }

    /**
     * Summarizes every base-branch merge conflict this setup left in progress —
     * the primary repository's conflict state and files, and each conflicted
     * dependent repository — as a single setup-independent value for the agent's
     * prompt; see {@link InstructionPromptBuilder#setMergeConflicts(MergeConflictSummary)}.
     *
     * @return the recorded conflicts, with no primary conflict and no dependents when none occurred
     */
    MergeConflictSummary mergeConflictSummary() {
        return new MergeConflictSummary(hasMergeConflicts(), getConflictFiles(),
                getDependentMergeConflicts(), dependentLeftovers);
    }

    /**
     * Returns the base-branch commit the setup merged into {@code depPath}'s
     * target branch and left in progress, or {@code null} when that dependent
     * repo's synchronization did not conflict. {@link GitCommitHandler} uses it
     * so the dependent repo's merge is trusted exactly as the primary's is; see
     * {@link FileStager#trustedMergeParent}.
     *
     * @param depPath a dependent repo's working directory
     * @return the recorded merge parent for {@code depPath}, or {@code null}
     */
    String getDependentMergeParent(String depPath) {
        for (DependentMergeConflict conflict : dependentMergeConflicts) {
            if (conflict.repoPath().equals(depPath)) {
                return conflict.mergeParent();
            }
        }
        return null;
    }

    /**
     * Returns the full hash of {@code depPath}'s target-branch {@code HEAD} at
     * the moment this setup started the conflicting base-branch merge it left in
     * progress — the first parent that merge must still have when it is
     * committed — or {@code null} when that repo's synchronization did not
     * conflict. A merge cannot change {@code HEAD} while it is in progress, so a
     * different {@code HEAD} means the agent aborted the setup's merge, committed
     * on the branch, and started a new merge of the same base commit.
     *
     * @param depPath a dependent repo's working directory
     * @return the recorded pre-merge target head for {@code depPath}, or {@code null}
     */
    String getDependentMergeTarget(String depPath) {
        return dependentMergeTargets.get(depPath);
    }

    /**
     * Returns {@code true} when this setup brought a base-synchronization commit
     * into {@code depPath} — either a conflicting merge it left in progress for
     * the agent or a clean merge it completed — and that commit is neither part
     * of an in-progress merge nor contained in {@code HEAD} any longer: the agent
     * aborted the recorded merge (or reset the clean one away) instead of keeping
     * it, so the branch is still behind its base. A preserved clean sync, or a
     * recorded merge that was committed, contains the commit and is not
     * abandoned — though a recorded merge the agent committed itself is refused
     * separately; see {@link #isDependentMergeCommittedByAgent}.
     *
     * @param depPath a dependent repo's working directory
     * @return {@code true} when the base synchronization was abandoned
     * @throws IOException if a git command fails
     * @throws InterruptedException if a command is interrupted
     */
    boolean isDependentSyncAbandoned(String depPath) throws IOException, InterruptedException {
        String base = syncedBaseCommit(depPath);
        if (base == null || GitOperations.isMergeInProgress(depPath)) return false;
        return !headContains(depPath, base);
    }

    /**
     * Returns {@code true} when the setup left a conflicting base-branch merge in
     * progress in {@code depPath}, that merge is no longer in progress, and
     * {@code HEAD} contains the recorded merge parent: the agent ran
     * {@code git commit} itself instead of leaving the resolved merge for the
     * harness. Such a commit never passed the staging guardrails or the
     * {@code accepted_merge_resolutions} checks of {@link RepositoryCommitter}, so
     * {@link GitCommitHandler} refuses to publish it.
     *
     * @param depPath a dependent repo's working directory
     * @return {@code true} when the recorded merge was committed outside the harness
     * @throws IOException if a git command fails
     * @throws InterruptedException if a command is interrupted
     */
    boolean isDependentMergeCommittedByAgent(String depPath) throws IOException, InterruptedException {
        String mergeParent = getDependentMergeParent(depPath);
        if (mergeParent == null || GitOperations.isMergeInProgress(depPath)) return false;
        return headContains(depPath, mergeParent);
    }

    /**
     * Returns the commit this setup's base-branch synchronization requires
     * {@code depPath}'s {@code HEAD} to contain: the recorded
     * {@link DependentMergeConflict}'s merge parent for a conflicting merge left
     * in progress for the agent, or the merge commit itself for a clean merge the
     * setup completed. Returns {@code null} when the setup synchronized nothing
     * into this repo — a branch fast-forwarded to the base, created new, or left
     * already up to date.
     *
     * @param depPath a dependent repo's working directory
     * @return the commit the synchronization brought into {@code depPath}, or {@code null}
     */
    String syncedBaseCommit(String depPath) {
        String mergeParent = getDependentMergeParent(depPath);
        if (mergeParent != null) return mergeParent;
        String synced = dependentReposBaseSynced.get(depPath);
        return synced != null ? synced : dependentRestarts.get(depPath);
    }

    /**
     * Returns {@code true} when this setup created a clean base-synchronization
     * merge in the primary repository (the no-conflict path of
     * {@link #synchronize()}) and {@code HEAD} is still exactly that merge
     * commit, with no merge in progress. Such a merge is a commit the harness
     * made and {@code origin/<target>} does not yet carry; exact equality keeps
     * a commit the agent made on top of it, which never passed the staging
     * guardrails, from being published with it. The primary counterpart of
     * {@link #wasDependentBaseSynced(String)}.
     *
     * @return {@code true} when {@code HEAD} is the clean sync merge this setup created
     * @throws IOException if a git command fails
     * @throws InterruptedException if a command is interrupted
     */
    boolean wasBaseSynced() throws IOException, InterruptedException {
        if (baseSyncCommit == null || GitOperations.isMergeInProgress(job.getWorkingDirectory())) return false;
        return baseSyncCommit.equals(job.executeGitWithOutput("rev-parse", "HEAD").trim());
    }

    /**
     * Returns {@code true} when this setup created a clean base-synchronization
     * merge in {@code depPath} (the no-conflict path of
     * {@link #synchronizeDependent}) and {@code HEAD} is still exactly that merge
     * commit. Such a merge is a commit {@code origin/<target>} does not yet carry,
     * so it is published even when the agent changed nothing else.
     *
     * <p>Exact equality is what keeps this from publishing anything the harness
     * did not produce: a commit the agent made on top of the sync never passed
     * the staging guardrails. A branch that was instead fast-forwarded or continued
     * from the base ({@link #restartFromBase}), created new, or left already up to date has no
     * sync merge and returns {@code false}, as does a conflicting merge the setup
     * left in progress — the harness commits and publishes that one itself.</p>
     *
     * @param depPath a dependent repo's working directory
     * @return {@code true} when {@code HEAD} is the clean sync merge this setup created
     * @throws IOException if a git command fails
     * @throws InterruptedException if a command is interrupted
     */
    boolean wasDependentBaseSynced(String depPath) throws IOException, InterruptedException {
        String syncCommit = dependentReposBaseSynced.get(depPath);
        if (syncCommit == null || GitOperations.isMergeInProgress(depPath)) return false;
        String head = job.gitOperations(depPath).executeWithOutput("rev-parse", "HEAD").trim();
        return syncCommit.equals(head);
    }

    /**
     * Returns {@code true} when this setup created a clean base-synchronization
     * merge in {@code depPath} (the no-conflict path of
     * {@link #synchronizeDependent}), no merge is in progress, and {@code HEAD}
     * contains that merge commit but is not equal to it: the agent ran
     * {@code git commit} itself on top of the clean sync. Such a commit never
     * passed the staging guardrails, so {@link GitCommitHandler} refuses to
     * publish it — exactly as it refuses a conflicting merge the agent committed
     * itself; see {@link #isDependentMergeCommittedByAgent}.
     *
     * <p>This is the complement of {@link #wasDependentBaseSynced} above the sync
     * commit: a preserved clean sync has {@code HEAD} exactly at the merge commit
     * and returns {@code false} here, and one the agent reset away no longer
     * contains it ({@link #isDependentSyncAbandoned}) and also returns
     * {@code false} here. A conflicting merge is recorded in
     * {@code dependentMergeConflicts} rather than here, so it too returns
     * {@code false} and is handled by {@link #isDependentMergeCommittedByAgent}.</p>
     *
     * @param depPath a dependent repo's working directory
     * @return {@code true} when the agent committed on top of the clean sync merge
     * @throws IOException if a git command fails
     * @throws InterruptedException if a command is interrupted
     */
    boolean isDependentCleanSyncCommittedByAgent(String depPath)
            throws IOException, InterruptedException {
        String syncCommit = getDependentMergeParent(depPath) != null ? null : syncedBaseCommit(depPath);
        if (syncCommit == null || GitOperations.isMergeInProgress(depPath)) return false;
        if (!headContains(depPath, syncCommit)) return false;
        String head = job.gitOperations(depPath).executeWithOutput("rev-parse", "HEAD").trim();
        return !syncCommit.equals(head);
    }

    /**
     * Returns whether {@code HEAD} of the repository at {@code repoPath} contains
     * {@code commit} (it is an ancestor of, or the same commit as, {@code HEAD}).
     * Any non-zero exit of {@code git merge-base --is-ancestor}, including an
     * unknown revision, is reported as {@code false}.
     *
     * @param repoPath the repository's working directory
     * @param commit   the commit to look for
     * @return {@code true} when {@code HEAD} contains {@code commit}
     * @throws IOException if a git command fails
     * @throws InterruptedException if a command is interrupted
     */
    private boolean headContains(String repoPath, String commit) throws IOException, InterruptedException {
        return job.gitOperations(repoPath).execute("merge-base", "--is-ancestor", commit, "HEAD") == 0;
    }

    // ==================== Private Helpers ====================

    /**
     * Applies the repository-local git configuration that keeps an agent's
     * push from reaching master's upstream. See this class's
     * {@linkplain GitRepositorySetup header} for why both settings are needed.
     *
     * <p>Written as local config in the given repository so it holds on every
     * node regardless of the agent image's global git configuration.</p>
     *
     * <p>Both writes must succeed: this protection is not best effort. If either
     * {@code git config} command exits non-zero — for example because
     * {@code .git/config} is not writable — preparation fails here rather than
     * continuing to a checkout where a later bare push could still reach
     * master's upstream.</p>
     *
     * @param gitOps the {@link GitOperations} bound to the repository to configure
     * @throws IOException          if a git command fails or exits non-zero
     * @throws InterruptedException if a command is interrupted
     */
    private void configurePushDefaults(GitOperations gitOps) throws IOException, InterruptedException {
        gitOps.executeForResult("config", "push.default", "current").requireSuccess();
        gitOps.executeForResult("config", "branch.autoSetupMerge", "false").requireSuccess();
    }

    /**
     * Merges the remote base branch into the current working branch.
     *
     * <p>When conflicts occur, they are recorded and the merge is left in
     * progress so the coding agent can resolve the markers in place.
     * {@link GitCommitHandler} detects the in-progress merge and produces
     * a proper two-parent merge commit.</p>
     */
    private void synchronize() throws IOException, InterruptedException {
        String baseBranch = job.getBaseBranch();
        String targetBranch = job.getTargetBranch();

        if (baseBranch == null || baseBranch.isEmpty() || baseBranch.equals(targetBranch)) {
            return;
        }

        String remoteBase = "origin/" + baseBranch;
        boolean remoteBaseExists = job.executeGit(
                "show-ref", "--verify", "--quiet", "refs/remotes/" + remoteBase) == 0;
        if (!remoteBaseExists) {
            log("Remote base branch " + remoteBase + " does not exist -- skipping sync");
            return;
        }

        String mergeBase = job.executeGitWithOutput("merge-base", "HEAD", remoteBase).trim();
        String baseHead = job.executeGitWithOutput("rev-parse", remoteBase).trim();

        if (mergeBase.equals(baseHead)) {
            log("Already up to date with " + remoteBase);
            return;
        }

        log("Synchronizing with " + remoteBase + " (merge-base: "
                + mergeBase.substring(0, Math.min(7, mergeBase.length()))
                + ", base HEAD: "
                + baseHead.substring(0, Math.min(7, baseHead.length())) + ")...");

        int mergeResult = job.executeGit(
                "merge", remoteBase, "--no-edit", "-m",
                "Merge " + remoteBase + " into " + targetBranch);

        if (mergeResult == 0) {
            baseSyncCommit = job.executeGitWithOutput("rev-parse", "HEAD").trim();
            log("Successfully merged " + remoteBase + " (now at "
                    + baseSyncCommit.substring(0, Math.min(7, baseSyncCommit.length())) + ")");
        } else {
            log("Merge conflict detected while synchronizing with " + remoteBase);
            mergeConflictsDetected = true;
            mergeParent = baseHead;

            for (StatusEntry entry
                    : GitOperations.requireStatusEntries(job.getWorkingDirectory())) {
                if (entry.isUnmerged()) {
                    conflictFiles.add(entry.path());
                }
            }

            log("Conflicted files (" + conflictFiles.size() + "): "
                    + (conflictFiles.size() <= 10
                            ? String.join(", ", conflictFiles)
                            : String.join(", ", conflictFiles.subList(0, 10))
                                    + " (+" + (conflictFiles.size() - 10) + " more)"));
            log("Merge left in conflicted state -- agent will resolve conflict markers in place");
        }
    }

    /**
     * Clones {@link GitManagedJob#getRepoUrl()} into {@code targetPath}.
     */
    private void cloneRepository(String targetPath) throws IOException, InterruptedException {
        job.gitOperations(null).cloneRepository(job.getRepoUrl(), targetPath);
    }

    /**
     * Resolves the workspace parent directory and appends the repo name.
     */
    private String resolveWorkspacePath() {
        String repoName = WorkspaceResolver.extractRepoName(job.getRepoUrl());
        String defaultWorkspacePath = job.getDefaultWorkspacePath();

        if (defaultWorkspacePath != null && !defaultWorkspacePath.isEmpty()) {
            return defaultWorkspacePath + "/" + repoName;
        }

        File defaultDir = new File("/workspace/project");
        if (defaultDir.exists() && defaultDir.isDirectory()) {
            return "/workspace/project/" + repoName;
        }

        return "/tmp/flowtree-workspaces/" + repoName;
    }

    /**
     * Returns every file reported as dirty by
     * {@link GitOperations#requireChangedFiles(String)}, with no exclusion
     * filtering applied. Only git's standard output is parsed, so a warning on
     * standard error cannot corrupt the first entry of the {@code -z} listing.
     *
     * <p>The throwing variant is used deliberately: {@link #prepare()} reads an
     * empty result as "nothing to stash" and proceeds to a fetch and hard-reset
     * that would discard any uncommitted work. A failed {@code git status} query
     * must therefore abort preparation rather than masquerade as a clean tree.</p>
     *
     * @throws IOException if the {@code git status} query could not be run
     */
    private List<String> getAllDirtyFiles() throws IOException {
        return GitOperations.requireChangedFiles(job.getWorkingDirectory());
    }

    /**
     * Filters out files that match the job's excluded patterns.
     *
     * @param files list of file paths to filter
     * @return files that do NOT match any excluded pattern
     */
    private List<String> filterExcluded(List<String> files) {
        Set<String> allExcluded = job.getAllExcludedPatterns();
        List<String> result = new ArrayList<>();
        for (String file : files) {
            if (!FileStager.matchesAnyPattern(file, allExcluded)) {
                result.add(file);
            }
        }
        return result;
    }

    /**
     * Discards all uncommitted changes in the primary working directory.
     *
     * <p>Used as a fallback when {@code git stash push} fails (for example,
     * because a file is in a {@code needs merge} state from a previously
     * aborted job).  Stashing is only a precaution to preserve residue for
     * later inspection; allowing the new job to proceed takes priority.</p>
     *
     * <p>Aborts any in-progress merge, then resets the index and working
     * tree to {@code HEAD} and removes untracked files and directories.</p>
     */
    private void wipeWorkingTree() throws IOException, InterruptedException {
        wipeWorkingTree(job.gitOperations(job.getWorkingDirectory()));
    }

    /**
     * Discards all uncommitted changes in the repository {@code gitOps} is
     * bound to — the primary working directory or a dependent repo.
     *
     * <p>See {@link #wipeWorkingTree()} for the rationale.</p>
     *
     * @param gitOps the {@link GitOperations} instance bound to the repository
     */
    private void wipeWorkingTree(GitOperations gitOps) throws IOException, InterruptedException {
        if (gitOps.isMergeInProgress()) {
            gitOps.execute("merge", "--abort");
        }
        int resetExitCode = gitOps.execute("reset", "--hard", "HEAD");
        if (resetExitCode != 0) {
            throw new IOException("Failed to reset working tree after stash failure"
                    + " (exit " + resetExitCode + ")");
        }
        int cleanExitCode = gitOps.execute("clean", "-fd");
        if (cleanExitCode != 0) {
            throw new IOException("Failed to clean working tree after stash failure"
                    + " (exit " + cleanExitCode + ")");
        }
        log("Working tree wiped (stash fallback)");
    }

    /**
     * Returns the resolved filesystem paths for dependent repos cloned during
     * {@link #prepareDependentRepos()}.
     *
     * @return list of dependent repo paths
     */
    List<String> getDependentRepoPaths() {
        return new ArrayList<>(dependentRepoUrlsByPath.keySet());
    }

    /**
     * Returns the clone URL of the dependent repo cloned to {@code path}, or
     * {@code null} when no dependent repo was cloned there.
     *
     * @param path a path previously returned by {@link #getDependentRepoPaths()}
     * @return the dependent repo's clone URL, or {@code null}
     */
    String getDependentRepoUrl(String path) {
        return dependentRepoUrlsByPath.get(path);
    }

    /**
     * Clones dependent repositories as siblings of the primary repo and records
     * each path with its clone URL in {@link #dependentRepoUrlsByPath} for later
     * branch preparation and commit handling.
     *
     * @throws IOException if a git command fails
     * @throws InterruptedException if a command is interrupted
     */
    void prepareDependentRepos() throws IOException, InterruptedException {
        List<String> deps = job.getDependentRepos();
        if (deps == null || deps.isEmpty()) {
            return;
        }

        String workDir = job.getWorkingDirectory();
        String defaultWsPath = job.getDefaultWorkspacePath();
        String parentDir = (workDir != null && !workDir.isEmpty())
                ? new File(workDir).getParent() : defaultWsPath;
        if (parentDir == null) {
            warn("Cannot resolve parent directory for dependent repos");
            return;
        }

        for (String depRepoUrl : deps) {
            String repoName = WorkspaceResolver.extractRepoName(depRepoUrl);
            String depPath = parentDir + "/" + repoName;
            File depDir = new File(depPath);
            if (new File(depDir, ".git").exists()) {
                log("Dependent repo already cloned: " + depPath);
            } else {
                log("Cloning dependent repo: " + depRepoUrl + " into " + depPath);
                job.gitOperations(parentDir).cloneRepository(depRepoUrl, depPath);
            }
            dependentRepoUrlsByPath.put(depPath, depRepoUrl);
        }
    }

    /**
     * Overrides the resolver that reports a dependent-repo branch's pull-request
     * state. Package-private; intended for tests that must decide reuse-or-fresh
     * without reaching GitHub. Production uses {@link #branchStateResolver()},
     * which queries the controller's GitHub proxy via {@link PullRequestDetector}.
     *
     * @param resolver the resolver to use, or {@code null} to restore the default
     */
    void setBranchStateResolver(DependentBranchStateResolver resolver) {
        this.branchStateResolver = resolver;
    }

    /**
     * Returns the resolver that reports a dependent-repo branch's pull-request
     * state, building the default (a {@link PullRequestDetector} query through
     * the controller GitHub proxy, keyed by the job's workstream URL) on first
     * use. A test may replace it via {@link #setBranchStateResolver}.
     *
     * @return the branch-state resolver, never {@code null}
     */
    private DependentBranchStateResolver branchStateResolver() {
        if (branchStateResolver == null) {
            PullRequestDetector detector = new PullRequestDetector();
            String workstreamUrl = job.getWorkstreamUrl();
            branchStateResolver = (repoUrl, branch) ->
                    detector.detectBranchState(repoUrl, branch, workstreamUrl);
        }
        return branchStateResolver;
    }

    /**
     * Prepares branch state for all dependent repos. Each repo is stashed,
     * fetched, and put on the target branch; then it is either brought up to
     * date with the base branch or, when its same-named branch is stale, started
     * fresh from the base. See {@link #prepareDependentRepoBranch(String)}.
     *
     * @throws IOException if a git command fails
     * @throws InterruptedException if a command is interrupted
     */
    void prepareDependentReposBranches() throws IOException, InterruptedException {
        for (String depPath : dependentRepoUrlsByPath.keySet()) {
            prepareDependentRepoBranch(depPath);
        }
    }

    /**
     * Prepares the target branch in a single dependent repo so an agent's push
     * always lands on a branch that is up to date with the base branch and is
     * not a stale, already-merged head.
     *
     * <p>Steps: configure push safety, stash residual changes, fetch, and put
     * the working tree on the target branch (creating it from the base branch
     * when it does not exist yet — which is already fresh, so nothing more is
     * done). For an existing branch the working tree is advanced to the latest
     * remote head, then the branch's content — never its pull request's state —
     * decides what happens:</p>
     * <ul>
     *   <li>A branch contained in {@code origin/<base>} by ancestry is
     *       fast-forwarded to the base.</li>
     *   <li>A branch whose every change is in the base by content
     *       ({@link LeftoverBranch#isContainedInBase()}, as after a squash merge)
     *       is continued from the base by {@link #restartFromBase}: the branch
     *       gets exactly the base's content, its old tip stays in its history,
     *       and the job's push remains a fast-forward. A reset that moved only
     *       the local branch left the old remote head in place, and the push
     *       reconciliation merged it back in at push — the incident this
     *       replaced.</li>
     *   <li>Any other branch holds work the base does not have. It is kept, the
     *       base is merged in via {@link #synchronizeDependent} — so a
     *       difference becomes a conflict handed to the agent at the start of
     *       the job — and, when the branch's pull request is not open, its
     *       commits are named to the agent ({@link #recordLeftover}).</li>
     * </ul>
     * <p>No step discards a commit without first recording it
     * ({@link #preserveTip}), and none rewrites the remote branch: every
     * resulting head is a descendant of {@code origin/<target>}.</p>
     *
     * @param depPath the dependent repo's working directory
     * @throws IOException if a git command fails
     * @throws InterruptedException if a command is interrupted
     */
    private void prepareDependentRepoBranch(String depPath) throws IOException, InterruptedException {
        log("Preparing dependent repo branch: " + depPath);
        String targetBranch = job.getTargetBranch();
        String baseBranch = job.getBaseBranch();
        GitOperations gitOps = job.gitOperations(depPath);
        configurePushDefaults(gitOps);

        stashDependentChanges(gitOps, depPath);

        if (gitOps.hasOriginRemote()
                && GitOperations.retryTransient(SYNC_ATTEMPTS, SYNC_BACKOFF_MILLIS,
                () -> gitOps.execute("fetch", "origin")) != 0) {
            throw new TransientGitException("Failed to fetch from origin in dependent repo "
                    + depPath + " after " + SYNC_ATTEMPTS + " attempts -- the freshness and"
                    + " base-synchronization decisions require up-to-date origin refs");
        }

        String currentBranch = gitOps.executeWithOutput(
            "rev-parse", "--abbrev-ref", "HEAD").trim();
        boolean remoteExists = gitOps.execute("show-ref", "--verify", "--quiet",
            "refs/remotes/origin/" + targetBranch) == 0;

        if (!targetBranch.equals(currentBranch)) {
            boolean localExists = gitOps.execute("show-ref", "--verify", "--quiet",
                "refs/heads/" + targetBranch) == 0;
            if (localExists || remoteExists) {
                int checkoutExit = gitOps.execute("checkout", targetBranch);
                if (checkoutExit != 0) {
                    throw new IOException("git checkout " + targetBranch
                        + " failed (exit " + checkoutExit + ") in " + depPath);
                }
            } else {
                String startPoint = dependentStartPoint(gitOps, baseBranch);
                log("Creating branch " + targetBranch + " from " + startPoint + " in " + depPath);
                int createExit = gitOps.execute("checkout", "-b", targetBranch, "--no-track", startPoint);
                if (createExit != 0) {
                    throw new IOException("git checkout -b " + targetBranch
                        + " failed (exit " + createExit + ") in " + depPath);
                }
                return;
            }
        }

        if (remoteExists) {
            pullOrResetDependent(gitOps, targetBranch, depPath);
        }

        if (!hasRemoteBase(gitOps, baseBranch, targetBranch)) {
            return;
        }

        String remoteBase = "origin/" + baseBranch;
        if (gitOps.execute("merge-base", "--is-ancestor", "HEAD", remoteBase) == 0) {
            log("Dependent repo branch " + targetBranch + " in " + depPath + " is contained in "
                    + remoteBase + "; fast-forwarding it to the base");
            if (gitOps.execute("merge", "--ff-only", remoteBase) != 0) {
                throw new IOException("Failed to fast-forward dependent repo " + depPath
                        + " branch " + targetBranch + " to " + remoteBase);
            }
            return;
        }

        LeftoverBranch leftover = new LeftoverBranch(gitOps, depPath, remoteBase);
        if (leftover.continuesBase()) {
            log("Dependent repo branch " + targetBranch + " in " + depPath + " already contains "
                    + remoteBase + " and has its content; nothing to synchronize");
            return;
        }
        if (leftover.isContainedInBase()) {
            restartFromBase(gitOps, depPath, targetBranch, remoteBase);
            return;
        }

        recordLeftover(leftover, depPath, targetBranch);
        synchronizeDependent(gitOps, depPath, targetBranch, baseBranch);
    }

    /**
     * Continues a dependent branch whose every change is already in the base
     * from the base's content, without discarding or force-pushing anything: a
     * commit with the base's tree is created whose first parent is the branch's
     * current tip and whose second parent is the base, and the branch is
     * fast-forwarded to it. The old tip therefore stays in the branch's history
     * (and is also kept under {@link #preserveTip}'s ref), the branch is not
     * behind its base, and the job's push is a fast-forward of
     * {@code origin/<target>} — the remote head that a local-only reset left in
     * place is what used to bring the leftover back in at push.
     *
     * <p>The commit is the harness's own, recorded so that an agent which
     * resets it away is refused at publication ({@link #isDependentSyncAbandoned})
     * and one which commits on top of it is refused too
     * ({@link #isDependentCleanSyncCommittedByAgent}). It is not published on
     * its own: a job that changes nothing in the repository leaves the remote
     * as it was. The next job finds the branch already continuing from the base
     * ({@link LeftoverBranch#continuesBase}) and keeps it as it is, so no second
     * restart commit is stacked on the first.</p>
     *
     * @param gitOps       git operations bound to the dependent repo
     * @param depPath      the dependent repo's working directory
     * @param targetBranch the branch being restarted
     * @param remoteBase   the remote base, {@code origin/<base>}
     * @throws IOException if a git command fails
     * @throws InterruptedException if a command is interrupted
     */
    private void restartFromBase(GitOperations gitOps, String depPath, String targetBranch,
                                 String remoteBase) throws IOException, InterruptedException {
        String oldTip = gitOps.executeWithOutput("rev-parse", "HEAD").trim();
        String baseHead = gitOps.executeWithOutput("rev-parse", remoteBase).trim();
        preserveTip(gitOps, targetBranch, oldTip);
        String message = "Continue " + targetBranch + " from " + remoteBase + "\n\n"
                + "Every change on " + targetBranch + " at " + oldTip + " is already in "
                + remoteBase + " at " + baseHead + ", so the branch continues from the base's"
                + " content. The earlier tip is this commit's first parent.\n";
        String restart = gitOps.executeForResult("commit-tree", remoteBase + "^{tree}",
                "-p", oldTip, "-p", baseHead, "-m", message).requireSuccess().output().trim();
        if (gitOps.execute("merge", "--ff-only", restart) != 0) {
            throw new IOException("Failed to continue dependent repo " + depPath + " branch "
                    + targetBranch + " from " + remoteBase);
        }
        dependentRestarts.put(depPath, restart);
        log("Dependent repo branch " + targetBranch + " in " + depPath + " at " + oldTip
                + " is wholly contained in " + remoteBase + "; continued from the base at " + restart);
    }

    /**
     * Records, for the agent's instructions, the commits a dependent branch
     * carries that the base does not, when the branch's pull request is not
     * open — the case of a reused workstream whose earlier round finished.
     * Those commits are kept and published with the job's work, so the agent
     * is told about them before it starts rather than meeting them at push.
     *
     * @param leftover     the branch's comparison with its base
     * @param depPath      the dependent repo's working directory
     * @param targetBranch the branch
     * @throws IOException if a git command fails
     * @throws InterruptedException if a command is interrupted
     */
    private void recordLeftover(LeftoverBranch leftover, String depPath, String targetBranch)
            throws IOException, InterruptedException {
        PullRequestDetector.BranchPullRequestState state =
                branchStateResolver().resolve(getDependentRepoUrl(depPath), targetBranch);
        if (state == PullRequestDetector.BranchPullRequestState.OPEN) {
            return;
        }
        List<String> commits = leftover.commitsNotInBase();
        dependentLeftovers.add(new DependentLeftoverWork(depPath, state.name(), commits));
        log("Dependent repo branch " + targetBranch + " in " + depPath + " carries " + commits.size()
                + " commit(s) not in the base (pull request " + state + "); kept, and named to the agent");
    }

    /**
     * Keeps {@code tip} reachable under
     * {@code refs/flowtree/replaced/<taskId>/<branch>} before the harness moves
     * a branch away from it, so a commit that is about to stop being the
     * branch's head can always be found again in this checkout. The move is
     * refused when the ref cannot be written: nothing is discarded unrecorded.
     *
     * @param gitOps git operations bound to the repository
     * @param branch the branch about to move
     * @param tip    the commit it points at now
     * @throws IOException when the ref cannot be written
     * @throws InterruptedException if a command is interrupted
     */
    private void preserveTip(GitOperations gitOps, String branch, String tip)
            throws IOException, InterruptedException {
        String ref = "refs/flowtree/replaced/" + job.getTaskId() + "/" + branch;
        gitOps.executeForResult("update-ref", ref, tip).requireSuccess();
        log("Recorded the previous tip of " + branch + " (" + tip + ") as " + ref);
    }

    /**
     * Returns the revision a dependent repo's missing target branch is created
     * from: {@code origin/<baseBranch>} when the dependent repo carries it,
     * otherwise the dependent repo's own default branch ({@code origin/HEAD}).
     *
     * <p>A dependent repo need not share the primary repo's base-branch name —
     * a framework checkout on {@code master} beside a consumer on {@code main}
     * — and requiring {@code origin/<baseBranch>} there would fail the job
     * before it started. When neither ref resolves, {@code origin/<baseBranch>}
     * is returned so the branch creation fails naming the expected ref.</p>
     *
     * @param gitOps     git operations bound to the dependent repo
     * @param baseBranch the job's base branch, possibly {@code null}
     * @return the start point to create the target branch from
     * @throws IOException          if a git process cannot be started
     * @throws InterruptedException if a command is interrupted
     */
    private static String dependentStartPoint(GitOperations gitOps, String baseBranch)
            throws IOException, InterruptedException {
        String remoteBase = "origin/" + baseBranch;
        boolean hasBase = baseBranch != null && !baseBranch.isEmpty()
                && gitOps.execute("show-ref", "--verify", "--quiet",
                        "refs/remotes/" + remoteBase) == 0;
        if (hasBase) {
            return remoteBase;
        }
        if (gitOps.execute("rev-parse", "--verify", "--quiet", "refs/remotes/origin/HEAD") == 0) {
            return "origin/HEAD";
        }
        return remoteBase;
    }

    /**
     * Stashes any uncommitted changes in a dependent repo so a branch switch is
     * not blocked, wiping the working tree as a fallback when the stash itself
     * fails — mirroring the primary repo's residue handling in {@link #prepare()}.
     *
     * @param gitOps  git operations bound to the dependent repo
     * @param depPath the dependent repo's working directory
     * @throws IOException if a git command fails
     * @throws InterruptedException if a command is interrupted
     */
    private void stashDependentChanges(GitOperations gitOps, String depPath)
            throws IOException, InterruptedException {
        String statusOutput = gitOps.executeWithOutput("status", "--porcelain");
        if (statusOutput.trim().isEmpty()) {
            return;
        }
        String stashMsg = "flowtree: dependent repo cleanup before " + job.getTaskId();
        log("Stashing uncommitted changes in dependent repo: " + depPath);
        int stashExit = gitOps.execute("stash", "push", "--include-untracked", "-m", stashMsg);
        if (stashExit != 0) {
            warn("Failed to stash dependent repo " + depPath
                    + " (exit " + stashExit + ") -- wiping working tree to allow new job to proceed");
            wipeWorkingTree(gitOps);
        }
    }

    /**
     * Advances the current branch of a dependent repo to the latest
     * {@code origin/<targetBranch>}, fast-forwarding when possible and otherwise
     * hard-resetting to the remote head. A local head carrying commits the remote
     * does not — an earlier job's work that was committed but never published —
     * is first kept under {@link #preserveTip}'s ref, so the reset discards
     * nothing unrecorded.
     *
     * @param gitOps       git operations bound to the dependent repo
     * @param targetBranch the branch to advance
     * @param depPath      the dependent repo's working directory
     * @throws IOException if the remote head cannot be reached
     * @throws InterruptedException if a command is interrupted
     */
    private void pullOrResetDependent(GitOperations gitOps, String targetBranch, String depPath)
            throws IOException, InterruptedException {
        int pullExit = gitOps.execute("pull", "--ff-only", "origin", targetBranch);
        if (pullExit != 0) {
            log("Fast-forward pull failed; resetting to origin/" + targetBranch + " in " + depPath);
            if (gitOps.execute("merge-base", "--is-ancestor", "HEAD", "origin/" + targetBranch) != 0) {
                preserveTip(gitOps, targetBranch, gitOps.executeWithOutput("rev-parse", "HEAD").trim());
            }
            int resetExit = gitOps.execute("reset", "--hard", "origin/" + targetBranch);
            if (resetExit != 0) {
                throw new IOException("Failed to sync with origin/" + targetBranch + " in " + depPath);
            }
        }
    }

    /**
     * Returns whether a usable remote base branch exists to synchronize a
     * dependent repo against — a non-empty base branch, distinct from the target
     * branch, with an {@code origin/<base>} ref present.
     *
     * @param gitOps       git operations bound to the dependent repo
     * @param baseBranch   the configured base branch, possibly {@code null}
     * @param targetBranch the target branch
     * @return {@code true} when {@code origin/<base>} can be merged in
     * @throws IOException if a git command fails
     * @throws InterruptedException if a command is interrupted
     */
    private boolean hasRemoteBase(GitOperations gitOps, String baseBranch, String targetBranch)
            throws IOException, InterruptedException {
        if (baseBranch == null || baseBranch.isEmpty() || baseBranch.equals(targetBranch)) {
            return false;
        }
        return gitOps.execute("show-ref", "--verify", "--quiet",
                "refs/remotes/origin/" + baseBranch) == 0;
    }

    /**
     * Merges {@code origin/<baseBranch>} into a dependent repo's current branch,
     * bringing it up to date with the base. A conflict is left in progress —
     * exactly as the primary repo's {@link #synchronize()} leaves one — and
     * recorded as a {@link DependentMergeConflict} so the agent is told which
     * dependent repo and files conflict and resolves the markers in place, and
     * {@link GitCommitHandler#handleDependentRepos} produces the merge commit.
     * The job is failed only if the agent leaves the merge unresolved at commit
     * time, which is what keeps a dependent branch from being pushed while still
     * behind its base.
     *
     * <p>A merge that fails without starting (no {@code MERGE_HEAD}, as with
     * unrelated histories) is not a conflict the agent can resolve: the setup
     * fails rather than letting the agent work on a branch still behind its base
     * under a prompt that claims a merge is in progress.</p>
     *
     * @param gitOps       git operations bound to the dependent repo
     * @param depPath      the dependent repo's working directory
     * @param targetBranch the branch being synchronized
     * @param baseBranch   the base branch to merge in
     * @throws IOException if a git command fails
     * @throws InterruptedException if a command is interrupted
     */
    private void synchronizeDependent(GitOperations gitOps, String depPath,
            String targetBranch, String baseBranch) throws IOException, InterruptedException {
        String remoteBase = "origin/" + baseBranch;
        String mergeBase = gitOps.executeWithOutput("merge-base", "HEAD", remoteBase).trim();
        String baseHead = gitOps.executeWithOutput("rev-parse", remoteBase).trim();
        if (mergeBase.equals(baseHead)) {
            log("Dependent repo " + depPath + " branch " + targetBranch
                    + " already up to date with " + remoteBase);
            return;
        }

        log("Synchronizing dependent repo " + depPath + " branch " + targetBranch
                + " with " + remoteBase + "...");
        String targetHead = gitOps.executeWithOutput("rev-parse", "HEAD").trim();
        int mergeResult = gitOps.execute("merge", remoteBase, "--no-edit", "-m",
                "Merge " + remoteBase + " into " + targetBranch);
        if (mergeResult == 0) {
            String headHash = gitOps.executeWithOutput("rev-parse", "HEAD").trim();
            dependentReposBaseSynced.put(depPath, headHash);
            log("Synchronized dependent repo " + depPath + " (now at " + headHash + ")");
            return;
        }

        if (!gitOps.isMergeInProgress()) {
            throw new IOException("git merge " + remoteBase + " failed (exit " + mergeResult
                    + ") in " + depPath + " without starting a merge; " + targetBranch
                    + " cannot be synchronized with its base");
        }

        List<String> conflicted = new ArrayList<>();
        for (StatusEntry entry : GitOperations.requireStatusEntries(depPath)) {
            if (entry.isUnmerged()) {
                conflicted.add(entry.path());
            }
        }
        dependentMergeConflicts.add(new DependentMergeConflict(depPath, conflicted, baseHead));
        dependentMergeTargets.put(depPath, targetHead);
        log("Merge conflict synchronizing dependent repo " + depPath + " branch " + targetBranch
                + " with " + remoteBase + " (" + conflicted.size() + " file(s): "
                + (conflicted.size() <= 10
                        ? String.join(", ", conflicted)
                        : String.join(", ", conflicted.subList(0, 10))
                                + " (+" + (conflicted.size() - 10) + " more)")
                + ") -- left in progress for the agent to resolve");
    }

    @Override
    public String formatMessage(String msg) {
        String id = job.getTaskId();
        if (id != null && !id.isEmpty()) {
            return "GitRepositorySetup [" + id + "]: " + msg;
        }
        return "GitRepositorySetup: " + msg;
    }
}
