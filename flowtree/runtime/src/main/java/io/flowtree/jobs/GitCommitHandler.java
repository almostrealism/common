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

import io.flowtree.git.FtignoreMatcher;
import io.flowtree.git.GitOperations;
import org.almostrealism.io.ConsoleFeatures;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Handles the file-staging, committing, pushing and pull-request-detection
 * phases of a {@link GitManagedJob} run.
 *
 * <p>This class encapsulates the logic that was previously spread across
 * {@code GitManagedJob.handleGitOperations()}, {@code findChangedFiles()},
 * {@code stageFiles()}, {@code commit()}, {@code pushToOrigin()}, and
 * {@code detectPullRequestUrl()}, making each concern independently testable
 * and easier to read.</p>
 *
 * <h2>Lifecycle</h2>
 * <ol>
 *   <li>Construct with a {@link GitManagedJob} reference.</li>
 *   <li>Call {@link #handle(boolean)} after tampering detection and validation
 *       have completed successfully.</li>
 *   <li>Inspect results via the getters ({@link #getStagedFiles()},
 *       {@link #getCommitHash()}, {@link #getPullRequestUrl()}, etc.).</li>
 * </ol>
 *
 * <h2>Merge-in-progress path</h2>
 * <p>When {@link GitRepositorySetup} left a repository with a
 * {@code MERGE_HEAD} present (a base-branch conflict left for the agent to
 * resolve), the staging and commit of that repository run through a
 * {@link RepositoryCommitter}, which verifies all conflicts are resolved,
 * stages the agent's changes through the guardrails, restores any rejected
 * path, and produces a merge commit rather than an ordinary commit. The same
 * committer serves the primary working tree ({@link #handle(boolean)}) and any
 * dependent repository ({@link #handleDependentRepos(GitRepositorySetup)}), so
 * a dependent repository's base-branch conflict is resolved exactly as the
 * primary's is.</p>
 *
 * @author Michael Murray
 * @see GitManagedJob
 * @see FileStager
 * @see PullRequestDetector
 */
class GitCommitHandler implements ConsoleFeatures {

    /** The job that owns this handler. */
    private final GitManagedJob job;

    /** Files that passed all staging guardrails and were added to the index. */
    private final List<String> stagedFiles = new ArrayList<>();

    /** Files that were rejected by a guardrail, with a reason appended to each entry. */
    private final List<String> skippedFiles = new ArrayList<>();

    /** Full SHA-1 hash of the commit created by this handler, or {@code null}. */
    private String commitHash;

    /** URL of an open pull request detected after push, or {@code null}. */
    private String pullRequestUrl;

    /** Set to {@code true} when all git operations complete without error. */
    private boolean successful;

    /** Dependent repository paths this handler committed to; see {@link #hasAnyCommit()}. */
    private final List<String> dependentRepoCommits = new ArrayList<>();

    /**
     * Dependent repository paths holding a commit of the agent's own work (its
     * changes, or its resolution of a conflicting base merge); see
     * {@link #hasCommittedIn(String)}. A clean base-sync merge the setup made is
     * in {@link #dependentRepoCommits} only.
     */
    private final List<String> dependentRepoWork = new ArrayList<>();

    /**
     * One entry per dependent repository this handler actually pushed to; see
     * {@link #getDependentRepoPushes()}. Empty on dry runs, push-disabled jobs,
     * and repos where nothing was committed, because a companion pull request
     * must only be opened for work that reached the remote.
     */
    private final List<DependentRepoPush> dependentRepoPushes = new ArrayList<>();

    /**
     * Dependent repositories that had changes but did not publish them, each
     * with the reason; see {@link #getDependentRepoFailures()}.
     */
    private final List<String> dependentRepoFailures = new ArrayList<>();

    /**
     * Repository-relative paths under {@link FlowtreeArtifacts#DIRECTORY} that
     * this handler is permitted to stage. Defaults to the empty production
     * whitelist {@link FlowtreeArtifacts#COMMIT_WHITELIST}; a test may inject a
     * non-empty set via {@link #setFlowtreeCommitWhitelist(Set)} to prove the
     * gate is real and not a no-op.
     */
    private Set<String> flowtreeCommitWhitelist = FlowtreeArtifacts.COMMIT_WHITELIST;

    /**
     * Creates a new handler for the given job.
     *
     * @param job the job that this handler operates on behalf of
     */
    GitCommitHandler(GitManagedJob job) {
        this.job = job;
    }

    /**
     * Overrides the set of {@link FlowtreeArtifacts#DIRECTORY} paths this handler
     * will allow to be committed. Package-private; intended for tests that verify
     * the whitelist genuinely gates. Production always uses the empty
     * {@link FlowtreeArtifacts#COMMIT_WHITELIST}.
     *
     * @param whitelist the permitted paths; {@code null} restores the empty default
     */
    void setFlowtreeCommitWhitelist(Set<String> whitelist) {
        this.flowtreeCommitWhitelist = whitelist == null
                ? FlowtreeArtifacts.COMMIT_WHITELIST : whitelist;
    }

    /**
     * Executes all git operations: branch validation, file staging, commit,
     * optional push, and pull-request detection.
     *
     * <p>The full sequence is:
     * <ol>
     *   <li>Verify (or switch to) the target branch via
     *       {@link GitManagedJob#ensureOnTargetBranch()}, throwing if it fails.</li>
     *   <li>Stage and commit the primary working tree through a
     *       {@link RepositoryCommitter}, which resolves an in-progress
     *       base-branch merge the agent was asked to resolve (as a merge commit)
     *       and otherwise commits the changed files the ordinary way.</li>
     *   <li>Push to {@code origin} if enabled and not in dry-run mode, when a
     *       commit was made.</li>
     *   <li>Detect an open pull request for the target branch.</li>
     * </ol>
     *
     * @param mergeConflictsDetected {@code true} when the base-branch sync
     *        detected conflicts that the agent was asked to resolve
     * @throws IOException if a git command fails to execute
     * @throws InterruptedException if a git command is interrupted
     * @throws RuntimeException if the branch switch, commit, or push fails
     */
    void handle(boolean mergeConflictsDetected) throws IOException, InterruptedException {
        commitAndPush(null);
    }

    /**
     * Executes all git operations as {@link #handle(boolean)} does and, when
     * nothing was committed, publishes the harness's own clean merge of the
     * base branch if the job asks for it ({@link GitManagedJob#publishesBaseSync()})
     * and {@code HEAD} is still exactly that merge
     * ({@link GitRepositorySetup#wasBaseSynced()}). That is the cure of a job
     * whose agent found the work already done on the base branch: the merge
     * brings the fix onto the branch, and pushing it starts CI on a head that
     * carries it. The merge is then reported as the job's commit. No commit
     * the agent made is ever published this way.
     *
     * @param repoSetup the repository setup, for the base-synchronization state,
     *                  or {@code null} to publish no merge alone
     * @throws IOException if a git command fails to execute
     * @throws InterruptedException if a git command is interrupted
     * @throws RuntimeException if the branch switch, commit, or push fails
     */
    void handle(GitRepositorySetup repoSetup) throws IOException, InterruptedException {
        commitAndPush(repoSetup);
    }

    /**
     * Executes the git operations; see {@link #handle(GitRepositorySetup)}.
     *
     * @param repoSetup the repository setup, or {@code null}
     * @throws IOException if a git command fails to execute
     * @throws InterruptedException if a git command is interrupted
     */
    private void commitAndPush(GitRepositorySetup repoSetup)
            throws IOException, InterruptedException {
        log("Starting git operations...");
        log("Target branch: " + job.getTargetBranch());

        // Step 1: Ensure we are on the target branch.
        if (!job.ensureOnTargetBranch()) {
            throw new RuntimeException("Failed to switch to target branch '"
                    + job.getTargetBranch() + "'");
        }

        // Step 2: Stage and commit the primary working tree, resolving an
        // in-progress base-branch merge when the agent was asked to.
        RepositoryCommitter committer = new RepositoryCommitter(job, job.getWorkingDirectory(),
                FileStagingConfig.forJob(job), flowtreeCommitWhitelist);
        try {
            committer.stageAndCommit();
        } finally {
            // Record what was staged even when the commit fails, so the failure report is complete.
            stagedFiles.addAll(committer.getStagedFiles());
            skippedFiles.addAll(committer.getSkippedFiles());
        }
        commitHash = committer.getCommitHash();

        if (commitHash == null && publishesBaseSync(repoSetup)) {
            commitHash = job.executeGitWithOutput("rev-parse", "HEAD").trim();
            log("Nothing else to commit; publishing the base-branch merge " + commitHash
                    + " because the work was already done on the base branch");
        }
        if (commitHash == null) {
            log("Nothing committed in the primary repository");
            successful = true;
            return;
        }

        // Step 3: Push if enabled.
        if (job.isPushToOrigin() && !job.isDryRun()) {
            push();
        }

        // Step 4: Detect open pull request.
        pullRequestUrl = detectPullRequestUrl();
        if (pullRequestUrl != null) {
            log("Open PR: " + pullRequestUrl);
        }

        successful = true;
        log("Git operations completed successfully");
    }

    /**
     * Returns whether the harness's clean base-branch merge is to be published
     * alone: the job asks for it, it pushes, and {@code HEAD} is still exactly
     * that merge.
     *
     * @param repoSetup the repository setup, or {@code null}
     * @return {@code true} when the merge is to be pushed as the job's commit
     * @throws IOException if a git command fails
     * @throws InterruptedException if a command is interrupted
     */
    private boolean publishesBaseSync(GitRepositorySetup repoSetup) throws IOException, InterruptedException {
        return repoSetup != null && job.publishesBaseSync() && job.isPushToOrigin() && !job.isDryRun()
                && repoSetup.wasBaseSynced();
    }

    /**
     * Returns the files a commit must evaluate: those {@code git status}
     * reports as changed and, while a merge is in progress, every file the
     * merged commit changed since its merge-base with {@code HEAD}.
     *
     * <p>The second set matters because {@code git status} compares against
     * {@code HEAD}. A file the merge brought in from the base branch, which the
     * agent then put back to the target branch's version, matches {@code HEAD}
     * and is invisible to it, yet committing it would silently revert the base
     * branch's change inside the merge commit.</p>
     *
     * <p>The merged commit is whatever {@code MERGE_HEAD} names, trusted or not:
     * it is the commit the merge commit will record as merged, so its changes
     * are the ones the commit must not silently revert. Whether content equal
     * to it may be committed is a separate question, answered by
     * {@link FileStager#trustedMergeParent}.</p>
     *
     * @param changedFiles the files {@code git status} reports as changed
     * @param mergedCommit the commit {@code MERGE_HEAD} names, or {@code null}
     *                     when no merge is in progress
     * @param gitOps       git operations for the working tree
     * @return the files to evaluate, without duplicates
     * @throws IOException if the merged commit's changes cannot be listed
     * @throws InterruptedException if a git command is interrupted
     */
    static List<String> stagingCandidates(List<String> changedFiles, String mergedCommit,
                                          FileStager.GitOperations gitOps)
            throws IOException, InterruptedException {
        if (mergedCommit == null || mergedCommit.isEmpty()) {
            return changedFiles;
        }
        Set<String> baseChanges = gitOps.executeForPaths(
                "diff", "--name-only", "--no-renames", "-z", "HEAD..." + mergedCommit);
        if (baseChanges == null) {
            throw new IOException("Could not list the files " + mergedCommit
                    + " changed since its merge-base with HEAD");
        }
        Set<String> candidates = new LinkedHashSet<>(changedFiles);
        candidates.addAll(baseChanges);
        return new ArrayList<>(candidates);
    }

    /**
     * Previews what a commit of the working tree would stage and skip, without
     * changing anything; see {@link GitManagedJob#previewStaging()}. Uses the
     * same candidates and configuration as {@link #handle(boolean)}, so the
     * preview the enforcement rules act on cannot disagree with the commit.
     *
     * <p>When the candidates cannot be listed, the commit would fail before
     * staging anything, so the preview reports exactly that: nothing staged,
     * and one skipped entry naming the failure. Evaluating only the
     * {@code git status} paths instead would show a clean preview for a commit
     * that is certain to fail.</p>
     *
     * @param job the job whose working tree is previewed
     * @return the staging result a commit would produce now
     */
    static StagingResult previewStaging(GitManagedJob job) {
        List<String> changedFiles = GitOperations.getChangedFiles(job.getWorkingDirectory());
        FileStagingConfig config = FileStagingConfig.forJob(job);
        FileStager.GitOperations gitOps = job.asGitOperations();
        File workDir = job.getWorkingDirectory() != null
                ? new File(job.getWorkingDirectory())
                : new File(".");
        List<String> candidates;
        try {
            String mergeHead = gitOps.executeOrNull("rev-parse", "--verify", "--quiet", "MERGE_HEAD");
            candidates = stagingCandidates(changedFiles,
                    mergeHead != null ? mergeHead.trim() : null, gitOps);
        } catch (IOException e) {
            job.warn("Staging preview could not list the merged commit's changes: " + e.getMessage());
            // TODO(review): StagingSkipRule surfaces this entry with its "find another way" file-guardrail prompt, which misdescribes an infrastructure failure
            return StagingResult.unavailable("MERGE_HEAD",
                    "staging candidates unavailable: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return StagingResult.unavailable("MERGE_HEAD",
                    "staging candidates unavailable: interrupted");
        }
        return new FileStager().evaluateFiles(candidates, config, workDir, gitOps);
    }

    /**
     * Pushes the current branch to the {@code origin} remote, reconciling
     * against a target branch that advanced while the job was running.
     *
     * <p>Delegates to {@link GitPushReconciler}, which uses an explicit refspec
     * ({@code targetBranch:targetBranch}) so the push always targets the correct
     * remote branch regardless of inherited upstream tracking, and which fetches
     * and merges {@code origin/<targetBranch>} (resolving conflicts via
     * {@link GitManagedJob#onPushConflict(String, java.util.List)}) before
     * retrying when a push is rejected as non-fast-forward.</p>
     *
     * @throws IOException if the git process cannot be started
     * @throws InterruptedException if the calling thread is interrupted
     * @throws RuntimeException if the push cannot be made to converge
     */
    private void push() throws IOException, InterruptedException {
        String repoPath = job.getWorkingDirectory() != null ? job.getWorkingDirectory() : ".";
        GitPushReconciler reconciler = new GitPushReconciler(job, repoPath,
                job::executeGit, job::executeGitWithOutput, flowtreeCommitWhitelist);
        try {
            reconciler.push(job.getTargetBranch());
        } finally {
            skippedFiles.addAll(reconciler.getSkippedFiles());
        }
    }

    /**
     * Detects an open pull request for the target branch using
     * {@link PullRequestDetector}.
     *
     * <p>The remote URL is resolved from {@code git remote get-url origin}.
     * Detection is a best-effort operation: any exception is swallowed and
     * {@code null} is returned.</p>
     *
     * @return the PR {@code html_url}, or {@code null} if none was found or
     *         detection failed
     */
    private String detectPullRequestUrl() {
        try {
            String remoteUrl = job.executeGitWithOutput("remote", "get-url", "origin").trim();
            PullRequestDetector detector = new PullRequestDetector();
            return detector.detect(remoteUrl, job.getTargetBranch(), job.getWorkstreamUrl())
                    .orElse(null);
        } catch (Exception e) {
            log("Could not detect PR URL: " + e.getMessage());
            return null;
        }
    }

    /**
     * Returns the files that passed all staging guardrails and were added to
     * the git index.
     *
     * @return an unmodifiable view of the staged file list
     */
    List<String> getStagedFiles() {
        return new ArrayList<>(stagedFiles);
    }

    /**
     * Returns the files that were rejected by a staging guardrail, with a
     * reason suffix appended to each entry (e.g., {@code "file.jar (binary file)"}).
     *
     * @return an unmodifiable view of the skipped file list
     */
    List<String> getSkippedFiles() {
        return new ArrayList<>(skippedFiles);
    }

    /**
     * Returns the full SHA-1 hash of the commit created by this handler,
     * or {@code null} if no commit was made (e.g., dry run or no changes).
     *
     * @return the commit hash, or null
     */
    String getCommitHash() {
        return commitHash;
    }

    /**
     * Returns whether this handler committed anything at all, in the primary
     * repository or in a dependent one.
     *
     * <p>{@link #getCommitHash()} answers only for the primary repository, so
     * a job whose changes live entirely in a dependent repo commits, pushes,
     * and still reports a {@code null} hash. Anything deciding whether the
     * job published its work has to ask this instead, or it will read a
     * successful dependent-repo job as having published nothing.</p>
     *
     * @return {@code true} when a commit was made in any repository
     */
    boolean hasAnyCommit() {
        return (commitHash != null && !commitHash.isEmpty()) || !dependentRepoCommits.isEmpty();
    }

    /**
     * Returns whether this handler committed the agent's own work in the
     * repository at {@code repoPath}: the job's working directory (the primary
     * repository, the JVM's working directory when the job names none) or one
     * of its dependent repositories. A clean base-sync merge the setup created
     * in a dependent repository the agent did not change is not the agent's
     * work, so it does not count here even though {@link #hasAnyCommit()}
     * reports it.
     *
     * @param repoPath a repository working directory
     * @return {@code true} when a commit of the agent's work was made there
     */
    boolean hasCommittedIn(String repoPath) {
        if (dependentRepoWork.contains(repoPath)) return true;
        String primary = job.getWorkingDirectory() != null
                ? job.getWorkingDirectory() : System.getProperty("user.dir");
        return primary.equals(repoPath) && commitHash != null && !commitHash.isEmpty();
    }

    /**
     * Returns the dependent repositories that had changes but did not publish
     * them, each with the reason.
     *
     * <p>{@link #hasAnyCommit()} says only that something was committed
     * somewhere. A job whose primary repository commits cleanly while a
     * dependent repository's commit fails, or has every file skipped, has
     * published some of its work and abandoned the rest — and the abandoned
     * part leaves no other trace, since the primary commit satisfies every
     * other check.</p>
     *
     * @return the unpublished dependent repositories; empty when all published
     */
    List<String> getDependentRepoFailures() {
        return new ArrayList<>(dependentRepoFailures);
    }

    /**
     * Returns the URL of an open pull request detected after push, or
     * {@code null} if no PR was found or PR detection was not attempted.
     *
     * @return the pull request URL, or null
     */
    String getPullRequestUrl() {
        return pullRequestUrl;
    }

    /**
     * Returns {@code true} when all git operations (stage, commit, optional push)
     * completed without throwing an exception.
     *
     * @return true if git operations succeeded
     */
    boolean isSuccessful() {
        return successful;
    }

    /**
     * Handles git operations (stage, commit, push) for all dependent repos.
     * Each dependent repo commits with the message the agent wrote to the
     * {@code commit.txt} at its own root (see
     * {@link GitManagedJob#getCommitMessage(String)}), and harness artifacts
     * such as {@code commit.txt} are excluded from its commit exactly as they
     * are from the primary repo's. No-op when the setup cloned no dependent
     * repos.
     *
     * <p>Two protections mirror the primary path. The index is reset before the
     * allowlist is applied, so an artifact the agent staged directly cannot be
     * committed by slipping past a filter that only governs what this method
     * adds; a reset that cannot complete leaves the index untrusted, so the repo
     * is recorded as a failure and skipped rather than committed. And each
     * dependent message is run through
     * {@link OperatorGrants#applyToMessage} before it reaches {@code git commit},
     * stripping any agent-forged {@code Sensitive-File-Bypass} or
     * {@code Merge-Resolution-Accepted} trailer the agent wrote into the
     * dependent {@code commit.txt}; a dependent commit accepts no merge
     * resolution, so none is appended.
     *
     * <p>A base-branch merge the setup left in progress is committed here, by the
     * harness, through {@link #commitDependentMerge}. When that merge is no longer
     * in progress the job fails instead of publishing: the agent abandoned
     * it ({@link GitRepositorySetup#isDependentSyncAbandoned}), leaving the branch
     * behind its base; or the agent committed a conflicting merge itself
     * ({@link GitRepositorySetup#isDependentMergeCommittedByAgent}); or the agent
     * committed on top of a clean synchronization the setup completed
     * ({@link GitRepositorySetup#isDependentCleanSyncCommittedByAgent}). Each of
     * the last two produces a commit that never passed the staging guardrails,
     * so the harness refuses to push it rather than publishing it or — as the
     * clean-sync case did before this guard — leaving it silently local.</p>
     *
     * <p>Each file is staged through {@link GitOperations#stage(String)}, which
     * passes the path after {@code --} (so a name beginning with {@code -} is
     * read as a filename, not a flag) and stages a removal with {@code git rm}.
     * When git refuses to stage a guardrail-approved file, this repo's commit is
     * abandoned and recorded in {@link #getDependentRepoFailures()} rather than
     * committing around the miss — the primary path fails loud for the same case,
     * and a silently dropped file would otherwise leave no trace.</p>
     *
     * <p>Takes the {@link GitRepositorySetup} rather than a bare list of paths
     * so each repo's clone URL is recoverable: a push records a
     * {@link DependentRepoPush} carrying the URL, branch, and pushed HEAD, which
     * the controller needs to open a companion pull request. A push is recorded
     * only after {@link GitPushReconciler#push} returns — that method throws when
     * a push cannot converge, so a failed push never reaches the recording step
     * and also ends the loop, leaving later dependent repos unpushed and the job
     * failed (today's behaviour, preserved).</p>
     *
     * <p>Every dependent repository is committed, and every refusal above is
     * evaluated, before any of them is pushed. A later repository whose merge is
     * left unresolved or was committed by the agent therefore fails the job
     * without an earlier repository having already been published; the local
     * commits made before the failure are never pushed.</p>
     *
     * @param repoSetup the repository setup holding each dependent repo's path
     *                  and clone URL
     * @throws IOException if a git operation fails
     * @throws InterruptedException if a command is interrupted
     */
    void handleDependentRepos(GitRepositorySetup repoSetup) throws IOException, InterruptedException {
        List<String> publishable = new ArrayList<>();
        for (String depPath : repoSetup.getDependentRepoPaths()) {
            GitOperations gitOps = job.gitOperations(depPath);
            boolean publish;
            if (GitOperations.isMergeInProgress(depPath)) {
                publish = commitDependentMerge(depPath, repoSetup.getDependentMergeParent(depPath),
                        repoSetup.getDependentMergeTarget(depPath));
            } else {
                if (repoSetup.isDependentSyncAbandoned(depPath)) {
                    throw new RuntimeException("The base-branch synchronization of dependent repo "
                            + depPath + " was abandoned (HEAD no longer contains "
                            + repoSetup.syncedBaseCommit(depPath)
                            + "); refusing to push a branch that is still behind its base");
                }
                if (repoSetup.isDependentMergeCommittedByAgent(depPath)) {
                    throw new RuntimeException("The base-branch merge left in progress in dependent repo "
                            + depPath + " was committed by the agent rather than by the harness;"
                            + " refusing to push a merge commit that bypassed the staging guardrails");
                }
                if (repoSetup.isDependentCleanSyncCommittedByAgent(depPath)) {
                    throw new RuntimeException("The clean base-branch synchronization of dependent repo "
                            + depPath + " carries a commit the agent made on top of it (HEAD is beyond "
                            + repoSetup.syncedBaseCommit(depPath) + "); refusing to push a commit that"
                            + " bypassed the staging guardrails");
                }
                publish = commitDependentChanges(repoSetup, depPath, gitOps);
            }
            if (publish) {
                publishable.add(depPath);
            }
        }
        for (String depPath : publishable) {
            publishDependent(repoSetup, depPath, job.gitOperations(depPath));
        }
    }

    /**
     * Resolves and commits an in-progress base-branch merge in a dependent
     * repository, exactly as the primary repository's is resolved: through a
     * {@link RepositoryCommitter} carrying this repository's recorded merge
     * parent, so the same staging guardrails and clean-merge restoration apply
     * (an {@code accepted_merge_resolutions} grant names primary-repository paths
     * only and is not honoured here). The committer fails the job when
     * the agent left the merge unresolved or produced a resolution the harness
     * cannot settle. The resolved merge is always to be published, so it reaches
     * {@code origin} even when the agent changed nothing else in the repository.
     *
     * <p>A guardrail-rejected agent edit that the committer settled back to a
     * clean side of the merge is not in the commit, so it is recorded in
     * {@link #getDependentRepoFailures()} exactly as
     * {@link #commitDependentChanges} records a skipped file — otherwise the
     * dropped edit would leave no trace. Harness artifacts are not reported; see
     * {@link RepositoryCommitter#getSkippedWork()}.</p>
     *
     * <p>Before committing, the in-progress merge is verified to be the one the
     * setup started: the active {@code MERGE_HEAD} must still resolve to the
     * recorded merge parent. An in-progress merge for which the setup recorded no
     * base-branch conflict, or whose {@code MERGE_HEAD} has been replaced, is not
     * that synchronization — the agent started it — so this fails the job rather
     * than committing and pushing a merge the harness did not initiate and cannot
     * vouch for. Checking {@code MERGE_HEAD} itself, rather than the committed
     * HEAD's ancestry, is what keeps a dependent branch from being pushed behind
     * its base: an agent-started merge whose other parent happens to contain the
     * recorded base commit would leave it in {@code HEAD}, so a post-commit
     * ancestry check alone would let it through. {@code HEAD} must likewise
     * still be the target commit the setup merged into: an agent that aborted the
     * recorded merge, committed on the branch and restarted a merge of the same
     * base commit leaves {@code MERGE_HEAD} matching, but its own commit would
     * become the merge's first parent and be pushed without passing the
     * staging guardrails.</p>
     *
     * @param depPath     the dependent repository's working directory
     * @param mergeParent the base commit the setup recorded for this repository's
     *                    conflicting synchronization, or {@code null} when none was
     *                    recorded
     * @param mergeTarget the target-branch {@code HEAD} the setup recorded when it
     *                    started that merge, or {@code null} when none was recorded
     * @return {@code true}: a committed merge is always to be published
     * @throws RuntimeException if no base-branch conflict was recorded for
     *                          {@code depPath}, or the in-progress merge is not
     *                          the recorded base-branch synchronization
     * @throws IOException if a git operation fails
     * @throws InterruptedException if a command is interrupted
     */
    private boolean commitDependentMerge(String depPath, String mergeParent, String mergeTarget)
            throws IOException, InterruptedException {
        log("Resolving in-progress base-branch merge in dependent repo: " + depPath);
        if (mergeParent == null) {
            throw new RuntimeException("A merge is in progress in dependent repo " + depPath
                    + " but the setup recorded no base-branch synchronization conflict for it;"
                    + " refusing to commit and push a merge the harness did not initiate");
        }
        FileStagingConfig stagingConfig = FileStagingConfig.forJob(job, mergeParent);
        if (FileStager.trustedMergeParent(stagingConfig, job.asGitOperations(depPath)) == null) {
            throw new RuntimeException("The merge in progress in dependent repo " + depPath
                    + " is not the base-branch synchronization the harness started (MERGE_HEAD does not"
                    + " resolve to the recorded merge parent " + mergeParent + "); the agent aborted the"
                    + " recorded merge and started a different one, refusing to commit and push a merge"
                    + " the harness did not initiate");
        }
        String head = job.gitOperations(depPath).executeWithOutput("rev-parse", "HEAD").trim();
        if (!head.equals(mergeTarget)) {
            throw new RuntimeException("The merge in progress in dependent repo " + depPath
                    + " is not the base-branch synchronization the harness started (HEAD is " + head
                    + ", not the target commit " + mergeTarget + " the harness merged into); the agent"
                    + " committed on the branch and restarted the merge, refusing to push a commit that"
                    + " bypassed the staging guardrails");
        }
        RepositoryCommitter committer = new RepositoryCommitter(job, depPath,
                stagingConfig, flowtreeCommitWhitelist);
        committer.stageAndCommit();
        if (committer.getCommitHash() != null) {
            dependentRepoCommits.add(depPath);
            dependentRepoWork.add(depPath);
            List<String> skippedWork = committer.getSkippedWork();
            if (!skippedWork.isEmpty()) {
                dependentRepoFailures.add(depPath + " (merge committed, but these files were skipped: "
                        + String.join(", ", skippedWork) + ")");
            }
        }
        return true;
    }

    /**
     * Commits the ordinary (non-merge) changes an agent made in a dependent
     * repository, staging each changed file through the size and artifact
     * guardrails and recording a failure rather than committing around a file
     * git refuses to stage or a commit silently drops. When the agent changed
     * nothing, a base-branch merge the setup already committed is still
     * published; see {@link #recordSyncedDependent}. Nothing is pushed
     * here: the caller publishes once every dependent repository is committed.
     *
     * @param repoSetup the repository setup, for the base-synchronization state
     * @param depPath   the dependent repository's working directory
     * @param gitOps    git operations bound to {@code depPath}
     * @return {@code true} when the repository holds a commit to publish
     * @throws IOException if a git operation fails
     * @throws InterruptedException if a command is interrupted
     */
    private boolean commitDependentChanges(GitRepositorySetup repoSetup, String depPath,
                                        GitOperations gitOps) throws IOException, InterruptedException {
        // Unstage whatever the agent staged directly, as the primary path
        // does, so the allowlist below gates the index and not only the adds.
        int resetExitCode = gitOps.execute("reset", "HEAD");
        if (resetExitCode != 0) {
            log("Reset failed in dependent repo: " + depPath + " (exit code " + resetExitCode
                    + "); skipping to avoid committing a staged index");
            dependentRepoFailures.add(depPath + " (reset exited " + resetExitCode + ")");
            return false;
        }

        List<String> changedFiles;
        try {
            changedFiles = GitOperations.requireChangedFiles(depPath);
        } catch (IOException e) {
            warn("Could not list changes in dependent repo " + depPath + ": " + e.getMessage());
            dependentRepoFailures.add(depPath + " (status query failed)");
            return false;
        }
        if (changedFiles.isEmpty()) {
            log("No changes in dependent repo: " + depPath);
            return recordSyncedDependent(repoSetup, depPath, gitOps);
        }

        // commit.txt and other harness artifacts never belong in a commit.
        List<String> committable = new ArrayList<>();
        for (String file : changedFiles) {
            if (!GitOperations.isExcludedPath(file)) committable.add(file);
        }
        if (committable.isEmpty()) {
            log("No committable changes in dependent repo (only harness artifacts): " + depPath);
            return recordSyncedDependent(repoSetup, depPath, gitOps);
        }
        log("Committing " + committable.size() + " changes in dependent repo: " + depPath);

        List<String> stagedInDep = new ArrayList<>();
        List<String> skippedInDep = new ArrayList<>();
        List<String> stageFailuresInDep = new ArrayList<>();
        for (String file : committable) {
            File f = new File(depPath, file);
            if (f.exists() && f.length() > job.getMaxFileSizeBytes()) {
                log("Skipping (size) in dependent repo: " + file);
                skippedInDep.add(file);
                continue;
            }
            GitOperations.Result staged = gitOps.stage(file);
            if (staged.succeeded()) {
                stagedInDep.add(file);
            } else {
                warn("Failed to stage in dependent repo " + depPath + ": " + staged.describe());
                stageFailuresInDep.add(file);
            }
        }
        if (!stageFailuresInDep.isEmpty()) {
            dependentRepoFailures.add(depPath + " (could not stage: "
                    + String.join(", ", stageFailuresInDep) + ")");
            return false;
        }
        if (stagedInDep.isEmpty()) {
            log("No files staged in dependent repo (all skipped): " + depPath);
            dependentRepoFailures.add(depPath + " (every changed file was skipped: "
                    + String.join(", ", skippedInDep) + ")");
            return false;
        }

        // Normalize controller-grant trailers as the primary path does.
        String depMessage = job.operatorGrants().applyToMessage(
                job.getCommitMessage(depPath), job.getTaskId(), Collections.emptyList());
        int commitExitCode = gitOps.execute("commit", "-m", depMessage);
        if (commitExitCode != 0) {
            log("Commit failed in dependent repo: " + depPath + " (exit code " + commitExitCode + ")");
            dependentRepoFailures.add(depPath + " (commit exited " + commitExitCode + ")");
            return false;
        }

        // Abandon the repo (do not push) when the commit dropped a staged file.
        List<String> droppedInDep = GitOperations.pathsStillChanged(depPath, stagedInDep);
        if (!droppedInDep.isEmpty()) {
            log("Commit dropped staged files in dependent repo: " + depPath);
            dependentRepoFailures.add(depPath + " (committed but did not capture: "
                    + String.join(", ", droppedInDep) + ")");
            return false;
        }
        dependentRepoCommits.add(depPath);
        dependentRepoWork.add(depPath);
        // A commit here publishes what was staged, not what changed: an
        // oversized file was dropped on the way and leaves no other trace.
        if (!skippedInDep.isEmpty()) {
            dependentRepoFailures.add(depPath + " (committed, but these files were skipped: "
                    + String.join(", ", skippedInDep) + ")");
        }
        return true;
    }

    /**
     * Records the clean base-synchronization merge of a dependent branch the
     * agent did not otherwise change, and returns whether that branch is to be
     * published. Publishing only happens when
     * {@code HEAD} is exactly the clean base-synchronization merge the setup
     * created ({@link GitRepositorySetup#wasDependentBaseSynced}), so no commit the
     * agent made itself is pushed; a branch the setup reset
     * fresh from the base, created new, or left already up to date is left alone,
     * so an unchanged reset is never pushed over {@code origin/<target>} (which
     * would resurrect stale work or reopen a finished pull request). When a sync
     * merge was made and the local branch is ahead of its remote — that merge is
     * still unpushed — it is to be pushed so {@code origin/<target>} is not left
     * behind the base. A branch with no unpushed commit, or one with no remote to be
     * behind, publishes nothing.
     *
     * <p>The sync merge is a real commit this handler is responsible for, so it
     * is recorded as a dependent commit once the base-sync gate passes — before
     * any push or dry-run gate — so {@link #hasAnyCommit()} reflects it. Without
     * that, a dependent-only sync reads as having published nothing, and
     * {@link JobWorkOutcome#allChangesDropped()} can report a job whose only
     * other change was a skipped primary artifact as having dropped all its
     * work, even though the dependent branch was pushed.</p>
     *
     * @param repoSetup the repository setup, for the base-synchronization state
     * @param depPath   the dependent repository's working directory
     * @param gitOps    git operations bound to {@code depPath}
     * @return {@code true} when the unpushed sync merge is to be published
     * @throws IOException if a git operation fails
     * @throws InterruptedException if a command is interrupted
     */
    private boolean recordSyncedDependent(GitRepositorySetup repoSetup, String depPath,
                                          GitOperations gitOps) throws IOException, InterruptedException {
        if (!repoSetup.wasDependentBaseSynced(depPath)) {
            return false;
        }
        // Record the setup's base-sync merge before any push/dry-run gate.
        if (!dependentRepoCommits.contains(depPath)) {
            dependentRepoCommits.add(depPath);
        }
        if (!job.isPushToOrigin() || job.isDryRun() || !dependentBranchAhead(gitOps)) {
            return false;
        }
        log("Dependent repo " + depPath + " was synced with its base but not otherwise changed;"
                + " publishing the sync so origin/" + job.getTargetBranch() + " is not left behind");
        return true;
    }

    /**
     * Pushes a dependent repository's target branch to {@code origin} through a
     * {@link GitPushReconciler} and records the push as a {@link DependentRepoPush}
     * so the controller can open or reuse a companion pull request. No-op when
     * the job does not push or is a dry run.
     *
     * @param repoSetup the repository setup, for the clone URL
     * @param depPath   the dependent repository's working directory
     * @param gitOps    git operations bound to {@code depPath}
     * @throws IOException if a git operation fails
     * @throws InterruptedException if a command is interrupted
     */
    private void publishDependent(GitRepositorySetup repoSetup, String depPath,
                                  GitOperations gitOps) throws IOException, InterruptedException {
        if (!job.isPushToOrigin() || job.isDryRun()) {
            return;
        }
        GitPushReconciler reconciler = new GitPushReconciler(job, depPath,
                gitOps::execute, gitOps::executeWithOutput, flowtreeCommitWhitelist);
        try {
            reconciler.push(job.getTargetBranch());
        } finally {
            if (!reconciler.getSkippedWork().isEmpty()) {
                dependentRepoFailures.add(depPath + " (reconciliation merge committed, but these files"
                        + " were skipped: " + String.join(", ", reconciler.getSkippedWork()) + ")");
            }
        }
        log("Pushed dependent repo: " + depPath);
        String pushedHash = gitOps.executeWithOutput("rev-parse", "HEAD").trim();
        dependentRepoPushes.add(new DependentRepoPush(
                repoSetup.getDependentRepoUrl(depPath), job.getTargetBranch(), pushedHash));
    }

    /**
     * Returns whether a dependent repository's current branch is ahead of its
     * {@code origin/<target>} — the remote exists and {@code HEAD} is not an
     * ancestor of it, so there are local commits the remote does not carry.
     *
     * @param gitOps git operations bound to the dependent repository
     * @return {@code true} when the branch has unpushed commits over its remote
     * @throws IOException if a git command fails
     * @throws InterruptedException if a command is interrupted
     */
    private boolean dependentBranchAhead(GitOperations gitOps)
            throws IOException, InterruptedException {
        String target = job.getTargetBranch();
        boolean remoteExists = gitOps.execute("show-ref", "--verify", "--quiet",
                "refs/remotes/origin/" + target) == 0;
        if (!remoteExists) {
            return false;
        }
        return gitOps.execute("merge-base", "--is-ancestor", "HEAD", "origin/" + target) == 1;
    }

    /**
     * Returns the dependent repositories this handler pushed to, one entry per
     * push. A companion pull request is opened (or reused) for each of these.
     *
     * @return the dependent-repo pushes, empty when none were pushed
     */
    List<DependentRepoPush> getDependentRepoPushes() {
        return new ArrayList<>(dependentRepoPushes);
    }

    /**
     * Populates {@code event} with everything this handler knows about the git
     * work it performed: staged and skipped files, the primary commit hash, the
     * push flag, a detected or created pull request URL, and the dependent-repo
     * pushes.
     *
     * <p>This lives on the handler rather than on {@link GitManagedJob} because
     * every value it sets is this handler's own state; moving it here keeps the
     * job's completion path short and keeps the two from drifting apart.</p>
     *
     * @param event        the completion event to fill
     * @param targetBranch the branch the job targeted
     * @param pushToOrigin whether the job was configured to push to origin
     */
    void describe(JobCompletionEvent event, String targetBranch, boolean pushToOrigin) {
        List<String> staged = getStagedFiles();
        boolean pushed = successful && pushToOrigin && !job.isDryRun() && !staged.isEmpty();
        event.withGitInfo(targetBranch, commitHash, staged, getSkippedFiles(), pushed);
        if (pullRequestUrl != null) {
            event.withPullRequestUrl(pullRequestUrl);
        }
        event.withDependentRepoPushes(getDependentRepoPushes());
        event.withOnlyIgnoredChanges(pushed
                && getSkippedFiles().isEmpty()
                && getDependentRepoPushes().isEmpty()
                && FtignoreMatcher.allIgnored(trustedMarkerDirectories(), staged));
    }

    /**
     * Returns the directories marked {@code .ftignore} in the trusted parent
     * tree of the commit this job made, used to decide whether the push changed
     * only ignored paths. Resolving from the commit's parent — not the working
     * tree the commit produced — is what stops a change adding its own marker
     * beside new code and exempting that code from review (see
     * {@link FtignoreMatcher} on trust). The working directory defaults to the
     * current directory when the job set none, so a job run in place is still
     * matched against real markers rather than a null tree. Returns an empty set
     * when there is no commit yet or the parent cannot be read, which leaves
     * nothing exempt — the safe direction.
     *
     * @return the marker directories in the commit's parent tree
     */
    private Set<String> trustedMarkerDirectories() {
        if (commitHash == null) {
            return Collections.emptySet();
        }
        String workDir = job.getWorkingDirectory() != null ? job.getWorkingDirectory() : ".";
        return FtignoreMatcher.markerDirectories(GitOperations.listFilesOnRef(
                workDir, commitHash + "^", FtignoreMatcher.MARKER_FILE_NAME, job::warn));
    }

    /**
     * Formats a log message with the {@code "GitCommitHandler"} prefix and,
     * when available, the task ID from the associated job.
     *
     * @param msg the raw message text
     * @return the formatted log string
     */
    @Override
    public String formatMessage(String msg) {
        String taskId = job.getTaskId();
        if (taskId != null && !taskId.isEmpty()) {
            return "GitCommitHandler [" + taskId + "]: " + msg;
        }
        return "GitCommitHandler: " + msg;
    }

}
