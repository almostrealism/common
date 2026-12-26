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

package org.almostrealism.ml;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.model.Block;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.model.SequentialBlock;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Random;

/**
 * Tests that a U-Net can be built for a map whose height or width its downsampling does not
 * divide. A strided convolution rounds an odd size up on the way down, and
 * {@link DiffusionFeatures#upsample(TraversalPolicy, int, int, PackedCollection, PackedCollection)}
 * ends each level of the decoder at the size of the encoder map it joins on the way up.
 */
public class UNetOddResolutionTest extends TestSuiteBase implements DiffusionFeatures {

	/** Channels at every level of the test U-Net. */
	private static final int CHANNELS = 2;

	/** Tolerance of values that are copies of one another. */
	private static final double TOLERANCE = 1e-5;

	/**
	 * Tolerance, relative to the largest magnitude of an output map, of outputs computed along
	 * different paths. A batched convolution may sum its products in another order than a
	 * single-entry one, and the U-Net's activations reach magnitudes in the tens of thousands, where
	 * one FP32 ulp is about 2e-3, far above {@link #TOLERANCE}. Smaller outputs come from
	 * cancellation between such activations and inherit their absolute rounding error, so the bound
	 * scales with the map's largest value rather than with each value. A batching defect that mixed
	 * or misplaced entries would differ by the order of the values themselves.
	 */
	private static final double RELATIVE_TOLERANCE = 1e-5;

	/**
	 * {@link #timesteps} gives each timestep the sines and cosines of its products with frequencies
	 * that fall geometrically from one, the cosines first when flipped, scaled before the sinusoids
	 * are taken, and padded with a zero to an odd width.
	 */
	@Test(timeout = 60000)
	public void timestepEmbedding() {
		assertTimestepEmbedding(8, true, 1.0, 1.0);
		assertTimestepEmbedding(8, false, 0.0, 2.0);
		assertTimestepEmbedding(9, true, 1.0, 0.5);
	}

	/**
	 * Checks the embeddings {@link #timesteps} gives two timesteps against the formula.
	 *
	 * @param width the embedding width
	 * @param flip  whether the cosines come first
	 * @param shift the shift of the frequency spacing
	 * @param scale the scale of the sinusoids' arguments
	 */
	private void assertTimestepEmbedding(int width, boolean flip, double shift, double scale) {
		double[] times = { 3.0, 0.25 };
		int half = width / 2;
		PackedCollection t = new PackedCollection(shape(times.length)).fill(3.0, 0.25);
		CollectionProducer embedding = c(timesteps(width, flip, shift, scale, 10000).getResultant(cp(t)));
		Assert.assertEquals(times.length, embedding.getShape().length(0));
		Assert.assertEquals(width, embedding.getShape().length(1));

		double[] actual = embedding.evaluate().toArray();
		for (int n = 0; n < times.length; n++) {
			for (int i = 0; i < half; i++) {
				double argument = scale * times[n] * Math.exp(-Math.log(10000) * i / (half - shift));
				double first = flip ? Math.cos(argument) : Math.sin(argument);
				double second = flip ? Math.sin(argument) : Math.cos(argument);
				Assert.assertEquals("timestep " + n + " entry " + i, first, actual[n * width + i], 1e-5);
				Assert.assertEquals("timestep " + n + " entry " + (half + i), second,
						actual[n * width + half + i], 1e-5);
			}

			if (width > 2 * half) {
				Assert.assertEquals("timestep " + n + " padding", 0.0, actual[n * width + width - 1], 0.0);
			}
		}
	}

	/**
	 * With a convolution that passes every pixel through, the stage gives the nearest-neighbour
	 * resize to the target size, output position {@code i} reading input position
	 * {@code floor(i * in / out)}, for each combination of an odd and an even height and width.
	 */
	@Test(timeout = 240000)
	public void upsampleIsNearestResizeToTargetSize() {
		int height = 13;
		int width = 5;
		TraversalPolicy inputShape = shape(2, CHANNELS, height, width);
		PackedCollection input = new PackedCollection(inputShape).randnFill(new Random(5));
		PackedCollection weight = new PackedCollection(shape(CHANNELS, CHANNELS, 3, 3));
		for (int c = 0; c < CHANNELS; c++) weight.setValueAt(1.0, c, c, 1, 1);

		for (int outHeight : new int[] { 25, 26 }) {
			for (int outWidth : new int[] { 9, 10 }) {
				Block stage = upsample(inputShape, outHeight, outWidth,
						weight, new PackedCollection(shape(CHANNELS)));
				PackedCollection output = run(stage, input);
				Assert.assertEquals(2 * CHANNELS * outHeight * outWidth, output.getShape().getTotalSize());

				PackedCollection map = output.reshape(shape(2, CHANNELS, outHeight, outWidth));
				for (int b = 0; b < 2; b++) {
					for (int c = 0; c < CHANNELS; c++) {
						for (int i = 0; i < outHeight; i++) {
							for (int j = 0; j < outWidth; j++) {
								Assert.assertEquals(
										input.valueAt(b, c, i * height / outHeight, j * width / outWidth),
										map.valueAt(b, c, i, j), TOLERANCE);
							}
						}
					}
				}
			}
		}
	}

	/**
	 * The backward pass of the stage is the adjoint of its forward pass, which is linear without a
	 * bias: the product of an output with an output gradient equals the product of the input with
	 * the input gradient.
	 */
	@Test(timeout = 240000)
	public void upsampleBackwardIsAdjointOfForward() {
		TraversalPolicy inputShape = shape(2, CHANNELS, 4, 3);
		Random random = new Random(7);
		PackedCollection input = new PackedCollection(inputShape).randnFill(random);
		PackedCollection gradient = new PackedCollection(shape(2, 3, 7, 5)).randnFill(random);
		Block stage = upsample(inputShape, 7, 5, new PackedCollection(shape(3, CHANNELS, 3, 3)).randnFill(random),
				new PackedCollection(shape(3)));

		Model model = new Model(inputShape);
		model.add(stage);
		try (CompiledModel compiled = model.compile(true, true)) {
			double forward = dot(compiled.forward(input).toArray(), gradient.toArray());
			double backward = dot(input.toArray(), compiled.backward(gradient).toArray());
			Assert.assertEquals(forward, backward, 1e-4 * Math.max(1.0, Math.abs(forward)));
			Assert.assertTrue("the output is trivially zero", Math.abs(forward) > 1e-3);
		}
	}

	/** A target size that is neither double the input's nor one less is rejected, naming both sizes. */
	@Test(timeout = 60000)
	public void otherTargetSizesAreRejected() {
		TraversalPolicy inputShape = shape(1, CHANNELS, 13, 4);
		PackedCollection weight = new PackedCollection(shape(CHANNELS, CHANNELS, 3, 3));
		PackedCollection bias = new PackedCollection(shape(CHANNELS));

		for (int[] size : new int[][] { { 24, 8 }, { 27, 8 }, { 26, 6 }, { 26, 9 } }) {
			try {
				upsample(inputShape, size[0], size[1], weight, bias);
				Assert.fail(size[0] + "x" + size[1] + " should be rejected");
			} catch (IllegalArgumentException e) {
				Assert.assertTrue(e.getMessage(), e.getMessage().contains("13x4"));
				Assert.assertTrue(e.getMessage(), e.getMessage().contains(size[0] + "x" + size[1]));
			}
		}
	}

	/**
	 * A U-Net with three downsamplings over a map of height 102 and width 10, neither of which 8
	 * divides, has the resolutions 102x10, 51x5, 26x3 and 13x2, the same on the way up as on the
	 * way down, and returns a map of the input's size. Run over a batch of two, it gives each entry
	 * the output that entry has alone.
	 */
	@Test(timeout = 400000)
	public void unetKeepsHeightItsDownsamplingDoesNotDivide() {
		int[][] expected = { { 102, 10 }, { 51, 5 }, { 26, 3 }, { 13, 2 }, { 26, 3 }, { 51, 5 }, { 102, 10 } };
		TraversalPolicy single = shape(1, CHANNELS, 102, 10);
		TraversalPolicy pair = shape(2, CHANNELS, 102, 10);
		PackedCollection input = new PackedCollection(pair).randnFill(new Random(11));

		List<int[]> resolutions = new ArrayList<>();
		double[] together = run(unet(pair, 3, resolutions), input).toArray();
		Assert.assertArrayEquals(expected, resolutions.toArray(new int[0][]));
		Assert.assertEquals(pair.getTotalSize(), together.length);

		int size = single.getTotalSize();
		for (int entry = 0; entry < 2; entry++) {
			PackedCollection alone = new PackedCollection(single);
			alone.setFrom(0, input, entry * size, size);
			double[] output = run(unet(single, 3, new ArrayList<>()), alone).toArray();
			double largest = 1.0;
			for (double value : output) largest = Math.max(largest, Math.abs(value));
			for (int i = 0; i < size; i++) {
				Assert.assertEquals("entry " + entry + " value " + i,
						output[i], together[entry * size + i], RELATIVE_TOLERANCE * largest);
			}
		}
	}

	/**
	 * Builds a small U-Net: at each level a strided 3x3 convolution on the way down, and on the way
	 * up an upsampling to the size of the encoder map of that level, which is then joined along the
	 * channels and mixed by a convolution. The weights are the same on every call.
	 *
	 * @param inputShape  the shape of the input map
	 * @param levels      the number of downsamplings
	 * @param resolutions receives the height and width after the input and after every level
	 * @return the U-Net
	 */
	private Block unet(TraversalPolicy inputShape, int levels, List<int[]> resolutions) {
		Random random = new Random(3);
		SequentialBlock main = new SequentialBlock(inputShape);
		appendResolution(resolutions, main);

		Deque<Block> skips = new ArrayDeque<>();
		for (int i = 0; i < levels; i++) {
			skips.push(main.branch());
			main.add(convolution2d(main.getOutputShape(), weight(CHANNELS, random), bias(random), 2, 1));
			appendResolution(resolutions, main);
		}

		while (!skips.isEmpty()) {
			Block skip = skips.pop();
			main.add(upsample(main.getOutputShape(), skip.getOutputShape().length(2), skip.getOutputShape().length(3),
					weight(CHANNELS, random), bias(random)));
			appendResolution(resolutions, main);
			main.add(concat(1, skip));
			main.add(convolution2d(main.getOutputShape(), weight(2 * CHANNELS, random), bias(random), 1, 1));
		}

		return main;
	}

	/**
	 * Adds the height and width a block ends with.
	 *
	 * @param resolutions the list to add to
	 * @param block       the block
	 */
	private void appendResolution(List<int[]> resolutions, Block block) {
		TraversalPolicy shape = block.getOutputShape();
		resolutions.add(new int[] { shape.length(2), shape.length(3) });
	}

	/**
	 * A random 3x3 convolution weight.
	 *
	 * @param inputChannels the channels the convolution takes
	 * @param random        the source of the values
	 * @return the weight
	 */
	private PackedCollection weight(int inputChannels, Random random) {
		return new PackedCollection(shape(CHANNELS, inputChannels, 3, 3)).randnFill(random);
	}

	/**
	 * A random convolution bias.
	 *
	 * @param random the source of the values
	 * @return the bias
	 */
	private PackedCollection bias(Random random) {
		return new PackedCollection(shape(CHANNELS)).randnFill(random);
	}

	/**
	 * Compiles a block and runs it forward once.
	 *
	 * @param block the block
	 * @param input the input
	 * @return the output
	 */
	private PackedCollection run(Block block, PackedCollection input) {
		Model model = new Model(block.getInputShape());
		model.add(block);
		return model.compile(false).forward(input);
	}

	/**
	 * The sum of the products of two arrays' values.
	 *
	 * @param a one array
	 * @param b the other, of the same length
	 * @return the sum
	 */
	private double dot(double[] a, double[] b) {
		Assert.assertEquals(a.length, b.length);
		double sum = 0.0;
		for (int i = 0; i < a.length; i++) sum += a[i] * b[i];
		return sum;
	}
}
