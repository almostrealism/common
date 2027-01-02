/*
 * Copyright 2025 Michael Murray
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

package org.almostrealism.layers;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.geometry.GeometryFeatures;

/**
 * Sinusoidal encodings of positions: the position table of the Transformer and the timestep
 * embeddings of diffusion models, together with the frequency ladder they share. Each table is a
 * single element-wise {@link CollectionProducer} expression over its indices.
 *
 * <p>{@link LayerFeatures} extends this interface, so every type that builds layers has these
 * encodings available.</p>
 *
 * @see LayerFeatures
 */
public interface SinusoidalEncodingFeatures extends GeometryFeatures {

	/**
	 * Returns the sinusoidal position table of the Transformer and of Whisper-style audio
	 * encoders: row {@code p} holds {@code sin(p * w_i)} in its first {@code channels / 2} entries
	 * and {@code cos(p * w_i)} in the rest, for {@code w_i = 10000^(-i / (channels / 2 - 1))}.
	 * It is the {@link #sinusoidalPositions(Producer, int, boolean, double, double, double) general
	 * table} of the positions {@code 0} to {@code length - 1} with a frequency shift of one.
	 *
	 * @param length   the number of positions
	 * @param channels the width of each position's embedding, even and at least four
	 * @return the producer of the {@code [length, channels]} table
	 * @throws IllegalArgumentException if {@code channels} is odd or smaller than four
	 */
	default CollectionProducer sinusoidalPositions(int length, int channels) {
		if (channels % 2 != 0 || channels < 4) {
			throw new IllegalArgumentException("A sinusoidal position table needs an even width of "
					+ "at least four, not " + channels);
		}

		return sinusoidalPositions(integers(0, length), channels, false, 1.0, 1.0, 10000.0);
	}

	/**
	 * Returns the sinusoidal embeddings of arbitrary positions, such as the timesteps of a diffusion
	 * model. With {@code h = channels / 2} frequencies {@code w_i = exp(-ln(maxPeriod) * i / (h -
	 * frequencyShift))}, the row of position {@code t} holds {@code sin(scale * t * w_i)} in its
	 * first {@code h} entries and {@code cos(scale * t * w_i)} in the next {@code h}, or the cosines
	 * first when {@code cosineFirst} is set; an odd {@code channels} leaves a final zero. Each cosine
	 * is computed as the sine a quarter turn ahead, so the table is one element-wise expression. The
	 * frequencies are the {@link #sinusoidalFrequencies(Producer, int, double, double) ladder} of the
	 * table.
	 *
	 * @param positions      the {@code n} positions, of any shape
	 * @param channels       the width of each position's embedding, at least two
	 * @param cosineFirst    whether the cosines come before the sines
	 * @param frequencyShift the shift of the denominator of the frequency spacing
	 * @param scale          the factor applied to the arguments of the sinusoids
	 * @param maxPeriod      the ratio of the first frequency to the one {@code h - frequencyShift}
	 *                       places after it; below one, the frequencies rise instead of falling
	 * @return the producer of the {@code [n, channels]} table
	 * @throws IllegalArgumentException if {@code channels} is smaller than two, or the shift leaves
	 *                                  a table of several frequencies with no spacing
	 */
	default CollectionProducer sinusoidalPositions(Producer<PackedCollection> positions, int channels,
												   boolean cosineFirst, double frequencyShift,
												   double scale, double maxPeriod) {
		int half = channels / 2;
		int width = 2 * half;
		int count = shape(positions).getTotalSize();
		TraversalPolicy halves = shape(count, 2, half);
		CollectionProducer frequency = sinusoidalFrequencies(
				gridIndex(halves, 2).reshape(shape(count * width)), channels, frequencyShift, maxPeriod);
		CollectionProducer position = broadcast(shape(count, 1, width), 1,
				c(positions).reshape(shape(count, 1))).reshape(shape(count * width));
		CollectionProducer secondHalf = gridIndex(halves, 1).reshape(shape(count * width));
		CollectionProducer quarterTurns = cosineFirst ? c(1.0).subtract(secondHalf) : secondHalf;
		CollectionProducer table = sin(position.multiply(frequency).multiply(c(scale))
				.add(quarterTurns.multiply(c(Math.PI / 2)))).reshape(shape(count, width));
		return width == channels ? table : pad(shape(count, channels), table, 0, 0);
	}

	/**
	 * Returns the frequency ladder of a {@link #sinusoidalPositions(Producer, int, boolean, double,
	 * double, double) sinusoidal table}: with {@code h = channels / 2}, the frequency of each index
	 * {@code i} is {@code w_i = exp(-ln(maxPeriod) * i / (h - frequencyShift))}. A ladder of a single
	 * frequency ({@code h = 1}) has no spacing: its frequency is one for any shift.
	 *
	 * @param index          the indices {@code i}, each below {@code h}
	 * @param channels       the width of the table the ladder belongs to, at least two
	 * @param frequencyShift the shift of the denominator of the frequency spacing
	 * @param maxPeriod      the ratio of the first frequency to the one {@code h - frequencyShift}
	 *                       places after it; below one, the frequencies rise instead of falling
	 * @return the producer of the frequency of each index, in the shape of {@code index}
	 * @throws IllegalArgumentException if {@code channels} is smaller than two, or the shift leaves
	 *                                  a ladder of several frequencies with no spacing
	 */
	default CollectionProducer sinusoidalFrequencies(Producer<PackedCollection> index, int channels,
													 double frequencyShift, double maxPeriod) {
		int half = channels / 2;
		if (half < 1 || (half > 1 && half == frequencyShift)) {
			throw new IllegalArgumentException("A sinusoidal table of width " + channels
					+ " has no frequency spacing with a shift of " + frequencyShift);
		}

		double spacing = half == 1 ? 0.0 : -Math.log(maxPeriod) / (half - frequencyShift);
		return c(index).multiply(c(spacing)).exp();
	}
}
