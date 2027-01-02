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

import io.almostrealism.relation.Factor;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.DynamicCollectionProducer;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.layers.DefaultGradientPropagation;
import org.almostrealism.layers.ParameterUpdate;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Verifies that {@link DefaultGradientPropagation} forms every weight gradient from the weights the
 * forward pass used, and stores a gradient before the updates only when it may read an earlier
 * weight. The layers here are element-wise, so the expected gradients are written out directly:
 * for {@code y = x * w1 * w2} the gradient of each factor reads the other, while for
 * {@code y = x * w + b} the gradient of the bias is the upstream gradient alone.
 *
 * @author Michael Murray
 */
public class DefaultGradientPropagationTest extends TestSuiteBase {

	/** Learning rate of the plain gradient descent step applied by the propagation. */
	private static final double LEARNING_RATE = 0.1;

	/** Number of elements of the input, the output and every weight. */
	private static final int SIZE = 4;

	/**
	 * The gradient of the second factor of {@code x * w1 * w2} reads the first, so it is stored
	 * before any update; the gradient of a bias reads neither the weight before it nor anything
	 * but the upstream gradient, so it is not; and the first weight never has an earlier one.
	 */
	@Test(timeout = 60000)
	public void storesOnlyGradientsThatReadAnEarlierWeight() {
		Producer<PackedCollection> w1 = p(pack(1.0, 2.0, 3.0, 4.0));
		Producer<PackedCollection> w2 = p(pack(-1.0, 0.5, 2.0, 1.5));
		Producer<PackedCollection> x = p(input());
		Producer<PackedCollection> g = p(upstream());

		Factor<PackedCollection> product = in -> c(in).multiply(w1).multiply(w2);
		DefaultGradientPropagation factors = DefaultGradientPropagation.create("product", product, w1, w2);
		Assert.assertFalse(factors.readsEarlierWeight(g, x, 0));
		Assert.assertTrue(factors.readsEarlierWeight(g, x, 1));

		Factor<PackedCollection> affine = in -> c(in).multiply(w1).add(w2);
		DefaultGradientPropagation dense = DefaultGradientPropagation.create("affine", affine, w1, w2);
		Assert.assertFalse(dense.readsEarlierWeight(g, x, 1));
	}

	/**
	 * A gradient that reaches the value of an earlier weight through a producer that exposes no
	 * tree to walk (a closure over the weight's memory) is taken to read that weight. For
	 * {@code y = x * v * w2}, where {@code v} is such an opaque producer of the first weight's memory,
	 * the gradient of {@code w2} reads {@code v}; the walk of that gradient cannot see through
	 * {@code v} and is incomplete, so the gradient must be stored before any update runs.
	 */
	@Test(timeout = 60000)
	public void opaqueProducerOfAnEarlierWeightIsTreatedAsARead() {
		PackedCollection first = pack(1.0, 2.0, 3.0, 4.0);
		Producer<PackedCollection> w1 = p(first);
		Producer<PackedCollection> w2 = p(pack(-1.0, 0.5, 2.0, 1.5));
		Producer<PackedCollection> opaque = new DynamicCollectionProducer(shape(SIZE), args -> first);
		Producer<PackedCollection> x = p(input());
		Producer<PackedCollection> g = p(upstream());

		Factor<PackedCollection> hidden = in -> c(in).multiply(opaque).multiply(w2);
		DefaultGradientPropagation propagation = DefaultGradientPropagation.create("hidden", hidden, w1, w2);
		Assert.assertTrue(propagation.readsEarlierWeight(g, x, 1));
	}

	/**
	 * An earlier weight whose memory cannot be found by walking it is taken to be read, even by a
	 * gradient whose own walk is complete. For {@code y = x * w + b} with {@code w} an opaque producer,
	 * the bias gradient is the upstream gradient alone and its walk finds only that memory, but the
	 * walk of {@code w} is incomplete, so nothing proves the bias gradient misses it.
	 */
	@Test(timeout = 60000)
	public void earlierWeightWithoutAWalkableRegionIsTreatedAsRead() {
		PackedCollection weight = pack(0.5, -2.0, 1.0, 3.0);
		Producer<PackedCollection> opaque = new DynamicCollectionProducer(shape(SIZE), args -> weight);
		Producer<PackedCollection> b = p(pack(0.1, 0.2, -0.3, 0.4));
		Producer<PackedCollection> x = p(input());
		Producer<PackedCollection> g = p(upstream());

		Factor<PackedCollection> affine = in -> c(in).multiply(opaque).add(b);
		DefaultGradientPropagation propagation = DefaultGradientPropagation.create("opaque", affine, opaque, b);
		Assert.assertFalse(propagation.readsEarlierWeight(g, x, 0));
		Assert.assertTrue(propagation.readsEarlierWeight(g, x, 1));
	}

	/**
	 * One propagation of {@code y = a * b * w} with {@code b} an added operand sends {@code g * b * w}
	 * to the receptor of the input and {@code g * a * w} to that of the operand, both formed from the
	 * weight before the step, and updates the weight once, by {@code g * a * b}.
	 */
	@Test(timeout = 60000)
	public void addedOperandReceivesItsOwnGradient() {
		PackedCollection b = pack(3.0, -1.0, 0.5, 2.0);
		PackedCollection w = pack(1.0, 2.0, 3.0, 4.0);
		double[] weight = w.doubleStream().toArray();
		double[] operand = b.doubleStream().toArray();
		double[] x = input().doubleStream().toArray();
		double[] g = upstream().doubleStream().toArray();
		PackedCollection inputGradient = new PackedCollection(shape(SIZE));
		PackedCollection operandGradient = new PackedCollection(shape(SIZE));

		Producer<PackedCollection> wp = p(w);
		DefaultGradientPropagation propagation = DefaultGradientPropagation.create("operands",
				in -> c(in).multiply(p(b)).multiply(wp), ParameterUpdate.scaled(LEARNING_RATE), wp);
		propagation.addOperand(p(b), into(operandGradient));
		propagation.propagate(p(upstream()), p(input()), into(inputGradient)).get().run();

		for (int i = 0; i < SIZE; i++) {
			Assert.assertEquals("input " + i, g[i] * operand[i] * weight[i], inputGradient.toDouble(i), 1e-5);
			Assert.assertEquals("operand " + i, g[i] * x[i] * weight[i], operandGradient.toDouble(i), 1e-5);
			Assert.assertEquals("weight " + i, weight[i] - LEARNING_RATE * g[i] * x[i] * operand[i],
					w.toDouble(i), 1e-5);
		}
	}

	/**
	 * One step on {@code y = x * w1 * w2} moves each factor by the gradient formed from the other
	 * factor's value before the step: {@code w1 -= lr * g * x * w2} and {@code w2 -= lr * g * x * w1},
	 * both with the original weights. Updating {@code w1} before forming the gradient of {@code w2}
	 * would move {@code w2} by a gradient computed from the updated {@code w1}.
	 */
	@Test(timeout = 60000)
	public void dependentGradientsUseTheWeightsBeforeTheStep() {
		PackedCollection w1 = pack(1.0, 2.0, 3.0, 4.0);
		PackedCollection w2 = pack(-1.0, 0.5, 2.0, 1.5);
		double[] first = w1.doubleStream().toArray();
		double[] second = w2.doubleStream().toArray();
		double[] x = input().doubleStream().toArray();
		double[] g = upstream().doubleStream().toArray();
		Producer<PackedCollection> w1p = p(w1);
		Producer<PackedCollection> w2p = p(w2);

		step(in -> c(in).multiply(w1p).multiply(w2p), w1p, w2p);

		for (int i = 0; i < SIZE; i++) {
			double upstream = g[i] * x[i];
			Assert.assertEquals(first[i] - LEARNING_RATE * upstream * second[i], w1.toDouble(i), 1e-6);
			Assert.assertEquals(second[i] - LEARNING_RATE * upstream * first[i], w2.toDouble(i), 1e-6);
		}
	}

	/**
	 * One step on {@code y = x * w + b}, whose bias gradient is computed by its own update rather
	 * than stored, moves the weight by {@code lr * g * x} and the bias by {@code lr * g}.
	 */
	@Test(timeout = 60000)
	public void independentGradientsAreAppliedUnchanged() {
		PackedCollection w = pack(0.5, -2.0, 1.0, 3.0);
		PackedCollection b = pack(0.1, 0.2, -0.3, 0.4);
		double[] weight = w.doubleStream().toArray();
		double[] bias = b.doubleStream().toArray();
		double[] x = input().doubleStream().toArray();
		double[] g = upstream().doubleStream().toArray();
		Producer<PackedCollection> wp = p(w);
		Producer<PackedCollection> bp = p(b);

		step(in -> c(in).multiply(wp).add(bp), wp, bp);

		for (int i = 0; i < SIZE; i++) {
			Assert.assertEquals(weight[i] - LEARNING_RATE * g[i] * x[i], w.toDouble(i), 1e-6);
			Assert.assertEquals(bias[i] - LEARNING_RATE * g[i], b.toDouble(i), 1e-6);
		}
	}

	/**
	 * A frozen weight is skipped by the backward pass: on {@code y = x * w + b}, with an update
	 * {@link ParameterUpdate#excluding excluding} {@code w} installed on both weights, the step
	 * leaves {@code w} bit-identical and still moves the trainable bias by {@code lr * g}.
	 */
	@Test(timeout = 60000)
	public void weightExcludedByItsUpdateIsNotUpdated() {
		PackedCollection w = pack(0.5, -2.0, 1.0, 3.0);
		PackedCollection b = pack(0.1, 0.2, -0.3, 0.4);
		double[] weight = w.doubleStream().toArray();
		double[] bias = b.doubleStream().toArray();
		double[] g = upstream().doubleStream().toArray();
		Producer<PackedCollection> wp = p(w);
		Producer<PackedCollection> bp = p(b);

		DefaultGradientPropagation propagation =
				DefaultGradientPropagation.create("frozen", in -> c(in).multiply(wp).add(bp), wp, bp);
		propagation.setParameterUpdate(ParameterUpdate.scaled(LEARNING_RATE));
		Assert.assertFalse(propagation.isFrozen(0));
		Assert.assertFalse(propagation.isFrozen(1));

		propagation.setParameterUpdate(ParameterUpdate.scaled(LEARNING_RATE).excluding(List.of(w)));
		Assert.assertTrue(propagation.isFrozen(0));
		Assert.assertFalse(propagation.isFrozen(1));
		propagation.propagate(p(upstream()), p(input()), null).get().run();

		for (int i = 0; i < SIZE; i++) {
			Assert.assertEquals(weight[i], w.toDouble(i), 0.0);
			Assert.assertEquals(bias[i] - LEARNING_RATE * g[i], b.toDouble(i), 1e-6);
		}
	}

	/**
	 * A weight that is not frozen and has no {@link ParameterUpdate} is still rejected when the
	 * backward pass is built.
	 */
	@Test(timeout = 60000)
	public void trainableWeightWithoutAnUpdateIsRejected() {
		Producer<PackedCollection> wp = p(pack(0.5, -2.0, 1.0, 3.0));
		Producer<PackedCollection> bp = p(pack(0.1, 0.2, -0.3, 0.4));
		DefaultGradientPropagation propagation =
				DefaultGradientPropagation.create("missing", in -> c(in).multiply(wp).add(bp), wp, bp);

		try {
			propagation.propagate(p(upstream()), p(input()), null);
			Assert.fail("a trainable weight without a ParameterUpdate must be rejected");
		} catch (IllegalArgumentException expected) {
			Assert.assertEquals("No ParameterUpdate for weights", expected.getMessage());
		}
	}

	/**
	 * A frozen earlier weight is never updated, so a gradient that reads it need not be stored
	 * first: for {@code y = x * w1 * w2} the gradient of {@code w2} reads {@code w1}, which counts
	 * as a read only while {@code w1} is trainable.
	 */
	@Test(timeout = 60000)
	public void readingAFrozenEarlierWeightIsHarmless() {
		PackedCollection first = pack(1.0, 2.0, 3.0, 4.0);
		Producer<PackedCollection> w1 = p(first);
		Producer<PackedCollection> w2 = p(pack(-1.0, 0.5, 2.0, 1.5));
		Producer<PackedCollection> x = p(input());
		Producer<PackedCollection> g = p(upstream());

		DefaultGradientPropagation factors =
				DefaultGradientPropagation.create("product", in -> c(in).multiply(w1).multiply(w2), w1, w2);
		factors.setParameterUpdate(ParameterUpdate.scaled(LEARNING_RATE));
		Assert.assertTrue(factors.readsEarlierWeight(g, x, 1));

		factors.setParameterUpdate(ParameterUpdate.scaled(LEARNING_RATE).excluding(List.of(first)));
		Assert.assertFalse(factors.readsEarlierWeight(g, x, 1));
	}

	/**
	 * An update {@link ParameterUpdate#excluding excluding} some data is not applied to that data
	 * or to any view of it at any depth, is applied to the rest of the memory a frozen view views,
	 * and sees data added to the excluded collection after it was created.
	 */
	@Test(timeout = 60000)
	public void excludingFreezesViewsButNotWhatTheyView() {
		PackedCollection root = new PackedCollection(shape(4, 4));
		PackedCollection view = root.range(shape(8), 4);
		PackedCollection nested = view.range(shape(2), 2);
		PackedCollection other = new PackedCollection(shape(4));
		List<PackedCollection> frozen = new ArrayList<>();
		ParameterUpdate<PackedCollection> update = ParameterUpdate.scaled(LEARNING_RATE).excluding(frozen);

		Assert.assertTrue(ParameterUpdate.scaled(LEARNING_RATE).isAppliedTo(root));
		Assert.assertTrue(update.isAppliedTo(root));
		Assert.assertTrue(update.isAppliedTo(nested));

		frozen.add(view);
		Assert.assertFalse(update.isAppliedTo(view));
		Assert.assertFalse("a view of frozen data is frozen", update.isAppliedTo(nested));
		Assert.assertTrue("freezing a view must not freeze what it views", update.isAppliedTo(root));
		Assert.assertTrue(update.isAppliedTo(other));

		frozen.clear();
		frozen.add(root);
		Assert.assertFalse(update.isAppliedTo(root));
		Assert.assertFalse(update.isAppliedTo(view));
		Assert.assertFalse(update.isAppliedTo(nested));
		Assert.assertTrue(update.isAppliedTo(other));
		Assert.assertFalse("excluding again must keep the earlier exclusion",
				update.excluding(List.of(other)).isAppliedTo(root));
		Assert.assertFalse(update.excluding(List.of(other)).isAppliedTo(other));
	}

	/**
	 * {@link DefaultGradientPropagation#enableDiagnosticGrad} adds two assignments to the backward
	 * pass, the full input Jacobian and the copy of the upstream gradient, and changes nothing the
	 * pass delivers: on {@code y = x * w + b} the input gradient is {@code g * w} and the weights move
	 * by the same step whether or not it is set.
	 */
	@Test(timeout = 60000)
	public void diagnosticGradientLeavesTheResultUnchanged() {
		boolean original = DefaultGradientPropagation.enableDiagnosticGrad;
		int[] operations = new int[2];

		try {
			for (boolean diagnostic : new boolean[] { false, true }) {
				DefaultGradientPropagation.enableDiagnosticGrad = diagnostic;

				PackedCollection w = pack(0.5, -2.0, 1.0, 3.0);
				PackedCollection b = pack(0.1, 0.2, -0.3, 0.4);
				double[] weight = w.doubleStream().toArray();
				double[] bias = b.doubleStream().toArray();
				double[] x = input().doubleStream().toArray();
				double[] g = upstream().doubleStream().toArray();
				Producer<PackedCollection> wp = p(w);
				Producer<PackedCollection> bp = p(b);
				PackedCollection received = new PackedCollection(shape(SIZE));

				DefaultGradientPropagation propagation = DefaultGradientPropagation.create("diagnostic",
						in -> c(in).multiply(wp).add(bp), ParameterUpdate.scaled(LEARNING_RATE), wp, bp);
				OperationList pass = (OperationList) propagation.propagate(p(upstream()), p(input()),
						in -> a("receive", traverseEach(p(received)), traverseEach(in)));
				operations[diagnostic ? 1 : 0] = pass.size();
				pass.get().run();

				for (int i = 0; i < SIZE; i++) {
					Assert.assertEquals(g[i] * weight[i], received.toDouble(i), 1e-6);
					Assert.assertEquals(weight[i] - LEARNING_RATE * g[i] * x[i], w.toDouble(i), 1e-6);
					Assert.assertEquals(bias[i] - LEARNING_RATE * g[i], b.toDouble(i), 1e-6);
				}

				propagation.destroy();
			}
		} finally {
			DefaultGradientPropagation.enableDiagnosticGrad = original;
		}

		Assert.assertEquals("diagnostic assignments", operations[0] + 2, operations[1]);
	}

	/**
	 * Runs one backward pass of the operator over {@link #input()} with {@link #upstream()} as the
	 * upstream gradient, applying plain gradient descent to both weights.
	 *
	 * @param operator the forward operator of the layer
	 * @param first    the first weight
	 * @param second   the second weight
	 */
	private void step(Factor<PackedCollection> operator,
					  Producer<PackedCollection> first, Producer<PackedCollection> second) {
		DefaultGradientPropagation propagation = DefaultGradientPropagation.create(
				"step", operator, ParameterUpdate.scaled(LEARNING_RATE), first, second);
		propagation.propagate(p(upstream()), p(input()), null).get().run();
	}

	/**
	 * Returns the input to every layer.
	 *
	 * @return a new collection of {@link #SIZE} input values
	 */
	private PackedCollection input() {
		return pack(0.5, -1.5, 2.0, 1.0);
	}

	/**
	 * Returns the upstream gradient pushed into every layer.
	 *
	 * @return a new collection of {@link #SIZE} gradient values
	 */
	private PackedCollection upstream() {
		return pack(1.0, 0.25, -0.5, 2.0);
	}
}
