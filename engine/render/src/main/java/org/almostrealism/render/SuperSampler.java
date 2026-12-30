/*
 * Copyright 2025 Michael Murray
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

package org.almostrealism.render;

import org.almostrealism.collect.CollectionFeatures;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.relation.CompositeEvaluable;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.Pair;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.color.RGB;
import org.almostrealism.hardware.Input;
import org.almostrealism.io.ConsoleFeatures;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.BiFunction;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * {@link SuperSampler} implements anti-aliasing by averaging multiple color samples
 * within a single pixel. It acts as a {@link Producer} that combines multiple
 * sub-pixel color producers into a single averaged result.
 *
 * <p>Supersampling works by casting multiple rays through slightly different positions
 * within each pixel, then averaging the resulting colors. This smooths out aliasing
 * artifacts like jagged edges on diagonal lines and high-frequency texture patterns.</p>
 *
 * <h2>Sample Grid</h2>
 * <p>Samples are organized in a 2D grid within the pixel. For example, 2x2 supersampling
 * divides each pixel into 4 sub-regions:</p>
 * <pre>
 * Pixel bounds: (x, y) to (x+1, y+1)
 *
 * Sample positions:
 *   (x + 0.00, y + 0.00)  (x + 0.50, y + 0.00)
 *   (x + 0.00, y + 0.50)  (x + 0.50, y + 0.50)
 * </pre>
 *
 * <h2>Evaluation</h2>
 * <p>When {@link #get()} is called, the SuperSampler creates an {@link Evaluable} that:</p>
 * <ol>
 *   <li>Evaluates each sample producer at the sub-pixel position</li>
 *   <li>Sums the sample colors</li>
 *   <li>Multiplies the sum by the scale factor (1/totalSamples) to produce the averaged color</li>
 * </ol>
 *
 * <h2>Batch Evaluation</h2>
 * <p>The {@link Evaluable#into(Object)} method supports efficient batch evaluation for
 * multiple pixels at once: every sample is computed for all pixels into a memory bank, and the
 * averages are written into the destination, replacing whatever it held. Both forms of
 * evaluation run the same kernels.</p>
 *
 * @see Pixel
 * @see org.almostrealism.raytrace.RenderParameters
 * @author Michael Murray
 */
public class SuperSampler implements Producer<PackedCollection>, ConsoleFeatures, CollectionFeatures {

	/**
	 * The 2D grid of sample color producers. First index is horizontal (x),
	 * second index is vertical (y).
	 */
	protected Producer<PackedCollection> samples[][];

	/**
	 * Scale factor applied to the sum of the samples when averaging.
	 * Equals 1.0 / (samples.length * samples[0].length).
	 */
	private double scale;

	/**
	 * Creates a new SuperSampler with the given sample producer grid.
	 *
	 * @param samples A 2D array of color producers, one for each sub-pixel sample position.
	 *                The array dimensions determine the supersampling factor.
	 */
	public SuperSampler(Producer<PackedCollection> samples[][]) {
		this.samples = samples;
		scale = 1.0 / (this.samples.length * this.samples[0].length);
	}

	/**
	 * Creates an {@link Evaluable} that computes the averaged color from all samples.
	 *
	 * <p>The returned Evaluable supports both single-pixel evaluation (via {@link Evaluable#evaluate})
	 * and batch evaluation (via {@link Evaluable#into}). Both place the samples and average their
	 * colors with the same kernels, which are created here once for every evaluation.</p>
	 *
	 * @return An Evaluable that produces the averaged RGB color when evaluated with a pixel position
	 */
	@Override
	public Evaluable<PackedCollection> get() {
		List<Evaluable<PackedCollection>> colors = new ArrayList<>();
		List<Evaluable<PackedCollection>> positions = new ArrayList<>();

		for (int i = 0; i < samples.length; i++) {
			for (int j = 0; j < samples[i].length; j++) {
				colors.add((Evaluable<PackedCollection>) samples[i][j].get());
				positions.add(position(i, j));
			}
		}

		return new SampleEvaluable(new Sampling(colors, positions, average(colors.size())));
	}

	/**
	 * Returns the evaluable that computes the position of the sample at {@code (i, j)} of
	 * {@link #samples} within every pixel, from the positions of the pixels, which are its argument.
	 * The sum is element-wise, so it is a single kernel with nothing for the optimizer to isolate.
	 *
	 * @param i the horizontal index of the sample
	 * @param j the vertical index of the sample
	 * @return the evaluable of the sample positions
	 */
	private Evaluable<PackedCollection> position(int i, int j) {
		Producer<PackedCollection> pixels = Input.value(new TraversalPolicy(false, false, 2), 0);
		CollectionProducer offset = c((double) i / samples.length, (double) j / samples[i].length);
		return (Evaluable<PackedCollection>) add(pixels, offset).get();
	}

	/**
	 * Returns the evaluable that averages the colors of every sample at every pixel. Its arguments
	 * are the colors of each sample, in the order of {@link #samples}. Like {@link #position(int, int)},
	 * it is element-wise and needs no isolation.
	 *
	 * @param count the number of samples
	 * @return the evaluable of the scaled sum of its arguments
	 */
	private Evaluable<PackedCollection> average(int count) {
		List<Producer<?>> colors = IntStream.range(0, count)
				.<Producer<?>>mapToObj(k -> Input.value(new TraversalPolicy(false, false, 3), k)).toList();
		return (Evaluable<PackedCollection>) add(colors).multiply(scale).get();
	}

	/**
	 * Everything one {@link SampleEvaluable} evaluates: the samples, which are arbitrary evaluables
	 * of a position, and the kernels that place them and average their colors.
	 *
	 * @param samples   the evaluables of the samples
	 * @param positions the evaluables of the {@link #position(int, int) position} of each sample
	 * @param average   the evaluable of the {@link #average(int) average} of the samples' colors
	 */
	private record Sampling(List<Evaluable<PackedCollection>> samples,
							List<Evaluable<PackedCollection>> positions,
							Evaluable<PackedCollection> average) {
		/**
		 * Returns every evaluable used, each of which only this refers to.
		 *
		 * @return the evaluables
		 */
		private List<Evaluable<PackedCollection>> evaluables() {
			return Stream.of(samples, positions, List.of(average)).flatMap(List::stream).toList();
		}

		/**
		 * Averages the samples at one pixel. A sample need not support a destination, so it is
		 * evaluated without one, and its result, which it may keep, is left alone.
		 *
		 * @param pixel the pixel position
		 * @return the averaged color
		 */
		private PackedCollection evaluatePixel(Object pixel) {
			return evaluate(pixel, new Pair(), new RGB(), (sample, position) -> {
				PackedCollection color = sample.evaluate(position);
				return color == null ? null : color.range(RGB.shape());
			});
		}

		/**
		 * Averages the samples at every pixel of a batch. The bank each sample is evaluated into
		 * is destroyed before returning.
		 *
		 * @param pixels      the bank of pixel positions
		 * @param destination the bank of colors to write the averages into
		 * @return {@code destination}
		 */
		private PackedCollection evaluateBatch(PackedCollection pixels, PackedCollection destination) {
			int count = pixels.getCount();
			List<PackedCollection> banks = new ArrayList<>();

			try {
				return evaluate(pixels, Pair.bank(count), destination, (sample, position) -> {
					PackedCollection colors = RGB.bank(count);
					banks.add(colors);
					sample.into(colors).evaluate(position);
					return colors;
				});
			} finally {
				Destroyable.destroy(banks);
			}
		}

		/**
		 * Writes the average of the samples at the given pixels into {@code destination}. A sample
		 * that produces no color contributes black: one zero-filled allocation, shared by every
		 * missing sample. That and {@code position} are destroyed before returning.
		 *
		 * @param pixels      the pixel positions
		 * @param position    memory for the positions of one sample at a time
		 * @param destination the memory to write the averages into
		 * @param color       evaluates a sample at its positions, returning {@code null} if it
		 *                    produces no color
		 * @return {@code destination}
		 */
		private PackedCollection evaluate(Object pixels, PackedCollection position, PackedCollection destination,
				BiFunction<Evaluable<PackedCollection>, PackedCollection, PackedCollection> color) {
			PackedCollection[] colors = new PackedCollection[samples.size()];
			PackedCollection black = null;

			try {
				for (int k = 0; k < colors.length; k++) {
					positions.get(k).into(position).evaluate(pixels);
					colors[k] = color.apply(samples.get(k), position);

					if (colors[k] == null) {
						if (black == null) black = new PackedCollection(RGB.shape());
						colors[k] = black;
					}
				}

				average.into(destination).evaluate((Object[]) colors);
				return destination;
			} finally {
				Destroyable.destroy(Arrays.asList(position, black));
			}
		}
	}

	/**
	 * The evaluable of a {@link SuperSampler}: a {@link CompositeEvaluable} whose components are
	 * the {@link Sampling#evaluables() evaluables} it was created with, so that releasing it
	 * releases what they have memoized. It adds batch evaluation {@link #into(Object) into} a
	 * bank of colors, which is particular to supersampling.
	 */
	private static class SampleEvaluable extends CompositeEvaluable<PackedCollection> {
		/** The samples and the kernels that place and average them. */
		private final Sampling sampling;

		/**
		 * Creates the evaluable of the given samples.
		 *
		 * @param sampling the samples and the kernels that place and average them
		 */
		SampleEvaluable(Sampling sampling) {
			super(args -> sampling.evaluatePixel(args[0]), sampling.evaluables());
			this.sampling = sampling;
		}

		/** {@inheritDoc} Writes the average of the samples at every pixel of a batch. */
		@Override
		public Evaluable<PackedCollection> into(Object destination) {
			return args -> sampling.evaluateBatch(((PackedCollection) args[0]).traverse(1),
					(PackedCollection) destination);
		}
	}
}
