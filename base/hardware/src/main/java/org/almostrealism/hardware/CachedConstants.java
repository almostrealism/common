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

import io.almostrealism.lifecycle.Destroyable;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * The values of constant arguments that a {@link ProcessDetailsFactory} evaluated for its
 * {@link ProcessDetailsFactory#enableConstantCache constant cache}, and so owns, together with
 * the invocations of the operation that are reading them.
 *
 * <p>Each value was evaluated by the factory, into a destination the factory created for it
 * when its evaluable provides one, so nothing else destroys it, and is read by the kernel of
 * every invocation that binds it. A value is <em>live</em> while
 * the factory's prepared snapshot can still carry it over to a later invocation. When the
 * factory supersedes its snapshot ({@link #release()}), the live values are <em>retired</em>:
 * no later invocation binds them, but one that already did may still be running, possibly as
 * an asynchronous kernel that has not finished. A retired value is therefore destroyed only once
 * no {@link Invocation} in flight reads it, so that a release, from whichever thread, never
 * destroys memory a kernel is reading.</p>
 *
 * <p>An invocation is in flight from {@link #begin} until {@link Invocation#end()}, which the
 * factory arranges to happen when the invocation's completion settles, when its dispatch will
 * never be issued, or when its construction fails. Until it has {@link Invocation#bind bound}
 * its values it may still bind any value this holds, so no retired value is destroyed while an
 * invocation is choosing what to bind; once it has bound them, it keeps only those. A retired
 * value is destroyed as soon as no invocation in flight bound it, however many other
 * invocations of the operation overlap, so an operation that is never idle does not keep
 * every value it ever retired.</p>
 *
 * <p>This decides when the owner of a value may destroy it. {@link org.almostrealism.hardware.mem.KernelMemoryGuard}
 * answers a different question: when a memory provider may release a native block that has
 * already been given up, by a destroy or by garbage collection. It protects only memory that
 * resolves to a native block, and it keeps that block rather than the {@link MemoryData} the
 * invocation has bound, which a destroy empties at once and which the kernel's arguments are
 * still prepared from.</p>
 */
public class CachedConstants {
	/** The values the factory's prepared snapshot may still carry over. */
	private final List<MemoryData> live = new ArrayList<>();

	/** Values no later invocation binds, waiting for the invocations that bound them to finish. */
	private final List<MemoryData> retired = new ArrayList<>();

	/** For each value bound by an invocation in flight, the number of such invocations. */
	private final Map<MemoryData, Integer> readers = new IdentityHashMap<>();

	/**
	 * For each value held, the memory allocated for it other than the value itself. A value may be
	 * a view of that memory, and destroying a view does not in general destroy what it views.
	 */
	private final Map<MemoryData, List<MemoryData>> allocations = new IdentityHashMap<>();

	/** The number of invocations in flight that have not bound their values yet. */
	private int unbound;

	/**
	 * Records a value the factory has just evaluated for a constant argument.
	 *
	 * @param value     the value, which this now owns
	 * @param allocated the memory allocated to hold the value, which this now owns too and
	 *                  destroys together with it; the value may be that memory itself, or a view
	 *                  of it such as a repeat
	 */
	public synchronized void add(MemoryData value, MemoryData... allocated) {
		live.add(value);
		allocations.put(value, Stream.of(allocated).filter(memory -> memory != value).toList());
	}

	/**
	 * Begins an invocation that will read constant values of the factory. Until it
	 * {@link Invocation#bind binds} its values no value this holds is destroyed, including a
	 * value added after it began, so the invocation can check with {@link #holdsAll} that the
	 * values it is about to bind are still available, and prepare them again once if they are
	 * not, knowing that what it prepares will not be destroyed before it binds it.
	 *
	 * @return the invocation, to be bound and then ended
	 */
	public Invocation begin() {
		synchronized (this) {
			unbound++;
		}

		return new Invocation();
	}

	/**
	 * Returns whether every one of {@code values} is still available to bind: held by this,
	 * live or retired. A value fails this once this has destroyed it; the snapshot it came
	 * from is then stale and must be prepared again.
	 *
	 * <p>A value this still holds is never destroyed by this, and nothing else owns it, so a
	 * held value that is {@link MemoryData#isDestroyed() destroyed} means some other code
	 * destroyed memory it does not own. That is reported rather than recovered from by
	 * evaluating the value again, which would hide the defect.</p>
	 *
	 * @param values the constant values an invocation is about to bind
	 * @return true if all of them can be bound
	 * @throws IllegalStateException if a value this holds has been destroyed by other code
	 */
	public synchronized boolean holdsAll(List<MemoryData> values) {
		for (MemoryData value : values) {
			if (!holds(value)) return false;

			if (value.isDestroyed()) {
				throw new IllegalStateException("A cached constant value was destroyed by code that does not own it");
			}
		}

		return true;
	}

	/**
	 * Retires every live value, because the snapshot that could carry it over has been
	 * superseded, and destroys each retired value that no invocation in flight reads now;
	 * the others are destroyed when the last invocation reading them ends.
	 */
	public void release() {
		List<MemoryData> destroyed;

		synchronized (this) {
			retired.addAll(live);
			live.clear();
			destroyed = takeUnread();
		}

		Destroyable.destroy(destroyed);
	}

	/**
	 * Removes and returns the retired values no invocation in flight reads, each preceded by the
	 * other memory allocated for it. Must be called while holding this monitor.
	 *
	 * @return the values to destroy, which is empty while an invocation has not bound its values
	 */
	private List<MemoryData> takeUnread() {
		if (unbound > 0 || retired.isEmpty()) return List.of();

		List<MemoryData> taken = new ArrayList<>();
		Iterator<MemoryData> values = retired.iterator();

		while (values.hasNext()) {
			MemoryData value = values.next();

			if (!readers.containsKey(value)) {
				taken.addAll(allocations.getOrDefault(value, List.of()));
				allocations.remove(value);
				taken.add(value);
				values.remove();
			}
		}

		return taken;
	}

	/**
	 * Returns whether this holds {@code value} itself, live or retired, rather than an equal
	 * value: a value it holds can still be carried over to a new snapshot, while one it no
	 * longer holds has been, or is about to be, destroyed by a {@link #release()}.
	 *
	 * @param value the value to find
	 * @return true if the same instance has not been destroyed by this
	 */
	public synchronized boolean holds(MemoryData value) {
		return Stream.concat(live.stream(), retired.stream()).anyMatch(v -> v == value);
	}

	/**
	 * One invocation of the operation, from {@link #begin} until {@link #end}: it first reads
	 * every value the {@link CachedConstants} hold, then, once {@link #bind bound}, only the
	 * values it binds.
	 */
	public final class Invocation {
		/** The values this invocation bound, or null until it binds them. */
		private List<MemoryData> bound;

		/** Whether this invocation has ended. */
		private boolean ended;

		/** Creates an invocation; see {@link CachedConstants#begin()}. */
		private Invocation() { }

		/**
		 * Records the constant values this invocation binds, which must be held by the
		 * {@link CachedConstants} (see {@link CachedConstants#holdsAll}), so that until it ends
		 * only those are kept for it, and destroys the retired values nothing else reads.
		 *
		 * @param values the values this invocation binds
		 * @throws IllegalStateException if this invocation has already bound its values or ended
		 */
		public void bind(List<MemoryData> values) {
			List<MemoryData> destroyed;

			synchronized (CachedConstants.this) {
				if (bound != null || ended) {
					throw new IllegalStateException("The invocation has already bound its values");
				}

				bound = List.copyOf(values);
				bound.forEach(value -> readers.merge(value, 1, Integer::sum));
				unbound--;
				destroyed = takeUnread();
			}

			Destroyable.destroy(destroyed);
		}

		/**
		 * Ends this invocation, destroying each retired value no other invocation in flight
		 * reads. Ending it again does nothing.
		 */
		public void end() {
			List<MemoryData> destroyed;

			synchronized (CachedConstants.this) {
				if (ended) return;
				ended = true;

				if (bound == null) {
					unbound--;
				} else {
					bound.forEach(value -> readers.computeIfPresent(value,
							(v, count) -> count > 1 ? count - 1 : null));
				}

				destroyed = takeUnread();
			}

			Destroyable.destroy(destroyed);
		}
	}
}
