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
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Proves that {@link RecordWrites} coordinates every write and removal of one record under that
 * record's lock: listeners hear one record's writes in the order they were made, a removal cannot
 * land between an update's read and write, and an analysis that began before a removal does not
 * recreate the record while one that began after it does. It also proves that removal tombstones
 * are retired once no older analysis is outstanding and that a merged store snapshot is released.
 *
 * <p>Every interleaving is forced: a writer parks inside the lock on a latch, and the test waits
 * until the competing thread is {@link Thread.State#BLOCKED blocked} on that lock before releasing
 * it. Nothing depends on timing.</p>
 */
public class RecordWritesTest extends TestSuiteBase {
	/** The record identifier used throughout. */
	private static final String ID = "record";

	/** The simulated store. */
	private final Map<String, WaveDetails> records = new ConcurrentHashMap<>();

	/** The coordinator under test. */
	private final RecordWrites writes = new RecordWrites();

	/** A release for a stored record that is shared rather than a snapshot. */
	private static final Consumer<WaveDetails> NO_RELEASE = details -> { };

	/**
	 * A second write to a record waits for the first one's listeners, so listeners hear the two
	 * writes in the order they were made even when the first listener is slow.
	 *
	 * @throws Exception if a thread fails
	 */
	@Test(timeout = 60000)
	public void listenersHearOneRecordsWritesInOrder() throws Exception {
		records.put(ID, new WaveDetails(ID));

		CountDownLatch firstHeard = new CountDownLatch(1);
		CountDownLatch releaseFirst = new CountDownLatch(1);
		List<Double> heard = Collections.synchronizedList(new ArrayList<>());

		writes.addListener(details -> {
			heard.add(details.getRank());
			if (details.getRank() == 1.0) {
				firstHeard.countDown();
				await(releaseFirst);
			}
		});

		Thread first = start(() -> rank(1.0));
		Assert.assertTrue(firstHeard.await(30, TimeUnit.SECONDS));

		Thread second = start(() -> rank(2.0));
		awaitBlocked(second);
		releaseFirst.countDown();

		first.join();
		second.join();
		Assert.assertEquals(List.of(1.0, 2.0), heard);
	}

	/**
	 * A removal made while an update holds the record waits for that update, so the update cannot
	 * write the record back after it was deleted.
	 *
	 * @throws Exception if a thread fails
	 */
	@Test(timeout = 60000)
	public void removalWaitsForAnUpdateInProgress() throws Exception {
		records.put(ID, new WaveDetails(ID));

		CountDownLatch read = new CountDownLatch(1);
		CountDownLatch releaseUpdate = new CountDownLatch(1);

		Thread update = start(() -> writes.update(ID, records::get, details -> {
			read.countDown();
			await(releaseUpdate);
			details.setRank(3.0);
			return true;
		}, this::put));
		Assert.assertTrue(read.await(30, TimeUnit.SECONDS));

		Thread removal = start(() -> writes.remove(ID, records::remove));
		awaitBlocked(removal);
		releaseUpdate.countDown();

		update.join();
		removal.join();
		Assert.assertNull("the update recreated the removed record", records.get(ID));
	}

	/**
	 * An analysis that read the record before it was removed writes nothing, and one that began
	 * after the removal writes its record normally.
	 */
	@Test(timeout = 60000)
	public void analysisBegunBeforeARemovalDoesNotRecreateTheRecord() {
		records.put(ID, new WaveDetails(ID));
		List<WaveDetails> heard = Collections.synchronizedList(new ArrayList<>());
		writes.addListener(heard::add);

		long stale = writes.begin();
		WaveDetails analysed = new WaveDetails(ID);
		writes.remove(ID, records::remove);

		Assert.assertFalse(writes.writeAnalysed(analysed, stale, records::get, NO_RELEASE, this::put));
		Assert.assertNull("the analysis recreated the removed record", records.get(ID));
		Assert.assertTrue("a dropped write was reported", heard.isEmpty());

		long fresh = writes.begin();
		WaveDetails added = new WaveDetails(ID);
		Assert.assertTrue(writes.writeAnalysed(added, fresh, records::get, NO_RELEASE, this::put));
		Assert.assertSame("a record added after the removal was not written", added, records.get(ID));
		Assert.assertEquals(List.of(added), heard);
	}

	/**
	 * An analysis that takes its ticket while a removal's delete is still running (so it may have
	 * read the record before it went) is dropped too: the tombstone is taken after the delete.
	 */
	@Test(timeout = 60000)
	public void analysisBegunDuringADeleteDoesNotRecreateTheRecord() {
		records.put(ID, new WaveDetails(ID));
		long[] during = new long[1];

		writes.remove(ID, id -> {
			during[0] = writes.begin();
			records.remove(id);
		});

		Assert.assertFalse("an analysis begun during the delete recreated the record",
				writes.writeAnalysed(new WaveDetails(ID), during[0], records::get, NO_RELEASE, this::put));
		Assert.assertNull(records.get(ID));
		writes.end(during[0]);
	}

	/**
	 * A removal withdrawn under the record's lock ({@link RecordWrites#removeIf} whose delete returns
	 * {@code false}) leaves no tombstone, so an analysis that began before it still writes the record,
	 * while an accepted one leaves a tombstone that drops that analysis's write.
	 */
	@Test(timeout = 60000)
	public void aWithdrawnRemovalLeavesNoTombstone() {
		records.put(ID, new WaveDetails(ID));
		long ticket = writes.begin();

		Assert.assertFalse(writes.removeIf(ID, id -> false));
		Assert.assertEquals("a withdrawn removal left a tombstone", 0, writes.tombstoneCount());
		Assert.assertTrue("an analysis was dropped by a withdrawn removal",
				writes.writeAnalysed(new WaveDetails(ID), ticket, records::get, NO_RELEASE, this::put));

		Assert.assertTrue(writes.removeIf(ID, id -> records.remove(id) != null));
		Assert.assertEquals(1, writes.tombstoneCount());
		Assert.assertFalse("an accepted removal did not drop the older analysis",
				writes.writeAnalysed(new WaveDetails(ID), ticket, records::get, NO_RELEASE, this::put));
		writes.end(ticket);
		Assert.assertEquals(0, writes.tombstoneCount());
	}

	/**
	 * A removal's tombstone is kept only while an analysis that began before it is outstanding: it
	 * is retired when that analysis ends (even with a newer one still running), and a removal made
	 * while no analysis is outstanding keeps none, so tombstones do not accumulate.
	 */
	@Test(timeout = 60000)
	public void tombstonesAreRetiredOnceNoOlderAnalysisIsOutstanding() {
		records.put(ID, new WaveDetails(ID));
		long older = writes.begin();
		writes.remove(ID, records::remove);
		Assert.assertEquals("the tombstone an outstanding analysis needs was retired", 1, writes.tombstoneCount());

		long newer = writes.begin();
		writes.end(older);
		Assert.assertEquals("a tombstone no outstanding ticket predates was kept", 0, writes.tombstoneCount());
		Assert.assertTrue("a newer analysis was dropped",
				writes.writeAnalysed(new WaveDetails(ID), newer, records::get, NO_RELEASE, this::put));
		writes.end(newer);

		for (int i = 0; i < 100; i++) writes.remove("removed-" + i, records::remove);
		Assert.assertEquals("removals with no analysis outstanding left tombstones", 0, writes.tombstoneCount());
	}

	/**
	 * The stored record an analysis write reads to merge its person-owned fields is released after
	 * the merge, once, while the job's own record (which may be the stored instance) never is.
	 */
	@Test(timeout = 60000)
	public void theStoredSnapshotIsReleasedAfterTheMerge() {
		WaveDetails snapshot = new WaveDetails(ID);
		snapshot.setRank(4.0);
		List<WaveDetails> released = new ArrayList<>();

		WaveDetails analysed = new WaveDetails(ID);
		long ticket = writes.begin();
		Assert.assertTrue(writes.writeAnalysed(analysed, ticket, id -> snapshot, released::add, this::put));
		Assert.assertEquals("the stored fields were not merged", 4.0, analysed.getRank(), 0.0);
		Assert.assertEquals(List.of(snapshot), released);

		released.clear();
		Assert.assertTrue(writes.writeAnalysed(analysed, ticket, id -> analysed, released::add, this::put));
		Assert.assertTrue("the job's own record was released", released.isEmpty());
		writes.end(ticket);
	}

	/**
	 * An update whose change reports nothing changed neither writes nor notifies, and a plain
	 * write notifies.
	 */
	@Test(timeout = 60000)
	public void onlyRealChangesAreWrittenAndEveryWriteIsReported() {
		WaveDetails stored = new WaveDetails(ID);
		records.put(ID, stored);
		List<WaveDetails> heard = Collections.synchronizedList(new ArrayList<>());
		writes.addListener(heard::add);

		Assert.assertNull(writes.update(ID, records::get, details -> false, d -> Assert.fail("written")));
		Assert.assertTrue(heard.isEmpty());

		WaveDetails replacement = new WaveDetails(ID);
		writes.write(replacement, this::put);
		Assert.assertSame(replacement, records.get(ID));
		Assert.assertEquals(List.of(replacement), heard);
	}

	/**
	 * An update hands the record it read to its discard when it does not write it (the change
	 * returned {@code false} or threw), and never when it writes it.
	 */
	@Test(timeout = 60000)
	public void anUnwrittenRecordIsDiscardedOnce() {
		WaveDetails stored = new WaveDetails(ID);
		records.put(ID, stored);
		List<WaveDetails> discarded = new ArrayList<>();

		Assert.assertNull(writes.update(ID, records::get, details -> false, this::put, discarded::add));
		Assert.assertEquals(List.of(stored), discarded);

		discarded.clear();
		try {
			writes.update(ID, records::get, details -> {
				throw new IllegalStateException();
			}, this::put, discarded::add);
			Assert.fail("the change's exception was swallowed");
		} catch (IllegalStateException expected) {
			Assert.assertEquals(List.of(stored), discarded);
		}

		discarded.clear();
		Assert.assertSame(stored, writes.update(ID, records::get, details -> true, this::put, discarded::add));
		Assert.assertTrue("a written record was discarded", discarded.isEmpty());
	}

	/**
	 * A listener that writes the same record while hearing a write (on the notifying thread, so the
	 * record's reentrant lock lets it in) does not make a later listener hear the newer write first:
	 * the nested write is reported once every listener has heard the write that prompted it.
	 */
	@Test(timeout = 60000)
	public void listenerWriteIsReportedAfterTheWriteItHeard() {
		records.put(ID, new WaveDetails(ID));

		List<String> heard = new ArrayList<>();
		writes.addListener(details -> {
			if (ID.equals(details.getIdentifier()) && details.getRank() == 1.0) {
				rankCopy(ID, 2.0);
				heard.add("first listener done");
			}
		});
		writes.addListener(details -> heard.add(details.getIdentifier() + "=" + details.getRank()));

		rankCopy(ID, 1.0);

		Assert.assertEquals(List.of("first listener done", ID + "=1.0", ID + "=2.0"), heard);
		Assert.assertEquals(2.0, records.get(ID).getRank(), 0.0);
	}

	/**
	 * A listener may not write or remove a record guarded by another lock than the one it is hearing
	 * under: holding one record's lock while taking another's would let two threads, each hearing one
	 * record and writing the other, deadlock. Every kind of write is refused before it changes anything,
	 * an analysed record refused this way is abandoned, and the listener's other work and the other
	 * listeners go on.
	 */
	@Test(timeout = 60000)
	public void listenerWriteUnderAnotherLockIsRefused() {
		records.put(ID, new WaveDetails(ID));
		String other = otherStripeIdentifier();
		records.put(other, new WaveDetails(other));

		List<String> heard = new ArrayList<>();
		List<WaveDetails> abandoned = new ArrayList<>();
		writes.addListener(details -> {
			if (!ID.equals(details.getIdentifier())) return;

			WaveDetails analysed = new WaveDetails(other);
			analysed.setRank(5.0);
			long ticket = writes.begin();
			List<Runnable> attempts = List.of(
					() -> rankCopy(other, 3.0),
					() -> writes.write(analysed, this::put),
					() -> writes.writeAnalysed(analysed, ticket, records::get, NO_RELEASE, this::put, abandoned::add),
					() -> writes.remove(other, records::remove));
			for (Runnable attempt : attempts) {
				try {
					attempt.run();
					heard.add("written");
				} catch (IllegalStateException e) {
					heard.add("refused");
				}
			}

			writes.end(ticket);
		});
		writes.addListener(details -> heard.add(details.getIdentifier() + "=" + details.getRank()));

		rankCopy(ID, 1.0);

		Assert.assertEquals(List.of("refused", "refused", "refused", "refused", ID + "=1.0"), heard);
		Assert.assertEquals(List.of(other), abandoned.stream().map(WaveDetails::getIdentifier).toList());
		Assert.assertNotNull("a refused removal removed the record", records.get(other));
		Assert.assertNull("a refused write changed the record", records.get(other).getRank());
		Assert.assertEquals(1.0, records.get(ID).getRank(), 0.0);

		rankCopy(other, 4.0);
		Assert.assertEquals("a write outside any listener is not refused", 4.0, records.get(other).getRank(), 0.0);
	}

	/**
	 * Returns an identifier whose record is guarded by a different lock stripe than {@link #ID}'s.
	 *
	 * @return the identifier
	 */
	private static String otherStripeIdentifier() {
		for (int i = 0; ; i++) {
			String candidate = "other-" + i;
			if (Math.floorMod(candidate.hashCode(), RecordWrites.STRIPES)
					!= Math.floorMod(ID.hashCode(), RecordWrites.STRIPES)) return candidate;
		}
	}

	/**
	 * Sets a record's rank through an update that reads a fresh copy of the stored record, so each
	 * write hands listeners its own instance and a later write cannot change what an earlier one reported.
	 *
	 * @param identifier the record's identifier
	 * @param rank       the rank
	 */
	private void rankCopy(String identifier, double rank) {
		writes.update(identifier, id -> {
			WaveDetails copy = new WaveDetails(id);
			copy.setRank(records.get(id).getRank());
			return copy;
		}, details -> {
			details.setRank(rank);
			return true;
		}, this::put);
	}

	/** Sets the record's rank through an update. */
	private void rank(double rank) {
		writes.update(ID, records::get, details -> {
			details.setRank(rank);
			return true;
		}, this::put);
	}

	/** Writes a record to the simulated store. */
	private void put(WaveDetails details) {
		records.put(details.getIdentifier(), details);
	}

	/**
	 * Starts a thread running the given action.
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
	 * Waits until the thread is blocked entering a monitor: here, the record's lock.
	 *
	 * @param thread the thread
	 */
	private static void awaitBlocked(Thread thread) {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
		while (thread.getState() != Thread.State.BLOCKED) {
			Assert.assertTrue("the thread never blocked on the record lock", System.nanoTime() < deadline);
			Assert.assertTrue("the thread finished without waiting for the lock", thread.isAlive());
			Thread.onSpinWait();
		}
	}

	/**
	 * Waits on a latch the test releases.
	 *
	 * @param latch the latch
	 */
	private static void await(CountDownLatch latch) {
		try {
			Assert.assertTrue(latch.await(30, TimeUnit.SECONDS));
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new AssertionError(e);
		}
	}
}
