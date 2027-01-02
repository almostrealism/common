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

package org.almostrealism.ml;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.error.Try;
import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.io.SystemUtils;
import org.almostrealism.model.WeightGroup;
import org.almostrealism.persist.assets.Asset;
import org.almostrealism.persist.assets.AssetGroup;
import org.almostrealism.persist.assets.AssetGroupInfo;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.persist.assets.BlockQuantizedTensor;
import org.almostrealism.hardware.mem.FileMapping;
import org.almostrealism.persist.assets.CollectionDataMemoryProvider;
import org.almostrealism.persist.assets.CollectionDataReference;
import org.almostrealism.persist.assets.CollectionDataPayload;
import org.almostrealism.persist.assets.CollectionEncoder;
import org.almostrealism.persist.assets.EncodedMessage;
import org.almostrealism.persist.assets.GgufFile;
import org.almostrealism.persist.assets.GgufMetadata;
import org.almostrealism.persist.assets.GgufPlaneReference;
import org.almostrealism.persist.assets.GgufTensorInfo;
import org.almostrealism.persist.assets.SafetensorsReference;
import org.almostrealism.protobuf.Collections;

import io.almostrealism.code.NumberSystem;
import io.almostrealism.code.Precision;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * {@link StateDictionary} provides access to model weights stored in protobuf format, in
 * safetensors checkpoints, or in a GGUF model file.
 * <p>
 * It reads {@link org.almostrealism.protobuf.Collections.CollectionLibraryData}
 * from binary protobuf files from a directory and uses {@link CollectionEncoder}
 * to decode them into {@link PackedCollection}s.
 * <p>
 * A GGUF file's unquantised tensors are held like any other weight. Its block-quantised tensors
 * are held as {@link BlockQuantizedTensor}s, whose values exist only as the computation
 * {@link #producer(String)} returns, and its typed metadata (architecture hyperparameters,
 * tokenizer vocabulary) is available from {@link #getMetadata()}.
 *
 * @author  Michael Murray
 */
public class StateDictionary extends AssetGroup implements WeightGroup, Destroyable, ConsoleFeatures {
	/**
	 * When {@code true}, weight tensors are decoded eagerly into freshly
	 * allocated collections. When {@code false}, weight tensors keep their
	 * protobuf messages as backing store via
	 * {@link CollectionEncoder#decode(Collections.CollectionData, boolean)},
	 * deferring device involvement until a kernel first uses each weight.
	 * Passed directly as that method's {@code materialize} parameter.
	 */
	public static boolean enableMaterializeWeights = false;

	/**
	 * File name extension of a safetensors checkpoint. A directory holding any such file is read
	 * as a published checkpoint: its safetensors files are the weights, and its other files
	 * (configuration, tokenizer) are ignored.
	 */
	public static final String SAFETENSORS_EXTENSION = ".safetensors";

	/**
	 * File name extension of a GGUF model file. A directory holding one is read as that model:
	 * the file holds every weight and the model's metadata, and other files are ignored.
	 */
	public static final String GGUF_EXTENSION = ".gguf";

	/** Field number of {@code collections} within {@code CollectionLibraryData}. */
	private static final int LIBRARY_COLLECTIONS_FIELD = 1;

	/** Field number of {@code key} within {@code CollectionLibraryEntry}. */
	private static final int ENTRY_KEY_FIELD = 1;

	/** Field number of {@code collection} within {@code CollectionLibraryEntry}. */
	private static final int ENTRY_COLLECTION_FIELD = 2;

	/** The in-memory map from weight key names to their decoded {@link PackedCollection} tensors. */
	private Map<String, PackedCollection> weights;

	/**
	 * The source {@link NumberSystem} of each entry that was loaded from an integer payload. An
	 * entry here is written back as that integer payload by {@link #save}, regardless of the
	 * precision argument, so a checkpoint's index arrays keep their integers through a round trip
	 * without the caller naming them. Entries loaded from a floating-point source are not recorded;
	 * the precision argument governs those.
	 */
	private Map<String, NumberSystem> sourceEncodings;

	/**
	 * The weights held in a block-quantised form, by name. Their names are disjoint from those of
	 * {@link #weights}; their values are read through {@link #producer(String)}.
	 */
	private Map<String, BlockQuantizedTensor> quantized;

	/**
	 * The block-quantised tensors an owning dictionary has had replaced by {@link #put}. They are
	 * no longer weights of the dictionary, but computations built before the replacement may still
	 * read them, so they are released with the dictionary in {@link #destroy()}.
	 */
	private final List<BlockQuantizedTensor> replacedQuantized = new ArrayList<>();

	/**
	 * The files the weights were loaded from: the GGUF file, the safetensors files, or the
	 * protobuf libraries that were read. Empty for a dictionary built from a map of weights.
	 */
	private List<File> sourceFiles = List.of();

	/** The SHA-256 digest of the single source file, computed on first request. */
	private String checksum;

	/** The metadata of the GGUF file the weights were read from, or {@code null} if none. */
	private GgufMetadata metadata;

	/**
	 * Whether this dictionary owns the native memory of its tensors. A dictionary that loads its
	 * weights from files or is constructed with its own map owns them, so {@link #destroy()}
	 * releases them. A {@link #group} shares another dictionary's tensors rather than copying them,
	 * so it is non-owning: destroying a group clears its own view without touching the shared
	 * weights the root dictionary (and any sibling group) still rely on.
	 */
	private final boolean owning;

	/**
	 * The operation that fills each weight whose values are computed on the device rather than
	 * loaded, by the weight's name: a member's rows of a tensor decoded from an encoded checkpoint
	 * format, for example. Several weights may share one operation; {@link #setup()} runs each
	 * operation once. A {@link #group} keeps the operations of the weights it holds.
	 */
	private Map<String, Supplier<Runnable>> computations = new HashMap<>();

	/**
	 * Create a {@link StateDictionary} by loading weights from the specified directory.
	 *
	 * @param weightsDirectory Directory containing protobuf weight files
	 * @throws IOException if files cannot be read or parsed
	 */
	public StateDictionary(String weightsDirectory) throws IOException {
		super(weightsDirectory);
		this.owning = true;
		init();
	}

	/**
	 * Create a {@link StateDictionary} by loading weights identified by an {@link AssetGroupInfo}.
	 *
	 * @param assets AssetGroupInfo pointing to the weights and metadata.
	 * @throws IOException  if the assets cannot be obtained, read or parsed
	 */
	public StateDictionary(AssetGroupInfo assets) throws IOException {
		super(assets);
		this.owning = true;
		init();
	}

	/**
	 * Create a {@link StateDictionary} by loading weights from provided {@link Asset}s.
	 *
	 * @param assets Assets containing the weights.
	 * @throws IOException  if the assets cannot be read or parsed
	 */
	public StateDictionary(List<Asset> assets) throws IOException {
		super(assets);
		this.owning = true;
		init();
	}

	/**
	 * Create a {@link StateDictionary} with manually provided weights (for testing). The dictionary
	 * owns the supplied tensors, so {@link #destroy()} releases them.
	 *
	 * @param weights Map of weight names to PackedCollections
	 */
	public StateDictionary(Map<String, PackedCollection> weights) {
		this(weights, new HashMap<>(), new HashMap<>(), null, new HashMap<>(), true);
	}

	/**
	 * Create a {@link StateDictionary} over the given weight map, owning or sharing them. A sharing
	 * (non-owning) dictionary is the backing of {@link #group}: it exposes tensors held by another
	 * dictionary without taking responsibility for their native memory.
	 *
	 * @param weights         Map of weight names to PackedCollections
	 * @param sourceEncodings the integer source encoding of each entry that has one
	 * @param quantized       the weights held in a block-quantised form
	 * @param metadata        the metadata of the GGUF file the weights came from, or {@code null}
	 * @param computations    the operation filling each entry computed on the device
	 * @param owning          whether this dictionary owns the tensors' native memory
	 */
	private StateDictionary(Map<String, PackedCollection> weights,
							Map<String, NumberSystem> sourceEncodings,
							Map<String, BlockQuantizedTensor> quantized,
							GgufMetadata metadata,
							Map<String, Supplier<Runnable>> computations, boolean owning) {
		this.weights = weights;
		this.sourceEncodings = sourceEncodings;
		this.quantized = quantized;
		this.metadata = metadata;
		this.computations = computations;
		this.owning = owning;
	}

	/**
	 * Creates a non-owning dictionary over the weights of a view, such as a {@link #restructured}
	 * one: the base of a checkpoint that presents a family's published tensors in the layout its
	 * model reads. Like the view, it copies no tensor, and destroying it releases none of the
	 * view's tensors; a subclass releases what it allocated itself. The maps are copied, so
	 * destroying this dictionary leaves the source's entries in place.
	 *
	 * @param view the dictionary whose weights, encodings, quantised tensors, metadata and
	 *             computations this one presents
	 */
	protected StateDictionary(StateDictionary view) {
		this(new HashMap<>(view.weights), new HashMap<>(view.sourceEncodings),
				new HashMap<>(view.quantized), view.metadata, new HashMap<>(view.computations), false);
	}

	/**
	 * Initializes the weight map and loads all weight tensors from the underlying assets.
	 *
	 * <p>A dictionary whose loading fails is never returned to a caller who could destroy it, so
	 * whatever the failure, including an {@link Error} such as running out of memory part way
	 * through a large checkpoint, the tensors located before it are released here; otherwise they
	 * would keep their files mapped. A failure of that release is attached to the original one as
	 * a suppressed exception, unless it is that very same instance (the JVM may throw one
	 * preallocated {@link OutOfMemoryError} again), in which case the original is rethrown as is.</p>
	 *
	 * @throws IOException if any asset cannot be read or decoded
	 */
	protected void init() throws IOException {
		this.weights = new HashMap<>();
		this.sourceEncodings = new HashMap<>();
		this.quantized = new HashMap<>();

		try {
			loadWeights();
		} catch (IOException | RuntimeException | Error e) {
			Try.runAfterFailure(e, this::destroy);
			throw e;
		}
	}

	/**
	 * Load weights from the {@link org.almostrealism.persist.assets.Asset}s: the GGUF file among
	 * them if there is one, otherwise the safetensors files among them if there are any, and
	 * otherwise every file as a protobuf library.
	 *
	 * <p>Each asset's file is resolved once. Resolving an asset verifies its checksum and may
	 * download it, which is too costly to repeat for each pass over the files.</p>
	 *
	 * @throws IOException if a safetensors file cannot be read
	 * @throws IllegalArgumentException if a safetensors or GGUF file is malformed, a tensor is
	 *         defined by more than one safetensors file, or there is more than one GGUF file
	 */
	private void loadWeights() throws IOException {
		List<File> available = files()
				.filter(Objects::nonNull)
				.filter(File::exists)
				.collect(Collectors.toList());

		List<File> gguf = available.stream()
				.filter(f -> f.getName().endsWith(GGUF_EXTENSION))
				.collect(Collectors.toList());
		if (gguf.size() > 1) {
			throw new IllegalArgumentException("Found " + gguf.size() + " GGUF files ("
					+ gguf.stream().map(File::getName).sorted().collect(Collectors.joining(", "))
					+ "); a model split across several GGUF files cannot be read yet");
		} else if (gguf.size() == 1) {
			log("Located " + locateGguf(gguf.get(0)) + " weight tensors in " + gguf.get(0).getName());
			logLoaded(1, "GGUF");
			sourceFiles = List.copyOf(gguf);
			return;
		}

		List<File> safetensors = available.stream()
				.filter(f -> f.getName().endsWith(SAFETENSORS_EXTENSION))
				.collect(Collectors.toList());
		if (!safetensors.isEmpty()) {
			// A published checkpoint directory also holds its configuration and tokenizer;
			// only the safetensors files hold weights.
			Map<String, File> shards = new HashMap<>();
			for (File file : safetensors) {
				log("Located " + locateSafetensors(file, shards) + " weight tensors in " + file.getName());
			}
			logLoaded(safetensors.size(), "safetensors");
			sourceFiles = List.copyOf(safetensors);
			return;
		}

		List<File> read = available.stream()
				.filter(f -> !f.getName().startsWith("."))
				.filter(weightFile -> {
			try {
				int loaded = enableMaterializeWeights ?
						readWeights(weightFile) : locateWeights(weightFile);

				log("Loaded " + loaded + " weight tensors from " +
						weightFile.getName());
				return true;
			} catch (Exception e) {
				warn("Error reading weights from file " + weightFile.getName() + ": " + e.getMessage());
				return false;
			}
		}).collect(Collectors.toList());

		logLoaded(read.size(), "protobuf");
		sourceFiles = List.copyOf(read);
	}

	/**
	 * Returns the files the weights of this dictionary were loaded from: its GGUF file, its
	 * safetensors files, or the protobuf libraries that were read. A dictionary built from a map of
	 * weights, and a {@link #group} or {@link #overlay} view, was loaded from no file.
	 *
	 * @return the source files, possibly none
	 */
	public List<File> getSourceFiles() { return sourceFiles; }

	/**
	 * Returns the SHA-256 digest, in hexadecimal as {@code sha256sum} prints it, of the one file
	 * the weights of this dictionary were loaded from, which identifies those weights in anything
	 * derived from them. The digest is computed on the first request and kept, so a caller that
	 * must identify the file as it was loaded asks for it straight after loading.
	 *
	 * @return the digest of the source file
	 * @throws IllegalStateException if the weights were not loaded from exactly one file
	 * @throws UncheckedIOException  if the file cannot be read
	 */
	public String getChecksum() {
		if (checksum == null) {
			if (sourceFiles.size() != 1) {
				throw new IllegalStateException("A checksum identifies weights loaded from one file, but these were loaded from "
						+ sourceFiles.size());
			}

			File file = sourceFiles.get(0);
			checksum = SystemUtils.digest(SystemUtils.SHA_256, file);
			if (checksum == null) {
				throw new UncheckedIOException(new IOException("Unable to read " + file + " to compute its digest"));
			}
		}

		return checksum;
	}

	/**
	 * Locates each tensor in the given library without reading any of them.
	 *
	 * <p>The file is walked for structure only: what each tensor is called,
	 * what shape it is, and where its values are. The values themselves stay
	 * in the file until something reads them, so a model's weights cost the
	 * Java heap nothing between being opened and being used, and a tensor no
	 * kernel ever asks for costs it nothing at all.</p>
	 *
	 * <p>The mapping opened to walk the structure is held only for that walk and
	 * released before returning: each located tensor holds its own mapping of the
	 * file for the deferred read of its values, so this reader is redundant once
	 * the walk is done. Releasing it in a {@code finally} also keeps a file that
	 * fails to parse — a metadata sidecar or a legacy {@code .bin} left beside the
	 * shards — from leaking a native mapping.</p>
	 *
	 * @param weightFile the library to locate tensors in
	 * @return the number of tensors located
	 * @throws IOException if the file cannot be read
	 */
	private int locateWeights(File weightFile) throws IOException {
		FileMapping mapping = FileMapping.of(weightFile,
				CollectionDataMemoryProvider.VALUE_ORDER);

		try {
			EncodedMessage library = new EncodedMessage(mapping.buffer(), 0);

			List<EncodedMessage> entries = library.fields(LIBRARY_COLLECTIONS_FIELD);

			for (EncodedMessage entry : entries) {
				String key = entry.stringOf(ENTRY_KEY_FIELD);
				if (key == null) continue;

				CollectionDataReference reference =
						CollectionDataReference.within(key, entry, ENTRY_COLLECTION_FIELD);

				if (reference != null) {
					weights.put(key, CollectionEncoder.decode(reference, weightFile, false));
					recordEncoding(key, reference.getEncoding());
				}
			}

			return entries.size();
		} finally {
			mapping.release();
		}
	}

	/**
	 * Locates each tensor of a safetensors checkpoint file by its header, as
	 * {@link #locateWeights} does for a protobuf library: the values stay in the file until
	 * something reads them, unless {@link #enableMaterializeWeights} asks for them to be copied
	 * into freshly allocated memory now.
	 *
	 * <p>A sharded checkpoint assigns each tensor to exactly one shard, and the order the shards
	 * are read in is not part of that contract. A name that a shard read earlier already defined
	 * is therefore rejected, before any tensor of this file is added, rather than letting the
	 * filesystem's ordering decide which of the two definitions survives.</p>
	 *
	 * @param file   the safetensors file
	 * @param shards the shard each tensor read so far came from, updated with this file's tensors
	 * @return the number of tensors located
	 * @throws IOException if the file cannot be read
	 * @throws IllegalArgumentException if a tensor in the file is also defined by an earlier shard
	 */
	private int locateSafetensors(File file, Map<String, File> shards) throws IOException {
		Map<String, SafetensorsReference> tensors = SafetensorsReference.locate(file);
		for (String key : tensors.keySet()) {
			File earlier = shards.get(key);
			if (earlier != null) {
				throw new IllegalArgumentException("The tensor " + key + " is defined by both "
						+ earlier.getName() + " and " + file.getName());
			}
		}

		tensors.keySet().forEach(key -> shards.put(key, file));
		tensors.forEach((key, reference) -> {
			weights.put(key, CollectionEncoder.decode(reference, file, enableMaterializeWeights));
			recordEncoding(key, reference.getEncoding());
		});
		return tensors.size();
	}

	/**
	 * Locates each tensor of a GGUF model file by its descriptor, and keeps the file's metadata.
	 * An unquantised tensor is located as a safetensors tensor is, its values read from the file
	 * when something reads them. A block-quantised tensor is located as a
	 * {@link BlockQuantizedTensor}, whose decoded planes are read from the file in the same way.
	 *
	 * <p>Every tensor's type is checked before any is located, so a file holding a type this
	 * reader cannot decode is rejected whole, with a message naming the tensor and its type,
	 * rather than yielding a dictionary that lacks that tensor.</p>
	 *
	 * @param file the GGUF file
	 * @return the number of tensors located
	 * @throws IOException if the file cannot be read
	 * @throws IllegalArgumentException if the file is malformed, or holds a tensor whose type this
	 *         reader cannot decode
	 */
	private int locateGguf(File file) throws IOException {
		GgufFile gguf = GgufFile.read(file);
		gguf.getTensors().values().forEach(GgufTensorInfo::requireSupported);

		metadata = gguf.getMetadata();
		for (GgufTensorInfo info : gguf.getTensors().values()) {
			if (info.getType().isQuantized()) {
				quantized.put(info.getName(), gguf.quantized(info.getName()));
			} else {
				GgufPlaneReference values = gguf.planes(info.getName()).get(0);
				weights.put(info.getName(), CollectionEncoder.decode(values, file, enableMaterializeWeights));
				recordEncoding(info.getName(), values.getEncoding());
			}
		}
		return gguf.getTensors().size();
	}

	/**
	 * Returns the typed metadata of the GGUF file this dictionary was read from: the model's
	 * architecture and hyperparameters, and its tokenizer's vocabulary.
	 *
	 * @return the metadata, or {@code null} if the weights did not come from a GGUF file
	 */
	public GgufMetadata getMetadata() { return metadata; }

	/**
	 * Returns the weight held in a block-quantised form under the given name.
	 *
	 * @param key Weight key
	 * @return the quantised tensor, or {@code null} if the weight is not held in that form
	 */
	public BlockQuantizedTensor getQuantized(String key) { return quantized.get(key); }

	/**
	 * Fails when the named weight is held in a block-quantised form, which has no collection of
	 * values for {@link #get(String)} to return; returning its stored codes, or nothing, would
	 * hand the caller something other than the weight.
	 *
	 * @param key Weight key
	 * @throws IllegalStateException if the weight is held in a block-quantised form
	 */
	private void requireUnquantized(String key) {
		BlockQuantizedTensor tensor = quantized.get(key);
		if (tensor != null) {
			throw new IllegalStateException("The weight " + key + " is stored as " + tensor.getType()
					+ " and has no collection of values; read it with producer(\"" + key + "\"), "
					+ "which dequantises it on the device");
		}
	}

	/**
	 * Records the source encoding of a loaded entry when it is an integer encoding, so {@link #save}
	 * can keep it an integer payload. A floating-point source is not recorded; the precision
	 * argument governs those entries.
	 *
	 * @param key      the entry's key
	 * @param encoding the number system the entry was loaded from, or {@code null}
	 */
	private void recordEncoding(String key, NumberSystem encoding) {
		if (encoding != null && encoding.isInteger()) {
			sourceEncodings.put(key, encoding);
		}
	}

	/**
	 * Reads every tensor in the given library into freshly allocated memory.
	 *
	 * @param weightFile the library to read
	 * @return the number of tensors read
	 * @throws IOException if the file cannot be read
	 */
	private int readWeights(File weightFile) throws IOException {
		try (FileInputStream fis = new FileInputStream(weightFile)) {
			Collections.CollectionLibraryData libraryData =
					Collections.CollectionLibraryData.parseFrom(fis);

			for (Collections.CollectionLibraryEntry entry : libraryData.getCollectionsList()) {
				PackedCollection collection =
						CollectionEncoder.decode(entry.getKey(), entry.getCollection(), true);

				if (collection != null) {
					weights.put(entry.getKey(), collection);
					CollectionDataPayload payload = CollectionDataPayload.of(entry.getCollection());
					recordEncoding(entry.getKey(), payload == null ? null : payload.getSystem());
				}
			}

			return libraryData.getCollectionsCount();
		}
	}

	/**
	 * Reports what was loaded, and from how many files.
	 *
	 * @param total  the number of files read
	 * @param format the name of the on-disk format the files are in, for the diagnostic message
	 */
	private void logLoaded(int total, String format) {
		log("StateDictionary loaded " + weights.size() +
				" total weight tensors from " + total + " " + format + " files");
	}

	/**
	 * Get a weight by key.
	 *
	 * @param key Weight key
	 * @return PackedCollection containing the weight data, or null if not found
	 */
	@Override
	public PackedCollection get(String key) {
		requireUnquantized(key);
		return weights.get(key);
	}

	/**
	 * Returns the values of a weight as a {@link CollectionProducer}. A weight held in a
	 * block-quantised form is returned as its {@link BlockQuantizedTensor#dequantize()
	 * dequantisation}, so a kernel reading it dequantises it on the device; any other weight is
	 * read from its collection.
	 *
	 * @param key Weight key
	 * @return a producer of the weight's values
	 * @throws IllegalArgumentException if there is no weight named {@code key}
	 */
	@Override
	public CollectionProducer producer(String key) {
		BlockQuantizedTensor tensor = quantized.get(key);
		return tensor == null ? cp(require(key)) : tensor.dequantize();
	}

	/**
	 * Get a weight by key, failing when the dictionary has none by that name. The failure names
	 * the keys that share the longest leading part with the requested one, so a misspelled or
	 * misplaced name (a wrong layer index, {@code q_proj} for {@code k_proj}) points at what the
	 * dictionary actually holds.
	 *
	 * @param key Weight key
	 * @return PackedCollection containing the weight data
	 * @throws IllegalArgumentException if there is no weight named {@code key}
	 */
	@Override
	public PackedCollection require(String key) {
		requireUnquantized(key);
		PackedCollection weight = weights.get(key);
		if (weight != null) return weight;

		int bestShared = -1;
		List<String> nearest = new ArrayList<>();
		for (String candidate : keySet()) {
			int shared = 0;
			int limit = Math.min(candidate.length(), key.length());
			while (shared < limit && candidate.charAt(shared) == key.charAt(shared)) shared++;
			if (shared > bestShared) {
				bestShared = shared;
				nearest.clear();
			}
			if (shared == bestShared) nearest.add(candidate);
		}

		nearest.sort(Comparator.naturalOrder());
		throw new IllegalArgumentException("No weight named '" + key + "' among "
				+ size() + " weights"
				+ (nearest.isEmpty() ? "" : "; the closest names are "
						+ String.join(", ", nearest.subList(0, Math.min(3, nearest.size())))));
	}

	/**
	 * Checks that this dictionary holds a weight of the expected shape under every given key, as a
	 * model checks a checkpoint against its configuration before it is built, so that an
	 * incompatible checkpoint is rejected then rather than when the model is run. Entries the
	 * expectation does not name are ignored.
	 *
	 * @param shapes the expected shape of each weight, by key
	 * @throws IllegalArgumentException if a weight is missing or has another shape
	 */
	public void requireShapes(Map<String, TraversalPolicy> shapes) {
		shapes.forEach((key, expected) -> {
			PackedCollection weight = weights.get(key);
			if (weight == null) {
				throw new IllegalArgumentException("Missing weight " + key);
			}

			if (!Arrays.equals(expected.extent(), weight.getShape().extent())) {
				throw new IllegalArgumentException("Weight " + key + " has shape " + weight.getShape() +
						", not " + expected);
			}
		});
	}

	/**
	 * Returns the weights under one name of this dictionary's dotted hierarchy, as a dictionary
	 * of its own whose keys omit that name: in a checkpoint, {@code group("model")} holds
	 * {@code layers.0.mlp.up_proj.weight} for {@code model.layers.0.mlp.up_proj.weight}. The
	 * group shares this dictionary's tensors rather than copying them, and is a non-owning view:
	 * destroying a group releases nothing and leaves the root dictionary (and any sibling group)
	 * intact, while destroying the root releases the weights every group drew from.
	 *
	 * @param name a name, or dotted path of names, within this dictionary
	 * @return the weights under {@code name}; empty if there are none
	 */
	@Override
	public StateDictionary group(String name) {
		String prefix = name + ".";
		Map<String, PackedCollection> members = new HashMap<>();
		Map<String, NumberSystem> memberEncodings = new HashMap<>();
		Map<String, BlockQuantizedTensor> memberQuantized = new HashMap<>();
		Map<String, Supplier<Runnable>> memberComputations = new HashMap<>();
		weights.forEach((key, weight) -> {
			if (key.startsWith(prefix)) {
				String member = key.substring(prefix.length());
				members.put(member, weight);
				NumberSystem encoding = sourceEncodings.get(key);
				if (encoding != null) memberEncodings.put(member, encoding);
				Supplier<Runnable> computation = computations.get(key);
				if (computation != null) memberComputations.put(member, computation);
			}
		});
		quantized.forEach((key, tensor) -> {
			if (key.startsWith(prefix)) memberQuantized.put(key.substring(prefix.length()), tensor);
		});

		return new StateDictionary(members, memberEncodings, memberQuantized, metadata,
				memberComputations, false);
	}

	/**
	 * Returns the operations that fill this dictionary's computed weights (those a
	 * {@link #restructured} view added with an operation), each operation once. A {@link #group}
	 * has the operations of the weights it holds, so a model built over a group fills exactly
	 * those weights when it is compiled.
	 *
	 * @return the setup operations; empty when every weight is loaded as it is read
	 */
	@Override
	public Supplier<Runnable> setup() {
		OperationList setup = new OperationList("state dictionary setup");
		Set<Supplier<Runnable>> distinct = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
		computations.keySet().stream().sorted()
				.map(computations::get)
				.filter(distinct::add)
				.forEach(setup::add);
		return setup;
	}

	/**
	 * Returns this dictionary with some of its weights replaced: a dictionary holding, under every
	 * name of this one, the replacement's tensor where {@code replacements} has one and this
	 * dictionary's own tensor otherwise. A model built from the overlay reads the replaced tensors
	 * (for example a base checkpoint's projections with low-rank adapters merged into them) and
	 * every other weight in place, in the same file mapping or memory as this dictionary, so
	 * overlaying a few tensors on a large checkpoint costs no memory beyond the replacements.
	 *
	 * <p>The overlay is a non-owning view like a {@link #group}: it copies, reads and moves no
	 * tensor, and destroying it releases nothing. This dictionary and {@code replacements} keep
	 * owning their tensors, and must outlive every model built from the overlay. The base's
	 * tensors are not modified, so the base, and any number of overlays of it, can be used side by
	 * side.</p>
	 *
	 * <p>An overlay holds the base's tensor instances as they are when it is taken, so a group of
	 * the overlay, and {@link WeightGroup#stacked} of that group, reads each replacement in its
	 * member's place and every other member's tensor from the base.</p>
	 *
	 * @param replacements the tensors to use in place of this dictionary's, by the same names
	 * @return the overlaid dictionary
	 * @throws IllegalArgumentException if a replacement names a weight this dictionary does not
	 *                                  have, or has another shape than the weight it replaces;
	 *                                  every replacement is checked before the overlay is built
	 */
	public StateDictionary overlay(StateDictionary replacements) {
		for (String key : replacements.keySet()) {
			TraversalPolicy shape = shapeOf(key);
			TraversalPolicy replacement = replacements.shapeOf(key);
			if (!replacement.equalsIgnoreAxis(shape)) {
				throw new IllegalArgumentException("Cannot replace " + key + " of shape " + shape
						+ " with a tensor of shape " + replacement);
			}
		}

		return view(Set.of(), replacements.weights, replacements.quantized,
				replacements.sourceEncodings, replacements.computations);
	}

	/**
	 * Returns this dictionary with some weights taken out and others put in under new names: the
	 * layout a model reads, when a checkpoint publishes the same tensors in another one. A checkpoint
	 * that stores every expert of a layer as one stacked (and perhaps quantized) tensor, for example,
	 * is read by a mixture as a group of numbered members; the stacked tensors are removed and each
	 * member's rows of their decoded form are added under the member's names.
	 *
	 * <p>An added weight whose values are computed on the device, such as a decoded member, comes
	 * with the operation that fills it in {@code fills}. The view's {@link #setup()}, and
	 * the setup of every {@link #group} of it, runs the operations of the weights it holds, so a
	 * model built over the view, or over any group of it, fills them when it is compiled.</p>
	 *
	 * <p>The result is a non-owning view like an {@link #overlay}: it copies no tensor and destroying
	 * it releases nothing. This dictionary keeps owning its tensors, the caller keeps owning the
	 * added ones, and both must outlive every model built from the view.</p>
	 *
	 * @param removed  the names of this dictionary's weights the view leaves out, whichever form
	 *                 they are held in
	 * @param added    the weights the view adds, by name
	 * @param fills    the operation that fills each added weight computed on the device, by the
	 *                 weight's name; several weights may share one operation
	 * @return the restructured dictionary
	 * @throws IllegalArgumentException if a removed name is not a weight of this dictionary, an
	 *                                  added name is one this dictionary keeps, or a computation
	 *                                  names a weight that is not added
	 */
	public StateDictionary restructured(Set<String> removed, Map<String, PackedCollection> added,
										Map<String, Supplier<Runnable>> fills) {
		for (String key : removed) {
			shapeOf(key);
		}

		for (String key : added.keySet()) {
			if (containsKey(key) && !removed.contains(key)) {
				throw new IllegalArgumentException("Cannot add " + key + ": the dictionary already holds it");
			}
		}

		for (String key : fills.keySet()) {
			if (!added.containsKey(key)) {
				throw new IllegalArgumentException("Cannot compute " + key + ": it is not an added weight");
			}
		}

		return view(removed, added, Map.of(), Map.of(), fills);
	}

	/**
	 * Builds the non-owning view of {@link #overlay} and {@link #restructured}: this dictionary's
	 * weights without {@code removed}, with {@code added} and {@code addedQuantized} put in (each
	 * replacing a weight of the same name in either form), and the source encodings and
	 * computations of the removed and added names replaced by {@code addedEncodings} and
	 * {@code addedComputations}. The arguments are not checked; the public methods check them first.
	 *
	 * @param removed           the names the view leaves out
	 * @param added             the weights the view adds or replaces, by name
	 * @param addedQuantized    the block-quantised weights the view adds or replaces, by name
	 * @param addedEncodings    the source encodings of the added weights that have one
	 * @param addedComputations the operations filling the added weights that are computed
	 * @return the view
	 */
	private StateDictionary view(Set<String> removed, Map<String, PackedCollection> added,
								 Map<String, BlockQuantizedTensor> addedQuantized,
								 Map<String, NumberSystem> addedEncodings,
								 Map<String, Supplier<Runnable>> addedComputations) {
		Set<String> replaced = new TreeSet<>(removed);
		replaced.addAll(added.keySet());
		replaced.addAll(addedQuantized.keySet());

		Map<String, PackedCollection> viewed = new HashMap<>(weights);
		viewed.keySet().removeAll(replaced);
		viewed.putAll(added);
		Map<String, BlockQuantizedTensor> viewedQuantized = new HashMap<>(quantized);
		viewedQuantized.keySet().removeAll(replaced);
		viewedQuantized.putAll(addedQuantized);
		Map<String, NumberSystem> encodings = new HashMap<>(sourceEncodings);
		encodings.keySet().removeAll(replaced);
		encodings.putAll(addedEncodings);
		Map<String, Supplier<Runnable>> viewedComputations = new HashMap<>(computations);
		viewedComputations.keySet().removeAll(replaced);
		viewedComputations.putAll(addedComputations);

		return new StateDictionary(viewed, encodings, viewedQuantized, metadata,
				viewedComputations, false);
	}

	/**
	 * Returns the shape of a weight, whichever form it is held in.
	 *
	 * @param key Weight key
	 * @return the weight's shape
	 * @throws IllegalArgumentException if there is no weight named {@code key}
	 */
	public TraversalPolicy shapeOf(String key) {
		BlockQuantizedTensor tensor = quantized.get(key);
		return tensor == null ? require(key).getShape() : tensor.getShape();
	}

	/**
	 * Returns the names at the top of this dictionary's dotted hierarchy, in order: the
	 * {@link #group} names that, with the weights named directly, make up the dictionary. Names
	 * that are all whole numbers, such as the layers of a checkpoint's {@code model.layers}, are
	 * in numeric order ({@code 2} before {@code 10}), whatever their magnitude, with names of
	 * equal value ({@code 1} and {@code 01}) in alphabetical order; any other names are in
	 * alphabetical order.
	 *
	 * @return the distinct first segments of this dictionary's keys
	 */
	@Override
	public List<String> members() {
		List<String> names = new ArrayList<>(keySet().stream()
				.map(key -> key.contains(".") ? key.substring(0, key.indexOf('.')) : key)
				.collect(Collectors.toSet()));
		if (names.stream().allMatch(n -> n.matches("\\d+"))) {
			names.sort(Comparator.comparing((String n) -> new BigInteger(n)).thenComparing(Comparator.naturalOrder()));
		} else {
			names.sort(Comparator.naturalOrder());
		}
		return names;
	}

	/**
	 * Check if a weight exists for the given key.
	 *
	 * @param key Weight key
	 * @return true if weight exists, false otherwise
	 */
	@Override
	public boolean containsKey(String key) {
		return weights.containsKey(key) || quantized.containsKey(key);
	}

	/**
	 * Get all weight keys, whichever form each weight is held in. The result is an unmodifiable
	 * snapshot in alphabetical order, taken when this method is called: it does not change when
	 * weights are later added or replaced, and it cannot be used to remove weights, whether or not
	 * any weight is held in a block-quantised form.
	 *
	 * @return an unmodifiable, sorted snapshot of all weight keys
	 */
	public Set<String> keySet() {
		Set<String> keys = new TreeSet<>(weights.keySet());
		keys.addAll(quantized.keySet());
		return java.util.Collections.unmodifiableSet(keys);
	}

	/**
	 * Returns the name under which this dictionary holds a tensor: the key whose weight is that very
	 * collection, compared by identity, not by value. A layer built over a checkpoint's tensors can so
	 * be traced back to the names the checkpoint gives them.
	 *
	 * @param weight a tensor of this dictionary
	 * @return the tensor's name
	 * @throws IllegalArgumentException if this dictionary does not hold {@code weight}
	 */
	public String keyOf(PackedCollection weight) {
		return weights.entrySet().stream()
				.filter(entry -> entry.getValue() == weight)
				.map(Map.Entry::getKey)
				.findFirst()
				.orElseThrow(() -> new IllegalArgumentException("The dictionary does not hold the tensor "
						+ weight.getShape()));
	}

	/**
	 * Get the number of loaded weights.
	 *
	 * @return Number of weights
	 */
	@Override
	public int size() {
		return weights.size() + quantized.size();
	}

	/**
	 * Get all weights as a map of collections (for compatibility with existing code).
	 * A weight held in a block-quantised form has no collection of values, so a dictionary
	 * holding any such weight cannot answer this completely and fails rather than return a map
	 * that silently lacks them; callers such as {@link ModelBundle} encode this map as the
	 * whole of the model's weights.
	 *
	 * @return Map of all weights
	 * @throws UnsupportedOperationException if any weight is held in a block-quantised form
	 */
	public Map<String, PackedCollection> getAllWeights() {
		requireNoQuantized("returned as a map of collections");
		return new HashMap<>(weights);
	}

	/**
	 * Fails when any weight of this dictionary is held in a block-quantised form, for an
	 * operation that can only represent weights held as collections.
	 *
	 * @param operation what cannot be done with block-quantised weights, completing the
	 *                  sentence "... weights are held in a block-quantised form, which cannot be"
	 * @throws UnsupportedOperationException if any weight is held in a block-quantised form
	 */
	private void requireNoQuantized(String operation) {
		if (!quantized.isEmpty()) {
			throw new UnsupportedOperationException(quantized.size() + " weights are held in a"
					+ " block-quantised form, which cannot be " + operation);
		}
	}

	/**
	 * Add or replace a weight in this dictionary. Replacing a weight held in a block-quantised
	 * form removes that form, so the key then names only the given collection.
	 *
	 * <p>The replaced quantised tensor is not destroyed here: a computation built earlier from
	 * {@link #producer(String)} reads its planes. An owning dictionary keeps it in
	 * {@link #replacedQuantized} and releases it in {@link #destroy()}, as it would have released
	 * the tensor had it not been replaced.</p>
	 *
	 * @param key Weight key
	 * @param weight PackedCollection containing the weight data
	 */
	public void put(String key, PackedCollection weight) {
		if (weights == null) {
			weights = new HashMap<>();
		}

		BlockQuantizedTensor replaced = quantized == null ? null : quantized.remove(key);
		if (replaced != null && owning) {
			replacedQuantized.add(replaced);
		}

		weights.put(key, weight);
	}

	/**
	 * Save all weights to a single protobuf file.
	 *
	 * @param outputPath Path to write the weights file
	 * @throws IOException if writing fails
	 */
	public void save(Path outputPath) throws IOException {
		save(outputPath, Precision.FP32);
	}

	/**
	 * Save all weights to a single protobuf file with specified precision.
	 *
	 * @param outputPath Path to write the weights file
	 * @param precision Precision for encoding (FP32 or FP64)
	 * @throws IOException if writing fails
	 * @throws UnsupportedOperationException if any weight is held in a block-quantised form
	 */
	public void save(Path outputPath, Precision precision) throws IOException {
		requireNoQuantized("saved as protobuf collections");

		Collections.CollectionLibraryData libraryData = encode(weights, precision, sourceEncodings);
		try (OutputStream out = Files.newOutputStream(outputPath)) {
			libraryData.writeTo(out);
		}
	}

	/**
	 * Encode a map of weights to protobuf format.
	 *
	 * @param weights Map of weight names to PackedCollections
	 * @return Encoded protobuf data
	 */
	public static Collections.CollectionLibraryData encode(Map<String, PackedCollection> weights) {
		return encode(weights, Precision.FP32);
	}

	/**
	 * Encode a map of weights to protobuf format with specified precision.
	 *
	 * @param weights Map of weight names to PackedCollections
	 * @param precision Precision for encoding (FP32 or FP64)
	 * @return Encoded protobuf data
	 */
	public static Collections.CollectionLibraryData encode(Map<String, PackedCollection> weights, Precision precision) {
		return encode(weights, precision, Map.of());
	}

	/**
	 * Encode a map of weights to protobuf format, writing each entry named in {@code encodings} as
	 * that encoding's payload and every other entry at the given floating-point precision.
	 *
	 * <p>This is how a caller that builds an index collection itself asks for it to be written as an
	 * integer payload: name it in {@code encodings} with {@link NumberSystem#I32} or
	 * {@link NumberSystem#I64}. It is also how {@link #save} keeps an entry loaded from an integer
	 * source an integer, by passing the encodings it recorded while loading.</p>
	 *
	 * @param weights   Map of weight names to PackedCollections
	 * @param precision Precision for encoding floating-point entries (FP32 or FP64)
	 * @param encodings The integer number system to write a named entry as; other entries use {@code precision}
	 * @return Encoded protobuf data
	 * @throws IllegalArgumentException if an entry named in {@code encodings} holds a value that is
	 *         not a whole number in range for the named integer number system
	 */
	public static Collections.CollectionLibraryData encode(Map<String, PackedCollection> weights,
			Precision precision, Map<String, NumberSystem> encodings) {
		Collections.CollectionLibraryData.Builder libraryBuilder = Collections.CollectionLibraryData.newBuilder();

		for (Map.Entry<String, PackedCollection> entry : weights.entrySet()) {
			NumberSystem encoding = encodings.get(entry.getKey());
			Collections.CollectionData collection = encoding != null && encoding.isInteger() ?
					CollectionEncoder.encode(entry.getValue(), encoding) :
					CollectionEncoder.encode(entry.getValue(), precision);

			libraryBuilder.addCollections(Collections.CollectionLibraryEntry.newBuilder()
					.setKey(entry.getKey())
					.setCollection(collection)
					.build());
		}

		return libraryBuilder.build();
	}

	/**
	 * Destroy all loaded weight data this dictionary owns. A {@link #group} is a non-owning view,
	 * so destroying one clears its own view of the shared tensors without releasing them — the
	 * root dictionary and any sibling group keep working — while destroying an owning dictionary
	 * releases the tensors every group drew from. The operations that filled computed weights are
	 * dropped too, so {@link #setup()} afterwards has nothing to write.
	 *
	 * @see PackedCollection#destroy()
	 */
	@Override
	public void destroy() {
		if (weights != null) {
			if (owning) weights.values().forEach(PackedCollection::destroy);
			weights.clear();
			weights = null;
		}

		if (quantized != null) {
			if (owning) quantized.values().forEach(BlockQuantizedTensor::destroy);
			quantized.clear();
		}

		replacedQuantized.forEach(BlockQuantizedTensor::destroy);
		replacedQuantized.clear();
		computations.clear();
	}
}