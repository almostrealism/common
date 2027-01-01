/*
 * Copyright 2026 Michael Murray
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.almostrealism.hardware.test;

import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.relation.Evaluable;
import org.almostrealism.hardware.MemoryBank;
import org.almostrealism.hardware.computations.HardwareEvaluable;
import org.almostrealism.hardware.mem.Bytes;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests which destinations a {@link HardwareEvaluable} refuses, and that
 * {@link HardwareEvaluable#withDestination(MemoryBank)} and
 * {@link HardwareEvaluable#acceptsDestination(Object, Object...)} agree on them, and that an
 * evaluable bound to a destination releases the kernel it was bound to.
 *
 * <p>Unlike most tests in this project, this one does not extend {@code TestSuiteBase}: that class
 * lives in the engine layer, which sits above this module.</p>
 */
public class HardwareEvaluableDestinationTest {
	/** The kernel of every evaluable under test, which accepts any destination it is offered. */
	private static final Evaluable<MemoryBank> KERNEL = new Evaluable<>() {
		@Override
		public MemoryBank evaluate(Object... args) { return null; }

		@Override
		public boolean acceptsDestination(Object destination, Object... args) { return true; }

		@Override
		public String toString() { return "test kernel"; }
	};

	/** Returns a new evaluable of {@link #KERNEL}. */
	private static HardwareEvaluable<MemoryBank> evaluable() {
		return new HardwareEvaluable<>(() -> KERNEL, null, null, false);
	}

	/** Asserts that binding {@code destination} is refused with exactly {@code message}. */
	private static void assertRefused(String message, HardwareEvaluable<MemoryBank> evaluable,
									  MemoryBank destination) {
		IllegalArgumentException refusal = Assert.assertThrows(IllegalArgumentException.class,
				() -> evaluable.into(destination));
		Assert.assertEquals(message, refusal.getMessage());
		Assert.assertFalse(evaluable.acceptsDestination(destination));
	}

	/** No destination is refused by name, whether or not a destination processor is set. */
	@Test(timeout = 10000)
	public void refusesNullDestination() {
		String message = "There is no destination to hold the result of test kernel";
		assertRefused(message, evaluable(), null);

		HardwareEvaluable<MemoryBank> processed = evaluable();
		processed.setDestinationProcessor(destination -> destination);
		assertRefused(message, processed, null);
	}

	/** A destination the processor has no view of is refused with its length in the message. */
	@Test(timeout = 10000)
	public void refusesDestinationWithoutView() {
		HardwareEvaluable<MemoryBank> evaluable = evaluable();
		evaluable.setDestinationProcessor(destination -> null);

		Bytes destination = new Bytes(3);
		assertRefused("A destination " + destination + " of 3 values cannot hold the result of test kernel",
				evaluable, destination);
	}

	/** A destination the processor has a view of is accepted and bound. */
	@Test(timeout = 10000)
	public void bindsDestinationWithView() {
		HardwareEvaluable<MemoryBank> evaluable = evaluable();
		evaluable.setDestinationProcessor(destination -> destination);

		Bytes destination = new Bytes(3);
		Assert.assertTrue(evaluable.acceptsDestination(destination));
		Assert.assertNotNull(evaluable.withDestination(destination));
	}

	/**
	 * Destroying an evaluable bound to a destination destroys the kernel it was bound to, although
	 * the bound evaluable never ran, whether it wraps the kernel to process its result, to issue it
	 * on an executor, or not at all.
	 */
	@Test(timeout = 10000)
	public void destroyReleasesKernelThatNeverRan() {
		HardwareEvaluable<MemoryBank> plain = new HardwareEvaluable<>(DestroyableKernel::new, null, null, false);
		assertDestroysKernel(plain);

		HardwareEvaluable<MemoryBank> processed = new HardwareEvaluable<>(DestroyableKernel::new, null, null, false);
		processed.setResultProcessor(result -> result);
		assertDestroysKernel(processed);

		assertDestroysKernel(new HardwareEvaluable<>(DestroyableKernel::new, null, null, false, Runnable::run));
	}

	/** Asserts that destroying {@code evaluable} bound to a destination destroys its kernel once. */
	private static void assertDestroysKernel(HardwareEvaluable<MemoryBank> evaluable) {
		DestroyableKernel kernel = (DestroyableKernel) evaluable.getKernel().getValue();
		Evaluable<MemoryBank> bound = evaluable.withDestination(new Bytes(3));
		Assert.assertEquals(0, kernel.destroyed);

		Destroyable.destroy(bound);
		Assert.assertEquals(1, kernel.destroyed);
	}

	/** A kernel that counts how often it is destroyed. */
	private static class DestroyableKernel implements Evaluable<MemoryBank>, Destroyable {
		/** The number of times this kernel has been destroyed. */
		private int destroyed;

		@Override
		public MemoryBank evaluate(Object... args) { return null; }

		@Override
		public void destroy() { destroyed++; }
	}
}
