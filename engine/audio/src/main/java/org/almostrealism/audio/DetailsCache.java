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

import io.almostrealism.util.FrequencyCache;
import org.almostrealism.audio.data.WaveDetails;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * The in-memory cache of an {@link AudioLibrary} with no store: a frequency-biased
 * {@link FrequencyCache} of identifier to {@link WaveDetails}, with every access (read, put,
 * eviction and iteration) made under one shared {@linkplain #lock() lock}.
 *
 * <p>{@link FrequencyCache} is not thread-safe, and the library reaches this cache from operations
 * on different identifiers, which hold different record locks, at the same time. The lock is held
 * only for the cache operation itself; loading a record that is not cached, or any other store
 * I/O, happens outside it.</p>
 *
 * <p>A load that runs outside the lock is registered as {@linkplain Load in flight} for its
 * identifier while it runs. A {@link #put} or {@link #evict} of that identifier made meanwhile is
 * recorded on every load in flight for it, and decides what the load returns when it finishes
 * ({@link #resolve}): a record cached in the meantime wins over the loaded copy, and a record
 * removed in the meantime is not brought back.</p>
 */
final class DetailsCache {
	/** The cache, guarded by {@link #lock}. */
	private final FrequencyCache<String, WaveDetails> cache;

	/** Guards every access to {@link #cache} and {@link #loading}. */
	private final Object lock = new Object();

	/** The loads in flight for each identifier, guarded by {@link #lock}. */
	private final Map<String, List<Load>> loading = new HashMap<>();

	/**
	 * Creates a cache.
	 *
	 * @param capacity      the maximum number of records held
	 * @param frequencyBias the weight given to access frequency over recency when evicting
	 */
	DetailsCache(int capacity, double frequencyBias) {
		cache = new FrequencyCache<>(capacity, frequencyBias);
	}

	/**
	 * Returns the cached record for an identifier, without loading it.
	 *
	 * @param identifier the record's identifier
	 * @return the record, or {@code null} when it is not cached
	 */
	WaveDetails get(String identifier) {
		synchronized (lock) {
			return cache.get(identifier);
		}
	}

	/**
	 * Returns the cached record for an identifier, loading and caching it when it is not cached.
	 * The load runs outside the lock; when it finishes, under the lock:
	 * <ul>
	 *   <li>a record cached for the identifier (by another load or a {@link #put}) is returned
	 *       instead of the loaded copy, so concurrent misses return one instance and a late load
	 *       does not overwrite a record written meanwhile;</li>
	 *   <li>when the identifier was {@linkplain #evict evicted} after the load began, and nothing
	 *       was cached for it since, {@code null} is returned and nothing is cached, so a load in
	 *       flight does not restore a removed record;</li>
	 *   <li>otherwise the loaded copy is cached and returned.</li>
	 * </ul>
	 * A loaded copy that is not returned is handed to {@code discard} (after the lock is released),
	 * whose owner decides whether to release it.
	 *
	 * @param identifier the record's identifier
	 * @param loader     loads a record that is not cached, or {@code null} to only read the cache
	 * @param discard    receives a loaded copy that was not returned
	 * @return the record, or {@code null} when it is neither cached nor loadable
	 */
	WaveDetails resolve(String identifier, Function<String, WaveDetails> loader,
						Consumer<WaveDetails> discard) {
		Load load;
		synchronized (lock) {
			WaveDetails cached = cache.get(identifier);
			if (cached != null || loader == null) return cached;
			load = new Load();
			loading.computeIfAbsent(identifier, id -> new ArrayList<>()).add(load);
		}

		WaveDetails loaded = null;
		WaveDetails resolved;
		try {
			loaded = loader.apply(identifier);
		} finally {
			resolved = complete(identifier, load, loaded);
		}

		if (loaded != null && loaded != resolved) discard.accept(loaded);
		return resolved;
	}

	/**
	 * Ends a load in flight and decides, under the lock, what it returns ({@link #resolve}).
	 *
	 * @param identifier the record's identifier
	 * @param load       the load
	 * @param loaded     the loaded record, or {@code null} when none was loaded
	 * @return the record to return, or {@code null}
	 */
	private WaveDetails complete(String identifier, Load load, WaveDetails loaded) {
		synchronized (lock) {
			List<Load> loads = loading.get(identifier);
			loads.remove(load);
			if (loads.isEmpty()) loading.remove(identifier);

			WaveDetails cached = cache.get(identifier);
			if (cached != null) return cached;
			if (load.removed) return null;
			if (load.written != null) return load.written;
			if (loaded != null) cache.put(identifier, loaded);
			return loaded;
		}
	}

	/**
	 * Caches a record. Loads in flight for the identifier return it rather than their own copy.
	 *
	 * @param identifier the record's identifier
	 * @param details    the record
	 */
	void put(String identifier, WaveDetails details) {
		synchronized (lock) {
			cache.put(identifier, details);
			inFlight(identifier, load -> {
				load.written = details;
				load.removed = false;
			});
		}
	}

	/**
	 * Evicts the record cached for an identifier, if any. Loads in flight for the identifier do not
	 * cache or return what they load.
	 *
	 * @param identifier the record's identifier
	 */
	void evict(String identifier) {
		synchronized (lock) {
			cache.evict(identifier);
			inFlight(identifier, load -> {
				load.written = null;
				load.removed = true;
			});
		}
	}

	/** Applies {@code action} to every load in flight for an identifier; the lock must be held. */
	private void inFlight(String identifier, Consumer<Load> action) {
		List<Load> loads = loading.get(identifier);
		if (loads != null) loads.forEach(action);
	}

	/**
	 * Hands every cached record to {@code action}, with the lock held; the action must be quick
	 * and must not wait on another thread that uses this cache.
	 *
	 * @param action receives each cached record
	 */
	void forEach(Consumer<WaveDetails> action) {
		synchronized (lock) {
			cache.forEach((identifier, details) -> action.accept(details));
		}
	}

	/**
	 * Returns the lock every access holds; for tests of its use.
	 *
	 * @return the lock
	 */
	Object lock() { return lock; }

	/**
	 * A load in flight for one identifier, recording the last {@link #put} or {@link #evict} of
	 * that identifier made since it began. Guarded by {@link #lock}.
	 */
	private static final class Load {
		/** The record last cached since the load began, unless it was evicted after. */
		private WaveDetails written;

		/** Whether the identifier was evicted since the load began, and not cached again after. */
		private boolean removed;
	}
}
