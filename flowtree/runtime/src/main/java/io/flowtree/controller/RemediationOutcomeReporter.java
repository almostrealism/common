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

package io.flowtree.controller;

import io.flowtree.PrivateLinkDetector;
import io.flowtree.PrivateReferenceDetector;
import io.flowtree.git.RepositoryUrl;
import io.flowtree.github.CommitStatus;
import io.flowtree.github.GitHubProxyHandler;
import io.flowtree.github.PullRequest;
import io.flowtree.jobs.BlockReport;
import io.flowtree.jobs.JobCompletionEvent;
import io.flowtree.workstream.Workstream;
import org.almostrealism.io.ConsoleFeatures;

import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Records on a pull request that the automated remediation pass sent to it —
 * an auto-review, auto-resolve or conflict-resolution job — ended
 * {@link JobCompletionEvent.Status#BLOCKED BLOCKED},
 * {@link JobCompletionEvent.Status#FAILED FAILED} or
 * {@link JobCompletionEvent.Status#DEGRADED DEGRADED} without a commit, or that
 * settled the review loop while the test run that was to follow it could not be
 * started ({@link JobCompletionEvent#isSettledCiRefused()}).
 *
 * <p>Such a job pushes nothing, so no new CI run starts and nothing on the pull
 * request changes: its label kept saying an agent was at work. This reporter
 * closes that gap from the one component that learns how the job ended and
 * holds GitHub credentials. On the pull request's head commit it sets a failing
 * {@value #STATUS_CONTEXT} commit status whose description is the agent's
 * reason, which {@code tools/ci/pr-status-labels.py} (holding no controller
 * credentials) reads as {@code ci: needs attention}; and it posts the reason as
 * a pull request comment, so a person sees why without querying the
 * controller.</p>
 *
 * <p>The head is marked only while it is still the commit the pass was sent
 * for ({@link RemediationPass#isAbout}): a newer commit has its own pipeline,
 * and an old job's verdict must not be pinned on it.</p>
 *
 * <p>The comment and the status go to a repository that may be public, so the
 * agent's text is passed through {@link #publicText}: private links and session
 * ids ({@link PrivateLinkDetector}), private repository names and links
 * ({@link PrivateReferenceDetector}) and bare ids (job, workstream and memory
 * UUIDs) are removed. Should the write guard still refuse the status or the
 * comment, it is written again without the agent's text.</p>
 *
 * <p>The comment ends with a hidden marker ({@link #marker}) naming the head
 * and the outcome. The commit status is the labeller's first source, but a
 * controller whose GitHub token may comment and not set commit statuses (as
 * on the pull requests where this was found) leaves only the comment, so the
 * labeller reads the marker too and the label does not keep claiming an
 * agent is at work.</p>
 *
 * <p>Two verdicts get more than a report. An owner-action verdict
 * ({@link JobCompletionEvent#isBlockedOwnerAction()}) is reported as waiting on
 * the owner, naming the gate and paths and saying that the gate's remediation
 * is now held ({@link RemediationBudgetGuard}). An
 * {@link BlockReport#ALREADY_DONE already-done} verdict whose job pushed
 * nothing — the head already carries the fix — re-runs the failed jobs of the
 * head's newest failed run instead of leaving the pull request idle; the job
 * itself publishes the harness's merge of the base branch when it made one, so
 * that case never reaches here.</p>
 *
 * <p>The GitHub calls run on {@link #executor}, off the status-event request
 * that delivered the terminal event. Every failure is logged and dropped: the
 * report is best-effort and never affects the job's own record.</p>
 *
 * @author Michael Murray
 * @see JobLifecycleRecorder#recordTerminal
 */
public final class RemediationOutcomeReporter implements ConsoleFeatures {

    /** The commit-status context {@code pr-status-labels.py} reads the outcome from. */
    public static final String STATUS_CONTEXT = "remediation-outcome";

    /** The marker outcome of a pass that stopped with no agent at work: {@code ci: needs attention}. */
    static final String OUTCOME_STOPPED = "stopped";

    /** The marker outcome of an owner-action verdict: {@code ci: owner action}. */
    static final String OUTCOME_OWNER_ACTION = "owner-action";

    /** The marker outcome of an already-done verdict whose failed jobs were re-run. */
    static final String OUTCOME_RERUN = "rerun";

    /** The longest stretch of the agent's text quoted in a comment. */
    static final int MAX_QUOTED = 1500;

    /** A bare UUID: a job, workstream, task or memory id that is meaningless outside the controller. */
    private static final Pattern BARE_ID = Pattern.compile(
            "\\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\b");

    /** The GitHub client; also the source of the private-reference configuration. */
    private final GitHubProxyHandler github;

    /** Resolves a workstream id to its workstream (repository and branch). */
    private final Function<String, Workstream> workstreams;

    /** Runs the GitHub calls off the caller's thread. */
    private final Executor executor;

    /**
     * Creates a reporter that runs its GitHub calls on a single background thread.
     *
     * @param github      the GitHub client
     * @param workstreams resolves a workstream id to its workstream, {@code null}
     *                    when unknown
     */
    public RemediationOutcomeReporter(GitHubProxyHandler github,
                                      Function<String, Workstream> workstreams) {
        this(github, workstreams, Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "remediation-outcome");
            thread.setDaemon(true);
            return thread;
        }));
    }

    /**
     * Creates a reporter running its GitHub calls on {@code executor}.
     *
     * @param github      the GitHub client
     * @param workstreams resolves a workstream id to its workstream
     * @param executor    runs each report
     */
    public RemediationOutcomeReporter(GitHubProxyHandler github,
                                      Function<String, Workstream> workstreams,
                                      Executor executor) {
        this.github = github;
        this.workstreams = workstreams;
        this.executor = executor;
    }

    /**
     * Reports the terminal outcome of a remediation pass when the job stopped
     * without changing its branch ({@link JobCompletionEvent#isStoppedWithoutChange}),
     * or settled the loop but its test run could not be started
     * ({@link JobCompletionEvent#isSettledCiRefused()});
     * the GitHub calls run on the executor. A pass that pushed starts a new
     * pipeline run, which re-derives the pull request's state on its own.
     *
     * @param pass  the registered pass the event ends
     * @param event the terminal event
     */
    public void report(RemediationPass pass, JobCompletionEvent event) {
        if (pass == null || event == null) return;
        if (!event.isStoppedWithoutChange() && !event.isSettledCiRefused()) return;
        executor.execute(() -> {
            try {
                publish(pass, event);
            } catch (RuntimeException e) {
                warn("Could not report the outcome of remediation job " + pass.jobId()
                        + ": " + e.getMessage());
            }
        });
    }

    /**
     * Marks the pull request the pass worked on ({@link RemediationTarget}),
     * which may be a companion's: the failing status on its head commit, then
     * the comment.
     *
     * @param pass  the registered pass
     * @param event the reportable terminal event
     */
    private void publish(RemediationPass pass, JobCompletionEvent event) {
        RemediationTarget target = pass.target();
        Workstream workstream = workstreams.apply(target.workstreamId());
        if (workstream == null) return;
        String repoUrl = workstream.repositoryNamed(target.repoUrl());
        String ownerRepo = new RepositoryUrl(repoUrl).getGitHubSlug();
        String branch = workstream.getDefaultBranch();
        if (ownerRepo == null || branch == null) return;
        String token = github.resolveGithubToken(
                GitHubProxyHandler.extractOrgFromRepoUrl(repoUrl));
        if (token == null) return;
        PullRequest pr = github.findOpenPullRequest(ownerRepo, branch);
        if (pr == null || pr.headSha() == null) return;
        if (!pass.isAbout(pr.headSha())) {
            log("Remediation job " + pass.jobId() + " ended " + event.getStatus()
                    + " for a commit no longer at the head of " + branch + "; not reported");
            return;
        }
        String reason = publicText(ownerRepo, event.stopReason());
        String rerun = event.isBlockedAlreadyDone() ? github.rerunFailedJobs(ownerRepo, pr.headSha(), token) : null;
        if (rerun == null
                && !github.setCommitStatus(ownerRepo, pr.headSha(), status(event, reason), token)) {
            github.setCommitStatus(ownerRepo, pr.headSha(), status(event, null), token);
        }
        String marker = marker(pr.headSha(), event, rerun);
        if (!github.commentOnPullRequest(ownerRepo, pr.number(),
                comment(event, reason, ownerRepo, rerun) + marker, token)) {
            github.commentOnPullRequest(ownerRepo, pr.number(), comment(event, null, ownerRepo, rerun) + marker,
                    token);
        }
    }

    /**
     * Returns the hidden marker that ends the comment: the head the outcome is
     * about and what it means for the label ({@value #OUTCOME_OWNER_ACTION},
     * {@value #OUTCOME_RERUN} or {@value #OUTCOME_STOPPED}), and for an
     * owner-action verdict its gate. {@code tools/ci/pr-status-labels.py} reads
     * it ({@code MARKER_PATTERN} there), so the two must change together.
     *
     * @param head  the head commit the outcome is reported on
     * @param event the terminal event
     * @param rerun the run whose failed jobs were re-run, or {@code null}
     * @return the marker, with the blank line that separates it from the text
     */
    static String marker(String head, JobCompletionEvent event, String rerun) {
        String outcome = rerun != null ? OUTCOME_RERUN
                : event.isBlockedOwnerAction() ? OUTCOME_OWNER_ACTION : OUTCOME_STOPPED;
        String gate = event.isBlockedOwnerAction() && event.getBlockedGate() != null
                ? " gate=" + event.getBlockedGate().replaceAll("[^A-Za-z0-9_.-]", "-") : "";
        return "\n\n<!-- " + STATUS_CONTEXT + " head=" + head + " outcome=" + outcome + gate + " -->";
    }

    /**
     * Returns the failing {@value #STATUS_CONTEXT} status for the head commit.
     * Its description is the outcome followed by the agent's reason, or the
     * outcome alone when {@code reason} is {@code null} — the form retried when
     * the write guard refuses the first, so the head is still marked and the
     * labeller does not keep reporting an agent at work.
     *
     * @param event  the terminal event
     * @param reason the public form of the agent's reason, or {@code null} to
     *               leave it out
     * @return the commit status to set
     */
    CommitStatus status(JobCompletionEvent event, String reason) {
        String description = reason == null ? event.outcomeLabel()
                : event.outcomeLabel() + ": " + reason.replaceAll("\\s+", " ");
        return new CommitStatus(STATUS_CONTEXT, CommitStatus.FAILURE, description);
    }

    /**
     * Returns the comment that tells the pull request why the pass stopped, as
     * {@link #comment(JobCompletionEvent, String, String, String)} does for a
     * plain stop.
     *
     * @param event  the terminal event
     * @param reason the public form of the agent's reason, or {@code null} to
     *               leave it out
     * @return the comment body (Markdown)
     */
    String comment(JobCompletionEvent event, String reason) {
        return comment(event, reason, null, null);
    }

    /**
     * Returns the comment that tells the pull request why the pass stopped and
     * what happens next: for an owner-action verdict, that the gate waits on the
     * owner and its remediation is held; for an already-done verdict whose
     * failed jobs were re-run, which run; otherwise that no agent is at work.
     *
     * @param event     the terminal event
     * @param reason    the public form of the agent's reason, or {@code null} to
     *                  leave it out
     * @param ownerRepo the repository the comment is written to, for redacting
     *                  the verdict's gate and paths, or {@code null} to leave
     *                  them unredacted
     * @param rerun     the run whose failed jobs were re-run, or {@code null}
     * @return the comment body (Markdown)
     */
    String comment(JobCompletionEvent event, String reason, String ownerRepo, String rerun) {
        boolean owner = event.isBlockedOwnerAction();
        StringBuilder body = new StringBuilder();
        body.append(owner ? "**Owner action required on this pull request.**\n\n"
                : "**The automated remediation pass on this pull request ended without a commit.**\n\n");
        body.append("The job ended ").append(event.outcomeLabel()).append(".");
        if (reason != null) {
            String quoted = reason.length() > MAX_QUOTED
                    ? reason.substring(0, MAX_QUOTED) + "…" : reason;
            body.append(" The agent's reason:\n\n> ")
                    .append(quoted.replace("\n", "\n> "));
        }
        if (owner) {
            String gate = redact(ownerRepo, event.getBlockedGate());
            body.append("\n\nOnly the repository owner can clear `").append(gate).append("`. The verdict concerns ")
                    .append(String.join(", ", event.getBlockedPaths().stream()
                            .map(p -> "`" + redact(ownerRepo, p) + "`").toList()))
                    .append(". Further `").append(gate).append("` passes are held: a new commit does not send ")
                    .append("another agent unless it changes one of those paths or the gate passes, and an ")
                    .append("override or bypass for the gate, or `/flowtree review`, releases the hold. ")
                    .append("Remediation of any other failure is still dispatched. Until then the pull ")
                    .append("request reads `ci: owner action`.");
        } else if (rerun != null) {
            body.append("\n\nThe agent found the work already done, so the failed jobs of workflow run ")
                    .append(rerun).append(" were re-run on it instead of leaving the pull request idle.");
        } else {
            body.append("\n\nNo agent is working on this pull request now, so it reads ")
                    .append("`ci: needs attention`. A new commit starts the pipeline again.");
        }
        return body.toString();
    }

    /**
     * Returns {@code text} fit for {@code ownerRepo} ({@link #publicText}), or
     * unchanged when no repository is given.
     *
     * @param ownerRepo the repository the text is written to, or {@code null}
     * @param text      the agent's text, or {@code null}
     * @return the text; empty for {@code null}
     */
    private String redact(String ownerRepo, String text) {
        if (text == null) return "";
        return ownerRepo == null ? text : publicText(ownerRepo, text);
    }

    /**
     * Returns {@code text} as it may be written to {@code ownerRepo}: private
     * links and session ids, private repository names and links and, for a
     * repository that is not itself private, bare ids are removed.
     *
     * @param ownerRepo the repository the text is written to
     * @param text      the agent's text
     * @return the text fit for the repository
     */
    String publicText(String ownerRepo, String text) {
        PrivateReferenceDetector references = github.privateReferences();
        String redacted = references.redactFor(ownerRepo, PrivateLinkDetector.redact(text));
        if (references.isPrivateRepository(ownerRepo)) return redacted;
        return BARE_ID.matcher(redacted).replaceAll("(id removed)");
    }
}
