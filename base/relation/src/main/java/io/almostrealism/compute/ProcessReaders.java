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

package io.almostrealism.compute;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * The number of readers of each {@link Process} in one process graph that is being
 * optimized.
 *
 * <p>A process graph is a directed acyclic graph: the same process instance may be a child
 * of several parents, or reachable from the root through several chains of parents. The
 * optimizer recurses into it as a tree, so a process that is not isolated is embedded once
 * for every path from the root that reaches it. The reader count of a process is that
 * number of paths. A count of one means the process has a single reader, and embedding it
 * duplicates no work; a larger count means embedding it repeats its work in every reader,
 * which is what isolating a shared computation avoids.</p>
 *
 * <p>The counts are computed once for the root of an optimization pass (see
 * {@link ProcessContext#base(Process)}) and are shared by every context of that pass.
 * Because optimization replaces processes with optimized copies, the pass
 * {@link #recordOptimized(Process, Process) records} each replacement so that the copy
 * keeps the count of the process it replaces. A process the counts do not cover, such as
 * one optimized outside a pass that started at its root, is reported as having a single
 * reader.</p>
 *
 * @see ProcessContext#getReaders()
 * @author Michael Murray
 */
public class ProcessReaders {
	/** The number of paths from the root to each process, keyed by identity. */
	private final Map<Process<?, ?>, Long> counts;

	/**
	 * The process each optimized copy recorded in this pass replaces, as it appears in the
	 * graph before optimization, keyed by identity.
	 */
	private final Map<Process<?, ?>, Process<?, ?>> originals;

	/**
	 * The {@link #observe() observations} open in this pass, the innermost first, or
	 * {@code null} if none has been opened yet.
	 */
	private Deque<ReaderObservations> observing;

	/**
	 * Creates reader counts backed by the given map.
	 *
	 * @param counts the number of paths from the root to each process, keyed by identity
	 */
	protected ProcessReaders(Map<Process<?, ?>, Long> counts) {
		this.counts = counts;
		this.originals = counts.isEmpty() ? Collections.emptyMap() : new IdentityHashMap<>();
	}

	/**
	 * Indicates whether these counts describe a graph, as opposed to a pass that did not
	 * start at its root, which knows the readers of no process.
	 *
	 * @return {@code true} if these counts cover the processes of a graph
	 */
	public boolean isKnown() {
		return !counts.isEmpty();
	}

	/**
	 * Returns the number of readers of the given process: the number of paths from the root
	 * of the graph to it, saturating at {@link Long#MAX_VALUE}, or one when the process is
	 * not covered by these counts.
	 *
	 * @param process the process
	 * @return the number of readers of the process, at least one
	 */
	public long getReaderCount(Process<?, ?> process) {
		return Math.max(1L, counts.getOrDefault(process, 1L));
	}

	/**
	 * Indicates whether these counts cover the given process and it has exactly one reader.
	 *
	 * <p>Unlike {@link #getReaderCount(Process)}, which reports one reader for a process the
	 * counts do not cover, this is {@code false} for such a process: when a decision is only
	 * safe for a process with a single reader, an unknown number of readers does not qualify.
	 * This is the case for every process of a pass that did not start at its root, such as
	 * one optimized with {@link ProcessContext#base()} or with a context that does not track
	 * reader counts.</p>
	 *
	 * @param process the process
	 * @return {@code true} if the process is covered by these counts and has one reader
	 */
	public boolean hasSingleReader(Process<?, ?> process) {
		Long count = counts.get(process);
		boolean single = count != null && count == 1L;

		ReaderObservations open = observing == null ? null : observing.peek();
		if (open != null) open.record(originals.getOrDefault(process, process), single);
		return single;
	}

	/**
	 * Begins observing the answers of {@link #hasSingleReader(Process)} given by these reader
	 * counts, which every context of the pass shares, until the returned observations are
	 * {@link ReaderObservations#close() closed}. Observations may be nested; each answer is
	 * recorded by the innermost, which adds what it observed to the one enclosing it when it
	 * is closed.
	 *
	 * @return the open observations, to be closed when the decisions they cover are made
	 */
	public ReaderObservations observe() {
		if (observing == null) observing = new ArrayDeque<>();

		ReaderObservations opened = new ReaderObservations(this);
		observing.push(opened);
		return opened;
	}

	/**
	 * Stops recording into the given observations, which must be the innermost open in this
	 * pass, and adds what they observed to the observations that enclose them, if any.
	 *
	 * @param observations the observations to close
	 * @throws IllegalStateException if the observations are not the innermost open in this
	 *                               pass, which are then left open
	 */
	protected void close(ReaderObservations observations) {
		if (observing == null || observing.peek() != observations) {
			throw new IllegalStateException("Reader observations closed out of order");
		}

		observing.pop();
		ReaderObservations enclosing = observing.peek();
		if (enclosing != null) enclosing.recordAll(observations);
	}

	/**
	 * Records that the given optimized process replaces the given original in the graph, so
	 * that it has the same number of readers. Nothing is recorded when the original is not
	 * covered by these counts.
	 *
	 * @param original  the process before optimization
	 * @param optimized the process that replaces it
	 */
	public void recordOptimized(Process<?, ?> original, Process<?, ?> optimized) {
		if (original == optimized || optimized == null) return;

		Long count = counts.get(original);
		if (count == null) return;

		counts.put(optimized, count);
		originals.put(optimized, originals.getOrDefault(original, original));
	}

	/**
	 * Creates reader counts that cover no process, for an optimization pass with no root.
	 * Every call creates new counts, because the {@link #observe() observations} of a pass are
	 * kept with its reader counts and must not be shared with any other pass.
	 *
	 * @return new reader counts that report a single reader for every process
	 */
	public static ProcessReaders unknown() {
		return new ProcessReaders(Collections.emptyMap());
	}

	/**
	 * Counts the readers of every process reachable from the given root, which has one
	 * reader. Each process receives the sum of the counts of its parents, once for every
	 * time a parent lists it as a child.
	 *
	 * @param root the root of the process graph
	 * @return the reader counts of the graph
	 */
	public static ProcessReaders of(Process<?, ?> root) {
		if (root == null) return unknown();

		Map<Process<?, ?>, List<Process<?, ?>>> children = new IdentityHashMap<>();
		List<Process<?, ?>> postOrder = new ArrayList<>();

		Deque<Process<?, ?>> stack = new ArrayDeque<>();
		Deque<Iterator<Process<?, ?>>> iterators = new ArrayDeque<>();
		stack.push(root);
		iterators.push(children(root, children).iterator());

		while (!stack.isEmpty()) {
			Iterator<Process<?, ?>> next = iterators.peek();

			if (next.hasNext()) {
				Process<?, ?> child = next.next();
				if (!children.containsKey(child)) {
					stack.push(child);
					iterators.push(children(child, children).iterator());
				}
			} else {
				iterators.pop();
				postOrder.add(stack.pop());
			}
		}

		Map<Process<?, ?>, Long> counts = new IdentityHashMap<>();
		counts.put(root, 1L);

		for (int i = postOrder.size() - 1; i >= 0; i--) {
			Process<?, ?> parent = postOrder.get(i);
			long count = counts.getOrDefault(parent, 0L);

			for (Process<?, ?> child : children.get(parent)) {
				counts.merge(child, count, ProcessReaders::saturatingAdd);
			}
		}

		return new ProcessReaders(counts);
	}

	/**
	 * Returns the non-null children of the given process, recording them so that each
	 * process is expanded only once.
	 *
	 * @param process  the process
	 * @param children the children recorded so far, to which those of the process are added
	 * @return the non-null children of the process
	 */
	private static List<Process<?, ?>> children(Process<?, ?> process,
												Map<Process<?, ?>, List<Process<?, ?>>> children) {
		Collection<? extends Process<?, ?>> all = process.getChildren();
		List<Process<?, ?>> result = new ArrayList<>();
		if (all != null) {
			for (Process<?, ?> child : all) {
				if (child != null) result.add(child);
			}
		}

		children.put(process, result);
		return result;
	}

	/**
	 * Adds two non-negative counts, saturating at {@link Long#MAX_VALUE}.
	 *
	 * @param a the first count
	 * @param b the second count
	 * @return the sum, or {@link Long#MAX_VALUE} if it would overflow
	 */
	private static long saturatingAdd(long a, long b) {
		return a > Long.MAX_VALUE - b ? Long.MAX_VALUE : a + b;
	}
}
