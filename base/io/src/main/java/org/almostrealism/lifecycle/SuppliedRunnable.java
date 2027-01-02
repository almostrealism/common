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

import java.util.function.Supplier;

/**
 * A {@link Runnable} obtained from a {@link Supplier} the first time it is run, and run on every
 * call after that: the {@link SuppliedValue} of a runnable that is expensive to create (a compiled
 * operation, for example) and should only be created by whoever actually runs it, rather than by
 * whoever merely holds it.
 *
 * <p>The runnable is created at most once even when it is first run on several threads at once.
 * Releasing this ({@link #releaseMemoized()}) releases what the created runnable has memoized,
 * without creating it if it has not been created yet.</p>
 *
 * <p>This memoizes nothing that a run reads, so a release does not wait for a run in progress: it
 * is forwarded to the created runnable, which {@link Memoizing#releaseMemoized()} requires to keep
 * whatever that run is reading until it has finished. Only the runnable can do so, because the
 * work it submitted may still be reading after its {@link Runnable#run()} has returned.</p>
 */
public class SuppliedRunnable extends SuppliedValue<Runnable> implements Runnable, Memoizing {
	/**
	 * Creates a runnable that obtains the runnable it runs from {@code supplier} when first run.
	 *
	 * @param supplier creates the runnable to run
	 */
	public SuppliedRunnable(Supplier<Runnable> supplier) {
		super(supplier);
	}

	/** {@inheritDoc} Creates the value at most once, whichever threads ask for it. */
	@Override
	public synchronized Runnable getValue() {
		return super.getValue();
	}

	/** {@inheritDoc} Never overlaps the creation of the value by another thread. */
	@Override
	public synchronized void clear() { super.clear(); }

	/** {@inheritDoc} Never overlaps the creation of the value by another thread. */
	@Override
	public synchronized void destroy() { super.destroy(); }

	/** Runs the supplied runnable, creating it on the first call. */
	@Override
	public void run() {
		getValue().run();
	}

	/** Releases what the supplied runnable has memoized, if it has been created. */
	@Override
	public synchronized void releaseMemoized() {
		applyAll(Memoizing::releaseMemoized);
	}
}
