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
 * Checks what {@link MixdownManager#destroy()} releases: the collections the manager creates
 * for itself, and nothing the caller supplied.
 */
public class MixdownManagerLifecycleTest extends TestSuiteBase {
	/** The sample rate of the fixture. */
	private static final int SAMPLE_RATE = 44100;

	/** The number of genome parameters, enough for the chromosomes the fixture adds. */
	private static final int GENOME_PARAMS = 256;

	/** The number of channels of the fixture. */
	private static final int CHANNELS = 2;

	/**
	 * Destroying the manager releases the adjustment scale collections and the pan collection
	 * it allocated, leaves the caller's genome parameters live, and a second destroy does not
	 * fail.
	 */
	@Test(timeout = 60_000)
	public void destroyReleasesOwnedCollectionsAndKeepsCallerState() {
		double measure = Frequency.forBPM(120).l(4);
		GlobalTimeManager time = new GlobalTimeManager(m -> (int) (m * measure * SAMPLE_RATE));
		ProjectedGenome genome = new ProjectedGenome(GENOME_PARAMS);
		AutomationManager automation = new AutomationManager(
				genome.addChromosome(), time.getClock(), () -> measure, SAMPLE_RATE);
		MixdownManager mixdown = new MixdownManager(genome.addChromosome(), CHANNELS, CHANNELS,
				automation, time.getClock(), SAMPLE_RATE);
		genome.consolidateGeneValues();

		PackedCollection params = new PackedCollection(GENOME_PARAMS);
		params.randFill();
		genome.assignTo(params);

		List<PackedCollection> owned = List.of(
				mixdown.getVolumeAdjustmentScale(),
				mixdown.getMainFilterUpAdjustmentScale(),
				mixdown.getMainFilterDownAdjustmentScale(),
				mixdown.getReverbAdjustmentScale(),
				mixdown.getPan());
		for (PackedCollection collection : owned) {
			Assert.assertFalse("A collection was released before the manager", collection.isDestroyed());
		}

		mixdown.destroy();

		for (PackedCollection collection : owned) {
			Assert.assertTrue("A collection the manager created was not released", collection.isDestroyed());
		}

		Assert.assertFalse("The caller's genome parameters were released", params.isDestroyed());
		Assert.assertEquals(GENOME_PARAMS, params.toArray().length);

		mixdown.destroy();
		params.destroy();
	}
}
