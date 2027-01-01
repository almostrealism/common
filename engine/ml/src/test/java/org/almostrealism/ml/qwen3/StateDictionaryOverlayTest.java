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
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Checks {@link StateDictionary#overlay(StateDictionary)}: a model built from a checkpoint with
 * some named tensors replaced by merged low-rank adapter tensors {@code W + B A}.
 *
 * <p>The adapters are merged on the device through the Producer graph. With {@code B} all zeros
 * the merged tensors equal the base ones, so the overlaid model must give the base model's
 * logits; with a non-zero {@code B} exactly the overlaid tensors change, by {@code B A}, and the
 * logits with them. In every case the overlay holds the base dictionary's own tensors under every
 * other name, so nothing of the base is copied, and the base is left as it was.</p>
 */
public class StateDictionaryOverlayTest extends TestSuiteBase {

	/** Rank of the synthetic adapters. */
	private static final int RANK = 2;

	/** Token whose logits are compared. */
	private static final int TOKEN = 17;

	/** The tensors the adapters are merged into: the query and value projections of the last layer. */
	private static final List<String> ADAPTED = List.of(
			"model.layers.1.self_attn.q_proj.weight", "model.layers.1.self_attn.v_proj.weight");

	/**
	 * A small dense configuration with grouped-query attention, as the model file tests use.
	 *
	 * @return the configuration
	 */
	private static Qwen3Config config() {
		return new Qwen3Config(64, 96, 2, 4, 2, 100, 16, true, 1000000.0);
	}

	/** Adapters whose {@code B} is zero leave the merged tensors, and so the logits, as the base's. */
	@Test(timeout = 600000)
	public void zeroDeltaGivesBaseLogits() {
		StateDictionary base = Qwen3InferenceProfileTest.createRandomWeights(config(), 7L, false);
		StateDictionary adapters = merged(base, 0.0);
		try {
			double[] expected = logits(base);
			double[] actual = logits(base.overlay(adapters));
			Assert.assertEquals(expected.length, actual.length);
			for (int i = 0; i < expected.length; i++) {
				Assert.assertEquals("logit " + i, expected[i], actual[i], 1e-5);
			}
		} finally {
			adapters.destroy();
			base.destroy();
		}
	}

	/**
	 * Adapters with a non-zero {@code B} change exactly the overlaid tensors, each by {@code B A},
	 * and so the logits; every other name of the overlay is the base's own tensor, and the base
	 * still gives its own logits afterwards.
	 */
	@Test(timeout = 600000)
	public void nonZeroDeltaChangesOnlyOverlaidLayers() {
		StateDictionary base = Qwen3InferenceProfileTest.createRandomWeights(config(), 7L, false);
		Map<String, double[]> before = new HashMap<>();
		ADAPTED.forEach(key -> before.put(key, base.get(key).toArray()));
		double[] baseLogits = logits(base);

		StateDictionary adapters = merged(base, 0.5);
		try {
			StateDictionary overlay = base.overlay(adapters);
			Assert.assertEquals(base.keySet(), overlay.keySet());
			for (String key : base.keySet()) {
				if (ADAPTED.contains(key)) {
					Assert.assertSame(adapters.get(key), overlay.get(key));
					Assert.assertArrayEquals(key, before.get(key), base.get(key).toArray(), 0.0);
					assertDifferenceIsDelta(key, before.get(key), overlay.get(key).toArray(), adapters, 0.5);
				} else {
					Assert.assertSame(key, base.get(key), overlay.get(key));
				}
			}

			double[] overlaid = logits(overlay);
			double largest = 0.0;
			for (int i = 0; i < overlaid.length; i++) {
				largest = Math.max(largest, Math.abs(overlaid[i] - baseLogits[i]));
			}

			Assert.assertTrue("the adapters changed no logit", largest > 1e-4);
			Assert.assertArrayEquals(baseLogits, logits(base), 1e-6);
		} finally {
			adapters.destroy();
			base.destroy();
		}
	}

	/**
	 * The overlay copies no tensor of the base: it holds the base's own instances, and destroying
	 * it releases nothing, so the base keeps every tensor and its values.
	 */
	@Test(timeout = 120000)
	public void baseTensorsAreNotCopied() {
		StateDictionary base = Qwen3InferenceProfileTest.createRandomWeights(config(), 7L, false);
		StateDictionary adapters = merged(base, 0.5);
		try {
			String untouched = "model.layers.0.self_attn.q_proj.weight";
			double[] values = base.get(untouched).toArray();
			Map<String, PackedCollection> held = base.getAllWeights();

			StateDictionary overlay = base.overlay(adapters);
			for (String key : base.keySet()) {
				if (!ADAPTED.contains(key)) Assert.assertSame(key, held.get(key), overlay.get(key));
			}

			overlay.destroy();
			Assert.assertEquals(held, base.getAllWeights());
			Assert.assertArrayEquals(values, base.get(untouched).toArray(), 0.0);
		} finally {
			adapters.destroy();
			base.destroy();
		}
	}

	/** A replacement for a name the base lacks, or of another shape, is refused. */
	@Test(timeout = 60000)
	public void misnamedOrMisshapenReplacementIsRefused() {
		StateDictionary base = Qwen3InferenceProfileTest.createRandomWeights(config(), 7L, false);
		try {
			assertRefused(base, "model.layers.9.self_attn.q_proj.weight", new PackedCollection(shape(64, 64)),
					"No weight named 'model.layers.9.self_attn.q_proj.weight'");
			assertRefused(base, ADAPTED.get(0), new PackedCollection(shape(32, 64)),
					"Cannot replace " + ADAPTED.get(0));
		} finally {
			base.destroy();
		}
	}

	/**
	 * An overlay of a group's members holds the base's tensors, with their values, for every
	 * member it does not replace, and stacks the group with the replacement in its member's place.
	 */
	@Test(timeout = 120000)
	public void overlayStacksTheReplacementInItsMembersPlace() {
		Map<String, PackedCollection> experts = new HashMap<>();
		for (int i = 0; i < 3; i++) {
			experts.put("experts." + i + ".w", c(shape(2, 3), i * 10.0, i * 10.0 + 1, i * 10.0 + 2,
					i * 10.0 + 3, i * 10.0 + 4, i * 10.0 + 5).evaluate());
		}

		StateDictionary base = new StateDictionary(experts);
		PackedCollection replacement = c(shape(2, 3), -1.0, -2.0, -3.0, -4.0, -5.0, -6.0).evaluate();
		Map<String, PackedCollection> replaced = new HashMap<>();
		replaced.put("experts.1.w", replacement);
		try (StateDictionary replacements = new StateDictionary(replaced)) {
			StateDictionary overlay = base.overlay(replacements);

			Assert.assertSame(base.get("experts.0.w"), overlay.get("experts.0.w"));
			Assert.assertSame(base.get("experts.2.w"), overlay.get("experts.2.w"));
			Assert.assertSame(replacement, overlay.get("experts.1.w"));
			Assert.assertArrayEquals(new double[] { 20, 21, 22, 23, 24, 25 },
					overlay.get("experts.2.w").toArray(), 0.0);

			double[] stacked = overlay.group("experts").stacked("w").evaluate().toArray();
			Assert.assertArrayEquals(new double[] {
					0, 1, 2, 3, 4, 5, -1, -2, -3, -4, -5, -6, 20, 21, 22, 23, 24, 25 }, stacked, 0.0);
		} finally {
			base.destroy();
		}
	}

	/**
	 * {@link StateDictionary#extend} holds the base's own tensors and the added ones by name, puts an
	 * addition in the group its name places it in, refuses a name the base has, and releases nothing
	 * of either when destroyed.
	 */
	@Test(timeout = 60000)
	public void extensionAddsTensorsBesideTheBases() {
		PackedCollection weight = new PackedCollection(shape(2, 3));
		PackedCollection state = new PackedCollection(shape(3));
		try (StateDictionary base = new StateDictionary(new HashMap<>(Map.of("layers.0.w", weight)));
			 StateDictionary additions = new StateDictionary(new HashMap<>(Map.of("layers.0.state", state)))) {
			StateDictionary extended = base.extend(additions);
			Assert.assertEquals(2, extended.size());
			Assert.assertSame(weight, extended.group("layers.0").get("w"));
			Assert.assertSame(state, extended.group("layers.0").get("state"));
			Assert.assertFalse("the base was modified", base.containsKey("layers.0.state"));

			try {
				extended.extend(additions);
				Assert.fail("An addition was accepted under a name already in use");
			} catch (IllegalArgumentException expected) {
				Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("layers.0.state"));
			}

			extended.destroy();
			Assert.assertFalse("the base's tensor was released", weight.isDestroyed());
			Assert.assertFalse("the added tensor was released", state.isDestroyed());
		}
	}

	/**
	 * Asserts that overlaying one replacement on a base is refused with a message containing the
	 * given text.
	 *
	 * @param base        the base dictionary
	 * @param key         the replacement's name
	 * @param replacement the replacement, released by this method
	 * @param reason      text the refusal's message must contain
	 */
	private static void assertRefused(StateDictionary base, String key, PackedCollection replacement,
									  String reason) {
		try (StateDictionary replacements = new StateDictionary(Map.of(key, replacement))) {
			base.overlay(replacements);
			Assert.fail("The replacement " + key + " was accepted");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains(reason));
		}
	}

	/**
	 * Merges a low-rank adapter into each of {@link #ADAPTED}: {@code W + B A}, where {@code A} is
	 * random {@code [RANK, in]} and {@code B} is {@code [out, RANK]} filled with {@code scale}
	 * times random values. The merge is one Producer graph per tensor, evaluated on the device.
	 * Each tensor's {@code A} and {@code B} are kept in {@link #adapterFactors}, so the delta can
	 * be checked, until {@link #releaseFactors()}.
	 *
	 * @param base  the base dictionary
	 * @param scale the scale of {@code B}; zero for a zero delta
	 * @return the merged tensors, by the names of the tensors they replace
	 */
	private StateDictionary merged(StateDictionary base, double scale) {
		Random random = new Random(11);
		Map<String, PackedCollection> merged = new HashMap<>();
		for (String key : ADAPTED) {
			PackedCollection w = base.get(key);
			int out = w.getShape().length(0);
			int in = w.getShape().length(1);
			PackedCollection a = rand(shape(RANK, in), random).subtract(c(0.5)).evaluate();
			PackedCollection b = rand(shape(out, RANK), random).subtract(c(0.5)).multiply(c(scale)).evaluate();
			merged.put(key, cp(w).add(matmul(cp(b), cp(a))).evaluate());
			adapterFactors.put(key, new PackedCollection[] { a, b });
		}

		return new StateDictionary(merged);
	}

	/** The {@code A} and {@code B} factors of the adapters merged by this test, by tensor name. */
	private final Map<String, PackedCollection[]> adapterFactors = new HashMap<>();

	/** Releases the adapters' factors after each test. */
	@After
	public void releaseFactors() {
		adapterFactors.values().forEach(factors -> List.of(factors).forEach(PackedCollection::destroy));
		adapterFactors.clear();
	}

	/**
	 * Asserts that a merged tensor differs from the base tensor by exactly its adapter's
	 * {@code B A}, computed on the device.
	 *
	 * @param key      the tensor's name
	 * @param base     the base tensor's values
	 * @param merged   the merged tensor's values
	 * @param adapters the merged dictionary, whose factors are in {@link #adapterFactors}
	 * @param scale    the scale {@code B} was made with
	 */
	private void assertDifferenceIsDelta(String key, double[] base, double[] merged,
										 StateDictionary adapters, double scale) {
		PackedCollection[] factors = adapterFactors.get(key);
		double[] delta = matmul(cp(factors[1]), cp(factors[0])).evaluate().toArray();
		double largest = 0.0;
		for (int i = 0; i < base.length; i++) {
			Assert.assertEquals(key + "[" + i + "]", base[i] + delta[i], merged[i], 1e-5);
			largest = Math.max(largest, Math.abs(delta[i]));
		}

		Assert.assertTrue(key + " has no delta at scale " + scale + " in " + adapters.size() + " tensors",
				largest > 0.0);
	}

	/**
	 * Builds a model from weights and returns its logits for {@link #TOKEN} at the first position.
	 *
	 * @param weights the model's weights
	 * @return the logits
	 */
	private double[] logits(StateDictionary weights) {
		Qwen3Config config = config();
		Qwen3 model = new Qwen3(config, weights, Qwen3Tokenizer.createTestTokenizer());
		try {
			a(cp(model.getPosition()), c(0.0)).get().run();
			PackedCollection input = new PackedCollection(shape(1, config.dim));
			a(cp(input), cp(weights.get("model.embed_tokens.weight")
					.range(shape(config.dim), TOKEN * config.dim))).get().run();
			return model.getCompiledModel().forward(input).toArray();
		} finally {
			model.destroy();
		}
	}
}
