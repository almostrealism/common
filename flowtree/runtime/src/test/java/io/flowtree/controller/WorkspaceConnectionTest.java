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

import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * Tests the echo guard of {@link WorkspaceConnection}: an event posted by the
 * connection's own bot is recognised whether Slack attributes it by the bot's
 * user id, by its bot id, or by both, so a channel-message copy the bot posts
 * can never be submitted as a job even when its text mentions the bot.
 */
public class WorkspaceConnectionTest extends TestSuiteBase {

    /** Creates a connection whose bot is {@code U0BOT} / {@code B0BOT}. */
    private static WorkspaceConnection connection() {
        WorkspaceConnection conn = new WorkspaceConnection("T01", null, null);
        conn.identify("U0BOT", "B0BOT");
        return conn;
    }

    /** A post attributed by the bot's user id is the bot's own. */
    @Test(timeout = 5000)
    public void postByBotUserIsOwn() {
        assertTrue(connection().isOwnPost("U0BOT", null));
        assertTrue(connection().isOwnPost("U0BOT", "B0BOT"));
    }

    /** A post that carries only the bot id, with no user, is still the bot's own. */
    @Test(timeout = 5000)
    public void postWithOnlyBotIdIsOwn() {
        assertTrue(connection().isOwnPost(null, "B0BOT"));
    }

    /** A connection can be opened only when both its bot token and its app-level token are non-empty. */
    @Test(timeout = 5000)
    public void hasTokensRequiresBothTokens() {
        assertTrue(new WorkspaceConnection("T01", "xoxb-1", "xapp-1").hasTokens());
        assertFalse(new WorkspaceConnection("T01", null, "xapp-1").hasTokens());
        assertFalse(new WorkspaceConnection("T01", "xoxb-1", null).hasTokens());
        assertFalse(new WorkspaceConnection("T01", "", "xapp-1").hasTokens());
        assertFalse(new WorkspaceConnection("T01", "xoxb-1", "").hasTokens());
        assertFalse(new WorkspaceConnection("T01", null, null).hasTokens());
    }

    /** The accessors report what the connection was created with, and it owns a notifier. */
    @Test(timeout = 5000)
    public void accessorsReportConstruction() {
        WorkspaceConnection conn = new WorkspaceConnection("T01", "xoxb-1", "xapp-1");
        assertEquals("T01", conn.getWorkspaceId());
        assertEquals("xoxb-1", conn.getBotToken());
        assertEquals("xapp-1", conn.getAppToken());
        assertNotNull(conn.getNotifier());
        assertSame(conn.getNotifier(), conn.getNotifier());
    }

    /**
     * Closing a connection that was never opened is a no-op, and so is
     * closing it a second time.
     *
     * @throws Exception when close fails
     */
    @Test(timeout = 5000)
    public void closeWithoutOpenIsNoOp() throws Exception {
        WorkspaceConnection conn = new WorkspaceConnection("T01", null, null);
        conn.close();
        conn.close();
        assertFalse(conn.hasTokens());
    }

    /** People and other bots are not filtered. */
    @Test(timeout = 5000)
    public void othersAreNotOwn() {
        assertFalse(connection().isOwnPost("U0PERSON", null));
        assertFalse(connection().isOwnPost(null, "B0OTHER"));
        assertFalse(connection().isOwnPost(null, null));
        assertFalse("an unauthenticated connection filters nothing",
                new WorkspaceConnection("T01", null, null).isOwnPost(null, null));
    }
}
