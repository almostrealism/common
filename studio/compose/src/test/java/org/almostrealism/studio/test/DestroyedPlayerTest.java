/*
 * Copyright 2026 Michael Murray
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.almostrealism.studio.test;

import org.almostrealism.audio.AudioTestFeatures;
import org.almostrealism.audio.line.BufferDefaults;
import org.almostrealism.audio.line.MockOutputLine;
import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.studio.BufferedAudioPlayer;
import org.almostrealism.studio.ScheduledOutputAudioPlayer;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * A player destroyed on one thread may still be held by another (a transport
 * that read it just before an output rebuild destroyed it). Such a caller must be
 * able to go on calling it: a destroyed player ignores changes to playback rather
 * than writing to the collections it released.
 */
public class DestroyedPlayerTest extends TestSuiteBase implements AudioTestFeatures {
	/**
	 * After {@link ScheduledOutputAudioPlayer#destroy()}, play and stop report that
	 * nothing happened, and volume changes and seeks do not fail.
	 */
	@Test(timeout = 120_000)
	public void aDestroyedPlayerIgnoresTheTransport() {
		int sampleRate = OutputLine.sampleRate;

		BufferedAudioPlayer player = new BufferedAudioPlayer(1, sampleRate, 10 * sampleRate);
		player.load(0, getTestWavPath());

		ScheduledOutputAudioPlayer scheduled = new ScheduledOutputAudioPlayer(player,
				new MockOutputLine(BufferDefaults.defaultBufferSize, sampleRate), null);
		Assert.assertTrue("The player is ready before it is destroyed", scheduled.isReady());

		scheduled.destroy();
		Assert.assertTrue(player.isDestroyed());

		Assert.assertFalse("A destroyed player does not start", scheduled.play());
		Assert.assertFalse("A destroyed player does not play", scheduled.isPlaying());
		Assert.assertFalse("A destroyed player has nothing to stop", scheduled.stop());
		Assert.assertFalse(player.play());

		scheduled.setVolume(0.5);
		scheduled.seek(1.0);
		player.setMuted(0, true);
	}
}
