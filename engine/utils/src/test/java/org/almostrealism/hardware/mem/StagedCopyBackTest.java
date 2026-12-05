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
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.AcceleratedComputationOperation;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.instructions.ComputableInstructionSetManager;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.stream.IntStream;

/**
 * Tests that memory staged for a kernel on another provider is copied back after the kernel only
 * when the kernel may write it: {@link MemoryReplacementManager} registers a copy-back for a staged
 * root only if one of the arguments viewing it may be written, and the instructions compiled for an
 * operation record which of its arguments the compiled scope may write, so a staged input the
 * kernel only reads is copied in for each dispatch and never back out, while a staged destination
 * still receives the kernel's results.
 */
public class StagedCopyBackTest extends TestSuiteBase {
	/** Length of the native-memory collections, longer than a folded argument may be, so they are staged. */
	private static final int LENGTH = 4 * MemoryDataArgumentMap.maxAggregateLength;

	/** Number of dispatches of the compiled operation. */
	private static final int DISPATCHES = 4;

	/**
	 * Every argument of a manager with no target provider is staged, each in its own group, and
	 * only the group whose argument the kernel may write is copied back.
	 */
	@Test(timeout = 30000)
	public void onlyStagedArgumentsTheKernelMayWriteAreCopiedBack() {
		MemoryReplacementManager manager = new MemoryReplacementManager(null, null,
				(length, atomic) -> new Bytes(length, atomic), argument -> argument == 1);

		PackedCollection a = pack(1.0, 2.0);
		PackedCollection b = pack(3.0, 4.0);
		PackedCollection c = pack(5.0, 6.0);

		try {
			manager.processArguments(new Object[] { a, b, c });
			Assert.assertEquals("every staged argument is copied in", 3, manager.getPrepareOperations().size());
			Assert.assertEquals("only the written argument is copied back", 1, manager.getPostprocessOperations().size());
		} finally {
			manager.releaseTemporaries();
			a.destroy();
			b.destroy();
			c.destroy();
		}
	}

	/**
	 * Two arguments viewing one root are staged together, and the group is copied back when the
	 * kernel may write either of them, since the copy-back moves the whole staged range.
	 */
	@Test(timeout = 30000)
	public void rootIsCopiedBackWhenAnyArgumentViewingItMayBeWritten() {
		MemoryReplacementManager manager = new MemoryReplacementManager(null, null,
				(length, atomic) -> new Bytes(length, atomic), argument -> argument == 1);

		PackedCollection root = pack(1.0, 2.0, 3.0, 4.0);

		try {
			manager.processArguments(new Object[] { root.range(shape(2), 0), root.range(shape(2), 2) });
			Assert.assertEquals("one root is one staged group", 1, manager.getPrepareOperations().size());
			Assert.assertEquals("the group is written through its second argument", 1,
					manager.getPostprocessOperations().size());
		} finally {
			manager.releaseTemporaries();
			root.destroy();
		}
	}

	/**
	 * A manager that is not told which arguments the kernel writes treats every argument as
	 * written, and so copies back every staged group.
	 */
	@Test(timeout = 30000)
	public void withoutKnownWritesEveryStagedArgumentIsCopiedBack() {
		MemoryReplacementManager manager = new MemoryReplacementManager(null, null,
				(length, atomic) -> new Bytes(length, atomic));

		PackedCollection a = pack(1.0, 2.0);
		PackedCollection b = pack(3.0, 4.0);

		try {
			manager.processArguments(new Object[] { a, b });
			Assert.assertEquals(2, manager.getPrepareOperations().size());
			Assert.assertEquals(2, manager.getPostprocessOperations().size());
		} finally {
			manager.releaseTemporaries();
			a.destroy();
			b.destroy();
		}
	}

	/**
	 * The instructions compiled for an operation that doubles an input held in native memory into a
	 * destination also held in native memory record exactly one of its arguments as written, and
	 * every dispatch reads the input as the host last left it and leaves the doubled values in the
	 * destination, with the input unchanged.
	 */
	@Test(timeout = 120000)
	public void stagedDestinationReceivesResultsAndStagedInputIsUnchanged() {
		try (PackedCollection input = nativeCollection(); PackedCollection destination = nativeCollection()) {
			Runnable doubled = a(p(destination), cp(input).multiply(2.0)).get();
			Assert.assertTrue("the assignment compiles to one operation",
					doubled instanceof AcceleratedComputationOperation);

			for (int d = 1; d <= DISPATCHES; d++) {
				try (PackedCollection values = integers(0, LENGTH).add(1.0).multiply(d).evaluate()) {
					input.setFrom(0, values);
				}

				doubled.run();

				for (int i = 0; i < LENGTH; i++) {
					Assert.assertEquals("input " + i + " after dispatch " + d, d * (i + 1.0), input.toDouble(i), 0.0);
					Assert.assertEquals("destination " + i + " after dispatch " + d,
							2.0 * d * (i + 1.0), destination.toDouble(i), 0.0);
				}
			}

			AcceleratedComputationOperation<?> operation = (AcceleratedComputationOperation<?>) doubled;
			ComputableInstructionSetManager<?> instructions = operation.getInstructionSetManager();
			Assert.assertTrue("the kernel reads at least the input besides its destination",
					operation.getArgsCount() >= 2);
			Assert.assertEquals("only the destination is written", 1,
					IntStream.range(0, operation.getArgsCount()).filter(instructions::isArgumentWritten).count());
		}
	}

	/**
	 * Returns a collection of {@link #LENGTH} elements allocated in native memory, as a decoded audio
	 * file is loaded, so that a kernel on a device provider stages it.
	 *
	 * @return the native collection
	 */
	private PackedCollection nativeCollection() {
		MemoryProvider<? extends Memory> provider = Hardware.getLocalHardware().getNativeBufferMemoryProvider();
		return new PackedCollection(shape(LENGTH), 0, Bytes.of(provider.allocate(LENGTH), LENGTH), 0);
	}
}
