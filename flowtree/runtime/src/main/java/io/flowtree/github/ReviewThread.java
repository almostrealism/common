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

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * One review thread of a pull request: its root comment, how many comments it
 * has, and its latest comment, as GitHub's GraphQL {@code reviewThreads}
 * connection reports them when queried with {@link #NODE_FIELDS}.
 *
 * <p>The thread knows whether an agent has answered it ({@link #isAnswered()}).
 * That is never decided by the login of whoever spoke last: agents post through
 * the owner's own account, so the owner's review comments and the agents'
 * replies share one login, and a login comparison would call every comment the
 * owner writes answered the moment it is written. Instead every reply the
 * reply tool posts ends with {@link #AGENT_REPLY_MARKER}, a hidden HTML comment,
 * and a thread is answered only when it has a reply after its root and its
 * latest comment ends with that marker. The same rule is implemented by
 * {@code tools/mcp/manager/review_threads.py} and
 * {@code tools/ci/review_thread_state.py}; all three are driven by
 * {@code tools/ci/testdata/review-thread-cases.json}.</p>
 *
 * @param resolved     whether the thread is resolved
 * @param commentCount the thread's comments, root included
 * @param path         the file the root comment is anchored to
 * @param line         the root comment's line, or {@code 0} when it has none
 * @param url          the root comment's link, which identifies the thread
 * @param author       the root comment's author login, empty for a deleted account
 * @param body         the root comment's body
 * @param latestUrl    the latest comment's link (the root's when it has no reply)
 * @param latestBody   the latest comment's body (the root's when it has no reply)
 * @author Michael Murray
 */
public record ReviewThread(boolean resolved, int commentCount, String path, int line, String url,
                           String author, String body, String latestUrl, String latestBody) {

    /** The hidden HTML comment every agent reply ends with; GitHub renders it as nothing. */
    public static final String AGENT_REPLY_MARKER = "<!-- flowtree-agent-reply -->";

    /**
     * The GraphQL selection of one {@code reviewThreads} node that
     * {@link #from(JsonNode)} reads: the resolution state, the comment count,
     * the root comment and the latest comment.
     */
    public static final String NODE_FIELDS = "isResolved comments(first:1){totalCount nodes{url path line body"
            + " author{login}}} latest:comments(last:1){nodes{url body}}";

    /**
     * Reads one {@code reviewThreads} node selected with {@link #NODE_FIELDS}.
     * A node that does not carry everything the thread's state depends on — a
     * boolean {@code isResolved}, its comments as an array whose first entry is
     * an object with a link ({@code url}) whenever the thread has a comment, and
     * the latest comment, with its link, whenever it has a reply — cannot be
     * identified, or told apart from an answered or
     * resolved thread, so it is reported unreadable rather than guessed at. An
     * absent {@code totalCount} is taken as the number of comment nodes read.
     *
     * @param node the thread node
     * @return the thread, or {@code null} when the node is unreadable
     */
    public static ReviewThread from(JsonNode node) {
        if (node == null || !node.path("isResolved").isBoolean()) return null;
        JsonNode comments = node.path("comments");
        JsonNode nodes = comments.path("nodes");
        if (!nodes.isArray()) return null;
        JsonNode total = comments.path("totalCount");
        if (!total.isMissingNode() && (!total.isIntegralNumber() || total.asInt() < 0)) return null;
        int count = total.isMissingNode() ? nodes.size() : total.asInt();
        if (count == 0) {
            return new ReviewThread(node.path("isResolved").booleanValue(), 0, "", 0, null, "", "", null, "");
        }
        JsonNode root = nodes.path(0);
        if (!root.isObject() || !hasLink(root)) return null;
        JsonNode latest = node.path("latest").path("nodes").path(0);
        if (count > 1 && !(latest.isObject() && hasLink(latest))) return null;
        if (!latest.isObject()) latest = root;
        String latestUrl = hasLink(latest) ? latest.path("url").textValue() : root.path("url").textValue();
        return new ReviewThread(node.path("isResolved").booleanValue(), count,
                root.path("path").asText(""), root.path("line").asInt(0), root.path("url").textValue(),
                root.path("author").path("login").asText(""), root.path("body").asText(""),
                latestUrl, latest.path("body").asText(""));
    }

    /**
     * Returns whether a comment node carries a non-blank textual {@code url}.
     * A thread is identified by its root comment's link and its activity by its
     * latest comment's, so a comment without one would let the thread drop out
     * of both silently.
     *
     * @param comment a comment node
     * @return {@code true} when the comment has a link
     */
    private static boolean hasLink(JsonNode comment) {
        JsonNode url = comment.path("url");
        return url.isTextual() && !url.textValue().isBlank();
    }

    /**
     * Returns whether an agent has answered this thread: it has a reply after
     * its root, and its latest comment, trailing whitespace aside, ends with
     * {@link #AGENT_REPLY_MARKER} as every agent reply does. A comment that
     * merely quotes or mentions the marker is not an answer. A single-comment
     * thread never is, whoever wrote it.
     *
     * @return {@code true} when an agent spoke last
     */
    public boolean isAnswered() {
        return commentCount > 1 && latestBody != null
                && latestBody.stripTrailing().endsWith(AGENT_REPLY_MARKER);
    }

    /**
     * Returns whether this thread is waiting for an answer: it is unresolved,
     * has a comment, and no agent has answered it since its latest comment.
     *
     * @return {@code true} when the thread still needs a response
     */
    public boolean isWaiting() {
        return !resolved && commentCount > 0 && !isAnswered();
    }

    /**
     * Returns whether the account that opened this thread is one an agent is
     * expected to answer. CodeRabbit is not: it re-reviews on every comment, so
     * agents are told never to reply to it and its threads' only remedy is in
     * the code.
     *
     * @return {@code false} for a thread opened by CodeRabbit
     */
    public boolean expectsReply() {
        return author == null || !author.toLowerCase(Locale.ROOT).contains("coderabbit");
    }

    /**
     * Returns the identifiers a remediation pass's review activity records for
     * this unresolved thread: its root link, and, while it is waiting, its
     * latest comment's link too. A new comment on a waiting thread is then new
     * activity, while an agent's reply that answers it removes only the
     * latest-comment identifier, so it never looks new.
     *
     * @return the identifiers; empty for a resolved thread
     */
    public Set<String> activityIdentifiers() {
        Set<String> identifiers = new TreeSet<>();
        if (resolved || url == null) return identifiers;
        identifiers.add(url);
        if (isWaiting() && latestUrl != null) identifiers.add(latestUrl);
        return identifiers;
    }

    /**
     * Returns this thread as a finding anchored at its root comment.
     *
     * @return the finding
     */
    public PullRequestEscalation.Finding toFinding() {
        return PullRequestEscalation.Finding.reviewComment(path, line, url, body);
    }
}
