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
import org.almostrealism.audio.data.WaveDetailsStore;

import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * The one place that decides who releases the native tensors of a library record that a
 * library-internal path read or computed and then did not hand on. Every such path in
 * {@link AudioLibrary} asks this class rather than deciding for itself.
 *
 * <h2>Who releases which record</h2>
 * <ul>
 *   <li><b>A store-backed library</b> ({@link WaveDetailsStore}) decodes a disposable snapshot
 *       for every read, and a write serialises the record rather than keeping the instance. So a
 *       record a library path read from the store, or an analysis job computed, belongs to that
 *       path alone. When the path does not hand it to a caller (a write that was rejected, an
 *       update that changed nothing) it is released here; a record that <em>is</em> handed on
 *       (returned by {@link AudioLibrary#updateIf} or by an analysis job) belongs to the caller.</li>
 *   <li><b>An in-memory library</b> keeps the record instances themselves in its cache and hands
 *       them out, so a record read from the cache or written to it is shared and is never
 *       released here. The only private record is one an analysis job created and never wrote,
 *       and even that is kept when the cache holds the same instance again (it was re-included).</li>
 *   <li><b>Raw audio of a job's record is never destroyed.</b> It is normally the provider's audio,
 *       shared through the provider's cache (which would otherwise hand out destroyed memory) or
 *       borrowed from another record's waveform. Only the frequency and feature tensors are
 *       destroyed; the audio reference is dropped, so audio synthesized for the job alone is
 *       reclaimed with the record while borrowed audio stays intact for its owner.</li>
 * </ul>
 */
final class RecordOwnership {
	/** The backing store, or {@code null} for an in-memory library. */
	private final WaveDetailsStore store;

	/** Reads the in-memory cache's current instance for an identifier, without loading it. */
	private final Function<String, WaveDetails> cached;

	/**
	 * Creates the ownership rule for one library.
	 *
	 * @param store  the library's backing store, or {@code null} when it keeps records in memory
	 * @param cached reads the instance the in-memory cache holds for an identifier, or {@code null}
	 */
	RecordOwnership(WaveDetailsStore store, Function<String, WaveDetails> cached) {
		this.store = store;
		this.cached = cached;
	}

	/**
	 * Releases a record a library path read and is finished with, without writing or returning it:
	 * a store snapshot is released whole, and an in-memory library's own instance is kept.
	 *
	 * @param read the record that was read; ignored when {@code null}
	 */
	void releaseRead(WaveDetails read) {
		if (read != null && store != null) read.releaseAllData();
	}

	/**
	 * Reads the record stored for an identifier without loading or activating it: a disposable
	 * snapshot from the store, which the reader owns, or the in-memory cache's own shared instance.
	 *
	 * @param identifier the record's identifier
	 * @return the stored record, or {@code null} when there is none
	 */
	WaveDetails readStored(String identifier) {
		return store == null ? cached.apply(identifier) : store.get(identifier);
	}

	/**
	 * Tests the record stored for an identifier, {@linkplain #releaseRead releasing} it afterwards.
	 *
	 * @param identifier the record's identifier
	 * @param test       the test applied to the stored record
	 * @return whether a record is stored and passes the test
	 */
	boolean testStored(String identifier, Predicate<WaveDetails> test) {
		WaveDetails stored = readStored(identifier);
		try {
			return stored != null && test.test(stored);
		} finally {
			releaseRead(stored);
		}
	}

	/**
	 * Runs an analysis job's re-analysis of a record it read from the library. When the analysis
	 * throws, the record is {@linkplain #abandon abandoned} before the failure propagates, so a store
	 * snapshot the job alone owns is released while a shared in-memory record is kept.
	 *
	 * @param read     the record the job read
	 * @param analysis re-analyses the record, returning the analysed record
	 * @return the analysed record
	 */
	WaveDetails reanalyse(WaveDetails read, UnaryOperator<WaveDetails> analysis) {
		boolean analysed = false;
		try {
			WaveDetails details = analysis.apply(read);
			analysed = true;
			return details;
		} finally {
			if (!analysed) abandon(read, false);
		}
	}

	/**
	 * Releases an analysis job's record that was not written (a removal rejected the write) and
	 * will not be returned, when the job alone owns it: always in a store-backed library, and in an
	 * in-memory library only when the job created it and the cache does not hold that instance.
	 *
	 * @param details the job's record; ignored when {@code null}
	 * @param created whether the job created the record, rather than reading it from the library or
	 *                having already written it there
	 */
	void abandon(WaveDetails details, boolean created) {
		if (details == null) return;
		if (store == null && (!created || cached.apply(details.getIdentifier()) == details)) return;

		details.releaseFreqData();
		details.releaseFeatureData();
		details.setData(null);
	}
}
