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

package org.almostrealism.ml.audio;

import io.almostrealism.code.Precision;
import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.layers.NormalizationType;
import org.almostrealism.ml.DiffusionTransformerWeightFixture;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.Block;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.model.SequentialBlock;
import org.almostrealism.util.ModelTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Tests of {@code /pdsl/audio/diffusion_transformer.pdsl}, the stages of {@link DiffusionTransformer}
 * around its transformer blocks: the input stage that turns a channels-first latent into the token
 * sequence the blocks attend over, and the output stage that turns their result back into a latent.
 *
 * <p>Three references are used. The first is the Java assembly the stages were built with before
 * their order moved into the asset: one {@link SequentialBlock} of a residual pointwise convolution, a
 * reshape/enumerate transpose, the {@code project_in} dense layer, a {@code prependConditioning} layer,
 * {@code prependLearnedTokens}, a {@code branch().andThen(into(...))} tap, and on the output side the
 * {@code project_out} dense layer, a second tap, a subset dropping the prefix, the transpose back and a
 * residual convolution. That assembly is rebuilt here from the same public features, so it does not
 * depend on {@link DiffusionTransformer} keeping it, and the stages are compared with it at a batch of
 * two, forward and backward. The second is a set of outputs of the whole model captured from
 * {@link DiffusionTransformer} before the migration, which pins the Java that binds the stages, the
 * blocks between them and the conditioning around them. The third is a host-side reference of the
 * patch rearrangement, which the Java assembly never performed correctly for patches longer than one
 * position.</p>
 *
 * <p>The captured values are the output, {@code [1, CHANNELS, MODEL_LENGTH]}, and the post-transformer
 * state, {@code [1, prefix + MODEL_LENGTH, CHANNELS]}, each in row-major order, that
 * {@link DiffusionTransformer} computed for four configurations while {@code buildModel} and
 * {@code addTransformerBlocks} still assembled the stages on a {@link SequentialBlock}. They were
 * captured with the weights of {@link DiffusionTransformerWeightFixture} and the inputs
 * {@link #runModel} draws from {@link #INPUT_SEED}, at the diffusion time {@link #TIMESTEP}, in double
 * precision. None of the four configurations is affected by the defect
 * described below.</p>
 *
 * <p>Two tests demonstrate defects of the Java assembly that the migration fixes. With prepended
 * conditioning and no global conditioning, the timestep was never placed in the sequence, so the
 * model's output did not depend on the diffusion time. With patches longer than one position, the
 * model could not be built at all; it is checked against a model without patching over the folded
 * latent, which needs no reference implementation of patching.</p>
 */
public class DiffusionTransformerAssetTest extends TestSuiteBase
		implements DiffusionTransformerFeatures, ModelTestFeatures {

	/** Batch of the stage tests; the stages run no attention, so they are not limited to one. */
	private static final int BATCH = 2;

	/** Latent channels of every test. */
	private static final int CHANNELS = 2;

	/** Latent positions of the stage tests. */
	private static final int LENGTH = 6;

	/** Transformer width of the stage tests. */
	private static final int DIM = 8;

	/** Learned memory tokens of the stage tests. */
	private static final int MEMORY = 3;

	/** Seed of the stage tests' weights, conditioning token and inputs. */
	private static final long STAGE_SEED = 7919L;

	/** Transformer width of the model-level tests. */
	private static final int MODEL_DIM = 16;

	/** Attention heads of the model-level tests. */
	private static final int MODEL_HEADS = 2;

	/** Latent positions of the model-level tests. */
	private static final int MODEL_LENGTH = 8;

	/** Width of a cross-attention conditioning token. */
	private static final int COND_TOKEN_DIM = 8;

	/** Cross-attention conditioning tokens. */
	private static final int COND_SEQ_LEN = 4;

	/** Width of the global conditioning vector. */
	private static final int GLOBAL_DIM = 8;

	/** Channels of the local additive conditioning input. */
	private static final int LOCAL_DIM = 3;

	/** Learned memory tokens of the model-level tests. */
	private static final int MODEL_MEMORY = 2;

	/** Valid latent positions of the padding-masked model-level configuration. */
	private static final int VALID_LENGTH = 6;

	/** Latent positions in each token of the patched model-level configuration. */
	private static final int PATCH = 2;

	/** Seed of the model-level inputs. */
	private static final long INPUT_SEED = 4243L;

	/** Diffusion time of the model-level forward passes. */
	private static final double TIMESTEP = 0.37;

	/**
	 * Smallest largest change of the output, between two diffusion times, that shows the output
	 * depends on the diffusion time at all.
	 */
	private static final double TIME_RESPONSE = 1e-5;

	/**
	 * Largest difference between the asset and the Java assembly, relative to the largest magnitude of
	 * the assembly's values. Both run the same operations in the same order, so they agree to rounding.
	 */
	private static final double ASSEMBLY_TOLERANCE = 1e-6;

	/**
	 * Largest difference from the values captured before the migration, relative to their largest
	 * magnitude. This leaves room for a backend that rounds differently from the one they were
	 * captured on, and for one that computes in a different precision.
	 */
	private static final double GOLDEN_TOLERANCE = 1e-4;

	/**
	 * Largest difference of the post-transformer state's prefix rows from the captured values, relative
	 * to their largest magnitude, on a backend that computes in less than double precision. The
	 * conditioning token carries the timestep features, whose highest frequency is evaluated at an
	 * angle near 2.3e4 radians; single precision rounds that angle by about 1e-3 radians, so the token
	 * and every prefix row that attends to it differ from double-precision values by about 3e-3 of
	 * their scale. Those rows are dropped before the output, so the output and the latent's own rows
	 * keep {@link #GOLDEN_TOLERANCE}. A prefix token out of place differs by the order of its own
	 * magnitude, far beyond this bound. In double precision the prefix rows keep the golden tolerance.
	 */
	private static final double SINGLE_PRECISION_PREFIX_TOLERANCE = 1e-2;

	/** Captured output of {@link #prependCrossConfig()}. */
	private static final double[] PREPEND_CROSS_OUTPUT = {
			0.04018756286423951, 0.0215857312028368, -0.07646397935281551, -0.05202776527193705,
			-3.043786734319548E-4, -0.01238453065113381, 0.0686750161404736, -0.07268664770786415,
			-0.01789902051228835, 0.009997273514325554, 0.0808665745441255, -0.05072720290631618,
			-1.9772786648566366E-4, 0.033508118807244525, -0.0069436383857528795, 0.01403756451002302
	};

	/** Captured post-transformer state of {@link #prependCrossConfig()}: the conditioning token, then the latent. */
	private static final double[] PREPEND_CROSS_POST_TRANSFORMER = {
			0.13289221292563425, -0.06440142936477027, 0.04095257683211842, -0.019863229354633506,
			0.02433445038720337, 0.007941161491886789, -0.07233939130252562, 0.08221431865376896,
			-0.061827567615615406, -0.044411971560898655, -3.4990401594444515E-4, -1.6583754348237055E-4,
			-0.009283402702297393, 0.03268452149406758, 0.07280078119660638, -0.011507109903362055,
			-0.07625612086636072, 0.018526194873231493
	};

	/** Captured output of {@link #prependMemoryConfig()}. */
	private static final double[] PREPEND_MEMORY_OUTPUT = {
			-0.06541281107777829, 0.002462725822896964, 0.23141438803778958, -0.014833697613106326,
			0.00900229268368364, 0.0817259956088164, -0.07743481782331983, 0.11586202855742914,
			-0.02230368880084875, -0.03109102260857352, -0.060241620101620194, -0.021937770409468572,
			-0.03141561622062475, -0.04257008295051691, -0.02308115177541059, -0.04169760727254846
	};

	/**
	 * Captured post-transformer state of {@link #prependMemoryConfig()}: the two memory tokens, the
	 * conditioning token, then the latent.
	 */
	private static final double[] PREPEND_MEMORY_POST_TRANSFORMER = {
			0.049732799768570465, -0.06159592730516271, 0.04638252531276351, -0.034378342258973786,
			0.12260149786081821, -0.015121865816669397, -0.06901726845372758, -0.02086097785168361,
			0.00248996325307348, -0.03379151652708888, 0.24369339672772977, -0.07687698898754833,
			-0.015708422458764144, -0.023009488560845226, 0.009381204327102325, -0.03447203092179849,
			0.0859900952989741, -0.050209795149227396, -0.08169044316901218, -0.021098015755157143,
			0.12197055978622909, -0.05098247905424287
	};

	/** Captured output of {@link #adaLNLocalConfig()}. */
	private static final double[] ADALN_LOCAL_OUTPUT = {
			-0.11106822677099006, -0.041951504926237726, 0.19292588892336485, -0.05968573046000405,
			-0.043330351869535544, 0.03419956851906926, -0.12445218472276046, 0.07668847027295239,
			0.004485583578905783, -0.017115763928919704, -0.036528803902323624, 0.0047039583890332495,
			-0.009315397581641491, -0.02137629847013692, -7.54250786044978E-4, -0.022672578986042698
	};

	/** Captured post-transformer state of {@link #adaLNLocalConfig()}: the two memory tokens, then the latent. */
	private static final double[] ADALN_LOCAL_POST_TRANSFORMER = {
			0.0064760634550149136, -0.02283055104232184, 0.005173607040213705, 0.004256096367533303,
			-0.11704456337275242, 0.010445417352847514, -0.044272719429216345, -0.01642351032316046,
			0.20320918706531138, -0.049262587701748, -0.06288949725211251, 0.008096715695814174,
			-0.045699450889183105, -0.007907335688150406, 0.03597184977549165, -0.024868464526104125,
			-0.13116831813115448, 0.005444723478685848, 0.08074841132179202, -0.02840988709869148
	};

	/** Captured output of {@link #adaLNTimestepConfig()}. */
	private static final double[] ADALN_TIMESTEP_OUTPUT = {
			0.027800345382776554, 0.010336458836707474, -0.1127585982658892, -0.1268541426697761,
			-0.026698130725520297, -0.03150888966379643, 0.0772696891106344, -0.133153371358592,
			0.010390347559835809, -0.010329979295225254, -0.1406012725522097, -0.13889822697676585,
			-0.04600316300911764, -0.0539119042265229, 0.05838072634799175, -0.1528550758902733
	};

	/** Captured post-transformer state of {@link #adaLNTimestepConfig()}: the latent alone. */
	private static final double[] ADALN_TIMESTEP_POST_TRANSFORMER = {
			0.030076066820827592, 0.007177893570468303, 0.01287087376945657, -0.009299746234400792,
			-0.11027743080865947, -0.11213914377206437, -0.12635605518048065, -0.10989997300237829,
			-0.02459849334154136, -0.03727152277759398, -0.029076189997868568, -0.04366655910475613,
			0.0800857802279257, 0.04482781555427326, -0.13179082017271931, -0.12131032935184463
	};

	/** The input stage with no prefix agrees with the Java assembly, output and captured sequence. */
	@Test(timeout = 180000)
	public void inputStageMatchesTheJavaAssembly() {
		assertInputStageMatches("dit_input", false, false);
	}

	/** The input stage with learned memory tokens agrees with the Java assembly. */
	@Test(timeout = 180000)
	public void memoryInputStageMatchesTheJavaAssembly() {
		assertInputStageMatches("dit_input_memory", false, true);
	}

	/** The input stage with the conditioning token agrees with the Java assembly. */
	@Test(timeout = 180000)
	public void conditionedInputStageMatchesTheJavaAssembly() {
		assertInputStageMatches("dit_input_conditioned", true, false);
	}

	/** The input stage with memory tokens ahead of the conditioning token agrees with the Java assembly. */
	@Test(timeout = 180000)
	public void conditionedMemoryInputStageMatchesTheJavaAssembly() {
		assertInputStageMatches("dit_input_conditioned_memory", true, true);
	}

	/** The output stage of a sequence with no prefix agrees with the Java assembly. */
	@Test(timeout = 180000)
	public void outputStageMatchesTheJavaAssembly() {
		assertOutputStageMatches("dit_output", 0);
	}

	/** The output stage dropping a prefix of memory and conditioning tokens agrees with the Java assembly. */
	@Test(timeout = 180000)
	public void prefixedOutputStageMatchesTheJavaAssembly() {
		assertOutputStageMatches("dit_output_prefixed", MEMORY + 1);
	}

	/**
	 * The two stages, the most elaborate variant of each, pass back the same gradients as the Java
	 * assembly: to the latent and to every weight they train (both convolutions, both projections and
	 * the memory tokens). A layer mixing the sequence positions stands between them in place of the
	 * transformer blocks; without it the dropped prefix would not reach the output, and the memory
	 * tokens would receive no gradient to compare. Both stages copy their activations into buffers on
	 * a branch, so this also shows that a {@code capture} inside a {@code branch} leaves the main
	 * path's gradient intact.
	 */
	@Test(timeout = 300000)
	public void stagesBackpropagateLikeTheJavaAssembly() {
		StageWeights w = new StageWeights();
		int prefix = MEMORY + 1;
		TraversalPolicy latent = shape(BATCH, CHANNELS, LENGTH);
		PackedCollection input = seeded(new Random(STAGE_SEED + 1), BATCH, CHANNELS, LENGTH);
		PackedCollection outputGradient = seeded(new Random(STAGE_SEED + 2), BATCH, CHANNELS, LENGTH);
		PackedCollection mixing = seeded(new Random(STAGE_SEED + 3), prefix + LENGTH, prefix + LENGTH);

		Backward java = backpropagate(latent, input, outputGradient,
				javaInputStage(w, true, true, sequenceBuffer(prefix, DIM)), positionMixing(mixing),
				javaOutputStage(w, prefix, sequenceBuffer(prefix, CHANNELS)));
		Backward asset = backpropagate(latent, input, outputGradient,
				assetInputStage("dit_input_conditioned_memory", w, sequenceBuffer(prefix, DIM)),
				positionMixing(mixing),
				assetOutputStage("dit_output_prefixed", w, prefix, sequenceBuffer(prefix, CHANNELS)));

		assertClose("output", java.output, asset.output, ASSEMBLY_TOLERANCE);
		assertClose("input gradient", java.input, asset.input, ASSEMBLY_TOLERANCE);
		Assert.assertEquals("trained weights", 6, java.weights.size());
		Assert.assertEquals("trained weights", java.weights.size(), asset.weights.size());
		for (int i = 0; i < java.weights.size(); i++) {
			assertClose("weight gradient " + i, java.weights.get(i), asset.weights.get(i), ASSEMBLY_TOLERANCE);
		}
	}

	/**
	 * With patches of two positions, {@code patchify} gathers token {@code t} from positions
	 * {@code 2t} and {@code 2t + 1} of every channel, channel-major and patch-offset-minor:
	 * {@code out[b, t, c * p + h] = x[b, c, t * p + h]}, the rearrangement {@code b c (t p) -> b t (c p)}.
	 */
	@Test(timeout = 120000)
	public void patchifyFoldsEachPatchIntoOneToken() {
		int channels = 3;
		int patch = 2;
		int tokens = 4;
		TraversalPolicy latent = shape(BATCH, channels, tokens * patch);
		PackedCollection x = seeded(new Random(STAGE_SEED + 3), BATCH, channels, tokens * patch);
		double[] in = x.doubleStream().toArray();

		double[] out = forward(latent, build("patchify", latent, patchArguments(channels, tokens * patch, patch)), x);
		double[] expected = new double[in.length];
		for (int b = 0; b < BATCH; b++) {
			for (int t = 0; t < tokens; t++) {
				for (int c = 0; c < channels; c++) {
					for (int h = 0; h < patch; h++) {
						expected[(b * tokens + t) * channels * patch + c * patch + h] =
								in[(b * channels + c) * tokens * patch + t * patch + h];
					}
				}
			}
		}
		assertClose("patchify", expected, out, ASSEMBLY_TOLERANCE);
	}

	/**
	 * {@code unpatchify} is the inverse rearrangement, {@code b t (c p) -> b c (t p)}: every value of
	 * a token's patch features returns to its channel and position.
	 */
	@Test(timeout = 120000)
	public void unpatchifyUnfoldsEachTokenIntoItsPatch() {
		int channels = 3;
		int patch = 2;
		int tokens = 4;
		TraversalPolicy sequence = shape(BATCH, tokens, channels * patch);
		PackedCollection y = seeded(new Random(STAGE_SEED + 4), BATCH, tokens, channels * patch);
		double[] in = y.doubleStream().toArray();

		double[] out = forward(sequence, build("unpatchify", sequence, patchArguments(channels, tokens * patch, patch)), y);
		double[] expected = new double[in.length];
		for (int b = 0; b < BATCH; b++) {
			for (int c = 0; c < channels; c++) {
				for (int l = 0; l < tokens * patch; l++) {
					expected[(b * channels + c) * tokens * patch + l] =
							in[(b * tokens + l / patch) * channels * patch + c * patch + l % patch];
				}
			}
		}
		assertClose("unpatchify", expected, out, ASSEMBLY_TOLERANCE);
	}

	/**
	 * With prepended conditioning and no global conditioning, the conditioning token is the timestep
	 * embedding alone, as in the reference implementation, where the token holds the global embedding
	 * plus the timestep embedding, or the timestep embedding by itself. Such a model must therefore
	 * equal the one whose global embedding is zero, and must respond to the diffusion time.
	 *
	 * <p>This fails against the Java assembly, which prepended the token only when the model had global
	 * conditioning: without it the timestep embedding was computed and discarded, the sequence entering
	 * the blocks held only the latent, and the output was the same at every diffusion time.</p>
	 *
	 * <p>The response to the diffusion time is small, because the fixture's weights are scaled down to
	 * keep activations well conditioned: a change of the order of {@code 1e-4} at outputs of the order
	 * of {@code 1e-1}. Without the token the response is exactly zero, and rounding at this magnitude is
	 * of the order of {@code 1e-8}, so {@link #TIME_RESPONSE} separates the two by orders of magnitude
	 * in both directions.</p>
	 */
	@Test(timeout = 300000)
	public void prependConditioningWithoutGlobalConditioningPrependsTheTimestep() {
		DiffusionTransformerConfig globalConfig = modelConfig(0, GLOBAL_DIM);
		DiffusionTransformerConfig timestepConfig = modelConfig(0, 0);
		Map<String, PackedCollection> weights = new DiffusionTransformerWeightFixture().weights(globalConfig);

		Map<String, PackedCollection> zeroGlobal = new HashMap<>();
		Map<String, PackedCollection> noGlobal = new HashMap<>();
		weights.forEach((key, value) -> {
			if (key.startsWith("model.model.to_global_embed.")) {
				PackedCollection zero = new PackedCollection(value.getShape());
				zero.clear();
				zeroGlobal.put(key, zero);
			} else {
				zeroGlobal.put(key, value.clone());
				noGlobal.put(key, value.clone());
			}
		});

		DiffusionTransformer reference = new DiffusionTransformer(globalConfig, new StateDictionary(zeroGlobal));
		DiffusionTransformer subject = new DiffusionTransformer(timestepConfig, new StateDictionary(noGlobal));
		try {
			Random random = new Random(INPUT_SEED);
			PackedCollection x = seeded(random, 1, CHANNELS, MODEL_LENGTH);
			PackedCollection global = seeded(random, 1, GLOBAL_DIM);

			double[] expected = reference.forward(x, timestep(TIMESTEP), null, global).doubleStream().toArray();
			double[] actual = subject.forward(x, timestep(TIMESTEP), null, null).doubleStream().toArray();
			Assert.assertEquals("the conditioning token is part of the sequence entering the blocks",
					MODEL_LENGTH + 1, subject.getPreTransformerState().getShape().length(1));
			assertClose("timestep-only conditioning", expected, actual, ASSEMBLY_TOLERANCE * 10);

			double[] later = subject.forward(x, timestep(0.81), null, null).doubleStream().toArray();
			double change = 0.0;
			for (int i = 0; i < later.length; i++) {
				change = Math.max(change, Math.abs(later[i] - actual[i]));
			}
			log("timestepResponse=" + change);
			Assert.assertTrue("the output should depend on the diffusion time, changed by " + change,
					change > TIME_RESPONSE);
		} finally {
			reference.destroy();
			subject.destroy();
		}
	}

	/**
	 * A checkpoint that carries cross-attention weights loads into a model whose cross-attention is
	 * disabled (no conditioning sequence), under either normalization family, and computes what a model
	 * built from the same checkpoint without those weights computes.
	 */
	@Test(timeout = 300000)
	public void disabledCrossAttentionIgnoresItsWeights() {
		for (NormalizationType type : new NormalizationType[] {NormalizationType.LAYER, NormalizationType.RMS}) {
			DiffusionTransformerConfig crossConfig = modelConfig(COND_TOKEN_DIM, GLOBAL_DIM).withNormalization(type);
			Map<String, PackedCollection> weights = new DiffusionTransformerWeightFixture().weights(crossConfig);
			Map<String, PackedCollection> withoutCross = new HashMap<>();
			weights.forEach((key, value) -> {
				boolean cross = key.contains(DiffusionTransformerConfig.CROSS_ATTN)
						|| key.contains(DiffusionTransformerConfig.CROSS_ATTEND_NORM)
						|| DiffusionTransformerConfig.COND_EMBED_KEYS.contains(key);
				if (!cross) withoutCross.put(key, value);
			});
			Assert.assertTrue(type + " fixture should carry cross-attention weights",
					withoutCross.size() < weights.size());

			DiffusionTransformer reference = new DiffusionTransformer(
					modelConfig(0, GLOBAL_DIM).withNormalization(type), new StateDictionary(withoutCross));
			DiffusionTransformer subject = new DiffusionTransformer(
					crossConfig.withSequenceLengths(MODEL_LENGTH, 0), new StateDictionary(weights));
			try {
				Random random = new Random(INPUT_SEED);
				PackedCollection x = seeded(random, 1, CHANNELS, MODEL_LENGTH);
				PackedCollection global = seeded(random, 1, GLOBAL_DIM);
				double[] expected = reference.forward(x, timestep(TIMESTEP), null, global).doubleStream().toArray();
				double[] actual = subject.forward(x, timestep(TIMESTEP), null, global).doubleStream().toArray();
				assertClose(type + " disabled cross-attention", expected, actual, ASSEMBLY_TOLERANCE);
			} finally {
				reference.destroy();
				subject.destroy();
			}
		}
	}

	/**
	 * A disabled cross-attention excuses only the query/key normalization keys of the configured
	 * family: a checkpoint carrying the other family's scale for it is still rejected as unused.
	 */
	@Test(timeout = 300000)
	public void disabledCrossAttentionRejectsTheOtherNormalizationFamily() {
		for (NormalizationType type : new NormalizationType[] {NormalizationType.LAYER, NormalizationType.RMS}) {
			DiffusionTransformerConfig crossConfig = modelConfig(COND_TOKEN_DIM, GLOBAL_DIM).withNormalization(type);
			Map<String, PackedCollection> weights = new HashMap<>(new DiffusionTransformerWeightFixture().weights(crossConfig));
			String stray = DiffusionTransformerConfig.layerKey(0,
					DiffusionTransformerConfig.CROSS_ATTN + DiffusionTransformerConfig.Q_NORM)
					+ (type == NormalizationType.RMS ? ".weight" : ".gamma");
			Assert.assertFalse(stray + " should not be a " + type + " weight", weights.containsKey(stray));
			weights.put(stray, new PackedCollection(MODEL_DIM / MODEL_HEADS));

			DiffusionTransformer subject = new DiffusionTransformer(
					crossConfig.withSequenceLengths(MODEL_LENGTH, 0), new StateDictionary(weights));
			try {
				Random random = new Random(INPUT_SEED);
				PackedCollection x = seeded(random, 1, CHANNELS, MODEL_LENGTH);
				PackedCollection global = seeded(random, 1, GLOBAL_DIM);
				try {
					subject.forward(x, timestep(TIMESTEP), null, global);
					Assert.fail(type + " model accepted the unused weight " + stray);
				} catch (IllegalArgumentException e) {
					Assert.assertEquals(stray + " weights were not used by the model", e.getMessage());
				}
			} finally {
				subject.destroy();
			}
		}
	}

	/**
	 * A model whose tokens hold patches of {@link #PATCH} latent positions computes what a model without
	 * patching computes over the folded latent, in which position {@code l} of channel {@code c} becomes
	 * position {@code l / PATCH} of channel {@code c * PATCH + l % PATCH}. The two models see the same
	 * tokens, so they agree once the pointwise convolutions on either side of the blocks act on each
	 * patch offset alone, which the folded model's do with the weights of {@link #foldedConvolution}.
	 * Their post-transformer states, which hold the projected tokens, agree as they are.
	 *
	 * <p>This fails against the Java assembly, which could not build such a model: it folded the latent
	 * with a reshape that does not transpose, for a batch of one only, and sized the sequence entering
	 * the blocks by latent positions instead of tokens.</p>
	 */
	@Test(timeout = 300000)
	public void patchedModelMatchesTheUnpatchedModelOfTheFoldedLatent() {
		int tokens = MODEL_LENGTH / PATCH;
		DiffusionTransformerConfig patched = modelConfig(CHANNELS, PATCH, MODEL_LENGTH, 0, GLOBAL_DIM)
				.withMemoryTokens(MODEL_MEMORY);
		DiffusionTransformerConfig folded = modelConfig(CHANNELS * PATCH, 1, tokens, 0, GLOBAL_DIM)
				.withMemoryTokens(MODEL_MEMORY);

		Set<String> convolutions = Set.of("model.model.preprocess_conv.weight", "model.model.postprocess_conv.weight");
		Map<String, PackedCollection> patchedWeights = new DiffusionTransformerWeightFixture().weights(patched);
		Map<String, PackedCollection> foldedWeights = new HashMap<>();
		patchedWeights.forEach((key, value) -> foldedWeights.put(key,
				convolutions.contains(key) ? foldedConvolution(value) : value.clone()));

		Random random = new Random(INPUT_SEED);
		PackedCollection x = seeded(random, 1, CHANNELS, MODEL_LENGTH);
		PackedCollection global = seeded(random, 1, GLOBAL_DIM);
		PackedCollection foldedLatent = cp(x).reshape(1, CHANNELS, tokens, PATCH)
				.permute(0, 1, 3, 2).reshape(1, CHANNELS * PATCH, tokens).evaluate();
		int[] positions = foldedPositions();

		DiffusionTransformer subject = new DiffusionTransformer(patched, new StateDictionary(patchedWeights));
		DiffusionTransformer reference = new DiffusionTransformer(folded, new StateDictionary(foldedWeights));
		try {
			double[] foldedOutput = reference.forward(foldedLatent, timestep(TIMESTEP), null, global)
					.doubleStream().toArray();
			double[] expected = new double[positions.length];
			for (int i = 0; i < positions.length; i++) {
				expected[i] = foldedOutput[positions[i]];
			}

			double[] actual = subject.forward(x, timestep(TIMESTEP), null, global).doubleStream().toArray();
			assertClose("patched output", expected, actual, ASSEMBLY_TOLERANCE * 10);
			assertClose("patched post-transformer state",
					reference.getPostTransformerState().doubleStream().toArray(),
					subject.getPostTransformerState().doubleStream().toArray(), ASSEMBLY_TOLERANCE * 10);
		} finally {
			reference.destroy();
			subject.destroy();
		}
	}

	/**
	 * A configuration whose latent is not a whole number of patches, or that combines patches longer
	 * than one position with an input addressed by latent position (the local additive conditioning or
	 * the padding mask), is rejected when it is created, rather than describing a model that cannot be
	 * built or that conditions the wrong tokens.
	 */
	@Test(timeout = 60000)
	public void patchedConfigurationRejectsWhatItCannotFold() {
		assertRejected("a partial patch", () -> modelConfig(CHANNELS, 3, MODEL_LENGTH, 0, GLOBAL_DIM));
		assertRejected("local conditioning", () -> modelConfig(CHANNELS, PATCH, MODEL_LENGTH, 0, GLOBAL_DIM)
				.withLocalAddCondDim(LOCAL_DIM));
		assertRejected("a padding mask", () -> modelConfig(CHANNELS, PATCH, MODEL_LENGTH, 0, GLOBAL_DIM)
				.withPaddingMask(true));
	}

	/**
	 * A latent with no positions, or a negative number of them, is rejected when the configuration is
	 * created, for any patch size: such a length is a whole number of patches, but it describes a model
	 * with no tokens of its own. The smallest positive length is still accepted.
	 */
	@Test(timeout = 60000)
	public void configurationRejectsANonPositiveLatentLength() {
		assertRejected("an empty latent", () -> modelConfig(CHANNELS, 1, 0, 0, GLOBAL_DIM));
		assertRejected("an empty patched latent", () -> modelConfig(CHANNELS, PATCH, 0, 0, GLOBAL_DIM));
		assertRejected("a negative latent", () -> modelConfig(CHANNELS, PATCH, -PATCH, 0, GLOBAL_DIM));
		assertRejected("a negative length through withSequenceLengths",
				() -> modelConfig(CHANNELS, 1, MODEL_LENGTH, 0, GLOBAL_DIM).withSequenceLengths(-1, COND_SEQ_LEN));
		Assert.assertEquals(PATCH, modelConfig(CHANNELS, PATCH, PATCH, 0, GLOBAL_DIM).getAudioSeqLen());
		Assert.assertEquals(1, modelConfig(CHANNELS, 1, 1, 0, GLOBAL_DIM).getAudioSeqLen());
	}

	/**
	 * Prepended conditioning of the timestep and a global vector, with cross-attention, computes what
	 * the Java assembly computed before the migration.
	 */
	@Test(timeout = 300000)
	public void prependCrossAttentionModelMatchesTheCapturedValues() {
		assertMatchesCaptured("prepend with cross-attention", prependCrossConfig(),
				PREPEND_CROSS_OUTPUT, PREPEND_CROSS_POST_TRANSFORMER);
	}

	/**
	 * Prepended conditioning with learned memory tokens ahead of the conditioning token computes what
	 * the Java assembly computed before the migration.
	 */
	@Test(timeout = 300000)
	public void prependMemoryModelMatchesTheCapturedValues() {
		assertMatchesCaptured("prepend with memory tokens", prependMemoryConfig(),
				PREPEND_MEMORY_OUTPUT, PREPEND_MEMORY_POST_TRANSFORMER);
	}

	/**
	 * Adaptive layer-normalization conditioning with memory tokens, local additive conditioning, RMS
	 * normalization and a padding mask computes what the Java assembly computed before the migration.
	 */
	@Test(timeout = 300000)
	public void adaLNLocalModelMatchesTheCapturedValues() {
		assertMatchesCaptured("adaLN with local conditioning", adaLNLocalConfig(),
				ADALN_LOCAL_OUTPUT, ADALN_LOCAL_POST_TRANSFORMER);
	}

	/**
	 * Adaptive layer-normalization conditioning on the timestep alone, with no prefix, computes what
	 * the Java assembly computed before the migration.
	 */
	@Test(timeout = 300000)
	public void adaLNTimestepModelMatchesTheCapturedValues() {
		assertMatchesCaptured("adaLN on the timestep", adaLNTimestepConfig(),
				ADALN_TIMESTEP_OUTPUT, ADALN_TIMESTEP_POST_TRANSFORMER);
	}

	/**
	 * Runs one configuration over the seeded inputs and asserts that its output and its
	 * post-transformer state match the values captured before the migration. The post-transformer
	 * state is compared in two parts: the latent's own rows, which the output is computed from, and the
	 * prefix rows in front of them, which keep {@link #GOLDEN_TOLERANCE} in double precision and
	 * {@link #SINGLE_PRECISION_PREFIX_TOLERANCE} otherwise.
	 *
	 * @param label  the configuration, for the messages
	 * @param config the configuration
	 * @param output the captured output
	 * @param post   the captured post-transformer state
	 */
	private void assertMatchesCaptured(String label, DiffusionTransformerConfig config,
									   double[] output, double[] post) {
		double[][] values = runModel(config);
		assertClose(label + " output", output, values[0], GOLDEN_TOLERANCE);

		int prefixValues = post.length - MODEL_LENGTH * CHANNELS;
		if (prefixValues > 0) {
			double prefixTolerance = Hardware.getLocalHardware().getPrecision() == Precision.FP64
					? GOLDEN_TOLERANCE : SINGLE_PRECISION_PREFIX_TOLERANCE;
			assertClose(label + " post-transformer prefix rows", Arrays.copyOfRange(post, 0, prefixValues),
					Arrays.copyOfRange(values[1], 0, prefixValues), prefixTolerance);
		}
		assertClose(label + " post-transformer latent rows",
				Arrays.copyOfRange(post, prefixValues, post.length),
				Arrays.copyOfRange(values[1], prefixValues, values[1].length), GOLDEN_TOLERANCE);
	}

	/**
	 * Prepended conditioning of the timestep and a global vector, with cross-attention: the
	 * configuration of a text-conditioned audio model.
	 *
	 * @return the configuration
	 */
	private DiffusionTransformerConfig prependCrossConfig() {
		return modelConfig(COND_TOKEN_DIM, GLOBAL_DIM);
	}

	/**
	 * Prepended conditioning of the timestep and a global vector, with learned memory tokens ahead of
	 * the conditioning token.
	 *
	 * @return the configuration
	 */
	private DiffusionTransformerConfig prependMemoryConfig() {
		return modelConfig(0, GLOBAL_DIM).withMemoryTokens(MODEL_MEMORY);
	}

	/**
	 * Adaptive layer-normalization conditioning with memory tokens, local additive conditioning, RMS
	 * normalization and a padding mask: every optional path of a Stable Audio 3 style model.
	 *
	 * @return the configuration
	 */
	private DiffusionTransformerConfig adaLNLocalConfig() {
		return modelConfig(0, GLOBAL_DIM)
				.withConditioningMode(ConditioningMode.ADALN)
				.withMemoryTokens(MODEL_MEMORY)
				.withLocalAddCondDim(LOCAL_DIM)
				.withNormalization(NormalizationType.RMS)
				.withPaddingMask(true);
	}

	/**
	 * Adaptive layer-normalization conditioning on the timestep alone, with no prefix at all.
	 *
	 * @return the configuration
	 */
	private DiffusionTransformerConfig adaLNTimestepConfig() {
		return modelConfig(0, 0).withConditioningMode(ConditioningMode.ADALN);
	}

	/**
	 * The model-level configuration: one transformer block over a short stereo latent, with the
	 * deterministic timestep features the weight fixture assumes.
	 *
	 * @param condTokenDim  the width of a cross-attention token, or zero for none
	 * @param globalCondDim the width of the global conditioning vector, or zero for none
	 * @return the configuration
	 */
	private DiffusionTransformerConfig modelConfig(int condTokenDim, int globalCondDim) {
		return modelConfig(CHANNELS, 1, MODEL_LENGTH, condTokenDim, globalCondDim);
	}

	/**
	 * The model-level configuration over a latent of the given channels, patch size and length.
	 *
	 * @param channels      the latent's channels
	 * @param patch         the latent positions in each token
	 * @param length        the latent's positions
	 * @param condTokenDim  the width of a cross-attention token, or zero for none
	 * @param globalCondDim the width of the global conditioning vector, or zero for none
	 * @return the configuration
	 */
	private DiffusionTransformerConfig modelConfig(int channels, int patch, int length,
												   int condTokenDim, int globalCondDim) {
		return new DiffusionTransformerConfig(channels, MODEL_DIM, 1, MODEL_HEADS, patch,
				condTokenDim, globalCondDim, "rf_denoiser", length, COND_SEQ_LEN)
				.withTimestepEncoding(TimestepEncoding.EXPO);
	}

	/**
	 * Builds a model of the configuration with the weight fixture's weights, runs one forward pass
	 * over the seeded inputs and returns its output and the captured post-transformer state.
	 *
	 * @param config the configuration
	 * @return the output and the post-transformer state, each flattened
	 */
	private double[][] runModel(DiffusionTransformerConfig config) {
		DiffusionTransformer transformer = new DiffusionTransformer(config,
				new StateDictionary(new DiffusionTransformerWeightFixture().weights(config)));
		try {
			Random random = new Random(INPUT_SEED);
			PackedCollection x = seeded(random, 1, CHANNELS, MODEL_LENGTH);
			PackedCollection cross = config.getCondTokenDim() > 0
					? seeded(random, 1, COND_SEQ_LEN, COND_TOKEN_DIM) : null;
			PackedCollection global = config.getGlobalCondDim() > 0 ? seeded(random, 1, GLOBAL_DIM) : null;
			if (config.getLocalAddCondDim() > 0) {
				transformer.getLocalAddCond().randnFill(random);
			}
			if (config.isPaddingMasked()) {
				transformer.setValidLength(VALID_LENGTH);
			}

			double[] output = transformer.forward(x, timestep(TIMESTEP), cross, global).doubleStream().toArray();
			double[] post = transformer.getPostTransformerState().doubleStream().toArray();
			return new double[][] { output, post };
		} finally {
			transformer.destroy();
		}
	}

	/**
	 * Builds the input stage of the asset and the Java assembly with the same weights, runs both over
	 * the same latent, and asserts that their outputs and their captured sequences agree.
	 *
	 * @param layer       the asset's input stage
	 * @param conditioned whether the stage places the conditioning token in front of the latent's tokens
	 * @param memory      whether the stage places learned memory tokens in front
	 */
	private void assertInputStageMatches(String layer, boolean conditioned, boolean memory) {
		StageWeights w = new StageWeights();
		int prefix = (conditioned ? 1 : 0) + (memory ? MEMORY : 0);
		TraversalPolicy latent = shape(BATCH, CHANNELS, LENGTH);
		PackedCollection input = seeded(new Random(STAGE_SEED + 1), BATCH, CHANNELS, LENGTH);
		PackedCollection javaState = sequenceBuffer(prefix, DIM);
		PackedCollection assetState = sequenceBuffer(prefix, DIM);

		double[] expected = forward(latent, javaInputStage(w, conditioned, memory, javaState), input);
		double[] actual = forward(latent, assetInputStage(layer, w, assetState), input);
		assertClose(layer, expected, actual, ASSEMBLY_TOLERANCE);
		assertClose(layer + " pre-transformer state", javaState.doubleStream().toArray(),
				assetState.doubleStream().toArray(), ASSEMBLY_TOLERANCE);
	}

	/**
	 * Builds the output stage of the asset and the Java assembly with the same weights, runs both over
	 * the same token sequence, and asserts that their outputs and their captured projections agree.
	 *
	 * @param layer  the asset's output stage
	 * @param prefix the number of leading tokens the stage drops
	 */
	private void assertOutputStageMatches(String layer, int prefix) {
		StageWeights w = new StageWeights();
		TraversalPolicy sequence = shape(BATCH, prefix + LENGTH, DIM);
		PackedCollection input = seeded(new Random(STAGE_SEED + 1), BATCH, prefix + LENGTH, DIM);
		PackedCollection javaState = sequenceBuffer(prefix, CHANNELS);
		PackedCollection assetState = sequenceBuffer(prefix, CHANNELS);

		double[] expected = forward(sequence, javaOutputStage(w, prefix, javaState), input);
		double[] actual = forward(sequence, assetOutputStage(layer, w, prefix, assetState), input);
		assertClose(layer, expected, actual, ASSEMBLY_TOLERANCE);
		assertClose(layer + " post-transformer state", javaState.doubleStream().toArray(),
				assetState.doubleStream().toArray(), ASSEMBLY_TOLERANCE);
	}

	/**
	 * The input stage as the Java assembly built it before the migration: the residual pointwise
	 * convolution, the transpose to channels-last, the input projection, the conditioning token, the
	 * learned memory tokens and the tap of the sequence entering the blocks.
	 *
	 * @param w           the weights and the conditioning token
	 * @param conditioned whether the conditioning token is prepended
	 * @param memory      whether the memory tokens are prepended
	 * @param state       the buffer the sequence entering the blocks is copied into
	 * @return the stage
	 */
	private Block javaInputStage(StageWeights w, boolean conditioned, boolean memory, PackedCollection state) {
		SequentialBlock main = new SequentialBlock(shape(BATCH, CHANNELS, LENGTH));
		main.add(residual(convolution1d(BATCH, CHANNELS, CHANNELS, LENGTH, 1, 0, w.preprocess, null)));
		main.reshape(BATCH, CHANNELS, LENGTH).enumerate(1, 2, 1).reshape(BATCH, LENGTH, CHANNELS);
		main.add(dense(w.projectIn));
		if (conditioned) {
			main.add(layer("prependConditioning", shape(BATCH, LENGTH, DIM), shape(BATCH, LENGTH + 1, DIM),
					in -> concat(1, cp(w.token).reshape(BATCH, 1, DIM), c(in))));
		}
		if (memory) {
			int sequence = main.getOutputShape().length(1);
			main.add(prependLearnedTokens(BATCH, sequence, MEMORY, DIM, w.memoryTokens));
		}
		main.branch().andThen(into(state));
		return main;
	}

	/**
	 * The output stage as the Java assembly built it before the migration: the output projection, the
	 * tap of the projected tokens, the subset dropping the prefix, the transpose back to channels-first
	 * and the residual pointwise convolution.
	 *
	 * @param w      the weights
	 * @param prefix the number of leading tokens dropped
	 * @param state  the buffer the projected tokens are copied into
	 * @return the stage
	 */
	private Block javaOutputStage(StageWeights w, int prefix, PackedCollection state) {
		int sequence = prefix + LENGTH;
		SequentialBlock main = new SequentialBlock(shape(BATCH, sequence, DIM));
		main.add(dense(w.projectOut));
		main.branch().andThen(into(state));
		if (prefix > 0) {
			main.reshape(BATCH, sequence, CHANNELS).subset(shape(BATCH, LENGTH, CHANNELS), 0, prefix, 0);
		}
		main.reshape(BATCH, LENGTH, CHANNELS).enumerate(1, 2, 1).reshape(BATCH, CHANNELS, LENGTH);
		main.add(residual(convolution1d(BATCH, CHANNELS, CHANNELS, LENGTH, 1, 0, w.postprocess, null)));
		return main;
	}

	/**
	 * Builds an input stage of the asset, binding every argument any input stage declares.
	 *
	 * @param layer the input stage
	 * @param w     the weights and the conditioning token
	 * @param state the buffer the sequence entering the blocks is copied into
	 * @return the stage
	 */
	private Block assetInputStage(String layer, StageWeights w, PackedCollection state) {
		Map<String, Object> args = patchArguments(CHANNELS, LENGTH, 1);
		args.put("dim", DIM);
		args.put("memory", MEMORY);
		args.put("preprocess_conv", w.preprocess.range(shape(CHANNELS, CHANNELS, 1)));
		args.put("project_in", w.projectIn);
		args.put("conditioning", cp(w.token));
		args.put("memory_tokens", w.memoryTokens);
		args.put("pre_transformer", state);
		return build(layer, shape(BATCH, CHANNELS, LENGTH), args);
	}

	/**
	 * Builds an output stage of the asset.
	 *
	 * @param layer  the output stage
	 * @param w      the weights
	 * @param prefix the number of leading tokens the stage drops
	 * @param state  the buffer the projected tokens are copied into
	 * @return the stage
	 */
	private Block assetOutputStage(String layer, StageWeights w, int prefix, PackedCollection state) {
		Map<String, Object> args = patchArguments(CHANNELS, LENGTH, 1);
		args.put("prefix", prefix);
		args.put("project_out", w.projectOut);
		args.put("postprocess_conv", w.postprocess.range(shape(CHANNELS, CHANNELS, 1)));
		args.put("post_transformer", state);
		return build(layer, shape(BATCH, prefix + LENGTH, DIM), args);
	}

	/**
	 * The arguments every layer of the asset declares: the batch, the latent's channels and length,
	 * and the patch size.
	 *
	 * @param channels the latent channels
	 * @param length   the latent positions
	 * @param patch    the positions folded into each token
	 * @return a mutable argument map
	 */
	private Map<String, Object> patchArguments(int channels, int length, int patch) {
		Map<String, Object> args = new HashMap<>();
		args.put("batch", BATCH);
		args.put("channels", channels);
		args.put("length", length);
		args.put("patch_size", patch);
		return args;
	}

	/**
	 * Builds a layer of the asset.
	 *
	 * @param layer      the layer
	 * @param inputShape the layer's input shape
	 * @param args       the arguments to bind
	 * @return the layer
	 */
	private Block build(String layer, TraversalPolicy inputShape, Map<String, Object> args) {
		PdslLoader loader = new PdslLoader();
		return loader.buildLayer(loader.parseResource(DIFFUSION_TRANSFORMER_ASSET), layer, inputShape, args);
	}

	/**
	 * Compiles a block as a one-block model, forwards the input once and returns the output.
	 *
	 * @param inputShape the block's input shape
	 * @param block      the block
	 * @param input      the input
	 * @return the output, flattened
	 */
	private double[] forward(TraversalPolicy inputShape, Block block, PackedCollection input) {
		Model model = new Model(inputShape);
		model.add(block);
		try (CompiledModel compiled = model.compile(false)) {
			return compiled.forward(input).doubleStream().toArray();
		}
	}

	/**
	 * A trained layer that mixes the positions of a {@code [BATCH, positions, DIM]} sequence, standing in
	 * for the transformer blocks between the stages: every output position is a weighted sum of all
	 * input positions, {@code y[b, s, d] = sum over s' of mixing[s, s'] * x[b, s', d]}.
	 *
	 * @param mixing the {@code [positions, positions]} mixing weights
	 * @return the layer
	 */
	private Block positionMixing(PackedCollection mixing) {
		TraversalPolicy sequence = shape(BATCH, mixing.getShape().length(0), DIM);
		SequentialBlock mix = new SequentialBlock(sequence);
		mix.add(permute(sequence, 0, 2, 1));
		mix.add(dense(mixing));
		mix.add(permute(mix.getOutputShape(), 0, 2, 1));
		return mix;
	}

	/**
	 * Compiles the stages as one model with its backward pass, runs one forward and one backward pass,
	 * and returns the output with the gradients the backward pass delivered.
	 *
	 * @param inputShape     the latent shape
	 * @param input          the latent
	 * @param outputGradient the gradient of the loss with respect to the output
	 * @param inputStage     the input stage
	 * @param middle         the layer between the stages
	 * @param outputStage    the output stage
	 * @return the output and the gradients
	 */
	private Backward backpropagate(TraversalPolicy inputShape, PackedCollection input,
								   PackedCollection outputGradient, Block inputStage, Block middle,
								   Block outputStage) {
		List<PackedCollection> recorded = new ArrayList<>();
		Model model = new Model(inputShape, gradientRecorder(recorded));
		model.add(inputStage);
		model.add(middle);
		model.add(outputStage);
		try (CompiledModel compiled = model.compile(true, true)) {
			double[] output = compiled.forward(input).doubleStream().toArray();
			double[] inputGradient = compiled.backward(outputGradient).doubleStream().toArray();
			List<double[]> weightGradients = new ArrayList<>();
			recorded.forEach(gradient -> weightGradients.add(gradient.doubleStream().toArray()));
			return new Backward(output, inputGradient, weightGradients);
		}
	}

	/**
	 * A buffer for a captured sequence of the stage tests: {@code [BATCH, prefix + LENGTH, width]}.
	 *
	 * @param prefix the leading tokens of the sequence
	 * @param width  the features of each token
	 * @return the buffer
	 */
	private PackedCollection sequenceBuffer(int prefix, int width) {
		return new PackedCollection(shape(BATCH, prefix + LENGTH, width));
	}

	/**
	 * A diffusion time for a batch of one, in the {@code [1, 1]} shape the model's timestep input takes.
	 *
	 * @param value the diffusion time
	 * @return the timestep
	 */
	private PackedCollection timestep(double value) {
		return new PackedCollection(shape(1, 1)).fill(value);
	}

	/**
	 * A collection of standard normal values drawn from a seeded source.
	 *
	 * @param random the source
	 * @param dims   the shape of the collection
	 * @return the collection
	 */
	private PackedCollection seeded(Random random, int... dims) {
		return new PackedCollection(shape(dims)).randnFill(random);
	}

	/**
	 * Where each value of a patched latent of one batch, {@code [CHANNELS, MODEL_LENGTH]}, sits in the
	 * folded latent of the unpatched model, {@code [CHANNELS * PATCH, MODEL_LENGTH / PATCH]}: position
	 * {@code l} of channel {@code c} becomes position {@code l / PATCH} of channel
	 * {@code c * PATCH + l % PATCH}.
	 *
	 * @return the folded index of each patched index
	 */
	private static int[] foldedPositions() {
		int[] positions = new int[CHANNELS * MODEL_LENGTH];
		for (int c = 0; c < CHANNELS; c++) {
			for (int l = 0; l < MODEL_LENGTH; l++) {
				positions[c * MODEL_LENGTH + l] = (c * PATCH + l % PATCH) * (MODEL_LENGTH / PATCH) + l / PATCH;
			}
		}
		return positions;
	}

	/**
	 * The pointwise convolution of the folded latent that applies {@code weight} to the channels of each
	 * patch offset separately: the Kronecker product of {@code weight} with the identity of size
	 * {@link #PATCH}, which maps channel {@code d * PATCH + h} to channel {@code c * PATCH + h} by
	 * {@code weight[c, d]} and leaves other patch offsets out. Indexed {@code [c, h, d, h']}, it is
	 * {@code weight[c, d]} repeated over both patch offsets times the identity's {@code [h, h']}
	 * repeated over both channels.
	 *
	 * @param weight the patched model's weight, {@code [CHANNELS, CHANNELS]}
	 * @return the folded model's weight, {@code [CHANNELS * PATCH, CHANNELS * PATCH]}
	 */
	private PackedCollection foldedConvolution(PackedCollection weight) {
		int width = CHANNELS * PATCH;
		CollectionProducer perOffset = cp(weight).reshape(CHANNELS, CHANNELS).repeat(1, PATCH)
				.reshape(CHANNELS, PATCH, CHANNELS, 1).repeat(3, PATCH).reshape(width, width);
		CollectionProducer sameOffset = identity(PATCH).repeat(1, CHANNELS).repeat(0, CHANNELS)
				.reshape(width, width);
		return perOffset.multiply(sameOffset).evaluate();
	}

	/**
	 * Asserts that creating a configuration fails with an {@link IllegalArgumentException}.
	 *
	 * @param label         the configuration, for the messages
	 * @param configuration creates the configuration
	 */
	private void assertRejected(String label, Supplier<DiffusionTransformerConfig> configuration) {
		try {
			DiffusionTransformerConfig config = configuration.get();
			Assert.fail(label + " should be rejected, but created a configuration with patches of "
					+ config.getPatchSize());
		} catch (IllegalArgumentException expected) {
			log(label + " rejected=" + expected.getMessage());
		}
	}

	/**
	 * Asserts that every computed value is finite and differs from the expected one by at most
	 * {@code tolerance} times the largest expected magnitude, which must not be zero.
	 *
	 * @param label     what is compared, for the messages
	 * @param expected  the expected values
	 * @param actual    the computed values
	 * @param tolerance the permitted difference, relative to the largest expected magnitude
	 */
	private void assertClose(String label, double[] expected, double[] actual, double tolerance) {
		Assert.assertEquals(label + " size", expected.length, actual.length);
		double scale = 0.0;
		double difference = 0.0;
		for (int i = 0; i < expected.length; i++) {
			Assert.assertTrue(label + " value " + i + " is " + actual[i], Double.isFinite(actual[i]));
			scale = Math.max(scale, Math.abs(expected[i]));
			difference = Math.max(difference, Math.abs(expected[i] - actual[i]));
		}
		log(label + " largestDifference=" + difference + " scale=" + scale);
		Assert.assertTrue(label + " is trivially zero", scale > 0.0);
		Assert.assertTrue(label + " differs by " + difference + " at scale " + scale, difference <= tolerance * scale);
	}

	/**
	 * The weights of both stages and the conditioning token of the stage tests, drawn from one seeded
	 * source so that each test builds the Java assembly and the asset over the same values. The
	 * weights differ in size from one another except for the two convolutions, so a misrouted weight
	 * shows up as a shape error or a mismatch rather than passing unnoticed.
	 */
	private final class StageWeights {
		/** The input residual convolution, {@code [CHANNELS, CHANNELS]}. */
		private final PackedCollection preprocess;

		/** The input projection, {@code [DIM, CHANNELS]}. */
		private final PackedCollection projectIn;

		/** The learned memory tokens, {@code [MEMORY, DIM]}. */
		private final PackedCollection memoryTokens;

		/** The output projection, {@code [CHANNELS, DIM]}. */
		private final PackedCollection projectOut;

		/** The output residual convolution, {@code [CHANNELS, CHANNELS]}. */
		private final PackedCollection postprocess;

		/** The conditioning token, {@code [BATCH, 1, DIM]}, one per batch entry. */
		private final PackedCollection token;

		/** Draws the weights and the token from a source seeded with {@link #STAGE_SEED}. */
		private StageWeights() {
			Random random = new Random(STAGE_SEED);
			this.preprocess = seeded(random, CHANNELS, CHANNELS);
			this.projectIn = seeded(random, DIM, CHANNELS);
			this.memoryTokens = seeded(random, MEMORY, DIM);
			this.projectOut = seeded(random, CHANNELS, DIM);
			this.postprocess = seeded(random, CHANNELS, CHANNELS);
			this.token = seeded(random, BATCH, 1, DIM);
		}
	}

	/** What one forward and backward pass through the stages delivered. */
	private static final class Backward {
		/** The output, flattened. */
		private final double[] output;

		/** The gradient delivered to the latent, flattened. */
		private final double[] input;

		/** The gradient delivered to each trained weight, in the order the model wired them. */
		private final List<double[]> weights;

		/**
		 * Holds the results of one pass.
		 *
		 * @param output  the output
		 * @param input   the gradient delivered to the latent
		 * @param weights the gradient delivered to each trained weight
		 */
		private Backward(double[] output, double[] input, List<double[]> weights) {
			this.output = output;
			this.input = input;
			this.weights = weights;
		}
	}
}
