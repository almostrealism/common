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

package io.almostrealism.lifecycle;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * Resources that one owner creates and keeps for reuse, which concurrent {@link Reader readers}
 * use, possibly asynchronously, and which the owner may give up at any time: each is destroyed
 * only once no reader that may be using it remains.
 *
 * <p>A resource is <em>live</em> while the owner may still hand it to a later reader. When the
 * owner gives its resources up ({@link #release()}), the live resources are <em>retired</em>: no
 * later reader receives them, but one that already did may still be using them, for example as
 * the argument of an asynchronous kernel that has not finished. A retired resource is therefore
 * destroyed only once no {@link Reader} in progress uses it, so that a release, from whichever
 * thread, never destroys a resource that is still in use.</p>
 *
 * <p>A reader is in progress from {@link #begin} until {@link Reader#end()}. Until it has
 * {@link Reader#bind bound} the resources it uses it may still bind any resource this holds, so no
 * retired resource is destroyed while a reader is choosing; once it has bound them, it keeps only
 * those. A retired resource is destroyed as soon as no reader in progress bound it, however many
 * other readers overlap, so an owner that is never idle does not keep every resource it ever
 * retired.</p>
 *
 * <p>A resource this holds is destroyed by nothing else, so one that has been destroyed while
 * this still holds it means that some other code destroyed what it does not own. When this is
 * given a way to tell ({@link #SharedResources(Predicate)}), {@link #holdsAll} reports that,
 * rather than letting a reader recover by creating the resource again, which would hide the
 * defect.</p>
 *
 * <p>This decides when the owner of a resource may destroy it. It is not a guard on the memory a
 * resource refers to: a provider of native memory that keeps a block alive while a kernel reads
 * it answers a different question.</p>
 *
 * @param <T> the type of the resources
 */
public class SharedResources<T extends Destroyable> {
	/** Whether a resource has been destroyed, or {@code null} when that cannot be told. */
	private final Predicate<? super T> destroyed;

	/** The resources the owner may still hand to a later reader. */
	private final List<T> live = new ArrayList<>();

	/** Resources no later reader receives, waiting for the readers that bound them to end. */
	private final List<T> retired = new ArrayList<>();

	/** For each resource bound by a reader in progress, the number of such readers. */
	private final Map<T, Integer> readers = new IdentityHashMap<>();

	/**
	 * For each resource held, what else was allocated for it, which is destroyed with it. A
	 * resource may be a view of that allocation, and destroying a view does not in general destroy
	 * what it views.
	 */
	private final Map<T, List<Destroyable>> allocations = new IdentityHashMap<>();

	/** The number of readers in progress that have not bound their resources yet. */
	private int unbound;

	/** Creates an empty set of shared resources that cannot tell whether a resource is destroyed. */
	public SharedResources() {
		this(null);
	}

	/**
	 * Creates an empty set of shared resources.
	 *
	 * @param destroyed tells whether a resource has been destroyed, so that {@link #holdsAll} can
	 *                  report a resource some other code destroyed; may be {@code null}
	 */
	public SharedResources(Predicate<? super T> destroyed) {
		this.destroyed = destroyed;
	}

	/**
	 * Records a resource the owner has just created.
	 *
	 * @param resource  the resource, which this now owns
	 * @param allocated what else was allocated to hold the resource, which this now owns too and
	 *                  destroys together with it; the resource may be one of these itself, or a
	 *                  view of one
	 */
	public synchronized void add(T resource, Destroyable... allocated) {
		live.add(resource);
		allocations.put(resource, Stream.of(allocated).filter(a -> a != resource).toList());
	}

	/**
	 * Begins a reader. Until it {@link Reader#bind binds} its resources no resource this holds is
	 * destroyed, including one added after it began, so the reader can check with
	 * {@link #holdsAll} that the resources it is about to bind are still available, and create
	 * them again once if they are not, knowing that what it creates will not be destroyed before
	 * it binds it.
	 *
	 * @return the reader, to be bound and then ended
	 */
	public Reader begin() {
		synchronized (this) {
			unbound++;
		}

		return new Reader();
	}

	/**
	 * Returns whether every one of {@code resources} is still available to bind: held by this,
	 * live or retired. A resource fails this once this has destroyed it; whatever refers to it
	 * is then stale and must be created again.
	 *
	 * @param resources the resources a reader is about to bind
	 * @return true if all of them can be bound
	 * @throws IllegalStateException if a resource this holds has been destroyed by other code
	 */
	public synchronized boolean holdsAll(List<? extends T> resources) {
		for (T resource : resources) {
			if (!holds(resource)) return false;

			if (destroyed != null && destroyed.test(resource)) {
				throw new IllegalStateException("A shared resource was destroyed by code that does not own it");
			}
		}

		return true;
	}

	/**
	 * Retires every live resource, because the owner has given it up, and destroys each retired
	 * resource that no reader in progress uses now; the others are destroyed when the last reader
	 * using them ends.
	 */
	public void release() {
		List<Destroyable> taken;

		synchronized (this) {
			retired.addAll(live);
			live.clear();
			taken = takeUnread();
		}

		Destroyable.destroy(taken);
	}

	/**
	 * Returns whether this holds {@code resource} itself, live or retired, rather than an equal
	 * resource: a resource it holds can still be bound, while one it no longer holds has been,
	 * or is about to be, destroyed by a {@link #release()}.
	 *
	 * @param resource the resource to find
	 * @return true if the same instance has not been destroyed by this
	 */
	public synchronized boolean holds(T resource) {
		return Stream.concat(live.stream(), retired.stream()).anyMatch(r -> r == resource);
	}

	/**
	 * Removes and returns the retired resources no reader in progress uses, each preceded by what
	 * else was allocated for it. Must be called while holding this monitor.
	 *
	 * @return what to destroy, which is empty while a reader has not bound its resources
	 */
	private List<Destroyable> takeUnread() {
		if (unbound > 0 || retired.isEmpty()) return List.of();

		List<Destroyable> taken = new ArrayList<>();
		Iterator<T> resources = retired.iterator();

		while (resources.hasNext()) {
			T resource = resources.next();

			if (!readers.containsKey(resource)) {
				taken.addAll(allocations.getOrDefault(resource, List.of()));
				allocations.remove(resource);
				taken.add(resource);
				resources.remove();
			}
		}

		return taken;
	}

	/**
	 * One user of the {@link SharedResources}, from {@link #begin} until {@link #end}: it first
	 * keeps every resource they hold from being destroyed, then, once {@link #bind bound}, only
	 * the resources it binds.
	 */
	public final class Reader {
		/** The resources this reader bound, or null until it binds them. */
		private List<T> bound;

		/** Whether this reader has ended. */
		private boolean ended;

		/** Creates a reader; see {@link SharedResources#begin()}. */
		private Reader() { }

		/**
		 * Records the resources this reader binds, which must be held by the
		 * {@link SharedResources} (see {@link SharedResources#holdsAll}), so that until it ends
		 * only those are kept for it, and destroys the retired resources nothing else uses.
		 *
		 * @param resources the resources this reader binds
		 * @throws IllegalStateException if this reader has already bound its resources or ended
		 */
		public void bind(List<? extends T> resources) {
			List<Destroyable> taken;

			synchronized (SharedResources.this) {
				if (bound != null || ended) {
					throw new IllegalStateException("The reader has already bound its resources");
				}

				bound = List.copyOf(resources);
				bound.forEach(resource -> readers.merge(resource, 1, Integer::sum));
				unbound--;
				taken = takeUnread();
			}

			Destroyable.destroy(taken);
		}

		/**
		 * Ends this reader, destroying each retired resource no other reader in progress uses.
		 * Ending it again does nothing.
		 */
		public void end() {
			List<Destroyable> taken;

			synchronized (SharedResources.this) {
				if (ended) return;
				ended = true;

				if (bound == null) {
					unbound--;
				} else {
					bound.forEach(resource -> readers.computeIfPresent(resource,
							(r, count) -> count > 1 ? count - 1 : null));
				}

				taken = takeUnread();
			}

			Destroyable.destroy(taken);
		}
	}
}
