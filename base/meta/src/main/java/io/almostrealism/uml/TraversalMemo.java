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

package io.almostrealism.uml;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * The values a recursive traversal of a graph has already derived for the nodes it has visited, so
 * that a node reached along several paths is visited once.
 *
 * <p>A graph whose nodes are read by more than one other node has exponentially many paths in its
 * depth. A recursion that asks each node for a value, and in which each node asks its own inputs,
 * follows every one of them. When the recursion passes each of its steps through
 * {@link #visit(Object, Supplier)}, the step is performed for the first path to reach a node and
 * its value is returned to every other path, making the traversal linear in the size of the
 * graph.</p>
 *
 * <h2>Identity</h2>
 * <p>Nodes are distinguished by object identity. Two nodes that are merely equal are visited
 * separately, so a traversal can never attribute the value of one node to another.</p>
 *
 * <h2>Lifetime</h2>
 * <p>The values are held only while a traversal is in progress on the current thread: from the
 * outermost {@link #visit(Object, Supplier)} or {@link #during(Supplier)} until it returns. The
 * next traversal starts with nothing, and a traversal on another thread shares nothing with this
 * one. A node may therefore be modified freely between traversals, and no value derived before the
 * modification survives it; a value stored on the node could not guarantee that unless every
 * modification of the node, and of everything beneath it, were reported. Within one traversal the
 * nodes are expected not to change.</p>
 *
 * <h2>When to use it</h2>
 * <p>A recursion that can pass its own state from step to step does so, with an identity map or set
 * as a parameter. This type is for a recursion whose step is a method without such a parameter that
 * many types override, such as the signature of a node, where what has been visited cannot reach
 * the next step through the call. A step that changes the node, such as its destruction, needs no
 * memo: it does nothing when the node has been changed already.</p>
 *
 * <pre>{@code
 * static final TraversalMemo<Node, Integer> depths = new TraversalMemo<>();
 *
 * int depth(Node node) {
 *     return depths.visit(node, () -> 1 + node.inputs().mapToInt(this::depth).max().orElse(0));
 * }
 * }</pre>
 *
 * @param <N> the type of node that is visited
 * @param <V> the type of value derived for each node
 *
 * @author Michael Murray
 */
public class TraversalMemo<N, V> {
	/** The values derived by the traversal in progress on each thread; absent between traversals. */
	private final ThreadLocal<Map<N, Optional<V>>> visited = new ThreadLocal<>();

	/**
	 * Returns the value of a node, deriving it unless the traversal in progress already has. When
	 * no traversal is in progress, this visit is the outermost step of a new one.
	 *
	 * @param node  the node to visit, distinguished by identity
	 * @param visit derives the value of the node, which may be {@code null}
	 * @return the value derived for the node by this traversal
	 */
	public V visit(N node, Supplier<? extends V> visit) {
		Map<N, Optional<V>> values = visited.get();
		if (values == null) return during(() -> visit(node, visit));

		Optional<V> value = values.get(node);

		if (value == null) {
			value = Optional.ofNullable(visit.get());
			values.put(node, value);
		}

		return value.orElse(null);
	}

	/**
	 * Performs a step that visits several nodes as one traversal, so that what is derived beneath
	 * one of them is not derived again beneath another. When a traversal is already in progress
	 * the step is part of it.
	 *
	 * @param traversal the step to perform
	 * @param <T>       the type of result
	 * @return the result of the step
	 */
	public <T> T during(Supplier<T> traversal) {
		if (visited.get() != null) return traversal.get();

		visited.set(new IdentityHashMap<>());

		try {
			return traversal.get();
		} finally {
			visited.remove();
		}
	}
}
