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
import io.flowtree.slack.NotifierRegistry;

import java.io.IOException;
import java.util.List;
import java.util.function.Function;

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

    /** Final path segment of the write-recording route. */
    private static final String USE_SUFFIX = "/use";

    /** Final path segment of the channel-message send route. */
    private static final String MESSAGES_SUFFIX = "/messages";

    /** Final path segment of the channel conversation read route. */
    private static final String MAILBOX_SUFFIX = "/mailbox";

    /** The channel registry, or {@code null} when the controller has no data directory. */
    private final ChannelRegistry registry;

    /** Supplies the live workstreams, for subscriber counts. */
    private final NotifierRegistry notifiers;

    /** Reads the POST body from a NanoHTTPD session. */
    private final Function<IHTTPSession, String> readBody;

    /** Builds a 400 error response with the given message. */
    private final Function<String, Response> errorResponse;

    /** The channel conversation handler, or {@code null} when none is open. */
    private final ChannelMessageHandler messages;

    /**
     * Creates a handler over a registry.
     *
     * @param registry      the channel registry, or {@code null} when none is open
     * @param notifiers     the workspace notifier registry, for subscriber counts
     * @param messages      the channel conversation handler, or {@code null}
     * @param readBody      body reader supplied by the parent endpoint
     * @param errorResponse 400-error response factory
     */
    ChannelEndpointHandler(ChannelRegistry registry, NotifierRegistry notifiers,
                           ChannelMessageHandler messages,
                           Function<IHTTPSession, String> readBody,
                           Function<String, Response> errorResponse) {
        this.registry = registry;
        this.messages = messages;
        this.notifiers = notifiers;
        this.readBody = readBody;
        this.errorResponse = errorResponse;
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
            return errorResponse.apply("The channel registry is not available on this controller");
        }
        if (uri.equals(URL_PREFIX)) {
            if (!Method.GET.equals(session.getMethod())) {
                return errorResponse.apply("Use GET " + URL_PREFIX + "?workspaceId=...");
            }
            return list(RequestParameters.first(session, "workspaceId", null));
        }
        String rest = uri.substring(URL_PREFIX.length() + 1);
        Response conversation = conversation(rest, session);
        if (conversation != null) return conversation;
        if (!Method.POST.equals(session.getMethod())) {
            return errorResponse.apply("Use POST for " + URL_PREFIX + "/{workspaceId}/{name}");
        }
        boolean use = rest.endsWith(USE_SUFFIX);
        if (use) rest = rest.substring(0, rest.length() - USE_SUFFIX.length());
        String[] parts = rest.split("/");
        if (parts.length != 2 || parts[0].isEmpty() || parts[1].isEmpty()) {
            return errorResponse.apply("Expected " + URL_PREFIX + "/{workspaceId}/{name}[/use]");
        }
        String body = readBody.apply(session);
        if (body == null) return errorResponse.apply("Failed to read request body");
        try {
            ChannelName name = ChannelName.of(parts[1]);
            return use ? use(parts[0], name, body) : update(parts[0], name, body);
        } catch (IllegalArgumentException | IllegalStateException e) {
            return errorResponse.apply(e.getMessage());
        } catch (IOException e) {
            return json(Response.Status.INTERNAL_ERROR,
                    "{\"ok\":false,\"error\":" + FlowTreeApiEndpoint.escapeJsonValue(e.getMessage()) + "}");
        }
    }

    /**
     * Dispatches a channel conversation route to {@link ChannelMessageHandler}.
     *
     * @param rest    the path below {@link #URL_PREFIX}
     * @param session the HTTP session
     * @return the response, or {@code null} when {@code rest} is not a conversation route
     */
    private Response conversation(String rest, IHTTPSession session) {
        boolean send = rest.endsWith(MESSAGES_SUFFIX);
        if (!send && !rest.endsWith(MAILBOX_SUFFIX)) return null;
        String[] parts = rest.substring(0, rest.lastIndexOf('/')).split("/");
        Method expected = send ? Method.POST : Method.GET;
        if (parts.length != 2 || parts[0].isEmpty() || parts[1].isEmpty() || messages == null
                || !expected.equals(session.getMethod())) {
            if (Method.POST.equals(session.getMethod()) && readBody.apply(session) == null) {
                return errorResponse.apply("Failed to read request body");
            }
            return errorResponse.apply("Expected " + expected + " " + URL_PREFIX
                    + "/{workspaceId}/{name}" + (send ? MESSAGES_SUFFIX : MAILBOX_SUFFIX));
        }
        if (send) return messages.post(session, parts[0], parts[1]);
        try {
            return messages.read(session, parts[0], ChannelName.of(parts[1]));
        } catch (IllegalArgumentException e) {
            return errorResponse.apply(e.getMessage());
        }
    }

    /** Lists a workspace's channels. */
    private Response list(String workspaceId) {
        if (workspaceId == null || workspaceId.isEmpty()) {
            return errorResponse.apply("Missing required parameter: workspaceId");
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

    /** Changes a channel's description or archived flag. */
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
        int subscribers = notifiers.subscribersOf(workspaceId, channel.name()).size();
        return json(Response.Status.OK, "{\"ok\":true,\"channel\":" + channel.toJson(subscribers) + "}");
    }

    /** Builds a JSON response. */
    private static Response json(Response.Status status, String body) {
        return NanoHTTPD.newFixedLengthResponse(status, "application/json", body);
    }
}
