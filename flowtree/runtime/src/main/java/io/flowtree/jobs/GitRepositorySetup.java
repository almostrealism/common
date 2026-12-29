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

import org.almostrealism.io.ConsoleFeatures;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Sets up every repository of a {@link GitManagedJob} run: clones the primary
 * and dependent repositories when absent, and has each one's working branch
 * brought up to date before the agent starts.
 *
 * <p>Bringing a branch up to date is the work of {@link BranchSynchronization},
 * one per repository, the same for the primary repository and for each
 * dependent one. This class holds them and answers questions about them by
 * repository.</p>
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

    /** The job whose repository is being prepared. */
    private final GitManagedJob job;

    /** The primary repository's synchronization, or {@code null} before {@link #prepare()}. */
    private BranchSynchronization primary;

    /**
     * Each dependent repository's synchronization, keyed by working directory in
     * clone order. An entry exists once the repository is cloned and has done
     * nothing until {@link #prepareDependentReposBranches()}.
     */
    private final Map<String, BranchSynchronization> dependents = new LinkedHashMap<>();

    /**
     * Resolved dependent-repo filesystem path to its clone URL, in clone order.
     * Ordered so {@link #getDependentRepoPaths()} preserves the order the repos
     * were declared, and keyed by path so {@link #getDependentRepoUrl(String)}
     * can recover each repo's URL — which commit handling needs to report a
     * {@link DependentRepoPush} but would otherwise lose after cloning.
     */
    private final Map<String, String> dependentRepoUrlsByPath = new LinkedHashMap<>();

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
     * branch's content alone (see {@link BranchSynchronization}).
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
     * Prepares the primary repository for agent use: the working directory is
     * put on the target branch, up to date with its remote and its base. Every
     * dependent repository is prepared by the same
     * {@link BranchSynchronization#prepare()}.
     *
     * @throws IOException          if a git command fails
     * @throws InterruptedException if a command is interrupted
     */
    void prepare() throws IOException, InterruptedException {
        primary = new BranchSynchronization(job, job.getWorkingDirectory(), true);
        primary.prepare();
    }

    /**
     * Returns the primary repository's synchronization.
     *
     * @return the synchronization, or {@code null} before {@link #prepare()}
     */
    BranchSynchronization primarySynchronization() {
        return primary;
    }

    /**
     * Returns the synchronization of the dependent repository at {@code depPath}.
     *
     * @param depPath a dependent repo's working directory
     * @return the synchronization, or {@code null} when no dependent repo was cloned there
     */
    BranchSynchronization dependentSynchronization(String depPath) {
        return dependents.get(depPath);
    }

    /**
     * Returns whether synchronizing the primary repository with the base branch
     * left a conflicting merge in progress.
     *
     * @return true if a merge conflict was detected
     */
    boolean hasMergeConflicts() {
        return primary != null && primary.hasConflict();
    }

    /**
     * Returns the primary repository's conflicted files.
     *
     * @return the list of conflicted file paths, or an empty list if none
     */
    List<String> getConflictFiles() {
        return primary == null ? new ArrayList<>() : primary.getConflictFiles();
    }

    /**
     * Returns the base-branch commit of the merge left in progress in the
     * primary repository; see {@link BranchSynchronization#getMergeParent()}.
     *
     * @return the merge parent's full SHA, or {@code null}
     */
    String getMergeParent() {
        return primary == null ? null : primary.getMergeParent();
    }

    /**
     * Returns the dependent repositories whose base-branch synchronization
     * conflicted and was left in progress for the agent to resolve, each with
     * its conflicted files and the base-branch commit merged in.
     *
     * @return the dependent-repo conflicts, empty when none conflicted
     */
    List<DependentMergeConflict> getDependentMergeConflicts() {
        List<DependentMergeConflict> conflicts = new ArrayList<>();
        dependents.forEach((path, sync) -> {
            if (sync.hasConflict()) {
                conflicts.add(new DependentMergeConflict(path, sync.getRemoteBase(),
                        sync.getConflictFiles(), sync.getMergeParent()));
            }
        });
        return conflicts;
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

    // ==================== Private Helpers ====================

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
            dependents.put(depPath, new BranchSynchronization(job, depPath, false));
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
     * Prepares every dependent repository exactly as {@link #prepare()} prepares
     * the primary one, and names to the agent any earlier round's commits a
     * dependent branch still carries ({@link #recordLeftover}).
     *
     * @throws IOException if a git command fails
     * @throws InterruptedException if a command is interrupted
     */
    void prepareDependentReposBranches() throws IOException, InterruptedException {
        for (Map.Entry<String, BranchSynchronization> dependent : dependents.entrySet()) {
            dependent.getValue().prepare();
            if (dependent.getValue().keepsOwnWork()) {
                recordLeftover(dependent.getKey(), dependent.getValue());
            }
        }
    }

    /**
     * Records, for the agent's instructions, the commits a dependent branch
     * carries that the base does not, when the branch's pull request is not
     * open — the case of a reused workstream whose earlier round finished.
     * Those commits are kept and published with the job's work, so the agent
     * is told about them before it starts rather than meeting them at push.
     *
     * @param depPath the dependent repo's working directory
     * @param sync    the dependent repo's synchronization
     * @throws IOException if a git command fails
     * @throws InterruptedException if a command is interrupted
     */
    private void recordLeftover(String depPath, BranchSynchronization sync)
            throws IOException, InterruptedException {
        String targetBranch = job.getTargetBranch();
        PullRequestDetector.BranchPullRequestState state =
                branchStateResolver().resolve(getDependentRepoUrl(depPath), targetBranch);
        if (state == PullRequestDetector.BranchPullRequestState.OPEN) {
            return;
        }
        List<String> commits = sync.commitsNotInBase();
        dependentLeftovers.add(new DependentLeftoverWork(depPath, sync.getRemoteBase(),
                state.name(), commits));
        log("Dependent repo branch " + targetBranch + " in " + depPath + " carries " + commits.size()
                + " commit(s) not in the base (pull request " + state + "); kept, and named to the agent");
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
