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

package org.almostrealism.studio;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.temporal.WaveCell;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Verifies that {@link SampleMixer} delegates channel count to its {@link Mixer}, wires every
 * channel's {@link WaveCell} to the mixer receptor during {@link SampleMixer#init}, seeks all
 * channels together, and rejects buffering and unknown group access.
 */
public class SampleMixerTest extends TestSuiteBase {

	/** Sample rate used for the synthetic wave cells. */
	private static final int SAMPLE_RATE = 44100;

	/**
	 * Builds a {@link WaveCell} over a tiny flat waveform, so {@link SampleMixer#init} has a real
	 * cell to wire without depending on any audio asset.
	 *
	 * @return a wave cell backed by host memory
	 */
	private WaveCell newCell() {
		return new WaveCell(new PackedCollection(shape(8)), SAMPLE_RATE);
	}

	/** Channel count is delegated to the underlying {@link Mixer}. */
	@Test(timeout = 20000)
	public void channelCountDelegatesToMixer() {
		SampleMixer sampleMixer = new SampleMixer(6);
		Assert.assertEquals(6, sampleMixer.getChannelCount());
		Assert.assertEquals(6, sampleMixer.getChannelMixer().getChannelCount());
	}

	/**
	 * {@link SampleMixer#init} invokes the factory once per channel index in order, keeps each
	 * produced cell, and wires it to the mixer channel of the same index.
	 */
	@Test(timeout = 20000)
	public void initWiresEachChannelToItsMixerReceptor() {
		int channels = 3;
		SampleMixer sampleMixer = new SampleMixer(channels);
		List<Integer> indices = new ArrayList<>();

		sampleMixer.init(i -> {
			indices.add(i);
			return newCell();
		});

		Assert.assertEquals("the factory is called once per channel in order",
				List.of(0, 1, 2), indices);
		for (int i = 0; i < channels; i++) {
			WaveCell sample = sampleMixer.getSample(i);
			Assert.assertNotNull(sample);
			Assert.assertSame("the sample is wired to its own mixer channel",
					sampleMixer.getChannelMixer().getChannel(i), sample.getReceptor());
		}
	}

	/** {@link SampleMixer#setFrame} seeks every channel's clock to the same frame. */
	@Test(timeout = 20000)
	public void setFrameSeeksAllChannels() {
		SampleMixer sampleMixer = new SampleMixer(2);
		sampleMixer.init(i -> newCell());

		sampleMixer.setFrame(128.0);
		for (int i = 0; i < 2; i++) {
			Assert.assertEquals("each channel clock is set to the requested frame",
					128.0, sampleMixer.getSample(i).getClock().getFrame(), 0.0);
		}
	}

	/** Buffering before {@link SampleMixer#init} is rejected, since there are no samples to deliver. */
	@Test(timeout = 20000)
	public void bufferBeforeInitIsRejected() {
		SampleMixer sampleMixer = new SampleMixer(2);
		try {
			sampleMixer.buffer(null);
			Assert.fail("buffering before init must be rejected");
		} catch (UnsupportedOperationException expected) {
			Assert.assertTrue(expected.getMessage().contains("No samples"));
		}
	}

	/** Requesting a cell list for an unknown output group is rejected. */
	@Test(timeout = 20000)
	public void getGroupCellListRejectsUnknownGroup() {
		SampleMixer sampleMixer = new SampleMixer(2);
		sampleMixer.init(i -> newCell());
		try {
			sampleMixer.getGroupCellList("nope");
			Assert.fail("an unknown output group must be rejected");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage().contains("No output group"));
		}
	}
}
