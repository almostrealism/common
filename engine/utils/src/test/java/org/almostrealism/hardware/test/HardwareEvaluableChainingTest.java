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

package org.almostrealism.hardware.test;

import io.almostrealism.code.Computation;
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.concurrent.Submittable;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.streams.Semaphore;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.AcceleratedComputationEvaluable;
import org.almostrealism.hardware.DefaultComputer;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.MemoryBank;
import org.almostrealism.hardware.OperationListRunner;
import org.almostrealism.hardware.computations.HardwareEvaluable;
import org.almostrealism.hardware.mem.AcceleratedProcessDetails;
import org.almostrealism.hardware.metal.MetalCommandRunner;
import org.almostrealism.hardware.metal.MetalComputeContext;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Verifies that a {@link HardwareEvaluable} issued as an operation, as the destination-bound form
 * that {@link org.almostrealism.hardware.computations.Assignment#get()} returns for a value
 * evaluated straight into its destination, is chained by {@link OperationListRunner} instead of
 * being completed on the host.
 *
 * <p>Such a member re-views its kernel's result through a result processor, so it is a
 * {@link HardwareEvaluable} wrapping a destination-bound kernel. As a {@link Submittable}, it is
 * issued after the previous member's completion and only the end of the list waits: the results
 * must still reflect the order of the list, and on Metal the list must share one command buffer
 * rather than commit for the wait before the member and again for its own result. Every test runs
 * with the quiet delay lengthened by {@link QuietCommitPin}, so a pause of the host between two
 * members cannot commit the buffer and add a commit the list did not cause.</p>
 */
public class HardwareEvaluableChainingTest extends TestSuiteBase {
	/** Keeps the open command buffer open until the list closes it (see the class documentation). */
	@Rule
	public final QuietCommitPin quietCommit = new QuietCommitPin();

	/** Number of elements in each buffer. */
	private static final int SIZE = 16;

	/**
	 * The second member reads the buffer the first one writes, so its result is only correct if
	 * the chain orders it after the first. The second member must be the destination-bound
	 * {@link HardwareEvaluable}, which is the path this test exists to cover.
	 */
	@Test(timeout = 60000)
	public void chainedDestinationBoundEvaluationIsOrdered() {
		PackedCollection src = new PackedCollection(SIZE);
		PackedCollection mid = new PackedCollection(SIZE);
		PackedCollection dst = new PackedCollection(SIZE);
		rand(src.getShape()).add(1.0).into(src.traverseEach()).evaluate();

		OperationListRunner runner = chain(src, mid, dst, null);

		Runnable bound = runner.getOperations().get(1);
		assertTrue("The second member must be a HardwareEvaluable, but found " +
				bound.getClass().getSimpleName(), bound instanceof HardwareEvaluable);
		assertTrue(bound instanceof Submittable);

		runner.run();
		assertChained(src, dst);
	}

	/**
	 * On Metal, chaining the destination-bound evaluation keeps the list in one command buffer:
	 * running the list commits exactly once, for the wait at its end, where completing the
	 * evaluation on the host would commit for the wait before it and again for its own result.
	 */
	@Test(timeout = 60000)
	public void chainedDestinationBoundEvaluationCommitsOnce() {
		MetalComputeContext metal = SemaphoreChainBatchingTest.metalContext();
		Assume.assumeTrue("Requires a Metal compute context", metal != null);

		PackedCollection src = new PackedCollection(SIZE);
		PackedCollection mid = new PackedCollection(SIZE);
		PackedCollection dst = new PackedCollection(SIZE);
		rand(src.getShape()).add(1.0).into(src.traverseEach()).evaluate();

		OperationListRunner runner = chain(src, mid, dst, List.of(ComputeRequirement.MTL));

		// The first run compiles and prepares every member
		runner.run();
		assertChained(src, dst);

		dst.clear();

		MetalCommandRunner commands = metal.getCommandRunner();
		long baseline = commands.getCommitCount();

		Semaphore completion = runner.submit(null);
		assertEquals((double) baseline, (double) commands.getCommitCount());
		Assert.assertNotNull("The list must end with the evaluation's completion", completion);

		completion.waitFor();
		assertEquals((double) (baseline + 1), (double) commands.getCommitCount());
		assertChained(src, dst);
	}

	/**
	 * A {@link HardwareEvaluable} whose short-circuit replaces its kernel is evaluated on the host,
	 * which has no device dispatch to chain into, so {@link HardwareEvaluable#submit} must wait for
	 * its dependency before evaluating, complete the evaluation, and return no completion. The
	 * dependency here supplies the value the short-circuit reads, so a value observed before the
	 * dependency was waited would be zero rather than the supplied value.
	 */
	@Test(timeout = 60000)
	public void shortCircuitWaitsForDependencyAndCompletes() {
		PackedCollection value = new PackedCollection(1);
		double[] observed = new double[1];
		Evaluable<PackedCollection> shortCircuit = args -> {
			observed[0] = value.toDouble(0);
			return value;
		};

		HardwareEvaluable<PackedCollection> evaluable = new HardwareEvaluable<>(
				() -> { throw new UnsupportedOperationException("kernel should not be reached"); },
				null, shortCircuit, false);

		AtomicInteger waits = new AtomicInteger();
		Semaphore dependsOn = new Semaphore() {
			@Override
			public void waitFor() {
				waits.incrementAndGet();
				value.setMem(0, 7.0);
			}
		};

		Assert.assertNull(evaluable.submit(dependsOn));
		assertEquals(1, waits.get());
		assertEquals(7.0, observed[0]);

		value.setMem(0, 3.0);
		Assert.assertNull("Beginning a chain on the host must also complete without a handle",
				evaluable.submit(null));
		assertEquals(1, waits.get());
		assertEquals(3.0, observed[0]);
	}

	/**
	 * A {@link HardwareEvaluable} whose kernel is {@link Submittable} hands {@code dependsOn} to
	 * that kernel unchanged and returns exactly the completion the kernel returns, without waiting
	 * for the dependency or evaluating anything on the host.
	 */
	@Test(timeout = 60000)
	public void submittableKernelReceivesDependencyAndReturnsItsCompletion() {
		Semaphore kernelCompletion = () -> { };
		RecordingKernel kernel = new RecordingKernel(kernelCompletion);
		HardwareEvaluable<PackedCollection> evaluable = new HardwareEvaluable<>(() -> kernel, null, null, false);

		AtomicInteger waits = new AtomicInteger();
		Semaphore dependsOn = waits::incrementAndGet;

		Assert.assertSame(kernelCompletion, evaluable.submit(dependsOn));
		Assert.assertSame(dependsOn, kernel.received);
		assertEquals(1, kernel.submissions);
		assertEquals(0, kernel.evaluations);
		assertEquals(0, waits.get());

		Assert.assertSame(kernelCompletion, evaluable.submit(null));
		Assert.assertNull("Beginning a chain must pass no dependency to the kernel", kernel.received);
		assertEquals(2, kernel.submissions);
		assertEquals(0, kernel.evaluations);
	}

	/**
	 * A short-circuit takes precedence over a {@link Submittable} kernel: the kernel is neither
	 * submitted nor evaluated, and the short-circuit is evaluated on the host.
	 */
	@Test(timeout = 60000)
	public void shortCircuitTakesPrecedenceOverSubmittableKernel() {
		RecordingKernel kernel = new RecordingKernel(() -> { });
		AtomicInteger hostEvaluations = new AtomicInteger();
		Evaluable<PackedCollection> shortCircuit = args -> {
			hostEvaluations.incrementAndGet();
			return null;
		};

		HardwareEvaluable<PackedCollection> evaluable =
				new HardwareEvaluable<>(() -> kernel, null, shortCircuit, false);

		Assert.assertNull(evaluable.submit(null));
		assertEquals(1, hostEvaluations.get());
		assertEquals(0, kernel.submissions);
		assertEquals(0, kernel.evaluations);
	}

	/**
	 * A kernel that is not {@link Submittable} has no dispatch to chain into, so the evaluation
	 * waits for its dependency, evaluates the kernel on the host once, and returns no completion.
	 * The dependency supplies the value the kernel reads, so evaluating before the wait would
	 * observe zero.
	 */
	@Test(timeout = 60000)
	public void nonSubmittableKernelWaitsForDependencyAndEvaluatesOnHost() {
		PackedCollection value = new PackedCollection(1);
		double[] observed = new double[1];
		AtomicInteger evaluations = new AtomicInteger();
		Evaluable<PackedCollection> kernel = args -> {
			evaluations.incrementAndGet();
			observed[0] = value.toDouble(0);
			return value;
		};

		HardwareEvaluable<PackedCollection> evaluable = new HardwareEvaluable<>(() -> kernel, null, null, false);

		AtomicInteger waits = new AtomicInteger();
		Semaphore dependsOn = () -> {
			waits.incrementAndGet();
			value.setMem(0, 5.0);
		};

		Assert.assertNull(evaluable.submit(dependsOn));
		assertEquals(1, waits.get());
		assertEquals(1, evaluations.get());
		assertEquals(5.0, observed[0]);
	}

	/**
	 * An interrupt pending on the calling thread does not cut the host wait short: the
	 * dependency is still waited for before the evaluation, and the interrupt status is
	 * restored once {@link HardwareEvaluable#submit} returns.
	 */
	@Test(timeout = 60000)
	public void hostEvaluationWaitsThroughInterruptAndRestoresIt() {
		AtomicInteger waits = new AtomicInteger();
		boolean[] interruptedDuringWait = new boolean[1];
		Semaphore dependsOn = () -> {
			waits.incrementAndGet();
			interruptedDuringWait[0] = Thread.currentThread().isInterrupted();
		};

		AtomicInteger evaluations = new AtomicInteger();
		Evaluable<PackedCollection> kernel = args -> {
			evaluations.incrementAndGet();
			return null;
		};
		HardwareEvaluable<PackedCollection> evaluable = new HardwareEvaluable<>(() -> kernel, null, null, false);

		Thread.currentThread().interrupt();
		try {
			Assert.assertNull(evaluable.submit(dependsOn));
			assertTrue("The interrupt status must be restored", Thread.currentThread().isInterrupted());
		} finally {
			Thread.interrupted();
		}

		assertEquals(1, waits.get());
		assertTrue("The wait must not observe the pending interrupt", !interruptedDuringWait[0]);
		assertEquals(1, evaluations.get());
	}

	/**
	 * A {@link HardwareEvaluable} whose kernel is a compiled evaluation that has never been
	 * evaluated submits that kernel, and the kernel's submission performs the load check
	 * {@link AcceleratedComputationEvaluable#evaluate(Object...)} would perform: the kernel is
	 * compiled before its dispatch, rather than dispatched with no instructions bound.
	 */
	@Test(timeout = 60000)
	public void submittedCompiledKernelConfirmsLoad() {
		PackedCollection a = new PackedCollection(SIZE);
		PackedCollection b = new PackedCollection(SIZE);
		rand(a.getShape()).into(a.traverseEach()).evaluate();
		rand(b.getShape()).into(b.traverseEach()).evaluate();

		DefaultComputer computer = Hardware.getLocalHardware().getComputer();
		Computation<PackedCollection> sum = (Computation<PackedCollection>) cp(a).add(cp(b));
		AtomicInteger loadChecks = new AtomicInteger();
		AcceleratedComputationEvaluable<PackedCollection> kernel =
				new AcceleratedComputationEvaluable<>(computer.getContext(sum), sum) {
					@Override
					protected void confirmLoad() {
						loadChecks.incrementAndGet();
						super.confirmLoad();
					}
				};
		Assert.assertNull("The kernel must not be compiled before it is submitted", kernel.getArguments());

		HardwareEvaluable<PackedCollection> evaluable = new HardwareEvaluable<>(() -> kernel, null, null, false);
		Semaphore completion = evaluable.submit(null);

		assertEquals(1, loadChecks.get());
		Assert.assertNotNull("The kernel must be compiled by its submission", kernel.getArguments());
		Assert.assertNotNull("A dispatched kernel must return its completion", completion);
		completion.waitFor();

		PackedCollection result = kernel.evaluate();
		assertEquals(2, loadChecks.get());
		for (int i = 0; i < SIZE; i++) {
			assertEquals(a.toDouble(i) + b.toDouble(i), result.toDouble(i));
		}
	}

	/**
	 * Submitting a compiled evaluation dispatches it under the evaluation's own compute
	 * requirements, as {@link AcceleratedComputationEvaluable#run()} does, and restores the
	 * requirements that were active before the submission once it returns. The dispatch records the
	 * requirements active when it is applied, so a submission that skipped them would record the
	 * empty list the test starts with.
	 */
	@Test(timeout = 60000)
	public void submittedCompiledKernelDispatchesUnderItsRequirements() {
		PackedCollection a = new PackedCollection(SIZE);
		PackedCollection b = new PackedCollection(SIZE);
		rand(a.getShape()).into(a.traverseEach()).evaluate();
		rand(b.getShape()).into(b.traverseEach()).evaluate();

		DefaultComputer computer = Hardware.getLocalHardware().getComputer();
		List<ComputeRequirement> before = computer.getActiveRequirements();
		List<ComputeRequirement> required = List.of(ComputeRequirement.CPU);
		AtomicReference<List<ComputeRequirement>> active = new AtomicReference<>();

		Computation<PackedCollection> sum = (Computation<PackedCollection>) cp(a).add(cp(b));
		AcceleratedComputationEvaluable<PackedCollection> kernel =
				new AcceleratedComputationEvaluable<>(computer.getContext(sum), sum) {
					@Override
					public List<ComputeRequirement> getComputeRequirements() {
						return required;
					}

					@Override
					protected synchronized AcceleratedProcessDetails apply(MemoryBank output, Object[] args,
																		   Semaphore dependsOn) {
						active.set(computer.getActiveRequirements());
						return super.apply(output, args, dependsOn);
					}
				};

		Semaphore completion = new HardwareEvaluable<>(() -> kernel, null, null, false).submit(null);
		Assert.assertNotNull("A dispatched kernel must return its completion", completion);
		completion.waitFor();

		Assert.assertSame("The dispatch must run under the kernel's requirements", required, active.get());
		assertEquals(before, computer.getActiveRequirements());
		PackedCollection result = kernel.evaluate();
		for (int i = 0; i < SIZE; i++) {
			assertEquals(a.toDouble(i) + b.toDouble(i), result.toDouble(i));
		}
	}

	/**
	 * A kernel that is both {@link Evaluable} and {@link Submittable}, recording how it is used.
	 */
	private static class RecordingKernel implements Evaluable<PackedCollection>, Submittable {
		/** The completion every submission returns. */
		private final Semaphore completion;
		/** The dependency passed to the most recent submission. */
		private Semaphore received;
		/** The number of submissions. */
		private int submissions;
		/** The number of host evaluations. */
		private int evaluations;

		/**
		 * Creates a kernel whose submissions return {@code completion}.
		 *
		 * @param completion the completion to return from {@link #submit(Semaphore)}
		 */
		RecordingKernel(Semaphore completion) {
			this.completion = completion;
		}

		@Override
		public PackedCollection evaluate(Object... args) {
			evaluations++;
			return null;
		}

		@Override
		public Semaphore submit(Semaphore dependsOn) {
			submissions++;
			received = dependsOn;
			return completion;
		}
	}

	/**
	 * Builds the runner for {@code mid = 2 * src; dst = mid + 1}, whose second member is the
	 * destination-bound form of a {@link HardwareEvaluable} that re-views its kernel's result,
	 * as {@link org.almostrealism.hardware.computations.Assignment#get()} returns it for a value
	 * evaluated straight into its destination.
	 *
	 * @param src          the buffer the first member reads
	 * @param mid          the buffer the first member writes and the second reads
	 * @param dst          the buffer the second member writes
	 * @param requirements the compute requirements for both members, or {@code null} for none
	 * @return the runner that executes the two members in order
	 */
	private OperationListRunner chain(PackedCollection src, PackedCollection mid, PackedCollection dst,
									  List<ComputeRequirement> requirements) {
		if (requirements != null) {
			Hardware.getLocalHardware().getComputer().pushRequirements(requirements);
		}

		try {
			Runnable first = a(p(mid), cp(src).multiply(2.0)).get();

			Evaluable<PackedCollection> kernel = (Evaluable<PackedCollection>) (Evaluable) cp(mid).add(1.0).get();
			HardwareEvaluable<PackedCollection> value = new HardwareEvaluable<>(() -> kernel, null, null, false);
			value.setResultProcessor(out -> out.reshape(shape(SIZE)));
			Runnable second = (Runnable) value.into(dst);

			return new OperationListRunner(
					new OperationMetadata("chainedHardwareEvaluation", "Chained hardware evaluation"),
					List.of(first, second), requirements, null);
		} finally {
			if (requirements != null) {
				Hardware.getLocalHardware().getComputer().popRequirements();
			}
		}
	}

	/**
	 * Asserts that every element of {@code dst} is {@code 2 * src + 1}.
	 *
	 * @param src the input buffer
	 * @param dst the output buffer
	 */
	private void assertChained(PackedCollection src, PackedCollection dst) {
		for (int i = 0; i < SIZE; i++) {
			assertEquals(2.0 * src.toDouble(i) + 1.0, dst.toDouble(i));
		}
	}
}
