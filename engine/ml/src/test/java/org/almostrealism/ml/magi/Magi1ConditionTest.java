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

package org.almostrealism.ml.magi;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

/**
 * Tests the conditioning inputs of {@link Magi1Denoiser} against the published arithmetic
 * computed on the host: the sinusoidal timestep embedding and its MLP, the choice of the
 * null-caption row for the conditional and unconditional passes, and the refusal of a window
 * whose frames do not match its chunks. The weights are the synthetic ones of
 * {@link Magi1DenoiserTest}.
 */
public class Magi1ConditionTest extends TestSuiteBase {

	/**
	 * Every computation here reads float32 trigonometry and sums of hundreds of products, so it
	 * is compared with the host's double arithmetic to this absolute tolerance.
	 */
	private static final double TOLERANCE = 1e-3;

	/** Builds the synthetic weights and configuration of {@link Magi1DenoiserTest}. */
	private final Magi1DenoiserTest fixtures = new Magi1DenoiserTest();

	/**
	 * A window whose latent frames are not the chunk count times the chunk frames is refused
	 * before any graph is built, whether it is shorter or longer than the chunks it names.
	 */
	@Test(timeout = 60000)
	public void velocityRejectsMismatchedWindow() {
		Magi1Config config = Magi1DenoiserTest.small(1);
		Magi1Denoiser denoiser = new Magi1Denoiser(config, fixtures.syntheticWeights(config));
		int chunkFrames = config.getChunkFrames();

		for (int frames : new int[] { chunkFrames, 3 * chunkFrames, 2 * chunkFrames - 1 }) {
			boolean refused = false;
			try {
				denoiser.velocity(shape(1, config.getChannels(), frames, 8, 8), cp(pack(0.6, 0.2)),
						cp(new PackedCollection(shape(5, config.getCaptionChannels()))),
						cp(pack(1, 1, 1, 1, 1)), null, 0, 1, false);
			} catch (IllegalArgumentException e) {
				refused = true;
			}
			assertTrue("a window of " + frames + " frames is not two chunks", refused);
		}
	}

	/**
	 * The timestep embedding matches the published arithmetic: the cosines then the sines of
	 * {@code 1000 * t} times the 128 frequencies {@code 10000^(-i / 128)}, through a projection,
	 * SiLU and a second projection, for every chunk independently (including a chunk at
	 * {@code t = 0}, whose features are all cosines of zero).
	 */
	@Test(timeout = 120000)
	public void timestepEmbeddingMatchesPublishedArithmetic() {
		Magi1Config config = Magi1DenoiserTest.small(1);
		StateDictionary weights = fixtures.syntheticWeights(config);
		Magi1Denoiser denoiser = new Magi1Denoiser(config, weights);
		double[] times = { 0.0, 0.002, 0.05 };
		int size = config.getConditionSize();
		int half = Magi1Config.FREQUENCY_EMBEDDING_SIZE / 2;

		double[] actual = denoiser.timestepEmbedding(cp(pack(0.0, 0.002, 0.05))).evaluate().toArray();
		assertEquals(times.length * size, actual.length);

		for (int c = 0; c < times.length; c++) {
			double[] features = new double[2 * half];
			for (int i = 0; i < half; i++) {
				double argument = Magi1Config.TIMESTEP_RESCALE * times[c]
						* Math.exp(-Math.log(Magi1Config.TIMESTEP_MAX_PERIOD) * i / half);
				features[i] = Math.cos(argument);
				features[half + i] = Math.sin(argument);
			}

			double[] hidden = hostLinear(weights, "t_embedder.mlp.0", features);
			for (int i = 0; i < hidden.length; i++) {
				hidden[i] = hidden[i] / (1.0 + Math.exp(-hidden[i]));
			}

			double[] expected = hostLinear(weights, "t_embedder.mlp.2", hidden);
			for (int i = 0; i < size; i++) {
				assertEquals("chunk " + c + " feature " + i, expected[i], actual[c * size + i], TOLERANCE);
			}
		}
	}

	/**
	 * The conditions of the unconditional and the conditional pass differ, for every chunk alike,
	 * by the adaLN projection of the last null-caption row minus that of the second to last: each
	 * pass reads its own published row and adds it to every chunk's timestep embedding.
	 */
	@Test(timeout = 120000)
	public void conditionSelectsNullCaptionRow() {
		Magi1Config config = Magi1DenoiserTest.small(1);
		StateDictionary weights = fixtures.syntheticWeights(config);
		Magi1Denoiser denoiser = new Magi1Denoiser(config, weights);
		int size = config.getConditionSize();
		int channels = config.getCaptionChannels();
		int rows = config.getCaptionLength();

		double[] conditional = denoiser.condition(cp(pack(0.6, 0.2)), false).evaluate().toArray();
		double[] unconditional = denoiser.condition(cp(pack(0.6, 0.2)), true).evaluate().toArray();
		assertEquals(2 * size, conditional.length);
		assertEquals(2 * size, unconditional.length);

		double[] embedding = weights.get("y_embedder.null_caption_embedding").toArray();
		double[] last = new double[channels];
		double[] secondToLast = new double[channels];
		for (int i = 0; i < channels; i++) {
			last[i] = embedding[(rows - 1) * channels + i];
			secondToLast[i] = embedding[(rows - 2) * channels + i];
		}

		double[] lastProjection = hostLinear(weights, "y_embedder.y_proj_adaln.0", last);
		double[] secondProjection = hostLinear(weights, "y_embedder.y_proj_adaln.0", secondToLast);

		for (int c = 0; c < 2; c++) {
			for (int i = 0; i < size; i++) {
				assertEquals("chunk " + c + " feature " + i, lastProjection[i] - secondProjection[i],
						unconditional[c * size + i] - conditional[c * size + i], TOLERANCE);
			}
		}
	}

	/**
	 * Applies a published linear layer to a vector on the host: the {@code (out, in)} weight
	 * {@code prefix.weight} and the bias {@code prefix.bias}.
	 *
	 * @param weights the state dictionary
	 * @param prefix  the published name of the layer
	 * @param input   the input vector
	 * @return the output vector
	 */
	private static double[] hostLinear(StateDictionary weights, String prefix, double[] input) {
		double[] weight = weights.get(prefix + ".weight").toArray();
		double[] bias = weights.get(prefix + ".bias").toArray();
		double[] output = new double[bias.length];
		for (int o = 0; o < output.length; o++) {
			double sum = bias[o];
			for (int i = 0; i < input.length; i++) {
				sum += weight[o * input.length + i] * input[i];
			}
			output[o] = sum;
		}
		return output;
	}
}
