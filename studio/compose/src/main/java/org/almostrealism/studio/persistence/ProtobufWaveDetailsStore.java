/*
 * Copyright 2026 Michael Murray
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.almostrealism.studio.persistence;

import io.almostrealism.code.Precision;
import org.almostrealism.audio.api.Audio;
import org.almostrealism.audio.data.InstrumentClassification;
import org.almostrealism.audio.data.OverridableValue;
import org.almostrealism.audio.data.SampleOrigin;
import org.almostrealism.audio.data.TagModelVersion;
import org.almostrealism.audio.data.Tempo;
import org.almostrealism.audio.data.ValueOption;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.data.WaveDetailsFactory;
import org.almostrealism.audio.data.WaveDetailsStore;
import org.almostrealism.audio.data.WaveFeatures;
import org.almostrealism.audio.similarity.NeighborVector;
import org.almostrealism.audio.data.WaveTags;
import org.almostrealism.audio.similarity.PrototypeIndexData;
import org.almostrealism.audio.tone.MusicalKey;
import org.almostrealism.audio.tone.PitchSystem;
import org.almostrealism.audio.tone.ScaleShape;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.persist.assets.CollectionEncoder;
import org.almostrealism.persist.index.DiskStore;
import org.almostrealism.persist.index.HnswIndex;
import org.almostrealism.persist.index.ProtobufDiskStore;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * {@link WaveDetailsStore} implementation backed by a
 * {@link ProtobufDiskStore} using {@link Audio.WaveDetailData} as
 * the protobuf message type.
 *
 * <p>This class bridges the {@code engine/audio} and {@code engine/ml}
 * modules by converting between {@link WaveDetails} (domain objects)
 * and {@link Audio.WaveDetailData} (protobuf messages). It delegates
 * all persistence, caching, and HNSW indexing to the underlying
 * {@link ProtobufDiskStore}.</p>
 *
 * <p>Since this class owns the protobuf format, it is also the one place the format is mapped:
 * {@link #encode(WaveDetails, Precision)} and {@link #decode(Audio.WaveDetailData, boolean)}
 * convert a {@link WaveDetails} record (with its features, tags, sample metadata and origins), and
 * {@link #encodePrototypeIndex(PrototypeIndexData)} and {@link #decodePrototypeIndex(Audio.PrototypeIndex)}
 * convert the prototype index. Every other reader and writer of the format, including the legacy
 * batch files of {@link AudioLibraryPersistence}, uses these.</p>
 *
 * <p>The validated-model marker is a sidecar file beside the batch files. Every
 * {@code put} clears it before writing, under the same lock that
 * {@link #setValidatedModel(String, Predicate)} holds while it tests completeness
 * and writes the marker, so no record can be stored that the marker vouches for
 * without having been tested.</p>
 *
 * <p>{@link #flush()} and {@link #close()} take that same lock, so a periodic
 * save on one thread and record writes on another are serialized at this
 * level as well as inside the {@link ProtobufDiskStore}.</p>
 *
 * <p>The nearest-neighbor index holds each record's pooled embedding together
 * with its length (see {@link NeighborVector}), because the similarity it is
 * searched for depends on both.</p>
 *
 * <p>The nearest-neighbor index is saved only on {@link #flush()} and
 * {@link #close()}, while records also become durable through the disk
 * store's automatic batch flushes. After an interrupted run, the index on disk
 * can therefore lack records that are stored complete for its model. The first
 * time a model is declared through {@link #setEmbeddingModel(String)} after the
 * store is opened, every stored record that holds that model's features but
 * has no indexed embedding is embedded and indexed, which closes that gap.</p>
 *
 * @see WaveDetailsStore
 * @see ProtobufDiskStore
 * @see AudioLibraryPersistence
 */
public class ProtobufWaveDetailsStore implements WaveDetailsStore, ConsoleFeatures {

	/** Default target size per batch file in bytes. */
	public static final int DEFAULT_TARGET_BATCH_SIZE =
			ProtobufDiskStore.DEFAULT_TARGET_BATCH_SIZE;

	/**
	 * Suffix added to the model recorded beside the nearest-neighbor index, naming
	 * how the indexed vectors are built from that model's features (see
	 * {@link NeighborVector}). An index recorded without it holds vectors that
	 * cannot be compared with this version's, in either direction, so this version
	 * discards such an index and an earlier version discards this one's.
	 */
	private static final String VECTOR_LAYOUT = "+sounding-frames-and-length";

	/** Name of the sidecar file recording the model the store was last validated against. */
	private static final String VALIDATED_MODEL_FILE_NAME = "complete.model";

	/** The none choice of a user slot in an encoded estimate; carries nothing. */
	private static final Audio.NoValue NO_VALUE = Audio.NoValue.getDefaultInstance();

	/** Prefix of the marker's second line, which records the frequency layout it was validated under. */
	private static final String LAYOUT_PREFIX = "frequency-layout=";

	/** Prefix of the marker's optional third line, which records the descriptive-tag version it was validated under. */
	private static final String TAG_PREFIX = "tag-version=";

	/** Prefix of the marker's optional key-estimator-version line, identified by prefix rather than position. */
	private static final String KEY_VERSION_PREFIX = "key-estimator-version=";

	/** Prefix of the marker's optional tempo-estimator-version line, identified by prefix rather than position. */
	private static final String TEMPO_VERSION_PREFIX = "tempo-estimator-version=";

	/** Name of the sidecar file holding the persisted {@link Audio.PrototypeIndex}. */
	private static final String PROTOTYPE_INDEX_FILE_NAME = "prototype.index";

	/** Name of the sidecar file holding the {@link Audio.PendingOrigins}. */
	private static final String PENDING_ORIGINS_FILE_NAME = "pending.origins";

	/** The underlying disk store that handles batched serialization and index management. */
	private final ProtobufDiskStore<Audio.WaveDetailData> diskStore;

	/** Directory holding the batch files, index, and the validated-model marker. */
	private final File rootDir;

	/**
	 * Serializes every change to the stored records, the nearest-neighbor
	 * index's model and the validated-model marker: record writes and
	 * deletions, a model declaration together with the backfill it triggers,
	 * the marker update, and flush and close.
	 */
	private final Object writeLock = new Object();

	/**
	 * The model for which every stored record holding its features has been
	 * confirmed to be in the nearest-neighbor index since this store was
	 * opened, or {@code null} if no model has been reconciled yet.
	 */
	private volatile String reconciledModel;

	/**
	 * The prototype index to persist, loaded lazily from its sidecar file on the
	 * first access. Guarded by {@link #writeLock}.
	 */
	private PrototypeIndexData prototypeIndex;

	/** Whether {@link #prototypeIndex} has been resolved from its sidecar file yet. */
	private boolean prototypeIndexLoaded;

	/** Whether {@link #prototypeIndex} has changed since it was last written. */
	private boolean prototypeIndexDirty;

	/**
	 * Origins recorded for content with no record yet, by content identifier, loaded
	 * lazily from their sidecar file and written back on every change. Guarded by
	 * {@link #writeLock}; {@code null} until first loaded.
	 */
	private Map<String, List<SampleOrigin>> pendingOrigins;

	/**
	 * Creates a store at the given directory with default settings.
	 *
	 * @param rootDir directory for batch files and index
	 */
	public ProtobufWaveDetailsStore(File rootDir) {
		this.rootDir = rootDir;
		this.diskStore = new ProtobufDiskStore<>(rootDir, Audio.WaveDetailData.parser());
		discardOtherLayouts();
	}

	/**
	 * Creates a store at the given directory with custom memory and batch settings.
	 *
	 * @param rootDir        directory for batch files and index
	 * @param maxMemoryBytes maximum bytes of record data to hold in memory
	 * @param targetBatchSize target byte size per batch file
	 */
	public ProtobufWaveDetailsStore(File rootDir, long maxMemoryBytes, int targetBatchSize) {
		this.rootDir = rootDir;
		this.diskStore = new ProtobufDiskStore<>(
				rootDir, Audio.WaveDetailData.parser(), maxMemoryBytes, targetBatchSize);
		discardOtherLayouts();
	}

	/**
	 * Discards a nearest-neighbor index whose vectors were not built the way
	 * {@link NeighborVector} builds them, together with the prototype index that
	 * was discovered from their similarities. The nearest-neighbor index is rebuilt
	 * from the stored features when its model is next declared (see
	 * {@link #setEmbeddingModel(String)}); the prototypes are discovered again when
	 * they are next needed.
	 */
	private void discardOtherLayouts() {
		String recorded = diskStore.getIndexModel();
		if (recorded != null && recorded.endsWith(VECTOR_LAYOUT)) return;

		boolean indexed = diskStore.indexedEmbeddingCount() > 0;
		diskStore.setIndexModel((recorded == null ? "" : recorded) + VECTOR_LAYOUT);
		if (indexed && getPrototypeIndex() != null) setPrototypeIndex(null);
	}

	/**
	 * Returns the directory this store keeps its batch files and index in. The store's
	 * index and batch numbering live in memory, so a caller that may reopen a store
	 * compares against this to keep a single store per directory.
	 *
	 * @return the directory given at construction
	 */
	public File getRootDirectory() {
		return rootDir;
	}

	/**
	 * Returns the underlying {@link ProtobufDiskStore} for direct access
	 * to HNSW search and other store-level operations.
	 *
	 * @return the backing disk store
	 */
	public ProtobufDiskStore<Audio.WaveDetailData> getDiskStore() {
		return diskStore;
	}

	/**
	 * Set a listener that is notified each time a batch is loaded from
	 * disk. Useful for instrumentation in tests.
	 *
	 * @param listener callback receiving the batch ID
	 */
	public void setLoadListener(Consumer<Integer> listener) {
		diskStore.setLoadListener(listener);
	}

	@Override
	public WaveDetails get(String identifier) {
		Audio.WaveDetailData data = diskStore.get(identifier);
		if (data == null) return null;
		return decode(data, true);
	}

	@Override
	public void put(String identifier, WaveDetails details) {
		Audio.WaveDetailData data = encode(details, null);
		synchronized (writeLock) {
			clearValidatedModel();
			diskStore.put(identifier, data);
		}
	}

	@Override
	public void put(String identifier, WaveDetails details, PackedCollection embeddingVector) {
		Audio.WaveDetailData data = encode(details, null);
		synchronized (writeLock) {
			// The embedding is pooled from the active model's features
			setEmbeddingModel(details.getActiveModelIdentifier());
			clearValidatedModel();
			try (PackedCollection vector = storedVector(embeddingVector, WaveFeatures.soundingFrames(details, null))) {
				diskStore.put(identifier, data, vector);
			}
		}
	}

	@Override
	public void delete(String identifier) {
		synchronized (writeLock) {
			diskStore.delete(identifier);
		}
	}

	@Override
	public boolean containsKey(String identifier) {
		return diskStore.containsKey(identifier);
	}

	@Override
	public Set<String> allIdentifiers() {
		return diskStore.allIds();
	}

	@Override
	public int size() {
		return diskStore.size();
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The query has no length, so records are ranked, and scored, by the cosine
	 * of the pooled embeddings alone.</p>
	 */
	@Override
	public List<NeighborResult> searchNeighbors(PackedCollection queryVector, int topK) {
		try (PackedCollection vector = NeighborVector.of(queryVector, 0)) {
			return search(vector, topK, NeighborVector.CONTENT_SCALE);
		}
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Records are ranked by the average of the cosine of the pooled embeddings
	 * and the ratio of the lengths (see {@link NeighborVector}).</p>
	 */
	@Override
	public List<NeighborResult> searchNeighbors(WaveDetails query, String modelId, int topK) {
		try (PackedCollection vector = NeighborVector.of(query, modelId)) {
			return vector == null ? List.of() : search(vector, topK, 1.0f);
		}
	}

	/**
	 * Searches the nearest-neighbor index with a vector built by {@link NeighborVector}.
	 * Only identifiers and scores are reported, so no record is loaded.
	 *
	 * @param vector the query vector, which stays owned by the caller
	 * @param topK   maximum number of results
	 * @param scale  factor applied to each reported score
	 * @return results ordered by descending score
	 */
	private List<NeighborResult> search(PackedCollection vector, int topK, float scale) {
		return diskStore.searchIdentifiers(vector, topK).stream()
				.map(result -> new NeighborResult(result.id, result.score * scale))
				.toList();
	}

	@Override
	public boolean hasEmbedding(String identifier) {
		return diskStore.hasIndexedEmbedding(identifier);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Runs under the same lock as every record write and model declaration, so
	 * it cannot interleave with a {@link #setEmbeddingModel(String)} model switch
	 * and its backfill, or with a {@code put} of the same identifier, either of
	 * which could otherwise leave a stale vector in the index or index a vector
	 * against the wrong model.</p>
	 */
	@Override
	public void insertEmbedding(String identifier, PackedCollection embeddingVector) {
		synchronized (writeLock) {
			WaveDetails details = get(identifier);
			int frames = details == null ? 0 : WaveFeatures.soundingFrames(details, null);
			if (details != null) details.releaseAllData();
			insertEmbedding(identifier, embeddingVector, frames);
		}
	}

	/**
	 * Indexes a record's pooled embedding with its length, without rewriting the
	 * record. Must be called holding {@link #writeLock}.
	 *
	 * @param identifier the content identifier
	 * @param embedding  the pooled embedding, which stays owned by the caller
	 * @param frames     the length in feature frames, or {@code 0} if it is not known
	 */
	private void insertEmbedding(String identifier, PackedCollection embedding, int frames) {
		try (PackedCollection vector = storedVector(embedding, frames)) {
			diskStore.insertEmbedding(identifier, vector);
		}
	}

	/**
	 * Builds the vector the index holds for a record. A record whose length is not known
	 * counts as the shortest there is, so that the embedding is the same share of every
	 * stored vector and the scores of a search by embedding alone stay comparable.
	 *
	 * @param embedding the pooled embedding, which stays owned by the caller
	 * @param frames    the length in feature frames, or {@code 0} if it is not known
	 * @return the vector, owned by the caller
	 */
	private static PackedCollection storedVector(PackedCollection embedding, int frames) {
		return NeighborVector.of(embedding, Math.max(1, frames));
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The declaration and the backfill it triggers run as one operation
	 * under the same lock as every record write, so a concurrent declaration of
	 * another model cannot interleave its vectors with this one's, and a
	 * concurrent write cannot replace a record between the backfill reading its
	 * features and indexing the embedding pooled from them.</p>
	 */
	@Override
	public void setEmbeddingModel(String modelIdentifier) {
		synchronized (writeLock) {
			if (modelIdentifier == null) return;
			boolean reset = diskStore.setIndexModel(modelIdentifier + VECTOR_LAYOUT);

			if (reset || !modelIdentifier.equals(reconciledModel)) {
				indexMissingEmbeddings(modelIdentifier);
				reconciledModel = modelIdentifier;
			}
		}
	}

	/**
	 * Indexes every stored record that holds features for the declared model
	 * but has no embedding in the nearest-neighbor index. This rebuilds the
	 * index after a model change has discarded it (when no record is indexed),
	 * and on the first declaration after opening it adds the records that were
	 * made durable by an automatic batch flush after the index was last saved.
	 * Each such record is re-embedded from its stored features and inserted, so
	 * records complete for the model are searchable immediately rather than only
	 * after a recomputation that will never be triggered for them. Records
	 * without the declared model's features are left out; they are indexed when
	 * their embeddings are computed and stored. Only records missing from the
	 * index are read. Must be called holding {@link #writeLock}.
	 *
	 * @param modelIdentifier the model whose embeddings the index holds
	 */
	private void indexMissingEmbeddings(String modelIdentifier) {
		for (String identifier : diskStore.allIds()) {
			if (diskStore.hasIndexedEmbedding(identifier)) continue;

			WaveDetails details = get(identifier);
			if (details == null || details.getFeatures(modelIdentifier) == null) continue;

			try (PackedCollection vector = NeighborVector.of(details, modelIdentifier)) {
				if (vector != null) diskStore.insertEmbedding(identifier, vector);
			} finally {
				// The record is this method's own copy, so a large store is not held in memory
				details.releaseAllData();
			}
		}
	}

	@Override
	public int indexedEmbeddingCount() {
		return diskStore.indexedEmbeddingCount();
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The marker also records the {@link WaveDetails#FREQUENCY_LAYOUT_VERSION frequency
	 * layout} the store was validated under, on its second line. A marker written under a
	 * layout other than the one this build understands, or before the layout was recorded,
	 * vouches for nothing: the model is not reported, so the next refresh rereads every
	 * record and recomputes frequency data not in the current layout.</p>
	 */
	@Override
	public String getValidatedModel() {
		String[] marker = readValidatedMarker();
		return marker == null ? null : marker[0];
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The tag version is read from the marker's optional third line, gated on the
	 * recorded {@link WaveDetails#FREQUENCY_LAYOUT_VERSION frequency layout} exactly as
	 * {@link #getValidatedModel()} gates the model: a marker written under a layout this
	 * build does not understand, or before the layout was recorded, vouches for no tag
	 * version. A marker with no third line (written by a build without descriptive
	 * tagging, or validated with no tag provider) returns {@code null}.</p>
	 */
	@Override
	public String getValidatedTagVersion() {
		String[] marker = readValidatedMarker();
		return marker == null ? null : marker[1];
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Reads one marker snapshot so the model and tag version always describe the same
	 * written state, even if a concurrent writer atomically replaces the marker.</p>
	 */
	@Override
	public String[] getValidatedModelAndTagVersion() {
		String[] marker = readValidatedMarker();
		return marker == null ? new String[] { null, null } : new String[] { marker[0], marker[1] };
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Reads the model, tag version and the two estimator versions from one marker snapshot, each
	 * gated on the recorded frequency layout exactly as {@link #getValidatedModel()} gates the model.
	 * A marker written by a build that recorded no estimator versions reports {@code null} for them,
	 * which forces one re-queue of key/tempo estimation on the first launch that configures an
	 * estimator.</p>
	 */
	@Override
	public String[] getValidatedAnalysisVersions() {
		String[] marker = readValidatedMarker();
		return marker == null ? new String[] { null, null, null, null } : marker;
	}

	/**
	 * Reads the validated-model marker, gated on the recorded
	 * {@link WaveDetails#FREQUENCY_LAYOUT_VERSION frequency layout}, and returns
	 * {@code [model, tagVersion, keyEstimatorVersion, tempoEstimatorVersion]} with an absent entry as
	 * {@code null}; returns {@code null} when there is no marker, it cannot be read, or it was written
	 * under a layout this build does not understand.
	 *
	 * <p>A tag-only validation (no feature model) stores an empty first line, so the lines are split
	 * without trimming the content as a whole — a leading empty line must survive. The payload of each
	 * optional line is preserved exactly (only a trailing carriage return is removed, to tolerate a
	 * CRLF line ending) rather than trimmed, so every accepted value round-trips — including a tag
	 * version whose serialized form begins or ends with a field separator, which a trim would
	 * otherwise strip and so provoke perpetual re-analysis. The optional lines (tag version and the
	 * two estimator versions) are identified by their prefixes rather than by position, so a marker
	 * that omits any of them still reads the others.</p>
	 *
	 * @return {@code [model, tagVersion, keyEstimatorVersion, tempoEstimatorVersion]}, or {@code null}
	 *         if the marker vouches for nothing
	 */
	private String[] readValidatedMarker() {
		Path marker = markerPath();
		if (!Files.exists(marker)) return null;

		try {
			String[] lines = Files.readString(marker).split("\n", -1);
			int layout = lines.length > 1 && lines[1].trim().startsWith(LAYOUT_PREFIX)
					? Integer.parseInt(lines[1].trim().substring(LAYOUT_PREFIX.length()).trim()) : 0;
			if (layout != WaveDetails.FREQUENCY_LAYOUT_VERSION) return null;

			String model = lines[0].trim();
			String tag = markerField(lines, TAG_PREFIX);
			String keyVersion = markerField(lines, KEY_VERSION_PREFIX);
			String tempoVersion = markerField(lines, TEMPO_VERSION_PREFIX);
			return new String[] { model.isEmpty() ? null : model,
					tag.isEmpty() ? null : tag,
					keyVersion.isEmpty() ? null : keyVersion,
					tempoVersion.isEmpty() ? null : tempoVersion };
		} catch (NumberFormatException e) {
			warn("Unreadable frequency layout in validated-model marker at " + marker, e);
			return null;
		} catch (IOException e) {
			// Degrade to a rescan rather than aborting the library open that reads this.
			warn("Unable to read validated-model marker at " + marker, e);
			return null;
		}
	}

	/**
	 * Returns the payload of the optional marker line that carries {@code prefix}, searched among the
	 * lines after the layout line, or an empty string when no such line is present. Only a trailing
	 * carriage return is removed, so the payload round-trips exactly.
	 *
	 * @param lines  the marker lines
	 * @param prefix the line prefix identifying the field
	 * @return the field payload, or an empty string when absent
	 */
	private static String markerField(String[] lines, String prefix) {
		for (int i = 2; i < lines.length; i++) {
			String line = stripTrailingReturn(lines[i]);
			if (line.startsWith(prefix)) return line.substring(prefix.length());
		}
		return "";
	}

	/**
	 * Removes a single trailing carriage return so a marker written with CRLF line endings
	 * reads the same as one written with {@code \n}, without otherwise altering the line.
	 *
	 * @param line the marker line
	 * @return the line without a trailing {@code \r}
	 */
	private static String stripTrailingReturn(String line) {
		return line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
	}

	/**
	 * Rejects a marker field value that carries a line break, which would split or truncate its line
	 * in the line-oriented marker and so provoke perpetual re-analysis on reopen. A {@code null} value
	 * (the field is not recorded) is allowed.
	 *
	 * @param value the field value, or {@code null}
	 * @param field the field name, used in the exception message
	 * @throws IllegalArgumentException if {@code value} contains a newline or carriage return
	 */
	private static void requireMarkerLine(String value, String field) {
		if (value != null && (value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0)) {
			throw new IllegalArgumentException(field + " must not contain a line break; it would"
					+ " corrupt the line-oriented validated-model marker");
		}
	}

	@Override
	public void setValidatedModel(String modelIdentifier, Predicate<Set<String>> complete) {
		writeValidatedMarker(modelIdentifier, null, null, null, complete);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>A {@code null} tag version records exactly what the tag-free
	 * {@link #setValidatedModel(String, Predicate)} records, so it is routed through that
	 * method: a subclass that refines the established form keeps governing every library
	 * without a tag provider, as the interface's default implementation promises.</p>
	 *
	 * <p>A non-null tag version is written verbatim into the line-oriented marker, so a tag
	 * version carrying a line break (one that the {@code AudioLibrary} path rejects before it
	 * reaches here) is rejected at this boundary rather than silently corrupting the marker.
	 * The field separators the serialized key uses remain valid.</p>
	 *
	 * @throws IllegalArgumentException if {@code tagVersion} contains a line break
	 */
	@Override
	public void setValidatedModel(String modelIdentifier, String tagVersion,
								  Predicate<Set<String>> complete) {
		if (tagVersion == null) {
			setValidatedModel(modelIdentifier, complete);
		} else {
			writeValidatedMarker(modelIdentifier, tagVersion, null, null, complete);
		}
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>When neither estimator version is present this records exactly what
	 * {@link #setValidatedModel(String, String, Predicate)} records, so it is routed through that
	 * method: a subclass that refines the established model-and-tag form keeps governing every library
	 * that configures no estimator, as the interface's default implementation promises. When an
	 * estimator version is present it is written on its own prefixed line after the tag line, so a
	 * marker that records only some of the fields still reads back the others; a version carrying a
	 * line break is rejected at this boundary rather than silently corrupting the marker.</p>
	 */
	@Override
	public void setValidatedModel(String modelIdentifier, String tagVersion, String keyVersion,
								  String tempoVersion, Predicate<Set<String>> complete) {
		if (keyVersion == null && tempoVersion == null) {
			setValidatedModel(modelIdentifier, tagVersion, complete);
		} else {
			writeValidatedMarker(modelIdentifier, tagVersion, keyVersion, tempoVersion, complete);
		}
	}

	/**
	 * Records the validated feature model, tag version and estimator versions in the marker, or clears
	 * it.
	 *
	 * <p>A library configured with only a tag provider or only an estimator validates on those alone
	 * (no feature model), so the marker is cleared only when there is nothing to vouch for — no model,
	 * tag version or estimator version — or the identifier set is incomplete. An absent feature model
	 * is then written as an empty first line (not the literal {@code "null"}), so
	 * {@link #getValidatedModel()} reads no model while the optional lines still vouch for the other
	 * fields. Each optional line is written only when its field was validated, so a library with no
	 * tag provider and no estimators writes a byte-identical two-line marker.</p>
	 *
	 * @param modelIdentifier the validated feature model, or {@code null}
	 * @param tagVersion      the validated tag version, or {@code null}
	 * @param keyVersion      the validated key-estimator version, or {@code null}
	 * @param tempoVersion    the validated tempo-estimator version, or {@code null}
	 * @param complete        whether the given stored identifiers are all complete
	 * @throws IllegalArgumentException if any of {@code tagVersion}, {@code keyVersion} or
	 *                                  {@code tempoVersion} contains a line break, which would split or
	 *                                  truncate a marker line and so provoke perpetual re-analysis on
	 *                                  reopen
	 */
	private void writeValidatedMarker(String modelIdentifier, String tagVersion, String keyVersion,
									  String tempoVersion, Predicate<Set<String>> complete) {
		requireMarkerLine(tagVersion, "tagVersion");
		requireMarkerLine(keyVersion, "keyVersion");
		requireMarkerLine(tempoVersion, "tempoVersion");

		synchronized (writeLock) {
			if ((modelIdentifier == null && tagVersion == null && keyVersion == null && tempoVersion == null)
					|| !complete.test(allIdentifiers())) {
				clearValidatedModel();
				return;
			}

			// The marker must never vouch for a record that is not yet on disk.
			diskStore.flush();

			String contents = (modelIdentifier == null ? "" : modelIdentifier)
					+ "\n" + LAYOUT_PREFIX + WaveDetails.FREQUENCY_LAYOUT_VERSION
					+ (tagVersion == null ? "" : "\n" + TAG_PREFIX + tagVersion)
					+ (keyVersion == null ? "" : "\n" + KEY_VERSION_PREFIX + keyVersion)
					+ (tempoVersion == null ? "" : "\n" + TEMPO_VERSION_PREFIX + tempoVersion);

			Path marker = markerPath();
			Path pending = marker.resolveSibling(VALIDATED_MODEL_FILE_NAME + ".tmp");
			try {
				Files.writeString(pending, contents);
				Files.move(pending, marker, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			} catch (IOException e) {
				// A marker that is not written only costs a rescan next launch.
				warn("Unable to persist validated-model marker at " + marker, e);
			}
		}
	}

	/**
	 * Deletes the validated-model marker, if present. Must be called holding
	 * {@link #writeLock}. The file is checked on every call rather than cached,
	 * because the marker is shared by every store opened on the directory.
	 * Failure is thrown rather than logged: a marker that survives would let
	 * the next launch trust records it never vouched for.
	 *
	 * @throws UncheckedIOException if the marker exists and cannot be deleted
	 */
	private void clearValidatedModel() {
		try {
			Files.deleteIfExists(markerPath());
		} catch (IOException e) {
			throw new UncheckedIOException("Unable to clear validated-model marker at " + markerPath(), e);
		}
	}

	/** Returns the path of the validated-model marker file. */
	private Path markerPath() {
		return new File(rootDir, VALIDATED_MODEL_FILE_NAME).toPath();
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Read lazily from the {@value #PROTOTYPE_INDEX_FILE_NAME} sidecar file the
	 * first time it is requested, so a library opened over an existing directory
	 * restores the index that was persisted on the previous run. A directory with
	 * no sidecar file reports no index.</p>
	 */
	@Override
	public PrototypeIndexData getPrototypeIndex() {
		synchronized (writeLock) {
			if (!prototypeIndexLoaded) {
				prototypeIndex = readPrototypeIndex();
				prototypeIndexLoaded = true;
			}
			return prototypeIndex;
		}
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Held in memory and made durable on the next {@link #flush()} or
	 * {@link #close()}; it is not written immediately, matching how records are
	 * batched.</p>
	 */
	@Override
	public void setPrototypeIndex(PrototypeIndexData index) {
		synchronized (writeLock) {
			prototypeIndex = index;
			prototypeIndexLoaded = true;
			prototypeIndexDirty = true;
		}
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Pending origins live in the {@value #PENDING_ORIGINS_FILE_NAME} sidecar file,
	 * rewritten atomically on every change.</p>
	 */
	@Override
	public boolean persistsPendingOrigins() {
		return true;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The sidecar file is rewritten before this returns. When it cannot be, the
	 * origin is taken back out of the in-memory map before the failure is thrown, so
	 * memory never claims an origin the file lacks and a retry writes it again.</p>
	 */
	@Override
	public void putPendingOrigin(String identifier, SampleOrigin origin) {
		if (identifier == null || origin == null) return;

		synchronized (writeLock) {
			List<SampleOrigin> origins = loadedPendingOrigins()
					.computeIfAbsent(identifier, id -> new ArrayList<>());
			if (origins.contains(origin)) return;
			origins.add(origin);

			try {
				writePendingOrigins();
			} catch (RuntimeException e) {
				origins.remove(origin);
				if (origins.isEmpty()) pendingOrigins.remove(identifier);
				throw e;
			}
		}
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The sidecar file is rewritten before this returns. When it cannot be, the
	 * removed origins are put back in the in-memory map before the failure is thrown,
	 * so memory keeps matching the file and a retry rewrites it.</p>
	 */
	@Override
	public void removePendingOrigins(String identifier) {
		synchronized (writeLock) {
			List<SampleOrigin> removed = loadedPendingOrigins().remove(identifier);
			if (removed == null) return;

			try {
				writePendingOrigins();
			} catch (RuntimeException e) {
				pendingOrigins.put(identifier, removed);
				throw e;
			}
		}
	}

	@Override
	public Map<String, List<SampleOrigin>> pendingOrigins() {
		synchronized (writeLock) {
			Map<String, List<SampleOrigin>> copy = new LinkedHashMap<>();
			loadedPendingOrigins().forEach((id, origins) -> copy.put(id, List.copyOf(origins)));
			return Collections.unmodifiableMap(copy);
		}
	}

	@Override
	public List<SampleOrigin> pendingOrigins(String identifier) {
		synchronized (writeLock) {
			List<SampleOrigin> origins = loadedPendingOrigins().get(identifier);
			return origins == null ? List.of() : List.copyOf(origins);
		}
	}

	/**
	 * Returns the pending origins, reading them from their sidecar file the first time.
	 * An unreadable file is reported and moved aside ({@link #quarantine}) before the store
	 * goes on as if none were pending, so the next write cannot replace what it may still
	 * hold. Must be called holding {@link #writeLock}.
	 *
	 * @return the mutable pending-origin map
	 * @throws UncheckedIOException if an unreadable file cannot be moved aside
	 */
	private Map<String, List<SampleOrigin>> loadedPendingOrigins() {
		if (pendingOrigins != null) return pendingOrigins;

		pendingOrigins = new LinkedHashMap<>();
		Path path = pendingOriginsPath();
		if (!Files.exists(path)) return pendingOrigins;

		try {
			Audio.PendingOrigins data = Audio.PendingOrigins.parseFrom(Files.readAllBytes(path));
			for (Audio.PendingOrigin entry : data.getEntriesList()) {
				List<SampleOrigin> origins = pendingOrigins
						.computeIfAbsent(entry.getIdentifier(), id -> new ArrayList<>());
				SampleOrigin origin = decodeOrigin(entry.getOrigin());
				if (!origins.contains(origin)) origins.add(origin);
			}
		} catch (IOException e) {
			pendingOrigins.clear();
			Path kept = quarantine(path);
			warn("Unable to read pending origins at " + path + "; kept it as " + kept, e);
		}

		return pendingOrigins;
	}

	/**
	 * Moves an unreadable pending-origins file aside, under a name no later write uses,
	 * so whatever it holds is kept for a person to recover.
	 *
	 * @param path the unreadable file
	 * @return where the file was moved
	 * @throws UncheckedIOException if it cannot be moved, since going on would overwrite it
	 */
	private static Path quarantine(Path path) {
		Path kept = path.resolveSibling(PENDING_ORIGINS_FILE_NAME + ".unreadable-" + System.currentTimeMillis());
		try {
			return Files.move(path, kept);
		} catch (IOException e) {
			throw new UncheckedIOException("Unable to keep unreadable pending origins at " + path, e);
		}
	}

	/**
	 * Replaces the pending-origins sidecar file with the current map, deleting it when
	 * nothing is pending. The file is replaced atomically, so a crash leaves either the
	 * previous or the new contents. Must be called holding {@link #writeLock}.
	 *
	 * @throws UncheckedIOException if the file cannot be written, since a caller relies
	 *                              on the origin being durable once this returns
	 */
	private void writePendingOrigins() {
		Path path = pendingOriginsPath();
		try {
			if (pendingOrigins.isEmpty()) {
				Files.deleteIfExists(path);
				return;
			}

			Audio.PendingOrigins.Builder data = Audio.PendingOrigins.newBuilder();
			pendingOrigins.forEach((id, origins) -> origins.forEach(origin ->
					data.addEntries(Audio.PendingOrigin.newBuilder()
							.setIdentifier(id)
							.setOrigin(encodeOrigin(origin)))));

			Files.createDirectories(path.getParent());
			Path temp = path.resolveSibling(PENDING_ORIGINS_FILE_NAME + ".tmp");
			Files.write(temp, data.build().toByteArray());
			Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} catch (IOException e) {
			throw new UncheckedIOException("Unable to persist pending origins at " + path, e);
		}
	}

	/** Returns the path of the pending-origins sidecar file. */
	private Path pendingOriginsPath() {
		return new File(rootDir, PENDING_ORIGINS_FILE_NAME).toPath();
	}

	@Override
	public void flush() {
		synchronized (writeLock) {
			diskStore.flush();
			writePrototypeIndexIfDirty();
		}
	}

	@Override
	public void close() {
		synchronized (writeLock) {
			writePrototypeIndexIfDirty();
			diskStore.close();
		}
	}

	/**
	 * Reads the persisted prototype index from its sidecar file, degrading to
	 * {@code null} (no index) rather than throwing when the file is absent or
	 * unreadable, so a library can still open over the directory. Must be called
	 * holding {@link #writeLock}.
	 *
	 * @return the persisted index, or {@code null} if none is stored or it cannot be read
	 */
	private PrototypeIndexData readPrototypeIndex() {
		Path indexPath = prototypeIndexPath();
		if (!Files.exists(indexPath)) return null;

		try {
			return decodePrototypeIndex(
					Audio.PrototypeIndex.parseFrom(Files.readAllBytes(indexPath)));
		} catch (IOException e) {
			warn("Unable to read prototype index at " + indexPath, e);
			return null;
		}
	}

	/**
	 * Writes the prototype index to its sidecar file when it has changed since the
	 * last write, deleting the file when the index was cleared. The file is
	 * replaced atomically so a concurrent reader never sees a half-written index.
	 * A write failure only costs a recomputation on the next launch, so it is
	 * logged rather than thrown. Must be called holding {@link #writeLock}.
	 */
	private void writePrototypeIndexIfDirty() {
		if (!prototypeIndexDirty) return;

		Path indexPath = prototypeIndexPath();
		try {
			if (prototypeIndex == null) {
				Files.deleteIfExists(indexPath);
			} else {
				Path pending = indexPath.resolveSibling(PROTOTYPE_INDEX_FILE_NAME + ".tmp");
				Files.write(pending, encodePrototypeIndex(prototypeIndex).toByteArray());
				Files.move(pending, indexPath,
						StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			}
			prototypeIndexDirty = false;
		} catch (IOException e) {
			warn("Unable to persist prototype index at " + indexPath, e);
		}
	}

	/** Returns the path of the prototype-index sidecar file. */
	private Path prototypeIndexPath() {
		return new File(rootDir, PROTOTYPE_INDEX_FILE_NAME).toPath();
	}

	/**
	 * Encodes a {@link WaveDetails} into a protobuf {@link Audio.WaveDetailData},
	 * including raw audio data only when {@code audioPrecision} is non-null.
	 *
	 * @param details        the wave details to encode
	 * @param audioPrecision the numeric precision for audio data, or {@code null} to omit audio
	 * @return the protobuf-encoded wave detail data
	 */
	public static Audio.WaveDetailData encode(WaveDetails details, Precision audioPrecision) {
		Audio.WaveDetailData.Builder data = Audio.WaveDetailData.newBuilder()
				.setSampleRate(details.getSampleRate())
				.setChannelCount(details.getChannelCount())
				.setFrameCount(details.getFrameCount())
				.setSilent(details.isSilent())
				.setPersistent(details.isPersistent())
				.setFreqSampleRate(details.getFreqSampleRate())
				.setFreqBinCount(details.getFreqBinCount())
				.setFreqChannelCount(details.getFreqChannelCount())
				.setFreqFrameCount(details.getFreqFrameCount())
				.setFreqLayoutVersion(details.getFreqLayoutVersion())
				.setFreqData(CollectionEncoder.encode(details.getFreqData(), Precision.FP32))
				.setFeatureSampleRate(details.getLegacyFeatureSampleRate())
				.setFeatureBinCount(details.getLegacyFeatureBinCount())
				.setFeatureChannelCount(details.getLegacyFeatureChannelCount())
				.setFeatureFrameCount(details.getLegacyFeatureFrameCount())
				.setFeatureData(CollectionEncoder.encode(details.getLegacyFeatureData(), Precision.FP32))
				.putAllSimilarities(details.getLegacySimilarities())
				.setSimilarityVersion(WaveDetailsFactory.SIMILARITY_VERSION);
		for (String modelId : details.getFeatureModelIdentifiers()) {
			data.addFeatureSets(encodeFeatureSet(details.getFeatures(modelId)));
		}
		for (TagModelVersion key : details.getTagModelVersions()) {
			data.addTagSets(encodeTagSet(details.getTags(key)));
		}
		if (details.getIdentifier() != null) data.setIdentifier(details.getIdentifier());
		if (details.getRank() != null) data.setRank(details.getRank());
		if (!details.getInstrumentValue().isEmpty()) data.setInstrument(encodeInstrument(details.getInstrumentValue()));
		if (hasEstimate(details.getKeyValue(), details.getKeyCorrectionRevision())) {
			data.setKey(encodeKey(details.getKeyValue(), details.getKeyCorrectionRevision()));
		}
		if (hasEstimate(details.getTempoValue(), details.getTempoCorrectionRevision())) {
			data.setTempo(encodeTempo(details.getTempoValue(), details.getTempoCorrectionRevision()));
		}
		data.setKeyEstimatorVersion(details.getKeyEstimatorVersion());
		data.setTempoEstimatorVersion(details.getTempoEstimatorVersion());
		data.setHistory(details.getHistory());
		for (SampleOrigin origin : details.getOrigins().all()) {
			data.addOrigins(encodeOrigin(origin));
		}
		if (audioPrecision != null) {
			data.setData(CollectionEncoder.encode(details.getData(), audioPrecision));
		}

		return data.build();
	}

	/**
	 * Encodes a single {@link WaveFeatures} into a protobuf {@link Audio.FeatureSet}.
	 *
	 * @param features the feature set to encode
	 * @return the encoded FeatureSet
	 */
	private static Audio.FeatureSet encodeFeatureSet(WaveFeatures features) {
		return Audio.FeatureSet.newBuilder()
				.setModelIdentifier(features.getModelIdentifier())
				.setFeatureSampleRate(features.getFeatureSampleRate())
				.setFeatureChannelCount(features.getFeatureChannelCount())
				.setFeatureBinCount(features.getFeatureBinCount())
				.setFeatureFrameCount(features.getFeatureFrameCount())
				.setFeatureData(CollectionEncoder.encode(features.getFeatureData(), Precision.FP32))
				.putAllSimilarities(features.getSimilarities())
				.setSimilarityVersion(WaveDetailsFactory.SIMILARITY_VERSION)
				.build();
	}

	/**
	 * Encodes a single {@link WaveTags} into a protobuf {@link Audio.TagSet}.
	 *
	 * @param tags the tag set to encode
	 * @return the encoded TagSet
	 */
	private static Audio.TagSet encodeTagSet(WaveTags tags) {
		return Audio.TagSet.newBuilder()
				.setModelIdentifier(tags.getModelIdentifier())
				.setVocabularyVersion(tags.getVocabularyVersion())
				.putAllTags(tags.getTags())
				.build();
	}

	/**
	 * Decodes a protobuf {@link Audio.TagSet} into a {@link WaveTags}.
	 *
	 * @param tagSet the protobuf tag set to decode
	 * @return the decoded tag set
	 */
	private static WaveTags decodeTagSet(Audio.TagSet tagSet) {
		return new WaveTags(new TagModelVersion(tagSet.getModelIdentifier(),
				tagSet.getVocabularyVersion()), tagSet.getTagsMap());
	}

	/**
	 * Decodes a protobuf {@link Audio.WaveDetailData} into a {@link WaveDetails}.
	 *
	 * <p>A similarity map is populated only when it was stored under the current
	 * {@link #isSimilarityCurrent(int) similarity version}; scores from an earlier rule are
	 * dropped here, so that every reader of a store, a legacy library file or a migration
	 * starts from scores the current rule would give.</p>
	 *
	 * @param data                the protobuf data to decode
	 * @param includeSimilarities whether to populate the similarity map; when false,
	 *                            the map is left empty to avoid N² memory growth
	 * @return the decoded WaveDetails
	 */
	public static WaveDetails decode(Audio.WaveDetailData data, boolean includeSimilarities) {
		WaveDetails details = new WaveDetails(data.getIdentifier().isBlank() ? null : data.getIdentifier());
		details.setSampleRate(data.getSampleRate());
		details.setChannelCount(data.getChannelCount());
		details.setFrameCount(data.getFrameCount());
		details.setSilent(data.getSilent());
		details.setPersistent(data.getPersistent());
		details.setFreqSampleRate(data.getFreqSampleRate());
		details.setFreqBinCount(data.getFreqBinCount());
		details.setFreqChannelCount(data.getFreqChannelCount());
		details.setFreqFrameCount(data.getFreqFrameCount());
		details.setFreqLayoutVersion(data.getFreqLayoutVersion());
		details.setFreqData(CollectionEncoder.decode(data.getFreqData()));
		details.setFeatureSampleRate(data.getFeatureSampleRate());
		details.setFeatureBinCount(data.getFeatureBinCount());
		details.setFeatureChannelCount(data.getFeatureChannelCount());
		details.setFeatureFrameCount(data.getFeatureFrameCount());
		if (data.hasFeatureData()) details.setFeatureData(CollectionEncoder.decode(data.getFeatureData()));
		if (includeSimilarities && isSimilarityCurrent(data.getSimilarityVersion())) {
			details.getLegacySimilarities().putAll(data.getSimilaritiesMap());
		}
		for (Audio.FeatureSet featureSet : data.getFeatureSetsList()) {
			details.putFeatures(decodeFeatureSet(featureSet, includeSimilarities));
		}
		for (Audio.TagSet tagSet : data.getTagSetsList()) {
			details.putTags(decodeTagSet(tagSet));
		}
		if (data.hasRank()) details.setRank(data.getRank());
		if (data.hasInstrument()) {
			Audio.InstrumentEstimate instrument = data.getInstrument();
			if (instrument.hasComputed()) details.setComputedInstrument(decodeInstrument(instrument.getComputed()));
			details.setInstrumentCorrection(correction(
					instrument.hasUser() ? decodeInstrument(instrument.getUser()) : null, instrument.hasNone()));
		}
		if (data.hasKey()) {
			Audio.KeyEstimate key = data.getKey();
			if (key.hasComputed()) details.setComputedKey(decodeKey(key.getComputed()));
			details.setKeyCorrection(correction(key.hasUser() ? decodeKey(key.getUser()) : null, key.hasNone()));
			// After the correction, whose setter advances the revision
			details.setKeyCorrectionRevision(key.getCorrectionRevision());
		}
		if (data.hasTempo()) {
			Audio.TempoEstimate tempo = data.getTempo();
			if (tempo.hasComputed() && !tempo.getComputed().hasNone()) {
				details.setComputedTempo(decodeTempo(tempo.getComputed()));
			}
			boolean userTempo = tempo.hasUser() && !tempo.getUser().hasNone();
			details.setTempoCorrection(correction(userTempo ? decodeTempo(tempo.getUser()) : null,
					tempo.hasUser() && tempo.getUser().hasNone()));
			// After the correction, whose setter advances the revision
			details.setTempoCorrectionRevision(tempo.getCorrectionRevision());
		}
		details.setKeyEstimatorVersion(data.getKeyEstimatorVersion());
		details.setTempoEstimatorVersion(data.getTempoEstimatorVersion());
		details.setHistory(data.getHistory());
		for (Audio.SampleOrigin origin : data.getOriginsList()) {
			details.getOrigins().add(decodeOrigin(origin));
		}
		if (data.hasData()) details.setData(CollectionEncoder.decode(data.getData()));
		return details;
	}

	/**
	 * Encodes the populated slots of an instrument/type classification.
	 *
	 * @param value the computed and user slots; at least one is populated
	 * @return the encoded estimate, carrying only the populated slots; a none
	 *         correction is the {@code none} choice of the {@code correction} oneof
	 */
	private static Audio.InstrumentEstimate encodeInstrument(OverridableValue<InstrumentClassification> value) {
		Audio.InstrumentEstimate.Builder out = Audio.InstrumentEstimate.newBuilder();
		if (value.computed() != null) out.setComputed(encodeInstrument(value.computed()));
		if (value.override() != null) out.setUser(encodeInstrument(value.override()));
		if (value.isOverrideNone()) out.setNone(NO_VALUE);
		return out.build();
	}

	/**
	 * Encodes one instrument/type label, omitting the unset confidence and classifier.
	 *
	 * @param classification the classification to encode
	 * @return the encoded classification
	 */
	private static Audio.InstrumentClassification encodeInstrument(InstrumentClassification classification) {
		Audio.InstrumentClassification.Builder out = Audio.InstrumentClassification.newBuilder()
				.setLabel(classification.label());
		if (classification.confidence() != null) out.setConfidence(classification.confidence());
		if (classification.classifierIdentifier() != null) {
			out.setClassifierIdentifier(classification.classifierIdentifier());
		}
		return out.build();
	}

	/**
	 * Decodes one instrument/type label; absent optional fields decode to {@code null}.
	 *
	 * @param data the protobuf classification
	 * @return the decoded classification
	 */
	private static InstrumentClassification decodeInstrument(Audio.InstrumentClassification data) {
		return new InstrumentClassification(data.getLabel(),
				data.hasConfidence() ? data.getConfidence() : null,
				data.hasClassifierIdentifier() ? data.getClassifierIdentifier() : null);
	}

	/**
	 * Encodes the populated slots of a musical key and its correction revision.
	 *
	 * @param value    the computed and user slots
	 * @param revision the {@link WaveDetails#getKeyCorrectionRevision() correction revision}
	 * @return the encoded estimate, carrying only the populated slots; a none
	 *         correction is the {@code none} choice of the {@code correction} oneof
	 */
	private static Audio.KeyEstimate encodeKey(OverridableValue<MusicalKey> value, int revision) {
		Audio.KeyEstimate.Builder out = Audio.KeyEstimate.newBuilder().setCorrectionRevision(revision);
		if (value.computed() != null) out.setComputed(encodeKey(value.computed()));
		if (value.override() != null) out.setUser(encodeKey(value.override()));
		if (value.isOverrideNone()) out.setNone(NO_VALUE);
		return out.build();
	}

	/**
	 * Encodes one musical key: its pitch system (as the stable proto number), its
	 * tonic pitch class, its scale shape (interval pattern plus advisory name) and
	 * confidence. The pitch-class-to-frequency mapping is not written — it is
	 * reconstructed on demand from the system's {@code KeyboardTuning}.
	 *
	 * @param key the key to encode
	 * @return the encoded key
	 */
	private static Audio.MusicalKey encodeKey(MusicalKey key) {
		Audio.MusicalKey.Builder out = Audio.MusicalKey.newBuilder()
				.setSystemValue(key.system().protoNumber())
				.setTonic(key.tonicClass());

		ScaleShape shape = key.scaleShape();
		if (shape != null) {
			Audio.ScaleReference.Builder scale = Audio.ScaleReference.newBuilder();
			for (int interval : shape.intervals()) scale.addIntervals(interval);
			if (shape.name() != null) scale.setName(shape.name());
			out.setScale(scale);
		}

		if (key.confidence() != null) out.setConfidence(key.confidence());
		return out.build();
	}

	/**
	 * Decodes one musical key, resolving the pitch system through the
	 * {@link PitchSystem} registry. A key whose system is unspecified or unknown
	 * to this build, or whose tonic falls outside that system's period, decodes to
	 * {@code null} ("no key") rather than to a guessed value. This is a deliberate
	 * semantic change from the narrow representation, which decoded such data to a
	 * non-null key carrying {@code UNKNOWN} sentinels; the general model has no
	 * sentinel, so an unreadable key is modelled as the absence of a key.
	 *
	 * @param data the protobuf key
	 * @return the decoded key, or {@code null} when no key can be read
	 */
	private static MusicalKey decodeKey(Audio.MusicalKey data) {
		PitchSystem<?> system = PitchSystem.forNumber(data.getSystemValue());
		if (system == null) return null;

		int tonic = data.getTonic();
		if (tonic < 0 || tonic >= system.period()) return null;

		ScaleShape shape = null;
		if (data.hasScale()) {
			Audio.ScaleReference scale = data.getScale();
			int[] intervals = new int[scale.getIntervalsCount()];
			for (int i = 0; i < intervals.length; i++) intervals[i] = scale.getIntervals(i);
			shape = new ScaleShape(intervals, scale.hasName() ? scale.getName() : null);
		}

		return new MusicalKey(system, tonic, shape, data.hasConfidence() ? data.getConfidence() : null);
	}

	/**
	 * Encodes the populated slots of a tempo and its correction revision.
	 *
	 * @param value    the computed and user slots
	 * @param revision the {@link WaveDetails#getTempoCorrectionRevision() correction revision}
	 * @return the encoded estimate, carrying only the populated slots; a none
	 *         correction is a user {@code TempoValue} whose measure is {@code none}
	 */
	private static Audio.TempoEstimate encodeTempo(OverridableValue<Tempo> value, int revision) {
		Audio.TempoEstimate.Builder out = Audio.TempoEstimate.newBuilder().setCorrectionRevision(revision);
		if (value.computed() != null) out.setComputed(encodeTempo(value.computed()));
		if (value.override() != null) out.setUser(encodeTempo(value.override()));
		if (value.isOverrideNone()) out.setUser(Audio.TempoValue.newBuilder().setNone(NO_VALUE));
		return out.build();
	}

	/**
	 * Encodes one tempo, omitting an unset confidence.
	 *
	 * @param tempo the tempo to encode
	 * @return the encoded tempo
	 */
	private static Audio.TempoValue encodeTempo(Tempo tempo) {
		Audio.TempoValue.Builder out = Audio.TempoValue.newBuilder().setBpm(tempo.bpm());
		if (tempo.confidence() != null) out.setConfidence(tempo.confidence());
		return out.build();
	}

	/**
	 * Decodes one tempo; an absent confidence decodes to {@code null}.
	 *
	 * @param data the protobuf tempo
	 * @return the decoded tempo
	 */
	private static Tempo decodeTempo(Audio.TempoValue data) {
		return new Tempo(data.getBpm(), data.hasConfidence() ? data.getConfidence() : null);
	}

	/**
	 * Returns whether an attribute's estimate message is written: when it holds a computed value
	 * or a correction, or when its correction has changed at least once, so a removed correction
	 * keeps its revision even with nothing else to write.
	 *
	 * @param value    the computed and user slots
	 * @param revision the attribute's correction revision
	 * @return whether the estimate is written
	 */
	private static boolean hasEstimate(OverridableValue<?> value, int revision) {
		return !value.isEmpty() || revision != 0;
	}

	/**
	 * Decodes the user slot of an instrument, key or tempo estimate: the decoded value, or none
	 * when the slot says the person stated there is no value, or no correction at all.
	 *
	 * @param value the decoded user value, or {@code null} when there is none (or it could not
	 *              be read, which is no correction rather than a guess)
	 * @param none  whether the user slot holds none
	 * @param <T>   the type of the attribute's value
	 * @return the correction, or {@code null} when there is none
	 */
	private static <T> ValueOption<T> correction(T value, boolean none) {
		if (value != null) return ValueOption.of(value);
		return none ? ValueOption.none() : null;
	}

	/**
	 * Encodes an origin verbatim, omitting only the components that are {@code null}.
	 *
	 * @param origin the origin to encode
	 * @return the encoded origin
	 */
	static Audio.SampleOrigin encodeOrigin(SampleOrigin origin) {
		Audio.SampleOrigin.Builder out = Audio.SampleOrigin.newBuilder();
		if (origin.sourceName() != null) out.setSourceName(origin.sourceName());
		if (origin.packName() != null) out.setPackName(origin.packName());
		if (origin.sourceUrl() != null) out.setSourceUrl(origin.sourceUrl());
		return out.build();
	}

	/**
	 * Decodes an origin verbatim; absent components decode to {@code null}.
	 *
	 * @param data the protobuf origin
	 * @return the decoded origin
	 */
	static SampleOrigin decodeOrigin(Audio.SampleOrigin data) {
		return new SampleOrigin(
				data.hasSourceName() ? data.getSourceName() : null,
				data.hasPackName() ? data.getPackName() : null,
				data.hasSourceUrl() ? data.getSourceUrl() : null);
	}

	/**
	 * Decodes a protobuf {@link Audio.FeatureSet} into a {@link WaveFeatures}.
	 *
	 * @param featureSet          the protobuf feature set to decode
	 * @param includeSimilarities whether to populate the similarity map
	 * @return the decoded feature set
	 */
	private static WaveFeatures decodeFeatureSet(Audio.FeatureSet featureSet, boolean includeSimilarities) {
		PackedCollection featureData = featureSet.hasFeatureData()
				? CollectionEncoder.decode(featureSet.getFeatureData()) : null;
		WaveFeatures features = new WaveFeatures(
				featureSet.getModelIdentifier(),
				featureSet.getFeatureSampleRate(),
				featureSet.getFeatureChannelCount(),
				featureSet.getFeatureBinCount(),
				featureSet.getFeatureFrameCount(),
				featureData);
		if (includeSimilarities && isSimilarityCurrent(featureSet.getSimilarityVersion())) {
			features.getSimilarities().putAll(featureSet.getSimilaritiesMap());
		}
		return features;
	}

	/**
	 * Returns whether a stored similarity map was computed under the current
	 * {@link WaveDetailsFactory#SIMILARITY_VERSION similarity rule}. A map stored under
	 * any other version, including one stored before the version was recorded (which
	 * reads as {@code 0}), holds scores that would rank differently from the scores the
	 * current rule computes, so it is discarded on load rather than reused; the scores
	 * are recomputed when they are next needed. Nothing is asked of the person: an
	 * older release reading the record back is better served by the current scores too.
	 *
	 * @param storedVersion the similarity version recorded with the map
	 * @return true if the map's scores may be used
	 */
	public static boolean isSimilarityCurrent(int storedVersion) {
		return storedVersion == WaveDetailsFactory.SIMILARITY_VERSION;
	}

	/**
	 * Encodes a {@link PrototypeIndexData} to its protobuf representation.
	 */
	public static Audio.PrototypeIndex encodePrototypeIndex(PrototypeIndexData index) {
		Audio.PrototypeIndex.Builder builder = Audio.PrototypeIndex.newBuilder()
				.setComputedAt(index.computedAt());

		if (index.modelIdentifier() != null) builder.setModelIdentifier(index.modelIdentifier());
		if (index.sampledIdentifierCount() > 0) builder.setSampledIdentifierCount(index.sampledIdentifierCount());

		for (PrototypeIndexData.Community community : index.communities()) {
			builder.addCommunities(Audio.PrototypeCommunity.newBuilder()
					.setPrototypeIdentifier(community.prototypeIdentifier())
					.setCentrality(community.centrality())
					.addAllMemberIdentifiers(community.memberIdentifiers())
					.build());
		}

		return builder.build();
	}

	/**
	 * Decodes a protobuf {@code PrototypeIndex} to its in-memory representation.
	 */
	public static PrototypeIndexData decodePrototypeIndex(Audio.PrototypeIndex proto) {
		List<PrototypeIndexData.Community> communities = proto.getCommunitiesList().stream()
				.map(c -> new PrototypeIndexData.Community(
						c.getPrototypeIdentifier(),
						c.getCentrality(),
						c.getMemberIdentifiersList()))
				.toList();

		String modelIdentifier = proto.getModelIdentifier().isBlank() ? null : proto.getModelIdentifier();
		int sampledIdentifierCount = proto.hasSampledIdentifierCount()
				? (int) proto.getSampledIdentifierCount() : 0;
		return new PrototypeIndexData(proto.getComputedAt(), modelIdentifier,
				sampledIdentifierCount, communities);
	}
}
