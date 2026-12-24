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

package org.almostrealism.layers;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.compute.Process;
import io.almostrealism.expression.Expression;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.computations.LoopedWeightedSumComputation;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.model.Block;
import org.almostrealism.model.SequentialBlock;

import java.util.function.Function;

/**
 * Layers for sampled-signal processing inside a computation graph: a cosine-modulated
 * (pseudo-QMF) multiband filter bank, with its prototype design, analysis and synthesis, and the
 * frame-wise filtering that filtered-noise synthesizers use.
 *
 * <h2>Multiband filter bank</h2>
 *
 * <p>A filter bank is a {@code [bands, taps]} matrix {@code h}: row {@code c} is the filter of band
 * {@code c}, and the tap count {@code K} is a multiple of {@code 2 * bands}. With
 * {@code M = bands}:</p>
 * <ul>
 *   <li><b>Analysis</b> ({@link #multibandAnalysis}) filters the signal with every band filter and
 *       keeps every {@code M}-th output, {@code X[c, u] = s(c, u) * sum_n h[c, n] x[M u + n - K / 2]},
 *       turning {@code [batch, 1, T]} into {@code [batch, M, T / M]}.</li>
 *   <li><b>Synthesis</b> ({@link #multibandSynthesis}) is the transposed operation scaled by
 *       {@code M}, {@code y[t] = M * sum_c sum_u h[c, t - M u + K / 2 - M] s(c, u) X[c, u]}, turning
 *       {@code [batch, M, T']} back into {@code [batch, 1, T' * M]}. It runs in polyphase form: one
 *       {@code M}-to-{@code M} convolution with {@code K / M + 1} taps at the band rate, whose
 *       {@code M} outputs are interleaved into the full-rate signal.</li>
 * </ul>
 * <p>{@code s(c, u)} is {@code -1} for an odd band {@code c} at an even frame {@code u} and
 * {@code 1} otherwise. For a bank designed by {@link #pseudoQmfBank}, synthesis after analysis
 * reconstructs the input to within the bank's design tolerance, delayed by {@code M} samples.</p>
 *
 * <p>This is the convention of the multiband decomposition of the RAVE audio autoencoder (Caillon
 * and Esling, 2021), whose checkpoints store the bank as a {@code [bands, taps]} buffer, so such a
 * checkpoint's bank is used here unchanged.</p>
 *
 * <h2>Frame-wise filtering</h2>
 *
 * <p>{@link #frameConvolution} convolves two signals frame by frame without overlap, and
 * {@link #zeroPhaseImpulseResponseBasis} maps the magnitudes of a few frequency bins to the
 * Hann-windowed, zero-phase impulse response they describe. Together they are the
 * filtered-noise synthesizer of differentiable digital signal processing (DDSP): per-frame bin
 * magnitudes become an impulse response, which shapes a frame of noise.</p>
 *
 * <p>{@link LayerFeatures} extends this interface.</p>
 *
 * @see ConvolutionLayerFeatures
 */
public interface SignalLayerFeatures extends ConvolutionLayerFeatures {

	/** Number of terms of the power series that evaluates the Kaiser window's Bessel function. */
	int BESSEL_TERMS = 32;

	/** Number of cutoff candidates evaluated at each level of the prototype search. */
	int CUTOFF_CANDIDATES = 256;

	/**
	 * Designs a pseudo-QMF (cosine-modulated) filter bank with the Kaiser-window method of Lin and
	 * Vaidyanathan ("A Kaiser window approach for the design of prototype filters of cosine
	 * modulated filterbanks", IEEE Signal Processing Letters, 1998), as a {@code [bands, K]}
	 * matrix in the layout {@link #multibandAnalysis} and {@link #multibandSynthesis} read.
	 *
	 * <p>The prototype is the {@code taps}-long lowpass {@code p[n] = sin(wc m) / (pi m) * w[n]},
	 * {@code m = n - (taps - 1) / 2}, windowed by a Kaiser window whose shape parameter follows from
	 * the stopband attenuation ({@code beta = 0.1102 * (attenuation - 8.7)}). Its cutoff {@code wc}
	 * is chosen to minimize {@code max_j |g[2 * bands * j]|}, {@code j >= 1}, where {@code g} is the
	 * prototype's autocorrelation: the condition under which the cosine-modulated bank cancels its
	 * aliasing and its overall response is flat. The search runs two levels of
	 * {@value #CUTOFF_CANDIDATES} candidates, the first over {@code [0.5, 1.5] * pi / (2 * bands)},
	 * the second around the best of the first, entirely on the device: the chosen cutoff never
	 * visits the host. Band {@code c} of the bank is
	 * {@code 2 p[n] cos((2c + 1) pi / (2 * bands) * m + (-1)^c pi / 4)}, centered in {@code K}
	 * taps, the smallest power of two that holds {@code taps + 1} taps and is a multiple of
	 * {@code 2 * bands}.</p>
	 *
	 * @param bands       the number of bands {@code M}
	 * @param taps        the prototype length, odd
	 * @param attenuation the stopband attenuation in dB, above 50
	 * @return the {@code [bands, K]} filter bank
	 * @throws IllegalArgumentException if {@code taps} is even or the attenuation is not above 50
	 */
	default PackedCollection pseudoQmfBank(int bands, int taps, double attenuation) {
		if (taps % 2 == 0 || attenuation <= 50) {
			throw new IllegalArgumentException("pseudoQmfBank expects an odd tap count and an attenuation"
					+ " above 50 dB, got " + taps + " taps and " + attenuation + " dB");
		}

		int width = Integer.highestOneBit(taps) * 2;
		while (width % (2 * bands) != 0) width *= 2;

		double beta = 0.1102 * (attenuation - 8.7);
		double nominal = Math.PI / (2 * bands);
		double step = nominal / CUTOFF_CANDIDATES;
		PackedCollection window = materialize(kaiserWindow(taps, beta));

		PackedCollection coarse = materialize(integers(0, CUTOFF_CANDIDATES)
				.multiply(c(step)).add(c(0.5 * nominal)));
		PackedCollection best = bestCutoff(coarse, window, bands);
		PackedCollection fine = materialize(integers(0, CUTOFF_CANDIDATES)
				.multiply(c(2 * step / CUTOFF_CANDIDATES)).subtract(c(step))
				.add(c(shape(CUTOFF_CANDIDATES), cp(best), integers(0, CUTOFF_CANDIDATES).multiply(c(0.0)))));
		PackedCollection prototype = materialize(kaiserPrototype(cp(bestCutoff(fine, window, bands)), 1, window)
				.reshape(shape(taps)));

		int total = bands * taps;
		CollectionProducer index = integers(0, total);
		CollectionProducer band = floor(index.divide(c((double) taps)));
		CollectionProducer m = mod(index, c((double) taps)).subtract(c((taps - 1) / 2.0));
		CollectionProducer phase = c(1.0).subtract(mod(band, c(2.0)).multiply(c(2.0))).multiply(c(Math.PI / 4));
		CollectionProducer modulation = cos(band.multiply(c(2.0)).add(c(1.0))
				.multiply(c(Math.PI / (2 * bands))).multiply(m).add(phase));
		CollectionProducer filters = c(shape(total), cp(prototype), mod(index, c((double) taps)))
				.multiply(modulation).multiply(c(2.0)).reshape(shape(bands, taps));
		return materialize(pad(shape(bands, width), filters, 0, (width - taps) / 2));
	}

	/**
	 * Returns the candidate cutoff whose Kaiser-window prototype aliases least: the one minimizing
	 * {@code max_j |g[2 * bands * j]|} over {@code j >= 1}, where {@code g} is the prototype's
	 * autocorrelation (see {@link #pseudoQmfBank}). One step of the cutoff search: the candidates'
	 * prototypes are computed together, then their aliasing, then the choice, each stage on the
	 * device and stored there for the next.
	 *
	 * @param cutoffs the candidate cutoffs in radians per sample
	 * @param window  the {@code [taps]} Kaiser window
	 * @param bands   the number of bands
	 * @return the {@code [1]} chosen cutoff
	 */
	default PackedCollection bestCutoff(PackedCollection cutoffs, PackedCollection window, int bands) {
		int count = cutoffs.getShape().getTotalSize();
		int taps = window.getShape().getTotalSize();
		int lagCount = (taps - 1) / (2 * bands);
		int padded = taps + 2 * bands * lagCount;
		PackedCollection prototypes = materialize(pad(shape(count, padded),
				kaiserPrototype(cp(cutoffs), count, window), 0, 0));

		int total = count * lagCount * taps;
		CollectionProducer index = integers(0, total);
		CollectionProducer candidate = floor(index.divide(c((double) lagCount * taps)));
		CollectionProducer lag = mod(floor(index.divide(c((double) taps))), c((double) lagCount))
				.add(c(1.0)).multiply(c(2.0 * bands));
		CollectionProducer n = mod(index, c((double) taps));
		CollectionProducer row = candidate.multiply(c((double) padded));
		CollectionProducer products = c(shape(total), cp(prototypes), row.add(n))
				.multiply(c(shape(total), cp(prototypes), row.add(n).add(lag)));
		PackedCollection correlation = materialize(products.reshape(shape(count * lagCount, taps))
				.traverse(1).sum().reshape(shape(count, lagCount)));
		PackedCollection aliasing = materialize(cp(correlation).abs().traverse(1).max().reshape(shape(count)));
		return materialize(c(shape(1), cp(cutoffs), indexOfMax(cp(aliasing).minus())));
	}

	/**
	 * Returns Kaiser-window lowpass prototypes {@code p[n] = sin(wc m) / (pi m) * w[n]},
	 * {@code m = n - (taps - 1) / 2}, one per cutoff. The center tap, where {@code m = 0}, takes
	 * the limit {@code wc / pi}.
	 *
	 * @param cutoffs the {@code [count]} cutoffs in radians per sample
	 * @param count   the number of cutoffs
	 * @param window  the {@code [taps]} window ({@link #kaiserWindow}), {@code taps} odd
	 * @return the {@code [count, taps]} prototypes
	 */
	default CollectionProducer kaiserPrototype(CollectionProducer cutoffs, int count, PackedCollection window) {
		int taps = window.getShape().getTotalSize();
		int total = count * taps;
		CollectionProducer index = integers(0, total);
		CollectionProducer n = mod(index, c((double) taps));
		CollectionProducer wc = c(shape(total), cutoffs, floor(index.divide(c((double) taps))));
		CollectionProducer m = n.subtract(c((taps - 1) / 2.0));
		CollectionProducer center = c(1.0).add(max(m.abs().minus(), c(-1.0)));

		CollectionProducer sinc = sin(wc.multiply(m)).divide(m.add(center).multiply(c(Math.PI)))
				.add(center.multiply(wc).multiply(c(1.0 / Math.PI)));
		return sinc.multiply(c(shape(total), cp(window), n)).reshape(shape(count, taps));
	}

	/**
	 * Returns the Kaiser window of {@code taps} samples,
	 * {@code w[n] = I0(beta sqrt(1 - (2 n / (taps - 1) - 1)^2)) / I0(beta)}.
	 *
	 * @param taps the window length
	 * @param beta the shape parameter
	 * @return the {@code [taps]} window
	 */
	default CollectionProducer kaiserWindow(int taps, double beta) {
		CollectionProducer position = integers(0, taps).multiply(c(2.0 / (taps - 1))).subtract(c(1.0));
		CollectionProducer argument = c(1.0).subtract(position.multiply(position));
		return besselI0(argument.multiply(c(beta * beta / 4))).divide(besselI0(c(beta * beta / 4)));
	}

	/**
	 * Computes a value on the device into a new collection of its shape: a build-time constant,
	 * such as a filter bank or a stage of its design, that later computations read as data.
	 *
	 * @param value the value
	 * @return the collection holding it
	 */
	default PackedCollection materialize(CollectionProducer value) {
		PackedCollection result = new PackedCollection(value.getShape());
		Process.optimized(a(cp(result.each()), value.reshape(result.getShape()).each())).get().run();
		return result;
	}

	/**
	 * Returns the modified Bessel function of the first kind and order zero, {@code I0(x)}, of
	 * {@code x = 2 sqrt(y)} for every element of {@code y}: the power series
	 * {@code sum_k ((x / 2)^k / k!)^2} truncated to {@value #BESSEL_TERMS} terms. For the Kaiser
	 * windows of filter design ({@code x} up to about 25) the truncated terms are negligible. The
	 * terms of every element are computed side by side and summed, so the expression is as deep for
	 * {@value #BESSEL_TERMS} terms as for one. Each term is computed in the log domain,
	 * {@code exp(2 (k log(x / 2) - log k!))}, with {@code log k! = sum_{i <= k} log i} summed on the
	 * device, so no intermediate exceeds single precision and a zero
	 * argument (the ends of a Kaiser window) needs no power of zero: a tiny offset inside the
	 * logarithm makes every term but the first vanish. An argument that rounding has made slightly
	 * negative is read as zero.
	 *
	 * @param y the quarter square of the argument, {@code (x / 2)^2}, not negative
	 * @return {@code I0(2 sqrt(y))}, with the shape of {@code y}
	 */
	default CollectionProducer besselI0(CollectionProducer y) {
		CollectionProducer pair = integers(0, BESSEL_TERMS * BESSEL_TERMS);
		CollectionProducer order = floor(pair.divide(c((double) BESSEL_TERMS)));
		CollectionProducer factor = mod(pair, c((double) BESSEL_TERMS));
		CollectionProducer below = max(rectify(order.subtract(factor)).minus(), c(-1.0)).minus();
		CollectionProducer logFactorials = log(factor.add(c(1.0))).multiply(below)
				.reshape(shape(BESSEL_TERMS, BESSEL_TERMS)).traverse(1).sum().reshape(shape(BESSEL_TERMS));

		TraversalPolicy shape = y.getShape();
		int size = shape.getTotalSize();
		int total = size * BESSEL_TERMS;
		CollectionProducer index = integers(0, total);
		CollectionProducer k = mod(index, c((double) BESSEL_TERMS));
		CollectionProducer logHalf = c(shape(total), log(sqrt(rectify(y.reshape(shape(size)))).add(c(1e-30))),
				floor(index.divide(c((double) BESSEL_TERMS))));
		CollectionProducer terms = exp(k.multiply(logHalf)
				.subtract(c(shape(total), logFactorials, k)).multiply(c(2.0)));
		return terms.reshape(shape(size, BESSEL_TERMS)).traverse(1).sum().reshape(shape);
	}

	/**
	 * Creates the analysis half of a multiband filter bank: {@code [batch, 1, T]} to
	 * {@code [batch, bands, T / bands]} (see the class documentation). It is a strided
	 * convolution with the bank, padded by {@code K / 2} on each side, followed by the
	 * alternating band signs.
	 *
	 * @param inputShape   the {@code [batch, 1, T]} input shape, {@code T} a multiple of the band count
	 * @param bank         the {@code [bands, K]} filter bank
	 * @param requirements optional compute requirements
	 * @return the analysis block
	 * @throws IllegalArgumentException if the shapes do not fit
	 */
	default Block multibandAnalysis(TraversalPolicy inputShape, PackedCollection bank,
									ComputeRequirement... requirements) {
		int bands = bank.getShape().length(0);
		int taps = bank.getShape().length(1);
		int batch = inputShape.length(0);
		int length = inputShape.length(2);
		if (inputShape.getDimensions() != 3 || inputShape.length(1) != 1
				|| length % bands != 0 || taps % (2 * bands) != 0) {
			throw new IllegalArgumentException("multibandAnalysis of " + inputShape
					+ " with a " + bank.getShape() + " bank");
		}

		PackedCollection kernel = materialize(pad(shape(bands, 1, taps + 1),
				cp(bank.reshape(shape(bands, 1, taps))), 0, 0, 0));

		SequentialBlock block = new SequentialBlock(inputShape);
		block.add(convolution1d(batch, 1, bands, length, taps + 1, bands, taps / 2, kernel, null, requirements));
		block.add(alternatingBandSigns(block.getOutputShape(), requirements));
		return block;
	}

	/**
	 * Creates the synthesis half of a multiband filter bank: {@code [batch, bands, T']} to
	 * {@code [batch, 1, T' * bands]} (see the class documentation). After the alternating band
	 * signs, one {@code bands}-to-{@code bands} convolution with {@code K / bands + 1} taps at the
	 * band rate computes the {@code bands} polyphase components of the output, which are then
	 * interleaved: output sample {@code bands * u + m} is component {@code m} at frame {@code u}.
	 *
	 * <p>Polyphase filter {@code W[m, c, t]} is {@code bands * h[c, K - bands * (t + 1) + m]} for
	 * {@code t < K / bands} and zero for the last tap, gathered from the bank on the device when
	 * the block is built.</p>
	 *
	 * @param inputShape   the {@code [batch, bands, T']} input shape
	 * @param bank         the {@code [bands, K]} filter bank
	 * @param requirements optional compute requirements
	 * @return the synthesis block
	 * @throws IllegalArgumentException if the shapes do not fit
	 */
	default Block multibandSynthesis(TraversalPolicy inputShape, PackedCollection bank,
									 ComputeRequirement... requirements) {
		int bands = bank.getShape().length(0);
		int taps = bank.getShape().length(1);
		int batch = inputShape.length(0);
		int frames = inputShape.length(2);
		if (inputShape.getDimensions() != 3 || inputShape.length(1) != bands || taps % (2 * bands) != 0) {
			throw new IllegalArgumentException("multibandSynthesis of " + inputShape
					+ " with a " + bank.getShape() + " bank");
		}

		int phases = taps / bands;
		int total = bands * bands * phases;
		CollectionProducer index = integers(0, total);
		CollectionProducer m = floor(index.divide(c((double) bands * phases)));
		CollectionProducer band = mod(floor(index.divide(c((double) phases))), c((double) bands));
		CollectionProducer t = mod(index, c((double) phases));
		CollectionProducer source = band.multiply(c((double) taps)).add(c((double) taps))
				.subtract(t.add(c(1.0)).multiply(c((double) bands))).add(m);
		CollectionProducer polyphase = c(shape(total), cp(bank.reshape(shape(bands * taps))), source)
				.multiply(c((double) bands)).reshape(shape(bands, bands, phases));

		PackedCollection kernel = materialize(pad(shape(bands, bands, phases + 1), polyphase, 0, 0, 0));

		SequentialBlock block = new SequentialBlock(inputShape);
		block.add(alternatingBandSigns(inputShape, requirements));
		block.add(convolution1d(batch, bands, bands, frames, phases + 1, 1, phases / 2, kernel, null, requirements));
		block.add(interleave(shape(batch, bands, frames), requirements));
		return block;
	}

	/**
	 * Creates the layer that interleaves the {@code bands} rows of a {@code [batch, bands, frames]}
	 * signal into one {@code [batch, 1, frames * bands]} signal: output sample
	 * {@code bands * u + m} of a batch entry is row {@code m} at frame {@code u}. Every output
	 * sample is gathered from the position its index names.
	 *
	 * @param shape        the {@code [batch, bands, frames]} input shape
	 * @param requirements optional compute requirements
	 * @return the interleaving layer
	 */
	default CellularLayer interleave(TraversalPolicy shape, ComputeRequirement... requirements) {
		int bands = shape.length(1);
		int frames = shape.length(2);
		int total = shape.getTotalSize();
		TraversalPolicy outputShape = shape(shape.length(0), 1, frames * bands);
		return layer("interleave", shape, outputShape, input -> {
			CollectionProducer index = integers(0, total);
			CollectionProducer entry = floor(index.divide(c((double) total / shape.length(0))));
			CollectionProducer within = mod(index, c((double) bands * frames));
			CollectionProducer source = entry.multiply(c((double) bands * frames))
					.add(mod(within, c((double) bands)).multiply(c((double) frames)))
					.add(floor(within.divide(c((double) bands))));
			return c(shape(total), c(input).reshape(shape(total)), source).reshape(outputShape).traverseEach();
		}, requirements);
	}

	/**
	 * Creates the layer that multiplies a {@code [batch, bands, frames]} signal by the alternating
	 * band signs of a multiband filter bank: {@code -1} for an odd band at an even frame and
	 * {@code 1} elsewhere.
	 *
	 * @param shape        the {@code [batch, bands, frames]} shape
	 * @param requirements optional compute requirements
	 * @return the sign layer
	 */
	default CellularLayer alternatingBandSigns(TraversalPolicy shape, ComputeRequirement... requirements) {
		int bands = shape.length(1);
		int frames = shape.length(2);
		int total = shape.getTotalSize();
		return layer("multibandSigns", shape, shape, input -> {
			CollectionProducer index = integers(0, total);
			CollectionProducer oddBand = mod(mod(floor(index.divide(c((double) frames))), c((double) bands)), c(2.0));
			CollectionProducer evenFrame = c(1.0).subtract(mod(mod(index, c((double) frames)), c(2.0)));
			CollectionProducer signs = c(1.0).subtract(oddBand.multiply(evenFrame).multiply(c(2.0)));
			return c(input).reshape(shape(total)).multiply(signs).reshape(shape).traverseEach();
		}, requirements);
	}

	/**
	 * Creates a block factory that convolves its input with another signal frame by frame, with
	 * no overlap between frames: for a {@code [..., N]} input {@code a} and an operand {@code b} of
	 * the same shape, {@code y[..., t] = sum_{d <= t} a[..., d] * b[..., t - d]}. Each frame's full
	 * linear convolution is truncated to its first {@code N} samples, so nothing reaches the next
	 * frame.
	 *
	 * <p>Every output sample is a weighted sum over {@code d}, a native loop, which reads the
	 * operand from a copy padded with {@code N} zeros ahead of every frame, so the terms with
	 * {@code d > t} read zero.</p>
	 *
	 * @param other        the operand, with the input's shape
	 * @param requirements optional compute requirements
	 * @return a factory that creates the convolution for the input shape where it is placed
	 */
	default Function<TraversalPolicy, Block> frameConvolution(Producer<PackedCollection> other,
															  ComputeRequirement... requirements) {
		return inputShape -> {
			int frameLength = inputShape.length(inputShape.getDimensions() - 1);
			int size = inputShape.getTotalSize();
			int frames = size / frameLength;
			if (shape(other).getTotalSize() != size) {
				throw new IllegalArgumentException("frameConvolution operand " + shape(other)
						+ " does not match the input " + inputShape);
			}

			return layer("frameConvolution", inputShape, inputShape, input -> {
				CollectionProducer padded = pad(shape(frames, 2 * frameLength),
						c(other).reshape(shape(frames, frameLength)), 0, frameLength);

				LoopedWeightedSumComputation.InputIndexer operandIndexer = (out, d, inner) -> {
					Expression<?> frame = out.divide(frameLength);
					Expression<?> t = out.imod(frameLength);
					return frame.multiply(2 * frameLength).add(frameLength).add(t).add(d.multiply(-1));
				};
				LoopedWeightedSumComputation.WeightIndexer inputIndexer = (out, d, inner) ->
						out.divide(frameLength).multiply(frameLength).add(d);

				return c(new LoopedWeightedSumComputation("frameConvolution",
						shape(size).traverseEach(), frameLength, 1,
						shape(frames, 2 * frameLength), shape(frames, frameLength),
						operandIndexer, inputIndexer, padded,
						c(input).reshape(shape(frames, frameLength))))
						.reshape(inputShape).traverseEach();
			}, requirements);
		};
	}

	/**
	 * Returns the linear map from the magnitudes of {@code bins} frequency bins to the
	 * {@code length}-sample impulse response they describe, as a {@code [length, bins]} matrix (the
	 * {@code [out, in]} layout of a dense weight). The magnitudes are read as a zero-phase spectrum of
	 * {@code F = 2 * (bins - 1)} samples, which the inverse real DFT turns into a symmetric response;
	 * the response is centered, multiplied by a periodic Hann window of {@code F} samples and placed
	 * back with its center at sample 0, so its second half occupies the first {@code F / 2} samples
	 * of the output and its first half the last {@code F / 2}. This is the frequency-sampling filter
	 * design of DDSP's filtered-noise synthesizer.
	 *
	 * <p>Entry {@code [j, k]} is {@code (c_k / F) cos(2 pi k (n - F / 2) / F) * w[n]} where
	 * {@code n = (j + F / 2) mod length}, {@code w[n] = (1 - cos(2 pi n / F)) / 2}, {@code c_k} is 1
	 * for the first and last bin and 2 otherwise, and the entry is zero where {@code n >= F}. It is
	 * computed on the device.</p>
	 *
	 * @param bins   the number of frequency bins, at least 2
	 * @param length the impulse response length, at least {@code 2 * (bins - 1)}
	 * @return the {@code [length, bins]} basis
	 * @throws IllegalArgumentException if the sizes do not fit
	 */
	default PackedCollection zeroPhaseImpulseResponseBasis(int bins, int length) {
		int filter = 2 * (bins - 1);
		if (bins < 2 || length < filter) {
			throw new IllegalArgumentException("zeroPhaseImpulseResponseBasis of " + bins
					+ " bins into " + length + " samples");
		}

		int total = length * bins;
		CollectionProducer index = integers(0, total);
		CollectionProducer k = mod(index, c((double) bins));
		CollectionProducer n = mod(floor(index.divide(c((double) bins))).add(c(filter / 2.0)), c((double) length));
		CollectionProducer first = c(1.0).add(max(k.minus(), c(-1.0)));
		CollectionProducer last = c(1.0).add(max(k.subtract(c(bins - 1.0)), c(-1.0)));
		CollectionProducer weight = c(2.0).subtract(first).subtract(last).multiply(c(1.0 / filter));
		CollectionProducer valid = c(1.0).add(max(floor(n.multiply(c(1.0 / filter))).minus(), c(-1.0)));
		CollectionProducer window = c(1.0).subtract(cos(n.multiply(c(2 * Math.PI / filter)))).multiply(c(0.5));
		CollectionProducer cosine = cos(k.multiply(n.subtract(c(filter / 2.0))).multiply(c(2 * Math.PI / filter)));

		return materialize(weight.multiply(cosine).multiply(window).multiply(valid).reshape(shape(length, bins)));
	}
}
