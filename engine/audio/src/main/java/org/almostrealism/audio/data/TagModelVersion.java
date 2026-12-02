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

package org.almostrealism.audio.data;

import java.util.Objects;

/**
 * Identifies the provenance of a tag set: the tagging model that produced it
 * and the version of the vocabulary its labels were drawn from.
 *
 * <p>Tags depend on both. A revision of the vocabulary alone (a new, renamed or
 * re-weighted label) invalidates tags exactly as a change of model does, so a
 * {@link WaveDetails} stores its {@link WaveTags} keyed by this pair rather
 * than by the model identifier alone.</p>
 *
 * <p>Both fields are serialized into a line-oriented validation marker, joined by
 * control-character separators (see {@code TagValidationKeys}), so neither may contain
 * a control character. A newline, carriage return or one of the separator characters
 * would break the marker's round-trip and provoke perpetual re-analysis or a key
 * collision. Leading or trailing whitespace is rejected for the same reason: the marker
 * reader trims each field, so a value such as {@code "v1 "} would be read back as
 * {@code "v1"} and never match, provoking perpetual re-analysis. Such values are
 * rejected here, at the API boundary, rather than being allowed to corrupt the marker.</p>
 *
 * @param modelIdentifier   the identifier of the tagging model
 * @param vocabularyVersion the version of the vocabulary the tags were drawn from
 * @see WaveTags
 */
public record TagModelVersion(String modelIdentifier, String vocabularyVersion) {

	/**
	 * Creates a key, rejecting a missing model identifier or vocabulary version, any
	 * control character in either, and any leading or trailing whitespace (so the pair
	 * round-trips through the trimmed, line-oriented validation marker unambiguously).
	 *
	 * @param modelIdentifier   the identifier of the tagging model
	 * @param vocabularyVersion the version of the vocabulary
	 * @throws NullPointerException     if either argument is {@code null}
	 * @throws IllegalArgumentException if either argument contains a control character
	 *                                  (any character below {@code U+0020}, including a
	 *                                  newline, carriage return or marker separator) or
	 *                                  has leading or trailing whitespace
	 */
	public TagModelVersion {
		requireMarkerSafe(modelIdentifier, "modelIdentifier");
		requireMarkerSafe(vocabularyVersion, "vocabularyVersion");
	}

	/**
	 * Rejects a {@code null} value, one containing a control character, or one with
	 * leading or trailing whitespace the marker reader's trim would not preserve.
	 *
	 * @param value the field value to validate
	 * @param field the field name, used in the exception message
	 * @throws NullPointerException     if {@code value} is {@code null}
	 * @throws IllegalArgumentException if {@code value} contains a character below
	 *                                  {@code U+0020} or has leading/trailing whitespace
	 */
	private static void requireMarkerSafe(String value, String field) {
		Objects.requireNonNull(value, field);
		for (int i = 0; i < value.length(); i++) {
			if (value.charAt(i) < ' ') {
				throw new IllegalArgumentException(field + " must not contain control characters"
						+ " (found U+" + String.format("%04X", (int) value.charAt(i)) + ")");
			}
		}
		if (!value.equals(value.trim())) {
			throw new IllegalArgumentException(field + " must not have leading or trailing whitespace");
		}
	}
}
