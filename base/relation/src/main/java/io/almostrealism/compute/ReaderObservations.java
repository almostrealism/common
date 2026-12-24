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
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * The reader counts that an optimization read: every answer of
 * {@link ProcessReaders#hasSingleReader(Process)} given while it ran, keyed by the process the
 * question was about as it appears in the graph before optimization.
 *
 * <p>An optimization whose decisions depend on how many readers a process has is only valid
 * for passes that give the same answers. A cached optimization keeps the observations made
 * while it was produced, and is reused in a later pass only when that pass
 * {@link #agreeWith(ProcessReaders) agrees} with every one of them. A pass that would answer
 * any of them differently calls for different decisions, so the optimization is produced
 * again; a pass that agrees, however different its graph is otherwise, reuses it.</p>
 *
 * <p>Observations are recorded while they are {@link ProcessReaders#observe() open}, and are
 * {@link #close() closed} in the reverse order they were opened. Closing one adds what it
 * observed to the one that encloses it, because an optimization that embeds the result of a
 * nested one depends on everything the nested one read.</p>
 *
 * @see ProcessReaders#observe()
 * @author Michael Murray
 */
public class ReaderObservations implements AutoCloseable {
	/** The observations open on each thread, the innermost first. */
	private static final ThreadLocal<Deque<ReaderObservations>> open =
			ThreadLocal.withInitial(ArrayDeque::new);

	/**
	 * Whether the reader counts of the pass these observations were made in cover the
	 * processes of a graph (see {@link ProcessReaders#isKnown()}). Only this is kept, not the
	 * reader counts themselves, so that a cached optimization holding these observations does
	 * not keep the whole graph of an earlier pass reachable.
	 */
	private final boolean known;

	/** The answer observed for each process, keyed by identity. */
	private final Map<Process<?, ?>, Boolean> answers;

	/**
	 * Creates empty observations of the given reader counts.
	 *
	 * @param readers the reader counts of the pass the observations are made in
	 */
	protected ReaderObservations(ProcessReaders readers) {
		this.known = readers.isKnown();
		this.answers = new IdentityHashMap<>();
	}

	/**
	 * Records that a process was observed to have, or not to have, a single reader.
	 *
	 * @param process the process the question was about, as it appears before optimization
	 * @param single  the answer
	 */
	protected void record(Process<?, ?> process, boolean single) {
		answers.put(process, single);
	}

	/**
	 * Indicates whether the given reader counts give every answer these observations
	 * recorded, so that an optimization made with these observations is the one the pass
	 * of those reader counts calls for.
	 *
	 * <p>Reader counts that cover no process (a pass that did not start at the root of its
	 * graph) never agree with observations of counts that do, or the other way around, unless
	 * nothing was observed: the decisions made without knowing the readers are not the ones a
	 * pass that knows them calls for. Each answer is asked of the given reader counts again, so
	 * a reuse is observed by any observations open in the current pass.</p>
	 *
	 * @param current the reader counts of the current pass
	 * @return {@code true} if the current pass gives the same answers
	 */
	public boolean agreeWith(ProcessReaders current) {
		if (answers.isEmpty()) return true;
		if (current.isKnown() != known) return false;

		for (Map.Entry<Process<?, ?>, Boolean> answer : answers.entrySet()) {
			if (current.hasSingleReader(answer.getKey()) != answer.getValue()) return false;
		}

		return true;
	}

	/**
	 * Stops recording, and adds what was observed to the observations that enclose these,
	 * if any.
	 *
	 * @throws IllegalStateException if these are not the innermost observations open on
	 *                               this thread
	 */
	@Override
	public void close() {
		Deque<ReaderObservations> current = open.get();
		if (current.peek() != this) {
			throw new IllegalStateException("Reader observations closed out of order");
		}

		current.pop();
		if (!current.isEmpty()) current.peek().answers.putAll(answers);
	}

	/**
	 * Opens new observations of the given reader counts on this thread, nested inside any
	 * already open, which record every answer given until they are {@link #close() closed}.
	 *
	 * @param readers the reader counts of the pass the observations are made in
	 * @return the open observations
	 */
	protected static ReaderObservations open(ProcessReaders readers) {
		ReaderObservations opened = new ReaderObservations(readers);
		open.get().push(opened);
		return opened;
	}

	/**
	 * Returns the innermost observations open on this thread, which record the answers
	 * given now.
	 *
	 * @return the innermost open observations, or {@code null} if none are open
	 */
	protected static ReaderObservations innermost() {
		return open.get().peek();
	}
}
