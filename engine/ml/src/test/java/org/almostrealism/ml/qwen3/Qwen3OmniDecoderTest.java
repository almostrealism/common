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

package org.almostrealism.ml.qwen3;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestSuiteBase;
import org.almostrealism.util.TestUtils;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Paths;

/**
 * Runs the text decoder of the published Qwen3-Omni-30B-A3B-Captioner checkpoint through
 * {@code /pdsl/qwen3_moe.pdsl} and compares its logits with those of
 * {@code engine/ml/scripts/qwen3_moe_reference.py}, a numpy transcription of the reference
 * decoder that shares no code with the framework.
 *
 * <p>The checkpoint is read directly from its safetensors shards ({@code thinker} holds the
 * decoder). The prompt is "The capital of France is", followed by the reference's greedy
 * continuation " Paris. True"; at every position the five highest logits must name the same
 * tokens, in the same order, with the same values. The expected values were produced by</p>
 *
 * <pre>
 * python3 qwen3_moe_reference.py &lt;checkpoint&gt; --prefix thinker. \
 *     --words The Ġcapital Ġof ĠFrance Ġis --generate 3
 * </pre>
 *
 * <p>The decoder has 48 layers of 128 experts. Routing reads each layer's experts through a
 * concatenation producer. Where a kernel can take every expert tensor as an argument, the
 * concatenation is read in place. Where it cannot (Metal), the concatenation computes groups of
 * experts with kernels of their own, which copy the experts' weights on every step. The mapped
 * shards are widened to 32-bit floats on load, and the experts' weights alone (roughly 29 billion
 * values across the 48 layers) are about 116 GB. The test therefore needs a machine with that much
 * memory, and twice that where the groups are computed.</p>
 */
public class Qwen3OmniDecoderTest extends TestSuiteBase {

	/** Directory the published checkpoint was downloaded to. */
	private static final String CHECKPOINT = "/Users/Shared/models/Qwen3-Omni-30B-A3B-Captioner";

	/** Positions the key and value caches hold, more than the prompt needs. */
	private static final int SEQ_LEN = 64;

	/** The prompt and its greedy continuation, as token ids. */
	private static final int[] TOKENS = { 785, 6722, 315, 9625, 374, 12095, 13, 3007 };

	/** The five highest-scoring token ids the reference predicts after each position. */
	private static final int[][] TOP_IDS = {
			{ 2701, 220, 3082, 2629, 5461 },
			{ 315, 3283, 6524, 3081, 5944 },
			{ 279, 264, 892, 8330, 5616 },
			{ 374, 11, 271, 198, 702 },
			{ 12095, 7148, 2598, 19846, 21718 },
			{ 13, 382, 624, 11, 323 },
			{ 3007, 576, 12095, 2160, 3555 },
			{ 476, 13, 382, 11, 624 }
	};

	/** The reference's logits for {@link #TOP_IDS}. */
	private static final double[][] TOP_LOGITS = {
			{ 19.8613, 18.5259, 16.7059, 16.2925, 16.2416 },
			{ 22.7724, 21.5775, 20.7148, 20.6111, 20.5115 },
			{ 21.0483, 18.8542, 18.4886, 18.0030, 17.9175 },
			{ 22.9198, 21.9999, 19.9806, 19.8213, 19.3117 },
			{ 21.7645, 20.3491, 19.4928, 18.4440, 18.2565 },
			{ 23.5175, 22.6767, 22.4979, 22.2096, 20.0277 },
			{ 20.6575, 19.6786, 19.5256, 19.1594, 18.8452 },
			{ 25.9867, 21.7108, 21.1124, 20.5919, 19.8715 }
	};

	/**
	 * Agreement required of each logit: the expected values are rounded to four decimals, and the
	 * two computations differ in summation order over 48 layers.
	 */
	private static final double TOLERANCE = 1e-3;

	/** Every position's highest logits agree with the reference decoder. */
	@Test(timeout = 2400000)
	@TestDepth(3)
	public void logitsMatchReference() throws Exception {
		Assume.assumeTrue("Skipping comparison test in pipeline profile", TestUtils.isComparisonTestEnabled());
		Assume.assumeTrue("Checkpoint not available at " + CHECKPOINT, Files.exists(Paths.get(CHECKPOINT)));

		try (StateDictionary checkpoint = new StateDictionary(CHECKPOINT)) {
			Qwen3MoeConfig config = Qwen3MoeConfig.fromCheckpoint(checkpoint.group("thinker"),
					8, true, 1e6, 1e-6, SEQ_LEN);
			log("config=" + config);
			StateDictionary thinker = checkpoint.group("thinker");

			long start = System.currentTimeMillis();
			try (Qwen3 decoder = new Qwen3(config, thinker, null)) {
				log("buildMillis=" + (System.currentTimeMillis() - start));
				PackedCollection embeddings = thinker.get("model.embed_tokens.weight");

				for (int step = 0; step < TOKENS.length; step++) {
					a(cp(decoder.getPosition()), c((double) step)).get().run();
					PackedCollection input = new PackedCollection(shape(1, config.dim));
					a(cp(input), cp(embeddings.range(shape(config.dim), TOKENS[step] * config.dim))).get().run();

					long stepStart = System.currentTimeMillis();
					double[] logits = decoder.getCompiledModel().forward(input).toArray();
					log("step=" + step + " millis=" + (System.currentTimeMillis() - stepStart));
					assertTopLogits(step, logits);
				}
			}
		}
	}

	/**
	 * Checks that the five highest logits of one position name the reference's tokens in its
	 * order, with its values.
	 *
	 * @param step   the position
	 * @param logits the decoder's logits at that position
	 */
	private void assertTopLogits(int step, double[] logits) {
		Assert.assertEquals("vocabulary size", 152064, logits.length);
		boolean[] taken = new boolean[logits.length];
		for (int rank = 0; rank < TOP_IDS[step].length; rank++) {
			int best = -1;
			for (int i = 0; i < logits.length; i++) {
				if (!taken[i] && (best < 0 || logits[i] > logits[best])) best = i;
			}
			taken[best] = true;
			log("step=" + step + " rank=" + rank + " id=" + best + " logit=" + logits[best]
					+ " expectedId=" + TOP_IDS[step][rank] + " expectedLogit=" + TOP_LOGITS[step][rank]);
			Assert.assertEquals("logit of token " + TOP_IDS[step][rank] + " at step " + step,
					TOP_LOGITS[step][rank], logits[TOP_IDS[step][rank]], TOLERANCE);
			Assert.assertEquals("token ranked " + rank + " at step " + step, TOP_IDS[step][rank], best);
		}
	}
}
