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

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.Cell;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.layers.BackwardPass;
import org.almostrealism.layers.CapturedGradientCell;
import org.almostrealism.layers.GradientAccumulationCell;
import org.almostrealism.model.Block;
import org.almostrealism.model.BranchBlock;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.DefaultBlock;
import org.almostrealism.model.ForwardOnlyBlock;
import org.almostrealism.model.Model;
import org.almostrealism.model.SequentialBlock;
import org.almostrealism.util.GradientRecorder;
import org.almostrealism.util.ModelTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.DoubleStream;

/**
 * Compares the gradient that composite blocks accumulate from several consumers with finite
 * differences, for every order in which those consumers can report.
 *
 * <p>Most models here project an auxiliary input {@code c} with a dense weight {@code W}, divide the
 * projection among several paths with {@link SequentialBlock#split} or {@link Block#branch()}, and
 * multiply the main chain by each path in turn. The backward pass visits the main chain in reverse, so
 * the order of the multiplications decides the order in which the paths report their gradients. The
 * only route to {@code W} is the sum of what all of them report, so a path left out of the sum, or
 * counted twice, changes the gradient of {@code W}.</p>
 *
 * <p>Every check runs the backward pass twice: a gradient left behind in an accumulation buffer by the
 * first pass would be added to the second.</p>
 */
public class BranchGradientOrderTest extends TestSuiteBase implements ModelTestFeatures {
	/** Width of the main input, the auxiliary input and every path. */
	private static final int SIZE = 3;

	/** The number of paths the projection is split into. */
	private static final int PIECES = 3;

	/** Step of the finite differences. */
	private static final double EPSILON = 1e-2;

	/** Largest difference from the finite differences, relative to the largest gradient value. */
	private static final double TOLERANCE = 2e-3;

	/** The magnitude the largest gradient value must exceed. */
	private static final double MINIMUM = 1e-2;

	/** The path a {@link BranchBlock} continues along. */
	private static final String MAIN = "main";

	/** A path that leaves a {@link BranchBlock}. */
	private static final String CHILD = "child";

	/** Every order in which three paths can be consumed. */
	private static final int[][] ORDERS = {
			{0, 1, 2}, {0, 2, 1}, {1, 0, 2}, {1, 2, 0}, {2, 0, 1}, {2, 1, 0}
	};

	/** The smallest failing case: the gradient of the main piece arrives before that of the other. */
	@Test(timeout = 5 * 60000)
	public void mainPieceArrivesFirst() {
		assertSplitGradient(0, 1, 0);
	}

	/** Two pieces with the gradient of the main piece arriving last. */
	@Test(timeout = 5 * 60000)
	public void mainPieceArrivesLast() {
		assertSplitGradient(0, 0, 1);
	}

	/** Every consumption order of three pieces, with the first of them on the main path. */
	@Test(timeout = 10 * 60000)
	public void everyOrderWithFirstPieceMain() {
		for (int[] order : ORDERS) assertSplitGradient(0, order);
	}

	/** Every consumption order of three pieces, with the last of them on the main path. */
	@Test(timeout = 10 * 60000)
	public void everyOrderWithLastPieceMain() {
		for (int[] order : ORDERS) assertSplitGradient(PIECES - 1, order);
	}

	/** The pieces that report still reach the weight when the main piece never does. */
	@Test(timeout = 5 * 60000)
	public void mainPieceNeverArrives() {
		assertSplitGradient(0, 2, 1);
	}

	/** Every piece is a branch and nothing consumes the main path of the split. */
	@Test(timeout = 5 * 60000)
	public void splitWithoutMainPiece() {
		assertSplitGradient(-1, 1, 0, 2);
	}

	/**
	 * A branch inside a piece reports to the split only once both of its own consumers have, one of
	 * which reports before the main piece of the split and the other after it.
	 */
	@Test(timeout = 5 * 60000)
	public void nestedBranchReportsAroundTheMainPiece() {
		Random random = new Random(51);
		GradientRecorder recorder = new GradientRecorder();
		PackedCollection weights = randn(shape(2 * SIZE, SIZE), 0.0, 1.0, random).evaluate();
		Model model = new Model(shape(SIZE), recorder);

		SequentialBlock context = context(model, weights, 2);
		List<Block> pieces = context.split(shape(1, SIZE), 0);
		SequentialBlock nested = pieces.get(1).branch();

		SequentialBlock main = model.sequential();
		multiplyBy(main, pieces.get(1));
		multiplyBy(main, pieces.get(0));
		multiplyBy(main, nested);

		assertWeightGradient("nested", model, recorder, weights, random);
	}

	/**
	 * A chain of branches, each feeding the next, consumed from the innermost out and from the
	 * outermost in: each must wait for the branch below it, whichever reports first.
	 */
	@Test(timeout = 5 * 60000)
	public void chainedBranches() {
		for (boolean reversed : new boolean[] { false, true }) {
			Random random = new Random(61);
			GradientRecorder recorder = new GradientRecorder();
			PackedCollection weights = randn(shape(SIZE, SIZE), 0.0, 1.0, random).evaluate();
			PackedCollection inner = randn(shape(SIZE, SIZE + 1), 0.0, 1.0, random).evaluate();
			PackedCollection outer = randn(shape(SIZE + 1, SIZE), 0.0, 1.0, random).evaluate();
			Model model = new Model(shape(SIZE), recorder);

			SequentialBlock context = new SequentialBlock(shape(SIZE));
			model.addInput(context);
			context.add(dense(weights));
			SequentialBlock first = context.branch();
			context.add(dense(outer));
			context.add(dense(inner));
			SequentialBlock second = context.branch();

			List<Block> paths = reversed ? List.of(context, second, first) : List.of(first, second, context);
			SequentialBlock main = model.sequential();
			paths.forEach(path -> multiplyBy(main, path));

			assertWeightGradient("chained", model, recorder, weights, random);
		}
	}

	/** Residual, product and two-path sum composites over one projection of the main input. */
	@Test(timeout = 5 * 60000)
	public void sequentialComposites() {
		Random random = new Random(71);
		assertComposite("residual", random, block -> block.accum(tanh(shape(SIZE))));
		assertComposite("sum", random, block -> block.accum(tanh(shape(SIZE)), square()));
		assertComposite("product", random, block -> block.product(tanh(shape(SIZE)), square()));
	}

	/**
	 * Parallel blocks whose children themselves begin with a branch, so that each child reports to
	 * the parallel block only when its own branch has been summed.
	 */
	@Test(timeout = 5 * 60000)
	public void parallelCompositesOfBranches() {
		Random random = new Random(81);
		assertComposite("parallel sum", random,
				block -> block.accum(List.of(residual(tanh(shape(SIZE))), square(), residual(square()))));
		assertComposite("parallel concatenation", random,
				block -> block.concat(List.of(square(), residual(tanh(shape(SIZE))))));
	}

	/** Parallel blocks placed inside the children of a branch and of another parallel block. */
	@Test(timeout = 5 * 60000)
	public void nestedParallelComposites() {
		Random random = new Random(91);
		assertComposite("parallel in residual", random, block ->
				block.accum((Block) accumBlocks(shape(SIZE), List.of(residual(square()), tanh(shape(SIZE))))));
		assertComposite("parallel in parallel", random, block -> block.accum(List.of(
				accumBlocks(shape(SIZE), List.of(residual(square()), tanh(shape(SIZE)))), square())));
	}

	/**
	 * Splits the projection of the auxiliary input and multiplies the main chain by the pieces.
	 *
	 * @param mainIndex the piece on the main path of the split, or {@code -1} for none
	 * @param order     the pieces to multiply by, in order; their gradients arrive in reverse
	 */
	private void assertSplitGradient(int mainIndex, int... order) {
		Random random = new Random(41);
		GradientRecorder recorder = new GradientRecorder();
		PackedCollection weights = randn(shape(PIECES * SIZE, SIZE), 0.0, 1.0, random).evaluate();
		Model model = new Model(shape(SIZE), recorder);

		List<Block> pieces = context(model, weights, PIECES).split(shape(1, SIZE), mainIndex);
		SequentialBlock main = model.sequential();
		for (int piece : order) multiplyBy(main, pieces.get(piece));

		StringBuilder label = new StringBuilder("split main=" + mainIndex + " order=");
		for (int piece : order) label.append(piece);
		assertWeightGradient(label.toString(), model, recorder, weights, random);
	}

	/**
	 * Applies a composite to a dense projection of the main input.
	 *
	 * @param label     names the composite in messages
	 * @param random    the source of values
	 * @param composite appends the composite to a chain of width {@link #SIZE}
	 */
	private void assertComposite(String label, Random random,
								 Consumer<SequentialBlock> composite) {
		GradientRecorder recorder = new GradientRecorder();
		PackedCollection weights = randn(shape(SIZE, SIZE), 0.0, 1.0, random).evaluate();
		Model model = new Model(shape(SIZE), recorder);
		SequentialBlock main = model.sequential();
		main.add(dense(weights));
		composite.accept(main);
		assertWeightGradient(label, model, recorder, weights, random);
	}

	/**
	 * A pass in which no child reports, followed by one whose first report is a child's: the second
	 * must not take that report for a continuation of the first.
	 */
	@Test(timeout = 5 * 60000)
	public void passWithoutChildrenPrecedesPassStartedByChild() {
		assertReported(List.of(List.of(MAIN), List.of(CHILD, MAIN), List.of(MAIN, CHILD)));
	}

	/** A child that reports both before and after the main path within one pass. */
	@Test(timeout = 5 * 60000)
	public void childReportsBeforeAndAfterMain() {
		assertReported(List.of(List.of(CHILD, MAIN, CHILD), List.of(CHILD, CHILD), List.of(MAIN, MAIN, CHILD)));
	}

	/**
	 * A gradient pushed into a chain on its own, outside any model, is one pass: a block of the chain
	 * whose backward cell delivers its input gradient in two parts still sends one sum upstream.
	 */
	@Test(timeout = 60000)
	public void chainPushedAloneSendsOneSum() {
		PackedCollection received = new PackedCollection(shape(SIZE));
		int[] deliveries = new int[1];

		SequentialBlock chain = new SequentialBlock(shape(SIZE));
		chain.branch();
		Cell<PackedCollection> forward = Cell.of((in, next) -> next.push(in));
		Cell<PackedCollection> backward = Cell.of((gradient, next) -> {
			OperationList parts = new OperationList("parts");
			parts.add(next.push(gradient));
			parts.add(next.push(multiply(gradient, c(10.0))));
			return parts;
		});
		chain.add(new DefaultBlock(shape(SIZE), shape(SIZE), forward, backward));
		chain.getBackward().setReceptor(gradient -> {
			deliveries[0]++;
			return a("received", p(received.each()), gradient);
		});

		chain.getBackward().push(c(shape(SIZE), 1.0, 2.0, 3.0)).get().run();
		Assert.assertEquals("the pass must deliver one sum", 1, deliveries[0]);
		Assert.assertArrayEquals(new double[] { 11.0, 22.0, 33.0 }, received.toArray(), 1e-6);
	}

	/**
	 * A chain whose first block has no backward cell cannot deliver the gradient of its input. A model
	 * asked to return that gradient is refused rather than returning a buffer nothing writes, and can
	 * still be compiled for training without it.
	 */
	@Test(timeout = 5 * 60000)
	public void unreachableInputGradientIsRefused() {
		SequentialBlock chain = new SequentialBlock(shape(SIZE));
		chain.add(new DefaultBlock(shape(SIZE), shape(SIZE), Cell.of((in, next) -> next.push(in)), null));
		chain.add(dense(randn(shape(SIZE, SIZE), 0.0, 1.0, new Random(101)).evaluate()));

		Model model = new Model(shape(SIZE), new GradientRecorder());
		model.add(chain);
		Assert.assertThrows(IllegalArgumentException.class, () -> model.compile(true, true));

		try (CompiledModel compiled = model.compile(true)) {
			compiled.forward(pack(1.0, 2.0, 3.0));
			Assert.assertNull(compiled.backward(pack(1.0, 1.0, 1.0)));
		}
	}

	/**
	 * A model whose first block has no backward cell at all is refused in the same way when asked to
	 * return the input gradient, and the refused compile leaves the model able to run forward.
	 */
	@Test(timeout = 5 * 60000)
	public void missingBackwardCellIsRefused() {
		Model model = new Model(shape(SIZE), new GradientRecorder());
		model.add(new DefaultBlock(shape(SIZE), shape(SIZE), Cell.of((in, next) -> next.push(in)), null));
		model.add(dense(randn(shape(SIZE, SIZE), 0.0, 1.0, new Random(103)).evaluate()));

		IllegalArgumentException refused =
				Assert.assertThrows(IllegalArgumentException.class, () -> model.compile(true, true));
		Assert.assertTrue(refused.getMessage(), refused.getMessage().contains("input gradient"));

		try (CompiledModel inference = model.compile(false)) {
			PackedCollection first = inference.forward(pack(1.0, 2.0, 3.0));
			Assert.assertEquals(SIZE, first.getShape().getTotalSize());
		}
	}

	/**
	 * A model whose first block has a backward cell that discards every gradient, as a
	 * {@link ForwardOnlyBlock} does, keeps the receptor set on that cell but never pushes into it. A
	 * model asked to return the input gradient is refused rather than returning a buffer nothing
	 * writes, and can still be compiled for training without it.
	 */
	@Test(timeout = 5 * 60000)
	public void forwardOnlyFirstBlockInputGradientIsRefused() {
		Model model = new Model(shape(SIZE), new GradientRecorder());
		model.add(forwardOnlyDense(107));
		model.add(dense(randn(shape(SIZE, SIZE), 0.0, 1.0, new Random(109)).evaluate()));

		IllegalArgumentException refused =
				Assert.assertThrows(IllegalArgumentException.class, () -> model.compile(true, true));
		Assert.assertTrue(refused.getMessage(), refused.getMessage().contains("input gradient"));

		try (CompiledModel compiled = model.compile(true)) {
			PackedCollection output = compiled.forward(pack(1.0, 2.0, 3.0));
			Assert.assertEquals(SIZE, output.getShape().getTotalSize());
			Assert.assertNull(compiled.backward(pack(1.0, 1.0, 1.0)));
		}
	}

	/**
	 * A forward-only block in the middle of the chain stops the gradient before it reaches the blocks
	 * in front of it, so the input gradient is never written even though the first block propagates
	 * one. A model asked to return it is refused, and can still be compiled for training without it.
	 */
	@Test(timeout = 5 * 60000)
	public void forwardOnlyMiddleBlockInputGradientIsRefused() {
		Model model = new Model(shape(SIZE), new GradientRecorder());
		model.add(dense(randn(shape(SIZE, SIZE), 0.0, 1.0, new Random(113)).evaluate()));
		model.add(forwardOnlyDense(127));
		model.add(dense(randn(shape(SIZE, SIZE), 0.0, 1.0, new Random(131)).evaluate()));

		Assert.assertTrue(model.firstBlock().isGradientPropagated());
		Assert.assertFalse(model.isGradientPropagatedToInput());

		IllegalArgumentException refused =
				Assert.assertThrows(IllegalArgumentException.class, () -> model.compile(true, true));
		Assert.assertTrue(refused.getMessage(), refused.getMessage().contains("input gradient"));

		try (CompiledModel compiled = model.compile(true)) {
			PackedCollection output = compiled.forward(pack(1.0, 2.0, 3.0));
			Assert.assertEquals(SIZE, output.getShape().getTotalSize());
			Assert.assertNull(compiled.backward(pack(1.0, 1.0, 1.0)));
		}
	}

	/**
	 * A first block that is a chain led by a forward-only block reports that it propagates a gradient,
	 * since its last child trains, but the gradient never reaches its input. A model asked to return the
	 * input gradient is refused.
	 */
	@Test(timeout = 5 * 60000)
	public void chainLedByForwardOnlyBlockInputGradientIsRefused() {
		SequentialBlock chain = new SequentialBlock(shape(SIZE));
		chain.add(forwardOnlyDense(137));
		chain.add(dense(randn(shape(SIZE, SIZE), 0.0, 1.0, new Random(139)).evaluate()));

		Model model = new Model(shape(SIZE), new GradientRecorder());
		model.add(chain);
		model.add(dense(randn(shape(SIZE, SIZE), 0.0, 1.0, new Random(149)).evaluate()));

		Assert.assertTrue(chain.isGradientPropagated());
		Assert.assertFalse(chain.isGradientPropagatedToInput());

		IllegalArgumentException refused =
				Assert.assertThrows(IllegalArgumentException.class, () -> model.compile(true, true));
		Assert.assertTrue(refused.getMessage(), refused.getMessage().contains("input gradient"));
	}

	/**
	 * Whether a gradient reaches the input of a composite: a chain only when every child passes it on,
	 * an empty chain always, and a parallel block when any of its children does.
	 */
	@Test(timeout = 60000)
	public void compositeReportsWhetherGradientReachesInput() {
		SequentialBlock trainable = new SequentialBlock(shape(SIZE));
		trainable.add(dense(randn(shape(SIZE, SIZE), 0.0, 1.0, new Random(151)).evaluate()));
		trainable.add(dense(randn(shape(SIZE, SIZE), 0.0, 1.0, new Random(157)).evaluate()));

		SequentialBlock trailing = new SequentialBlock(shape(SIZE));
		trailing.add(dense(randn(shape(SIZE, SIZE), 0.0, 1.0, new Random(163)).evaluate()));
		trailing.add(forwardOnlyDense(167));

		Assert.assertTrue(trainable.isGradientPropagatedToInput());
		Assert.assertFalse(trailing.isGradientPropagated());
		Assert.assertFalse(trailing.isGradientPropagatedToInput());
		Assert.assertTrue(new SequentialBlock(shape(SIZE)).isGradientPropagatedToInput());
		Assert.assertFalse(forwardOnlyDense(173).isGradientPropagatedToInput());

		Assert.assertFalse(accumBlocks(shape(SIZE),
				List.of(forwardOnlyDense(179), trailing)).isGradientPropagatedToInput());
		Assert.assertTrue(accumBlocks(shape(SIZE),
				List.of(forwardOnlyDense(181), trainable)).isGradientPropagatedToInput());
	}

	/**
	 * A parallel block whose only child is a chain led by a forward-only block propagates a gradient,
	 * which trains the last block of that chain, but none reaches its input: the two questions have
	 * different answers for a parallel block as they do for its child.
	 */
	@Test(timeout = 60000)
	public void parallelOfChainLedByForwardOnlyBlockTrainsWithoutReachingInput() {
		SequentialBlock led = new SequentialBlock(shape(SIZE));
		led.add(forwardOnlyDense(191));
		led.add(dense(randn(shape(SIZE, SIZE), 0.0, 1.0, new Random(193)).evaluate()));

		Block parallel = accumBlocks(shape(SIZE), List.<Block>of(led));
		Assert.assertTrue(parallel.isGradientPropagated());
		Assert.assertFalse(parallel.isGradientPropagatedToInput());
	}

	/**
	 * A parallel block none of whose children propagates a gradient still sends one sum upstream for
	 * each gradient pushed into it, and that sum is zero.
	 */
	@Test(timeout = 60000)
	public void parallelWithoutPropagatingChildrenSendsZeroSum() {
		PackedCollection received = pack(5.0, 5.0, 5.0);
		int[] deliveries = new int[1];

		Block parallel = accumBlocks(shape(SIZE), List.of(forwardOnlyDense(197), forwardOnlyDense(199)));
		Assert.assertFalse(parallel.isGradientPropagated());
		parallel.getBackward().setReceptor(gradient -> {
			deliveries[0]++;
			return a("received", p(received.each()), gradient);
		});

		parallel.getBackward().push(c(shape(SIZE), 1.0, 2.0, 3.0)).get().run();
		Assert.assertEquals("the pass must deliver one sum", 1, deliveries[0]);
		Assert.assertArrayEquals(new double[] { 0.0, 0.0, 0.0 }, received.toArray(), 1e-6);
	}

	/**
	 * {@return a dense block of random weights wrapped in a {@link ForwardOnlyBlock}}
	 *
	 * @param seed seed of the random weights
	 */
	private Block forwardOnlyDense(long seed) {
		return new ForwardOnlyBlock(dense(randn(shape(SIZE, SIZE), 0.0, 1.0, new Random(seed)).evaluate())
				.apply(shape(SIZE)));
	}

	/** A sum that would be part of itself has no order in which it could be computed. */
	@Test(timeout = 60000)
	public void selfContributionIsRejected() {
		GradientAccumulationCell cell = new GradientAccumulationCell("cycle", shape(SIZE));
		cell.setReceptor(cell);
		Assert.assertThrows(IllegalStateException.class, () -> cell.push(c(shape(SIZE), 1.0, 2.0, 3.0)));
	}

	/**
	 * A gradient left in the buffer by a pass that was interrupted before it sent the sum upstream is
	 * not part of the next sum.
	 */
	@Test(timeout = 60000)
	public void interruptedPassLeavesNothingBehind() {
		PackedCollection sum = new PackedCollection(shape(SIZE));
		GradientAccumulationCell cell = new GradientAccumulationCell("interrupted", shape(SIZE));
		cell.setReceptor(gradient -> a("sum", p(sum.each()), gradient));

		Runnable operation = accumulationPass(cell).get();

		for (int run = 0; run < 2; run++) {
			a("stale", p(cell.getCachedValue().each()), p(pack(100.0, 200.0, 300.0))).get().run();
			operation.run();
			Assert.assertArrayEquals(new double[] { 11.0, 22.0, 33.0 }, sum.toArray(), 1e-6);
		}
	}

	/**
	 * Destroying the cell releases the buffer holding the sum; a pass built afterwards allocates a new,
	 * cleared buffer and sums into it as before.
	 */
	@Test(timeout = 60000)
	public void destroyedCellSumsIntoNewBuffer() {
		PackedCollection sum = new PackedCollection(shape(SIZE));
		GradientAccumulationCell cell = new GradientAccumulationCell("destroyed", shape(SIZE));
		cell.setReceptor(gradient -> a("sum", p(sum.each()), gradient));

		accumulationPass(cell).get().run();
		Assert.assertArrayEquals(new double[] { 11.0, 22.0, 33.0 }, sum.toArray(), 1e-6);
		PackedCollection released = cell.getCachedValue();

		cell.destroy();
		sum.clear();

		accumulationPass(cell).get().run();
		Assert.assertNotSame(released, cell.getCachedValue());
		Assert.assertArrayEquals(new double[] { 11.0, 22.0, 33.0 }, sum.toArray(), 1e-6);
	}

	/**
	 * Builds a backward pass that pushes two fixed gradients into the given cell.
	 *
	 * @param cell the cell that sums the gradients
	 * @return the operations of the pass
	 */
	private Supplier<Runnable> accumulationPass(GradientAccumulationCell cell) {
		return BackwardPass.start("pass", List.of(), pass -> {
			OperationList op = new OperationList("gradients");
			op.add(cell.push(c(shape(SIZE), 1.0, 2.0, 3.0)));
			op.add(cell.push(c(shape(SIZE), 10.0, 20.0, 30.0)));
			return op;
		});
	}

	/**
	 * A pass started while another is being built, even one that fails, leaves the other to continue:
	 * the gradients pushed before and after it are still delivered as one sum. The captured values
	 * of a pass are known only within it.
	 */
	@Test(timeout = 60000)
	public void passStartedWithinAnotherIsSeparate() {
		PackedCollection outerSum = new PackedCollection(shape(SIZE));
		PackedCollection innerSum = new PackedCollection(shape(SIZE));
		GradientAccumulationCell outer = new GradientAccumulationCell("outer", shape(SIZE));
		GradientAccumulationCell inner = new GradientAccumulationCell("inner", shape(SIZE));
		int[] deliveries = new int[2];
		outer.setReceptor(gradient -> {
			deliveries[0]++;
			return a("outer sum", p(outerSum.each()), gradient);
		});
		inner.setReceptor(gradient -> {
			deliveries[1]++;
			return a("inner sum", p(innerSum.each()), gradient);
		});

		CapturedGradientCell capture = new CapturedGradientCell("capture", shape(SIZE));
		Runnable operation = BackwardPass.start("outer", List.of(capture), pass -> {
			OperationList op = new OperationList("outer gradients");
			op.add(outer.push(c(shape(SIZE), 1.0, 2.0, 3.0)));
			op.add(BackwardPass.start("inner", List.of(), nested -> {
				Assert.assertTrue(BackwardPass.capturesReadBy(capture.getValue()).isEmpty());
				return inner.push(c(shape(SIZE), 5.0, 6.0, 7.0));
			}));
			Assert.assertThrows(IllegalArgumentException.class, () -> BackwardPass.start("failing", List.of(),
					nested -> { throw new IllegalArgumentException(); }));
			Assert.assertEquals(List.of(capture), BackwardPass.capturesReadBy(capture.getValue()));
			op.add(outer.push(c(shape(SIZE), 10.0, 20.0, 30.0)));
			return op;
		}).get();

		Assert.assertTrue(BackwardPass.capturesReadBy(capture.getValue()).isEmpty());
		Assert.assertArrayEquals("each pass must deliver one sum", new int[] { 1, 1 }, deliveries);

		for (int run = 0; run < 2; run++) {
			operation.run();
			Assert.assertArrayEquals(new double[] { 11.0, 22.0, 33.0 }, outerSum.toArray(), 1e-6);
			Assert.assertArrayEquals(new double[] { 5.0, 6.0, 7.0 }, innerSum.toArray(), 1e-6);
		}
	}

	/**
	 * Pushes gradients directly into a {@link BranchBlock} with one child, which doubles its input, and
	 * asserts that every pass delivers their sum upstream exactly once. All the passes are built before
	 * any of them runs, and all of them are run twice.
	 *
	 * @param passes for each pass, the paths that report a gradient, in order
	 */
	private void assertReported(List<List<String>> passes) {
		double[] reported = {1.0, -2.0, 0.5};
		PackedCollection received = new PackedCollection(shape(SIZE));
		int[] deliveries = new int[1];

		BranchBlock branch = new BranchBlock(shape(SIZE));
		Block child = branch.append(layer("double", shape(SIZE), shape(SIZE), in -> c(in).multiply(2.0)));
		branch.getBackward().setReceptor(gradient -> {
			deliveries[0]++;
			return a("received", p(received.each()), gradient);
		});

		List<Runnable> operations = passes.stream()
				.map(paths -> BackwardPass.start("pass", List.of(), pass -> {
					OperationList op = new OperationList("reports");
					paths.forEach(path -> op.add((path.equals(CHILD) ? child : branch).getBackward()
							.push(c(shape(SIZE), reported))));
					return op;
				}).get()).toList();
		Assert.assertEquals("each pass must deliver one sum", passes.size(), deliveries[0]);

		for (int run = 0; run < 2; run++) {
			for (int i = 0; i < operations.size(); i++) {
				operations.get(i).run();
				double scale = passes.get(i).stream().mapToDouble(path -> path.equals(CHILD) ? 2.0 : 1.0).sum();
				double[] expected = DoubleStream.of(reported).map(value -> value * scale).toArray();
				Assert.assertArrayEquals("pass " + i + ", run " + run, expected, received.toArray(), 1e-6);
			}
		}
	}

	/**
	 * Adds an auxiliary input that projects its value with {@code weights}.
	 *
	 * @param model   the model to add the input to
	 * @param weights the projection
	 * @param pieces  the number of rows the projection is shaped into
	 * @return the auxiliary input, producing {@code [pieces, SIZE]}
	 */
	private SequentialBlock context(Model model, PackedCollection weights, int pieces) {
		SequentialBlock context = new SequentialBlock(shape(SIZE));
		model.addInput(context);
		context.add(dense(weights));
		context.reshape(pieces, SIZE);
		return context;
	}

	/**
	 * Multiplies the current value of a chain by the output of a path.
	 *
	 * @param main the chain
	 * @param path the path, with {@link #SIZE} outputs
	 */
	private void multiplyBy(SequentialBlock main, Block path) {
		main.add(compose("product", path.reshape(SIZE), (in, other) -> multiply(in, other)));
	}

	/** {@return a block that squares each of its {@link #SIZE} inputs} */
	private Block square() {
		return layer("square", shape(SIZE), shape(SIZE), in -> multiply(in, in));
	}

	/**
	 * Asserts that the gradients of the weight and of the main input that two successive backward
	 * passes deliver both equal the finite differences of {@code dot(output, g)}.
	 *
	 * @param label    names the case in messages
	 * @param model    the model, whose update is {@code recorder}
	 * @param recorder records the gradients
	 * @param weights  the weight, the only one of the model with its number of values
	 * @param random   the source of the inputs and of {@code g}
	 */
	private void assertWeightGradient(String label, Model model, GradientRecorder recorder,
									  PackedCollection weights, Random random) {
		assertModelGradients(label, model, recorder, Map.of("weight", weights), random,
				EPSILON, TOLERANCE, MINIMUM);
	}
}
