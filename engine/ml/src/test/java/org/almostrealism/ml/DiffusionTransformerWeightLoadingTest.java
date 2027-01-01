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
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.audio.ConditioningMode;
import org.almostrealism.ml.audio.DiffusionTransformer;
import org.almostrealism.ml.audio.DiffusionTransformerConfig;
import org.almostrealism.ml.audio.TimestepEncoding;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.Map;
import java.util.Random;

/**
 * Pins how a {@link DiffusionTransformer} loads its weights from a {@link StateDictionary}: which
 * weights it reads, which it reports unread, how it rejects a weight of the wrong size, and the
 * output it computes from fixed synthetic weights and input. The expected output was recorded from
 * the transformer before its weight lookup and unused-weight tracking moved to the weight types, so
 * this test shows that move left the loaded weights, and therefore the output, unchanged.
 */
public class DiffusionTransformerWeightLoadingTest extends TestSuiteBase {

	/** Summary of the output for {@link #config()} on {@link #run}'s input; see {@link OutputSummary}. */
	private static final double[] EXPECTED_OUTPUT = {
			0.010764659382402897, 0.013185576031548372, 0.0400770828127861, -0.021477654576301575, -0.019208844751119614,
			-0.06838459461351244
	};

	/** Number of latent channels of the small transformer. */
	private static final int IO_CHANNELS = 2;

	/** Embedding width of the small transformer. */
	private static final int EMBED_DIM = 16;

	/** Width of the global conditioning vector. */
	private static final int GLOBAL_COND_DIM = 8;

	/** Number of latent positions. */
	private static final int AUDIO_SEQ_LEN = 6;

	/**
	 * A small configuration covering the adaLN, memory-token and deterministic timestep paths.
	 *
	 * @param condTokenDim width of the cross-attention tokens; with no conditioning sequence the
	 *                     cross-attention weights are present but unused
	 * @return the configuration
	 */
	private DiffusionTransformerConfig config(int condTokenDim) {
		return new DiffusionTransformerConfig(IO_CHANNELS, EMBED_DIM, 1, 2, 1, condTokenDim, GLOBAL_COND_DIM,
				"rf_denoiser", AUDIO_SEQ_LEN, 0)
				.withConditioningMode(ConditioningMode.ADALN)
				.withMemoryTokens(2)
				.withTimestepEncoding(TimestepEncoding.EXPO);
	}

	/**
	 * The configuration without cross-attention tokens.
	 *
	 * @return the configuration
	 */
	private DiffusionTransformerConfig config() {
		return config(0);
	}

	/**
	 * Builds a transformer over the weights and runs it on a fixed input.
	 *
	 * @param config  the configuration
	 * @param weights the weights
	 * @return the output
	 */
	private PackedCollection run(DiffusionTransformerConfig config, Map<String, PackedCollection> weights) {
		Random random = new Random(41);
		PackedCollection input = new PackedCollection(shape(1, IO_CHANNELS, AUDIO_SEQ_LEN)).randnFill(random);
		PackedCollection timestep = new PackedCollection(shape(1, 1)).fill(0.3);
		PackedCollection globalCond = new PackedCollection(shape(1, GLOBAL_COND_DIM)).randnFill(random);

		DiffusionTransformer transformer = new DiffusionTransformer(config, new StateDictionary(weights));
		try {
			return new PackedCollection(transformer.forward(input, timestep, null, globalCond)).clone();
		} finally {
			transformer.destroy();
		}
	}

	/** The transformer's output on fixed weights and input is what it was before the change. */
	@Test(timeout = 240000)
	public void outputIsUnchanged() {
		DiffusionTransformerConfig config = config();
		new OutputSummary(run(config, new DiffusionTransformerWeightFixture().weights(config))).assertMatches(EXPECTED_OUTPUT);
	}

	/**
	 * Cross-attention weights a configuration without a conditioning sequence does not read are
	 * expected-unused: the transformer accepts them and computes the same output as without them.
	 */
	@Test(timeout = 240000)
	public void expectedUnusedWeightsAreAccepted() {
		DiffusionTransformerConfig config = config(4);
		Map<String, PackedCollection> weights = new DiffusionTransformerWeightFixture().weights(config);
		weights.put("model.model.to_cond_embed.0.weight", new PackedCollection(shape(EMBED_DIM, 4)));
		weights.put("model.model.to_cond_embed.2.weight", new PackedCollection(shape(EMBED_DIM, EMBED_DIM)));
		new OutputSummary(run(config, weights)).assertMatches(EXPECTED_OUTPUT);
	}

	/** A weight the architecture does not read is reported by name. */
	@Test(timeout = 120000)
	public void unreadWeightIsReported() {
		DiffusionTransformerConfig config = config();
		Map<String, PackedCollection> weights = new DiffusionTransformerWeightFixture().weights(config);
		weights.put("model.model.transformer.extra.weight", new PackedCollection(shape(EMBED_DIM)));
		try {
			run(config, weights);
			throw new AssertionError("an unread weight must be rejected");
		} catch (IllegalStateException e) {
			assertTrue(e.getMessage(), e.getMessage().contains("model.model.transformer.extra.weight"));
		}
	}

	/** A weight the architecture reads but the dictionary lacks is rejected by name. */
	@Test(timeout = 120000)
	public void missingWeightIsRejected() {
		DiffusionTransformerConfig config = config();
		Map<String, PackedCollection> weights = new DiffusionTransformerWeightFixture().weights(config);
		weights.remove("model.model.transformer.layers.0.ff.ff.2.bias");
		try {
			run(config, weights);
			throw new AssertionError("a missing weight must be rejected");
		} catch (IllegalArgumentException e) {
			assertTrue(e.getMessage(), e.getMessage().contains("model.model.transformer.layers.0.ff.ff.2.bias"));
		}
	}

	/** A weight of the wrong size is rejected with a message naming its key and both shapes. */
	@Test(timeout = 120000)
	public void wrongSizeIsRejectedNamingBothShapes() {
		DiffusionTransformerConfig config = config();
		Map<String, PackedCollection> weights = new DiffusionTransformerWeightFixture().weights(config);
		String key = "model.model.transformer.project_in.weight";
		TraversalPolicy wrong = shape(EMBED_DIM, IO_CHANNELS + 1);
		weights.put(key, new PackedCollection(wrong));
		try {
			run(config, weights);
			throw new AssertionError("a weight of the wrong size must be rejected");
		} catch (IllegalArgumentException e) {
			String message = e.getMessage();
			assertTrue(message, message.contains(key));
			assertTrue(message, message.contains(wrong.toString()));
			assertTrue(message, message.contains(shape(EMBED_DIM, IO_CHANNELS).toString()));
		}
	}
}
