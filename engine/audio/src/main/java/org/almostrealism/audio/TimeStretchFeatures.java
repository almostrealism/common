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
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.time.BandLimitedResampler;
import org.almostrealism.time.ResynthesisFeatures;
import org.almostrealism.time.StreamingPhaseVocoder;
import org.almostrealism.time.TemporalFeatures;

import java.util.concurrent.atomic.AtomicInteger;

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
 * istft}. Each channel runs through a {@link StreamingPhaseVocoder}, which performs exactly that
 * pipeline in fixed-size blocks of frames, so a clip of any length is stretched with the same
 * compiled kernels, the same device memory and the same cost per second.</p>
 *
 * <h2>Pitch-shift is time-stretch plus resample</h2>
 * <p>A pitch-shift of {@code s} semitones is a time-stretch by {@code alpha = 2^(s/12)} followed by
 * a resample back to the original length: the stretch changes duration without touching pitch, and
 * resampling the stretched clip by {@code alpha} both restores the duration and multiplies every
 * frequency by {@code alpha}. The resample is a {@link BandLimitedResampler}, a windowed-sinc
 * interpolator whose pass band ends below the lower of the two Nyquist frequencies, so an upward
 * shift (which reads the stretched clip at fewer samples than it has) removes the content the shift
 * carries above the Nyquist frequency instead of folding it back into the band, as linear
 * interpolation would.</p>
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
	 * Time-stretches audio by a ratio with explicit STFT settings. The result has
	 * {@code round(frames * synthesisHop / analysisHop)} frames, and source time {@code t} sits at
	 * {@code t * synthesisHop / analysisHop} in it. {@code fftSize} is the largest frame used: a
	 * source shorter than two frames is analysed with a frame halved until it spans two, at the
	 * same overlap, so that a short clip is re-timed rather than only trimmed or padded.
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
		return stretch(source, ratio, fftSize, overlap);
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
	 * <p>The result has exactly the source's frame count, and each source instant keeps its
	 * position. The intermediate stretch places source time {@code t} at {@code alpha' * t}, where
	 * {@code alpha'} is the integer-hop ratio {@code synthesisHop / analysisHop} closest to
	 * {@code alpha}, and its length is the source length scaled by {@code alpha'}. The resampling
	 * rate is chosen to map that length back onto the source length, so it undoes {@code alpha'}
	 * exactly and a transient returns to within a sample of {@code t}; resampling by
	 * {@code alpha} itself would leave a drift of {@code (alpha'/alpha - 1) * t}, about 15 samples
	 * after 18000 frames at -7 semitones. The pitch is therefore multiplied by {@code alpha'}, which
	 * differs from {@code alpha} only by the rounding of the synthesis hop. The integer resampling
	 * rate can still leave the resampled length a frame or so from the source length, so it is
	 * cropped, or zero-extended at the end, to the source length.</p>
	 *
	 * <p>A source shorter than two frames of {@link #DEFAULT_FFT_SIZE} is analysed with a halved
	 * frame (see {@link #timeStretch(WaveData, double, int, int)}). The stretched length, and so the
	 * resampling rate and the pitch factor {@code alpha'}, are unchanged, but the content inside it
	 * is re-timed at the halved hops' integer ratio, which may differ from {@code alpha'} by up to
	 * 2%. For such a clip a source instant {@code t} therefore returns to within {@code 0.02 * t} of
	 * {@code t} rather than within a sample: at most about 80 samples, since the clip is shorter
	 * than {@code 2 * DEFAULT_FFT_SIZE} frames.</p>
	 *
	 * @param source the audio to shift
	 * @param alpha  the frequency ratio; must be positive and finite
	 * @return a new {@link WaveData} of the pitch-shifted audio at the source sample rate
	 * @throws IllegalArgumentException if {@code alpha} is not positive and finite, is rejected by
	 *                                  {@link #timeStretch(WaveData, double)}, or gives a resampling
	 *                                  rate beyond the {@code int} range
	 */
	default WaveData pitchShiftRatio(WaveData source, double alpha) {
		if (!(alpha > 0) || !Double.isFinite(alpha)) {
			throw new IllegalArgumentException("Pitch-shift ratio must be positive and finite, not " + alpha);
		}

		int sampleRate = source.getSampleRate();
		WaveData stretched = timeStretch(source, alpha);
		try {
			int channels = source.getChannelCount();
			int frames = source.getFrameCount();
			long rate = Math.max(1, Math.round(
					sampleRate * (double) Math.max(1, frames) / stretched.getFrameCount()));
			if (rate > Integer.MAX_VALUE) {
				throw new IllegalArgumentException("Pitch-shift ratio " + alpha + " gives resampling rate " +
						rate + ", outside the integer range for sample rate " + sampleRate);
			}
			int resampleRate = (int) rate;
			int outFrames = WaveData.resampledFrameCount(stretched.getFrameCount(), sampleRate, resampleRate);
			int copy = Math.min(outFrames, frames);

			BandLimitedResampler resampler = new BandLimitedResampler(sampleRate, resampleRate);
			TraversalPolicy channelShape = shape(frames);
			PackedCollection output =
					new PackedCollection(channels == 1 ? channelShape : shape(channels, frames));

			for (int ch = 0; ch < channels; ch++) {
				try (PackedCollection resampled = resampler.resample(stretched.getChannelData(ch), outFrames)) {
					pad(channelShape, c(resampled.range(shape(copy), 0)), 0)
							.into(output.range(channelShape.traverseEach(), ch * frames)).evaluate();
				}
			}
			return new WaveData(output, sampleRate);
		} finally {
			stretched.destroy();
		}
	}

	/**
	 * Re-times every channel with a {@link StreamingPhaseVocoder}, the block-wise
	 * {@code stft -> phaseVocoder -> istft} pipeline that both {@link #timeStretch} and
	 * {@link #pitchShift} use, assembling the reconstructed channels into a {@link WaveData} at the
	 * source sample rate.
	 *
	 * <h3>Block-wise, at a flat cost per second</h3>
	 * <p>Each channel is pushed through the stream, which analyses, re-phases and overlap-adds a
	 * fixed number of frames at a time with kernels compiled once per frame size and hop pair, and
	 * carries the wrapped synthesis phase and the overlap-add tail from one block to the next on the
	 * device. The cost per second of audio and the device memory the stretch holds therefore do not
	 * depend on the clip's length, and a clip of any length reuses the same kernels. The result is
	 * the whole-signal {@code stft -> phaseVocoder -> istft} of the clip, up to rounding (see
	 * {@link StreamingPhaseVocoder}). The only host work is copying each channel into the stream and
	 * each completed block into the result.</p>
	 *
	 * <h3>Centred analysis</h3>
	 * <p>The analysis frames are centred on the source positions {@code k * analysisHop}, so every
	 * source sample, including the first and the last, lies under the centre region of several
	 * frames, and the stream drops the half-frame delay of the analysis window from its output. Source
	 * time {@code t} is therefore at {@code t * synthesisHop / analysisHop} in the result, rather
	 * than displaced by {@code N/2 * (1 - ratio)}. The result has exactly
	 * {@code round(frames * synthesisHop / analysisHop)} frames (at least one), computed from the
	 * requested hops {@code fftSize / overlap} and {@code round(fftSize / overlap * ratio)} even when
	 * a short source is analysed with a smaller frame, so the duration never depends on that choice.</p>
	 *
	 * <h3>Short sources</h3>
	 * <p>A phase vocoder re-times only what changes from one frame to the next: the phase
	 * propagation keeps a sound that lies wholly inside every analysis window at the same output
	 * position, so a clip shorter than the window would have its length changed but its content
	 * left where it was. The frame size is therefore reduced (see {@link #analysisFrameSize}) until
	 * the source spans at least two frames, keeping the overlap, so that a short clip is analysed as
	 * the quasi-stationary signal the method assumes and is re-timed like any other.</p>
	 *
	 * <p>The returned {@link WaveData} owns a fresh buffer that never shares memory with the source
	 * or with the stream, whose buffers are released once each channel is done; the caller's source
	 * is never released.</p>
	 *
	 * @param source  the audio to re-time
	 * @param ratio   the duration ratio, already validated for {@code fftSize} and {@code overlap}
	 * @param fftSize the requested STFT frame size
	 * @param overlap the STFT overlap factor
	 * @return the re-timed audio at the source sample rate
	 * @throws IllegalArgumentException if the stretched length exceeds the integer range
	 */
	private WaveData stretch(WaveData source, double ratio, int fftSize, int overlap) {
		int sourceFrames = source.getFrameCount();
		int channels = source.getChannelCount();
		int frameSize = analysisFrameSize(sourceFrames, ratio, fftSize, overlap);
		int analysisHop = frameSize / overlap;
		int synthesisHop = (int) Math.round(analysisHop * ratio);

		long outLength = stretchedLength(sourceFrames, fftSize / overlap, ratio);
		if (outLength * channels > Integer.MAX_VALUE) {
			throw new IllegalArgumentException("Stretched length " + outLength + " x " + channels +
					" channels exceeds the supported buffer size");
		}

		int length = (int) outLength;
		PackedCollection output = new PackedCollection(channels == 1 ? shape(length) : shape(channels, length));
		for (int ch = 0; ch < channels; ch++) {
			AtomicInteger written = new AtomicInteger(ch * length);
			try (StreamingPhaseVocoder stream = new StreamingPhaseVocoder(frameSize, analysisHop, synthesisHop,
					block -> output.setFrom(written.getAndAdd(block.getMemLength()), block))) {
				stream.push(source.getChannelData(ch));
				stream.finish(length);
			}
		}
		return new WaveData(output, source.getSampleRate());
	}

	/**
	 * Returns the analysis frame size for a source of {@code sourceFrames} samples: the requested
	 * {@code fftSize}, halved while the source is shorter than two frames, as long as the halved
	 * frame still holds at least one sample per overlap and its hop still stretches to a synthesis
	 * hop of at least one sample. Sources of at least {@code 2 * fftSize} samples keep
	 * {@code fftSize}. The overlap, and so the ratio of the synthesis hop to the frame, is unchanged,
	 * which keeps the halved hop within the {@code frameSize / 2} limit that {@link #timeStretch}
	 * validated for {@code fftSize}.
	 *
	 * <p>The output length is always the one the requested hops give (see {@link #stretch}); a
	 * halved hop only changes how the content inside it is re-timed. Two further conditions stop the
	 * halving. A hop of a few samples rounds the synthesis hop so coarsely that its ratio drifts
	 * from the requested one (an analysis hop of 1 stretched by 0.5 rounds to a synthesis hop of 1, a
	 * ratio of 1), so a halved hop whose ratio differs from the requested hops' ratio by more than
	 * 2% is not used. Ordinary ratios such as 1.3 or 0.7 move by a fraction of a percent as the hop
	 * halves and stay well inside that tolerance, which is why it is a tolerance and not exact
	 * equality of the output lengths. And the halved reconstruction, after the {@code frameSize / 2}
	 * samples that {@link #stretch} drops, must still hold the requested output length.</p>
	 *
	 * @param sourceFrames the number of source samples
	 * @param ratio        the duration ratio
	 * @param fftSize      the requested frame size, a power of two
	 * @param overlap      the overlap factor, which divides {@code fftSize}
	 * @return the frame size to analyse the source with, a power of two no larger than {@code fftSize}
	 */
	private int analysisFrameSize(int sourceFrames, double ratio, int fftSize, int overlap) {
		int requestedHop = fftSize / overlap;
		double requestedRatio = Math.round(requestedHop * ratio) / (double) requestedHop;
		long requestedLength = stretchedLength(sourceFrames, requestedHop, ratio);
		double tolerance = 0.02;

		int frameSize = fftSize;
		while (2L * frameSize > sourceFrames && frameSize / 2 >= overlap) {
			int halvedFrame = frameSize / 2;
			int halvedHop = halvedFrame / overlap;
			long halvedSynthesisHop = Math.round(halvedHop * ratio);
			double drift = Math.abs(halvedSynthesisHop / (double) halvedHop - requestedRatio) / requestedRatio;
			long halvedSteps = (sourceFrames + (long) halvedHop - 1) / halvedHop;
			if (halvedSynthesisHop < 1 || drift > tolerance
					|| halvedSteps * halvedSynthesisHop + halvedFrame / 2 < requestedLength) {
				break;
			}
			frameSize = halvedFrame;
		}
		return frameSize;
	}

	/**
	 * Returns the output length of a stretch of {@code sourceFrames} samples analysed with
	 * {@code analysisHop}: {@code round(sourceFrames * synthesisHop / analysisHop)}, at least one,
	 * where {@code synthesisHop} is {@code analysisHop * ratio} rounded to an integer.
	 *
	 * @param sourceFrames the number of source samples
	 * @param analysisHop  the analysis hop, in samples
	 * @param ratio        the duration ratio
	 * @return the stretched length, in samples
	 */
	private static long stretchedLength(int sourceFrames, int analysisHop, double ratio) {
		long synthesisHop = Math.round(analysisHop * ratio);
		return Math.max(1, Math.round(sourceFrames * (double) synthesisHop / analysisHop));
	}
}
