/*
 * Copyright 2026 Michael Murray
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

package org.almostrealism.layers.test;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.model.Block;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.CompilationMeasurement;
import org.almostrealism.util.CompilationMeasurementFeatures;
import org.almostrealism.util.MemoryPeakSampler;
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

/**
 * Tests the spatio-temporal patch embedding of {@code ConvolutionLayerFeatures} and the
 * rearrangement that inverts it: token order, the projection against a host reference, the
 * round trip through both, determinism and a measurement at the size of a video diffusion
 * transformer's input.
 */
public class PatchEmbedding3dTest extends TestSuiteBase implements CompilationMeasurementFeatures {

	/** Tolerance for floating-point comparisons. */
	private static final double TOLERANCE = 1e-4;

	/**
	 * Compiles a block into a model of its input shape and runs it once.
	 *
	 * @param block the block
	 * @param input the input
	 * @return the output
	 */
	PackedCollection run(Block block, PackedCollection input) {
		Model model = new Model(block.getInputShape());
		model.add(block);
		CompiledModel compiled = model.compile(false);
		return compiled.forward(input);
	}

	/**
	 * With a single 1×1×1 filter of weight 1 per channel the embedding is a pure rearrangement:
	 * a 1-channel volume of 2 frames of 2×2 holding 0..7 becomes 8 tokens of one feature, in
	 * the same depth-major order, and a 2-channel volume becomes tokens whose features are
	 * the channels of each position.
	 */
	@Test(timeout = 120000)
	public void tokenOrder() {
		PackedCollection input = integers(0, 16).evaluate().reshape(shape(1, 2, 2, 2, 2));
		PackedCollection filters = pack(1, 0, 0, 1).reshape(shape(2, 2, 1, 1, 1));

		Block embed = patchEmbedding3d(input.getShape(), filters, null);
		assertTrue("shape", shape(1, 8, 2).equalsIgnoreAxis(embed.getOutputShape()));

		double[] out = run(embed, input).toArray();
		for (int token = 0; token < 8; token++) {
			assertEquals("token " + token + " channel 0", token, out[token * 2], TOLERANCE);
			assertEquals("token " + token + " channel 1", 8 + token, out[token * 2 + 1], TOLERANCE);
		}
	}

	/**
	 * A 1×2×2 patch embedding of a 3-channel volume matches a host-side projection of each
	 * patch, flattened channel-major, onto each filter.
	 */
	@Test(timeout = 300000)
	public void projectionMatchesReference() {
		TraversalPolicy inputShape = shape(1, 3, 2, 4, 4);
		PackedCollection input = new PackedCollection(inputShape).randnFill();
		PackedCollection filters = new PackedCollection(shape(5, 3, 1, 2, 2)).randnFill();
		PackedCollection bias = new PackedCollection(shape(5)).randnFill();

		Block embed = patchEmbedding3d(inputShape, filters, bias);
		assertTrue("shape", shape(1, 8, 5).equalsIgnoreAxis(embed.getOutputShape()));
		double[] out = run(embed, input).toArray();

		double[] x = input.toArray();
		double[] w = filters.toArray();
		double[] b = bias.toArray();
		int token = 0;
		for (int t = 0; t < 2; t++) {
			for (int py = 0; py < 2; py++) {
				for (int px = 0; px < 2; px++) {
					for (int f = 0; f < 5; f++) {
						double sum = b[f];
						for (int c = 0; c < 3; c++) {
							for (int j = 0; j < 2; j++) {
								for (int l = 0; l < 2; l++) {
									sum += x[((c * 2 + t) * 4 + py * 2 + j) * 4 + px * 2 + l]
											* w[((f * 3 + c) * 2 + j) * 2 + l];
								}
							}
						}

						assertEquals("token " + token + " feature " + f, sum, out[token * 5 + f], TOLERANCE);
					}
					token++;
				}
			}
		}
	}

	/**
	 * Embedding with the filters that copy each patch element into its channel-last position
	 * and then un-embedding gives back the original volume exactly.
	 */
	@Test(timeout = 300000)
	public void roundTrip() {
		int channels = 2;
		int[] patch = { 2, 2, 2 };
		int[] grid = { 2, 2, 3 };
		TraversalPolicy inputShape = shape(1, channels, grid[0] * patch[0], grid[1] * patch[1], grid[2] * patch[2]);
		PackedCollection input = new PackedCollection(inputShape).randnFill();

		int features = channels * patch[0] * patch[1] * patch[2];
		// Row f of the identity, read as (pD, pH, pW, channels), permuted to the filter layout
		PackedCollection filters = identity(features)
				.reshape(features, patch[0], patch[1], patch[2], channels)
				.permute(0, 4, 1, 2, 3).evaluate()
				.reshape(shape(features, channels, patch[0], patch[1], patch[2]));
		PackedCollection tokens = run(patchEmbedding3d(inputShape, filters, null), input);

		Block unembed = patchUnembedding3d(1, channels, grid, patch);
		assertTrue("shape", inputShape.equalsIgnoreAxis(unembed.getOutputShape()));
		double[] restored = run(unembed, tokens.reshape(unembed.getInputShape())).toArray();

		double[] original = input.toArray();
		for (int i = 0; i < original.length; i++) {
			assertEquals("element " + i, original[i], restored[i], TOLERANCE);
		}
	}

	/**
	 * Running the same compiled embedding twice gives identical output.
	 */
	@Test(timeout = 120000)
	public void deterministic() {
		TraversalPolicy inputShape = shape(1, 2, 2, 4, 4);
		PackedCollection input = new PackedCollection(inputShape).randnFill();
		PackedCollection filters = new PackedCollection(shape(4, 2, 1, 2, 2)).randnFill();

		Model model = new Model(inputShape);
		model.add(patchEmbedding3d(inputShape, filters, null));
		CompiledModel compiled = model.compile(false);

		double[] first = compiled.forward(input).toArray();
		double[] second = compiled.forward(input).toArray();
		for (int i = 0; i < first.length; i++) {
			assertEquals(first[i], second[i], 0.0);
		}
	}

	/**
	 * Records compile time, kernel count and peak device memory of a 1×2×2 patch embedding of
	 * 16 latent channels into 3072 features over 6 latent frames of 32×32 (1536 tokens), and of
	 * the inverse rearrangement of those tokens' 64-element patch vectors.
	 */
	@Test(timeout = 1800000)
	@TestDepth(2)
	public void measureRealisticSize() {
		TraversalPolicy inputShape = shape(1, 16, 6, 32, 32);
		PackedCollection input = new PackedCollection(inputShape).randnFill();
		PackedCollection filters = new PackedCollection(shape(3072, 16, 1, 2, 2)).randnFill();

		try (MemoryPeakSampler sampler = new MemoryPeakSampler().start()) {
			CompilationMeasurement embed = measureCompilation("patchEmbedding3d 16x6x32x32 -> 1536x3072", () ->
					run(patchEmbedding3d(inputShape, filters, null), input));
			log(embed.summary());
			log("peakTrackedMB=" + sampler.getPeakTracked() / MemoryPeakSampler.MB);
			assertTrue("shape", shape(1, 1536, 3072).equalsIgnoreAxis(embed.getOutput().getShape()));
		}

		Block unembed = patchUnembedding3d(1, 16, new int[] { 6, 16, 16 }, new int[] { 1, 2, 2 });
		PackedCollection tokens = new PackedCollection(unembed.getInputShape()).randnFill();
		try (MemoryPeakSampler sampler = new MemoryPeakSampler().start()) {
			CompilationMeasurement restore = measureCompilation("patchUnembedding3d 1536x64 -> 16x6x32x32", () ->
					run(unembed, tokens));
			log(restore.summary());
			log("peakTrackedMB=" + sampler.getPeakTracked() / MemoryPeakSampler.MB);
		}
	}
}
