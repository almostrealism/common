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
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.expression.Conditional;
import io.almostrealism.expression.Expression;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.MatrixFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.IndexProjectionProducerComputation;
import org.almostrealism.time.computations.FourierTransform;
import org.almostrealism.time.computations.PhaseUnwrapComputation;
import org.almostrealism.time.computations.WindowComputation;

import java.util.List;
import java.util.function.Function;

/**
 * The one-dimensional Fourier analysis of signals: the FFT and a direct DFT for lengths that are
 * not powers of two, window functions, the short-time Fourier transform, mel filterbanks, and the
 * log-mel front ends of audio models built on them ({@link #logMelSpectrogram} as {@code torchaudio}
 * computes it, {@link #whisperLogMelSpectrogram} as Whisper-style feature extractors compute it),
 * together with the onset-strength envelope and MFCCs derived from the same spectra.
 *
 * <p>It sits between {@link SpectralFeatures}, the complex-spectrum helpers and multidimensional
 * transforms it builds on, and {@link TemporalFeatures}, which extends it with filtering,
 * interpolation and iteration; a type that implements {@link TemporalFeatures} therefore has every
 * method here.</p>
 *
 * <p>Like all {@code Features} interfaces, this is a mixin: a type that needs these operations
 * should <em>implement</em> it rather than accept or hold an instance.</p>
 *
 * @see FourierTransform
 * @see WindowComputation
 * @author Michael Murray
 */
public interface SpectrogramFeatures extends SpectralFeatures {

	/**
	 * Creates a forward Fast Fourier Transform.
	 *
	 * @param bins Number of frequency bins (should be power of 2)
	 * @param input Producer providing complex input signal
	 * @param requirements Optional compute requirements
	 * @return An FFT computation
	 * @see FourierTransform
	 */
	default FourierTransform fft(int bins, Producer<PackedCollection> input,
								 ComputeRequirement... requirements) {
		return fft(bins, false, input, requirements);
	}

	/**
	 * Creates an Inverse Fast Fourier Transform.
	 *
	 * @param bins Number of frequency bins (should be power of 2)
	 * @param input Producer providing complex frequency-domain signal
	 * @param requirements Optional compute requirements
	 * @return An IFFT computation
	 * @see FourierTransform
	 */
	default FourierTransform ifft(int bins, Producer<PackedCollection> input,
								  ComputeRequirement... requirements) {
		return fft(bins, true, input, requirements);
	}

	/**
	 * Extends a half spectrum into the conjugate symmetric full spectrum whose
	 * inverse transform is real valued.
	 *
	 * <p>The input is the interleaved (real, imaginary) spectrum for bins
	 * {@code 0} through {@code n - 1}, shaped {@code (n, 2)}. The result is
	 * shaped {@code (2n, 2)}: bins {@code 0} through {@code n - 1} are carried
	 * over unchanged, the Nyquist bin {@code n} is zero, and bins {@code n + 1}
	 * through {@code 2n - 1} are the complex conjugates of their positive
	 * frequency counterparts, so that {@code X[2n - k] = conj(X[k])}.</p>
	 *
	 * <p>A leading dimension may be present, in which case every spectrum it
	 * contains is extended independently: an input shaped {@code (f, n, 2)}
	 * produces {@code (f, 2n, 2)}. Extending a whole sequence of frames as one
	 * computation is the reason this is expressed over an arbitrary leading
	 * dimension rather than one frame at a time.</p>
	 *
	 * <p>Whether the result is genuinely real valued after the inverse transform
	 * additionally requires the DC bin to be real; that is a property of the input
	 * this method preserves rather than imposes, since a caller that has already
	 * assigned zero phase to bin {@code 0} should not pay for a second correction.</p>
	 *
	 * @param half the interleaved half spectrum, shaped {@code (n, 2)} or {@code (f, n, 2)}
	 * @return a producer for the interleaved full spectrum, with the bin count doubled
	 * @throws IllegalArgumentException if the last dimension of the input is not 2
	 */
	default CollectionProducer conjugateSymmetric(Producer<PackedCollection> half) {
		TraversalPolicy inputShape = shape(half);
		int dimensions = inputShape.getDimensions();

		if (dimensions < 2 || inputShape.length(dimensions - 1) != 2) {
			throw new IllegalArgumentException(
					"A half spectrum must have an interleaved final dimension of 2");
		}

		int axis = dimensions - 2;
		int bins = inputShape.length(axis);
		int total = 2 * bins;

		long dims[] = new long[dimensions];
		for (int i = 0; i < dimensions; i++) {
			dims[i] = inputShape.length(i);
		}
		dims[axis] = total;
		TraversalPolicy outputShape = new TraversalPolicy(dims);

		CollectionProducer mirrored = new IndexProjectionProducerComputation(
				"conjugateSymmetric", outputShape,
				idx -> {
					Expression[] pos = outputShape.position(idx);
					pos[axis] = Conditional.of(pos[axis].greaterThan(e(bins)),
							e(total).subtract(pos[axis]), pos[axis].imod(bins));
					return inputShape.index(pos);
				}, half);

		return mirrored.multiply(
				conjugationSigns(bins, outputShape.getTotalSize()).reshape(outputShape));
	}

	/**
	 * Produces the per element multiplier that turns a mirrored spectrum into a
	 * conjugate symmetric one: the imaginary part of every negative frequency is
	 * negated, and the Nyquist bin is removed entirely.
	 *
	 * <p>The multipliers repeat every {@code 4 * bins} elements, so a run long
	 * enough to cover several spectra applies the same correction to each.</p>
	 *
	 * @param bins   the number of positive frequency bins
	 * @param length the total number of multipliers to produce
	 * @return a producer for the multipliers, ordered to match an interleaved
	 *         spectrum of {@code 2 * bins} complex values per frame
	 */
	private CollectionProducer conjugationSigns(int bins, long length) {
		int total = 2 * bins;

		CollectionProducer index = integers(0, (int) length);
		CollectionProducer column = index.mod(2.0);
		CollectionProducer row = index.subtract(column).divide(c(2.0)).mod((double) total);

		CollectionProducer retained = greaterThan(abs(row.subtract(c(bins))), c(0.5), c(1.0), c(0.0));
		CollectionProducer negated = greaterThan(row, c(bins), c(1.0), c(0.0)).multiply(column);
		return retained.multiply(c(1.0).subtract(negated.multiply(2.0)));
	}

	/**
	 * Creates a Fast Fourier Transform with explicit forward/inverse specification.
	 *
	 * @param bins Number of frequency bins (should be power of 2)
	 * @param inverse If true, performs IFFT; if false, performs FFT
	 * @param input Producer providing input signal
	 * @param requirements Optional compute requirements
	 * @return An FFT/IFFT computation
	 * @see FourierTransform
	 */
	default FourierTransform fft(int bins, boolean inverse,
								 Producer<PackedCollection> input,
								 ComputeRequirement... requirements) {
		TraversalPolicy shape = shape(input);

		int targetAxis = shape.getDimensions() - 2;

		if (shape.getDimensions() > 1 && shape.getTraversalAxis() != targetAxis) {
			input = traverse(targetAxis, input);
		}

		int count = shape(input).getCount();

		if (count > 1 && shape.getDimensions() < 3) {
			throw new IllegalArgumentException();
		}

		FourierTransform fft = new FourierTransform(count, bins, inverse, input);
		if (requirements.length > 0) fft.setComputeRequirements(List.of(requirements));
		return fft;
	}

	/**
	 * Computes the discrete Fourier transform of real sequences of any length,
	 * {@code X[k] = sum over n of x[n] e^(-2 pi i k n / size)}, for every run of {@code size}
	 * consecutive values of the input. Where {@link #fft} needs a power of two, this accepts every
	 * length, such as the 400-sample windows of Whisper-style feature extractors.
	 *
	 * <p>The transform is two matrix products of the runs with a cosine and a sine basis that are
	 * built in the graph from their indices; the phase index {@code k n} is reduced modulo
	 * {@code size} first, so every angle lies in {@code [0, 2 pi)}. It costs {@code size} squared
	 * multiplications per run, which for window lengths of a few hundred samples is a small dense
	 * product.</p>
	 *
	 * @param size the transform length
	 * @param real the real sequences, of any shape whose total size is a multiple of {@code size}
	 * @return the spectra, shape {@code [runs, size, 2]}, with interleaved real and imaginary parts
	 * @throws IllegalArgumentException if {@code size} is not positive or does not divide the input
	 */
	default CollectionProducer dft(int size, Producer<PackedCollection> real) {
		long total = shape(real).getTotalSizeLong();
		if (size <= 0 || total % size != 0) {
			throw new IllegalArgumentException("A DFT of length " + size
					+ " needs an input whose size is a multiple of it, got " + total);
		}

		int runs = (int) (total / size);
		CollectionProducer index = integers(0, size * size);
		CollectionProducer n = floor(index.divide(c((double) size)));
		CollectionProducer k = mod(index, c((double) size));
		CollectionProducer angle = mod(n.multiply(k), c((double) size)).multiply(c(2.0 * Math.PI / size));

		TraversalPolicy basis = shape(size, size);
		CollectionProducer sequences = c(real).reshape(shape(runs, size));
		CollectionProducer re = matmul(sequences, cos(angle).reshape(basis));
		CollectionProducer im = matmul(sequences, sin(angle).minus().reshape(basis));

		TraversalPolicy flat = shape(runs * size);
		return complexFromParts(re.reshape(flat), im.reshape(flat)).reshape(shape(runs, size, 2));
	}

	// ==================== Window Functions ====================

	/**
	 * Creates a Hann (Hanning) window of the specified size.
	 *
	 * <p>The Hann window is a good general-purpose window with moderate frequency
	 * resolution and low spectral leakage. Formula: w[n] = 0.5 * (1 - cos(2*PI * n / (N-1)))</p>
	 *
	 * @param size the window size (number of coefficients)
	 * @return a WindowComputation that generates Hann window coefficients
	 * @see WindowComputation
	 */
	default WindowComputation hannWindow(int size) {
		return WindowComputation.hann(size);
	}

	/**
	 * Creates a Hamming window of the specified size.
	 *
	 * <p>The Hamming window has slightly better side lobe suppression than Hann
	 * but doesn't reach zero at boundaries. Formula: w[n] = 0.54 - 0.46 * cos(2*PI * n / (N-1))</p>
	 *
	 * @param size the window size (number of coefficients)
	 * @return a WindowComputation that generates Hamming window coefficients
	 * @see WindowComputation
	 */
	default WindowComputation hammingWindow(int size) {
		return WindowComputation.hamming(size);
	}

	/**
	 * Creates a Blackman window of the specified size.
	 *
	 * <p>The Blackman window has excellent side lobe suppression (-58 dB) but
	 * a wider main lobe than Hann/Hamming. Good for high dynamic range signals.</p>
	 *
	 * @param size the window size (number of coefficients)
	 * @return a WindowComputation that generates Blackman window coefficients
	 * @see WindowComputation
	 */
	default WindowComputation blackmanWindow(int size) {
		return WindowComputation.blackman(size);
	}

	/**
	 * Creates a Bartlett (triangular) window of the specified size.
	 *
	 * <p>The Bartlett window is a simple linear taper with lower side lobe
	 * suppression but computationally simple.</p>
	 *
	 * @param size the window size (number of coefficients)
	 * @return a WindowComputation that generates Bartlett window coefficients
	 * @see WindowComputation
	 */
	default WindowComputation bartlettWindow(int size) {
		return WindowComputation.bartlett(size);
	}

	/**
	 * Creates a flat-top window of the specified size.
	 *
	 * <p>The flat-top window is optimized for amplitude accuracy in spectral analysis.
	 * It has a very wide main lobe but minimal amplitude error for sinusoidal components.</p>
	 *
	 * @param size the window size (number of coefficients)
	 * @return a WindowComputation that generates flat-top window coefficients
	 * @see WindowComputation
	 */
	default WindowComputation flattopWindow(int size) {
		return WindowComputation.flattop(size);
	}

	/**
	 * Creates a window computation for the specified type and size.
	 *
	 * @param type the window function type
	 * @param size the window size (number of coefficients)
	 * @return a WindowComputation that generates window coefficients
	 * @see WindowComputation.Type
	 */
	default WindowComputation window(WindowComputation.Type type, int size) {
		return new WindowComputation(type, size);
	}

	/**
	 * Applies a window function to a signal by element-wise multiplication.
	 *
	 * <p>This is a convenience method that generates window coefficients and
	 * multiplies them with the input signal.</p>
	 *
	 * @param signal the input signal producer
	 * @param type the window function type to apply
	 * @return a producer that outputs the windowed signal
	 * @see WindowComputation.Type
	 */
	default CollectionProducer applyWindow(Producer<PackedCollection> signal,
										   WindowComputation.Type type) {
		TraversalPolicy shape = shape(signal);
		int size = shape.getSize();
		WindowComputation window = new WindowComputation(type, size);
		return multiply(signal, window);
	}

	/**
	 * Unwraps phase angles to produce a continuous phase sequence.
	 *
	 * <p>Phase values from atan2 are wrapped to the range [-PI, PI]. This method
	 * detects discontinuities (jumps greater than PI) and adjusts the phase values
	 * by adding or subtracting 2*PI to make the phase continuous.</p>
	 *
	 * <p>This is essential for:</p>
	 * <ul>
	 *   <li>Phase vocoder applications</li>
	 *   <li>Instantaneous frequency estimation</li>
	 *   <li>Phase-based audio effects</li>
	 * </ul>
	 *
	 * <h3>Example Usage</h3>
	 * <pre>{@code
	 * // Compute unwrapped phase from complex FFT output
	 * Producer<PackedCollection> signal = ...;
	 * FourierTransform fft = fft(1024, signal);
	 *
	 * // Get phase and unwrap, all in one computation graph
	 * CollectionProducer complex = fft.reshape(512, 2);
	 * CollectionProducer unwrapped = unwrapPhase(phase(complex));
	 * }</pre>
	 *
	 * @param wrappedPhase Producer of the wrapped phase values (from phase() method)
	 * @return A producer for the unwrapped (continuous) phase values
	 */
	default CollectionProducer unwrapPhase(Producer<PackedCollection> wrappedPhase) {
		int size = shape(wrappedPhase).getTotalSize();
		return new PhaseUnwrapComputation(shape(size).traverseEach(), wrappedPhase);
	}

	/**
	 * Wraps each angle to the principal interval {@code [-pi, pi)}, the element-wise counterpart of
	 * {@link #unwrapPhase}: the result differs from the input by a whole number of turns and is the
	 * smallest such angle in magnitude.
	 *
	 * <p>The angle is read once: the floating-point remainder truncates toward zero, so the first
	 * remainder of {@code angle + pi} lies in {@code (-2*pi, 2*pi)} and a second remainder, after
	 * adding a turn, brings it into {@code [0, 2*pi)}. Reading the angle once keeps the expression,
	 * and every structure built from it, the size of its input however deeply wraps are nested.</p>
	 *
	 * @param angle the angles, in radians
	 * @return a producer for {@code ((angle + pi) mod 2*pi + 2*pi) mod 2*pi - pi}
	 */
	default CollectionProducer wrapPhase(Producer<PackedCollection> angle) {
		return wrapPhase(angle, 2.0 * Math.PI);
	}

	/**
	 * Wraps each value to the principal interval {@code [-period/2, period/2)} of a period: the
	 * result differs from the input by a whole number of periods. With a period of {@code 2*pi} this
	 * is {@link #wrapPhase(Producer)}; with a period of one it wraps phases measured in turns
	 * (cycles), which a computation that wraps the same phase many times should prefer on a
	 * single-precision backend. A single-precision {@code 2*pi} is about {@code 1.7e-7} from the true
	 * value, so every wrap in radians shifts the phase by that much per turn removed, and a phase
	 * wrapped once per frame drifts linearly; a period of one is exact, and the remainder it takes
	 * is exact.
	 *
	 * <p>The value is read once (see {@link #wrapPhase(Producer)}).</p>
	 *
	 * @param value  the values
	 * @param period the period, positive
	 * @return a producer for {@code ((value + period/2) mod period + period) mod period - period/2}
	 */
	default CollectionProducer wrapPhase(Producer<PackedCollection> value, double period) {
		double half = period / 2.0;
		return c(value).add(c(half)).mod(period).add(c(period)).mod(period).subtract(c(half));
	}

	// ==================== Short-Time Fourier Transform (STFT) ====================

	/**
	 * Computes the Short-Time Fourier Transform (STFT) with Hann window.
	 *
	 * <p>This is a convenience method that uses a Hann window, which is the most
	 * common choice for general-purpose spectral analysis.</p>
	 *
	 * @param fftSize The frame size (any positive size; see {@link #stft(int, int, WindowComputation.Type,
	 *                Producer, int, ComputeRequirement...)})
	 * @param hopSize The hop size (number of samples between frames)
	 * @param signal  The input time-domain signal
	 * @return CollectionProducer with shape [numFrames, fftSize, 2]
	 */
	default CollectionProducer stft(int fftSize, int hopSize, Producer<PackedCollection> signal) {
		return stft(fftSize, hopSize, WindowComputation.Type.HANN, signal);
	}

	/**
	 * Computes the Short-Time Fourier Transform (STFT).
	 *
	 * <p>The STFT divides a signal into overlapping frames, applies a window function
	 * to each frame, and computes the FFT. The result is a time-frequency representation
	 * (spectrogram) showing how frequency content changes over time.</p>
	 *
	 * <h3>Output Format</h3>
	 * <p>Returns a 3D array with shape [numFrames, fftSize, 2] where the last dimension
	 * contains [real, imaginary] pairs for complex FFT output.</p>
	 *
	 * <h3>Common Configurations</h3>
	 * <table border="1">
	 * <caption>Typical STFT Settings</caption>
	 * <tr><th>Application</th><th>FFT Size</th><th>Hop Size</th><th>Overlap</th></tr>
	 * <tr><td>Music analysis</td><td>2048</td><td>512</td><td>75%</td></tr>
	 * <tr><td>Speech analysis</td><td>512</td><td>128</td><td>75%</td></tr>
	 * <tr><td>Fast tracking</td><td>256</td><td>64</td><td>75%</td></tr>
	 * </table>
	 *
	 * <h3>Example</h3>
	 * <pre>{@code
	 * // Create STFT for music analysis
	 * Producer<PackedCollection> audio = ...;
	 * CollectionProducer spectrogram = stft(2048, 512, WindowComputation.Type.HANN, audio);
	 * PackedCollection result = spectrogram.evaluate();
	 *
	 * // Get power spectrum of each frame
	 * CollectionProducer power = powerSpectrum(spectrogram.reshape(-1, 2));
	 * }</pre>
	 *
	 * @param fftSize    The frame size (any positive size)
	 * @param hopSize    The hop size (number of samples between frames)
	 * @param windowType The window function type to apply
	 * @param signal     The input time-domain signal
	 * @return CollectionProducer with shape [numFrames, fftSize, 2]
	 */
	default CollectionProducer stft(int fftSize, int hopSize,
									WindowComputation.Type windowType,
									Producer<PackedCollection> signal) {
		int signalLength = shape(signal).getSize();
		int numFrames = computeNumFrames(signalLength, fftSize, hopSize);
		return stft(fftSize, hopSize, windowType, signal, numFrames);
	}

	/**
	 * Computes the STFT with explicit number of frames.
	 *
	 * <p>Use this when you want to control the exact number of output frames,
	 * such as when the signal length is not known at construction time.</p>
	 *
	 * @param fftSize    The frame size (any positive size)
	 * @param hopSize    The hop size (number of samples between frames)
	 * @param windowType The window function type to apply
	 * @param signal     The input time-domain signal
	 * @param numFrames  The number of frames to compute
	 * @return CollectionProducer with shape [numFrames, fftSize, 2]
	 */
	default CollectionProducer stft(int fftSize, int hopSize,
									WindowComputation.Type windowType,
									Producer<PackedCollection> signal,
									int numFrames) {
		return stft(fftSize, hopSize, windowType, signal, numFrames, new ComputeRequirement[0]);
	}

	/**
	 * Computes the STFT with specified compute requirements.
	 *
	 * <p>All frames are gathered into a single {@code [numFrames, fftSize]} collection,
	 * windowed together, and transformed together. The number of compiled kernels therefore
	 * does not grow with the number of frames. The gather is one indexed read of the signal
	 * (element {@code j} of frame {@code i} is sample {@code i * hopSize + j}), so the number
	 * of kernel arguments does not grow with the number of frames either.</p>
	 *
	 * <p>A frame size that is a power of two is transformed by one batched {@link FourierTransform};
	 * any other size by the {@link #dft direct DFT}, a dense product that is exact for every
	 * length. The requirements apply to the FFT only.</p>
	 *
	 * @param fftSize      The frame size (any positive size)
	 * @param hopSize      The hop size (number of samples between frames)
	 * @param windowType   The window function type to apply
	 * @param signal       The input time-domain signal
	 * @param numFrames    The number of frames to compute
	 * @param requirements Compute requirements for hardware acceleration
	 * @return CollectionProducer with shape [numFrames, fftSize, 2]
	 */
	default CollectionProducer stft(int fftSize, int hopSize,
									WindowComputation.Type windowType,
									Producer<PackedCollection> signal,
									int numFrames,
									ComputeRequirement... requirements) {
		if (fftSize <= 0) {
			throw new IllegalArgumentException("Frame size must be positive: " + fftSize);
		}
		if (hopSize <= 0) {
			throw new IllegalArgumentException("Hop size must be positive: " + hopSize);
		}

		TraversalPolicy outputShape = shape(numFrames, fftSize, 2);
		TraversalPolicy framesShape = shape(numFrames, fftSize);

		CollectionProducer position = integers(0, numFrames * fftSize);
		CollectionProducer sample = floor(position.divide(c((double) fftSize))).multiply(c((double) hopSize))
				.add(mod(position, c((double) fftSize)));
		CollectionProducer framed = c(framesShape, signal, sample);

		CollectionProducer windowed = multiply(framed, repeat(0, numFrames, window(windowType, fftSize)));
		if (!isPowerOfTwo(fftSize)) {
			return dft(fftSize, windowed);
		}

		TraversalPolicy samplesShape = shape(numFrames * fftSize);
		CollectionProducer complexFrames = complexFromParts(
				windowed.reshape(samplesShape), zeros(samplesShape)).reshape(outputShape);
		return fft(fftSize, complexFrames, requirements).reshape(outputShape);
	}

	/**
	 * Computes the number of STFT frames for a given signal length.
	 *
	 * @param signalLength The length of the input signal
	 * @param fftSize      The FFT frame size
	 * @param hopSize      The hop size
	 * @return The number of complete frames that can be extracted
	 */
	static int computeNumFrames(int signalLength, int fftSize, int hopSize) {
		if (signalLength < fftSize) {
			return 0;
		}
		return (signalLength - fftSize) / hopSize + 1;
	}

	/**
	 * Checks if n is a power of two.
	 */
	private static boolean isPowerOfTwo(int n) {
		return n > 0 && (n & (n - 1)) == 0;
	}

	// ==================== Mel Filterbank ====================

	/**
	 * Applies a mel filterbank to a power spectrum with default frequency range.
	 *
	 * <p>Uses 0 Hz as minimum and sampleRate/2 as maximum frequency.</p>
	 *
	 * @param fftSize       The FFT size used to compute the power spectrum
	 * @param sampleRate    The sample rate of the original signal
	 * @param numMelBands   The number of mel bands (filters)
	 * @param powerSpectrum The input power spectrum producer
	 * @return CollectionProducer with shape [numMelBands]
	 */
	default CollectionProducer melFilterBank(int fftSize, int sampleRate, int numMelBands,
											 Producer<PackedCollection> powerSpectrum) {
		return melFilterBank(fftSize, sampleRate, numMelBands, 0, sampleRate / 2.0, powerSpectrum);
	}

	/**
	 * Applies a mel filterbank to a power spectrum.
	 *
	 * <p>The mel filterbank applies a set of overlapping triangular filters
	 * that are equally spaced on the mel (perceptual) frequency scale.
	 * This is commonly used for:</p>
	 * <ul>
	 *   <li>MFCC (Mel-Frequency Cepstral Coefficients) extraction</li>
	 *   <li>Audio classification features</li>
	 *   <li>Speech recognition preprocessing</li>
	 * </ul>
	 *
	 * <h3>Example</h3>
	 * <pre>{@code
	 * // Compute mel spectrogram from audio
	 * Producer<PackedCollection> audio = ...;
	 * CollectionProducer spectrogram = stft(1024, 256, audio);
	 * PackedCollection result = spectrogram.evaluate();
	 *
	 * // For each frame, get power spectrum and apply mel filterbank
	 * CollectionProducer frame = cp(result).subset(shape(1024, 2), 0);
	 * CollectionProducer power = powerSpectrum(frame);
	 *
	 * CollectionProducer melEnergies = melFilterBank(1024, 22050, 40, 0, 8000, power);
	 * PackedCollection energies = melEnergies.evaluate();
	 * }</pre>
	 *
	 * @param fftSize       The FFT size used to compute the power spectrum
	 * @param sampleRate    The sample rate of the original signal
	 * @param numMelBands   The number of mel bands (filters)
	 * @param fMin          The minimum frequency in Hz
	 * @param fMax          The maximum frequency in Hz
	 * @param powerSpectrum The input power spectrum producer
	 * @return CollectionProducer with shape [numMelBands]
	 */
	default CollectionProducer melFilterBank(int fftSize, int sampleRate, int numMelBands,
											 double fMin, double fMax,
											 Producer<PackedCollection> powerSpectrum) {
		CollectionProducer filterbankMatrix = melFilterbankMatrix(fftSize, sampleRate, numMelBands, fMin, fMax);
		TraversalPolicy outputShape = shape(numMelBands);
		return MatrixFeatures.getInstance()
				.matmul(filterbankMatrix, powerSpectrum).reshape(outputShape);
	}

	/**
	 * Returns the computation of a mel filterbank matrix.
	 *
	 * <p>The matrix has shape [numMelBands, numFreqBins] where numFreqBins = fftSize/2 + 1.
	 * Each row contains the filter weights for one mel band. The weights depend only on the
	 * configuration, so the computation has no inputs; deciding whether to realize it once
	 * ahead of the products that read it is left to {@code Process.optimize}.</p>
	 *
	 * <p>Every weight is computed on the device as a function of the element's band index m
	 * and frequency bin index k. The FFT bin index of mel point p is
	 * {@code floor((fftSize + 1) / sampleRate * melToHz(melMin + p * melStep))}, and band m's
	 * weight at bin k is the triangle {@code max(0, min(rising, falling))} over the band's
	 * three consecutive bin points b0, b1, b2, restricted to bins in [b0, b2). A degenerate
	 * (empty) rising or falling region is given the out-of-range slope 2 so the other slope
	 * governs, matching the loop formulation this replaces, and its unused denominator is
	 * clamped to 1 so every lane's arithmetic stays finite even though only one branch of
	 * each selection is meaningful. Bin indices are integer-valued, so the closed and open
	 * range bounds are expressed exactly with strict comparisons.</p>
	 *
	 * @param fftSize     The FFT size
	 * @param sampleRate  The sample rate
	 * @param numMelBands The number of mel bands
	 * @param fMin        The minimum frequency in Hz
	 * @param fMax        The maximum frequency in Hz
	 * @return the producer of the matrix, shape [numMelBands, numFreqBins]
	 */
	default CollectionProducer melFilterbankMatrix(int fftSize, int sampleRate,
												   int numMelBands, double fMin, double fMax) {
		int numFreqBins = fftSize / 2 + 1;

		double melMin = hzToMel(fMin);
		double melStep = (hzToMel(fMax) - melMin) / (numMelBands + 1);
		double binScale = (fftSize + 1.0) / sampleRate;

		Function<CollectionProducer, CollectionProducer> bin = p ->
				floor(pow(c(10.0), p.multiply(c(melStep)).add(c(melMin)).divide(c(2595.0)))
						.subtract(c(1.0)).multiply(c(700.0 * binScale)));

		CollectionProducer index = integers(0, numMelBands * numFreqBins);
		CollectionProducer m = floor(index.divide(c(numFreqBins)));
		CollectionProducer k = mod(index, c(numFreqBins));

		CollectionProducer b0 = bin.apply(m);
		CollectionProducer b1 = bin.apply(m.add(c(1.0)));
		CollectionProducer b2 = bin.apply(m.add(c(2.0)));

		CollectionProducer rising = greaterThan(b1, b0,
				k.subtract(b0).divide(greaterThan(b1.subtract(b0), c(0.5), b1.subtract(b0), c(1.0))),
				c(2.0));
		CollectionProducer falling = greaterThan(b2, b1,
				b2.subtract(k).divide(greaterThan(b2.subtract(b1), c(0.5), b2.subtract(b1), c(1.0))),
				c(2.0));

		CollectionProducer slope = greaterThan(rising, falling, falling, rising);
		CollectionProducer weight = greaterThan(slope, c(0.0), slope, c(0.0));

		CollectionProducer mask = greaterThan(b0, k, c(0.0), c(1.0))
				.multiply(greaterThan(b2, k, c(1.0), c(0.0)));

		return mask.multiply(weight).reshape(shape(numMelBands, numFreqBins));
	}

	/**
	 * Pads a signal on both sides by reflecting it about its first and last samples, without
	 * repeating them: for a signal {@code [a, b, c, d]} and a padding of 2 the result is
	 * {@code [c, b, a, b, c, d, c, b]}. This is the {@code reflect} mode a centered STFT pads with,
	 * so that the first analysis window is centered on the first sample.
	 *
	 * <p>Every output element is gathered from the signal at the index
	 * {@code (n - 1) - |(n - 1) - |j - padding||}, computed in the graph from the output position
	 * {@code j}; a single reflection on each side is exact as long as the padding is shorter than
	 * the signal.</p>
	 *
	 * @param signal  the signal, of any shape (read as its flat sequence of samples)
	 * @param padding the number of samples added on each side
	 * @return the padded signal, shape {@code [n + 2 * padding]}
	 * @throws IllegalArgumentException if the padding is negative or not shorter than the signal
	 */
	default CollectionProducer reflectPad(Producer<PackedCollection> signal, int padding) {
		int length = shape(signal).getTotalSize();
		if (padding < 0 || padding >= length) {
			throw new IllegalArgumentException("Reflect padding of " + padding
					+ " requires a signal longer than the padding, got " + length + " samples");
		}

		int last = length - 1;
		CollectionProducer offset = abs(integers(0, length + 2 * padding).subtract(c((double) padding)));
		CollectionProducer index = c((double) last).subtract(abs(c((double) last).subtract(offset)));
		return c(shape(length + 2 * padding), signal, index);
	}

	/**
	 * Pads a signal on both sides by reflection, as {@link #reflectPad(Producer, int)} does, but
	 * treats only its first {@code validLength} samples as the signal: the samples after them are
	 * replaced by the reflection about the last valid sample, exactly as if the signal had been
	 * {@code validLength} samples long. The valid length is read at run time, so one compiled
	 * kernel pads clips of every length up to the buffer's.
	 *
	 * <p>Output element {@code j} is gathered from index {@code (L - 1) - |(L - 1) - |j - padding||}
	 * for a valid length {@code L}, clamped to the buffer. For the first {@code L + padding} outputs
	 * past the left padding this is the reflect padding of the {@code L}-sample signal, which is
	 * exact while the padding is shorter than {@code L}. Positions further along read clamped,
	 * meaningless samples, which a caller that only uses the frames of the valid samples never reads;
	 * the samples of the buffer after the first {@code L} are never read at all.</p>
	 *
	 * @param signal      the buffer, of any shape (read as its flat sequence of samples)
	 * @param padding     the number of samples added on each side
	 * @param validLength the number of valid samples at the start of the buffer, shape {@code [1]}
	 * @return the padded signal, shape {@code [n + 2 * padding]} for a buffer of {@code n} samples
	 * @throws IllegalArgumentException if the padding is negative
	 */
	default CollectionProducer reflectPad(Producer<PackedCollection> signal, int padding,
										  Producer<PackedCollection> validLength) {
		if (padding < 0) {
			throw new IllegalArgumentException("Reflect padding must not be negative, got " + padding);
		}

		int length = shape(signal).getTotalSize();
		int total = length + 2 * padding;
		CollectionProducer last = c(validLength).reshape(shape(1)).repeat(total).reshape(shape(total))
				.subtract(c(1.0));
		CollectionProducer offset = abs(integers(0, total).subtract(c((double) padding)));
		CollectionProducer index = max(last.subtract(abs(last.subtract(offset))), c(0.0));
		return c(shape(total), signal, min(index, c((double) (length - 1))));
	}

	/**
	 * Creates a triangular mel filterbank on the HTK mel scale, as the continuous (unquantized)
	 * filterbank of {@code torchaudio.functional.melscale_fbanks} with {@code norm=None} and
	 * {@code mel_scale="htk"} defines it. Unlike {@link #melFilterbankMatrix}, whose filter
	 * edges are rounded to FFT bins, every band here is the triangle between three consecutive
	 * mel points evaluated at the exact frequency of each bin, so the weights of a bin vary
	 * continuously with the band edges.
	 *
	 * <p>Bin {@code k} sits at {@code k * (sampleRate / 2) / (numFreqBins - 1)} Hz (with
	 * {@code sampleRate / 2} in integer division, as the reference does), the mel points are
	 * {@code numMelBands + 2} values equally spaced on the mel scale between {@code fMin} and
	 * {@code fMax}, and band {@code m}'s weight at frequency {@code f} is
	 * {@code max(0, min((f - lower) / (center - lower), (upper - f) / (upper - center)))} over its
	 * three points. The filters are not area-normalized.</p>
	 *
	 * @param fftSize     the FFT size, giving {@code fftSize / 2 + 1} frequency bins
	 * @param sampleRate  the sample rate in Hz
	 * @param numMelBands the number of mel bands
	 * @param fMin        the lowest mel point in Hz
	 * @param fMax        the highest mel point in Hz
	 * @return the filterbank, shape {@code [numFreqBins, numMelBands]}, so that a power spectrum
	 *         {@code [frames, numFreqBins]} times it is the mel spectrum {@code [frames, numMelBands]}
	 */
	default CollectionProducer htkMelFilterbank(int fftSize, int sampleRate, int numMelBands,
												double fMin, double fMax) {
		double melMin = hzToMel(fMin);
		double melStep = (hzToMel(fMax) - melMin) / (numMelBands + 1);
		return triangularFilterbank(fftSize, sampleRate, numMelBands, false, p ->
				pow(c(10.0), p.multiply(c(melStep)).add(c(melMin)).divide(c(2595.0)))
						.subtract(c(1.0)).multiply(c(700.0)));
	}

	/**
	 * Creates a triangular mel filterbank on the Slaney mel scale with Slaney area normalization,
	 * the filterbank of {@code librosa.filters.mel} with its defaults ({@code htk=False},
	 * {@code norm="slaney"}) and of Whisper-style feature extractors.
	 *
	 * <p>The bins and the triangles are those of {@link #htkMelFilterbank}; only the mel scale
	 * differs, linear below 1 kHz and logarithmic above it (see {@link #slaneyHzToMel}), and each
	 * band is scaled by {@code 2 / (upper - lower)} so that every filter has the same area.</p>
	 *
	 * @param fftSize     the FFT size, giving {@code fftSize / 2 + 1} frequency bins
	 * @param sampleRate  the sample rate in Hz
	 * @param numMelBands the number of mel bands
	 * @param fMin        the lowest mel point in Hz
	 * @param fMax        the highest mel point in Hz
	 * @return the filterbank, shape {@code [numFreqBins, numMelBands]}
	 */
	default CollectionProducer slaneyMelFilterbank(int fftSize, int sampleRate, int numMelBands,
												   double fMin, double fMax) {
		double melMin = slaneyHzToMel(fMin);
		double melStep = (slaneyHzToMel(fMax) - melMin) / (numMelBands + 1);
		double linearHz = 200.0 / 3.0;
		double logStep = Math.log(6.4) / 27.0;
		double breakMel = 1000.0 / linearHz;
		return triangularFilterbank(fftSize, sampleRate, numMelBands, true, p -> {
			CollectionProducer mel = p.multiply(c(melStep)).add(c(melMin));
			return greaterThan(mel, c(breakMel),
					exp(mel.subtract(c(breakMel)).multiply(c(logStep))).multiply(c(1000.0)),
					mel.multiply(c(linearHz)));
		});
	}

	/**
	 * Builds the triangular filters shared by the mel filterbanks: band {@code m}'s weight at the
	 * frequency {@code f} of bin {@code k} is
	 * {@code max(0, min((f - lower) / (center - lower), (upper - f) / (upper - center)))}, with
	 * {@code lower}, {@code center} and {@code upper} the band's three consecutive edges.
	 *
	 * @param fftSize        the FFT size, giving {@code fftSize / 2 + 1} frequency bins
	 * @param sampleRate     the sample rate in Hz
	 * @param numMelBands    the number of bands
	 * @param areaNormalized whether each band is scaled by {@code 2 / (upper - lower)}
	 * @param edgeHz         the frequency in Hz of the edge with the given index, from 0 to
	 *                       {@code numMelBands + 1}
	 * @return the filterbank, shape {@code [numFreqBins, numMelBands]}
	 */
	private CollectionProducer triangularFilterbank(int fftSize, int sampleRate, int numMelBands,
													boolean areaNormalized,
													Function<CollectionProducer, CollectionProducer> edgeHz) {
		int numFreqBins = fftSize / 2 + 1;
		double binHz = (double) (sampleRate / 2) / (numFreqBins - 1);

		CollectionProducer index = integers(0, numFreqBins * numMelBands);
		CollectionProducer frequency = floor(index.divide(c((double) numMelBands))).multiply(c(binHz));
		CollectionProducer band = mod(index, c((double) numMelBands));

		CollectionProducer lower = edgeHz.apply(band);
		CollectionProducer center = edgeHz.apply(band.add(c(1.0)));
		CollectionProducer upper = edgeHz.apply(band.add(c(2.0)));

		CollectionProducer rising = frequency.subtract(lower).divide(center.subtract(lower));
		CollectionProducer falling = upper.subtract(frequency).divide(upper.subtract(center));
		CollectionProducer weights = max(min(rising, falling), c(0.0));
		if (areaNormalized) {
			weights = weights.multiply(c(2.0).divide(upper.subtract(lower)));
		}
		return weights.reshape(shape(numFreqBins, numMelBands));
	}

	/**
	 * Computes the log-mel spectrogram of a signal in decibels, as {@code torchaudio}'s
	 * {@code MelSpectrogram} (power 2, HTK mel scale, no filter normalization) followed by
	 * {@code AmplitudeToDB} without a dynamic-range floor computes it — the front end of most
	 * audio-language and audio-tagging models.
	 *
	 * <ol>
	 *   <li>The signal is {@link #reflectPad reflect-padded} by {@code fftSize / 2} on both sides,
	 *       so frame {@code t} is centered on sample {@code t * hopSize}; there are
	 *       {@code 1 + n / hopSize} frames.</li>
	 *   <li>Each frame is weighted by the {@link WindowComputation.Type#HANN_PERIODIC periodic Hann}
	 *       window and transformed by the {@link #stft STFT}.</li>
	 *   <li>The power {@code re² + im²} of the {@code fftSize / 2 + 1} non-negative frequency
	 *       bins is projected onto the {@link #htkMelFilterbank HTK mel filterbank}.</li>
	 *   <li>Each mel energy becomes {@code 10 * log10(max(energy, 1e-10))}.</li>
	 * </ol>
	 *
	 * @param fftSize     the FFT and window size
	 * @param hopSize     the number of samples between frame centers
	 * @param sampleRate  the sample rate in Hz
	 * @param numMelBands the number of mel bands
	 * @param fMin        the lowest mel point in Hz
	 * @param fMax        the highest mel point in Hz
	 * @param signal      the mono signal
	 * @return the log-mel spectrogram, shape {@code [frames, numMelBands]}, time-major
	 */
	default CollectionProducer logMelSpectrogram(int fftSize, int hopSize, int sampleRate, int numMelBands,
												 double fMin, double fMax, Producer<PackedCollection> signal) {
		int length = shape(signal).getTotalSize();
		return logMelFrames(fftSize, hopSize, sampleRate, numMelBands, fMin, fMax,
				reflectPad(signal, fftSize / 2), 1 + length / hopSize);
	}

	/**
	 * Computes the first frames of the log-mel spectrogram of a signal that has already been padded
	 * by {@code fftSize / 2} on both sides, as {@link #logMelSpectrogram(int, int, int, int, double,
	 * double, Producer)} pads it: frame {@code t} is the window starting at sample
	 * {@code t * hopSize} of the padded signal, that is centered on sample {@code t * hopSize} of
	 * the signal. A caller that pads the signal itself (to a valid length known only at run time,
	 * with {@link #reflectPad(Producer, int, Producer)}) uses this to compute the frames.
	 *
	 * @param fftSize     the FFT and window size
	 * @param hopSize     the number of samples between frame centers
	 * @param sampleRate  the sample rate in Hz
	 * @param numMelBands the number of mel bands
	 * @param fMin        the lowest mel point in Hz
	 * @param fMax        the highest mel point in Hz
	 * @param padded      the padded mono signal
	 * @param frames      the number of frames
	 * @return the log-mel spectrogram, shape {@code [frames, numMelBands]}, time-major
	 */
	default CollectionProducer logMelFrames(int fftSize, int hopSize, int sampleRate, int numMelBands,
											double fMin, double fMax, Producer<PackedCollection> padded,
											int frames) {
		CollectionProducer mel = matmul(powerFrames(fftSize, hopSize, padded, frames),
				htkMelFilterbank(fftSize, sampleRate, numMelBands, fMin, fMax));
		return log(max(mel, c(1e-10))).multiply(c(10.0 / Math.log(10.0)));
	}

	/**
	 * Computes Whisper's log-mel features of a signal, as {@code WhisperFeatureExtractor} computes
	 * them for one clip: the input of Whisper and of the audio encoders modeled on it.
	 *
	 * <ol>
	 *   <li>The signal is {@link #reflectPad reflect-padded} by {@code fftSize / 2} on both sides,
	 *       each frame is weighted by the {@link WindowComputation.Type#HANN_PERIODIC periodic Hann}
	 *       window and transformed, and the last frame is dropped, leaving {@code n / hopSize}
	 *       frames.</li>
	 *   <li>The power of the {@code fftSize / 2 + 1} non-negative frequency bins is projected onto
	 *       the {@link #slaneyMelFilterbank Slaney mel filterbank} from 0 Hz to the Nyquist
	 *       frequency.</li>
	 *   <li>Each energy becomes {@code log10(max(energy, 1e-10))}, is raised to at least the largest
	 *       of them minus 8, and is mapped by {@code (x + 4) / 4}.</li>
	 * </ol>
	 *
	 * <p>The largest value is taken over the whole clip, so the features of a clip depend on the
	 * clip as a whole, as they do in the reference.</p>
	 *
	 * @param fftSize     the FFT and window size (400 for Whisper)
	 * @param hopSize     the number of samples between frame centers (160 for Whisper)
	 * @param sampleRate  the sample rate in Hz
	 * @param numMelBands the number of mel bands
	 * @param signal      the mono signal, longer than {@code fftSize / 2} and at least
	 *                    {@code hopSize} samples; for Whisper's 400-sample windows and 160-sample
	 *                    hop, more than 200 samples
	 * @return the features, shape {@code [numMelBands, frames]}, band-major as Whisper lays them out
	 * @throws IllegalArgumentException if the signal is shorter than one hop, or not longer than
	 *                                  the {@code fftSize / 2} samples it is reflect-padded by
	 */
	default CollectionProducer whisperLogMelSpectrogram(int fftSize, int hopSize, int sampleRate,
														int numMelBands, Producer<PackedCollection> signal) {
		int length = shape(signal).getTotalSize();
		int frames = length / hopSize;
		if (frames < 1) {
			throw new IllegalArgumentException("Whisper features need at least one hop of "
					+ hopSize + " samples, got " + length);
		} else if (length <= fftSize / 2) {
			throw new IllegalArgumentException("Whisper features of " + fftSize
					+ "-sample windows need a signal longer than " + (fftSize / 2) + " samples, got " + length);
		}

		int total = frames * numMelBands;
		CollectionProducer mel = matmul(powerFrames(fftSize, hopSize, reflectPad(signal, fftSize / 2), frames),
				slaneyMelFilterbank(fftSize, sampleRate, numMelBands, 0.0, sampleRate / 2.0));
		CollectionProducer logMel = log(max(mel, c(1e-10))).multiply(c(1.0 / Math.log(10.0)))
				.reshape(shape(total));
		CollectionProducer floor = max(logMel).reshape(shape(1)).repeat(total).reshape(shape(total))
				.subtract(c(8.0));
		return max(logMel, floor).add(c(4.0)).divide(c(4.0))
				.reshape(shape(frames, numMelBands)).permute(1, 0);
	}

	/**
	 * Computes the power spectra of the first frames of a padded signal: frame {@code t} is the
	 * {@link WindowComputation.Type#HANN_PERIODIC periodic Hann} weighted window starting at
	 * sample {@code t * hopSize}, and its power {@code re² + im²} is kept for the
	 * {@code fftSize / 2 + 1} non-negative frequency bins.
	 *
	 * @param fftSize the FFT and window size
	 * @param hopSize the number of samples between frames
	 * @param padded  the padded mono signal
	 * @param frames  the number of frames
	 * @return the power spectra, shape {@code [frames, fftSize / 2 + 1]}
	 */
	private CollectionProducer powerFrames(int fftSize, int hopSize, Producer<PackedCollection> padded,
										   int frames) {
		CollectionProducer spectrum = stft(fftSize, hopSize, WindowComputation.Type.HANN_PERIODIC,
				padded, frames);
		return powerSpectrum(spectrum.subset(shape(frames, fftSize / 2 + 1, 2), 0, 0, 0));
	}

	/**
	 * Computes a log-mel spectral-flux onset-strength envelope: the standard onset detector for
	 * music, which responds to percussive and tonal note onsets alike. The signal's
	 * {@link #logMelSpectrogram log-mel spectrogram} is differenced along time, the increases are
	 * kept (half-wave {@link #rectify rectification} discards the decreases, since an onset is a rise
	 * in energy), and the result is summed across the mel bands. The envelope has one value per
	 * spectrogram frame after the first, so it is sampled at {@code sampleRate / hopSize} frames per
	 * second.
	 *
	 * <p>This is domain-agnostic beyond music: the same flux detects the onset of any event that
	 * raises spectral energy. The adaptive normalization an individual tempo or onset estimator
	 * applies on top of it (subtracting a local mean, thresholding) is left to that estimator, which
	 * owns those parameters; this method is the shared, parameter-free flux those estimators build on.</p>
	 *
	 * @param fftSize     the FFT and window size
	 * @param hopSize     the number of samples between frame centers
	 * @param sampleRate  the sample rate in Hz
	 * @param numMelBands the number of mel bands
	 * @param fMin        the lowest mel point in Hz
	 * @param fMax        the highest mel point in Hz
	 * @param signal      the mono signal
	 * @return the onset-strength envelope, shape {@code [frames - 1]} for a spectrogram of
	 *         {@code frames} frames; element {@code t} is the flux into frame {@code t + 1}
	 */
	default CollectionProducer onsetStrength(int fftSize, int hopSize, int sampleRate, int numMelBands,
											 double fMin, double fMax, Producer<PackedCollection> signal) {
		int length = shape(signal).getTotalSize();
		int frames = 1 + length / hopSize;
		if (frames < 2) {
			throw new IllegalArgumentException("Onset strength needs at least two frames, got " + frames
					+ " for " + length + " samples at hop " + hopSize);
		}

		CollectionProducer logMel = logMelSpectrogram(fftSize, hopSize, sampleRate, numMelBands,
				fMin, fMax, signal).reshape(shape(frames, numMelBands));
		CollectionProducer current = logMel.subset(shape(frames - 1, numMelBands), 1, 0);
		CollectionProducer previous = logMel.subset(shape(frames - 1, numMelBands), 0, 0);
		CollectionProducer flux = rectify(current.subtract(previous));
		return flux.traverse(1).sum().reshape(shape(frames - 1));
	}

	/**
	 * Converts a frequency value from Hz to mel scale.
	 *
	 * <p>Formula: mel = 2595 * log10(1 + hz/700)</p>
	 *
	 * @param hz frequency in Hz
	 * @return frequency in mel
	 */
	default double hzToMel(double hz) {
		return 2595.0 * Math.log10(1.0 + hz / 700.0);
	}

	/**
	 * Converts a frequency value from mel scale to Hz.
	 *
	 * <p>Formula: hz = 700 * (10^(mel/2595) - 1)</p>
	 *
	 * @param mel frequency in mel
	 * @return frequency in Hz
	 */
	default double melToHz(double mel) {
		return 700.0 * (Math.pow(10.0, mel / 2595.0) - 1.0);
	}

	/**
	 * Converts a frequency from Hz to the Slaney mel scale of the Auditory Toolbox, which
	 * {@code librosa} uses by default: linear below 1 kHz, {@code hz / (200 / 3)}, and logarithmic
	 * above it, {@code 15 + ln(hz / 1000) / (ln(6.4) / 27)}.
	 *
	 * @param hz frequency in Hz
	 * @return frequency in Slaney mel
	 */
	default double slaneyHzToMel(double hz) {
		double linearHz = 200.0 / 3.0;
		if (hz < 1000.0) {
			return hz / linearHz;
		}
		return 1000.0 / linearHz + Math.log(hz / 1000.0) / (Math.log(6.4) / 27.0);
	}

	/**
	 * Computes Mel-Frequency Cepstral Coefficients (MFCCs) from mel filterbank energies.
	 *
	 * <p>MFCCs are widely used features for speech and audio recognition. They are computed
	 * by applying the Discrete Cosine Transform (DCT-II) to the log of mel filterbank energies.
	 * This produces a compact representation that captures the spectral envelope of a signal.</p>
	 *
	 * <h3>MFCC Computation Pipeline</h3>
	 * <ol>
	 *   <li>Compute power spectrum from FFT</li>
	 *   <li>Apply mel filterbank to get mel energies</li>
	 *   <li>Take log of mel energies</li>
	 *   <li>Apply DCT-II to get MFCCs</li>
	 *   <li>Keep first numCoeffs coefficients</li>
	 * </ol>
	 *
	 * <h3>Example Usage</h3>
	 * <pre>{@code
	 * // Extract MFCCs from audio frame
	 * Producer<PackedCollection> frame = ...;  // Audio frame
	 * FourierTransform fft = fft(512, frame);
	 *
	 * // Get power spectrum
	 * CollectionProducer complex = fft.reshape(256, 2);
	 * CollectionProducer power = powerSpectrum(complex);
	 *
	 * // Apply mel filterbank
	 * CollectionProducer melEnergies = melFilterBank(512, 16000, 26, power);
	 *
	 * // The MFCCs extend the same computation graph; evaluate only at the top level
	 * PackedCollection mfccs = mfcc(13, melEnergies).evaluate();
	 * }</pre>
	 *
	 * <h3>Typical MFCC Settings</h3>
	 * <table border="1">
	 * <caption>Common MFCC Configurations</caption>
	 * <tr><th>Application</th><th>Mel Bands</th><th>MFCC Coefficients</th></tr>
	 * <tr><td>Speech recognition</td><td>26</td><td>13</td></tr>
	 * <tr><td>Speaker identification</td><td>40</td><td>20</td></tr>
	 * <tr><td>Music analysis</td><td>40</td><td>13-20</td></tr>
	 * </table>
	 *
	 * @param numCoeffs   The number of MFCC coefficients to return (typically 13)
	 * @param melEnergies The mel filterbank energies, for example from {@link #melFilterBank}
	 * @return A producer of the {@code numCoeffs} MFCC coefficients
	 * @throws IllegalArgumentException if {@code numCoeffs} exceeds the number of mel bands
	 */
	default CollectionProducer mfcc(int numCoeffs, Producer<PackedCollection> melEnergies) {
		int numMelBands = shape(melEnergies).getTotalSize();

		if (numCoeffs > numMelBands) {
			throw new IllegalArgumentException(
					"Number of MFCC coefficients (" + numCoeffs + ") cannot exceed number of mel bands (" + numMelBands + ")");
		}

		// The orthogonally-normalized DCT-II basis is computed on the device from its indices
		// DCT-II formula: X[k] = sum_{n=0}^{N-1} x[n] * cos(PI * k * (2n + 1) / (2N))
		CollectionProducer index = integers(0, numCoeffs * numMelBands);
		CollectionProducer k = floor(index.divide(c(numMelBands)));
		CollectionProducer n = mod(index, c(numMelBands));

		CollectionProducer angle = k.multiply(n.multiply(c(2.0)).add(c(1.0)))
				.multiply(c(Math.PI / (2.0 * numMelBands)));
		CollectionProducer scale = greaterThan(k, c(0.5),
				c(Math.sqrt(2.0 / numMelBands)), c(Math.sqrt(1.0 / numMelBands)));
		CollectionProducer dctBasis = scale.multiply(cos(angle))
				.reshape(shape(numCoeffs, numMelBands));

		// Log of mel energies (with epsilon to avoid log(0)) and the DCT are one computation graph
		return MatrixFeatures.getInstance()
				.matmul(dctBasis, log(c(melEnergies).add(c(1e-10))))
				.reshape(shape(numCoeffs));
	}
}
