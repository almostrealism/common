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

import io.flowtree.jobs.ReviewThread;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * The unresolved review threads of a pull request, and whether the listing was
 * obtained completely and reliably. It is {@code complete} only when the
 * GraphQL query succeeded and returned every unresolved thread, each readable
 * as a {@link ReviewThread}; a transport failure, a result truncated at the
 * page limit, or a thread whose state cannot be read leaves it {@code false},
 * so the repeat check can tell "no open threads" from "could not list them".
 *
 * @param threads  the unresolved threads that were listed
 * @param complete whether that listing is the whole, reliably-read set
 * @author Michael Murray
 */
public record ReviewThreadListing(List<ReviewThread> threads, boolean complete) {

    /** The GraphQL query reading one page of a pull request's review threads. */
    private static final String THREADS_QUERY =
            "query($owner:String!,$name:String!,$number:Int!){repository(owner:$owner,name:$name)"
            + "{pullRequest(number:$number){reviewThreads(first:100){pageInfo{hasNextPage} nodes{"
            + ReviewThread.NODE_FIELDS + "}}}}}";

    /** Builds GraphQL request bodies. */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * Lists a pull request's unresolved review threads through the GraphQL API,
     * the only one that reports a thread's resolved state.
     *
     * @param github    the GitHub client
     * @param ownerRepo the {@code owner/repo} path component
     * @param number    the pull request number
     * @param token     the GitHub API bearer token
     * @return the listing; an empty, incomplete listing on any failure
     */
    static ReviewThreadListing read(GitHubProxyHandler github, String ownerRepo, int number, String token) {
        int slash = ownerRepo.indexOf('/');
        if (slash < 0) return new ReviewThreadListing(List.of(), false);
        ObjectNode body = MAPPER.createObjectNode();
        body.put("query", THREADS_QUERY);
        ObjectNode variables = body.putObject("variables");
        variables.put("owner", ownerRepo.substring(0, slash));
        variables.put("name", ownerRepo.substring(slash + 1));
        variables.put("number", number);
        return from(github.apiGraphQl(body.toString(), token));
    }

    /**
     * Parses the {@code reviewThreads} GraphQL response into a listing.
     *
     * <p>The listing is complete only when the response could be read, carried
     * no GraphQL {@code errors}, reported its pagination state, was not
     * truncated at the page limit, and every unresolved thread could be read: a
     * {@code null} root (a failed query), a response carrying a GraphQL
     * {@code errors} array (a partial result served with HTTP 200), a non-array
     * {@code nodes}, an absent or non-boolean {@code hasNextPage} (unknown
     * pagination), a {@code hasNextPage} truncation, or an unresolved thread
     * that is unreadable or has no first comment each marks it incomplete. A
     * thread dropped that way is omitted from {@link #threads()} but still
     * forces {@code complete} to {@code false}.</p>
     *
     * @param root the GraphQL response root, or {@code null} on a failed query
     * @return the listing, {@code complete} only when reliably whole
     */
    public static ReviewThreadListing from(JsonNode root) {
        List<ReviewThread> threads = new ArrayList<>();
        if (root == null) return new ReviewThreadListing(threads, false);
        JsonNode errors = root.path("errors");
        if (errors.isArray() && !errors.isEmpty()) {
            return new ReviewThreadListing(threads, false);
        }
        JsonNode reviewThreads = root.path("data").path("repository").path("pullRequest")
                .path("reviewThreads");
        JsonNode nodes = reviewThreads.path("nodes");
        if (!nodes.isArray()) return new ReviewThreadListing(threads, false);
        JsonNode hasNextPage = reviewThreads.path("pageInfo").path("hasNextPage");
        if (!hasNextPage.isBoolean()) return new ReviewThreadListing(threads, false);
        boolean complete = !hasNextPage.booleanValue();
        for (JsonNode node : nodes) {
            if (node.path("isResolved").asBoolean(false)) continue;
            ReviewThread thread = ReviewThread.from(node);
            if (thread == null || thread.commentCount() == 0) {
                complete = false;
                continue;
            }
            threads.add(thread);
        }
        return new ReviewThreadListing(Collections.unmodifiableList(threads), complete);
    }

    /**
     * Returns each listed thread as a finding anchored at its first comment.
     *
     * @return the findings, in listing order
     */
    public List<PullRequestEscalation.Finding> findings() {
        return threads.stream().map(PullRequestEscalation.Finding::of).toList();
    }

    /**
     * Returns the latest-comment links of the listed threads that are waiting
     * for an answer ({@link ReviewThread#isWaiting()}) from an account that
     * expects one ({@link ReviewThread#expectsReply()}).
     *
     * @return the links, sorted
     */
    public Set<String> unanswered() {
        Set<String> links = new TreeSet<>();
        for (ReviewThread thread : threads) {
            if (thread.isWaiting() && thread.expectsReply() && thread.latestUrl() != null) {
                links.add(thread.latestUrl());
            }
        }
        return links;
    }

    /**
     * Returns the review-activity identifiers of every listed thread
     * ({@link ReviewThread#activityIdentifiers()}).
     *
     * @return the identifiers, sorted
     */
    public Set<String> activityIdentifiers() {
        Set<String> identifiers = new TreeSet<>();
        threads.forEach(thread -> identifiers.addAll(thread.activityIdentifiers()));
        return identifiers;
    }
}
