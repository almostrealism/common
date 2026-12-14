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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.flowtree.git.GitOperations;
import io.flowtree.git.RepositoryUrl;
import io.flowtree.github.PullRequest;
import org.almostrealism.io.ConsoleFeatures;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The open pull requests of a job's branch in every repository the job works
 * in: the primary repository and each dependent repository checked out beside
 * it. A multi-repository workstream works one branch name in several
 * repositories, so the branch can have a pull request in each — the primary
 * one and a companion in every dependent repository — and review feedback on
 * any of them belongs to the branch's work.
 *
 * <p>Two consumers depend on seeing all of them, not just the primary one:</p>
 * <ul>
 *   <li>The prompt lists every open pull request, so an agent asked to resolve
 *       review feedback knows the companions exist
 *       ({@link InstructionPromptBuilder#setBranchPullRequests(BranchPullRequests)},
 *       {@link ReviewPromptBuilder}).</li>
 *   <li>The completion gate in {@link CodingAgentJobEvent} refuses to report
 *       success for a job asked to act on review feedback while any of the
 *       pull requests still has a review thread nobody answered and the job
 *       committed nothing in that thread's repository
 *       ({@link #unansweredThreads()}).</li>
 * </ul>
 *
 * <p>Every GitHub read goes through the controller's proxy
 * ({@link ControllerGitHubProxy}). A repository whose pull request cannot be
 * looked up, or a pull request whose review threads cannot be read, is not
 * mistaken for one with nothing to answer: it is recorded as
 * {@link #unchecked() unchecked}, which the completion gate reports as
 * degraded rather than clean. A transient GitHub failure therefore never
 * fails the job, and never lets it pass as if its feedback had been checked.</p>
 *
 * @author Michael Murray
 */
public class BranchPullRequests implements ConsoleFeatures {

    /**
     * Matches a request to act on pull-request review feedback: PR or review
     * comments, review feedback or threads, or a named reviewer's review,
     * comments or findings. A prompt that only names a reviewer (for example
     * one about Copilot configuration) does not match. Jobs whose prompt
     * matches are held to the completion gate.
     */
    // Also matches reviewer prompts that defer findings; a CodingAgentJob property should replace this regex.
    private static final Pattern REVIEW_FEEDBACK = Pattern.compile(
            "\\b(?:pr|pull[- ]request)\\s+(?:review\\s+)?comments?\\b"
                    + "|\\breview\\s+(?:comments?|feedback|threads?)\\b"
                    + "|\\bcopilot(?:'s)?\\s+(?:reviews?|comments?|findings?|feedback|suggestions?)\\b",
            Pattern.CASE_INSENSITIVE);

    /** Review-thread page size; GitHub's maximum for a GraphQL connection. */
    private static final int THREAD_PAGE_SIZE = 100;

    /**
     * The most review-thread pages read for one pull request. A pull request
     * with more threads than this is treated as unreadable rather than read
     * partially, since a partial listing could hide unanswered threads.
     */
    private static final int MAX_THREAD_PAGES = 50;

    /** Jackson mapper used to build GraphQL request bodies. */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * GraphQL query listing one page of a pull request's review threads with
     * their first comment, starting after {@code $cursor} ({@code null} for
     * the first page).
     */
    private static final String THREADS_QUERY =
            "query($owner:String!,$name:String!,$number:Int!,$cursor:String)"
            + "{repository(owner:$owner,name:$name){pullRequest(number:$number)"
            + "{reviewThreads(first:" + THREAD_PAGE_SIZE + ",after:$cursor){pageInfo{hasNextPage endCursor}"
            + " nodes{isResolved comments(first:1){totalCount nodes{url path author{login}}}}}}}}";

    /**
     * One repository the branch lives in.
     *
     * @param path      the repository's working directory
     * @param remoteUrl the repository's URL: the one the job was configured
     *                  with, or the primary's {@code origin} remote when it had none
     * @param dependent whether it is a dependent repository rather than the primary one
     */
    public record Repository(String path, String remoteUrl, boolean dependent) {
    }

    /**
     * The open pull request of the branch in one repository.
     *
     * @param repoPath  the repository's working directory
     * @param ownerRepo the repository's {@code owner/name} on GitHub
     * @param number    the pull request number
     * @param url       the pull request's page
     * @param dependent whether the repository is a dependent one
     */
    public record OpenPullRequest(String repoPath, String ownerRepo, int number,
                                  String url, boolean dependent) {

        /**
         * Describes this pull request on one line for a prompt: its repository,
         * number and page, and which checkout that repository is.
         *
         * @return the description
         */
        public String describe() {
            return "`" + ownerRepo + "` #" + number + " -- " + url
                    + (dependent ? " (dependent repository at `" + repoPath + "`)"
                                 : " (primary repository)");
        }
    }

    /**
     * A repository whose review feedback could not be checked: its open pull
     * request could not be looked up, or that pull request's review threads
     * could not all be read.
     *
     * @param repoPath    the repository's working directory
     * @param description what could not be read
     */
    public record UncheckedRepository(String repoPath, String description) {
    }

    /**
     * An unresolved review thread that has no reply.
     *
     * @param pullRequest the pull request the thread is on
     * @param path        the file the thread is anchored to
     * @param url         the thread's first comment
     */
    public record UnansweredThread(OpenPullRequest pullRequest, String path, String url) {
    }

    /** The GitHub API, reached through the controller. */
    private final ControllerGitHubProxy proxy;

    /** The branch name shared by every repository. */
    private final String branch;

    /** The repositories, primary first. */
    private final List<Repository> repositories;

    /** The open pull requests, looked up on first use. */
    private List<OpenPullRequest> open;

    /** The unanswered threads of {@link #open}, read on first use. */
    private List<UnansweredThread> unanswered;

    /** The repositories whose feedback could not be checked, appended to as lookups fail. */
    private final List<UncheckedRepository> unchecked = new ArrayList<>();

    /**
     * Creates the pull-request view of {@code branch} across {@code repositories}.
     *
     * @param proxy        the GitHub API, reached through the controller
     * @param branch       the branch name shared by every repository
     * @param repositories the repositories, primary first
     */
    public BranchPullRequests(ControllerGitHubProxy proxy, String branch,
                              List<Repository> repositories) {
        this.proxy = proxy;
        this.branch = branch;
        this.repositories = List.copyOf(repositories);
    }

    /**
     * Builds the pull-request view of a job's branch: its working directory
     * and every dependent repository checkout. Each repository is identified
     * on GitHub by the URL the job was configured with, so an {@code origin}
     * remote the agent changed during its session cannot redirect the lookups
     * (and the org token they are routed through) to another repository. The
     * primary repository is identified by the job's
     * {@link GitManagedJob#getRepoUrl() repository URL}, or by its
     * {@code origin} remote only when the job names it by working directory
     * alone. A dependent checkout is identified by the
     * {@link GitManagedJob#getDependentRepoUrl(String) clone URL} the harness
     * prepared it from; a checkout with none recorded is left out with a
     * warning. A job without a workstream URL or a target branch has no GitHub access
     * or no branch to look up, and gets an empty view without running any git
     * command.
     *
     * @param job the job whose branch is wanted
     * @return the view, possibly over no repositories
     */
    public static BranchPullRequests forJob(GitManagedJob job) {
        String workstreamUrl = job.getWorkstreamUrl();
        String branch = job.getTargetBranch();
        List<Repository> repositories = new ArrayList<>();
        if (workstreamUrl != null && !workstreamUrl.isEmpty()
                && branch != null && !branch.isEmpty()) {
            String primary = job.getWorkingDirectory() != null
                    ? job.getWorkingDirectory() : System.getProperty("user.dir");
            String repoUrl = job.getRepoUrl();
            if (repoUrl != null && !repoUrl.isEmpty()) {
                repositories.add(new Repository(primary, repoUrl, false));
            } else {
                String remote = originOf(job, primary);
                if (remote != null) repositories.add(new Repository(primary, remote, false));
            }
            for (String depPath : job.getDependentRepoPaths()) {
                String configured = job.getDependentRepoUrl(depPath);
                if (configured != null) {
                    repositories.add(new Repository(depPath, configured, true));
                } else {
                    job.warn("Leaving " + depPath + " out of the pull-request view: no clone URL"
                            + " was recorded for it");
                }
            }
        }
        return new BranchPullRequests(new ControllerGitHubProxy(workstreamUrl), branch, repositories);
    }

    /**
     * Reads the {@code origin} remote of the repository at {@code path}.
     *
     * @param job  the job, whose log receives a failure
     * @param path the repository's working directory
     * @return the remote URL, or {@code null} (with a warning on the job's
     *         log) when it cannot be read
     */
    private static String originOf(GitManagedJob job, String path) {
        try {
            return new GitOperations(path, job.getTaskId())
                    .executeForStdout("remote", "get-url", "origin").requireSuccess().output().trim();
        } catch (Exception e) {
            job.warn("Could not read the origin remote of " + path + ": " + e.getMessage());
            return null;
        }
    }

    /**
     * Returns whether {@code prompt} asks the agent to act on pull-request
     * review feedback, which holds the job to {@link #unansweredThreads}.
     *
     * @param prompt the job's task prompt, or {@code null}
     * @return {@code true} when the prompt mentions PR or review comments,
     *         review feedback or threads, or Copilot
     */
    public static boolean asksForReviewFeedback(String prompt) {
        return prompt != null && REVIEW_FEEDBACK.matcher(prompt).find();
    }

    /**
     * Returns the repositories this view covers, primary first.
     *
     * @return the repositories
     */
    public List<Repository> repositories() {
        return repositories;
    }

    /**
     * Returns whether the branch lives in more than one repository, which is
     * when its pull requests have to be listed for the agent.
     *
     * @return {@code true} when any dependent repository is part of the view
     */
    public boolean spansDependentRepositories() {
        return repositories.stream().anyMatch(Repository::dependent);
    }

    /**
     * Returns the branch's open pull request in each repository that has one,
     * primary first. Looked up once and remembered.
     *
     * @return the open pull requests, possibly empty
     */
    public List<OpenPullRequest> open() {
        if (open == null) {
            List<OpenPullRequest> found = new ArrayList<>();
            for (Repository repository : repositories) {
                OpenPullRequest pr = lookUp(repository);
                if (pr != null) found.add(pr);
            }
            open = Collections.unmodifiableList(found);
        }
        return open;
    }

    /**
     * Lists the branch's open pull requests for a prompt, one
     * {@link OpenPullRequest#describe() description} per line.
     *
     * @param bullet the text that starts each line
     * @param none   the line text used when no pull request is open
     * @return the lines, each ending in a newline
     */
    public String listing(String bullet, String none) {
        if (open().isEmpty()) return bullet + none + "\n";
        StringBuilder sb = new StringBuilder();
        for (OpenPullRequest pr : open()) {
            sb.append(bullet).append(pr.describe()).append('\n');
        }
        return sb.toString();
    }

    /**
     * Looks up the open pull request of the branch in one repository.
     * A repository that is not on GitHub has none to look up. One whose
     * lookup fails, or answers with something other than a list of pull
     * requests, is recorded as {@link #unchecked() unchecked}, so a failed
     * request is never read as "no pull request open".
     *
     * @param repository the repository
     * @return the open pull request, or {@code null} when there is none or it
     *         cannot be looked up
     */
    private OpenPullRequest lookUp(Repository repository) {
        String ownerRepo = new RepositoryUrl(repository.remoteUrl()).getGitHubSlug();
        if (ownerRepo == null) return null;
        String owner = ownerRepo.substring(0, ownerRepo.indexOf('/'));
        JsonNode prs = proxy.get(owner,
                PullRequestDetector.pullsHeadQueryPath(ownerRepo, owner, branch, "open", 1));
        if (prs != null && prs.isArray() && prs.isEmpty()) return null;
        PullRequest pr = prs != null && prs.isArray() ? new PullRequest(prs.get(0)) : null;
        if (pr == null || pr.number() <= 0) {
            unchecked.add(new UncheckedRepository(repository.path(),
                    "the open pull request of " + ownerRepo + " on " + branch + " could not be looked up"));
            return null;
        }
        return new OpenPullRequest(repository.path(), ownerRepo, pr.number(),
                pr.htmlUrl(), repository.dependent());
    }

    /**
     * Lists the unresolved review threads with no reply on the branch's open
     * pull requests, leaving out threads opened by an account the agent is
     * told never to answer (CodeRabbit), whose only remedy is in the code.
     * Which of them a job is held to depends on where the job committed, which
     * {@link JobWorkOutcome#unaddressedReviewFeedback} decides.
     *
     * <p>A pull request whose threads cannot be read contributes no thread,
     * since the gate cannot name threads it cannot see; it is recorded as
     * {@link #unchecked() unchecked} instead. Read once and remembered.</p>
     *
     * @return the unanswered threads, primary repository first
     */
    public List<UnansweredThread> unansweredThreads() {
        if (unanswered != null) return unanswered;
        List<UnansweredThread> found = new ArrayList<>();
        for (OpenPullRequest pr : open()) {
            JsonNode threads = reviewThreads(pr);
            if (threads == null) {
                warn("Could not read the review threads of " + pr.url());
                unchecked.add(new UncheckedRepository(pr.repoPath(),
                        "the review threads of " + pr.url() + " could not be read"));
                continue;
            }
            for (JsonNode thread : threads) {
                if (thread.path("isResolved").asBoolean(false)) continue;
                JsonNode comments = thread.path("comments");
                if (comments.path("totalCount").asInt(0) > 1) continue;
                JsonNode first = comments.path("nodes").path(0);
                String author = first.path("author").path("login").asText("");
                if (first.isMissingNode() || author.toLowerCase(Locale.ROOT).contains("coderabbit")) {
                    continue;
                }
                found.add(new UnansweredThread(pr, first.path("path").asText(""),
                        first.path("url").asText(pr.url())));
            }
        }
        unanswered = Collections.unmodifiableList(found);
        return unanswered;
    }

    /**
     * Returns the repositories whose review feedback could not be checked:
     * those whose open pull request could not be looked up, and those whose
     * pull request's review threads could not all be read. Performs both
     * lookups first, so the answer is complete.
     *
     * @return the unchecked repositories, in lookup order; empty when every
     *         repository's feedback was read
     */
    public List<UncheckedRepository> unchecked() {
        unansweredThreads();
        return Collections.unmodifiableList(unchecked);
    }

    /**
     * Reads every review thread of one pull request, following the
     * connection's cursor across pages. The listing is all or nothing: when
     * any page cannot be read, any page lacks a boolean
     * {@code pageInfo.hasNextPage}, any thread node is not
     * {@link #isReadableThread(JsonNode) readable}, or the pull request has more than
     * {@link #MAX_THREAD_PAGES} pages, the threads count as unreadable.
     *
     * @param pr the pull request
     * @return the thread nodes, or {@code null} when they cannot all be read
     */
    private JsonNode reviewThreads(OpenPullRequest pr) {
        int slash = pr.ownerRepo().indexOf('/');
        String owner = pr.ownerRepo().substring(0, slash);
        ArrayNode all = MAPPER.createArrayNode();
        String cursor = null;
        for (int page = 0; page < MAX_THREAD_PAGES; page++) {
            ObjectNode body = MAPPER.createObjectNode();
            body.put("query", THREADS_QUERY);
            ObjectNode variables = body.putObject("variables");
            variables.put("owner", owner);
            variables.put("name", pr.ownerRepo().substring(slash + 1));
            variables.put("number", pr.number());
            variables.put("cursor", cursor);
            JsonNode root = proxy.graphQl(owner, body.toString());
            if (root == null || root.path("errors").size() > 0) return null;
            JsonNode threads = root.path("data").path("repository").path("pullRequest")
                    .path("reviewThreads");
            JsonNode nodes = threads.path("nodes");
            if (!nodes.isArray()) return null;
            for (JsonNode thread : nodes) {
                if (!isReadableThread(thread)) return null;
            }
            all.addAll((ArrayNode) nodes);
            JsonNode pageInfo = threads.path("pageInfo");
            JsonNode hasNextPage = pageInfo.path("hasNextPage");
            if (!hasNextPage.isBoolean()) return null;
            if (!hasNextPage.booleanValue()) return all;
            cursor = pageInfo.path("endCursor").asText(null);
            if (cursor == null || cursor.isEmpty()) return null;
        }
        return null;
    }

    /**
     * Returns whether a review-thread node carries everything
     * {@link #unansweredThreads()} reads from it: a boolean
     * {@code isResolved}, a numeric {@code comments.totalCount}, and a
     * {@code comments.nodes} array whose first entry is an object whenever the
     * thread has a comment. A node missing any of them cannot be told apart
     * from an answered or resolved thread, so it must not be skipped as one.
     *
     * @param thread one node of the {@code reviewThreads} connection
     * @return {@code true} when the node is complete
     */
    private static boolean isReadableThread(JsonNode thread) {
        if (thread == null || !thread.path("isResolved").isBoolean()) return false;
        JsonNode comments = thread.path("comments");
        JsonNode total = comments.path("totalCount");
        JsonNode nodes = comments.path("nodes");
        if (!total.isIntegralNumber() || total.asInt() < 0 || !nodes.isArray()) return false;
        return total.asInt() == 0 || nodes.path(0).isObject();
    }

    /**
     * Describes, for a job's completion record, the review feedback the job
     * is held to: how many unanswered threads there are with the link of
     * each, and what could not be checked at all.
     *
     * @param threads   the unanswered threads
     * @param unchecked the repositories whose feedback could not be checked
     * @return the description
     */
    public static String describe(List<UnansweredThread> threads, List<UncheckedRepository> unchecked) {
        StringBuilder sb = new StringBuilder();
        if (!threads.isEmpty()) {
            sb.append("Review feedback left unaddressed: ").append(threads.size())
              .append(" unresolved review thread(s) with no reply, on pull requests in ")
              .append("repositories this job committed nothing to:");
            for (UnansweredThread thread : threads) {
                sb.append(' ').append(thread.url());
            }
        }
        if (!unchecked.isEmpty()) {
            if (sb.length() > 0) sb.append(". ");
            sb.append("Review feedback could not be checked, in repositories this job committed nothing to: ");
            sb.append(unchecked.stream().map(UncheckedRepository::description)
                    .collect(Collectors.joining("; ")));
        }
        return sb.toString();
    }
}
