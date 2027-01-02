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

package org.almostrealism.hardware;

import io.almostrealism.relation.Evaluable;
import org.almostrealism.hardware.mem.Bytes;
import org.junit.Assert;
import org.junit.Test;

/**
 * Verifies what a {@link PreparedArguments} snapshot reports for each kind of argument slot, when
 * it can be reused, and that destroying it releases the constants it owns and nothing else.
 *
 * <p>Unlike most tests in this project, this one does not extend {@code TestSuiteBase}:
 * that class lives in the engine layer, which sits above this module. It is in the package of the
 * class it tests because only a {@link ProcessDetailsFactory} creates snapshots.</p>
 */
public class PreparedArgumentsTest {
	/** The evaluable of every slot that has one; it is never evaluated by a snapshot. */
	private static final Evaluable<Bytes> EVALUABLE = args -> {
		throw new UnsupportedOperationException("A snapshot does not evaluate its arguments");
	};

	/** A buffer whose destruction fails after its memory has been released. */
	private static final class FailingBytes extends Bytes {
		/** Allocates the buffer. */
		FailingBytes() { super(4); }

		/** Releases the memory, then fails. */
		@Override
		public void destroy() {
			super.destroy();
			throw new IllegalStateException("destroy failed");
		}
	}

	/**
	 * Only a slot resolved by evaluating a constant reports one: not the output or a positional
	 * argument (which have a value but no evaluable), not an argument the invocation must evaluate
	 * (which has an evaluable but no value), and not an absent argument (which has neither).
	 */
	@Test(timeout = 30000)
	public void onlyEvaluatedConstantsAreReportedAsConstants() {
		try (Bytes output = new Bytes(4); Bytes positional = new Bytes(4); Bytes constant = new Bytes(4)) {
			PreparedArguments prepared = snapshot(output, positional, constant);

			Assert.assertNull(prepared.getConstant(0));
			Assert.assertNull(prepared.getConstant(1));
			Assert.assertSame(constant, prepared.getConstant(2));
			Assert.assertNull(prepared.getConstant(3));
			Assert.assertNull(prepared.getConstant(4));

			Assert.assertNull(prepared.getEvaluable(1));
			Assert.assertSame(EVALUABLE, prepared.getEvaluable(3));
			Assert.assertEquals(4, prepared.getKernelSize());
		}
	}

	/** Filling in the array of kernel arguments for one invocation does not change the snapshot. */
	@Test(timeout = 30000)
	public void copiedArgumentsDoNotShareTheSnapshot() {
		try (Bytes output = new Bytes(4); Bytes positional = new Bytes(4); Bytes constant = new Bytes(4)) {
			PreparedArguments prepared = snapshot(output, positional, constant);

			MemoryData[] copy = prepared.copyKernelArguments();
			Assert.assertArrayEquals(new MemoryData[] { output, positional, constant, null, null }, copy);

			copy[3] = positional;
			Assert.assertNull(prepared.copyKernelArguments()[3]);
		}
	}

	/** A snapshot is reused only for the same output and argument instances. */
	@Test(timeout = 30000)
	public void matchesByIdentity() {
		try (Bytes output = new Bytes(4); Bytes positional = new Bytes(4); Bytes constant = new Bytes(4)) {
			PreparedArguments prepared = snapshot(output, positional, constant);

			Assert.assertTrue(prepared.matches(output, new Object[] { positional }));
			Assert.assertFalse(prepared.matches(null, new Object[] { positional }));
			Assert.assertFalse(prepared.matches(constant, new Object[] { positional }));
			Assert.assertFalse(prepared.matches(output, new Object[] { constant }));
			Assert.assertFalse(prepared.matches(output, new Object[0]));
		}
	}

	/**
	 * A snapshot whose constant has been released, as by the exit of a heap stage, is not reused
	 * for the invocation it was prepared for, and does not offer the constant to the snapshot
	 * prepared in its place. What it resolved the slot with is still carried over.
	 */
	@Test(timeout = 30000)
	public void releasedConstantIsNotReused() {
		try (Bytes output = new Bytes(4); Bytes positional = new Bytes(4)) {
			Bytes constant = new Bytes(4);
			PreparedArguments prepared = snapshot(output, positional, constant);
			Assert.assertTrue(prepared.matches(output, new Object[] { positional }));

			constant.destroy();

			Assert.assertFalse(prepared.matches(output, new Object[] { positional }));
			Assert.assertNull(prepared.getConstant(2));
			Assert.assertSame(EVALUABLE, prepared.getEvaluable(2));
		}
	}

	/**
	 * Destroying a snapshot releases its constants, and leaves the output and the positional
	 * argument the caller supplied alive. Destroying it again has no further effect.
	 */
	@Test(timeout = 30000)
	public void destroyReleasesOnlyConstants() {
		try (Bytes output = new Bytes(4); Bytes positional = new Bytes(4)) {
			Bytes constant = new Bytes(4);
			PreparedArguments prepared = snapshot(output, positional, constant);

			prepared.destroy();
			prepared.destroy();

			Assert.assertTrue(constant.isDestroyed());
			Assert.assertFalse(output.isDestroyed());
			Assert.assertFalse(positional.isDestroyed());
		}
	}

	/** A constant that fails to be destroyed does not keep the ones after it from being released. */
	@Test(timeout = 30000)
	public void destroyContinuesPastAFailure() {
		Bytes first = new FailingBytes();
		Bytes second = new Bytes(4);
		PreparedArguments prepared = new PreparedArguments(null, null, new Object[0], 1,
				new MemoryData[] { first, second }, new Evaluable[] { EVALUABLE, EVALUABLE });

		IllegalStateException failure = Assert.assertThrows(IllegalStateException.class, prepared::destroy);

		Assert.assertEquals("destroy failed", failure.getMessage());
		Assert.assertTrue(first.isDestroyed());
		Assert.assertTrue(second.isDestroyed());
	}

	/**
	 * Creates a snapshot with one slot of each kind, in order: the output, a positional argument,
	 * a constant, an argument the invocation must evaluate, and an absent argument.
	 *
	 * @param output     the output of the invocation
	 * @param positional the positional argument of the invocation
	 * @param constant   the value of the constant argument
	 * @return the snapshot
	 */
	private PreparedArguments snapshot(Bytes output, Bytes positional, Bytes constant) {
		return new PreparedArguments(null, output, new Object[] { positional }, 4,
				new MemoryData[] { output, positional, constant, null, null },
				new Evaluable[] { null, null, EVALUABLE, EVALUABLE, null });
	}
}
