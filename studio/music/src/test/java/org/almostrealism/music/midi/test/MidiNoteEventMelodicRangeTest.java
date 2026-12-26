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

package org.almostrealism.music.midi.test;

import org.almostrealism.music.midi.MidiNoteEvent;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Verifies the 88-key melodic pitch range of {@link MidiNoteEvent}: A0 (MIDI 21)
 * to C8 (MIDI 108), both inclusive.
 */
public class MidiNoteEventMelodicRangeTest extends TestSuiteBase {

	/** The range is the piano's: A0 to C8, starting at the chromatic position offset. */
	@Test(timeout = 10000)
	public void rangeIsThePianoKeyboard() {
		Assert.assertEquals(21, MidiNoteEvent.LOWEST_MELODIC_PITCH);
		Assert.assertEquals(MidiNoteEvent.PITCH_OFFSET, MidiNoteEvent.LOWEST_MELODIC_PITCH);
		Assert.assertEquals(108, MidiNoteEvent.HIGHEST_MELODIC_PITCH);
		Assert.assertEquals("88 keys", 88, MidiNoteEvent.HIGHEST_MELODIC_PITCH - MidiNoteEvent.LOWEST_MELODIC_PITCH + 1);
	}

	/** Both ends of the range are melodic; one step beyond either end is not. */
	@Test(timeout = 10000)
	public void boundsAreInclusive() {
		Assert.assertTrue(note(21).isMelodic());
		Assert.assertTrue(note(60).isMelodic());
		Assert.assertTrue(note(108).isMelodic());
		Assert.assertFalse(note(20).isMelodic());
		Assert.assertFalse(note(109).isMelodic());
		Assert.assertFalse(note(0).isMelodic());
		Assert.assertFalse(note(127).isMelodic());
	}

	/** The range reads only the pitch: the constructor for a drum note gives the same answer. */
	@Test(timeout = 10000)
	public void rangeReadsOnlyThePitch() {
		Assert.assertTrue(new MidiNoteEvent(36, 0, 10, 100, MidiNoteEvent.DRUM_INSTRUMENT).isMelodic());
		Assert.assertFalse(new MidiNoteEvent(12, 0, 10, 100, 0).isMelodic());
	}

	/** Creates a note event at the given MIDI pitch. */
	private static MidiNoteEvent note(int pitch) {
		return MidiNoteEvent.note(0, 0, 0, pitch, 100, 10);
	}
}
