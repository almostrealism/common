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

import org.almostrealism.audio.tone.MusicalKey;
import org.almostrealism.audio.tone.WesternScales;
import org.almostrealism.collect.CollectionProducer;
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
			assertTrue("tonic for pitch class " + pc, key.tonicClass() == pc);
			assertTrue("mode for pitch class " + pc, isMajor(key));
			assertTrue("tonic for pitch class " + pc,
					key.tonicClass() == pc);
			assertTrue("mode for pitch class " + pc, WesternScales.majorShape().equals(key.scaleShape()));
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
					key.tonicClass() == pc);
			assertTrue("mode for pitch class " + pc, WesternScales.minorShape().equals(key.scaleShape()));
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
	 * The silence gate reads the mean-square level of the signal: four unit sinusoids have a level
	 * of {@code 4 * 0.5 = 2}, and scaling the signal scales that level by the square of the gain.
	 */
	@Test(timeout = 600000)
	public void silenceGateReadsSignalLevel() {
		KeyEstimator estimator = new KeyEstimator(SAMPLE_RATE);
		double full = estimator.scores(keySignal(0, true, SAMPLE_RATE, LENGTH), LENGTH)[0];
		double quiet = estimator.scores(keySignal(0, true, SAMPLE_RATE, LENGTH).multiply(c(0.01)), LENGTH)[0];
		assertEquals(2.0, full, 0.05);
		assertEquals(2.0e-4, quiet, 5.0e-6);
	}

	/**
	 * A quiet tonal signal, about &minus;57&nbsp;dBFS RMS and so above the silence floor, resolves to
	 * the same key with the same confidence as the full-level signal: the correlations do not depend
	 * on the gain.
	 */
	@Test(timeout = 600000)
	public void quietTonalSignalKeepsItsKey() {
		KeyEstimator estimator = new KeyEstimator(SAMPLE_RATE);
		MusicalKey loud = estimator.estimate(keySignal(7, true, SAMPLE_RATE, LENGTH), LENGTH);
		MusicalKey quiet = estimator.estimate(
				keySignal(7, true, SAMPLE_RATE, LENGTH).multiply(c(0.001)), LENGTH);

		assertTrue(loud != null);
		assertTrue("a -57 dBFS tonal signal should still resolve to a key", quiet != null);
		assertTrue(quiet.tonicClass() == 7);
		assertTrue(WesternScales.majorShape().equals(quiet.scaleShape()));
		assertEquals(loud.confidence(), quiet.confidence(), 0.01);
	}

	/**
	 * A tonal signal below the silence floor (about &minus;97&nbsp;dBFS RMS) resolves to no key even
	 * though its chroma, being gain-independent once normalized, would otherwise name the key.
	 */
	@Test(timeout = 600000)
	public void signalBelowSilenceFloorHasNoKey() {
		KeyEstimator estimator = new KeyEstimator(SAMPLE_RATE);
		CollectionProducer faint = keySignal(7, true, SAMPLE_RATE, LENGTH).multiply(c(1.0e-5));
		assertTrue(estimator.scores(faint, LENGTH)[0] < KeyEstimator.SILENCE_FLOOR);
		assertTrue("a signal below the silence floor should resolve to no key",
				estimator.estimate(faint, LENGTH) == null);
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
		assertTrue(clean.tonicClass() == 0);
		assertTrue(WesternScales.minorShape().equals(clean.scaleShape()));
		assertTrue("out-of-key content should lower confidence, clean=" + clean.confidence()
						+ " degraded=" + degraded.confidence(),
				degraded.confidence() < clean.confidence());
	}

	/**
	 * {@link KeyProfile#qualify} leaves the version of the default profile unchanged, so records
	 * estimated before profiles were distinguished stay current, and gives every other profile a
	 * distinct version; {@link KeyEstimator#getVersion()} reports the version qualified by the
	 * estimator's own profile.
	 */
	@Test(timeout = 300000)
	public void versionIsQualifiedByProfile() {
		assertTrue(KeyProfile.DEFAULT == KeyProfile.KRUMHANSL_KESSLER);
		assertTrue(KeyEstimator.VERSION.equals(KeyProfile.KRUMHANSL_KESSLER.qualify(KeyEstimator.VERSION)));
		assertTrue((KeyEstimator.VERSION + "-temperley").equals(KeyProfile.TEMPERLEY.qualify(KeyEstimator.VERSION)));
		assertTrue("other".equals(KeyProfile.DEFAULT.qualify("other")));

		assertTrue(KeyEstimator.VERSION.equals(new KeyEstimator(SAMPLE_RATE).getVersion()));
		assertTrue((KeyEstimator.VERSION + "-temperley").equals(
				new KeyEstimator(SAMPLE_RATE, KeyProfile.TEMPERLEY).getVersion()));
	}

	/**
	 * Returns whether a key's scale shape is the Western major shape.
	 *
	 * @param key the key
	 * @return true if the key is in a major mode
	 */
	private static boolean isMajor(MusicalKey key) {
		return WesternScales.majorShape().equals(key.scaleShape());
	}

	/**
	 * Returns whether a key's scale shape is the Western minor shape.
	 *
	 * @param key the key
	 * @return true if the key is in a minor mode
	 */
	private static boolean isMinor(MusicalKey key) {
		return WesternScales.minorShape().equals(key.scaleShape());
	}
}
