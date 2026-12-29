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

package org.almostrealism.util;

import io.almostrealism.lifecycle.Memoizing;
import io.almostrealism.relation.Evaluable;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * A test fixture standing in for a compiled operation: it evaluates through a given
 * {@link Evaluable}, runs as that evaluation, and counts how often what it memoized is released.
 * Tests of wrappers and combinations that must forward {@link Memoizing#releaseMemoized()} to
 * the operations they hold use it to observe that the release arrives, and how many times.
 *
 * <p>A release may be configured to fail after being counted, so that a test can check how a
 * failure of the release is reported alongside, or instead of, the result of an evaluation.</p>
 *
 * @param <T> the type of the value evaluated
 */
public class ReleaseCountingEvaluable<T> implements Evaluable<T>, Runnable, Memoizing {
	/** The evaluation this fixture performs. */
	private final Evaluable<? extends T> evaluation;

	/** The number of releases requested. */
	private final AtomicInteger releases;

	/** The failure every release reports after being counted, or {@code null} if releases succeed. */
	private final RuntimeException releaseFailure;

	/**
	 * Creates a fixture whose releases succeed.
	 *
	 * @param evaluation the evaluation it performs
	 * @param releases   counts the releases requested, which may be shared by several fixtures
	 */
	public ReleaseCountingEvaluable(Evaluable<? extends T> evaluation, AtomicInteger releases) {
		this(evaluation, releases, null);
	}

	/**
	 * Creates a fixture.
	 *
	 * @param evaluation     the evaluation it performs
	 * @param releases       counts the releases requested, which may be shared by several fixtures
	 * @param releaseFailure the failure every release reports after being counted, or {@code null}
	 *                       if releases succeed
	 */
	public ReleaseCountingEvaluable(Evaluable<? extends T> evaluation, AtomicInteger releases,
									RuntimeException releaseFailure) {
		this.evaluation = evaluation;
		this.releases = releases;
		this.releaseFailure = releaseFailure;
	}

	/**
	 * Creates a fixture that evaluates to a fixed value, with a counter of its own.
	 *
	 * @param value the result of every evaluation
	 * @param <T>   the type of the value
	 * @return the fixture
	 */
	public static <T> ReleaseCountingEvaluable<T> returning(T value) {
		return returning(value, new AtomicInteger());
	}

	/**
	 * Creates a fixture that evaluates to a fixed value.
	 *
	 * @param value    the result of every evaluation
	 * @param releases counts the releases requested, which may be shared by several fixtures
	 * @param <T>      the type of the value
	 * @return the fixture
	 */
	public static <T> ReleaseCountingEvaluable<T> returning(T value, AtomicInteger releases) {
		return new ReleaseCountingEvaluable<>(args -> value, releases);
	}

	/**
	 * Returns the counter of the releases requested, which a test may also reset.
	 *
	 * @return the counter
	 */
	public AtomicInteger releases() { return releases; }

	@Override
	public T evaluate(Object... args) { return evaluation.evaluate(args); }

	/** Performs the evaluation, discarding its result. */
	@Override
	public void run() { evaluate(); }

	/**
	 * Counts the release, then reports the configured failure if there is one.
	 *
	 * @throws RuntimeException the configured release failure
	 */
	@Override
	public void releaseMemoized() {
		releases.incrementAndGet();

		if (releaseFailure != null) {
			throw releaseFailure;
		}
	}
}
