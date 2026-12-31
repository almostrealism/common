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

package org.almostrealism.bioscience.connectome;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.error.Try;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.CompressedRowTraversalOrdering;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.io.SystemUtils;
import org.almostrealism.ml.StateDictionary;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.stream.IntStream;

/**
 * A connectome at the level of individual neurons: a signed synapse-count matrix in compressed
 * sparse rows, together with the body id and annotations of every neuron.
 *
 * <p>The data is the output directory of {@code studio/bioscience/scripts/connectome_csr.py},
 * which reduces MaleCNS, the FlyWire snapshots distributed with Shiu et al. (2024) and a small
 * synthetic dataset to one form:</p>
 * <ul>
 *   <li>{@value #TENSORS_FILE}, read through {@link StateDictionary}, holding
 *       {@code row_offsets} ({@code [N + 1]}), {@code presynaptic} ({@code [E]}, the presynaptic
 *       neuron of each entry), {@code weights} ({@code [E]}, the presynaptic neuron's sign times
 *       the synapse count) and {@code signs} ({@code [N]}, +1 or -1 per neuron);</li>
 *   <li>{@value #NEURONS_FILE}, a header line followed by the body id, type, superclass, class,
 *       predicted transmitter and side of each neuron, tab-separated, in index order. A table
 *       written before the side was added, with the first five of those columns, still loads,
 *       every neuron's side empty.</li>
 * </ul>
 *
 * <p>A small connectome, such as a committed test fixture, may instead hold its tensors as text,
 * read when there is no {@value #TENSORS_FILE}: {@value #TEXT_TENSORS_FILE}, a JSON object holding
 * the same four tensors as arrays of integers ({@code connectome_csr.py --text}). Both layouts
 * load to the same tensors.</p>
 *
 * <p>Rows are postsynaptic neurons. {@link #getWeights()} is therefore an {@code [N, N]}
 * collection whose shape carries a {@link CompressedRowTraversalOrdering} and whose memory holds
 * only the {@code E} stored entries, so {@code matmul(cp(getWeights()), spikes)} is the summed
 * signed synapse count arriving at every neuron, computed as a sparse product. A model scales it
 * by its weight per synapse.</p>
 *
 * <p>A shuffled control written by {@code connectome_csr.py --shuffle} has the same form, with
 * its mode and seed recorded under {@code shuffle} in {@code connectome.json}. A {@code degree}
 * shuffle keeps every entry equal to its presynaptic neuron's sign times a synapse count. A
 * {@code weights} shuffle permutes the signed entries across the edges (the control of Shiu et
 * al.), so an entry carries the sign of the weight it received and may disagree with
 * {@link #getSigns()}, which still holds each neuron's transmitter sign. The dynamics read only
 * the stored entries; code that relies on the entries agreeing with the signs must not be given
 * a {@code weights} shuffle.</p>
 *
 * <p>This type knows the file layout and nothing about dynamics. It owns the loaded tensors and
 * the index collections of the ordering, and releases them in {@link #destroy()}.</p>
 *
 * @see CellTypeConnectome
 * @author Michael Murray
 */
public class NeuronConnectome implements CollectionFeatures, Destroyable {
	/** The safetensors file holding the compressed rows and the signs. */
	public static final String TENSORS_FILE = "connectome.safetensors";

	/**
	 * The text layout of the tensors, read when {@value #TENSORS_FILE} is absent: a JSON object
	 * holding each tensor as an array of integers.
	 */
	public static final String TEXT_TENSORS_FILE = "connectome-tensors.json";

	/** The file listing each neuron's body id and annotations in index order. */
	public static final String NEURONS_FILE = "neurons.tsv";

	/** The tensors of {@value #TENSORS_FILE} and {@value #TEXT_TENSORS_FILE}. */
	private static final String[] TENSOR_NAMES = { "row_offsets", "presynaptic", "weights", "signs" };

	/** The columns of {@link #NEURONS_FILE}, in order. */
	private static final String[] NEURON_COLUMNS = { "body_id", "type", "superclass", "class", "transmitter", "side" };

	/**
	 * The columns of a {@link #NEURONS_FILE} written before the side was annotated: every column of
	 * {@link #NEURON_COLUMNS} but the last. Such a table still loads, with every side empty, as
	 * {@link #getSide(int)} reports for a dataset that does not annotate it.
	 */
	private static final String[] LEGACY_NEURON_COLUMNS = Arrays.copyOf(NEURON_COLUMNS, NEURON_COLUMNS.length - 1);

	/** The loaded tensors. */
	private final StateDictionary tensors;

	/** The body id of each neuron, in index order. */
	private final long[] bodyIds;

	/** The annotations of each neuron in index order: type, superclass, class, transmitter and side. */
	private final List<String[]> annotations;

	/** The index of each body id. */
	private final Map<Long, Integer> indices;

	/** The compressed-sparse-row ordering of the weight matrix. */
	private final CompressedRowTraversalOrdering ordering;

	/** The signed weight matrix, {@code [N, N]}, read through {@link #ordering}. */
	private final PackedCollection weights;

	/** The sign of each neuron, {@code [N]}. */
	private final PackedCollection signs;

	/** The SHA-256 digest of the loaded {@value #TENSORS_FILE} (or {@value #TEXT_TENSORS_FILE}), in hexadecimal. */
	private final String checksum;

	/**
	 * Creates a connectome over loaded tensors and the neuron table, checking that they agree.
	 *
	 * @param tensors     the loaded tensors, owned from now on
	 * @param bodyIds     the body id of each neuron in index order
	 * @param annotations the type, superclass, class, transmitter and side of each neuron in index order
	 * @param checksum    the SHA-256 digest of the tensors file the tensors were loaded from
	 * @throws IllegalArgumentException if a tensor is missing, the compressed rows are invalid, the
	 *                                  shapes disagree with the number of neurons, or a body id is
	 *                                  listed twice
	 */
	protected NeuronConnectome(StateDictionary tensors, long[] bodyIds, List<String[]> annotations,
							   String checksum) {
		int n = bodyIds.length;
		if (annotations.size() != n) {
			throw new IllegalArgumentException("There are " + n + " body ids but "
					+ annotations.size() + " annotated neurons");
		}

		PackedCollection rowOffsets = tensors.require("row_offsets");
		PackedCollection presynaptic = tensors.require("presynaptic");
		PackedCollection values = tensors.require("weights");
		this.signs = tensors.require("signs");
		if (!rowOffsets.getShape().equalsIgnoreAxis(shape(n + 1))
				|| !signs.getShape().equalsIgnoreAxis(shape(n))
				|| presynaptic.getShape().getTotalSize() != values.getShape().getTotalSize()) {
			throw new IllegalArgumentException("Tensor shapes " + rowOffsets.getShape() + ", "
					+ presynaptic.getShape() + ", " + values.getShape() + " and " + signs.getShape()
					+ " do not match the " + n + " listed neurons");
		}

		this.tensors = tensors;
		this.bodyIds = bodyIds;
		this.annotations = Collections.unmodifiableList(annotations);
		this.checksum = checksum;

		// The body ids are validated before the ordering allocates its index collections, so a
		// duplicate id cannot leave those native buffers behind when it rejects the file
		this.indices = new HashMap<>();
		for (int i = 0; i < n; i++) {
			if (indices.put(bodyIds[i], i) != null) {
				throw new IllegalArgumentException("Body " + bodyIds[i] + " is listed twice");
			}
		}

		this.ordering = CompressedRowTraversalOrdering.of(n, rowOffsets, presynaptic);
		this.weights = new PackedCollection(shape(n, n), 0, values, 0, ordering);
	}

	/**
	 * Loads a connectome from the output directory of the conversion script.
	 *
	 * @param directory the directory holding {@value #TENSORS_FILE} (or the text layout's
	 *                  {@value #TEXT_TENSORS_FILE}) and {@value #NEURONS_FILE}
	 * @return the loaded connectome
	 * @throws IOException              if a file cannot be read
	 * @throws IllegalArgumentException if the neuron table is malformed, a tensor is missing, or
	 *                                  the tensors disagree with the neuron table
	 * @throws IllegalStateException    if the tensors were not loaded from exactly one file
	 * @throws UncheckedIOException     if the tensors file cannot be read again for its digest
	 */
	public static NeuronConnectome load(File directory) throws IOException {
		List<String> rows = Files.readAllLines(new File(directory, NEURONS_FILE).toPath(), StandardCharsets.UTF_8);
		rows.removeIf(String::isEmpty);
		String[] header = rows.isEmpty() ? new String[0] : rows.get(0).split("\t", -1);
		if (!Arrays.equals(header, NEURON_COLUMNS) && !Arrays.equals(header, LEGACY_NEURON_COLUMNS)) {
			throw new IllegalArgumentException(NEURONS_FILE + " must begin with the header "
					+ String.join("\t", NEURON_COLUMNS) + ", or the legacy header "
					+ String.join("\t", LEGACY_NEURON_COLUMNS));
		}

		long[] bodyIds = new long[rows.size() - 1];
		List<String[]> annotations = new ArrayList<>();
		for (int i = 1; i < rows.size(); i++) {
			String[] fields = rows.get(i).split("\t", -1);
			if (fields.length != header.length) {
				throw new IllegalArgumentException("Line " + (i + 1) + " of " + NEURONS_FILE
						+ " has " + fields.length + " fields, not " + header.length);
			}

			bodyIds[i - 1] = Long.parseLong(fields[0]);
			String[] annotation = Arrays.copyOfRange(fields, 1, NEURON_COLUMNS.length);
			if (fields.length < NEURON_COLUMNS.length) annotation[annotation.length - 1] = "";
			annotations.add(annotation);
		}

		File tensorsFile = tensorsFile(directory);
		boolean binary = tensorsFile.getName().equals(TENSORS_FILE);
		StateDictionary tensors = binary
				? new StateDictionary(directory.getPath()) : readTextTensors(tensorsFile);
		try {
			// digest the tensors file as it was loaded; a text layout's dictionary has no source file
			String checksum = binary ? tensors.getChecksum() : SystemUtils.digest(SystemUtils.SHA_256, tensorsFile);
			if (checksum == null) {
				throw new UncheckedIOException(new IOException("Unable to read " + tensorsFile + " to compute its digest"));
			}

			return new NeuronConnectome(tensors, bodyIds, annotations, checksum);
		} catch (RuntimeException e) {
			tensors.destroy();
			throw e;
		}
	}

	/**
	 * Returns the file {@link #load(File)} reads the tensors of a connectome directory from:
	 * {@value #TENSORS_FILE} when the directory holds it, and otherwise the text layout's
	 * {@value #TEXT_TENSORS_FILE}. Anything that requires a converted connectome requires this file,
	 * so that it asks for exactly what the loader reads in either layout.
	 *
	 * @param directory the connectome directory
	 * @return the tensors file, which exists unless the directory holds neither layout
	 */
	public static File tensorsFile(File directory) {
		File binary = new File(directory, TENSORS_FILE);
		return binary.exists() ? binary : new File(directory, TEXT_TENSORS_FILE);
	}

	/**
	 * Reads the text layout, {@value #TEXT_TENSORS_FILE}, into a dictionary holding the same
	 * {@code row_offsets}, {@code presynaptic}, {@code weights} and {@code signs} entries as
	 * {@value #TENSORS_FILE}.
	 *
	 * @param file the {@value #TEXT_TENSORS_FILE} file
	 * @return the tensors, owned by the caller
	 * @throws IOException              if the file cannot be read
	 * @throws IllegalArgumentException if a tensor is missing or is not an array of integers no
	 *                                  larger in magnitude than
	 *                                  {@link CellTypeConnectome#MAX_TEXT_COUNT}, the bound every
	 *                                  connectome text layout shares
	 */
	private static StateDictionary readTextTensors(File file) throws IOException {
		JsonNode root = new ObjectMapper().readTree(file);
		Map<String, ByteBuffer> staged = new HashMap<>();
		for (String name : TENSOR_NAMES) {
			JsonNode array = root == null ? null : root.get(name);
			if (array == null || !array.isArray()) {
				throw new IllegalArgumentException(TEXT_TENSORS_FILE + " has no array " + name);
			}

			ByteBuffer values = CellTypeConnectome.values(array.size());
			for (int i = 0; i < array.size(); i++) {
				JsonNode value = array.get(i);
				if (!value.canConvertToInt() || !value.isIntegralNumber()
						|| Math.abs(value.asLong()) > CellTypeConnectome.MAX_TEXT_COUNT) {
					throw new IllegalArgumentException("Entry " + i + " of " + name + " in " + TEXT_TENSORS_FILE
							+ " is " + value + ", not an integer of magnitude at most " + CellTypeConnectome.MAX_TEXT_COUNT);
				}

				values.putFloat(i * Float.BYTES, value.asInt());
			}

			staged.put(name, values);
		}

		// Every value is checked before any collection is allocated, so a refused file leaves none behind
		Map<String, PackedCollection> tensors = new HashMap<>();
		staged.forEach((name, values) -> tensors.put(name,
				PackedCollection.load(new TraversalPolicy(values.capacity() / Float.BYTES), values)));
		return new StateDictionary(tensors);
	}

	/**
	 * Returns the SHA-256 digest of the {@value #TENSORS_FILE} (or {@value #TEXT_TENSORS_FILE}) this
	 * connectome was loaded from, in hexadecimal, which identifies the connectome in anything
	 * derived from it. {@link #load(File)} computes it as soon as the file is loaded: for
	 * {@value #TENSORS_FILE} it is the digest of the {@link StateDictionary} that loaded the file,
	 * and the text layout, read into a dictionary built from a map, is digested directly.
	 *
	 * @return the digest
	 */
	public String getChecksum() { return checksum; }

	/** Returns the number of neurons. */
	public int getNeuronCount() { return bodyIds.length; }

	/** Returns the number of stored edges. */
	public int getEdgeCount() { return ordering.getLength().orElse(0); }

	/**
	 * Returns the signed weight matrix, {@code [N, N]}, row = postsynaptic neuron, column =
	 * presynaptic neuron, each entry the presynaptic sign times the synapse count (except in a
	 * {@code weights} shuffle, whose entries are permuted across the edges). Its shape
	 * carries the compressed-sparse-row ordering, so a product with it is a sparse product.
	 *
	 * @return the weight matrix, owned by this connectome
	 */
	public PackedCollection getWeights() { return weights; }

	/**
	 * Returns the compressed-sparse-row ordering of the weight matrix.
	 *
	 * @return the ordering, owned by this connectome
	 */
	public CompressedRowTraversalOrdering getOrdering() { return ordering; }

	/**
	 * Returns the sign of each neuron, {@code [N]}: -1 for an inhibitory neuron, +1 otherwise.
	 *
	 * @return the signs, owned by this connectome
	 */
	public PackedCollection getSigns() { return signs; }

	/**
	 * Returns the body id of a neuron.
	 *
	 * @param index the neuron index
	 * @return its body id in the source dataset
	 */
	public long getBodyId(int index) { return bodyIds[index]; }

	/**
	 * Returns the body id of every neuron in index order, which {@link #getChecksum()}, a digest of
	 * the tensors alone, does not cover: two connectomes give an index the same meaning only when
	 * these agree.
	 *
	 * @return a copy of the body ids in the source dataset
	 */
	public long[] getBodyIds() { return bodyIds.clone(); }

	/**
	 * Returns the cell type of a neuron.
	 *
	 * @param index the neuron index
	 * @return the type, or {@code ""} when the dataset does not annotate one
	 */
	public String getType(int index) { return annotations.get(index)[0]; }

	/**
	 * Returns the superclass of a neuron (for example {@code cb_sensory}).
	 *
	 * @param index the neuron index
	 * @return the superclass, or {@code ""} when the dataset does not annotate one
	 */
	public String getSuperclass(int index) { return annotations.get(index)[1]; }

	/**
	 * Returns the class of a neuron (for example {@code gustatory}).
	 *
	 * @param index the neuron index
	 * @return the class, or {@code ""} when the dataset does not annotate one
	 */
	public String getNeuronClass(int index) { return annotations.get(index)[2]; }

	/**
	 * Returns the predicted neurotransmitter of a neuron.
	 *
	 * @param index the neuron index
	 * @return the transmitter, or {@code ""} when the dataset does not predict one
	 */
	public String getTransmitter(int index) { return annotations.get(index)[3]; }

	/**
	 * Returns the side of the body a neuron belongs to: its soma side, or for a sensory neuron,
	 * whose soma lies outside the nervous system, the side its axon enters on.
	 *
	 * @param index the neuron index
	 * @return {@code "L"}, {@code "R"} or {@code "M"} (midline), or {@code ""} when the dataset
	 *         does not annotate it
	 */
	public String getSide(int index) { return annotations.get(index)[4]; }

	/**
	 * Returns the index of the neuron with a body id.
	 *
	 * @param bodyId the body id in the source dataset
	 * @return the neuron index
	 * @throws IllegalArgumentException if no neuron has that body id
	 */
	public int indexOf(long bodyId) {
		Integer index = indices.get(bodyId);
		if (index == null) {
			throw new IllegalArgumentException("No neuron with body id " + bodyId);
		}

		return index;
	}

	/**
	 * Returns the indices of the neurons with the given body ids, in the order given.
	 *
	 * @param bodyIds the body ids
	 * @return the neuron indices
	 * @throws IllegalArgumentException if a body id is not in the connectome
	 */
	public int[] indicesOf(long... bodyIds) {
		return Arrays.stream(bodyIds).mapToInt(this::indexOf).toArray();
	}

	/**
	 * Returns the indices of the neurons whose type satisfies a predicate, in index order.
	 *
	 * @param predicate the predicate on type names
	 * @return the matching indices
	 */
	public int[] indicesOfType(Predicate<String> predicate) {
		return IntStream.range(0, bodyIds.length).filter(i -> predicate.test(getType(i))).toArray();
	}

	/**
	 * Returns a mask over the neurons, {@code [N]}, holding 1 at each given index and 0 elsewhere,
	 * as a population's input set expects: one sum over a comparison of the neuron indices with
	 * each selected index. The comparisons are the operands of a single sum rather than a chain of
	 * nested sums, so the depth of the graph does not grow with the number of indices and a mask of
	 * many neurons evaluates (optimized) as readily as a mask of a few.
	 *
	 * @param indices the distinct neuron indices to select
	 * @return a producer of the mask
	 * @throws IllegalArgumentException if no index is given, an index is outside the connectome,
	 *                                  or an index is given twice
	 */
	public CollectionProducer mask(int... indices) {
		if (indices.length == 0) {
			throw new IllegalArgumentException("A mask selects at least one neuron");
		} else if (Arrays.stream(indices).anyMatch(i -> i < 0 || i >= bodyIds.length)) {
			throw new IllegalArgumentException("A neuron index is outside [0, " + bodyIds.length + ")");
		} else if (Arrays.stream(indices).distinct().count() != indices.length) {
			throw new IllegalArgumentException("A neuron index is given twice");
		}

		List<Producer<?>> selections = new ArrayList<>();
		for (int index : indices) {
			selections.add(equals(integers(0, bodyIds.length), c((double) index), c(1.0), c(0.0)));
		}

		return add(selections);
	}

	/**
	 * Returns the averaging matrix of groups of neurons, {@code [G, N]}: row {@code g} holds
	 * {@code 1 / |group g|} at each neuron of group {@code g} and 0 elsewhere. Its product with a
	 * per-neuron vector, {@code matmul(groupAverages(groups), rates)}, is the mean of that vector
	 * over each group, computed on the device, as a readout of populations (motor-neuron pools, cell
	 * types) from a simulation's per-neuron rates. Each row is the group's {@link #mask(int...)}
	 * scaled by the reciprocal of its size. Groups may overlap.
	 *
	 * @param groups the groups, each of distinct neuron indices
	 * @return a producer of the matrix
	 * @throws IllegalArgumentException if no group is given, a group is empty, an index is outside
	 *                                  the connectome, or a group lists an index twice
	 */
	public CollectionProducer groupAverages(int[]... groups) {
		if (groups.length == 0) {
			throw new IllegalArgumentException("Averages are taken over at least one group");
		}

		int n = bodyIds.length;
		List<Producer<PackedCollection>> rows = new ArrayList<>();
		for (int[] group : groups) {
			rows.add(mask(group).multiply(c(1.0 / group.length)).reshape(shape(1, n)));
		}

		return concat(shape(groups.length, n), rows.toArray(new Producer[0]));
	}

	/** Releases the loaded tensors and the index collections of the ordering. */
	@Override
	public void destroy() {
		List<Runnable> releases = new ArrayList<>();
		releases.add(tensors::destroy);
		releases.add(ordering.getRowOffsets()::destroy);
		releases.add(ordering.getColumns()::destroy);
		Try.runAll(releases);
	}
}
