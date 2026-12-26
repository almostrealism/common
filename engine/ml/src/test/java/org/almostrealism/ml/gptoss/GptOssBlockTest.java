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

package org.almostrealism.ml.gptoss;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.ml.RotationFeatures;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.model.WeightGroup;
import org.almostrealism.persist.assets.GgmlType;
import org.almostrealism.persist.assets.Mxfp4Tensor;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;

/**
 * Tests of one gpt-oss decoder layer, {@code gpt_oss_block} of {@code /pdsl/gpt_oss.pdsl}, built
 * on a synthetic checkpoint with the published names and shapes. Weights are chosen so that each
 * stage's output has a closed form that is computed by hand here: the attention with sinks over a
 * sliding window and over the whole sequence, the router's choice and gates, and an expert's
 * clamped SwiGLU over its interleaved gate and up projections.
 */
public class GptOssBlockTest extends TestSuiteBase implements RotationFeatures {
	/** The number of positions each attention test runs. */
	private static final int STEPS = 6;

	/** The layer every test builds. */
	private static final int LAYER = 0;

	/**
	 * With zero query and key projections every score is zero, so each head spreads its attention
	 * evenly over the {@code n} cached positions it sees and its sink: with the values all equal to
	 * the value bias {@code b}, the head's output is {@code n / (n + exp(sink)) * b}. A layer with
	 * a window of three rows sees {@code min(t + 1, 3)} positions at step {@code t}; a layer over
	 * the whole sequence sees {@code t + 1}. The experts are zero, so the block adds only that.
	 */
	@Test(timeout = 600000)
	public void attentionWithSinksOverWindowAndSequence() {
		GptOssConfig config = GptOssCheckpointTest.smallConfig();
		for (int rows : new int[] {config.getSlidingRows(), config.seqLen}) {
			GptOssSyntheticCheckpoint synthetic = new GptOssSyntheticCheckpoint(config, 21);
			PackedCollection valueBias = closedFormAttention(synthetic);
			zeroExperts(synthetic);

			double[] bias = valueBias.toArray();
			double[] sinks = synthetic.get(prefix() + "self_attn.sinks").toArray();
			int group = config.headCount / config.kvHeadCount;
			Random random = new Random(22);

			runBlock(synthetic, rows, (step, input, output) -> {
				int seen = Math.min(step + 1, rows);
				for (int h = 0; h < config.headCount; h++) {
					double share = seen / (seen + Math.exp(sinks[h]));
					for (int d = 0; d < config.headSize; d++) {
						int i = h * config.headSize + d;
						double expected = input[i] + share * bias[(h / group) * config.headSize + d];
						Assert.assertEquals("rows=" + rows + " step=" + step + " [" + i + "]",
								expected, output[i], 1e-5);
					}
				}
			}, random);
		}
	}

	/**
	 * The router's weights are zero and its bias {@code [0.3, 2.0, -1.0, 1.0]}, so it chooses
	 * experts 1 and 3 for every token, gated by the softmax of their biases, {@code 2.0} and
	 * {@code 1.0}. Every expert's weights are zero and its down-projection bias is the unit vector
	 * of its own index, so the block adds {@code g1} at index 1 and {@code g3} at index 3.
	 */
	@Test(timeout = 600000)
	public void routerChoosesHandComputedExperts() {
		GptOssConfig config = GptOssCheckpointTest.smallConfig();
		GptOssSyntheticCheckpoint synthetic = new GptOssSyntheticCheckpoint(config, 23);
		silenceAttention(synthetic);
		zeroExperts(synthetic);
		synthetic.put(prefix() + "mlp.router.weight", synthetic.zero(config.experts, config.dim));
		synthetic.put(prefix() + "mlp.router.bias", pack(0.3, 2.0, -1.0, 1.0));

		synthetic.put(prefix() + "mlp.experts.down_proj_bias",
				identity(shape(config.experts, config.dim)).evaluate());

		double g1 = Math.exp(2.0) / (Math.exp(2.0) + Math.exp(1.0));
		double g3 = 1.0 - g1;
		runBlock(synthetic, config.getSlidingRows(), (step, input, output) -> {
			for (int i = 0; i < config.dim; i++) {
				double expected = input[i] + (i == 1 ? g1 : 0.0) + (i == 3 ? g3 : 0.0);
				Assert.assertEquals("step=" + step + " [" + i + "]", expected, output[i], 1e-5);
			}
		}, new Random(24));
	}

	/**
	 * With the attention silenced and the router choosing experts 0 and 2 by its bias, the block
	 * adds the gated sum of those experts' clamped SwiGLU outputs, computed here from the decoded
	 * weights: {@code h = rmsnorm(x)}, {@code gate} and {@code up} the even and odd rows of the
	 * fused projection of {@code h} plus its bias, {@code gate} clamped above and {@code up} on both
	 * sides at the limit, and {@code down(gate * sigmoid(alpha * gate) * (up + 1)) + bias}. The
	 * limit is small enough that both clamps take effect on the random experts.
	 */
	@Test(timeout = 600000)
	public void expertsComputeClampedSwiglu() {
		GptOssConfig base = GptOssCheckpointTest.smallConfig();
		GptOssConfig config = new GptOssConfig(base.dim, base.hiddenDim, base.layerCount,
				base.headCount, base.kvHeadCount, base.headSize, base.vocabSize, base.seqLen,
				base.slidingWindow, base.experts, base.expertsPerToken, base.swigluAlpha, 2.0,
				base.epsilon, base.ropeTheta, base.ropeFactor, base.ropeOriginalContext,
				base.ropeBetaFast, base.ropeBetaSlow);
		GptOssSyntheticCheckpoint synthetic = new GptOssSyntheticCheckpoint(config, 25);
		silenceAttention(synthetic);
		synthetic.put(prefix() + "mlp.router.weight", synthetic.zero(config.experts, config.dim));
		synthetic.put(prefix() + "mlp.router.bias", pack(1.5, -1.0, 0.5, -2.0));
		double[] norm = synthetic.get(prefix() + "post_attention_layernorm.weight").toArray();

		double g0 = Math.exp(1.5) / (Math.exp(1.5) + Math.exp(0.5));
		double[] gates = {g0, 0.0, 1.0 - g0, 0.0};
		int[] clamped = new int[2];

		runBlock(synthetic, config.getSlidingRows(), (step, input, output, checkpoint) -> {
			double sum = 0.0;
			for (double v : input) sum += v * v;
			double scale = 1.0 / Math.sqrt(sum / config.dim + config.epsilon);

			double[] expected = input.clone();
			for (int e = 0; e < config.experts; e++) {
				if (gates[e] == 0.0) continue;
				double[] y = expert(config, checkpoint, e, input, scale, norm, clamped);
				for (int i = 0; i < config.dim; i++) expected[i] += gates[e] * y[i];
			}

			for (int i = 0; i < config.dim; i++) {
				Assert.assertEquals("step=" + step + " [" + i + "]", expected[i], output[i],
						1e-4 * Math.max(1.0, Math.abs(expected[i])));
			}
		}, new Random(26));

		Assert.assertTrue("the gate was never clamped", clamped[0] > 0);
		Assert.assertTrue("the up projection was never clamped", clamped[1] > 0);
	}

	/**
	 * Computes one expert's output for a token from its decoded weights.
	 *
	 * @param config     the configuration
	 * @param checkpoint the checkpoint, after setup
	 * @param e          the expert
	 * @param input      the token's residual stream
	 * @param scale      the reciprocal of the stream's RMS
	 * @param norm       the post-attention normalization weights
	 * @param clamped    counts of clamped gate and up values, incremented
	 * @return the expert's output, {@code [dim]}
	 */
	private static double[] expert(GptOssConfig config, GptOssCheckpoint checkpoint, int e,
								   double[] input, double scale, double[] norm, int[] clamped) {
		String member = prefix() + "mlp.experts." + e + ".";
		double[] gateUp = checkpoint.require(member + "gate_up_proj.weight").toArray();
		double[] gateUpBias = checkpoint.require(member + "gate_up_proj.bias").toArray();
		double[] down = checkpoint.require(member + "down_proj.weight").toArray();
		double[] downBias = checkpoint.require(member + "down_proj.bias").toArray();
		double limit = config.swigluLimit;

		double[] glu = new double[config.hiddenDim];
		for (int j = 0; j < config.hiddenDim; j++) {
			double gate = gateUpBias[2 * j];
			double up = gateUpBias[2 * j + 1];
			for (int i = 0; i < config.dim; i++) {
				double h = input[i] * scale * norm[i];
				gate += gateUp[(2 * j) * config.dim + i] * h;
				up += gateUp[(2 * j + 1) * config.dim + i] * h;
			}

			if (gate > limit) clamped[0]++;
			if (Math.abs(up) > limit) clamped[1]++;
			gate = Math.min(gate, limit);
			up = Math.max(-limit, Math.min(up, limit));
			glu[j] = gate / (1.0 + Math.exp(-config.swigluAlpha * gate)) * (up + 1.0);
		}

		double[] y = new double[config.dim];
		for (int i = 0; i < config.dim; i++) {
			y[i] = downBias[i];
			for (int j = 0; j < config.hiddenDim; j++) {
				y[i] += down[i * config.hiddenDim + j] * glu[j];
			}
		}

		return y;
	}

	/**
	 * Sets the layer's attention so that its output has a closed form: zero query and key
	 * projections, a zero value projection with a random bias, an identity output projection and a
	 * zero output bias.
	 *
	 * @param synthetic the checkpoint
	 * @return the value bias
	 */
	private PackedCollection closedFormAttention(GptOssSyntheticCheckpoint synthetic) {
		GptOssConfig config = synthetic.getConfig();
		int attention = config.headCount * config.headSize;
		int kv = config.kvHeadCount * config.headSize;
		silenceAttention(synthetic);

		PackedCollection valueBias = synthetic.normal(0.0, 1.0, kv);
		synthetic.put(prefix() + "self_attn.v_proj.bias", valueBias);

		synthetic.put(prefix() + "self_attn.o_proj.weight",
				identity(shape(config.dim, attention)).evaluate());
		return valueBias;
	}

	/**
	 * Silences the layer's attention: every projection and bias of it is zero.
	 *
	 * @param synthetic the checkpoint
	 */
	private void silenceAttention(GptOssSyntheticCheckpoint synthetic) {
		GptOssConfig config = synthetic.getConfig();
		int attention = config.headCount * config.headSize;
		int kv = config.kvHeadCount * config.headSize;
		synthetic.put(prefix() + "self_attn.q_proj.weight", synthetic.zero(attention, config.dim));
		synthetic.put(prefix() + "self_attn.q_proj.bias", synthetic.zero(attention));
		synthetic.put(prefix() + "self_attn.k_proj.weight", synthetic.zero(kv, config.dim));
		synthetic.put(prefix() + "self_attn.k_proj.bias", synthetic.zero(kv));
		synthetic.put(prefix() + "self_attn.v_proj.weight", synthetic.zero(kv, config.dim));
		synthetic.put(prefix() + "self_attn.v_proj.bias", synthetic.zero(kv));
		synthetic.put(prefix() + "self_attn.o_proj.bias", synthetic.zero(config.dim));
	}

	/**
	 * Makes every expert of the layer zero: zero MXFP4 codes and zero biases.
	 *
	 * @param synthetic the checkpoint
	 */
	private void zeroExperts(GptOssSyntheticCheckpoint synthetic) {
		GptOssConfig config = synthetic.getConfig();
		for (String projection : new String[] {GptOssConfig.GATE_UP_PROJ, GptOssConfig.DOWN_PROJ}) {
			String name = prefix() + "mlp.experts." + projection;
			TraversalPolicy shape = config.expertProjectionShape(projection);
			synthetic.put(name + "_blocks", synthetic.zero(config.experts, shape.length(1),
					shape.length(2) / GgmlType.MXFP4.getBlockSize(), Mxfp4Tensor.BLOCK_BYTES));
			synthetic.put(name + "_bias", synthetic.zero(config.experts, shape.length(1)));
		}
	}

	/**
	 * Builds {@code gpt_oss_block} for {@link #LAYER} with caches of {@code rows} rows, runs it for
	 * {@link #STEPS} positions on random inputs, and checks each position's output.
	 *
	 * @param synthetic the checkpoint
	 * @param rows      the number of cache rows
	 * @param check     the check of each position
	 * @param random    the generator of the inputs
	 */
	private void runBlock(GptOssSyntheticCheckpoint synthetic, int rows, StepCheck check, Random random) {
		runBlock(synthetic, rows, (StepCheckWithWeights) (step, input, output, checkpoint) ->
				check.check(step, input, output), random);
	}

	/**
	 * Builds {@code gpt_oss_block} for {@link #LAYER} with caches of {@code rows} rows, runs it for
	 * {@link #STEPS} positions on random inputs, and checks each position's output with access to
	 * the decoded checkpoint.
	 *
	 * @param synthetic the checkpoint
	 * @param rows      the number of cache rows
	 * @param check     the check of each position
	 * @param random    the generator of the inputs
	 */
	private void runBlock(GptOssSyntheticCheckpoint synthetic, int rows, StepCheckWithWeights check,
						  Random random) {
		GptOssConfig config = synthetic.getConfig();
		PackedCollection position = new PackedCollection(1);
		PackedCollection rope = computeYarnRopeFreqs(config.seqLen, config.headSize, config.ropeTheta,
				config.ropeFactor, config.ropeOriginalContext, config.ropeBetaFast,
				config.ropeBetaSlow).evaluate();

		try (StateDictionary published = synthetic.toStateDictionary()) {
			GptOssCheckpoint checkpoint = new GptOssCheckpoint(published, config);
			CompiledModel compiled = null;
			try {
				WeightGroup block = checkpoint.group("model.layers." + LAYER);
				Map<String, Object> args = new HashMap<>();
				args.put("settings", config.toPdslSettings());
				args.put("block", block);
				args.put("rows", rows);
				args.put("rope", rope);
				args.put("position", p(position));

				PdslLoader loader = new PdslLoader();
				Model model = new Model(shape(1, config.dim)).addSetup(block);
				model.add(loader.buildLayer(loader.parseResource("/pdsl/gpt_oss.pdsl"),
						"gpt_oss_block", shape(1, config.dim), args));
				compiled = model.compile(false);

				for (int step = 0; step < STEPS; step++) {
					position.fill(step);
					PackedCollection token = randn(shape(1, config.dim), 0.0, 1.0, random).evaluate();
					double[] input = token.toArray();

					double[] output = compiled.forward(token).toArray();
					Assert.assertEquals(config.dim, output.length);
					check.check(step, input, output, checkpoint);
				}
			} finally {
				if (compiled != null) compiled.destroy();
				checkpoint.destroy();
			}
		}
	}

	/**
	 * Returns the published name prefix of the tested layer.
	 *
	 * @return the prefix
	 */
	private static String prefix() {
		return GptOssSyntheticCheckpoint.layerPrefix(LAYER);
	}

	/** A check of one position's output. */
	private interface StepCheck {
		/**
		 * Checks one position's output.
		 *
		 * @param step   the position
		 * @param input  the input at that position
		 * @param output the block's output
		 */
		void check(int step, double[] input, double[] output);
	}

	/** A check of one position's output that reads the decoded weights. */
	private interface StepCheckWithWeights {
		/**
		 * Checks one position's output.
		 *
		 * @param step       the position
		 * @param input      the input at that position
		 * @param output     the block's output
		 * @param checkpoint the decoded checkpoint
		 */
		void check(int step, double[] input, double[] output, GptOssCheckpoint checkpoint);
	}
}
