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

/**
 * The tempo of an audio sample in beats per minute, with the confidence of the
 * estimate that produced it.
 *
 * <p>BPM is a {@code double} because estimates are fractional. Half/double-tempo
 * (octave) errors are the estimator's concern; this records the final figure.
 * {@code confidence} has the documented range [0, 1] and is not enforced here.
 * A user correction leaves it {@code null}, because the override slot of
 * {@link WaveDetails#getTempoOverride()} already marks the value as user-set.</p>
 *
 * @param bpm        the tempo in beats per minute
 * @param confidence the estimator confidence, or {@code null} for a user correction
 */
public record Tempo(double bpm, Double confidence) {

	/**
	 * Creates a user-set tempo, which carries no confidence.
	 *
	 * @param bpm the tempo a person assigned, in beats per minute
	 * @return the tempo
	 */
	public static Tempo userSet(double bpm) {
		return new Tempo(bpm, null);
	}
}
