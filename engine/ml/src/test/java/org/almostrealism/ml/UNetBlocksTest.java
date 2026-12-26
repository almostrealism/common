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
import org.almostrealism.model.BranchBlock;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.model.SequentialBlock;
import org.almostrealism.util.GradientRecorder;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
 *   <li>the independence of the entries of a batch, each with its own shift, context and mask</li>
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
			assertMatches("timesteps flip=" + flip, timestepFeatures(values(timesteps), 8, flip, 0.0, 1.0), actual);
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
		double[] expected = timestepFeatures(values(timesteps), 8, true, 1.0, 1000.0);
		assertMatches("timesteps scale=1000 shift=1", expected, actual);

		double[] unscaled = run(timestepLayer(3, 8, true, 1.0, 1.0), timesteps);
		Assert.assertNotEquals("the scale must change the features", expected[8], unscaled[8], 1e-3);
	}

	/**
	 * The gradient the timestep features pass to the timesteps is the analytic one: a sine
	 * {@code sin(w t)} contributes {@code w cos(w t)} and a cosine {@code -w sin(w t)}, each times the
	 * gradient of its feature. The host derivative keeps the two functions apart, so it also checks
	 * the device's form of the cosine as a sine a quarter turn ahead.
	 */
	@Test(timeout = 120000)
	public void timestepFeaturesPassTheAnalyticGradient() {
		int width = 8;
		int half = width / 2;
		PackedCollection timesteps = pack(0.0, 17.0, 999.0).reshape(shape(3, 1));
		PackedCollection outputGradient = gaussian(shape(3, width), new Random(29));
		double[] weights = values(outputGradient);

		for (boolean flip : new boolean[] { true, false }) {
			double[] features = timestepFeatures(values(timesteps), width, flip, 0.0, 1.0);
			double[] expected = new double[3];
			for (int row = 0; row < 3; row++) {
				for (int i = 0; i < half; i++) {
					int sine = row * width + i + (flip ? half : 0);
					int cosine = row * width + i + (flip ? 0 : half);
					double frequency = Math.exp(-Math.log(10000) * i / half);
					expected[row] += frequency
							* (weights[sine] * features[cosine] - weights[cosine] * features[sine]);
				}
			}

			Model model = new Model(shape(3, 1));
			model.add(timestepLayer(3, width, flip, 0.0, 1.0));
			try (CompiledModel compiled = model.compile(true, true)) {
				compiled.forward(timesteps);
				assertMatches("timestep gradient flip=" + flip, expected,
						values(compiled.backward(outputGradient)));
			}
		}
	}

	/**
	 * The {@link #timesteps(int, boolean, double, double) timestep embedding} as a layer over
	 * {@code [batch, 1]} timesteps, as {@code LatentDiffusionUNet} places it in its timestep input.
	 *
	 * @param batch the number of timesteps
	 * @param width the feature width
	 * @param flip  whether the cosines come first
	 * @param shift the frequency spacing shift
	 * @param scale the factor applied to the timestep
	 * @return the layer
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
	public static double[] timestepFeatures(double[] timesteps, int width, boolean flip,
											double shift, double scale) {
		int batch = timesteps.length;
		int half = width / 2;
		double[] expected = new double[batch * width];
		for (int b = 0; b < batch; b++) {
			double t = timesteps[b];
			for (int i = 0; i < half; i++) {
				double argument = scale * t * Math.exp(-Math.log(10000) * i / (half - shift));
				expected[b * width + i] = flip ? Math.cos(argument) : Math.sin(argument);
				expected[b * width + half + i] = flip ? Math.sin(argument) : Math.cos(argument);
			}
		}
		return expected;
	}

	/**
	 * The general sinusoidal table pads an odd width with a final zero, honours a maximum period other
	 * than the Transformer's, reads positions of any shape, and holds a single unit frequency when its
	 * width leaves room for only one sine and cosine.
	 */
	@Test(timeout = 120000)
	public void sinusoidalPositionsPadAnOddWidthAndAcceptAnyMaxPeriod() {
		PackedCollection positions = pack(0.0, 0.5, 3.0, 11.0).reshape(shape(2, 2));
		double[] t = { 0.0, 0.5, 3.0, 11.0 };

		double[] odd = sinusoidalPositions(cp(positions), 7, false, 0.0, 2.0, 100.0).evaluate().toArray();
		Assert.assertEquals(4 * 7, odd.length);
		for (int p = 0; p < 4; p++) {
			for (int i = 0; i < 3; i++) {
				double argument = 2.0 * t[p] * Math.exp(-Math.log(100.0) * i / 3.0);
				Assert.assertEquals("sin p=" + p + " i=" + i, Math.sin(argument), odd[p * 7 + i], TOLERANCE);
				Assert.assertEquals("cos p=" + p + " i=" + i, Math.cos(argument), odd[p * 7 + 3 + i], TOLERANCE);
			}
			Assert.assertEquals("padding p=" + p, 0.0, odd[p * 7 + 6], 0.0);
		}

		double[] single = sinusoidalPositions(cp(positions), 3, true, 5.0, 1.0, 10000.0).evaluate().toArray();
		Assert.assertEquals(4 * 3, single.length);
		for (int p = 0; p < 4; p++) {
			Assert.assertEquals("cos p=" + p, Math.cos(t[p]), single[p * 3], TOLERANCE);
			Assert.assertEquals("sin p=" + p, Math.sin(t[p]), single[p * 3 + 1], TOLERANCE);
			Assert.assertEquals("padding p=" + p, 0.0, single[p * 3 + 2], 0.0);
		}
	}

	/**
	 * A table narrower than one sine and cosine, or one whose frequency shift leaves several
	 * frequencies with no spacing between them, is refused.
	 */
	@Test(timeout = 60000)
	public void sinusoidalPositionsRejectAWidthOrShiftWithoutSpacing() {
		PackedCollection positions = pack(1.0, 2.0);
		Assert.assertThrows(IllegalArgumentException.class,
				() -> sinusoidalPositions(cp(positions), 1, false, 0.0, 1.0, 10000.0));
		Assert.assertThrows(IllegalArgumentException.class,
				() -> sinusoidalPositions(cp(positions), 8, false, 4.0, 1.0, 10000.0));
		Assert.assertThrows(IllegalArgumentException.class,
				() -> sinusoidalFrequencies(cp(positions), 6, 3.0, 10000.0));
	}

	/** Timestep features hold a sine and a cosine per frequency, so their width must be even and positive. */
	@Test(timeout = 60000)
	public void timestepFeaturesRejectAnOddWidth() {
		Assert.assertThrows(IllegalArgumentException.class, () -> timesteps(7, true, 0.0, 1.0));
		Assert.assertThrows(IllegalArgumentException.class, () -> timesteps(0, true, 0.0, 1.0));
	}

	/**
	 * The timestep embedding takes one timestep per batch entry: an input holding several values per
	 * entry is refused rather than read as a longer batch of timesteps.
	 */
	@Test(timeout = 60000)
	public void timestepsRejectSeveralValuesPerBatchEntry() {
		Assert.assertThrows(IllegalArgumentException.class,
				() -> timesteps(8, true, 0.0, 1.0, 10000).getResultant(cp(new PackedCollection(shape(2, 3)))));
		Assert.assertThrows(IllegalArgumentException.class,
				() -> timesteps(8, true, 0.0, 1.0, 10000).getResultant(cp(new PackedCollection(shape(2, 1, 1)))));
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

	/**
	 * Cross-attention with one fused key and value projection refuses heads that do not divide its
	 * width, and query/key normalization given for only one of the queries and the keys.
	 */
	@Test(timeout = 60000)
	public void fusedCrossAttentionRejectsInconsistentArguments() {
		Random random = new Random(18);
		int dim = 4;
		PackedCollection toQ = gaussian(shape(dim, dim), random);
		PackedCollection toKv = gaussian(shape(2 * dim, dim), random);
		PackedCollection toOut = gaussian(shape(dim, dim), random);
		PackedCollection norm = gaussian(shape(dim / 2), random);
		Block context = passThrough(shape(1, 2, dim));

		IllegalArgumentException heads = Assert.assertThrows(IllegalArgumentException.class,
				() -> sequenceCrossAttention(1, 5, 2, dim, 3, toQ, toKv, toOut,
						null, null, null, null, context, null));
		Assert.assertTrue(heads.getMessage(), heads.getMessage().contains("3 heads do not divide"));

		IllegalArgumentException queryOnly = Assert.assertThrows(IllegalArgumentException.class,
				() -> sequenceCrossAttention(1, 5, 2, dim, 2, toQ, toKv, toOut,
						norm, null, null, null, context, null));
		Assert.assertTrue(queryOnly.getMessage(), queryOnly.getMessage().contains("QK-Norm"));

		IllegalArgumentException keyOnly = Assert.assertThrows(IllegalArgumentException.class,
				() -> sequenceCrossAttention(1, 5, 2, dim, 2, toQ, toKv, toOut,
						null, null, norm, null, context, null));
		Assert.assertTrue(keyOnly.getMessage(), keyOnly.getMessage().contains("QK-Norm"));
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
	 * Two residual blocks project their shifts from one timestep embedding, the first from the
	 * embedding's own chain and the second from a {@link BranchBlock} of it. The gradient of the
	 * embedding weight is the sum of the two blocks' contributions.
	 */
	@Test(timeout = 600000)
	public void sharedEmbeddingReceivesTheGradientOfEveryResidualBlock() {
		assertSharedEmbeddingGradient(embedding -> {
			BranchBlock split = embedding.add(new BranchBlock(embedding.getOutputShape()));
			return List.of(embedding, split.append(new SequentialBlock(split.getOutputShape())));
		});
	}

	/**
	 * Every residual block projects its shift on its own branch of the timestep embedding, as those of
	 * the U-Net do, so nothing continues the embedding's own chain. The embedding weight still
	 * receives the sum of the two blocks' contributions.
	 */
	@Test(timeout = 600000)
	public void embeddingReadOnlyThroughBranchesReceivesTheGradientOfEveryResidualBlock() {
		assertSharedEmbeddingGradient(embedding -> List.of(embedding.branch(), embedding.branch()));
	}

	/**
	 * Builds a model of two residual blocks whose shifts are projected from one timestep embedding and
	 * asserts that the gradient of the embedding weight matches finite differences of the whole model.
	 *
	 * @param shiftPoints returns the two sequences the shifts are projected on, given the embedding
	 */
	private void assertSharedEmbeddingGradient(Function<SequentialBlock, List<SequentialBlock>> shiftPoints) {
		Random random = new Random(23);
		int channels = 4;
		TraversalPolicy shape = shape(1, channels, 3, 3);
		TraversalPolicy timeShape = shape(1, 3);
		PackedCollection embedWeight = gaussian(shape(5, 3), random);
		PackedCollection input = gaussian(shape, random);
		PackedCollection time = gaussian(timeShape, random);
		PackedCollection outputGradient = gaussian(shape, random);

		GradientRecorder recorder = new GradientRecorder();
		Model model = new Model(shape, recorder);
		SequentialBlock embedding = new SequentialBlock(timeShape);
		model.addInput(embedding);
		embedding.add(dense(embedWeight));
		List<SequentialBlock> shifts = shiftPoints.apply(embedding);

		for (SequentialBlock shift : shifts) {
			shift.add(silu());
			shift.add(dense(gaussian(shape(channels, 5), random), gaussian(shape(channels), random)));
		}

		for (SequentialBlock shift : shifts) {
			model.add(unetResnetBlock(shape, 2, GROUP_NORM_EPSILON,
					gaussian(shape(channels), random), gaussian(shape(channels), random),
					gaussian(shape(channels, channels, 3, 3), random), gaussian(shape(channels), random), shift,
					gaussian(shape(channels), random), gaussian(shape(channels), random),
					gaussian(shape(channels, channels, 3, 3), random), gaussian(shape(channels), random), null, null));
		}

		try (CompiledModel compiled = model.compile(true, true)) {
			compiled.forward(input, time);
			compiled.backward(outputGradient);

			Evaluable<PackedCollection> loss = multiply(cv(shape, 0), cv(shape, 1)).sum().get();
			DoubleSupplier objective = () ->
					loss.evaluate(compiled.forward(input, time), outputGradient).toDouble();
			double[] numeric = extrapolatedDifferences(embedWeight, 1e-2, objective);
			double[] analytic = recorder.gradientOfSize(numeric.length);
			double magnitude = maxDifference(numeric, new double[numeric.length]);
			double difference = maxDifference(numeric, analytic);
			log("shared embedding: max |numeric|=" + magnitude + " max |diff|=" + difference);
			Assert.assertTrue("the gradient must not be trivially zero", magnitude > 1e-3);
			Assert.assertTrue("the embedding gradient differs by " + difference + " of " + magnitude,
					difference <= 0.02 * magnitude);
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

		assertMatches("upsample", conv2d(upsampleNearest(values(input), 2, 4, 6), 1, 2, 8, 12, values(weight), values(bias), 3, 3, 1, 1),
				run(upsample(shape, weight, bias), input));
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
				attention(values(input), seqLen, values(context), contextLen, values(mask), heads, w.named()),
				run(contextInput -> projectedCrossAttention(1, seqLen, contextLen, heads,
						w.q, null, w.k, null, w.v, null, w.out, w.outBias, contextInput, cp(mask)),
						shape(1, seqLen, dim), input, context));
	}

	/**
	 * Cross-attention without query/key normalization whose keys and values come from one fused
	 * projection, the key rows first, attends exactly as with separate key and value projections:
	 * both forms build the same {@code cross_attention} layer.
	 */
	@Test(timeout = 180000)
	public void fusedCrossAttentionWithoutNormalizationMatchesTheFormula() {
		Random random = new Random(19);
		int seqLen = 5;
		int dim = 4;
		int contextLen = 3;
		int heads = 2;

		PackedCollection input = gaussian(shape(1, seqLen, dim), random);
		PackedCollection context = gaussian(shape(1, contextLen, dim), random);
		AttentionWeights w = new AttentionWeights(random, dim, dim);
		PackedCollection toKv = concat(0, cp(w.k), cp(w.v)).evaluate();
		Assert.assertArrayEquals(new int[] { 2 * dim, dim }, toKv.getShape().extent());

		Map<String, PackedCollection> weights = new HashMap<>();
		w.putInto(weights, "");
		weights.put("to_out.0.bias", new PackedCollection(shape(dim)));
		double[] everyKey = { 1.0, 1.0, 1.0 };

		assertMatches("fused cross attention",
				attention(values(input), seqLen, values(context), contextLen, everyKey, heads, named(weights, "")),
				run(contextInput -> sequenceCrossAttention(1, seqLen, contextLen, dim, heads,
						w.q, toKv, w.out, null, null, null, null, contextInput, null),
						shape(1, seqLen, dim), input, context));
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

		Map<String, PackedCollection> weights = new HashMap<>();
		weights.put("norm.weight", normWeight);
		weights.put("norm.bias", normBias);
		weights.put("proj_in.weight", projIn);
		weights.put("proj_in.bias", projInBias);
		weights.put("proj_out.weight", projOut);
		weights.put("proj_out.bias", projOutBias);
		t.putInto(weights, "transformer_blocks.0.");

		double[] ones = new double[contextLen];
		Arrays.fill(ones, 1.0);
		double[] expected = spatialTransformer(values(input), shape, 2, GROUP_NORM_EPSILON, LAYER_NORM_EPSILON,
				values(context), contextLen, ones, heads, named(weights, ""));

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
				heads, epsilon, t.named());
		double[] defaultEpsilon = transformerBlock(values(input), seqLen, values(context), contextLen, ones,
				heads, LAYER_NORM_EPSILON, t.named());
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
	 * A residual block over a batch of two maps, each with its own timestep shift, gives each entry
	 * the output it has on its own.
	 */
	@Test(timeout = 300000)
	public void resnetBlockComputesBatchEntriesIndependently() {
		Random random = new Random(29);
		int channels = 4;
		PackedCollection norm1Weight = gaussian(shape(channels), random);
		PackedCollection norm1Bias = gaussian(shape(channels), random);
		PackedCollection conv1Weight = gaussian(shape(8, channels, 3, 3), random);
		PackedCollection conv1Bias = gaussian(shape(8), random);
		PackedCollection norm2Weight = gaussian(shape(8), random);
		PackedCollection norm2Bias = gaussian(shape(8), random);
		PackedCollection conv2Weight = gaussian(shape(8, 8, 3, 3), random);
		PackedCollection conv2Bias = gaussian(shape(8), random);
		PackedCollection shortcutWeight = gaussian(shape(8, channels, 1, 1), random);
		PackedCollection shortcutBias = gaussian(shape(8), random);

		assertBatchEntriesIndependent("resnet block", gaussian(shape(2, channels, 4, 4), random),
				gaussian(shape(2, 8), random), (input, shift) ->
						run(shiftInput -> unetResnetBlock(input.getShape(), 2, GROUP_NORM_EPSILON,
								norm1Weight, norm1Bias, conv1Weight, conv1Bias, shiftInput,
								norm2Weight, norm2Bias, conv2Weight, conv2Bias, shortcutWeight, shortcutBias),
								input.getShape(), input, shift));
	}

	/**
	 * A spatial transformer over a batch of two maps, each with its own context, gives each entry the
	 * output it has on its own.
	 */
	@Test(timeout = 300000)
	public void spatialTransformerComputesBatchEntriesIndependently() {
		Random random = new Random(31);
		int channels = 4;
		int contextLen = 3;
		int contextDim = 5;
		PackedCollection normWeight = gaussian(shape(channels), random);
		PackedCollection normBias = gaussian(shape(channels), random);
		PackedCollection projIn = gaussian(shape(channels, channels), random);
		PackedCollection projInBias = gaussian(shape(channels), random);
		PackedCollection projOut = gaussian(shape(channels, channels), random);
		PackedCollection projOutBias = gaussian(shape(channels), random);
		TransformerWeights t = new TransformerWeights(random, channels, contextDim, 8);

		assertBatchEntriesIndependent("spatial transformer", gaussian(shape(2, channels, 2, 3), random),
				gaussian(shape(2, contextLen, contextDim), random), (input, context) -> {
					int batch = input.getShape().length(0);
					return run(contextInput -> unetSpatialTransformer(input.getShape(), 2, GROUP_NORM_EPSILON,
							normWeight, normBias, projIn, projInBias,
							crossAttentionTransformerBlock(batch, 6, contextLen, 2, LAYER_NORM_EPSILON,
									t.norm1Weight, t.norm1Bias, t.self.q, t.self.k, t.self.v, t.self.out, t.self.outBias,
									t.norm2Weight, t.norm2Bias, t.cross.q, t.cross.k, t.cross.v, t.cross.out,
									t.cross.outBias, contextInput, null, t.norm3Weight, t.norm3Bias,
									t.ffIn, t.ffInBias, t.ffOut, t.ffOutBias),
							projOut, projOutBias), input.getShape(), input, context);
				});
	}

	/**
	 * Cross-attention over a batch of two sequences excludes from each entry the context tokens that
	 * entry's own mask row marks as padding, matching the host formula entry by entry.
	 */
	@Test(timeout = 180000)
	public void projectedCrossAttentionMasksEachBatchEntry() {
		Random random = new Random(37);
		int seqLen = 5;
		int dim = 4;
		int contextLen = 3;
		int contextDim = 6;
		int heads = 2;
		PackedCollection input = gaussian(shape(2, seqLen, dim), random);
		PackedCollection context = gaussian(shape(2, contextLen, contextDim), random);
		PackedCollection mask = pack(1.0, 0.0, 1.0, 1.0, 1.0, 0.0).reshape(shape(2, contextLen));
		AttentionWeights w = new AttentionWeights(random, dim, contextDim);

		double[] actual = run(contextInput -> projectedCrossAttention(2, seqLen, contextLen, heads,
				w.q, null, w.k, null, w.v, null, w.out, w.outBias, contextInput, cp(mask)),
				shape(2, seqLen, dim), input, context);
		for (int b = 0; b < 2; b++) {
			assertMatches("cross attention entry " + b,
					attention(entry(values(input), b), seqLen, entry(values(context), b), contextLen,
							entry(values(mask), b), heads, w.named()),
					entry(actual, b));
		}
	}

	/**
	 * Runs a block over a batch of two and over each entry alone, and asserts that each entry has the
	 * same output both ways.
	 *
	 * @param label   what is compared
	 * @param input   the inputs, {@code [2, ...]}
	 * @param operand the second operand of each entry, {@code [2, ...]}
	 * @param block   builds the block for the batch of its arguments and runs it on them
	 */
	private void assertBatchEntriesIndependent(String label, PackedCollection input, PackedCollection operand,
											   BiFunction<PackedCollection, PackedCollection, double[]> block) {
		double[] together = block.apply(input, operand);
		for (int b = 0; b < 2; b++) {
			double[] alone = block.apply(entry(input, b), entry(operand, b));
			assertMatches(label + " entry " + b, alone, entry(together, b));
		}
	}

	/**
	 * A view of one entry of a batch, with a batch dimension of one.
	 *
	 * @param batch the batch
	 * @param index the entry
	 * @return the entry, sharing the memory of the batch
	 */
	private static PackedCollection entry(PackedCollection batch, int index) {
		int[] dims = batch.getShape().extent();
		dims[0] = 1;
		TraversalPolicy shape = new TraversalPolicy(dims);
		return batch.range(shape, index * shape.getTotalSize());
	}

	/**
	 * The values of one entry of a batch of two.
	 *
	 * @param values the values of the batch
	 * @param index  the entry
	 * @return the values of the entry
	 */
	private static double[] entry(double[] values, int index) {
		int size = values.length / 2;
		return Arrays.copyOfRange(values, index * size, (index + 1) * size);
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

		Map<String, PackedCollection> weights = new HashMap<>();
		weights.put("norm1.weight", norm1Weight);
		weights.put("norm1.bias", norm1Bias);
		weights.put("conv1.weight", conv1Weight);
		weights.put("conv1.bias", conv1Bias);
		weights.put("norm2.weight", norm2Weight);
		weights.put("norm2.bias", norm2Bias);
		weights.put("conv2.weight", conv2Weight);
		weights.put("conv2.bias", conv2Bias);
		if (shortcut) {
			weights.put("conv_shortcut.weight", shortcutWeight);
			weights.put("conv_shortcut.bias", shortcutBias);
		}

		TraversalPolicy outShape = shape(1, outChannels, size, size);
		double[] h = resnetBlock(values(input), shape, groups, GROUP_NORM_EPSILON, values(timeShift),
				named(weights, ""));

		assertMatches("resnet block " + inChannels + "->" + outChannels, h, run(shift -> {
			Block block = unetResnetBlock(shape, groups, GROUP_NORM_EPSILON, norm1Weight, norm1Bias,
					conv1Weight, conv1Bias, shift, norm2Weight, norm2Bias, conv2Weight, conv2Bias,
					shortcutWeight, shortcutBias);
			Assert.assertArrayEquals(outShape.extent(), block.getOutputShape().extent());
			return block;
		}, shape, input, timeShift));
	}

	/**
	 * The residual block on the host: {@code skip(x) + conv2(silu(norm2(conv1(silu(norm1(x))) + shift)))},
	 * whose skip path is a 1x1 convolution when the weights hold one and the identity otherwise.
	 *
	 * @param x       the map, {@code [1, inChannels, height, width]}
	 * @param shape   the map shape
	 * @param groups  the number of normalization groups
	 * @param epsilon the epsilon of both group normalizations
	 * @param shift   the per-channel timestep shift, {@code [outChannels]}
	 * @param w       the weights under their module names ({@code norm1.weight}, {@code conv1.weight},
	 *                {@code conv_shortcut.weight}, ...); an absent name yields {@code null}
	 * @return the block's output, {@code [1, outChannels, height, width]}
	 */
	public static double[] resnetBlock(double[] x, TraversalPolicy shape, int groups, double epsilon,
									   double[] shift, Function<String, double[]> w) {
		int inChannels = shape.length(1);
		int height = shape.length(2);
		int width = shape.length(3);
		int outChannels = shift.length;
		int positions = height * width;

		double[] h = silu(GroupNormPrimitiveTest.hostGroupNorm(shape, groups, epsilon, x,
				w.apply("norm1.weight"), w.apply("norm1.bias")));
		h = conv2d(h, 1, inChannels, height, width, w.apply("conv1.weight"), w.apply("conv1.bias"), outChannels, 3, 1, 1);
		for (int i = 0; i < h.length; i++) {
			h[i] += shift[i / positions];
		}

		TraversalPolicy outShape = new TraversalPolicy(1, outChannels, height, width);
		h = silu(GroupNormPrimitiveTest.hostGroupNorm(outShape, groups, epsilon, h,
				w.apply("norm2.weight"), w.apply("norm2.bias")));
		h = conv2d(h, 1, outChannels, height, width, w.apply("conv2.weight"), w.apply("conv2.bias"), outChannels, 3, 1, 1);

		double[] shortcut = w.apply("conv_shortcut.weight");
		double[] skip = shortcut == null ? x
				: conv2d(x, 1, inChannels, height, width, shortcut, w.apply("conv_shortcut.bias"), outChannels, 1, 1, 0);
		return add(h, skip);
	}

	/**
	 * The spatial transformer on the host: the group-normalized map's positions become a sequence,
	 * which a linear input projection, the {@link #transformerBlock transformer block} and a linear
	 * output projection transform, and the result is laid back out as a map and added to the map.
	 *
	 * @param x            the map, {@code [1, channels, height, width]}
	 * @param shape        the map shape
	 * @param groups       the number of normalization groups
	 * @param groupEpsilon the epsilon of the group normalization
	 * @param layerEpsilon the epsilon of the LayerNorms of the transformer block
	 * @param context      the context, {@code [contextLen, contextDim]}
	 * @param contextLen   the number of context tokens
	 * @param mask         one validity value per context token
	 * @param heads        the number of attention heads
	 * @param w            the weights under their module names ({@code norm.weight}, {@code proj_in.weight},
	 *                     {@code transformer_blocks.0.attn1.to_q.weight}, ...)
	 * @return the transformer's output, of the map's shape
	 */
	public static double[] spatialTransformer(double[] x, TraversalPolicy shape, int groups, double groupEpsilon,
											  double layerEpsilon, double[] context, int contextLen, double[] mask,
											  int heads, Function<String, double[]> w) {
		int channels = shape.length(1);
		int positions = shape.length(2) * shape.length(3);
		double[] normalized = GroupNormPrimitiveTest.hostGroupNorm(shape, groups, groupEpsilon, x,
				w.apply("norm.weight"), w.apply("norm.bias"));
		double[] sequence = new double[positions * channels];
		for (int c = 0; c < channels; c++) {
			for (int p = 0; p < positions; p++) {
				sequence[p * channels + c] = normalized[c * positions + p];
			}
		}

		double[] h = linear(sequence, positions, w.apply("proj_in.weight"), w.apply("proj_in.bias"));
		h = transformerBlock(h, positions, context, contextLen, mask, heads, layerEpsilon,
				key -> w.apply("transformer_blocks.0." + key));
		h = linear(h, positions, w.apply("proj_out.weight"), w.apply("proj_out.bias"));

		double[] out = new double[x.length];
		for (int c = 0; c < channels; c++) {
			for (int p = 0; p < positions; p++) {
				out[c * positions + p] = x[c * positions + p] + h[p * channels + c];
			}
		}
		return out;
	}

	/**
	 * Nearest-neighbour 2x upsampling of a {@code [1, channels, height, width]} map on the host: every
	 * position repeated over a 2x2 block.
	 *
	 * @param x        the map
	 * @param channels the channels
	 * @param height   the map height
	 * @param width    the map width
	 * @return the upsampled map, {@code [1, channels, 2 * height, 2 * width]}
	 */
	public static double[] upsampleNearest(double[] x, int channels, int height, int width) {
		double[] out = new double[x.length * 4];
		for (int c = 0; c < channels; c++) {
			for (int h = 0; h < 2 * height; h++) {
				for (int w = 0; w < 2 * width; w++) {
					out[(c * 2 * height + h) * 2 * width + w] = x[(c * height + h / 2) * width + w / 2];
				}
			}
		}
		return out;
	}

	/**
	 * Looks up the values of the weights under {@code prefix} by their names below it.
	 *
	 * @param weights the weights by their full names
	 * @param prefix  the prefix the names are read under
	 * @return the lookup, which yields {@code null} for a name the weights do not hold
	 */
	public static Function<String, double[]> named(Map<String, PackedCollection> weights, String prefix) {
		return key -> {
			PackedCollection weight = weights.get(prefix + key);
			return weight == null ? null : weight.toArray();
		};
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
	 * @param w          the weights under their module names ({@code norm1.weight}, {@code attn1.to_q.weight},
	 *                   {@code ff.net.0.proj.weight}, ...)
	 * @return the transformed sequence
	 */
	public static double[] transformerBlock(double[] x, int seqLen, double[] context, int contextLen,
											double[] mask, int heads, double epsilon, Function<String, double[]> w) {
		double[] selfMask = new double[seqLen];
		Arrays.fill(selfMask, 1.0);

		double[] n = layerNorm(x, seqLen, w.apply("norm1.weight"), w.apply("norm1.bias"), epsilon);
		double[] h = add(x, attention(n, seqLen, n, seqLen, selfMask, heads, key -> w.apply("attn1." + key)));
		n = layerNorm(h, seqLen, w.apply("norm2.weight"), w.apply("norm2.bias"), epsilon);
		h = add(h, attention(n, seqLen, context, contextLen, mask, heads, key -> w.apply("attn2." + key)));
		n = layerNorm(h, seqLen, w.apply("norm3.weight"), w.apply("norm3.bias"), epsilon);

		double[] projected = linear(n, seqLen, w.apply("ff.net.0.proj.weight"), w.apply("ff.net.0.proj.bias"));
		int inner = projected.length / seqLen / 2;
		double[] gated = new double[seqLen * inner];
		for (int s = 0; s < seqLen; s++) {
			for (int i = 0; i < inner; i++) {
				double gate = projected[s * 2 * inner + inner + i];
				double gelu = 0.5 * gate * (1 + AudioEncoderPrimitivesTest.erf(gate / Math.sqrt(2)));
				gated[s * inner + i] = projected[s * 2 * inner + i] * gelu;
			}
		}
		return add(h, linear(gated, seqLen, w.apply("ff.net.2.weight"), w.apply("ff.net.2.bias")));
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
	 * @param w          the projections under their module names ({@code to_q.weight}, {@code to_k.weight},
	 *                   {@code to_v.weight}, {@code to_out.0.weight} and {@code to_out.0.bias})
	 * @return the attention output, {@code [seqLen, dim]}
	 */
	public static double[] attention(double[] x, int seqLen, double[] context, int contextLen,
									 double[] mask, int heads, Function<String, double[]> w) {
		double[] q = linear(x, seqLen, w.apply("to_q.weight"), null);
		double[] k = linear(context, contextLen, w.apply("to_k.weight"), null);
		double[] v = linear(context, contextLen, w.apply("to_v.weight"), null);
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

		return linear(merged, seqLen, w.apply("to_out.0.weight"), w.apply("to_out.0.bias"));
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
	public static double[] conv2d(double[] x, int batch, int inChannels, int height, int width,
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
	public static double[] linear(double[] x, int rows, double[] weight, double[] bias) {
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
	public static double[] silu(double[] x) {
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
	public static double[] add(double[] a, double[] b) {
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

		/**
		 * Records the projections under their module names below {@code prefix}.
		 *
		 * @param weights the weights by name
		 * @param prefix  the prefix of the attention
		 */
		private void putInto(Map<String, PackedCollection> weights, String prefix) {
			weights.put(prefix + "to_q.weight", q);
			weights.put(prefix + "to_k.weight", k);
			weights.put(prefix + "to_v.weight", v);
			weights.put(prefix + "to_out.0.weight", out);
			weights.put(prefix + "to_out.0.bias", outBias);
		}

		/**
		 * The projections by their module names.
		 *
		 * @return the lookup
		 */
		private Function<String, double[]> named() {
			Map<String, PackedCollection> weights = new HashMap<>();
			putInto(weights, "");
			return UNetBlocksTest.named(weights, "");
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

		/**
		 * Records the weights under their module names below {@code prefix}.
		 *
		 * @param weights the weights by name
		 * @param prefix  the prefix of the block
		 */
		private void putInto(Map<String, PackedCollection> weights, String prefix) {
			weights.put(prefix + "norm1.weight", norm1Weight);
			weights.put(prefix + "norm1.bias", norm1Bias);
			self.putInto(weights, prefix + "attn1.");
			weights.put(prefix + "norm2.weight", norm2Weight);
			weights.put(prefix + "norm2.bias", norm2Bias);
			cross.putInto(weights, prefix + "attn2.");
			weights.put(prefix + "norm3.weight", norm3Weight);
			weights.put(prefix + "norm3.bias", norm3Bias);
			weights.put(prefix + "ff.net.0.proj.weight", ffIn);
			weights.put(prefix + "ff.net.0.proj.bias", ffInBias);
			weights.put(prefix + "ff.net.2.weight", ffOut);
			weights.put(prefix + "ff.net.2.bias", ffOutBias);
		}

		/**
		 * The weights by their module names.
		 *
		 * @return the lookup
		 */
		private Function<String, double[]> named() {
			Map<String, PackedCollection> weights = new HashMap<>();
			putInto(weights, "");
			return UNetBlocksTest.named(weights, "");
		}
	}
}
