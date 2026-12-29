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
 * Test support that stands in for a compiled operation wherever one is evaluated, run or
 * {@link Memoizing released}: it evaluates to a fixed value and counts how often each happens,
 * so a test can show that a release reaches the operations behind a wrapper or a combination.
 *
 * @param <T> the type of the value
 */
public class ReleaseCountingEvaluable<T> implements Evaluable<T>, Runnable, Memoizing {
	/** The value of every evaluation. */
	private final T value;

	/** The failure every release reports once it has been counted, or {@code null}. */
	private final RuntimeException releaseFailure;

	/** The number of evaluations and runs. */
	private final AtomicInteger evaluations = new AtomicInteger();

	/** The number of releases requested. */
	private final AtomicInteger releases = new AtomicInteger();

	/**
	 * Creates an evaluable whose releases succeed.
	 *
	 * @param value the value of every evaluation, which may be {@code null}
	 */
	public ReleaseCountingEvaluable(T value) { this(value, null); }

	/**
	 * Creates an evaluable whose releases are counted and then fail.
	 *
	 * @param value          the value of every evaluation, which may be {@code null}
	 * @param releaseFailure the failure every release reports, or {@code null} for none
	 */
	public ReleaseCountingEvaluable(T value, RuntimeException releaseFailure) {
		this.value = value;
		this.releaseFailure = releaseFailure;
	}

	@Override
	public T evaluate(Object... args) {
		evaluations.incrementAndGet();
		return value;
	}

	@Override
	public void run() { evaluate(); }

	@Override
	public void releaseMemoized() {
		releases.incrementAndGet();
		if (releaseFailure != null) throw releaseFailure;
	}

	/**
	 * Returns how often this has been evaluated or run.
	 *
	 * @return the number of evaluations since this was created
	 */
	public int getEvaluationCount() { return evaluations.get(); }

	/**
	 * Returns how often this has been released.
	 *
	 * @return the number of releases since this was created or {@link #resetReleaseCount() reset}
	 */
	public int getReleaseCount() { return releases.get(); }

	/** Starts counting releases from zero again. */
	public void resetReleaseCount() { releases.set(0); }
}
