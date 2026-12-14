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

package io.almostrealism.error.test;

import io.almostrealism.error.Try;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.function.Supplier;

/**
 * Tests for {@link Try#forOperation}: the result of a successful step is returned untouched, an
 * argument or state rejection is rethrown as the same kind of exception attributed to the
 * operation with the original as its cause, and every other exception propagates unchanged.
 */
public class TryTest extends TestSuiteBase {

	/** A step that completes returns its own result, including {@code null}, without wrapping. */
	@Test(timeout = 10000)
	public void returnsTheResultOfASuccessfulStep() {
		Assert.assertEquals(Integer.valueOf(42), Try.forOperation("op", () -> 42));
		Assert.assertNull(Try.forOperation("op", () -> null));
	}

	/**
	 * An {@link IllegalArgumentException} is rethrown as an {@link IllegalArgumentException} whose
	 * message is the operation followed by the original message, and whose cause is the original.
	 */
	@Test(timeout = 10000)
	public void attributesAnArgumentRejection() {
		IllegalArgumentException original = new IllegalArgumentException("axis 3 is out of range");
		IllegalArgumentException thrown = expect(IllegalArgumentException.class,
				() -> Try.forOperation("prepend()", () -> { throw original; }));
		Assert.assertEquals(IllegalArgumentException.class, thrown.getClass());
		Assert.assertEquals("prepend() axis 3 is out of range", thrown.getMessage());
		Assert.assertSame(original, thrown.getCause());
	}

	/**
	 * An {@link IllegalStateException} is rethrown as an {@link IllegalStateException}, not
	 * converted to an argument rejection, with the operation prefixed and the original as cause.
	 */
	@Test(timeout = 10000)
	public void attributesAStateRejection() {
		IllegalStateException original = new IllegalStateException("not yet compiled");
		IllegalStateException thrown = expect(IllegalStateException.class,
				() -> Try.forOperation("concat_input()", () -> { throw original; }));
		Assert.assertEquals(IllegalStateException.class, thrown.getClass());
		Assert.assertEquals("concat_input() not yet compiled", thrown.getMessage());
		Assert.assertSame(original, thrown.getCause());
	}

	/** A rejection that carries no message is attributed with the operation name alone. */
	@Test(timeout = 10000)
	public void attributesARejectionWithoutAMessage() {
		IllegalArgumentException argument = expect(IllegalArgumentException.class,
				() -> Try.forOperation("op", () -> { throw new IllegalArgumentException(); }));
		Assert.assertEquals("op", argument.getMessage());

		IllegalStateException state = expect(IllegalStateException.class,
				() -> Try.forOperation("op", () -> { throw new IllegalStateException(); }));
		Assert.assertEquals("op", state.getMessage());
	}

	/**
	 * A subclass of {@link IllegalArgumentException} is attributed as an
	 * {@link IllegalArgumentException}, keeping the subclass instance as the cause.
	 */
	@Test(timeout = 10000)
	public void attributesASubclassOfAnArgumentRejection() {
		NumberFormatException original = new NumberFormatException("not a number");
		IllegalArgumentException thrown = expect(IllegalArgumentException.class,
				() -> Try.forOperation("parse()", () -> { throw original; }));
		Assert.assertEquals("parse() not a number", thrown.getMessage());
		Assert.assertSame(original, thrown.getCause());
	}

	/** Any exception other than an argument or state rejection propagates as the same instance. */
	@Test(timeout = 10000)
	public void propagatesOtherExceptionsUnchanged() {
		UnsupportedOperationException unsupported = new UnsupportedOperationException("no");
		Assert.assertSame(unsupported, expect(UnsupportedOperationException.class,
				() -> Try.forOperation("op", () -> { throw unsupported; })));

		NullPointerException npe = new NullPointerException("missing");
		Assert.assertSame(npe, expect(NullPointerException.class,
				() -> Try.forOperation("op", () -> { throw npe; })));
	}

	/**
	 * Runs {@code step}, fails if it completes or throws anything other than {@code type}, and
	 * returns what it threw.
	 *
	 * @param type the exception type the step must throw
	 * @param step the step to run
	 * @param <E>  the expected exception type
	 * @param <T>  the step's result type
	 * @return the exception the step threw
	 */
	private static <E extends RuntimeException, T> E expect(Class<E> type, Supplier<T> step) {
		T result;
		try {
			result = step.get();
		} catch (RuntimeException e) {
			Assert.assertTrue("expected " + type.getSimpleName() + " but got " + e, type.isInstance(e));
			return type.cast(e);
		}

		Assert.fail("expected " + type.getSimpleName() + " but the step completed with " + result);
		return null;
	}
}
