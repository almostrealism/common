/*
 * Copyright 2026 Michael Murray
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.almostrealism.time;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.geometry.GeometryFeatures;

/**
 * A critically sampled, cosine-modulated filter bank, also called a pseudo quadrature mirror filter
 * bank (PQMF): {@code M} band-pass filters, all modulations of one low-pass prototype, that split a
 * signal into {@code M} sub-bands of {@code 1 / M} of its rate and reassemble it with an error far
 * below the signal.
 *
 * <p>The bank is described by its filters {@code h[k, n]}, shape {@code [M, M * J]}, where {@code J}
 * is the number of taps each filter spends on one sub-band sample. Analysis correlates the signal
 * with every filter, advancing {@code M} samples at a time; synthesis is {@code M} times the
 * transpose of analysis. Both are computed in <em>polyphase</em> form: the signal is first folded into
 * {@code M} channels of {@code 1 / M} of its rate, so that the filtering is an ordinary {@code M} to
 * {@code M} channel convolution with a kernel of {@code J}, and no zero-stuffed sample is ever
 * multiplied. {@link #analysis()} and {@link #synthesis()} are the weights of those convolutions, in
 * the {@code [outChannels, inChannels, kernel]} layout of a 1-D convolution. The convolutions are
 * padded by {@link #getAnalysisPadding()} frames before the signal and {@link #getSynthesisPadding()}
 * after it for analysis, and the other way around for synthesis, which leaves no delay between the
 * signal and its reconstruction.</p>
 *
 * <p>{@link #CosineModulatedFilterBank(int, int)} designs a bank in closed form.
 * {@link #CosineModulatedFilterBank(Producer)} takes the filters of an existing one, such as the
 * coefficients stored in the checkpoint of a model trained on its sub-bands.</p>
 *
 * <h2>Closed-form design</h2>
 *
 * <p>A cosine-modulated bank cancels the aliasing between adjacent bands by the phase of its
 * modulation, and passes its input unchanged when the squared responses of the prototype and of its
 * neighbours sum to a constant, which makes the prototype the square root of a Nyquist filter. The
 * square-root raised cosine of unit roll-off is one, with the impulse response
 * {@code 4 cos(2 pi t) / (pi (1 - 16 t^2))} for {@code t} in units of {@code 2M} samples. It decays as
 * {@code 1 / t^2}, and truncating it is the only source of reconstruction error: away from the ends
 * of the signal the error is about 45 dB below the signal for {@code J = 8}, 59 dB for {@code J = 16}
 * and 71 dB for {@code J = 32}.</p>
 *
 * @author Michael Murray
 */
public class CosineModulatedFilterBank implements GeometryFeatures {

	/** The number of sub-bands, which is also the factor between the signal's rate and theirs. */
	private final int bands;

	/** The number of filter taps per sub-band sample: the kernel of the polyphase convolutions. */
	private final int tapsPerBand;

	/** The filters, shape {@code [bands, bands * tapsPerBand]}. */
	private final CollectionProducer filters;

	/**
	 * Designs a filter bank from the square-root raised cosine prototype.
	 *
	 * @param bands       the number of sub-bands
	 * @param tapsPerBand the number of filter taps per sub-band sample, a positive even number; more
	 *                    taps give a smaller reconstruction error and a longer reach
	 * @throws IllegalArgumentException if there are no bands, or the taps are not positive and even
	 */
	public CosineModulatedFilterBank(int bands, int tapsPerBand) {
		checkSize(bands, tapsPerBand);
		this.bands = bands;
		this.tapsPerBand = tapsPerBand;
		this.filters = design();
	}

	/**
	 * Creates a filter bank from the filters of an existing one.
	 *
	 * @param filters the filters, shape {@code [bands, taps]}, scaled so that the bank passes a signal
	 *                unchanged when its synthesis is {@code bands} times the transpose of its analysis
	 * @throws IllegalArgumentException if the filters are not two-dimensional, or their length is not
	 *                                  a positive even multiple of the number of bands
	 */
	public CosineModulatedFilterBank(Producer<PackedCollection> filters) {
		TraversalPolicy shape = shape(filters);
		if (shape.getDimensions() != 2 || shape.length(1) % shape.length(0) != 0) {
			throw new IllegalArgumentException("Filters must have shape [bands, taps] with a whole "
					+ "number of taps per band, not " + shape);
		}

		checkSize(shape.length(0), shape.length(1) / shape.length(0));
		this.bands = shape.length(0);
		this.tapsPerBand = shape.length(1) / shape.length(0);
		this.filters = c(filters);
	}

	/**
	 * Rejects sizes that do not describe a filter bank.
	 *
	 * @param bands       the number of sub-bands
	 * @param tapsPerBand the number of filter taps per sub-band sample
	 */
	private static void checkSize(int bands, int tapsPerBand) {
		if (bands < 1 || tapsPerBand < 2 || tapsPerBand % 2 != 0) {
			throw new IllegalArgumentException("A filter bank requires at least one band and a positive "
					+ "even number of taps per band, not " + bands + " and " + tapsPerBand);
		}
	}

	/**
	 * Returns the number of sub-bands.
	 *
	 * @return the number of sub-bands
	 */
	public int getBands() { return bands; }

	/**
	 * Returns the number of filter taps per sub-band sample, the kernel size of the polyphase
	 * convolutions.
	 *
	 * @return the taps per band
	 */
	public int getTapsPerBand() { return tapsPerBand; }

	/**
	 * Returns the number of zero frames placed before the folded signal for analysis, and after the
	 * sub-bands for synthesis.
	 *
	 * @return half the taps per band
	 */
	public int getAnalysisPadding() { return tapsPerBand / 2; }

	/**
	 * Returns the number of zero frames placed before the sub-bands for synthesis, and after the
	 * folded signal for analysis.
	 *
	 * @return one less than half the taps per band
	 */
	public int getSynthesisPadding() { return tapsPerBand / 2 - 1; }

	/**
	 * Returns the filters of the bank.
	 *
	 * @return the filters, shape {@code [bands, bands * tapsPerBand]}
	 */
	public CollectionProducer getFilters() { return filters; }

	/**
	 * Returns the weights of the convolution that computes the sub-bands of a signal folded into
	 * {@code bands} channels: {@code analysis[k, m, j] = h[k, j * bands + m]}.
	 *
	 * @return the weights, shape {@code [bands, bands, tapsPerBand]}
	 */
	public CollectionProducer analysis() {
		return permute(filters.reshape(shape(bands, tapsPerBand, bands)), 0, 2, 1);
	}

	/**
	 * Returns the weights of the convolution that computes the folded signal from its sub-bands:
	 * {@code synthesis[m, k, j] = bands * h[k, (tapsPerBand - 1 - j) * bands + m]}, which are the
	 * {@link #analysis() analysis} weights with the channel axes exchanged and the taps reversed.
	 *
	 * @return the weights, shape {@code [bands, bands, tapsPerBand]}
	 */
	public CollectionProducer synthesis() {
		return permute(reverse(analysis()), 1, 0, 2).multiply((double) bands);
	}

	/**
	 * Builds the filters from the prototype: filter {@code k} is the prototype times
	 * {@code cos((2k + 1) pi n / 2M + (-1)^k pi / 4)}, for {@code n} measured from the middle of the
	 * filter. The number of taps is even, so {@code n} is a half-integer and the prototype is never
	 * evaluated where its denominator vanishes. The angle is reduced to within one turn, in whole
	 * sixteenths of a band, before the cosine, so that single precision does not blur the phase.
	 *
	 * @return the filters, shape {@code [bands, bands * tapsPerBand]}
	 */
	private CollectionProducer design() {
		int taps = bands * tapsPerBand;
		CollectionProducer index = integers(0, bands * taps);
		CollectionProducer band = floor(index.divide(taps));
		CollectionProducer oddTime = index.subtract(band.multiply(taps)).multiply(2.0).add(c(1.0 - taps));

		CollectionProducer time = oddTime.divide(4.0 * bands);
		CollectionProducer prototype = cos(time.multiply(2.0 * Math.PI)).multiply(4.0 / (Math.PI * bands))
				.divide(c(1.0).subtract(time.multiply(time).multiply(16.0)));

		CollectionProducer quarter = c(1.0).subtract(band.mod(c(2.0)).multiply(2.0)).multiply((double) bands);
		CollectionProducer turns = band.multiply(2.0).add(c(1.0)).multiply(oddTime).add(quarter)
				.mod(c(8.0 * bands));
		return prototype.multiply(cos(turns.multiply(Math.PI / (4.0 * bands))))
				.reshape(shape(bands, taps));
	}
}
