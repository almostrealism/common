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
import io.flowtree.git.RepositoryUrl;
import io.flowtree.github.PullRequest;
import org.almostrealism.io.ConsoleFeatures;

import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * Detects open GitHub pull requests for a given branch by querying
 * the GitHub REST API.
 *
 * <p>This class extracts PR detection logic that was previously
 * embedded in {@link GitManagedJob}, making it reusable across
 * different job types and contexts.</p>
 *
 * <p>Authentication is resolved via the controller proxy endpoint
 * derived from the workstream URL. The controller uses per-org
 * tokens from the {@code githubOrgs} section of workstreams.yaml
 * to authenticate with the GitHub API.</p>
 *
 * <h2>Usage</h2>
 * <pre>{@code
 * PullRequestDetector detector = new PullRequestDetector();
 * Optional<String> prUrl = detector.detect(remoteUrl, "feature/my-branch", workstreamUrl);
 * prUrl.ifPresent(url -> log("Open PR: " + url));
 * }</pre>
 *
 * @author Michael Murray
 */
public class PullRequestDetector implements ConsoleFeatures {

    /** Jackson mapper for parsing GitHub API JSON responses. */
    private final ObjectMapper objectMapper;

    /**
     * Creates a new {@link PullRequestDetector} with a default
     * {@link ObjectMapper} for JSON parsing.
     */
    public PullRequestDetector() {
        this.objectMapper = new ObjectMapper();
    }

    /**
     * Detects an open pull request for the specified branch on a
     * GitHub repository.
     *
     * <p>The method first checks whether the remote URL points to
     * GitHub. If not, it returns {@link Optional#empty()}. It then
     * extracts the {@code owner/repo} from the URL and attempts to
     * query the GitHub REST API for an open PR whose head matches
     * the target branch.</p>
     *
     * <p>The request is proxied through the controller's GitHub proxy
     * endpoint using per-org tokens from workstreams.yaml.</p>
     *
     * @param remoteUrl     the git remote URL (SSH or HTTPS format)
     * @param targetBranch  the branch name to search for an open PR
     * @param workstreamUrl the workstream URL for controller proxy
     *                      fallback, or {@code null} if unavailable
     * @return an {@link Optional} containing the PR's {@code html_url}
     *         if an open PR was found, or empty otherwise
     */
    public Optional<String> detect(String remoteUrl, String targetBranch, String workstreamUrl) {
        try {
            String ownerRepo = extractOwnerRepo(remoteUrl);
            if (ownerRepo == null) {
                log("Could not extract owner/repo from remote URL: " + remoteUrl);
                return Optional.empty();
            }

            String owner = ownerRepo.split("/")[0];
            String apiPath = pullsHeadQueryPath(ownerRepo, owner, targetBranch, "open", 1);

            String responseBody = null;

            if (workstreamUrl != null && !workstreamUrl.isEmpty()) {
                responseBody = queryViaProxy(apiPath, workstreamUrl, owner);
            } else {
                log("No workstream URL available, cannot query GitHub API for PR");
                return Optional.empty();
            }

            return parsePrUrl(responseBody);
        } catch (Exception e) {
            log("Could not detect PR URL: " + e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * The state of the most relevant pull request whose head is a given branch,
     * used to decide whether a dependent-repo branch may be reused or must be
     * started fresh from its base branch.
     *
     * <p>A branch with an {@link #OPEN} pull request is the live companion of an
     * in-flight change and is reused. A {@link #MERGED} or {@link #CLOSED} one is
     * finished: its head is stale, so building a new change on it reopens landed
     * work and, when the branch is behind its base, breaks consumers that build
     * against it. {@link #NONE} means no pull request has ever named the branch,
     * and {@link #UNKNOWN} means GitHub could not be asked — the caller treats
     * the latter conservatively and reuses the branch rather than discarding
     * work on a failed lookup.</p>
     */
    public enum BranchPullRequestState {
        /** At least one open pull request has this branch as its head. */
        OPEN,
        /** No pull request is open, and the newest one for the branch merged. */
        MERGED,
        /** No pull request is open, and the newest one for the branch was closed unmerged. */
        CLOSED,
        /** No pull request has ever named this branch as its head. */
        NONE,
        /** GitHub could not be queried (no proxy, a transport error, or a non-GitHub remote). */
        UNKNOWN
    }

    /**
     * Resolves the {@link BranchPullRequestState} of {@code targetBranch} in the
     * GitHub repository named by {@code remoteUrl}.
     *
     * <p>Queries every pull request whose head is the branch ({@code state=all}),
     * so a merged or closed pull request is seen as well as an open one — the
     * open-only {@link #detect(String, String, String)} cannot tell a branch with
     * no pull request from one whose pull request has already landed. When any
     * pull request is open the branch is {@link BranchPullRequestState#OPEN};
     * otherwise the newest pull request decides between {@code MERGED} and
     * {@code CLOSED}; an empty listing is {@code NONE}; and any failure to reach
     * GitHub is {@code UNKNOWN}.</p>
     *
     * @param remoteUrl     the dependent repository's git remote URL
     * @param targetBranch  the branch whose pull-request state is wanted
     * @param workstreamUrl the workstream URL for controller proxy resolution,
     *                      or {@code null} if unavailable
     * @return the branch's pull-request state, never {@code null}
     */
    public BranchPullRequestState detectBranchState(String remoteUrl, String targetBranch,
            String workstreamUrl) {
        try {
            String ownerRepo = extractOwnerRepo(remoteUrl);
            if (ownerRepo == null) {
                log("Could not extract owner/repo from remote URL: " + remoteUrl);
                return BranchPullRequestState.UNKNOWN;
            }
            if (workstreamUrl == null || workstreamUrl.isEmpty()) {
                log("No workstream URL available, cannot query GitHub API for branch PR state");
                return BranchPullRequestState.UNKNOWN;
            }

            String owner = ownerRepo.split("/")[0];
            String apiPath = pullsHeadQueryPath(ownerRepo, owner, targetBranch, "all", 100);

            return classifyBranchState(queryViaProxy(apiPath, workstreamUrl, owner));
        } catch (Exception e) {
            log("Could not detect branch PR state: " + e.getMessage());
            return BranchPullRequestState.UNKNOWN;
        }
    }

    /**
     * Classifies a {@code GET /pulls?head=...&state=all} response body into a
     * {@link BranchPullRequestState}.
     *
     * <p>A {@code null} body is a failed query ({@code UNKNOWN}); so is a body
     * that is not a JSON array, since a proxy or API error object (or a
     * {@code null} literal) is not evidence that the branch has no pull request —
     * treating it as {@code NONE} could discard work on a branch behind its base.
     * An empty array is a branch with no pull request ({@code NONE}). An open pull
     * request wins outright; otherwise the newest pull request (GitHub returns the
     * listing newest-first) decides between {@code MERGED} and {@code CLOSED}.</p>
     *
     * @param responseBody the raw JSON array body, or {@code null} on failure
     * @return the classified state, never {@code null}
     */
    BranchPullRequestState classifyBranchState(String responseBody) {
        if (responseBody == null) {
            return BranchPullRequestState.UNKNOWN;
        }
        try {
            JsonNode root = objectMapper.readTree(responseBody);
            if (!root.isArray()) {
                return BranchPullRequestState.UNKNOWN;
            }
            if (root.isEmpty()) {
                return BranchPullRequestState.NONE;
            }
            for (JsonNode node : root) {
                if (new PullRequest(node).isOpen()) {
                    return BranchPullRequestState.OPEN;
                }
            }
            return new PullRequest(root.get(0)).isMerged()
                    ? BranchPullRequestState.MERGED : BranchPullRequestState.CLOSED;
        } catch (Exception e) {
            log("Failed to parse branch PR state response: " + e.getMessage());
            return BranchPullRequestState.UNKNOWN;
        }
    }

    /**
     * Builds the GitHub REST path listing pull requests whose head is
     * {@code owner:targetBranch}, with the branch name URL-encoded.
     *
     * <p>The branch segment is encoded because a ref may legitimately contain
     * {@code &} or {@code #}: left raw, the controller proxy decodes the outer
     * {@code url} parameter and the GitHub URL it then builds reads those
     * characters as query syntax or a fragment, so the lookup queries the wrong
     * branch or none at all. The {@code owner:} separator is deliberately left
     * literal so GitHub still parses the {@code head} filter.</p>
     *
     * @param ownerRepo    the {@code owner/repo} slug
     * @param owner        the repository owner, used as the {@code head} prefix
     * @param targetBranch the branch whose pull requests are listed
     * @param state        the {@code state} filter ({@code open} or {@code all})
     * @param perPage      the {@code per_page} page size
     * @return the GitHub API path, ready to be proxied
     */
    static String pullsHeadQueryPath(String ownerRepo, String owner,
            String targetBranch, String state, int perPage) {
        return "/repos/" + ownerRepo + "/pulls?head=" + owner + ":"
                + URLEncoder.encode(targetBranch, StandardCharsets.UTF_8)
                + "&state=" + state + "&per_page=" + perPage;
    }

    /**
     * Queries the GitHub API through the controller's proxy endpoint.
     *
     * <p>The controller base URL is derived from the workstream URL by
     * stripping the {@code /api/workstreams/...} suffix. The proxy
     * response wraps the GitHub response as
     * {@code {"status":200,"body":[...]}}.</p>
     *
     * @param apiPath       the GitHub API path to proxy
     * @param workstreamUrl the workstream URL used to resolve the
     *                      controller base
     * @param org           the GitHub organization name for token
     *                      resolution, or {@code null}
     * @return the unwrapped response body, or {@code null} on failure
     */
    private String queryViaProxy(String apiPath, String workstreamUrl, String org) {
        try {
            String resolvedUrl = WorkspaceResolver.resolveWorkstreamUrl(workstreamUrl);

            String controllerBase = WorkspaceResolver.extractControllerBaseUrl(resolvedUrl);
            if (controllerBase == null) {
                log("Cannot derive controller base from workstream URL: " + resolvedUrl);
                return null;
            }

            String proxyUrl = controllerBase + "/api/github/proxy?url="
                + URLEncoder.encode(apiPath, StandardCharsets.UTF_8);
            if (org != null && !org.isEmpty()) {
                proxyUrl += "&org=" + URLEncoder.encode(org, StandardCharsets.UTF_8);
            }

            HttpURLConnection conn = (HttpURLConnection) new URL(proxyUrl).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(10000);

            int responseCode = conn.getResponseCode();
            if (responseCode != 200) {
                String errorBody = "";
                if (conn.getErrorStream() != null) {
                    errorBody = new String(conn.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
                }
                log("GitHub proxy returned " + responseCode + " for PR query: " + errorBody);
                return null;
            }

            String proxyResponse = new String(conn.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode proxyRoot = objectMapper.readTree(proxyResponse);

            int ghStatus = proxyRoot.has("status") ? proxyRoot.get("status").asInt() : 0;
            if (ghStatus != 200) {
                log("GitHub proxy: GitHub returned status " + ghStatus);
                return null;
            }

            JsonNode bodyNode = proxyRoot.get("body");
            if (bodyNode != null) {
                return bodyNode.toString();
            }

            return null;
        } catch (Exception e) {
            log("GitHub proxy request failed: " + e.getMessage());
            return null;
        }
    }

    /**
     * Parses a GitHub PR list response and extracts the first PR's
     * {@code html_url}.
     *
     * <p>The response is expected to be a JSON array. The first element's
     * {@code html_url} field is validated to ensure it looks like a
     * legitimate GitHub pull request URL before being returned.</p>
     *
     * @param responseBody the raw JSON response body
     * @return an {@link Optional} containing the PR URL, or empty if
     *         the response is null, empty, or contains no valid PR
     */
    private Optional<String> parsePrUrl(String responseBody) {
        if (responseBody == null || responseBody.isEmpty()) {
            return Optional.empty();
        }

        try {
            JsonNode root = objectMapper.readTree(responseBody);
            if (root.isArray() && root.size() > 0) {
                JsonNode firstPr = root.get(0);
                JsonNode htmlUrlNode = firstPr.get("html_url");
                if (htmlUrlNode != null && htmlUrlNode.isTextual()) {
                    String prUrl = htmlUrlNode.asText();
                    if (prUrl.startsWith("https://github.com/") && prUrl.contains("/pull/")) {
                        return Optional.of(prUrl);
                    }
                }
            }
        } catch (Exception e) {
            log("Failed to parse PR response: " + e.getMessage());
        }

        return Optional.empty();
    }

    /**
     * Extracts the {@code owner/repo} string from a GitHub remote URL.
     *
     * <p>Supports both SSH ({@code git@github.com:owner/repo.git}) and
     * HTTPS ({@code https://github.com/owner/repo.git}) formats; the
     * parsing is {@link RepositoryUrl#getGitHubSlug()}. URLs whose
     * host is not exactly {@code github.com} are rejected, since the slug is
     * used to query the GitHub API — a substring check would let a look-alike
     * host such as {@code github.com.evil.example} through.</p>
     *
     * @param remoteUrl the git remote URL
     * @return the {@code owner/repo} string, or {@code null} if the
     *         URL is not a GitHub repository URL
     */
    static String extractOwnerRepo(String remoteUrl) {
        return new RepositoryUrl(remoteUrl).getGitHubSlug();
    }
}
