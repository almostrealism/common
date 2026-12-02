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

package org.almostrealism.hardware.mem;

import io.almostrealism.code.Memory;
import io.almostrealism.code.MemoryProvider;
import io.almostrealism.compute.ComputeRequirement;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.hardware.metal.MetalCommandRunner;
import org.almostrealism.hardware.metal.MetalComputeContext;
import org.almostrealism.hardware.test.SemaphoreChainBatchingTest;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

/**
 * Tests a kernel that both folds small arguments into an aggregate and stages an argument held in
 * native memory, as a cell graph that reads a decoded sample buffer does on a device backend. The
 * folded accumulators and the staged input are disjoint memory, so each group of copies around a
 * dispatch is ordered after only the work it depends on: every dispatch must leave the results a
 * kernel with no staging would, and on Metal a dispatch must be submitted in one command buffer,
 * rather than one for each group of copies that the host copies of the staged input would
 * otherwise separate. Each test enables argument aggregation itself, restoring the previous setting
 * afterwards, so the aggregate copies are exercised whatever the environment configures.
 */
public class AggregateWithStagedArgumentTest extends TestSuiteBase {
	/** Number of accumulators the kernel updates: enough positions that a Metal kernel folds them. */
	private static final int ACCUMULATORS = 16;

	/** Length of the native input, longer than a folded argument may be, so it is staged instead. */
	private static final int INPUT_LENGTH = 4 * MemoryDataArgumentMap.maxAggregateLength;

	/** Number of measured dispatches. */
	private static final int DISPATCHES = 8;

	/**
	 * Each dispatch adds one element of a native-memory input to each accumulator, so after every
	 * dispatch each accumulator holds its input element times the number of dispatches so far, and
	 * the input is unchanged.
	 */
	@Test(timeout = 120000)
	public void accumulatorsAndStagedInputAgreeAfterEveryDispatch() {
		List<PackedCollection> accumulators = new ArrayList<>();
		IntStream.range(0, ACCUMULATORS).forEach(i -> accumulators.add(new PackedCollection(1)));
		boolean aggregation = MemoryDataArgumentMap.enableArgumentAggregation;
		MemoryDataArgumentMap.enableArgumentAggregation = true;

		try (PackedCollection input = nativeInput()) {
			Runnable dispatch = accumulate("accumulateStagedInput", accumulators, input, null).get();

			for (int d = 1; d <= DISPATCHES; d++) {
				dispatch.run();
				assertAccumulated(accumulators, input, d);
			}
		} finally {
			MemoryDataArgumentMap.enableArgumentAggregation = aggregation;
			accumulators.forEach(PackedCollection::destroy);
		}
	}

	/**
	 * On Metal, a dispatch whose accumulators are folded into an aggregate and whose native input
	 * is staged commits exactly one command buffer, with its results correct after every dispatch.
	 * The accumulators are allocated where the Metal kernel keeps its own arguments, so that only
	 * the input needs staging, as it does for an audio sample buffer.
	 */
	@Test(timeout = 120000)
	public void metalDispatchCommitsOneCommandBuffer() {
		MetalComputeContext metal = SemaphoreChainBatchingTest.metalContext();
		Assume.assumeTrue("Metal is not available on this host", metal != null);

		MemoryProvider<? extends Memory> provider = metal.getDataContext().getKernelMemoryProvider();
		List<PackedCollection> accumulators = new ArrayList<>();
		IntStream.range(0, ACCUMULATORS).forEach(i -> accumulators.add(
				new PackedCollection(shape(1), 0, Bytes.of(provider.allocate(1), 1), 0)));
		boolean aggregation = MemoryDataArgumentMap.enableArgumentAggregation;
		MemoryDataArgumentMap.enableArgumentAggregation = true;

		try (PackedCollection input = nativeInput()) {
			Runnable dispatch = accumulate("accumulateStagedInputOnMetal", accumulators, input,
					List.of(ComputeRequirement.MTL)).get();
			dispatch.run();
			assertAccumulated(accumulators, input, 1);

			MetalCommandRunner runner = metal.getCommandRunner();

			for (int d = 2; d <= DISPATCHES + 1; d++) {
				long commits = runner.getCommitCount();
				dispatch.run();

				Assert.assertEquals("command buffers committed by dispatch " + d,
						1, runner.getCommitCount() - commits);
				assertAccumulated(accumulators, input, d);
			}
		} finally {
			MemoryDataArgumentMap.enableArgumentAggregation = aggregation;
			accumulators.forEach(PackedCollection::destroy);
		}
	}

	/**
	 * Returns an input of {@link #INPUT_LENGTH} elements in native memory, as a decoded audio file
	 * is loaded, whose element {@code i} is {@code i + 1}.
	 *
	 * @return the native input
	 */
	private PackedCollection nativeInput() {
		MemoryProvider<? extends Memory> provider = Hardware.getLocalHardware().getNativeBufferMemoryProvider();
		PackedCollection input = new PackedCollection(shape(INPUT_LENGTH), 0,
				Bytes.of(provider.allocate(INPUT_LENGTH), INPUT_LENGTH), 0);

		try (PackedCollection values = integers(0, INPUT_LENGTH).add(1.0).evaluate()) {
			input.setFrom(0, values);
		}

		return input;
	}

	/**
	 * Returns the operation that adds element {@code i} of {@code input} to accumulator {@code i}
	 * for every accumulator, compiled as one kernel.
	 *
	 * @param name         the name of the operation
	 * @param accumulators the accumulators
	 * @param input        the input
	 * @param requirements the compute requirements of the operation, or {@code null} for the default
	 * @return the operation
	 */
	private OperationList accumulate(String name, List<PackedCollection> accumulators,
									 PackedCollection input, List<ComputeRequirement> requirements) {
		OperationList list = requirements == null ? new OperationList(name) : new OperationList(name, requirements);

		for (int i = 0; i < accumulators.size(); i++) {
			PackedCollection accumulator = accumulators.get(i);
			list.add(a(p(accumulator), cp(accumulator).add(cp(input.range(shape(1), i)))));
		}

		return list;
	}

	/**
	 * Asserts that each accumulator holds its input element times {@code dispatches}, and that the
	 * input elements the kernel reads are unchanged.
	 *
	 * @param accumulators the accumulators
	 * @param input        the input
	 * @param dispatches   the number of dispatches made so far
	 */
	private void assertAccumulated(List<PackedCollection> accumulators, PackedCollection input, int dispatches) {
		for (int i = 0; i < accumulators.size(); i++) {
			Assert.assertEquals("input " + i, i + 1.0, input.toDouble(i), 0.0);
			Assert.assertEquals("accumulator " + i + " after dispatch " + dispatches,
					dispatches * (i + 1.0), accumulators.get(i).toDouble(0), 1e-4);
		}
	}
}
