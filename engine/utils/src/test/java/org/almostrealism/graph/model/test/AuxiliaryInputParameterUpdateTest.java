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

package org.almostrealism.graph.model.test;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.ParameterUpdate;
import org.almostrealism.model.AccumulationBlock;
import org.almostrealism.model.Block;
import org.almostrealism.model.BranchBlock;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.model.ParallelBlock;
import org.almostrealism.model.SequentialBlock;
import org.almostrealism.util.ModelTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Verifies that the {@link ParameterUpdate} of a {@link Model} reaches a weight computed on a
 * branch of an auxiliary input, the way the key/value projection of cross-attention is.
 *
 * <p>Each model has the shape of cross-attention's context path: a dense weight {@code W} of shape
 * {@code (2 SIZE, SIZE)} projects the auxiliary input {@code c} on a branch, the projection is split
 * into halves {@code a = W[0:SIZE] c} and {@code b = W[SIZE:2 SIZE] c}, and the main chain reads each
 * half as a composed operand, computing {@code out = x * a * b}. The composed operands are the split
 * halves, which carry no weight, so the only route by which the update reaches {@code W} is the one
 * under test: {@link Model#setParameterUpdate} to the auxiliary input, and {@link BranchBlock} to its
 * children.</p>
 *
 * <p>For {@code L = sum(out * g)} the gradient is {@code dL/dW[i][j] = g[i] x[i] b[i] c[j]} for the
 * first half and {@code g[k] x[k] a[k] c[j]} with {@code k = i - SIZE} for the second. The update is
 * a {@link ModelTestFeatures#gradientRecorder(List) recorder}, so a weight the update never reached
 * records nothing.</p>
 */
public class AuxiliaryInputParameterUpdateTest extends TestSuiteBase implements ModelTestFeatures {
	/** Size of the main input, the auxiliary input and each half of the projection. */
	private static final int SIZE = 5;

	/** Tolerance on each element of the recorded gradient. */
	private static final double TOLERANCE = 1e-5;

	/**
	 * An update installed with {@link Model#setParameterUpdate} after the auxiliary input and its
	 * branch are built replaces the update the model was constructed with, on the auxiliary input as
	 * well as on the main chain.
	 */
	@Test(timeout = 5 * 60000)
	public void replacedUpdateReachesAuxiliaryBranch() {
		TraversalPolicy shape = shape(SIZE);
		Model model = new Model(shape, ParameterUpdate.disabled());
		SequentialBlock context = new SequentialBlock(shape);
		model.addInput(context);

		PackedCollection weights = randomWeights(new Random(11));
		attendToProjection(model, context.branch(), weights);

		List<PackedCollection> captured = new ArrayList<>();
		model.setParameterUpdate(gradientRecorder(captured));

		assertRecordedGradient(model, weights, captured, new Random(12));
	}

	/**
	 * A {@link BranchBlock} added to an auxiliary input that already holds an update passes it to
	 * the children it already has, so a weight added inside such a child afterwards trains.
	 */
	@Test(timeout = 5 * 60000)
	public void branchPassesUpdateToExistingChildren() {
		TraversalPolicy shape = shape(SIZE);
		List<PackedCollection> captured = new ArrayList<>();
		Model model = new Model(shape, gradientRecorder(captured));
		SequentialBlock context = new SequentialBlock(shape);
		model.addInput(context);

		PackedCollection weights = randomWeights(new Random(21));
		attendToProjection(model, context.branch(), weights);

		assertRecordedGradient(model, weights, captured, new Random(22));
	}

	/**
	 * A child appended to a {@link BranchBlock} that already holds an update inherits it, so a weight
	 * added inside that child afterwards trains.
	 */
	@Test(timeout = 5 * 60000)
	public void childAppendedAfterUpdateInheritsIt() {
		TraversalPolicy shape = shape(SIZE);
		List<PackedCollection> captured = new ArrayList<>();
		Model model = new Model(shape, gradientRecorder(captured));
		SequentialBlock context = new SequentialBlock(shape);
		model.addInput(context);

		BranchBlock split = new BranchBlock(shape);
		context.add(split);
		SequentialBlock branch = split.append(new SequentialBlock(shape));

		PackedCollection weights = randomWeights(new Random(31));
		attendToProjection(model, branch, weights);

		assertRecordedGradient(model, weights, captured, new Random(32));
	}

	/**
	 * An auxiliary input every consumer reads on its own branch, with nothing on the input's own chain,
	 * passes the sum of the branches' gradients to the weight before the branches, in one update. The
	 * main chain computes {@code out = x * (W c) * (W c)}, so {@code dL/dW[i][j] = 2 g[i] x[i] (W c)[i] c[j]}.
	 * A second pass gives the same gradient, so nothing of the first remains accumulated.
	 */
	@Test(timeout = 5 * 60000)
	public void inputReadOnlyThroughBranchesReceivesTheSumOfTheirGradients() {
		TraversalPolicy shape = shape(SIZE);
		List<PackedCollection> captured = new ArrayList<>();
		Model model = new Model(shape, gradientRecorder(captured));
		SequentialBlock projection = new SequentialBlock(shape);
		model.addInput(projection);

		Random random = new Random(51);
		PackedCollection weights = randn(shape(SIZE, SIZE), 0.0, 1.0, random).evaluate();
		projection.add(dense(weights));

		SequentialBlock main = model.sequential();
		main.add(compose("first", projection.branch(), (in, other) -> multiply(in, other)));
		main.add(compose("second", projection.branch(), (in, other) -> multiply(in, other)));

		assertPowerGradient(model, weights, captured, random, 2);
	}

	/**
	 * Branch points nested inside a branch, none of whose main flows any consumer reads, still pass
	 * every gradient to the weight before them. The auxiliary input {@code a = W c} is read on one
	 * branch directly and on a second branch that is itself read only through two branches of its
	 * own, so the main chain computes {@code out = x * a * a * a} and
	 * {@code dL/dW[i][j] = 3 g[i] x[i] a[i]^2 c[j]}. Completing the outer branch point must first
	 * complete the inner sequence, last branch point first, or the inner gradients would be lost.
	 * A second pass gives the same gradient, so nothing of the first remains accumulated.
	 */
	@Test(timeout = 5 * 60000)
	public void nestedBranchPointsReadOnlyThroughBranchesReleaseTheirGradients() {
		TraversalPolicy shape = shape(SIZE);
		List<PackedCollection> captured = new ArrayList<>();
		Model model = new Model(shape, gradientRecorder(captured));
		SequentialBlock projection = new SequentialBlock(shape);
		model.addInput(projection);

		Random random = new Random(61);
		PackedCollection weights = randn(shape(SIZE, SIZE), 0.0, 1.0, random).evaluate();
		projection.add(dense(weights));

		SequentialBlock inner = projection.branch();
		SequentialBlock main = model.sequential();
		main.add(compose("outer", projection.branch(), (in, other) -> multiply(in, other)));
		main.add(compose("innerFirst", inner.branch(), (in, other) -> multiply(in, other)));
		main.add(compose("innerSecond", inner.branch(), (in, other) -> multiply(in, other)));

		assertPowerGradient(model, weights, captured, random, 3);
	}

	/**
	 * Branch points inside the paths of a {@link ParallelBlock} whose combined output nothing reads
	 * still pass their gradients to the weight before the block. The auxiliary input {@code a = W c}
	 * runs into two parallel paths, each read only through a branch of its own, so no gradient is ever
	 * pushed into the block itself and the main chain computes {@code out = x * a * a}.
	 */
	@Test(timeout = 5 * 60000)
	public void parallelPathsReadOnlyThroughBranchesReleaseTheirGradients() {
		TraversalPolicy shape = shape(SIZE);
		List<PackedCollection> captured = new ArrayList<>();
		Model model = new Model(shape, gradientRecorder(captured));
		SequentialBlock projection = new SequentialBlock(shape);
		model.addInput(projection);

		Random random = new Random(71);
		PackedCollection weights = randn(shape(SIZE, SIZE), 0.0, 1.0, random).evaluate();
		projection.add(dense(weights));

		SequentialBlock first = new SequentialBlock(shape);
		SequentialBlock second = new SequentialBlock(shape);
		SequentialBlock main = model.sequential();
		main.add(compose("first", first.branch(), (in, other) -> multiply(in, other)));
		main.add(compose("second", second.branch(), (in, other) -> multiply(in, other)));
		projection.add(new AccumulationBlock(shape, List.of(first, second)));

		assertPowerGradient(model, weights, captured, random, 2);
	}

	/**
	 * A {@link BranchBlock} compiled for inference only never builds a backward pass, so it never
	 * allocates the gradient accumulation buffer that only the backward pass reads. The forward pass
	 * still runs and the block destroys cleanly even though the buffer was never created.
	 */
	@Test(timeout = 5 * 60000)
	public void inferenceDoesNotAllocateGradientBuffer() throws Exception {
		TraversalPolicy shape = shape(SIZE);
		Model model = new Model(shape, ParameterUpdate.disabled());
		SequentialBlock context = new SequentialBlock(shape);
		model.addInput(context);

		BranchBlock split = new BranchBlock(shape);
		context.add(split);
		SequentialBlock branch = split.append(new SequentialBlock(shape));

		PackedCollection weights = randomWeights(new Random(41));
		attendToProjection(model, branch, weights);

		Random random = new Random(42);
		PackedCollection x = randn(shape, 0.0, 1.0, random).evaluate();
		PackedCollection c = randn(shape, 0.0, 1.0, random).evaluate();

		CompiledModel compiled = model.compile(false);
		try {
			PackedCollection output = compiled.forward(x, c);
			Assert.assertEquals(SIZE, output.getShape().getTotalSize());
			Assert.assertNull("inference-only branch allocated a gradient buffer",
					gradientBuffer(split));
		} finally {
			compiled.destroy();
		}

		Assert.assertNull("gradient buffer allocated during destruction", gradientBuffer(split));
	}

	/**
	 * Reads the private gradient accumulation buffer of a {@link BranchBlock} by reflection, so the
	 * test can assert that an inference-only branch never allocates it.
	 *
	 * @param block the branch to inspect
	 * @return the branch's gradient buffer, or {@code null} if it has not been allocated
	 */
	private PackedCollection gradientBuffer(BranchBlock block) throws Exception {
		Field field = BranchBlock.class.getDeclaredField("gradient");
		field.setAccessible(true);
		return (PackedCollection) field.get(block);
	}

	/**
	 * Projects {@code branch} with {@code weights}, splits the projection into halves, and multiplies
	 * the main chain of {@code model} by each half in turn.
	 *
	 * <p>As in cross-attention's key/value split, the first half stays on the branch's own chain and
	 * the second is a child of the split, so the second half's gradient is accumulated by the split and
	 * released into the projection when the first half's backward pass runs through it. The main chain
	 * reads the first half first, so its backward pass reaches the first half last.</p>
	 *
	 * @param model   the model whose main chain reads the halves
	 * @param branch  the branch of the auxiliary input to project
	 * @param weights the {@code (2 SIZE, SIZE)} projection
	 */
	private void attendToProjection(Model model, SequentialBlock branch, PackedCollection weights) {
		branch.add(dense(weights));
		branch.reshape(2, SIZE);
		List<Block> halves = branch.split(shape(1, SIZE), 0);
		Block a = halves.get(0).reshape(SIZE);
		Block b = halves.get(1).reshape(SIZE);

		SequentialBlock main = model.sequential();
		main.add(compose("a", a, (in, other) -> multiply(in, other)));
		main.add(compose("b", b, (in, other) -> multiply(in, other)));
	}

	/**
	 * Runs two forward and backward passes of a model computing {@code out = x * a^n} for
	 * {@code a = W c}, and asserts that each records exactly one gradient, that of {@code W}:
	 * {@code dL/dW[i][j] = n g[i] x[i] a[i]^(n-1) c[j]}. The second pass gives the same gradient
	 * only if nothing of the first remains accumulated.
	 *
	 * @param model    the model, whose auxiliary input is {@code c}
	 * @param weights  the {@code (SIZE, SIZE)} weight {@code W}
	 * @param captured the list the model's update records into
	 * @param random   the source of the inputs and the output gradient
	 * @param power    the number {@code n} of times the main chain reads {@code a}
	 */
	private void assertPowerGradient(Model model, PackedCollection weights,
									 List<PackedCollection> captured, Random random, int power) {
		TraversalPolicy shape = shape(SIZE);
		PackedCollection x = randn(shape, 0.0, 1.0, random).evaluate();
		PackedCollection c = randn(shape, 0.0, 1.0, random).evaluate();
		PackedCollection g = randn(shape, 0.0, 1.0, random).evaluate();

		CompiledModel compiled = model.compile(true, true);
		try {
			for (int pass = 0; pass < 2; pass++) {
				compiled.forward(x, c);
				compiled.backward(g);
				Assert.assertEquals("recorded gradients", 1, captured.size());

				double maxAbs = 0.0;
				for (int i = 0; i < SIZE; i++) {
					double projected = 0.0;
					for (int j = 0; j < SIZE; j++) {
						projected += weights.toDouble(i * SIZE + j) * c.toDouble(j);
					}

					for (int j = 0; j < SIZE; j++) {
						double expected = power * g.toDouble(i) * x.toDouble(i)
								* Math.pow(projected, power - 1) * c.toDouble(j);
						maxAbs = Math.max(maxAbs, Math.abs(expected));
						Assert.assertEquals("pass " + pass + " dL/dW[" + i + "][" + j + "]", expected,
								captured.get(0).toDouble(i * SIZE + j), TOLERANCE);
					}
				}

				Assert.assertTrue("gradient is trivially zero", maxAbs > 1e-3);
			}
		} finally {
			compiled.destroy();
		}
	}

	/**
	 * Creates the {@code (2 SIZE, SIZE)} dense weight of the branch.
	 *
	 * @param random the source of the values
	 * @return the weight
	 */
	private PackedCollection randomWeights(Random random) {
		return randn(shape(2 * SIZE, SIZE), 0.0, 1.0, random).evaluate();
	}

	/**
	 * Runs one forward and backward pass and asserts that exactly one gradient, the projection's,
	 * was recorded and that it equals the analytic gradient of {@code sum(x * a * b * g)}.
	 *
	 * @param model    the model built by {@link #attendToProjection}
	 * @param weights  the projection, as it was before the pass
	 * @param captured the list the model's update records into
	 * @param random   the source of the inputs and the output gradient
	 */
	private void assertRecordedGradient(Model model, PackedCollection weights,
										List<PackedCollection> captured, Random random) {
		TraversalPolicy shape = shape(SIZE);
		PackedCollection x = randn(shape, 0.0, 1.0, random).evaluate();
		PackedCollection c = randn(shape, 0.0, 1.0, random).evaluate();
		PackedCollection g = randn(shape, 0.0, 1.0, random).evaluate();

		double[] projection = new double[2 * SIZE];
		for (int i = 0; i < 2 * SIZE; i++) {
			for (int j = 0; j < SIZE; j++) {
				projection[i] += weights.toDouble(i * SIZE + j) * c.toDouble(j);
			}
		}

		CompiledModel compiled = model.compile(true, true);
		try {
			compiled.forward(x, c);
			compiled.backward(g);

			Assert.assertEquals("recorded gradients", 1, captured.size());
			PackedCollection gradient = captured.get(0);
			Assert.assertEquals(2 * SIZE * SIZE, gradient.getShape().getTotalSize());

			double maxAbs = 0.0;
			for (int i = 0; i < 2 * SIZE; i++) {
				int k = i % SIZE;
				double other = i < SIZE ? projection[k + SIZE] : projection[k];
				for (int j = 0; j < SIZE; j++) {
					double expected = g.toDouble(k) * x.toDouble(k) * other * c.toDouble(j);
					maxAbs = Math.max(maxAbs, Math.abs(expected));
					Assert.assertEquals("dL/dW[" + i + "][" + j + "]", expected,
							gradient.toDouble(i * SIZE + j), TOLERANCE);
				}
			}

			Assert.assertTrue("gradient is trivially zero", maxAbs > 1e-3);
		} finally {
			compiled.destroy();
		}
	}
}
