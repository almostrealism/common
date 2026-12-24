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

package org.almostrealism.audio;

import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.io.ConsoleFeatures;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Objects;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * The one place that coordinates every write and removal of an individual library record,
 * under that record's lock, and tells listeners about each write.
 *
 * <p>A background analysis job reads a record, spends a while computing, and writes the
 * whole record back. A correction a person makes in that window would be lost if the job
 * simply wrote its copy, and a removal made in that window would be undone. So every path
 * that changes a record takes the same per-record lock:</p>
 * <ul>
 *   <li>a correction ({@link #update}) reads, changes and writes under the lock;</li>
 *   <li>an analysis write ({@link #writeAnalysed}) re-reads the stored record under the lock
 *       and carries its person-owned fields onto the job's copy
 *       ({@link WaveDetails#copyUserFieldsFrom(WaveDetails, boolean)}), and is dropped when the record
 *       was {@linkplain #remove removed} after the job {@linkplain #begin() began};</li>
 *   <li>work that must see the record as it is now without writing it (publishing it to an
 *       index, say) runs inside an {@link #update} whose change returns {@code false};</li>
 *   <li>a plain write ({@link #write}) of a record built elsewhere, and a {@link #remove},
 *       take the lock too, so neither can land between another writer's read and write.</li>
 * </ul>
 *
 * <p>Listeners are told about every write while its lock is still held, so the writes to one
 * record are always reported in the order they were made and a listener never receives an
 * older record after a newer one; a write a listener itself makes to that record is reported once
 * every listener has heard the write that prompted it. Listeners must therefore return quickly and
 * must not wait on another thread that writes records. A listener may write or remove only records
 * guarded by the lock it is hearing under (always including the record it heard about); any other
 * write from a listener is refused with an {@link IllegalStateException}, because taking a second
 * record's lock while the first is held would let two threads, each hearing one record and writing
 * the other, wait on each other forever.</p>
 *
 * <p>Locks are striped by identifier, so unrelated records rarely contend and the number of
 * lock objects is fixed.</p>
 *
 * <p>A removal leaves a tombstone so an analysis that began before it cannot recreate the
 * record. A tombstone is retired as soon as no analysis that began before it is still
 * outstanding (each {@link #begin()} is matched by an {@link #end}), so the tombstones held are
 * bounded by the removals made while analyses run, not by every removal ever made.</p>
 */
public final class RecordWrites implements ConsoleFeatures {
	/** Number of lock stripes. */
	static final int STRIPES = 64;

	/** The lock stripes. */
	private final Object[] locks = new Object[STRIPES];

	/** Listeners told about each written record. */
	private final List<Consumer<WaveDetails>> listeners = new CopyOnWriteArrayList<>();

	/**
	 * Per thread, the writes waiting to be reported under each lock this thread is reporting a write
	 * under, so a write a listener makes is reported after the one it is hearing ({@link #written}).
	 */
	private final ThreadLocal<Map<Object, Deque<WaveDetails>>> reporting = ThreadLocal.withInitial(HashMap::new);

	/** Orders analysis tickets and removals: each call to {@link #begin()} or {@link #remove} takes the next value. */
	private final AtomicLong clock = new AtomicLong();

	/**
	 * The clock value of the latest removal of each removed record, so an analysis that
	 * {@linkplain #begin() began} earlier is not allowed to recreate it. A tombstone is retired
	 * once no older ticket is {@linkplain #outstanding outstanding} ({@link #retireTombstones()}).
	 */
	private final Map<String, Long> removedAt = new ConcurrentHashMap<>();

	/**
	 * The clock value of the latest {@linkplain #replace insertion} of each record that was made when no record
	 * of its identifier was stored. Such a record's correction revisions start again from zero, so they cannot be
	 * compared with those of a copy an analysis {@linkplain #begin() began} with before the insertion; such an
	 * analysis does not keep its fresh estimates over the inserted record's estimator versions
	 * ({@link #writeAnalysed}). Retired like the tombstones ({@link #retireTombstones()}).
	 */
	private final Map<String, Long> insertedAt = new ConcurrentHashMap<>();

	/**
	 * The tickets {@linkplain #begin() taken} and not yet {@linkplain #end ended}. Guarded by
	 * itself; a ticket is taken from the clock and added under that lock, so retirement never
	 * misses a ticket that has been handed out.
	 */
	private final NavigableSet<Long> outstanding = new TreeSet<>();

	/** Creates the lock stripes. */
	public RecordWrites() {
		for (int i = 0; i < locks.length; i++) locks[i] = new Object();
	}

	/**
	 * Adds a listener told about each written record, after it is written, on the writing
	 * thread and while the record's lock is held.
	 *
	 * @param listener the listener
	 */
	public void addListener(Consumer<WaveDetails> listener) {
		listeners.add(Objects.requireNonNull(listener));
	}

	/**
	 * Removes a listener.
	 *
	 * @param listener the listener
	 */
	public void removeListener(Consumer<WaveDetails> listener) {
		listeners.remove(listener);
	}

	/**
	 * Returns a ticket for an analysis job about to read a record. Passing it to
	 * {@link #writeAnalysed} lets that write be dropped when the record is removed after
	 * this call; a record removed before it can be analysed and written again normally.
	 * The job must {@link #end} the ticket when it finishes, however it finishes.
	 *
	 * @return the ticket
	 */
	public long begin() {
		synchronized (outstanding) {
			long ticket = clock.incrementAndGet();
			outstanding.add(ticket);
			return ticket;
		}
	}

	/**
	 * Ends a ticket from {@link #begin()}: the job will write no more. Retires every tombstone
	 * that no outstanding ticket is older than.
	 *
	 * @param ticket the ticket
	 */
	public void end(long ticket) {
		synchronized (outstanding) {
			outstanding.remove(ticket);
			retireTombstones();
		}
	}

	/**
	 * Returns how many removal tombstones are held; for tests of their retirement.
	 *
	 * @return the number of tombstones
	 */
	int tombstoneCount() { return removedAt.size(); }

	/**
	 * Returns how many insertion markers are held; for tests of their retirement.
	 *
	 * @return the number of insertion markers
	 */
	int insertionMarkerCount() { return insertedAt.size(); }

	/**
	 * Reads, changes and writes one record under its lock, then tells the listeners.
	 *
	 * @param identifier the record's identifier
	 * @param read       reads the current record, or {@code null} when there is none
	 * @param change     the change to apply; returns whether anything changed, and nothing
	 *                   is written (or reported) when it returns {@code false}
	 * @param write      writes the changed record
	 * @return the written record, or {@code null} when there was no record or no change
	 */
	public WaveDetails update(String identifier, Function<String, WaveDetails> read,
							  Predicate<WaveDetails> change, Consumer<WaveDetails> write) {
		return update(identifier, read, change, write, details -> { });
	}

	/**
	 * {@link #update(String, Function, Predicate, Consumer)} that hands the record it read to
	 * {@code discard} whenever it is not written (the change returned {@code false} or threw), so a
	 * record the read decoded for this call alone is not dropped unreleased.
	 *
	 * @param identifier the record's identifier
	 * @param read       reads the current record, or {@code null} when there is none
	 * @param change     the change to apply; returns whether anything changed
	 * @param write      writes the changed record
	 * @param discard    receives the record read when it is not written
	 * @return the written record, or {@code null} when there was no record or no change
	 */
	public WaveDetails update(String identifier, Function<String, WaveDetails> read, Predicate<WaveDetails> change,
							  Consumer<WaveDetails> write, Consumer<WaveDetails> discard) {
		Objects.requireNonNull(change);
		if (identifier == null) return null;

		synchronized (acquire(identifier)) {
			WaveDetails details = read.apply(identifier);
			if (details == null) return null;

			boolean written = false;
			try {
				if (!change.test(details)) return null;
				write(details, write);
				written = true;
				return details;
			} finally {
				if (!written) discard.accept(details);
			}
		}
	}

	/**
	 * Runs {@code action} under the lock of the record with the given identifier, so state kept
	 * beside the record (an origin waiting for the record to be created, say) changes atomically
	 * with the record's own writes. The lock is reentrant, so {@code action} may itself
	 * {@link #update} that record.
	 *
	 * @param identifier the record's identifier
	 * @param action     the work to run under the lock
	 * @param <T>        the type of the action's result
	 * @return the action's result
	 */
	public <T> T locked(String identifier, Supplier<T> action) {
		synchronized (acquire(identifier)) {
			return action.get();
		}
	}

	/**
	 * Writes a record an analysis job computed from a copy it read earlier: under the record's
	 * lock, re-reads the stored record and carries its person-owned fields onto the job's copy,
	 * then writes it and tells the listeners. Nothing is written when the record was
	 * {@linkplain #remove removed} after the job's {@linkplain #begin() ticket} was taken. When a record was
	 * {@linkplain #replace inserted} with no record stored before it after the ticket was taken, the job's
	 * fresh estimates do not replace the inserted record's estimator versions
	 * ({@link WaveDetails#copyUserFieldsFrom(WaveDetails, boolean)}): the insertion restarted the correction
	 * revisions, so nothing shows that no correction changed since the job read its copy.
	 *
	 * <p>The stored record is read only to carry its person-owned fields over. When it is a
	 * snapshot owned by this call (a store returns a disposable copy), {@code releaseStored} frees
	 * it once that is done; it is never called with the job's own record, which may itself be
	 * the stored instance.</p>
	 *
	 * @param details       the job's record
	 * @param ticket        the ticket the job took before reading the record
	 * @param readStored    reads the stored record, or returns {@code null} when there is none
	 * @param releaseStored releases a record {@code readStored} returned, once its fields are
	 *                      carried over; a no-op when that record is shared rather than a snapshot
	 * @param write         writes the record
	 * @return {@code true} when the record was written, {@code false} when the record was
	 *         removed while the job ran
	 */
	public boolean writeAnalysed(WaveDetails details, long ticket, Function<String, WaveDetails> readStored,
								 Consumer<WaveDetails> releaseStored, Consumer<WaveDetails> write) {
		return writeAnalysed(details, ticket, readStored, releaseStored, write, d -> { });
	}

	/**
	 * {@link #writeAnalysed(WaveDetails, long, Function, Consumer, Consumer)} that hands the job's record to
	 * {@code abandon} whenever it was not written: rejected by a removal, or because reading the stored
	 * record, carrying its fields over, the write itself or a listener's lock-holding work threw. So a
	 * record the job alone owns is not dropped unreleased when the store fails to write it.
	 *
	 * @param details       the job's record
	 * @param ticket        the ticket the job took before reading the record
	 * @param readStored    reads the stored record, or returns {@code null} when there is none
	 * @param releaseStored releases a record {@code readStored} returned, once its fields are carried over
	 * @param write         writes the record
	 * @param abandon       receives the job's record when it was not written
	 * @return {@code true} when the record was written, {@code false} when the record was
	 *         removed while the job ran
	 */
	public boolean writeAnalysed(WaveDetails details, long ticket, Function<String, WaveDetails> readStored,
								 Consumer<WaveDetails> releaseStored, Consumer<WaveDetails> write,
								 Consumer<WaveDetails> abandon) {
		String identifier = details.getIdentifier();
		boolean written = false;

		try {
			synchronized (acquire(identifier)) {
				Long removed = removedAt.get(identifier);
				if (removed != null && removed > ticket) return false;

				// A record inserted into an empty slot after the job began restarted its revisions, so they
				// say nothing about whether a correction changed since the job read its copy
				Long inserted = insertedAt.get(identifier);
				boolean keepFreshEstimates = inserted == null || inserted < ticket;

				WaveDetails stored = readStored.apply(identifier);
				try {
					details.copyUserFieldsFrom(stored, keepFreshEstimates);
				} finally {
					if (stored != null && stored != details) releaseStored.accept(stored);
				}

				write(details, write);
				written = true;
				return true;
			}
		} finally {
			if (!written) abandon.accept(details);
		}
	}

	/**
	 * Writes a record built outside this library's read-modify-write (an imported or migrated
	 * record) under its lock, then tells the listeners.
	 *
	 * @param details the record to write
	 * @param write   writes the record
	 */
	public void write(WaveDetails details, Consumer<WaveDetails> write) {
		synchronized (acquire(details.getIdentifier())) {
			write.accept(details);
			written(details);
		}
	}

	/**
	 * Writes a record that replaces the stored record of its identifier wholesale (an included record),
	 * rather than one changed from a copy of it: under the lock, reads the record it replaces, gives the
	 * replacement a new {@linkplain WaveDetails#getHistory() history marker} with its correction revisions
	 * continuing from the replaced record's ({@link WaveDetails#startHistory}), then {@linkplain #write writes}
	 * it. The replacement's own revisions count changes to a record built elsewhere, so they are dropped; the
	 * differing marker makes {@link WaveDetails#copyUserFieldsFrom(WaveDetails, boolean)} keep the replacement's
	 * revisions and estimator versions over an analysis job's copy of the replaced record, except a version
	 * the job freshly estimated while no correction changed since it read its copy. Continuing the replaced
	 * record's revisions is what lets a correction removed from the replaced record after the job read it
	 * still ask for the re-estimation once the replacement has arrived.
	 *
	 * <p>When no record is stored, the revisions start from zero and there is nothing to continue. A job that
	 * began before such an insertion would then compare its copy's revision with an unrelated one, so the
	 * insertion is recorded on the clock instead, and that job's write keeps the inserted record's estimator
	 * versions rather than its own fresh estimates ({@link #writeAnalysed}). A correction set and removed on
	 * the inserted record before it arrived (which cleared its version) therefore still asks for the
	 * re-estimation.</p>
	 *
	 * @param details       the replacing record
	 * @param readStored    reads the stored record being replaced, or returns {@code null} when there is none
	 * @param releaseStored releases a record {@code readStored} returned once its revisions are read; it is
	 *                      never called with {@code details} itself
	 * @param write         writes the record
	 */
	public void replace(WaveDetails details, Function<String, WaveDetails> readStored,
						Consumer<WaveDetails> releaseStored, Consumer<WaveDetails> write) {
		write(details, d -> {
			WaveDetails replaced = readStored.apply(d.getIdentifier());
			try {
				long next;
				do {
					next = ThreadLocalRandom.current().nextLong();
				} while (next == 0 || next == d.getHistory() || (replaced != null && next == replaced.getHistory()));

				d.startHistory(next, replaced);
			} finally {
				if (replaced != null && replaced != d) releaseStored.accept(replaced);
			}

			write.accept(d);

			// Taken after the write, still under the lock, like a tombstone (see remove)
			if (replaced == null) insertedAt.put(d.getIdentifier(), clock.incrementAndGet());
		});

		synchronized (outstanding) {
			retireTombstones();
		}
	}

	/**
	 * Removes one record under its lock, so it cannot land between another writer's read and
	 * write, and records the removal so an analysis that began before it does not recreate it.
	 * The tombstone is taken from the clock after the delete completes, still under the lock, so
	 * an analysis that began while the delete ran (and may have read the record before it went)
	 * holds an older ticket and is dropped too.
	 *
	 * @param identifier the record's identifier
	 * @param delete     deletes the record
	 */
	public void remove(String identifier, Consumer<String> delete) {
		removeIf(identifier, id -> {
			delete.accept(id);
			return true;
		});
	}

	/**
	 * {@link #remove} that lets {@code delete} decide, under the record's lock, whether the record is
	 * removed at all: a removal chosen from an earlier scan of the library can be withdrawn when the
	 * record changed since (a record made persistent, say). No tombstone is left when {@code delete}
	 * returns {@code false}, so an analysis that began earlier still writes the record.
	 *
	 * @param identifier the record's identifier
	 * @param delete     deletes the record and returns {@code true}, or deletes nothing and returns
	 *                   {@code false}
	 * @return whether the record was removed
	 */
	public boolean removeIf(String identifier, Predicate<String> delete) {
		if (identifier == null) return false;

		boolean removed;
		synchronized (acquire(identifier)) {
			removed = delete.test(identifier);
			if (removed) removedAt.put(identifier, clock.incrementAndGet());
		}

		synchronized (outstanding) {
			retireTombstones();
		}

		return removed;
	}

	/**
	 * Retires each tombstone and insertion marker that no outstanding ticket is older than: either only
	 * affects the writes of tickets taken before it. Called with {@link #outstanding} held.
	 */
	private void retireTombstones() {
		long oldest = outstanding.isEmpty() ? Long.MAX_VALUE : outstanding.first();
		removedAt.values().removeIf(removed -> removed < oldest);
		insertedAt.values().removeIf(inserted -> inserted < oldest);
	}

	/**
	 * Returns the lock guarding the record with the given identifier, for this thread to write or remove that
	 * record under, refusing the write when this thread is reporting a write to a listener under another lock
	 * ({@link RecordWrites class description}).
	 *
	 * @param identifier the record's identifier
	 * @return the lock object
	 * @throws IllegalStateException when a listener writes a record guarded by another lock than the one it
	 *                               is hearing under
	 */
	private Object acquire(String identifier) {
		Object lock = lockFor(identifier);
		Map<Object, Deque<WaveDetails>> queues = reporting.get();
		if (!queues.isEmpty() && !queues.containsKey(lock)) {
			throw new IllegalStateException("A record listener may not write " + identifier
					+ ", which is guarded by another lock than the record it is hearing about");
		}

		return lock;
	}

	/**
	 * Returns the lock guarding the record with the given identifier.
	 *
	 * @param identifier the record's identifier
	 * @return the lock object
	 */
	private Object lockFor(String identifier) {
		return locks[Math.floorMod(Objects.hashCode(identifier), locks.length)];
	}

	/**
	 * Tells every listener that a record was written; a listener that throws is reported and
	 * does not stop the others. Called with the record's lock held.
	 *
	 * <p>A listener may itself write a record guarded by the lock being reported under (always so for the
	 * same record) on the notifying thread, and that reentrant lock lets it in; a write under any other lock
	 * is refused ({@link #acquire}). The write is queued and reported only once every listener has heard
	 * the write being reported, so no listener hears the newer write before the older one. The lock
	 * stays held until the queue is drained, so no other thread's write to those records can come
	 * between.</p>
	 *
	 * @param details the written record
	 */
	private void written(WaveDetails details) {
		Object lock = lockFor(details.getIdentifier());
		Map<Object, Deque<WaveDetails>> queues = reporting.get();
		Deque<WaveDetails> queue = queues.get(lock);
		if (queue != null) {
			queue.add(details);
			return;
		}

		queue = new ArrayDeque<>();
		queue.add(details);
		queues.put(lock, queue);
		try {
			for (WaveDetails next = queue.poll(); next != null; next = queue.poll()) {
				notifyListeners(next);
			}
		} finally {
			queues.remove(lock);
		}
	}

	/**
	 * Hands one written record to every listener; a listener that throws is reported and does not
	 * stop the others.
	 *
	 * @param details the written record
	 */
	private void notifyListeners(WaveDetails details) {
		for (Consumer<WaveDetails> listener : listeners) {
			try {
				listener.accept(details);
			} catch (RuntimeException e) {
				warn("Record listener failed for " + details.getIdentifier(), e);
			}
		}
	}
}
