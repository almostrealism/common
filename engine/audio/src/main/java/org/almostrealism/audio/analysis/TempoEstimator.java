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

import io.almostrealism.compute.Process;
import org.almostrealism.CodeFeatures;
import io.almostrealism.relation.Evaluable;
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
 * {@code WaveDetailsFactory} reads its similarity scores at. The audio is analysed in fixed-size
 * blocks of {@value #BLOCK_FRAMES} frames (see {@link #estimate(WaveData)}), so the estimator
 * compiles its kernels once and analyses samples of every length with them.</p>
 *
 * @author Michael Murray
 */
public class TempoEstimator implements CodeFeatures {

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

	/** The number of log-mel frames one analysis block computes. */
	public static final int BLOCK_FRAMES = 256;

	/** The number of padded samples one analysis block reads: its frames' span. */
	public static final int BLOCK_LENGTH = (BLOCK_FRAMES - 1) * HOP_SIZE + FFT_SIZE;

	/** The number of samples between the starts of consecutive blocks, so their frames continue one hop grid. */
	public static final int BLOCK_ADVANCE = BLOCK_FRAMES * HOP_SIZE;

	/** The identifier of this estimator's method and calibration, advanced when either changes. */
	public static final String VERSION = "tempo1";

	/** The sample rate the estimator is built for, in Hz. */
	private final int sampleRate;

	/** The onset-envelope frame rate, in frames per second. */
	private final double frameRate;

	/** The length of the zero-padded mono buffer every sample is analysed from, before reflect padding. */
	private final int bufferLength;

	/** The number of log-mel frames the frame table holds: the most the analysis cap admits, in whole blocks. */
	private final int frameCapacity;

	/** The compiled reflect padding of the mono buffer about the analysed samples. */
	private final Evaluable<? extends PackedCollection> padKernel;

	/** The compiled per-block computation, {@link #blockFrames(Producer)}. */
	private final Evaluable<? extends PackedCollection> blockKernel;

	/** The compiled reduction to the envelope, {@link #envelopeAndAutocorrelation(Producer, Producer)}. */
	private final Evaluable<? extends PackedCollection> envelopeKernel;

	/**
	 * Creates an estimator at the given sample rate.
	 *
	 * @param sampleRate the sample rate of the audio to analyse, in Hz
	 */
	public TempoEstimator(int sampleRate) {
		this.sampleRate = sampleRate;
		this.frameRate = sampleRate / (double) HOP_SIZE;

		int cap = (int) (MAX_ANALYSIS_SECONDS * sampleRate);
		int maxBlocks = Math.max(1, (1 + cap / HOP_SIZE + BLOCK_FRAMES - 1) / BLOCK_FRAMES);
		this.frameCapacity = maxBlocks * BLOCK_FRAMES;
		this.bufferLength = Math.max(cap, (maxBlocks - 1) * BLOCK_ADVANCE + BLOCK_LENGTH - FFT_SIZE);
		this.padKernel = reflectPad(v(shape(bufferLength), 0), FFT_SIZE / 2, v(shape(1), 1)).get();
		this.blockKernel = Process.optimized(blockFrames(v(shape(BLOCK_LENGTH), 0))).get();
		this.envelopeKernel = Process.optimized(envelopeAndAutocorrelation(
				v(shape(frameCapacity, MEL_BANDS), 0), v(shape(1), 1))).get();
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
		try (WaveData data = new WaveData(c(signal).reshape(shape(length)).evaluate(), sampleRate)) {
			return estimate(data);
		}
	}

	/**
	 * Estimates the tempo of an audio sample, mixing it down to mono first.
	 *
	 * <p>The audio is analysed in fixed-size blocks, so no compiled shape depends on the sample's
	 * length. The first analysed samples are mixed down into a zero-padded buffer of
	 * {@link #bufferLength} samples, which one compiled kernel reflect-pads by half the FFT size
	 * about the analysed samples, as the {@link TemporalFeatures#onsetStrength onset envelope} pads
	 * its signal; each block of {@value #BLOCK_FRAMES} log-mel frames, a view of the padded buffer,
	 * is computed by one compiled kernel into a zero-filled table of {@link #frameCapacity} frames;
	 * and one compiled kernel reduces the table to the onset envelope and its autocorrelation. The
	 * number of analysed samples is read by those kernels at run time, and only the
	 * {@code analysed / hop} flux values of the frames of the analysed samples enter the envelope.</p>
	 *
	 * @param data the audio sample
	 * @return the estimated tempo, or {@code null} for no tempo
	 */
	public Tempo estimate(WaveData data) {
		int analysed = Math.min(data.getFrameCount(), (int) (MAX_ANALYSIS_SECONDS * sampleRate));
		int fluxValues = analysed / HOP_SIZE;
		if (analysed < MIN_BEATS * HOP_SIZE || fluxValues >= AUTOCORRELATION_SIZE) {
			return null;
		}

		int blocks = (fluxValues + 1 + BLOCK_FRAMES - 1) / BLOCK_FRAMES;
		double[] values;
		double[] raw;
		try (PackedCollection mono = data.monoPadded(analysed, bufferLength);
			 PackedCollection count = new PackedCollection(shape(1)).fill(analysed);
			 PackedCollection padded = padKernel.evaluate(mono, count);
			 PackedCollection frameTable = new PackedCollection(shape(frameCapacity, MEL_BANDS))) {
			for (int block = 0; block < blocks; block++) {
				blockKernel.into(frameTable.range(shape(BLOCK_FRAMES, MEL_BANDS), block * BLOCK_FRAMES * MEL_BANDS))
						.evaluate(padded.range(shape(BLOCK_LENGTH), block * BLOCK_ADVANCE));
			}

			try (PackedCollection envelopes = envelopeKernel.evaluate(frameTable, count)) {
				values = envelopes.range(shape(fluxValues)).doubleStream().toArray();
				raw = envelopes.range(shape(AUTOCORRELATION_SIZE), AUTOCORRELATION_SIZE).doubleStream().toArray();
			}
		}

		return decide(values, raw, analysed / (double) sampleRate);
	}

	/**
	 * Decides the tempo from the onset envelope and its raw autocorrelation read back from the
	 * graph: no tempo with too few onsets, otherwise the scored, folded and loop-snapped candidate.
	 * This is the estimator's host boundary, exposed package-private so a test can decide from an
	 * envelope computed another way.
	 *
	 * @param envelope the onset envelope of the analysed samples
	 * @param raw      the raw autocorrelation of the zero-padded envelope
	 * @param duration the analysed duration, in seconds
	 * @return the tempo, or {@code null} for no tempo
	 */
	Tempo decide(double[] envelope, double[] raw, double duration) {
		if (envelope.length < MIN_BEATS || onsetCount(envelope) < MIN_ONSETS) {
			return null;
		}

		return score(normalizeAutocorrelation(raw, envelope.length), duration);
	}

	/**
	 * Builds the log-mel frames of one block: the {@value #BLOCK_FRAMES} frames whose windows start
	 * every {@value #HOP_SIZE} samples of a {@value #BLOCK_LENGTH}-sample view of the reflect-padded
	 * buffer.
	 *
	 * @param block the block of padded samples, shape {@code [}{@value #BLOCK_LENGTH}{@code ]}
	 * @return the log-mel frames, shape {@code [}{@value #BLOCK_FRAMES}{@code , }{@value #MEL_BANDS}{@code ]}
	 */
	private CollectionProducer blockFrames(Producer<PackedCollection> block) {
		return logMelFrames(FFT_SIZE, HOP_SIZE, sampleRate, MEL_BANDS, 0.0, sampleRate / 2.0, block, BLOCK_FRAMES);
	}

	/**
	 * Builds the reduction from the log-mel frame table to the onset envelope and its
	 * autocorrelation. The spectral flux into each frame is the rectified rise of its log-mel bands
	 * summed over the bands, as {@link TemporalFeatures#onsetStrength} computes it; only the flux
	 * values {@code t} with {@code (t + 1) * hop} not exceeding the number of analysed samples are
	 * counted, their mean is subtracted and the result rectified, and the envelope is zero beyond
	 * them, padded or cut to {@value #AUTOCORRELATION_SIZE} values before the autocorrelation.
	 *
	 * @param frameTable the log-mel frames, shape {@code [frameCapacity, }{@value #MEL_BANDS}{@code ]}
	 * @param count      the number of analysed samples, shape {@code [1]}
	 * @return the envelope followed by its raw autocorrelation, shape
	 *         {@code [2 * }{@value #AUTOCORRELATION_SIZE}{@code ]}
	 */
	private CollectionProducer envelopeAndAutocorrelation(Producer<PackedCollection> frameTable,
														  Producer<PackedCollection> count) {
		int fluxCapacity = frameCapacity - 1;
		CollectionProducer flux = spectralFlux(frameTable);
		CollectionProducer fluxEnd = integers(1, fluxCapacity + 1).multiply(c((double) HOP_SIZE));
		CollectionProducer counted = lessThanOrEqual(fluxEnd,
				c(count).repeat(fluxCapacity).reshape(shape(fluxCapacity)));
		CollectionProducer mean = flux.multiply(counted).traverse(0).sum().divide(counted.traverse(0).sum());
		CollectionProducer envelope = rectify(flux.subtract(mean.repeat(fluxCapacity).reshape(shape(fluxCapacity))))
				.multiply(counted);

		CollectionProducer full = fluxCapacity >= AUTOCORRELATION_SIZE
				? envelope.subset(shape(AUTOCORRELATION_SIZE), 0)
				: concat(envelope, zeros(shape(AUTOCORRELATION_SIZE - fluxCapacity)));
		return concat(full, autocorrelation(full));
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
