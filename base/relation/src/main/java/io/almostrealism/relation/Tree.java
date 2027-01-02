/*
 * Copyright 2025 Michael Murray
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

package io.almostrealism.relation;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.ObjIntConsumer;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import java.util.stream.Stream;

/**
 * A hierarchical tree structure for organizing {@link Node}s.
 *
 * <p>{@link Tree} provides a unified interface for traversing and analyzing
 * computation graphs organized as tree structures. It combines the capabilities
 * of {@link Graph}, {@link NodeGroup}, and {@link Parent} into a cohesive
 * tree abstraction.</p>
 *
 * <h2>Core Operations</h2>
 * <ul>
 *   <li>{@link #children()} - Stream all descendants</li>
 *   <li>{@link #all()} - Stream this node and all descendants</li>
 *   <li>{@link #countNodes()} - Count total nodes in the tree</li>
 *   <li>{@link #treeDepth()} - Calculate the depth of the tree</li>
 * </ul>
 *
 * <h2>Traversal</h2>
 * <p>The tree can be traversed using streams. The {@link #children(boolean)}
 * method controls whether the current node is included in the traversal:</p>
 * <pre>{@code
 * // Include this node in traversal
 * tree.children(true).forEach(node -> process(node));
 *
 * // Exclude this node, only traverse descendants
 * tree.children(false).forEach(node -> process(node));
 * }</pre>
 *
 * <h2>Depth Calculation</h2>
 * <p>Tree depth can be calculated with optional filtering:</p>
 * <pre>{@code
 * // Total depth
 * int depth = tree.treeDepth();
 *
 * // Depth considering only certain node types
 * int filteredDepth = tree.treeDepth(node -> node instanceof MyType);
 * }</pre>
 *
 * <h2>Implementors</h2>
 * <p>Any ordered hierarchy of nodes that each own their children is a {@link Tree}: a
 * {@link io.almostrealism.compute.Process} and its child processes, the expression and scope
 * trees of code generation, and the abstract syntax tree of the Producer DSL
 * ({@code org.almostrealism.dsl.PdslNode} in {@code domain/graph}, whose
 * {@link Parent#getChildren() children} are a node's sub-statements and sub-expressions in
 * source order), and the record of what a PDSL build produced
 * ({@code org.almostrealism.dsl.PdslTrace.BlockRecord}, whose children are the block records
 * built within a statement, such as the body of a called layer). Stating such a hierarchy as a
 * {@link Tree} lets the traversals above apply to it unchanged.</p>
 *
 * @param <T> the type of tree nodes (must extend Tree itself)
 *
 * @see Node
 * @see Graph
 * @see Parent
 * @see TreeRef
 *
 * @author Michael Murray
 */
public interface Tree<T extends Tree> extends Graph<T>, NodeGroup<T>, Parent<T>, Node {

	/**
	 * {@inheritDoc}
	 *
	 * <p>For trees, this returns a stream containing this node and all
	 * descendants. This is equivalent to calling {@code children(true)}.</p>
	 *
	 * @return a stream containing this node and all descendants
	 */
	@Override
	default Stream<T> all() {
		return children(true);
	}

	/**
	 * Returns a stream of this node and all descendant nodes.
	 *
	 * <p>Note: Future versions may change this to exclude the current node
	 * by default. Use {@link #all()} explicitly if you need to include
	 * the current node.</p>
	 *
	 * @return a stream containing this node and all descendants
	 */
	@Override
	default Stream<T> children() {
		return children(true);
	}

	/**
	 * Returns a stream of nodes in this tree with optional inclusion of the root.
	 *
	 * <p>The traversal is depth-first, visiting each node's children recursively.</p>
	 *
	 * @param includeThis {@code true} to include this node in the stream
	 * @return a stream of tree nodes
	 */
	default Stream<T> children(boolean includeThis) {
		Stream<T> c = getChildren().stream().flatMap(Tree::children);
		return includeThis ? Stream.concat(Stream.of((T) this), c) : c;
	}

	/**
	 * Creates a {@link TreeRef} wrapper around this tree.
	 *
	 * <p>{@link TreeRef} provides a lightweight reference to a tree that can
	 * be used for safe sharing and lazy evaluation.</p>
	 *
	 * @return a reference wrapper for this tree
	 */
	default TreeRef<T> ref() {
		return new TreeRef<>(this);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Trees do not support arbitrary neighbor relationships.
	 * Use {@link #getChildren()} for tree traversal instead.</p>
	 *
	 * @throws UnsupportedOperationException always
	 */
	@Override
	default Collection<T> neighbors(T node) {
		throw new UnsupportedOperationException();
	}

	/**
	 * Counts the total number of nodes in this tree, including this node.
	 *
	 * <p>Nodes are counted {@link #sumByPosition(ToIntFunction, int) by position}: a node reachable
	 * along several paths is counted once for each, at a cost that is linear in the number of node
	 * objects. The count saturates at {@link Integer#MAX_VALUE}.</p>
	 *
	 * @return the total node count
	 */
	@Override
	default int countNodes() {
		return sumByPosition(node -> 1, Integer.MAX_VALUE);
	}

	/**
	 * Counts the distinct nodes of this tree, including this node, as a set of them would (by
	 * {@link Object#equals(Object)}).
	 *
	 * <p>The result is the size of {@code children().collect(Collectors.toSet())}, but each node
	 * object is visited once, however many paths reach it. A tree that shares sub-trees has
	 * exponentially many paths in its depth, so enumerating its nodes by position, as
	 * {@link #children()} does, is not usable for a heavily shared tree; this traversal is
	 * linear in the number of node objects.</p>
	 *
	 * @return the number of distinct nodes reachable from this node, including this node
	 */
	default int countDistinctNodes() {
		Set<Tree> visited = Collections.newSetFromMap(new IdentityHashMap<>());
		Set<Tree> distinct = new HashSet<>();
		Deque<Tree> pending = new ArrayDeque<>();
		pending.push(this);

		while (!pending.isEmpty()) {
			Tree node = pending.pop();
			if (!visited.add(node)) continue;

			distinct.add(node);
			Collection<? extends Tree> children = node.getChildren();
			if (children != null) children.forEach(pending::push);
		}

		return distinct.size();
	}

	/**
	 * Finds the places in this tree where a node that occurred earlier occurs again. Two trees of
	 * the same structure have equal results exactly when the same places hold the same node, which
	 * {@link #countDistinctNodes()} cannot tell: a node with the children (A, A, B) and one with
	 * the children (A, B, B) have the same number of distinct nodes.
	 *
	 * <p>The places are numbered as {@link #forEachPlace} visits them.</p>
	 *
	 * @param identity the object that stands for a node, equal for two nodes that are the same
	 * @return the number of each place that repeats a node, followed by that of the first place
	 *         that holds the node; empty if no node is repeated
	 */
	default List<Integer> findRepeatedNodes(Function<? super Tree<T>, ?> identity) {
		Map<Object, Integer> first = new HashMap<>();
		List<Integer> repeated = new ArrayList<>();

		forEachPlace((node, place) -> {
			Integer earlier = first.putIfAbsent(identity.apply(node), place);

			if (earlier != null) {
				repeated.add(place);
				repeated.add(earlier);
			}
		});

		return repeated;
	}

	/**
	 * Finds the places in this tree that hold a node the given condition accepts. Among trees of
	 * the same structure, this tells which of its places a node known from elsewhere occupies.
	 *
	 * <p>The places are numbered as {@link #forEachPlace} visits them.</p>
	 *
	 * @param condition accepts the nodes to find
	 * @return the number of each place that holds an accepted node, in ascending order
	 */
	default List<Integer> findPlaces(Predicate<? super Tree<T>> condition) {
		List<Integer> places = new ArrayList<>();
		forEachPlace((node, place) -> {
			if (condition.test(node)) places.add(place);
		});
		return places;
	}

	/**
	 * Visits every place in this tree, which is this node and every child of every distinct node.
	 * The places are numbered in breadth first order from zero, which is this node, and the
	 * children of each node object are visited once, however many paths reach it, so the
	 * traversal is linear in the number of node objects.
	 *
	 * @param visitor receives the node each place holds and the number of the place
	 */
	private void forEachPlace(ObjIntConsumer<Tree<T>> visitor) {
		Set<Tree<T>> visited = Collections.newSetFromMap(new IdentityHashMap<>());
		Deque<Tree<T>> pending = new ArrayDeque<>();
		int place = 0;

		visited.add(this);
		visitor.accept(this, place);
		pending.add(this);

		while (!pending.isEmpty()) {
			Collection<T> children = pending.remove().getChildren();
			if (children == null) continue;

			for (T child : children) {
				Tree<T> node = (Tree<T>) child;
				visitor.accept(node, ++place);
				if (visited.add(node)) pending.add(node);
			}
		}
	}

	/**
	 * Counts the distinct node objects, by identity, reachable from any of the given roots,
	 * including the roots themselves. Unlike {@link #countDistinctNodes()}, which counts nodes
	 * that are {@link Object#equals(Object) equal} once and starts from a single root, this
	 * counts every node object separately, however many roots or parents share it, so it
	 * measures how many objects several trees hold together. A {@code null} root or child is
	 * not counted.
	 *
	 * @param roots the roots to count from
	 * @return the number of distinct node objects reachable from the roots
	 */
	static int countDistinctInstances(Collection<? extends Tree<?>> roots) {
		Set<Tree> seen = Collections.newSetFromMap(new IdentityHashMap<>());
		Deque<Tree> pending = new ArrayDeque<>();
		roots.stream().filter(Objects::nonNull).forEach(pending::push);

		while (!pending.isEmpty()) {
			Tree node = pending.pop();
			if (!seen.add(node)) continue;

			Collection<? extends Tree> children = node.getChildren();
			if (children != null) children.stream().filter(Objects::nonNull).forEach(pending::push);
		}

		return seen.size();
	}

	/**
	 * Counts the leaves of this tree, stopping once the count exceeds {@code cap}.
	 *
	 * <p>A leaf is a node with no children. Leaves are counted by position: a node reachable
	 * along several paths is counted once for each, so the result is the number of leaf slots
	 * of the tree, not the number of distinct leaf objects. The traversal ends as soon as more
	 * than {@code cap} leaves have been found, so a large or heavily shared tree costs no more
	 * than reaching that many of its leaves.</p>
	 *
	 * @param cap the count past which counting stops; must not be negative
	 * @return the number of leaves if it is at most {@code cap}, otherwise a value greater than
	 *         {@code cap}
	 */
	default int countLeaves(int cap) {
		return sumByPosition(node -> {
			Collection<?> children = node.getChildren();
			return children == null || children.isEmpty() ? 1 : 0;
		}, cap);
	}

	/**
	 * Sums {@code weight} over the nodes of this tree, including this node, stopping once the
	 * sum exceeds {@code cap}.
	 *
	 * <p>Nodes are visited by position: a node reachable along several paths contributes its
	 * weight once for each, so the result is a sum over the node slots of the tree, not over
	 * its distinct node objects. Each node object is nevertheless weighed once: the sum of a
	 * sub-tree is remembered for the duration of the call and added again for every other path
	 * that reaches it, so the cost is linear in the size of the graph. The traversal ends as
	 * soon as the sum exceeds {@code cap}. The sum saturates at
	 * {@link Integer#MAX_VALUE}, so a weight of {@link Integer#MAX_VALUE} (meaning "unbounded")
	 * can never wrap around to a small value.</p>
	 *
	 * @param weight the non-negative weight of each node
	 * @param cap    the sum past which the traversal stops; must not be negative
	 * @return the sum if it is at most {@code cap}, otherwise a value greater than {@code cap}
	 */
	default int sumByPosition(ToIntFunction<? super T> weight, int cap) {
		return sumByPosition(weight, cap, new IdentityHashMap<>());
	}

	/**
	 * Performs {@link #sumByPosition(ToIntFunction, int)} for this node, given the sums of the
	 * sub-trees already completed. Only a sum that stayed within its cap is complete; one that
	 * exceeded it ends the whole traversal, so it is never needed again.
	 *
	 * @param weight    the non-negative weight of each node
	 * @param cap       the sum past which the traversal stops
	 * @param completed the sum of each sub-tree already traversed, by identity; updated in place
	 * @return the sum if it is at most {@code cap}, otherwise a value greater than {@code cap}
	 */
	private int sumByPosition(ToIntFunction<? super T> weight, int cap, Map<Tree<?>, Integer> completed) {
		Integer known = completed.get(this);
		if (known != null) return known;

		int sum = weight.applyAsInt((T) this);
		if (sum > cap) return sum;

		Collection<T> children = getChildren();

		if (children != null) {
			for (T child : children) {
				sum = (int) Math.min(Integer.MAX_VALUE, (long) sum +
						((Tree<T>) child).sumByPosition(weight, cap - sum, completed));
				if (sum > cap) return sum;
			}
		}

		completed.put(this, sum);
		return sum;
	}

	/**
	 * Calculates the depth of this tree.
	 *
	 * <p>The depth is the length of the longest path from this node to a leaf.</p>
	 *
	 * @return the tree depth
	 */
	default int treeDepth() {
		return countDepth(t -> 1, t -> true);
	}

	/**
	 * Calculates the depth of this tree considering only nodes that match the filter.
	 *
	 * @param filter predicate to determine which nodes to include in depth calculation
	 * @return the filtered tree depth
	 */
	default int treeDepth(Predicate<T> filter) {
		return countDepth(t -> 1, filter);
	}

	/**
	 * Calculates a weighted depth metric for this tree.
	 *
	 * <p>This method allows custom counting functions and filters for
	 * flexible depth calculations.</p>
	 *
	 * <p>The depth is the count of this node plus the largest depth among the children
	 * that pass the filter, or zero when none does. Optimization asks for the depth
	 * below the children of every node it visits, so the children are walked directly
	 * rather than through a stream pipeline built for each node of the walk. The depth of a
	 * node object is found once per call, however many paths lead to it.</p>
	 *
	 * @param count function to compute the count contribution of each node
	 * @param filter predicate to determine which nodes to include
	 * @return the computed depth metric
	 */
	default int countDepth(ToIntFunction<Parent<T>> count, Predicate<T> filter) {
		return countDepth(count, filter, new IdentityHashMap<>());
	}

	/**
	 * Performs {@link #countDepth(ToIntFunction, Predicate)} for this node, given the depths
	 * already found.
	 *
	 * @param count     function to compute the count contribution of each node
	 * @param filter    predicate to determine which nodes to include
	 * @param completed the depth of each node already visited, by identity; updated in place
	 * @return the computed depth metric
	 */
	private int countDepth(ToIntFunction<Parent<T>> count, Predicate<T> filter, Map<Tree<?>, Integer> completed) {
		Integer known = completed.get(this);
		if (known != null) return known;

		int depth = count.applyAsInt(this);

		int deepest = 0;
		for (T child : getChildren()) {
			if (filter.test(child)) {
				deepest = Math.max(deepest, ((Tree<T>) child).countDepth(count, filter, completed));
			}
		}

		completed.put(this, depth + deepest);
		return depth + deepest;
	}
}
