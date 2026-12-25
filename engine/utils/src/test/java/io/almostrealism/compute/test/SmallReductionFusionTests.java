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
import io.almostrealism.compute.ComputableProcessContext;
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.compute.Isolated;
import io.almostrealism.compute.ParallelProcess;
import io.almostrealism.compute.ParallelProcessContext;
import io.almostrealism.compute.ParallelismSettings;
import io.almostrealism.compute.ParallelismTargetOptimization;
import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessContext;
import io.almostrealism.profile.OperationProfileNode;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.computations.LoopedWeightedSumComputation;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.AggregatedProducerComputation;
import org.almostrealism.collect.computations.IndexOfExtremumComputation;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Pins the isolation decisions of {@link Process#optimize()} for graphs whose total work is
 * small, as decided by {@link ParallelismSettings#isFusionFavored(long, long)}: such a graph
 * is kept in one kernel, while a reduction whose work is large, or which sits inside another
 * aggregation, is still isolated.
 *
 * <p>The graphs are only optimized here, except where noted, so the isolation tests hold on
 * any backend. An isolated process is recognised by the {@link Isolated} marker that every
 * isolation wrapper carries.</p>
 */
public class SmallReductionFusionTests extends TestSuiteBase {

	/** Number of evaluations of each compiled graph that a profile records. */
	private static final int PROFILED_EVALUATIONS = 100;

	/**
	 * Builds the per-comparison cosine similarity graph of two {@code (frames, bins, 1)}
	 * tensors: the sum over bins of their product, divided by the product of their lengths.
	 *
	 * @param a the first tensor
	 * @param b the second tensor
	 * @return the similarity graph, one value for each frame broadcast over the bins
	 */
	private CollectionProducer similarity(PackedCollection a, PackedCollection b) {
		int frames = a.getShape().length(0);
		return multiply(cp(a), cp(b)).sum(1).reshape(frames, 1, 1)
				.divide(multiply(length(1, cp(a)), length(1, cp(b))));
	}

	/**
	 * Optimizes a graph and returns every isolated process in the result, including isolated processes
	 * nested inside other isolated processes.
	 *
	 * @param graph the graph to optimize
	 * @return the isolated processes of the optimized graph, in depth-first order
	 */
	private List<Process<?, ?>> isolatedProcesses(CollectionProducer graph) {
		return isolatedProcesses(Process.asProcess(graph).optimize());
	}

	/**
	 * Returns every isolated process in an optimized graph, including isolated processes nested
	 * inside other isolated processes.
	 *
	 * @param optimized the optimized graph
	 * @return the isolated processes of the graph, in depth-first order
	 */
	private List<Process<?, ?>> isolatedProcesses(Process<?, ?> optimized) {
		return optimized.all()
				.filter(p -> p instanceof Isolated)
				.<Process<?, ?>>map(p -> p)
				.collect(Collectors.toList());
	}

	/**
	 * Indicates whether any of the given isolated processes wraps a reduction.
	 *
	 * @param isolated the isolated processes
	 * @return {@code true} if one of them has a child that is a reduction
	 */
	private boolean containsIsolatedReduction(List<Process<?, ?>> isolated) {
		return isolated.stream().flatMap(p -> p.getChildren().stream())
				.anyMatch(c -> c instanceof Producer && CollectionProducer.isReduction((Producer<?>) c));
	}

	/**
	 * The similarity graph of two {@code (100, 40, 1)} tensors, a sum over 40 elements for each
	 * of 100 frames read by a broadcast of parallelism 4000, is kept in one kernel. Without the
	 * small-work rule the optimizer isolates both the sum and the product under it, so each
	 * comparison runs three kernels.
	 */
	@Test(timeout = 60000)
	public void similarityGraphIsOneKernel() {
		PackedCollection a = new PackedCollection(shape(100, 40, 1)).randFill();
		PackedCollection b = new PackedCollection(shape(100, 40, 1)).randFill();

		List<Process<?, ?>> isolated = isolatedProcesses(similarity(a, b));
		Assert.assertEquals("Isolated processes in the optimized similarity graph",
				0, isolated.size());
	}

	/**
	 * Keeping the similarity graph in one kernel does not change its value: the optimized
	 * evaluation matches the evaluation that skips the optimizer. The optimized evaluation is
	 * recorded in the operation profile {@code target/test-profiles/similarityFusion.xml}, whose
	 * compiled operations show the kernel structure of the graph.
	 *
	 * @throws IOException if the profile cannot be saved
	 */
	@Test(timeout = 120000)
	public void similarityGraphValueIsUnchanged() throws IOException {
		PackedCollection a = new PackedCollection(shape(100, 40, 1)).randFill();
		PackedCollection b = new PackedCollection(shape(100, 40, 1)).randFill();

		OperationProfileNode profile = new OperationProfileNode("similarityFusion");
		PackedCollection optimized;

		Hardware.getLocalHardware().assignProfile(profile);
		try {
			optimized = similarity(a, b).evaluate();
		} finally {
			Hardware.getLocalHardware().assignProfile(null);
		}

		profile.save("target/test-profiles/similarityFusion.xml");

		PackedCollection explicit = similarity(a, b).evaluateExplicit();
		assertEquals(explicit, optimized);
	}

	/**
	 * Optimizing the similarity graph of two {@code (100, 40, 1)} tensors leaves one kernel to
	 * run for each evaluation, as many as the graph that skips the optimizer runs, and
	 * evaluating the optimized graph repeatedly is no slower, beyond measurement noise, than
	 * evaluating the graph that skips the optimizer. With the small-work rule disabled the
	 * optimizer isolates the sum and the product under it, which runs three kernels; that
	 * configuration is measured as well and its cost is logged for comparison.
	 *
	 * <p>Each configuration is evaluated {@link #PROFILED_EVALUATIONS} times under its own
	 * {@link OperationProfileNode}, and the kernels it runs for each evaluation are counted with
	 * {@link OperationProfileNode#getRunCount()}, which is independent of the backend and of
	 * whether the kernel was already compiled by an earlier test. The profiles are saved to
	 * {@code target/test-profiles/similarityOptimized.xml},
	 * {@code target/test-profiles/similarityExplicit.xml} and
	 * {@code target/test-profiles/similarityIsolated.xml}. Each configuration is timed over
	 * several interleaved rounds and the fastest round is compared, so that contention from
	 * other work on the host affects the configurations alike. On one Apple silicon host with
	 * Metal the fused configurations measured about 0.18 to 0.25 ms per evaluation, varying by
	 * about 12% between runs, and the three-kernel configuration about 0.48 to 0.55 ms, so the
	 * optimized evaluation may exceed the unoptimized one by half before the test fails, well
	 * below the cost of the three-kernel structure.</p>
	 *
	 * @throws IOException if a profile cannot be saved
	 */
	@Test(timeout = 300000)
	public void optimizedSimilarityIsOneKernelAndNoSlower() throws IOException {
		PackedCollection a = new PackedCollection(shape(100, 40, 1)).randFill();
		PackedCollection b = new PackedCollection(shape(100, 40, 1)).randFill();

		OperationProfileNode optimizedProfile = new OperationProfileNode("similarityOptimized");
		OperationProfileNode explicitProfile = new OperationProfileNode("similarityExplicit");
		OperationProfileNode isolatedProfile = new OperationProfileNode("similarityIsolated");

		Evaluable<? extends PackedCollection> optimized =
				compile(optimizedProfile, Process.optimized(similarity(a, b)));
		Evaluable<? extends PackedCollection> explicit =
				compile(explicitProfile, similarity(a, b));

		long workLimit = ParallelismSettings.fusionWorkLimit;
		Evaluable<? extends PackedCollection> isolated;

		try {
			ParallelismSettings.fusionWorkLimit = 0;
			isolated = compile(isolatedProfile, Process.optimized(similarity(a, b)));
		} finally {
			ParallelismSettings.fusionWorkLimit = workLimit;
		}

		optimizedProfile.save("target/test-profiles/similarityOptimized.xml");
		explicitProfile.save("target/test-profiles/similarityExplicit.xml");
		isolatedProfile.save("target/test-profiles/similarityIsolated.xml");

		long optimizedRuns = optimizedProfile.getRunCount();
		long explicitRuns = explicitProfile.getRunCount();
		long isolatedRuns = isolatedProfile.getRunCount();
		log("kernelRuns optimized=" + optimizedRuns + " explicit=" + explicitRuns +
				" isolated=" + isolatedRuns + " evaluations=" + PROFILED_EVALUATIONS);
		Assert.assertEquals("Kernels run by the optimized similarity graph",
				PROFILED_EVALUATIONS, optimizedRuns);
		Assert.assertEquals("Kernels run by the unoptimized similarity graph",
				PROFILED_EVALUATIONS, explicitRuns);
		Assert.assertEquals("Kernels run with the small-work rule disabled",
				3L * PROFILED_EVALUATIONS, isolatedRuns);

		int rounds = 5;
		int iterations = 500;
		long optimizedNanos = Long.MAX_VALUE;
		long explicitNanos = Long.MAX_VALUE;
		long isolatedNanos = Long.MAX_VALUE;

		for (int r = 0; r < rounds; r++) {
			optimizedNanos = Math.min(optimizedNanos, time(optimized, iterations));
			explicitNanos = Math.min(explicitNanos, time(explicit, iterations));
			isolatedNanos = Math.min(isolatedNanos, time(isolated, iterations));
		}

		log("msPerEval optimized=" + String.format("%.4f", optimizedNanos / (iterations * 1e6)) +
				" explicit=" + String.format("%.4f", explicitNanos / (iterations * 1e6)) +
				" isolated=" + String.format("%.4f", isolatedNanos / (iterations * 1e6)));

		Assert.assertTrue("Optimized evaluation (" + optimizedNanos + " ns) is slower than " +
						"the unoptimized evaluation (" + explicitNanos + " ns) beyond noise",
				optimizedNanos <= explicitNanos * 1.5);
	}

	/**
	 * Compiles the given graph while recording its compilation in a profile, and evaluates it
	 * {@link #PROFILED_EVALUATIONS} times under the same profile, so that the profile records
	 * every kernel run and the run time of each compiled kernel.
	 *
	 * @param profile the profile that records the compiled kernels
	 * @param graph   the graph to compile
	 * @return the compiled graph
	 */
	private static Evaluable<? extends PackedCollection> compile(OperationProfileNode profile,
																 Supplier<Evaluable<? extends PackedCollection>> graph) {
		Hardware.getLocalHardware().assignProfile(profile);

		try {
			Evaluable<? extends PackedCollection> evaluable = graph.get();
			time(evaluable, PROFILED_EVALUATIONS);
			return evaluable;
		} finally {
			Hardware.getLocalHardware().assignProfile(null);
		}
	}

	/**
	 * Measures the time of evaluating a compiled graph repeatedly, releasing the output of each
	 * evaluation as soon as it is produced so that deferred cleanup does not affect the timing.
	 *
	 * @param evaluable  the compiled graph
	 * @param iterations the number of evaluations
	 * @return the elapsed time of all evaluations, in nanoseconds
	 */
	private static long time(Evaluable<? extends PackedCollection> evaluable, int iterations) {
		long start = System.nanoTime();
		for (int i = 0; i < iterations; i++) {
			evaluable.evaluate().destroy();
		}
		return System.nanoTime() - start;
	}

	/**
	 * A reduction whose work is large, read by several consumers, is still isolated: a sum of
	 * 512 elements for each of 1000 rows, read by both a product and a quotient, does more
	 * serial work per thread than the fusion limits allow.
	 */
	@Test(timeout = 60000)
	public void largeReductionWithSeveralReadersIsIsolated() {
		int rows = 1000;
		int cols = 512;
		PackedCollection x = new PackedCollection(shape(rows, cols, 1)).randFill();

		CollectionProducer total = cp(x).sum(1).reshape(rows, 1, 1);
		CollectionProducer graph = cp(x).multiply(total).add(cp(x).divide(total));

		List<Process<?, ?>> isolated = isolatedProcesses(graph);
		Assert.assertTrue("A large reduction with several readers is isolated",
				containsIsolatedReduction(isolated));
	}

	/**
	 * A small reduction read by several consumers is still isolated, however small its work:
	 * a sum of 40 elements for each of 10 rows, read by both a product and a quotient of
	 * parallelism 400, would be within the fusion limits for either reader alone, but embedding
	 * it would repeat its iterations in each of them.
	 */
	@Test(timeout = 60000)
	public void smallReductionWithSeveralReadersIsIsolated() {
		int rows = 10;
		int cols = 40;
		PackedCollection x = new PackedCollection(shape(rows, cols, 1)).randFill();

		CollectionProducer total = cp(x).sum(1).reshape(rows, 1, 1);
		CollectionProducer graph = cp(x).multiply(total).add(cp(x).divide(total));

		List<Process<?, ?>> isolated = isolatedProcesses(graph);
		Assert.assertTrue("A small reduction with several readers is isolated",
				containsIsolatedReduction(isolated));
	}

	/**
	 * The same small reduction with a single reader is embedded in it: a sum of 40 elements
	 * for each of 10 rows, read only by a product of parallelism 400, is not isolated.
	 */
	@Test(timeout = 60000)
	public void smallReductionWithOneReaderIsEmbedded() {
		int rows = 10;
		int cols = 40;
		PackedCollection x = new PackedCollection(shape(rows, cols, 1)).randFill();

		CollectionProducer total = cp(x).sum(1).reshape(rows, 1, 1);
		CollectionProducer graph = cp(x).multiply(total);

		List<Process<?, ?>> isolated = isolatedProcesses(graph);
		Assert.assertFalse("A small reduction with one reader is embedded",
				containsIsolatedReduction(isolated));
	}

	/**
	 * A pass started with {@link ProcessContext#base()} does not know how many readers each
	 * process has, so the same small reduction, read only by a product, is isolated by its
	 * iteration count as it was before the small-work rule existed. Embedding it there could
	 * repeat it in readers the pass cannot see.
	 */
	@Test(timeout = 60000)
	public void smallReductionWithUnknownReadersIsIsolated() {
		int rows = 10;
		int cols = 40;
		PackedCollection x = new PackedCollection(shape(rows, cols, 1)).randFill();

		CollectionProducer total = cp(x).sum(1).reshape(rows, 1, 1);
		CollectionProducer graph = cp(x).multiply(total);

		List<Process<?, ?>> isolated =
				isolatedProcesses(Process.asProcess(graph).optimize(ProcessContext.base()));
		Assert.assertTrue("A small reduction with unknown readers is isolated",
				containsIsolatedReduction(isolated));
	}

	/**
	 * A reduction with few elements per output but many outputs is still isolated once the
	 * total work of embedding it exceeds {@link ParallelismSettings#fusionWorkLimit}: a sum of
	 * 40 elements for each of 10,000 frames, broadcast to parallelism 400,000, is 16 million
	 * operations embedded.
	 */
	@Test(timeout = 60000)
	public void reductionWithLargeTotalWorkIsIsolated() {
		PackedCollection a = new PackedCollection(shape(10000, 40, 1)).randFill();
		PackedCollection b = new PackedCollection(shape(10000, 40, 1)).randFill();

		List<Process<?, ?>> isolated = isolatedProcesses(similarity(a, b));
		Assert.assertTrue("A reduction whose embedded work is large is isolated",
				containsIsolatedReduction(isolated));
	}

	/**
	 * The index of the maximum of each row is never embedded because of its small size, since
	 * its unrolled expression doubles with every element it compares: the index of the
	 * maximum of 20 elements for each of 3 rows, read only by a mask of parallelism 60, is
	 * isolated although the work of embedding it is within the fusion limits.
	 */
	@Test(timeout = 60000)
	public void indexOfMaxIsNotEmbeddedBySize() {
		int rows = 3;
		int cols = 20;
		PackedCollection x = new PackedCollection(shape(rows, cols)).randFill();

		CollectionProducer index = indexOfMax(cp(x.traverse(1))).reshape(shape(rows, 1))
				.repeat(1, cols).reshape(shape(rows, cols));
		CollectionProducer graph = equals(integers(0, rows * cols).mod(cols).reshape(shape(rows, cols)),
				index, c(1.0), c(0.0));

		List<Process<?, ?>> isolated = isolatedProcesses(graph);
		Assert.assertTrue("The index of the maximum is isolated",
				isolated.stream().flatMap(p -> p.getChildren().stream())
						.anyMatch(c -> c instanceof IndexOfExtremumComputation));
	}

	/**
	 * A search over a group small enough for an ordinary reduction to be embedded is isolated too:
	 * the unrolled index of the maximum of 9 elements reads the input hundreds of times.
	 */
	@Test(timeout = 60000)
	public void smallIndexOfMaxIsIsolated() {
		int rows = 3;
		int cols = 9;
		PackedCollection x = new PackedCollection(shape(rows, cols)).randFill();

		CollectionProducer graph = indexOfMax(cp(x.traverse(1))).reshape(shape(rows)).add(c(1.0));

		List<Process<?, ?>> isolated = isolatedProcesses(graph);
		Assert.assertTrue("The index of the maximum is isolated",
				isolated.stream().flatMap(p -> p.getChildren().stream())
						.anyMatch(c -> c instanceof IndexOfExtremumComputation));
	}

	/**
	 * A small reduction inside another aggregation is still isolated, so that a chain of
	 * reductions is never embedded in one another: the mean subtracted inside a variance
	 * ({@code mean((x - mean(x))^2)}) is isolated even though its own work is small.
	 */
	@Test(timeout = 60000)
	public void reductionInsideAggregationIsIsolated() {
		int rows = 10;
		int cols = 40;
		PackedCollection x = new PackedCollection(shape(rows, cols, 1)).randFill();

		CollectionProducer mean = cp(x).sum(1).divide(cols).reshape(rows, 1, 1);
		CollectionProducer deviation = cp(x).subtract(mean);
		CollectionProducer variance = deviation.multiply(deviation).sum(1).divide(cols);

		List<Process<?, ?>> isolated = isolatedProcesses(variance);
		Assert.assertTrue("A reduction inside another aggregation is isolated",
				containsIsolatedReduction(isolated));
	}

	/**
	 * The context a real sum creates for its children records how many elements it aggregates
	 * for each output, so the small-work rule of {@link ParallelismTargetOptimization}, which
	 * applies only to a context with an aggregation count above
	 * {@link ParallelismSettings#fusionMinAggregationCount}, is reached during
	 * {@link Process#optimize()} and not only when a test builds such a context by hand. The
	 * sum of the similarity graph aggregates 40 elements for each of its 100 outputs, and the
	 * context it creates for its children, which is the one the optimization strategy
	 * receives for them, records both.
	 */
	@Test(timeout = 60000)
	public void sumContextRecordsAggregation() {
		PackedCollection a = new PackedCollection(shape(100, 40, 1)).randFill();
		PackedCollection b = new PackedCollection(shape(100, 40, 1)).randFill();

		List<AggregatedProducerComputation> reductions =
				Process.asProcess(multiply(cp(a), cp(b)).sum(1)).all()
					.filter(p -> p instanceof AggregatedProducerComputation)
					.map(p -> (AggregatedProducerComputation) p)
					.collect(Collectors.toList());
		Assert.assertEquals("Aggregations in the sum of the similarity graph", 1, reductions.size());

		ParallelProcessContext context = reductions.get(0).createContext(ProcessContext.base());
		Assert.assertEquals("Aggregation count recorded by the sum", 40, context.getAggregationCount());
		Assert.assertEquals("Parallelism recorded by the sum", 100, context.getCountLong());
	}

	/**
	 * The context a sum creates for its children folds the sum's own expansion width, its
	 * group size, into {@link ParallelProcessContext#getExpansionWidth()}, but the width it
	 * inherited from the sum's ancestors leaves it out. The small-work rule multiplies the
	 * aggregation count by the inherited width only, so that the 40 terms of the similarity
	 * sum are not counted twice and the graph is still kept in one kernel.
	 */
	@Test(timeout = 60000)
	public void sumContextExcludesOwnExpansionWidth() {
		PackedCollection a = new PackedCollection(shape(100, 40, 1)).randFill();
		PackedCollection b = new PackedCollection(shape(100, 40, 1)).randFill();

		AggregatedProducerComputation sum =
				Process.asProcess(multiply(cp(a), cp(b)).sum(1)).all()
					.filter(p -> p instanceof AggregatedProducerComputation)
					.map(p -> (AggregatedProducerComputation) p)
					.findFirst().orElseThrow();

		ParallelProcessContext context = sum.createContext(ProcessContext.base());
		Assert.assertEquals("Expansion width including the sum", 40, context.getExpansionWidth());
		Assert.assertEquals("Expansion width inherited from the sum's ancestors",
				1, context.getInheritedExpansionWidth());
	}

	/**
	 * A context describes the structural properties of a position in the process tree and
	 * holds no reference to the process it was created for: once the sum is unreachable except
	 * through the context, it is collected, and the context still reports the widths of the
	 * position it describes.
	 */
	@Test(timeout = 60000)
	public void contextDoesNotRetainProcess() {
		PackedCollection a = new PackedCollection(shape(100, 40, 1)).randFill();
		PackedCollection b = new PackedCollection(shape(100, 40, 1)).randFill();

		AggregatedProducerComputation sum = similaritySum(a, b);
		ParallelProcessContext context = sum.createContext(ProcessContext.base());

		WeakReference<AggregatedProducerComputation> reference = new WeakReference<>(sum);
		sum = null;

		for (int i = 0; i < 50 && reference.get() != null; i++) {
			System.gc();
			Thread.yield();
		}

		Assert.assertNull("The context kept its process reachable", reference.get());
		Assert.assertEquals("Expansion width after the process is collected", 40,
				context.getExpansionWidth());
		Assert.assertEquals("Inherited width after the process is collected", 1,
				context.getInheritedExpansionWidth());
	}

	/**
	 * A {@link ComputableProcessContext} keeps its compute requirements and expansion-width
	 * position through both ways a context is derived from it: re-wrapping it with other
	 * requirements copies its inherited width, and nesting a dominated process under it (the
	 * early-return path of {@link ParallelProcessContext#of(ProcessContext, ParallelProcess)})
	 * produces a {@link ComputableProcessContext} that carries the ancestor's requirements and
	 * describes the nested position (inherited 40, accumulated 80).
	 */
	@Test(timeout = 60000)
	public void computableContextKeepsRequirementsAndWidthWhenNested() {
		PackedCollection a = new PackedCollection(shape(100, 40, 1)).randFill();
		PackedCollection b = new PackedCollection(shape(100, 40, 1)).randFill();
		PackedCollection x = new PackedCollection(shape(10)).randFill();
		PackedCollection y = new PackedCollection(shape(10)).randFill();

		ParallelProcessContext sumContext = similaritySum(a, b).createContext(ProcessContext.base());
		ComputableProcessContext ancestor =
				ComputableProcessContext.of(sumContext, List.of(ComputeRequirement.CPU));
		Assert.assertEquals("Requirements attached to the ancestor",
				List.of(ComputeRequirement.CPU), ancestor.getRequirements());
		Assert.assertEquals("Inherited width copied when re-wrapping",
				sumContext.getInheritedExpansionWidth(), ancestor.getInheritedExpansionWidth());
		Assert.assertEquals("Accumulated width copied when re-wrapping",
				sumContext.getExpansionWidth(), ancestor.getExpansionWidth());

		ParallelProcess<?, ?> inner = (ParallelProcess<?, ?>) Process.asProcess(multiply(cp(x), cp(y)));
		ParallelProcessContext nested = ParallelProcessContext.of(ancestor, inner);

		Assert.assertTrue("Nesting keeps the context type",
				nested instanceof ComputableProcessContext);
		Assert.assertEquals("Requirements carried to the nested position",
				List.of(ComputeRequirement.CPU), ((ComputableProcessContext) nested).getRequirements());
		Assert.assertEquals("Width inherited from the enclosing sum", 40,
				nested.getInheritedExpansionWidth());
		Assert.assertEquals("Width including the multiply", 80, nested.getExpansionWidth());
		Assert.assertEquals("Parallelism kept from the ancestor", 100, nested.getCountLong());
		Assert.assertSame("Reader counts shared with the ancestor", ancestor.getReaders(),
				nested.getReaders());
	}

	/**
	 * A process whose parallelism is dominated by its ancestor's keeps the ancestor's
	 * parallelism and aggregation count, but its context still describes its own position: the
	 * ancestor's accumulated width is what it inherits, and its own width is folded over that.
	 * A binary multiply of 10 elements nested under the similarity sum (parallelism 100,
	 * aggregation 40) therefore inherits 40 and accumulates 80.
	 */
	@Test(timeout = 60000)
	public void dominatedProcessContextDescribesItsOwnPosition() {
		PackedCollection a = new PackedCollection(shape(100, 40, 1)).randFill();
		PackedCollection b = new PackedCollection(shape(100, 40, 1)).randFill();
		PackedCollection x = new PackedCollection(shape(10)).randFill();
		PackedCollection y = new PackedCollection(shape(10)).randFill();

		ParallelProcessContext ancestor = similaritySum(a, b).createContext(ProcessContext.base());
		ParallelProcess<?, ?> inner = (ParallelProcess<?, ?>) Process.asProcess(multiply(cp(x), cp(y)));
		ParallelProcessContext context = ParallelProcessContext.of(ancestor, inner);

		Assert.assertNotSame("The multiply's context describes its own position", ancestor, context);
		Assert.assertEquals("Parallelism kept from the ancestor", 100, context.getCountLong());
		Assert.assertEquals("Aggregation count kept from the ancestor", 40,
				context.getAggregationCount());
		Assert.assertEquals("Depth kept from the ancestor", ancestor.getDepth(), context.getDepth());
		Assert.assertEquals("Width inherited from the enclosing sum", 40,
				context.getInheritedExpansionWidth());
		Assert.assertEquals("Width including the multiply", 80, context.getExpansionWidth());
		Assert.assertSame("Reader counts shared with the ancestor", ancestor.getReaders(),
				context.getReaders());
	}

	/**
	 * A process with a single child emits that child once, so its context inherits the
	 * ancestor's accumulated width and adds nothing of its own, even when, like a reshape, it
	 * reports its child's width as its own. The reshape of the similarity sum under a binary
	 * multiply therefore inherits and accumulates 2, leaving the sum's group size of 40 to be
	 * folded when the sum's own position is reached.
	 */
	@Test(timeout = 60000)
	public void singleChildContextAddsNoWidth() {
		PackedCollection a = new PackedCollection(shape(100, 40, 1)).randFill();
		PackedCollection b = new PackedCollection(shape(100, 40, 1)).randFill();
		PackedCollection x = new PackedCollection(shape(100)).randFill();
		PackedCollection y = new PackedCollection(shape(100)).randFill();

		ParallelProcess<?, ?> outer = (ParallelProcess<?, ?>) Process.asProcess(multiply(cp(x), cp(y)));
		ParallelProcessContext ancestor = ParallelProcessContext.of(0, outer);

		ParallelProcess<?, ?> reshape = (ParallelProcess<?, ?>)
				Process.asProcess(multiply(cp(a), cp(b)).sum(1).reshape(100, 1, 1));
		Assert.assertEquals("The reshape has one child", 1, reshape.getChildren().size());
		Assert.assertEquals("The reshape reports the width of the sum", 40,
				Process.expansionWidth(reshape));

		ParallelProcessContext context = ParallelProcessContext.of(ancestor, reshape);
		Assert.assertEquals("Width inherited from the enclosing multiply", 2,
				context.getInheritedExpansionWidth());
		Assert.assertEquals("Width at the reshape's position", 2, context.getExpansionWidth());
	}

	/**
	 * A sum nested under another process builds its own context for its children rather than
	 * handing the ancestor's context back unchanged: its input and its output destination make
	 * two children, so its group size of 40 is folded over the width of 2 inherited from the
	 * binary multiply above it, and the inherited width still leaves the sum's own width out.
	 */
	@Test(timeout = 60000)
	public void nestedSumContextFoldsOwnExpansionWidth() {
		PackedCollection a = new PackedCollection(shape(100, 40, 1)).randFill();
		PackedCollection b = new PackedCollection(shape(100, 40, 1)).randFill();
		PackedCollection x = new PackedCollection(shape(100)).randFill();
		PackedCollection y = new PackedCollection(shape(100)).randFill();

		ParallelProcess<?, ?> outer = (ParallelProcess<?, ?>) Process.asProcess(multiply(cp(x), cp(y)));
		ParallelProcessContext ancestor = ParallelProcessContext.of(0, outer);
		Assert.assertEquals("Width of the enclosing multiply", 2, ancestor.getExpansionWidth());

		AggregatedProducerComputation sum = similaritySum(a, b);
		Assert.assertTrue("The sum has more than one child", sum.getChildren().size() > 1);

		ParallelProcessContext context = sum.createContext(ancestor);
		Assert.assertNotSame("The sum builds its own context", ancestor, context);
		Assert.assertEquals("Aggregation count recorded by the nested sum", 40,
				context.getAggregationCount());
		Assert.assertEquals("Expansion width including the nested sum", 80,
				context.getExpansionWidth());
		Assert.assertEquals("Expansion width inherited from the nested sum's ancestors", 2,
				context.getInheritedExpansionWidth());
	}

	/**
	 * Builds the reduction of the similarity graph {@code sum(a * b, 1)}.
	 *
	 * @param a the first operand
	 * @param b the second operand
	 * @return the sum computation of the graph
	 */
	private AggregatedProducerComputation similaritySum(PackedCollection a, PackedCollection b) {
		return Process.asProcess(multiply(cp(a), cp(b)).sum(1)).all()
				.filter(p -> p instanceof AggregatedProducerComputation)
				.map(p -> (AggregatedProducerComputation) p)
				.findFirst().orElseThrow();
	}

	/**
	 * Exposes {@link ParallelismTargetOptimization#isFusionFavored(ParallelProcessContext,
	 * Process, long, long)} so that the small-work rule can be checked against the context a
	 * real aggregation creates.
	 */
	private static class FusionRule extends ParallelismTargetOptimization {
		/**
		 * Applies the small-work rule to the context {@code parent} creates for its children,
		 * with a largest child of exactly the parent's parallelism times its aggregation count.
		 *
		 * @param parent the aggregation whose children would be fused with it
		 * @return {@code true} if keeping the children fused with {@code parent} is favored
		 */
		boolean isFused(ParallelProcess<?, ?> parent) {
			ParallelProcessContext context = parent.createContext(ProcessContext.base());
			long parallelism = parent.getParallelism();
			return isFusionFavored(context, parent, parallelism,
					parallelism * context.getAggregationCount());
		}
	}

	/**
	 * The serial work the small-work rule attributes to an aggregation is its own expansion width
	 * when that exceeds its aggregation count. A looped weighted sum of 32 outer iterations, each
	 * unrolling 16 inner products, aggregates 32 elements but emits 512 terms per output, which
	 * exceeds {@link ParallelismSettings#fusionSerialWorkLimit}, so it is not fused; a plain sum of
	 * 32 elements with the same parallelism is.
	 */
	@Test(timeout = 60000)
	public void loopedWeightedSumFusionCountsInnerTerms() {
		int outerCount = 32;
		int innerCount = 16;
		int outputSize = 4;
		int inputLength = outputSize + innerCount - 1;

		TraversalPolicy inputShape = shape(outerCount, inputLength);
		TraversalPolicy weightShape = shape(outerCount, innerCount);
		PackedCollection input = new PackedCollection(inputShape);
		PackedCollection weights = new PackedCollection(weightShape);

		LoopedWeightedSumComputation looped = new LoopedWeightedSumComputation(
				"loopedFusion", shape(outputSize).traverseEach(),
				outerCount, innerCount, inputShape, weightShape,
				(outputIndex, outerIndex, innerIndex) ->
						outerIndex.multiply(inputLength).add(outputIndex).add(innerIndex),
				(outputIndex, outerIndex, innerIndex) ->
						outerIndex.multiply(innerCount).add(innerIndex),
				cp(input), cp(weights));

		ParallelProcessContext context = looped.createContext(ProcessContext.base());
		Assert.assertEquals("Aggregation count of the looped sum", outerCount,
				context.getAggregationCount());
		Assert.assertTrue("Inner terms exceed the serial work limit",
				(long) outerCount * innerCount > ParallelismSettings.fusionSerialWorkLimit);
		Assert.assertTrue("Outer count alone is within the serial work limit",
				outerCount <= ParallelismSettings.fusionSerialWorkLimit);

		FusionRule rule = new FusionRule();
		Assert.assertFalse("A looped sum whose unrolled terms are too many is not fused",
				rule.isFused(looped));

		PackedCollection values = new PackedCollection(shape(outputSize, outerCount, 1)).randFill();
		Assert.assertTrue("A plain sum of the same aggregation count is fused",
				rule.isFused(similaritySum(values, values)));
	}

	/**
	 * {@link ParallelismSettings#isFusionFavored(long, long)} accepts a fused kernel only while
	 * both its serial work per thread and its total work are within their limits.
	 */
	@Test(timeout = 10000)
	public void fusionLimits() {
		long serial = ParallelismSettings.fusionSerialWorkLimit;
		long total = ParallelismSettings.fusionWorkLimit;

		Assert.assertTrue(ParallelismSettings.isFusionFavored(4000, 40));
		Assert.assertTrue(ParallelismSettings.isFusionFavored(total / serial, serial));
		Assert.assertFalse(ParallelismSettings.isFusionFavored(1, serial + 1));
		Assert.assertFalse(ParallelismSettings.isFusionFavored(total / serial + 1, serial));
		Assert.assertFalse(ParallelismSettings.isFusionFavored(Integer.MAX_VALUE, 1));
		Assert.assertFalse(ParallelismSettings.isFusionFavored(0, 1));
	}
}
