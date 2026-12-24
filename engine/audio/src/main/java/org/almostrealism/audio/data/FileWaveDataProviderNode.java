/*
 * Copyright 2024 Michael Murray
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

import io.almostrealism.uml.Named;
import org.almostrealism.audio.format.AudioFileType;
import org.almostrealism.io.ConsoleFeatures;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Collection;
import java.util.Collections;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * A file system node in an audio file tree structure.
 *
 * <p>FileWaveDataProviderNode represents either a directory or a WAV file in the
 * file system. For directories, it provides child nodes; for WAV files, it supplies
 * a {@link FileWaveDataProvider} for accessing the audio data.</p>
 *
 * <p>A walk of the tree never follows a symbolic link (see {@link #getChildren()}),
 * so it stays under the root it starts from and cannot loop.</p>
 *
 * <h2>Usage</h2>
 * <pre>{@code
 * // Create tree from directory
 * FileWaveDataProviderNode root = new FileWaveDataProviderNode(new File("/samples"));
 *
 * // Iterate through WAV files
 * root.children().forEach(child -> {
 *     FileWaveDataProvider provider = child.get();
 *     if (provider != null) {
 *         System.out.println("Found: " + provider.getResourcePath());
 *     }
 * });
 * }</pre>
 *
 * @see FileWaveDataProviderTree
 * @see FileWaveDataProvider
 */
public class FileWaveDataProviderNode implements FileWaveDataProviderTree<FileWaveDataProviderNode>, Supplier<FileWaveDataProvider>, Named, ConsoleFeatures {
	/** The underlying file or directory this node represents. */
	private final File file;

	/**
	 * Creates a FileWaveDataProviderNode for the given file or directory.
	 *
	 * @param f the file or directory to represent
	 */
	public FileWaveDataProviderNode(File f) {
		this.file = f;
	}

	@Override
	public String getName() { return file.getName(); }

	@Override
	public String getResourcePath() {
		try {
			return file.getCanonicalPath();
		} catch (IOException e) {
			throw new RuntimeException(e);
		}
	}

	@Override
	public String getRelativePath(String path) {
		return FileWaveDataProviderTree.getRelativePath(file, path);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Entries that are symbolic links (or other entries that are neither a
	 * plain file nor a plain directory, such as a junction) are left out, whether
	 * they lead to a directory or a file and wherever they point. Following one
	 * could take the walk outside the root, indexing files that are not in the
	 * library, or back to a directory it is already in, looping until the stack
	 * is exhausted. Whatever a link inside the root points to that is also inside
	 * the root is reached through its own path. Nothing found is changed: an
	 * entry is only examined. A directory that cannot be listed has no children,
	 * and an entry whose attributes cannot be read is left out.</p>
	 */
	@Override
	public Collection<FileWaveDataProviderNode> getChildren() {
		if (isLeaf()) return Collections.emptyList();

		File[] entries = file.listFiles();
		if (entries == null) return Collections.emptyList();

		return Stream.of(entries)
				.map(FileWaveDataProviderNode::new)
				.filter(FileWaveDataProviderNode::isPlainEntry)
				.collect(Collectors.toList());
	}

	/**
	 * Returns whether the entry this node represents is itself a regular file or a
	 * directory, rather than a symbolic link or another kind of entry, without
	 * following it. A junction reports itself as both a directory and another kind
	 * of entry, so being a directory is not enough to be visited. An entry whose
	 * attributes cannot be read, or whose name the platform cannot express as a
	 * path, is not visited, so one such entry does not end the walk of the rest.
	 *
	 * @return {@code true} if a walk of the tree may visit this node
	 */
	private boolean isPlainEntry() {
		try {
			BasicFileAttributes attributes = Files.readAttributes(file.toPath(),
					BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
			return !attributes.isSymbolicLink() && !attributes.isOther();
		} catch (IOException | InvalidPathException e) {
			return false;
		}
	}

	@Override
	public FileWaveDataProvider get() {
		if (!isLeaf()) return null;
		if (!file.exists()) return null;
		if (file.getName().equals(".DS_Store")) return null;
		if (!isSupported(file.getName())) return null;

		try {
			return new FileWaveDataProvider(file.getCanonicalPath());
		} catch (IOException e) {
			warn(e.getMessage(), e);
			return null;
		}
	}

	/**
	 * Returns whether a file with this name is an audio file the library tree
	 * reads. This is the single gate shared by {@link #get()} and by sample-pack
	 * import, so the tree and an importer cannot disagree about which entries
	 * become library samples. The list of supported extensions itself lives in
	 * {@link AudioFileType}, which the decoder dispatch also reads.
	 *
	 * <p>The test is a case-insensitive match of the name's extension against
	 * {@link AudioFileType#supportedExtensions()} ({@code .wav}, {@code .aif},
	 * {@code .aiff}, {@code .aifc}, {@code .flac}, {@code .mp3}). It is safe for
	 * any name, including names shorter than an extension.</p>
	 *
	 * @param fileName the file name (not a path) to test; may be null
	 * @return true if the name ends with a supported extension ignoring case
	 */
	public static boolean isSupported(String fileName) {
		return AudioFileType.forFileName(fileName) != null;
	}

	/**
	 * Returns true if this node represents a file (leaf), false if it represents a directory.
	 *
	 * @return true for leaf nodes (files), false for branch nodes (directories)
	 */
	public boolean isLeaf() {
		return !file.isDirectory();
	}

	@Override
	public String signature() { return file.getPath(); }
}
