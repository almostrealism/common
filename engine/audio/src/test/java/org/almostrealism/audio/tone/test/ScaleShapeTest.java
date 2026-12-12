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

import org.almostrealism.audio.tone.PitchSystem;
import org.almostrealism.audio.tone.Scale;
import org.almostrealism.audio.tone.ScaleShape;
import org.almostrealism.audio.tone.SetIntervalScale;
import org.almostrealism.audio.tone.WesternChromatic;
import org.almostrealism.audio.tone.WesternChromaticSystem;
import org.almostrealism.audio.tone.WesternScales;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Covers the value semantics of {@link ScaleShape}, the advisory mode-name
 * registry on {@link WesternScales}, and the range and tuning contract of
 * {@link WesternChromaticSystem}.
 */
public class ScaleShapeTest extends TestSuiteBase {

	/** Frequency tolerance, in hertz. */
	private static final double FREQ_TOLERANCE = 1e-6;

	/**
	 * Asserts that running {@code action} throws an exception of the given type.
	 *
	 * @param type   the exception type expected
	 * @param action the action expected to throw
	 */
	private static void assertRejects(Class<? extends RuntimeException> type, Runnable action) {
		try {
			action.run();
		} catch (RuntimeException e) {
			Assert.assertTrue("expected " + type.getSimpleName() + " but got " + e, type.isInstance(e));
			return;
		}

		Assert.fail("expected " + type.getSimpleName() + " to be thrown");
	}

	/** Mutating the array passed in or handed out never changes the shape. */
	@Test(timeout = 10000)
	public void intervalsAreDefensivelyCopied() {
		int[] source = {2, 2, 1, 2, 2, 2, 1};
		ScaleShape shape = new ScaleShape(source, "major");
		source[0] = 9;
		Assert.assertArrayEquals(new int[] {2, 2, 1, 2, 2, 2, 1}, shape.intervals());

		shape.intervals()[1] = 9;
		Assert.assertArrayEquals(new int[] {2, 2, 1, 2, 2, 2, 1}, shape.intervals());

		SetIntervalScale<WesternChromatic> scale =
				(SetIntervalScale<WesternChromatic>) shape.toScale(WesternChromatic.C4, 1);
		scale.getIntervals()[2] = 9;
		Assert.assertArrayEquals(new int[] {2, 2, 1, 2, 2, 2, 1}, shape.intervals());
		Assert.assertEquals(WesternScales.majorShape(), shape);
	}

	/** Identity is the intervals alone; the name only affects display. */
	@Test(timeout = 10000)
	public void identityIgnoresNameButNotIntervals() {
		ScaleShape unnamed = new ScaleShape(new int[] {2, 1, 2, 2, 1, 2, 2}, null);
		Assert.assertEquals(WesternScales.minorShape(), unnamed);
		Assert.assertEquals(WesternScales.minorShape().hashCode(), unnamed.hashCode());
		Assert.assertNotEquals(WesternScales.majorShape(), WesternScales.minorShape());
		Assert.assertNotEquals(WesternScales.majorShape(), null);

		Assert.assertEquals("scale[2, 1, 2, 2, 1, 2, 2]", unnamed.toString());
		Assert.assertEquals("minor[2, 1, 2, 2, 1, 2, 2]", WesternScales.minorShape().toString());
	}

	/** An empty pattern is a legal shape distinct from any populated one. */
	@Test(timeout = 10000)
	public void emptyIntervalsAreAValidShape() {
		ScaleShape empty = new ScaleShape(new int[0], null);
		Assert.assertEquals(0, empty.intervals().length);
		Assert.assertEquals(new ScaleShape(new int[0], "other"), empty);
		Assert.assertNotEquals(WesternScales.majorShape(), empty);
	}

	/** Walking the minor shape from A4 yields the A natural-minor scale. */
	@Test(timeout = 10000)
	public void toScaleWalksIntervalsFromTonic() {
		Scale<WesternChromatic> aMinor = WesternScales.minorShape().toScale(WesternChromatic.A4, 1);
		Assert.assertEquals(7, aMinor.length());
		Assert.assertEquals(WesternChromatic.A4, aMinor.valueAt(0));
		Assert.assertEquals(WesternChromatic.B4, aMinor.valueAt(1));
		Assert.assertEquals(WesternChromatic.C5, aMinor.valueAt(2));
		Assert.assertEquals(WesternChromatic.G5, aMinor.valueAt(6));

		Scale<WesternChromatic> twoOctaves = WesternScales.majorShape().toScale(WesternChromatic.C4, 2);
		Assert.assertEquals(14, twoOctaves.length());
		Assert.assertEquals(WesternChromatic.C5, twoOctaves.valueAt(7));
	}

	/** The built-in names resolve to their patterns; an unknown name resolves to nothing. */
	@Test(timeout = 10000)
	public void shapeForNameResolvesBuiltInsOnly() {
		ScaleShape major = WesternScales.shapeForName("major");
		Assert.assertEquals(WesternScales.majorShape(), major);
		Assert.assertEquals("major", major.name());
		Assert.assertEquals(WesternScales.minorShape(), WesternScales.shapeForName("minor"));
		Assert.assertNull(WesternScales.shapeForName("no-such-mode"));
	}

	/**
	 * A registered mode name resolves to a copy of its pattern, re-registering it
	 * identically is harmless, and redefining it — or a built-in — is rejected.
	 */
	@Test(timeout = 10000)
	public void registerShapeAddsButNeverRedefines() {
		int[] dorian = {2, 1, 2, 2, 2, 1, 2};
		WesternScales.registerShape("dorian", dorian);
		dorian[0] = 9;

		ScaleShape resolved = WesternScales.shapeForName("dorian");
		Assert.assertArrayEquals(new int[] {2, 1, 2, 2, 2, 1, 2}, resolved.intervals());
		Assert.assertEquals("dorian", resolved.name());

		WesternScales.registerShape("dorian", new int[] {2, 1, 2, 2, 2, 1, 2});
		assertRejects(IllegalArgumentException.class,
				() -> WesternScales.registerShape("dorian", new int[] {1, 2, 2, 2, 1, 2, 2}));
		assertRejects(IllegalArgumentException.class,
				() -> WesternScales.registerShape("major", new int[] {2, 1, 2, 2, 1, 2, 2}));

		Assert.assertEquals(WesternScales.majorShape(), WesternScales.shapeForName("major"));
		Assert.assertArrayEquals(new int[] {2, 1, 2, 2, 2, 1, 2},
				WesternScales.shapeForName("dorian").intervals());
	}

	/** The Western system's descriptor values match the persisted enum and the 88-key scale. */
	@Test(timeout = 10000)
	public void westernSystemDescriptor() {
		WesternChromaticSystem western = WesternChromaticSystem.INSTANCE;
		Assert.assertEquals(12, western.period());
		Assert.assertEquals(1, western.protoNumber());
		Assert.assertEquals(88, western.chromatic().length());
		Assert.assertSame(western, PitchSystem.forNumber(1));
		Assert.assertNull(PitchSystem.forNumber(0));
		Assert.assertNull(PitchSystem.forNumber(-1));
	}

	/** Positions resolve across the whole keyboard and fail outside it. */
	@Test(timeout = 10000)
	public void westernKeyPositionBoundaries() {
		WesternChromaticSystem western = WesternChromaticSystem.INSTANCE;
		Assert.assertEquals(WesternChromatic.A0, western.keyPosition(0));
		Assert.assertEquals(WesternChromatic.C8, western.keyPosition(87));
		Assert.assertEquals(WesternChromatic.A0, western.tonic(9, 0));
		Assert.assertEquals(WesternChromatic.C8, western.tonic(0, 8));
		Assert.assertEquals(WesternChromatic.B7, western.tonic(11, 7));

		assertRejects(RuntimeException.class, () -> western.keyPosition(88));
		assertRejects(RuntimeException.class, () -> western.keyPosition(-1));
		assertRejects(RuntimeException.class, () -> western.tonic(0, 0));
		assertRejects(RuntimeException.class, () -> western.tonic(1, 8));
	}

	/** The default tuning sounds a resolved tonic at 12-TET with A4 = 440 Hz. */
	@Test(timeout = 10000)
	public void westernDefaultTuningSoundsTonic() {
		WesternChromaticSystem western = WesternChromaticSystem.INSTANCE;
		Assert.assertEquals(440.0, western.defaultTuning().getTone(western.tonic(9, 4)).asHertz(),
				FREQ_TOLERANCE);
		Assert.assertEquals(440.0 * Math.pow(2, -9.0 / 12), western.defaultTuning()
				.getTone(western.tonic(0, 4)).asHertz(), FREQ_TOLERANCE);
		Assert.assertEquals(880.0, western.defaultTuning().getTone(western.tonic(9, 5)).asHertz(),
				FREQ_TOLERANCE);
	}
}
