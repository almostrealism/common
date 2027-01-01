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

package org.almostrealism.audio;

import org.almostrealism.audio.data.ContentIndex;
import org.almostrealism.audio.data.FileWaveDataProvider;
import org.almostrealism.audio.data.FileWaveDataProviderTree;
import org.almostrealism.audio.data.WaveDataProvider;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The audio files of a folder, addressed by content: the file tree the folder is listed as
 * together with the {@link ContentIndex} that maps each content identifier to the file holding
 * it. Each {@link AudioLibrary} keeps its files this way, and so can any other folder whose audio
 * is referenced by content identifier, such as a folder that rendered audio is written to.
 *
 * <p>Every lookup by identifier in such a folder goes through here. The index only ever accelerates a hit: a miss,
 * or an entry naming a file that has since gone, falls through to a search of the tree, so a stale
 * index costs a lookup its shortcut but never its correctness. The index is rebuilt by
 * {@link #indexFiles()} or, as a side effect of the walk it already makes, by {@link #rescan}.</p>
 *
 * @see AudioLibrary#fileFor(String)
 * @see AudioLibrary#refresh()
 */
public class LibraryFiles {
	/** The file tree providing access to the audio files of the folder. */
	private final FileWaveDataProviderTree<? extends Supplier<FileWaveDataProvider>> root;

	/** Where each identifier's content is, once the tree has been indexed. */
	private final ContentIndex index = new ContentIndex();

	/**
	 * Creates the files of a folder listed as the given tree, with no index yet.
	 *
	 * @param root the file tree the folder is listed as
	 */
	public LibraryFiles(FileWaveDataProviderTree<? extends Supplier<FileWaveDataProvider>> root) {
		this.root = root;
	}

	/** Returns the file tree the folder is listed as. */
	FileWaveDataProviderTree<? extends Supplier<FileWaveDataProvider>> getRoot() { return root; }

	/** Returns the content index of the tree. */
	ContentIndex getIndex() { return index; }

	/**
	 * Returns the provider of every file currently in the tree whose real location lies under the
	 * real location of the root.
	 *
	 * <p>A library root is chosen by a person and may hold links placed by someone else. A file
	 * reached through a link, or replaced by one after the tree listed it, can name a file outside
	 * the root; such a provider is left out before anything reads, hashes or indexes it. Each file's
	 * real path is resolved when it is supplied, so a link put in place after the listing is seen;
	 * a link swapped in between that resolution and the read itself is not, as no path-based read
	 * can exclude that.</p>
	 *
	 * @return the providers, skipping nodes that supply none and files outside the root
	 */
	Stream<FileWaveDataProvider> providers() {
		Path realRoot = root.getRealPath();
		if (realRoot == null) return Stream.empty();

		return root.children().map(Supplier::get).filter(Objects::nonNull)
				.filter(provider -> provider.isWithin(realRoot));
	}

	/**
	 * Searches the tree for the provider whose content identifier is the given one.
	 *
	 * @param identifier the content identifier to search for
	 * @return the provider, or {@code null} if no file in the tree has that content
	 */
	WaveDataProvider find(String identifier) {
		return holding(identifier).findFirst().orElse(null);
	}

	/** Returns the providers of the tree whose content identifier is the given one, hashing files as they are reached. */
	private Stream<FileWaveDataProvider> holding(String identifier) {
		return providers().filter(f -> Objects.equals(identifier, f.getIdentifier()));
	}

	/**
	 * Resolves a content identifier to the existing file backing it, from the index when it holds
	 * the identifier and by searching the tree otherwise.
	 *
	 * @param identifier the content identifier to resolve
	 * @return the file, or {@code null} if the identifier is blank, unknown, or names a file that is gone
	 */
	public File fileFor(String identifier) { return fileFor(identifier, file -> true); }

	/**
	 * Resolves a content identifier to an existing file backing it that a caller accepts, from the
	 * index when it holds one and by searching the tree otherwise. A copy the caller does not accept
	 * never hides one it does, whether the index or the tree holds them.
	 *
	 * @param identifier the content identifier to resolve
	 * @param included   which files the caller accepts
	 * @return the file, or {@code null} if the identifier is blank or no existing accepted file has it
	 */
	File fileFor(String identifier, Predicate<File> included) {
		if (identifier == null || identifier.isBlank()) return null;

		File indexed = index.fileFor(identifier, included);
		if (indexed != null) return indexed;

		return holding(identifier).map(provider -> new File(provider.getKey()))
				.filter(File::isFile).filter(included).findFirst().orElse(null);
	}

	/**
	 * Returns the content identifiers of every readable file currently in the tree.
	 *
	 * @return the identifiers
	 */
	Set<String> identifiers() {
		return providers().map(WaveDataProvider::getIdentifier)
				.filter(Objects::nonNull)
				.collect(Collectors.toSet());
	}

	/**
	 * Rebuilds the index from one walk of the tree.
	 *
	 * @return the number of identifiers indexed
	 */
	public int indexFiles() {
		ContentIndex.Builder builder = index.builder();
		providers().forEach(builder::record);
		return builder.install();
	}

	/**
	 * Indexes the tree unless a walk of it (by {@link #indexFiles()} or {@link #rescan}) is
	 * already in the index. A caller that arrives while another is indexing here waits for
	 * that walk rather than making its own.
	 */
	synchronized void ensureIndexed() {
		if (!index.isComplete()) indexFiles();
	}

	/**
	 * Indexes a single file under its content identifier, without walking the tree. The file
	 * is identified by its current bytes: whatever was cached about its path is forgotten first,
	 * because a file is indexed this way exactly when new content has just been placed there (a
	 * sample added, moved or renamed onto the path), so an identity cached for the path describes
	 * content that is no longer there. A file that cannot be read is forgotten by the index, so
	 * no identifier resolves to content it no longer holds.
	 *
	 * @param file the file to index; {@code null} indexes nothing
	 * @return the identifier it was indexed under, or {@code null} if none
	 */
	String indexFile(File file) {
		if (file == null) return null;
		FileWaveDataProvider.forgetFile(file);
		String identifier = new FileWaveDataProvider(file).getIdentifier();
		if (identifier == null) {
			index.forget(file);
		} else {
			index.put(identifier, file);
		}

		return identifier;
	}

	/**
	 * Forgets a file that has been deleted or moved, both from the index and from the content
	 * identity cached for its path, so a file later written there is identified by its own bytes.
	 *
	 * @param file the file to forget; {@code null} forgets nothing
	 */
	void forget(File file) {
		if (file == null) return;
		FileWaveDataProvider.forgetFile(file);
		index.forget(file);
	}

	/**
	 * Walks the tree once, rebuilding the index and finding the files that still need analysis.
	 * Content present under several paths is listed once, so a count of the result counts items;
	 * a file whose identifier cannot be read is always listed.
	 *
	 * @param analysed whether the content with a given identifier is already analysed
	 * @return the installed index builder and the providers whose content is not analysed
	 */
	Scan rescan(Predicate<String> analysed) {
		ContentIndex.Builder builder = index.builder();
		List<WaveDataProvider> unanalysed = new ArrayList<>(builder.recordPending(providers(), analysed));
		builder.install();
		return new Scan(builder, unanalysed);
	}

	/**
	 * The result of {@link #rescan}.
	 *
	 * @param found      the builder the new index was installed from, which reports what the walk found
	 * @param unanalysed the providers whose content still needs analysis, one per item
	 */
	record Scan(ContentIndex.Builder found, List<WaveDataProvider> unanalysed) { }
}
