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
import org.almostrealism.audio.tone.ScaleShape;
import org.almostrealism.audio.tone.WesternChromaticSystem;
import org.almostrealism.audio.tone.WesternScales;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Covers the natural order of {@link MusicalKey}s ({@link MusicalKey#ORDER}) and
 * matching a key whose mode is unknown
 * ({@link MusicalKey#matchesAllowingUnknownMode(MusicalKey)}).
 */
public class MusicalKeyMatchingTest extends TestSuiteBase {

	/** The Western system. */
	private static final WesternChromaticSystem WESTERN = WesternChromaticSystem.INSTANCE;

	/** C-origin pitch class of C. */
	private static final int C = 0;
	/** C-origin pitch class of A. */
	private static final int A = 9;

	/** Keys sort by pitch system, then tonic, then scale, with an unknown scale first. */
	@Test(timeout = 10000)
	public void orderIsSystemThenTonicThenScale() {
		FixturePitchSystem other = new FixturePitchSystem(WESTERN.protoNumber() + 1, 12);
		MusicalKey cUnknown = MusicalKey.userSet(WESTERN, C, null);
		MusicalKey cMinor = new MusicalKey(WESTERN, C, WesternScales.minorShape(), 0.4);
		MusicalKey cMajor = new MusicalKey(WESTERN, C, WesternScales.majorShape(), 0.9);
		MusicalKey aMinor = new MusicalKey(WESTERN, A, WesternScales.minorShape(), 0.2);
		MusicalKey otherC = MusicalKey.userSet(other, C, null);

		List<MusicalKey> keys = new ArrayList<>(List.of(otherC, aMinor, cMajor, cUnknown, cMinor));
		keys.sort(MusicalKey.ORDER);

		// Major's intervals {2, 2, 1, ...} sort after minor's {2, 1, 2, ...}
		Assert.assertEquals(List.of(cUnknown, cMinor, cMajor, aMinor, otherC), keys);
	}

	/** The order ignores confidence and the advisory scale name. */
	@Test(timeout = 10000)
	public void orderIgnoresConfidenceAndScaleName() {
		ScaleShape unnamedMinor = new ScaleShape(new int[] {2, 1, 2, 2, 1, 2, 2}, null);
		MusicalKey named = new MusicalKey(WESTERN, A, WesternScales.minorShape(), 0.3);
		MusicalKey unnamed = new MusicalKey(WESTERN, A, unnamedMinor, 0.8);

		Assert.assertEquals(0, MusicalKey.ORDER.compare(named, unnamed));
	}

	/** A key whose mode is unknown matches every key with its tonic in its system, either way round. */
	@Test(timeout = 10000)
	public void unknownModeMatchesSameTonic() {
		MusicalKey aUnknown = MusicalKey.userSet(WESTERN, A, null);
		MusicalKey aMinor = new MusicalKey(WESTERN, A, WesternScales.minorShape(), 0.6);
		MusicalKey aMajor = new MusicalKey(WESTERN, A, WesternScales.majorShape(), 0.6);

		Assert.assertTrue(aUnknown.matchesAllowingUnknownMode(aMinor));
		Assert.assertTrue(aMinor.matchesAllowingUnknownMode(aUnknown));
		Assert.assertTrue(aMajor.matchesAllowingUnknownMode(aUnknown));
		Assert.assertTrue("two unknown modes on one tonic match",
				aUnknown.matchesAllowingUnknownMode(new MusicalKey(WESTERN, A, null, 0.5)));
		Assert.assertFalse("a different tonic does not match",
				aUnknown.matchesAllowingUnknownMode(MusicalKey.userSet(WESTERN, C, WesternScales.majorShape())));
	}

	/** Known keys match only the same key; relative keys and other systems do not match. */
	@Test(timeout = 10000)
	public void knownModesMatchOnlyTheSameKey() {
		MusicalKey aMinor = new MusicalKey(WESTERN, A, WesternScales.minorShape(), 0.6);
		MusicalKey cMajor = new MusicalKey(WESTERN, C, WesternScales.majorShape(), 0.6);

		Assert.assertTrue("confidence is ignored",
				aMinor.matchesAllowingUnknownMode(MusicalKey.userSet(WESTERN, A, WesternScales.minorShape())));
		Assert.assertFalse("another mode on the tonic does not match",
				aMinor.matchesAllowingUnknownMode(MusicalKey.userSet(WESTERN, A, WesternScales.majorShape())));
		Assert.assertFalse("a relative key does not match", aMinor.matchesAllowingUnknownMode(cMajor));
		Assert.assertFalse(aMinor.matchesAllowingUnknownMode(null));

		FixturePitchSystem other = new FixturePitchSystem(WESTERN.protoNumber() + 1, 12);
		Assert.assertFalse("another system does not match",
				MusicalKey.userSet(WESTERN, A, null).matchesAllowingUnknownMode(MusicalKey.userSet(other, A, null)));
	}
}
