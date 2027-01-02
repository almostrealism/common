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

package org.almostrealism.ml.audio;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.profile.OperationProfileNode;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.Block;
import org.almostrealism.model.BranchBlock;
import org.almostrealism.model.SequentialBlock;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestProperties;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Tests of {@link LatentDiffusionUNet} on small synthetic weights under the published checkpoint
 * names ({@link LatentDiffusionUNetWeightFixture}), in a configuration with the published topology
 * (four levels, cross-attention on the first three, two residual blocks per encoder level) at a
 * fraction of the width:
 *
 * <ul>
 *   <li>the key mapping reads every published tensor, rejects a missing, misshapen or unknown one,
 *       and the published Tango layout has the published parameter count</li>
 *   <li>the map has the expected shape after every level, and every skip connection the expected
 *       shape, also for a latent whose sizes the levels do not divide</li>
 *   <li>the same inputs give the same output, and changing the context, the timestep or a valid
 *       context token changes it while changing a masked token does not</li>
 *   <li>one sampling step of {@link DiffusionSampler} with {@link DDIMSamplingStrategy} runs the network
 *       and depends on the conditioning</li>
 * </ul>
 */
public class LatentDiffusionUNetTest extends TestSuiteBase implements AllocationTestFeatures {

	/** Seed of the synthetic weights. */
	private static final long WEIGHT_SEED = 41;

	/** The number of context tokens of the small configuration. */
	private static final int CONTEXT_LENGTH = 3;

	/** The features of each context token of the small configuration. */
	private static final int CONTEXT_DIM = 6;

	/**
	 * The blocks on the main path of every encoder level, the middle block and every decoder level of
	 * the small configuration: residual blocks, spatial transformers, resamplers, skip connections and
	 * their joins.
	 */
	private static final int[] BLOCKS_PER_LEVEL = { 8, 8, 8, 4, 3, 7, 10, 10, 9 };

	/** The difference an input change must at least cause in the output. */
	private static final double SENSITIVITY = 1e-4;

	/**
	 * The published topology at a small width: a 4-channel 16x8 latent, levels of 8, 16, 16 and 16
	 * channels with cross-attention on the first three, two residual blocks per level, four
	 * normalization groups, and three context tokens of six features.
	 *
	 * @return the configuration
	 */
	static LatentDiffusionUNetConfig smallConfig() {
		return new LatentDiffusionUNetConfig(4, 4, new int[] { 8, 16, 16, 16 },
				new boolean[] { true, true, true, false }, new int[] { 2, 2, 4, 4 }, 2,
				4, 1e-5, 1e-6, 1e-5, CONTEXT_DIM, CONTEXT_LENGTH, 16, 8, true, 0.0, 1000);
	}

	/**
	 * Every tensor of the layout {@link LatentDiffusionUNetWeightFixture} enumerates is read, and the
	 * Tango layout has the published size. The enumeration is not a published file, so agreement with
	 * a real checkpoint is established only by {@link TangoUNetParityTest}.
	 */
	@Test(timeout = 120000)
	public void keyMappingReadsEveryPublishedWeight() {
		LatentDiffusionUNetConfig config = smallConfig();
		LatentDiffusionUNetWeightFixture layout = new LatentDiffusionUNetWeightFixture(config, false);
		LatentDiffusionUNet unet = new LatentDiffusionUNet(config, new StateDictionary(layout.weights(WEIGHT_SEED)));
		try {
			unet.getModel();
			unet.validateWeights();
		} finally {
			unet.destroy();
		}

		LatentDiffusionUNetWeightFixture tango = new LatentDiffusionUNetWeightFixture(LatentDiffusionUNetConfig.tango(77), false);
		long parameters = tango.parameterCount();
		log("Tango U-Net layout: " + tango.shapes().size() + " tensors, " + parameters + " parameters");
		Assert.assertEquals("The published Tango U-Net has 866M parameters", 866e6, parameters, 1e6);
	}

	/** A missing tensor, a tensor of the wrong size and a tensor the network does not use are rejected. */
	@Test(timeout = 120000)
	public void keyMappingRejectsAMismatchedCheckpoint() {
		LatentDiffusionUNetConfig config = smallConfig();
		String key = "up_blocks.1.attentions.2.transformer_blocks.0.attn2.to_k.weight";

		Map<String, PackedCollection> missing = new LatentDiffusionUNetWeightFixture(config, false).weights(WEIGHT_SEED);
		missing.remove(key);
		IllegalArgumentException error = Assert.assertThrows(IllegalArgumentException.class,
				() -> new LatentDiffusionUNet(config, new StateDictionary(missing)).getModel());
		Assert.assertTrue(error.getMessage(), error.getMessage().contains(key));

		Map<String, PackedCollection> misshapen = new LatentDiffusionUNetWeightFixture(config, false).weights(WEIGHT_SEED);
		misshapen.put(key, new PackedCollection(shape(16, CONTEXT_DIM + 1)));
		error = Assert.assertThrows(IllegalArgumentException.class,
				() -> new LatentDiffusionUNet(config, new StateDictionary(misshapen)).getModel());
		Assert.assertTrue(error.getMessage(), error.getMessage().contains(key));

		Map<String, PackedCollection> extra = new LatentDiffusionUNetWeightFixture(config, false).weights(WEIGHT_SEED);
		extra.put("down_blocks.3.attentions.0.norm.weight", new PackedCollection(shape(16)));
		LatentDiffusionUNet unet = new LatentDiffusionUNet(config, new StateDictionary(extra));
		unet.getModel();
		IllegalStateException unread = Assert.assertThrows(IllegalStateException.class, unet::validateWeights);
		Assert.assertTrue(unread.getMessage(), unread.getMessage().contains("down_blocks.3.attentions.0.norm.weight"));
	}

	/**
	 * The map halves at every encoder level boundary and doubles at every decoder level boundary,
	 * and the twelve skip connections have the shapes of the encoder stages that saved them.
	 */
	@Test(timeout = 120000)
	public void shapesThroughEveryResolution() {
		LatentDiffusionUNet unet = new LatentDiffusionUNet(smallConfig(),
				new StateDictionary(new LatentDiffusionUNetWeightFixture(smallConfig(), false).weights(WEIGHT_SEED)));
		try {
			unet.getModel();

			int[][] levels = {
					{ 8, 8, 4 }, { 16, 4, 2 }, { 16, 2, 1 }, { 16, 2, 1 },
					{ 16, 2, 1 },
					{ 16, 4, 2 }, { 16, 8, 4 }, { 16, 16, 8 }, { 8, 16, 8 } };

			int[][] skips = {
					{ 8, 16, 8 }, { 8, 16, 8 }, { 8, 16, 8 }, { 8, 8, 4 },
					{ 16, 8, 4 }, { 16, 8, 4 }, { 16, 4, 2 },
					{ 16, 4, 2 }, { 16, 4, 2 }, { 16, 2, 1 },
					{ 16, 2, 1 }, { 16, 2, 1 } };
			assertPathShapes(unet, BLOCKS_PER_LEVEL, levels, skips);
		} finally {
			unet.destroy();
		}
	}

	/**
	 * A latent whose sizes are not divisible by the down-sampling factor runs: the encoder rounds
	 * 13x7 up to 7x4, 4x2 and 2x1, the decoder returns through the same sizes, so every skip
	 * connection joins a map of its own size, and the output has the latent's shape and is finite.
	 */
	@Test(timeout = 900000)
	public void oddLatentReturnsThroughTheEncoderSizes() {
		LatentDiffusionUNetConfig config = new LatentDiffusionUNetConfig(4, 4, new int[] { 8, 16, 16, 16 },
				new boolean[] { true, true, true, false }, new int[] { 2, 2, 4, 4 }, 2,
				4, 1e-5, 1e-6, 1e-5, CONTEXT_DIM, CONTEXT_LENGTH, 13, 7, true, 0.0, 1000);
		LatentDiffusionUNet unet = new LatentDiffusionUNet(config,
				new StateDictionary(new LatentDiffusionUNetWeightFixture(config, false).weights(WEIGHT_SEED)));

		try {
			Random random = new Random(13);
			PackedCollection x = new PackedCollection(unet.getLatentShape()).randnFill(random);
			PackedCollection context = new PackedCollection(shape(1, CONTEXT_LENGTH, CONTEXT_DIM)).randnFill(random);
			PackedCollection output = unet.forward(x, pack(0.4).reshape(shape(1, 1)), context, null);

			int[][] levels = {
					{ 8, 7, 4 }, { 16, 4, 2 }, { 16, 2, 1 }, { 16, 2, 1 },
					{ 16, 2, 1 },
					{ 16, 4, 2 }, { 16, 7, 4 }, { 16, 13, 7 }, { 8, 13, 7 } };

			int[][] skips = {
					{ 8, 13, 7 }, { 8, 13, 7 }, { 8, 13, 7 }, { 8, 7, 4 },
					{ 16, 7, 4 }, { 16, 7, 4 }, { 16, 4, 2 },
					{ 16, 4, 2 }, { 16, 4, 2 }, { 16, 2, 1 },
					{ 16, 2, 1 }, { 16, 2, 1 } };
			assertPathShapes(unet, BLOCKS_PER_LEVEL, levels, skips);

			Assert.assertArrayEquals(new int[] { 1, 4, 13, 7 }, output.getShape().extent());
			double[] values = output.toArray();
			for (double v : values) Assert.assertTrue("output must be finite", Double.isFinite(v));
			Assert.assertTrue("output must not vanish", maxAbs(values) > SENSITIVITY);
		} finally {
			unet.destroy();
		}
	}

	/**
	 * The network is deterministic, and the context, the timestep and every valid context token
	 * reach the output, while a token the context marks as padding does not. The mask belongs to the
	 * context it came with: another mask for the same features changes the output, and only for the
	 * call that was given it.
	 */
	@Test(timeout = 900000)
	public void conditioningReachesTheOutput() {
		LatentDiffusionUNetConfig config = smallConfig().withContextMask();
		PackedCollection mask = pack(1.0, 1.0, 0.0);
		LatentDiffusionUNet unet = new LatentDiffusionUNet(config,
				new StateDictionary(new LatentDiffusionUNetWeightFixture(config, false).weights(WEIGHT_SEED)));

		try {
			Random random = new Random(7);
			PackedCollection x = new PackedCollection(unet.getLatentShape()).randnFill(random);
			PackedCollection t = pack(0.4).reshape(shape(1, 1));
			PackedCollection context = new PackedCollection(shape(1, CONTEXT_LENGTH, CONTEXT_DIM)).randnFill(random);

			long start = System.currentTimeMillis();
			unet.compile(null);
			log("Small U-Net compiled in " + (System.currentTimeMillis() - start) + " ms");

			PackedCollection prompt = masked(unet, context, mask);
			double[] reference = run(unet, x, t, prompt);
			Assert.assertEquals(unet.getLatentShape().getTotalSize(), reference.length);
			for (double v : reference) Assert.assertTrue("output must be finite", Double.isFinite(v));
			Assert.assertTrue("output must not vanish", maxAbs(reference) > SENSITIVITY);

			Assert.assertArrayEquals("changing nothing changes nothing", reference, run(unet, x, t, prompt), 0.0);

			PackedCollection otherContext = new PackedCollection(context.getShape()).randnFill(new Random(8));
			assertChanged("a different context", reference, run(unet, x, t, masked(unet, otherContext, mask)));
			assertChanged("a different timestep", reference, run(unet, x, pack(0.9).reshape(shape(1, 1)), prompt));

			PackedCollection validTokenChanged = withToken(context, 1, new Random(9));
			assertChanged("a different valid token", reference, run(unet, x, t, masked(unet, validTokenChanged, mask)));

			PackedCollection maskedTokenChanged = withToken(context, 2, new Random(10));
			Assert.assertArrayEquals("a masked token must not reach the output",
					reference, run(unet, x, t, masked(unet, maskedTokenChanged, mask)), 1e-6);

			assertChanged("a different mask", reference,
					run(unet, x, t, masked(unet, context, pack(1.0, 1.0, 1.0))));
			Assert.assertArrayEquals("a mask applies only to the context it came with",
					reference, run(unet, x, t, prompt), 0.0);
			Assert.assertThrows("a context without its mask is rejected", IllegalArgumentException.class,
					() -> unet.forward(x, t, context, null));
		} finally {
			unet.destroy();
		}
	}

	/**
	 * A context mask widens every context token by its validity, which {@link
	 * LatentDiffusionUNet#maskedContext} writes after the token's features; a network without one
	 * refuses to join a mask. The mask and the class conditioning are kept by each other's copy.
	 */
	@Test(timeout = 60000)
	public void maskedContextAppendsEachTokensValidity() {
		LatentDiffusionUNet unmasked = new LatentDiffusionUNet(smallConfig(), null);
		LatentDiffusionUNet unet = new LatentDiffusionUNet(smallConfig().withContextMask(), null);
		PackedCollection features = new PackedCollection(shape(1, CONTEXT_LENGTH, CONTEXT_DIM)).randnFill(new Random(17));
		PackedCollection mask = pack(1.0, 0.0, 1.0);

		Assert.assertArrayEquals(new int[] { 1, CONTEXT_LENGTH, CONTEXT_DIM }, unmasked.getContextShape().extent());
		Assert.assertThrows(IllegalStateException.class, () -> unmasked.maskedContext(cp(features), cp(mask)));

		PackedCollection context = masked(unet, features, mask);
		Assert.assertArrayEquals(new int[] { 1, CONTEXT_LENGTH, CONTEXT_DIM + 1 }, unet.getContextShape().extent());
		Assert.assertArrayEquals(unet.getContextShape().extent(), context.getShape().extent());

		double[] values = context.toArray();
		double[] expected = features.toArray();
		for (int token = 0; token < CONTEXT_LENGTH; token++) {
			for (int i = 0; i < CONTEXT_DIM; i++) {
				Assert.assertEquals("feature " + i + " of token " + token,
						expected[token * CONTEXT_DIM + i], values[token * (CONTEXT_DIM + 1) + i], 0.0);
			}
			Assert.assertEquals("validity of token " + token, token == 1 ? 0.0 : 1.0,
					values[token * (CONTEXT_DIM + 1) + CONTEXT_DIM], 0.0);
		}

		Assert.assertArrayEquals("the traversal axis of the features does not matter", values,
				unet.maskedContext(cp(features).traverse(2), cp(mask.reshape(shape(1, CONTEXT_LENGTH))))
						.evaluate().toArray(), 0.0);

		LatentDiffusionUNetConfig maskFirst = smallConfig().withContextMask().withClassEmbedding(5, true);
		LatentDiffusionUNetConfig maskLast = smallConfig().withClassEmbedding(5, true).withContextMask();
		for (LatentDiffusionUNetConfig config : new LatentDiffusionUNetConfig[] { maskFirst, maskLast }) {
			Assert.assertTrue(config.hasContextMask());
			Assert.assertEquals(5, config.getClassEmbedInputDim());
			Assert.assertTrue(config.isClassEmbeddingsConcat());
		}
	}

	/**
	 * Features and masks of another layout are refused by name even when they hold as many values as
	 * the context needs: transposed features, features without their batch axis, and a mask as a
	 * column or as a bare vector.
	 */
	@Test(timeout = 60000)
	public void maskedContextRejectsAnotherLayout() {
		LatentDiffusionUNet unet = new LatentDiffusionUNet(smallConfig().withContextMask(), null);
		PackedCollection features = new PackedCollection(shape(1, CONTEXT_LENGTH, CONTEXT_DIM));
		PackedCollection mask = new PackedCollection(shape(1, CONTEXT_LENGTH));

		for (TraversalPolicy layout : List.of(shape(1, CONTEXT_DIM, CONTEXT_LENGTH), shape(CONTEXT_LENGTH, CONTEXT_DIM))) {
			IllegalArgumentException error = Assert.assertThrows(IllegalArgumentException.class,
					() -> unet.maskedContext(cp(new PackedCollection(layout)), cp(mask)));
			Assert.assertTrue(error.getMessage(), error.getMessage().startsWith("context features"));
		}

		for (TraversalPolicy layout : List.of(shape(CONTEXT_LENGTH, 1), shape(CONTEXT_LENGTH))) {
			IllegalArgumentException error = Assert.assertThrows(IllegalArgumentException.class,
					() -> unet.maskedContext(cp(features), cp(new PackedCollection(layout))));
			Assert.assertTrue(error.getMessage(), error.getMessage().startsWith("context mask"));
		}
	}

	/**
	 * A configuration whose channels, heads or normalization groups are zero, negative or do not
	 * divide evenly, whose per-level arrays differ in length, or which has no level at all, is
	 * refused as an illegal argument.
	 */
	@Test(timeout = 60000)
	public void configurationRejectsInvalidLevels() {
		assertConfigurationRejected("needs positive", new int[] { 8, 16 }, new int[] { 2, 0 }, 4);
		assertConfigurationRejected("needs positive", new int[] { 8, 16 }, new int[] { -2, 2 }, 4);
		assertConfigurationRejected("needs positive", new int[] { 8, 16 }, new int[] { 2, 2 }, 0);
		assertConfigurationRejected("needs positive", new int[] { 0, 16 }, new int[] { 2, 2 }, 4);
		assertConfigurationRejected("not divisible", new int[] { 8, 16 }, new int[] { 2, 3 }, 4);
		assertConfigurationRejected("not divisible", new int[] { 8, 16 }, new int[] { 2, 2 }, 3);
		assertConfigurationRejected("Every resolution level", new int[] { 8, 16 }, new int[] { 2 }, 4);
		assertConfigurationRejected("Every resolution level", new int[0], new int[0], 4);
	}

	/**
	 * Asserts that a two-level configuration is refused with an {@link IllegalArgumentException}.
	 *
	 * @param reason     what the message must contain
	 * @param channels   the channels of each level
	 * @param heads      the attention heads of each level
	 * @param normGroups the normalization groups
	 */
	private static void assertConfigurationRejected(String reason, int[] channels, int[] heads, int normGroups) {
		boolean[] crossAttention = new boolean[channels.length];
		Arrays.fill(crossAttention, true);
		IllegalArgumentException error = Assert.assertThrows(IllegalArgumentException.class,
				() -> new LatentDiffusionUNetConfig(4, 4, channels, crossAttention, heads, 2,
						normGroups, 1e-5, 1e-6, 1e-5, CONTEXT_DIM, CONTEXT_LENGTH, 16, 8, true, 0.0, 1000));
		Assert.assertTrue(error.getMessage(), error.getMessage().contains(reason));
	}

	/**
	 * Each pass of a guided step excludes the padding of the prompt it is conditioned on. The null
	 * prompt has one token and the intended prompt two, so the second token of the null context is
	 * padding although the second token of the intended context is not: replacing it leaves the
	 * guided sample unchanged, while replacing a token of either prompt changes it.
	 */
	@Test(timeout = 900000)
	public void guidedPassesApplyTheirOwnMask() {
		LatentDiffusionUNetConfig config = smallConfig().withContextMask();
		LatentDiffusionUNet unet = new LatentDiffusionUNet(config,
				new StateDictionary(new LatentDiffusionUNetWeightFixture(config, false).weights(WEIGHT_SEED)));

		try {
			PackedCollection mask = pack(1.0, 1.0, 0.0);
			PackedCollection nullMask = pack(1.0, 0.0, 0.0);
			PackedCollection features = new PackedCollection(shape(1, CONTEXT_LENGTH, CONTEXT_DIM)).randnFill(new Random(11));
			PackedCollection nullFeatures = new PackedCollection(features.getShape()).randnFill(new Random(12));
			PackedCollection prompt = masked(unet, features, mask);
			PackedCollection nullPrompt = masked(unet, nullFeatures, nullMask);

			double[] guided = guidedSample(unet, prompt, nullPrompt);
			Assert.assertArrayEquals("the null prompt's padding must not reach the sample", guided,
					guidedSample(unet, prompt, masked(unet, withToken(nullFeatures, 1, new Random(13)), nullMask)), 1e-6);
			assertChanged("the null prompt's token", guided,
					guidedSample(unet, prompt, masked(unet, withToken(nullFeatures, 0, new Random(14)), nullMask)));
			assertChanged("the intended prompt's second token", guided,
					guidedSample(unet, masked(unet, withToken(features, 1, new Random(15)), mask), nullPrompt));
		} finally {
			unet.destroy();
		}
	}

	/**
	 * One DDIM step of the framework's sampler runs the network on the noise and returns a finite
	 * latent of the network's shape that depends on the conditioning.
	 */
	@Test(timeout = 900000)
	public void oneSamplerStep() {
		LatentDiffusionUNetConfig config = smallConfig();
		LatentDiffusionUNet unet = new LatentDiffusionUNet(config,
				new StateDictionary(new LatentDiffusionUNetWeightFixture(config, false).weights(WEIGHT_SEED)));

		try {
			DiffusionSampler sampler = new DiffusionSampler(unet,
					new DDIMSamplingStrategy(new DiffusionNoiseScheduler(config.getTrainTimesteps(), new Random(3))),
					config.getTrainTimesteps(), unet.getLatentShape())
					.setNumInferenceSteps(1).setVerbose(false);

			PackedCollection context = new PackedCollection(shape(1, CONTEXT_LENGTH, CONTEXT_DIM)).randnFill(new Random(11));
			PackedCollection otherContext = new PackedCollection(context.getShape()).randnFill(new Random(12));

			double[] latent = sampler.sample(5, context, null).toArray();
			Assert.assertEquals(unet.getLatentShape().getTotalSize(), latent.length);
			for (double v : latent) Assert.assertTrue("latent must be finite", Double.isFinite(v));

			assertChanged("the sampled latent must depend on the context",
					latent, sampler.sample(5, otherContext, null).toArray());
			Assert.assertArrayEquals("the same seed and context must sample the same latent",
					latent, sampler.sample(5, context, null).toArray(), 0.0);
		} finally {
			unet.destroy();
		}
	}

	/**
	 * Measures one denoising step of the network at the published Tango size (the 866M-parameter
	 * U-Net on the 8x256x16 latent of 10.24 seconds of audio, 16 context tokens): the time to build
	 * and compile it, the distinct kernels compiled and the kernels dispatched by one step, the time
	 * of the first and of a second step, and the device memory held after compilation and after
	 * the step. The weights are the synthetic ones of {@link LatentDiffusionUNetWeightFixture}, so the
	 * output, which must have the latent's shape, be finite and not vanish, has passed through every
	 * layer. The network held about 4.9 GiB of device memory on the GPU host and 9.7 GiB on the
	 * CPU-only host it was measured on, so the test needs {@code AR_HARDWARE_MEMORY_SCALE=7} and
	 * {@code -XX:MaxDirectMemorySize=16g}, which the CI lanes that run this module set.
	 *
	 * @throws IOException if the profile cannot be saved
	 */
	@Test(timeout = 2400000)
	@TestDepth(3)
	@TestProperties(longRunning = true)
	public void tangoDenoisingStepMeasurement() throws IOException {
		LatentDiffusionUNetConfig config = LatentDiffusionUNetConfig.tango(16);
		OperationProfileNode profile = initKernelMetrics(new OperationProfileNode("tango_unet_step"));
		LatentDiffusionUNet unet = new LatentDiffusionUNet(config,
				new StateDictionary(new LatentDiffusionUNetWeightFixture(config, false).weights(WEIGHT_SEED)));

		try {
			long memoryBefore = allocatedMemory();
			long start = System.currentTimeMillis();
			unet.compile(profile);
			long compileMillis = System.currentTimeMillis() - start;
			long memoryCompiled = allocatedMemory();

			PackedCollection x = new PackedCollection(unet.getLatentShape()).randnFill(new Random(1));
			PackedCollection t = pack(0.5).reshape(shape(1, 1));
			PackedCollection features = new PackedCollection(
					shape(1, config.getContextLength(), config.getCrossAttentionDim())).randnFill(new Random(2));
			PackedCollection context = masked(unet, features,
					new PackedCollection(shape(config.getContextLength())).fill(1.0));

			long runsBefore = profile.getRunCount();
			start = System.currentTimeMillis();
			double[] output = run(unet, x, t, context);
			long stepMillis = System.currentTimeMillis() - start;
			long dispatches = profile.getRunCount() - runsBefore;
			long memoryStep = allocatedMemory();

			start = System.currentTimeMillis();
			run(unet, x, t, context);
			long secondStepMillis = System.currentTimeMillis() - start;

			log("tangoCompileMillis=" + compileMillis + " tangoStepMillis=" + stepMillis
					+ " tangoSecondStepMillis=" + secondStepMillis
					+ " tangoKernelsCompiled=" + profile.getOperationSources().size()
					+ " tangoKernelDispatches=" + dispatches
					+ " tangoDeviceMiBBefore=" + memoryBefore / (1 << 20)
					+ " tangoDeviceMiBCompiled=" + memoryCompiled / (1 << 20)
					+ " tangoDeviceMiBAfterStep=" + memoryStep / (1 << 20));

			Assert.assertEquals(unet.getLatentShape().getTotalSize(), output.length);
			for (double v : output) Assert.assertTrue("output must be finite", Double.isFinite(v));
			Assert.assertTrue("output must not vanish", maxAbs(output) > SENSITIVITY);
		} finally {
			Hardware.getLocalHardware().clearProfile();
			unet.destroy();
			profile.save("results/tango_unet_step.xml");
		}
	}

	/**
	 * Runs the network and copies its output, which the network overwrites on its next call.
	 *
	 * @param unet    the network
	 * @param x       the latent
	 * @param t       the timestep
	 * @param context the context
	 * @return the output values
	 */
	private static double[] run(LatentDiffusionUNet unet, PackedCollection x, PackedCollection t,
								PackedCollection context) {
		return unet.forward(x, t, context, null).toArray();
	}

	/**
	 * Joins the features of a prompt and its mask into the network's context.
	 *
	 * @param unet     the network
	 * @param features the features of every token
	 * @param mask     the validity of every token
	 * @return the context
	 */
	private PackedCollection masked(LatentDiffusionUNet unet, PackedCollection features, PackedCollection mask) {
		return unet.maskedContext(cp(features), cp(mask.reshape(shape(1, CONTEXT_LENGTH)))).evaluate();
	}

	/**
	 * Samples one DDIM step with classifier-free guidance.
	 *
	 * @param unet        the network
	 * @param context     the context of the intended prompt
	 * @param nullContext the context of the null prompt
	 * @return the values of the sampled latent
	 */
	private static double[] guidedSample(LatentDiffusionUNet unet, PackedCollection context,
										 PackedCollection nullContext) {
		int trainTimesteps = unet.getConfig().getTrainTimesteps();
		return new DiffusionSampler(unet,
				new DDIMSamplingStrategy(new DiffusionNoiseScheduler(trainTimesteps, new Random(3))),
				trainTimesteps, unet.getLatentShape())
				.setNumInferenceSteps(1).setVerbose(false)
				.setGuidance(new ClassifierFreeGuidance(3.0, 0.0), nullContext, null)
				.sample(5, context, null).toArray();
	}

	/**
	 * Returns a copy of {@code context} with one token replaced by Gaussian values.
	 *
	 * @param context the context
	 * @param token   the token to replace
	 * @param random  the generator
	 * @return the changed context
	 */
	private PackedCollection withToken(PackedCollection context, int token, Random random) {
		PackedCollection noise = new PackedCollection(context.getShape()).randnFill(random);
		CollectionProducer selected = equals(integers(0, CONTEXT_LENGTH), c(token), c(1.0), c(0.0))
				.repeat(CONTEXT_DIM).reshape(context.getShape());
		return cp(context).add(cp(noise).subtract(cp(context)).multiply(selected)).evaluate();
	}

	/**
	 * Asserts that two outputs differ by more than {@link #SENSITIVITY} somewhere.
	 *
	 * @param what     the change that was made
	 * @param expected the output before the change
	 * @param actual   the output after it
	 */
	static void assertChanged(String what, double[] expected, double[] actual) {
		double difference = 0;
		for (int i = 0; i < expected.length; i++) {
			difference = Math.max(difference, Math.abs(expected[i] - actual[i]));
		}
		Assert.assertTrue(what + " must change the output (largest difference " + difference + ")",
				difference > SENSITIVITY);
	}

	/**
	 * The largest magnitude of the values.
	 *
	 * @param values the values
	 * @return the largest magnitude
	 */
	static double maxAbs(double[] values) {
		double max = 0;
		for (double v : values) max = Math.max(max, Math.abs(v));
		return max;
	}

	/**
	 * Asserts the shapes the assembled network has along its main path, read from the output shapes
	 * of the blocks it is made of. The path is the input convolution and its skip connection, the
	 * blocks of every level, and the output stage; a skip connection is a {@link BranchBlock}.
	 *
	 * @param unet           the network
	 * @param blocksPerLevel the blocks of every encoder level, the middle block and every decoder level
	 * @param levels         the channels, height and width after each of them
	 * @param skips          the channels, height and width of every skip connection, in encoder order
	 */
	static void assertPathShapes(LatentDiffusionUNet unet, int[] blocksPerLevel, int[][] levels, int[][] skips) {
		List<Block> path = ((SequentialBlock) unet.getModel().lastBlock()).getBlocks();
		Assert.assertEquals("blocks on the main path", 2 + IntStream.of(blocksPerLevel).sum() + 1, path.size());

		List<TraversalPolicy> levelShapes = new ArrayList<>();
		int end = 2;
		for (int blocks : blocksPerLevel) {
			end += blocks;
			levelShapes.add(path.get(end - 1).getOutputShape());
		}

		assertShapes("level", levels, levelShapes);
		assertShapes("skip", skips, path.stream().filter(BranchBlock.class::isInstance)
				.map(Block::getOutputShape).collect(Collectors.toList()));
	}

	/**
	 * Asserts that every shape is {@code [1, channels, height, width]} as listed.
	 *
	 * @param what     what the shapes are
	 * @param expected the channels, height and width of every shape
	 * @param actual   the shapes
	 */
	static void assertShapes(String what, int[][] expected, List<TraversalPolicy> actual) {
		Assert.assertEquals(what + " count", expected.length, actual.size());
		for (int i = 0; i < expected.length; i++) {
			Assert.assertArrayEquals(what + " " + i, new int[] { 1, expected[i][0], expected[i][1], expected[i][2] },
					actual.get(i).extent());
		}
	}
}
