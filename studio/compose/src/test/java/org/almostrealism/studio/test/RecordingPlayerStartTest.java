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
import org.almostrealism.audio.line.DelegatedAudioLine;
import org.almostrealism.audio.line.MockOutputLine;
import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.audio.line.SilenceDetectionOutputLine;
import org.almostrealism.studio.BufferedAudioPlayer;
import org.almostrealism.studio.ScheduledOutputAudioPlayer;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Checks that a player whose output is also recorded can be started. Recording the
 * output optimizes the player's processing, which loops over every frame of the
 * buffer; the loop has to stay something that can be compiled.
 */
public class RecordingPlayerStartTest extends TestSuiteBase implements AudioTestFeatures {
	/**
	 * A player writing to a {@link DelegatedAudioLine} and recording through a
	 * {@link SilenceDetectionOutputLine}, as a desktop stream does, starts.
	 */
	@Test(timeout = 120_000)
	public void aPlayerThatRecordsItsOutputStarts() {
		int sampleRate = OutputLine.sampleRate;
		DelegatedAudioLine output = new DelegatedAudioLine();
		int maxFrames = (10 * sampleRate / output.getBufferSize()) * output.getBufferSize();

		BufferedAudioPlayer player = new BufferedAudioPlayer(3, sampleRate, maxFrames);
		OutputLine record = new SilenceDetectionOutputLine(
				new MockOutputLine(BufferDefaults.defaultBufferSize, sampleRate));
		ScheduledOutputAudioPlayer scheduled = new ScheduledOutputAudioPlayer(player, output, record);

		try {
			scheduled.start();
			Assert.assertTrue("The player is ready once started", scheduled.isReady());
		} finally {
			scheduled.destroy();
		}
	}
}
