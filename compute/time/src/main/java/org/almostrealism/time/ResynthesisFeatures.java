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

import io.almostrealism.collect.CollectionExpression;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.expression.DoubleConstant;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.IntegerConstant;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.MatrixFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.DefaultTraversableExpressionComputation;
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
 * product of the analysis and synthesis windows, which is the squared window when both are the
 * same, and the synthesis window alone for directly synthesised spectra), so the reconstruction
 * is flat for any window and hop rather than only for a COLA-exact pair. The denominator is
 * floored by a small epsilon at the signal ends, where only part of a window covers a sample, so
 * the division never produces a {@code NaN}.</p>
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
		return istft(frames, windowType, windowType, hopSize);
	}

	/**
	 * Computes the inverse Short-Time Fourier Transform of frames whose analysis window differs from
	 * the synthesis window, with an overlap-add normalised by the overlap-added product of the two.
	 *
	 * <p>A frame analysed with window {@code w_a} and resynthesised with window {@code w_s}
	 * contributes {@code signal[n] * w_a * w_s} to each sample it covers, so dividing the
	 * accumulator by {@code sum_t w_a[n - t*H] * w_s[n - t*H]} reconstructs the signal for any
	 * hop. Spectra that were synthesised directly, rather than analysed from a signal, carry no
	 * analysis window: pass {@link WindowComputation.Type#RECTANGULAR} as the analysis window and
	 * the overlap-add is normalised by the overlap-added synthesis window alone. With matching
	 * windows this is exactly {@link #istft(Producer, WindowComputation.Type, int)}.</p>
	 *
	 * @param frames          the synthesis spectra, shaped {@code [numFrames, fftSize, 2]}
	 * @param analysisWindow  the window the frames already carry
	 * @param synthesisWindow the window applied to each inverse-transformed frame before overlap-add
	 * @param hopSize         the synthesis hop, in samples
	 * @return a producer for the reconstructed real signal, shaped {@code [(numFrames-1)*hopSize + fftSize]}
	 * @throws IllegalArgumentException if {@code frames} is not shaped {@code [numFrames, fftSize, 2]}
	 *                                  or {@code hopSize} is not positive
	 */
	default CollectionProducer istft(Producer<PackedCollection> frames,
													   WindowComputation.Type analysisWindow,
													   WindowComputation.Type synthesisWindow,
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
		CollectionProducer win = window(synthesisWindow, fftSize);
		CollectionProducer windowed =
				multiply(timeFrames, repeat(0, numFrames, win)).reshape(shape(numFrames * fftSize));
		CollectionProducer windowProduct =
				win.multiply(window(analysisWindow, fftSize)).reshape(shape(fftSize));

		return overlapAdd(windowed, windowProduct, numFrames, fftSize, hopSize, overlaps, outputLength);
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
	 * principal interval, is the bin's instantaneous-frequency deviation. The synthesis phase is the
	 * first frame's measured phase advanced, at every later frame, by the true per-hop increment
	 * (deviation plus the bin-centre advance) scaled by the hop ratio. The magnitudes are carried
	 * over unchanged. Everything is one computation graph — magnitude, phase, principal-value
	 * wrapping, the frame-axis scan and the complex reconstruction — with no host loop.</p>
	 *
	 * <h3>Bounded phase</h3>
	 * <p>The bin-centre part of the phase advance, which is hundreds of radians per hop in the upper
	 * bins, is never accumulated or formed unreduced. The bin-centre advance over the analysis hop,
	 * subtracted to measure the deviation, is {@code 2*pi/fftSize} times the integer
	 * {@code (k * analysisHop) mod fftSize}, and the advance since the last onset, added to the
	 * synthesis phase, is {@code 2*pi/fftSize} times {@code (k * synthesisHop * m) mod fftSize}
	 * after {@code m} frames; both integers are formed with {@link #multiplyMod}, so they are exact in
	 * single precision. Only the wrapped deviation, at most {@code pi} times the hop ratio per frame
	 * and usually much less, is summed along the frame axis with a per-bin
	 * {@link MatrixFeatures#cumulativeRowSum cumulative sum}. Forming or accumulating the unreduced
	 * advance instead would carry phases of up to millions of radians on a long input, where a
	 * single-precision backend rounds each value by an amount that is the same every frame and so
	 * builds up into an audible frequency and phase error.</p>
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

		CollectionProducer position = integers(0, numFrames * fftSize);
		CollectionProducer frameIndex = floor(position.divide(c((double) fftSize)));
		CollectionProducer binIndex = position.subtract(frameIndex.multiply(c((double) fftSize)));
		CollectionProducer previousFrame =
				greaterThan(frameIndex, c(0.5), frameIndex.subtract(c(1.0)), c(0.0));
		CollectionProducer previousIndex = previousFrame.multiply(c((double) fftSize)).add(binIndex);
		CollectionProducer previousPhase = c(shape(numFrames * fftSize), framePhase, previousIndex);

		CollectionProducer binAdvance = binCentreAdvance(analysisHop, numFrames, fftSize);
		CollectionProducer deviation = framePhase.subtract(previousPhase).subtract(binAdvance);
		CollectionProducer firstFrameMask = greaterThan(frameIndex, c(0.5), c(1.0), c(0.0));
		CollectionProducer deviationIncrement = wrapPhase(deviation).multiply(firstFrameMask).multiply(c(ratio));

		CollectionProducer cumulative = c(cumulativeRowSum(deviationIncrement.reshape(shape(numFrames, fftSize))))
				.reshape(shape(numFrames * fftSize));
		CollectionProducer segmentStart = onsetSegmentStart(mag, previousIndex, numFrames, fftSize);

		// hold the analysis phase and the accumulated deviation at the most recent onset frame, so
		// the synthesis phase restarts from the measured phase at each transient
		CollectionProducer segmentStartPerElement = c(shape(numFrames * fftSize), segmentStart, frameIndex);
		CollectionProducer heldIndex = segmentStartPerElement.multiply(c((double) fftSize)).add(binIndex);
		CollectionProducer heldPhase = c(shape(numFrames * fftSize), framePhase, heldIndex);
		CollectionProducer heldCumulative = c(shape(numFrames * fftSize), cumulative, heldIndex);

		// the bin-centre advance since the onset, 2*pi*k*Hs*(n-h)/N, reduced modulo 2*pi exactly
		CollectionProducer framesSinceOnset = frameIndex.subtract(segmentStartPerElement).mod((double) fftSize);
		CollectionProducer binStep = multiplyMod(binIndex, c((double) (synthesisHop % fftSize)), fftSize);
		CollectionProducer centreAdvance = multiplyMod(binStep, framesSinceOnset, fftSize)
				.multiply(c(2.0 * Math.PI / fftSize));
		CollectionProducer synthesisPhase = heldPhase
				.add(wrapPhase(cumulative.subtract(heldCumulative)))
				.add(centreAdvance);

		CollectionProducer magnitudes = c(mag).reshape(shape(numFrames * fftSize));
		CollectionProducer re = magnitudes.multiply(cos(synthesisPhase));
		CollectionProducer im = magnitudes.multiply(sin(synthesisPhase));
		return complexFromParts(re, im).reshape(shape(numFrames, fftSize, 2));
	}

	/**
	 * Computes the phase advance of each bin's centre frequency over one hop, reduced modulo
	 * {@code 2*pi}: {@code 2*pi/fftSize} times the integer {@code (k * hop) mod fftSize}. Forming the
	 * product of integers exactly with {@link #multiplyMod} keeps the result accurate in single
	 * precision; the unreduced {@code 2*pi*k*hop/fftSize} reaches thousands of radians in the upper
	 * bins, where single precision rounds it by about {@code 1e-4} radians, an error that is the same
	 * every frame and so accumulates linearly along the frame axis.
	 *
	 * <p>The advance depends only on the bin, so it is computed once per bin and repeated across
	 * the frames.</p>
	 *
	 * @param hop       the hop, in samples
	 * @param numFrames the number of frames
	 * @param fftSize   the transform size
	 * @return the reduced bin-centre advance, in radians in {@code [0, 2*pi)}, flattened from
	 *         {@code [numFrames, fftSize]}
	 */
	private CollectionProducer binCentreAdvance(int hop, int numFrames, int fftSize) {
		CollectionProducer perBin = multiplyMod(integers(0, fftSize), c((double) (hop % fftSize)), fftSize)
				.multiply(c(2.0 * Math.PI / fftSize));
		return repeat(0, numFrames, perBin).reshape(shape(numFrames * fftSize));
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
	 * this scan is quadratic in the frame count in both time and memory. For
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

		CollectionProducer position = integers(0, numFrames * numFrames);
		CollectionProducer row = floor(position.divide(c((double) numFrames)));
		CollectionProducer column = position.subtract(row.multiply(c((double) numFrames)));
		CollectionProducer include = floor(row.subtract(column).divide(c((double) numFrames))).add(c(1.0));
		CollectionProducer onsetAtColumn = c(shape(numFrames * numFrames), onset, column);
		// include ? column*onset : -1, so a row's maximum is the largest onset frame at or before it
		CollectionProducer candidate = include.multiply(column.multiply(onsetAtColumn)).add(include.subtract(c(1.0)));
		return max(candidate.reshape(shape(numFrames, numFrames)).traverse(1)).reshape(shape(numFrames));
	}

	/**
	 * Performs the COLA-normalised overlap-add that both {@link #istft} forms share: each of the
	 * {@code outputLength} output samples sums the windowed contributions of the frames that cover
	 * it and divides by the overlap-added product of the analysis and synthesis windows.
	 *
	 * @param windowed     the windowed time-domain frames, flattened to {@code [numFrames*fftSize]}
	 * @param windowProduct the product of the analysis and synthesis windows, shaped {@code [fftSize]}
	 * @param numFrames    the number of frames
	 * @param fftSize      the frame length
	 * @param hopSize      the synthesis hop
	 * @param overlaps     the maximum number of frames covering any sample, {@code ceil(fftSize/hopSize)}
	 * @param outputLength the reconstructed signal length
	 * @return a producer for the reconstructed signal, shaped {@code [outputLength]}
	 */
	private CollectionProducer overlapAdd(CollectionProducer windowed,
															CollectionProducer windowProduct,
															int numFrames, int fftSize, int hopSize,
															int overlaps, int outputLength) {
		TraversalPolicy groups = shape(outputLength, overlaps).traverse(1);
		CollectionProducer numerator =
				overlapGather(windowed, true, numFrames, fftSize, hopSize, overlaps, outputLength);
		CollectionProducer denominator =
				overlapGather(windowProduct, false, numFrames, fftSize, hopSize, overlaps, outputLength);

		CollectionProducer num = sum(numerator.reshape(groups)).reshape(shape(outputLength));
		CollectionProducer den = sum(denominator.reshape(groups)).reshape(shape(outputLength));
		CollectionProducer safeDen = greaterThan(den, c(COLA_EPSILON), den, c(COLA_EPSILON));
		return num.divide(safeDen);
	}

	/**
	 * Gathers, for every output sample and every frame that may cover it, the value that frame
	 * contributes: the result is shaped {@code [outputLength, overlaps]}, and entry {@code (n, j)}
	 * is read from frame {@code t = floor(n/hop) - j} at offset {@code n - t*hop}, or is zero when
	 * that frame does not exist or does not reach sample {@code n}.
	 *
	 * <p>The frame, the offset and the validity test are integer arithmetic on the kernel index,
	 * inside this one computation. Built instead from index sequences, floors and comparisons,
	 * each of those steps is a separate computation of {@code outputLength * overlaps} elements
	 * that the optimizer may realise in its own buffer, which multiplies the memory an inverse
	 * STFT needs by the number of steps.</p>
	 *
	 * @param source       the values to gather: the windowed frames, flattened to
	 *                     {@code [numFrames*fftSize]}, when {@code framed}; otherwise one
	 *                     {@code [fftSize]} window that every frame shares
	 * @param framed       whether {@code source} holds every frame or a single shared window
	 * @param numFrames    the number of frames
	 * @param fftSize      the frame length
	 * @param hopSize      the synthesis hop
	 * @param overlaps     the maximum number of frames covering any sample
	 * @param outputLength the reconstructed signal length
	 * @return a producer of the contributions, shaped {@code [outputLength, overlaps]}
	 */
	private CollectionProducer overlapGather(Producer<PackedCollection> source, boolean framed,
											 int numFrames, int fftSize, int hopSize,
											 int overlaps, int outputLength) {
		TraversalPolicy shape = shape(outputLength, overlaps);
		String name = "overlapGather_" + (framed ? "frames_" : "window_") +
				numFrames + "_" + fftSize + "_" + hopSize;
		return new DefaultTraversableExpressionComputation(name, shape, true,
				args -> CollectionExpression.create(shape, idx -> {
					Expression<? extends Number> sample = idx.divide(overlaps);
					Expression<Integer> overlap = idx.imod(overlaps);
					Expression<? extends Number> frame = sample.divide(hopSize).subtract(overlap);
					Expression<? extends Number> offset = sample.imod(hopSize).add(overlap.multiply(hopSize));
					Expression<?> valid = frame.greaterThanOrEqual(0)
							.and(frame.lessThan(numFrames))
							.and(offset.lessThan(fftSize));
					Expression<? extends Number> address = framed ? frame.multiply(fftSize).add(offset) : offset;
					Expression safeAddress = valid.conditional(address, new IntegerConstant(0));
					return valid.conditional(args[1].getValueAt(safeAddress), new DoubleConstant(0.0));
				}),
				source);
	}
}
