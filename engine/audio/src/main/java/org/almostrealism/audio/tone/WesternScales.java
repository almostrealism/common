/*
 * Copyright 2021 Michael Murray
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
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Factory class for creating common Western musical scales.
 *
 * <p>WesternScales provides static factory methods for creating major and minor scales
 * using the standard Western interval patterns. Scales are created as {@link SetIntervalScale}
 * instances that can span multiple octaves.</p>
 *
 * <h2>Scale Intervals</h2>
 * <ul>
 *   <li><b>Major scale</b>: W-W-H-W-W-W-H (2-2-1-2-2-2-1 semitones)</li>
 *   <li><b>Minor scale</b>: W-H-W-W-H-W-W (2-1-2-2-1-2-2 semitones)</li>
 * </ul>
 * <p>Where W = whole step (2 semitones), H = half step (1 semitone)</p>
 *
 * <h2>Usage</h2>
 * <pre>{@code
 * // C major scale (C-D-E-F-G-A-B), one octave
 * Scale<WesternChromatic> cMajor = WesternScales.major(WesternChromatic.C4, 1);
 *
 * // A minor scale (A-B-C-D-E-F-G), two octaves
 * Scale<WesternChromatic> aMinor = WesternScales.minor(WesternChromatic.A3, 2);
 *
 * // Iterate through scale notes
 * KeyboardTuning tuning = new DefaultKeyboardTuning();
 * cMajor.forEach(note -> {
 *     System.out.println(note + " = " + tuning.getTone(note).asHertz() + " Hz");
 * });
 * }</pre>
 *
 * @see Scale
 * @see SetIntervalScale
 * @see WesternChromatic
 */
public class WesternScales {
	/** Major-scale interval pattern (W-W-H-W-W-W-H). */
	private static final int[] MAJOR_INTERVALS = {2, 2, 1, 2, 2, 2, 1};

	/** Natural-minor interval pattern (W-H-W-W-H-W-W). */
	private static final int[] MINOR_INTERVALS = {2, 1, 2, 2, 1, 2, 2};

	/**
	 * Advisory name-to-intervals registry, so a caller can name a mode without
	 * spelling its intervals and a decoded name can be recognised. Advisory and
	 * additive: an unknown name simply has no entry, and the interval pattern on
	 * a {@link ScaleShape} remains authoritative regardless. Extend it with
	 * {@link #registerShape(String, int[])}.
	 */
	private static final Map<String, int[]> NAMED_SHAPES = new ConcurrentHashMap<>();

	static {
		NAMED_SHAPES.put("major", MAJOR_INTERVALS);
		NAMED_SHAPES.put("minor", MINOR_INTERVALS);
	}

	/** Private constructor — this class is a static factory and is not meant to be instantiated. */
	private WesternScales() { }

	/**
	 * Returns the major scale shape (intervals {@code 2,2,1,2,2,2,1}, name
	 * {@code "major"}).
	 *
	 * @return the major {@link ScaleShape}
	 */
	public static ScaleShape majorShape() {
		return new ScaleShape(MAJOR_INTERVALS, "major");
	}

	/**
	 * Returns the natural-minor scale shape (intervals {@code 2,1,2,2,1,2,2},
	 * name {@code "minor"}).
	 *
	 * @return the minor {@link ScaleShape}
	 */
	public static ScaleShape minorShape() {
		return new ScaleShape(MINOR_INTERVALS, "minor");
	}

	/**
	 * Returns the scale shape registered under the given mode name, or
	 * {@code null} when no shape this build knows is registered under it. The
	 * returned shape carries the looked-up name.
	 *
	 * @param name the mode name, e.g. {@code "major"}
	 * @return the scale shape, or {@code null} when the name is unknown
	 */
	public static ScaleShape shapeForName(String name) {
		int[] intervals = NAMED_SHAPES.get(name);
		return intervals == null ? null : new ScaleShape(intervals, name);
	}

	/**
	 * Registers a mode name against its interval pattern so {@link #shapeForName(String)}
	 * can resolve it. Advisory: it never affects the authority of a
	 * {@link ScaleShape}'s own intervals. Registering a name again with the same
	 * intervals is a no-op, but redefining a name already in use (including the
	 * built-in {@code "major"} and {@code "minor"}) is rejected, so a lookup by a
	 * well-known name cannot silently start returning a different pattern.
	 *
	 * @param name      the mode name
	 * @param intervals the interval pattern the name denotes
	 * @throws IllegalArgumentException if {@code name} is already registered with
	 *                                  a different interval pattern
	 */
	public static void registerShape(String name, int[] intervals) {
		int[] existing = NAMED_SHAPES.putIfAbsent(name, intervals.clone());
		if (existing != null && !Arrays.equals(existing, intervals)) {
			throw new IllegalArgumentException("Scale name \"" + name + "\" is already registered as "
					+ Arrays.toString(existing) + "; refusing to redefine it");
		}
	}

	/**
	 * Creates a Western major scale starting at the given root note.
	 *
	 * <p>The major scale uses the interval pattern W-W-H-W-W-W-H (2-2-1-2-2-2-1 semitones).</p>
	 *
	 * @param root   the root note of the major scale
	 * @param octaves the number of octaves to span
	 * @return a Scale containing the notes of the major scale
	 */
	public static Scale<WesternChromatic> major(WesternChromatic root, int octaves) {
		return new SetIntervalScale<>(root, octaves, 2, 2, 1, 2, 2, 2, 1);
	}

	/**
	 * Creates a Western natural minor scale starting at the given root note.
	 *
	 * <p>The natural minor scale uses the interval pattern W-H-W-W-H-W-W (2-1-2-2-1-2-2 semitones).</p>
	 *
	 * @param root    the root note of the minor scale
	 * @param octaves the number of octaves to span
	 * @return a Scale containing the notes of the minor scale
	 */
	public static Scale<WesternChromatic> minor(WesternChromatic root, int octaves) {
		return new SetIntervalScale<>(root, octaves, 2, 1, 2, 2, 1, 2, 2);
	}
}
