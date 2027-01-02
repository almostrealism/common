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

package io.almostrealism.compute.test;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.ParallelProcess;
import io.almostrealism.compute.ParallelProcessContext;
import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessContext;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.MatrixFeatures;
import org.almostrealism.algebra.computations.Choice;
import org.almostrealism.algebra.computations.LoopedWeightedSumComputation;
import org.almostrealism.algebra.computations.SegmentedWeightedSumComputation;
import org.almostrealism.algebra.computations.WeightedSumComputation;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.CompressedRowTraversalOrdering;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.CollectionMaxComputation;
import org.almostrealism.collect.computations.CollectionSumComputation;
import org.almostrealism.collect.computations.PackedCollectionPad;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

/**
 * Verifies that {@link Process#getExpansionWidth()} returns the expected value
 * on producers whose emitted expressions carry multiple branches, and that
 * {@link ParallelProcessContext#getExpansionWidth()} accumulates those values
 * along the tree under both max and product propagation semantics.
 *
 * <p>The tests stay at the Process/context level and do not compile anything —
 * they exercise the hook methods and the factory propagator directly.</p>
 *
 * @see Process#getExpansionWidth()
 * @see ParallelProcessContext
 */
public class ExpansionWidthTests extends TestSuiteBase implements MatrixFeatures {

	/**
	 * A multi-operand pointwise operation like {@code multiply(x, y)} emits
	 * the concatenation of both operands' full expressions (as {@code x · y}),
	 * so its expansion width is the operand count &mdash; {@code 2} for a
	 * binary multiply. This test documents that corrected semantic; earlier
	 * (pre-faithful-ew) iterations expected the default {@code 1}, which
	 * under-measured the fan-out.
	 */
	@Test(timeout = 15000)
	public void binaryMultiplyReportsWidthTwo() {
		PackedCollection input = new PackedCollection(shape(8)).randFill();
		CollectionProducer producer = cp(input).multiply(c(2.0));

		long width = Process.expansionWidth(producer);
		assertEquals("binary multiply emits x · y — two operand emissions",
				2L, width);
	}

	/**
	 * {@code greaterThan(a, b, trueValue, falseValue)} emits a ternary whose two
	 * branches both remain in the expression tree. Its expansion width is {@code 2}.
	 */
	@Test(timeout = 15000)
	public void greaterThanReportsWidthTwo() {
		PackedCollection a = new PackedCollection(shape(8)).randFill();
		PackedCollection b = new PackedCollection(shape(8)).randFill();
		PackedCollection t = new PackedCollection(shape(8)).randFill();
		PackedCollection f = new PackedCollection(shape(8)).randFill();

		Producer<PackedCollection> gt = greaterThan(cp(a), cp(b), cp(t), cp(f));
		long width = Process.expansionWidth(gt);
		assertEquals("greaterThan emits a 2-branch Conditional", 2L, width);
	}

	/**
	 * {@code lessThan} is symmetric with {@code greaterThan}: also a 2-branch
	 * ternary.
	 */
	@Test(timeout = 15000)
	public void lessThanReportsWidthTwo() {
		PackedCollection a = new PackedCollection(shape(8)).randFill();
		PackedCollection b = new PackedCollection(shape(8)).randFill();
		PackedCollection t = new PackedCollection(shape(8)).randFill();
		PackedCollection f = new PackedCollection(shape(8)).randFill();

		Producer<PackedCollection> lt = lessThan(cp(a), cp(b), cp(t), cp(f));
		long width = Process.expansionWidth(lt);
		assertEquals("lessThan emits a 2-branch Conditional", 2L, width);
	}

	/**
	 * A concatenation is built as a sum of pads; each pad emits
	 * {@code Conditional(inBounds, value, 0)} with expansion width {@code 2}.
	 * The concat itself materialises each piece's pad, so the overall structure
	 * carries a 2-branch expansion under every pad child.
	 */
	@Test(timeout = 15000)
	public void padReportsWidthTwo() {
		PackedCollection input = new PackedCollection(shape(4)).randFill();
		// Use the direct PackedCollectionPad constructor to avoid the reshape
		// wrapper that CollectionFeatures.pad introduces for traversal-axis
		// handling. getExpansionWidth is a per-node property, not a rollup;
		// the reshape's own width is 1 (it does not amplify), so the
		// underlying pad must be inspected directly.
		Producer<PackedCollection> padded = new PackedCollectionPad(
				shape(8), new TraversalPolicy(true, 2), cp(input));

		long width = Process.expansionWidth(padded);
		assertEquals("pad emits a 2-branch Conditional for the boundary check", 2L, width);
	}

	/**
	 * Under default (max) semantics, the context accumulator retains the largest
	 * expansion width seen on any ancestor. A chain of two conditional producers
	 * each of width 2 yields accumulated width 2, not 4.
	 */
	@Test(timeout = 15000)
	public void contextMaxSemanticsAccumulatesWithMax() {
		boolean prior = ParallelProcessContext.enableProductExpansionWidth;
		ParallelProcessContext.enableProductExpansionWidth = false;
		try {
			PackedCollection a = new PackedCollection(shape(8)).randFill();
			PackedCollection b = new PackedCollection(shape(8)).randFill();
			PackedCollection t = new PackedCollection(shape(8)).randFill();
			PackedCollection f = new PackedCollection(shape(8)).randFill();

			Producer<PackedCollection> inner = greaterThan(cp(a), cp(b), cp(t), cp(f));
			Producer<PackedCollection> outer = greaterThan(cp(a), cp(b), inner, cp(f));

			ParallelProcessContext base = ParallelProcessContext.of(ProcessContext.base());
			ParallelProcessContext outerCtx = ParallelProcessContext.of(base, (ParallelProcess) outer);
			ParallelProcessContext innerCtx = ParallelProcessContext.of(outerCtx, (ParallelProcess) inner);

			assertEquals("outer context reflects outer greaterThan", 2L, outerCtx.getExpansionWidth());
			assertEquals("nested greaterThans accumulate as max, not product",
					2L, innerCtx.getExpansionWidth());
		} finally {
			ParallelProcessContext.enableProductExpansionWidth = prior;
		}
	}

	/**
	 * When product semantics are enabled via
	 * {@link ParallelProcessContext#enableProductExpansionWidth}, nested conditional
	 * producers compound: two stacked ternaries of width 2 yield accumulated width 4.
	 */
	@Test(timeout = 15000)
	public void contextProductSemanticsCompoundsStackedConditionals() {
		boolean prior = ParallelProcessContext.enableProductExpansionWidth;
		ParallelProcessContext.enableProductExpansionWidth = true;
		try {
			PackedCollection a = new PackedCollection(shape(8)).randFill();
			PackedCollection b = new PackedCollection(shape(8)).randFill();
			PackedCollection t = new PackedCollection(shape(8)).randFill();
			PackedCollection f = new PackedCollection(shape(8)).randFill();

			Producer<PackedCollection> inner = greaterThan(cp(a), cp(b), cp(t), cp(f));
			Producer<PackedCollection> outer = greaterThan(cp(a), cp(b), inner, cp(f));

			ParallelProcessContext base = ParallelProcessContext.of(ProcessContext.base());
			ParallelProcessContext outerCtx = ParallelProcessContext.of(base, (ParallelProcess) outer);
			ParallelProcessContext innerCtx = ParallelProcessContext.of(outerCtx, (ParallelProcess) inner);

			assertEquals("outer context reflects outer greaterThan", 2L, outerCtx.getExpansionWidth());
			assertEquals("nested greaterThans compound to 4 under product semantics",
					4L, innerCtx.getExpansionWidth());
		} finally {
			ParallelProcessContext.enableProductExpansionWidth = prior;
		}
	}

	/**
	 * Product-semantic propagation compounds each ancestor's expansion width
	 * into the child context. With faithful per-node widths, a binary multiply
	 * (ew 2) nested inside a greater-than (ew 2) yields accumulated width 4 at
	 * the multiply's level.
	 */
	@Test(timeout = 15000)
	public void multiplyNestedUnderGreaterThanCompoundsToFour() {
		boolean prior = ParallelProcessContext.enableProductExpansionWidth;
		ParallelProcessContext.enableProductExpansionWidth = true;
		try {
			PackedCollection a = new PackedCollection(shape(8)).randFill();
			PackedCollection b = new PackedCollection(shape(8)).randFill();
			PackedCollection f = new PackedCollection(shape(8)).randFill();

			// outer: 2-branch conditional; inner: binary multiply (ew 2)
			Producer<PackedCollection> inner = cp(a).multiply(c(2.0));
			Producer<PackedCollection> outer = greaterThan(cp(a), cp(b), (CollectionProducer) inner, cp(f));

			ParallelProcessContext base = ParallelProcessContext.of(ProcessContext.base());
			ParallelProcessContext outerCtx = ParallelProcessContext.of(base, (ParallelProcess) outer);
			assertEquals(2L, outerCtx.getExpansionWidth());

			ParallelProcessContext innerCtx = ParallelProcessContext.of(outerCtx, (ParallelProcess) inner);
			assertEquals("binary multiply (ew 2) under greaterThan (ew 2) = 4",
					4L, innerCtx.getExpansionWidth());
		} finally {
			ParallelProcessContext.enableProductExpansionWidth = prior;
		}
	}

	/**
	 * A weighted sum emits one product per member of the contracted dimension, so its expansion
	 * width is the group size. A dense {@code matmul} of a {@code (3, 4)} matrix with a 4-vector
	 * contracts over four elements, so the width is read from the actual contracted group rather
	 * than guessed.
	 */
	@Test(timeout = 15000)
	public void weightedSumReportsGroupSize() {
		PackedCollection matrix = new PackedCollection(shape(3, 4));
		PackedCollection vector = new PackedCollection(shape(4));

		CollectionProducer product = matmul(cp(matrix), cp(vector));
		assertTrue("a dense matmul routes through a weighted sum",
				product instanceof WeightedSumComputation);
		assertEquals(4L, ((WeightedSumComputation) product).getExpansionWidth());
	}

	/**
	 * Under product semantics, nesting wide reductions compounds their widths past the range of a
	 * {@code long} (four nested weighted sums over 2^16 elements reach 2^64); the accumulated width
	 * saturates at {@link Long#MAX_VALUE} instead of failing with an arithmetic overflow, as it did
	 * when a deep graph of several transformer layers was optimized.
	 */
	@Test(timeout = 15000)
	public void productSemanticsSaturatesInsteadOfOverflowing() {
		boolean prior = ParallelProcessContext.enableProductExpansionWidth;
		ParallelProcessContext.enableProductExpansionWidth = true;
		try {
			int size = 1 << 16;
			CollectionProducer product = matmul(cp(new PackedCollection(shape(2, size))),
					cp(new PackedCollection(shape(size))));
			assertEquals((long) size, ((WeightedSumComputation) product).getExpansionWidth());

			ParallelProcessContext context = ParallelProcessContext.of(ProcessContext.base());
			long expected = 1;
			for (int depth = 0; depth < 5; depth++) {
				context = ParallelProcessContext.of(context, (ParallelProcess) product);
				expected = depth < 3 ? expected * size : Long.MAX_VALUE;
				assertEquals("width at depth " + depth, expected, context.getExpansionWidth());
			}
		} finally {
			ParallelProcessContext.enableProductExpansionWidth = prior;
		}
	}

	/**
	 * The work a saturated inherited width amplifies saturates as well: multiplied out it would
	 * wrap to a negative value, which the fusion rule would read as less work than any limit.
	 */
	@Test(timeout = 15000)
	public void amplifiedWorkSaturatesWithTheInheritedWidth() {
		boolean prior = ParallelProcessContext.enableProductExpansionWidth;
		ParallelProcessContext.enableProductExpansionWidth = true;
		try {
			int size = 1 << 16;
			CollectionProducer product = matmul(cp(new PackedCollection(shape(2, size))),
					cp(new PackedCollection(shape(size))));

			ParallelProcessContext context = ParallelProcessContext.of(ProcessContext.base());
			context = ParallelProcessContext.of(context, (ParallelProcess) product);
			assertEquals(1L, context.getInheritedExpansionWidth());
			assertEquals(7L, context.amplifiedByInheritedWidth(7));

			for (int depth = 1; depth < 5; depth++) {
				context = ParallelProcessContext.of(context, (ParallelProcess) product);
			}

			assertEquals(Long.MAX_VALUE, context.getInheritedExpansionWidth());
			assertEquals(Long.MAX_VALUE, context.amplifiedByInheritedWidth(size));
		} finally {
			ParallelProcessContext.enableProductExpansionWidth = prior;
		}
	}

	/**
	 * A looped weighted sum unrolls both its outer and inner sums when inlined, so its width is
	 * the product of the two counts ({@code outerCount * innerCount}), larger than the outer count
	 * the base aggregation would report.
	 */
	@Test(timeout = 15000)
	public void loopedWeightedSumReportsOuterTimesInner() {
		int outerCount = 2;
		int innerCount = 3;
		int outputSize = 2;
		int inputLength = outputSize + innerCount - 1;

		TraversalPolicy inputShape = shape(outerCount, inputLength);
		TraversalPolicy weightShape = shape(outerCount, innerCount);
		PackedCollection input = new PackedCollection(inputShape);
		PackedCollection weights = new PackedCollection(weightShape);

		LoopedWeightedSumComputation.InputIndexer inputIndexer =
				(outputIndex, outerIndex, innerIndex) ->
						outerIndex.multiply(inputLength).add(outputIndex).add(innerIndex);
		LoopedWeightedSumComputation.WeightIndexer weightIndexer =
				(outputIndex, outerIndex, innerIndex) ->
						outerIndex.multiply(innerCount).add(innerIndex);

		LoopedWeightedSumComputation looped = new LoopedWeightedSumComputation(
				"testExpansionWidth", shape(outputSize).traverseEach(),
				outerCount, innerCount, inputShape, weightShape,
				inputIndexer, weightIndexer, cp(input), cp(weights));

		assertEquals((long) outerCount * innerCount, looped.getExpansionWidth());
	}

	/**
	 * A segmented weighted sum reads its output from memory rather than inlining its expression
	 * (its iteration count is unknown at build time), so it emits nothing verbatim and reports the
	 * default width {@code 1}. A matmul over a matrix whose ordering enumerates its rows routes
	 * through this computation, so it is exercised directly here.
	 */
	@Test(timeout = 15000)
	public void segmentedWeightedSumReportsWidthOne() {
		int n = 4;
		int[] offsets = new int[n + 1];
		int[] columns = new int[n];
		for (int i = 0; i <= n; i++) offsets[i] = i;
		for (int i = 0; i < n; i++) columns[i] = i;

		CompressedRowTraversalOrdering order = CompressedRowTraversalOrdering.of(n, offsets, columns);
		PackedCollection values = new PackedCollection(shape(n)).randFill();
		PackedCollection matrix = new PackedCollection(shape(n, n), 0, values, 0, order);
		PackedCollection vector = new PackedCollection(shape(n)).randFill();

		CollectionProducer product = matmul(cp(matrix), cp(vector));
		assertTrue("a matmul over a row-enumerated matrix routes through a segmented weighted sum",
				product instanceof SegmentedWeightedSumComputation);
		assertEquals(1L, ((SegmentedWeightedSumComputation) product).getExpansionWidth());
	}

	/**
	 * An aggregation emits one combined term for each member of the group it reduces, so its width
	 * is the group size. The expected value is read from the configured group rather than guessed.
	 */
	@Test(timeout = 15000)
	public void aggregatedSumReportsGroupSize() {
		CollectionProducer input = cp(new PackedCollection(shape(5))).traverse(0);
		CollectionSumComputation sum = new CollectionSumComputation(input);

		long expected = shape(input).getSize();
		assertTrue("group larger than one so the width is distinguishable from the default",
				expected > 1);
		assertEquals(expected, sum.getExpansionWidth());
	}

	/**
	 * An extremum reduction combines the same number of group members as any other aggregation, so
	 * it inherits the group-size width of {@link io.almostrealism.compute.Process#getExpansionWidth()}
	 * from the shared aggregation base rather than defining its own.
	 */
	@Test(timeout = 15000)
	public void aggregatedExtremumReportsGroupSize() {
		CollectionProducer input = cp(new PackedCollection(shape(6))).traverse(0);
		CollectionMaxComputation max = new CollectionMaxComputation(input);

		long expected = shape(input).getSize();
		assertTrue("group larger than one so the width is distinguishable from the default",
				expected > 1);
		assertEquals(expected, max.getExpansionWidth());
	}

	/**
	 * A choice selects one option by index and performs a single gather rather than materialising
	 * every option, so its width is the two operand emissions (the decision and the gathered
	 * choice) and is independent of the choice count. Built here with four choices to confirm the
	 * width is {@code 2}, not {@code 4}.
	 */
	@Test(timeout = 15000)
	public void choiceReportsTwoOperandEmissions() {
		PackedCollection bank = pack(1.0, 1.0, 2.0, 1.0, 3.0, 4.0, 5.0, 6.0)
				.reshape(shape(4, 2)).traverse(1);
		Choice choice = new Choice(shape(2), 4, c(0.7), cp(bank));

		assertEquals(2L, choice.getExpansionWidth());
	}
}
