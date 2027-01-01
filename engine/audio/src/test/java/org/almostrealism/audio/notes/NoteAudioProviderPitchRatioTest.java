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

package org.almostrealism.audio.notes;

import org.almostrealism.audio.AudioTestFeatures;
import org.almostrealism.audio.data.WaveDataProvider;
import org.almostrealism.audio.tone.DefaultKeyboardTuning;
import org.almostrealism.audio.tone.KeyboardTuning;
import org.almostrealism.audio.tone.WesternChromatic;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Pins the target-to-root pitch ratio that {@link NoteAudioProvider} uses to size and
 * resample a note, and the ratio {@link KeyboardTuning#getRelativeFrequency} reports
 * for the same pair of keys. None of these tests evaluate audio; they check the
 * durations and frame counts the ratio produces.
 */
public class NoteAudioProviderPitchRatioTest extends TestSuiteBase implements AudioTestFeatures {

	/** Tolerance for comparing ratios and durations computed along different paths. */
	private static final double TOLERANCE = 1e-12;

	/**
	 * Creates a provider for the test sample with root C1 and the given tuning.
	 *
	 * @param tuning the tuning to install, or {@code null} for none
	 * @return the provider
	 */
	private NoteAudioProvider provider(KeyboardTuning tuning) {
		NoteAudioProvider note = NoteAudioProvider.create(getTestWavPath(), WesternChromatic.C1);
		note.setTuning(tuning);
		return note;
	}

	/**
	 * Returns the ratio of the G1 tone to the C1 tone under the default tuning.
	 *
	 * @return the expected pitch ratio for a G1 target against a C1 root
	 */
	private static double fifthAboveRoot() {
		KeyboardTuning tuning = new DefaultKeyboardTuning();
		return tuning.getTone(WesternChromatic.G1).asHertz()
				/ tuning.getTone(WesternChromatic.C1).asHertz();
	}

	/** The relative frequency of two keys is the ratio of their tones. */
	@Test(timeout = 10000)
	public void relativeFrequencyIsTargetOverRoot() {
		KeyboardTuning tuning = new DefaultKeyboardTuning();
		Assert.assertEquals(fifthAboveRoot(),
				tuning.getRelativeFrequency(WesternChromatic.C1, WesternChromatic.G1).asHertz(),
				TOLERANCE);
		Assert.assertEquals(2.0,
				tuning.getRelativeFrequency(WesternChromatic.C1, WesternChromatic.C2).asHertz(),
				TOLERANCE);
	}

	/** A missing target leaves the pitch unaltered. */
	@Test(timeout = 10000)
	public void relativeFrequencyOfNullTargetIsUnaltered() {
		KeyboardTuning tuning = new DefaultKeyboardTuning();
		Assert.assertEquals(1.0,
				tuning.getRelativeFrequency(WesternChromatic.C1, null).asHertz(), TOLERANCE);
	}

	/** A missing root leaves the pitch unaltered, as a missing target does. */
	@Test(timeout = 10000)
	public void relativeFrequencyOfNullRootIsUnaltered() {
		KeyboardTuning tuning = new DefaultKeyboardTuning();
		Assert.assertEquals(1.0,
				tuning.getRelativeFrequency(null, WesternChromatic.G1).asHertz(), TOLERANCE);
	}

	/** The duration of a note is the source duration shortened by the pitch ratio. */
	@Test(timeout = 30000)
	public void durationScalesByPitchRatio() {
		NoteAudioProvider note = provider(new DefaultKeyboardTuning());
		WaveDataProvider wave = note.getProvider();
		Assert.assertEquals(wave.getDuration(fifthAboveRoot()),
				note.getDuration(WesternChromatic.G1), TOLERANCE);
		Assert.assertEquals(wave.getDuration(), note.getDuration(null), TOLERANCE);
		Assert.assertEquals(wave.getDuration(1.0),
				note.getDuration(WesternChromatic.C1), TOLERANCE);
	}

	/** The frame count of a note's audio shrinks by the pitch ratio. */
	@Test(timeout = 30000)
	public void shapeScalesByPitchRatio() {
		NoteAudioProvider note = provider(new DefaultKeyboardTuning());
		WaveDataProvider wave = note.getProvider();
		Assert.assertEquals(wave.getCount(fifthAboveRoot(), note.getSampleRate()),
				note.getShape(new NoteAudioKey(WesternChromatic.G1, 0)).getTotalSize());
		Assert.assertEquals(wave.getCount(1.0, note.getSampleRate()),
				note.getShape(new NoteAudioKey(WesternChromatic.C1, 0)).getTotalSize());
	}

	/** The pitch ratio a provider reports is the ratio its tuning gives for its root. */
	@Test(timeout = 30000)
	public void pitchRatioMatchesTuning() {
		NoteAudioProvider note = provider(new DefaultKeyboardTuning());
		Assert.assertEquals(fifthAboveRoot(), note.getPitchRatio(WesternChromatic.G1), TOLERANCE);
		Assert.assertEquals(1.0, note.getPitchRatio(null), TOLERANCE);
	}

	/**
	 * A provider without a tuning plays its notes unaltered: the per-note duration and
	 * shape agree with the ratio of 1.0 the batched renderer has always used for it.
	 */
	@Test(timeout = 30000)
	public void providerWithoutTuningIsUnaltered() {
		NoteAudioProvider note = provider(null);
		WaveDataProvider wave = note.getProvider();
		Assert.assertEquals(1.0, note.getPitchRatio(WesternChromatic.G1), TOLERANCE);
		Assert.assertEquals(wave.getDuration(), note.getDuration(WesternChromatic.G1), TOLERANCE);
		Assert.assertEquals(wave.getCount(1.0, note.getSampleRate()),
				note.getShape(new NoteAudioKey(WesternChromatic.G1, 0)).getTotalSize());
	}

	/** A provider without a root plays its notes unaltered. */
	@Test(timeout = 30000)
	public void providerWithoutRootIsUnaltered() {
		NoteAudioProvider note = provider(new DefaultKeyboardTuning());
		note.setRoot(null);
		Assert.assertEquals(1.0, note.getPitchRatio(WesternChromatic.G1), TOLERANCE);
		Assert.assertEquals(note.getProvider().getCount(1.0, note.getSampleRate()),
				note.getShape(new NoteAudioKey(null, 0)).getTotalSize());
	}

	/** Changing the root releases the audio cached for the old one, and setting the same root keeps it. */
	@Test(timeout = 30000)
	public void changingTheRootReleasesCachedAudio() {
		NoteAudioProvider note = provider(new DefaultKeyboardTuning());
		note.getAudio(WesternChromatic.G1, 0).get().evaluate();
		Assert.assertEquals(1, note.getCachedAudioCount());

		note.setRoot(WesternChromatic.C1);
		Assert.assertEquals(1, note.getCachedAudioCount());

		note.setRoot(WesternChromatic.G1);
		Assert.assertEquals(0, note.getCachedAudioCount());
		Assert.assertEquals(1.0, note.getPitchRatio(WesternChromatic.G1), TOLERANCE);
	}
}
