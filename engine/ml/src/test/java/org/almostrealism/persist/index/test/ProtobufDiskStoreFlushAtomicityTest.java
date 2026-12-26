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

package org.almostrealism.persist.index.test;

import com.google.protobuf.TextFormat;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.persist.index.ProtobufDiskStore;
import org.almostrealism.persist.test.TestRecordProto;
import org.almostrealism.protobuf.Diskstore;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.almostrealism.persist.index.test.DiskStoreTestSupport.deleteRecursively;
import static org.almostrealism.persist.index.test.DiskStoreTestSupport.makeRecord;
import static org.almostrealism.persist.index.test.DiskStoreTestSupport.vec;

/**
 * Tests that {@link ProtobufDiskStore#flush()} persists the records and the
 * vector index as one snapshot, that record readers are not held up while the
 * vector index is written, and that a store written by an earlier version of the
 * store reads back unchanged.
 *
 * <p>Interleavings are produced without relying on timing: the vector-index lock
 * is held from a second thread by an {@link ProtobufDiskStore#insertEmbedding}
 * whose vector blocks when the store asks for its length, and the other threads
 * are released only once they are observed waiting.</p>
 */
public class ProtobufDiskStoreFlushAtomicityTest extends TestSuiteBase {

	/** Resource directory holding a store written before flush took both locks. */
	private static final String LEGACY_STORE = "/persist/legacy-store/";

	/**
	 * The files of the legacy store resource, by the name the store gives them.
	 * The resource holds each under a {@code .pb} name in place of {@code .bin},
	 * since binary files named {@code .bin} are not kept in the repository.
	 */
	private static final Map<String, String> LEGACY_FILES = Map.of(
			"index.bin", "index.pb",
			"batch_0000.bin", "batch_0000.pb",
			"batch_0001.bin", "batch_0001.pb",
			"hnsw.model", "hnsw.model");

	/** Name the store gives its vector index file. */
	private static final String LEGACY_HNSW_FILE = "hnsw.bin";

	/**
	 * Resource holding the legacy vector index in protobuf text format. The
	 * vector index is kept as text, unlike the other files, because its binary
	 * encoding is mostly zero bytes and is refused as a binary file; the text
	 * parses back to a message whose encoding is the file the store wrote.
	 */
	private static final String LEGACY_HNSW_TEXT = "hnsw.txtpb";

	/** Temporary directory for store files. */
	private File tempDir;

	/**
	 * Creates a temporary directory before each test.
	 *
	 * @throws IOException if directory creation fails
	 */
	@Before
	public void setUp() throws IOException {
		tempDir = Files.createTempDirectory("diskstore-flush-test").toFile();
	}

	/** Cleans up the temporary directory after each test. */
	@After
	public void tearDown() {
		deleteRecursively(tempDir);
	}

	/**
	 * A delete issued while a flush is between committing the records and saving
	 * the vector index must land entirely before or entirely after that flush on
	 * disk. If it lands in between, the committed index still holds the record
	 * while the saved vector index has already lost its vector, so after a restart
	 * the record is back but can no longer be found by search.
	 *
	 * <p>Repeated over several rounds, each against a fresh directory, because the
	 * order in which two threads waiting on the same lock acquire it is not
	 * specified.</p>
	 *
	 * @throws Exception if a thread fails or the store files cannot be copied
	 */
	@Test(timeout = 60000)
	public void deleteDuringFlushLeavesRecordsAndVectorsConsistent() throws Exception {
		for (int round = 0; round < 5; round++) {
			File dir = new File(tempDir, "round" + round);
			File copy = new File(tempDir, "copy" + round);
			Assert.assertTrue(dir.mkdirs());

			ProtobufDiskStore<TestRecordProto.TestRecord> store = open(dir);
			store.put("r0", makeRecord("r0", "zero", 0), vec(1, 0, 0, 0));
			store.put("r1", makeRecord("r1", "one", 1), vec(0, 1, 0, 0));
			store.flush();

			BlockingVector holder = new BlockingVector(1, 0, 0, 0);
			Thread embedder = start(() -> store.insertEmbedding("r0", holder));
			holder.awaitEntered();

			Thread flusher = start(store::flush);
			awaitWaiting(flusher);

			Thread deleter = start(() -> store.delete("r1"));
			awaitWaiting(deleter);

			holder.release();
			join(embedder, flusher, deleter);

			copyStoreFiles(dir, copy);
			try (ProtobufDiskStore<TestRecordProto.TestRecord> reopened = open(copy)) {
				Assert.assertEquals("round " + round + ": a persisted record has its persisted vector",
						reopened.containsKey("r1"), reopened.hasIndexedEmbedding("r1"));
				Assert.assertTrue(reopened.containsKey("r0") && reopened.hasIndexedEmbedding("r0"));
			}

			store.close();
		}
	}

	/**
	 * Record reads must not wait for the vector index to be written: a flush
	 * holds the store's monitor only while it commits the records, so a lookup
	 * issued while the vector index file is being written completes before that
	 * write does.
	 *
	 * @throws Exception if the reading thread fails
	 */
	@Test(timeout = 30000)
	public void recordReadsProceedWhileVectorIndexIsWritten() throws Exception {
		AtomicReference<String> read = new AtomicReference<>();
		AtomicReference<Boolean> completedDuringWrite = new AtomicReference<>();

		HookedStore store = new HookedStore(tempDir);
		store.put("r0", makeRecord("r0", "zero", 0), vec(1, 0, 0, 0));
		store.hook = () -> {
			Thread reader = start(() -> read.set(store.get("r0").getContent()));
			try {
				reader.join(10000);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			completedDuringWrite.set(!reader.isAlive());
		};

		store.flush();
		store.hook = null;
		store.close();

		Assert.assertEquals("a record lookup completes while the vector index is written",
				Boolean.TRUE, completedDuringWrite.get());
		Assert.assertEquals("zero", read.get());
	}

	/**
	 * A second flush that arrives while the first is writing the vector index
	 * waits for it without holding the store's monitor, so a record lookup issued
	 * while both are in progress still completes before the vector-index write
	 * does, and both flushes then complete.
	 *
	 * @throws Exception if a thread fails
	 */
	@Test(timeout = 30000)
	public void recordReadsProceedWhileAnotherFlushWaits() throws Exception {
		AtomicReference<String> read = new AtomicReference<>();
		AtomicReference<Boolean> completedDuringWrite = new AtomicReference<>();
		AtomicReference<Thread> second = new AtomicReference<>();

		HookedStore store = new HookedStore(tempDir);
		store.put("r0", makeRecord("r0", "zero", 0), vec(1, 0, 0, 0));
		store.hook = () -> {
			store.hook = null;
			second.set(start(store::flush));
			awaitWaiting(second.get());

			Thread reader = start(() -> read.set(store.get("r0").getContent()));
			try {
				reader.join(10000);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			completedDuringWrite.set(!reader.isAlive());
		};

		store.flush();
		join(second.get());
		store.close();

		Assert.assertEquals("a record lookup completes while a second flush waits",
				Boolean.TRUE, completedDuringWrite.get());
		Assert.assertEquals("zero", read.get());
	}

	/**
	 * A put with a vector and a close that both arrive while a flush is writing
	 * the vector index wait for that flush and then complete. The close persists
	 * the record and the vector the put stored, so the reopened store holds both
	 * records with their vectors.
	 *
	 * @throws Exception if a thread fails
	 */
	@Test(timeout = 30000)
	public void putAndCloseDuringFlushArePersistedTogether() throws Exception {
		AtomicReference<Thread> putter = new AtomicReference<>();
		AtomicReference<Thread> closer = new AtomicReference<>();

		HookedStore store = new HookedStore(tempDir);
		store.put("r0", makeRecord("r0", "zero", 0), vec(1, 0, 0, 0));
		store.hook = () -> {
			store.hook = null;
			putter.set(start(() -> store.put("r1", makeRecord("r1", "one", 1), vec(0, 1, 0, 0))));
			awaitWaiting(putter.get());
			closer.set(start(store::close));
			awaitWaiting(closer.get());
		};

		store.flush();
		join(putter.get(), closer.get());

		try (ProtobufDiskStore<TestRecordProto.TestRecord> reopened = open(tempDir)) {
			Assert.assertEquals(makeRecord("r0", "zero", 0), reopened.get("r0"));
			Assert.assertEquals(makeRecord("r1", "one", 1), reopened.get("r1"));
			Assert.assertTrue(reopened.hasIndexedEmbedding("r0"));
			Assert.assertTrue("the vector put during the flush is saved by the close",
					reopened.hasIndexedEmbedding("r1"));
		}
	}

	/**
	 * A store directory written before {@link ProtobufDiskStore#flush()} saved the
	 * vector index under the store's monitor reads back with the same records and
	 * vectors, and opening, flushing and closing it rewrites no batch file. The
	 * fixture holds two batches, a replaced record and a deleted one: it was
	 * written by declaring the index model {@code fixture-model}, putting
	 * {@code a} ({@code "alpha"}, 1, vector (1,0,0,0)), {@code b} ({@code "bravo"},
	 * 2, (0,1,0,0)) and {@code c} ({@code "charlie"}, 3, (0,0,1,0)), flushing,
	 * replacing {@code b} with ({@code "bravo-2"}, 22, (0,1,1,0)), deleting
	 * {@code c}, putting {@code d} ({@code "delta"}, 4, (0,0,0,1)) and {@code e}
	 * ({@code "echo"}, 5, (1,1,0,0)) and closing. Following that recipe reproduces
	 * the committed index and batch files byte for byte, and the committed vector
	 * index text (printed with {@link TextFormat}) parses back to exactly the
	 * {@code hnsw.bin} it wrote.
	 *
	 * @throws IOException if the fixture cannot be copied
	 */
	@Test(timeout = 30000)
	public void storeWrittenBeforeReadsBackIdentically() throws IOException {
		for (Map.Entry<String, String> file : LEGACY_FILES.entrySet()) {
			try (InputStream in = getClass().getResourceAsStream(LEGACY_STORE + file.getValue())) {
				Assert.assertNotNull("fixture file " + file.getValue(), in);
				Files.copy(in, new File(tempDir, file.getKey()).toPath());
			}
		}

		try (InputStream in = getClass().getResourceAsStream(LEGACY_STORE + LEGACY_HNSW_TEXT)) {
			Assert.assertNotNull("fixture file " + LEGACY_HNSW_TEXT, in);
			Diskstore.HnswIndexData.Builder hnsw = Diskstore.HnswIndexData.newBuilder();
			TextFormat.merge(new String(in.readAllBytes(), StandardCharsets.UTF_8), hnsw);
			Files.write(new File(tempDir, LEGACY_HNSW_FILE).toPath(), hnsw.build().toByteArray());
		}

		Map<String, byte[]> batches = new LinkedHashMap<>();
		for (String name : List.of("batch_0000.bin", "batch_0001.bin")) {
			batches.put(name, Files.readAllBytes(new File(tempDir, name).toPath()));
		}

		for (int pass = 0; pass < 2; pass++) {
			try (ProtobufDiskStore<TestRecordProto.TestRecord> store = open(tempDir)) {
				assertLegacyContent(store);
				store.flush();
				assertLegacyContent(store);
			}
		}

		for (Map.Entry<String, byte[]> batch : batches.entrySet()) {
			Assert.assertArrayEquals("batch file " + batch.getKey() + " is not rewritten",
					batch.getValue(), Files.readAllBytes(new File(tempDir, batch.getKey()).toPath()));
		}
	}

	/**
	 * Asserts the records and vectors of the legacy store fixture.
	 *
	 * @param store the store opened on the fixture
	 */
	private static void assertLegacyContent(ProtobufDiskStore<TestRecordProto.TestRecord> store) {
		Assert.assertEquals(4, store.size());
		Assert.assertEquals(makeRecord("a", "alpha", 1), store.get("a"));
		Assert.assertEquals(makeRecord("b", "bravo-2", 22), store.get("b"));
		Assert.assertEquals(makeRecord("d", "delta", 4), store.get("d"));
		Assert.assertEquals(makeRecord("e", "echo", 5), store.get("e"));
		Assert.assertNull("deleted record stays deleted", store.get("c"));

		List<String> scanned = new ArrayList<>();
		store.scan(record -> scanned.add(record.getId()));
		scanned.sort(String::compareTo);
		Assert.assertEquals(List.of("a", "b", "d", "e"), scanned);

		Assert.assertEquals(4, store.indexedEmbeddingCount());
		for (String id : List.of("a", "b", "d", "e")) {
			Assert.assertTrue("vector of " + id, store.hasIndexedEmbedding(id));
		}
		Assert.assertFalse(store.hasIndexedEmbedding("c"));
		Assert.assertEquals("d", store.searchIdentifiers(vec(0, 0, 0, 1), 1).get(0).id);
	}

	/**
	 * Copies the store files of one directory to another, so the copy can be
	 * opened while the original store is still open.
	 *
	 * @param from the store directory
	 * @param to   the directory to create and copy into
	 * @throws IOException if copying fails
	 */
	private static void copyStoreFiles(File from, File to) throws IOException {
		Assert.assertTrue(to.mkdirs());
		File[] files = from.listFiles();
		Assert.assertNotNull(files);
		for (File file : files) {
			if (file.isFile() && !file.getName().endsWith(".tmp")) {
				Files.copy(file.toPath(), new File(to, file.getName()).toPath(), StandardCopyOption.REPLACE_EXISTING);
			}
		}
	}

	/**
	 * Opens a plain store on a directory.
	 *
	 * @param dir the store directory
	 * @return the store
	 */
	private static ProtobufDiskStore<TestRecordProto.TestRecord> open(File dir) {
		return new ProtobufDiskStore<>(dir, TestRecordProto.TestRecord.parser());
	}

	/**
	 * Starts a daemon thread running the given action.
	 *
	 * @param action the action
	 * @return the started thread
	 */
	private static Thread start(Runnable action) {
		Thread thread = new Thread(action);
		thread.setDaemon(true);
		thread.start();
		return thread;
	}

	/**
	 * Waits until the thread is blocked or waiting on a lock, or has finished.
	 *
	 * @param thread the thread to observe
	 */
	private static void awaitWaiting(Thread thread) {
		while (thread.isAlive()) {
			Thread.State state = thread.getState();
			if (state == Thread.State.BLOCKED || state == Thread.State.WAITING) return;
			Thread.onSpinWait();
		}
	}

	/**
	 * Joins every thread, failing if any is still running after ten seconds.
	 *
	 * @param threads the threads
	 * @throws InterruptedException if interrupted while joining
	 */
	private static void join(Thread... threads) throws InterruptedException {
		for (Thread thread : threads) {
			thread.join(10000);
			Assert.assertFalse("thread finished", thread.isAlive());
		}
	}

	/**
	 * A vector that, once, blocks the thread asking for its length until released,
	 * so the caller holds whatever lock it asked under for as long as the test
	 * needs.
	 */
	private static class BlockingVector extends PackedCollection {
		/** Counted down when a thread starts waiting in {@link #getMemLength()}. */
		private final CountDownLatch entered = new CountDownLatch(1);

		/** Counted down to let the waiting thread continue. */
		private final CountDownLatch released = new CountDownLatch(1);

		/**
		 * Creates the vector.
		 *
		 * @param values the components
		 */
		BlockingVector(double... values) {
			super(values.length);
			fill(values);
			armed = true;
		}

		/** Whether the next length request blocks; set only once the vector is filled. */
		private volatile boolean armed;

		@Override
		public int getMemLength() {
			if (armed) {
				armed = false;
				entered.countDown();
				try {
					released.await(20, TimeUnit.SECONDS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}

			return super.getMemLength();
		}

		/**
		 * Waits until a thread is blocked in {@link #getMemLength()}.
		 *
		 * @throws InterruptedException if interrupted while waiting
		 */
		void awaitEntered() throws InterruptedException {
			Assert.assertTrue(entered.await(10, TimeUnit.SECONDS));
		}

		/** Lets the blocked thread continue. */
		void release() { released.countDown(); }
	}

	/** A store that runs a hook as the vector index file is closed. */
	private static class HookedStore extends ProtobufDiskStore<TestRecordProto.TestRecord> {
		/** The hook to run once, or {@code null} for none. */
		private volatile Runnable hook;

		/**
		 * Opens a store on the given directory.
		 *
		 * @param rootDir the store directory
		 */
		HookedStore(File rootDir) {
			super(rootDir, TestRecordProto.TestRecord.parser());
		}

		@Override
		protected OutputStream decorateOutput(File file, OutputStream out) {
			Runnable current = hook;
			if (current == null || !file.getName().startsWith("hnsw")) return out;

			return new FilterOutputStream(out) {
				@Override
				public void close() throws IOException {
					current.run();
					super.close();
				}
			};
		}
	}
}
