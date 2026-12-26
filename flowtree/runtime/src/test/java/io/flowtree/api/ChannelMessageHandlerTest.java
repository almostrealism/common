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

import io.flowtree.jobs.MailboxMessage;
import io.flowtree.jobs.MailboxProvenance;
import io.flowtree.channel.ChannelName;
import io.flowtree.channel.ChannelSubscriptions;
import io.flowtree.slack.NotifierRegistry;
import io.flowtree.slack.SlackNotifier;
import io.flowtree.workstream.MailboxRegistry;
import io.flowtree.workstream.Workstream;
import io.flowtree.workstream.WorkstreamMailbox;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Tests for {@link ChannelMessageHandler}: fan-out of a channel message to the
 * subscribing workstreams, and the per-workstream send limit.
 */
public class ChannelMessageHandlerTest extends TestSuiteBase {

    /** The workspace every workstream of the test lives in. */
    private static final String WORKSPACE = "T01";

    /**
     * Registers a workstream in {@link #WORKSPACE} subscribing to {@code subscribed}.
     *
     * @param notifier   the notifier to register with
     * @param name       the workstream's channel name
     * @param subscribed its subscription entries
     * @return the workstream
     */
    private static Workstream workstream(SlackNotifier notifier, String name, List<String> subscribed) {
        Workstream ws = new Workstream(null, name);
        ws.setDefaultBranch("feature/" + name);
        ws.setWorkspaceId(WORKSPACE);
        ws.setChannelSubscriptions(new ChannelSubscriptions(subscribed, List.of()));
        notifier.registerWorkstream(ws);
        return ws;
    }

    /**
     * A channel message reaches every subscriber but the sender, carries the
     * channel as its provenance, and a repeated fan-out delivers nothing new.
     */
    @Test(timeout = 15000)
    public void fanOutReachesSubscribersButNotTheSender() {
        SlackNotifier notifier = new SlackNotifier(null);
        Workstream sender = workstream(notifier, "sender", List.of("design"));
        Workstream reader = workstream(notifier, "reader", List.of("design"));
        Workstream other = workstream(notifier, "other", List.of("ops"));
        MailboxRegistry mailboxes = new MailboxRegistry();
        ChannelMessageHandler handler = new ChannelMessageHandler(null,
                new NotifierRegistry(notifier, null), mailboxes, null, s -> null, e -> null);

        ChannelName design = ChannelName.of("design");
        MailboxMessage message = mailboxes.channelMailboxFor(WORKSPACE, "design")
                .append("decision made", "job:j1", "j1", null, "m1",
                        new MailboxProvenance("design", sender.getWorkstreamId()));

        assertEquals(1, handler.fanOut(WORKSPACE, design, message, sender.getWorkstreamId()));
        assertEquals(0, handler.fanOut(WORKSPACE, design, message, sender.getWorkstreamId()));

        WorkstreamMailbox.Delivery received = mailboxes.mailboxFor(reader.getWorkstreamId()).read(0, null, 0);
        assertEquals(1, received.messages().size());
        assertEquals("design", received.messages().get(0).provenance().channel());
        assertEquals(sender.getWorkstreamId(), received.messages().get(0).provenance().originWorkstreamId());
        assertEquals(0, mailboxes.mailboxFor(sender.getWorkstreamId()).size());
        assertEquals(0, mailboxes.mailboxFor(other.getWorkstreamId()).size());
    }

    /**
     * Subscribers in another workspace do not receive the message.
     */
    @Test(timeout = 15000)
    public void fanOutStaysInsideTheWorkspace() {
        SlackNotifier notifier = new SlackNotifier(null);
        Workstream elsewhere = workstream(notifier, "elsewhere", List.of("design"));
        elsewhere.setWorkspaceId("T02");
        MailboxRegistry mailboxes = new MailboxRegistry();
        ChannelMessageHandler handler = new ChannelMessageHandler(null,
                new NotifierRegistry(notifier, null), mailboxes, null, s -> null, e -> null);
        MailboxMessage message = mailboxes.channelMailboxFor(WORKSPACE, "design")
                .append("hello", "job:j1", "j1", null, "m1",
                        new MailboxProvenance("design", "someone"));
        assertEquals(0, handler.fanOut(WORKSPACE, ChannelName.of("design"), message, "someone"));
    }

    /**
     * The send limit admits {@link ChannelMessageHandler#MAX_SENDS_PER_MINUTE}
     * sends a minute per workstream and then names a retry delay.
     */
    @Test(timeout = 15000)
    public void sendLimitIsPerWorkstream() {
        ChannelMessageHandler handler = new ChannelMessageHandler(null,
                new NotifierRegistry(new SlackNotifier(null), null), new MailboxRegistry(), null,
                s -> null, e -> null);
        for (int i = 0; i < ChannelMessageHandler.MAX_SENDS_PER_MINUTE; i++) {
            assertEquals(0, handler.admit("w1"));
        }
        long retry = handler.admit("w1");
        assertTrue(retry > 0 && retry <= 60);
        assertEquals(0, handler.admit("w2"));
    }
}
