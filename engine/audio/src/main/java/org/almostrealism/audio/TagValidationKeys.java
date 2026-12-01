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

import org.almostrealism.audio.data.TagModelVersion;
import org.almostrealism.audio.data.WaveDetailsFactory;
import org.almostrealism.audio.data.WaveTagProvider;

/**
 * Serializes an {@link org.almostrealism.audio.AudioLibrary}'s current feature model
 * and descriptive-tag version into the single string its {@link CompleteIdentifierSet}
 * tracks and its store's validated marker records. An item is complete, and a store
 * validated, only for a matching pair, so a change to either re-opens the completeness
 * scan. The fields are joined by control characters that cannot occur in a model
 * identifier or vocabulary version.
 */
final class TagValidationKeys {

	/** Separates a tag version's model identifier from its vocabulary version. */
	private static final String FIELD = "\u001f";

	/** Separates the feature model from the tag version in a combined key. */
	private static final String RECORD = "\u001e";

	/** Not instantiable: the type is a holder for static key helpers. */
	private TagValidationKeys() {}

	/**
	 * Returns the {@code (tagging model, vocabulary version)} key the factory's tag
	 * provider writes, or {@code null} if none is configured.
	 *
	 * @param factory the analysis factory
	 * @return the current tag version, or {@code null}
	 */
	static TagModelVersion currentTagVersion(WaveDetailsFactory factory) {
		WaveTagProvider provider = factory.getTagProvider();
		return provider == null ? null : provider.getTagVersion();
	}

	/** The factory's current tag version serialized, or {@code null} if none is configured. */
	static String currentTagVersionString(WaveDetailsFactory factory) {
		return tagVersionString(currentTagVersion(factory));
	}

	/**
	 * Serializes a tag version into its stable string form, or {@code null} if absent.
	 *
	 * @param version the tag version, or {@code null}
	 * @return the serialized version, or {@code null}
	 */
	static String tagVersionString(TagModelVersion version) {
		return version == null ? null
				: version.modelIdentifier() + FIELD + version.vocabularyVersion();
	}

	/**
	 * Combines the feature model and the serialized tag version into one key, or
	 * {@code null} when neither is present (leaving the completeness set unchecked
	 * exactly as a {@code null} model did before tags participated).
	 *
	 * @param modelId    the feature model, or {@code null}
	 * @param tagVersion the serialized tag version, or {@code null}
	 * @return the combined validation key, or {@code null} if both are absent
	 */
	static String validationKey(String modelId, String tagVersion) {
		if (modelId == null && tagVersion == null) return null;
		return (modelId == null ? "" : modelId) + (tagVersion == null ? "" : RECORD + tagVersion);
	}
}
