/*
 * Copyright 2025 Michael Murray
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

package org.almostrealism.audio;

import io.almostrealism.util.FrequencyCache;
import org.almostrealism.audio.data.DynamicWaveDataProvider;
import org.almostrealism.audio.data.FileWaveDataProvider;
import org.almostrealism.audio.data.FileWaveDataProviderNode;
import org.almostrealism.audio.data.ContentGroups;
import org.almostrealism.audio.data.ContentIndex;
import org.almostrealism.audio.data.FileWaveDataProviderTree;
import org.almostrealism.audio.data.SampleOrigin;
import org.almostrealism.audio.data.WaveDataProvider;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.data.WaveDetailsFactory;
import org.almostrealism.audio.data.WaveDetailsStore;
import org.almostrealism.audio.data.WaveDetailsJob;
import org.almostrealism.audio.data.WaveDetailsJobQueue;
import org.almostrealism.audio.similarity.AudioSimilarityGraph;
import org.almostrealism.audio.similarity.IncrementalSimilarityComputation;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.audio.similarity.PrototypeIndexData;
import org.almostrealism.audio.similarity.SimilaritySearch;
import org.almostrealism.io.ConsoleFeatures;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.DoubleConsumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Manages a collection of audio files with metadata analysis and similarity computation.
 *
 * <p>AudioLibrary provides asynchronous loading and analysis of audio files, computing
 * {@link WaveDetails} including frequency analysis and feature extraction for each file.
 * It supports background processing with priority queuing, progress tracking, and
 * similarity comparison between audio samples.</p>
 *
 * <h2>Key-Identifier Architecture</h2>
 * <p>AudioLibrary uses a two-level identification system:</p>
 * <ul>
 *   <li><b>Key</b> (file path): The actual filesystem path to the audio file,
 *       obtained via {@link WaveDataProvider#getKey()}</li>
 *   <li><b>Identifier</b> (content hash): An MD5 hash of the file contents,
 *       obtained via {@link WaveDataProvider#getIdentifier()}</li>
 * </ul>
 *
 * <p>This separation allows:</p>
 * <ul>
 *   <li>Content-based deduplication (same audio = same identifier)</li>
 *   <li>File movement detection (path changes but identifier stays same)</li>
 *   <li>Efficient storage (protobuf stores identifier, file path resolved at runtime)</li>
 * </ul>
 *
 * <h2>Internal Data Structures</h2>
 * <ul>
 *   <li><b>identifiers</b> map: key (file path) to identifier (MD5 hash)</li>
 *   <li><b>detailsCache</b>: frequency-biased cache of identifier to {@link WaveDetails}</li>
 *   <li><b>completeIdentifiers</b>: set of identifiers known to have complete data</li>
 * </ul>
 *
 * <p>{@link #find(String)} resolves an identifier to the provider (and so the file path) holding it.
 * Who releases a record's tensors when a path reads or computes it and does not hand it on is
 * decided in one place, {@link RecordOwnership}.</p>
 *
 * <h2>Usage</h2>
 * <pre>{@code
 * // Create library from a directory
 * AudioLibrary library = new AudioLibrary(new File("/path/to/samples"), 44100);
 *
 * // Start background analysis
 * library.refresh().thenRun(() -> {
 *     // Analysis complete
 *     library.allDetails().forEach(d -> {
 *         // Get the file path for this sample
 *         WaveDataProvider provider = library.find(d.getIdentifier());
 *         String filePath = provider != null ? provider.getKey() : "unknown";
 *         System.out.println(filePath + ": " + d.getFrameCount() + " frames");
 *     });
 * });
 *
 * // Get details for a specific file
 * WaveDetails details = library.getDetailsForFileAwait("/path/to/file.wav", false);
 * }</pre>
 *
 * <h2>Priority Levels</h2>
 * <ul>
 *   <li>{@link #BACKGROUND_PRIORITY} (0.0) - Low priority background scanning</li>
 *   <li>{@link #DEFAULT_PRIORITY} (0.5) - Normal user-initiated requests</li>
 *   <li>{@link #HIGH_PRIORITY} (1.0) - Immediate processing for blocking requests</li>
 * </ul>
 *
 * @see WaveDetails
 * @see WaveDetailsFactory
 * @see FileWaveDataProviderTree
 */
public class AudioLibrary implements ConsoleFeatures {
	/** Priority level for background processing tasks. */
	public static double BACKGROUND_PRIORITY = 0.0;
	/** Default priority level for standard analysis jobs. */
	public static double DEFAULT_PRIORITY = 0.5;
	/** High priority level for urgent or user-triggered jobs. */
	public static double HIGH_PRIORITY = 1.0;

	/** Default maximum number of {@link WaveDetails} held in the in-memory cache. */
	public static int DEFAULT_DETAIL_CACHE_CAPACITY = 1000;

	/** The file tree providing access to audio files in the library directory. */
	private final FileWaveDataProviderTree<? extends Supplier<FileWaveDataProvider>> root;

	/** Where each identifier's content is, once the tree has been indexed. */
	private final ContentIndex fileIndex = new ContentIndex();

	/** Target sample rate for audio analysis. */
	private final int sampleRate;

	/**
	 * Maps file path (key) to content identifier (MD5 hash).
	 * <p>This mapping is built as files are processed and allows resolving
	 * from a known file path to its content identifier.</p>
	 */
	private final Map<String, String> identifiers;

	/**
	 * Frequency-biased cache of {@link WaveDetails} keyed by content identifier, safe to reach from
	 * operations on different records at once. Only a bounded number of entries are held in memory;
	 * evicted entries can be reloaded from protobuf via the {@link #detailsLoader}.
	 */
	private final DetailsCache detailsCache;

	/** The authoritative record of which items are complete for the current model. */
	private final CompleteIdentifierSet completeIdentifiers;

	/** Identifiers known to be persistent, read by {@link #cleanup}; concurrent, as different records' writes hold different locks. */
	private final Set<String> persistentIdentifiers = ConcurrentHashMap.newKeySet();

	/** Factory for computing WaveDetails for each audio file. */
	private final WaveDetailsFactory factory;
	/** The background worker running analysis jobs, highest priority first. */
	private final WaveDetailsJobQueue jobs;

	/**
	 * Optional external store for persisting and retrieving {@link WaveDetails}.
	 * When set, this store replaces the in-memory {@link #detailsCache} and
	 * {@link #detailsLoader} as the primary storage mechanism.
	 */
	private final WaveDetailsStore store;

	/**
	 * Optional loader for restoring evicted {@link WaveDetails} from disk.
	 * When a requested identifier is not in the cache, this function is
	 * called to reload it from protobuf storage.
	 *
	 * @deprecated Use {@link WaveDetailsStore} via the store-backed constructor instead.
	 */
	private Function<String, WaveDetails> detailsLoader;

	/** Listener notified with progress [0.0, 1.0] as analysis jobs complete. */
	private DoubleConsumer progressListener;
	/** Listener notified when an analysis job throws an exception. */
	private Consumer<Exception> errorListener;

	/** Serialises per-record writes and tells record listeners about them. */
	private final RecordWrites writes = new RecordWrites();
	/** Decides who releases a record a write rejected or did not need ({@link RecordOwnership}). */
	private final RecordOwnership ownership;

	/** Test hook {@link #publish} runs under a record's lock after flagging it persistent, before indexing it. */
	volatile Consumer<String> persistenceMarkHook;
	/** Returns the per-record write coordinator, for tests. */
	RecordWrites recordWrites() { return writes; }

	/**
	 * The most recent {@link CompletableFuture} returned by {@link #refresh()}.
	 * Used by {@link #awaitRefresh()} to allow callers to wait until all queued
	 * feature-extraction jobs have completed before starting work that depends
	 * on stable similarity data.
	 */
	private volatile CompletableFuture<Void> latestRefresh =
			CompletableFuture.completedFuture(null);

	/** Prototype index when there is no backing store; the store holds it otherwise. */
	private volatile PrototypeIndexData prototypeIndex;

	/** Records origins under the record lock and holds those recorded before their record exists. */
	private final LibraryRecordChanges changes;

	/**
	 * Creates an AudioLibrary rooted at the given directory.
	 *
	 * @param root       the directory containing audio files
	 * @param sampleRate the target sample rate for analysis
	 */
	public AudioLibrary(File root, int sampleRate) {
		this(new FileWaveDataProviderNode(root), sampleRate);
	}

	/**
	 * Creates an AudioLibrary from a file provider tree without a details store.
	 *
	 * @param root       the file provider tree providing access to audio files
	 * @param sampleRate the target sample rate for analysis
	 */
	public AudioLibrary(FileWaveDataProviderTree<? extends Supplier<FileWaveDataProvider>> root, int sampleRate) {
		this(root, sampleRate, null);
	}

	/**
	 * Creates an {@link AudioLibrary} backed by a {@link WaveDetailsStore}.
	 *
	 * <p>When a store is provided, it replaces the in-memory
	 * {@link FrequencyCache} and details loader as the primary storage
	 * and retrieval mechanism. The store handles caching, persistence,
	 * and optional HNSW-based nearest neighbor search.</p>
	 *
	 * @param root       the file tree for audio files
	 * @param sampleRate target sample rate
	 * @param store      optional backing store, or {@code null} for legacy in-memory mode
	 */
	public AudioLibrary(FileWaveDataProviderTree<? extends Supplier<FileWaveDataProvider>> root,
						int sampleRate, WaveDetailsStore store) {
		this.root = root;
		this.sampleRate = sampleRate;
		this.store = store;
		this.identifiers = new HashMap<>();
		this.detailsCache = new DetailsCache(DEFAULT_DETAIL_CACHE_CAPACITY, 0.4);
		this.completeIdentifiers = new CompleteIdentifierSet();
		this.ownership = new RecordOwnership(store, detailsCache::get);
		this.factory = new WaveDetailsFactory(sampleRate);
		this.jobs = new WaveDetailsJobQueue(HIGH_PRIORITY);
		this.changes = new LibraryRecordChanges(store, writes, this::updateIf, ownership::releaseRead);

		if (store != null) {
			String[] validated = store.getValidatedAnalysisVersions();
			completeIdentifiers.restore(store.allIdentifiers(),
					TagValidationKeys.validationKey(validated[0], validated[1], validated[2], validated[3]));
			changes.restorePendingOrigins();
		}

		start();
	}

	/** Starts the background analysis executor if it is not already running. */
	public void start() { jobs.start(); }

	/** Returns true if background analysis is paused (priority threshold at HIGH_PRIORITY or higher). */
	public boolean isPaused() { return jobs.isPaused(); }

	/** Pauses background analysis by setting the priority threshold to HIGH_PRIORITY, blocking standard and background jobs. */
	public void pause() { jobs.pause(); }

	/** Resumes all suspended background analysis tasks. */
	public void resume() { jobs.resume(); }

	/**
	 * Returns a {@link CompletableFuture} that completes when the most recent
	 * {@link #refresh()} has finished processing all queued jobs. If no refresh
	 * is in progress, the returned future is already complete.
	 *
	 * <p>Prototype discovery should call {@code awaitRefresh().join()} before
	 * computing similarities or building a similarity graph, to avoid racing
	 * against {@code resetSimilarities()} which is called by {@code refresh()}
	 * when incomplete files are found.</p>
	 *
	 * @return a future that completes when the current refresh finishes
	 */
	public CompletableFuture<Void> awaitRefresh() {
		return latestRefresh;
	}

	/**
	 * Returns the prototype index, from the backing {@link WaveDetailsStore} when configured, or null.
	 *
	 * @see #setPrototypeIndex(PrototypeIndexData)
	 */
	public PrototypeIndexData getPrototypeIndex() {
		return store != null ? store.getPrototypeIndex() : prototypeIndex;
	}

	/**
	 * Sets the prototype index. When a {@link WaveDetailsStore} backs this
	 * library the index is handed to it, so it is persisted on the next flush.
	 *
	 * @param prototypeIndex the index to store, or null to clear
	 */
	public void setPrototypeIndex(PrototypeIndexData prototypeIndex) {
		if (store != null) store.setPrototypeIndex(prototypeIndex);
		else this.prototypeIndex = prototypeIndex;
	}

	/** Returns the file provider tree that this library is rooted in. */
	public FileWaveDataProviderTree<? extends Supplier<FileWaveDataProvider>> getRoot() { return root; }

	/** Returns the target sample rate for audio analysis, in Hz. */
	public int getSampleRate() { return sampleRate; }

	/** Returns the progress listener, or null if none is set. */
	public DoubleConsumer getProgressListener() { return progressListener; }

	/**
	 * Sets a listener that receives progress updates [0.0, 1.0] as analysis completes.
	 *
	 * @param progressListener the progress listener, or null to remove
	 */
	public void setProgressListener(DoubleConsumer progressListener) {
		this.progressListener = progressListener;
	}

	/** Returns the error listener, or null if none is set. */
	public Consumer<Exception> getErrorListener() { return errorListener; }

	/**
	 * Sets a listener that receives exceptions thrown by analysis jobs.
	 *
	 * @param errorListener the error listener, or null to remove
	 */
	public void setErrorListener(Consumer<Exception> errorListener) {
		this.errorListener = errorListener;
	}

	/**
	 * Adds a listener told about every record written (by an analysis job, {@link #update},
	 * {@link #include} or {@link #persist}), on the writing thread while the record's lock is held,
	 * so one record's writes are reported in order; it must return quickly and must not modify the record.
	 * In a store-backed library a kept record's audio and feature tensors may already be released.
	 *
	 * @param listener the listener to add
	 */
	public void addRecordListener(Consumer<WaveDetails> listener) { writes.addListener(listener); }

	/**
	 * Removes a listener added with {@link #addRecordListener(Consumer)}.
	 *
	 * @param listener the listener to remove
	 */
	public void removeRecordListener(Consumer<WaveDetails> listener) { writes.removeListener(listener); }

	/**
	 * Atomically changes one stored record: reads it, applies {@code change} and writes it back
	 * under the record's lock. Analysis jobs write under the same lock and first carry over the
	 * stored record's person-owned fields ({@link WaveDetails#copyUserFieldsFrom(WaveDetails, boolean)}), so
	 * a correction made here is never replaced by a job that read the record earlier. Use this
	 * rather than {@link #get(String)} then {@link #include(WaveDetails)} for any change a person
	 * makes to an existing record (a key, tempo or type correction, a rank).
	 *
	 * @param identifier the content identifier of the record to change
	 * @param change     the change to apply to the current record
	 * @return the written record, or {@code null} when no record exists for the identifier
	 */
	public WaveDetails update(String identifier, Consumer<WaveDetails> change) {
		Objects.requireNonNull(change);
		return updateIf(identifier, details -> { change.accept(details); return true; });
	}

	/**
	 * {@link #update} that writes (and notifies) only when {@code change} returns {@code true}. A record read and
	 * not written is released here when it was a store snapshot; a written one is the caller's ({@link RecordOwnership}).
	 *
	 * @param identifier the content identifier of the record to change
	 * @param change     the change to apply; returns whether it changed the record
	 * @return the written record, or {@code null} when there is no record or no change
	 */
	public WaveDetails updateIf(String identifier, Predicate<WaveDetails> change) {
		return writes.update(identifier, this::resolveDetails, change, this::store, ownership::releaseRead);
	}

	/** Writes a job's record ({@link RecordWrites#writeAnalysed}) with its pending origins, {@link RecordOwnership#abandon abandoning} it unless written. */
	private boolean persistAnalysed(WaveDetails details, long ticket, boolean persistent, boolean created) {
		return writes.writeAnalysed(details, ticket, ownership::readStored, ownership::releaseRead,
				d -> { if (persistent) d.setPersistent(true); changes.writeWithPendingOrigins(d, this::store); },
				d -> ownership.abandon(d, created));
	}

	/** Returns the WaveDetailsFactory used to compute audio analysis for each file. */
	public WaveDetailsFactory getWaveDetailsFactory() { return factory; }

	/**
	 * Sets the loader function used to restore evicted {@link WaveDetails}
	 * from protobuf storage on disk.
	 *
	 * @param detailsLoader function that loads a WaveDetails by identifier, or null to disable
	 */
	public void setDetailsLoader(Function<String, WaveDetails> detailsLoader) {
		this.detailsLoader = detailsLoader;
	}

	/**
	 * Returns the set of all known content identifiers that have complete data.
	 *
	 * @return an unmodifiable view of all complete identifiers
	 */
	public Set<String> getAllIdentifiers() {
		return Collections.unmodifiableSet(completeIdentifiers);
	}

	/**
	 * Returns the set of all identifiers known to be persistent.
	 *
	 * @return an unmodifiable view of the persistent identifiers
	 */
	public Set<String> getPersistentIdentifiers() {
		return Collections.unmodifiableSet(persistentIdentifiers);
	}

	/** Returns how many analysis jobs have been submitted to the background worker. */
	public int getTotalJobs() { return jobs.getTotalJobs(); }

	/** Returns how many analysis jobs are waiting to run on the background worker. */
	public int getPendingJobs() { return jobs.getPendingJobs(); }

	/**
	 * Returns a stream of all {@link WaveDetails} whose identifiers are known
	 * to be complete. Entries evicted from the cache are reloaded via the
	 * {@link #detailsLoader} if one is configured; unresolvable entries are
	 * silently skipped.
	 *
	 * @return a stream of all complete WaveDetails in this library
	 */
	public Stream<WaveDetails> allDetails() {
		return new ArrayList<>(completeIdentifiers).stream()
				.map(this::resolveDetails)
				.filter(Objects::nonNull);
	}

	/**
	 * Retrieves a {@link WaveDetails} by identifier. When a
	 * {@link WaveDetailsStore} is configured, it is the primary source.
	 * Otherwise, checks the in-memory cache and falls back to the
	 * {@link #detailsLoader} if set ({@link DetailsCache#resolve}): a record
	 * cached or removed while the load ran wins over the loaded copy, which
	 * is then {@linkplain RecordOwnership#abandon abandoned}.
	 */
	private WaveDetails resolveDetails(String identifier) {
		if (store != null) {
			return activate(store.get(identifier));
		}

		WaveDetails details = detailsCache.resolve(identifier, detailsLoader,
				loaded -> ownership.abandon(loaded, true));
		return details == null ? null : activate(details);
	}

	/**
	 * Returns the identifier of the model the configured feature provider
	 * produces, or {@code null} if no feature provider is configured.
	 *
	 * @return the current model identifier, or {@code null}
	 */
	public String currentModelId() {
		return factory.currentModelIdentifier();
	}

	/**
	 * Marks the given details' active model as the current provider's model, so
	 * the no-argument feature accessors read that model's features. A no-op when
	 * no provider is configured or the details are {@code null}.
	 */
	private WaveDetails activate(WaveDetails details) {
		String modelId = currentModelId();
		if (details != null && modelId != null) details.setActiveModelIdentifier(modelId);
		return details;
	}

	/**
	 * Creates an {@link AudioSimilarityGraph} from this library's details.
	 *
	 * <p>The returned graph treats each sample as a node and the pre-existing
	 * similarity scores (from {@link WaveDetails#getSimilarities()}) as edge
	 * weights. <b>This method does not compute any missing similarity data.</b>
	 * If a sample's similarity map is empty, it will appear as an isolated node
	 * with no edges.</p>
	 *
	 * <p>Callers that need a fully-connected graph should call
	 * {@link #computeSimilarities(WaveDetails)} for each detail before building
	 * the graph. That method is incremental: it only computes missing pairs,
	 * so it is safe and cheap to call even when most similarities are already
	 * present.</p>
	 *
	 * @return a new AudioSimilarityGraph containing all details from this library
	 * @see AudioSimilarityGraph
	 * @see #computeSimilarities(WaveDetails)
	 */
	public AudioSimilarityGraph toSimilarityGraph() {
		return new AudioSimilarityGraph(allDetails().toList());
	}

	/**
	 * Retrieves the {@link WaveDetails} for the given content identifier.
	 *
	 * <p>The identifier is an MD5 hash of the file contents, not the file path.
	 * To get the file path for a sample, use {@link #find(String)} to get the
	 * {@link WaveDataProvider}, then call {@link WaveDataProvider#getKey()}.</p>
	 *
	 * @param identifier the content identifier (MD5 hash)
	 * @return the WaveDetails for this identifier, or null if not found
	 * @see #find(String)
	 */
	public WaveDetails get(String identifier) {
		return resolveDetails(identifier);
	}

	/**
	 * Finds the {@link WaveDataProvider} for the given content identifier by
	 * searching the file tree.
	 *
	 * <p>This method is essential for resolving an identifier back to a file path.
	 * It searches all files in the library's file tree and returns the provider
	 * whose content identifier matches.</p>
	 *
	 * <h3>Usage: Getting file path from identifier</h3>
	 * <pre>{@code
	 * WaveDetails details = library.get(identifier);
	 * WaveDataProvider provider = library.find(identifier);
	 * if (provider != null) {
	 *     String filePath = provider.getKey();  // The actual file path
	 * }
	 * }</pre>
	 *
	 * <p><b>Note:</b> This method requires the file tree to be populated. If
	 * loading from protobuf without a corresponding file tree, this method
	 * will return null even for valid identifiers.</p>
	 *
	 * @param identifier the content identifier (MD5 hash) to search for
	 * @return the WaveDataProvider for this identifier, or null if not found
	 *         in the current file tree
	 * @see WaveDataProvider#getKey()
	 * @see WaveDataProvider#getIdentifier()
	 */
	public WaveDataProvider find(String identifier) {
		return root.children()
				.map(Supplier::get)
				.filter(Objects::nonNull)
				.filter(f -> Objects.equals(identifier, f.getIdentifier()))
				.findFirst()
				.orElse(null);
	}

	/**
	 * Resolves a content identifier to the file backing it, searching the file tree by
	 * identifier rather than by filename, so library filenames stay a presentation
	 * concern: content is addressed by what it is, not by the name shown to the user.
	 *
	 * @param identifier the content identifier to resolve
	 * @return the existing file backing the identifier, or {@code null} if the
	 *         identifier is blank, unknown, or names a file that is gone
	 */
	public File fileFor(String identifier) {
		if (identifier == null || identifier.isBlank()) return null;

		File indexed = fileIndex.fileFor(identifier);
		if (indexed != null) return indexed;

		WaveDataProvider provider = find(identifier);
		if (provider == null) return null;

		File file = new File(provider.getKey());
		return file.isFile() ? file : null;
	}

	/**
	 * Resolves a content identifier using only the index, never the tree, so a caller
	 * invoked <em>while</em> the tree is being built (such as deciding where a group
	 * belongs) does not re-enter that build through {@link #fileFor}. Before the tree
	 * has been indexed it resolves nothing.
	 *
	 * @param identifier the content identifier to resolve
	 * @return the file backing it, or {@code null} if the index cannot say
	 */
	public File indexedFileFor(String identifier) {
		return fileIndex.fileFor(identifier);
	}

	/**
	 * Indexes the tree by content identifier, so that resolving many
	 * identifiers costs one walk rather than one walk each.
	 *
	 * <p>{@link #fileFor} searches the tree, and a caller resolving every
	 * member of every group pays that search once per member. Indexing first
	 * turns the same work into a single pass.</p>
	 *
	 * <p>The index only ever accelerates a hit: a miss, or an entry naming a file that
	 * has since gone, falls through to the search, so a stale index costs a lookup its
	 * shortcut but never its correctness. Build it again after the tree changes.</p>
	 *
	 * @return the number of identifiers indexed
	 */
	public int indexFiles() {
		ContentIndex.Builder index = fileIndex.builder();
		root.children().map(Supplier::get).filter(Objects::nonNull).forEach(index::record);
		return index.install();
	}

	/**
	 * Indexes a file the library has just been given under its content identifier,
	 * so a content lookup finds it before the next full {@link #refresh()}, which
	 * for a large library is many minutes away. An unreadable file indexes nothing.
	 *
	 * @param file the file just added to the library
	 * @return the content identifier it was indexed under, or {@code null} if none
	 */
	public String indexFile(File file) {
		if (file == null) return null;
		String identifier = new FileWaveDataProvider(file).getIdentifier();
		fileIndex.put(identifier, file);
		return identifier;
	}

	/**
	 * Discards the identifier index, returning {@link #fileFor} to searching
	 * the tree for every lookup.
	 */
	public void clearFileIndex() { fileIndex.clear(); }

	/**
	 * Returns a read-only view of which indexed files share content, answered from the
	 * index alone (nothing is hashed). It is complete only after {@link #refresh()} or
	 * {@link #indexFiles()}; before either it reports no groups.
	 *
	 * @return the groups of files recorded under the same content identifier
	 */
	public ContentGroups getContentGroups() { return fileIndex; }

	/**
	 * Returns how many times the index has been replaced, so anything derived from it
	 * can tell whether it still holds by comparing against the generation it was derived
	 * from, without being told the library changed.
	 *
	 * @return the current generation of the index
	 */
	public long getIndexGeneration() { return fileIndex.getGeneration(); }

	/**
	 * Returns how many identifiers are currently indexed, or {@code -1} when
	 * there is no index.
	 *
	 * @return the size of the index, or {@code -1}
	 */
	public int getIndexedFileCount() { return fileIndex.size(); }

	/**
	 * Adds pre-computed {@link WaveDetails} to this library.
	 *
	 * <p>The details are indexed by their content identifier, typically when loading
	 * pre-computed data from external sources; {@link #find(String)} then resolves
	 * identifiers back to file paths (when the file tree holds the audio files).</p>
	 *
	 * <p>The completeness index is updated with the write ({@link #indexed}). The write
	 * takes the record's lock, starts a new record history continuing the replaced record's correction
	 * revisions ({@link RecordWrites#replace}) and is reported to record listeners.</p>
	 *
	 * @param details the WaveDetails to add (must have non-null identifier)
	 * @throws IllegalArgumentException if details.getIdentifier() is null
	 */
	public void include(WaveDetails details) {
		if (details.getIdentifier() == null) throw new IllegalArgumentException();

		writes.replace(details, ownership::readStored, ownership::releaseRead, d -> {
			indexed(d, () -> {
				if (store != null) store.put(d.getIdentifier(), d);
				else detailsCache.put(d.getIdentifier(), d);
			});
			indexPersistence(d);
		});
	}

	/**
	 * Removes the entry for the given content identifier from this library,
	 * clearing it from the backing store (or in-memory cache), the complete
	 * and persistent identifier sets, and the details cache.
	 *
	 * <p>This is the inverse of {@link #include(WaveDetails)} and the
	 * store-backed analysis path, used to undo a partially-applied batch of
	 * additions (for example, rolling back a multi-layer group save when a
	 * later member fails). Removing an unknown identifier is a no-op. The removal takes the
	 * record's lock, and an analysis that began before it does not recreate the record
	 * ({@link RecordWrites#remove}).</p>
	 *
	 * @param identifier the content identifier to remove
	 */
	public void remove(String identifier) {
		writes.remove(identifier, id -> {
			if (store != null) store.delete(id);
			detailsCache.evict(id);
			completeIdentifiers.remove(id);
			persistentIdentifiers.remove(id);
		});
	}

	// ── Identifier-based retrieval (primary API) ─────────────────────

	/**
	 * Returns the current {@link WaveDetails} for the given identifier without
	 * blocking, submitting a computation job if the entry is not yet complete.
	 *
	 * @param identifier the content identifier
	 * @return the details if already computed, or empty if still pending
	 */
	public Optional<WaveDetails> getDetailsNow(String identifier) {
		if (completeIdentifiers.contains(identifier)) {
			return Optional.ofNullable(resolveDetails(identifier));
		}

		WaveDataProvider provider = resolveProvider(identifier);
		if (provider == null) return Optional.empty();
		return Optional.ofNullable(getDetails(provider, false, DEFAULT_PRIORITY).getNow(null));
	}

	/**
	 * Blocks until the {@link WaveDetails} for the given identifier are fully
	 * computed (including feature data), or the timeout expires.
	 *
	 * @param identifier the content identifier
	 * @param timeout    maximum seconds to wait
	 * @return the completed WaveDetails, or null if interrupted
	 */
	public WaveDetails getDetailsAwait(String identifier, long timeout) {
		if (completeIdentifiers.contains(identifier)) {
			WaveDetails existing = resolveDetails(identifier);
			if (existing != null) return existing;
		}

		WaveDataProvider provider = resolveProvider(identifier);
		if (provider == null) return null;
		return getDetailsAwait(provider, timeout);
	}

	/**
	 * Asynchronously computes {@link WaveDetails} for the given identifier and
	 * delivers the result to the consumer.
	 *
	 * @param identifier the content identifier
	 * @param consumer   callback for the completed details
	 * @param priority   true for high priority, false for background
	 */
	public void getDetails(String identifier, Consumer<WaveDetails> consumer, boolean priority) {
		if (completeIdentifiers.contains(identifier)) {
			WaveDetails existing = resolveDetails(identifier);
			if (existing != null) {
				consumer.accept(existing);
				return;
			}
		}

		WaveDataProvider provider = resolveProvider(identifier);
		if (provider == null) return;
		getDetails(provider, false, priority ? HIGH_PRIORITY : DEFAULT_PRIORITY).thenAccept(consumer);
	}

	// ── Provider-based retrieval ──────────────────────────────────────

	/**
	 * Blocks until the {@link WaveDetails} for the given provider are fully
	 * computed, or the timeout expires.
	 *
	 * @param provider the data provider
	 * @param timeout  maximum seconds to wait
	 * @return the completed WaveDetails, or null if interrupted
	 */
	public WaveDetails getDetailsAwait(WaveDataProvider provider, long timeout) {
		try {
			return getDetails(provider, false, HIGH_PRIORITY)
					.get(timeout, TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return null;
		} catch (TimeoutException | ExecutionException e) {
			throw new RuntimeException(e);
		}
	}

	// ── File-path convenience delegates ───────────────────────────────

	/**
	 * Returns current details for the given file path without blocking.
	 *
	 * @param filePath the filesystem path to the audio file
	 * @return the details if already computed, or empty if still pending
	 */
	public Optional<WaveDetails> getDetailsForFileNow(String filePath) {
		return getDetailsNow(new FileWaveDataProvider(filePath).getIdentifier());
	}

	/**
	 * Returns current details for the given file path without blocking,
	 * marking the entry as persistent if requested.
	 *
	 * @param filePath   the filesystem path to the audio file
	 * @param persistent whether to mark the entry as persistent
	 * @return the details if already computed, or empty if still pending
	 */
	public Optional<WaveDetails> getDetailsForFileNow(String filePath, boolean persistent) {
		FileWaveDataProvider provider = new FileWaveDataProvider(filePath);
		return Optional.ofNullable(
				getDetails(provider, persistent, DEFAULT_PRIORITY).getNow(null));
	}

	/**
	 * Blocks until details for the given file path are fully computed.
	 *
	 * @param filePath   the filesystem path to the audio file
	 * @param persistent whether to mark the entry as persistent
	 * @return the completed WaveDetails
	 */
	public WaveDetails getDetailsForFileAwait(String filePath, boolean persistent) {
		try {
			return getDetails(new FileWaveDataProvider(filePath), persistent, HIGH_PRIORITY).get();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return null;
		} catch (ExecutionException e) {
			throw new RuntimeException(e);
		}
	}

	/**
	 * Asynchronously computes details for the given file path, mapping the job's null failure result to an exception.
	 *
	 * @param filePath the filesystem path to the audio file
	 * @param priority true for high priority, false for background
	 * @return a future for the details, completed exceptionally (never with {@code null}) on failure
	 */
	public CompletableFuture<WaveDetails> getDetailsForFile(String filePath, boolean priority) {
		return getDetails(new FileWaveDataProvider(filePath), false, priority ? HIGH_PRIORITY : DEFAULT_PRIORITY)
				.thenApply(details -> Optional.ofNullable(details).orElseThrow(() ->
						new IllegalStateException("No details could be computed for " + filePath)));
	}

	// ── Internal core ─────────────────────────────────────────────────

	/**
	 * Resolves a {@link WaveDataProvider} for the given identifier.
	 *
	 * <p>Checks the file tree first (for file-backed samples), then falls
	 * back to cached {@link WaveDetails}. For cached entries, a provider is
	 * created if the entry has either raw audio data or frequency data —
	 * the latter is sufficient because {@link WaveDetailsFactory#forExisting}
	 * can synthesize audio from frequency magnitudes transparently.</p>
	 *
	 * @param identifier the content identifier
	 * @return a provider, or null if no data is available for this identifier
	 */
	protected WaveDataProvider resolveProvider(String identifier) {
		WaveDataProvider provider = find(identifier);
		if (provider != null) return provider;

		WaveDetails existing = resolveDetails(identifier);
		if (existing == null) return null;

		if (existing.getData() != null) {
			return new DynamicWaveDataProvider(identifier, existing.getWaveData());
		}

		// Entry has frequency data but no audio waveform (e.g., a drawing).
		// WaveDetailsFactory.forExisting() will synthesize audio from the
		// frequency data, so we just need a provider that carries the
		// identifier through the job system.
		if (existing.getFreqData() != null) {
			return new DynamicWaveDataProvider(identifier, existing.getSampleRate());
		}

		return null;
	}

	/**
	 * Retrieve {@link WaveDetails} for the given {@link WaveDataProvider}, queueing its computation
	 * if it is not already available.
	 *
	 * @param provider  {@link WaveDataProvider} to retrieve details for.
	 * @param persistent  If true, the details will be stored in the library for future use
	 *                    even if no associated file can be found.
	 *
	 * @return  {@link CompletableFuture} with the {@link WaveDetails} for the given provider.
	 */
	protected CompletableFuture<WaveDetails> getDetails(WaveDataProvider provider, boolean persistent, double priority) {
		String id = provider.getIdentifier();

		if (!completeIdentifiers.contains(id)) {
			return submitJob(provider, persistent, priority).getFuture();
		}

		WaveDetails existing = resolveDetails(id);
		if (existing != null) {
			// Mark or re-index persistence under the record's lock, which cleanup's removal holds (publish);
			// a record removed before that lock was taken is analysed again. Flag only a store snapshot here.
			boolean index = (persistent && !existing.isPersistent()) || (existing.isPersistent() && !persistentIdentifiers.contains(id));
			if (!index || publish(id, persistent)) {
				if (persistent && store != null) existing.setPersistent(true);
				return CompletableFuture.completedFuture(existing);
			}
			ownership.releaseRead(existing);
		}

		return submitJob(provider, persistent, priority).getFuture();
	}

	/**
	 * Compute {@link WaveDetails} for the given {@link WaveDataProvider}, loading any stored record
	 * first and recomputing it (without re-encoding) whenever it is not
	 * {@link WaveDetailsFactory#isComplete(WaveDetails) complete} for the factory's current
	 * configuration. Delegating the recompute decision to the factory's completeness check means every
	 * analysis kind it tracks — the feature model, the frequency layout, the tag version and the
	 * key/tempo estimator versions — triggers a recompute of the records that lack it, so a newly
	 * configured or version-bumped estimator reaches records already on disk.
	 *
	 * @param provider  {@link WaveDataProvider} to retrieve details for.
	 * @param persistent  If true, the details will be stored in the library for future use
	 *                    even if no associated file can be found.
	 *
	 * @return  {@link WaveDetails} for the given provider, or null if an error occurs.
	 */
	protected WaveDetails computeDetails(WaveDataProvider provider, boolean persistent) {
		// Taken before the read, so a removal made while the job runs drops its write
		long ticket = writes.begin();
		try {
			if (!provider.isReadable()) {
				warn("Failed to create WaveDetails for " + provider.getKey() + " (unreadable)");
				return null;
			}

			String id = provider.getIdentifier();
			WaveDetails details = store != null ? store.get(id) : detailsCache.get(id);
			boolean written = details == null;

			if (details == null) {
				details = computeDetails(provider, null, persistent);
				if (!persistAnalysed(details, ticket, persistent, true)) return null;
			}

			// Recompute whenever the factory's completeness decision is not satisfied, so a
			// version-bumped estimator reaches records already on disk (see computeDetails javadoc).
			if (!factory.isComplete(details)) {
				details = ownership.reanalyse(details, d -> computeDetails(provider, d, persistent));
				if (!persistAnalysed(details, ticket, persistent, false)) return null;
				written = true;
			}

			// A write indexed the record under its lock (store); otherwise index the current record
			if (!written) publish(id, persistent);
			// Flag only the caller's store snapshot: a shared in-memory record was flagged under its lock
			if (persistent && store != null) details.setPersistent(true);
			return details;
		} catch (Exception e) {
			warn("Failed to create WaveDetails for " + provider.getKey() + " ("
					+ Optional.ofNullable(e.getMessage()).orElse(e.getClass().getSimpleName()) + ")");
			if (!(e.getCause() instanceof IOException) || !(provider instanceof FileWaveDataProvider)) {
				Optional.ofNullable(getErrorListener()).orElse(error -> warn(error.getMessage(), error)).accept(e);
			}

			return null;
		} finally {
			writes.end(ticket);
		}
	}

	/**
	 * Indexes a complete record no job wrote, under its lock (which {@link #cleanup}'s removal holds), from the
	 * current record; writes a persistence asked for. Returns whether a record was stored when the lock was taken.
	 */
	private boolean publish(String identifier, boolean persistent) {
		boolean[] found = { false };
		ownership.releaseRead(updateIf(identifier, current -> {
			found[0] = true;
			if (persistent && !current.isPersistent()) {
				current.setPersistent(true);
				Optional.ofNullable(persistenceMarkHook).ifPresent(hook -> hook.accept(identifier));
				return true;
			}
			if (isComplete(current)) completeIdentifiers.add(identifier);
			indexPersistence(current);
			return false;
		}));
		return found[0];
	}

	/**
	 * Returns whether the given record holds every analysis the library's factory would compute, all
	 * current for the configured feature model, tag version and key/tempo estimators. This is the
	 * factory's {@link WaveDetailsFactory#isComplete(WaveDetails) completeness decision}: it reads only
	 * factory configuration and record state, so the library delegates rather than duplicating it.
	 * Anything incomplete is recomputed (from the file, without re-encoding).
	 *
	 * @param details the WaveDetails to check
	 * @return true if complete
	 */
	public boolean isComplete(WaveDetails details) {
		return factory.isComplete(details);
	}

	/**
	 * Returns the backing {@link WaveDetailsStore}, or {@code null} if this
	 * library uses the legacy in-memory cache.
	 *
	 * @return the backing store, or {@code null}
	 */
	public WaveDetailsStore getStore() {
		return store;
	}

	/**
	 * Returns whether this library's stored items must be re-analysed: whether any
	 * {@link #staleAnalysisKinds() analysis kind is stale}.
	 *
	 * @return {@code true} if the stored items are re-analysed for a configured analysis version
	 */
	public boolean isReanalysisNeeded() {
		return !staleAnalysisKinds().isEmpty();
	}

	/**
	 * Returns each {@link AnalysisKind} whose version this library's factory has configured
	 * ({@link WaveDetailsFactory#currentVersion(AnalysisKind)}) and that differs from the one the store
	 * was last validated against. A kind that is not configured is never stale; a library with no store,
	 * or an empty one, has none. The validated versions are read from one marker snapshot
	 * ({@link WaveDetailsStore#getValidatedAnalysisVersions()}) so a concurrent atomic marker replacement
	 * is never straddled. This tells a pass that only adds key and tempo from one that analyses every
	 * sample again.
	 *
	 * @return the stale analysis kinds; empty when nothing must be re-analysed
	 */
	public Set<AnalysisKind> staleAnalysisKinds() {
		if (store == null || store.size() == 0) return EnumSet.noneOf(AnalysisKind.class);
		return AnalysisKind.stale(store.getValidatedAnalysisVersions(), factory::currentVersion);
	}

	/**
	 * Re-persists a details item, keyed by its identifier: store-backed, written with a
	 * mean-pooled embedding vector (enabling HNSW nearest-neighbour search); otherwise returned
	 * to the in-memory cache. The completeness index is updated with the write
	 * ({@link #indexed}); the write takes the record's lock and is reported to record listeners.
	 * Change an existing record with {@link #update} instead, so a concurrent correction is kept.
	 *
	 * @param details the details to persist
	 */
	public void persist(WaveDetails details) { writes.write(details, this::store); }

	/** The write behind {@link #persist}, {@link #update} and analysis writes, made under the record's lock. */
	private void store(WaveDetails details) {
		indexed(details, () -> {
			if (store == null) detailsCache.put(details.getIdentifier(), details);
			else store.putWithEmbedding(details.getIdentifier(), details, currentModelId());
		});
		indexPersistence(details);
	}

	/** Keeps {@link #persistentIdentifiers} in step with a record's flag, which a write may clear. */
	private void indexPersistence(WaveDetails details) {
		if (details.isPersistent()) persistentIdentifiers.add(details.getIdentifier());
		else persistentIdentifiers.remove(details.getIdentifier());
	}

	/**
	 * Runs {@code put}, keeping the completeness index in step: an incomplete record leaves the
	 * complete set before it is written (so it is recomputed rather than trusted) and a complete
	 * one joins it after (so a correction that completes a record makes it visible at once). A failed
	 * {@code put} leaves the index matching the record still stored ({@link CompleteIdentifierSet#write}).
	 */
	private void indexed(WaveDetails details, Runnable put) {
		String id = details.getIdentifier();
		completeIdentifiers.write(id, isComplete(details), put, () -> ownership.testStored(id, this::isComplete));
	}

	/** Records where a file's content (typically the library's copy) came from; see {@link #recordOrigin(String, SampleOrigin)}. */
	public boolean recordOrigin(File file, SampleOrigin origin) {
		if (file == null || origin == null) return false;
		return recordOrigin(new FileWaveDataProvider(file).getIdentifier(), origin);
	}

	/** Records where content came from, held pending until its record exists; see {@link LibraryRecordChanges#recordOrigin}. */
	public boolean recordOrigin(String identifier, SampleOrigin origin) {
		return changes.recordOrigin(identifier, origin);
	}

	/** Returns the origins recorded for content that has no record yet, in the order recorded. */
	public List<SampleOrigin> getPendingOrigins(String identifier) {
		return changes.pendingOrigins(identifier);
	}

	/**
	 * Computes a mean-pooled embedding vector from the current model's feature
	 * data of the given {@link WaveDetails}. Returns {@code null} if the details
	 * are {@code null} or have no feature data.
	 *
	 * @param details the details to compute an embedding for
	 * @return the embedding vector, or {@code null}
	 * @see WaveDetails#meanPooledEmbedding()
	 */
	public static PackedCollection computeEmbeddingVector(WaveDetails details) {
		return details == null ? null : details.meanPooledEmbedding();
	}

	/**
	 * Reports the feature data this library holds for models other than the
	 * current provider's model — a count of items and a byte total, including
	 * each item's legacy unkeyed slot — and offers a cleanup that deletes exactly
	 * that data. Requires a feature provider, since the current model is kept.
	 *
	 * @return the cleanup report for non-current-model feature data
	 * @throws IllegalStateException if no feature provider is configured
	 * @see WaveFeatureCleanup
	 */
	public WaveFeatureCleanup otherModelFeatures() {
		String keep = currentModelId();
		if (keep == null) {
			throw new IllegalStateException(
					"A feature provider must be configured to identify the current model");
		}
		return WaveFeatureCleanup.report(this, keep);
	}

	/**
	 * Computes and returns similarity scores for the audio file at the given key.
	 *
	 * @param key the file path or identifier key
	 * @return a map from other sample identifiers to similarity scores
	 */
	public Map<String, Double> getSimilarities(String key) {
		return getSimilarities(new FileWaveDataProvider(key));
	}

	/**
	 * Computes and returns similarity scores for the given WaveDetails.
	 *
	 * @param details the WaveDetails to compute similarities for
	 * @return a map from other sample identifiers to similarity scores
	 */
	public Map<String, Double> getSimilarities(WaveDetails details) {
		return computeSimilarities(details).getSimilarities();
	}

	/**
	 * Returns similarity scores between the given details and the items most likely
	 * to be the most similar to it, scoring only the nearest items when the store's
	 * nearest-neighbor index allows (see {@link SimilaritySearch#nearest}).
	 *
	 * @param details    the details to find matches for
	 * @param candidates how many nearest items to score
	 * @param excluded   identifiers of items to leave out
	 * @return a map from item identifiers to similarity scores
	 */
	public Map<String, Double> getNearestSimilarities(WaveDetails details, int candidates, Set<String> excluded) {
		return new SimilaritySearch(this).nearest(details, candidates, excluded);
	}

	/**
	 * Computes and returns similarity scores for the audio provided by the given provider.
	 *
	 * @param provider the audio data provider to compute similarities for
	 * @return a map from other sample identifiers to similarity scores
	 */
	public Map<String, Double> getSimilarities(WaveDataProvider provider) {
		return computeSimilarities(getDetailsAwait(provider.getIdentifier(), 600)).getSimilarities();
	}

	/**
	 * Clears all computed similarity data from cached {@link WaveDetails} entries.
	 *
	 * <p>Only entries currently in the in-memory cache are affected. Entries
	 * that have been evicted to disk retain their similarity data until they
	 * are reloaded and explicitly cleared.</p>
	 */
	public void resetSimilarities() {
		detailsCache.forEach(d -> d.getSimilarities().clear());
	}

	/**
	 * Processes a WaveDetailsJob by computing details for the job's target provider.
	 *
	 * @param job the job to process
	 * @return the computed WaveDetails, or null if the job target is null or computation fails
	 */
	protected WaveDetails processJob(WaveDetailsJob job) {
		if (job == null || job.getTarget() == null) return null;

		try {
			return computeDetails(job.getTarget(), job.isPersistent());
		} finally {
			reportProgress();
		}
	}

	/**
	 * Populates similarity scores for the given {@link WaveDetails},
	 * reporting progress afterward.
	 *
	 * @param details the details whose similarity map should be populated
	 * @return the updated WaveDetails
	 */
	protected WaveDetails populateSimilarities(WaveDetails details) {
		try {
			return computeSimilarities(details);
		} finally {
			reportProgress();
		}
	}

	/**
	 * Submits similarity computation jobs for all complete entries in
	 * this library. Each entry becomes a {@link WaveDetailsJob} whose
	 * runner closure captures the {@link WaveDetails} to process and
	 * calls {@link #populateSimilarities(WaveDetails)}.
	 *
	 * <p>Progress is reported via the optional {@code statusCallback}
	 * and the library's progress listener. The returned future completes
	 * when all similarity jobs have finished.</p>
	 *
	 * @param statusCallback optional callback for progress messages (may be null)
	 * @return a future that completes when all similarity jobs are done
	 */
	public CompletableFuture<Void> submitSimilarityJobs(Consumer<String> statusCallback) {
		List<String> ids = new ArrayList<>(completeIdentifiers);
		int total = ids.size();

		for (int i = 0; i < ids.size(); i++) {
			WaveDetails details = resolveDetails(ids.get(i));
			if (details == null) continue;

			int index = i;
			WaveDetailsJob job = new WaveDetailsJob(j -> {
				populateSimilarities(details);
				if ((index + 1) % 50 == 0 || index + 1 == total) {
					String msg = "Computing similarities... " + (index + 1) + "/" + total;
					if (statusCallback != null) statusCallback.accept(msg);
				}
				return details;
			}, null, false, DEFAULT_PRIORITY);
			submitJob(job);
		}

		CompletableFuture<Void> future = new CompletableFuture<>();
		WaveDetailsJob sentinel = new WaveDetailsJob(
				j -> null, null, false, -1.0);
		sentinel.getFuture().thenRun(() -> future.complete(null));
		submitJob(sentinel);

		return future;
	}

	/**
	 * Submits a migration job that stores an already-computed {@link WaveDetails}
	 * into the backing store, computes its embedding vector for HNSW search,
	 * and tracks completion through the standard progress system.
	 *
	 * <p>This is used by the legacy-to-new-format migration path. The runner
	 * calls {@link #include(WaveDetails)} (which writes through to the store)
	 * and then releases the in-memory reference so the migrated record does
	 * not accumulate on the heap.</p>
	 *
	 * @param details  the pre-computed WaveDetails to migrate
	 * @param priority the job priority (typically {@link #BACKGROUND_PRIORITY})
	 * @return the submitted job
	 */
	public WaveDetailsJob submitMigrationJob(WaveDetails details, double priority) {
		final WaveDetails[] holder = { details };

		WaveDetailsJob job = new WaveDetailsJob(j -> {
			WaveDetails d = holder[0];
			if (d == null) return null;

			if (store != null) {
				persist(d);
				// Skip include(d) when store != null: include() would re-write
				// the id to the store without an embedding, removing it from the
				// HNSW index (ProtobufDiskStore behaviour).
			} else {
				include(d);
			}
			holder[0] = null;
			return d;
		}, null, true, priority);

		return submitJob(job);
	}

	/**
	 * Creates and submits a WaveDetailsJob for the given provider.
	 */
	protected WaveDetailsJob submitJob(WaveDataProvider provider, boolean persistent, double priority) {
		return submitJob(new WaveDetailsJob(this::processJob, provider, persistent, priority));
	}

	/**
	 * Submits a WaveDetailsJob to the analysis executor.
	 *
	 * @param job the job to submit
	 * @return the submitted job
	 */
	protected WaveDetailsJob submitJob(WaveDetailsJob job) {
		if (job.getTarget() != null) {
			identifiers.computeIfAbsent(job.getTarget().getKey(), k -> job.getTarget().getIdentifier());
		}

		return jobs.submit(job);
	}

	/** Returns the current analysis progress as a value between 0.0 (no work done) and 1.0 (complete). */
	public double getProgress() { return jobs.getProgress(); }

	/**
	 * Notifies the progress listener with the current analysis progress.
	 */
	protected void reportProgress() {
		if (progressListener == null) return;
		progressListener.accept(getProgress());
	}

	/**
	 * Stops the background analysis executor with a default 5-second timeout.
	 */
	public void stop() { stop(5); }

	/**
	 * Stops the background analysis executor, first resuming a paused worker (which would
	 * otherwise wait inside its taken job until interrupted), then waiting up to the given
	 * number of seconds for the job in flight. If it does not finish in time the worker is
	 * interrupted and this waits that long again. The store is flushed either way. Stopping
	 * a stopped library only flushes again. When this returns {@code false}, a job that
	 * ignored the interrupt may still {@code put} a record, so the store must stay open.
	 *
	 * @param timeout the maximum number of seconds to wait, and again after interrupting
	 * @return {@code true} if the worker has terminated (or never ran), {@code false} if
	 *         it may still be running
	 */
	public boolean stop(int timeout) {
		try {
			return jobs.stop(timeout);
		} finally {
			changes.releaseAppliedPendingOrigins(() -> { if (store != null) store.flush(); });
		}
	}

	/**
	 * Computes WaveDetails for the given provider, optionally updating an existing instance.
	 *
	 * @param provider   the audio data provider to analyze
	 * @param existing   an existing WaveDetails to update, or null to create a new one
	 * @param persistent if true, marks the resulting details as persistent
	 * @return the computed WaveDetails
	 */
	protected WaveDetails computeDetails(WaveDataProvider provider, WaveDetails existing, boolean persistent) {
		WaveDetails details = factory.forProvider(provider, existing);
		details.setPersistent((existing != null && existing.isPersistent()) || persistent);
		return details;
	}

	/**
	 * Incrementally computes similarity scores between the given {@link WaveDetails}
	 * and every other detail in this library.
	 *
	 * <p>This method is <b>incremental</b>: it only computes similarities for pairs
	 * that are not already present in {@code details.getSimilarities()}. If the
	 * similarity map is already fully populated, this method does nothing. This
	 * makes it safe and cheap to call as a pre-condition before building a
	 * similarity graph.</p>
	 *
	 * <p>Similarity is stored bidirectionally: when computing the similarity between
	 * A and B, the result is stored in both {@code A.getSimilarities()} and
	 * {@code B.getSimilarities()}. This means calling {@code computeSimilarities(A)}
	 * also partially fills in the maps of other details, reducing work for subsequent
	 * calls.</p>
	 *
	 * <p>Similarity is only ever computed between two items' features for the same
	 * model: the no-argument {@link WaveDetails#getSimilarities()} map it is
	 * stored in resolves to the current model's similarities.</p>
	 *
	 * @param details the WaveDetails to compute similarities for, or null (returns null)
	 * @return the same WaveDetails instance with its similarity map updated
	 * @see #toSimilarityGraph()
	 */
	public WaveDetails computeSimilarities(WaveDetails details) {
		if (details == null) return null;
		return new SimilaritySearch(this).compute(details, completeIdentifiers);
	}

	/**
	 * Computes all pairwise similarities incrementally using approximate filtering.
	 *
	 * <p>This method uses a two-phase approach: first computing fast approximate
	 * similarity using mean-pooled feature embeddings, then only computing exact
	 * per-frame cosine similarity for pairs above the given threshold. This
	 * typically eliminates 80-90% of expensive exact comparisons while producing
	 * a similarity graph suitable for community detection.</p>
	 *
	 * <p>Existing similarity values are preserved; only missing pairs above the
	 * approximate threshold are computed.</p>
	 *
	 * @param approximateThreshold minimum approximate cosine similarity for
	 *        a pair to receive exact computation (recommended: 0.3)
	 * @return the computation result with timing and filtering statistics
	 * @see IncrementalSimilarityComputation
	 */
	public IncrementalSimilarityComputation.Result computeAllSimilaritiesIncremental(
			double approximateThreshold) {
		List<WaveDetails> all = allDetails().toList();
		IncrementalSimilarityComputation computation =
				new IncrementalSimilarityComputation(factory, all, approximateThreshold);
		return computation.compute();
	}

	/**
	 * Scans the file tree for audio files that have not yet been analyzed (including
	 * any whose features belong only to another model) and submits background jobs
	 * to compute their WaveDetails.
	 *
	 * <p>A store-backed item with no file in the tree is handled by whether it was
	 * meant to live without one: a persistent drawing or generated source carrying only
	 * frequency data is recomputed from its stored data when revalidation finds it stale,
	 * while an orphaned non-persistent record (its file deleted, moved, or edited since it
	 * was analysed) is left out of the recomputation rather than re-encoded from an FFT
	 * reconstruction of a sample no longer in the library.</p>
	 *
	 * <p>Returns a CompletableFuture that completes when all queued analysis jobs
	 * have finished. Callers should use {@link #awaitRefresh()} to wait for the
	 * result before depending on stable similarity data.</p>
	 *
	 * @return a CompletableFuture that completes when the refresh is done
	 */
	public CompletableFuture<Void> refresh() {
		try {
			String modelId = currentModelId();
			String tagVersion = factory.currentTagVersionString();
			String keyVersion = factory.currentKeyEstimatorVersion();
			String tempoVersion = factory.currentTempoEstimatorVersion();
			String validationKey = factory.validationKey();
			if (store != null) store.setEmbeddingModel(modelId);
			List<String> stale = completeIdentifiers.revalidate(validationKey, id -> isComplete(resolveDetails(id)));
			if (!stale.isEmpty()) log(stale.size() + " stored item(s) are not complete for " + modelId
					+ (tagVersion == null ? "" : " + tags") + "; recomputing those still available");

			CompletableFuture<Void> future = new CompletableFuture<>();

			// Indexed here rather than by a walk of its own: this walk already
			// visits every provider and asks each for its identifier.
			ContentIndex.Builder index = fileIndex.builder();
			List<WaveDataProvider> recompute = new ArrayList<>();
			// Content under several paths is queued once, so "n of N" counts items; unreadable files (null id) each count.
			Set<String> queued = new HashSet<>();

			root.children().forEach(f -> {
				FileWaveDataProvider provider = f.get();
				if (provider == null) return;

				String identifier = index.record(provider);
				if (!completeIdentifiers.contains(identifier) && (identifier == null || queued.add(identifier))) recompute.add(provider);
			});

			index.install();

			// A stale record with no file is recomputed from stored data only when it
			// is a persistent item that never needed a file (a drawing or generated
			// source); an orphaned non-persistent file record is skipped, not resynthesised.
			stale.stream()
					.filter(id -> !index.contains(id))
					.map(this::resolveDetails)
					.filter(d -> d != null && d.isPersistent())
					.map(d -> resolveProvider(d.getIdentifier()))
					.filter(Objects::nonNull)
					.forEach(recompute::add);

			// Similarities may no longer be valid once anything is recomputed.
			if (!recompute.isEmpty()) resetSimilarities();
			recompute.forEach(p -> submitJob(
					new WaveDetailsJob(this::processJob, p, true, BACKGROUND_PRIORITY)));

			// The validated model is recorded only once these recompute jobs drain,
			// so an interrupted run rescans on the next launch instead of trusting it.
			WaveDetailsJob last = new WaveDetailsJob(this::processJob, null, false, -1.0);
			last.getFuture().thenRun(() ->
					recordValidatedModel(modelId, tagVersion, keyVersion, tempoVersion, validationKey)).whenComplete((v, e) -> {
				if (e == null) future.complete(null);
				else future.completeExceptionally(e);
			});
			latestRefresh = future;
			jobs.submitMarker(last);
			return future;
		} finally {
			reportProgress();
		}
	}

	/**
	 * Records the feature model and tag version this library's store was validated
	 * against, so a same-model, same-vocabulary relaunch can skip re-reading every
	 * stored record. Invoked once a {@link #refresh()} has fully drained.
	 *
	 * <p>The marker is recorded only when {@link #completeIdentifiers} vouches for every
	 * stored identifier under the combined {@code validationKey}. A stale record that
	 * could not be recomputed, or a refresh that drains after a newer one revalidated the
	 * set for another key, vouches for nothing; the marker is then cleared so the next
	 * launch rescans. The store flushes and tests this atomically with its writes (see
	 * {@link WaveDetailsStore#setValidatedModel(String, String, java.util.function.Predicate)}).</p>
	 *
	 * @param modelId       the feature model validated against, or {@code null}
	 * @param tagVersion    the tag version validated against, or {@code null}
	 * @param keyVersion    the key-estimator version validated against, or {@code null}
	 * @param tempoVersion  the tempo-estimator version validated against, or {@code null}
	 * @param validationKey the combined key the completeness set was revalidated under
	 */
	private void recordValidatedModel(String modelId, String tagVersion, String keyVersion,
									  String tempoVersion, String validationKey) {
		if (store != null) {
			store.setValidatedModel(modelId, tagVersion, keyVersion, tempoVersion,
					ids -> completeIdentifiers.covers(validationKey, ids));
		}
	}

	/**
	 * Removes non-persistent entries that are no longer associated with active
	 * audio files in the library directory.
	 *
	 * <p>An entry is removed if all of the following are true:</p>
	 * <ul>
	 *   <li>It is not persistent (or has been evicted and cannot be resolved)</li>
	 *   <li>Its identifier does not match any current file in the library tree</li>
	 *   <li>The optional {@code preserve} predicate does not protect it</li>
	 * </ul>
	 * <p>Each removal is a {@link RecordWrites#removeIf}, so an analysis already running for it does not put it
	 * back. Persistence is checked again under the record's lock, so a record made persistent after the scan
	 * is neither evicted nor tombstoned.</p>
	 *
	 * @param preserve optional predicate that returns {@code true} for identifiers
	 *                 that should be kept regardless of file association; may be null
	 */
	public void cleanup(Predicate<String> preserve) {
		// Identify current library files
		Set<String> activeIds = root.children()
				.map(Supplier::get).filter(Objects::nonNull)
				.map(WaveDataProvider::getIdentifier).filter(Objects::nonNull)
				.collect(Collectors.toSet());

		// Exclude persistent entries and those associated with active files
		// or otherwise explicitly preserved. Uses the persistentIdentifiers set
		// to avoid loading evicted entries from disk just to check persistence.
		List<String> toRemove = new ArrayList<>(completeIdentifiers).stream()
				.filter(id -> !persistentIdentifiers.contains(id))
				.filter(id -> !activeIds.contains(id))
				.filter(id -> preserve == null || !preserve.test(id))
				.toList();

		// Remove the rest under each record's lock, with a tombstone (RecordWrites#removeIf), unless made persistent
		// since the scan: every add to persistentIdentifiers (store, include, publish) holds this same lock
		toRemove.forEach(id -> writes.removeIf(id, removed -> {
			if (persistentIdentifiers.contains(removed)) return false;
			completeIdentifiers.remove(removed);
			detailsCache.evict(removed);
			return true;
		}));
	}

	/**
	 * Checks whether the persisted {@link PrototypeIndexData} is stale and needs
	 * recomputation, delegating to {@link PrototypeIndexData#isStale(Set, String)}
	 * with this library's complete identifiers and current feature model. An index
	 * computed from a different model than the one now configured is stale, because
	 * similarity must never mix features from different models.
	 *
	 * @return true if the index should be recomputed
	 */
	public boolean isPrototypeIndexStale() {
		PrototypeIndexData index = getPrototypeIndex();
		return index == null || index.isStale(completeIdentifiers, currentModelId());
	}
}
