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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * The origins an {@link AudioLibrary} records on a person's behalf, kept consistent with the
 * records its analysis jobs write.
 *
 * <p>Every change here runs under the record's lock in the library's {@link RecordWrites}, the
 * same lock an analysis write-back takes, so an origin is never lost between a job's read and
 * its write: a record that exists is changed through the library's update, and a job that read
 * it earlier carries the origins over before it writes back
 * ({@link WaveDetails#copyUserFieldsFrom(WaveDetails, boolean)}).</p>
 *
 * <p>An origin recorded for content that has no record yet (a file just copied into the
 * library and not yet analysed) is held <em>pending</em> and written into the record when
 * analysis first creates it ({@link #writeWithPendingOrigins}). When the store
 * {@link WaveDetailsStore#persistsPendingOrigins() persists pending origins}, it holds each
 * one durably from the moment it is recorded until the record carrying it has been
 * flushed, so quitting at any point loses nothing: a library reopened over the store
 * applies whatever is still held.</p>
 */
final class LibraryRecordChanges {
	/** The library's store, or {@code null} when it keeps records in memory only. */
	private final WaveDetailsStore store;

	/** The library's per-record locks, shared with its analysis writes. */
	private final RecordWrites writes;

	/**
	 * Changes the stored record of an identifier under its lock, writing it back when the
	 * change reports a change; returns the written record, or {@code null} when none was written.
	 */
	private final BiFunction<String, Predicate<WaveDetails>, WaveDetails> update;

	/** Releases a record {@link #update} wrote, once this class is done with it. */
	private final Consumer<WaveDetails> release;

	/** Origins recorded for content with no record yet, by identifier; guarded by the record lock. */
	private final Map<String, List<SampleOrigin>> pendingOrigins = new ConcurrentHashMap<>();

	/**
	 * Identifiers whose pending origins were written into their record but are still held by
	 * the store, because the record write may not be on disk yet, each with the
	 * {@link #clock} value of its latest such write; forgotten once a flush that began after
	 * that write has completed ({@link #releaseAppliedPendingOrigins(Runnable)}).
	 */
	private final Map<String, Long> appliedPendingOrigins = new ConcurrentHashMap<>();

	/** Orders the writes recorded in {@link #appliedPendingOrigins}. */
	private final AtomicLong clock = new AtomicLong();

	/**
	 * Creates the record changes of a library.
	 *
	 * @param store   the library's store, or {@code null}
	 * @param writes  the library's per-record locks
	 * @param update  changes a stored record under its lock; returns the written record or {@code null}
	 * @param release releases a written record once it is no longer needed
	 */
	LibraryRecordChanges(WaveDetailsStore store, RecordWrites writes,
						 BiFunction<String, Predicate<WaveDetails>, WaveDetails> update,
						 Consumer<WaveDetails> release) {
		this.store = store;
		this.writes = Objects.requireNonNull(writes, "writes");
		this.update = Objects.requireNonNull(update, "update");
		this.release = Objects.requireNonNull(release, "release");
	}

	/** Applies a change to the stored record of an identifier; returns whether it was written. */
	private boolean change(String identifier, Predicate<WaveDetails> change) {
		WaveDetails written = update.apply(identifier, change);
		release.accept(written);
		return written != null;
	}

	/**
	 * Writes a record an analysis job computed with any origin pending for its content added
	 * to it. The pending origins are forgotten only once the write has succeeded, so a write
	 * that fails leaves them pending for the next attempt. Must be called under the record's
	 * lock, as part of the write itself.
	 *
	 * @param details the record the job computed
	 * @param write   writes the record
	 */
	void writeWithPendingOrigins(WaveDetails details, Consumer<WaveDetails> write) {
		String identifier = details.getIdentifier();
		List<SampleOrigin> pending = identifier == null ? null : pendingOrigins.get(identifier);
		if (pending != null) pending.forEach(details::addOrigin);

		write.accept(details);

		if (pending != null) {
			pendingOrigins.remove(identifier);
			markApplied(identifier);
		}
	}

	/** Records that the store's pending origins of an identifier are now in its record, once that is flushed. */
	private void markApplied(String identifier) {
		if (store != null) appliedPendingOrigins.put(identifier, clock.incrementAndGet());
	}

	/**
	 * Records where the given content came from. If it has a record, the origin is added to
	 * it (an equal origin already present adds nothing). If it has none yet, the origin is
	 * held as pending and written into the record when analysis first creates it.
	 *
	 * <p>When this returns the origin is durable, provided the store persists pending
	 * origins: a caller may delete the only other copy of the origin (an import's sidecar,
	 * say) as soon as this returns. Without such a store, a pending origin is applied only if
	 * the record is created in this session.</p>
	 *
	 * @param identifier the content identifier the origin belongs to
	 * @param origin     where the content came from; {@code null} records nothing
	 * @return {@code true} if an origin was added or became pending, {@code false} if it was
	 *         already recorded or nothing was given
	 */
	boolean recordOrigin(String identifier, SampleOrigin origin) {
		if (identifier == null || origin == null) return false;

		return writes.locked(identifier, () -> {
			boolean[] exists = { false };
			boolean durable = store != null && store.persistsPendingOrigins();
			boolean added = change(identifier, details -> {
				exists[0] = true;
				if (details.getOrigins().contains(origin)) return false;

				// Held durably until the updated record has been flushed
				if (durable) store.putPendingOrigin(identifier, origin);
				return details.addOrigin(origin);
			});

			// Released only after the record carrying the origin was written
			if (added && durable) markApplied(identifier);
			if (exists[0]) return added;

			List<SampleOrigin> pending = pendingOrigins.computeIfAbsent(identifier, id -> new ArrayList<>());
			if (pending.contains(origin)) return false;

			if (store != null) store.putPendingOrigin(identifier, origin);
			pending.add(origin);
			return true;
		});
	}

	/**
	 * Returns the origins recorded for content that has no record yet.
	 *
	 * @param identifier the content identifier
	 * @return the pending origins, in the order recorded; empty when none
	 */
	List<SampleOrigin> pendingOrigins(String identifier) {
		if (identifier == null) return List.of();
		return writes.locked(identifier,
				() -> List.copyOf(pendingOrigins.getOrDefault(identifier, List.of())));
	}

	/**
	 * Reads the store's pending origins when the library opens: those whose record already
	 * exists (written, but the store not cleared before the last session ended) are applied
	 * to it now; the rest wait for their record to be created.
	 */
	void restorePendingOrigins() {
		if (store == null) return;

		store.pendingOrigins().forEach((identifier, origins) -> writes.locked(identifier, () -> {
			boolean[] exists = { false };
			change(identifier, details -> {
				exists[0] = true;
				boolean changed = false;
				for (SampleOrigin o : origins) changed |= details.addOrigin(o);
				return changed;
			});

			if (exists[0]) {
				markApplied(identifier);
			} else {
				pendingOrigins.put(identifier, new ArrayList<>(origins));
			}
			return null;
		}));
	}

	/**
	 * Flushes the store, then forgets, in the store, the pending origins whose records were
	 * written before the flush began, since those records are now on disk. A record written
	 * while the flush runs (or after it, by an analysis job still finishing) keeps its pending
	 * origins held until a later flush.
	 *
	 * @param flush flushes the store
	 */
	void releaseAppliedPendingOrigins(Runnable flush) {
		Map<String, Long> written = Map.copyOf(appliedPendingOrigins);
		flush.run();
		if (store == null) return;

		written.forEach((identifier, at) -> writes.locked(identifier, () -> {
			if (appliedPendingOrigins.remove(identifier, at) && !pendingOrigins.containsKey(identifier)) {
				store.removePendingOrigins(identifier);
			}
			return null;
		}));
	}
}
