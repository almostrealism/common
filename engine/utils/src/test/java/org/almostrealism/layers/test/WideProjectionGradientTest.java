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

package org.almostrealism.layers.test;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Producer;
import org.almostrealism.calculus.ReduceAxis;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.layers.LoRALinear;
import org.almostrealism.layers.ParameterUpdate;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.GradientTestFeatures;
import org.almostrealism.util.MemoryPeakSampler;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Verifies the backward pass through a wide frozen projection carrying a low-rank adapter.
 *
 * <p>A projection whose output is wider than the matrix multiply's vector path (more than
 * 1000 nodes) is lowered to a weighted sum. This test drives the backward pass of a
 * {@link LoRALinear} whose frozen base is a {@value #NODES} x {@value #SIZE} projection
 * through a compiled {@link Model}, exactly as training does, and checks that:</p>
 * <ul>
 *   <li>the gradient with respect to the input and the gradients of both adapter matrices
 *       agree with central finite differences of the loss {@code L = Σ g ⊙ y} for the
 *       upstream gradient {@code g}, along random directions and along single coordinates;</li>
 *   <li>the memory the backward pass needs stays within {@link #MEMORY_BOUND_FRACTION} of the
 *       frozen projection itself, far below the input Jacobian of the projection, so the
 *       gradients are formed through the weighted sum's output-reduced delta rather than by
 *       contracting the Jacobian; the same is checked structurally on the graph of the input
 *       gradient of the bare projection, which holds no computation larger than the forward
 *       output;</li>
 *   <li>the frozen projection is left bit-identical.</li>
 * </ul>
 *
 * <p>The loss is linear in the input and in each adapter matrix separately, so a central
 * difference equals the directional derivative up to rounding, and a large step keeps the
 * rounding of the forward pass small relative to the difference.</p>
 */
public class WideProjectionGradientTest extends TestSuiteBase
		implements LayerFeatures, AllocationTestFeatures, GradientTestFeatures {
	/** Number of output nodes of the frozen projection, wider than the vector path. */
	private static final int NODES = 4096;

	/** Input width of the frozen projection. */
	private static final int SIZE = 2048;

	/** Number of input rows. */
	private static final int ROWS = 4;

	/** Rank of the adapter. */
	private static final int RANK = 8;

	/** Adapter scaling numerator; the adapter output is scaled by {@code ALPHA / RANK}. */
	private static final double ALPHA = 16.0;

	/** Step of the central finite differences. */
	private static final double STEP = 1.0;

	/** Relative tolerance between a finite difference and the analytic directional derivative. */
	private static final double TOLERANCE = 1e-3;

	/** Number of random directions checked for each gradient. */
	private static final int DIRECTIONS = 2;

	/** Number of single coordinates checked for each gradient. */
	private static final int COORDINATES = 3;

	/**
	 * Upper bound on the peak memory growth of compiling the model and running its forward and
	 * backward passes, as a fraction of the memory held by the frozen projection. The input
	 * Jacobian of the projection is {@code ROWS * ROWS = 16} times that memory, so the bound is
	 * {@code 1/64} of the Jacobian.
	 */
	private static final double MEMORY_BOUND_FRACTION = 0.25;

	/** Deterministic random source for the sampled coordinates. */
	private final Random random = new Random(7);

	/**
	 * The input gradient and both adapter gradients through a frozen {@value #NODES} x
	 * {@value #SIZE} projection match finite differences, within the stated memory bound, and
	 * the projection is unchanged by the backward pass.
	 */
	@Test(timeout = 30 * 60000)
	public void frozenWideProjectionWithAdapter() {
		TraversalPolicy inputShape = shape(ROWS, SIZE);
		PackedCollection base = new PackedCollection(shape(NODES, SIZE));
		randn(base.getShape(), random).multiply(1.0 / Math.sqrt(SIZE)).into(base.traverseEach()).evaluate();
		PackedCollection loraA = new PackedCollection(shape(SIZE, RANK)).randnFill(random);
		PackedCollection loraB = new PackedCollection(shape(RANK, NODES)).randnFill(random);
		PackedCollection input = new PackedCollection(inputShape).randnFill(random);
		PackedCollection gradient = new PackedCollection(shape(ROWS, NODES)).randnFill(random);
		double[] frozenBefore = base.toArray(0, NODES * SIZE);

		long projectionBytes = allocatedMemoryOf(List.of(base));
		long jacobianBytes = projectionBytes / ((long) NODES * SIZE) * ((long) ROWS * NODES) * ((long) ROWS * SIZE);

		List<PackedCollection> captured = new ArrayList<>();
		LoRALinear layer = new LoRALinear(inputShape, base, null, RANK, ALPHA,
				new PackedCollection[] { loraA, loraB });

		Model model = new Model(inputShape, capture(captured));
		model.add(layer);

		CompiledModel compiled;
		PackedCollection inputGradient;
		long peakGrowth;

		try (MemoryPeakSampler sampler = new MemoryPeakSampler().start()) {
			long before = sampler.trackedBytes();
			compiled = model.compile(true, true);
			compiled.forward(input);
			inputGradient = compiled.backward(gradient);
			sampler.sampleTracked();
			peakGrowth = sampler.getPeakTracked() - before;
		}

		log("projectionBytes=" + projectionBytes + " jacobianBytes=" + jacobianBytes +
				" peakGrowth=" + peakGrowth + " ratio=" + (peakGrowth / (double) projectionBytes));
		Assert.assertTrue("peak memory growth " + peakGrowth + " exceeds " + MEMORY_BOUND_FRACTION +
						" of the frozen projection (" + projectionBytes + ")",
				peakGrowth <= MEMORY_BOUND_FRACTION * projectionBytes);

		Assert.assertArrayEquals("the frozen projection must not change",
				frozenBefore, base.toArray(0, NODES * SIZE), 0.0);
		Assert.assertEquals("one gradient per adapter matrix", 2, captured.size());

		double[] g = gradient.toArray(0, ROWS * NODES);
		assertMatchesFiniteDifferences("input", compiled, input, input, g, inputGradient);
		assertMatchesFiniteDifferences("loraA", compiled, input, loraA, g, captured.get(0));
		assertMatchesFiniteDifferences("loraB", compiled, input, loraB, g, captured.get(1));

		compiled.destroy();
	}

	/**
	 * The output-reduced delta of a frozen {@value #NODES} x {@value #SIZE} dense projection with
	 * respect to its input, which the backward pass uses for the input gradient, is formed from the
	 * weighted sum's transposed sum: no computation in its graph is larger than the forward output,
	 * where contracting the Jacobian would form one {@code ROWS * SIZE} times larger.
	 */
	@Test(timeout = 5 * 60000)
	public void inputGradientFormsNoJacobian() {
		TraversalPolicy inputShape = shape(ROWS, SIZE);
		PackedCollection base = new PackedCollection(shape(NODES, SIZE));
		Producer<PackedCollection> in = cp(new PackedCollection(inputShape));
		CollectionProducer forward = (CollectionProducer) denseOperator(inputShape, base, null).getResultant(in);
		CollectionProducer reduced = forward.delta(in, ReduceAxis.OUT, cp(new PackedCollection(shape(ROWS, NODES))));

		long forwardLargest = largestComputation(forward);
		long reducedLargest = largestComputation(reduced);
		log("forwardLargest=" + forwardLargest + " reducedLargest=" + reducedLargest);
		Assert.assertEquals((long) ROWS * NODES, forwardLargest);
		Assert.assertTrue("the input gradient formed a computation of " + reducedLargest + " elements",
				reducedLargest <= forwardLargest);
	}

	/**
	 * Returns a parameter update that leaves the weights unchanged and stores each gradient it is
	 * given, in the order the weights are listed by the layer, in a new collection added to
	 * {@code captured}.
	 *
	 * @param captured the list receiving one gradient collection per weight
	 * @return the capturing parameter update
	 */
	private ParameterUpdate<PackedCollection> capture(List<PackedCollection> captured) {
		return (name, weights, gradient) -> {
			PackedCollection destination = new PackedCollection(shape(gradient));
			captured.add(destination);
			return a(name + " capture", each(p(destination)), gradient);
		};
	}

	/**
	 * Checks an analytic gradient against central finite differences of the loss, along
	 * {@link #DIRECTIONS} random directions and {@link #COORDINATES} single coordinates of the
	 * perturbed collection, which is restored afterwards.
	 *
	 * @param label     a name for failure messages
	 * @param model     the compiled model
	 * @param input     the model input
	 * @param perturbed the collection to perturb, either the input or an adapter matrix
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

		List<PackedCollection> directions = new ArrayList<>();
		for (int d = 0; d < DIRECTIONS; d++) {
			directions.add(new PackedCollection(perturbed.getShape()).randnFill(random));
		}

		for (int c = 0; c < COORDINATES; c++) {
			PackedCollection unit = new PackedCollection(perturbed.getShape());
			unit.setMem(random.nextInt(size), 1.0);
			directions.add(unit);
		}

		for (PackedCollection direction : directions) {
			double[] v = direction.toArray(0, size);
			double expected = 0.0;
			for (int i = 0; i < size; i++) expected += grad[i] * v[i];

			double plus = loss(model, input, perturbed, original, direction, STEP, g);
			double minus = loss(model, input, perturbed, original, direction, -STEP, g);
			double actual = (plus - minus) / (2 * STEP);
			double scale = Math.max(1.0, Math.max(Math.abs(expected), Math.abs(actual)));
			log(label + " directional derivative: analytic=" + expected + " finiteDifference=" + actual);
			Assert.assertEquals(label + " directional derivative", expected, actual, TOLERANCE * scale);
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
}
