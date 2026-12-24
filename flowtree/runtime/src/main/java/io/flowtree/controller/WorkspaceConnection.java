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
import com.slack.api.bolt.AppConfig;
import com.slack.api.bolt.socket_mode.SocketModeApp;
import com.slack.api.methods.SlackApiException;
import com.slack.api.methods.response.auth.AuthTestResponse;
import io.flowtree.slack.SlackNotifier;

import java.io.IOException;

/**
 * Runtime state for a single Slack workspace connection of a
 * {@link FlowTreeController} (tokens, Bolt app, SocketModeApp, notifier). In
 * single-workspace mode only the controller's default connection is populated;
 * in multi-workspace mode the controller holds one per workspace.
 *
 * <p>The connection owns its Bolt app and Socket Mode lifecycle: the controller
 * {@link #open opens} it and registers its event handlers on the app, asks it to
 * {@link #identifyBot identify} its bot, {@link #startSocketMode starts} event
 * delivery and finally {@link #close closes} it. Its tokens never leave it.</p>
 */
public class WorkspaceConnection {
    /** Slack team ID (T...) identifying this workspace. */
    private final String workspaceId;
    /** Bot User OAuth token for posting messages (xoxb-...). */
    private final String botToken;
    /** App-level token for Socket Mode delivery (xapp-...). */
    private final String appToken;
    /** Bolt application instance for this workspace; {@code null} until opened. */
    private App app;
    /** Socket Mode connection for this workspace; {@code null} until started. */
    private SocketModeApp socketModeApp;
    /** Bot's own Slack user ID; used to suppress echoed messages. */
    private String botUserId;
    /** Bot's own Slack bot ID ({@code B...}); used to suppress echoed messages. */
    private String botId;
    /** Notifier backed by this workspace's bot token. */
    private final SlackNotifier notifier;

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

    /** Returns the label (Slack team ID or configured id) identifying this workspace. */
    public String getWorkspaceId() {
        return workspaceId;
    }

    /** Returns the notifier backed by this workspace's bot token. */
    public SlackNotifier getNotifier() {
        return notifier;
    }

    /** Returns the bot token this connection was created with; visible to tests of token loading. */
    String getBotToken() {
        return botToken;
    }

    /** Returns the app-level token this connection was created with; visible to tests of token loading. */
    String getAppToken() {
        return appToken;
    }

    /**
     * Returns whether both the bot token and the app-level token are present,
     * which a connection needs before it can be {@link #open opened}.
     *
     * @return {@code true} when both tokens are non-empty
     */
    public boolean hasTokens() {
        return botToken != null && !botToken.isEmpty()
                && appToken != null && !appToken.isEmpty();
    }

    /**
     * Builds this workspace's Bolt app from its bot token. The caller registers
     * its event handlers on the returned app before {@link #startSocketMode}.
     *
     * @return the new Bolt app, owned and later stopped by this connection
     */
    public App open() {
        app = new App(AppConfig.builder().singleTeamBotToken(botToken).build());
        return app;
    }

    /**
     * Asks Slack ({@code auth.test}) who this connection's bot is and, when the
     * call succeeds, {@link #identify records} the answer. Requires {@link #open}.
     *
     * @return the {@code auth.test} response, for the caller to report
     * @throws IOException       when Slack cannot be reached
     * @throws SlackApiException when Slack rejects the call
     */
    public AuthTestResponse identifyBot() throws IOException, SlackApiException {
        AuthTestResponse authTest = app.client().authTest(r -> r.token(botToken));
        if (authTest.isOk()) {
            identify(authTest.getUserId(), authTest.getBotId());
        }
        return authTest;
    }

    /**
     * Starts Socket Mode event delivery for the app built by {@link #open}.
     *
     * @throws Exception when the Socket Mode connection cannot be started
     */
    public void startSocketMode() throws Exception {
        socketModeApp = new SocketModeApp(appToken, app);
        socketModeApp.startAsync();
    }

    /**
     * Stops Socket Mode delivery and the Bolt app, if they were started. A
     * connection that was never opened is left as it is.
     *
     * @throws Exception when either fails to stop
     */
    public void close() throws Exception {
        if (socketModeApp != null) {
            socketModeApp.stop();
            socketModeApp = null;
        }
        if (app != null) {
            app.stop();
            app = null;
        }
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
