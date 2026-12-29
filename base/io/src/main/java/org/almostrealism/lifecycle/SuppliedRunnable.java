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
 * A {@link Runnable} obtained from its {@link Supplier} when it is first run, and kept for every
 * later run. This is for an operation that is expensive to create, such as one that must be
 * compiled, and that may be handed to a holder that never runs it.
 *
 * <p>Concurrent first runs create the operation once. They then run it without holding any lock,
 * so whether runs may overlap is up to the operation itself.</p>
 *
 * <p>{@link #releaseMemoized() Releasing} this releases what the operation has memoized, if it
 * has been created. The operation itself is kept; {@link #destroy()} is what ends its use.</p>
 *
 * @see SuppliedValue
 */
public class SuppliedRunnable extends SuppliedValue<Runnable> implements Runnable, Memoizing {
	/**
	 * Creates a runnable that obtains its operation when it is first run.
	 *
	 * @param supplier creates the operation
	 */
	public SuppliedRunnable(Supplier<Runnable> supplier) { super(supplier); }

	/**
	 * {@inheritDoc}
	 *
	 * <p>Concurrent calls create the operation once.</p>
	 */
	@Override
	public synchronized Runnable getValue() { return super.getValue(); }

	/** Runs the operation, creating it first if it has not been created. */
	@Override
	public void run() { getValue().run(); }

	/**
	 * {@inheritDoc}
	 *
	 * <p>Applies to the operation, which is not created for the purpose.</p>
	 */
	@Override
	public synchronized void releaseMemoized() { applyAll(Memoizing::releaseMemoized); }
}
