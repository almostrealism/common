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

package org.almostrealism.color.test;

import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.Pair;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.color.RGB;
import org.almostrealism.color.RGBFeatures;
import org.almostrealism.color.RealizableImage;
import org.almostrealism.util.CompilationMeasurement;
import org.almostrealism.util.CompilationMeasurementFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tests for image processing operations.
 */
public class ImageTests extends TestSuiteBase implements RGBFeatures, CompilationMeasurementFeatures {
	/**
	 * Applies a transform to image data.
	 */
	protected CollectionProducer imageTransform(CollectionProducer image) {
		return image.multiply(2).subtract(1.0);
	}

	/**
	 * Applies reverse transform to image data.
	 */
	protected CollectionProducer imageTransformReverse(Producer<PackedCollection> data) {
		return c(data).add(1.0).divide(2);
	}

	/**
	 * Tests noise generation and saving.
	 */
	@Test(timeout = 10000)
	public void noise() throws IOException {
		CollectionProducer data = imageTransformReverse(randn(shape(3, 128, 128)));
		saveChannels("results/noise.png", data).get().run();
	}

	/**
	 * Tests adding noise to an image.
	 */
	@Test(timeout = 10000)
	public void addNoise() throws IOException {
		File img = new File("library/test_image.jpeg");
		if (!img.exists() && skipKnownIssues) return;

		CollectionProducer data =
				imageTransform(channels(img));

		log(data.getShape());
		Producer<PackedCollection> random = randn(data.getShape());
		Assert.assertEquals(data.getShape(), shape(random));

		double level = 0.3;
		data = data.multiply(c(1.0 - level))
				.add(c(level).multiply(random));
		saveChannels("results/noise_add.png", data).get().run();
	}

	/**
	 * Tests that an image normalized by its own peak is saved with the value of every pixel,
	 * the peak being a reduction that every pixel reads. The saved file is read back and each
	 * component compared with the value it was computed from, within the one level
	 * a component may lose when it is truncated to eight bits.
	 */
	@Test(timeout = 60000)
	public void saveImageNormalizedByItsPeak() throws IOException {
		int height = 4;
		int width = 8;
		int size = height * width * 3;

		File file = new File("results/normalized-by-peak.png");
		file.getParentFile().mkdirs();
		saveRgb(file, "png", normalizedByPeak(height, width)).get().run();

		BufferedImage saved = ImageIO.read(file);
		Assert.assertEquals(width, saved.getWidth());
		Assert.assertEquals(height, saved.getHeight());

		for (int j = 0; j < height; j++) {
			for (int i = 0; i < width; i++) {
				int base = (j * width + i) * 3;
				int rgb = saved.getRGB(i, j);
				Assert.assertEquals(base * 255.0 / (size - 1), (rgb >> 16) & 0xFF, 1.0);
				Assert.assertEquals((base + 1) * 255.0 / (size - 1), (rgb >> 8) & 0xFF, 1.0);
				Assert.assertEquals((base + 2) * 255.0 / (size - 1), rgb & 0xFF, 1.0);
			}
		}
	}

	/**
	 * Tests that saving an image normalized by its own peak optimizes the image before compiling
	 * it, so that the peak, a reduction every pixel reads, is computed by a kernel of its own
	 * rather than repeated inside the kernel that computes the pixels. The same graph compiled
	 * without optimization is measured for contrast: it compiles fewer kernels, the largest of
	 * which embeds the reduction.
	 */
	@Test(timeout = 120000)
	public void saveImageIsolatesThePeakReduction() {
		int height = 4;
		int width = 8;
		File file = new File("results/normalized-by-peak-isolated.png");
		file.getParentFile().mkdirs();

		CompilationMeasurement saved = measureCompilation("saveRgb", () -> {
			saveRgb(file, "png", normalizedByPeak(height, width)).get().run();
			return null;
		});
		CompilationMeasurement unoptimized = measureCompilation("unoptimized",
				() -> normalizedByPeak(height, width).evaluateExplicit());
		log(saved.summary());
		log(unoptimized.summary());

		Assert.assertEquals(1, unoptimized.getKernels());
		Assert.assertTrue("saveRgb compiled " + saved.getKernels() + " kernels",
				saved.getKernels() > unoptimized.getKernels());
		Assert.assertTrue("largest saveRgb kernel " + saved.getMaxSourceChars()
						+ " chars, unoptimized kernel " + unoptimized.getMaxSourceChars() + " chars",
				saved.getMaxSourceChars() < unoptimized.getMaxSourceChars());
	}

	/**
	 * Tests that a {@link RealizableImage} compiles its color source once, when it is compiled
	 * itself, and that rendering it repeatedly gives the colors of the source without compiling
	 * anything further.
	 */
	@Test(timeout = 60000)
	public void realizableImageCompilesItsSourceOnce() {
		int width = 4;
		int height = 3;
		int size = width * height * 3;
		CollectionProducer colors = integers(0, size).divide(c((double) size))
				.reshape(shape(width * height, 3)).traverse(1);

		AtomicInteger compilations = new AtomicInteger();
		Producer<PackedCollection> source = () -> {
			compilations.incrementAndGet();
			return colors.get();
		};

		Evaluable<RGB[][]> image = new RealizableImage(source, new Pair(width, height)).get();
		Assert.assertEquals(1, compilations.get());

		for (int n = 0; n < 2; n++) {
			double total = 0.0;
			for (RGB[] column : image.evaluate()) {
				for (RGB pixel : column) total += pixel.getRed() + pixel.getGreen() + pixel.getBlue();
			}

			Assert.assertEquals((size - 1) / 2.0, total, 1e-3);
			Assert.assertEquals(1, compilations.get());
		}
	}

	/**
	 * Tests that a {@link RealizableImage} evaluates its source over the pixel coordinates of
	 * the image: with a source whose red and green components are the coordinate pair it is
	 * given, pixel {@code [i][j]} reads {@code (i, height - 1 - j, 0)}.
	 */
	@Test(timeout = 60000)
	public void realizableImageEvaluatesSourceOverPixelCoordinates() {
		int width = 4;
		int height = 3;
		int size = width * height;

		CollectionProducer source = pad(shape(size, 3), v(shape(size, 2), 0), 0, 0);
		RGB[][] image = new RealizableImage(source, new Pair(width, height)).get().evaluate();

		Assert.assertEquals(width, image.length);
		for (int i = 0; i < width; i++) {
			Assert.assertEquals(height, image[i].length);
			for (int j = 0; j < height; j++) {
				Assert.assertEquals("red of [" + i + "][" + j + "]", i, image[i][j].getRed(), 1e-9);
				Assert.assertEquals("green of [" + i + "][" + j + "]",
						height - 1 - j, image[i][j].getGreen(), 1e-9);
				Assert.assertEquals("blue of [" + i + "][" + j + "]", 0.0, image[i][j].getBlue(), 1e-9);
			}
		}
	}

	/**
	 * Tests that one {@link Evaluable} of a {@link RealizableImage} can be evaluated for one
	 * viewport after another: each image has the coordinates of its own offset, an evaluation
	 * without an offset starts at the origin again, and an earlier image is not overwritten.
	 */
	@Test(timeout = 60000)
	public void realizableImageIsEvaluatedForEachViewportOffset() {
		int width = 3;
		int height = 4;
		int size = width * height;

		CollectionProducer source = pad(shape(size, 3), v(shape(size, 2), 0), 0, 0);
		Evaluable<RGB[][]> image = new RealizableImage(source, new Pair(width, height)).get();

		int[][] offsets = { { 5, 2 }, { 0, 0 }, { 7, 1 } };
		RGB[][][] images = {
				image.evaluate(new Pair(5, 2)), image.evaluate(), image.evaluate(new Pair(7, 1)) };

		for (int v = 0; v < offsets.length; v++) {
			for (int i = 0; i < width; i++) {
				for (int j = 0; j < height; j++) {
					String pixel = "viewport " + v + " [" + i + "][" + j + "]";
					Assert.assertEquals("red of " + pixel,
							offsets[v][0] + i, images[v][i][j].getRed(), 1e-9);
					Assert.assertEquals("green of " + pixel,
							height - 1 - j - offsets[v][1], images[v][i][j].getGreen(), 1e-9);
				}
			}
		}
	}

	/**
	 * Tests that the pixel coordinates a {@link RealizableImage} evaluates its source over hold,
	 * for column {@code i} and row {@code j} of a viewport offset by {@code (x, y)}, the pair
	 * {@code (x + i, height - 1 - j - y)} at position {@code j * width + i}.
	 */
	@Test(timeout = 60000)
	public void pixelCoordinatesFlipTheRows() {
		int x = 2;
		int y = 1;
		int width = 5;
		int height = 3;

		PackedCollection coordinates = pixelCoordinates(x, y, width, height).evaluate();
		Assert.assertEquals(width * height * 2, coordinates.getMemLength());

		for (int j = 0; j < height; j++) {
			for (int i = 0; i < width; i++) {
				int p = j * width + i;
				Assert.assertEquals("column of pixel " + p, x + i, coordinates.toDouble(2 * p), 1e-9);
				Assert.assertEquals("row of pixel " + p, height - 1 - j - y, coordinates.toDouble(2 * p + 1), 1e-9);
			}
		}
	}

	/**
	 * Builds an image of the given dimensions whose components count up from zero and are divided
	 * by their own maximum, so that the values span zero to one and every pixel reads the peak.
	 *
	 * @param height number of rows
	 * @param width  number of columns
	 * @return the (height x width x 3) image
	 */
	protected CollectionProducer normalizedByPeak(int height, int width) {
		int size = height * width * 3;
		CollectionProducer peak = integers(0, size).reshape(size).max();
		return integers(0, size).multiply(c(1.0).divide(peak)).reshape(height, width, 3);
	}
}
