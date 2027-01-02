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

package io.almostrealism.compute.test;

import io.almostrealism.code.ScopeLifecycle;
import io.almostrealism.collect.DefaultTraversalOrdering;
import io.almostrealism.collect.Shape;
import io.almostrealism.collect.TraversalOrdering;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.compute.Process;
import io.almostrealism.compute.test.TraversalCounts.Visit;
import io.almostrealism.concurrent.DefaultLatchSemaphore;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.streams.StreamingEvaluable;
import io.almostrealism.uml.Multiple;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.CollectionSumComputation;
import org.almostrealism.collect.computations.ReshapeProducer;
import org.almostrealism.hardware.AcceleratedOperation;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.KernelBindingListener;
import org.almostrealism.hardware.MemoryBank;
import org.almostrealism.hardware.ProcessDetailsFactory;
import org.almostrealism.hardware.arguments.ProcessArgumentEvaluator;
import org.almostrealism.hardware.computations.HardwareEvaluable;
import org.almostrealism.hardware.ctx.AbstractComputeContext;
import org.almostrealism.hardware.mem.Heap;
import org.almostrealism.hardware.test.ProcessDetailsFactoryRecoveryTest;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Measures how the work of building, optimizing and evaluating a computation grows with the depth
 * of a graph whose nodes are shared, and requires each distinct node to be handled a bounded
 * number of times.
 *
 * <p>The graph is a chain in which every level reads the level before it twice. A graph of depth
 * {@code d} has {@code d} distinct computations and {@code 2^d} paths from the last to the first,
 * so an operation that follows paths is easily told apart from one that visits nodes, at depths
 * where it would not merely be slow but would never finish. The limits are numbers of calls into
 * the nodes, and numbers of kernels dispatched, which do not depend on the machine. Times are
 * logged, never compared.</p>
 */
public class SharedSubgraphScalingTest extends TestSuiteBase implements KernelBindingListener {
	/** The number of elements each node of a chain computes. */
	private static final int SIZE = 4;

	/** The depths at which the operations that do not involve a compiled kernel are measured. */
	private static final int[] DEPTHS = {4, 8, 16, 32};

	/** The listener that was installed before the test. */
	private KernelBindingListener previousListener;

	/** The number of kernels dispatched since the last {@link #measure}. */
	private int dispatches;

	/** The number of those that were dispatched from an executor thread of a compute context. */
	private int executorDispatches;

	/** The height of the call stack at the highest dispatch since the last {@link #measure}. */
	private int stackHeight;

	/** Performed once, at the next dispatch, and then cleared; null when nothing is pending. */
	private Runnable atNextDispatch;

	/** Observes the kernels dispatched by each test. */
	@Before
	public void installListener() {
		previousListener = AcceleratedOperation.bindingListener;
		AcceleratedOperation.bindingListener = this;
	}

	/** Restores the listener that was installed before the test. */
	@After
	public void restoreListener() {
		AcceleratedOperation.bindingListener = previousListener;
	}

	@Override
	public synchronized void dispatched(OperationMetadata metadata, boolean aggregating) {
		dispatches++;
		if (AbstractComputeContext.isAnyExecutorThread()) executorDispatches++;
		stackHeight = Math.max(stackHeight, Thread.currentThread().getStackTrace().length);

		Runnable action = atNextDispatch;
		atNextDispatch = null;
		if (action != null) action.run();
	}

	/**
	 * Creates a chain in which each level adds the level before it to itself, so that every
	 * element of the result is {@code 2^depth}.
	 *
	 * @param counts   receives the calls made into the nodes
	 * @param boundary true if every level is compiled as a kernel of its own
	 * @param depth    the number of levels, and of distinct computations
	 * @return the last level
	 */
	private CountedAddComputation chain(TraversalCounts counts, boolean boundary, int depth) {
		Producer<PackedCollection> level = cp(new PackedCollection(shape(SIZE)).fill(1.0));

		for (int i = 0; i < depth; i++) {
			level = new CountedAddComputation(counts, boundary, shape(SIZE), level, level);
		}

		return (CountedAddComputation) level;
	}

	/**
	 * Performs one operation and logs what it took.
	 *
	 * @param description describes the graph and the operation
	 * @param counts      receives the calls made into the nodes, and is reset first
	 * @param operation   the operation
	 * @param <T>         the type of result
	 * @return the result of the operation
	 */
	private <T> T measure(String description, TraversalCounts counts, Supplier<T> operation) {
		counts.reset();
		dispatches = 0;
		executorDispatches = 0;
		stackHeight = 0;

		long start = System.nanoTime();
		T result = operation.get();
		log(description + ": msec=" + (System.nanoTime() - start) / 1000000 +
				" dispatches=" + dispatches + " stackHeight=" + stackHeight + counts.summary());
		return result;
	}

	/**
	 * Requires that there were at most the given number of calls of one kind per distinct node.
	 *
	 * @param counts the calls made into the nodes
	 * @param visit  the kind of call
	 * @param nodes  the number of distinct nodes
	 * @param limit  the most calls allowed for each of them
	 */
	private void assertVisits(TraversalCounts counts, Visit visit, int nodes, int limit) {
		Assert.assertTrue(visit + " was performed " + counts.getCount(visit) + " times for " + nodes +
				" nodes, which is more than " + limit + " for each", counts.getCount(visit) <= (long) nodes * limit);
	}

	/**
	 * Requires that every element of a value is as expected.
	 *
	 * @param expected the expected value of each element
	 * @param value    the actual value
	 */
	private void assertElements(double expected, PackedCollection value) {
		assertEquals(new PackedCollection(value.getShape()).fill(expected), value);
	}

	/** Building a graph asks nothing of its nodes; describing it asks each of them once. */
	@Test(timeout = 60000)
	public void signatureVisitsEachNodeOnce() {
		for (int depth : DEPTHS) {
			TraversalCounts counts = new TraversalCounts();
			CountedAddComputation chain = measure("construct depth=" + depth, counts, () -> chain(counts, false, depth));
			Assert.assertEquals(0, counts.getCount(Visit.SIGNATURE));

			Assert.assertNotNull(measure("signature depth=" + depth, counts, chain::signature));
			Assert.assertEquals(depth, counts.getCount(Visit.SIGNATURE));
		}
	}

	/** A long chain in which each step reads the one before it directly and through a second node. */
	@Test(timeout = 60000)
	public void signatureOfResidualChainVisitsEachNodeOnce() {
		int steps = 40;
		TraversalCounts counts = new TraversalCounts();
		Producer<PackedCollection> offset = cp(new PackedCollection(shape(SIZE)).fill(1.0));

		Producer<PackedCollection> state = offset;
		for (int i = 0; i < steps; i++) {
			Producer<PackedCollection> update = new CountedAddComputation(counts, false, shape(SIZE), state, offset);
			state = new CountedAddComputation(counts, false, shape(SIZE), state, update);
		}

		CountedAddComputation chain = (CountedAddComputation) state;
		Assert.assertNotNull(measure("signature steps=" + steps, counts, chain::signature));
		Assert.assertEquals(2L * steps, counts.getCount(Visit.SIGNATURE));
	}

	/** A search for something the graph does not contain cannot end early, so it reaches every node. */
	@Test(timeout = 60000)
	public void queriesVisitEachNodeOnce() {
		for (int depth : DEPTHS) {
			TraversalCounts counts = new TraversalCounts();
			CountedAddComputation chain = chain(counts, false, depth);
			Producer<PackedCollection> absent = cp(new PackedCollection(shape(SIZE)));

			Assert.assertTrue(measure("match depth=" + depth, counts, () -> chain.cannotMatch(absent)));
			assertVisits(counts, Visit.MATCH, depth, 2);

			measure("constant depth=" + depth, counts, chain::isConstant);
			assertVisits(counts, Visit.CONSTANT, depth, 2);
		}
	}

	/** Optimizing a graph, whether or not its nodes are kernels of their own, and destroying it. */
	@Test(timeout = 60000)
	public void optimizationVisitsEachNodeABoundedNumberOfTimes() {
		for (boolean boundary : new boolean[] {false, true}) {
			for (int depth : DEPTHS) {
				TraversalCounts counts = new TraversalCounts();
				Process<?, ?> chain = chain(counts, boundary, depth);

				Process<?, ?> optimized = measure("optimize boundary=" + boundary + " depth=" + depth,
						counts, () -> chain.optimize());
				assertVisits(counts, Visit.OPTIMIZE, depth, 2);
				assertVisits(counts, Visit.ISOLATE, depth, 2);
				assertVisits(counts, Visit.CONSTANT, depth, 4);
				assertVisits(counts, Visit.ZERO, depth, 4);

				assertVisits(counts, Visit.CHILDREN, depth, 16);

				measure("destroy boundary=" + boundary + " depth=" + depth, counts, () -> {
					((Producer<?>) optimized).destroy();
					return null;
				});
				assertVisits(counts, Visit.DESTROY, depth, 2);
				assertVisits(counts, Visit.RESET, depth, 2);
			}
		}
	}

	/** Every level of the graph is one kernel, which each evaluation dispatches once. */
	@Test(timeout = 120000)
	public void evaluationDispatchesEachKernelOnce() {
		for (int depth : new int[] {4, 8, 16}) {
			TraversalCounts counts = new TraversalCounts();
			Producer<PackedCollection> chain =
					(Producer<PackedCollection>) ((Process<?, ?>) chain(counts, true, depth)).optimize();
			Evaluable<PackedCollection> evaluable = chain.get();

			for (int i = 0; i < 2; i++) {
				assertElements(Math.pow(2, depth), measure("evaluate depth=" + depth, counts, evaluable::evaluate));
				Assert.assertEquals(depth, dispatches);
				assertVisits(counts, Visit.SIGNATURE, depth, 1);
				assertVisits(counts, Visit.PREPARE, depth, 1);
				assertVisits(counts, Visit.SCOPE, depth, 2);
				assertVisits(counts, Visit.CONSTANT, depth, 12);
			}

			measure("destroy evaluated depth=" + depth, counts, () -> {
				chain.destroy();
				return null;
			});
			assertVisits(counts, Visit.DESTROY, depth, 5);
			assertVisits(counts, Visit.RESET, depth, 3);
		}
	}

	/**
	 * Destroying a graph that has been destroyed does not reach the nodes beneath it. If the graph
	 * is evaluated again it holds resources again, so destroying it then reaches every node.
	 */
	@Test(timeout = 120000)
	public void destroyIsRepeatable() {
		for (boolean boundary : new boolean[] {false, true}) {
			int depth = 8;
			TraversalCounts counts = new TraversalCounts();
			Producer<PackedCollection> chain =
					(Producer<PackedCollection>) ((Process<?, ?>) chain(counts, boundary, depth)).optimize();
			Supplier<Void> destroy = () -> {
				chain.destroy();
				return null;
			};

			for (int i = 0; i < 2; i++) {
				assertElements(Math.pow(2, depth), chain.get().evaluate());

				measure("destroy used boundary=" + boundary, counts, destroy);
				Assert.assertTrue("Destroying the graph did not reach every node",
						counts.getCount(Visit.DESTROY) >= depth);
				assertVisits(counts, Visit.DESTROY, depth, 5);
				assertVisits(counts, Visit.RESET, depth, 3);

				measure("destroy again boundary=" + boundary, counts, destroy);
				Assert.assertTrue("Destroying the graph again reached the nodes beneath it",
						counts.getCount(Visit.DESTROY) <= 1);
			}
		}
	}

	/**
	 * An input that fails to be destroyed does not prevent the other inputs, the arguments or the
	 * cached evaluable of its reader from being released, since destroying the reader again does
	 * nothing. The first failure is reported, with the later one attached to it.
	 */
	@Test(timeout = 60000)
	public void destroyReleasesEverythingWhenInputsFail() {
		TraversalCounts counts = new TraversalCounts();
		Producer<PackedCollection> value = cp(new PackedCollection(shape(SIZE)).fill(1.0));
		IllegalStateException first = new IllegalStateException("first");
		IllegalStateException second = new IllegalStateException("second");
		CountedAddComputation intact = new CountedAddComputation(counts, false, shape(SIZE), value, value);
		CountedAddComputation reader = new CountedAddComputation(counts, false, shape(SIZE),
				indestructible(value, first), intact, indestructible(value, second));
		Evaluable<PackedCollection> evaluable = reader.get();
		Assert.assertSame(evaluable, reader.get());

		counts.reset();
		IllegalStateException failure = Assert.assertThrows(IllegalStateException.class, reader::destroy);
		Assert.assertSame(first, failure);
		Assert.assertArrayEquals(new Throwable[] {second}, failure.getSuppressed());
		Assert.assertEquals("The reader and the intact input were not both destroyed",
				2, counts.getCount(Visit.DESTROY));
		Assert.assertTrue("The arguments of the intact input were not reset",
				counts.getCount(Visit.RESET) >= 2);

		counts.reset();
		reader.destroy();
		Assert.assertEquals(1, counts.getCount(Visit.DESTROY));

		counts.reset();
		reader.resetArguments();
		Assert.assertEquals("A reset descended from a computation that was released",
				1, counts.getCount(Visit.RESET));
		Assert.assertNotSame("The cached evaluable was kept", evaluable, reader.get());
	}

	/**
	 * A computation whose arguments could not be reset is not taken to have been released, so a
	 * later reset still reaches the inputs beneath it.
	 */
	@Test(timeout = 60000)
	public void resetReachesInputsAfterDestroyFailsToReset() {
		TraversalCounts counts = new TraversalCounts();
		Producer<PackedCollection> value = cp(new PackedCollection(shape(SIZE)).fill(1.0));
		IllegalStateException refused = new IllegalStateException("refused");
		boolean[] refuse = {true};

		CountedAddComputation unreset =
				new CountedAddComputation(new TraversalCounts(), false, shape(SIZE), value, value) {
			@Override
			public void resetArguments(Set<ScopeLifecycle> visited) {
				if (refuse[0]) throw refused;
				super.resetArguments(visited);
			}

			@Override
			public void destroy() { }
		};
		CountedAddComputation last = new CountedAddComputation(counts, false, shape(SIZE), value, value);
		CountedAddComputation reader =
				new CountedAddComputation(new TraversalCounts(), false, shape(SIZE), unreset, last);

		Assert.assertSame(refused, Assert.assertThrows(IllegalStateException.class, reader::destroy));

		refuse[0] = false;
		counts.reset();
		reader.resetArguments();
		Assert.assertEquals("The reset did not reach the inputs", 1, counts.getCount(Visit.RESET));
	}

	/**
	 * Creates an addition that cannot be destroyed.
	 *
	 * @param value   both operands of the addition
	 * @param failure thrown by every attempt to destroy the addition
	 * @return the addition, whose visits are not counted with those of other nodes
	 */
	private CountedAddComputation indestructible(Producer<PackedCollection> value, RuntimeException failure) {
		return new CountedAddComputation(new TraversalCounts(), false, shape(SIZE), value, value) {
			@Override
			public void destroy() { throw failure; }
		};
	}

	/**
	 * Every compiled instruction set is evicted while the first kernel of an evaluation is being
	 * dispatched, after the arguments of the kernels above it were prepared with the factories of
	 * those instructions. The pass holds the instructions of every kernel it reads until it ends,
	 * so the eviction is deferred, each kernel is still constructed by the factory that prepared its
	 * arguments, and the next evaluation compiles the graph again.
	 */
	@Test(timeout = 120000)
	public void evictionDuringEvaluationIsDeferredUntilThePassEnds() {
		int depth = 4;
		PackedCollection one = new PackedCollection(shape(SIZE)).fill(1.0);
		Producer<PackedCollection> level = cp(one);
		for (int i = 0; i < depth; i++) {
			level = new CountedAddComputation(new TraversalCounts(), true, shape(SIZE), level, cp(one));
		}

		Evaluable<PackedCollection> evaluable =
				((Producer<PackedCollection>) ((Process<?, ?>) level).optimize()).get();
		assertElements(depth + 1, evaluable.evaluate());

		TraversalCounts counts = new TraversalCounts();
		boolean[] evicted = {false};
		atNextDispatch = () -> {
			Hardware.getLocalHardware().getComputer().evictAllInstructions();
			evicted[0] = true;
		};

		try {
			assertElements(depth + 1, measure("evict during evaluation", counts, evaluable::evaluate));
		} finally {
			atNextDispatch = null;
		}

		Assert.assertTrue("No kernel was dispatched", evicted[0]);
		Assert.assertEquals(depth, dispatches);

		one.fill(2.0);
		assertElements(2.0 * (depth + 1), measure("evaluate after eviction", counts, evaluable::evaluate));
		Assert.assertEquals(depth, dispatches);
	}

	/**
	 * Nodes that are compiled together are each prepared and generated a fixed number of times. The
	 * optimizer puts no more than eight levels in one kernel (see
	 * {@link io.almostrealism.compute.TraversableDepthTargetOptimization}), so a deeper chain is
	 * compiled as one kernel for every eight.
	 */
	@Test(timeout = 60000)
	public void compilationVisitsEachNodeABoundedNumberOfTimes() {
		for (int depth : DEPTHS) {
			TraversalCounts counts = new TraversalCounts();
			Evaluable<PackedCollection> evaluable =
					((Producer<PackedCollection>) ((Process<?, ?>) chain(counts, false, depth)).optimize()).get();

			assertElements(Math.pow(2, depth), measure("compile depth=" + depth, counts, evaluable::evaluate));
			Assert.assertEquals((depth + 7) / 8, dispatches);
			assertVisits(counts, Visit.SIGNATURE, depth, 1);
			assertVisits(counts, Visit.PREPARE, depth, 2);
			assertVisits(counts, Visit.SCOPE, depth, 1);
			assertVisits(counts, Visit.VALUE, depth, 2);
		}
	}

	/** Every path to a node counts as a node of the tree, but the node is asked for its children once. */
	@Test(timeout = 60000)
	public void nodeCountVisitsEachNodeOnce() {
		for (int depth : DEPTHS) {
			TraversalCounts counts = new TraversalCounts();
			CountedAddComputation chain = chain(counts, false, depth);

			int nodes = measure("count depth=" + depth, counts, chain::countNodes);
			assertVisits(counts, Visit.CHILDREN, depth, 2);

			// There are more than 2^32 paths through the deepest chain, which is too many to follow
			Assert.assertEquals(depth < 32 ? countPaths(chain) : Integer.MAX_VALUE, nodes);
		}
	}

	/**
	 * Counts the nodes of a tree by following every path to each of them.
	 *
	 * @param node the root of the tree
	 * @return the number of nodes, including the root
	 */
	private int countPaths(Process<?, ?> node) {
		return 1 + node.getChildren().stream().mapToInt(child -> countPaths((Process<?, ?>) child)).sum();
	}

	/**
	 * An evaluation that begins on an executor thread of a compute context dispatches the same
	 * kernels as one that begins on any other thread, each of them once. None of the kernels
	 * beneath the root is dispatched from the executor thread, which must not wait for them.
	 */
	@Test(timeout = 120000)
	public void evaluationOnExecutorThreadDispatchesEachKernelOnce() throws Exception {
		Assert.assertTrue(Hardware.getLocalHardware().isAsync());

		for (int depth : new int[] {4, 8, 16}) {
			TraversalCounts counts = new TraversalCounts();
			Evaluable<PackedCollection> evaluable =
					((Producer<PackedCollection>) ((Process<?, ?>) chain(counts, true, depth)).optimize()).get();
			evaluable.evaluate();

			CompletableFuture<PackedCollection> delivered =
					measure("executor depth=" + depth, counts, () -> requestOnExecutor(evaluable));

			assertElements(Math.pow(2, depth), delivered.get(60, TimeUnit.SECONDS));
			log("executor depth=" + depth + " dispatches=" + dispatches + " executorDispatches=" + executorDispatches);
			Assert.assertEquals(depth, dispatches);
			Assert.assertTrue(executorDispatches + " kernels were dispatched from an executor thread",
					executorDispatches <= 1);
		}
	}

	/**
	 * A kernel that fails to be dispatched, during a pass performed for an evaluation on an executor
	 * thread, fails that evaluation rather than leaving it to wait for an argument forever, and the
	 * next evaluation is not affected.
	 */
	@Test(timeout = 120000)
	public void failureDuringEvaluationOnExecutorThreadIsReported() throws Exception {
		int depth = 4;
		Evaluable<PackedCollection> evaluable = ((Producer<PackedCollection>)
				((Process<?, ?>) chain(new TraversalCounts(), true, depth)).optimize()).get();
		evaluable.evaluate();

		atNextDispatch = () -> { throw new IllegalStateException("Dispatch refused"); };
		CompletableFuture<PackedCollection> failed = requestOnExecutor(evaluable);
		Assert.assertThrows(ExecutionException.class, () -> failed.get(60, TimeUnit.SECONDS));

		assertElements(Math.pow(2, depth), requestOnExecutor(evaluable).get(60, TimeUnit.SECONDS));
	}

	/**
	 * When one argument of a kernel cannot be presented to it, the kernel is never dispatched. The
	 * failure is reported, every result delivered to the kernel before and after that argument is
	 * destroyed, and the next evaluation is not affected.
	 */
	@Test(timeout = 120000)
	public void failureDuringDeliveryReleasesEveryResult() throws Exception {
		Set<PackedCollection> destinations =
				Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));
		boolean[] refuse = {false};
		Evaluable<PackedCollection> evaluable = new CountedAddComputation(new TraversalCounts(), true,
				shape(SIZE), capturing(destinations, () -> false),
				capturing(destinations, () -> refuse[0]), capturing(destinations, () -> false)).get();

		for (boolean executor : new boolean[] {false, true}) {
			assertElements(6.0, evaluable.evaluate());

			destinations.clear();
			refuse[0] = true;
			if (executor) {
				CompletableFuture<PackedCollection> failed = requestOnExecutor(evaluable);
				Assert.assertThrows(ExecutionException.class, () -> failed.get(60, TimeUnit.SECONDS));
			} else {
				Assert.assertThrows(RuntimeException.class, evaluable::evaluate);
			}
			refuse[0] = false;

			Assert.assertEquals(3, destinations.size());
			assertDestroyed("Results outlived the evaluation that failed, executor=" + executor, destinations);
		}

		assertElements(6.0, evaluable.evaluate());
	}

	/**
	 * Requires that every value is destroyed, allowing time for the completion that does so.
	 *
	 * @param message describes the failure
	 * @param values  the values
	 */
	private void assertDestroyed(String message, Set<PackedCollection> values) throws InterruptedException {
		long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
		while (!values.stream().allMatch(PackedCollection::isDestroyed) && System.nanoTime() < limit) {
			Thread.sleep(10);
		}

		Assert.assertEquals(message, 0, values.stream().filter(d -> !d.isDestroyed()).count());
	}

	/**
	 * A kernel that provides no destination, here because the arguments of the evaluation carry a
	 * batch that it does not run over when it allocates its own output, has that output shared by
	 * its readers and destroyed once they are done, like any other result.
	 */
	@Test(timeout = 120000)
	public void outputAllocatedByKernelIsReleasedAfterItsReaders() throws Exception {
		PackedCollection batch = new PackedCollection(shape(2 * SIZE)).fill(1.0);
		Producer<PackedCollection> total = cv(shape(SIZE), 0).sum();
		Assert.assertNull("The kernel provides a destination", total.get().createDestinationFor(batch));

		Set<PackedCollection> outputs =
				Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));
		Producer<PackedCollection> reader = new KernelReader(shape(1), total, evaluable ->
				evaluable.setResultProcessor(result -> {
					outputs.add(result);
					return result;
				}));
		Evaluable<PackedCollection> evaluable =
				new CountedAddComputation(new TraversalCounts(), true, shape(1), reader, reader).get();

		PackedCollection result = measure("self allocated output", new TraversalCounts(),
				() -> evaluable.evaluate(batch));
		Assert.assertEquals(2.0 * SIZE, result.toDouble(0), 0.0);
		Assert.assertEquals(2, dispatches);
		Assert.assertFalse("No result was presented", outputs.isEmpty());
		assertDestroyed("The output outlived its readers", outputs);
		Assert.assertFalse("The result of the evaluation was destroyed", result.isDestroyed());
		Assert.assertFalse("The argument of the evaluation was destroyed", batch.isDestroyed());
	}

	/**
	 * The output a kernel allocates for itself has one owner. Within a {@link Heap} stage, the output
	 * of a shared kernel belongs to the evaluation that shares it, so the stage does not destroy it a
	 * second time; the result of the evaluation itself belongs to the stage.
	 */
	@Test(timeout = 120000)
	public void outputAllocatedByKernelIsNotOwnedByHeapStage() {
		PackedCollection batch = new PackedCollection(shape(2 * SIZE)).fill(1.0);
		List<AtomicInteger> destroyed = Collections.synchronizedList(new ArrayList<>());
		Producer<PackedCollection> total = new CollectionSumComputation(cv(shape(SIZE), 0)) {
			@Override
			protected MemoryBank<PackedCollection> adjustDestination(MemoryBank<?> existing, Integer len) {
				AtomicInteger count = new AtomicInteger();
				destroyed.add(count);
				return new PackedCollection(shapeForLength(len)) {
					@Override
					public void destroy() {
						count.incrementAndGet();
						super.destroy();
					}
				};
			}
		};
		Assert.assertNull("The kernel provides a destination", total.get().createDestinationFor(batch));

		Producer<PackedCollection> reader = new KernelReader(shape(1), total, evaluable -> { });
		Evaluable<PackedCollection> evaluable =
				new CountedAddComputation(new TraversalCounts(), true, shape(1), reader, reader).get();
		Assert.assertEquals(2.0 * SIZE, evaluable.evaluate(batch).toDouble(0), 0.0);

		destroyed.clear();
		PackedCollection[] result = new PackedCollection[1];
		Heap heap = new Heap(1024, 1024);

		try {
			heap.use(() -> Heap.stage(() -> {
				result[0] = evaluable.evaluate(batch);
				Assert.assertEquals(2.0 * SIZE, result[0].toDouble(0), 0.0);
			}));
		} finally {
			heap.destroy();
		}

		Assert.assertFalse("The kernel allocated no output", destroyed.isEmpty());
		destroyed.forEach(count -> Assert.assertEquals("Times the output was destroyed", 1, count.get()));
		Assert.assertTrue("The stage did not destroy the result", result[0].isDestroyed());
	}

	/**
	 * The evaluator of a kernel beneath the outermost one is replaced while the pass is examining the
	 * arguments of that kernel to count what they read. Every argument is still examined with the
	 * evaluator that was in use when the pass began to do so, and the kernel is then evaluated with
	 * the replacement alone.
	 */
	@Test(timeout = 120000)
	public void evaluatorReplacedWhileCountingReadersIsNotCombined() {
		Producer<PackedCollection> inner = new CountedAddComputation(new TraversalCounts(), true,
				shape(SIZE), readThrough(constantKernel(1.0), null), readThrough(constantKernel(2.0), null));
		Evaluable<PackedCollection> outer = new CountedAddComputation(new TraversalCounts(), true,
				shape(SIZE), readThrough(inner, null), readThrough(inner, null)).get();
		assertElements(12.0, outer.evaluate());

		ProcessDetailsFactory<?> factory = detailsFactory(inner);
		ProcessArgumentEvaluator original = factory.getEvaluator();
		Set<String> names = new HashSet<>();
		Set<String> previous = new HashSet<>();
		Set<String> replaced = new HashSet<>();

		try {
			factory.setEvaluator(ProcessDetailsFactoryRecoveryTest.observed(original, names::add));
			assertElements(12.0, outer.evaluate());
			Assert.assertTrue("The kernel has too few arguments to combine", names.size() > 1);

			ProcessArgumentEvaluator replacement = ProcessDetailsFactoryRecoveryTest.observed(original, replaced::add);
			factory.setEvaluator(ProcessDetailsFactoryRecoveryTest.observed(original, name -> {
				previous.add(name);
				factory.setEvaluator(replacement);
			}));
			assertElements(12.0, outer.evaluate());

			Assert.assertSame(replacement, factory.getEvaluator());
			Assert.assertEquals("Arguments of both evaluators were combined", names, previous);
			Assert.assertEquals(names, replaced);
		} finally {
			factory.setEvaluator(original);
		}
	}

	/**
	 * A kernel that provides no destination allocates its own output before it is dispatched. When
	 * it then fails to be dispatched no reader receives that output, which is destroyed all the same.
	 */
	@Test(timeout = 120000)
	public void outputAllocatedByKernelIsReleasedWhenDispatchFails() throws Exception {
		PackedCollection batch = new PackedCollection(shape(2 * SIZE)).fill(1.0);
		Set<PackedCollection> outputs =
				Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));
		Producer<PackedCollection> total = new CollectionSumComputation(cv(shape(SIZE), 0)) {
			@Override
			protected MemoryBank<PackedCollection> adjustDestination(MemoryBank<?> existing, Integer len) {
				MemoryBank<PackedCollection> output = super.adjustDestination(existing, len);
				outputs.add((PackedCollection) (Object) output);
				return output;
			}
		};
		Assert.assertNull("The kernel provides a destination", total.get().createDestinationFor(batch));

		Producer<PackedCollection> reader = new KernelReader(shape(1), total, evaluable -> { });
		Evaluable<PackedCollection> evaluable =
				new CountedAddComputation(new TraversalCounts(), true, shape(1), reader, reader).get();
		Assert.assertEquals(2.0 * SIZE, evaluable.evaluate(batch).toDouble(0), 0.0);

		outputs.clear();
		atNextDispatch = () -> { throw new IllegalStateException("Dispatch refused"); };
		Assert.assertThrows(RuntimeException.class, () -> evaluable.evaluate(batch));
		Assert.assertFalse("The kernel allocated no output", outputs.isEmpty());
		assertDestroyed("The output outlived the evaluation that failed", outputs);
	}

	/**
	 * A kernel that provides no destination has its output created while its invocation is being
	 * constructed. When another argument, here one evaluated on the host, then fails, the invocation
	 * never exists, and the output is destroyed all the same. The next evaluation is not affected.
	 */
	@Test(timeout = 120000)
	public void outputAllocatedByKernelIsReleasedWhenConstructionFails() throws Exception {
		PackedCollection batch = new PackedCollection(shape(2 * SIZE)).fill(1.0);
		PackedCollection one = new PackedCollection(shape(SIZE)).fill(1.0);
		Deque<PackedCollection> outputs = new ConcurrentLinkedDeque<>();
		boolean[] refuse = {false};

		Producer<PackedCollection> host = new KernelReader(shape(SIZE), cp(one), evaluable ->
				evaluable.setShortCircuit(args -> {
					if (refuse[0]) throw new IllegalStateException("Argument refused");
					return one;
				}));
		Producer<PackedCollection> kernel = new CountedAddComputation(new TraversalCounts(), true,
				shape(SIZE), cv(shape(SIZE), 0), host) {
			@Override
			protected MemoryBank<PackedCollection> adjustDestination(MemoryBank<?> existing, Integer len) {
				MemoryBank<PackedCollection> output = super.adjustDestination(existing, len);
				outputs.add((PackedCollection) (Object) output);
				return output;
			}
		};
		Assert.assertNull("The kernel provides a destination", kernel.get().createDestinationFor(batch));

		Producer<PackedCollection> reader = new KernelReader(shape(SIZE), kernel, evaluable -> { });
		Evaluable<PackedCollection> evaluable =
				new CountedAddComputation(new TraversalCounts(), true, shape(SIZE), reader, reader).get();
		assertElements(4.0, evaluable.evaluate(batch));

		outputs.clear();
		refuse[0] = true;
		Assert.assertThrows(RuntimeException.class, () -> evaluable.evaluate(batch));
		refuse[0] = false;

		// The first allocation only finds out whether the kernel can provide a destination
		Assert.assertEquals("Allocations for the kernel", 2, outputs.size());
		assertDestroyed("The output outlived the evaluation that failed", Set.of(outputs.getLast()));
		assertElements(4.0, evaluable.evaluate(batch));
	}

	/**
	 * An evaluation that fails after a kernel was issued, here because the result of that kernel
	 * cannot be given its type, keeps the output of the kernel until the kernel has completed.
	 */
	@Test(timeout = 120000)
	public void outputIsKeptUntilItsKernelCompletesWhenProcessingFails() throws Exception {
		assertOutputKeptUntilSettled(() -> { }, () -> {
			throw new IllegalStateException("Result refused");
		});
	}

	/**
	 * An evaluation that fails while a kernel is being issued keeps the output of the kernel until
	 * the work the kernel was ordered after, which is the latest that was submitted, has completed.
	 */
	@Test(timeout = 120000)
	public void outputIsKeptUntilSubmittedWorkCompletesWhenDispatchFails() throws Exception {
		assertOutputKeptUntilSettled(() -> {
			throw new IllegalStateException("Dispatch refused");
		}, () -> { });
	}

	/**
	 * Requests an evaluation, ordered after a completion that is pending, in which a kernel that
	 * allocates its own output is read by another. The evaluation is expected to fail, and the
	 * output to be destroyed after the pending completion fires but not before. The output is the
	 * last memory the kernel allocates: what it allocates earlier, to find out whether it can provide
	 * a destination, is discarded at once.
	 *
	 * @param duringDispatch performed while the kernel is being issued
	 * @param afterDispatch  performed when the result of the kernel is given its type
	 */
	private void assertOutputKeptUntilSettled(Runnable duringDispatch, Runnable afterDispatch) throws Exception {
		PackedCollection batch = new PackedCollection(shape(2 * SIZE)).fill(1.0);
		Deque<PackedCollection> outputs = new ConcurrentLinkedDeque<>();
		CollectionSumComputation total = new CollectionSumComputation(cv(shape(SIZE), 0)) {
			@Override
			protected MemoryBank<PackedCollection> adjustDestination(MemoryBank<?> existing, Integer len) {
				MemoryBank<PackedCollection> output = super.adjustDestination(existing, len);
				outputs.add((PackedCollection) (Object) output);
				return output;
			}
		};
		total.setPostprocessor((output, offset) -> {
			afterDispatch.run();
			return new PackedCollection(shape(1), 0, output, offset);
		});
		Assert.assertNull("The kernel provides a destination", total.get().createDestinationFor(batch));
		outputs.clear();

		Producer<PackedCollection> reader = new KernelReader(shape(1), total, evaluable -> { });
		StreamingEvaluable<PackedCollection> evaluable = (StreamingEvaluable<PackedCollection>)
				new CountedAddComputation(new TraversalCounts(), true, shape(1), reader, reader).get();

		DefaultLatchSemaphore pending = new DefaultLatchSemaphore((OperationMetadata) null, 1);
		atNextDispatch = duringDispatch;
		CompletableFuture<Void> request = CompletableFuture.runAsync(() ->
				evaluable.request(new Object[] {batch}, pending, (Consumer<PackedCollection>) result -> { }));

		try {
			// A request that waits for the pending completion, to release its resources, has not failed yet
			Thread.sleep(1000);
			Assert.assertFalse("The kernel allocated no output", outputs.isEmpty());
			Assert.assertFalse("The output was destroyed while it could be written",
					outputs.getLast().isDestroyed());
		} finally {
			pending.countDown();
		}

		Assert.assertThrows(ExecutionException.class, () -> request.get(60, TimeUnit.SECONDS));
		assertDestroyed("The output outlived the evaluation that failed", Set.of(outputs.getLast()));
	}

	/**
	 * The factory of the outermost kernel is given another evaluator, which resets it, while the
	 * first of its arguments is dispatched. The evaluation in progress keeps the evaluables its
	 * snapshot captured; only the next one uses those of the new evaluator.
	 */
	@Test(timeout = 120000)
	public void resetDuringEvaluationDoesNotChangeItsArguments() {
		Producer<PackedCollection> outer = new CountedAddComputation(new TraversalCounts(), true,
				shape(SIZE), readThrough(constantKernel(1.0), null), readThrough(constantKernel(2.0), null));

		ProcessDetailsFactory<?> factory = detailsFactory(outer);
		ProcessArgumentEvaluator original = factory.getEvaluator();

		try {
			PackedCollection result = evaluateWhileReplacing(factory, constantKernel(50.0), outer.get());
			assertElements(6.0, result);
			Assert.assertEquals(3, dispatches);

			assertElements(200.0, outer.get().evaluate());
		} finally {
			factory.setEvaluator(original);
		}
	}

	/**
	 * A kernel beneath the outermost one has its arguments replaced after the pass counted its
	 * readers and before it is prepared. The kernel that now provides both of its arguments was not
	 * counted, and is still evaluated once and delivered to each of them.
	 */
	@Test(timeout = 120000)
	public void kernelReachedOnlyAfterResetIsEvaluatedOnce() {
		Producer<PackedCollection> inner = new CountedAddComputation(new TraversalCounts(), true,
				shape(SIZE), readThrough(constantKernel(1.0), null), readThrough(constantKernel(1.0), null));
		Producer<PackedCollection> outer = new CountedAddComputation(new TraversalCounts(), true,
				shape(SIZE), readThrough(constantKernel(3.0), null), readThrough(inner, null));

		assertElements(10.0, outer.get().evaluate());

		ProcessDetailsFactory<?> factory = detailsFactory(inner);
		ProcessArgumentEvaluator original = factory.getEvaluator();

		try {
			// The first argument provides 6, and the replacement provides 100 to each argument of the other
			PackedCollection result = evaluateWhileReplacing(factory, constantKernel(50.0), outer.get());
			assertElements(206.0, result);
			Assert.assertEquals(4, dispatches);
		} finally {
			factory.setEvaluator(original);
		}
	}

	/**
	 * A kernel that is given a destination delivers that destination, whether it is evaluated into
	 * one directly or shared by an evaluation pass. Its postprocessor, which gives the result of a
	 * plain evaluation its type, is not applied to a destination in either case.
	 */
	@Test(timeout = 120000)
	public void postprocessorIsNotAppliedToADestination() {
		AtomicInteger applied = new AtomicInteger();
		CountedAddComputation kernel = (CountedAddComputation) constantKernel(1.5);
		kernel.setPostprocessor((output, offset) -> {
			applied.incrementAndGet();
			return new PackedCollection(shape(SIZE), 0, output, offset);
		});

		assertElements(3.0, kernel.get().evaluate());
		Assert.assertEquals(1, applied.get());

		PackedCollection destination = new PackedCollection(shape(SIZE));
		PackedCollection delivered = (PackedCollection) kernel.get().into(destination).evaluate();
		Assert.assertSame(destination.getMem(), delivered.getMem());
		assertElements(3.0, destination);
		Assert.assertEquals(1, applied.get());

		Evaluable<PackedCollection> shared = new CountedAddComputation(new TraversalCounts(), true,
				shape(SIZE), readThrough(kernel, null), readThrough(kernel, null)).get();
		assertElements(6.0, measure("postprocessor", new TraversalCounts(), () -> shared.evaluate()));
		Assert.assertEquals(2, dispatches);

		// With output monitoring enabled, validation must not apply it either
		Assert.assertEquals(1, applied.get());
	}

	/**
	 * Returns a new kernel that adds a value to itself.
	 *
	 * @param value half of every element of the result
	 * @return the producer of the kernel
	 */
	private Producer<PackedCollection> constantKernel(double value) {
		PackedCollection half = new PackedCollection(shape(SIZE)).fill(value);
		return new CountedAddComputation(new TraversalCounts(), true, shape(SIZE), cp(half), cp(half));
	}

	/**
	 * Returns the factory that prepares the arguments of a kernel.
	 *
	 * @param kernel the producer of the kernel
	 * @return the factory
	 */
	private ProcessDetailsFactory<?> detailsFactory(Producer<PackedCollection> kernel) {
		return ((AcceleratedOperation<?>) kernel.get().getDestinationOperation()).getDetailsFactory();
	}

	/**
	 * Evaluates a graph and, at its first dispatch, has a factory obtain every argument that is the
	 * result of a kernel from another kernel instead.
	 *
	 * @param factory     the factory, whose evaluator the caller restores
	 * @param replacement the producer of the other kernel
	 * @param evaluable   the graph
	 * @return the result of the evaluation
	 */
	private PackedCollection evaluateWhileReplacing(ProcessDetailsFactory<?> factory,
													Producer<PackedCollection> replacement,
													Evaluable<? extends PackedCollection> evaluable) {
		ProcessArgumentEvaluator original = factory.getEvaluator();
		ProcessArgumentEvaluator replaced = new ProcessArgumentEvaluator() {
			@Override
			public <V> Evaluable<? extends Multiple<V>> getEvaluable(ArrayVariable<V> argument) {
				Evaluable<? extends Multiple<V>> evaluable = original.getEvaluable(argument);
				return evaluable.getDestinationOperation() instanceof AcceleratedOperation ?
						(Evaluable) replacement.get() : evaluable;
			}
		};

		replacement.get();
		atNextDispatch = () -> factory.setEvaluator(replaced);

		try {
			PackedCollection result =
					measure("replace arguments", new TraversalCounts(), () -> evaluable.evaluate());
			Assert.assertSame("No kernel was dispatched", replaced, factory.getEvaluator());
			return result;
		} finally {
			atNextDispatch = null;
		}
	}

	/**
	 * Returns a reader of a new kernel, every element of which is two, that records the destination
	 * the kernel is given and may refuse to present the result.
	 *
	 * @param destinations receives each destination the kernel is given
	 * @param refuse       returns whether to refuse to present the result
	 * @return the producer
	 */
	private Producer<PackedCollection> capturing(Set<PackedCollection> destinations, BooleanSupplier refuse) {
		PackedCollection one = new PackedCollection(shape(SIZE)).fill(1.0);
		Producer<PackedCollection> kernel =
				new CountedAddComputation(new TraversalCounts(), true, shape(SIZE), cp(one), cp(one));

		return new KernelReader(shape(SIZE), kernel, evaluable -> {
			evaluable.setDestinationProcessor(destination -> {
				destinations.add((PackedCollection) destination);
				return destination;
			});
			evaluable.setResultProcessor(result -> {
				if (refuse.getAsBoolean()) throw new IllegalStateException("Result refused");
				return result;
			});
		});
	}

	/**
	 * Requests an evaluation from an executor thread of the compute context.
	 *
	 * @param evaluable the evaluable to request
	 * @return receives the result, or the failure of the request
	 */
	private CompletableFuture<PackedCollection> requestOnExecutor(Evaluable<PackedCollection> evaluable) {
		CompletableFuture<PackedCollection> result = new CompletableFuture<>();
		Hardware.getLocalHardware().getComputeContext().runLater(() -> {
			try {
				((StreamingEvaluable<PackedCollection>) evaluable)
						.request(new Object[0], null, (Consumer<PackedCollection>) result::complete);
			} catch (Throwable t) {
				result.completeExceptionally(t);
			}
		});
		return result;
	}

	/** The kernels beneath a kernel are dispatched from a call stack that does not grow with their depth. */
	@Test(timeout = 120000)
	public void evaluationStackDoesNotGrowWithDepth() {
		int[] depths = {4, 64};
		int[] heights = new int[depths.length];

		for (int i = 0; i < depths.length; i++) {
			TraversalCounts counts = new TraversalCounts();
			Producer<PackedCollection> one = cp(new PackedCollection(shape(SIZE)).fill(1.0));
			Producer<PackedCollection> level = one;
			for (int j = 0; j < depths[i]; j++) {
				level = new CountedAddComputation(counts, true, shape(SIZE), level, one);
			}

			Evaluable<PackedCollection> evaluable =
					((Producer<PackedCollection>) ((Process<?, ?>) level).optimize()).get();
			evaluable.evaluate();
			assertElements(depths[i] + 1, measure("deep evaluate depth=" + depths[i], counts, evaluable::evaluate));
			Assert.assertEquals(depths[i], dispatches);
			heights[i] = stackHeight;
		}

		Assert.assertEquals(heights[0], heights[1]);
	}

	/** Two nodes that compute the same thing are both evaluated: only the same node is shared. */
	@Test(timeout = 60000)
	public void equalNodesAreEvaluatedSeparately() {
		TraversalCounts counts = new TraversalCounts();
		PackedCollection values = new PackedCollection(shape(SIZE)).fill(1.0);
		Producer<PackedCollection> a = new CountedAddComputation(counts, true, shape(SIZE), cp(values), cp(values));
		Producer<PackedCollection> b = new CountedAddComputation(counts, true, shape(SIZE), cp(values), cp(values));

		Producer<PackedCollection> separate = new CountedAddComputation(counts, true, shape(SIZE), a, b);
		assertElements(4.0, measure("separate", counts, separate::evaluate));
		Assert.assertEquals(3, dispatches);

		Producer<PackedCollection> shared = new CountedAddComputation(counts, true, shape(SIZE), a, a);
		assertElements(4.0, measure("shared", counts, shared::evaluate));
		Assert.assertEquals(2, dispatches);
	}

	/** Each evaluation reads its inputs as they are, however recently the same graph was evaluated. */
	@Test(timeout = 60000)
	public void sharedResultsDoNotOutliveAnEvaluation() {
		TraversalCounts counts = new TraversalCounts();
		PackedCollection values = new PackedCollection(shape(SIZE)).fill(1.0);
		Producer<PackedCollection> a = new CountedAddComputation(counts, true, shape(SIZE), cp(values), cp(values));
		Producer<PackedCollection> b = new CountedAddComputation(counts, true, shape(SIZE), a, a);
		Evaluable<PackedCollection> evaluable =
				((Producer<PackedCollection>) ((Process<?, ?>) b).optimize()).get();

		assertElements(4.0, evaluable.evaluate());
		values.fill(3.0);
		assertElements(12.0, evaluable.evaluate());
	}

	/** Readers that present a shared result in different forms each receive the form they expect. */
	@Test(timeout = 60000)
	public void sharedResultIsPresentedInEachForm() {
		TraversalCounts counts = new TraversalCounts();
		PackedCollection values = pack(1.0, 2.0, 3.0, 4.0);
		Producer<PackedCollection> shared =
				new CountedAddComputation(counts, true, shape(SIZE), cp(values), cp(values));

		CollectionProducer total = c(shared).sum().repeat(SIZE).reshape(shape(SIZE));
		CollectionProducer pairs = c(shared).reshape(shape(2, 2)).traverse(1).sum()
				.traverse(1).repeat(2).reshape(shape(SIZE));
		PackedCollection result = measure("forms", counts,
				() -> c(shared).multiply(total).add(pairs).evaluate());

		// The shared values are 2, 4, 6 and 8; their sum is 20, and the sums of the pairs are 6 and 14
		assertEquals(pack(46.0, 86.0, 134.0, 174.0), result);
	}

	/** A result that one kernel reads as a vector and another as a matrix is still dispatched once. */
	@Test(timeout = 60000)
	public void sharedResultIsDispatchedOnceForFormsOfEqualLength() {
		TraversalCounts counts = new TraversalCounts();
		PackedCollection values = pack(1.0, 2.0, 3.0, 4.0);
		Producer<PackedCollection> shared =
				new CountedAddComputation(counts, true, shape(SIZE), cp(values), cp(values));

		CollectionProducer matrix = c(shared).reshape(shape(2, 2));
		Producer<PackedCollection> a = new CountedAddComputation(counts, true, shape(SIZE), shared, shared);
		Producer<PackedCollection> b = new CountedAddComputation(counts, true, shape(2, 2), matrix, matrix);
		Producer<PackedCollection> sum =
				new CountedAddComputation(counts, true, shape(SIZE), a, c(b).reshape(shape(SIZE)));

		PackedCollection result = measure("equal length forms", counts, sum::evaluate);
		assertEquals(pack(8.0, 16.0, 24.0, 32.0), result);
		Assert.assertEquals(4, dispatches);
	}

	/**
	 * A kernel read through two evaluables that are not sized by their reader, which hand it
	 * destinations of different shapes, is evaluated once for each shape: the result of one is not
	 * given to the other unless the destinations have the same form.
	 */
	@Test(timeout = 60000)
	public void kernelReadThroughEvaluablesOfDifferentFormsIsEvaluatedForEach() {
		TraversalCounts counts = new TraversalCounts();
		PackedCollection values = pack(1.0, 2.0, 3.0, 4.0);
		Producer<PackedCollection> shared =
				new CountedAddComputation(counts, true, shape(SIZE), cp(values), cp(values));

		Producer<PackedCollection> sum = new CountedAddComputation(counts, true, shape(SIZE),
				readThrough(shared, null), readThrough(shared, shape(2, 2)));
		assertEquals(pack(4.0, 8.0, 12.0, 16.0), measure("different forms", counts, sum::evaluateExplicit));
		Assert.assertEquals(3, dispatches);
	}

	/**
	 * A kernel read through two evaluables that hand it destinations whose shapes differ only in
	 * their {@link TraversalOrdering} is evaluated once for each, and each of them receives a
	 * result with the ordering of its own destination. Shapes that differ only in their ordering
	 * are equal.
	 */
	@Test(timeout = 60000)
	public void kernelReadThroughDestinationsOfDifferentOrderingsIsEvaluatedForEach() {
		TraversalCounts counts = new TraversalCounts();
		PackedCollection values = pack(1.0, 2.0, 3.0, 4.0);
		Producer<PackedCollection> shared =
				new CountedAddComputation(counts, true, shape(SIZE), cp(values), cp(values));
		TraversalPolicy ordered = shape(SIZE).withOrder(new DefaultTraversalOrdering(SIZE));
		Assert.assertEquals(shape(SIZE), ordered);

		TraversalOrdering[] received = new TraversalOrdering[2];
		Producer<PackedCollection> plainReader = new KernelReader(shape(SIZE), shared, evaluable ->
				evaluable.setResultProcessor(result -> {
					received[0] = result.getMemOrdering();
					return result;
				}));
		Producer<PackedCollection> orderedReader = new KernelReader(shape(SIZE), shared, evaluable -> {
			evaluable.setDestinationProcessor(destination -> ((PackedCollection) destination).reshape(ordered));
			evaluable.setResultProcessor(result -> {
				received[1] = result.getMemOrdering();
				return result.reshape(shape(SIZE));
			});
		});

		Producer<PackedCollection> sum =
				new CountedAddComputation(counts, true, shape(SIZE), plainReader, orderedReader);
		assertEquals(pack(4.0, 8.0, 12.0, 16.0), measure("different orderings", counts, sum::evaluateExplicit));
		Assert.assertEquals(3, dispatches);
		Assert.assertNull(received[0]);
		Assert.assertEquals(ordered.getOrder(), received[1]);
	}

	/**
	 * A kernel read through two evaluables that are not sized by their reader, which hand it
	 * destinations of the same form, is evaluated once and its result is given to both.
	 */
	@Test(timeout = 60000)
	public void kernelReadThroughEvaluablesOfTheSameFormIsEvaluatedOnce() {
		TraversalCounts counts = new TraversalCounts();
		PackedCollection values = pack(1.0, 2.0, 3.0, 4.0);
		Producer<PackedCollection> shared =
				new CountedAddComputation(counts, true, shape(SIZE), cp(values), cp(values));

		Producer<PackedCollection> sum = new CountedAddComputation(counts, true, shape(SIZE),
				readThrough(shared, shape(2, 2)), readThrough(shared, shape(2, 2)));
		assertEquals(pack(4.0, 8.0, 12.0, 16.0), measure("same form", counts, sum::evaluateExplicit));
		Assert.assertEquals(2, dispatches);
	}

	/**
	 * Evaluables that are not sized by their reader and hand a kernel the same form of destination
	 * are all given the memory allocated for the first of them, rather than each allocating memory
	 * that is only compared with it.
	 */
	@Test(timeout = 60000)
	public void readersOfTheSameFormAllocateOneDestination() {
		TraversalCounts counts = new TraversalCounts();
		PackedCollection values = pack(1.0, 2.0, 3.0, 4.0);
		Producer<PackedCollection> shared =
				new CountedAddComputation(counts, true, shape(SIZE), cp(values), cp(values));
		Set<Object> destinations = Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));

		Producer<PackedCollection>[] readers = new Producer[4];
		Arrays.setAll(readers, i -> new KernelReader(shape(SIZE), shared,
				evaluable -> evaluable.setDestinationProcessor(destination -> {
					destinations.add(destination);
					return destination;
				})));

		Producer<PackedCollection> sum = new CountedAddComputation(counts, true, shape(SIZE), readers);
		assertEquals(pack(8.0, 16.0, 24.0, 32.0), measure("one destination", counts, sum::evaluateExplicit));
		Assert.assertEquals(2, dispatches);
		Assert.assertEquals(1, destinations.size());
	}

	/**
	 * Returns a vector producer whose every evaluable is a new {@link HardwareEvaluable} that is not
	 * sized by its reader and evaluates the given kernel, optionally handing it its destination in
	 * another shape and presenting the result as a vector again.
	 *
	 * @param kernel the producer of the kernel
	 * @param form   the shape the kernel is given its destination in, or null to leave it as it is
	 * @return the producer
	 */
	private Producer<PackedCollection> readThrough(Producer<PackedCollection> kernel, TraversalPolicy form) {
		return new KernelReader(shape(SIZE), kernel, evaluable -> {
			if (form == null) return;
			evaluable.setDestinationProcessor(destination -> ((PackedCollection) destination).reshape(form));
			evaluable.setResultProcessor(result -> result.reshape(shape(SIZE)));
		});
	}

	/**
	 * A producer of a vector that reads a kernel through an evaluable of its own, as a reader that
	 * re-views a result does, which a computation reads as a shaped argument.
	 */
	private static class KernelReader implements Producer<PackedCollection>, Shape<Producer<PackedCollection>> {
		/** The shape of the result. */
		private final TraversalPolicy shape;
		/** The producer of the kernel. */
		private final Producer<PackedCollection> kernel;
		/** Configures each evaluable the kernel is read through. */
		private final Consumer<HardwareEvaluable<PackedCollection>> configuration;

		/**
		 * Creates a reader of a kernel.
		 *
		 * @param shape         the shape of the result
		 * @param kernel        the producer of the kernel
		 * @param configuration configures each evaluable the kernel is read through
		 */
		KernelReader(TraversalPolicy shape, Producer<PackedCollection> kernel,
					 Consumer<HardwareEvaluable<PackedCollection>> configuration) {
			this.shape = shape;
			this.kernel = kernel;
			this.configuration = configuration;
		}

		@Override
		public TraversalPolicy getShape() { return shape; }

		@Override
		public Producer<PackedCollection> reshape(TraversalPolicy shape) {
			return new ReshapeProducer(shape, this);
		}

		@Override
		public Producer<PackedCollection> traverse(int axis) {
			return new ReshapeProducer(axis, this);
		}

		@Override
		public Evaluable<PackedCollection> get() {
			HardwareEvaluable<PackedCollection> evaluable = new HardwareEvaluable<>(kernel::get, null, null, false);
			configuration.accept(evaluable);
			return evaluable;
		}
	}

	/** A signature describes a node as it is when it is requested, not as it was the last time. */
	@Test(timeout = 60000)
	public void signatureReflectsLaterModification() {
		TraversalCounts counts = new TraversalCounts();
		CountedAddComputation inner = chain(counts, false, 1);
		CountedAddComputation outer = new CountedAddComputation(counts, false, shape(SIZE), inner, inner);

		String before = outer.signature();
		inner.setComputeRequirements(List.of(ComputeRequirement.CPU));
		Assert.assertNotEquals(before, outer.signature());
		inner.setComputeRequirements(null);
		Assert.assertEquals(before, outer.signature());
	}

	/**
	 * Layers written as one graph, each of which normalizes its input, reads the result through
	 * four projections and adds the normalized sum of them to its input. Every level has several
	 * paths to the one before, so evaluating a result for each path that leads to it takes minutes
	 * at a depth of three. The optimizer chooses every kernel boundary here, and the result is
	 * compared with that of the same layers evaluated one step at a time, where nothing is shared.
	 */
	@Test(timeout = 240000)
	public void residualLayersDispatchLinearlyInDepth() {
		int rows = 192;
		int columns = 128;
		PackedCollection input = new PackedCollection(shape(rows, columns)).randnFill();
		PackedCollection weights = new PackedCollection(shape(columns, columns)).randnFill();
		TraversalCounts counts = new TraversalCounts();
		int[] layers = {3, 6};
		int[] kernels = new int[layers.length];

		for (int i = 0; i < layers.length; i++) {
			CollectionProducer state = cp(input);

			for (int layer = 0; layer < layers[i]; layer++) {
				CollectionProducer normalized = normalize(state, columns, 1, null, null, 1e-5).reshape(shape(rows, columns));
				CollectionProducer projected = matmul(normalized, cp(weights));
				for (int j = 1; j < 4; j++) {
					projected = projected.add(matmul(normalized, cp(weights).multiply(j + 1.0)));
				}

				state = state.add(normalize(projected, columns, 1, null, null, 1e-5).reshape(shape(rows, columns)));
			}

			PackedCollection result = measure("residual layers=" + layers[i], counts, state::evaluate);
			Assert.assertEquals(0, result.count(v -> Double.isNaN(v)));
			double deviation = largestDeviation(residualLayers(input, weights, layers[i]), result);
			Assert.assertTrue("The result deviates by " + deviation, deviation <= 1e-4);
			kernels[i] = dispatches;
		}

		Assert.assertTrue("Twice the layers required " + kernels[1] + " dispatches rather than " + kernels[0],
				kernels[1] <= 2 * kernels[0] + 4);
	}

	/**
	 * Evaluates the layers of {@link #residualLayersDispatchLinearlyInDepth()} one step at a time.
	 * Every step reads the collections that hold the results of the steps before it, so no graph
	 * has an intermediate that is shared. The four projections of a layer multiply the same product
	 * by one to four, so their sum is ten times it.
	 *
	 * @param input   the input of the first layer
	 * @param weights the projection
	 * @param layers  the number of layers
	 * @return the output of the last layer
	 */
	private PackedCollection residualLayers(PackedCollection input, PackedCollection weights, int layers) {
		PackedCollection state = input;

		for (int layer = 0; layer < layers; layer++) {
			PackedCollection normalized = normalizeRows(state);
			PackedCollection projected = matmul(cp(normalized), cp(weights)).evaluate();
			PackedCollection update = normalizeRows(cp(projected).multiply(10.0).evaluate());
			state = cp(state).add(cp(update)).evaluate();
		}

		return state;
	}

	/**
	 * Shifts each row of a matrix to zero mean and scales it to unit variance, one step at a time.
	 *
	 * @param values the matrix
	 * @return the normalized matrix
	 */
	private PackedCollection normalizeRows(PackedCollection values) {
		PackedCollection deviation = cp(values).subtractMean(1).evaluate();
		PackedCollection variance = cp(deviation).sq().mean(1).evaluate();
		PackedCollection scale = cp(variance).add(c(1e-5)).sqrt().evaluate();
		return cp(deviation).traverse(1).divide(cp(scale).traverse(1)).reshape(values.getShape()).evaluate();
	}
}
