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

package org.almostrealism.dsl;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.LayerRoutingFeatures;
import org.almostrealism.layers.SequenceTopKRoutingBlock;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;

/**
 * Tests of a mixture router with a bias, as a linear router layer with a bias computes its scores:
 * {@code top_k_router(weights, bias, k, renormalize)} in PDSL and the biased forms of
 * {@link LayerRoutingFeatures#topKRouting} and {@link LayerRoutingFeatures#sequenceTopKRouting}.
 */
public class RouterBiasTest extends TestSuiteBase implements LayerRoutingFeatures {
	/** The fixture of mixtures routed with and without a bias. */
	private static final String FIXTURE = "/pdsl/test_router_bias.pdsl";

	/** The width of a routed row. */
	private static final int DIM = 6;

	/** The number of experts. */
	private static final int EXPERTS = 4;

	/** The number of rows of a routed sequence. */
	private static final int POSITIONS = 3;

	/** How many experts each row is routed to. */
	private static final int K = 2;

	/** The tolerance of every comparison with the host computation. */
	private static final double TOLERANCE = 1e-5;

	/**
	 * A mixture routed by {@code top_k_router(router, bias, 2, true)} is the gated sum of the two
	 * experts with the highest biased scores. Unbiased, the router chooses expert 0; the bias drops
	 * it below every other, so the bias decides which experts are chosen.
	 */
	@Test(timeout = 180000)
	public void biasedRouterMatchesHost() {
		Random random = new Random(31);
		PackedCollection router = new PackedCollection(shape(EXPERTS, DIM)).randnFill(random);
		PackedCollection input = new PackedCollection(shape(1, DIM)).randnFill(random);
		Map<String, PackedCollection> experts = experts(random);

		double[] scores = product(router.toArray(), input.toArray(), 0, EXPERTS, DIM);
		Assert.assertTrue("unbiased, the router chooses expert 0", hostGates(scores)[0] > 0.0);

		double[] bias = {-10.0, 0.0, -0.25, 0.0};
		double[] biasedScores = scores.clone();
		for (int e = 0; e < EXPERTS; e++) biasedScores[e] += bias[e];
		double[] gates = hostGates(biasedScores);
		Assert.assertEquals("the bias must exclude expert 0", 0.0, gates[0], 0.0);

		Map<String, Object> args = new HashMap<>();
		args.put("router", router);
		args.put("bias", pack(-10.0, 0.0, -0.25, 0.0));
		args.put("experts", new StateDictionary(experts));
		assertOutput("biased", args, input, hostMixture(experts, input.toArray(), gates));
	}

	/**
	 * A null bias is no bias: {@code top_k_router(router, null, 2, true)} gives the output of
	 * {@code top_k_router(router, 2, true)}, the gated sum of the two highest unbiased scores.
	 */
	@Test(timeout = 180000)
	public void nullBiasIsUnbiased() {
		Random random = new Random(32);
		PackedCollection router = new PackedCollection(shape(EXPERTS, DIM)).randnFill(random);
		PackedCollection input = new PackedCollection(shape(1, DIM)).randnFill(random);
		Map<String, PackedCollection> experts = experts(random);

		double[] expected = hostMixture(experts, input.toArray(),
				hostGates(product(router.toArray(), input.toArray(), 0, EXPERTS, DIM)));
		for (String layer : new String[] {"null_bias", "unbiased"}) {
			Map<String, Object> args = new HashMap<>();
			args.put("router", router);
			args.put("experts", new StateDictionary(experts));
			assertOutput(layer, args, input, expected);
		}
	}

	/** A number where the bias belongs is rejected when the layer is built. */
	@Test(timeout = 60000)
	public void scalarBiasIsRejected() {
		Random random = new Random(33);
		Map<String, Object> args = new HashMap<>();
		args.put("router", new PackedCollection(shape(EXPERTS, DIM)).randnFill(random));
		args.put("experts", new StateDictionary(experts(random)));
		try {
			PdslLoader loader = new PdslLoader();
			loader.buildLayer(loader.parseResource(FIXTURE), "scalar_bias", shape(1, DIM), args);
			Assert.fail("a number was accepted as a router bias");
		} catch (PdslParseException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("(weights, bias, k, renormalize)"));
		}
	}

	/**
	 * A bias that does not hold one value per member is rejected by the PDSL router and by both
	 * routing stages, each naming the member count.
	 */
	@Test(timeout = 60000)
	public void misSizedBiasIsRejected() {
		PackedCollection router = new PackedCollection(shape(EXPERTS, DIM)).randnFill(new Random(34));
		PackedCollection bias = new PackedCollection(shape(EXPERTS + 1));

		try {
			new PdslRouter(router, bias, K, true);
			Assert.fail("the PDSL router accepted a bias of " + (EXPERTS + 1) + " values");
		} catch (PdslParseException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("each of " + EXPERTS));
		}

		try {
			topKRouting(shape(1, DIM), router, bias, K, true);
			Assert.fail("the routing stage accepted a bias of " + (EXPERTS + 1) + " values");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("each of " + EXPERTS));
		}

		try {
			sequenceTopKRouting(shape(1, POSITIONS, DIM), router, bias, K, true);
			Assert.fail("the sequence routing stage accepted a bias of " + (EXPERTS + 1) + " values");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("each of " + EXPERTS));
		}
	}

	/**
	 * The sequence routing stage adds the bias to every row's scores: the gates it records are,
	 * row by row, those of the host computation over the biased scores. The bias strongly favours
	 * one expert, so that expert is chosen for every row, while the rows' other choices still
	 * depend on their own scores.
	 */
	@Test(timeout = 300000)
	public void sequenceRoutingAddsBiasToEveryRow() {
		Random random = new Random(35);
		PackedCollection router = new PackedCollection(shape(EXPERTS, DIM)).randnFill(random);
		PackedCollection input = new PackedCollection(shape(1, POSITIONS, DIM)).randnFill(random);
		double[] bias = {0.5, -0.5, 8.0, 0.0};

		SequenceTopKRoutingBlock routing = sequenceTopKRouting(shape(1, POSITIONS, DIM), router,
				pack(0.5, -0.5, 8.0, 0.0), K, true);
		Model model = new Model(shape(1, POSITIONS, DIM));
		model.add(routing);
		try (CompiledModel compiled = model.compile(false)) {
			double[] passed = compiled.forward(input).toArray(0, POSITIONS * DIM);
			Assert.assertArrayEquals("the routing stage passes its input on",
					input.toArray(0, POSITIONS * DIM), passed, 0.0);

			double[] gates = routing.getGates().toArray(0, EXPERTS * POSITIONS);
			double[] w = router.toArray(0, EXPERTS * DIM);
			double[] x = input.toArray(0, POSITIONS * DIM);
			for (int r = 0; r < POSITIONS; r++) {
				double[] scores = product(w, x, r * DIM, EXPERTS, DIM);
				for (int e = 0; e < EXPERTS; e++) scores[e] += bias[e];

				double[] expected = hostGates(scores);
				Assert.assertTrue("row " + r + " chose the favoured expert", gates[2 * POSITIONS + r] > 0.0);
				for (int e = 0; e < EXPERTS; e++) {
					Assert.assertEquals("gate of expert " + e + " for row " + r, expected[e],
							gates[e * POSITIONS + r], TOLERANCE);
				}
			}
		}
	}

	/**
	 * Builds a layer of {@link #FIXTURE}, runs one input through it and compares the output.
	 *
	 * @param layer    the layer
	 * @param args     its arguments
	 * @param input    the input row
	 * @param expected the expected output
	 */
	private void assertOutput(String layer, Map<String, Object> args, PackedCollection input,
							  double[] expected) {
		PdslLoader loader = new PdslLoader();
		Model model = new Model(shape(1, DIM));
		model.add(loader.buildLayer(loader.parseResource(FIXTURE), layer, shape(1, DIM), args));
		try (CompiledModel compiled = model.compile(false)) {
			double[] actual = compiled.forward(input).toArray();
			Assert.assertEquals("output size", DIM, actual.length);
			for (int i = 0; i < DIM; i++) {
				Assert.assertEquals(layer + " element " + i, expected[i], actual[i], TOLERANCE);
			}
		}
	}

	/**
	 * Creates random expert weights, one {@code [dim, dim]} projection {@code <expert>.w} each.
	 *
	 * @param random the generator of the weights
	 * @return the weights by name
	 */
	private Map<String, PackedCollection> experts(Random random) {
		Map<String, PackedCollection> weights = new HashMap<>();
		for (int e = 0; e < EXPERTS; e++) {
			weights.put(e + ".w", new PackedCollection(shape(DIM, DIM)).randnFill(random));
		}
		return weights;
	}

	/**
	 * Computes the gates of a top-{@link #K} router renormalized over its chosen experts, on the
	 * host: the softmax of the chosen scores, zero for every other expert, ties to the lower index.
	 *
	 * @param scores one score per expert
	 * @return one gate per expert
	 */
	private double[] hostGates(double[] scores) {
		boolean[] chosen = new boolean[EXPERTS];
		double total = 0.0;
		for (int s = 0; s < K; s++) {
			int best = -1;
			for (int e = 0; e < EXPERTS; e++) {
				if (!chosen[e] && (best < 0 || scores[e] > scores[best])) best = e;
			}
			chosen[best] = true;
			total += Math.exp(scores[best]);
		}

		double[] gates = new double[EXPERTS];
		for (int e = 0; e < EXPERTS; e++) {
			gates[e] = chosen[e] ? Math.exp(scores[e]) / total : 0.0;
		}
		return gates;
	}

	/**
	 * Computes the gated sum of every expert's projection of an input, on the host.
	 *
	 * @param experts the experts' weights
	 * @param x       the input
	 * @param gates   one gate per expert
	 * @return the mixture's output
	 */
	private double[] hostMixture(Map<String, PackedCollection> experts, double[] x, double[] gates) {
		double[] out = new double[DIM];
		for (int e = 0; e < EXPERTS; e++) {
			if (gates[e] == 0.0) continue;
			double[] y = product(experts.get(e + ".w").toArray(), x, 0, DIM, DIM);
			for (int i = 0; i < DIM; i++) out[i] += gates[e] * y[i];
		}
		return out;
	}

	/**
	 * Scores {@code rows} outputs of a row-major {@code [rows, cols]} matrix against the
	 * {@code cols} values of a vector that start at {@code offset}, on the host.
	 *
	 * @param m      the matrix values
	 * @param v      the values holding the vector
	 * @param offset the position of the vector's first value in {@code v}
	 * @param rows   the matrix's rows
	 * @param cols   the matrix's columns
	 * @return one dot product per matrix row
	 */
	private double[] product(double[] m, double[] v, int offset, int rows, int cols) {
		double[] dots = new double[rows];
		for (int r = 0; r < rows; r++) {
			double dot = 0.0;
			for (int c = 0; c < cols; c++) dot += m[r * cols + c] * v[offset + c];
			dots[r] = dot;
		}
		return dots;
	}
}
