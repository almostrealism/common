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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Supplier;

/**
 * Tests for {@link Try#forOperation}: the result of a successful step is returned untouched, an
 * argument or state rejection is rethrown as the same kind of exception attributed to the
 * operation with the original as its cause, and every other exception propagates unchanged.
 *
 * <p>Also tests {@link Try#runAll(Iterable)}, {@link Try#runAll(Iterable, Runnable...)} and
 * {@link Try#runAfterFailure(Throwable, Runnable...)}: every action runs, in order, whatever the
 * earlier ones throw, and the failures are accumulated onto one {@link Throwable} with
 * {@link Throwable#addSuppressed}.</p>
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
	 * {@link Try#runAll(Iterable, Runnable...)} runs the iterable's actions in iteration order and
	 * then the further actions in argument order.
	 */
	@Test(timeout = 10000)
	public void runAllRunsActionsInOrder() {
		List<String> ran = new ArrayList<>();
		Try.runAll(List.<Runnable>of(() -> ran.add("a"), () -> ran.add("b")),
				() -> ran.add("c"), () -> ran.add("d"));
		Assert.assertEquals(List.of("a", "b", "c", "d"), ran);
	}

	/**
	 * Every action runs even after earlier ones fail; the first failure is rethrown and every
	 * later one, including an {@link Error} from the further actions, is suppressed onto it in order.
	 */
	@Test(timeout = 10000)
	public void runAllAccumulatesFailuresAsSuppressed() {
		List<String> ran = new ArrayList<>();
		IllegalStateException first = new IllegalStateException("first");
		IllegalArgumentException second = new IllegalArgumentException("second");
		AssertionError third = new AssertionError("third");

		Throwable thrown = thrownBy(() -> Try.runAll(
				List.<Runnable>of(() -> { ran.add("a"); throw first; }, () -> { ran.add("b"); throw second; }),
				() -> ran.add("c"),
				() -> { ran.add("d"); throw third; }));

		Assert.assertSame(first, thrown);
		Assert.assertArrayEquals(new Throwable[] { second, third }, thrown.getSuppressed());
		Assert.assertEquals(List.of("a", "b", "c", "d"), ran);
	}

	/** An {@link Error} raised first is rethrown as itself, with later failures suppressed onto it. */
	@Test(timeout = 10000)
	public void runAllRethrowsAnErrorRaisedFirst() {
		OutOfMemoryError first = new OutOfMemoryError("first");
		RuntimeException second = new RuntimeException("second");

		Throwable thrown = thrownBy(() -> Try.runAll(List.<Runnable>of(() -> { throw first; }),
				() -> { throw second; }));

		Assert.assertSame(first, thrown);
		Assert.assertArrayEquals(new Throwable[] { second }, thrown.getSuppressed());
	}

	/**
	 * When several actions throw the same instance (as with a preallocated {@link OutOfMemoryError}),
	 * {@link Try#runAll} rethrows it once without suppressing it onto itself, and still runs every action.
	 */
	@Test(timeout = 10000)
	public void runAllIgnoresARepeatedFailureInstance() {
		List<String> ran = new ArrayList<>();
		OutOfMemoryError shared = new OutOfMemoryError("preallocated");
		IllegalStateException other = new IllegalStateException("other");

		Throwable thrown = thrownBy(() -> Try.runAll(List.<Runnable>of(
				() -> { ran.add("a"); throw shared; },
				() -> { ran.add("b"); throw shared; },
				() -> { ran.add("c"); throw other; })));

		Assert.assertSame(shared, thrown);
		Assert.assertArrayEquals(new Throwable[] { other }, thrown.getSuppressed());
		Assert.assertEquals(List.of("a", "b", "c"), ran);
	}

	/** Empty, null, and empty-with-no-further-actions inputs run nothing and throw nothing. */
	@Test(timeout = 10000)
	public void runAllWithNoActionsDoesNothing() {
		Assert.assertNull(thrownBy(() -> Try.runAll(Collections.<Runnable>emptyList())));
		Assert.assertNull(thrownBy(() -> Try.runAll(null)));
		Assert.assertNull(thrownBy(() -> Try.runAll(null, new Runnable[0])));
	}

	/**
	 * {@link Try#runAfterFailure} runs every action in order even when some fail, and returns the
	 * operation's failure with each action failure suppressed onto it in order.
	 */
	@Test(timeout = 10000)
	public void runAfterFailureAccumulatesActionFailures() {
		List<String> ran = new ArrayList<>();
		IllegalStateException failure = new IllegalStateException("operation failed");
		RuntimeException cleanupA = new RuntimeException("a");
		LinkageError cleanupC = new LinkageError("c");

		IllegalStateException returned = Try.runAfterFailure(failure,
				() -> { ran.add("a"); throw cleanupA; },
				() -> ran.add("b"),
				() -> { ran.add("c"); throw cleanupC; });

		Assert.assertSame(failure, returned);
		Assert.assertEquals(List.of("a", "b", "c"), ran);
		Assert.assertEquals(1, returned.getSuppressed().length);
		Assert.assertSame(cleanupA, returned.getSuppressed()[0]);
		Assert.assertArrayEquals(new Throwable[] { cleanupC }, cleanupA.getSuppressed());
	}

	/** An action that rethrows the operation's own failure does not suppress it onto itself. */
	@Test(timeout = 10000)
	public void runAfterFailureIgnoresTheSameFailureInstance() {
		OutOfMemoryError failure = new OutOfMemoryError("preallocated");
		Assert.assertSame(failure, Try.runAfterFailure(failure, () -> { throw failure; }));
		Assert.assertEquals(0, failure.getSuppressed().length);
	}

	/** With no actions, {@link Try#runAfterFailure} returns the failure untouched. */
	@Test(timeout = 10000)
	public void runAfterFailureWithNoActionsReturnsTheFailure() {
		IllegalArgumentException failure = new IllegalArgumentException("operation failed");
		Assert.assertSame(failure, Try.runAfterFailure(failure));
		Assert.assertEquals(0, failure.getSuppressed().length);
	}

	/**
	 * Runs {@code action} and returns what it threw, or {@code null} when it completes.
	 *
	 * @param action the action to run
	 * @return the {@link RuntimeException} or {@link Error} the action threw, or {@code null}
	 */
	private static Throwable thrownBy(Runnable action) {
		try {
			action.run();
			return null;
		} catch (RuntimeException | Error e) {
			return e;
		}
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
