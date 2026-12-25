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
 * {@link #close() closed} in the reverse order they were opened. The open observations are
 * kept by the {@link ProcessReaders} of the pass, which every {@link ProcessContext} of the
 * pass carries, so every answer given by the reader counts of the pass is recorded wherever
 * the decision that asked for it is made. Closing one adds what it observed to the one that
 * encloses it, because an optimization that embeds the result of a nested one depends on
 * everything the nested one read.</p>
 *
 * @see ProcessReaders#observe()
 * @author Michael Murray
 */
public class ReaderObservations implements AutoCloseable {
	/**
	 * Whether the reader counts of the pass these observations were made in cover the
	 * processes of a graph (see {@link ProcessReaders#isKnown()}). Once the observations are
	 * closed only this is kept, not the reader counts themselves, so that a cached optimization holding these observations does
	 * not keep the whole graph of an earlier pass reachable.
	 */
	private final boolean known;

	/** The answer observed for each process, keyed by identity. */
	private final Map<Process<?, ?>, Boolean> answers;

	/**
	 * The reader counts these observations record answers of while they are open, or
	 * {@code null} once they are closed, so that closed observations held by a cached
	 * optimization do not keep the reader counts of their pass reachable.
	 */
	private ProcessReaders observed;

	/**
	 * Creates empty observations of the given reader counts.
	 *
	 * @param readers the reader counts of the pass the observations are made in
	 */
	protected ReaderObservations(ProcessReaders readers) {
		this.known = readers.isKnown();
		this.answers = new IdentityHashMap<>();
		this.observed = readers;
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
	 * Records every answer the given observations recorded, as the observations enclosing
	 * them when they are closed.
	 *
	 * @param nested observations made by a decision nested in the ones these cover
	 */
	protected void recordAll(ReaderObservations nested) {
		answers.putAll(nested.answers);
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
	 * if any. Closing observations that are already closed does nothing.
	 *
	 * @throws IllegalStateException if these are not the innermost observations open in the
	 *                               pass they were opened in
	 */
	@Override
	public void close() {
		if (observed == null) return;

		observed.close(this);
		observed = null;
	}
}
