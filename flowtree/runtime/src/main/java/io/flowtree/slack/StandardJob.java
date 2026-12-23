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

import io.flowtree.JsonFieldExtractor;
import io.flowtree.controller.ActiveJob;
import io.flowtree.controller.JobStateUnavailableException;
import io.flowtree.controller.JobStatsStore;
import io.flowtree.controller.PendingJob;
import io.flowtree.jobs.CiPromptScript;
import io.flowtree.workstream.Workstream;
import org.almostrealism.io.ConsoleFeatures;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A named job template that a {@code /flowtree <name> [instructions]} command
 * submits for the invoking channel's workstream: one of the standard jobs CI
 * also dispatches, such as the general review, whose prompt is rendered by the
 * same CI prompt builder ({@link CiPromptScript}) so a person can run it by hand
 * when CI did not.
 *
 * <p>A standard job is submitted through the controller's ordinary submission
 * path ({@link SubmissionPath}, the in-process form of {@code POST /api/submit}),
 * so the test-execution limits and the git-identity and no-agents checks apply
 * to it exactly as to a CI submission. The per-PR remediation cap does not:
 * the command is a person's act, so the controller never refuses it at the cap
 * and instead resets the count, as a person's commit does, so auto-dispatch
 * resumes after it. Before
 * submitting, it also refuses while the workstream already has a job in flight
 * (running or still waiting for a worker), since two jobs on one branch
 * produce overlapping commits. Every refusal is answered in the channel with
 * its reason.</p>
 *
 * @author Michael Murray
 * @see StandardJobs
 */
public final class StandardJob implements ConsoleFeatures {

    /**
     * The controller's in-process job submission path for a person's command,
     * which runs {@code POST /api/submit}'s guards and treats the submission as
     * a person's act, and the pull-request lookup a standard job needs to
     * describe its submission.
     */
    public interface SubmissionPath {
        /**
         * Submits a job a person requested.
         *
         * @param requestJson a {@code POST /api/submit} request body
         * @return the endpoint's JSON response
         */
        String submit(String requestJson);

        /**
         * Returns the head commit of the open pull request on a branch.
         *
         * @param repoUrl the repository URL
         * @param branch  the branch (the pull request head)
         * @return the commit, or {@code null} when there is no open pull request
         *         or it cannot be looked up
         */
        String pullRequestHead(String repoUrl, String branch);
    }

    /** The subcommand that submits this job. */
    private final String name;

    /** One-line description for the help text. */
    private final String summary;

    /** The job description recorded with each submission. */
    private final String description;

    /** The CI builder that renders the job's prompt. */
    private final CiPromptScript prompt;

    /** Whether a submission is recorded as a remediation pass on its pull request. */
    private final boolean remediationPass;

    /** Text placed before the rendered prompt, or {@code null}. */
    private final String preface;

    /** Text placed after the rendered prompt and before any extra instructions, or {@code null}. */
    private final String appendix;

    /**
     * Creates a template.
     *
     * @param name            the subcommand, such as {@code review}
     * @param summary         one-line description for the help text
     * @param description     the job description recorded with each submission
     * @param prompt          the CI builder that renders the prompt
     * @param remediationPass whether a submission is recorded as a remediation pass on its pull request
     * @param preface         text placed before the rendered prompt, or {@code null}
     * @param appendix        text placed after the rendered prompt, or {@code null}
     */
    public StandardJob(String name, String summary, String description, CiPromptScript prompt,
                       boolean remediationPass, String preface, String appendix) {
        this.name = name;
        this.summary = summary;
        this.description = description;
        this.prompt = prompt;
        this.remediationPass = remediationPass;
        this.preface = preface;
        this.appendix = appendix;
    }

    /**
     * Returns the subcommand that submits this job.
     *
     * @return the name
     */
    public String getName() {
        return name;
    }

    /**
     * Returns whether a submission is recorded as a remediation pass on its
     * pull request. Being a person's request, it resets the per-PR remediation
     * count rather than being refused by the cap.
     *
     * @return {@code true} for a remediation pass
     */
    public boolean isRemediationPass() {
        return remediationPass;
    }

    /**
     * Returns this job's line in the {@code /flowtree} help text.
     *
     * @return the usage line
     */
    public String usage() {
        return "  `/flowtree " + name + " [instructions]` — " + summary;
    }

    /**
     * Renders the job's prompt for a workstream's branch: the CI builder's
     * output, framed by this template's preface and appendix, followed by the
     * requester's extra instructions when there are any.
     *
     * <p>The builder's {@code COMMIT_SHA} is the commit under review, as CI
     * supplies it: the pull request's head for a remediation pass, so the
     * prompt names the commit the pass is recorded against. Only when no
     * commit is known (a job that is not a remediation pass) does it name
     * the branch's {@code HEAD}.</p>
     *
     * @param workstream   the workstream whose branch the job works on
     * @param commit       the commit under review, or {@code null} for the branch's head
     * @param instructions extra instructions to append, or {@code null}
     * @return the prompt
     * @throws IOException when the CI builder cannot render the prompt
     */
    public String prompt(Workstream workstream, String commit, String instructions) throws IOException {
        Map<String, String> env = new HashMap<>();
        env.put("BRANCH", workstream.getDefaultBranch());
        String base = workstream.getBaseBranch();
        env.put("BASE_BRANCH", base == null || base.isEmpty() ? "master" : base);
        env.put("COMMIT_SHA", commit == null || commit.isEmpty() ? "HEAD" : commit);

        StringBuilder sb = new StringBuilder();
        if (preface != null) sb.append(preface).append("\n\n");
        sb.append(prompt.render(env).trim()).append('\n');
        if (appendix != null) sb.append('\n').append(appendix).append('\n');
        if (instructions != null && !instructions.trim().isEmpty()) {
            sb.append("\n## Additional instructions from the person who requested this job\n\n");
            sb.append(instructions.trim()).append('\n');
        }
        return sb.toString();
    }

    /**
     * Builds the {@code POST /api/submit} request body that submits this job
     * for a workstream.
     *
     * <p>A remediation pass names the commit it reviews, the head of the
     * branch's open pull request, as its {@code triggerCommit}, so the pass is
     * recorded against that commit, the repeat check compares it with the last
     * pass, and the commit it produces is known as the loop's. That is why
     * {@link #submit} refuses a remediation pass whose pull-request head cannot
     * be resolved. The {@code submittedBy} names the command for the job record;
     * it does not exempt the job from the cap, which only the in-process
     * {@link SubmissionPath} does.</p>
     *
     * @param workstream    the workstream whose branch the job works on
     * @param prompt        the rendered prompt
     * @param triggerCommit the commit the job is submitted for, or {@code null}
     * @return the request body
     */
    public String request(Workstream workstream, String prompt, String triggerCommit) {
        String trigger = triggerCommit == null || triggerCommit.isEmpty() ? ""
                : ",\"triggerCommit\":\"" + JsonFieldExtractor.escapeJson(triggerCommit) + "\"";
        return "{\"workstreamId\":\"" + JsonFieldExtractor.escapeJson(workstream.getWorkstreamId()) + "\""
                + ",\"targetBranch\":\"" + JsonFieldExtractor.escapeJson(workstream.getDefaultBranch()) + "\""
                + ",\"prompt\":\"" + JsonFieldExtractor.escapeJson(prompt) + "\""
                + ",\"description\":\"" + JsonFieldExtractor.escapeJson(description) + "\""
                + ",\"remediationPass\":" + remediationPass + trigger
                + ",\"submittedBy\":\"slack:/flowtree " + JsonFieldExtractor.escapeJson(name) + "\"}";
    }

    /**
     * Submits this job for a workstream and returns the reply for the channel:
     * the job and a link to its thread, or why it was not submitted.
     *
     * <p>The in-flight check here is an early, friendlier refusal; the
     * authoritative one is the submission path's own branch gate
     * ({@code io.flowtree.api.BranchSubmissionGate}), which refuses atomically
     * whatever the source, and whose refusal is relayed as a skip. When the
     * job record cannot be read the request is refused, since whether a job is
     * in flight is then unknown. A
     * remediation pass is refused when its branch has no resolvable open pull
     * request, since it could not be recorded against its head commit;
     * a workstream with no repository URL (one set up from a local working
     * directory) is refused with that reason, since no lookup is possible.</p>
     *
     * @param workstream   the invoking channel's workstream
     * @param instructions extra instructions to append to the prompt, or {@code null}
     * @param path         the controller's submission path, or {@code null} when not wired
     * @param stats        the job statistics used to find in-flight jobs, or {@code null}
     * @param notifier     the workstream's notifier, used to link the job thread
     * @return the reply
     */
    public String submit(Workstream workstream, String instructions, SubmissionPath path,
                         JobStatsStore stats, SlackNotifier notifier) {
        String command = "`/flowtree " + name + "`";
        if (workstream.getDefaultBranch() == null || workstream.getDefaultBranch().isEmpty()) {
            return ":warning: " + command + " needs a workstream with a branch; this one has none.";
        }
        if (path == null) {
            return ":x: " + command + " is not available: no job submission path is configured.";
        }

        List<String> inFlight;
        try {
            inFlight = inFlightJobs(workstream, stats);
        } catch (JobStateUnavailableException e) {
            return ":x: " + command + " was not submitted: whether a job is in flight on this workstream "
                    + "cannot be determined (" + e.getMessage() + "). Run the command again once the "
                    + "controller's job record can be read.";
        }
        if (!inFlight.isEmpty()) {
            return ":hourglass_flowing_sand: " + command + " was not submitted: this workstream already has "
                    + "a job in flight (" + String.join(", ", inFlight) + "). Only one job runs on a "
                    + "workstream at a time; run the command again once it finishes.";
        }

        String head = null;
        if (remediationPass) {
            String repoUrl = workstream.getRepoUrl();
            if (repoUrl == null || repoUrl.isEmpty()) {
                return ":warning: " + command + " was not submitted: this workstream has no repository URL, "
                        + "so its pull request cannot be looked up. Set one with `/flowtree setup "
                        + "<repo-url> " + workstream.getDefaultBranch() + "`.";
            }
            head = path.pullRequestHead(repoUrl, workstream.getDefaultBranch());
            if (head == null || head.isEmpty()) {
                return ":warning: " + command + " was not submitted: no open pull request was found for `"
                        + workstream.getDefaultBranch() + "`, and a remediation pass is counted against "
                        + "its pull request's head commit.";
            }
        }

        String body;
        try {
            body = request(workstream, prompt(workstream, head, instructions), head);
        } catch (IOException e) {
            warn("Could not render the " + name + " prompt: " + e.getMessage());
            return ":x: " + command + " was not submitted: its prompt could not be built ("
                    + e.getMessage() + ").";
        }

        String response = path.submit(body);
        if (response == null) {
            return ":x: " + command + " was not submitted: the submission returned no response.";
        }
        String jobId = JsonFieldExtractor.extractString(response, "jobId");
        if (JsonFieldExtractor.extractBoolean(response, "skipped")) {
            return ":no_entry: " + command + " was not submitted: "
                    + JsonFieldExtractor.extractString(response, "reason") + ".";
        }
        if (!JsonFieldExtractor.extractBoolean(response, "ok") || jobId == null || jobId.isEmpty()) {
            String error = JsonFieldExtractor.extractString(response, "error");
            return ":x: " + command + " was not submitted: "
                    + (error == null || error.isEmpty() ? "the submission was refused" : error) + ".";
        }

        StringBuilder reply = new StringBuilder(":rocket: Submitted ").append(command)
                .append(" for `").append(workstream.getDefaultBranch()).append("` as job `")
                .append(jobId).append('`');
        String link = notifier == null ? null
                : notifier.getJobThreadPermalink(workstream.getChannelId(), jobId);
        if (link != null) reply.append(" — <").append(link).append("|job thread>");
        return reply.toString();
    }

    /**
     * Returns the workstream's running and pending jobs, each as its id and
     * description, which is what the one-job-in-flight refusal names.
     *
     * @param workstream the workstream
     * @param stats      the job statistics, or {@code null} when none are kept
     * @return the in-flight jobs, empty when there are none
     * @throws JobStateUnavailableException when the job record cannot be read
     */
    private static List<String> inFlightJobs(Workstream workstream, JobStatsStore stats) {
        List<String> jobs = new ArrayList<>();
        if (stats == null) return jobs;
        for (ActiveJob job : stats.getActiveJobs(workstream.getWorkstreamId())) {
            jobs.add("`" + job.jobId() + "` running");
        }
        for (PendingJob job : stats.getPendingJobs(workstream.getWorkstreamId())) {
            jobs.add("`" + job.jobId() + "` waiting for a worker");
        }
        return jobs;
    }
}
