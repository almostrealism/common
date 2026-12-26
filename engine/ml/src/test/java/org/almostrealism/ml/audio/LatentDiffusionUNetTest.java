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
import java.util.HashMap;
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
 *       shape</li>
 *   <li>the same inputs give the same output, and changing the context, the timestep or a valid
 *       context token changes it while changing a masked token does not</li>
 *   <li>the output matches a double-precision host evaluation of the module's description, and a
 *       global conditioning, which the U-Net does not have, is refused</li>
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
	 * The difference an input change must at least cause in the output, whose largest magnitude is
	 * about 2.5: far above single-precision rounding, and far below the 0.4 to 1.8 the changes cause.
	 */
	private static final double SENSITIVITY = 1e-2;

	/**
	 * Agreement required between the single-precision network and the double-precision host reference,
	 * relative to the largest reference magnitude. Single-precision rounding through the small network
	 * is a few parts in a million, so this leaves a margin of about five over it: a small systematic
	 * error shows, as well as a misplaced weight, skip connection or mask, which changes the output at
	 * the scale of the activations.
	 */
	private static final double REFERENCE_TOLERANCE = 2e-5;

	/** The number of tensors of the 1024-feature-context Stable Diffusion U-Net, which Tango shares. */
	private static final int TANGO_TENSORS = 686;

	/**
	 * The parameters of the published Tango U-Net: the 865,910,724 of the Stable Diffusion U-Net with a
	 * 1024-feature context and 4 latent channels, and the 23,044 that 4 more channels add to the first
	 * convolution (320 x 4 x 9) and the last (4 x 320 x 9 weights and 4 biases).
	 */
	private static final long TANGO_PARAMETERS = 865_910_724L + 23_044L;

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

	/** Every published tensor is read, and the published Tango layout has its published size. */
	@Test(timeout = 120000)
	public void keyMappingReadsEveryPublishedWeight() {
		LatentDiffusionUNetConfig config = smallConfig();
		LatentDiffusionUNetWeightFixture layout = new LatentDiffusionUNetWeightFixture(config);
		LatentDiffusionUNet unet = new LatentDiffusionUNet(config, new StateDictionary(layout.weights(WEIGHT_SEED)));
		try {
			unet.getModel();
			unet.getStateDictionary().requireAllRead("the U-Net");
		} finally {
			unet.destroy();
		}

		LatentDiffusionUNetWeightFixture tango = new LatentDiffusionUNetWeightFixture(LatentDiffusionUNetConfig.tango(77));
		long parameters = tango.parameterCount();
		log("Tango U-Net layout: " + tango.shapes().size() + " tensors, " + parameters + " parameters");
		Assert.assertEquals("tensors of the published Tango U-Net", TANGO_TENSORS, tango.shapes().size());
		Assert.assertEquals("parameters of the published Tango U-Net", TANGO_PARAMETERS, parameters);
	}

	/** A missing tensor, a tensor of the wrong size and a tensor the network does not use are rejected. */
	@Test(timeout = 120000)
	public void keyMappingRejectsAMismatchedCheckpoint() {
		LatentDiffusionUNetConfig config = smallConfig();
		String key = "up_blocks.1.attentions.2.transformer_blocks.0.attn2.to_k.weight";

		Map<String, PackedCollection> missing = new LatentDiffusionUNetWeightFixture(config).weights(WEIGHT_SEED);
		missing.remove(key);
		IllegalArgumentException error = Assert.assertThrows(IllegalArgumentException.class,
				() -> new LatentDiffusionUNet(config, new StateDictionary(missing)).getModel());
		Assert.assertTrue(error.getMessage(), error.getMessage().contains(key));

		Map<String, PackedCollection> misshapen = new LatentDiffusionUNetWeightFixture(config).weights(WEIGHT_SEED);
		misshapen.put(key, new PackedCollection(shape(16, CONTEXT_DIM + 1)));
		error = Assert.assertThrows(IllegalArgumentException.class,
				() -> new LatentDiffusionUNet(config, new StateDictionary(misshapen)).getModel());
		Assert.assertTrue(error.getMessage(), error.getMessage().contains(key));

		Map<String, PackedCollection> extra = new LatentDiffusionUNetWeightFixture(config).weights(WEIGHT_SEED);
		extra.put("down_blocks.3.attentions.0.norm.weight", new PackedCollection(shape(16)));
		LatentDiffusionUNet unet = new LatentDiffusionUNet(config, new StateDictionary(extra));
		unet.getModel();
		IllegalStateException unread = Assert.assertThrows(IllegalStateException.class,
				() -> unet.getStateDictionary().requireAllRead("the U-Net"));
		Assert.assertTrue(unread.getMessage(), unread.getMessage().contains("down_blocks.3.attentions.0.norm.weight"));
	}

	/** The U-Net has no use for freshly allocated weights, so both constructors refuse a missing dictionary. */
	@Test(timeout = 60000)
	public void constructionRequiresADictionary() {
		LatentDiffusionUNetConfig config = smallConfig();
		IllegalArgumentException error = Assert.assertThrows(IllegalArgumentException.class,
				() -> new LatentDiffusionUNet(config, null));
		Assert.assertTrue(error.getMessage(), error.getMessage().contains("StateDictionary"));
		Assert.assertThrows(IllegalArgumentException.class, () -> new LatentDiffusionUNet(config, null, null));
	}

	/**
	 * A configuration is refused, with a message naming the fault, when its per-level arrays are empty
	 * or differ in length, when a level's channels do not divide among its heads or the normalization
	 * groups (or there are none of either), and when the latent cannot be halved at every level
	 * boundary. The configuration each case departs from by one argument is accepted.
	 */
	@Test(timeout = 60000)
	public void configurationRefusesAnInconsistentArchitecture() {
		int[] channels = { 8, 16 };
		int[] heads = { 2, 4 };
		boolean[] attention = { true, false };
		Assert.assertEquals(2, config(channels, attention, heads, 4, 6, 2).getLevels());

		assertConfigRefused("Every resolution level", new int[0], new boolean[0], new int[0], 4, 6, 2);
		assertConfigRefused("Every resolution level", channels, new boolean[] { true }, heads, 4, 6, 2);
		assertConfigRefused("Every resolution level", channels, attention, new int[] { 2 }, 4, 6, 2);
		assertConfigRefused("Level 1", channels, attention, new int[] { 2, 3 }, 4, 6, 2);
		assertConfigRefused("Level 0", channels, attention, heads, 16, 6, 2);
		assertConfigRefused("at least one", channels, attention, new int[] { 2, 0 }, 4, 6, 2);
		assertConfigRefused("at least one", channels, attention, heads, 0, 6, 2);
		assertConfigRefused("cannot be halved 1 times", channels, attention, heads, 4, 5, 2);
		assertConfigRefused("cannot be halved 1 times", channels, attention, heads, 4, 6, 3);
	}

	/**
	 * Creates a configuration with one residual block per level and the given architecture.
	 *
	 * @param channels  the channels of each level
	 * @param attention whether each level has cross-attention
	 * @param heads     the attention heads of each level
	 * @param groups    the normalization groups
	 * @param height    the latent height
	 * @param width     the latent width
	 * @return the configuration
	 */
	private static LatentDiffusionUNetConfig config(int[] channels, boolean[] attention, int[] heads,
													int groups, int height, int width) {
		return new LatentDiffusionUNetConfig(4, 4, channels, attention, heads, 1, groups,
				1e-5, 1e-6, 1e-5, CONTEXT_DIM, CONTEXT_LENGTH, height, width, true, 0.0, 1000);
	}

	/**
	 * Asserts that {@link #config} refuses an architecture with a message containing the given text.
	 *
	 * @param message   the text the failure message must contain
	 * @param channels  the channels of each level
	 * @param attention whether each level has cross-attention
	 * @param heads     the attention heads of each level
	 * @param groups    the normalization groups
	 * @param height    the latent height
	 * @param width     the latent width
	 */
	private static void assertConfigRefused(String message, int[] channels, boolean[] attention, int[] heads,
											int groups, int height, int width) {
		IllegalArgumentException error = Assert.assertThrows(IllegalArgumentException.class,
				() -> config(channels, attention, heads, groups, height, width));
		Assert.assertTrue(error.getMessage(), error.getMessage().contains(message));
	}

	/** A context mask must hold one value per context token: one more or one fewer is refused. */
	@Test(timeout = 60000)
	public void constructionRefusesAMaskOfAnotherLength() {
		LatentDiffusionUNetConfig config = smallConfig();
		StateDictionary weights = new StateDictionary(new HashMap<>());
		for (int length : new int[] { CONTEXT_LENGTH - 1, CONTEXT_LENGTH + 1 }) {
			PackedCollection mask = new PackedCollection(shape(1, length));
			IllegalArgumentException error = Assert.assertThrows(IllegalArgumentException.class,
					() -> new LatentDiffusionUNet(config, weights, mask));
			Assert.assertTrue(error.getMessage(), error.getMessage().contains("context mask"));
		}
	}

	/** The U-Net always cross-attends, so a forward call without a context is refused before anything is built. */
	@Test(timeout = 60000)
	public void forwardRequiresTheContext() {
		LatentDiffusionUNet unet = new LatentDiffusionUNet(smallConfig(), new StateDictionary(new HashMap<>()));
		try {
			PackedCollection x = new PackedCollection(unet.getLatentShape());
			PackedCollection t = pack(0.4).reshape(shape(1, 1));
			IllegalArgumentException error = Assert.assertThrows(IllegalArgumentException.class,
					() -> unet.forward(x, t, null, null));
			Assert.assertTrue(error.getMessage(), error.getMessage().contains("cross-attention context"));
			Assert.assertFalse(unet.isCompiled());
		} finally {
			unet.destroy();
		}
	}

	/** The U-Net has no global conditioning, so a forward call that supplies one is refused, not ignored. */
	@Test(timeout = 60000)
	public void forwardRefusesGlobalConditioning() {
		LatentDiffusionUNetConfig config = smallConfig();
		LatentDiffusionUNet unet = new LatentDiffusionUNet(config,
				new StateDictionary(new LatentDiffusionUNetWeightFixture(config).weights(WEIGHT_SEED)));
		try {
			PackedCollection x = new PackedCollection(unet.getLatentShape());
			PackedCollection t = pack(0.4).reshape(shape(1, 1));
			PackedCollection context = new PackedCollection(shape(1, CONTEXT_LENGTH, CONTEXT_DIM));
			IllegalArgumentException error = Assert.assertThrows(IllegalArgumentException.class,
					() -> unet.forward(x, t, context, new PackedCollection(shape(1, 4))));
			Assert.assertTrue(error.getMessage(), error.getMessage().contains("global conditioning"));
		} finally {
			unet.destroy();
		}
	}

	/**
	 * The map halves at every encoder level boundary and doubles at every decoder level boundary,
	 * and the twelve skip connections have the shapes of the encoder stages that saved them. Both are
	 * read from the assembled network: a skip connection is a {@link BranchBlock} of the main path,
	 * and a level ends after the number of main path blocks its stages add.
	 */
	@Test(timeout = 120000)
	public void shapesThroughEveryResolution() {
		LatentDiffusionUNet unet = new LatentDiffusionUNet(smallConfig(),
				new StateDictionary(new LatentDiffusionUNetWeightFixture(smallConfig()).weights(WEIGHT_SEED)));
		try {
			List<Block> path = ((SequentialBlock) unet.getModel().lastBlock()).getBlocks();

			// The first convolution and its skip, the blocks of every level, and the output stage
			int[] blocksPerLevel = { 8, 8, 8, 4, 3, 7, 10, 10, 9 };
			Assert.assertEquals("main path blocks", 2 + IntStream.of(blocksPerLevel).sum() + 1, path.size());

			List<TraversalPolicy> levelShapes = new ArrayList<>();
			int end = 2;
			for (int blocks : blocksPerLevel) {
				end += blocks;
				levelShapes.add(path.get(end - 1).getOutputShape());
			}

			List<TraversalPolicy> skipShapes = path.stream().filter(BranchBlock.class::isInstance)
					.map(Block::getOutputShape).collect(Collectors.toList());

			int[][] levels = {
					{ 8, 8, 4 }, { 16, 4, 2 }, { 16, 2, 1 }, { 16, 2, 1 },
					{ 16, 2, 1 },
					{ 16, 4, 2 }, { 16, 8, 4 }, { 16, 16, 8 }, { 8, 16, 8 } };
			assertShapes("level", levels, levelShapes);

			int[][] skips = {
					{ 8, 16, 8 }, { 8, 16, 8 }, { 8, 16, 8 }, { 8, 8, 4 },
					{ 16, 8, 4 }, { 16, 8, 4 }, { 16, 4, 2 },
					{ 16, 4, 2 }, { 16, 4, 2 }, { 16, 2, 1 },
					{ 16, 2, 1 }, { 16, 2, 1 } };
			assertShapes("skip", skips, skipShapes);
		} finally {
			unet.destroy();
		}
	}

	/**
	 * The network is deterministic, and the context, the timestep and every valid context token
	 * reach the output, while a token the mask excludes does not.
	 */
	@Test(timeout = 900000)
	public void conditioningReachesTheOutput() {
		LatentDiffusionUNetConfig config = smallConfig();
		PackedCollection mask = pack(1.0, 1.0, 0.0).reshape(shape(1, CONTEXT_LENGTH));
		LatentDiffusionUNet unet = new LatentDiffusionUNet(config,
				new StateDictionary(new LatentDiffusionUNetWeightFixture(config).weights(WEIGHT_SEED)), mask);

		try {
			Random random = new Random(7);
			PackedCollection x = new PackedCollection(unet.getLatentShape()).randnFill(random);
			PackedCollection t = pack(0.4).reshape(shape(1, 1));
			PackedCollection context = new PackedCollection(shape(1, CONTEXT_LENGTH, CONTEXT_DIM)).randnFill(random);

			long start = System.currentTimeMillis();
			unet.compile(null);
			log("Small U-Net compiled in " + (System.currentTimeMillis() - start) + " ms");

			double[] reference = run(unet, x, t, context);
			Assert.assertEquals(unet.getLatentShape().getTotalSize(), reference.length);
			for (double v : reference) Assert.assertTrue("output must be finite", Double.isFinite(v));
			Assert.assertTrue("output must not vanish", maxAbs(reference) > SENSITIVITY);

			Assert.assertArrayEquals("changing nothing changes nothing", reference, run(unet, x, t, context), 0.0);

			PackedCollection otherContext = new PackedCollection(context.getShape()).randnFill(new Random(8));
			assertChanged("a different context", reference, run(unet, x, t, otherContext));
			assertChanged("a different timestep", reference, run(unet, x, pack(0.9).reshape(shape(1, 1)), context));

			PackedCollection validTokenChanged = withToken(context, 1, new Random(9));
			assertChanged("a different valid token", reference, run(unet, x, t, validTokenChanged));

			PackedCollection maskedTokenChanged = withToken(context, 2, new Random(10));
			double[] masked = run(unet, x, t, maskedTokenChanged);
			log("maxOutput=" + maxAbs(reference) + " maskedTokenDifference=" + maxDifference(reference, masked));
			Assert.assertArrayEquals("a masked token must not reach the output", reference, masked, 0.0);
		} finally {
			unet.destroy();
		}
	}

	/**
	 * The assembled network reproduces the double-precision host evaluation of the module's description
	 * ({@link LatentDiffusionUNetWeightFixture#reference}), with a masked context token, so the order in
	 * which the network wires its blocks, skip connections, resamplers and weights is checked against
	 * an independent computation rather than against itself.
	 */
	@Test(timeout = 900000)
	public void forwardMatchesTheHostReference() {
		LatentDiffusionUNetConfig config = smallConfig();
		LatentDiffusionUNetWeightFixture fixture = new LatentDiffusionUNetWeightFixture(config);
		Map<String, PackedCollection> weights = fixture.weights(WEIGHT_SEED);
		PackedCollection mask = pack(1.0, 1.0, 0.0).reshape(shape(1, CONTEXT_LENGTH));

		Random random = new Random(19);
		PackedCollection x = new PackedCollection(shape(1, config.getInChannels(),
				config.getLatentHeight(), config.getLatentWidth())).randnFill(random);
		PackedCollection context = new PackedCollection(shape(1, CONTEXT_LENGTH, CONTEXT_DIM)).randnFill(random);
		double timestep = 0.4;
		double[] expected = fixture.reference(weights, x.toArray(), timestep, context.toArray(), mask.toArray());

		LatentDiffusionUNet unet = new LatentDiffusionUNet(config, new StateDictionary(weights), mask);
		try {
			double[] actual = run(unet, x, pack(timestep).reshape(shape(1, 1)), context);
			Assert.assertEquals(expected.length, actual.length);
			double scale = maxAbs(expected);
			double difference = maxDifference(expected, actual);
			log("referenceMaxOutput=" + scale + " referenceMaxDifference=" + difference);
			Assert.assertTrue("output must not vanish", scale > SENSITIVITY);
			Assert.assertTrue("the network must match the host reference (largest difference " + difference
					+ " against a largest output of " + scale + ")", difference <= REFERENCE_TOLERANCE * scale);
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
				new StateDictionary(new LatentDiffusionUNetWeightFixture(config).weights(WEIGHT_SEED)));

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
	 * the step. The weights are seeded synthetic values under the published names
	 * ({@link LatentDiffusionUNetWeightFixture}), so the full-size network computes on non-zero
	 * activations and the output, which must have the latent's shape, must be finite and must not
	 * vanish. The weights alone take 3.5 GB of device memory, and the network about 4.9 GiB, so the
	 * test needs {@code AR_HARDWARE_MEMORY_SCALE=7}, the scale the module's test lanes run at, as
	 * {@link TangoUNetParityTest} does. It is not marked high-memory, so the pipeline profile runs it:
	 * it is the one test that builds the full-size network without external fixtures, and a lane that
	 * cannot hold that network fails here rather than skipping the only check that it can.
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
				new StateDictionary(new LatentDiffusionUNetWeightFixture(config).weights(WEIGHT_SEED)));

		try {
			long memoryBefore = allocatedMemory();
			long start = System.currentTimeMillis();
			unet.compile(profile);
			long compileMillis = System.currentTimeMillis() - start;
			long memoryCompiled = allocatedMemory();

			PackedCollection x = new PackedCollection(unet.getLatentShape()).randnFill(new Random(1));
			PackedCollection t = pack(0.5).reshape(shape(1, 1));
			PackedCollection context = new PackedCollection(
					shape(1, config.getContextLength(), config.getCrossAttentionDim())).randnFill(new Random(2));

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
	private void assertChanged(String what, double[] expected, double[] actual) {
		double difference = maxDifference(expected, actual);
		log(what + ": largest output difference " + difference);
		Assert.assertTrue(what + " must change the output (largest difference " + difference + ")",
				difference > SENSITIVITY);
	}

	/**
	 * The largest absolute difference between two outputs.
	 *
	 * @param a the first output
	 * @param b the second output
	 * @return the largest difference
	 */
	private static double maxDifference(double[] a, double[] b) {
		double max = 0;
		for (int i = 0; i < a.length; i++) max = Math.max(max, Math.abs(a[i] - b[i]));
		return max;
	}

	/**
	 * The largest magnitude of the values.
	 *
	 * @param values the values
	 * @return the largest magnitude
	 */
	private static double maxAbs(double[] values) {
		double max = 0;
		for (double v : values) max = Math.max(max, Math.abs(v));
		return max;
	}

	/**
	 * Asserts that every shape is {@code [1, channels, height, width]} as listed.
	 *
	 * @param what     what the shapes are
	 * @param expected the channels, height and width of every shape
	 * @param actual   the shapes
	 */
	private static void assertShapes(String what, int[][] expected, List<TraversalPolicy> actual) {
		Assert.assertEquals(what + " count", expected.length, actual.size());
		for (int i = 0; i < expected.length; i++) {
			Assert.assertArrayEquals(what + " " + i, new int[] { 1, expected[i][0], expected[i][1], expected[i][2] },
					actual.get(i).extent());
		}
	}
}
