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
	 * Enharmonic equivalents share one value. Each constant carries the explicit
	 * number it is persisted under ({@code UNKNOWN} at zero), independent of its
	 * declaration order, so constants may be reordered and a new one inserted
	 * anywhere as long as it takes an unused number.
	 */
	public enum Tonic {
		/** The tonic is not specified. */
		UNKNOWN(0),
		/** C. */
		C(1),
		/** C sharp / D flat. */
		C_SHARP(2),
		/** D. */
		D(3),
		/** D sharp / E flat. */
		D_SHARP(4),
		/** E. */
		E(5),
		/** F. */
		F(6),
		/** F sharp / G flat. */
		F_SHARP(7),
		/** G. */
		G(8),
		/** G sharp / A flat. */
		G_SHARP(9),
		/** A. */
		A(10),
		/** A sharp / B flat. */
		A_SHARP(11),
		/** B. */
		B(12);

		/** The stable number this tonic is persisted under. */
		private final int number;

		/**
		 * Creates a tonic bound to its stable persisted number.
		 *
		 * @param number the persisted number
		 */
		Tonic(int number) {
			this.number = number;
		}

		/**
		 * Returns the stable number this tonic is persisted under.
		 *
		 * @return the persisted number
		 */
		public int getNumber() {
			return number;
		}

		/**
		 * Returns the tonic stored under the given persisted number.
		 *
		 * @param number the persisted number
		 * @return the tonic, or {@link #UNKNOWN} for a number this release does not recognise
		 */
		public static Tonic forNumber(int number) {
			for (Tonic tonic : values()) {
				if (tonic.number == number) return tonic;
			}
			return UNKNOWN;
		}
	}

	/**
	 * The mode of a key. Only major and minor today; as with {@link Tonic}, each
	 * constant carries the explicit number it is persisted under, so further modes
	 * can be added without disturbing existing data.
	 */
	public enum Mode {
		/** The mode is not specified. */
		UNKNOWN(0),
		/** Major. */
		MAJOR(1),
		/** Minor. */
		MINOR(2);

		/** The stable number this mode is persisted under. */
		private final int number;

		/**
		 * Creates a mode bound to its stable persisted number.
		 *
		 * @param number the persisted number
		 */
		Mode(int number) {
			this.number = number;
		}

		/**
		 * Returns the stable number this mode is persisted under.
		 *
		 * @return the persisted number
		 */
		public int getNumber() {
			return number;
		}

		/**
		 * Returns the mode stored under the given persisted number.
		 *
		 * @param number the persisted number
		 * @return the mode, or {@link #UNKNOWN} for a number this release does not recognise
		 */
		public static Mode forNumber(int number) {
			for (Mode mode : values()) {
				if (mode.number == number) return mode;
			}
			return UNKNOWN;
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
