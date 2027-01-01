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
import org.almostrealism.time.Frequency;

/**
 * A test {@link PitchSystem} whose persisted number and period are chosen by the
 * test. It lets tests claim a number already in use (to prove the registry refuses
 * it), declare an invalid period, or stand in for a non-12-tone system so code
 * written against {@link PitchSystem} can be shown to carry no 12-tone assumption.
 * Its naming spells pitch class {@code n} as {@code "x" + n} and relies on the
 * {@link KeyNaming} defaults for everything else; it offers no scale shapes.
 */
public final class FixturePitchSystem implements PitchSystem<FixturePitchSystem.StubPosition> {

	/**
	 * A minimal position for the fixture; only {@link #position()},
	 * {@link #next()} and {@link #system()} are meaningful.
	 */
	public static final class StubPosition implements KeyPosition<StubPosition> {
		/** The fixture system this position belongs to. */
		private final FixturePitchSystem owner;

		/** The zero-based absolute position. */
		private final int position;

		/**
		 * Creates a position at the given absolute coordinate of a fixture system.
		 *
		 * @param owner    the fixture system the position belongs to
		 * @param position the absolute position
		 */
		StubPosition(FixturePitchSystem owner, int position) {
			this.owner = owner;
			this.position = position;
		}

		@Override
		public int position() {
			return position;
		}

		@Override
		public StubPosition next() {
			return new StubPosition(owner, position + 1);
		}

		@Override
		public PitchSystem<StubPosition> system() {
			return owner;
		}
	}

	/** The persisted number this fixture claims. */
	private final int number;

	/** The period this fixture declares. */
	private final int period;

	/**
	 * Creates a fixture claiming the given number and period.
	 *
	 * @param number the persisted number to claim
	 * @param period the period to declare
	 */
	public FixturePitchSystem(int number, int period) {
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
				return new StubPosition(FixturePitchSystem.this, position);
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
		return new StubPosition(this, absolutePosition);
	}

	@Override
	public StubPosition tonic(int pitchClass, int octave) {
		return new StubPosition(this, octave * period() + pitchClass);
	}

	@Override
	public int pitchClass(int absolutePosition) {
		return Math.floorMod(absolutePosition, period());
	}
}
