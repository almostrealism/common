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

import io.flowtree.jobs.CiPromptScript;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * The registry of {@link StandardJob} templates that {@code /flowtree} exposes
 * as subcommands, keyed by subcommand name. The slash-command dispatcher looks
 * a subcommand up here rather than hard-coding one branch per prompt, so a new
 * standard job (an auto-resolve {@code fix-ci}, a docs review) is one
 * {@link #register} call with its CI builder script.
 *
 * <p>{@link #standard(Path)} registers the jobs available today:</p>
 * <ul>
 *   <li>{@value #REVIEW} — CI's general review ({@code build-review-prompt.sh}),
 *       extended to cover the review threads on the branch's pull request and on
 *       its companion pull requests in dependent repositories.</li>
 * </ul>
 *
 * @author Michael Murray
 * @see StandardJob
 */
public final class StandardJobs {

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

    /**
     * Returns the registry of today's standard jobs, rendering their prompts
     * with the CI builders in {@code promptDirectory}.
     *
     * @param promptDirectory the CI prompt directory (see {@link CiPromptScript#defaultDirectory()})
     * @return the registry
     */
    public static StandardJobs standard(Path promptDirectory) {
        StandardJobs registry = new StandardJobs();
        registry.register(new StandardJob(REVIEW,
                "Submit CI's review of this branch, covering every unresolved review thread on its "
                        + "pull requests; extra text is appended to the prompt",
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
