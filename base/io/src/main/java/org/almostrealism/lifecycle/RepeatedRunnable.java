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
 * Runs another {@link Runnable} a fixed number of times, one after the other. It is
 * {@link Memoizing}, and releasing it releases what that operation has memoized.
 *
 * @param operation  the operation to repeat
 * @param iterations the number of times each run repeats it
 */
public record RepeatedRunnable(Runnable operation, int iterations) implements Runnable, Memoizing {
	@Override
	public void run() { IntStream.range(0, iterations).forEach(i -> operation.run()); }

	@Override
	public void releaseMemoized() { Memoizing.releaseMemoized(operation); }
}
