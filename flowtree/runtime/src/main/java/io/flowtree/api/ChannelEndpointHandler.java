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

package io.flowtree.api;

import fi.iki.elonen.NanoHTTPD;
import fi.iki.elonen.NanoHTTPD.IHTTPSession;
import fi.iki.elonen.NanoHTTPD.Method;
import fi.iki.elonen.NanoHTTPD.Response;
import io.flowtree.JsonFieldExtractor;
import io.flowtree.channel.ChannelName;
import io.flowtree.channel.ChannelRegistry;
import io.flowtree.github.GitHubProxyHandler;
import io.flowtree.slack.NotifierRegistry;

import java.io.IOException;
import java.util.List;

/**
 * Serves the FlowTree memory channel registry for {@link FlowTreeApiEndpoint}.
 *
 * <ul>
 *   <li>{@code GET /api/channels?workspaceId=W} lists a workspace's channels,
 *       each with its {@code subscriberCount}: the live workstreams of the
 *       workspace that subscribe to it.</li>
 *   <li>{@code POST /api/channels/{workspaceId}/{name}/use} records a write,
 *       creating the channel when it is unknown, and answers
 *       {@code {"ok":true,"created":bool,"archived":bool}} so the writer can
 *       refuse to write into an archived channel.</li>
 *   <li>{@code POST /api/channels/{workspaceId}/{name}} changes a channel's
 *       {@code description} or {@code archived} flag.</li>
 *   <li>{@code POST /api/channels/{workspaceId}/{name}/messages} and
 *       {@code GET /api/channels/{workspaceId}/{name}/mailbox} are the
 *       channel's conversation, served by {@link ChannelMessageHandler}.</li>
 * </ul>
 *
 * <p>A malformed name or a reached cap is a 400, an unknown channel a 404.</p>
 */
final class ChannelEndpointHandler {

    /** Path of the listing; the per-channel routes are below it. */
    static final String URL_PREFIX = "/api/channels";

    /**
     * Third path segment of the write-recording route. Routes are told apart
     * by their segment count, so a channel may itself be named {@code use},
     * {@code messages} or {@code mailbox}.
     */
    private static final String USE_ACTION = "use";

    /** Third path segment of the channel-message send route. */
    private static final String MESSAGES_ACTION = "messages";

    /** Third path segment of the channel conversation read route. */
    private static final String MAILBOX_ACTION = "mailbox";

    /** The channel registry, or {@code null} when the controller has no data directory. */
    private final ChannelRegistry registry;

    /** Supplies the live workstreams, for subscriber counts. */
    private final NotifierRegistry notifiers;

    /** Reads the request body of a NanoHTTPD session. */
    private final GitHubProxyHandler.BodyReader bodyReader;

    /** Builds the 400 response for a rejected request. */
    private final GitHubProxyHandler.ErrorResponder badRequest;

    /** The channel conversation handler, or {@code null} when none is open. */
    private final ChannelMessageHandler messages;

    /** Run after a request sets a channel's archived flag, so ar-memory learns it. */
    private final Runnable archivedChanged;

    /**
     * Creates a handler over a registry.
     *
     * @param registry        the channel registry, or {@code null} when none is open
     * @param notifiers       the workspace notifier registry, for subscriber counts
     * @param messages        the channel conversation handler, or {@code null}
     * @param archivedChanged run after a request sets a channel's archived flag
     * @param bodyReader      reads the request body of a session
     * @param badRequest      builds the 400 response for a rejected request
     */
    ChannelEndpointHandler(ChannelRegistry registry, NotifierRegistry notifiers,
                           ChannelMessageHandler messages, Runnable archivedChanged,
                           GitHubProxyHandler.BodyReader bodyReader,
                           GitHubProxyHandler.ErrorResponder badRequest) {
        this.registry = registry;
        this.messages = messages;
        this.archivedChanged = archivedChanged;
        this.notifiers = notifiers;
        this.bodyReader = bodyReader;
        this.badRequest = badRequest;
    }

    /**
     * Returns a response when {@code uri} is a channel route, {@code null}
     * otherwise so the caller keeps dispatching.
     *
     * @param uri     the request URI
     * @param session the HTTP session
     * @return the response, or {@code null} when the URI is not a channel route
     */
    Response handleIfMatches(String uri, IHTTPSession session) {
        if (uri == null || !(uri.equals(URL_PREFIX) || uri.startsWith(URL_PREFIX + "/"))) return null;
        if (registry == null || !registry.isOpen()) {
            return badRequest.respond("The channel registry is not available on this controller");
        }
        if (uri.equals(URL_PREFIX)) {
            if (!Method.GET.equals(session.getMethod())) {
                return badRequest.respond("Use GET " + URL_PREFIX + "?workspaceId=...");
            }
            return list(RequestParameters.first(session, "workspaceId", null));
        }
        String[] parts = uri.substring(URL_PREFIX.length() + 1).split("/", -1);
        String action = parts.length == 3 ? parts[2] : null;
        if (MESSAGES_ACTION.equals(action) || MAILBOX_ACTION.equals(action)) {
            return conversation(parts[0], parts[1], MESSAGES_ACTION.equals(action), session);
        }
        if (!Method.POST.equals(session.getMethod())) {
            return badRequest.respond("Use POST for " + URL_PREFIX + "/{workspaceId}/{name}");
        }
        String body = bodyReader.read(session);
        if (body == null) return badRequest.respond("Failed to read request body");
        boolean use = USE_ACTION.equals(action);
        if (!(parts.length == 2 || use) || parts[0].isEmpty() || parts[1].isEmpty()) {
            return badRequest.respond("Expected " + URL_PREFIX + "/{workspaceId}/{name}[/" + USE_ACTION + "]");
        }
        try {
            ChannelName name = ChannelName.of(parts[1]);
            return use ? use(parts[0], name, body) : update(parts[0], name, body);
        } catch (IllegalArgumentException | IllegalStateException e) {
            return badRequest.respond(e.getMessage());
        } catch (IOException e) {
            return json(Response.Status.INTERNAL_ERROR,
                    "{\"ok\":false,\"error\":" + FlowTreeApiEndpoint.escapeJsonValue(e.getMessage()) + "}");
        }
    }

    /**
     * Dispatches a channel conversation route to {@link ChannelMessageHandler}.
     *
     * @param workspaceId the workspace path segment
     * @param rawName     the channel name path segment
     * @param send        {@code true} for the send route, {@code false} for the mailbox read
     * @param session     the HTTP session
     * @return the response
     */
    private Response conversation(String workspaceId, String rawName, boolean send, IHTTPSession session) {
        Method expected = send ? Method.POST : Method.GET;
        if (workspaceId.isEmpty() || rawName.isEmpty() || messages == null
                || !expected.equals(session.getMethod())) {
            if (Method.POST.equals(session.getMethod()) && bodyReader.read(session) == null) {
                return badRequest.respond("Failed to read request body");
            }
            return badRequest.respond("Expected " + expected + " " + URL_PREFIX
                    + "/{workspaceId}/{name}/" + (send ? MESSAGES_ACTION : MAILBOX_ACTION));
        }
        if (send) return messages.post(session, workspaceId, rawName);
        try {
            return messages.read(session, workspaceId, ChannelName.of(rawName));
        } catch (IllegalArgumentException e) {
            return badRequest.respond(e.getMessage());
        }
    }

    /** Lists a workspace's channels. */
    private Response list(String workspaceId) {
        if (workspaceId == null || workspaceId.isEmpty()) {
            return badRequest.respond("Missing required parameter: workspaceId");
        }
        try {
            List<ChannelRegistry.Channel> channels = registry.list(workspaceId);
            StringBuilder json = new StringBuilder("{\"ok\":true,\"channels\":[");
            for (int i = 0; i < channels.size(); i++) {
                if (i > 0) json.append(",");
                ChannelRegistry.Channel channel = channels.get(i);
                json.append(channel.toJson(notifiers.subscribersOf(workspaceId, channel.name()).size()));
            }
            return json(Response.Status.OK, json.append("]}").toString());
        } catch (IOException e) {
            return json(Response.Status.INTERNAL_ERROR,
                    "{\"ok\":false,\"error\":" + FlowTreeApiEndpoint.escapeJsonValue(e.getMessage()) + "}");
        }
    }

    /** Records a write, creating the channel when unknown. */
    private Response use(String workspaceId, ChannelName name, String body) throws IOException {
        ChannelRegistry.Use result = registry.use(workspaceId, name,
                JsonFieldExtractor.extractString(body, "createdByWorkstream"),
                JsonFieldExtractor.extractString(body, "createdByJob"));
        return json(Response.Status.OK, "{\"ok\":true,\"created\":" + result.created()
                + ",\"archived\":" + result.channel().archived() + "}");
    }

    /**
     * Changes a channel's description or archived flag. Every request that
     * sets the archived flag passes the registry's archived channels on to
     * ar-memory, which refuses writes into an archived channel itself. The
     * push follows each such update rather than only an observed change, so
     * two concurrent updates of one channel cannot leave ar-memory holding
     * the state of the update that finished first. The controller wires the
     * push to {@link io.flowtree.channel.MemoryIntegration#requestPush()},
     * which schedules it off the request thread, so the response never waits
     * on ar-memory.
     */
    private Response update(String workspaceId, ChannelName name, String body) throws IOException {
        String description = JsonFieldExtractor.hasField(body, "description")
                ? JsonFieldExtractor.extractString(body, "description") : null;
        Boolean archived = JsonFieldExtractor.hasField(body, "archived")
                ? JsonFieldExtractor.extractBoolean(body, "archived") : null;
        ChannelRegistry.Channel channel = registry.update(workspaceId, name, description, archived);
        if (channel == null) {
            return json(Response.Status.NOT_FOUND, "{\"ok\":false,\"error\":"
                    + FlowTreeApiEndpoint.escapeJsonValue("Unknown channel '" + name + "' in workspace '"
                    + workspaceId + "'") + "}");
        }
        if (archived != null) archivedChanged.run();
        int subscribers = notifiers.subscribersOf(workspaceId, channel.name()).size();
        return json(Response.Status.OK, "{\"ok\":true,\"channel\":" + channel.toJson(subscribers) + "}");
    }

    /** Builds a JSON response. */
    private static Response json(Response.Status status, String body) {
        return NanoHTTPD.newFixedLengthResponse(status, "application/json", body);
    }
}
