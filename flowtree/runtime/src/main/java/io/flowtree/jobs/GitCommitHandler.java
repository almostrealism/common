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
import io.flowtree.git.MergeSides;
import io.flowtree.git.TransientGitException;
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
 * <p>When {@link GitRepositorySetup} left the repository with a
 * {@code MERGE_HEAD} present (conflict left for the agent to resolve),
 * {@link #handle(boolean)} detects this and takes a special path: it verifies
 * all conflicts are resolved, stages any additional agent changes, and
 * produces a merge commit rather than an ordinary commit.</p>
 *
 * <p>The merge path cannot begin with {@code git reset HEAD} as the normal
 * path does, because that would abort the merge, so the index arrives holding
 * whatever the merge and the agent staged. Every path a guardrail rejects is
 * therefore put back in the index explicitly (see {@link #restoreRejected}).
 * Without that, anything the agent staged itself during a merge would be
 * committed past the CI-file and test locks.</p>
 *
 * @author Michael Murray
 * @see GitManagedJob
 * @see FileStager
 * @see PullRequestDetector
 */
class GitCommitHandler implements ConsoleFeatures {

    /**
     * Attempts for a commit that fails transiently — most often an
     * {@code index.lock} held by a concurrent git process — before it is
     * reported as an infrastructure failure rather than an agent failure.
     */
    private static final int COMMIT_ATTEMPTS = 3;

    /** Backoff unit between commit retries; the wait grows linearly per attempt. */
    private static final long COMMIT_BACKOFF_MILLIS = 500L;

    /** The job that owns this handler. */
    private final GitManagedJob job;

    /** Files that passed all staging guardrails and were added to the index. */
    private final List<String> stagedFiles = new ArrayList<>();

    /** Files that were rejected by a guardrail, with a reason appended to each entry. */
    private final List<String> skippedFiles = new ArrayList<>();

    /** Merge resolutions committed under the owner's {@link OperatorGrants} acceptance. */
    private final List<String> acceptedResolutions = new ArrayList<>();

    /** Full SHA-1 hash of the commit created by this handler, or {@code null}. */
    private String commitHash;

    /** URL of an open pull request detected after push, or {@code null}. */
    private String pullRequestUrl;

    /** Set to {@code true} when all git operations complete without error. */
    private boolean successful;

    /** Dependent repository paths this handler committed to; see {@link #hasAnyCommit()}. */
    private final List<String> dependentRepoCommits = new ArrayList<>();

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
     *   <li>Detect whether a merge is in progress ({@code MERGE_HEAD} present).</li>
     *   <li><b>Merge path</b>: verify no unresolved conflicts remain, stage any
     *       additional agent changes, and restore any rejected path in the
     *       index. The merge is committed even when its resolution equals the
     *       target branch's own tree: an uncommitted merge leaves the base
     *       branch unmerged, and the next job would meet the same conflict.</li>
     *   <li><b>Normal path</b>: unstage anything the agent staged directly
     *       ({@code git reset HEAD}), discover changed files, and stage them
     *       through the {@link FileStager} guardrails.</li>
     *   <li>Commit (as a merge commit when {@code MERGE_HEAD} is present).</li>
     *   <li>Push to {@code origin} if enabled and not in dry-run mode.</li>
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
        log("Starting git operations...");
        log("Target branch: " + job.getTargetBranch());

        // Step 1: Ensure we are on the target branch.
        if (!job.ensureOnTargetBranch()) {
            throw new RuntimeException("Failed to switch to target branch '"
                    + job.getTargetBranch() + "'");
        }

        // Step 2: Detect whether a merge is in progress.
        String mergeHead = job.executeGitWithOutput(
                "rev-parse", "--verify", "--quiet", "MERGE_HEAD").trim();
        boolean mergeInProgress = !mergeHead.isEmpty();

        if (mergeInProgress) {
            log("Merge in progress -- will commit as merge commit");

            // Verify the agent resolved every conflict marker.
            String unmerged = job.executeGitWithOutput("ls-files", "--unmerged").trim();
            if (!unmerged.isEmpty()) {
                throw new RuntimeException(
                        "Unresolved merge conflicts remain after agent run -- cannot commit:\n"
                                + unmerged);
            }

            // Stage any additional changes the agent made (through guardrails),
            // but do NOT reset HEAD — that would abort the in-progress merge.
            // Rejected paths are restored in the index instead.
            List<String> candidates = stagingCandidates(findChangedFiles(), mergeHead, job.asGitOperations());
            if (!candidates.isEmpty()) {
                stageFiles(candidates);
                restoreRejected(candidates, mergeHead);
            }

            if (job.executeGitWithOutput("diff", "--name-only", "--cached").trim().isEmpty()) {
                log("Merge resolved to the target branch's own tree; committing it to record the merge");
            }

        } else {
            // Normal (non-merge) path.
            // Unstage everything the agent may have staged via `git add` so
            // every file passes through the guardrails below.
            job.executeGit("reset", "HEAD");

            List<String> changedFiles = findChangedFiles();
            if (changedFiles.isEmpty()) {
                log("No changes to commit");
                successful = true;
                return;
            }

            stageFiles(changedFiles);

            if (stagedFiles.isEmpty()) {
                log("No files passed guardrails, nothing to commit");
                successful = true;
                return;
            }
        }

        // Step 5: Commit.
        commit();

        // Step 6: Push if enabled.
        if (job.isPushToOrigin() && !job.isDryRun()) {
            push();
        }

        // Step 7: Detect open pull request.
        pullRequestUrl = detectPullRequestUrl();
        if (pullRequestUrl != null) {
            log("Open PR: " + pullRequestUrl);
        }

        successful = true;
        log("Git operations completed successfully");
    }

    /**
     * Returns all files reported as changed by {@code git status --porcelain -uall},
     * via {@link GitOperations#requireChangedFiles}.
     *
     * <p>Includes modified, added, deleted, and untracked files. Untracked
     * files are listed individually rather than collapsed to their containing
     * directory, so that each candidate — in particular each file under
     * {@link FlowtreeArtifacts#DIRECTORY} — passes through the staging
     * guardrails on its own and the commit-time {@code .flowtree/} gate can
     * act per file.</p>
     *
     * <p>Uses the throwing query rather than {@link GitOperations#getChangedFiles},
     * because {@link #handle} reads an empty result as "nothing to commit" and
     * reports success — a failed {@code git status} query must surface as a
     * failure here rather than being mistaken for a clean tree.</p>
     *
     * @return list of changed file paths relative to the working directory
     * @throws IOException if the underlying {@code git status} query fails
     */
    private List<String> findChangedFiles() throws IOException {
        List<String> files = GitOperations.requireChangedFiles(job.getWorkingDirectory());
        log("Found " + files.size() + " changed files");
        return files;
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
     * Settles every candidate that was not staged, so that nothing reaches the
     * merge commit without either passing the guardrails or being a version
     * that cannot revert the base branch.
     *
     * <p>Each rejected path is settled by the first of these that applies:</p>
     * <ol>
     *   <li>The owner accepted the agent's resolution of the path (see
     *       {@link OperatorGrants#acceptsMergeResolution}): the agent's
     *       working-tree state is staged as it is.</li>
     *   <li>A clean merge has a version for it ({@link MergeSides#cleanSource}):
     *       {@code HEAD} for a path the merged commit did not change, the
     *       merged commit for one only it changed while the merge is trusted
     *       (see {@link FileStager#trustedMergeParent}). The path returns to
     *       that version.</li>
     *   <li>The merge is trusted and the agent's resolution equals the merged
     *       commit's version, as when both sides end with a file deleted the
     *       way the base branch deleted it. That is the base branch's own
     *       reviewed content and can never revert it, so it is committed.</li>
     * </ol>
     *
     * <p>Every other rejected path has no version the harness can choose on
     * the agent's behalf, and the commit fails rather than commit content a
     * guardrail rejected or silently drop a change the merge commit records as
     * merged. The failure names, for each such path, the guardrail or failed
     * git command that rejected it, how the resolution relates to each side
     * (in particular whether it reverts the base branch's change), and why
     * neither side's version may stand in for it: both sides changed it, or
     * the merge is untrusted (the harness did not start it, or
     * {@code MERGE_HEAD} no longer names the commit it merged), so the base
     * version cannot be trusted while reverting to {@code HEAD} inside a
     * commit that records the merge would revert the base branch's change,
     * which the pipeline's own locks reject on every later run.</p>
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

        GitOperations git = job.gitOperations(job.getWorkingDirectory());
        FileStagingConfig config = FileStagingConfig.forJob(job);
        FileStager.GitOperations gitOps = job.asGitOperations();
        MergeSides sides = MergeSides.of(gitOps, mergedCommit,
                FileStager.trustedMergeParent(config, gitOps) != null);
        boolean trusted = sides.isTrusted();
        OperatorGrants grants = job.operatorGrants();
        List<String> refusals = new ArrayList<>();
        for (String file : rejected) {
            if (grants.acceptsMergeResolution(file)) {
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
                    acceptResolution(file, refusals);
                }
                continue;
            }
            String source = sides.cleanSource(file);
            if (source == null && trusted && git.matchesCommit(file, mergedCommit)) {
                log("Accepting resolution equal to the base branch's version: " + file);
                source = mergedCommit;
            }
            if (source == null) {
                refusals.add(describeRefusal(git, file, sides));
            } else if (job.executeGit("diff", "--cached", "--quiet", source, "--", file) != 0) {
                if (job.isDryRun()) {
                    log("DRY RUN: Would restore " + file + " to " + source);
                } else if (job.executeGit("reset", "-q", source, "--", file) != 0) {
                    throw new RuntimeException("Could not restore rejected file "
                            + file + " to " + source + " in the merge index");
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
                + " Once the owner has reviewed them, re-submitting the job with the"
                + " operator-only acceptedMergeResolutions option naming these paths commits the"
                + " agent's resolution of them.");
    }

    /**
     * Stages the agent's resolution of {@code file} under the owner's
     * {@link OperatorGrants} acceptance, bypassing the guardrail that
     * rejected it, and records the path for the commit's
     * {@code Merge-Resolution-Accepted} trailer.
     *
     * @param file     the accepted path
     * @param refusals receives a refusal when the resolution cannot be staged
     * @throws IOException if git cannot be started
     * @throws InterruptedException if the command is interrupted
     */
    private void acceptResolution(String file, List<String> refusals)
            throws IOException, InterruptedException {
        String failure = job.isDryRun() ? null : stage(file);
        if (failure != null) {
            refusals.add(file + ": the owner accepted its resolution, but it could not be staged: "
                    + failure + ".");
            return;
        }
        skippedFiles.removeIf(entry -> entry.startsWith(file + " ("));
        stagedFiles.add(file);
        acceptedResolutions.add(file);
        log("Staged owner-accepted merge resolution: " + file);
    }

    /**
     * Explains why a rejected path cannot be committed: the guardrail or git
     * command that rejected the agent's resolution, how that resolution
     * relates to each side of the merge, and why neither side's version may
     * stand in for it.
     *
     * @param git     git operations for the working tree
     * @param file    the refused path
     * @param sides   what each side of the merge changed, and whether it is trusted
     * @return one sentence-level explanation naming the path
     * @throws IOException if git cannot be started
     * @throws InterruptedException if a command is interrupted
     */
    private String describeRefusal(GitOperations git, String file, MergeSides sides)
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
     * and issues {@code git add} for each file that passes.
     *
     * <p>The guardrails applied (in order) are: excluded-pattern check, test-file
     * protection, file-size limit, and binary detection. Files that pass are
     * recorded in {@link #stagedFiles}; rejected files are recorded in
     * {@link #skippedFiles} with a reason suffix.</p>
     *
     * <p>A file the guardrails <em>approved</em> that then cannot be added to
     * the index is not an ordinary skip: approval means the commit is meant to
     * carry it, so a failure to stage it fails the whole commit rather than
     * dropping the change with a warning. Silently demoting such a file to a
     * skip is how an intended change disappears while the job still reports
     * success.</p>
     *
     * @param files the candidate file paths to evaluate and stage
     * @throws IOException if a git command fails to execute
     * @throws InterruptedException if a git command is interrupted
     * @throws RuntimeException if a guardrail-approved file cannot be staged
     */
    private void stageFiles(List<String> files) throws IOException, InterruptedException {
        FileStagingConfig config = FileStagingConfig.forJob(job);

        FileStager stager = new FileStager();
        File workDir = job.getWorkingDirectory() != null
                ? new File(job.getWorkingDirectory())
                : new File(".");

        StagingResult result = stager.evaluateFiles(files, config, workDir, job.asGitOperations());

        List<String> stageFailures = new ArrayList<>();
        // Stage each approved file.
        for (String file : result.getStagedFiles()) {
            // Structural guard: never stage anything under .flowtree/ unless its
            // repo-relative path is on the (empty by default) commit whitelist.
            // This is what makes job/phase/harness artifacts unable to leak into
            // a commit, regardless of which phase or the agent wrote them.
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
        log("Staged " + stagedFiles.size() + " files, skipped " + skippedFiles.size());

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
        GitOperations.Result result = job.gitOperations(job.getWorkingDirectory()).stage(file);
        return result.succeeded() ? null : result.describe();
    }

    /**
     * Commits the staged changes using the message from
     * {@link GitManagedJob#getCommitMessage(String)}.
     *
     * <p>When {@link GitManagedJob#getGitUserName()} and/or
     * {@link GitManagedJob#getGitUserEmail()} are set, they are forwarded as
     * {@code git -c user.name=...} and {@code git -c user.email=...} flags so
     * the identity is scoped to this process invocation only.</p>
     *
     * <p>On success, the resulting commit hash is stored in {@link #commitHash}.</p>
     *
     * @throws IOException if the git process cannot be started
     * @throws InterruptedException if the calling thread is interrupted
     * @throws RuntimeException if the commit fails (non-zero exit code)
     */
    private void commit() throws IOException, InterruptedException {
        String message = job.getCommitMessage(job.getWorkingDirectory());

        // Strip-then-replace: any agent-supplied copy of a controller-signed
        // trailer is removed before the grants append their own; see
        // OperatorGrants#applyToMessage and SensitiveFileBypassTrailer.
        message = job.operatorGrants().applyToMessage(message, job.getTaskId(), acceptedResolutions);

        if (job.isDryRun()) {
            log("DRY RUN: Would commit with message: " + message);
            return;
        }

        // Build the argument list, inserting identity -c flags before "commit".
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

        log("Committing as: "
                + (gitUserName != null ? gitUserName : "(default)") + " <"
                + (gitUserEmail != null ? gitUserEmail : "(default)") + ">");

        // Retry a transient commit (e.g. an index.lock race with a concurrent
        // git process) with bounded backoff; staging already found non-empty
        // changes, so an exhausted failure here is infrastructure, not the agent.
        String[] commitArgs = args.toArray(new String[0]);
        int result = GitOperations.retryTransient(COMMIT_ATTEMPTS, COMMIT_BACKOFF_MILLIS,
                () -> job.executeGit(commitArgs));
        if (result != 0) {
            throw new TransientGitException(
                    "Git commit failed after staging " + stagedFiles.size() + " files");
        }

        commitHash = job.executeGitWithOutput("rev-parse", "HEAD").trim();
        log("Committed: " + commitHash);

        verifyStagedFilesCommitted();
    }

    /**
     * Fails the commit when a file reported as staged did not reach it, so a
     * silently dropped change surfaces as a failure instead of a success.
     *
     * <p>A guardrail-approved file is added to {@link #stagedFiles} on the
     * strength of a {@code git add} that reported success, but a path git
     * handled by a different name than its real one — the historical failure
     * being a spaced or otherwise special path that the non-{@code -z}
     * porcelain quoted — can be "staged" as a no-op and never enter the commit.
     * The surest evidence of that is the file still showing as an uncommitted
     * change after the commit: a file whose staged change truly landed is clean
     * afterward, whatever its path and whether the commit is an ordinary or a
     * merge commit. A staged file that is clean but absent from the commit
     * (content identical to the parent, as a merge can carry in) is not a drop
     * and is not flagged.</p>
     *
     * @throws IOException if the post-commit status query fails
     * @throws RuntimeException if a staged file did not reach the commit
     */
    private void verifyStagedFilesCommitted() throws IOException {
        List<String> dropped = GitOperations.pathsStillChanged(job.getWorkingDirectory(), stagedFiles);
        if (!dropped.isEmpty()) {
            throw new RuntimeException("Commit " + TestMethodProtection.shortSha(commitHash)
                    + " did not capture " + dropped.size() + " file(s) reported as staged: "
                    + String.join(", ", dropped)
                    + ". They remain uncommitted changes after the commit, so the commit silently"
                    + " dropped them; failing rather than reporting success without the change.");
        }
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
        new GitPushReconciler(job, repoPath, job::executeGit, job::executeGitWithOutput)
                .push(job.getTargetBranch());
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
     * @param repoSetup the repository setup holding each dependent repo's path
     *                  and clone URL
     * @throws IOException if a git operation fails
     * @throws InterruptedException if a command is interrupted
     */
    void handleDependentRepos(GitRepositorySetup repoSetup) throws IOException, InterruptedException {
        for (String depPath : repoSetup.getDependentRepoPaths()) {
            GitOperations gitOps = job.gitOperations(depPath);

            // Unstage whatever the agent staged directly, as the primary path
            // does, so the allowlist below gates the index and not only the adds.
            int resetExitCode = gitOps.execute("reset", "HEAD");
            if (resetExitCode != 0) {
                log("Reset failed in dependent repo: " + depPath + " (exit code " + resetExitCode
                        + "); skipping to avoid committing a staged index");
                dependentRepoFailures.add(depPath + " (reset exited " + resetExitCode + ")");
                continue;
            }

            List<String> changedFiles;
            try {
                changedFiles = GitOperations.requireChangedFiles(depPath);
            } catch (IOException e) {
                warn("Could not list changes in dependent repo " + depPath + ": " + e.getMessage());
                dependentRepoFailures.add(depPath + " (status query failed)");
                continue;
            }
            if (changedFiles.isEmpty()) {
                log("No changes in dependent repo: " + depPath);
                continue;
            }

            // commit.txt and other harness artifacts never belong in a commit.
            List<String> committable = new ArrayList<>();
            for (String file : changedFiles) {
                if (!GitOperations.isExcludedPath(file)) committable.add(file);
            }
            if (committable.isEmpty()) {
                log("No committable changes in dependent repo (only harness artifacts): " + depPath);
                continue;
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
                continue;
            }
            if (stagedInDep.isEmpty()) {
                log("No files staged in dependent repo (all skipped): " + depPath);
                dependentRepoFailures.add(depPath + " (every changed file was skipped: "
                        + String.join(", ", skippedInDep) + ")");
                continue;
            }

            // Normalize controller-grant trailers as the primary path does.
            String depMessage = job.operatorGrants().applyToMessage(
                    job.getCommitMessage(depPath), job.getTaskId(), Collections.emptyList());
            int commitExitCode = gitOps.execute("commit", "-m", depMessage);
            if (commitExitCode != 0) {
                log("Commit failed in dependent repo: " + depPath + " (exit code " + commitExitCode + ")");
                dependentRepoFailures.add(depPath + " (commit exited " + commitExitCode + ")");
                continue;
            }

            // Abandon the repo (do not push) when the commit dropped a staged file.
            List<String> droppedInDep = GitOperations.pathsStillChanged(depPath, stagedInDep);
            if (!droppedInDep.isEmpty()) {
                log("Commit dropped staged files in dependent repo: " + depPath);
                dependentRepoFailures.add(depPath + " (committed but did not capture: "
                        + String.join(", ", droppedInDep) + ")");
                continue;
            }
            dependentRepoCommits.add(depPath);
            // A commit here publishes what was staged, not what changed: an
            // oversized file was dropped on the way and leaves no other trace.
            if (!skippedInDep.isEmpty()) {
                dependentRepoFailures.add(depPath + " (committed, but these files were skipped: "
                        + String.join(", ", skippedInDep) + ")");
            }

            if (job.isPushToOrigin() && !job.isDryRun()) {
                new GitPushReconciler(job, depPath, gitOps::execute, gitOps::executeWithOutput)
                        .push(job.getTargetBranch());
                log("Pushed dependent repo: " + depPath);
                String pushedHash = gitOps.executeWithOutput("rev-parse", "HEAD").trim();
                dependentRepoPushes.add(new DependentRepoPush(
                        repoSetup.getDependentRepoUrl(depPath), job.getTargetBranch(), pushedHash));
            }
        }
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
