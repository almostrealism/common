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
 * The musical key of an audio sample: a tonic pitch class, a mode, and the
 * confidence of the estimate that produced it.
 *
 * <p>The tonic is a pitch class, not a key signature: a chroma-based estimate
 * yields a pitch class directly, and enharmonic spelling (C# versus Db) can be
 * derived from the mode when a display needs it. "No key known" — including
 * atonal or percussive material — is expressed by the <em>absence</em> of a
 * {@code MusicalKey} on the sample, never by a sentinel value.</p>
 *
 * <p>{@code confidence} has the documented range [0, 1] and is not enforced
 * here. A user correction leaves it {@code null}, because the override slot of
 * {@link WaveDetails#getKeyOverride()} already marks the value as user-set.</p>
 *
 * @param tonic      the tonic pitch class; {@link Tonic#UNKNOWN} when not known
 * @param mode       the mode; {@link Mode#UNKNOWN} when not known
 * @param confidence the estimator confidence, or {@code null} for a user correction
 */
public record MusicalKey(Tonic tonic, Mode mode, Double confidence) {

	/**
	 * The twelve pitch classes, plus {@link #UNKNOWN} for an unspecified tonic.
	 * Enharmonic equivalents share one value. The declaration order is the
	 * persisted encoding (the ordinal is the stored number, {@code UNKNOWN} at
	 * zero), so new constants are only ever appended.
	 */
	public enum Tonic {
		/** The tonic is not specified. */
		UNKNOWN,
		/** C. */
		C,
		/** C sharp / D flat. */
		C_SHARP,
		/** D. */
		D,
		/** D sharp / E flat. */
		D_SHARP,
		/** E. */
		E,
		/** F. */
		F,
		/** F sharp / G flat. */
		F_SHARP,
		/** G. */
		G,
		/** G sharp / A flat. */
		G_SHARP,
		/** A. */
		A,
		/** A sharp / B flat. */
		A_SHARP,
		/** B. */
		B;

		/**
		 * Returns the tonic stored under the given persisted number (its ordinal).
		 *
		 * @param number the persisted number
		 * @return the tonic, or {@link #UNKNOWN} for a number this release does not recognise
		 */
		public static Tonic forNumber(int number) {
			Tonic[] values = values();
			return number >= 0 && number < values.length ? values[number] : UNKNOWN;
		}
	}

	/**
	 * The mode of a key. Only major and minor today; further modes can be
	 * appended without disturbing existing data; as with {@link Tonic}, the
	 * ordinal is the persisted number.
	 */
	public enum Mode {
		/** The mode is not specified. */
		UNKNOWN,
		/** Major. */
		MAJOR,
		/** Minor. */
		MINOR;

		/**
		 * Returns the mode stored under the given persisted number (its ordinal).
		 *
		 * @param number the persisted number
		 * @return the mode, or {@link #UNKNOWN} for a number this release does not recognise
		 */
		public static Mode forNumber(int number) {
			Mode[] values = values();
			return number >= 0 && number < values.length ? values[number] : UNKNOWN;
		}
	}

	/**
	 * Creates a key, rejecting a missing tonic or mode (use {@code UNKNOWN}).
	 *
	 * @param tonic      the tonic pitch class
	 * @param mode       the mode
	 * @param confidence the estimator confidence, or {@code null}
	 * @throws NullPointerException if {@code tonic} or {@code mode} is {@code null}
	 */
	public MusicalKey {
		Objects.requireNonNull(tonic, "tonic");
		Objects.requireNonNull(mode, "mode");
	}

	/**
	 * Creates a user-set key, which carries no confidence.
	 *
	 * @param tonic the tonic a person assigned
	 * @param mode  the mode a person assigned
	 * @return the key
	 */
	public static MusicalKey userSet(Tonic tonic, Mode mode) {
		return new MusicalKey(tonic, mode, null);
	}
}
