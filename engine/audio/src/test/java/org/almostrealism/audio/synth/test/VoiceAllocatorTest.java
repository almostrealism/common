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

package org.almostrealism.audio.synth.test;

import org.almostrealism.audio.synth.VoiceAllocator;
import org.almostrealism.audio.synth.VoiceState;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests for {@link VoiceAllocator}: allocation, release and voice stealing.
 */
public class VoiceAllocatorTest extends TestSuiteBase {

	/**
	 * A note that is released and then struck again while its first voice is still
	 * in its release phase is held by a second voice. The next note-off must
	 * release that second, still-sounding voice; otherwise it is never released
	 * and the note sticks.
	 */
	@Test(timeout = 10000)
	public void releaseTargetsSoundingVoiceWhenEarlierVoiceIsStillReleasing() {
		VoiceAllocator allocator = new VoiceAllocator(4);

		VoiceState first = allocator.allocate(60, 0.8);
		Assert.assertNotNull(first);
		Assert.assertSame(first, allocator.release(60));
		Assert.assertTrue(first.isActive());
		Assert.assertTrue(first.isReleasing());

		VoiceState second = allocator.allocate(60, 0.8);
		Assert.assertNotNull(second);
		Assert.assertNotSame(first, second);
		Assert.assertFalse(second.isReleasing());

		VoiceState released = allocator.release(60);
		Assert.assertSame("note-off must release the voice still sounding the note",
				second, released);
		Assert.assertTrue(second.isReleasing());
	}

	/**
	 * A second note-off for a note whose only voice is already releasing releases
	 * nothing.
	 */
	@Test(timeout = 10000)
	public void releaseOfAlreadyReleasingNoteReturnsNull() {
		VoiceAllocator allocator = new VoiceAllocator(2);

		VoiceState voice = allocator.allocate(64, 0.5);
		Assert.assertSame(voice, allocator.release(64));
		Assert.assertNull(allocator.release(64));
		Assert.assertNull(allocator.release(65));
	}

	/**
	 * When every voice is busy, {@link VoiceAllocator.StealingStrategy#RELEASE_FIRST}
	 * reuses a voice that is in its release phase before any sounding voice.
	 */
	@Test(timeout = 10000)
	public void releaseFirstStealsReleasingVoice() {
		VoiceAllocator allocator = new VoiceAllocator(2);

		VoiceState a = allocator.allocate(60, 0.8);
		VoiceState b = allocator.allocate(62, 0.8);
		allocator.release(62);

		VoiceState stolen = allocator.allocate(64, 0.8);
		Assert.assertSame(b, stolen);
		Assert.assertEquals(64, stolen.getMidiNote());
		Assert.assertFalse(stolen.isReleasing());
		Assert.assertEquals(60, a.getMidiNote());
	}

	/**
	 * When every voice is busy, {@link VoiceAllocator.StealingStrategy#SAME_NOTE}
	 * retriggers a voice already sounding the requested note even when it is in
	 * its release phase, in preference to stealing the oldest voice.
	 */
	@Test(timeout = 10000)
	public void sameNoteStealsReleasingVoiceForTheSameNote() {
		VoiceAllocator allocator = new VoiceAllocator(2);
		allocator.setStealingStrategy(VoiceAllocator.StealingStrategy.SAME_NOTE);

		VoiceState a = allocator.allocate(60, 0.8);
		VoiceState b = allocator.allocate(62, 0.8);
		allocator.release(62);
		Assert.assertTrue(b.isReleasing());

		VoiceState stolen = allocator.allocate(62, 0.8);
		Assert.assertSame("SAME_NOTE must retrigger the releasing voice for that note",
				b, stolen);
		Assert.assertEquals(62, stolen.getMidiNote());
		Assert.assertFalse(stolen.isReleasing());
		Assert.assertEquals(60, a.getMidiNote());
	}
}
