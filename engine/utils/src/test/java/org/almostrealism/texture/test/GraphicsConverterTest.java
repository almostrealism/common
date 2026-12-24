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

package org.almostrealism.texture.test;

import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.color.RGB;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.texture.GraphicsConverter;
import org.junit.Assert;
import org.junit.Test;

import java.awt.Color;
import java.awt.Image;
import java.awt.image.BufferedImage;
import java.awt.image.PixelGrabber;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Tests for {@link GraphicsConverter}, the bridge between Almost Realism color types
 * and AWT graphics. Covers color conversion, pixel extraction, image loading into
 * {@link PackedCollection}, histogramming, and round-tripping back to AWT images.
 */
public class GraphicsConverterTest extends TextureTestBase {
	/**
	 * Numerical tolerance for floating-point comparisons. {@link RGB} and
	 * {@link PackedCollection} values are stored at the hardware precision, so under
	 * FP32 a channel such as {@code 128 / 255} carries up to half a unit of rounding
	 * in the last place; the tolerance is therefore never tighter than the strict
	 * machine epsilon of that precision.
	 */
	private static final double TOL =
			Math.max(1e-9, Hardware.getLocalHardware().getPrecision().epsilon(true));

	/**
	 * Writes a known 2x2 image (red, green, blue, white) to a temporary PNG file.
	 *
	 * @return the temporary file containing the image
	 * @throws IOException if the file cannot be written
	 */
	private File writeSampleImage() throws IOException {
		BufferedImage image = new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB);
		image.setRGB(0, 0, 0xFF0000);
		image.setRGB(1, 0, 0x00FF00);
		image.setRGB(0, 1, 0x0000FF);
		image.setRGB(1, 1, 0xFFFFFF);
		return writePng(image);
	}

	/**
	 * Verifies AWT {@link Color} to {@link RGB} conversion scales each 0-255 channel
	 * into [0, 1].
	 */
	@Test(timeout = 30000)
	public void convertColorToRgb() {
		RGB red = GraphicsConverter.convertToRGB(new Color(255, 0, 0));
		Assert.assertEquals(1.0, red.getRed(), TOL);
		Assert.assertEquals(0.0, red.getGreen(), TOL);
		Assert.assertEquals(0.0, red.getBlue(), TOL);

		RGB gray = GraphicsConverter.convertToRGB(new Color(128, 64, 32));
		Assert.assertEquals(128 / 255d, gray.getRed(), TOL);
		Assert.assertEquals(64 / 255d, gray.getGreen(), TOL);
		Assert.assertEquals(32 / 255d, gray.getBlue(), TOL);
	}

	/**
	 * Verifies {@link RGB} to AWT {@link Color} conversion clamps the magnitude of
	 * each channel to [0, 1] (taking absolute value and capping at 1.0).
	 */
	@Test(timeout = 30000)
	public void convertRgbToAwtColorClamps() {
		Color color = GraphicsConverter.convertToAWTColor(new RGB(2.0, -0.5, 0.25));
		Assert.assertEquals(255, color.getRed());
		Assert.assertEquals((int) (0.5f * 255 + 0.5f), color.getGreen());
		Assert.assertEquals((int) (0.25f * 255 + 0.5f), color.getBlue());
	}

	/**
	 * Verifies 32-bit extraction writes width/height into the first two slots and
	 * the packed pixel colors thereafter.
	 */
	@Test(timeout = 30000)
	public void extract32BitImageHeaderAndPixels() {
		BufferedImage image = new BufferedImage(2, 1, BufferedImage.TYPE_INT_RGB);
		image.setRGB(0, 0, 0xFF0000);
		image.setRGB(1, 0, 0x00FF00);

		int[] rgb = GraphicsConverter.extract32BitImage(image);
		Assert.assertEquals(4, rgb.length);
		Assert.assertEquals(2, rgb[0]);
		Assert.assertEquals(1, rgb[1]);
		Assert.assertEquals(0xFF0000, rgb[2] & 0xFFFFFF);
		Assert.assertEquals(0x00FF00, rgb[3] & 0xFFFFFF);
	}

	/**
	 * Verifies 8-bit extraction encodes dimensions as big-endian headers and packs
	 * each pixel into a 6-bit (2 bits per channel) value.
	 */
	@Test(timeout = 30000)
	public void extract8BitImageHeaderAndPixels() {
		BufferedImage image = new BufferedImage(2, 1, BufferedImage.TYPE_INT_RGB);
		image.setRGB(0, 0, 0xFF0000);
		image.setRGB(1, 0, 0x00FF00);

		byte[] rgb = GraphicsConverter.extract8BitImage(image);
		Assert.assertEquals(10, rgb.length);

		int width = (rgb[0] << 24) | (rgb[1] << 16) | (rgb[2] << 8) | (rgb[3] & 0xFF);
		int height = (rgb[4] << 24) | (rgb[5] << 16) | (rgb[6] << 8) | (rgb[7] & 0xFF);
		Assert.assertEquals(2, width);
		Assert.assertEquals(1, height);

		// each channel keeps its top two bits: red 255 fills the rr field, green 255 the gg field
		Assert.assertEquals((255 >> 6) << 4, rgb[8] & 0xFF);
		Assert.assertEquals((255 >> 6) << 2, rgb[9] & 0xFF);
	}

	/**
	 * Verifies 8-bit extraction quantizes each channel to its two most significant
	 * bits before packing, so the three 2-bit fields {@code rr gg bb} never overlap.
	 * Each pixel below sets a single quantization level in a single channel; its
	 * encoding must be exactly that level in that channel's field, and a bright red
	 * of {@code 192} must not collapse onto the encoding of black.
	 */
	@Test(timeout = 30000)
	public void extract8BitImageKeepsChannelFieldsSeparate() {
		int[] pixels = {
				0x000000, 0xC00000, 0x00C000, 0x0000C0,
				0x404040, 0x808080, 0xFFFFFF, 0x3F3F3F
		};
		int[] expected = {
				0b000000, 0b110000, 0b001100, 0b000011,
				0b010101, 0b101010, 0b111111, 0b000000
		};

		BufferedImage image = new BufferedImage(pixels.length, 1, BufferedImage.TYPE_INT_RGB);
		for (int i = 0; i < pixels.length; i++) {
			image.setRGB(i, 0, pixels[i]);
		}

		byte[] rgb = GraphicsConverter.extract8BitImage(image);
		Assert.assertEquals(8 + pixels.length, rgb.length);

		for (int i = 0; i < pixels.length; i++) {
			Assert.assertEquals("Encoding of pixel 0x" + Integer.toHexString(pixels[i]),
					expected[i], rgb[8 + i] & 0xFF);
		}
	}

	/**
	 * Verifies a flat packed-ARGB array is unpacked into a column-major 2D RGB array.
	 */
	@Test(timeout = 30000)
	public void convertFlatArrayToRgbArray() {
		int[] pixels = new int[] {0xFF0000, 0x00FF00, 0x0000FF, 0xFFFFFF};
		RGB[][] rgb = GraphicsConverter.convertToRGBArray(pixels, 0, 0, 0, 2, 2, 2);

		Assert.assertEquals(1.0, rgb[0][0].getRed(), TOL);
		Assert.assertEquals(1.0, rgb[1][0].getGreen(), TOL);
		Assert.assertEquals(1.0, rgb[0][1].getBlue(), TOL);
		Assert.assertEquals(1.0, rgb[1][1].getRed(), TOL);
		Assert.assertEquals(1.0, rgb[1][1].getGreen(), TOL);
		Assert.assertEquals(1.0, rgb[1][1].getBlue(), TOL);
	}

	/**
	 * Verifies channels-last loading produces shape [height, width, 3] with each
	 * pixel's channels in [0, 1].
	 */
	@Test(timeout = 30000)
	public void loadRgbChannelsLast() throws IOException {
		PackedCollection image = GraphicsConverter.loadRgb(writeSampleImage());

		Assert.assertEquals(2, image.getShape().length(0));
		Assert.assertEquals(2, image.getShape().length(1));
		Assert.assertEquals(3, image.getShape().length(2));

		Assert.assertEquals(1.0, image.valueAt(0, 0, 0), TOL);
		Assert.assertEquals(0.0, image.valueAt(0, 0, 1), TOL);
		Assert.assertEquals(1.0, image.valueAt(0, 1, 1), TOL);
		Assert.assertEquals(1.0, image.valueAt(1, 0, 2), TOL);
	}

	/**
	 * Verifies channels-first loading produces shape [3, height, width] with the
	 * same per-pixel values addressed as [channel, row, col].
	 */
	@Test(timeout = 30000)
	public void loadChannelsFirst() throws IOException {
		PackedCollection image = GraphicsConverter.loadChannels(writeSampleImage());

		Assert.assertEquals(3, image.getShape().length(0));
		Assert.assertEquals(2, image.getShape().length(1));
		Assert.assertEquals(2, image.getShape().length(2));

		Assert.assertEquals(1.0, image.valueAt(0, 0, 0), TOL);
		Assert.assertEquals(1.0, image.valueAt(1, 0, 1), TOL);
		Assert.assertEquals(1.0, image.valueAt(2, 1, 0), TOL);
	}

	/**
	 * Verifies grayscale loading averages the three channels per pixel.
	 */
	@Test(timeout = 30000)
	public void loadGrayscaleAveragesChannels() throws IOException {
		PackedCollection image = GraphicsConverter.loadGrayscale(writeSampleImage());

		Assert.assertEquals(2, image.getShape().length(0));
		Assert.assertEquals(2, image.getShape().length(1));
		Assert.assertEquals(1, image.getShape().length(2));

		Assert.assertEquals(1 / 3d, image.valueAt(0, 0, 0), TOL);
		Assert.assertEquals(1.0, image.valueAt(1, 1, 0), TOL);
	}

	/**
	 * Verifies loading into a destination of the wrong dimensionality is rejected.
	 */
	@Test(timeout = 30000)
	public void loadRgbRejectsWrongDimensions() {
		BufferedImage image = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB);
		PackedCollection twoDimensional = new PackedCollection(2, 2);

		boolean threw = false;
		try {
			GraphicsConverter.loadRgb(twoDimensional, image, 0, 0, 1, 1, false);
		} catch (IllegalArgumentException e) {
			threw = true;
		}
		Assert.assertTrue(threw);
	}

	/**
	 * Verifies grayscale loading into a destination of the wrong dimensionality is
	 * rejected.
	 */
	@Test(timeout = 30000)
	public void loadGrayscaleRejectsWrongDimensions() {
		BufferedImage image = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB);
		PackedCollection twoDimensional = new PackedCollection(2, 2);

		boolean threw = false;
		try {
			GraphicsConverter.loadGrayscale(twoDimensional, image, 0, 0, 1, 1);
		} catch (IllegalArgumentException e) {
			threw = true;
		}
		Assert.assertTrue(threw);
	}

	/**
	 * Verifies the luminance histogram bins every pixel of a solid-white image into
	 * the top bucket.
	 */
	@Test(timeout = 30000)
	public void histogramBinsByLuminance() {
		BufferedImage image = new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB);
		for (int x = 0; x < 2; x++) {
			for (int y = 0; y < 2; y++) {
				image.setRGB(x, y, 0xFFFFFF);
			}
		}

		double[] histogram = GraphicsConverter.histogram(image, 0, 0, 2, 2, 4);
		Assert.assertEquals(0.0, histogram[0], TOL);
		Assert.assertEquals(0.0, histogram[1], TOL);
		Assert.assertEquals(0.0, histogram[2], TOL);
		Assert.assertEquals(4.0, histogram[3], TOL);
	}

	/**
	 * Verifies converting a channels-last {@link PackedCollection} back to an AWT
	 * {@link BufferedImage} reproduces the original pixel colors.
	 */
	@Test(timeout = 30000)
	public void packedCollectionRoundTripsToAwtImage() throws IOException {
		PackedCollection image = GraphicsConverter.loadRgb(writeSampleImage());
		BufferedImage out = GraphicsConverter.convertToAWTImage(image, false);

		Assert.assertEquals(2, out.getWidth());
		Assert.assertEquals(2, out.getHeight());
		Assert.assertEquals(0xFF0000, out.getRGB(0, 0) & 0xFFFFFF);
		Assert.assertEquals(0x00FF00, out.getRGB(1, 0) & 0xFFFFFF);
		Assert.assertEquals(0x0000FF, out.getRGB(0, 1) & 0xFFFFFF);
		Assert.assertEquals(0xFFFFFF, out.getRGB(1, 1) & 0xFFFFFF);
	}

	/**
	 * Verifies converting a channels-first {@link PackedCollection} back to an AWT
	 * {@link BufferedImage} reproduces the original pixel colors.
	 */
	@Test(timeout = 30000)
	public void channelsFirstRoundTripsToAwtImage() throws IOException {
		PackedCollection image = GraphicsConverter.loadChannels(writeSampleImage());
		BufferedImage out = GraphicsConverter.convertToAWTImage(image, true);

		Assert.assertEquals(0xFF0000, out.getRGB(0, 0) & 0xFFFFFF);
		Assert.assertEquals(0xFFFFFF, out.getRGB(1, 1) & 0xFFFFFF);
	}

	/**
	 * Verifies evaluating an array of color producers yields the corresponding RGB
	 * values.
	 */
	@Test(timeout = 30000)
	public void convertEvaluableArrayToRgbArray() {
		RGB color = new RGB(0.25, 0.5, 0.75);
		Evaluable<PackedCollection>[][] image = new Evaluable[1][1];
		image[0][0] = args -> color;

		RGB[][] result = GraphicsConverter.convertToRGBArray(image);
		Assert.assertEquals(0.25, result[0][0].getRed(), TOL);
		Assert.assertEquals(0.5, result[0][0].getGreen(), TOL);
		Assert.assertEquals(0.75, result[0][0].getBlue(), TOL);
	}

	/**
	 * Grabs the ARGB pixels of an AWT {@link Image} produced from an in-memory
	 * source, so the packed output of the array-based image converters can be
	 * inspected pixel by pixel.
	 *
	 * @param image  the image to read
	 * @param width  the image width in pixels
	 * @param height the image height in pixels
	 * @return the {@code width * height} ARGB pixels in row-major order
	 * @throws InterruptedException if pixel grabbing is interrupted
	 */
	private static int[] grabPixels(Image image, int width, int height) throws InterruptedException {
		int[] pixels = new int[width * height];
		PixelGrabber grabber = new PixelGrabber(image, 0, 0, width, height, pixels, 0, width);
		Assert.assertTrue(grabber.grabPixels());
		return pixels;
	}

	/**
	 * Verifies converting an {@link RGB} array to an AWT {@link Image} packs each
	 * pixel as an opaque ARGB value that reproduces the component colors.
	 */
	@Test(timeout = 30000)
	public void convertRgbArrayToAwtImage() throws InterruptedException {
		RGB[][] image = new RGB[2][1];
		image[0][0] = new RGB(1.0, 0.0, 0.0);
		image[1][0] = new RGB(0.0, 1.0, 0.0);

		int[] pixels = grabPixels(GraphicsConverter.convertToAWTImage(image), 2, 1);

		Assert.assertEquals(0xFF, (pixels[0] >>> 24) & 0xFF);
		Assert.assertEquals(0xFF0000, pixels[0] & 0xFFFFFF);
		Assert.assertEquals(0x00FF00, pixels[1] & 0xFFFFFF);
	}

	/**
	 * Verifies the {@link RGB} array converter clamps each channel's magnitude
	 * into {@code [0, 1]} (absolute value, capped at 1.0) and truncates the scaled
	 * channel toward zero when packing the pixel.
	 */
	@Test(timeout = 30000)
	public void convertRgbArrayToAwtImageClampsAndTruncates() throws InterruptedException {
		RGB[][] image = new RGB[1][1];
		image[0][0] = new RGB(2.0, -0.5, 0.25);

		int[] pixels = grabPixels(GraphicsConverter.convertToAWTImage(image), 1, 1);

		// 2.0 -> clamp to 1.0 -> 255; -0.5 -> abs 0.5 -> (int)(127.5) = 127; 0.25 -> (int)(63.75) = 63
		Assert.assertEquals(0xFF, (pixels[0] >>> 24) & 0xFF);
		Assert.assertEquals(0xFF7F3F, pixels[0] & 0xFFFFFF);
	}

	/**
	 * Verifies the {@link Evaluable} array converter packs each evaluated color
	 * through the same clamp-and-truncate path as the other image converters.
	 */
	@Test(timeout = 30000)
	public void convertEvaluableArrayToAwtImage() throws InterruptedException {
		RGB color = new RGB(2.0, -0.5, 0.25);
		Evaluable<PackedCollection>[][] image = new Evaluable[1][1];
		image[0][0] = args -> color;

		int[] pixels = grabPixels(GraphicsConverter.convertToAWTImage(image, (Producer) null), 1, 1);

		Assert.assertEquals(0xFF, (pixels[0] >>> 24) & 0xFF);
		Assert.assertEquals(0xFF7F3F, pixels[0] & 0xFFFFFF);
	}

	/** Width of the non-square image used by the progress-callback tests. */
	private static final int PROGRESS_WIDTH = 4;

	/** Height of the non-square image used by the progress-callback tests. */
	private static final int PROGRESS_HEIGHT = 3;

	/**
	 * Builds a {@link #PROGRESS_WIDTH} by {@link #PROGRESS_HEIGHT} image, indexed
	 * {@code [column][row]}, in which every pixel has a distinct color.
	 *
	 * @return the image
	 */
	private static RGB[][] progressImage() {
		RGB[][] image = new RGB[PROGRESS_WIDTH][PROGRESS_HEIGHT];
		for (int i = 0; i < PROGRESS_WIDTH; i++) {
			for (int j = 0; j < PROGRESS_HEIGHT; j++) {
				image[i][j] = new RGB(i % 2, j * 0.5, i >= 2 ? 1.0 : 0.0);
			}
		}
		return image;
	}

	/**
	 * Returns the opaque ARGB pixel that the converters produce for pixel
	 * {@code (i, j)} of {@link #progressImage()}.
	 *
	 * @param i the column
	 * @param j the row
	 * @return the expected ARGB value
	 */
	private static int expectedProgressPixel(int i, int j) {
		int red = (i % 2) * 255;
		int green = (int) (j * 0.5 * 255);
		int blue = i >= 2 ? 255 : 0;
		return 0xFF000000 | (red << 16) | (green << 8) | blue;
	}

	/**
	 * Asserts that the partial images passed to a progress callback are full
	 * width, grow by one row per callback, and carry the pixels of the rows
	 * converted so far.
	 *
	 * @param partials the images captured by the callback, in order
	 * @throws InterruptedException if pixel grabbing is interrupted
	 */
	private static void assertProgressImages(List<Image> partials) throws InterruptedException {
		Assert.assertEquals(PROGRESS_HEIGHT, partials.size());

		for (int k = 0; k < partials.size(); k++) {
			PixelGrabber grabber = new PixelGrabber(partials.get(k), 0, 0, -1, -1, true);
			Assert.assertTrue(grabber.grabPixels());

			BufferedImage rendered = new BufferedImage(grabber.getWidth(), grabber.getHeight(),
					BufferedImage.TYPE_INT_ARGB);
			rendered.setRGB(0, 0, grabber.getWidth(), grabber.getHeight(),
					(int[]) grabber.getPixels(), 0, grabber.getWidth());

			Assert.assertEquals("Width after row " + k, PROGRESS_WIDTH, rendered.getWidth());
			Assert.assertEquals("Height after row " + k, k + 1, rendered.getHeight());

			for (int j = 0; j <= k; j++) {
				for (int i = 0; i < PROGRESS_WIDTH; i++) {
					Assert.assertEquals("Pixel (" + i + ", " + j + ") after row " + k,
							expectedProgressPixel(i, j), rendered.getRGB(i, j));
				}
			}
		}
	}

	/**
	 * Creates a progress callback that records every partial image it receives.
	 *
	 * @param partials the list that receives the images
	 * @return the callback producer
	 */
	private static Producer<Object> captureInto(List<Image> partials) {
		return () -> args -> {
			partials.add((Image) args[0]);
			return null;
		};
	}

	/**
	 * Verifies that the {@link RGB} array converter reports each partial image as
	 * full width and one row taller per converted row, rather than with its width
	 * and height swapped.
	 */
	@Test(timeout = 30000)
	public void rgbArrayProgressImagesGrowByRow() throws InterruptedException {
		System.setProperty("java.awt.headless", "true");

		List<Image> partials = new ArrayList<>();
		GraphicsConverter.convertToAWTImage(progressImage(), captureInto(partials));
		assertProgressImages(partials);
	}

	/**
	 * Verifies that the {@link Evaluable} array converter reports each partial
	 * image as full width and one row taller per converted row, rather than with
	 * its width and height swapped.
	 */
	@Test(timeout = 30000)
	public void evaluableArrayProgressImagesGrowByRow() throws InterruptedException {
		System.setProperty("java.awt.headless", "true");

		RGB[][] colors = progressImage();
		Evaluable<PackedCollection>[][] image = new Evaluable[PROGRESS_WIDTH][PROGRESS_HEIGHT];
		for (int i = 0; i < PROGRESS_WIDTH; i++) {
			for (int j = 0; j < PROGRESS_HEIGHT; j++) {
				RGB color = colors[i][j];
				image[i][j] = args -> color;
			}
		}

		List<Image> partials = new ArrayList<>();
		GraphicsConverter.convertToAWTImage(image, captureInto(partials));
		assertProgressImages(partials);
	}
}
