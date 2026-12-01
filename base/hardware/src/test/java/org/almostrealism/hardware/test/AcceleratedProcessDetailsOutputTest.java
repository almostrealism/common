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

import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.NoOpMemoryData;
import org.almostrealism.hardware.mem.AcceleratedProcessDetails;
import org.almostrealism.hardware.mem.MemoryReplacementManager;
import org.junit.Assert;
import org.junit.Test;

import java.util.concurrent.Executor;

/**
 * Verifies that {@link AcceleratedProcessDetails} reports the output location it was
 * constructed with, so a caller reading a dispatch's result does not have to look that
 * location up from instructions that may have been replaced since the dispatch was bound.
 *
 * <p>Unlike most tests in this project, this one does not extend {@code TestSuiteBase}:
 * that class lives in the engine layer, which sits above this module.</p>
 */
public class AcceleratedProcessDetailsOutputTest {

	/** Runs each task on the calling thread. */
	private static final Executor DIRECT = Runnable::run;

	/**
	 * Creates process details over {@code args} recording the given output location.
	 */
	private static AcceleratedProcessDetails details(Object[] args, int outputArgIndex, int outputOffset) {
		return new AcceleratedProcessDetails(args, 1, outputArgIndex, outputOffset,
				new MemoryReplacementManager(null, null, null), DIRECT);
	}

	/** The output argument is the one at the recorded index, not simply the first argument. */
	@Test(timeout = 30000)
	public void outputArgumentIsTheRecordedSlot() {
		MemoryData first = new NoOpMemoryData();
		MemoryData second = new NoOpMemoryData();
		MemoryData third = new NoOpMemoryData();

		AcceleratedProcessDetails details = details(new Object[] { first, second, third }, 2, 1024);

		Assert.assertSame(third, details.getOutputArgument());
		Assert.assertEquals(1024, details.getOutputOffset());
	}

	/** An output in the first slot with no offset is reported as such. */
	@Test(timeout = 30000)
	public void outputArgumentAtIndexZero() {
		MemoryData output = new NoOpMemoryData();
		MemoryData input = new NoOpMemoryData();

		AcceleratedProcessDetails details = details(new Object[] { output, input }, 0, 0);

		Assert.assertSame(output, details.getOutputArgument());
		Assert.assertEquals(0, details.getOutputOffset());
	}

	/**
	 * Asserts that {@code details} refuses to report an output argument, failing with an
	 * {@link IllegalStateException} instead of guessing at a slot.
	 */
	private static void assertNoOutputArgument(AcceleratedProcessDetails details) {
		try {
			details.getOutputArgument();
			Assert.fail("A dispatch with no recorded output should not report an output argument");
		} catch (IllegalStateException expected) {
			Assert.assertEquals("The dispatch has no output argument", expected.getMessage());
		}
	}

	/** A dispatch recorded with a negative output index refuses to report an output argument. */
	@Test(timeout = 30000)
	public void negativeIndexHasNoOutputArgument() {
		assertNoOutputArgument(details(new Object[] { new NoOpMemoryData() }, -1, 0));
	}

	/**
	 * The constructor that records no output location reports no output argument and a zero
	 * offset.
	 */
	@Test(timeout = 30000)
	public void constructorWithoutOutputRecordsNone() {
		AcceleratedProcessDetails details = new AcceleratedProcessDetails(
				new Object[] { new NoOpMemoryData() }, 1,
				new MemoryReplacementManager(null, null, null), DIRECT);

		Assert.assertEquals(0, details.getOutputOffset());
		assertNoOutputArgument(details);
	}
}
