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
import io.flowtree.github.CommitStatus;
import io.flowtree.github.GitHubProxyHandler;
import io.flowtree.github.PullRequest;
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
     * Marks the pull request of the pass's workstream: the failing status on its
     * head commit, then the comment.
     *
     * @param pass  the registered pass
     * @param event the reportable terminal event
     */
    private void publish(RemediationPass pass, JobCompletionEvent event) {
        Workstream workstream = workstreams.apply(pass.workstreamId());
        if (workstream == null) return;
        String ownerRepo = GitHubProxyHandler.extractOwnerRepo(workstream.getRepoUrl());
        String branch = workstream.getDefaultBranch();
        if (ownerRepo == null || branch == null) return;
        String token = github.resolveGithubToken(
                GitHubProxyHandler.extractOrgFromRepoUrl(workstream.getRepoUrl()));
        if (token == null) return;
        PullRequest pr = github.findOpenPullRequest(ownerRepo, branch);
        if (pr == null || pr.headSha() == null) return;
        if (!pass.isAbout(pr.headSha())) {
            log("Remediation job " + pass.jobId() + " ended " + event.getStatus()
                    + " for a commit no longer at the head of " + branch + "; not reported");
            return;
        }
        String reason = publicText(ownerRepo, event.stopReason());
        if (!github.setCommitStatus(ownerRepo, pr.headSha(), status(event, reason), token)) {
            github.setCommitStatus(ownerRepo, pr.headSha(), status(event, null), token);
        }
        if (!github.commentOnPullRequest(ownerRepo, pr.number(), comment(event, reason), token)) {
            github.commentOnPullRequest(ownerRepo, pr.number(), comment(event, null), token);
        }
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
     * Returns the comment that tells the pull request why the pass stopped.
     *
     * @param event  the terminal event
     * @param reason the public form of the agent's reason, or {@code null} to
     *               leave it out
     * @return the comment body (Markdown)
     */
    String comment(JobCompletionEvent event, String reason) {
        StringBuilder body = new StringBuilder();
        body.append("**The automated remediation pass on this pull request ended without a commit.**\n\n");
        body.append("The job ended ").append(event.outcomeLabel()).append(".");
        if (reason != null) {
            String quoted = reason.length() > MAX_QUOTED
                    ? reason.substring(0, MAX_QUOTED) + "…" : reason;
            body.append(" The agent's reason:\n\n> ")
                    .append(quoted.replace("\n", "\n> "));
        }
        body.append("\n\nNo agent is working on this pull request now, so it reads ")
                .append("`ci: needs attention`. A new commit starts the pipeline again.");
        return body.toString();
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
