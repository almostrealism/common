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

package org.almostrealism.lifecycle;

import io.almostrealism.lifecycle.Memoizing;

import java.util.stream.IntStream;

/**
 * A {@link Runnable} that runs another a fixed number of times each time it is run, for example
 * a compiled step that cannot be compiled together with its repetition into a single kernel.
 *
 * <p>It is {@link Memoizing}, so that a holder of the repetition reaches what the repeated
 * operation has memoized: releasing it releases the operation.</p>
 *
 * @param operation  the operation to repeat
 * @param iterations the number of times to run it on each run
 */
public record RepeatedRunnable(Runnable operation, int iterations) implements Runnable, Memoizing {
	/** Runs the operation {@link #iterations()} times. */
	@Override
	public void run() { IntStream.range(0, iterations).forEach(i -> operation.run()); }

	/** Releases what the repeated operation has memoized. */
	@Override
	public void releaseMemoized() { Memoizing.releaseMemoized(operation); }
}
