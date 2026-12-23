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
import fi.iki.elonen.NanoHTTPD.Response;
import io.flowtree.JsonFieldExtractor;
import io.flowtree.github.GitHubProxyHandler;
import io.flowtree.channel.ChannelName;
import io.flowtree.channel.ChannelRegistry;
import io.flowtree.channel.ChannelSubscriptions;
import io.flowtree.channel.MemoryIntegration;
import io.flowtree.channel.MemoryService;
import io.flowtree.slack.NotifierRegistry;
import io.flowtree.slack.SlackNotifier;
import io.flowtree.workstream.MailboxRegistry;
import io.flowtree.workstream.Workstream;
import io.flowtree.workstream.WorkstreamMailbox;
import org.almostrealism.io.ConsoleFeatures;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Handles the conversation of a FlowTree memory channel:
 * {@code POST /api/channels/{workspaceId}/{name}/messages} and
 * {@code GET /api/channels/{workspaceId}/{name}/mailbox}.
 *
 * <p>A message posted to a channel is appended to the channel's own mailbox,
 * archived to ar-memory with the channel as its destination, and copied into
 * the mailbox of every live workstream of the workspace that subscribes to the
 * channel, except the sender's. Each copy carries the channel and the sending
 * workstream as its {@link WorkstreamMailbox.Provenance}, so
 * {@code await_message} and {@code mailbox_peek} on a workstream see channel
 * traffic with no change to their cursors. A copy's {@code messageId} is
 * derived from the channel message's, so a retried send cannot deliver twice.
 * A subscription marked {@link ChannelSubscriptions#SLACK_SUFFIX} also posts
 * the copy to the subscriber's Slack channel as a bot message.</p>
 *
 * <p>Two limits apply: a message is at most {@link #MAX_TEXT_LENGTH}
 * characters, and one workstream may send at most
 * {@link #MAX_SENDS_PER_MINUTE} channel messages a minute (fan-out multiplies
 * every send). Over the rate limit the send is refused with HTTP 429 and
 * {@code retryAfterSeconds}.</p>
 *
 * <p>The mailbox read takes the same parameters as a workstream's
 * ({@link MailboxEndpointHandler}) and answers the same shape.</p>
 *
 * @author Michael Murray
 * @see MessageEndpointHandler
 */
public final class ChannelMessageHandler implements ConsoleFeatures {

    /** Longest channel message, the same bound {@code send_message} applies. */
    public static final int MAX_TEXT_LENGTH = 100_000;

    /** Channel messages one workstream may send per minute. */
    public static final int MAX_SENDS_PER_MINUTE = 30;

    /** Length of the rate-limit window. */
    private static final long WINDOW_MILLIS = 60_000L;

    /** The channel registry, which the channel must be live in. */
    private final ChannelRegistry registry;

    /** Resolves workstreams and their Slack notifiers. */
    private final NotifierRegistry notifiers;

    /** Holds the channel and workstream mailboxes. */
    private final MailboxRegistry mailboxes;

    /** The controller's memory integration, whose ar-memory server archives channel messages. */
    private final MemoryIntegration memory;

    /** Reads the request body of a NanoHTTPD session. */
    private final GitHubProxyHandler.BodyReader bodyReader;

    /** Builds the 400 response for a rejected request. */
    private final GitHubProxyHandler.ErrorResponder badRequest;

    /** Send times within the window, per sending workstream. */
    private final Map<String, Deque<Long>> sends = new ConcurrentHashMap<>();

    /**
     * Creates a handler.
     *
     * @param registry      the channel registry
     * @param notifiers     the workspace notifier registry
     * @param mailboxes     the mailbox registry
     * @param memory        the memory integration; {@code null}, or an
     *                      unconfigured server, skips archiving
     * @param bodyReader    reads the request body of a session
     * @param badRequest    builds the 400 response for a rejected request
     */
    ChannelMessageHandler(ChannelRegistry registry, NotifierRegistry notifiers,
                          MailboxRegistry mailboxes, MemoryIntegration memory,
                          GitHubProxyHandler.BodyReader bodyReader,
                          GitHubProxyHandler.ErrorResponder badRequest) {
        this.registry = registry;
        this.notifiers = notifiers;
        this.mailboxes = mailboxes;
        this.memory = memory;
        this.bodyReader = bodyReader;
        this.badRequest = badRequest;
    }

    /**
     * Handles a send to a channel.
     *
     * @param session     the HTTP session
     * @param workspaceId the channel's workspace
     * @param rawName     the channel name as given in the path; it is validated
     *                    after the body is read, so a keep-alive connection
     *                    never sees an unread body
     * @return {@code ok}, {@code seq}, {@code duplicate} and {@code fanout};
     *         400 for a bad request, 404 for an unknown channel, 409 for an
     *         archived one, 429 over the rate limit
     */
    public Response post(IHTTPSession session, String workspaceId, String rawName) {
        String body = bodyReader.read(session);
        if (body == null) return badRequest.respond("Failed to read request body");
        ChannelName name;
        try {
            name = ChannelName.of(rawName);
        } catch (IllegalArgumentException e) {
            return badRequest.respond(e.getMessage());
        }
        String text = JsonFieldExtractor.extractString(body, "text");
        if (text == null || text.isEmpty()) return badRequest.respond("Missing required field: text");
        if (text.length() > MAX_TEXT_LENGTH) {
            return badRequest.respond("text exceeds the channel message limit of "
                    + MAX_TEXT_LENGTH + " characters");
        }
        String workstreamId = JsonFieldExtractor.extractString(body, "workstreamId");
        Workstream sender = workstreamId == null ? null : notifiers.workstreamFor(workstreamId);
        if (sender == null) return badRequest.respond("Unknown sending workstream: " + workstreamId);
        String senderWorkspace = notifiers.workspaceOf(sender);
        if (senderWorkspace != null && !senderWorkspace.equals(workspaceId)) {
            return status(Response.Status.FORBIDDEN, "The sending workstream is not in workspace "
                    + workspaceId);
        }

        try {
            ChannelRegistry.Channel channel = registry.find(workspaceId, name);
            if (channel == null) {
                return status(Response.Status.NOT_FOUND, "Unknown channel '" + name
                        + "' in workspace '" + workspaceId + "'");
            }
            if (channel.archived()) {
                return status(Response.Status.CONFLICT, "Channel '" + name
                        + "' is archived: it stays readable but refuses new messages");
            }
        } catch (IOException e) {
            return status(Response.Status.INTERNAL_ERROR, e.getMessage());
        }

        long retryAfter = admit(workstreamId);
        if (retryAfter > 0) {
            return NanoHTTPD.newFixedLengthResponse(Response.Status.lookup(429), "application/json",
                    "{\"ok\":false,\"error\":\"At most " + MAX_SENDS_PER_MINUTE
                            + " channel messages a minute per workstream\",\"retryAfterSeconds\":"
                            + retryAfter + "}");
        }

        String jobId = JsonFieldExtractor.extractString(body, "jobId");
        String activity = JsonFieldExtractor.extractString(body, "activity");
        String messageId = JsonFieldExtractor.extractString(body, "messageId");
        String senderIdentity = JsonFieldExtractor.extractString(body, "sender");
        WorkstreamMailbox.Provenance provenance =
                new WorkstreamMailbox.Provenance(name.value(), workstreamId);
        WorkstreamMailbox.Dedupe result = mailboxes.channelMailboxFor(workspaceId, name.value())
                .appendIfNew(text, senderIdentity, jobId, activity, messageId, provenance);
        WorkstreamMailbox.Message message = result.message();

        int fanout = 0;
        if (result.appended()) {
            archive(workspaceId, name, message, workstreamId);
            fanout = fanOut(workspaceId, name, message, workstreamId);
        }
        return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "application/json",
                "{\"ok\":true,\"seq\":" + message.seq() + ",\"duplicate\":" + !result.appended()
                        + ",\"fanout\":" + fanout + "}");
    }

    /**
     * Handles a read of a channel's conversation.
     *
     * @param session     the HTTP session
     * @param workspaceId the channel's workspace
     * @param name        the channel name
     * @return the delivery, in the shape of a workstream mailbox read
     */
    public Response read(IHTTPSession session, String workspaceId, ChannelName name) {
        return MailboxEndpointHandler.read(session, mailboxes.channelMailboxFor(workspaceId, name.value()));
    }

    /**
     * Copies a channel message into every live subscriber's mailbox except
     * the sender's, posting it to Slack for a {@code +slack} subscription.
     *
     * @param workspaceId  the channel's workspace
     * @param name         the channel
     * @param message      the channel message
     * @param senderId     the sending workstream
     * @return the number of workstreams that received a copy
     */
    int fanOut(String workspaceId, ChannelName name, WorkstreamMailbox.Message message, String senderId) {
        int delivered = 0;
        for (Workstream ws : notifiers.subscribersOf(workspaceId, name.value())) {
            if (ws.getWorkstreamId().equals(senderId)) continue;
            String copyId = "channel:" + workspaceId + "/" + name.value() + ":"
                    + (message.messageId() == null ? "seq-" + message.seq() : message.messageId());
            WorkstreamMailbox.Dedupe copy = mailboxes.mailboxFor(ws.getWorkstreamId())
                    .appendIfNew(message.text(), message.sender(), message.jobId(),
                            message.activity(), copyId, message.provenance());
            if (!copy.appended()) continue;
            delivered++;
            if (ws.getChannelSubscriptions().deliversToSlack(name.value())) postToSlack(ws, name, message);
        }
        return delivered;
    }

    /** Posts a fanned-out copy to the subscriber's Slack channel as a bot message. */
    private void postToSlack(Workstream ws, ChannelName name, WorkstreamMailbox.Message message) {
        SlackNotifier notifier = notifiers.notifierFor(ws.getWorkstreamId());
        if (notifier == null || ws.getChannelId() == null) return;
        try {
            notifier.postMessage(ws.getChannelId(), "[#" + name.value() + "] " + message.text());
        } catch (RuntimeException e) {
            warn("Could not post channel " + name + " message to Slack for "
                    + ws.getWorkstreamId() + ": " + e.getMessage());
        }
    }

    /** Archives a channel message to ar-memory, with the channel as its destination. */
    private void archive(String workspaceId, ChannelName name, WorkstreamMailbox.Message message,
                         String workstreamId) {
        MemoryService service = memory == null ? null : memory.getService();
        if (service == null || !service.isConfigured()) return;
        StringBuilder payload = new StringBuilder("{\"content\":")
                .append(FlowTreeApiEndpoint.escapeJsonValue(message.text()))
                .append(",\"namespace\":\"messages\",\"workspace_id\":")
                .append(FlowTreeApiEndpoint.escapeJsonValue(workspaceId))
                .append(",\"channel\":").append(FlowTreeApiEndpoint.escapeJsonValue(name.value()))
                .append(",\"origin_kind\":\"message\",\"origin_workstream_id\":")
                .append(FlowTreeApiEndpoint.escapeJsonValue(workstreamId));
        if (message.jobId() != null) {
            payload.append(",\"origin_job_id\":").append(FlowTreeApiEndpoint.escapeJsonValue(message.jobId()));
        }
        payload.append(",\"tags\":[\"channel-message\"");
        if (message.activity() != null) {
            payload.append(",").append(FlowTreeApiEndpoint.escapeJsonValue("activity:" + message.activity()));
        }
        payload.append("],\"source\":").append(FlowTreeApiEndpoint.escapeJsonValue(message.sender()))
                .append("}");
        String error = service.store(payload.toString());
        if (error != null) warn("Could not archive channel " + name + " message: " + error);
    }

    /**
     * Admits one send from a workstream under the rate limit.
     *
     * @param workstreamId the sender
     * @return {@code 0} when admitted, else the seconds until a send is allowed
     */
    long admit(String workstreamId) {
        long now = System.currentTimeMillis();
        Deque<Long> window = sends.computeIfAbsent(workstreamId, id -> new ArrayDeque<>());
        synchronized (window) {
            while (!window.isEmpty() && window.peekFirst() <= now - WINDOW_MILLIS) window.pollFirst();
            if (window.size() >= MAX_SENDS_PER_MINUTE) {
                return Math.max(1, (window.peekFirst() + WINDOW_MILLIS - now + 999) / 1000);
            }
            window.addLast(now);
            return 0;
        }
    }

    /** Builds an error response with the given status. */
    private static Response status(Response.Status status, String error) {
        return NanoHTTPD.newFixedLengthResponse(status, "application/json",
                "{\"ok\":false,\"error\":" + FlowTreeApiEndpoint.escapeJsonValue(error) + "}");
    }
}
