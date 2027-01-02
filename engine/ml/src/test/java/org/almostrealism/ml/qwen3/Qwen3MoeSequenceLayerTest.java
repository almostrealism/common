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

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.mem.MemoryRegionList;
import org.almostrealism.layers.AdapterConfig;
import org.almostrealism.layers.LoRALinear;
import org.almostrealism.layers.ParameterUpdate;
import org.almostrealism.layers.ProjectionFactory;
import org.almostrealism.layers.SequenceTopKRoutingBlock;
import org.almostrealism.ml.RotationFeatures;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.ml.TransformerBlockFeatures;
import org.almostrealism.model.Block;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.MemoryPeakSampler;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Checks the sequence-mode mixture-of-experts decoder layer,
 * {@link TransformerBlockFeatures#sequenceMixtureDecoderLayer}, on synthetic weights:
 *
 * <ul>
 *   <li>run over a whole sequence at once, it gives at every position what the one-token layer
 *       ({@code transformer_qk_norm_mixture} of {@code /pdsl/transformer.pdsl}, the layer
 *       {@code /pdsl/qwen3_moe.pdsl} stacks) gives at that position after the positions before it
 *       have filled its caches;</li>
 *   <li>every row is routed to its own experts, with the gates a top-k router gives that row
 *       alone;</li>
 *   <li>with low-rank adapters on the query, key, value and output projections and every checkpoint
 *       weight frozen, the backward pass delivers gradients to the adapter matrices alone, and they
 *       agree with central finite differences;</li>
 *   <li>the forward and backward passes of a 300-row sequence complete, and their peak memory is
 *       recorded.</li>
 * </ul>
 *
 * <p>The attention here is wider than the residual stream ({@value #HEADS} heads of
 * {@value #HEAD_SIZE} against a stream of {@value #DIM}) and has fewer key/value heads than query
 * heads, as the Qwen3 mixture-of-experts decoders do.</p>
 */
public class Qwen3MoeSequenceLayerTest extends TestSuiteBase implements TransformerBlockFeatures {

	/** Width of the residual stream. */
	private static final int DIM = 16;

	/** Number of query heads. */
	private static final int HEADS = 4;

	/** Number of key/value heads. */
	private static final int KV_HEADS = 2;

	/** Width of each head; the attention is {@code HEADS * HEAD_SIZE} wide. */
	private static final int HEAD_SIZE = 6;

	/** Width of each expert's hidden layer. */
	private static final int HIDDEN = 12;

	/** Number of experts. */
	private static final int EXPERTS = 4;

	/** Base of the rotary embedding's frequencies. */
	private static final double ROPE_THETA = 10000.0;

	/** Epsilon of every RMSNorm. */
	private static final double EPSILON = 1e-6;

	/** Number of positions of the sequences compared with the one-token layer. */
	private static final int POSITIONS = 6;

	/** Number of rows of the sequence whose peak memory is recorded. */
	private static final int LONG_ROWS = 300;

	/** Agreement required between the sequence layer and the one-token layer. */
	private static final double TOLERANCE = 1e-4;

	/** Rank of the adapters. */
	private static final int RANK = 2;

	/** Adapter scaling numerator; each adapter's output is scaled by {@code ALPHA / RANK}. */
	private static final double ALPHA = 4.0;

	/** Step of the central finite differences. */
	private static final double STEP = 1e-3;

	/** Relative agreement required between a finite difference and the analytic derivative. */
	private static final double GRADIENT_TOLERANCE = 1e-2;

	/** Number of random directions checked for each adapter matrix. */
	private static final int DIRECTIONS = 2;

	/** Deterministic random source of the weights and data. */
	private final Random random = new Random(31);

	/**
	 * With two of four experts and gates renormalized over the chosen two, the sequence layer equals
	 * the one-token layer position by position.
	 */
	@Test(timeout = 20 * 60000)
	public void sequenceMatchesOneTokenDecoderRenormalized() {
		assertSequenceMatchesOneToken(2, true);
	}

	/**
	 * With two of four experts and gates taken from the softmax over all four, the sequence layer
	 * equals the one-token layer position by position.
	 */
	@Test(timeout = 20 * 60000)
	public void sequenceMatchesOneTokenDecoderFullSoftmax() {
		assertSequenceMatchesOneToken(2, false);
	}

	/**
	 * Every row of a sequence is routed to its own experts: the gates recorded by the sequence
	 * routing stage are, row by row, those of a top-k router computed on the host for that row
	 * alone, and the rows of the test input do not all choose the same experts.
	 */
	@Test(timeout = 5 * 60000)
	public void everyRowIsRoutedToItsOwnExperts() {
		int k = 2;
		PackedCollection router = gaussian(1.0, EXPERTS, DIM);
		PackedCollection input = gaussian(1.0, 1, POSITIONS, DIM);
		SequenceTopKRoutingBlock routing =
				sequenceTopKRouting(shape(1, POSITIONS, DIM), router, null, k, false);

		Model model = new Model(shape(1, POSITIONS, DIM));
		model.add(routing);
		CompiledModel compiled = model.compile(false);
		double[] passed = compiled.forward(input).toArray(0, POSITIONS * DIM);
		Assert.assertArrayEquals("the routing stage passes its input on", input.toArray(0, POSITIONS * DIM),
				passed, 0.0);

		double[] gates = routing.getGates().toArray(0, EXPERTS * POSITIONS);
		double[] w = router.toArray(0, EXPERTS * DIM);
		double[] x = input.toArray(0, POSITIONS * DIM);
		List<Integer> firstChoices = new ArrayList<>();
		for (int r = 0; r < POSITIONS; r++) {
			double[] scores = new double[EXPERTS];
			for (int e = 0; e < EXPERTS; e++) {
				for (int i = 0; i < DIM; i++) scores[e] += w[e * DIM + i] * x[r * DIM + i];
			}

			double[] expected = hostGates(scores, k, false);
			int best = 0;
			for (int e = 0; e < EXPERTS; e++) {
				Assert.assertEquals("gate of expert " + e + " for row " + r, expected[e],
						gates[e * POSITIONS + r], TOLERANCE);
				if (scores[e] > scores[best]) best = e;
			}
			firstChoices.add(best);
		}

		Assert.assertTrue("the rows must not all choose the same expert for the test to mean anything",
				firstChoices.stream().distinct().count() > 1);
		compiled.destroy();
		router.destroy();
		input.destroy();
	}

	/**
	 * With low-rank adapters on the query, key, value and output projections and every weight of the
	 * checkpoint frozen, the backward pass produces gradients for the eight adapter matrices and
	 * nothing else, and each agrees with central finite differences of the loss {@code Σ g ⊙ y}.
	 *
	 * <p>Each position is routed to one expert with its gate renormalized over that one, so every
	 * gate is exactly one whatever the hidden state: treating the gates as constants, as the layer
	 * does, then omits nothing, and the layer's derivative is the derivative of the function the
	 * finite differences measure. The router is random, so the positions are routed to different
	 * experts and the gradient passes through every expert that some position chose. With more than
	 * one expert per position the gates vary with the hidden state and the layer deliberately leaves
	 * that dependence out of its gradient, which finite differences of the full function would
	 * include.</p>
	 */
	@Test(timeout = 30 * 60000)
	public void adapterGradientsMatchFiniteDifferences() {
		StateDictionary weights = layerWeights();

		List<LoRALinear> adapters = new ArrayList<>();
		ProjectionFactory projections = ProjectionFactory.lora(new AdapterConfig().rank(RANK).alpha(ALPHA)
				.targets(AdapterConfig.TargetLayer.SELF_ATTENTION_QKV,
						AdapterConfig.TargetLayer.SELF_ATTENTION_OUT), adapters);

		Map<MemoryData, PackedCollection> captured = new IdentityHashMap<>();
		TraversalPolicy shape = shape(1, POSITIONS, DIM);
		Model model = new Model(shape, capture(captured));
		weights.keySet().forEach(key -> model.freeze(List.of(weights.get(key))));
		model.add(sequenceMixtureDecoderLayer(POSITIONS, HEADS, KV_HEADS, HEAD_SIZE, 1, true,
				EPSILON, ROPE_THETA, weights, projections));
		Assert.assertEquals("one adapter for each of the four projections", 4, adapters.size());

		List<PackedCollection> matrices = new ArrayList<>();
		for (LoRALinear adapter : adapters) {
			matrices.add(fill(adapter.getLoraA(), 0.3));
			matrices.add(fill(adapter.getLoraB(), 0.3));
		}

		CompiledModel compiled = model.compile(true, true);
		PackedCollection input = gaussian(1.0, 1, POSITIONS, DIM);
		PackedCollection gradient = gaussian(1.0, 1, POSITIONS, DIM);
		compiled.forward(input);
		compiled.backward(gradient);

		Assert.assertEquals("gradients reach the adapter matrices and nothing else",
				matrices.size(), captured.size());
		double[] g = gradient.toArray(0, POSITIONS * DIM);
		for (int m = 0; m < matrices.size(); m++) {
			PackedCollection matrix = matrices.get(m);
			PackedCollection analytic = captured.get(matrix.getRootDelegate());
			Assert.assertNotNull("adapter matrix " + m + " received no gradient", analytic);
			assertMatchesFiniteDifferences("adapter matrix " + m, compiled, input, matrix, g, analytic);
		}

		compiled.destroy();
		input.destroy();
		gradient.destroy();
		weights.destroy();
	}

	/**
	 * The forward and backward passes of a {@value #LONG_ROWS}-row sequence through the layer with
	 * adapters on its attention complete with finite results. Their peak memory is recorded as the
	 * growth of the tracked memory of the hardware's memory providers over its value before the model
	 * was compiled, sampled every {@link MemoryPeakSampler#TICK_MILLIS} ms while the model is
	 * compiled and run (a lower bound on the true peak, since a spike between samples can be missed).
	 */
	@Test(timeout = 40 * 60000)
	public void peakMemoryForLongSequence() {
		if (skipLongTests) return;

		StateDictionary weights = layerWeights();

		List<LoRALinear> adapters = new ArrayList<>();
		ProjectionFactory projections = ProjectionFactory.lora(new AdapterConfig().rank(RANK).alpha(ALPHA)
				.targets(AdapterConfig.TargetLayer.SELF_ATTENTION_QKV,
						AdapterConfig.TargetLayer.SELF_ATTENTION_OUT), adapters);
		Map<MemoryData, PackedCollection> captured = new IdentityHashMap<>();
		Model model = new Model(shape(1, LONG_ROWS, DIM), capture(captured));
		weights.keySet().forEach(key -> model.freeze(List.of(weights.get(key))));
		model.add(sequenceMixtureDecoderLayer(LONG_ROWS, HEADS, KV_HEADS, HEAD_SIZE, 2, true,
				EPSILON, ROPE_THETA, weights, projections));
		adapters.forEach(adapter -> fill(adapter.getLoraB(), 0.3));

		PackedCollection input = gaussian(1.0, 1, LONG_ROWS, DIM);
		PackedCollection gradient = gaussian(1.0, 1, LONG_ROWS, DIM);
		CompiledModel compiled;
		double[] output;
		long peakGrowth;
		long start = System.nanoTime();
		try (MemoryPeakSampler sampler = new MemoryPeakSampler().start()) {
			long before = sampler.trackedBytes();
			compiled = model.compile(true, true);
			output = compiled.forward(input).toArray(0, LONG_ROWS * DIM);
			compiled.backward(gradient);
			sampler.sampleTracked();
			peakGrowth = sampler.getPeakTracked() - before;
		}

		long millis = (System.nanoTime() - start) / 1000000;
		log("rows=" + LONG_ROWS + " peakTrackedGrowthBytes=" + peakGrowth + " peakTrackedGrowthMB="
				+ (peakGrowth / MemoryPeakSampler.MB) + " compileForwardBackwardMillis=" + millis);

		for (int i = 0; i < output.length; i++) {
			Assert.assertTrue("output " + i + " is not finite", Double.isFinite(output[i]));
		}
		Assert.assertEquals("gradients reach the adapter matrices and nothing else",
				2 * adapters.size(), captured.size());
		captured.values().forEach(c -> {
			double[] values = c.toArray(0, c.getShape().getTotalSize());
			for (double v : values) Assert.assertTrue("an adapter gradient is not finite", Double.isFinite(v));
		});

		compiled.destroy();
		input.destroy();
		gradient.destroy();
		weights.destroy();
	}

	/**
	 * Runs the same weights through the sequence layer and, one position at a time, through the
	 * one-token layer, and requires the two to agree at every position.
	 *
	 * @param k           how many experts each position is routed to
	 * @param renormalize whether the gates are normalized over the chosen experts only
	 */
	private void assertSequenceMatchesOneToken(int k, boolean renormalize) {
		StateDictionary weights = layerWeights();
		PackedCollection input = gaussian(1.0, 1, POSITIONS, DIM);

		Model sequence = new Model(shape(1, POSITIONS, DIM));
		sequence.add(sequenceMixtureDecoderLayer(POSITIONS, HEADS, KV_HEADS, HEAD_SIZE, k, renormalize,
				EPSILON, ROPE_THETA, weights, ProjectionFactory.dense()));
		CompiledModel compiledSequence = sequence.compile(false);
		double[] actual = compiledSequence.forward(input).toArray(0, POSITIONS * DIM);

		PackedCollection position = new PackedCollection(1);
		Model oneToken = new Model(shape(1, DIM));
		oneToken.add(oneTokenLayer(weights, k, renormalize, position));
		CompiledModel compiledOneToken = oneToken.compile(false);

		for (int p = 0; p < POSITIONS; p++) {
			position.fill(p);
			double[] expected = compiledOneToken.forward(input.range(shape(1, DIM), p * DIM))
					.toArray(0, DIM);
			for (int i = 0; i < DIM; i++) {
				Assert.assertEquals("element " + i + " at position " + p, expected[i],
						actual[p * DIM + i], TOLERANCE);
			}
		}

		compiledSequence.destroy();
		compiledOneToken.destroy();
		position.destroy();
		input.destroy();
		weights.destroy();
	}

	/**
	 * Builds the one-token mixture-of-experts layer {@code /pdsl/qwen3_moe.pdsl} stacks, bound as
	 * that model file binds it: the rotary table from {@code rope_freqs} and caches of its own.
	 *
	 * @param weights     the layer's weights
	 * @param k           how many experts each position is routed to
	 * @param renormalize whether the gates are normalized over the chosen experts only
	 * @param position    the collection holding the current position
	 * @return the layer
	 */
	private Block oneTokenLayer(StateDictionary weights, int k, boolean renormalize,
								 PackedCollection position) {
		int width = HEADS * HEAD_SIZE;
		Map<String, Object> args = new HashMap<>();
		args.put("heads", HEADS);
		args.put("kv_heads", KV_HEADS);
		args.put("head_size", HEAD_SIZE);
		args.put("rms_att_weight", weights.get("input_layernorm.weight"));
		args.put("wq", weights.get("self_attn.q_proj.weight"));
		args.put("wk", weights.get("self_attn.k_proj.weight"));
		args.put("wv", weights.get("self_attn.v_proj.weight"));
		args.put("wo", weights.get("self_attn.o_proj.weight"));
		args.put("qk_norm_q", weights.get("self_attn.q_norm.weight"));
		args.put("qk_norm_k", weights.get("self_attn.k_norm.weight"));
		args.put("freq_cis", RotationFeatures.computeRopeFreqs(ROPE_THETA, HEAD_SIZE, POSITIONS));
		args.put("position", p(position));
		args.put("rms_ffn_weight", weights.get("post_attention_layernorm.weight"));
		args.put("router", weights.get("mlp.gate.weight"));
		args.put("experts", weights.group("mlp.experts"));
		args.put("k", k);
		args.put("renormalize", renormalize);
		args.put("epsilon", EPSILON);
		args.put("key_cache", new PackedCollection(shape(POSITIONS, width)));
		args.put("value_cache", new PackedCollection(shape(POSITIONS, width)));

		PdslLoader loader = new PdslLoader();
		return loader.buildLayer(loader.parseResource(TRANSFORMER_ASSET), "transformer_qk_norm_mixture",
				shape(1, DIM), args);
	}

	/**
	 * Creates the weights of one decoder layer under the names {@code /pdsl/qwen3_moe.pdsl} reads,
	 * with projections scaled by the inverse square root of their input width and norm weights near
	 * one.
	 *
	 * @return the layer's weights
	 */
	private StateDictionary layerWeights() {
		int width = HEADS * HEAD_SIZE;
		Map<String, PackedCollection> weights = new HashMap<>();
		weights.put("input_layernorm.weight", norm(DIM));
		weights.put("self_attn.q_proj.weight", gaussian(1.0 / Math.sqrt(DIM), width, DIM));
		weights.put("self_attn.k_proj.weight", gaussian(1.0 / Math.sqrt(DIM), KV_HEADS * HEAD_SIZE, DIM));
		weights.put("self_attn.v_proj.weight", gaussian(1.0 / Math.sqrt(DIM), KV_HEADS * HEAD_SIZE, DIM));
		weights.put("self_attn.o_proj.weight", gaussian(1.0 / Math.sqrt(width), DIM, width));
		weights.put("self_attn.q_norm.weight", norm(HEAD_SIZE));
		weights.put("self_attn.k_norm.weight", norm(HEAD_SIZE));
		weights.put("post_attention_layernorm.weight", norm(DIM));
		weights.put("mlp.gate.weight", gaussian(1.0, EXPERTS, DIM));
		for (int e = 0; e < EXPERTS; e++) {
			String prefix = "mlp.experts." + e + ".";
			weights.put(prefix + "gate_proj.weight", gaussian(1.0 / Math.sqrt(DIM), HIDDEN, DIM));
			weights.put(prefix + "up_proj.weight", gaussian(1.0 / Math.sqrt(DIM), HIDDEN, DIM));
			weights.put(prefix + "down_proj.weight", gaussian(1.0 / Math.sqrt(HIDDEN), DIM, HIDDEN));
		}
		return new StateDictionary(weights);
	}

	/**
	 * The gates a top-k router gives one row, computed on the host: the softmax probability of each
	 * chosen expert's score, over every expert or, when {@code renormalize} is set, over the chosen
	 * ones; zero for the others. Ties go to the lower position.
	 *
	 * @param scores      the row's score for each expert
	 * @param k           how many experts are chosen
	 * @param renormalize whether the softmax is over the chosen experts only
	 * @return the gate of each expert
	 */
	private double[] hostGates(double[] scores, int k, boolean renormalize) {
		boolean[] chosen = new boolean[scores.length];
		for (int j = 0; j < k; j++) {
			int best = -1;
			for (int e = 0; e < scores.length; e++) {
				if (!chosen[e] && (best < 0 || scores[e] > scores[best])) best = e;
			}
			chosen[best] = true;
		}

		double highest = Double.NEGATIVE_INFINITY;
		for (double s : scores) highest = Math.max(highest, s);
		double total = 0.0;
		for (int e = 0; e < scores.length; e++) {
			if (chosen[e] || !renormalize) total += Math.exp(scores[e] - highest);
		}

		double[] gates = new double[scores.length];
		for (int e = 0; e < scores.length; e++) {
			gates[e] = chosen[e] ? Math.exp(scores[e] - highest) / total : 0.0;
		}
		return gates;
	}

	/**
	 * Returns a parameter update that leaves the weights unchanged and stores each gradient it is
	 * given in a new collection, keyed by the root memory of the weights it is the gradient of.
	 *
	 * @param captured the map receiving one gradient collection per weight
	 * @return the capturing parameter update
	 */
	private ParameterUpdate<PackedCollection> capture(Map<MemoryData, PackedCollection> captured) {
		return (name, weights, gradient) -> {
			PackedCollection destination = new PackedCollection(shape(gradient));
			for (MemoryData region : MemoryRegionList.providers(Process.asProcess(weights)).getRegions()) {
				captured.put(region.getRootDelegate(), destination);
			}
			return a(name + " capture", each(p(destination)), gradient);
		};
	}

	/**
	 * Checks an analytic gradient against central finite differences of the loss {@code Σ g ⊙ y},
	 * along {@link #DIRECTIONS} random directions of the perturbed collection, which is restored
	 * afterwards.
	 *
	 * @param label     a name for failure messages
	 * @param model     the compiled model
	 * @param input     the model input
	 * @param perturbed the adapter matrix to perturb
	 * @param g         the upstream gradient
	 * @param analytic  the gradient of the loss with respect to {@code perturbed}
	 */
	private void assertMatchesFiniteDifferences(String label, CompiledModel model, PackedCollection input,
												PackedCollection perturbed, double[] g,
												PackedCollection analytic) {
		int size = perturbed.getShape().getTotalSize();
		Assert.assertEquals(label + " gradient size", size, analytic.getShape().getTotalSize());
		double[] grad = analytic.toArray(0, size);
		PackedCollection original = new PackedCollection(perturbed.getShape());
		cp(perturbed).into(original.traverseEach()).evaluate();

		for (int d = 0; d < DIRECTIONS; d++) {
			PackedCollection direction = new PackedCollection(perturbed.getShape()).randnFill(random);
			double[] v = direction.toArray(0, size);

			double expected = 0.0;
			for (int i = 0; i < size; i++) expected += grad[i] * v[i];

			double plus = loss(model, input, perturbed, original, direction, STEP, g);
			double minus = loss(model, input, perturbed, original, direction, -STEP, g);
			double actual = (plus - minus) / (2 * STEP);
			double scale = Math.max(1.0, Math.max(Math.abs(expected), Math.abs(actual)));
			log(label + " directional derivative: analytic=" + expected + " finiteDifference=" + actual);
			Assert.assertEquals(label + " directional derivative", expected, actual, GRADIENT_TOLERANCE * scale);
			direction.destroy();
		}

		cp(original).into(perturbed.traverseEach()).evaluate();
		original.destroy();
	}

	/**
	 * Evaluates the loss {@code Σ g ⊙ y} with {@code perturbed} set to
	 * {@code original + step * direction}.
	 *
	 * @param model     the compiled model
	 * @param input     the model input
	 * @param perturbed the collection to perturb
	 * @param original  the unperturbed values of {@code perturbed}
	 * @param direction the direction of the perturbation
	 * @param step      the signed step along the direction
	 * @param g         the upstream gradient
	 * @return the loss
	 */
	private double loss(CompiledModel model, PackedCollection input, PackedCollection perturbed,
						PackedCollection original, PackedCollection direction, double step, double[] g) {
		cp(original).add(cp(direction).multiply(step)).into(perturbed.traverseEach()).evaluate();

		double[] y = model.forward(input).toArray(0, g.length);
		double total = 0.0;
		for (int i = 0; i < g.length; i++) total += g[i] * y[i];
		return total;
	}

	/**
	 * Creates normally distributed values with the given standard deviation.
	 *
	 * @param scale the standard deviation
	 * @param dims  the shape
	 * @return the values
	 */
	private PackedCollection gaussian(double scale, int... dims) {
		return fill(new PackedCollection(shape(dims)), scale);
	}

	/**
	 * Overwrites a collection with normally distributed values of the given standard deviation.
	 *
	 * @param values the collection to fill
	 * @param scale  the standard deviation
	 * @return {@code values}
	 */
	private PackedCollection fill(PackedCollection values, double scale) {
		randn(values.getShape(), random).multiply(scale).into(values.traverseEach()).evaluate();
		return values;
	}

	/**
	 * Creates RMSNorm weights near one.
	 *
	 * @param size the number of weights
	 * @return the weights
	 */
	private PackedCollection norm(int size) {
		PackedCollection values = new PackedCollection(shape(size));
		randn(shape(size), random).multiply(0.1).add(1.0).into(values.traverseEach()).evaluate();
		return values;
	}
}
