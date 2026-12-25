/*
 * Copyright 2026 Michael Murray
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.flowtree.github;

import com.fasterxml.jackson.databind.JsonNode;
import io.flowtree.git.RepositoryUrl;
import io.flowtree.slack.SlackText;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A pull request as GitHub's REST API renders it in a pull-request listing.
 *
 * <p>GitHub reports a merged pull request as {@code state: "closed"} with a
 * {@code merged_at} time, so "closed" alone does not say whether the work
 * landed. This type answers that question in one place.</p>
 *
 * @param json one element of a {@code GET /repos/{owner}/{repo}/pulls} response
 */
public record PullRequest(JsonNode json) {

    /** Matches the trailing {@code /pull/{number}} (or {@code /pulls/{number}}) of a PR URL. */
    private static final Pattern URL_NUMBER = Pattern.compile(".*/pulls?/(\\d+)/?$");

    /**
     * Extracts the pull-request number from a GitHub pull-request URL, such as
     * {@code https://github.com/owner/repo/pull/123}. This is the number as it
     * appears in the HTML URL ({@link #htmlUrl()}), the counterpart to
     * {@link #number()} which reads it from a listing's JSON.
     *
     * @param url the pull-request URL, or {@code null}
     * @return the number, or {@code -1} when the URL carries none
     */
    public static int numberFromUrl(String url) {
        if (url == null) {
            return -1;
        }
        Matcher matcher = URL_NUMBER.matcher(url);
        return matcher.matches() ? Integer.parseInt(matcher.group(1)) : -1;
    }

    /**
     * Extracts the {@code owner/repo} slug of the repository a GitHub
     * pull-request URL belongs to, such as {@code acme/app} from
     * {@code https://github.com/acme/app/pull/123}. This is the repository the
     * {@link #numberFromUrl(String) number} identifies a pull request within,
     * so when only a primary pull request's URL is known its owner/repo (and,
     * through that, the org whose token addresses it) can be recovered without
     * the auto-PR context that would otherwise carry them.
     *
     * <p>The trailing {@code /pull/{n}} (or {@code /pulls/{n}}) is stripped and
     * the remainder is parsed by {@link RepositoryUrl}, so a URL hosted
     * anywhere but {@code github.com} — or on a look-alike host — yields
     * {@code null} rather than a slug that would address an unrelated
     * repository.</p>
     *
     * @param url the pull-request URL, or {@code null}
     * @return the {@code owner/repo} slug, or {@code null} when the URL carries
     *         no pull-request number or is not a GitHub repository URL
     */
    public static String ownerRepoFromUrl(String url) {
        if (numberFromUrl(url) < 0) {
            return null;
        }
        String repoUrl = url.substring(0, url.lastIndexOf("/pull"));
        return new RepositoryUrl(repoUrl).getGitHubSlug();
    }

    /**
     * Reports whether {@code other} is this same pull request: the same number
     * in the same repository, as read from each one's {@link #htmlUrl()}. A
     * branch's listing and a webhook payload describe one pull request by
     * different JSON, so identity is decided by these two values alone.
     *
     * @param other the pull request to compare with, or {@code null}
     * @return {@code true} when both name a repository and a number and they
     *         agree, ignoring the case of the repository
     */
    public boolean isSamePullRequest(PullRequest other) {
        if (other == null) return false;
        String repository = ownerRepoFromUrl(htmlUrl());
        return repository != null && number() == other.number()
                && repository.equalsIgnoreCase(ownerRepoFromUrl(other.htmlUrl()));
    }

    /**
     * Reports whether the pull request was merged.
     *
     * @return {@code true} when the pull request has a merge time
     */
    public boolean isMerged() {
        JsonNode mergedAt = json.path("merged_at");
        return !mergedAt.isMissingNode() && !mergedAt.isNull() && !mergedAt.asText().isEmpty();
    }

    /**
     * Returns when the pull request was merged.
     *
     * @return the {@code merged_at} time, or {@code null} when it is not
     *         merged or the time is not an ISO-8601 instant
     */
    public Instant mergedAt() {
        return instant("merged_at");
    }

    /**
     * Reports whether the pull request is still open.
     *
     * @return {@code true} when GitHub reports the state {@code open}
     */
    public boolean isOpen() {
        return "open".equals(json.path("state").asText(""));
    }

    /**
     * Reports whether the pull request was closed without being merged.
     *
     * @return {@code true} when it is closed and has no merge time
     */
    public boolean isClosedUnmerged() {
        return "closed".equals(json.path("state").asText("")) && !isMerged();
    }

    /**
     * Reports whether the listing says what state the pull request is in:
     * {@code open} or {@code closed}. A pull request whose state is absent or
     * unrecognised is neither known to be open nor known to be finished.
     *
     * @return {@code true} when the state is {@code open} or {@code closed}
     */
    public boolean hasReadableState() {
        String state = json.path("state").asText("");
        return "open".equals(state) || "closed".equals(state);
    }

    /**
     * Returns the pull request's number.
     *
     * @return the number, or {@code 0} when the listing omits it
     */
    public int number() {
        return json.path("number").asInt();
    }

    /**
     * Returns when the pull request was last updated. Opening, merging,
     * closing, pushing to or commenting on it all move this time forward.
     *
     * @return the {@code updated_at} time, or {@code null} when the listing
     *         omits it or it is not an ISO-8601 instant
     */
    public Instant updatedAt() {
        return instant("updated_at");
    }

    /**
     * Reads a time field of the listing.
     *
     * @param field the field name, such as {@code updated_at}
     * @return the time, or {@code null} when the field is absent, null, or
     *         not an ISO-8601 instant
     */
    private Instant instant(String field) {
        JsonNode node = json.path(field);
        String text = node.isNull() ? "" : node.asText("");
        if (text.isEmpty()) return null;
        try {
            return Instant.parse(text);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /**
     * Returns the pull request's HTML URL — the page a human opens.
     *
     * @return the {@code html_url}, or {@code null} when the listing omits it
     */
    public String htmlUrl() {
        return json.path("html_url").asText(null);
    }

    /**
     * Returns the pull request's title.
     *
     * @return the {@code title}, or an empty string when the listing omits it
     */
    public String title() {
        return json.path("title").asText("");
    }

    /**
     * Returns the pull request's body.
     *
     * @return the {@code body}, or an empty string when the listing omits it
     */
    public String body() {
        return json.path("body").asText("");
    }

    /**
     * Returns the pull request as a Slack mrkdwn link labelled with its number,
     * such as {@code <https://github.com/o/r/pull/7|PR #7>}, with the title appended.
     *
     * <p>The title is contributor-controlled text, so it is escaped for Slack
     * before being appended: a title such as {@code <!channel>} would otherwise
     * notify the whole channel, and bare {@code <}/{@code >} would be read as
     * link markup. The generated link markup itself is assembled from the
     * already-safe URL and label, so it is left intact.</p>
     *
     * @return the link, or the bare label when the URL is absent
     */
    public String slackLink() {
        String label = "PR #" + number();
        String url = htmlUrl();
        String link = url == null || url.isEmpty() ? label : "<" + url + "|" + label + ">";
        return title().isEmpty() ? link : link + " (" + new SlackText(title()).escaped() + ")";
    }

    /**
     * Returns the name of the branch the pull request proposes to merge.
     *
     * @return the {@code head.ref}, or {@code null} when absent
     */
    public String headBranch() {
        return json.path("head").path("ref").asText(null);
    }

    /**
     * Returns the commit at the head of the pull request.
     *
     * @return the {@code head.sha}, or {@code null} when absent
     */
    public String headSha() {
        return json.path("head").path("sha").asText(null);
    }

    /**
     * Returns the clone URL of the repository that holds the head branch. For
     * a pull request from a fork this is the fork, not the base repository.
     *
     * @return the {@code head.repo.clone_url}, or {@code null} when absent
     *         (GitHub omits the repository of a deleted fork)
     */
    public String headRepoUrl() {
        return json.path("head").path("repo").path("clone_url").asText(null);
    }

    /**
     * Returns whether the head branch is known to live in a repository other
     * than {@code ownerRepo}, as it does for a pull request from a fork. A
     * pull request whose head repository GitHub omits (a deleted fork) is not
     * reported as one, since nothing shows it is from elsewhere.
     *
     * @param ownerRepo the {@code owner/repo} the pull request was listed on
     * @return {@code true} when {@code head.repo.full_name} is present and
     *         names a different repository, ignoring case
     */
    public boolean isFromOtherRepository(String ownerRepo) {
        String headRepo = json.path("head").path("repo").path("full_name").asText(null);
        return headRepo != null && !headRepo.equalsIgnoreCase(ownerRepo);
    }

    /**
     * Returns the name of the branch the pull request merges into.
     *
     * @return the {@code base.ref}, or {@code null} when absent
     */
    public String baseBranch() {
        return json.path("base").path("ref").asText(null);
    }

    /**
     * Returns the base branch as a Slack inline code span, safe to drop into
     * message text. A git ref name is contributor-controlled and may contain a
     * backtick — the one character that would close the span and let the
     * remainder be read as active mrkdwn, such as the mention {@code <!channel>}
     * or link markup. Every backtick is removed so the content cannot break
     * out; inside a code span Slack renders all other characters literally, so
     * no further escaping is needed.
     *
     * @return the base branch wrapped in backticks with any backticks removed
     *         from the name, or an empty string when the base branch is absent
     */
    public String baseBranchCode() {
        String base = baseBranch();
        return base == null ? "" : "`" + base.replace("`", "") + "`";
    }

    /**
     * Returns the login of the user who merged the pull request.
     *
     * @return the {@code merged_by.login}, or {@code null} when it is not
     *         merged or the payload omits it
     */
    public String mergedBy() {
        return json.path("merged_by").path("login").asText(null);
    }
}
