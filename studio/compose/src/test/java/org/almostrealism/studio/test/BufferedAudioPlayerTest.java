/*
 * Copyright 2024 Michael Murray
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
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.studio.BufferedAudioPlayer;
import org.almostrealism.audio.line.BufferedOutputScheduler;
import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.UncheckedIOException;

/**
 * Tests for {@link BufferedAudioPlayer} playback functionality.
 */
public class BufferedAudioPlayerTest extends TestSuiteBase implements AudioTestFeatures {

	/** Audio data received from the player. */
	private PackedCollection data;

	/** Accumulated total of absolute sample values. */
	private double total = 0.0;

	/** Number of samples received from the player. */
	private int count = 0;

	/**
	 * A file that cannot be read fails the load every time it is tried, not only the
	 * first, and leaves the channel as it was.
	 */
	@Test(timeout = 60_000)
	public void loadingAnUnreadableFileFails() {
		BufferedAudioPlayer player = new BufferedAudioPlayer(1, OutputLine.sampleRate, OutputLine.sampleRate);
		player.load(0, new WaveData(new PackedCollection(OutputLine.sampleRate / 2), OutputLine.sampleRate));
		double loaded = player.getSampleDuration(0);

		for (int i = 0; i < 2; i++) {
			Assert.assertThrows(UncheckedIOException.class, () -> player.load(0, "no-such-folder/missing.wav"));
			Assert.assertEquals(loaded, player.getSampleDuration(0), 0.0);
		}
	}

	/**
	 * Test that buffered audio player can play audio data.
	 */
	@Test(timeout = 60_000)
	public void play() throws InterruptedException {
		int sampleRate = OutputLine.sampleRate;
		double duration = 180.0;

		BufferedAudioPlayer player = new BufferedAudioPlayer(1, sampleRate, (int) (duration * sampleRate));
		player.load(0, getTestWavPath());

		BufferedOutputScheduler scheduler = player.deliver(new OutputLine() {
			@Override
			public void write(PackedCollection sample) {
				data = sample;
				total = sample.doubleStream().map(Math::abs).sum();
				count++;
			}
		});

		scheduler.start();

		// Audio should not play until play() is called
		player.play();

		while (count < 8) {
			try {
				Thread.sleep(1000);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				warn("BufferedAudioPlayerTest: " + e.getMessage());
			}
		}

		Assert.assertTrue(total > 0.0);
	}
}
