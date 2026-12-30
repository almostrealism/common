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

import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.color.RGBFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;

/**
 * Tests for image processing operations.
 */
public class ImageTests extends TestSuiteBase implements RGBFeatures {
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
		// TODO(review): values match with or without the optimize step in saveImage; assert on kernel count/size too
		int height = 4;
		int width = 8;
		int size = height * width * 3;

		CollectionProducer peak = integers(0, size).reshape(size).max();
		CollectionProducer image = integers(0, size).multiply(c(1.0).divide(peak))
				.reshape(height, width, 3);

		File file = new File("results/normalized-by-peak.png");
		file.getParentFile().mkdirs();
		saveRgb(file, "png", image).get().run();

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
}
