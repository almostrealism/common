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
import org.almostrealism.audio.tone.ScaleShape;
import org.almostrealism.audio.tone.WesternChromaticSystem;
import org.almostrealism.audio.tone.WesternScales;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Covers the key helpers display and filtering use: a confidence-free identity
 * that groups estimates of one key, the pitch-class set behind "relative keys",
 * and the defaults a non-12-tone system relies on.
 */
public class MusicalKeyIdentityTest extends TestSuiteBase {

	/** The Western system. */
	private static final WesternChromaticSystem WESTERN = WesternChromaticSystem.INSTANCE;

	/** C-origin pitch class of C. */
	private static final int C = 0;
	/** C-origin pitch class of A. */
	private static final int A = 9;

	/** Two estimates of A minor at different confidences share one identity and group together. */
	@Test(timeout = 10000)
	public void identityIgnoresConfidence() {
		MusicalKey low = new MusicalKey(WESTERN, A, WesternScales.minorShape(), 0.3);
		MusicalKey high = new MusicalKey(WESTERN, A, WesternScales.minorShape(), 0.9);
		MusicalKey user = MusicalKey.userSet(WESTERN, A, WesternScales.minorShape());

		Assert.assertNotEquals("record equality includes confidence", low, high);
		Assert.assertEquals(low.withoutConfidence(), high.withoutConfidence());
		Assert.assertTrue(low.sameKey(high));
		Assert.assertTrue(low.sameKey(user));
		Assert.assertSame("a key with no confidence is its own identity", user, user.withoutConfidence());

		Map<MusicalKey, Integer> counts = new HashMap<>();
		for (MusicalKey key : List.of(low, high, user)) counts.merge(key.withoutConfidence(), 1, Integer::sum);
		Assert.assertEquals(1, counts.size());
		Assert.assertEquals(Integer.valueOf(3), counts.values().iterator().next());
	}

	/** The advisory scale name does not split an identity; a different mode or tonic does. */
	@Test(timeout = 10000)
	public void identityFollowsIntervalsNotName() {
		ScaleShape unnamedMinor = new ScaleShape(new int[] {2, 1, 2, 2, 1, 2, 2}, null);
		MusicalKey named = new MusicalKey(WESTERN, A, WesternScales.minorShape(), 0.5);
		MusicalKey unnamed = new MusicalKey(WESTERN, A, unnamedMinor, 0.7);

		Assert.assertTrue(named.sameKey(unnamed));
		Assert.assertFalse(named.sameKey(new MusicalKey(WESTERN, A, WesternScales.majorShape(), 0.5)));
		Assert.assertFalse(named.sameKey(new MusicalKey(WESTERN, C, WesternScales.minorShape(), 0.5)));
		Assert.assertFalse(named.sameKey(MusicalKey.userSet(WESTERN, A, null)));
		Assert.assertFalse(named.sameKey(null));
	}

	/** A minor and C major use the same seven pitch classes; A major does not. */
	@Test(timeout = 10000)
	public void relativeKeysSharePitchClasses() {
		MusicalKey aMinor = new MusicalKey(WESTERN, A, WesternScales.minorShape(), 0.6);
		MusicalKey cMajor = new MusicalKey(WESTERN, C, WesternScales.majorShape(), 0.8);
		MusicalKey aMajor = new MusicalKey(WESTERN, A, WesternScales.majorShape(), 0.8);

		Assert.assertEquals(Set.of(0, 2, 4, 5, 7, 9, 11), cMajor.pitchClasses());
		Assert.assertEquals(cMajor.pitchClasses(), aMinor.pitchClasses());
		Assert.assertTrue(aMinor.sharesPitchClasses(cMajor));
		Assert.assertTrue(cMajor.sharesPitchClasses(aMinor));
		Assert.assertFalse(aMinor.sharesPitchClasses(aMajor));
	}

	/** A key whose mode is unknown has no pitch-class set and shares it with nothing. */
	@Test(timeout = 10000)
	public void tonicOnlyKeyHasNoPitchClasses() {
		MusicalKey tonicOnly = MusicalKey.userSet(WESTERN, C, null);
		Assert.assertTrue(tonicOnly.pitchClasses().isEmpty());
		Assert.assertFalse(tonicOnly.sharesPitchClasses(tonicOnly));
	}

	/**
	 * A 19-tone fixture system works with every default: pitch classes wrap at its own
	 * period, keys in it share pitch classes with keys in it only, its naming's short
	 * name falls back to the full name, and it offers no scale shapes.
	 */
	@Test(timeout = 10000)
	public void nonTwelveToneSystemUsesTheDefaults() {
		FixturePitchSystem nineteen = new FixturePitchSystem(9019, 19);
		ScaleShape shape = new ScaleShape(new int[] {3, 3, 2, 3, 3, 3, 2}, null);

		MusicalKey key = new MusicalKey(nineteen, 17, shape, 0.5);
		Assert.assertEquals(Set.of(17, 1, 4, 6, 9, 12, 15), key.pitchClasses());

		MusicalKey rotated = new MusicalKey(nineteen, 4, new ScaleShape(new int[] {2, 3, 3, 3, 2, 3, 3}, null), null);
		Assert.assertTrue(key.sharesPitchClasses(rotated));

		MusicalKey western = new MusicalKey(WESTERN, 4, WesternScales.majorShape(), null);
		Assert.assertFalse("keys in different systems never share pitch classes", key.sharesPitchClasses(western));

		KeyNaming naming = nineteen.defaultNaming();
		Assert.assertEquals(naming.name(key), naming.shortName(key));
		Assert.assertEquals("x17", naming.shortName(key));
		Assert.assertTrue(nineteen.scaleShapes().isEmpty());
	}
}
