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

package org.almostrealism.audio.data;

import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Owned;
import io.almostrealism.relation.Tree;
import io.almostrealism.util.FrequencyCache;
import org.almostrealism.audio.AudioLibrary;
import org.almostrealism.audio.similarity.SimilaritySearch;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.io.SystemUtils;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * A tree node representing an audio sample ({@link WaveDetails}) with navigable
 * connections to similar audio samples from an {@link AudioLibrary}.
 * <p>
 * Each node provides access to its most similar samples as children, creating
 * a navigable similarity tree. This enables exploration of audio libraries by
 * similarity, useful for sample selection, recommendation, and interpolation.
 * <p>
 * To avoid cycles and repetition in the tree, each node excludes certain samples
 * when computing its children. Specifically, each child excludes everything its
 * parent excludes, its parent and all of its siblings, ensuring that navigating
 * deeper in the tree reveals new samples rather than cycling through the same set.
 * This means two nodes representing the same audio sample may have different
 * children depending on the path taken to reach them.
 * <p>
 * Within one node's children each file appears once, and a sound saved under
 * several paths (which gives it several content identifiers, and so several
 * records) is listed once, under the first of its paths to rank. Two files
 * with the same name are the same sound when they score the same, or when they
 * decode to the same audio (see {@link WaveData#signature()}); two different
 * sounds that share a name are both listed.
 * <p>
 * Similarity scores are computed by
 * {@link AudioLibrary#getNearestSimilarities(WaveDetails, int, Set)}, which scores
 * the nearest items rather than the whole library, so that a node's children
 * can be computed interactively for a library larger than memory. Children are
 * resolved to files through the library's identifier index. A node may be limited to
 * listing some of the library's files (for example only those inside a folder): a
 * sound with no copy it may list is passed over, and more items are scored until the
 * node has as many children as it may list or the library has no more to give.
 * <p>
 * The root need not be an item of the library: details describing any clip
 * ({@link WaveDetailsFactory#forClip(WaveDataProvider)}) give a tree whose first
 * level is the library's items that sound most like that clip, with the clip's
 * own file (if any) as the root's resource path. Such a root has no identifier,
 * so no score against it is stored on the library's items.
 * <p>
 * A node owns the details it obtains itself, and {@link #destroy() destroying} it
 * releases them: those it reads from the library (every child, and a node made from
 * a file's path) are {@link AudioLibrary#release(WaveDetails) released to the library},
 * which releases a store-backed library's snapshot and keeps an in-memory library's
 * shared record, and those {@link #forClip} describes are released whole. Details a
 * caller passes to a constructor remain the caller's. A node also owns its children,
 * so destroying a root releases everything read for the tree below it. A node may be
 * destroyed by one thread while another is computing its children: what it holds is then
 * released as soon as that computation no longer reads it.
 * <p>
 * Example usage:
 * <pre>
 * WaveDetailsNode root = new WaveDetailsNode(library, "kick_drum.wav");
 * root.prepareChildren();
 * // Navigate to most similar sample
 * WaveDetailsNode similar = root.getChildren().iterator().next();
 * </pre>
 *
 * @see AudioLibrary
 * @see WaveDetails
 * @see Tree
 */
public class WaveDetailsNode implements Tree<WaveDetailsNode>, PathResource, Destroyable, ConsoleFeatures {
	/** How many similar items a node lists under it unless a child limit is given. */
	public static final int DEFAULT_CHILD_LIMIT = 20;
  
	/**
	 * Comparator for sorting similarity scores in descending order.
	 * Higher similarity values appear first.
	 */
	private static final Comparator<Map.Entry<String, Double>> comparator =
			Map.Entry.<String, Double>comparingByValue().reversed();

	/** Fewest nearest items scored at first when computing a node's children. */
	private static final int MIN_CANDIDATES = 100;

	/** Nearest items scored at first per child the node may list. */
	private static final int CANDIDATES_PER_CHILD = 5;

	/**
	 * Largest difference between two similarity scores for records of the
	 * same name to be taken as the same sound.
	 */
	private static final double SAME_SOUND_TOLERANCE = 1e-5;

	/** The digest recorded for a file that cannot be decoded, which matches no other. */
	private static final String UNREADABLE = "";

	/** The most distinct digests {@link #audioDigests} keeps before it evicts the least valuable. */
	private static final int MAX_AUDIO_DIGESTS = 4096;

	/**
	 * {@link WaveData#signature() Signatures of decoded audio}, by content
	 * identifier. Only files sharing a name with another file in a column are
	 * ever decoded, and at most {@link #MAX_AUDIO_DIGESTS} distinct digests are
	 * kept, so the cache stays small however many libraries and columns a session
	 * opens. Identifiers whose audio is the same share one entry, and are evicted
	 * together. A {@link FrequencyCache} is not thread-safe, so every access
	 * synchronizes on it.
	 */
	private static final FrequencyCache<String, String> audioDigests =
			new FrequencyCache<>(MAX_AUDIO_DIGESTS, 0.4);

	/**
	 * When set, every candidate child that is dropped, or kept under a file name
	 * already listed in its column, is logged with its content identifier, path
	 * and score. Read from {@code AR_EXPLORE_VERBOSE} ({@code enabled} or
	 * {@code disabled}); off by default.
	 */
	public static boolean enableVerbose = SystemUtils.isEnabled("AR_EXPLORE_VERBOSE").orElse(false);

	/**
	 * The audio library containing all available samples and similarity data.
	 */
	private final AudioLibrary library;

	/**
	 * The audio sample metadata represented by this node.
	 */
	private final WaveDetails details;

	/**
	 * Maximum number of children (similar samples) to create for this node.
	 */
	private final int childLimit;

	/**
	 * Set of sample identifiers to exclude when computing children.
	 * This prevents cycles and ensures navigation reveals new samples.
	 * Typically contains the ancestors and their siblings.
	 */
	private final Set<String> excludedIdentifiers;

	/**
	 * Which of the library's files this node, and every node below it, may list as a
	 * child. A sound is listed under the first of its indexed copies this accepts.
	 */
	private final Predicate<File> listable;

	/**
	 * Cached file path to the audio resource. Lazy-loaded on first access.
	 */
	private final String resourcePath;

	/**
	 * List of child nodes representing similar audio samples. Null until
	 * {@link #prepareChildren()} or {@link #getChildren()} is called. This node created
	 * them, and {@link #destroy() destroying} it destroys them.
	 */
	@Owned
	private List<WaveDetailsNode> children;

	/**
	 * How {@link #destroy()} gives back the {@link #details} this node obtained itself:
	 * {@link AudioLibrary#release(WaveDetails)} for details read from the library, and
	 * {@link WaveDetails#releaseFeatureData()} for a clip {@link #forClip} described.
	 * {@code null} when the details were passed in by a caller, who keeps them.
	 */
	private Consumer<WaveDetails> detailsRelease;

	/**
	 * Content identifier of the sound this node represents: its details' identifier, or, for a
	 * clip whose details have none ({@link #forClip}), that of the clip's file. {@code null}
	 * if neither is known. A copy of the sound with this content is not listed as similar to it.
	 */
	private String contentIdentifier;

	/**
	 * How many threads are computing this node's children now ({@link #refreshChildren()}),
	 * and so may be reading its details. Guarded by this node's monitor.
	 */
	private int refreshing;

	/** Whether {@link #destroy()} has been called. Guarded by this node's monitor. */
	private boolean destroyed;

	/**
	 * Returns how many of the nearest items by mean-pooled embedding a node
	 * scores at first when computing its children: at least {@value #MIN_CANDIDATES},
	 * and {@value #CANDIDATES_PER_CHILD} per child it may list.
	 *
	 * @param childLimit maximum number of children the node may list
	 * @return the number of nearest items scored
	 */
	public static int candidateCount(int childLimit) {
		return Math.max(MIN_CANDIDATES, CANDIDATES_PER_CHILD * childLimit);
	}

	/**
	 * Creates a node for the audio file at the given path.
	 * <p>
	 * The {@link WaveDetails} are retrieved from the library synchronously.
	 * No samples are excluded from children, and other copies of this file's
	 * sound are not listed among them.
	 *
	 * @param library the audio library containing the sample
	 * @param key     the path of the audio file
	 * @throws IllegalStateException if the file cannot be analysed, which is not the same
	 *                               as a file that has no similar sounds (see
	 *                               {@link AudioLibrary#getDetailsForFile(String, boolean)})
	 */
	public WaveDetailsNode(AudioLibrary library, String key) {
		this(library, key, file -> true);
	}

	/**
	 * Creates a node for the audio file at the given path, as
	 * {@link #WaveDetailsNode(AudioLibrary, String)} does, that lists as children only
	 * the files it is given leave to, as does every node below it.
	 *
	 * @param library  the audio library containing the sample
	 * @param key      the path of the audio file
	 * @param listable which of the library's files may be listed as children
	 * @throws IllegalStateException if the file cannot be analysed
	 */
	public WaveDetailsNode(AudioLibrary library, String key, Predicate<File> listable) {
		this(library, analysed(library, key), key, DEFAULT_CHILD_LIMIT, Collections.emptySet(), listable);
		this.detailsRelease = library::release;
	}

	/**
	 * Waits for the details of the file at a path, computed at high priority and not
	 * persisted, through {@link AudioLibrary#getDetailsForFile(String, boolean)}, which
	 * reports a file that cannot be analysed as a failure rather than as no details.
	 *
	 * @param library the audio library
	 * @param key     the path of the audio file
	 * @return the details, never {@code null}
	 * @throws IllegalStateException if the file cannot be analysed
	 */
	private static WaveDetails analysed(AudioLibrary library, String key) {
		try {
			return library.getDetailsForFile(key, true).join();
		} catch (CompletionException e) {
			if (e.getCause() instanceof RuntimeException failure) throw failure;
			throw e;
		}
	}

	/**
	 * Creates a node for the given audio sample details with default settings.
	 * <p>
	 * Uses the {@link #DEFAULT_CHILD_LIMIT default child limit} and no exclusions.
	 *
	 * @param library the audio library containing similar samples
	 * @param details the audio sample metadata for this node
	 */
	public WaveDetailsNode(AudioLibrary library, WaveDetails details) {
		this(library, details, DEFAULT_CHILD_LIMIT);
	}

	/**
	 * Creates a node for the given audio sample details with a custom child limit.
	 * <p>
	 * No samples are excluded from children.
	 *
	 * @param library    the audio library containing similar samples
	 * @param details    the audio sample metadata for this node
	 * @param childLimit maximum number of similar samples to include as children
	 */
	public WaveDetailsNode(AudioLibrary library, WaveDetails details,
						   int childLimit) {
		this(library, details, null, childLimit, Collections.emptySet());
	}

	/**
	 * Creates a node with specific samples excluded from children.
	 * <p>
	 * This is the primary constructor used internally when building the tree.
	 * The exclusion set prevents cycles by excluding parent and sibling samples.
	 *
	 * @param library             the audio library containing similar samples
	 * @param details             the audio sample metadata for this node
	 * @param resourcePath        the path to the resource, if it exists
	 * @param childLimit          maximum number of similar samples to include as children
	 * @param excludedIdentifiers set of sample identifiers to exclude from children
	 */
	public WaveDetailsNode(AudioLibrary library, WaveDetails details,
						   String resourcePath, int childLimit,
						   Set<String> excludedIdentifiers) {
		this(library, details, resourcePath, childLimit, excludedIdentifiers, file -> true);
	}

	/**
	 * Creates a node that lists as children only the files it is given leave to, as
	 * does every node below it: a similar sound is listed under the first of its
	 * indexed copies that {@code listable} accepts, and passed over when it accepts
	 * none. The node still lists up to {@code childLimit} children whenever the
	 * library holds that many such sounds.
	 *
	 * @param library             the audio library containing similar samples
	 * @param details             the audio sample metadata for this node
	 * @param resourcePath        the path to the resource, if it exists
	 * @param childLimit          maximum number of similar samples to include as children
	 * @param excludedIdentifiers set of sample identifiers to exclude from children
	 * @param listable            which of the library's files may be listed as children
	 */
	public WaveDetailsNode(AudioLibrary library, WaveDetails details,
						   String resourcePath, int childLimit,
						   Set<String> excludedIdentifiers, Predicate<File> listable) {
		this.library = library;
		this.details = details;
		this.resourcePath = resourcePath;
		this.childLimit = childLimit;
		this.excludedIdentifiers = excludedIdentifiers;
		this.listable = listable;
		this.contentIdentifier = details == null ? null : details.getIdentifier();
	}

	/**
	 * Describes a clip that need not belong to the library
	 * ({@link WaveDetailsFactory#forClip(WaveDataProvider)}) and returns a root for it
	 * whose first level, the library's items that sound most like the clip, is already
	 * computed. Nothing is added to the library. When the clip has a file, the library's
	 * own copies of that file, under any name, are left out of the tree as a library
	 * item's copies are.
	 * <p>
	 * A clip's file is read as it is now: anything cached about it is
	 * {@link FileWaveDataProvider#forgetFile(File) forgotten} first, so a file that was
	 * saved again since it was last read, or that could not be read then, needs nothing
	 * from the caller.
	 * <p>
	 * The described details hold native feature memory that only the returned root
	 * refers to, so the root owns them, as it owns its children and the details each
	 * child read from the library: {@link #destroy() destroying} the root once it is no
	 * longer needed releases all of them. If computing the first level fails, the root
	 * is destroyed here before the failure is rethrown, since it is never returned.
	 *
	 * @param library      the library whose items become the root's children
	 * @param provider     the audio of the clip
	 * @param resourcePath the clip's file, if it has one, as the root's resource path
	 * @param childLimit   maximum number of similar items to list under each node
	 * @return the root, or {@code null} if the provider supplies no audio
	 * @throws IllegalStateException if the library has no feature provider configured
	 */
	public static WaveDetailsNode forClip(AudioLibrary library, WaveDataProvider provider,
										  String resourcePath, int childLimit) {
		// The library does not watch a file outside it, which another program may have saved again
		File file = resourcePath == null ? null : new File(resourcePath);
		FileWaveDataProvider.forgetFile(file);

		WaveDetails query = library.getWaveDetailsFactory().forClip(provider);
		if (query == null) return null;

		// The details have no identifier, so that no score is stored against them; the file's
		// own identifier is what tells the library's copies of the clip from other sounds
		String identifier = FileWaveDataProvider.computeIdentifier(file);

		WaveDetailsNode root = new WaveDetailsNode(library, query, resourcePath,
				childLimit, identifier == null ? Collections.emptySet() : Set.of(identifier));
		root.contentIdentifier = identifier;
		root.detailsRelease = WaveDetails::releaseFeatureData;

		try {
			root.prepareChildren();
			return root;
		} catch (RuntimeException | Error e) {
			root.destroy();
			throw e;
		}
	}

	/**
	 * Destroys this node's children, and gives back its details when this node obtained
	 * them itself ({@link #detailsRelease}); details a caller passed in are left to the
	 * caller. Destroying a node twice releases nothing further. A destroyed node computes
	 * no children.
	 * <p>
	 * This never waits for children being computed on another thread. Their computation
	 * reads the details, so nothing is released until it ends, and the thread that was
	 * computing them then releases everything, the children just computed included.
	 */
	@Override
	public void destroy() {
		Consumer<WaveDetails> release;
		synchronized (this) {
			destroyed = true;
			if (refreshing > 0) return;

			release = detailsRelease;
			detailsRelease = null;
		}

		try {
			Destroyable.super.destroy();
		} finally {
			if (release != null) release.accept(details);
		}
	}

	/**
	 * Creates a WaveDetailsNode derived from an existing node with a different set of excluded identifiers.
	 *
	 * @param existing            the node to copy configuration from
	 * @param excludedIdentifiers identifiers to exclude from this node's details and children
	 */
	protected WaveDetailsNode(WaveDetailsNode existing, Set<String> excludedIdentifiers) {
		this.library = existing.library;
		this.childLimit = existing.childLimit;
		this.details = existing.getDetails();
		this.resourcePath = existing.getResourcePath();
		this.excludedIdentifiers = excludedIdentifiers;
		this.listable = existing.listable;
		this.contentIdentifier = existing.contentIdentifier;
	}

	/**
	 * Returns the details of the sample this node represents.
	 *
	 * @return the details
	 */
	public WaveDetails getDetails() { return details; }

	/**
	 * Returns the file system path to the audio resource represented by this node.
	 * <p>
	 * The path is lazy-loaded and cached on first access. This assumes the
	 * underlying data provider is a {@link FileWaveDataProvider}.
	 *
	 * @return the absolute or relative path to the audio file
	 */
	@Override
	public String getResourcePath() { return resourcePath; }

	/**
	 * Ensures that child nodes are populated.
	 * <p>
	 * If children have not been loaded yet, this triggers {@link #refreshChildren()}.
	 * This is useful for preloading the tree structure before traversal.
	 * <p>
	 * Subsequent calls have no effect - children are not refreshed unless
	 * {@link #refreshChildren()} is called directly.
	 */
	public void prepareChildren() {
		if (children == null)
			refreshChildren();
	}

	/**
	 * Refreshes the list of child nodes by querying the library for similar samples.
	 * <p>
	 * This method:
	 * <ol>
	 *   <li>Retrieves similarity scores for the nearest items from
	 *       {@link AudioLibrary#getNearestSimilarities(WaveDetails, int, Set)}</li>
	 *   <li>Filters out any samples in the exclusion set</li>
	 *   <li>Sorts samples by similarity ({@link SimilaritySearch#mostSimilarFirst})</li>
	 *   <li>Skips samples with no file in the library, files already listed, and
	 *       other copies of a sound already listed (or of this node's own file)</li>
	 *   <li>Selects the top {@link #childLimit} matches</li>
	 *   <li>Scores the next nearest items, twice as many each time, while the items
	 *       skipped leave fewer than {@link #childLimit} matches and there are more
	 *       items to score, so a short list means the library has no more to give</li>
	 *   <li>Creates child nodes whose exclusions are this node's exclusions,
	 *       this node and all siblings</li>
	 * </ol>
	 * <p>
	 * A node's own file is never one of its children.
	 * <p>
	 * This method can be called multiple times to update the children based on
	 * changes to the library's similarity data; the children it replaces are destroyed.
	 * <p>
	 * Each item's details are read from the library at most once per refresh. The
	 * details of the items that become children pass to those children, which release
	 * them when destroyed; the details of every other item read are released here, on
	 * every path, including when the refresh fails.
	 * <p>
	 * A node already destroyed computes nothing, and one {@link #destroy() destroyed} by
	 * another thread during the refresh is released here once the refresh ends.
	 */
	protected void refreshChildren() {
		synchronized (this) {
			if (destroyed) return;
			refreshing++;
		}

		try {
			computeChildren();
		} finally {
			boolean release;
			synchronized (this) {
				refreshing--;
				release = destroyed;
			}

			if (release) destroy();
		}
	}

	/** Computes the children as {@link #refreshChildren()} describes, and replaces the previous ones. */
	private void computeChildren() {
		Set<String> excluded = excludedIdentifiers == null ? Collections.emptySet() : excludedIdentifiers;
		Map<String, Double> similarities = new HashMap<>();
		Set<String> considered = new HashSet<>(excluded);
		PathResolver paths = new PathResolver();
		Map<String, WaveDetails> read = new HashMap<>();
		Set<WaveDetails> handedOn = Collections.newSetFromMap(new IdentityHashMap<>());
		int candidates = candidateCount(childLimit);

		try {
			List<Candidate> selected;
			Map<String, Double> scored;
			do {
				scored = library.getNearestSimilarities(details, candidates, considered);
				similarities.putAll(scored);
				considered.addAll(scored.keySet());
				selected = selectChildren(similarities, paths, read);
				candidates *= 2;
			} while (!scored.isEmpty() && selected.size() < childLimit);

			// Build exclusion set for children: everything this node excludes (its
			// ancestors and their siblings), this node, and all of its children, so
			// that a deeper column never repeats a sound already shown to its left
			Set<String> childExclusions = new HashSet<>(excluded);
			if (contentIdentifier != null) childExclusions.add(contentIdentifier);
			selected.stream()
					.map(Candidate::details)
					.map(WaveDetails::getIdentifier)
					.forEach(childExclusions::add);

			List<WaveDetailsNode> nodes = new ArrayList<>();
			for (Candidate candidate : selected) {
				WaveDetailsNode child = new WaveDetailsNode(library, candidate.details(), candidate.path(),
						childLimit, childExclusions, listable);
				child.detailsRelease = library::release;
				handedOn.add(candidate.details());
				nodes.add(child);
			}

			List<WaveDetailsNode> previous;
			synchronized (this) {
				previous = children;
				children = nodes;
			}

			if (previous != null) previous.forEach(WaveDetailsNode::destroy);
		} finally {
			read.values().stream().filter(d -> !handedOn.contains(d)).forEach(library::release);
		}
	}

	/**
	 * Selects the children among the items scored so far: the most similar ones, up to
	 * {@link #childLimit}, skipping items with no file in the library it may list
	 * ({@link #listable}), files already listed, and other copies of a sound already
	 * listed (or of this node's own file).
	 *
	 * <p>An item's details are read from the library only the first time any selection of
	 * one refresh reaches it, and are kept in {@code read}, whose entries the refresh
	 * releases unless they become children.</p>
	 *
	 * @param similarities the score of each item, by identifier, none of them excluded
	 * @param paths        resolves an item to its file
	 * @param read         the details read from the library so far in this refresh, by identifier
	 * @return the children, most similar first
	 */
	private List<Candidate> selectChildren(Map<String, Double> similarities, PathResolver paths,
										   Map<String, WaveDetails> read) {
		Set<String> listedPaths = new HashSet<>();
		List<ListedSound> listedSounds = new ArrayList<>();
		if (resourcePath != null) {
			listedPaths.add(resourcePath);
			listedSounds.add(ListedSound.of(contentIdentifier, resourcePath, 1.0));
		}

		List<Candidate> nodes = new ArrayList<>();
		for (WaveDetailsStore.NeighborResult entry : SimilaritySearch.mostSimilarFirst(similarities)) {
			if (nodes.size() >= childLimit) break;

			String path = paths.pathFor(entry.identifier());
			if (path == null) {
				logCandidate("Dropped (no file)", entry.identifier(), null, entry.similarity());
				continue;
			} else if (!listedPaths.add(path)) {
				logCandidate("Dropped (path already listed)", entry.identifier(), path, entry.similarity());
				continue;
			}

			// The same sound saved under another path has its own identifier, and
			// so its own record, but it is the same file as far as the user can tell
			ListedSound sound = ListedSound.of(entry.identifier(), path, entry.similarity());
			List<ListedSound> sameName = listedSounds.stream().filter(sound::sameName).toList();
			ListedSound same = sameName.stream().filter(listed -> sameSound(sound, listed)).findFirst().orElse(null);
			if (same != null) {
				logCandidate("Dropped (same sound as " + same.path() + ")", entry.identifier(), path, entry.similarity());
				continue;
			}

			WaveDetails d = read.computeIfAbsent(entry.identifier(), library::get);
			if (d == null) {
				logCandidate("Dropped (no details)", entry.identifier(), path, entry.similarity());
				continue;
			}

			if (!sameName.isEmpty()) {
				logCandidate("Kept (name already listed at " + sameName.get(0).path() + ")",
						entry.identifier(), path, entry.similarity());
			}

			listedSounds.add(sound);
			nodes.add(new Candidate(d, path));
		}

		return nodes;
	}

	/**
	 * An item selected to become a child: its details, read from the library, and the
	 * file it is listed from.
	 *
	 * @param details the item's details
	 * @param path    the file path the item is listed from
	 */
	private record Candidate(WaveDetails details, String path) { }

	/**
	 * Resolves content identifiers to file paths through the library's
	 * identifier index, so that resolving a column of children does not walk
	 * the library tree once per child.
	 *
	 * <p>An identifier the index cannot resolve (the index is absent, or was
	 * built before the file appeared) triggers one re-index of the tree per
	 * resolver, after which misses are final: the item has no file in the
	 * library, and is skipped. An identifier the index does resolve, but only to copies
	 * the node may not list ({@link #listable}), is skipped without a re-index.</p>
	 */
	private final class PathResolver {
		/** Whether this resolver has already re-indexed the tree. */
		private boolean reindexed;

		/**
		 * Returns the path of the file holding the given content that the node may list.
		 *
		 * @param identifier the content identifier
		 * @return the file path, or {@code null} if no file in the library the node may
		 *         list holds it
		 */
		String pathFor(String identifier) {
			File file = library.indexedFileFor(identifier, listable);

			if (file == null && !reindexed && library.indexedFileFor(identifier) == null) {
				reindexed = true;
				library.indexFiles();
				file = library.indexedFileFor(identifier, listable);
			}

			return file == null ? null : file.getPath();
		}
	}

	/**
	 * Returns whether two listed sounds with the same file name are the same
	 * sound. They are when their similarity to the column's query is the same
	 * (identical features give identical scores), or when they decode to the same
	 * audio: the same sound saved with different bytes (other metadata chunks, a
	 * re-save) can come out with slightly different features, and so a slightly
	 * different score, while two different sounds that happen to share a name
	 * never decode to the same samples.
	 *
	 * @param sound  the candidate
	 * @param listed a sound already listed with the same name
	 * @return true if both are the same sound
	 */
	private boolean sameSound(ListedSound sound, ListedSound listed) {
		if (Math.abs(sound.similarity() - listed.similarity()) < SAME_SOUND_TOLERANCE) return true;

		String digest = audioDigest(sound);
		return !digest.isEmpty() && digest.equals(audioDigest(listed));
	}

	/**
	 * Returns the {@link WaveData#signature() signature of the decoded audio} of the
	 * given sound, decoding its file the first time the sound's content
	 * identifier is asked for and answering from {@link #audioDigests} after
	 * that. A content identifier names the file's bytes, so the audio it decodes
	 * to never changes. The file is decoded outside the cache's lock, so columns
	 * filling at once do not wait on each other's decodes; two that ask for the
	 * same identifier together may both decode it, and record the same digest.
	 *
	 * @param sound the sound
	 * @return the digest, or an empty string if the file cannot be decoded
	 */
	private String audioDigest(ListedSound sound) {
		if (sound.identifier() == null) return UNREADABLE;

		String cached;
		synchronized (audioDigests) {
			cached = audioDigests.get(sound.identifier());
		}

		if (cached != null) return cached;

		String digest = decodeDigest(sound.path());
		synchronized (audioDigests) {
			audioDigests.put(sound.identifier(), digest);
		}

		return digest;
	}

	/**
	 * Decodes the file at the given path and returns the
	 * {@link WaveData#signature() signature of its audio}.
	 *
	 * @param path the file path
	 * @return the digest, or an empty string if the file cannot be decoded
	 */
	private String decodeDigest(String path) {
		WaveData data = null;

		try {
			data = WaveData.load(new File(path));
			return data == null ? UNREADABLE : data.signature();
		} catch (IOException | RuntimeException e) {
			warn("Could not decode " + path + " to compare it with a file of the same name", e);
			return UNREADABLE;
		} finally {
			if (data != null) data.destroy();
		}
	}

	/**
	 * Logs, when {@link #enableVerbose} is set, what became of a candidate child
	 * that was dropped, or kept under a name already listed in the column.
	 *
	 * @param outcome    what became of the candidate
	 * @param identifier its content identifier
	 * @param path       its file path, or {@code null} if it has none
	 * @param similarity its similarity to this node
	 */
	private void logCandidate(String outcome, String identifier, String path, double similarity) {
		if (enableVerbose) {
			log(outcome + ": " + identifier + " at " + path + " (score " + similarity + ")");
		}
	}

	/**
	 * A sound already listed in a column, identified as the user sees it: by
	 * its file name, together with its similarity to the column's query, its
	 * content identifier and the file it was listed from.
	 *
	 * @param identifier the content identifier, or {@code null} if unknown
	 * @param path       the file path
	 * @param name       the lower-cased file name
	 * @param similarity the similarity to the column's query
	 */
	private record ListedSound(String identifier, String path, String name, double similarity) {
		/**
		 * Creates the entry for the file at the given path.
		 *
		 * @param identifier the content identifier
		 * @param path       the file path
		 * @param similarity the similarity to the column's query
		 * @return the entry
		 */
		static ListedSound of(String identifier, String path, double similarity) {
			return new ListedSound(identifier, path,
					new File(path).getName().toLowerCase(Locale.ROOT), similarity);
		}

		/**
		 * Returns whether this and the given entry have the same file name.
		 *
		 * @param other the other entry
		 * @return true if both have the same name, ignoring case
		 */
		boolean sameName(ListedSound other) {
			return name.equals(other.name);
		}
	}

	/**
	 * Returns the child nodes representing similar audio samples.
	 * <p>
	 * Children are lazy-loaded on first access. If {@link #prepareChildren()} or
	 * {@link #refreshChildren()} has not been called, returns an empty collection.
	 * <p>
	 * The returned children are ordered by similarity, with the most similar
	 * samples appearing first.
	 *
	 * @return an immutable collection of child nodes, or empty if not yet loaded
	 */
	@Override
	public Collection<WaveDetailsNode> getChildren() {
		return children == null ? Collections.emptyList() : children;
	}

	/**
	 * Returns the paths of the files this node lists as most like its own, most similar
	 * first: the {@link #getResourcePath() paths} of its children, which are
	 * {@link #prepareChildren() prepared} first if they have not been. For a caller that
	 * needs only the first column of similar sounds rather than the nodes below it.
	 *
	 * @return the paths of the children, most similar first
	 */
	public List<String> getChildPaths() {
		prepareChildren();
		return getChildren().stream().map(WaveDetailsNode::getResourcePath).toList();
	}
}
