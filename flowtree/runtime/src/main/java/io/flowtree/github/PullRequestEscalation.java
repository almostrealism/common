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

package io.flowtree.github;

import io.flowtree.jobs.PullRequest;
import io.flowtree.jobs.ReviewThread;
import io.flowtree.git.RepositoryUrl;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The pull-request facts of a workstream's branch that the remediation loop
 * reads: the owning pull request's page, its unresolved review threads, the TODO
 * lines the branch added, and every companion pull request the branch has in the
 * workstream's dependent repositories. A cap-reached remediation ping lists them
 * so a person knows what is still outstanding, and the submit-time repeat check
 * reads them as the {@link ReviewActivity} a pass runs against. Read from GitHub
 * by {@link #read} and rendered by {@code RemediationEscalation}.
 *
 * @param prUrl                 the PR's HTML URL, or {@code null} when none was found
 * @param unresolvedThreads     the PR's unresolved review threads, each a
 *                              location with a link
 * @param addedTodos            the TODO lines the branch added, each a location
 *                              with a link
 * @param reviewThreadsComplete whether {@code unresolvedThreads} is the whole,
 *                              reliably-read set, or was truncated or could not
 *                              be listed
 * @param unansweredThreads     the latest-comment links of the PR's threads still
 *                              waiting for an agent's answer
 *                              ({@link ReviewThreadListing#unanswered()})
 * @param companions            the branch's open companion pull requests
 */
public record PullRequestEscalation(String prUrl, List<Finding> unresolvedThreads,
                                    List<Finding> addedTodos, boolean reviewThreadsComplete,
                                    Set<String> unansweredThreads, List<Companion> companions) {

    /** An empty escalation: no PR was found, so nothing is listed. */
    public static final PullRequestEscalation NONE =
            new PullRequestEscalation(null, List.of(), List.of(), false);

    /**
     * The facts of a pull request with no unanswered-thread or companion
     * information: its threads, added TODOs and whether the threads were read
     * completely.
     *
     * @param prUrl                 the PR's HTML URL, or {@code null} when none was found
     * @param unresolvedThreads     the PR's unresolved review threads
     * @param addedTodos            the TODO lines the branch added
     * @param reviewThreadsComplete whether {@code unresolvedThreads} is the whole set
     */
    public PullRequestEscalation(String prUrl, List<Finding> unresolvedThreads,
                                 List<Finding> addedTodos, boolean reviewThreadsComplete) {
        this(prUrl, unresolvedThreads, addedTodos, reviewThreadsComplete, Set.of(), List.of());
    }

    /**
     * Reads the facts of the open pull request on {@code branch} from GitHub,
     * and of each companion pull request on the same branch in
     * {@code dependentRepos}. Best-effort for the ping — a lookup that cannot be
     * made (no token, no open PR, a transport failure) contributes nothing
     * rather than failing — but never mistaken for "nothing outstanding" by the
     * repeat check: a companion whose pull requests or threads cannot be read
     * is kept as an incomplete {@link Companion}, which makes the activity
     * unknown.
     *
     * @param github         the GitHub client, holding the per-organisation tokens
     * @param repoUrl        the repository URL the workstream names
     * @param branch         the workstream's branch (the pull request head)
     * @param dependentRepos the workstream's dependent repository URLs; may be
     *                       {@code null} or empty
     * @return the facts, or {@link #NONE} when no open pull request could be resolved
     */
    public static PullRequestEscalation read(GitHubProxyHandler github, String repoUrl, String branch,
                                             List<String> dependentRepos) {
        String ownerRepo = new RepositoryUrl(repoUrl).getGitHubSlug();
        if (ownerRepo == null || branch == null || branch.isEmpty()) return NONE;
        String token = github.resolveGithubToken(GitHubProxyHandler.extractOrgFromRepoUrl(repoUrl));
        if (token == null) return NONE;
        PullRequest pr = github.findOpenPullRequest(ownerRepo, branch);
        if (pr == null) return NONE;
        ReviewThreadListing threads = ReviewThreadListing.read(github, ownerRepo, pr.number(), token);
        List<Companion> companions = new ArrayList<>();
        for (String dependent : dependentRepos == null ? List.<String>of() : dependentRepos) {
            Companion companion = Companion.read(github, dependent, branch);
            if (companion != null) companions.add(companion);
        }
        return new PullRequestEscalation(pr.htmlUrl(), threads.findings(),
                addedTodos(github, ownerRepo, pr.number(), pr.headSha(), token), threads.complete(),
                threads.unanswered(), List.copyOf(companions));
    }

    /**
     * Lists the TODO lines the branch added, from the unified-diff patches in the
     * pull request's files listing. A renamed file reports its patch under its new
     * name, so a TODO moved into a renamed file is attributed to the new path.
     *
     * @param github    the GitHub client
     * @param ownerRepo the {@code owner/repo} path component
     * @param number    the pull request number
     * @param headSha   the pull request head SHA, for stable blob links; may be {@code null}
     * @param token     the GitHub API bearer token
     * @return the added TODO lines; empty on any failure
     */
    private static List<Finding> addedTodos(GitHubProxyHandler github, String ownerRepo, int number,
                                            String headSha, String token) {
        List<Finding> todos = new ArrayList<>();
        JsonNode files = github.getApiPath("/repos/" + ownerRepo + "/pulls/" + number
                + "/files?per_page=100", token);
        if (files == null || !files.isArray()) return todos;
        for (JsonNode file : files) {
            String path = file.path("filename").asText("");
            String patch = file.path("patch").asText("");
            if (path.isEmpty() || patch.isEmpty()) continue;
            String blobUrl = headSha != null
                    ? "https://github.com/" + ownerRepo + "/blob/" + headSha + "/" + path
                    : null;
            todos.addAll(Finding.addedTodos(path, patch, blobUrl));
        }
        return todos;
    }

    /**
     * Returns the review activity a remediation pass labelled {@code label} runs
     * against on this pull request and its companions: each unresolved review
     * thread identified by its first comment's link, each thread still waiting
     * for an answer also by its latest comment's link, and each companion pull
     * request by its head commit and its own threads
     * ({@link Companion#activityIdentifiers()}). A companion-only push or a new
     * comment on a companion thread is therefore new activity, though the owning
     * head did not move. The repeat check this feeds skips a pass only when the
     * activity is known to be unchanged, so the activity is reported unknown
     * ({@code null}) whenever it cannot be trusted to be complete: no pull request
     * was found, the thread listing was truncated or could not be read
     * ({@link #reviewThreadsComplete}), a thread has no stable link to identify it
     * by, or a companion could not be read completely. That way "nothing could be
     * looked up" is never mistaken for "no open threads".
     *
     * @param label the submitter's label for the pass, or {@code null}
     * @return the activity, or {@code null} when it is unknown
     */
    public ReviewActivity reviewActivity(String label) {
        if (prUrl == null || !reviewThreadsComplete) return null;
        Set<String> threads = new TreeSet<>(unansweredThreads);
        Set<String> waiting = new TreeSet<>(unansweredThreads);
        for (Finding thread : unresolvedThreads) {
            if (thread.url() == null || thread.url().isBlank()) return null;
            threads.add(thread.url());
        }
        for (Companion companion : companions) {
            if (!companion.isComplete()) return null;
            threads.addAll(companion.activityIdentifiers());
            waiting.addAll(companion.threads().unanswered());
        }
        return new ReviewActivity(label, threads, waiting);
    }

    /**
     * Appends these facts to {@code message} as Markdown: the PR's page (when
     * known), then a titled, bulleted section for its unresolved review threads
     * and one for the TODO lines the branch added. An empty section is rendered
     * as {@code - none} rather than omitted, so the reader can tell "nothing
     * outstanding" from "nothing was looked up".
     *
     * @param message the message being built
     */
    public void appendTo(StringBuilder message) {
        if (prUrl != null) {
            message.append("\n\nPull request: ").append(prUrl);
        }
        appendSection(message, "Unresolved review threads", unresolvedThreads);
        for (Companion companion : companions) {
            appendSection(message, "Unresolved review threads on the companion pull request "
                    + (companion.prUrl() == null ? companion.ownerRepo() : companion.prUrl()),
                    companion.threads().findings());
        }
        appendSection(message, "TODOs added on this branch", addedTodos);
    }

    /**
     * The open pull request a workstream's branch has in one of its dependent
     * repositories: the companion of the owning pull request, whose review
     * threads belong to the branch's work as much as the owning pull request's do.
     *
     * @param ownerRepo the dependent repository's {@code owner/repo}
     * @param prUrl     the companion pull request's page, or {@code null} when it
     *                  could not be read
     * @param headSha   its head commit, or {@code null} when it could not be read
     * @param threads   its review threads
     */
    public record Companion(String ownerRepo, String prUrl, String headSha, ReviewThreadListing threads) {

        /**
         * Reads the companion pull request of {@code branch} in the dependent
         * repository {@code repoUrl}.
         *
         * @param github  the GitHub client
         * @param repoUrl the dependent repository's URL
         * @param branch  the branch
         * @return the companion; {@code null} when the repository has no open
         *         pull request on the branch; an incomplete one when its pull
         *         requests or threads cannot be read
         */
        static Companion read(GitHubProxyHandler github, String repoUrl, String branch) {
            String ownerRepo = new RepositoryUrl(repoUrl).getGitHubSlug();
            ReviewThreadListing unread = new ReviewThreadListing(List.of(), false);
            if (ownerRepo == null) return new Companion(repoUrl, null, null, unread);
            List<PullRequest> prs = github.listPullRequestsForBranch(ownerRepo, branch);
            if (prs == null) return new Companion(ownerRepo, null, null, unread);
            PullRequest pr = prs.stream().filter(PullRequest::isOpen).findFirst().orElse(null);
            if (pr == null) return null;
            String token = github.resolveGithubToken(GitHubProxyHandler.extractOrgFromRepoUrl(repoUrl));
            ReviewThreadListing threads = token == null ? unread
                    : ReviewThreadListing.read(github, ownerRepo, pr.number(), token);
            return new Companion(ownerRepo, pr.htmlUrl(), pr.headSha(), threads);
        }

        /**
         * Returns whether this companion was read completely: its head commit
         * is known and its review threads were all listed.
         *
         * @return {@code true} when complete
         */
        public boolean isComplete() {
            return headSha != null && threads.complete();
        }

        /**
         * Returns the review-activity identifiers of this companion: its head
         * commit, as {@code owner/repo@sha}, and its threads'
         * ({@link ReviewThreadListing#activityIdentifiers()}).
         *
         * @return the identifiers, sorted
         */
        public Set<String> activityIdentifiers() {
            Set<String> identifiers = new TreeSet<>(threads.activityIdentifiers());
            identifiers.add(ownerRepo + "@" + headSha);
            return identifiers;
        }
    }

    /**
     * Appends a titled, bulleted section for {@code findings}, or a line saying
     * there are none, so an empty list is explicit rather than silently omitted.
     *
     * @param message  the message being built
     * @param title    the section title
     * @param findings the findings to list
     */
    private static void appendSection(StringBuilder message, String title,
                                      List<Finding> findings) {
        message.append("\n\n").append(title).append(':');
        if (findings == null || findings.isEmpty()) {
            message.append("\n- none");
            return;
        }
        for (Finding finding : findings) {
            message.append('\n').append(finding.toBullet());
        }
    }

    /**
     * A single location worth a person's attention — a review thread's anchor or
     * an added TODO line — with the link that opens it.
     *
     * @param path   the repository-relative file path
     * @param line   the 1-based line, or {@code 0} when the location has none
     * @param url    the link that opens the thread or line on GitHub
     * @param detail a short description (the comment's or the TODO's text)
     */
    public record Finding(String path, int line, String url, String detail) {

        /** Matches a unified-diff hunk header, capturing the new-file start line. */
        private static final Pattern HUNK_HEADER = Pattern.compile("^@@ -\\d+(?:,\\d+)? \\+(\\d+)");

        /**
         * Matches a {@code TODO} marker as a word token, so {@code TODO},
         * {@code TODO:}, and {@code TODO(review)} match but an identifier such as
         * {@code TODOList} does not. Mirrors the {@code \bTODO\b} match in
         * {@code tools/ci/extract_branch_todos.py}.
         */
        private static final Pattern TODO_MARKER = Pattern.compile("\\bTODO\\b");

        /** Longest detail a review-thread finding carries, so a ping bullet stays short. */
        private static final int MAX_DETAIL_LENGTH = 120;

        /**
         * Returns the finding for an unresolved review thread, anchored at its
         * first comment, as {@link #reviewComment} builds it from that comment.
         *
         * @param thread the review thread
         * @return the finding
         */
        public static Finding of(ReviewThread thread) {
            return reviewComment(thread.path(), thread.line(), thread.url(), thread.body());
        }

        /**
         * Returns the finding for an unresolved review comment, anchored at that comment,
         * whose detail is the first non-blank line of its body, shortened to
         * {@value #MAX_DETAIL_LENGTH} characters.
         *
         * @param path the file the comment is anchored to
         * @param line the comment's line, or {@code 0} when it has none
         * @param url  the comment's URL
         * @param body the comment's Markdown body; may be {@code null}
         * @return the finding
         */
        public static Finding reviewComment(String path, int line, String url, String body) {
            String detail = null;
            if (body != null) {
                for (String bodyLine : body.split("\n", -1)) {
                    String trimmed = bodyLine.strip();
                    if (!trimmed.isEmpty()) {
                        detail = trimmed.length() <= MAX_DETAIL_LENGTH ? trimmed
                                : trimmed.substring(0, MAX_DETAIL_LENGTH - 3) + "...";
                        break;
                    }
                }
            }
            return new Finding(path, line, url, detail);
        }

        /**
         * Returns one finding per added line of {@code patch} that carries a
         * {@code TODO} marker, at its new-file line number. New-file line numbers
         * are tracked from each hunk header; removed lines do not advance them.
         *
         * <p>The patch is the {@code patch} field of a pull request's file listing:
         * hunk bodies only, with no {@code diff --git}/{@code ---}/{@code +++} file
         * headers. Every {@code +} line is therefore an added line — including one
         * whose content itself begins with {@code ++} — and must be examined.</p>
         *
         * @param path    the file the patch belongs to (its new name when renamed)
         * @param patch   the GitHub file-patch body (hunks only, no file headers)
         * @param blobUrl the URL of the file at the PR head, to which each
         *                finding's {@code #L<line>} anchor is appended; may be
         *                {@code null}, in which case findings carry no link
         * @return the added TODO lines, in patch order
         */
        public static List<Finding> addedTodos(String path, String patch, String blobUrl) {
            List<Finding> todos = new ArrayList<>();
            int newLine = 0;
            for (String line : patch.split("\n", -1)) {
                if (line.startsWith("@@")) {
                    Matcher matcher = HUNK_HEADER.matcher(line);
                    if (matcher.find()) newLine = Integer.parseInt(matcher.group(1));
                    continue;
                }
                if (line.startsWith("+")) {
                    if (TODO_MARKER.matcher(line).find()) {
                        String url = blobUrl == null ? null : blobUrl + "#L" + newLine;
                        todos.add(new Finding(path, newLine, url, null));
                    }
                    newLine++;
                } else if (line.startsWith("-")) {
                    // A removed line: not present in the new file; does not advance.
                    continue;
                } else if (!line.startsWith("\\")) {
                    // A context line advances the new-file counter; a
                    // "\ No newline at end of file" marker does not.
                    newLine++;
                }
            }
            return todos;
        }

        /**
         * Renders the finding as one Markdown bullet, e.g.
         * {@code - `path:line` — detail (<url>)}.
         *
         * @return the bullet line
         */
        public String toBullet() {
            StringBuilder line = new StringBuilder("- `").append(path);
            if (this.line > 0) line.append(':').append(this.line);
            line.append('`');
            if (detail != null && !detail.isBlank()) line.append(" — ").append(detail.strip());
            if (url != null && !url.isBlank()) line.append(" (").append(url).append(')');
            return line.toString();
        }
    }
}
