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

package org.almostrealism.audio;

import org.almostrealism.audio.data.SampleOrigin;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.data.WaveDetailsStore;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Tests that {@link LibraryRecordChanges} releases the store's durable copy of an origin only
 * once the record carrying it has been flushed, and retries a release the store failed.
 */
public class LibraryRecordChangesTest extends TestSuiteBase {
	/** The origin recorded in these tests. */
	private static final SampleOrigin ORIGIN = new SampleOrigin("Store", "Pack", "https://example.com/pack");

	/** The records of the simulated library, by identifier. */
	private final Map<String, WaveDetails> records = new HashMap<>();

	/** The simulated store, which persists pending origins. */
	private final PendingStore store = new PendingStore();

	/** The record changes under test, writing into {@link #records}. */
	private final LibraryRecordChanges changes = new LibraryRecordChanges(store, new RecordWrites(),
			(identifier, change) -> {
				WaveDetails details = records.get(identifier);
				return details != null && change.test(details) ? details : null;
			},
			details -> { });

	/**
	 * An origin added to an existing record is held by the store until a release that
	 * follows the write; the release then forgets it.
	 */
	@Test(timeout = 10000)
	public void releaseForgetsOriginOfFlushedRecord() {
		records.put("a", new WaveDetails("a"));

		Assert.assertTrue(changes.record("a", ORIGIN));
		Assert.assertEquals(List.of(ORIGIN), records.get("a").getOrigins().all());
		Assert.assertEquals(List.of(ORIGIN), store.pendingOrigins().get("a"));

		int[] flushes = { 0 };
		changes.releaseAppliedPendingOrigins(() -> flushes[0]++);
		Assert.assertEquals(1, flushes[0]);
		Assert.assertNull(store.pendingOrigins().get("a"));
	}

	/**
	 * An origin for content with no record yet stays held by the store across a release,
	 * since nothing on disk carries it.
	 */
	@Test(timeout = 10000)
	public void releaseKeepsOriginWithoutRecord() {
		Assert.assertTrue(changes.record("b", ORIGIN));
		Assert.assertEquals(List.of(ORIGIN), changes.pending("b"));

		changes.releaseAppliedPendingOrigins(() -> { });
		Assert.assertEquals(List.of(ORIGIN), store.pendingOrigins().get("b"));
	}

	/**
	 * When the store fails to forget an origin, the failure is thrown and the next release
	 * forgets it, instead of leaving it held in the store for good.
	 */
	@Test(timeout = 10000)
	public void failedReleaseIsRetried() {
		records.put("a", new WaveDetails("a"));
		Assert.assertTrue(changes.record("a", ORIGIN));

		store.failRemoval = true;
		try {
			changes.releaseAppliedPendingOrigins(() -> { });
			Assert.fail("the store's removal should have failed");
		} catch (IllegalStateException expected) {
			// the store could not rewrite its pending origins
		}
		Assert.assertEquals(List.of(ORIGIN), store.pendingOrigins().get("a"));

		store.failRemoval = false;
		changes.releaseAppliedPendingOrigins(() -> { });
		Assert.assertNull("the retried release reached the store", store.pendingOrigins().get("a"));
	}

	/**
	 * A record that carried a pending origin, then was deleted and created again by an
	 * analysis that knew nothing of the origin, gets the origin back at the release instead
	 * of the store forgetting it; the store holds it until a later release follows that write.
	 */
	@Test(timeout = 10000)
	public void releaseRestoresOriginOfRecreatedRecord() {
		Assert.assertTrue(changes.record("c", ORIGIN));
		changes.writeWithPendingOrigins(new WaveDetails("c"), d -> records.put("c", d));
		Assert.assertEquals(List.of(ORIGIN), records.get("c").getOrigins().all());

		records.remove("c");
		changes.writeWithPendingOrigins(new WaveDetails("c"), d -> records.put("c", d));
		Assert.assertEquals(List.of(), records.get("c").getOrigins().all());

		changes.releaseAppliedPendingOrigins(() -> { });
		Assert.assertEquals(List.of(ORIGIN), records.get("c").getOrigins().all());
		Assert.assertEquals("held until the restoring write is flushed",
				List.of(ORIGIN), store.pendingOrigins().get("c"));

		changes.releaseAppliedPendingOrigins(() -> { });
		Assert.assertNull(store.pendingOrigins().get("c"));
		Assert.assertEquals(List.of(ORIGIN), records.get("c").getOrigins().all());
	}

	/**
	 * A record that carried a pending origin and was deleted before the release leaves the
	 * origin held, in the store and pending, so the record analysis creates next carries it.
	 */
	@Test(timeout = 10000)
	public void releaseKeepsOriginOfDeletedRecord() {
		Assert.assertTrue(changes.record("d", ORIGIN));
		changes.writeWithPendingOrigins(new WaveDetails("d"), d -> records.put("d", d));
		Assert.assertEquals(List.of(), changes.pending("d"));

		records.remove("d");
		changes.releaseAppliedPendingOrigins(() -> { });
		Assert.assertEquals(List.of(ORIGIN), store.pendingOrigins().get("d"));
		Assert.assertEquals(List.of(ORIGIN), changes.pending("d"));

		changes.writeWithPendingOrigins(new WaveDetails("d"), d -> records.put("d", d));
		Assert.assertEquals(List.of(ORIGIN), records.get("d").getOrigins().all());

		changes.releaseAppliedPendingOrigins(() -> { });
		Assert.assertNull(store.pendingOrigins().get("d"));
	}

	/**
	 * A record that already carries every origin the store holds needs no further write, so
	 * one release forgets them.
	 */
	@Test(timeout = 10000)
	public void releaseForgetsOriginOfRecordCreatedWithIt() {
		Assert.assertTrue(changes.record("e", ORIGIN));
		changes.writeWithPendingOrigins(new WaveDetails("e"), d -> records.put("e", d));

		changes.releaseAppliedPendingOrigins(() -> { });
		Assert.assertNull(store.pendingOrigins().get("e"));
		Assert.assertEquals(List.of(ORIGIN), records.get("e").getOrigins().all());
	}

	/**
	 * A {@link WaveDetailsStore} that holds only pending origins, in memory, and can be made
	 * to fail their removal the way a store fails when it cannot rewrite them.
	 */
	private static final class PendingStore implements WaveDetailsStore {
		/** The pending origins held, by identifier. */
		private final Map<String, List<SampleOrigin>> pending = new LinkedHashMap<>();

		/** Whether {@link #removePendingOrigins(String)} fails. */
		private boolean failRemoval;

		@Override public boolean persistsPendingOrigins() { return true; }

		@Override
		public void putPendingOrigin(String identifier, SampleOrigin origin) {
			List<SampleOrigin> origins = pending.computeIfAbsent(identifier, id -> new ArrayList<>());
			if (!origins.contains(origin)) origins.add(origin);
		}

		@Override
		public void removePendingOrigins(String identifier) {
			if (failRemoval) throw new IllegalStateException("pending origins could not be rewritten");
			pending.remove(identifier);
		}

		@Override
		public Map<String, List<SampleOrigin>> pendingOrigins() {
			Map<String, List<SampleOrigin>> copy = new LinkedHashMap<>();
			pending.forEach((id, origins) -> copy.put(id, List.copyOf(origins)));
			return copy;
		}

		@Override public Set<String> allIdentifiers() { return Set.of(); }
		@Override public int size() { return 0; }
		@Override public boolean containsKey(String identifier) { return false; }
		@Override public WaveDetails get(String identifier) { return null; }
		@Override public void put(String identifier, WaveDetails details) { throw new UnsupportedOperationException(); }

		@Override
		public void put(String identifier, WaveDetails details, PackedCollection embeddingVector) {
			throw new UnsupportedOperationException();
		}

		@Override public void delete(String identifier) { throw new UnsupportedOperationException(); }
		@Override public List<NeighborResult> searchNeighbors(PackedCollection queryVector, int topK) { return List.of(); }
		@Override public boolean hasEmbedding(String identifier) { return false; }

		@Override
		public void insertEmbedding(String identifier, PackedCollection embeddingVector) {
			throw new UnsupportedOperationException();
		}

		@Override public int indexedEmbeddingCount() { return 0; }
		@Override public void flush() { }
		@Override public void close() { }
	}
}
