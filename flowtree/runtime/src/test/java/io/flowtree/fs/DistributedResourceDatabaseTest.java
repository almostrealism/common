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

import io.almostrealism.db.DatabaseConnection;
import io.almostrealism.db.Query;
import io.almostrealism.persist.ResourceHeaderParser;
import io.almostrealism.resource.IOStreams;
import io.almostrealism.resource.Permissions;
import org.almostrealism.io.JobOutput;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;

/**
 * Tests for the parts of {@link DistributedResource}, {@link ConcatenatedResource}
 * and {@link ResourceDistributionTask} that store chunks in, and load them from,
 * the local database of the current {@link OutputServer}. Each test runs against
 * a fresh server on a private in-memory database (see {@link LocalOutputServer}).
 *
 * <p>The base class snapshots and restores the current distribution task and the
 * resource-type registry; this class does the same for the current server.
 */
public class DistributedResourceDatabaseTest extends ResourceDistributionStaticStateTest {

	/** The fixed size of a {@link DistributedResource} chunk, in bytes. */
	private static final int CHUNK_SIZE = 500_000;

	/** The current-server singleton captured before each test. */
	private OutputServer savedServer;

	/** The server started for this test. */
	private OutputServer server;

	/**
	 * Captures the current server and starts a fresh one for the test, owned by
	 * a node server with no peers.
	 *
	 * @throws IOException if the server cannot be started
	 */
	@Before
	public void startServer() throws IOException {
		savedServer = OutputServer.getCurrentServer();
		server = LocalOutputServer.startWithNodeServer();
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
	 * Loading a resource from a stream commits its chunk to the local database,
	 * so a second resource with the same URI, holding nothing in memory, reads the
	 * same bytes back from the database.
	 *
	 * @throws IOException if the stream cannot be read
	 */
	@Test(timeout = 30000)
	public void streamedResourceReloadsFromLocalDatabase() throws IOException {
		new InMemoryTask();
		byte[] payload = "payload".getBytes();

		DistributedResource written = new DistributedResource("/doc");
		written.loadFromStream(new ByteArrayInputStream(payload));

		Assert.assertTrue(written.isLoaded());
		Assert.assertEquals(1, written.getSize());
		Assert.assertEquals(payload.length, written.getTotalBytes());

		Map rows = chunks("resource:///doc");
		Assert.assertEquals(1, rows.size());
		Assert.assertArrayEquals(payload, (byte[]) rows.get("0"));

		DistributedResource read = new DistributedResource("/doc");
		Assert.assertNull(read.getData());
		Assert.assertArrayEquals(payload, drain(read.getInputStream()));
		Assert.assertTrue(read.isLoaded());
		Assert.assertEquals(payload.length, read.getTotalBytes());
	}

	/**
	 * A stream longer than one chunk is split at the chunk size, each chunk is
	 * committed under its own index, and a reload reproduces every byte.
	 *
	 * @throws IOException if the stream cannot be read
	 */
	@Test(timeout = 60000)
	public void streamLongerThanOneChunkIsSplit() throws IOException {
		new InMemoryTask();
		byte[] payload = new byte[CHUNK_SIZE + 3];
		for (int i = 0; i < payload.length; i++) {
			payload[i] = (byte) (i % 251);
		}

		DistributedResource written = new DistributedResource("/large");
		written.loadFromStream(new ByteArrayInputStream(payload));

		Assert.assertEquals(2, written.getSize());
		Assert.assertEquals(payload.length, written.getTotalBytes());

		Map rows = chunks("resource:///large");
		Assert.assertEquals(CHUNK_SIZE, ((byte[]) rows.get("0")).length);
		Assert.assertArrayEquals(Arrays.copyOfRange(payload, CHUNK_SIZE, payload.length), (byte[]) rows.get("1"));

		Assert.assertArrayEquals(payload, drain(new DistributedResource("/large").getInputStream()));
	}

	/**
	 * An empty stream leaves the resource without data and commits nothing.
	 *
	 * @throws IOException if the stream cannot be read
	 */
	@Test(timeout = 30000)
	public void emptyStreamLoadsNothing() throws IOException {
		new InMemoryTask();
		DistributedResource res = new DistributedResource("/empty");

		res.loadFromStream(new ByteArrayInputStream(new byte[0]));

		Assert.assertNull(res.getData());
		Assert.assertFalse(res.isLoaded());
		Assert.assertTrue(chunks("resource:///empty").isEmpty());
	}

	/**
	 * Loading from a peer announces nothing until the peer sends the chunk count,
	 * then requests each chunk in order, skips a chunk the peer cannot supply, and
	 * ends the exchange with a negative index. Received chunks are counted toward
	 * the total and committed to the local database.
	 *
	 * @throws IOException if the exchange fails
	 */
	@Test(timeout = 30000)
	public void loadFromPeerRequestsEveryChunkAndCommitsReceivedOnes() throws IOException {
		new InMemoryTask();
		DistributedResource res = new DistributedResource("/peer");

		ByteArrayOutputStream peer = new ByteArrayOutputStream();
		DataOutputStream reply = new DataOutputStream(peer);
		reply.writeInt(2);
		reply.writeInt(3);
		reply.write("abc".getBytes());
		reply.writeInt(-1);
		ByteArrayOutputStream requests = new ByteArrayOutputStream();

		res.load(streams(peer.toByteArray(), requests));

		Assert.assertArrayEquals(new int[] { 0, 1, -1 }, ints(requests.toByteArray()));
		Assert.assertEquals(2, res.getSize());
		Assert.assertEquals(3L, res.getTotalBytes());
		Assert.assertFalse("the chunk the peer could not supply is still missing", res.isLoaded());

		byte[] first = ((byte[][]) res.getData())[0];
		Assert.assertArrayEquals("abc".getBytes(), Arrays.copyOf(first, 3));
		Assert.assertEquals(Collections.singleton("0"), chunks("resource:///peer").keySet());
	}

	/**
	 * When the resource already holds some chunks and the peer announces more,
	 * only the chunks not yet held are requested, and the held ones still count
	 * toward the total.
	 *
	 * @throws IOException if the exchange fails
	 */
	@Test(timeout = 30000)
	public void loadFromPeerKeepsChunksAlreadyHeld() throws IOException {
		new InMemoryTask();
		DistributedResource res = new DistributedResource(new ChunkResource("/partial", new byte[][] { "xy".getBytes() }));

		ByteArrayOutputStream peer = new ByteArrayOutputStream();
		DataOutputStream reply = new DataOutputStream(peer);
		reply.writeInt(2);
		reply.writeInt(1);
		reply.write('z');
		ByteArrayOutputStream requests = new ByteArrayOutputStream();

		res.load(streams(peer.toByteArray(), requests));

		Assert.assertArrayEquals(new int[] { 1, -1 }, ints(requests.toByteArray()));
		Assert.assertEquals(2, res.getSize());
		Assert.assertEquals(3L, res.getTotalBytes());
		Assert.assertTrue(res.isLoaded());
		Assert.assertArrayEquals("xy".getBytes(), ((byte[][]) res.getData())[0]);
	}

	/**
	 * Sending a chunk that is not held in memory loads it from the local database
	 * before transmitting its length and bytes.
	 *
	 * @throws IOException if the exchange fails
	 */
	@Test(timeout = 30000)
	public void sendLoadsUncachedChunkFromLocalDatabase() throws IOException {
		new InMemoryTask();
		server.getDatabaseConnection().storeOutput(1L, "db".getBytes(), "resource:///sized", 0);
		DistributedResource res = new DistributedResource("/sized", new Permissions(), 2L);
		Assert.assertFalse(res.isLoaded());

		ByteArrayOutputStream request = new ByteArrayOutputStream();
		DataOutputStream peer = new DataOutputStream(request);
		peer.writeInt(0);
		peer.writeInt(-1);
		ByteArrayOutputStream sent = new ByteArrayOutputStream();

		res.send(streams(request.toByteArray(), sent));

		DataInputStream result = new DataInputStream(new ByteArrayInputStream(sent.toByteArray()));
		Assert.assertEquals(1, result.readInt());
		Assert.assertEquals(2, result.readInt());
		Assert.assertEquals('d', result.readByte());
		Assert.assertEquals('b', result.readByte());
		Assert.assertEquals(0, result.available());
		Assert.assertTrue(res.isLoaded());
	}

	/**
	 * A chunk that is neither in memory, nor in the local database, nor held by
	 * any peer is answered with a negative length, and the exchange continues.
	 *
	 * @throws IOException if the exchange fails
	 */
	@Test(timeout = 30000)
	public void sendAnswersUnavailableChunkWithNegativeLength() throws IOException {
		new InMemoryTask();
		server.getDatabaseConnection().storeOutput(1L, "first".getBytes(), "resource:///half", 0);
		DistributedResource res = new DistributedResource("/half", new Permissions(), CHUNK_SIZE + 1L);

		ByteArrayOutputStream request = new ByteArrayOutputStream();
		DataOutputStream peer = new DataOutputStream(request);
		peer.writeInt(1);
		peer.writeInt(0);
		peer.writeInt(-1);
		ByteArrayOutputStream sent = new ByteArrayOutputStream();

		res.send(streams(request.toByteArray(), sent));

		DataInputStream result = new DataInputStream(new ByteArrayInputStream(sent.toByteArray()));
		Assert.assertEquals(2, result.readInt());
		Assert.assertEquals(-1, result.readInt());
		Assert.assertEquals(5, result.readInt());
		byte[] first = new byte[5];
		result.readFully(first);
		Assert.assertArrayEquals("first".getBytes(), first);
		Assert.assertEquals(0, result.available());
	}

	/**
	 * Writing to the task's output stream for a URI it does not know creates the
	 * resource, and the written bytes are loaded into it and committed.
	 *
	 * @throws Exception if writing fails or the load does not finish
	 */
	@Test(timeout = 30000)
	public void outputStreamCreatesMissingResource() throws Exception {
		ResourceDistributionTask task = new ResourceDistributionTask(server, 0, 0);

		try (OutputStream out = task.getOutputStream("/fresh")) {
			out.write("fresh bytes".getBytes());
		}

		DistributedResource res = task.getResource("/fresh");
		Assert.assertNotNull(res);
		awaitLoaded(res);
		Assert.assertArrayEquals("fresh bytes".getBytes(), (byte[]) chunks("resource:///fresh").get("0"));
	}

	/**
	 * Loading a {@code file:} URI that no peer serves reads the file, files the
	 * resource under {@code /files/<name>} and registers it with the current task.
	 *
	 * @throws IOException if the file cannot be written or read
	 */
	@Test(timeout = 30000)
	public void loadFromFileUriImportsFileUnderFiles() throws IOException {
		InMemoryTask task = new InMemoryTask();
		Path file = Files.createTempFile("distributed-resource", ".txt");

		try {
			Files.write(file, "file content".getBytes());
			DistributedResource res = new DistributedResource(file.toUri().toString());

			res.loadFromURI();

			String uri = "/files/" + file.getFileName();
			Assert.assertEquals(uri, res.getURI());
			Assert.assertSame(res, task.getResource(uri));
			Assert.assertArrayEquals("file content".getBytes(), drain(res.getInputStream()));
			Assert.assertArrayEquals("file content".getBytes(), (byte[]) chunks(uri).get("0"));
		} finally {
			Files.deleteIfExists(file);
		}
	}

	/**
	 * Wrapping a resource keeps its data unless its first chunk carries a
	 * recognised header, in which case the matching subclass is returned under
	 * the same URI.
	 */
	@Test(timeout = 30000)
	public void wrappedResourceResolvesByHeader() {
		new InMemoryTask();
		byte[][] plain = { "plain".getBytes() };

		DistributedResource wrapped = DistributedResource.createDistributedResource(new ChunkResource("/w", plain));
		Assert.assertEquals(DistributedResource.class, wrapped.getClass());
		Assert.assertSame(plain, wrapped.getData());

		DistributedResource typed = DistributedResource.createDistributedResource(
				new ChunkResource("/t", new byte[][] { "<ConcatenatedResource>/dir\n".getBytes() }));
		Assert.assertTrue(typed instanceof ConcatenatedResource);
		Assert.assertEquals("resource:///t", typed.getURI());
	}

	/**
	 * A resource announced with its size has its chunks allocated from that size,
	 * and its first chunk is read from the database to choose its type.
	 */
	@Test(timeout = 30000)
	public void sizedResourceIsAllocatedFromSize() {
		new InMemoryTask();
		server.getDatabaseConnection().storeOutput(1L, "x".getBytes(), "resource:///sized2", 0);

		DistributedResource res = DistributedResource.createDistributedResource("/sized2", CHUNK_SIZE * 3);

		Assert.assertEquals(DistributedResource.class, res.getClass());
		Assert.assertEquals(3, res.getSize());
		Assert.assertEquals(CHUNK_SIZE * 3L, res.getTotalBytes());
	}

	/**
	 * When the class a header parser selects cannot be used — it is not a
	 * {@link DistributedResource}, it is abstract, or its constructor is
	 * inaccessible — the resource is returned as a plain
	 * {@link DistributedResource} rather than failing.
	 */
	@Test(timeout = 30000)
	public void unusableResourceClassFallsBackToDistributedResource() {
		new InMemoryTask();
		ResourceDistributionTask.addResourceClass(new FixedHeaderParser("<string>", String.class));
		ResourceDistributionTask.addResourceClass(new FixedHeaderParser("<abstract>", AbstractResource.class));
		ResourceDistributionTask.addResourceClass(new FixedHeaderParser("<private>", PrivateResource.class));

		for (String header : new String[] { "<string>", "<abstract>", "<private>" }) {
			DistributedResource res = DistributedResource.createDistributedResource(
					new ChunkResource("/h", new byte[][] { header.getBytes() }));
			Assert.assertEquals(header, DistributedResource.class, res.getClass());
			Assert.assertArrayEquals(header, header.getBytes(), ((byte[][]) res.getData())[0]);
		}
	}

	/**
	 * The permissions given at construction are the ones the resource reports,
	 * and a leading-slash URI is normalised as with the other constructors.
	 */
	@Test(timeout = 30000)
	public void permissionsConstructorKeepsPermissions() {
		Permissions perms = new Permissions("bob");

		DistributedResource res = new DistributedResource("/owned", perms);

		Assert.assertSame(perms, res.getPermissions());
		Assert.assertEquals("resource:///owned", res.getURI());
		Assert.assertEquals(-1, res.getSize());
	}

	/** A resource class that cannot be instantiated because it is abstract. */
	public abstract static class AbstractResource extends DistributedResource {
	}

	/** A resource class whose constructor is not accessible to the factory. */
	public static final class PrivateResource extends DistributedResource {
		/** Not accessible outside this class. */
		private PrivateResource() {
		}
	}

	/** A header parser that selects a fixed class for content beginning with a fixed prefix. */
	private static final class FixedHeaderParser implements ResourceHeaderParser {
		/** The prefix that selects {@link #type}. */
		private final String prefix;

		/** The class selected for matching content. */
		private final Class type;

		/**
		 * Creates a parser selecting {@code type} for content starting with {@code prefix}.
		 *
		 * @param prefix the header prefix
		 * @param type   the class to select
		 */
		FixedHeaderParser(String prefix, Class type) {
			this.prefix = prefix;
			this.type = type;
		}

		@Override
		public boolean doesHeaderMatch(byte[] head) {
			return new String(head).startsWith(prefix);
		}

		@Override
		public Class getResourceClass() {
			return type;
		}
	}

	/**
	 * Clearing a resource discards its in-memory chunks and releases its bytes
	 * from the current task's cache total.
	 */
	@Test(timeout = 30000)
	public void clearReleasesChunksFromCache() {
		CacheRecordingTask task = new CacheRecordingTask();
		DistributedResource res = new DistributedResource(new ChunkResource("/cached", new byte[][] { "data".getBytes() }));

		res.clear();

		Assert.assertNull(res.getData());
		Assert.assertFalse(res.isLoaded());
		Assert.assertEquals(-4L, task.cache);
	}

	/**
	 * A stored chunk that begins with the concatenated-resource header makes
	 * {@link DistributedResource#createDistributedResource(String)} return a
	 * {@link ConcatenatedResource}, whose stream is the concatenation of the
	 * named directory's children and whose total size matches that stream.
	 *
	 * @throws IOException if the stream cannot be read
	 */
	@Test(timeout = 30000)
	public void storedHeaderResolvesToConcatenatedResource() throws IOException {
		InMemoryTask task = new InMemoryTask();
		task.put("/dir/a", new DistributedResource(new ChunkResource("/dir/a", new byte[][] { "AA".getBytes() })));
		task.put("/dir/b", new DistributedResource(new ChunkResource("/dir/b", new byte[][] { "BBB".getBytes() })));
		server.getDatabaseConnection().storeOutput(1L, "<ConcatenatedResource>/dir\n".getBytes(), "resource:///cat", 0);

		DistributedResource res = DistributedResource.createDistributedResource("/cat");

		Assert.assertTrue(res instanceof ConcatenatedResource);
		Assert.assertEquals("resource:///cat", res.getURI());
		byte[] content = drain(res.getInputStream());
		Assert.assertArrayEquals("AA\nBBB\n".getBytes(), content);
		Assert.assertEquals(content.length, res.getTotalBytes());
	}

	/**
	 * A stored chunk without a recognised header leaves
	 * {@link DistributedResource#createDistributedResource(String)} returning a
	 * plain {@link DistributedResource}.
	 */
	@Test(timeout = 30000)
	public void storedPlainChunkResolvesToDistributedResource() {
		new InMemoryTask();
		server.getDatabaseConnection().storeOutput(1L, "plain".getBytes(), "resource:///plain", 0);

		DistributedResource res = DistributedResource.createDistributedResource("/plain");

		Assert.assertEquals(DistributedResource.class, res.getClass());
		Assert.assertEquals("resource:///plain", res.getURI());
	}

	/**
	 * {@link ConcatenatedResource#createConcatenatedResource(String, String)}
	 * writes the header naming the directory through the task's output stream,
	 * which loads it into the resource on a background thread and commits it,
	 * after which the URI resolves to a {@link ConcatenatedResource}.
	 *
	 * @throws Exception if writing fails or the load does not finish
	 */
	@Test(timeout = 30000)
	public void createConcatenatedResourceStoresHeader() throws Exception {
		InMemoryTask task = new InMemoryTask();
		DistributedResource target = new DistributedResource("/joined");
		task.put("/joined", target);

		ConcatenatedResource.createConcatenatedResource("/joined", "/dir");
		awaitLoaded(target);

		String header = "<ConcatenatedResource>/dir" + System.lineSeparator();
		Assert.assertArrayEquals(header.getBytes(), (byte[]) chunks("resource:///joined").get("0"));
		Assert.assertTrue(DistributedResource.createDistributedResource("/joined") instanceof ConcatenatedResource);
	}

	/**
	 * Constructing a task against a server loads the stored resource URIs into
	 * its inventory; a stored resource can then be queried for a chunk, which is
	 * read from the database. Rows without a URI (job output) are ignored.
	 */
	@Test(timeout = 30000)
	public void taskLoadsStoredResourcesFromDatabase() {
		server.getDatabaseConnection().storeOutput(1L, "data".getBytes(), "resource:///stored", 0);
		server.accept(new JobOutput("job", "u", "p", "not a resource"));

		ResourceDistributionTask task = new ResourceDistributionTask(server, 0, 0);

		Query q = new Query(server.getTable(), DatabaseConnection.uriColumn, DatabaseConnection.indexColumn);
		q.setValue(0, "resource:///stored");
		q.setValue(1, "0");
		Map result = task.executeQuery(q);
		Assert.assertEquals(1, result.size());
		Assert.assertArrayEquals("data".getBytes(), (byte[]) result.get(0));
		Assert.assertTrue(task.isDirectory("/files/"));
	}

	/**
	 * A distribution job encodes the least-replicated stored chunk, carrying its
	 * URI, index and data. With nothing stored, there is nothing to encode.
	 *
	 * <p>This characterizes the current output, which is a known defect tracked
	 * in the project's backlog: it separates entries with {@code :} and {@code =},
	 * not the {@link io.flowtree.job.JobFactory#ENTRY_SEPARATOR} and
	 * {@link io.flowtree.job.JobFactory#KEY_VALUE_SEPARATOR} the job decoder
	 * splits on, so a receiving node cannot rebuild the job. When the encoder is
	 * fixed, a round trip through the decoder should replace this assertion.
	 */
	@Test(timeout = 30000)
	public void jobEncodesStoredChunk() {
		ResourceDistributionTask empty = new ResourceDistributionTask(server, 0, 0);
		Assert.assertNull(new ResourceDistributionTask.ResourceDistributionJob(empty).encode());

		server.getDatabaseConnection().storeOutput(1000L, "hello".getBytes(), "resource:///chunk", 0);
		ResourceDistributionTask task = new ResourceDistributionTask(server, 0, 0);

		String encoded = new ResourceDistributionTask.ResourceDistributionJob(task).encode();

		Assert.assertEquals(ResourceDistributionTask.ResourceDistributionJob.class.getName()
				+ ":uri=resource:///chunk:i=0:RAW:hello", encoded);
	}

	/**
	 * A distribution job reconstructed on the receiving node stores the data it
	 * carries in that node's database, under the URI and index it was given.
	 */
	@Test(timeout = 30000)
	public void receivedJobStoresChunk() {
		ResourceDistributionTask.ResourceDistributionJob job = new ResourceDistributionTask.ResourceDistributionJob();

		job.set("uri", "/received");
		job.set("i", "3");
		job.set("RAW", "payload");

		Map rows = chunks("/received");
		Assert.assertEquals(1, rows.size());
		Assert.assertArrayEquals("payload".getBytes(), (byte[]) rows.get("3"));
	}

	/**
	 * Removing a URI from the local database deletes every chunk stored under it
	 * and leaves other URIs untouched.
	 */
	@Test(timeout = 30000)
	public void removeFromLocalDatabaseDeletesOnlyThatUri() {
		InMemoryTask task = new InMemoryTask();
		server.getDatabaseConnection().storeOutput(1L, "a".getBytes(), "/gone", 0);
		server.getDatabaseConnection().storeOutput(2L, "b".getBytes(), "/gone", 1);
		server.getDatabaseConnection().storeOutput(3L, "c".getBytes(), "/kept", 0);

		task.removeFromLocalDB("/gone");

		Assert.assertTrue(chunks("/gone").isEmpty());
		Assert.assertEquals(1, chunks("/kept").size());
	}

	/**
	 * A task that records the cache total reported to it, so a test can observe
	 * what a resource adds to and releases from the shared cache.
	 */
	private static final class CacheRecordingTask extends InMemoryTask {
		/** The running cache total reported by resources. */
		long cache;

		@Override
		protected void addCache(long tot) {
			cache += tot;
		}

		@Override
		protected void subtractCache(long tot) {
			cache -= tot;
		}
	}

	/**
	 * Returns the chunks stored under a URI, keyed by chunk index.
	 *
	 * @param uri the stored URI
	 * @return the chunk bytes keyed by index string
	 */
	private Map chunks(String uri) {
		return LocalOutputServer.chunks(server, uri);
	}

	/**
	 * Waits, holding the resource's lock between checks, until a background load
	 * has finished loading the resource.
	 *
	 * @param res the resource being loaded
	 * @throws InterruptedException if interrupted while waiting
	 */
	private static void awaitLoaded(DistributedResource res) throws InterruptedException {
		while (true) {
			synchronized (res) {
				if (res.isLoaded()) return;
			}

			Thread.sleep(10);
		}
	}

	/**
	 * Builds the streams of a peer exchange.
	 *
	 * @param incoming what the peer sends
	 * @param outgoing where what is sent to the peer is collected
	 * @return the streams
	 */
	private static IOStreams streams(byte[] incoming, ByteArrayOutputStream outgoing) {
		IOStreams io = new IOStreams();
		io.in = new DataInputStream(new ByteArrayInputStream(incoming));
		io.out = new DataOutputStream(outgoing);
		return io;
	}

	/**
	 * Decodes a sequence of big-endian integers.
	 *
	 * @param bytes the encoded integers
	 * @return the integers
	 * @throws IOException if the bytes cannot be read
	 */
	private static int[] ints(byte[] bytes) throws IOException {
		DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
		int[] values = new int[bytes.length / Integer.BYTES];
		for (int i = 0; i < values.length; i++) {
			values[i] = in.readInt();
		}
		return values;
	}

	/**
	 * Reads every byte from a stream.
	 *
	 * @param in the stream to drain
	 * @return the bytes read before end-of-stream
	 * @throws IOException if the stream cannot be read
	 */
	private static byte[] drain(InputStream in) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		int b;
		while ((b = in.read()) >= 0) {
			out.write(b);
		}
		return out.toByteArray();
	}
}
