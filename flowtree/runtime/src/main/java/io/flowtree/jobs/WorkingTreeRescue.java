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
import org.almostrealism.io.ConsoleFeatures;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The last copy of a failed job's work: when a {@link GitManagedJob} ends in
 * failure after its work changed the working tree, the full tree is committed
 * and pushed to a {@code rescue/<jobId>} branch, so the work survives the job
 * and whatever the next job does to the checkout.
 *
 * <h2>What is preserved</h2>
 * <p>The rescue commit is the working tree as the job left it, built in a
 * temporary index so the job's own index and working tree are untouched. Its
 * first parent is {@code HEAD}; while a merge is in progress its second parent
 * is {@code MERGE_HEAD}, so a rescued merge resolution is itself a merge
 * commit, and accepting it is one fast-forward push of the rescue commit to
 * the target branch. The commit message is the agent's own (from
 * {@link GitManagedJob#getCommitMessage(String)}) followed by a note of the failure
 * and of every finding below.</p>
 *
 * <h2>What is withheld, and why rescue does not skip the protections</h2>
 * <p>A rescue branch is for a person to retrieve, not for merging unseen, so
 * a finding that would block a normal commit is attached to the rescue commit
 * as a note instead of blocking it: a test file the job's test lock rejects is
 * included and named. Content whose publication is itself the harm is never
 * pushed, whatever the job's configuration, and is left at the version a
 * clean merge would give it (see {@link MergeSides#cleanSource}), or at
 * {@code HEAD}:</p>
 * <ul>
 *   <li>CI configuration under the CI-file lock: a pushed branch runs the
 *       workflows its own tree defines, so a workflow the agent wrote would
 *       execute with the repository's secrets the moment the branch
 *       arrived;</li>
 *   <li>files matching the job's excluded patterns (credentials, keys, build
 *       output) and harness artifacts under {@link FlowtreeArtifacts#DIRECTORY};</li>
 *   <li>oversized and binary files.</li>
 * </ul>
 *
 * <h2>Every repository</h2>
 * <p>The primary repository and each dependent repository are rescued
 * independently, each to {@code rescue/<jobId>} in its own {@code origin}, so a
 * dependent repository's commit that could not be published is never left only
 * in a checkout the next job will reset. The failure message then names, for
 * each repository, where its work is and how to accept it, and for each
 * dependent repository also the state of its working branch and the next step
 * — which never includes a git command a person must run for the workstream to
 * continue: the next job starts from each dependent repository's
 * {@code origin} branch and keeps any local commit it moves past under
 * {@code refs/flowtree/replaced/} (see {@link GitRepositorySetup}). The
 * primary repository's working branch is not described that way, because the
 * next job does not keep its local tip under that ref.</p>
 *
 * <h2>When it runs</h2>
 * <p>Only for a job whose work changed something: the working-tree fingerprint
 * after the job differs from the one {@link #recordPreWorkState(WorkingTreeBaseline)} took
 * before {@link GitManagedJob#doWork()}, or {@code HEAD} moved because the job
 * committed locally and then failed to publish that commit. A job that fails
 * before its work starts, or whose work changed nothing, creates nothing. The one excluded
 * failure class is a tampering revert ({@link GitManagedJob#hasRevertedAgentWork()}):
 * the harness destroyed that work deliberately, and rescuing it would undo the
 * remedy. A job that does not push ({@link GitManagedJob#isPushToOrigin()}
 * off) or whose push fails gets a patch file beside its working directory
 * instead; in every case the commit is also kept locally under
 * {@code refs/rescue/<jobId>}.</p>
 *
 * @author Michael Murray
 * @see JobWorkOutcome
 */
class WorkingTreeRescue implements ConsoleFeatures {

    /** Prefix of the branch a rescued job's work is pushed to. */
    static final String BRANCH_PREFIX = "rescue/";

    /** Directory, beside the working directory, that holds rescue patches. */
    static final String PATCH_DIRECTORY = "flowtree-rescue";

    /**
     * The largest rescue patch sent to the controller on the completion event.
     * A larger one stays on the agent host only, so a pathological tree cannot
     * turn a status post into a bulk upload.
     */
    static final long MAX_TRANSPORTED_PATCH_BYTES = 4L * 1024 * 1024;

    /** The job whose work this preserves. */
    private final GitManagedJob job;

    /** The repositories' state when the job's work started, or {@code null} until it starts. */
    private WorkingTreeBaseline preWork;

    /**
     * Where the work was preserved — the primary repository's rescue when it had
     * one, otherwise the first dependent repository's — or {@code null} when
     * nothing was rescued.
     */
    private String location;

    /** How a person retrieves and accepts the rescued work, or {@code null}. */
    private String instructions;

    /** The rescue patch, Base64-encoded, when the work was saved as one small enough to send; else {@code null}. */
    private String patchContent;

    /**
     * Creates the rescue for {@code job}.
     *
     * @param job the job whose work this preserves
     */
    WorkingTreeRescue(GitManagedJob job) {
        this.job = job;
    }

    /**
     * Records the state the job's work starts from, so that
     * {@link #preserve(String)} can tell work the job produced from state the
     * harness set up (an in-progress merge, for instance).
     *
     * @param baseline the job's repositories as the work found them
     */
    void recordPreWorkState(WorkingTreeBaseline baseline) {
        preWork = baseline;
    }

    /**
     * Returns where the work was preserved.
     *
     * @return the rescue branch or patch path, or {@code null} when nothing was rescued
     */
    String getLocation() {
        return location;
    }

    /**
     * Adds the rescue location and instructions to a failure event; does
     * nothing when nothing was rescued.
     *
     * @param event the job's completion event
     */
    void describe(JobCompletionEvent event) {
        if (location != null) {
            event.withRescue(location, instructions);
            event.withRescuePatch(patchContent);
        }
    }

    /**
     * Preserves the job's work, if it produced any, in every repository whose
     * tree or {@code HEAD} the work changed; see the class documentation for
     * when that is. Never throws: a rescue that cannot be made is logged, and
     * the job's own failure is what gets reported.
     *
     * @param failure a description of how the job failed, for the commit message
     */
    void preserve(String failure) {
        if (!isEligible()) return;
        List<String> repositories = new ArrayList<>();
        repositories.add(job.getWorkingDirectory());
        repositories.addAll(job.getDependentRepoPaths());
        List<String> described = new ArrayList<>();
        for (String repoPath : repositories) {
            if (!preWork.changed(repoPath)) continue;
            try {
                described.add(rescue(repoPath, failure));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                warn("Rescue of " + repoPath + " was interrupted");
                return;
            } catch (IOException | RuntimeException e) {
                warn("Could not rescue " + repoPath + ": " + e.getMessage(), e);
                described.add(describeUnrescued(repoPath, e.getMessage()));
            }
        }
        if (!described.isEmpty() && repositories.size() > 1) {
            instructions = "No git step by a person is needed for the next job on this workstream:"
                    + " it starts from each repository's origin branch, and any local commit it"
                    + " moves past in a dependent repository stays under refs/flowtree/replaced/."
                    + " This job's unpublished work, per repository:\n- " + String.join("\n- ", described);
        } else if (!described.isEmpty()) {
            instructions = described.get(0);
        }
    }

    /**
     * Describes a repository whose work could not be rescued. Its work stays
     * in that checkout. Only for a dependent repository does the description
     * say the next job keeps the local tip under {@code refs/flowtree/replaced/}:
     * {@link GitRepositorySetup} records a moved-past tip there only for
     * dependent repositories, so the claim would be false for the primary one.
     *
     * @param repoPath the repository's working directory
     * @param reason   why the rescue failed
     * @return the sentence for the failure message
     */
    String describeUnrescued(String repoPath, String reason) {
        boolean primary = repoPath.equals(job.getWorkingDirectory());
        return repoPath + ": its work could not be rescued (" + reason + "); it remains in that checkout"
                + (primary ? "." : " until the next job moves its branch, which keeps the local tip"
                        + " under refs/flowtree/replaced/.");
    }

    /**
     * Returns whether this job's work is eligible for rescue at all: it
     * publishes to a branch, its work started, and the harness did not revert
     * that work as tampering. Which repositories are rescued is decided per
     * repository by whether the work changed it.
     *
     * @return {@code true} when the job's repositories may be rescued
     */
    private boolean isEligible() {
        if (preWork == null || job.getTargetBranch() == null || job.getTargetBranch().isEmpty()
                || job.getWorkingDirectory() == null || job.getTaskId() == null
                || !job.performsGitOperations() || job.isDryRun()) {
            return false;
        }
        if (job.hasRevertedAgentWork()) {
            log("Not rescuing: the job's changes were reverted as git tampering");
            return false;
        }
        return true;
    }

    /**
     * Builds the rescue commit of one repository, keeps it under
     * {@code refs/rescue/<jobId>}, and publishes it: pushed when the job
     * pushes, otherwise (or when the push fails) as a patch file.
     *
     * @param workDir the repository's working directory
     * @param failure how the job failed
     * @return where the repository's work is, its working branch's state, and the next step
     * @throws IOException if git cannot be run or a file cannot be written
     * @throws InterruptedException if a git command is interrupted
     */
    private String rescue(String workDir, String failure) throws IOException, InterruptedException {
        GitOperations git = job.gitOperations(workDir);
        String head = git.executeForResult("rev-parse", "--verify", "HEAD").requireSuccess().output().trim();
        GitOperations.Result merging = git.executeForResult("rev-parse", "--verify", "--quiet", "MERGE_HEAD");
        String mergeHead = merging.succeeded() ? merging.output().trim() : null;

        Path index = Files.createTempFile("flowtree-rescue", ".index");
        Path message = Files.createTempFile("flowtree-rescue", ".msg");
        try {
            Files.delete(index);
            GitOperations staging = job.gitOperations(workDir);
            staging.setEnvironmentVariable("GIT_INDEX_FILE", index.toAbsolutePath().toString());
            staging.executeForResult("read-tree", "HEAD").requireSuccess();

            List<String> notes = new ArrayList<>();
            stageWorkingTree(workDir, staging, mergeHead, notes);

            String tree = staging.executeForResult("write-tree").requireSuccess().output().trim();
            Files.writeString(message, commitMessage(workDir, failure, mergeHead, notes),
                    StandardCharsets.UTF_8);
            List<String> commitArgs = new ArrayList<>(List.of("commit-tree", tree, "-p", head));
            if (mergeHead != null) {
                commitArgs.addAll(List.of("-p", mergeHead));
            }
            commitArgs.addAll(List.of("-F", message.toAbsolutePath().toString()));
            String commit = git.executeForResult(commitArgs.toArray(new String[0]))
                    .requireSuccess().output().trim();
            git.executeForResult("update-ref", "refs/rescue/" + job.getTaskId(), commit);
            return publish(workDir, git, commit, mergeHead != null);
        } finally {
            Files.deleteIfExists(index);
            Files.deleteIfExists(message);
        }
    }

    /**
     * Stages, in the rescue index, every working-tree change that may be
     * published, and leaves every withheld path at the version a clean merge
     * would give it (or at {@code HEAD}), recording a note for each withheld
     * path and for each path the job's own guardrails would reject.
     *
     * @param repoPath  the repository's working directory
     * @param staging   git operations bound to the rescue index
     * @param mergeHead the commit being merged, or {@code null} outside a merge
     * @param notes     receives one note per finding
     * @throws IOException if git cannot be run
     * @throws InterruptedException if a git command is interrupted
     */
    private void stageWorkingTree(String repoPath, GitOperations staging, String mergeHead,
                                  List<String> notes) throws IOException, InterruptedException {
        List<String> changed = new ArrayList<>();
        for (String path : GitOperations.requireChangedFiles(repoPath)) {
            if (!GitOperations.isExcludedPath(path)) changed.add(path);
        }
        File workDir = new File(repoPath);
        FileStager stager = new FileStager();
        FileStager.GitOperations repoOps = job.asGitOperations(repoPath);
        String harnessMerge = harnessMergeParent(repoPath);
        StagingResult publishable = stager.evaluateFiles(changed, publicationConfig(harnessMerge),
                workDir, repoOps);
        StagingResult guarded = stager.evaluateFiles(changed,
                FileStagingConfig.forJob(job, harnessMerge), workDir, repoOps);

        Set<String> included = new LinkedHashSet<>();
        for (String path : publishable.getStagedFiles()) {
            if (FlowtreeArtifacts.isExcludedFromCommit(path, FlowtreeArtifacts.COMMIT_WHITELIST)) {
                notes.add("withheld " + path + " (flowtree artifact)");
            } else {
                included.add(path);
            }
        }
        for (String entry : publishable.getSkippedFiles()) {
            notes.add("withheld " + entry);
        }
        for (String entry : guarded.getSkippedFiles()) {
            if (included.stream().anyMatch(path -> entry.startsWith(path + " ("))) {
                notes.add("included, though the job's guardrails reject it: " + entry);
            }
        }

        Set<String> withheld = new LinkedHashSet<>(changed);
        withheld.removeAll(included);
        for (String path : included) {
            staging.stage(path).requireSuccess();
        }
        if (mergeHead != null && !withheld.isEmpty()) {
            restoreWithheld(repoOps, harnessMerge, staging, mergeHead, withheld, notes);
        }
    }

    /**
     * Returns the base-branch commit the harness merged into {@code repoPath}
     * and left in progress, when it is the primary repository; a dependent
     * repository's in-progress merge is not trusted by the rescue, so its
     * withheld paths stay at the target branch's version with a note.
     *
     * @param repoPath the repository's working directory
     * @return the trusted merge parent, or {@code null}
     */
    private String harnessMergeParent(String repoPath) {
        return repoPath.equals(job.getWorkingDirectory()) ? job.getHarnessMergeParent() : null;
    }

    /**
     * Puts each withheld path, in a merge rescue, at the version a clean merge
     * would give it: the merged commit's version for a path only it changed.
     * The rescue index already holds {@code HEAD}'s version of everything
     * else; a path both sides changed keeps it, with a note, since the agent's
     * resolution of it is what was withheld.
     *
     * @param repoOps      git operations bound to the repository
     * @param harnessMerge the merge parent the harness recorded there, or {@code null}
     * @param staging      git operations bound to the rescue index
     * @param mergeHead    the commit being merged
     * @param withheld     the withheld paths
     * @param notes        receives a note for each path left at {@code HEAD}
     * @throws IOException if git cannot be run
     * @throws InterruptedException if a git command is interrupted
     */
    private void restoreWithheld(FileStager.GitOperations repoOps, String harnessMerge,
                                 GitOperations staging, String mergeHead, Set<String> withheld,
                                 List<String> notes) throws IOException, InterruptedException {
        boolean trusted = FileStager.trustedMergeParent(
                FileStagingConfig.forJob(job, harnessMerge), repoOps) != null;
        MergeSides sides = MergeSides.of(repoOps, mergeHead, trusted);
        for (String path : withheld) {
            String source = sides.cleanSource(path);
            if (mergeHead.equals(source)) {
                staging.executeForResult("reset", "-q", mergeHead, "--", path).requireSuccess();
            } else if (source == null) {
                notes.add(path + " is at " + job.getTargetBranch() + "'s version: both sides changed"
                        + " it and the agent's resolution was withheld, so review it before accepting");
            }
        }
    }

    /**
     * Returns the guardrails that decide what a rescue may publish: the job's
     * excluded patterns, size limit and merge parent, the CI-file lock always
     * on, and the test lock off (a test-lock finding is a note, not a reason
     * to withhold).
     *
     * @param harnessMerge the merge parent the harness recorded in the repository, or {@code null}
     * @return the publication guardrails
     */
    private FileStagingConfig publicationConfig(String harnessMerge) {
        return FileStagingConfig.builder()
                .excludedPatterns(job.getAllExcludedPatterns())
                .protectCiFiles(true)
                .protectTestFiles(false)
                .baseBranch(job.getBaseBranch())
                .maxFileSizeBytes(job.getMaxFileSizeBytes())
                .mergeParent(harnessMerge)
                .build();
    }

    /**
     * Builds the rescue commit's message: the agent's own message, when it
     * can be read, followed by the failure, the validation refusal that failed
     * the job (its rule, refused paths and message) when there was one, and the
     * findings.
     *
     * @param repoPath  the repository's working directory
     * @param failure   how the job failed
     * @param mergeHead the commit being merged, or {@code null}
     * @param notes     the findings
     * @return the commit message
     */
    private String commitMessage(String repoPath, String failure, String mergeHead, List<String> notes) {
        String agentMessage;
        try {
            agentMessage = OperatorGrants.stripGrantTrailers(
                    job.getCommitMessage(repoPath)).trim();
        } catch (RuntimeException e) {
            agentMessage = "";
        }
        StringBuilder text = new StringBuilder(agentMessage.isEmpty()
                ? "Work rescued from failed job " + job.getTaskId() : agentMessage);
        text.append("\n\nRescued by the harness after job ").append(job.getTaskId())
                .append(" failed").append(failure == null ? "." : ": " + failure.lines().findFirst().orElse(""))
                .append("\nThis is the job's whole working tree");
        if (mergeHead != null) {
            text.append(", including its unfinished merge of ")
                    .append(TestMethodProtection.shortSha(mergeHead));
        }
        text.append(". Nothing reviewed or committed it.");
        ValidationRefusal refusal = job.workOutcome().refusal();
        if (refusal != null) {
            text.append("\n\nChange validation refused this work. ").append(refusal.describe());
        }
        for (String note : notes) {
            text.append("\n- ").append(note);
        }
        return text.append('\n').toString();
    }

    /**
     * Publishes the rescue commit: pushes it to {@code rescue/<jobId>} when
     * the job pushes, and otherwise, or when the push fails, writes it as a
     * patch beside the working directory.
     *
     * <p>The patch is written by git itself, with {@code git diff --output},
     * so its exact bytes survive: reading the diff back through the process
     * output would normalise line endings (the reader joins lines with
     * {@code \n}) and could fold a git warning on stderr into the patch,
     * either of which can leave a patch that does not apply.</p>
     *
     * <p>The patch is a diff from the pre-work {@code HEAD} (see
     * {@link #recordPreWorkState(WorkingTreeBaseline)}), not the current one. When the job
     * committed its work locally and only the push failed, {@code HEAD} is
     * already that unpublished commit and the rescue commit shares its tree, so
     * a diff against the current {@code HEAD} would be empty and recover
     * nothing; the pre-work {@code HEAD} is the last published commit a person
     * can apply the patch onto. It falls back to {@code HEAD} only when the
     * pre-work head could not be read.</p>
     *
     * <p>Only the primary repository's patch travels to the controller; a
     * dependent repository's stays on the agent host, named after the job and
     * the repository. Only a dependent repository's description carries its
     * working branch's state and next step ({@link #branchState}); see the
     * class documentation.</p>
     *
     * @param workDir the repository's working directory
     * @param git     git operations for the working tree
     * @param commit  the rescue commit
     * @param isMerge whether the commit records a merge
     * @return where the repository's work is, and for a dependent repository its working
     *         branch's state and the next step
     * @throws IOException if the patch cannot be written
     * @throws InterruptedException if a git command is interrupted
     */
    private String publish(String workDir, GitOperations git, String commit, boolean isMerge)
            throws IOException, InterruptedException {
        boolean primary = workDir.equals(job.getWorkingDirectory());
        String target = job.getTargetBranch();
        String branch = BRANCH_PREFIX + job.getTaskId();
        String sha = TestMethodProtection.shortSha(commit);
        String state = primary ? "" : " " + branchState(git, commit);
        String prefix = primary ? "" : workDir + ": ";
        if (job.isPushToOrigin()) {
            GitOperations.Result push = git.executeForResult(
                    "push", "--force", "origin", commit + ":refs/heads/" + branch);
            if (push.succeeded()) {
                if (location == null) location = branch;
                log("Rescued " + workDir + " to " + branch + " at " + sha);
                String accept = "`git" + (primary ? "" : " -C " + workDir) + " push origin " + branch
                        + ":" + target + "`";
                return prefix + "The job's work" + (isMerge ? ", merge resolution included," : "")
                        + " was pushed to " + branch + " (commit " + sha + ") in "
                        + (primary ? "the repository's origin" : "that repository's origin") + "."
                        + state + " Inspect it with `git fetch origin " + branch
                        + "`; accept it with " + accept + ", a fast-forward while " + target
                        + " has not moved. Its commit message lists what was withheld and what the"
                        + " job's guardrails would reject.";
            }
            warn("Could not push the rescue commit of " + workDir + ": " + push.describe());
        }
        String name = primary ? job.getTaskId() : job.getTaskId() + "-" + new File(workDir).getName();
        File patch = new File(new File(job.getWorkingDirectory()).getAbsoluteFile().getParentFile(),
                PATCH_DIRECTORY + File.separator + name + ".patch");
        Files.createDirectories(patch.getParentFile().toPath());
        // git writes the file itself so its exact bytes survive; see the javadoc.
        String preWorkHead = preWork.headOf(workDir);
        String patchBase = preWorkHead != null ? preWorkHead : "HEAD";
        git.executeForResult("diff", "--binary", "--output=" + patch.getAbsolutePath(),
                patchBase, commit).requireSuccess();
        if (location == null) location = patch.getAbsolutePath();
        long size = Files.size(patch.toPath());
        String transported = null;
        if (primary) {
            patchContent = size <= MAX_TRANSPORTED_PATCH_BYTES
                    ? Base64.getEncoder().encodeToString(Files.readAllBytes(patch.toPath())) : null;
            transported = patchContent != null
                    ? " A copy travels with this job's record; the controller serves it at "
                            + JobCompletionEvent.rescuePatchPath(job.getTaskId()) + "."
                    : " The patch is " + size + " bytes, too large to send to the controller.";
        }
        log("Rescued " + workDir + " to " + patch.getAbsolutePath());
        return prefix + "The job's work could not be pushed, so it was saved on the agent host as "
                + patch.getAbsolutePath() + " (a patch against " + target + ") and as the local ref"
                + " refs/rescue/" + job.getTaskId() + " (commit " + sha + ") in " + workDir + "."
                + (primary ? transported : state);
    }

    /**
     * Describes the working branch of a repository as the failed job left it:
     * where {@code origin} has it, where the checkout's {@code HEAD} is, how
     * many local commits {@code origin} lacks, whether a merge is in progress,
     * and whether accepting the rescue commit would be a fast-forward.
     *
     * @param git    git operations for the repository
     * @param commit the rescue commit
     * @return a sentence describing the branch
     * @throws IOException if git cannot be run
     * @throws InterruptedException if a git command is interrupted
     */
    private String branchState(GitOperations git, String commit) throws IOException, InterruptedException {
        String target = job.getTargetBranch();
        String remote = "origin/" + target;
        GitOperations.Result remoteHead = git.executeForResult("rev-parse", "--verify", "--quiet", remote);
        String head = git.executeForResult("rev-parse", "--short", "HEAD").output().trim();
        boolean merging = git.executeForResult("rev-parse", "--verify", "--quiet", "MERGE_HEAD").succeeded();
        StringBuilder text = new StringBuilder("Working branch " + target + ": ");
        if (remoteHead.succeeded()) {
            String unpublished = git.executeForResult("rev-list", "--count", remote + "..HEAD")
                    .output().trim();
            boolean fastForward = git.executeForResult("merge-base", "--is-ancestor",
                    remote, commit).succeeded();
            text.append(remote).append(" is at ")
                    .append(TestMethodProtection.shortSha(remoteHead.output().trim()))
                    .append(", the checkout's HEAD is at ").append(head).append(" with ")
                    .append(unpublished).append(" local commit(s) not on origin")
                    .append(merging ? " and a merge in progress" : "")
                    .append("; accepting the rescue is ").append(fastForward ? "" : "not ")
                    .append("a fast-forward of ").append(remote).append('.');
        } else {
            text.append("origin has no such branch; the checkout's HEAD is at ").append(head)
                    .append(merging ? " with a merge in progress." : ".");
        }
        return text.append(" Next step: none is needed for the workstream; the next job starts from ")
                .append(remote).append(" and keeps this checkout's tip under refs/flowtree/replaced/.")
                .toString();
    }

    @Override
    public String formatMessage(String msg) {
        return job.formatMessage(msg);
    }
}
