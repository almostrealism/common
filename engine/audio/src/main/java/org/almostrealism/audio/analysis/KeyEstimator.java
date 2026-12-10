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

import io.almostrealism.relation.Producer;
import org.almostrealism.audio.data.MusicalKey;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.time.TemporalFeatures;
import org.almostrealism.time.computations.WindowComputation;

/**
 * Estimates the musical key of an audio sample from its chroma, by correlating a chroma vector
 * against the twenty-four rotated {@link KeyProfile} templates and reporting the best match, or no
 * key for atonal, percussive, single-pitch or silent material.
 *
 * <h2>Method</h2>
 * <ol>
 *   <li>A Hann {@link TemporalFeatures#stft STFT} ({@value #FFT_SIZE}/{@value #HOP_SIZE}) of the
 *       mono signal gives one spectrum per frame, and its linear magnitude is what is folded. A
 *       per-bin log compression is deliberately not applied: it lifts the Hann window's leakage
 *       bins and the broadband floor to nearly the height of the partials, blurring each note
 *       across its neighbouring semitones until keys a semitone apart become indistinguishable.</li>
 *   <li>The {@link TemporalFeatures#chromaFilterBank chroma filter bank} over
 *       {@value #F_MIN}&nbsp;Hz&ndash;{@value #F_MAX}&nbsp;Hz folds each frame's spectrum onto the
 *       twelve pitch classes. Frame chromas are summed over time, each weighted by that frame's
 *       spectral energy, into one twelve-vector, and each pitch class is divided by its total weight
 *       in the filter bank so that a flat spectrum folds to a flat chroma.</li>
 *   <li>The twelve-vector is mean-centered and scaled to unit norm, then multiplied by the
 *       {@link KeyProfile#template() template matrix} to give twenty-four Pearson correlations in
 *       one product.</li>
 *   <li>The winning key is the largest correlation {@code r1}; the confidence is
 *       {@code clamp(r1, 0, 1) * clamp((r1 - r2) / }{@value #CONFIDENCE_MARGIN}{@code , 0, 1)},
 *       where {@code r2} is the best correlation of any other key.</li>
 * </ol>
 *
 * <p>The result is <em>no key</em> (a {@code null} return) when the sample is silent (the
 * mean-square level of the analysed signal is below {@value #SILENCE_FLOOR}, &minus;80&nbsp;dBFS),
 * when it is not tonal ({@code r1} below
 * {@value #TONAL_FLOOR}), or when the confidence is below {@value #CONFIDENCE_FLOOR}. These
 * thresholds, and the margin {@value #CONFIDENCE_MARGIN}, follow the key-and-tempo estimation
 * design and were set against the synthetic evaluation set; the relative-major/minor confusion that
 * template matching is prone to turns into a low margin and therefore a low confidence rather than a
 * wrong high-confidence key.</p>
 *
 * <p>All spectral work is a computation graph; the only host read is the twenty-four correlations
 * and the summed energy, at the estimator's boundary, from which the winner, margin and thresholds
 * are decided. The estimator is constructed with a sample rate and a profile and is reusable across
 * samples.</p>
 *
 * @author Michael Murray
 */
public class KeyEstimator implements TemporalFeatures {

	/** The STFT and window size. At 44.1&nbsp;kHz this gives about 5.4&nbsp;Hz frequency bins. */
	public static final int FFT_SIZE = 8192;

	/** The hop between frame centers, in samples (half the FFT size). */
	public static final int HOP_SIZE = 4096;

	/** The lowest frequency admitted to the chroma, in Hz; below this, bins cannot separate semitones. */
	public static final double F_MIN = 100.0;

	/** The highest frequency admitted to the chroma, in Hz. */
	public static final double F_MAX = 5000.0;

	/** The margin scale &delta; of the confidence: the correlation gap at which the margin term saturates. */
	public static final double CONFIDENCE_MARGIN = 0.08;

	/** The smallest winning correlation {@code r1} a tonal sample is required to reach. */
	public static final double TONAL_FLOOR = 0.5;

	/** The smallest confidence a reported key is required to reach. */
	public static final double CONFIDENCE_FLOOR = 0.20;

	/**
	 * The mean-square level of the analysed signal below which a sample is treated as silent:
	 * {@code 1e-8}, an RMS of {@code 1e-4}, which is &minus;80&nbsp;dBFS. The gate reads the signal's
	 * own level rather than the chroma, whose scale depends on the FFT size, the number of frames and
	 * the square of the gain; a level in dBFS means the same thing for every sample length.
	 */
	public static final double SILENCE_FLOOR = 1e-8;

	/** The longest span of a sample analysed, in seconds; longer samples are truncated. */
	public static final double MAX_ANALYSIS_SECONDS = 60.0;

	/**
	 * The identifier of this estimator's method and calibration, advanced when either changes. The
	 * choice of {@link KeyProfile} is part of the calibration: switching the profile that estimates a
	 * library's keys changes the computed templates and so must advance this version, otherwise records
	 * estimated under the previous profile are treated as current and not re-estimated.
	 */
	public static final String VERSION = "key1";

	/** The sample rate the estimator is built for, in Hz. */
	private final int sampleRate;

	/** The profile whose rotations the chroma is correlated against. */
	private final KeyProfile profile;

	/** The constant {@code [24, 12]} {@link KeyProfile#template() template matrix} of {@link #profile}. */
	private final PackedCollection template;

	/**
	 * Creates an estimator at the given sample rate using the default
	 * {@link KeyProfile#KRUMHANSL_KESSLER} profiles.
	 *
	 * @param sampleRate the sample rate of the audio to analyse, in Hz
	 */
	public KeyEstimator(int sampleRate) {
		this(sampleRate, KeyProfile.KRUMHANSL_KESSLER);
	}

	/**
	 * Creates an estimator at the given sample rate and profile.
	 *
	 * @param sampleRate the sample rate of the audio to analyse, in Hz
	 * @param profile    the key profile to correlate against
	 */
	public KeyEstimator(int sampleRate, KeyProfile profile) {
		this.sampleRate = sampleRate;
		this.profile = profile;
		this.template = profile.template().evaluate();
	}

	/**
	 * Returns the sample rate, in Hz, this estimator interprets its audio at. The chroma filter bank's
	 * bin frequencies are derived from it, so a signal analysed at any other rate is mapped to the
	 * wrong pitch classes.
	 *
	 * @return the sample rate in Hz
	 */
	public int getSampleRate() {
		return sampleRate;
	}

	/**
	 * Returns the identifier of this estimator's method and calibration, which advances when either
	 * changes. The computed key and this version are stored together on a record, and the background
	 * analysis re-estimates a record whose stored version differs from the configured estimator's, so
	 * the version read here is what the factory writes and compares against. The default is the
	 * class-wide {@link #VERSION}; it is an instance accessor so a differently calibrated estimator
	 * reports its own identity rather than the current build's.
	 *
	 * @return this estimator's version identifier
	 */
	public String getVersion() {
		return VERSION;
	}

	/**
	 * Returns the profile this estimator correlates against.
	 *
	 * @return the key profile
	 */
	public KeyProfile getProfile() {
		return profile;
	}

	/**
	 * Estimates the key of a mono signal.
	 *
	 * @param signal the mono signal, one value per sample
	 * @param length the number of samples in {@code signal}
	 * @return the estimated key, or {@code null} for no key
	 */
	public MusicalKey estimate(Producer<PackedCollection> signal, int length) {
		double[] scores = scores(signal, length);
		return scores == null ? null : decide(scores);
	}

	/**
	 * Computes the raw key scores of a mono signal and reads them back from the graph: the
	 * mean-square level of the analysed signal, the twelve-bin weighted chroma, and the twenty-four
	 * key correlations.
	 *
	 * <p>Each pitch class of the weighted chroma is divided by its total weight in the chroma filter
	 * bank. Frequency bins are linearly spaced while pitch classes are logarithmic, so within the band
	 * the pitch classes cover unequal numbers of bins (at 22.05&nbsp;kHz, from about 110 to about 200).
	 * Without this balancing the broadband floor of the spectrum, which every bin carries, folds
	 * into a chroma slope that follows those bin counts and can outweigh the tonal
	 * peaks; balanced, a flat spectrum folds to a flat chroma, which mean-centering removes.</p>
	 *
	 * <p>This is the estimator's host boundary, exposed package-private so a test can inspect the
	 * chroma and correlations behind an estimate.</p>
	 *
	 * @param signal the mono signal, one value per sample
	 * @param length the number of samples in {@code signal}
	 * @return a {@code [37]} array (mean-square level, twelve chroma, twenty-four correlations), or
	 *         {@code null} when the signal is too short to produce a spectrum
	 */
	double[] scores(Producer<PackedCollection> signal, int length) {
		int cap = (int) (MAX_ANALYSIS_SECONDS * sampleRate);
		int analysed = Math.min(length, cap);
		int frames = TemporalFeatures.computeNumFrames(analysed, FFT_SIZE, HOP_SIZE);
		if (frames <= 0) {
			return null;
		}

		int freqBins = FFT_SIZE / 2 + 1;
		CollectionProducer mono = c(signal).reshape(shape(length));
		if (analysed < length) {
			mono = mono.subset(shape(analysed), 0);
		}

		CollectionProducer spectrum = stft(FFT_SIZE, HOP_SIZE, WindowComputation.Type.HANN, mono, frames);
		CollectionProducer magnitude = sqrt(powerSpectrum(spectrum.subset(shape(frames, freqBins, 2), 0, 0, 0)))
				.reshape(shape(frames, freqBins));

		CollectionProducer bank = chromaFilterBank(FFT_SIZE, sampleRate, F_MIN, F_MAX);
		CollectionProducer classWeight = bank.transpose().sum(1).reshape(shape(KeyProfile.PITCH_CLASSES));
		CollectionProducer chroma = matmul(magnitude, bank).reshape(shape(frames, KeyProfile.PITCH_CLASSES));
		CollectionProducer frameEnergy = magnitude.sum(1).reshape(shape(frames, 1));
		CollectionProducer weighted = matmul(chroma.transpose(), frameEnergy)
				.reshape(shape(KeyProfile.PITCH_CLASSES)).divide(classWeight);

		CollectionProducer level = mono.multiply(mono).mean();
		CollectionProducer centered = subtractMean(weighted);
		CollectionProducer normalized = centered.divide(magnitude(centered).add(c(1e-12)));
		CollectionProducer correlations = matmul(cp(template), normalized).reshape(shape(KeyProfile.KEYS));

		return concat(level.reshape(shape(1)), weighted, correlations).evaluate().doubleStream().toArray();
	}

	/**
	 * Estimates the key of an audio sample, mixing it down to mono first.
	 *
	 * @param data the audio sample
	 * @return the estimated key, or {@code null} for no key
	 */
	public MusicalKey estimate(WaveData data) {
		return estimate(mono(data), data.getFrameCount());
	}

	/**
	 * Mixes an audio sample down to one mono channel: the mean of its channels.
	 *
	 * @param data the audio sample
	 * @return a producer of the mono signal, one value per frame
	 */
	private CollectionProducer mono(WaveData data) {
		int channels = data.getChannelCount();
		int frames = data.getFrameCount();
		if (channels <= 1) {
			return cp(data.getChannelData(0));
		}

		CollectionProducer samples = cp(data.getData()).reshape(shape(channels, frames));
		return samples.transpose().sum(1).reshape(shape(frames)).divide(c(channels));
	}

	/**
	 * Decides the key from the signal level and twenty-four correlations read back from the graph.
	 *
	 * @param result a {@code [37]} array: the mean-square level of the analysed signal, the twelve-bin weighted chroma,
	 *               and the twenty-four key correlations in template-row order, read back from the
	 *               graph
	 * @return the key, or {@code null} for silent, atonal or ambiguous material
	 */
	private MusicalKey decide(double[] result) {
		int offset = 1 + KeyProfile.PITCH_CLASSES;
		if (result[0] < SILENCE_FLOOR) {
			return null;
		}

		int best = 0;
		for (int key = 1; key < KeyProfile.KEYS; key++) {
			if (result[offset + key] > result[offset + best]) best = key;
		}

		double r1 = result[offset + best];
		double r2 = Double.NEGATIVE_INFINITY;
		for (int key = 0; key < KeyProfile.KEYS; key++) {
			if (key == best) continue;
			r2 = Math.max(r2, result[offset + key]);
		}

		double confidence = clamp(r1) * clamp((r1 - r2) / CONFIDENCE_MARGIN);
		if (r1 < TONAL_FLOOR || confidence < CONFIDENCE_FLOOR) {
			return null;
		}

		int pitchClass = best % KeyProfile.PITCH_CLASSES;
		MusicalKey.Mode mode = best < KeyProfile.PITCH_CLASSES ? MusicalKey.Mode.MAJOR : MusicalKey.Mode.MINOR;
		return new MusicalKey(MusicalKey.Tonic.forNumber(pitchClass + 1), mode, confidence);
	}

	/**
	 * Clamps a value to {@code [0, 1]}.
	 *
	 * @param value the value
	 * @return the value limited to {@code [0, 1]}
	 */
	private static double clamp(double value) {
		return Math.max(0.0, Math.min(1.0, value));
	}
}
