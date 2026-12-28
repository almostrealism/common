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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.flowtree.slack.NotifierRegistry;
import io.flowtree.slack.SlackNotifier;
import io.flowtree.workstream.WorkspaceEntry;
import io.flowtree.workstream.Workstream;
import io.flowtree.workstream.WorkstreamConfig;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Verifies {@link ChannelSubscriptions}: name validation, the
 * {@code +slack} suffix, the per-workstream and per-channel limits, and that a
 * workstream's subscriptions and a workspace's syndication settings survive the
 * workstream listing JSON and a YAML round trip.
 */
public class ChannelSubscriptionsTest extends TestSuiteBase {

    /** Entries are normalized and de-duplicated; the Slack suffix is kept. */
    @Test(timeout = 5000)
    public void normalizesEntries() {
        ChannelSubscriptions subs = new ChannelSubscriptions(
                List.of(" Design ", "design", "News+SLACK", ""), List.of("Digest"));
        assertEquals(List.of("design", "news+slack"), subs.subscribed());
        assertEquals(List.of("digest"), subs.syndication());
        assertTrue(subs.subscribesTo("news"));
        assertTrue(subs.subscribesTo("design"));
        assertFalse(subs.subscribesTo("digest"));
        assertEquals(List.of("design", "news", "digest"), new ArrayList<>(subs.channelNames()));
    }

    /** Malformed names, a Slack suffix on syndication and too many subscriptions are refused. */
    @Test(timeout = 5000)
    public void refusesInvalidLists() {
        assertRefused(List.of("ws-x"), null);
        assertRefused(List.of("bad name"), null);
        assertRefused(null, List.of("digest+slack"));
        List<String> many = new ArrayList<>();
        for (int i = 0; i <= ChannelSubscriptions.MAX_SUBSCRIPTIONS; i++) many.add("topic-" + i);
        assertRefused(many, null);
        many.remove(0);
        assertEquals(ChannelSubscriptions.MAX_SUBSCRIPTIONS, new ChannelSubscriptions(many, null).subscribed().size());
    }

    /** The per-channel subscriber limit counts live workstreams of the same workspace only. */
    @Test(timeout = 5000)
    public void subscriberLimitCountsLiveWorkstreamsOfTheWorkspace() {
        SlackNotifier notifier = new SlackNotifier(null);
        NotifierRegistry live = new NotifierRegistry(notifier, null);
        for (int i = 0; i < ChannelSubscriptions.MAX_SUBSCRIBERS_PER_CHANNEL - 1; i++) {
            notifier.registerWorkstream(subscriber("ws-" + i, "acme", false));
        }
        notifier.registerWorkstream(subscriber("ws-archived", "acme", true));
        notifier.registerWorkstream(subscriber("ws-elsewhere", "other", false));
        ChannelSubscriptions proposed = new ChannelSubscriptions(List.of("crowded+slack"), null);

        assertEquals(ChannelSubscriptions.MAX_SUBSCRIBERS_PER_CHANNEL - 1,
                live.subscribersOf("acme", "crowded").size());
        assertNull(proposed.checkSubscriberLimit("ws-new", "acme", live));

        notifier.registerWorkstream(subscriber("ws-last", "acme", false));
        String error = proposed.checkSubscriberLimit("ws-new", "acme", live);
        assertTrue(error, error.contains(String.valueOf(ChannelSubscriptions.MAX_SUBSCRIBERS_PER_CHANNEL)));
        assertNull("a subscriber re-saving its own list is not counted twice",
                proposed.checkSubscriberLimit("ws-last", "acme", live));
    }

    /**
     * A workstream that names no workspace receives every workspace's channel
     * messages, so it is also counted as a subscriber of every workspace.
     */
    @Test(timeout = 5000)
    public void workstreamWithoutWorkspaceIsCountedAsSubscriber() {
        SlackNotifier notifier = new SlackNotifier(null);
        NotifierRegistry live = new NotifierRegistry(notifier, null);
        notifier.registerWorkstream(subscriber("ws-legacy", null, false));
        assertEquals(1, live.subscribersOf("acme", "crowded").size());
        assertEquals(0, live.subscribersOf("acme", "quiet").size());
    }

    /** Both lists appear in the workstream listing JSON, even when empty. */
    @Test(timeout = 5000)
    public void listingJsonCarriesBothLists() throws Exception {
        Workstream ws = new Workstream("ws-json", null, "w-json");
        JsonNode empty = new ObjectMapper().readTree(ws.toSummaryJson());
        assertEquals(0, empty.get("subscribedChannels").size());
        assertEquals(0, empty.get("syndicationChannels").size());

        ws.setChannelSubscriptions(new ChannelSubscriptions(List.of("design+slack"), List.of("digest")));
        JsonNode json = new ObjectMapper().readTree(ws.toSummaryJson());
        assertEquals("design+slack", json.get("subscribedChannels").get(0).asText());
        assertEquals("digest", json.get("syndicationChannels").get(0).asText());
    }

    /** Subscriptions and workspace syndication settings survive saving and reloading the YAML. */
    @Test(timeout = 10000)
    public void yamlRoundTrip() throws Exception {
        Workstream ws = new Workstream("ws-yaml", null, "w-yaml");
        ws.setDefaultBranch("feature/yaml");
        ws.setChannelSubscriptions(new ChannelSubscriptions(List.of("design+slack", "ops"), List.of("digest")));
        WorkstreamConfig config = new WorkstreamConfig();
        config.addWorkstream(ws);
        WorkspaceEntry workspace = new WorkspaceEntry();
        workspace.setId("acme");
        workspace.setSyndicationDailyLimit(12);
        workspace.setSyndicationEnabled(true);
        config.getWorkspaces().add(workspace);

        File file = File.createTempFile("channel-subscriptions", ".yaml");
        file.deleteOnExit();
        config.saveToYaml(file);
        WorkstreamConfig reloaded = WorkstreamConfig.loadFromYaml(file);
        Workstream restored = reloaded.getWorkstreams().get(0).toWorkstream();
        assertEquals(List.of("design+slack", "ops"), restored.getChannelSubscriptions().subscribed());
        assertEquals(List.of("digest"), restored.getChannelSubscriptions().syndication());
        WorkspaceEntry restoredWorkspace = reloaded.findWorkspace("acme");
        assertEquals(12, restoredWorkspace.getSyndicationDailyLimit());
        assertTrue(restoredWorkspace.isSyndicationEnabled());

        WorkspaceEntry fresh = WorkstreamConfig.loadFromYamlString(
                "slackWorkspaces:\n  - id: plain\n").findWorkspace("plain");
        assertEquals(WorkspaceEntry.DEFAULT_SYNDICATION_DAILY_LIMIT, fresh.getSyndicationDailyLimit());
        assertFalse(fresh.isSyndicationEnabled());
    }

    /** Builds a workstream of a workspace subscribed to {@code crowded}. */
    private static Workstream subscriber(String id, String workspaceId, boolean archived) {
        Workstream ws = new Workstream(id, null, "w-" + id);
        ws.setWorkspaceId(workspaceId);
        ws.setArchived(archived);
        ws.setChannelSubscriptions(new ChannelSubscriptions(List.of("crowded"), null));
        return ws;
    }

    /** Asserts a pair of lists is refused. */
    private static void assertRefused(List<String> subscribed, List<String> syndication) {
        try {
            new ChannelSubscriptions(subscribed, syndication);
            fail("must be refused: " + subscribed + " / " + syndication);
        } catch (IllegalArgumentException expected) {
            // Refused, as required.
        }
    }
}
