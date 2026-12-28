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

package org.almostrealism.audio.data;

import java.util.Objects;

/**
 * The state of one estimated, person-correctable attribute of a {@link WaveDetails} (its key or
 * its tempo): the {@link OverridableValue} slots, the estimator version the computed slot was
 * produced under, and a revision counting changes to the person's correction.
 *
 * <p>Every change is made under this object's lock, so an analysis job writing the computed slot
 * and a person writing the correction never lose each other's change, even when (in a library with
 * no store) they share one record. The revision lets a writer that started earlier tell that the
 * correction changed meanwhile:</p>
 * <ul>
 *   <li>{@link #correct} advances it only when the correction actually changes, and clears the
 *       estimator version when it removes a correction, so the next pass re-estimates;</li>
 *   <li>{@link #estimated} writes an estimate only when the revision is still the one the
 *       estimator saw before it ran;</li>
 *   <li>{@link #copyCorrectionFrom} carries a stored record's correction onto a job's copy, and
 *       also its version and revision when the two revisions differ; when the two copies do not
 *       share one record history it takes the stored revision, and the stored version unless the job
 *       estimated the attribute itself and the correction has not changed since the job read its copy
 *       (a replacement {@linkplain #restart continues} the revision of the record it replaced).</li>
 * </ul>
 *
 * @param <T> the type of the attribute's value
 */
public final class EstimatedValue<T> {
	/** The computed and user slots. */
	private volatile OverridableValue<T> value = OverridableValue.empty();

	/** The estimator version the computed slot was produced under; empty when never estimated. */
	private volatile String estimatorVersion = "";

	/** Counts changes to the correction (set, set to none, or removed). */
	private volatile int revision;

	/**
	 * Whether {@link #estimated} produced the current version on this copy since the copy was last
	 * merged with a stored record ({@link #copyCorrectionFrom}), rather than the version being read
	 * with the copy. Not persisted: a decoded copy has made no estimate of its own.
	 */
	private boolean freshEstimate;

	/**
	 * Returns the computed and user slots.
	 *
	 * @return the slots, never {@code null}
	 */
	public OverridableValue<T> value() { return value; }

	/**
	 * Returns the estimator version the computed slot was produced under.
	 *
	 * @return the version, or an empty string when never estimated
	 */
	public String estimatorVersion() { return estimatorVersion; }

	/**
	 * Returns how many times the correction has changed.
	 *
	 * @return the correction revision
	 */
	public int revision() { return revision; }

	/**
	 * Replaces the computed slot, leaving the correction untouched.
	 *
	 * @param computed the computed value, or {@code null} to clear it
	 */
	public synchronized void setComputed(T computed) { value = value.withComputed(computed); }

	/**
	 * Sets the estimator version the computed slot was produced under.
	 *
	 * @param version the version ({@code null} is stored as an empty string)
	 */
	public synchronized void setEstimatorVersion(String version) {
		estimatorVersion = version == null ? "" : version;
		freshEstimate = false;
	}

	/**
	 * Restores a persisted correction revision.
	 *
	 * @param revision the revision
	 */
	public synchronized void setRevision(int revision) { this.revision = revision; }

	/**
	 * Starts a new record history for this attribute, continuing from the revision of the record it
	 * replaces. This record's own revision counted changes to a record built elsewhere, which say nothing
	 * to a job holding a copy of the replaced record; continuing the replaced record's revision instead
	 * keeps every correction change made since such a job read its copy visible to it
	 * ({@link #copyCorrectionFrom}), including one made to the replaced record just before the
	 * replacement, whose removal asked for a re-estimation.
	 *
	 * @param replacedRevision the revision of the replaced record's attribute, or {@code 0} when no
	 *                         record was replaced
	 */
	public synchronized void restart(int replacedRevision) { revision = replacedRevision; }

	/**
	 * Assigns the person's correction. Nothing changes, and the revision does not advance, when
	 * the correction is already the one given (including removing a correction that is not there).
	 * Removing a correction clears the estimator version so the next pass re-estimates.
	 *
	 * @param correction a value or {@linkplain ValueOption#none() none}, or {@code null} to remove
	 *                   the correction
	 * @return whether the correction changed
	 */
	public synchronized boolean correct(ValueOption<T> correction) {
		if (Objects.equals(value.user(), correction)) return false;
		if (correction == null) {
			estimatorVersion = "";
			freshEstimate = false;
		}

		value = value.withUser(correction);
		revision++;
		return true;
	}

	/**
	 * Writes an estimate and the version it was produced under, unless the correction changed
	 * after the estimator read {@code expectedRevision}: an estimate begun before a correction was
	 * set and removed again must not mark the attribute current, because the removal asked for a
	 * fresh estimate.
	 *
	 * @param computed         the estimate, or {@code null} when none was found
	 * @param version          the estimator version
	 * @param expectedRevision the {@link #revision()} read before the estimator ran
	 * @return whether the estimate was written
	 */
	public synchronized boolean estimated(T computed, String version, int expectedRevision) {
		if (revision != expectedRevision) return false;
		value = value.withComputed(computed);
		estimatorVersion = version == null ? "" : version;
		freshEstimate = true;
		return true;
	}

	/**
	 * Carries the correction of {@code stored} onto this attribute, keeping this attribute's
	 * computed slot. When the revisions differ, or only one of the two has a correction, the
	 * stored estimator version and revision are carried too: the correction changed after this
	 * copy was read, and a removal in between cleared the version this copy may still hold.
	 *
	 * <p>When the two do not share one record history (the stored record replaced the one this copy
	 * was read from), the stored revision is always taken, and so is the stored estimator version unless
	 * this copy {@linkplain #estimated estimated} the attribute itself since it was last merged and the
	 * stored revision is still the one this copy holds: a fresh estimate of the same audio is current,
	 * while a version merely read with the replaced record may be one the replacement's history cleared.
	 * A replacement continues the revision of the record it replaced ({@link #restart}), so a stored
	 * revision other than this copy's means the correction changed after this copy was read, in the
	 * replaced record's history or the replacement's, and a removal there asked for a re-estimation
	 * that the fresh estimate must not mask.</p>
	 *
	 * <p>{@code stored} may be this same attribute (a library with no store shares one record with its
	 * jobs); nothing is carried then, and the merge only ends this attribute's fresh estimate, under one
	 * hold of its lock so a correction made concurrently is never rolled back.</p>
	 *
	 * <p>{@code keepFresh} is {@code false} when the stored record was inserted with no record before it
	 * after this copy was read: its revision restarted from zero, so an equal revision is no evidence that
	 * the correction did not change, and the stored version is taken even over a fresh estimate.</p>
	 *
	 * @param stored      the stored record's attribute
	 * @param sameHistory whether this copy and {@code stored} come from the same record history
	 *                    (the record was not replaced in between); revisions are only comparable then
	 * @param keepFresh   whether a fresh estimate may be kept over a stored record of another history
	 */
	public void copyCorrectionFrom(EstimatedValue<T> stored, boolean sameHistory, boolean keepFresh) {
		if (stored == this) {
			synchronized (this) {
				freshEstimate = false;
			}

			return;
		}

		OverridableValue<T> storedValue;
		String storedVersion;
		int storedRevision;

		// Read the stored state consistently first, so the two locks are never held together
		synchronized (stored) {
			storedValue = stored.value;
			storedVersion = stored.estimatorVersion;
			storedRevision = stored.revision;
		}

		synchronized (this) {
			boolean changed = revision != storedRevision || value.isUserSet() != storedValue.isUserSet();
			boolean fresh = keepFresh && freshEstimate && storedRevision == revision;
			if (sameHistory ? changed : !fresh) estimatorVersion = storedVersion;
			if (!sameHistory || changed) revision = storedRevision;

			freshEstimate = false;
			value = value.withUserCorrectionOf(storedValue);
		}
	}
}
