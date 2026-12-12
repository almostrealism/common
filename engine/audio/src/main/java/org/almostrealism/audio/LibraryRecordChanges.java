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
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * The changes an {@link AudioLibrary} makes to its records on a person's behalf, kept
 * consistent with the records its analysis jobs write.
 *
 * <p>Every read-change-write of one record, whether a person-owned change through
 * {@link #update(String, Predicate)} or the write-back of a record an analysis job
 * computed ({@link #persistAnalysed(String, WaveDetails)}), runs under that record's
 * lock, so two writers can never interleave so that one overwrites the other's change.
 * A job that read a record before a person changed it carries the person-owned values
 * (the record's origins) over before it writes back.</p>
 *
 * <p>An origin recorded for content that has no record yet (a file just copied into the
 * library and not yet analysed) is held <em>pending</em> and written into the record when
 * analysis first creates it. When the store
 * {@link WaveDetailsStore#persistsPendingOrigins() persists pending origins}, it holds each
 * one durably from the moment it is recorded until the record carrying it has been
 * flushed, so quitting at any point loses nothing: a library reopened over the store
 * applies whatever is still held.</p>
 */
final class LibraryRecordChanges {
	/** Number of stripes in {@link #recordLocks}. */
	private static final int RECORD_LOCK_STRIPES = 64;

	/** Striped locks serializing every read-change-write of one record. */
	private final Object[] recordLocks = new Object[RECORD_LOCK_STRIPES];

	/** The library's store, or {@code null} when it keeps records in memory only. */
	private final WaveDetailsStore store;

	/** Reads the current stored (or cached) record of a content identifier. */
	private final Function<String, WaveDetails> currentRecord;

	/** Writes a record back to the store (or cache). */
	private final Consumer<WaveDetails> persist;

	/**
	 * Identifiers whose record was changed through {@link #update(String, Predicate)}. Only
	 * these can have person-owned values that an analysis job's earlier copy lacks, so only
	 * these are re-read before an analysis write-back carries those values over.
	 */
	private final Set<String> userUpdatedIdentifiers = ConcurrentHashMap.newKeySet();

	/** Origins recorded for content with no record yet, by identifier; guarded by the record lock. */
	private final Map<String, List<SampleOrigin>> pendingOrigins = new ConcurrentHashMap<>();

	/**
	 * Identifiers whose pending origins were written into their record but are still held by
	 * the store, because the record write may not be on disk yet; forgotten after a flush.
	 */
	private final Set<String> appliedPendingOrigins = ConcurrentHashMap.newKeySet();

	/**
	 * Creates the record changes of a library.
	 *
	 * @param store         the library's store, or {@code null}
	 * @param currentRecord reads the current record of a content identifier
	 * @param persist       writes a record back
	 */
	LibraryRecordChanges(WaveDetailsStore store, Function<String, WaveDetails> currentRecord,
						 Consumer<WaveDetails> persist) {
		this.store = store;
		this.currentRecord = Objects.requireNonNull(currentRecord, "currentRecord");
		this.persist = Objects.requireNonNull(persist, "persist");
		for (int i = 0; i < recordLocks.length; i++) recordLocks[i] = new Object();
	}

	/**
	 * Atomically changes the stored record of the given content: the current record is read,
	 * passed to {@code change}, and written back if the change reports that it changed
	 * anything, all under the record's lock. Values changed this way are owned by the person
	 * and survive a re-analysis that read the record before the change.
	 *
	 * @param identifier the content identifier of the record
	 * @param change     applied to the current record; returns whether it changed anything
	 * @return {@code true} if a record exists and was changed and written back
	 */
	boolean update(String identifier, Predicate<WaveDetails> change) {
		if (identifier == null) return false;

		synchronized (lockFor(identifier)) {
			WaveDetails details = currentRecord.apply(identifier);
			if (details == null || !change.test(details)) return false;

			userUpdatedIdentifiers.add(identifier);
			persist.accept(details);
			return true;
		}
	}

	/**
	 * Writes back a record an analysis job computed, under the record's lock. Origins recorded
	 * through {@link #update(String, Predicate)} after the job read its copy are carried over
	 * first, and any origin pending for the content is applied.
	 *
	 * @param identifier the content identifier of the record
	 * @param details    the record the job computed
	 */
	void persistAnalysed(String identifier, WaveDetails details) {
		synchronized (lockFor(identifier)) {
			if (userUpdatedIdentifiers.contains(identifier)) {
				details.copyOriginsFrom(currentRecord.apply(identifier));
			}

			List<SampleOrigin> pending = pendingOrigins.remove(identifier);
			if (pending != null) {
				pending.forEach(details::addOrigin);
				if (store != null) appliedPendingOrigins.add(identifier);
			}

			persist.accept(details);
		}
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

		synchronized (lockFor(identifier)) {
			WaveDetails existing = currentRecord.apply(identifier);
			if (existing != null) {
				if (existing.getOrigins().contains(origin)) return false;

				// Held durably until the updated record has been flushed
				if (store != null && store.persistsPendingOrigins()) {
					store.putPendingOrigin(identifier, origin);
					appliedPendingOrigins.add(identifier);
				}

				return update(identifier, d -> d.addOrigin(origin));
			}

			List<SampleOrigin> pending = pendingOrigins.computeIfAbsent(identifier, id -> new ArrayList<>());
			if (pending.contains(origin)) return false;

			if (store != null) store.putPendingOrigin(identifier, origin);
			pending.add(origin);
			return true;
		}
	}

	/**
	 * Returns the origins recorded for content that has no record yet.
	 *
	 * @param identifier the content identifier
	 * @return the pending origins, in the order recorded; empty when none
	 */
	List<SampleOrigin> pendingOrigins(String identifier) {
		if (identifier == null) return List.of();
		synchronized (lockFor(identifier)) {
			return List.copyOf(pendingOrigins.getOrDefault(identifier, List.of()));
		}
	}

	/**
	 * Reads the store's pending origins when the library opens: those whose record already
	 * exists (written, but the store not cleared before the last session ended) are applied
	 * to it now; the rest wait for their record to be created.
	 */
	void restorePendingOrigins() {
		if (store == null) return;

		store.pendingOrigins().forEach((identifier, origins) -> {
			synchronized (lockFor(identifier)) {
				if (store.containsKey(identifier)) {
					update(identifier, d -> {
						boolean changed = false;
						for (SampleOrigin o : origins) changed |= d.addOrigin(o);
						return changed;
					});
					appliedPendingOrigins.add(identifier);
				} else {
					pendingOrigins.put(identifier, new ArrayList<>(origins));
				}
			}
		});
	}

	/**
	 * Forgets, in the store, the pending origins that have been written into their records.
	 * Called once the store has been flushed, so those records are on disk.
	 */
	void releaseAppliedPendingOrigins() {
		if (store == null) return;

		for (String identifier : List.copyOf(appliedPendingOrigins)) {
			synchronized (lockFor(identifier)) {
				if (!pendingOrigins.containsKey(identifier)) store.removePendingOrigins(identifier);
				appliedPendingOrigins.remove(identifier);
			}
		}
	}

	/** Returns the lock serializing changes to the record of the given content. */
	private Object lockFor(String identifier) {
		return recordLocks[Math.floorMod(identifier.hashCode(), RECORD_LOCK_STRIPES)];
	}
}
