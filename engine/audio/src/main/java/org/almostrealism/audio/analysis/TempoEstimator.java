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
import org.almostrealism.audio.data.Tempo;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.time.TemporalFeatures;

/**
 * Estimates the tempo of an audio sample from the periodicity of its onset-strength envelope, or
 * reports no tempo for one-shots and material without a steady pulse.
 *
 * <h2>Method</h2>
 * <ol>
 *   <li>The {@link TemporalFeatures#onsetStrength log-mel spectral-flux onset envelope}
 *       ({@value #FFT_SIZE}/{@value #HOP_SIZE}, about {@code sampleRate / hop} frames per second)
 *       responds to percussive and tonal note onsets alike. Its mean is subtracted and the result
 *       rectified, so slow loudness drift and the envelope's DC level do not bias the
 *       periodicity.</li>
 *   <li>The envelope is zero-padded to {@value #AUTOCORRELATION_SIZE} frames and its
 *       {@link TemporalFeatures#autocorrelation Wiener&ndash;Khinchin autocorrelation} is taken,
 *       normalised by the zero-lag value so {@code A(0) = 1}.</li>
 *   <li>Over candidate tempos from {@value #MIN_BPM} to {@value #MAX_BPM}&nbsp;BPM, the lag score
 *       {@code S(L) = A(L) + 0.5 A(2L) + 0.5 A(3L)} rewards a fundamental lag that also explains its
 *       harmonics (the main defence against half-tempo octave errors), and a log-normal prior centred
 *       on {@value #PRIOR_CENTER}&nbsp;BPM (standard deviation one octave) favours the central
 *       reading. The best candidate is folded by factors of two into the reporting range
 *       {@code [}{@value #REPORT_MIN}{@code , }{@value #REPORT_MAX}{@code )}.</li>
 *   <li>When the sample is a whole number of 4/4 bars long (within {@value #LOOP_TOLERANCE} of it)
 *       and at least {@value #MIN_BEATS} beats long, the tempo snaps to the exact value that
 *       duration implies and the confidence is boosted: a loop is almost always cut to whole bars,
 *       the strongest cue a sample library offers.</li>
 * </ol>
 *
 * <p>The result is <em>no tempo</em> (a {@code null} return) when the sample is shorter than
 * {@value #MIN_DURATION_SECONDS}&nbsp;s, shorter than {@value #MIN_BEATS} beat periods at the winning
 * tempo, carries fewer than {@value #MIN_ONSETS} detected onsets, or scores a confidence below
 * {@value #CONFIDENCE_FLOOR}. One-shots, unpitched pads and noise therefore report none.</p>
 *
 * <p>The onset envelope and the autocorrelation are computation graphs; the host reads back the
 * envelope (to normalise it and count onsets) and the lag scores, and performs the candidate
 * scoring, octave folding and loop snap on those&mdash;the estimator's boundary, the same position
 * {@code WaveDetailsFactory} reads its similarity scores at.</p>
 *
 * @author Michael Murray
 */
public class TempoEstimator implements TemporalFeatures {

	/** The onset-STFT and window size. */
	public static final int FFT_SIZE = 2048;

	/** The hop between onset frames, in samples. */
	public static final int HOP_SIZE = 512;

	/** The number of mel bands the spectral flux is summed over. */
	public static final int MEL_BANDS = 40;

	/** The power-of-two length the onset envelope is zero-padded to before autocorrelation. */
	public static final int AUTOCORRELATION_SIZE = 8192;

	/** The lowest candidate tempo scored, in BPM. */
	public static final double MIN_BPM = 30.0;

	/** The highest candidate tempo scored, in BPM. */
	public static final double MAX_BPM = 300.0;

	/** The lower bound of the reporting range, inclusive, in BPM. */
	public static final double REPORT_MIN = 60.0;

	/** The upper bound of the reporting range, exclusive, in BPM. */
	public static final double REPORT_MAX = 200.0;

	/** The centre of the log-normal tempo prior, in BPM. */
	public static final double PRIOR_CENTER = 120.0;

	/** The shortest sample a tempo is reported for, in seconds. */
	public static final double MIN_DURATION_SECONDS = 2.0;

	/** The fewest beat periods a sample must span at the winning tempo to report a tempo. */
	public static final int MIN_BEATS = 4;

	/** The fewest detected onsets required to report a tempo. */
	public static final int MIN_ONSETS = 4;

	/** The smallest confidence a reported tempo is required to reach. */
	public static final double CONFIDENCE_FLOOR = 0.30;

	/** The fraction of a bar length the duration may differ from a whole number of bars for a snap. */
	public static final double LOOP_TOLERANCE = 0.02;

	/** The factor the confidence is boosted by when a loop snaps to a whole-bar tempo. */
	public static final double LOOP_SNAP_BOOST = 1.25;

	/** The bar counts a loop snap considers, in 4/4. */
	private static final int[] SNAP_BARS = { 1, 2, 4, 8, 16 };

	/** The longest span of a sample analysed, in seconds; longer samples are truncated. */
	public static final double MAX_ANALYSIS_SECONDS = 60.0;

	/** The identifier of this estimator's method and calibration, advanced when either changes. */
	public static final String VERSION = "tempo1";

	/** The sample rate the estimator is built for, in Hz. */
	private final int sampleRate;

	/** The onset-envelope frame rate, in frames per second. */
	private final double frameRate;

	/**
	 * Creates an estimator at the given sample rate.
	 *
	 * @param sampleRate the sample rate of the audio to analyse, in Hz
	 */
	public TempoEstimator(int sampleRate) {
		this.sampleRate = sampleRate;
		this.frameRate = sampleRate / (double) HOP_SIZE;
	}

	/**
	 * Returns the sample rate, in Hz, this estimator interprets its audio at. The onset-envelope frame
	 * rate, and so the mapping from autocorrelation lag to BPM, is derived from it, so a signal analysed
	 * at any other rate yields a systematically wrong tempo.
	 *
	 * @return the sample rate in Hz
	 */
	public int getSampleRate() {
		return sampleRate;
	}

	/**
	 * Returns the identifier of this estimator's method and calibration, which advances when either
	 * changes. The computed tempo and this version are stored together on a record, and the background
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
	 * Estimates the tempo of a mono signal.
	 *
	 * @param signal the mono signal, one value per sample
	 * @param length the number of samples in {@code signal}
	 * @return the estimated tempo, or {@code null} for no tempo
	 */
	public Tempo estimate(Producer<PackedCollection> signal, int length) {
		int cap = (int) (MAX_ANALYSIS_SECONDS * sampleRate);
		int analysed = Math.min(length, cap);
		double duration = analysed / (double) sampleRate;
		if (analysed < MIN_BEATS * HOP_SIZE) {
			return null;
		}

		CollectionProducer mono = c(signal).reshape(shape(length));
		if (analysed < length) {
			mono = mono.subset(shape(analysed), 0);
		}

		CollectionProducer flux = onsetStrength(FFT_SIZE, HOP_SIZE, sampleRate, MEL_BANDS, 0.0,
				sampleRate / 2.0, mono);
		CollectionProducer envelope = rectify(subtractMean(flux));

		double[] values = envelope.evaluate().doubleStream().toArray();
		if (values.length < MIN_BEATS || values.length >= AUTOCORRELATION_SIZE
				|| onsetCount(values) < MIN_ONSETS) {
			return null;
		}

		CollectionProducer padded = concat(envelope.reshape(shape(values.length)),
				zeros(shape(AUTOCORRELATION_SIZE - values.length)));
		double[] correlation = normalizeAutocorrelation(
				autocorrelation(padded).evaluate().doubleStream().toArray(), values.length);
		return score(correlation, duration);
	}

	/**
	 * Estimates the tempo of an audio sample, mixing it down to mono first.
	 *
	 * @param data the audio sample
	 * @return the estimated tempo, or {@code null} for no tempo
	 */
	public Tempo estimate(WaveData data) {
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
	 * Counts the detected onsets: the local maxima of the envelope that rise above half its peak.
	 *
	 * @param envelope the normalised onset envelope
	 * @return the number of onset peaks
	 */
	private int onsetCount(double[] envelope) {
		double max = 0.0;
		for (double value : envelope) {
			max = Math.max(max, value);
		}
		if (max <= 0.0) {
			return 0;
		}

		double threshold = 0.5 * max;
		int count = 0;
		for (int t = 1; t < envelope.length - 1; t++) {
			if (envelope[t] > threshold && envelope[t] >= envelope[t - 1] && envelope[t] > envelope[t + 1]) {
				count++;
			}
		}

		return count;
	}

	/**
	 * Turns the raw autocorrelation into the zero-lag-normalised estimate, so {@code A(0) = 1}. The
	 * normalisation is biased (every lag divided by the same zero-lag value) rather than divided by a
	 * per-lag overlap count: the overlap count shrinks toward longer lags, which would inflate the
	 * subharmonic lags and bias the estimate toward half-tempo octave errors. Dividing only by the
	 * zero-lag value keeps the autocorrelation of a periodic pulse train monotonically decreasing
	 * across its harmonics, which is what lets the fundamental out-score its subharmonic.
	 *
	 * @param raw    the raw autocorrelation, read back from the graph
	 * @param frames the number of non-zero envelope frames
	 * @return the normalised autocorrelation
	 */
	private double[] normalizeAutocorrelation(double[] raw, int frames) {
		double[] normalized = new double[raw.length];
		if (!(raw[0] > 0.0)) {
			return normalized;
		}

		for (int lag = 0; lag < raw.length && lag < frames; lag++) {
			normalized[lag] = raw[lag] / raw[0];
		}

		return normalized;
	}

	/**
	 * Scores the candidate tempos against the normalised autocorrelation and decides the tempo.
	 *
	 * @param correlation the normalised autocorrelation
	 * @param duration    the analysed duration, in seconds
	 * @return the tempo, or {@code null} for material without a confident, sustained pulse
	 */
	private Tempo score(double[] correlation, double duration) {
		double sigma = Math.log(2.0);
		double bestBpm = 0.0;
		double bestScore = Double.NEGATIVE_INFINITY;
		for (double bpm = MIN_BPM; bpm <= MAX_BPM; bpm += 0.25) {
			double lag = frameRate * 60.0 / bpm;
			double harmonic = interpolate(correlation, lag)
					+ 0.5 * interpolate(correlation, 2.0 * lag)
					+ 0.5 * interpolate(correlation, 3.0 * lag);
			double prior = Math.exp(-sq(Math.log(bpm / PRIOR_CENTER)) / (2.0 * sigma * sigma));
			double score = harmonic * prior;
			if (score > bestScore) {
				bestScore = score;
				bestBpm = bpm;
			}
		}

		double folded = fold(bestBpm);
		double fundamental = interpolate(correlation, frameRate * 60.0 / folded);
		double floor = meanOverTempoRange(correlation);
		double confidence = clamp((fundamental - floor) / (1.0 - floor));

		double snapped = snapToLoop(folded, duration);
		if (snapped > 0.0) {
			folded = snapped;
			confidence = clamp(confidence * LOOP_SNAP_BOOST);
		}

		double beatPeriod = 60.0 / folded;
		if (duration < MIN_DURATION_SECONDS || duration < MIN_BEATS * beatPeriod
				|| confidence < CONFIDENCE_FLOOR) {
			return null;
		}

		return new Tempo(folded, confidence);
	}

	/**
	 * Folds a tempo by factors of two into the reporting range
	 * {@code [}{@value #REPORT_MIN}{@code , }{@value #REPORT_MAX}{@code )}.
	 *
	 * @param bpm the candidate tempo
	 * @return the tempo folded into the reporting range
	 */
	private double fold(double bpm) {
		double folded = bpm;
		while (folded < REPORT_MIN) {
			folded *= 2.0;
		}
		while (folded >= REPORT_MAX) {
			folded /= 2.0;
		}

		return folded;
	}

	/**
	 * Snaps a tempo to the exact value implied by a whole number of 4/4 bars, when the duration is
	 * within {@value #LOOP_TOLERANCE} of an integer bar count at the estimate and the sample is at
	 * least {@value #MIN_BEATS} beats long.
	 *
	 * @param bpm      the folded tempo estimate
	 * @param duration the analysed duration, in seconds
	 * @return the snapped tempo, or {@code 0} if no whole-bar length fits
	 */
	private double snapToLoop(double bpm, double duration) {
		double beats = duration * bpm / 60.0;
		if (beats < MIN_BEATS) {
			return 0.0;
		}

		for (int bars : SNAP_BARS) {
			double exactBeats = bars * 4.0;
			if (Math.abs(beats - exactBeats) <= LOOP_TOLERANCE * exactBeats) {
				return exactBeats * 60.0 / duration;
			}
		}

		return 0.0;
	}

	/**
	 * Returns the mean normalised autocorrelation over the candidate-tempo lag range, the floor the
	 * confidence is measured above.
	 *
	 * @param correlation the normalised autocorrelation
	 * @return the mean over the lags corresponding to {@value #MIN_BPM}&ndash;{@value #MAX_BPM} BPM
	 */
	private double meanOverTempoRange(double[] correlation) {
		int lo = (int) Math.floor(frameRate * 60.0 / MAX_BPM);
		int hi = (int) Math.ceil(frameRate * 60.0 / MIN_BPM);
		double sum = 0.0;
		int count = 0;
		for (int lag = lo; lag <= hi && lag < correlation.length; lag++) {
			sum += correlation[lag];
			count++;
		}

		return count == 0 ? 0.0 : sum / count;
	}

	/**
	 * Linearly interpolates the autocorrelation at a fractional lag, returning {@code 0} outside its
	 * range.
	 *
	 * @param correlation the normalised autocorrelation
	 * @param lag         the fractional lag, in frames
	 * @return the interpolated value
	 */
	private double interpolate(double[] correlation, double lag) {
		if (lag < 0.0 || lag >= correlation.length - 1) {
			return 0.0;
		}

		int i = (int) Math.floor(lag);
		double frac = lag - i;
		return correlation[i] * (1.0 - frac) + correlation[i + 1] * frac;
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

	/**
	 * Squares a value.
	 *
	 * @param value the value
	 * @return {@code value * value}
	 */
	private static double sq(double value) {
		return value * value;
	}
}
