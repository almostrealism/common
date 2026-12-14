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
 * looked up contributes nothing: neither consumer can act on a pull request it
 * cannot see, and a transient GitHub failure must not fail the job.</p>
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
     * alone. A dependent checkout's {@code origin} is used only to tell which
     * of the job's {@link GitManagedJob#getDependentRepos() configured
     * dependent repositories} it is, and the configured URL is recorded; a
     * checkout whose remote matches none of them is left out with a warning.
     * A job without a workstream URL or a target branch has no GitHub access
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
                // TODO(review): read the URL from GitRepositorySetup.getDependentRepoUrl, not origin.
                String configured = configuredMatch(job.getDependentRepos(), originOf(job, depPath));
                if (configured != null) {
                    repositories.add(new Repository(depPath, configured, true));
                } else {
                    job.warn("Leaving " + depPath + " out of the pull-request view: its origin"
                            + " remote is none of the job's dependent repositories");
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
     * Returns the configured repository URL that names the same repository as
     * {@code remote}, so a checkout is identified by what the job was told to
     * work on rather than by whatever its remote now says.
     *
     * @param configured the job's configured repository URLs, or {@code null}
     * @param remote     a checkout's remote URL, or {@code null}
     * @return the first configured URL naming the same repository as
     *         {@code remote}, or {@code null} when none does
     */
    static String configuredMatch(List<String> configured, String remote) {
        if (configured == null || remote == null) return null;
        RepositoryUrl actual = new RepositoryUrl(remote);
        for (String url : configured) {
            if (url != null && new RepositoryUrl(url).isSameRepository(actual)) return url;
        }
        return null;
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
        if (prs == null || !prs.isArray() || prs.isEmpty()) return null;
        PullRequest pr = new PullRequest(prs.get(0));
        if (pr.number() <= 0) return null;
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
     * <p>A pull request whose threads cannot be read contributes nothing and
     * is logged: the gate cannot hold a job to threads it cannot see.</p>
     *
     * @return the unanswered threads, primary repository first
     */
    public List<UnansweredThread> unansweredThreads() {
        List<UnansweredThread> unanswered = new ArrayList<>();
        for (OpenPullRequest pr : open()) {
            JsonNode threads = reviewThreads(pr);
            if (threads == null) {
                warn("Could not read the review threads of " + pr.url());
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
                unanswered.add(new UnansweredThread(pr, first.path("path").asText(""),
                        first.path("url").asText(pr.url())));
            }
        }
        return unanswered;
    }

    /**
     * Reads every review thread of one pull request, following the
     * connection's cursor across pages. The listing is all or nothing: when
     * any page cannot be read, or the pull request has more than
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
            all.addAll((ArrayNode) nodes);
            JsonNode pageInfo = threads.path("pageInfo");
            if (!pageInfo.path("hasNextPage").asBoolean(false)) return all;
            cursor = pageInfo.path("endCursor").asText(null);
            if (cursor == null || cursor.isEmpty()) return null;
        }
        return null;
    }

    /**
     * Describes unanswered threads for a job's completion record: how many
     * there are and the link of each.
     *
     * @param threads the unanswered threads
     * @return the description
     */
    public static String describe(List<UnansweredThread> threads) {
        StringBuilder sb = new StringBuilder();
        sb.append("Review feedback left unaddressed: ").append(threads.size())
          .append(" unresolved review thread(s) with no reply, on pull requests in ")
          .append("repositories this job committed nothing to:");
        for (UnansweredThread thread : threads) {
            sb.append(' ').append(thread.url());
        }
        return sb.toString();
    }
}
