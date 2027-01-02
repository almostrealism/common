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
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * Pins how a {@link CausalLanguageModelConfig} creates and checks the weights of a
 * {@link CausalLanguageModel}: the weights drawn for a seed, the rejection of a missing or wrongly
 * shaped weight with a message naming the key (and both shapes), and the output of a model over
 * those weights on a fixed input. The expected values were recorded before weight creation and
 * validation moved to {@link TransformerConfig}.
 */
public class CausalLanguageModelWeightLoadingTest extends TestSuiteBase {

	/** Summary of every created weight, concatenated in key order; see {@link OutputSummary}. */
	private static final double[] EXPECTED_WEIGHTS = {
			48.95472268827962, 50.45296204972424, 1.0, -0.01869305409491062, -0.008986951783299446,
			0.5036230161423959
	};

	/** Summary of the model output on the fixed input; see {@link OutputSummary}. */
	private static final double[] EXPECTED_OUTPUT = {
			-887.8957262039185, 3080.8532589858323, -3.432997941970825, -3.5434749126434326, -3.397897958755493,
			-445.70927339098404
	};

	/** Rotary embedding base of the weights. */
	private static final double ROPE_BASE = 10000.0;

	/**
	 * The small configuration under test.
	 *
	 * @return the configuration
	 */
	private CausalLanguageModelConfig config() {
		return new CausalLanguageModelConfig(32, 8, 16, 2, 1, 32);
	}

	/**
	 * Concatenates every weight of a dictionary, in key order, into one collection.
	 *
	 * @param weights the dictionary
	 * @return the values of every weight
	 */
	private PackedCollection concatenated(StateDictionary weights) {
		Map<String, PackedCollection> sorted = new TreeMap<>(weights.getAllWeights());
		Producer[] flat = sorted.values().stream()
				.map(w -> cp(w).reshape(w.getShape().getTotalSize()))
				.toArray(Producer[]::new);
		return concat(0, flat).evaluate();
	}

	/** The weights created for a seed are what they were before the change. */
	@Test(timeout = 60000)
	public void createdWeightsAreUnchanged() {
		StateDictionary weights = config().createWeights(ROPE_BASE, new Random(5));
		assertEquals(config().getWeightShapes().keySet(), weights.keySet());
		new OutputSummary(concatenated(weights)).assertMatches(EXPECTED_WEIGHTS);
	}

	/** Exactly the normalization scales are created as ones, in every block and at the output. */
	@Test(timeout = 60000)
	public void onlyNormalizationScalesAreOnes() {
		CausalLanguageModelConfig config = new CausalLanguageModelConfig(32, 8, 16, 2, 2, 32);
		Set<String> ones = config.createWeights(ROPE_BASE, new Random(5)).getAllWeights().entrySet().stream()
				.filter(entry -> Arrays.stream(entry.getValue().toArray()).allMatch(v -> v == 1.0))
				.map(Map.Entry::getKey).collect(Collectors.toSet());
		assertEquals(Set.of(CausalLanguageModel.FINAL_NORM_KEY,
				config.layerKey(0, "attention_norm"), config.layerKey(0, "ffn_norm"),
				config.layerKey(1, "attention_norm"), config.layerKey(1, "ffn_norm")), ones);
	}

	/** The output of a model over the created weights, on a fixed input, is what it was before the change. */
	@Test(timeout = 240000)
	public void outputIsUnchanged() {
		CausalLanguageModelConfig config = config();
		CausalLanguageModel model = new CausalLanguageModel(config, config.createWeights(ROPE_BASE, new Random(5)));
		CompiledModel compiled = model.compile(false);
		try {
			PackedCollection ids = integers(0, config.seqLen).multiply(3).add(1)
					.mod(config.vocabSize).reshape(config.getInputShape()).evaluate();
			new OutputSummary(compiled.forward(ids)).assertMatches(EXPECTED_OUTPUT);
		} finally {
			compiled.destroy();
		}
	}

	/** A dictionary lacking a weight of the configuration is rejected by the weight's name. */
	@Test(timeout = 60000)
	public void missingWeightIsRejected() {
		Map<String, PackedCollection> weights = new HashMap<>(config().createWeights(ROPE_BASE, new Random(5)).getAllWeights());
		weights.remove(CausalLanguageModel.FINAL_NORM_KEY);
		try {
			config().requireWeights(new StateDictionary(weights));
			throw new AssertionError("a missing weight must be rejected");
		} catch (IllegalArgumentException e) {
			assertTrue(e.getMessage(), e.getMessage().contains(CausalLanguageModel.FINAL_NORM_KEY));
		}
	}

	/** A weight of the wrong shape is rejected with a message naming its key and both shapes. */
	@Test(timeout = 60000)
	public void wrongShapeIsRejectedNamingBothShapes() {
		CausalLanguageModelConfig config = config();
		Map<String, PackedCollection> weights = new HashMap<>(config.createWeights(ROPE_BASE, new Random(5)).getAllWeights());
		String key = config.layerKey(0, "wo");
		TraversalPolicy wrong = new TraversalPolicy(config.dim, config.dim + 1);
		weights.put(key, new PackedCollection(wrong));
		try {
			config.requireWeights(new StateDictionary(weights));
			throw new AssertionError("a weight of the wrong shape must be rejected");
		} catch (IllegalArgumentException e) {
			String message = e.getMessage();
			assertTrue(message, message.contains(key));
			assertTrue(message, message.contains(wrong.toString()));
			assertTrue(message, message.contains(new TraversalPolicy(config.dim, config.dim).toString()));
		}
	}
}
