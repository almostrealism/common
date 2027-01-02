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
import io.flowtree.git.MergeSides;
import io.flowtree.git.TransientGitException;
import org.almostrealism.io.ConsoleFeatures;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Stages and commits the working tree of a single repository — the primary
 * working directory or a dependent checkout — resolving an in-progress
 * base-branch merge the harness started when one is present.
 *
 * <p>The same base-branch merge conflict can arise in the primary repository
 * and in any dependent repository, and both are handed to the agent to resolve
 * in place. This class is the one implementation of what the harness then does
 * with that resolution: it verifies every conflict marker is gone, stages the
 * agent's changes through the {@link FileStager} guardrails, restores any
 * rejected path to a version the harness may choose on the agent's behalf (or
 * fails naming the ones it cannot), and records the merge as a two-parent merge
 * commit. The staging guardrails, the {@code accepted_merge_resolutions} grants
 * and the clean-merge restoration therefore apply identically to a dependent
 * repository's resolution and to the primary's — see
 * {@link GitCommitHandler#handle(boolean)} and
 * {@link GitCommitHandler#handleDependentRepos(GitRepositorySetup)}.</p>
 *
 * <p>When no merge is in progress this commits the repository's changes the
 * ordinary way: it unstages anything the agent staged directly so every file
 * passes through the guardrails, stages the changed files, and commits them.
 * A repository with nothing to commit leaves {@link #getCommitHash()} null.</p>
 *
 * @author Michael Murray
 * @see GitCommitHandler
 * @see FileStager
 */
class RepositoryCommitter implements ConsoleFeatures {

    /**
     * Attempts for a commit that fails transiently — most often an
     * {@code index.lock} held by a concurrent git process — before it is
     * reported as an infrastructure failure rather than an agent failure.
     */
    private static final int COMMIT_ATTEMPTS = 3;

    /** Backoff unit between commit retries; the wait grows linearly per attempt. */
    private static final long COMMIT_BACKOFF_MILLIS = 500L;

    /** The job this commits on behalf of; supplies identity, message, and grants. */
    private final GitManagedJob job;

    /** Filesystem path of the repository being committed. */
    private final String repoPath;

    /** Git operations bound to {@link #repoPath}. */
    private final GitOperations git;

    /** The {@link FileStager} view of {@link #git}, for guardrail evaluation. */
    private final FileStager.GitOperations stagerOps;

    /** Staging guardrail configuration, carrying this repository's merge parent. */
    private final FileStagingConfig config;

    /**
     * Repository-relative paths under {@link FlowtreeArtifacts#DIRECTORY} this
     * committer is permitted to stage; see
     * {@link GitCommitHandler#setFlowtreeCommitWhitelist(Set)}.
     */
    private final Set<String> flowtreeCommitWhitelist;

    /** Files that passed all staging guardrails and were added to the index. */
    private final List<String> stagedFiles = new ArrayList<>();

    /** Files that were rejected by a guardrail, with a reason appended to each entry. */
    private final List<String> skippedFiles = new ArrayList<>();

    /** Merge resolutions committed under the owner's {@link OperatorGrants} acceptance. */
    private final List<String> acceptedResolutions = new ArrayList<>();

    /** Full SHA-1 of the commit this committer created, or {@code null} when none was. */
    private String commitHash;

    /** What {@link #stageAndCommit()} found and did, or {@code null} before it ran. */
    private String outcome;

    /**
     * The commit message to use instead of the job's own, or {@code null} to
     * use {@link GitManagedJob#getCommitMessage(String)}.
     */
    private String message;

    /**
     * Creates a committer for one repository. The git operations and their
     * {@link FileStager} view are derived from {@code job} and {@code repoPath}
     * rather than passed in, so they cannot be bound to a different repository
     * than the one being committed.
     *
     * @param job       the owning job, for identity, commit message, and grants
     * @param repoPath  the repository's working directory, or {@code null} for the
     *                  current directory (as {@link GitManagedJob#gitOperations} treats it)
     * @param config    the staging configuration, carrying {@code repoPath}'s merge parent
     * @param flowtreeCommitWhitelist the {@link FlowtreeArtifacts#DIRECTORY} paths that may be committed
     */
    RepositoryCommitter(GitManagedJob job, String repoPath, FileStagingConfig config,
                        Set<String> flowtreeCommitWhitelist) {
        this.job = job;
        this.repoPath = repoPath;
        this.git = job.gitOperations(repoPath);
        this.stagerOps = job.asGitOperations(repoPath);
        this.config = config;
        this.flowtreeCommitWhitelist = flowtreeCommitWhitelist;
    }

    /**
     * Commits with {@code message} rather than the agent's own message — for a
     * merge the harness started on its own account, such as a push
     * reconciliation, which is not the agent's work. Grant trailers are still
     * applied to it.
     *
     * @param message the commit message
     */
    void setMessage(String message) {
        this.message = message;
    }

    /**
     * Stages and commits the repository's working tree.
     *
     * <p>When {@code MERGE_HEAD} is present the agent was asked to resolve a
     * base-branch merge: this verifies the resolution, stages it through the
     * guardrails, restores any rejected path, and commits the merge even when
     * its resolution equals the target branch's own tree — an uncommitted merge
     * would leave the base branch unmerged and the next job would meet the same
     * conflict. When no merge is in progress it commits the changed files the
     * ordinary way, leaving {@link #getCommitHash()} null when there is nothing
     * to commit.</p>
     *
     * @throws IOException if a git command fails to execute
     * @throws InterruptedException if a git command is interrupted
     * @throws RuntimeException if unresolved conflicts remain, a guardrail-approved
     *         file cannot be staged, or a rejected resolution has no version the
     *         harness can settle on the agent's behalf
     */
    void stageAndCommit() throws IOException, InterruptedException {
        String mergeHead = git.executeWithOutput(
                "rev-parse", "--verify", "--quiet", "MERGE_HEAD").trim();
        boolean mergeInProgress = !mergeHead.isEmpty();

        if (mergeInProgress) {
            log("Merge in progress in " + repoPath + " -- will commit as merge commit");

            String unmerged = git.executeWithOutput("ls-files", "--unmerged").trim();
            if (!unmerged.isEmpty()) {
                throw new RuntimeException(
                        "Unresolved merge conflicts remain after agent run in " + repoPath
                                + " -- cannot commit:\n" + unmerged);
            }

            // Stage any additional changes the agent made (through guardrails),
            // but do NOT reset HEAD — that would abort the in-progress merge.
            // Rejected paths are restored in the index instead.
            List<String> candidates = GitCommitHandler.stagingCandidates(
                    findChangedFiles(), mergeHead, stagerOps);
            if (!candidates.isEmpty()) {
                stageFiles(candidates);
                restoreRejected(candidates, mergeHead);
            }

            if (git.executeWithOutput("diff", "--name-only", "--cached").trim().isEmpty()) {
                log("Merge resolved to the target branch's own tree; committing it to record the merge");
            }
        } else {
            // Unstage everything the agent may have staged via `git add` so
            // every file passes through the guardrails below.
            git.execute("reset", "HEAD");

            List<String> changedFiles = findChangedFiles();
            if (changedFiles.isEmpty()) {
                outcome = "git status listed no changed file in " + repoPath;
                log("No changes to commit in " + repoPath);
                return;
            }

            stageFiles(changedFiles);

            if (stagedFiles.isEmpty()) {
                outcome = "none of the " + changedFiles.size() + " changed files in " + repoPath
                        + " passed the staging guardrails (" + String.join("; ", skippedFiles) + ")";
                log("No files passed guardrails in " + repoPath + ", nothing to commit");
                return;
            }
        }

        commit();
        outcome = commitHash != null ? "committed " + commitHash + " in " + repoPath
                : "dry run: the commit in " + repoPath + " was not made";
    }

    /**
     * Describes what {@link #stageAndCommit()} found and did: the commit it
     * made, or why it made none — git listed no change, or no changed file
     * passed the staging guardrails. A job that ends without publishing work
     * reports this, so the reason is in its record rather than only in a log.
     *
     * @return the description, or {@code null} when {@link #stageAndCommit()}
     *         has not completed
     */
    String describeOutcome() {
        return outcome;
    }

    /**
     * Returns the files that passed all staging guardrails and were added to
     * the index.
     *
     * @return an unmodifiable copy of the staged file list
     */
    List<String> getStagedFiles() {
        return new ArrayList<>(stagedFiles);
    }

    /**
     * Returns the files that were rejected by a staging guardrail, with a
     * reason suffix appended to each entry.
     *
     * @return an unmodifiable copy of the skipped file list
     */
    List<String> getSkippedFiles() {
        return new ArrayList<>(skippedFiles);
    }

    /**
     * Returns the skipped entries that name the agent's work rather than a
     * harness artifact: {@link #getSkippedFiles()} without the entries whose path
     * {@link GitOperations#isExcludedPath(String)} names (such as
     * {@code commit.txt}) or that are FlowTree artifacts excluded from commit.
     * Those artifacts are never meant to be committed, so their absence from a
     * commit is not a change the agent lost.
     *
     * @return the skipped entries, each with its reason suffix, that the commit dropped
     */
    List<String> getSkippedWork() {
        List<String> work = new ArrayList<>();
        for (String entry : skippedFiles) {
            int reason = entry.indexOf(" (");
            String path = reason < 0 ? entry : entry.substring(0, reason);
            if (!GitOperations.isExcludedPath(path)
                    && !FlowtreeArtifacts.isExcludedFromCommit(path, flowtreeCommitWhitelist)) {
                work.add(entry);
            }
        }
        return work;
    }

    /**
     * Returns the paths whose agent resolution was committed under the owner's
     * {@code accepted_merge_resolutions} grant, for the commit's
     * {@code Merge-Resolution-Accepted} trailer.
     *
     * @return an unmodifiable copy of the accepted-resolution list
     */
    List<String> getAcceptedResolutions() {
        return new ArrayList<>(acceptedResolutions);
    }

    /**
     * Returns the full SHA-1 hash of the commit this committer created, or
     * {@code null} when no commit was made (a dry run, or nothing to commit).
     *
     * @return the commit hash, or {@code null}
     */
    String getCommitHash() {
        return commitHash;
    }

    /**
     * Returns the files reported as changed by {@code git status}, via
     * {@link GitOperations#requireChangedFiles}. Untracked files are listed
     * individually so each candidate passes through the guardrails on its own.
     *
     * @return the changed file paths relative to {@link #repoPath}
     * @throws IOException if the underlying {@code git status} query fails
     */
    private List<String> findChangedFiles() throws IOException {
        List<String> files = GitOperations.requireChangedFiles(repoPath);
        log("Found " + files.size() + " changed files in " + repoPath);
        return files;
    }

    /**
     * Settles every candidate that was not staged, so nothing reaches the merge
     * commit without either passing the guardrails or being a version that
     * cannot revert the base branch. Mirrors the rationale documented on
     * {@link GitCommitHandler}: an accepted resolution is staged as it is, a
     * clean merge's version is restored, and a resolution equal to the base
     * branch's own version is committed; every other rejected path fails the
     * commit.
     *
     * <p>A FlowTree artifact the base merge carried is the one exception: it
     * sits in the merge index at the base version, and the structural guard
     * never commits such a path, so it is settled back to the target branch's
     * own version ({@code HEAD}) rather than restored to the base version or
     * refused — the merge commit then introduces no change to it.</p>
     *
     * @param candidates   every file that was evaluated for staging
     * @param mergedCommit the commit {@code MERGE_HEAD} names
     * @throws IOException if a git command fails to execute
     * @throws InterruptedException if a git command is interrupted
     * @throws RuntimeException if a rejected path has no version to restore
     */
    private void restoreRejected(List<String> candidates, String mergedCommit)
            throws IOException, InterruptedException {
        Set<String> rejected = new LinkedHashSet<>(candidates);
        stagedFiles.forEach(rejected::remove);
        if (rejected.isEmpty()) {
            return;
        }

        MergeSides sides = MergeSides.of(stagerOps, mergedCommit,
                FileStager.trustedMergeParent(config, stagerOps) != null);
        boolean trusted = sides.isTrusted();
        OperatorGrants grants = job.operatorGrants();
        List<String> refusals = new ArrayList<>();
        for (String file : rejected) {
            if (grants.acceptsMergeResolution(grantedPath(file))) {
                if (config.isCiLocked(file)) {
                    refusals.add(file + ": the owner accepted its resolution, but it is a CI/workflow"
                            + " file under the CI-file lock, which the merge-resolution grant does not"
                            + " lift. Re-submit with the sensitive-file bypass as well, or make the"
                            + " change on a ci/ branch, to commit it.");
                } else if (FlowtreeArtifacts.isExcludedFromCommit(file, flowtreeCommitWhitelist)) {
                    refusals.add(file + ": the owner accepted its resolution, but it is a FlowTree"
                            + " artifact under " + FlowtreeArtifacts.DIRECTORY + "/, which is never"
                            + " committed regardless of phase; the merge-resolution grant does not lift"
                            + " that exclusion.");
                } else {
                    acceptResolution(file, grantedPath(file), refusals);
                }
                continue;
            }
            String source;
            if (FlowtreeArtifacts.isExcludedFromCommit(file, flowtreeCommitWhitelist)) {
                // A base-carried FlowTree artifact is never committed; keep the
                // target's own version so the merge introduces no change to it.
                source = "HEAD";
            } else {
                source = sides.cleanSource(file);
                if (source == null && trusted && git.matchesCommit(file, mergedCommit)) {
                    log("Accepting resolution equal to the base branch's version: " + file);
                    source = mergedCommit;
                }
            }
            if (source == null) {
                refusals.add(describeRefusal(file, sides));
            } else if (git.execute("diff", "--cached", "--quiet", source, "--", file) != 0) {
                if (job.isDryRun()) {
                    log("DRY RUN: Would restore " + file + " to " + source);
                } else if (git.execute("reset", "-q", source, "--", file) != 0) {
                    throw new RuntimeException("Could not restore rejected file "
                            + file + " to " + source + " in the merge index of " + repoPath);
                } else {
                    log("Restored rejected file to " + source + ": " + file);
                }
            }
        }

        if (refusals.isEmpty()) {
            return;
        }
        String merge = "The merge of " + TestMethodProtection.shortSha(mergedCommit)
                + " into " + job.getTargetBranch();
        throw new RuntimeException((trusted
                ? merge + " cannot be committed: the staging guardrails rejected the agent's"
                        + " resolution of paths the harness cannot settle on its behalf. "
                : merge + " in progress is not the one the harness started, so files it changes"
                        + " that the staging guardrails rejected cannot be committed. ")
                + String.join(" ", refusals)
                + (trusted
                        ? " A resolution equal to the base branch's version is accepted automatically;"
                                + " these are not."
                        : " Because this merge is not the one the harness started, no resolution is"
                                + " accepted automatically, not even one equal to the base branch's"
                                + " version; restart the merge from the harness to recover that.")
                + (isPrimaryRepository()
                        ? " Once the owner has reviewed them, re-submitting the job with the"
                                + " operator-only acceptedMergeResolutions option naming these paths"
                                + " commits the agent's resolution of them."
                        : " A plain path in the operator-only acceptedMergeResolutions option names"
                                + " the job's primary repository only, so it cannot accept a resolution"
                                + " in " + repoPath + ". Once the owner has reviewed them, re-submitting"
                                + " the job with acceptedMergeResolutions naming these paths as "
                                + grantedPath("<path>") + " commits the agent's resolution of them."));
    }

    /**
     * Returns whether this committer is committing the job's own working
     * directory rather than one of its dependent repositories.
     *
     * @return {@code true} when {@link #repoPath} is the job's working directory
     */
    private boolean isPrimaryRepository() {
        return Objects.equals(repoPath, job.getWorkingDirectory());
    }

    /**
     * Returns the name under which an owner's {@code accepted_merge_resolutions}
     * grant must list {@code file} for it to be accepted in this repository.
     * In the primary repository that is the repository-relative path itself. In
     * a dependent repository it is the path qualified by the dependent checkout's
     * directory name, {@code <repository>:<path>}, so a grant naming
     * {@code src/Config.java} never also accepts the same relative path in every
     * dependent checkout, and the {@code Merge-Resolution-Accepted} trailer says
     * which repository's resolution the owner reviewed.
     *
     * @param file a path relative to {@link #repoPath}
     * @return the grant entry that accepts the agent's resolution of {@code file} here
     */
    String grantedPath(String file) {
        if (isPrimaryRepository() || repoPath == null) {
            return file;
        }
        return new File(repoPath).getName() + ":" + file;
    }

    /**
     * Stages the agent's resolution of {@code file} under the owner's
     * {@link OperatorGrants} acceptance, bypassing the guardrail that rejected
     * it, and records the path for the commit's {@code Merge-Resolution-Accepted}
     * trailer.
     *
     * @param file     the accepted path, relative to {@link #repoPath}
     * @param granted  the grant entry that accepted it (see {@link #grantedPath})
     * @param refusals receives a refusal when the resolution cannot be staged
     * @throws IOException if git cannot be started
     * @throws InterruptedException if the command is interrupted
     */
    private void acceptResolution(String file, String granted, List<String> refusals)
            throws IOException, InterruptedException {
        String failure = job.isDryRun() ? null : stage(file);
        if (failure != null) {
            refusals.add(file + ": the owner accepted its resolution, but it could not be staged: "
                    + failure + ".");
            return;
        }
        skippedFiles.removeIf(entry -> entry.startsWith(file + " ("));
        stagedFiles.add(file);
        acceptedResolutions.add(granted);
        log("Staged owner-accepted merge resolution: " + granted);
    }

    /**
     * Explains why a rejected path cannot be committed: the guardrail that
     * rejected the agent's resolution, how that resolution relates to each side
     * of the merge, and why neither side's version may stand in for it.
     *
     * @param file  the refused path
     * @param sides what each side of the merge changed, and whether it is trusted
     * @return one sentence-level explanation naming the path
     * @throws IOException if git cannot be started
     * @throws InterruptedException if a command is interrupted
     */
    private String describeRefusal(String file, MergeSides sides)
            throws IOException, InterruptedException {
        String rejection = skippedFiles.stream()
                .filter(entry -> entry.startsWith(file + " ("))
                .findFirst().orElse(file + " (not staged, and no guardrail recorded a reason)");
        String target = job.getTargetBranch();
        String resolution;
        if (git.matchesCommit(file, "HEAD")) {
            resolution = "keeps " + target + "'s version, which reverts the base branch's change to it";
        } else if (git.matchesCommit(file, sides.mergedCommit())) {
            resolution = "equals the base branch's version";
        } else {
            resolution = "matches neither side";
        }
        String why = !sides.isTrusted()
                ? "the base version cannot be trusted while the merge is not the harness's own,"
                        + " and restoring " + target + "'s version would revert the base branch's change"
                : "both " + target + " and the base branch changed it, so restoring either"
                        + " side's version would drop the other's change";
        return rejection + ": the agent's resolution " + resolution + "; " + why + ".";
    }

    /**
     * Evaluates each candidate file through the {@link FileStager} guardrails
     * and issues {@code git add} for each file that passes. Files that pass are
     * recorded in {@link #stagedFiles}; rejected files are recorded in
     * {@link #skippedFiles} with a reason suffix.
     *
     * <p>A file the guardrails approved that then cannot be added to the index
     * fails the whole commit rather than being dropped with a warning: approval
     * means the commit is meant to carry it.</p>
     *
     * @param files the candidate file paths to evaluate and stage
     * @throws IOException if a git command fails to execute
     * @throws InterruptedException if a git command is interrupted
     * @throws RuntimeException if a guardrail-approved file cannot be staged
     */
    private void stageFiles(List<String> files) throws IOException, InterruptedException {
        FileStager stager = new FileStager();
        File workDir = new File(repoPath != null ? repoPath : ".");

        StagingResult result = stager.evaluateFiles(files, config, workDir, stagerOps);

        List<String> stageFailures = new ArrayList<>();
        for (String file : result.getStagedFiles()) {
            // Structural guard: never stage anything under .flowtree/ unless its
            // repo-relative path is on the (empty by default) commit whitelist.
            if (FlowtreeArtifacts.isExcludedFromCommit(file, flowtreeCommitWhitelist)) {
                skippedFiles.add(file + " (flowtree artifact: excluded from commit)");
                continue;
            }
            if (job.isDryRun()) {
                log("DRY RUN: Would stage: " + file);
                stagedFiles.add(file);
                continue;
            }
            String failure = stage(file);
            if (failure == null) {
                stagedFiles.add(file);
                log("Staged: " + file);
            } else {
                warn("Failed to stage " + file + ": " + failure);
                stageFailures.add(file + " (" + failure + ")");
            }
        }

        skippedFiles.addAll(result.getSkippedFiles());
        log("Staged " + stagedFiles.size() + " files, skipped " + skippedFiles.size()
                + " in " + repoPath);

        if (!stageFailures.isEmpty()) {
            throw new RuntimeException("The staging guardrails approved "
                    + stageFailures.size() + " file(s) that could not be added to the index: "
                    + String.join("; ", stageFailures)
                    + ". Failing the commit rather than dropping an intended change.");
        }
    }

    /**
     * Records the working-tree state of {@code file} in the index, a deletion
     * included; see {@link GitOperations#stage(String)}.
     *
     * @param file the repository-relative path
     * @return {@code null} when staged, otherwise the failed git command and its output
     * @throws IOException if git cannot be started
     * @throws InterruptedException if the command is interrupted
     */
    private String stage(String file) throws IOException, InterruptedException {
        GitOperations.Result result = git.stage(file);
        return result.succeeded() ? null : result.describe();
    }

    /**
     * Commits the staged changes using the message from
     * {@link GitManagedJob#getCommitMessage(String)}, with the job's git
     * identity scoped to this invocation. On success the resulting commit hash
     * is stored in {@link #commitHash}.
     *
     * @throws IOException if the git process cannot be started
     * @throws InterruptedException if the calling thread is interrupted
     * @throws RuntimeException if the commit fails or drops a staged file
     */
    private void commit() throws IOException, InterruptedException {
        // Strip-then-replace: any agent-supplied copy of a controller-signed
        // trailer is removed before the grants append their own; see
        // OperatorGrants#applyToMessage and SensitiveFileBypassTrailer.
        String message = job.operatorGrants().applyToMessage(
                this.message != null ? this.message : job.getCommitMessage(repoPath),
                job.getTaskId(), acceptedResolutions);

        if (job.isDryRun()) {
            log("DRY RUN: Would commit with message: " + message);
            return;
        }

        List<String> args = new ArrayList<>();
        String gitUserName = job.getGitUserName();
        String gitUserEmail = job.getGitUserEmail();
        if (gitUserName != null && !gitUserName.isEmpty()) {
            args.add("-c");
            args.add("user.name=" + gitUserName);
        }
        if (gitUserEmail != null && !gitUserEmail.isEmpty()) {
            args.add("-c");
            args.add("user.email=" + gitUserEmail);
        }
        args.add("commit");
        args.add("-m");
        args.add(message);

        log("Committing " + repoPath + " as: "
                + (gitUserName != null ? gitUserName : "(default)") + " <"
                + (gitUserEmail != null ? gitUserEmail : "(default)") + ">");

        // Retry a transient commit (e.g. an index.lock race with a concurrent
        // git process) with bounded backoff; staging already found non-empty
        // changes, so an exhausted failure here is infrastructure, not the agent.
        String[] commitArgs = args.toArray(new String[0]);
        int result = GitOperations.retryTransient(COMMIT_ATTEMPTS, COMMIT_BACKOFF_MILLIS,
                () -> git.execute(commitArgs));
        if (result != 0) {
            throw new TransientGitException(
                    "Git commit failed after staging " + stagedFiles.size() + " files in " + repoPath);
        }

        commitHash = git.executeWithOutput("rev-parse", "HEAD").trim();
        log("Committed " + repoPath + ": " + commitHash);

        verifyStagedFilesCommitted();
    }

    /**
     * Fails the commit when a file reported as staged did not reach it, so a
     * silently dropped change surfaces as a failure instead of a success; see
     * {@link GitOperations#pathsStillChanged}.
     *
     * @throws IOException if the post-commit status query fails
     * @throws RuntimeException if a staged file did not reach the commit
     */
    private void verifyStagedFilesCommitted() throws IOException {
        List<String> dropped = GitOperations.pathsStillChanged(repoPath, stagedFiles);
        if (!dropped.isEmpty()) {
            throw new RuntimeException("Commit " + TestMethodProtection.shortSha(commitHash)
                    + " did not capture " + dropped.size() + " file(s) reported as staged: "
                    + String.join(", ", dropped)
                    + ". They remain uncommitted changes after the commit, so the commit silently"
                    + " dropped them; failing rather than reporting success without the change.");
        }
    }

    @Override
    public String formatMessage(String msg) {
        String taskId = job.getTaskId();
        if (taskId != null && !taskId.isEmpty()) {
            return "RepositoryCommitter [" + taskId + "]: " + msg;
        }
        return "RepositoryCommitter: " + msg;
    }
}
