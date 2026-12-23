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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import fi.iki.elonen.NanoHTTPD;
import io.flowtree.channel.ChannelName;
import io.flowtree.channel.ChannelRegistry;
import io.flowtree.channel.ChannelSubscriptions;
import io.flowtree.channel.MemoryService;
import io.flowtree.channel.SyndicationListener;
import io.flowtree.slack.SlackListener;
import io.flowtree.slack.SlackNotifier;
import io.flowtree.workstream.WorkspaceEntry;
import io.flowtree.workstream.Workstream;
import io.flowtree.workstream.WorkstreamConfig;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Exercises the controller side of FlowTree memory channels through a live
 * {@link FlowTreeApiEndpoint}: the channel endpoints, channel subscriptions on
 * workstream update, the workspace syndication settings, the workspace push to
 * ar-memory and the attribution of stored messages. ar-memory is a local stub
 * server that records every request it receives.
 */
public class MemoryChannelEndpointTest extends TestSuiteBase {

    /** JSON parser for response bodies. */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** The workspace every test works in. */
    private static final String WORKSPACE_ID = "acme";

    /** The bearer token the stub expects. */
    private static final String TOKEN = "test-token";

    /**
     * One request the ar-memory stub received.
     *
     * @param method        the HTTP method
     * @param path          the request path
     * @param authorization the Authorization header, or {@code null}
     * @param scopes        the {@link MemoryService#SCOPE_HEADER} header, or {@code null}
     * @param body          the request body
     */
    private record Received(String method, String path, String authorization, String scopes,
                            String body) { }

    /** One reply from the endpoint under test. */
    private record Reply(int status, JsonNode json) { }

    /** Requests the ar-memory stub received, in order. */
    private final List<Received> received = Collections.synchronizedList(new ArrayList<>());

    /** Milliseconds the ar-memory stub waits before answering a request it has recorded. */
    private volatile long stubDelayMillis;

    /** The ar-memory stub. */
    private HttpServer memoryStub;
    /** The endpoint under test. */
    private FlowTreeApiEndpoint endpoint;
    /** The loaded configuration behind the workspace lookup. */
    private WorkstreamConfig config;
    /** The workspace under test. */
    private WorkspaceEntry workspace;
    /** The YAML file the listener persists to. */
    private File configFile;
    /** The controller data directory. */
    private File dataDir;
    /** The notifier holding the live workstreams. */
    private SlackNotifier notifier;
    /** Listening port of the endpoint. */
    private int port;

    /** Starts the stub and the endpoint, with one workspace and one workstream. */
    @Before
    public void setUp() throws Exception {
        memoryStub = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        memoryStub.createContext("/", exchange -> {
            String body;
            try (InputStream in = exchange.getRequestBody()) {
                body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            received.add(new Received(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                    exchange.getRequestHeaders().getFirst("Authorization"),
                    exchange.getRequestHeaders().getFirst(MemoryService.SCOPE_HEADER), body));
            pause(stubDelayMillis);
            byte[] reply = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, reply.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(reply);
            }
        });
        memoryStub.start();

        config = new WorkstreamConfig();
        workspace = new WorkspaceEntry();
        workspace.setId(WORKSPACE_ID);
        workspace.setName("Acme");
        config.getWorkspaces().add(workspace);
        configFile = File.createTempFile("memory-channel-test", ".yaml");
        config.saveToYaml(configFile);
        dataDir = Files.createTempDirectory("memory-channel-data").toFile();

        notifier = new SlackNotifier(null);
        SlackListener listener = new SlackListener(notifier);
        listener.setWorkstreamConfig(config, configFile);

        endpoint = new FlowTreeApiEndpoint(0, notifier);
        endpoint.setListener(listener);
        endpoint.setDataDirectory(dataDir);
        endpoint.setWorkspaceLookup(config::findWorkspace);
        endpoint.setWorkspaceRenameHook(config::renameWorkspace);
        endpoint.getMemoryIntegration().setWorkspaces(config);
        endpoint.getMemoryIntegration().setService(new MemoryService(
                "http://localhost:" + memoryStub.getAddress().getPort(), TOKEN));
        endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);
        port = endpoint.getListeningPort();

        notifier.registerWorkstream(workstream("ws-a"));
    }

    /** Stops the endpoint and the stub and removes the temporary files. */
    @After
    public void tearDown() {
        if (endpoint != null) endpoint.stop();
        if (memoryStub != null) memoryStub.stop(0);
        if (endpoint != null && endpoint.getMemoryIntegration().getChannels() != null) {
            endpoint.getMemoryIntegration().getChannels().close();
        }
        if (configFile != null) configFile.delete();
    }

    /** The first write to an unknown channel creates it; the second does not. */
    @Test(timeout = 20000)
    public void useCreatesAnUnknownChannelOnce() throws Exception {
        Reply first = post("/api/channels/" + WORKSPACE_ID + "/design-notes/use",
                "{\"createdByWorkstream\":\"ws-a\",\"createdByJob\":\"job-1\"}");
        assertEquals(200, first.status());
        assertTrue(first.json().get("created").asBoolean());
        assertFalse(first.json().get("archived").asBoolean());

        Reply second = post("/api/channels/" + WORKSPACE_ID + "/Design-Notes/use", "{}");
        assertFalse("the name is case-folded, so this is the same channel",
                second.json().get("created").asBoolean());

        JsonNode channels = get("/api/channels?workspaceId=" + WORKSPACE_ID).json().get("channels");
        assertEquals(1, channels.size());
        assertEquals("design-notes", channels.get(0).get("name").asText());
        assertEquals("ws-a", channels.get(0).get("createdByWorkstream").asText());
        assertEquals("job-1", channels.get(0).get("createdByJob").asText());
        assertEquals(0, channels.get(0).get("subscriberCount").asInt());
    }

    /** A malformed or reserved name is refused with a 400 and nothing is created. */
    @Test(timeout = 20000)
    public void malformedNamesAreRefused() throws Exception {
        for (String name : new String[] {"x", "ws-reserved", "job-reserved", "-lead", "under_score"}) {
            Reply reply = post("/api/channels/" + WORKSPACE_ID + "/" + name + "/use", "{}");
            assertEquals(name + " must be refused", 400, reply.status());
            assertFalse(reply.json().get("ok").asBoolean());
        }
        assertEquals(0, get("/api/channels?workspaceId=" + WORKSPACE_ID).json().get("channels").size());
    }

    /** Updating a channel changes its description and archived flag; an unknown one is a 404. */
    @Test(timeout = 20000)
    public void updateDescribesAndArchives() throws Exception {
        post("/api/channels/" + WORKSPACE_ID + "/releases/use", "{}");
        Reply updated = post("/api/channels/" + WORKSPACE_ID + "/releases",
                "{\"description\":\"Release coordination\",\"archived\":true}");
        assertEquals(200, updated.status());
        assertEquals("Release coordination", updated.json().get("channel").get("description").asText());
        assertTrue(updated.json().get("channel").get("archived").asBoolean());

        Reply use = post("/api/channels/" + WORKSPACE_ID + "/releases/use", "{}");
        assertTrue("a write learns the channel is archived", use.json().get("archived").asBoolean());

        assertEquals(404, post("/api/channels/" + WORKSPACE_ID + "/never-made", "{\"archived\":true}").status());
    }

    /**
     * Archiving or unarchiving a channel pushes the workspace set again with
     * each workspace's archived channel names, so ar-memory itself refuses a
     * direct store into an archived channel.
     */
    @Test(timeout = 20000)
    public void archivingPushesArchivedChannelsToMemory() throws Exception {
        post("/api/channels/" + WORKSPACE_ID + "/releases/use", "{}");
        post("/api/channels/" + WORKSPACE_ID + "/design/use", "{}");
        assertEquals(200, post("/api/channels/" + WORKSPACE_ID + "/releases", "{\"archived\":true}").status());
        awaitPushes();
        JsonNode pushed = MAPPER.readTree(last("PUT", "/api/workspaces").body()).get("workspaces").get(0);
        assertEquals(WORKSPACE_ID, pushed.get("id").asText());
        assertEquals(1, pushed.get("archivedChannels").size());
        assertEquals("releases", pushed.get("archivedChannels").get(0).asText());

        assertEquals(200, post("/api/channels/" + WORKSPACE_ID + "/releases", "{\"archived\":false}").status());
        awaitPushes();
        pushed = MAPPER.readTree(last("PUT", "/api/workspaces").body()).get("workspaces").get(0);
        assertEquals(0, pushed.get("archivedChannels").size());

        int pushes = count("PUT", "/api/workspaces");
        assertEquals(200, post("/api/channels/" + WORKSPACE_ID + "/design",
                "{\"description\":\"no archive change\"}").status());
        awaitPushes();
        assertEquals("a description change pushes nothing", pushes, count("PUT", "/api/workspaces"));
    }

    /**
     * Every request that sets the archived flag pushes the registry's state,
     * even when the flag already had that value, so a concurrent update that
     * finished first cannot leave ar-memory with a stale archived set. A
     * request naming an unknown channel pushes nothing.
     */
    @Test(timeout = 20000)
    public void settingTheArchivedFlagAlwaysPushesCurrentState() throws Exception {
        post("/api/channels/" + WORKSPACE_ID + "/notes/use", "{}");
        assertEquals(200, post("/api/channels/" + WORKSPACE_ID + "/notes", "{\"archived\":true}").status());
        awaitPushes();
        int pushes = count("PUT", "/api/workspaces");

        assertEquals(200, post("/api/channels/" + WORKSPACE_ID + "/notes", "{\"archived\":true}").status());
        awaitPushes();
        assertEquals(pushes + 1, count("PUT", "/api/workspaces"));
        JsonNode pushed = MAPPER.readTree(last("PUT", "/api/workspaces").body()).get("workspaces").get(0);
        assertEquals(1, pushed.get("archivedChannels").size());
        assertEquals("notes", pushed.get("archivedChannels").get(0).asText());

        assertEquals(404, post("/api/channels/" + WORKSPACE_ID + "/never-made", "{\"archived\":true}").status());
        awaitPushes();
        assertEquals("an unknown channel pushes nothing", pushes + 1, count("PUT", "/api/workspaces"));
    }

    /**
     * Setting the archived flag answers without waiting on ar-memory: the push
     * runs on the integration's push thread. Requests made while a push is
     * queued coalesce into it, and the last push carries the final state.
     */
    @Test(timeout = 30000)
    public void archivingAnswersWithoutWaitingOnMemory() throws Exception {
        post("/api/channels/" + WORKSPACE_ID + "/slow/use", "{}");
        awaitPushes();
        int before = count("PUT", "/api/workspaces");
        stubDelayMillis = 3000;

        long start = System.nanoTime();
        assertEquals(200, post("/api/channels/" + WORKSPACE_ID + "/slow", "{\"archived\":true}").status());
        long elapsedMillis = (System.nanoTime() - start) / 1_000_000;
        assertTrue("the response waited " + elapsedMillis + "ms on ar-memory", elapsedMillis < 2000);

        int requests = 5;
        for (int i = 1; i < requests; i++) {
            boolean archived = i % 2 == 0;
            assertEquals(200, post("/api/channels/" + WORKSPACE_ID + "/slow",
                    "{\"archived\":" + archived + "}").status());
        }
        awaitPushes();
        int pushes = count("PUT", "/api/workspaces") - before;
        assertTrue("at least one push follows the requests, got " + pushes, pushes >= 1);
        assertTrue("requests made while a push was queued coalesce, got " + pushes, pushes < requests);
        JsonNode pushed = MAPPER.readTree(last("PUT", "/api/workspaces").body()).get("workspaces").get(0);
        assertEquals(1, pushed.get("archivedChannels").size());
        assertEquals("slow", pushed.get("archivedChannels").get(0).asText());
    }

    /**
     * A channel may be named after a route action ({@code use}, {@code messages},
     * {@code mailbox}): it can be created, written to, read and archived like
     * any other, and a path with too many segments is refused.
     */
    @Test(timeout = 20000)
    public void channelsNamedAfterRouteActionsAreAddressable() throws Exception {
        String message = "{\"text\":\"hello\",\"workstreamId\":\"ws-a\"}";
        for (String name : new String[] {"use", "messages", "mailbox"}) {
            String base = "/api/channels/" + WORKSPACE_ID + "/" + name;
            Reply created = post(base + "/use", "{}");
            assertEquals(name, 200, created.status());
            assertTrue(name + " is created", created.json().get("created").asBoolean());

            Reply sent = post(base + "/messages", message);
            assertEquals(name, 200, sent.status());
            JsonNode read = get(base + "/mailbox?since=0").json();
            assertEquals(name, 1, read.get("messages").size());
            assertEquals("hello", read.get("messages").get(0).get("text").asText());

            Reply updated = post(base, "{\"description\":\"named " + name + "\",\"archived\":true}");
            assertEquals(name + " can be updated", 200, updated.status());
            assertEquals(name, updated.json().get("channel").get("name").asText());
            assertEquals("named " + name, updated.json().get("channel").get("description").asText());
            assertTrue(updated.json().get("channel").get("archived").asBoolean());
            assertEquals(name + " refuses messages once archived", 409,
                    post(base + "/messages", message).status());
        }
        assertEquals(3, get("/api/channels?workspaceId=" + WORKSPACE_ID).json().get("channels").size());

        assertEquals(400, post("/api/channels/" + WORKSPACE_ID + "/design/extra/use", "{}").status());
        assertEquals(400, post("/api/channels/" + WORKSPACE_ID + "/design/other", "{}").status());
        assertEquals(400, post("/api/channels/" + WORKSPACE_ID, "{}").status());
        assertEquals("a refused path creates nothing", 3,
                get("/api/channels?workspaceId=" + WORKSPACE_ID).json().get("channels").size());
    }

    /**
     * Subscribing through a workstream update validates the names, creates the
     * channels, shows them in the workstream listing and counts the subscriber;
     * an empty array clears the subscriptions.
     */
    @Test(timeout = 20000)
    public void workstreamUpdateSubscribesAndCreatesChannels() throws Exception {
        Reply update = post("/api/workstreams/ws-a/update",
                "{\"subscribedChannels\":[\"Platform-News+slack\",\"design\"],"
                        + "\"syndicationChannels\":[\"digest\"]}");
        assertEquals(200, update.status());

        Workstream ws = notifier.getWorkstream("ws-a");
        assertEquals(List.of("platform-news+slack", "design"), ws.getChannelSubscriptions().subscribed());
        assertEquals(List.of("digest"), ws.getChannelSubscriptions().syndication());

        JsonNode channels = get("/api/channels?workspaceId=" + WORKSPACE_ID).json().get("channels");
        assertEquals("every named channel is created", 3, channels.size());
        for (JsonNode channel : channels) {
            int expected = "digest".equals(channel.get("name").asText()) ? 0 : 1;
            assertEquals(channel.get("name").asText(), expected, channel.get("subscriberCount").asInt());
        }

        JsonNode listed = get("/api/workstreams").json();
        JsonNode entry = findWorkstream(listed, "ws-a");
        assertEquals("platform-news+slack", entry.get("subscribedChannels").get(0).asText());
        assertEquals("digest", entry.get("syndicationChannels").get(0).asText());

        post("/api/workstreams/ws-a/update", "{\"subscribedChannels\":[]}");
        assertTrue(notifier.getWorkstream("ws-a").getChannelSubscriptions().subscribed().isEmpty());
        assertEquals(List.of("digest"), notifier.getWorkstream("ws-a").getChannelSubscriptions().syndication());
    }

    /** Bad subscriptions are refused with a 400 naming the problem, leaving the workstream unchanged. */
    @Test(timeout = 20000)
    public void invalidSubscriptionsAreRefused() throws Exception {
        assertEquals(400, post("/api/workstreams/ws-a/update",
                "{\"subscribedChannels\":[\"Bad Name\"]}").status());
        Reply slackOnSyndication = post("/api/workstreams/ws-a/update",
                "{\"syndicationChannels\":[\"digest+slack\"]}");
        assertEquals(400, slackOnSyndication.status());

        StringBuilder many = new StringBuilder("[");
        for (int i = 0; i <= ChannelSubscriptions.MAX_SUBSCRIPTIONS; i++) {
            if (i > 0) many.append(",");
            many.append("\"topic-").append(i).append("\"");
        }
        Reply tooMany = post("/api/workstreams/ws-a/update", "{\"subscribedChannels\":" + many + "]}");
        assertEquals(400, tooMany.status());
        assertTrue(tooMany.json().get("error").asText()
                .contains(String.valueOf(ChannelSubscriptions.MAX_SUBSCRIPTIONS)));
        assertTrue(notifier.getWorkstream("ws-a").getChannelSubscriptions().subscribed().isEmpty());
    }

    /** A channel may not gain more than the per-channel number of subscribers. */
    @Test(timeout = 20000)
    public void subscriberLimitIsEnforced() throws Exception {
        for (int i = 0; i < ChannelSubscriptions.MAX_SUBSCRIBERS_PER_CHANNEL; i++) {
            Workstream other = workstream("ws-sub-" + i);
            other.setChannelSubscriptions(new ChannelSubscriptions(List.of("crowded"), null));
            notifier.registerWorkstream(other);
        }
        Reply reply = post("/api/workstreams/ws-a/update", "{\"subscribedChannels\":[\"crowded\"]}");
        assertEquals(400, reply.status());
        assertTrue(reply.json().get("error").asText()
                .contains(String.valueOf(ChannelSubscriptions.MAX_SUBSCRIBERS_PER_CHANNEL)));
    }

    /**
     * The syndication settings are settable through the workspace config
     * endpoint, reported by it, persisted to YAML, and every update pushes the
     * workspace set to ar-memory with the bearer token.
     */
    @Test(timeout = 20000)
    public void workspaceSyndicationSettingsRoundTripAndPush() throws Exception {
        JsonNode before = get("/api/workspaces/" + WORKSPACE_ID + "/config").json();
        assertEquals(WorkspaceEntry.DEFAULT_SYNDICATION_DAILY_LIMIT, before.get("syndicationDailyLimit").asInt());
        assertFalse(before.get("syndicationEnabled").asBoolean());

        Reply update = post("/api/workspaces/" + WORKSPACE_ID + "/config",
                "{\"syndicationDailyLimit\":25,\"syndicationEnabled\":true}");
        assertEquals(200, update.status());
        assertEquals(25, update.json().get("syndicationDailyLimit").asInt());
        assertTrue(update.json().get("syndicationEnabled").asBoolean());

        WorkspaceEntry reloaded = WorkstreamConfig.loadFromYaml(configFile).findWorkspace(WORKSPACE_ID);
        assertEquals(25, reloaded.getSyndicationDailyLimit());
        assertTrue(reloaded.isSyndicationEnabled());

        Received push = last("PUT", "/api/workspaces");
        assertEquals("Bearer " + TOKEN, push.authorization());
        JsonNode pushed = MAPPER.readTree(push.body()).get("workspaces");
        assertEquals(1, pushed.size());
        assertEquals(WORKSPACE_ID, pushed.get(0).get("id").asText());
        assertEquals("Acme", pushed.get(0).get("name").asText());

        assertEquals(400, post("/api/workspaces/" + WORKSPACE_ID + "/config",
                "{\"syndicationDailyLimit\":-3}").status());
        assertEquals(25, workspace.getSyndicationDailyLimit());
    }

    /** Renaming a workspace moves its channels and tells ar-memory before pushing the new set. */
    @Test(timeout = 20000)
    public void workspaceRenameMovesChannelsAndNotifiesMemory() throws Exception {
        post("/api/channels/" + WORKSPACE_ID + "/design/use", "{}");
        Reply rename = post("/api/workspaces/" + WORKSPACE_ID + "/config", "{\"newId\":\"acme-corp\"}");
        assertEquals(200, rename.status());

        ChannelRegistry registry = endpoint.getMemoryIntegration().getChannels();
        assertNotNull(registry.find("acme-corp", new ChannelName("design")));
        assertTrue(registry.list(WORKSPACE_ID).isEmpty());

        Received renamed = last("POST", "/api/workspaces/" + WORKSPACE_ID + "/rename");
        assertEquals("acme-corp", MAPPER.readTree(renamed.body()).get("newId").asText());
        assertEquals("Bearer " + TOKEN, renamed.authorization());
        JsonNode pushed = MAPPER.readTree(last("PUT", "/api/workspaces").body()).get("workspaces");
        assertEquals("acme-corp", pushed.get(0).get("id").asText());
    }

    /** A stored message carries the bearer token and records its origin and workspace. */
    @Test(timeout = 20000)
    public void storedMessagesCarryOriginAndBearer() throws Exception {
        Reply reply = post("/api/workstreams/ws-a/jobs/job-42/messages", "{\"text\":\"halfway there\"}");
        assertEquals(200, reply.status());

        Received stored = last("POST", "/api/memory/store");
        assertEquals("Bearer " + TOKEN, stored.authorization());
        JsonNode payload = MAPPER.readTree(stored.body());
        assertEquals("halfway there", payload.get("content").asText());
        assertEquals("message", payload.get("origin_kind").asText());
        assertEquals("ws-a", payload.get("origin_workstream_id").asText());
        assertEquals("job-42", payload.get("origin_job_id").asText());
        assertEquals(WORKSPACE_ID, payload.get("workspace_id").asText());
        assertEquals("messages", payload.get("namespace").asText());
    }

    /**
     * A channel message is recorded in the channel's conversation, archived to
     * ar-memory with the channel as its destination, and copied to subscribers
     * other than the sender; unknown, archived and malformed channels are refused.
     */
    @Test(timeout = 20000)
    public void channelMessagesReachSubscribersAndMemory() throws Exception {
        Workstream reader = workstream("ws-b");
        reader.setChannelSubscriptions(new ChannelSubscriptions(List.of("design"), null));
        notifier.registerWorkstream(reader);
        post("/api/channels/" + WORKSPACE_ID + "/design/use", "{}");

        Reply sent = post("/api/channels/" + WORKSPACE_ID + "/design/messages",
                "{\"text\":\"we chose option B\",\"workstreamId\":\"ws-a\",\"jobId\":\"job-7\","
                        + "\"messageId\":\"m-1\",\"sender\":\"job:job-7\"}");
        assertEquals(200, sent.status());
        assertEquals(1, sent.json().get("fanout").asInt());
        Reply retried = post("/api/channels/" + WORKSPACE_ID + "/design/messages",
                "{\"text\":\"we chose option B\",\"workstreamId\":\"ws-a\",\"messageId\":\"m-1\"}");
        assertTrue("a retried send is not delivered twice", retried.json().get("duplicate").asBoolean());

        JsonNode conversation = get("/api/channels/" + WORKSPACE_ID + "/design/mailbox?since=0").json();
        assertEquals(1, conversation.get("messages").size());
        assertEquals("we chose option B", conversation.get("messages").get(0).get("text").asText());
        assertEquals(1, endpoint.getMailboxRegistry().mailboxFor("ws-b").size());
        assertEquals(0, endpoint.getMailboxRegistry().mailboxFor("ws-a").size());

        JsonNode archived = MAPPER.readTree(last("POST", "/api/memory/store").body());
        assertEquals("design", archived.get("channel").asText());
        assertEquals("message", archived.get("origin_kind").asText());
        assertEquals("ws-a", archived.get("origin_workstream_id").asText());
        assertEquals("job-7", archived.get("origin_job_id").asText());

        String message = "{\"text\":\"hi\",\"workstreamId\":\"ws-a\"}";
        assertEquals(404, post("/api/channels/" + WORKSPACE_ID + "/never-made/messages", message).status());
        assertEquals(400, post("/api/channels/" + WORKSPACE_ID + "/Bad_Name/messages", message).status());
        post("/api/channels/" + WORKSPACE_ID + "/design", "{\"archived\":true}");
        assertEquals(409, post("/api/channels/" + WORKSPACE_ID + "/design/messages", message).status());
    }

    /**
     * A channel send is refused, and nothing is recorded, when the sender is
     * missing or unknown, belongs to another workspace, sends no text, or
     * sends more than the length limit.
     */
    @Test(timeout = 20000)
    public void channelSendsAreRefusedForBadSendersAndText() throws Exception {
        Workstream outsider = workstream("ws-other");
        outsider.setWorkspaceId("other-workspace");
        notifier.registerWorkstream(outsider);
        post("/api/channels/" + WORKSPACE_ID + "/design/use", "{}");
        String base = "/api/channels/" + WORKSPACE_ID + "/design/messages";

        assertEquals(400, post(base, "{\"text\":\"hi\"}").status());
        assertEquals(400, post(base, "{\"text\":\"hi\",\"workstreamId\":\"ws-ghost\"}").status());
        Reply foreign = post(base, "{\"text\":\"hi\",\"workstreamId\":\"ws-other\"}");
        assertEquals(403, foreign.status());
        assertTrue(foreign.json().get("error").asText().contains(WORKSPACE_ID));
        assertEquals(400, post(base, "{\"text\":\"\",\"workstreamId\":\"ws-a\"}").status());

        String tooLong = "x".repeat(ChannelMessageHandler.MAX_TEXT_LENGTH + 1);
        Reply longReply = post(base, "{\"text\":\"" + tooLong + "\",\"workstreamId\":\"ws-a\"}");
        assertEquals(400, longReply.status());
        assertTrue(longReply.json().get("error").asText()
                .contains(String.valueOf(ChannelMessageHandler.MAX_TEXT_LENGTH)));

        assertEquals("no refused send reaches the conversation", 0,
                get("/api/channels/" + WORKSPACE_ID + "/design/mailbox?since=0").json().get("messages").size());
        assertEquals(200, post(base, "{\"text\":\"" + "x".repeat(ChannelMessageHandler.MAX_TEXT_LENGTH)
                + "\",\"workstreamId\":\"ws-a\"}").status());
    }

    /**
     * Over the per-workstream rate limit a send is refused with HTTP 429 and
     * a positive {@code retryAfterSeconds}; another workstream may still send.
     */
    @Test(timeout = 30000)
    public void channelSendsOverTheRateLimitAreRefused() throws Exception {
        notifier.registerWorkstream(workstream("ws-b"));
        post("/api/channels/" + WORKSPACE_ID + "/design/use", "{}");
        String base = "/api/channels/" + WORKSPACE_ID + "/design/messages";
        for (int i = 0; i < ChannelMessageHandler.MAX_SENDS_PER_MINUTE; i++) {
            assertEquals("send " + i, 200,
                    post(base, "{\"text\":\"m" + i + "\",\"workstreamId\":\"ws-a\"}").status());
        }
        Reply limited = post(base, "{\"text\":\"one too many\",\"workstreamId\":\"ws-a\"}");
        assertEquals(429, limited.status());
        assertFalse(limited.json().get("ok").asBoolean());
        long retryAfter = limited.json().get("retryAfterSeconds").asLong();
        assertTrue("retryAfterSeconds=" + retryAfter, retryAfter >= 1 && retryAfter <= 60);
        assertEquals(200, post(base, "{\"text\":\"from b\",\"workstreamId\":\"ws-b\"}").status());
        assertEquals(ChannelMessageHandler.MAX_SENDS_PER_MINUTE + 1,
                get("/api/channels/" + WORKSPACE_ID + "/design/mailbox?since=0").json().get("messages").size());
    }

    /**
     * A non-integer or non-numeric daily limit is refused and leaves the
     * workspace unchanged, and the syndication switch can be turned off again.
     */
    @Test(timeout = 20000)
    public void workspaceSyndicationSettingsRejectNonIntegersAndDisable() throws Exception {
        post("/api/workspaces/" + WORKSPACE_ID + "/config",
                "{\"syndicationDailyLimit\":12,\"syndicationEnabled\":true}");
        assertEquals(400, post("/api/workspaces/" + WORKSPACE_ID + "/config",
                "{\"syndicationDailyLimit\":2.5}").status());
        assertEquals(400, post("/api/workspaces/" + WORKSPACE_ID + "/config",
                "{\"syndicationDailyLimit\":\"many\"}").status());
        assertEquals(12, workspace.getSyndicationDailyLimit());
        assertTrue(workspace.isSyndicationEnabled());

        Reply off = post("/api/workspaces/" + WORKSPACE_ID + "/config",
                "{\"syndicationDailyLimit\":0,\"syndicationEnabled\":false}");
        assertEquals(200, off.status());
        assertEquals(0, workspace.getSyndicationDailyLimit());
        assertFalse(workspace.isSyndicationEnabled());
    }

    /**
     * A workstream's syndication target combines its syndication channels
     * with its workspace's switch and daily limit.
     */
    @Test(timeout = 20000)
    public void syndicationTargetFollowsWorkstreamAndWorkspace() {
        notifier.getWorkstream("ws-a").setChannelSubscriptions(
                new ChannelSubscriptions(List.of(), List.of("digest")));
        assertFalse("syndication is off until the workspace enables it",
                endpoint.getMemoryIntegration().syndicationTarget("ws-a").syndicates());

        workspace.setSyndicationEnabled(true);
        workspace.setSyndicationDailyLimit(7);
        SyndicationListener.Target target =
                endpoint.getMemoryIntegration().syndicationTarget("ws-a");
        assertTrue(target.syndicates());
        assertEquals(WORKSPACE_ID, target.workspaceId());
        assertEquals(List.of("digest"), target.channels());
        assertEquals(7, target.dailyLimit());
        assertNull(endpoint.getMemoryIntegration().syndicationTarget("unknown"));
    }

    /** The token comes from AR_MEMORY_TOKEN, falling back to AR_MEMORY_AUTH_TOKEN. */
    @Test(timeout = 20000)
    public void tokenIsReadFromTheEnvironment() throws Exception {
        String url = "http://localhost:" + memoryStub.getAddress().getPort();
        try {
            System.setProperty("AR_MEMORY_AUTH_TOKEN", "fallback-token");
            MemoryService.fromEnvironment(url).putWorkspaces(List.of(workspace));
            assertEquals("Bearer fallback-token", last("PUT", "/api/workspaces").authorization());

            System.setProperty("AR_MEMORY_TOKEN", "primary-token");
            MemoryService.fromEnvironment(url).putWorkspaces(List.of(workspace));
            assertEquals("Bearer primary-token", last("PUT", "/api/workspaces").authorization());
        } finally {
            System.clearProperty("AR_MEMORY_TOKEN");
            System.clearProperty("AR_MEMORY_AUTH_TOKEN");
        }
    }

    /**
     * The controller's token is a delegating one, and ar-memory gives a
     * delegating token that states no scope an empty scope. Every request made
     * with a token therefore asserts the unrestricted scope: the workspace
     * push and a channel message archive both carry it. Without a token there
     * is nothing to delegate and no header is sent.
     */
    @Test(timeout = 20000)
    public void tokenRequestsAssertTheControllerScope() throws Exception {
        Workstream reader = workstream("ws-b");
        reader.setChannelSubscriptions(new ChannelSubscriptions(List.of("design"), null));
        notifier.registerWorkstream(reader);
        post("/api/channels/" + WORKSPACE_ID + "/design/use", "{}");
        assertEquals(200, post("/api/channels/" + WORKSPACE_ID + "/design/messages",
                "{\"text\":\"scoped\",\"workstreamId\":\"ws-a\"}").status());
        Received archived = last("POST", "/api/memory/store");
        assertEquals("design", MAPPER.readTree(archived.body()).get("channel").asText());
        assertEquals(MemoryService.ALL_WORKSPACES, archived.scopes());

        String url = "http://localhost:" + memoryStub.getAddress().getPort();
        assertNull(new MemoryService(url, TOKEN).putWorkspaces(List.of(workspace)));
        assertEquals(MemoryService.ALL_WORKSPACES, last("PUT", "/api/workspaces").scopes());

        assertNull(new MemoryService(url, null).putWorkspaces(List.of(workspace)));
        Received anonymous = last("PUT", "/api/workspaces");
        assertNull(anonymous.authorization());
        assertNull("no token, no delegated scope", anonymous.scopes());
    }

    /** Creates a workstream in the test workspace with a repository and branch. */
    private static Workstream workstream(String id) {
        Workstream ws = new Workstream(id, null, "w-" + id);
        ws.setWorkspaceId(WORKSPACE_ID);
        ws.setRepoUrl("https://github.com/acme/repo.git");
        ws.setDefaultBranch("feature/" + id);
        return ws;
    }

    /** Returns the most recent stub request with the given method and path. */
    private Received last(String method, String path) {
        synchronized (received) {
            for (int i = received.size() - 1; i >= 0; i--) {
                Received r = received.get(i);
                if (r.method().equals(method) && r.path().equals(path)) return r;
            }
        }
        throw new AssertionError("ar-memory received no " + method + " " + path + "; got " + received);
    }

    /** Waits until every ar-memory push the endpoint has requested so far has finished. */
    private void awaitPushes() throws InterruptedException {
        assertTrue("requested ar-memory pushes did not finish",
                endpoint.getMemoryIntegration().awaitRequestedPushes(15, TimeUnit.SECONDS));
    }

    /** Sleeps for the given time, restoring the interrupt flag when interrupted. */
    private static void pause(long millis) {
        if (millis <= 0) return;
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Returns how many stub requests had the given method and path. */
    private int count(String method, String path) {
        synchronized (received) {
            return (int) received.stream().filter(r -> r.method().equals(method) && r.path().equals(path)).count();
        }
    }

    /** Finds one workstream in the {@code GET /api/workstreams} listing. */
    private static JsonNode findWorkstream(JsonNode listing, String id) {
        JsonNode list = listing.has("workstreams") ? listing.get("workstreams") : listing;
        for (JsonNode ws : list) {
            if (id.equals(ws.get("workstreamId").asText())) return ws;
        }
        throw new AssertionError("workstream " + id + " not listed: " + listing);
    }

    /** Sends a GET to the endpoint. */
    private Reply get(String path) throws IOException {
        return send("GET", path, null);
    }

    /** Sends a JSON POST to the endpoint. */
    private Reply post(String path, String body) throws IOException {
        return send("POST", path, body);
    }

    /** Sends one request and reads the JSON reply, whatever its status. */
    private Reply send(String method, String path, String body) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL("http://localhost:" + port + path).openConnection();
        conn.setRequestMethod(method);
        if (body != null) {
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }
        }
        int status = conn.getResponseCode();
        InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
        String text = in == null ? "{}" : new String(in.readAllBytes(), StandardCharsets.UTF_8);
        return new Reply(status, MAPPER.readTree(text));
    }
}
