/*
 * Copyright 2025 Michael Murray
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

package org.almostrealism.music.notes;
import org.almostrealism.audio.notes.NoteAudioProvider;
import org.almostrealism.audio.notes.NoteAudio;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import io.almostrealism.uml.Named;
import org.almostrealism.audio.CellFeatures;
import org.almostrealism.audio.data.FileWaveDataProvider;
import org.almostrealism.audio.data.FileWaveDataProviderFilter;
import org.almostrealism.audio.data.FileWaveDataProviderNode;
import org.almostrealism.audio.data.FileWaveDataProviderTree;
import org.almostrealism.audio.data.WaveDataProvider;
import org.almostrealism.audio.tone.KeyPosition;
import org.almostrealism.audio.tone.KeyboardTuning;
import org.almostrealism.audio.tone.WesternChromatic;
import org.almostrealism.io.Console;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.music.pattern.PatternLayerManager;

import java.io.File;
import java.util.ArrayList;
import java.util.function.Function;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * A {@link NoteAudioSource} backed by a {@link FileWaveDataProviderTree}.
 *
 * <p>Loads audio providers from a tree of wave files, applying optional
 * {@link FileWaveDataProviderFilter}s to restrict which files are included.
 * Supports BPM-based splitting, keyboard tuning, and forward/reverse playback.</p>
 *
 * @see NoteAudioSource
 * @see NoteAudioSourceBase
 */
public class TreeNoteSource extends NoteAudioSourceBase implements ConsoleFeatures {

	/** The source file tree from which providers are built. */
	private FileWaveDataProviderTree<? extends Supplier<FileWaveDataProvider>> tree;

	/**
	 * The built list of providers from the tree. Published as a complete,
	 * already-sorted list in a single assignment so a concurrent rebuild or
	 * reader never sees a half-built list or sorts one another thread is still
	 * filling. Volatile so that single publication is visible across threads.
	 */
	private volatile List<Provider> providers;

	/**
	 * The final list of notes, potentially split from providers. Published in a
	 * single assignment for the same reason as {@link #providers}.
	 */
	private volatile List<Provider> notes;

	/** The tree signature from the last successful provider computation. */
	private String latestSignature;

	/** The keyboard tuning applied to all notes in this source. */
	private KeyboardTuning tuning;

	/** The root key position used when building note providers. */
	private KeyPosition<?> root;

	/** Optional BPM used for time-based splitting. */
	private Double bpm;

	/** Optional split duration in beats; if set, notes are split at this boundary. */
	private Double splitDurationBeats;

	/** Whether to use a synthesizer for note rendering. */
	private boolean useSynthesizer;

	/** Whether forward playback is enabled. */
	private boolean forwardPlayback;

	/** Whether reverse playback is enabled. */
	private boolean reversePlayback;

	/** The list of filters to apply when selecting files from the tree. */
	private final List<FileWaveDataProviderFilter> filters;

	/**
	 * Supplies a sample's own pitch, or {@code null} when nothing knows it.
	 * Not persisted: it is a way of reaching what does know, not a property of
	 * the source.
	 */
	private transient Function<FileWaveDataProvider, KeyPosition<?>> pitchSource;

	/** Creates a {@code TreeNoteSource} with no tree. */
	public TreeNoteSource() { this((FileWaveDataProviderTree) null); }

	/**
	 * Creates a {@code TreeNoteSource} with the given root key position.
	 *
	 * @param root the root key position
	 */
	public TreeNoteSource(KeyPosition<?> root) {
		this(null, root);
	}

	/**
	 * Creates a {@code TreeNoteSource} with the given tree and the default root key {@code C1}.
	 *
	 * @param tree the file wave data provider tree
	 */
	public TreeNoteSource(FileWaveDataProviderTree<? extends Supplier<FileWaveDataProvider>> tree) {
		this(tree, WesternChromatic.C1);
	}

	/**
	 * Creates a {@code TreeNoteSource} with the given tree and root key position.
	 *
	 * @param tree the file wave data provider tree
	 * @param root the root key position
	 */
	public TreeNoteSource(FileWaveDataProviderTree<? extends Supplier<FileWaveDataProvider>> tree,
						  KeyPosition<?> root) {
		this.filters = new ArrayList<>();
		setForwardPlayback(true);
		setRoot(root);
		setTree(tree);
	}

	/** Returns the root key position used when building note providers. */
	public KeyPosition<?> getRoot() { return root; }

	/**
	 * Sets the root key position. A stored root is the name of a key, resolved by
	 * {@link KeyPosition#of(String)}. If it changed, the providers already built are built
	 * again with the new root (see {@link #notesChanged()}).
	 */
	@JsonDeserialize(using = KeyPositionDeserializer.Named.class)
	public void setRoot(KeyPosition<?> root) {
		if (!Objects.equals(this.root, root)) {
			this.root = root;
			if (providers != null) computeProviders();
			notesChanged();
		}
	}

	/** Returns the BPM value used for time-based splitting, or {@code null} if not set. */
	public Double getBpm() { return bpm; }

	/** Sets the BPM value and, if it changed, recomputes the notes (see {@link #notesChanged()}). */
	public void setBpm(Double bpm) {
		if (!Objects.equals(this.bpm, bpm)) {
			this.bpm = bpm;

			if (providers != null) {
				providers.forEach(n -> n.getProvider().setBpm(bpm));
			}

			computeNotes();
			notesChanged();
		}
	}

	/** Returns the split duration in beats, or {@code null} if not set. */
	public Double getSplitDurationBeats() { return splitDurationBeats; }

	/** Sets the split duration in beats and, if it changed, recomputes the notes (see {@link #notesChanged()}). */
	public void setSplitDurationBeats(Double splitDurationBeats) {
		if (!Objects.equals(this.splitDurationBeats, splitDurationBeats)) {
			this.splitDurationBeats = splitDurationBeats;
			computeNotes();
			notesChanged();
		}
	}

	/** Returns the underlying file wave data provider tree. */
	@JsonIgnore
	public FileWaveDataProviderTree<?> getTree() { return tree; }

	/** Sets the underlying tree and, if it differs from the one last read, recomputes the providers (see {@link #notesChanged()}). */
	@JsonIgnore
	@Override
	public void setTree(FileWaveDataProviderTree<? extends Supplier<FileWaveDataProvider>> tree) {
		this.tree = tree;
		if (!isUpdated()) {
			computeProviders();
			notesChanged();
		}
	}

	/**
	 * Returns {@code true} if the tree has not changed since providers were last computed.
	 *
	 * @return {@code true} if up to date
	 */
	public boolean isUpdated() {
		if (tree == null)
			return true;

		return latestSignature != null && latestSignature.equals(tree.signature());
	}

	/** Returns the list of filters applied when selecting files from the tree. */
	public List<FileWaveDataProviderFilter> getFilters() { return filters; }

	/**
	 * Sets a source of per-sample pitch, consulted before the source root.
	 *
	 * <p>The root of this source is one pitch applied to everything it yields,
	 * which is the best that can be said about a folder of files: nothing
	 * records what any one of them actually is. Where something does record it
	 * — a captured sample whose pitch was known at the moment it was rendered —
	 * that is the authoritative answer and this is how it reaches the note.</p>
	 *
	 * <p>Whatever knows about such records lives downstream of this class, so
	 * it supplies the answer rather than being asked for it. A source with none
	 * set, or one whose supplier has nothing to say about a sample, uses its
	 * root exactly as before.</p>
	 *
	 * @param pitchSource supplies a sample's own pitch, or {@code null} for none
	 */
	@Override
	@JsonIgnore
	public void setPitchSource(Function<FileWaveDataProvider, KeyPosition<?>> pitchSource) {
		this.pitchSource = pitchSource;
	}

	/**
	 * Returns the pitch to treat the given sample as being at.
	 *
	 * @param p the sample
	 * @return its own pitch if anything knows it, otherwise the source root
	 */
	protected KeyPosition<?> rootFor(FileWaveDataProvider p) {
		if (pitchSource == null) return getRoot();

		KeyPosition<?> captured = pitchSource.apply(p);
		return captured == null ? getRoot() : captured;
	}

	@Override
	public KeyboardTuning getTuning() {
		return tuning;
	}

	@Override
	public void setTuning(KeyboardTuning tuning) {
		this.tuning = tuning;

		if (notes != null) {
			for (Provider note : notes) {
				note.getProvider().setTuning(tuning);
			}
		}
	}

	/** Returns the origin name of the tree, optionally decorated with filter information. */
	@JsonIgnore
	@Override
	public String getName() {
		if (filters.isEmpty()) return getOrigin();
		if (filters.size() > 1) return getOrigin() + " (" + filters.size() + " filters)";
		return filters.get(0).getFilterOn().readableName() + " " +
				filters.get(0).getFilterType().readableName() + " \"" +
				filters.get(0).getFilter() + "\"";
	}

	/** Returns the raw name of the underlying tree, or an empty string if unavailable. */
	@Override
	public String getOrigin() { return tree instanceof Named ? ((Named) tree).getName() : ""; }

	/** Returns the list of active notes, recomputing providers if the tree has changed. */
	@Override
	@JsonIgnore
	public List<NoteAudio> getNotes() {
		if (!isUpdated()) computeProviders();
		if (notes == null) {
			return Collections.emptyList();
		}

		return notes.stream()
				.filter(Provider::isActive)
				.map(Provider::getProvider)
				.collect(Collectors.toList());
	}

	/**
	 * Returns every provider this source has built, active or not and including the
	 * unsplit providers that split notes were derived from, without recomputing them
	 * when the tree has changed.
	 *
	 * @return a new list of the materialized providers
	 */
	@Override
	@JsonIgnore
	public List<NoteAudio> getLoadedNotes() {
		return Stream.of(providers, notes)
				.filter(Objects::nonNull)
				.flatMap(List::stream)
				.map(Provider::getProvider)
				.distinct()
				.collect(Collectors.toList());
	}

	@Override
	public boolean isUseSynthesizer() { return useSynthesizer; }

	/** Sets whether a synthesizer is used for note rendering (see {@link #notesChanged()}). */
	public void setUseSynthesizer(boolean useSynthesizer) {
		if (this.useSynthesizer != useSynthesizer) {
			this.useSynthesizer = useSynthesizer;
			notesChanged();
		}
	}

	@Override
	public boolean isForwardPlayback() {
		return forwardPlayback;
	}

	/** Sets whether forward playback is enabled (see {@link #notesChanged()}). */
	public void setForwardPlayback(boolean forwardPlayback) {
		if (this.forwardPlayback != forwardPlayback) {
			this.forwardPlayback = forwardPlayback;
			notesChanged();
		}
	}

	@Override
	public boolean isReversePlayback() {
		return reversePlayback;
	}

	/** Sets whether reverse playback is enabled (see {@link #notesChanged()}). */
	public void setReversePlayback(boolean reversePlayback) {
		if (this.reversePlayback != reversePlayback) {
			this.reversePlayback = reversePlayback;
			notesChanged();
		}
	}

	/**
	 * Recomputes the providers from the current tree and filters. Call it after changing a
	 * filter (see {@link #notesChanged()}).
	 */
	@Override
	public void refresh() {
		computeProviders();
		notesChanged();
	}

	/**
	 * Discards, at their next render, the note audio that patterns rendered from this
	 * source ({@link PatternLayerManager#invalidateCaches()}). Every edit of this source
	 * that changes which notes it offers, or how they sound, ends with this.
	 */
	private void notesChanged() { PatternLayerManager.invalidateCaches(); }

	/**
	 * Recomputes the provider list from the current tree using the active filters, then
	 * {@linkplain #releaseDiscarded(List) releases} the providers it replaced.
	 */
	private void computeProviders() {
		List<NoteAudio> previous = getLoadedNotes();
		buildProviders();
		releaseDiscarded(previous);
	}

	/**
	 * Releases the cached audio of every note in {@code previous} that this source no
	 * longer holds. Providers are built anew each time the tree or the split changes, so
	 * a discarded one is reachable through nothing this source's owner can tear down, and
	 * would otherwise stay tracked by the shared cache.
	 *
	 * @param previous the notes this source held before recomputing
	 */
	private void releaseDiscarded(List<NoteAudio> previous) {
		Set<NoteAudio> current = Collections.newSetFromMap(new IdentityHashMap<>());
		current.addAll(getLoadedNotes());
		previous.stream().filter(n -> !current.contains(n)).forEach(NoteAudio::releaseCachedAudio);
	}

	/**
	 * Builds the provider list from the current tree using the active filters.
	 *
	 * <p>The list is built and sorted entirely in a local variable and only then
	 * assigned to {@link #providers} in one step. A rebuild running on another
	 * thread (the pattern system reacting to a library change while background
	 * analysis is underway) therefore never mutates or sorts a list this call is
	 * still filling, and no reader sees a half-built list.</p>
	 *
	 * <p>{@link #latestSignature} is published only after both {@link #providers}
	 * and {@link #notes} have been rebuilt. Until then {@link #isUpdated()} reports
	 * the source as out of date, so a reader entering {@link #getNotes()} during a
	 * rebuild recomputes rather than returning the previous (or empty) notes against
	 * a provider list that has already been replaced.</p>
	 */
	private void buildProviders() {
		if (filters == null) {
			providers = null;
			return;
		}

		List<Provider> built = new ArrayList<>();
		String signature = latestSignature;

		if (tree != null) {
			tree.children().forEach(f -> {
				FileWaveDataProvider p = f.get();

				try {
					if (p == null) {
						return;
					}

					boolean match = filters.stream()
							.map(filter -> filter.matches(tree, p))
							.reduce((a, b) -> a & b)
							.orElse(true);

					if (match) {
						built.add(new Provider(new NoteAudioProvider(p, rootFor(p), getBpm()),
												((FileWaveDataProviderTree) f).active()));
					}
				} catch (Exception e) {
					warn(e.getMessage() + "(" + p.getResourcePath() + ")");
				}
			});

			Provider.sortByStableIdentifier(built);

			signature = tree.signature();
		}

		providers = built;

		buildNotes();

		latestSignature = signature;
	}

	/**
	 * Recomputes the notes list from the current providers, then
	 * {@linkplain #releaseDiscarded(List) releases} the split notes it replaced.
	 */
	private void computeNotes() {
		List<NoteAudio> previous = getLoadedNotes();
		buildNotes();
		releaseDiscarded(previous);
	}

	/**
	 * Builds the notes list from the current providers, applying split/tuning if
	 * configured. The current providers are read once into a local, and the result
	 * is published to {@link #notes} in a single assignment, so a concurrent rebuild
	 * cannot swap the providers out mid-build and no reader sees a half-built list.
	 */
	private void buildNotes() {
		List<Provider> current = providers;

		if (current == null) {
			notes = null;
			return;
		}

		if (getSplitDurationBeats() == null || getBpm() == null) {
			current.forEach(n -> n.getProvider().setTuning(tuning));
			notes = current;
		} else {
			notes = current.stream().flatMap(n -> {
				n.getProvider().setTuning(tuning);
				return n.getProvider().split(getSplitDurationBeats()).stream()
						.map(m -> new Provider(m, n.getActive()));
			}).collect(Collectors.toList());
		}
	}

	/**
	 * Returns {@code true} if any provider in this source references the given file path.
	 *
	 * @param canonicalPath the canonical file path to check
	 * @return {@code true} if the path is used
	 */
	@Override
	public boolean checkResourceUsed(String canonicalPath) {
		if (providers == null) computeProviders();

		boolean match = providers.stream().map(Provider::getProvider).anyMatch(note -> {
			if (note.getProvider() instanceof FileWaveDataProvider) {
				return ((FileWaveDataProvider) note.getProvider())
						.getResourcePath().equals(canonicalPath);
			} else {
				return false;
			}
		});

		return match;
	}

	@Override
	public Console console() {
		return CellFeatures.console;
	}

	/**
	 * Creates a {@code TreeNoteSource} from a root file directory with the given filter.
	 *
	 * @param root   the root directory
	 * @param filter the filter to apply
	 * @return a new {@code TreeNoteSource}
	 */
	public static TreeNoteSource fromFile(File root, FileWaveDataProviderFilter filter) {
		TreeNoteSource t = new TreeNoteSource(new FileWaveDataProviderNode(root));
		t.getFilters().add(filter);
		return t;
	}

	/**
	 * Wraps a {@link NoteAudioProvider} with an active flag for filtering.
	 */
	protected static class Provider implements Comparable<Provider> {
		/** The underlying note audio provider. */
		private final NoteAudioProvider provider;

		/** Supplier that indicates whether this provider is currently active. */
		private final BooleanSupplier active;

		/**
		 * Creates a {@code Provider} with the given note audio provider and active supplier.
		 *
		 * @param provider the note audio provider
		 * @param active   supplier indicating whether this provider is active
		 */
		public Provider(NoteAudioProvider provider, BooleanSupplier active) {
			this.provider = provider;
			this.active = active;
		}

		/** Returns the underlying note audio provider. */
		public NoteAudioProvider getProvider() { return provider; }

		/** Returns {@code true} if this provider is currently active. */
		public boolean isActive() { return active.getAsBoolean(); }

		/** Returns the active supplier for this provider. */
		public BooleanSupplier getActive() { return active; }

		/**
		 * Returns the extracted value from this provider's underlying
		 * {@link WaveDataProvider}, or {@code ""} when there is no provider
		 * to extract it from.
		 *
		 * @param extractor reads the desired value from the wave data provider
		 * @return the extracted value, or {@code ""} when none is available
		 */
		private String waveValue(Function<WaveDataProvider, String> extractor) {
			if (provider == null || provider.getProvider() == null) return "";
			return Optional.ofNullable(extractor.apply(provider.getProvider())).orElse("");
		}

		/** Returns this provider's stable location, or {@code ""} when it has none. */
		private String locationKey() { return waveValue(WaveDataProvider::getKey); }

		/**
		 * Sorts {@code providers} in place by a one-time snapshot of each
		 * provider's content identifier, breaking ties by the stable
		 * {@linkplain WaveDataProvider#getKey() location}.
		 *
		 * <p>A provider's identifier is computed lazily (for a file, by hashing
		 * its contents) and can change from absent to present while a watched
		 * library is being analysed in the background — the file is still being
		 * written when the sort begins and readable moments later. Reading the
		 * identifier live during every comparison would let one provider's sort
		 * key change in the middle of the sort, which violates the ordering
		 * contract {@link List#sort} requires and intermittently raises
		 * {@link IllegalArgumentException}. Capturing each identifier once, before
		 * any comparison, keeps the ordering consistent for the whole sort and
		 * makes the result deterministic.</p>
		 *
		 * <p>The {@linkplain #locationKey() location} tie-break is snapshotted for
		 * the same reason: it reads {@link FileWaveDataProvider#getKey()}, whose
		 * backing resource path is mutable, so retargeting a provider mid-sort
		 * would otherwise change a comparison key after the sort had begun.</p>
		 *
		 * @param providers the providers to sort in place
		 */
		static void sortByStableIdentifier(List<Provider> providers) {
			Map<Provider, String> identifiers = new IdentityHashMap<>();
			Map<Provider, String> locations = new IdentityHashMap<>();
			for (Provider p : providers) {
				identifiers.put(p, p.waveValue(WaveDataProvider::getIdentifier));
				locations.put(p, p.locationKey());
			}

			providers.sort(Comparator
					.comparing((Provider p) -> p.getProvider() == null)
					.thenComparing(identifiers::get)
					.thenComparing(locations::get));
		}

		@Override
		public int compareTo(Provider provider) {
			if (this.provider == null) {
				return 1;
			} else if (provider.provider == null) {
				return -1;
			} else {
				return this.provider.compareTo(provider.provider);
			}
		}
	}
}
