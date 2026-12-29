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

package org.almostrealism.hardware.test;

import io.almostrealism.code.AdaptProducer;
import io.almostrealism.code.ArgumentProvider;
import io.almostrealism.code.ComputeContext;
import io.almostrealism.code.DataContext;
import io.almostrealism.code.ExpressionFeatures;
import io.almostrealism.code.InstructionSet;
import io.almostrealism.code.Computation;
import io.almostrealism.code.ScopeLifecycle;
import io.almostrealism.collect.CollectionExpression;
import io.almostrealism.collect.DefaultCollectionExpression;
import io.almostrealism.collect.TraversableExpression;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.ComputableProcessContext;
import io.almostrealism.compute.Isolated;
import io.almostrealism.compute.ParallelProcess;
import io.almostrealism.compute.ParallelProcessContext;
import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessContext;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.Mask;
import io.almostrealism.expression.Sum;
import io.almostrealism.kernel.KernelIndex;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.lang.LanguageOperations;
import io.almostrealism.relation.Producer;
import io.almostrealism.scope.Scope;
import io.almostrealism.streams.Semaphore;
import org.almostrealism.algebra.computations.ProducerWithRankAdapter;
import org.almostrealism.algebra.computations.Switch;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.IndexMaskTraversalOrdering;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.CollectionConcatenateComputation;
import org.almostrealism.collect.computations.CollectionProducerComputationBase;
import org.almostrealism.collect.computations.DefaultTraversableExpressionComputation;
import org.almostrealism.collect.computations.ReshapeProducer;
import org.almostrealism.collect.computations.TraversableDeltaComputation;
import org.almostrealism.hardware.AcceleratedComputationEvaluable;
import org.almostrealism.hardware.AcceleratedComputationOperation;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.HardwareException;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.hardware.computations.Assignment;
import org.almostrealism.hardware.instructions.ScopeInstructionsManager;
import org.almostrealism.hardware.mem.AggregateLayout;
import org.almostrealism.hardware.mem.MemoryDataArgumentMap;
import org.almostrealism.hardware.metal.MetalOperator;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;
import java.util.OptionalInt;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Pins the policy that decides whether a kernel folds its small arguments into an aggregate
 * argument, against compute contexts with an explicit argument limit.
 *
 * <p>A kernel that provably fits its context's argument limit folds nothing, so it pays no
 * aggregate copies; a kernel that may not fit, or one compiled for a context with no known limit,
 * folds every eligible argument exactly as before. The limit is supplied by wrapping the local
 * compute context, never by changing global state, so every case runs on any backend.</p>
 */
public class ArgumentLimitFoldTest extends TestSuiteBase implements ExpressionFeatures {
	/** Number of elements in each input; well under the aggregation size limit. */
	private static final int SIZE = 8;

	/** Number of small inputs summed by the probe computation. */
	private static final int INPUTS = 6;

	/**
	 * The argument limit, and the structural bound an under-counting probe reports, at which the
	 * probe computation is judged to fit and compiled unfolded although it declares far more
	 * arguments (an output and {@link #INPUTS} inputs).
	 */
	private static final int UNDER_COUNTED_BOUND = 2;

	/**
	 * Number of terms in the masked sum, and of elements it is assigned to; past the width at
	 * which the traversal generator reorders a sum.
	 */
	private static final int MASKED_SUM_WIDTH = 24;

	/** Room left under the limit, beyond the bound, for the masked sum kernel's structure arguments. */
	private static final int MASKED_SUM_ROOM = 4;

	/** The default depth past which an operation list places the abort scope in its kernel. */
	private static final int ABORTABLE_DEPTH = 1000;

	/** The sum of the default probe {@link #inputs(int) inputs}, {@code 1 + 2 + ... + INPUTS}. */
	private static final double INPUT_SUM = INPUTS * (INPUTS + 1) / 2.0;

	/**
	 * The factor applied to the inputs of a computation that reuses a kernel, so that its output
	 * differs from that of the computation the kernel was compiled for.
	 */
	private static final double REUSE_SCALE = 10.0;

	/**
	 * Number of elements in the input of a {@link PreparationSensitiveComputation}; past the
	 * aggregation size limit, so the input is never placed in an aggregate.
	 */
	private static final int PREPARATION_PROBE_SIZE = 4 * MemoryDataArgumentMap.maxAggregateLength;

	/**
	 * The decision itself: with no known limit every kernel folds, and with a known limit only a
	 * kernel whose bound exceeds it does.
	 */
	@Test(timeout = 10000)
	public void foldingRequiredOnlyPastKnownLimit() {
		ComputeContext<MemoryData> unknown = new LimitedComputeContext(OptionalInt.empty());
		Assert.assertFalse(unknown.fitsArgumentLimit(1));
		Assert.assertFalse(unknown.fitsArgumentLimit(Integer.MAX_VALUE));

		ComputeContext<MemoryData> limited = new LimitedComputeContext(OptionalInt.of(29));
		Assert.assertTrue(limited.fitsArgumentLimit(1));
		Assert.assertTrue(limited.fitsArgumentLimit(29));
		Assert.assertFalse(limited.fitsArgumentLimit(30));
		Assert.assertFalse(limited.fitsArgumentLimit(Integer.MAX_VALUE));
	}

	/**
	 * A kernel declares one argument for its output, one aggregate argument when any input is
	 * folded, and the arguments of every input; a total past the limit, including one that would
	 * overflow an {@code int}, does not fit.
	 */
	@Test(timeout = 10000)
	public void inputArgumentsFitLimitWithOutputAndAggregate() {
		Assert.assertTrue(MemoryDataArgumentMap.fitsArgumentLimit(List.of(), 1));
		Assert.assertFalse(MemoryDataArgumentMap.fitsArgumentLimit(List.of(), 0));
		Assert.assertTrue(MemoryDataArgumentMap.fitsArgumentLimit(List.of(0), 2));
		Assert.assertFalse(MemoryDataArgumentMap.fitsArgumentLimit(List.of(0), 1));
		Assert.assertTrue(MemoryDataArgumentMap.fitsArgumentLimit(List.of(0, 0, 1), 3));
		Assert.assertFalse(MemoryDataArgumentMap.fitsArgumentLimit(List.of(0, 0, 1), 2));
		Assert.assertTrue(MemoryDataArgumentMap.fitsArgumentLimit(List.of(1, 1, 1), 4));
		Assert.assertFalse(MemoryDataArgumentMap.fitsArgumentLimit(List.of(1, 1, 1), 3));
		Assert.assertFalse(MemoryDataArgumentMap.fitsArgumentLimit(
				List.of(Integer.MAX_VALUE, Integer.MAX_VALUE), Integer.MAX_VALUE));
	}

	/**
	 * Before compilation, a small input counts no standalone argument when it is folded, a large
	 * input counts one, and a group of a concatenation, which optimization computes by a kernel of
	 * its own, counts one although reading its members inline would take one for each.
	 */
	@Test(timeout = 30000)
	public void inputArgumentsAreCountedBeforeCompilation() {
		int large = PREPARATION_PROBE_SIZE;
		try (PackedCollection small = new PackedCollection(SIZE);
			 PackedCollection a = new PackedCollection(1, large);
			 PackedCollection b = new PackedCollection(1, large);
			 PackedCollection c = new PackedCollection(1, large)) {
			ProcessContext ctx = ProcessContext.base((Process<?, ?>) cp(a));
			Assert.assertEquals(MemoryDataArgumentMap.enableArgumentAggregation ? 0 : 1,
					MemoryDataArgumentMap.getArgumentCount(ctx, cp(small), 29));
			Assert.assertEquals(1, MemoryDataArgumentMap.getArgumentCount(ctx, cp(a), 29));

			CollectionConcatenateComputation grouped = CollectionConcatenateComputation.create(
					shape(3, large), 0, 3, cp(a), cp(b), cp(c));
			Assert.assertEquals(List.of(1, 1), grouped.getArgumentCounts(ctx, 29));
			Supplier<?> group = grouped.getInputs().get(1);
			Assert.assertTrue(group instanceof CollectionConcatenateComputation g && g.isGroup());
			Assert.assertEquals(1, MemoryDataArgumentMap.getArgumentCount(ctx, group, 29));
			Assert.assertTrue(Computation.getArgumentBound(group, 29) > 1);
		}
	}

	/**
	 * Every context derived from the root context of an optimization pass reports the argument
	 * limits the root was given, so a process deep in the graph is grouped for the same target.
	 */
	@Test(timeout = 10000)
	public void derivedContextsShareTheArgumentLimitsOfThePass() {
		try (PackedCollection value = new PackedCollection(SIZE)) {
			CollectionProducer process = cp(value).add(1.0);
			ProcessContext root = ProcessContext.base((Process<?, ?>) process, p -> OptionalInt.of(7));
			Assert.assertEquals(OptionalInt.of(7), root.getArgumentLimit((Process<?, ?>) process));

			ParallelProcessContext parallel = ParallelProcessContext.of(root);
			Assert.assertEquals(OptionalInt.of(7), parallel.getArgumentLimit((Process<?, ?>) process));

			ParallelProcessContext child = ParallelProcessContext.of(parallel, (ParallelProcess) process);
			Assert.assertEquals(OptionalInt.of(7), child.getArgumentLimit((Process<?, ?>) process));

			ComputableProcessContext computable = ComputableProcessContext.of(child, List.of());
			Assert.assertEquals(OptionalInt.of(7), computable.getArgumentLimit((Process<?, ?>) process));

			ProcessContext unlimited = ProcessContext.base((Process<?, ?>) process, p -> OptionalInt.empty());
			Assert.assertEquals(OptionalInt.empty(),
					ParallelProcessContext.of(unlimited).getArgumentLimit((Process<?, ?>) process));
		}
	}

	/**
	 * Metal's limit is its buffer table less the two entries bound after the last argument.
	 */
	@Test(timeout = 10000)
	public void metalLimitIsBufferTableLessTrailingEntries() {
		Assert.assertEquals(29, MetalOperator.MAX_ARGUMENTS);
		Assert.assertEquals(MetalOperator.BUFFER_TABLE_ENTRIES - MetalOperator.TRAILING_BUFFER_ENTRIES,
				MetalOperator.MAX_ARGUMENTS);
	}

	/**
	 * Leaves are counted by position, so one input used twice counts twice, and counting stops
	 * once the cap is passed.
	 */
	@Test(timeout = 30000)
	public void leavesCountedByPositionAndCapped() {
		PackedCollection a = new PackedCollection(SIZE).fill(1.0);
		PackedCollection b = new PackedCollection(SIZE).fill(2.0);

		int distinct = leaves(cp(a).add(cp(b)), 100);
		int shared = leaves(cp(a).add(cp(a)), 100);
		Assert.assertEquals(distinct, shared);

		int full = leaves(sumOfInputs(inputs(INPUTS)), 1000);
		Assert.assertTrue("full=" + full, full >= INPUTS);
		Assert.assertEquals(full, leaves(sumOfInputs(inputs(INPUTS)), full));

		int capped = leaves(sumOfInputs(inputs(INPUTS)), 2);
		Assert.assertTrue("capped=" + capped, capped > 2);
		Assert.assertTrue("capped=" + capped + " full=" + full, capped <= full);
	}

	/**
	 * Under a limit the kernel fits, nothing is folded; one argument below its bound, every
	 * eligible argument is folded, exactly as with no known limit. The result is correct in
	 * every case.
	 */
	@Test(timeout = 60000)
	public void foldsNothingUnderLimitAndEverythingOverIt() {
		FoldProbe unlimited = run(new LimitedComputeContext(OptionalInt.empty()));
		Assert.assertTrue("folded=" + unlimited.getFolded(), unlimited.getFolded() >= INPUTS);

		int bound = unlimited.getBound(Integer.MAX_VALUE - 1);
		Assert.assertTrue("bound=" + bound, bound > INPUTS);
		Assert.assertTrue("bound=" + bound, bound < MetalOperator.MAX_ARGUMENTS);

		FoldProbe fits = run(new LimitedComputeContext(OptionalInt.of(bound)));
		Assert.assertEquals(0, fits.getFolded());

		FoldProbe overflows = run(new LimitedComputeContext(OptionalInt.of(bound - 1)));
		Assert.assertEquals(unlimited.getFolded(), overflows.getFolded());
	}

	/**
	 * A kernel that fits is allowed exactly the room its bound leaves under the limit for the
	 * arguments compilation adds; a kernel that folds, or one compiled with no known limit, is
	 * not limited.
	 */
	@Test(timeout = 60000)
	public void allowanceIsTheRoomUnderTheLimit() {
		int bound = run(new LimitedComputeContext(OptionalInt.empty())).getBound(Integer.MAX_VALUE - 1);
		Computation<Void> computation = a(cp(new PackedCollection(SIZE)).each(), sumOfInputs(inputs(INPUTS)).each());

		Assert.assertEquals(Integer.MAX_VALUE,
				new FoldProbe(new LimitedComputeContext(OptionalInt.empty()), computation).getAllowance());
		Assert.assertEquals(Integer.MAX_VALUE,
				new FoldProbe(new LimitedComputeContext(OptionalInt.of(bound - 1)), computation).getAllowance());
		Assert.assertEquals(0,
				new FoldProbe(new LimitedComputeContext(OptionalInt.of(bound)), computation).getAllowance());
		Assert.assertEquals(3,
				new FoldProbe(new LimitedComputeContext(OptionalInt.of(bound + 3)), computation).getAllowance());
	}

	/**
	 * A kernel compiled with no room left under the limit folds nothing and is allowed nothing
	 * further, and still evaluates correctly.
	 */
	@Test(timeout = 60000)
	public void kernelWithNoAllowanceEvaluatesCorrectly() {
		int bound = run(new LimitedComputeContext(OptionalInt.empty())).getBound(Integer.MAX_VALUE - 1);

		FoldProbe exact = run(new LimitedComputeContext(OptionalInt.of(bound)));
		Assert.assertEquals(0, exact.getFolded());
		Assert.assertEquals(0, exact.getAllowance());
	}

	/**
	 * End to end through the real compile pipeline, with a kernel whose expression is a masked sum
	 * wide enough that the traversal generator reorders it into a lookup table, which is a kernel
	 * argument that is not a leaf of the computation. With no known limit, or with room under the
	 * limit, the table is created, so the kernel declares more arguments than with no room; with no
	 * room it is not, the sum is compiled inline, and the kernel stays within its bound. Every
	 * kernel under a limit stays within it and folds nothing, and every kernel computes the same
	 * values.
	 */
	@Test(timeout = 120000)
	public void structureArgumentsStayWithinTheLimit() {
		boolean previousReorder = Sum.enableGenerateReordering;
		Sum.enableGenerateReordering = true;

		try {
			MaskedSumProbe unlimited = runMaskedSum("unlimited", new LimitedComputeContext(OptionalInt.empty()));
			int bound = unlimited.getBound(Integer.MAX_VALUE - 1);
			Assert.assertTrue("bound=" + bound, bound < MetalOperator.MAX_ARGUMENTS);

			MaskedSumProbe none = runMaskedSum("none", new LimitedComputeContext(OptionalInt.of(bound)));
			Assert.assertEquals(0, none.getAllowance());
			Assert.assertEquals(0, none.getFolded());
			Assert.assertTrue("arguments=" + none.getArgumentCount() + " bound=" + bound,
					none.getArgumentCount() <= bound);
			Assert.assertTrue("arguments=" + unlimited.getArgumentCount() + " without room=" + none.getArgumentCount(),
					unlimited.getArgumentCount() > none.getArgumentCount());

			int limit = bound + MASKED_SUM_ROOM;
			MaskedSumProbe room = runMaskedSum("room", new LimitedComputeContext(OptionalInt.of(limit)));
			Assert.assertEquals(MASKED_SUM_ROOM, room.getAllowance());
			Assert.assertEquals(0, room.getFolded());
			Assert.assertTrue("arguments=" + room.getArgumentCount() + " limit=" + limit,
					room.getArgumentCount() <= limit);
			Assert.assertTrue("arguments=" + room.getArgumentCount() + " without room=" + none.getArgumentCount(),
					room.getArgumentCount() > none.getArgumentCount());
		} finally {
			Sum.enableGenerateReordering = previousReorder;
		}
	}

	/**
	 * An input whose ordering reads a collection binds that collection as a kernel argument with
	 * no position in the process tree, so the bound counts it on top of the leaves. A limit equal
	 * to the bound without it, which a leaf count alone would judge to fit, folds instead; a limit
	 * equal to the full bound folds nothing and the kernel stays within it. Both compute the same
	 * values.
	 */
	@Test(timeout = 60000)
	public void boundCountsArgumentsOrderedInputsBind() {
		LimitedComputeContext unknown = new LimitedComputeContext(OptionalInt.empty());
		int plainBound = new FoldProbe(unknown, orderedSum(new PackedCollection(shape(2, 2)), false))
				.getBound(Integer.MAX_VALUE - 1);
		int orderedBound = new FoldProbe(unknown, orderedSum(new PackedCollection(shape(2, 2)), true))
				.getBound(Integer.MAX_VALUE - 1);
		Assert.assertEquals(plainBound + 1, orderedBound);

		FoldProbe fits = runOrderedSum(new LimitedComputeContext(OptionalInt.of(orderedBound)));
		Assert.assertEquals(0, fits.getFolded());
		Assert.assertEquals(0, fits.getAllowance());
		Assert.assertTrue("arguments=" + fits.getArgumentCount() + " bound=" + orderedBound,
				fits.getArgumentCount() <= orderedBound);

		FoldProbe leavesOnly = runOrderedSum(new LimitedComputeContext(OptionalInt.of(plainBound)));
		Assert.assertEquals(Integer.MAX_VALUE, leavesOnly.getAllowance());
		Assert.assertTrue("folded=" + leavesOnly.getFolded(), leavesOnly.getFolded() > 0);
	}

	/**
	 * The target of a derivative is bound as a kernel argument without being an input of the
	 * derivative, so the derivative reports it as a scope argument and its bound is one more
	 * than its output and leaves.
	 */
	@Test(timeout = 30000)
	public void boundCountsTheTargetOfADerivative() {
		PackedCollection source = new PackedCollection(SIZE).fill(1.0);
		PackedCollection target = new PackedCollection(SIZE).fill(2.0);

		TraversableDeltaComputation delta = TraversableDeltaComputation.create("argumentLimitDelta",
				shape(SIZE), shape(SIZE),
				args -> DefaultCollectionExpression.create(shape(SIZE), idx -> args[1].getValueAt(idx)),
				null, cp(target), cp(source));
		Assert.assertEquals(1, delta.getScopeArgumentCount(Integer.MAX_VALUE));

		MaskedSumProbe probe = new MaskedSumProbe(new LimitedComputeContext(OptionalInt.empty()), delta);
		Assert.assertEquals(1 + delta.countLeaves(node -> true, Integer.MAX_VALUE - 1) + 1,
				probe.getBound(Integer.MAX_VALUE - 1));
	}

	/**
	 * Weights are summed over every position of the tree, the root included, and the sum stops
	 * once it passes the cap.
	 */
	@Test(timeout = 30000)
	public void sumByPositionCountsEveryPositionAndIsCapped() {
		PackedCollection a = new PackedCollection(SIZE).fill(1.0);
		Process<?, ?> shared = (Process<?, ?>) cp(a).add(cp(a));

		int nodes = shared.sumByPosition(node -> 1, node -> true, 1000);
		Assert.assertTrue("nodes=" + nodes, nodes >= 3);
		Assert.assertEquals(shared.countLeaves(node -> true, 1000), shared.sumByPosition(node ->
				node.getChildren() == null || node.getChildren().isEmpty() ? 1 : 0, node -> true, 1000));
		Assert.assertEquals(0, shared.sumByPosition(node -> 0, node -> true, 0));

		int capped = shared.sumByPosition(node -> 1, node -> true, 1);
		Assert.assertTrue("capped=" + capped, capped > 1);
		Assert.assertTrue("capped=" + capped + " nodes=" + nodes, capped < nodes);
	}

	/**
	 * A node whose children are not visited counts as one leaf, and an isolated process, which
	 * a kernel reads through the one argument holding its output, is bounded as one argument
	 * however many leaves the process it wraps has. A kernel that reads an isolated sum of six
	 * inputs, compiled for exactly that bound, folds nothing, binds no more arguments than the
	 * bound, and computes the right values.
	 */
	@Test(timeout = 30000)
	public void isolatedProcessIsBoundedAsOneArgument() {
		PackedCollection a = new PackedCollection(SIZE).fill(1.0);
		PackedCollection b = new PackedCollection(SIZE).fill(2.0);
		Process<?, ?> sum = (Process<?, ?>) cp(a).add(cp(b));

		Assert.assertFalse(sum instanceof Isolated);
		Assert.assertEquals(1, sum.countLeaves(node -> false, 1000));
		Assert.assertEquals(sum.sumByPosition(node ->
				node.getChildren() == null || node.getChildren().isEmpty() ? 1 : 0, node -> true, 1000),
				sum.countLeaves(node -> true, 1000));
		Assert.assertTrue(Computation.getArgumentBound(sum, 1000) > 1);

		Process<?, ?> isolated = sum.isolate();
		Assert.assertTrue(isolated instanceof Isolated);
		Assert.assertEquals(1, Computation.getArgumentBound(isolated, 1000));

		PackedCollection out = new PackedCollection(SIZE);
		Producer<PackedCollection> total =
				(Producer<PackedCollection>) ((Process<?, ?>) sumOfInputs(inputs(INPUTS))).isolate();
		Computation<Void> assignment = a(cp(out).each(), multiply(total, cp(b)).each());
		int bound = new FoldProbe(new LimitedComputeContext(OptionalInt.empty()), assignment)
				.getBound(Integer.MAX_VALUE - 1);
		Assert.assertTrue("bound=" + bound, bound < INPUTS);

		FoldProbe reader = run(new LimitedComputeContext(OptionalInt.of(bound)), out, assignment,
				2.0 * INPUT_SUM);
		Assert.assertEquals(0, reader.getFolded());
		Assert.assertTrue("arguments=" + reader.getArgumentCount() + " bound=" + bound,
				reader.getArgumentCount() <= bound);
	}

	/**
	 * A kernel compiled without folding is verified against the limit it was judged to fit, so a
	 * bound that under-counts fails at compilation with a cause rather than at the backend; a
	 * kernel that folds is verified against the same limit, and one compiled with no known limit
	 * is never verified.
	 */
	@Test(timeout = 60000)
	public void unfoldedKernelIsVerifiedAgainstTheLimit() {
		FoldProbe unlimited = run(new LimitedComputeContext(OptionalInt.empty()));
		int bound = unlimited.getBound(Integer.MAX_VALUE - 1);
		unlimited.verify(Integer.MAX_VALUE);

		FoldProbe fits = run(new LimitedComputeContext(OptionalInt.of(bound)));
		Assert.assertTrue("arguments=" + fits.getArgumentCount() + " bound=" + bound,
				fits.getArgumentCount() <= bound);
		fits.verify(bound);
		try {
			fits.verify(bound + 1);
			Assert.fail("An argument count past the limit of an unfolded kernel was accepted");
		} catch (HardwareException e) {
			Assert.assertTrue(e.getMessage(), e.getMessage().contains(String.valueOf(bound + 1)));
			Assert.assertTrue(e.getMessage(), e.getMessage().contains("does not report"));
		}

		FoldProbe overflows = run(new LimitedComputeContext(OptionalInt.of(bound - 1)));
		Assert.assertTrue("arguments=" + overflows.getArgumentCount() + " limit=" + (bound - 1),
				overflows.getArgumentCount() <= bound - 1);
		overflows.verify(overflows.getArgumentCount());
	}

	/**
	 * A kernel that fails verification at compilation is discarded rather than kept as compiled:
	 * when a bound under-reports, so that an unfolded kernel is compiled past its limit, the
	 * failure leaves the operation uncompiled with no arguments, and compiling it again fails
	 * again rather than returning the rejected scope.
	 */
	@Test(timeout = 60000)
	public void kernelFailingVerificationIsNotLeftCompiled() {
		PackedCollection out = new PackedCollection(SIZE);
		Computation<Void> computation = a(cp(out).each(), sumOfInputs(inputs(INPUTS)).each());

		FoldProbe underCounted = new FoldProbe(new LimitedComputeContext(OptionalInt.of(UNDER_COUNTED_BOUND)), computation) {
			@Override
			protected int getArgumentBound(int cap) {
				return UNDER_COUNTED_BOUND;
			}
		};

		Assert.assertFalse(underCounted.isFoldingEnabled());
		Assert.assertEquals(0, underCounted.getAllowance());
		underCounted.getInstructionSetManager();

		for (int attempt = 1; attempt <= 2; attempt++) {
			try {
				underCounted.compile();
				Assert.fail("attempt=" + attempt + ": a kernel past its limit compiled without folding");
			} catch (HardwareException e) {
				Assert.assertTrue(e.getMessage(), e.getMessage().contains("limit " + UNDER_COUNTED_BOUND));
				Assert.assertTrue(e.getMessage(), e.getMessage().contains("does not report"));
			}

			Assert.assertFalse("attempt=" + attempt, underCounted.getCompiler().isCompiled());
			Assert.assertNull("attempt=" + attempt, underCounted.getArguments());
			Assert.assertEquals("attempt=" + attempt, 0, underCounted.getFolded());
		}
	}

	/**
	 * A kernel that folds can still exceed the limit when too few of its arguments are small
	 * enough to fold, so it is verified too: a count within the limit passes and one past it fails
	 * at compilation, naming folding as insufficient rather than missing.
	 */
	@Test(timeout = 60000)
	public void foldingKernelIsVerifiedAgainstTheLimit() {
		int bound = run(new LimitedComputeContext(OptionalInt.empty())).getBound(Integer.MAX_VALUE - 1);
		Computation<Void> computation = a(cp(new PackedCollection(SIZE)).each(), sumOfInputs(inputs(INPUTS)).each());
		FoldProbe overflows = new FoldProbe(new LimitedComputeContext(OptionalInt.of(bound - 1)), computation);
		Assert.assertTrue(overflows.isFoldingEnabled());

		overflows.verify(bound - 1);

		try {
			overflows.verify(bound);
			Assert.fail("An argument count past the limit of a folding kernel was accepted");
		} catch (HardwareException e) {
			Assert.assertTrue(e.getMessage(), e.getMessage().contains(String.valueOf(bound)));
			Assert.assertTrue(e.getMessage(), e.getMessage().contains("too few of its arguments"));
		}
	}

	/**
	 * An operation list deeper than the abortable depth reads the abort flag through an argument
	 * that is not a position of its process tree, so it reports that argument; a shallow list
	 * includes no abort scope and reports nothing.
	 */
	@Test(timeout = 60000)
	public void deepOperationListReportsTheAbortArgument() {
		PackedCollection in = new PackedCollection(SIZE).fill(1.0);
		PackedCollection out = new PackedCollection(SIZE);

		OperationList list = new OperationList();
		list.add(a(cp(out).each(), cp(in).each()));
		Assert.assertEquals(0, list.getScopeArgumentCount(Integer.MAX_VALUE));

		for (int depth = 1; depth <= ABORTABLE_DEPTH; depth++) {
			OperationList outer = new OperationList();
			outer.add(list);
			list = outer;
		}

		Assert.assertEquals(ABORTABLE_DEPTH + 1, list.getDepth());
		Assert.assertEquals(1, list.getScopeArgumentCount(Integer.MAX_VALUE));
	}

	/**
	 * A switch prepares and embeds its choices without their being positions of its process
	 * tree, so it reports every argument the choices obtain, and its bound counts them on top of
	 * its own leaves. Compiled under a limit equal to that bound it folds nothing, stays within
	 * the limit, and runs only the chosen branch.
	 */
	@Test(timeout = 60000)
	public void switchReportsTheArgumentsOfItsChoices() {
		PackedCollection decision = new PackedCollection(1);
		decision.clear();
		PackedCollection in = new PackedCollection(SIZE).fill(3.0);
		PackedCollection first = new PackedCollection(SIZE).fill(-1.0);
		PackedCollection second = new PackedCollection(SIZE).fill(-1.0);

		Computation<Void> copy = a(cp(first).each(), cp(in).each());
		Computation<Void> twice = a(cp(second).each(), cp(in).add(cp(in)).each());
		Switch choice = new Switch(cp(decision), List.of(copy, twice));

		int copyBound = copy.getInputArgumentBound(Integer.MAX_VALUE);
		int twiceBound = twice.getInputArgumentBound(Integer.MAX_VALUE);
		Assert.assertTrue("copy=" + copyBound, copyBound >= 2);
		Assert.assertTrue("twice=" + twiceBound + " copy=" + copyBound, twiceBound > copyBound);
		Assert.assertEquals(copyBound + twiceBound, choice.getScopeArgumentCount(Integer.MAX_VALUE));

		FoldProbe unknown = new FoldProbe(new LimitedComputeContext(OptionalInt.empty()), choice);
		int bound = unknown.getBound(Integer.MAX_VALUE - 1);
		Assert.assertEquals(1 + choice.countLeaves(node -> true, Integer.MAX_VALUE - 1) + copyBound + twiceBound, bound);
		Assert.assertTrue("bound=" + bound, bound < MetalOperator.MAX_ARGUMENTS);

		FoldProbe leavesOnly = new FoldProbe(
				new LimitedComputeContext(OptionalInt.of(1 + choice.countLeaves(node -> true, Integer.MAX_VALUE - 1))), choice);
		Assert.assertEquals(Integer.MAX_VALUE, leavesOnly.getAllowance());

		FoldProbe fits = new FoldProbe(new LimitedComputeContext(OptionalInt.of(bound)), choice);
		fits.run();
		Assert.assertEquals(0, fits.getFolded());
		Assert.assertTrue("arguments=" + fits.getArgumentCount() + " bound=" + bound,
				fits.getArgumentCount() <= bound);

		double[] firstValues = first.toArray();
		double[] secondValues = second.toArray();
		for (int i = 0; i < SIZE; i++) {
			assertEquals(3.0, firstValues[i]);
			assertEquals(-1.0, secondValues[i]);
		}
	}

	/**
	 * A switch's bound depends on its choices, which are not inputs, so two switches over the same
	 * decision may reach different folding decisions. That is safe only because a switch has no
	 * signature, so no compiled scope is ever shared between switches: the operation it compiles
	 * to reports no signature either, whichever choices it holds. A signature introduced for
	 * switches must describe the choices before this may change.
	 */
	@Test(timeout = 30000)
	public void switchSharesNoCompiledScope() {
		PackedCollection decision = new PackedCollection(1);
		PackedCollection in = new PackedCollection(SIZE).fill(3.0);
		PackedCollection out = new PackedCollection(SIZE);

		Switch small = new Switch(cp(decision), List.of(a(cp(out).each(), cp(in).each())));
		Switch large = new Switch(cp(decision),
				List.of(a(cp(out).each(), cp(in).add(cp(in)).multiply(cp(in)).each())));
		Assert.assertNotEquals(small.getScopeArgumentCount(Integer.MAX_VALUE),
				large.getScopeArgumentCount(Integer.MAX_VALUE));

		Assert.assertNull(small.signature());
		Assert.assertNull(large.signature());
		Assert.assertNull(small.getMetadata().getSignature());
		Assert.assertNull(large.getMetadata().getSignature());
	}

	/**
	 * A computation prepares its dependent lifecycles along with itself without their being
	 * positions of its process tree, so it reports every argument they obtain; the bound counts
	 * them on top of its own leaves. A limit equal to the bound without them, which the tree alone
	 * would judge to fit, folds instead; a limit equal to the full bound folds nothing, stays
	 * within it, and computes the right values.
	 */
	@Test(timeout = 60000)
	public void boundCountsTheArgumentsOfDependentLifecycles() {
		PackedCollection a = new PackedCollection(SIZE).fill(1.0);
		PackedCollection b = new PackedCollection(SIZE).fill(2.0);
		PackedCollection c = new PackedCollection(SIZE).fill(3.0);
		PackedCollection d = new PackedCollection(SIZE).fill(4.0);

		CollectionProducer plainSum = cp(a).add(cp(b));
		int plainBound = new FoldProbe(new LimitedComputeContext(OptionalInt.empty()),
				a(cp(new PackedCollection(SIZE)).each(), plainSum.each())).getBound(Integer.MAX_VALUE - 1);

		Computation<?> dependent = (Computation<?>) cp(c).multiply(cp(d));
		int dependentBound = dependent.getInputArgumentBound(Integer.MAX_VALUE);
		Assert.assertTrue("dependent=" + dependentBound, dependentBound >= 3);

		CollectionProducer sum = cp(a).add(cp(b));
		int own = ((Computation<?>) sum).getScopeArgumentCount(Integer.MAX_VALUE);
		((CollectionProducerComputationBase) sum).addDependentLifecycle(dependent);
		Assert.assertEquals(own + dependentBound, ((Computation<?>) sum).getScopeArgumentCount(Integer.MAX_VALUE));
		Assert.assertTrue(((Computation<?>) sum).getScopeArgumentCount(1) > 1);

		PackedCollection out = new PackedCollection(SIZE).fill(-1.0);
		Computation<Void> assignment = a(cp(out).each(), sum.each());
		int bound = new FoldProbe(new LimitedComputeContext(OptionalInt.empty()), assignment)
				.getBound(Integer.MAX_VALUE - 1);
		Assert.assertEquals(plainBound + dependentBound, bound);
		Assert.assertTrue("bound=" + bound, bound < MetalOperator.MAX_ARGUMENTS);

		FoldProbe treeOnly = new FoldProbe(new LimitedComputeContext(OptionalInt.of(plainBound)), assignment);
		Assert.assertEquals(Integer.MAX_VALUE, treeOnly.getAllowance());

		FoldProbe fits = new FoldProbe(new LimitedComputeContext(OptionalInt.of(bound)), assignment);
		fits.run();
		Assert.assertEquals(0, fits.getFolded());
		Assert.assertTrue("arguments=" + fits.getArgumentCount() + " bound=" + bound,
				fits.getArgumentCount() <= bound);

		double[] values = out.toArray();
		for (int i = 0; i < SIZE; i++) {
			assertEquals(3.0, values[i]);
		}
	}

	/**
	 * The arguments of dependent lifecycles count toward the structural bound that decides
	 * whether a kernel folds, so they are part of the signature a compiled kernel is shared
	 * under: a computation that has dependents does not share a signature with the same
	 * computation without them, or with one whose dependents obtain a different number of
	 * arguments, while dependents of the same structure over different data leave the
	 * signatures equal. A computation without dependents keeps the signature it had before.
	 */
	@Test(timeout = 30000)
	public void signatureDistinguishesTheArgumentsOfDependentLifecycles() {
		PackedCollection a = new PackedCollection(SIZE).fill(1.0);
		PackedCollection b = new PackedCollection(SIZE).fill(2.0);
		PackedCollection c = new PackedCollection(SIZE).fill(3.0);
		PackedCollection d = new PackedCollection(SIZE).fill(4.0);

		CollectionProducerComputationBase plain = (CollectionProducerComputationBase) cp(a).add(cp(b));
		String plainSignature = plain.signature();
		Assert.assertNotNull(plainSignature);
		Assert.assertFalse(plainSignature, plainSignature.contains("dependentArguments="));
		Assert.assertEquals(plainSignature,
				((CollectionProducerComputationBase) cp(c).add(cp(d))).signature());

		Computation<?> smallDependent = (Computation<?>) cp(c).multiply(cp(d));
		int smallBound = smallDependent.getInputArgumentBound(Integer.MAX_VALUE);
		CollectionProducerComputationBase small = (CollectionProducerComputationBase) cp(a).add(cp(b));
		small.addDependentLifecycle(smallDependent);
		Assert.assertTrue(small.signature(), small.signature().startsWith(plainSignature));
		Assert.assertTrue(small.signature(), small.signature().endsWith("{dependentArguments=" + smallBound + "}"));
		Assert.assertNotEquals(plainSignature, small.signature());

		CollectionProducerComputationBase sameShape = (CollectionProducerComputationBase) cp(c).add(cp(d));
		sameShape.addDependentLifecycle((Computation<?>) cp(a).multiply(cp(b)));
		Assert.assertEquals(small.signature(), sameShape.signature());

		Computation<?> largeDependent = (Computation<?>) cp(c).multiply(cp(d)).multiply(cp(a));
		int largeBound = largeDependent.getInputArgumentBound(Integer.MAX_VALUE);
		Assert.assertTrue("large=" + largeBound + " small=" + smallBound, largeBound > smallBound);
		CollectionProducerComputationBase large = (CollectionProducerComputationBase) cp(a).add(cp(b));
		large.addDependentLifecycle(largeDependent);
		Assert.assertTrue(large.signature(), large.signature().endsWith("{dependentArguments=" + largeBound + "}"));
		Assert.assertNotEquals(small.signature(), large.signature());
	}

	/**
	 * A lifecycle that is a leaf of its process tree but prepares other producers along with
	 * itself reports every argument preparing them obtains: an adapted producer reports those of
	 * the producer it adapts and of each argument producer, and a producer with a rank reports
	 * those of the producer and of the rank. Producers that are not computations and obtain
	 * nothing out of the tree add nothing, and the count stops once it passes the cap.
	 */
	@Test(timeout = 30000)
	public void wrappingLifecyclesReportTheArgumentsOfWhatTheyPrepare() {
		PackedCollection a = new PackedCollection(SIZE).fill(1.0);
		PackedCollection b = new PackedCollection(SIZE).fill(2.0);

		Computation<?> sum = (Computation<?>) cp(a).add(cp(b));
		Computation<?> product = (Computation<?>) cp(a).multiply(cp(b)).multiply(cp(a));
		int sumBound = sum.getInputArgumentBound(Integer.MAX_VALUE);
		int productBound = product.getInputArgumentBound(Integer.MAX_VALUE);
		Assert.assertTrue("sum=" + sumBound, sumBound >= 3);
		Assert.assertTrue("product=" + productBound + " sum=" + sumBound, productBound > sumBound);

		Assert.assertEquals(0, ScopeLifecycle.getPreparedArgumentBound(Stream.of(cp(a), "not a lifecycle"),
				Integer.MAX_VALUE));
		Assert.assertEquals(sumBound + productBound,
				ScopeLifecycle.getPreparedArgumentBound(Stream.of(sum, cp(a), product), Integer.MAX_VALUE));

		AdaptProducer<?> adapted = new AdaptProducer<>((Producer) sum, (Producer) product, cp(b));
		Assert.assertEquals(sumBound + productBound, adapted.getScopeArgumentCount(Integer.MAX_VALUE));
		int capped = adapted.getScopeArgumentCount(1);
		Assert.assertTrue("capped=" + capped, capped > 1);
		Assert.assertTrue("capped=" + capped, capped <= sumBound);

		ProducerWithRankAdapter<?> ranked = new ProducerWithRankAdapter<>((Producer) product, (Producer) sum);
		Assert.assertEquals(productBound + sumBound, ranked.getScopeArgumentCount(Integer.MAX_VALUE));
		Assert.assertEquals(0, new ProducerWithRankAdapter<>(cp(a), cp(b)).getScopeArgumentCount(Integer.MAX_VALUE));
	}

	/**
	 * A reshape prepares the producer it reshapes. A reshaped computation is a child of the
	 * reshape, so its arguments are counted at its own position of the tree and the reshape adds
	 * nothing for it. The same holds for a reshaped producer with a rank, which is a leaf process
	 * of the tree that reports what preparing its producer and rank obtains at its own position.
	 * A reshaped lifecycle that is not a {@link Process} is prepared outside of the tree, so the
	 * reshape reports what preparing it obtains, and stops once it passes the cap.
	 */
	@Test(timeout = 30000)
	public void reshapeReportsTheArgumentsOfAProducerOutsideTheTree() {
		PackedCollection a = new PackedCollection(SIZE).fill(1.0);
		PackedCollection b = new PackedCollection(SIZE).fill(2.0);

		Computation<?> sum = (Computation<?>) cp(a).add(cp(b));
		Computation<?> product = (Computation<?>) cp(a).multiply(cp(b)).multiply(cp(a));
		int sumBound = sum.getInputArgumentBound(Integer.MAX_VALUE);
		int productBound = product.getInputArgumentBound(Integer.MAX_VALUE);

		ReshapeProducer reshapedComputation = new ReshapeProducer(new TraversalPolicy(2, SIZE / 2), (Producer) product);
		Assert.assertEquals(0, reshapedComputation.getScopeArgumentCount(Integer.MAX_VALUE));

		ProducerWithRankAdapter<?> ranked = new ProducerWithRankAdapter<>((Producer) product, (Producer) sum);
		ReshapeProducer reshapedRanked = new ReshapeProducer(new TraversalPolicy(2, SIZE / 2), (Producer) ranked);
		Assert.assertEquals(0, reshapedRanked.getScopeArgumentCount(Integer.MAX_VALUE));
		Assert.assertEquals(productBound + sumBound, ranked.getScopeArgumentCount(Integer.MAX_VALUE));

		AdaptProducer<?> adapted = new AdaptProducer<>((Producer) product, (Producer) sum);
		ReshapeProducer reshapedLifecycle = new ReshapeProducer(new TraversalPolicy(1), (Producer) adapted);
		Assert.assertEquals(productBound + sumBound, reshapedLifecycle.getScopeArgumentCount(Integer.MAX_VALUE));

		int capped = reshapedLifecycle.getScopeArgumentCount(1);
		Assert.assertTrue("capped=" + capped, capped > 1);
		Assert.assertTrue("capped=" + capped, capped <= productBound);
	}

	/**
	 * A kernel whose bound exceeds the limit folds only while aggregation is enabled; with
	 * aggregation disabled it folds nothing, so it is verified against the limit and an argument
	 * count past it fails at compilation naming the cause, while a count within it passes.
	 */
	@Test(timeout = 60000)
	public void kernelThatCannotFoldIsVerifiedAgainstTheLimit() {
		int bound = run(new LimitedComputeContext(OptionalInt.empty())).getBound(Integer.MAX_VALUE - 1);
		Computation<Void> computation = a(cp(new PackedCollection(SIZE)).each(), sumOfInputs(inputs(INPUTS)).each());
		FoldProbe overflows = new FoldProbe(new LimitedComputeContext(OptionalInt.of(bound - 1)), computation);

		Assert.assertTrue(overflows.isFoldingEnabled());

		boolean previous = MemoryDataArgumentMap.enableArgumentAggregation;
		MemoryDataArgumentMap.enableArgumentAggregation = false;

		try {
			Assert.assertFalse(overflows.isFoldingEnabled());
			overflows.verify(bound - 1);

			try {
				overflows.verify(bound);
				Assert.fail("An argument count past the limit of a kernel that cannot fold was accepted");
			} catch (HardwareException e) {
				Assert.assertTrue(e.getMessage(), e.getMessage().contains(String.valueOf(bound)));
				Assert.assertTrue(e.getMessage(), e.getMessage().contains("disabled or unsupported"));
			}
		} finally {
			MemoryDataArgumentMap.enableArgumentAggregation = previous;
		}
	}

	/**
	 * Lowering the aggregate size threshold below the width of the kernel's small inputs removes
	 * them from the aggregate, so a kernel that folds enough of them to fit its limit at the
	 * default threshold can no longer fold any of them and overflows. Folding is still enabled; it
	 * simply has nothing small enough to fold, so compiling the kernel fails at compilation with a
	 * descriptive exception naming the operation, the argument count it declares, and the limit,
	 * rather than at the backend. With the threshold then raised to exactly the input width, the
	 * same kernel at the same limit folds its inputs and compiles within the limit; the follow-up
	 * sets that threshold explicitly rather than relying on the configured default, and the
	 * original threshold is restored when the test ends.
	 *
	 * <p>The limit is set one below the kernel's real unfolded argument count (learned by compiling
	 * it with no folding required), so folding its small inputs is what brings it under the limit.
	 * The overflow is compiled first, before any folding compilation of the same signature, so it
	 * cannot reuse a folded kernel.</p>
	 */
	@Test(timeout = 60000)
	public void loweredAggregateThresholdIsVerifiedAgainstTheLimit() {
		int bound = run(new LimitedComputeContext(OptionalInt.empty())).getBound(Integer.MAX_VALUE - 1);

		FoldProbe unfolded = run(new LimitedComputeContext(OptionalInt.of(bound)));
		Assert.assertEquals(0, unfolded.getFolded());
		int limit = unfolded.getArgumentCount() - 1;

		int previousThreshold = MemoryDataArgumentMap.maxAggregateLength;
		MemoryDataArgumentMap.maxAggregateLength = SIZE - 1;

		try {
			PackedCollection out = new PackedCollection(SIZE).fill(-1.0);
			FoldProbe overflows = new FoldProbe(new LimitedComputeContext(OptionalInt.of(limit)),
					a(cp(out).each(), sumOfInputs(inputs(INPUTS)).each()));

			Assert.assertTrue(overflows.isFoldingEnabled());
			overflows.getInstructionSetManager();

			try {
				overflows.compile();
				Assert.fail("A kernel whose small inputs no longer fold under the lowered threshold compiled past its limit");
			} catch (HardwareException e) {
				Assert.assertTrue(e.getMessage(), e.getMessage().contains(overflows.getName()));
				Assert.assertTrue(e.getMessage(), e.getMessage().contains(
						"declares " + unfolded.getArgumentCount() + " kernel arguments"));
				Assert.assertTrue(e.getMessage(), e.getMessage().contains("argument limit " + limit));
				Assert.assertTrue(e.getMessage(), e.getMessage().contains("too few of its arguments"));
			}

			Assert.assertFalse(overflows.getCompiler().isCompiled());
			Assert.assertNull(overflows.getArguments());
			Assert.assertEquals(0, overflows.getFolded());

			MemoryDataArgumentMap.maxAggregateLength = SIZE;
			FoldProbe fits = run(new LimitedComputeContext(OptionalInt.of(limit)));
			Assert.assertTrue("folded=" + fits.getFolded(), fits.getFolded() >= INPUTS);
			Assert.assertTrue("arguments=" + fits.getArgumentCount() + " limit=" + limit,
					fits.getArgumentCount() <= limit);
		} finally {
			MemoryDataArgumentMap.maxAggregateLength = previousThreshold;
		}
	}

	/**
	 * A sum by position saturates rather than wrapping around, so weights whose total exceeds
	 * the range of an int are still reported as exceeding the cap.
	 */
	@Test(timeout = 30000)
	public void sumByPositionSaturatesInsteadOfOverflowing() {
		PackedCollection a = new PackedCollection(SIZE).fill(1.0);
		PackedCollection b = new PackedCollection(SIZE).fill(2.0);
		Process<?, ?> pair = (Process<?, ?>) cp(a).add(cp(b));
		Assert.assertTrue(pair.countLeaves(node -> true, 100) >= 2);

		int half = Integer.MAX_VALUE / 2 + 1;
		int sum = pair.sumByPosition(node ->
				node.getChildren() == null || node.getChildren().isEmpty() ? half : 0, node -> true, Integer.MAX_VALUE - 1);
		Assert.assertEquals(Integer.MAX_VALUE, sum);
	}

	/**
	 * Assigns to the given output the sum of {@code [[1, 2], [3, 4]]} and {@code [[2, 0], [0, 3]]},
	 * the second either dense or stored compactly through a mask ordering.
	 *
	 * @param out     the 2 x 2 output
	 * @param ordered whether the second input is stored through a mask ordering
	 * @return the assignment
	 */
	private Computation<Void> orderedSum(PackedCollection out, boolean ordered) {
		PackedCollection plain = pack(1.0, 2.0, 3.0, 4.0).reshape(shape(2, 2));
		PackedCollection second = ordered
				? new PackedCollection(shape(2, 2), 1, pack(2.0, 3.0), 0, new IndexMaskTraversalOrdering(pack(0, 3)))
				: pack(2.0, 0.0, 0.0, 3.0).reshape(shape(2, 2));
		return a(cp(out).each(), cp(plain).add(cp(second)).each());
	}

	/**
	 * Runs the {@link #orderedSum(PackedCollection, boolean) ordered sum} under the given context and checks its
	 * output.
	 *
	 * @param context the context to compile and run under
	 * @return the operation that ran
	 */
	private FoldProbe runOrderedSum(LimitedComputeContext context) {
		PackedCollection out = new PackedCollection(shape(2, 2)).fill(-1.0);

		FoldProbe op = new FoldProbe(context, orderedSum(out, true));
		op.run();

		double[] expected = { 3.0, 2.0, 3.0, 7.0 };
		double[] values = out.toArray();
		for (int i = 0; i < expected.length; i++) {
			assertEquals(expected[i], values[i]);
		}

		return op;
	}

	/**
	 * Evaluates a computation whose element at each kernel index is the
	 * {@link #maskedSum(Expression, int) masked sum} under the given context, and checks that
	 * element {@code i} is {@code i + 1}.
	 *
	 * @param tag     a name suffix distinguishing this variant, so that no compiled kernel is
	 *                shared with another variant
	 * @param context the context to compile and run under
	 * @return the evaluable that ran
	 */
	private MaskedSumProbe runMaskedSum(String tag, LimitedComputeContext context) {
		TraversalPolicy shape = shape(MASKED_SUM_WIDTH);
		CollectionExpression expression =
				DefaultCollectionExpression.create(shape, idx -> maskedSum(new KernelIndex(), MASKED_SUM_WIDTH));

		MaskedSumProbe op = new MaskedSumProbe(context,
				new DefaultTraversableExpressionComputation("argumentLimitMaskedSum_" + tag, shape, expression));
		double[] values = op.evaluate().toArray();
		for (int i = 0; i < MASKED_SUM_WIDTH; i++) {
			assertEquals(i + 1.0, values[i]);
		}

		return op;
	}

	/**
	 * Builds a {@link Sum} of {@code n} single-index-masked terms: term {@code j} is {@code j + 1}
	 * where {@code index} is {@code j}, and {@code 0} elsewhere.
	 *
	 * @param index the index of the element whose value the sum is
	 * @param n     the number of masked terms
	 * @return the sum
	 */
	private Expression<?> maskedSum(Expression<?> index, int n) {
		Expression<?>[] terms = new Expression[n];
		for (int j = 0; j < n; j++) {
			terms[j] = Mask.of(index.eq(j), e((double) (j + 1)));
		}

		return Sum.of(terms);
	}

	/**
	 * Computations sharing a signature under the same limited context share one kernel: the
	 * reusing computation replays the fold, reaches the same decision, and reads its own inputs,
	 * whether the shared kernel folds nothing or folds everything.
	 */
	@Test(timeout = 60000)
	public void reuseReproducesTheDecision() {
		int bound = run(new LimitedComputeContext(OptionalInt.empty())).getBound(Integer.MAX_VALUE - 1);

		for (OptionalInt limit : new OptionalInt[] { OptionalInt.of(bound), OptionalInt.of(bound - 1) }) {
			LimitedComputeContext context = new LimitedComputeContext(limit);
			FoldProbe first = run(context);
			FoldProbe second = run(context);
			Assert.assertEquals("limit=" + limit, first.getFolded(), second.getFolded());
		}
	}

	/**
	 * A computation reusing a kernel that folds nothing is bound through its substitutions alone
	 * and is never prepared: its argument map folds nothing, so replaying the fold could only
	 * confirm the empty layout the compiled kernel was verified to have. A computation reusing a
	 * kernel that folds is prepared, because replaying the fold is what lays out its own aggregate.
	 * Either way the kernel is reused rather than compiled again, and it reads the reusing
	 * computation's own inputs.
	 */
	@Test(timeout = 60000)
	public void reuseReplaysTheFoldOnlyWhenTheKernelFolds() {
		int bound = run(new LimitedComputeContext(OptionalInt.empty())).getBound(Integer.MAX_VALUE - 1);

		for (int limit : new int[] { bound, bound - 1 }) {
			LimitedComputeContext context = new LimitedComputeContext(OptionalInt.of(limit));
			FoldProbe compiled = run(context);

			PackedCollection out = new PackedCollection(SIZE).fill(-1.0);
			Assignment<PackedCollection> assignment = a(cp(out).each(), sumOfInputs(inputs(INPUTS)).each());
			FoldProbe reused = run(context, out, assignment);

			boolean folds = limit < bound;
			Assert.assertFalse("limit=" + limit, reused.getCompiler().isCompiled());
			Assert.assertEquals("limit=" + limit, compiled.getFolded(), reused.getFolded());
			Assert.assertEquals("limit=" + limit, folds, reused.getFolded() > 0);
			Assert.assertEquals("limit=" + limit, folds, assignment.getArguments() != null);
		}
	}

	/**
	 * A computation that reuses a kernel without aggregation is never prepared, and the kernel still
	 * reads only that computation's inputs and writes only its output. The reusing inputs differ
	 * from those the kernel was compiled with, so a binding left to the compiled computation would
	 * produce the compiled sum rather than the reusing one. When the reusing inputs then change in
	 * place, running the operation again produces the new sum with the computation still
	 * unprepared, and the compiled computation's output is never written by the reuse.
	 */
	@Test(timeout = 60000)
	public void unpreparedReuseReadsOnlyTheReusingComputation() {
		int bound = run(new LimitedComputeContext(OptionalInt.empty())).getBound(Integer.MAX_VALUE - 1);
		LimitedComputeContext context = new LimitedComputeContext(OptionalInt.of(bound));

		PackedCollection compiledOut = new PackedCollection(SIZE).fill(-1.0);
		FoldProbe compiled = run(context, compiledOut, a(cp(compiledOut).each(), sumOfInputs(inputs(INPUTS)).each()));
		Assert.assertTrue(compiled.getCompiler().isCompiled());
		Assert.assertEquals(0, compiled.getFolded());

		PackedCollection[] inputs = inputs(INPUTS, REUSE_SCALE);
		PackedCollection out = new PackedCollection(SIZE).fill(-1.0);
		Assignment<PackedCollection> assignment = a(cp(out).each(), sumOfInputs(inputs).each());
		FoldProbe reused = run(context, out, assignment, REUSE_SCALE * INPUT_SUM);

		Assert.assertFalse(reused.getCompiler().isCompiled());
		Assert.assertEquals(0, reused.getFolded());
		Assert.assertNull("the reusing computation was prepared", assignment.getArguments());
		assertFilledWith(INPUT_SUM, compiledOut);

		for (int i = 0; i < INPUTS; i++) {
			inputs[i].fill(-(i + 1.0));
		}

		out.clear();
		reused.run();
		assertFilledWith(-INPUT_SUM, out);
		Assert.assertNull("the reusing computation was prepared", assignment.getArguments());
		assertFilledWith(INPUT_SUM, compiledOut);
	}

	/**
	 * The scope preparation a reuse skips is the replay of the fold against the reusing operation's
	 * own argument map. Performing that replay explicitly shows what skipping it loses: against a
	 * map without aggregation it lays out no aggregate, so it describes exactly the empty layout the
	 * compiled kernel was verified to have, while against a map with aggregation (which a reuse
	 * still replays) it reproduces the compiled kernel's positions. In both cases the preparation it
	 * leaves on the computation changes nothing the reused kernel reads: running the reuse again
	 * afterwards produces the same values.
	 */
	@Test(timeout = 60000)
	public void skippedReplayWouldDescribeNoAggregate() {
		int bound = run(new LimitedComputeContext(OptionalInt.empty())).getBound(Integer.MAX_VALUE - 1);

		for (int limit : new int[] { bound, bound - 1 }) {
			LimitedComputeContext context = new LimitedComputeContext(OptionalInt.of(limit));
			FoldProbe compiled = run(context);
			AggregateLayout layout = compiled.getCompiledLayout();
			Assert.assertNotNull("limit=" + limit, layout);

			PackedCollection out = new PackedCollection(SIZE).fill(-1.0);
			Assignment<PackedCollection> assignment = a(cp(out).each(),
					sumOfInputs(inputs(INPUTS, REUSE_SCALE)).each());
			FoldProbe reused = run(context, out, assignment, REUSE_SCALE * INPUT_SUM);
			Assert.assertFalse("limit=" + limit, reused.getCompiler().isCompiled());

			boolean aggregates = limit < bound;
			MemoryDataArgumentMap replay = reused.replayPreparation();
			try {
				Assert.assertEquals("limit=" + limit, aggregates, replay.isAggregationEnabled());
				Assert.assertEquals("limit=" + limit, aggregates, replay.hasReplacements());
				Assert.assertEquals("limit=" + limit, compiled.getFolded(), replay.getFoldedArgumentCount());
				Assert.assertEquals("limit=" + limit, layout.getPositions(), replay.describeAggregatePositions());
				Assert.assertTrue("limit=" + limit, replay.reproduces(layout));
				if (!aggregates) {
					Assert.assertEquals("[]", layout.getPositions());
					Assert.assertEquals(0, replay.getAggregateLength());
				}

				Assert.assertNotNull("limit=" + limit, assignment.getArguments());

				out.fill(-1.0);
				reused.run();
				assertFilledWith(REUSE_SCALE * INPUT_SUM, out);
			} finally {
				replay.destroy();
			}
		}
	}

	/**
	 * A {@link PreparationSensitiveComputation} adds {@code 1} to its input when its scope is
	 * generated after it was prepared and {@code -1} when it was not, so an all-ones input
	 * produces all twos only from a correctly prepared scope. Its input is too large to aggregate.
	 * Under a limit the kernel provably fits, the reusing computation is never prepared, because
	 * its argument map performs no aggregation; with no known limit its map aggregates, so it is
	 * prepared to replay the fold. In both cases the kernel is reused rather than compiled again,
	 * and both computations produce all twos.
	 */
	@Test(timeout = 60000)
	public void reusedKernelIsTheCorrectlyPreparedScope() {
		for (boolean limited : new boolean[] { true, false }) {
			String name = "argumentLimitPreparationProbe_" + (limited ? "limited" : "unlimited");
			int bound = new MaskedSumProbe(new LimitedComputeContext(OptionalInt.empty()),
					preparationProbe(name)).getBound(Integer.MAX_VALUE - 1);
			LimitedComputeContext context = new LimitedComputeContext(limited
					? OptionalInt.of(bound) : OptionalInt.empty());

			PreparationSensitiveComputation compiledComputation = preparationProbe(name);
			MaskedSumProbe compiled = new MaskedSumProbe(context, compiledComputation);
			assertPreparationProbeOutput(compiled.evaluate());
			Assert.assertTrue("limited=" + limited, compiled.getCompiler().isCompiled());
			Assert.assertTrue("limited=" + limited, compiledComputation.isPrepared());

			PreparationSensitiveComputation reusingComputation = preparationProbe(name);
			MaskedSumProbe reused = new MaskedSumProbe(context, reusingComputation);
			assertPreparationProbeOutput(reused.evaluate());
			Assert.assertFalse("limited=" + limited, reused.getCompiler().isCompiled());
			Assert.assertEquals("limited=" + limited, 0, reused.getFolded());
			Assert.assertEquals("limited=" + limited, !limited, reusingComputation.isPrepared());

			assertPreparationProbeOutput(reused.evaluate());
		}
	}

	/**
	 * Creates a {@link PreparationSensitiveComputation} over a fresh input filled with ones.
	 *
	 * @param name the name of the computation, shared by computations meant to share a kernel
	 * @return the computation
	 */
	private PreparationSensitiveComputation preparationProbe(String name) {
		PackedCollection input = new PackedCollection(PREPARATION_PROBE_SIZE).fill(1.0);
		return new PreparationSensitiveComputation(name, shape(PREPARATION_PROBE_SIZE), cp(input));
	}

	/**
	 * Asserts that every element of a {@link PreparationSensitiveComputation}'s output over an
	 * all-ones input is {@code 2}, the value only a correctly prepared scope produces.
	 *
	 * @param output the output to check
	 */
	private void assertPreparationProbeOutput(PackedCollection output) {
		double[] values = output.toArray();
		Assert.assertEquals(PREPARATION_PROBE_SIZE, values.length);
		for (double value : values) {
			assertEquals(2.0, value);
		}
	}

	/**
	 * Builds the probe assignment over fresh inputs, runs it under the given context, and checks
	 * that every output element is the sum of the inputs.
	 *
	 * @param context the context to compile and run under
	 * @return the operation that ran
	 */
	private FoldProbe run(LimitedComputeContext context) {
		PackedCollection out = new PackedCollection(SIZE).fill(-1.0);
		return run(context, out, a(cp(out).each(), sumOfInputs(inputs(INPUTS)).each()));
	}

	/**
	 * Runs the given probe assignment, which assigns the sum of fresh {@link #inputs(int) inputs}
	 * to {@code out}, under the given context, and checks that every output element is the sum of
	 * the inputs.
	 *
	 * @param context    the context to compile and run under
	 * @param out        the output the assignment writes
	 * @param assignment the probe assignment
	 * @return the operation that ran
	 */
	private FoldProbe run(LimitedComputeContext context, PackedCollection out, Computation<Void> assignment) {
		return run(context, out, assignment, INPUT_SUM);
	}

	/**
	 * Runs the given assignment to {@code out} under the given context, and checks that every
	 * output element is the expected value.
	 *
	 * @param context    the context to compile and run under
	 * @param out        the output the assignment writes
	 * @param assignment the assignment
	 * @param expected   the value every output element must have
	 * @return the operation that ran
	 */
	private FoldProbe run(LimitedComputeContext context, PackedCollection out,
						  Computation<Void> assignment, double expected) {
		FoldProbe op = new FoldProbe(context, assignment);
		op.run();
		assertFilledWith(expected, out);
		return op;
	}

	/**
	 * Asserts that every element of the given collection is the expected value.
	 *
	 * @param expected the expected value
	 * @param values   the collection to check
	 */
	private void assertFilledWith(double expected, PackedCollection values) {
		double[] actual = values.toArray();
		Assert.assertEquals(SIZE, actual.length);
		for (int i = 0; i < SIZE; i++) {
			assertEquals(expected, actual[i]);
		}
	}

	/**
	 * Creates the probe inputs, the {@code i}-th filled with {@code i + 1}.
	 *
	 * @param count the number of inputs
	 * @return the inputs
	 */
	private static PackedCollection[] inputs(int count) {
		return inputs(count, 1.0);
	}

	/**
	 * Creates probe inputs, the {@code i}-th filled with {@code scale * (i + 1)}, so that they sum
	 * to {@code scale} times the sum of the default {@link #inputs(int) inputs}.
	 *
	 * @param count the number of inputs
	 * @param scale the factor applied to every input value
	 * @return the inputs
	 */
	private static PackedCollection[] inputs(int count, double scale) {
		PackedCollection[] inputs = new PackedCollection[count];
		for (int i = 0; i < count; i++) {
			inputs[i] = new PackedCollection(SIZE).fill(scale * (i + 1.0));
		}

		return inputs;
	}

	/**
	 * Describes the sum of the given inputs as one computation graph.
	 *
	 * @param inputs the inputs to sum
	 * @return the producer of their sum
	 */
	private CollectionProducer sumOfInputs(PackedCollection[] inputs) {
		CollectionProducer sum = cp(inputs[0]);
		for (int i = 1; i < inputs.length; i++) {
			sum = sum.add(cp(inputs[i]));
		}

		return sum;
	}

	/**
	 * Counts the leaves of the process tree of the given producer.
	 *
	 * @param producer the producer, which must be a {@link Process}
	 * @param cap      the cap passed to {@link Process#countLeaves(java.util.function.Predicate, int)}
	 * @return the capped leaf count
	 */
	private static int leaves(CollectionProducer producer, int cap) {
		return ((Process<?, ?>) producer).countLeaves(node -> true, cap);
	}

	/**
	 * An operation that reports how many arguments its kernel folded and its structural
	 * argument bound.
	 */
	private static class FoldProbe extends AcceleratedComputationOperation<Void> {
		/**
		 * Creates the probe for the given computation under the given context.
		 *
		 * @param context     the compute context
		 * @param computation the computation
		 */
		FoldProbe(ComputeContext<MemoryData> context, Computation<Void> computation) {
			super(context, computation);
		}

		/** Returns the number of arguments folded into this operation's aggregate. */
		int getFolded() {
			return argumentMap == null ? 0 : argumentMap.getFoldedArgumentCount();
		}

		/**
		 * Returns this operation's structural argument bound.
		 *
		 * @param cap the cap passed to the bound
		 * @return the bound
		 */
		int getBound(int cap) {
			return getArgumentBound(cap);
		}

		/** Returns the arguments compilation may add to this operation's kernel. */
		int getAllowance() {
			return getArgumentAllowance();
		}

		/** Returns the number of arguments this operation's compiled kernel declares. */
		int getArgumentCount() {
			return getArgumentVariables().size();
		}

		/**
		 * Verifies the given argument count against this operation's limit.
		 *
		 * @param argumentCount the argument count to verify
		 */
		void verify(int argumentCount) {
			verifyArgumentLimit(argumentCount);
		}

		/** Returns whether this operation's argument map folds eligible arguments. */
		boolean isFoldingEnabled() {
			return isArgumentFoldingEnabled();
		}

		/** Returns the aggregate layout recorded when this operation's shared kernel was compiled. */
		AggregateLayout getCompiledLayout() {
			return ((ScopeInstructionsManager<?>) getInstructionSetManager()).getAggregateLayout();
		}

		/**
		 * Prepares this operation's computation against a fresh argument map, as reuse verification
		 * does when the reusing operation's map performs aggregation, and returns that map. The
		 * caller owns the map and must destroy it.
		 *
		 * @return the argument map the computation was prepared against
		 */
		MemoryDataArgumentMap replayPreparation() {
			ScopeInstructionsManager<?> manager = (ScopeInstructionsManager<?>) getInstructionSetManager();
			MemoryDataArgumentMap map = createArgumentMap();
			getCompiler().prepareScope(map, manager.getKernelStructureContext(getComputation()));
			return map;
		}
	}

	/**
	 * An evaluable that reports how many arguments its kernel declares and folded, its structural
	 * argument bound, and the allowance that bound leaves under the limit.
	 */
	private static class MaskedSumProbe extends AcceleratedComputationEvaluable<PackedCollection> {
		/**
		 * Creates the probe for the given computation under the given context.
		 *
		 * @param context     the compute context
		 * @param computation the computation
		 */
		MaskedSumProbe(ComputeContext<MemoryData> context, Computation<PackedCollection> computation) {
			super(context, computation);
		}

		/** Returns the number of arguments folded into this operation's aggregate. */
		int getFolded() {
			return argumentMap == null ? 0 : argumentMap.getFoldedArgumentCount();
		}

		/**
		 * Returns this operation's structural argument bound.
		 *
		 * @param cap the cap passed to the bound
		 * @return the bound
		 */
		int getBound(int cap) {
			return getArgumentBound(cap);
		}

		/** Returns the number of arguments this operation's compiled kernel declares. */
		int getArgumentCount() {
			return getArgumentVariables().size();
		}

		/** Returns the arguments compilation may add to this operation's kernel. */
		int getAllowance() {
			return getArgumentAllowance();
		}
	}

	/**
	 * A computation whose scope depends on whether it was prepared: each element is its input
	 * element plus {@code 1} when its expression is built after
	 * {@link #prepareScope(ArgumentProvider, KernelStructureContext) scope preparation}, and plus
	 * {@code -1} when it is built without it. It generates a signature, so computations of the same
	 * name and shape share one compiled kernel.
	 */
	private static class PreparationSensitiveComputation extends DefaultTraversableExpressionComputation
			implements ExpressionFeatures {
		/** Whether this computation's scope has been prepared. */
		private boolean prepared;

		/**
		 * Creates the computation over the given input.
		 *
		 * @param name  the name of the computation
		 * @param shape the shape of the input and of the output
		 * @param input the input
		 */
		PreparationSensitiveComputation(String name, TraversalPolicy shape, Producer<PackedCollection> input) {
			super(name, shape, true, args -> null, input);
		}

		/** Returns whether this computation's scope has been prepared. */
		boolean isPrepared() {
			return prepared;
		}

		@Override
		public void prepareScope(ArgumentProvider manager, KernelStructureContext context) {
			super.prepareScope(manager, context);
			prepared = true;
		}

		@Override
		protected CollectionExpression getExpression(TraversableExpression... args) {
			double offset = prepared ? 1.0 : -1.0;
			return DefaultCollectionExpression.create(getShape(),
					idx -> Sum.of(args[1].getValueAt(idx), e(offset)));
		}
	}

	/**
	 * The local compute context, reporting an explicit argument limit in place of its own.
	 */
	private static class LimitedComputeContext implements ComputeContext<MemoryData> {
		/** The context every operation is delegated to. */
		private final ComputeContext<MemoryData> delegate;

		/** The limit this context reports. */
		private final OptionalInt limit;

		/**
		 * Wraps the local compute context.
		 *
		 * @param limit the limit to report
		 */
		LimitedComputeContext(OptionalInt limit) {
			this.delegate = Hardware.getLocalHardware().getComputeContext();
			this.limit = limit;
		}

		@Override
		public OptionalInt getArgumentLimit() { return limit; }

		@Override
		public DataContext<MemoryData> getDataContext() { return delegate.getDataContext(); }

		@Override
		public LanguageOperations getLanguage() { return delegate.getLanguage(); }

		@Override
		public InstructionSet deliver(Scope scope) { return delegate.deliver(scope); }

		@Override
		public void runLater(Runnable runnable) { delegate.runLater(runnable); }

		@Override
		public boolean isExecutorThread() { return delegate.isExecutorThread(); }

		@Override
		public boolean isCPU() { return delegate.isCPU(); }

		@Override
		public int getLaneCount() { return delegate.getLaneCount(); }

		@Override
		public Semaphore copy(MemoryData source, MemoryData destination, Semaphore dependsOn) {
			return delegate.copy(source, destination, dependsOn);
		}

		@Override
		public boolean isProfiling() { return delegate.isProfiling(); }

		@Override
		public void destroy() { }

		@Override
		public boolean isDestroyed() { return delegate.isDestroyed(); }
	}
}
