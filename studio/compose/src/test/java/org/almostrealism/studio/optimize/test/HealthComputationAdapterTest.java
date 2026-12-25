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

package org.almostrealism.studio.optimize.test;

import org.almostrealism.audio.WaveOutput;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.studio.health.HealthComputationAdapter;
import org.almostrealism.studio.health.StableDurationHealthComputation;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Checks the lifecycle of the wave outputs a {@link HealthComputationAdapter} creates for
 * itself: the master output and one output per stem are owned by the computation and released
 * when it is destroyed.
 */
public class HealthComputationAdapterTest extends TestSuiteBase {

	/**
	 * Destroying the computation releases the memory of the master output and of every stem
	 * output, and destroying it a second time releases nothing further and does not fail.
	 */
	@Test(timeout = 120000)
	public void destroyReleasesMasterAndStemOutputs() {
		int channels = 3;
		StableDurationHealthComputation health = new StableDurationHealthComputation(channels, true);

		List<WaveOutput> outputs = new ArrayList<>();
		outputs.add(health.getMaster());
		outputs.addAll(health.getStems());
		Assert.assertEquals(channels + 1, outputs.size());

		List<PackedCollection> cursors = new ArrayList<>();
		for (WaveOutput output : outputs) {
			for (int c = 0; c < output.getChannelCount(); c++) {
				cursors.add(output.getCursor(c));
			}
		}

		for (PackedCollection cursor : cursors) {
			Assert.assertFalse("An output was released before the computation", cursor.isDestroyed());
		}

		health.destroy();

		for (PackedCollection cursor : cursors) {
			Assert.assertTrue("An owned output was not released", cursor.isDestroyed());
		}

		Assert.assertNull("The master output is cleared on destroy", health.getMaster());
		Assert.assertNull("The stem outputs are cleared on destroy", health.getStems());

		health.destroy();
	}
}
