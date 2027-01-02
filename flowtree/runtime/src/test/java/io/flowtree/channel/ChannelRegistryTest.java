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

import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Verifies {@link ChannelRegistry} against a real HSQLDB file database in a
 * temporary directory.
 */
public class ChannelRegistryTest extends TestSuiteBase {

    /** The temporary database directory. */
    private File dir;
    /** The registry under test. */
    private ChannelRegistry registry;

    /** Opens a registry in a fresh temporary directory. */
    @Before
    public void setUp() throws Exception {
        dir = Files.createTempDirectory("channel-registry").toFile();
        registry = open();
    }

    /** Closes the registry. */
    @After
    public void tearDown() {
        if (registry != null) registry.close();
    }

    /** The first use creates the channel and records its creator; later uses do not. */
    @Test(timeout = 20000)
    public void useCreatesOnce() throws Exception {
        ChannelRegistry.Use first = registry.use("acme", new ChannelName("design"), "ws-a", "job-1");
        assertTrue(first.created());
        assertEquals("ws-a", first.channel().createdByWorkstream());
        assertEquals("job-1", first.channel().createdByJob());
        assertNotNull(first.channel().createdAt());

        ChannelRegistry.Use second = registry.use("acme", new ChannelName("design"), "ws-b", "job-2");
        assertFalse(second.created());
        assertEquals("ws-a", second.channel().createdByWorkstream());

        assertTrue("a channel belongs to one workspace",
                registry.use("other", new ChannelName("design"), null, null).created());
        assertEquals(1, registry.list("acme").size());
    }

    /** Channels survive closing and reopening the database. */
    @Test(timeout = 20000)
    public void channelsArePersisted() throws Exception {
        registry.use("acme", new ChannelName("design"), "ws-a", null);
        registry.update("acme", new ChannelName("design"), "Design talk", null);
        registry.close();
        registry = open();

        ChannelRegistry.Channel channel = registry.find("acme", new ChannelName("design"));
        assertNotNull(channel);
        assertEquals("Design talk", channel.description());
        assertNull(registry.find("acme", new ChannelName("missing")));
    }

    /** No more than the cap of live channels may exist; archiving one frees a place. */
    @Test(timeout = 60000)
    public void liveChannelCapIsEnforced() throws Exception {
        for (int i = 0; i < ChannelRegistry.MAX_LIVE_CHANNELS_PER_WORKSPACE; i++) {
            registry.use("acme", new ChannelName("topic-" + i), null, null);
        }
        try {
            registry.use("acme", new ChannelName("one-too-many"), null, null);
            fail("the cap must refuse another live channel");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains(String.valueOf(ChannelRegistry.MAX_LIVE_CHANNELS_PER_WORKSPACE)));
        }
        assertTrue("existing channels can still be used",
                registry.find("acme", new ChannelName("topic-0")) != null
                        && !registry.use("acme", new ChannelName("topic-0"), null, null).created());

        registry.update("acme", new ChannelName("topic-0"), null, true);
        assertTrue(registry.use("acme", new ChannelName("one-too-many"), null, null).created());
        try {
            registry.update("acme", new ChannelName("topic-0"), null, false);
            fail("unarchiving must respect the cap");
        } catch (IllegalStateException expected) {
            assertTrue(registry.find("acme", new ChannelName("topic-0")).archived());
        }
    }

    /** Archiving keeps the channel listed and reports it on use. */
    @Test(timeout = 20000)
    public void archiveKeepsTheChannel() throws Exception {
        registry.use("acme", new ChannelName("old-news"), null, null);
        ChannelRegistry.Channel archived = registry.update("acme", new ChannelName("old-news"), null, true);
        assertTrue(archived.archived());
        assertTrue(registry.use("acme", new ChannelName("old-news"), null, null).channel().archived());
        assertEquals(1, registry.list("acme").size());
        assertNull(registry.update("acme", new ChannelName("unknown"), "x", null));
    }

    /**
     * {@link ChannelRegistry#archivedNames} lists only the archived channels
     * of the named workspace, in name order, and drops a channel once it is
     * unarchived.
     */
    @Test(timeout = 20000)
    public void archivedNamesListsOnlyArchivedChannelsOfTheWorkspace() throws Exception {
        assertTrue(registry.archivedNames("acme").isEmpty());
        registry.use("acme", new ChannelName("zeta"), null, null);
        registry.use("acme", new ChannelName("alpha"), null, null);
        registry.use("acme", new ChannelName("live"), null, null);
        registry.use("other", new ChannelName("alpha"), null, null);
        registry.update("acme", new ChannelName("zeta"), null, true);
        registry.update("acme", new ChannelName("alpha"), null, true);

        assertEquals(List.of("alpha", "zeta"), registry.archivedNames("acme"));
        assertTrue("another workspace's channel of the same name is not archived",
                registry.archivedNames("other").isEmpty());
        assertTrue(registry.archivedNames("unknown").isEmpty());

        registry.update("acme", new ChannelName("zeta"), null, false);
        assertEquals(List.of("alpha"), registry.archivedNames("acme"));
    }

    /** Renaming a workspace moves its channels and leaves others alone. */
    @Test(timeout = 20000)
    public void renameMovesChannels() throws Exception {
        registry.use("acme", new ChannelName("design"), null, null);
        registry.use("acme", new ChannelName("ops"), null, null);
        registry.use("other", new ChannelName("design"), null, null);

        assertEquals(2, registry.renameWorkspace("acme", "acme-corp"));
        List<ChannelRegistry.Channel> moved = registry.list("acme-corp");
        assertEquals(2, moved.size());
        assertEquals("design", moved.get(0).name());
        assertTrue(registry.list("acme").isEmpty());
        assertEquals(1, registry.list("other").size());
    }

    /** Opens a registry over the temporary directory. */
    private ChannelRegistry open() {
        ChannelRegistry opened = new ChannelRegistry(new File(dir, ChannelRegistry.DATABASE_NAME).getAbsolutePath());
        assertTrue(opened.initialize());
        return opened;
    }
}
