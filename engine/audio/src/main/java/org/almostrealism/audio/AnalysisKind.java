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

import java.util.EnumSet;
import java.util.Set;
import java.util.function.Function;

/**
 * The kinds of versioned analysis an {@link AudioLibrary} tracks for its stored
 * records. Each kind has its own version; when the version a library is
 * configured with differs from the one its store was last validated against,
 * that kind is stale and the records are analysed again for it
 * ({@link AudioLibrary#staleAnalysisKinds()}).
 *
 * <p>The declaration order is the order of the values in
 * {@link org.almostrealism.audio.data.WaveDetailsStore#getValidatedAnalysisVersions()},
 * so that array is indexed by {@link #ordinal()} in one place only.</p>
 */
public enum AnalysisKind {
	/** The feature model whose features the records hold. */
	FEATURES,

	/** The descriptive tagging model and vocabulary version. */
	TAGS,

	/** The key estimator version. */
	KEY,

	/** The tempo estimator version. */
	TEMPO;

	/**
	 * Returns the kinds whose current version is configured and differs from the validated one.
	 *
	 * @param validated the validated versions, indexed by {@link #ordinal()}
	 * @param current   the configured version of each kind, or {@code null} when not configured
	 * @return the stale kinds
	 */
	public static Set<AnalysisKind> stale(String[] validated, Function<AnalysisKind, String> current) {
		Set<AnalysisKind> stale = EnumSet.noneOf(AnalysisKind.class);
		for (AnalysisKind kind : values()) {
			String version = current.apply(kind);
			if (version != null && !version.equals(validated[kind.ordinal()])) stale.add(kind);
		}
		return stale;
	}
}
