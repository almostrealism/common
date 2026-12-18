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
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.mem.HardwareMemoryProvider;
import org.almostrealism.hardware.mem.NativeRef;
import org.almostrealism.studio.BufferedAudioPlayer;
import org.almostrealism.studio.SampleMixer;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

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
	 * Unreachable collections left by earlier work, released by the garbage collector while a
	 * player is built and destroyed, do not change how many blocks the destroyed player is
	 * counted as leaving. This is the situation a test in a shared JVM meets, where a plain
	 * block count can fall below the mixer's own blocks.
	 *
	 * @throws InterruptedException if interrupted while waiting for the collections' release
	 */
	@Test(timeout = 60000)
	public void destroyedPlayerCountIgnoresReleasedGarbage() throws InterruptedException {
		for (int i = 0; i < 32; i++) {
			new PackedCollection(BUFFER_FRAMES);
		}

		int beforeMixer = liveBlocks();
		SampleMixer mixer = new SampleMixer(PLAYERS);
		int mixerBlocks = liveBlocks() - beforeMixer;

		int beforePlayer = liveBlocks();
		BufferedAudioPlayer player = new BufferedAudioPlayer(PLAYERS, SAMPLE_RATE, BUFFER_FRAMES);
		for (int i = 0; i < 4; i++) {
			System.gc();
			Thread.sleep(200);
		}
		player.destroy();
		int remaining = liveBlocks() - beforePlayer;

		Assert.assertEquals("Memory blocks left allocated by a destroyed player", mixerBlocks, remaining);
		Assert.assertNotNull(mixer);
		Assert.assertNotNull(player);
	}

	/**
	 * The blocks that were already allocated at the first {@link #liveBlocks()} call. They
	 * belong to earlier work in the JVM, so they are excluded from every count.
	 */
	private Set<NativeRef<?>> baseline;

	/**
	 * Returns the number of memory blocks allocated across the hardware memory providers of
	 * the local data context that were not already allocated at the first call.
	 *
	 * <p>Blocks allocated before the measurement began are excluded because the providers
	 * release garbage-collected blocks on background threads: earlier tests in the same JVM
	 * leave unreachable collections whose release can land at any moment, so a plain block
	 * count can fall while a player is built and destroyed and make the difference
	 * meaningless. Every block the mixer or the player allocates is still counted.</p>
	 *
	 * @return the number of live blocks allocated since the first call
	 */
	private int liveBlocks() {
		Set<NativeRef<?>> live = Collections.newSetFromMap(new IdentityHashMap<>());
		for (MemoryProvider<? extends Memory> provider :
				Hardware.getLocalHardware().getDataContext().getMemoryProviders()) {
			if (provider instanceof HardwareMemoryProvider) {
				live.addAll(((HardwareMemoryProvider<?>) provider).getAllocated());
			}
		}

		if (baseline == null) {
			baseline = live;
			return 0;
		}

		live.removeAll(baseline);
		return live.size();
	}
}
