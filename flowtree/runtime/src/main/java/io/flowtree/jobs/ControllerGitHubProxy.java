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
import org.almostrealism.io.ConsoleFeatures;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * The GitHub API as a job's worker reaches it: through the controller's
 * {@code /api/github/proxy} endpoint, which holds the per-org tokens from the
 * {@code githubOrgs} section of {@code workstreams.yaml}. A worker never holds
 * a GitHub credential of its own, so every GitHub read a job makes goes through
 * this proxy.
 *
 * <p>The controller is located from the job's workstream URL by stripping its
 * {@code /api/workstreams/...} suffix, and wraps each GitHub response as
 * {@code {"status": 200, "body": <github-json>}}; {@link #request} unwraps it.
 * Every failure — no controller, a transport error, a non-200 from either the
 * proxy or GitHub — is reported as {@code null} and logged, so a caller can
 * treat "GitHub could not be asked" separately from an empty answer.</p>
 *
 * <p>Not {@code final}: a test overrides {@link #request} to stand in for
 * GitHub without a network.</p>
 *
 * @author Michael Murray
 */
public class ControllerGitHubProxy implements ConsoleFeatures {

    /** Jackson mapper for the proxy's response envelope. */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Connect and read timeout of each proxied request, in milliseconds. */
    private static final int TIMEOUT_MILLIS = 15000;

    /** The workstream URL the controller is located from; may be {@code null}. */
    private final String workstreamUrl;

    /**
     * Creates a proxy client for the controller that owns {@code workstreamUrl}.
     *
     * @param workstreamUrl the job's workstream URL, or {@code null} when the
     *                      job has none (every request then answers {@code null})
     */
    public ControllerGitHubProxy(String workstreamUrl) {
        this.workstreamUrl = workstreamUrl;
    }

    /**
     * Issues a GitHub {@code GET}.
     *
     * @param org     the GitHub org whose token the controller should use
     * @param apiPath the GitHub API path, e.g. {@code /repos/owner/repo/pulls}
     * @return the GitHub response body, or {@code null} on any failure
     */
    public JsonNode get(String org, String apiPath) {
        return request("GET", org, apiPath, null);
    }

    /**
     * Issues a GitHub GraphQL query.
     *
     * @param org  the GitHub org whose token the controller should use
     * @param body the GraphQL request body ({@code {"query": ..., "variables": ...}})
     * @return the GraphQL response body, or {@code null} on any failure
     */
    public JsonNode graphQl(String org, String body) {
        return request("POST", org, "/graphql", body);
    }

    /**
     * Sends one request through the controller's proxy and unwraps GitHub's
     * response from the proxy envelope.
     *
     * @param method  {@code GET} or {@code POST}
     * @param org     the GitHub org whose token the controller should use
     * @param apiPath the GitHub API path
     * @param body    the request body for a {@code POST}, or {@code null}
     * @return the GitHub response body, or {@code null} on any failure
     */
    protected JsonNode request(String method, String org, String apiPath, String body) {
        if (workstreamUrl == null || workstreamUrl.isEmpty()) {
            log("No workstream URL available, cannot query GitHub for " + apiPath);
            return null;
        }
        try {
            String controllerBase = WorkspaceResolver.extractControllerBaseUrl(
                    WorkspaceResolver.resolveWorkstreamUrl(workstreamUrl));
            if (controllerBase == null) {
                log("Cannot derive controller base from workstream URL: " + workstreamUrl);
                return null;
            }
            String proxyUrl = controllerBase + "/api/github/proxy?url="
                    + URLEncoder.encode(apiPath, StandardCharsets.UTF_8);
            if (org != null && !org.isEmpty()) {
                proxyUrl += "&org=" + URLEncoder.encode(org, StandardCharsets.UTF_8);
            }

            HttpURLConnection conn = (HttpURLConnection) URI.create(proxyUrl).toURL().openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(TIMEOUT_MILLIS);
            conn.setReadTimeout(TIMEOUT_MILLIS);
            if (body != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body.getBytes(StandardCharsets.UTF_8));
                }
            }

            int responseCode = conn.getResponseCode();
            if (responseCode != 200) {
                String errorBody = conn.getErrorStream() != null
                        ? new String(conn.getErrorStream().readAllBytes(), StandardCharsets.UTF_8) : "";
                log("GitHub proxy returned " + responseCode + " for " + apiPath + ": " + errorBody);
                return null;
            }
            JsonNode envelope = MAPPER.readTree(
                    new String(conn.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
            int githubStatus = envelope.path("status").asInt(0);
            if (githubStatus != 200) {
                log("GitHub returned status " + githubStatus + " for " + apiPath);
                return null;
            }
            JsonNode payload = envelope.get("body");
            return payload == null || payload.isNull() ? null : payload;
        } catch (Exception e) {
            log("GitHub proxy request for " + apiPath + " failed: " + e.getMessage());
            return null;
        }
    }
}
