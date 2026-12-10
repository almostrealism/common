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
public final class TagValidationKeys {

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
	public static TagModelVersion currentTagVersion(WaveDetailsFactory factory) {
		WaveTagProvider provider = factory.getTagProvider();
		return provider == null ? null : provider.getTagVersion();
	}

	/** The factory's current tag version serialized, or {@code null} if none is configured. */
	public static String currentTagVersionString(WaveDetailsFactory factory) {
		return tagVersionString(currentTagVersion(factory));
	}

	/**
	 * Serializes a tag version into its stable string form, or {@code null} if absent.
	 * This is the single path that writes a version into the line-oriented marker, so it
	 * is where the fields are required to be free of control characters: a newline,
	 * carriage return or one of the {@link #FIELD}/{@link #RECORD} separators would break
	 * the marker's line structure or make its model/vocabulary boundary ambiguous, and so
	 * provoke perpetual re-analysis or a key collision. {@link TagModelVersion} itself
	 * stays lenient so already-persisted provenance decodes; the constraint lives here,
	 * at the serialization boundary that actually requires it.
	 *
	 * @param version the tag version, or {@code null}
	 * @return the serialized version, or {@code null}
	 * @throws IllegalArgumentException if either field contains a character below
	 *                                  {@code U+0020}
	 */
	public static String tagVersionString(TagModelVersion version) {
		if (version == null) return null;
		requireMarkerSafe(version.modelIdentifier(), "modelIdentifier");
		requireMarkerSafe(version.vocabularyVersion(), "vocabularyVersion");
		return version.modelIdentifier() + FIELD + version.vocabularyVersion();
	}

	/**
	 * Rejects a field that carries a control character, so the serialized version
	 * round-trips through the line-oriented marker unambiguously.
	 *
	 * @param value the field value to validate
	 * @param field the field name, used in the exception message
	 * @throws IllegalArgumentException if {@code value} contains a character below
	 *                                  {@code U+0020} (including a newline, carriage
	 *                                  return or marker separator)
	 */
	private static void requireMarkerSafe(String value, String field) {
		for (int i = 0; i < value.length(); i++) {
			if (value.charAt(i) < ' ') {
				throw new IllegalArgumentException(field + " must not contain control characters"
						+ " (found U+" + String.format("%04X", (int) value.charAt(i)) + ")");
			}
		}
	}

	/**
	 * Combines the feature model and the serialized tag version into one key, or
	 * {@code null} when neither is present (leaving the completeness set unchecked
	 * exactly as a {@code null} model did before tags participated).
	 *
	 * <p>The feature model identifier comes from an external provider and is not
	 * constrained to exclude the separator characters, so the model is length-prefixed
	 * rather than merely concatenated: {@code <modelLength><RECORD><model><tagVersion>}.
	 * The decimal length fixes the model/tag-version boundary exactly, so the encoding is
	 * injective and a model identifier that happened to contain {@link #RECORD} or
	 * {@link #FIELD} can never alias a different {@code (model, tagVersion)} pair. The key
	 * is only ever compared for equality within one run, never persisted or decoded.</p>
	 *
	 * @param modelId    the feature model, or {@code null}
	 * @param tagVersion the serialized tag version, or {@code null}
	 * @return the combined validation key, or {@code null} if both are absent
	 */
	public static String validationKey(String modelId, String tagVersion) {
		if (modelId == null && tagVersion == null) return null;
		String model = modelId == null ? "" : modelId;
		return model.length() + RECORD + model + (tagVersion == null ? "" : tagVersion);
	}

	/**
	 * Extends the {@code (feature model, tag version)} key with the key- and tempo-estimator
	 * versions, so that a change to either estimator re-opens the completeness scan exactly as a
	 * feature-model or tag-version change does. When neither estimator version is present the result
	 * is byte-identical to {@link #validationKey(String, String)}, so a library with no estimators
	 * (or one validated before estimators existed) keeps its previous key and is not rescanned
	 * spuriously.
	 *
	 * <p>The estimator versions follow the base key after a {@link #RECORD} separator and are joined
	 * by a {@link #FIELD} separator. {@link org.almostrealism.audio.analysis.KeyEstimator#getVersion()
	 * estimator versions} are short controlled identifiers with no separator characters, and the base
	 * key length-prefixes the feature model, so the four fields cannot alias a different combination.
	 * The key is only ever compared for equality within one run.</p>
	 *
	 * @param modelId       the feature model, or {@code null}
	 * @param tagVersion    the serialized tag version, or {@code null}
	 * @param keyVersion    the key-estimator version, or {@code null} when key estimation is off
	 * @param tempoVersion  the tempo-estimator version, or {@code null} when tempo estimation is off
	 * @return the combined validation key, or {@code null} if every field is absent
	 */
	public static String validationKey(String modelId, String tagVersion,
									   String keyVersion, String tempoVersion) {
		String base = validationKey(modelId, tagVersion);
		if (keyVersion == null && tempoVersion == null) return base;
		return (base == null ? "" : base) + RECORD
				+ (keyVersion == null ? "" : keyVersion) + FIELD
				+ (tempoVersion == null ? "" : tempoVersion);
	}
}
