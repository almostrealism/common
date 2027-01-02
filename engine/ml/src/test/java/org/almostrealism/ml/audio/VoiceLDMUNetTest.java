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
import io.almostrealism.relation.Evaluable;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.MemoryPeakSampler;
import org.almostrealism.util.ModelTestFeatures;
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
import java.util.function.DoubleSupplier;
import java.util.stream.Collectors;

/**
 * Tests of the VoiceLDM latent diffusion network, a {@link LatentDiffusionUNet} conditioned on
 * content tokens through cross-attention and on a description embedding through a class embedding
 * concatenated with the timestep embedding ({@link LatentDiffusionUNetConfig#voiceLdm(int, int)}).
 * The tests run on small synthetic weights under the published checkpoint names, in a
 * configuration with the published topology (four levels of {@code c, 2c, 3c, 5c} channels,
 * cross-attention on every level but the first, a concatenated class embedding, convolution-kernel
 * projections) at a small width:
 *
 * <ul>
 *   <li>the published layouts of VoiceLDM-S and VoiceLDM-M hold the tensors the published
 *       configuration implies, and the key mapping reads every one and rejects a mismatch</li>
 *   <li>the map has the expected shape after every level and every skip connection</li>
 *   <li>each condition reaches the output, and changing neither changes nothing</li>
 *   <li>a description embedding summed with the timestep embedding, rather than concatenated,
 *       adds exactly its projection</li>
 *   <li>a backward pass trains the description projection and the timestep embedding</li>
 *   <li>dual classifier-free guidance equals a hand-computed combination of the four network
 *       predictions, and drives {@link DiffusionSampler}</li>
 * </ul>
 */
public class VoiceLDMUNetTest extends TestSuiteBase implements ModelTestFeatures {

	/** Seed of the synthetic weights. */
	private static final long WEIGHT_SEED = 53;

	/** The number of content tokens of the small configuration. */
	static final int CONTEXT_LENGTH = 3;

	/** The features of each content token of the small configuration. */
	static final int CONTEXT_DIM = 6;

	/** The features of the description embedding of the small configuration. */
	static final int CLASS_DIM = 5;

	/**
	 * The content tokens of the measured configuration. The reference duration model sizes the
	 * content to the predicted frames of the utterance (at most 1000); 256 is a representative
	 * short sentence, not a published figure.
	 */
	private static final int MEASURED_CONTENT_TOKENS = 256;

	/**
	 * The published VoiceLDM topology at a small width: a 4-channel 16x8 latent, levels of 8, 16,
	 * 24 and 40 channels ({@code c, 2c, 3c, 5c} with {@code c = 8}) with cross-attention on the last
	 * three, two residual blocks per level, two heads per level, four normalization groups, three
	 * content tokens of six features, and a five-feature description embedding concatenated with
	 * the timestep embedding.
	 *
	 * @return the configuration
	 */
	static LatentDiffusionUNetConfig smallConfig() {
		return unconditionedConfig().withClassEmbedding(CLASS_DIM, true);
	}

	/**
	 * The topology of {@link #smallConfig()} without the description embedding.
	 *
	 * @return the configuration
	 */
	static LatentDiffusionUNetConfig unconditionedConfig() {
		int c = 8;
		return new LatentDiffusionUNetConfig(4, 4, new int[] { c, 2 * c, 3 * c, 5 * c },
				new boolean[] { false, true, true, true }, new int[] { 2, 2, 2, 2 }, 2,
				4, 1e-5, 1e-6, 1e-5, CONTEXT_DIM, CONTEXT_LENGTH, 16, 8, true, 0.0, 1000);
	}

	/**
	 * Creates the small network on seeded synthetic weights.
	 *
	 * @return the network
	 */
	static LatentDiffusionUNet smallUNet() {
		LatentDiffusionUNetConfig config = smallConfig();
		return new LatentDiffusionUNet(config,
				new StateDictionary(new LatentDiffusionUNetWeightFixture(config, true).weights(WEIGHT_SEED)));
	}

	/**
	 * The layouts {@link LatentDiffusionUNetWeightFixture} enumerates (agreement with a published file
	 * is established only by {@link VoiceLDMUNetParityTest}) hold what the published configuration
	 * implies: the class embedding
	 * projecting 512 description features to the timestep width, residual blocks reading the
	 * doubled (concatenated) embedding, no transformers on the first level, cross-attention to 768
	 * content features, and 1x1 convolution kernels as projections. The key mapping of the small
	 * configuration reads every published tensor.
	 */
	@Test(timeout = 120000)
	public void keyMappingReadsEveryPublishedWeight() {
		for (int base : new int[] { LatentDiffusionUNetConfig.VOICELDM_S_CHANNELS,
				LatentDiffusionUNetConfig.VOICELDM_M_CHANNELS }) {
			LatentDiffusionUNetWeightFixture layout =
					new LatentDiffusionUNetWeightFixture(LatentDiffusionUNetConfig.voiceLdm(base, 77), true);
			Map<String, TraversalPolicy> shapes = layout.shapes();
			int time = 4 * base;
			assertShape(shapes, "class_embedding.weight", time, 512);
			assertShape(shapes, "time_embedding.linear_1.weight", time, base);
			assertShape(shapes, "down_blocks.0.resnets.0.time_emb_proj.weight", base, 2 * time);
			assertShape(shapes, "up_blocks.0.resnets.0.time_emb_proj.weight", 5 * base, 2 * time);
			assertShape(shapes, "down_blocks.1.attentions.0.proj_in.weight", 2 * base, 2 * base, 1, 1);
			assertShape(shapes, "mid_block.attentions.0.transformer_blocks.0.attn2.to_k.weight", 5 * base, 768);
			assertShape(shapes, "up_blocks.2.attentions.2.proj_out.weight", 2 * base, 2 * base, 1, 1);
			Assert.assertTrue("the first encoder level has no transformers",
					shapes.keySet().stream().noneMatch(k -> k.startsWith("down_blocks.0.attentions")));
			Assert.assertTrue("the last decoder level has no transformers",
					shapes.keySet().stream().noneMatch(k -> k.startsWith("up_blocks.3.attentions")));
			log("VoiceLDM U-Net with base width " + base + ": " + shapes.size() + " tensors, "
					+ layout.parameterCount() + " parameters");
		}

		LatentDiffusionUNet unet = smallUNet();
		try {
			unet.getModel();
			unet.validateWeights();
		} finally {
			unet.destroy();
		}
	}

	/**
	 * A missing class embedding and a residual block whose timestep projection reads the timestep
	 * embedding alone, as an unconcatenated layout would store it, are rejected by name.
	 */
	@Test(timeout = 120000)
	public void keyMappingRejectsAMismatchedCheckpoint() {
		LatentDiffusionUNetConfig config = smallConfig();

		Map<String, PackedCollection> missing = new LatentDiffusionUNetWeightFixture(config, true).weights(WEIGHT_SEED);
		missing.remove("class_embedding.weight");
		IllegalArgumentException error = Assert.assertThrows(IllegalArgumentException.class,
				() -> new LatentDiffusionUNet(config, new StateDictionary(missing)).getModel());
		Assert.assertTrue(error.getMessage(), error.getMessage().contains("class_embedding.weight"));

		String key = "down_blocks.2.resnets.1.time_emb_proj.weight";
		Map<String, PackedCollection> added = new LatentDiffusionUNetWeightFixture(config, true).weights(WEIGHT_SEED);
		added.put(key, new PackedCollection(shape(24, config.getTimeEmbedDim())));
		error = Assert.assertThrows(IllegalArgumentException.class,
				() -> new LatentDiffusionUNet(config, new StateDictionary(added)).getModel());
		Assert.assertTrue(error.getMessage(), error.getMessage().contains(key));
	}

	/**
	 * The map halves at every encoder level boundary and doubles at every decoder level boundary,
	 * and the twelve skip connections have the shapes of the encoder stages that saved them.
	 */
	@Test(timeout = 120000)
	public void shapesThroughEveryResolution() {
		LatentDiffusionUNet unet = smallUNet();
		try {
			unet.getModel();

			int[][] levels = {
					{ 8, 8, 4 }, { 16, 4, 2 }, { 24, 2, 1 }, { 40, 2, 1 },
					{ 40, 2, 1 },
					{ 40, 4, 2 }, { 24, 8, 4 }, { 16, 16, 8 }, { 8, 16, 8 } };

			int[][] skips = {
					{ 8, 16, 8 }, { 8, 16, 8 }, { 8, 16, 8 }, { 8, 8, 4 },
					{ 16, 8, 4 }, { 16, 8, 4 }, { 16, 4, 2 },
					{ 24, 4, 2 }, { 24, 4, 2 }, { 24, 2, 1 },
					{ 40, 2, 1 }, { 40, 2, 1 } };
			LatentDiffusionUNetTest.assertPathShapes(unet,
					new int[] { 6, 8, 8, 6, 3, 10, 10, 10, 6 }, levels, skips);
		} finally {
			unet.destroy();
		}
	}

	/**
	 * Conditioning of another layout is refused before the network is compiled, even when it holds as
	 * many values as the network reads: a transposed context, a context without its batch axis, a
	 * description as a column or as a bare vector, and either input missing. The error names the input.
	 */
	@Test(timeout = 120000)
	public void conditioningOfAnotherLayoutIsRejected() {
		LatentDiffusionUNet unet = new LatentDiffusionUNet(smallConfig(), null);
		try {
			PackedCollection content = new PackedCollection(unet.getContextShape());
			PackedCollection description = new PackedCollection(shape(1, CLASS_DIM));

			assertConditioningRejected(unet, "cross-attention context",
					new PackedCollection(shape(1, CONTEXT_DIM, CONTEXT_LENGTH)), description);
			assertConditioningRejected(unet, "cross-attention context",
					new PackedCollection(shape(CONTEXT_LENGTH, CONTEXT_DIM)), description);
			assertConditioningRejected(unet, "cross-attention context", null, description);
			assertConditioningRejected(unet, "global conditioning", content,
					new PackedCollection(shape(CLASS_DIM, 1)));
			assertConditioningRejected(unet, "global conditioning", content,
					new PackedCollection(shape(CLASS_DIM)));
			assertConditioningRejected(unet, "global conditioning", content, null);
		} finally {
			unet.destroy();
		}
	}

	/**
	 * Asserts that a forward pass refuses its conditioning by name, without compiling the network.
	 *
	 * @param unet        the network, not yet compiled
	 * @param input       the name of the input that is refused
	 * @param content     the cross-attention context
	 * @param description the global conditioning
	 */
	private void assertConditioningRejected(LatentDiffusionUNet unet, String input,
											PackedCollection content, PackedCollection description) {
		PackedCollection x = new PackedCollection(unet.getLatentShape());
		PackedCollection t = new PackedCollection(shape(1, 1));
		IllegalArgumentException error = Assert.assertThrows(IllegalArgumentException.class,
				() -> unet.forward(x, t, content, description));
		Assert.assertTrue(error.getMessage(), error.getMessage().startsWith(input));
		Assert.assertNull("the network must not be compiled", unet.getCompiled());
	}

	/**
	 * The network is deterministic: the same latent, timestep, content and description give the
	 * same prediction, while a different content (the cross-attention condition) or a different
	 * description (the class condition) each change it.
	 */
	@Test(timeout = 900000)
	public void eachConditionReachesTheOutput() {
		LatentDiffusionUNet unet = smallUNet();
		try {
			Random random = new Random(7);
			PackedCollection x = new PackedCollection(unet.getLatentShape()).randnFill(random);
			PackedCollection t = pack(0.4).reshape(shape(1, 1));
			PackedCollection content = new PackedCollection(shape(1, CONTEXT_LENGTH, CONTEXT_DIM)).randnFill(random);
			PackedCollection description = new PackedCollection(shape(1, CLASS_DIM)).randnFill(random);

			long start = System.currentTimeMillis();
			unet.compile(null);
			log("Small VoiceLDM U-Net compiled in " + (System.currentTimeMillis() - start) + " ms");

			double[] reference = unet.forward(x, t, content, description).toArray();
			Assert.assertEquals(unet.getLatentShape().getTotalSize(), reference.length);
			for (double v : reference) Assert.assertTrue("output must be finite", Double.isFinite(v));
			Assert.assertTrue("output must not vanish", LatentDiffusionUNetTest.maxAbs(reference) > 1e-4);

			Assert.assertArrayEquals("changing neither condition changes nothing",
					reference, unet.forward(x, t, content, description).toArray(), 0.0);

			PackedCollection otherContent = new PackedCollection(content.getShape()).randnFill(new Random(8));
			LatentDiffusionUNetTest.assertChanged("a different content", reference, unet.forward(x, t, otherContent, description).toArray());

			PackedCollection otherDescription = new PackedCollection(description.getShape()).randnFill(new Random(9));
			LatentDiffusionUNetTest.assertChanged("a different description", reference, unet.forward(x, t, content, otherDescription).toArray());

			Assert.assertThrows("the description is required", IllegalArgumentException.class,
					() -> unet.forward(x, t, content, null));
		} finally {
			unet.destroy();
		}
	}

	/**
	 * A description embedding added to the timestep embedding, rather than concatenated with it,
	 * keeps the width every residual block reads. Its projection reaches the output, and a
	 * projection of all zeros adds nothing: the network then predicts exactly what the same
	 * network without class conditioning predicts, whatever the description.
	 */
	@Test(timeout = 900000)
	public void summedDescriptionEmbeddingAddsToTheTimestepEmbedding() {
		LatentDiffusionUNetConfig summed = unconditionedConfig().withClassEmbedding(CLASS_DIM, false);
		Assert.assertEquals(summed.getTimeEmbedDim(), summed.getBlocksTimeEmbedDim());

		Random random = new Random(11);
		PackedCollection x = new PackedCollection(shape(1, 4, 16, 8)).randnFill(random);
		PackedCollection t = pack(0.6).reshape(shape(1, 1));
		PackedCollection content = new PackedCollection(shape(1, CONTEXT_LENGTH, CONTEXT_DIM)).randnFill(random);
		PackedCollection description = new PackedCollection(shape(1, CLASS_DIM)).randnFill(random);
		PackedCollection otherDescription = new PackedCollection(shape(1, CLASS_DIM)).randnFill(random);

		LatentDiffusionUNet conditioned = new LatentDiffusionUNet(summed,
				new StateDictionary(new LatentDiffusionUNetWeightFixture(summed, true).weights(WEIGHT_SEED)));
		try {
			conditioned.compile(null);
			double[] reference = conditioned.forward(x, t, content, description).toArray();
			for (double v : reference) Assert.assertTrue("output must be finite", Double.isFinite(v));
			LatentDiffusionUNetTest.assertChanged("a different description", reference,
					conditioned.forward(x, t, content, otherDescription).toArray());
		} finally {
			conditioned.destroy();
		}

		Map<String, PackedCollection> silent = new LatentDiffusionUNetWeightFixture(summed, true).weights(WEIGHT_SEED);
		Map<String, PackedCollection> plain = new HashMap<>();
		silent.forEach((key, weight) -> {
			if (!key.startsWith("class_embedding.")) plain.put(key, weight.clone());
		});
		silent.replace("class_embedding.weight", new PackedCollection(shape(summed.getTimeEmbedDim(), CLASS_DIM)))
				.destroy();
		silent.replace("class_embedding.bias", new PackedCollection(shape(summed.getTimeEmbedDim()))).destroy();

		LatentDiffusionUNet zeroProjection = new LatentDiffusionUNet(summed, new StateDictionary(silent));
		LatentDiffusionUNet unconditioned = new LatentDiffusionUNet(unconditionedConfig(), new StateDictionary(plain));
		try {
			double[] expected = unconditioned.forward(x, t, content, null).toArray();
			Assert.assertArrayEquals("a zero class embedding must add nothing", expected,
					zeroProjection.forward(x, t, content, description).toArray(), 1e-6);
			Assert.assertArrayEquals("a zero class embedding must add nothing", expected,
					zeroProjection.forward(x, t, content, otherDescription).toArray(), 1e-6);
		} finally {
			zeroProjection.destroy();
			unconditioned.destroy();
		}
	}

	/**
	 * The timestep and class embeddings are edges of the graph in both ways of joining them, so a
	 * backward pass through the whole network reaches the projection of the description, the
	 * first layer of the timestep embedding, the shift projections of the first and of a later
	 * residual block, and the key projection of a cross-attention, which is computed on a branch of
	 * the context. The gradient of the timestep embedding is right only if it holds the sum of the
	 * gradients of every residual block's shift. The recorded gradient {@code g} of each
	 * weight {@code w} is checked along its own direction: {@code (L(w + e g) - L(w - e g)) / 2e}
	 * must be {@code |g|^2}, which must not be zero.
	 */
	@Test(timeout = 1200000)
	public void backwardPassTrainsTheEmbeddings() {
		for (boolean concat : new boolean[] { true, false }) {
			LatentDiffusionUNetConfig config = unconditionedConfig().withClassEmbedding(CLASS_DIM, concat);
			Map<String, PackedCollection> weights = new LatentDiffusionUNetWeightFixture(config, true).weights(WEIGHT_SEED);
			LatentDiffusionUNet unet = new LatentDiffusionUNet(config, new StateDictionary(weights));
			try {
				Random random = new Random(17);
				PackedCollection x = new PackedCollection(unet.getLatentShape()).randnFill(random);
				PackedCollection t = pack(0.4).reshape(shape(1, 1));
				PackedCollection content = new PackedCollection(shape(1, CONTEXT_LENGTH, CONTEXT_DIM)).randnFill(random);
				PackedCollection description = new PackedCollection(shape(1, CLASS_DIM)).randnFill(random);
				PackedCollection outputGradient = new PackedCollection(unet.getLatentShape()).randnFill(random);

				List<String> trained = List.of("class_embedding.weight", "time_embedding.linear_1.weight",
						"down_blocks.0.resnets.0.time_emb_proj.bias",
						"down_blocks.2.resnets.1.time_emb_proj.weight",
						"mid_block.attentions.0.transformer_blocks.0.attn2.to_k.weight");
				List<PackedCollection> recorded = new ArrayList<>();
				Model model = unet.getModel();
				// Other weights share these sizes, by which a recorded gradient is matched to its weight
				model.freeze(weights.entrySet().stream().filter(e -> !trained.contains(e.getKey()))
						.map(Map.Entry::getValue).collect(Collectors.toList()));
				model.setParameterUpdate(gradientRecorder(recorded));
				try (CompiledModel compiled = model.compile(true, true)) {
					compiled.forward(x, t, content, description);
					compiled.backward(outputGradient);

					TraversalPolicy shape = unet.getLatentShape();
					Evaluable<PackedCollection> loss = multiply(cv(shape, 0), cv(shape, 1)).sum().get();
					DoubleSupplier objective = () -> loss.evaluate(
							compiled.forward(x, t, content, description), outputGradient).toDouble();
					for (String key : trained) {
						PackedCollection weight = weights.get(key);
						List<PackedCollection> gradients = recorded.stream()
								.filter(g -> g.getMemLength() == weight.getMemLength()).collect(Collectors.toList());
						Assert.assertEquals(key + " gradients recorded", 1, gradients.size());
						assertDirectionalGradient(key + " concat=" + concat, weight, gradients.get(0), objective);
					}
				}
			} finally {
				unet.destroy();
			}
		}
	}

	/**
	 * Asserts that a weight's gradient is not zero and that the loss changes along it at the rate it
	 * predicts, its squared length.
	 *
	 * @param label     the weight, for the messages
	 * @param weight    the weight, which is restored
	 * @param gradient  the recorded gradient
	 * @param objective evaluates the loss at the current weight
	 */
	private void assertDirectionalGradient(String label, PackedCollection weight, PackedCollection gradient,
										   DoubleSupplier objective) {
		PackedCollection direction = gradient.reshape(weight.getShape());
		CollectionProducer flat = cp(gradient.reshape(shape(gradient.getMemLength())));
		double squared = flat.multiply(flat).sum().evaluate().toDouble();
		Assert.assertTrue(label + " gradient is trivially zero", Math.sqrt(squared) > 1e-3);

		double step = 1e-2 / Math.sqrt(squared);
		PackedCollection original = weight.clone();
		weight.setFrom(0, cp(original).add(cp(direction).multiply(step)).evaluate());
		double above = objective.getAsDouble();
		weight.setFrom(0, cp(original).subtract(cp(direction).multiply(step)).evaluate());
		double below = objective.getAsDouble();
		weight.setFrom(0, original);

		double rate = (above - below) / (2 * step);
		log(label + " gradient: squared length " + squared + ", rate " + rate);
		Assert.assertEquals(label + " gradient", squared, rate, 0.02 * squared);
	}

	/**
	 * The combination of a tiny case by hand: with predictions {@code [1, 2]} under both
	 * conditions, {@code [0.5, -1]} under the content only, {@code [3, 0]} under the description
	 * only and {@code [1, 1]} under neither, a content weight of 2 and a description weight of
	 * 0.5 give {@code [1 + 0.5 * 2 + 2 * -0.5, 2 + 0.5 * -1 + 2 * -2] = [1, -2.5]}.
	 */
	@Test(timeout = 120000)
	public void dualGuidanceOfATinyCase() {
		DualClassifierFreeGuidance guidance = new DualClassifierFreeGuidance(2.0, 0.5);
		double[] guided = guidance.combine(null, 0.0,
				List.of(pack(1.0, 2.0), pack(0.5, -1.0), pack(3.0, 0.0), pack(1.0, 1.0)))
				.evaluate().toArray();
		Assert.assertArrayEquals(new double[] { 1.0, -2.5 }, guided, 1e-6);

		Assert.assertFalse("zero weights leave the prediction unchanged",
				new DualClassifierFreeGuidance(0.0, 0.0).isActive());
	}

	/**
	 * Dual guidance over the network's own predictions: the four predictions of one latent (both
	 * conditions, content only, description only, neither, with the null content and null
	 * description in place of the dropped condition) are combined by the guidance and by hand,
	 * and the two agree.
	 */
	@Test(timeout = 900000)
	public void dualGuidanceMatchesHandComputedCombination() {
		double contentWeight = 2.5;
		double descriptionWeight = 1.5;

		LatentDiffusionUNet unet = smallUNet();
		try {
			Random random = new Random(17);
			PackedCollection x = new PackedCollection(unet.getLatentShape()).randnFill(random);
			PackedCollection t = pack(0.7).reshape(shape(1, 1));
			PackedCollection content = new PackedCollection(shape(1, CONTEXT_LENGTH, CONTEXT_DIM)).randnFill(random);
			PackedCollection nullContent = new PackedCollection(content.getShape()).randnFill(random);
			PackedCollection description = new PackedCollection(shape(1, CLASS_DIM)).randnFill(random);
			PackedCollection nullDescription = new PackedCollection(description.getShape()).randnFill(random);

			PackedCollection both = unet.forward(x, t, content, description).clone();
			PackedCollection contentOnly = unet.forward(x, t, content, nullDescription).clone();
			PackedCollection descriptionOnly = unet.forward(x, t, nullContent, description).clone();
			PackedCollection neither = unet.forward(x, t, nullContent, nullDescription);

			double[] b = both.toArray();
			double[] c = contentOnly.toArray();
			double[] d = descriptionOnly.toArray();
			double[] n = neither.toArray();
			double[] expected = new double[b.length];
			for (int i = 0; i < b.length; i++) {
				expected[i] = b[i] + descriptionWeight * (d[i] - n[i]) + contentWeight * (c[i] - n[i]);
			}

			LatentDiffusionUNetTest.assertChanged("guidance", b, expected);

			DualClassifierFreeGuidance guidance = new DualClassifierFreeGuidance(contentWeight, descriptionWeight);
			double[] guided = guidance.combine(x, 0.0,
					List.of(both, contentOnly, descriptionOnly, neither)).evaluate().toArray();
			Assert.assertArrayEquals(expected, guided, 1e-4 * Math.max(1.0, LatentDiffusionUNetTest.maxAbs(expected)));

			both.destroy();
			contentOnly.destroy();
			descriptionOnly.destroy();
		} finally {
			unet.destroy();
		}
	}

	/**
	 * One DDIM step of {@link DiffusionSampler} with dual guidance: weights of zero sample exactly
	 * the unguided latent, non-zero weights sample a different one, and the guided sample is
	 * reproducible.
	 */
	@Test(timeout = 900000)
	public void samplerAppliesDualGuidance() {
		LatentDiffusionUNetConfig config = smallConfig();
		LatentDiffusionUNet unet = smallUNet();
		try {
			Random random = new Random(23);
			PackedCollection content = new PackedCollection(shape(1, CONTEXT_LENGTH, CONTEXT_DIM)).randnFill(random);
			PackedCollection nullContent = new PackedCollection(content.getShape()).randnFill(random);
			PackedCollection description = new PackedCollection(shape(1, CLASS_DIM)).randnFill(random);
			PackedCollection nullDescription = new PackedCollection(description.getShape()).randnFill(random);

			DiffusionSampler sampler = new DiffusionSampler(unet,
					new DDIMSamplingStrategy(new DiffusionNoiseScheduler(config.getTrainTimesteps(), new Random(3))),
					config.getTrainTimesteps(), unet.getLatentShape())
					.setNumInferenceSteps(1).setVerbose(false);

			double[] unguided = sampler.sample(5, content, description).toArray();

			sampler.setGuidance(new DualClassifierFreeGuidance(0.0, 0.0), nullContent, nullDescription);
			Assert.assertArrayEquals("zero weights sample the unguided latent",
					unguided, sampler.sample(5, content, description).toArray(), 0.0);

			sampler.setGuidance(new DualClassifierFreeGuidance(3.0, 2.0), nullContent, nullDescription);
			double[] guided = sampler.sample(5, content, description).toArray();
			for (double v : guided) Assert.assertTrue("latent must be finite", Double.isFinite(v));
			LatentDiffusionUNetTest.assertChanged("dual guidance", unguided, guided);
			Assert.assertArrayEquals("the guided sample is reproducible",
					guided, sampler.sample(5, content, description).toArray(), 0.0);
		} finally {
			unet.destroy();
		}
	}

	/**
	 * Measures one dual-guided denoising step at the published VoiceLDM-M size (the U-Net on the
	 * 8x256x16 latent of 10 seconds of audio, {@value #MEASURED_CONTENT_TOKENS} content tokens):
	 * the time to build and compile the network, the distinct kernels compiled, the kernels
	 * dispatched by one guided step (four network evaluations, the guidance combination and the
	 * DDIM update, through {@link DiffusionSampler}), the time of the first and a second step,
	 * and the tracked device memory held after compilation and the peak a {@link MemoryPeakSampler}
	 * records during the step. The weights are the synthetic ones of
	 * {@link LatentDiffusionUNetWeightFixture}, so the network's prediction, which must be finite and
	 * not vanish, has passed through every layer. The network held about 2 GiB of device memory on the
	 * GPU host and 5 GiB on the CPU-only host it was measured on, so the test needs
	 * {@code AR_HARDWARE_MEMORY_SCALE=7} and {@code -XX:MaxDirectMemorySize=16g}, which the CI lanes
	 * that run this module set.
	 *
	 * @throws IOException if the profile cannot be saved
	 */
	@Test(timeout = 2400000)
	@TestDepth(3)
	@TestProperties(longRunning = true)
	public void voiceLdmGuidedStepMeasurement() throws IOException {
		LatentDiffusionUNetConfig config = LatentDiffusionUNetConfig.voiceLdm(
				LatentDiffusionUNetConfig.VOICELDM_M_CHANNELS, MEASURED_CONTENT_TOKENS);
		OperationProfileNode profile = initKernelMetrics(new OperationProfileNode("voiceldm_unet_guided_step"));
		LatentDiffusionUNet unet = new LatentDiffusionUNet(config,
				new StateDictionary(new LatentDiffusionUNetWeightFixture(config, true).weights(WEIGHT_SEED)));
		MemoryPeakSampler memory = new MemoryPeakSampler();

		try {
			long start = System.currentTimeMillis();
			unet.compile(profile);
			long compileMillis = System.currentTimeMillis() - start;
			long memoryCompiled = memory.trackedBytes();

			Random random = new Random(1);
			TraversalPolicy contentShape = shape(1, config.getContextLength(), config.getCrossAttentionDim());
			TraversalPolicy descriptionShape = shape(1, config.getClassEmbedInputDim());
			PackedCollection content = new PackedCollection(contentShape).randnFill(random);
			PackedCollection nullContent = new PackedCollection(contentShape).randnFill(random);
			PackedCollection description = new PackedCollection(descriptionShape).randnFill(random);
			PackedCollection nullDescription = new PackedCollection(descriptionShape).randnFill(random);

			DiffusionSampler sampler = new DiffusionSampler(unet,
					new DDIMSamplingStrategy(new DiffusionNoiseScheduler(config.getTrainTimesteps(), new Random(3))),
					config.getTrainTimesteps(), unet.getLatentShape())
					.setNumInferenceSteps(1).setVerbose(false)
					.setGuidance(new DualClassifierFreeGuidance(7.0, 7.0), nullContent, nullDescription);

			long runsBefore = profile.getRunCount();
			memory.start();
			start = System.currentTimeMillis();
			PackedCollection latent = sampler.sample(5, content, description);
			long stepMillis = System.currentTimeMillis() - start;
			long dispatches = profile.getRunCount() - runsBefore;
			long peak = memory.getPeakTracked();
			memory.stop();

			start = System.currentTimeMillis();
			sampler.sample(5, content, description).destroy();
			long secondStepMillis = System.currentTimeMillis() - start;

			log("voiceLdmParameters=" + new LatentDiffusionUNetWeightFixture(config, true).parameterCount()
					+ " voiceLdmCompileMillis=" + compileMillis
					+ " voiceLdmGuidedStepMillis=" + stepMillis
					+ " voiceLdmSecondGuidedStepMillis=" + secondStepMillis
					+ " voiceLdmKernelsCompiled=" + profile.getOperationSources().size()
					+ " voiceLdmKernelDispatches=" + dispatches
					+ " voiceLdmDeviceMiBCompiled=" + memoryCompiled / (1 << 20)
					+ " voiceLdmDeviceMiBSampledPeak=" + peak / (1 << 20));

			Assert.assertEquals(unet.getLatentShape().getTotalSize(), latent.getShape().getTotalSize());
			for (double v : latent.toArray()) Assert.assertTrue("latent must be finite", Double.isFinite(v));

			PackedCollection x = new PackedCollection(unet.getLatentShape()).randnFill(random);
			double[] prediction = unet.forward(x, pack(0.5).reshape(shape(1, 1)), content, description).toArray();
			for (double v : prediction) Assert.assertTrue("prediction must be finite", Double.isFinite(v));
			Assert.assertTrue("prediction must not vanish", LatentDiffusionUNetTest.maxAbs(prediction) > 1e-4);
		} finally {
			memory.stop();
			Hardware.getLocalHardware().clearProfile();
			unet.destroy();
			profile.save("results/voiceldm_unet_guided_step.xml");
		}
	}

	/**
	 * Asserts that a layout holds a tensor of the given shape.
	 *
	 * @param shapes the layout
	 * @param key    the tensor's name
	 * @param dims   its expected shape
	 */
	private static void assertShape(Map<String, TraversalPolicy> shapes, String key, int... dims) {
		Assert.assertTrue(key + " is published", shapes.containsKey(key));
		Assert.assertArrayEquals(key, dims, shapes.get(key).extent());
	}
}
