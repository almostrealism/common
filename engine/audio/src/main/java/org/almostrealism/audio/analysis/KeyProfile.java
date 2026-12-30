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

package org.almostrealism.audio.analysis;

import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducer;

import java.util.Locale;

/**
 * A pair of probe-tone profiles&mdash;one for the major mode, one for the minor&mdash;used as
 * the templates a chroma vector is correlated against to estimate a musical key. Each profile is
 * twelve weights, indexed by scale degree: index {@code 0} is the tonic, {@code 1} the minor
 * second, and so on up to {@code 11}, the major seventh. The weights are relative perceptual
 * stabilities and carry no absolute scale.
 *
 * <p>{@link #major()} and {@link #minor()} return the profiles as twelve-element producers built
 * directly from their literal weights, so the {@link KeyEstimator} can rotate them through the
 * twelve tonics and normalise them into its key template entirely as a computation graph, rather
 * than uploading a host-computed table.</p>
 *
 * <p>{@link #KRUMHANSL_KESSLER} is the default: the published Krumhansl&ndash;Kessler probe-tone
 * profiles, the usual baseline for template-matching key estimation. {@link #TEMPERLEY} is the
 * Kostka&ndash;Payne corpus variant from Temperley's work, offered so the estimator's accuracy on
 * the two can be compared by changing one constant.</p>
 *
 * @author Michael Murray
 */
public enum KeyProfile implements CollectionFeatures {
	/**
	 * The Krumhansl&ndash;Kessler probe-tone profiles, the default and the standard baseline for
	 * key template matching.
	 */
	KRUMHANSL_KESSLER {
		@Override
		public CollectionProducer major() {
			return cp(pack(6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88));
		}

		@Override
		public CollectionProducer minor() {
			return cp(pack(6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17));
		}
	},

	/**
	 * Temperley's Kostka&ndash;Payne profiles, an alternative tuned on a corpus of common-practice
	 * tonal music.
	 */
	TEMPERLEY {
		@Override
		public CollectionProducer major() {
			return cp(pack(5.0, 2.0, 3.5, 2.0, 4.5, 4.0, 2.0, 4.5, 2.0, 3.5, 1.5, 4.0));
		}

		@Override
		public CollectionProducer minor() {
			return cp(pack(5.0, 2.0, 3.5, 4.5, 2.0, 4.0, 2.0, 4.5, 3.5, 2.0, 1.5, 4.0));
		}
	};

	/** The number of pitch classes in twelve-tone equal temperament. */
	public static final int PITCH_CLASSES = 12;

	/** The number of keys: twelve tonics in each of two modes. */
	public static final int KEYS = 24;

	/** The profile a {@link KeyEstimator} uses unless it is given another. */
	public static final KeyProfile DEFAULT = KRUMHANSL_KESSLER;

	/**
	 * Qualifies a key estimator's version with this profile, so that keys estimated under different
	 * profiles never share a version and a change of profile re-estimates them. The
	 * {@link #DEFAULT default} profile leaves the version unchanged, because the unqualified version
	 * has always identified its results; any other profile appends {@code -} and its name in lower
	 * case, which contains no control character and so is safe in a validation marker.
	 *
	 * @param version the estimator's version, independent of the profile
	 * @return the version identifying estimates made with this profile
	 */
	public String qualify(String version) {
		return this == DEFAULT ? version : version + "-" + name().toLowerCase(Locale.ROOT);
	}

	/**
	 * Returns the major-mode profile as a twelve-element producer, indexed by scale degree from the
	 * tonic.
	 *
	 * @return the major weights
	 */
	public abstract CollectionProducer major();

	/**
	 * Returns the minor-mode profile as a twelve-element producer, indexed by scale degree from the
	 * tonic.
	 *
	 * @return the minor weights
	 */
	public abstract CollectionProducer minor();

	/**
	 * Builds this profile's constant {@code [24, 12]} correlation template: each mode profile rotated
	 * through the twelve tonics, every row mean-centred and scaled to unit norm, so a mean-centred
	 * unit-norm chroma vector times it is twenty-four Pearson correlations. Rows {@code 0..11} are the
	 * major keys with tonic pitch classes C through B, rows {@code 12..23} the minor keys in the same
	 * order. The whole table is produced by the computation graph from the profile's literal weights,
	 * never uploaded as a host-computed array.
	 *
	 * @return the {@code [24, 12]} template as a computation graph
	 */
	public CollectionProducer template() {
		return concat(rotations(major()), rotations(minor()))
				.reshape(shape(KEYS, PITCH_CLASSES));
	}

	/**
	 * Rotates a twelve-element profile through the twelve tonics and normalises each rotation. Row
	 * {@code t} is the profile shifted so its tonic lands on pitch class {@code t}, mean-centred and
	 * scaled to unit norm.
	 *
	 * @param base the twelve profile weights
	 * @return the {@code [12, 12]} matrix of normalised rotations
	 */
	private CollectionProducer rotations(CollectionProducer base) {
		int n = PITCH_CLASSES;
		CollectionProducer flat = integers(0, n * n);
		CollectionProducer tonic = floor(flat.divide(c((double) n)));
		CollectionProducer pitchClass = mod(flat, c((double) n));
		CollectionProducer index = mod(pitchClass.subtract(tonic).add(c((double) n)), c((double) n));

		CollectionProducer rotated = c(shape(n * n), base.reshape(shape(n)), index).reshape(shape(n, n));
		CollectionProducer rowMean = rotated.sum(1).divide(c((double) n)).reshape(shape(n, 1));
		CollectionProducer centered = rotated.subtract(rowMean);
		CollectionProducer rowNorm = sqrt(centered.multiply(centered).sum(1)).reshape(shape(n, 1));
		return centered.divide(rowNorm.add(c(1e-12)));
	}
}
