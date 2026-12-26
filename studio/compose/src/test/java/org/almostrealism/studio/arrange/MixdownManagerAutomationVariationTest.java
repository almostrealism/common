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

package org.almostrealism.studio.arrange;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.heredity.ProjectedGenome;
import org.almostrealism.time.Frequency;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;

/**
 * Verifies {@link MixdownManager#setAutomationVariationScale(double)}: one factor sets the
 * volume, main filter-up, master filter-down and reverb adjustment scales together.
 */
public class MixdownManagerAutomationVariationTest extends TestSuiteBase {

	/** The sample rate of the fixture. */
	private static final int SAMPLE_RATE = 44100;

	/** Every adjustment scale starts at 1 and takes the one factor that is set, each time it is set. */
	@Test(timeout = 60_000)
	public void oneFactorSetsEveryAdjustmentScale() {
		MixdownManager mixdown = mixdown();
		try {
			List<PackedCollection> scales = List.of(
					mixdown.getVolumeAdjustmentScale(),
					mixdown.getMainFilterUpAdjustmentScale(),
					mixdown.getMainFilterDownAdjustmentScale(),
					mixdown.getReverbAdjustmentScale());

			for (PackedCollection scale : scales) {
				Assert.assertEquals("every scale starts in full", 1.0, scale.toDouble(0), 0.0);
			}

			for (double factor : new double[] {0.375, 0.0, 1.0}) {
				mixdown.setAutomationVariationScale(factor);
				for (PackedCollection scale : scales) {
					Assert.assertEquals(factor, scale.toDouble(0), 0.0);
				}
			}
		} finally {
			mixdown.destroy();
		}
	}

	/** Creates a two-channel manager over a fresh genome. */
	private static MixdownManager mixdown() {
		double measure = Frequency.forBPM(120).l(4);
		GlobalTimeManager time = new GlobalTimeManager(m -> (int) (m * measure * SAMPLE_RATE));
		ProjectedGenome genome = new ProjectedGenome(256);
		AutomationManager automation = new AutomationManager(
				genome.addChromosome(), time.getClock(), () -> measure, SAMPLE_RATE);
		return new MixdownManager(genome.addChromosome(), 2, 2, automation, time.getClock(), SAMPLE_RATE);
	}
}
