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
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.concurrent.Submittable;
import io.almostrealism.lifecycle.Memoizing;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.profile.OperationWithInfo;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Factor;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.StagedCollectionEvaluable;
import org.almostrealism.collect.computations.DynamicCollectionProducer;
import org.almostrealism.color.computations.AdaptProducerRGB;
import org.almostrealism.graph.Cell;
import org.almostrealism.graph.Receptor;
import org.almostrealism.hardware.DestinationEvaluable;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.hardware.OperationListRunner;
import org.almostrealism.hardware.computations.DelegatedProducer;
import org.almostrealism.hardware.computations.HardwareEvaluable;
import org.almostrealism.hardware.computations.Periodic;
import org.almostrealism.hardware.mem.Bytes;
import org.almostrealism.hardware.mem.Heap;
import org.almostrealism.hardware.mem.NativeRef;
import org.almostrealism.lifecycle.RepeatedRunnable;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.ReleaseCountingEvaluable;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.lang.ref.Reference;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * A top-level {@link io.almostrealism.relation.Producer#evaluate(Object...)} of an expression with
 * an input-free sub-computation leaves nothing allocated but its result. The sub-computation
 * compiles to a constant argument of the outer kernel, which the outer operation evaluates once
 * and memoizes; the operation built for a single evaluation must release that memoized value once
 * the result has been produced, without help from the garbage collector.
 */
public class ProducerEvaluateReleaseTest extends TestSuiteBase implements AllocationTestFeatures {
	/** Rows of the evaluated value. */
	private static final int ROWS = 256;

	/** Columns of the evaluated value. */
	private static final int COLUMNS = 256;

	/** How long a reading may take to settle after a release, in milliseconds. */
	private static final long SETTLE_MILLIS = 2000;

	/** How long memory that must not be released is watched, in milliseconds. */
	private static final long PERSIST_MILLIS = 200;

	/** How many evaluations are repeated to show that nothing accumulates. */
	private static final int REPEATS = 5;

	/**
	 * The angle between consecutive elements, in radians. It keeps every angle small enough that
	 * a single-precision cosine is accurate to well within the tolerance of the checks.
	 */
	private static final double ANGLE_STEP = 0.001;

	/**
	 * After the evaluation only the result is held, after destroying the result nothing is held,
	 * and the result read before it was destroyed has the expected values, so nothing it depends
	 * on was released underneath it. The producer stays reachable throughout, so the collector
	 * cannot be what releases the constant.
	 */
	@Test(timeout = 120000)
	public void evaluationKeepsOnlyItsResult() {
		TraversalPolicy shape = shape(ROWS, COLUMNS);
		Set<NativeRef<?>> baseline = allocatedBlocks();

		CollectionProducer producer = constantExpression(shape);
		PackedCollection result = producer.evaluate();
		long resultBytes = allocatedMemoryOf(List.of(result));
		assertTrue("the result must be allocated", resultBytes > 0);

		long held = settledAllocatedSince(baseline, resultBytes, SETTLE_MILLIS);
		assertEquals("only the result may remain allocated after the evaluation: " +
				describeAllocatedMemory(5), resultBytes, held);

		for (int i : new int[] { 0, 1, ROWS * COLUMNS / 2 + 7, ROWS * COLUMNS - 1 }) {
			assertEquals(expected(i), result.toDouble(i), 1e-5);
		}

		result.destroy();
		assertEquals("nothing may remain allocated after the result is destroyed: " +
				describeAllocatedMemory(5), 0, settledAllocatedSince(baseline, 0, SETTLE_MILLIS));
		Reference.reachabilityFence(producer);
	}

	/**
	 * Repeating the evaluation and destroying each result does not grow the memory allocated,
	 * which is what the leak of one constant per evaluation looked like. Every producer stays
	 * reachable, so the collector cannot be what releases the constants.
	 */
	@Test(timeout = 120000)
	public void repeatedEvaluationsDoNotAccumulate() {
		TraversalPolicy shape = shape(ROWS, COLUMNS);
		List<CollectionProducer> producers = new ArrayList<>();
		Set<NativeRef<?>> baseline = allocatedBlocks();

		for (int r = 0; r < REPEATS; r++) {
			CollectionProducer producer = constantExpression(shape);
			producers.add(producer);

			PackedCollection result = producer.evaluate();
			assertEquals(0.01, result.toDouble(0), 1e-5);
			result.destroy();
		}

		assertEquals("repeated evaluations must not accumulate memory: " + describeAllocatedMemory(5),
				0, settledAllocatedSince(baseline, 0, SETTLE_MILLIS));
		Reference.reachabilityFence(producers);
	}

	/**
	 * A producer that combines others on the host forwards the release to the evaluables it
	 * created from them, which nothing else refers to: one top-level evaluation of the
	 * combination releases its input exactly once, and the value is the expected one.
	 */
	@Test(timeout = 120000)
	public void combiningProducersForwardTheRelease() {
		TraversalPolicy shape = shape(1);
		PackedCollection value = pack(3.0);
		AtomicInteger releases = new AtomicInteger();
		Producer<PackedCollection> input = () -> ReleaseCountingEvaluable.returning(value, releases);
		Function<PackedCollection[], Function<Object[], PackedCollection>> first = in -> args -> in[0];

		List<Producer<PackedCollection>> combinations = List.of(
				new AdaptProducer<>(() -> args -> (PackedCollection) args[0], input),
				new DynamicCollectionProducer(shape, first, false, true, input),
				new DynamicCollectionProducer(shape, first, true, true, input),
				c(shape, new DynamicCollectionProducer(shape, first, false, true, input), c(0.0)),
				cp(pack(0.0)).add(new DynamicCollectionProducer(shape, first, false, true, input)),
				new AdaptProducerRGB(() -> args -> (PackedCollection) args[0], input),
				new DelegatedProducer<>(input, false),
				Cell.of((Factor<PackedCollection>) in -> in).apply(input));

		for (int i = 0; i < combinations.size(); i++) {
			releases.set(0);
			PackedCollection result = combinations.get(i).evaluate();
			assertEquals(3.0, result.toDouble(0), 1e-5);
			Assert.assertEquals("combination " + i + " must release its input once", 1, releases.get());
		}
	}

	/**
	 * A failed evaluation still releases what the evaluable memoized, and is the failure the
	 * caller sees even when the release fails too, which it carries as suppressed.
	 */
	@Test(timeout = 10000)
	public void failedEvaluationIsNotHiddenByTheRelease() {
		IllegalStateException failure = new IllegalStateException("evaluation failed");
		IllegalArgumentException releaseFailure = new IllegalArgumentException("release failed");
		AtomicInteger releases = new AtomicInteger();

		Producer<PackedCollection> producer = () -> new ReleaseCountingEvaluable<>(args -> {
			throw failure;
		}, releases, releaseFailure);

		IllegalStateException thrown =
				Assert.assertThrows(IllegalStateException.class, () -> producer.evaluate());
		Assert.assertSame(failure, thrown);
		Assert.assertArrayEquals(new Throwable[] { releaseFailure }, thrown.getSuppressed());
		Assert.assertEquals(1, releases.get());
	}

	/** A release that fails after a successful evaluation is reported, having been tried once. */
	@Test(timeout = 10000)
	public void failedReleaseAfterEvaluationIsReported() {
		IllegalArgumentException releaseFailure = new IllegalArgumentException("release failed");
		AtomicInteger releases = new AtomicInteger();
		Producer<PackedCollection> producer =
				() -> new ReleaseCountingEvaluable<>(args -> null, releases, releaseFailure);

		Assert.assertSame(releaseFailure,
				Assert.assertThrows(IllegalArgumentException.class, () -> producer.evaluate()));
		Assert.assertEquals(1, releases.get());
	}

	/**
	 * The released constant belongs to the operation, which is shared by every evaluation of the
	 * same producer: after the release, both another top-level evaluation and an evaluable held
	 * by a caller evaluate it again and produce correct values, and every earlier result is
	 * still intact.
	 */
	@Test(timeout = 120000)
	public void sharedOperationRemainsUsableAfterRelease() {
		CollectionProducer producer = constantExpression(shape(ROWS, COLUMNS));
		int last = ROWS * COLUMNS - 1;

		PackedCollection first = producer.evaluate();
		Evaluable<? extends PackedCollection> held = Process.optimized(producer).get();
		PackedCollection second = held.evaluate();
		PackedCollection third = producer.evaluate();
		PackedCollection fourth = held.evaluate();

		for (PackedCollection result : List.of(first, second, third, fourth)) {
			assertEquals(expected(last), result.toDouble(last), 1e-5);
		}

		List.of(first, second, third, fourth).forEach(PackedCollection::destroy);
	}

	/**
	 * Top-level evaluations on one thread, each releasing the shared operation's constants, do
	 * not disturb an evaluable held and evaluated on another thread at the same time: every
	 * result on both threads has the expected values.
	 *
	 * @throws Exception if the evaluations on the other thread fail
	 */
	@Test(timeout = 240000)
	public void releaseDuringConcurrentEvaluationKeepsValues() throws Exception {
		CollectionProducer producer = constantExpression(shape(ROWS, COLUMNS));
		Evaluable<? extends PackedCollection> held = Process.optimized(producer).get();
		int evaluations = REPEATS * 4;
		ExecutorService executor = Executors.newSingleThreadExecutor();

		try {
			Future<?> concurrent = executor.submit(() -> {
				for (int r = 0; r < evaluations; r++) {
					assertExpectedAndDestroy(held.evaluate());
				}
			});

			for (int r = 0; r < evaluations; r++) {
				assertExpectedAndDestroy(producer.evaluate());
			}

			concurrent.get();
		} finally {
			executor.shutdownNow();
		}
	}

	/**
	 * An operation first evaluated while a {@link Heap} stage is active, so that its constant is
	 * evaluated within the stage, produces correct values when it is used again after the stage
	 * has exited, both through a held evaluable and through a top-level evaluation.
	 */
	@Test(timeout = 120000)
	public void constantEvaluatedInHeapStageRemainsUsable() {
		CollectionProducer producer = constantExpression(shape(ROWS, COLUMNS));
		Evaluable<? extends PackedCollection> held = Process.optimized(producer).get();
		Heap heap = new Heap(ROWS * COLUMNS * 4, ROWS * COLUMNS * 4);

		try {
			heap.use(() -> Heap.stage(() -> assertExpectedAndDestroy(held.evaluate())));
			assertExpectedAndDestroy(held.evaluate());
			assertExpectedAndDestroy(producer.evaluate());
		} finally {
			heap.destroy();
		}
	}

	/**
	 * The operation that evaluated a constant is the only owner of its value: a {@link Heap}
	 * stage that was active during the evaluation does not destroy it, so it remains allocated
	 * after the stage exits exactly as it does without a stage, until the operation releases it.
	 * A destroyed result may be freed a moment later, so each reading waits for it to settle.
	 */
	@Test(timeout = 120000)
	public void constantIsNotOwnedByHeapStage() {
		CollectionProducer producer = constantExpression(shape(ROWS, COLUMNS));
		Evaluable<? extends PackedCollection> held = Process.optimized(producer).get();
		Heap heap = new Heap(ROWS * COLUMNS * 4, ROWS * COLUMNS * 4);

		try {
			Runnable staged = () -> heap.use(() -> Heap.stage(() -> assertExpectedAndDestroy(held.evaluate())));
			staged.run();
			Memoizing.releaseMemoized(held);
			Set<NativeRef<?>> baseline = allocatedBlocks();

			PackedCollection result = held.evaluate();
			long resultBytes = allocatedMemoryOf(List.of(result));
			assertExpectedAndDestroy(result);
			long cached = settledAllocatedSince(baseline, resultBytes, SETTLE_MILLIS);
			assertEquals("only the constant, which is as large as the result, must remain",
					resultBytes, cached);
			Memoizing.releaseMemoized(held);
			assertEquals(0, settledAllocatedSince(baseline, 0, SETTLE_MILLIS));

			staged.run();
			assertEquals("the stage must not destroy the constant",
					cached, settledAllocatedSince(baseline, cached, SETTLE_MILLIS));
			assertEquals("the constant must stay allocated after the stage",
					cached, settledAllocatedSince(baseline, cached - 1, PERSIST_MILLIS));
			Memoizing.releaseMemoized(held);
			assertEquals("the constant must be destroyed by the release",
					0, settledAllocatedSince(baseline, 0, SETTLE_MILLIS));
		} finally {
			heap.destroy();
		}
	}

	/**
	 * Operations compiled and evaluated within a {@link Heap} stage let go of their constants when
	 * the stage exits, so that staged work which compiles something new every time does not grow
	 * the memory allocated. The operations stay reachable, so the collector cannot be what
	 * releases the constants, and they stay usable after the stage.
	 */
	@Test(timeout = 120000)
	public void constantsOfOperationsCompiledInHeapStageAreReleasedOnExit() {
		TraversalPolicy shape = shape(ROWS, COLUMNS);
		List<Evaluable<? extends PackedCollection>> compiled = new ArrayList<>();
		Heap heap = new Heap(ROWS * COLUMNS * 4, ROWS * COLUMNS * 4);

		try {
			Set<NativeRef<?>> baseline = allocatedBlocks();

			for (int r = 0; r < REPEATS; r++) {
				heap.use(() -> Heap.stage(() -> {
					Evaluable<? extends PackedCollection> evaluable =
							Process.optimized(constantExpression(shape)).get();
					compiled.add(evaluable);
					assertExpectedAndDestroy(evaluable.evaluate());
				}));
			}

			assertEquals("staged operations must not accumulate constants: " + describeAllocatedMemory(5),
					0, settledAllocatedSince(baseline, 0, SETTLE_MILLIS));
			compiled.forEach(evaluable -> assertExpectedAndDestroy(evaluable.evaluate()));
		} finally {
			heap.destroy();
		}
	}

	/**
	 * The evaluable a producer compiles to is {@link Memoizing}, which is what lets
	 * {@link io.almostrealism.relation.Producer#evaluate(Object...)} release its constants, and
	 * releasing it explicitly, twice, leaves it usable.
	 */
	@Test(timeout = 120000)
	public void compiledEvaluableIsMemoizing() {
		CollectionProducer producer = constantExpression(shape(ROWS, COLUMNS));
		Evaluable<? extends PackedCollection> held = Process.optimized(producer).get();
		assertTrue("a compiled evaluable must be Memoizing", held instanceof Memoizing);

		assertExpectedAndDestroy(held.evaluate());
		Assert.assertSame(held, Memoizing.releaseMemoized(held));
		Memoizing.releaseMemoized(held);
		assertExpectedAndDestroy(held.evaluate());
	}

	/**
	 * The runner a non-uniform {@link org.almostrealism.hardware.OperationList} compiles to is
	 * {@link Memoizing}, and releasing it releases every member that memoizes exactly once, so
	 * a holder of the runner (such as the evaluable of a cell's resultant) reaches the constants
	 * each member operation memoized.
	 */
	@Test(timeout = 10000)
	public void operationListRunnerForwardsTheRelease() {
		AtomicInteger runs = new AtomicInteger();
		AtomicInteger releases = new AtomicInteger();
		Evaluable<Integer> run = args -> runs.incrementAndGet();

		Runnable plain = runs::incrementAndGet;
		OperationListRunner runner = new OperationListRunner(
				new OperationMetadata("release", "release forwarding"),
				List.of(new ReleaseCountingEvaluable<>(run, releases), plain,
						new ReleaseCountingEvaluable<>(run, releases)), null, null);

		runner.run();
		assertEquals(3, runs.get());

		Assert.assertSame(runner, Memoizing.releaseMemoized(runner));
		assertEquals("each memoizing member must be released once", 2, releases.get());

		runner.run();
		assertEquals("the runner must remain usable after the release", 6, runs.get());
	}

	/**
	 * Every wrapper that may stand between a holder and a compiled operation forwards the release
	 * to it exactly once, since the holder has no other way to reach what the operation memoized.
	 */
	@Test(timeout = 30000)
	public void operationWrappersForwardTheRelease() {
		ReleaseCountingEvaluable<PackedCollection> operation = ReleaseCountingEvaluable.returning(pack(3.0));
		OperationMetadata metadata = new OperationMetadata("release", "release forwarding");

		List<Object> wrappers = List.of(
				new DestinationEvaluable<>(operation, new PackedCollection(1)),
				OperationWithInfo.RunnableWithInfo.of(metadata, operation),
				Submittable.of(operation),
				new RepeatedRunnable(operation, 2),
				new Periodic.HostPeriod(operation, 2, new Bytes(1)),
				new StagedCollectionEvaluable(operation, new PackedCollection(1)),
				new StagedCollectionEvaluable(operation, new PackedCollection(1)).into(new PackedCollection(1)));

		for (Object wrapper : wrappers) {
			operation.releases().set(0);
			Memoizing.releaseMemoized(wrapper);
			Assert.assertEquals(wrapper.getClass() + " must release its operation once",
					1, operation.releases().get());
		}
	}

	/**
	 * A {@link HardwareEvaluable} releases its compiled kernel even when releasing its
	 * short-circuit evaluable fails, and still reports that failure.
	 */
	@Test(timeout = 10000)
	public void kernelIsReleasedWhenShortCircuitReleaseFails() {
		IllegalArgumentException releaseFailure = new IllegalArgumentException("release failed");
		AtomicInteger shortCircuitReleases = new AtomicInteger();
		ReleaseCountingEvaluable<PackedCollection> kernel = ReleaseCountingEvaluable.returning(null);
		HardwareEvaluable<PackedCollection> evaluable = new HardwareEvaluable<>(() -> kernel, null,
				new ReleaseCountingEvaluable<>(args -> null, shortCircuitReleases, releaseFailure), false);
		Assert.assertSame(kernel, evaluable.getKernel().getValue());

		Assert.assertSame(releaseFailure,
				Assert.assertThrows(IllegalArgumentException.class, evaluable::releaseMemoized));
		Assert.assertEquals(1, shortCircuitReleases.get());
		Assert.assertEquals(1, kernel.releases().get());
	}

	/** A cell that pushes its input to its receptor only when its operation is compiled. */
	private static class LateCell implements Cell<PackedCollection> {
		/** The receptor pushed to when the operation is compiled. */
		private Receptor<PackedCollection> receptor;

		@Override
		public Supplier<Runnable> setup() { return new OperationList(); }

		@Override
		public Supplier<Runnable> push(Producer<PackedCollection> protein) {
			return () -> receptor.push(protein).get();
		}

		@Override
		public void setReceptor(Receptor<PackedCollection> r) { this.receptor = r; }
	}

	/**
	 * The output of a cell that pushes to its receptor only when its operation is compiled is held
	 * by the evaluable of the resultant: its evaluable is created once and kept between evaluations,
	 * and what it memoized is released exactly once by each release of the resultant's evaluable,
	 * after which it can still be evaluated.
	 */
	@Test(timeout = 30000)
	public void lateCellOutputIsHeldUntilReleased() {
		AtomicInteger created = new AtomicInteger();
		ReleaseCountingEvaluable<PackedCollection> output = ReleaseCountingEvaluable.returning(pack(3.0));
		Producer<PackedCollection> input = () -> {
			created.incrementAndGet();
			return output;
		};
		Evaluable<PackedCollection> resultant = new LateCell().apply(input).get();
		Assert.assertEquals("the output must not be created before it is pushed", 0, created.get());

		for (int i = 1; i <= 2; i++) {
			assertEquals(3.0, resultant.evaluate().toDouble(0));
			assertEquals(3.0, resultant.evaluate().toDouble(0));
			Assert.assertEquals("evaluating must not release the output", i - 1, output.releases().get());

			Memoizing.releaseMemoized(resultant);
			Assert.assertEquals("each release must reach the output once", i, output.releases().get());
			Assert.assertEquals("the output must be created only once", 1, created.get());
		}
	}

	/**
	 * A top-level {@link Producer#evaluate(Object...)} of the resultant of a cell that pushes its
	 * output late releases that output after each evaluation, since nothing refers to the evaluable
	 * it creates once the evaluation is over.
	 */
	@Test(timeout = 30000)
	public void lateCellOutputIsReleasedAfterEachEvaluation() {
		ReleaseCountingEvaluable<PackedCollection> output = ReleaseCountingEvaluable.returning(pack(3.0));
		Producer<PackedCollection> input = () -> output;
		Producer<PackedCollection> resultant = new LateCell().apply(input);

		for (int i = 1; i <= 2; i++) {
			assertEquals(3.0, resultant.evaluate().toDouble(0));
			Assert.assertEquals("each evaluation must release the output once", i, output.releases().get());
		}
	}

	/**
	 * When both the evaluation of a late cell output and its release fail, the failure of the
	 * evaluation is the one thrown, carrying the failure of the release as suppressed.
	 */
	@Test(timeout = 30000)
	public void lateCellOutputFailureIsNotHiddenByItsRelease() {
		IllegalStateException evaluationFailure = new IllegalStateException("evaluation failed");
		IllegalArgumentException releaseFailure = new IllegalArgumentException("release failed");
		AtomicInteger releases = new AtomicInteger();
		Producer<PackedCollection> input = () -> new ReleaseCountingEvaluable<>(args -> {
			throw evaluationFailure;
		}, releases, releaseFailure);
		Producer<PackedCollection> resultant = new LateCell().apply(input);

		Assert.assertSame(evaluationFailure,
				Assert.assertThrows(IllegalStateException.class, () -> resultant.evaluate()));
		Assert.assertArrayEquals(new Throwable[] { releaseFailure }, evaluationFailure.getSuppressed());
		Assert.assertEquals(1, releases.get());
	}

	/**
	 * {@link Memoizing#releaseMemoized(Object)} releases a {@link Memoizing} object exactly once per call,
	 * returns its argument unchanged, and ignores {@code null} and objects that do not memoize.
	 */
	@Test(timeout = 10000)
	public void releaseAppliesOnlyToMemoizingObjects() {
		AtomicInteger releases = new AtomicInteger();
		Memoizing memoizing = releases::incrementAndGet;
		Object other = new Object();

		Assert.assertNull(Memoizing.releaseMemoized((Object) null));
		Assert.assertSame(other, Memoizing.releaseMemoized(other));
		assertEquals(0, releases.get());

		Assert.assertSame(memoizing, Memoizing.releaseMemoized(memoizing));
		assertEquals(1, releases.get());
		Memoizing.releaseMemoized(memoizing);
		assertEquals(2, releases.get());
	}

	/**
	 * Checks that a result of {@link #constantExpression} has the expected values, then
	 * destroys it.
	 *
	 * @param result the result to check
	 */
	private void assertExpectedAndDestroy(PackedCollection result) {
		for (int i : new int[] { 0, ROWS * COLUMNS / 2 + 7, ROWS * COLUMNS - 1 }) {
			assertEquals(expected(i), result.toDouble(i), 1e-5);
		}

		result.destroy();
	}

	/**
	 * An expression whose input-free sub-computation compiles to a constant kernel argument.
	 *
	 * @param shape the shape of the value
	 * @return the expression
	 */
	private CollectionProducer constantExpression(TraversalPolicy shape) {
		return cos(integers(0, shape.getTotalSize()).multiply(ANGLE_STEP)).multiply(0.01).reshape(shape);
	}

	/**
	 * The value {@link #constantExpression} has at {@code index}.
	 *
	 * @param index the position in the value
	 * @return the expected value
	 */
	private static double expected(int index) {
		return Math.cos(index * ANGLE_STEP) * 0.01;
	}
}
