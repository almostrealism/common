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
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Serialises the read-modify-write of individual library records and tells listeners
 * about every record written through it.
 *
 * <p>A background analysis job reads a record, spends a while computing, and writes the
 * whole record back. A correction a person makes in that window would be lost if the job
 * simply wrote its copy. Both writers therefore go through here: a correction
 * ({@link #update}) reads, changes and writes under the record's lock, and an analysis
 * write ({@link #writeAnalysed}) re-reads the stored record under the same lock and carries
 * its person-owned fields onto the job's copy before writing
 * ({@link WaveDetails#copyUserFieldsFrom(WaveDetails)}).</p>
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

	/** Creates the lock stripes. */
	public RecordWrites() {
		for (int i = 0; i < locks.length; i++) locks[i] = new Object();
	}

	/**
	 * Adds a listener told about each written record, after it is written, on the writing thread.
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
	 * Reads, changes and writes one record under its lock, then tells the listeners.
	 *
	 * @param identifier the record's identifier
	 * @param read       reads the current record, or {@code null} when there is none
	 * @param change     the change to apply
	 * @param write      writes the changed record
	 * @return the written record, or {@code null} when there was no record (nothing is written)
	 */
	public WaveDetails update(String identifier, Function<String, WaveDetails> read,
							  Consumer<WaveDetails> change, Consumer<WaveDetails> write) {
		Objects.requireNonNull(change);
		if (identifier == null) return null;

		WaveDetails details;
		synchronized (lockFor(identifier)) {
			details = read.apply(identifier);
			if (details == null) return null;

			change.accept(details);
			write.accept(details);
		}

		written(details);
		return details;
	}

	/**
	 * Writes a record an analysis job computed from a copy it read earlier: under the record's
	 * lock, re-reads the stored record and carries its person-owned fields onto the job's copy,
	 * then writes it and tells the listeners.
	 *
	 * @param details    the job's record
	 * @param readStored reads the stored record, or returns {@code null} when there is none
	 *                   (or when the job's copy is itself the stored instance)
	 * @param write      writes the record
	 */
	public void writeAnalysed(WaveDetails details, Function<String, WaveDetails> readStored,
							  Consumer<WaveDetails> write) {
		String identifier = details.getIdentifier();

		synchronized (lockFor(identifier)) {
			details.copyUserFieldsFrom(readStored.apply(identifier));
			write.accept(details);
		}

		written(details);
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
	 * does not stop the others.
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
