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

package io.almostrealism.compute.test;

import java.util.EnumMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Counts how often, and how deeply nested, the framework calls into the nodes of a graph of
 * {@link CountedAddComputation}s. A traversal that handles each distinct node once calls into
 * a graph of {@code n} nodes a small multiple of {@code n} times, however many paths lead to
 * each node; a traversal that follows every path calls into it once per path.
 */
public class TraversalCounts {
	/** A kind of call the framework makes into a node. */
	public enum Visit {
		/** The signature of the node was computed. */
		SIGNATURE,
		/** The node was asked whether it is constant. */
		CONSTANT,
		/** The node was asked whether it is zero. */
		ZERO,
		/** The inputs of the node were listed for a match search. */
		MATCH,
		/** The children of the node were listed. */
		CHILDREN,
		/** The node was optimized. */
		OPTIMIZE,
		/** The node was isolated. */
		ISOLATE,
		/** The arguments of the node were prepared. */
		PREPARE,
		/** The scope of the node was generated. */
		SCOPE,
		/** The expression for an element of the node was requested. */
		VALUE,
		/** The node was destroyed. */
		DESTROY,
		/** The arguments of the node were reset. */
		RESET
	}

	/** Number of calls of each kind. */
	private final Map<Visit, Long> counts = new EnumMap<>(Visit.class);

	/** Calls of each kind that are in progress. */
	private final Map<Visit, Integer> active = new EnumMap<>(Visit.class);

	/** The most calls of each kind that were in progress at once. */
	private final Map<Visit, Integer> deepest = new EnumMap<>(Visit.class);

	/**
	 * Records a call of the given kind around the given operation.
	 *
	 * @param visit     the kind of call
	 * @param operation the call itself
	 * @param <T>       the type of result
	 * @return the result of the operation
	 */
	public <T> T record(Visit visit, Supplier<T> operation) {
		synchronized (this) {
			counts.merge(visit, 1L, Long::sum);
			deepest.merge(visit, active.merge(visit, 1, Integer::sum), Math::max);
		}

		try {
			return operation.get();
		} finally {
			synchronized (this) {
				active.merge(visit, -1, Integer::sum);
			}
		}
	}

	/**
	 * Returns the number of calls of the given kind since the last {@link #reset()}.
	 *
	 * @param visit the kind of call
	 * @return the number of calls
	 */
	public synchronized long getCount(Visit visit) { return counts.getOrDefault(visit, 0L); }

	/**
	 * Returns the most calls of the given kind that were nested in one another since the last
	 * {@link #reset()}.
	 *
	 * @param visit the kind of call
	 * @return the recursion depth
	 */
	public synchronized int getDepth(Visit visit) { return deepest.getOrDefault(visit, 0); }

	/** Discards every count. */
	public synchronized void reset() {
		counts.clear();
		active.clear();
		deepest.clear();
	}

	/**
	 * Describes every kind of call recorded, as {@code KIND=count(depth)}.
	 *
	 * @return the description
	 */
	public synchronized String summary() {
		StringBuilder result = new StringBuilder();
		counts.forEach((visit, count) -> result.append(" ").append(visit).append("=")
				.append(count).append("(").append(getDepth(visit)).append(")"));
		return result.toString();
	}
}
