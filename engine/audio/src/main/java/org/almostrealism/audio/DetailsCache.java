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

import java.util.function.Consumer;

/**
 * The in-memory cache of an {@link AudioLibrary} with no store: a frequency-biased
 * {@link FrequencyCache} of identifier to {@link WaveDetails}, with every access (read, put,
 * eviction and iteration) made under one shared {@linkplain #lock() lock}.
 *
 * <p>{@link FrequencyCache} is not thread-safe, and the library reaches this cache from operations
 * on different identifiers, which hold different record locks, at the same time. The lock is held
 * only for the cache operation itself; loading a record that is not cached, or any other store
 * I/O, happens outside it.</p>
 */
final class DetailsCache {
	/** The cache, guarded by {@link #lock}. */
	private final FrequencyCache<String, WaveDetails> cache;

	/** Guards every access to {@link #cache}. */
	private final Object lock = new Object();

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
	 * Caches a record.
	 *
	 * @param identifier the record's identifier
	 * @param details    the record
	 */
	void put(String identifier, WaveDetails details) {
		// TODO(review): AudioLibrary.resolveDetails does get-then-load-then-put; two loads of one uncached id can cache different instances (consider a putIfAbsent returning the cached one)
		synchronized (lock) {
			cache.put(identifier, details);
		}
	}

	/**
	 * Evicts the record cached for an identifier, if any.
	 *
	 * @param identifier the record's identifier
	 */
	void evict(String identifier) {
		synchronized (lock) {
			cache.evict(identifier);
		}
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
}
