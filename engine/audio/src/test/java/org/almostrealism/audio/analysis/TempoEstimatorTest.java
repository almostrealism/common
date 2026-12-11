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

import org.almostrealism.audio.data.Tempo;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

/**
 * Tests for {@link TempoEstimator}: click tracks resolve to the right tempo within tolerance,
 * whole-bar loops snap to the exact tempo, and one-shots, silence and noise resolve to no tempo.
 */
public class TempoEstimatorTest extends TestSuiteBase implements MusicalSignalFeatures, TestFeatures {

	/** The sample rate of the synthetic signals, in Hz. */
	private static final int SAMPLE_RATE = 22050;

	/** The accuracy-1 tolerance: an estimate within this fraction of the truth is correct. */
	private static final double TOLERANCE = 0.02;

	/**
	 * Click tracks at a range of tempos resolve to that tempo within the accuracy-1 tolerance,
	 * without an octave error.
	 */
	@Test(timeout = 600000)
	public void clickTracksAreIdentified() {
		TempoEstimator estimator = new TempoEstimator(SAMPLE_RATE);
		for (double bpm : new double[] { 90.0, 120.0, 150.0 }) {
			int length = (int) (6.0 * SAMPLE_RATE);
			Tempo tempo = estimator.estimate(clickTrack(bpm, SAMPLE_RATE, length), length);
			assertTrue(bpm + " BPM click track should resolve to a tempo", tempo != null);
			assertTrue("estimate " + tempo.bpm() + " should be within 2% of " + bpm,
					Math.abs(tempo.bpm() - bpm) <= TOLERANCE * bpm);
		}
	}

	/**
	 * A whole-bar loop snaps to the exact tempo its duration implies: an eight-beat (two-bar) click
	 * track of exactly four seconds is 120&nbsp;BPM to within a small fraction of a BPM.
	 */
	@Test(timeout = 300000)
	public void wholeBarLoopSnapsToExactTempo() {
		TempoEstimator estimator = new TempoEstimator(SAMPLE_RATE);
		int length = (int) (4.0 * SAMPLE_RATE);
		Tempo tempo = estimator.estimate(clickTrack(120.0, SAMPLE_RATE, length), length);
		assertTrue("whole-bar loop should resolve to a tempo", tempo != null);
		assertTrue("whole-bar loop should snap close to 120 BPM, got " + tempo.bpm(),
				Math.abs(tempo.bpm() - 120.0) <= 0.5);
	}

	/**
	 * A one-shot shorter than two seconds has no steady pulse and resolves to no tempo.
	 */
	@Test(timeout = 300000)
	public void oneShotHasNoTempo() {
		TempoEstimator estimator = new TempoEstimator(SAMPLE_RATE);
		int length = (int) (0.5 * SAMPLE_RATE);
		assertTrue("a one-shot should resolve to no tempo",
				estimator.estimate(oneShot(SAMPLE_RATE, length), length) == null);
	}

	/**
	 * Silence has no onsets and resolves to no tempo.
	 */
	@Test(timeout = 300000)
	public void silenceHasNoTempo() {
		TempoEstimator estimator = new TempoEstimator(SAMPLE_RATE);
		int length = 3 * SAMPLE_RATE;
		assertTrue("silence should resolve to no tempo",
				estimator.estimate(cp(new PackedCollection(shape(length))), length) == null);
	}

	/**
	 * Unpitched noise has no periodic pulse and resolves to no tempo.
	 */
	@Test(timeout = 300000)
	public void noiseHasNoTempo() {
		TempoEstimator estimator = new TempoEstimator(SAMPLE_RATE);
		int length = 3 * SAMPLE_RATE;
		assertTrue("noise should resolve to no tempo",
				estimator.estimate(whiteNoise(3, length), length) == null);
	}
}
