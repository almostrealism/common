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

import io.almostrealism.error.Try;
import io.almostrealism.lifecycle.Destroyable;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Validates {@link Try#runAll(Iterable)}: every release action runs even when earlier
 * ones fail, and the first failure is rethrown with the later ones attached as suppressed. Also
 * validates {@link Destroyable#runOnce(Runnable)}, which destroys a one-shot operation after it runs,
 * and {@link Try#initialize}, which destroys what it could not complete.
 *
 * <p>Unlike most tests in this project, this one does not extend {@code TestSuiteBase}:
 * that class lives in the engine layer, which sits above this module.</p>
 */
public class DestroyableReleaseAllTest {

	/** Every action runs, in iteration order, when none of them fails. */
	@Test(timeout = 10000)
	public void runsEveryActionInOrder() {
		List<Integer> ran = new ArrayList<>();
		Try.runAll(List.<Runnable>of(() -> ran.add(1), () -> ran.add(2), () -> ran.add(3)));
		Assert.assertEquals(List.of(1, 2, 3), ran);
	}

	/**
	 * Regression: a failing action must not stop the later ones. The first failure is rethrown,
	 * and each later failure is attached to it as suppressed, in order.
	 */
	@Test(timeout = 10000)
	public void failureDoesNotSkipLaterActions() {
		List<Integer> ran = new ArrayList<>();
		IllegalStateException first = new IllegalStateException("first");
		IllegalArgumentException second = new IllegalArgumentException("second");

		try {
			Try.runAll(List.<Runnable>of(
					() -> { ran.add(1); throw first; },
					() -> ran.add(2),
					() -> { ran.add(3); throw second; },
					() -> ran.add(4)));
			Assert.fail("The first failure must propagate");
		} catch (IllegalStateException e) {
			Assert.assertSame(first, e);
			Assert.assertEquals(1, e.getSuppressed().length);
			Assert.assertSame(second, e.getSuppressed()[0]);
		}

		Assert.assertEquals(List.of(1, 2, 3, 4), ran);
	}

	/** A failure raised only by the last action is rethrown with nothing suppressed. */
	@Test(timeout = 10000)
	public void lastActionFailurePropagates() {
		List<Integer> ran = new ArrayList<>();
		RuntimeException last = new RuntimeException("last");

		try {
			Try.runAll(List.<Runnable>of(() -> ran.add(1), () -> { throw last; }));
			Assert.fail("The failure must propagate");
		} catch (RuntimeException e) {
			Assert.assertSame(last, e);
			Assert.assertEquals(0, e.getSuppressed().length);
		}

		Assert.assertEquals(List.of(1), ran);
	}

	/**
	 * The same exception instance thrown by two actions must not be suppressed onto itself,
	 * which {@link Throwable#addSuppressed} rejects with an {@link IllegalArgumentException}.
	 */
	@Test(timeout = 10000)
	public void repeatedExceptionInstanceIsNotSelfSuppressed() {
		RuntimeException shared = new RuntimeException("shared");

		try {
			Try.runAll(List.<Runnable>of(() -> { throw shared; }, () -> { throw shared; }));
			Assert.fail("The failure must propagate");
		} catch (RuntimeException e) {
			Assert.assertSame(shared, e);
			Assert.assertEquals(0, e.getSuppressed().length);
		}
	}

	/**
	 * Regression: an {@link Error} (such as the {@code AssertionError}/{@code OutOfMemoryError} an
	 * arbitrary completion callback may raise) must not skip later actions. The first failure is
	 * rethrown and the later ones are attached as suppressed, exactly as for a {@link RuntimeException}.
	 */
	@Test(timeout = 10000)
	public void errorDoesNotSkipLaterActions() {
		List<Integer> ran = new ArrayList<>();
		AssertionError first = new AssertionError("first");
		RuntimeException second = new RuntimeException("second");

		try {
			Try.runAll(List.<Runnable>of(
					() -> { ran.add(1); throw first; },
					() -> ran.add(2),
					() -> { ran.add(3); throw second; },
					() -> ran.add(4)));
			Assert.fail("The first failure must propagate");
		} catch (AssertionError e) {
			Assert.assertSame(first, e);
			Assert.assertEquals(1, e.getSuppressed().length);
			Assert.assertSame(second, e.getSuppressed()[0]);
		}

		Assert.assertEquals(List.of(1, 2, 3, 4), ran);
	}

	/** A {@link RuntimeException} raised first keeps a later {@link Error} as suppressed. */
	@Test(timeout = 10000)
	public void runtimeExceptionFirstSuppressesLaterError() {
		RuntimeException first = new IllegalStateException("first");
		Error second = new LinkageError("second");

		try {
			Try.runAll(List.<Runnable>of(() -> { throw first; }, () -> { throw second; }));
			Assert.fail("The first failure must propagate");
		} catch (RuntimeException e) {
			Assert.assertSame(first, e);
			Assert.assertEquals(1, e.getSuppressed().length);
			Assert.assertSame(second, e.getSuppressed()[0]);
		}
	}

	/** A one-shot operation that is {@link Destroyable} is run once and then destroyed. */
	@Test(timeout = 10000)
	public void runOnceRunsThenDestroys() {
		List<String> events = new ArrayList<>();
		Destroyable.runOnce(new OneShot(events, null));
		Assert.assertEquals(List.of("run", "destroy"), events);
	}

	/** Regression: a one-shot operation whose run fails is still destroyed, and the failure propagates. */
	@Test(timeout = 10000)
	public void runOnceDestroysWhenRunFails() {
		List<String> events = new ArrayList<>();
		IllegalStateException failure = new IllegalStateException("run failed");

		try {
			Destroyable.runOnce(new OneShot(events, failure));
			Assert.fail("The run failure must propagate");
		} catch (IllegalStateException e) {
			Assert.assertSame(failure, e);
		}

		Assert.assertEquals(List.of("run", "destroy"), events);
	}

	/**
	 * Regression: when both running and destroying a one-shot operation fail, the run failure
	 * is the one rethrown, with the destroy failure attached as suppressed rather than
	 * replacing it.
	 */
	@Test(timeout = 10000)
	public void runOnceKeepsRunFailureWhenDestroyAlsoFails() {
		List<String> events = new ArrayList<>();
		IllegalStateException runFailure = new IllegalStateException("run failed");
		IllegalArgumentException destroyFailure = new IllegalArgumentException("destroy failed");

		try {
			Destroyable.runOnce(new OneShot(events, runFailure, destroyFailure));
			Assert.fail("The run failure must propagate");
		} catch (IllegalStateException e) {
			Assert.assertSame(runFailure, e);
			Assert.assertEquals(1, e.getSuppressed().length);
			Assert.assertSame(destroyFailure, e.getSuppressed()[0]);
		}

		Assert.assertEquals(List.of("run", "destroy"), events);
	}

	/** A one-shot operation that runs successfully but fails to be destroyed reports the destroy failure. */
	@Test(timeout = 10000)
	public void runOnceRethrowsDestroyFailure() {
		List<String> events = new ArrayList<>();
		IllegalArgumentException destroyFailure = new IllegalArgumentException("destroy failed");

		try {
			Destroyable.runOnce(new OneShot(events, null, destroyFailure));
			Assert.fail("The destroy failure must propagate");
		} catch (IllegalArgumentException e) {
			Assert.assertSame(destroyFailure, e);
			Assert.assertEquals(0, e.getSuppressed().length);
		}

		Assert.assertEquals(List.of("run", "destroy"), events);
	}

	/** {@link Try#initialize} returns the object it completed, and leaves it alive. */
	@Test(timeout = 10000)
	public void initializeReturnsTheCompletedTarget() {
		List<String> events = new ArrayList<>();
		OneShot target = new OneShot(events, null);

		Assert.assertSame(target, Try.initialize(target, OneShot::run));
		Assert.assertEquals(List.of("run"), events);
	}

	/**
	 * An object whose initialization fails is destroyed, and the initialization failure is the
	 * one rethrown, with a failure to destroy the object attached as suppressed.
	 */
	@Test(timeout = 10000)
	public void initializeDestroysTheTargetWhenItFails() {
		List<String> events = new ArrayList<>();
		IllegalStateException failure = new IllegalStateException("initialization failed");
		IllegalArgumentException destroyFailure = new IllegalArgumentException("destroy failed");

		try {
			Try.initialize(new OneShot(events, failure, destroyFailure), OneShot::run);
			Assert.fail("The initialization failure must propagate");
		} catch (IllegalStateException e) {
			Assert.assertSame(failure, e);
			Assert.assertArrayEquals(new Throwable[] { destroyFailure }, e.getSuppressed());
		}

		Assert.assertEquals(List.of("run", "destroy"), events);
	}

	/** Every part created is handed, in order, to the placement, and none of them is destroyed. */
	@Test(timeout = 10000)
	public void initializePartsPlacesEveryPart() {
		List<String> events = new ArrayList<>();
		List<OneShot> placed = new ArrayList<>();

		Try.<OneShot>initialize(3, index -> new OneShot(events, null), placed::addAll);

		Assert.assertEquals(3, placed.size());
		Assert.assertEquals(List.of(), events);
	}

	/**
	 * When creating a part fails, every part created before it is destroyed and the creation
	 * failure propagates; the placement never runs.
	 */
	@Test(timeout = 10000)
	public void initializePartsDestroysCreatedPartsWhenCreationFails() {
		List<String> events = new ArrayList<>();
		IllegalStateException failure = new IllegalStateException("creation failed");
		List<OneShot> placed = new ArrayList<>();

		try {
			Try.<OneShot>initialize(3, index -> {
				if (index == 2) throw failure;
				return new OneShot(events, null);
			}, placed::addAll);
			Assert.fail("The creation failure must propagate");
		} catch (IllegalStateException e) {
			Assert.assertSame(failure, e);
		}

		Assert.assertEquals(List.of("destroy", "destroy"), events);
		Assert.assertEquals(List.of(), placed);
	}

	/**
	 * When placing the parts fails, every part is destroyed and the placement failure is the one
	 * rethrown, with a failure to destroy a part attached as suppressed.
	 */
	@Test(timeout = 10000)
	public void initializePartsDestroysEveryPartWhenPlacementFails() {
		List<String> events = new ArrayList<>();
		IllegalStateException failure = new IllegalStateException("placement failed");
		IllegalArgumentException destroyFailure = new IllegalArgumentException("destroy failed");

		try {
			Try.<OneShot>initialize(2, index -> new OneShot(events, null, destroyFailure),
					parts -> { throw failure; });
			Assert.fail("The placement failure must propagate");
		} catch (IllegalStateException e) {
			Assert.assertSame(failure, e);
			Assert.assertArrayEquals(new Throwable[] { destroyFailure, destroyFailure }, e.getSuppressed());
		}

		Assert.assertEquals(List.of("destroy", "destroy"), events);
	}

	/** A one-shot operation that is not {@link Destroyable} is simply run once. */
	@Test(timeout = 10000)
	public void runOnceRunsPlainRunnable() {
		List<String> events = new ArrayList<>();
		Destroyable.runOnce(() -> events.add("run"));
		Assert.assertEquals(List.of("run"), events);
	}

	/**
	 * {@link Try#runAfterFailure} runs every release, in order, and returns the failure
	 * it was given unchanged when none of them fails.
	 */
	@Test(timeout = 10000)
	public void releaseOnFailureRunsEveryReleaseAndReturnsTheFailure() {
		List<Integer> ran = new ArrayList<>();
		OutOfMemoryError failure = new OutOfMemoryError("simulated");

		OutOfMemoryError returned = Try.runAfterFailure(failure, () -> ran.add(1), () -> ran.add(2));

		Assert.assertSame(failure, returned);
		Assert.assertEquals(0, returned.getSuppressed().length);
		Assert.assertEquals(List.of(1, 2), ran);
	}

	/**
	 * A failing release is attached to the operation's failure as suppressed rather than
	 * replacing it, and does not stop the later releases.
	 */
	@Test(timeout = 10000)
	public void releaseOnFailureSuppressesAFailedRelease() {
		List<Integer> ran = new ArrayList<>();
		IllegalStateException failure = new IllegalStateException("operation failed");
		LinkageError cleanup = new LinkageError("release failed");

		IllegalStateException returned = Try.runAfterFailure(failure,
				() -> { ran.add(1); throw cleanup; },
				() -> ran.add(2));

		Assert.assertSame(failure, returned);
		Assert.assertArrayEquals(new Throwable[] { cleanup }, returned.getSuppressed());
		Assert.assertEquals(List.of(1, 2), ran);
	}

	/**
	 * Regression: a release that throws the operation's own failure again, as the JVM does when
	 * it reuses a preallocated {@link OutOfMemoryError}, leaves that failure as it was instead of
	 * failing with the {@link IllegalArgumentException} that self-suppression raises.
	 */
	@Test(timeout = 10000)
	public void releaseOnFailureDoesNotSuppressTheFailureOntoItself() {
		OutOfMemoryError failure = new OutOfMemoryError("simulated");

		OutOfMemoryError returned = Try.runAfterFailure(failure, () -> { throw failure; });

		Assert.assertSame(failure, returned);
		Assert.assertEquals(0, returned.getSuppressed().length);
	}

	/** {@link Try#runAfterFailure} with no releases returns the failure unchanged. */
	@Test(timeout = 10000)
	public void releaseOnFailureWithNoReleasesReturnsTheFailure() {
		RuntimeException failure = new RuntimeException("operation failed");

		Assert.assertSame(failure, Try.runAfterFailure(failure));
		Assert.assertEquals(0, failure.getSuppressed().length);
	}

	/** A {@link Destroyable} operation that records when it is run and destroyed. */
	private static final class OneShot implements Runnable, Destroyable {
		/** Receives "run" and "destroy" as they happen. */
		private final List<String> events;
		/** Thrown by {@link #run()} after it is recorded, or {@code null}. */
		private final RuntimeException failure;
		/** Thrown by {@link #destroy()} after it is recorded, or {@code null}. */
		private final RuntimeException destroyFailure;

		/**
		 * Creates the operation.
		 *
		 * @param events  receives the recorded events
		 * @param failure thrown by {@link #run()}, or {@code null} to succeed
		 */
		private OneShot(List<String> events, RuntimeException failure) {
			this(events, failure, null);
		}

		/**
		 * Creates the operation.
		 *
		 * @param events         receives the recorded events
		 * @param failure        thrown by {@link #run()}, or {@code null} to succeed
		 * @param destroyFailure thrown by {@link #destroy()}, or {@code null} to succeed
		 */
		private OneShot(List<String> events, RuntimeException failure, RuntimeException destroyFailure) {
			this.events = events;
			this.failure = failure;
			this.destroyFailure = destroyFailure;
		}

		@Override
		public void run() {
			events.add("run");
			if (failure != null) throw failure;
		}

		@Override
		public void destroy() {
			events.add("destroy");
			if (destroyFailure != null) throw destroyFailure;
		}
	}

	/**
	 * Regression: destroying a group of objects must not stop at the first one whose destroy
	 * fails. Every {@link Destroyable} element is destroyed, elements that are not
	 * {@link Destroyable} are skipped, and the first failure is rethrown with the later ones
	 * attached to it as suppressed.
	 */
	@Test(timeout = 10000)
	public void destroyingAGroupContinuesPastFailures() {
		List<String> events = new ArrayList<>();
		IllegalStateException first = new IllegalStateException("first");
		IllegalArgumentException second = new IllegalArgumentException("second");

		List<Object> targets = List.of(
				new RecordingDestroyable(events, "a", first),
				"not destroyable",
				new RecordingDestroyable(events, "b", null),
				new RecordingDestroyable(events, "c", second));

		try {
			Destroyable.destroy(targets);
			Assert.fail("The first failure must propagate");
		} catch (IllegalStateException e) {
			Assert.assertSame(first, e);
			Assert.assertEquals(1, e.getSuppressed().length);
			Assert.assertSame(second, e.getSuppressed()[0]);
		}

		Assert.assertEquals(List.of("a", "b", "c"), events);
	}

	/** Destroying a group reports how many of its elements were {@link Destroyable}. */
	@Test(timeout = 10000)
	public void destroyingAGroupCountsDestroyableElements() {
		List<String> events = new ArrayList<>();
		List<Object> targets = List.of(new RecordingDestroyable(events, "a", null), 1,
				new RecordingDestroyable(events, "b", null));

		Assert.assertEquals(2, Destroyable.destroy(targets));
		Assert.assertEquals(List.of("a", "b"), events);
		Assert.assertEquals(0, Destroyable.destroy((Iterable<Object>) null));
	}

	/** A {@link Destroyable} that records its name when destroyed and then optionally fails. */
	private static final class RecordingDestroyable implements Destroyable {
		/** Where the destroy is recorded. */
		private final List<String> events;
		/** The name recorded. */
		private final String name;
		/** The failure to throw after recording, or null. */
		private final RuntimeException failure;

		/**
		 * Creates the fixture.
		 *
		 * @param events  where the destroy is recorded
		 * @param name    the name recorded
		 * @param failure the failure to throw after recording, or null
		 */
		private RecordingDestroyable(List<String> events, String name, RuntimeException failure) {
			this.events = events;
			this.name = name;
			this.failure = failure;
		}

		@Override
		public void destroy() {
			events.add(name);
			if (failure != null) throw failure;
		}
	}

	/** A null or empty iterable is a no-op rather than a failure. */
	@Test(timeout = 10000)
	public void nullAndEmptyAreNoOps() {
		try {
			Try.runAll(null);
			Try.runAll(Collections.<Runnable>emptyList());
		} catch (RuntimeException e) {
			throw new AssertionError("Releasing nothing must not fail", e);
		}
	}
}
