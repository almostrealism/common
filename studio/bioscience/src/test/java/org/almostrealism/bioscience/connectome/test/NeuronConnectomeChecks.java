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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.almostrealism.compute.ComputeRequirement;
import org.almostrealism.bioscience.connectome.ConnectomeNetwork;
import org.almostrealism.bioscience.connectome.NeuronConnectome;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.io.SystemUtils;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.util.TestSuiteBase;

import java.io.File;
import java.io.IOException;
import java.io.Reader;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.StreamSupport;

/**
 * The checks a connectome written by {@code studio/bioscience/scripts/connectome_csr.py} must
 * pass once loaded by {@link NeuronConnectome}, shared by the test on the committed synthetic
 * connectome and the tests on the full datasets.
 *
 * <p>The incoming side of a neuron is read from the compressed rows on the host, through a
 * separate {@link StateDictionary} over the same files. The outgoing side is a column of the
 * matrix, computed on the device by the sparse product of the loaded matrix with the neuron's
 * mask. Both are compared with {@code spot-checks.json}, which the script recomputed from the
 * source table by body id, and the totals with {@code connectome.json}.</p>
 */
public abstract class NeuronConnectomeChecks extends TestSuiteBase {
	/** The metadata file written by the conversion script. */
	public static final String METADATA_FILE = "connectome.json";

	/** The spot-check file written by the conversion script. */
	public static final String SPOT_CHECKS_FILE = "spot-checks.json";

	/**
	 * Returns the directory of a file of the test resources.
	 *
	 * @param resource the classpath path of a file in the directory
	 * @return the directory
	 */
	protected File resourceDirectory(String resource) {
		return resourceDirectory(getClass(), resource);
	}

	/**
	 * Returns the directory of a file of the test resources, found through a given class, so a
	 * test that does not extend this class can locate a committed fixture the same way.
	 *
	 * @param owner    the class whose loader finds the resource
	 * @param resource the classpath path of a file in the directory
	 * @return the directory
	 */
	protected static File resourceDirectory(Class<?> owner, String resource) {
		try {
			return new File(owner.getResource(resource).toURI()).getParentFile();
		} catch (URISyntaxException e) {
			throw new IllegalStateException(e);
		}
	}

	/**
	 * The entries of {@code connectome.json} a shuffle shares with the connectome it was written
	 * from: its dataset, source and source checksums, edge filter and sign rule, the neuron, edge,
	 * synapse, excitatory-edge, inhibitory-edge and inhibitory-neuron totals, and the largest
	 * in-degree, all of which a shuffle of either mode preserves.
	 */
	public static final String[] SHUFFLE_PROVENANCE_KEYS = {
			"dataset", "source", "source_sha256", "neurons_rule", "sign", "min_count",
			"neurons", "edges", "synapses", "excitatory_edges", "inhibitory_edges",
			"inhibitory_neurons", "max_in_degree"
	};

	/** The directory under which converted datasets live by default. */
	public static final String DERIVED = "/Users/Shared/models-derived";

	/** The property or environment variable naming the converted MaleCNS directory. */
	public static final String MALE_CNS_PROPERTY = "AR_MALE_CNS_CSR";

	/** The property or environment variable naming the converted FlyWire 630 directory. */
	public static final String FLYWIRE_630_PROPERTY = "AR_FLYWIRE_630_CSR";

	/** The property or environment variable naming the converted FlyWire 783 directory. */
	public static final String FLYWIRE_783_PROPERTY = "AR_FLYWIRE_783_CSR";

	/** The property or environment variable naming the converted larval connectome directory. */
	public static final String LARVA_PROPERTY = "AR_LARVA_CSR";

	/**
	 * Returns the directory of a converted connectome kept outside the repository, requiring it
	 * on every host: a test that asks for a full dataset runs only when someone asks for it (they
	 * are long-running and excluded from the pipeline profile), so its absence is an error, never
	 * a skip. The file required is the one {@link NeuronConnectome#load(File)} reads the tensors
	 * from ({@link NeuronConnectome#tensorsFile(File)}), so a dataset converted in either layout is
	 * found, and the failure names the text layout's file when neither is present.
	 *
	 * @param property         the property or environment variable naming the directory
	 * @param defaultDirectory the directory used when it is not set
	 * @return the directory
	 */
	protected File requireConnectome(String property, String defaultDirectory) {
		File directory = new File(SystemUtils.getProperty(property, defaultDirectory));
		return requireResourceIn(property, defaultDirectory, NeuronConnectome.tensorsFile(directory).getName(),
				ComputeRequirement.GPU, ComputeRequirement.CPU);
	}

	/**
	 * Returns the converted MaleCNS directory, failing the test when it is absent.
	 *
	 * @return the directory
	 */
	protected File maleCns() {
		return requireConnectome(MALE_CNS_PROPERTY, DERIVED + "/male-cns/csr");
	}

	/**
	 * Returns the converted FlyWire 630 directory, failing the test when it is absent.
	 *
	 * @return the directory
	 */
	protected File flywire630() {
		return requireConnectome(FLYWIRE_630_PROPERTY, DERIVED + "/flywire/csr-630");
	}

	/**
	 * Returns the converted FlyWire 783 directory, failing the test when it is absent.
	 *
	 * @return the directory
	 */
	protected File flywire783() {
		return requireConnectome(FLYWIRE_783_PROPERTY, DERIVED + "/flywire/csr-783");
	}

	/**
	 * Returns the converted larval whole-brain connectome of Winding et al. (2023), failing the
	 * test when it is absent.
	 *
	 * @return the directory
	 */
	protected File larva() {
		return requireConnectome(LARVA_PROPERTY, DERIVED + "/larva/csr");
	}

	/**
	 * Returns the directory of the committed larval fixture, written by
	 * {@code connectome_csr.py --dataset larva} from the hand-made source fixture under
	 * {@code src/test/resources/connectome/larva-source}, which is in the layout of the larval
	 * dataset but holds none of its data. It is small enough to hold its tensors in the text layout
	 * ({@code --text}), {@link NeuronConnectome#TEXT_TENSORS_FILE}.
	 *
	 * @return the directory
	 */
	protected File larvaFixture() {
		return resourceDirectory("/connectome/larva-fixture/" + NeuronConnectome.TEXT_TENSORS_FILE);
	}

	/**
	 * Returns the directory of the committed synthetic connectome, written by
	 * {@code connectome_csr.py --dataset synthetic}.
	 *
	 * @return the directory
	 */
	protected File synthetic() {
		return resourceDirectory("/connectome/synthetic/" + NeuronConnectome.TENSORS_FILE);
	}

	/**
	 * Returns the directory of the committed FlyWire 630 sugar circuit, written by
	 * {@code brian2_reference.py circuit}: the 451 neurons that fire in the Brian2 sugar
	 * experiment at 200 Hz, including the 21 sugar GRNs and MN9, with every edge joining two of
	 * them.
	 *
	 * @return the directory
	 */
	protected File sugarCircuit() {
		return resourceDirectory("/connectome/sugar-circuit/" + NeuronConnectome.TENSORS_FILE);
	}

	/**
	 * Reads a JSON file of a connectome directory.
	 *
	 * @param directory the connectome directory
	 * @param name      the file name
	 * @return the parsed JSON
	 * @throws IOException if the file cannot be read
	 */
	protected static JsonNode json(File directory, String name) throws IOException {
		try (Reader reader = Files.newBufferedReader(new File(directory, name).toPath(), StandardCharsets.UTF_8)) {
			return new ObjectMapper().readTree(reader);
		}
	}

	/**
	 * Returns the synapse weight a Brian2 reference ran with: the recorded one, or the model's for
	 * a manifest that predates recording it.
	 *
	 * @param manifest the reference's manifest
	 * @return the synaptic potential of one synapse in millivolts
	 */
	protected static double synapseWeight(JsonNode manifest) {
		return manifest.has("synapse_mv") ? manifest.get("synapse_mv").asDouble() : ConnectomeNetwork.SYNAPSE_WEIGHT;
	}

	/**
	 * Returns the neuron indices a Brian2 reference's manifest records under a key, or none when
	 * the manifest predates recording them (as for the optional second stimulated set and the
	 * silenced neurons).
	 *
	 * @param manifest the reference's manifest
	 * @param key      the key of the indices
	 * @return the indices
	 */
	protected static int[] indices(JsonNode manifest, String key) {
		return !manifest.has(key) ? new int[0]
				: StreamSupport.stream(manifest.get(key).spliterator(), false)
						.mapToInt(JsonNode::asInt).toArray();
	}

	/**
	 * Returns the body ids a Brian2 reference's manifest records under a key, where they are
	 * written as strings, or none when the manifest predates recording them.
	 *
	 * @param manifest the reference's manifest
	 * @param key      the key of the body ids
	 * @return the body ids
	 */
	protected static long[] bodyIds(JsonNode manifest, String key) {
		return !manifest.has(key) ? new long[0]
				: StreamSupport.stream(manifest.get(key).spliterator(), false)
						.mapToLong(e -> Long.parseLong(e.asText())).toArray();
	}

	/**
	 * Returns the directory of one shuffle of a converted connectome, named {@code <mode>-<seed>},
	 * failing the test on every host when its tensors are absent. It only locates the shuffle;
	 * the caller verifies that it was written from the real connectome by the given mode and seed:
	 * a shuffle of either mode preserves the edge count and the multiset of signed entries, so its
	 * {@link #SHUFFLE_PROVENANCE_KEYS} must equal those of the real connectome, its stored tensors
	 * must agree with its own totals ({@link #assertTotals}), and its {@code shuffle} record must
	 * name the mode and seed.
	 *
	 * @param property         the property or environment variable naming the shuffles' directory
	 * @param defaultDirectory the shuffles' directory when it is not set
	 * @param mode             the shuffle mode, as {@code connectome_csr.py --shuffle} names it
	 * @param seed             the shuffle seed
	 * @return the directory of the shuffle
	 */
	protected File shuffleDirectory(String property, String defaultDirectory, String mode, int seed) {
		String name = mode + "-" + seed;
		return new File(requireResourceIn(property, defaultDirectory,
				name + "/" + NeuronConnectome.TENSORS_FILE, ComputeRequirement.GPU, ComputeRequirement.CPU), name);
	}

	/**
	 * Reads the compressed rows of a connectome directory on the host, independently of
	 * {@link NeuronConnectome}: through a separate {@link StateDictionary} over
	 * {@link NeuronConnectome#TENSORS_FILE}, or, when there is none, by parsing the text layout's
	 * {@link NeuronConnectome#TEXT_TENSORS_FILE}.
	 *
	 * @param directory the connectome directory
	 * @return {@code row_offsets}, {@code presynaptic} and {@code weights}, by name
	 * @throws IOException if a file cannot be read
	 */
	protected static Map<String, int[]> rawTensors(File directory) throws IOException {
		String[] names = { "row_offsets", "presynaptic", "weights" };
		Map<String, int[]> tensors = new HashMap<>();
		if (new File(directory, NeuronConnectome.TENSORS_FILE).exists()) {
			try (StateDictionary raw = new StateDictionary(directory.getPath())) {
				for (String name : names) tensors.put(name, raw.require(name).toIntArray());
			}
		} else {
			JsonNode text = json(directory, NeuronConnectome.TEXT_TENSORS_FILE);
			for (String name : names) {
				tensors.put(name, StreamSupport.stream(text.get(name).spliterator(), false)
						.mapToInt(JsonNode::asInt).toArray());
			}
		}

		return tensors;
	}

	/**
	 * Checks the loaded neuron and edge counts and the synapse and inhibitory-edge totals of the
	 * stored entries against {@code connectome.json}.
	 *
	 * @param directory the connectome directory
	 * @throws IOException if a file cannot be read
	 */
	protected void assertTotals(File directory) throws IOException {
		JsonNode metadata = json(directory, METADATA_FILE);

		try (NeuronConnectome connectome = NeuronConnectome.load(directory)) {
			assertEquals(metadata.get("neurons").asInt(), connectome.getNeuronCount());
			assertEquals(metadata.get("edges").asInt(), connectome.getEdgeCount());

			int[] weights = rawTensors(directory).get("weights");
			assertEquals(metadata.get("synapses").asLong(),
					IntStream.of(weights).mapToLong(Math::abs).sum());
			assertEquals(metadata.get("inhibitory_edges").asLong(),
					IntStream.of(weights).filter(w -> w < 0).count());
			log("dataset=" + metadata.get("dataset").asText() + " neurons="
					+ connectome.getNeuronCount() + " edges=" + connectome.getEdgeCount());
		}
	}

	/**
	 * Checks every spot-checked neuron: its index and body id, its in-degree, incoming synapses
	 * and strongest presynaptic partners from the compressed rows, and its out-degree, outgoing
	 * synapses and sign from the column computed on the device. The column comes from a sparse
	 * product over the whole matrix, so on a dataset with more than 2^24 entries it reads entries
	 * whose positions are beyond the range FP32 holds exactly.
	 *
	 * @param directory the connectome directory
	 * @throws IOException if a file cannot be read
	 */
	protected void assertSpotChecks(File directory) throws IOException {
		JsonNode checks = json(directory, SPOT_CHECKS_FILE);
		assertTrue(checks.size() > 0);

		try (NeuronConnectome connectome = NeuronConnectome.load(directory)) {
			Map<String, int[]> raw = rawTensors(directory);
			int[] offsets = raw.get("row_offsets");
			int[] presynaptic = raw.get("presynaptic");
			int[] weights = raw.get("weights");
			double[] signs = connectome.getSigns().toArray();

			for (JsonNode element : checks) {
				JsonNode check = element;
				int index = check.get("index").asInt();
				assertEquals(index, connectome.indexOf(check.get("body_id").asLong()));
				assertEquals(check.get("body_id").asLong(), connectome.getBodyId(index));

				int start = offsets[index];
				int end = offsets[index + 1];
				assertEquals(check.toString(), check.get("in_degree").asInt(), end - start);
				assertEquals(check.toString(), check.get("in_synapses").asLong(),
						IntStream.range(start, end).mapToLong(k -> Math.abs(weights[k])).sum());

				int[] strongest = IntStream.range(start, end).boxed()
						.sorted(Comparator.<Integer>comparingInt(k -> -Math.abs(weights[k]))
								.thenComparingLong(k -> connectome.getBodyId(presynaptic[k])))
						.mapToInt(Integer::intValue).toArray();
				JsonNode inputs = check.get("strongest_inputs");
				for (int p = 0; p < inputs.size(); p++) {
					JsonNode input = inputs.get(p);
					assertEquals(check.toString(), input.get("body_id").asLong(),
							connectome.getBodyId(presynaptic[strongest[p]]));
					assertEquals(check.toString(), input.get("weight").asInt(), weights[strongest[p]]);
				}

				try (PackedCollection column = matmul(cp(connectome.getWeights()), connectome.mask(index)).evaluate()) {
					double[] values = column.toArray();
					assertEquals(connectome.getNeuronCount(), values.length);
					assertEquals(check.toString(), check.get("out_degree").asInt(),
							IntStream.range(0, values.length).filter(i -> values[i] != 0.0).count());
					assertEquals(check.toString(), check.get("out_synapses").asDouble(),
							IntStream.range(0, values.length).mapToDouble(i -> Math.abs(values[i])).sum(), 0.0);
					assertTrue(check.toString(), IntStream.range(0, values.length)
							.allMatch(i -> values[i] * signs[index] >= 0.0));
				}
			}

			log("spotChecks=" + checks.size());
		}
	}
}
