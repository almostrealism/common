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
import org.almostrealism.graph.CachedStateCell;
import org.almostrealism.graph.Cell;
import org.almostrealism.layers.CellularLayer;
import org.almostrealism.layers.ParameterUpdate;
import org.almostrealism.model.AccumulationBlock;
import org.almostrealism.model.Block;
import org.almostrealism.model.BranchBlock;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.DefaultBlock;
import org.almostrealism.model.Model;
import org.almostrealism.model.SequentialBlock;
import org.almostrealism.util.ModelTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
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
	 * The main half of a split may be the one whose gradient arrives first: the other half's gradient,
	 * which arrives later, is still part of the one sum sent upstream.
	 */
	@Test(timeout = 5 * 60000)
	public void splitAcceptsGradientAfterTheMainPiece() {
		assertSplitGradient(1, 51);
	}

	/**
	 * A split of which no half is the main path, so that its main path delivers no gradient at all,
	 * still sends the gradients of both halves upstream.
	 */
	@Test(timeout = 5 * 60000)
	public void splitWithoutMainPieceDeliversEveryGradient() {
		assertSplitGradient(-1, 53);
	}

	/**
	 * A value read by two consumers downstream of a split is a {@link BranchBlock} fed by another one,
	 * whichever half it belongs to and whichever half is the main path. The split sends its sum upstream
	 * only after the inner branch has sent its own, so the projection trains on the whole gradient.
	 */
	@Test(timeout = 5 * 60000)
	public void nestedBranchesDeliverTheWholeGradient() {
		for (int mainHalf = -1; mainHalf < 2; mainHalf++) {
			TraversalPolicy shape = shape(SIZE);
			List<PackedCollection> captured = new ArrayList<>();
			Model model = new Model(shape, gradientRecorder(captured));
			SequentialBlock context = new SequentialBlock(shape);
			model.addInput(context);

			PackedCollection weights = randomWeights(new Random(71));
			List<Block> halves = projectHalves(context.branch(), weights, mainHalf);
			Block second = halves.get(1);
			Block repeated = second.branch();

			SequentialBlock main = model.sequential();
			main.add(compose("b1", repeated, (in, other) -> multiply(in, other)));
			main.add(compose("a", halves.get(0), (in, other) -> multiply(in, other)));
			main.add(compose("b2", second, (in, other) -> multiply(in, other)));

			assertRecordedGradient(model, weights, captured, new Random(72), 2);
		}
	}

	/**
	 * A {@link BranchBlock} inside a child of an {@link AccumulationBlock} delivers its sum before the
	 * accumulation block sends its own upstream: for {@code y = W x} and {@code out = y * y + y}, the
	 * weight receives {@code g[i] (2 y[i] + 1) x[j]}.
	 */
	@Test(timeout = 5 * 60000)
	public void branchWithinParallelBlockDeliversItsGradient() {
		TraversalPolicy shape = shape(SIZE);
		Random random = new Random(81);
		PackedCollection weights = randn(shape(SIZE, SIZE), 0.0, 1.0, random).evaluate();
		PackedCollection x = randn(shape, 0.0, 1.0, random).evaluate();
		PackedCollection g = randn(shape, 0.0, 1.0, random).evaluate();

		List<PackedCollection> captured = new ArrayList<>();
		CompiledModel compiled = squarePlusIdentity(weights, captured).compile(true, true);
		try {
			compiled.forward(x);
			compiled.backward(g);

			Assert.assertEquals("recorded gradients", 1, captured.size());
			for (int i = 0; i < SIZE; i++) {
				double y = 0.0;
				for (int j = 0; j < SIZE; j++) {
					y += weights.toDouble(i * SIZE + j) * x.toDouble(j);
				}
				for (int j = 0; j < SIZE; j++) {
					Assert.assertEquals("dL/dW[" + i + "][" + j + "]",
							g.toDouble(i) * (2 * y + 1) * x.toDouble(j),
							captured.get(0).toDouble(i * SIZE + j), TOLERANCE);
				}
			}
		} finally {
			compiled.destroy();
		}
	}

	/**
	 * An {@link AccumulationBlock} on the main path of a {@link BranchBlock} delivers its sum before the
	 * branch sends its own upstream: for {@code y = W x} and {@code out = (y + y) * y}, the weight
	 * receives {@code 4 g[i] y[i] x[j]}, which only the sum of both contributions to the branch gives.
	 */
	@Test(timeout = 5 * 60000)
	public void parallelBlockWithinBranchDeliversItsGradient() {
		TraversalPolicy shape = shape(SIZE);
		Random random = new Random(85);
		PackedCollection weights = randn(shape(SIZE, SIZE), 0.0, 1.0, random).evaluate();
		PackedCollection x = randn(shape, 0.0, 1.0, random).evaluate();
		PackedCollection g = randn(shape, 0.0, 1.0, random).evaluate();

		SequentialBlock body = new SequentialBlock(shape);
		Block factor = body.branch();
		body.add(new AccumulationBlock(shape, List.of(new SequentialBlock(shape), new SequentialBlock(shape))));
		body.add(compose("product", factor, (in, other) -> multiply(in, other)));

		List<PackedCollection> captured = new ArrayList<>();
		Model model = new Model(shape, gradientRecorder(captured));
		model.add(dense(weights));
		model.add(body);

		CompiledModel compiled = model.compile(true, true);
		try {
			compiled.forward(x);
			compiled.backward(g);

			Assert.assertEquals("recorded gradients", 1, captured.size());
			for (int i = 0; i < SIZE; i++) {
				double y = 0.0;
				for (int j = 0; j < SIZE; j++) {
					y += weights.toDouble(i * SIZE + j) * x.toDouble(j);
				}
				for (int j = 0; j < SIZE; j++) {
					Assert.assertEquals("dL/dW[" + i + "][" + j + "]",
							4 * g.toDouble(i) * y * x.toDouble(j),
							captured.get(0).toDouble(i * SIZE + j), TOLERANCE);
				}
			}
		} finally {
			compiled.destroy();
		}
	}

	/**
	 * The accumulators of an {@link AccumulationBlock} and of a {@link BranchBlock} within it are
	 * cleared once they have sent their sums upstream, so a second backward step with the same output
	 * gradient records the same weight gradient as the first rather than the sum of the two.
	 */
	@Test(timeout = 5 * 60000)
	public void parallelBlockGradientIsClearedBetweenSteps() {
		TraversalPolicy shape = shape(SIZE);
		Random random = new Random(91);
		PackedCollection weights = randn(shape(SIZE, SIZE), 0.0, 1.0, random).evaluate();
		PackedCollection x = randn(shape, 0.0, 1.0, random).evaluate();
		PackedCollection g = randn(shape, 0.0, 1.0, random).evaluate();

		List<PackedCollection> captured = new ArrayList<>();
		CompiledModel compiled = squarePlusIdentity(weights, captured).compile(true, true);
		try {
			compiled.forward(x);
			compiled.backward(g);
			Assert.assertEquals("recorded gradients", 1, captured.size());
			double[] first = captured.get(0).doubleStream().toArray();
			Assert.assertTrue("gradient is trivially zero",
					Arrays.stream(first).anyMatch(value -> Math.abs(value) > 1e-3));

			compiled.forward(x);
			compiled.backward(g);
			Assert.assertArrayEquals("second step", first, captured.get(0).doubleStream().toArray(), TOLERANCE);
		} finally {
			compiled.destroy();
		}
	}

	/**
	 * Compiling a model again builds another backward pass over the same branches, which is accepted
	 * and delivers the whole gradient. The recorder holds one buffer for every pass that is built, so
	 * the unused one of the first compilation is dropped before the second.
	 */
	@Test(timeout = 5 * 60000)
	public void splitAcceptsASecondCompilation() {
		TraversalPolicy shape = shape(SIZE);
		List<PackedCollection> captured = new ArrayList<>();
		Model model = new Model(shape, gradientRecorder(captured));
		SequentialBlock context = new SequentialBlock(shape);
		model.addInput(context);

		PackedCollection weights = randomWeights(new Random(61));
		attendToProjection(model, context.branch(), weights);

		model.compile(true, true);
		Assert.assertEquals("gradients wired by the first compilation", 1, captured.size());
		captured.clear();
		assertRecordedGradient(model, weights, captured, new Random(62));
	}

	/**
	 * A consumer appended to a branch after the model was compiled contributes to the next backward pass
	 * that is built, alongside the consumers that contributed to the first one.
	 */
	@Test(timeout = 5 * 60000)
	public void consumerAppendedAfterCompilationContributes() {
		TraversalPolicy shape = shape(SIZE);
		List<PackedCollection> captured = new ArrayList<>();
		Model model = new Model(shape, gradientRecorder(captured));
		SequentialBlock context = new SequentialBlock(shape);
		model.addInput(context);

		PackedCollection weights = randomWeights(new Random(91));
		List<Block> halves = projectHalves(context.branch(), weights, 0);
		BranchBlock second = new BranchBlock(shape);
		halves.get(1).andThen(second);

		SequentialBlock main = model.sequential();
		main.add(compose("a", halves.get(0), (in, other) -> multiply(in, other)));
		main.add(compose("b1", second.append(new SequentialBlock(shape)),
				(in, other) -> multiply(in, other)));
		model.compile(true, true);
		Assert.assertEquals("gradients wired by the first compilation", 1, captured.size());
		captured.clear();

		main.add(compose("b2", second.append(new SequentialBlock(shape)),
				(in, other) -> multiply(in, other)));
		assertRecordedGradient(model, weights, captured, new Random(92), 2);
	}

	/**
	 * Gradients pushed outside any larger backward pass each form a pass of their own: the sum is sent
	 * upstream once for each push, and is cleared in between, whichever of the children and the main
	 * path the gradient comes from and however often each contributes.
	 */
	@Test(timeout = 5 * 60000)
	public void separatePushesAreSeparatePasses() {
		TraversalPolicy shape = shape(SIZE);
		BranchBlock split = new BranchBlock(shape);

		try (PackedCollection grad = new PackedCollection(shape).fill(1.0);
				PackedCollection received = new PackedCollection(shape)) {
			split.getBackward().setReceptor(in ->
					a("receive", p(received.each()), add(p(received.each()), in)));
			SequentialBlock first = split.append(new SequentialBlock(shape));
			SequentialBlock second = split.append(new SequentialBlock(shape));

			List<Block> order = List.of(split, first, second, split, first);
			for (int i = 0; i < order.size(); i++) {
				order.get(i).getBackward().push(cp(grad)).get().run();
				for (int j = 0; j < SIZE; j++) {
					Assert.assertEquals("received after push " + i, i + 1.0, received.toDouble(j), TOLERANCE);
				}
			}
		} finally {
			split.destroy();
		}
	}

	/**
	 * A composed layer pushes one gradient into its auxiliary branch and another into its main input.
	 * When both come from one {@link BranchBlock}, the block sends their sum upstream once, even when
	 * the layer's backward cell is pushed on its own rather than as part of a chain.
	 */
	@Test(timeout = 5 * 60000)
	public void composedLayerPushedAloneSendsOneSum() {
		TraversalPolicy shape = shape(SIZE);
		BranchBlock split = new BranchBlock(shape);
		int[] deliveries = new int[1];

		try (PackedCollection x = randn(shape, 0.0, 1.0, new Random(93)).evaluate();
				PackedCollection grad = randn(shape, 0.0, 1.0, new Random(94)).evaluate();
				PackedCollection received = new PackedCollection(shape)) {
			split.getBackward().setReceptor(in -> {
				deliveries[0]++;
				return a("receive", p(received.each()), in);
			});

			SequentialBlock aux = split.append(new SequentialBlock(shape));
			SequentialBlock main = split.append(new SequentialBlock(shape));
			CellularLayer product = compose("product", aux, (in, other) -> multiply(in, other)).apply(shape);
			main.add(product);

			split.getForward().push(cp(x)).get().run();
			product.getBackward().push(cp(grad)).get().run();

			Assert.assertEquals("sums sent upstream", 1, deliveries[0]);
			for (int j = 0; j < SIZE; j++) {
				Assert.assertEquals("gradient " + j, 2.0 * x.toDouble(j) * grad.toDouble(j),
						received.toDouble(j), TOLERANCE);
			}
		} finally {
			split.destroy();
		}
	}

	/**
	 * A parallel block none of whose children has a backward cell still sends its sum, which is zero,
	 * upstream once, so whatever precedes the block takes part in the pass.
	 */
	@Test(timeout = 5 * 60000)
	public void parallelBlockWithoutContributorsSendsZero() {
		TraversalPolicy shape = shape(SIZE);
		Block forwardOnly = new DefaultBlock(shape, shape, Cell.of((in, next) -> next.push(in)), null);
		AccumulationBlock block = new AccumulationBlock(shape, List.of(forwardOnly));
		int[] deliveries = new int[1];

		try (PackedCollection grad = new PackedCollection(shape).fill(1.0);
				PackedCollection received = new PackedCollection(shape).fill(7.0)) {
			block.getBackward().setReceptor(in -> {
				deliveries[0]++;
				return a("receive", p(received.each()), in);
			});
			block.getBackward().push(cp(grad)).get().run();

			Assert.assertEquals("sums sent upstream", 1, deliveries[0]);
			Assert.assertArrayEquals(new double[SIZE], received.toArray(), 0.0);
		} finally {
			block.destroy();
		}
	}

	/**
	 * A branch whose sum, once sent upstream, is pushed back into one of its own children forms a cycle
	 * in the backward graph: building the pass is refused rather than ordering the release of the sum
	 * before its own contribution. The refusal leaves no pass open, so once the cycle is removed the next
	 * push forms a pass of its own and sends its sum upstream exactly once.
	 */
	@Test(timeout = 5 * 60000)
	public void cyclicBackwardGraphIsRejected() {
		TraversalPolicy shape = shape(SIZE);
		BranchBlock split = new BranchBlock(shape);

		try (PackedCollection grad = new PackedCollection(shape).fill(1.0);
				PackedCollection received = new PackedCollection(shape)) {
			SequentialBlock child = split.append(new SequentialBlock(shape));
			split.getBackward().setReceptor(in -> child.getBackward().push(in));

			try {
				split.getBackward().push(cp(grad));
				Assert.fail("a cycle in the backward graph was accepted");
			} catch (IllegalStateException expected) {
				Assert.assertTrue(expected.getMessage(), expected.getMessage().contains("contributes to itself"));
			}

			split.getBackward().setReceptor(in ->
					a("receive", p(received.each()), add(p(received.each()), in)));
			child.getBackward().push(cp(grad)).get().run();
			for (int j = 0; j < SIZE; j++) {
				Assert.assertEquals("received after the cycle is removed", 1.0, received.toDouble(j), TOLERANCE);
			}
		} finally {
			split.destroy();
		}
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
	 * Reads the private buffers of the {@link CachedStateCell} that accumulates the gradient of a
	 * {@link BranchBlock} by reflection, so the test can assert that an inference-only branch never
	 * allocates either of them.
	 *
	 * @param block the branch to inspect
	 * @return the cell's cached value, or else its output value, or {@code null} if neither has been
	 *         allocated
	 */
	private PackedCollection gradientBuffer(BranchBlock block) throws Exception {
		Object accumulator = block.getBackward();
		Object cached = cachedStateField("cachedValue").get(accumulator);
		Object output = cachedStateField("outValue").get(accumulator);
		return (PackedCollection) (cached != null ? cached : output);
	}

	/**
	 * Returns an accessible private field of {@link CachedStateCell}.
	 *
	 * @param name the name of the field
	 * @return the field
	 */
	private Field cachedStateField(String name) throws Exception {
		Field field = CachedStateCell.class.getDeclaredField(name);
		field.setAccessible(true);
		return field;
	}

	/**
	 * Projects {@code branch} with {@code weights}, splits the projection into halves, and multiplies
	 * the main chain of {@code model} by each half in turn.
	 *
	 * <p>The first half stays on the branch's own chain and the second is a child of the split. The main
	 * chain reads the first half first, so its backward pass reaches the first half last.</p>
	 *
	 * @param model   the model whose main chain reads the halves
	 * @param branch  the branch of the auxiliary input to project
	 * @param weights the {@code (2 SIZE, SIZE)} projection
	 */
	private void attendToProjection(Model model, SequentialBlock branch, PackedCollection weights) {
		attendToProjection(model, branch, weights, 0);
	}

	/**
	 * As {@link #attendToProjection(Model, SequentialBlock, PackedCollection)}, with a choice of the
	 * half that stays on the branch's own chain.
	 *
	 * @param model    the model whose main chain reads the halves
	 * @param branch   the branch of the auxiliary input to project
	 * @param weights  the {@code (2 SIZE, SIZE)} projection
	 * @param mainHalf the index of the half that is the main path of the split, or {@code -1} for none
	 */
	private void attendToProjection(Model model, SequentialBlock branch, PackedCollection weights,
									int mainHalf) {
		List<Block> halves = projectHalves(branch, weights, mainHalf);

		SequentialBlock main = model.sequential();
		main.add(compose("a", halves.get(0), (in, other) -> multiply(in, other)));
		main.add(compose("b", halves.get(1), (in, other) -> multiply(in, other)));
	}

	/**
	 * Projects {@code branch} with {@code weights} and splits the projection into halves.
	 *
	 * @param branch   the branch of the auxiliary input to project
	 * @param weights  the {@code (2 SIZE, SIZE)} projection
	 * @param mainHalf the index of the half that is the main path of the split, or {@code -1} for none
	 * @return the two halves, each of shape {@code (SIZE)}
	 */
	private List<Block> projectHalves(SequentialBlock branch, PackedCollection weights, int mainHalf) {
		branch.add(dense(weights));
		branch.reshape(2, SIZE);
		List<Block> halves = branch.split(shape(1, SIZE), mainHalf);
		return List.of(halves.get(0).reshape(SIZE), halves.get(1).reshape(SIZE));
	}

	/**
	 * Asserts that the projection trains on its whole gradient when the given half is the main path of
	 * the split.
	 *
	 * @param mainHalf the index of the half that is the main path of the split, or {@code -1} for none
	 * @param seed     the seed of the weights; the inputs use the next one
	 */
	private void assertSplitGradient(int mainHalf, int seed) {
		TraversalPolicy shape = shape(SIZE);
		List<PackedCollection> captured = new ArrayList<>();
		Model model = new Model(shape, gradientRecorder(captured));
		SequentialBlock context = new SequentialBlock(shape);
		model.addInput(context);

		PackedCollection weights = randomWeights(new Random(seed));
		attendToProjection(model, context.branch(), weights, mainHalf);
		assertRecordedGradient(model, weights, captured, new Random(seed + 1));
	}

	/**
	 * Builds {@code out = y * y + y} for {@code y = W x}: a dense projection followed by an
	 * {@link AccumulationBlock} of two children, one of which squares its input through a
	 * {@link BranchBlock}.
	 *
	 * @param weights  the {@code (SIZE, SIZE)} projection
	 * @param captured the list the model's update records into
	 * @return the model
	 */
	private Model squarePlusIdentity(PackedCollection weights, List<PackedCollection> captured) {
		TraversalPolicy shape = shape(SIZE);
		SequentialBlock square = new SequentialBlock(shape);
		Block factor = square.branch();
		square.add(compose("square", factor, (in, other) -> multiply(in, other)));

		Model model = new Model(shape, gradientRecorder(captured));
		model.add(dense(weights));
		model.add(new AccumulationBlock(shape, List.of(square, new SequentialBlock(shape))));
		return model;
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
		assertRecordedGradient(model, weights, captured, random, 1);
	}

	/**
	 * As {@link #assertRecordedGradient(Model, PackedCollection, List, Random)}, for a main chain that
	 * reads the second half {@code power} times: the analytic gradient is that of
	 * {@code sum(x * a * b^power * g)}.
	 *
	 * @param model    the model whose main chain reads the halves
	 * @param weights  the projection, as it was before the pass
	 * @param captured the list the model's update records into
	 * @param random   the source of the inputs and the output gradient
	 * @param power    how many times the main chain reads the second half
	 */
	private void assertRecordedGradient(Model model, PackedCollection weights,
										List<PackedCollection> captured, Random random, int power) {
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
				double b = projection[k + SIZE];
				double other = i < SIZE ? Math.pow(b, power)
						: projection[k] * power * Math.pow(b, power - 1);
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
