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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.almostrealism.bioscience.connectome.NeuronConnectome;
import org.almostrealism.collect.PackedCollection;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * {@link NeuronConnectome} on the synthetic connectome committed under
 * {@code src/test/resources/connectome/synthetic}, written by
 * {@code connectome_csr.py --dataset synthetic} through the same path as the real datasets: 40
 * neurons, body id {@code 1000 + 7 i}, type {@code T(i mod 5)}, every third neuron inhibitory.
 * Needs no dataset, so it runs everywhere.
 */
public class NeuronConnectomeTest extends NeuronConnectomeChecks {
	/** The number of neurons of the synthetic connectome. */
	private static final int NEURONS = 40;

	/**
	 * The averaging matrix of groups of neurons, multiplied on the device with the per-neuron
	 * vector {@code i * i + 0.5},
	 * gives the mean of the vector over each group, overlapping groups included, and invalid groups
	 * are rejected.
	 */
	@Test(timeout = 120000)
	public void groupAveragesAreGroupMeans() throws IOException {
		try (NeuronConnectome connectome = NeuronConnectome.load(synthetic())) {
			int[][] groups = { connectome.indicesOfType("T0"::equals), { 3 }, { 0, 1, 2, 3, 39 } };
			try (PackedCollection averages = connectome.groupAverages(groups).evaluate()) {
				assertEquals(groups.length, averages.getShape().length(0));
				assertEquals(NEURONS, averages.getShape().length(1));

				try (PackedCollection means = matmul(cp(averages),
						integers(0, NEURONS).multiply(integers(0, NEURONS)).add(c(0.5))).evaluate()) {
					double[] actual = means.toArray();
					assertEquals(groups.length, actual.length);
					for (int g = 0; g < groups.length; g++) {
						double expected = IntStream.of(groups[g]).mapToDouble(i -> i * i + 0.5).average().orElseThrow();
						assertEquals("group " + g, expected, actual[g], 1e-3 * expected);
					}
				}
			}

			assertRejected(() -> connectome.groupAverages());
			assertRejected(() -> connectome.groupAverages(new int[0]));
			assertRejected(() -> connectome.groupAverages(new int[] { 0 }, new int[] { NEURONS }));
			assertRejected(() -> connectome.groupAverages(new int[] { 2, 2 }));
		}
	}

	/**
	 * Destroying the connectome releases the tensors it loaded and the index collections of its
	 * ordering, all of which it owns, and destroying it a second time does not fail.
	 */
	@Test(timeout = 120000)
	public void destroyReleasesTensorsAndOrdering() throws IOException {
		NeuronConnectome connectome = NeuronConnectome.load(synthetic());
		List<PackedCollection> owned = List.of(connectome.getSigns(),
				connectome.getOrdering().getRowOffsets(), connectome.getOrdering().getColumns());
		for (PackedCollection collection : owned) {
			Assert.assertFalse("A collection was released before the connectome", collection.isDestroyed());
		}

		connectome.destroy();
		for (PackedCollection collection : owned) {
			Assert.assertTrue("An owned collection was not released", collection.isDestroyed());
		}

		connectome.destroy();
	}

	/** The loaded counts and totals agree with the metadata the script wrote. */
	@Test(timeout = 120000)
	public void totals() throws IOException {
		assertTotals(synthetic());
	}

	/** Every spot-checked neuron agrees with the script's recomputation from the edge list. */
	@Test(timeout = 300000)
	public void spotChecks() throws IOException {
		assertSpotChecks(synthetic());
	}

	/**
	 * The committed FlyWire sugar circuit, a real connectome cut from the 630 snapshot, loads with
	 * the totals the script recorded.
	 */
	@Test(timeout = 120000)
	public void sugarCircuitTotals() throws IOException {
		assertTotals(sugarCircuit());
	}

	/**
	 * The sugar circuit's spot checks, including MN9 and a sugar GRN, agree with the script's
	 * recomputation from the FlyWire source table, restricted to the circuit's neurons.
	 */
	@Test(timeout = 300000)
	public void sugarCircuitSpotChecks() throws IOException {
		assertSpotChecks(sugarCircuit());
	}

	/**
	 * The sparse product of the loaded matrix with a vector equals the product of the dense
	 * matrix, read element by element through the ordering, with the same vector.
	 */
	@Test(timeout = 120000)
	public void sparseProductMatchesDense() throws IOException {
		try (NeuronConnectome connectome = NeuronConnectome.load(synthetic());
			 PackedCollection x = integers(0, NEURONS).mod(7).subtract(3.0).evaluate();
			 PackedCollection dense = cp(connectome.getWeights()).multiply(1.0).evaluate();
			 PackedCollection y = matmul(cp(connectome.getWeights()), cp(x)).evaluate()) {
			double[] matrix = dense.toArray();
			double[] input = x.toArray();
			double[] result = y.toArray();
			assertEquals(NEURONS * NEURONS, matrix.length);
			assertEquals(connectome.getEdgeCount(),
					IntStream.range(0, matrix.length).filter(i -> matrix[i] != 0.0).count());

			for (int i = 0; i < NEURONS; i++) {
				int row = i;
				double expected = IntStream.range(0, NEURONS).mapToDouble(j -> matrix[row * NEURONS + j] * input[j]).sum();
				assertEquals("row " + i, expected, result[i], 0.0);
			}
		}
	}

	/**
	 * Body ids, types, transmitters, sides and signs are looked up by index and by body id, and a mask
	 * selects exactly the given neurons.
	 */
	@Test(timeout = 120000)
	public void lookups() throws IOException {
		try (NeuronConnectome connectome = NeuronConnectome.load(synthetic());
			 PackedCollection mask = connectome.mask(3, 17, 39).evaluate()) {
			assertEquals(NEURONS, connectome.getNeuronCount());
			for (int i = 0; i < NEURONS; i++) {
				assertEquals(1000 + 7L * i, connectome.getBodyId(i));
				assertEquals(i, connectome.indexOf(1000 + 7L * i));
				assertEquals("T" + (i % 5), connectome.getType(i));
				assertEquals(i % 3 == 2 ? "gaba" : "acetylcholine", connectome.getTransmitter(i));
				assertEquals(i % 2 == 0 ? "L" : "R", connectome.getSide(i));
				assertEquals(i % 3 == 2 ? -1.0 : 1.0, connectome.getSigns().toDouble(i), 0.0);
			}

			Assert.assertArrayEquals(new int[] { 1, 6, 11, 16, 21, 26, 31, 36 }, connectome.indicesOfType("T1"::equals));
			Assert.assertArrayEquals(new int[] { 2, 0 }, connectome.indicesOf(1014, 1000));
			assertRejected(() -> connectome.indexOf(1001));
			assertRejected(() -> connectome.mask(3, 3));
			assertRejected(() -> connectome.mask(NEURONS));

			double[] values = mask.toArray();
			assertEquals(NEURONS, values.length);
			for (int i = 0; i < NEURONS; i++) {
				assertEquals("mask " + i, i == 3 || i == 17 || i == 39 ? 1.0 : 0.0, values[i], 0.0);
			}
		}
	}

	/**
	 * A mask over a large set of neurons evaluates, through the optimizing {@code evaluate()}, to
	 * exactly the selected neurons. The mask is one sum over a comparison per index, so the graph
	 * stays shallow; a chain of one nested sum per index overflowed the optimizer's estimate of
	 * the expansion width long before this many indices.
	 */
	@Test(timeout = 300000)
	public void maskOfManyNeurons() throws IOException {
		try (NeuronConnectome connectome = NeuronConnectome.load(sugarCircuit())) {
			int n = connectome.getNeuronCount();
			int[] selected = IntStream.range(0, n).filter(i -> i % 3 != 1).toArray();
			Assert.assertTrue(selected.length > 200);

			try (PackedCollection mask = connectome.mask(selected).evaluate()) {
				double[] values = mask.toArray();
				assertEquals(n, values.length);
				for (int i = 0; i < n; i++) {
					assertEquals("mask " + i, i % 3 != 1 ? 1.0 : 0.0, values[i], 0.0);
				}
			}
		}
	}

	/**
	 * A mask of a single neuron, a sum of one comparison, selects exactly that neuron at either end
	 * of the index range, and a mask of no neuron or of an index below zero is rejected.
	 */
	@Test(timeout = 120000)
	public void maskOfOneNeuronAndBoundaries() throws IOException {
		try (NeuronConnectome connectome = NeuronConnectome.load(synthetic())) {
			for (int index : new int[] { 0, NEURONS - 1 }) {
				try (PackedCollection mask = connectome.mask(index).evaluate()) {
					double[] values = mask.toArray();
					assertEquals(NEURONS, values.length);
					for (int i = 0; i < NEURONS; i++) {
						assertEquals("mask of " + index + " at " + i, i == index ? 1.0 : 0.0, values[i], 0.0);
					}
				}
			}

			assertRejected(() -> connectome.mask());
			assertRejected(() -> connectome.mask(-1));
		}
	}

	/**
	 * A neuron table in the current six-column schema loads its sides, and the same table in the
	 * legacy five-column schema, written before the side was annotated, loads with every side
	 * empty and every other annotation intact.
	 */
	@Test(timeout = 60000)
	public void loadsSixAndLegacyFiveColumnTables() throws IOException {
		List<String> lines = Files.readAllLines(new File(synthetic(), NeuronConnectome.NEURONS_FILE).toPath(),
				StandardCharsets.UTF_8);
		lines.removeIf(String::isEmpty);
		Assert.assertEquals(6, lines.get(0).split("\t", -1).length);

		List<String> legacy = lines.stream()
				.map(line -> line.substring(0, line.lastIndexOf('\t')))
				.collect(Collectors.toList());

		for (List<String> table : List.of(lines, legacy)) {
			boolean sides = table == lines;
			withNeuronTable(table, directory -> {
				try (NeuronConnectome connectome = NeuronConnectome.load(directory)) {
					assertEquals(NEURONS, connectome.getNeuronCount());
					for (int i = 0; i < NEURONS; i++) {
						assertEquals(1000 + 7L * i, connectome.getBodyId(i));
						assertEquals("T" + (i % 5), connectome.getType(i));
						assertEquals(i % 3 == 2 ? "gaba" : "acetylcholine", connectome.getTransmitter(i));
						assertEquals(sides ? (i % 2 == 0 ? "L" : "R") : "", connectome.getSide(i));
					}
				}
			});
		}
	}

	/**
	 * A legacy five-column table whose rows carry a sixth field is rejected, since its rows must
	 * match the width its header declares.
	 */
	@Test(timeout = 60000)
	public void rejectsLegacyTableWithWideRows() throws IOException {
		List<String> lines = Files.readAllLines(new File(synthetic(), NeuronConnectome.NEURONS_FILE).toPath(),
				StandardCharsets.UTF_8);
		lines.removeIf(String::isEmpty);
		String header = lines.get(0);
		lines.set(0, header.substring(0, header.lastIndexOf('\t')));

		withNeuronTable(lines, directory -> {
			try {
				NeuronConnectome.load(directory).destroy();
				Assert.fail("A legacy header over six-column rows was accepted");
			} catch (IllegalArgumentException expected) {
				log("rejected=" + expected.getMessage());
			}
		});
	}

	/**
	 * Writes a neuron table beside the synthetic connectome's tensors in a temporary directory, runs
	 * a check over that directory and deletes it.
	 *
	 * @param table the lines of the neuron table
	 * @param check the check, given the directory
	 * @throws IOException if the directory cannot be written or loaded
	 */
	private void withNeuronTable(List<String> table, ConnectomeDirectoryCheck check) throws IOException {
		Path directory = Files.createTempDirectory("connectome");
		try {
			Files.copy(new File(synthetic(), NeuronConnectome.TENSORS_FILE).toPath(),
					directory.resolve(NeuronConnectome.TENSORS_FILE));
			Files.write(directory.resolve(NeuronConnectome.NEURONS_FILE),
					String.join("\n", table).getBytes(StandardCharsets.UTF_8));
			check.accept(directory.toFile());
		} finally {
			Files.deleteIfExists(directory.resolve(NeuronConnectome.NEURONS_FILE));
			Files.deleteIfExists(directory.resolve(NeuronConnectome.TENSORS_FILE));
			Files.delete(directory);
		}
	}

	/** A check over a connectome directory that may fail to read it. */
	private interface ConnectomeDirectoryCheck {
		/**
		 * Runs the check.
		 *
		 * @param directory the connectome directory
		 * @throws IOException if the directory cannot be read
		 */
		void accept(File directory) throws IOException;
	}

	/** A neuron table without the expected header is rejected before any tensor is loaded. */
	@Test(timeout = 60000)
	public void rejectsMalformedNeuronTable() throws IOException {
		Path directory = Files.createTempDirectory("connectome");
		try {
			Files.copy(new File(synthetic(), NeuronConnectome.TENSORS_FILE).toPath(),
					directory.resolve(NeuronConnectome.TENSORS_FILE));
			Files.write(directory.resolve(NeuronConnectome.NEURONS_FILE),
					"id\ttype\n1\tA\n".getBytes(StandardCharsets.UTF_8));
			try {
				NeuronConnectome.load(directory.toFile()).destroy();
				Assert.fail("A malformed neuron table was accepted");
			} catch (IllegalArgumentException expected) {
				log("rejected=" + expected.getMessage());
			}
		} finally {
			Files.delete(directory.resolve(NeuronConnectome.NEURONS_FILE));
			Files.delete(directory.resolve(NeuronConnectome.TENSORS_FILE));
			Files.delete(directory);
		}
	}

	/**
	 * A neuron table listing a body id twice is rejected, and because the ids are validated before
	 * the ordering is built, no native ordering buffers are retained by the rejected load.
	 */
	@Test(timeout = 60000)
	public void rejectsDuplicateBodyId() throws IOException {
		Path directory = Files.createTempDirectory("connectome");
		try {
			Files.copy(new File(synthetic(), NeuronConnectome.TENSORS_FILE).toPath(),
					directory.resolve(NeuronConnectome.TENSORS_FILE));
			List<String> lines = Files.readAllLines(new File(synthetic(), NeuronConnectome.NEURONS_FILE).toPath(),
					StandardCharsets.UTF_8);
			lines.removeIf(String::isEmpty);
			String[] first = lines.get(1).split("\t", -1);
			String[] second = lines.get(2).split("\t", -1);
			second[0] = first[0];
			lines.set(2, String.join("\t", second));
			Files.write(directory.resolve(NeuronConnectome.NEURONS_FILE),
					String.join("\n", lines).getBytes(StandardCharsets.UTF_8));
			try {
				NeuronConnectome.load(directory.toFile()).destroy();
				Assert.fail("A duplicate body id was accepted");
			} catch (IllegalArgumentException expected) {
				log("rejected=" + expected.getMessage());
			}
		} finally {
			Files.delete(directory.resolve(NeuronConnectome.NEURONS_FILE));
			Files.delete(directory.resolve(NeuronConnectome.TENSORS_FILE));
			Files.delete(directory);
		}
	}

	/**
	 * The checksum of a loaded connectome is the SHA-256 of its tensors file that the conversion
	 * script recorded in {@code SHA256SUMS}.
	 */
	@Test(timeout = 120000)
	public void checksumMatchesRecordedDigest() throws IOException {
		String recorded = Files.readAllLines(new File(synthetic(), "SHA256SUMS").toPath(), StandardCharsets.UTF_8)
				.stream().map(line -> line.split("\\s+"))
				.filter(fields -> fields[1].equals(NeuronConnectome.TENSORS_FILE))
				.map(fields -> fields[0]).findFirst().orElseThrow();
		try (NeuronConnectome connectome = NeuronConnectome.load(synthetic())) {
			Assert.assertEquals(recorded, connectome.getChecksum());
		}
	}

	/**
	 * The shuffle lookup the dataset tests share accepts a shuffle written from the connectome by
	 * the named mode and seed, and fails a shuffle whose metadata records another seed or whose
	 * totals differ from the connectome's. The shuffles are copies of the synthetic connectome
	 * whose metadata records a weight shuffle, written to a temporary directory.
	 */
	@Test(timeout = 120000)
	public void shuffleLookupChecksProvenance() throws IOException {
		Path shuffles = Files.createTempDirectory("connectome-shuffles");
		try {
			writeShuffle(shuffles, "weights-0", 0, 0);
			writeShuffle(shuffles, "weights-1", 0, 0);
			writeShuffle(shuffles, "weights-2", 2, 1);
			String property = "AR_SYNTHETIC_SHUFFLES_UNSET";
			File accepted = requireShuffle(synthetic(), property, shuffles.toString(), "weights", 0);
			Assert.assertEquals(shuffles.resolve("weights-0").toFile(), accepted);

			for (int seed : new int[] { 1, 2 }) {
				try {
					requireShuffle(synthetic(), property, shuffles.toString(), "weights", seed);
					Assert.fail("Accepted shuffle weights-" + seed);
				} catch (AssertionError expected) {
					log("rejected=" + expected.getMessage());
				}
			}
		} finally {
			try (Stream<Path> paths = Files.walk(shuffles)) {
				paths.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
			}
		}
	}

	/**
	 * Writes a copy of the synthetic connectome whose metadata records a weight shuffle.
	 *
	 * @param shuffles     the directory of the shuffles
	 * @param name         the name of the shuffle's directory
	 * @param seed         the seed the metadata records
	 * @param extraSynapse the number added to the recorded synapse total
	 * @throws IOException if a file cannot be copied or written
	 */
	private void writeShuffle(Path shuffles, String name, int seed, int extraSynapse) throws IOException {
		Path directory = Files.createDirectory(shuffles.resolve(name));
		File[] files = synthetic().listFiles();
		Assert.assertNotNull(files);
		for (File file : files) {
			Files.copy(file.toPath(), directory.resolve(file.getName()));
		}

		ObjectNode metadata = (ObjectNode) json(directory.toFile(), METADATA_FILE);
		metadata.put("synapses", metadata.get("synapses").asLong() + extraSynapse);
		metadata.putObject("shuffle").put("mode", "weights").put("seed", seed);
		new ObjectMapper().writeValue(directory.resolve(METADATA_FILE).toFile(), metadata);
	}

	/**
	 * Asserts that an operation is rejected with an {@link IllegalArgumentException}.
	 *
	 * @param operation the operation
	 */
	private void assertRejected(Runnable operation) {
		try {
			operation.run();
			Assert.fail("The operation was accepted");
		} catch (IllegalArgumentException expected) {
			log("rejected=" + expected.getMessage());
		}
	}
}
