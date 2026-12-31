/*
 * Copyright 2024 Michael Murray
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

package org.almostrealism.color;

import io.almostrealism.compute.Process;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.Pair;
import org.almostrealism.algebra.PairFeatures;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.HardwareOperator;
import org.almostrealism.io.ConsoleFeatures;


/**
 * A {@link Producer} that renders a 2D array of {@link RGB} pixels by evaluating a color
 * source over a grid of pixel coordinates.
 *
 * <p>The color source is a {@link Producer} that accepts a {@link PackedCollection} of
 * pixel coordinates and produces a flat RGB bank, which is then reshaped into a 2D array.
 * Every color is computed by that source on the device; no color is computed on the host.</p>
 *
 * <p>The {@link #get()} method computes the {@link #pixelCoordinates(int, int, int, int) pixel
 * coordinates} of the image, evaluates the source over them, and returns the result as a 2D
 * {@code RGB[width][height]} array.</p>
 *
 * @see RGB
 * @author Michael Murray
 */
public class RealizableImage implements Producer<RGB[][]>, PairFeatures, ConsoleFeatures {
	/** The producer-based color source evaluated over a grid of pixel coordinates. */
	private Producer<PackedCollection> source;

	/** The width and height of the image as a {@link Pair}. */
	private Pair dim;

	/**
	 * Constructs a {@link RealizableImage} backed by a {@link Producer} color source.
	 *
	 * @param source     the producer that evaluates colors over packed pixel coordinates
	 * @param dimensions the image dimensions as a {@link Pair} (width, height)
	 */
	public RealizableImage(Producer<PackedCollection> source, Pair dimensions) {
		this.source = source;
		this.dim = dimensions;
	}

	/**
	 * Returns the producer that computes the colors of this image.
	 *
	 * @return the color producer
	 */
	public Producer<PackedCollection> getSource() { return source; }

	/**
	 * Returns the image dimensions as a {@link Pair} (width, height).
	 *
	 * @return the image dimensions
	 */
	public Pair getDimensions() { return dim; }

	/**
	 * Returns an {@link Evaluable} that renders the image by evaluating the color source
	 * over a grid of pixel coordinates.
	 *
	 * <p>An optional argument of type {@link Pair} may be passed to specify the top-left pixel
	 * offset (default {@code (0, 0)}). The result is a 2D {@code RGB[width][height]} array.</p>
	 *
	 * <p>The color source is optimized and compiled once, by this method, and every evaluation
	 * of the result runs that same compiled source.</p>
	 *
	 * @return an {@link Evaluable} producing a 2D array of {@link RGB} pixels
	 */
	// TODO  This should be Evaluable<PackedCollection>
	@Override
	public Evaluable<RGB[][]> get() {
		Evaluable<PackedCollection> colors = (Evaluable<PackedCollection>) Process.optimized(source).get();

		return args -> {
			if (HardwareOperator.enableVerboseLog)
				log("Evaluating source kernel...");

			if (args == null || args.length <= 0) {
				args = new Object[]{new Pair(0, 0)};
			}

			Pair xy = (args != null && args.length > 0) ? (Pair) args[0] : new Pair(0, 0);
			int x = (int) xy.getX();
			int y = (int) xy.getY();
			int w = (int) dim.getX();
			int h = (int) dim.getY();
			int size = w * h;
			PackedCollection output = RGB.bank(size);

			try (PackedCollection input = pixelCoordinates(x, y, w, h).into(Pair.bank(size)).evaluate()) {
				colors.into(output).evaluate(input);
			}

			return processKernelOutput(w, h, output);
		};
	}

	/**
	 * Reshapes a flat {@link PackedCollection} RGB bank into a 2D {@code RGB[w][h]} array.
	 *
	 * <p>Pixels are stored in the bank in row-major order: element {@code j * w + i}
	 * corresponds to {@code image[i][j]}.</p>
	 *
	 * @param w      the image width
	 * @param h      the image height
	 * @param output a flat RGB bank of size {@code w * h}
	 * @return a 2D array of {@link RGB} objects indexed as {@code [column][row]}
	 */
	public static RGB[][] processKernelOutput(int w, int h, PackedCollection output) {
		RGB image[][] = new RGB[w][h];

		for (int i = 0; i < w; i++) {
			for (int j = 0; j < h; j++) {
				image[i][j] = (RGB) output.get(j * w + i);
			}
		}

		return image;
	}
}
