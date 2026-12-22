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

import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.concurrent.Submittable;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.streams.Semaphore;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.OperationListRunner;
import org.almostrealism.hardware.computations.HardwareEvaluable;
import org.almostrealism.hardware.metal.MetalCommandRunner;
import org.almostrealism.hardware.metal.MetalComputeContext;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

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
