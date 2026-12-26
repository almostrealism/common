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

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.ParameterUpdate;
import org.almostrealism.ml.DiffusionTransformerWeightFixture;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.ModelTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.DoubleSupplier;

/**
 * Compares the gradients that training a {@link DiffusionTransformer} delivers to the weights of its
 * timestep and global embeddings with finite differences.
 *
 * <p>The transformer reads both embeddings from the memory they are {@link Model#captureInput captured}
 * in: as a token in front of the sequence, or as the modulation of every block. That memory is the only
 * route from the loss to these weights. The gradient is read off a training step: with a learning rate
 * of one, the gradient of a weight is what the step subtracts from it.</p>
 */
public class DiffusionTransformerGradientTest extends TestSuiteBase implements ModelTestFeatures {
	/** Latent channels. */
	private static final int CHANNELS = 2;

	/** Latent positions. */
	private static final int LENGTH = 4;

	/** Transformer width. */
	private static final int DIM = 8;

	/** Width of the global conditioning vector. */
	private static final int GLOBAL_DIM = 3;

	/**
	 * Step of the finite differences where the conditioning is a token in front of the sequence. The
	 * objective is computed at single precision, and the rounding of each value of it is divided by the
	 * step, so a step of {@code 1e-2} leaves about {@code 5e-4} of rounding in every estimate: more than
	 * {@link #TOLERANCE} permits for gradients whose largest value is a few hundredths, as those of these
	 * embeddings are. The objective is nearly linear in them, so the truncation error of the
	 * {@link #extrapolatedDifferences extrapolated differences}, which grows with the fourth power of
	 * the step, stays far below the rounding at this larger step.
	 */
	private static final double PREPENDED_EPSILON = 1e-1;

	/**
	 * Step of the finite differences where the conditioning modulates every block. The gradients are
	 * thousands of times larger, so rounding matters little, but the objective bends sharply, and a
	 * larger step would leave a large truncation error.
	 */
	private static final double MODULATION_EPSILON = 1e-2;

	/** Largest difference from the finite differences, relative to the largest gradient value. */
	private static final double TOLERANCE = 5e-3;

	/** The magnitude the largest gradient value must exceed. */
	private static final double MINIMUM = 1e-4;

	/** Factor by which the fixture's small weights are enlarged, so that the conditioning matters. */
	private static final double WEIGHT_FACTOR = 5.0;

	/** The timestep embedding alone is the token in front of the sequence. */
	@Test(timeout = 10 * 60000)
	public void prependedTimestep() {
		assertEmbeddingGradients(config(0), PREPENDED_EPSILON);
	}

	/** The token is the sum of the timestep and global embeddings, behind learned memory tokens. */
	@Test(timeout = 10 * 60000)
	public void prependedTimestepAndGlobal() {
		assertEmbeddingGradients(config(GLOBAL_DIM).withMemoryTokens(2), PREPENDED_EPSILON);
	}

	/** The sum of the two embeddings modulates every block. */
	@Test(timeout = 10 * 60000)
	public void adaptiveNormalization() {
		assertEmbeddingGradients(config(GLOBAL_DIM).withConditioningMode(ConditioningMode.ADALN),
				MODULATION_EPSILON);
	}

	/**
	 * A transformer of two blocks.
	 *
	 * @param globalCondDim the width of the global conditioning vector, or zero for none
	 * @return the configuration
	 */
	private DiffusionTransformerConfig config(int globalCondDim) {
		return new DiffusionTransformerConfig(CHANNELS, DIM, 2, 2, 1, 0, globalCondDim,
				"rf_denoiser", LENGTH, 0).withTimestepEncoding(TimestepEncoding.EXPO);
	}

	/**
	 * Asserts that one training step changes the embeddings' weights by the finite differences of
	 * {@code dot(output, g)}. The first weight of the timestep embedding is large, so it is represented
	 * by the bias beside it, which only receives a gradient that passed through all that follows.
	 *
	 * @param config  the transformer
	 * @param epsilon the step of the finite differences
	 */
	private void assertEmbeddingGradients(DiffusionTransformerConfig config, double epsilon) {
		Map<String, PackedCollection> weights = new DiffusionTransformerWeightFixture().weights(config);
		weights.values().forEach(weight ->
				a(p(weight.each()), cp(weight.each()).multiply(WEIGHT_FACTOR)).get().run());

		List<String> names = new ArrayList<>(List.of("to_timestep_embed.0.bias",
				"to_timestep_embed.2.weight", "to_timestep_embed.2.bias"));
		if (config.getGlobalCondDim() > 0) {
			names.addAll(List.of("to_global_embed.0.weight", "to_global_embed.2.weight"));
		}

		Random random = new Random(31);
		PackedCollection x = new PackedCollection(shape(1, CHANNELS, LENGTH)).randnFill(random);
		PackedCollection g = new PackedCollection(shape(1, CHANNELS, LENGTH)).randnFill(random);
		List<PackedCollection> auxiliary = new ArrayList<>();
		auxiliary.add(new PackedCollection(shape(1, 1)).fill(0.37));
		if (config.getGlobalCondDim() > 0) {
			auxiliary.add(new PackedCollection(shape(1, GLOBAL_DIM)).randnFill(random));
		}
		PackedCollection[] conditions = auxiliary.toArray(PackedCollection[]::new);

		DiffusionTransformer transformer = new DiffusionTransformer(config, new StateDictionary(weights));
		Model model = transformer.getModel();
		model.setParameterUpdate(ParameterUpdate.scaled(c(1.0)));

		try (CompiledModel compiled = model.compile(true)) {
			DoubleSupplier loss = outputObjective(compiled, g, x, conditions);

			Map<String, double[]> estimates = new LinkedHashMap<>();
			Map<String, double[]> before = new LinkedHashMap<>();
			for (String name : names) {
				PackedCollection weight = weights.get("model.model." + name);
				estimates.put(name, extrapolatedDifferences(weight, epsilon, loss));
				before.put(name, weight.toArray());
			}

			compiled.forward(x, conditions);
			compiled.backward(g);

			estimates.forEach((name, estimate) -> {
				double[] initial = before.get(name);
				double[] step = weights.get("model.model." + name).toArray();
				Arrays.setAll(step, i -> initial[i] - step[i]);
				assertGradientMatches(name, estimate, step, TOLERANCE, MINIMUM);
			});
		}
	}
}
