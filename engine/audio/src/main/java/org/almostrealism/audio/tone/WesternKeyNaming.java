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
 * The Western letter naming convention: pitch classes spelled A–G with sharps
 * or flats, the enharmonic spelling chosen by a {@link Spelling} preference.
 *
 * <p>The sharp spelling is consistent with the scientific-pitch spelling of
 * {@code org.almostrealism.audio.midi.MidiNotes}. Spelling is a display choice,
 * not identity: the same key renders as {@code "C#"} or {@code "Db"} depending
 * only on which {@code WesternKeyNaming} the display boundary uses.</p>
 */
public class WesternKeyNaming implements KeyNaming {
	/** The enharmonic spelling a {@link WesternKeyNaming} applies. */
	public enum Spelling {
		/** Spell the black keys as sharps (C♯, D♯, …). */
		SHARPS,
		/** Spell the black keys as flats (D♭, E♭, …). */
		FLATS
	}

	/** Pitch-class names with sharps, indexed by C-origin pitch class. */
	private static final String[] SHARP_NAMES =
			{"C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B"};

	/** Pitch-class names with flats, indexed by C-origin pitch class. */
	private static final String[] FLAT_NAMES =
			{"C", "Db", "D", "Eb", "E", "F", "Gb", "G", "Ab", "A", "Bb", "B"};

	/** The spelling this naming applies. */
	private final Spelling spelling;

	/** Creates a sharp-spelling Western naming. */
	public WesternKeyNaming() {
		this(Spelling.SHARPS);
	}

	/**
	 * Creates a Western naming with the given enharmonic spelling.
	 *
	 * @param spelling the spelling to apply
	 */
	public WesternKeyNaming(Spelling spelling) {
		this.spelling = spelling;
	}

	@Override
	public String noteName(PitchSystem<?> system, int pitchClass) {
		String[] names = spelling == Spelling.FLATS ? FLAT_NAMES : SHARP_NAMES;
		return names[Math.floorMod(pitchClass, names.length)];
	}

	@Override
	public String name(MusicalKey key) {
		String tonic = noteName(key.system(), key.tonicClass());
		ScaleShape shape = key.scaleShape();
		if (shape == null || shape.name() == null) return tonic;
		return tonic + " " + shape.name();
	}

	/**
	 * Returns the conventional abbreviation of a Western key: the tonic alone for a
	 * major key (and, as in {@link #name(MusicalKey)}, for a key whose scale is
	 * unknown or unnamed), the tonic followed by {@code m} for a natural-minor key
	 * ({@code "F#m"}), and the full name for any other named mode.
	 *
	 * @param key the key to name
	 * @return the compact display name of the key
	 */
	@Override
	public String shortName(MusicalKey key) {
		String tonic = noteName(key.system(), key.tonicClass());
		ScaleShape shape = key.scaleShape();
		if (shape == null || shape.name() == null || shape.equals(WesternScales.majorShape())) return tonic;
		if (shape.equals(WesternScales.minorShape())) return tonic + "m";
		return name(key);
	}
}
