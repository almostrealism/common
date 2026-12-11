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
import org.almostrealism.audio.tone.KeyPosition;
import org.almostrealism.audio.tone.KeyboardTuning;
import org.almostrealism.audio.tone.MusicalKey;
import org.almostrealism.audio.tone.PitchSystem;
import org.almostrealism.audio.tone.Scale;
import org.almostrealism.audio.tone.WesternChromaticSystem;
import org.almostrealism.time.Frequency;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Covers the {@link PitchSystem} registry's stability contract: a persisted
 * pitch-system number maps to exactly one system for the life of the process.
 * Registering the same instance again is idempotent, but a <em>different</em>
 * system claiming a number already in use is rejected rather than silently
 * reinterpreting every value persisted under it.
 */
public class PitchSystemTest extends TestSuiteBase {

	/** The stable proto number the built-in Western system owns. */
	private static final int WESTERN_NUMBER = 1;

	/**
	 * A minimal position for the impostor fixture; only {@link #position()} and
	 * {@link #next()} are exercised.
	 */
	private static final class StubPosition implements KeyPosition<StubPosition> {
		/** The zero-based absolute position. */
		private final int position;

		/**
		 * Creates a position at the given absolute coordinate.
		 *
		 * @param position the absolute position
		 */
		private StubPosition(int position) {
			this.position = position;
		}

		@Override
		public int position() {
			return position;
		}

		@Override
		public StubPosition next() {
			return new StubPosition(position + 1);
		}
	}

	/**
	 * A fixture system whose number and period are chosen by the test, so it can
	 * claim the built-in Western number or a reserved number, or declare an
	 * invalid period; registering it in any of those forms must be refused.
	 */
	private static final class ImpostorSystem implements PitchSystem<StubPosition> {
		/** The persisted number this fixture claims. */
		private final int number;

		/** The period this fixture declares. */
		private final int period;

		/** Creates a fixture claiming the built-in Western number with period 12. */
		private ImpostorSystem() {
			this(WESTERN_NUMBER, 12);
		}

		/**
		 * Creates a fixture claiming the given number and period.
		 *
		 * @param number the persisted number to claim
		 * @param period the period to declare
		 */
		private ImpostorSystem(int number, int period) {
			this.number = number;
			this.period = period;
		}

		@Override
		public int period() {
			return period;
		}

		@Override
		public int protoNumber() {
			return number;
		}

		@Override
		public Scale<StubPosition> chromatic() {
			return new Scale<>() {
				@Override
				public StubPosition valueAt(int position) {
					return new StubPosition(position);
				}

				@Override
				public int length() {
					return period;
				}
			};
		}

		@Override
		public KeyboardTuning defaultTuning() {
			return (key, numbering) -> new Frequency(1.0 + key);
		}

		@Override
		public KeyNaming defaultNaming() {
			return new KeyNaming() {
				@Override
				public String noteName(PitchSystem<?> system, int pitchClass) {
					return "x" + pitchClass;
				}

				@Override
				public String name(MusicalKey key) {
					return noteName(key.system(), key.tonicClass());
				}
			};
		}

		@Override
		public StubPosition keyPosition(int absolutePosition) {
			return new StubPosition(absolutePosition);
		}

		@Override
		public StubPosition tonic(int pitchClass, int octave) {
			return new StubPosition(octave * period() + pitchClass);
		}
	}

	/** Registering the already-registered built-in instance again is a no-op. */
	@Test(timeout = 10000)
	public void reRegisteringSameInstanceIsIdempotent() {
		Assert.assertSame(WesternChromaticSystem.INSTANCE, PitchSystem.forNumber(WESTERN_NUMBER));
		PitchSystem.register(WesternChromaticSystem.INSTANCE);
		Assert.assertSame(WesternChromaticSystem.INSTANCE, PitchSystem.forNumber(WESTERN_NUMBER));
	}

	/**
	 * A different system claiming a number already in use is rejected, and the
	 * existing mapping is left untouched.
	 */
	@Test(timeout = 10000)
	public void registeringConflictingNumberIsRejected() {
		Assert.assertSame(WesternChromaticSystem.INSTANCE, PitchSystem.forNumber(WESTERN_NUMBER));

		try {
			PitchSystem.register(new ImpostorSystem());
			Assert.fail("expected a conflicting registration under number " + WESTERN_NUMBER + " to be rejected");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue("the message should name the contested number",
					expected.getMessage().contains(String.valueOf(WESTERN_NUMBER)));
		}

		Assert.assertSame("the stable mapping must survive a rejected registration",
				WesternChromaticSystem.INSTANCE, PitchSystem.forNumber(WESTERN_NUMBER));
	}

	/**
	 * Number 0 is the unspecified system and negative numbers are never written;
	 * registering under either is refused and leaves them unresolvable, so data
	 * naming no system still decodes to no key.
	 */
	@Test(timeout = 10000)
	public void registeringReservedNumberIsRejected() {
		for (int number : new int[] {0, -1, Integer.MIN_VALUE}) {
			try {
				PitchSystem.register(new ImpostorSystem(number, 12));
				Assert.fail("expected registration under reserved number " + number + " to be rejected");
			} catch (IllegalArgumentException expected) {
				Assert.assertTrue("the message should name the reserved number",
						expected.getMessage().contains(String.valueOf(number)));
			}

			Assert.assertNull("a rejected registration must not become resolvable",
					PitchSystem.forNumber(number));
		}
	}

	/** A system whose period is not positive cannot hold any pitch class and is refused. */
	@Test(timeout = 10000)
	public void registeringNonPositivePeriodIsRejected() {
		int unusedNumber = 977;
		for (int period : new int[] {0, -12}) {
			try {
				PitchSystem.register(new ImpostorSystem(unusedNumber, period));
				Assert.fail("expected a period of " + period + " to be rejected");
			} catch (IllegalArgumentException expected) {
				Assert.assertTrue("the message should name the bad period",
						expected.getMessage().contains(String.valueOf(period)));
			}
		}

		Assert.assertNull("a rejected registration must not claim its number",
				PitchSystem.forNumber(unusedNumber));
	}

	/** A null system is refused outright rather than failing later on lookup. */
	@Test(timeout = 10000)
	public void registeringNullIsRejected() {
		try {
			PitchSystem.register(null);
			Assert.fail("expected a null registration to be rejected");
		} catch (NullPointerException expected) {
			Assert.assertSame(WesternChromaticSystem.INSTANCE, PitchSystem.forNumber(WESTERN_NUMBER));
		}
	}
}
