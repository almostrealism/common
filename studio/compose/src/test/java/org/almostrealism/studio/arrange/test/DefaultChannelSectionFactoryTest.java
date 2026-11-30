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

package org.almostrealism.studio.arrange.test;

import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.heredity.ProjectedGenome;
import org.almostrealism.music.arrange.ChannelSection;
import org.almostrealism.studio.arrange.DefaultChannelSectionFactory;
import org.almostrealism.time.Frequency;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Pins the channel-dispensing contract of {@link DefaultChannelSectionFactory#createSection(int)}:
 * it dispenses one section per channel, carrying the requested measure position and the factory's
 * section length, and refuses to dispense more sections than there are channels. The audio
 * processing a section performs is covered by {@code DefaultChannelSectionTest}; these cases pin
 * the allocation bookkeeping around it.
 */
public class DefaultChannelSectionFactoryTest extends TestSuiteBase {

	/** Channels the factory dispenses before it is exhausted. */
	private static final int CHANNELS = 2;

	/** Section length in measures the factory stamps on each dispensed section. */
	private static final int LENGTH = 8;

	/**
	 * Builds a factory over a fresh genome with {@link #CHANNELS} channels and a fixed
	 * tempo/measure duration.
	 *
	 * @return the prepared factory
	 */
	private DefaultChannelSectionFactory factory() {
		ProjectedGenome genome = new ProjectedGenome(256);
		return new DefaultChannelSectionFactory(genome.addChromosome(), CHANNELS,
				c -> true, c -> true, () -> Frequency.forBPM(120.0), () -> 2.0,
				LENGTH, OutputLine.sampleRate);
	}

	/**
	 * Each dispensed section must carry the position passed to {@code createSection} and the
	 * factory's configured section length, and successive calls dispense distinct sections.
	 */
	@Test(timeout = 120000)
	public void createSectionStampsPositionAndLength() {
		DefaultChannelSectionFactory factory = factory();

		ChannelSection first = factory.createSection(3);
		Assert.assertEquals("position passed through", 3, first.getPosition());
		Assert.assertEquals("length comes from the factory", LENGTH, first.getLength());

		ChannelSection second = factory.createSection(11);
		Assert.assertEquals(11, second.getPosition());
		Assert.assertNotSame("each call dispenses a distinct section", first, second);
	}

	/**
	 * Requesting more sections than channels must be refused: the factory has one channel's genes
	 * left per section and cannot stretch them to an extra channel.
	 */
	@Test(timeout = 120000)
	public void createSectionRefusesBeyondChannelCount() {
		DefaultChannelSectionFactory factory = factory();
		for (int i = 0; i < CHANNELS; i++) {
			factory.createSection(i);
		}
		try {
			factory.createSection(CHANNELS);
			Assert.fail("dispensing more sections than channels must throw");
		} catch (IllegalArgumentException expected) {
			// expected
		}
	}
}
