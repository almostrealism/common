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

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The larval connectome path on the committed fixture under
 * {@code src/test/resources/connectome/larva-fixture}: ten invented neurons written in the layout
 * of the Winding et al. (2023) data ({@code larva-source}) and converted by
 * {@code connectome_csr.py --dataset larva}. It holds none of the real data, so it runs
 * everywhere; {@link LarvalConnectomeDatasetTest} runs the same checks on the converted dataset.
 */
public class LarvalConnectomeTest extends LarvalConnectomeChecks {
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

	/**
	 * The fixture holds its tensors in the text layout, and the connectome's checksum is the
	 * digest of that file as the script recorded it in {@code SHA256SUMS}.
	 */
	@Test(timeout = 120000)
	public void textLayoutChecksum() throws IOException {
		File fixture = larvaFixture();
		Assert.assertFalse(new File(fixture, NeuronConnectome.TENSORS_FILE).exists());
		String recorded = Files.readAllLines(new File(fixture, "SHA256SUMS").toPath()).stream()
				.filter(line -> line.endsWith("  " + NeuronConnectome.TEXT_TENSORS_FILE))
				.map(line -> line.split(" ")[0]).findFirst().orElseThrow();
		try (NeuronConnectome connectome = NeuronConnectome.load(fixture)) {
			assertEquals(recorded, connectome.getChecksum());
		}
	}

	/** A text layout whose tensor holds a value that is not an integer is refused. */
	@Test(timeout = 120000)
	public void textLayoutRefusesNonInteger() throws IOException {
		Path directory = Files.createTempDirectory("larva-text");
		try {
			Files.copy(new File(larvaFixture(), NeuronConnectome.NEURONS_FILE).toPath(),
					directory.resolve(NeuronConnectome.NEURONS_FILE));
			String tensors = Files.readString(new File(larvaFixture(), NeuronConnectome.TEXT_TENSORS_FILE).toPath());
			Files.writeString(directory.resolve(NeuronConnectome.TEXT_TENSORS_FILE),
					tensors.replace("\"weights\": [1,", "\"weights\": [1.5,"));
			try {
				NeuronConnectome.load(directory.toFile()).destroy();
				Assert.fail("a fractional weight was accepted");
			} catch (IllegalArgumentException e) {
				Assert.assertTrue(e.getMessage(), e.getMessage().contains("weights"));
			}
		} finally {
			for (String name : new String[] { NeuronConnectome.NEURONS_FILE, NeuronConnectome.TEXT_TENSORS_FILE }) {
				Files.deleteIfExists(directory.resolve(name));
			}
			Files.delete(directory);
		}
	}

	/**
	 * Requiring a converted connectome asks for the tensors file the loader reads, so a directory
	 * in the text layout is found, and a directory holding neither layout fails rather than skips.
	 */
	@Test(timeout = 120000)
	public void requireConnectomeFollowsLoader() throws IOException {
		File fixture = larvaFixture();
		assertEquals(new File(fixture, NeuronConnectome.TEXT_TENSORS_FILE), NeuronConnectome.tensorsFile(fixture));
		assertEquals(fixture.getAbsoluteFile(),
				requireConnectome("AR_LARVA_FIXTURE_UNSET", fixture.getPath()).getAbsoluteFile());

		Path empty = Files.createTempDirectory("larva-empty");
		try {
			requireConnectome("AR_LARVA_FIXTURE_UNSET", empty.toString());
			Assert.fail("a directory holding neither tensors layout was accepted");
		} catch (AssertionError e) {
			Assert.assertTrue(e.getMessage(), e.getMessage().contains(NeuronConnectome.TEXT_TENSORS_FILE));
		} finally {
			Files.delete(empty);
		}
	}

	/** The dense rate population runs on the fixture with its sensory neurons driven. */
	@Test(timeout = 300000)
	public void rate() throws IOException {
		assertRateRun(larvaFixture(), SENSORY, 10, 200);
	}
}
