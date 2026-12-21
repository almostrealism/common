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

package io.flowtree.channel;

import io.flowtree.JsonFieldExtractor;
import io.flowtree.workstream.WorkspaceEntry;
import org.almostrealism.io.SystemUtils;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

/**
 * The ar-memory server, as the controller reaches it over its HTTP API.
 *
 * <p>The controller writes to ar-memory for two reasons: it stores workstream
 * messages as memories, and it tells ar-memory which workspaces exist so that
 * workspace-scoped tokens and channel reads can be checked against the real
 * set. Every request carries the controller's bearer token when one is
 * configured ({@code AR_MEMORY_TOKEN}, falling back to
 * {@code AR_MEMORY_AUTH_TOKEN}) together with {@link #SCOPE_HEADER}, because
 * the controller's token is a delegating one. A failed request is reported to the caller as
 * a description, never thrown: ar-memory being down must not stop the
 * controller.</p>
 */
public class MemoryService {

    /**
     * The header in which a delegating ar-memory token states the workspace
     * scope it acts with. ar-memory gives a delegating token that sends no
     * such header an empty scope, which would refuse every channel write and
     * the workspace push, so the controller always sends it with its token.
     */
    public static final String SCOPE_HEADER = "X-AR-Workspace-Scopes";

    /**
     * The scope the controller asserts: every workspace. The controller is the
     * authority on workspaces, and it checks that a channel write belongs to
     * the sender's workspace before it stores anything; ar-memory still
     * intersects this with the scope configured for the controller's token.
     */
    public static final String ALL_WORKSPACES = "*";

    /** Connect timeout of every request. */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);

    /** Deadline of a whole request. */
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);

    /** The server's base URL without a trailing slash. */
    private final String baseUrl;

    /** The bearer token, or {@code null} when ar-memory runs without one. */
    private final String authToken;

    /** Sends the requests, over HTTP/1.1 so no protocol upgrade is attempted. */
    private final HttpClient client;

    /**
     * Creates a client for the ar-memory server at {@code baseUrl}.
     *
     * @param baseUrl   the server's base URL, e.g. {@code http://localhost:8020}
     * @param authToken the bearer token, or {@code null}/empty when there is none
     */
    public MemoryService(String baseUrl, String authToken) {
        this.baseUrl = baseUrl == null ? "" : baseUrl.replaceAll("/+$", "");
        this.authToken = authToken == null || authToken.isEmpty() ? null : authToken;
        this.client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(CONNECT_TIMEOUT)
                .build();
    }

    /**
     * Creates a client whose token comes from the controller's environment:
     * {@code AR_MEMORY_TOKEN}, or {@code AR_MEMORY_AUTH_TOKEN} when that is unset.
     *
     * @param baseUrl the server's base URL
     * @return the client
     */
    public static MemoryService fromEnvironment(String baseUrl) {
        String token = SystemUtils.getProperty("AR_MEMORY_TOKEN");
        if (token == null || token.isEmpty()) token = SystemUtils.getProperty("AR_MEMORY_AUTH_TOKEN");
        return new MemoryService(baseUrl, token);
    }

    /** Returns whether a server URL is configured. */
    public boolean isConfigured() {
        return !baseUrl.isEmpty();
    }

    /**
     * Stores one memory through {@code POST /api/memory/store}.
     *
     * @param payload the JSON request body
     * @return {@code null} on success, or a description of the failure
     */
    public String store(String payload) {
        return send("POST", "/api/memory/store", payload);
    }

    /**
     * Replaces ar-memory's set of known workspaces through
     * {@code PUT /api/workspaces}.
     *
     * @param workspaces every workspace the controller knows
     * @return {@code null} on success, or a description of the failure
     */
    public String putWorkspaces(List<WorkspaceEntry> workspaces) {
        StringBuilder body = new StringBuilder("{\"workspaces\":[");
        boolean first = true;
        for (WorkspaceEntry ws : workspaces) {
            if (ws.getId() == null || ws.getId().isEmpty()) continue;
            if (!first) body.append(",");
            first = false;
            String name = ws.getName() == null || ws.getName().isEmpty() ? ws.getId() : ws.getName();
            body.append("{\"id\":\"").append(JsonFieldExtractor.escapeJson(ws.getId()))
                    .append("\",\"name\":\"").append(JsonFieldExtractor.escapeJson(name)).append("\"}");
        }
        body.append("]}");
        return send("PUT", "/api/workspaces", body.toString());
    }

    /**
     * Tells ar-memory a workspace was renamed, through
     * {@code POST /api/workspaces/{oldId}/rename}, so memories and tokens
     * scoped to it follow the new id.
     *
     * @param oldId the previous id
     * @param newId the new id
     * @return {@code null} on success, or a description of the failure
     */
    public String renameWorkspace(String oldId, String newId) {
        return send("POST", "/api/workspaces/" + URLEncoder.encode(oldId, StandardCharsets.UTF_8).replace("+", "%20") + "/rename",
                "{\"newId\":\"" + JsonFieldExtractor.escapeJson(newId) + "\"}");
    }

    /**
     * Sends one JSON request.
     *
     * @param method the HTTP method
     * @param path   the path below the base URL
     * @param body   the JSON body
     * @return {@code null} on a 2xx reply, or a description of the failure
     */
    private String send(String method, String path, String body) {
        if (!isConfigured()) return "memory server URL not configured";
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                    .timeout(REQUEST_TIMEOUT)
                    .header("Content-Type", "application/json; charset=utf-8")
                    .method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            if (authToken != null) {
                request.header("Authorization", "Bearer " + authToken);
                request.header(SCOPE_HEADER, ALL_WORKSPACES);
            }
            HttpResponse<String> reply = client.send(request.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (reply.statusCode() >= 200 && reply.statusCode() < 300) return null;
            String text = reply.body() == null ? "" : reply.body();
            return "memory server returned " + reply.statusCode()
                    + (text.isEmpty() ? "" : ": " + (text.length() > 200 ? text.substring(0, 200) : text));
        } catch (IOException | IllegalArgumentException e) {
            return "memory server unreachable: " + e.getMessage();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "interrupted while contacting the memory server";
        }
    }
}
