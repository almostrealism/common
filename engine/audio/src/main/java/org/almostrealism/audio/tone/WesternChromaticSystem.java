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

/**
 * The Western 12-tone chromatic pitch system: the one {@link PitchSystem} in
 * production use. It wraps {@link WesternChromatic} as its {@link KeyPosition}
 * type, {@link DefaultKeyboardTuning} as its 12-TET tuning, and
 * {@link WesternKeyNaming} as its default naming.
 *
 * <h2>Pitch-class origin</h2>
 * <p>{@link WesternChromatic} numbers {@code A0} as position 0, so its native
 * {@code position() % 12} would make {@code A} pitch class 0. This system uses
 * the conventional <strong>C-origin</strong> instead — pitch class 0 is
 * {@code C} — matching what a chroma estimate produces and what a human expects.
 * {@link #tonic(int, int)} therefore adds the three-semitone {@code A0 -> C1}
 * offset rather than passing the pitch class straight through, so a stored tonic
 * of 0 renders and sounds as C, not A.</p>
 *
 * <h2>Octave convention</h2>
 * <p>The {@code octave} argument of {@link #tonic(int, int)} is the standard
 * scientific-pitch octave, matching {@code org.almostrealism.audio.midi.MidiNotes}
 * and {@link WesternChromatic}'s own constant names: octave 4 is the middle-C
 * octave, so {@code tonic(0, 4)} is {@code C4} and {@code tonic(9, 4)} is the
 * concert-pitch {@code A4}. Octave 0 is the lowest ({@code A0} at absolute
 * position 0).</p>
 */
public final class WesternChromaticSystem implements PitchSystem<WesternChromatic> {
	/** The single instance of the Western chromatic system. */
	public static final WesternChromaticSystem INSTANCE = new WesternChromaticSystem();

	static {
		PitchSystem.register(INSTANCE);
	}

	/** Pitch classes per octave in the Western chromatic system. */
	private static final int PERIOD = 12;

	/**
	 * Semitones from {@link WesternChromatic#A0 A0} (absolute position 0) up to
	 * the first {@code C}. Because this system uses a C-origin pitch class
	 * ({@code 0 = C}) while {@code WesternChromatic} is A0-based, a pitch class
	 * must be shifted by this offset to land on the right note.
	 */
	private static final int C_ORIGIN_OFFSET = 3;

	/** The 12-TET tuning, A4 = 440 Hz. */
	private final KeyboardTuning tuning = new DefaultKeyboardTuning();

	/** The default sharp-spelling Western naming. */
	private final KeyNaming naming = new WesternKeyNaming();

	/** Use {@link #INSTANCE}. */
	private WesternChromaticSystem() { }

	/**
	 * Forces this class to load so its static initializer registers it. Invoked
	 * by {@link PitchSystem#forNumber(int)} so the built-in is always resolvable.
	 */
	static void ensureRegistered() { }

	@Override
	public int period() { return PERIOD; }

	@Override
	public int protoNumber() { return 1; }

	@Override
	public Scale<WesternChromatic> chromatic() { return WesternChromatic.scale(); }

	@Override
	public KeyboardTuning defaultTuning() { return tuning; }

	@Override
	public KeyNaming defaultNaming() { return naming; }

	/**
	 * Offers the major and natural-minor shapes, the two modes the key estimator reports.
	 *
	 * @return the major and minor scale shapes
	 */
	@Override
	public List<ScaleShape> scaleShapes() { return List.of(WesternScales.majorShape(), WesternScales.minorShape()); }

	@Override
	public WesternChromatic keyPosition(int absolutePosition) {
		return chromatic().valueAt(absolutePosition);
	}

	@Override
	public WesternChromatic tonic(int pitchClass, int octave) {
		return keyPosition((octave - 1) * PERIOD + pitchClass + C_ORIGIN_OFFSET);
	}

	/**
	 * Removes the {@code A0 -> C1} offset that {@link #tonic(int, int)} adds, so
	 * a C is pitch class 0.
	 */
	@Override
	public int pitchClass(int absolutePosition) {
		return Math.floorMod(absolutePosition - C_ORIGIN_OFFSET, PERIOD);
	}
}
