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

import java.util.stream.IntStream;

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
	 * The adaptive spectral-flux onset threshold, as a multiple of the lowest flux of the
	 * {@link #ONSET_HISTORY} frames before a frame: a frame whose flux exceeds this multiple (and
	 * whose power passes the {@link #ONSET_RELATIVE_FLUX} bound) is a transient onset and
	 * resets the synthesis phase. Comparing with the lowest flux, the level before the onset, rather
	 * than with the mean keeps every frame of an onset's rise an onset while the window fills, so the
	 * last reset holds the phases of a window that contains the whole of the new sound.
	 */
	double ONSET_FLUX_FACTOR = 4.0;

	/** The number of preceding frames whose lowest flux and power set the onset thresholds. */
	int ONSET_HISTORY = 4;

	/**
	 * The relative onset threshold: an onset frame's power (its summed squared magnitude) must exceed
	 * the lowest power of the {@link #ONSET_HISTORY} frames before it by more than this fraction of
	 * its own. A rise smaller than that, relative to what was already sounding, is not an onset
	 * however quiet the flux before it was, so neither the rounding noise in the flux of steady tonal
	 * material nor the fluctuation of steady noise resets the phase. Power rather than summed
	 * magnitude measures how much of the window a new sound fills: by Parseval it is the energy of
	 * the windowed frame, whereas a sound cut off by the window edge leaks into every bin and
	 * inflates its summed magnitude.
	 */
	double ONSET_RELATIVE_FLUX = 0.25;

	/**
	 * The value that stands in for an entry left out of the minimum the onset thresholds take over
	 * the history: far above any frame power, yet finite in single precision, so it can be scaled
	 * without overflowing.
	 */
	double ONSET_EXCLUDED_ENERGY = 1e30;

	/**
	 * The farthest, in bins, that {@link #phaseVocoderLock} looks for the spectral peak a bin is
	 * locked to: a bin with no peak this close keeps its own propagated phase. A Hann main lobe spans
	 * two bins either side of its peak, but its side lobes carry the same partial further out, and
	 * their independently propagated phases are what beats against the main lobe. Measured on a sum
	 * of separated sinusoids, a radius of 1 changes nothing, 4 gains about 18 dB of
	 * signal-to-residual ratio and 8 about 33 dB; the phase-advance agreement test keeps the wider
	 * reach from capturing a neighbouring partial's bins.
	 */
	int PHASE_LOCK_RADIUS = 8;

	/**
	 * The largest difference, in turns, between the phase advances over one analysis hop of a bin and
	 * the peak {@link #phaseVocoderLock} locks it to. Every bin of one steady sinusoid's spectrum
	 * advances by the same amount, so a bin whose advance disagrees with its peak's is dominated by
	 * another partial and keeps its own propagated phase.
	 */
	double PHASE_LOCK_TOLERANCE = 0.02;

	/**
	 * The number of context frames that precede each block of target frames in
	 * {@link #phaseVocoderPhase}: the previous frame, whose phase the first target frame's
	 * deviation is measured against and whose synthesis phase is carried, and the
	 * {@link #ONSET_HISTORY} frames before it, whose flux the onset detector reads.
	 */
	int PHASE_VOCODER_CONTEXT = ONSET_HISTORY + 1;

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

		return divideByWindowSum(
				overlapSum(windowedFrames(frames, synthesisWindow), true,
						numFrames, fftSize, hopSize, overlaps, outputLength),
				overlapSum(windowProduct(analysisWindow, synthesisWindow, fftSize), false,
						numFrames, fftSize, hopSize, overlaps, outputLength));
	}

	/**
	 * Describes the windowed time-domain frames an inverse STFT overlap-adds: the real part of each
	 * frame's inverse transform, multiplied by the synthesis window. The whole-signal {@link #istft}
	 * and the block-wise {@link #overlapAccumulate} both build their numerator from it.
	 *
	 * @param spectra         the synthesis spectra, shaped {@code [numFrames, fftSize, 2]}
	 * @param synthesisWindow the window applied to each inverse-transformed frame
	 * @return the frames, one after another, flattened to {@code [numFrames * fftSize]}
	 */
	private CollectionProducer windowedFrames(Producer<PackedCollection> spectra,
											  WindowComputation.Type synthesisWindow) {
		TraversalPolicy shape = shape(spectra);
		int numFrames = shape.length(0);
		int fftSize = shape.length(1);
		CollectionProducer timeFrames = realPart(ifft(fftSize, spectra).reshape(shape(numFrames, fftSize, 2)));
		return multiply(timeFrames, repeat(0, numFrames, window(synthesisWindow, fftSize)))
				.reshape(shape(numFrames * fftSize));
	}

	/**
	 * Describes the product of the analysis and synthesis windows, the weight every frame of an
	 * inverse STFT contributes to the window sum its overlap-add is divided by.
	 *
	 * @param analysisWindow  the window the frames already carry
	 * @param synthesisWindow the window applied to each inverse-transformed frame
	 * @param fftSize         the frame size
	 * @return the window product, shaped {@code [fftSize]}
	 */
	private CollectionProducer windowProduct(WindowComputation.Type analysisWindow,
											 WindowComputation.Type synthesisWindow, int fftSize) {
		return window(synthesisWindow, fftSize).multiply(window(analysisWindow, fftSize)).reshape(shape(fftSize));
	}

	/**
	 * Re-phases a spectrogram for a phase-vocoder time-stretch: given analysis spectra sampled at
	 * {@code analysisHop} and a target {@code synthesisHop}, produces synthesis spectra with the
	 * same magnitudes but phases propagated so that, when overlap-added at {@code synthesisHop} by
	 * {@link #istft}, every partial keeps its original frequency while the signal's duration is
	 * scaled by {@code synthesisHop / analysisHop}.
	 *
	 * <p>This is the whole-signal form of the block computation that every form of the stretch
	 * shares ({@link #phaseVocoderSegments}, {@link #phaseVocoderPhase}, {@link #phaseVocoderLock}
	 * and {@link #phaseVocoderSpectra}): the frames are preceded by {@link #PHASE_VOCODER_CONTEXT} silent
	 * context frames, the carried phase is zero (it is never read, because the first frame always
	 * restarts from its measured phase), and every frame is a target frame. A block-wise or streaming
	 * stretch that feeds the same frames through those stages in blocks therefore computes the same
	 * synthesis spectra, up to rounding. Its cost is quadratic in the frame count (see
	 * {@link #phaseVocoderPhase}); a long signal is re-phased in blocks instead.</p>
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
		TraversalPolicy shape = requireSpectra("phaseVocoder", frames);
		int numFrames = shape.length(0);
		int fftSize = shape.length(1);
		CollectionProducer polarFrames = pad(shape(PHASE_VOCODER_CONTEXT + numFrames, fftSize, 2),
				polar(frames), PHASE_VOCODER_CONTEXT, 0, 0);
		CollectionProducer firstFrame = c(0.0);
		CollectionProducer frameCount = c((double) numFrames);
		CollectionProducer segments = phaseVocoderSegments(polarFrames, firstFrame);
		CollectionProducer phase = phaseVocoderPhase(polarFrames, segments, zeros(shape(fftSize)),
				analysisHop, synthesisHop);
		return phaseVocoderSpectra(polarFrames,
				phaseVocoderLock(polarFrames, phase, defaultPhaseLockRadius(fftSize), PHASE_LOCK_TOLERANCE),
				firstFrame, frameCount);
	}

	/**
	 * Computes the synthesis phases of one block of a phase-vocoder time-stretch. This is the
	 * computation every form of the stretch shares, whole-signal and block-wise alike: a block of
	 * {@code blockFrames} target frames is preceded by {@link #PHASE_VOCODER_CONTEXT} context frames
	 * (the frames just before it, or silence before the start of a signal), and the phase carried
	 * from the previous block is the synthesis phase of the last context frame. The frames are given
	 * in {@linkplain SpectralFeatures#polar polar form}, and the segment starts, where the phase
	 * restarts from the measured phase, come from {@link #phaseVocoderSegments}; a block-wise stretch
	 * computes each of those once per block and passes it to this stage and the next.
	 *
	 * <h3>Phase propagation</h3>
	 * <p>For each bin the phase advance between consecutive frames is compared with the advance a
	 * bin-centre frequency would produce over the analysis hop; the difference, wrapped to the
	 * principal interval, is the bin's instantaneous-frequency deviation. The synthesis phase of a
	 * frame is the phase held at its segment start advanced by the true per-hop advance (deviation
	 * plus the bin-centre advance) scaled by the hop ratio, summed over the frames since that start. The
	 * segment start is the most recent transient onset in the block, or the last context frame,
	 * whose held phase is the carried phase. Everything is one computation graph — magnitude, phase,
	 * principal-value wrapping, the frame-axis scan — with no host loop.</p>
	 *
	 * <h3>Exact scan</h3>
	 * <p>Phases are in turns (cycles), so wrapping to {@code [-0.5, 0.5)} subtracts an exact integer;
	 * wrapping in radians would subtract a rounded {@code 2*pi} once per frame, a systematic
	 * single-precision error that grows linearly with the signal length. The scan sums no rounded
	 * value either. With {@code q = floor(k * analysisHop / fftSize)} and {@code n_j} the integer the
	 * wrap removes from frame {@code j}'s deviation, the true analysis advance of frame {@code j} is
	 * {@code q + phi_j - phi_(j-1) + n_j} turns, so the synthesis advance from the start {@code h}
	 * to frame {@code m} telescopes to {@code ratio * (phi_m - phi_h) + ratio * J} with the integer
	 * {@code J = (m - h) * q + n_(h+1) + ... + n_m}. Modulo one turn, {@code ratio * J} is
	 * {@code ((synthesisHop * J) mod analysisHop) / analysisHop}, formed exactly with
	 * {@link #multiplyMod}. Only integers are summed along the frame axis, so a frame's phase is
	 * rounded a fixed few times however far it lies from its segment start; the bin-centre advance,
	 * hundreds of turns per hop in the upper bins, is never formed unreduced; and the phase carried
	 * from block to block is wrapped, so it never grows.</p>
	 *
	 * <p>The integer sum within the block is a {@link MatrixFeatures#cumulativeRowSum cumulative sum}
	 * over {@code blockFrames + 1} frames, quadratic in that count, so the cost per frame is
	 * proportional to the block size and does not depend on the signal length.</p>
	 *
	 * @param polarFrames  the context and target frames in polar form, shaped
	 *                     {@code [PHASE_VOCODER_CONTEXT + blockFrames, fftSize, 2]}
	 * @param segments     the segment start of each chain frame, from {@link #phaseVocoderSegments},
	 *                     shaped {@code [blockFrames + 1]}
	 * @param carry        the synthesis phase of the last context frame, in turns, shaped
	 *                     {@code [fftSize]}
	 * @param analysisHop  the hop, in samples, at which the frames were analysed
	 * @param synthesisHop the hop, in samples, at which the result will be overlap-added
	 * @return the synthesis phases of the target frames, in turns wrapped to {@code [-0.5, 0.5)}, shaped
	 *         {@code [blockFrames, fftSize]}
	 * @throws IllegalArgumentException if {@code polarFrames} is not shaped {@code [frames, fftSize, 2]}
	 *                                  or either hop is not positive
	 */
	default CollectionProducer phaseVocoderPhase(Producer<PackedCollection> polarFrames,
												 Producer<PackedCollection> segments,
												 Producer<PackedCollection> carry,
												 int analysisHop, int synthesisHop) {
		TraversalPolicy shape = requireSpectra("phaseVocoderPhase", polarFrames);
		if (analysisHop <= 0 || synthesisHop <= 0) {
			throw new IllegalArgumentException(
					"Hops must be positive: analysis " + analysisHop + ", synthesis " + synthesisHop);
		}

		int fftSize = shape.length(1);
		int blockFrames = shape.length(0) - PHASE_VOCODER_CONTEXT;
		int chain = blockFrames + 1;
		int chainSize = chain * fftSize;
		int chainOffset = (PHASE_VOCODER_CONTEXT - 1) * fftSize;
		double ratio = (double) synthesisHop / analysisHop;

		CollectionProducer framePhase = polarComponent(polarFrames, 1).multiply(c(1.0 / (2.0 * Math.PI)));
		CollectionProducer position = integers(0, chainSize);
		CollectionProducer chainFrame = floor(position.divide(c((double) fftSize)));
		CollectionProducer binIndex = position.subtract(chainFrame.multiply(c((double) fftSize)));
		CollectionProducer current = c(shape(chainSize), framePhase, position.add(c((double) chainOffset)));
		CollectionProducer previous = c(shape(chainSize), framePhase,
				position.add(c((double) (chainOffset - fftSize))));

		// the integer the wrap removes from each deviation, n = -floor(d + 1/2), summed exactly
		CollectionProducer deviation = current.subtract(previous)
				.subtract(binCentreAdvance(analysisHop, chain, fftSize));
		CollectionProducer turnsRemoved = floor(deviation.add(c(0.5))).minus();
		CollectionProducer removed = c(cumulativeRowSum(turnsRemoved.reshape(shape(chain, fftSize))))
				.reshape(shape(chainSize));

		// whole analysis turns since the chain start: m * floor(k * Ha / N) plus the removed turns
		CollectionProducer wholeTurns = floorMod(floor(binIndex.multiply(c((double) analysisHop / fftSize)))
				.multiply(chainFrame).add(removed), analysisHop);
		CollectionProducer advance = multiplyMod(wholeTurns, c((double) (synthesisHop % analysisHop)), analysisHop)
				.multiply(c(1.0 / analysisHop)).add(current.multiply(c(ratio)));

		// the phase held at each chain frame if it starts a segment: the carry for the last context frame
		CollectionProducer held = greaterThan(chainFrame, c(0.5), current,
				c(shape(chainSize), carry, binIndex));
		CollectionProducer heldIndex = c(shape(chainSize), segments, chainFrame)
				.multiply(c((double) fftSize)).add(binIndex);
		CollectionProducer fromStart = c(shape(chainSize), wrapPhase(held.subtract(advance), 1.0), heldIndex);
		CollectionProducer synthesisPhase = wrapPhase(advance.add(fromStart), 1.0);
		return synthesisPhase.reshape(shape(chain, fftSize)).subset(shape(blockFrames, fftSize), 1, 0);
	}

	/**
	 * Builds the synthesis spectra of one block of a phase-vocoder time-stretch from the analysis
	 * spectra and the synthesis phases {@link #phaseVocoderPhase} computed for them: each target
	 * frame keeps its analysis magnitude and takes its synthesis phase. Target frames whose index
	 * within the whole signal is {@code frameCount} or more lie past the signal's last frame and are
	 * silent, so a block that runs past the end contributes nothing there.
	 *
	 * @param polarFrames the context and target frames in {@linkplain SpectralFeatures#polar polar
	 *                    form}, shaped {@code [PHASE_VOCODER_CONTEXT + blockFrames, fftSize, 2]}
	 * @param phase       the synthesis phases of the target frames, in turns, shaped
	 *                    {@code [blockFrames, fftSize]}
	 * @param firstFrame  the index, within the whole signal, of the first target frame, shaped {@code [1]}
	 * @param frameCount  the number of frames of the whole signal, shaped {@code [1]}
	 * @return the synthesis spectra of the target frames, shaped {@code [blockFrames, fftSize, 2]}
	 */
	default CollectionProducer phaseVocoderSpectra(Producer<PackedCollection> polarFrames,
												   Producer<PackedCollection> phase,
												   Producer<PackedCollection> firstFrame,
												   Producer<PackedCollection> frameCount) {
		TraversalPolicy shape = requireSpectra("phaseVocoderSpectra", polarFrames);
		int fftSize = shape.length(1);
		int blockFrames = shape.length(0) - PHASE_VOCODER_CONTEXT;
		int size = blockFrames * fftSize;

		CollectionProducer magnitudes = polarComponent(polarFrames, 0);
		CollectionProducer frameIndex = floor(integers(0, size).divide(c((double) fftSize)));
		CollectionProducer valid = frameValidity(frameIndex, firstFrame, frameCount, size);
		CollectionProducer magnitude = c(shape(size), magnitudes,
				integers(0, size).add(c((double) (PHASE_VOCODER_CONTEXT * fftSize)))).multiply(valid);
		CollectionProducer angle = c(phase).reshape(shape(size)).multiply(c(2.0 * Math.PI));
		return complexFromParts(magnitude.multiply(cos(angle)), magnitude.multiply(sin(angle)))
				.reshape(shape(blockFrames, fftSize, 2));
	}

	/**
	 * Returns the default phase-locking radius for a frame size: {@link #PHASE_LOCK_RADIUS}, or the
	 * frame size itself for frames of fewer bins, since no peak can lie farther away than that.
	 *
	 * @param fftSize the frame size; positive
	 * @return the radius {@link #phaseVocoder} locks with for that frame size
	 */
	static int defaultPhaseLockRadius(int fftSize) {
		return Math.min(PHASE_LOCK_RADIUS, fftSize);
	}

	/**
	 * Applies identity phase locking (Laroche and Dolson) to one block of synthesis phases: each bin
	 * takes the synthesis phase of its nearest spectral peak, rotated by the analysis phase difference
	 * between the bin and that peak. Propagating every bin independently lets the bins of one
	 * partial's main lobe drift apart in phase wherever their instantaneous-frequency estimates
	 * differ (between close partials, on a glide), which smears the partial ("phasiness"); locking
	 * them to their peak keeps the lobe's vertical phase structure as the analysis measured it.
	 *
	 * <p>A peak is a bin whose magnitude exceeds that of the two bins on either side within its
	 * frame. Each bin looks up to {@code radius} bins either way and takes the nearest peak, the
	 * stronger on a tie, whose phase advance over the analysis hop agrees with its own to within
	 * {@code tolerance} turns, or keeps its own phase when there is none; the defaults are
	 * {@link #defaultPhaseLockRadius} and {@link #PHASE_LOCK_TOLERANCE}. A steady sinusoid advances
	 * every bin of its spectrum alike, so the agreement test keeps a
	 * bin between two partials from being locked to the one that does not dominate it. It compares
	 * the cosine of the advance difference, which is periodic in whole turns and so needs no wrap.
	 * Every bin scores the window of candidates around it by nearness, then by strength, and its peak
	 * is the {@linkplain #indexOfMax position of the highest score}, so the cost is linear in the
	 * frame size and the window. At a frame where the synthesis phase restarts from the
	 * analysis phase, locking leaves it unchanged. The phases given are the ones carried between
	 * blocks; only the spectra are built from the locked ones.</p>
	 *
	 * @param polarFrames the context and target frames in {@linkplain SpectralFeatures#polar polar
	 *                    form}, shaped {@code [PHASE_VOCODER_CONTEXT + blockFrames, fftSize, 2]}
	 * @param phase       the synthesis phases of the target frames from {@link #phaseVocoderPhase},
	 *                    in turns, shaped {@code [blockFrames, fftSize]}
	 * @param radius      the farthest, in bins, a bin's peak may lie; in {@code [1, fftSize]}
	 * @param tolerance   the largest difference, in turns, between the phase advances of a bin and
	 *                    the peak it is locked to
	 * @return the locked synthesis phases, in turns wrapped to {@code [-0.5, 0.5)}, shaped
	 *         {@code [blockFrames, fftSize]}
	 */
	default CollectionProducer phaseVocoderLock(Producer<PackedCollection> polarFrames,
												Producer<PackedCollection> phase, int radius, double tolerance) {
		TraversalPolicy shape = requireSpectra("phaseVocoderLock", polarFrames);
		int fftSize = shape.length(1);
		int blockFrames = shape.length(0) - PHASE_VOCODER_CONTEXT;
		int size = blockFrames * fftSize;
		int offset = PHASE_VOCODER_CONTEXT * fftSize;
		int width = 2 * radius + 1;
		if (radius < 1 || radius > fftSize) {
			throw new IllegalArgumentException("Phase-lock radius " + radius + " must be in [1, " + fftSize + "]");
		}

		CollectionProducer magnitude = polarComponent(polarFrames, 0).subset(shape(size), offset);
		CollectionProducer analysis = polarComponent(polarFrames, 1).multiply(c(1.0 / (2.0 * Math.PI)));

		// per bin of the target frames: its weight as a peak (zero if it is not one) and its phase advance
		// magnitudes are never negative, so zeroing the centre of each window leaves the largest neighbour
		CollectionProducer offCentre = greaterThan(abs(integers(0, 5).subtract(c(2.0))), c(0.5), c(1.0), c(0.0));
		CollectionProducer neighbours = binWindows(magnitude, blockFrames, fftSize, 2).multiply(offCentre);
		CollectionProducer loudestNeighbour = max(neighbours.reshape(shape(size, 5)).traverse(1)).reshape(shape(size));
		double tie = 1.0 / (4.0 * (radius + 1));
		CollectionProducer peak = greaterThan(magnitude, loudestNeighbour,
				c(1.0).add(magnitude.divide(magnitude.add(c(1.0))).multiply(c(tie))), c(0.0));
		CollectionProducer target = analysis.subset(shape(size), offset);
		CollectionProducer advance = target.subtract(analysis.subset(shape(size), offset - fftSize));

		// a window of candidates d in [-R, R] per bin k, the candidate peak being bin k + d of the same frame
		TraversalPolicy windows = shape(blockFrames, fftSize, width);
		CollectionProducer distance = abs(integers(0, width).subtract(c((double) radius)));
		CollectionProducer nearness = c(radius + 1.0).subtract(distance);
		CollectionProducer own = greaterThan(c(0.5), distance, c(0.5), c(0.0));
		CollectionProducer disagreement = c(advance).reshape(shape(blockFrames, fftSize)).traverse(2).repeat(width)
				.reshape(windows).subtract(binWindows(advance, blockFrames, fftSize, radius));
		CollectionProducer agreement = cos(disagreement.multiply(c(2.0 * Math.PI)));
		CollectionProducer score = greaterThan(agreement, c(Math.cos(2.0 * Math.PI * tolerance)),
				binWindows(peak, blockFrames, fftSize, radius).multiply(nearness), c(0.0)).add(own);

		// the bin itself always scores above a candidate outside the frame, so the chosen bin lies inside it
		CollectionProducer nearest = indexOfMax(score.reshape(shape(size, width)).traverse(1)).reshape(shape(size));
		CollectionProducer chosen = integers(0, size).add(nearest).subtract(c((double) radius));
		CollectionProducer relative = c(phase).reshape(shape(size)).subtract(target);
		CollectionProducer locked = c(shape(size), relative, chosen).add(target);
		return wrapPhase(locked, 1.0).reshape(shape(blockFrames, fftSize));
	}

	/**
	 * Returns, for every bin of every frame, the window of values at the bins {@code radius} either
	 * side of it, zero beyond the ends of a frame: the frames, zero-padded at each end, enumerated
	 * with a stride of one.
	 *
	 * @param values      one value per bin, {@code blockFrames * fftSize} in all
	 * @param blockFrames the number of frames
	 * @param fftSize     the frame size
	 * @param radius      the number of bins either side; positive and at most {@code fftSize}
	 * @return the windows, shaped {@code [blockFrames, fftSize, 2 * radius + 1]}, entry {@code j}
	 *         of bin {@code k} being the value at bin {@code k + j - radius}, or zero where that
	 *         lies outside the frame
	 */
	private CollectionProducer binWindows(CollectionProducer values, int blockFrames, int fftSize, int radius) {
		CollectionProducer padded = pad(shape(blockFrames, fftSize + 2 * radius),
				values.reshape(shape(blockFrames, fftSize)), 0, radius);
		CollectionProducer windows = enumerate(1, 2 * radius + 1, 1, padded.traverse(1));
		TraversalPolicy expected = shape(blockFrames, fftSize, 2 * radius + 1);
		if (!windows.getShape().equalsIgnoreAxis(expected)) {
			throw new IllegalStateException("Bin windows " + windows.getShape() + " are not " + expected);
		}
		return windows.reshape(expected);
	}

	/**
	 * Overlap-adds one block of synthesis spectra into a running accumulator, for a block-wise
	 * inverse STFT. The accumulator holds, for each of {@code (blockFrames-1)*hopSize + fftSize}
	 * output samples starting at the block's first frame, the overlap-added windowed frames and the
	 * overlap-added product of the analysis and synthesis windows: the numerator and denominator of
	 * the COLA-normalised {@link #istft}. The previous block's accumulator, which starts
	 * {@code blockFrames} frames earlier, is shifted by {@code blockFrames * hopSize} samples and the
	 * block's frames are added to it, so after every block its first {@code blockFrames * hopSize}
	 * samples are complete and {@link #normalizedOverlap} turns them into output.
	 *
	 * <p>Frames past the end of the signal (see {@link #phaseVocoderSpectra}) add neither a frame
	 * nor a window, exactly as the whole-signal {@link #istft} has no such frames.</p>
	 *
	 * @param previous        the previous block's accumulator, shaped {@code [length, 2]}
	 * @param spectra         the block's synthesis spectra, shaped {@code [blockFrames, fftSize, 2]}
	 * @param firstFrame      the index, within the whole signal, of the block's first frame, shaped {@code [1]}
	 * @param frameCount      the number of frames of the whole signal, shaped {@code [1]}
	 * @param analysisWindow  the window the spectra already carry
	 * @param synthesisWindow the window applied to each inverse-transformed frame
	 * @param hopSize         the synthesis hop, in samples
	 * @return the block's accumulator, shaped {@code [(blockFrames-1)*hopSize + fftSize, 2]}
	 */
	default CollectionProducer overlapAccumulate(Producer<PackedCollection> previous, Producer<PackedCollection> spectra,
												 Producer<PackedCollection> firstFrame,
												 Producer<PackedCollection> frameCount,
												 WindowComputation.Type analysisWindow,
												 WindowComputation.Type synthesisWindow, int hopSize) {
		TraversalPolicy shape = requireSpectra("overlapAccumulate", spectra);
		int blockFrames = shape.length(0);
		int fftSize = shape.length(1);
		int size = blockFrames * fftSize;
		int length = (blockFrames - 1) * hopSize + fftSize;
		int advance = blockFrames * hopSize;
		int overlaps = (fftSize + hopSize - 1) / hopSize;

		CollectionProducer frameIndex = floor(integers(0, size).divide(c((double) fftSize)));
		CollectionProducer valid = frameValidity(frameIndex, firstFrame, frameCount, size);
		CollectionProducer windowed = windowedFrames(spectra, synthesisWindow).multiply(valid);
		CollectionProducer weights = repeat(0, blockFrames, windowProduct(analysisWindow, synthesisWindow, fftSize))
				.reshape(shape(size)).multiply(valid);

		// the previous accumulator moved back by one block: entry i reads entry i + 2*advance, or is zero past its end
		CollectionProducer entry = integers(0, 2 * length);
		CollectionProducer kept = greaterThan(c(2.0 * (length - advance)), entry.add(c(0.5)), c(1.0), c(0.0));
		CollectionProducer carried = c(shape(2 * length), previous, entry.add(c(2.0 * advance)).multiply(kept))
				.multiply(kept).reshape(shape(length, 2));
		CollectionProducer added = concat(1,
				overlapSum(windowed, true, blockFrames, fftSize, hopSize, overlaps, length).reshape(shape(length, 1)),
				overlapSum(weights, true, blockFrames, fftSize, hopSize, overlaps, length).reshape(shape(length, 1)));
		return carried.add(added);
	}

	/**
	 * Divides the completed leading samples of an {@link #overlapAccumulate} accumulator by their
	 * window sum, floored by {@link #COLA_EPSILON}, giving output samples of the COLA-normalised
	 * inverse STFT.
	 *
	 * @param accumulator the accumulator, shaped {@code [length, 2]}
	 * @param count       the number of leading samples to normalise
	 * @return the normalised samples, shaped {@code [count]}
	 */
	default CollectionProducer normalizedOverlap(Producer<PackedCollection> accumulator, int count) {
		CollectionProducer num = subset(shape(count, 1), accumulator, 0, 0).reshape(shape(count));
		CollectionProducer den = subset(shape(count, 1), accumulator, 0, 1).reshape(shape(count));
		return divideByWindowSum(num, den);
	}

	/**
	 * Divides overlap-added frames by their window sum, floored by {@link #COLA_EPSILON}: the final
	 * step of the COLA-normalised inverse STFT, shared by the whole-signal {@link #istft} and the
	 * block-wise {@link #normalizedOverlap}.
	 *
	 * @param numerator the overlap-added windowed frames
	 * @param windowSum the overlap-added window product, shaped like {@code numerator}
	 * @return the normalised samples
	 */
	private CollectionProducer divideByWindowSum(CollectionProducer numerator, CollectionProducer windowSum) {
		return numerator.divide(greaterThan(windowSum, c(COLA_EPSILON), windowSum, c(COLA_EPSILON)));
	}

	/**
	 * Returns, for each element of a block of frames, {@code 1} when its frame lies inside the whole
	 * signal and {@code 0} when it lies past the signal's last frame.
	 *
	 * @param frameIndex the index of each element's frame within the block
	 * @param firstFrame the index, within the whole signal, of the block's first frame, shaped {@code [1]}
	 * @param frameCount the number of frames of the whole signal, shaped {@code [1]}
	 * @param size       the number of elements
	 * @return the validity of each element, shaped {@code [size]}
	 */
	private CollectionProducer frameValidity(CollectionProducer frameIndex, Producer<PackedCollection> firstFrame,
											 Producer<PackedCollection> frameCount, int size) {
		CollectionProducer remaining = repeat(0, size, c(frameCount).subtract(c(firstFrame))).reshape(shape(size));
		return greaterThan(remaining, frameIndex.add(c(0.5)), c(1.0), c(0.0));
	}

	/**
	 * Selects one component of spectra in {@linkplain SpectralFeatures#polar polar form}: the
	 * magnitudes ({@code component} 0) or the phases ({@code component} 1).
	 *
	 * @param polarFrames the spectra in polar form, shaped {@code [numFrames, fftSize, 2]}
	 * @param component   0 for the magnitude, 1 for the phase
	 * @return the component of every bin, flattened to {@code [numFrames * fftSize]}
	 */
	private CollectionProducer polarComponent(Producer<PackedCollection> polarFrames, int component) {
		TraversalPolicy shape = shape(polarFrames);
		return subset(shape(shape.length(0), shape.length(1), 1), polarFrames, 0, 0, component)
				.reshape(shape(shape.getTotalSize() / 2));
	}

	/**
	 * Checks that {@code frames} holds spectra shaped {@code [numFrames, fftSize, 2]}.
	 *
	 * @param operation the name of the operation, for the error message
	 * @param frames    the spectra
	 * @return the shape of {@code frames}
	 * @throws IllegalArgumentException if {@code frames} is not shaped {@code [numFrames, fftSize, 2]}
	 */
	private TraversalPolicy requireSpectra(String operation, Producer<PackedCollection> frames) {
		TraversalPolicy shape = shape(frames);
		if (shape.getDimensions() != 3 || shape.length(2) != 2) {
			throw new IllegalArgumentException(
					operation + " frames must be shaped [numFrames, fftSize, 2], not " + shape);
		}
		return shape;
	}

	/**
	 * Computes the phase advance of each bin's centre frequency over one hop, in turns reduced
	 * modulo one: the integer {@code (k * hop) mod fftSize} divided by {@code fftSize}. Forming the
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
	 * @return the reduced bin-centre advance, in turns in {@code [0, 1)}, flattened from
	 *         {@code [numFrames, fftSize]}
	 */
	private CollectionProducer binCentreAdvance(int hop, int numFrames, int fftSize) {
		CollectionProducer perBin = multiplyMod(integers(0, fftSize), c((double) (hop % fftSize)), fftSize)
				.multiply(c(1.0 / fftSize));
		return repeat(0, numFrames, perBin).reshape(shape(numFrames * fftSize));
	}

	/**
	 * Computes, for each frame of the chain that {@link #phaseVocoderPhase} scans (the last context
	 * frame followed by the block's target frames), the chain index of the most recent segment
	 * start at or before it. The last context frame always starts a segment, and so does every
	 * target frame that is a transient onset or is the first frame of the signal. The segment start
	 * is the {@linkplain #cumulativeMax running maximum} of the start indices, quadratic in the block
	 * size and independent of the signal length.
	 *
	 * <h3>Transients</h3>
	 * <p>A frame is a transient onset, at which the synthesis phase restarts from the measured
	 * analysis phase, when its spectral flux (the summed positive magnitude change from the previous
	 * frame) exceeds {@link #ONSET_FLUX_FACTOR} times the lowest flux of the
	 * {@link #ONSET_HISTORY} frames before it, and its power exceeds the lowest of theirs by more
	 * than {@link #ONSET_RELATIVE_FLUX} of its own. Flux into the first frame of the signal, or into
	 * any frame before it, reads as silence, and frames before the signal are left out of the power
	 * history, so a signal that starts at full level resets only at its first frame. The first criterion
	 * adapts to the material; the second ignores rises too small relative to what was already
	 * sounding, so neither steady tonal material, whose flux is rounding noise, nor steady noise resets. Measured
	 * against the lowest of the history, the level before the onset, both criteria hold in every
	 * frame of the rise while the analysis window fills with the new sound, so the last reset of
	 * an onset (or of the start of the signal, whose first frames are half silence) holds the phases
	 * of a window filled with it. Resetting only at the first frame of the rise would propagate the
	 * phases of a partly filled window, whose bins do not describe one sinusoid each, and the
	 * synthesis frames would no longer overlap coherently.
	 * Both read only frames inside the block and its context, which is why a block needs
	 * {@link #PHASE_VOCODER_CONTEXT} context frames: the detector is local, so a block-wise stretch
	 * decides exactly the onsets the whole-signal stretch decides.</p>
	 *
	 * @param polarFrames the context and target frames in {@linkplain SpectralFeatures#polar polar
	 *                    form}, shaped {@code [PHASE_VOCODER_CONTEXT + blockFrames, fftSize, 2]}
	 * @param firstFrame  the index, within the whole signal, of the first target frame, shaped {@code [1]}
	 * @return the segment-start chain index of each chain frame, shaped {@code [blockFrames + 1]}
	 * @throws IllegalArgumentException if {@code polarFrames} is not shaped {@code [frames, fftSize, 2]}
	 */
	default CollectionProducer phaseVocoderSegments(Producer<PackedCollection> polarFrames,
													Producer<PackedCollection> firstFrame) {
		TraversalPolicy shape = requireSpectra("phaseVocoderSegments", polarFrames);
		int numFrames = shape.length(0);
		int fftSize = shape.length(1);
		int blockFrames = numFrames - PHASE_VOCODER_CONTEXT;
		int chain = blockFrames + 1;
		int transitions = numFrames - 1;
		CollectionProducer magnitudes = polarComponent(polarFrames, 0).reshape(shape(numFrames, fftSize));
		CollectionProducer current = magnitudes.subset(shape(transitions, fftSize), 1, 0);
		CollectionProducer rise = current.subtract(magnitudes.subset(shape(transitions, fftSize), 0, 0));

		CollectionProducer flux = sum(rectify(rise).traverse(1)).reshape(shape(transitions));
		CollectionProducer power = sum(sq(current).traverse(1)).reshape(shape(transitions));

		// flux into the first frame of the signal, or into one before it, is silence;
		// frames before the signal have no power to compare with
		CollectionProducer entered = repeat(0, transitions, c(firstFrame)).reshape(shape(transitions))
				.add(integers(0, transitions)).add(c((double) (1 - PHASE_VOCODER_CONTEXT)));
		CollectionProducer countedFlux = greaterThan(entered, c(0.5), flux, c(0.0));
		CollectionProducer countedPower = greaterThan(entered, c(-0.5), power, c(ONSET_EXCLUDED_ENERGY));

		CollectionProducer margin = min(onsetMargin(countedFlux, 1.0 / ONSET_FLUX_FACTOR, blockFrames),
				onsetMargin(countedPower, 1.0 - ONSET_RELATIVE_FLUX, blockFrames));
		CollectionProducer onset = greaterThan(margin, c(0.0), c(1.0), c(0.0));
		CollectionProducer signalFrame = entered.subset(shape(blockFrames), ONSET_HISTORY);
		CollectionProducer start = greaterThan(c(0.5), signalFrame.abs(), c(1.0), onset);

		// chain frame 0 starts the first segment, whose index is zero
		return cumulativeMax(pad(shape(chain), start, 1).multiply(integers(0, chain))).reshape(shape(chain));
	}

	/**
	 * Computes how far each target frame's value, scaled, exceeds the lowest value of the
	 * {@link #ONSET_HISTORY} frames before it: one of the two criteria of a transient onset (see
	 * {@link #phaseVocoderSegments}), met when it is positive.
	 *
	 * @param values      the flux or the power of the {@link #ONSET_HISTORY} frames before the first
	 *                    target frame and of every target frame
	 * @param scale       the factor applied to a target frame's own value
	 * @param blockFrames the number of target frames
	 * @return the margin of each target frame, shaped {@code [blockFrames]}
	 */
	private CollectionProducer onsetMargin(CollectionProducer values, double scale, int blockFrames) {
		CollectionProducer history = enumerate(0, ONSET_HISTORY, 1,
				values.subset(shape(ONSET_HISTORY + blockFrames - 1), 0));
		CollectionProducer lowest = min(history.reshape(shape(blockFrames, ONSET_HISTORY)).traverse(1))
				.reshape(shape(blockFrames));
		return values.subset(shape(blockFrames), ONSET_HISTORY).multiply(c(scale)).subtract(lowest);
	}

	/**
	 * Overlap-adds frames: each of the {@code outputLength} samples sums the contributions of the
	 * frames that cover it. Every form of the COLA-normalised inverse STFT (the whole-signal
	 * {@link #istft} and the block-wise {@link #overlapAccumulate}) builds both its numerator, from
	 * the windowed frames, and its denominator, from the window product they carry, here.
	 *
	 * @param source       the values to overlap-add: one frame after another, flattened to
	 *                     {@code [numFrames*fftSize]}, when {@code framed}; otherwise one
	 *                     {@code [fftSize]} window that every frame shares
	 * @param framed       whether {@code source} holds every frame or a single shared window
	 * @param numFrames    the number of frames
	 * @param fftSize      the frame length
	 * @param hopSize      the synthesis hop
	 * @param overlaps     the maximum number of frames covering any sample, {@code ceil(fftSize/hopSize)}
	 * @param outputLength the number of samples
	 * @return the overlap-added samples, shaped {@code [outputLength]}
	 */
	private CollectionProducer overlapSum(CollectionProducer source, boolean framed, int numFrames, int fftSize,
										  int hopSize, int overlaps, int outputLength) {
		return sum(overlapGather(source, framed, numFrames, fftSize, hopSize, overlaps, outputLength)
				.reshape(shape(outputLength, overlaps).traverse(1))).reshape(shape(outputLength));
	}

	/**
	 * Gathers, for every output sample and every frame that may cover it, the value that frame
	 * contributes: the result is shaped {@code [outputLength, overlaps]}, and entry {@code (n, j)}
	 * is read from frame {@code t = floor(n/hop) - j} at offset {@code n - t*hop}, or is zero when
	 * that frame does not exist or does not reach sample {@code n}.
	 *
	 * <p>The frame, the offset and the validity test are integer arithmetic on the output index, so
	 * they are exact for a signal of any length. Held as values, positions beyond {@code 2^24} are
	 * rounded in single precision, and the quotient of an exact multiple of the hop can round below
	 * the frame it starts.</p>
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
