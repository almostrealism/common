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
import org.almostrealism.ml.CheckpointDecoder;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests of the whole gpt-oss decoder, {@code /pdsl/gpt_oss.pdsl} built by {@link GptOss}, on a
 * synthetic two-layer checkpoint with the published names and shapes: one sliding-window layer
 * followed by one full-attention layer, the final normalization and the output projection.
 */
public class GptOssModelTest extends TestSuiteBase {
	/** A sequence long enough to fill the sliding window's ring of caches twice. */
	private static final int[] LONG = {3, 17, 5, 11, 2, 19, 7, 13};

	/** A sequence that shares nothing with {@link #LONG} after its first token. */
	private static final int[] SHORT = {3, 8, 14, 1, 9};

	/**
	 * Building the decoder decodes the checkpoint's experts as part of the compiled model's setup,
	 * with nothing run by the caller: afterwards every expert member holds what running the
	 * checkpoint's own setup gives, and the experts are not all zero.
	 */
	@Test(timeout = 600000)
	public void compilingTheDecoderDecodesTheExperts() {
		GptOssConfig config = GptOssCheckpointTest.smallConfig();
		GptOssSyntheticCheckpoint synthetic = new GptOssSyntheticCheckpoint(config, 33);

		try (StateDictionary published = synthetic.toStateDictionary()) {
			GptOssCheckpoint reference = new GptOssCheckpoint(published, config);
			GptOssCheckpoint checkpoint = new GptOssCheckpoint(published, config);
			GptOss decoder = null;
			try {
				reference.setup().get().run();
				decoder = new GptOss(checkpoint, null);

				double largest = 0.0;
				for (int layer = 0; layer < config.layerCount; layer++) {
					for (int e = 0; e < config.experts; e++) {
						for (String projection : new String[] {GptOssConfig.GATE_UP_PROJ, GptOssConfig.DOWN_PROJ}) {
							String key = GptOssSyntheticCheckpoint.layerPrefix(layer) + "mlp.experts." + e
									+ "." + projection + ".weight";
							double[] expected = reference.require(key).toArray();
							double[] actual = checkpoint.require(key).toArray();
							Assert.assertArrayEquals(key, expected, actual, 0.0);
							for (double value : actual) largest = Math.max(largest, Math.abs(value));
						}
					}
				}

				Assert.assertTrue("every decoded expert value is zero", largest > 0.0);
			} finally {
				if (decoder != null) decoder.destroy();
				checkpoint.destroy();
				reference.destroy();
			}
		}
	}

	/**
	 * Every position's logits are one finite score per vocabulary entry, and a position's logits
	 * never depend on what was decoded after it: running {@link #SHORT} on a fresh decoder, and
	 * again after {@link #LONG} has filled every cache row (each of the sliding layer's rows more
	 * than once), gives the same logits at every position. The rows written by the later tokens of
	 * the longer sequence are still in the caches, so this holds only if no position reads a row
	 * written for a later position (or, in the sliding layer, one that has left its window).
	 */
	@Test(timeout = 900000)
	public void laterTokensNeverChangeEarlierPositions() {
		GptOssConfig config = GptOssCheckpointTest.smallConfig();
		GptOssSyntheticCheckpoint synthetic = new GptOssSyntheticCheckpoint(config, 31);

		try (StateDictionary published = synthetic.toStateDictionary()) {
			GptOssCheckpoint checkpoint = new GptOssCheckpoint(published, config);
			GptOss decoder = null;
			try {
				decoder = new GptOss(checkpoint, null);
				double[][] fresh = run(decoder, checkpoint, SHORT);
				run(decoder, checkpoint, LONG);
				double[][] after = run(decoder, checkpoint, SHORT);

				for (int step = 0; step < SHORT.length; step++) {
					Assert.assertEquals(config.vocabSize, fresh[step].length);
					for (int i = 0; i < config.vocabSize; i++) {
						Assert.assertTrue("logit " + i + " at step " + step, Double.isFinite(fresh[step][i]));
						Assert.assertEquals("logit " + i + " at step " + step,
								fresh[step][i], after[step][i], 1e-5);
					}
				}

				double spread = 0.0;
				for (int i = 0; i < config.vocabSize; i++) {
					spread = Math.max(spread, Math.abs(fresh[1][i] - fresh[2][i]));
				}
				Assert.assertTrue("successive positions gave the same logits", spread > 1e-3);
			} finally {
				if (decoder != null) decoder.destroy();
				checkpoint.destroy();
			}
		}
	}

	/**
	 * Tokens outside the sliding window still reach the output through the full-attention layer:
	 * two sequences that differ only in their first token give different logits at a position
	 * past the window.
	 */
	@Test(timeout = 900000)
	public void fullAttentionLayerSeesPastTheWindow() {
		GptOssConfig config = GptOssCheckpointTest.smallConfig();
		GptOssSyntheticCheckpoint synthetic = new GptOssSyntheticCheckpoint(config, 32);
		int[] other = LONG.clone();
		other[0] = 4;

		try (StateDictionary published = synthetic.toStateDictionary()) {
			GptOssCheckpoint checkpoint = new GptOssCheckpoint(published, config);
			GptOss decoder = null;
			try {
				decoder = new GptOss(checkpoint, null);
				double[][] first = run(decoder, checkpoint, LONG);
				double[][] second = run(decoder, checkpoint, other);

				int last = LONG.length - 1;
				Assert.assertTrue("the position is not past the window", last >= config.slidingWindow);
				double difference = 0.0;
				for (int i = 0; i < config.vocabSize; i++) {
					difference = Math.max(difference, Math.abs(first[last][i] - second[last][i]));
				}
				Assert.assertTrue("the first token did not reach position " + last, difference > 1e-6);
			} finally {
				if (decoder != null) decoder.destroy();
				checkpoint.destroy();
			}
		}
	}

	/**
	 * Runs the decoder over a sequence from position zero, one token at a time, feeding it the
	 * token's row of the checkpoint's embedding table, as its autoregressive driver does.
	 *
	 * @param decoder    the decoder
	 * @param checkpoint the checkpoint the decoder was built over
	 * @param tokens     the sequence
	 * @return each position's logits
	 */
	private double[][] run(GptOss decoder, GptOssCheckpoint checkpoint, int[] tokens) {
		double[][] logits = new double[tokens.length][];
		for (int step = 0; step < tokens.length; step++) {
			decoder.getPosition().fill(step);
			logits[step] = decoder.getCompiledModel().forward(embedding(checkpoint, tokens[step])).toArray();
		}

		return logits;
	}

	/**
	 * Returns the input a decoder over a checkpoint is fed for a token: a view of the token's row
	 * of the checkpoint's {@value CheckpointDecoder#EMBEDDINGS}.
	 *
	 * @param checkpoint the checkpoint
	 * @param token      the token
	 * @return the {@code [1, dim]} view
	 */
	static PackedCollection embedding(GptOssCheckpoint checkpoint, int token) {
		int dim = checkpoint.getConfig().dim;
		return checkpoint.require(CheckpointDecoder.EMBEDDINGS).range(new TraversalPolicy(1, dim), token * dim);
	}
}
