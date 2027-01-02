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

package org.almostrealism.ml;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Evaluable;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.AudioEncoderPrimitivesTest;
import org.almostrealism.dsl.GroupNormPrimitiveTest;
import org.almostrealism.model.Block;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.model.SequentialBlock;
import org.almostrealism.util.GradientRecorder;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.function.BiFunction;
import java.util.function.DoubleSupplier;
import java.util.function.Function;

/**
 * Tests of the latent diffusion U-Net building blocks of {@link UNetFeatures} and
 * {@link DiffusionFeatures}, each compiled on its own and compared with the published formula
 * evaluated in double precision on the host:
 *
 * <ul>
 *   <li>the sinusoidal timestep features, with and without the cosines first</li>
 *   <li>the residual block with the timestep shift, keeping its channels and changing them, and the
 *       gradient it passes to the layers that compute the shift</li>
 *   <li>the strided 3x3 downsampler and the nearest-neighbour upsampler</li>
 *   <li>projected cross-attention to a context with one masked token</li>
 *   <li>the spatial transformer around a self-attention, cross-attention and GELU-gated
 *       feed-forward transformer block</li>
 *   <li>a batch of two, whose entries are computed as they are on their own</li>
 * </ul>
 *
 * <p>The host references follow the descriptions of the modules (PyTorch's {@code GroupNorm},
 * {@code Conv2d}, {@code LayerNorm} and scaled dot-product attention), not the device graph, so
 * a layout or ordering mistake in a block shows up as a mismatch.</p>
 */
public class UNetBlocksTest extends TestSuiteBase implements UNetFeatures {

	/** Agreement required between the single-precision device and the double-precision host. */
	private static final double TOLERANCE = 2e-4;

	/** Epsilon of the group normalizations. */
	private static final double GROUP_NORM_EPSILON = 1e-5;

	/** Epsilon of the LayerNorms of the transformer block. */
	private static final double LAYER_NORM_EPSILON = 1e-5;

	/** The timestep features hold the sines then the cosines, or the cosines first when flipped. */
	@Test(timeout = 120000)
	public void timestepFeaturesMatchTheFormula() {
		PackedCollection timesteps = pack(0.0, 17.0, 999.0).reshape(shape(3, 1));

		for (boolean flip : new boolean[] { true, false }) {
			double[] actual = run(timestepLayer(3, 8, flip, 0.0, 1.0), timesteps);
			assertMatches("timesteps flip=" + flip, expectedTimestepFeatures(timesteps, 8, flip, 0.0, 1.0), actual);
		}
	}

	/**
	 * The scale multiplies the timestep before the frequencies, as the U-Net uses it to embed a
	 * fraction of the training schedule as a step index, and the shift changes the frequency spacing.
	 */
	@Test(timeout = 120000)
	public void timestepFeaturesApplyTheScaleAndFrequencyShift() {
		PackedCollection timesteps = pack(0.0, 0.25, 0.999).reshape(shape(3, 1));
		double[] actual = run(timestepLayer(3, 8, true, 1.0, 1000.0), timesteps);
		double[] expected = expectedTimestepFeatures(timesteps, 8, true, 1.0, 1000.0);
		assertMatches("timesteps scale=1000 shift=1", expected, actual);

		double[] unscaled = run(timestepLayer(3, 8, true, 1.0, 1.0), timesteps);
		Assert.assertNotEquals("the scale must change the features", expected[8], unscaled[8], 1e-3);
	}

	/**
	 * The timestep features of {@link #timesteps(int, boolean, double, double)} as a layer over
	 * {@code [batch, 1]} timesteps, the way a network uses them.
	 *
	 * @param batch the number of timesteps
	 * @param width the feature width
	 * @param flip  whether the cosines come first
	 * @param shift the frequency spacing shift
	 * @param scale the factor applied to the timestep
	 * @return the layer, {@code [batch, 1] -> [batch, width]}
	 */
	private Block timestepLayer(int batch, int width, boolean flip, double shift, double scale) {
		return layer("timesteps", shape(batch, 1), shape(batch, width), timesteps(width, flip, shift, scale));
	}

	/**
	 * Computes the sinusoidal timestep features on the host from their definition: frequency
	 * {@code i} is {@code exp(-ln(10000) * i / (half - shift))} and the argument is
	 * {@code scale * t * frequency}.
	 *
	 * @param timesteps the timesteps, one per batch entry
	 * @param width     the feature width
	 * @param flip      whether the cosines come first
	 * @param shift     the frequency spacing shift
	 * @param scale     the factor applied to the timestep
	 * @return the expected features, {@code [batch, width]} flattened
	 */
	private static double[] expectedTimestepFeatures(PackedCollection timesteps, int width, boolean flip,
													 double shift, double scale) {
		int batch = timesteps.getShape().getTotalSize();
		int half = width / 2;
		double[] expected = new double[batch * width];
		for (int b = 0; b < batch; b++) {
			double t = timesteps.toDouble(b);
			for (int i = 0; i < half; i++) {
				double argument = scale * t * Math.exp(-Math.log(10000) * i / (half - shift));
				expected[b * width + i] = flip ? Math.cos(argument) : Math.sin(argument);
				expected[b * width + half + i] = flip ? Math.sin(argument) : Math.cos(argument);
			}
		}
		return expected;
	}

	/**
	 * Timestep features hold a sine and a cosine per frequency, so a width too narrow for one pair
	 * is rejected when the features of a timestep are built; an odd width is padded with a final zero.
	 */
	@Test(timeout = 60000)
	public void timestepFeaturesRejectAWidthBelowTwo() {
		PackedCollection timesteps = new PackedCollection(shape(2, 1)).fill(3.0, 0.25);
		Assert.assertThrows(IllegalArgumentException.class,
				() -> timesteps(1, true, 0.0, 1.0).getResultant(cp(timesteps)));
		Assert.assertThrows(IllegalArgumentException.class,
				() -> timesteps(0, true, 0.0, 1.0).getResultant(cp(timesteps)));

		double[] odd = run(timestepLayer(2, 7, true, 0.0, 1.0), timesteps);
		double[] even = expectedTimestepFeatures(timesteps, 6, true, 0.0, 1.0);
		for (int b = 0; b < 2; b++) {
			for (int i = 0; i < 6; i++) {
				Assert.assertEquals(even[b * 6 + i], odd[b * 7 + i], 1e-5);
			}

			Assert.assertEquals(0.0, odd[b * 7 + 6], 0.0);
		}
	}

	/** The attention heads must divide the width of the projections. */
	@Test(timeout = 60000)
	public void projectedAttentionRejectsHeadsThatDoNotDivideTheWidth() {
		Random random = new Random(17);
		AttentionWeights w = new AttentionWeights(random, 4, 4);
		Assert.assertThrows(IllegalArgumentException.class, () -> projectedSelfAttention(1, 5, 3,
				w.q, null, w.k, null, w.v, null, w.out, w.outBias));
		Block context = passThrough(shape(1, 2, 4));
		Assert.assertThrows(IllegalArgumentException.class, () -> projectedCrossAttention(1, 5, 2, 3,
				w.q, null, w.k, null, w.v, null, w.out, w.outBias, context, null));
	}

	/** A number of heads that is not positive is refused as an argument, not as a division by zero. */
	@Test(timeout = 60000)
	public void projectedAttentionRejectsANonPositiveNumberOfHeads() {
		AttentionWeights w = new AttentionWeights(new Random(18), 4, 4);
		for (int heads : new int[] { 0, -2 }) {
			IllegalArgumentException self = Assert.assertThrows(IllegalArgumentException.class,
					() -> projectedSelfAttention(1, 5, heads,
							w.q, null, w.k, null, w.v, null, w.out, w.outBias));
			Assert.assertTrue(self.getMessage(), self.getMessage().startsWith(heads + " heads"));

			IllegalArgumentException cross = Assert.assertThrows(IllegalArgumentException.class,
					() -> projectedCrossAttention(1, 5, 2, heads,
							w.q, null, w.k, null, w.v, null, w.out, w.outBias,
							passThrough(shape(1, 2, 4)), null));
			Assert.assertTrue(cross.getMessage(), cross.getMessage().startsWith(heads + " heads"));
		}
	}

	/**
	 * Cross-attention refuses a context that does not hold the declared number of tokens for each
	 * batch entry, before anything is built from it, and accepts one that does.
	 */
	@Test(timeout = 60000)
	public void projectedCrossAttentionRejectsAContextOfAnotherLength() {
		Random random = new Random(19);
		AttentionWeights w = new AttentionWeights(random, 4, 4);

		IllegalArgumentException length = Assert.assertThrows(IllegalArgumentException.class,
				() -> projectedCrossAttention(1, 5, 2, 2, w.q, null, w.k, null, w.v, null,
						w.out, w.outBias, passThrough(shape(1, 3, 4)), null));
		Assert.assertTrue(length.getMessage(), length.getMessage().contains("does not hold 2 tokens"));

		IllegalArgumentException batch = Assert.assertThrows(IllegalArgumentException.class,
				() -> projectedCrossAttention(1, 5, 2, 2, w.q, null, w.k, null, w.v, null,
						w.out, w.outBias, passThrough(shape(2, 2, 4)), null));
		Assert.assertTrue(batch.getMessage(), batch.getMessage().contains("each of 1 batch entries"));

		Block attention = projectedCrossAttention(1, 5, 2, 2, w.q, null, w.k, null, w.v, null,
				w.out, w.outBias, passThrough(shape(1, 2, 4)), null);
		Assert.assertTrue(attention.getOutputShape().toString(),
				shape(1, 5, 4).equalsIgnoreAxis(attention.getOutputShape()));
	}

	/** A residual block that changes its channels runs its skip path through a 1x1 convolution. */
	@Test(timeout = 180000)
	public void resnetBlockWithShortcutMatchesTheFormula() {
		assertResnetBlock(new Random(11), 4, 8, true);
	}

	/** A residual block that keeps its channels adds its input unchanged. */
	@Test(timeout = 180000)
	public void resnetBlockWithIdentitySkipMatchesTheFormula() {
		assertResnetBlock(new Random(12), 4, 4, false);
	}

	/** A residual block cannot change its channels without a skip-path convolution. */
	@Test(timeout = 60000)
	public void resnetBlockRejectsAChannelChangeWithoutShortcut() {
		Random random = new Random(13);
		TraversalPolicy shape = shape(1, 4, 2, 2);
		Assert.assertThrows(IllegalArgumentException.class, () -> unetResnetBlock(shape, 2, GROUP_NORM_EPSILON,
				gaussian(shape(4), random), gaussian(shape(4), random),
				gaussian(shape(8, 4, 3, 3), random), gaussian(shape(8), random),
				passThrough(shape(1, 8)),
				gaussian(shape(8), random), gaussian(shape(8), random),
				gaussian(shape(8, 8, 3, 3), random), gaussian(shape(8), random), null, null));
	}

	/**
	 * The timestep shift is an operand of the residual block, so a backward pass through the block
	 * trains both the projection of the embedding to the shift and the layer that produces the
	 * embedding: their gradients match finite differences and are not zero, which they would be if the
	 * embedding were copied to a buffer and read back as a constant.
	 */
	@Test(timeout = 600000)
	public void resnetBlockTrainsItsTimestepProjection() {
		Random random = new Random(19);
		int channels = 4;
		TraversalPolicy shape = shape(1, channels, 3, 3);
		TraversalPolicy timeShape = shape(1, 3);
		PackedCollection embedWeight = gaussian(shape(5, 3), random);
		PackedCollection projWeight = gaussian(shape(channels, 5), random);
		PackedCollection input = gaussian(shape, random);
		PackedCollection time = gaussian(timeShape, random);
		PackedCollection outputGradient = gaussian(shape, random);

		GradientRecorder recorder = new GradientRecorder();
		Model model = new Model(shape, recorder);
		SequentialBlock shift = new SequentialBlock(timeShape);
		model.addInput(shift);
		shift.add(dense(embedWeight));
		shift.add(silu());
		shift.add(dense(projWeight, gaussian(shape(channels), random)));
		model.add(unetResnetBlock(shape, 2, GROUP_NORM_EPSILON,
				gaussian(shape(channels), random), gaussian(shape(channels), random),
				gaussian(shape(channels, channels, 3, 3), random), gaussian(shape(channels), random), shift,
				gaussian(shape(channels), random), gaussian(shape(channels), random),
				gaussian(shape(channels, channels, 3, 3), random), gaussian(shape(channels), random), null, null));

		try (CompiledModel compiled = model.compile(true, true)) {
			compiled.forward(input, time);
			compiled.backward(outputGradient);

			Evaluable<PackedCollection> loss = multiply(cv(shape, 0), cv(shape, 1)).sum().get();
			DoubleSupplier objective = () ->
					loss.evaluate(compiled.forward(input, time), outputGradient).toDouble();
			for (PackedCollection weight : List.of(projWeight, embedWeight)) {
				double[] numeric = extrapolatedDifferences(weight, 1e-2, objective);
				double[] analytic = recorder.gradientOfSize(numeric.length);
				double magnitude = maxDifference(numeric, new double[numeric.length]);
				double difference = maxDifference(numeric, analytic);
				log("weight of " + numeric.length + " values: max |numeric|=" + magnitude
						+ " max |diff|=" + difference);
				Assert.assertTrue("the gradient must not be trivially zero", magnitude > 1e-3);
				Assert.assertTrue("the gradient of a weight of " + numeric.length + " values differs by "
						+ difference + " of " + magnitude, difference <= 0.02 * magnitude);
			}
		}
	}

	/**
	 * The downsampler halves the map with a stride-2 3x3 convolution, and the upsampler doubles it
	 * by repeating each position before a 3x3 convolution.
	 */
	@Test(timeout = 180000)
	public void resamplingMatchesTheFormula() {
		Random random = new Random(14);
		TraversalPolicy shape = shape(1, 2, 4, 6);
		PackedCollection input = gaussian(shape, random);
		PackedCollection weight = gaussian(shape(3, 2, 3, 3), random);
		PackedCollection bias = gaussian(shape(3), random);

		assertMatches("downsample", conv2d(values(input), 1, 2, 4, 6, values(weight), values(bias), 3, 3, 2, 1),
				run(convolution2d(shape, weight, bias, 2, 1), input));

		double[] x = values(input);
		double[] repeated = new double[x.length * 4];
		for (int c = 0; c < 2; c++) {
			for (int h = 0; h < 8; h++) {
				for (int w = 0; w < 12; w++) {
					repeated[(c * 8 + h) * 12 + w] = x[(c * 4 + h / 2) * 6 + w / 2];
				}
			}
		}
		assertMatches("upsample", conv2d(repeated, 1, 2, 8, 12, values(weight), values(bias), 3, 3, 1, 1),
				run(upsample(shape, 8, 12, weight, bias), input));
	}

	/**
	 * Cross-attention attends from every query position to the context tokens the mask marks valid,
	 * with separate query, key, value and output projections and an output bias.
	 */
	@Test(timeout = 180000)
	public void projectedCrossAttentionMatchesTheFormula() {
		Random random = new Random(15);
		int seqLen = 5;
		int dim = 4;
		int contextLen = 3;
		int contextDim = 6;
		int heads = 2;

		PackedCollection input = gaussian(shape(1, seqLen, dim), random);
		PackedCollection context = gaussian(shape(1, contextLen, contextDim), random);
		PackedCollection mask = pack(1.0, 0.0, 1.0).reshape(shape(1, contextLen));
		AttentionWeights w = new AttentionWeights(random, dim, contextDim);

		assertMatches("cross attention",
				attention(values(input), seqLen, values(context), contextLen, values(mask), heads, w),
				run((contextInput, maskInput) -> projectedCrossAttention(1, seqLen, contextLen, heads,
						w.q, null, w.k, null, w.v, null, w.out, w.outBias, contextInput, maskInput),
						shape(1, seqLen, dim), input, context, mask));
	}

	/**
	 * The spatial transformer normalizes the map, runs its positions through the transformer block
	 * between the two projections and adds the result to the map; replacing the context changes
	 * the output.
	 */
	@Test(timeout = 300000)
	public void spatialTransformerMatchesTheFormula() {
		Random random = new Random(16);
		int channels = 4;
		int height = 2;
		int width = 3;
		int positions = height * width;
		int contextLen = 3;
		int contextDim = 5;
		int heads = 2;
		int inner = 8;
		TraversalPolicy shape = shape(1, channels, height, width);

		PackedCollection input = gaussian(shape, random);
		PackedCollection context = gaussian(shape(1, contextLen, contextDim), random);
		PackedCollection normWeight = gaussian(shape(channels), random);
		PackedCollection normBias = gaussian(shape(channels), random);
		PackedCollection projIn = gaussian(shape(channels, channels), random);
		PackedCollection projInBias = gaussian(shape(channels), random);
		PackedCollection projOut = gaussian(shape(channels, channels), random);
		PackedCollection projOutBias = gaussian(shape(channels), random);
		TransformerWeights t = new TransformerWeights(random, channels, contextDim, inner);

		Model model = new Model(shape);
		Block contextInput = passThrough(shape(1, contextLen, contextDim));
		model.addInput(contextInput);
		Block block = crossAttentionTransformerBlock(1, positions, contextLen, heads, LAYER_NORM_EPSILON,
				t.norm1Weight, t.norm1Bias, t.self.q, t.self.k, t.self.v, t.self.out, t.self.outBias,
				t.norm2Weight, t.norm2Bias, t.cross.q, t.cross.k, t.cross.v, t.cross.out, t.cross.outBias,
				contextInput, null, t.norm3Weight, t.norm3Bias, t.ffIn, t.ffInBias, t.ffOut, t.ffOutBias);
		model.add(unetSpatialTransformer(shape, 2, GROUP_NORM_EPSILON, normWeight, normBias,
				projIn, projInBias, block, projOut, projOutBias));

		double[] x = values(input);
		double[] normalized = GroupNormPrimitiveTest.hostGroupNorm(shape, 2, x, values(normWeight), values(normBias));
		double[] sequence = new double[positions * channels];
		for (int c = 0; c < channels; c++) {
			for (int p = 0; p < positions; p++) {
				sequence[p * channels + c] = normalized[c * positions + p];
			}
		}

		double[] ones = new double[contextLen];
		Arrays.fill(ones, 1.0);
		double[] h = linear(sequence, positions, values(projIn), values(projInBias));
		h = transformerBlock(h, positions, values(context), contextLen, ones, heads, LAYER_NORM_EPSILON, t);
		h = linear(h, positions, values(projOut), values(projOutBias));

		double[] expected = new double[x.length];
		for (int c = 0; c < channels; c++) {
			for (int p = 0; p < positions; p++) {
				expected[c * positions + p] = x[c * positions + p] + h[p * channels + c];
			}
		}

		try (CompiledModel compiled = model.compile(false)) {
			double[] actual = compiled.forward(input, context).toArray();
			assertMatches("spatial transformer", expected, actual);

			PackedCollection changedContext = gaussian(shape(1, contextLen, contextDim), new Random(17));
			double[] changed = compiled.forward(input, changedContext).toArray();
			Assert.assertTrue("a different context must change the output",
					maxDifference(actual, changed) > 1e-3);
		}
	}

	/**
	 * Every block computes each entry of a batch as it computes that entry alone: a batch of two
	 * whose entries have their own map, timestep shift, context and context mask gives the outputs
	 * of two batches of one, which the other tests compare with the formulas.
	 */
	@Test(timeout = 600000)
	public void batchEntriesAreComputedSeparately() {
		Random random = new Random(19);
		int channels = 4;
		int outChannels = 6;
		int size = 4;
		int groups = 2;
		int contextLen = 3;
		int contextDim = 5;
		TraversalPolicy map = shape(2, channels, size, size);

		PackedCollection input = gaussian(map, random);
		PackedCollection shifts = gaussian(shape(2, outChannels), random);
		PackedCollection context = gaussian(shape(2, contextLen, contextDim), random);
		PackedCollection mask = pack(1.0, 0.0, 1.0, 1.0, 1.0, 0.0).reshape(shape(2, contextLen));

		PackedCollection norm1Weight = gaussian(shape(channels), random);
		PackedCollection norm1Bias = gaussian(shape(channels), random);
		PackedCollection conv1Weight = gaussian(shape(outChannels, channels, 3, 3), random);
		PackedCollection conv1Bias = gaussian(shape(outChannels), random);
		PackedCollection norm2Weight = gaussian(shape(outChannels), random);
		PackedCollection norm2Bias = gaussian(shape(outChannels), random);
		PackedCollection conv2Weight = gaussian(shape(outChannels, outChannels, 3, 3), random);
		PackedCollection conv2Bias = gaussian(shape(outChannels), random);
		PackedCollection shortcutWeight = gaussian(shape(outChannels, channels, 1, 1), random);
		PackedCollection shortcutBias = gaussian(shape(outChannels), random);

		assertEntriesSeparate("resnet block", (batch, in) -> run(shift -> unetResnetBlock(in[0].getShape(),
				groups, GROUP_NORM_EPSILON, norm1Weight, norm1Bias, conv1Weight, conv1Bias, shift,
				norm2Weight, norm2Bias, conv2Weight, conv2Bias, shortcutWeight, shortcutBias),
				in[0].getShape(), in[0], in[1]), input, shifts);

		PackedCollection projIn = gaussian(shape(channels, channels), random);
		PackedCollection projOut = gaussian(shape(channels, channels), random);
		TransformerWeights t = new TransformerWeights(random, channels, contextDim, 8);

		assertEntriesSeparate("spatial transformer", (batch, in) -> run((contextInput, maskInput) ->
				unetSpatialTransformer(in[0].getShape(), groups, GROUP_NORM_EPSILON, norm1Weight, norm1Bias,
						projIn, norm1Bias, crossAttentionTransformerBlock(batch, size * size, contextLen, 2,
								LAYER_NORM_EPSILON, t.norm1Weight, t.norm1Bias, t.self.q, t.self.k, t.self.v,
								t.self.out, t.self.outBias, t.norm2Weight, t.norm2Bias, t.cross.q, t.cross.k,
								t.cross.v, t.cross.out, t.cross.outBias, contextInput, maskInput,
								t.norm3Weight, t.norm3Bias, t.ffIn, t.ffInBias, t.ffOut, t.ffOutBias),
						projOut, norm1Bias),
				in[0].getShape(), in[0], in[1], in[2]), input, context, mask);

		assertEntriesSeparate("upsample", (batch, in) ->
				run(upsample(in[0].getShape(), 2 * size, 2 * size, conv1Weight, conv1Bias), in[0]), input);
	}

	/**
	 * Asserts that a block's output for a batch is the concatenation of its outputs for each entry.
	 *
	 * @param label  names the block
	 * @param block  builds the block for a batch size and runs it on inputs of that batch
	 * @param inputs the inputs, each with the batch as its first axis
	 */
	private void assertEntriesSeparate(String label, BiFunction<Integer, PackedCollection[], double[]> block,
									   PackedCollection... inputs) {
		int batch = inputs[0].getShape().length(0);
		double[] together = block.apply(batch, inputs);
		int entrySize = together.length / batch;

		for (int b = 0; b < batch; b++) {
			int entry = b;
			PackedCollection[] single = Arrays.stream(inputs)
					.map(in -> in.get(entry, in.getShape().replaceDimension(0, 1)))
					.toArray(PackedCollection[]::new);
			assertMatches(label + " entry " + b, block.apply(1, single),
					Arrays.copyOfRange(together, b * entrySize, (b + 1) * entrySize));
		}
	}

	/**
	 * The transformer block applies the epsilon it is given to all three of its LayerNorms rather
	 * than the LayerNorm default, so a checkpoint trained with another epsilon is reproduced. The
	 * epsilon is large next to the variance of the features, so dropping it changes the output.
	 */
	@Test(timeout = 300000)
	public void transformerBlockAppliesItsLayerNormEpsilon() {
		Random random = new Random(18);
		int dim = 4;
		int seqLen = 3;
		int contextLen = 2;
		int contextDim = 5;
		int heads = 2;
		double epsilon = 0.5;

		PackedCollection input = gaussian(shape(1, seqLen, dim), random);
		PackedCollection context = gaussian(shape(1, contextLen, contextDim), random);
		TransformerWeights t = new TransformerWeights(random, dim, contextDim, 8);


		double[] ones = new double[contextLen];
		Arrays.fill(ones, 1.0);
		double[] expected = transformerBlock(values(input), seqLen, values(context), contextLen, ones,
				heads, epsilon, t);
		double[] defaultEpsilon = transformerBlock(values(input), seqLen, values(context), contextLen, ones,
				heads, LAYER_NORM_EPSILON, t);
		Assert.assertTrue("the epsilon must matter for this input", maxDifference(expected, defaultEpsilon) > 1e-2);

		assertMatches("transformer block epsilon=" + epsilon, expected,
				run(contextInput -> crossAttentionTransformerBlock(1, seqLen, contextLen, heads, epsilon,
						t.norm1Weight, t.norm1Bias, t.self.q, t.self.k, t.self.v, t.self.out, t.self.outBias,
						t.norm2Weight, t.norm2Bias, t.cross.q, t.cross.k, t.cross.v, t.cross.out,
						t.cross.outBias, contextInput, null, t.norm3Weight, t.norm3Bias,
						t.ffIn, t.ffInBias, t.ffOut, t.ffOutBias),
						shape(1, seqLen, dim), input, context));
	}

	/**
	 * Builds a residual block of random weights over a {@code [1, inChannels, 4, 4]} map with a
	 * random timestep shift and compares its output with the host formula.
	 *
	 * @param random      the weight generator
	 * @param inChannels  the input channels
	 * @param outChannels the output channels
	 * @param shortcut    whether the skip path is a 1x1 convolution
	 */
	private void assertResnetBlock(Random random, int inChannels, int outChannels, boolean shortcut) {
		int size = 4;
		int groups = 2;
		TraversalPolicy shape = shape(1, inChannels, size, size);
		PackedCollection input = gaussian(shape, random);
		PackedCollection norm1Weight = gaussian(shape(inChannels), random);
		PackedCollection norm1Bias = gaussian(shape(inChannels), random);
		PackedCollection conv1Weight = gaussian(shape(outChannels, inChannels, 3, 3), random);
		PackedCollection conv1Bias = gaussian(shape(outChannels), random);
		PackedCollection timeShift = gaussian(shape(1, outChannels), random);
		PackedCollection norm2Weight = gaussian(shape(outChannels), random);
		PackedCollection norm2Bias = gaussian(shape(outChannels), random);
		PackedCollection conv2Weight = gaussian(shape(outChannels, outChannels, 3, 3), random);
		PackedCollection conv2Bias = gaussian(shape(outChannels), random);
		PackedCollection shortcutWeight = shortcut ? gaussian(shape(outChannels, inChannels, 1, 1), random) : null;
		PackedCollection shortcutBias = shortcut ? gaussian(shape(outChannels), random) : null;

		double[] x = values(input);
		double[] h = silu(GroupNormPrimitiveTest.hostGroupNorm(shape, groups, x,
				values(norm1Weight), values(norm1Bias)));
		h = conv2d(h, 1, inChannels, size, size, values(conv1Weight), values(conv1Bias), outChannels, 3, 1, 1);
		for (int i = 0; i < h.length; i++) {
			h[i] += timeShift.toDouble(i / (size * size));
		}

		TraversalPolicy outShape = shape(1, outChannels, size, size);
		h = silu(GroupNormPrimitiveTest.hostGroupNorm(outShape, groups, h, values(norm2Weight), values(norm2Bias)));
		h = conv2d(h, 1, outChannels, size, size, values(conv2Weight), values(conv2Bias), outChannels, 3, 1, 1);

		double[] skip = shortcut
				? conv2d(x, 1, inChannels, size, size, values(shortcutWeight), values(shortcutBias), outChannels, 1, 1, 0)
				: x;
		for (int i = 0; i < h.length; i++) {
			h[i] += skip[i];
		}

		assertMatches("resnet block " + inChannels + "->" + outChannels, h, run(shift -> {
			Block block = unetResnetBlock(shape, groups, GROUP_NORM_EPSILON, norm1Weight, norm1Bias,
					conv1Weight, conv1Bias, shift, norm2Weight, norm2Bias, conv2Weight, conv2Bias,
					shortcutWeight, shortcutBias);
			Assert.assertArrayEquals(outShape.extent(), block.getOutputShape().extent());
			return block;
		}, shape, input, timeShift));
	}

	/**
	 * The transformer block on the host: three pre-LayerNorm residual sub-layers of self-attention,
	 * cross-attention and the GELU-gated feed-forward.
	 *
	 * @param x          the sequence, {@code [seqLen, dim]}
	 * @param seqLen     the sequence length
	 * @param context    the context, {@code [contextLen, contextDim]}
	 * @param contextLen the number of context tokens
	 * @param mask       one validity value per context token
	 * @param heads      the number of heads
	 * @param epsilon    the epsilon of the three LayerNorms
	 * @param t          the weights
	 * @return the transformed sequence
	 */
	private static double[] transformerBlock(double[] x, int seqLen, double[] context, int contextLen,
											 double[] mask, int heads, double epsilon, TransformerWeights t) {
		double[] selfMask = new double[seqLen];
		Arrays.fill(selfMask, 1.0);

		double[] n = layerNorm(x, seqLen, values(t.norm1Weight), values(t.norm1Bias), epsilon);
		double[] h = add(x, attention(n, seqLen, n, seqLen, selfMask, heads, t.self));
		n = layerNorm(h, seqLen, values(t.norm2Weight), values(t.norm2Bias), epsilon);
		h = add(h, attention(n, seqLen, context, contextLen, mask, heads, t.cross));
		n = layerNorm(h, seqLen, values(t.norm3Weight), values(t.norm3Bias), epsilon);

		double[] projected = linear(n, seqLen, values(t.ffIn), values(t.ffInBias));
		int inner = projected.length / seqLen / 2;
		double[] gated = new double[seqLen * inner];
		for (int s = 0; s < seqLen; s++) {
			for (int i = 0; i < inner; i++) {
				double gate = projected[s * 2 * inner + inner + i];
				double gelu = 0.5 * gate * (1 + AudioEncoderPrimitivesTest.erf(gate / Math.sqrt(2)));
				gated[s * inner + i] = projected[s * 2 * inner + i] * gelu;
			}
		}
		return add(h, linear(gated, seqLen, values(t.ffOut), values(t.ffOutBias)));
	}

	/**
	 * Multi-head scaled dot-product attention on the host, with separate projections, no bias on
	 * the query, key and value projections, and an output projection with bias.
	 *
	 * @param x          the queries' source, {@code [seqLen, dim]}
	 * @param seqLen     the query length
	 * @param context    the keys' and values' source, {@code [contextLen, contextDim]}
	 * @param contextLen the key length
	 * @param mask       one validity value per key; a zero excludes the key
	 * @param heads      the number of heads
	 * @param w          the projections
	 * @return the attention output, {@code [seqLen, dim]}
	 */
	private static double[] attention(double[] x, int seqLen, double[] context, int contextLen,
									  double[] mask, int heads, AttentionWeights w) {
		double[] q = linear(x, seqLen, values(w.q), null);
		double[] k = linear(context, contextLen, values(w.k), null);
		double[] v = linear(context, contextLen, values(w.v), null);
		int inner = q.length / seqLen;
		int headDim = inner / heads;

		double[] merged = new double[seqLen * inner];
		for (int head = 0; head < heads; head++) {
			for (int s = 0; s < seqLen; s++) {
				double[] scores = new double[contextLen];
				double max = Double.NEGATIVE_INFINITY;
				for (int j = 0; j < contextLen; j++) {
					if (mask[j] == 0.0) continue;
					double dot = 0;
					for (int d = 0; d < headDim; d++) {
						dot += q[s * inner + head * headDim + d] * k[j * inner + head * headDim + d];
					}
					scores[j] = dot / Math.sqrt(headDim);
					max = Math.max(max, scores[j]);
				}

				double total = 0;
				for (int j = 0; j < contextLen; j++) {
					scores[j] = mask[j] == 0.0 ? 0.0 : Math.exp(scores[j] - max);
					total += scores[j];
				}

				for (int d = 0; d < headDim; d++) {
					double sum = 0;
					for (int j = 0; j < contextLen; j++) {
						sum += scores[j] / total * v[j * inner + head * headDim + d];
					}
					merged[s * inner + head * headDim + d] = sum;
				}
			}
		}

		return linear(merged, seqLen, values(w.out), values(w.outBias));
	}

	/**
	 * A 2-D convolution of a {@code [batch, inChannels, height, width]} map on the host, with
	 * square kernels, zero padding and the given stride.
	 *
	 * @param x           the map
	 * @param batch       the batch size
	 * @param inChannels  the input channels
	 * @param height      the map height
	 * @param width       the map width
	 * @param weight      the kernels, {@code [outChannels, inChannels, kernel, kernel]}
	 * @param bias        the biases, {@code [outChannels]}
	 * @param outChannels the output channels
	 * @param kernel      the kernel size
	 * @param stride      the stride
	 * @param padding     the zero padding on every side
	 * @return the output map
	 */
	private static double[] conv2d(double[] x, int batch, int inChannels, int height, int width,
								   double[] weight, double[] bias, int outChannels,
								   int kernel, int stride, int padding) {
		int outHeight = (height + 2 * padding - kernel) / stride + 1;
		int outWidth = (width + 2 * padding - kernel) / stride + 1;
		double[] out = new double[batch * outChannels * outHeight * outWidth];
		for (int b = 0; b < batch; b++) {
			for (int o = 0; o < outChannels; o++) {
				for (int i = 0; i < outHeight; i++) {
					for (int j = 0; j < outWidth; j++) {
						double sum = bias[o];
						for (int c = 0; c < inChannels; c++) {
							for (int ki = 0; ki < kernel; ki++) {
								for (int kj = 0; kj < kernel; kj++) {
									int r = i * stride + ki - padding;
									int s = j * stride + kj - padding;
									if (r < 0 || s < 0 || r >= height || s >= width) continue;
									sum += weight[((o * inChannels + c) * kernel + ki) * kernel + kj]
											* x[((b * inChannels + c) * height + r) * width + s];
								}
							}
						}
						out[((b * outChannels + o) * outHeight + i) * outWidth + j] = sum;
					}
				}
			}
		}
		return out;
	}

	/**
	 * A linear map of each row on the host, {@code x W^T + b}.
	 *
	 * @param x      the rows, {@code [rows, in]}
	 * @param rows   the number of rows
	 * @param weight the weight, {@code [out, in]}
	 * @param bias   the bias, {@code [out]}, or {@code null}
	 * @return the mapped rows, {@code [rows, out]}
	 */
	private static double[] linear(double[] x, int rows, double[] weight, double[] bias) {
		int in = x.length / rows;
		int outFeatures = weight.length / in;
		double[] out = new double[rows * outFeatures];
		for (int r = 0; r < rows; r++) {
			for (int o = 0; o < outFeatures; o++) {
				double sum = bias == null ? 0.0 : bias[o];
				for (int i = 0; i < in; i++) {
					sum += weight[o * in + i] * x[r * in + i];
				}
				out[r * outFeatures + o] = sum;
			}
		}
		return out;
	}

	/**
	 * LayerNorm of each row on the host.
	 *
	 * @param x       the rows
	 * @param rows    the number of rows
	 * @param weight  the scale of each feature
	 * @param bias    the shift of each feature
	 * @param epsilon the value added to the variance
	 * @return the normalized rows
	 */
	private static double[] layerNorm(double[] x, int rows, double[] weight, double[] bias, double epsilon) {
		int dim = x.length / rows;
		double[] out = new double[x.length];
		for (int r = 0; r < rows; r++) {
			double mean = 0;
			for (int i = 0; i < dim; i++) mean += x[r * dim + i];
			mean /= dim;
			double variance = 0;
			for (int i = 0; i < dim; i++) variance += Math.pow(x[r * dim + i] - mean, 2);
			variance /= dim;
			for (int i = 0; i < dim; i++) {
				out[r * dim + i] = (x[r * dim + i] - mean) / Math.sqrt(variance + epsilon)
						* weight[i] + bias[i];
			}
		}
		return out;
	}

	/**
	 * {@code x * sigmoid(x)} of every value on the host.
	 *
	 * @param x the values
	 * @return the activated values
	 */
	private static double[] silu(double[] x) {
		double[] out = new double[x.length];
		for (int i = 0; i < x.length; i++) out[i] = x[i] / (1 + Math.exp(-x[i]));
		return out;
	}

	/**
	 * The element-wise sum of two arrays of the same length.
	 *
	 * @param a the first values
	 * @param b the second values
	 * @return the sums
	 */
	private static double[] add(double[] a, double[] b) {
		double[] out = new double[a.length];
		for (int i = 0; i < a.length; i++) out[i] = a[i] + b[i];
		return out;
	}

	/**
	 * The largest absolute difference between two arrays.
	 *
	 * @param a the first values
	 * @param b the second values
	 * @return the largest difference
	 */
	private static double maxDifference(double[] a, double[] b) {
		double max = 0;
		for (int i = 0; i < a.length; i++) max = Math.max(max, Math.abs(a[i] - b[i]));
		return max;
	}

	/**
	 * Compiles a block that attends to a context into a model whose second input is that context,
	 * and forwards {@code input} and {@code context} once.
	 *
	 * @param attention  builds the block from the context input block
	 * @param inputShape the block's input shape
	 * @param input      the input
	 * @param context    the context
	 * @return the output values
	 */
	private double[] run(Function<Block, Block> attention, TraversalPolicy inputShape,
						 PackedCollection input, PackedCollection context) {
		Model model = new Model(inputShape);
		Block contextInput = passThrough(context.getShape());
		model.addInput(contextInput);
		model.add(attention.apply(contextInput));
		try (CompiledModel compiled = model.compile(false)) {
			return compiled.forward(input, context).toArray();
		}
	}

	/**
	 * Compiles a block that attends to a masked context into a model whose second and third inputs
	 * are the context and its mask, and forwards the three once.
	 *
	 * @param attention  builds the block from the context and mask input blocks
	 * @param inputShape the block's input shape
	 * @param input      the input
	 * @param context    the context
	 * @param mask       the validity of every context token
	 * @return the output values
	 */
	private double[] run(BiFunction<Block, Block, Block> attention, TraversalPolicy inputShape,
						 PackedCollection input, PackedCollection context, PackedCollection mask) {
		Model model = new Model(inputShape);
		Block contextInput = passThrough(context.getShape());
		Block maskInput = passThrough(mask.getShape());
		model.addInput(contextInput);
		model.addInput(maskInput);
		model.add(attention.apply(contextInput, maskInput));
		try (CompiledModel compiled = model.compile(false)) {
			return compiled.forward(input, context, mask).toArray();
		}
	}

	/**
	 * Compiles a block on its own and runs it once.
	 *
	 * @param block the block
	 * @param input the input
	 * @return the output values
	 */
	private double[] run(Block block, PackedCollection input) {
		Model model = new Model(block.getInputShape());
		model.add(block);
		try (CompiledModel compiled = model.compile(false)) {
			return compiled.forward(input).toArray();
		}
	}

	/**
	 * Asserts that every device value agrees with the host value, relative to the largest host
	 * magnitude.
	 *
	 * @param label    what is compared
	 * @param expected the host values
	 * @param actual   the device values
	 */
	private void assertMatches(String label, double[] expected, double[] actual) {
		Assert.assertEquals(label + " size", expected.length, actual.length);
		double scale = 1.0;
		for (double e : expected) scale = Math.max(scale, Math.abs(e));
		for (int i = 0; i < expected.length; i++) {
			Assert.assertEquals(label + " element " + i, expected[i], actual[i], TOLERANCE * scale);
		}
	}

	/**
	 * The values of a collection.
	 *
	 * @param collection the collection
	 * @return its values
	 */
	private static double[] values(PackedCollection collection) {
		return collection.toArray();
	}

	/**
	 * Gaussian values with standard deviation one half drawn from {@code random}.
	 *
	 * @param shape  the shape of the values
	 * @param random the generator
	 * @return the values
	 */
	private PackedCollection gaussian(TraversalPolicy shape, Random random) {
		return cp(new PackedCollection(shape).randnFill(random)).multiply(0.5).evaluate().reshape(shape);
	}

	/** The query, key, value and output projections of one attention, without input biases. */
	private final class AttentionWeights {
		/** Query projection, {@code [dim, dim]}. */
		private final PackedCollection q;
		/** Key projection, {@code [dim, contextDim]}. */
		private final PackedCollection k;
		/** Value projection, {@code [dim, contextDim]}. */
		private final PackedCollection v;
		/** Output projection, {@code [dim, dim]}. */
		private final PackedCollection out;
		/** Output bias, {@code [dim]}. */
		private final PackedCollection outBias;

		/**
		 * Draws the projections of an attention from a sequence of {@code dim} features to a
		 * context of {@code contextDim} features.
		 *
		 * @param random     the generator
		 * @param dim        the sequence features
		 * @param contextDim the context features
		 */
		private AttentionWeights(Random random, int dim, int contextDim) {
			q = gaussian(new TraversalPolicy(dim, dim), random);
			k = gaussian(new TraversalPolicy(dim, contextDim), random);
			v = gaussian(new TraversalPolicy(dim, contextDim), random);
			out = gaussian(new TraversalPolicy(dim, dim), random);
			outBias = gaussian(new TraversalPolicy(dim), random);
		}
	}

	/** The weights of one cross-attention transformer block. */
	private final class TransformerWeights {
		/** Self-attention pre-norm scale. */
		private final PackedCollection norm1Weight;
		/** Self-attention pre-norm shift. */
		private final PackedCollection norm1Bias;
		/** Self-attention projections. */
		private final AttentionWeights self;
		/** Cross-attention pre-norm scale. */
		private final PackedCollection norm2Weight;
		/** Cross-attention pre-norm shift. */
		private final PackedCollection norm2Bias;
		/** Cross-attention projections. */
		private final AttentionWeights cross;
		/** Feed-forward pre-norm scale. */
		private final PackedCollection norm3Weight;
		/** Feed-forward pre-norm shift. */
		private final PackedCollection norm3Bias;
		/** Fused feed-forward projection, {@code [2 * inner, dim]}. */
		private final PackedCollection ffIn;
		/** Fused feed-forward projection bias. */
		private final PackedCollection ffInBias;
		/** Feed-forward down projection, {@code [dim, inner]}. */
		private final PackedCollection ffOut;
		/** Feed-forward down projection bias. */
		private final PackedCollection ffOutBias;

		/**
		 * Draws the weights of a block over {@code dim} features with a context of
		 * {@code contextDim} features and a feed-forward {@code inner} wide.
		 *
		 * @param random     the generator
		 * @param dim        the block features
		 * @param contextDim the context features
		 * @param inner      the feed-forward width
		 */
		private TransformerWeights(Random random, int dim, int contextDim, int inner) {
			norm1Weight = gaussian(new TraversalPolicy(dim), random);
			norm1Bias = gaussian(new TraversalPolicy(dim), random);
			self = new AttentionWeights(random, dim, dim);
			norm2Weight = gaussian(new TraversalPolicy(dim), random);
			norm2Bias = gaussian(new TraversalPolicy(dim), random);
			cross = new AttentionWeights(random, dim, contextDim);
			norm3Weight = gaussian(new TraversalPolicy(dim), random);
			norm3Bias = gaussian(new TraversalPolicy(dim), random);
			ffIn = gaussian(new TraversalPolicy(2 * inner, dim), random);
			ffInBias = gaussian(new TraversalPolicy(2 * inner), random);
			ffOut = gaussian(new TraversalPolicy(dim, inner), random);
			ffOutBias = gaussian(new TraversalPolicy(dim), random);
		}
	}
}
