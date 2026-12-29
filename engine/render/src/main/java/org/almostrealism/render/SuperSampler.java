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

import io.almostrealism.compute.Process;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.relation.CompositeEvaluable;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.Pair;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.color.RGB;
import org.almostrealism.hardware.Input;
import org.almostrealism.hardware.MemoryBank;
import org.almostrealism.io.ConsoleFeatures;

import java.util.ArrayList;
import java.util.List;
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
 *   <li>Multiplies each result by the scale factor (1/totalSamples)</li>
 *   <li>Sums all scaled samples to produce the final averaged color</li>
 * </ol>
 *
 * <h2>Batch Evaluation</h2>
 * <p>The {@link Evaluable#into(Object)} method supports efficient batch evaluation for
 * multiple pixels at once, computing all samples and combining them in memory banks.</p>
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
	 * Scale factor applied to each sample when averaging.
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
	 * and batch evaluation (via {@link Evaluable#into}). In batch mode, all samples are computed
	 * for all pixels efficiently before being combined.</p>
	 *
	 * @return An Evaluable that produces the averaged RGB color when evaluated with a pixel position
	 */
	@Override
	public Evaluable<PackedCollection> get() {
		Evaluable<PackedCollection> ev[][] = new Evaluable[samples.length][samples[0].length];
		IntStream.range(0, samples.length).forEach(i ->
			IntStream.range(0, samples[i].length).forEach(j -> {
				ev[i][j] = samples[i][j].get();
			}));

		return new SampleEvaluable(ev);
	}

	/**
	 * Returns the evaluable that combines the colors of every sample at one pixel, which are its
	 * arguments in the order of {@link #samples}, into their average. It is compiled once for
	 * all pixels rather than once for each pixel.
	 *
	 * @param count the number of samples
	 * @return the evaluable of the scaled sum of its arguments
	 */
	private Evaluable<PackedCollection> combination(int count) {
		List<Producer<?>> colors = IntStream.range(0, count)
				.<Producer<?>>mapToObj(k -> Input.value(RGB.shape(), k)).toList();
		return (Evaluable<PackedCollection>) Process.optimized(scaledSum(colors)).get();
	}

	/**
	 * Averages the samples at one pixel position with {@code combine}. A sample that produces
	 * no color contributes black, which is created for this evaluation and destroyed after it.
	 *
	 * @param ev      the evaluables of the samples
	 * @param combine the evaluable from {@link #combination(int)} for every sample
	 * @param pos     the pixel position
	 * @return the averaged color
	 */
	private PackedCollection average(Evaluable<PackedCollection> ev[][],
									 Evaluable<PackedCollection> combine, Pair pos) {
		List<PackedCollection> missing = new ArrayList<>();
		List<PackedCollection> colors = new ArrayList<>();

		try {
			for (int i = 0; i < ev.length; i++) {
				for (int j = 0; j < ev[i].length; j++) {
					double r = pos.getX() + ((double) i / (double) ev.length);
					double q = pos.getY() + ((double) j / (double) ev[i].length);

					PackedCollection result = ev[i][j].evaluate(new Pair(r, q));

					if (result == null) {
						result = new RGB(0.0, 0.0, 0.0);
						missing.add(result);
					}

					colors.add(result.range(RGB.shape()));
				}
			}

			return combine.evaluate(colors.toArray());
		} finally {
			Destroyable.destroy(missing);
		}
	}

	/**
	 * Returns the sum of the given sample colors, each scaled by {@link #scale}.
	 *
	 * @param results the sample colors, all of the same shape
	 * @return the producer of their scaled sum
	 */
	private CollectionProducer scaledSum(List<Producer<?>> results) {
		return add(results).multiply(scale);
	}

	/**
	 * Averages the samples at every pixel position of a batch into {@code destination}.
	 *
	 * <p>The offset sample positions and the per-sample color banks are scratch memory owned by
	 * this call, and the operations that fill and combine them are one-shot; all of them are
	 * destroyed before returning, whether or not the evaluation succeeds.</p>
	 *
	 * @param ev          the evaluables of the samples
	 * @param destination the {@link MemoryBank} of colors to add the averages to
	 * @param args        the arguments of the evaluation, the first of which is the bank of
	 *                    pixel positions
	 * @return {@code destination}
	 */
	private Object averageInto(Evaluable<PackedCollection> ev[][], Object destination, Object... args) {
		int w = ev.length;
		int h = ev[0].length;

		PackedCollection allSamples = Pair.bank(((MemoryBank) args[0]).getCount());
		PackedCollection out[][] = new PackedCollection[w][h];

		try {
			log("Evaluating sample kernels...");
			for (int i = 0; i < ev.length; i++) {
				for (int j = 0; j < ev[i].length; j++) {
					// Offset every sample pair by this kernel's sub-pixel position
					Destroyable.runOnce(Process.optimized(a(cp(allSamples.traverse(1)),
							cp(((PackedCollection) args[0]).traverse(1)).add(c(
									(double) i / (double) ev.length,
									(double) j / (double) ev[i].length)))).get());

					out[i][j] = RGB.bank(allSamples.getCount());
					ev[i][j].into(out[i][j]).evaluate(allSamples);
				}
			}

			log("Combining samples...");
			PackedCollection colors = (PackedCollection) destination;
			List<Producer<?>> results = Stream.of(out).flatMap(Stream::of)
					.<Producer<?>>map(o -> cp(o.range(colors.getShape()).traverse(1))).toList();
			Destroyable.runOnce(Process.optimized(a(cp(colors.traverse(1)),
					cp(colors.traverse(1)).add(scaledSum(results)))).get());

			return destination;
		} finally {
			Destroyable.destroy(allSamples);
			Destroyable.destroy(Stream.of(out).flatMap(Stream::of).toList());
		}
	}

	/**
	 * The evaluable of a {@link SuperSampler}: a {@link CompositeEvaluable} whose components are
	 * the evaluables of the samples and the {@link #combination(int) combination} of their
	 * colors, which nothing else refers to, so that releasing it releases what they have
	 * memoized. It adds batch evaluation {@link #into(Object) into} a bank of colors, which is
	 * particular to supersampling.
	 */
	private class SampleEvaluable extends CompositeEvaluable<PackedCollection> {
		/** The evaluables of the samples, indexed as {@link #samples}. */
		private final Evaluable<PackedCollection> ev[][];

		/**
		 * Creates the evaluable of the given samples.
		 *
		 * @param ev the evaluables of the samples, indexed as {@link #samples}
		 */
		SampleEvaluable(Evaluable<PackedCollection> ev[][]) {
			this(ev, combination(ev.length * ev[0].length));
		}

		/**
		 * Creates the evaluable of the given samples, combined at each pixel by {@code combine}.
		 *
		 * @param ev      the evaluables of the samples, indexed as {@link #samples}
		 * @param combine the {@link #combination(int) combination} of every sample's color
		 */
		private SampleEvaluable(Evaluable<PackedCollection> ev[][], Evaluable<PackedCollection> combine) {
			super(args -> average(ev, combine, (Pair) args[0]),
					Stream.concat(Stream.of(ev).flatMap(Stream::of), Stream.of(combine)).toList());
			this.ev = ev;
		}

		/** {@inheritDoc} Averages the samples at every pixel of a batch. */
		@Override
		public Evaluable into(Object destination) {
			return args -> averageInto(ev, destination, args);
		}
	}
}
