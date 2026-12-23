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

package io.flowtree.slack;

import io.flowtree.controller.JobStatsStore;
import io.flowtree.jobs.CiPromptScript;
import io.flowtree.workstream.Workstream;
import org.almostrealism.io.ConsoleFeatures;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * The registry of {@link StandardJob} templates that {@code /flowtree} exposes
 * as subcommands, keyed by subcommand name. The slash-command dispatcher looks
 * a subcommand up here rather than hard-coding one branch per prompt, so a new
 * standard job (an auto-resolve {@code fix-ci}, a docs review) is one
 * {@link #register} call with its CI builder script.
 *
 * <p>{@link #standard(Path, Executor)} registers the jobs available today:</p>
 * <ul>
 *   <li>{@value #REVIEW} — CI's general review ({@code build-review-prompt.sh}),
 *       extended to cover the review threads on the branch's pull request and on
 *       its companion pull requests in dependent repositories. It is recorded as a
 *       remediation pass, but being a person's request it is never refused by the
 *       per-PR remediation cap: it resets the count, so auto-dispatch resumes.</li>
 * </ul>
 *
 * <p>Submissions are handed to an {@link Executor} ({@link #submit}) rather
 * than run on the caller's thread. The slash-command handler is called on the
 * thread that must acknowledge the command to Slack within three seconds, and
 * a submission renders a prompt with a shell builder, looks up a pull request
 * and runs the submit-time guards, any of which can take longer.</p>
 *
 * <p>A workstream is reserved before its request is handed to the executor
 * and released when the submission finishes; a second request for a reserved
 * workstream is refused at once instead of queued. The reservation is what
 * makes a workstream's one-job-in-flight check and the submission that records
 * the new job one critical section across standard-job requests: no two of them
 * for the same workstream ever run together, whatever executor runs them. It
 * also bounds the executor's work to one request per workstream however many
 * arrive. Requests for different workstreams need no ordering between them, so
 * the production executor ({@link #daemonSubmitter()}) runs them in parallel and
 * a slow prompt build for one workstream never delays another's reply.
 * Submissions from every source, standard-job requests included, also pass the
 * submission path's own branch gate, which refuses a second job on a branch
 * atomically whatever its source.</p>
 *
 * @author Michael Murray
 * @see StandardJob
 */
public final class StandardJobs implements ConsoleFeatures {

    /** The subcommand that submits CI's general review. */
    public static final String REVIEW = "review";

    /**
     * The job description of a requested review. It differs from CI's
     * ("Review branch changes") so the remediation repeat check, which compares
     * passes of the same kind, does not read a requested review as a repeat of
     * CI's pass on the same commit.
     */
    public static final String REVIEW_DESCRIPTION = "Review branch changes (/flowtree review)";

    /**
     * Placed before the review prompt. CI's template opens by saying no quality
     * gate reported a finding, which holds for CI's dispatch but not necessarily
     * for a review a person requests.
     */
    static final String REVIEW_PREFACE = "This review was requested by a person with `/flowtree "
            + REVIEW + "`, not dispatched by CI, so the opening statement about the quality gates "
            + "describes CI's usual dispatch and may not hold for this commit. Treat any gate "
            + "failure you find as a finding.";

    /** Placed after the review prompt: the review threads a person asking for a review means. */
    static final String REVIEW_THREADS = "## Every unresolved review thread\n\n"
            + "A person asks for this review once they have finished reviewing, so the review "
            + "threads are the core of it. Read every unresolved review thread on this branch's "
            + "pull request AND on its companion pull requests in dependent repositories "
            + "(github_pr_review_comments called without org/repo returns them all, each "
            + "labelled by repo). Address each one in the code, or explain why it should not "
            + "change, and reply on each thread whose author the policy above says is safe to "
            + "answer. Do not conclude that nothing needs to change while any of those review "
            + "threads is unaddressed.";

    /** The registered templates, in help-text order. */
    private final Map<String, StandardJob> jobs = new LinkedHashMap<>();

    /** Runs each submission and its reply, off the slash-command acknowledgement thread. */
    private final Executor submitter;

    /**
     * The workstreams with a submission handed to {@link #submitter} that has
     * not finished. At most one request per workstream waits on the submitter,
     * so the submitter's queue is bounded by the number of workstreams.
     */
    private final Set<String> pending = ConcurrentHashMap.newKeySet();

    /**
     * Creates an empty registry.
     *
     * @param submitter runs each submission; {@link #daemonSubmitter()} in production
     */
    public StandardJobs(Executor submitter) {
        this.submitter = submitter;
    }

    /**
     * Returns an executor that runs each submission on a daemon thread of its
     * own, reusing idle threads, so a slow submission for one workstream does
     * not hold up another's and a pending submission never blocks JVM shutdown.
     * Its thread count is bounded by the number of workstreams, since
     * {@link #submit} hands at most one request per workstream to it. No thread
     * is started until the first submission.
     *
     * @return the executor
     */
    public static Executor daemonSubmitter() {
        return Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "flowtree-standard-job-submit");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * Returns the registry of today's standard jobs, rendering their prompts
     * with the CI builders in {@code promptDirectory}.
     *
     * @param promptDirectory the CI prompt directory (see {@link CiPromptScript#defaultDirectory()})
     * @param submitter       runs each submission; {@link #daemonSubmitter()} in production
     * @return the registry
     */
    public static StandardJobs standard(Path promptDirectory, Executor submitter) {
        StandardJobs registry = new StandardJobs(submitter);
        registry.register(new StandardJob(REVIEW,
                "Submit CI's review of this branch, covering every unresolved review thread on its "
                        + "pull requests; extra text is appended to the prompt. Works even when the "
                        + "remediation cap has paused auto-dispatch, and resumes it",
                REVIEW_DESCRIPTION, new CiPromptScript(promptDirectory, "build-review-prompt.sh"),
                true, REVIEW_PREFACE, REVIEW_THREADS));
        return registry;
    }

    /**
     * Registers a template under its name, replacing any registered under the same name.
     *
     * @param job the template
     */
    public void register(StandardJob job) {
        jobs.put(job.getName().toLowerCase(Locale.ROOT), job);
    }

    /**
     * Returns the template registered under a subcommand name.
     *
     * @param name the subcommand, in any case
     * @return the template, or {@code null} when none is registered under it
     */
    public StandardJob get(String name) {
        return name == null ? null : jobs.get(name.toLowerCase(Locale.ROOT));
    }

    /**
     * Submits a standard job on this registry's submitter and sends the
     * outcome to the requester when it is known. Returns at once, so the
     * caller can acknowledge the slash command before the submission runs.
     *
     * @param job          the template to submit
     * @param workstream   the invoking channel's workstream
     * @param instructions extra instructions to append to the prompt, or {@code null}
     * @param path         the controller's submission path, or {@code null} when not wired
     * @param stats        the job statistics used to find in-flight jobs, or {@code null}
     * @param notifier     the workstream's notifier, used to link the job thread
     * @param responder    receives the reply (see {@link StandardJob#submit})
     */
    public void submit(StandardJob job, Workstream workstream, String instructions,
                       StandardJob.SubmissionPath path, JobStatsStore stats, SlackNotifier notifier,
                       SlackListener.SlashCommandResponder responder) {
        String workstreamId = workstream.getWorkstreamId();
        if (!pending.add(workstreamId)) {
            respond(job, responder, ":hourglass_flowing_sand: `/flowtree " + job.getName()
                    + "` was not submitted: a standard-job request for this workstream is already "
                    + "being submitted, and its reply will follow.");
            return;
        }

        try {
            submitter.execute(() -> {
                String reply;
                try {
                    reply = job.submit(workstream, instructions, path, stats, notifier);
                } catch (RuntimeException e) {
                    warn("Standard job " + job.getName() + " for " + workstreamId
                            + " failed: " + e.getMessage());
                    reply = ":x: `/flowtree " + job.getName() + "` failed: " + e.getMessage();
                } finally {
                    pending.remove(workstreamId);
                }
                respond(job, responder, reply);
            });
        } catch (RuntimeException e) {
            pending.remove(workstreamId);
            throw e;
        }
    }

    /**
     * Sends a reply to the requester of a standard job, logging rather than
     * propagating a failure to deliver it.
     *
     * @param job       the template the reply concerns
     * @param responder receives the reply
     * @param reply     the reply text
     */
    private void respond(StandardJob job, SlackListener.SlashCommandResponder responder, String reply) {
        try {
            responder.respond(reply);
        } catch (IOException e) {
            warn("Could not reply to /flowtree " + job.getName() + ": " + e.getMessage());
        }
    }

    /**
     * Returns the help-text lines for every registered template, one per line.
     *
     * @return the usage lines, each ending in a newline
     */
    public String usage() {
        StringBuilder sb = new StringBuilder();
        for (StandardJob job : jobs.values()) {
            sb.append(job.usage()).append('\n');
        }
        return sb.toString();
    }
}
