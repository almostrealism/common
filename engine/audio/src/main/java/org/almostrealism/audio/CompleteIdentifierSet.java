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

package org.almostrealism.audio;

import org.almostrealism.audio.data.WaveDetailsStore;

import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/**
 * The content identifiers of an {@link AudioLibrary}'s items known to have both
 * frequency data and feature data for the library's current model. The library
 * checks this set rather than loading each item, so {@link AudioLibrary#refresh()}
 * can skip complete items without reading evicted entries from disk.
 *
 * <p>A library opened over a store starts by assuming every stored item is
 * complete. That holds only for the model that produced the stored features, so
 * {@link #revalidate(String, Predicate)} checks the assumption against the
 * current model, once per model, and removes the items that would otherwise
 * never be recomputed.</p>
 *
 * <p>The library's single analysis worker adds identifiers (as it finishes
 * computing an item's features) while callers on other threads iterate the set —
 * {@link AudioLibrary#refresh()} both scans it and submits those jobs, so a
 * refresh can overlap with jobs still running from an earlier one. The set is
 * therefore backed by a {@link ConcurrentHashMap#newKeySet() concurrent key set}
 * so those additions never corrupt a concurrent scan or throw
 * {@link java.util.ConcurrentModificationException}; its iterator is weakly
 * consistent, which only ever omits an identifier a worker is adding because it
 * is complete for the current model — exactly the identifier a scan would keep.</p>
 *
 * <p>A {@code null} identifier is never contained and is never stored: callers
 * resolve identifiers from providers (a {@link org.almostrealism.audio.data.FileWaveDataProvider}
 * yields {@code null} for a missing or unreadable file), and such an item can
 * never be complete. The backing concurrent set would throw on a {@code null}
 * query, so the membership methods tolerate it the way the plain {@code HashSet}
 * this type replaced did — returning {@code false} rather than failing.</p>
 */
final class CompleteIdentifierSet extends AbstractSet<String> {
	/** The complete identifiers, held in a thread-safe set with a weakly consistent iterator. */
	private final Set<String> identifiers = ConcurrentHashMap.newKeySet();

	/** The model this set was last checked against, or {@code null} if it has not been. */
	private volatile String modelId;

	@Override
	public Iterator<String> iterator() { return identifiers.iterator(); }

	@Override
	public int size() { return identifiers.size(); }

	@Override
	public boolean contains(Object o) { return o != null && identifiers.contains(o); }

	@Override
	public boolean add(String identifier) { return identifier != null && identifiers.add(identifier); }

	@Override
	public boolean remove(Object o) { return o != null && identifiers.remove(o); }

	/**
	 * Runs {@code put}, a write of one record, keeping this set in step with it: an incomplete
	 * record leaves the set before it is written (so a concurrent reader never trusts it while it is
	 * replaced) and a complete one joins it after (so it is visible once written). When {@code put}
	 * fails the record it was to replace stays in place, so the identifier is kept in the set exactly
	 * when {@code storedComplete} reports that record complete; a failed write therefore never drops
	 * an unchanged complete record. The caller holds the record's write lock throughout.
	 *
	 * @param identifier     the record's identifier
	 * @param complete       whether the record being written is complete
	 * @param put            writes the record
	 * @param storedComplete reports whether the record stored for the identifier is complete
	 */
	void write(String identifier, boolean complete, Runnable put, BooleanSupplier storedComplete) {
		if (!complete) remove(identifier);

		try {
			put.run();
		} catch (Throwable failure) {
			restoreAfterFailedWrite(identifier, storedComplete, failure);
			throw failure;
		}

		if (complete) add(identifier);
	}

	/**
	 * Keeps the identifier of a record whose write failed exactly when the record left in place is
	 * complete. When asking whether it is complete fails too, the identifier stays removed (a record
	 * not known to be complete is never trusted) and that failure is added to the write's failure as
	 * a suppressed exception, so the write's own failure is the one the caller sees.
	 *
	 * @param identifier     the record's identifier
	 * @param storedComplete reports whether the record stored for the identifier is complete
	 * @param failure        the write's failure
	 */
	private void restoreAfterFailedWrite(String identifier, BooleanSupplier storedComplete, Throwable failure) {
		boolean keep;
		try {
			keep = storedComplete.getAsBoolean();
		} catch (Throwable readFailure) {
			failure.addSuppressed(readFailure);
			keep = false;
		}

		if (keep) add(identifier);
		else remove(identifier);
	}

	/**
	 * Seeds this set from a store's persisted state when a library is opened over
	 * it: every stored identifier, taken to be complete for the model the store
	 * was last fully validated against. Recording that model lets the first
	 * {@link #revalidate(String, Predicate)} of the launch recognise an unchanged
	 * model and skip the costly scan, rather than re-reading every stored item to
	 * reconfirm completeness. A {@code null} {@code validatedModel} (a store with
	 * no marker, as written before the model was recorded) leaves the model
	 * unchecked, so the first refresh scans.
	 *
	 * @param identifiers    the stored identifiers to assume complete
	 * @param validatedModel the model the store was last validated against, or {@code null}
	 */
	void restore(Collection<String> identifiers, String validatedModel) {
		this.identifiers.addAll(identifiers);
		this.modelId = validatedModel;
	}

	/**
	 * Seeds this set from the given store when a library is opened over it: every
	 * stored identifier, under the combined validation key of the analysis versions
	 * the store was last fully validated against (see {@link #restore(Collection, String)}).
	 *
	 * @param store the store the library is opened over
	 */
	void restore(WaveDetailsStore store) {
		String[] validated = store.getValidatedAnalysisVersions();
		restore(store.allIdentifiers(),
				TagValidationKeys.validationKey(validated[0], validated[1], validated[2], validated[3]));
	}

	/**
	 * Records in the given store the feature model and analysis versions it was validated
	 * against, so a relaunch with all of them unchanged can skip re-reading every stored
	 * record. This is the counterpart of {@link #restore(WaveDetailsStore)}, invoked once
	 * an {@link AudioLibrary#refresh()} has fully drained.
	 *
	 * <p>The marker is recorded only when this set {@link #covers vouches} for every stored
	 * identifier under the combined {@code validationKey}. A stale record that could not be
	 * recomputed, or a refresh that drains after a newer one revalidated the set for another
	 * key, vouches for nothing; the marker is then cleared so the next launch rescans. The
	 * store flushes and tests this atomically with its writes (see
	 * {@link WaveDetailsStore#setValidatedModel(String, String, Predicate)}).</p>
	 *
	 * @param store         the store to record the marker in
	 * @param modelId       the feature model validated against, or {@code null}
	 * @param tagVersion    the tag version validated against, or {@code null}
	 * @param keyVersion    the key-estimator version validated against, or {@code null}
	 * @param tempoVersion  the tempo-estimator version validated against, or {@code null}
	 * @param validationKey the combined key this set was revalidated under
	 */
	void recordValidated(WaveDetailsStore store, String modelId, String tagVersion,
						 String keyVersion, String tempoVersion, String validationKey) {
		store.setValidatedModel(modelId, tagVersion, keyVersion, tempoVersion,
				ids -> covers(validationKey, ids));
	}

	/**
	 * Returns whether this set vouches for every one of {@code identifiers} under
	 * {@code modelId}: the set was last checked against that model, and contains
	 * each identifier. A set checked against another model — for example because
	 * a later refresh for a newer model has revalidated it — vouches for nothing
	 * under the old one, so a refresh that drains after the model has moved on
	 * cannot record its stale model as validated.
	 *
	 * @param modelId     the model to vouch under; {@code null} never matches
	 * @param identifiers the identifiers to vouch for
	 * @return true if every identifier is known complete for {@code modelId}
	 */
	boolean covers(String modelId, Collection<String> identifiers) {
		return modelId != null && modelId.equals(this.modelId) && this.identifiers.containsAll(identifiers);
	}

	/**
	 * Removes every identifier that fails {@code complete}, unless this set was
	 * already checked against {@code modelId}. Checking is costly (it reads each
	 * item), so it runs once per model rather than on every refresh.
	 *
	 * <p>The check, scan, removal, and publication of the new model are performed
	 * atomically: {@link AudioLibrary#refresh()} is public and may be invoked
	 * concurrently, and without this guarantee two overlapping refreshes could
	 * both observe the old model, both scan, and both return the same stale
	 * identifiers — enqueuing the same expensive recomputation work twice. The
	 * lock is uncontended in the common case because the method returns early
	 * once a model has been checked, and it never contends with the analysis
	 * worker, which adds through the lock-free backing set.</p>
	 *
	 * @param modelId  the current model, or {@code null} if there is none (no-op)
	 * @param complete whether the item with a given identifier is complete for that model
	 * @return the identifiers removed, so the caller can recompute them; empty
	 *         when there is no model or the set was already checked against it
	 */
	synchronized List<String> revalidate(String modelId, Predicate<String> complete) {
		if (modelId == null || modelId.equals(this.modelId)) return List.of();

		List<String> stale = unkept(complete);
		identifiers.removeAll(stale);
		this.modelId = modelId;
		return stale;
	}

	/**
	 * Returns a snapshot of the identifiers in this set that {@code kept} rejects.
	 * The set itself is not changed, so a caller can remove each one afterwards
	 * under whatever lock its record needs.
	 *
	 * @param kept whether the item with a given identifier stays
	 * @return the identifiers {@code kept} rejects
	 */
	List<String> unkept(Predicate<String> kept) {
		return new ArrayList<>(identifiers).stream().filter(kept.negate()).toList();
	}
}
