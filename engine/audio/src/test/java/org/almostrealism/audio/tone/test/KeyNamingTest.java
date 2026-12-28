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

package org.almostrealism.audio.tone.test;

import org.almostrealism.audio.tone.KeyNaming;
import org.almostrealism.audio.tone.MusicalKey;
import org.almostrealism.audio.tone.PitchSystem;
import org.almostrealism.audio.tone.ScaleShape;
import org.almostrealism.audio.tone.WesternChromaticSystem;
import org.almostrealism.audio.tone.WesternKeyNaming;
import org.almostrealism.audio.tone.WesternScales;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;

/**
 * Proves that naming is a pluggable layer over pitch-class identity, not part of
 * it: the <em>same</em> {@link MusicalKey} renders under two Western spellings
 * (sharps and flats) and under an entirely non-letter convention (a solfège
 * {@link KeyNaming} fixture), while its identity is unchanged throughout. This
 * covers the identity-versus-naming axis with no new pitch system.
 */
public class KeyNamingTest extends TestSuiteBase {

	/** C-origin pitch class of C. */
	private static final int C = 0;
	/** C-origin pitch class of F#. */
	private static final int F_SHARP = 6;

	/**
	 * A chromatic solfège naming over any pitch system — a convention that is not
	 * Western letters at all, proving the display layer is swappable.
	 */
	private static final class SolfegeNaming implements KeyNaming {
		/** Chromatic solfège syllables indexed by C-origin pitch class. */
		private static final String[] SYLLABLES =
				{"Do", "Di", "Re", "Ri", "Mi", "Fa", "Fi", "Sol", "Si", "La", "Li", "Ti"};

		@Override
		public String noteName(PitchSystem<?> system, int pitchClass) {
			return SYLLABLES[Math.floorMod(pitchClass, SYLLABLES.length)];
		}

		@Override
		public String name(MusicalKey key) {
			String tonic = noteName(key.system(), key.tonicClass());
			if (key.scaleShape() == null || key.scaleShape().name() == null) return tonic;
			return tonic + " " + key.scaleShape().name();
		}
	}

	/** The system's default naming spells letters with sharps. */
	@Test(timeout = 10000)
	public void defaultNamingIsWesternSharps() {
		KeyNaming naming = WesternChromaticSystem.INSTANCE.defaultNaming();
		Assert.assertTrue(naming instanceof WesternKeyNaming);
		Assert.assertEquals("C", naming.noteName(WesternChromaticSystem.INSTANCE, C));
		Assert.assertEquals("F#", naming.noteName(WesternChromaticSystem.INSTANCE, F_SHARP));
	}

	/** The flat spelling renders the same pitch class as its flat enharmonic. */
	@Test(timeout = 10000)
	public void flatSpellingIsAChoiceNotIdentity() {
		KeyNaming sharps = new WesternKeyNaming(WesternKeyNaming.Spelling.SHARPS);
		KeyNaming flats = new WesternKeyNaming(WesternKeyNaming.Spelling.FLATS);
		Assert.assertEquals("F#", sharps.noteName(WesternChromaticSystem.INSTANCE, F_SHARP));
		Assert.assertEquals("Gb", flats.noteName(WesternChromaticSystem.INSTANCE, F_SHARP));

		MusicalKey key = new MusicalKey(WesternChromaticSystem.INSTANCE, F_SHARP, WesternScales.minorShape(), 0.9);
		Assert.assertEquals("F# minor", sharps.name(key));
		Assert.assertEquals("Gb minor", flats.name(key));
	}

	/**
	 * One key, three conventions, one identity: the same {@link MusicalKey}
	 * renders as Western sharps, Western flats and solfège, proving the display
	 * name is never baked into the key.
	 */
	@Test(timeout = 10000)
	public void sameIdentityRendersUnderMultipleConventions() {
		MusicalKey cMajor = new MusicalKey(WesternChromaticSystem.INSTANCE, C, WesternScales.majorShape(), 0.5);

		KeyNaming sharps = new WesternKeyNaming(WesternKeyNaming.Spelling.SHARPS);
		KeyNaming solfege = new SolfegeNaming();

		Assert.assertEquals("C major", sharps.name(cMajor));
		Assert.assertEquals("Do major", solfege.name(cMajor));
		Assert.assertEquals("Do", solfege.noteName(WesternChromaticSystem.INSTANCE, C));

		// The two renderings describe one and the same key.
		MusicalKey sameKey = new MusicalKey(WesternChromaticSystem.INSTANCE, C, WesternScales.majorShape(), 0.5);
		Assert.assertEquals(cMajor, sameKey);
		Assert.assertEquals("naming did not alter identity", cMajor.tonicClass(), sameKey.tonicClass());
	}

	/**
	 * Every Western tonic abbreviates in both spellings: the tonic alone for major,
	 * the tonic plus {@code m} for minor, and the tonic alone when the mode is unknown.
	 */
	@Test(timeout = 10000)
	public void shortNamesForEveryWesternTonic() {
		String[] sharps = {"C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B"};
		String[] flats = {"C", "Db", "D", "Eb", "E", "F", "Gb", "G", "Ab", "A", "Bb", "B"};
		KeyNaming sharpNaming = new WesternKeyNaming(WesternKeyNaming.Spelling.SHARPS);
		KeyNaming flatNaming = new WesternKeyNaming(WesternKeyNaming.Spelling.FLATS);

		for (int pc = 0; pc < 12; pc++) {
			MusicalKey major = new MusicalKey(WesternChromaticSystem.INSTANCE, pc, WesternScales.majorShape(), 0.7);
			MusicalKey minor = new MusicalKey(WesternChromaticSystem.INSTANCE, pc, WesternScales.minorShape(), 0.7);
			MusicalKey unknown = MusicalKey.userSet(WesternChromaticSystem.INSTANCE, pc, null);

			Assert.assertEquals(sharps[pc], sharpNaming.shortName(major));
			Assert.assertEquals(sharps[pc] + "m", sharpNaming.shortName(minor));
			Assert.assertEquals(sharps[pc], sharpNaming.shortName(unknown));
			Assert.assertEquals(flats[pc], flatNaming.shortName(major));
			Assert.assertEquals(flats[pc] + "m", flatNaming.shortName(minor));
			Assert.assertEquals(flats[pc], flatNaming.shortName(unknown));
		}
	}

	/** A Western mode other than major or minor keeps its full name in the short form. */
	@Test(timeout = 10000)
	public void otherNamedModesKeepTheirFullName() {
		ScaleShape dorian = new ScaleShape(new int[] {2, 1, 2, 2, 2, 1, 2}, "dorian");
		MusicalKey key = MusicalKey.userSet(WesternChromaticSystem.INSTANCE, 2, dorian);
		Assert.assertEquals("D dorian", new WesternKeyNaming().shortName(key));
	}

	/** A naming that does not override the short name uses the full name. */
	@Test(timeout = 10000)
	public void shortNameDefaultsToFullName() {
		MusicalKey key = new MusicalKey(WesternChromaticSystem.INSTANCE, F_SHARP, WesternScales.minorShape(), 0.9);
		KeyNaming solfege = new SolfegeNaming();
		Assert.assertEquals("Fi minor", solfege.shortName(key));
	}

	/** The Western system offers major and minor, in that order, to a key chooser. */
	@Test(timeout = 10000)
	public void westernSystemOffersMajorAndMinor() {
		Assert.assertEquals(List.of(WesternScales.majorShape(), WesternScales.minorShape()),
				WesternChromaticSystem.INSTANCE.scaleShapes());
	}
}
