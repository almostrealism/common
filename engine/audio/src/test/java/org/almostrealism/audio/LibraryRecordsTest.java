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

import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.data.WaveDetailsFactory;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Tests {@link LibraryRecords} directly, for an in-memory library: that every write, removal and
 * publication keeps the completeness and persistence indexes in step with the records stored.
 */
public class LibraryRecordsTest extends TestSuiteBase {
	/** The sample rate of the records and the factory. */
	private static final int SAMPLE_RATE = 44100;

	/** The completeness index the records under test keep in step. */
	private final CompleteIdentifierSet complete = new CompleteIdentifierSet();

	/** Every identifier the records under test reported as newly flagged persistent. */
	private final List<String> marked = new ArrayList<>();

	/** The in-memory records under test. */
	private final LibraryRecords records = new LibraryRecords(null, 16, complete,
			new WaveDetailsFactory(SAMPLE_RATE), marked::add);

	/**
	 * Creates a record that is complete for a factory with no feature provider.
	 *
	 * @param id the record identifier
	 * @return the record
	 */
	private static WaveDetails completeRecord(String id) {
		WaveDetails d = new WaveDetails(id, SAMPLE_RATE);
		d.setFrameCount(SAMPLE_RATE);
		d.setFreqData(new PackedCollection(1));
		d.setFeatureData(new PackedCollection(2));
		return d;
	}

	/** An included record is resolvable and indexed as complete and, when flagged, persistent. */
	@Test(timeout = 30000)
	public void includeIndexesCompletenessAndPersistence() {
		WaveDetails kept = completeRecord("kept");
		kept.setPersistent(true);
		records.include(kept);
		records.include(new WaveDetails("partial", SAMPLE_RATE));

		Assert.assertSame(kept, records.resolve("kept"));
		Assert.assertNotNull(records.resolve("partial"));
		Assert.assertEquals(Set.of("kept"), Set.copyOf(complete));
		Assert.assertEquals(Set.of("kept"), records.persistentIdentifiers());
		Assert.assertNull(records.resolve("absent"));
	}

	/** A write that clears a record's persistence flag removes it from the persistence index. */
	@Test(timeout = 30000)
	public void writeKeepsPersistenceIndexInStep() {
		WaveDetails d = completeRecord("a");
		d.setPersistent(true);
		records.include(d);
		Assert.assertTrue(records.persistentIdentifiers().contains("a"));

		WaveDetails written = records.updateIf("a", current -> {
			current.setPersistent(false);
			return true;
		});
		Assert.assertNotNull(written);
		Assert.assertFalse(records.persistentIdentifiers().contains("a"));
		Assert.assertNull(records.updateIf("a", current -> false));
		Assert.assertNull(records.updateIf("absent", current -> true));
	}

	/** Removal drops the record and every index entry for it. */
	@Test(timeout = 30000)
	public void removeClearsRecordAndIndexes() {
		WaveDetails d = completeRecord("a");
		d.setPersistent(true);
		records.include(d);

		records.remove("a");
		Assert.assertNull(records.resolve("a"));
		Assert.assertFalse(complete.contains("a"));
		Assert.assertFalse(records.persistentIdentifiers().contains("a"));
	}

	/** Only complete records that are not persistent, active or preserved are removed. */
	@Test(timeout = 30000)
	public void removeUnreferencedKeepsPersistentActiveAndPreserved() {
		WaveDetails persistent = completeRecord("persistent");
		persistent.setPersistent(true);
		records.include(persistent);
		records.include(completeRecord("active"));
		records.include(completeRecord("preserved"));
		records.include(completeRecord("orphan"));

		records.removeUnreferenced(Set.of("active"), "preserved"::equals);

		Assert.assertEquals(Set.of("persistent", "active", "preserved"), Set.copyOf(complete));
		Assert.assertNull(records.resolve("orphan"));
		Assert.assertNotNull(records.resolve("persistent"));
	}

	/** Without a preserve predicate, every unreferenced non-persistent record is removed. */
	@Test(timeout = 30000)
	public void removeUnreferencedWithoutPreserve() {
		records.include(completeRecord("a"));
		records.include(completeRecord("b"));

		records.removeUnreferenced(Set.of(), null);
		Assert.assertTrue(complete.isEmpty());
	}

	/** Asking for a persistent record flags the stored record under its lock and reports it once. */
	@Test(timeout = 30000)
	public void readPublishedMarksPersistence() {
		records.include(completeRecord("a"));

		WaveDetails read = records.readPublished("a", true);
		Assert.assertNotNull(read);
		Assert.assertTrue(read.isPersistent());
		Assert.assertTrue(records.persistentIdentifiers().contains("a"));
		Assert.assertEquals(List.of("a"), marked);

		Assert.assertNotNull(records.readPublished("a", true));
		Assert.assertEquals(List.of("a"), marked);
	}

	/** A non-persistent read leaves the record unflagged, and a missing record reads as null. */
	@Test(timeout = 30000)
	public void readPublishedWithoutPersistence() {
		records.include(completeRecord("a"));

		WaveDetails read = records.readPublished("a", false);
		Assert.assertNotNull(read);
		Assert.assertFalse(read.isPersistent());
		Assert.assertTrue(marked.isEmpty());
		Assert.assertNull(records.readPublished("absent", true));
		Assert.assertFalse(records.publish("absent", true));
	}

	/** Publishing a stored record reports it found and indexes it as complete. */
	@Test(timeout = 30000)
	public void publishIndexesStoredRecord() {
		records.include(completeRecord("a"));
		complete.remove("a");

		Assert.assertTrue(records.publish("a", false));
		Assert.assertTrue(complete.contains("a"));
		Assert.assertTrue(marked.isEmpty());
	}

	/** A migrated record of an in-memory library is included in the cache and indexed. */
	@Test(timeout = 30000)
	public void migrateIncludesInMemory() {
		WaveDetails d = completeRecord("migrated");
		records.migrate(d);

		Assert.assertSame(d, records.resolve("migrated"));
		Assert.assertTrue(complete.contains("migrated"));
	}

	/** A record missing from the cache is restored through the details loader. */
	@Test(timeout = 30000)
	public void resolveFallsBackToLoader() {
		records.setDetailsLoader(id -> "loaded".equals(id) ? completeRecord(id) : null);

		WaveDetails loaded = records.resolve("loaded");
		Assert.assertNotNull(loaded);
		Assert.assertEquals("loaded", loaded.getIdentifier());
		Assert.assertNull(records.resolve("absent"));

		records.setDetailsLoader(null);
		Assert.assertNull(records.resolve("other"));
	}

	/** Record listeners are told about writes until removed. */
	@Test(timeout = 30000)
	public void listenersSeeWritesUntilRemoved() {
		List<String> seen = new ArrayList<>();
		Consumer<WaveDetails> listener = d -> seen.add(d.getIdentifier());
		records.addListener(listener);

		records.write(completeRecord("a"));
		Assert.assertEquals(List.of("a"), seen);

		records.removeListener(listener);
		records.write(completeRecord("b"));
		Assert.assertEquals(List.of("a"), seen);
	}

	/** Every cached record is visited by {@link LibraryRecords#forEachCached}. */
	@Test(timeout = 30000)
	public void forEachCachedVisitsCachedRecords() {
		records.include(completeRecord("a"));
		records.include(completeRecord("b"));

		List<String> visited = new ArrayList<>();
		records.forEachCached(d -> visited.add(d.getIdentifier()));
		Assert.assertEquals(Set.of("a", "b"), Set.copyOf(visited));
	}
}
