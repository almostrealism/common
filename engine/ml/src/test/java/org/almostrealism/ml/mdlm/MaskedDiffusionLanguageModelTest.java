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

package org.almostrealism.ml.mdlm;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;

/**
 * Tests of the {@link MaskedDiffusionLanguageModel} denoiser on small synthetic weights stored under
 * the published names: its output shape, that it is bidirectional (a later token changes an earlier
 * position's logits, the opposite of the causal models' property), that it reads the mask token as
 * an ordinary embedding row, that it ignores the noise level as the released checkpoint does, and
 * that its logits equal those of {@link MdlmReference}, a host transcription of the reference
 * {@code DITBackbone.forward}.
 */
public class MaskedDiffusionLanguageModelTest extends TestSuiteBase {
	/** Vocabulary size, the mask token included. */
	private static final int VOCAB = 16;

	/** The mask token, appended last as in the reference. */
	private static final int MASK = VOCAB - 1;

	/** Positions per sequence. */
	private static final int SEQ_LEN = 8;

	/** Model dimension. */
	private static final int DIM = 16;

	/** Attention heads. */
	private static final int HEADS = 2;

	/** Blocks. */
	private static final int DEPTH = 2;

	/** Width of the conditioning vector. */
	private static final int COND = 8;

	/** Seed of the synthetic weights. */
	private static final long SEED = 31L;


	/** The configuration under test. */
	private final MaskedDiffusionConfig config =
			new MaskedDiffusionConfig(VOCAB, MASK, SEQ_LEN, DIM, HEADS, DEPTH, COND, 1, false);

	/**
	 * The logits have the configured shape, and equal the host transcription of the reference
	 * forward pass at every position, for a sequence with masked and unmasked positions.
	 */
	@Test(timeout = 10 * 60000)
	public void logitsMatchReferenceForward() {
		StateDictionary weights = syntheticWeights(new Random(SEED));
		MaskedDiffusionLanguageModel model = new MaskedDiffusionLanguageModel(config, weights);
		try {
			Assert.assertEquals(config.getOutputShape(), model.getOutputShape());
			PackedCollection tokens = tokens(9);
			double[] actual = logits(model, tokens, 0.5);
			Assert.assertEquals(SEQ_LEN * VOCAB, actual.length);

			double[] expected = new MdlmReference(config, weights).logits(tokens.toArray());
			double scale = 0.0;
			for (double value : expected) scale = Math.max(scale, Math.abs(value));
			log("largest reference logit = " + scale);
			Assert.assertTrue("the synthetic model should produce non-trivial logits", scale > 0.1);

			for (int i = 0; i < expected.length; i++) {
				Assert.assertEquals("position " + i / VOCAB + " token " + i % VOCAB,
						expected[i], actual[i], 1e-4 * Math.max(1.0, scale));
			}
		} finally {
			model.destroy();
		}
	}

	/**
	 * The denoiser is bidirectional: changing the last token changes the logits at the first
	 * position. A causal model would leave every earlier position unchanged. The same sequence run at
	 * two noise levels gives the same logits, because the released checkpoint is not
	 * time-conditioned.
	 */
	@Test(timeout = 10 * 60000)
	public void laterTokenChangesEarlierPosition() {
		MaskedDiffusionLanguageModel model = new MaskedDiffusionLanguageModel(config,
				syntheticWeights(new Random(SEED)));
		try {
			double[] original = logits(model, tokens(9), 0.9);
			double[] altered = logits(model, tokens(2), 0.9);
			double[] otherTime = logits(model, tokens(9), 0.1);

			double firstRow = 0.0;
			for (int v = 0; v < VOCAB; v++) {
				firstRow = Math.max(firstRow, Math.abs(original[v] - altered[v]));
				Assert.assertEquals(original[v], otherTime[v], 0.0);
			}

			log("largest change of the first position's logits = " + firstRow);
			Assert.assertTrue("changing the last token must change the first position's logits", firstRow > 1e-4);
		} finally {
			model.destroy();
		}
	}

	/**
	 * The mask token is handled as published: it is an ordinary row of the embedding table, so a
	 * fully masked sequence is a valid input with finite logits, and only its embedding row decides
	 * its contribution; the vocabulary's own entry for it is left to the sampler's SUBS
	 * parameterization, not removed by the denoiser.
	 */
	@Test(timeout = 10 * 60000)
	public void maskTokenIsAnEmbeddingRow() {
		StateDictionary weights = syntheticWeights(new Random(SEED));
		MaskedDiffusionLanguageModel model = new MaskedDiffusionLanguageModel(config, weights);
		try {
			PackedCollection masked = new PackedCollection(config.getInputShape()).fill(MASK);
			double[] actual = logits(model, masked, 1.0);
			double[] expected = new MdlmReference(config, weights).logits(masked.toArray());
			for (int i = 0; i < expected.length; i++) {
				Assert.assertTrue("logit " + i + " is not finite", Double.isFinite(actual[i]));
				Assert.assertEquals("logit " + i, expected[i], actual[i], 1e-3);
			}
		} finally {
			model.destroy();
		}
	}

	/**
	 * The model rejects conditioning tensors, because it is conditioned by the unmasked tokens of its
	 * input; the configuration rejects a mask token outside the vocabulary; and the model rejects a
	 * time-conditioned configuration, which is not supported yet.
	 */
	@Test(timeout = 60000)
	public void rejectsConditioningTensors() {
		MaskedDiffusionLanguageModel model = new MaskedDiffusionLanguageModel(config,
				config.createWeights(MaskedDiffusionConfig.ROPE_BASE, 0.1, new Random(SEED)));
		PackedCollection tokens = tokens(9);
		PackedCollection t = new PackedCollection(config.getNoiseLevelShape());
		try {
			model.forward(tokens, t, new PackedCollection(shape(1, 4)), null);
			Assert.fail("a conditioning tensor must be rejected");
		} catch (IllegalArgumentException expected) {
			Assert.assertNotNull(expected.getMessage());
		} finally {
			model.destroy();
		}

		try {
			new MaskedDiffusionConfig(VOCAB, VOCAB, SEQ_LEN, DIM, HEADS, DEPTH, COND, 1, false);
			Assert.fail("a mask token outside the vocabulary must be rejected");
		} catch (IllegalArgumentException expected) {
			Assert.assertNotNull(expected.getMessage());
		}

		MaskedDiffusionConfig timed = new MaskedDiffusionConfig(VOCAB, MASK, SEQ_LEN, DIM, HEADS, DEPTH, COND, 1, true);
		try {
			new MaskedDiffusionLanguageModel(timed, timed.createWeights(MaskedDiffusionConfig.ROPE_BASE, 0.1, new Random(SEED)));
			Assert.fail("a time-conditioned configuration must be rejected until it is supported");
		} catch (IllegalArgumentException expected) {
			Assert.assertNotNull(expected.getMessage());
		}
	}

	/**
	 * A token sequence with two masked positions (the mask token is 15) and the given last token.
	 *
	 * @param last the last token
	 * @return the token ids, {@code (1, SEQ_LEN)}
	 */
	private PackedCollection tokens(double last) {
		return pack(3, 15, 7, 1, 15, 12, 0, last).reshape(config.getInputShape());
	}

	/**
	 * Runs the model as a {@link org.almostrealism.ml.audio.DiffusionModel} and copies its logits.
	 *
	 * @param model  the model
	 * @param tokens the token ids
	 * @param t      the noise level passed to the model
	 * @return the logits, position by position
	 */
	private double[] logits(MaskedDiffusionLanguageModel model, PackedCollection tokens, double t) {
		PackedCollection level = new PackedCollection(config.getNoiseLevelShape()).fill(t);
		try {
			return model.forward(tokens, level, null, null).toArray(0, SEQ_LEN * VOCAB);
		} finally {
			level.destroy();
		}
	}

	/**
	 * Synthetic weights under every published name of {@link #config}: LayerNorm scales near one,
	 * the rotary frequencies of the reference, and every other weight drawn with a standard
	 * deviation of 0.3, so that every stage, the modulation included, affects the output.
	 *
	 * @param random the source of the values
	 * @return the weights
	 */
	private StateDictionary syntheticWeights(Random random) {
		Map<String, PackedCollection> weights = new HashMap<>();
		for (Map.Entry<String, TraversalPolicy> entry : config.getWeightShapes().entrySet()) {
			String key = entry.getKey();
			CollectionProducer normal = cp(new PackedCollection(entry.getValue()).randnFill(random));
			CollectionProducer values;
			if (MaskedDiffusionConfig.INV_FREQ_KEY.equals(key)) {
				values = config.computeInvFreq(config.headSize, MaskedDiffusionConfig.ROPE_BASE);
			} else if (key.endsWith("norm1.weight") || key.endsWith("norm2.weight")
					|| key.endsWith("norm_final.weight")) {
				values = normal.multiply(0.2).add(1.0);
			} else {
				values = normal.multiply(0.3);
			}

			weights.put(key, values.evaluate().reshape(entry.getValue()));
		}

		return new StateDictionary(weights);
	}
}
