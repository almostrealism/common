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

package org.almostrealism.studio.arrange;

import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.graph.TimeCell;
import org.almostrealism.heredity.ProjectedGenome;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;

/**
 * Pins the configuration and consolidated-buffer bookkeeping of {@link EfxManager}: every channel
 * is wet by default, the wet-channel list round-trips, the manager reports back the sample rate
 * and beat duration it was built with, and {@link EfxManager#consolidateFilterBuffers(int, int)}
 * allocates a buffer sized for four filter destinations per channel which
 * {@link EfxManager#destroyConsolidatedBuffers()} releases. The DSP routing itself is covered by
 * the mixdown tests; these cases pin the surrounding state the real-time runner reads.
 */
public class EfxManagerTest extends TestSuiteBase {

	/** Channels in the fixture. */
	private static final int CHANNELS = 3;

	/** Measure duration in seconds used by the fixture's automation and beat suppliers. */
	private static final double MEASURE = 2.0;

	/**
	 * Builds an effects manager over a fresh genome with {@link #CHANNELS} channels, its own
	 * automation manager clock, and a fixed beat duration.
	 *
	 * @return the prepared effects manager
	 */
	private EfxManager manager() {
		ProjectedGenome genome = new ProjectedGenome(256);
		AutomationManager automation = new AutomationManager(genome.addChromosome(),
				new TimeCell(), () -> MEASURE, OutputLine.sampleRate);
		return new EfxManager(genome.addChromosome(), CHANNELS, automation,
				() -> MEASURE / 4.0, OutputLine.sampleRate);
	}

	/**
	 * Every channel receives wet processing by default, and the manager reports the sample rate
	 * and beat duration it was constructed with (the real-time runner uses both to convert
	 * beat-multiple delays to samples).
	 */
	@Test(timeout = 120000)
	public void defaultsReflectConstruction() {
		EfxManager efx = manager();

		Assert.assertEquals("all channels wet by default",
				List.of(0, 1, 2), efx.getWetChannels());
		Assert.assertEquals(OutputLine.sampleRate, efx.getSampleRate());
		Assert.assertEquals(MEASURE / 4.0, efx.getBeatDuration(), 1e-9);
	}

	/**
	 * The wet-channel list must round-trip through the setter, since {@link EfxManager#apply} reads
	 * it to decide which channels bypass the delay/filter chain.
	 */
	@Test(timeout = 120000)
	public void wetChannelsRoundTrip() {
		EfxManager efx = manager();
		efx.setWetChannels(List.of(1));
		Assert.assertEquals(List.of(1), efx.getWetChannels());
	}

	/**
	 * Before consolidation there is no shared filter buffer; after consolidation the buffer holds
	 * four filter destinations per channel (MAIN/WET x LEFT/RIGHT) of {@code bufferSize} frames
	 * each; destroying it returns the manager to the unconsolidated state.
	 */
	@Test(timeout = 120000)
	public void consolidatedFilterBufferSizedPerChannel() {
		EfxManager efx = manager();
		Assert.assertNull("no consolidated buffer before consolidation",
				efx.getConsolidatedFilterBuffer());

		int bufferSize = 512;
		efx.consolidateFilterBuffers(CHANNELS, bufferSize);
		Assert.assertEquals("buffer holds four filter destinations per channel",
				bufferSize * CHANNELS * 4,
				efx.getConsolidatedFilterBuffer().getShape().getTotalSize());

		efx.destroyConsolidatedBuffers();
		Assert.assertNull("destroy releases the consolidated buffer",
				efx.getConsolidatedFilterBuffer());
	}
}
