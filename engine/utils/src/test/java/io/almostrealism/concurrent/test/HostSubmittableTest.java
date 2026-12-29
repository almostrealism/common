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

package io.almostrealism.concurrent.test;

import io.almostrealism.concurrent.HostSubmittable;
import io.almostrealism.concurrent.Submittable;
import io.almostrealism.lifecycle.Memoizing;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.streams.Semaphore;
import org.almostrealism.util.ReleaseCountingEvaluable;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tests {@link HostSubmittable}, the submission of an operation that runs on the host, which
 * {@link Submittable#of(Runnable)} uses for a {@link Runnable} that is not itself submittable.
 */
public class HostSubmittableTest extends TestSuiteBase {

	/**
	 * A plain runnable is submitted as a {@link HostSubmittable}, while a runnable that is already
	 * submittable is submitted as it is.
	 */
	@Test(timeout = 10000)
	public void ofWrapsOnlyPlainRunnables() {
		Runnable plain = () -> { };
		Assert.assertEquals(new HostSubmittable(plain), Submittable.of(plain));

		RunnableSubmission submittable = new RunnableSubmission();
		Assert.assertSame(submittable, Submittable.of(submittable));
	}

	/**
	 * An operation that can submit itself is never submitted through the host, which would
	 * wait for work its own submission orders on the device.
	 */
	@Test(timeout = 10000)
	public void submittableOperationIsRejected() {
		Assert.assertThrows(IllegalArgumentException.class,
				() -> new HostSubmittable(new RunnableSubmission()));
	}

	/** An operation that is both runnable and submittable on its own terms. */
	private static class RunnableSubmission implements Runnable, Submittable {
		@Override
		public void run() { }

		@Override
		public Semaphore submit(Semaphore dependsOn) { return dependsOn; }
	}

	/**
	 * A submission waits for its dependency before running the operation, runs it once, and
	 * returns {@code null} since nothing remains in flight.
	 */
	@Test(timeout = 10000)
	public void submissionWaitsThenRuns() {
		List<String> events = new ArrayList<>();
		Semaphore dependency = () -> events.add("wait");

		Assert.assertNull(new HostSubmittable(() -> events.add("run")).submit(dependency));
		Assert.assertEquals(List.of("wait", "run"), events);

		Assert.assertNull(new HostSubmittable(() -> events.add("run")).submit(null));
		Assert.assertEquals(List.of("wait", "run", "run"), events);
	}

	/**
	 * A timed submission records the run of the operation once, under the requester given, after
	 * waiting for the dependency.
	 */
	@Test(timeout = 10000)
	public void timedSubmissionRecordsTheRun() {
		List<String> events = new ArrayList<>();
		List<OperationMetadata> requesters = new ArrayList<>();
		OperationMetadata requester = new OperationMetadata("requester", "the issuing operation");

		Semaphore result = new HostSubmittable(() -> events.add("run")).submit(requester,
				() -> events.add("wait"),
				(requesterMetadata, operationMetadata, nanos) -> {
					events.add("record");
					requesters.add(requesterMetadata);
				});

		Assert.assertNull(result);
		Assert.assertEquals(List.of("wait", "run", "record"), events);
		Assert.assertEquals(List.of(requester), requesters);
	}

	/** Releasing the submission releases the operation once, and a plain operation is ignored. */
	@Test(timeout = 10000)
	public void releaseReachesTheOperation() {
		ReleaseCountingEvaluable<Object> operation = ReleaseCountingEvaluable.returning(new Object());
		HostSubmittable submittable = new HostSubmittable(operation);

		Memoizing.releaseMemoized(submittable);
		Assert.assertEquals(1, operation.releases().get());

		AtomicInteger runs = new AtomicInteger();
		new HostSubmittable(runs::incrementAndGet).releaseMemoized();
		Assert.assertEquals(0, runs.get());
	}
}
