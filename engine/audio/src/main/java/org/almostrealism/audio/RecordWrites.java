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

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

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
 *       ({@link WaveDetails#copyUserFieldsFrom(WaveDetails)}), and is dropped when the record
 *       was {@linkplain #remove removed} after the job {@linkplain #begin() began};</li>
 *   <li>a plain write ({@link #write}) of a record built elsewhere, and a {@link #remove},
 *       take the lock too, so neither can land between another writer's read and write.</li>
 * </ul>
 *
 * <p>Listeners are told about every write while its lock is still held, so the writes to one
 * record are always reported in the order they were made and a listener never receives an
 * older record after a newer one. Listeners must therefore return quickly and must not wait
 * on another thread that writes records.</p>
 *
 * <p>Locks are striped by identifier, so unrelated records rarely contend and the number of
 * lock objects is fixed.</p>
 */
public final class RecordWrites implements ConsoleFeatures {
	/** Number of lock stripes. */
	private static final int STRIPES = 64;

	/** The lock stripes. */
	private final Object[] locks = new Object[STRIPES];

	/** Listeners told about each written record. */
	private final List<Consumer<WaveDetails>> listeners = new CopyOnWriteArrayList<>();

	/** Orders analysis tickets and removals: each call to {@link #begin()} or {@link #remove} takes the next value. */
	private final AtomicLong clock = new AtomicLong();

	/**
	 * The clock value of the latest removal of each removed record, so an analysis that
	 * {@linkplain #begin() began} earlier is not allowed to recreate it. Only removed
	 * identifiers are held, and removal is rare (rolling back a save, a cleanup).
	 */
	private final Map<String, Long> removedAt = new ConcurrentHashMap<>();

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
	 *
	 * @return the ticket
	 */
	public long begin() {
		return clock.incrementAndGet();
	}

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
		Objects.requireNonNull(change);
		if (identifier == null) return null;

		synchronized (lockFor(identifier)) {
			WaveDetails details = read.apply(identifier);
			if (details == null || !change.test(details)) return null;

			write(details, write);
			return details;
		}
	}

	/**
	 * Writes a record an analysis job computed from a copy it read earlier: under the record's
	 * lock, re-reads the stored record and carries its person-owned fields onto the job's copy,
	 * then writes it and tells the listeners. Nothing is written when the record was
	 * {@linkplain #remove removed} after the job's {@linkplain #begin() ticket} was taken.
	 *
	 * @param details    the job's record
	 * @param ticket     the ticket the job took before reading the record
	 * @param readStored reads the stored record, or returns {@code null} when there is none
	 *                   (or when the job's copy is itself the stored instance)
	 * @param write      writes the record
	 * @return {@code true} when the record was written, {@code false} when the record was
	 *         removed while the job ran
	 */
	public boolean writeAnalysed(WaveDetails details, long ticket,
								 Function<String, WaveDetails> readStored, Consumer<WaveDetails> write) {
		String identifier = details.getIdentifier();

		synchronized (lockFor(identifier)) {
			Long removed = removedAt.get(identifier);
			if (removed != null && removed > ticket) return false;

			details.copyUserFieldsFrom(readStored.apply(identifier));
			write(details, write);
			return true;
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
		synchronized (lockFor(details.getIdentifier())) {
			write.accept(details);
			written(details);
		}
	}

	/**
	 * Removes one record under its lock, so it cannot land between another writer's read and
	 * write, and records the removal so an analysis that began before it does not recreate it.
	 *
	 * @param identifier the record's identifier
	 * @param delete     deletes the record
	 */
	public void remove(String identifier, Consumer<String> delete) {
		if (identifier == null) return;

		synchronized (lockFor(identifier)) {
			removedAt.put(identifier, clock.incrementAndGet());
			delete.accept(identifier);
		}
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
	 * @param details the written record
	 */
	private void written(WaveDetails details) {
		for (Consumer<WaveDetails> listener : listeners) {
			try {
				listener.accept(details);
			} catch (RuntimeException e) {
				warn("Record listener failed for " + details.getIdentifier(), e);
			}
		}
	}
}
