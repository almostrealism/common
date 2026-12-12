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
 * The single canonical instrument/type label of an audio sample (for example
 * "kick" or "pad"), the label a person can correct.
 *
 * <p>This is a different concept from {@link WaveTags}: tags are a multi-label,
 * scored collection keyed by tagging model and vocabulary version, while an
 * instrument classification is one label. Both can exist on the same
 * {@link WaveDetails}.</p>
 *
 * <p>For a machine classification, {@code confidence} (documented range [0, 1],
 * not enforced) and {@code classifierIdentifier} describe the estimate. A user
 * correction leaves both {@code null}: the override slot of
 * {@link WaveDetails#getInstrumentOverride()} already marks the value as user-set.</p>
 *
 * @param label                the label, drawn from an open, application-defined vocabulary
 * @param confidence           the classifier confidence, or {@code null} for a user correction
 * @param classifierIdentifier the identifier of the producing model, or {@code null}
 *                             for a user correction
 */
public record InstrumentClassification(String label, Double confidence, String classifierIdentifier) {

	/**
	 * Creates a classification, rejecting only a missing label.
	 *
	 * @param label                the label
	 * @param confidence           the classifier confidence, or {@code null}
	 * @param classifierIdentifier the producing model's identifier, or {@code null}
	 * @throws NullPointerException if {@code label} is {@code null}
	 */
	public InstrumentClassification {
		Objects.requireNonNull(label, "label");
	}

	/**
	 * Creates a user-set classification, which carries no confidence or classifier.
	 *
	 * @param label the label a person assigned
	 * @return the classification
	 */
	public static InstrumentClassification userSet(String label) {
		return new InstrumentClassification(label, null, null);
	}
}
