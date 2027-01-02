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

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * The ar-memory server, as the controller reaches it over its HTTP API.
 *
 * <p>The controller writes to ar-memory for two reasons: it stores workstream
 * messages as memories, and it tells ar-memory which workspaces exist so that
 * workspace-scoped tokens and channel reads can be checked against the real
 * set. Every request carries the controller's bearer token when one is
 * configured ({@code AR_MEMORY_TOKEN}, falling back to
 * {@code AR_MEMORY_AUTH_TOKEN}) together with {@link #SCOPE_HEADER}, because
 * the controller's token may be a delegating one. ar-memory accepts a
 * delegated scope only with a valid {@link #DELEGATION_HEADER}, an HMAC keyed
 * by {@code AR_MEMORY_DELEGATION_SECRET}, so the controller signs its claim
 * whenever that secret is configured. A failed request is reported to the
 * caller as a description, never thrown: ar-memory being down must not stop
 * the controller.</p>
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

    /**
     * The header carrying the signed delegation that proves a
     * {@link #SCOPE_HEADER} claim: {@code v1.<expires>.<hex HMAC-SHA256>},
     * the format {@code tools/mcp/common/memory_auth.py} defines.
     */
    public static final String DELEGATION_HEADER = "X-AR-Workspace-Delegation";

    /** How long a delegation this client signs stays valid. */
    public static final Duration DELEGATION_TTL = Duration.ofMinutes(5);

    /** Version tag of the signed message and of the delegation header value. */
    private static final String DELEGATION_VERSION = "v1";

    /** Connect timeout of every request. */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);

    /** Deadline of a whole request. */
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);

    /** The server's base URL without a trailing slash. */
    private final String baseUrl;

    /** The bearer token, or {@code null} when ar-memory runs without one. */
    private final String authToken;

    /** The secret that signs the scope claim, or {@code null} when none is configured. */
    private final String delegationSecret;

    /** Sends the requests, over HTTP/1.1 so no protocol upgrade is attempted. */
    private final HttpClient client;

    /**
     * Creates a client for the ar-memory server at {@code baseUrl}.
     *
     * @param baseUrl   the server's base URL, e.g. {@code http://localhost:8020}
     * @param authToken the bearer token, or {@code null}/empty when there is none
     */
    public MemoryService(String baseUrl, String authToken) {
        this(baseUrl, authToken, null);
    }

    /**
     * Creates a client for the ar-memory server at {@code baseUrl} that signs
     * its scope claim.
     *
     * @param baseUrl          the server's base URL, e.g. {@code http://localhost:8020}
     * @param authToken        the bearer token, or {@code null}/empty when there is none
     * @param delegationSecret the secret shared with ar-memory that signs the
     *                         scope claim, or {@code null}/empty when there is none
     */
    public MemoryService(String baseUrl, String authToken, String delegationSecret) {
        this.baseUrl = baseUrl == null ? "" : baseUrl.replaceAll("/+$", "");
        this.authToken = authToken == null || authToken.isEmpty() ? null : authToken;
        this.delegationSecret = delegationSecret == null || delegationSecret.isEmpty()
                ? null : delegationSecret;
        this.client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(CONNECT_TIMEOUT)
                .build();
    }

    /**
     * Creates a client whose credentials come from the controller's
     * environment: the token from {@code AR_MEMORY_TOKEN}, or
     * {@code AR_MEMORY_AUTH_TOKEN} when that is unset, and the delegation
     * secret from {@code AR_MEMORY_DELEGATION_SECRET}.
     *
     * @param baseUrl the server's base URL
     * @return the client
     */
    public static MemoryService fromEnvironment(String baseUrl) {
        String token = SystemUtils.getProperty("AR_MEMORY_TOKEN");
        if (token == null || token.isEmpty()) token = SystemUtils.getProperty("AR_MEMORY_AUTH_TOKEN");
        return new MemoryService(baseUrl, token, SystemUtils.getProperty("AR_MEMORY_DELEGATION_SECRET"));
    }

    /**
     * The {@link #DELEGATION_HEADER} value proving this client's claim of
     * {@link #ALL_WORKSPACES}, the {@link #SCOPE_HEADER} value every request
     * carries. The signature is the hex HMAC-SHA256, keyed by the delegation
     * secret, of {@code v1}, the scope header value and the expiry in Unix
     * seconds, joined by newlines.
     *
     * @param expires the expiry, in Unix seconds
     * @return {@code v1.<expires>.<hex signature>}, or {@code null} when no
     *         delegation secret is configured
     */
    public String delegation(long expires) {
        if (delegationSecret == null) return null;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(delegationSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] digest = mac.doFinal((DELEGATION_VERSION + "\n" + ALL_WORKSPACES + "\n" + expires)
                    .getBytes(StandardCharsets.UTF_8));
            return DELEGATION_VERSION + "." + expires + "." + HexFormat.of().formatHex(digest);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is unavailable", e);
        }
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
        return putWorkspaces(workspaces, Map.of());
    }

    /**
     * Replaces ar-memory's set of known workspaces, and the archived channels
     * of each, through {@code PUT /api/workspaces}. ar-memory refuses a write
     * into a channel it was last told is archived.
     *
     * @param workspaces       every workspace the controller knows
     * @param archivedChannels archived channel names by workspace id; a
     *                         workspace absent from the map has none
     * @return {@code null} on success, or a description of the failure
     */
    public String putWorkspaces(List<WorkspaceEntry> workspaces, Map<String, List<String>> archivedChannels) {
        StringBuilder body = new StringBuilder("{\"workspaces\":[");
        boolean first = true;
        for (WorkspaceEntry ws : workspaces) {
            if (ws.getId() == null || ws.getId().isEmpty()) continue;
            if (!first) body.append(",");
            first = false;
            String name = ws.getName() == null || ws.getName().isEmpty() ? ws.getId() : ws.getName();
            body.append("{\"id\":\"").append(JsonFieldExtractor.escapeJson(ws.getId()))
                    .append("\",\"name\":\"").append(JsonFieldExtractor.escapeJson(name))
                    .append("\",\"archivedChannels\":[");
            List<String> archived = archivedChannels.getOrDefault(ws.getId(), List.of());
            for (int i = 0; i < archived.size(); i++) {
                if (i > 0) body.append(",");
                body.append("\"").append(JsonFieldExtractor.escapeJson(archived.get(i))).append("\"");
            }
            body.append("]}");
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
                String proof = delegation(System.currentTimeMillis() / 1000 + DELEGATION_TTL.toSeconds());
                if (proof != null) request.header(DELEGATION_HEADER, proof);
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
