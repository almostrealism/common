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

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A pitch system: the single place that ties a persisted pitch-system number to
 * its {@link KeyPosition} type, its period, its chromatic {@link Scale}, its
 * default {@link KeyboardTuning} and its default {@link KeyNaming}.
 *
 * <p>This is what makes the musical-key model general rather than Western-only.
 * A {@link MusicalKey} names a tonic as a pitch class <em>within one period</em>
 * of a pitch system; the system knows how to turn that pitch class, at a chosen
 * octave, into a concrete {@link KeyPosition} ({@link #tonic(int, int)}), and a
 * {@link KeyboardTuning} turns that position into a frequency. Introducing a new
 * pitch system — a microtonal scale, a just-intonation scale, a non-12-tone
 * scale MIDI cannot express — is therefore a new {@code KeyPosition}
 * implementation, a new {@code KeyboardTuning} and a new {@code PitchSystem}
 * registered under a new persisted number: the key model, the proto, the
 * persistence and the display layer are all unchanged.</p>
 *
 * <h2>Persistence</h2>
 * <p>{@link #protoNumber()} is the stable integer a position or key is persisted
 * under (the {@code Audio.PitchSystem} enum number). The {@linkplain
 * #forNumber(int) registry} maps that number back to the system, so persistence
 * stays a number while the Java side stays open to new implementations,
 * including test fixtures and third-party systems.</p>
 *
 * @param <T> the concrete {@link KeyPosition} type of this system
 * @see WesternChromaticSystem
 * @see MusicalKey
 * @see KeyNaming
 */
public interface PitchSystem<T extends KeyPosition<T>> {
	/**
	 * Holds the registry of pitch systems keyed by {@link #protoNumber()}. The
	 * registry is open to new systems — a test fixture or a third-party system
	 * registers itself under an otherwise-unassigned number without editing any
	 * enum — but only through {@link PitchSystem#register(PitchSystem)}, so the
	 * stability checks that method applies cannot be bypassed. An interface field
	 * would be public and mutable, which is why the map lives here instead.
	 */
	final class Registry {
		/** The registered systems, keyed by persisted number. */
		private static final Map<Integer, PitchSystem<?>> SYSTEMS = new ConcurrentHashMap<>();

		/** Not instantiable. */
		private Registry() { }
	}

	/**
	 * Returns the number of distinct pitch classes in one period (one octave):
	 * 12 for the Western chromatic system.
	 *
	 * @return the period, in pitch classes
	 */
	int period();

	/**
	 * Returns the stable {@code Audio.PitchSystem} enum number this system is
	 * persisted under.
	 *
	 * @return the persisted number
	 */
	int protoNumber();

	/**
	 * Returns the full chromatic scale of this system — every representable
	 * position in order.
	 *
	 * @return the chromatic scale
	 */
	Scale<T> chromatic();

	/**
	 * Returns the default tuning that turns a position of this system into a
	 * frequency.
	 *
	 * @return the default {@link KeyboardTuning}
	 */
	KeyboardTuning defaultTuning();

	/**
	 * Returns the default naming convention for rendering a pitch class or a key
	 * of this system as a display string. Callers that want another convention
	 * (flats, solfège) supply their own at the display boundary.
	 *
	 * @return the default {@link KeyNaming}
	 */
	KeyNaming defaultNaming();

	/**
	 * Returns the scale shapes a chooser should offer for keys of this system,
	 * most common first. Empty by default, meaning the system names no common
	 * modes and a chooser offers only "mode unknown".
	 *
	 * @return the offered scale shapes, never {@code null}
	 */
	default List<ScaleShape> scaleShapes() {
		return List.of();
	}

	/**
	 * Returns the position at the given absolute, zero-based coordinate within
	 * this system's chromatic scale (the value of {@link KeyPosition#position()}).
	 *
	 * @param absolutePosition the absolute position
	 * @return the key position at that coordinate
	 * @throws RuntimeException if {@code absolutePosition} is outside the
	 *                          system's range
	 */
	T keyPosition(int absolutePosition);

	/**
	 * Resolves a tonic pitch class, at a chosen octave, to a concrete position.
	 * A key stores only a pitch class (it has no octave); this maps that pitch
	 * class to a real {@link KeyPosition} for rendering, applying the system's
	 * pitch-class origin.
	 *
	 * @param pitchClass the tonic pitch class, in {@code [0, period())}
	 * @param octave     the octave to render the tonic at
	 * @return the key position of the tonic at that octave
	 * @throws RuntimeException if the resulting position is outside the system's
	 *                          range
	 */
	T tonic(int pitchClass, int octave);

	/**
	 * Returns the pitch class of the position at the given absolute coordinate:
	 * the inverse of {@link #tonic(int, int)} with the octave discarded, applying
	 * the same pitch-class origin, so {@code pitchClass(tonic(c, o).position())}
	 * is {@code c} for every octave {@code o}.
	 *
	 * @param absolutePosition the absolute position (the value of
	 *                         {@link KeyPosition#position()})
	 * @return the pitch class, in {@code [0, period())}
	 */
	int pitchClass(int absolutePosition);

	/**
	 * Registers a pitch system under its {@link #protoNumber()}. Registering the
	 * same instance again is a harmless no-op, but registering a <em>different</em>
	 * system under a number already in use is rejected: the number is the stable
	 * identity that persisted positions and keys are decoded against, so silently
	 * replacing it would reinterpret every value already persisted under it.
	 *
	 * <p>Number 0 is {@code PITCH_SYSTEM_UNSPECIFIED}, the value an unset field
	 * reads as, and negative numbers are never written, so a system registered
	 * under either would turn data that names no system into a key. Both are
	 * rejected, as is a system whose {@link #period()} is not positive.</p>
	 *
	 * @param system the system to register
	 * @throws NullPointerException     if {@code system} is {@code null}
	 * @throws IllegalArgumentException if {@link #protoNumber()} or
	 *                                  {@link #period()} is not positive, or if a
	 *                                  different system is already registered
	 *                                  under the same {@link #protoNumber()}
	 */
	static void register(PitchSystem<?> system) {
		Objects.requireNonNull(system, "system");
		if (system.protoNumber() <= 0) {
			throw new IllegalArgumentException("Pitch system number " + system.protoNumber()
					+ " is reserved; a registered system needs a positive number");
		}

		if (system.period() <= 0) {
			throw new IllegalArgumentException("Pitch system period " + system.period() + " is not positive");
		}

		PitchSystem<?> existing = Registry.SYSTEMS.putIfAbsent(system.protoNumber(), system);
		if (existing != null && existing != system) {
			throw new IllegalArgumentException("A different pitch system is already registered under number "
					+ system.protoNumber() + " (" + existing + "); refusing to replace a stable mapping");
		}
	}

	/**
	 * Returns the pitch system registered under the given persisted number, or
	 * {@code null} when no system this build knows is registered under it. The
	 * built-in {@link WesternChromaticSystem} is always available.
	 *
	 * @param protoNumber the persisted {@code Audio.PitchSystem} number
	 * @return the pitch system, or {@code null} when unknown
	 */
	static PitchSystem<?> forNumber(int protoNumber) {
		WesternChromaticSystem.ensureRegistered();
		return Registry.SYSTEMS.get(protoNumber);
	}
}
