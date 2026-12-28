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

package org.almostrealism.studio.persistence.test;

import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.data.WaveFeatures;
import org.almostrealism.audio.data.WaveDetailsStore;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.studio.persistence.ProtobufWaveDetailsStore;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Unit tests for {@link ProtobufWaveDetailsStore}, focused on how the
 * nearest-neighbor index tracks the declared embedding model.
 *
 * @see ProtobufWaveDetailsStore
 */
public class ProtobufWaveDetailsStoreTest extends TestSuiteBase {

	/**
	 * Builds a {@link WaveDetails} carrying features for a single model, with the
	 * active model set so {@link WaveDetails#meanPooledEmbedding()} resolves them.
	 * The feature data is two frames of three bins, so the mean-pooled embedding
	 * is three-dimensional.
	 *
	 * @param id    the record identifier
	 * @param model the model the features belong to
	 * @param scale a per-record multiplier distinguishing one record's features
	 * @return the populated details
	 */
	private WaveDetails detailsFor(String id, String model, double scale) {
		WaveDetails details = new WaveDetails(id, 44100);
		details.setFreqData(new PackedCollection(1));
		details.putFeatures(new WaveFeatures(model, 44100.0, 1, 3, 2,
				new PackedCollection(2, 3).fill(
						scale, scale + 1, scale + 2,
						scale + 3, scale + 4, scale + 5)));
		details.setActiveModelIdentifier(model);
		return details;
	}

	/**
	 * Stores a record with the given details and the embedding pooled from its
	 * active model's features, declaring that model to the store first.
	 *
	 * @param store   the store to put into
	 * @param details the record details
	 */
	private void putWithEmbedding(WaveDetailsStore store, WaveDetails details) {
		store.put(details.getIdentifier(), details, details.meanPooledEmbedding());
	}

	/**
	 * A model change discards the index, and declaring a model rebuilds it from
	 * exactly the stored records that already hold that model's features — the
	 * records that would otherwise never re-enter the index because nothing
	 * queues them for recomputation. Records for other models stay out.
	 */
	@Test(timeout = 60000)
	public void modelChangeRebuildsIndexFromStoredFeatures() throws IOException {
		Path tempDir = Files.createTempDirectory("protobuf-wave-store-test");
		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(tempDir.toFile());

		try {
			putWithEmbedding(store, detailsFor("a", "m1", 1.0));
			putWithEmbedding(store, detailsFor("b", "m1", 2.0));
			Assert.assertEquals("both m1 records indexed", 2, store.indexedEmbeddingCount());

			// Stored without an embedding: present as a record, absent from the index.
			store.put("c", detailsFor("c", "m2", 3.0));
			Assert.assertEquals("record stored without an embedding is not indexed",
					2, store.indexedEmbeddingCount());

			// Switching to m2 discards the m1 index and rebuilds it from the only
			// record holding m2 features.
			store.setEmbeddingModel("m2");
			Assert.assertEquals("m2 index rebuilt from the one m2 record",
					1, store.indexedEmbeddingCount());
			Assert.assertTrue("the m2 record is indexed", store.hasEmbedding("c"));
			Assert.assertFalse("m1 records stay out of the m2 index", store.hasEmbedding("a"));
			Assert.assertEquals("records are retained", 3, store.size());

			// Switching back rebuilds from the m1 records, even though neither was
			// recomputed — they were complete for m1 the whole time.
			store.setEmbeddingModel("m1");
			Assert.assertEquals("m1 index rebuilt from stored m1 features",
					2, store.indexedEmbeddingCount());
			Assert.assertTrue("rebuilt m1 index holds an m1 record", store.hasEmbedding("a"));
			Assert.assertTrue("rebuilt m1 index holds an m1 record", store.hasEmbedding("b"));
			Assert.assertFalse("the m2 record stays out of the m1 index", store.hasEmbedding("c"));
		} finally {
			store.close();
		}
	}

	/**
	 * Declaring a model for the first time on a store whose records are already
	 * complete for it must index those records, rather than leaving an empty
	 * index because nothing will be recomputed.
	 */
	@Test(timeout = 60000)
	public void firstDeclarationIndexesAlreadyCompleteRecords() throws IOException {
		Path tempDir = Files.createTempDirectory("protobuf-wave-store-first");
		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(tempDir.toFile());

		try {
			// Persist records without ever indexing them (no embedding supplied).
			store.put("a", detailsFor("a", "m1", 1.0));
			store.put("b", detailsFor("b", "m1", 2.0));
			Assert.assertEquals("nothing indexed yet", 0, store.indexedEmbeddingCount());

			store.setEmbeddingModel("m1");
			Assert.assertEquals("first declaration backfills complete records",
					2, store.indexedEmbeddingCount());
		} finally {
			store.close();
		}
	}

	/**
	 * The model marker is persisted the moment it is declared, while the index is
	 * only written on flush or close, so a run interrupted after the marker is
	 * written reopens with the model recorded but no index loaded. Re-declaring
	 * that same model must rebuild the index from the stored records rather than
	 * leaving it empty, since nothing else would ever repopulate it.
	 */
	@Test(timeout = 60000)
	public void sameModelRebuildsIndexWhenIndexMissing() throws IOException {
		Path tempDir = Files.createTempDirectory("protobuf-wave-store-missing");
		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(tempDir.toFile());

		try {
			putWithEmbedding(store, detailsFor("a", "m1", 1.0));
			putWithEmbedding(store, detailsFor("b", "m1", 2.0));
			Assert.assertEquals("both m1 records indexed", 2, store.indexedEmbeddingCount());
		} finally {
			store.close();
		}

		// Simulate an interrupted flush: the model marker survives, the index does not.
		Assert.assertTrue("index file removed", new File(tempDir.toFile(), "hnsw.bin").delete());

		ProtobufWaveDetailsStore reopened = new ProtobufWaveDetailsStore(tempDir.toFile());
		try {
			Assert.assertEquals("index did not load", 0, reopened.indexedEmbeddingCount());

			reopened.setEmbeddingModel("m1");
			Assert.assertEquals("same model rebuilds the index from stored features",
					2, reopened.indexedEmbeddingCount());
			Assert.assertTrue("rebuilt index holds an m1 record", reopened.hasEmbedding("a"));
			Assert.assertTrue("rebuilt index holds an m1 record", reopened.hasEmbedding("b"));
		} finally {
			reopened.close();
		}
	}

	/**
	 * An automatic batch flush makes records durable without saving the
	 * nearest-neighbor index. When the process ends before the next full save,
	 * the reopened store holds those records complete for the model, but the
	 * index on disk predates them and nothing re-puts them. Declaring the model
	 * on the reopened store must index them alongside the records the saved
	 * index already held.
	 *
	 * @throws IOException if the store directory cannot be created
	 */
	@Test(timeout = 60000)
	public void autoFlushedRecordsAreIndexedAfterReopen() throws IOException {
		Path tempDir = Files.createTempDirectory("protobuf-wave-store-autoflush");

		// A one-byte batch target makes every put flush its batch automatically; the
		// memory budget is kept small to match, since the batch cache is sized to
		// maxMemoryBytes / targetBatchSize.
		ProtobufWaveDetailsStore interrupted = new ProtobufWaveDetailsStore(tempDir.toFile(),
				4096, 1);
		ProtobufWaveDetailsStore reopened = null;

		try {
			putWithEmbedding(interrupted, detailsFor("a", "m1", 1.0));
			interrupted.flush();

			putWithEmbedding(interrupted, detailsFor("b", "m1", 2.0));
			putWithEmbedding(interrupted, detailsFor("c", "m1", 3.0));
			interrupted.put("d", detailsFor("d", "m2", 4.0));

			// The process ends here: no flush or close follows the automatic flushes.
			reopened = new ProtobufWaveDetailsStore(tempDir.toFile());
			Assert.assertEquals("automatically flushed records are durable", 4, reopened.size());
			Assert.assertEquals("the saved index predates them", 1, reopened.indexedEmbeddingCount());

			reopened.setEmbeddingModel("m1");
			Assert.assertEquals("every record complete for the model is indexed",
					3, reopened.indexedEmbeddingCount());
			Assert.assertTrue(reopened.hasEmbedding("b"));
			Assert.assertTrue(reopened.hasEmbedding("c"));
			Assert.assertFalse("a record without the model's features stays out", reopened.hasEmbedding("d"));
		} finally {
			if (reopened != null) reopened.close();
			interrupted.close();
		}
	}

	/**
	 * {@link ProtobufWaveDetailsStore#insertEmbedding(String, PackedCollection)} adds
	 * the vector to the nearest-neighbor index for a record that was stored without
	 * one, so the record becomes indexed and searchable. The insert runs under the
	 * same write lock as record writes and model declarations.
	 *
	 * @throws IOException if the store directory cannot be created
	 */
	@Test(timeout = 60000)
	public void insertEmbeddingIndexesAStoredRecord() throws IOException {
		Path tempDir = Files.createTempDirectory("protobuf-wave-store-insert");
		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(tempDir.toFile());

		try {
			store.setEmbeddingModel("m1");

			WaveDetails details = detailsFor("a", "m1", 1.0);
			store.put("a", details);
			Assert.assertFalse("a record stored without an embedding is not indexed",
					store.hasEmbedding("a"));
			Assert.assertEquals(0, store.indexedEmbeddingCount());

			store.insertEmbedding("a", details.meanPooledEmbedding());
			Assert.assertTrue("insertEmbedding indexes the record", store.hasEmbedding("a"));
			Assert.assertEquals(1, store.indexedEmbeddingCount());

			List<WaveDetailsStore.NeighborResult> neighbors =
					store.searchNeighbors(details.meanPooledEmbedding(), 1);
			Assert.assertEquals("the inserted vector is searchable", 1, neighbors.size());
			Assert.assertEquals("a", neighbors.get(0).identifier());
		} finally {
			store.close();
		}
	}

	/**
	 * {@link WaveDetailsStore#putWithEmbedding(String, WaveDetails, String)} releases
	 * the embedding it pooled once the store has indexed it, and the index keeps its
	 * own copy: the record stays searchable after the temporary is gone. A record
	 * without features for the model is stored without an embedding, so nothing is
	 * pooled, indexed or released.
	 *
	 * @throws IOException if the store directory cannot be created
	 */
	@Test(timeout = 60000)
	public void putWithEmbeddingReleasesThePooledEmbedding() throws IOException {
		Path tempDir = Files.createTempDirectory("protobuf-wave-store-pooled");
		List<PackedCollection> handed = new ArrayList<>();
		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(tempDir.toFile()) {
			@Override
			public void put(String identifier, WaveDetails details, PackedCollection embeddingVector) {
				Assert.assertFalse("the embedding is live while the store indexes it",
						embeddingVector.isDestroyed());
				handed.add(embeddingVector);
				super.put(identifier, details, embeddingVector);
			}
		};

		try {
			WaveDetails details = detailsFor("a", "m1", 1.0);
			store.putWithEmbedding("a", details, "m1");

			Assert.assertEquals("one embedding handed to the store", 1, handed.size());
			Assert.assertTrue("the pooled embedding is released after the write",
					handed.get(0).isDestroyed());
			Assert.assertTrue("the record is indexed", store.hasEmbedding("a"));

			List<WaveDetailsStore.NeighborResult> neighbors =
					store.searchNeighbors(details.meanPooledEmbedding(), 1);
			Assert.assertEquals("the index kept its own copy of the vector", 1, neighbors.size());
			Assert.assertEquals("a", neighbors.get(0).identifier());

			store.putWithEmbedding("b", detailsFor("b", "m1", 2.0), "m2");
			Assert.assertEquals("a record without the model's features is not given an embedding",
					1, handed.size());
			Assert.assertTrue("the record is still stored", store.containsKey("b"));
			Assert.assertFalse("and is not indexed", store.hasEmbedding("b"));
		} finally {
			store.close();
		}
	}

	/**
	 * {@link WaveDetailsStore#needsReanalysis(String)}: a store is re-analysed for
	 * the current model when it holds items that were not last validated against
	 * that model — a store from the previous release (no validated model) or one
	 * validated against another model — and not when it is empty (a first
	 * install), when there is no model, or when it is already validated for the
	 * model (a normal relaunch).
	 *
	 * @throws IOException if the store directory cannot be created
	 */
	@Test(timeout = 60000)
	public void needsReanalysisFollowsTheValidatedModel() throws IOException {
		Path tempDir = Files.createTempDirectory("protobuf-wave-store-reanalysis");
		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(tempDir.toFile());

		try {
			Assert.assertFalse("an empty store is a first install", store.needsReanalysis("sa3"));

			store.put("item", new WaveDetails("item", 44100));
			Assert.assertTrue("a store never validated against the model is re-analysed",
					store.needsReanalysis("sa3"));
			Assert.assertFalse("without a feature model nothing is re-analysed",
					store.needsReanalysis(null));

			store.setValidatedModel("onnx", ids -> true);
			Assert.assertTrue("a store validated against another model is re-analysed",
					store.needsReanalysis("sa3"));

			store.setValidatedModel("sa3", ids -> true);
			Assert.assertFalse("a store validated against the model is a normal relaunch",
					store.needsReanalysis("sa3"));
		} finally {
			store.close();
		}
	}

	/**
	 * The validated-model marker records the descriptive-tag version alongside the
	 * feature model: {@link WaveDetailsStore#needsTagReanalysis(String)} follows it the
	 * way {@link WaveDetailsStore#needsReanalysis(String)} follows the model, a store
	 * written with no tag version keeps the model marker and reports no validated tag
	 * version (so a library first enabling tagging re-tags), and the recorded tag
	 * version survives a reopen of the store.
	 *
	 * @throws IOException if the store directory cannot be created
	 */
	@Test(timeout = 60000)
	public void needsTagReanalysisFollowsTheValidatedTagVersion() throws IOException {
		Path tempDir = Files.createTempDirectory("protobuf-wave-store-tag-reanalysis");
		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(tempDir.toFile());

		try {
			store.put("item", new WaveDetails("item", 44100));
			Assert.assertFalse("without a tag version nothing is re-tagged",
					store.needsTagReanalysis(null));
			Assert.assertTrue("a store never validated against the tag version is re-tagged",
					store.needsTagReanalysis("clap2v1"));

			// Validating the feature model alone leaves no tag version, so tagging a
			// library that predates it is still reported as a re-tag.
			store.setValidatedModel("sa3", ids -> true);
			Assert.assertNull("a model-only marker records no tag version", store.getValidatedTagVersion());
			Assert.assertTrue(store.needsTagReanalysis("clap2v1"));

			store.setValidatedModel("sa3", "clap2v1", ids -> true);
			Assert.assertEquals("clap2v1", store.getValidatedTagVersion());
			Assert.assertFalse("a store validated against the tag version is a normal relaunch",
					store.needsTagReanalysis("clap2v1"));
			Assert.assertTrue("a changed vocabulary version is re-tagged",
					store.needsTagReanalysis("clap2v2"));
			Assert.assertEquals("the feature model marker is unaffected", "sa3", store.getValidatedModel());
		} finally {
			store.close();
		}

		ProtobufWaveDetailsStore reopened = new ProtobufWaveDetailsStore(tempDir.toFile());
		try {
			Assert.assertEquals("the tag version survives a reopen", "clap2v1",
					reopened.getValidatedTagVersion());
			Assert.assertFalse(reopened.needsTagReanalysis("clap2v1"));
		} finally {
			reopened.close();
		}
	}

	/**
	 * The key- and tempo-estimator versions a library validates against are recorded in the marker
	 * beside the feature model and tag version, read back together by
	 * {@link org.almostrealism.audio.data.WaveDetailsStore#getValidatedAnalysisVersions()}, and
	 * survive a reopen. A marker written without them (the model/tag form) reports no estimator
	 * versions, so a library first configuring an estimator re-queues its records once.
	 *
	 * @throws IOException if the store directory cannot be created
	 */
	@Test(timeout = 60000)
	public void estimatorVersionsSurviveTheMarkerAndReopen() throws IOException {
		Path tempDir = Files.createTempDirectory("protobuf-wave-store-estimator-versions");
		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(tempDir.toFile());

		try {
			store.put("item", new WaveDetails("item", 44100));

			// The model/tag form records no estimator versions, so they read back as null.
			store.setValidatedModel("sa3", "clap2v1", ids -> true);
			String[] withoutEstimators = store.getValidatedAnalysisVersions();
			Assert.assertEquals("sa3", withoutEstimators[0]);
			Assert.assertEquals("clap2v1", withoutEstimators[1]);
			Assert.assertNull("no key estimator version is recorded", withoutEstimators[2]);
			Assert.assertNull("no tempo estimator version is recorded", withoutEstimators[3]);

			store.setValidatedModel("sa3", "clap2v1", "key1", "tempo1", ids -> true);
			String[] withEstimators = store.getValidatedAnalysisVersions();
			Assert.assertEquals("sa3", withEstimators[0]);
			Assert.assertEquals("clap2v1", withEstimators[1]);
			Assert.assertEquals("key1", withEstimators[2]);
			Assert.assertEquals("tempo1", withEstimators[3]);
			Assert.assertEquals("the feature model marker is unaffected", "sa3", store.getValidatedModel());
			Assert.assertEquals("the tag version marker is unaffected", "clap2v1",
					store.getValidatedTagVersion());
		} finally {
			store.close();
		}

		ProtobufWaveDetailsStore reopened = new ProtobufWaveDetailsStore(tempDir.toFile());
		try {
			String[] versions = reopened.getValidatedAnalysisVersions();
			Assert.assertEquals("the key estimator version survives a reopen", "key1", versions[2]);
			Assert.assertEquals("the tempo estimator version survives a reopen", "tempo1", versions[3]);
		} finally {
			reopened.close();
		}
	}

	/**
	 * A library validated on estimator versions alone (no feature model and no tag version) still
	 * records them, so a store whose only analysis kind is key/tempo estimation skips its scan on a
	 * same-version relaunch rather than being cleared because the model and tag are absent.
	 *
	 * @throws IOException if the store directory cannot be created
	 */
	@Test(timeout = 60000)
	public void anEstimatorOnlyValidationPersistsTheEstimatorVersions() throws IOException {
		Path tempDir = Files.createTempDirectory("protobuf-wave-store-estimator-only");
		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(tempDir.toFile());

		try {
			store.put("item", new WaveDetails("item", 44100));
			store.setValidatedModel(null, null, "key1", "tempo1", ids -> true);

			String[] versions = store.getValidatedAnalysisVersions();
			Assert.assertNull("no feature model is recorded", versions[0]);
			Assert.assertNull("no tag version is recorded", versions[1]);
			Assert.assertEquals("key1", versions[2]);
			Assert.assertEquals("tempo1", versions[3]);
		} finally {
			store.close();
		}

		ProtobufWaveDetailsStore reopened = new ProtobufWaveDetailsStore(tempDir.toFile());
		try {
			String[] versions = reopened.getValidatedAnalysisVersions();
			Assert.assertEquals("key1", versions[2]);
			Assert.assertEquals("tempo1", versions[3]);
		} finally {
			reopened.close();
		}
	}

	/**
	 * A library configured with only a tag provider (no feature model) validates on the
	 * tag version alone: the marker records an empty feature model and the tag version,
	 * so the tag version is persisted rather than dropped because the model is absent, and
	 * a same-version relaunch skips re-tagging. This is the tag-only counterpart of
	 * {@link #needsTagReanalysisFollowsTheValidatedTagVersion()}, where a feature model is
	 * also present.
	 *
	 * @throws IOException if the store directory cannot be created
	 */
	@Test(timeout = 60000)
	public void aTagOnlyValidationPersistsTheTagVersion() throws IOException {
		Path tempDir = Files.createTempDirectory("protobuf-wave-store-tag-only");
		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(tempDir.toFile());

		try {
			store.put("item", new WaveDetails("item", 44100));

			// No feature model, only a tag version: the marker must still vouch for the
			// tag version rather than being cleared because the model is null.
			store.setValidatedModel(null, "clap2v1", ids -> true);
			Assert.assertEquals("clap2v1", store.getValidatedTagVersion());
			Assert.assertNull("no feature model is recorded", store.getValidatedModel());
			Assert.assertFalse("a store validated against the tag version is a normal relaunch",
					store.needsTagReanalysis("clap2v1"));
			Assert.assertFalse("a null feature model never needs re-analysis",
					store.needsReanalysis(null));
			Assert.assertTrue("a changed tag version is still re-tagged",
					store.needsTagReanalysis("clap2v2"));
		} finally {
			store.close();
		}

		ProtobufWaveDetailsStore reopened = new ProtobufWaveDetailsStore(tempDir.toFile());
		try {
			Assert.assertEquals("the tag version survives a reopen with no model", "clap2v1",
					reopened.getValidatedTagVersion());
			Assert.assertNull("no feature model survives either", reopened.getValidatedModel());
			Assert.assertFalse(reopened.needsTagReanalysis("clap2v1"));
		} finally {
			reopened.close();
		}
	}

	/**
	 * {@link WaveDetailsStore#getValidatedModelAndTagVersion()} returns the feature model
	 * and tag version together as one {@code [model, tagVersion]} pair read from a single
	 * marker snapshot, agreeing with the individual getters for the model-and-tag, tag-only
	 * and nothing-validated cases.
	 *
	 * @throws IOException if the store directory cannot be created
	 */
	@Test(timeout = 60000)
	public void getValidatedModelAndTagVersionReadsBothFromOneSnapshot() throws IOException {
		Path tempDir = Files.createTempDirectory("protobuf-wave-store-pair");
		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(tempDir.toFile());

		try {
			store.put("item", new WaveDetails("item", 44100));

			String[] none = store.getValidatedModelAndTagVersion();
			Assert.assertNull("no model before validation", none[0]);
			Assert.assertNull("no tag version before validation", none[1]);

			store.setValidatedModel("sa3", "clap2v1", ids -> true);
			String[] both = store.getValidatedModelAndTagVersion();
			Assert.assertEquals("sa3", both[0]);
			Assert.assertEquals("clap2v1", both[1]);

			store.setValidatedModel(null, "clap2v2", ids -> true);
			String[] tagOnly = store.getValidatedModelAndTagVersion();
			Assert.assertNull("no feature model in the tag-only case", tagOnly[0]);
			Assert.assertEquals("clap2v2", tagOnly[1]);
		} finally {
			store.close();
		}
	}

	/**
	 * The recorded tag version round-trips byte for byte, even when its serialized form
	 * begins or ends with the {@code U+001F} field separator — the forms produced by a
	 * {@link org.almostrealism.audio.data.TagModelVersion} with an empty tagging-model
	 * identifier (separator then vocabulary) or an empty vocabulary version (tagging model
	 * then separator). A reader that trimmed the payload would strip that leading or trailing
	 * separator, so the marker would never equal the provider's current version and the
	 * library would re-tag on every launch; the version must therefore be preserved exactly
	 * on read and across a reopen.
	 *
	 * @throws IOException if the store directory cannot be created
	 */
	@Test(timeout = 60000)
	public void aTagVersionWithABoundarySeparatorRoundTripsExactly() throws IOException {
		String field = "\u001f";
		String emptyModel = field + "v1";
		String emptyVocabulary = "tagger" + field;

		Path tempDir = Files.createTempDirectory("protobuf-wave-store-tag-boundary");
		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(tempDir.toFile());

		try {
			store.put("item", new WaveDetails("item", 44100));

			store.setValidatedModel("sa3", emptyModel, ids -> true);
			Assert.assertEquals("a leading separator survives the read", emptyModel,
					store.getValidatedTagVersion());
			Assert.assertFalse("the recorded version matches itself exactly",
					store.needsTagReanalysis(emptyModel));

			store.setValidatedModel("sa3", emptyVocabulary, ids -> true);
			Assert.assertEquals("a trailing separator survives the read", emptyVocabulary,
					store.getValidatedTagVersion());
			Assert.assertFalse("the recorded version matches itself exactly",
					store.needsTagReanalysis(emptyVocabulary));
		} finally {
			store.close();
		}

		ProtobufWaveDetailsStore reopened = new ProtobufWaveDetailsStore(tempDir.toFile());
		try {
			Assert.assertEquals("a trailing separator survives a reopen", emptyVocabulary,
					reopened.getValidatedTagVersion());
			Assert.assertFalse(reopened.needsTagReanalysis(emptyVocabulary));
		} finally {
			reopened.close();
		}
	}

	/**
	 * A tag version carrying a line break is rejected at the store's write boundary rather
	 * than written verbatim into the line-oriented marker. The {@code AudioLibrary} path
	 * already rejects control characters before a version reaches the store, but the public
	 * {@link WaveDetailsStore#setValidatedModel(String, String, java.util.function.Predicate)}
	 * overload is reachable directly; a {@code "\n"} or {@code "\r"} in the payload would split
	 * or truncate the marker's tag line and make the recorded version never equal the current
	 * one, re-analysing on every reopen. The field separators the serialized key uses remain
	 * valid, so only line breaks are refused.
	 *
	 * @throws IOException if the store directory cannot be created
	 */
	@Test(timeout = 60000)
	public void aTagVersionWithALineBreakIsRejected() throws IOException {
		Path tempDir = Files.createTempDirectory("protobuf-wave-store-tag-linebreak");
		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(tempDir.toFile());

		try {
			store.put("item", new WaveDetails("item", 44100));

			try {
				store.setValidatedModel("sa3", "clap\nv1", ids -> true);
				Assert.fail("a newline in the tag version must be rejected");
			} catch (IllegalArgumentException expected) {
				// expected
			}

			try {
				store.setValidatedModel("sa3", "clap\rv1", ids -> true);
				Assert.fail("a carriage return in the tag version must be rejected");
			} catch (IllegalArgumentException expected) {
				// expected
			}

			Assert.assertNull("a rejected write records no tag version", store.getValidatedTagVersion());

			store.setValidatedModel("sa3", "clapv1", ids -> true);
			Assert.assertEquals("a field separator in the tag version is written unchanged",
					"clapv1", store.getValidatedTagVersion());
		} finally {
			store.close();
		}
	}
}
