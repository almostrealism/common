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
 * The submission of an operation that can only run on the host.
 *
 * <p>Running on the host requires everything ahead of the operation to be complete, so each
 * submission waits for its dependency, runs the operation synchronously and returns {@code null},
 * because nothing remains in flight. {@link Submittable#of(Runnable)} is how callers obtain one,
 * since it submits an operation that is already {@link Submittable} as it is.</p>
 *
 * <p>It is {@link Memoizing}, and releasing it releases what the operation has memoized.</p>
 *
 * @param operation the operation to run
 */
public record HostSubmittable(Runnable operation) implements Submittable, Memoizing {
	@Override
	public Semaphore submit(Semaphore dependsOn) {
		if (dependsOn != null) dependsOn.waitFor();
		operation.run();
		return null;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Only the run of the operation is timed, not the wait for {@code dependsOn}.</p>
	 */
	@Override
	public Semaphore submit(OperationMetadata requester, Semaphore dependsOn,
							OperationTimingListener timing) {
		return new HostSubmittable(() -> timing.recordDuration(requester, operation)).submit(dependsOn);
	}

	@Override
	public void releaseMemoized() { Memoizing.releaseMemoized(operation); }
}
