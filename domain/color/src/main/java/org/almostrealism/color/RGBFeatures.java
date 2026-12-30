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

package org.almostrealism.color;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.ScalarFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.DefaultTraversableExpressionComputation;
import org.almostrealism.texture.GraphicsConverter;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/**
 * Provides factory methods and utility operations for working with {@link RGB} colors.
 *
 * <p>This interface is designed to be implemented by classes that need convenient
 * access to color creation, I/O, and computation operations. It follows the "Features"
 * pattern common in the Almost Realism framework, providing default methods that
 * can be mixed into implementing classes.</p>
 *
 * <h2>Color Creation</h2>
 * <pre>{@code
 * // Create colors from components
 * CollectionProducer red = rgb(1.0, 0.0, 0.0);
 * CollectionProducer white = white();
 * CollectionProducer gray = cfromScalar(0.5);
 *
 * // Create colors from producers (for computation graphs)
 * CollectionProducer dynamic = rgb(redProducer, greenProducer, blueProducer);
 * }</pre>
 *
 * <h2>Image I/O</h2>
 * <pre>{@code
 * // Load image as RGB collection
 * CollectionProducer image = rgb(new File("input.png"));
 *
 * // Save color data to file
 * Supplier<Runnable> save = saveRgb("output.png", colorProducer);
 * save.get().run();
 * }</pre>
 *
 * <h2>Lighting Calculations</h2>
 * <pre>{@code
 * // Calculate light attenuation
 * Producer<PackedCollection> attenuated = attenuation(0.0, 0.0, 1.0, lightColor, distanceSq);
 * }</pre>
 *
 * <p>Like all {@code Features} interfaces, this is a mixin: a type that needs these
 * operations should <em>implement</em> this interface (the methods are stateless
 * {@code default} methods) rather than accept or hold a {@code Features} instance —
 * passing one around as an object defeats the purpose of the pattern.</p>
 *
 * @see RGB
 * @see ScalarFeatures
 * @author Michael Murray
 */
public interface RGBFeatures extends ScalarFeatures {

	/**
	 * Wraps an existing RGB value as a producer.
	 *
	 * @param value the RGB color to wrap
	 * @return a producer that yields the given RGB value
	 */
	default CollectionProducer v(RGB value) { return value(value); }

	/**
	 * Creates an RGB color producer from individual channel values.
	 *
	 * @param r the red channel value (0.0 to 1.0)
	 * @param g the green channel value (0.0 to 1.0)
	 * @param b the blue channel value (0.0 to 1.0)
	 * @return a producer that yields the specified RGB color
	 */
	default CollectionProducer rgb(double r, double g, double b) { return value(new RGB(r, g, b)); }

	/**
	 * Creates an RGB color producer by concatenating channel producers.
	 *
	 * <p>This enables dynamic color construction in computation graphs where
	 * each channel is computed separately. A channel may also be an {@code (n, 1)} batch of
	 * values, in which case the result is the {@code (n, 3)} batch of colors.</p>
	 *
	 * @param r producer for the red channel
	 * @param g producer for the green channel
	 * @param b producer for the blue channel
	 * @return a producer that combines the channels into an RGB color
	 */
	default CollectionProducer rgb(Producer<PackedCollection> r,
								   Producer<PackedCollection> g,
								   Producer<PackedCollection> b) {
		return concat(batchShape(shape(3), r, g, b), r, g, b);
	}

	/**
	 * Loads an image file as a collection of RGB colors.
	 *
	 * <p>The image is loaded with pixels in row-major order (height x width x 3),
	 * with color values normalized to the 0.0-1.0 range.</p>
	 *
	 * @param file the image file to load (supports PNG, JPG, BMP, GIF, TIFF)
	 * @return a producer yielding the image as a packed RGB collection
	 * @throws IOException if the file cannot be read or decoded
	 */
	default CollectionProducer rgb(File file) throws IOException {
		return (CollectionProducer) DefaultTraversableExpressionComputation.fixed(GraphicsConverter.loadRgb(file));
	}

	/**
	 * Loads an image file with channels-first ordering.
	 *
	 * <p>Returns the image data with shape (3 x height x width) instead of
	 * (height x width x 3). This format is common for neural network inputs.</p>
	 *
	 * @param file the image file to load
	 * @return a producer yielding the image in channels-first format
	 * @throws IOException if the file cannot be read or decoded
	 */
	default CollectionProducer channels(File file) throws IOException {
		return (CollectionProducer) DefaultTraversableExpressionComputation.fixed(GraphicsConverter.loadRgb(file, true));
	}

	/**
	 * Creates a runnable that saves RGB color data to an image file.
	 *
	 * <p>The file format is determined by the file extension. The color data
	 * should have shape (height x width x 3) with values in 0.0-1.0 range.</p>
	 *
	 * @param file the output file path (extension determines format)
	 * @param values producer of the color data to save
	 * @return a supplier that when invoked returns a runnable to perform the save
	 */
	default Supplier<Runnable> saveRgb(String file, CollectionProducer values) {
		return saveImage(file, false, values);
	}

	/**
	 * Creates a runnable that saves RGB color data to an image file.
	 *
	 * @param file the output file
	 * @param format the image format (e.g., "png", "jpg")
	 * @param values producer of the color data to save
	 * @return a supplier that when invoked returns a runnable to perform the save
	 */
	default Supplier<Runnable> saveRgb(File file, String format,
																	   CollectionProducer values) {
		return saveImage(file, format, false, values);
	}

	/**
	 * Creates a runnable that saves channels-first color data to an image file.
	 *
	 * <p>Use this when your data has shape (3 x height x width) instead of
	 * (height x width x 3).</p>
	 *
	 * @param file the output file path (extension determines format)
	 * @param values producer of the channels-first color data
	 * @return a supplier that when invoked returns a runnable to perform the save
	 */
	default Supplier<Runnable> saveChannels(String file, Producer<?> values) {
		return saveImage(file, true, values);
	}

	/**
	 * Creates a runnable that saves channels-first color data to an image file.
	 *
	 * @param file the output file
	 * @param format the image format (e.g., "png", "jpg")
	 * @param values producer of the channels-first color data
	 * @return a supplier that when invoked returns a runnable to perform the save
	 */
	default Supplier<Runnable> saveChannels(File file, String format,
																			Producer<?> values) {
		return saveImage(file, format, true, values);
	}

	/**
	 * Creates a runnable that saves image data to a file.
	 *
	 * <p>The format is determined by file extension. Supported formats:
	 * png, jpg, jpeg, bmp, gif, tiff.</p>
	 *
	 * @param file the output file path
	 * @param channelsFirst true if data is (3 x H x W), false if (H x W x 3)
	 * @param values producer of the image data
	 * @return a supplier that when invoked returns a runnable to perform the save
	 * @throws IllegalArgumentException if the file extension is not recognized
	 */
	default Supplier<Runnable> saveImage(String file,
																		 boolean channelsFirst,
																		 Producer<?> values) {
		if (file.endsWith("png")) {
			return saveImage(new File(file), "png", channelsFirst, values);
		} else if (file.endsWith("jpg")) {
			return saveImage(new File(file), "jpg", channelsFirst, values);
		} else if (file.endsWith("jpeg")) {
			return saveImage(new File(file), "jpeg", channelsFirst, values);
		} else if (file.endsWith("bmp")) {
			return saveImage(new File(file), "bmp", channelsFirst, values);
		} else if (file.endsWith("gif")) {
			return saveImage(new File(file), "gif", channelsFirst, values);
		} else if (file.endsWith("tiff")) {
			return saveImage(new File(file), "tiff", channelsFirst, values);
		} else {
			throw new IllegalArgumentException("Unknown format: " + file);
		}
	}

	/**
	 * Creates a runnable that saves image data to a file with specified format.
	 *
	 * <p>The image data is optimized before it is compiled, as {@link Producer#evaluate(Object...)}
	 * does, so a reduction that every pixel reads (the peak an image is normalized by) has a
	 * kernel of its own rather than being computed again at every pixel.</p>
	 *
	 * @param file the output file
	 * @param format the image format (e.g., "png", "jpg")
	 * @param channelsFirst true if data is (3 x H x W), false if (H x W x 3)
	 * @param values producer of the image data
	 * @return a supplier that when invoked returns a runnable to perform the save
	 */
	default Supplier<Runnable> saveImage(File file, String format,
																		 boolean channelsFirst,
																		 Producer<?> values) {
		return () -> {
			Evaluable<?> ev = Process.optimized(values).get();

			return () -> {
				try {
					BufferedImage img = GraphicsConverter.convertToAWTImage((PackedCollection) ev.evaluate(), channelsFirst);
					ImageIO.write(img, format, file);
				} catch (IOException e) {
					throw new RuntimeException(e);
				}
			};
		};
	}

	/**
	 * Maps a 2D scalar field to a colour-mapped heatmap, using the default colour map from blue
	 * (the low end) to red (the high end).
	 *
	 * @param field a 2D field, shape {@code (height, width)}
	 * @param min   the field value mapped to the low colour
	 * @param max   the field value mapped to the high colour; must be greater than {@code min}
	 * @return a producer of the heatmap, shape {@code (height, width, 3)}
	 * @throws IllegalArgumentException if {@code field} is not 2D or {@code max} is not greater than
	 *                                  {@code min}
	 * @see #heatmap(Producer, double, double, RGB, RGB)
	 */
	default CollectionProducer heatmap(Producer<PackedCollection> field, double min, double max) {
		return heatmap(field, min, max, new RGB(0.0, 0.0, 1.0), new RGB(1.0, 0.0, 0.0));
	}

	/**
	 * Maps a 2D scalar field to a colour-mapped heatmap. Each field value is normalised to
	 * {@code (value - min) / (max - min)}, clamped to {@code [0, 1]}, and linearly interpolated
	 * between {@code low} and {@code high} per channel. Supplying the same {@code min}/{@code max}
	 * for every frame of a sequence gives the frames a shared colour scale.
	 *
	 * <p>The colour mapping is a single {@link CollectionProducer} graph; the host read happens only
	 * when a caller evaluates or {@link #saveHeatmap(File, String, Producer, double, double) saves}
	 * the result.</p>
	 *
	 * @param field a 2D field, shape {@code (height, width)}
	 * @param min   the field value mapped to {@code low}
	 * @param max   the field value mapped to {@code high}; must be greater than {@code min}
	 * @param low   the colour at the low end of the range
	 * @param high  the colour at the high end of the range
	 * @return a producer of the heatmap, shape {@code (height, width, 3)}
	 * @throws IllegalArgumentException if {@code field} is not 2D or {@code max} is not greater than
	 *                                  {@code min}
	 */
	default CollectionProducer heatmap(Producer<PackedCollection> field, double min, double max,
									   RGB low, RGB high) {
		if (max <= min) {
			throw new IllegalArgumentException("max (" + max + ") must be greater than min (" + min + ")");
		}

		TraversalPolicy fieldShape = shape(field);
		if (fieldShape.getDimensions() != 2) {
			throw new IllegalArgumentException("field must be 2D, but was " + fieldShape);
		}

		int height = fieldShape.length(0);
		int width = fieldShape.length(1);
		TraversalPolicy channel = shape(height, width, 1);

		CollectionProducer t = bound(c(field).add(-min).multiply(1.0 / (max - min)), 0.0, 1.0);
		CollectionProducer r = t.multiply(high.getRed() - low.getRed()).add(low.getRed()).reshape(channel);
		CollectionProducer g = t.multiply(high.getGreen() - low.getGreen()).add(low.getGreen()).reshape(channel);
		CollectionProducer b = t.multiply(high.getBlue() - low.getBlue()).add(low.getBlue()).reshape(channel);

		return concat(shape(height, width, 3), r, g, b);
	}

	/**
	 * Creates a runnable that writes a 2D scalar field as a colour-mapped heatmap image, with a
	 * fixed value range shared across frames. The PNG (or other format) write happens at the host
	 * boundary when the runnable runs.
	 *
	 * @param file   the output file
	 * @param format the image format (e.g. {@code "png"})
	 * @param field  a 2D field, shape {@code (height, width)}
	 * @param min    the field value mapped to the low colour
	 * @param max    the field value mapped to the high colour; must be greater than {@code min}
	 * @return a supplier that when invoked returns a runnable to perform the save
	 */
	default Supplier<Runnable> saveHeatmap(File file, String format,
										   Producer<PackedCollection> field, double min, double max) {
		return saveImage(file, format, false, heatmap(field, min, max));
	}

	/**
	 * Creates a runnable that writes a 2D scalar field as a colour-mapped heatmap image, scaling the
	 * colours to the field's own minimum and maximum. Each frame saved this way uses its own scale;
	 * pass an explicit range to
	 * {@link #saveHeatmap(File, String, Producer, double, double)} to share a scale across frames.
	 *
	 * <p>The field is evaluated once at the host boundary to find its range (a flat field is given a
	 * unit range so it maps to the low colour), then the colour mapping is built and the image is
	 * written.</p>
	 *
	 * @param file   the output file
	 * @param format the image format (e.g. {@code "png"})
	 * @param field  a 2D field, shape {@code (height, width)}
	 * @return a supplier that when invoked returns a runnable to perform the save
	 */
	default Supplier<Runnable> saveHeatmap(File file, String format, Producer<PackedCollection> field) {
		return () -> {
			PackedCollection data = field.get().evaluate();
			double max = max(cp(data)).evaluate().toDouble(0);
			double min = -max(cp(data).multiply(-1.0)).evaluate().toDouble(0);
			if (max <= min) max = min + 1.0;

			return saveImage(file, format, false, heatmap(cp(data), min, max)).get();
		};
	}

	/**
	 * Creates a grayscale RGB color from a single value.
	 *
	 * <p>The value is used for all three channels, creating a shade of gray.</p>
	 *
	 * @param v the grayscale intensity (0.0 = black, 1.0 = white)
	 * @return a producer yielding the grayscale RGB color
	 */
	default CollectionProducer rgb(double v) { return cfromScalar(v); }

	/**
	 * Creates a white color producer.
	 *
	 * @return a producer yielding RGB(1.0, 1.0, 1.0)
	 */
	default CollectionProducer white() { return rgb(1.0, 1.0, 1.0); }

	/**
	 * Creates a black color producer.
	 *
	 * @return a producer yielding RGB(0.0, 0.0, 0.0)
	 */
	default CollectionProducer black() { return rgb(0.0, 0.0, 0.0); }

	/**
	 * Wraps an RGB value as a fixed producer.
	 *
	 * @param value the RGB color to wrap
	 * @return a producer that yields the given RGB value
	 */
	default CollectionProducer value(RGB value) {
		return (CollectionProducer) DefaultTraversableExpressionComputation.fixed(value, (BiFunction) RGB.postprocessor());
	}

	/**
	 * Wraps a PackedCollection value as a fixed producer.
	 *
	 * @param value the PackedCollection to wrap
	 * @return a producer that yields the given value
	 */
	default CollectionProducer value(PackedCollection value) {
		return (CollectionProducer) DefaultTraversableExpressionComputation.fixed(value);
	}

	/**
	 * Creates an RGB color from a scalar producer by broadcasting to all channels.
	 *
	 * @param value producer of the scalar value to broadcast
	 * @return a producer yielding RGB with all channels equal to the scalar
	 */
	default CollectionProducer cfromScalar(Producer<PackedCollection> value) {
		return rgb(value, value, value);
	}

	/**
	 * Creates an RGB color by broadcasting a scalar to all channels.
	 *
	 * @param value the scalar value for all channels
	 * @return a producer yielding RGB with all channels equal to value
	 */
	default CollectionProducer cfromScalar(double value) {
		return cfromScalar(c(value));
	}

	// TODO(review): with da/db > 0 this factor grows (not falls off) with distance; confirm intended.
	/**
	 * Calculates a distance-based scaling factor for light attenuation.
	 *
	 * <p>Implements the scaling formula: {@code color * (da*d^2 + db*d + dc)}
	 * where d is the distance (sqrt of distanceSq). Depending on the sign and
	 * magnitude of the coefficients, the resulting factor may increase or
	 * decrease as distance grows.</p>
	 *
	 * <p>Common configurations:</p>
	 * <ul>
	 *   <li>{@code (0, 0, 1)}: Constant intensity (no attenuation)</li>
	 * </ul>
	 *
	 * @param da coefficient for quadratic (d^2) term
	 * @param db coefficient for linear (d) term
	 * @param dc constant term
	 * @param color the light color to attenuate
	 * @param distanceSq the squared distance from the light source
	 * @return a producer yielding the attenuated color
	 */
	default Producer<PackedCollection> attenuation(double da, double db, double dc,
									  Producer<PackedCollection> color, Producer<PackedCollection> distanceSq) {
		return multiply(color, multiply(c(da), distanceSq)
				.add(c(db).multiply(pow(distanceSq, c(0.5))))
				.add(c(dc)));
	}


	/**
	 * Returns a singleton instance of RGBFeatures.
	 *
	 * <p>Use this when you need access to RGBFeatures methods without
	 * implementing the interface.</p>
	 *
	 * @return a shared RGBFeatures instance
	 */
	static RGBFeatures getInstance() { return new RGBFeatures() {}; }
}
