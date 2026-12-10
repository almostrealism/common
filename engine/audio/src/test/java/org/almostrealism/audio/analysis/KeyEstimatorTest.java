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

import org.almostrealism.audio.data.MusicalKey;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

/**
 * Tests for {@link KeyEstimator}: tonal cadences resolve to the right key, atonal and single-pitch
 * material resolves to no key, and confidence falls as noise is added.
 */
public class KeyEstimatorTest extends TestSuiteBase implements MusicalSignalFeatures, TestFeatures {

	/** The sample rate of the synthetic signals, in Hz. */
	private static final int SAMPLE_RATE = 22050;

	/** The length of the synthetic signals, in samples (about three seconds). */
	private static final int LENGTH = 3 * SAMPLE_RATE;

	/**
	 * Every major key's cadence resolves to that key: the right tonic and the major mode.
	 */
	@Test(timeout = 600000)
	public void majorKeysAreIdentified() {
		KeyEstimator estimator = new KeyEstimator(SAMPLE_RATE);
		for (int pc = 0; pc < 12; pc++) {
			MusicalKey key = estimator.estimate(keySignal(pc, true, SAMPLE_RATE, LENGTH), LENGTH);
			assertTrue("pitch class " + pc + " should resolve to a key", key != null);
			assertTrue("tonic for pitch class " + pc,
					key.tonic() == MusicalKey.Tonic.forNumber(pc + 1));
			assertTrue("mode for pitch class " + pc, key.mode() == MusicalKey.Mode.MAJOR);
		}
	}

	/**
	 * A representative set of minor keys resolves to the right tonic and the minor mode, including
	 * the relative-minor case that is the classic confusion of template matching (the harmonic-minor
	 * leading tone distinguishes it from its relative major).
	 */
	@Test(timeout = 600000)
	public void minorKeysAreIdentified() {
		KeyEstimator estimator = new KeyEstimator(SAMPLE_RATE);
		for (int pc : new int[] { 0, 3, 7, 9 }) {
			MusicalKey key = estimator.estimate(keySignal(pc, false, SAMPLE_RATE, LENGTH), LENGTH);
			assertTrue("pitch class " + pc + " should resolve to a key", key != null);
			assertTrue("tonic for pitch class " + pc,
					key.tonic() == MusicalKey.Tonic.forNumber(pc + 1));
			assertTrue("mode for pitch class " + pc, key.mode() == MusicalKey.Mode.MINOR);
		}
	}

	/**
	 * White noise has a flat chroma and therefore no key.
	 */
	@Test(timeout = 300000)
	public void noiseHasNoKey() {
		KeyEstimator estimator = new KeyEstimator(SAMPLE_RATE);
		assertTrue("noise should resolve to no key",
				estimator.estimate(whiteNoise(1, LENGTH), LENGTH) == null);
	}

	/**
	 * Silence has no chroma energy and therefore no key.
	 */
	@Test(timeout = 300000)
	public void silenceHasNoKey() {
		KeyEstimator estimator = new KeyEstimator(SAMPLE_RATE);
		assertTrue("silence should resolve to no key",
				estimator.estimate(cp(new PackedCollection(shape(LENGTH))), LENGTH) == null);
	}

	/**
	 * A single sustained pitch correlates almost equally with every key that contains it, so its
	 * margin is low and it resolves to no key.
	 */
	@Test(timeout = 300000)
	public void singlePitchHasNoKey() {
		KeyEstimator estimator = new KeyEstimator(SAMPLE_RATE);
		assertTrue("a single pitch should resolve to no key",
				estimator.estimate(tones(SAMPLE_RATE, LENGTH, BASE_MIDI), LENGTH) == null);
	}

	/**
	 * Adding an out-of-key tone to a tonal signal lowers the confidence of the estimate: the extra
	 * pitch class, which the key's profile penalises, both lowers the winning correlation and narrows
	 * its margin. A tritone above the tonic is used because it belongs to no common key built on the
	 * tonic, so it degrades the estimate without replacing the key.
	 */
	@Test(timeout = 600000)
	public void confidenceFallsWithOutOfKeyContent() {
		KeyEstimator estimator = new KeyEstimator(SAMPLE_RATE);
		MusicalKey clean = estimator.estimate(keySignal(0, false, SAMPLE_RATE, LENGTH), LENGTH);
		MusicalKey degraded = estimator.estimate(
				keySignal(0, false, SAMPLE_RATE, LENGTH)
						.add(tones(SAMPLE_RATE, LENGTH, BASE_MIDI + 6).multiply(c(0.6))), LENGTH);

		assertTrue(clean != null);
		assertTrue(degraded != null);
		assertTrue(clean.tonic() == MusicalKey.Tonic.C);
		assertTrue(clean.mode() == MusicalKey.Mode.MINOR);
		assertTrue("out-of-key content should lower confidence, clean=" + clean.confidence()
						+ " degraded=" + degraded.confidence(),
				degraded.confidence() < clean.confidence());
	}
}
