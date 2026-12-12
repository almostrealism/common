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

import io.almostrealism.code.Memory;
import io.almostrealism.code.MemoryProvider;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.mem.HardwareMemoryProvider;
import org.almostrealism.studio.BufferedAudioPlayer;
import org.almostrealism.studio.SampleMixer;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Verifies that {@link BufferedAudioPlayer#destroy()} releases the memory the player
 * allocates for itself: its PCM buffer and its per-channel loop durations.
 */
public class BufferedAudioPlayerDestroyTest extends TestSuiteBase {

	/** Number of player channels; each one owns a loop-duration collection. */
	private static final int PLAYERS = 8;

	/** Sample rate of the player. */
	private static final int SAMPLE_RATE = 44100;

	/** Frames in each channel's PCM buffer. */
	private static final int BUFFER_FRAMES = 1024;

	/**
	 * Constructing and destroying a player must leave allocated no more memory blocks than
	 * the {@link SampleMixer} it builds, whose cell state the player does not release. Every
	 * block beyond that is one of the player's own collections that destroy failed to free.
	 */
	@Test(timeout = 60000)
	public void destroyReleasesThePlayersOwnCollections() {
		new BufferedAudioPlayer(PLAYERS, SAMPLE_RATE, BUFFER_FRAMES).destroy();

		int beforeMixer = liveBlocks();
		SampleMixer mixer = new SampleMixer(PLAYERS);
		int mixerBlocks = liveBlocks() - beforeMixer;

		int beforePlayer = liveBlocks();
		BufferedAudioPlayer player = new BufferedAudioPlayer(PLAYERS, SAMPLE_RATE, BUFFER_FRAMES);
		player.destroy();
		int remaining = liveBlocks() - beforePlayer;

		Assert.assertEquals("Memory blocks left allocated by a destroyed player", mixerBlocks, remaining);
		Assert.assertNotNull(mixer);
		Assert.assertNotNull(player);
	}

	/**
	 * Returns the number of memory blocks currently allocated across the hardware memory
	 * providers of the local data context.
	 *
	 * @return the live block count
	 */
	private static int liveBlocks() {
		int blocks = 0;
		for (MemoryProvider<? extends Memory> provider :
				Hardware.getLocalHardware().getDataContext().getMemoryProviders()) {
			if (provider instanceof HardwareMemoryProvider) {
				blocks += ((HardwareMemoryProvider<?>) provider).getAllocatedCount();
			}
		}

		return blocks;
	}
}
