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

package org.almostrealism.io.test;

import org.almostrealism.io.DistributionMetric;
import org.almostrealism.io.MetricBase;
import org.almostrealism.io.TimingMetric;
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

/**
 * Tests for {@link org.almostrealism.io.MetricBase} thread safety, verifying
 * that concurrent {@link DistributionMetric#addEntry} calls do not lose data.
 */
public class MetricBaseConcurrencyTest extends TestSuiteBase {

	/**
	 * Verifies that concurrent addEntry calls from multiple threads using
	 * separate keys produce the correct per-key counts without throwing
	 * exceptions.
	 */
	@Test(timeout = 30000) @TestDepth(2)
	public void concurrentAddEntry() throws Exception {
		int threadCount = 8;
		int entriesPerThread = 1000;
		DistributionMetric metric = new DistributionMetric("concurrent-test", 1.0);

		ExecutorService executor = Executors.newFixedThreadPool(threadCount);
		CyclicBarrier barrier = new CyclicBarrier(threadCount);

		List<Future<?>> futures = new ArrayList<>();
		for (int t = 0; t < threadCount; t++) {
			int threadId = t;
			futures.add(executor.submit(() -> {
				try {
					barrier.await();
				} catch (Exception e) {
					throw new RuntimeException(e);
				}
				for (int i = 0; i < entriesPerThread; i++) {
					metric.addEntry("key-" + threadId, (long) 1);
				}
			}));
		}

		for (Future<?> f : futures) {
			f.get(20, TimeUnit.SECONDS);
		}
		executor.shutdown();

		Map<String, Integer> counts = metric.getCounts();
		for (int t = 0; t < threadCount; t++) {
			Assert.assertEquals("Count for key-" + t,
					Integer.valueOf(entriesPerThread), counts.get("key-" + t));
		}
		Assert.assertEquals(threadCount, counts.size());
	}

	/**
	 * Verifies that concurrent addEntry calls to the same key
	 * produce the correct per-key count.
	 */
	@Test(timeout = 30000) @TestDepth(2)
	public void concurrentAddEntrySharedKey() throws Exception {
		int threadCount = 8;
		int entriesPerThread = 500;
		DistributionMetric metric = new DistributionMetric("shared-key-test", 1.0);

		ExecutorService executor = Executors.newFixedThreadPool(threadCount);
		CyclicBarrier barrier = new CyclicBarrier(threadCount);

		List<Future<?>> futures = new ArrayList<>();
		for (int t = 0; t < threadCount; t++) {
			futures.add(executor.submit(() -> {
				try {
					barrier.await();
				} catch (Exception e) {
					throw new RuntimeException(e);
				}
				for (int i = 0; i < entriesPerThread; i++) {
					metric.addEntry("shared", (long) 1);
				}
			}));
		}

		for (Future<?> f : futures) {
			f.get(20, TimeUnit.SECONDS);
		}
		executor.shutdown();

		Map<String, Integer> counts = metric.getCounts();
		int expectedPerKey = threadCount * entriesPerThread;
		Assert.assertEquals(Integer.valueOf(expectedPerKey), counts.get("shared"));
	}

	/**
	 * Verifies that concurrent addEntry and clear do not throw
	 * {@link java.util.ConcurrentModificationException}.
	 */
	@Test(timeout = 30000) @TestDepth(2)
	public void concurrentAddAndClear() throws Exception {
		int threadCount = 4;
		int iterations = 500;
		DistributionMetric metric = new DistributionMetric("add-clear-test", 1.0);

		ExecutorService executor = Executors.newFixedThreadPool(threadCount + 1);
		CyclicBarrier barrier = new CyclicBarrier(threadCount + 1);

		List<Future<?>> futures = new ArrayList<>();

		// Writer threads
		for (int t = 0; t < threadCount; t++) {
			int threadId = t;
			futures.add(executor.submit(() -> {
				try {
					barrier.await();
				} catch (Exception e) {
					throw new RuntimeException(e);
				}
				for (int i = 0; i < iterations; i++) {
					metric.addEntry("key-" + threadId, (long) 1);
				}
			}));
		}

		// Clear thread
		futures.add(executor.submit(() -> {
			try {
				barrier.await();
			} catch (Exception e) {
				throw new RuntimeException(e);
			}
			for (int i = 0; i < iterations / 10; i++) {
				metric.clear();
			}
		}));

		for (Future<?> f : futures) {
			f.get(20, TimeUnit.SECONDS);
		}
		executor.shutdown();

		// No assertion on count since clear resets it;
		// the test passes if no ConcurrentModificationException was thrown
	}

	/**
	 * Verifies that the scalar aggregates {@link org.almostrealism.io.MetricBase#getCount()}
	 * and {@link org.almostrealism.io.MetricBase#getTotal()} are consistent after concurrent
	 * {@code addEntry} calls. Unlike the per-key counts (which live in synchronized maps whose
	 * {@code merge} is atomic), {@code count} and {@code total} are plain scalar fields updated
	 * with non-atomic read-modify-write. Without synchronization, concurrent increments lose
	 * updates and the final values fall below the expected totals by a run-dependent amount —
	 * a nondeterministic outcome the class's own thread-safety contract promises against.
	 */
	@Test(timeout = 30000) @TestDepth(2)
	public void concurrentScalarCountAndTotal() throws Exception {
		int threadCount = 8;
		int entriesPerThread = 2000;
		DistributionMetric metric = new DistributionMetric("scalar-test", 1.0);

		ExecutorService executor = Executors.newFixedThreadPool(threadCount);
		CyclicBarrier barrier = new CyclicBarrier(threadCount);

		List<Future<?>> futures = new ArrayList<>();
		for (int t = 0; t < threadCount; t++) {
			int threadId = t;
			futures.add(executor.submit(() -> {
				try {
					barrier.await();
				} catch (Exception e) {
					throw new RuntimeException(e);
				}
				for (int i = 0; i < entriesPerThread; i++) {
					metric.addEntry("key-" + threadId, (long) 1);
				}
			}));
		}

		for (Future<?> f : futures) {
			f.get(20, TimeUnit.SECONDS);
		}
		executor.shutdown();

		long expected = (long) threadCount * entriesPerThread;
		Assert.assertEquals("getCount lost updates under concurrency",
				expected, metric.getCount());
		Assert.assertEquals("getTotal lost updates under concurrency",
				(double) expected, metric.getTotal(), 0.0);
	}

	/**
	 * Verifies basic single-threaded MetricBase operations: addEntry,
	 * getCount, getTotal, and clear.
	 */
	@Test(timeout = 10000)
	public void singleThreadOperations() {
		DistributionMetric metric = new DistributionMetric("basic-test", 1.0);

		metric.addEntry("a", 10.0);
		metric.addEntry("a", 20.0);
		metric.addEntry("b", 5.0);

		Assert.assertEquals(3, metric.getCount());
		Assert.assertEquals(35.0, metric.getTotal(), 0.001);

		Map<String, Double> entries = metric.getEntries();
		Assert.assertEquals(30.0, entries.get("a"), 0.001);
		Assert.assertEquals(5.0, entries.get("b"), 0.001);

		Map<String, Integer> counts = metric.getCounts();
		Assert.assertEquals(Integer.valueOf(2), counts.get("a"));
		Assert.assertEquals(Integer.valueOf(1), counts.get("b"));

		metric.clear();
		Assert.assertEquals(0, metric.getCount());
		Assert.assertEquals(0.0, metric.getTotal(), 0.001);
		Assert.assertTrue(metric.getEntries().isEmpty());
	}

	/**
	 * Verifies that concurrent reads (getCount, getTotal) while entries
	 * are being added do not throw exceptions.
	 */
	@Test(timeout = 30000) @TestDepth(2)
	public void concurrentReadAndAdd() throws Exception {
		int threadCount = 4;
		int iterations = 500;
		DistributionMetric metric = new DistributionMetric("read-test", 1.0);

		ExecutorService executor = Executors.newFixedThreadPool(threadCount + 1);
		CyclicBarrier barrier = new CyclicBarrier(threadCount + 1);

		List<Future<?>> futures = new ArrayList<>();

		// Writer threads
		for (int t = 0; t < threadCount; t++) {
			int threadId = t;
			futures.add(executor.submit(() -> {
				try {
					barrier.await();
				} catch (Exception e) {
					throw new RuntimeException(e);
				}
				for (int i = 0; i < iterations; i++) {
					metric.addEntry("key-" + threadId, (long) 1);
				}
			}));
		}

		// Reader thread calling getCount and getTotal
		futures.add(executor.submit(() -> {
			try {
				barrier.await();
			} catch (Exception e) {
				throw new RuntimeException(e);
			}
			for (int i = 0; i < iterations; i++) {
				metric.getCount();
				metric.getTotal();
			}
		}));

		for (Future<?> f : futures) {
			f.get(20, TimeUnit.SECONDS);
		}
		executor.shutdown();
	}

	/**
	 * Verifies that {@link TimingMetric#summary()} can be produced while other threads record
	 * entries under new keys. The summary walks every entry and divides each by its count, so it
	 * must read a consistent copy of the entries and counts: iterating the live maps while a
	 * writer inserts a key throws {@link java.util.ConcurrentModificationException}, and an entry
	 * whose count has not been merged yet has no count to divide by.
	 */
	@Test(timeout = 30000)
	public void concurrentSummaryAndAdd() throws Exception {
		int threadCount = 4;
		int entriesPerThread = 20000;
		TimingMetric metric = new TimingMetric("summary-test");

		ExecutorService executor = Executors.newFixedThreadPool(threadCount + 1);
		CyclicBarrier barrier = new CyclicBarrier(threadCount + 1);
		AtomicBoolean writing = new AtomicBoolean(true);

		List<Future<?>> writers = new ArrayList<>();
		for (int t = 0; t < threadCount; t++) {
			int threadId = t;
			writers.add(executor.submit(() -> {
				awaitQuietly(barrier);
				for (int i = 0; i < entriesPerThread; i++) {
					metric.addEntry("key-" + threadId + "-" + i, 1000L);
				}
			}));
		}

		Future<Integer> reader = executor.submit(() -> {
			awaitQuietly(barrier);
			int summaries = 0;
			do {
				Assert.assertNotNull(metric.summary());
				summaries++;
			} while (writing.get());
			return summaries;
		});

		try {
			for (Future<?> f : writers) {
				f.get(20, TimeUnit.SECONDS);
			}
		} finally {
			writing.set(false);
		}

		Assert.assertTrue(reader.get(20, TimeUnit.SECONDS) > 0);
		executor.shutdown();

		Assert.assertEquals((long) threadCount * entriesPerThread, metric.getCount());
		Assert.assertEquals(threadCount * entriesPerThread, metric.getEntries().size());
	}

	/**
	 * Verifies that {@link MetricBase#snapshot()} returns a consistent copy while other threads
	 * record entries: every key in the copied entries has a count in the copied counts, and the
	 * copied counts sum to the copied total count.
	 */
	@Test(timeout = 30000)
	public void concurrentSnapshotAndAdd() throws Exception {
		int threadCount = 4;
		int entriesPerThread = 20000;
		DistributionMetric metric = new DistributionMetric("snapshot-test", 1.0);

		ExecutorService executor = Executors.newFixedThreadPool(threadCount + 1);
		CyclicBarrier barrier = new CyclicBarrier(threadCount + 1);
		AtomicBoolean writing = new AtomicBoolean(true);

		List<Future<?>> writers = new ArrayList<>();
		for (int t = 0; t < threadCount; t++) {
			int threadId = t;
			writers.add(executor.submit(() -> {
				awaitQuietly(barrier);
				for (int i = 0; i < entriesPerThread; i++) {
					metric.addEntry("key-" + threadId + "-" + (i % 500), 1L);
				}
			}));
		}

		Future<Integer> reader = executor.submit(() -> {
			awaitQuietly(barrier);
			int snapshots = 0;
			do {
				MetricBase.Snapshot snapshot = metric.snapshot();
				Assert.assertEquals(snapshot.getEntries().keySet(), snapshot.getCounts().keySet());
				long countSum = snapshot.getCounts().values().stream().mapToLong(Integer::longValue).sum();
				Assert.assertEquals(snapshot.getCount(), countSum);
				Assert.assertEquals((double) snapshot.getCount(), snapshot.getTotal(), 0.0);
				snapshots++;
			} while (writing.get());
			return snapshots;
		});

		try {
			for (Future<?> f : writers) {
				f.get(20, TimeUnit.SECONDS);
			}
		} finally {
			writing.set(false);
		}

		Assert.assertTrue(reader.get(20, TimeUnit.SECONDS) > 0);
		executor.shutdown();
	}

	/**
	 * Verifies that {@link MetricBase#setEntries} and {@link MetricBase#setCounts} can restore a
	 * metric from its own live views while other threads record new keys. Restoring a metric from
	 * its own current state leaves it unchanged, so no restore walks the live view while a writer
	 * changes it, none loses an entry, and none holds the lock long enough to stall the writers.
	 */
	@Test(timeout = 30000)
	public void restoreFromOwnViewsDuringAdd() throws Exception {
		int threadCount = 4;
		int entriesPerThread = 2000;
		DistributionMetric metric = new DistributionMetric("restore-test", 1.0);

		ExecutorService executor = Executors.newFixedThreadPool(threadCount + 1);
		CyclicBarrier barrier = new CyclicBarrier(threadCount + 1);
		AtomicBoolean writing = new AtomicBoolean(true);

		List<Future<?>> writers = new ArrayList<>();
		for (int t = 0; t < threadCount; t++) {
			int threadId = t;
			writers.add(executor.submit(() -> {
				awaitQuietly(barrier);
				for (int i = 0; i < entriesPerThread; i++) {
					metric.addEntry("key-" + threadId + "-" + i, 2.0);
				}
			}));
		}

		Future<Integer> restorer = executor.submit(() -> {
			awaitQuietly(barrier);
			int restores = 0;
			do {
				metric.setEntries(metric.getEntries());
				metric.setCounts(metric.getCounts());
				restores++;
			} while (writing.get());
			return restores;
		});

		try {
			for (Future<?> f : writers) {
				f.get(20, TimeUnit.SECONDS);
			}
		} finally {
			writing.set(false);
		}

		Assert.assertTrue(restorer.get(20, TimeUnit.SECONDS) > 0);
		executor.shutdown();

		int expected = threadCount * entriesPerThread;
		Assert.assertEquals(expected, metric.getEntries().size());
		Assert.assertEquals(expected, metric.getCounts().size());
		Assert.assertEquals(expected, metric.getCount());
		Assert.assertEquals(2.0 * expected, metric.getTotal(), 1e-6);
	}

	/**
	 * Verifies that {@link MetricBase#setEntries} and {@link MetricBase#setCounts} can restore a
	 * metric from a wrapper around its own live views while other threads record new keys. The
	 * wrapper is a synchronized map, because {@link Collections#unmodifiableMap} returns a map that
	 * is already unmodifiable as it is. A wrapper is not the identical view, so each setter copies
	 * it: the copy must neither throw
	 * {@link java.util.ConcurrentModificationException} nor drop an entry recorded between the copy
	 * and its installation. The restorer pauses briefly between restores because each one, like a
	 * snapshot, holds the metric's lock for a copy of the whole map, and an unpaused loop would
	 * starve the writers of that lock.
	 */
	@Test(timeout = 30000)
	public void restoreFromWrappedOwnViewsDuringAdd() throws Exception {
		int threadCount = 4;
		int entriesPerThread = 5000;
		DistributionMetric metric = new DistributionMetric("wrapped-restore-test", 1.0);

		ExecutorService executor = Executors.newFixedThreadPool(threadCount + 1);
		CyclicBarrier barrier = new CyclicBarrier(threadCount + 1);
		AtomicBoolean writing = new AtomicBoolean(true);

		List<Future<?>> writers = new ArrayList<>();
		for (int t = 0; t < threadCount; t++) {
			int threadId = t;
			writers.add(executor.submit(() -> {
				awaitQuietly(barrier);
				for (int i = 0; i < entriesPerThread; i++) {
					metric.addEntry("key-" + threadId + "-" + i, 2.0);
				}
			}));
		}

		Future<Integer> restorer = executor.submit(() -> {
			awaitQuietly(barrier);
			int restores = 0;
			do {
				metric.setEntries(Collections.synchronizedMap(metric.getEntries()));
				metric.setCounts(Collections.synchronizedMap(metric.getCounts()));
				restores++;
				LockSupport.parkNanos(50_000);
			} while (writing.get());
			return restores;
		});

		try {
			for (Future<?> f : writers) {
				f.get(20, TimeUnit.SECONDS);
			}
		} finally {
			writing.set(false);
		}

		Assert.assertTrue(restorer.get(20, TimeUnit.SECONDS) > 0);
		executor.shutdown();

		int expected = threadCount * entriesPerThread;
		Assert.assertEquals(expected, metric.getEntries().size());
		Assert.assertEquals(expected, metric.getCounts().size());
		Assert.assertEquals(expected, metric.getCount());
		Assert.assertEquals(2.0 * expected, metric.getTotal(), 1e-6);
		metric.snapshot().getCounts().values().forEach(c -> Assert.assertEquals(1, c.intValue()));
	}

	/**
	 * Verifies that summaries tolerate restored state in which an entry has no count, as happens
	 * when {@link MetricBase#setEntries} and {@link MetricBase#setCounts} restore maps whose keys
	 * differ or a snapshot is taken between the two calls. The entry is listed with a zero count
	 * and average instead of failing on a missing count.
	 */
	@Test(timeout = 30000)
	public void summaryWithEntryMissingCount() {
		Map<String, Double> entries = new HashMap<>();
		entries.put("counted", 2.0);
		entries.put("uncounted", 1.0);
		Map<String, Integer> counts = new HashMap<>();
		counts.put("counted", 4);

		TimingMetric timing = new TimingMetric("restored-timing");
		timing.setEntries(entries);
		timing.setCounts(counts);

		String timingSummary = timing.summary();
		Assert.assertTrue(timingSummary, timingSummary.contains("counted: 4 [2.00s tot | 500.00ms avg] 66%"));
		Assert.assertTrue(timingSummary, timingSummary.contains("uncounted: 0 [1.00s tot | 0.00ms avg] 33%"));

		DistributionMetric distribution = new DistributionMetric("restored-distribution", 1.0);
		distribution.setEntries(new HashMap<>(entries));
		distribution.setCounts(new HashMap<>(counts));

		String distributionSummary = distribution.summary();
		Assert.assertTrue(distributionSummary, distributionSummary.contains("counted: 4 | 66%"));
		Assert.assertTrue(distributionSummary, distributionSummary.contains("uncounted: 0 | 33%"));
	}

	/**
	 * Verifies that {@link MetricBase#setEntries} and {@link MetricBase#setCounts} copy the
	 * supplied maps: changing a supplied map afterwards changes neither the metric nor its
	 * snapshots, and the metric keeps recording new entries into its own synchronized copy.
	 */
	@Test(timeout = 30000)
	public void settersCopySuppliedMaps() {
		Map<String, Double> entries = new HashMap<>();
		entries.put("a", 3.0);
		Map<String, Integer> counts = new HashMap<>();
		counts.put("a", 2);

		DistributionMetric metric = new DistributionMetric("copied", 1.0);
		metric.setEntries(entries);
		metric.setCounts(counts);

		entries.put("b", 5.0);
		entries.put("a", 100.0);
		counts.put("b", 7);

		Assert.assertNotSame(entries, metric.getEntries());
		Assert.assertNotSame(counts, metric.getCounts());
		Assert.assertEquals(1, metric.getEntries().size());
		Assert.assertEquals(3.0, metric.getEntries().get("a"), 0.0);
		Assert.assertNull(metric.getCounts().get("b"));

		metric.addEntry("c", 4.0);
		MetricBase.Snapshot snapshot = metric.snapshot();
		Assert.assertEquals(2, snapshot.getEntries().size());
		Assert.assertEquals(4.0, snapshot.getEntries().get("c"), 0.0);
		Assert.assertEquals(1, snapshot.getCounts().get("c").intValue());
		Assert.assertEquals(3, snapshot.getCount());
		Assert.assertEquals(7.0, snapshot.getTotal(), 0.0);
		Assert.assertFalse(entries.containsKey("c"));
	}

	/**
	 * Verifies that the maps returned by {@link MetricBase#getEntries()} and
	 * {@link MetricBase#getCounts()} are read-only views of the live state: they reflect later
	 * entries, but a caller cannot change them and so cannot bypass the lock every update is
	 * made under.
	 */
	@Test(timeout = 30000)
	public void returnedMapsAreReadOnlyViews() {
		DistributionMetric metric = new DistributionMetric("read-only", 1.0);
		Map<String, Double> entries = metric.getEntries();
		Map<String, Integer> counts = metric.getCounts();

		metric.addEntry("a", 2.0);
		Assert.assertEquals(2.0, entries.get("a"), 0.0);
		Assert.assertEquals(1, counts.get("a").intValue());

		assertUnsupported(() -> entries.put("b", 1.0));
		assertUnsupported(() -> counts.put("b", 1));
		assertUnsupported(entries::clear);
		assertUnsupported(() -> counts.remove("a"));

		Assert.assertEquals(1, metric.getEntries().size());
		Assert.assertEquals(1, metric.getCount());
		Assert.assertEquals(2.0, metric.getTotal(), 0.0);
	}

	/**
	 * Verifies that views taken from {@link MetricBase#getEntries()} and
	 * {@link MetricBase#getCounts()} before {@link MetricBase#setEntries} and
	 * {@link MetricBase#setCounts} show the restored contents afterwards, and keep reflecting
	 * entries recorded after the restore. The setters replace the contents of the metric's maps
	 * rather than the maps themselves, so a view never goes stale.
	 */
	@Test(timeout = 30000)
	public void viewsTakenBeforeSettersReflectRestoredContents() {
		DistributionMetric metric = new DistributionMetric("restored", 1.0);
		metric.addEntry("old", 9.0);
		Map<String, Double> entries = metric.getEntries();
		Map<String, Integer> counts = metric.getCounts();

		Map<String, Double> restoredEntries = new HashMap<>();
		restoredEntries.put("a", 3.0);
		restoredEntries.put("b", 5.0);
		Map<String, Integer> restoredCounts = new HashMap<>();
		restoredCounts.put("a", 2);
		restoredCounts.put("b", 4);
		metric.setEntries(restoredEntries);
		metric.setCounts(restoredCounts);

		Assert.assertEquals(restoredEntries, entries);
		Assert.assertEquals(restoredCounts, counts);
		Assert.assertFalse(entries.containsKey("old"));
		Assert.assertEquals(6, metric.getCount());
		Assert.assertEquals(8.0, metric.getTotal(), 0.0);

		metric.addEntry("a", 1.0);
		Assert.assertEquals(4.0, entries.get("a"), 0.0);
		Assert.assertEquals(3, counts.get("a").intValue());

		metric.setEntries(new HashMap<>());
		metric.setCounts(new HashMap<>());
		Assert.assertTrue(entries.isEmpty());
		Assert.assertTrue(counts.isEmpty());
		Assert.assertEquals(0, metric.getCount());
		Assert.assertEquals(0.0, metric.getTotal(), 0.0);
	}

	/**
	 * Verifies that a caller holding the monitor of a map returned by {@link MetricBase#getEntries()}
	 * or {@link MetricBase#getCounts()} (the synchronized-map iteration protocol) cannot block
	 * another thread's {@link MetricBase#snapshot()} or {@link MetricBase#addEntry}. If those
	 * monitors took part in the metric's own locking, a caller that held one while calling
	 * {@code addEntry} could deadlock with a concurrent snapshot.
	 */
	@Test(timeout = 30000)
	public void heldReturnedMapMonitorDoesNotBlockMetric() throws Exception {
		DistributionMetric metric = new DistributionMetric("held-monitor", 1.0);
		metric.addEntry("a", 1.0);

		ExecutorService executor = Executors.newSingleThreadExecutor();
		try {
			Map<String, Double> entries = metric.getEntries();
			Map<String, Integer> counts = metric.getCounts();
			synchronized (entries) {
				synchronized (counts) {
					Future<MetricBase.Snapshot> other = executor.submit(() -> {
						metric.addEntry("b", 2.0);
						return metric.snapshot();
					});

					MetricBase.Snapshot snapshot = other.get(10, TimeUnit.SECONDS);
					Assert.assertEquals(2, snapshot.getCount());
					Assert.assertEquals(3.0, snapshot.getTotal(), 0.0);
					Assert.assertEquals(2.0, snapshot.getEntries().get("b"), 0.0);
				}
			}
		} finally {
			executor.shutdownNow();
		}
	}

	/**
	 * Verifies that {@link DistributionMetric#addAll} merges the source metric's per-entry totals
	 * into the target, adding one recorded value per source entry, and leaves the source unchanged.
	 */
	@Test(timeout = 10000)
	public void addAllMergesSourceEntries() {
		DistributionMetric source = new DistributionMetric("source", 1.0);
		source.addEntry("a", 1.0);
		source.addEntry("a", 2.0);
		source.addEntry("b", 4.0);

		DistributionMetric target = new DistributionMetric("target", 1.0);
		target.addEntry("a", 10.0);
		target.addAll(source);

		MetricBase.Snapshot merged = target.snapshot();
		Assert.assertEquals(13.0, merged.getEntries().get("a"), 0.0);
		Assert.assertEquals(4.0, merged.getEntries().get("b"), 0.0);
		Assert.assertEquals(2, (int) merged.getCounts().get("a"));
		Assert.assertEquals(1, (int) merged.getCounts().get("b"));
		Assert.assertEquals(3, merged.getCount());
		Assert.assertEquals(17.0, merged.getTotal(), 0.0);

		MetricBase.Snapshot unchanged = source.snapshot();
		Assert.assertEquals(3, unchanged.getCount());
		Assert.assertEquals(7.0, unchanged.getTotal(), 0.0);
	}

	/** Verifies that {@link DistributionMetric#addAll} refuses a metric with a different scale. */
	@Test(timeout = 10000)
	public void addAllRejectsDifferentScale() {
		DistributionMetric target = new DistributionMetric("target", 1.0);
		DistributionMetric source = new DistributionMetric("source", 1e9);
		source.addEntry("a", 1.0);

		try {
			target.addAll(source);
			Assert.fail("Expected a scale mismatch to be refused");
		} catch (IllegalArgumentException expected) {
			Assert.assertEquals(0, target.getCount());
		}
	}

	/**
	 * Verifies that {@link DistributionMetric#entries(boolean)} lists every entry largest first,
	 * and that the summary form drops entries whose share of the total does not exceed
	 * {@link DistributionMetric#MIN_SUMMARY_PERCENTAGE}.
	 */
	@Test(timeout = 10000)
	public void entriesSortedAndSummaryFiltered() {
		DistributionMetric metric = new DistributionMetric("entries", 1.0);
		metric.addEntry("small", 0.5);
		metric.addEntry("large", 60.0);
		metric.addEntry("medium", 39.5);

		List<String> all = new ArrayList<>();
		metric.entries(false).forEachOrdered(entry -> all.add(entry.getKey()));
		Assert.assertEquals(List.of("large", "medium", "small"), all);

		List<String> summary = new ArrayList<>();
		metric.entries(true).forEachOrdered(entry -> summary.add(entry.getKey()));
		Assert.assertEquals(List.of("large", "medium"), summary);
	}

	/** Verifies that the entries stream of an empty metric is empty in both forms. */
	@Test(timeout = 10000)
	public void entriesOfEmptyMetric() {
		DistributionMetric metric = new DistributionMetric("empty", 1.0);
		Assert.assertEquals(0, metric.entries(false).count());
		Assert.assertEquals(0, metric.entries(true).count());
	}

	/** Asserts that {@code change} is refused with an {@link UnsupportedOperationException}. */
	private static void assertUnsupported(Runnable change) {
		try {
			change.run();
			Assert.fail("Expected the change to be refused");
		} catch (UnsupportedOperationException expected) {
			Assert.assertNotNull(expected);
		}
	}

	/** Waits on {@code barrier}, rethrowing any interruption or breakage unchecked. */
	private static void awaitQuietly(CyclicBarrier barrier) {
		try {
			barrier.await();
		} catch (Exception e) {
			throw new RuntimeException(e);
		}
	}
}
