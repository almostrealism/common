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

package org.almostrealism.audio.tone;

/**
 * A naming convention that turns a pitch class or a whole {@link MusicalKey}
 * into a display string.
 *
 * <p>Naming is a separate, pluggable layer over pitch-class identity: a key
 * stores a pitch class, never a name, and enharmonic spelling (C♯ versus D♭) is
 * a naming choice made at the display boundary, not part of identity. The
 * {@link PitchSystem} provides a {@linkplain PitchSystem#defaultNaming() default
 * convention}; a caller that wants another (flats, or a non-letter convention
 * such as solfège) supplies it where the human-readable string is produced.</p>
 *
 * @see WesternKeyNaming
 * @see PitchSystem#defaultNaming()
 */
public interface KeyNaming {
	/**
	 * Returns the display name of a single pitch class within a pitch system —
	 * e.g. {@code "C"}, {@code "F#"}.
	 *
	 * @param system     the pitch system the pitch class belongs to
	 * @param pitchClass the zero-based pitch class, in {@code [0, period())}
	 * @return the display name of the pitch class
	 */
	String noteName(PitchSystem<?> system, int pitchClass);

	/**
	 * Returns the display name of a whole key — its tonic spelled as a pitch
	 * class, followed by its mode when the scale carries an advisory name (e.g.
	 * {@code "F# minor"}).
	 *
	 * @param key the key to name
	 * @return the display name of the key
	 */
	String name(MusicalKey key);

	/**
	 * Returns a compact display name for a key, for places with little room (a
	 * narrow column). Defaults to {@link #name(MusicalKey)}; a naming with a
	 * conventional abbreviation overrides it.
	 *
	 * @param key the key to name
	 * @return the compact display name of the key
	 */
	default String shortName(MusicalKey key) {
		return name(key);
	}
}
