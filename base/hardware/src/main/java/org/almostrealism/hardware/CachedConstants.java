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

package org.almostrealism.hardware;

import org.almostrealism.hardware.mem.Heap;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/**
 * The values of constant arguments that a {@link ProcessDetailsFactory} evaluated for its
 * {@link ProcessDetailsFactory#enableConstantCache constant cache}, and so owns, together with
 * the invocations of the operation that are reading them.
 *
 * <p>Each value was allocated by an evaluation the factory requested without a destination,
 * and is read by the kernel of every invocation that binds it. A value is <em>live</em> while
 * the factory's prepared snapshot can still carry it over to a later invocation. When the
 * factory supersedes its snapshot ({@link #release()}), the live values are <em>retired</em>:
 * no later invocation binds them, but one that already did may still be running, possibly as
 * an asynchronous kernel that has not finished. A retired value is therefore destroyed only once
 * no invocation that {@link #begin began} is still in flight, so that a release, from whichever
 * thread, never destroys memory a kernel is reading.</p>
 *
 * <p>An invocation is in flight from {@link #begin} until the {@link Runnable} it returns is run,
 * which the factory arranges to happen when the invocation's completion settles, when its
 * dispatch will never be issued, or when its construction fails.</p>
 *
 * <p>The window this covers starts when an invocation binds the values, before its arguments
 * are evaluated and its kernel is dispatched. {@link org.almostrealism.hardware.mem.KernelMemoryGuard},
 * through which a memory provider holds back the native release of a block a kernel is
 * using, starts only at the dispatch, and keeps the native block rather than the
 * {@link MemoryData} the invocation has bound, which a destroy empties at once.</p>
 */
public class CachedConstants {
	/** The values the factory's prepared snapshot may still carry over. */
	private final List<MemoryData> live = new ArrayList<>();

	/** Values no later invocation binds, waiting for the invocations in flight to finish. */
	private final List<MemoryData> retired = new ArrayList<>();

	/** The number of invocations that bound values and have not finished. */
	private int invocations;

	/**
	 * Records a value the factory has just evaluated for a constant argument.
	 *
	 * @param value the value, which this now owns
	 */
	public synchronized void add(MemoryData value) {
		live.add(value);
	}

	/**
	 * Begins an invocation that will read constant values of the factory. While it is in
	 * flight no value this holds is destroyed, including a value added after it began, so
	 * the invocation can check with {@link #holdsAll} that the values it is about to bind are
	 * still available, and prepare them again once if they are not, knowing that what it
	 * prepares will not be destroyed before it ends.
	 *
	 * @return the action that ends the invocation, which may be run more than once and acts
	 *         only the first time
	 */
	public Runnable begin() {
		synchronized (this) {
			invocations++;
		}

		AtomicBoolean ended = new AtomicBoolean();
		return () -> {
			if (ended.compareAndSet(false, true)) end();
		};
	}

	/**
	 * Returns whether every one of {@code values} is still available to bind: held by this,
	 * live or retired, and not {@link MemoryData#isDestroyed() destroyed}. A value fails this
	 * once this has destroyed it, or once something else has, such as the exit of a
	 * {@link Heap} stage that was active while it was evaluated; the snapshot it came from is
	 * then stale and must be prepared again.
	 *
	 * @param values the constant values an invocation is about to bind
	 * @return true if all of them can be bound
	 */
	public synchronized boolean holdsAll(List<MemoryData> values) {
		return values.stream().allMatch(value -> holds(value) && !value.isDestroyed());
	}

	/**
	 * Retires every live value, because the snapshot that could carry it over has been
	 * superseded, and destroys the retired values now if no invocation is in flight; otherwise
	 * the last invocation to finish destroys them.
	 */
	public void release() {
		List<MemoryData> destroyed;

		synchronized (this) {
			retired.addAll(live);
			live.clear();
			destroyed = takeRetiredWhenIdle();
		}

		destroyed.forEach(MemoryData::destroy);
	}

	/** Ends an invocation begun by {@link #begin}, destroying the retired values if it was the last. */
	private void end() {
		List<MemoryData> destroyed;

		synchronized (this) {
			invocations--;
			destroyed = takeRetiredWhenIdle();
		}

		destroyed.forEach(MemoryData::destroy);
	}

	/**
	 * Removes and returns the retired values when no invocation is in flight. Must be called
	 * while holding this monitor.
	 *
	 * @return the values to destroy, which is empty while an invocation is in flight
	 */
	private List<MemoryData> takeRetiredWhenIdle() {
		if (invocations > 0 || retired.isEmpty()) return List.of();

		List<MemoryData> taken = new ArrayList<>(retired);
		retired.clear();
		return taken;
	}

	/**
	 * Returns whether this holds {@code value} itself, live or retired, rather than an equal
	 * value. Must be called while holding this monitor.
	 *
	 * @param value the value to find
	 * @return true if the same instance has not been destroyed by this
	 */
	private boolean holds(MemoryData value) {
		return Stream.concat(live.stream(), retired.stream()).anyMatch(v -> v == value);
	}
}
