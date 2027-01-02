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

package org.almostrealism.audio.data;

import org.almostrealism.audio.similarity.PrototypeIndexData;
import org.almostrealism.collect.PackedCollection;

import java.io.Closeable;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Abstraction for persisting and retrieving {@link WaveDetails} records,
 * optionally supporting vector-based nearest neighbor search.
 *
 * <p>This interface decouples {@link org.almostrealism.audio.AudioLibrary}
 * from any specific persistence implementation. Implementations may use
 * protobuf disk stores, in-memory maps, or other backends.</p>
 *
 * <p>When an embedding vector is provided via {@link #put(String, WaveDetails, PackedCollection)},
 * the implementation may index it for approximate nearest neighbor search
 * accessible through {@link #searchNeighbors(PackedCollection, int)}.</p>
 *
 * @see WaveDetails
 * @see org.almostrealism.audio.AudioLibrary
 */
public interface WaveDetailsStore extends Closeable {

	/**
	 * Retrieve a {@link WaveDetails} by its content identifier.
	 * Implementations should load from disk if not in memory.
	 *
	 * <p>The returned instance is owned by the caller: each call yields a
	 * distinct, disposable {@link WaveDetails} whose lifecycle is independent of
	 * the store's, so a caller may mutate it or release its backing data (for
	 * example via {@link WaveDetails#releaseAllData()}) without affecting the
	 * store or any other reader. An implementation that keeps records in memory
	 * must therefore return a fresh instance rather than its stored one — the
	 * returned record may read through immutable data the store also holds (a
	 * deferred decode over a cached message, for instance), but releasing or
	 * mutating it drops or copies only this record's own wrappers and never
	 * reaches the store's retained copy. This is what lets a streaming consumer
	 * release each record's heavy tensors as soon as it has finished with it; the
	 * store's own retention of that data (any cache behind it) is bounded
	 * separately by the store, not by this contract. See
	 * {@code org.almostrealism.studio.discovery.PrototypeDiscovery}.</p>
	 *
	 * @param identifier the content identifier (MD5 hash)
	 * @return a caller-owned {@link WaveDetails}, or {@code null} if not found
	 */
	WaveDetails get(String identifier);

	/**
	 * Store a {@link WaveDetails} record without an embedding vector.
	 *
	 * @param identifier the content identifier
	 * @param details    the details to store
	 */
	void put(String identifier, WaveDetails details);

	/**
	 * Store a {@link WaveDetails} record with an embedding vector for
	 * nearest neighbor indexing.
	 *
	 * <p>The caller keeps ownership of {@code embeddingVector}: an implementation
	 * that indexes it must copy its values before returning, so the caller may
	 * release the vector as soon as this method returns.</p>
	 *
	 * @param identifier      the content identifier
	 * @param details         the details to store
	 * @param embeddingVector the embedding vector for similarity search
	 */
	void put(String identifier, WaveDetails details, PackedCollection embeddingVector);

	/**
	 * Stores a record with the mean-pooled embedding of {@code modelId}'s features when it has
	 * them, so it joins the nearest-neighbour index under that model, and without one otherwise.
	 * The pooled embedding is a temporary this method owns; it is released once the store has
	 * taken its copy (see {@link #put(String, WaveDetails, PackedCollection)}).
	 *
	 * @param identifier the content identifier
	 * @param details    the record to store
	 * @param modelId    the model whose features are pooled, or {@code null} for the record's default
	 */
	default void putWithEmbedding(String identifier, WaveDetails details, String modelId) {
		PackedCollection embedding = details.meanPooledEmbedding(modelId);
		if (embedding == null) {
			put(identifier, details);
			return;
		}

		// The store indexes the vector under the active model; make it the model the vector was pooled from
		if (modelId != null) details.setActiveModelIdentifier(modelId);
		try {
			put(identifier, details, embedding);
		} finally {
			embedding.destroy();
		}
	}

	/**
	 * Remove the record (and any indexed embedding) for the given identifier.
	 * Implementations should treat removal of an absent identifier as a no-op.
	 *
	 * @param identifier the content identifier to remove
	 */
	void delete(String identifier);

	/**
	 * Check whether a record with the given identifier exists.
	 *
	 * @param identifier the content identifier
	 * @return {@code true} if the record exists
	 */
	boolean containsKey(String identifier);

	/**
	 * Return all stored identifiers.
	 *
	 * @return an unmodifiable set of all identifiers in the store
	 */
	Set<String> allIdentifiers();

	/**
	 * Return the number of stored records.
	 *
	 * @return record count
	 */
	int size();

	/**
	 * Search for the nearest neighbors of the given query vector.
	 *
	 * @param queryVector the query embedding vector
	 * @param topK        maximum number of results
	 * @return results ordered by descending similarity, or empty if
	 *         no vectors are indexed
	 */
	List<NeighborResult> searchNeighbors(PackedCollection queryVector, int topK);

	/**
	 * Search for the records most likely to score highest against the given
	 * record.
	 *
	 * <p>The similarity of two records depends on how well their lengths match as
	 * well as on their features, and a pooled embedding holds no length. A store
	 * that indexes the length of its records should override this to rank by both.
	 * The default ranks by the pooled embedding alone.</p>
	 *
	 * @param query   the record to search around
	 * @param modelId the model whose features are compared, or {@code null} for
	 *                the record's active model
	 * @param topK    maximum number of results
	 * @return results ordered by descending similarity, or empty if no vectors are
	 *         indexed or the record has no features for the model
	 * @see org.almostrealism.audio.similarity.SimilaritySearch#nearest
	 */
	default List<NeighborResult> searchNeighbors(WaveDetails query, String modelId, int topK) {
		PackedCollection embedding = query.meanPooledEmbedding(modelId);
		if (embedding == null) return List.of();

		try {
			return searchNeighbors(embedding, topK);
		} finally {
			embedding.destroy();
		}
	}

	/**
	 * Check whether the nearest-neighbor index has an embedding for the
	 * given identifier. Implementations that do not maintain a vector
	 * index should return {@code false}.
	 *
	 * @param identifier the content identifier
	 * @return {@code true} if a vector entry is indexed for this identifier
	 */
	boolean hasEmbedding(String identifier);

	/**
	 * Insert (or replace) a vector entry in the nearest-neighbor index for
	 * the given identifier without rewriting the underlying record. This
	 * is intended for backfill scenarios where the record is already
	 * persisted with valid feature data but the corresponding vector is
	 * missing from the index. Implementations that do not maintain a
	 * vector index may treat this as a no-op.
	 *
	 * @param identifier      the content identifier
	 * @param embeddingVector the embedding vector to index
	 */
	void insertEmbedding(String identifier, PackedCollection embeddingVector);

	/**
	 * Declare the model whose embeddings the nearest-neighbor index holds.
	 * Embeddings from different models cannot share an index, so when the
	 * declared model differs from the one the index was built from, the index
	 * is discarded and rebuilt as embeddings for the declared model arrive.
	 * Declaring the same model again is normally a no-op, but it may still
	 * rebuild the index when the model was recorded yet its index is missing
	 * (for example after a run was interrupted between recording the model and
	 * writing the index), so callers should not rely on an unconditional no-op.
	 * Declaring {@code null} is always a no-op. Implementations that do not
	 * maintain a vector index may ignore this; the default implementation does
	 * nothing.
	 *
	 * @param modelIdentifier the model producing the embeddings, or {@code null}
	 */
	default void setEmbeddingModel(String modelIdentifier) {
	}

	/**
	 * Return the number of indexed vectors in the nearest-neighbor index.
	 * Implementations that do not maintain a vector index should return
	 * {@code 0}.
	 *
	 * @return the number of indexed embeddings
	 */
	int indexedEmbeddingCount();

	/**
	 * Return the feature model the store's contents were last fully validated
	 * against, as persisted by {@link #setValidatedModel(String, Predicate)}, or
	 * {@code null} if none was recorded. A library seeds its completeness
	 * bookkeeping from this so that reopening a store under an unchanged model
	 * does not have to read every record to confirm it is complete. An index
	 * written before the model was recorded returns {@code null} here, which
	 * forces that confirming scan. Implementations that do not persist this
	 * marker return {@code null}. Because the marker is only an optimization
	 * hint, an implementation that cannot read it degrades to {@code null}
	 * (forcing the scan) rather than throwing, so a library can open over it.
	 *
	 * @return the last-validated feature model, or {@code null}
	 */
	default String getValidatedModel() {
		return null;
	}

	/**
	 * Return whether this store's records must be re-analysed for the given
	 * feature model: it holds records, and it was not last fully validated
	 * against that model (see {@link #getValidatedModel()}) — as after upgrading
	 * from a release whose features came from another model, or after such a
	 * re-analysis was interrupted. An empty store (a first install) and a
	 * {@code null} model never need re-analysis.
	 *
	 * @param modelIdentifier the current feature model, or {@code null} if there is none
	 * @return {@code true} if the stored records are re-analysed for {@code modelIdentifier}
	 */
	default boolean needsReanalysis(String modelIdentifier) {
		return modelIdentifier != null && size() > 0 && !modelIdentifier.equals(getValidatedModel());
	}

	/**
	 * Return the descriptive-tag version the store's contents were last validated
	 * against, as persisted beside the feature model by
	 * {@link #setValidatedModel(String, String, Predicate)}, or {@code null} if none
	 * was recorded. This is the counterpart of {@link #getValidatedModel()} for tags:
	 * a store written before any tag version was recorded (every store written by a
	 * build without descriptive tagging) returns {@code null} here, which a library
	 * reads as "the stored samples hold no current-version tags" and so re-tags them.
	 * Implementations that do not persist this marker return {@code null}.
	 *
	 * @return the last-validated tag version, or {@code null}
	 */
	default String getValidatedTagVersion() {
		return null;
	}

	/**
	 * Return the validated feature model and tag version as a single
	 * {@code [model, tagVersion]} pair read from one marker snapshot, each entry
	 * {@code null} when absent (exactly as {@link #getValidatedModel()} and
	 * {@link #getValidatedTagVersion()} report them individually).
	 *
	 * <p>A library seeds its completeness bookkeeping from both values together, so they
	 * must describe the same marker state: the marker is atomically replaced and shared by
	 * every store opened on the directory, and reading the two values through separate
	 * calls could straddle a concurrent writer and return a {@code (model, tagVersion)}
	 * pair that was never written. This accessor reads both from one snapshot so that
	 * cannot happen. The default implementation combines the two individual getters, which
	 * is adequate for implementations that hold no persisted marker; a persisting store
	 * overrides it to read a single snapshot.</p>
	 *
	 * @return {@code [model, tagVersion]}, each entry {@code null} when absent
	 */
	default String[] getValidatedModelAndTagVersion() {
		return new String[] { getValidatedModel(), getValidatedTagVersion() };
	}

	/**
	 * Return the full validated-analysis marker as a single
	 * {@code [model, tagVersion, keyEstimatorVersion, tempoEstimatorVersion]} snapshot, each entry
	 * {@code null} when absent. This is the superset of {@link #getValidatedModelAndTagVersion()} the
	 * library reads to reconstruct the validation key under which its stored records were last marked
	 * complete, so an unchanged relaunch — same feature model, tag version and estimator versions —
	 * recognises its marker and skips the per-record completeness scan.
	 *
	 * <p>Like {@link #getValidatedModelAndTagVersion()}, the four values are read from one marker
	 * snapshot so a concurrent atomic marker replacement is never straddled into a combination that was
	 * never written. The default implementation reports no estimator versions (a store that does not
	 * persist them), deferring the model and tag version to the individual getters; a persisting store
	 * overrides it to read all four from a single snapshot without consulting those getters.</p>
	 *
	 * @return {@code [model, tagVersion, keyEstimatorVersion, tempoEstimatorVersion]}, each entry
	 *         {@code null} when absent
	 */
	default String[] getValidatedAnalysisVersions() {
		String[] modelAndTag = getValidatedModelAndTagVersion();
		return new String[] { modelAndTag[0], modelAndTag[1], null, null };
	}

	/**
	 * Return whether this store's records must be re-tagged for the given tag
	 * version: it holds records, and it was not last validated against that version
	 * (see {@link #getValidatedTagVersion()}) — as after upgrading the tagging model
	 * or vocabulary, or after descriptive tagging was first enabled over a library
	 * that predates it. An empty store and a {@code null} version never need
	 * re-tagging.
	 *
	 * @param tagVersion the current tag version, or {@code null} if there is none
	 * @return {@code true} if the stored records are re-tagged for {@code tagVersion}
	 */
	default boolean needsTagReanalysis(String tagVersion) {
		return tagVersion != null && size() > 0 && !tagVersion.equals(getValidatedTagVersion());
	}

	/**
	 * Record the feature model the store's contents have been fully validated
	 * against, so a later reopen can skip the per-record completeness scan when
	 * the model is unchanged. Callers record this once a refresh has finished
	 * recomputing every record that lacked the model's features.
	 *
	 * <p>The marker vouches for every stored record, so an implementation that
	 * persists it must keep it fail-closed:</p>
	 * <ul>
	 *   <li>every {@code put} clears the marker before the record is written, so
	 *       no write — an interrupted refresh's first pass, a migration, or any
	 *       other caller — can leave a marker vouching for a record it never saw;</li>
	 *   <li>{@code complete} is tested against {@link #allIdentifiers()}, and the
	 *       marker written, atomically with respect to {@code put}, so a record
	 *       stored between the test and the write cannot be vouched for;</li>
	 *   <li>pending records are flushed before the marker is written;</li>
	 *   <li>if the marker cannot be cleared, the implementation throws rather
	 *       than leaving a stale marker trusted.</li>
	 * </ul>
	 *
	 * <p>A {@code null} model, or a {@code complete} test that fails, clears the
	 * marker. Failing to <em>write</em> the marker costs only a rescan on the next
	 * launch, so that failure is not thrown. Implementations that do not persist
	 * the marker ignore this; the default does nothing.</p>
	 *
	 * @param modelIdentifier the validated feature model, or {@code null} to clear
	 * @param complete        whether the given stored identifiers are all complete
	 *                        for {@code modelIdentifier}
	 */
	default void setValidatedModel(String modelIdentifier, Predicate<Set<String>> complete) {
	}

	/**
	 * Record the feature model and descriptive-tag version the store's contents have
	 * been fully validated against, so a later reopen can skip the per-record scan
	 * when both are unchanged. This is the tag-aware form of
	 * {@link #setValidatedModel(String, Predicate)}: callers that drive descriptive
	 * tagging record the tag version alongside the feature model, so that a tag
	 * version change (not only a feature model change) is detected on the next launch.
	 *
	 * <p>The same fail-closed guarantees as {@link #setValidatedModel(String, Predicate)}
	 * apply. A {@code null} tag version records no tag marker (and clears any previously
	 * recorded one), so a library with no tag provider behaves exactly as before. The
	 * default implementation ignores the tag version and delegates to
	 * {@link #setValidatedModel(String, Predicate)}, so implementations that do not
	 * persist a tag marker keep working unchanged.</p>
	 *
	 * @param modelIdentifier the validated feature model, or {@code null} to clear
	 * @param tagVersion      the validated tag version, or {@code null} if none
	 * @param complete        whether the given stored identifiers are all complete
	 *                        for {@code modelIdentifier} and {@code tagVersion}
	 */
	default void setValidatedModel(String modelIdentifier, String tagVersion,
								   Predicate<Set<String>> complete) {
		setValidatedModel(modelIdentifier, complete);
	}

	/**
	 * Record the feature model, descriptive-tag version and key/tempo estimator versions the store's
	 * contents have been fully validated against, so a later reopen can skip the per-record scan when
	 * all four are unchanged. This is the estimator-aware form of
	 * {@link #setValidatedModel(String, String, Predicate)}: a library that estimates key and tempo
	 * records the estimator versions alongside the feature model and tag version, so that bumping an
	 * estimator (not only a feature model or tag version) re-opens the completeness scan on the next
	 * launch and re-queues the affected records.
	 *
	 * <p>The same fail-closed guarantees as {@link #setValidatedModel(String, Predicate)} apply. A
	 * {@code null} estimator version records no marker for that estimator, so a library with no
	 * estimator behaves exactly as before. The default implementation drops the estimator versions and
	 * delegates to {@link #setValidatedModel(String, String, Predicate)}, so a store that persists no
	 * estimator marker keeps working — it simply rescans once whenever an estimator version changes.</p>
	 *
	 * @param modelIdentifier the validated feature model, or {@code null} to clear
	 * @param tagVersion      the validated tag version, or {@code null} if none
	 * @param keyVersion      the validated key-estimator version, or {@code null} if none
	 * @param tempoVersion    the validated tempo-estimator version, or {@code null} if none
	 * @param complete        whether the given stored identifiers are all complete for the combination
	 */
	default void setValidatedModel(String modelIdentifier, String tagVersion, String keyVersion,
								   String tempoVersion, Predicate<Set<String>> complete) {
		setValidatedModel(modelIdentifier, tagVersion, complete);
	}

	/**
	 * Return the prototype index persisted alongside the records, or {@code null}
	 * if none has been stored. A store-backed library restores its prototype index
	 * from this when it is opened, so the index survives a relaunch rather than
	 * being recomputed from scratch. Implementations that do not persist an index
	 * return {@code null}; the default does so.
	 *
	 * @return the persisted prototype index, or {@code null}
	 */
	default PrototypeIndexData getPrototypeIndex() {
		return null;
	}

	/**
	 * Record the prototype index to persist alongside the records. The index is
	 * made durable on the next {@link #flush()} (or {@link #close()}), so setting
	 * it on a library backed by this store is enough for it to survive a relaunch.
	 * Passing {@code null} clears any stored index. Implementations that do not
	 * persist an index ignore this; the default does nothing.
	 *
	 * @param index the prototype index to persist, or {@code null} to clear it
	 */
	default void setPrototypeIndex(PrototypeIndexData index) {
	}

	/**
	 * Returns whether this store keeps pending origins (see
	 * {@link #putPendingOrigin(String, SampleOrigin)}) across closing and reopening it. When
	 * a store does not, a library backed by it still applies a pending origin if the record
	 * is created in the same session, but loses the origin if the session ends first. The
	 * default is {@code false}.
	 *
	 * @return {@code true} if pending origins survive closing and reopening the store
	 */
	default boolean persistsPendingOrigins() {
		return false;
	}

	/**
	 * Durably records an origin for content that has no record yet, so it can be applied
	 * when the record is first created, even after a relaunch. An implementation that
	 * reports {@link #persistsPendingOrigins()} must have the origin on disk when this
	 * returns. Recording an origin equal to one already pending for the identifier adds
	 * nothing. The default does nothing.
	 *
	 * @param identifier the content identifier the origin belongs to
	 * @param origin     the origin to keep until the record exists
	 */
	default void putPendingOrigin(String identifier, SampleOrigin origin) {
	}

	/**
	 * Forgets every pending origin of the given content identifier, typically once they
	 * have been written into its record. The default does nothing.
	 *
	 * @param identifier the content identifier
	 */
	default void removePendingOrigins(String identifier) {
	}

	/**
	 * Returns every pending origin this store holds, by content identifier, in the order
	 * each was recorded. The default holds none.
	 *
	 * @return the pending origins, by content identifier; never {@code null}
	 */
	default Map<String, List<SampleOrigin>> pendingOrigins() {
		return Map.of();
	}

	/**
	 * Returns the pending origins this store holds for one content identifier, in the order
	 * each was recorded. The default looks the identifier up in {@link #pendingOrigins()};
	 * a store that keeps many pending origins should override it to avoid copying them all.
	 *
	 * @param identifier the content identifier
	 * @return its pending origins; empty, never {@code null}, when it has none
	 */
	default List<SampleOrigin> pendingOrigins(String identifier) {
		return pendingOrigins().getOrDefault(identifier, List.of());
	}

	/**
	 * Flush pending data to disk without closing the store.
	 */
	void flush();

	/**
	 * Close the store, flushing any pending data and releasing resources.
	 */
	@Override
	void close();

	/**
	 * One item found by a search and its similarity to the query: a result of a nearest
	 * neighbor search, or a scored item in the order
	 * {@link org.almostrealism.audio.similarity.SimilaritySearch#mostSimilarFirst} puts it.
	 *
	 * @param identifier the content identifier of the neighbor
	 * @param similarity the similarity score (higher is more similar)
	 */
	record NeighborResult(String identifier, double similarity) {}
}
