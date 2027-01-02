/*
 * Copyright 2026 Michael Murray
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.almostrealism.hardware.mem;

import io.almostrealism.collect.Shape;
import io.almostrealism.compute.Isolated;
import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessCollection;
import io.almostrealism.relation.Computable;
import io.almostrealism.relation.Provider;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.hardware.computations.Assignment;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * A list of {@link MemoryData} regions touched by an operation, with overlap
 * semantics: two regions overlap when they refer to the same underlying
 * {@link io.almostrealism.code.Memory} and their absolute offset ranges intersect.
 *
 * <p>Region lists support dependency analysis between the members of a composite
 * operation. The two extraction forms reflect <em>when</em> memory is touched
 * relative to a member's own execution:</p>
 * <ul>
 *   <li>{@link #writes(Supplier)} — the regions a member writes when it runs,
 *       for members whose destinations are statically resolvable (an
 *       {@link Assignment} with a provider destination; a destination supplied by
 *       an opaque function cannot be resolved without running it, so such a
 *       member is not treated as a writer).</li>
 *   <li>{@link #dependentReads(Supplier)} — the regions read by a member's
 *       {@link Isolated} subtrees, which are evaluated during argument
 *       preparation, <em>before</em> the member's own kernel executes; a read of
 *       a region an earlier member wrote is the dependency that forces a
 *       subdivision.</li>
 * </ul>
 *
 * <p>Only providers are resolved during extraction (via the
 * {@link Computable#provider(Object)} flag and {@link Provider#get()}); nothing is
 * compiled or executed.</p>
 *
 * @see OperationList#subdivide()
 */
public class MemoryRegionList {
	/** The memory regions in this list. */
	private final List<MemoryData> regions;

	/** Whether no node walked to build this list may touch memory the walk could not find. */
	private boolean complete;

	/**
	 * Creates an empty region list.
	 */
	public MemoryRegionList() {
		this.regions = new ArrayList<>();
		this.complete = true;
	}

	/**
	 * Adds all of the given list's regions to this list, which is then
	 * {@link #isComplete() incomplete} if the given list is.
	 *
	 * @param other the regions to include
	 */
	public void include(MemoryRegionList other) {
		regions.addAll(other.regions);
		complete &= other.complete;
	}

	/**
	 * Removes all regions from this list, which is then complete again.
	 */
	public void clear() {
		regions.clear();
		complete = true;
	}

	/**
	 * Returns whether the walk of the process tree that built this list exposed all the memory
	 * the tree touches. It did not when the operation walked is not a {@link Process}, or a node
	 * of its tree reports {@link Process#getDestinations() destinations} that are not
	 * {@link ProcessCollection#isComplete() complete} (a
	 * copy between raw suppliers, whose operands are
	 * {@link org.almostrealism.hardware.DynamicProducerForMemoryData}, for example, or a producer that closes over a
	 * collection) or has a missing child: such a node may read or write memory that is not in
	 * this list. A provider of
	 * {@link MemoryData} is not descended into, so it is exposed by its own region.
	 *
	 * <p>Only the walks of {@link #touches(Supplier)}, {@link #reads(Supplier)},
	 * {@link #destinations(Supplier)} and {@link #providers(Process)} record this; a list
	 * built otherwise is reported complete.</p>
	 *
	 * @return true when no node walked may touch memory missing from this list
	 */
	public boolean isComplete() {
		return complete;
	}

	/**
	 * Returns whether this region list is empty.
	 *
	 * @return true when no regions are present
	 */
	public boolean isEmpty() {
		return regions.isEmpty();
	}

	/**
	 * Returns whether any region of this list overlaps any region of the given
	 * list — the same {@link io.almostrealism.code.Memory} with intersecting
	 * absolute offset ranges.
	 *
	 * @param other the region list to compare against
	 * @return true when an overlapping pair of regions exists
	 */
	public boolean overlaps(MemoryRegionList other) {
		return other.regions.stream().anyMatch(this::overlaps);
	}

	/**
	 * Returns whether any region of this list {@link MemoryData#overlaps(MemoryData) overlaps}
	 * the given memory.
	 *
	 * @param memory the memory to compare against
	 * @return true when a region of this list overlaps it
	 */
	public boolean overlaps(MemoryData memory) {
		return regions.stream().anyMatch(memory::overlaps);
	}

	/**
	 * Returns whether the operation whose walk built this list may touch the given memory. It may
	 * unless the walks prove otherwise: both lists are {@link #isComplete() complete}, the given
	 * list names at least one region, and no pair of regions {@link #overlaps(MemoryRegionList)
	 * overlaps}. An analysis that is only correct when the memory is not touched asks this, since
	 * {@link #overlaps(MemoryRegionList)} answers false for memory a walk could not find.
	 *
	 * <p>A complete list that names regions is answered region by region, by
	 * {@link #mayTouch(MemoryData)}, so both forms give one answer for the same memory.</p>
	 *
	 * @param memory the regions of the memory in question
	 * @return false only if the operation is known not to touch the memory
	 */
	public boolean mayTouch(MemoryRegionList memory) {
		return !memory.isComplete() || memory.isEmpty() || memory.regions.stream().anyMatch(this::mayTouch);
	}

	/**
	 * Returns whether the operation whose walk built this list may touch the given memory, which
	 * it may unless this list is {@link #isComplete() complete} and none of its regions
	 * {@link #overlaps(MemoryData) overlaps} it.
	 *
	 * @param memory the memory in question
	 * @return false only if the operation is known not to touch the memory
	 */
	public boolean mayTouch(MemoryData memory) {
		return !isComplete() || overlaps(memory);
	}

	/**
	 * Returns the regions of this list, in the order they were added.
	 *
	 * @return an unmodifiable view of the regions
	 */
	public List<MemoryData> getRegions() {
		return Collections.unmodifiableList(regions);
	}

	/**
	 * Returns the {@link MemoryData#getTransientBuffer() transient buffers} the regions of this
	 * list belong to, each once, in the order first found.
	 *
	 * @return the transient buffers, distinct by identity
	 */
	public List<MemoryData> getTransientBuffers() {
		Set<MemoryData> found = Collections.newSetFromMap(new IdentityHashMap<>());
		List<MemoryData> result = new ArrayList<>();

		for (MemoryData region : regions) {
			MemoryData buffer = region.getTransientBuffer();
			if (buffer != null && found.add(buffer)) result.add(buffer);
		}

		return result;
	}

	/**
	 * Returns the memory regions the given operation writes, for operations whose
	 * destinations are statically resolvable ({@link Assignment}s with provider
	 * destinations, recursively including members of nested lists).
	 *
	 * @param op the operation to inspect
	 * @return the regions the operation writes, possibly empty
	 */
	public static MemoryRegionList writes(Supplier<Runnable> op) {
		MemoryRegionList result = new MemoryRegionList();
		appendWrites(op, result);
		return result;
	}

	/**
	 * Returns every provider region in the process tree of the given operation: the
	 * memory it may read or write, whether inline or beneath an {@link Isolated} node.
	 * A node whose value is a provider's {@link MemoryData} contributes that region and
	 * is not descended into; a subtree shared by several paths is visited once.
	 *
	 * <p>An {@link OperationList} is walked through its {@link Process#getChildren() children},
	 * its members; a member that is not a {@link Process} has no visible tree and contributes
	 * nothing, so a caller that needs every region an operation touches must check that the
	 * result {@link #isComplete() is complete}.</p>
	 *
	 * @param op the operation to inspect
	 * @return the regions the operation touches, possibly empty
	 */
	public static MemoryRegionList touches(Supplier<Runnable> op) {
		MemoryRegionList result = new MemoryRegionList();
		if (op instanceof Process) {
			appendTouches((Process<?, ?>) op, Collections.newSetFromMap(new IdentityHashMap<>()), result);
		} else {
			result.complete = false;
		}

		return result;
	}

	/**
	 * Returns the regions the given operation overwrites in full, as it declares them through
	 * {@link Process#getDestinations()}: the provider region beneath each destination, so
	 * that a destination which is a traversal or reshape of a provider still counts. Unlike
	 * {@link #writes(Supplier)}, which {@link OperationList#subdivide()} keeps using, this
	 * covers every operation that declares its destinations, not only an {@link Assignment}
	 * of a provider, including one wrapped by isolation or by a list.
	 *
	 * <p>The result is {@link #isComplete() incomplete} when the operation is not a
	 * {@link Process}, when its own destinations are not complete, or when a walk beneath one
	 * of its destinations meets a node whose destinations are not complete.</p>
	 *
	 * @param op the operation to inspect
	 * @return the regions the operation declares it overwrites, possibly empty
	 */
	public static MemoryRegionList destinations(Supplier<Runnable> op) {
		MemoryRegionList result = new MemoryRegionList();
		if (!(op instanceof Process)) {
			result.complete = false;
			return result;
		}

		ProcessCollection declared = ((Process<?, ?>) op).getDestinations();
		result.complete = declared.isComplete();

		Set<Process<?, ?>> visited = Collections.newSetFromMap(new IdentityHashMap<>());
		for (Process<?, ?> destination : declared) {
			appendTouches(destination, visited, result);
		}

		return result;
	}

	/**
	 * Returns every provider region in the process tree of the given operation other than
	 * those it reaches only through a {@link Process#getDestinations() destination} it
	 * overwrites: the memory whose values the operation may read. A destination's region that
	 * is also reached by another path, such as the value of an assignment reading the memory it
	 * writes, is included. Members of an {@link OperationList} are treated as by
	 * {@link #touches(Supplier)}.
	 *
	 * @param op the operation to inspect
	 * @return the regions the operation may read, possibly empty
	 */
	public static MemoryRegionList reads(Supplier<Runnable> op) {
		MemoryRegionList result = new MemoryRegionList();
		if (op instanceof Process) {
			appendReads((Process<?, ?>) op, Collections.newSetFromMap(new IdentityHashMap<>()), result);
		} else {
			result.complete = false;
		}

		return result;
	}

	/**
	 * Returns every provider region beneath the given process node, as {@link #touches(Supplier)}
	 * finds them in an operation's tree.
	 *
	 * @param node the process node to inspect
	 * @return the regions beneath the node, possibly empty
	 */
	public static MemoryRegionList providers(Process<?, ?> node) {
		MemoryRegionList result = new MemoryRegionList();
		appendTouches(node, Collections.newSetFromMap(new IdentityHashMap<>()), result);
		return result;
	}

	/**
	 * Returns the region whose every value is replaced by writing {@code extent} elements to the
	 * given destination, from its first element on, or an empty list when no region is. A
	 * region is replaced when the destination is the provider of that memory, or a reshape of it,
	 * read with no {@link Shape#getOrdering() ordering}, so that element {@code i} of the
	 * destination is element {@code i} of the memory, and {@code extent} is at least as many
	 * elements as the provider's memory holds. A computed destination, or one whose elements are
	 * chosen by an index, such as a gather, a repeat or a permutation, replaces nothing, since it
	 * can be written in full while the memory is not. A destination whose walk is not
	 * {@link #isComplete() complete} replaces nothing either, since a node beneath it may touch
	 * memory the walk could not find.
	 *
	 * @param destination the process written to
	 * @param extent      the number of elements written, from the first
	 * @return the region replaced in full, or an empty list
	 */
	public static MemoryRegionList overwritten(Process<?, ?> destination, long extent) {
		if (!(destination instanceof Shape) || !(destination instanceof Computable)) {
			return new MemoryRegionList();
		}

		if (!((Computable) destination).isProvider() || ((Shape<?>) destination).getOrdering() != null) {
			return new MemoryRegionList();
		}

		MemoryRegionList result = providers(destination);
		if (!result.isComplete() || result.regions.size() != 1
				|| extent < result.regions.get(0).getMemLength()) {
			result.clear();
		}

		return result;
	}

	/**
	 * Appends every provider region beneath the given process node to the provided list.
	 *
	 * @param node    the process node to inspect
	 * @param visited the nodes already inspected, so that shared subtrees are visited once
	 * @param result  receives the provider regions
	 */
	private static void appendTouches(Process<?, ?> node, Set<Process<?, ?>> visited, MemoryRegionList result) {
		appendProviders(node, visited, false, result);
	}

	/**
	 * Appends every provider region beneath the given process node to the provided list,
	 * except beneath the children that are {@link Process#getDestinations() destinations} of
	 * the node that holds them.
	 *
	 * @param node    the process node to inspect
	 * @param visited the nodes already inspected, so that shared subtrees are visited once
	 * @param result  receives the provider regions
	 */
	private static void appendReads(Process<?, ?> node, Set<Process<?, ?>> visited, MemoryRegionList result) {
		appendProviders(node, visited, true, result);
	}

	/**
	 * Appends every provider region beneath the given process node to the provided list: a
	 * node whose value is a provider's {@link MemoryData} contributes that region and is not
	 * descended into. A node whose {@link Process#getDestinations() destinations} are not
	 * complete, or that holds a missing child, leaves the list {@link #isComplete() incomplete}.
	 *
	 * <p>Each destination a node declares stands for one of its children: a child the node
	 * holds more often than it declares it a destination, such as the value of an assignment
	 * of a process to itself, is still descended into.</p>
	 *
	 * @param node                the process node to inspect
	 * @param visited             the nodes already inspected, so that shared subtrees are visited once
	 * @param excludeDestinations whether to skip the children each node declares as its
	 *                            {@link Process#getDestinations() destinations}
	 * @param result              receives the provider regions
	 */
	private static void appendProviders(Process<?, ?> node, Set<Process<?, ?>> visited,
										boolean excludeDestinations, MemoryRegionList result) {
		if (!visited.add(node)) return;

		MemoryData value = Provider.valueOf(node, MemoryData.class);
		if (value != null) {
			result.regions.add(value);
			return;
		}

		ProcessCollection destinations = node.getDestinations();
		if (!destinations.isComplete()) result.complete = false;

		Collection<? extends Process<?, ?>> children = node.getChildren();
		if (children == null) return;

		Map<Process<?, ?>, Integer> unmatched = new IdentityHashMap<>();
		if (excludeDestinations) {
			for (Process<?, ?> d : destinations) unmatched.merge(d, 1, Integer::sum);
		}

		for (Process<?, ?> child : children) {
			if (child == null) {
				result.complete = false;
				continue;
			}

			Integer remaining = unmatched.get(child);

			if (remaining == null) {
				appendProviders(child, visited, excludeDestinations, result);
			} else if (remaining == 1) {
				unmatched.remove(child);
			} else {
				unmatched.put(child, remaining - 1);
			}
		}
	}

	/**
	 * Returns the memory regions read by the given operation's {@link Isolated}
	 * subtrees — the reads that occur during argument preparation rather than
	 * inside the operation's own kernel, and hence the reads that can depend on a
	 * region an earlier member has written.
	 *
	 * @param op the operation to inspect
	 * @return the regions read ahead of the operation's execution, possibly empty
	 */
	public static MemoryRegionList dependentReads(Supplier<Runnable> op) {
		MemoryRegionList result = new MemoryRegionList();

		if (op instanceof OperationList) {
			for (Supplier<Runnable> member : (OperationList) op) {
				result.include(dependentReads(member));
			}
		} else if (op instanceof Process) {
			collectDependentReads((Process<?, ?>) op, false, result);
		}

		return result;
	}

	/**
	 * Recursively collects the write regions of the given operation into the
	 * provided list.
	 *
	 * @param op     the operation to inspect
	 * @param result receives the regions the operation writes
	 */
	private static void appendWrites(Supplier<Runnable> op, MemoryRegionList result) {
		if (op instanceof OperationList) {
			for (Supplier<Runnable> member : (OperationList) op) {
				appendWrites(member, result);
			}
		} else if (op instanceof Assignment) {
			MemoryData destination = Provider.valueOf(((Assignment<?>) op).getInputs().get(0), MemoryData.class);
			if (destination != null) result.regions.add(destination);
		}
	}

	/**
	 * Recursively collects the provider memory beneath {@link Isolated} nodes of the
	 * given process tree.
	 *
	 * @param node     the process node to inspect
	 * @param hoisted  whether an {@link Isolated} ancestor has already been encountered
	 * @param result   receives the regions read by isolated subtrees
	 */
	private static void collectDependentReads(Process<?, ?> node, boolean hoisted, MemoryRegionList result) {
		boolean isolated = hoisted || node instanceof Isolated;

		if (isolated) {
			MemoryData value = Provider.valueOf(node, MemoryData.class);
			if (value != null) {
				result.regions.add(value);
				return;
			}
		}

		Collection<? extends Process<?, ?>> children = node.getChildren();
		if (children == null) return;

		for (Process<?, ?> child : children) {
			collectDependentReads(child, isolated, result);
		}
	}
}
