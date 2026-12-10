/*
 * Copyright 2026 Michael Murray
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.almostrealism.audio.analysis;

import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.time.TemporalFeatures;

import java.util.Random;

/**
 * Synthesizes the test signals the key and tempo estimators are evaluated against, each with an
 * exact ground truth. Tonal material is built as computation graphs&mdash;sums of sinusoids of an
 * index producer&mdash;so there is no host-side signal math; noise, which has no closed form, is
 * generated from a seeded {@link Random} into a {@link PackedCollection}, which is test input, not
 * model computation.
 *
 * <p>Chroma-based key estimation reads only the pitch-class distribution of a signal, independent of
 * the order of its notes, so a key signal here is the sum of the tones of the tonic triad rather than
 * a timed sequence: the sum carries exactly the triad's pitch-class content, with the root doubled an
 * octave up for emphasis, which is what the estimate depends on. The triad's root, third and fifth are
 * the three degrees the Krumhansl&ndash;Kessler profile ranks highest; the third (major versus minor)
 * fixes the mode, and the fifth, absent from the relative's own triad, separates a key from its
 * relative.</p>
 *
 * @author Michael Murray
 */
public interface MusicalSignalFeatures extends TemporalFeatures {

	/** The reference pitch A4, in Hz. */
	double A4 = 440.0;

	/** The MIDI number of the tonic octave the key signals are built in (C3). */
	int BASE_MIDI = 48;

	/** The number of harmonics each synthesized tone carries (one is a pure sine). */
	int HARMONICS = 1;

	/** The MIDI offsets of a major key signal from the tonic: the tonic major triad and its octave. */
	int[] MAJOR_SCALE = { 0, 4, 7, 12 };

	/** The MIDI offsets of a minor key signal from the tonic: the tonic minor triad and its octave. */
	int[] MINOR_SCALE = { 0, 3, 7, 12 };

	/**
	 * Returns the frequency of a MIDI note, in Hz.
	 *
	 * @param midi the MIDI note number
	 * @return the frequency in Hz
	 */
	default double midiToHz(int midi) {
		return A4 * Math.pow(2.0, (midi - 69) / 12.0);
	}

	/**
	 * Builds a signal that is the sum of a set of MIDI notes, each a sinusoid with
	 * {@value #HARMONICS} harmonics of {@code 1 / h} amplitude.
	 *
	 * @param sampleRate the sample rate, in Hz
	 * @param length     the signal length, in samples
	 * @param midi       the MIDI note numbers to sum
	 * @return the mono signal, one value per sample
	 */
	default CollectionProducer tones(int sampleRate, int length, int... midi) {
		CollectionProducer index = integers(0, length);
		CollectionProducer signal = null;
		for (int note : midi) {
			double frequency = midiToHz(note);
			for (int h = 1; h <= HARMONICS; h++) {
				CollectionProducer partial = sin(index.multiply(c(2.0 * Math.PI * frequency * h / sampleRate)))
						.multiply(c(1.0 / h));
				signal = signal == null ? partial : signal.add(partial);
			}
		}

		return signal.reshape(shape(length));
	}

	/**
	 * Builds a tonal key signal: the tonic triad (major or minor) and its octave, sounded as pure
	 * sinusoids. Its root, third and fifth are the three degrees the Krumhansl&ndash;Kessler profile
	 * ranks highest; the fifth (absent from the relative minor's own triad) separates the key from its
	 * relative, and the third (major versus minor) fixes the mode.
	 *
	 * @param tonicPc    the tonic pitch class (0 is C)
	 * @param major      true for a major key, false for a minor key
	 * @param sampleRate the sample rate, in Hz
	 * @param length     the signal length, in samples
	 * @return the mono signal
	 */
	default CollectionProducer keySignal(int tonicPc, boolean major, int sampleRate, int length) {
		int[] triad = major ? MAJOR_SCALE : MINOR_SCALE;
		int[] midi = new int[triad.length];
		for (int i = 0; i < triad.length; i++) {
			midi[i] = BASE_MIDI + tonicPc + triad[i];
		}

		return tones(sampleRate, length, midi);
	}

	/**
	 * Builds a click track: a 1&nbsp;kHz tone burst decaying over about 20&nbsp;ms at every beat.
	 *
	 * @param bpm        the tempo, in beats per minute
	 * @param sampleRate the sample rate, in Hz
	 * @param length     the signal length, in samples
	 * @return the mono signal
	 */
	default CollectionProducer clickTrack(double bpm, int sampleRate, int length) {
		double period = sampleRate * 60.0 / bpm;
		double decay = 0.02 * sampleRate;
		CollectionProducer index = integers(0, length);
		CollectionProducer phase = mod(index, c(period));
		CollectionProducer envelope = exp(phase.multiply(c(-1.0 / decay)));
		CollectionProducer carrier = sin(index.multiply(c(2.0 * Math.PI * 1000.0 / sampleRate)));
		return envelope.multiply(carrier).reshape(shape(length));
	}

	/**
	 * Builds a single percussive one-shot: one 1&nbsp;kHz tone burst decaying over about 20&nbsp;ms at
	 * the start, silent thereafter.
	 *
	 * @param sampleRate the sample rate, in Hz
	 * @param length     the signal length, in samples
	 * @return the mono signal
	 */
	default CollectionProducer oneShot(int sampleRate, int length) {
		double decay = 0.02 * sampleRate;
		CollectionProducer index = integers(0, length);
		CollectionProducer envelope = exp(index.multiply(c(-1.0 / decay)));
		CollectionProducer carrier = sin(index.multiply(c(2.0 * Math.PI * 1000.0 / sampleRate)));
		return envelope.multiply(carrier).reshape(shape(length));
	}

	/**
	 * Builds white noise from a seeded generator as a computation graph: Gaussian samples drawn by
	 * {@link #randn} directly, with no host-side signal array.
	 *
	 * @param seed   the generator seed, so the signal is reproducible
	 * @param length the signal length, in samples
	 * @return the mono signal
	 */
	default CollectionProducer whiteNoise(long seed, int length) {
		return randn(shape(length), 0.0, 0.33, new Random(seed)).reshape(shape(length));
	}
}
