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

package org.almostrealism.hardware.computations;

import io.almostrealism.lifecycle.Memoizing;
import org.almostrealism.hardware.mem.Bytes;

/**
 * Runs another {@link Runnable} once every {@code period} runs, counting them in memory that
 * persists between runs and that a compiled operation can share. This is the host counterpart of
 * {@link Periodic}, for an operation that cannot be compiled into one kernel with its counter.
 *
 * <p>It is {@link Memoizing}, and releasing it releases what that operation has memoized. The
 * counter is state rather than a memoized result, and is left alone.</p>
 *
 * @param operation the operation to run periodically
 * @param period    the number of runs of this for each run of the operation
 * @param counter   the persistent count of runs since the operation was last run
 */
public record PeriodicRunnable(Runnable operation, int period, Bytes counter) implements Runnable, Memoizing {
	@Override
	public void run() { Periodic.step(operation, period, counter); }

	@Override
	public void releaseMemoized() { Memoizing.releaseMemoized(operation); }
}
