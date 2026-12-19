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

package org.almostrealism.hardware.test;

import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.hardware.ctx.SubmissionStream;
import org.junit.rules.ExternalResource;

import java.util.concurrent.TimeUnit;

/**
 * A JUnit rule that holds the quiet-commit delay ({@link SubmissionStream#quietCommitMicros})
 * far longer than any test takes, for the duration of each test method of the class that
 * declares it, and restores the previous delay afterwards.
 *
 * <p>The quiet-commit policy commits an open command buffer once no dispatch has been added to
 * it for the delay, 10 ms by default. A test that observes how dispatches are batched &mdash;
 * how many commits a sequence of submissions costs, whether two dispatches share a buffer, or
 * whether a wait finds its buffer still open &mdash; measures a window that a pause of the host
 * between two statements (a garbage collection, a descheduled thread on a loaded runner) can
 * stretch past that delay. The buffer is then committed inside the window and the observation
 * changes with nothing wrong. Holding the delay here leaves every buffer open until the test
 * itself closes it, which is what such a test means to observe. A class whose tests do so
 * declares the rule once rather than each test overriding the delay itself:</p>
 * <pre>{@code
 * @Rule
 * public final QuietCommitPin quietCommit = new QuietCommitPin();
 * }</pre>
 *
 * <p>A test may still make its own override through
 * {@link SubmissionStream#overrideQuietCommit(int)}. The two overrides nest correctly: the
 * rule's override is created before the test's and destroyed after it.</p>
 */
public class QuietCommitPin extends ExternalResource {
	/** The quiet delay held while a test runs, far longer than any test that declares the rule. */
	public static final int PINNED_MICROS = (int) TimeUnit.SECONDS.toMicros(120);

	/** The override in force for the running test, or {@code null} between tests. */
	private Destroyable override;

	/** Lengthens the quiet delay before the test (and its {@code @Before} methods) run. */
	@Override
	protected void before() {
		override = SubmissionStream.overrideQuietCommit(PINNED_MICROS);
	}

	/** Restores the quiet delay that was in effect before the test. */
	@Override
	protected void after() {
		if (override != null) {
			override.destroy();
			override = null;
		}
	}
}
