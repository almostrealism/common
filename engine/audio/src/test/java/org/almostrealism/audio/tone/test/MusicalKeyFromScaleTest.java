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

import org.almostrealism.audio.tone.MusicalKey;
import org.almostrealism.audio.tone.Scale;
import org.almostrealism.audio.tone.WesternChromatic;
import org.almostrealism.audio.tone.WesternChromaticSystem;
import org.almostrealism.audio.tone.WesternScales;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Covers reading a {@link Scale} back as a
 * {@link MusicalKey} ({@link MusicalKey#of}), the pitch-class lookup it rests on
 * ({@link org.almostrealism.audio.tone.PitchSystem#pitchClass(int)}), moving a
 * key by a number of pitch classes ({@link MusicalKey#transposedBy(int)}), and
 * finding the smallest such movement ({@link MusicalKey#nearestTransposition}).
 */
public class MusicalKeyFromScaleTest extends TestSuiteBase {

	/** The Western system. */
	private static final WesternChromaticSystem WESTERN = WesternChromaticSystem.INSTANCE;

	/** Every pitch class is recovered from its tonic at every octave the system can render. */
	@Test(timeout = 10000)
	public void pitchClassInvertsTonic() {
		for (int octave = 1; octave <= 7; octave++) {
			for (int c = 0; c < WESTERN.period(); c++) {
				Assert.assertEquals(c, WESTERN.pitchClass(WESTERN.tonic(c, octave).position()));
			}
		}

		Assert.assertEquals("A0 is pitch class 9 (C-origin)", 9, WESTERN.pitchClass(WesternChromatic.A0.position()));
	}

	/** A scale reads back as the key whose {@link MusicalKey#scale(int)} it is, at any octave. */
	@Test(timeout = 10000)
	public void scaleIsReadAsKey() {
		MusicalKey c = MusicalKey.of(WesternScales.major(WesternChromatic.C1, 1)).orElseThrow();
		Assert.assertEquals(0, c.tonicClass());
		Assert.assertEquals(WesternScales.majorShape(), c.scaleShape());
		Assert.assertNull("a read key is not an estimate", c.confidence());

		MusicalKey g = MusicalKey.of(WesternScales.minor(WesternChromatic.G1, 1)).orElseThrow();
		Assert.assertEquals(7, g.tonicClass());
		Assert.assertEquals(WesternScales.minorShape(), g.scaleShape());

		MusicalKey aMinor = MusicalKey.userSet(WESTERN, 9, WesternScales.minorShape());
		Assert.assertEquals(aMinor, MusicalKey.of(aMinor.scale(5)).orElseThrow());
	}

	/** No scale, or an empty one, is no key. */
	@Test(timeout = 10000)
	public void noScaleIsNoKey() {
		Assert.assertTrue(MusicalKey.of(null).isEmpty());

		Scale<WesternChromatic> empty = new Scale<>() {
			@Override
			public WesternChromatic valueAt(int position) { throw new IndexOutOfBoundsException(position); }

			@Override
			public int length() { return 0; }
		};
		Assert.assertTrue(MusicalKey.of(empty).isEmpty());
	}

	/**
	 * A scale in a non-Western system is read in that system; a system that offers no
	 * shapes gives a key whose mode is unknown.
	 */
	@Test(timeout = 10000)
	public void scaleIsReadInItsOwnSystem() {
		FixturePitchSystem other = new FixturePitchSystem(WESTERN.protoNumber() + 41, 19);
		MusicalKey key = MusicalKey.of(other.chromatic()).orElseThrow();
		Assert.assertEquals(other, key.system());
		Assert.assertEquals(0, key.tonicClass());
		Assert.assertNull(key.scaleShape());
	}

	/** Transposing moves the tonic, wraps at the period and keeps the shape and confidence. */
	@Test(timeout = 10000)
	public void transposedByMovesTheTonic() {
		MusicalKey aMinor = new MusicalKey(WESTERN, 9, WesternScales.minorShape(), 0.5);
		MusicalKey eMinor = aMinor.transposedBy(-5);
		Assert.assertEquals(new MusicalKey(WESTERN, 4, WesternScales.minorShape(), 0.5), eMinor);
		Assert.assertEquals(aMinor, aMinor.transposedBy(12));
		Assert.assertEquals(0, aMinor.transposedBy(3).tonicClass());
		Assert.assertTrue("E minor shares G major's notes",
				eMinor.sharesPitchClasses(MusicalKey.userSet(WESTERN, 7, WesternScales.majorShape())));
	}

	/** The nearest transposition is signed, prefers the smaller movement, and goes up on a tie. */
	@Test(timeout = 10000)
	public void nearestTranspositionIsTheSmallestMovement() {
		MusicalKey aMinor = MusicalKey.userSet(WESTERN, 9, WesternScales.minorShape());
		MusicalKey gMajor = MusicalKey.userSet(WESTERN, 7, WesternScales.majorShape());

		Assert.assertEquals("A minor moves down to E minor, G major's relative", -5,
				aMinor.nearestTransposition(gMajor::sharesPitchClasses).orElseThrow());
		Assert.assertEquals("no movement when the condition already holds", 0,
				aMinor.nearestTransposition(k -> true).orElseThrow());
		Assert.assertEquals("a tritone is as near up as down", 6,
				aMinor.nearestTransposition(k -> k.tonicClass() == 3).orElseThrow());
		Assert.assertEquals("of two that pass, the nearer", -2,
				aMinor.nearestTransposition(k -> k.tonicClass() == 0 || k.tonicClass() == 7).orElseThrow());
		Assert.assertTrue("no transposition passes",
				aMinor.nearestTransposition(k -> false).isEmpty());
	}

	/** Every pitch class of an odd, non-Western period is reachable, within half of it. */
	@Test(timeout = 10000)
	public void nearestTranspositionReachesEveryPitchClass() {
		FixturePitchSystem other = new FixturePitchSystem(WESTERN.protoNumber() + 41, 19);
		MusicalKey key = MusicalKey.userSet(other, 4, null);
		for (int c = 0; c < other.period(); c++) {
			int tonic = c;
			int steps = key.nearestTransposition(k -> k.tonicClass() == tonic).orElseThrow();
			Assert.assertEquals(tonic, key.transposedBy(steps).tonicClass());
			Assert.assertTrue(Math.abs(steps) <= 9);
		}
	}
}
