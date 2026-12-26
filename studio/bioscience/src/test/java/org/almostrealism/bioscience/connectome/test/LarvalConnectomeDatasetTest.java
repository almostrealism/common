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
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestProperties;
import org.almostrealism.util.TestUtils;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.util.stream.IntStream;

/**
 * The larval whole-brain connectome of Winding et al. (2023), converted by
 * {@code connectome_csr.py --dataset larva}: its spot checks against the source matrix, and one
 * spiking and one rate run with their throughput logged.
 *
 * <p>The converted data lives outside the repository, by default in
 * {@value NeuronConnectomeChecks#DERIVED}{@code /larva/csr} or the directory named by
 * {@value NeuronConnectomeChecks#LARVA_PROPERTY}. Like the other dataset tests these are
 * long-running and excluded from the pipeline profile, and when they run a missing dataset fails
 * them on every host ({@link NeuronConnectomeChecks#requireConnectome}). The same checks run in
 * the pipeline on the hand-made fixture ({@link LarvalConnectomeTest}).</p>
 */
public class LarvalConnectomeDatasetTest extends LarvalConnectomeChecks {
	/**
	 * Every this many neurons, in index order, is driven in the runs. The runs measure
	 * throughput, not a behaviour, so the driven set is an arbitrary but fixed one that does not
	 * depend on whether the optional annotation table was converted.
	 */
	public static final int DRIVEN_STRIDE = 100;

	/** The converted connectome loads with the totals the script recorded. */
	@Test(timeout = 600000)
	@TestDepth(2)
	@TestProperties(longRunning = true, excludeProfiles = TestUtils.PIPELINE)
	public void totals() throws IOException {
		assertTotals(larva());
	}

	/** The spot checks agree with the script's recomputation from the source matrix. */
	@Test(timeout = 1200000)
	@TestDepth(2)
	@TestProperties(longRunning = true, excludeProfiles = TestUtils.PIPELINE)
	public void spotChecks() throws IOException {
		assertSpotChecks(larva());
	}

	/** The spiking model runs 200 ms of the whole larval brain and logs its throughput. */
	@Test(timeout = 2400000)
	@TestDepth(2)
	@TestProperties(longRunning = true, excludeProfiles = TestUtils.PIPELINE)
	public void spikingThroughput() throws IOException {
		File directory = larva();
		assertSpikingRun(directory, driven(directory), 200, 2000);
	}

	/** The dense rate population runs 1 s of the whole larval brain and logs its throughput. */
	@Test(timeout = 2400000)
	@TestDepth(2)
	@TestProperties(longRunning = true, excludeProfiles = TestUtils.PIPELINE)
	public void rateThroughput() throws IOException {
		File directory = larva();
		assertRateRun(directory, driven(directory), 50, 1000);
	}

	/**
	 * Returns the driven neurons of a converted connectome: every {@link #DRIVEN_STRIDE}th index.
	 *
	 * @param directory the converted connectome
	 * @return the driven neuron indices
	 * @throws IOException if the connectome cannot be read
	 */
	private int[] driven(File directory) throws IOException {
		try (NeuronConnectome connectome = NeuronConnectome.load(directory)) {
			return IntStream.range(0, connectome.getNeuronCount()).filter(i -> i % DRIVEN_STRIDE == 0).toArray();
		}
	}
}
