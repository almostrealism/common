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

package org.almostrealism.audio.data.test;

import org.almostrealism.audio.data.Tempo;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Verifies the settable tempo range, halving and doubling, and the BPM figure of
 * {@link Tempo}.
 */
public class TempoTest extends TestSuiteBase {

	/** A tempo is kept within the settable range and rounded to one decimal. */
	@Test(timeout = 10000)
	public void clampedKeepsRangeAndOneDecimal() {
		Assert.assertEquals(123.5, new Tempo(123.46, null).clamped().bpm(), 0.0);
		Assert.assertEquals(Tempo.MIN_BPM, new Tempo(3, null).clamped().bpm(), 0.0);
		Assert.assertEquals(Tempo.MAX_BPM, new Tempo(1000, null).clamped().bpm(), 0.0);
		Assert.assertEquals("the confidence is kept", 0.75, new Tempo(400, 0.75).clamped().confidence(), 0.0);
		Assert.assertNull("a user-set tempo stays user-set", Tempo.userSet(400).clamped().confidence());
	}

	/** Halving and doubling correct double- and half-time mistakes and stay in range. */
	@Test(timeout = 10000)
	public void halvedAndDoubledStayInRange() {
		Assert.assertEquals(62.0, Tempo.userSet(124).halved().bpm(), 0.0);
		Assert.assertEquals(248.0, Tempo.userSet(124).doubled().bpm(), 0.0);
		Assert.assertEquals(Tempo.MAX_BPM, Tempo.userSet(200).doubled().bpm(), 0.0);
		Assert.assertEquals(Tempo.MIN_BPM, Tempo.userSet(30).halved().bpm(), 0.0);
		Assert.assertEquals("halving rounds to one decimal", 50.1, Tempo.userSet(100.25).halved().bpm(), 0.0);
	}

	/** The figure is whole unless the tempo sits clearly between two whole numbers. */
	@Test(timeout = 10000)
	public void bpmTextIsWholeUnlessClearlyBetween() {
		Assert.assertEquals("124", new Tempo(124.02, null).bpmText());
		Assert.assertEquals("124.5", new Tempo(124.5, null).bpmText());
		Assert.assertEquals("90", new Tempo(89.96, null).bpmText());
		Assert.assertEquals("exactly the tolerance is still whole", "120", new Tempo(120.05, null).bpmText());
		Assert.assertEquals("120.1", new Tempo(120.06, null).bpmText());
		Assert.assertEquals("a decimal point regardless of locale", "99.5", new Tempo(99.5, 0.9).bpmText());
	}
}
