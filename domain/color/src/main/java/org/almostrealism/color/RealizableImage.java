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

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.Pair;
import org.almostrealism.calculus.FieldCalculusFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.HardwareOperator;
import org.almostrealism.io.ConsoleFeatures;

import java.util.function.Function;

/**
 * A {@link Producer} that renders a 2D array of {@link RGB} pixels by evaluating a color
 * source over a grid of pixel coordinates.
 *
 * <p>Two modes are supported:</p>
 * <ul>
 *   <li><b>Producer mode:</b> a {@link Producer} that accepts a {@link PackedCollection} of
 *       pixel coordinates and produces a flat RGB bank, which is then reshaped into a 2D array.</li>
 *   <li><b>Function mode:</b> a {@link Function} that maps each pixel coordinate pair directly
 *       to an {@link RGB} value.</li>
 * </ul>
 *
 * <p>The {@link #get()} method evaluates the pixel coordinates of {@link #pixelCoordinates()}
 * into a bank of {@link org.almostrealism.algebra.Pair}s, evaluates the source over them, and
 * returns the result as a 2D {@code RGB[width][height]} array.</p>
 *
 * @see RGB
 * @author Michael Murray
 */
public class RealizableImage implements Producer<RGB[][]>, FieldCalculusFeatures, ConsoleFeatures {
	/** The producer-based color source evaluated over a grid of pixel coordinates. */
	private Producer<PackedCollection> source;

	/** The function-based color source mapping pixel coordinates to RGB values. */
	private Function<Pair, RGB> func;

	/** The width and height of the rendered region as a {@link Pair}. */
	private Pair dim;

	/** The top-left pixel of the rendered region within the full image. */
	private Pair offset;

	/** The height in pixels of the full image the region belongs to. */
	private int imageHeight;

	/**
	 * Constructs a {@link RealizableImage} backed by a {@link Producer} color source that
	 * renders a whole image.
	 *
	 * @param source     the producer that evaluates colors over packed pixel coordinates
	 * @param dimensions the image dimensions as a {@link Pair} (width, height)
	 */
	public RealizableImage(Producer<PackedCollection> source, Pair dimensions) {
		this(source, new Pair(0, 0), dimensions, (int) dimensions.getY());
	}

	/**
	 * Constructs a {@link RealizableImage} backed by a {@link Producer} color source that
	 * renders the region of size {@code dimensions} whose top-left pixel is {@code offset}
	 * within an image {@code imageHeight} pixels high.
	 *
	 * @param source      the producer that evaluates colors over packed pixel coordinates
	 * @param offset      the top-left pixel (x, y) of the region within the full image
	 * @param dimensions  the region dimensions as a {@link Pair} (width, height)
	 * @param imageHeight the height of the full image, which fixes the vertical coordinates
	 */
	public RealizableImage(Producer<PackedCollection> source, Pair offset, Pair dimensions, int imageHeight) {
		this.source = source;
		this.offset = offset;
		this.dim = dimensions;
		this.imageHeight = imageHeight;
	}

	/**
	 * Constructs a {@link RealizableImage} backed by a function that maps pixel coordinates
	 * to {@link RGB} values.
	 *
	 * @param source     a function mapping {@link Pair} pixel coordinates to {@link RGB} colors
	 * @param dimensions the image dimensions as a {@link Pair} (width, height)
	 */
	public RealizableImage(Function<Pair, RGB> source, Pair dimensions) {
		this((Producer<PackedCollection>) null, new Pair(0, 0), dimensions, (int) dimensions.getY());
		this.func = source;
	}

	/**
	 * Returns the top-left pixel of the rendered region within the full image.
	 *
	 * @return the region offset (x, y)
	 */
	public Pair getOffset() { return offset; }

	/**
	 * Returns the height in pixels of the full image the rendered region belongs to.
	 *
	 * @return the full image height
	 */
	public int getImageHeight() { return imageHeight; }

	/**
	 * Returns the producer-based color source, or {@code null} if the function-based mode is used.
	 *
	 * @return the color producer, or {@code null}
	 */
	public Producer<PackedCollection> getSource() { return source; }

	/**
	 * Returns the image dimensions as a {@link Pair} (width, height).
	 *
	 * @return the image dimensions
	 */
	public Pair getDimensions() { return dim; }

	/**
	 * Returns an {@link Evaluable} that renders the region by evaluating the color source
	 * over the coordinates of {@link #pixelCoordinates()}. This is the boundary at which the
	 * image is realized: the coordinates and the colors are evaluated here, once per call.
	 * The result is a 2D {@code RGB[width][height]} array.
	 *
	 * @return an {@link Evaluable} producing a 2D array of {@link RGB} pixels
	 */
	// TODO  This should be Evaluable<PackedCollection>
	@Override
	public Evaluable<RGB[][]> get() {
		return args -> {
			if (HardwareOperator.enableVerboseLog)
				log("Evaluating source kernel...");

			int w = (int) dim.getX();
			int h = (int) dim.getY();
			int size = w * h;
			PackedCollection input = Pair.bank(size);
			Process.optimized(pixelCoordinates()).get().into(input).evaluate();
			PackedCollection output = RGB.bank(size);

			if (source != null) {
				Process.optimized(source).get().into(output).evaluate(input);
			} else if (func != null) {
				RGB result[] = input.stream().map(p -> func.apply((Pair) p)).toArray(RGB[]::new);
				for (int i = 0; i < result.length; i++) output.set(i, result[i]);
			} else {
				throw new UnsupportedOperationException();
			}

			return processKernelOutput(w, h, output);
		};
	}

	/**
	 * Returns the computation of the pixel coordinate pairs for the region this image
	 * renders, whose top-left pixel is {@link #getOffset()} within the full image of height
	 * {@link #getImageHeight()}, as a collection of shape {@code (width * height, 2)}.
	 *
	 * <p>Element {@code k = j * width + i} is the pixel at grid position {@code (i, j)} of
	 * the region and holds {@code (x + i, imageHeight - 1 - (y + j))}: the vertical
	 * coordinate counts up from the bottom row of the full image, so a region receives
	 * exactly the coordinates the same pixels receive in a full render. The column and row
	 * of each element are the {@link #gridIndex(TraversalPolicy, int)} fields of the
	 * {@code (height, width)} grid of the region.</p>
	 *
	 * @return the computation of one coordinate pair per pixel of the region
	 * @throws IllegalArgumentException if the region extends outside the image vertically
	 */
	public CollectionProducer pixelCoordinates() {
		int x = (int) offset.getX();
		int y = (int) offset.getY();
		int width = (int) dim.getX();
		int height = (int) dim.getY();

		if (y < 0 || y + height > imageHeight) {
			throw new IllegalArgumentException("Rows " + y + " to " + (y + height)
					+ " are outside an image of height " + imageHeight);
		}

		int size = width * height;
		TraversalPolicy grid = shape(height, width);
		CollectionProducer column = gridIndex(grid, 1).reshape(size, 1);
		CollectionProducer row = gridIndex(grid, 0).reshape(size, 1);
		return concat(1, column.add(x), row.multiply(-1.0).add(imageHeight - 1 - y));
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
