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
 * {@link Destroyable} resources that one owner holds and any number of {@link Reader}s use,
 * possibly on other threads, each of which is destroyed only once the owner has released it and
 * no reader is using it.
 *
 * <p>A resource is <em>live</em> from when it is {@link #add added} until the owner
 * {@link #release() releases} the resources, which <em>retires</em> it: the owner offers it to no
 * later reader, but one that already has it may still be using it. A retired resource is
 * therefore destroyed when the last reader using it ends, or at once if there is none.</p>
 *
 * <p>A reader exists from {@link #begin} until {@link Reader#end()}. Until it has
 * {@link Reader#bind bound} the resources it uses it may still bind any of them, so no retired
 * resource is destroyed while a reader is choosing; once it has bound them, it keeps only those.
 * A retired resource is destroyed as soon as no reader has bound it, however many other readers
 * overlap, so an owner that is never without a reader does not keep everything it ever
 * retired.</p>
 *
 * <p>Resources are identified by reference, never by {@link Object#equals(Object) equality}. All
 * methods may be called from any thread, and no resource is destroyed while the monitor of this
 * object is held.</p>
 *
 * @param <T> the type of the resources
 */
public class SharedResources<T extends Destroyable> {
	/** Tells whether a resource has been destroyed, by whatever code. */
	private final Predicate<? super T> destroyed;

	/** The resources that have not been released. */
	private final List<T> live = new ArrayList<>();

	/** Released resources, waiting for the readers that bound them to end. */
	private final List<T> retired = new ArrayList<>();

	/** For each resource bound by a reader that has not ended, the number of such readers. */
	private final Map<T, Integer> readers = new IdentityHashMap<>();

	/** For each resource that has one, the other resource that is destroyed together with it. */
	private final Map<T, T> backing = new IdentityHashMap<>();

	/** The number of readers that have neither bound their resources nor ended. */
	private int unbound;

	/**
	 * Creates an empty set of shared resources.
	 *
	 * @param destroyed tells whether a resource has been destroyed, so that one destroyed by code
	 *                  that does not own it is reported (see {@link #holdsAll})
	 */
	public SharedResources(Predicate<? super T> destroyed) {
		this.destroyed = destroyed;
	}

	/**
	 * Adds a live resource.
	 *
	 * @param resource the resource, which this now owns
	 */
	public void add(T resource) {
		add(resource, resource);
	}

	/**
	 * Adds a live resource that depends on another one, which is destroyed together with it. This
	 * is for a resource that is a view of another, since destroying a view does not in general
	 * destroy what it views.
	 *
	 * @param resource the resource, which this now owns
	 * @param backing  the resource it depends on, which this now owns too; it may be
	 *                 {@code resource} itself, which then stands alone
	 */
	public synchronized void add(T resource, T backing) {
		live.add(resource);
		if (backing != resource) this.backing.put(resource, backing);
	}

	/**
	 * Begins a reader. Until it {@link Reader#bind binds} the resources it uses nothing this holds
	 * is destroyed, including a resource added after it began. A reader can therefore check with
	 * {@link #holdsAll} that the resources it is about to bind are still available and, if they are
	 * not, have them created again once, knowing that the new ones last until it binds them.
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
	 * live or retired. A resource fails this once this has destroyed it.
	 *
	 * <p>A resource this still holds is never destroyed by this, and nothing else owns it, so one
	 * that is held and yet destroyed means some other code destroyed what it does not own. That is
	 * reported rather than treated as unavailable, which would hide the defect.</p>
	 *
	 * @param resources the resources a reader is about to bind
	 * @return true if all of them can be bound
	 * @throws IllegalStateException if a resource this holds has been destroyed by other code
	 */
	public synchronized boolean holdsAll(List<? extends T> resources) {
		for (T resource : resources) {
			if (!holds(resource)) return false;

			if (destroyed.test(resource)) {
				throw new IllegalStateException("A shared resource was destroyed by code that does not own it");
			}
		}

		return true;
	}

	/**
	 * Returns whether this holds {@code resource} itself, live or retired. One it no longer holds
	 * has been, or is about to be, destroyed because of a {@link #release()}.
	 *
	 * @param resource the resource to find
	 * @return true if the same instance has not been destroyed by this
	 */
	public synchronized boolean holds(T resource) {
		return Stream.concat(live.stream(), retired.stream()).anyMatch(r -> r == resource);
	}

	/**
	 * Retires every live resource and destroys each retired one that no reader is using; the
	 * others are destroyed when the last reader using them ends. More resources may be added
	 * afterwards.
	 */
	public void release() {
		List<T> unread;

		synchronized (this) {
			retired.addAll(live);
			live.clear();
			unread = takeUnread();
		}

		Destroyable.destroy(unread);
	}

	/**
	 * Removes and returns the retired resources no reader is using, each preceded by the resource
	 * it depends on. Must be called while holding this monitor.
	 *
	 * @return the resources to destroy, which is empty while a reader has not bound its resources
	 */
	private List<T> takeUnread() {
		if (unbound > 0 || retired.isEmpty()) return List.of();

		List<T> taken = new ArrayList<>();
		Iterator<T> resources = retired.iterator();

		while (resources.hasNext()) {
			T resource = resources.next();

			if (!readers.containsKey(resource)) {
				T dependency = backing.remove(resource);
				if (dependency != null) taken.add(dependency);
				taken.add(resource);
				resources.remove();
			}
		}

		return taken;
	}

	/**
	 * One use of the {@link SharedResources}, from {@link #begin} until {@link #end}: it first
	 * keeps everything they hold, then, once {@link #bind bound}, only the resources it binds.
	 */
	public final class Reader {
		/** The resources this reader bound, or null until it binds them. */
		private List<T> bound;

		/** Whether this reader has ended. */
		private boolean ended;

		/** Creates a reader; see {@link SharedResources#begin()}. */
		private Reader() { }

		/**
		 * Records the resources this reader uses, which must be held by the
		 * {@link SharedResources} (see {@link SharedResources#holdsAll}), so that until it ends
		 * only those are kept for it, and destroys the retired resources nothing else uses.
		 *
		 * @param resources the resources this reader uses
		 * @throws IllegalStateException if this reader has already bound its resources or ended
		 */
		public void bind(List<? extends T> resources) {
			List<T> unread;

			synchronized (SharedResources.this) {
				if (bound != null || ended) {
					throw new IllegalStateException("The reader has already bound its resources");
				}

				bound = List.copyOf(resources);
				bound.forEach(resource -> readers.merge(resource, 1, Integer::sum));
				unbound--;
				unread = takeUnread();
			}

			Destroyable.destroy(unread);
		}

		/**
		 * Ends this reader, destroying each retired resource no other reader is using. Ending it
		 * again does nothing.
		 */
		public void end() {
			List<T> unread;

			synchronized (SharedResources.this) {
				if (ended) return;
				ended = true;

				if (bound == null) {
					unbound--;
				} else {
					bound.forEach(resource -> readers.computeIfPresent(resource,
							(r, count) -> count > 1 ? count - 1 : null));
				}

				unread = takeUnread();
			}

			Destroyable.destroy(unread);
		}
	}
}
