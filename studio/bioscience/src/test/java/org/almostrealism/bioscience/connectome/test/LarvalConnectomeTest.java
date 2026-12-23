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

package org.almostrealism.bioscience.connectome.test;

import org.almostrealism.bioscience.connectome.NeuronConnectome;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;

/**
 * The larval connectome path on the committed fixture under
 * {@code src/test/resources/connectome/larva-fixture}: ten invented neurons written in the layout
 * of the Winding et al. (2023) data ({@code larva-source}) and converted by
 * {@code connectome_csr.py --dataset larva}. It holds none of the real data, so it runs
 * everywhere; {@link LarvalConnectomeDatasetTest} runs the same checks on the converted dataset.
 */
public class LarvalConnectomeTest extends LarvalConnectomeChecks {
	// TODO(review): larva-fixture/connectome.safetensors is untracked (binary, refused by the harness); commit it by hand.

	/** The indices of the two neurons of type {@code sensory-A}, the driven neurons of the runs. */
	private static final int[] SENSORY = { 0, 2 };

	/** The loaded counts and totals agree with the metadata the script wrote. */
	@Test(timeout = 120000)
	public void totals() throws IOException {
		assertTotals(larvaFixture());
	}

	/**
	 * Every neuron of the fixture agrees with the script's recomputation from the source matrix
	 * by skeleton id, including the autapse of 7505 and the unconnected 8010.
	 */
	@Test(timeout = 300000)
	public void spotChecks() throws IOException {
		assertSpotChecks(larvaFixture());
	}

	/**
	 * The skeleton ids keep the matrix's column order, the annotation table's types, transmitters
	 * and sides are read, its inhibitory transmitters set the signs, and a neuron it does not list
	 * is excitatory with empty annotations.
	 */
	@Test(timeout = 120000)
	public void annotationsAndSigns() throws IOException {
		try (NeuronConnectome connectome = NeuronConnectome.load(larvaFixture())) {
			assertEquals(10, connectome.getNeuronCount());
			assertEquals(17, connectome.getEdgeCount());
			for (int i = 0; i < 10; i++) {
				assertEquals(i == 9 ? 8010L : 7101L + 101L * i, connectome.getBodyId(i));
			}

			Assert.assertArrayEquals(SENSORY, connectome.indicesOfType("sensory-A"::equals));
			assertEquals("gaba", connectome.getTransmitter(1));
			assertEquals("glutamate", connectome.getTransmitter(4));
			assertEquals("M", connectome.getSide(6));
			assertEquals("", connectome.getType(8));
			assertEquals("", connectome.getSide(9));

			double[] signs = connectome.getSigns().toArray();
			Assert.assertArrayEquals(new double[] { 1, -1, 1, 1, -1, 1, 1, 1, 1, 1 }, signs, 0.0);
		}
	}

	/** The spiking model runs on the fixture with its sensory neurons driven. */
	@Test(timeout = 300000)
	public void spiking() throws IOException {
		assertSpikingRun(larvaFixture(), SENSORY, 50, 500);
	}

	/** The dense rate population runs on the fixture with its sensory neurons driven. */
	@Test(timeout = 300000)
	public void rate() throws IOException {
		assertRateRun(larvaFixture(), SENSORY, 10, 200);
	}
}
