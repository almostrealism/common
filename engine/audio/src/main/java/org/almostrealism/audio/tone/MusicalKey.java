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

import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.stream.IntStream;

/**
 * A musical key: a tonic pitch class within a {@link PitchSystem}, a scale shape
 * (its mode), and the confidence of the estimate that produced it.
 *
 * <p>This is the general representation that replaces a Western-only tonic/mode
 * enum pair. As a record, its value identity is all four components —
 * {@code (system, tonicClass, scaleShape, confidence)} — so a re-estimate of the
 * same pitch at a different confidence is a distinct key. The first three carry
 * the design properties:</p>
 * <ul>
 *   <li><b>octave-free</b> — the tonic is a pitch class in {@code [0, period())},
 *       not an absolute position, because a key has no octave (C major an octave
 *       up is the same key);</li>
 *   <li><b>spelling-free</b> — the tonic is a number, not a letter; C♯ versus D♭
 *       is a display choice applied by a {@link KeyNaming}, never stored;</li>
 *   <li><b>mode as a shape</b> — the mode is a {@link ScaleShape} (an interval
 *       pattern), so major and minor are two Western shapes and any further mode
 *       or non-12-tone scale slots in with no change here.</li>
 * </ul>
 *
 * <p>The key never computes frequencies itself. To sound it, resolve the tonic
 * (and, for a scale, each scale note) to a {@link KeyPosition} through the
 * system and hand that to the system's {@link KeyboardTuning} — see
 * {@link #tonicKeyPosition(int)} and {@link #scale(int)}. "No key known" —
 * including atonal or percussive material — is the <em>absence</em> of a
 * {@code MusicalKey}, never a sentinel.</p>
 *
 * @param system     the pitch system the tonic is expressed in
 * @param tonicClass the tonic pitch class, in {@code [0, system.period())}
 * @param scaleShape the mode as a scale shape, or {@code null} when unknown
 * @param confidence the estimator confidence, or {@code null} for a user correction
 */
public record MusicalKey(PitchSystem<?> system, int tonicClass, ScaleShape scaleShape, Double confidence) {

	/**
	 * The natural order of keys for listing them: by pitch system (its
	 * {@link PitchSystem#protoNumber()}), then tonic class, then scale shape by
	 * interval pattern, with an unknown scale shape first. Confidence is ignored,
	 * so two estimates of one key compare as equal; this order is therefore not
	 * consistent with {@link #equals(Object)}, and {@link #withoutConfidence()} is
	 * the value to collect keys by before sorting them.
	 */
	public static final Comparator<MusicalKey> ORDER = Comparator
			.comparingInt((MusicalKey k) -> k.system().protoNumber())
			.thenComparingInt(MusicalKey::tonicClass)
			.thenComparing(MusicalKey::scaleShape, Comparator.nullsFirst(
					(ScaleShape a, ScaleShape b) -> Arrays.compare(a.intervals(), b.intervals())));

	/**
	 * Creates a key, rejecting a missing system or an out-of-range tonic class.
	 *
	 * @throws NullPointerException     if {@code system} is {@code null}
	 * @throws IllegalArgumentException if {@code tonicClass} is outside
	 *                                  {@code [0, system.period())}
	 */
	public MusicalKey {
		Objects.requireNonNull(system, "system");
		if (tonicClass < 0 || tonicClass >= system.period()) {
			throw new IllegalArgumentException(
					"tonicClass " + tonicClass + " is outside [0, " + system.period() + ")");
		}
	}

	/**
	 * Resolves the tonic to a concrete {@link KeyPosition} at the given octave,
	 * for rendering. The octave is supplied by the caller because a key carries
	 * none of its own.
	 *
	 * @param octave the octave to render the tonic at
	 * @return the tonic's key position
	 */
	public KeyPosition<?> tonicKeyPosition(int octave) {
		return system.tonic(tonicClass, octave);
	}

	/**
	 * Reconstructs this key's {@link Scale}, spanning a single octave, with its
	 * tonic rendered at the given octave: the scale shape walked from that tonic
	 * through the system's positions. The {@code octave} selects where the tonic
	 * sounds (the system's octave convention — scientific pitch for the Western
	 * system); it is not a count of octave spans. Returns {@code null} when the
	 * key carries no scale shape.
	 *
	 * @param octave the octave to render the tonic (and hence the scale) at
	 * @return the one-octave scale, or {@code null} when the scale is unknown
	 */
	public Scale<?> scale(int octave) {
		if (scaleShape == null) return null;
		return scaleFrom(system, scaleShape, tonicClass, octave);
	}

	/**
	 * Builds the scale for a captured system type, so the tonic the system
	 * produces ({@code T}) feeds {@link ScaleShape#toScale(KeyPosition, int)}
	 * without an unchecked cast.
	 *
	 * @param <T>        the system's key-position type
	 * @param system     the pitch system
	 * @param shape      the scale shape
	 * @param tonicClass the tonic pitch class
	 * @param octave     the octave to render at
	 * @return the scale
	 */
	private static <T extends KeyPosition<T>> Scale<T> scaleFrom(
			PitchSystem<T> system, ScaleShape shape, int tonicClass, int octave) {
		return shape.toScale(system.tonic(tonicClass, octave), 1);
	}

	/**
	 * Reads a {@link Scale} as a key: the inverse of {@link #scale(int)}. The
	 * pitch system is the one the scale's first note belongs to and the tonic is
	 * that note's pitch class; the scale shape is whichever of the system's
	 * {@linkplain PitchSystem#scaleShapes() offered shapes} spans the same pitch
	 * classes from that tonic, or unknown when none does. The octave the scale is
	 * rendered at is discarded, as a key has none. The result is a user-set key
	 * (no confidence): it is read, not estimated.
	 *
	 * @param scale the scale to read, or {@code null}
	 * @return the key, or empty when there is no scale or it has no notes
	 */
	public static Optional<MusicalKey> of(Scale<?> scale) {
		if (scale == null || scale.length() == 0) return Optional.empty();

		PitchSystem<?> system = scale.valueAt(0).system();
		int tonic = system.pitchClass(scale.valueAt(0).position());

		Set<Integer> notes = new TreeSet<>();
		for (int i = 0; i < scale.length(); i++) {
			notes.add(system.pitchClass(scale.valueAt(i).position()));
		}

		ScaleShape shape = system.scaleShapes().stream()
				.filter(s -> userSet(system, tonic, s).pitchClasses().equals(notes))
				.findFirst().orElse(null);
		return Optional.of(userSet(system, tonic, shape));
	}

	/**
	 * Returns this key moved up by {@code steps} pitch classes of its system,
	 * wrapping at the period: the same scale shape and confidence on a new tonic.
	 * A negative {@code steps} moves the key down.
	 *
	 * @param steps the number of pitch classes to move the tonic by
	 * @return the transposed key
	 */
	public MusicalKey transposedBy(int steps) {
		return new MusicalKey(system, Math.floorMod(tonicClass + steps, system.period()), scaleShape, confidence);
	}

	/**
	 * Returns the smallest movement, in pitch classes, after which this key
	 * satisfies {@code condition}: the signed argument of {@link #transposedBy(int)},
	 * positive for up. Every transposition is considered, nearest first, and of two
	 * equally near ones the upward one is preferred, so the result is never more
	 * than half a period in either direction.
	 *
	 * @param condition the test a transposed key must pass, for example
	 *                  {@code other::sharesPitchClasses}
	 * @return the signed number of pitch classes to move by, or empty when no
	 *         transposition of this key passes
	 */
	public OptionalInt nearestTransposition(Predicate<MusicalKey> condition) {
		return IntStream.rangeClosed(0, system.period() / 2)
				.flatMap(steps -> IntStream.of(steps, -steps))
				.filter(steps -> condition.test(transposedBy(steps)))
				.findFirst();
	}

	/**
	 * Creates a user-set key, which carries no confidence.
	 *
	 * @param system     the pitch system
	 * @param tonicClass the tonic pitch class a person assigned
	 * @param scaleShape the scale shape a person assigned, or {@code null}
	 * @return the key
	 */
	public static MusicalKey userSet(PitchSystem<?> system, int tonicClass, ScaleShape scaleShape) {
		return new MusicalKey(system, tonicClass, scaleShape, null);
	}

	/**
	 * Returns this key's display name in its pitch system's default naming
	 * (for example {@code A minor}).
	 *
	 * @return the display name
	 */
	public String name() {
		return system.defaultNaming().name(this);
	}

	/**
	 * Returns this key's compact display name in its pitch system's default
	 * naming (for example {@code Am}), for places with little room.
	 *
	 * @return the compact display name
	 */
	public String shortName() {
		return system.defaultNaming().shortName(this);
	}

	/**
	 * Returns this key with no confidence: its identity. Because a record's
	 * equality includes the confidence, two estimates of one key at different
	 * confidences are unequal; their identities are equal, so the identity is the
	 * value to group or compare keys by (and is usable as a map key). Scale shapes
	 * compare by interval pattern only, so the advisory scale name does not split
	 * an identity either.
	 *
	 * @return this key without its confidence; this instance when it has none
	 */
	public MusicalKey withoutConfidence() {
		return confidence == null ? this : new MusicalKey(system, tonicClass, scaleShape, null);
	}

	/**
	 * Returns whether the given key is the same key as this one, ignoring confidence
	 * (see {@link #withoutConfidence()}).
	 *
	 * @param other the key to compare with, or {@code null}
	 * @return true if both keys have the same system, tonic class and scale shape
	 */
	public boolean sameKey(MusicalKey other) {
		return other != null && withoutConfidence().equals(other.withoutConfidence());
	}

	/**
	 * Returns the pitch classes of this key's scale: the tonic and each class
	 * reached by walking the scale shape's steps from it, reduced into
	 * {@code [0, system.period())}. Empty when the scale shape is unknown.
	 *
	 * @return the pitch classes in ascending order, unmodifiable
	 */
	public Set<Integer> pitchClasses() {
		if (scaleShape == null) return Collections.emptySet();

		Set<Integer> classes = new TreeSet<>();
		int position = tonicClass;
		for (int step : scaleShape.intervals()) {
			classes.add(Math.floorMod(position, system.period()));
			position += step;
		}

		return Collections.unmodifiableSet(classes);
	}

	/**
	 * Returns whether this key and the given key use exactly the same pitch
	 * classes in the same pitch system, as relative keys do (a minor key and the
	 * major key a minor third above it in the Western system). This is a
	 * system-general test with no rule specific to one system. A key whose scale
	 * shape is unknown shares pitch classes with no key.
	 *
	 * @param other the key to compare with, or {@code null}
	 * @return true if both keys have known scales over the same pitch classes
	 */
	public boolean sharesPitchClasses(MusicalKey other) {
		if (other == null || !system.equals(other.system)) return false;

		Set<Integer> mine = pitchClasses();
		return !mine.isEmpty() && mine.equals(other.pitchClasses());
	}

	/**
	 * Returns whether this key matches the given key when an unknown mode is
	 * treated as "any mode": the two are the same key (see {@link #sameKey}), or
	 * they are in the same pitch system with the same tonic class and at least one
	 * of them has no scale shape. Two keys with different known modes do not match,
	 * even over the same pitch classes (see {@link #sharesPitchClasses} for that).
	 *
	 * @param other the key to compare with, or {@code null}
	 * @return true if the keys match, allowing for an unknown mode on either side
	 */
	public boolean matchesAllowingUnknownMode(MusicalKey other) {
		if (sameKey(other)) return true;
		if (other == null || !system.equals(other.system)) return false;

		boolean modeUnknown = scaleShape == null || other.scaleShape == null;
		return modeUnknown && tonicClass == other.tonicClass;
	}
}
