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

package io.flowtree.workstream;

import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Tests for the channel side of the mailbox: channel mailboxes held by
 * {@link MailboxRegistry}, and the {@link WorkstreamMailbox.Provenance} a
 * channel message carries into every mailbox it is delivered to.
 */
public class ChannelMailboxTest extends TestSuiteBase {

    /**
     * A channel's mailbox is persisted under the channel directory, is shared
     * by every lookup of the same channel, and is never a workstream's mailbox.
     *
     * @throws IOException if the temporary directory cannot be created
     */
    @Test(timeout = 10000)
    public void channelMailboxesLiveApartFromWorkstreams() throws IOException {
        File directory = Files.createTempDirectory("channel-mailbox").toFile();
        MailboxRegistry registry = new MailboxRegistry(directory);

        WorkstreamMailbox channel = registry.channelMailboxFor("T01", "design");
        assertSame(channel, registry.channelMailboxFor("T01", "design"));
        assertNotSame(channel, registry.channelMailboxFor("T02", "design"));
        assertNotSame(channel, registry.mailboxFor("design"));

        channel.append("hello", "job:j1", "j1", null, "m1",
                new WorkstreamMailbox.Provenance("design", "w1"));
        File expected = new File(new File(new File(directory,
                MailboxRegistry.CHANNEL_DIRECTORY_NAME), "T01"), "design.ndjson");
        assertTrue(expected.isFile());
        assertFalse(new File(directory, "design.ndjson").exists());
    }

    /**
     * No workspace id leads a channel's file out of the channel directory,
     * distinct ids never share a file, and a malformed channel name is refused.
     *
     * @throws IOException if the temporary directory cannot be created
     */
    @Test(timeout = 10000)
    public void channelPathsStayInsideTheChannelDirectory() throws IOException {
        File directory = Files.createTempDirectory("channel-mailbox").toFile();
        File channels = new File(directory, MailboxRegistry.CHANNEL_DIRECTORY_NAME).getCanonicalFile();
        MailboxRegistry registry = new MailboxRegistry(directory);
        Set<String> segments = new HashSet<>();
        for (String workspace : new String[] {"..", "../escape", "a/b", "a_b", "a.b", ".", ""}) {
            registry.channelMailboxFor(workspace, "design").append("x", "s", null, null, null,
                    new WorkstreamMailbox.Provenance("design", "w1"));
            String segment = MailboxRegistry.pathSegment(workspace);
            assertTrue(workspace + " must map to a new file", segments.add(segment));
            File file = new File(new File(channels, segment), "design.ndjson").getCanonicalFile();
            assertEquals(channels, file.getParentFile().getParentFile());
            assertTrue(file.isFile());
        }
        assertFalse(new File(directory, "design.ndjson").exists());
        try {
            registry.channelMailboxFor("T01", "../x");
            fail("a malformed channel name must be refused");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage() != null);
        }
    }

    /**
     * The provenance of a channel message survives the round trip through the
     * mailbox file, and appears in the message's wire form.
     *
     * @throws IOException if the temporary directory cannot be created
     */
    @Test(timeout = 10000)
    public void provenanceIsPersistedAndRendered() throws IOException {
        File file = new File(Files.createTempDirectory("channel-mailbox").toFile(), "w2.ndjson");
        WorkstreamMailbox mailbox = new WorkstreamMailbox("w2", file);
        WorkstreamMailbox.Message sent = mailbox.append("from the channel", "job:j1", "j1", null,
                "m1", new WorkstreamMailbox.Provenance("design", "w1"));
        mailbox.append("direct", "job:j2", "j2", null, "m2");

        String json = sent.toJson();
        assertTrue(json, json.contains("\"channel\":\"design\""));
        assertTrue(json, json.contains("\"originWorkstreamId\":\"w1\""));

        WorkstreamMailbox reloaded = new WorkstreamMailbox("w2", file);
        WorkstreamMailbox.Delivery delivery = reloaded.read(0, null, 0);
        assertEquals(2, delivery.messages().size());
        assertEquals(new WorkstreamMailbox.Provenance("design", "w1"),
                delivery.messages().get(0).provenance());
        assertNull(delivery.messages().get(1).provenance());
    }

    /**
     * A retry of a channel message carrying the same identity is recognised as
     * a duplicate, exactly as a direct message is.
     */
    @Test(timeout = 10000)
    public void channelRetryIsDeduplicated() {
        WorkstreamMailbox mailbox = new WorkstreamMailbox("channel:T01/design", null);
        WorkstreamMailbox.Provenance provenance = new WorkstreamMailbox.Provenance("design", "w1");
        WorkstreamMailbox.Dedupe first = mailbox.appendIfNew("hi", "job:j1", "j1", null, "m1", provenance);
        WorkstreamMailbox.Dedupe again = mailbox.appendIfNew("hi", "job:j1", "j1", null, "m1", provenance);
        assertTrue(first.appended());
        assertFalse(again.appended());
        assertEquals(first.message().seq(), again.message().seq());
        assertEquals(1, mailbox.size());
    }
}
