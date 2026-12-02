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

import com.fasterxml.jackson.databind.ObjectMapper;
import io.flowtree.git.GitOperations;
import io.flowtree.git.TransientGitException;
import io.flowtree.job.Job;
import io.flowtree.node.AutomaticLabel;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.io.HostFingerprint;
import org.almostrealism.io.JobOutput;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * Abstract base class for jobs that manage their changes via git.
 *
 * <p>After the main work completes (via {@link #doWork()}), this class handles:
 * <ul>
 *   <li>Creating/switching to the target branch (if specified)</li>
 *   <li>Staging changed files (with guardrails)</li>
 *   <li>Committing with a descriptive message</li>
 *   <li>Pushing to origin</li>
 * </ul>
 *
 * <h2>Guardrails</h2>
 * <ul>
 *   <li>Files exceeding {@link #maxFileSizeBytes} are not committed (default: 1MB)</li>
 *   <li>Binary files matching common patterns are excluded</li>
 *   <li>Sensitive files (.env, credentials, keys) are excluded</li>
 *   <li>Generated/build directories are excluded</li>
 * </ul>
 *
 * <h2>Usage</h2>
 * <pre>{@code
 * public class MyJob extends GitManagedJob {
 *     public MyJob(String taskId) {
 *         super(taskId);
 *         setTargetBranch("feature/my-work");
 *     }
 *
 *     @Override
 *     protected void doWork() {
 *         // Perform the actual work here
 *     }
 *
 *     @Override
 *     protected String getCommitMessage(String repoRoot) {
 *         return "Completed my task";
 *     }
 * }
 * }</pre>
 *
 * @author Michael Murray
 */
public abstract class GitManagedJob extends EnvironmentManagedJob {

    /** Default maximum file size to commit (1 MB). */
    public static final long DEFAULT_MAX_FILE_SIZE = 1024 * 1024;

    /** File patterns that are always excluded from commits. */
    private static final Set<String> DEFAULT_EXCLUDED_PATTERNS = GitJobConfig.DEFAULT_EXCLUDED_PATTERNS;

    /** Shared Jackson mapper used to build JSON payloads for workstream messaging. */
    private static final ObjectMapper eventMapper = new ObjectMapper();


    /**
     * System property key for a server-wide working directory override.
     *
     * <p>When set (via {@code -Dflowtree.workingDirectory=...} or the
     * {@code nodes.workingDirectory} property in the flowtree properties
     * file), this value takes precedence over the working directory
     * assigned by the job factory. This allows the server that
     * <em>executes</em> a job to control where work takes place,
     * independent of the creating server's configuration.</p>
     */
    public static final String WORKING_DIRECTORY_PROPERTY = "flowtree.workingDirectory";


    // ---- Identity and branch configuration ----

    /** Unique identifier for this job, used in log messages and completion events. */
    private String taskId;

    /**
     * The git branch to which changes are committed and pushed.
     * When null or empty, all git operations are skipped.
     */
    private String targetBranch;

    /**
     * The branch used as the starting point when the target branch does not yet
     * exist. Defaults to {@code "master"}.
     */
    private String baseBranch = "master";

    /** The branch that was active when the job started, recorded before any checkout. */
    private String originalBranch;

    // ---- Repository and workspace paths ----

    /**
     * Optional git remote URL. When set and {@link #workingDirectory} is null,
     * the repository is cloned automatically before work begins.
     */
    private String repoUrl;

    /**
     * Absolute path to the local repository root where git commands are executed.
     * Resolved from {@link #repoUrl} if not specified explicitly.
     */
    private String workingDirectory;

    /**
     * Parent directory under which repository checkouts are placed when
     * {@link #repoUrl} is set but no explicit {@link #workingDirectory} is provided.
     */
    private String defaultWorkspacePath;
    /** Dependent repository URLs to clone alongside the primary repo. */
    private List<String> dependentRepos;

    // ---- Git operation flags ----

    /** When true (default), commits are pushed to the {@code origin} remote. */
    private boolean pushToOrigin = true;

    /** When true (default), the target branch is created if it does not exist. */
    private boolean createBranchIfMissing = true;

    /** When true, git operations are logged but not executed. */
    private boolean dryRun = false;

    // ---- File staging configuration ----

    /** Maximum size in bytes for a file to be eligible for staging. */
    private long maxFileSizeBytes = DEFAULT_MAX_FILE_SIZE;

    /** Glob patterns for files that are never staged, seeded from {@link GitJobConfig}. */
    private Set<String> excludedPatterns = new HashSet<>(DEFAULT_EXCLUDED_PATTERNS);

    /** Additional exclusion patterns supplied by the subclass or operator. */
    private Set<String> additionalExcludedPatterns = new HashSet<>();

    /**
     * When true, any file matched by {@link GitJobConfig#PROTECTED_PATH_PATTERNS} that also
     * exists on the base branch is blocked from being staged.
     */
    private boolean protectTestFiles = false;

    // ---- Git author identity ----

    /** Git author/committer name passed via {@code -c user.name=...} on the commit command. */
    private String gitUserName;

    /** Git author/committer email passed via {@code -c user.email=...} on the commit command. */
    private String gitUserEmail;

    // ---- Label-based routing requirements ----

    /**
     * Node labels that must be present for a FlowTree node to execute this job.
     * Keys and values are arbitrary strings matched against node label maps.
     */
    private final Map<String, String> requiredLabels = new LinkedHashMap<>();

    /** Receives {@link JobOutput} events streamed from the job while it runs. */
    private Consumer<JobOutput> outputConsumer;

    /** Completed when {@link #run()} returns, allowing callers to await termination. */
    private final CompletableFuture<Void> future = new CompletableFuture<>();

    /**
     * Controller URL used for posting job status events and sending messages.
     * Follows the pattern {@code http://controller/api/workstreams/{id}/jobs/{jobId}}.
     */
    private String workstreamUrl;

    // ---- Per-run helper instances ----

    /**
     * Handles repository cloning, branch preparation, and base-branch sync.
     * Created at the start of {@link #run()} when a target branch is configured.
     */
    private GitRepositorySetup repoSetup;

    /**
     * Detects and reverts unauthorized git mutations made by the coding agent.
     * Created after {@link #prepareEnvironment()} completes, before {@link #doWork()}.
     */
    private GitTamperingDetector tampering;

    /**
     * Handles file staging, committing, pushing, and PR detection.
     * Created after tampering detection and change validation pass.
     */
    private GitCommitHandler commitHandler;

    /** Reports what became of this job's work: committed, dropped, or left behind. */
    private JobWorkOutcome workOutcome = new JobWorkOutcome(this);

    /**
     * Test-only hook: injects the result of a {@link GitCommitHandler} run
     * without driving the full {@link #run()} lifecycle (clone, branch
     * preparation, tampering detection), so status-reporting logic that
     * reads {@link #commitHandler} — {@link JobWorkOutcome#allChangesDropped()},
     * {@link #createEvent(Exception)} — can be exercised directly against a
     * handler a test ran itself.
     *
     * @param commitHandler the handler whose result to report from
     */
    void setCommitHandlerForTesting(GitCommitHandler commitHandler) {
        this.commitHandler = commitHandler;
    }

    /**
     * Replaces the view that classifies what became of this job's work. Call
     * before the job runs. A seam for tests that run the whole job against a
     * classification carrying a known defect; production code never calls it.
     *
     * @param workOutcome the outcome view, built over this job
     */
    void setWorkOutcome(JobWorkOutcome workOutcome) {
        this.workOutcome = workOutcome;
    }

    /**
     * Default constructor for deserialization.
     */
    protected GitManagedJob() {
    }

    /**
     * Creates a new GitManagedJob with the specified task ID.
     *
     * @param taskId the task ID for tracking
     */
    protected GitManagedJob(String taskId) {
        this.taskId = taskId;
    }

    /**
     * Sets a required label that a Node must have to execute this job.
     *
     * @param key   the label key (e.g. "platform")
     * @param value the required value (e.g. "macos")
     */
    public void setRequiredLabel(String key, String value) {
        requiredLabels.put(key, value);
    }

    /**
     * Returns an unmodifiable view of the labels that a FlowTree node must
     * possess in order to accept and execute this job. Label matching is
     * performed by the node before the job is added to its queue.
     *
     * @return unmodifiable map of required label key-value pairs
     */
    @Override
    public Map<String, String> getRequiredLabels() {
        return Collections.unmodifiableMap(requiredLabels);
    }

    /**
     * Performs the main work of this job.
     * Subclasses must implement this method.
     * Git operations occur after this method completes.
     */
    protected abstract void doWork();

    /**
     * Returns whether this job commits and pushes at all.
     *
     * <p>Distinct from {@link #validateChanges()}, which answers whether work
     * that was <em>meant</em> to be committed may be. A job that never intended
     * to commit — {@link ShellCommandJob} runs a command against a repository
     * without mutating it — says so here, and neither the validation gate nor
     * the unpublished-work check applies to it. Answering the two questions
     * with one {@code false} made a deliberate opt-out indistinguishable from
     * a rejected change set.</p>
     *
     * @return {@code true} when the job's work is expected to reach a commit
     */
    protected boolean performsGitOperations() {
        return true;
    }

    /**
     * Validates changes made by {@link #doWork()} before git operations.
     * Subclasses can override to implement pre-commit validation logic.
     *
     * <p>Returning {@code false} fails the job: it means work that was meant
     * to be committed was rejected, and the changes are left in the working
     * tree. A job that does not commit by design overrides
     * {@link #performsGitOperations()} instead.</p>
     *
     * @return true to proceed with git operations, false to fail the job
     * @throws Exception if validation encounters an error
     */
    protected boolean validateChanges() throws Exception {
        return true;
    }

    /**
     * Called when git tampering is detected after {@link #doWork()}.
     *
     * <p>The default implementation logs a warning and returns {@code false}
     * (no retry). Subclasses like {@link CodingAgentJob} override this to
     * restart the agent session with a violation warning, giving the agent
     * one chance to redo its work without tampering.</p>
     *
     * <p>When this method returns {@code true}, the caller will re-run
     * tampering detection. If tampering persists, all changes are
     * destroyed with no further retries.</p>
     *
     * @return true if the subclass restarted the work and wants re-evaluation
     */
    protected boolean onGitTampering() {
        warn("Git tampering detected but no restart handler configured -- "
            + "proceeding with reverted state");
        return false;
    }

    /**
     * Called when invalid files (currently any {@code .bin} file) are found left
     * behind in the working tree after {@link #doWork()}.
     *
     * <p>Their mere presence fails the job, whether or not they were staged:
     * binary litter poisons the repository because other components stage and
     * commit whatever is present. This hook is the corrective mechanism — the
     * default implementation logs a warning and returns {@code false} (no
     * correction), so the job fails. Subclasses backed by an agent (e.g.
     * {@link CodingAgentJob}) override this to restart the session with a prompt
     * instructing the agent to remove the litter or generate it outside the
     * repository, giving the agent one chance to clean up.</p>
     *
     * <p>When this method returns {@code true}, the caller re-scans the working
     * tree. If invalid files persist, the job still fails.</p>
     *
     * @param invalidFiles working-tree-relative paths of the offending files
     * @return {@code true} if the subclass attempted a corrective cleanup and
     *         wants the working tree re-scanned
     */
    protected boolean onInvalidFilesDetected(List<String> invalidFiles) {
        warn("Invalid files left in working tree but no corrective handler "
            + "configured -- failing job. Files: " + String.join(", ", invalidFiles));
        return false;
    }

    /**
     * Returns the commit message for changes made by this job in the repository
     * rooted at {@code repoRoot} — the primary working directory or a dependent
     * checkout beside it. The base implementation ignores the root and uses one
     * message for every repository; {@link CodingAgentJob} overrides this to
     * resolve each repository's own {@code commit.txt}.
     *
     * @param repoRoot the repository root whose message is wanted
     * @return the commit message
     */
    protected String getCommitMessage(String repoRoot) {
        return "Changes from job: " + getTaskString();
    }

    /**
     * Called by {@link GitPushReconciler} when a completion-time merge against an
     * advanced target branch leaves conflict markers that must be resolved before
     * the push can proceed.
     *
     * <p>Unlike base-branch synchronization — which happens before
     * {@link #doWork()} while the agent is still running — push reconciliation
     * happens after the agent has exited, so a conflict here has no in-flight
     * agent to resolve it. The default implementation logs a warning and returns
     * {@code false} (fail loudly). Subclasses backed by an agent (e.g.
     * {@code CodingAgentJob}) override this to run a focused conflict-resolution
     * session and return {@code true}.</p>
     *
     * <p>When this method returns {@code true}, the reconciler verifies that no
     * unmerged paths remain, stages the resolved files, makes the merge commit,
     * and retries the push.</p>
     *
     * @param repoPath        filesystem path of the repository with the conflict
     *                        (the primary working directory or a dependent repo)
     * @param conflictedFiles paths, relative to {@code repoPath}, left in an
     *                        unmerged state by the reconciliation merge
     * @return {@code true} if the conflict markers were resolved, {@code false}
     *         to fail the push
     */
    protected boolean onPushConflict(String repoPath, List<String> conflictedFiles) {
        warn("Push reconciliation conflict in " + repoPath
                + " but no resolution handler configured -- failing push. Conflicted files: "
                + String.join(", ", conflictedFiles));
        return false;
    }

    /**
     * Executes the full job lifecycle: environment setup, optional repo clone,
     * working-directory preparation, pre-work HEAD snapshot, the subclass work
     * ({@link #doWork()}), git-tampering detection and remediation,
     * change validation, and finally the git operations (stage, commit, push).
     *
     * <p>This method is {@code final}: subclasses customise behaviour by
     * overriding {@link #doWork()}, {@link #validateChanges()},
     * {@link #onGitTampering()}, and {@link #getCommitMessage(String)}.</p>
     *
     * <p>Regardless of success or failure, {@link #fireJobCompleted(Exception)}
     * is called in the {@code finally} block and the {@link #future} is
     * completed so that waiters are always unblocked.</p>
     */
    @Override
    public final void run() {
        Exception error = null;
        WorkspaceLock workspaceLock = new WorkspaceLock(taskId);
        // False when no lock was taken at all, and when one was attempted and
        // failed; see JobWorkOutcome#capture(boolean, Exception).
        boolean workspaceHeld = false;

        // Liveness independent of agent messages, for the whole run; see
        // HarnessHeartbeatSender.
        HarnessHeartbeatSender heartbeat = new HarnessHeartbeatSender(
                HarnessHeartbeatSender.heartbeatUrl(resolveWorkstreamUrl(), taskId),
                this::postJson, HostFingerprint.node(),
                ProcessHandle.current().pid(), null, null);
        heartbeat.start();

        try {
            if (workstreamUrl != null && !workstreamUrl.isEmpty()) {
                postJson(resolveWorkstreamUrl() + "/messages",
                        eventMapper.createObjectNode().put("text", HostFingerprint.describe()).toString());
            }

            // Apply server-wide workspace override if configured.
            String serverWorkDir = System.getProperty(WORKING_DIRECTORY_PROPERTY);
            if (serverWorkDir != null && !serverWorkDir.isEmpty()) {
                log("Overriding default workspace path with server property: " + serverWorkDir);
                defaultWorkspacePath = serverWorkDir;
                workingDirectory = null;
            }

            // Resolve working directory from repoUrl if needed (clone if absent).
            // Acquire a filesystem lock BEFORE cloning so that two jobs targeting
            // the same repo — whether in this JVM or in a sibling container sharing
            // the same bind-mounted host path — cannot operate concurrently.
            if (repoUrl != null && !repoUrl.isEmpty()) {
                String lockTarget = workingDirectory != null && !workingDirectory.isEmpty()
                    ? workingDirectory
                    : WorkspaceResolver.resolve(defaultWorkspacePath, repoUrl);
                workspaceHeld = workspaceLock.acquire(lockTarget);
                repoSetup = new GitRepositorySetup(this);
                workingDirectory = repoSetup.resolveAndClone();
            } else if (workingDirectory != null && !workingDirectory.isEmpty()) {
                // A directory-only job clones nothing, but it shares the tree
                // with every other job pointed at the same directory just the
                // same — including for the completion snapshot taken below.
                workspaceHeld = workspaceLock.acquire(workingDirectory);
            }

            // Clone/sync dependent repos alongside the primary repo
            if (dependentRepos != null && !dependentRepos.isEmpty()) {
                if (repoSetup == null) repoSetup = new GitRepositorySetup(this);
                repoSetup.prepareDependentRepos();
            }

            // Prepare working directory: stash dirty files, fetch, checkout branch,
            // pull latest, and merge base branch.
            if (targetBranch != null && !targetBranch.isEmpty()) {
                originalBranch = getCurrentBranch();
                if (repoSetup == null) repoSetup = new GitRepositorySetup(this);
                repoSetup.prepare();
                repoSetup.prepareDependentReposBranches();
            }

            // Prepare execution environment (Python venv, etc.)
            prepareEnvironment();

            // Record pre-work state so tampering can be detected after doWork().
            if (targetBranch != null && !targetBranch.isEmpty()) {
                tampering = new GitTamperingDetector(this, targetBranch);
                tampering.recordPreWorkState();
            }

            // Perform the actual work.
            workOutcome.recordPreWorkState();
            doWork();

            // Handle git operations if a target branch is specified.
            if (targetBranch != null && !targetBranch.isEmpty()) {
                // Detect and handle git tampering.  If the agent switched branches,
                // created commits, or otherwise mutated the repo, revert to the
                // pre-work state and allow the subclass to retry the session.
                tampering.detect();

                if (tampering.isDetected()) {
                    tampering.revert();

                    // Give the subclass a chance to restart.  onGitTampering() may
                    // call doWork() again (with an amended prompt) and will return
                    // true if it wants us to re-evaluate.
                    if (onGitTampering()) {
                        tampering.reset();
                        tampering.detect();
                        if (tampering.isDetected()) {
                            tampering.revert();
                            warn("Git tampering persisted after restart -- "
                                + "all agent changes destroyed");
                        }
                    }
                }

                // Fail the job if binary litter (*.bin) was left in the working
                // tree, even if it was never staged. Other components stage and
                // commit whatever is present, so leaving it behind poisons the
                // repository. The subclass gets one chance to clean up via
                // onInvalidFilesDetected(); if litter persists, the job fails.
                enforceNoInvalidFiles();

                if (!performsGitOperations()) {
                    log("This job does not commit; skipping git operations");
                } else {
                    if (!validateChanges()) {
                        throw new IllegalStateException(
                            "Job failed: change validation rejected this job's work, so nothing"
                                + " was committed or pushed. The changes are still in the working"
                                + " tree on the agent host. See the validation diagnostics above"
                                + " for what rejected them.");
                    }

                    commitHandler = new GitCommitHandler(this);
                    commitHandler.handle(repoSetup.hasMergeConflicts());
                    commitHandler.handleDependentRepos(repoSetup);
                }
            }

        } catch (Exception e) {
            warn("Error: " + e.getMessage(), e);
            error = e;
        } finally {
            // Last thing inside the lock: the completion event is built after
            // it is released, by which time the tree may belong to another job.
            // Capture is isolated so its failure cannot skip the cleanup below.
            try {
                workOutcome.capture(workspaceHeld, error);
            } catch (RuntimeException e) {
                warn("Could not capture the job's work outcome: " + e.getMessage(), e);
                if (error == null) {
                    error = e;
                }
            }
            releaseEnvironment();
            workspaceLock.release();
            fireJobCompleted(error);
            heartbeat.stop();
            future.complete(null);
        }
    }

    /**
     * Fails the job when invalid files (currently any {@code .bin} file) are
     * present in the working tree of the primary repo or any dependent repo.
     *
     * <p>Delegates to {@link InvalidFileDetector#enforceNone(GitManagedJob, List)},
     * which owns every part of the decision.</p>
     *
     * @throws IllegalStateException if invalid files remain after correction
     */
    private void enforceNoInvalidFiles() {
        InvalidFileDetector.enforceNone(this, repoSetup != null
                ? repoSetup.getDependentRepoPaths() : Collections.emptyList());
    }

    /**
     * Fires the job completed event by POSTing to the workstream URL.
     * The controller's notification system receives this event and
     * formats an appropriate message, so no separate message
     * is sent from here.
     */
    protected void fireJobCompleted(Exception error) {
        JobCompletionEvent event = createEvent(error);

        // The git-info population reads only the handler's own state, so it
        // lives on the handler (GitCommitHandler.describe). A job that never ran
        // git operations has no handler and reports only its target branch.
        if (commitHandler != null) {
            commitHandler.describe(event, targetBranch, pushToOrigin);
        } else {
            event.withGitInfo(targetBranch, null, new ArrayList<>(), new ArrayList<>(), false);
        }
        workOutcome.rescue().describe(event);
        populateEventDetails(event);
        postStatusEvent(event);
    }

    /**
     * Creates the completion event for this job.
     *
     * <p>Subclasses can override to return a more specific event type.
     * For example, {@link CodingAgentJob} returns {@link CodingAgentJobEvent}.</p>
     *
     * @param error the exception if the job failed, or null on success
     * @return the event to fire
     */
    protected JobCompletionEvent createEvent(Exception error) {
        if (error != null) {
            return TransientGitException.isTransient(error)
                ? JobCompletionEvent.degraded(taskId, getTaskString(),
                        TransientGitException.describe(error))
                : JobCompletionEvent.failed(taskId, getTaskString(), error.getMessage(), error);
        } else if (workOutcome.allChangesDropped()) {
            return JobCompletionEvent.degraded(taskId, getTaskString(),
                "All changes were dropped by staging guardrails: "
                    + String.join("; ", commitHandler.getSkippedFiles()));
        }

        String unpublished = workOutcome.describeUnpublishedWork();
        if (unpublished != null) {
            return JobCompletionEvent.failed(taskId, getTaskString(), unpublished, null);
        }
        return JobCompletionEvent.success(taskId, getTaskString());
    }

    /**
     * Subclasses can override to add additional details to completion events.
     *
     * @param event the event to populate
     */
    protected void populateEventDetails(JobCompletionEvent event) {
        // Default implementation does nothing
        // Subclasses like CodingAgentJob override to add prompt, sessionId, etc.
    }

    /**
     * Returns {@code true} if the agent created git commits since {@code doWork()} started.
     *
     * <p>A moved HEAD means the agent violated the "do not commit" rule.  Subclasses
     * use this to skip unrelated enforcement logic (e.g., CI-failure retry loops) when
     * a git integrity violation is already present — the two concerns must never interact.</p>
     *
     * <p>Returns {@code false} if the tampering detector has not been initialized or if
     * the HEAD comparison cannot be performed.</p>
     */
    protected boolean hasAgentCommitted() {
        return tampering != null && tampering.hasCommitted();
    }

    /**
     * Returns whether this job reverted commits the agent made itself,
     * destroying what they contained; see
     * {@link GitTamperingDetector#hasRevertedWork()}.
     *
     * @return {@code true} when agent commits were reverted during this job
     */
    protected boolean hasRevertedAgentWork() {
        return tampering != null && tampering.hasRevertedWork();
    }

    /**
     * Returns whether git tampering was detected after the last
     * {@link #doWork()} execution.
     *
     * @return true if the agent tampered with the git repository
     */
    protected boolean isGitTamperingDetected() {
        return tampering != null && tampering.isDetected();
    }

    /**
     * Returns a human-readable description of the git tampering that
     * was detected, or null if no tampering occurred.
     *
     * @return the tampering description, or null
     */
    protected String getTamperingDescription() {
        return tampering != null ? tampering.getDescription() : null;
    }

    /**
     * Resets the git tampering detection state.
     * Called before each doWork() invocation when retrying.
     */
    protected void resetTamperingState() {
        if (tampering != null) tampering.reset();
    }

    /**
     * Returns whether merge conflicts were detected when synchronizing
     * with the base branch during repository preparation.
     *
     * <p>Subclasses can use this to modify their behavior, for example
     * by adding conflict resolution instructions to a coding agent's prompt.</p>
     */
    protected boolean hasMergeConflicts() {
        return repoSetup != null && repoSetup.hasMergeConflicts();
    }

    /**
     * Returns the list of files with merge conflicts, detected during
     * base branch synchronization.
     *
     * @return list of conflicted file paths, empty if no conflicts
     */
    protected List<String> getMergeConflictFiles() {
        if (repoSetup == null) return new ArrayList<>();
        return repoSetup.getConflictFiles();
    }

    /**
     * Returns the dependent repositories whose base-branch synchronization
     * conflicted and was left in progress for the agent to resolve, each with
     * its conflicted files; see {@link GitRepositorySetup#getDependentMergeConflicts()}.
     * A coding agent adds a conflict-resolution section to its prompt naming
     * each one, the same way it names a primary-repo conflict.
     *
     * @return the dependent-repo conflicts, empty when none conflicted
     */
    protected List<DependentMergeConflict> getDependentMergeConflicts() {
        if (repoSetup == null) return new ArrayList<>();
        return repoSetup.getDependentMergeConflicts();
    }

    /**
     * Returns the base-branch commit the harness merged into the target branch
     * and left in progress for the agent to resolve, or {@code null} when it
     * left no merge in progress; see {@link GitRepositorySetup#getMergeParent()}.
     * Not {@code final} so tests can supply a merge they performed themselves.
     *
     * @return the recorded merge parent SHA, or {@code null}
     */
    String getHarnessMergeParent() {
        return repoSetup != null ? repoSetup.getMergeParent() : null;
    }

    /**
     * Returns the new-type files the harness must not stage yet, each with the
     * reason; see {@link NewTypeAudit#refusals()}. A job that runs
     * no type audit refuses nothing.
     *
     * @return repository-relative path to refusal reason; empty by default
     */
    Map<String, String> getNewTypeRefusals() {
        return Map.of();
    }

    // ==================== Job Interface ====================

    /**
     * Formats a log message by prepending the simple class name and, when
     * available, the task ID enclosed in square brackets.
     *
     * <p>Example outputs:
     * <ul>
     *   <li>With task ID: {@code "CodingAgentJob [abc-123]: message text"}</li>
     *   <li>Without task ID: {@code "CodingAgentJob: message text"}</li>
     * </ul>
     *
     * @param msg the raw message text
     * @return the formatted log string
     */
    @Override
    public String formatMessage(String msg) {
        String prefix = getLogClass().getSimpleName();
        String id = getTaskId();
        if (id != null && !id.isEmpty()) {
            return prefix + " [" + id + "]: " + msg;
        }
        return prefix + ": " + msg;
    }

    /**
     * Returns the task identifier for this job, used in log messages and
     * completion events.
     *
     * @return the task ID, or null if none was assigned
     */
    @Override
    public String getTaskId() {
        return taskId;
    }

    /**
     * Sets the task identifier for this job.
     *
     * @param taskId the task ID string
     */
    public void setTaskId(String taskId) {
        this.taskId = taskId;
    }

    /**
     * Returns a {@link CompletableFuture} that is completed when {@link #run()}
     * finishes, whether successfully or with an exception.  Callers can use
     * this to await job termination without blocking the FlowTree thread pool.
     *
     * @return the future that completes on job termination
     */
    @Override
    public CompletableFuture<Void> getCompletableFuture() {
        return future;
    }

    /**
     * Registers a consumer that receives {@link JobOutput} events while
     * the job is running.
     *
     * @param outputConsumer the consumer to notify with output events
     */
    @Override
    public void setOutputConsumer(Consumer<JobOutput> outputConsumer) {
        this.outputConsumer = outputConsumer;
    }

    /**
     * Returns the currently registered output consumer, or null if none
     * has been set.
     *
     * @return the output consumer, or null
     */
    @Override
    public Consumer<JobOutput> getOutputConsumer() {
        return outputConsumer;
    }

    // ==================== Configuration ====================

    /**
     * Returns the git branch to which this job's changes are committed.
     * Returns null if no target branch has been set, in which case git
     * operations are skipped entirely.
     *
     * @return the target branch name, or null
     */
    public String getTargetBranch() {
        return targetBranch;
    }

    /**
     * Sets the target branch for commits.
     * If null or empty, git operations are skipped.
     */
    public void setTargetBranch(String targetBranch) {
        this.targetBranch = targetBranch;
    }

    /**
     * Returns the base branch used as the starting point when creating
     * a new target branch.
     */
    public String getBaseBranch() {
        return baseBranch;
    }

    /**
     * Sets the base branch used as the starting point when creating
     * a new target branch. Defaults to {@code "master"}.
     *
     * <p>When the target branch does not exist, the job creates it from
     * {@code origin/<baseBranch>} (after fetching) rather than from
     * whatever HEAD happens to be checked out.</p>
     *
     * @param baseBranch the branch name to base new branches on
     */
    public void setBaseBranch(String baseBranch) {
        this.baseBranch = baseBranch;
    }

    /**
     * Returns the absolute path of the local repository root used for all
     * git operations and file resolution.
     *
     * @return the working directory path, or null if not yet resolved
     */
    public String getWorkingDirectory() {
        return workingDirectory;
    }

    /**
     * Provides the working directory to the parent {@link EnvironmentManagedJob}
     * so that environment preparation (Python venv, etc.) targets the same
     * directory as git operations.
     *
     * @return the working directory path, or null
     */
    @Override
    protected String getEnvironmentWorkingDirectory() {
        return workingDirectory;
    }

    /**
     * Sets the absolute path of the local repository root where git commands
     * are executed and files are resolved.
     *
     * @param workingDirectory the absolute path to the repository root
     */
    public void setWorkingDirectory(String workingDirectory) {
        this.workingDirectory = workingDirectory;
    }

    /**
     * Returns the git repository URL for automatic checkout.
     */
    public String getRepoUrl() {
        return repoUrl;
    }

    /**
     * Sets the git repository URL. When set and no
     * {@link #workingDirectory} is specified, the repo is cloned
     * into a resolved workspace path before the job starts.
     *
     * @param repoUrl the git clone URL (e.g., "https://github.com/owner/repo.git")
     */
    public void setRepoUrl(String repoUrl) {
        this.repoUrl = repoUrl;
    }

    /**
     * Returns the default workspace path for repo checkouts.
     */
    public String getDefaultWorkspacePath() {
        return defaultWorkspacePath;
    }

    /**
     * Sets the default workspace path used when a repo URL is specified
     * but no explicit working directory is provided.
     *
     * @param defaultWorkspacePath the absolute path for repo checkouts
     */
    public void setDefaultWorkspacePath(String defaultWorkspacePath) {
        this.defaultWorkspacePath = defaultWorkspacePath;
    }

    /**
     * Returns the list of dependent repository URLs that should be
     * checked out alongside the primary repo.
     */
    public List<String> getDependentRepos() {
        return dependentRepos;
    }

    /**
     * Sets the dependent repository URLs. Each repo is cloned as a
     * sibling directory of the primary working directory and managed
     * with the same branch and commit lifecycle.
     *
     * @param dependentRepos list of git clone URLs
     */
    public void setDependentRepos(List<String> dependentRepos) {
        this.dependentRepos = dependentRepos;
    }

    /**
     * Returns the resolved filesystem paths for dependent repos that
     * were cloned during job preparation. Available after
     * {@link #run()} has completed the preparation phase.
     */
    public List<String> getDependentRepoPaths() {
        return repoSetup != null ? repoSetup.getDependentRepoPaths() : new ArrayList<>();
    }

    /**
     * Returns the maximum file size in bytes that will be staged and committed.
     * Files larger than this threshold are skipped with a size-exceeded reason.
     *
     * @return the maximum file size in bytes
     */
    public long getMaxFileSizeBytes() {
        return maxFileSizeBytes;
    }

    /**
     * Sets the maximum file size that will be committed.
     * Files larger than this are skipped.
     *
     * @param maxFileSizeBytes maximum size in bytes (default: 1MB)
     */
    public void setMaxFileSizeBytes(long maxFileSizeBytes) {
        this.maxFileSizeBytes = maxFileSizeBytes;
    }

    /**
     * Returns whether commits will be pushed to the {@code origin} remote.
     *
     * @return true if push-to-origin is enabled (default)
     */
    public boolean isPushToOrigin() {
        return pushToOrigin;
    }

    /**
     * Sets whether to push commits to origin after committing.
     *
     * @param pushToOrigin true to push (default), false to only commit locally
     */
    public void setPushToOrigin(boolean pushToOrigin) {
        this.pushToOrigin = pushToOrigin;
    }

    /**
     * Returns whether the target branch will be created when it does not exist.
     *
     * @return true if automatic branch creation is enabled (default)
     */
    public boolean isCreateBranchIfMissing() {
        return createBranchIfMissing;
    }

    /**
     * Sets whether to create the target branch if it doesn't exist.
     *
     * @param createBranchIfMissing true to create (default), false to fail if missing
     */
    public void setCreateBranchIfMissing(boolean createBranchIfMissing) {
        this.createBranchIfMissing = createBranchIfMissing;
    }

    /**
     * Returns whether this job is running in dry-run mode.
     * In dry-run mode all git operations are logged but not executed.
     *
     * @return true if dry-run mode is enabled
     */
    public boolean isDryRun() {
        return dryRun;
    }

    /**
     * Sets dry run mode. When true, git operations are logged but not executed.
     *
     * @param dryRun true to enable dry run mode
     */
    public void setDryRun(boolean dryRun) {
        this.dryRun = dryRun;
    }

    /**
     * Returns whether test file protection is enabled.
     *
     * <p>When enabled, test and CI files that exist on the base branch
     * cannot be staged. This prevents agents from hiding test failures
     * by modifying existing tests instead of fixing production code.</p>
     */
    public boolean isProtectTestFiles() {
        return protectTestFiles;
    }

    /**
     * Sets whether to protect test files that exist on the base branch.
     *
     * @param protectTestFiles true to block staging of existing test/CI files
     */
    public void setProtectTestFiles(boolean protectTestFiles) {
        this.protectTestFiles = protectTestFiles;
    }

    /**
     * Returns the git user name for commits.
     */
    public String getGitUserName() {
        return gitUserName;
    }

    /**
     * Sets the git user name for commits made by this job.
     * When set, the name is passed via {@code git -c user.name=...}
     * on the commit command line.
     *
     * @param gitUserName the name to use in git commits
     */
    public void setGitUserName(String gitUserName) {
        this.gitUserName = gitUserName;
    }

    /**
     * Returns the git user email for commits.
     */
    public String getGitUserEmail() {
        return gitUserEmail;
    }

    /**
     * Sets the git user email for commits made by this job.
     * When set, the email is passed via {@code git -c user.email=...}
     * on the commit command line.
     *
     * @param gitUserEmail the email to use in git commits
     */
    public void setGitUserEmail(String gitUserEmail) {
        this.gitUserEmail = gitUserEmail;
    }

    /**
     * Adds additional patterns to exclude from commits.
     *
     * @param patterns glob patterns to exclude
     */
    public void addExcludedPatterns(String... patterns) {
        additionalExcludedPatterns.addAll(Arrays.asList(patterns));
    }

    /**
     * Returns the union of the base and additional excluded patterns.
     *
     * <p>This is the complete set of glob patterns that the staging guardrails
     * will use to reject files. It combines {@code excludedPatterns}
     * (seeded from {@link GitJobConfig#DEFAULT_EXCLUDED_PATTERNS}) with any
     * patterns added via {@link #addExcludedPatterns(String...)}.</p>
     *
     * @return an unmodifiable set containing all exclusion patterns
     */
    Set<String> getAllExcludedPatterns() {
        Set<String> all = new HashSet<>(excludedPatterns);
        all.addAll(additionalExcludedPatterns);
        return Collections.unmodifiableSet(all);
    }

    /**
     * Clears all default excluded patterns.
     * Use with caution - this removes safety guardrails.
     */
    public void clearDefaultExcludedPatterns() {
        excludedPatterns.clear();
    }

    /**
     * Returns the workstream URL for this job.
     * This URL serves as a prefix for controller interactions:
     * POST to the URL itself sends status events, appending
     * {@code /messages} sends messages.
     */
    public String getWorkstreamUrl() {
        return workstreamUrl;
    }

    /**
     * Sets the workstream URL for this job.
     *
     * <p>The URL follows the pattern
     * {@code http://controller/api/workstreams/{id}/jobs/{jobId}} for job-level
     * communication (messages go to the job's thread) or
     * {@code http://controller/api/workstreams/{id}} for workstream-level
     * communication (messages go to the channel).</p>
     *
     * @param workstreamUrl the controller URL for this job's workstream
     */
    public void setWorkstreamUrl(String workstreamUrl) {
        this.workstreamUrl = workstreamUrl;
    }

    // ==================== Results ====================

    /**
     * Returns the list of files that were staged.
     */
    public List<String> getStagedFiles() {
        return commitHandler != null ? commitHandler.getStagedFiles() : new ArrayList<>();
    }

    /**
     * Returns the list of files that were skipped (with reasons).
     */
    public List<String> getSkippedFiles() {
        return commitHandler != null ? commitHandler.getSkippedFiles() : new ArrayList<>();
    }

    /**
     * Returns the commit hash if a commit was made.
     */
    public String getCommitHash() {
        return commitHandler != null ? commitHandler.getCommitHash() : null;
    }

    /**
     * Returns the pull request URL if one was detected after push.
     */
    public String getPullRequestUrl() {
        return commitHandler != null ? commitHandler.getPullRequestUrl() : null;
    }

    /**
     * Returns whether git operations completed successfully.
     */
    public boolean isGitOperationsSuccessful() {
        return commitHandler != null && commitHandler.isSuccessful();
    }

    /**
     * Returns the original branch before any checkout occurred.
     */
    public String getOriginalBranch() {
        return originalBranch;
    }

    /**
     * Returns a {@link FileStager.GitOperations} adapter bound to this job's
     * working-directory {@link #gitOperations(String) GitOperations}, for use
     * by {@link FileStager#evaluateFiles} and the test-method-protection
     * analysis it delegates to.
     *
     * @return the adapter
     */
    FileStager.GitOperations asGitOperations() {
        return new GitManagedJobOperations(this);
    }

    /**
     * Returns a {@link FileStager.GitOperations} adapter bound to a specific
     * repository directory under this job's identity — the primary working
     * directory or a dependent checkout — so a dependent repository's base-branch
     * merge is staged through the same guardrails as the primary repository's.
     *
     * @param workingDirectory the repository directory to bind to
     * @return the adapter
     */
    FileStager.GitOperations asGitOperations(String workingDirectory) {
        return new GitManagedJobOperations(this, workingDirectory);
    }

    /**
     * Runs the same file-staging guardrails {@link GitCommitHandler} will
     * eventually use, against the working tree's current uncommitted
     * changes, without staging anything. This lets an enforcement rule react
     * to a guardrail verdict while the agent session can still respond to
     * it — see {@code StagingSkipRule} and {@link EnforceChangesRule}.
     *
     * <p>Not {@code final} so tests can stub the result without a real git
     * working tree, the same testability pattern
     * {@link #hasUncommittedChanges()} already uses.</p>
     *
     * @return the staging result today's changes would produce: which files
     *         would be staged, and which would be skipped and why
     */
    StagingResult previewStaging() {
        return GitCommitHandler.previewStaging(this);
    }

    /**
     * Returns whether this job committed anything, in the primary repository
     * or a dependent one; see {@link GitCommitHandler#hasAnyCommit()}.
     *
     * @return {@code true} when a commit was made in any repository
     */
    protected boolean hasPublishedCommit() {
        return commitHandler != null && commitHandler.hasAnyCommit();
    }

    /**
     * Returns the handler that ran this job's git operations, or {@code null}
     * when none did.
     *
     * @return the commit handler, or {@code null}
     */
    GitCommitHandler commitHandler() {
        return commitHandler;
    }

    /**
     * Returns this job's work-outcome view.
     *
     * <p>Exposed so callers ask it directly. It answers a growing family of
     * related questions — what was published, what was dropped, what may have
     * been lost — and giving each one a pass-through on this class spreads one
     * concern across two files and grows the larger of them every time the
     * family gains a member.</p>
     *
     * @return the outcome view; never {@code null}
     */
    JobWorkOutcome workOutcome() {
        return workOutcome;
    }

    /**
     * Returns the commit message the agent authored for its own changes, or
     * {@code null} when it authored none.
     *
     * <p>An authored message declares that the job has changes worth
     * describing, which is why {@link JobWorkOutcome#describeUnpublishedWork()} treats one
     * with no commit behind it as work that went missing. The base job has no
     * such protocol; {@link CodingAgentJob} reads {@code commit.txt}.</p>
     *
     * <p>A predicate rather than the text, because the text is not what the
     * question needs and asking for it loses the answer: a message that
     * exists but cannot be read comes back indistinguishable from one that
     * was never written, and the job then looks like it had nothing to
     * publish.</p>
     *
     * @return {@code true} when the agent authored a commit message
     */
    protected boolean hasAuthoredCommitMessage() {
        return false;
    }

    /**
     * Returns whether the primary repository or any dependent repository was
     * observed to hold uncommitted changes outside the standard exclusion set;
     * see {@link JobWorkOutcome#observedUncommittedChanges()}. A tree that
     * could not be read reads as clean here, which is what enforcement rules
     * deciding whether there is work to act on want.
     * Package-private so enforcement rules and test stubs can override it.
     *
     * @return {@code true} when uncommitted changes were observed anywhere
     */
    boolean hasUncommittedChanges() {
        return workOutcome.observedUncommittedChanges();
    }

    // ==================== Status Reporting ====================

    /**
     * POSTs a job status event as JSON to the {@link #workstreamUrl}.
     * Fire-and-forget: errors are logged but do not fail the job.
     *
     * @param event the event to report
     */
    private void postStatusEvent(JobCompletionEvent event) {
        if (workstreamUrl == null || workstreamUrl.isEmpty()) {
            return;
        }

        String baseUrl = resolveWorkstreamUrl();
        String json = event.toJson();

        log("Posting status event (" + event.getStatus() + ") to " + baseUrl);
        postJson(baseUrl, json);
    }

    /**
     * Resolves the workstream URL, replacing the {@code 0.0.0.0} placeholder
     * with the controller's actual address from {@code FLOWTREE_ROOT_HOST}.
     *
     * <p>Subclasses should use this method when passing the workstream URL
     * to external processes (e.g., environment variables for MCP tools).</p>
     *
     * @return the resolved URL, or the original URL if no resolution is needed
     */
    protected String resolveWorkstreamUrl() {
        return WorkspaceResolver.resolveWorkstreamUrl(workstreamUrl);
    }

    /**
     * POSTs a JSON string to the given URL.
     * Fire-and-forget: errors are logged but do not propagate.
     */
    protected void postJson(String url, String json) {
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(10000);
            conn.setDoOutput(true);

            try (OutputStream os = conn.getOutputStream()) {
                os.write(json.getBytes(StandardCharsets.UTF_8));
            }

            int responseCode = conn.getResponseCode();
            if (responseCode < 200 || responseCode >= 300) {
                warn("Post to " + url + " returned " + responseCode);
            }
        } catch (Exception e) {
            warn("Failed to POST to " + url + ": " + e.getMessage());
        }
    }

    // ==================== Git Utilities ====================

    /**
     * Returns a {@link GitOperations} that runs commands in
     * {@code workingDirectory} under this job's task id and git identity.
     * Every repository this job drives — its own working directory, each
     * dependent repository, a clone target — goes through an instance from
     * here, so all of them run git under the same identity. A new instance is
     * built per call, so it always reflects the job's current configuration.
     *
     * @param workingDirectory the directory to run commands in; {@code null}
     *                         uses the JVM's current working directory
     * @return git operations bound to the directory and this job's identity
     */
    GitOperations gitOperations(String workingDirectory) {
        GitOperations git = new GitOperations(workingDirectory, getTaskId());
        git.setGitUserName(getGitUserName());
        git.setGitUserEmail(getGitUserEmail());
        return git;
    }

    /**
     * Returns the short name of the currently checked-out branch.
     *
     * @return the current branch name (e.g. {@code "feature/my-work"})
     * @throws IOException if the git command fails to execute
     * @throws InterruptedException if the git command is interrupted
     */
    String getCurrentBranch() throws IOException, InterruptedException {
        return gitOperations(getWorkingDirectory()).getCurrentBranch();
    }

    /**
     * Describes where this job is running, for its first status message: the
     * machine's automatic labels (the terms a submitter would target it with
     * again) and the branch head it checked out (the commit its claims are
     * about). Best-effort — whichever parts can be determined are reported.
     *
     * @return e.g. {@code "platform=linux, hostname=halo at feature/x@abc1234"};
     *         empty when nothing can be determined
     */
    String describePlacement() {
        StringBuilder placement = new StringBuilder(AutomaticLabel.describeMachine());

        try {
            // Output is merged with stderr, so a failed rev-parse yields prose rather than a hash
            String head = executeGitWithOutput("rev-parse", "--short", "HEAD").trim();
            if (head.matches("[0-9a-f]{4,40}")) {
                if (placement.length() > 0) placement.append(" at ");
                if (getTargetBranch() != null) placement.append(getTargetBranch()).append('@');
                placement.append(head);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            log("Branch head unavailable for placement: " + e.getMessage());
        }

        return placement.toString();
    }

    /**
     * Returns whether the given branch exists locally or as a remote-tracking
     * ref under {@code origin/}.
     *
     * @param branch the branch name to check
     * @return true if the branch exists locally or at {@code origin/<branch>}
     * @throws IOException if a git command fails to execute
     * @throws InterruptedException if a git command is interrupted
     */
    boolean branchExists(String branch) throws IOException, InterruptedException {
        return gitOperations(getWorkingDirectory()).branchExists(branch);
    }

    /**
     * Checks out the target branch, creating it from {@code origin/<baseBranch>}
     * if it does not yet exist and {@link #createBranchIfMissing} is
     * {@code true}; see {@link GitOperations#checkoutBranch}.
     *
     * @return true if we are (or would be in dry-run mode) on the target branch
     * @throws IOException if a git command fails to execute
     * @throws InterruptedException if a git command is interrupted
     */
    boolean ensureOnTargetBranch() throws IOException, InterruptedException {
        return gitOperations(getWorkingDirectory()).checkoutBranch(
                targetBranch, "origin/" + baseBranch, createBranchIfMissing, dryRun);
    }

    /**
     * Returns the controller-signed operator grants this job carries. A job
     * that runs no agent is granted nothing, which keeps every harness-side
     * guardrail on; {@link CodingAgentJob} returns its own.
     *
     * @return the job's grants; never {@code null}
     */
    OperatorGrants operatorGrants() {
        return new OperatorGrants();
    }

    /**
     * Returns whether the per-job sensitive-file protections are active:
     * {@code true} unless an operator turned them off through this job's
     * {@link #operatorGrants()}.
     *
     * @return {@code true} when the protections are active (the default)
     */
    public boolean isSensitiveFileProtectionEnabled() {
        return operatorGrants().isSensitiveFileProtectionEnabled();
    }

    /**
     * Executes a git sub-command in the {@link #workingDirectory} and returns
     * its exit code. Delegates to {@link GitOperations#execute}.
     *
     * @param args git sub-command and its arguments (e.g. {@code "commit", "-m", "msg"})
     * @return the process exit code (0 on success)
     * @throws IOException if the process cannot be started
     * @throws InterruptedException if the calling thread is interrupted while waiting
     */
    int executeGit(String... args) throws IOException, InterruptedException {
        return gitOperations(getWorkingDirectory()).execute(args);
    }

    /**
     * Executes a git sub-command in the {@link #workingDirectory} and returns
     * its combined standard-output and standard-error as a string. Delegates
     * to {@link GitOperations#executeWithOutput}.
     *
     * <p>Unlike {@link #executeGit(String...)}, the exit code is not checked;
     * callers that need to detect failure should inspect the returned string
     * or use {@link #executeGit(String...)} instead.</p>
     *
     * @param args git sub-command and its arguments
     * @return the full output of the command
     * @throws IOException if the process cannot be started
     * @throws InterruptedException if the calling thread is interrupted while waiting
     */
    String executeGitWithOutput(String... args) throws IOException, InterruptedException {
        return gitOperations(getWorkingDirectory()).executeWithOutput(args);
    }

    /**
     * Executes an arbitrary command and returns its output. Used for
     * non-git commands like {@code gh}. Delegates to
     * {@link GitOperations#executeCommandWithOutput}.
     *
     * @param command the command and its arguments
     * @return the combined stdout and stderr of the command
     * @throws IOException if the process cannot be started
     * @throws InterruptedException if the calling thread is interrupted while waiting
     */
    String executeCommandWithOutput(String... command) throws IOException, InterruptedException {
        return gitOperations(getWorkingDirectory()).executeCommandWithOutput(command);
    }

    // ==================== Encoding ====================

    /**
     * Encodes a string as Base64 for safe embedding in the {@link #encode()} wire format.
     * Returns an empty string when the input is null so null fields are safely
     * round-tripped through the protocol.
     *
     * @param s the string to encode, or null
     * @return the Base64-encoded string, or {@code ""} if {@code s} is null
     */
    protected static String base64Encode(String s) {
        return s == null ? "" : Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Decodes a Base64-encoded string that was produced by {@link #base64Encode(String)}.
     * Returns null when the input is null or empty so that optional fields
     * remain null after deserialization.
     *
     * @param s the Base64-encoded string, or null/empty
     * @return the decoded string, or null if the input was null or empty
     */
    protected static String base64Decode(String s) {
        return s == null || s.isEmpty() ? null : new String(Base64.getDecoder().decode(s), StandardCharsets.UTF_8);
    }

    /**
     * Serializes this job to the FlowTree key-value wire format used to
     * transmit jobs between nodes.
     *
     * <p>The encoding is a {@code ::}-delimited string of {@code key:=value}
     * pairs prefixed with the fully-qualified class name. String values are
     * Base64-encoded to avoid delimiter collisions. The encoded form is
     * consumed by {@link #set(String, String)} on the receiving side.</p>
     *
     * <p>Only non-default values are emitted to keep the string compact.
     * Subclasses that add additional fields must override this method and
     * call {@code super.encode()} to include the base fields.</p>
     *
     * @return the encoded job string
     */
    @Override
    public String encode() {
        StringBuilder sb = new StringBuilder();
        sb.append(this.getClass().getName());
        GitManagedJobCodec.appendEncoded(sb, this);
        sb.append(encodeEnvironmentProperties());
        return sb.toString();
    }

    /**
     * Deserializes a single key-value pair from the FlowTree wire format,
     * populating the corresponding field on this job.
     *
     * <p>This method is called once per {@code key:=value} token produced by
     * {@link #encode()}. String values must be Base64-decoded with
     * {@link #base64Decode(String)} before use.  Keys that start with
     * {@code "req."} are interpreted as required-label entries.  Unrecognized
     * keys are forwarded to {@link #setEnvironmentProperty(String, String)}
     * so that environment configuration is also handled transparently.</p>
     *
     * @param key   the property key from the encoded string
     * @param value the property value (Base64-encoded for string fields)
     */
    @Override
    public void set(String key, String value) {
        if (!GitManagedJobCodec.applySetting(this, key, value)) {
            setEnvironmentProperty(key, value);
        }
    }
}
