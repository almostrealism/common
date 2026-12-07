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

import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.hardware.mem.MemoryDataCopy;
import org.almostrealism.hardware.mem.MemorySharingRegime;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.List;
import java.util.Random;

/**
 * Storage that an operation allocates only to pass a value from one step to the next is owned
 * by an object &mdash; the invocation it was allocated for, or the compiled operation that reads
 * it &mdash; and destroyed with that object, rather than left for the garbage collector.
 *
 * <p>Repeating such an operation must therefore leave the native memory held by the backends
 * where its first run left it. Memory is read without requesting a garbage collection, because
 * a small Java heap collects rarely and a run that depended on the collector would accumulate
 * these buffers for as long as it went uncollected &mdash; the defect these tests guard against.
 * Each test runs the operation once first, so that compilation and every buffer the operation
 * keeps for its own use are part of the baseline.</p>
 */
public class TransientAllocationReleaseTest extends TestSuiteBase implements AllocationTestFeatures {
	/** Width of the layers of the compiled model. */
	private static final int WIDTH = 2048;

	/** Runs after the first. */
	private static final int RUNS = 24;

	/** How long a reading may take to settle after a run, in milliseconds. */
	private static final long SETTLE_MILLIS = 5000;

	/**
	 * A compiled copy whose source is a computation owns the buffer it evaluates that
	 * computation into: repeated runs reuse that one buffer instead of allocating a new one per
	 * run, and destroying the compiled copy frees it.
	 */
	@Test(timeout = 120000)
	public void computedCopySourceIsOwnedByTheCopy() {
		int size = 1 << 18;
		long bufferBytes = (long) size * Double.BYTES;
		PackedCollection src = new PackedCollection(size);
		PackedCollection dst = new PackedCollection(size);
		Runnable copy = null;

		try {
			src.fill(1.0);
			long beforeCopy = allocatedMemory();

			OperationList list = new OperationList("Computed copy source", false);
			list.add(new MemoryDataCopy("source plus one to dst", cp(src).add(1.0), p(dst), size));
			copy = list.get();

			assertRepeatable(copy, bufferBytes);
			assertEquals(2.0, dst.toDouble(size - 1));

			Destroyable.destroy(copy);
			copy = null;

			long destroyed = settledAllocatedMemory(beforeCopy + bufferBytes / 2, SETTLE_MILLIS);
			assertTrue("destroying the compiled copy left " + (destroyed - beforeCopy) + " bytes: " +
					describeAllocatedMemory(5), destroyed <= beforeCopy + bufferBytes / 2);
		} finally {
			Destroyable.destroy(copy);
			src.destroy();
			dst.destroy();
		}
	}

	/**
	 * A compiled model whose layers record their outputs on every forward pass keeps no more
	 * memory after many passes than after the first.
	 */
	@Test(timeout = 120000)
	public void compiledModelForwardDoesNotAccumulate() {
		PackedCollection weights = new PackedCollection(shape(WIDTH, WIDTH));
		PackedCollection input = new PackedCollection(shape(1, WIDTH));
		CompiledModel compiled = null;

		try {
			weights.fill(1.0 / WIDTH);
			input.fill(0.5);

			Model model = new Model(shape(1, WIDTH));
			model.add(dense(weights));
			model.add(silu());
			model.add(dense(weights));
			model.add(silu());
			compiled = model.compile(false);

			CompiledModel forward = compiled;
			assertRepeatable(() -> forward.forward(input), (long) WIDTH * Double.BYTES);
		} finally {
			input.destroy();
			weights.destroy();
			if (compiled != null) compiled.destroy();
		}
	}

	/**
	 * A compiled model releases the buffers its layers record activations into when asked,
	 * without being destroyed: the memory is returned, the next forward pass allocates the
	 * buffers again and produces exactly the result it produced before, and destroying the
	 * compiled model releases the buffers for good.
	 */
	@Test(timeout = 120000)
	public void compiledModelReleasesActivationsBetweenPasses() {
		int rows = 256;

		PackedCollection weights = new PackedCollection(shape(WIDTH, WIDTH));
		PackedCollection input = new PackedCollection(shape(rows, WIDTH));
		PackedCollection first = null;
		CompiledModel compiled = null;

		try {
			weights.fill(1.0 / WIDTH);
			input.randnFill(new Random(1));
			long beforeModel = allocatedMemory();

			Model model = new Model(shape(rows, WIDTH));
			model.add(dense(weights));
			model.add(silu());
			model.add(dense(weights));
			model.add(silu());
			compiled = model.compile(false);

			first = compiled.forward(input).clone();
			long held = allocatedMemory();
			long activationBytes = allocatedMemoryOf(List.of(first));
			assertTrue("the activations are not held by an accounting memory provider", activationBytes > 0);

			MemorySharingRegime regime = compiled.getMemorySharingRegime();
			long working = regime == null ? 4 * activationBytes : regime.getOccupiedBytes();
			assertTrue("the four layers hold less than two activations of working memory: " + working,
					working >= 2 * activationBytes);

			compiled.releaseActivations();
			long released = allocatedMemory();
			log("beforeModel=" + beforeModel + " held=" + held + " released=" + released +
					" workingMemory=" + working);
			assertTrue("releasing the activations of four layers returned only " + (held - released) +
							" of " + working + " bytes of working memory",
					held - released >= working);

			PackedCollection second = compiled.forward(input);
			assertEquals(first.getMemLength(), second.getMemLength());
			for (int i = 0; i < first.getMemLength(); i++) {
				assertEquals("element " + i, first.toDouble(i), second.toDouble(i), 0.0);
			}

			compiled.destroy();
			compiled = null;

			long limit = beforeModel + 3 * activationBytes;
			long destroyed = settledAllocatedMemory(limit, SETTLE_MILLIS);
			log("destroyed=" + destroyed);
			assertTrue("destroying the compiled model left " + (destroyed - beforeModel) +
							" bytes, beyond its output and the copy of the first result: " +
							describeAllocatedMemory(5),
					destroyed <= limit);
		} finally {
			if (first != null) first.destroy();
			if (compiled != null) compiled.destroy();
			input.destroy();
			weights.destroy();
		}
	}

	/**
	 * Runs {@code operation} once to establish the baseline, then {@link #RUNS} more times,
	 * asserting that the allocated memory never settles more than {@code margin} above the
	 * baseline.
	 *
	 * @param operation the operation to repeat
	 * @param margin    the bytes the allocated memory may rise above the baseline: less than
	 *                  what one leaked buffer per run would add over all the runs
	 */
	private void assertRepeatable(Runnable operation, long margin) {
		operation.run();

		long baseline = allocatedMemory();

		for (int i = 0; i < RUNS; i++) {
			operation.run();
		}

		long allocated = settledAllocatedMemory(baseline + margin, SETTLE_MILLIS);
		log("baseline=" + baseline + " allocatedAfterRuns=" + allocated);
		assertTrue(RUNS + " runs left " + (allocated - baseline) + " more bytes allocated than the first: " +
				describeAllocatedMemory(5), allocated <= baseline + margin);
	}
}
