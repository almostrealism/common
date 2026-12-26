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

package org.almostrealism.studio.discovery;

import org.almostrealism.audio.AudioLibrary;
import org.almostrealism.audio.api.Audio;
import org.almostrealism.audio.data.WaveDataProvider;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.data.WaveDetailsStore;
import org.almostrealism.studio.persistence.AudioLibraryPersistence;
import org.almostrealism.studio.persistence.LibraryDestination;
import org.almostrealism.studio.persistence.ProtobufWaveDetailsStore;
import org.almostrealism.audio.similarity.AudioSimilarityGraph;
import org.almostrealism.audio.similarity.PrototypeIndexData;
import org.almostrealism.audio.similarity.SimilarityNode;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.algorithm.GraphFeatures;
import org.almostrealism.io.Console;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.io.SystemUtils;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * Headless console application for discovering prototypical audio samples
 * from a pre-computed protobuf library file.
 *
 * <p>This tool loads pre-computed feature data from a protobuf library file
 * and finds representative samples (prototypes) using graph algorithms.
 * It does NOT perform any feature computation - all features must already
 * exist in the protobuf file.</p>
 *
 * <h2>Usage</h2>
 * <pre>
 * java -cp ... org.almostrealism.studio.discovery.PrototypeDiscovery [options]
 *
 * Options:
 *   --data PREFIX     Path prefix for protobuf library files (required)
 *                     Files are expected at PREFIX_0.bin, PREFIX_1.bin, etc.
 *   --samples DIR     Path to audio samples directory (optional but recommended)
 *                     Required to display file paths instead of just identifiers
 *   --clusters N      Number of clusters to show (default: 10)
 *   --reveal          Open files in Finder/Explorer (requires --samples)
 * </pre>
 *
 * <h2>Example</h2>
 * <pre>
 * java -cp ... org.almostrealism.studio.discovery.PrototypeDiscovery \
 *   --data ~/.almostrealism/library --samples ~/Music/Samples --clusters 5
 * </pre>
 *
 * @see AudioLibraryPersistence
 * @see AudioSimilarityGraph
 * @see GraphFeatures
 */
public class PrototypeDiscovery implements ConsoleFeatures, GraphFeatures {

	/**
	 * Toggles verbose diagnostic logging of HNSW graph construction and
	 * Louvain community size distribution. Disabled by default to keep
	 * normal-run logs quiet; re-enable for prototype-quality investigations
	 * by setting {@code AR_PROTOTYPE_DIAGNOSTICS=enabled} as either a system
	 * property or environment variable.
	 */
	private static final boolean DIAGNOSTICS_ENABLED =
			SystemUtils.isEnabled("AR_PROTOTYPE_DIAGNOSTICS").orElse(false);

	/** Default audio sample rate used when loading audio files for analysis. */
	private static final int DEFAULT_SAMPLE_RATE = 44100;

	/** Path prefix for the library protobuf batch files. */
	private final String dataPrefix;

	/** Path to the directory containing raw audio sample files, or {@code null}. */
	private final String samplesDir;

	/** Maximum number of prototype clusters to discover. */
	private final int maxClusters;

	/** When {@code true}, cluster results are revealed (logged or persisted) after discovery. */
	private final boolean reveal;

	/** The loaded audio library used as the source for prototype discovery. */
	private AudioLibrary library;

	/**
	 * Creates a prototype discovery pipeline.
	 *
	 * @param dataPrefix  path prefix for library protobuf batch files
	 * @param samplesDir  path to the audio samples directory, or {@code null}
	 * @param maxClusters maximum number of clusters to discover
	 * @param reveal      if {@code true}, discovery results are persisted and logged
	 */
	public PrototypeDiscovery(String dataPrefix, String samplesDir, int maxClusters, boolean reveal) {
		this.dataPrefix = dataPrefix;
		this.samplesDir = samplesDir;
		this.maxClusters = maxClusters;
		this.reveal = reveal;
	}

	/**
	 * Creates a prototype discovery pipeline over an already loaded library, for
	 * in-process callers of {@link #discoverPrototypes}.
	 *
	 * @param library       the audio library to analyze
	 * @param maxPrototypes maximum number of prototypes to return
	 */
	private PrototypeDiscovery(AudioLibrary library, int maxPrototypes) {
		this(null, null, maxPrototypes, false);
		this.library = library;
	}

	/** Executes the prototype discovery pipeline, clustering audio samples and revealing prototypes. */
	public void run() throws Exception {
		log("=== Prototype Discovery ===");
		log("Data prefix: " + dataPrefix);
		log("Samples dir: " + (samplesDir != null ? samplesDir : "(not specified)"));
		log("Max clusters: " + maxClusters);
		log("");

		// Initialize AudioLibrary if samples directory is provided
		if (samplesDir != null) {
			File samplesRoot = new File(samplesDir);
			if (!samplesRoot.isDirectory()) {
				warn("Samples directory does not exist: " + samplesDir);
				warn("File paths will not be resolved.");
			} else {
				log("Initializing library from samples directory...");
				library = new AudioLibrary(samplesRoot, DEFAULT_SAMPLE_RATE);
				log("  Scanning file tree...");
			}
		} else {
			log("Note: No --samples directory specified.");
			log("      Prototypes will show identifiers instead of file paths.");
			log("      Use --samples DIR to enable file path display.");
			log("");
		}

		// Load pre-computed library data from protobuf
		log("Loading library from protobuf...");
		List<WaveDetails> allDetails = new ArrayList<>();

		if (library != null) {
			// Load into the AudioLibrary so we can use find() to resolve paths
			AudioLibraryPersistence.loadLibrary(library, dataPrefix);
			library.allDetails()
					.filter(this::hasFeatures)
					.forEach(allDetails::add);
		} else {
			// No samples directory - load directly from protobuf
			LibraryDestination destination = new LibraryDestination(dataPrefix);
			List<Audio.AudioLibraryData> libraryDataList = destination.load();
			for (Audio.AudioLibraryData libraryData : libraryDataList) {
				for (Map.Entry<String, Audio.WaveDetailData> entry : libraryData.getInfoMap().entrySet()) {
					WaveDetails details = ProtobufWaveDetailsStore.decode(entry.getValue(), true);
					if (hasFeatures(details)) {
						allDetails.add(details);
					}
				}
			}
		}

		log("Loaded " + allDetails.size() + " samples with pre-computed features");

		if (allDetails.isEmpty()) {
			warn("No samples with features found in library data — make sure the protobuf file contains feature_data");
			return;
		}

		// Build similarity graph from pre-computed data
		log("");
		log("Building similarity graph from pre-computed similarities...");
		AudioSimilarityGraph graph = new AudioSimilarityGraph(allDetails);
		log("  Nodes: " + graph.countNodes());

		// Count edges
		int edgeCount = 0;
		for (int i = 0; i < graph.countNodes(); i++) {
			edgeCount += graph.neighborIndices(i).size();
		}
		edgeCount /= 2; // Undirected graph
		log("  Edges: " + edgeCount);

		if (edgeCount == 0) {
			warn("No similarity edges found in pre-computed data — will compute on the fly");
			computeMissingSimilarities(allDetails);
			graph = new AudioSimilarityGraph(allDetails);

			edgeCount = 0;
			for (int i = 0; i < graph.countNodes(); i++) {
				edgeCount += graph.neighborIndices(i).size();
			}
			edgeCount /= 2;
			log("  Edges after computation: " + edgeCount);
		}

		if (edgeCount == 0) {
			warn("Still no similarity edges — cannot proceed");
			return;
		}

		// Run community detection and find prototypes
		log("");
		log("Detecting communities (Louvain algorithm)...");
		List<PrototypeResult> prototypes = findPrototypesFromGraph(graph);
		log("  Found " + prototypes.size() + " prototype communities");

		// Display top prototypes
		log("");
		log("========================================");
		log("           DISCOVERED PROTOTYPES       ");
		log("========================================");
		log("");

		for (int i = 0; i < prototypes.size(); i++) {
			PrototypeResult p = prototypes.get(i);
			String id = p.identifier();
			String filePath = resolveFilePath(id);
			String displayName = filePath != null ? getDisplayName(filePath) : id;

			log(String.format("Cluster %d (%d samples):", i + 1, p.communitySize()));
			log(String.format("  Prototype: %s", displayName));
			if (filePath != null) {
				log(String.format("  Path: %s", filePath));
			}
			log(String.format("  Centrality: %.6f", p.centrality()));
			log(String.format("  Identifier: %s", id));
			log("");

			if (reveal && filePath != null) {
				revealInFinder(filePath);
			} else if (reveal && filePath == null) {
				warn("Cannot reveal: no file path for identifier " + id);
				warn("Use --samples DIR to enable file path resolution");
			}
		}

		log("----------------------------------------");
		log("Done.");

		// Cleanup
		if (library != null) {
			library.stop();
		}
	}

	/**
	 * Returns {@code true} if the given wave details contain non-null feature data.
	 *
	 * @param details the wave details to check
	 * @return {@code true} if feature data is present
	 */
	private boolean hasFeatures(WaveDetails details) {
		return details != null && details.getFeatureData() != null;
	}

	/**
	 * Resolves a content identifier (MD5 hash) to a file path using the AudioLibrary.
	 *
	 * @param identifier the content identifier to resolve
	 * @return the file path, or null if the library is not initialized or the identifier is not found
	 */
	private String resolveFilePath(String identifier) {
		if (library == null || identifier == null) {
			return null;
		}

		WaveDataProvider provider = library.find(identifier);
		return provider != null ? provider.getKey() : null;
	}

	/**
	 * Computes pairwise similarity scores for any pair of wave details that does not yet
	 * have a similarity entry, updating the similarity maps in place.
	 *
	 * @param allDetails the list of all wave details to process
	 */
	private void computeMissingSimilarities(List<WaveDetails> allDetails) {
		log("Computing similarities for " + allDetails.size() + " samples...");
		int count = 0;
		for (int i = 0; i < allDetails.size(); i++) {
			WaveDetails a = allDetails.get(i);
			for (int j = i + 1; j < allDetails.size(); j++) {
				WaveDetails b = allDetails.get(j);
				if (!a.getSimilarities().containsKey(b.getIdentifier())) {
					double sim = WaveDetails.differenceSimilarity(
							a.getFeatureData(), b.getFeatureData());
					a.getSimilarities().put(b.getIdentifier(), sim);
					b.getSimilarities().put(a.getIdentifier(), sim);
				}
			}
			count++;
			if (count % 50 == 0) {
				log(String.format("  Processed %d/%d samples", count, allDetails.size()));
			}
		}
	}

	/**
	 * Returns the filename component of the given path for display purposes.
	 * Returns {@code "unknown"} if the path is {@code null}.
	 *
	 * @param path the full file path
	 * @return the filename portion of the path
	 */
	private String getDisplayName(String path) {
		if (path == null) return "unknown";
		int lastSlash = path.lastIndexOf('/');
		if (lastSlash >= 0 && lastSlash < path.length() - 1) {
			return path.substring(lastSlash + 1);
		}
		return path;
	}

	/**
	 * Opens the platform's file manager and selects the given file path.
	 * Supports macOS (Finder), Windows (Explorer), and Linux (xdg-open).
	 *
	 * @param path the absolute file path to reveal
	 */
	private void revealInFinder(String path) {
		try {
			File f = new File(path);
			if (!f.exists()) {
				warn("File does not exist: " + path);
				return;
			}

			ProcessBuilder pb;
			String os = System.getProperty("os.name").toLowerCase();
			if (os.contains("mac")) {
				pb = new ProcessBuilder("open", "-R", path);
			} else if (os.contains("win")) {
				pb = new ProcessBuilder("explorer", "/select,", path);
			} else {
				// Linux - open parent directory
				File parent = f.getParentFile();
				if (parent == null) return;
				pb = new ProcessBuilder("xdg-open", parent.getAbsolutePath());
			}

			Process process = pb.start();
			process.getInputStream().close();
			process.getErrorStream().close();
		} catch (IOException e) {
			warn("Could not reveal file: " + e.getMessage());
		}
	}

	// ── Reusable API for in-process callers ──────────────────────────────

	/**
	 * Result of prototype discovery for a single community.
	 *
	 * @param identifier        content identifier (MD5) of the prototype sample
	 * @param centrality        PageRank centrality score
	 * @param communitySize     number of samples in the community
	 * @param memberIdentifiers content identifiers of all community members
	 */
	public record PrototypeResult(String identifier, double centrality,
								  int communitySize, List<String> memberIdentifiers) {}

	/** Maximum time to wait for library refresh to complete. */
	private static final int REFRESH_TIMEOUT_MINUTES = 10;

	/**
	 * Discovers up to {@code maxPrototypes} representative samples from
	 * the given library by building a similarity graph, detecting
	 * communities via Louvain, and picking the highest-centrality node
	 * in each community.
	 *
	 * <p>This method blocks until the library's most recent refresh has
	 * completed (with a timeout), then computes any missing similarity
	 * data before running the graph algorithms. Progress is reported
	 * via the optional {@code statusCallback}.</p>
	 *
	 * @param library        the audio library to analyze
	 * @param maxPrototypes  maximum number of prototypes to return
	 * @param statusCallback optional callback for progress messages (may be null)
	 * @return prototypes sorted by community size (largest first)
	 * @throws PrototypeDiscoveryException if the process fails or times out
	 */
	public static List<PrototypeResult> discoverPrototypes(AudioLibrary library,
														   int maxPrototypes,
														   Consumer<String> statusCallback)
			throws PrototypeDiscoveryException {
		return new PrototypeDiscovery(library, maxPrototypes).doDiscoverPrototypes(statusCallback);
	}

	/** Default number of nearest neighbors for HNSW-based sparse graph. */
	public static final int DEFAULT_K_NEIGHBORS = 20;

	/**
	 * Executes the full prototype discovery pipeline on this instance's library,
	 * returning at most {@link #maxClusters} prototypes.
	 *
	 * @param statusCallback optional callback for progress messages
	 * @return prototypes sorted by community size (largest first)
	 * @throws PrototypeDiscoveryException if discovery fails or times out
	 */
	private List<PrototypeResult> doDiscoverPrototypes(Consumer<String> statusCallback)
			throws PrototypeDiscoveryException {
		report(statusCallback, "Waiting for library refresh...");
		log("Waiting for library refresh to complete...");
		log("Library has " + library.getPendingJobs() + " pending jobs, "
				+ "progress=" + String.format("%.1f%%", library.getProgress() * 100));

		try {
			waitForRefresh(statusCallback);
		} catch (TimeoutException e) {
			String msg = "Library refresh did not complete within "
					+ REFRESH_TIMEOUT_MINUTES + " minutes ("
					+ library.getPendingJobs() + " jobs still pending)";
			warn("Timeout: " + msg);
			throw new PrototypeDiscoveryException(msg, e);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new PrototypeDiscoveryException("Interrupted waiting for refresh", e);
		}

		log("Library refresh complete");

		int totalDetails = library.getAllIdentifiers().size();

		if (totalDetails == 0) {
			log("No samples in library");
			throw new PrototypeDiscoveryException("No samples in library");
		}

		AudioSimilarityGraph graph;

		WaveDetailsStore store = library.getStore();
		if (store != null) {
			backfillEmbeddingsIfNeeded(store, totalDetails, statusCallback);
			report(statusCallback, "Building sparse K-NN graph via HNSW...");
			log("Building sparse K-NN graph (K=" + DEFAULT_K_NEIGHBORS
					+ ") for " + totalDetails + " samples...");
			graph = buildSparseGraph(store, DEFAULT_K_NEIGHBORS, statusCallback);
		} else {
			log("Computing pairwise similarities for "
					+ totalDetails + " samples...");
			report(statusCallback, "Computing similarities...");
			CompletableFuture<Void> similarityFuture =
					library.submitSimilarityJobs(statusCallback);
			similarityFuture.join();

			report(statusCallback, "Building similarity graph...");
			log("Building similarity graph...");
			graph = library.toSimilarityGraph();
		}

		int nodeCount = graph.countNodes();
		if (nodeCount == 0) {
			log("No samples with similarity data");
			throw new PrototypeDiscoveryException(
					"Similarity graph is empty (no samples with feature data)");
		}

		log("Graph has " + nodeCount + " nodes");

		report(statusCallback, "Detecting communities...");
		log("Running Louvain community detection...");

		List<PrototypeResult> prototypes = findPrototypesFromGraph(graph);
		log("Returning " + prototypes.size() + " prototypes");
		return prototypes;
	}

	/**
	 * Threshold below which the HNSW index is considered under-populated
	 * relative to the library size and a backfill pass is triggered.
	 * Expressed as a fraction of the library size.
	 */
	private static final double HNSW_BACKFILL_TRIGGER_RATIO = 0.9;

	/**
	 * Inserts HNSW vector entries for any sample whose record has feature
	 * data but is missing from the index. This recovers from the historical
	 * code paths that wrote records to the disk store via the no-vector
	 * {@code put} (e.g. {@link AudioLibrary#include(WaveDetails)} or the
	 * legacy migration path with un-featured records), which left the
	 * vector index empty even though feature data was later computed.
	 *
	 * <p>This runs on the same background thread that drives the rest of
	 * {@code doDiscoverPrototypes} (the Prototypes tab's executor) and
	 * reports progress through {@code statusCallback}. It only touches
	 * the HNSW index, not the on-disk record bytes, so it is cheap per
	 * record. It is also a no-op once the index is populated, so the
	 * cost is amortized to the first Prototypes click after the gap is
	 * introduced.</p>
	 *
	 * @param store          the backing store (must have HNSW capability)
	 * @param totalDetails   the number of complete library identifiers
	 * @param statusCallback optional progress callback
	 */
	private void backfillEmbeddingsIfNeeded(WaveDetailsStore store,
											 int totalDetails,
											 Consumer<String> statusCallback) {
		int indexed = store.indexedEmbeddingCount();
		if (indexed >= (int) (totalDetails * HNSW_BACKFILL_TRIGGER_RATIO)) {
			return;
		}

		log("Index (HNSW) has " + indexed + " entries for "
				+ totalDetails + " samples; backfilling missing vectors...");
		report(statusCallback, "Indexing samples for similarity search...");

		// Streamed one detail at a time, releasing each item's heavy feature and
		// frequency data once its embedding is indexed, so the whole library is
		// never resident at once.
		int inserted = 0;
		int skippedNoEmbedding = 0;
		int skippedAlreadyIndexed = 0;
		int processed = 0;

		Iterator<WaveDetails> details = library.allDetails().iterator();
		while (details.hasNext()) {
			WaveDetails d = details.next();
			processed++;

			String id = d.getIdentifier();
			if (id == null) {
				d.releaseAllData();
				continue;
			}

			if (store.hasEmbedding(id)) {
				skippedAlreadyIndexed++;
				d.releaseAllData();
				continue;
			}

			PackedCollection embedding = d.meanPooledEmbedding(library.currentModelId());
			if (embedding == null) {
				skippedNoEmbedding++;
				d.releaseAllData();
				continue;
			}

			store.insertEmbedding(id, embedding);
			embedding.destroy();
			inserted++;
			d.releaseAllData();

			if (processed % 100 == 0 || processed == totalDetails) {
				report(statusCallback, "Indexing samples... "
						+ processed + "/" + totalDetails);
			}
		}

		log("Index (HNSW) backfill complete: inserted=" + inserted
				+ ", already-indexed=" + skippedAlreadyIndexed
				+ ", no-features=" + skippedNoEmbedding);
	}

	/**
	 * Builds a sparse similarity graph using HNSW nearest neighbor search.
	 *
	 * <p>For each sample, its mean-pooled embedding vector is computed and
	 * used to search for the top-K most similar samples via the HNSW index
	 * in the backing store. The search results are stored as similarity
	 * scores in each {@link WaveDetails}, producing a sparse graph with
	 * O(N*K) edges instead of O(N^2).</p>
	 *
	 * <p>Details are drawn from the library one at a time rather than all at
	 * once, and each item's embedding and its heavy frequency and feature data
	 * ({@link WaveDetails#releaseAllData()}) are released as soon as its
	 * neighbors are recorded. The graph retains only the lightweight identifier
	 * and similarity map of each node, so the full library's numeric data is
	 * never resident together — this is what keeps the discovery peak bounded
	 * for large libraries.</p>
	 *
	 * @param store          the backing store with HNSW index
	 * @param k              number of nearest neighbors per sample
	 * @param statusCallback optional progress callback
	 * @return a sparse similarity graph
	 */
	private AudioSimilarityGraph buildSparseGraph(WaveDetailsStore store,
												   int k,
												   Consumer<String> statusCallback) {
		int total = library.getAllIdentifiers().size();
		int processed = 0;

		int samplesNoEmbedding = 0;
		int samplesEmptyHnswResult = 0;
		int samplesNoPositiveEdges = 0;
		long totalNeighborsStored = 0;
		long edgesPositive = 0;
		long edgesNonPositive = 0;
		double simMin = Double.POSITIVE_INFINITY;
		double simMax = Double.NEGATIVE_INFINITY;
		double simSum = 0.0;

		// One detail resident at a time; heavy data released once neighbors stored.
		List<WaveDetails> graphDetails = new ArrayList<>(total);
		Iterator<WaveDetails> it = library.allDetails().iterator();
		while (it.hasNext()) {
			WaveDetails details = it.next();
			PackedCollection embedding = details.meanPooledEmbedding(library.currentModelId());
			if (embedding == null) {
				if (DIAGNOSTICS_ENABLED) samplesNoEmbedding++;
				details.releaseAllData();
				graphDetails.add(details);
				continue;
			}

			List<WaveDetailsStore.NeighborResult> neighbors =
					store.searchNeighbors(embedding, k);
			embedding.destroy();

			details.getSimilarities().clear();
			int neighborCount = 0;
			int positiveCount = 0;
			for (WaveDetailsStore.NeighborResult neighbor : neighbors) {
				if (!neighbor.identifier().equals(details.getIdentifier())) {
					double sim = (double) neighbor.similarity();
					details.getSimilarities().put(neighbor.identifier(), sim);
					if (DIAGNOSTICS_ENABLED) {
						neighborCount++;
						if (sim > 0) {
							positiveCount++;
							edgesPositive++;
						} else {
							edgesNonPositive++;
						}
						if (sim < simMin) simMin = sim;
						if (sim > simMax) simMax = sim;
						simSum += sim;
					}
				}
			}
			if (DIAGNOSTICS_ENABLED) {
				totalNeighborsStored += neighborCount;
				if (neighborCount == 0) samplesEmptyHnswResult++;
				if (positiveCount == 0) samplesNoPositiveEdges++;
			}

			details.releaseAllData();
			graphDetails.add(details);

			processed++;
			if (processed % 100 == 0 || processed == total) {
				String msg = "Building K-NN graph... " + processed + "/" + total;
				report(statusCallback, msg);
			}
		}

		AudioSimilarityGraph graph = new AudioSimilarityGraph(graphDetails);
		log("Sparse graph: " + graphDetails.size() + " nodes, K=" + k);

		if (DIAGNOSTICS_ENABLED) {
			long edgesSurvivingThreshold = 0;
			int isolatedNodesInGraph = 0;
			for (int i = 0; i < graph.countNodes(); i++) {
				int deg = graph.neighborIndices(i).size();
				edgesSurvivingThreshold += deg;
				if (deg == 0) isolatedNodesInGraph++;
			}

			log("Index (HNSW) diagnostics:");
			log("  store size: " + store.size());
			log("  samples skipped (no embedding/feature data): " + samplesNoEmbedding);
			log("  samples whose HNSW search returned 0 neighbors (excl. self): " + samplesEmptyHnswResult);
			log("  samples with no positive-similarity edges: " + samplesNoPositiveEdges);
			log("  total directed neighbors stored: " + totalNeighborsStored);
			log("  edges with similarity > 0: " + edgesPositive);
			log("  edges with similarity <= 0: " + edgesNonPositive);
			if (totalNeighborsStored > 0) {
				log(String.format("  similarity min=%.4f max=%.4f mean=%.4f",
						simMin, simMax, simSum / totalNeighborsStored));
			}
			log("  edges surviving graph threshold (" + graph.getThreshold()
					+ "): " + edgesSurvivingThreshold);
			log("  isolated nodes in graph: " + isolatedNodesInGraph + " / " + graph.countNodes());
		}

		return graph;
	}

	/**
	 * Builds a {@link PrototypeIndexData} from discovered prototypes, recording
	 * both the feature model and the number of samples discovery saw — the
	 * identifiers its similarity graph was built over, obtained from
	 * {@link AudioLibrary#getAllIdentifiers()} on the library discovery analysed.
	 *
	 * <p>Only the top communities are retained, so their combined membership is
	 * smaller than the sampled set; recording the sampled count lets
	 * {@link PrototypeIndexData#isStale(java.util.Set, String)} judge later
	 * additions against the samples discovery actually saw rather than against the
	 * retained members, so a freshly built index is not immediately stale.</p>
	 *
	 * <p>The sampled count is required rather than defaulted: an index built with a
	 * count of {@code 0} falls back to the retained-member count for its additions
	 * and age staleness rules, and because the retained members are always fewer
	 * than the samples, such an index is reported stale and recomputed the moment it
	 * is built. The {@code 0} sentinel therefore exists only for reading an older
	 * stored index that predates the count (see
	 * {@link PrototypeIndexData#PrototypeIndexData(long, String, List)}); callers
	 * building a new index pass the real sampled count, typically
	 * {@link AudioLibrary#getAllIdentifiers()} size on the analysed library.</p>
	 *
	 * @param prototypes             the discovered prototypes
	 * @param modelIdentifier        the feature model the prototypes were discovered
	 *                               from, or {@code null} if none
	 * @param sampledIdentifierCount how many samples discovery saw — the identifiers
	 *                               its similarity graph was built over
	 * @return a persistable index tagged with the feature model and sampled count
	 * @throws IllegalArgumentException if {@code sampledIdentifierCount} is negative, or if
	 *         the prototypes are non-empty and the count is zero or smaller than their
	 *         combined membership (the retained members are a subset of the samples, so
	 *         such a count could only produce an index that is stale as soon as it is built)
	 */
	public static PrototypeIndexData buildIndex(List<PrototypeResult> prototypes, String modelIdentifier,
												int sampledIdentifierCount) {
		if (sampledIdentifierCount < 0) {
			throw new IllegalArgumentException(
					"sampledIdentifierCount must not be negative: " + sampledIdentifierCount);
		}

		List<PrototypeIndexData.Community> communities = prototypes.stream()
				.map(p -> new PrototypeIndexData.Community(
						p.identifier(), p.centrality(), p.memberIdentifiers()))
				.toList();
		PrototypeIndexData index = new PrototypeIndexData(System.currentTimeMillis(), modelIdentifier,
				sampledIdentifierCount, communities);

		if (!communities.isEmpty()
				&& (sampledIdentifierCount == 0 || sampledIdentifierCount < index.totalIndexedMembers())) {
			throw new IllegalArgumentException("sampledIdentifierCount " + sampledIdentifierCount
					+ " must be positive and at least the " + index.totalIndexedMembers()
					+ " retained community members");
		}

		return index;
	}

	/**
	 * Runs Louvain community detection and PageRank centrality on the given
	 * graph and returns the highest-centrality node in each community.
	 *
	 * <p>When {@code AR_PROTOTYPE_DIAGNOSTICS} is enabled, the community size
	 * distribution, the membership and cohesion of the largest communities, and
	 * the pairs of representatives where either lists the other among its
	 * nearest neighbours are logged.</p>
	 *
	 * <p>At most {@link #maxClusters} prototypes are returned; this instance's
	 * library, when present, names samples and supplies their embeddings in the
	 * diagnostic output.</p>
	 *
	 * @param graph the similarity graph to analyze
	 * @return prototypes sorted by community size (largest first)
	 */
	private List<PrototypeResult> findPrototypesFromGraph(AudioSimilarityGraph graph) {
		int[] communities = louvain(graph, 1.0);
		double[] ranks = pageRank(graph, 0.85, 50);

		List<List<Integer>> communityMembers = new ArrayList<>(getCommunityMembers(communities).values());
		communityMembers.sort(Comparator.comparingInt((List<Integer> m) -> m.size()).reversed());

		List<PrototypeResult> prototypes = new ArrayList<>();
		List<List<Integer>> keptMembers = new ArrayList<>();
		List<Integer> prototypeIndices = new ArrayList<>();
		for (List<Integer> members : communityMembers) {
			int prototypeIdx = members.stream()
					.max(Comparator.comparingDouble(i -> ranks[i]))
					.orElse(-1);

			if (prototypeIdx < 0) continue;

			SimilarityNode node = graph.nodeAt(prototypeIdx);
			if (node == null || node.getIdentifier() == null) continue;

			List<String> memberIds = members.stream()
					.map(graph::nodeAt)
					.filter(n -> n != null && n.getIdentifier() != null)
					.map(SimilarityNode::getIdentifier)
					.toList();

			prototypes.add(new PrototypeResult(
					node.getIdentifier(),
					ranks[prototypeIdx],
					memberIds.size(),
					memberIds));
			keptMembers.add(members);
			prototypeIndices.add(prototypeIdx);
		}

		if (DIAGNOSTICS_ENABLED) {
			logCommunitySizeDistribution(prototypes);
			logCommunityMembership(graph, communities, keptMembers, prototypeIndices);
			logRepresentativeSimilarity(graph,
					prototypeIndices.subList(0, Math.min(prototypeIndices.size(), maxClusters)));
		}

		int count = Math.min(prototypes.size(), maxClusters);
		return List.copyOf(prototypes.subList(0, count));
	}

	/** Number of the largest communities whose membership is logged when diagnostics are enabled. */
	private static final int DIAGNOSTIC_COMMUNITIES = 20;

	/** Number of members, per logged community, whose names and embeddings are logged. */
	private static final int DIAGNOSTIC_SAMPLE_MEMBERS = 5;

	/** Number of leading embedding components logged for each sampled member. */
	private static final int DIAGNOSTIC_EMBEDDING_COMPONENTS = 4;

	/** Similarity above which two chosen representatives are reported as a near-duplicate pair. */
	private static final double DIAGNOSTIC_DUPLICATE_SIMILARITY = 0.95;

	/**
	 * Logs, for each of the largest communities, how cohesive it is in the graph, how typical
	 * its PageRank representative is, and a sample of its members with the leading components
	 * of their embeddings. Together with {@link #logRepresentativeSimilarity} this separates a
	 * poor representative choice (low {@code repInternalDegree} relative to
	 * {@code bestInternalDegree}), a poor partition (low {@code internalFraction}, or a strong
	 * neighbouring community), and embeddings that do not separate the material (members of
	 * unrelated kinds sharing a cohesive community).
	 *
	 * @param graph            the similarity graph
	 * @param communities      the Louvain assignment, node index to community
	 * @param members          the node indices of each community, largest first
	 * @param prototypeIndices the node index of each community's representative
	 */
	private void logCommunityMembership(AudioSimilarityGraph graph, int[] communities,
										List<List<Integer>> members, List<Integer> prototypeIndices) {
		double[][] weights = communityWeights(graph, communities);
		int shown = Math.min(DIAGNOSTIC_COMMUNITIES, members.size());

		for (int c = 0; c < shown; c++) {
			List<Integer> m = members.get(c);
			int id = communities[m.get(0)];
			double total = Arrays.stream(weights[id]).sum();
			int neighbor = -1;
			for (int d = 0; d < weights.length; d++) {
				if (d != id && (neighbor < 0 || weights[id][d] > weights[id][neighbor])) neighbor = d;
			}

			int rep = prototypeIndices.get(c);
			int best = m.stream().max(Comparator.comparingDouble(
					i -> internalWeightedDegree(graph, communities, i))).orElse(rep);

			log(String.format("community=%d size=%d internalFraction=%.3f strongestNeighborFraction=%.3f "
							+ "repInternalDegree=%.4f bestInternalDegree=%.4f rep=%s best=%s",
					c, m.size(), total > 0 ? weights[id][id] / total : 0.0,
					total > 0 && neighbor >= 0 ? weights[id][neighbor] / total : 0.0,
					internalWeightedDegree(graph, communities, rep), internalWeightedDegree(graph, communities, best),
					describe(graph.nodeAt(rep).getIdentifier()),
					describe(graph.nodeAt(best).getIdentifier())));

			for (int s = 0; s < Math.min(DIAGNOSTIC_SAMPLE_MEMBERS, m.size()); s++) {
				String member = graph.nodeAt(m.get(s)).getIdentifier();
				log(String.format("community=%d member=%s embeddingHead=%s",
						c, describe(member), embeddingHead(member)));
			}
		}
	}

	/**
	 * Logs every pair of returned representatives where either one lists the other among its
	 * nearest neighbours in the similarity graph, with the larger of the two directed edge
	 * weights, and how many such pairs there are. The graph's edges are directed (each node
	 * holds its own K-NN list), and a single direction is enough to flag a pair: a
	 * representative of distinct material should not appear in another's K-NN list at all. A
	 * pair above {@link #DIAGNOSTIC_DUPLICATE_SIMILARITY} is the reported symptom of
	 * prototypes that are too similar to each other.
	 *
	 * @param graph            the similarity graph
	 * @param prototypeIndices the node index of each returned representative
	 */
	private void logRepresentativeSimilarity(AudioSimilarityGraph graph, List<Integer> prototypeIndices) {
		int linked = 0;
		int duplicates = 0;
		double max = Double.NEGATIVE_INFINITY;
		for (int a = 0; a < prototypeIndices.size(); a++) {
			for (int b = a + 1; b < prototypeIndices.size(); b++) {
				int i = prototypeIndices.get(a);
				int j = prototypeIndices.get(b);
				double s = Math.max(graph.edgeWeight(i, j), graph.edgeWeight(j, i));
				if (s <= 0) continue;

				linked++;
				max = Math.max(max, s);
				if (s > DIAGNOSTIC_DUPLICATE_SIMILARITY) duplicates++;
				log(String.format("representatives %d and %d are neighbors similarity=%.4f %s ~ %s",
						a, b, s, describe(graph.nodeAt(i).getIdentifier()),
						describe(graph.nodeAt(j).getIdentifier())));
			}
		}

		log(String.format("representatives=%d neighborPairs=%d pairsAbove%.2f=%d maxNeighborSimilarity=%.4f",
				prototypeIndices.size(), linked, DIAGNOSTIC_DUPLICATE_SIMILARITY, duplicates,
				linked == 0 ? 0.0 : max));
	}

	/**
	 * The file name of the sample, followed by its identifier, or the identifier alone if
	 * this instance's library cannot resolve it.
	 *
	 * @param identifier the sample identifier
	 * @return a description of the sample for diagnostic output
	 */
	private String describe(String identifier) {
		String path = resolveFilePath(identifier);
		return path == null ? identifier : getDisplayName(path) + " (" + identifier + ")";
	}

	/**
	 * The leading components of the embedding the index holds for a sample (the
	 * current model's mean-pooled features), for diagnostic output.
	 *
	 * @param identifier the sample identifier
	 * @return the formatted components, or {@code "-"} if no embedding is available
	 */
	private String embeddingHead(String identifier) {
		WaveDetails details = library == null ? null : library.get(identifier);
		PackedCollection e = details == null ? null : details.meanPooledEmbedding(library.currentModelId());
		if (e == null) return "-";

		try {
			double[] head = e.toArray(0, Math.min(DIAGNOSTIC_EMBEDDING_COMPONENTS, e.getMemLength()));
			return Arrays.toString(Arrays.stream(head).mapToObj(v -> String.format("%.3f", v)).toArray());
		} finally {
			e.destroy();
		}
	}

	/**
	 * Logs the size distribution of all discovered communities, so a
	 * caller looking at the top-N selection can tell whether the
	 * distribution is heavily skewed (a few very large communities and a
	 * long tail of small ones) or relatively flat (many communities of
	 * similar size). The full sorted list is printed for small counts;
	 * for larger counts the head, a summary of the middle, and the tail
	 * are printed to keep log volume bounded.
	 */
	private void logCommunitySizeDistribution(List<PrototypeResult> prototypes) {
		int n = prototypes.size();
		if (n == 0) {
			log("Community size distribution: (no communities)");
			return;
		}

		int largest = prototypes.get(0).communitySize();
		int smallest = prototypes.get(n - 1).communitySize();
		long totalMembers = 0;
		for (PrototypeResult p : prototypes) {
			totalMembers += p.communitySize();
		}
		double mean = (double) totalMembers / n;

		log("Community size distribution: " + n + " communities, "
				+ totalMembers + " total members, "
				+ "largest=" + largest + ", smallest=" + smallest
				+ String.format(", mean=%.1f", mean));

		int sampleHead = Math.min(20, n);
		StringBuilder head = new StringBuilder("  sizes (largest first, first ");
		head.append(sampleHead).append("): ");
		for (int i = 0; i < sampleHead; i++) {
			if (i > 0) head.append(", ");
			head.append(prototypes.get(i).communitySize());
		}
		log(head.toString());

		if (n > sampleHead) {
			int singletons = 0;
			int twoOrThree = 0;
			int small = 0; // 4..10
			int medium = 0; // 11..50
			int large = 0; // 51..200
			int huge = 0; // > 200
			for (PrototypeResult p : prototypes) {
				int s = p.communitySize();
				if (s == 1) singletons++;
				else if (s <= 3) twoOrThree++;
				else if (s <= 10) small++;
				else if (s <= 50) medium++;
				else if (s <= 200) large++;
				else huge++;
			}
			log("  size buckets: huge(>200)=" + huge
					+ ", large(51-200)=" + large
					+ ", medium(11-50)=" + medium
					+ ", small(4-10)=" + small
					+ ", 2-3=" + twoOrThree
					+ ", singletons=" + singletons);
		}
	}

	/**
	 * Blocks until the library's most recent refresh completes or the
	 * {@link #REFRESH_TIMEOUT_MINUTES} deadline is reached, polling every
	 * 500 ms and forwarding progress to the optional status callback.
	 *
	 * @param statusCallback optional callback for progress messages (may be null)
	 * @throws TimeoutException    if the refresh does not complete in time
	 * @throws InterruptedException if the waiting thread is interrupted
	 */
	private void waitForRefresh(Consumer<String> statusCallback)
			throws TimeoutException, InterruptedException {
		CompletableFuture<Void> refresh = library.awaitRefresh();

		if (refresh.isDone()) return;

		long deadline = System.currentTimeMillis()
				+ TimeUnit.MINUTES.toMillis(REFRESH_TIMEOUT_MINUTES);

		while (!refresh.isDone()) {
			if (System.currentTimeMillis() > deadline) {
				throw new TimeoutException("Refresh timeout after "
						+ REFRESH_TIMEOUT_MINUTES + " minutes");
			}

			int pending = library.getPendingJobs();
			double progress = library.getProgress();
			String msg = String.format("Processing library... %.0f%% (%d jobs remaining)",
					progress * 100, pending);
			report(statusCallback, msg);

			Thread.sleep(500);
		}
	}

	/** Forwards {@code message} to the callback if it is non-null. */
	private static void report(Consumer<String> callback, String message) {
		if (callback != null) callback.accept(message);
	}

	/**
	 * Thrown when prototype discovery fails due to timeout, missing data,
	 * or other unrecoverable conditions.
	 */
	public static class PrototypeDiscoveryException extends Exception {
		/**
		 * Creates an exception with the given message.
		 *
		 * @param message the detail message
		 */
		public PrototypeDiscoveryException(String message) {
			super(message);
		}

		/**
		 * Creates an exception with the given message and cause.
		 *
		 * @param message the detail message
		 * @param cause   the underlying cause
		 */
		public PrototypeDiscoveryException(String message, Throwable cause) {
			super(message, cause);
		}
	}

	// ── CLI entry point ──────────────────────────────────────────────────

	/**
	 * CLI entry point for the prototype discovery tool.
	 *
	 * @param args command-line arguments: {@code --data}, {@code --samples},
	 *             {@code --clusters}, {@code --reveal}, {@code --help}
	 * @throws Exception if discovery fails
	 */
	public static void main(String[] args) throws Exception {
		// Parse arguments
		String dataPrefix = null;
		String samplesDir = null;
		int maxClusters = 10;
		boolean reveal = false;

		for (int i = 0; i < args.length; i++) {
			switch (args[i]) {
				case "--data" -> dataPrefix = args[++i];
				case "--samples" -> samplesDir = args[++i];
				case "--clusters" -> maxClusters = Integer.parseInt(args[++i]);
				case "--reveal" -> reveal = true;
				case "--help" -> {
					printUsage();
					return;
				}
			}
		}

		if (dataPrefix == null) {
			Console.root().warn("No data prefix specified.");
			Console.root().warn("Use --data PREFIX to specify the library protobuf file prefix.");
			Console.root().println("");
			printUsage();
			System.exit(1);
		}

		// Verify at least one data file exists
		File firstFile = new File(dataPrefix + "_0.bin");
		if (!firstFile.exists()) {
			Console.root().warn("Library data file not found:");
			Console.root().warn("       " + firstFile.getAbsolutePath());
			Console.root().println("");
			Console.root().warn("Expected files: " + dataPrefix + "_0.bin, " + dataPrefix + "_1.bin, ...");
			System.exit(1);
		}

		PrototypeDiscovery discovery = new PrototypeDiscovery(dataPrefix, samplesDir, maxClusters, reveal);
		discovery.run();
	}

	/** Prints usage information for the CLI entry point. */
	private static void printUsage() {
		Console.root().println("Prototype Discovery - Find representative samples from pre-computed library data");
		Console.root().println("");
		Console.root().println("Usage: PrototypeDiscovery [options]");
		Console.root().println("");
		Console.root().println("Options:");
		Console.root().println("  --data PREFIX     Path prefix for protobuf library files (required)");
		Console.root().println("                    Files are expected at PREFIX_0.bin, PREFIX_1.bin, etc.");
		Console.root().println("  --samples DIR     Path to audio samples directory (optional)");
		Console.root().println("                    Required to display file paths instead of identifiers");
		Console.root().println("  --clusters N      Number of clusters to show (default: 10)");
		Console.root().println("  --reveal          Open prototype files in Finder/Explorer (requires --samples)");
		Console.root().println("  --help            Show this help message");
		Console.root().println("");
		Console.root().println("Examples:");
		Console.root().println("  # Show prototypes with file paths:");
		Console.root().println("  java -cp ... org.almostrealism.studio.discovery.PrototypeDiscovery \\");
		Console.root().println("    --data ~/.almostrealism/library --samples ~/Music/Samples --clusters 5");
		Console.root().println("");
		Console.root().println("  # Show prototypes without file paths (identifiers only):");
		Console.root().println("  java -cp ... org.almostrealism.studio.discovery.PrototypeDiscovery \\");
		Console.root().println("    --data ~/.almostrealism/library --clusters 5");
	}
}
