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

package io.almostrealism.concurrent;

import io.almostrealism.lifecycle.Memoizing;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.profile.OperationTimingListener;
import io.almostrealism.streams.Semaphore;

/**
 * The submission of an operation that can only run on the host, which is how a {@link Runnable}
 * that is not itself {@link Submittable} takes part in a chain of submissions (see
 * {@link Submittable#of(Runnable)}).
 *
 * <p>Running on the host requires everything ahead of the operation to be complete, so a
 * submission waits for its dependency, runs the operation synchronously and returns
 * {@code null}, because nothing remains in flight. Its
 * {@link #submit(OperationMetadata, Semaphore, OperationTimingListener) timed submission} records
 * the run of the operation itself, under the operation's own metadata, and not the wait for the
 * work ahead of it.</p>
 *
 * <p>It is {@link Memoizing}, so that a holder of the submission reaches what the operation has
 * memoized: releasing it releases the operation.</p>
 *
 * @param operation the operation to run on the host
 */
public record HostSubmittable(Runnable operation) implements Submittable, Memoizing {
	/**
	 * Accepts only an operation that cannot submit itself: an operation that is
	 * {@link Submittable} is submitted as it is (see {@link Submittable#of(Runnable)}), and
	 * submitting it through the host would wait for work its own submission orders on the device.
	 *
	 * @throws IllegalArgumentException if {@code operation} is {@link Submittable}
	 */
	public HostSubmittable {
		if (operation instanceof Submittable) {
			throw new IllegalArgumentException("A Submittable operation is submitted itself, not on the host");
		}
	}

	/**
	 * Waits for {@code dependsOn}, then runs the operation.
	 *
	 * @param dependsOn the completion to wait for, or {@code null}
	 * @return {@code null}, since nothing remains in flight
	 */
	@Override
	public Semaphore submit(Semaphore dependsOn) {
		if (dependsOn != null) dependsOn.waitFor();
		operation.run();
		return null;
	}

	/**
	 * Waits for {@code dependsOn}, then runs the operation, recording only the run with
	 * {@code timing}.
	 *
	 * @param requester the metadata of the operation issuing this one, or {@code null}
	 * @param dependsOn the completion to wait for, or {@code null}
	 * @param timing    the listener that records the time taken to run the operation
	 * @return {@code null}, since nothing remains in flight
	 */
	@Override
	public Semaphore submit(OperationMetadata requester, Semaphore dependsOn, OperationTimingListener timing) {
		return new HostSubmittable(() -> timing.recordDuration(requester, operation)).submit(dependsOn);
	}

	/** Releases what the operation has memoized. */
	@Override
	public void releaseMemoized() { Memoizing.releaseMemoized(operation); }
}
