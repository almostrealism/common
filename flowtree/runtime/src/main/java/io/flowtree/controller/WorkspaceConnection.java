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

package io.flowtree.controller;

import com.slack.api.bolt.App;
import com.slack.api.bolt.socket_mode.SocketModeApp;
import io.flowtree.slack.SlackNotifier;

/**
 * Runtime state for a single Slack workspace connection of a
 * {@link FlowTreeController} (tokens, Bolt app, SocketModeApp, notifier). In
 * single-workspace mode only the controller's default connection is populated;
 * in multi-workspace mode the controller holds one per workspace.
 */
public class WorkspaceConnection {
    /** Slack team ID (T...) identifying this workspace. */
    public final String workspaceId;
    /** Bot User OAuth token for posting messages (xoxb-...). */
    public final String botToken;
    /** App-level token for Socket Mode delivery (xapp-...). */
    public final String appToken;
    /** Bolt application instance for this workspace. */
    public App app;
    /** Socket Mode connection for this workspace. */
    public SocketModeApp socketModeApp;
    /** Bot's own Slack user ID; used to suppress echoed messages. */
    private String botUserId;
    /** Bot's own Slack bot ID ({@code B...}); used to suppress echoed messages. */
    private String botId;
    /** Notifier backed by this workspace's bot token. */
    public final SlackNotifier notifier;

    /**
     * Creates a workspace connection with the given tokens.
     *
     * @param workspaceId human-readable or team-ID label
     * @param botToken    Slack bot user token (xoxb-...)
     * @param appToken    Slack app-level token (xapp-...)
     */
    public WorkspaceConnection(String workspaceId, String botToken, String appToken) {
        this.workspaceId = workspaceId;
        this.botToken = botToken;
        this.appToken = appToken;
        this.notifier = new SlackNotifier(botToken);
    }

    /**
     * Records who this connection's bot is, as Slack's {@code auth.test}
     * reported it, so that {@link #isOwnPost} recognises the bot's own posts.
     *
     * @param botUserId the bot's Slack user id ({@code U...})
     * @param botId     the bot's Slack bot id ({@code B...})
     */
    public void identify(String botUserId, String botId) {
        this.botUserId = botUserId;
        this.botId = botId;
    }

    /** Returns the bot's Slack user id, or {@code null} before {@link #identify}. */
    public String getBotUserId() {
        return botUserId;
    }

    /**
     * Returns whether an incoming Slack event was posted by this connection's
     * own bot, and so must never be handled as a request.
     *
     * <p>The bot posts notices, and copies of channel messages for
     * {@code +slack} subscriptions, whose text an agent wrote and which may
     * mention the bot or begin with a command. Slack attributes such a post by
     * its {@code user}, its {@code bot_id}, or both, depending on how it was
     * posted; either one matching this bot marks the event as an echo.</p>
     *
     * @param userId the event's {@code user}, or {@code null}
     * @param botId  the event's {@code bot_id}, or {@code null}
     * @return {@code true} when the event came from this bot
     */
    public boolean isOwnPost(String userId, String botId) {
        return (userId != null && userId.equals(botUserId))
                || (botId != null && botId.equals(this.botId));
    }
}
