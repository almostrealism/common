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

package org.almostrealism.studio.discovery.test;

import org.almostrealism.audio.AudioLibrary;
import org.almostrealism.audio.data.FileWaveDataProviderNode;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.studio.discovery.PrototypeDiscovery;
import org.almostrealism.studio.persistence.ProtobufWaveDetailsStore;
import org.almostrealism.audio.similarity.PrototypeIndexData;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/**
 * Tests for the {@link PrototypeDiscovery#discoverPrototypes} static API,
 * verifying end-to-end prototype discovery with a pre-populated library.
 */
public class PrototypeDiscoveryApiTest extends TestSuiteBase {

	/** Temporary directory for test audio library. */
	private File tempDir;

	/** Audio library populated during test setup. */
	private AudioLibrary library;

	/**
	 * Sets up the test environment by creating a temporary directory
	 * and initializing an AudioLibrary.
	 *
	 * @throws IOException if temp directory creation fails
	 */
	@Before
	public void setUp() throws IOException {
		tempDir = Files.createTempDirectory("proto-discovery-api-test").toFile();
		library = new AudioLibrary(tempDir, 44100);
	}

	/**
	 * Tears down the test environment by stopping the library
	 * and deleting the temporary directory.
	 */
	@After
	public void tearDown() {
		if (library != null) {
			library.stop();
		}
		if (tempDir != null) {
			tempDir.delete();
		}
	}

	/**
	 * Verifies that {@link PrototypeDiscovery#discoverPrototypes} returns
	 * prototypes when given a library with two clusters of pre-computed
	 * similarities. Cluster A (a1, a2, a3) has high internal similarity;
	 * cluster B (b1, b2) has high internal similarity; cross-cluster
	 * similarity is low. The algorithm should detect two communities.
	 */
	@Test(timeout = 60000)
	public void discoverPrototypesReturnsCommunities()
			throws PrototypeDiscovery.PrototypeDiscoveryException {
		// Build cluster A: a1, a2, a3 with high mutual similarity
		WaveDetails a1 = createDetails("a1");
		WaveDetails a2 = createDetails("a2");
		WaveDetails a3 = createDetails("a3");
		setSimilarity(a1, a2, 0.9);
		setSimilarity(a1, a3, 0.85);
		setSimilarity(a2, a3, 0.88);

		// Build cluster B: b1, b2 with high mutual similarity
		WaveDetails b1 = createDetails("b1");
		WaveDetails b2 = createDetails("b2");
		setSimilarity(b1, b2, 0.92);

		// Cross-cluster similarity is low
		setSimilarity(a1, b1, 0.1);
		setSimilarity(a1, b2, 0.12);
		setSimilarity(a2, b1, 0.11);
		setSimilarity(a2, b2, 0.09);
		setSimilarity(a3, b1, 0.08);
		setSimilarity(a3, b2, 0.13);

		library.include(a1);
		library.include(a2);
		library.include(a3);
		library.include(b1);
		library.include(b2);

		List<PrototypeDiscovery.PrototypeResult> results =
				PrototypeDiscovery.discoverPrototypes(library, 5, null);

		Assert.assertNotNull("Results should not be null", results);
		Assert.assertTrue("Should find at least 1 community", results.size() >= 1);
		Assert.assertTrue("Should find at most 5 communities", results.size() <= 5);

		// Verify result structure
		for (PrototypeDiscovery.PrototypeResult result : results) {
			Assert.assertNotNull("Prototype identifier must not be null",
					result.identifier());
			Assert.assertTrue("Community size must be positive",
					result.communitySize() > 0);
			Assert.assertFalse("Member list must not be empty",
					result.memberIdentifiers().isEmpty());
			Assert.assertTrue("Prototype must be in its own community members",
					result.memberIdentifiers().contains(result.identifier()));
		}

		// Verify sorting: largest community first
		for (int i = 1; i < results.size(); i++) {
			Assert.assertTrue("Results should be sorted by community size descending",
					results.get(i - 1).communitySize() >= results.get(i).communitySize());
		}
	}

	/**
	 * Verifies that discoverPrototypes respects the maxPrototypes limit.
	 */
	@Test(timeout = 60000)
	public void discoverPrototypesRespectsMaxLimit()
			throws PrototypeDiscovery.PrototypeDiscoveryException {
		// Create enough entries to form multiple clusters
		List<WaveDetails> details = new ArrayList<>();
		for (int i = 0; i < 6; i++) {
			details.add(createDetails("node-" + i));
		}

		// Connect all pairs with moderate similarity (single community)
		for (int i = 0; i < details.size(); i++) {
			for (int j = i + 1; j < details.size(); j++) {
				setSimilarity(details.get(i), details.get(j), 0.5 + 0.1 * (i % 3));
			}
		}

		for (WaveDetails d : details) {
			library.include(d);
		}

		List<PrototypeDiscovery.PrototypeResult> results =
				PrototypeDiscovery.discoverPrototypes(library, 1, null);

		Assert.assertTrue("Should return at most 1 prototype",
				results.size() <= 1);
	}

	/**
	 * Verifies that discoverPrototypes throws PrototypeDiscoveryException
	 * when the library has no samples.
	 */
	@Test(timeout = 30000, expected = PrototypeDiscovery.PrototypeDiscoveryException.class)
	public void discoverPrototypesThrowsForEmptyLibrary()
			throws PrototypeDiscovery.PrototypeDiscoveryException {
		PrototypeDiscovery.discoverPrototypes(library, 5, null);
	}

	/**
	 * Verifies that discoverPrototypes invokes the status callback
	 * with progress messages.
	 */
	@Test(timeout = 60000)
	public void discoverPrototypesReportsProgress()
			throws PrototypeDiscovery.PrototypeDiscoveryException {
		WaveDetails d1 = createDetails("p1");
		WaveDetails d2 = createDetails("p2");
		setSimilarity(d1, d2, 0.7);

		library.include(d1);
		library.include(d2);

		List<String> messages = new ArrayList<>();
		List<PrototypeDiscovery.PrototypeResult> results =
				PrototypeDiscovery.discoverPrototypes(library, 5, messages::add);

		Assert.assertNotNull(results);
		Assert.assertFalse("Should have received status messages",
				messages.isEmpty());
	}

	/**
	 * Verifies that the end-to-end pipeline from discoverPrototypes through
	 * buildIndex produces a valid PrototypeIndexData.
	 */
	@Test(timeout = 60000)
	public void discoverAndBuildIndexEndToEnd()
			throws PrototypeDiscovery.PrototypeDiscoveryException {
		WaveDetails d1 = createDetails("e2e-1");
		WaveDetails d2 = createDetails("e2e-2");
		WaveDetails d3 = createDetails("e2e-3");
		setSimilarity(d1, d2, 0.8);
		setSimilarity(d1, d3, 0.75);
		setSimilarity(d2, d3, 0.82);

		library.include(d1);
		library.include(d2);
		library.include(d3);

		List<PrototypeDiscovery.PrototypeResult> results =
				PrototypeDiscovery.discoverPrototypes(library, 10, null);

		PrototypeIndexData index = PrototypeDiscovery.buildIndex(results,
				library.currentModelId(), library.getAllIdentifiers().size());

		Assert.assertNotNull("Index must not be null", index);
		Assert.assertFalse("Index should have communities",
				index.communities().isEmpty());
		Assert.assertTrue("computedAt should be recent",
				index.computedAt() > System.currentTimeMillis() - 60000);
		Assert.assertTrue("Total indexed members should be positive",
				index.totalIndexedMembers() > 0);
	}

	/**
	 * Verifies that {@link PrototypeDiscovery#discoverPrototypes} drives the sparse
	 * HNSW graph path when the library has a backing {@link ProtobufWaveDetailsStore}.
	 * The samples are added through {@link AudioLibrary#include}, which persists them
	 * without an embedding vector, so discovery must backfill the HNSW index before it
	 * can build the K-NN graph. The backfill is observable: the store reports zero
	 * indexed embeddings before discovery and one per sample afterward.
	 *
	 * @throws Exception if discovery or store setup fails
	 */
	@Test(timeout = 90000)
	public void discoverPrototypesBackfillsStoreAndBuildsSparseGraph() throws Exception {
		File storeDir = Files.createTempDirectory("proto-discovery-store").toFile();
		File rootDir = Files.createTempDirectory("proto-discovery-store-root").toFile();
		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(storeDir);
		AudioLibrary storeLibrary =
				new AudioLibrary(new FileWaveDataProviderNode(rootDir), 44100, store);

		try {
			for (int i = 0; i < 6; i++) {
				storeLibrary.include(createFeaturedDetails("store-" + i, i));
			}

			Assert.assertEquals("No embeddings should be indexed before discovery",
					0, store.indexedEmbeddingCount());

			List<String> messages = new ArrayList<>();
			List<PrototypeDiscovery.PrototypeResult> results =
					PrototypeDiscovery.discoverPrototypes(storeLibrary, 5, messages::add);

			Assert.assertNotNull("Results should not be null", results);
			Assert.assertFalse("Discovery should find at least one community", results.isEmpty());
			Assert.assertEquals("Backfill should index every sample's embedding",
					6, store.indexedEmbeddingCount());
			Assert.assertTrue("Discovery should report indexing the samples for search",
					messages.stream().anyMatch(m -> m.contains("Indexing samples")));
			Assert.assertTrue("Discovery should report building the K-NN graph",
					messages.stream().anyMatch(m -> m.contains("K-NN graph")));

			for (PrototypeDiscovery.PrototypeResult result : results) {
				Assert.assertNotNull("Prototype identifier must not be null", result.identifier());
				Assert.assertTrue("Prototype must belong to its own community",
						result.memberIdentifiers().contains(result.identifier()));
			}
		} finally {
			storeLibrary.stop();
			store.close();
			deleteRecursively(storeDir);
			deleteRecursively(rootDir);
		}
	}

	// ── Helpers ─────────────────────────────────────────────────────────

	/**
	 * Creates a {@link WaveDetails} with a two-frame, four-bin feature matrix whose
	 * values depend on {@code seed}, so each sample pools to a distinct embedding.
	 *
	 * @param identifier the content identifier
	 * @param seed       a value that shifts the feature matrix so embeddings differ
	 * @return a new WaveDetails instance carrying feature data
	 */
	private WaveDetails createFeaturedDetails(String identifier, int seed) {
		int frames = 2;
		int bins = 4;
		PackedCollection features = new PackedCollection(frames, bins);
		// TODO(review): setMem with a non-literal value fails code_policy (SETMEM_NON_LITERAL_ARGUMENT); build via PackedCollection.of(...).reshape(frames, bins)
		for (int i = 0; i < frames * bins; i++) {
			features.setMem(i, (double) ((seed + i) % 5));
		}

		WaveDetails details = new WaveDetails(identifier, 44100);
		details.setFreqData(new PackedCollection(1));
		details.setFeatureData(features);
		details.setFeatureBinCount(bins);
		details.setFeatureFrameCount(frames);
		details.setSimilarities(new HashMap<>());
		return details;
	}

	/**
	 * Recursively deletes a directory tree.
	 *
	 * @param file the file or directory to delete
	 */
	private void deleteRecursively(File file) {
		File[] children = file.listFiles();
		if (children != null) {
			for (File child : children) {
				deleteRecursively(child);
			}
		}
		file.delete();
	}

	/**
	 * Creates a {@link WaveDetails} instance with the given identifier and
	 * empty feature/similarity data.
	 *
	 * @param identifier the unique identifier for the wave details
	 * @return a new WaveDetails instance
	 */
	private WaveDetails createDetails(String identifier) {
		WaveDetails details = new WaveDetails(identifier, 44100);
		details.setFreqData(new PackedCollection(1));
		details.setFeatureData(new PackedCollection(1));
		details.setSimilarities(new HashMap<>());
		return details;
	}

	/**
	 * Sets the mutual similarity between two {@link WaveDetails} objects.
	 *
	 * @param a     the first wave details
	 * @param b     the second wave details
	 * @param value the similarity value to set bidirectionally
	 */
	private void setSimilarity(WaveDetails a, WaveDetails b, double value) {
		a.getSimilarities().put(b.getIdentifier(), value);
		b.getSimilarities().put(a.getIdentifier(), value);
	}
}
