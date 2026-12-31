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

package org.almostrealism.time;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.MatrixFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.time.computations.WindowComputation;

/**
 * Signal-resynthesis transforms that invert and re-time a {@linkplain TemporalFeatures#stft
 * Short-Time Fourier Transform}: a phase-preserving, overlap-add inverse STFT normalised by its
 * own window sum (the "constant overlap-add", or COLA, correction), and a phase-vocoder
 * time-stretch core that re-times a spectrogram by resampling its frame positions and propagating
 * the instantaneous-frequency phase so that pitch is preserved.
 *
 * <p>These are domain-agnostic frequency-domain operations: every method builds and returns a
 * {@link CollectionProducer} and evaluates nothing on the host, so they compose with
 * {@link TemporalFeatures#stft stft}, {@link TemporalFeatures#ifft ifft} and
 * {@link WindowComputation} into one computation graph. They live beside {@link TemporalFeatures}
 * rather than in any audio module because they are signal transforms, not audio-specific
 * processing; the audio-facing time-stretch and pitch-shift primitives are built on top of them.</p>
 *
 * <h2>Why the window-sum normalisation matters</h2>
 * <p>A plain overlap-add of windowed frames reconstructs {@code signal[n]} scaled by
 * {@code sum_t w_a[n - t*H] * w_s[n - t*H]}, the overlap-added product of the analysis and
 * synthesis windows at that sample. Unless the hop {@code H} divides the window length so that
 * this sum is exactly constant, the reconstructed amplitude ripples across each overlap. The
 * inverse STFT here divides the overlap-add accumulator by that window sum (computed from the
 * squared synthesis window, which equals {@code w_a * w_s} when analysis and synthesis use the
 * same window), so the reconstruction is flat for any window and hop rather than only for a
 * COLA-exact pair. The denominator is floored by a small epsilon at the signal ends, where only
 * part of a window covers a sample, so the division never produces a {@code NaN}.</p>
 *
 * @author Michael Murray
 */
public interface ResynthesisFeatures extends TemporalFeatures {

	/** The epsilon that floors the window-sum denominator so the overlap-add division is finite. */
	double COLA_EPSILON = 1e-6;

	/**
	 * The spectral-flux onset threshold, as a multiple of a signal's mean spectral flux: a frame
	 * whose flux exceeds this multiple of the mean is treated as a transient onset and resets the
	 * synthesis phase. The multiple is conservative so that steady tonal material, whose flux is
	 * roughly uniform, does not trigger spurious resets.
	 */
	double ONSET_FLUX_FACTOR = 4.0;

	/**
	 * Computes the inverse Short-Time Fourier Transform with a Hann synthesis window.
	 *
	 * @param frames  the synthesis spectra, shaped {@code [numFrames, fftSize, 2]} (interleaved
	 *                real/imaginary), as produced by {@link TemporalFeatures#stft stft}
	 * @param hopSize the synthesis hop, in samples
	 * @return a producer for the reconstructed real signal, shaped {@code [(numFrames-1)*hopSize + fftSize]}
	 */
	default CollectionProducer istft(Producer<PackedCollection> frames, int hopSize) {
		return istft(frames, WindowComputation.Type.HANN, hopSize);
	}

	/**
	 * Computes the inverse Short-Time Fourier Transform with a COLA-normalised overlap-add.
	 *
	 * <p>Each frame is inverse-transformed, its real part is taken (the projection onto real
	 * signals, which is exact for a conjugate-symmetric spectrum and the standard reconstruction
	 * for a phase-modified one), windowed by the synthesis window and overlap-added at the given
	 * hop. The accumulator is then divided, sample by sample, by the overlap-added squared
	 * synthesis window, so that an identity {@code stft -> istft} with matching windows reconstructs
	 * the original signal exactly within the frames that are fully covered by the analysis.</p>
	 *
	 * <p>The whole transform is one computation graph: one batched inverse FFT, one element-wise
	 * windowing, and one gather-and-reduce for the overlap-add, with no per-frame kernel. Each
	 * output sample sums the (at most {@code ceil(fftSize/hopSize)}) frames that cover it.</p>
	 *
	 * @param frames     the synthesis spectra, shaped {@code [numFrames, fftSize, 2]}
	 * @param windowType the synthesis window function (the same type used for analysis)
	 * @param hopSize    the synthesis hop, in samples
	 * @return a producer for the reconstructed real signal, shaped {@code [(numFrames-1)*hopSize + fftSize]}
	 * @throws IllegalArgumentException if {@code frames} is not shaped {@code [numFrames, fftSize, 2]}
	 *                                  or {@code hopSize} is not positive
	 */
	default CollectionProducer istft(Producer<PackedCollection> frames,
													   WindowComputation.Type windowType,
													   int hopSize) {
		TraversalPolicy shape = shape(frames);
		if (shape.getDimensions() != 3 || shape.length(2) != 2) {
			throw new IllegalArgumentException(
					"istft frames must be shaped [numFrames, fftSize, 2], not " + shape);
		}
		if (hopSize <= 0) {
			throw new IllegalArgumentException("Hop size must be positive: " + hopSize);
		}

		int numFrames = shape.length(0);
		int fftSize = shape.length(1);
		int overlaps = (fftSize + hopSize - 1) / hopSize;
		int outputLength = (numFrames - 1) * hopSize + fftSize;

		CollectionProducer timeFrames =
				realPart(ifft(fftSize, frames).reshape(shape(numFrames, fftSize, 2)));
		CollectionProducer win = window(windowType, fftSize);
		CollectionProducer windowed =
				multiply(timeFrames, repeat(0, numFrames, win)).reshape(shape(numFrames * fftSize));
		CollectionProducer winSq =
				win.multiply(win).reshape(shape(fftSize));

		return overlapAdd(windowed, winSq, numFrames, fftSize, hopSize, overlaps, outputLength);
	}

	/**
	 * Re-phases a spectrogram for a phase-vocoder time-stretch: given analysis spectra sampled at
	 * {@code analysisHop} and a target {@code synthesisHop}, produces synthesis spectra with the
	 * same magnitudes but phases propagated so that, when overlap-added at {@code synthesisHop} by
	 * {@link #istft}, every partial keeps its original frequency while the signal's duration is
	 * scaled by {@code synthesisHop / analysisHop}.
	 *
	 * <p>For each bin the phase advance between consecutive frames is compared with the advance a
	 * bin-centre frequency would produce over the analysis hop; the difference, wrapped to the
	 * principal interval, is the bin's instantaneous-frequency deviation. The true per-hop phase
	 * increment (deviation plus the bin-centre advance) is accumulated along the frame axis with a
	 * per-bin {@link MatrixFeatures#cumulativeRowSum cumulative sum} and scaled by the hop ratio to
	 * give the synthesis phase, starting from the first frame's measured phase. The magnitudes are
	 * carried over unchanged. Everything is one computation graph — magnitude, phase, principal-value
	 * wrapping, the frame-axis scan and the complex reconstruction — with no host loop.</p>
	 *
	 * <p>Transients are handled with a hop reset: a spectral-flux onset detector marks the frames
	 * whose magnitude rises sharply, and at each such frame the synthesis phase is reset to the
	 * measured analysis phase rather than continuing to accumulate, which confines the smearing of a
	 * percussive attack to about one hop. The detector is conservative (see {@link #ONSET_FLUX_FACTOR}),
	 * so steady tonal material does not trigger resets and propagates exactly as a plain phase
	 * vocoder would. It does not yet lock the phases of a spectral peak's side bins to the peak
	 * (which would further reduce "phasiness" on tonal material); that refinement layers on top
	 * without changing this contract.</p>
	 *
	 * @param frames       the analysis spectra, shaped {@code [numFrames, fftSize, 2]}
	 * @param analysisHop  the hop, in samples, at which {@code frames} were analysed
	 * @param synthesisHop the hop, in samples, at which the result will be overlap-added
	 * @return the synthesis spectra, shaped {@code [numFrames, fftSize, 2]}
	 * @throws IllegalArgumentException if {@code frames} is not shaped {@code [numFrames, fftSize, 2]}
	 *                                  or either hop is not positive
	 */
	default CollectionProducer phaseVocoder(Producer<PackedCollection> frames,
											int analysisHop, int synthesisHop) {
		TraversalPolicy shape = shape(frames);
		if (shape.getDimensions() != 3 || shape.length(2) != 2) {
			throw new IllegalArgumentException(
					"phaseVocoder frames must be shaped [numFrames, fftSize, 2], not " + shape);
		}
		if (analysisHop <= 0 || synthesisHop <= 0) {
			throw new IllegalArgumentException(
					"Hops must be positive: analysis " + analysisHop + ", synthesis " + synthesisHop);
		}

		int numFrames = shape.length(0);
		int fftSize = shape.length(1);
		double ratio = (double) synthesisHop / analysisHop;

		CollectionProducer mag = complexMagnitude(frames);
		CollectionProducer framePhase = c(phase(frames)).reshape(shape(numFrames * fftSize));

		TraversalPolicy flat = shape(numFrames * fftSize);
		CollectionProducer frameIndex = gridIndex(shape(numFrames, fftSize), 0).reshape(flat);
		CollectionProducer binIndex = gridIndex(shape(numFrames, fftSize), 1).reshape(flat);
		CollectionProducer previousFrame =
				greaterThan(frameIndex, c(0.5), frameIndex.subtract(c(1.0)), c(0.0));
		CollectionProducer previousIndex = previousFrame.multiply(c((double) fftSize)).add(binIndex);
		CollectionProducer previousPhase = c(shape(numFrames * fftSize), framePhase, previousIndex);

		CollectionProducer binAdvance = binIndex.multiply(c(2.0 * Math.PI / fftSize * analysisHop));
		CollectionProducer deviation = framePhase.subtract(previousPhase).subtract(binAdvance);
		CollectionProducer twoPi = c(2.0 * Math.PI);
		CollectionProducer wrapped =
				deviation.subtract(twoPi.multiply(floor(deviation.divide(twoPi).add(c(0.5)))));
		CollectionProducer firstFrameMask = greaterThan(frameIndex, c(0.5), c(1.0), c(0.0));
		CollectionProducer increment = wrapped.add(binAdvance).multiply(firstFrameMask);

		CollectionProducer cumulative = c(cumulativeRowSum(increment.reshape(shape(numFrames, fftSize))))
				.reshape(shape(numFrames * fftSize));
		CollectionProducer segmentStart = onsetSegmentStart(mag, previousIndex, numFrames, fftSize);

		// hold the analysis phase and the accumulated phase at the most recent onset frame, so the
		// synthesis phase restarts from the measured phase at each transient and accumulates only
		// within the current segment
		CollectionProducer segmentStartPerElement = c(shape(numFrames * fftSize), segmentStart, frameIndex);
		CollectionProducer heldIndex = segmentStartPerElement.multiply(c((double) fftSize)).add(binIndex);
		CollectionProducer heldPhase = c(shape(numFrames * fftSize), framePhase, heldIndex);
		CollectionProducer heldCumulative = c(shape(numFrames * fftSize), cumulative, heldIndex);
		CollectionProducer synthesisPhase =
				heldPhase.add(cumulative.subtract(heldCumulative).multiply(c(ratio)));

		CollectionProducer magnitudes = c(mag).reshape(shape(numFrames * fftSize));
		CollectionProducer re = magnitudes.multiply(cos(synthesisPhase));
		CollectionProducer im = magnitudes.multiply(sin(synthesisPhase));
		return complexFromParts(re, im).reshape(shape(numFrames, fftSize, 2));
	}

	/**
	 * Computes, for each frame, the index of the most recent transient-onset frame at or before it
	 * (its segment start), from a spectral-flux onset detector. The flux of a frame is the sum over
	 * bins of the positive magnitude change from the previous frame; a frame is an onset when its
	 * flux exceeds {@link #ONSET_FLUX_FACTOR} times the mean flux, and frame 0 is always an onset so
	 * every frame has a segment start. The segment start is the running maximum of the onset frame
	 * indices, computed per frame with a triangular selection so the whole step stays in the graph.
	 *
	 * <p>The triangular selection materialises a {@code numFrames * numFrames} candidate matrix, so
	 * this scan is quadratic in the frame count in both time and memory, like the
	 * {@link MatrixFeatures#cumulativeRowSum cumulativeRowSum} phase propagation it accompanies. For
	 * the few hundred frames of a few seconds of audio this is inexpensive, but very long inputs need
	 * a segmented running-maximum scan (a tracked follow-up).</p>
	 *
	 * @param mag           the per-frame magnitudes, shaped {@code [numFrames, fftSize]}
	 * @param previousIndex the flat index of each element's previous-frame counterpart
	 * @param numFrames     the number of frames
	 * @param fftSize       the frame length
	 * @return the segment-start frame index of each frame, shaped {@code [numFrames]}
	 */
	private CollectionProducer onsetSegmentStart(CollectionProducer mag, CollectionProducer previousIndex,
												 int numFrames, int fftSize) {
		CollectionProducer magnitudes = c(mag).reshape(shape(numFrames * fftSize));
		CollectionProducer previousMagnitude = c(shape(numFrames * fftSize), magnitudes, previousIndex);
		CollectionProducer rise = magnitudes.subtract(previousMagnitude);
		CollectionProducer positiveRise = greaterThan(rise, c(0.0), rise, c(0.0));
		CollectionProducer flux = sum(positiveRise.reshape(shape(numFrames, fftSize)).traverse(1))
				.reshape(shape(numFrames));

		CollectionProducer meanFlux = sum(c(flux).reshape(shape(1, numFrames)).traverse(1))
				.reshape(shape(1)).divide(c((double) numFrames));
		CollectionProducer threshold = repeat(0, numFrames, meanFlux.multiply(c(ONSET_FLUX_FACTOR)))
				.reshape(shape(numFrames));
		CollectionProducer frames = integers(0, numFrames);
		CollectionProducer first = greaterThan(c(0.5), frames, c(1.0), c(0.0));
		CollectionProducer onset = greaterThan(
				greaterThan(flux, threshold, c(1.0), c(0.0)).add(first), c(0.5), c(1.0), c(0.0));

		TraversalPolicy square = shape(numFrames, numFrames);
		CollectionProducer row = gridIndex(square, 0).reshape(shape(numFrames * numFrames));
		CollectionProducer column = gridIndex(square, 1).reshape(shape(numFrames * numFrames));
		CollectionProducer include = greaterThan(column, row, c(0.0), c(1.0));
		CollectionProducer onsetAtColumn = c(shape(numFrames * numFrames), onset, column);
		// include ? column*onset : -1, so a row's maximum is the largest onset frame at or before it
		CollectionProducer candidate = include.multiply(column.multiply(onsetAtColumn)).add(include.subtract(c(1.0)));
		return max(candidate.reshape(shape(numFrames, numFrames)).traverse(1)).reshape(shape(numFrames));
	}

	/**
	 * Performs the COLA-normalised overlap-add that both {@link #istft} forms share: each of the
	 * {@code outputLength} output samples sums the windowed contributions of the frames that cover
	 * it and divides by the overlap-added squared window.
	 *
	 * <p>Each output sample is located by its hop, its position within the hop and the overlap
	 * considered, which are the {@link #gridIndex positions} of a {@code [hops, hopSize, overlaps]}
	 * grid, so the kernel derives them by exact integer index arithmetic rather than by dividing a
	 * floating-point sample index. The grid covers a whole number of hops; the samples past
	 * {@code outputLength} receive no contribution from any frame and are dropped.</p>
	 *
	 * @param windowed     the windowed time-domain frames, flattened to {@code [numFrames*fftSize]}
	 * @param winSq        the squared synthesis window, shaped {@code [fftSize]}
	 * @param numFrames    the number of frames
	 * @param fftSize      the frame length
	 * @param hopSize      the synthesis hop
	 * @param overlaps     the maximum number of frames covering any sample, {@code ceil(fftSize/hopSize)}
	 * @param outputLength the reconstructed signal length
	 * @return a producer for the reconstructed signal, shaped {@code [outputLength]}
	 */
	private CollectionProducer overlapAdd(CollectionProducer windowed,
															CollectionProducer winSq,
															int numFrames, int fftSize, int hopSize,
															int overlaps, int outputLength) {
		int hops = (outputLength + hopSize - 1) / hopSize;
		int paddedLength = hops * hopSize;
		TraversalPolicy hopGrid = shape(hops, hopSize, overlaps);
		TraversalPolicy flat = shape(paddedLength * overlaps);

		CollectionProducer frameFloor = gridIndex(hopGrid, 0).reshape(flat);
		CollectionProducer withinHop = gridIndex(hopGrid, 1).reshape(flat);
		CollectionProducer overlap = gridIndex(hopGrid, 2).reshape(flat);

		CollectionProducer frame = frameFloor.subtract(overlap);
		CollectionProducer offset = withinHop.add(overlap.multiply(c((double) hopSize)));

		CollectionProducer valid = greaterThan(frame, c(-0.5), c(1.0), c(0.0))
				.multiply(greaterThan(c(numFrames - 0.5), frame, c(1.0), c(0.0)))
				.multiply(greaterThan(c(fftSize - 0.5), offset, c(1.0), c(0.0)));

		CollectionProducer sourceIndex =
				frame.multiply(c((double) fftSize)).add(offset).multiply(valid);
		CollectionProducer offsetIndex = offset.multiply(valid);

		TraversalPolicy groups = shape(paddedLength, overlaps).traverse(1);
		CollectionProducer numerator = c(flat, windowed, sourceIndex).multiply(valid);
		CollectionProducer denominator = c(flat, winSq, offsetIndex).multiply(valid);

		CollectionProducer num = sum(numerator.reshape(groups)).reshape(shape(paddedLength));
		CollectionProducer den = sum(denominator.reshape(groups)).reshape(shape(paddedLength));
		CollectionProducer safeDen = greaterThan(den, c(COLA_EPSILON), den, c(COLA_EPSILON));
		return num.divide(safeDen).subset(shape(outputLength), 0);
	}
}
