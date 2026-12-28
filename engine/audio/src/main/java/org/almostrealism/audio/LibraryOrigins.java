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

import org.almostrealism.audio.data.FileWaveDataProvider;
import org.almostrealism.audio.data.SampleOrigin;

import java.io.File;
import java.util.List;

/**
 * Where an {@link AudioLibrary} records the places its content came from (a store, a pack, a
 * source link), on the records of that content ({@link AudioLibrary#getOrigins()}).
 *
 * <p>An origin recorded for content that already has a record is added to that record. An
 * origin recorded for content that has no record yet (a file just copied into the library and
 * not yet analysed) is held <em>pending</em> and written into the record when analysis first
 * creates it. When the library's store
 * {@link org.almostrealism.audio.data.WaveDetailsStore#persistsPendingOrigins() persists
 * pending origins}, an origin is durable as soon as {@link #record} returns.</p>
 */
public interface LibraryOrigins {
	/**
	 * Records where the given content came from. If it has a record, the origin is added to
	 * it (an equal origin already present adds nothing); if it has none yet, the origin is held
	 * pending until analysis creates the record.
	 *
	 * <p>When this returns the origin is durable, provided the store persists pending origins:
	 * a caller may delete the only other copy of the origin (an import's sidecar, say) as soon
	 * as this returns. Without such a store, a pending origin is applied only if the record is
	 * created in this session.</p>
	 *
	 * @param identifier the content identifier the origin belongs to
	 * @param origin     where the content came from; {@code null} records nothing
	 * @return {@code true} if an origin was added or became pending, {@code false} if it was
	 *         already recorded or nothing was given
	 */
	boolean record(String identifier, SampleOrigin origin);

	/**
	 * Records where the content of a file came from, typically the library's own copy of an
	 * imported file, so the library record of that content carries it; see
	 * {@link #record(String, SampleOrigin)}.
	 *
	 * @param file   the file whose content the origin belongs to
	 * @param origin where the content came from; {@code null} records nothing
	 * @return {@code true} if an origin was added or became pending, {@code false} if it was
	 *         already recorded or nothing was given
	 */
	default boolean record(File file, SampleOrigin origin) {
		if (file == null || origin == null) return false;
		return record(new FileWaveDataProvider(file).getIdentifier(), origin);
	}

	/**
	 * Returns the origins recorded for content that has no record yet.
	 *
	 * @param identifier the content identifier
	 * @return the pending origins, in the order recorded; empty when none
	 */
	List<SampleOrigin> pending(String identifier);
}
