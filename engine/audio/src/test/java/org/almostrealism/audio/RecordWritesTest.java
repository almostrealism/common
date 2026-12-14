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

/**
 * Proves that {@link RecordWrites} coordinates every write and removal of one record under that
 * record's lock: listeners hear one record's writes in the order they were made, a removal cannot
 * land between an update's read and write, and an analysis that began before a removal does not
 * recreate the record while one that began after it does.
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

		Assert.assertFalse(writes.writeAnalysed(analysed, stale, records::get, this::put));
		Assert.assertNull("the analysis recreated the removed record", records.get(ID));
		Assert.assertTrue("a dropped write was reported", heard.isEmpty());

		long fresh = writes.begin();
		WaveDetails added = new WaveDetails(ID);
		Assert.assertTrue(writes.writeAnalysed(added, fresh, records::get, this::put));
		Assert.assertSame("a record added after the removal was not written", added, records.get(ID));
		Assert.assertEquals(List.of(added), heard);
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
