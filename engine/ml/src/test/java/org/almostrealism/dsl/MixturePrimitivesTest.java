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
import org.almostrealism.graph.Cell;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.Block;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.DefaultBlock;
import org.almostrealism.model.Model;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;

/**
 * Tests the {@code mixture} statement and the {@code top_k_router} built-in on the gated
 * feed-forward of a mixture-of-experts transformer. The output of the built layer is compared with
 * the same computation done on the host: every expert's output computed in full, the router's
 * softmax and top-k selection made directly, and the chosen experts' outputs summed with their
 * gates.
 */
public class MixturePrimitivesTest extends TestSuiteBase {

	/** Classpath location of the fixture. */
	private static final String FIXTURE = "/pdsl/test_mixture_primitives.pdsl";

	/** Width of the input and output. */
	private static final int DIM = 8;

	/** Width of each expert's hidden layer. */
	private static final int HIDDEN = 5;

	/** Number of experts. */
	private static final int EXPERTS = 6;

	/** Agreement required with the double-precision host computation. */
	private static final double TOLERANCE = 1e-4;

	/** Two of six experts, with the gates renormalized over the chosen two. */
	@Test(timeout = 180000)
	public void renormalizedTopTwoMatchesHost() {
		assertMatchesHost(2, true, new Random(11));
	}

	/** Two of six experts, with the gates left as probabilities over all six. */
	@Test(timeout = 180000)
	public void unnormalizedTopTwoMatchesHost() {
		assertMatchesHost(2, false, new Random(12));
	}

	/** Every expert chosen: with renormalized gates this is the dense softmax-weighted mixture. */
	@Test(timeout = 180000)
	public void everyExpertMatchesHost() {
		assertMatchesHost(EXPERTS, true, new Random(13));
	}

	/** A router whose expert count differs from the group's is rejected when the layer is built. */
	@Test(timeout = 60000)
	public void routerAndGroupMustAgree() {
		Random random = new Random(14);
		Map<String, PackedCollection> experts = experts(random);
		PackedCollection router = new PackedCollection(shape(EXPERTS + 1, DIM)).randnFill(random);
		try {
			build(router, experts, 2, true);
			Assert.fail("a router over " + (EXPERTS + 1) + " experts was accepted for " + EXPERTS);
		} catch (PdslParseException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("chooses among"));
		}
	}

	/**
	 * An input whose width differs from the router's is rejected when the layer is built, and the
	 * routing primitive's own error reaches the caller unchanged through the mixture's cleanup of
	 * the routing state it had already allocated.
	 */
	@Test(timeout = 60000)
	public void routerWidthMustMatchInput() {
		Random random = new Random(20);
		Map<String, Object> args = new HashMap<>();
		args.put("router", new PackedCollection(shape(EXPERTS, DIM)).randnFill(random));
		args.put("experts", new StateDictionary(experts(random)));
		args.put("k", 2);
		args.put("renormalize", true);

		PdslLoader loader = new PdslLoader();
		try {
			loader.buildLayer(loader.parseResource(FIXTURE), "gated_experts", shape(1, DIM + 1), args);
			Assert.fail("an input of width " + (DIM + 1) + " was routed by a router of width " + DIM);
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("cannot route"));
		}
	}

	/**
	 * A mixture body that names a weight the members do not hold fails after an earlier field has
	 * already been stacked. The failure reaches the caller as the parse error describing the missing
	 * weight, and the caller's expert weights, which the released stack only copied, survive it.
	 */
	@Test(timeout = 60000)
	public void missingMemberWeightFailsAfterStacking() {
		Random random = new Random(21);
		Map<String, PackedCollection> experts = experts(random);
		PackedCollection anExpert = experts.get("0.gate_proj.weight");
		Map<String, Object> args = new HashMap<>();
		args.put("router", new PackedCollection(shape(EXPERTS, DIM)).randnFill(random));
		args.put("experts", new StateDictionary(experts));

		PdslLoader loader = new PdslLoader();
		try {
			loader.buildLayer(loader.parseResource(FIXTURE), "broken", shape(1, DIM), args);
			Assert.fail("a mixture naming a weight its members do not hold was built");
		} catch (PdslParseException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("missing_proj"));
		}
		Assert.assertFalse("expert weights survive the failed build", anExpert.isDestroyed());
	}

	/**
	 * Reading a field of a routed member whose group has no members fails with a clear
	 * {@link IllegalArgumentException} naming what was being read, rather than an
	 * {@link IndexOutOfBoundsException} from indexing an empty member list. This is the failure a
	 * hand-authored mixture reaches when its {@code top_k_router} weight has members but the expert
	 * group paired with it is empty.
	 */
	@Test(timeout = 60000)
	public void routedMemberOfEmptyGroupFailsClearly() {
		PdslRoutedMember member = new PdslRoutedMember(new StateDictionary(new HashMap<>()),
				new HashMap<>(), new PackedCollection(shape(1)));
		try {
			member.field("gate_proj");
			Assert.fail("a field of a routed member over an empty group was read");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("no members"));
			Assert.assertTrue(expected.getMessage(),
					expected.getMessage().contains("read a mixture member's weights"));
		}
	}

	/** A dense layer whose weight producer is not a matrix is rejected before any layer is built. */
	@Test(timeout = 60000)
	public void denseRejectsNonMatrixWeightProducer() {
		PackedCollection vector = new PackedCollection(shape(DIM)).randnFill(new Random(22));
		try {
			dense(cp(vector));
			Assert.fail("a one-dimensional weight producer was accepted");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("[nodes, size]"));
		}
	}

	/** A router that is not two-dimensional is rejected by the routing primitive. */
	@Test(timeout = 60000)
	public void routerMustBeTwoDimensional() {
		PackedCollection oneDimensional = new PackedCollection(shape(EXPERTS)).randnFill(new Random(15));
		PackedCollection chosen = new PackedCollection(shape(2));
		PackedCollection gates = new PackedCollection(shape(2));
		try {
			topKRouting(shape(1, DIM), oneDimensional, 2, true, chosen, gates);
			Assert.fail("a one-dimensional router was accepted");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("[members, width]"));
		}
	}

	/**
	 * The routing stage owns the state it records: destroying it releases the {@code chosen} and
	 * {@code gates} collections, which is how the mixture's native allocations are freed when the
	 * model that contains them is destroyed.
	 */
	@Test(timeout = 60000)
	public void routingStageReleasesOwnedState() {
		PackedCollection router = new PackedCollection(shape(EXPERTS, DIM)).randnFill(new Random(16));
		PackedCollection chosen = new PackedCollection(shape(2));
		PackedCollection gates = new PackedCollection(shape(2));

		DefaultBlock routing = topKRouting(shape(1, DIM), router, 2, true, chosen, gates);
		routing.owning(chosen, gates);
		Assert.assertFalse("chosen allocated", chosen.isDestroyed());
		Assert.assertFalse("gates allocated", gates.isDestroyed());

		routing.destroy();
		Assert.assertTrue("chosen released", chosen.isDestroyed());
		Assert.assertTrue("gates released", gates.isDestroyed());
	}

	/**
	 * The routing stage passes its input through unchanged in the forward pass, so its backward pass
	 * passes the incoming gradient through unchanged to the preceding stages. A model with a layer
	 * before a mixture therefore still trains that layer, rather than receiving no gradient.
	 */
	@Test(timeout = 60000)
	public void routingStageForwardsTheGradient() {
		Random random = new Random(18);
		PackedCollection router = new PackedCollection(shape(EXPERTS, DIM)).randnFill(random);
		PackedCollection chosen = new PackedCollection(shape(2));
		PackedCollection gates = new PackedCollection(shape(2));
		PackedCollection gradient = new PackedCollection(shape(1, DIM)).randnFill(random);

		DefaultBlock routing = topKRouting(shape(1, DIM), router, 2, true, chosen, gates);
		Cell.CaptureReceptor<PackedCollection> upstream = new Cell.CaptureReceptor<>();
		routing.getBackward().setReceptor(upstream);
		routing.getBackward().push(p(gradient)).get().run();

		Assert.assertNotNull("the routing backward pass dropped the gradient", upstream.getReceipt());
		double[] forwarded = upstream.getReceipt().evaluate().toArray();
		double[] expected = gradient.toArray();
		Assert.assertEquals("gradient size", DIM, forwarded.length);
		for (int i = 0; i < DIM; i++) {
			Assert.assertEquals("gradient element " + i, expected[i], forwarded[i], TOLERANCE);
		}
	}

	/**
	 * Stacking a weight that a member holds in a different shape is rejected before any stacked
	 * tensor is allocated, so a malformed checkpoint fails cleanly rather than leaking the partially
	 * built stack.
	 */
	@Test(timeout = 60000)
	public void stackingRejectsMismatchedMembers() {
		Random random = new Random(19);
		Map<String, PackedCollection> experts = experts(random);
		experts.put("3.gate_proj.weight", new PackedCollection(shape(HIDDEN + 1, DIM)).randnFill(random));

		StateDictionary group = new StateDictionary(experts);
		try {
			group.stacked("gate_proj.weight");
			Assert.fail("a member with a mismatched shape was accepted");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("Cannot stack"));
		}
	}

	/**
	 * Destroying a mixture model releases the stacked expert weights it allocated while leaving the
	 * caller's expert weights intact, since the stack holds copies of them. Rebuilding or disposing
	 * a large mixture therefore does not retain a full copy of every expert projection.
	 */
	@Test(timeout = 180000)
	public void destroyReleasesStackedExpertsNotTheOriginals() {
		Random random = new Random(17);
		Map<String, PackedCollection> experts = experts(random);
		PackedCollection router = new PackedCollection(shape(EXPERTS, DIM)).randnFill(random);
		PackedCollection input = new PackedCollection(shape(1, DIM)).randnFill(random);
		PackedCollection anExpert = experts.get("0.gate_proj.weight");

		Model model = new Model(shape(1, DIM));
		model.add(build(router, experts, 2, true));
		try (CompiledModel compiled = model.compile(false)) {
			compiled.forward(input);
		}

		model.destroy();
		Assert.assertFalse("expert weights survive the model", anExpert.isDestroyed());
		Assert.assertFalse("router survives the model", router.isDestroyed());
	}

	/**
	 * Builds the fixture for random weights, runs one input through it and compares the output
	 * with the host computation.
	 *
	 * @param k           how many experts the input is routed to
	 * @param renormalize whether the gates are normalized over the chosen experts only
	 * @param random      the generator of the weights and input
	 */
	private void assertMatchesHost(int k, boolean renormalize, Random random) {
		Map<String, PackedCollection> experts = experts(random);
		PackedCollection router = new PackedCollection(shape(EXPERTS, DIM)).randnFill(random);
		PackedCollection input = new PackedCollection(shape(1, DIM)).randnFill(random);

		double[] expected = hostMixture(router, experts, input.toArray(), k, renormalize);

		Model model = new Model(shape(1, DIM));
		model.add(build(router, experts, k, renormalize));
		try (CompiledModel compiled = model.compile(false)) {
			double[] actual = compiled.forward(input).toArray();
			Assert.assertEquals("output size", DIM, actual.length);
			for (int i = 0; i < DIM; i++) {
				Assert.assertEquals("element " + i, expected[i], actual[i], TOLERANCE);
			}
		}
	}

	/**
	 * Builds the fixture's {@code gated_experts} layer.
	 *
	 * @param router      the router weights
	 * @param experts     the experts' weights, named as a checkpoint names them
	 * @param k           how many experts each input is routed to
	 * @param renormalize whether the gates are normalized over the chosen experts only
	 * @return the layer
	 */
	private Block build(PackedCollection router, Map<String, PackedCollection> experts,
						int k, boolean renormalize) {
		Map<String, Object> args = new HashMap<>();
		args.put("router", router);
		args.put("experts", new StateDictionary(experts));
		args.put("k", k);
		args.put("renormalize", renormalize);
		PdslLoader loader = new PdslLoader();
		return loader.buildLayer(loader.parseResource(FIXTURE), "gated_experts", shape(1, DIM), args);
	}

	/**
	 * Creates random expert weights named as a checkpoint names the experts of one layer:
	 * {@code <expert>.gate_proj.weight} and so on.
	 *
	 * @param random the generator of the weights
	 * @return the weights by name
	 */
	private Map<String, PackedCollection> experts(Random random) {
		Map<String, PackedCollection> weights = new HashMap<>();
		for (int e = 0; e < EXPERTS; e++) {
			weights.put(e + ".gate_proj.weight", new PackedCollection(shape(HIDDEN, DIM)).randnFill(random));
			weights.put(e + ".up_proj.weight", new PackedCollection(shape(HIDDEN, DIM)).randnFill(random));
			weights.put(e + ".down_proj.weight", new PackedCollection(shape(DIM, HIDDEN)).randnFill(random));
		}
		return weights;
	}

	/**
	 * Computes the mixture on the host: router softmax, top-k by score (ties to the lower index),
	 * gates normalized over the chosen experts or over all of them, and the gated sum of the chosen
	 * experts' {@code down(silu(gate(x)) * up(x))}.
	 *
	 * @param router      the router weights
	 * @param experts     the experts' weights
	 * @param x           the input
	 * @param k           how many experts are chosen
	 * @param renormalize whether the gates are normalized over the chosen experts only
	 * @return the expected output
	 */
	private double[] hostMixture(PackedCollection router, Map<String, PackedCollection> experts,
								 double[] x, int k, boolean renormalize) {
		double[] scores = multiply(router.toArray(), x, EXPERTS, DIM);
		double max = Double.NEGATIVE_INFINITY;
		for (double s : scores) max = Math.max(max, s);
		double[] p = new double[EXPERTS];
		double total = 0;
		for (int e = 0; e < EXPERTS; e++) {
			p[e] = Math.exp(scores[e] - max);
			total += p[e];
		}

		boolean[] taken = new boolean[EXPERTS];
		int[] chosen = new int[k];
		double chosenTotal = 0;
		for (int s = 0; s < k; s++) {
			int best = -1;
			for (int e = 0; e < EXPERTS; e++) {
				if (!taken[e] && (best < 0 || scores[e] > scores[best])) best = e;
			}
			taken[best] = true;
			chosen[s] = best;
			chosenTotal += p[best];
		}

		double[] out = new double[DIM];
		for (int e : chosen) {
			double gate = p[e] / (renormalize ? chosenTotal : total);
			double[] g = multiply(experts.get(e + ".gate_proj.weight").toArray(), x, HIDDEN, DIM);
			double[] u = multiply(experts.get(e + ".up_proj.weight").toArray(), x, HIDDEN, DIM);
			double[] h = new double[HIDDEN];
			for (int i = 0; i < HIDDEN; i++) {
				h[i] = g[i] / (1 + Math.exp(-g[i])) * u[i];
			}
			double[] y = multiply(experts.get(e + ".down_proj.weight").toArray(), h, DIM, HIDDEN);
			for (int i = 0; i < DIM; i++) out[i] += gate * y[i];
		}
		return out;
	}

	/**
	 * Multiplies a row-major {@code [rows, cols]} matrix by a vector on the host.
	 *
	 * @param m    the matrix values
	 * @param v    the vector
	 * @param rows the matrix's rows
	 * @param cols the matrix's columns
	 * @return the product
	 */
	private double[] multiply(double[] m, double[] v, int rows, int cols) {
		double[] out = new double[rows];
		for (int r = 0; r < rows; r++) {
			for (int c = 0; c < cols; c++) out[r] += m[r * cols + c] * v[c];
		}
		return out;
	}
}
