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

package org.almostrealism.audio;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.time.ResynthesisFeatures;
import org.almostrealism.time.TemporalFeatures;
import org.almostrealism.time.computations.WindowComputation;

/**
 * Audio-facing time-stretch and pitch-shift primitives over {@link WaveData}. Time-stretch changes
 * a clip's duration (and so its tempo) by a ratio without changing its pitch; pitch-shift changes
 * its pitch by a number of semitones without changing its duration. Both run in the preview and
 * render paths: a {@link WaveData} in, a new {@link WaveData} out at the same sample rate.
 *
 * <p>These are thin audio wrappers over the domain-agnostic {@link ResynthesisFeatures}
 * phase-vocoder core: each channel is analysed with a {@linkplain TemporalFeatures#stft Short-Time
 * Fourier Transform}, re-phased by {@link ResynthesisFeatures#phaseVocoder phaseVocoder} for the
 * target hop ratio, and resynthesised by the COLA-normalised {@link ResynthesisFeatures#istft
 * istft}. The whole per-channel pipeline is one computation graph, evaluated once at the method's
 * host boundary (a {@link WaveData} is the boundary at which a result leaves the graph).</p>
 *
 * <h2>Pitch-shift is time-stretch plus resample</h2>
 * <p>A pitch-shift of {@code s} semitones is a time-stretch by {@code alpha = 2^(s/12)} followed by
 * a resample back to the original length: the stretch changes duration without touching pitch, and
 * resampling the stretched clip by {@code alpha} both restores the duration and multiplies every
 * frequency by {@code alpha}. The resample reuses {@link WaveData#resample}, which interpolates
 * linearly with no anti-aliasing, so an upward shift (which downsamples) can fold content above the
 * target Nyquist frequency; a higher-quality resampler is a tracked follow-up.</p>
 *
 * <h2>Multi-channel and stereo</h2>
 * <p>Each channel is stretched with the same analysis, hop and window, so a stereo image is
 * re-timed coherently. v1 does not cross-lock the channels' phases; that refinement is a follow-up
 * and does not change this contract.</p>
 *
 * @author Michael Murray
 */
public interface TimeStretchFeatures extends ResynthesisFeatures {

	/** The default STFT frame size for the audio primitives (a power of two). */
	int DEFAULT_FFT_SIZE = 2048;

	/** The default STFT overlap factor; the analysis hop is {@code fftSize / overlap}. */
	int DEFAULT_OVERLAP = 4;

	/**
	 * Time-stretches audio by a ratio using the default STFT settings: the output duration is
	 * {@code ratio} times the input duration, at the same sample rate and pitch. The frame size is
	 * {@link #DEFAULT_FFT_SIZE} and the overlap is {@link #DEFAULT_OVERLAP}, doubled as needed when a
	 * large ratio needs more overlap to keep every output sample covered by at least two synthesis
	 * frames.
	 *
	 * @param source the audio to stretch
	 * @param ratio  the duration ratio ({@code 2.0} is twice as long / half tempo); must be positive
	 * @return a new {@link WaveData} of the stretched audio at the source sample rate
	 * @throws IllegalArgumentException if {@code ratio} is not positive and finite, or is too large
	 *                                  for any overlap of the default frame size to cover
	 */
	default WaveData timeStretch(WaveData source, double ratio) {
		return timeStretch(source, ratio, DEFAULT_FFT_SIZE, coveringOverlap(DEFAULT_FFT_SIZE, ratio));
	}

	/**
	 * Returns the smallest overlap, starting at {@link #DEFAULT_OVERLAP} and doubling, for which a
	 * stretch by {@code ratio} gives a synthesis hop of at most {@code fftSize / 2}, the largest hop
	 * {@link #timeStretch(WaveData, double, int, int)} accepts. A ratio too large for any overlap
	 * up to {@code fftSize} (or one that is not positive and finite) yields an overlap that
	 * {@code timeStretch} rejects, so the error is reported there with the offending settings.
	 *
	 * @param fftSize the STFT frame size (a power of two)
	 * @param ratio   the duration ratio
	 * @return the overlap factor to use for {@code ratio}
	 */
	private int coveringOverlap(int fftSize, double ratio) {
		int overlap = DEFAULT_OVERLAP;
		while (overlap < fftSize && Math.round((fftSize / overlap) * ratio) > fftSize / 2) {
			overlap *= 2;
		}
		return overlap;
	}

	/**
	 * Time-stretches audio by a ratio with explicit STFT settings.
	 *
	 * @param source  the audio to stretch
	 * @param ratio   the duration ratio; must be positive and finite
	 * @param fftSize the STFT frame size (a power of two)
	 * @param overlap the STFT overlap factor; the analysis hop is {@code fftSize / overlap}
	 * @return a new {@link WaveData} of the stretched audio at the source sample rate
	 * @throws IllegalArgumentException if {@code ratio} is not positive and finite, {@code fftSize}
	 *                                  is not a positive power of two, {@code overlap} does not
	 *                                  divide {@code fftSize}, {@code ratio * fftSize / overlap}
	 *                                  does not round to a positive integer synthesis hop of at most
	 *                                  {@code fftSize / 2}, or the stretched audio would exceed the
	 *                                  integer buffer range
	 */
	default WaveData timeStretch(WaveData source, double ratio, int fftSize, int overlap) {
		if (!(ratio > 0) || !Double.isFinite(ratio)) {
			throw new IllegalArgumentException("Time-stretch ratio must be positive and finite, not " + ratio);
		}
		if (fftSize <= 0 || Integer.bitCount(fftSize) != 1) {
			throw new IllegalArgumentException("FFT size must be a positive power of two, not " + fftSize);
		}
		if (overlap <= 0 || fftSize % overlap != 0) {
			throw new IllegalArgumentException("Overlap " + overlap + " must divide FFT size " + fftSize);
		}

		int analysisHop = fftSize / overlap;
		long synthesisHop = Math.round(analysisHop * ratio);
		if (synthesisHop < 1 || synthesisHop > Integer.MAX_VALUE) {
			throw new IllegalArgumentException("Time-stretch ratio " + ratio +
					" cannot be represented by an integer synthesis hop for analysis hop " + analysisHop);
		}
		if (synthesisHop > fftSize / 2) {
			throw new IllegalArgumentException("Time-stretch ratio " + ratio + " gives synthesis hop " +
					synthesisHop + ", more than half of FFT size " + fftSize +
					"; increase the overlap so synthesis frames cover every output sample");
		}
		return stretch(source, fftSize, analysisHop, (int) synthesisHop);
	}

	/**
	 * Pitch-shifts audio by a number of semitones using the default STFT settings: the pitch is
	 * multiplied by {@code 2^(semitones/12)} while the duration and sample rate are preserved.
	 *
	 * @param source    the audio to shift
	 * @param semitones the shift in semitones (fractional allowed; negative shifts down)
	 * @return a new {@link WaveData} of the pitch-shifted audio at the source sample rate
	 * @throws IllegalArgumentException if {@code semitones} is not finite, or the resulting ratio is
	 *                                  rejected by {@link #pitchShiftRatio}
	 */
	default WaveData pitchShift(WaveData source, double semitones) {
		if (!Double.isFinite(semitones)) {
			throw new IllegalArgumentException("Pitch-shift semitones must be finite, not " + semitones);
		}
		return pitchShiftRatio(source, Math.pow(2.0, semitones / 12.0));
	}

	/**
	 * Pitch-shifts audio by a frequency ratio (for callers who think in ratios or cents rather than
	 * semitones): the pitch is multiplied by {@code alpha} while the duration is preserved.
	 *
	 * <p>The result has exactly the source's frame count. The intermediate stretch has the
	 * frame-quantised length {@code (numFrames-1)*synthesisHop + fftSize} rather than
	 * {@code alpha} times the source length, so its resampled form is cropped, or zero-extended at
	 * the end, to the source length.</p>
	 *
	 * @param source the audio to shift
	 * @param alpha  the frequency ratio; must be positive and finite
	 * @return a new {@link WaveData} of the pitch-shifted audio at the source sample rate
	 * @throws IllegalArgumentException if {@code alpha} is not positive and finite, or if
	 *                                  {@code sampleRate / alpha} does not round to a positive
	 *                                  {@code int} resampling rate
	 */
	default WaveData pitchShiftRatio(WaveData source, double alpha) {
		if (!(alpha > 0) || !Double.isFinite(alpha)) {
			throw new IllegalArgumentException("Pitch-shift ratio must be positive and finite, not " + alpha);
		}

		int sampleRate = source.getSampleRate();
		long targetRate = Math.round(sampleRate / alpha);
		if (targetRate < 1 || targetRate > Integer.MAX_VALUE) {
			throw new IllegalArgumentException("Pitch-shift ratio " + alpha +
					" gives a resampling rate outside the integer range for sample rate " + sampleRate);
		}

		WaveData stretched = timeStretch(source, alpha);
		try {
			int channels = source.getChannelCount();
			int frames = source.getFrameCount();
			int outFrames = WaveData.resampledFrameCount(stretched.getFrameCount(), sampleRate, (int) targetRate);
			int copy = Math.min(outFrames, frames);

			// resample allocates a fresh buffer only when the rate actually changes; at an
			// identity rate it returns an alias of stretched, which must not be destroyed here
			boolean resamples = (int) targetRate != sampleRate;
			TraversalPolicy channelShape = shape(frames);
			PackedCollection output =
					new PackedCollection(channels == 1 ? channelShape : shape(channels, frames));

			for (int ch = 0; ch < channels; ch++) {
				WaveData resampled = stretched.resample(ch, (int) targetRate);
				pad(channelShape, c(resampled.getData().range(shape(copy), 0)), 0)
						.into(output.range(channelShape.traverseEach(), ch * frames)).evaluate();
				if (resamples) resampled.destroy();
			}
			return new WaveData(output, sampleRate);
		} finally {
			stretched.destroy();
		}
	}

	/**
	 * Builds and evaluates the per-channel {@code stft -> phaseVocoder -> istft} pipeline that both
	 * {@link #timeStretch} and {@link #pitchShift} use, assembling the reconstructed channels into a
	 * {@link WaveData} at the source sample rate. The stretch factor is {@code synthesisHop /
	 * analysisHop} and a source of at least one analysis frame yields
	 * {@code (numFrames-1)*synthesisHop + fftSize} frames. A source shorter than one analysis frame
	 * is zero-padded to one frame for analysis, and the result is trimmed back towards the stretched
	 * length of the original source, {@code round(frames * synthesisHop / analysisHop)} (clamped to
	 * {@code [1, fftSize]}). A single analysis frame gives the phase vocoder nothing to re-time, so
	 * such a sub-frame source has its length adjusted but its content reconstructed at the original
	 * timing (a stretch truncates or zero-extends rather than re-timing the spectrum); an upward
	 * stretch whose requested length exceeds {@code fftSize} is capped at {@code fftSize}. This is a
	 * known limitation for clips shorter than {@code fftSize}.
	 *
	 * <p>The padded copy of a sub-frame source is released once the result has been reconstructed
	 * (see {@link WaveData#withMinimumFrames}); the caller's source is never released.</p>
	 *
	 * @param source       the audio to re-time
	 * @param fftSize      the STFT frame size
	 * @param analysisHop  the analysis hop, in samples
	 * @param synthesisHop the synthesis hop, in samples
	 * @return the re-timed audio at the source sample rate
	 * @throws IllegalArgumentException if the stretched length exceeds the integer range
	 */
	private WaveData stretch(WaveData source, int fftSize, int analysisHop, int synthesisHop) {
		return source.withMinimumFrames(fftSize, work ->
				stretchPadded(source.getFrameCount(), work, fftSize, analysisHop, synthesisHop));
	}

	/**
	 * Re-times audio that already spans at least one analysis frame, trimming the result towards
	 * the stretched length of the original (unpadded) source when {@code work} was padded. The
	 * returned {@link WaveData} never shares memory with {@code work}, and every per-channel
	 * intermediate that is copied into a multi-channel result is released after the copy.
	 *
	 * @param sourceFrames the frame count of the original source, before any padding
	 * @param work         the source audio, padded to at least {@code fftSize} frames
	 * @param fftSize      the STFT frame size
	 * @param analysisHop  the analysis hop, in samples
	 * @param synthesisHop the synthesis hop, in samples
	 * @return the re-timed audio at the source sample rate
	 * @throws IllegalArgumentException if the stretched length exceeds the integer range
	 */
	private WaveData stretchPadded(int sourceFrames, WaveData work, int fftSize,
								   int analysisHop, int synthesisHop) {
		boolean padded = sourceFrames < work.getFrameCount();
		int sampleRate = work.getSampleRate();
		int channels = work.getChannelCount();
		int numFrames = TemporalFeatures.computeNumFrames(work.getFrameCount(), fftSize, analysisHop);

		long synthesized = (numFrames - 1) * (long) synthesisHop + fftSize;
		if (synthesized * channels > Integer.MAX_VALUE) {
			throw new IllegalArgumentException("Stretched length " + synthesized + " x " + channels +
					" channels exceeds the supported buffer size");
		}

		int outLength = (int) synthesized;
		if (padded) {
			long requested = Math.round(sourceFrames * (double) synthesisHop / analysisHop);
			outLength = (int) Math.max(1, Math.min(synthesized, requested));
		}

		TraversalPolicy channelShape = shape(outLength);
		if (channels == 1) {
			PackedCollection reconstructed = stretchChannel(work, 0, fftSize, analysisHop, synthesisHop, numFrames);
			return new WaveData(reconstructed.range(channelShape, 0), sampleRate);
		}

		PackedCollection output = new PackedCollection(shape(channels, outLength));
		for (int ch = 0; ch < channels; ch++) {
			PackedCollection reconstructed = stretchChannel(work, ch, fftSize, analysisHop, synthesisHop, numFrames);
			c(reconstructed.range(channelShape, 0))
					.into(output.range(channelShape.traverseEach(), ch * outLength)).evaluate();
			reconstructed.destroy();
		}
		return new WaveData(output, sampleRate);
	}

	/**
	 * Builds and evaluates the {@code stft -> phaseVocoder -> istft} graph for one channel, returning
	 * the reconstructed samples. The graph is evaluated through the optimizing path (plain
	 * {@link org.almostrealism.collect.CollectionProducer#evaluate()}), which isolates the STFT, the
	 * phase-propagation scan and the overlap-add reductions into their own kernels; evaluating
	 * without optimisation would embed each reduction in every consumer and fail to compile.
	 *
	 * @param work         the (possibly padded) source audio
	 * @param channel      the channel to process
	 * @param fftSize      the STFT frame size
	 * @param analysisHop  the analysis hop, in samples
	 * @param synthesisHop the synthesis hop, in samples
	 * @param numFrames    the number of analysis frames
	 * @return the reconstructed channel samples, shaped {@code [(numFrames-1)*synthesisHop + fftSize]}
	 */
	private PackedCollection stretchChannel(WaveData work, int channel, int fftSize,
											int analysisHop, int synthesisHop, int numFrames) {
		CollectionProducer frames = stft(fftSize, analysisHop, WindowComputation.Type.HANN,
				c(work.getChannelData(channel)), numFrames);
		CollectionProducer synthesis = phaseVocoder(frames, analysisHop, synthesisHop);
		return istft(synthesis, WindowComputation.Type.HANN, synthesisHop).evaluate();
	}
}
