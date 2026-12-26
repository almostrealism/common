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

import java.util.Locale;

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
 * <p>A tempo a person sets is kept within {@value #MIN_BPM}&ndash;{@value #MAX_BPM} BPM to
 * one decimal ({@link #clamped()}); {@link #halved()} and {@link #doubled()} correct the
 * usual double- and half-time mistakes and stay in that range. {@link #bpmText()} is the
 * figure without a unit: whole, or with one decimal when it sits clearly between two.</p>
 *
 * @param bpm        the tempo in beats per minute
 * @param confidence the estimator confidence, or {@code null} for a user correction
 */
public record Tempo(double bpm, Double confidence) {

	/** The lowest tempo a person may set, in BPM. */
	public static final double MIN_BPM = 20;

	/** The highest tempo a person may set, in BPM. */
	public static final double MAX_BPM = 300;

	/** How far from a whole number a tempo must be before its text shows a decimal, in BPM. */
	private static final double WHOLE_TOLERANCE = 0.05;

	/**
	 * Creates a user-set tempo, which carries no confidence.
	 *
	 * @param bpm the tempo a person assigned, in beats per minute
	 * @return the tempo
	 */
	public static Tempo userSet(double bpm) {
		return new Tempo(bpm, null);
	}

	/**
	 * Returns this tempo kept within {@value #MIN_BPM}&ndash;{@value #MAX_BPM} BPM and
	 * rounded to one decimal, keeping its confidence.
	 *
	 * @return the tempo as it is stored when a person sets it
	 */
	public Tempo clamped() {
		return new Tempo(Math.round(Math.max(MIN_BPM, Math.min(MAX_BPM, bpm)) * 10) / 10.0, confidence);
	}

	/**
	 * Returns half this tempo, which corrects the usual double-time mistake.
	 *
	 * @return half the tempo, kept within the settable range as {@link #clamped()} keeps it
	 */
	public Tempo halved() {
		return new Tempo(bpm / 2, confidence).clamped();
	}

	/**
	 * Returns double this tempo, which corrects the usual half-time mistake.
	 *
	 * @return double the tempo, kept within the settable range as {@link #clamped()} keeps it
	 */
	public Tempo doubled() {
		return new Tempo(bpm * 2, confidence).clamped();
	}

	/**
	 * Returns the tempo as a figure without a unit: a whole number, or one decimal when the
	 * tempo is more than {@value #WHOLE_TOLERANCE} BPM from a whole number.
	 *
	 * @return the BPM figure, for example {@code "124"} or {@code "124.5"}
	 */
	public String bpmText() {
		return Math.abs(bpm - Math.rint(bpm)) > WHOLE_TOLERANCE
				? String.format(Locale.ROOT, "%.1f", bpm)
				: String.valueOf(Math.round(bpm));
	}
}
