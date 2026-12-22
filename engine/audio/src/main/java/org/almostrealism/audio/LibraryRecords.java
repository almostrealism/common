/*
 * Copyright 2026 Michael Murray
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.almostrealism.audio;

import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.data.WaveDetailsFactory;
import org.almostrealism.audio.data.WaveDetailsStore;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * The stored records of one {@link AudioLibrary}: where each record is kept (a backing
 * {@link WaveDetailsStore}, or a bounded in-memory {@link DetailsCache} with an optional loader for
 * evicted entries), the completeness and persistence indexes kept in step with every write, and the
 * writes themselves, each made under its record's lock ({@link RecordWrites}) with
 * {@link RecordOwnership} deciding who releases a record a write rejected or did not need.
 *
 * <p>Every read, write and removal of a library record goes through this type, so the indexes
 * always describe the records actually stored. The library itself decides <em>what</em> to analyse
 * and when; this type decides how the result is stored.</p>
 */
final class LibraryRecords {
	/** The backing store, or {@code null} for an in-memory library. */
	private final WaveDetailsStore store;

	/**
	 * Frequency-biased cache of {@link WaveDetails} keyed by content identifier, safe to reach from
	 * operations on different records at once. Only a bounded number of entries are held in memory;
	 * evicted entries can be reloaded from protobuf via the {@link #detailsLoader}.
	 */
	private final DetailsCache detailsCache;

	/** The authoritative record of which items are complete for the current model. */
	private final CompleteIdentifierSet completeIdentifiers;

	/** Identifiers known to be persistent, read by {@link #removeUnreferenced}; concurrent, as different records' writes hold different locks. */
	private final Set<String> persistentIdentifiers = ConcurrentHashMap.newKeySet();

	/** The library's analysis factory: its completeness decision and current feature model. */
	private final WaveDetailsFactory factory;

	/** Told, under a record's lock, about each identifier {@link #publish} has just flagged persistent. */
	private final Consumer<String> persistenceMarked;

	/** Serialises per-record writes and tells record listeners about them. */
	private final RecordWrites writes = new RecordWrites();

	/** Decides who releases a record a write rejected or did not need ({@link RecordOwnership}). */
	private final RecordOwnership ownership;

	/** The library's {@link LibraryOrigins}, kept consistent with the records its analysis jobs write. */
	private final LibraryRecordChanges changes;

	/**
	 * Optional loader for restoring evicted {@link WaveDetails} from disk.
	 * When a requested identifier is not in the cache, this function is
	 * called to reload it from protobuf storage.
	 */
	private Function<String, WaveDetails> detailsLoader;

	/**
	 * Creates the record storage of one library, restoring the completeness index and any pending
	 * origins from the store when there is one.
	 *
	 * @param store               the backing store, or {@code null} to keep records in memory
	 * @param cacheCapacity       how many records the in-memory cache holds
	 * @param completeIdentifiers the library's completeness index, kept in step with every write
	 * @param factory             the library's analysis factory, deciding completeness and the current model
	 * @param persistenceMarked   told about each identifier {@link #publish} flags persistent
	 */
	LibraryRecords(WaveDetailsStore store, int cacheCapacity, CompleteIdentifierSet completeIdentifiers,
				   WaveDetailsFactory factory, Consumer<String> persistenceMarked) {
		this.store = store;
		this.detailsCache = new DetailsCache(cacheCapacity, 0.4);
		this.completeIdentifiers = completeIdentifiers;
		this.factory = factory;
		this.persistenceMarked = persistenceMarked;
		this.ownership = new RecordOwnership(store, detailsCache::get);
		this.changes = new LibraryRecordChanges(store, writes, this::updateIf, ownership::releaseRead);

		if (store != null) {
			completeIdentifiers.restore(store);
			changes.restorePendingOrigins();
		}
	}

	/** Returns the per-record write coordinator, for tests. */
	RecordWrites writes() { return writes; }

	/** Returns the library's origins, recorded under each record's lock. */
	LibraryOrigins origins() { return changes; }

	/**
	 * Adds a listener told about every record written ({@link RecordWrites#addListener}).
	 *
	 * @param listener the listener to add
	 */
	void addListener(Consumer<WaveDetails> listener) { writes.addListener(listener); }

	/**
	 * Removes a listener added with {@link #addListener}.
	 *
	 * @param listener the listener to remove
	 */
	void removeListener(Consumer<WaveDetails> listener) { writes.removeListener(listener); }

	/**
	 * Takes a write ticket before reading a record, so a removal made while an analysis runs drops
	 * its write ({@link RecordWrites#begin}). Every ticket is returned with {@link #endWrite}.
	 *
	 * @return the ticket
	 */
	long beginWrite() { return writes.begin(); }

	/**
	 * Returns a ticket taken with {@link #beginWrite}.
	 *
	 * @param ticket the ticket
	 */
	void endWrite(long ticket) { writes.end(ticket); }

	/**
	 * Reads the stored record for an identifier without activating or loading it
	 * ({@link RecordOwnership#readStored}).
	 *
	 * @param identifier the content identifier
	 * @return the stored record, or {@code null} when there is none
	 */
	WaveDetails readStored(String identifier) { return ownership.readStored(identifier); }

	/**
	 * Releases a record a library path read and did not hand on ({@link RecordOwnership#releaseRead}).
	 *
	 * @param read the record read, or {@code null}
	 */
	void releaseRead(WaveDetails read) { ownership.releaseRead(read); }

	/**
	 * Re-analyses a record an analysis job read, abandoning it when the analysis throws
	 * ({@link RecordOwnership#reanalyse}).
	 *
	 * @param read     the record read
	 * @param analysis the reanalysis
	 * @return the reanalysed record
	 */
	WaveDetails reanalyse(WaveDetails read, UnaryOperator<WaveDetails> analysis) {
		return ownership.reanalyse(read, analysis);
	}

	/**
	 * Applies {@code action} to every record currently held in the in-memory cache.
	 *
	 * @param action the action to apply
	 */
	void forEachCached(Consumer<WaveDetails> action) { detailsCache.forEach(action); }

	/**
	 * Releases the pending origins already applied to their records, flushing the backing store
	 * when there is one ({@link LibraryRecordChanges#releaseAppliedPendingOrigins}).
	 */
	void releaseAppliedPendingOrigins() {
		changes.releaseAppliedPendingOrigins(() -> {
			if (store != null) store.flush();
		});
	}

	/**
	 * Sets the loader used to restore evicted records from disk.
	 *
	 * @param detailsLoader function that loads a record by identifier, or {@code null} to disable
	 */
	void setDetailsLoader(Function<String, WaveDetails> detailsLoader) {
		this.detailsLoader = detailsLoader;
	}

	/** Returns an unmodifiable view of the identifiers known to be persistent. */
	Set<String> persistentIdentifiers() {
		return Collections.unmodifiableSet(persistentIdentifiers);
	}

	/**
	 * Retrieves a record by identifier. When a
	 * {@link WaveDetailsStore} is configured, it is the primary source.
	 * Otherwise, checks the in-memory cache and falls back to the
	 * {@link #detailsLoader} if set ({@link DetailsCache#resolve}): a record
	 * cached or removed while the load ran wins over the loaded copy, which
	 * is then {@linkplain RecordOwnership#abandon abandoned}.
	 *
	 * @param identifier the content identifier
	 * @return the activated record, or {@code null} when there is none
	 */
	WaveDetails resolve(String identifier) {
		if (store != null) {
			return activate(store.get(identifier));
		}

		WaveDetails details = detailsCache.resolve(identifier, detailsLoader,
				loaded -> ownership.abandon(loaded, true));
		return details == null ? null : activate(details);
	}

	/**
	 * Marks the given details' active model as the current provider's model, so
	 * the no-argument feature accessors read that model's features. A no-op when
	 * no provider is configured or the details are {@code null}.
	 */
	private WaveDetails activate(WaveDetails details) {
		String id = factory.currentModelIdentifier();
		if (details != null && id != null) details.setActiveModelIdentifier(id);
		return details;
	}

	/**
	 * {@link AudioLibrary#updateIf}: writes (and notifies) only when {@code change} returns {@code true}.
	 *
	 * @param identifier the content identifier of the record to change
	 * @param change     the change to apply; returns whether it changed the record
	 * @return the written record, or {@code null} when there is no record or no change
	 */
	WaveDetails updateIf(String identifier, Predicate<WaveDetails> change) {
		return writes.update(identifier, this::resolve, change, this::store, ownership::releaseRead);
	}

	/**
	 * Re-persists a record under its lock ({@link AudioLibrary#persist}).
	 *
	 * @param details the record to persist
	 */
	void write(WaveDetails details) { writes.write(details, this::store); }

	/**
	 * Stores an already-computed record migrated from a legacy format: written with its embedding
	 * when store-backed ({@link #write}), otherwise {@linkplain #include included} in the cache.
	 *
	 * @param details the migrated record
	 */
	void migrate(WaveDetails details) {
		if (store != null) {
			write(details);
			// Skip include(d) when store != null: include() would re-write
			// the id to the store without an embedding, removing it from the
			// HNSW index (ProtobufDiskStore behaviour).
		} else {
			include(details);
		}
	}

	/**
	 * Writes a job's record ({@link RecordWrites#writeAnalysed}) with any origin pending for
	 * its content, {@link RecordOwnership#abandon abandoning} it unless written.
	 *
	 * @param details    the analysed record
	 * @param ticket     the ticket the job took before reading
	 * @param persistent whether the job was asked for a persistent record
	 * @param created    whether the job created the record rather than reading it
	 * @return whether the record was written
	 */
	boolean writeAnalysed(WaveDetails details, long ticket, boolean persistent, boolean created) {
		return writes.writeAnalysed(details, ticket, ownership::readStored, ownership::releaseRead,
				d -> {
					if (persistent) d.setPersistent(true);
					changes.writeWithPendingOrigins(d, this::store);
				},
				d -> ownership.abandon(d, created));
	}

	/**
	 * Replaces a record wholesale ({@link AudioLibrary#include}), starting a new record history
	 * ({@link RecordWrites#replace}).
	 *
	 * @param details the record to add
	 */
	void include(WaveDetails details) {
		writes.replace(details, ownership::readStored, ownership::releaseRead, d -> {
			indexed(d, () -> {
				if (store != null) store.put(d.getIdentifier(), d);
				else detailsCache.put(d.getIdentifier(), d);
			});
			indexPersistence(d);
		});
	}

	/**
	 * Removes a record and its index entries under its lock ({@link AudioLibrary#remove}).
	 *
	 * @param identifier the content identifier to remove
	 */
	void remove(String identifier) {
		writes.remove(identifier, id -> {
			if (store != null) store.delete(id);
			detailsCache.evict(id);
			completeIdentifiers.remove(id);
			persistentIdentifiers.remove(id);
		});
	}

	/**
	 * Returns the stored complete record for an identifier, first marking or re-indexing its
	 * persistence under the record's lock when needed ({@link #publish}). A record removed before
	 * that lock was taken is released and {@code null} returned, so the caller analyses it again.
	 *
	 * @param identifier the content identifier
	 * @param persistent whether the caller asked for a persistent record
	 * @return the record, or {@code null} when there is none
	 */
	WaveDetails readPublished(String identifier, boolean persistent) {
		WaveDetails existing = resolve(identifier);
		if (existing == null) return null;

		// Flag only a store snapshot here: a shared in-memory record is flagged under its lock
		boolean index = (persistent && !existing.isPersistent()) || (existing.isPersistent() && !persistentIdentifiers.contains(identifier));
		if (!index || publish(identifier, persistent)) {
			if (persistent && store != null) existing.setPersistent(true);
			return existing;
		}

		ownership.releaseRead(existing);
		return null;
	}

	/**
	 * Indexes a complete record no job wrote, under its lock (which {@link #removeUnreferenced}'s removal holds), from
	 * the current record; writes a persistence asked for. Returns whether a record was stored when the lock was taken.
	 *
	 * @param identifier the content identifier
	 * @param persistent whether to flag the record persistent
	 * @return whether a record was stored
	 */
	boolean publish(String identifier, boolean persistent) {
		boolean[] found = { false };
		ownership.releaseRead(updateIf(identifier, current -> {
			found[0] = true;
			if (persistent && !current.isPersistent()) {
				current.setPersistent(true);
				persistenceMarked.accept(identifier);
				return true;
			}
			if (factory.isComplete(current)) completeIdentifiers.add(identifier);
			indexPersistence(current);
			return false;
		}));
		return found[0];
	}

	/**
	 * Removes every complete record that is neither persistent, nor among {@code activeIds}, nor
	 * protected by {@code preserve}. Each removal is a {@link RecordWrites#removeIf}, so an analysis
	 * already running for it does not put it back. Persistence is checked again under the record's
	 * lock, so a record made persistent after the scan is neither evicted nor tombstoned.
	 *
	 * @param activeIds identifiers of the files currently in the library tree
	 * @param preserve  optional predicate protecting identifiers regardless of file association
	 */
	void removeUnreferenced(Set<String> activeIds, Predicate<String> preserve) {
		// Uses the persistentIdentifiers set to avoid loading evicted entries from disk just to check persistence.
		List<String> toRemove = new ArrayList<>(completeIdentifiers).stream()
				.filter(id -> !persistentIdentifiers.contains(id))
				.filter(id -> !activeIds.contains(id))
				.filter(id -> preserve == null || !preserve.test(id))
				.toList();

		// Every add to persistentIdentifiers (store, include, publish) holds this same lock
		toRemove.forEach(id -> writes.removeIf(id, removed -> {
			if (persistentIdentifiers.contains(removed)) return false;
			completeIdentifiers.remove(removed);
			detailsCache.evict(removed);
			return true;
		}));
	}

	/** The write behind {@link #write}, {@link #updateIf} and analysis writes, made under the record's lock. */
	private void store(WaveDetails details) {
		indexed(details, () -> {
			if (store == null) detailsCache.put(details.getIdentifier(), details);
			else store.putWithEmbedding(details.getIdentifier(), details, factory.currentModelIdentifier());
		});
		indexPersistence(details);
	}

	/** Keeps {@link #persistentIdentifiers} in step with a record's flag, which a write may clear. */
	private void indexPersistence(WaveDetails details) {
		if (details.isPersistent()) persistentIdentifiers.add(details.getIdentifier());
		else persistentIdentifiers.remove(details.getIdentifier());
	}

	/**
	 * Runs {@code put}, keeping the completeness index in step: an incomplete record leaves the
	 * complete set before it is written (so it is recomputed rather than trusted) and a complete
	 * one joins it after (so a correction that completes a record makes it visible at once). A failed
	 * {@code put} leaves the index matching the record still stored ({@link CompleteIdentifierSet#write}).
	 */
	private void indexed(WaveDetails details, Runnable put) {
		String id = details.getIdentifier();
		completeIdentifiers.write(id, factory.isComplete(details), put, () -> ownership.testStored(id, factory::isComplete));
	}
}
