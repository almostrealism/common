/*
 * Copyright 2023 Michael Murray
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

package org.almostrealism.io;

import io.almostrealism.uml.Named;
import org.almostrealism.lifecycle.ThreadLocalSuppliedValue;

import java.text.DecimalFormat;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.stream.Stream;

/**
 * Abstract base class for metric collection and tracking.
 *
 * <p>MetricBase provides the foundation for collecting numeric metrics across named categories.
 * It supports:</p>
 * <ul>
 *   <li>Aggregation of values by named entries</li>
 *   <li>Running totals and counts</li>
 *   <li>Time-based interval tracking for periodic reporting</li>
 *   <li>Listeners for interval-based callbacks</li>
 * </ul>
 *
 * <h2>Interval Tracking</h2>
 * <p>Metrics are automatically grouped into time intervals (default: 10 minutes).
 * Interval listeners are notified when an interval completes, enabling periodic
 * reporting or aggregation.</p>
 *
 * <pre>{@code
 * TimingMetric metric = Console.root().timing("myOperation");
 * metric.addIntervalListener((total, count) -> {
 *     System.out.println("Interval average: " + (total / count) + " seconds");
 * });
 * }</pre>
 *
 * <h2>Thread Safety</h2>
 * <p>All internal maps are synchronized for thread-safe access, and every update made by
 * {@link #addEntry} (the per-entry maps and the scalar aggregates returned by
 * {@link #getCount()} and {@link #getTotal()}) happens under one internal lock, so concurrent
 * calls lose no increments. The maps returned by {@link #getEntries()} and {@link #getCounts()}
 * are read-only views, so that lock is never exposed to callers. Code that walks the entries
 * while other threads may still record them reads a consistent copy from {@link #snapshot()}
 * instead of iterating the live maps.</p>
 *
 * @see DistributionMetric
 * @see TimingMetric
 * @see Console#timing(String)
 * @see Console#distribution(String)
 */
public abstract class MetricBase implements Named, ConsoleFeatures {
	/**
	 * The epoch second when metrics started being collected (application startup time).
	 * Used as the reference point for interval calculations.
	 */
	public static long startingTime = Instant.now().getEpochSecond();

	/**
	 * Thread-local decimal formatter for consistent number formatting.
	 * Uses pattern "##0.00#" (minimum 2 decimal places, maximum 3).
	 */
	public static final ThreadLocalSuppliedValue<DecimalFormat> format =
			new ThreadLocalSuppliedValue<>(() -> new DecimalFormat("##0.00#"));

	/**
	 * The duration of each time interval in seconds.
	 * Default is 600 seconds (10 minutes).
	 */
	public static long intervalRate = 600;

	/** Identifier for this metric, used in display and summary output. */
	private final String name;
	/** The console to which interval summaries are logged. */
	private Console console;

	/**
	 * Map of entry names to their accumulated values. It is never replaced, only changed under
	 * {@link #aggregateLock}, so the read-only view {@link #getEntries()} returns stays live.
	 */
	private final Map<String, Double> entries;
	/**
	 * Map of entry names to their occurrence counts. It is never replaced, only changed under
	 * {@link #aggregateLock}, so the read-only view {@link #getCounts()} returns stays live.
	 */
	private final Map<String, Integer> counts;
	/** The read-only view of {@link #entries} that {@link #getEntries()} returns. */
	private final Map<String, Double> entriesView;
	/** The read-only view of {@link #counts} that {@link #getCounts()} returns. */
	private final Map<String, Integer> countsView;
	/** Map of interval indices to their accumulated totals. */
	protected Map<Long, Double> intervalTotals;
	/** Map of interval indices to their occurrence counts. */
	protected Map<Long, Integer> intervalCounts;

	/** Callbacks invoked at the end of each time interval with the interval total and count. */
	private List<BiConsumer<Double, Integer>> intervalListeners;
	/**
	 * The highest interval index in which any entry has been recorded, or {@code -1} before
	 * the first entry. An entry in any later interval completes this one, so a boundary is
	 * detected however many idle intervals lie between the two entries. Because this is the
	 * maximum seen rather than the most recent, an entry that is recorded for a lower interval
	 * after a higher one has already been seen still recognizes its interval as complete.
	 */
	private long lastEntryInterval;

	/** Total number of values recorded across all entries. */
	private long count = 0;
	/** Running sum of all recorded values, used to compute the overall mean. */
	private double total = 0.0;
	/**
	 * Guards every update {@link #addEntry} makes: the {@link #entries} and {@link #counts}
	 * maps and the scalar aggregates {@link #count} and {@link #total}, whose read-modify-write
	 * updates would otherwise lose increments under concurrent calls. {@link #snapshot()} copies
	 * under the same lock, so a snapshot never sees an {@link #addEntry} half-applied.
	 */
	private final Object aggregateLock = new Object();

	/**
	 * Creates a metric with the specified name.
	 *
	 * @param name the metric name, used for display and identification
	 */
	public MetricBase(String name) {
		this.name = name;
		this.entries = Collections.synchronizedMap(new HashMap<>());
		this.counts = Collections.synchronizedMap(new HashMap<>());
		this.entriesView = Collections.unmodifiableMap(entries);
		this.countsView = Collections.unmodifiableMap(counts);
		this.intervalTotals = Collections.synchronizedMap(new HashMap<>());
		this.intervalCounts = Collections.synchronizedMap(new HashMap<>());

		this.intervalListeners = new ArrayList<>();
		this.lastEntryInterval = -1;
	}

	/**
	 * Returns the metric name.
	 *
	 * @return the name
	 */
	@Override
	public String getName() { return name; }

	/**
	 * Returns the total number of entries added to this metric.
	 *
	 * @return the entry count
	 */
	public long getCount() {
		synchronized (aggregateLock) {
			return count;
		}
	}

	/**
	 * Returns the sum of all values added to this metric.
	 *
	 * @return the total value
	 */
	public double getTotal() {
		synchronized (aggregateLock) {
			return total;
		}
	}

	/**
	 * Sets the console to use for logging output.
	 *
	 * @param console the console instance
	 */
	public void setConsole(Console console) { this.console = console; }

	/**
	 * Adds a listener that will be notified when a time interval completes.
	 * The listener receives the interval's total value and count.
	 *
	 * @param listener the listener to add
	 */
	public void addIntervalListener(BiConsumer<Double, Integer> listener) {
		intervalListeners.add(listener);
	}

	/**
	 * Removes a previously registered interval listener.
	 *
	 * @param listener the listener to remove
	 */
	public void removeIntervalListener(BiConsumer<Double, Integer> listener) {
		intervalListeners.remove(listener);
	}

	/**
	 * Adds an unnamed entry with the specified value.
	 *
	 * @param value the value to add
	 */
	public void addEntry(double value) {
		addEntry(null, value);
	}

	/**
	 * Adds a named entry with the specified value.
	 * The entry is aggregated with any existing entry of the same name.
	 *
	 * <p>Recording an entry marks every earlier interval that holds data as complete and
	 * reports it to the interval listeners. This holds regardless of how many intervals
	 * have elapsed in between, including before the first entry, since a metric may first
	 * be used long after {@link #startingTime}. It also holds when entries are recorded out
	 * of interval order under concurrent use: an entry recorded for an interval below the
	 * highest one already seen reports that interval immediately rather than losing it.</p>
	 *
	 * <p>The interval data is recorded, the completion decision made, and the completed
	 * interval's total and count snapshotted while holding the aggregate lock; only the listener
	 * notification happens outside it. A concurrent entry advancing the interval boundary can
	 * therefore never report an interval whose totals have not yet been merged, and because the
	 * reported figures are the snapshot taken when the boundary was crossed, a concurrent
	 * {@link #clear()} or a late entry cannot erase or mutate them before the listeners run. A
	 * later entry that lands in an already-reported interval is not reported again; its value
	 * still accumulates, but it arrives too late to be included in that interval's completed
	 * report.</p>
	 *
	 * @param <T> the entry type (must be a String or implement Named)
	 * @param entry the entry key, or null for an unnamed entry
	 * @param value the value to add
	 */
	public <T> void addEntry(T entry, double value) {
		long interval = getCurrentInterval();

		String name = entry instanceof String ? (String) entry : Named.nameOf(entry);

		long completed = -1;
		double completedTotal = 0.0;
		int completedCount = 0;

		synchronized (aggregateLock) {
			entries.merge(name, value, Double::sum);
			counts.merge(name, 1, Integer::sum);
			total += value;
			count++;

			boolean firstInInterval = !intervalTotals.containsKey(interval);
			intervalTotals.merge(interval, value, Double::sum);
			intervalCounts.merge(interval, 1, Integer::sum);

			if (interval > lastEntryInterval) {
				if (lastEntryInterval >= 0) completed = lastEntryInterval;
				lastEntryInterval = interval;
			} else if (interval < lastEntryInterval && firstInInterval) {
				completed = interval;
			}

			if (completed >= 0) {
				completedTotal = intervalTotals.get(completed);
				completedCount = intervalCounts.get(completed);
			}
		}

		if (completed >= 0) {
			reportInterval(completedTotal, completedCount);
		}
	}

	/**
	 * Replaces the entries map with the specified map.
	 * The total is recalculated from the new entries.
	 *
	 * <p>This and {@link #setCounts} each replace one map, so a {@link #snapshot()} taken between
	 * the two calls, or after restoring maps whose keys differ, can hold an entry with no count.
	 * Readers of a snapshot treat a missing count as zero.</p>
	 *
	 * <p>The contents of {@code entries} are copied into this metric's own map, so later changes
	 * to the supplied map do not affect this metric and cannot race with {@link #snapshot()}. The
	 * copy, the recomputed total and the replacement are all made under the lock {@link #addEntry}
	 * updates under, so the restore is ordered entirely before or entirely after any concurrent
	 * entry. That holds even when the supplied map is itself a view of this metric's live state
	 * (for example a wrapper around {@link #getEntries()}): no writer can change it while it is
	 * copied, and no entry recorded during the restore is lost. Like {@link #snapshot()}, a restore
	 * therefore holds the lock for time proportional to the size of the supplied map. Passing the
	 * exact view {@link #getEntries()} returns restores the metric's current state, which leaves it
	 * unchanged, so that call returns without taking the lock. The map itself is kept, so views
	 * returned earlier by {@link #getEntries()} show the new contents.</p>
	 *
	 * @param entries the new entries map
	 */
	public void setEntries(Map<String, Double> entries) {
		if (entries == entriesView) return;

		synchronized (aggregateLock) {
			Map<String, Double> replacement = new HashMap<>(entries);
			this.entries.clear();
			this.entries.putAll(replacement);
			this.total = replacement.values().stream().mapToDouble(Double::doubleValue).sum();
		}
	}

	/**
	 * Returns a read-only view of the map of entry names to accumulated values. The view reflects
	 * later entries, including a replacement by {@link #setEntries}; to walk it while other threads
	 * may record entries, use {@link #snapshot()}. Synchronizing on the view does not exclude
	 * writers.
	 *
	 * @return an unmodifiable view of the entries map
	 */
	public Map<String, Double> getEntries() { return entriesView; }

	/**
	 * Replaces the counts map with the specified map.
	 * The total count is recalculated from the new counts.
	 *
	 * <p>The contents of {@code counts} are copied into this metric's own map, so later changes
	 * to the supplied map do not affect this metric and cannot race with {@link #snapshot()}. As in
	 * {@link #setEntries}, the copy, the recomputed count and the replacement are all made under
	 * the lock {@link #addEntry} updates under, so a view of this metric's live counts can be
	 * restored safely while other threads record entries. Passing the exact view
	 * {@link #getCounts()} returns leaves the metric unchanged, so that call returns without taking
	 * the lock. The map itself is kept, so views returned earlier by {@link #getCounts()} show the
	 * new contents.</p>
	 *
	 * @param counts the new counts map
	 */
	public void setCounts(Map<String, Integer> counts) {
		if (counts == countsView) return;

		synchronized (aggregateLock) {
			Map<String, Integer> replacement = new HashMap<>(counts);
			this.counts.clear();
			this.counts.putAll(replacement);
			this.count = replacement.values().stream().mapToInt(Integer::intValue).sum();
		}
	}

	/**
	 * Returns a read-only view of the map of entry names to occurrence counts. The view reflects
	 * later entries, including a replacement by {@link #setCounts}; to walk it while other threads
	 * may record entries, use {@link #snapshot()}. Synchronizing on the view does not exclude
	 * writers.
	 *
	 * @return an unmodifiable view of the counts map
	 */
	public Map<String, Integer> getCounts() { return countsView; }

	/**
	 * Computes the average value for each time interval.
	 *
	 * @return a map of interval indices to average values
	 */
	public Map<Long, Double> getIntervalAverages() {
		Map<Long, Double> averages = new HashMap<>();
		intervalTotals.forEach((interval, total) -> {
			int intervalCount = intervalCounts.getOrDefault(interval, 0);
			averages.put(interval, intervalCount == 0 ? 0 : total / intervalCount);
		});
		return averages;
	}

	/**
	 * Returns the current time interval index based on elapsed time since startup.
	 *
	 * @return the current interval index
	 */
	protected long getCurrentInterval() {
		long currentTime = Instant.now().getEpochSecond() - startingTime;
		return currentTime / intervalRate;
	}

	/**
	 * Reports a completed interval's total and count to all registered listeners.
	 *
	 * <p>The snapshot is captured by {@link #addEntry} under the aggregate lock at the moment
	 * the interval is recognized as complete, so the values delivered here are exactly those
	 * accumulated when the boundary was crossed. Taking the snapshot at decision time — rather
	 * than reading the mutable interval maps when the listeners run — keeps the report immune to
	 * a concurrent {@link #clear()} erasing the interval and to a late entry mutating its totals
	 * before the callbacks fire. Listeners are notified outside the lock.</p>
	 *
	 * @param total the total accumulated in the completed interval
	 * @param count the number of entries recorded in the completed interval
	 */
	protected void reportInterval(double total, int count) {
		if (intervalListeners.isEmpty()) return;

		intervalListeners.forEach(l -> l.accept(total, count));
	}

	/**
	 * Prints all entries to the console.
	 */
	public void print() {
		snapshot().getEntries().forEach((k, v) ->
				log(k + " - " + v.longValue()));
	}

	/**
	 * Returns the console associated with this metric.
	 *
	 * @return the console, or null if not set
	 */
	@Override
	public Console console() { return console; }

	/**
	 * Clears all accumulated data from this metric.
	 * Resets counts, totals, entries, and interval data to initial state.
	 */
	public void clear() {
		synchronized (aggregateLock) {
			count = 0;
			total = 0.0;
			lastEntryInterval = -1;
			intervalTotals.clear();
			intervalCounts.clear();
			entries.clear();
			counts.clear();
		}
	}

	/**
	 * Returns a consistent copy of this metric's per-entry totals and counts and its scalar
	 * aggregates. Every update made by {@link #addEntry} happens under the same lock the copy is
	 * taken under, so the copy reflects a point between two entries: each entry recorded by
	 * {@link #addEntry} has its count, and the copied counts sum to the copied total count.
	 *
	 * <p>That key-set guarantee covers only {@link #addEntry} updates. {@link #setEntries} and
	 * {@link #setCounts} are independent operations, so a snapshot taken between the two calls,
	 * or after restoring maps whose keys differ, can hold an entry with no count (or a count with
	 * no entry). Callers must not assume the two maps of a snapshot have the same keys, and should
	 * treat a missing count as zero, as the metric summaries do.</p>
	 *
	 * <p>Reading the live maps from
	 * {@link #getEntries()} and {@link #getCounts()} while other threads record entries offers
	 * neither guarantee, and iterating them can throw
	 * {@link java.util.ConcurrentModificationException}. Every change to the maps is made under
	 * the lock the copy is taken under, and callers only ever receive read-only views of them, so
	 * no other lock is needed and none a caller holds can block the copy.</p>
	 *
	 * @return an immutable snapshot of this metric
	 */
	public Snapshot snapshot() {
		synchronized (aggregateLock) {
			return new Snapshot(entries, counts, count, total);
		}
	}

	/**
	 * An immutable copy of a metric's state, taken by {@link #snapshot()}, consistent with respect
	 * to {@link MetricBase#addEntry} updates; see {@link MetricBase#snapshot()} for the exception
	 * made by the restore setters.
	 * Code that walks the entries of a metric other threads may still be updating (a summary, a
	 * before/after comparison) reads it from a snapshot rather than from the live maps.
	 */
	public static final class Snapshot {
		/** Copied entry totals, by entry name. */
		private final Map<String, Double> entries;
		/** Copied entry counts, by entry name. */
		private final Map<String, Integer> counts;
		/** Copied total number of recorded values. */
		private final long count;
		/** Copied sum of all recorded values. */
		private final double total;

		/**
		 * Copies the specified state. The caller holds whatever lock keeps it consistent.
		 *
		 * @param entries entry totals to copy
		 * @param counts entry counts to copy
		 * @param count total number of recorded values
		 * @param total sum of all recorded values
		 */
		private Snapshot(Map<String, Double> entries, Map<String, Integer> counts,
						 long count, double total) {
			this.entries = Collections.unmodifiableMap(new HashMap<>(entries));
			this.counts = Collections.unmodifiableMap(new HashMap<>(counts));
			this.count = count;
			this.total = total;
		}

		/** Returns the copied entry totals, by entry name. */
		public Map<String, Double> getEntries() { return entries; }

		/** Returns the copied entry counts, by entry name. */
		public Map<String, Integer> getCounts() { return counts; }

		/** Returns the copied total number of recorded values. */
		public long getCount() { return count; }

		/** Returns the copied sum of all recorded values. */
		public double getTotal() { return total; }

		/**
		 * Returns the copied entry totals, sorted by value descending.
		 *
		 * @return stream of name-to-value entries, largest first
		 */
		public Stream<Map.Entry<String, Double>> sortedEntries() {
			return entries.entrySet().stream()
					.sorted(Map.Entry.<String, Double>comparingByValue().reversed());
		}

		/**
		 * Returns the most significant copied entries: those whose share of {@link #getTotal()}
		 * exceeds {@code minFraction}, largest first, at most {@code maxEntries} of them.
		 *
		 * @param minFraction share of the total an entry must exceed to be included
		 * @param maxEntries maximum number of entries to include
		 * @return stream of name-to-value entries, largest first
		 */
		public Stream<Map.Entry<String, Double>> largestEntries(double minFraction, int maxEntries) {
			return sortedEntries()
					.filter(entry -> (entry.getValue() / total) > minFraction)
					.limit(maxEntries);
		}
	}
}
