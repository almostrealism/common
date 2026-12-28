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

package io.flowtree.fs;

import io.flowtree.msg.Message;
import org.almostrealism.io.JobOutput;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tests for the inventory changes of a {@link ResourceDistributionTask} that are
 * announced to peers: creating, deleting and invalidating resources, and the
 * announcements received from peers. The task runs against an
 * {@link OutputServer} on a private in-memory database, owned by a node server
 * that has no peers (see {@link LocalOutputServer#startWithNodeServer()}), so
 * every announcement reaches the task's {@link ResourceDistributionTask.InvalidateListener}
 * and no peer.
 *
 * <p>The base class snapshots and restores the current distribution task and the
 * resource-type registry; this class does the same for the current server.
 */
public class ResourceDistributionPeerTest extends ResourceDistributionStaticStateTest {

	/** The current-server singleton captured before each test. */
	private OutputServer savedServer;

	/** The server started for this test. */
	private OutputServer server;

	/** The task under test. */
	private ResourceDistributionTask task;

	/** The number of inventory changes the task has announced. */
	private AtomicInteger announcements;

	/**
	 * Captures the current server, starts a fresh one, and builds a task over it
	 * that counts its announcements.
	 *
	 * @throws IOException if the server cannot be started
	 */
	@Before
	public void startTask() throws IOException {
		savedServer = OutputServer.getCurrentServer();
		server = LocalOutputServer.startWithNodeServer();
		task = new ResourceDistributionTask(server, 1, 0);
		announcements = new AtomicInteger();
		task.setInvalidateListener(announcements::incrementAndGet);
	}

	/**
	 * Closes the server started for the test, so its accept thread and socket do
	 * not outlive it, and restores the current server captured before the test.
	 *
	 * @throws IOException if the server socket cannot be closed
	 */
	@After
	public void restoreServer() throws IOException {
		try {
			server.close();
		} finally {
			OutputServerState.setCurrentServer(savedServer);
		}
	}

	/**
	 * Creating a resource registers it and announces it once; creating it again
	 * is refused and announces nothing.
	 */
	@Test(timeout = 30000)
	public void createResourceAnnouncesNewUriOnce() {
		DistributedResource res = task.createResource("/new");

		Assert.assertNotNull(res);
		Assert.assertEquals("resource:///new", res.getURI());
		Assert.assertSame(res, task.getResource("/new"));
		Assert.assertEquals(1, announcements.get());

		Assert.assertNull(task.createResource("/new"));
		Assert.assertEquals(1, announcements.get());
	}

	/**
	 * Deleting a resource removes it from the inventory and its chunks from the
	 * database, and announces the deletion.
	 */
	@Test(timeout = 30000)
	public void deleteResourceRemovesEntryAndStoredChunks() {
		task.put("/doomed", resource("/doomed"));
		server.getDatabaseConnection().storeOutput(1L, "x".getBytes(), "/doomed", 0);

		Assert.assertTrue(task.deleteResource("/doomed"));

		Assert.assertNull(task.getResource("/doomed"));
		Assert.assertTrue(LocalOutputServer.chunks(server, "/doomed").isEmpty());
		Assert.assertEquals(1, announcements.get());
	}

	/**
	 * Deleting a directory deletes every resource beneath it, including those in
	 * nested directories, and leaves resources outside it in place.
	 */
	@Test(timeout = 30000)
	public void deleteDirectoryRemovesNestedResources() {
		task.put("/dir/a", resource("/dir/a"));
		task.put("/dir/sub/b", resource("/dir/sub/b"));
		task.put("/other", resource("/other"));

		Assert.assertTrue(task.deleteDirectory("/dir"));

		Assert.assertNull(task.getResource("/dir/a"));
		Assert.assertNull(task.getResource("/dir/sub/b"));
		Assert.assertNotNull(task.getResource("/other"));
		Assert.assertEquals(2, announcements.get());
	}

	/**
	 * Announcing the whole inventory announces each resource once and skips
	 * directories.
	 */
	@Test(timeout = 30000)
	public void notifyPeersAnnouncesOnlyResources() {
		task.put("/one", resource("/one"));
		task.put("/two", resource("/two"));
		task.createDirectory("/folder");

		Assert.assertEquals(2, task.notifyPeers());
		Assert.assertEquals(2, announcements.get());
	}

	/**
	 * A peer's announcement of an unknown resource with its size adds a resource
	 * sized accordingly and passes the announcement on.
	 *
	 * @throws IOException if the message cannot be built
	 */
	@Test(timeout = 30000)
	public void receivedUriForUnknownResourceAddsSizedResource() throws IOException {
		Message m = new Message(Message.DistributedResourceUri, -3, null);
		m.setString("/announced" + JobOutput.ENTRY_SEPARATOR + "1000001");

		Assert.assertTrue(task.recievedMessage(m, 0));

		DistributedResource res = task.getResource("/announced");
		Assert.assertNotNull(res);
		Assert.assertEquals(3, res.getSize());
		Assert.assertEquals(1, announcements.get());
	}

	/**
	 * A peer's invalidation of a known resource removes it and its stored chunks,
	 * and passes the invalidation on.
	 *
	 * @throws IOException if the message cannot be built
	 */
	@Test(timeout = 30000)
	public void receivedInvalidateRemovesKnownResource() throws IOException {
		task.put("/stale", resource("/stale"));
		server.getDatabaseConnection().storeOutput(1L, "x".getBytes(), "/stale", 0);
		Message m = new Message(Message.DistributedResourceInvalidate, -3, null);
		m.setString("/stale");

		Assert.assertTrue(task.recievedMessage(m, 0));

		Assert.assertNull(task.getResource("/stale"));
		Assert.assertTrue(LocalOutputServer.chunks(server, "/stale").isEmpty());
		Assert.assertEquals(1, announcements.get());
	}

	/**
	 * With no peers to send chunks to, the task hands out no distribution job
	 * even though one is idle.
	 */
	@Test(timeout = 30000)
	public void nextJobWithoutPeersReturnsNull() {
		Assert.assertEquals("ResourceDistributionTask (1, 0)", task.toString());
		Assert.assertNull(task.nextJob());
	}

	/**
	 * As a resource provider, the task serves the resources in its inventory and
	 * records the host to exclude when one is given.
	 */
	@Test(timeout = 30000)
	public void loadResourceServesInventory() {
		DistributedResource res = resource("/served");
		task.put("/served", res);

		Assert.assertSame(res, task.loadResource("/served"));
		Assert.assertSame(res, task.loadResource("served", "10.0.0.2"));
		Assert.assertNull(task.loadResource("/absent"));
	}

	/**
	 * Builds a single-chunk in-memory resource.
	 *
	 * @param uri the resource URI
	 * @return the resource
	 */
	private static DistributedResource resource(String uri) {
		return new DistributedResource(new ChunkResource(uri, new byte[][] { uri.getBytes() }));
	}
}
