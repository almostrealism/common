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

package io.almostrealism.compute;

import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;

/**
 * An unmodifiable collection of {@link Process}es that also records whether it is
 * {@link #isComplete() complete}: whether the process that returned it touches no memory,
 * beyond that of its {@link Process#getChildren() children} and the result it allocates
 * itself, which a walk of its process tree cannot find.
 *
 * <p>This is the type of {@link Process#getDestinations()}. The processes it holds are the
 * destinations a process overwrites in full. When the collection is incomplete, the process
 * that returned it may read or write memory that neither these processes nor any walk of its
 * {@link Process#getChildren() children} can find, so an analysis that must account for every
 * region an operation touches treats that process as opaque.</p>
 *
 * <p>Completeness describes only the process that returned the collection, not its subtree:
 * a list whose own destinations are complete may hold a member whose destinations are not.
 * An analysis of a whole tree checks the destinations of every node it walks.</p>
 *
 * @see Process#getDestinations()
 */
public class ProcessCollection extends AbstractCollection<Process<?, ?>> {
	/** The complete collection with no processes. */
	private static final ProcessCollection EMPTY_COMPLETE = new ProcessCollection(Collections.emptyList(), true);

	/** The incomplete collection with no processes. */
	private static final ProcessCollection EMPTY_INCOMPLETE = new ProcessCollection(Collections.emptyList(), false);

	/** The processes of this collection. */
	private final List<Process<?, ?>> processes;

	/** Whether the process that returned this collection touches no memory its tree walk cannot find. */
	private final boolean complete;

	/**
	 * Creates a collection of the given processes.
	 *
	 * @param processes the processes of the collection
	 * @param complete  whether the collection is {@link #isComplete() complete}
	 */
	public ProcessCollection(Collection<? extends Process<?, ?>> processes, boolean complete) {
		this.processes = Collections.unmodifiableList(new ArrayList<>(processes));
		this.complete = complete;
	}

	/**
	 * Returns whether the process that returned this collection touches no memory, beyond that
	 * of its {@link Process#getChildren() children} and the result it allocates itself, which a
	 * walk of its process tree cannot find. This is a property of that process alone: whether
	 * its children are complete is reported by their own destinations.
	 *
	 * @return true when the process itself touches no memory hidden from a walk of its tree
	 */
	public boolean isComplete() { return complete; }

	@Override
	public Iterator<Process<?, ?>> iterator() { return processes.iterator(); }

	@Override
	public int size() { return processes.size(); }

	/**
	 * Returns a collection with no processes.
	 *
	 * @param complete whether the collection is {@link #isComplete() complete}
	 * @return the empty collection
	 */
	public static ProcessCollection empty(boolean complete) {
		return complete ? EMPTY_COMPLETE : EMPTY_INCOMPLETE;
	}

	/**
	 * Returns a complete collection of the given processes.
	 *
	 * @param processes the processes of the collection
	 * @return the complete collection
	 */
	public static ProcessCollection complete(Collection<? extends Process<?, ?>> processes) {
		return new ProcessCollection(processes, true);
	}
}
